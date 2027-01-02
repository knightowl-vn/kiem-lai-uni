package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDisabledException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDuplicateKeyException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryTitleBinding;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingExpectation;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingJobView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Orchestrates durable staged video replacement on {@code PUBLISHED} Screen entries (CP04-B).
 *
 * <p>Architecture &amp; Safety Invariants:
 * <ul>
 *   <li>Dormant by default behind {@code media.hls.local-first.staged-replacement.enabled=false}.</li>
 *   <li>Zero FFprobe, disk hashing, or remote storage I/O inside any database transaction.</li>
 *   <li>Preallocated immutable candidate role UUIDs and durable {@code packagingJobId} committed at TX 1.</li>
 *   <li>Durable preparation ownership lease ({@code preparationOwnerId}, {@code preparationLeaseExpiresAt},
 *       {@code preparationAttempt}) preventing concurrent duplicate hashing/registration without relying on JVM locks.</li>
 *   <li>Strict monotonic Global Lock Order ({@code T1 -> T2 -> T3 -> T4 -> T5 -> T6 -> T7}) with bounded
 *       pre-discovery outside {@code REQUIRES_NEW} write transactions.</li>
 *   <li>Mandatory compatible {@code READY} {@code PUBLIC} original audio with zero bypass flag.</li>
 *   <li>Optional {@code PRIVATE} dub must reach terminal {@code NONE}/{@code READY}/{@code FAILED}
 *       before {@code READY_FOR_CUTOVER}/{@code CUTOVER_COMMITTED}.</li>
 *   <li>Atomic single-TX manual cutover preserving entry ID, slug, episode number, {@code publishedAt},
 *       comments, reactions, subtitles, and non-embedded/legacy audio tracks.</li>
 * </ul>
 */
@Service
public class ManageScreenEntryVideoReplacementUseCase {

    private static final Logger log = LoggerFactory.getLogger(ManageScreenEntryVideoReplacementUseCase.class);

    public static final Duration DEFAULT_PREPARATION_LEASE_TTL = Duration.ofSeconds(120);
    public static final int MAX_PREPARATION_LEASE_RENEWALS = 120;
    public static final int MAX_LOCK_DISCOVERY_RETRIES = 3;
    public static final long DURATION_WARNING_THRESHOLD_SECONDS = 2L;
    private static final String DEFAULT_ORIGINAL_AUDIO_LANG = "zh";
    private static final String DEFAULT_ORIGINAL_AUDIO_LABEL = "Âm thanh gốc";
    private static final String DEFAULT_DUBBED_AUDIO_LANG = "vi";
    private static final String DEFAULT_DUBBED_AUDIO_LABEL = "Lồng tiếng";

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ScreenLocalFirstSourcePort localFirstSourcePort;
    private final ScreenHybridPackagingPort hybridPackagingPort;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ClockPort clockPort;
    private final TransactionTemplate requiresNewTx;
    private final TransactionTemplate readOnlyTx;
    private final boolean stagedReplacementEnabled;
    private final Duration preparationLeaseTtl;

    @Autowired
    public ManageScreenEntryVideoReplacementUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            ScreenHybridPackagingPort hybridPackagingPort,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            @Value("${media.hls.local-first.staged-replacement.enabled:false}") boolean stagedReplacementEnabled
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                replacementRepository,
                localFirstSourcePort,
                hybridPackagingPort,
                mediaVisibilityPort,
                clockPort,
                transactionManager,
                stagedReplacementEnabled,
                DEFAULT_PREPARATION_LEASE_TTL
        );
    }

    public ManageScreenEntryVideoReplacementUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            ScreenHybridPackagingPort hybridPackagingPort,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            boolean stagedReplacementEnabled,
            Duration preparationLeaseTtl
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.subtitleRepository = subtitleRepository;
        this.replacementRepository = Objects.requireNonNull(replacementRepository, "replacementRepository cannot be null.");
        this.localFirstSourcePort = Objects.requireNonNull(localFirstSourcePort, "localFirstSourcePort cannot be null.");
        this.hybridPackagingPort = Objects.requireNonNull(hybridPackagingPort, "hybridPackagingPort cannot be null.");
        this.mediaVisibilityPort = Objects.requireNonNull(mediaVisibilityPort, "mediaVisibilityPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.stagedReplacementEnabled = stagedReplacementEnabled;
        this.preparationLeaseTtl = preparationLeaseTtl != null && !preparationLeaseTtl.isNegative() && !preparationLeaseTtl.isZero()
                ? preparationLeaseTtl
                : DEFAULT_PREPARATION_LEASE_TTL;
        if (transactionManager != null) {
            TransactionTemplate rn = new TransactionTemplate(transactionManager);
            rn.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = rn;
            TransactionTemplate ro = new TransactionTemplate(transactionManager);
            ro.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            ro.setReadOnly(true);
            this.readOnlyTx = ro;
        } else {
            this.requiresNewTx = null;
            this.readOnlyTx = null;
        }
    }

    public boolean isStagedReplacementEnabled() {
        return stagedReplacementEnabled;
    }

    /**
     * Stages a new published-video replacement or converges idempotently for an existing
     * {@code (entryId, idempotencyKey)} operation.
     */
    public ReplacementOperationResult stageReplacement(StageVideoReplacementCommand command) {
        requireFeatureEnabled();
        Objects.requireNonNull(command, "command cannot be null.");
        Objects.requireNonNull(command.titleId(), "titleId cannot be null.");
        Objects.requireNonNull(command.entryId(), "entryId cannot be null.");

        String idempotencyKey = normalizeIdempotencyKey(command.idempotencyKey());
        String normalizedVideoPath = normalizePath(command.candidateVideoRelativePath(), "Đường dẫn video thay thế");
        String normalizedDubPath = command.candidateDubbedAudioRelativePath() != null && !command.candidateDubbedAudioRelativePath().isBlank()
                ? normalizePath(command.candidateDubbedAudioRelativePath(), "Đường dẫn lồng tiếng")
                : null;
        String origLang = normalizeOrDefault(command.originalAudioLanguage(), DEFAULT_ORIGINAL_AUDIO_LANG).toLowerCase(Locale.ROOT);
        String origLabel = normalizeOrDefault(command.originalAudioLabel(), DEFAULT_ORIGINAL_AUDIO_LABEL);
        String dubLang = normalizedDubPath != null
                ? normalizeOrDefault(command.dubbedAudioLanguage(), DEFAULT_DUBBED_AUDIO_LANG).toLowerCase(Locale.ROOT)
                : null;
        String dubLabel = normalizedDubPath != null
                ? normalizeOrDefault(command.dubbedAudioLabel(), DEFAULT_DUBBED_AUDIO_LABEL)
                : null;
        boolean archiveSuperseded = command.archiveSupersededOriginalAudio() == null || command.archiveSupersededOriginalAudio();
        boolean updateDuration = Boolean.TRUE.equals(command.updateDurationOnCutover());
        String canonicalRequestedRenditions = normalizeRequestedRenditionsCsvOrNull(command.requestedVideoRenditions());
        String normalizedEncodingProfile = normalizeEncodingProfileOrNull(command.encodingProfile());

        String semanticFingerprint = computeCanonicalRequestSemanticFingerprint(
                command.entryId(),
                normalizedVideoPath,
                normalizedDubPath,
                origLang,
                origLabel,
                dubLang,
                dubLabel,
                archiveSuperseded,
                updateDuration,
                canonicalRequestedRenditions
        );

        // STEP 0: Fast read-only idempotent check BEFORE touching disk or probing files so
        // terminal/already-committed retries never falsely reject or perform redundant hashing.
        Optional<ScreenEntryVideoReplacement> preExistingOpt = inReadOnlyTx(() ->
                replacementRepository.findByScreenEntryIdAndIdempotencyKey(command.entryId(), idempotencyKey)
        );
        if (preExistingOpt.isPresent()) {
            return handleExistingIdempotentReservation(
                    command.titleId(),
                    command.entryId(),
                    preExistingOpt.get(),
                    semanticFingerprint,
                    false
            );
        }

        // STEP 1: Upfront probing strictly OUTSIDE any DB transaction (CP03-R1 fingerprint capture)
        LocalVideoProbeView videoProbe = localFirstSourcePort.probeLocalVideo(normalizedVideoPath);
        if (!videoProbe.eligibleForThreeRenditionPolicy()) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_VIDEO_POLICY_REJECTED",
                    "Video thay thế không đạt chính sách 3 mức chất lượng (4K/1080p/720p): "
                            + (videoProbe.policyRejectionReason() != null ? videoProbe.policyRejectionReason() : "Độ phân giải không hợp lệ.")
            );
        }
        if (!videoProbe.hasEmbeddedAudio()) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_VIDEO_MISSING_EMBEDDED_AUDIO",
                    "Video thay thế bắt buộc phải có luồng âm thanh gốc nhúng hợp lệ để đảm bảo phát công khai."
            );
        }
        validateRequestedRenditionsAgainstProbe(canonicalRequestedRenditions, videoProbe);
        LocalSourceFileFingerprint videoFp = requireFingerprint(videoProbe.sourceFingerprint(), videoProbe.relativePath(), videoProbe.sizeBytes());

        LocalAudioProbeView dubProbe = null;
        LocalSourceFileFingerprint dubFp = null;
        if (normalizedDubPath != null) {
            Double targetDuration = Double.isFinite(videoProbe.durationSeconds()) && videoProbe.durationSeconds() > 0.0
                    ? videoProbe.durationSeconds()
                    : null;
            dubProbe = localFirstSourcePort.probeLocalAudio(normalizedDubPath, targetDuration);
            dubFp = requireFingerprint(dubProbe.sourceFingerprint(), dubProbe.relativePath(), dubProbe.sizeBytes());
        }

        String ownerId = generatePreparationOwnerId();
        Long probedDurationSeconds = toPositiveRoundedSeconds(videoProbe.durationSeconds());

        // STEP 2 (TX 1): Durable STAGED reservation with B3.5 base-live MediaAsset lock FIRST
        ReservationOutcome reservation = reserveStagedReplacementWithBaseLock(
                command.titleId(),
                command.entryId(),
                idempotencyKey,
                semanticFingerprint,
                command.supersedesReplacementId(),
                ownerId,
                videoProbe.relativePath(),
                videoFp,
                probedDurationSeconds,
                canonicalRequestedRenditions,
                origLang,
                origLabel,
                dubProbe != null ? dubProbe.relativePath() : null,
                dubFp,
                dubLang,
                dubLabel,
                archiveSuperseded,
                updateDuration,
                command.initiatedByPrincipalId(),
                command.preallocatedPackagingJobId()
        );

        if (!reservation.shouldExecutePreparation()) {
            return buildOperationResult(command.titleId(), reservation.replacement(), reservation.inProgressAccepted());
        }

        // STEP 3: Phase 2 (outside TX) + Phase 3 (TX 2 bind -> TX 3 enqueue -> TX 4 job-created)
        return executePreparationAndEnqueue(
                command.titleId(),
                reservation.replacement(),
                ownerId,
                reservation.replacement().getPreparationAttempt(),
                videoFp,
                dubFp,
                normalizedEncodingProfile
        );
    }

    /**
     * Pure read-only status inspection (NEVER mutates state or enqueues packaging jobs on GET polling).
     */
    public ReplacementStatusSummary getReplacementStatus(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");

        return inReadOnlyTx(() -> {
            ScreenTitle title = titleRepository.findById(titleId)
                    .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
            ScreenEntry entry = entryRepository.findById(entryId)
                    .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
            if (!entry.getTitleId().equals(title.getId())) {
                throw new ScreenEntryNotFoundException(entryId);
            }

            Optional<ScreenEntryVideoReplacement> activeOpt = replacementRepository.findActiveByScreenEntryId(entryId);
            List<ScreenEntryVideoReplacement> recent = replacementRepository.findRecentByScreenEntryId(entryId, 5);
            ScreenEntryVideoReplacement latest = activeOpt.orElse(recent.isEmpty() ? null : recent.get(0));

            PackagingJobView jobView = latest != null
                    ? hybridPackagingPort.findPackagingJobById(latest.getPackagingJobId()).orElse(null)
                    : null;

            List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId);
            List<ScreenEntrySubtitle> subtitles = subtitleRepository != null
                    ? subtitleRepository.findByScreenEntryId(entryId)
                    : List.of();

            List<String> reviewWarnings = latest != null
                    ? buildReviewWarnings(entry, latest, tracks, subtitles)
                    : List.of();

            return new ReplacementStatusSummary(
                    stagedReplacementEnabled,
                    titleId,
                    entryId,
                    entry.getStatus().name(),
                    entry.getVideoMediaAssetId(),
                    entry.getDurationSeconds(),
                    latest != null ? toDetailView(latest, jobView, reviewWarnings) : null,
                    recent.stream().map(r -> toDetailView(r, null, List.of())).toList()
            );
        });
    }

    /**
     * Explicit authorized POST recovery for an incomplete {@code STAGED} (expired lease takeover)
     * or {@code PACKAGING} replacement (durable {@code packagingJobId} enqueue / terminal-job reconciliation).
     */
    public ReplacementOperationResult recoverReplacement(UUID titleId, UUID entryId, UUID replacementId) {
        requireFeatureEnabled();
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(replacementId, "replacementId cannot be null.");

        ScreenEntryVideoReplacement snapshot = inReadOnlyTx(() -> requireOwnedReplacement(titleId, entryId, replacementId));

        if (snapshot.getStatus().isTerminal()) {
            return buildOperationResult(titleId, snapshot, false);
        }

        if (snapshot.getStatus() == ScreenVideoReplacementStatus.STAGED) {
            String newOwnerId = generatePreparationOwnerId();
            ScreenEntryVideoReplacement claimed = inRequiresNewTx(() -> {
                ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId)
                        .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
                if (titleStatus != ScreenPublicationStatus.PUBLISHED) {
                    throw new ScreenVideoReplacementConflictException(
                            "SCREEN_TITLE_NOT_PUBLISHED",
                            "Tựa phim không còn ở trạng thái đã xuất bản."
                    );
                }
                ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                        .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
                if (!entry.getTitleId().equals(titleId) || entry.getStatus() != ScreenPublicationStatus.PUBLISHED) {
                    throw new ScreenVideoReplacementConflictException(
                            "SCREEN_ENTRY_NOT_PUBLISHED",
                            "Tập phim không còn ở trạng thái đã xuất bản."
                    );
                }
                ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(replacementId)
                        .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(replacementId));
                if (locked.getStatus() != ScreenVideoReplacementStatus.STAGED) {
                    return locked;
                }
                Instant now = clockPort.now();
                if (locked.isPreparationLeaseActiveAt(now)) {
                    throw new ScreenVideoReplacementConflictException(
                            "PREPARATION_LEASE_ACTIVE",
                            "Quá trình chuẩn bị bản thay thế vẫn đang hoạt động. Vui lòng chờ hoàn tất hoặc thử lại sau khi hết hạn giữ chỗ."
                    );
                }
                locked.takeOverExpiredPreparationLease(newOwnerId, now.plus(preparationLeaseTtl), now);
                return replacementRepository.save(locked);
            });
            if (claimed.getStatus() != ScreenVideoReplacementStatus.STAGED) {
                return buildOperationResult(titleId, claimed, false);
            }
            LocalSourceFileFingerprint videoFp = new LocalSourceFileFingerprint(
                    claimed.getCandidateVideoRelativePath(),
                    claimed.getCandidateVideoSourceSizeBytes(),
                    claimed.getCandidateVideoSourceMtimeInstant(),
                    claimed.getCandidateVideoSourceFileKey()
            );
            LocalSourceFileFingerprint dubFp = claimed.hasOptionalDub()
                    ? new LocalSourceFileFingerprint(
                            claimed.getCandidateDubbedAudioRelativePath(),
                            claimed.getCandidateDubbedAudioSourceSizeBytes(),
                            claimed.getCandidateDubbedAudioSourceMtimeInstant(),
                            claimed.getCandidateDubbedAudioSourceFileKey()
                    )
                    : null;
            return executePreparationAndEnqueue(titleId, claimed, newOwnerId, claimed.getPreparationAttempt(), videoFp, dubFp);
        }

        if (snapshot.getStatus() == ScreenVideoReplacementStatus.PACKAGING) {
            return reconcilePackagingJobAndStatus(titleId, snapshot);
        }

        return buildOperationResult(titleId, snapshot, false);
    }

    /**
     * Cancels an active staged replacement without touching live video or live audio.
     */
    public ReplacementOperationResult cancelReplacement(
            UUID titleId,
            UUID entryId,
            UUID replacementId,
            String principalId,
            String reason
    ) {
        requireFeatureEnabled();
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(replacementId, "replacementId cannot be null.");

        ScreenEntryVideoReplacement cancelled = inRequiresNewTx(() -> {
            titleRepository.findStatusByIdForShare(titleId)
                    .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
            ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                    .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
            if (!entry.getTitleId().equals(titleId)) {
                throw new ScreenEntryNotFoundException(entryId);
            }
            ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(replacementId)
                    .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(replacementId));
            if (!locked.getScreenEntryId().equals(entryId)) {
                throw new ScreenVideoReplacementNotFoundException(replacementId);
            }
            if (locked.getStatus() == ScreenVideoReplacementStatus.CANCELLED) {
                return locked;
            }
            if (locked.getStatus().isTerminal()) {
                throw new ScreenVideoReplacementConflictException(
                        "SCREEN_VIDEO_REPLACEMENT_TERMINAL",
                        "Không thể hủy bản thay thế đã kết thúc ở trạng thái " + locked.getStatus() + "."
                );
            }
            String effectiveReason = reason != null && !reason.isBlank() ? reason.trim() : "Quản trị viên hủy bản thay thế.";
            locked.markCancelled(principalId, "ADMIN_CANCELLED", effectiveReason, clockPort.now());
            return replacementRepository.save(locked);
        });

        // Best-effort post-commit Media job cancel (T5 CANCELLED already fences workers even if this fails)
        try {
            hybridPackagingPort.cancelPackagingForAsset(
                    cancelled.getCandidateVideoMediaAssetId(),
                    "Staged replacement [" + cancelled.getId() + "] cancelled by admin."
            );
        } catch (RuntimeException ex) {
            log.warn("Post-commit Media packaging cancel failed for cancelled replacement [{}]: {}",
                    cancelled.getId(), ex.getMessage());
        }

        return buildOperationResult(titleId, cancelled, false);
    }

    /**
     * Explicit retry of a terminal {@code FAILED} replacement by creating a brand-new immutable
     * replacement operation linked via {@code supersedesReplacementId} with fresh preallocated IDs.
     */
    public ReplacementOperationResult retryFailedReplacement(
            UUID titleId,
            UUID entryId,
            UUID failedReplacementId,
            String newIdempotencyKey,
            String principalId
    ) {
        requireFeatureEnabled();
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(failedReplacementId, "failedReplacementId cannot be null.");

        ScreenEntryVideoReplacement prior = inReadOnlyTx(() -> requireOwnedReplacement(titleId, entryId, failedReplacementId));
        if (prior.getStatus() != ScreenVideoReplacementStatus.FAILED) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_NOT_RETRYABLE",
                    "Chỉ có thể thử lại bản thay thế ở trạng thái FAILED (hiện tại: " + prior.getStatus() + ")."
            );
        }
        String effectiveKey = newIdempotencyKey != null && !newIdempotencyKey.isBlank()
                ? newIdempotencyKey.trim()
                : "retry-" + failedReplacementId + "-" + UUID.randomUUID();
        return stageReplacement(new StageVideoReplacementCommand(
                titleId,
                entryId,
                effectiveKey,
                prior.getCandidateVideoRelativePath(),
                prior.getCandidateOriginalAudioLanguage(),
                prior.getCandidateOriginalAudioLabel(),
                prior.getCandidateDubbedAudioRelativePath(),
                prior.getCandidateDubbedAudioLanguage(),
                prior.getCandidateDubbedAudioLabel(),
                prior.isArchiveSupersededOriginalAudio(),
                prior.isUpdateDurationOnCutover(),
                failedReplacementId,
                principalId,
                prior.getRequestedRenditionsList()
        ));
    }

    /**
     * Authoritative single-TX atomic manual cutover (CP04-B B6).
     *
     * <p>Performs bounded pre-discovery strictly outside {@code REQUIRES_NEW}, then executes
     * under monotonic lock order {@code T1 -> T3 -> T4 (non-JOIN) -> T5 -> T6 (flush) -> T7}.
     */
    public ReplacementOperationResult commitCutover(CommitVideoReplacementCutoverCommand command) {
        requireFeatureEnabled();
        Objects.requireNonNull(command, "command cannot be null.");
        Objects.requireNonNull(command.titleId(), "titleId cannot be null.");
        Objects.requireNonNull(command.entryId(), "entryId cannot be null.");
        Objects.requireNonNull(command.replacementId(), "replacementId cannot be null.");
        if (command.confirmedByPrincipalId() == null || command.confirmedByPrincipalId().isBlank()) {
            throw new IllegalArgumentException("confirmedByPrincipalId cannot be blank.");
        }

        for (int attempt = 1; attempt <= MAX_LOCK_DISCOVERY_RETRIES; attempt++) {
            CutoverDiscovery discovery = inReadOnlyTx(() -> discoverCutoverLockSet(
                    command.titleId(), command.entryId(), command.replacementId()
            ));
            try {
                ScreenEntryVideoReplacement committed = inRequiresNewTx(() -> executeAtomicCutoverInTx(command, discovery));
                return buildOperationResult(command.titleId(), committed, false);
            } catch (CutoverLockSetDriftException driftEx) {
                if (attempt == MAX_LOCK_DISCOVERY_RETRIES) {
                    throw new ScreenVideoReplacementConflictException(
                            "CUTOVER_CONCURRENT_REFERENCE_DRIFT",
                            "Tập dữ liệu tham chiếu thay đổi đồng thời khi chuyển đổi video. Vui lòng thử lại.",
                            driftEx
                    );
                }
                log.info("Cutover lock-set drift for replacement [{}] (attempt {}/{}), retrying.",
                        command.replacementId(), attempt, MAX_LOCK_DISCOVERY_RETRIES);
            }
        }
        throw new IllegalStateException("Cutover retry loop exhausted unexpectedly.");
    }

    /**
     * Invoked post-commit by {@link com.universe.screen.infrastructure.media.ScreenHlsAudioTrackTargetAdapter}
     * when a candidate-owned Hybrid packaging job completes or fails permanently.
     */
    public void handleWorkerPackagingOutcome(
            UUID candidateVideoMediaAssetId,
            UUID packagingJobId,
            boolean videoAndRequiredAudioReady,
            boolean hasOptionalDub,
            boolean optionalDubReady,
            String optionalDubFailureReason,
            boolean jobPermanentlyFailed,
            String failureCode,
            String failureReason
    ) {
        if (candidateVideoMediaAssetId == null || packagingJobId == null) {
            return;
        }
        Optional<ScreenEntryVideoReplacement> foundOpt = inReadOnlyTx(() ->
                replacementRepository.findByCandidateVideoMediaAssetId(candidateVideoMediaAssetId)
        );
        if (foundOpt.isEmpty()) {
            return;
        }
        ScreenEntryVideoReplacement preliminary = foundOpt.get();
        if (!packagingJobId.equals(preliminary.getPackagingJobId()) || preliminary.getStatus().isTerminal()) {
            return;
        }
        UUID entryId = preliminary.getScreenEntryId();
        UUID titleId = inReadOnlyTx(() -> entryRepository.findById(entryId).map(ScreenEntry::getTitleId).orElse(null));
        if (titleId == null) {
            return;
        }

        inRequiresNewTx(() -> {
            // T3(S) -> T4(S) -> T5(X) -> T7(S)
            ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId).orElse(null);
            ScreenEntry entry = entryRepository.findByIdForShare(entryId).orElse(null);
            ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(preliminary.getId()).orElse(null);
            if (locked == null || locked.getStatus() != ScreenVideoReplacementStatus.PACKAGING
                    || !packagingJobId.equals(locked.getPackagingJobId())) {
                return null;
            }
            Instant now = clockPort.now();
            locked.markPackagingJobCreated(now, now);

            if (titleStatus == ScreenPublicationStatus.ARCHIVED
                    || entry == null
                    || !entry.getTitleId().equals(titleId)
                    || entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                locked.markCancelled(null, "PARENT_ARCHIVED", "Tựa phim hoặc tập phim đã được lưu trữ.", now);
                replacementRepository.save(locked);
                return null;
            }
            if (!locked.getBaseLiveVideoMediaAssetId().equals(entry.getVideoMediaAssetId())) {
                locked.markSuperseded("BASE_LIVE_VIDEO_CHANGED", "Video đang phát của tập phim đã thay đổi.", now);
                replacementRepository.save(locked);
                return null;
            }
            if (jobPermanentlyFailed) {
                String code = failureCode != null && !failureCode.isBlank() ? failureCode : "PACKAGING_FAILED";
                String msg = failureReason != null && !failureReason.isBlank()
                        ? failureReason
                        : "Đóng gói Hybrid HLS cho bản thay thế thất bại.";
                locked.markFailed(code, msg, now);
                replacementRepository.save(locked);
                return null;
            }
            if (!videoAndRequiredAudioReady) {
                return null;
            }

            // Authoritative T7 current-read verifying VIDEO_ONLY + mandatory PUBLIC original AUDIO_ONLY
            List<AudioTrackPackagingExpectation> expectations = buildCandidateAudioExpectations(locked);
            HybridPackagingStatusView statusView = hybridPackagingPort.getHybridPackagingStatusForShare(
                    locked.getCandidateVideoMediaAssetId(),
                    expectations
            );
            if (!isCandidatePublicReady(locked, statusView)) {
                return null;
            }
            ScreenVideoReplacementOptionalDubStatus finalDubStatus;
            String dubReason = null;
            if (!locked.hasOptionalDub()) {
                finalDubStatus = ScreenVideoReplacementOptionalDubStatus.NONE;
            } else if (isCandidateDubReady(locked, statusView)) {
                finalDubStatus = ScreenVideoReplacementOptionalDubStatus.READY;
            } else if (hasOptionalDub && !optionalDubReady) {
                finalDubStatus = ScreenVideoReplacementOptionalDubStatus.FAILED;
                dubReason = optionalDubFailureReason != null && !optionalDubFailureReason.isBlank()
                        ? optionalDubFailureReason
                        : "Đóng gói lồng tiếng tùy chọn thất bại.";
            } else {
                // Dub is still pending — do not promote to READY_FOR_CUTOVER yet!
                return null;
            }

            locked.markReadyForCutover(finalDubStatus, dubReason, now);
            replacementRepository.save(locked);
            return null;
        });
    }

    private ReservationOutcome reserveStagedReplacementWithBaseLock(
            UUID titleId,
            UUID entryId,
            String idempotencyKey,
            String semanticFingerprint,
            UUID supersedesReplacementId,
            String ownerId,
            String candidateVideoRelativePath,
            LocalSourceFileFingerprint videoFp,
            Long probedDurationSeconds,
            String canonicalRequestedRenditions,
            String origLang,
            String origLabel,
            String candidateDubRelativePath,
            LocalSourceFileFingerprint dubFp,
            String dubLang,
            String dubLabel,
            boolean archiveSuperseded,
            boolean updateDuration,
            String principalId,
            UUID preallocatedPackagingJobIdOrNull
    ) {
        for (int attempt = 1; attempt <= MAX_LOCK_DISCOVERY_RETRIES; attempt++) {
            // B3.5: Discover baseLiveVideoId strictly OUTSIDE REQUIRES_NEW
            UUID discoveredBaseVideoId = inReadOnlyTx(() -> entryRepository.findVideoMediaAssetIdById(entryId).orElse(null));
            if (discoveredBaseVideoId == null) {
                throw new ScreenVideoReplacementConflictException(
                        "SCREEN_ENTRY_NO_ACTIVE_VIDEO",
                        "Tập phim chưa có video đang phát để thực hiện thay thế có kiểm soát."
                );
            }
            try {
                ScreenEntryVideoReplacement reserved = inRequiresNewTx(() -> {
                    // T1: Lock base-live MediaAsset FIRST (B3.5)
                    int baseLiveVersion = mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(discoveredBaseVideoId);

                    // T3: Lock ScreenTitle in share mode
                    ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId)
                            .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
                    if (titleStatus != ScreenPublicationStatus.PUBLISHED) {
                        throw new ScreenVideoReplacementConflictException(
                                "SCREEN_TITLE_NOT_PUBLISHED",
                                "Chỉ có thể tạo bản thay thế video cho tựa phim đang xuất bản (PUBLISHED)."
                        );
                    }

                    // T4: Lock ScreenEntry FOR UPDATE & verify base video matches discovered T1 lock
                    ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                            .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
                    if (!entry.getTitleId().equals(titleId)) {
                        throw new ScreenEntryNotFoundException(entryId);
                    }
                    if (entry.getStatus() != ScreenPublicationStatus.PUBLISHED) {
                        throw new ScreenVideoReplacementConflictException(
                                "SCREEN_ENTRY_NOT_PUBLISHED",
                                "Chỉ có thể tạo bản thay thế video cho tập phim đang xuất bản (PUBLISHED)."
                        );
                    }
                    if (!discoveredBaseVideoId.equals(entry.getVideoMediaAssetId())) {
                        throw new BaseVideoDiscoveryDriftException();
                    }

                    // T5: Validate supersedes target if provided & compute monotonic generation
                    if (supersedesReplacementId != null) {
                        ScreenEntryVideoReplacement prior = replacementRepository.findByIdForUpdate(supersedesReplacementId)
                                .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(supersedesReplacementId));
                        if (!prior.getScreenEntryId().equals(entryId) || !prior.getStatus().isTerminal()) {
                            throw new ScreenVideoReplacementConflictException(
                                    "INVALID_SUPERSEDES_TARGET",
                                    "Bản thay thế cũ không thuộc tập phim này hoặc chưa kết thúc."
                            );
                        }
                    }

                    long nextGeneration = replacementRepository.findMaxCandidateGenerationByScreenEntryId(entryId) + 1L;
                    Instant now = clockPort.now();

                    UUID replacementId = UUID.randomUUID();
                    UUID candVideoId = UUID.randomUUID();
                    UUID candOrigAudioId = UUID.randomUUID();
                    UUID candDubAudioId = candidateDubRelativePath != null ? UUID.randomUUID() : null;
                    UUID preallocatedJobId = preallocatedPackagingJobIdOrNull != null
                            ? preallocatedPackagingJobIdOrNull
                            : UUID.randomUUID();

                    ScreenEntryVideoReplacement staged = ScreenEntryVideoReplacement.stageNew(
                            replacementId,
                            entryId,
                            idempotencyKey,
                            semanticFingerprint,
                            supersedesReplacementId,
                            nextGeneration,
                            ownerId,
                            now.plus(preparationLeaseTtl),
                            discoveredBaseVideoId,
                            baseLiveVersion,
                            candVideoId,
                            candidateVideoRelativePath,
                            videoFp.sizeBytes(),
                            videoFp.lastModifiedAt() != null ? videoFp.lastModifiedAt().toEpochMilli() : 0L,
                            ScreenEntryVideoReplacement.extractSubmsNanos(videoFp.lastModifiedAt()),
                            videoFp.fileKeySignature(),
                            probedDurationSeconds,
                            canonicalRequestedRenditions,
                            candOrigAudioId,
                            origLang,
                            origLabel,
                            candDubAudioId,
                            candidateDubRelativePath,
                            dubFp != null ? dubFp.sizeBytes() : null,
                            dubFp != null && dubFp.lastModifiedAt() != null ? dubFp.lastModifiedAt().toEpochMilli() : null,
                            dubFp != null ? ScreenEntryVideoReplacement.extractSubmsNanos(dubFp.lastModifiedAt()) : null,
                            dubFp != null ? dubFp.fileKeySignature() : null,
                            dubLang,
                            dubLabel,
                            archiveSuperseded,
                            updateDuration,
                            preallocatedJobId,
                            principalId,
                            now
                    );
                    return replacementRepository.save(staged);
                });
                return new ReservationOutcome(reserved, true, false);
            } catch (BaseVideoDiscoveryDriftException drift) {
                if (attempt == MAX_LOCK_DISCOVERY_RETRIES) {
                    throw new ScreenVideoReplacementConflictException(
                            "BASE_LIVE_VIDEO_CHANGED",
                            "Video đang phát của tập phim thay đổi đồng thời khi giữ chỗ. Vui lòng thử lại."
                    );
                }
            } catch (ScreenVideoReplacementDuplicateKeyException dupEx) {
                // Strictly OUTSIDE the rolled-back TX 1: inspect in fresh read-only TX!
                Optional<ScreenEntryVideoReplacement> byKeyOpt = inReadOnlyTx(() ->
                        replacementRepository.findByScreenEntryIdAndIdempotencyKey(entryId, idempotencyKey)
                );
                if (byKeyOpt.isPresent()) {
                    ReplacementOperationResult existingRes = handleExistingIdempotentReservation(
                            titleId, entryId, byKeyOpt.get(), semanticFingerprint, true
                    );
                    return new ReservationOutcome(
                            inReadOnlyTx(() -> replacementRepository.findById(existingRes.replacement().replacementId()).orElseThrow()),
                            false,
                            existingRes.inProgressAccepted()
                    );
                }
                throw new ScreenVideoReplacementConflictException(
                        "ACTIVE_REPLACEMENT_ALREADY_EXISTS",
                        "Tập phim đang có một bản thay thế video hoạt động. Hãy hoàn tất hoặc hủy bản hiện tại trước khi tạo bản mới.",
                        dupEx
                );
            }
        }
        throw new IllegalStateException("Reservation retry loop exhausted.");
    }

    private ReplacementOperationResult handleExistingIdempotentReservation(
            UUID titleId,
            UUID entryId,
            ScreenEntryVideoReplacement existing,
            String semanticFingerprint,
            boolean fromDuplicateRace
    ) {
        if (!existing.getRequestSemanticFingerprintSha256().equals(semanticFingerprint)) {
            throw new ScreenVideoReplacementConflictException(
                    "IDEMPOTENCY_KEY_SEMANTIC_CONFLICT",
                    "Khóa idempotency đã được sử dụng cho một yêu cầu thay thế video khác."
            );
        }
        Instant now = clockPort.now();
        if (existing.getStatus() == ScreenVideoReplacementStatus.STAGED) {
            if (existing.isPreparationLeaseActiveAt(now)) {
                return buildOperationResult(titleId, existing, true);
            }
            if (!fromDuplicateRace) {
                return recoverReplacement(titleId, entryId, existing.getId());
            }
            return buildOperationResult(titleId, existing, true);
        }
        return buildOperationResult(titleId, existing, false);
    }

    private ReplacementOperationResult executePreparationAndEnqueue(
            UUID titleId,
            ScreenEntryVideoReplacement staged,
            String ownerId,
            long preparationAttempt,
            LocalSourceFileFingerprint videoFp,
            LocalSourceFileFingerprint dubFp
    ) {
        return executePreparationAndEnqueue(
                titleId, staged, ownerId, preparationAttempt, videoFp, dubFp, null
        );
    }

    private ReplacementOperationResult executePreparationAndEnqueue(
            UUID titleId,
            ScreenEntryVideoReplacement staged,
            String ownerId,
            long preparationAttempt,
            LocalSourceFileFingerprint videoFp,
            LocalSourceFileFingerprint dubFp,
            String requestedEncodingProfileOrNull
    ) {
        UUID replacementId = staged.getId();
        RegisteredLocalVideoAndEmbeddedAudioView registeredVideoBundle;
        RegisteredLocalMediaView registeredDub = null;
        PreparationLeaseRenewer leaseRenewer = new PreparationLeaseRenewer(
                replacementId, ownerId, preparationAttempt, staged.getUpdatedAt()
        );

        try {
            // Phase 2: Single-pass SHA-256 + idempotent preallocated-ID Media registration strictly OUTSIDE DB TX.
            // Bounded lease heartbeat renews the durable preparation lease in short REQUIRES_NEW TXs when needed
            // and aborts immediately if the replacement was cancelled or taken over.
            registeredVideoBundle = localFirstSourcePort.registerReplacementVideoAndOriginalAudioIdempotent(
                    replacementId,
                    staged.getCandidateVideoMediaAssetId(),
                    staged.getCandidateOriginalAudioMediaAssetId(),
                    staged.getCandidateVideoRelativePath(),
                    videoFp,
                    leaseRenewer
            );
            if (registeredVideoBundle == null
                    || registeredVideoBundle.video() == null
                    || registeredVideoBundle.embeddedAudio() == null) {
                throw new ScreenVideoReplacementConflictException(
                        "CANDIDATE_REGISTRATION_INCOMPLETE",
                        "Đăng ký tài sản video và âm thanh gốc thay thế không đầy đủ."
                );
            }

            if (staged.hasOptionalDub()) {
                leaseRenewer.run();
                // Re-validate optional dub against authoritative verifiedProbe duration before dub registration
                Double verifiedDuration = registeredVideoBundle.verifiedProbe() != null
                        && Double.isFinite(registeredVideoBundle.verifiedProbe().durationSeconds())
                        && registeredVideoBundle.verifiedProbe().durationSeconds() > 0.0
                        ? registeredVideoBundle.verifiedProbe().durationSeconds()
                        : null;
                localFirstSourcePort.probeLocalAudio(staged.getCandidateDubbedAudioRelativePath(), verifiedDuration);
                registeredDub = localFirstSourcePort.registerReplacementDubAudioIdempotent(
                        replacementId,
                        staged.getCandidateDubbedAudioMediaAssetId(),
                        staged.getCandidateDubbedAudioRelativePath(),
                        dubFp,
                        leaseRenewer
                );
            }
        } catch (RuntimeException regEx) {
            if (regEx instanceof ScreenVideoReplacementConflictException conflict
                    && "STALE_PREPARATION_OWNER".equals(conflict.getErrorCode())) {
                throw regEx;
            }
            String failureCode = regEx instanceof ScreenVideoReplacementConflictException conflict
                    ? conflict.getErrorCode()
                    : "CANDIDATE_SOURCE_CHANGED_OR_INVALID";
            String failureReason = regEx.getMessage() != null ? regEx.getMessage() : regEx.getClass().getSimpleName();
            failStagedByOwnerQuietly(replacementId, ownerId, preparationAttempt, failureCode, failureReason);
            throw regEx;
        }

        // Phase 3A (TX 2): Lock T1 {baseLiveVideo, candVideo, candOrigAudio, opt candDub} in canonical UUID ASC -> T3 -> T4 -> T5
        final RegisteredLocalVideoAndEmbeddedAudioView finalVideoBundle = registeredVideoBundle;
        final RegisteredLocalMediaView finalDub = registeredDub;
        ScreenEntryVideoReplacement bound = inRequiresNewTx(() -> {
            // Canonical T1 MediaAsset locking (B3.5)
            List<AssetLockTarget> lockTargets = new ArrayList<>();
            lockTargets.add(new AssetLockTarget(staged.getBaseLiveVideoMediaAssetId(), true));
            lockTargets.add(new AssetLockTarget(staged.getCandidateVideoMediaAssetId(), true));
            lockTargets.add(new AssetLockTarget(staged.getCandidateOriginalAudioMediaAssetId(), false));
            if (staged.hasOptionalDub()) {
                lockTargets.add(new AssetLockTarget(staged.getCandidateDubbedAudioMediaAssetId(), false));
            }
            lockTargets.sort(Comparator.comparing(t -> t.assetId().toString()));

            Map<UUID, Integer> lockedVersions = new HashMap<>();
            for (AssetLockTarget t : lockTargets) {
                int ver = t.isVideo()
                        ? mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(t.assetId())
                        : mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(t.assetId());
                lockedVersions.put(t.assetId(), ver);
            }

            ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId)
                    .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
            ScreenEntry entry = entryRepository.findByIdForUpdate(staged.getScreenEntryId())
                    .orElseThrow(() -> new ScreenEntryNotFoundException(staged.getScreenEntryId()));
            ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(replacementId)
                    .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(replacementId));

            // If cancelled during hashing/registration, abort cleanly without enqueuing!
            if (locked.getStatus() != ScreenVideoReplacementStatus.STAGED) {
                return locked;
            }
            Instant now = clockPort.now();
            // Fence stale OR expired preparation owner (R4)
            if (!locked.isActiveOwnerAt(ownerId, preparationAttempt, now)) {
                throw new ScreenVideoReplacementConflictException(
                        "STALE_PREPARATION_OWNER",
                        "Phiên chuẩn bị bản thay thế đã hết hạn hoặc mất quyền sở hữu giữ chỗ."
                );
            }

            if (titleStatus != ScreenPublicationStatus.PUBLISHED || entry.getStatus() != ScreenPublicationStatus.PUBLISHED) {
                locked.markCancelled(null, "PARENT_NOT_PUBLISHED", "Tựa phim hoặc tập phim không còn ở trạng thái đã xuất bản.", now);
                return replacementRepository.save(locked);
            }
            int currentBaseVersion = lockedVersions.get(staged.getBaseLiveVideoMediaAssetId());
            if (!locked.getBaseLiveVideoMediaAssetId().equals(entry.getVideoMediaAssetId())
                    || currentBaseVersion != locked.getBaseLiveVideoVersionNumber()) {
                locked.markSuperseded("BASE_LIVE_VIDEO_CHANGED", "Video đang phát của tập phim đã thay đổi trong quá trình chuẩn bị.", now);
                return replacementRepository.save(locked);
            }

            // R3: Authoritatively verify locked T1 current versions match the exact registered candidate versions before binding
            int lockedCandVideoVersion = lockedVersions.get(staged.getCandidateVideoMediaAssetId());
            if (lockedCandVideoVersion != finalVideoBundle.video().versionNumber()) {
                throw new ScreenVideoReplacementConflictException(
                        "CANDIDATE_VIDEO_VERSION_MISMATCH",
                        "Phiên bản tài sản video thay thế đã thay đổi bất thường (kỳ vọng v"
                                + finalVideoBundle.video().versionNumber() + ", thực tế v" + lockedCandVideoVersion + ")."
                );
            }
            int lockedCandOrigAudioVersion = lockedVersions.get(staged.getCandidateOriginalAudioMediaAssetId());
            if (lockedCandOrigAudioVersion != finalVideoBundle.embeddedAudio().versionNumber()) {
                throw new ScreenVideoReplacementConflictException(
                        "CANDIDATE_ORIGINAL_AUDIO_VERSION_MISMATCH",
                        "Phiên bản tài sản âm thanh gốc thay thế đã thay đổi bất thường (kỳ vọng v"
                                + finalVideoBundle.embeddedAudio().versionNumber() + ", thực tế v" + lockedCandOrigAudioVersion + ")."
                );
            }
            if (staged.hasOptionalDub()) {
                if (finalDub == null) {
                    throw new ScreenVideoReplacementConflictException(
                            "CANDIDATE_REGISTRATION_INCOMPLETE",
                            "Đăng ký tài sản lồng tiếng thay thế không đầy đủ."
                    );
                }
                int lockedCandDubVersion = lockedVersions.get(staged.getCandidateDubbedAudioMediaAssetId());
                if (lockedCandDubVersion != finalDub.versionNumber()) {
                    throw new ScreenVideoReplacementConflictException(
                            "CANDIDATE_DUB_AUDIO_VERSION_MISMATCH",
                            "Phiên bản tài sản lồng tiếng thay thế đã thay đổi bất thường (kỳ vọng v"
                                    + finalDub.versionNumber() + ", thực tế v" + lockedCandDubVersion + ")."
                    );
                }
            }

            Long verifiedDuration = finalVideoBundle.verifiedProbe() != null
                    ? toPositiveRoundedSeconds(finalVideoBundle.verifiedProbe().durationSeconds())
                    : locked.getCandidateVideoDurationSeconds();

            locked.bindCandidatesAndStartPackaging(
                    ownerId,
                    preparationAttempt,
                    finalVideoBundle.video().versionNumber(),
                    finalVideoBundle.video().contentHash(),
                    verifiedDuration,
                    finalVideoBundle.embeddedAudio().versionNumber(),
                    finalDub != null ? finalDub.versionNumber() : null,
                    finalDub != null ? finalDub.contentHash() : null,
                    now
            );
            return replacementRepository.save(locked);
        });

        if (bound.getStatus() != ScreenVideoReplacementStatus.PACKAGING) {
            return buildOperationResult(titleId, bound, false);
        }

        // Phase 3B (TX 3 -> TX 4): Durable preallocated-job-ID enqueue & association write-back
        return reconcilePackagingJobAndStatus(titleId, bound, requestedEncodingProfileOrNull);
    }

    private ReplacementOperationResult reconcilePackagingJobAndStatus(
            UUID titleId,
            ScreenEntryVideoReplacement bound
    ) {
        return reconcilePackagingJobAndStatus(titleId, bound, null);
    }

    private ReplacementOperationResult reconcilePackagingJobAndStatus(
            UUID titleId,
            ScreenEntryVideoReplacement bound,
            String requestedEncodingProfileOrNull
    ) {
        // Re-check status before enqueue so a cancel between TX 2 and TX 3 avoids creating unnecessary jobs
        ScreenEntryVideoReplacement freshBeforeEnqueue = inReadOnlyTx(() ->
                replacementRepository.findById(bound.getId()).orElse(bound)
        );
        if (freshBeforeEnqueue.getStatus() != ScreenVideoReplacementStatus.PACKAGING) {
            return buildOperationResult(titleId, freshBeforeEnqueue, false);
        }

        // TX 3: Durable preallocated-job-ID creation / terminal-job reconciliation (T1 -> T2 -> T5 fence; zero T5->T2 cycle)
        List<AudioTrackPackagingExpectation> expectations = buildCandidateAudioExpectations(freshBeforeEnqueue);
        HybridPackagingRequestOutcomeView enqueueOutcome;
        try {
            List<String> requestedRenditions = freshBeforeEnqueue.getRequestedRenditionsList();
            if (requestedEncodingProfileOrNull != null) {
                enqueueOutcome = hybridPackagingPort.requestHybridPackagingWithJobId(
                        freshBeforeEnqueue.getPackagingJobId(),
                        freshBeforeEnqueue.getCandidateVideoMediaAssetId(),
                        expectations,
                        requestedRenditions,
                        requestedEncodingProfileOrNull
                );
            } else {
                enqueueOutcome = requestedRenditions != null
                        ? hybridPackagingPort.requestHybridPackagingWithJobId(
                                freshBeforeEnqueue.getPackagingJobId(),
                                freshBeforeEnqueue.getCandidateVideoMediaAssetId(),
                                expectations,
                                requestedRenditions
                        )
                        : hybridPackagingPort.requestHybridPackagingWithJobId(
                                freshBeforeEnqueue.getPackagingJobId(),
                                freshBeforeEnqueue.getCandidateVideoMediaAssetId(),
                                expectations
                        );
            }
        } catch (ScreenHybridPackagingConflictException ex) {
            if (ex.isCandidateFenced()) {
                ScreenEntryVideoReplacement latest = inReadOnlyTx(() ->
                        replacementRepository.findById(freshBeforeEnqueue.getId()).orElse(freshBeforeEnqueue)
                );
                if (latest.getStatus() != ScreenVideoReplacementStatus.PACKAGING) {
                    return buildOperationResult(titleId, latest, false);
                }
            }
            throw ex;
        }

        // TX 4: Mark packagingJobCreatedAt and reconcile if the job had ALREADY finished terminally
        // Strict lock order: T3(S) -> T4(S) -> T5(X) -> T7(S)
        ScreenEntryVideoReplacement updated = inRequiresNewTx(() -> {
            ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId).orElse(null);
            ScreenEntry entry = entryRepository.findByIdForShare(freshBeforeEnqueue.getScreenEntryId()).orElse(null);
            ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(freshBeforeEnqueue.getId())
                    .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(freshBeforeEnqueue.getId()));
            if (locked.getStatus() != ScreenVideoReplacementStatus.PACKAGING) {
                return locked;
            }
            Instant now = clockPort.now();
            locked.markPackagingJobCreated(now, now);

            if (titleStatus == ScreenPublicationStatus.ARCHIVED
                    || entry == null
                    || !entry.getTitleId().equals(titleId)
                    || entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                locked.markCancelled(null, "PARENT_ARCHIVED", "Tựa phim hoặc tập phim đã được lưu trữ.", now);
                return replacementRepository.save(locked);
            }
            if (!locked.getBaseLiveVideoMediaAssetId().equals(entry.getVideoMediaAssetId())) {
                locked.markSuperseded("BASE_LIVE_VIDEO_CHANGED", "Video đang phát của tập phim đã thay đổi.", now);
                return replacementRepository.save(locked);
            }

            String jobStatus = enqueueOutcome.jobStatus();
            if ("FAILED".equals(jobStatus)) {
                String err = enqueueOutcome.status() != null && enqueueOutcome.status().latestJobLastError() != null
                        ? enqueueOutcome.status().latestJobLastError()
                        : "Tác vụ đóng gói Hybrid HLS đã thất bại.";
                locked.markFailed("PACKAGING_JOB_FAILED", err, now);
            } else if ("CANCELLED".equals(jobStatus)) {
                locked.markCancelled(null, "PACKAGING_JOB_CANCELLED", "Tác vụ đóng gói Hybrid HLS đã bị hủy.", now);
            } else if ("SUCCEEDED".equals(jobStatus)
                    && titleStatus == ScreenPublicationStatus.PUBLISHED
                    && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                    && locked.getPackagingJobId().equals(enqueueOutcome.jobId())
                    && locked.getCandidateVideoVersionNumber() != null
                    && locked.getCandidateVideoVersionNumber().equals(enqueueOutcome.videoSourceVersionNumber())) {
                HybridPackagingStatusView lockedStatus = hybridPackagingPort.getHybridPackagingStatusForShare(
                        locked.getCandidateVideoMediaAssetId(),
                        expectations
                );
                if (isCandidatePublicReady(locked, lockedStatus)) {
                    ScreenVideoReplacementOptionalDubStatus dubStatus = !locked.hasOptionalDub()
                            ? ScreenVideoReplacementOptionalDubStatus.NONE
                            : (isCandidateDubReady(locked, lockedStatus)
                                    ? ScreenVideoReplacementOptionalDubStatus.READY
                                    : ScreenVideoReplacementOptionalDubStatus.FAILED);
                    String dubErr = dubStatus == ScreenVideoReplacementOptionalDubStatus.FAILED
                            ? "Lồng tiếng tùy chọn không đạt trạng thái sẵn sàng sau khi đóng gói hoàn tất."
                            : null;
                    locked.markReadyForCutover(dubStatus, dubErr, now);
                }
            }
            return replacementRepository.save(locked);
        });

        return buildOperationResult(titleId, updated, false);
    }

    private CutoverDiscovery discoverCutoverLockSet(UUID titleId, UUID entryId, UUID replacementId) {
        ScreenEntryVideoReplacement replacement = requireOwnedReplacement(titleId, entryId, replacementId);
        if (replacement.getStatus() != ScreenVideoReplacementStatus.READY_FOR_CUTOVER) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_NOT_READY",
                    "Bản thay thế chưa ở trạng thái sẵn sàng chuyển đổi (hiện tại: " + replacement.getStatus() + ")."
            );
        }
        boolean baseIsLocalFirst = mediaVisibilityPort.isLocalFirstHlsOnlyVideo(replacement.getBaseLiveVideoMediaAssetId());
        List<UUID> otherTitleIds = List.of();
        List<UUID> otherEntryIds = List.of();
        if (!baseIsLocalFirst) {
            List<EntryTitleBinding> bindings = entryRepository.findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(
                    replacement.getBaseLiveVideoMediaAssetId(), entryId
            );
            if (bindings != null && !bindings.isEmpty()) {
                Set<UUID> titleSet = new LinkedHashSet<>();
                Set<UUID> entrySet = new LinkedHashSet<>();
                for (EntryTitleBinding binding : bindings) {
                    if (binding != null) {
                        entrySet.add(binding.entryId());
                        if (!titleId.equals(binding.titleId())) {
                            titleSet.add(binding.titleId());
                        }
                    }
                }
                otherTitleIds = List.copyOf(titleSet);
                otherEntryIds = List.copyOf(entrySet);
            }
        }
        return new CutoverDiscovery(
                replacement.getBaseLiveVideoMediaAssetId(),
                replacement.getCandidateVideoMediaAssetId(),
                replacement.getCandidateOriginalAudioMediaAssetId(),
                replacement.getCandidateDubbedAudioMediaAssetId(),
                baseIsLocalFirst,
                otherTitleIds,
                otherEntryIds
        );
    }

    private ScreenEntryVideoReplacement executeAtomicCutoverInTx(
            CommitVideoReplacementCutoverCommand command,
            CutoverDiscovery discovery
    ) {
        UUID titleId = command.titleId();
        UUID entryId = command.entryId();
        UUID replacementId = command.replacementId();

        // STEP 1 (T1): Lock complete MediaAsset set in canonical CHAR(36) UUID string ASC order
        List<AssetLockTarget> assetTargets = new ArrayList<>();
        assetTargets.add(new AssetLockTarget(discovery.baseLiveVideoAssetId(), true));
        assetTargets.add(new AssetLockTarget(discovery.candidateVideoAssetId(), true));
        assetTargets.add(new AssetLockTarget(discovery.candidateOriginalAudioAssetId(), false));
        if (discovery.candidateDubbedAudioAssetId() != null) {
            assetTargets.add(new AssetLockTarget(discovery.candidateDubbedAudioAssetId(), false));
        }
        assetTargets.sort(Comparator.comparing(t -> t.assetId().toString()));

        Map<UUID, Integer> lockedAssetVersions = new HashMap<>();
        for (AssetLockTarget target : assetTargets) {
            int ver = target.isVideo()
                    ? mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(target.assetId())
                    : mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(target.assetId());
            lockedAssetVersions.put(target.assetId(), ver);
        }

        // STEP 2 (T3): Lock current ScreenTitle (FOR UPDATE) + any discovered other titles sharing cloud-MP4 base video
        // (LOCK IN SHARE MODE) in canonical CHAR(36) UUID string ASC order!
        Set<UUID> titleIdsToLock = new LinkedHashSet<>();
        titleIdsToLock.add(titleId);
        titleIdsToLock.addAll(discovery.otherPublishedTitleIds());
        List<UUID> sortedTitleIds = titleIdsToLock.stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();

        ScreenTitle currentTitle = null;
        Map<UUID, ScreenPublicationStatus> lockedOtherTitleStatuses = new HashMap<>();
        for (UUID tid : sortedTitleIds) {
            if (tid.equals(titleId)) {
                currentTitle = titleRepository.findByIdForUpdate(titleId)
                        .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
            } else {
                titleRepository.findStatusByIdForShare(tid)
                        .ifPresent(st -> lockedOtherTitleStatuses.put(tid, st));
            }
        }
        if (currentTitle == null || currentTitle.getStatus() != ScreenPublicationStatus.PUBLISHED) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_TITLE_NOT_PUBLISHED",
                    "Tựa phim không ở trạng thái PUBLISHED — không thể chuyển đổi video."
            );
        }

        // STEP 3 (T4): Lock {entryId} U discoveredOtherPublishedEntryIds in canonical CHAR(36) UUID ASC order
        // (FOR UPDATE for target entryId, LOCK IN SHARE MODE for other entries — zero out-of-order T4 locks!).
        Set<UUID> entryIdsToLock = new LinkedHashSet<>();
        entryIdsToLock.add(entryId);
        entryIdsToLock.addAll(discovery.otherPublishedEntryIds());
        List<UUID> sortedEntryIds = entryIdsToLock.stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();

        ScreenEntry entry = null;
        Map<UUID, ScreenEntry> lockedOtherEntries = new HashMap<>();
        for (UUID eid : sortedEntryIds) {
            if (eid.equals(entryId)) {
                entry = entryRepository.findByIdForUpdate(entryId)
                        .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
            } else {
                entryRepository.findByIdForShare(eid)
                        .ifPresent(other -> lockedOtherEntries.put(eid, other));
            }
        }
        if (entry == null || !entry.getTitleId().equals(titleId)) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        if (entry.getStatus() != ScreenPublicationStatus.PUBLISHED) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_ENTRY_NOT_PUBLISHED",
                    "Tập phim không ở trạng thái PUBLISHED — không thể chuyển đổi video."
            );
        }
        if (!discovery.baseLiveVideoAssetId().equals(entry.getVideoMediaAssetId())) {
            throw new ScreenVideoReplacementConflictException(
                    "BASE_LIVE_VIDEO_CHANGED",
                    "Video đang phát của tập phim đã thay đổi so với bản gốc khi tạo bản thay thế."
            );
        }

        boolean baseHasOtherPublishedRef = false;
        if (!discovery.baseIsLocalFirst()) {
            // Post-T1 non-locking authoritative drift check: because Steps 1-3 executed ONLY locking reads,
            // this SELECT establishes the InnoDB REPEATABLE READ snapshot strictly AFTER T1 FOR UPDATE on
            // baseLiveVideoAssetId was acquired, so any newly committed published reference is visible!
            List<EntryTitleBinding> currentOtherPublished =
                    entryRepository.findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(
                            discovery.baseLiveVideoAssetId(),
                            entryId
                    );
            for (EntryTitleBinding binding : currentOtherPublished) {
                if (binding == null) {
                    continue;
                }
                if (!lockedOtherEntries.containsKey(binding.entryId())) {
                    throw new CutoverLockSetDriftException();
                }
                if (!titleId.equals(binding.titleId())
                        && !lockedOtherTitleStatuses.containsKey(binding.titleId())) {
                    throw new CutoverLockSetDriftException();
                }
            }
            for (ScreenEntry otherEntry : lockedOtherEntries.values()) {
                if (otherEntry.getStatus() != ScreenPublicationStatus.PUBLISHED
                        || !discovery.baseLiveVideoAssetId().equals(otherEntry.getVideoMediaAssetId())) {
                    continue;
                }
                UUID otherTitleId = otherEntry.getTitleId();
                if (otherTitleId.equals(titleId)) {
                    baseHasOtherPublishedRef = true;
                    continue;
                }
                if (!lockedOtherTitleStatuses.containsKey(otherTitleId)) {
                    throw new CutoverLockSetDriftException();
                }
                if (lockedOtherTitleStatuses.get(otherTitleId) == ScreenPublicationStatus.PUBLISHED) {
                    baseHasOtherPublishedRef = true;
                }
            }
        }

        // STEP 4 (T5): Lock replacement row FOR UPDATE & revalidate generation, version, base version,
        // exact candidate asset versions (R3), and dub terminal state
        ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(replacementId)
                .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(replacementId));
        if (!locked.getScreenEntryId().equals(entryId)) {
            throw new ScreenVideoReplacementNotFoundException(replacementId);
        }
        if (locked.getStatus() != ScreenVideoReplacementStatus.READY_FOR_CUTOVER) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_NOT_READY",
                    "Bản thay thế không ở trạng thái READY_FOR_CUTOVER (hiện tại: " + locked.getStatus() + ")."
            );
        }
        if (command.expectedGeneration() != null && locked.getCandidateGeneration() != command.expectedGeneration()) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_GENERATION_MISMATCH",
                    "Thế hệ bản thay thế không khớp (kỳ vọng " + command.expectedGeneration()
                            + ", thực tế " + locked.getCandidateGeneration() + ")."
            );
        }
        if (command.expectedPersistenceVersion() != null && locked.getPersistenceVersion() != command.expectedPersistenceVersion()) {
            throw new ScreenVideoReplacementConflictException(
                    "SCREEN_VIDEO_REPLACEMENT_VERSION_CONFLICT",
                    "Phiên bản bản thay thế đã thay đổi. Vui lòng tải lại trước khi xác nhận chuyển đổi."
            );
        }
        int lockedBaseVersion = lockedAssetVersions.get(discovery.baseLiveVideoAssetId());
        if (lockedBaseVersion != locked.getBaseLiveVideoVersionNumber()) {
            throw new ScreenVideoReplacementConflictException(
                    "BASE_LIVE_VIDEO_VERSION_CHANGED",
                    "Phiên bản video đang phát đã thay đổi so với lúc tạo bản thay thế."
            );
        }
        int lockedCandidateVideoVersion = lockedAssetVersions.get(locked.getCandidateVideoMediaAssetId());
        if (locked.getCandidateVideoVersionNumber() == null
                || lockedCandidateVideoVersion != locked.getCandidateVideoVersionNumber()) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_VIDEO_VERSION_MISMATCH",
                    "Phiên bản tài sản video thay thế không khớp bản đã đóng gói (kỳ vọng v"
                            + locked.getCandidateVideoVersionNumber() + ", thực tế v" + lockedCandidateVideoVersion + ")."
            );
        }
        int lockedCandidateOrigAudioVersion = lockedAssetVersions.get(locked.getCandidateOriginalAudioMediaAssetId());
        if (locked.getCandidateOriginalAudioVersionNumber() == null
                || lockedCandidateOrigAudioVersion != locked.getCandidateOriginalAudioVersionNumber()) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_ORIGINAL_AUDIO_VERSION_MISMATCH",
                    "Phiên bản âm thanh gốc thay thế không khớp bản đã đóng gói (kỳ vọng v"
                            + locked.getCandidateOriginalAudioVersionNumber() + ", thực tế v" + lockedCandidateOrigAudioVersion + ")."
            );
        }
        if (locked.hasOptionalDub() && locked.getOptionalDubStatus() == ScreenVideoReplacementOptionalDubStatus.READY) {
            Integer lockedCandidateDubVersion = lockedAssetVersions.get(locked.getCandidateDubbedAudioMediaAssetId());
            if (locked.getCandidateDubbedAudioVersionNumber() == null
                    || lockedCandidateDubVersion == null
                    || !lockedCandidateDubVersion.equals(locked.getCandidateDubbedAudioVersionNumber())) {
                throw new ScreenVideoReplacementConflictException(
                        "CANDIDATE_DUB_AUDIO_VERSION_MISMATCH",
                        "Phiên bản lồng tiếng tùy chọn không khớp bản đã đóng gói (kỳ vọng v"
                                + locked.getCandidateDubbedAudioVersionNumber() + ", thực tế v" + lockedCandidateDubVersion + ")."
                );
            }
        }
        if (!locked.getOptionalDubStatus().isTerminal()) {
            throw new ScreenVideoReplacementConflictException(
                    "OPTIONAL_DUB_STILL_PENDING",
                    "Bản lồng tiếng tùy chọn vẫn đang xử lý (PENDING); không thể xác nhận chuyển đổi."
            );
        }

        // STEP 5 (T6): Lock existing ScreenEntryAudioTracks in id ASC order
        List<ScreenEntryAudioTrack> existingTracks = audioTrackRepository.findByScreenEntryIdOrderByIdAscForUpdate(entryId);

        // STEP 6 (T7): Authoritatively re-verify READY VIDEO_ONLY + mandatory READY PUBLIC AUDIO_ONLY
        // + optional READY PRIVATE dub (if optionalDubStatus == READY) via locking current-read!
        List<AudioTrackPackagingExpectation> expectations = buildCandidateAudioExpectations(locked);
        HybridPackagingStatusView currentStatus = hybridPackagingPort.getHybridPackagingStatusForShare(
                locked.getCandidateVideoMediaAssetId(),
                expectations
        );
        if (!isCandidatePublicReady(locked, currentStatus)) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_PUBLIC_HLS_NOT_READY",
                    "Bản thay thế không đủ điều kiện phát công khai (thiếu gói VIDEO_ONLY READY hoặc âm thanh gốc PUBLIC READY tương thích)."
            );
        }
        if (locked.getOptionalDubStatus() == ScreenVideoReplacementOptionalDubStatus.READY
                && !isCandidateDubReady(locked, currentStatus)) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_OPTIONAL_DUB_NOT_READY",
                    "Gói lồng tiếng tùy chọn không còn ở trạng thái READY tương thích với video mới."
            );
        }

        // STEP 7: Apply atomic mutations (ZERO new locks acquired below!)
        Instant now = clockPort.now();

        // 7A: Archive ONLY tracks with explicit authoritative embedded provenance matching exact
        // (baseLiveVideoMediaAssetId, baseLiveVideoVersionNumber) (CP04-B B6) + demote conflicting defaults.
        // Calling audioTrackRepository.save(...) flushes immediately (saveAndFlush) BEFORE inserting
        // the new default PUBLIC track so uq_screen_audio_track_one_default_public never collides!
        int nextDisplayOrder = 1;
        for (ScreenEntryAudioTrack track : existingTracks) {
            if (track.getDisplayOrder() >= nextDisplayOrder) {
                nextDisplayOrder = track.getDisplayOrder() + 1;
            }
            if (track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
                continue;
            }
            if (locked.isArchiveSupersededOriginalAudio()
                    && track.getTrackKind() == ScreenTrackKind.ORIGINAL
                    && track.isEmbeddedExtractionOf(
                            locked.getBaseLiveVideoMediaAssetId(),
                            locked.getBaseLiveVideoVersionNumber())) {
                track.archive(now);
                audioTrackRepository.save(track);
            } else if (track.isDefault()) {
                track.updatePresentation(track.getDisplayLabel(), false, track.getDisplayOrder(), now);
                audioTrackRepository.save(track);
            }
        }

        // 7B: Insert & publish mandatory new default PUBLIC ORIGINAL audio with explicit provenance
        int candVideoVersion = lockedAssetVersions.get(locked.getCandidateVideoMediaAssetId());
        ScreenEntryAudioTrack newOriginalTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(),
                entryId,
                locked.getCandidateOriginalAudioMediaAssetId(),
                ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION,
                locked.getCandidateVideoMediaAssetId(),
                candVideoVersion,
                locked.getCandidateOriginalAudioLanguage(),
                locked.getCandidateOriginalAudioLabel(),
                ScreenTrackAccessMode.PUBLIC,
                true,
                0,
                now
        );
        newOriginalTrack.publish(now);
        audioTrackRepository.save(newOriginalTrack);

        // 7C: Attach eligible optional READY PRIVATE dub (without activating private playback)
        if (locked.hasOptionalDub() && locked.getOptionalDubStatus() == ScreenVideoReplacementOptionalDubStatus.READY) {
            ScreenEntryAudioTrack newDubTrack = ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(),
                    entryId,
                    locked.getCandidateDubbedAudioMediaAssetId(),
                    ScreenTrackKind.DUBBED,
                    ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL,
                    null,
                    null,
                    locked.getCandidateDubbedAudioLanguage(),
                    locked.getCandidateDubbedAudioLabel(),
                    ScreenTrackAccessMode.PRIVATE,
                    false,
                    nextDisplayOrder,
                    now
            );
            newDubTrack.publish(now);
            audioTrackRepository.save(newDubTrack);
        }

        // 7D: Switch active video on ScreenEntry (preserving ID, slug, number, publishedAt, intro/outro, subtitles)
        boolean applyDuration = command.updateDurationOnCutoverOverride() != null
                ? command.updateDurationOnCutoverOverride()
                : locked.isUpdateDurationOnCutover();
        Long durationToApply = applyDuration ? locked.getCandidateVideoDurationSeconds() : null;
        entry.commitStagedVideoCutover(locked.getCandidateVideoMediaAssetId(), durationToApply, now);
        entryRepository.save(entry);

        // 7E: Commit replacement terminal audit state
        locked.markCutoverCommitted(command.confirmedByPrincipalId(), now);
        ScreenEntryVideoReplacement committed = replacementRepository.save(locked);

        // 7F: Reference-aware old cloud-MP4 visibility demotion + cancel active packaging jobs on replaced base video (F-05)
        if (!discovery.baseIsLocalFirst() && !baseHasOtherPublishedRef) {
            mediaVisibilityPort.makeVideoPrivate(discovery.baseLiveVideoAssetId(), entryId);
        }
        if (discovery.baseLiveVideoAssetId() != null && !baseHasOtherPublishedRef) {
            List<UUID> remainingBaseRefs =
                    entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(discovery.baseLiveVideoAssetId());
            boolean hasOtherBaseEntryRef = remainingBaseRefs != null
                    && remainingBaseRefs.stream().anyMatch(id -> !entryId.equals(id));
            if (!hasOtherBaseEntryRef) {
                mediaVisibilityPort.cancelActivePackagingJobsForVideoAsset(
                        discovery.baseLiveVideoAssetId(),
                        "Base video superseded by staged replacement cutover on Screen entry [" + entryId + "]."
                );
            }
        }

        return committed;
    }

    private void failStagedByOwnerQuietly(
            UUID replacementId,
            String ownerId,
            long expectedAttempt,
            String failureCode,
            String failureReason
    ) {
        try {
            inRequiresNewTx(() -> {
                replacementRepository.findByIdForUpdate(replacementId).ifPresent(locked -> {
                    Instant now = clockPort.now();
                    if (locked.isActiveOwnerAt(ownerId, expectedAttempt, now)) {
                        locked.markFailedByOwner(ownerId, expectedAttempt, failureCode, failureReason, now);
                        replacementRepository.save(locked);
                    }
                });
                return null;
            });
        } catch (RuntimeException ex) {
            log.warn("Unable to record STAGED failure on replacement [{}]: {}", replacementId, ex.getMessage());
        }
    }

    private ScreenEntryVideoReplacement requireOwnedReplacement(UUID titleId, UUID entryId, UUID replacementId) {
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!entry.getTitleId().equals(titleId)) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        ScreenEntryVideoReplacement replacement = replacementRepository.findById(replacementId)
                .orElseThrow(() -> new ScreenVideoReplacementNotFoundException(replacementId));
        if (!replacement.getScreenEntryId().equals(entryId)) {
            throw new ScreenVideoReplacementNotFoundException(replacementId);
        }
        return replacement;
    }

    private ReplacementOperationResult buildOperationResult(
            UUID titleId,
            ScreenEntryVideoReplacement replacement,
            boolean inProgressAccepted
    ) {
        return inReadOnlyTx(() -> {
            ScreenEntry entry = entryRepository.findById(replacement.getScreenEntryId()).orElse(null);
            PackagingJobView jobView = hybridPackagingPort.findPackagingJobById(replacement.getPackagingJobId()).orElse(null);
            List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(replacement.getScreenEntryId());
            List<ScreenEntrySubtitle> subtitles = subtitleRepository != null
                    ? subtitleRepository.findByScreenEntryId(replacement.getScreenEntryId())
                    : List.of();
            List<String> warnings = entry != null
                    ? buildReviewWarnings(entry, replacement, tracks, subtitles)
                    : List.of();
            return new ReplacementOperationResult(
                    inProgressAccepted,
                    toDetailView(replacement, jobView, warnings)
            );
        });
    }

    private static List<String> buildReviewWarnings(
            ScreenEntry entry,
            ScreenEntryVideoReplacement replacement,
            List<ScreenEntryAudioTrack> tracks,
            List<ScreenEntrySubtitle> subtitles
    ) {
        List<String> warnings = new ArrayList<>();
        Long oldDur = entry.getDurationSeconds();
        Long newDur = replacement.getCandidateVideoDurationSeconds();
        if (oldDur != null && newDur != null && Math.abs(newDur - oldDur) > DURATION_WARNING_THRESHOLD_SECONDS) {
            warnings.add("Thời lượng video mới (" + newDur + "s) khác bản hiện tại (" + oldDur
                    + "s). Hãy kiểm tra lại độ khớp phụ đề và mốc intro/outro sau khi chuyển.");
        }
        if (newDur != null) {
            if ((entry.getIntroEndSeconds() != null && entry.getIntroEndSeconds() > newDur)
                    || (entry.getOutroStartSeconds() != null && entry.getOutroStartSeconds() >= newDur)
                    || (entry.getOutroEndSeconds() != null && entry.getOutroEndSeconds() > newDur)) {
                warnings.add("Mốc intro/outro hiện tại vượt quá thời lượng video mới (" + newDur + "s) — vui lòng kiểm tra lại.");
            }
        }
        if (replacement.getOptionalDubStatus() == ScreenVideoReplacementOptionalDubStatus.FAILED) {
            warnings.add("Bản lồng tiếng tùy chọn đóng gói thất bại và sẽ không được gắn khi chuyển. Video mới và âm thanh gốc công khai vẫn có thể chuyển đổi.");
        }
        boolean hasPreservedTracksNeedingReview = tracks.stream()
                .anyMatch(t -> t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED
                        && !t.isEmbeddedExtractionOf(
                                replacement.getBaseLiveVideoMediaAssetId(),
                                replacement.getBaseLiveVideoVersionNumber()));
        if (hasPreservedTracksNeedingReview) {
            warnings.add("Các luồng âm thanh độc lập, PRIVATE hoặc không rõ nguồn gốc sẽ được giữ nguyên sau khi chuyển và hiển thị \"Cần đóng gói lại\" cho tới khi đóng gói tương thích với video mới.");
        }
        if (subtitles != null && !subtitles.isEmpty() && oldDur != null && newDur != null
                && Math.abs(newDur - oldDur) > DURATION_WARNING_THRESHOLD_SECONDS) {
            warnings.add("Tập phim hiện có " + subtitles.size() + " phụ đề WebVTT được giữ nguyên — vui lòng kiểm tra đồng bộ thời gian.");
        }
        return List.copyOf(warnings);
    }

    private static List<AudioTrackPackagingExpectation> buildCandidateAudioExpectations(ScreenEntryVideoReplacement replacement) {
        List<AudioTrackPackagingExpectation> list = new ArrayList<>();
        list.add(new AudioTrackPackagingExpectation(
                replacement.getCandidateOriginalAudioMediaAssetId(),
                ScreenTrackAccessMode.PUBLIC
        ));
        if (replacement.hasOptionalDub()) {
            list.add(new AudioTrackPackagingExpectation(
                    replacement.getCandidateDubbedAudioMediaAssetId(),
                    ScreenTrackAccessMode.PRIVATE
            ));
        }
        return List.copyOf(list);
    }

    private static boolean isCandidatePublicReady(
            ScreenEntryVideoReplacement replacement,
            HybridPackagingStatusView status
    ) {
        if (status == null || !status.videoOnlyReady() || status.readyVideoPackageId() == null) {
            return false;
        }
        if (!replacement.getCandidateVideoMediaAssetId().equals(status.videoMediaAssetId())) {
            return false;
        }
        Integer expectedVideoVersion = replacement.getCandidateVideoVersionNumber();
        if (expectedVideoVersion == null || !expectedVideoVersion.equals(status.currentVideoVersionNumber())) {
            return false;
        }
        if (status.latestJobId() != null && !replacement.getPackagingJobId().equals(status.latestJobId())) {
            return false;
        }
        Integer expectedOrigAudioVersion = replacement.getCandidateOriginalAudioVersionNumber();
        if (expectedOrigAudioVersion == null || status.audioTracks() == null) {
            return false;
        }
        UUID expectedOrigAudioId = replacement.getCandidateOriginalAudioMediaAssetId();
        for (AudioTrackPackagingStatusView audio : status.audioTracks()) {
            if (audio != null
                    && expectedOrigAudioId.equals(audio.audioMediaAssetId())
                    && expectedOrigAudioVersion.equals(audio.currentAudioVersionNumber())
                    && "PUBLIC_HLS".equals(audio.expectedDestination())
                    && audio.ready()
                    && audio.compatibleWithReadyVideo()
                    && audio.readyPackageId() != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCandidateDubReady(
            ScreenEntryVideoReplacement replacement,
            HybridPackagingStatusView status
    ) {
        if (!replacement.hasOptionalDub() || status == null || status.audioTracks() == null) {
            return false;
        }
        if (!replacement.getCandidateVideoMediaAssetId().equals(status.videoMediaAssetId())) {
            return false;
        }
        Integer expectedVideoVersion = replacement.getCandidateVideoVersionNumber();
        if (expectedVideoVersion == null || !expectedVideoVersion.equals(status.currentVideoVersionNumber())) {
            return false;
        }
        if (status.latestJobId() != null && !replacement.getPackagingJobId().equals(status.latestJobId())) {
            return false;
        }
        Integer expectedDubVersion = replacement.getCandidateDubbedAudioVersionNumber();
        if (expectedDubVersion == null) {
            return false;
        }
        UUID expectedDubId = replacement.getCandidateDubbedAudioMediaAssetId();
        for (AudioTrackPackagingStatusView audio : status.audioTracks()) {
            if (audio != null
                    && expectedDubId.equals(audio.audioMediaAssetId())
                    && expectedDubVersion.equals(audio.currentAudioVersionNumber())
                    && "PRIVATE_HLS".equals(audio.expectedDestination())
                    && audio.ready()
                    && audio.compatibleWithReadyVideo()
                    && audio.readyPackageId() != null) {
                return true;
            }
        }
        return false;
    }

    public static String computeCanonicalRequestSemanticFingerprint(
            UUID screenEntryId,
            String candidateVideoRelativePath,
            String candidateDubbedAudioRelativePath,
            String originalAudioLanguage,
            String originalAudioLabel,
            String dubbedAudioLanguage,
            String dubbedAudioLabel,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover
    ) {
        return computeCanonicalRequestSemanticFingerprint(
                screenEntryId,
                candidateVideoRelativePath,
                candidateDubbedAudioRelativePath,
                originalAudioLanguage,
                originalAudioLabel,
                dubbedAudioLanguage,
                dubbedAudioLabel,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                null
        );
    }

    /**
     * Computes canonical SHA-256 of request semantics. When {@code requestedRenditionsCanonical}
     * is {@code null} (omitted / legacy auto-ladder), produces the exact legacy {@code v1} hash
     * unchanged; when explicit renditions are supplied, appends the canonical descending CSV so
     * equivalent reordered/duplicated selections converge and differing selections conflict.
     */
    public static String computeCanonicalRequestSemanticFingerprint(
            UUID screenEntryId,
            String candidateVideoRelativePath,
            String candidateDubbedAudioRelativePath,
            String originalAudioLanguage,
            String originalAudioLabel,
            String dubbedAudioLanguage,
            String dubbedAudioLabel,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            String requestedRenditionsCanonical
    ) {
        StringBuilder sb = new StringBuilder("v1\n");
        appendCanonicalField(sb, "entryId", screenEntryId.toString());
        appendCanonicalField(sb, "videoPath", candidateVideoRelativePath);
        appendCanonicalField(sb, "dubPath", candidateDubbedAudioRelativePath);
        appendCanonicalField(sb, "origLang", originalAudioLanguage);
        appendCanonicalField(sb, "origLabel", originalAudioLabel);
        appendCanonicalField(sb, "dubLang", dubbedAudioLanguage);
        appendCanonicalField(sb, "dubLabel", dubbedAudioLabel);
        appendCanonicalField(sb, "archiveSuperseded", String.valueOf(archiveSupersededOriginalAudio));
        appendCanonicalField(sb, "updateDuration", String.valueOf(updateDurationOnCutover));
        if (requestedRenditionsCanonical != null) {
            appendCanonicalField(sb, "requestedRenditions", requestedRenditionsCanonical);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String normalizeRequestedRenditionsCsvOrNull(List<String> requestedVideoRenditions) {
        if (requestedVideoRenditions == null) {
            return null;
        }
        try {
            return ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(requestedVideoRenditions);
        } catch (IllegalArgumentException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    ex.getMessage(),
                    requestedVideoRenditions,
                    ScreenRequestedRenditions.CANONICAL_DESCENDING_ORDER,
                    ex
            );
        }
    }

    private static void validateRequestedRenditionsAgainstProbe(
            String canonicalRequestedRenditions,
            LocalVideoProbeView probe
    ) {
        if (canonicalRequestedRenditions == null || probe == null || probe.eligibleTiers().isEmpty()) {
            return;
        }
        List<String> requested = ScreenRequestedRenditions.toCanonicalListOrNull(canonicalRequestedRenditions);
        if (requested == null || requested.isEmpty()) {
            return;
        }
        List<String> supported = probe.eligibleTiers().stream()
                .map(ScreenLocalFirstSourcePort.LocalVideoTierView::tierName)
                .filter(Objects::nonNull)
                .toList();
        if (supported.isEmpty()) {
            return;
        }
        List<String> unsupported = requested.stream()
                .filter(req -> !supported.contains(req))
                .toList();
        if (!unsupported.isEmpty()) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    "Video thay thế (" + probe.displayWidth() + "x" + probe.displayHeight()
                            + ") không hỗ trợ mức chất lượng đã chọn: " + String.join(", ", unsupported)
                            + ". Mức được hỗ trợ cho tệp này: " + String.join(", ", supported) + ".",
                    requested,
                    supported
            );
        }
    }

    private static void appendCanonicalField(StringBuilder sb, String name, String value) {
        sb.append(name).append('=');
        if (value == null) {
            sb.append("null\n");
        } else {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            sb.append(bytes.length).append(':').append(value).append('\n');
        }
    }

    private void requireFeatureEnabled() {
        if (!stagedReplacementEnabled) {
            throw new ScreenVideoReplacementDisabledException();
        }
    }

    private <T> T inRequiresNewTx(java.util.function.Supplier<T> action) {
        if (requiresNewTx != null) {
            return requiresNewTx.execute(status -> action.get());
        }
        return action.get();
    }

    private <T> T inReadOnlyTx(java.util.function.Supplier<T> action) {
        if (readOnlyTx != null) {
            return readOnlyTx.execute(status -> action.get());
        }
        return action.get();
    }

    private static LocalSourceFileFingerprint requireFingerprint(
            LocalSourceFileFingerprint fp,
            String relativePath,
            long sizeBytes
    ) {
        if (fp != null) {
            return fp;
        }
        return new LocalSourceFileFingerprint(relativePath, sizeBytes, Instant.EPOCH, null);
    }

    private static Long toPositiveRoundedSeconds(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0.0) {
            return null;
        }
        long rounded = Math.round(durationSeconds);
        return rounded > 0L ? rounded : 1L;
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Khóa idempotency không được để trống.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > ScreenEntryVideoReplacement.MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException("Khóa idempotency vượt quá 128 ký tự.");
        }
        return trimmed;
    }

    private static String normalizePath(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldLabel + " không được để trống.");
        }
        String trimmed = raw.trim().replace('\\', '/');
        if (trimmed.length() > ScreenEntryVideoReplacement.MAX_RELATIVE_PATH_LENGTH) {
            throw new IllegalArgumentException(fieldLabel + " vượt quá 500 ký tự.");
        }
        return trimmed;
    }

    private static String normalizeEncodingProfileOrNull(String rawProfile) {
        if (rawProfile == null || rawProfile.isBlank()) {
            return null;
        }
        String normalized = rawProfile.trim().toLowerCase(Locale.ROOT);
        if (!"efficient-h264-v1".equals(normalized) && !"compat-h264-v1".equals(normalized)) {
            throw new IllegalArgumentException(
                    "Chế độ mã hóa không được hỗ trợ: " + rawProfile + ". Hỗ trợ: efficient-h264-v1, compat-h264-v1."
            );
        }
        return normalized;
    }

    private static String normalizeOrDefault(String raw, String fallback) {
        return raw != null && !raw.isBlank() ? raw.trim() : fallback;
    }

    private static String generatePreparationOwnerId() {
        return "prep-" + UUID.randomUUID();
    }

    private static ReplacementDetailView toDetailView(
            ScreenEntryVideoReplacement r,
            PackagingJobView jobView,
            List<String> reviewWarnings
    ) {
        return new ReplacementDetailView(
                r.getId(),
                r.getScreenEntryId(),
                r.getIdempotencyKey(),
                r.getSupersedesReplacementId(),
                r.getCandidateGeneration(),
                r.getStatus().name(),
                r.getBaseLiveVideoMediaAssetId(),
                r.getBaseLiveVideoVersionNumber(),
                r.getCandidateVideoMediaAssetId(),
                r.getCandidateVideoVersionNumber(),
                r.getCandidateVideoRelativePath(),
                r.getCandidateVideoDurationSeconds(),
                r.getCandidateOriginalAudioMediaAssetId(),
                r.getCandidateOriginalAudioLanguage(),
                r.getCandidateOriginalAudioLabel(),
                r.getCandidateDubbedAudioMediaAssetId(),
                r.getCandidateDubbedAudioRelativePath(),
                r.getOptionalDubStatus().name(),
                r.getDubFailureReason(),
                r.isArchiveSupersededOriginalAudio(),
                r.isUpdateDurationOnCutover(),
                r.getPackagingJobId(),
                r.getPackagingJobCreatedAt(),
                jobView != null ? jobView.status() : (r.getPackagingJobCreatedAt() != null ? "PENDING" : "RESERVED"),
                jobView != null ? jobView.attemptCount() : 0,
                jobView != null ? jobView.maxAttempts() : 0,
                r.getFailureCode(),
                r.getFailureReason(),
                r.getCreatedAt(),
                r.getUpdatedAt(),
                r.getReadyAt(),
                r.getCutoverAt(),
                r.getCancelledAt(),
                r.getFailedAt(),
                r.getSupersededAt(),
                r.getPersistenceVersion(),
                reviewWarnings,
                r.getRequestedRenditionsList(),
                jobView != null ? jobView.heartbeatAt() : null,
                jobView != null ? jobView.leaseExpiresAt() : null,
                jobView != null ? jobView.progress() : null
        );
    }

    private final class PreparationLeaseRenewer implements Runnable {

        private final UUID replacementId;
        private final String ownerId;
        private final long expectedAttempt;
        private final Duration renewInterval;
        private Instant nextRenewalDueAt;
        private int renewalCount;

        private PreparationLeaseRenewer(
                UUID replacementId,
                String ownerId,
                long expectedAttempt,
                Instant baselineAt
        ) {
            this.replacementId = replacementId;
            this.ownerId = ownerId;
            this.expectedAttempt = expectedAttempt;
            Duration third = preparationLeaseTtl.dividedBy(3);
            this.renewInterval = third.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : third;
            Instant base = baselineAt != null ? baselineAt : clockPort.now();
            this.nextRenewalDueAt = base.plus(this.renewInterval);
            this.renewalCount = 0;
        }

        @Override
        public void run() {
            Instant now = clockPort.now();
            if (now.isBefore(nextRenewalDueAt)) {
                return;
            }
            if (renewalCount >= MAX_PREPARATION_LEASE_RENEWALS) {
                throw new ScreenVideoReplacementConflictException(
                        "PREPARATION_LEASE_RENEWAL_LIMIT_EXCEEDED",
                        "Quá trình băm và đăng ký tệp nguồn vượt quá giới hạn gia hạn giữ chỗ."
                );
            }
            inRequiresNewTx(() -> {
                ScreenEntryVideoReplacement locked = replacementRepository.findByIdForUpdate(replacementId)
                        .orElseThrow(() -> new ScreenVideoReplacementConflictException(
                                "STALE_PREPARATION_OWNER",
                                "Bản thay thế không còn tồn tại trong quá trình chuẩn bị."
                        ));
                if (!locked.isActiveOwnerAt(ownerId, expectedAttempt, now)) {
                    throw new ScreenVideoReplacementConflictException(
                            "STALE_PREPARATION_OWNER",
                            "Phiên chuẩn bị bản thay thế đã hết hạn, bị hủy hoặc bị phiên khác tiếp quản."
                    );
                }
                locked.renewPreparationLease(ownerId, expectedAttempt, now.plus(preparationLeaseTtl), now);
                replacementRepository.save(locked);
                return null;
            });
            renewalCount++;
            nextRenewalDueAt = now.plus(renewInterval);
        }
    }

    private record AssetLockTarget(UUID assetId, boolean isVideo) {
    }

    private record ReservationOutcome(
            ScreenEntryVideoReplacement replacement,
            boolean shouldExecutePreparation,
            boolean inProgressAccepted
    ) {
    }

    private record CutoverDiscovery(
            UUID baseLiveVideoAssetId,
            UUID candidateVideoAssetId,
            UUID candidateOriginalAudioAssetId,
            UUID candidateDubbedAudioAssetId,
            boolean baseIsLocalFirst,
            List<UUID> otherPublishedTitleIds,
            List<UUID> otherPublishedEntryIds
    ) {
    }

    private static final class BaseVideoDiscoveryDriftException extends RuntimeException {
    }

    private static final class CutoverLockSetDriftException extends RuntimeException {
    }

    public record StageVideoReplacementCommand(
            UUID titleId,
            UUID entryId,
            String idempotencyKey,
            String candidateVideoRelativePath,
            String originalAudioLanguage,
            String originalAudioLabel,
            String candidateDubbedAudioRelativePath,
            String dubbedAudioLanguage,
            String dubbedAudioLabel,
            Boolean archiveSupersededOriginalAudio,
            Boolean updateDurationOnCutover,
            UUID supersedesReplacementId,
            String initiatedByPrincipalId,
            List<String> requestedVideoRenditions,
            String encodingProfile,
            UUID preallocatedPackagingJobId
    ) {
        public StageVideoReplacementCommand(
                UUID titleId,
                UUID entryId,
                String idempotencyKey,
                String candidateVideoRelativePath,
                String originalAudioLanguage,
                String originalAudioLabel,
                String candidateDubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                Boolean archiveSupersededOriginalAudio,
                Boolean updateDurationOnCutover,
                UUID supersedesReplacementId,
                String initiatedByPrincipalId,
                List<String> requestedVideoRenditions,
                String encodingProfile
        ) {
            this(
                    titleId,
                    entryId,
                    idempotencyKey,
                    candidateVideoRelativePath,
                    originalAudioLanguage,
                    originalAudioLabel,
                    candidateDubbedAudioRelativePath,
                    dubbedAudioLanguage,
                    dubbedAudioLabel,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    supersedesReplacementId,
                    initiatedByPrincipalId,
                    requestedVideoRenditions,
                    encodingProfile,
                    null
            );
        }
        public StageVideoReplacementCommand(
                UUID titleId,
                UUID entryId,
                String idempotencyKey,
                String candidateVideoRelativePath,
                String originalAudioLanguage,
                String originalAudioLabel,
                String candidateDubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                Boolean archiveSupersededOriginalAudio,
                Boolean updateDurationOnCutover,
                UUID supersedesReplacementId,
                String initiatedByPrincipalId,
                List<String> requestedVideoRenditions
        ) {
            this(
                    titleId,
                    entryId,
                    idempotencyKey,
                    candidateVideoRelativePath,
                    originalAudioLanguage,
                    originalAudioLabel,
                    candidateDubbedAudioRelativePath,
                    dubbedAudioLanguage,
                    dubbedAudioLabel,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    supersedesReplacementId,
                    initiatedByPrincipalId,
                    requestedVideoRenditions,
                    null
            );
        }

        public StageVideoReplacementCommand(
                UUID titleId,
                UUID entryId,
                String idempotencyKey,
                String candidateVideoRelativePath,
                String originalAudioLanguage,
                String originalAudioLabel,
                String candidateDubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                Boolean archiveSupersededOriginalAudio,
                Boolean updateDurationOnCutover,
                UUID supersedesReplacementId,
                String initiatedByPrincipalId
        ) {
            this(
                    titleId,
                    entryId,
                    idempotencyKey,
                    candidateVideoRelativePath,
                    originalAudioLanguage,
                    originalAudioLabel,
                    candidateDubbedAudioRelativePath,
                    dubbedAudioLanguage,
                    dubbedAudioLabel,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    supersedesReplacementId,
                    initiatedByPrincipalId,
                    null,
                    null
            );
        }
    }

    public record CommitVideoReplacementCutoverCommand(
            UUID titleId,
            UUID entryId,
            UUID replacementId,
            Long expectedGeneration,
            Long expectedPersistenceVersion,
            Boolean updateDurationOnCutoverOverride,
            String confirmedByPrincipalId
    ) {
    }

    public record ReplacementOperationResult(
            boolean inProgressAccepted,
            ReplacementDetailView replacement
    ) {
    }

    public record ReplacementStatusSummary(
            boolean stagedReplacementEnabled,
            UUID titleId,
            UUID entryId,
            String entryStatus,
            UUID activeVideoMediaAssetId,
            Long activeDurationSeconds,
            ReplacementDetailView currentReplacement,
            List<ReplacementDetailView> recentReplacements
    ) {
    }

    public record ReplacementDetailView(
            UUID replacementId,
            UUID screenEntryId,
            String idempotencyKey,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String status,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            Long candidateVideoDurationSeconds,
            UUID candidateOriginalAudioMediaAssetId,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            String candidateDubbedAudioRelativePath,
            String optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            Instant packagingJobCreatedAt,
            String packagingJobStatus,
            int packagingJobAttemptCount,
            int packagingJobMaxAttempts,
            String failureCode,
            String failureReason,
            Instant createdAt,
            Instant updatedAt,
            Instant readyAt,
            Instant cutoverAt,
            Instant cancelledAt,
            Instant failedAt,
            Instant supersededAt,
            long persistenceVersion,
            List<String> reviewWarnings,
            List<String> requestedVideoRenditions,
            Instant packagingHeartbeatAt,
            Instant packagingLeaseExpiresAt,
            PackagingProgressView packagingProgress
    ) {
        public ReplacementDetailView(
                UUID replacementId,
                UUID screenEntryId,
                String idempotencyKey,
                UUID supersedesReplacementId,
                long candidateGeneration,
                String status,
                UUID baseLiveVideoMediaAssetId,
                int baseLiveVideoVersionNumber,
                UUID candidateVideoMediaAssetId,
                Integer candidateVideoVersionNumber,
                String candidateVideoRelativePath,
                Long candidateVideoDurationSeconds,
                UUID candidateOriginalAudioMediaAssetId,
                String candidateOriginalAudioLanguage,
                String candidateOriginalAudioLabel,
                UUID candidateDubbedAudioMediaAssetId,
                String candidateDubbedAudioRelativePath,
                String optionalDubStatus,
                String dubFailureReason,
                boolean archiveSupersededOriginalAudio,
                boolean updateDurationOnCutover,
                UUID packagingJobId,
                Instant packagingJobCreatedAt,
                String packagingJobStatus,
                int packagingJobAttemptCount,
                int packagingJobMaxAttempts,
                String failureCode,
                String failureReason,
                Instant createdAt,
                Instant updatedAt,
                Instant readyAt,
                Instant cutoverAt,
                Instant cancelledAt,
                Instant failedAt,
                Instant supersededAt,
                long persistenceVersion,
                List<String> reviewWarnings
        ) {
            this(
                    replacementId,
                    screenEntryId,
                    idempotencyKey,
                    supersedesReplacementId,
                    candidateGeneration,
                    status,
                    baseLiveVideoMediaAssetId,
                    baseLiveVideoVersionNumber,
                    candidateVideoMediaAssetId,
                    candidateVideoVersionNumber,
                    candidateVideoRelativePath,
                    candidateVideoDurationSeconds,
                    candidateOriginalAudioMediaAssetId,
                    candidateOriginalAudioLanguage,
                    candidateOriginalAudioLabel,
                    candidateDubbedAudioMediaAssetId,
                    candidateDubbedAudioRelativePath,
                    optionalDubStatus,
                    dubFailureReason,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    packagingJobId,
                    packagingJobCreatedAt,
                    packagingJobStatus,
                    packagingJobAttemptCount,
                    packagingJobMaxAttempts,
                    failureCode,
                    failureReason,
                    createdAt,
                    updatedAt,
                    readyAt,
                    cutoverAt,
                    cancelledAt,
                    failedAt,
                    supersededAt,
                    persistenceVersion,
                    reviewWarnings,
                    null,
                    null,
                    null,
                    null
            );
        }
    }
}
