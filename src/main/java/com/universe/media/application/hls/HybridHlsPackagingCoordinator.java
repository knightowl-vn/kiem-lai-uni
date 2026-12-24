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
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsPackagingProgressTracker;
import com.universe.media.infrastructure.hls.HlsSpoolUploaderProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult;
import com.universe.media.infrastructure.hls.LocalHlsPackageInventory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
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

    private static final Logger log = LoggerFactory.getLogger(HybridHlsPackagingCoordinator.class);
    private static final StorageProviderId PROVIDER_R2_HLS = StorageProviderId.of("r2-hls");

    private final LocalFfmpegHlsPackagingEngine packagingEngine;
    private final HlsDualDestinationStoragePort storagePort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final HlsStorageKeyFormat storageKeyFormat;
    private final HlsSpoolUploaderProperties spoolUploaderProperties;

    public HybridHlsPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort
    ) {
        this(packagingEngine, storagePort, trackPackagePort, HlsStorageKeyFormat.V1, HlsSpoolUploaderProperties.disabledDefaults());
    }

    @Autowired
    public HybridHlsPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            @Value("${media.hls.storage.key-format:V1}") String storageKeyFormat,
            @org.springframework.beans.factory.annotation.Autowired(required = false) HlsSpoolUploaderProperties spoolUploaderProperties
    ) {
        this(
                packagingEngine,
                storagePort,
                trackPackagePort,
                HlsStorageKeyFormat.fromPropertyOrDefault(storageKeyFormat),
                spoolUploaderProperties != null ? spoolUploaderProperties : HlsSpoolUploaderProperties.disabledDefaults()
        );
    }

    public HybridHlsPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            HlsStorageKeyFormat storageKeyFormat,
            HlsSpoolUploaderProperties spoolUploaderProperties
    ) {
        this.packagingEngine = Objects.requireNonNull(packagingEngine, "packagingEngine cannot be null.");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort cannot be null.");
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.storageKeyFormat = storageKeyFormat != null ? storageKeyFormat : HlsStorageKeyFormat.V1;
        this.spoolUploaderProperties = spoolUploaderProperties != null
                ? spoolUploaderProperties
                : HlsSpoolUploaderProperties.disabledDefaults();
    }

    public HlsStorageKeyFormat storageKeyFormat() {
        return storageKeyFormat;
    }

    public boolean isStreamingSpoolEnabled() {
        return spoolUploaderProperties.enabled();
    }

    public TrackPackageRecord ensureVideoOnlyPackagedOnce(
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localVideoSourcePath,
            String leaseToken,
            LeaseFencingCheck leaseCheck
    ) {
        return ensureVideoOnlyPackagedOnce(
                videoAssetId,
                sourceVersionId,
                sourceVersionNumber,
                localVideoSourcePath,
                leaseToken,
                leaseCheck,
                HlsPhysicalUploadLifecycleObserver.NO_OP,
                null,
                SourceStabilityCheck.NO_OP,
                null,
                null
        );
    }

    public TrackPackageRecord ensureVideoOnlyPackagedOnce(
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localVideoSourcePath,
            String leaseToken,
            LeaseFencingCheck leaseCheck,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            ReadyTrackPackagePublisher readyPublisher,
            SourceStabilityCheck sourceStabilityCheck,
            HlsRequestedRenditions requestedRenditions,
            HlsPackagingProgressTracker progressTracker
    ) {
        return ensureVideoOnlyPackagedOnce(
                videoAssetId,
                sourceVersionId,
                sourceVersionNumber,
                localVideoSourcePath,
                leaseToken,
                leaseCheck,
                uploadLifecycleObserver,
                readyPublisher,
                sourceStabilityCheck,
                requestedRenditions,
                progressTracker,
                HlsEncodingProfile.COMPAT_H264_V1,
                null
        );
    }

    public TrackPackageRecord ensureVideoOnlyPackagedOnce(
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localVideoSourcePath,
            String leaseToken,
            LeaseFencingCheck leaseCheck,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            ReadyTrackPackagePublisher readyPublisher,
            SourceStabilityCheck sourceStabilityCheck,
            HlsRequestedRenditions requestedRenditions,
            HlsPackagingProgressTracker progressTracker,
            HlsEncodingProfile encodingProfile,
            Integer segmentDurationSecondsOverride
    ) {
        return ensureVideoOnlyPackagedOnce(
                videoAssetId,
                sourceVersionId,
                sourceVersionNumber,
                localVideoSourcePath,
                leaseToken,
                leaseCheck,
                uploadLifecycleObserver,
                readyPublisher,
                sourceStabilityCheck,
                requestedRenditions,
                progressTracker,
                encodingProfile,
                segmentDurationSecondsOverride,
                null
        );
    }

    public TrackPackageRecord ensureVideoOnlyPackagedOnce(
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            Path localVideoSourcePath,
            String leaseToken,
            LeaseFencingCheck leaseCheck,
            HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver,
            ReadyTrackPackagePublisher readyPublisher,
            SourceStabilityCheck sourceStabilityCheck,
            HlsRequestedRenditions requestedRenditions,
            HlsPackagingProgressTracker progressTracker,
            HlsEncodingProfile encodingProfile,
            Integer segmentDurationSecondsOverride,
            String effectiveX264PresetOverride
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1.");
        }
        Objects.requireNonNull(localVideoSourcePath, "localVideoSourcePath cannot be null.");
        requireLeaseStillHeld(leaseToken, leaseCheck);

        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
        String validatedPresetOverride =
                HlsEncodingProfile.validateEffectivePresetForProfile(effectiveProfile, effectiveX264PresetOverride);
        int requestedSegDur = segmentDurationSecondsOverride != null
                ? segmentDurationSecondsOverride
                : effectiveProfile.effectiveSegmentDurationSeconds(ClaimMediaVideoPackagingJobUseCase.DEFAULT_SEGMENT_DURATION_SECONDS);

        Optional<TrackPackageRecord> existingOpt = trackPackagePort.findReadyPackage(
                videoAssetId, sourceVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        if (existingOpt.isPresent()
                && (readyPublisher == null
                        || CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                                existingOpt.get(),
                                videoAssetId,
                                sourceVersionId,
                                sourceVersionNumber,
                                requestedRenditions,
                                effectiveProfile,
                                segmentDurationSecondsOverride,
                                validatedPresetOverride))) {
            return existingOpt.get();
        }

        UUID packageUuid = UUID.randomUUID();
        String bucket = storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS);

        HlsPackagingProgressTracker effectiveTracker = progressTracker;
        HlsTypedPackageVerification verification;
        Double durationSeconds;
        String renditionsJson;
        String artifactsManifestJson;
        int segDur;
        String persistedEncodingProfileId = effectiveProfile.id();
        String persistedEffectivePreset = validatedPresetOverride != null
                ? validatedPresetOverride
                : (effectiveProfile == HlsEncodingProfile.EFFICIENT_H264_V1 ? "slow" : null);
        boolean hasActiveLf02Barrier = sourceStabilityCheck != null && sourceStabilityCheck != SourceStabilityCheck.NO_OP;
        boolean useStreamingSpool = spoolUploaderProperties.enabled()
                && (!hasActiveLf02Barrier || spoolUploaderProperties.allowPreLf02PublicBinaryUpload());
        if (spoolUploaderProperties.enabled() && hasActiveLf02Barrier && !spoolUploaderProperties.allowPreLf02PublicBinaryUpload()) {
            log.info(
                    "Streaming-spool enabled for videoAsset={} v{}, but falling back fail-closed to batch encode-then-upload "
                            + "because LF-02 source stability barrier is active and allow-pre-lf02-public-binary-upload=false.",
                    videoAssetId, sourceVersionNumber
            );
        }
        boolean useProfileAwareEngine = effectiveProfile != HlsEncodingProfile.COMPAT_H264_V1
                || segmentDurationSecondsOverride != null
                || validatedPresetOverride != null;
        if (useStreamingSpool) {
            try {
                LocalFfmpegHlsPackagingEngine.SpoolVideoPackagingResult spoolRes = useProfileAwareEngine
                        ? packagingEngine.packageVideoOnlySourceWithSpool(
                                localVideoSourcePath,
                                requestedRenditions,
                                storageKeyFormat,
                                videoAssetId,
                                sourceVersionNumber,
                                packageUuid,
                                PROVIDER_R2_HLS,
                                HlsStorageDestination.PUBLIC_HLS,
                                bucket,
                                spoolUploaderProperties,
                                storagePort,
                                () -> leaseCheck == null || leaseCheck.isLeaseStillHeld(leaseToken),
                                uploadLifecycleObserver,
                                sourceStabilityCheck != null ? sourceStabilityCheck::verifySourceUnchanged : null,
                                effectiveTracker,
                                null,
                                null,
                                requestedSegDur,
                                effectiveProfile,
                                validatedPresetOverride
                        )
                        : packagingEngine.packageVideoOnlySourceWithSpool(
                                localVideoSourcePath,
                                requestedRenditions,
                                storageKeyFormat,
                                videoAssetId,
                                sourceVersionNumber,
                                packageUuid,
                                PROVIDER_R2_HLS,
                                HlsStorageDestination.PUBLIC_HLS,
                                bucket,
                                spoolUploaderProperties,
                                storagePort,
                                () -> leaseCheck == null || leaseCheck.isLeaseStillHeld(leaseToken),
                                uploadLifecycleObserver,
                                sourceStabilityCheck != null ? sourceStabilityCheck::verifySourceUnchanged : null,
                                effectiveTracker,
                                null,
                                null
                        );
                durationSeconds = spoolRes.probedSource().durationSeconds();
                segDur = spoolRes.plan().segmentDurationSeconds();
                persistedEncodingProfileId = spoolRes.plan().encodingProfile().id();
                persistedEffectivePreset = spoolRes.plan().effectiveX264Preset() != null
                        ? spoolRes.plan().effectiveX264Preset()
                        : persistedEffectivePreset;
                var manifest = spoolRes.spoolResult().manifest();
                renditionsJson = manifest.renditionsSummaryJson();
                artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
                verification = spoolRes.spoolResult().verification();
            } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
                throw new UnsupportedHlsSourceMediaException("Unsupported VIDEO_ONLY HLS source: " + ex.getMessage(), ex);
            } catch (IOException ex) {
                throw classifyIoFailure("VIDEO_ONLY", ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new HlsLocalPackagingException("VIDEO_ONLY spool packaging interrupted.", ex);
            } catch (TimeoutException ex) {
                throw new HlsLocalPackagingException("VIDEO_ONLY spool packaging timed out.", ex);
            }
        } else {
            try (LocalHlsPackagingResult local = useProfileAwareEngine
                    ? packagingEngine.packageVideoOnlySource(
                            localVideoSourcePath,
                            requestedSegDur,
                            HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                            HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                            requestedRenditions,
                            storageKeyFormat,
                            effectiveTracker,
                            effectiveTracker != null
                                    ? () -> leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)
                                    : null,
                            effectiveProfile,
                            validatedPresetOverride
                    )
                    : ((effectiveTracker != null)
                            ? packagingEngine.packageVideoOnlySource(
                                    localVideoSourcePath,
                                    requestedRenditions,
                                    storageKeyFormat,
                                    effectiveTracker,
                                    () -> leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)
                            )
                            : ((requestedRenditions != null || storageKeyFormat == HlsStorageKeyFormat.V2)
                                    ? packagingEngine.packageVideoOnlySource(localVideoSourcePath, requestedRenditions, storageKeyFormat)
                                    : packagingEngine.packageVideoOnlySource(localVideoSourcePath)))) {
                requireLeaseStillHeld(leaseToken, leaseCheck);
                // LF-02: Re-verify direct local-first source identity & SHA-256 AFTER FFmpeg reads
                // and BEFORE uploading any artifact to cloud storage or committing READY metadata.
                if (sourceStabilityCheck != null) {
                    sourceStabilityCheck.verifySourceUnchanged();
                }
                if (effectiveTracker != null) {
                    effectiveTracker.markUploadingVideo();
                }
                durationSeconds = local.probedSource().durationSeconds();
                segDur = local.plan().segmentDurationSeconds();
                persistedEncodingProfileId = local.plan().encodingProfile().id();
                persistedEffectivePreset = local.plan().effectiveX264Preset() != null
                        ? local.plan().effectiveX264Preset()
                        : persistedEffectivePreset;
                var inv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                        local,
                        videoAssetId,
                        sourceVersionNumber,
                        packageUuid,
                        PROVIDER_R2_HLS,
                        HlsStorageDestination.PUBLIC_HLS,
                        storageKeyFormat
                );
                var manifest = inv.expectedManifest();
                renditionsJson = manifest.renditionsSummaryJson();
                artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
                verification = storagePort.uploadAndVerifyTypedPackage(
                        new HlsTypedPackageUploadCommand(
                                HlsStorageDestination.PUBLIC_HLS,
                                bucket,
                                manifest,
                                inv.openArtifactStreamSource(),
                                uploadLifecycleObserver
                        )
                );
            } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
                throw new UnsupportedHlsSourceMediaException("Unsupported VIDEO_ONLY HLS source: " + ex.getMessage(), ex);
            } catch (IOException ex) {
                throw classifyIoFailure("VIDEO_ONLY", ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new HlsLocalPackagingException("VIDEO_ONLY packaging interrupted.", ex);
            } catch (TimeoutException ex) {
                throw new HlsLocalPackagingException("VIDEO_ONLY packaging timed out.", ex);
            }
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
                now,
                persistedEncodingProfileId,
                persistedEffectivePreset
        );
        if (readyPublisher != null) {
            return readyPublisher.publish(record);
        }
        try {
            return trackPackagePort.saveNewReadyPackage(record);
        } catch (DataIntegrityViolationException raceEx) {
            // Reconcile benign duplicate completion race against uq_hls_track_pkg_one_ready ONLY when fully compatible
            requireLeaseStillHeld(leaseToken, leaseCheck);
            final String expectedWinnerPreset = persistedEffectivePreset;
            return trackPackagePort.findReadyPackage(
                    videoAssetId, sourceVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
            ).filter(winner -> CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                    winner, videoAssetId, sourceVersionId, sourceVersionNumber, requestedRenditions, effectiveProfile, segDur, expectedWinnerPreset))
                    .orElseThrow(() -> raceEx);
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
                        || CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyAudioPackage(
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
        try (LocalHlsAudioPackagingResult local = packagingEngine.packageAudioOnlySource(
                localAudioSourcePath,
                segmentDurationSeconds,
                audioStreamIndex,
                referenceDurationSeconds,
                maxDurationDriftSeconds
        )) {
            requireLeaseStillHeld(leaseToken, leaseCheck);
            // LF-02: Re-verify direct local-first audio source identity & SHA-256 AFTER FFmpeg reads
            // and BEFORE uploading any artifact to cloud storage or committing READY metadata.
            if (sourceStabilityCheck != null) {
                sourceStabilityCheck.verifySourceUnchanged();
            }
            durationSeconds = local.verificationReport().probedDurationSeconds();
            sampleRateHz = local.verificationReport().sampleRateHz();
            channels = local.verificationReport().channels();
            segDur = segmentDurationSeconds;
            var inv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    local, audioAssetId, sourceVersionNumber, packageUuid, PROVIDER_R2_HLS, destination, storageKeyFormat
            );
            var manifest = inv.expectedManifest();
            renditionsJson = manifest.renditionsSummaryJson();
            artifactsManifestJson = HlsTypedPackageManifestJsonCodec.serialize(manifest);
            verification = storagePort.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(
                            destination,
                            bucket,
                            manifest,
                            inv.openArtifactStreamSource(),
                            uploadLifecycleObserver
                    )
            );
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
        if (readyPublisher != null) {
            // Atomic locked fencing, reference validation, optional supersession, and READY commit
            // execute inside a single short DB transaction owned by readyPublisher.
            return readyPublisher.publish(record);
        }
        if (existingOpt.isPresent() && !targetVideoPackageId.equals(existingOpt.get().targetVideoPackageId())) {
            // Direct callers without an authoritative locked publisher fail closed instead of performing
            // an unlocked, non-atomic supersession that could invalidate another active video's audio.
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
            ).filter(winner -> CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyAudioPackage(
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
        boolean isLeaseStillHeld(String leaseToken);
    }

    @FunctionalInterface
    public interface ReadyTrackPackagePublisher {
        TrackPackageRecord publish(TrackPackageRecord candidate);
    }

    /**
     * Post-encode, pre-upload source stability check for zero-copy local-first sources (LF-02).
     */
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
