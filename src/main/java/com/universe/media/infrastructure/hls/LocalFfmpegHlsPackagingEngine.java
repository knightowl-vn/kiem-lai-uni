package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.StorageProviderId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Production infrastructure engine orchestrating local FFmpeg fMP4 HLS packaging
 * for an authorized local source file (MS-08 HLS2B1).
 *
 * <p><strong>Dormant Activation:</strong> Enabled only when {@code media.hls.packaging.enabled=true}.
 * Does not poll DB jobs, upload to R2/B2, create {@code VerifiedHlsPackageReceipt},
 * or mark any HLS package READY.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.packaging", name = "enabled", havingValue = "true")
public class LocalFfmpegHlsPackagingEngine {

    private static final Logger log = LoggerFactory.getLogger(LocalFfmpegHlsPackagingEngine.class);
    private static final String ATTEMPT_DIR_PREFIX = "hls-pkg-";
    private static final int MAX_CLEANUP_WALK_DEPTH = 16;

    @FunctionalInterface
    interface AttemptCleanupAction {
        void cleanup(Path attemptDir, Path scratchRoot) throws IOException;
    }

    /**
     * Shared lifecycle barrier and scratch cleanup coordinator for local HLS package results.
     */
    private static final class AttemptLifecycle {
        private final Path packageRoot;
        private final Path scratchRoot;
        private final AttemptCleanupAction cleanupAction;
        private final HlsScratchOwnership.OwnershipLease ownershipLease;
        private final Object lifecycleLock = new Object();
        private boolean closeRequested = false;
        private boolean cleanupClaimed = false;
        private boolean cleanupFinished = false;
        private boolean closed = false;
        private int activeUsagePins = 0;
        private int activeCloseWaiters = 0;
        private boolean retainDirectoryOnClose = false;
        private IOException lastCleanupFailure = null;

        final class ActiveUsagePin implements HlsArtifactStreamSource.ActiveUploadScope {
            private final AtomicBoolean released = new AtomicBoolean(false);

            @Override
            public boolean isCloseRequested() {
                synchronized (lifecycleLock) {
                    return closeRequested || closed;
                }
            }

            @Override
            public void close() {
                if (!released.compareAndSet(false, true)) {
                    return;
                }
                boolean runDeferredCleanup = false;
                synchronized (lifecycleLock) {
                    if (activeUsagePins > 0) {
                        activeUsagePins--;
                    }
                    if (activeUsagePins == 0) {
                        lifecycleLock.notifyAll();
                        if (closeRequested && activeCloseWaiters == 0 && !cleanupClaimed) {
                            cleanupClaimed = true;
                            runDeferredCleanup = true;
                        }
                    }
                }
                if (runDeferredCleanup) {
                    try {
                        performCleanup(false);
                    } catch (IOException ignored) {
                        // Recorded in lastCleanupFailure and logged in performCleanup; ActiveUploadScope.close() stays exception-safe.
                    }
                }
            }
        }

        private AttemptLifecycle(
                Path packageRoot,
                Path scratchRoot,
                AttemptCleanupAction cleanupAction,
                HlsScratchOwnership.OwnershipLease ownershipLease
        ) {
            this.packageRoot = Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
            this.scratchRoot = Objects.requireNonNull(scratchRoot, "scratchRoot cannot be null.");
            this.cleanupAction = Objects.requireNonNull(cleanupAction, "cleanupAction cannot be null.");
            this.ownershipLease = ownershipLease;
        }

        ActiveUsagePin acquireUsagePin() {
            synchronized (lifecycleLock) {
                if (closeRequested || closed) {
                    throw new IllegalStateException(
                            "Owning local HLS result has been closed or is closing; detached access is forbidden: "
                                    + packageRoot
                    );
                }
                activeUsagePins++;
                return new ActiveUsagePin();
            }
        }

        boolean isClosed() {
            synchronized (lifecycleLock) {
                return closeRequested || closed;
            }
        }

        boolean isCleanupCompleted() {
            synchronized (lifecycleLock) {
                return cleanupFinished;
            }
        }

        Optional<IOException> lastCleanupFailure() {
            synchronized (lifecycleLock) {
                return Optional.ofNullable(lastCleanupFailure);
            }
        }

        Optional<HlsScratchOwnership.OwnershipLease> ownershipLease() {
            return Optional.ofNullable(ownershipLease);
        }

        void close() throws IOException {
            boolean runCleanupNow = false;
            IOException interruptedExceptionToThrow = null;
            synchronized (lifecycleLock) {
                if (cleanupFinished) {
                    return;
                }
                closeRequested = true;
                activeCloseWaiters++;
                try {
                    while (activeUsagePins > 0 || (cleanupClaimed && !cleanupFinished)) {
                        lifecycleLock.wait();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interruptedExceptionToThrow = new IOException(
                            "Interrupted while waiting for active HLS package upload/read operations to finish before cleanup: "
                                    + packageRoot,
                            e
                    );
                    if (activeUsagePins == 0 && activeCloseWaiters == 1 && !cleanupClaimed) {
                        cleanupClaimed = true;
                        runCleanupNow = true;
                    } else {
                        throw interruptedExceptionToThrow;
                    }
                } finally {
                    activeCloseWaiters--;
                }
                if (!cleanupClaimed) {
                    cleanupClaimed = true;
                    runCleanupNow = true;
                }
            }
            if (runCleanupNow) {
                performCleanup(interruptedExceptionToThrow == null);
                if (interruptedExceptionToThrow != null) {
                    throw interruptedExceptionToThrow;
                }
            }
        }

        void retainDirectoryOnClose() {
            synchronized (lifecycleLock) {
                this.retainDirectoryOnClose = true;
            }
        }

        private void performCleanup(boolean rethrowFailure) throws IOException {
            IOException failure = null;
            boolean shouldRetain;
            synchronized (lifecycleLock) {
                shouldRetain = this.retainDirectoryOnClose;
            }
            if (!shouldRetain) {
                try {
                    cleanupAction.cleanup(packageRoot, scratchRoot);
                } catch (IOException e) {
                    failure = e;
                } catch (RuntimeException e) {
                    failure = new IOException("Unsafe or unexpected HLS cleanup failure: " + e.getMessage(), e);
                }
            }
            if (ownershipLease != null) {
                try {
                    if (failure == null) {
                        ownershipLease.releaseAndDeleteMarker();
                    } else {
                        ownershipLease.releaseKeepMarker();
                    }
                } catch (IOException | RuntimeException releaseEx) {
                    if (failure == null) {
                        failure = releaseEx instanceof IOException ioe
                                ? ioe
                                : new IOException("Unsafe or unexpected HLS ownership release failure: "
                                        + releaseEx.getMessage(), releaseEx);
                    } else {
                        failure.addSuppressed(releaseEx);
                    }
                }
            }
            synchronized (lifecycleLock) {
                if (failure != null) {
                    lastCleanupFailure = failure;
                    log.warn("Failed cleaning HLS scratch attempt directory [{}]: {}",
                            packageRoot.getFileName(), failure.getMessage());
                }
                closed = true;
                cleanupFinished = true;
                lifecycleLock.notifyAll();
            }
            if (failure != null && rethrowFailure) {
                throw failure;
            }
        }
    }

    /**
     * Engine-issued packaging result owning cleanup of its exact created attempt directory.
     * The constructor is private so external callers cannot forge ownership of unrelated directories.
     */
    public static final class LocalHlsPackagingResult implements AutoCloseable {

        private final Path packageRoot;
        private final Path scratchRoot;
        private final HlsLadderPlanner.ProbedVideoSource probedSource;
        private final HlsLadderPlanner.HlsPackagingPlan plan;
        private final List<String> ffmpegCommand;
        private final long encodeElapsedMillis;
        private final LocalHlsPackageVerifier.LocalHlsVerificationReport verificationReport;
        private final AttemptLifecycle lifecycle;

        private LocalHlsPackagingResult(
                Path packageRoot,
                Path scratchRoot,
                HlsLadderPlanner.ProbedVideoSource probedSource,
                HlsLadderPlanner.HlsPackagingPlan plan,
                List<String> ffmpegCommand,
                long encodeElapsedMillis,
                LocalHlsPackageVerifier.LocalHlsVerificationReport verificationReport,
                AttemptCleanupAction cleanupAction,
                HlsScratchOwnership.OwnershipLease ownershipLease
        ) {
            this.packageRoot = Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
            this.scratchRoot = Objects.requireNonNull(scratchRoot, "scratchRoot cannot be null.");
            this.probedSource = Objects.requireNonNull(probedSource, "probedSource cannot be null.");
            this.plan = Objects.requireNonNull(plan, "plan cannot be null.");
            this.ffmpegCommand = List.copyOf(Objects.requireNonNull(ffmpegCommand, "ffmpegCommand cannot be null."));
            this.encodeElapsedMillis = encodeElapsedMillis;
            this.verificationReport = Objects.requireNonNull(verificationReport, "verificationReport cannot be null.");
            this.lifecycle = new AttemptLifecycle(packageRoot, scratchRoot, cleanupAction, ownershipLease);
        }

        static LocalHlsPackagingResult createForCleanupTest(
                Path packageRoot,
                Path scratchRoot,
                HlsLadderPlanner.ProbedVideoSource probedSource,
                HlsLadderPlanner.HlsPackagingPlan plan,
                LocalHlsPackageVerifier.LocalHlsVerificationReport verificationReport,
                AttemptCleanupAction cleanupAction
        ) {
            return createForCleanupTest(
                    packageRoot,
                    scratchRoot,
                    probedSource,
                    plan,
                    verificationReport,
                    cleanupAction,
                    null
            );
        }

        static LocalHlsPackagingResult createForCleanupTest(
                Path packageRoot,
                Path scratchRoot,
                HlsLadderPlanner.ProbedVideoSource probedSource,
                HlsLadderPlanner.HlsPackagingPlan plan,
                LocalHlsPackageVerifier.LocalHlsVerificationReport verificationReport,
                AttemptCleanupAction cleanupAction,
                HlsScratchOwnership.OwnershipLease ownershipLease
        ) {
            return new LocalHlsPackagingResult(
                    packageRoot,
                    scratchRoot,
                    probedSource,
                    plan,
                    List.of("ffmpeg"),
                    1L,
                    verificationReport,
                    cleanupAction,
                    ownershipLease
            );
        }

        Optional<HlsScratchOwnership.OwnershipLease> ownershipLease() {
            return lifecycle.ownershipLease();
        }

        public Path packageRoot() {
            return packageRoot;
        }

        public Path scratchRoot() {
            return scratchRoot;
        }

        public HlsLadderPlanner.ProbedVideoSource probedSource() {
            return probedSource;
        }

        public HlsLadderPlanner.HlsPackagingPlan plan() {
            return plan;
        }

        public List<String> ffmpegCommand() {
            return ffmpegCommand;
        }

        public long encodeElapsedMillis() {
            return encodeElapsedMillis;
        }

        public LocalHlsPackageVerifier.LocalHlsVerificationReport verificationReport() {
            return verificationReport;
        }

        public boolean isClosed() {
            return lifecycle.isClosed();
        }

        boolean isCleanupCompleted() {
            return lifecycle.isCleanupCompleted();
        }

        Optional<IOException> lastCleanupFailure() {
            return lifecycle.lastCleanupFailure();
        }

        HlsArtifactStreamSource.ActiveUploadScope acquireUsagePin() {
            return lifecycle.acquireUsagePin();
        }

        public void retainDirectoryOnClose() {
            lifecycle.retainDirectoryOnClose();
        }

        @Override
        public void close() throws IOException {
            lifecycle.close();
        }
    }

    /**
     * Engine-issued independent AUDIO_ONLY packaging result owning cleanup of its scratch attempt directory.
     */
    public static final class LocalHlsAudioPackagingResult implements AutoCloseable {

        private final Path packageRoot;
        private final Path scratchRoot;
        private final FfprobeMediaSourceProbe.ProbedAudioSource probedSource;
        private final HlsLadderPlanner.AudioPackagingPlan plan;
        private final List<String> ffmpegCommand;
        private final long encodeElapsedMillis;
        private final LocalHlsPackageVerifier.LocalAudioVerificationReport verificationReport;
        private final AttemptLifecycle lifecycle;

        private LocalHlsAudioPackagingResult(
                Path packageRoot,
                Path scratchRoot,
                FfprobeMediaSourceProbe.ProbedAudioSource probedSource,
                HlsLadderPlanner.AudioPackagingPlan plan,
                List<String> ffmpegCommand,
                long encodeElapsedMillis,
                LocalHlsPackageVerifier.LocalAudioVerificationReport verificationReport,
                AttemptCleanupAction cleanupAction,
                HlsScratchOwnership.OwnershipLease ownershipLease
        ) {
            this.packageRoot = Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
            this.scratchRoot = Objects.requireNonNull(scratchRoot, "scratchRoot cannot be null.");
            this.probedSource = Objects.requireNonNull(probedSource, "probedSource cannot be null.");
            this.plan = Objects.requireNonNull(plan, "plan cannot be null.");
            this.ffmpegCommand = List.copyOf(Objects.requireNonNull(ffmpegCommand, "ffmpegCommand cannot be null."));
            this.encodeElapsedMillis = encodeElapsedMillis;
            this.verificationReport = Objects.requireNonNull(verificationReport, "verificationReport cannot be null.");
            this.lifecycle = new AttemptLifecycle(packageRoot, scratchRoot, cleanupAction, ownershipLease);
        }

        public Path packageRoot() {
            return packageRoot;
        }

        public Path scratchRoot() {
            return scratchRoot;
        }

        public FfprobeMediaSourceProbe.ProbedAudioSource probedSource() {
            return probedSource;
        }

        public HlsLadderPlanner.AudioPackagingPlan plan() {
            return plan;
        }

        public List<String> ffmpegCommand() {
            return ffmpegCommand;
        }

        public long encodeElapsedMillis() {
            return encodeElapsedMillis;
        }

        public LocalHlsPackageVerifier.LocalAudioVerificationReport verificationReport() {
            return verificationReport;
        }

        public boolean isClosed() {
            return lifecycle.isClosed();
        }

        boolean isCleanupCompleted() {
            return lifecycle.isCleanupCompleted();
        }

        Optional<IOException> lastCleanupFailure() {
            return lifecycle.lastCleanupFailure();
        }

        HlsArtifactStreamSource.ActiveUploadScope acquireUsagePin() {
            return lifecycle.acquireUsagePin();
        }

        public void retainDirectoryOnClose() {
            lifecycle.retainDirectoryOnClose();
        }

        @Override
        public void close() throws IOException {
            lifecycle.close();
        }
    }

    private final HlsPackagingProperties properties;
    private final HlsFfmpegExecutionGate executionGate;
    private final FfprobeMediaSourceProbe sourceProbe;
    private final HlsLadderPlanner ladderPlanner;
    private final FfmpegHlsPackager packager;
    private final LocalHlsPackageVerifier verifier;
    private final HlsScratchOwnership scratchOwnership;

    @Autowired
    public LocalFfmpegHlsPackagingEngine(
            HlsPackagingProperties properties,
            HlsFfmpegExecutionGate executionGate,
            FfprobeMediaSourceProbe sourceProbe,
            FfmpegHlsPackager packager,
            LocalHlsPackageVerifier verifier
    ) {
        this(
                properties,
                executionGate,
                sourceProbe,
                new HlsLadderPlanner(),
                packager,
                verifier,
                new HlsScratchOwnership()
        );
    }

        LocalFfmpegHlsPackagingEngine(
            HlsPackagingProperties properties,
            HlsFfmpegExecutionGate executionGate,
            FfprobeMediaSourceProbe sourceProbe,
            HlsLadderPlanner ladderPlanner,
            FfmpegHlsPackager packager,
            LocalHlsPackageVerifier verifier,
            HlsScratchOwnership scratchOwnership
    ) {
        this.properties = Objects.requireNonNull(properties, "HlsPackagingProperties cannot be null.");
        this.executionGate = Objects.requireNonNull(executionGate, "HlsFfmpegExecutionGate cannot be null.");
        this.sourceProbe = Objects.requireNonNull(sourceProbe, "FfprobeMediaSourceProbe cannot be null.");
        this.ladderPlanner = Objects.requireNonNull(ladderPlanner, "HlsLadderPlanner cannot be null.");
        this.packager = Objects.requireNonNull(packager, "FfmpegHlsPackager cannot be null.");
        this.verifier = Objects.requireNonNull(verifier, "LocalHlsPackageVerifier cannot be null.");
        this.scratchOwnership = Objects.requireNonNull(scratchOwnership, "HlsScratchOwnership cannot be null.");
    }

    public FfprobeMediaSourceProbe sourceProbe() {
        return sourceProbe;
    }

    public Path scratchRootDir() {
        return properties.scratchRootDir();
    }

    public HlsScratchOwnership scratchOwnership() {
        return scratchOwnership;
    }

    public LocalHlsPackagingResult packageLocalSource(Path sourceFile)
            throws IOException, InterruptedException, TimeoutException {
        return packageLocalSource(
                sourceFile,
                properties.defaultSegmentDurationSeconds(),
                HlsLadderPlanner.Below720Policy.SOURCE_FALLBACK_NO_UPSCALE,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        );
    }

    public LocalHlsPackagingResult packageLocalSource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy
    ) throws IOException, InterruptedException, TimeoutException {
        return packageLocalSource(sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, HlsEncodingProfile.COMPAT_H264_V1);
    }

    public LocalHlsPackagingResult packageLocalSource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsEncodingProfile encodingProfile
    ) throws IOException, InterruptedException, TimeoutException {
        return packageLocalSource(sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, encodingProfile, null);
    }

    public LocalHlsPackagingResult packageLocalSource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoInternal(
                sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, false, null, false, null, null, encodingProfile, effectiveX264Preset
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(Path sourceFile)
            throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(sourceFile, (HlsRequestedRenditions) null, HlsStorageKeyFormat.V2);
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(
                sourceFile,
                properties.defaultSegmentDurationSeconds(),
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                requestedRenditions,
                keyFormat,
                null,
                null
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            HlsPackagingProgressTracker progressTracker,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(
                sourceFile,
                properties.defaultSegmentDurationSeconds(),
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                requestedRenditions,
                keyFormat,
                progressTracker,
                cancelRequested
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(
                sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions, HlsStorageKeyFormat.V2, null, null
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            HlsPackagingProgressTracker progressTracker,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(
                sourceFile,
                segmentDurationSeconds,
                below720Policy,
                hdrPolicy,
                requestedRenditions,
                keyFormat,
                progressTracker,
                cancelRequested,
                HlsEncodingProfile.COMPAT_H264_V1
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            HlsPackagingProgressTracker progressTracker,
            BooleanSupplier cancelRequested,
            HlsEncodingProfile encodingProfile
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySource(
                sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions,
                keyFormat, progressTracker, cancelRequested, encodingProfile, null
        );
    }

    public LocalHlsPackagingResult packageVideoOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            HlsPackagingProgressTracker progressTracker,
            BooleanSupplier cancelRequested,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) throws IOException, InterruptedException, TimeoutException {
        boolean compactTierPaths = keyFormat == HlsStorageKeyFormat.V2;
        return packageVideoInternal(
                sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, true,
                requestedRenditions, compactTierPaths, progressTracker, cancelRequested, encodingProfile, effectiveX264Preset
        );
    }

    /**
     * Streaming-spool packaging result carrying the probed source, plan, remote verification,
     * complete artifact manifest, and bounded spool telemetry without retaining local binary segments.
     */
    public record SpoolVideoPackagingResult(
            HlsLadderPlanner.ProbedVideoSource probedSource,
            HlsLadderPlanner.HlsPackagingPlan plan,
            BoundedHlsSpoolUploader.SpoolCompletionResult spoolResult,
            long encodeElapsedMillis
    ) {
    }

    /**
     * Opt-in bounded concurrent spool packaging path (CP06-D / Corrective01 R1 &amp; R5):
     * initializes {@code progressTracker} using the single authoritative probe and selected ladder
     * plan (no extra FFprobe), runs FFmpeg with {@code -hls_flags independent_segments+temp_file}
     * while {@link BoundedHlsSpoolUploader} concurrently verifies (including per-tier pre-eviction
     * FFprobe codec/dimension validation), uploads, and evicts finalized binary segments under
     * scratch thresholds, enforces the LF-02 source stability barrier before uploading Stage 2/3
     * manifests, and defers attempt scratch cleanup if a blocked uploader reader has not exited.
     */
    public SpoolVideoPackagingResult packageVideoOnlySourceWithSpool(
            Path sourceFile,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            UUID videoAssetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            String trustedBucket,
            HlsSpoolUploaderProperties spoolProperties,
            HlsDualDestinationStoragePort storagePort,
            BooleanSupplier leaseKeepAlive,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            Runnable sourceStabilityBarrier,
            HlsPackagingProgressTracker progressTracker,
            Consumer<String> ffmpegProgressLineConsumer,
            Consumer<BoundedHlsSpoolUploader.SpoolMetricsSnapshot> spoolMetricsConsumer
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySourceWithSpool(
                sourceFile,
                requestedRenditions,
                keyFormat,
                videoAssetId,
                sourceVersionNumber,
                packageUuid,
                providerId,
                destination,
                trustedBucket,
                spoolProperties,
                storagePort,
                leaseKeepAlive,
                uploadLifecycleObserver,
                sourceStabilityBarrier,
                progressTracker,
                ffmpegProgressLineConsumer,
                spoolMetricsConsumer,
                properties.defaultSegmentDurationSeconds(),
                HlsEncodingProfile.COMPAT_H264_V1
        );
    }

    public SpoolVideoPackagingResult packageVideoOnlySourceWithSpool(
            Path sourceFile,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            UUID videoAssetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            String trustedBucket,
            HlsSpoolUploaderProperties spoolProperties,
            HlsDualDestinationStoragePort storagePort,
            BooleanSupplier leaseKeepAlive,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            Runnable sourceStabilityBarrier,
            HlsPackagingProgressTracker progressTracker,
            Consumer<String> ffmpegProgressLineConsumer,
            Consumer<BoundedHlsSpoolUploader.SpoolMetricsSnapshot> spoolMetricsConsumer,
            int segmentDurationSeconds,
            HlsEncodingProfile encodingProfile
    ) throws IOException, InterruptedException, TimeoutException {
        return packageVideoOnlySourceWithSpool(
                sourceFile,
                requestedRenditions,
                keyFormat,
                videoAssetId,
                sourceVersionNumber,
                packageUuid,
                providerId,
                destination,
                trustedBucket,
                spoolProperties,
                storagePort,
                leaseKeepAlive,
                uploadLifecycleObserver,
                sourceStabilityBarrier,
                progressTracker,
                ffmpegProgressLineConsumer,
                spoolMetricsConsumer,
                segmentDurationSeconds,
                encodingProfile,
                null
        );
    }

    public SpoolVideoPackagingResult packageVideoOnlySourceWithSpool(
            Path sourceFile,
            HlsRequestedRenditions requestedRenditions,
            HlsStorageKeyFormat keyFormat,
            UUID videoAssetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            String trustedBucket,
            HlsSpoolUploaderProperties spoolProperties,
            HlsDualDestinationStoragePort storagePort,
            BooleanSupplier leaseKeepAlive,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            Runnable sourceStabilityBarrier,
            HlsPackagingProgressTracker progressTracker,
            Consumer<String> ffmpegProgressLineConsumer,
            Consumer<BoundedHlsSpoolUploader.SpoolMetricsSnapshot> spoolMetricsConsumer,
            int segmentDurationSeconds,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");
        Objects.requireNonNull(spoolProperties, "spoolProperties cannot be null.");
        Objects.requireNonNull(storagePort, "storagePort cannot be null.");

        Path realSource = validateReadableSourceFile(sourceFile);
        Path scratchRoot = prepareScratchRootOutsideSource(realSource);

        if (progressTracker != null) {
            progressTracker.markProbingSource();
        }
        HlsLadderPlanner.ProbedVideoSource probed = sourceProbe.probeSource(realSource);
        boolean compactTierPaths = keyFormat == HlsStorageKeyFormat.V2;
        HlsLadderPlanner.HlsPackagingPlan plan = ladderPlanner.planVideoOnly(
                probed,
                segmentDurationSeconds,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                requestedRenditions,
                compactTierPaths,
                encodingProfile,
                effectiveX264Preset != null ? effectiveX264Preset : properties.x264Preset()
        );
        if (progressTracker != null) {
            List<String> tierLabels = plan.videoTiers().stream().map(HlsLadderPlanner.VideoTierSpec::label).toList();
            progressTracker.beginVideoEncode(probed.durationSeconds(), tierLabels);
        }
        Consumer<String> combinedProgressLineConsumer = combineConsumers(
                progressTracker != null ? progressTracker::acceptFfmpegProgressLine : null,
                ffmpegProgressLineConsumer
        );
        Consumer<BoundedHlsSpoolUploader.SpoolMetricsSnapshot> combinedMetricsConsumer = combineConsumers(
                progressTracker != null ? progressTracker::onSpoolMetrics : null,
                spoolMetricsConsumer
        );

        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                videoAssetId, sourceVersionNumber, packageUuid, providerId, destination, keyFormat
        );
        BoundedHlsSpoolUploader spoolUploader = new BoundedHlsSpoolUploader(spoolProperties, storagePort, verifier);

        try {
            return executionGate.execute(() -> executeGuardedAttemptWithDeferral(realSource, scratchRoot, (attemptDir, lease, deferCleanupFlag) -> {
                for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
                    Files.createDirectories(attemptDir.resolve(tier.relativeDir()));
                }
                BoundedHlsSpoolUploader.SpoolSession session = spoolUploader.startVideoOnlySession(
                        attemptDir,
                        plan,
                        identity,
                        trustedBucket,
                        leaseKeepAlive,
                        uploadLifecycleObserver,
                        combinedMetricsConsumer
                );
                try {
                    FfmpegHlsPackager.PackagingExecution exec = packager.packageToDirectory(
                            realSource,
                            attemptDir,
                            plan,
                            combinedProgressLineConsumer,
                            session::shouldCancelEncode
                    );
                    if (progressTracker != null) {
                        progressTracker.markUploadingVideo();
                    }
                    Runnable onVerificationStarted = progressTracker != null
                            ? () -> progressTracker.markVerifyingVideo(sourceStabilityBarrier != null)
                            : null;
                    BoundedHlsSpoolUploader.SpoolCompletionResult completed =
                            session.drainVerifyAndPublishManifests(sourceStabilityBarrier, onVerificationStarted);
                    runOrDeferSpoolAttemptCleanup(session, attemptDir, scratchRoot, lease, deferCleanupFlag);
                    return new SpoolVideoPackagingResult(probed, plan, completed, exec.elapsedMillis());
                } catch (CancellationException cancelEx) {
                    session.abortAndDrain(cancelEx);
                    if (!session.isCleanlyDrained()) {
                        runOrDeferSpoolAttemptCleanup(session, attemptDir, scratchRoot, lease, deferCleanupFlag);
                    }
                    Throwable spoolFailure = session.failureOrNull();
                    if (spoolFailure instanceof IOException ioe) {
                        throw ioe;
                    }
                    if (spoolFailure instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IOException("Concurrent HLS spool packaging cancelled: " + cancelEx.getMessage(), cancelEx);
                } catch (Throwable failure) {
                    session.abortAndDrain(failure);
                    if (!session.isCleanlyDrained()) {
                        runOrDeferSpoolAttemptCleanup(session, attemptDir, scratchRoot, lease, deferCleanupFlag);
                    }
                    throw failure;
                }
            }));
        } catch (IOException | InterruptedException | TimeoutException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Unexpected HLS streaming-spool packaging failure: " + e.getMessage(), e);
        }
    }

    private static <T> Consumer<T> combineConsumers(Consumer<T> first, Consumer<T> second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return value -> {
            first.accept(value);
            second.accept(value);
        };
    }

    private static void runOrDeferSpoolAttemptCleanup(
            BoundedHlsSpoolUploader.SpoolSession session,
            Path attemptDir,
            Path scratchRoot,
            HlsScratchOwnership.OwnershipLease lease,
            AtomicBoolean deferCleanupFlag
    ) throws IOException {
        if (session.isCleanlyDrained()) {
            deleteAttemptDirectorySafely(attemptDir, scratchRoot);
            lease.releaseAndDeleteMarker();
            return;
        }
        // Corrective01 R5: Never delete attemptDir or release scratch ownership lease while a blocked
        // uploader thread still reads local scratch files; defer cleanup strictly until final exit.
        deferCleanupFlag.set(true);
        session.runOrDeferScratchCleanup(() -> {
            boolean failed = false;
            try {
                deleteAttemptDirectorySafely(attemptDir, scratchRoot);
            } catch (IOException | RuntimeException ex) {
                failed = true;
                log.warn("Deferred HLS spool scratch cleanup failed for [{}]: {}",
                        attemptDir.getFileName(), ex.getMessage());
            } finally {
                try {
                    if (failed) {
                        lease.releaseKeepMarker();
                    } else {
                        lease.releaseAndDeleteMarker();
                    }
                } catch (IOException | RuntimeException releaseEx) {
                    log.warn("Deferred HLS spool ownership lease release failed for [{}]: {}",
                            attemptDir.getFileName(), releaseEx.getMessage());
                }
            }
        });
    }

    public LocalHlsAudioPackagingResult packageAudioOnlySource(Path sourceFile)
            throws IOException, InterruptedException, TimeoutException {
        return packageAudioOnlySource(
                sourceFile,
                properties.defaultSegmentDurationSeconds(),
                0,
                null,
                HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS
        );
    }

    public LocalHlsAudioPackagingResult packageAudioOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            int selectedAudioStreamIndex,
            Double targetVideoDurationSeconds,
            double maxDurationDriftSeconds
    ) throws IOException, InterruptedException, TimeoutException {
        return packageAudioOnlySource(
                sourceFile,
                segmentDurationSeconds,
                selectedAudioStreamIndex,
                targetVideoDurationSeconds,
                maxDurationDriftSeconds,
                null
        );
    }

    public LocalHlsAudioPackagingResult packageAudioOnlySource(
            Path sourceFile,
            int segmentDurationSeconds,
            int selectedAudioStreamIndex,
            Double targetVideoDurationSeconds,
            double maxDurationDriftSeconds,
            BooleanSupplier cancelRequested
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");

        if (cancelRequested != null && cancelRequested.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Audio HLS packaging cancelled before probe.");
        }
        Path realSource = validateReadableSourceFile(sourceFile);
        Path scratchRoot = prepareScratchRootOutsideSource(realSource);

        FfprobeMediaSourceProbe.ProbedAudioSource probed = sourceProbe.probeAudioSource(realSource, selectedAudioStreamIndex);
        HlsLadderPlanner.AudioPackagingPlan plan = ladderPlanner.planAudioOnly(
                probed,
                segmentDurationSeconds,
                targetVideoDurationSeconds,
                maxDurationDriftSeconds
        );
        if (cancelRequested != null && cancelRequested.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Audio HLS packaging cancelled before FFmpeg encode.");
        }

        try {
            return executionGate.execute(() -> executeGuardedAttempt(realSource, scratchRoot, (attemptDir, lease) -> {
                FfmpegHlsPackager.AudioPackagingExecution exec = packager.packageAudioToDirectory(
                        realSource, attemptDir, plan, null, cancelRequested
                );
                LocalHlsPackageVerifier.LocalAudioVerificationReport report = verifier.verifyAudioOnly(attemptDir, plan);
                return new LocalHlsAudioPackagingResult(
                        attemptDir,
                        scratchRoot,
                        probed,
                        plan,
                        exec.command(),
                        exec.elapsedMillis(),
                        report,
                        LocalFfmpegHlsPackagingEngine::deleteAttemptDirectorySafely,
                        lease
                );
            }));
        } catch (IOException | InterruptedException | TimeoutException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Unexpected HLS audio packaging engine failure: " + e.getMessage(), e);
        }
    }

    private LocalHlsPackagingResult packageVideoInternal(
            Path sourceFile,
            int segmentDurationSeconds,
            HlsLadderPlanner.Below720Policy below720Policy,
            HlsLadderPlanner.HdrPolicy hdrPolicy,
            boolean videoOnly,
            HlsRequestedRenditions requestedRenditions,
            boolean compactTierPaths,
            HlsPackagingProgressTracker progressTracker,
            BooleanSupplier cancelRequested,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");
        Objects.requireNonNull(below720Policy, "below720Policy cannot be null.");
        Objects.requireNonNull(hdrPolicy, "hdrPolicy cannot be null.");

        Path realSource = validateReadableSourceFile(sourceFile);
        Path scratchRoot = prepareScratchRootOutsideSource(realSource);

        if (progressTracker != null) {
            progressTracker.markProbingSource();
        }
        // Probe and plan before waiting on the heavy encode permit so unsupported inputs fail fast
        HlsLadderPlanner.ProbedVideoSource probed = sourceProbe.probeSource(realSource);
        HlsEncodingProfile resolvedProfile = HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
        String resolvedPreset = effectiveX264Preset != null
                ? effectiveX264Preset
                : resolvedProfile.resolveX264Preset(properties.x264Preset());
        HlsLadderPlanner.HlsPackagingPlan plan = videoOnly
                ? ladderPlanner.planVideoOnly(probed, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions, compactTierPaths, resolvedProfile, resolvedPreset)
                : ladderPlanner.plan(probed, segmentDurationSeconds, below720Policy, hdrPolicy, resolvedProfile, resolvedPreset);

        if (progressTracker != null) {
            List<String> tierLabels = plan.videoTiers().stream().map(HlsLadderPlanner.VideoTierSpec::label).toList();
            progressTracker.beginVideoEncode(probed.durationSeconds(), tierLabels);
        }

        try {
            return executionGate.execute(() -> executeGuardedAttempt(realSource, scratchRoot, (attemptDir, lease) -> {
                FfmpegHlsPackager.PackagingExecution exec = (progressTracker != null || cancelRequested != null)
                        ? packager.packageToDirectory(
                                realSource,
                                attemptDir,
                                plan,
                                progressTracker != null ? progressTracker::acceptFfmpegProgressLine : null,
                                cancelRequested
                        )
                        : packager.packageToDirectory(realSource, attemptDir, plan);
                if (progressTracker != null) {
                    progressTracker.markVerifyingVideo(false);
                }
                LocalHlsPackageVerifier.LocalHlsVerificationReport report =
                        verifier.verify(attemptDir, plan);
                return new LocalHlsPackagingResult(
                        attemptDir,
                        scratchRoot,
                        probed,
                        plan,
                        exec.command(),
                        exec.elapsedMillis(),
                        report,
                        LocalFfmpegHlsPackagingEngine::deleteAttemptDirectorySafely,
                        lease
                );
            }));
        } catch (IOException | InterruptedException | TimeoutException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Unexpected HLS packaging engine failure: " + e.getMessage(), e);
        }
    }

    private Path validateReadableSourceFile(Path sourceFile) throws IOException {
        Path normalizedSource = sourceFile.toAbsolutePath().normalize();
        if (!Files.exists(normalizedSource) || !Files.isRegularFile(normalizedSource) || !Files.isReadable(normalizedSource)) {
            throw new IOException("Authorized local source file is missing or unreadable: " + normalizedSource);
        }
        if (Files.size(normalizedSource) <= 0) {
            throw new IOException("Authorized local source file is empty: " + normalizedSource);
        }
        return normalizedSource.toRealPath();
    }

    private Path prepareScratchRootOutsideSource(Path realSource) throws IOException {
        Path scratchRoot = ensureValidScratchRoot();
        if (realSource.startsWith(scratchRoot)) {
            throw new IllegalArgumentException(
                    "Source file must not reside inside HLS packaging scratchRoot [" + scratchRoot + "]: " + realSource
            );
        }
        ensureSufficientScratchSpace(scratchRoot);
        return scratchRoot;
    }

    @FunctionalInterface
    private interface GuardedAttemptBody<R> {
        R run(Path attemptDir, HlsScratchOwnership.OwnershipLease lease)
                throws IOException, InterruptedException, TimeoutException;
    }

    @FunctionalInterface
    private interface DeferrableGuardedAttemptBody<R> {
        R run(Path attemptDir, HlsScratchOwnership.OwnershipLease lease, AtomicBoolean deferCleanupFlag)
                throws IOException, InterruptedException, TimeoutException;
    }

    private <R> R executeGuardedAttempt(
            Path realSource,
            Path realScratchRoot,
            GuardedAttemptBody<R> body
    ) throws IOException, InterruptedException, TimeoutException {
        return executeGuardedAttemptWithDeferral(
                realSource, realScratchRoot, (attemptDir, lease, deferFlag) -> body.run(attemptDir, lease)
        );
    }

    private <R> R executeGuardedAttemptWithDeferral(
            Path realSource,
            Path realScratchRoot,
            DeferrableGuardedAttemptBody<R> body
    ) throws IOException, InterruptedException, TimeoutException {
        ensureSufficientScratchSpace(realScratchRoot);

        Path attemptDir = Files.createTempDirectory(realScratchRoot, ATTEMPT_DIR_PREFIX).toRealPath();
        HlsScratchOwnership.OwnershipLease ownershipLease = null;
        boolean succeeded = false;
        AtomicBoolean cleanupDeferredToActiveReaders = new AtomicBoolean(false);
        Throwable primaryFailure = null;
        try {
            ownershipLease = scratchOwnership.acquireForPackagingAttempt(realScratchRoot, attemptDir, null);
            if (realSource.startsWith(attemptDir)) {
                throw new IllegalStateException("Attempt output directory overlaps source file.");
            }
            R result = body.run(attemptDir, ownershipLease, cleanupDeferredToActiveReaders);
            succeeded = true;
            return result;
        } catch (Throwable failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (!succeeded && !cleanupDeferredToActiveReaders.get()) {
                boolean cleanupFailed = false;
                try {
                    deleteAttemptDirectorySafely(attemptDir, realScratchRoot);
                } catch (IOException | RuntimeException cleanupEx) {
                    cleanupFailed = true;
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(cleanupEx);
                    } else {
                        throw cleanupEx;
                    }
                } finally {
                    if (ownershipLease != null) {
                        try {
                            if (cleanupFailed) {
                                ownershipLease.releaseKeepMarker();
                            } else {
                                ownershipLease.releaseAndDeleteMarker();
                            }
                        } catch (IOException | RuntimeException releaseEx) {
                            if (primaryFailure != null) {
                                primaryFailure.addSuppressed(releaseEx);
                            }
                        }
                    }
                }
            }
        }
    }

    private Path ensureValidScratchRoot() throws IOException {
        Path configured = properties.scratchRootDir().toAbsolutePath().normalize();
        HlsPackagingProperties.validateScratchRootOutsideWorktree(configured);
        rejectUnsafeScratchLinkOrJunction(configured);

        Files.createDirectories(configured);
        Path realScratch = configured.toRealPath();
        HlsPackagingProperties.validateScratchRootOutsideWorktree(realScratch);
        if (!Files.isDirectory(realScratch, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(realScratch)) {
            throw new IOException("Scratch root directory is not writable: " + realScratch);
        }
        return realScratch;
    }

    private static void rejectUnsafeScratchLinkOrJunction(Path configured) throws IOException {
        if (!Files.exists(configured, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(configured)) {
            throw new IOException("Scratch root directory must not be a symbolic link: " + configured);
        }
        BasicFileAttributes attrs = Files.readAttributes(configured, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isOther()) {
            Path realConfigured = configured.toRealPath();
            if (!realConfigured.toString().equalsIgnoreCase(configured.toString())) {
                throw new IOException(
                        "Scratch root directory must not be a junction/reparse alias: "
                                + configured + " -> " + realConfigured
                );
            }
        }
    }

    private void ensureSufficientScratchSpace(Path realScratchRoot) throws IOException {
        long minRequired = properties.minFreeScratchBytes();
        if (minRequired <= 0) {
            return;
        }
        FileStore store = Files.getFileStore(realScratchRoot);
        long usable = store.getUsableSpace();
        if (usable < minRequired) {
            throw new IOException(
                    "Insufficient usable scratch disk space in [" + realScratchRoot + "]: available="
                            + usable + " bytes, required=" + minRequired + " bytes."
            );
        }
    }

    static void deleteAttemptDirectorySafely(Path attemptDir, Path scratchRoot) throws IOException {
        if (attemptDir == null || scratchRoot == null) {
            return;
        }
        Path normAttempt = attemptDir.toAbsolutePath().normalize();
        Path normScratch = scratchRoot.toAbsolutePath().normalize();
        if (normAttempt.equals(normScratch)
                || !normAttempt.startsWith(normScratch)
                || !normAttempt.getFileName().toString().startsWith(ATTEMPT_DIR_PREFIX)
                || (normAttempt.getParent() != null && !normAttempt.getParent().equals(normScratch))
                || Files.isSymbolicLink(normAttempt)
                || Files.isSymbolicLink(normScratch)) {
            throw new IllegalArgumentException(
                    "Refusing unsafe HLS cleanup outside isolated attempt prefix: attempt="
                            + normAttempt + ", scratch=" + normScratch
            );
        }
        rejectUnsafeScratchLinkOrJunction(normScratch);
        HlsPackagingProperties.validateScratchRootOutsideWorktree(normScratch);
        if (!Files.exists(normAttempt, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        BasicFileAttributes attemptAttrs =
                Files.readAttributes(normAttempt, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attemptAttrs.isSymbolicLink() || attemptAttrs.isOther()) {
            Path realAttempt = normAttempt.toRealPath();
            if (attemptAttrs.isSymbolicLink() || !realAttempt.toString().equalsIgnoreCase(normAttempt.toString())) {
                throw new IllegalArgumentException(
                        "Refusing unsafe HLS cleanup on symlink or junction attempt directory: " + normAttempt
                );
            }
        }
        if (!attemptAttrs.isDirectory()) {
            throw new IllegalArgumentException("Refusing HLS cleanup on non-directory attempt path: " + normAttempt);
        }
        Path realAttempt = normAttempt.toRealPath();
        Path realScratch = normScratch.toRealPath();
        if (realAttempt.equals(realScratch)
                || !realAttempt.startsWith(realScratch)
                || !realScratch.equals(realAttempt.getParent())) {
            throw new IllegalArgumentException(
                    "Refusing unsafe HLS cleanup outside verified real scratch root: attempt="
                            + realAttempt + ", scratch=" + realScratch
            );
        }
        Files.walkFileTree(normAttempt, EnumSet.noneOf(FileVisitOption.class), MAX_CLEANUP_WALK_DEPTH, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new IllegalArgumentException(
                            "Refusing traversal of symbolic link directory during HLS cleanup: " + dir
                    );
                }
                if (attrs.isOther()) {
                    Path realDir = dir.toRealPath();
                    if (!realDir.toString().equalsIgnoreCase(dir.toAbsolutePath().normalize().toString())) {
                        throw new IllegalArgumentException(
                                "Refusing traversal of junction/reparse directory during HLS cleanup: " + dir
                        );
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new IllegalArgumentException(
                            "Refusing deletion of symbolic link inside HLS cleanup: " + file
                    );
                }
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
