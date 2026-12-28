package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDisabledException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceCandidateView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.application.usecase.ScreenBulkEpisodeFilenameParser.FilenameSuggestion;
import com.universe.screen.application.usecase.ScreenBulkEpisodeFilenameParser.MatchConfidence;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.exceptions.BaseApplicationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Application orchestrator for local bulk episode intake and explicit human-confirmed source mapping
 * (Phase E — "Thêm video hàng loạt").
 *
 * <p>Transaction &amp; Architecture Design:
 * <ul>
 *   <li>Class-level methods are intentionally NON-TRANSACTIONAL so directory scanning, ffprobe,
 *       and streaming SHA-256 hashing never hold database connections or locks across a batch.</li>
 *   <li>Batch submission executes <strong>independently transactional per-item</strong> mutations
 *       via existing Screen domain use cases ({@link CreateScreenEntryUseCase},
 *       {@link ManageScreenEntryLocalFirstIngestUseCase}, and
 *       {@link ManageScreenEntryVideoReplacementUseCase}) returning explicit per-item results.
 *       A corrupt source or conflict on item #k never rolls back valid queued jobs on items #1..k-1.</li>
 *   <li>Existing {@code PUBLISHED} episodes with attached video are NEVER silently overwritten;
 *       they require explicit {@code confirmStagedReplacement=true} and route strictly through the
 *       approved staged replacement workflow.</li>
 *   <li>Cleanly separates source-intake mapping from queue processing so a future authenticated
 *       remote-upload adapter can reuse the exact same intake contract.</li>
 * </ul>
 */
@Service
public class ManageScreenBulkEpisodeIntakeUseCase {

    public static final int MAX_BATCH_ITEMS = 50;
    public static final String DEFAULT_EFFICIENT_PROFILE = "efficient-h264-v1";
    private static final Set<String> ALLOWED_PROFILES = Set.of("efficient-h264-v1", "compat-h264-v1");

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenLocalFirstSourcePort localFirstSourcePort;
    private final CreateScreenEntryUseCase createEntryUseCase;
    private final ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase;
    private final ManageScreenEntryVideoReplacementUseCase videoReplacementUseCase;
    private final String defaultEncodingProfile;
    private final boolean stagedReplacementEnabled;

    @Autowired
    public ManageScreenBulkEpisodeIntakeUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            CreateScreenEntryUseCase createEntryUseCase,
            ManageScreenEntryLocalFirstIngestUseCase localFirstIngestUseCase,
            @Autowired(required = false) ManageScreenEntryVideoReplacementUseCase videoReplacementUseCase,
            @Value("${media.hls.packaging.profile:efficient-h264-v1}") String defaultEncodingProfile,
            @Value("${media.hls.local-first.staged-replacement.enabled:false}") boolean stagedReplacementEnabled
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.localFirstSourcePort = Objects.requireNonNull(localFirstSourcePort, "localFirstSourcePort cannot be null.");
        this.createEntryUseCase = Objects.requireNonNull(createEntryUseCase, "createEntryUseCase cannot be null.");
        this.localFirstIngestUseCase = Objects.requireNonNull(localFirstIngestUseCase, "localFirstIngestUseCase cannot be null.");
        this.videoReplacementUseCase = videoReplacementUseCase;
        this.defaultEncodingProfile = normalizeProfileOrDefault(defaultEncodingProfile);
        this.stagedReplacementEnabled = stagedReplacementEnabled;
    }

    /**
     * Discovers eligible local MP4 files from the configured allowed root, sorted naturally, and
     * computes non-authoritative episode mapping suggestions against the title's existing entries.
     */
    public BulkIntakeDiscoveryView discoverSources(UUID titleId) {
        ScreenTitle title = requireMutableTitle(titleId);
        boolean localFirstEnabled = localFirstSourcePort.isLocalFirstEnabled();
        List<ScreenEntry> entries = sortedTitleEntries(titleId);
        List<ExistingEpisodeOptionView> entryOptions = entries.stream()
                .map(ManageScreenBulkEpisodeIntakeUseCase::toEntryOption)
                .toList();

        if (!localFirstEnabled) {
            return new BulkIntakeDiscoveryView(
                    title.getId(),
                    title.getTitle(),
                    title.getStructure().name(),
                    false,
                    stagedReplacementEnabled,
                    defaultEncodingProfile,
                    MAX_BATCH_ITEMS,
                    entryOptions,
                    List.of()
            );
        }

        List<LocalSourceCandidateView> rawCandidates = localFirstSourcePort.listLocalSources("VIDEO");
        List<LocalSourceCandidateView> sortedCandidates = new ArrayList<>(rawCandidates);
        sortedCandidates.sort((a, b) -> ScreenBulkEpisodeFilenameParser.compareNatural(a.relativePath(), b.relativePath()));

        Map<Integer, List<ScreenEntry>> entriesByEpisodeNum = new HashMap<>();
        for (ScreenEntry e : entries) {
            if (e.getType() == ScreenEntryType.EPISODE && e.getNumber() != null && e.getNumber() > 0) {
                entriesByEpisodeNum.computeIfAbsent(e.getNumber(), k -> new ArrayList<>()).add(e);
            }
        }

        List<DiscoveredSourceSuggestionView> suggestions = new ArrayList<>(sortedCandidates.size());
        for (LocalSourceCandidateView candidate : sortedCandidates) {
            FilenameSuggestion parsed = ScreenBulkEpisodeFilenameParser.suggestFromFilename(candidate.relativePath());
            UUID suggestedEntryId = null;
            String suggestedAction = "SKIP";
            String suggestedNewTitle = null;
            boolean requiresReplacementConfirm = false;
            String note = parsed.diagnosticNote();
            MatchConfidence effectiveConfidence = parsed.confidence();

            if (parsed.episodeNumber() != null && !parsed.specialEpisode()) {
                List<ScreenEntry> matching = entriesByEpisodeNum.getOrDefault(parsed.episodeNumber(), List.of());
                if (matching.size() == 1) {
                    ScreenEntry existing = matching.get(0);
                    suggestedEntryId = existing.getId();
                    if (existing.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                        suggestedAction = "SKIP";
                        note = "Tập " + parsed.episodeNumber() + " đang ở trạng thái Đã lưu trữ (ARCHIVED).";
                    } else if (existing.getStatus() == ScreenPublicationStatus.PUBLISHED && existing.getVideoMediaAssetId() != null) {
                        suggestedAction = "EXISTING_ENTRY";
                        requiresReplacementConfirm = true;
                        note = "Tập " + parsed.episodeNumber() + " đã xuất bản video — cần xác nhận thay thế có kiểm soát nếu muốn đổi nguồn.";
                    } else {
                        suggestedAction = "EXISTING_ENTRY";
                    }
                } else if (matching.size() > 1) {
                    effectiveConfidence = MatchConfidence.AMBIGUOUS;
                    suggestedAction = "SKIP";
                    note = "Có nhiều bản ghi cùng số tập " + parsed.episodeNumber() + " — vui lòng chọn tập đích thủ công.";
                } else {
                    suggestedAction = "CREATE_EPISODE";
                    suggestedNewTitle = "Tập " + parsed.episodeNumber();
                }
            }

            suggestions.add(new DiscoveredSourceSuggestionView(
                    candidate.relativePath(),
                    candidate.filename(),
                    candidate.sizeBytes(),
                    candidate.lastModifiedAt() != null ? candidate.lastModifiedAt().toEpochMilli() : 0L,
                    parsed.seasonNumber(),
                    parsed.episodeNumber(),
                    parsed.specialEpisode(),
                    effectiveConfidence.name(),
                    suggestedAction,
                    suggestedEntryId,
                    suggestedNewTitle,
                    requiresReplacementConfirm,
                    note
            ));
        }

        return new BulkIntakeDiscoveryView(
                title.getId(),
                title.getTitle(),
                title.getStructure().name(),
                true,
                stagedReplacementEnabled,
                defaultEncodingProfile,
                MAX_BATCH_ITEMS,
                entryOptions,
                suggestions
        );
    }

    /**
     * Validates a reviewed bulk-intake mapping table WITHOUT running FFmpeg or mutating the database.
     */
    public BulkIntakePreviewResult previewBatch(UUID titleId, BulkIntakeBatchRequest request) {
        Objects.requireNonNull(request, "BulkIntakeBatchRequest cannot be null.");
        ScreenTitle title = requireMutableTitle(titleId);
        requireLocalFirstEnabled();

        List<BulkIntakeItemInput> rawItems = request.items() != null ? request.items() : List.of();
        if (rawItems.size() > MAX_BATCH_ITEMS) {
            throw new IllegalArgumentException("Mỗi đợt chỉ hỗ trợ tối đa " + MAX_BATCH_ITEMS + " tệp video.");
        }

        List<String> defaultRenditions = normalizeRenditionsOrNull(request.defaultRequestedRenditions());
        String defaultProfile = normalizeProfileOrDefault(request.defaultEncodingProfile());

        Map<String, LocalSourceCandidateView> availableByPath = indexAvailableVideoSources();
        Map<UUID, ScreenEntry> entriesById = indexEntriesById(titleId);
        Map<Integer, ScreenEntry> existingByNumber = indexUniqueEpisodesByNumber(entriesById.values());

        Set<String> seenPaths = new LinkedHashSet<>();
        Set<UUID> seenTargetEntryIds = new LinkedHashSet<>();
        Set<Integer> seenEpisodeNumbers = new LinkedHashSet<>();

        List<BulkIntakePreviewRow> previewRows = new ArrayList<>(rawItems.size());
        int validCount = 0;
        int invalidOrAmbiguousCount = 0;
        int duplicateCount = 0;
        int existingPublishedCount = 0;
        int episodesToCreateCount = 0;
        long totalEstimatedSourceBytes = 0L;

        for (int i = 0; i < rawItems.size(); i++) {
            BulkIntakeItemInput item = rawItems.get(i);
            String rowKey = item.rowKey() != null && !item.rowKey().isBlank() ? item.rowKey() : ("row-" + (i + 1));
            String relPath = item.relativePath() != null ? item.relativePath().trim() : "";
            LocalSourceCandidateView src = availableByPath.get(relPath);

            List<String> effectiveRenditions;
            String effectiveProfile;
            try {
                effectiveRenditions = normalizeRenditionsOrFallback(item.requestedRenditions(), defaultRenditions);
                effectiveProfile = normalizeProfileOrDefault(
                        item.encodingProfile() != null && !item.encodingProfile().isBlank() ? item.encodingProfile() : defaultProfile
                );
            } catch (RuntimeException ex) {
                invalidOrAmbiguousCount++;
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, src != null ? src.sizeBytes() : null,
                        item.targetMode(), item.targetEntryId(), item.createEpisodeNumber(), item.createEpisodeTitle(),
                        List.of(), defaultProfile, false, "VALIDATION_FAILED", sanitizeMessage(ex.getMessage())
                ));
                continue;
            }

            if (relPath.isBlank() || src == null) {
                invalidOrAmbiguousCount++;
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, null, item.targetMode(), item.targetEntryId(),
                        item.createEpisodeNumber(), item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                        false, "SOURCE_UNAVAILABLE", "Không tìm thấy tệp nguồn hợp lệ trong thư mục được cấu hình."
                ));
                continue;
            }

            if (!seenPaths.add(relPath)) {
                duplicateCount++;
                invalidOrAmbiguousCount++;
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, src.sizeBytes(), item.targetMode(), item.targetEntryId(),
                        item.createEpisodeNumber(), item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                        false, "DUPLICATE_SOURCE", "Tệp nguồn này đã được chọn ở một dòng khác trong cùng đợt."
                ));
                continue;
            }

            String mode = item.targetMode() != null ? item.targetMode().trim().toUpperCase(Locale.ROOT) : "";
            if ("EXISTING_ENTRY".equals(mode)) {
                ScreenEntry target = item.targetEntryId() != null ? entriesById.get(item.targetEntryId()) : null;
                if (target == null) {
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, item.targetEntryId(),
                            null, null, effectiveRenditions, effectiveProfile,
                            false, "TARGET_NOT_FOUND", "Vui lòng chọn tập phim đích hợp lệ thuộc tựa phim này."
                    ));
                    continue;
                }
                if (!seenTargetEntryIds.add(target.getId())
                        || (target.getType() == ScreenEntryType.EPISODE
                            && target.getNumber() != null
                            && !seenEpisodeNumbers.add(target.getNumber()))) {
                    duplicateCount++;
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                            target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                            false, "DUPLICATE_TARGET", "Tập phim này đang được gán cho nhiều tệp khác nhau trong cùng đợt."
                    ));
                    continue;
                }
                if (target.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                            target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                            false, "ARCHIVED_TARGET", "Không thể thêm video vào tập phim đã lưu trữ (ARCHIVED)."
                    ));
                    continue;
                }
                if (target.getStatus() == ScreenPublicationStatus.PUBLISHED && target.getVideoMediaAssetId() != null) {
                    existingPublishedCount++;
                    if (!Boolean.TRUE.equals(item.confirmStagedReplacement())) {
                        invalidOrAmbiguousCount++;
                        previewRows.add(new BulkIntakePreviewRow(
                                rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                                target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                                false, "REPLACEMENT_CONFIRMATION_REQUIRED",
                                "Tập đã xuất bản video. Đánh dấu xác nhận thay thế có kiểm soát (không ghi đè trực tiếp) hoặc loại trừ dòng này."
                        ));
                        continue;
                    }
                    if (!stagedReplacementEnabled) {
                        invalidOrAmbiguousCount++;
                        previewRows.add(new BulkIntakePreviewRow(
                                rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                                target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                                false, "STAGED_REPLACEMENT_DISABLED",
                                "Tính năng thay thế video cho tập đã xuất bản đang tắt trên máy chủ."
                        ));
                        continue;
                    }
                    validCount++;
                    totalEstimatedSourceBytes += src.sizeBytes();
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                            target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                            true, "READY_STAGED_REPLACEMENT",
                            "Sẽ tạo bản thay thế có kiểm soát (video đang phát hiện tại được giữ nguyên)."
                    ));
                    continue;
                }
                if (target.getVideoMediaAssetId() != null && !isAttachedToSameLocalSource(target.getVideoMediaAssetId(), relPath)) {
                    if (!Boolean.TRUE.equals(item.confirmStagedReplacement())) {
                        invalidOrAmbiguousCount++;
                        previewRows.add(new BulkIntakePreviewRow(
                                rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                                target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                                false, "REPLACEMENT_CONFIRMATION_REQUIRED",
                                "Tập nháp đã gắn một tệp nguồn khác — cần xác nhận thay thế rõ ràng nếu muốn đổi nguồn."
                        ));
                        continue;
                    }
                }
                validCount++;
                totalEstimatedSourceBytes += src.sizeBytes();
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, src.sizeBytes(), mode, target.getId(),
                        target.getNumber(), target.getTitle(), effectiveRenditions, effectiveProfile,
                        true, "READY_EXISTING_DRAFT",
                        target.getVideoMediaAssetId() != null
                                ? "Tập nháp đã có nguồn — sẽ giữ an toàn hoặc cập nhật theo xác nhận và đưa vào hàng đợi HLS."
                                : "Sẵn sàng gắn nguồn và đưa vào hàng đợi xử lý HLS."
                ));
            } else if ("CREATE_EPISODE".equals(mode)) {
                Integer epNum = item.createEpisodeNumber();
                if (epNum == null || epNum <= 0) {
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, null,
                            epNum, item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                            false, "INVALID_EPISODE_NUMBER", "Cần nhập số tập dương hợp lệ khi tạo tập mới."
                    ));
                    continue;
                }
                if (existingByNumber.containsKey(epNum)) {
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, existingByNumber.get(epNum).getId(),
                            epNum, item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                            false, "EPISODE_ALREADY_EXISTS",
                            "Tập " + epNum + " đã tồn tại — hãy chọn gán vào tập hiện có thay vì tạo mới."
                    ));
                    continue;
                }
                if (!seenEpisodeNumbers.add(epNum)) {
                    duplicateCount++;
                    invalidOrAmbiguousCount++;
                    previewRows.add(new BulkIntakePreviewRow(
                            rowKey, relPath, src.sizeBytes(), mode, null,
                            epNum, item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                            false, "DUPLICATE_TARGET", "Số tập mới " + epNum + " bị trùng lặp giữa nhiều dòng."
                    ));
                    continue;
                }
                String newTitle = (item.createEpisodeTitle() != null && !item.createEpisodeTitle().isBlank())
                        ? item.createEpisodeTitle().trim()
                        : ("Tập " + epNum);
                validCount++;
                episodesToCreateCount++;
                totalEstimatedSourceBytes += src.sizeBytes();
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, src.sizeBytes(), mode, null,
                        epNum, newTitle, effectiveRenditions, effectiveProfile,
                        true, "WILL_CREATE_EPISODE",
                        "Sẽ tạo tập mới \"" + newTitle + "\" (Bản nháp) và đưa vào hàng đợi xử lý HLS."
                ));
            } else {
                invalidOrAmbiguousCount++;
                previewRows.add(new BulkIntakePreviewRow(
                        rowKey, relPath, src.sizeBytes(), mode, item.targetEntryId(),
                        item.createEpisodeNumber(), item.createEpisodeTitle(), effectiveRenditions, effectiveProfile,
                        false, "AMBIGUOUS_OR_UNMAPPED", "Chưa chọn tập đích rõ ràng cho tệp này."
                ));
            }
        }

        return new BulkIntakePreviewResult(
                title.getId(),
                rawItems.size(),
                validCount,
                invalidOrAmbiguousCount,
                duplicateCount,
                existingPublishedCount,
                episodesToCreateCount,
                totalEstimatedSourceBytes,
                previewRows
        );
    }

    /**
     * Submits validated bulk-intake items with independent per-item transaction boundaries and
     * explicit per-row status reporting (Phase E7).
     */
    public BulkIntakeSubmitResult submitBatch(
            UUID titleId,
            BulkIntakeBatchRequest request,
            String actorPrincipal
    ) {
        Objects.requireNonNull(request, "BulkIntakeBatchRequest cannot be null.");
        ScreenTitle title = requireMutableTitle(titleId);
        requireLocalFirstEnabled();

        List<BulkIntakeItemInput> rawItems = request.items() != null ? request.items() : List.of();
        if (rawItems.isEmpty()) {
            throw new IllegalArgumentException("Chưa có tập phim nào được chọn để đưa vào hàng đợi.");
        }
        if (rawItems.size() > MAX_BATCH_ITEMS) {
            throw new IllegalArgumentException("Mỗi đợt chỉ hỗ trợ tối đa " + MAX_BATCH_ITEMS + " tệp video.");
        }

        List<String> defaultRenditions = normalizeRenditionsOrNull(request.defaultRequestedRenditions());
        String defaultProfile = normalizeProfileOrDefault(request.defaultEncodingProfile());
        String batchKey = (request.batchIdempotencyKey() != null && !request.batchIdempotencyKey().isBlank())
                ? request.batchIdempotencyKey().trim()
                : ("bulk-" + UUID.randomUUID());

        Map<String, LocalSourceCandidateView> availableByPath = indexAvailableVideoSources();
        Map<Integer, List<ScreenEntry>> existingEpisodesByNumber = indexAllEpisodesByNumber(entryRepository.findByTitleId(titleId));
        Set<String> seenPaths = new LinkedHashSet<>();
        Set<UUID> seenTargetEntryIds = new LinkedHashSet<>();
        Set<Integer> seenEpisodeNumbers = new LinkedHashSet<>();

        List<BulkIntakeItemOutcome> outcomes = new ArrayList<>(rawItems.size());
        int acceptedCount = 0;
        int alreadyQueuedCount = 0;
        int failedCount = 0;

        for (int i = 0; i < rawItems.size(); i++) {
            BulkIntakeItemInput item = rawItems.get(i);
            String rowKey = (item != null && item.rowKey() != null && !item.rowKey().isBlank())
                    ? item.rowKey()
                    : ("row-" + (i + 1));
            String relPath = (item != null && item.relativePath() != null) ? item.relativePath().trim() : "";

            BulkIntakeItemOutcome outcome = processSingleItem(
                    title,
                    rowKey,
                    relPath,
                    item,
                    defaultRenditions,
                    defaultProfile,
                    batchKey,
                    actorPrincipal,
                    availableByPath,
                    existingEpisodesByNumber,
                    seenPaths,
                    seenTargetEntryIds,
                    seenEpisodeNumbers
            );
            outcomes.add(outcome);
            if ("ACCEPTED".equals(outcome.status())) {
                acceptedCount++;
            } else if ("ALREADY_QUEUED".equals(outcome.status())) {
                alreadyQueuedCount++;
            } else {
                failedCount++;
            }
        }

        return new BulkIntakeSubmitResult(
                title.getId(),
                rawItems.size(),
                acceptedCount,
                alreadyQueuedCount,
                failedCount,
                outcomes
        );
    }

    private BulkIntakeItemOutcome processSingleItem(
            ScreenTitle title,
            String rowKey,
            String relPath,
            BulkIntakeItemInput item,
            List<String> defaultRenditions,
            String defaultProfile,
            String batchKey,
            String actorPrincipal,
            Map<String, LocalSourceCandidateView> availableByPath,
            Map<Integer, List<ScreenEntry>> existingEpisodesByNumber,
            Set<String> seenPaths,
            Set<UUID> seenTargetEntryIds,
            Set<Integer> seenEpisodeNumbers
    ) {
        try {
            if (item == null) {
                return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Dữ liệu dòng không hợp lệ.");
            }
            if (relPath.isBlank() || !availableByPath.containsKey(relPath)) {
                return BulkIntakeItemOutcome.failed(
                        rowKey, relPath, "SOURCE_UNAVAILABLE",
                        "Không tìm thấy tệp nguồn hợp lệ trong thư mục được cấu hình."
                );
            }
            if (!seenPaths.add(relPath)) {
                return BulkIntakeItemOutcome.failed(
                        rowKey, relPath, "VALIDATION_FAILED",
                        "Bỏ qua do trùng tệp nguồn với dòng trước trong cùng đợt."
                );
            }

            List<String> renditions = normalizeRenditionsOrFallback(item.requestedRenditions(), defaultRenditions);
            String encodingProfile = normalizeProfileOrDefault(
                    item.encodingProfile() != null && !item.encodingProfile().isBlank()
                            ? item.encodingProfile()
                            : defaultProfile
            );
            String idempotencyKey = (item.idempotencyKey() != null && !item.idempotencyKey().isBlank())
                    ? item.idempotencyKey().trim()
                    : truncateKey(batchKey + ":" + rowKey + ":" + relPath.hashCode(), 120);

            String mode = item.targetMode() != null ? item.targetMode().trim().toUpperCase(Locale.ROOT) : "";
            boolean createdNewEntry = false;
            ScreenEntry targetEntry;

            if ("CREATE_EPISODE".equals(mode)) {
                Integer epNum = item.createEpisodeNumber();
                if (epNum == null || epNum <= 0) {
                    return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Thiếu số tập hợp lệ.");
                }
                if (!seenEpisodeNumbers.add(epNum)) {
                    return BulkIntakeItemOutcome.failed(
                            rowKey, relPath, "VALIDATION_FAILED",
                            "Trùng tập phim đích (Tập " + epNum + ") trong cùng đợt."
                    );
                }
                List<ScreenEntry> existingSameNum = existingEpisodesByNumber.getOrDefault(epNum, List.of());
                if (existingSameNum.size() == 1) {
                    ScreenEntry existing = existingSameNum.get(0);
                    if (!seenTargetEntryIds.add(existing.getId())) {
                        return BulkIntakeItemOutcome.failed(
                                rowKey, relPath, "VALIDATION_FAILED",
                                "Trùng tập phim đích trong cùng đợt."
                        );
                    }
                    // Safe retry reconciliation ONLY: never silently attach a different source to an existing episode
                    if (existing.getVideoMediaAssetId() != null
                            && !isAttachedToSameLocalSource(existing.getVideoMediaAssetId(), relPath)) {
                        return BulkIntakeItemOutcome.failed(
                                rowKey, relPath, "CONFLICTING_ACTIVE_JOB",
                                "Tập " + epNum + " đã tồn tại và gắn tệp nguồn khác — không tự động ghi đè khi gửi lại."
                        );
                    }
                    targetEntry = existing;
                } else if (existingSameNum.size() > 1) {
                    return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Đã có nhiều tập trùng số " + epNum + ".");
                } else {
                    String epTitle = (item.createEpisodeTitle() != null && !item.createEpisodeTitle().isBlank())
                            ? item.createEpisodeTitle().trim()
                            : ("Tập " + epNum);
                    ScreenEntryDTO createdDto = createEntryUseCase.execute(new CreateScreenEntryCommand(
                            title.getId(),
                            null,
                            ScreenEntryType.EPISODE,
                            epNum,
                            epTitle,
                            null,
                            null
                    ));
                    targetEntry = entryRepository.findById(createdDto.id())
                            .orElseThrow(() -> new ScreenEntryNotFoundException(createdDto.id()));
                    seenTargetEntryIds.add(targetEntry.getId());
                    existingEpisodesByNumber.computeIfAbsent(epNum, k -> new ArrayList<>()).add(targetEntry);
                    createdNewEntry = true;
                }
            } else if ("EXISTING_ENTRY".equals(mode)) {
                if (item.targetEntryId() == null) {
                    return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Chưa chọn tập phim đích.");
                }
                if (!seenTargetEntryIds.add(item.targetEntryId())) {
                    return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Trùng tập phim đích trong cùng đợt.");
                }
                targetEntry = entryRepository.findById(item.targetEntryId()).orElse(null);
                if (targetEntry == null || !title.getId().equals(targetEntry.getTitleId())) {
                    return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Không tìm thấy tập phim thuộc tựa phim này.");
                }
                if (targetEntry.getType() == ScreenEntryType.EPISODE
                        && targetEntry.getNumber() != null
                        && !seenEpisodeNumbers.add(targetEntry.getNumber())) {
                    return BulkIntakeItemOutcome.failed(
                            rowKey, relPath, "VALIDATION_FAILED",
                            "Trùng tập phim đích (Tập " + targetEntry.getNumber() + ") với dòng tạo tập mới trong cùng đợt."
                    );
                }
            } else {
                return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Chế độ ánh xạ tập phim không hợp lệ.");
            }

            if (targetEntry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
                return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", "Tập phim đã lưu trữ (ARCHIVED).");
            }

            // Existing PUBLISHED episode with attached video -> strictly staged replacement with explicit confirmation
            if (targetEntry.getStatus() == ScreenPublicationStatus.PUBLISHED && targetEntry.getVideoMediaAssetId() != null) {
                if (!Boolean.TRUE.equals(item.confirmStagedReplacement())) {
                    return BulkIntakeItemOutcome.failed(
                            rowKey, relPath, "REPLACEMENT_CONFIRMATION_REQUIRED",
                            "Tập đã xuất bản video — yêu cầu xác nhận thay thế có kiểm soát."
                    );
                }
                if (videoReplacementUseCase == null || !stagedReplacementEnabled) {
                    return BulkIntakeItemOutcome.failed(
                            rowKey, relPath, "VALIDATION_FAILED",
                            "Tính năng thay thế video cho tập đã xuất bản hiện đang tắt."
                    );
                }
                ReplacementOperationResult repl = videoReplacementUseCase.stageReplacement(new StageVideoReplacementCommand(
                        title.getId(),
                        targetEntry.getId(),
                        idempotencyKey,
                        relPath,
                        "zh",
                        "Âm thanh gốc",
                        null,
                        null,
                        null,
                        true,
                        false,
                        null,
                        actorPrincipal,
                        renditions,
                        encodingProfile
                ));
                String status = repl.inProgressAccepted() ? "ALREADY_QUEUED" : "ACCEPTED";
                return new BulkIntakeItemOutcome(
                        rowKey,
                        relPath,
                        status,
                        targetEntry.getId(),
                        targetEntry.getTitle(),
                        targetEntry.getNumber(),
                        false,
                        repl.replacement().candidateVideoMediaAssetId(),
                        repl.replacement().packagingJobId(),
                        repl.replacement().status(),
                        "/admin/screen/titles/" + title.getId() + "/entries/" + targetEntry.getId(),
                        repl.inProgressAccepted()
                                ? "Bản thay thế có kiểm soát đã tồn tại trong hàng đợi."
                                : "Đã tạo bản thay thế có kiểm soát và đưa vào hàng đợi xử lý."
                );
            }

            // DRAFT episode (new or existing) or PUBLISHED episode with no video yet -> Local-First ingest.
            // Never silently replace an existing attached video on retry: when replaceDraftVideo is false,
            // ManageScreenEntryLocalFirstIngestUseCase reconciles an identical source (path+size+SHA-256)
            // idempotently and fails closed with ScreenEntryVideoAlreadyAttachedException for a different source.
            boolean replaceDraftVideo = targetEntry.getVideoMediaAssetId() != null
                    && Boolean.TRUE.equals(item.confirmStagedReplacement())
                    && !isAttachedToSameLocalSource(targetEntry.getVideoMediaAssetId(), relPath);
            LocalFirstVideoIngestResult res = localFirstIngestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                    title.getId(),
                    targetEntry.getId(),
                    relPath,
                    replaceDraftVideo,
                    targetEntry.getVideoMediaAssetId(),
                    true,
                    "zh",
                    "Âm thanh gốc",
                    true,
                    true,
                    null,
                    null,
                    null,
                    renditions,
                    encodingProfile,
                    idempotencyKey
            ));
            String outcomeStr = res.packagingOutcome() != null ? res.packagingOutcome().outcome() : null;
            boolean alreadyQueued = outcomeStr != null
                    && ("REUSED_ACTIVE_JOB".equalsIgnoreCase(outcomeStr)
                        || "REPLAYED_BY_IDEMPOTENCY_KEY".equalsIgnoreCase(outcomeStr)
                        || "ALREADY_READY".equalsIgnoreCase(outcomeStr));
            return new BulkIntakeItemOutcome(
                    rowKey,
                    relPath,
                    alreadyQueued ? "ALREADY_QUEUED" : "ACCEPTED",
                    targetEntry.getId(),
                    targetEntry.getTitle(),
                    targetEntry.getNumber(),
                    createdNewEntry,
                    res.videoMediaAssetId(),
                    res.packagingOutcome() != null ? res.packagingOutcome().jobId() : null,
                    res.packagingOutcome() != null ? res.packagingOutcome().jobStatus() : null,
                    "/admin/screen/titles/" + title.getId() + "/entries/" + targetEntry.getId(),
                    alreadyQueued
                            ? "Tác vụ cho tập này đã có trong hàng đợi."
                            : (createdNewEntry ? "Đã tạo tập mới và đưa vào hàng đợi xử lý." : "Đã gắn nguồn và đưa vào hàng đợi xử lý.")
            );
        } catch (ScreenEntryVideoAlreadyAttachedException ex) {
            return BulkIntakeItemOutcome.failed(
                    rowKey, relPath, "CONFLICTING_ACTIVE_JOB",
                    "Tập này đã được gắn một tệp video nguồn khác — không tự động ghi đè khi gửi lại."
            );
        } catch (ScreenHybridPackagingConflictException | ScreenEntryVideoConflictException | ScreenVideoReplacementConflictException ex) {
            return BulkIntakeItemOutcome.failed(rowKey, relPath, "CONFLICTING_ACTIVE_JOB", sanitizeMessage(ex.getMessage()));
        } catch (ScreenInvalidHlsRenditionSelectionException | IllegalArgumentException ex) {
            return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", sanitizeMessage(ex.getMessage()));
        } catch (ScreenVideoReplacementDisabledException ex) {
            return BulkIntakeItemOutcome.failed(rowKey, relPath, "VALIDATION_FAILED", sanitizeMessage(ex.getMessage()));
        } catch (BaseApplicationException ex) {
            String code = ex.getErrorCode() != null && ex.getErrorCode().toUpperCase(Locale.ROOT).contains("NOT_FOUND")
                    ? "SOURCE_UNAVAILABLE"
                    : "VALIDATION_FAILED";
            return BulkIntakeItemOutcome.failed(rowKey, relPath, code, sanitizeMessage(ex.getMessage()));
        } catch (RuntimeException ex) {
            return BulkIntakeItemOutcome.failed(rowKey, relPath, "FAILED", sanitizeMessage(ex.getMessage()));
        }
    }

    private ScreenTitle requireMutableTitle(UUID titleId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        ScreenTitle title = titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        if (title.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Không thể thêm video hàng loạt cho tựa phim đã lưu trữ (ARCHIVED).");
        }
        return title;
    }

    private void requireLocalFirstEnabled() {
        if (!localFirstSourcePort.isLocalFirstEnabled()) {
            throw new ScreenLocalFirstDisabledException("Tính năng nguồn cục bộ (Local-First) hiện đang tắt trên máy chủ.");
        }
    }

    private List<ScreenEntry> sortedTitleEntries(UUID titleId) {
        List<ScreenEntry> entries = new ArrayList<>(entryRepository.findByTitleId(titleId));
        entries.sort(Comparator
                .comparing((ScreenEntry e) -> e.getNumber() != null ? e.getNumber() : Integer.MAX_VALUE)
                .thenComparing(e -> e.getTitle() != null ? e.getTitle() : "", ScreenBulkEpisodeFilenameParser.NATURAL_COMPARATOR));
        return entries;
    }

    private Map<String, LocalSourceCandidateView> indexAvailableVideoSources() {
        Map<String, LocalSourceCandidateView> byPath = new LinkedHashMap<>();
        for (LocalSourceCandidateView c : localFirstSourcePort.listLocalSources("VIDEO")) {
            if (c != null && c.relativePath() != null) {
                byPath.put(c.relativePath(), c);
            }
        }
        return byPath;
    }

    private Map<UUID, ScreenEntry> indexEntriesById(UUID titleId) {
        Map<UUID, ScreenEntry> map = new LinkedHashMap<>();
        for (ScreenEntry e : entryRepository.findByTitleId(titleId)) {
            map.put(e.getId(), e);
        }
        return map;
    }

    private Map<Integer, ScreenEntry> indexUniqueEpisodesByNumber(Iterable<ScreenEntry> entries) {
        Map<Integer, ScreenEntry> byNum = new HashMap<>();
        for (ScreenEntry e : entries) {
            if (e.getType() == ScreenEntryType.EPISODE && e.getNumber() != null && e.getNumber() > 0) {
                byNum.putIfAbsent(e.getNumber(), e);
            }
        }
        return byNum;
    }

    private Map<Integer, List<ScreenEntry>> indexAllEpisodesByNumber(Iterable<ScreenEntry> entries) {
        Map<Integer, List<ScreenEntry>> byNum = new HashMap<>();
        for (ScreenEntry e : entries) {
            if (e.getType() == ScreenEntryType.EPISODE && e.getNumber() != null && e.getNumber() > 0) {
                byNum.computeIfAbsent(e.getNumber(), k -> new ArrayList<>()).add(e);
            }
        }
        return byNum;
    }

    private boolean isAttachedToSameLocalSource(UUID videoMediaAssetId, String relativePath) {
        if (videoMediaAssetId == null || relativePath == null || relativePath.isBlank()) {
            return false;
        }
        return localFirstSourcePort.inspectLocalFirstAsset(videoMediaAssetId)
                .map(LocalFirstAssetSnapshot::relativePath)
                .map(p -> p != null && p.trim().equals(relativePath.trim()))
                .orElse(false);
    }

    private static List<String> normalizeRenditionsOrNull(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of("2160p");
        }
        try {
            String csv = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(raw);
            return ScreenRequestedRenditions.toCanonicalListOrNull(csv);
        } catch (IllegalArgumentException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(ex.getMessage(), raw, List.of("2160p", "1080p", "720p"));
        }
    }

    private static List<String> normalizeRenditionsOrFallback(List<String> rowOverride, List<String> batchDefault) {
        if (rowOverride != null && !rowOverride.isEmpty()) {
            return normalizeRenditionsOrNull(rowOverride);
        }
        return batchDefault;
    }

    private static String normalizeProfileOrDefault(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_EFFICIENT_PROFILE;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_PROFILES.contains(norm)) {
            throw new IllegalArgumentException("Hồ sơ mã hóa không được hỗ trợ: " + raw);
        }
        return norm;
    }

    private static String truncateKey(String raw, int maxLen) {
        return raw.length() <= maxLen ? raw : raw.substring(0, maxLen);
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Không thể xử lý mục này.";
        }
        String clean = raw.replaceAll("[A-Za-z]:\\\\[^\\s\"'<>|]+", "[local-media]")
                .replaceAll("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*", "[local-media]")
                .replaceAll("\\s{2,}", " ")
                .trim();
        return clean.length() > 240 ? clean.substring(0, 237) + "..." : clean;
    }

    private static ExistingEpisodeOptionView toEntryOption(ScreenEntry e) {
        return new ExistingEpisodeOptionView(
                e.getId(),
                e.getType().name(),
                e.getNumber(),
                e.getTitle(),
                e.getSlug(),
                e.getStatus().name(),
                e.getVideoMediaAssetId() != null
        );
    }

    public record ExistingEpisodeOptionView(
            UUID entryId,
            String type,
            Integer episodeNumber,
            String title,
            String slug,
            String status,
            boolean hasAttachedVideo
    ) {
    }

    public record DiscoveredSourceSuggestionView(
            String relativePath,
            String filename,
            long sizeBytes,
            long lastModifiedEpochMs,
            Integer suggestedSeasonNumber,
            Integer suggestedEpisodeNumber,
            boolean specialEpisode,
            String confidence,
            String suggestedTargetMode,
            UUID suggestedEntryId,
            String suggestedNewEpisodeTitle,
            boolean requiresReplacementConfirmation,
            String diagnosticNote
    ) {
    }

    public record BulkIntakeDiscoveryView(
            UUID titleId,
            String titleName,
            String titleStructure,
            boolean localFirstEnabled,
            boolean stagedReplacementEnabled,
            String defaultEncodingProfile,
            int maxBatchItems,
            List<ExistingEpisodeOptionView> existingEntries,
            List<DiscoveredSourceSuggestionView> sources
    ) {
    }

    public record BulkIntakeItemInput(
            String rowKey,
            String relativePath,
            String targetMode,
            UUID targetEntryId,
            Integer createEpisodeNumber,
            String createEpisodeTitle,
            Boolean confirmStagedReplacement,
            List<String> requestedRenditions,
            String encodingProfile,
            String idempotencyKey
    ) {
    }

    public record BulkIntakeBatchRequest(
            String batchIdempotencyKey,
            String defaultEncodingProfile,
            List<String> defaultRequestedRenditions,
            List<BulkIntakeItemInput> items
    ) {
    }

    public record BulkIntakePreviewRow(
            String rowKey,
            String relativePath,
            Long sourceSizeBytes,
            String targetMode,
            UUID targetEntryId,
            Integer episodeNumber,
            String episodeTitle,
            List<String> effectiveRenditions,
            String effectiveEncodingProfile,
            boolean valid,
            String statusCode,
            String message
    ) {
    }

    public record BulkIntakePreviewResult(
            UUID titleId,
            int totalSelected,
            int validCount,
            int invalidOrAmbiguousCount,
            int duplicateCount,
            int existingPublishedCount,
            int episodesToCreateCount,
            long totalEstimatedSourceBytes,
            List<BulkIntakePreviewRow> rows
    ) {
    }

    public record BulkIntakeItemOutcome(
            String rowKey,
            String relativePath,
            String status,
            UUID entryId,
            String entryTitle,
            Integer episodeNumber,
            boolean createdNewEntry,
            UUID videoMediaAssetId,
            UUID packagingJobId,
            String packagingJobStatus,
            String episodeAdminUrl,
            String message
    ) {
        static BulkIntakeItemOutcome failed(String rowKey, String relPath, String status, String message) {
            return new BulkIntakeItemOutcome(rowKey, relPath, status, null, null, null, false, null, null, null, null, message);
        }
    }

    public record BulkIntakeSubmitResult(
            UUID titleId,
            int totalSubmitted,
            int acceptedCount,
            int alreadyQueuedCount,
            int failedCount,
            List<BulkIntakeItemOutcome> items
    ) {
    }
}
