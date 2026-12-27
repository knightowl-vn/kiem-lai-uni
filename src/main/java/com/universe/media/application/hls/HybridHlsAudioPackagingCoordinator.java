package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult;
import com.universe.media.infrastructure.hls.LocalHlsPackageInventory;
import com.universe.shared.time.ClockPort;
import org.springframework.dao.DataIntegrityViolationException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Canonical audio-only HLS packaging coordinator (extracted in MS08-VIDEO-LEGACY-RETIREMENT02 EX-02).
 *
 * <p>Handles {@code AUDIO_ONLY} fMP4 packaging, post-encode local-first stability verification,
 * dual-destination ({@code PUBLIC_HLS} / {@code PRIVATE_HLS}) V2 compact key upload and verification,
 * lease fencing, and transactional READY/candidate publication callbacks.
 */
public class HybridHlsAudioPackagingCoordinator {

    private static final StorageProviderId PROVIDER_R2_HLS = StorageProviderId.of("r2-hls");

    private final LocalFfmpegHlsPackagingEngine packagingEngine;
    private final HlsDualDestinationStoragePort storagePort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final ClockPort clockPort;

    public HybridHlsAudioPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort
    ) {
        this(packagingEngine, storagePort, trackPackagePort, Instant::now);
    }

    public HybridHlsAudioPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this.packagingEngine = Objects.requireNonNull(packagingEngine, "packagingEngine cannot be null.");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort cannot be null.");
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
    }

    public HlsStorageKeyFormat storageKeyFormat() {
        return HlsStorageKeyFormat.V2;
    }

    public TrackPackageRecord packageAudioOnlyTrack(
            UUID audioAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localAudioSourcePath,
            HlsStorageDestination destination,
            UUID targetVideoPackageId,
            int audioStreamIndex,
            double referenceDurationSeconds,
            double maxDurationDriftSeconds,
            String leaseToken,
            LeaseFencingCheck leaseCheck
    ) {
        return packageAudioOnlyTrack(
                audioAssetId,
                sourceVersionId,
                sourceVersionNumber,
                localAudioSourcePath,
                destination,
                targetVideoPackageId,
                audioStreamIndex,
                Double.valueOf(referenceDurationSeconds),
                maxDurationDriftSeconds,
                6,
                leaseToken,
                leaseCheck,
                HlsPhysicalUploadLifecycleObserver.NO_OP,
                null,
                SourceStabilityCheck.NO_OP
        );
    }

    public TrackPackageRecord packageAudioOnlyTrack(
            UUID audioAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localAudioSourcePath,
            HlsStorageDestination destination,
            UUID targetVideoPackageId,
            int audioStreamIndex,
            Double referenceDurationSeconds,
            double maxDurationDriftSeconds,
            int segmentDurationSeconds,
            String leaseToken,
            LeaseFencingCheck leaseCheck,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            ReadyTrackPackagePublisher readyPublisher,
            SourceStabilityCheck sourceStabilityCheck
    ) {
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1.");
        }
        Objects.requireNonNull(localAudioSourcePath, "localAudioSourcePath cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");
        Objects.requireNonNull(targetVideoPackageId, "targetVideoPackageId cannot be null for AUDIO_ONLY package.");
        requireLeaseStillHeld(leaseToken, leaseCheck);

        Optional<TrackPackageRecord> existingOpt = trackPackagePort.findReadyPackage(
                audioAssetId, sourceVersionNumber, HlsPackageMode.AUDIO_ONLY, destination
        );
        if (existingOpt.isPresent()
                && targetVideoPackageId.equals(existingOpt.get().targetVideoPackageId())
                && (readyPublisher == null
                        || HlsPackagingRetentionPolicy.isCompatibleReadyAudioPackage(
                                existingOpt.get(), audioAssetId, sourceVersionId, sourceVersionNumber, destination, targetVideoPackageId))) {
            return existingOpt.get();
        }

        UUID packageUuid = UUID.randomUUID();
        String bucket = storagePort.configuredBucketFor(destination);

        HlsTypedPackageVerification verification;
        double durationSeconds;
        int sampleRateHz;
        int channels;
        int segDur;
        String renditionsJson;
        String artifactsManifestJson;
        BooleanSupplier localEncodeCancelCheck =
                () -> leaseCheck != null && leaseCheck.isLocalComputationCancelled(leaseToken);
        try (LocalHlsAudioPackagingResult local = packagingEngine.packageAudioOnlySource(
                localAudioSourcePath,
                segmentDurationSeconds,
                audioStreamIndex,
                referenceDurationSeconds,
                maxDurationDriftSeconds,
                localEncodeCancelCheck
        )) {
            requireLeaseStillHeld(leaseToken, leaseCheck);
            if (sourceStabilityCheck != null) {
                sourceStabilityCheck.verifySourceUnchanged();
            }
            durationSeconds = local.verificationReport().probedDurationSeconds();
            sampleRateHz = local.verificationReport().sampleRateHz();
            channels = local.verificationReport().channels();
            segDur = segmentDurationSeconds;
            var inv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    local, audioAssetId, sourceVersionNumber, packageUuid, PROVIDER_R2_HLS, destination, HlsStorageKeyFormat.V2
            );
            var manifest = inv.expectedManifest();
            renditionsJson = manifest.renditionsSummaryJson();
            artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
            requireLeaseStillHeld(leaseToken, leaseCheck);
            verification = storagePort.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(
                            destination,
                            bucket,
                            manifest,
                            inv.openArtifactStreamSource(),
                            uploadLifecycleObserver
                    )
            );
        } catch (CancellationException ex) {
            throw new StalePackagingLeaseException("Audio packaging cancelled due to lease loss or cancellation: " + leaseToken);
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            throw new UnsupportedHlsSourceMediaException("Unsupported AUDIO_ONLY HLS source: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            throw classifyIoFailure("AUDIO_ONLY", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HlsLocalPackagingException("AUDIO_ONLY packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            throw new HlsLocalPackagingException("AUDIO_ONLY packaging timed out.", ex);
        }

        requireLeaseStillHeld(leaseToken, leaseCheck);

        Instant now = clockPort.now();
        TrackPackageRecord record = new TrackPackageRecord(
                UUID.randomUUID(),
                audioAssetId,
                sourceVersionId,
                sourceVersionNumber,
                packageUuid,
                HlsPackageMode.AUDIO_ONLY,
                destination,
                PROVIDER_R2_HLS.value(),
                bucket,
                verification.basePrefix().value(),
                verification.entryManifestKey().value(),
                verification.entryManifestSha256().value(),
                targetVideoPackageId,
                segDur,
                durationSeconds,
                sampleRateHz,
                channels,
                renditionsJson,
                artifactsManifestJson,
                verification.verifiedTotalBytes(),
                verification.verifiedObjectCount(),
                "READY",
                now,
                verification.verifiedAt(),
                now
        );
        if (readyPublisher != null) {
            return readyPublisher.publish(record);
        }
        if (existingOpt.isPresent() && !targetVideoPackageId.equals(existingOpt.get().targetVideoPackageId())) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingOpt.get().id(),
                    existingOpt.get().targetVideoPackageId(),
                    targetVideoPackageId,
                    "Direct AUDIO_ONLY packaging cannot supersede existing READY package [" + existingOpt.get().id()
                            + "] targeting video package [" + existingOpt.get().targetVideoPackageId()
                            + "] without authoritative transactional reference fencing."
            );
        }
        try {
            return trackPackagePort.saveNewReadyPackage(record);
        } catch (DataIntegrityViolationException raceEx) {
            requireLeaseStillHeld(leaseToken, leaseCheck);
            return trackPackagePort.findReadyPackage(
                    audioAssetId, sourceVersionNumber, HlsPackageMode.AUDIO_ONLY, destination
            ).filter(winner -> HlsPackagingRetentionPolicy.isCompatibleReadyAudioPackage(
                    winner, audioAssetId, sourceVersionId, sourceVersionNumber, destination, targetVideoPackageId))
                    .orElseThrow(() -> raceEx);
        }
    }

    private static RuntimeException classifyIoFailure(String modeLabel, IOException ex) {
        String msg = ex.getMessage();
        if (msg != null) {
            String lower = msg.toLowerCase(Locale.ROOT);
            if (lower.contains("cannot run program")
                    || lower.contains("createprocess error=2")
                    || (lower.contains("no such file or directory")
                            && (lower.contains("ffmpeg") || lower.contains("ffprobe")))) {
                return new HlsPackagingOperationalException(
                        modeLabel + " FFmpeg/ffprobe executable unavailable: " + msg, ex
                );
            }
        }
        return new HlsLocalPackagingException(modeLabel + " packaging/upload failed: " + ex.getMessage(), ex);
    }

    private static void requireLeaseStillHeld(String leaseToken, LeaseFencingCheck leaseCheck) {
        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
            throw new StalePackagingLeaseException("Stale worker lease detected for lease token: " + leaseToken);
        }
    }

    @FunctionalInterface
    public interface LeaseFencingCheck {
        /**
         * Authoritative ownership check invoked strictly at stage boundaries (pre-encode,
         * post-encode before remote mutation, and pre-publication), NEVER inside high-frequency
         * subprocess polling hot loops.
         */
        boolean isLeaseStillHeld(String leaseToken);

        /**
         * Non-blocking local-computation cancellation predicate polled during FFmpeg execution.
         * Implementations backed by {@link HlsPackagingLeaseGuard} perform zero DB calls here
         * and may allow bounded offline local computation during temporary DB connectivity loss
         * while stopping immediately on authoritative cancellation, reclaim, or deadline expiry.
         */
        default boolean isLocalComputationCancelled(String leaseToken) {
            return !isLeaseStillHeld(leaseToken);
        }

        /**
         * Non-blocking remote-upload cancellation predicate polled between remote object uploads.
         * Implementations perform zero DB calls and strictly forbid remote mutations once the last
         * confirmed DB lease safety deadline expires (zero offline grace for remote storage writes).
         */
        default boolean isRemoteUploadCancelled(String leaseToken) {
            return !isLeaseStillHeld(leaseToken);
        }
    }

    @FunctionalInterface
    public interface ReadyTrackPackagePublisher {
        TrackPackageRecord publish(TrackPackageRecord candidate);
    }

    @FunctionalInterface
    public interface SourceStabilityCheck {
        SourceStabilityCheck NO_OP = () -> {};

        void verifySourceUnchanged();
    }

    public static final class StalePackagingLeaseException extends RuntimeException {
        public StalePackagingLeaseException(String message) {
            super(message);
        }
    }
}
