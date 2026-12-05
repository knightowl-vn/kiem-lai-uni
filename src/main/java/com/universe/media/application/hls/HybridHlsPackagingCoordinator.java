package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult;
import com.universe.media.infrastructure.hls.LocalHlsPackageInventory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * Dormant ({@code media.hls.hybrid.worker.enabled=false}) typed HLS packaging coordinator
 * integrating with worker lease fencing and unique DB constraints:
 * <ul>
 *     <li>Requires explicit {@code sourceVersionNumber >= 1} and {@code targetVideoPackageId} for audio.</li>
 *     <li>Reuses existing verified READY {@code VIDEO_ONLY} packages before encoding and reconciles
 *     concurrent duplicate-completion races cleanly against {@code uq_hls_track_pkg_one_ready}.</li>
 *     <li>Always serializes verified {@code artifactsManifestJson} so future cross-bucket copies
 *     validate exact object key sets and per-segment SHA-256 digests.</li>
 *     <li>When {@code AUDIO_ONLY} lands on {@code PRIVATE_HLS}, leaves {@code PUBLIC_HLS} video intact.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "media.hls.hybrid.worker", name = "enabled", havingValue = "true")
public class HybridHlsPackagingCoordinator {

    private static final StorageProviderId PROVIDER_R2_HLS = StorageProviderId.of("r2-hls");

    private final LocalFfmpegHlsPackagingEngine packagingEngine;
    private final HlsDualDestinationStoragePort storagePort;
    private final MediaHlsTrackPackagePort trackPackagePort;

    public HybridHlsPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort
    ) {
        this.packagingEngine = Objects.requireNonNull(packagingEngine, "packagingEngine cannot be null.");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort cannot be null.");
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
    }

    public TrackPackageRecord ensureVideoOnlyPackagedOnce(
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localVideoSourcePath,
            String leaseToken,
            LeaseFencingCheck leaseCheck
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1.");
        }
        Objects.requireNonNull(localVideoSourcePath, "localVideoSourcePath cannot be null.");
        requireLeaseStillHeld(leaseToken, leaseCheck);

        Optional<TrackPackageRecord> existingOpt = trackPackagePort.findReadyPackage(
                videoAssetId, sourceVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        if (existingOpt.isPresent()) {
            return existingOpt.get();
        }

        UUID packageUuid = UUID.randomUUID();
        String bucket = storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS);

        HlsTypedPackageVerification verification;
        Double durationSeconds;
        String renditionsJson;
        String artifactsManifestJson;
        int segDur;
        try (LocalHlsPackagingResult local = packagingEngine.packageVideoOnlySource(localVideoSourcePath)) {
            durationSeconds = local.probedSource().durationSeconds();
            segDur = local.plan().segmentDurationSeconds();
            var inv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                    local, videoAssetId, sourceVersionNumber, packageUuid, PROVIDER_R2_HLS, HlsStorageDestination.PUBLIC_HLS
            );
            var manifest = inv.expectedManifest();
            renditionsJson = manifest.renditionsSummaryJson();
            artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
            verification = storagePort.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(
                            HlsStorageDestination.PUBLIC_HLS,
                            bucket,
                            manifest,
                            inv.openArtifactStreamSource()
                    )
            );
        } catch (IOException ex) {
            throw new UncheckedIOException("VIDEO_ONLY packaging/upload failed.", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("VIDEO_ONLY packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("VIDEO_ONLY packaging timed out.", ex);
        }

        requireLeaseStillHeld(leaseToken, leaseCheck);

        Instant now = Instant.now();
        TrackPackageRecord record = new TrackPackageRecord(
                UUID.randomUUID(),
                videoAssetId,
                sourceVersionId,
                sourceVersionNumber,
                packageUuid,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS,
                PROVIDER_R2_HLS.value(),
                bucket,
                verification.basePrefix().value(),
                verification.entryManifestKey().value(),
                verification.entryManifestSha256().value(),
                null,
                segDur,
                durationSeconds,
                null,
                null,
                renditionsJson,
                artifactsManifestJson,
                verification.verifiedTotalBytes(),
                verification.verifiedObjectCount(),
                "READY",
                now,
                verification.verifiedAt(),
                now
        );
        try {
            return trackPackagePort.saveNewReadyPackage(record);
        } catch (DataIntegrityViolationException raceEx) {
            // Reconcile benign duplicate completion race against uq_hls_track_pkg_one_ready
            return trackPackagePort.findReadyPackage(
                    videoAssetId, sourceVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
            ).orElseThrow(() -> raceEx);
        }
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
        if (existingOpt.isPresent()) {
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
        try (LocalHlsAudioPackagingResult local = packagingEngine.packageAudioOnlySource(
                localAudioSourcePath,
                6,
                audioStreamIndex,
                referenceDurationSeconds,
                maxDurationDriftSeconds
        )) {
            durationSeconds = local.verificationReport().probedDurationSeconds();
            sampleRateHz = local.verificationReport().sampleRateHz();
            channels = local.verificationReport().channels();
            segDur = 6;
            var inv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    local, audioAssetId, sourceVersionNumber, packageUuid, PROVIDER_R2_HLS, destination
            );
            var manifest = inv.expectedManifest();
            renditionsJson = manifest.renditionsSummaryJson();
            artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
            verification = storagePort.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(
                            destination,
                            bucket,
                            manifest,
                            inv.openArtifactStreamSource()
                    )
            );
        } catch (IOException ex) {
            throw new UncheckedIOException("AUDIO_ONLY packaging/upload failed.", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AUDIO_ONLY packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("AUDIO_ONLY packaging timed out.", ex);
        }

        requireLeaseStillHeld(leaseToken, leaseCheck);

        Instant now = Instant.now();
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
        try {
            return trackPackagePort.saveNewReadyPackage(record);
        } catch (DataIntegrityViolationException raceEx) {
            return trackPackagePort.findReadyPackage(
                    audioAssetId, sourceVersionNumber, HlsPackageMode.AUDIO_ONLY, destination
            ).orElseThrow(() -> raceEx);
        }
    }

    private static void requireLeaseStillHeld(String leaseToken, LeaseFencingCheck leaseCheck) {
        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
            throw new StalePackagingLeaseException("Stale worker lease detected for lease token: " + leaseToken);
        }
    }

    @FunctionalInterface
    public interface LeaseFencingCheck {
        boolean isLeaseStillHeld(String leaseToken);
    }

    public static final class StalePackagingLeaseException extends RuntimeException {
        public StalePackagingLeaseException(String message) {
            super(message);
        }
    }
}
