package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Consumer-neutral public contract for durable asynchronous source intake and
 * scoped resumable remote upload sessions (MS08-NEXT05-06 Stages A &amp; E).
 */
public interface MediaSourceIntakeContract {

    record CreateWorkerLibraryIntakeRequest(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            String sourceAction
    ) {
        public CreateWorkerLibraryIntakeRequest(
                UUID batchId,
                String idempotencyKey,
                String actorPrincipal,
                String consumerModule,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String consumerTargetLabel,
                Integer consumerEpisodeNumber,
                String targetStorageRootId,
                String sourceRelativePath,
                String originalFilename,
                long declaredSizeBytes,
                List<String> requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement
        ) {
            this(batchId, idempotencyKey, actorPrincipal, consumerModule, consumerTitleId, consumerTargetId,
                    consumerTargetLabel, consumerEpisodeNumber, targetStorageRootId, sourceRelativePath,
                    originalFilename, declaredSizeBytes, requestedRenditions, encodingProfile,
                    confirmStagedReplacement, null);
        }
    }

    record CreateRemoteUploadIntakeRequest(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            String targetWorkerId,
            String targetStorageRootId,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            String sourceAction
    ) {
        public CreateRemoteUploadIntakeRequest(
                UUID batchId,
                String idempotencyKey,
                String actorPrincipal,
                String consumerModule,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String consumerTargetLabel,
                Integer consumerEpisodeNumber,
                String targetWorkerId,
                String targetStorageRootId,
                String originalFilename,
                long declaredSizeBytes,
                List<String> requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement
        ) {
            this(batchId, idempotencyKey, actorPrincipal, consumerModule, consumerTitleId, consumerTargetId,
                    consumerTargetLabel, consumerEpisodeNumber, targetWorkerId, targetStorageRootId,
                    originalFilename, declaredSizeBytes, requestedRenditions, encodingProfile,
                    confirmStagedReplacement, null);
        }
    }

    record SourceIntakeItemDTO(
            UUID intakeId,
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            String sourceMode,
            String targetWorkerId,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            long uploadedOffsetBytes,
            int transferPercent,
            String requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            String sourceAction,
            String status,
            String verifiedSha256,
            Double probedDurationSeconds,
            Integer probedWidth,
            Integer probedHeight,
            String probedVideoCodec,
            UUID mediaAssetId,
            UUID packagingJobId,
            String failureCode,
            String failureReason,
            boolean retryEligible,
            int attemptCount,
            Instant uploadExpiresAt,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            boolean resolved,
            UUID resolvedByIntakeId
    ) {
        public SourceIntakeItemDTO(
                UUID intakeId,
                UUID batchId,
                String idempotencyKey,
                String actorPrincipal,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String consumerTargetLabel,
                Integer consumerEpisodeNumber,
                String sourceMode,
                String targetWorkerId,
                String targetStorageRootId,
                String sourceRelativePath,
                String originalFilename,
                long declaredSizeBytes,
                long uploadedOffsetBytes,
                int transferPercent,
                String requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement,
                String sourceAction,
                String status,
                String verifiedSha256,
                Double probedDurationSeconds,
                Integer probedWidth,
                Integer probedHeight,
                String probedVideoCodec,
                UUID mediaAssetId,
                UUID packagingJobId,
                String failureCode,
                String failureReason,
                boolean retryEligible,
                int attemptCount,
                Instant uploadExpiresAt,
                Instant createdAt,
                Instant updatedAt,
                Instant completedAt
        ) {
            this(
                    intakeId, batchId, idempotencyKey, actorPrincipal,
                    consumerTitleId, consumerTargetId, consumerTargetLabel, consumerEpisodeNumber,
                    sourceMode, targetWorkerId, targetStorageRootId, sourceRelativePath,
                    originalFilename, declaredSizeBytes, uploadedOffsetBytes, transferPercent,
                    requestedRenditions, encodingProfile, confirmStagedReplacement, sourceAction,
                    status, verifiedSha256, probedDurationSeconds, probedWidth, probedHeight,
                    probedVideoCodec, mediaAssetId, packagingJobId, failureCode, failureReason,
                    retryEligible, attemptCount, uploadExpiresAt, createdAt, updatedAt, completedAt,
                    "PACKAGING_JOB_CREATED".equals(status) || "CANCELLED".equals(status),
                    null
            );
        }
    }

    record RemoteUploadCapabilityDTO(
            UUID intakeId,
            String uploadEndpointUrl,
            String bearerToken,
            Instant tokenExpiresAt,
            long chunkSizeBytes,
            long maxFileSizeBytes,
            long currentOffsetBytes,
            long declaredSizeBytes,
            String tusVersion
    ) {
    }

    record CreateRemoteUploadSessionResultDTO(
            SourceIntakeItemDTO intake,
            boolean alreadyExisted,
            RemoteUploadCapabilityDTO capability
    ) {
    }

    record CreateWorkerLibraryIntakeResultDTO(
            SourceIntakeItemDTO intake,
            boolean alreadyExisted
    ) {
    }

    record UploadClientConfigDTO(
            boolean remoteUploadConfigured,
            String uploadPublicBaseUrl,
            long defaultChunkSizeBytes,
            long maxFileSizeBytes,
            String activeStorageRootId,
            String runtimeRole
    ) {
    }

    UploadClientConfigDTO getUploadClientConfig();

    CreateWorkerLibraryIntakeResultDTO acceptWorkerLibraryIntake(CreateWorkerLibraryIntakeRequest request);

    CreateRemoteUploadSessionResultDTO createRemoteUploadSession(CreateRemoteUploadIntakeRequest request);

    RemoteUploadCapabilityDTO refreshUploadCapability(UUID intakeId, String actorPrincipal);

    Optional<SourceIntakeItemDTO> getIntake(UUID intakeId);

    List<SourceIntakeItemDTO> listByBatch(UUID batchId);

    List<SourceIntakeItemDTO> listRecentByTitle(UUID titleId, int limit);

    record IntakeWorkspaceCountsDTO(
            long activeValidatingCount,
            long waitingTransferOrClaimCount,
            long unresolvedFailedCount,
            long recentRelocationWithoutJobCount,
            long historyCount
    ) {
        public static IntakeWorkspaceCountsDTO empty() {
            return new IntakeWorkspaceCountsDTO(0L, 0L, 0L, 0L, 0L);
        }
    }

    List<SourceIntakeItemDTO> listActiveAndRecent(int limit);

    default IntakeWorkspaceCountsDTO summarizeWorkspaceIntakeCounts(Instant recentCompletedSince) {
        return IntakeWorkspaceCountsDTO.empty();
    }

    default List<SourceIntakeItemDTO> listOperationalAndUnresolvedIntakes(int limit) {
        return List.of();
    }

    default List<SourceIntakeItemDTO> listOperationalAndUnresolvedIntakesMatchingSearch(
            java.util.Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return listOperationalAndUnresolvedIntakes(limit);
    }

    default List<SourceIntakeItemDTO> listRecentRelocationsWithoutJob(Instant since, int limit) {
        return List.of();
    }

    default List<SourceIntakeItemDTO> listRecentRelocationsWithoutJobMatchingSearch(
            Instant since,
            java.util.Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return listRecentRelocationsWithoutJob(since, limit);
    }

    default List<SourceIntakeItemDTO> listRecentHistoryIntakes(int limit) {
        return List.of();
    }

    default List<SourceIntakeItemDTO> findByPackagingJobIdIn(java.util.Collection<UUID> packagingJobIds) {
        return List.of();
    }

    SourceIntakeItemDTO cancelIntake(UUID intakeId, String actorPrincipal, String reason);

    default SourceIntakeItemDTO cancelIntake(UUID intakeId, String actorPrincipal, String reason, boolean adminOverride) {
        return cancelIntake(intakeId, actorPrincipal, reason);
    }

    SourceIntakeItemDTO retryIntake(UUID intakeId, String actorPrincipal);

    default SourceIntakeItemDTO retryIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        return retryIntake(intakeId, actorPrincipal);
    }

    default SourceIntakeItemDTO recoverFailedIntakeAsRelocation(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        throw new UnsupportedOperationException("Relocation recovery is not supported.");
    }

    default SourceIntakeItemDTO archiveFailedIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        throw new UnsupportedOperationException("Archive failed intake is not supported.");
    }

    default java.util.Set<UUID> findActiveConsumerTargetIdsByTitleId(UUID titleId) {
        return java.util.Set.of();
    }
}
