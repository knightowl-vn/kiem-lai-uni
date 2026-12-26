package com.universe.media.application.hls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackReferenceAssessment;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Canonical HLS retention, lease-fencing, audio publication, and candidate validation policy
 * (extracted in MS08-VIDEO-LEGACY-RETIREMENT02 EX-02).
 *
 * <p>Decoupled from legacy Gen 1 {@code media_video_hls_packages} writes and Gen 2 exclusive-prefix
 * video publication; supports both V115 {@code current_package_id = NULL} leases and historical rows.
 */
@Service
public class HlsPackagingRetentionPolicy {

    public static final Duration SUPERSEDED_RETENTION_GRACE = Duration.ofDays(7);

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final ClockPort clockPort;

    public HlsPackagingRetentionPolicy(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this(mediaAssetRepositoryPort, null, packagingJobRepositoryPort, trackPackagePort, clockPort);
    }

    @Autowired
    public HlsPackagingRetentionPolicy(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = mediaAssetVersionRepositoryPort;
        this.packagingJobRepositoryPort = Objects.requireNonNull(
                packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(
                trackPackagePort, "MediaHlsTrackPackagePort cannot be null."
        );
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    @Transactional(readOnly = true)
    public boolean isVideoLeaseStillAuthoritativelyHeld(
            UUID videoAssetId,
            UUID jobId,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber
    ) {
        if (videoAssetId == null || jobId == null || workerId == null || workerId.isBlank()
                || expectedLeaseGeneration < 1L || expectedVideoVersionNumber < 1) {
            return false;
        }
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findById(videoAssetId);
        if (assetOpt.isEmpty()) {
            return false;
        }
        MediaAsset asset = assetOpt.get();
        if (asset.getStatus() != MediaAssetStatus.ACTIVE
                || asset.getMediaType() != MediaType.VIDEO
                || asset.getCurrentVersionNumber() != expectedVideoVersionNumber) {
            return false;
        }
        Optional<MediaVideoPackagingJob> jobOpt = packagingJobRepositoryPort.findById(jobId);
        if (jobOpt.isEmpty()) {
            return false;
        }
        MediaVideoPackagingJob job = jobOpt.get();
        Instant now = clockPort.now();
        return videoAssetId.equals(job.getAssetId())
                && job.getPackagingMode() == MediaVideoPackagingMode.HYBRID
                && job.getSourceVersionNumber() == expectedVideoVersionNumber
                && job.getStatus() == MediaVideoPackagingJobStatus.LEASED
                && job.getLeaseGeneration() == expectedLeaseGeneration
                && workerId.trim().equals(job.getLeaseOwner())
                && job.isLeaseActiveAt(now);
    }

    @Transactional(readOnly = true)
    public boolean isAudioLeaseAndSourceStillAuthoritativelyHeld(
            UUID videoAssetId,
            UUID jobId,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            UUID audioAssetId,
            int expectedAudioVersionNumber,
            HlsStorageDestination destination
    ) {
        if (!isVideoLeaseStillAuthoritativelyHeld(
                videoAssetId, jobId, workerId, expectedLeaseGeneration, expectedVideoVersionNumber)) {
            return false;
        }
        if (audioAssetId == null || expectedAudioVersionNumber < 1 || destination == null) {
            return false;
        }
        Optional<MediaAsset> audioOpt = mediaAssetRepositoryPort.findById(audioAssetId);
        if (audioOpt.isEmpty()) {
            return false;
        }
        MediaAsset audio = audioOpt.get();
        if (audio.getStatus() != MediaAssetStatus.ACTIVE
                || audio.getMediaType() != MediaType.AUDIO
                || audio.getCurrentVersionNumber() != expectedAudioVersionNumber) {
            return false;
        }
        if (destination == HlsStorageDestination.PUBLIC_HLS && audio.getVisibility() != MediaVisibility.PUBLIC) {
            return false;
        }
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TrackPackageRecord publishVerifiedAudioOnlyReadyPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageIdOrNull,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            UUID expectedTargetVideoPackageId,
            UUID audioAssetId,
            UUID expectedAudioSourceVersionId,
            int expectedAudioVersionNumber,
            HlsStorageDestination destination,
            TrackPackageRecord candidateRecord,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedTargetVideoPackageId, "expectedTargetVideoPackageId cannot be null.");
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(expectedAudioSourceVersionId, "expectedAudioSourceVersionId cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");
        Objects.requireNonNull(candidateRecord, "candidateRecord cannot be null.");
        if (videoAssetId.equals(audioAssetId)) {
            throw new IllegalArgumentException("videoAssetId and audioAssetId cannot be identical.");
        }
        if (candidateRecord.packageMode() != HlsPackageMode.AUDIO_ONLY
                || candidateRecord.destination() != destination
                || !audioAssetId.equals(candidateRecord.assetId())
                || !expectedAudioSourceVersionId.equals(candidateRecord.sourceVersionId())
                || candidateRecord.sourceVersionNumber() != expectedAudioVersionNumber
                || !expectedTargetVideoPackageId.equals(candidateRecord.targetVideoPackageId())) {
            throw new IllegalArgumentException("AUDIO_ONLY candidate record identity mismatch.");
        }

        // STEP 1: Deterministic MediaAsset lock ordering by UUID string ascending
        MediaAsset videoAsset;
        MediaAsset audioAsset;
        if (videoAssetId.toString().compareTo(audioAssetId.toString()) < 0) {
            videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
            audioAsset = mediaAssetRepositoryPort.findByIdForUpdate(audioAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(audioAssetId));
        } else {
            audioAsset = mediaAssetRepositoryPort.findByIdForUpdate(audioAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(audioAssetId));
            videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        }

        // STEP 2: Job lock SECOND
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));

        Instant lockedNow = clockPort.now();
        validateAuthoritativeHybridLeaseAndVideoAsset(
                videoAsset, job, attemptPackageIdOrNull, workerId, expectedLeaseGeneration, expectedVideoVersionNumber, lockedNow
        );

        if (audioAsset.getStatus() != MediaAssetStatus.ACTIVE
                || audioAsset.getMediaType() != MediaType.AUDIO
                || audioAsset.getCurrentVersionNumber() != expectedAudioVersionNumber) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] changed or became inactive before READY publication."
            );
        }
        verifyCurrentVersionUuidMatchesIfAvailable(audioAssetId, expectedAudioVersionNumber, expectedAudioSourceVersionId);

        if (destination == HlsStorageDestination.PUBLIC_HLS && audioAsset.getVisibility() != MediaVisibility.PUBLIC) {
            throw new UnsupportedHlsSourceMediaException(
                    "Protected audio asset [" + audioAssetId + "] with visibility " + audioAsset.getVisibility()
                            + " cannot be published to PUBLIC_HLS."
            );
        }

        // STEP 3: Candidate fencing & consumer track reference assessment
        List<MediaHlsAudioTrackTargetProvider> providers = audioTrackTargetProviders != null
                ? audioTrackTargetProviders
                : List.of();
        enforceCandidatePackagingFence(videoAsset, job, providers);
        String logicalAccessMode = destination == HlsStorageDestination.PRIVATE_HLS ? "PRIVATE" : "PUBLIC";
        boolean anyTargetVideoEligible = false;
        boolean anyOtherActiveVideoRef = false;
        boolean anyAmbiguousRef = false;
        for (MediaHlsAudioTrackTargetProvider provider : providers) {
            if (provider == null) {
                continue;
            }
            AudioTrackReferenceAssessment assessment = provider.assessAudioTrackReferencesForPublication(
                    videoAssetId, jobId, videoAsset.getClientTag(), audioAssetId, logicalAccessMode
            );
            if (assessment == null) {
                anyAmbiguousRef = true;
            } else {
                anyTargetVideoEligible |= assessment.targetVideoEligible();
                anyOtherActiveVideoRef |= assessment.referencedByOtherActiveVideoTarget();
                anyAmbiguousRef |= assessment.ambiguousOrUnattachedReference();
            }
        }
        if (!providers.isEmpty() && !anyTargetVideoEligible) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] is no longer an active " + logicalAccessMode
                            + " track for video asset [" + videoAssetId + "] at publication commit."
            );
        }

        // STEP 4: Verify target VIDEO_ONLY READY package and lock any existing READY AUDIO_ONLY package
        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId, expectedVideoVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        if (readyVideoOpt.isEmpty() || !expectedTargetVideoPackageId.equals(readyVideoOpt.get().id())) {
            throw new StalePackagingLeaseException(
                    "Authoritative READY VIDEO_ONLY target package [" + expectedTargetVideoPackageId
                            + "] is no longer active for video asset [" + videoAssetId + "] v"
                            + expectedVideoVersionNumber + "."
            );
        }

        Optional<TrackPackageRecord> existingAudioOpt = trackPackagePort.findReadyPackageForUpdate(
                audioAssetId, expectedAudioVersionNumber, HlsPackageMode.AUDIO_ONLY, destination
        );
        if (existingAudioOpt.isPresent()) {
            TrackPackageRecord existing = existingAudioOpt.get();
            if (isCompatibleReadyAudioPackage(
                    existing, audioAssetId, expectedAudioSourceVersionId, expectedAudioVersionNumber, destination, expectedTargetVideoPackageId)) {
                return existing;
            }
            assertSafeToSupersedeExistingAudioPackage(
                    videoAssetId, expectedVideoVersionNumber, expectedTargetVideoPackageId,
                    audioAssetId, existing, providers.isEmpty(), anyOtherActiveVideoRef, anyAmbiguousRef
            );
            trackPackagePort.markSupersededWithoutRemoteDelete(
                    existing.id(), lockedNow, lockedNow.plus(SUPERSEDED_RETENTION_GRACE)
            );
        }

        TrackPackageRecord timestamped = withLockedTimestamps(candidateRecord, lockedNow);
        return trackPackagePort.saveNewReadyPackage(timestamped);
    }

    private void validateAuthoritativeHybridLeaseAndVideoAsset(
            MediaAsset videoAsset,
            MediaVideoPackagingJob job,
            UUID attemptPackageIdOrNull,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            Instant lockedNow
    ) {
        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE
                || videoAsset.getMediaType() != MediaType.VIDEO
                || videoAsset.getCurrentVersionNumber() != expectedVideoVersionNumber) {
            throw new StalePackagingLeaseException("Video asset [" + videoAsset.getId() + "] changed or became inactive.");
        }
        if (!videoAsset.getId().equals(job.getAssetId())
                || job.getPackagingMode() != MediaVideoPackagingMode.HYBRID
                || job.getSourceVersionNumber() != expectedVideoVersionNumber
                || job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getLeaseGeneration() != expectedLeaseGeneration
                || !workerId.trim().equals(job.getLeaseOwner())
                || !job.isLeaseActiveAt(lockedNow)) {
            throw new StalePackagingLeaseException("Hybrid packaging lease is stale or expired for job [" + job.getId() + "].");
        }
        if (attemptPackageIdOrNull != null && !attemptPackageIdOrNull.equals(job.getCurrentPackageId())) {
            throw new StalePackagingLeaseException("Hybrid packaging attempt package mismatch for job [" + job.getId() + "].");
        }
    }

    private void verifyCurrentVersionUuidMatchesIfAvailable(UUID assetId, int versionNumber, UUID expectedVersionId) {
        if (mediaAssetVersionRepositoryPort == null) {
            return;
        }
        Optional<MediaAssetVersion> verOpt = mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(assetId, versionNumber);
        if (verOpt.isEmpty() || !expectedVersionId.equals(verOpt.get().getId())) {
            throw new StalePackagingLeaseException(
                    "MediaAssetVersion identity mismatch for asset [" + assetId + "] v" + versionNumber + "."
            );
        }
    }

    private void enforceCandidatePackagingFence(
            MediaAsset videoAsset,
            MediaVideoPackagingJob job,
            List<MediaHlsAudioTrackTargetProvider> providers
    ) {
        for (MediaHlsAudioTrackTargetProvider provider : providers) {
            if (provider == null) {
                continue;
            }
            var fence = provider.assessPackagingJobFence(videoAsset.getId(), job.getId(), videoAsset.getClientTag());
            if (fence != null && fence.candidateOwned() && !fence.allowExecution()) {
                throw new StalePackagingLeaseException(
                        fence.reason() != null && !fence.reason().isBlank()
                                ? fence.reason()
                                : "Candidate packaging fence rejected publication for job [" + job.getId() + "]."
                );
            }
        }
    }

    private void assertSafeToSupersedeExistingAudioPackage(
            UUID videoAssetId,
            int expectedVideoVersionNumber,
            UUID expectedTargetVideoPackageId,
            UUID audioAssetId,
            TrackPackageRecord existing,
            boolean noProvidersRegistered,
            boolean anyOtherActiveVideoRef,
            boolean anyAmbiguousRef
    ) {
        if (noProvidersRegistered || anyOtherActiveVideoRef || anyAmbiguousRef) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existing.id(),
                    existing.targetVideoPackageId(),
                    expectedTargetVideoPackageId,
                    "Refused to supersede existing READY AUDIO_ONLY package [" + existing.id()
                            + "] because active consumer references could not be proven exclusive to video asset ["
                            + videoAssetId + "] v" + expectedVideoVersionNumber + "."
            );
        }
    }

    public static void validateCandidateVideoPackageAgainstLockedJob(
            MediaVideoPackagingJob job,
            HlsRequestedRenditions requestedRenditions,
            TrackPackageRecord candidate
    ) {
        Objects.requireNonNull(job, "job cannot be null.");
        Objects.requireNonNull(candidate, "candidate cannot be null.");

        if (candidate.packageMode() != HlsPackageMode.VIDEO_ONLY
                || candidate.destination() != HlsStorageDestination.PUBLIC_HLS
                || !job.getAssetId().equals(candidate.assetId())
                || !job.getSourceVersionId().equals(candidate.sourceVersionId())
                || candidate.sourceVersionNumber() != job.getSourceVersionNumber()) {
            throw new IllegalArgumentException("VIDEO_ONLY candidate record identity mismatch against locked job [" + job.getId() + "].");
        }

        ClaimMediaVideoPackagingJobUseCase.validateSegmentDurationSeconds(candidate.segmentDurationSeconds());

        HlsEncodingProfile jobEffectiveProfile = job.effectiveEncodingProfile();
        HlsEncodingProfile candidateProfileParsed = HlsEncodingProfile.fromIdOrNull(candidate.encodingProfile());
        if (job.getEncodingProfile() != null) {
            if (candidateProfileParsed == null || candidateProfileParsed != job.getEncodingProfile()) {
                throw new IllegalArgumentException(
                        "VIDEO_ONLY candidate encodingProfile (" + candidate.encodingProfile()
                                + ") does not match locked job [" + job.getId() + "] encodingProfile ("
                                + job.getEncodingProfile().id() + ")."
                );
            }
        } else if (candidateProfileParsed != null && candidateProfileParsed != jobEffectiveProfile) {
            throw new IllegalArgumentException(
                    "VIDEO_ONLY candidate encodingProfile (" + candidateProfileParsed.id()
                            + ") conflicts with locked job [" + job.getId() + "] profile."
            );
        }

        if (job.getEffectiveSegmentDurationSeconds() != null
                && candidate.segmentDurationSeconds() != job.getEffectiveSegmentDurationSeconds()) {
            throw new IllegalArgumentException(
                    "VIDEO_ONLY candidate segmentDurationSeconds (" + candidate.segmentDurationSeconds()
                            + ") does not match locked job [" + job.getId() + "] effectiveSegmentDurationSeconds ("
                            + job.getEffectiveSegmentDurationSeconds() + ")."
            );
        }

        String candidatePreset = HlsEncodingProfile.validateEffectivePresetForProfile(
                jobEffectiveProfile, candidate.effectiveX264Preset()
        );
        if (job.getEffectiveX264Preset() != null) {
            if (candidatePreset == null || !job.getEffectiveX264Preset().equals(candidatePreset)) {
                throw new IllegalArgumentException(
                        "VIDEO_ONLY candidate effectiveX264Preset (" + candidatePreset
                                + ") does not match locked job [" + job.getId() + "] effectiveX264Preset ("
                                + job.getEffectiveX264Preset() + ")."
                );
            }
        }

        if (requestedRenditions != null) {
            List<String> actualRenditions =
                    MediaHlsHybridPackagingContractService.extractReadyVideoRenditionIds(candidate.renditionsJson());
            if (!requestedRenditions.matchesActualRenditionIds(actualRenditions)) {
                throw new IllegalArgumentException(
                        "VIDEO_ONLY candidate renditions " + actualRenditions
                                + " do not match locked job [" + job.getId() + "] requestedRenditions ["
                                + requestedRenditions.toCanonicalCsv() + "]."
                );
            }
        }

        if (candidate.renditionsJson() != null && !candidate.renditionsJson().isBlank()) {
            JsonNode root;
            try {
                root = OBJECT_MAPPER.readTree(candidate.renditionsJson());
            } catch (Exception ex) {
                throw new IllegalArgumentException(
                        "VIDEO_ONLY candidate renditionsJson is malformed for job [" + job.getId() + "].", ex
                );
            }
            if (root.isObject()) {
                JsonNode jsonProfileNode = root.get("profile");
                if (jsonProfileNode != null && !jsonProfileNode.isNull()) {
                    if (!jsonProfileNode.isTextual()) {
                        throw new IllegalArgumentException("VIDEO_ONLY candidate renditionsJson 'profile' must be a string.");
                    }
                    HlsEncodingProfile jsonProfile = HlsEncodingProfile.parseRequired(jsonProfileNode.asText());
                    if (jsonProfile != jobEffectiveProfile) {
                        throw new IllegalArgumentException(
                                "VIDEO_ONLY candidate renditionsJson profile (" + jsonProfile.id()
                                        + ") conflicts with locked job [" + job.getId() + "] profile ("
                                        + jobEffectiveProfile.id() + ")."
                        );
                    }
                }
                JsonNode jsonSegDurNode = root.get("segDur");
                if (jsonSegDurNode != null && !jsonSegDurNode.isNull()) {
                    if (!jsonSegDurNode.isIntegralNumber() || jsonSegDurNode.asInt() != candidate.segmentDurationSeconds()) {
                        throw new IllegalArgumentException(
                                "VIDEO_ONLY candidate renditionsJson segDur (" + jsonSegDurNode
                                        + ") conflicts with candidate segmentDurationSeconds ("
                                        + candidate.segmentDurationSeconds() + ")."
                        );
                    }
                }
                JsonNode jsonPresetNode = root.get("preset");
                if (jsonPresetNode != null && !jsonPresetNode.isNull()) {
                    if (!jsonPresetNode.isTextual()) {
                        throw new IllegalArgumentException("VIDEO_ONLY candidate renditionsJson 'preset' must be a string.");
                    }
                    String jsonPreset = HlsEncodingProfile.validateEffectivePresetForProfile(
                            jobEffectiveProfile, jsonPresetNode.asText()
                    );
                    if (candidatePreset != null && !candidatePreset.equals(jsonPreset)) {
                        throw new IllegalArgumentException(
                                "VIDEO_ONLY candidate renditionsJson preset (" + jsonPreset
                                        + ") conflicts with candidate effectiveX264Preset (" + candidatePreset + ")."
                        );
                    }
                }
            }
        }

        if (jobEffectiveProfile.requiresStrictBitstreamMetadata()) {
            if (candidate.renditionsJson() == null || candidate.renditionsJson().isBlank()) {
                throw new IllegalArgumentException(
                        "Optimized profile '" + jobEffectiveProfile.id()
                                + "' candidate requires non-blank verified renditionsJson metadata."
                );
            }
            List<HlsMasterManifestComposer.VideoVariant> verifiedVariants =
                    MediaHlsPlaybackContractService.parseVideoVariants(
                            candidate.renditionsJson(),
                            candidate.basePrefix(),
                            jobEffectiveProfile.id(),
                            0L
                    );
            if (verifiedVariants.isEmpty()) {
                throw new IllegalArgumentException(
                        "Optimized profile '" + jobEffectiveProfile.id()
                                + "' candidate lacks required verified codecs/bandwidth metadata in renditionsJson."
                );
            }
            try {
                JsonNode root = OBJECT_MAPPER.readTree(candidate.renditionsJson());
                if (!root.isObject()
                        || !jobEffectiveProfile.id().equals(root.path("profile").asText(""))
                        || root.path("segDur").asInt(-1) != candidate.segmentDurationSeconds()) {
                    throw new IllegalArgumentException(
                            "Optimized profile '" + jobEffectiveProfile.id()
                                    + "' candidate renditionsJson must carry matching 'profile' and 'segDur' provenance."
                    );
                }
                JsonNode videoArr = root.path("video");
                if (!videoArr.isArray() || videoArr.isEmpty()) {
                    throw new IllegalArgumentException("Optimized profile candidate renditionsJson missing video array.");
                }
                for (JsonNode item : videoArr) {
                    if (item.path("codecs").asText("").isBlank()
                            || item.path("level").asText("").isBlank()
                            || item.path("bandwidth").asLong(0L) <= 0L) {
                        throw new IllegalArgumentException(
                                "Optimized profile '" + jobEffectiveProfile.id()
                                        + "' candidate tier entry missing required verified codecs, level, or bandwidth."
                        );
                    }
                }
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalArgumentException(
                        "Optimized profile '" + jobEffectiveProfile.id()
                                + "' candidate renditionsJson failed strict metadata validation.",
                        ex
                );
            }
        }
    }

    public static boolean matchesEncodingProfileAndSegmentDuration(
            TrackPackageRecord record,
            HlsEncodingProfile expectedEncodingProfile,
            Integer expectedSegmentDurationSeconds
    ) {
        return matchesEncodingProfileAndSegmentDuration(record, expectedEncodingProfile, expectedSegmentDurationSeconds, null);
    }

    public static boolean matchesEncodingProfileAndSegmentDuration(
            TrackPackageRecord record,
            HlsEncodingProfile expectedEncodingProfile,
            Integer expectedSegmentDurationSeconds,
            String expectedEffectiveX264Preset
    ) {
        if (record == null) {
            return false;
        }
        if (expectedEncodingProfile != null) {
            HlsEncodingProfile existingEffective =
                    HlsEncodingProfile.effectiveOrLegacyDefault(HlsEncodingProfile.fromIdOrNull(record.encodingProfile()));
            if (existingEffective != expectedEncodingProfile) {
                return false;
            }
        }
        if (expectedSegmentDurationSeconds != null
                && record.segmentDurationSeconds() != expectedSegmentDurationSeconds) {
            return false;
        }
        if (expectedEffectiveX264Preset != null
                && !expectedEffectiveX264Preset.equals(record.effectiveX264Preset())) {
            return false;
        }
        return true;
    }

    public static boolean isCompatibleReadyAudioPackage(
            TrackPackageRecord record,
            UUID audioAssetId,
            UUID audioSourceVersionId,
            int audioSourceVersionNumber,
            HlsStorageDestination destination,
            UUID targetVideoPackageId
    ) {
        return record != null
                && "READY".equals(record.status())
                && record.packageMode() == HlsPackageMode.AUDIO_ONLY
                && record.destination() == destination
                && audioAssetId.equals(record.assetId())
                && audioSourceVersionId.equals(record.sourceVersionId())
                && record.sourceVersionNumber() == audioSourceVersionNumber
                && targetVideoPackageId.equals(record.targetVideoPackageId());
    }

    private static TrackPackageRecord withLockedTimestamps(TrackPackageRecord c, Instant lockedNow) {
        return new TrackPackageRecord(
                c.id(),
                c.assetId(),
                c.sourceVersionId(),
                c.sourceVersionNumber(),
                c.packageUuid(),
                c.packageMode(),
                c.destination(),
                c.storageProviderId(),
                c.storageBucketName(),
                c.basePrefix(),
                c.entryManifestKey(),
                c.entryManifestSha256(),
                c.targetVideoPackageId(),
                c.segmentDurationSeconds(),
                c.durationSeconds(),
                c.sampleRateHz(),
                c.channels(),
                c.renditionsJson(),
                c.artifactsManifestJson(),
                c.totalSizeBytes(),
                c.objectCount(),
                "READY",
                lockedNow,
                c.verifiedAt() != null ? c.verifiedAt() : lockedNow,
                lockedNow,
                c.encodingProfile(),
                c.effectiveX264Preset()
        );
    }
}
