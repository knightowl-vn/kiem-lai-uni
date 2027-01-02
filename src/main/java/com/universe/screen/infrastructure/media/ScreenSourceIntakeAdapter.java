package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateRemoteUploadSessionResultDTO;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateWorkerLibraryIntakeRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateWorkerLibraryIntakeResultDTO;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.RemoteUploadCapabilityDTO;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.SourceIntakeItemDTO;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.UploadClientConfigDTO;
import com.universe.screen.application.ports.ScreenSourceIntakePort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class ScreenSourceIntakeAdapter implements ScreenSourceIntakePort {

    private final MediaSourceIntakeContract intakeContract;

    public ScreenSourceIntakeAdapter(MediaSourceIntakeContract intakeContract) {
        this.intakeContract = Objects.requireNonNull(intakeContract, "intakeContract cannot be null.");
    }

    @Override
    public UploadClientConfigView getUploadClientConfig() {
        UploadClientConfigDTO c = intakeContract.getUploadClientConfig();
        return new UploadClientConfigView(
                c.remoteUploadConfigured(),
                c.uploadPublicBaseUrl(),
                c.defaultChunkSizeBytes(),
                c.maxFileSizeBytes(),
                c.activeStorageRootId(),
                c.runtimeRole()
        );
    }

    @Override
    public WorkerLibraryIntakeAcceptedView acceptWorkerLibraryIntake(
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
    ) {
        return acceptWorkerLibraryIntake(
                batchId, idempotencyKey, actorPrincipal, titleId, entryId, targetLabel, episodeNumber,
                targetStorageRootId, sourceRelativePath, originalFilename, declaredSizeBytes,
                requestedRenditions, encodingProfile, confirmStagedReplacement, null
        );
    }

    @Override
    public WorkerLibraryIntakeAcceptedView acceptWorkerLibraryIntake(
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
        CreateWorkerLibraryIntakeResultDTO res = intakeContract.acceptWorkerLibraryIntake(
                new CreateWorkerLibraryIntakeRequest(
                        batchId, idempotencyKey, actorPrincipal, "SCREEN",
                        titleId, entryId, targetLabel, episodeNumber,
                        targetStorageRootId, sourceRelativePath, originalFilename,
                        declaredSizeBytes, requestedRenditions, encodingProfile, confirmStagedReplacement, sourceAction
                )
        );
        return new WorkerLibraryIntakeAcceptedView(mapItem(res.intake()), res.alreadyExisted());
    }

    @Override
    public RemoteUploadSessionCreatedView createRemoteUploadSession(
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
    ) {
        return createRemoteUploadSession(
                batchId, idempotencyKey, actorPrincipal, titleId, entryId, targetLabel, episodeNumber,
                targetWorkerId, targetStorageRootId, originalFilename, declaredSizeBytes,
                requestedRenditions, encodingProfile, confirmStagedReplacement, null
        );
    }

    @Override
    public RemoteUploadSessionCreatedView createRemoteUploadSession(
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
        CreateRemoteUploadSessionResultDTO res = intakeContract.createRemoteUploadSession(
                new CreateRemoteUploadIntakeRequest(
                        batchId, idempotencyKey, actorPrincipal, "SCREEN",
                        titleId, entryId, targetLabel, episodeNumber,
                        targetWorkerId, targetStorageRootId, originalFilename,
                        declaredSizeBytes, requestedRenditions, encodingProfile, confirmStagedReplacement, sourceAction
                )
        );
        return new RemoteUploadSessionCreatedView(
                mapItem(res.intake()),
                res.alreadyExisted(),
                mapCapability(res.capability())
        );
    }

    @Override
    public RemoteUploadCapabilityView refreshUploadCapability(UUID intakeId, String actorPrincipal) {
        return mapCapability(intakeContract.refreshUploadCapability(intakeId, actorPrincipal));
    }

    @Override
    public Optional<SourceIntakeItemView> getIntake(UUID intakeId) {
        return intakeContract.getIntake(intakeId).map(ScreenSourceIntakeAdapter::mapItem);
    }

    @Override
    public List<SourceIntakeItemView> listByBatch(UUID batchId) {
        return intakeContract.listByBatch(batchId).stream().map(ScreenSourceIntakeAdapter::mapItem).toList();
    }

    @Override
    public List<SourceIntakeItemView> listRecentByTitle(UUID titleId, int limit) {
        return intakeContract.listRecentByTitle(titleId, limit).stream().map(ScreenSourceIntakeAdapter::mapItem).toList();
    }

    @Override
    public List<SourceIntakeItemView> listActiveAndRecent(int limit) {
        return intakeContract.listActiveAndRecent(limit).stream().map(ScreenSourceIntakeAdapter::mapItem).toList();
    }

    @Override
    public IntakeWorkspaceCountsView summarizeWorkspaceIntakeCounts(java.time.Instant recentCompletedSince) {
        MediaSourceIntakeContract.IntakeWorkspaceCountsDTO c = intakeContract.summarizeWorkspaceIntakeCounts(recentCompletedSince);
        return new IntakeWorkspaceCountsView(
                c.activeValidatingCount(),
                c.waitingTransferOrClaimCount(),
                c.unresolvedFailedCount(),
                c.recentRelocationWithoutJobCount(),
                c.historyCount()
        );
    }

    @Override
    public List<SourceIntakeItemView> listOperationalAndUnresolvedIntakes(int limit) {
        return intakeContract.listOperationalAndUnresolvedIntakes(limit).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public List<SourceIntakeItemView> listOperationalAndUnresolvedIntakesMatchingSearch(
            java.util.Collection<UUID> targetEntryIds,
            String searchQuery,
            int limit
    ) {
        return intakeContract.listOperationalAndUnresolvedIntakesMatchingSearch(targetEntryIds, searchQuery, limit).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public List<SourceIntakeItemView> listRecentRelocationsWithoutJob(java.time.Instant since, int limit) {
        return intakeContract.listRecentRelocationsWithoutJob(since, limit).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public List<SourceIntakeItemView> listRecentRelocationsWithoutJobMatchingSearch(
            java.time.Instant since,
            java.util.Collection<UUID> targetEntryIds,
            String searchQuery,
            int limit
    ) {
        return intakeContract.listRecentRelocationsWithoutJobMatchingSearch(since, targetEntryIds, searchQuery, limit).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public List<SourceIntakeItemView> listRecentHistoryIntakes(int limit) {
        return intakeContract.listRecentHistoryIntakes(limit).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public List<SourceIntakeItemView> findByPackagingJobIdIn(java.util.Collection<UUID> packagingJobIds) {
        return intakeContract.findByPackagingJobIdIn(packagingJobIds).stream()
                .map(ScreenSourceIntakeAdapter::mapItem)
                .toList();
    }

    @Override
    public SourceIntakeItemView cancelIntake(UUID intakeId, String actorPrincipal, String reason) {
        return mapItem(intakeContract.cancelIntake(intakeId, actorPrincipal, reason, false));
    }

    @Override
    public SourceIntakeItemView cancelIntake(UUID intakeId, String actorPrincipal, String reason, boolean adminOverride) {
        return mapItem(intakeContract.cancelIntake(intakeId, actorPrincipal, reason, adminOverride));
    }

    @Override
    public SourceIntakeItemView retryIntake(UUID intakeId, String actorPrincipal) {
        return mapItem(intakeContract.retryIntake(intakeId, actorPrincipal, false));
    }

    @Override
    public SourceIntakeItemView retryIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        return mapItem(intakeContract.retryIntake(intakeId, actorPrincipal, adminOverride));
    }

    @Override
    public SourceIntakeItemView recoverFailedIntakeAsRelocation(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        return mapItem(intakeContract.recoverFailedIntakeAsRelocation(intakeId, actorPrincipal, adminOverride));
    }

    @Override
    public SourceIntakeItemView archiveFailedIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        return mapItem(intakeContract.archiveFailedIntake(intakeId, actorPrincipal, adminOverride));
    }

    @Override
    public java.util.Set<UUID> findActiveTargetEntryIdsByTitleId(UUID titleId) {
        return intakeContract.findActiveConsumerTargetIdsByTitleId(titleId);
    }

    private static SourceIntakeItemView mapItem(SourceIntakeItemDTO d) {
        return new SourceIntakeItemView(
                d.intakeId(), d.batchId(), d.idempotencyKey(), d.actorPrincipal(),
                d.consumerTitleId(), d.consumerTargetId(), d.consumerTargetLabel(), d.consumerEpisodeNumber(),
                d.sourceMode(), d.targetWorkerId(), d.targetStorageRootId(), d.sourceRelativePath(),
                d.originalFilename(), d.declaredSizeBytes(), d.uploadedOffsetBytes(), d.transferPercent(),
                d.requestedRenditions(), d.encodingProfile(), d.confirmStagedReplacement(), d.sourceAction(),
                d.status(), d.verifiedSha256(), d.probedDurationSeconds(), d.probedWidth(), d.probedHeight(),
                d.probedVideoCodec(), d.mediaAssetId(), d.packagingJobId(),
                d.failureCode(), d.failureReason(), d.retryEligible(), d.attemptCount(),
                d.uploadExpiresAt(), d.createdAt(), d.updatedAt(), d.completedAt(),
                d.resolved(), d.resolvedByIntakeId()
        );
    }

    private static RemoteUploadCapabilityView mapCapability(RemoteUploadCapabilityDTO c) {
        return new RemoteUploadCapabilityView(
                c.intakeId(), c.uploadEndpointUrl(), c.bearerToken(), c.tokenExpiresAt(),
                c.chunkSizeBytes(), c.maxFileSizeBytes(), c.currentOffsetBytes(),
                c.declaredSizeBytes(), c.tusVersion()
        );
    }
}
