package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.StorageKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Bounded concurrent HLS artifact spool uploader (CP06-D).
 *
 * <p>Concurrently scans an active FFmpeg scratch directory for finalized fMP4 binary artifacts
 * ({@code init*.mp4} and {@code seg_*.m4s}, strictly ignoring {@code *.tmp} and {@code *.m3u8}),
 * verifies each artifact locally using the exact ISO-BMFF &amp; SHA-256 verification rules before
 * uploading it to R2 via create-only {@code If-None-Match: *}, and evicts each local binary file
 * strictly AFTER {@link ArtifactSpoolState#UPLOADED_REMOTE} is confirmed.
 *
 * <p><strong>Honest Backpressure &amp; Overload-Abort Threshold (R5):</strong> Because FFmpeg writes to
 * local scratch asynchronously, a Java queue alone cannot pause FFmpeg's disk writes. This spool
 * tracks actual on-disk scratch bytes on every scan tick; {@link HlsSpoolUploaderProperties#hardSpoolCapBytes()}
 * acts as an <em>overload-abort threshold</em> (not a hard physical cap), since scanner delay,
 * open {@code .tmp} files, pending discovery, and in-flight segment bytes may momentarily overshoot
 * the threshold before FFmpeg terminates cleanly and all uploaders drain.
 *
 * <p><strong>Verification Equivalence (R3 — Bounded Multi-Segment FFprobe Windows):</strong>
 * Each rendition's original {@code init*.mp4} is verified and retained locally (~1 KB/tier,
 * counted in scratch accounting) while finalized media segments accumulate into bounded per-tier
 * verification windows ({@code verificationWindowSegments} / {@code verificationWindowMaxBytes}).
 * Every window (including partial final windows) is probed with real {@code ffprobe} against the
 * tier's retained {@code init*.mp4} before any segment in that window is queued for upload or
 * evicted, binding per-segment evidence to exact {@code packageUuid}, {@code attemptToken},
 * rendition, {@code init} SHA-256, and ISO-BMFF {@code tfdt} decode time.
 *
 * <p><strong>Post-Encode LF-02 Barrier &amp; Stage 2/3 Ordering (R6):</strong> Media playlists
 * ({@code *\/playlist.m3u8}) and {@code master.m3u8} are never uploaded during encode. They are
 * verified and uploaded strictly AFTER FFmpeg exits 0, all Stage 1 binaries drain to
 * {@code UPLOADED_REMOTE}, lease fencing is re-checked, and the LF-02 post-encode source stability
 * check succeeds. Withholding manifests prevents ordinary playlist playback but does not provide
 * access control over objects already stored in a public bucket.
 */
public final class BoundedHlsSpoolUploader {

    private static final Logger log = LoggerFactory.getLogger(BoundedHlsSpoolUploader.class);
    private static final int MAX_WALK_DEPTH = 4;
    private static final long DEFAULT_SHUTDOWN_GRACE_MILLIS = 5_000L;
    private static final AtomicInteger WORKER_THREAD_SEQ = new AtomicInteger();

    /**
     * Explicit lifecycle state for every Stage 1 binary artifact tracked by the spool.
     */
    public enum ArtifactSpoolState {
        DISCOVERED,
        PENDING_VERIFICATION,
        VERIFIED_LOCAL,
        UPLOADING,
        UPLOADED_REMOTE,
        EVICTED
    }

    /**
     * Immutable metrics snapshot for benchmarking, diagnostics, and CP06-E1 progress telemetry.
     */
    public record SpoolMetricsSnapshot(
            int uploadedFiles,
            long uploadedBytes,
            int evictedFiles,
            int pendingQueueSize,
            int inFlightUploads,
            long currentScratchBytes,
            long peakScratchBytes,
            Map<String, Integer> uploadedSegmentsByTier,
            Map<String, Integer> finalizedSegmentsByTier,
            boolean hardCapTriggered,
            int ffprobeInvocationCount,
            long ffprobeTotalWallMillis,
            long peakVerificationRetainedBytes,
            long peakUploadQueuedBytes,
            long peakInFlightBytes,
            boolean encodeUploadOverlapObserved
    ) {
        public SpoolMetricsSnapshot(
                int uploadedFiles,
                long uploadedBytes,
                int evictedFiles,
                int pendingQueueSize,
                int inFlightUploads,
                long currentScratchBytes,
                long peakScratchBytes,
                Map<String, Integer> uploadedSegmentsByTier,
                Map<String, Integer> finalizedSegmentsByTier,
                boolean hardCapTriggered
        ) {
            this(
                    uploadedFiles,
                    uploadedBytes,
                    evictedFiles,
                    pendingQueueSize,
                    inFlightUploads,
                    currentScratchBytes,
                    peakScratchBytes,
                    uploadedSegmentsByTier,
                    finalizedSegmentsByTier,
                    hardCapTriggered,
                    0,
                    0L,
                    0L,
                    0L,
                    0L,
                    false
            );
        }
    }

    /**
     * Final verified spool result ready for durable READY metadata publication.
     */
    public record SpoolCompletionResult(
            HlsTypedPackageManifest manifest,
            HlsTypedPackageVerification verification,
            LocalHlsPackageVerifier.LocalHlsVerificationReport localReport,
            SpoolMetricsSnapshot finalMetrics,
            Map<String, ArtifactSpoolState> finalArtifactStates
    ) {
    }

    /**
     * Injectable single-artifact upload callback (production delegates to
     * {@link HlsDualDestinationStoragePort#putImmutableTypedArtifact}).
     */
    @FunctionalInterface
    public interface SingleArtifactUploader {
        void upload(
                HlsStorageDestination destination,
                String bucketName,
                HlsTypedArtifactDescriptor descriptor,
                Path localFilePath,
                BooleanSupplier abortCheck
        );
    }

    private record QueuedArtifact(
            String relativePath,
            Path realFilePath,
            HlsTypedArtifactDescriptor descriptor,
            String tierLabel,
            boolean initSegment,
            boolean evictAfterUpload,
            Long bmffTfdtDecodeTime,
            String initRelativePath,
            String initSha256Hex,
            boolean ffprobeVerified,
            int verificationWindowIndex,
            int windowPacketCount,
            double windowDurationSeconds,
            String verifiedProfile,
            int verifiedLevelIdc,
            String verifiedPixelFormat,
            double verifiedFrameRate,
            int verifiedMaxRefFrames,
            String verifiedCodecString
    ) {
    }

    private record RetainedInitArtifact(
            String relativePath,
            Path realFilePath,
            String fileName,
            HlsTypedArtifactDescriptor descriptor,
            String tierLabel,
            QueuedArtifact uploadItem,
            AtomicBoolean enqueuedForUpload
    ) {
    }

    private record PendingSegment(
            String relativePath,
            Path realFilePath,
            String fileName,
            HlsTypedArtifactDescriptor descriptor,
            String tierLabel,
            Long bmffTfdtDecodeTime
    ) {
    }

    private static final class TierVerificationWindow {
        private final List<PendingSegment> segments = new ArrayList<>();
        private long totalBytes = 0L;
        private int nextWindowIndex = 0;

        void add(PendingSegment seg) {
            segments.add(seg);
            totalBytes += seg.descriptor().sizeBytes();
        }

        boolean isEmpty() {
            return segments.isEmpty();
        }

        int size() {
            return segments.size();
        }

        long totalBytes() {
            return totalBytes;
        }

        int nextWindowIndex() {
            return nextWindowIndex;
        }

        List<PendingSegment> drain() {
            List<PendingSegment> copy = List.copyOf(segments);
            segments.clear();
            totalBytes = 0L;
            nextWindowIndex++;
            return copy;
        }
    }

    private final HlsSpoolUploaderProperties properties;
    private final HlsDualDestinationStoragePort storagePort;
    private final SingleArtifactUploader artifactUploader;
    private final LocalHlsPackageVerifier verifier;
    private final long maxSingleObjectBytes;
    private final int maxObjectCount;
    private final long shutdownGraceMillis;

    public BoundedHlsSpoolUploader(
            HlsSpoolUploaderProperties properties,
            HlsDualDestinationStoragePort storagePort,
            LocalHlsPackageVerifier verifier
    ) {
        this(
                properties,
                storagePort,
                storagePort::putImmutableTypedArtifact,
                verifier,
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT,
                DEFAULT_SHUTDOWN_GRACE_MILLIS
        );
    }

    public BoundedHlsSpoolUploader(
            HlsSpoolUploaderProperties properties,
            HlsDualDestinationStoragePort storagePort,
            SingleArtifactUploader artifactUploader,
            LocalHlsPackageVerifier verifier,
            long maxSingleObjectBytes,
            int maxObjectCount
    ) {
        this(
                properties,
                storagePort,
                artifactUploader,
                verifier,
                maxSingleObjectBytes,
                maxObjectCount,
                DEFAULT_SHUTDOWN_GRACE_MILLIS
        );
    }

    BoundedHlsSpoolUploader(
            HlsSpoolUploaderProperties properties,
            HlsDualDestinationStoragePort storagePort,
            SingleArtifactUploader artifactUploader,
            LocalHlsPackageVerifier verifier,
            long maxSingleObjectBytes,
            int maxObjectCount,
            long shutdownGraceMillis
    ) {
        this.properties = Objects.requireNonNull(properties, "HlsSpoolUploaderProperties cannot be null.");
        this.storagePort = Objects.requireNonNull(storagePort, "HlsDualDestinationStoragePort cannot be null.");
        this.artifactUploader = Objects.requireNonNull(artifactUploader, "SingleArtifactUploader cannot be null.");
        this.verifier = Objects.requireNonNull(verifier, "LocalHlsPackageVerifier cannot be null.");
        if (maxSingleObjectBytes <= 0L) {
            throw new IllegalArgumentException("maxSingleObjectBytes must be > 0.");
        }
        if (maxObjectCount < HlsTypedPackageManifest.MIN_MASTER_PACKAGE_OBJECT_COUNT) {
            throw new IllegalArgumentException("maxObjectCount too small: " + maxObjectCount);
        }
        this.maxSingleObjectBytes = maxSingleObjectBytes;
        this.maxObjectCount = maxObjectCount;
        this.shutdownGraceMillis = Math.max(50L, shutdownGraceMillis);
    }

    /**
     * Active streaming spool session bound to one FFmpeg encode attempt directory.
     */
    public SpoolSession startVideoOnlySession(
            Path packageRoot,
            HlsLadderPlanner.HlsPackagingPlan plan,
            HlsTypedPackageIdentity identity,
            String trustedBucket,
            BooleanSupplier leaseKeepAlive,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            Consumer<SpoolMetricsSnapshot> metricsConsumer
    ) throws IOException {
        Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");
        Objects.requireNonNull(identity, "identity cannot be null.");
        if (identity.packageMode() != HlsPackageMode.VIDEO_ONLY || plan.includeAudio()) {
            throw new IllegalArgumentException("BoundedHlsSpoolUploader.startVideoOnlySession requires VIDEO_ONLY plan.");
        }
        if (!Files.isDirectory(packageRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(packageRoot)) {
            throw new IOException("Spool packageRoot must be a real non-symlink directory: " + packageRoot);
        }
        Path realRoot = packageRoot.toRealPath();
        return new SpoolSession(
                realRoot,
                plan,
                identity,
                trustedBucket,
                leaseKeepAlive != null ? leaseKeepAlive : () -> true,
                uploadLifecycleObserver != null ? uploadLifecycleObserver : HlsPhysicalUploadLifecycleObserver.NO_OP,
                metricsConsumer
        );
    }

    public final class SpoolSession implements AutoCloseable {
        private final Path realRoot;
        private final HlsLadderPlanner.HlsPackagingPlan plan;
        private final HlsTypedPackageIdentity identity;
        private final String trustedBucket;
        private final BooleanSupplier leaseKeepAlive;
        private final Consumer<SpoolMetricsSnapshot> metricsConsumer;
        private final Map<String, String> tierLabelByDir;
        private final Map<String, HlsLadderPlanner.VideoTierSpec> tierSpecByDir;
        private final String attemptToken = java.util.UUID.randomUUID().toString();

        private final BlockingQueue<QueuedArtifact> uploadQueue;
        private final ConcurrentHashMap<String, ArtifactSpoolState> stateByRelPath = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, HlsTypedArtifactDescriptor> uploadedDescriptors = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, LocalHlsPackageVerifier.VerifiedSpoolBinary> verifiedBinaries = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicInteger> uploadedSegmentsByTier = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicInteger> finalizedSegmentsByTier = new ConcurrentHashMap<>();
        private final Map<String, RetainedInitArtifact> retainedInitByDir = new LinkedHashMap<>();
        private final Map<String, TierVerificationWindow> verificationWindowByDir = new LinkedHashMap<>();

        private final AtomicBoolean encodeFinished = new AtomicBoolean(false);
        private final AtomicBoolean abortRequested = new AtomicBoolean(false);
        private final AtomicBoolean hardCapTriggered = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean closeSignaled = new AtomicBoolean(false);
        private final AtomicBoolean lifecycleReleased = new AtomicBoolean(false);
        private final AtomicBoolean cleanlyDrained = new AtomicBoolean(false);
        private final AtomicInteger activePhysicalWorkers = new AtomicInteger(0);
        private final AtomicInteger activeLocalReaders = new AtomicInteger(0);
        private final AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        private final Object shutdownOwnershipLock = new Object();
        private Runnable deferredCleanupAction = null;
        private boolean deferredCleanupExecuted = false;

        private final AtomicInteger uploadedFiles = new AtomicInteger(0);
        private final AtomicLong uploadedBytes = new AtomicLong(0L);
        private final AtomicInteger evictedFiles = new AtomicInteger(0);
        private final AtomicInteger inFlightUploads = new AtomicInteger(0);
        private final AtomicLong currentScratchBytes = new AtomicLong(0L);
        private final AtomicLong peakScratchBytes = new AtomicLong(0L);
        private final AtomicInteger ffprobeInvocationCount = new AtomicInteger(0);
        private final AtomicLong ffprobeTotalWallMillis = new AtomicLong(0L);
        private final AtomicLong currentVerificationRetainedBytes = new AtomicLong(0L);
        private final AtomicLong peakVerificationRetainedBytes = new AtomicLong(0L);
        private final AtomicLong currentUploadQueuedBytes = new AtomicLong(0L);
        private final AtomicLong peakUploadQueuedBytes = new AtomicLong(0L);
        private final AtomicLong currentInFlightBytes = new AtomicLong(0L);
        private final AtomicLong peakInFlightBytes = new AtomicLong(0L);
        private final AtomicBoolean encodeUploadOverlapObserved = new AtomicBoolean(false);

        private final HlsPhysicalUploadLifecycleObserver.PhysicalUploadHandle lifecycleHandle;
        private final ExecutorService uploaderPool;
        private final ExecutorService scannerExecutor;
        private final List<Future<?>> uploaderFutures = new ArrayList<>();
        private final Future<?> scannerFuture;

        private SpoolSession(
                Path realRoot,
                HlsLadderPlanner.HlsPackagingPlan plan,
                HlsTypedPackageIdentity identity,
                String trustedBucket,
                BooleanSupplier leaseKeepAlive,
                HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
                Consumer<SpoolMetricsSnapshot> metricsConsumer
        ) {
            this.realRoot = realRoot;
            this.plan = plan;
            this.identity = identity;
            this.trustedBucket = Objects.requireNonNull(trustedBucket, "trustedBucket cannot be null.");
            this.leaseKeepAlive = leaseKeepAlive;
            this.metricsConsumer = metricsConsumer;
            Map<String, String> dirMap = new HashMap<>();
            Map<String, HlsLadderPlanner.VideoTierSpec> specMap = new HashMap<>();
            for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
                dirMap.put(tier.relativeDir(), tier.label());
                specMap.put(tier.relativeDir(), tier);
                uploadedSegmentsByTier.put(tier.label(), new AtomicInteger(0));
                finalizedSegmentsByTier.put(tier.label(), new AtomicInteger(0));
                verificationWindowByDir.put(tier.relativeDir(), new TierVerificationWindow());
            }
            this.tierLabelByDir = Map.copyOf(dirMap);
            this.tierSpecByDir = Map.copyOf(specMap);
            this.uploadQueue = new LinkedBlockingQueue<>(properties.maxPendingSegments());

            this.lifecycleHandle = uploadLifecycleObserver.onUploadStarted();
            this.uploaderPool = Executors.newFixedThreadPool(properties.maxInFlightUploads(), r -> {
                Thread t = new Thread(r, "hls-spool-up-" + WORKER_THREAD_SEQ.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
            this.scannerExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hls-spool-scan-" + WORKER_THREAD_SEQ.incrementAndGet());
                t.setDaemon(true);
                return t;
            });

            for (int i = 0; i < properties.maxInFlightUploads(); i++) {
                activePhysicalWorkers.incrementAndGet();
                uploaderFutures.add(uploaderPool.submit(() -> {
                    try {
                        uploaderLoop();
                    } finally {
                        activePhysicalWorkers.decrementAndGet();
                        releaseLifecycleAndCleanupIfIdle();
                    }
                }));
            }
            activePhysicalWorkers.incrementAndGet();
            this.scannerFuture = scannerExecutor.submit(() -> {
                try {
                    scannerLoop();
                } finally {
                    activePhysicalWorkers.decrementAndGet();
                    releaseLifecycleAndCleanupIfIdle();
                }
            });
        }

        /**
         * Cooperative cancellation signal polled by {@link BoundedSubprocessRunner#executeStreaming}
         * so FFmpeg is terminated cleanly if upload fails, hard scratch cap is exceeded, or lease is lost.
         */
        public boolean shouldCancelEncode() {
            if (abortRequested.get() || Thread.currentThread().isInterrupted()) {
                return true;
            }
            if (!leaseKeepAlive.getAsBoolean()) {
                triggerAbort(new IllegalStateException("Lease lost or cancelled during concurrent HLS spool encode."));
                return true;
            }
            return false;
        }

        public SpoolMetricsSnapshot metricsSnapshot() {
            Map<String, Integer> perTierUploaded = new LinkedHashMap<>();
            Map<String, Integer> perTierFinalized = new LinkedHashMap<>();
            for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
                AtomicInteger up = uploadedSegmentsByTier.get(tier.label());
                AtomicInteger fin = finalizedSegmentsByTier.get(tier.label());
                perTierUploaded.put(tier.label(), up != null ? up.get() : 0);
                perTierFinalized.put(tier.label(), fin != null ? fin.get() : 0);
            }
            return new SpoolMetricsSnapshot(
                    uploadedFiles.get(),
                    uploadedBytes.get(),
                    evictedFiles.get(),
                    uploadQueue.size(),
                    inFlightUploads.get(),
                    currentScratchBytes.get(),
                    peakScratchBytes.get(),
                    Collections.unmodifiableMap(perTierUploaded),
                    Collections.unmodifiableMap(perTierFinalized),
                    hardCapTriggered.get(),
                    ffprobeInvocationCount.get(),
                    ffprobeTotalWallMillis.get(),
                    peakVerificationRetainedBytes.get(),
                    peakUploadQueuedBytes.get(),
                    peakInFlightBytes.get(),
                    encodeUploadOverlapObserved.get()
            );
        }

        public Throwable failureOrNull() {
            return firstFailure.get();
        }

        /**
         * Returns {@code true} iff every scanner and uploader worker thread has terminated and
         * zero local file readers remain active. When {@code false} after {@link #close()},
         * admission/physical-upload ownership and local attempt scratch cleanup remain safely
         * deferred until the final active reader thread exits.
         */
        public boolean isCleanlyDrained() {
            return cleanlyDrained.get()
                    && activePhysicalWorkers.get() == 0
                    && activeLocalReaders.get() == 0;
        }

        /**
         * Registers a scratch-cleanup action to execute strictly after zero active spool readers
         * and worker threads remain (Corrective01 R5). If the session is already completely idle,
         * executes immediately; otherwise defers execution to the final exiting worker thread.
         */
        public boolean runOrDeferScratchCleanup(Runnable cleanupAction) {
            Objects.requireNonNull(cleanupAction, "cleanupAction cannot be null.");
            boolean runImmediately = false;
            synchronized (shutdownOwnershipLock) {
                if (deferredCleanupExecuted) {
                    return true;
                }
                if (closeSignaled.get() && activePhysicalWorkers.get() == 0 && activeLocalReaders.get() == 0) {
                    deferredCleanupExecuted = true;
                    runImmediately = true;
                } else {
                    deferredCleanupAction = cleanupAction;
                }
            }
            if (runImmediately) {
                cleanupAction.run();
                return true;
            }
            return false;
        }

        public SpoolCompletionResult drainVerifyAndPublishManifests(Runnable sourceStabilityBarrier) throws IOException {
            return drainVerifyAndPublishManifests(sourceStabilityBarrier, null);
        }

        public SpoolCompletionResult drainVerifyAndPublishManifests(
                Runnable sourceStabilityBarrier,
                Runnable onVerificationStarted
        ) throws IOException {
            try {
                encodeFinished.set(true);
                awaitScannerAndUploadersDrained();
                rethrowIfFailed();

                // Now that ALL bounded verification windows have completed and ALL Stage 1 init/segment
                // uploads have drained to UPLOADED_REMOTE with zero active readers, evict retained init*.mp4 files.
                evictRetainedInitsAfterFinalDrain();

                if (!leaseKeepAlive.getAsBoolean()) {
                    throw new IllegalStateException("Worker lease lost after spool drain; aborting before Stage 2/3 manifest upload.");
                }
                // LF-02 post-encode stability barrier MUST run BEFORE uploading playlists/master or committing READY
                if (sourceStabilityBarrier != null) {
                    sourceStabilityBarrier.run();
                }
                if (onVerificationStarted != null) {
                    onVerificationStarted.run();
                }

                // Verify finalized playlists & master.m3u8 requiring per-segment bounded-window ffprobe
                // evidence bound to exact packageUuid, attemptToken, tier, and init SHA-256.
                LocalHlsPackageVerifier.LocalHlsVerificationReport report =
                        verifier.verifySpoolFinalizedVideoManifests(
                                realRoot, plan, verifiedBinaries, identity.packageUuid(), attemptToken
                        );

                // Collect & hash Stage 2 media playlists and Stage 3 master.m3u8
                List<HlsTypedArtifactDescriptor> allDescriptors = new ArrayList<>(uploadedDescriptors.values());
                List<HlsTypedArtifactDescriptor> stage2Playlists = new ArrayList<>();
                Map<StorageKey, Path> manifestFilesByKey = new LinkedHashMap<>();

                for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
                    String plRel = tier.playlistRelativeUri();
                    Path plPath = realRoot.resolve(plRel).toRealPath();
                    HlsTypedArtifactDescriptor plDesc = buildManifestDescriptor(plRel, plPath);
                    stage2Playlists.add(plDesc);
                    allDescriptors.add(plDesc);
                    manifestFilesByKey.put(plDesc.objectKey(), plPath);
                }

                Path masterPath = realRoot.resolve("master.m3u8").toRealPath();
                HlsTypedArtifactDescriptor masterDesc = buildManifestDescriptor("master.m3u8", masterPath);
                allDescriptors.add(masterDesc);
                manifestFilesByKey.put(masterDesc.objectKey(), masterPath);

                HlsTypedPackageManifest completeManifest = new HlsTypedPackageManifest(
                        identity,
                        allDescriptors,
                        report.renditionsSummaryJson()
                );

                // Stage 2: Upload all media playlists
                BooleanSupplier manifestAbort = () -> abortRequested.get()
                        || Thread.currentThread().isInterrupted()
                        || !leaseKeepAlive.getAsBoolean();
                for (HlsTypedArtifactDescriptor plDesc : stage2Playlists) {
                    if (manifestAbort.getAsBoolean()) {
                        throw new IllegalStateException("Aborted before uploading Stage 2 media playlist: " + plDesc.relativePath());
                    }
                    uploadWithRetry(plDesc, manifestFilesByKey.get(plDesc.objectKey()), manifestAbort);
                    uploadedFiles.incrementAndGet();
                    uploadedBytes.addAndGet(plDesc.sizeBytes());
                }

                // Stage 3: Upload master.m3u8 last
                if (manifestAbort.getAsBoolean()) {
                    throw new IllegalStateException("Aborted before uploading Stage 3 master.m3u8.");
                }
                uploadWithRetry(masterDesc, masterPath, manifestAbort);
                uploadedFiles.incrementAndGet();
                uploadedBytes.addAndGet(masterDesc.sizeBytes());
                emitMetrics();

                // Independent remote verification of the complete package
                HlsTypedPackageVerification verification = storagePort.verifyRemoteTypedPackage(
                        new HlsTypedRemoteVerificationCommand(
                                identity.destination(),
                                trustedBucket,
                                completeManifest,
                                false
                        )
                );

                return new SpoolCompletionResult(
                        completeManifest,
                        verification,
                        report,
                        metricsSnapshot(),
                        Collections.unmodifiableMap(new LinkedHashMap<>(stateByRelPath))
                );
            } finally {
                close();
            }
        }

        public void abortAndDrain(Throwable cause) {
            triggerAbort(cause != null ? cause : new IllegalStateException("Spool session aborted."));
            close();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            encodeFinished.set(true);
            if (firstFailure.get() != null) {
                abortRequested.set(true);
            }
            boolean allTerminated = false;
            try {
                awaitScannerAndUploadersDrainedQuietly();
            } finally {
                scannerExecutor.shutdownNow();
                uploaderPool.shutdownNow();
                try {
                    boolean scanDone = scannerExecutor.awaitTermination(shutdownGraceMillis, TimeUnit.MILLISECONDS);
                    boolean upDone = uploaderPool.awaitTermination(shutdownGraceMillis, TimeUnit.MILLISECONDS);
                    allTerminated = scanDone && upDone
                            && activePhysicalWorkers.get() == 0
                            && activeLocalReaders.get() == 0;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    allTerminated = scannerExecutor.isTerminated()
                            && uploaderPool.isTerminated()
                            && activePhysicalWorkers.get() == 0
                            && activeLocalReaders.get() == 0;
                } finally {
                    closeSignaled.set(true);
                    if (allTerminated) {
                        cleanlyDrained.set(true);
                    } else {
                        log.warn(
                                "Spool shutdown grace ({}ms) expired with activeWorkers={} activeLocalReaders={} for {}; "
                                        + "retaining upload lifecycle ownership and deferring scratch cleanup until readers exit.",
                                shutdownGraceMillis,
                                activePhysicalWorkers.get(),
                                activeLocalReaders.get(),
                                realRoot.getFileName()
                        );
                    }
                    // Releases lifecycleHandle ONLY when activePhysicalWorkers == 0 && activeLocalReaders == 0.
                    // If a blocked/interrupt-resistant uploader is still reading scratch files, its finally block
                    // will execute deferred cleanup and release lifecycleHandle strictly upon actual thread exit.
                    releaseLifecycleAndCleanupIfIdle();
                }
            }
        }

        private void releaseLifecycleAndCleanupIfIdle() {
            Runnable cleanupToRun = null;
            boolean shouldReleaseLifecycle = false;
            synchronized (shutdownOwnershipLock) {
                if (!closeSignaled.get()) {
                    return;
                }
                if (activePhysicalWorkers.get() > 0 || activeLocalReaders.get() > 0) {
                    return;
                }
                cleanlyDrained.set(true);
                if (!deferredCleanupExecuted && deferredCleanupAction != null) {
                    deferredCleanupExecuted = true;
                    cleanupToRun = deferredCleanupAction;
                    deferredCleanupAction = null;
                }
                if (lifecycleReleased.compareAndSet(false, true)) {
                    shouldReleaseLifecycle = true;
                }
            }
            if (cleanupToRun != null) {
                try {
                    cleanupToRun.run();
                } catch (Throwable cleanupErr) {
                    log.warn("Deferred spool scratch cleanup failed for {}: {}",
                            realRoot.getFileName(), cleanupErr.getMessage());
                }
            }
            if (shouldReleaseLifecycle) {
                lifecycleHandle.close();
            }
        }

        private void scannerLoop() {
            try {
                while (!abortRequested.get() && !Thread.currentThread().isInterrupted()) {
                    if (!leaseKeepAlive.getAsBoolean()) {
                        triggerAbort(new IllegalStateException("Worker lease lost during spool scan."));
                        return;
                    }
                    boolean wasEncodeFinished = encodeFinished.get();
                    scanOnce(wasEncodeFinished);
                    if (wasEncodeFinished) {
                        return;
                    }
                    try {
                        Thread.sleep(properties.pollIntervalMs());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            } catch (Throwable t) {
                triggerAbort(t);
            }
        }

        private void evictRetainedInitsAfterFinalDrain() throws IOException {
            for (RetainedInitArtifact init : retainedInitByDir.values()) {
                if (stateByRelPath.get(init.relativePath()) == ArtifactSpoolState.UPLOADED_REMOTE) {
                    Files.deleteIfExists(init.realFilePath());
                    stateByRelPath.put(init.relativePath(), ArtifactSpoolState.EVICTED);
                    evictedFiles.incrementAndGet();
                    long remaining = currentVerificationRetainedBytes.addAndGet(-init.descriptor().sizeBytes());
                    if (remaining < 0L) {
                        currentVerificationRetainedBytes.set(0L);
                    }
                }
            }
            currentScratchBytes.set(measureScratchBytesQuietly());
            emitMetrics();
        }

        private void scanOnce(boolean finalPostEncodeScan) throws IOException, InterruptedException {
            long[] observedScratchBytes = new long[]{0L};
            Map<String, List<Path>> segmentsByDir = new HashMap<>();
            Map<String, Path> initByDir = new HashMap<>();

            // Measure actual on-disk scratch bytes honestly (including .tmp, retained init*.mp4,
            // verification-window segments, queued segments, and playlists).
            Files.walkFileTree(realRoot, EnumSet.noneOf(FileVisitOption.class), MAX_WALK_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                        throw new IllegalStateException("Symbolic link forbidden inside spool directory: " + file);
                    }
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    observedScratchBytes[0] += attrs.size();
                    String name = file.getFileName().toString();
                    if (name.endsWith(".tmp") || name.endsWith(".m3u8")) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = realRoot.relativize(file).toString().replace('\\', '/');
                    int slash = rel.lastIndexOf('/');
                    String parentDir = slash > 0 ? rel.substring(0, slash) : "";

                    if (name.endsWith(".m4s")) {
                        if (!stateByRelPath.containsKey(rel)) {
                            segmentsByDir.computeIfAbsent(parentDir, k -> new ArrayList<>()).add(file);
                        }
                    } else if (name.endsWith(".mp4")) {
                        if (!retainedInitByDir.containsKey(parentDir)) {
                            initByDir.putIfAbsent(parentDir, file);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });

            long scratch = observedScratchBytes[0];
            currentScratchBytes.set(scratch);
            peakScratchBytes.accumulateAndGet(scratch, Math::max);

            // Overload-abort threshold check: fail closed & cancel FFmpeg when observed scratch exceeds hardSpoolCapBytes
            if (scratch > properties.hardSpoolCapBytes()) {
                hardCapTriggered.set(true);
                triggerAbort(new IOException(
                        "Actual HLS spool scratch bytes (" + scratch
                                + ") exceeded hardSpoolCapBytes (" + properties.hardSpoolCapBytes()
                                + "); cancelling encode fail-closed to protect disk."
                ));
                return;
            }

            // 1. Discover & retain each tier's init*.mp4 once at least one .m4s exists (or on finalPostEncodeScan),
            //    and enqueue BMFF-verified media segments into each tier's bounded verification window.
            for (HlsLadderPlanner.VideoTierSpec tierSpec : plan.videoTiers()) {
                if (abortRequested.get()) {
                    return;
                }
                String parentDir = tierSpec.relativeDir();
                List<Path> dirSegs = segmentsByDir.getOrDefault(parentDir, List.of());
                List<Path> sortedSegs = new ArrayList<>(dirSegs);
                sortedSegs.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));

                // Ensure tier's init*.mp4 is verified & pinned locally before admitting segments to its window
                RetainedInitArtifact retainedInit = retainedInitByDir.get(parentDir);
                if (retainedInit == null) {
                    Path initPath = initByDir.get(parentDir);
                    if (initPath == null) {
                        if (finalPostEncodeScan) {
                            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                                    "Missing fMP4 init segment for spool tier " + tierSpec.label() + " in " + parentDir
                            );
                        }
                        continue;
                    }
                    if (!finalPostEncodeScan && sortedSegs.isEmpty()) {
                        continue; // wait for first finalized .m4s so FFmpeg has flushed init*.mp4 ftyp/moov
                    }
                    String initRel = realRoot.relativize(initPath).toString().replace('\\', '/');
                    QueuedArtifact initItem;
                    try {
                        initItem = verifyAndBuildInitArtifact(initRel, initPath, tierSpec.label());
                    } catch (LocalHlsPackageVerifier.HlsPackageVerificationException | IllegalStateException | IOException ex) {
                        if (!finalPostEncodeScan) {
                            continue; // init may still be flushing during active encode
                        }
                        throw ex;
                    }
                    if (stateByRelPath.size() >= maxObjectCount) {
                        triggerAbort(new IllegalStateException("HLS spool object count exceeded maxObjectCount (" + maxObjectCount + ")."));
                        return;
                    }
                    retainedInit = new RetainedInitArtifact(
                            initItem.relativePath(),
                            initItem.realFilePath(),
                            initItem.realFilePath().getFileName().toString(),
                            initItem.descriptor(),
                            tierSpec.label(),
                            initItem,
                            new AtomicBoolean(false)
                    );
                    retainedInitByDir.put(parentDir, retainedInit);
                    stateByRelPath.put(initItem.relativePath(), ArtifactSpoolState.PENDING_VERIFICATION);
                    long vBytes = currentVerificationRetainedBytes.addAndGet(initItem.descriptor().sizeBytes());
                    peakVerificationRetainedBytes.accumulateAndGet(vBytes, Math::max);
                    // Defer init*.mp4 upload until Window 0 passes FFprobe so an invalid tier uploads zero bytes.
                }

                TierVerificationWindow window = verificationWindowByDir.get(parentDir);
                for (Path segFile : sortedSegs) {
                    if (abortRequested.get()) {
                        return;
                    }
                    if (stateByRelPath.size() >= maxObjectCount) {
                        triggerAbort(new IllegalStateException("HLS spool object count exceeded maxObjectCount (" + maxObjectCount + ")."));
                        return;
                    }
                    String segRel = realRoot.relativize(segFile).toString().replace('\\', '/');
                    if (stateByRelPath.containsKey(segRel)) {
                        continue;
                    }
                    PendingSegment pendingSeg;
                    try {
                        pendingSeg = verifyBmffAndHashPendingSegment(segRel, segFile, tierSpec.label());
                    } catch (LocalHlsPackageVerifier.HlsPackageVerificationException | IllegalStateException | IOException ex) {
                        if (!finalPostEncodeScan) {
                            continue; // segment may still be renaming/flushing on Windows during active encode
                        }
                        throw ex;
                    }
                    if (stateByRelPath.putIfAbsent(segRel, ArtifactSpoolState.DISCOVERED) != null) {
                        continue;
                    }
                    stateByRelPath.put(segRel, ArtifactSpoolState.PENDING_VERIFICATION);
                    window.add(pendingSeg);
                    long vBytes = currentVerificationRetainedBytes.addAndGet(pendingSeg.descriptor().sizeBytes());
                    peakVerificationRetainedBytes.accumulateAndGet(vBytes, Math::max);
                    AtomicInteger finCount = finalizedSegmentsByTier.get(tierSpec.label());
                    if (finCount != null) {
                        finCount.incrementAndGet();
                    }

                    // Flush bounded verification window as soon as segment count or byte cap is reached!
                    if (window.size() >= properties.verificationWindowSegments()
                            || window.totalBytes() >= properties.verificationWindowMaxBytes()) {
                        if (!probeAndEnqueueWindow(tierSpec, retainedInit, window)) {
                            return;
                        }
                    }
                }

                // On final post-encode scan, flush any remaining partial verification window (1..N-1 segments)
                if (finalPostEncodeScan && !window.isEmpty()) {
                    if (!probeAndEnqueueWindow(tierSpec, retainedInit, window)) {
                        return;
                    }
                }
            }

            // Detect unexpected/unplanned tier directories with stray binary files on final scan
            if (finalPostEncodeScan) {
                for (String discoveredDir : segmentsByDir.keySet()) {
                    if (!tierSpecByDir.containsKey(discoveredDir)) {
                        throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                                "Unexpected rendition directory discovered in spool root: " + discoveredDir
                        );
                    }
                }
            }

            emitMetrics();
        }

        private boolean probeAndEnqueueWindow(
                HlsLadderPlanner.VideoTierSpec tierSpec,
                RetainedInitArtifact retainedInit,
                TierVerificationWindow window
        ) throws IOException, InterruptedException {
            if (abortRequested.get() || !leaseKeepAlive.getAsBoolean()) {
                triggerAbort(new IllegalStateException("Lease lost or spool aborted before probing verification window."));
                return false;
            }
            int windowIdx = window.nextWindowIndex();
            List<PendingSegment> batch = window.drain();
            long batchBytes = 0L;
            List<String> segNames = new ArrayList<>(batch.size());
            for (PendingSegment seg : batch) {
                batchBytes += seg.descriptor().sizeBytes();
                segNames.add(seg.fileName());
            }

            LocalHlsPackageVerifier.SpoolWindowProbeEvidence probeEvidence;
            // Pin activeLocalReaders while FFprobe owns init*.mp4 and window segments (R5 shutdown safety)
            activeLocalReaders.incrementAndGet();
            try {
                if (abortRequested.get() || !leaseKeepAlive.getAsBoolean()) {
                    triggerAbort(new IllegalStateException("Lease lost or spool aborted before FFprobe window."));
                    return false;
                }
                probeEvidence = verifier.verifySpoolSegmentWindowWithFfprobe(
                        retainedInit.realFilePath().getParent(),
                        retainedInit.fileName(),
                        segNames,
                        plan.segmentDurationSeconds(),
                        tierSpec,
                        windowIdx,
                        plan.encodingProfile(),
                        plan.effectiveFps()
                );
                ffprobeInvocationCount.incrementAndGet();
                ffprobeTotalWallMillis.addAndGet(probeEvidence.elapsedMillis());
            } catch (java.util.concurrent.TimeoutException tex) {
                throw new IOException(
                        "Timed out probing spool verification window#" + windowIdx + " for tier " + tierSpec.label(),
                        tex
                );
            } finally {
                activeLocalReaders.decrementAndGet();
                long rem = currentVerificationRetainedBytes.addAndGet(-batchBytes);
                if (rem < 0L) {
                    currentVerificationRetainedBytes.set(0L);
                }
            }

            // Enqueue the tier's init*.mp4 strictly AFTER Window 0 passes FFprobe (keeping its local copy until final drain)
            if (retainedInit.enqueuedForUpload().compareAndSet(false, true)) {
                stateByRelPath.put(retainedInit.relativePath(), ArtifactSpoolState.VERIFIED_LOCAL);
                if (!offerToUploadQueueWithBackpressure(retainedInit.uploadItem())) {
                    return false;
                }
            }

            for (PendingSegment seg : batch) {
                stateByRelPath.put(seg.relativePath(), ArtifactSpoolState.VERIFIED_LOCAL);
                QueuedArtifact queued = new QueuedArtifact(
                        seg.relativePath(),
                        seg.realFilePath(),
                        seg.descriptor(),
                        seg.tierLabel(),
                        false,
                        true,
                        seg.bmffTfdtDecodeTime(),
                        retainedInit.relativePath(),
                        retainedInit.descriptor().sha256().value(),
                        true,
                        probeEvidence.windowIndex(),
                        probeEvidence.packetCount(),
                        probeEvidence.durationSeconds(),
                        probeEvidence.verifiedProfile(),
                        probeEvidence.verifiedLevelIdc(),
                        probeEvidence.verifiedPixelFormat(),
                        probeEvidence.verifiedFrameRate(),
                        probeEvidence.verifiedMaxRefFrames(),
                        probeEvidence.verifiedCodecString()
                );
                if (!offerToUploadQueueWithBackpressure(queued)) {
                    return false;
                }
            }
            emitMetrics();
            return true;
        }

        private boolean offerToUploadQueueWithBackpressure(QueuedArtifact item) throws InterruptedException {
            while (!uploadQueue.offer(item, properties.pollIntervalMs(), TimeUnit.MILLISECONDS)) {
                if (abortRequested.get() || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                if (!leaseKeepAlive.getAsBoolean()) {
                    triggerAbort(new IllegalStateException("Lease lost while waiting on bounded spool queue."));
                    return false;
                }
                long recheckScratch = measureScratchBytesQuietly();
                currentScratchBytes.set(recheckScratch);
                peakScratchBytes.accumulateAndGet(recheckScratch, Math::max);
                if (recheckScratch > properties.hardSpoolCapBytes()) {
                    hardCapTriggered.set(true);
                    triggerAbort(new IOException(
                            "Actual HLS spool scratch bytes (" + recheckScratch
                                    + ") exceeded hardSpoolCapBytes (" + properties.hardSpoolCapBytes()
                                    + ") while upload queue was saturated."
                    ));
                    return false;
                }
            }
            long qBytes = currentUploadQueuedBytes.addAndGet(item.descriptor().sizeBytes());
            peakUploadQueuedBytes.accumulateAndGet(qBytes, Math::max);
            emitMetrics();
            return true;
        }

        private QueuedArtifact verifyAndBuildInitArtifact(String rel, Path file, String tierLabel) throws IOException {
            Path realFile = file.toRealPath();
            if (!realFile.startsWith(realRoot)) {
                throw new IllegalStateException("Spool init escapes package root: " + rel);
            }
            long fileSize = Files.size(realFile);
            if (fileSize <= 0L || fileSize > maxSingleObjectBytes) {
                throw new IllegalStateException(
                        "Spool init artifact '" + rel + "' size (" + fileSize + ") out of bounds (1.." + maxSingleObjectBytes + ")."
                );
            }
            HlsPackageKeyValidator.ValidatedArtifactClassification classified =
                    HlsPackageKeyValidator.validateAndClassifyRelativePath(identity.packageMode(), rel);
            if (classified.uploadStage() != HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
                    || classified.artifactType() != HlsArtifactType.INIT_SEGMENT) {
                throw new IllegalStateException("Unexpected non-init artifact in init path: " + rel);
            }
            LocalHlsPackageVerifier.verifyInitSegmentFile(realFile, rel);
            ContentHash sha256 = LocalHlsPackageInventory.streamSha256(realFile, fileSize);
            StorageKey objectKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    identity.packageMode(), identity.basePrefix(), classified.relativePath()
            );
            HlsTypedArtifactDescriptor descriptor = new HlsTypedArtifactDescriptor(
                    identity.packageMode(),
                    classified.relativePath(),
                    objectKey,
                    fileSize,
                    sha256,
                    classified.artifactType(),
                    classified.contentType(),
                    classified.uploadStage()
            );
            return new QueuedArtifact(
                    classified.relativePath(),
                    realFile,
                    descriptor,
                    tierLabel,
                    true,
                    false, // Retained on disk for subsequent FFprobe windows; evicted strictly after final drain
                    null,
                    classified.relativePath(),
                    sha256.value(),
                    true,
                    0,
                    0,
                    0.0,
                    null,
                    0,
                    null,
                    0.0,
                    0,
                    null
            );
        }

        private PendingSegment verifyBmffAndHashPendingSegment(String rel, Path file, String tierLabel) throws IOException {
            Path realFile = file.toRealPath();
            if (!realFile.startsWith(realRoot)) {
                throw new IllegalStateException("Spool artifact escapes package root: " + rel);
            }
            long fileSize = Files.size(realFile);
            if (fileSize <= 0L || fileSize > maxSingleObjectBytes) {
                throw new IllegalStateException(
                        "Spool binary artifact '" + rel + "' size (" + fileSize + ") out of bounds (1.." + maxSingleObjectBytes + ")."
                );
            }
            HlsPackageKeyValidator.ValidatedArtifactClassification classified =
                    HlsPackageKeyValidator.validateAndClassifyRelativePath(identity.packageMode(), rel);
            if (classified.uploadStage() != HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
                    || classified.artifactType() != HlsArtifactType.MEDIA_SEGMENT) {
                throw new IllegalStateException("Unexpected non-media-segment artifact in spool: " + rel);
            }
            Long tfdtDecodeTime = LocalHlsPackageVerifier.verifyMediaSegmentAndReadTfdt(realFile, rel);
            ContentHash sha256 = LocalHlsPackageInventory.streamSha256(realFile, fileSize);
            StorageKey objectKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    identity.packageMode(), identity.basePrefix(), classified.relativePath()
            );
            HlsTypedArtifactDescriptor descriptor = new HlsTypedArtifactDescriptor(
                    identity.packageMode(),
                    classified.relativePath(),
                    objectKey,
                    fileSize,
                    sha256,
                    classified.artifactType(),
                    classified.contentType(),
                    classified.uploadStage()
            );
            return new PendingSegment(
                    classified.relativePath(),
                    realFile,
                    realFile.getFileName().toString(),
                    descriptor,
                    tierLabel,
                    tfdtDecodeTime
            );
        }

        private void uploaderLoop() {
            while (!abortRequested.get() && !Thread.currentThread().isInterrupted()) {
                QueuedArtifact item;
                try {
                    item = uploadQueue.poll(properties.pollIntervalMs(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (item == null) {
                    if (encodeFinished.get() && scannerFuture != null && scannerFuture.isDone() && uploadQueue.isEmpty()) {
                        return;
                    }
                    continue;
                }

                long qRem = currentUploadQueuedBytes.addAndGet(-item.descriptor().sizeBytes());
                if (qRem < 0L) {
                    currentUploadQueuedBytes.set(0L);
                }
                inFlightUploads.incrementAndGet();
                long inFlightNow = currentInFlightBytes.addAndGet(item.descriptor().sizeBytes());
                peakInFlightBytes.accumulateAndGet(inFlightNow, Math::max);
                activeLocalReaders.incrementAndGet();
                try {
                    if (abortRequested.get() || !leaseKeepAlive.getAsBoolean()) {
                        triggerAbort(new IllegalStateException("Lease lost or spool aborted before uploading " + item.relativePath()));
                        return;
                    }
                    stateByRelPath.put(item.relativePath(), ArtifactSpoolState.UPLOADING);
                    BooleanSupplier uploadAbort = () -> abortRequested.get()
                            || Thread.currentThread().isInterrupted()
                            || !leaseKeepAlive.getAsBoolean();

                    uploadWithRetry(item.descriptor(), item.realFilePath(), uploadAbort);

                    if (!encodeFinished.get()) {
                        encodeUploadOverlapObserved.set(true);
                    }
                    stateByRelPath.put(item.relativePath(), ArtifactSpoolState.UPLOADED_REMOTE);
                    uploadedDescriptors.put(item.relativePath(), item.descriptor());
                    verifiedBinaries.put(item.relativePath(), new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                            item.relativePath(),
                            item.descriptor().sizeBytes(),
                            item.descriptor().sha256().value(),
                            item.initSegment(),
                            item.bmffTfdtDecodeTime(),
                            identity.packageUuid(),
                            attemptToken,
                            item.tierLabel(),
                            item.initRelativePath(),
                            item.initSha256Hex(),
                            item.ffprobeVerified(),
                            item.verificationWindowIndex(),
                            item.windowPacketCount(),
                            item.windowDurationSeconds(),
                            item.verifiedProfile(),
                            item.verifiedLevelIdc(),
                            item.verifiedPixelFormat(),
                            item.verifiedFrameRate(),
                            item.verifiedMaxRefFrames(),
                            item.verifiedCodecString()
                    ));
                    uploadedFiles.incrementAndGet();
                    uploadedBytes.addAndGet(item.descriptor().sizeBytes());
                    if (!item.initSegment()) {
                        AtomicInteger tierCount = uploadedSegmentsByTier.get(item.tierLabel());
                        if (tierCount != null) {
                            tierCount.incrementAndGet();
                        }
                    }

                    // Strictly evict local media segment ONLY AFTER UPLOADED_REMOTE succeeded!
                    // Tier init*.mp4 stays pinned on disk until final verification window completes
                    // and is evicted by evictRetainedInitsAfterFinalDrain().
                    if (item.evictAfterUpload()) {
                        Files.deleteIfExists(item.realFilePath());
                        stateByRelPath.put(item.relativePath(), ArtifactSpoolState.EVICTED);
                        evictedFiles.incrementAndGet();
                        currentScratchBytes.set(measureScratchBytesQuietly());
                    }
                    emitMetrics();
                } catch (Throwable t) {
                    triggerAbort(t);
                    return;
                } finally {
                    activeLocalReaders.decrementAndGet();
                    long remInFlight = currentInFlightBytes.addAndGet(-item.descriptor().sizeBytes());
                    if (remInFlight < 0L) {
                        currentInFlightBytes.set(0L);
                    }
                    inFlightUploads.decrementAndGet();
                }
            }
        }

        private void uploadWithRetry(
                HlsTypedArtifactDescriptor descriptor,
                Path localFile,
                BooleanSupplier abortCheck
        ) {
            int maxAttempts = properties.maxUploadRetries() + 1;
            Throwable lastError = null;
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                if (abortCheck.getAsBoolean()) {
                    throw new IllegalStateException("Upload aborted before attempt " + attempt + " for " + descriptor.relativePath());
                }
                try {
                    artifactUploader.upload(
                            identity.destination(),
                            trustedBucket,
                            descriptor,
                            localFile,
                            abortCheck
                    );
                    return;
                } catch (StorageObjectAlreadyExistsException conflict) {
                    // 412 content conflict is terminal — never retry or evict!
                    throw conflict;
                } catch (RuntimeException ex) {
                    lastError = ex;
                    if (attempt >= maxAttempts || abortCheck.getAsBoolean() || !isRetryableUploadFailure(ex)) {
                        throw ex;
                    }
                    long backoffMs = Math.min(2_000L, 100L * (1L << Math.min(4, attempt - 1)));
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new StorageException("Interrupted during spool upload retry backoff for " + descriptor.relativePath(), ie);
                    }
                }
            }
            if (lastError instanceof RuntimeException re) {
                throw re;
            }
            throw new StorageException("Exhausted spool upload retries for " + descriptor.relativePath(), lastError);
        }

        private boolean isRetryableUploadFailure(RuntimeException ex) {
            if (ex instanceof IllegalArgumentException || ex instanceof IllegalStateException
                    || ex instanceof SecurityException) {
                return false;
            }
            return ex instanceof StorageException;
        }

        private HlsTypedArtifactDescriptor buildManifestDescriptor(String relPath, Path realFile) throws IOException {
            long size = Files.size(realFile);
            if (size <= 0L || size > maxSingleObjectBytes) {
                throw new IllegalStateException("Manifest '" + relPath + "' size out of bounds: " + size);
            }
            HlsPackageKeyValidator.ValidatedArtifactClassification classified =
                    HlsPackageKeyValidator.validateAndClassifyRelativePath(identity.packageMode(), relPath);
            StorageKey objKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    identity.packageMode(), identity.basePrefix(), classified.relativePath()
            );
            ContentHash sha = LocalHlsPackageInventory.streamSha256(realFile, size);
            return new HlsTypedArtifactDescriptor(
                    identity.packageMode(),
                    classified.relativePath(),
                    objKey,
                    size,
                    sha,
                    classified.artifactType(),
                    classified.contentType(),
                    classified.uploadStage()
            );
        }

        private void awaitScannerAndUploadersDrained() throws IOException {
            try {
                if (scannerFuture != null) {
                    scannerFuture.get();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for spool scanner drain.", ie);
            } catch (Exception ex) {
                triggerAbort(ex.getCause() != null ? ex.getCause() : ex);
            }
            for (Future<?> f : uploaderFutures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for spool uploader drain.", ie);
                } catch (Exception ex) {
                    triggerAbort(ex.getCause() != null ? ex.getCause() : ex);
                }
            }
        }

        private void awaitScannerAndUploadersDrainedQuietly() {
            try {
                if (scannerFuture != null) {
                    scannerFuture.get(shutdownGraceMillis, TimeUnit.MILLISECONDS);
                }
            } catch (Exception ignored) {
            }
            for (Future<?> f : uploaderFutures) {
                try {
                    f.get(shutdownGraceMillis, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
            }
        }

        private long measureScratchBytesQuietly() {
            long[] total = new long[]{0L};
            try {
                Files.walkFileTree(realRoot, EnumSet.noneOf(FileVisitOption.class), MAX_WALK_DEPTH, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (attrs.isRegularFile()) {
                            total[0] += attrs.size();
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
            }
            return total[0];
        }

        private void triggerAbort(Throwable cause) {
            firstFailure.compareAndSet(null, cause);
            abortRequested.set(true);
        }

        private void rethrowIfFailed() throws IOException {
            Throwable err = firstFailure.get();
            if (err == null) {
                return;
            }
            if (err instanceof IOException ioe) {
                throw ioe;
            }
            if (err instanceof RuntimeException re) {
                throw re;
            }
            throw new IOException("Bounded HLS spool upload failed: " + err.getMessage(), err);
        }

        private void emitMetrics() {
            if (metricsConsumer != null) {
                try {
                    metricsConsumer.accept(metricsSnapshot());
                } catch (RuntimeException ignored) {
                }
            }
        }
    }
}
