package com.universe.screen.application.ports;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Screen outbound port for durable background source intake and direct resumable uploads.
 */
public interface ScreenSourceIntakePort {

    record UploadClientConfigView(
            boolean remoteUploadConfigured,
            String uploadPublicBaseUrl,
            long defaultChunkSizeBytes,
            long maxFileSizeBytes,
            String activeStorageRootId,
            String runtimeRole
    ) {
    }

    record SourceIntakeItemView(
            UUID intakeId,
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID titleId,
            UUID entryId,
            String targetLabel,
            Integer episodeNumber,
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
        public SourceIntakeItemView(
                UUID intakeId,
                UUID batchId,
                String idempotencyKey,
                String actorPrincipal,
                UUID titleId,
                UUID entryId,
                String targetLabel,
                Integer episodeNumber,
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
                    titleId, entryId, targetLabel, episodeNumber,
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

    record RemoteUploadCapabilityView(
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

    record WorkerLibraryIntakeAcceptedView(
            SourceIntakeItemView intake,
            boolean alreadyExisted
    ) {
    }

    record RemoteUploadSessionCreatedView(
            SourceIntakeItemView intake,
            boolean alreadyExisted,
            RemoteUploadCapabilityView capability
    ) {
    }

    UploadClientConfigView getUploadClientConfig();

    WorkerLibraryIntakeAcceptedView acceptWorkerLibraryIntake(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID titleId,
            UUID entryId,
            String targetLabel,
            Integer episodeNumber,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement
    );

    default WorkerLibraryIntakeAcceptedView acceptWorkerLibraryIntake(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID titleId,
            UUID entryId,
            String targetLabel,
            Integer episodeNumber,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            String sourceAction
    ) {
        return acceptWorkerLibraryIntake(
                batchId, idempotencyKey, actorPrincipal, titleId, entryId, targetLabel, episodeNumber,
                targetStorageRootId, sourceRelativePath, originalFilename, declaredSizeBytes,
                requestedRenditions, encodingProfile, confirmStagedReplacement
        );
    }

    RemoteUploadSessionCreatedView createRemoteUploadSession(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID titleId,
            UUID entryId,
            String targetLabel,
            Integer episodeNumber,
            String targetWorkerId,
            String targetStorageRootId,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement
    );

    default RemoteUploadSessionCreatedView createRemoteUploadSession(
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            UUID titleId,
            UUID entryId,
            String targetLabel,
            Integer episodeNumber,
            String targetWorkerId,
            String targetStorageRootId,
            String originalFilename,
            long declaredSizeBytes,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            String sourceAction
    ) {
        return createRemoteUploadSession(
                batchId, idempotencyKey, actorPrincipal, titleId, entryId, targetLabel, episodeNumber,
                targetWorkerId, targetStorageRootId, originalFilename, declaredSizeBytes,
                requestedRenditions, encodingProfile, confirmStagedReplacement
        );
    }

    RemoteUploadCapabilityView refreshUploadCapability(UUID intakeId, String actorPrincipal);

    Optional<SourceIntakeItemView> getIntake(UUID intakeId);

    List<SourceIntakeItemView> listByBatch(UUID batchId);

    List<SourceIntakeItemView> listRecentByTitle(UUID titleId, int limit);

    record IntakeWorkspaceCountsView(
            long activeValidatingCount,
            long waitingTransferOrClaimCount,
            long unresolvedFailedCount,
            long recentRelocationWithoutJobCount,
            long historyCount
    ) {
        public static IntakeWorkspaceCountsView empty() {
            return new IntakeWorkspaceCountsView(0L, 0L, 0L, 0L, 0L);
        }
    }

    List<SourceIntakeItemView> listActiveAndRecent(int limit);

    default IntakeWorkspaceCountsView summarizeWorkspaceIntakeCounts(Instant recentCompletedSince) {
        return IntakeWorkspaceCountsView.empty();
    }

    default List<SourceIntakeItemView> listOperationalAndUnresolvedIntakes(int limit) {
        return List.of();
    }

    default List<SourceIntakeItemView> listOperationalAndUnresolvedIntakesMatchingSearch(
            java.util.Collection<UUID> targetEntryIds,
            String searchQuery,
            int limit
    ) {
        return listOperationalAndUnresolvedIntakes(limit);
    }

    default List<SourceIntakeItemView> listRecentRelocationsWithoutJob(Instant since, int limit) {
        return List.of();
    }

    default List<SourceIntakeItemView> listRecentRelocationsWithoutJobMatchingSearch(
            Instant since,
            java.util.Collection<UUID> targetEntryIds,
            String searchQuery,
            int limit
    ) {
        return listRecentRelocationsWithoutJob(since, limit);
    }

    default List<SourceIntakeItemView> listRecentHistoryIntakes(int limit) {
        return List.of();
    }

    default List<SourceIntakeItemView> findByPackagingJobIdIn(java.util.Collection<UUID> packagingJobIds) {
        return List.of();
    }

    SourceIntakeItemView cancelIntake(UUID intakeId, String actorPrincipal, String reason);

    default SourceIntakeItemView cancelIntake(UUID intakeId, String actorPrincipal, String reason, boolean adminOverride) {
        return cancelIntake(intakeId, actorPrincipal, reason);
    }

    SourceIntakeItemView retryIntake(UUID intakeId, String actorPrincipal);

    default SourceIntakeItemView retryIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        return retryIntake(intakeId, actorPrincipal);
    }

    default SourceIntakeItemView recoverFailedIntakeAsRelocation(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        throw new UnsupportedOperationException("Relocation recovery is not supported.");
    }

    default SourceIntakeItemView archiveFailedIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        throw new UnsupportedOperationException("Archive failed intake is not supported.");
    }

    default java.util.Set<UUID> findActiveTargetEntryIdsByTitleId(UUID titleId) {
        return java.util.Set.of();
    }
}
