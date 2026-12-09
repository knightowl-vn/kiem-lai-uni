package com.universe.screen.infrastructure.persistence;

import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;

import java.util.Objects;
import java.util.UUID;

public final class ScreenEntryVideoReplacementPersistenceMapper {

    private ScreenEntryVideoReplacementPersistenceMapper() {
    }

    public static ScreenEntryVideoReplacementJpaEntity toEntity(ScreenEntryVideoReplacement domain) {
        Objects.requireNonNull(domain, "replacement domain object cannot be null.");
        return new ScreenEntryVideoReplacementJpaEntity(
                domain.getId().toString(),
                domain.getScreenEntryId().toString(),
                domain.getIdempotencyKey(),
                domain.getRequestSemanticFingerprintSha256(),
                uuidToString(domain.getSupersedesReplacementId()),
                domain.getCandidateGeneration(),
                domain.getPreparationOwnerId(),
                domain.getPreparationLeaseExpiresAt(),
                domain.getPreparationAttempt(),
                domain.getBaseLiveVideoMediaAssetId().toString(),
                domain.getBaseLiveVideoVersionNumber(),
                domain.getCandidateVideoMediaAssetId().toString(),
                domain.getCandidateVideoVersionNumber(),
                domain.getCandidateVideoRelativePath(),
                domain.getCandidateVideoSourceSizeBytes(),
                domain.getCandidateVideoSourceMtimeEpochMs(),
                domain.getCandidateVideoSourceMtimeSubmsNanos(),
                domain.getCandidateVideoSourceFileKey(),
                domain.getCandidateVideoSha256(),
                domain.getCandidateVideoDurationSeconds(),
                domain.getRequestedRenditions(),
                domain.getCandidateOriginalAudioMediaAssetId().toString(),
                domain.getCandidateOriginalAudioVersionNumber(),
                domain.getCandidateOriginalAudioLanguage(),
                domain.getCandidateOriginalAudioLabel(),
                uuidToString(domain.getCandidateDubbedAudioMediaAssetId()),
                domain.getCandidateDubbedAudioVersionNumber(),
                domain.getCandidateDubbedAudioRelativePath(),
                domain.getCandidateDubbedAudioSourceSizeBytes(),
                domain.getCandidateDubbedAudioSourceMtimeEpochMs(),
                domain.getCandidateDubbedAudioSourceMtimeSubmsNanos(),
                domain.getCandidateDubbedAudioSourceFileKey(),
                domain.getCandidateDubbedAudioSha256(),
                domain.getCandidateDubbedAudioLanguage(),
                domain.getCandidateDubbedAudioLabel(),
                domain.getOptionalDubStatus().name(),
                domain.getDubFailureReason(),
                domain.isArchiveSupersededOriginalAudio(),
                domain.isUpdateDurationOnCutover(),
                domain.getPackagingJobId().toString(),
                domain.getPackagingJobCreatedAt(),
                domain.getStatus().name(),
                domain.getFailureCode(),
                domain.getFailureReason(),
                domain.getInitiatedByPrincipalId(),
                domain.getConfirmedByPrincipalId(),
                domain.getCancelledByPrincipalId(),
                domain.getCreatedAt(),
                domain.getUpdatedAt(),
                domain.getReadyAt(),
                domain.getCutoverAt(),
                domain.getCancelledAt(),
                domain.getFailedAt(),
                domain.getSupersededAt()
        );
    }

    public static void updateEntity(ScreenEntryVideoReplacementJpaEntity entity, ScreenEntryVideoReplacement domain) {
        Objects.requireNonNull(entity, "ScreenEntryVideoReplacementJpaEntity cannot be null.");
        Objects.requireNonNull(domain, "replacement domain object cannot be null.");
        entity.setPreparationOwnerId(domain.getPreparationOwnerId());
        entity.setPreparationLeaseExpiresAt(domain.getPreparationLeaseExpiresAt());
        entity.setPreparationAttempt(domain.getPreparationAttempt());
        entity.setCandidateVideoVersionNumber(domain.getCandidateVideoVersionNumber());
        entity.setCandidateVideoSha256(domain.getCandidateVideoSha256());
        entity.setCandidateVideoDurationSeconds(domain.getCandidateVideoDurationSeconds());
        entity.setCandidateOriginalAudioVersionNumber(domain.getCandidateOriginalAudioVersionNumber());
        entity.setCandidateDubbedAudioVersionNumber(domain.getCandidateDubbedAudioVersionNumber());
        entity.setCandidateDubbedAudioSha256(domain.getCandidateDubbedAudioSha256());
        entity.setOptionalDubStatus(domain.getOptionalDubStatus().name());
        entity.setDubFailureReason(domain.getDubFailureReason());
        entity.setPackagingJobCreatedAt(domain.getPackagingJobCreatedAt());
        entity.setStatus(domain.getStatus().name());
        entity.setFailureCode(domain.getFailureCode());
        entity.setFailureReason(domain.getFailureReason());
        entity.setConfirmedByPrincipalId(domain.getConfirmedByPrincipalId());
        entity.setCancelledByPrincipalId(domain.getCancelledByPrincipalId());
        entity.setUpdatedAt(domain.getUpdatedAt());
        entity.setReadyAt(domain.getReadyAt());
        entity.setCutoverAt(domain.getCutoverAt());
        entity.setCancelledAt(domain.getCancelledAt());
        entity.setFailedAt(domain.getFailedAt());
        entity.setSupersededAt(domain.getSupersededAt());
    }

    public static ScreenEntryVideoReplacement toDomain(ScreenEntryVideoReplacementJpaEntity entity) {
        Objects.requireNonNull(entity, "ScreenEntryVideoReplacementJpaEntity cannot be null.");
        return ScreenEntryVideoReplacement.rehydrate(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.getScreenEntryId()),
                entity.getIdempotencyKey(),
                entity.getRequestSemanticFingerprintSha256(),
                parseUuid(entity.getSupersedesReplacementId()),
                entity.getCandidateGeneration(),
                entity.getPreparationOwnerId(),
                entity.getPreparationLeaseExpiresAt(),
                entity.getPreparationAttempt(),
                UUID.fromString(entity.getBaseLiveVideoMediaAssetId()),
                entity.getBaseLiveVideoVersionNumber(),
                UUID.fromString(entity.getCandidateVideoMediaAssetId()),
                entity.getCandidateVideoVersionNumber(),
                entity.getCandidateVideoRelativePath(),
                entity.getCandidateVideoSourceSizeBytes(),
                entity.getCandidateVideoSourceMtimeEpochMs(),
                entity.getCandidateVideoSourceMtimeSubmsNanos(),
                entity.getCandidateVideoSourceFileKey(),
                entity.getCandidateVideoSha256(),
                entity.getCandidateVideoDurationSeconds(),
                entity.getRequestedRenditions(),
                UUID.fromString(entity.getCandidateOriginalAudioMediaAssetId()),
                entity.getCandidateOriginalAudioVersionNumber(),
                entity.getCandidateOriginalAudioLanguage(),
                entity.getCandidateOriginalAudioLabel(),
                parseUuid(entity.getCandidateDubbedAudioMediaAssetId()),
                entity.getCandidateDubbedAudioVersionNumber(),
                entity.getCandidateDubbedAudioRelativePath(),
                entity.getCandidateDubbedAudioSourceSizeBytes(),
                entity.getCandidateDubbedAudioSourceMtimeEpochMs(),
                entity.getCandidateDubbedAudioSourceMtimeSubmsNanos(),
                entity.getCandidateDubbedAudioSourceFileKey(),
                entity.getCandidateDubbedAudioSha256(),
                entity.getCandidateDubbedAudioLanguage(),
                entity.getCandidateDubbedAudioLabel(),
                ScreenVideoReplacementOptionalDubStatus.valueOf(entity.getOptionalDubStatus()),
                entity.getDubFailureReason(),
                entity.isArchiveSupersededOriginalAudio(),
                entity.isUpdateDurationOnCutover(),
                UUID.fromString(entity.getPackagingJobId()),
                entity.getPackagingJobCreatedAt(),
                ScreenVideoReplacementStatus.valueOf(entity.getStatus()),
                entity.getFailureCode(),
                entity.getFailureReason(),
                entity.getInitiatedByPrincipalId(),
                entity.getConfirmedByPrincipalId(),
                entity.getCancelledByPrincipalId(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getReadyAt(),
                entity.getCutoverAt(),
                entity.getCancelledAt(),
                entity.getFailedAt(),
                entity.getSupersededAt(),
                entity.getPersistenceVersion()
        );
    }

    private static String uuidToString(UUID id) {
        return id != null ? id.toString() : null;
    }

    private static UUID parseUuid(String raw) {
        return raw != null && !raw.isBlank() ? UUID.fromString(raw) : null;
    }
}
