package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaSourceIntakeActiveTargetConflictException;
import com.universe.media.application.exceptions.MediaSourceIntakeActorAccessDeniedException;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.domain.MediaSourceAction;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.infrastructure.hls.MediaWorkerNodeProperties;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Durable source-intake coordination service handling fast, idempotent intake acceptance,
 * upload capability minting/refresh, status querying, cancellation, and safe retry.
 *
 * <p>Executes ZERO {@code ffprobe} subprocesses and ZERO full-file SHA-256 hashing on HTTP
 * request threads; expensive verification runs exclusively in background worker threads.
 */
@Service
public class MediaSourceIntakeContractService implements MediaSourceIntakeContract {

    private static final Set<MediaSourceIntakeStatus> ACTIVE_AND_RECENT_STATUSES = Set.of(
            MediaSourceIntakeStatus.REQUEST_ACCEPTED,
            MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
            MediaSourceIntakeStatus.RECEIVING_SOURCE,
            MediaSourceIntakeStatus.SOURCE_RECEIVED,
            MediaSourceIntakeStatus.VALIDATING_SOURCE,
            MediaSourceIntakeStatus.SOURCE_VERIFIED,
            MediaSourceIntakeStatus.READY_FOR_PACKAGING,
            MediaSourceIntakeStatus.INTAKE_FAILED,
            MediaSourceIntakeStatus.PACKAGING_JOB_CREATED,
            MediaSourceIntakeStatus.CANCELLED
    );

    private static final Logger log = LoggerFactory.getLogger(MediaSourceIntakeContractService.class);

    private final MediaSourceIntakeRepositoryPort intakeRepository;
    private final MediaUploadTokenService tokenService;
    private final MediaWorkerNodeProperties workerProperties;
    private final ClockPort clockPort;
    private final MediaHlsHybridPackagingContract hybridPackagingContractOrNull;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    public MediaSourceIntakeContractService(
            MediaSourceIntakeRepositoryPort intakeRepository,
            MediaUploadTokenService tokenService,
            MediaWorkerNodeProperties workerProperties,
            ClockPort clockPort,
            PlatformTransactionManager txManager
    ) {
        this(intakeRepository, tokenService, workerProperties, clockPort, txManager, (MediaHlsHybridPackagingContract) null);
    }

    @Autowired
    public MediaSourceIntakeContractService(
            MediaSourceIntakeRepositoryPort intakeRepository,
            MediaUploadTokenService tokenService,
            MediaWorkerNodeProperties workerProperties,
            ClockPort clockPort,
            PlatformTransactionManager txManager,
            ObjectProvider<MediaHlsHybridPackagingContract> hybridPackagingContractProvider
    ) {
        this(
                intakeRepository,
                tokenService,
                workerProperties,
                clockPort,
                txManager,
                hybridPackagingContractProvider != null ? hybridPackagingContractProvider.getIfAvailable() : null
        );
    }

    public MediaSourceIntakeContractService(
            MediaSourceIntakeRepositoryPort intakeRepository,
            MediaUploadTokenService tokenService,
            MediaWorkerNodeProperties workerProperties,
            ClockPort clockPort,
            PlatformTransactionManager txManager,
            MediaHlsHybridPackagingContract hybridPackagingContractOrNull
    ) {
        this.intakeRepository = Objects.requireNonNull(intakeRepository, "intakeRepository cannot be null.");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService cannot be null.");
        this.workerProperties = Objects.requireNonNull(workerProperties, "workerProperties cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.hybridPackagingContractOrNull = hybridPackagingContractOrNull;
        TransactionTemplate wt = new TransactionTemplate(txManager);
        wt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.writeTx = wt;
        TransactionTemplate rt = new TransactionTemplate(txManager);
        rt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rt.setReadOnly(true);
        this.readTx = rt;
    }

    @Override
    public UploadClientConfigDTO getUploadClientConfig() {
        boolean configured = tokenService.isSigningConfigured()
                && ((workerProperties.uploadPublicBaseUrl() != null && !workerProperties.uploadPublicBaseUrl().isBlank())
                    || workerProperties.uploadEnabled());
        String baseUrl = (workerProperties.uploadPublicBaseUrl() != null && !workerProperties.uploadPublicBaseUrl().isBlank())
                ? workerProperties.uploadPublicBaseUrl()
                : "";
        return new UploadClientConfigDTO(
                configured,
                baseUrl,
                workerProperties.defaultChunkSizeBytes(),
                workerProperties.maxUploadFileBytes(),
                workerProperties.storageRootId(),
                workerProperties.runtimeRole()
        );
    }

    @Override
    public CreateWorkerLibraryIntakeResultDTO acceptWorkerLibraryIntake(CreateWorkerLibraryIntakeRequest request) {
        Objects.requireNonNull(request, "request cannot be null.");
        String key = requireIdempotencyKey(request.idempotencyKey());
        Optional<MediaSourceIntake> existing = readTx.execute(s -> intakeRepository.findByIdempotencyKey(key));
        if (existing != null && existing.isPresent()) {
            return new CreateWorkerLibraryIntakeResultDTO(toDto(existing.get()), true);
        }

        Instant now = clockPort.now();
        String storageRoot = (request.targetStorageRootId() != null && !request.targetStorageRootId().isBlank())
                ? request.targetStorageRootId().trim().toLowerCase(java.util.Locale.ROOT)
                : workerProperties.storageRootId();
        String renditionsCsv = normalizeRenditionsCsv(request.requestedRenditions());
        MediaSourceAction action = MediaSourceAction.parseOrDefault(request.sourceAction(), request.confirmStagedReplacement());
        if (request.consumerTargetId() != null) {
            Optional<MediaSourceIntake> activeOther = readTx.execute(s -> intakeRepository.findActiveByConsumerTargetId(request.consumerTargetId()));
            if (activeOther != null && activeOther.isPresent() && !key.equals(activeOther.get().getIdempotencyKey())) {
                MediaSourceIntake active = activeOther.get();
                throw new MediaSourceIntakeActiveTargetConflictException(
                        request.consumerTargetId(), active.getId(), active.getActorPrincipal()
                );
            }
        }
        MediaSourceIntake intake = MediaSourceIntake.createWorkerLibraryIntake(
                UUID.randomUUID(),
                request.batchId() != null ? request.batchId() : UUID.randomUUID(),
                key,
                request.actorPrincipal(),
                request.consumerModule(),
                request.consumerTitleId(),
                request.consumerTargetId(),
                request.consumerTargetLabel(),
                request.consumerEpisodeNumber(),
                null,
                storageRoot,
                request.sourceRelativePath(),
                request.originalFilename(),
                request.declaredSizeBytes(),
                renditionsCsv,
                request.encodingProfile(),
                request.confirmStagedReplacement(),
                now
        ).withSourceAction(action);
        try {
            MediaSourceIntake saved = writeTx.execute(s -> intakeRepository.save(intake));
            return new CreateWorkerLibraryIntakeResultDTO(toDto(saved), false);
        } catch (DataIntegrityViolationException race) {
            Optional<MediaSourceIntake> idemWinner = readTx.execute(s -> intakeRepository.findByIdempotencyKey(key));
            if (idemWinner != null && idemWinner.isPresent()) {
                return new CreateWorkerLibraryIntakeResultDTO(toDto(idemWinner.get()), true);
            }
            if (request.consumerTargetId() != null) {
                Optional<MediaSourceIntake> targetWinner = readTx.execute(
                        s -> intakeRepository.findActiveByConsumerTargetId(request.consumerTargetId())
                );
                if (targetWinner != null && targetWinner.isPresent()) {
                    MediaSourceIntake active = targetWinner.get();
                    throw new MediaSourceIntakeActiveTargetConflictException(
                            request.consumerTargetId(), active.getId(), active.getActorPrincipal()
                    );
                }
            }
            throw race;
        }
    }

    @Override
    public CreateRemoteUploadSessionResultDTO createRemoteUploadSession(CreateRemoteUploadIntakeRequest request) {
        Objects.requireNonNull(request, "request cannot be null.");
        if (!tokenService.isSigningConfigured()) {
            throw new IllegalStateException("Chưa cấu hình khóa ký phiên tải lên từ xa (media.worker.upload.signing-secret).");
        }
        if (request.declaredSizeBytes() <= 0L || request.declaredSizeBytes() > workerProperties.maxUploadFileBytes()) {
            throw new IllegalArgumentException(
                    "Kích thước tệp vượt quá giới hạn cho phép (" + workerProperties.maxUploadFileBytes() + " bytes)."
            );
        }
        String key = requireIdempotencyKey(request.idempotencyKey());
        Optional<MediaSourceIntake> existing = readTx.execute(s -> intakeRepository.findByIdempotencyKey(key));
        if (existing != null && existing.isPresent()) {
            MediaSourceIntake e = existing.get();
            enforceActorOwnership(e, request.actorPrincipal(), false, "làm mới phiên tải lên");
            return new CreateRemoteUploadSessionResultDTO(toDto(e), true, buildCapability(e, request.actorPrincipal()));
        }

        Instant now = clockPort.now();
        String storageRoot = (request.targetStorageRootId() != null && !request.targetStorageRootId().isBlank())
                ? request.targetStorageRootId().trim().toLowerCase(java.util.Locale.ROOT)
                : workerProperties.storageRootId();
        String renditionsCsv = normalizeRenditionsCsv(request.requestedRenditions());
        MediaSourceAction action = MediaSourceAction.parseOrDefault(request.sourceAction(), request.confirmStagedReplacement());
        if (request.consumerTargetId() != null) {
            Optional<MediaSourceIntake> activeOther = readTx.execute(s -> intakeRepository.findActiveByConsumerTargetId(request.consumerTargetId()));
            if (activeOther != null && activeOther.isPresent() && !key.equals(activeOther.get().getIdempotencyKey())) {
                MediaSourceIntake active = activeOther.get();
                throw new MediaSourceIntakeActiveTargetConflictException(
                        request.consumerTargetId(), active.getId(), active.getActorPrincipal()
                );
            }
        }
        Instant uploadExpiresAt = now.plus(workerProperties.partialRetentionDuration());
        MediaSourceIntake intake = MediaSourceIntake.createRemoteUploadIntake(
                UUID.randomUUID(),
                request.batchId() != null ? request.batchId() : UUID.randomUUID(),
                key,
                request.actorPrincipal(),
                request.consumerModule(),
                request.consumerTitleId(),
                request.consumerTargetId(),
                request.consumerTargetLabel(),
                request.consumerEpisodeNumber(),
                request.targetWorkerId(),
                storageRoot,
                request.originalFilename(),
                request.declaredSizeBytes(),
                renditionsCsv,
                request.encodingProfile(),
                request.confirmStagedReplacement(),
                uploadExpiresAt,
                now
        ).withSourceAction(action);
        MediaSourceIntake persisted;
        boolean alreadyExisted = false;
        try {
            persisted = writeTx.execute(s -> intakeRepository.save(intake));
        } catch (DataIntegrityViolationException race) {
            Optional<MediaSourceIntake> idemWinner = readTx.execute(s -> intakeRepository.findByIdempotencyKey(key));
            if (idemWinner != null && idemWinner.isPresent()) {
                persisted = idemWinner.get();
                enforceActorOwnership(persisted, request.actorPrincipal(), false, "làm mới phiên tải lên");
                alreadyExisted = true;
            } else {
                if (request.consumerTargetId() != null) {
                    Optional<MediaSourceIntake> targetWinner = readTx.execute(
                            s -> intakeRepository.findActiveByConsumerTargetId(request.consumerTargetId())
                    );
                    if (targetWinner != null && targetWinner.isPresent()) {
                        MediaSourceIntake active = targetWinner.get();
                        throw new MediaSourceIntakeActiveTargetConflictException(
                                request.consumerTargetId(), active.getId(), active.getActorPrincipal()
                        );
                    }
                }
                throw race;
            }
        }
        return new CreateRemoteUploadSessionResultDTO(
                toDto(persisted),
                alreadyExisted,
                buildCapability(persisted, request.actorPrincipal())
        );
    }

    @Override
    public RemoteUploadCapabilityDTO refreshUploadCapability(UUID intakeId, String actorPrincipal) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        MediaSourceIntake intake = readTx.execute(s -> intakeRepository.findById(intakeId))
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên tiếp nhận nguồn: " + intakeId));
        enforceActorOwnership(intake, actorPrincipal, false, "làm mới mã xác thực tải lên");
        if (intake.getSourceMode() != MediaSourceIntakeMode.REMOTE_UPLOAD) {
            throw new IllegalStateException("Phiên tiếp nhận này không sử dụng chế độ tải tệp từ xa.");
        }
        if (intake.getStatus() == MediaSourceIntakeStatus.CANCELLED
                || intake.getStatus() == MediaSourceIntakeStatus.INTAKE_FAILED
                || intake.getStatus().isTransferComplete()) {
            throw new IllegalStateException("Phiên tải lên đã kết thúc hoặc bị hủy (" + intake.getStatus() + ").");
        }
        if (intake.getUploadExpiresAt() != null && clockPort.now().isAfter(intake.getUploadExpiresAt())) {
            throw new IllegalStateException("Phiên tải lên đã hết hạn lưu trữ tạm. Vui lòng tạo đợt tiếp nhận mới.");
        }
        return buildCapability(intake, actorPrincipal);
    }

    @Override
    public Optional<SourceIntakeItemDTO> getIntake(UUID intakeId) {
        if (intakeId == null) return Optional.empty();
        return readTx.execute(s -> intakeRepository.findById(intakeId).map(MediaSourceIntakeContractService::toDto));
    }

    @Override
    public List<SourceIntakeItemDTO> listByBatch(UUID batchId) {
        if (batchId == null) return List.of();
        return readTx.execute(s -> mapWithLineageResolution(intakeRepository.findByBatchId(batchId)));
    }

    @Override
    public List<SourceIntakeItemDTO> listRecentByTitle(UUID titleId, int limit) {
        if (titleId == null) return List.of();
        return readTx.execute(s -> mapWithLineageResolution(intakeRepository.findRecentByConsumerTitleId(titleId, limit)));
    }

    @Override
    public List<SourceIntakeItemDTO> listActiveAndRecent(int limit) {
        return readTx.execute(s -> mapWithLineageResolution(intakeRepository.findRecentByStatusIn(ACTIVE_AND_RECENT_STATUSES, limit)));
    }

    @Override
    public IntakeWorkspaceCountsDTO summarizeWorkspaceIntakeCounts(Instant recentCompletedSince) {
        return readTx.execute(s -> {
            MediaSourceIntakeRepositoryPort.IntakeStatusCounts c = intakeRepository.summarizeStatusCounts(recentCompletedSince);
            return new IntakeWorkspaceCountsDTO(
                    c.activeValidatingCount(),
                    c.waitingTransferOrClaimCount(),
                    c.unresolvedFailedCount(),
                    c.recentRelocationWithoutJobCount(),
                    c.historyCount()
            );
        });
    }

    @Override
    public List<SourceIntakeItemDTO> listOperationalAndUnresolvedIntakes(int limit) {
        // SQL NOT EXISTS already guarantees every returned INTAKE_FAILED is strictly unresolved (avoids redundant lineage round trip)
        return readTx.execute(s -> intakeRepository.findOperationalAndUnresolvedIntakes(limit)
                .stream()
                .map(i -> toDto(i, false, null))
                .toList());
    }

    @Override
    public List<SourceIntakeItemDTO> listOperationalAndUnresolvedIntakesMatchingSearch(
            java.util.Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return readTx.execute(s -> intakeRepository
                .findOperationalAndUnresolvedIntakesMatchingSearch(consumerTargetIds, searchQuery, limit)
                .stream()
                .map(i -> toDto(i, false, null))
                .toList());
    }

    @Override
    public List<SourceIntakeItemDTO> listRecentRelocationsWithoutJob(Instant since, int limit) {
        return readTx.execute(s -> intakeRepository.findRecentRelocationsWithoutJob(since, limit)
                .stream()
                .map(MediaSourceIntakeContractService::toDto)
                .toList());
    }

    @Override
    public List<SourceIntakeItemDTO> listRecentRelocationsWithoutJobMatchingSearch(
            Instant since,
            java.util.Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return readTx.execute(s -> intakeRepository
                .findRecentRelocationsWithoutJobMatchingSearch(since, consumerTargetIds, searchQuery, limit)
                .stream()
                .map(MediaSourceIntakeContractService::toDto)
                .toList());
    }

    @Override
    public List<SourceIntakeItemDTO> listRecentHistoryIntakes(int limit) {
        return readTx.execute(s -> mapWithLineageResolution(intakeRepository.findRecentHistoryIntakes(limit)));
    }

    @Override
    public List<SourceIntakeItemDTO> findByPackagingJobIdIn(java.util.Collection<UUID> packagingJobIds) {
        if (packagingJobIds == null || packagingJobIds.isEmpty()) {
            return List.of();
        }
        return readTx.execute(s -> intakeRepository.findByPackagingJobIdIn(packagingJobIds)
                .stream()
                .map(MediaSourceIntakeContractService::toDto)
                .toList());
    }

    @Override
    public SourceIntakeItemDTO cancelIntake(UUID intakeId, String actorPrincipal, String reason) {
        return cancelIntake(intakeId, actorPrincipal, reason, false);
    }

    @Override
    public SourceIntakeItemDTO cancelIntake(UUID intakeId, String actorPrincipal, String reason, boolean adminOverride) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        String effectiveReason = reason != null && !reason.isBlank() ? reason.trim() : ("Đã hủy bởi " + actorPrincipal);
        MediaSourceIntake updated = writeTx.execute(status -> {
            MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên tiếp nhận nguồn: " + intakeId));
            enforceActorOwnership(intake, actorPrincipal, adminOverride, "hủy phiên tiếp nhận nguồn");
            intake.cancel(effectiveReason, clockPort.now());
            return intakeRepository.save(intake);
        });
        if (updated != null
                && updated.getStatus() == MediaSourceIntakeStatus.CANCELLED
                && updated.getPackagingJobId() != null
                && hybridPackagingContractOrNull != null) {
            try {
                UUID targetAssetId = updated.getMediaAssetId();
                if (targetAssetId == null) {
                    targetAssetId = hybridPackagingContractOrNull.findPackagingJobById(updated.getPackagingJobId())
                            .map(MediaHlsHybridPackagingContract.PackagingJobSnapshotDTO::videoMediaAssetId)
                            .orElse(null);
                }
                if (targetAssetId != null) {
                    hybridPackagingContractOrNull.cancelExactPackagingJob(
                            targetAssetId,
                            updated.getPackagingJobId(),
                            effectiveReason
                    );
                }
            } catch (RuntimeException ex) {
                log.warn("Deferred exact packaging job cancellation for cancelled intake {} (jobId={}) to claim-time fence: {}",
                        updated.getId(), updated.getPackagingJobId(), ex.getMessage());
            }
        }
        return toDto(updated);
    }

    @Override
    public SourceIntakeItemDTO retryIntake(UUID intakeId, String actorPrincipal) {
        return retryIntake(intakeId, actorPrincipal, false);
    }

    @Override
    public SourceIntakeItemDTO retryIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        try {
            MediaSourceIntake updated = writeTx.execute(status -> {
                MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId)
                        .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên tiếp nhận nguồn: " + intakeId));
                enforceActorOwnership(intake, actorPrincipal, adminOverride, "thử lại phiên tiếp nhận nguồn");
                intake.requeueForRetry(clockPort.now());
                return intakeRepository.save(intake);
            });
            return toDto(updated);
        } catch (DataIntegrityViolationException conflict) {
            throw new MediaSourceIntakeActiveTargetConflictException(null, intakeId, null);
        }
    }

    @Override
    public SourceIntakeItemDTO recoverFailedIntakeAsRelocation(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        try {
            return writeTx.execute(status -> {
                MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId)
                        .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên tiếp nhận nguồn: " + intakeId));
                enforceActorOwnership(intake, actorPrincipal, adminOverride, "khôi phục chuyển nguồn cùng tệp");
                // Idempotent repeated recovery: if this intake was already requeued, completed as
                // RELOCATE_SAME_SOURCE, or already resolved by a newer intake, return cleanly without mutation.
                if (intake.getSourceAction() == MediaSourceAction.RELOCATE_SAME_SOURCE
                        && intake.getStatus() != MediaSourceIntakeStatus.INTAKE_FAILED
                        && intake.getStatus() != MediaSourceIntakeStatus.CANCELLED) {
                    return toDto(intake);
                }
                if (intake.getStatus() == MediaSourceIntakeStatus.CANCELLED
                        && "RESOLVED_BY_NEWER_INTAKE".equals(intake.getFailureCode())) {
                    return toDto(intake, true, null);
                }
                // Authoritative intake-lineage guard: if a newer completed intake ALREADY succeeded for
                // the exact same consumer target after this failure, atomically mark this stale failure
                // resolved rather than re-running a duplicate relocation or touching active jobs.
                if (intake.getStatus() == MediaSourceIntakeStatus.INTAKE_FAILED && intake.getConsumerTargetId() != null) {
                    List<MediaSourceIntake> completed = intakeRepository.findCompletedByConsumerTargetIdIn(
                            List.of(intake.getConsumerTargetId())
                    );
                    MediaSourceIntake superseding = findAuthoritativeSupersedingIntake(intake, completed);
                    if (superseding != null) {
                        intake.markSupersededByNewerIntake(superseding.getId(), clockPort.now());
                        MediaSourceIntake saved = intakeRepository.save(intake);
                        return toDto(saved, true, superseding.getId());
                    }
                }
                intake.requeueForRelocationRecovery(clockPort.now());
                return toDto(intakeRepository.save(intake));
            });
        } catch (DataIntegrityViolationException conflict) {
            throw new MediaSourceIntakeActiveTargetConflictException(null, intakeId, null);
        }
    }

    @Override
    public SourceIntakeItemDTO archiveFailedIntake(UUID intakeId, String actorPrincipal, boolean adminOverride) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        MediaSourceIntake updated = writeTx.execute(status -> {
            MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy phiên tiếp nhận nguồn: " + intakeId));
            enforceActorOwnership(intake, actorPrincipal, adminOverride, "lưu trữ lỗi tiếp nhận nguồn");
            intake.archiveFailed("Đã lưu trữ bởi quản trị viên (" + actorPrincipal + ").", clockPort.now());
            return intakeRepository.save(intake);
        });
        return toDto(updated, true, null);
    }

    @Override
    public java.util.Set<UUID> findActiveConsumerTargetIdsByTitleId(UUID titleId) {
        if (titleId == null) return java.util.Set.of();
        return readTx.execute(s -> intakeRepository.findActiveConsumerTargetIdsByTitleId(titleId));
    }

    private static void enforceActorOwnership(
            MediaSourceIntake intake,
            String actorPrincipal,
            boolean adminOverride,
            String operationLabel
    ) {
        if (adminOverride) {
            return;
        }
        String owner = intake.getActorPrincipal() != null ? intake.getActorPrincipal().trim() : "";
        String caller = actorPrincipal != null ? actorPrincipal.trim() : "";
        if (!owner.isEmpty() && !owner.equalsIgnoreCase(caller)) {
            throw new MediaSourceIntakeActorAccessDeniedException(
                    intake.getId(),
                    owner,
                    "Bạn không có quyền " + operationLabel + " của quản trị viên khác (" + owner + ")."
            );
        }
    }

    private RemoteUploadCapabilityDTO buildCapability(MediaSourceIntake intake, String actorPrincipal) {
        MediaUploadTokenService.MintedUploadToken minted = tokenService.mintToken(
                intake.getId(),
                actorPrincipal != null && !actorPrincipal.isBlank() ? actorPrincipal : intake.getActorPrincipal(),
                intake.getConsumerTitleId(),
                intake.getConsumerTargetId(),
                intake.getTargetWorkerId(),
                intake.getTargetStorageRootId(),
                intake.getDeclaredSizeBytes()
        );
        String base = workerProperties.uploadPublicBaseUrl();
        String endpoint = (base != null && !base.isBlank())
                ? (base + "/api/worker/uploads")
                : "/api/worker/uploads";
        return new RemoteUploadCapabilityDTO(
                intake.getId(),
                endpoint,
                minted.token(),
                minted.expiresAt(),
                workerProperties.defaultChunkSizeBytes(),
                workerProperties.maxUploadFileBytes(),
                intake.getUploadedOffsetBytes(),
                intake.getDeclaredSizeBytes(),
                "1.0.0"
        );
    }

    private static String requireIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey cannot be blank.");
        }
        String trimmed = key.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    private static String normalizeRenditionsCsv(List<String> renditions) {
        if (renditions == null || renditions.isEmpty()) {
            return null;
        }
        return String.join(",", renditions.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    private List<SourceIntakeItemDTO> mapWithLineageResolution(List<MediaSourceIntake> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        java.util.Set<UUID> failedTargetIds = new java.util.LinkedHashSet<>();
        java.util.Map<UUID, List<MediaSourceIntake>> completedByTarget = new java.util.HashMap<>();
        for (MediaSourceIntake item : items) {
            if (item == null || item.getConsumerTargetId() == null) continue;
            if (item.getStatus() == MediaSourceIntakeStatus.INTAKE_FAILED) {
                failedTargetIds.add(item.getConsumerTargetId());
            } else if (item.getStatus() == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED) {
                completedByTarget.computeIfAbsent(item.getConsumerTargetId(), k -> new java.util.ArrayList<>()).add(item);
            }
        }
        if (!failedTargetIds.isEmpty()) {
            List<MediaSourceIntake> dbCompleted = intakeRepository.findCompletedByConsumerTargetIdIn(failedTargetIds);
            if (dbCompleted != null) {
                for (MediaSourceIntake c : dbCompleted) {
                    if (c == null || c.getConsumerTargetId() == null) continue;
                    List<MediaSourceIntake> list = completedByTarget.computeIfAbsent(
                            c.getConsumerTargetId(), k -> new java.util.ArrayList<>()
                    );
                    boolean exists = list.stream().anyMatch(x -> c.getId().equals(x.getId()));
                    if (!exists) {
                        list.add(c);
                    }
                }
            }
        }
        List<SourceIntakeItemDTO> result = new java.util.ArrayList<>(items.size());
        for (MediaSourceIntake item : items) {
            if (item == null) continue;
            if (item.getStatus() == MediaSourceIntakeStatus.INTAKE_FAILED && item.getConsumerTargetId() != null) {
                MediaSourceIntake superseding = findAuthoritativeSupersedingIntake(
                        item, completedByTarget.getOrDefault(item.getConsumerTargetId(), List.of())
                );
                if (superseding != null) {
                    result.add(toDto(item, true, superseding.getId()));
                    continue;
                }
            }
            result.add(toDto(item));
        }
        return result;
    }

    /**
     * Authoritative intake-to-intake lineage check: a historical {@code INTAKE_FAILED} row is
     * superseded ONLY when a DIFFERENT intake for the exact same {@code consumerTargetId} passed
     * verification and reached {@code PACKAGING_JOB_CREATED} strictly after the failure occurred.
     * Never infers resolution from unrelated or pre-existing packaging jobs.
     */
    private static MediaSourceIntake findAuthoritativeSupersedingIntake(
            MediaSourceIntake failedIntake,
            List<MediaSourceIntake> completedCandidates
    ) {
        if (failedIntake == null || failedIntake.getConsumerTargetId() == null
                || completedCandidates == null || completedCandidates.isEmpty()) {
            return null;
        }
        Instant failedAt = failedIntake.getUpdatedAt() != null ? failedIntake.getUpdatedAt() : failedIntake.getCreatedAt();
        Instant failedCreatedAt = failedIntake.getCreatedAt();
        MediaSourceIntake best = null;
        Instant bestDoneAt = null;
        for (MediaSourceIntake c : completedCandidates) {
            if (c == null
                    || c.getStatus() != MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
                    || failedIntake.getId().equals(c.getId())
                    || !failedIntake.getConsumerTargetId().equals(c.getConsumerTargetId())) {
                continue;
            }
            Instant doneAt = c.getCompletedAt() != null ? c.getCompletedAt() : c.getUpdatedAt();
            if (doneAt == null || failedAt == null || !doneAt.isAfter(failedAt)) {
                continue;
            }
            if (failedCreatedAt != null && c.getCreatedAt() != null && c.getCreatedAt().isBefore(failedCreatedAt)) {
                continue;
            }
            if (best == null || (bestDoneAt != null && doneAt.isAfter(bestDoneAt))) {
                best = c;
                bestDoneAt = doneAt;
            }
        }
        return best;
    }

    public static SourceIntakeItemDTO toDto(MediaSourceIntake i) {
        boolean defaultResolved = i.getStatus() == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
                || i.getStatus() == MediaSourceIntakeStatus.CANCELLED;
        return toDto(i, defaultResolved, null);
    }

    public static SourceIntakeItemDTO toDto(MediaSourceIntake i, boolean resolved, UUID resolvedByIntakeId) {
        int pct = i.getDeclaredSizeBytes() > 0L
                ? (int) Math.min(100L, Math.round((i.getUploadedOffsetBytes() * 100.0) / i.getDeclaredSizeBytes()))
                : 0;
        return new SourceIntakeItemDTO(
                i.getId(),
                i.getBatchId(),
                i.getIdempotencyKey(),
                i.getActorPrincipal(),
                i.getConsumerTitleId(),
                i.getConsumerTargetId(),
                i.getConsumerTargetLabel(),
                i.getConsumerEpisodeNumber(),
                i.getSourceMode().name(),
                i.getTargetWorkerId(),
                i.getTargetStorageRootId(),
                i.getSourceRelativePath(),
                i.getOriginalFilename(),
                i.getDeclaredSizeBytes(),
                i.getUploadedOffsetBytes(),
                pct,
                i.getRequestedRenditions(),
                i.getEncodingProfile(),
                i.isConfirmStagedReplacement(),
                i.getSourceAction().name(),
                i.getStatus().name(),
                i.getVerifiedSha256(),
                i.getProbedDurationSeconds(),
                i.getProbedWidth(),
                i.getProbedHeight(),
                i.getProbedVideoCodec(),
                i.getMediaAssetId(),
                i.getPackagingJobId(),
                i.getFailureCode(),
                i.getFailureReason(),
                i.isRetryEligible(),
                i.getAttemptCount(),
                i.getUploadExpiresAt(),
                i.getCreatedAt(),
                i.getUpdatedAt(),
                i.getCompletedAt(),
                resolved,
                resolvedByIntakeId
        );
    }
}
