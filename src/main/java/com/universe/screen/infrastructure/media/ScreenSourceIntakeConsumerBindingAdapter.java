package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RelocatedLocalMediaView;
import com.universe.screen.application.usecase.AttachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase.EntryIncrementalHlsStatusView;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.application.usecase.ReplaceScreenEntryVideoUseCase;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Screen-owned bridge invoked by Media's background {@code WorkerSourceIntakeProcessor}
 * once an original MP4 source has been verified on Worker storage.
 *
 * <p>Preserves strict Screen publication safety: PUBLISHED episodes with existing video
 * route ONLY through explicit staged replacement; DRAFT episodes reuse Media's pre-verified
 * registered asset (FIX-06: zero duplicate ffprobe / zero duplicate SHA-256) and enqueue a
 * canonical HLS packaging job idempotently without auto-publishing the episode.
 */
@Component
public class ScreenSourceIntakeConsumerBindingAdapter implements MediaSourceIntakeConsumerBindingPort {

    private final ScreenEntryRepositoryPort entryRepository;
    private final ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase;
    private final ManageScreenEntryVideoReplacementUseCase videoReplacementUseCaseOrNull;
    private final AttachScreenEntryVideoUseCase attachVideoUseCaseOrNull;
    private final ReplaceScreenEntryVideoUseCase replaceVideoUseCaseOrNull;
    private final ManageScreenEntryTracksUseCase manageTracksUseCaseOrNull;
    private final ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCaseOrNull;
    private volatile ScreenLocalFirstSourcePort localFirstSourcePortOrNull;
    private volatile ScreenEntryAudioTrackRepositoryPort audioTrackRepositoryOrNull;
    private volatile ManageScreenEntryIncrementalHlsUseCase incrementalHlsUseCaseOrNull;

    @Autowired(required = false)
    public void setRelocationCollaborators(
            ObjectProvider<ScreenLocalFirstSourcePort> localFirstSourcePortProvider,
            ObjectProvider<ScreenEntryAudioTrackRepositoryPort> audioTrackRepositoryProvider,
            ObjectProvider<ManageScreenEntryIncrementalHlsUseCase> incrementalHlsUseCaseProvider
    ) {
        this.localFirstSourcePortOrNull = localFirstSourcePortProvider != null ? localFirstSourcePortProvider.getIfAvailable() : null;
        this.audioTrackRepositoryOrNull = audioTrackRepositoryProvider != null ? audioTrackRepositoryProvider.getIfAvailable() : null;
        this.incrementalHlsUseCaseOrNull = incrementalHlsUseCaseProvider != null ? incrementalHlsUseCaseProvider.getIfAvailable() : null;
    }

    public void configureRelocationCollaborators(
            ScreenLocalFirstSourcePort localFirstSourcePort,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ManageScreenEntryIncrementalHlsUseCase incrementalHlsUseCase
    ) {
        this.localFirstSourcePortOrNull = localFirstSourcePort;
        this.audioTrackRepositoryOrNull = audioTrackRepository;
        this.incrementalHlsUseCaseOrNull = incrementalHlsUseCase;
    }

    public ScreenSourceIntakeConsumerBindingAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase,
            ManageScreenEntryVideoReplacementUseCase videoReplacementUseCaseOrNull
    ) {
        this(entryRepository, localFirstIngestUseCase, videoReplacementUseCaseOrNull, null, null, null, null);
    }

    @Autowired
    public ScreenSourceIntakeConsumerBindingAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase,
            @Autowired(required = false) ManageScreenEntryVideoReplacementUseCase videoReplacementUseCaseOrNull,
            @Autowired(required = false) AttachScreenEntryVideoUseCase attachVideoUseCaseOrNull,
            @Autowired(required = false) ReplaceScreenEntryVideoUseCase replaceVideoUseCaseOrNull,
            @Autowired(required = false) ManageScreenEntryTracksUseCase manageTracksUseCaseOrNull,
            @Autowired(required = false) ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCaseOrNull
    ) {
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.localFirstIngestUseCase = Objects.requireNonNull(localFirstIngestUseCase, "localFirstIngestUseCase cannot be null.");
        this.videoReplacementUseCaseOrNull = videoReplacementUseCaseOrNull;
        this.attachVideoUseCaseOrNull = attachVideoUseCaseOrNull;
        this.replaceVideoUseCaseOrNull = replaceVideoUseCaseOrNull;
        this.manageTracksUseCaseOrNull = manageTracksUseCaseOrNull;
        this.hybridPackagingUseCaseOrNull = hybridPackagingUseCaseOrNull;
    }

    @Override
    public boolean supportsConsumerModule(String consumerModule) {
        return "SCREEN".equalsIgnoreCase(consumerModule);
    }

    @Override
    public BindingPrecheckResult precheckVerifiedSourceBinding(VerifiedSourceBindingRequest req) {
        if (req == null || req.consumerTitleId() == null || req.consumerTargetId() == null) {
            return BindingPrecheckResult.rejectPermanent("INVALID_TARGET", "Thiếu thông tin tựa phim hoặc tập phim đích.");
        }
        ScreenEntry entry = entryRepository.findById(req.consumerTargetId()).orElse(null);
        if (entry == null) {
            return BindingPrecheckResult.rejectPermanent("TARGET_NOT_FOUND", "Không tìm thấy tập phim đích.");
        }
        if (!req.consumerTitleId().equals(entry.getTitleId())) {
            return BindingPrecheckResult.rejectPermanent("TARGET_TITLE_MISMATCH", "Tập phim đích không thuộc tựa phim đã ủy quyền.");
        }
        if (entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            return BindingPrecheckResult.rejectPermanent("TARGET_ARCHIVED", "Không thể gắn nguồn vào tập phim đã lưu trữ (ARCHIVED).");
        }
        if (entry.getVideoMediaAssetId() == null) {
            return BindingPrecheckResult.proceedNewAsset();
        }

        String action = resolveEffectiveSourceAction(req);
        if ("RELOCATE_SAME_SOURCE".equals(action)) {
            ScreenLocalFirstSourcePort lfPort = this.localFirstSourcePortOrNull;
            if (lfPort == null) {
                return BindingPrecheckResult.rejectPermanent("RELOCATION_UNAVAILABLE", "Dịch vụ chuyển nguồn cục bộ chưa sẵn sàng.");
            }
            Optional<LocalFirstAssetSnapshot> existingOpt = lfPort.inspectLocalFirstAsset(entry.getVideoMediaAssetId());
            if (existingOpt.isEmpty()) {
                return BindingPrecheckResult.rejectPermanent(
                        "RELOCATION_SOURCE_NOT_LOCAL",
                        "Video đang gắn không phải nguồn local-source nên không thể chuyển nguồn trực tiếp."
                );
            }
            LocalFirstAssetSnapshot existing = existingOpt.get();
            if (existing.contentHash() == null
                    || req.verifiedSha256() == null
                    || !existing.contentHash().equalsIgnoreCase(req.verifiedSha256().trim())
                    || existing.sizeBytes() != req.sizeBytes()) {
                return BindingPrecheckResult.rejectPermanent(
                        "RELOCATION_HASH_MISMATCH",
                        "Tệp nguồn mới không trùng mã SHA-256 hoặc kích thước với video đang gắn trên tập này — hãy chọn thay thế video nếu muốn đổi sang tệp khác."
                );
            }
            UUID matchingAudioAssetId = findMatchingEmbeddedOriginalAudioAssetId(
                    entry.getId(), existing.contentHash(), existing.sizeBytes()
            );
            return BindingPrecheckResult.relocateSameSource(entry.getVideoMediaAssetId(), matchingAudioAssetId);
        }

        if ("REPLACE_DIFFERENT_SOURCE".equals(action) || req.confirmStagedReplacement()) {
            if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED && !req.confirmStagedReplacement()) {
                return BindingPrecheckResult.rejectPermanent(
                        "REPLACEMENT_CONFIRMATION_REQUIRED",
                        "Tập phim đã xuất bản — yêu cầu xác nhận thay thế có kiểm soát."
                );
            }
            if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED && videoReplacementUseCaseOrNull == null) {
                return BindingPrecheckResult.rejectPermanent(
                        "STAGED_REPLACEMENT_DISABLED",
                        "Dịch vụ thay thế video có kiểm soát không khả dụng."
                );
            }
            return BindingPrecheckResult.proceedReplacement();
        }

        return BindingPrecheckResult.rejectPermanent(
                "SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED",
                "Tập phim đã có video gắn sẵn — không thể tự ghi đè. Hãy chọn chuyển nguồn cùng tệp sang máy xử lý mới hoặc xác nhận thay thế."
        );
    }

    @Override
    public boolean supportsAtomicEnclosingTransaction(VerifiedSourceBindingRequest req) {
        if (req == null) {
            return false;
        }
        String action = resolveEffectiveSourceAction(req);
        if ("RELOCATE_SAME_SOURCE".equals(action)) {
            return localFirstSourcePortOrNull != null;
        }
        return !req.confirmStagedReplacement()
                && req.preRegisteredVideoAssetId() != null
                && attachVideoUseCaseOrNull != null
                && hybridPackagingUseCaseOrNull != null;
    }

    @Override
    public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
        Objects.requireNonNull(req, "VerifiedSourceBindingRequest cannot be null.");
        if (req.consumerTitleId() == null || req.consumerTargetId() == null) {
            throw new IllegalArgumentException("SCREEN intake requires non-null titleId and entryId.");
        }
        ScreenEntry entry = entryRepository.findById(req.consumerTargetId())
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy tập phim đích: " + req.consumerTargetId()));
        if (!req.consumerTitleId().equals(entry.getTitleId())) {
            throw new IllegalStateException("Tập phim đích không thuộc tựa phim đã ủy quyền.");
        }
        if (entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Không thể gắn nguồn vào tập phim đã lưu trữ (ARCHIVED).");
        }

        String effectiveAction = resolveEffectiveSourceAction(req);
        if ("RELOCATE_SAME_SOURCE".equals(effectiveAction) && entry.getVideoMediaAssetId() != null) {
            return executeAtomicSameSourceRelocation(entry, req);
        }

        if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED && entry.getVideoMediaAssetId() != null) {
            if (!req.confirmStagedReplacement()) {
                throw new IllegalStateException("Tập phim đã xuất bản — yêu cầu xác nhận thay thế có kiểm soát.");
            }
            if (videoReplacementUseCaseOrNull == null) {
                throw new IllegalStateException("Dịch vụ thay thế video có kiểm soát không khả dụng.");
            }
            ReplacementOperationResult repl = videoReplacementUseCaseOrNull.stageReplacement(
                    new StageVideoReplacementCommand(
                            req.consumerTitleId(),
                            req.consumerTargetId(),
                            req.idempotencyKey(),
                            req.sourceRelativePath(),
                            "zh",
                            "Âm thanh gốc",
                            null,
                            null,
                            null,
                            true,
                            false,
                            null,
                            req.actorPrincipal(),
                            req.requestedRenditions(),
                            req.encodingProfile(),
                            req.preallocatedPackagingJobId()
                    )
            );
            return new VerifiedSourceBindingResult(
                    repl.replacement().candidateVideoMediaAssetId(),
                    null,
                    repl.replacement().packagingJobId(),
                    repl.inProgressAccepted()
            );
        }

        // DEF-P1-03 fail-fast: if a DRAFT episode already has a different video attached and
        // confirmStagedReplacement=false, reject immediately inside the DB path with ZERO FFprobe
        // and ZERO disk hashing (never fall through into ingestLocalVideo while holding locks).
        if (entry.getVideoMediaAssetId() != null
                && !req.confirmStagedReplacement()
                && (req.preRegisteredVideoAssetId() == null
                    || !req.preRegisteredVideoAssetId().equals(entry.getVideoMediaAssetId()))) {
            throw new ScreenEntryVideoAlreadyAttachedException(entry.getId(), entry.getVideoMediaAssetId());
        }

        // FIX-06 + FINAL-GUARDS01 atomic fast path: reuse Media's pre-verified registered asset
        // (0 extra ffprobe, 0 extra SHA-256, strictly DB-only inside enclosing TX; idempotent on replay!)
        if (req.preRegisteredVideoAssetId() != null
                && attachVideoUseCaseOrNull != null
                && hybridPackagingUseCaseOrNull != null
                && (entry.getVideoMediaAssetId() == null
                    || req.preRegisteredVideoAssetId().equals(entry.getVideoMediaAssetId()))) {
            attachVideoUseCaseOrNull.execute(
                    req.consumerTitleId(),
                    req.consumerTargetId(),
                    req.preRegisteredVideoAssetId(),
                    req.probedDurationSeconds()
            );
            if (req.preRegisteredEmbeddedAudioAssetId() != null && manageTracksUseCaseOrNull != null) {
                var track = manageTracksUseCaseOrNull.attachAudioTrack(
                        req.consumerTitleId(),
                        req.consumerTargetId(),
                        req.preRegisteredEmbeddedAudioAssetId(),
                        ScreenTrackKind.ORIGINAL,
                        ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION,
                        req.preRegisteredVideoAssetId(),
                        1,
                        "zh",
                        "Âm thanh gốc",
                        ScreenTrackAccessMode.PUBLIC,
                        true,
                        0
                );
                manageTracksUseCaseOrNull.publishAudioTrack(req.consumerTitleId(), req.consumerTargetId(), track.id());
            }
            HybridPackagingRequestOutcomeView outcome = req.preallocatedPackagingJobId() != null
                    ? hybridPackagingUseCaseOrNull.requestHybridPackagingWithJobId(
                            req.preallocatedPackagingJobId(),
                            req.consumerTitleId(),
                            req.consumerTargetId(),
                            req.requestedRenditions(),
                            req.encodingProfile()
                    )
                    : hybridPackagingUseCaseOrNull.requestHybridPackaging(
                            req.consumerTitleId(),
                            req.consumerTargetId(),
                            req.requestedRenditions(),
                            req.encodingProfile()
                    );
            boolean alreadyQueued = outcome != null
                    && ("ALREADY_QUEUED".equals(outcome.outcome())
                        || "REUSED_ACTIVE_JOB".equals(outcome.outcome())
                        || "ALREADY_PACKAGED".equals(outcome.outcome())
                        || "ALREADY_READY".equals(outcome.outcome())
                        || "ALREADY_SATISFIED".equals(outcome.outcome()));
            return new VerifiedSourceBindingResult(
                    req.preRegisteredVideoAssetId(),
                    null,
                    outcome != null ? outcome.jobId() : null,
                    alreadyQueued
            );
        }

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Refusing to execute non-transactional local-first ingest fallback inside an active database transaction for entry "
                            + entry.getId()
            );
        }

        boolean replaceDraft = entry.getVideoMediaAssetId() != null && req.confirmStagedReplacement();
        LocalFirstVideoIngestResult res = localFirstIngestUseCase.ingestLocalVideo(
                new IngestLocalVideoCommand(
                        req.consumerTitleId(),
                        req.consumerTargetId(),
                        req.sourceRelativePath(),
                        replaceDraft,
                        replaceDraft ? entry.getVideoMediaAssetId() : null,
                        true,
                        "zh",
                        "Âm thanh gốc",
                        true,
                        true,
                        null,
                        null,
                        null,
                        req.requestedRenditions(),
                        req.encodingProfile(),
                        req.idempotencyKey(),
                        req.preallocatedPackagingJobId()
                )
        );
        boolean alreadyQueued = res.packagingOutcome() != null
                && ("ALREADY_QUEUED".equals(res.packagingOutcome().outcome())
                    || "ALREADY_PACKAGED".equals(res.packagingOutcome().outcome())
                    || "ALREADY_SATISFIED".equals(res.packagingOutcome().outcome()));
        return new VerifiedSourceBindingResult(
                res.videoMediaAssetId(),
                null,
                res.packagingOutcome() != null ? res.packagingOutcome().jobId() : null,
                alreadyQueued
        );
    }

    private VerifiedSourceBindingResult executeAtomicSameSourceRelocation(
            ScreenEntry entry,
            VerifiedSourceBindingRequest req
    ) {
        ScreenLocalFirstSourcePort lfPort = this.localFirstSourcePortOrNull;
        if (lfPort == null) {
            throw new IllegalStateException("Dịch vụ chuyển nguồn cục bộ không khả dụng.");
        }
        UUID existingVideoAssetId = entry.getVideoMediaAssetId();
        RelocatedLocalMediaView relocatedVideo = lfPort.relocateLocalSourceVersion(
                existingVideoAssetId,
                req.verifiedSha256(),
                req.sizeBytes(),
                req.targetStorageRootId(),
                req.sourceRelativePath()
        );

        UUID matchingAudioAssetId = findMatchingEmbeddedOriginalAudioAssetId(
                entry.getId(), req.verifiedSha256(), req.sizeBytes()
        );
        if (matchingAudioAssetId != null && !matchingAudioAssetId.equals(existingVideoAssetId)) {
            lfPort.relocateLocalSourceVersion(
                    matchingAudioAssetId,
                    req.verifiedSha256(),
                    req.sizeBytes(),
                    req.targetStorageRootId(),
                    req.sourceRelativePath()
            );
        }

        // Preserve healthy HLS: only enqueue packaging for genuinely missing requested renditions
        List<String> requested = req.requestedRenditions() != null ? req.requestedRenditions() : List.of();
        ManageScreenEntryIncrementalHlsUseCase incUseCase = this.incrementalHlsUseCaseOrNull;
        if (incUseCase != null) {
            EntryIncrementalHlsStatusView incStatus = incUseCase.getStatus(
                    req.consumerTitleId(), req.consumerTargetId(), false
            );
            if (incStatus != null && incStatus.activeVideoPackageId() != null) {
                Set<String> readySet = Set.copyOf(incStatus.currentAvailableTiers() != null ? incStatus.currentAvailableTiers() : List.of());
                List<String> missing = requested.stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(r -> !r.isEmpty() && !readySet.contains(r))
                        .distinct()
                        .toList();
                if (missing.isEmpty()) {
                    return new VerifiedSourceBindingResult(
                            existingVideoAssetId,
                            relocatedVideo.versionId(),
                            null,
                            true
                    );
                }
                IncrementalJobRequestOutcomeView added = incUseCase.requestAddMissingRenditions(
                        req.consumerTitleId(),
                        req.consumerTargetId(),
                        incStatus.activeVideoPackageId(),
                        incStatus.activeVideoPackageVersion(),
                        missing,
                        req.idempotencyKey()
                );
                boolean reused = added != null && !"ENQUEUED".equals(added.outcome());
                return new VerifiedSourceBindingResult(
                        existingVideoAssetId,
                        relocatedVideo.versionId(),
                        added != null ? added.jobId() : null,
                        reused
                );
            }
        }

        if (requested.isEmpty() || hybridPackagingUseCaseOrNull == null) {
            return new VerifiedSourceBindingResult(
                    existingVideoAssetId,
                    relocatedVideo.versionId(),
                    null,
                    true
            );
        }

        HybridPackagingRequestOutcomeView outcome = req.preallocatedPackagingJobId() != null
                ? hybridPackagingUseCaseOrNull.requestHybridPackagingWithJobId(
                        req.preallocatedPackagingJobId(),
                        req.consumerTitleId(),
                        req.consumerTargetId(),
                        requested,
                        req.encodingProfile()
                )
                : hybridPackagingUseCaseOrNull.requestHybridPackaging(
                        req.consumerTitleId(),
                        req.consumerTargetId(),
                        requested,
                        req.encodingProfile()
                );
        boolean alreadyQueued = outcome != null
                && ("ALREADY_QUEUED".equals(outcome.outcome())
                    || "REUSED_ACTIVE_JOB".equals(outcome.outcome())
                    || "ALREADY_PACKAGED".equals(outcome.outcome())
                    || "ALREADY_READY".equals(outcome.outcome())
                    || "ALREADY_SATISFIED".equals(outcome.outcome()));
        return new VerifiedSourceBindingResult(
                existingVideoAssetId,
                relocatedVideo.versionId(),
                outcome != null ? outcome.jobId() : null,
                alreadyQueued
        );
    }

    private UUID findMatchingEmbeddedOriginalAudioAssetId(UUID entryId, String sha256, long sizeBytes) {
        ScreenEntryAudioTrackRepositoryPort trackRepo = this.audioTrackRepositoryOrNull;
        ScreenLocalFirstSourcePort lfPort = this.localFirstSourcePortOrNull;
        if (trackRepo == null || lfPort == null || entryId == null || sha256 == null) {
            return null;
        }
        List<ScreenEntryAudioTrack> tracks = trackRepo.findByScreenEntryId(entryId);
        if (tracks == null) {
            return null;
        }
        for (ScreenEntryAudioTrack track : tracks) {
            if (track == null
                    || track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || track.getSourceOrigin() != ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION
                    || track.getAudioMediaAssetId() == null) {
                continue;
            }
            Optional<LocalFirstAssetSnapshot> snap = lfPort.inspectLocalFirstAsset(track.getAudioMediaAssetId());
            if (snap.isPresent()
                    && snap.get().contentHash() != null
                    && snap.get().contentHash().equalsIgnoreCase(sha256.trim())
                    && snap.get().sizeBytes() == sizeBytes) {
                return track.getAudioMediaAssetId();
            }
        }
        return null;
    }

    private static String resolveEffectiveSourceAction(VerifiedSourceBindingRequest req) {
        if (req.sourceAction() != null && !req.sourceAction().isBlank()) {
            return req.sourceAction().trim().toUpperCase(Locale.ROOT);
        }
        return req.confirmStagedReplacement() ? "REPLACE_DIFFERENT_SOURCE" : "INITIAL_ATTACH";
    }
}
