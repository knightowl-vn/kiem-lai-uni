package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryVideoBinding;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort.ReplacementAccountingLink;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort.ReplacementStatusCounts;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.JobStatusSummaryView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueueJobView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueuePageView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkerAndQueueSummaryView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkspacePackagingWindowView;
import com.universe.screen.application.ports.ScreenSourceIntakePort;
import com.universe.screen.application.ports.ScreenSourceIntakePort.IntakeWorkspaceCountsView;
import com.universe.screen.application.ports.ScreenSourceIntakePort.SourceIntakeItemView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthOverview;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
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
import java.util.regex.Pattern;

/**
 * Screen-owned application-layer read coordinator for the unified Screen Media Operations
 * Workspace ({@code GET /admin/screen/media-operations/api/workspace} and SSR page load).
 *
 * <p>Architectural &amp; Performance Invariants (MS08-MEDIA-UX-TIMELINE02 + CORRECTIVE01):
 * <ul>
 *   <li>Correlates {@code INTAKE}, {@code PACKAGING_JOB}, and {@code STAGED_REPLACEMENT} strictly
 *       through authoritative persisted UUID links ({@code intake.packagingJobId},
 *       {@code replacement.packagingJobId}) — never by episode ID, candidate asset ID fallback,
 *       filename, or timestamp similarity.</li>
 *   <li>Zero N+1 queries and zero full-history materialization: bounded operational/history queries
 *       with flat {@code IN (...)} batch enrichment for titles, entries, intakes, and replacements.</li>
 *   <li>Single consistent Worker Health snapshot per workspace refresh; never fabricates live
 *       transfer or healthy worker status when telemetry is missing, stale, or offline.</li>
 *   <li>Zero external I/O (no Web-to-Kali HTTP probes, no R2 calls, no disk scans).</li>
 * </ul>
 */
@Service
public class GetScreenMediaWorkspaceUseCase {

    private static final Logger log = LoggerFactory.getLogger(GetScreenMediaWorkspaceUseCase.class);
    private static final Duration RECENT_COMPLETED_WINDOW = Duration.ofHours(24);
    private static final int MAX_PAGE_SIZE = 50;
    private static final int MAX_OPERATIONAL_IN_MEMORY_WINDOW = 200;
    private static final int DEFAULT_HISTORY_LIMIT = 20;
    private static final int MAX_HISTORY_LIMIT = 50;
    private static final int MAX_JOB_MERGE_WINDOW = 200;
    private static final int MAX_SEARCH_ENTRY_LIMIT = 200;
    private static final int MAX_ACCOUNTING_LINK_WINDOW = 500;

    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"'<>|]+");
    private static final Pattern UNIX_ABSOLUTE_PATH = Pattern.compile("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*");
    private static final Pattern UUID_PATTERN = Pattern.compile("\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b", Pattern.CASE_INSENSITIVE);

    private final ScreenMediaOperationsPort mediaOperationsPort;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenSourceIntakePort sourceIntakePort;
    private final ScreenWorkerHealthPort workerHealthPort;
    private final ClockPort clockPort;

    @Autowired
    public GetScreenMediaWorkspaceUseCase(
            ScreenMediaOperationsPort mediaOperationsPort,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenTitleRepositoryPort titleRepository,
            @Autowired(required = false) ScreenSourceIntakePort sourceIntakePort,
            @Autowired(required = false) ScreenWorkerHealthPort workerHealthPort,
            @Autowired(required = false) ClockPort clockPort
    ) {
        this.mediaOperationsPort = Objects.requireNonNull(mediaOperationsPort, "mediaOperationsPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.replacementRepository = Objects.requireNonNull(replacementRepository, "replacementRepository cannot be null.");
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.sourceIntakePort = sourceIntakePort;
        this.workerHealthPort = workerHealthPort;
        this.clockPort = clockPort != null ? clockPort : Instant::now;
    }

    @Transactional(readOnly = true)
    public ScreenMediaWorkspaceView getWorkspace(
            String statusFilter,
            String searchQuery,
            int page,
            int size,
            int historyLimit
    ) {
        return getWorkspace(statusFilter, searchQuery, page, size, historyLimit, true);
    }

    @Transactional(readOnly = true)
    public ScreenMediaWorkspaceView getWorkspace(
            String statusFilter,
            String searchQuery,
            int page,
            int size,
            int historyLimit,
            boolean includeHistory
    ) {
        Instant now = clockPort.now();
        Instant recentCutoff = now.minus(RECENT_COMPLETED_WINDOW);
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(MAX_PAGE_SIZE, size));
        int safeHistoryLimit = Math.max(1, Math.min(MAX_HISTORY_LIMIT, historyLimit > 0 ? historyLimit : DEFAULT_HISTORY_LIMIT));
        String normalizedFilter = normalizeFilter(statusFilter);
        String trimmedQuery = searchQuery != null ? searchQuery.trim() : "";
        boolean hasSearch = !trimmedQuery.isEmpty();

        // 1. Single-query bounded search resolution (derives both entryIds and attached videoAssetIds in 1 SQL)
        Set<UUID> matchedEntryIds = null;
        List<UUID> searchAssetIds = null;
        boolean entrySearchHitCap = false;
        if (hasSearch) {
            List<EntryVideoBinding> matchedBindings = entryRepository.findEntryVideoBindingsMatchingSearch(
                    trimmedQuery, MAX_SEARCH_ENTRY_LIMIT
            );
            List<EntryVideoBinding> safeBindings = matchedBindings != null ? matchedBindings : List.of();
            entrySearchHitCap = safeBindings.size() >= MAX_SEARCH_ENTRY_LIMIT;
            Set<UUID> eIds = new LinkedHashSet<>();
            Set<UUID> aIds = new LinkedHashSet<>();
            for (EntryVideoBinding b : safeBindings) {
                if (b == null) continue;
                eIds.add(b.entryId());
                if (b.videoMediaAssetId() != null) {
                    aIds.add(b.videoMediaAssetId());
                }
            }
            matchedEntryIds = eIds;
            searchAssetIds = new ArrayList<>(aIds);
        }

        // 2. Global aggregate counts (bounded SQL GROUP BY / NOT EXISTS — zero full-history materialization)
        IntakeWorkspaceCountsView intakeCounts = sourceIntakePort != null
                ? sourceIntakePort.summarizeWorkspaceIntakeCounts(recentCutoff)
                : IntakeWorkspaceCountsView.empty();
        ReplacementStatusCounts replacementCounts = replacementRepository.summarizeStatusCounts(recentCutoff);

        // 3. Bounded operational non-job candidates (count-gated; SQL-side search-filtered when searching)
        boolean hasOperationalIntakes = (intakeCounts.activeValidatingCount()
                + intakeCounts.waitingTransferOrClaimCount()
                + intakeCounts.unresolvedFailedCount()) > 0L;
        List<SourceIntakeItemView> operationalIntakes;
        if (sourceIntakePort != null && hasOperationalIntakes) {
            operationalIntakes = hasSearch
                    ? sourceIntakePort.listOperationalAndUnresolvedIntakesMatchingSearch(
                            matchedEntryIds, trimmedQuery, MAX_OPERATIONAL_IN_MEMORY_WINDOW)
                    : sourceIntakePort.listOperationalAndUnresolvedIntakes(MAX_OPERATIONAL_IN_MEMORY_WINDOW);
            if (operationalIntakes == null) operationalIntakes = List.of();
        } else {
            operationalIntakes = List.of();
        }

        boolean hasActiveReplacements = (replacementCounts.stagedCount()
                + replacementCounts.packagingCount()
                + replacementCounts.readyForCutoverCount()) > 0L;
        List<ScreenEntryVideoReplacement> activeReplacements;
        if (hasActiveReplacements) {
            activeReplacements = hasSearch
                    ? replacementRepository.findActiveReplacementsMatchingSearch(
                            matchedEntryIds, trimmedQuery, MAX_OPERATIONAL_IN_MEMORY_WINDOW)
                    : replacementRepository.findActiveReplacements(MAX_OPERATIONAL_IN_MEMORY_WINDOW);
            if (activeReplacements == null) activeReplacements = List.of();
        } else {
            activeReplacements = List.of();
        }

        boolean hasFailedReplacements = replacementCounts.failedCount() > 0L;
        boolean needFailedReplacements = hasFailedReplacements
                && ("ALL".equals(normalizedFilter) || "FAILED".equals(normalizedFilter));
        List<ScreenEntryVideoReplacement> failedReplacements;
        if (needFailedReplacements) {
            failedReplacements = hasSearch
                    ? replacementRepository.findFailedReplacementsMatchingSearch(
                            matchedEntryIds, trimmedQuery, MAX_OPERATIONAL_IN_MEMORY_WINDOW)
                    : replacementRepository.findFailedReplacements(MAX_OPERATIONAL_IN_MEMORY_WINDOW);
            if (failedReplacements == null) failedReplacements = List.of();
        } else {
            failedReplacements = List.of();
        }

        List<SourceIntakeItemView> recentRelocationsNoJob;
        if (sourceIntakePort != null
                && intakeCounts.recentRelocationWithoutJobCount() > 0L
                && ("ALL".equals(normalizedFilter) || "COMPLETED".equals(normalizedFilter))) {
            recentRelocationsNoJob = hasSearch
                    ? sourceIntakePort.listRecentRelocationsWithoutJobMatchingSearch(
                            recentCutoff, matchedEntryIds, trimmedQuery, MAX_OPERATIONAL_IN_MEMORY_WINDOW)
                    : sourceIntakePort.listRecentRelocationsWithoutJob(recentCutoff, safeHistoryLimit);
            if (recentRelocationsNoJob == null) recentRelocationsNoJob = List.of();
        } else {
            recentRelocationsNoJob = List.of();
        }

        // 4. Fetch exact linked packaging jobs for active & failed replacements in 1 PK IN-query (zero N+1)
        Set<UUID> replacementJobIds = new LinkedHashSet<>();
        for (ScreenEntryVideoReplacement repl : activeReplacements) {
            if (repl.getPackagingJobId() != null) {
                replacementJobIds.add(repl.getPackagingJobId());
            }
        }
        for (ScreenEntryVideoReplacement repl : failedReplacements) {
            if (repl.getPackagingJobId() != null) {
                replacementJobIds.add(repl.getPackagingJobId());
            }
        }
        Map<UUID, MediaQueueJobView> replacementJobsById = new HashMap<>();
        if (!replacementJobIds.isEmpty()) {
            for (MediaQueueJobView j : mediaOperationsPort.findJobsByIds(replacementJobIds)) {
                if (j != null && j.jobId() != null) {
                    replacementJobsById.put(j.jobId(), j);
                }
            }
        }

        // 5. Fetch dedicated bounded packaging job window (up to 200; overflow-safe; zero redundant worker-node query)
        String jobFilter = mapToJobFilter(normalizedFilter);
        long requestedEnd = ((long) safePage + 1L) * (long) safeSize;
        long rawNeeded = Math.max((long) safeSize, requestedEnd + (long) activeReplacements.size() + (long) safeSize);
        int neededFromJobs = (int) Math.min((long) MAX_JOB_MERGE_WINDOW, rawNeeded);

        Collection<UUID> effectiveJobSearchAssets = searchAssetIds;
        if (hasSearch && matchedEntryIds != null) {
            Set<UUID> expandedAssets = new LinkedHashSet<>(searchAssetIds != null ? searchAssetIds : List.of());
            for (ScreenEntryVideoReplacement r : activeReplacements) {
                if (r.getCandidateVideoMediaAssetId() != null) {
                    expandedAssets.add(r.getCandidateVideoMediaAssetId());
                }
            }
            for (ScreenEntryVideoReplacement r : failedReplacements) {
                if (r.getCandidateVideoMediaAssetId() != null) {
                    expandedAssets.add(r.getCandidateVideoMediaAssetId());
                }
            }
            effectiveJobSearchAssets = expandedAssets;
        }
        WorkspacePackagingWindowView jobWindow = fetchWorkspacePackagingWindow(
                jobFilter,
                effectiveJobSearchAssets,
                neededFromJobs
        );

        // 6. Single-pass Worker Health snapshot reusing jobWindow.waitingCount() (eliminates duplicate SQL GROUP BY)
        WorkerHealthPanelView workerPanel = readWorkerHealth(now, jobWindow.waitingCount());
        boolean workerOfflineOrStale = isWorkerOfflineOrStale(workerPanel);

        // 7. Exact deduplicated summary counters via authoritative replacement accounting links (up to 500)
        long totalRelevantReplacements = replacementCounts.stagedCount()
                + replacementCounts.packagingCount()
                + replacementCounts.readyForCutoverCount()
                + replacementCounts.failedCount()
                + replacementCounts.recentCutoverCommittedCount();
        List<ReplacementAccountingLink> accountingLinks = List.of();
        Map<UUID, JobStatusSummaryView> accountingJobStatusById = new HashMap<>();
        boolean replacementAccountingExact = true;
        if (totalRelevantReplacements > 0L) {
            List<ReplacementAccountingLink> rawLinks = replacementRepository.findReplacementLinksForAccounting(
                    recentCutoff, MAX_ACCOUNTING_LINK_WINDOW
            );
            if (rawLinks != null && !rawLinks.isEmpty()) {
                accountingLinks = rawLinks;
            } else {
                List<ReplacementAccountingLink> fallbackLinks = new ArrayList<>();
                for (ScreenEntryVideoReplacement r : activeReplacements) {
                    fallbackLinks.add(new ReplacementAccountingLink(r.getId(), r.getStatus(), r.getPackagingJobId(), r.getCutoverAt()));
                }
                for (ScreenEntryVideoReplacement r : failedReplacements) {
                    fallbackLinks.add(new ReplacementAccountingLink(r.getId(), r.getStatus(), r.getPackagingJobId(), r.getCutoverAt()));
                }
                accountingLinks = fallbackLinks;
            }
            replacementAccountingExact = totalRelevantReplacements <= MAX_ACCOUNTING_LINK_WINDOW
                    && accountingLinks.size() >= totalRelevantReplacements;

            for (MediaQueueJobView j : replacementJobsById.values()) {
                accountingJobStatusById.put(j.jobId(), new JobStatusSummaryView(j.jobId(), j.status(), j.completedAt()));
            }
            for (MediaQueueJobView j : jobWindow.items()) {
                if (j != null && j.jobId() != null) {
                    accountingJobStatusById.putIfAbsent(j.jobId(), new JobStatusSummaryView(j.jobId(), j.status(), j.completedAt()));
                }
            }
            Set<UUID> missingAccountingJobIds = new LinkedHashSet<>();
            for (ReplacementAccountingLink link : accountingLinks) {
                if (link.packagingJobId() != null && !accountingJobStatusById.containsKey(link.packagingJobId())) {
                    missingAccountingJobIds.add(link.packagingJobId());
                }
            }
            if (!missingAccountingJobIds.isEmpty()) {
                List<JobStatusSummaryView> extraSummaries = mediaOperationsPort.summarizeJobStatusesByIds(missingAccountingJobIds);
                if (extraSummaries != null) {
                    for (JobStatusSummaryView s : extraSummaries) {
                        if (s != null && s.jobId() != null) {
                            accountingJobStatusById.put(s.jobId(), s);
                        }
                    }
                }
            }
        }

        SummaryAccountingResult summaryAccounting = computeSummaryCounts(
                jobWindow,
                intakeCounts,
                replacementCounts,
                accountingLinks,
                accountingJobStatusById,
                recentCutoff,
                hasSearch,
                replacementAccountingExact
        );
        WorkspaceSummaryView summary = summaryAccounting.summary();

        // 8. Optional bounded history sources (skipped on collapsed background poll ticks to save SQL round trips)
        boolean hasTerminalReplacements = (replacementCounts.terminalHistoryCount() + replacementCounts.failedCount()) > 0L;
        List<SourceIntakeItemView> historyIntakes = List.of();
        List<ScreenEntryVideoReplacement> terminalReplacements = List.of();
        Map<UUID, MediaQueueJobView> verifiedExtraJobsById = new HashMap<>(replacementJobsById);
        for (MediaQueueJobView j : jobWindow.items()) {
            if (j != null && j.jobId() != null) verifiedExtraJobsById.put(j.jobId(), j);
        }
        if (includeHistory) {
            historyIntakes = (sourceIntakePort != null && intakeCounts.historyCount() > 0L)
                    ? sourceIntakePort.listRecentHistoryIntakes(safeHistoryLimit)
                    : List.of();
            if (historyIntakes == null) historyIntakes = List.of();
            terminalReplacements = hasTerminalReplacements
                    ? replacementRepository.findRecentTerminalReplacements(safeHistoryLimit)
                    : List.of();
            if (terminalReplacements == null) terminalReplacements = List.of();

            Set<UUID> missingCandidateHistoryJobIds = new LinkedHashSet<>();
            for (SourceIntakeItemView hi : historyIntakes) {
                if ("PACKAGING_JOB_CREATED".equals(hi.status())
                        && hi.packagingJobId() != null
                        && !verifiedExtraJobsById.containsKey(hi.packagingJobId())) {
                    missingCandidateHistoryJobIds.add(hi.packagingJobId());
                }
            }
            if (!missingCandidateHistoryJobIds.isEmpty()) {
                for (MediaQueueJobView j : mediaOperationsPort.findJobsByIds(missingCandidateHistoryJobIds)) {
                    if (j != null && j.jobId() != null) verifiedExtraJobsById.put(j.jobId(), j);
                }
            }
        }

        // 9. Batch-resolve intake lineage for visible packaging jobs (1 indexed IN-query)
        Set<UUID> pageJobIds = new LinkedHashSet<>();
        for (MediaQueueJobView j : jobWindow.items()) {
            if (j != null && j.jobId() != null) pageJobIds.add(j.jobId());
        }
        pageJobIds.addAll(replacementJobIds);
        Map<UUID, SourceIntakeItemView> intakeByJobId = new HashMap<>();
        if (sourceIntakePort != null && !pageJobIds.isEmpty()) {
            for (SourceIntakeItemView linked : sourceIntakePort.findByPackagingJobIdIn(pageJobIds)) {
                if (linked != null && linked.packagingJobId() != null) {
                    intakeByJobId.putIfAbsent(linked.packagingJobId(), linked);
                }
            }
        }

        // 10. Batch-resolve replacements owning a job STRICTLY by authoritative persisted packagingJobId
        //     (NO candidateVideoMediaAssetId fallback — distinct jobs on the same asset are never suppressed!)
        Map<UUID, ScreenEntryVideoReplacement> replacementByJobId = new HashMap<>();
        for (ScreenEntryVideoReplacement r : activeReplacements) {
            if (r.getPackagingJobId() != null) replacementByJobId.put(r.getPackagingJobId(), r);
        }
        for (ScreenEntryVideoReplacement r : failedReplacements) {
            if (r.getPackagingJobId() != null) replacementByJobId.putIfAbsent(r.getPackagingJobId(), r);
        }
        for (ScreenEntryVideoReplacement r : terminalReplacements) {
            if (r.getPackagingJobId() != null) replacementByJobId.putIfAbsent(r.getPackagingJobId(), r);
        }
        Set<UUID> unmappedJobIds = new LinkedHashSet<>();
        for (UUID jid : pageJobIds) {
            if (!replacementByJobId.containsKey(jid)) {
                unmappedJobIds.add(jid);
            }
        }
        if (!unmappedJobIds.isEmpty() && (hasActiveReplacements || hasTerminalReplacements)) {
            for (ScreenEntryVideoReplacement r : replacementRepository.findByPackagingJobIdIn(unmappedJobIds)) {
                if (r.getPackagingJobId() != null) replacementByJobId.putIfAbsent(r.getPackagingJobId(), r);
            }
        }

        // 11. Batch-resolve all ScreenEntry & ScreenTitle metadata in flat IN-queries (ZERO N+1!)
        Set<UUID> allAssetIds = new LinkedHashSet<>();
        Set<UUID> allEntryIds = new LinkedHashSet<>();
        Set<UUID> allTitleIds = new LinkedHashSet<>();

        for (MediaQueueJobView j : jobWindow.items()) {
            if (j.assetId() != null) allAssetIds.add(j.assetId());
        }
        for (SourceIntakeItemView i : operationalIntakes) {
            if (i.entryId() != null) allEntryIds.add(i.entryId());
            if (i.titleId() != null) allTitleIds.add(i.titleId());
            if (i.mediaAssetId() != null) allAssetIds.add(i.mediaAssetId());
        }
        for (SourceIntakeItemView i : recentRelocationsNoJob) {
            if (i.entryId() != null) allEntryIds.add(i.entryId());
            if (i.titleId() != null) allTitleIds.add(i.titleId());
        }
        for (SourceIntakeItemView i : historyIntakes) {
            if (i.entryId() != null) allEntryIds.add(i.entryId());
            if (i.titleId() != null) allTitleIds.add(i.titleId());
        }
        for (ScreenEntryVideoReplacement r : activeReplacements) {
            if (r.getScreenEntryId() != null) allEntryIds.add(r.getScreenEntryId());
        }
        for (ScreenEntryVideoReplacement r : failedReplacements) {
            if (r.getScreenEntryId() != null) allEntryIds.add(r.getScreenEntryId());
        }
        for (ScreenEntryVideoReplacement r : terminalReplacements) {
            if (r.getScreenEntryId() != null) allEntryIds.add(r.getScreenEntryId());
        }
        for (ScreenEntryVideoReplacement r : replacementByJobId.values()) {
            if (r.getScreenEntryId() != null) allEntryIds.add(r.getScreenEntryId());
        }

        Map<UUID, ScreenEntry> entryById = new LinkedHashMap<>();
        Map<UUID, ScreenEntry> entryByAssetId = new LinkedHashMap<>();
        if (!allAssetIds.isEmpty()) {
            for (ScreenEntry e : entryRepository.findByVideoMediaAssetIdIn(allAssetIds)) {
                entryById.put(e.getId(), e);
                if (e.getVideoMediaAssetId() != null) {
                    entryByAssetId.putIfAbsent(e.getVideoMediaAssetId(), e);
                }
            }
        }
        Set<UUID> missingEntryIds = new LinkedHashSet<>();
        for (UUID eid : allEntryIds) {
            if (!entryById.containsKey(eid)) missingEntryIds.add(eid);
        }
        if (!missingEntryIds.isEmpty()) {
            for (ScreenEntry e : entryRepository.findAllByIdIn(missingEntryIds)) {
                entryById.put(e.getId(), e);
                if (e.getVideoMediaAssetId() != null) {
                    entryByAssetId.putIfAbsent(e.getVideoMediaAssetId(), e);
                }
            }
        }
        for (ScreenEntry e : entryById.values()) {
            if (e.getTitleId() != null) allTitleIds.add(e.getTitleId());
        }
        Map<UUID, ScreenTitle> titlesById = allTitleIds.isEmpty()
                ? Map.of()
                : titleRepository.findTitlesByIds(allTitleIds);

        // 12. Build unified operational candidate list (deduplicated strictly by authoritative UUID links)
        List<RankedOperation> candidates = new ArrayList<>();
        Set<UUID> consumedJobIdsByReplacement = new LinkedHashSet<>();
        int consumedSucceededJobCount = 0;

        // 12a. Active staged replacements (merged with exact linked packagingJobId)
        for (ScreenEntryVideoReplacement repl : activeReplacements) {
            MediaQueueJobView linkedJob = repl.getPackagingJobId() != null
                    ? replacementJobsById.get(repl.getPackagingJobId())
                    : null;
            if (linkedJob != null && linkedJob.jobId() != null) {
                if (consumedJobIdsByReplacement.add(linkedJob.jobId()) && "SUCCEEDED".equals(linkedJob.status())) {
                    consumedSucceededJobCount++;
                }
            }
            SourceIntakeItemView linkedIntake = repl.getPackagingJobId() != null
                    ? intakeByJobId.get(repl.getPackagingJobId())
                    : null;
            ScreenEntry entry = entryById.get(repl.getScreenEntryId());
            ScreenTitle title = entry != null ? titlesById.get(entry.getTitleId()) : null;
            if (hasSearch && !matchesSearch(trimmedQuery, matchedEntryIds, repl.getScreenEntryId(), entry, title, repl.getCandidateVideoRelativePath(), null)) {
                continue;
            }
            RankedOperation op = buildReplacementOperation(repl, linkedJob, linkedIntake, entry, title, workerOfflineOrStale);
            if (matchesFilter(normalizedFilter, op.bucket(), op.view().operatorStatusCode())) {
                candidates.add(op);
            }
        }

        // 12b. Failed replacements without an equivalent FAILED packaging job (keeps standalone & post-packaging replacement failures visible!)
        int standaloneFailedReplCount = 0;
        if ("ALL".equals(normalizedFilter) || "FAILED".equals(normalizedFilter)) {
            Set<UUID> seenFailedReplIds = new LinkedHashSet<>();
            List<ScreenEntryVideoReplacement> allFailedSource = new ArrayList<>(failedReplacements);
            if (allFailedSource.isEmpty() && !terminalReplacements.isEmpty()) {
                for (ScreenEntryVideoReplacement tr : terminalReplacements) {
                    if (tr.getStatus() == ScreenVideoReplacementStatus.FAILED) {
                        allFailedSource.add(tr);
                    }
                }
            }
            for (ScreenEntryVideoReplacement repl : allFailedSource) {
                if (repl.getStatus() != ScreenVideoReplacementStatus.FAILED || !seenFailedReplIds.add(repl.getId())) {
                    continue;
                }
                MediaQueueJobView linkedJob = repl.getPackagingJobId() != null
                        ? verifiedExtraJobsById.get(repl.getPackagingJobId())
                        : null;
                if (linkedJob != null && "FAILED".equals(linkedJob.status())) {
                    // Already represented via its failed packaging job (avoid duplicate failure row)
                    continue;
                }
                if (linkedJob != null && linkedJob.jobId() != null && "SUCCEEDED".equals(linkedJob.status())) {
                    if (consumedJobIdsByReplacement.add(linkedJob.jobId())) {
                        consumedSucceededJobCount++;
                    }
                }
                ScreenEntry entry = entryById.get(repl.getScreenEntryId());
                ScreenTitle title = entry != null ? titlesById.get(entry.getTitleId()) : null;
                if (hasSearch && !matchesSearch(trimmedQuery, matchedEntryIds, repl.getScreenEntryId(), entry, title, repl.getCandidateVideoRelativePath(), null)) {
                    continue;
                }
                SourceIntakeItemView linkedIntake = repl.getPackagingJobId() != null
                        ? intakeByJobId.get(repl.getPackagingJobId())
                        : null;
                candidates.add(buildReplacementOperation(repl, linkedJob, linkedIntake, entry, title, workerOfflineOrStale));
                standaloneFailedReplCount++;
            }
        }

        // 12c. Operational & unresolved failed intakes
        for (SourceIntakeItemView intake : operationalIntakes) {
            if (intake.resolved()) {
                continue;
            }
            ScreenEntry entry = intake.entryId() != null ? entryById.get(intake.entryId()) : null;
            ScreenTitle title = entry != null
                    ? titlesById.get(entry.getTitleId())
                    : (intake.titleId() != null ? titlesById.get(intake.titleId()) : null);
            if (hasSearch && !matchesSearch(trimmedQuery, matchedEntryIds, intake.entryId(), entry, title, intake.originalFilename(), intake.targetLabel())) {
                continue;
            }
            RankedOperation op = buildIntakeOperation(intake, entry, title, workerOfflineOrStale, false, null);
            if (matchesFilter(normalizedFilter, op.bucket(), op.view().operatorStatusCode())) {
                candidates.add(op);
            }
        }

        // 12d. Recent same-source relocations with no new packaging job (valid completed operations)
        for (SourceIntakeItemView reloc : recentRelocationsNoJob) {
            ScreenEntry entry = reloc.entryId() != null ? entryById.get(reloc.entryId()) : null;
            ScreenTitle title = entry != null
                    ? titlesById.get(entry.getTitleId())
                    : (reloc.titleId() != null ? titlesById.get(reloc.titleId()) : null);
            if (hasSearch && !matchesSearch(trimmedQuery, matchedEntryIds, reloc.entryId(), entry, title, reloc.originalFilename(), reloc.targetLabel())) {
                continue;
            }
            RankedOperation op = buildIntakeOperation(reloc, entry, title, workerOfflineOrStale, false, null);
            if (matchesFilter(normalizedFilter, op.bucket(), op.view().operatorStatusCode())) {
                candidates.add(op);
            }
        }

        // 12e. Packaging jobs (excluding jobs already represented by an exact active/failed STAGED_REPLACEMENT via packagingJobId)
        for (MediaQueueJobView job : jobWindow.items()) {
            if (job.jobId() != null && consumedJobIdsByReplacement.contains(job.jobId())) {
                continue;
            }
            ScreenEntryVideoReplacement repl = job.jobId() != null ? replacementByJobId.get(job.jobId()) : null;
            // If this exact job belongs to an active replacement outside the candidate window, skip duplication
            if (repl != null && repl.getStatus().isActive()) {
                continue;
            }
            ScreenEntry entry = job.assetId() != null ? entryByAssetId.get(job.assetId()) : null;
            if (entry == null && repl != null) {
                entry = entryById.get(repl.getScreenEntryId());
            }
            SourceIntakeItemView linkedIntake = job.jobId() != null ? intakeByJobId.get(job.jobId()) : null;
            if (entry == null && linkedIntake != null && linkedIntake.entryId() != null) {
                entry = entryById.get(linkedIntake.entryId());
            }
            ScreenTitle title = entry != null
                    ? titlesById.get(entry.getTitleId())
                    : (linkedIntake != null && linkedIntake.titleId() != null ? titlesById.get(linkedIntake.titleId()) : null);

            RankedOperation op = buildPackagingJobOperation(job, linkedIntake, repl, entry, title, workerOfflineOrStale);
            if (matchesFilter(normalizedFilter, op.bucket(), op.view().operatorStatusCode())) {
                candidates.add(op);
            }
        }

        // Deterministic sort: priorityRank ASC, sortTimestamp DESC, operationId DESC
        candidates.sort(RANKED_COMPARATOR);

        long nonJobCandidateCount = candidates.stream()
                .filter(c -> !"PACKAGING_JOB".equals(c.view().operationType()))
                .count();
        long totalActiveReplCount = replacementCounts.stagedCount()
                + replacementCounts.packagingCount()
                + replacementCounts.readyForCutoverCount();
        long effectiveTotal = computeEffectiveTotal(
                normalizedFilter,
                hasSearch,
                candidates.size(),
                nonJobCandidateCount,
                jobWindow.totalElements(),
                summary,
                intakeCounts,
                Math.max(activeReplacements.size(), totalActiveReplCount),
                Math.max(standaloneFailedReplCount, summaryAccounting.extraReplNeedsAttention()),
                consumedJobIdsByReplacement.size(),
                consumedSucceededJobCount
        );

        // Overflow-safe pagination slice using long arithmetic
        long fromIdxLong = (long) safePage * (long) safeSize;
        int loadedCandidates = candidates.size();
        List<WorkspaceOperationView> pageItems;
        if (fromIdxLong >= loadedCandidates) {
            pageItems = List.of();
        } else {
            int fromIdx = (int) fromIdxLong;
            int toIdx = Math.min(loadedCandidates, fromIdx + safeSize);
            pageItems = candidates.subList(fromIdx, toIdx).stream().map(RankedOperation::view).toList();
        }
        // Compute true reachable ceiling across pages (bounded by MAX_JOB_MERGE_WINDOW + non-job candidate window,
        // NOT merely the current page's lazy job-fetch horizon!)
        long reachableJobsCap = Math.min(jobWindow.totalElements(), MAX_JOB_MERGE_WINDOW);
        long maxReachableLong = Math.min(
                effectiveTotal,
                Math.max((long) loadedCandidates, Math.max(0L, reachableJobsCap - (long) consumedJobIdsByReplacement.size()) + nonJobCandidateCount)
        );
        int reachableElements = (int) Math.min((long) Integer.MAX_VALUE, Math.max(0L, maxReachableLong));
        int reachablePages = reachableElements == 0 ? 0 : (int) Math.ceil((double) reachableElements / safeSize);
        int totalPages = effectiveTotal == 0L
                ? 0
                : (int) Math.min((long) Integer.MAX_VALUE, (effectiveTotal + (long) safeSize - 1L) / (long) safeSize);
        boolean paginationBounded = effectiveTotal > reachableElements;
        boolean searchBounded = hasSearch && (
                entrySearchHitCap
                        || operationalIntakes.size() >= MAX_OPERATIONAL_IN_MEMORY_WINDOW
                        || activeReplacements.size() >= MAX_OPERATIONAL_IN_MEMORY_WINDOW
                        || failedReplacements.size() >= MAX_OPERATIONAL_IN_MEMORY_WINDOW
                        || recentRelocationsNoJob.size() >= MAX_OPERATIONAL_IN_MEMORY_WINDOW
                        || jobWindow.totalElements() > MAX_JOB_MERGE_WINDOW
        );
        String scopeNotice = buildScopeNotice(
                paginationBounded, searchBounded, summary.countsExact(), reachableElements, effectiveTotal
        );

        // 13. Build bounded collapsed history list only when requested
        List<WorkspaceOperationView> historyItems = includeHistory
                ? buildBoundedHistory(
                        historyIntakes,
                        terminalReplacements,
                        verifiedExtraJobsById,
                        entryById,
                        titlesById,
                        workerOfflineOrStale,
                        safeHistoryLimit
                )
                : List.of();

        return new ScreenMediaWorkspaceView(
                now,
                workerPanel,
                summary,
                pageItems,
                historyItems,
                safePage,
                safeSize,
                effectiveTotal,
                totalPages,
                paginationBounded,
                normalizedFilter,
                trimmedQuery,
                reachableElements,
                reachablePages,
                searchBounded,
                includeHistory,
                scopeNotice
        );
    }

    private WorkspacePackagingWindowView fetchWorkspacePackagingWindow(
            String jobFilter,
            Collection<UUID> effectiveJobSearchAssets,
            int neededFromJobs
    ) {
        WorkspacePackagingWindowView window = mediaOperationsPort.getWorkspacePackagingWindow(
                jobFilter,
                effectiveJobSearchAssets,
                neededFromJobs
        );
        if (window != null) {
            return window;
        }
        MediaQueuePageView fallback = mediaOperationsPort.getOperationsQueuePage(
                jobFilter,
                effectiveJobSearchAssets,
                0,
                Math.min(MAX_PAGE_SIZE, neededFromJobs)
        );
        if (fallback == null) {
            return new WorkspacePackagingWindowView(0L, 0L, 0L, 0L, 0L, List.of(), 0L);
        }
        WorkerAndQueueSummaryView s = fallback.summary();
        return new WorkspacePackagingWindowView(
                s != null ? s.waitingCount() : 0L,
                s != null ? s.activeCount() : 0L,
                s != null ? s.failedCount() : 0L,
                s != null ? s.recentCompletedCount() : 0L,
                s != null ? s.cancelledCount() : 0L,
                fallback.items(),
                fallback.totalElements()
        );
    }

    private WorkerHealthPanelView readWorkerHealth(Instant now, long pendingPackagingJobs) {
        if (workerHealthPort == null) {
            return new WorkerHealthPanelView(false, true, null, 0, now);
        }
        try {
            WorkerHealthOverview overview = workerHealthPort.getWorkerHealthOverviewWithPendingJobs(pendingPackagingJobs);
            if (overview == null) {
                overview = workerHealthPort.getWorkerHealthOverview();
            }
            WorkerHealthView primary;
            List<WorkerHealthView> workers;
            if (overview != null && overview.primary() != null) {
                primary = overview.primary();
                workers = overview.workers() != null ? overview.workers() : List.of();
            } else {
                List<WorkerHealthView> listed = workerHealthPort.listWorkerHealth();
                workers = listed != null ? listed : List.of();
                primary = !workers.isEmpty() ? workers.get(0) : workerHealthPort.getPrimaryWorkerHealth();
            }
            if (primary == null) {
                return new WorkerHealthPanelView(false, true, null, 0, now);
            }
            String st = primary.observedState();
            boolean staleOrOffline = "OFFLINE".equals(st) || "STALE".equals(st) || "UNKNOWN".equals(st) || primary.workerId() == null;
            return new WorkerHealthPanelView(true, staleOrOffline, primary, workers.size(), now);
        } catch (RuntimeException ex) {
            log.warn("Unable to read durable worker health for unified workspace: {}", ex.getMessage());
            return new WorkerHealthPanelView(false, true, null, 0, now);
        }
    }

    private static boolean isWorkerOfflineOrStale(WorkerHealthPanelView panel) {
        if (panel == null || !panel.telemetryAvailable() || panel.primary() == null) {
            return false; // Unknown connectivity != proven offline
        }
        String st = panel.primary().observedState();
        return "OFFLINE".equals(st) || "STALE".equals(st) || "HALTED".equals(st);
    }

    private record SummaryAccountingResult(
            WorkspaceSummaryView summary,
            long extraReplWaiting,
            long extraReplNeedsAttention,
            long overlapRecentCompleted
    ) {
    }

    private static SummaryAccountingResult computeSummaryCounts(
            WorkspacePackagingWindowView jobWindow,
            IntakeWorkspaceCountsView intakeCounts,
            ReplacementStatusCounts replacementCounts,
            List<ReplacementAccountingLink> accountingLinks,
            Map<UUID, JobStatusSummaryView> jobStatusById,
            Instant recentCutoff,
            boolean hasSearch,
            boolean replacementAccountingExact
    ) {
        long jobActive = jobWindow != null ? Math.max(0L, jobWindow.activeCount()) : 0L;
        long jobWaiting = jobWindow != null ? Math.max(0L, jobWindow.waitingCount()) : 0L;
        long jobFailed = jobWindow != null ? Math.max(0L, jobWindow.failedCount()) : 0L;
        long jobRecentCompleted = jobWindow != null ? Math.max(0L, jobWindow.recentCompletedCount()) : 0L;

        // Authoritative deduplication across READY_FOR_CUTOVER, CUTOVER_COMMITTED, FAILED, STAGED, and PACKAGING
        long extraReplWaiting = 0L;
        long extraReplNeedsAttention = 0L;
        long overlapRecentCompleted = 0L;
        for (ReplacementAccountingLink link : accountingLinks) {
            if (link == null || link.status() == null) continue;
            JobStatusSummaryView linked = link.packagingJobId() != null
                    ? jobStatusById.get(link.packagingJobId())
                    : null;
            String linkedStatus = linked != null ? linked.status() : null;
            boolean linkedIsRecentSucceeded = linked != null
                    && "SUCCEEDED".equals(linkedStatus)
                    && linked.completedAt() != null
                    && !linked.completedAt().isBefore(recentCutoff);

            switch (link.status()) {
                case READY_FOR_CUTOVER -> {
                    // Candidate packaging succeeded, but replacement still awaits explicit operator cutover confirmation
                    extraReplWaiting += 1L;
                    if (linkedIsRecentSucceeded) {
                        overlapRecentCompleted += 1L;
                    }
                }
                case CUTOVER_COMMITTED -> {
                    // Already counted in replacementCounts.recentCutoverCommittedCount(); prevent double-counting
                    // if its linked packaging job ALSO completed inside the same 24h window!
                    if (linkedIsRecentSucceeded) {
                        overlapRecentCompleted += 1L;
                    }
                }
                case FAILED -> {
                    // Unresolved failed replacement MUST be counted unless an equivalent FAILED job already counts it
                    if (!"FAILED".equals(linkedStatus)) {
                        extraReplNeedsAttention += 1L;
                    }
                    if (linkedIsRecentSucceeded) {
                        overlapRecentCompleted += 1L;
                    }
                }
                case STAGED -> {
                    if (!"PENDING".equals(linkedStatus) && !"LEASED".equals(linkedStatus)) {
                        extraReplWaiting += 1L;
                    }
                }
                case PACKAGING -> {
                    if (!"PENDING".equals(linkedStatus)
                            && !"LEASED".equals(linkedStatus)
                            && !"FAILED".equals(linkedStatus)) {
                        extraReplWaiting += 1L;
                    }
                    if (linkedIsRecentSucceeded) {
                        overlapRecentCompleted += 1L;
                    }
                }
                default -> {
                    // Historical CANCELLED / SUPERSEDED are outside active/waiting/attention counters
                }
            }
        }

        long totalActive = jobActive + intakeCounts.activeValidatingCount();
        long totalWaiting = jobWaiting + intakeCounts.waitingTransferOrClaimCount() + extraReplWaiting;
        long totalNeedsAttention = jobFailed + intakeCounts.unresolvedFailedCount() + extraReplNeedsAttention;
        long totalRecentCompleted = Math.max(0L, jobRecentCompleted - overlapRecentCompleted)
                + intakeCounts.recentRelocationWithoutJobCount()
                + replacementCounts.recentCutoverCommittedCount();
        long totalHistory = intakeCounts.historyCount() + replacementCounts.terminalHistoryCount();

        boolean exact = !hasSearch && replacementAccountingExact;
        String scopeNote;
        if (!replacementAccountingExact) {
            scopeNote = "Bộ đếm loại trùng bản thay thế bị giới hạn trong cửa sổ " + MAX_ACCOUNTING_LINK_WINDOW
                    + " bản ghi gần nhất — một số thống kê tổng có thể xấp xỉ.";
        } else if (hasSearch) {
            scopeNote = "Bộ đếm tổng thể phản ánh toàn bộ hàng đợi; danh sách bên dưới đang lọc theo từ khóa tìm kiếm.";
        } else {
            scopeNote = "Bộ đếm tổng hợp chính xác trên toàn bộ hàng đợi (không trùng lặp phiên tiếp nhận và bản thay thế).";
        }

        WorkspaceSummaryView view = new WorkspaceSummaryView(
                totalActive,
                totalWaiting,
                totalNeedsAttention,
                totalRecentCompleted,
                totalHistory,
                totalActive > 0L || totalWaiting > 0L,
                exact,
                scopeNote
        );
        return new SummaryAccountingResult(view, extraReplWaiting, extraReplNeedsAttention, overlapRecentCompleted);
    }

    private static long computeEffectiveTotal(
            String normalizedFilter,
            boolean hasSearch,
            int mergedCount,
            long nonJobCandidateCount,
            long jobWindowTotal,
            WorkspaceSummaryView summary,
            IntakeWorkspaceCountsView intakeCounts,
            long totalActiveReplacementCount,
            long extraFailedReplacementCount,
            int consumedJobCount,
            int consumedSucceededJobCount
    ) {
        if (hasSearch) {
            return Math.max(mergedCount, Math.max(0L, jobWindowTotal - consumedJobCount) + nonJobCandidateCount);
        }
        return switch (normalizedFilter) {
            case "ACTIVE" -> summary.activeCount();
            case "WAITING" -> summary.waitingCount();
            case "FAILED" -> summary.needsAttentionCount();
            case "COMPLETED" -> Math.max(
                    mergedCount,
                    Math.max(0L, jobWindowTotal - consumedSucceededJobCount) + intakeCounts.recentRelocationWithoutJobCount()
            );
            case "CANCELLED" -> Math.max(mergedCount, jobWindowTotal);
            default -> {
                long nonJobOps = intakeCounts.activeValidatingCount()
                        + intakeCounts.waitingTransferOrClaimCount()
                        + intakeCounts.unresolvedFailedCount()
                        + intakeCounts.recentRelocationWithoutJobCount()
                        + totalActiveReplacementCount
                        + extraFailedReplacementCount;
                yield Math.max(mergedCount, Math.max(0L, jobWindowTotal - consumedJobCount) + nonJobOps);
            }
        };
    }

    private static String buildScopeNotice(
            boolean paginationBounded,
            boolean searchBounded,
            boolean countsExact,
            int reachableElements,
            long effectiveTotal
    ) {
        if (searchBounded) {
            return "Kết quả tìm kiếm có giới hạn · Nhập từ khóa cụ thể hơn";
        }
        if (paginationBounded) {
            return reachableElements + "/" + effectiveTotal + " tác vụ · Lọc để xem thêm";
        }
        if (!countsExact) {
            return "Thống kê bản thay thế xấp xỉ (>" + MAX_ACCOUNTING_LINK_WINDOW + " bản ghi)";
        }
        return null;
    }

    private RankedOperation buildIntakeOperation(
            SourceIntakeItemView i,
            ScreenEntry entry,
            ScreenTitle title,
            boolean workerOfflineOrStale,
            boolean isHistoryView,
            String customLinkageNote
    ) {
        UUID titleId = title != null ? title.getId() : i.titleId();
        UUID entryId = entry != null ? entry.getId() : i.entryId();
        String titleName = title != null ? title.getTitle() : null;
        String entryTitle = entry != null ? entry.getTitle() : i.targetLabel();
        Integer episodeNumber = entry != null ? entry.getNumber() : i.episodeNumber();
        ScreenPublicationStatus pubStatus = entry != null ? entry.getStatus() : null;
        String episodeAdminUrl = (titleId != null && entryId != null)
                ? ("/admin/screen/titles/" + titleId + "/entries/" + entryId)
                : null;
        String bulkIntakeUrl = titleId != null
                ? ("/admin/screen/titles/" + titleId + "/bulk-intake")
                : null;

        String rawStatus = i.status() != null ? i.status() : "UNKNOWN";
        String opCode;
        String opLabel;
        String tone;
        String explanation;
        String bucket;
        int priorityRank;
        Integer progressPct = null;
        boolean awaitingReselect = false;
        boolean activityUnconfirmed = false;

        boolean canRecoverRelocation = "INTAKE_FAILED".equals(rawStatus)
                && !i.resolved()
                && i.sourceRelativePath() != null && !i.sourceRelativePath().isBlank()
                && i.verifiedSha256() != null && i.verifiedSha256().length() == 64
                && ("SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED".equals(i.failureCode())
                    || (i.failureReason() != null && i.failureReason().contains("đã có video media asset")));
        boolean canRetryIntake = "INTAKE_FAILED".equals(rawStatus) && !i.resolved() && !canRecoverRelocation && i.retryEligible();
        boolean canArchiveIntake = "INTAKE_FAILED".equals(rawStatus) && !i.resolved();
        boolean canCancelIntake = !i.resolved()
                && !"INTAKE_FAILED".equals(rawStatus)
                && !"PACKAGING_JOB_CREATED".equals(rawStatus)
                && !"CANCELLED".equals(rawStatus);

        if ("WAITING_FOR_TRANSFER".equals(rawStatus)) {
            opCode = workerOfflineOrStale ? "WAITING_WORKER" : "PREPARING";
            opLabel = workerOfflineOrStale ? "Chờ máy xử lý" : "Đang chuẩn bị";
            tone = workerOfflineOrStale ? "warning" : "neutral";
            explanation = workerOfflineOrStale
                    ? "Chưa gửi video · Máy xử lý đang tạm ngưng — chọn lại video để tiếp tục khi máy sẵn sàng."
                    : "Chưa gửi video · Chọn lại video để tiếp tục tải lên.";
            bucket = "WAITING";
            priorityRank = 3;
            progressPct = 0;
            awaitingReselect = true;
        } else if ("RECEIVING_SOURCE".equals(rawStatus)) {
            // Never claim active browser upload solely from persisted DB RECEIVING_SOURCE state!
            opCode = workerOfflineOrStale ? "WAITING_WORKER" : "WAITING";
            opLabel = workerOfflineOrStale ? "Chờ máy xử lý" : "Chờ xử lý";
            tone = workerOfflineOrStale ? "warning" : "neutral";
            int pct = Math.max(0, Math.min(100, i.transferPercent()));
            explanation = workerOfflineOrStale
                    ? ("Đã lưu bền vững " + pct + "% · Máy xử lý đang ngoại tuyến/chậm tín hiệu — chọn lại video để tiếp tục khi máy sẵn sàng.")
                    : ("Đã lưu bền vững " + pct + "% trên máy xử lý · Chọn lại video để tiếp tục nếu quá trình tải lên đã dừng.");
            bucket = "WAITING";
            priorityRank = 2;
            progressPct = pct;
            awaitingReselect = true;
        } else if ("REQUEST_ACCEPTED".equals(rawStatus) || "SOURCE_RECEIVED".equals(rawStatus)) {
            opCode = workerOfflineOrStale ? "WAITING_WORKER" : "WAITING";
            opLabel = workerOfflineOrStale ? "Chờ máy xử lý" : "Chờ xử lý";
            tone = workerOfflineOrStale ? "warning" : "neutral";
            explanation = workerOfflineOrStale
                    ? "Đã tiếp nhận nguồn — đang chờ máy xử lý trực tuyến để kiểm tra."
                    : "Đã tiếp nhận nguồn — đang chờ máy xử lý kiểm tra SHA-256 & FFprobe.";
            bucket = "WAITING";
            priorityRank = 2;
        } else if ("VALIDATING_SOURCE".equals(rawStatus)
                || "SOURCE_VERIFIED".equals(rawStatus)
                || "READY_FOR_PACKAGING".equals(rawStatus)) {
            if (workerOfflineOrStale) {
                opCode = "PROCESSING_UNCONFIRMED";
                opLabel = "Chờ máy xử lý";
                tone = "warning";
                explanation = "VALIDATING_SOURCE".equals(rawStatus)
                        ? "Không thể xác nhận đang kiểm tra tệp nguồn — tín hiệu máy xử lý chậm/ngoại tuyến (trạng thái ghi nhận lần cuối)."
                        : "Không thể xác nhận đang khởi tạo đóng gói — tín hiệu máy xử lý chậm/ngoại tuyến (trạng thái ghi nhận lần cuối).";
                activityUnconfirmed = true;
            } else {
                opCode = "PROCESSING";
                opLabel = "Đang xử lý";
                tone = "active";
                explanation = "VALIDATING_SOURCE".equals(rawStatus)
                        ? "Đang kiểm tra tệp nguồn (SHA-256 & FFprobe)."
                        : "Đã tiếp nhận nguồn — đang khởi tạo tác vụ đóng gói HLS.";
            }
            bucket = "ACTIVE";
            priorityRank = 0;
        } else if ("INTAKE_FAILED".equals(rawStatus) && !i.resolved()) {
            opCode = "NEEDS_ATTENTION";
            opLabel = "Cần xử lý";
            tone = "danger";
            explanation = formatIntakeFailureExplanation(i);
            bucket = "FAILED";
            priorityRank = 1;
        } else if ("PACKAGING_JOB_CREATED".equals(rawStatus)) {
            boolean relocationNoJob = i.packagingJobId() == null;
            opCode = isHistoryView ? "COMPLETED" : "READY";
            opLabel = isHistoryView ? "Đã hoàn tất" : "Sẵn sàng";
            tone = "success";
            explanation = relocationNoJob
                    ? "Đã liên kết lại tệp nguồn cùng mã SHA-256 (không cần đóng gói lại)."
                    : "Đã tiếp nhận nguồn và bàn giao sang tác vụ đóng gói HLS.";
            bucket = "COMPLETED";
            priorityRank = 4;
        } else if ("CANCELLED".equals(rawStatus) && "ARCHIVED_BY_ADMIN".equals(i.failureCode())) {
            opCode = "ARCHIVED";
            opLabel = "Đã lưu trữ";
            tone = "neutral";
            explanation = "Bản ghi lỗi đã được quản trị viên lưu trữ (dữ liệu video không bị xóa).";
            bucket = "HISTORY";
            priorityRank = 5;
        } else if (("CANCELLED".equals(rawStatus) && "RESOLVED_BY_NEWER_INTAKE".equals(i.failureCode()))
                || ("INTAKE_FAILED".equals(rawStatus) && i.resolved())) {
            opCode = "COMPLETED";
            opLabel = "Đã hoàn tất";
            tone = "neutral";
            explanation = "Đã được giải quyết bởi phiên tiếp nhận thành công mới hơn.";
            bucket = "HISTORY";
            priorityRank = 5;
        } else {
            opCode = "CANCELLED";
            opLabel = "Đã hủy";
            tone = "neutral";
            explanation = sanitize(i.failureReason(), "Phiên tiếp nhận nguồn đã bị hủy.");
            bucket = "HISTORY";
            priorityRank = 5;
        }

        String primaryAction;
        if (isHistoryView || i.resolved()) {
            primaryAction = episodeAdminUrl != null ? "OPEN_EPISODE" : "NONE";
            canRetryIntake = false;
            canRecoverRelocation = false;
            canCancelIntake = false;
            canArchiveIntake = false;
        } else if (canRecoverRelocation) {
            primaryAction = "RECOVER_RELOCATION";
        } else if (canRetryIntake) {
            primaryAction = "RETRY_INTAKE";
        } else if (awaitingReselect && bulkIntakeUrl != null) {
            primaryAction = "RESUME_UPLOAD";
        } else {
            primaryAction = episodeAdminUrl != null ? "OPEN_EPISODE" : "NONE";
        }

        OperationActionsView actions = new OperationActionsView(
                primaryAction,
                episodeAdminUrl,
                awaitingReselect ? bulkIntakeUrl : null,
                null,
                false,
                false,
                canRetryIntake,
                canRecoverRelocation,
                canCancelIntake,
                canArchiveIntake
        );

        String linkageNote = customLinkageNote;
        if (linkageNote == null) {
            if ("PACKAGING_JOB_CREATED".equals(rawStatus) && i.packagingJobId() == null) {
                linkageNote = "SAME_SOURCE_RELOCATION_NO_NEW_JOB";
            } else if ("PACKAGING_JOB_CREATED".equals(rawStatus) && i.packagingJobId() != null) {
                linkageNote = "HANDED_OFF_TO_PACKAGING_JOB";
            } else if (i.resolvedByIntakeId() != null) {
                linkageNote = "SUPERSEDED_BY_NEWER_INTAKE";
            }
        }

        OperationDiagnosticsView diag = new OperationDiagnosticsView(
                rawStatus,
                null,
                null,
                null,
                i.encodingProfile(),
                i.sourceMode(),
                i.failureCode(),
                sanitize(i.failureReason(), null),
                i.attemptCount(),
                null,
                linkageNote,
                i.resolvedByIntakeId(),
                i.createdAt(),
                i.updatedAt(),
                null,
                null,
                i.completedAt(),
                null
        );

        Instant sortTs = i.completedAt() != null ? i.completedAt()
                : (i.updatedAt() != null ? i.updatedAt() : i.createdAt());

        WorkspaceOperationView view = new WorkspaceOperationView(
                "INT:" + i.intakeId(),
                "INTAKE",
                i.sourceAction() != null ? i.sourceAction() : "INITIAL_ATTACH",
                titleId,
                titleName,
                entryId,
                entryTitle,
                episodeNumber,
                pubStatus != null ? pubStatus.name() : null,
                formatPublicationLabel(pubStatus),
                pubStatus == ScreenPublicationStatus.PUBLISHED,
                i.intakeId(),
                i.packagingJobId(),
                null,
                i.mediaAssetId(),
                parseCsvTiers(i.requestedRenditions()),
                extractSafeFilename(i.originalFilename() != null ? i.originalFilename() : i.sourceRelativePath()),
                opCode,
                opLabel,
                tone,
                explanation,
                progressPct,
                "REMOTE_UPLOAD".equals(i.sourceMode()) ? i.uploadedOffsetBytes() : null,
                i.declaredSizeBytes() > 0 ? i.declaredSizeBytes() : null,
                null,
                awaitingReselect,
                false,
                false,
                activityUnconfirmed,
                actions,
                diag,
                i.createdAt(),
                i.updatedAt(),
                null,
                null,
                i.completedAt()
        );
        return new RankedOperation(priorityRank, sortTs, view.operationId(), bucket, view);
    }

    private RankedOperation buildPackagingJobOperation(
            MediaQueueJobView j,
            SourceIntakeItemView linkedIntake,
            ScreenEntryVideoReplacement terminalRepl,
            ScreenEntry entry,
            ScreenTitle title,
            boolean workerOfflineOrStale
    ) {
        UUID titleId = title != null ? title.getId() : (linkedIntake != null ? linkedIntake.titleId() : null);
        UUID entryId = entry != null ? entry.getId() : (linkedIntake != null ? linkedIntake.entryId() : null);
        String titleName = title != null ? title.getTitle() : null;
        String entryTitle = entry != null ? entry.getTitle() : (linkedIntake != null ? linkedIntake.targetLabel() : null);
        Integer episodeNumber = entry != null ? entry.getNumber() : (linkedIntake != null ? linkedIntake.episodeNumber() : null);
        ScreenPublicationStatus pubStatus = entry != null ? entry.getStatus() : null;
        String episodeAdminUrl = (titleId != null && entryId != null)
                ? ("/admin/screen/titles/" + titleId + "/entries/" + entryId)
                : null;

        String rawStatus = j.status() != null ? j.status() : "PENDING";
        PackagingProgressView prog = j.progress();
        String opCode;
        String opLabel;
        String tone;
        String explanation;
        String bucket;
        int priorityRank;
        Integer pct = null;
        Long eta = null;
        boolean activityUnconfirmed = false;

        if ("LEASED".equals(rawStatus)) {
            String phase = prog != null ? prog.phase() : null;
            pct = resolveJobPercent(prog);
            if (workerOfflineOrStale) {
                opCode = "PROCESSING_UNCONFIRMED";
                opLabel = "Chờ máy xử lý";
                tone = "warning";
                explanation = "Không thể xác nhận đang chạy — tín hiệu máy xử lý chậm/ngoại tuyến ("
                        + formatActivePhaseExplanation(phase) + ", tiến độ ghi nhận lần cuối).";
                eta = null;
                activityUnconfirmed = true;
            } else {
                opCode = "PROCESSING";
                opLabel = "Đang xử lý";
                tone = "active";
                explanation = formatActivePhaseExplanation(phase);
                eta = prog != null ? prog.etaSeconds() : null;
            }
            bucket = "ACTIVE";
            priorityRank = 0;
        } else if ("PENDING".equals(rawStatus)) {
            opCode = workerOfflineOrStale ? "WAITING_WORKER" : "WAITING";
            opLabel = workerOfflineOrStale ? "Chờ máy xử lý" : "Chờ xử lý";
            tone = workerOfflineOrStale ? "warning" : "neutral";
            boolean isRetryBackoff = j.attemptCount() > 0 && j.nextAttemptAt() != null;
            explanation = workerOfflineOrStale
                    ? "Đang chờ máy xử lý trực tuyến để bắt đầu đóng gói HLS."
                    : (isRetryBackoff ? "Đang chờ đến lượt thử lại tự động." : "Đang chờ lượt xử lý đóng gói HLS.");
            bucket = "WAITING";
            priorityRank = 2;
        } else if ("FAILED".equals(rawStatus)) {
            opCode = "NEEDS_ATTENTION";
            opLabel = "Cần xử lý";
            tone = "danger";
            String err = sanitize(j.lastError(), "Quá trình đóng gói HLS gặp lỗi.");
            explanation = j.checkpointRetained()
                    ? (err + " · Đã giữ bản mã hóa cục bộ (thử tải lên lại không cần mã hóa lại).")
                    : err;
            bucket = "FAILED";
            priorityRank = 1;
        } else if ("SUCCEEDED".equals(rawStatus)) {
            opCode = "READY";
            opLabel = "Sẵn sàng";
            tone = "success";
            explanation = pubStatus == ScreenPublicationStatus.PUBLISHED
                    ? "Gói HLS đã sẵn sàng phát công khai."
                    : "Gói HLS đã sẵn sàng (tập phim chưa tự động xuất bản).";
            bucket = "COMPLETED";
            priorityRank = 4;
        } else {
            opCode = "CANCELLED";
            opLabel = "Đã hủy";
            tone = "neutral";
            explanation = sanitize(j.lastError(), "Tác vụ đóng gói HLS đã bị hủy.");
            bucket = "HISTORY";
            priorityRank = 5;
        }

        String sourceAction = resolveJobSourceAction(j.jobIntent(), linkedIntake, terminalRepl != null);
        String primaryAction = j.retryEligible()
                ? "RETRY_JOB"
                : (episodeAdminUrl != null ? "OPEN_EPISODE" : "NONE");

        OperationActionsView actions = new OperationActionsView(
                primaryAction,
                episodeAdminUrl,
                null,
                null,
                j.retryEligible(),
                j.cancellable(),
                false,
                false,
                false,
                false
        );

        String linkageNote = linkedIntake != null
                ? ("LINKED_INTAKE:" + linkedIntake.sourceAction())
                : (terminalRepl != null ? "LINKED_TERMINAL_REPLACEMENT" : null);

        OperationDiagnosticsView diag = new OperationDiagnosticsView(
                linkedIntake != null ? linkedIntake.status() : null,
                rawStatus,
                terminalRepl != null ? terminalRepl.getStatus().name() : null,
                prog != null ? prog.phase() : null,
                j.encodingProfile(),
                linkedIntake != null ? linkedIntake.sourceMode() : null,
                linkedIntake != null ? linkedIntake.failureCode() : null,
                sanitize(j.lastError(), null),
                j.attemptCount(),
                j.maxAttempts(),
                linkageNote,
                null,
                j.createdAt(),
                j.updatedAt(),
                j.attemptStartedAt(),
                j.nextAttemptAt(),
                j.completedAt(),
                j.heartbeatAt()
        );

        Instant sortTs = j.updatedAt() != null ? j.updatedAt() : j.createdAt();

        WorkspaceOperationView view = new WorkspaceOperationView(
                "JOB:" + j.jobId(),
                "PACKAGING_JOB",
                sourceAction,
                titleId,
                titleName,
                entryId,
                entryTitle,
                episodeNumber,
                pubStatus != null ? pubStatus.name() : null,
                formatPublicationLabel(pubStatus),
                pubStatus == ScreenPublicationStatus.PUBLISHED,
                linkedIntake != null ? linkedIntake.intakeId() : null,
                j.jobId(),
                terminalRepl != null ? terminalRepl.getId() : null,
                j.assetId(),
                j.requestedRenditions() != null ? j.requestedRenditions() : List.of(),
                extractSafeFilename(j.sourceFilename() != null ? j.sourceFilename() : (linkedIntake != null ? linkedIntake.originalFilename() : null)),
                opCode,
                opLabel,
                tone,
                explanation,
                pct,
                null,
                null,
                eta,
                false,
                false,
                j.checkpointRetained(),
                activityUnconfirmed,
                actions,
                diag,
                j.createdAt(),
                j.updatedAt(),
                j.attemptStartedAt(),
                j.nextAttemptAt(),
                j.completedAt()
        );
        return new RankedOperation(priorityRank, sortTs, view.operationId(), bucket, view);
    }

    private RankedOperation buildReplacementOperation(
            ScreenEntryVideoReplacement repl,
            MediaQueueJobView linkedJob,
            SourceIntakeItemView linkedIntake,
            ScreenEntry entry,
            ScreenTitle title,
            boolean workerOfflineOrStale
    ) {
        UUID titleId = title != null ? title.getId() : (entry != null ? entry.getTitleId() : null);
        UUID entryId = repl.getScreenEntryId();
        String titleName = title != null ? title.getTitle() : null;
        String entryTitle = entry != null ? entry.getTitle() : null;
        Integer episodeNumber = entry != null ? entry.getNumber() : null;
        ScreenPublicationStatus pubStatus = entry != null ? entry.getStatus() : ScreenPublicationStatus.PUBLISHED;
        String episodeAdminUrl = (titleId != null && entryId != null)
                ? ("/admin/screen/titles/" + titleId + "/entries/" + entryId)
                : null;
        String cutoverUrl = episodeAdminUrl != null ? (episodeAdminUrl + "#stagedReplacementSection") : null;

        ScreenVideoReplacementStatus replStatus = repl.getStatus();
        String jobStatus = linkedJob != null ? linkedJob.status() : null;
        PackagingProgressView prog = linkedJob != null ? linkedJob.progress() : null;

        String opCode;
        String opLabel;
        String tone;
        String explanation;
        String bucket;
        int priorityRank;
        Integer pct = null;
        Long eta = null;
        boolean awaitingCutover = false;
        boolean activityUnconfirmed = false;

        if (replStatus == ScreenVideoReplacementStatus.READY_FOR_CUTOVER) {
            opCode = "READY";
            opLabel = "Sẵn sàng";
            tone = "success";
            explanation = "Chờ xác nhận chuyển đổi — bản video thay thế đã sẵn sàng, video đang phát công khai chưa thay đổi.";
            bucket = "WAITING";
            priorityRank = 1;
            awaitingCutover = true;
        } else if (replStatus == ScreenVideoReplacementStatus.PACKAGING) {
            if ("LEASED".equals(jobStatus)) {
                pct = resolveJobPercent(prog);
                if (workerOfflineOrStale) {
                    opCode = "PROCESSING_UNCONFIRMED";
                    opLabel = "Chờ máy xử lý";
                    tone = "warning";
                    explanation = "Không thể xác nhận đang chạy — tín hiệu máy xử lý chậm/ngoại tuyến ("
                            + formatActivePhaseExplanation(prog != null ? prog.phase() : null)
                            + " bản thay thế, tiến độ ghi nhận lần cuối; video đang phát công khai vẫn hoạt động).";
                    eta = null;
                    activityUnconfirmed = true;
                } else {
                    opCode = "PROCESSING";
                    opLabel = "Đang xử lý";
                    tone = "active";
                    explanation = formatActivePhaseExplanation(prog != null ? prog.phase() : null)
                            + " (bản thay thế — video đang phát công khai vẫn hoạt động).";
                    eta = prog != null ? prog.etaSeconds() : null;
                }
                bucket = "ACTIVE";
                priorityRank = 0;
            } else if ("FAILED".equals(jobStatus)) {
                opCode = "NEEDS_ATTENTION";
                opLabel = "Cần xử lý";
                tone = "danger";
                explanation = sanitize(linkedJob.lastError(), "Đóng gói bản video thay thế gặp lỗi.");
                bucket = "FAILED";
                priorityRank = 1;
            } else {
                opCode = workerOfflineOrStale ? "WAITING_WORKER" : "WAITING";
                opLabel = workerOfflineOrStale ? "Chờ máy xử lý" : "Chờ xử lý";
                tone = workerOfflineOrStale ? "warning" : "neutral";
                explanation = "Đang chờ đóng gói bản video thay thế (video đang phát công khai chưa thay đổi).";
                bucket = "WAITING";
                priorityRank = 2;
            }
        } else if (replStatus == ScreenVideoReplacementStatus.STAGED) {
            opCode = "PREPARING";
            opLabel = "Đang chuẩn bị";
            tone = "neutral";
            explanation = "Đang chuẩn bị nguồn thay thế — video đang phát công khai vẫn hoạt động bình thường.";
            bucket = "WAITING";
            priorityRank = 2;
        } else if (replStatus == ScreenVideoReplacementStatus.FAILED) {
            opCode = "NEEDS_ATTENTION";
            opLabel = "Cần xử lý";
            tone = "danger";
            explanation = sanitize(repl.getFailureReason(), "Chuẩn bị bản video thay thế gặp lỗi.");
            bucket = "FAILED";
            priorityRank = 1;
        } else if (replStatus == ScreenVideoReplacementStatus.CUTOVER_COMMITTED) {
            opCode = "COMPLETED";
            opLabel = "Đã hoàn tất";
            tone = "success";
            explanation = "Đã xác nhận chuyển đổi sang bản video thay thế.";
            bucket = "HISTORY";
            priorityRank = 5;
        } else {
            opCode = "CANCELLED";
            opLabel = "Đã hủy";
            tone = "neutral";
            explanation = replStatus == ScreenVideoReplacementStatus.SUPERSEDED
                    ? "Đã thay thế bởi phiên chuẩn bị mới hơn."
                    : "Bản video thay thế đã bị hủy (video công khai không bị ảnh hưởng).";
            bucket = "HISTORY";
            priorityRank = 5;
        }

        boolean canCancelJob = linkedJob != null && linkedJob.cancellable() && replStatus.isActive();
        boolean canRetryJob = linkedJob != null && linkedJob.retryEligible() && replStatus.isActive();
        String primaryAction;
        if (awaitingCutover && cutoverUrl != null) {
            primaryAction = "OPEN_CUTOVER";
        } else if (canRetryJob) {
            primaryAction = "RETRY_JOB";
        } else {
            primaryAction = episodeAdminUrl != null ? "OPEN_EPISODE" : "NONE";
        }

        OperationActionsView actions = new OperationActionsView(
                primaryAction,
                episodeAdminUrl,
                null,
                awaitingCutover ? cutoverUrl : null,
                canRetryJob,
                canCancelJob,
                false,
                false,
                false,
                false
        );

        String linkageNote = linkedJob != null
                ? "LINKED_REPLACEMENT_PACKAGING_JOB"
                : (repl.getPackagingJobCreatedAt() == null ? "REPLACEMENT_JOB_NOT_YET_CREATED" : "MISSING_LINKED_JOB");

        OperationDiagnosticsView diag = new OperationDiagnosticsView(
                linkedIntake != null ? linkedIntake.status() : null,
                jobStatus,
                replStatus.name(),
                prog != null ? prog.phase() : null,
                linkedJob != null ? linkedJob.encodingProfile() : null,
                linkedIntake != null ? linkedIntake.sourceMode() : null,
                repl.getFailureCode(),
                sanitize(repl.getFailureReason() != null ? repl.getFailureReason() : (linkedJob != null ? linkedJob.lastError() : null), null),
                linkedJob != null ? linkedJob.attemptCount() : null,
                linkedJob != null ? linkedJob.maxAttempts() : null,
                linkageNote,
                null,
                repl.getCreatedAt(),
                repl.getUpdatedAt(),
                linkedJob != null ? linkedJob.attemptStartedAt() : null,
                linkedJob != null ? linkedJob.nextAttemptAt() : null,
                repl.getCutoverAt() != null ? repl.getCutoverAt() : (repl.getReadyAt() != null ? repl.getReadyAt() : (linkedJob != null ? linkedJob.completedAt() : null)),
                linkedJob != null ? linkedJob.heartbeatAt() : null
        );

        List<String> tiers = (linkedJob != null && linkedJob.requestedRenditions() != null && !linkedJob.requestedRenditions().isEmpty())
                ? linkedJob.requestedRenditions()
                : parseCsvTiers(repl.getRequestedRenditions());

        Instant sortTs = repl.getUpdatedAt() != null ? repl.getUpdatedAt() : repl.getCreatedAt();
        WorkspaceOperationView view = new WorkspaceOperationView(
                "REPL:" + repl.getId(),
                "STAGED_REPLACEMENT",
                "STAGED_REPLACEMENT",
                titleId,
                titleName,
                entryId,
                entryTitle,
                episodeNumber,
                pubStatus != null ? pubStatus.name() : null,
                formatPublicationLabel(pubStatus),
                true,
                linkedIntake != null ? linkedIntake.intakeId() : null,
                linkedJob != null ? linkedJob.jobId() : repl.getPackagingJobId(),
                repl.getId(),
                repl.getCandidateVideoMediaAssetId(),
                tiers,
                extractSafeFilename(linkedJob != null && linkedJob.sourceFilename() != null
                        ? linkedJob.sourceFilename()
                        : repl.getCandidateVideoRelativePath()),
                opCode,
                opLabel,
                tone,
                explanation,
                pct,
                null,
                null,
                eta,
                false,
                awaitingCutover,
                linkedJob != null && linkedJob.checkpointRetained(),
                activityUnconfirmed,
                actions,
                diag,
                repl.getCreatedAt(),
                repl.getUpdatedAt(),
                linkedJob != null ? linkedJob.attemptStartedAt() : null,
                linkedJob != null ? linkedJob.nextAttemptAt() : null,
                repl.getCutoverAt() != null ? repl.getCutoverAt() : repl.getReadyAt()
        );
        return new RankedOperation(priorityRank, sortTs, view.operationId(), bucket, view);
    }

    private List<WorkspaceOperationView> buildBoundedHistory(
            List<SourceIntakeItemView> historyIntakes,
            List<ScreenEntryVideoReplacement> terminalReplacements,
            Map<UUID, MediaQueueJobView> verifiedJobsById,
            Map<UUID, ScreenEntry> entryById,
            Map<UUID, ScreenTitle> titlesById,
            boolean workerOfflineOrStale,
            int limit
    ) {
        List<RankedOperation> raw = new ArrayList<>();
        for (SourceIntakeItemView hi : historyIntakes) {
            ScreenEntry entry = hi.entryId() != null ? entryById.get(hi.entryId()) : null;
            ScreenTitle title = entry != null
                    ? titlesById.get(entry.getTitleId())
                    : (hi.titleId() != null ? titlesById.get(hi.titleId()) : null);
            String linkage = null;
            if ("PACKAGING_JOB_CREATED".equals(hi.status())
                    && hi.packagingJobId() != null
                    && !verifiedJobsById.containsKey(hi.packagingJobId())) {
                linkage = "MISSING_LINKED_JOB";
            }
            raw.add(buildIntakeOperation(hi, entry, title, workerOfflineOrStale, true, linkage));
        }
        for (ScreenEntryVideoReplacement repl : terminalReplacements) {
            if (repl.getStatus() == ScreenVideoReplacementStatus.FAILED) {
                continue; // Actionable failed replacements belong in main list or linked job failure
            }
            ScreenEntry entry = entryById.get(repl.getScreenEntryId());
            ScreenTitle title = entry != null ? titlesById.get(entry.getTitleId()) : null;
            raw.add(buildReplacementOperation(repl, null, null, entry, title, workerOfflineOrStale));
        }
        raw.sort(Comparator.comparing(RankedOperation::sortTimestamp, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(RankedOperation::operationId, Comparator.reverseOrder()));
        return raw.stream().limit(limit).map(RankedOperation::view).toList();
    }

    private static boolean matchesSearch(
            String trimmedQuery,
            Set<UUID> matchedEntryIds,
            UUID entryId,
            ScreenEntry entry,
            ScreenTitle title,
            String filenameOrPath,
            String targetLabel
    ) {
        if (matchedEntryIds != null) {
            if (entryId != null && matchedEntryIds.contains(entryId)) {
                return true;
            }
            if (entry != null && matchedEntryIds.contains(entry.getId())) {
                return true;
            }
        }
        String q = trimmedQuery.toLowerCase(Locale.ROOT);
        if (title != null && title.getTitle() != null && title.getTitle().toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        if (entry != null && entry.getTitle() != null && entry.getTitle().toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        if (targetLabel != null && targetLabel.toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        if (filenameOrPath != null && filenameOrPath.toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        return false;
    }

    private static boolean matchesFilter(String filter, String bucket, String opStatusCode) {
        return switch (filter) {
            case "ACTIVE" -> "ACTIVE".equals(bucket);
            case "WAITING" -> "WAITING".equals(bucket);
            case "FAILED" -> "FAILED".equals(bucket);
            case "COMPLETED" -> "COMPLETED".equals(bucket);
            case "CANCELLED" -> "CANCELLED".equals(opStatusCode) || "ARCHIVED".equals(opStatusCode);
            default -> true;
        };
    }

    private static String normalizeFilter(String raw) {
        if (raw == null || raw.isBlank()) return "ALL";
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ACTIVE", "PROCESSING", "LEASED", "RUNNING" -> "ACTIVE";
            case "WAITING", "PENDING", "QUEUED" -> "WAITING";
            case "FAILED", "NEEDS_ATTENTION", "ERROR" -> "FAILED";
            case "COMPLETED", "READY", "SUCCEEDED" -> "COMPLETED";
            case "CANCELLED" -> "CANCELLED";
            default -> "ALL";
        };
    }

    private static String mapToJobFilter(String normalizedFilter) {
        return switch (normalizedFilter) {
            case "ACTIVE" -> "ACTIVE";
            case "WAITING" -> "WAITING";
            case "FAILED" -> "FAILED";
            case "COMPLETED" -> "COMPLETED";
            case "CANCELLED" -> "CANCELLED";
            default -> "ALL";
        };
    }

    private static String resolveJobSourceAction(String jobIntent, SourceIntakeItemView linkedIntake, boolean isReplacement) {
        if (isReplacement) return "STAGED_REPLACEMENT";
        if (linkedIntake != null && linkedIntake.sourceAction() != null) return linkedIntake.sourceAction();
        if ("INCREMENTAL_ADD_RENDITIONS".equals(jobIntent)) return "INCREMENTAL_ADD";
        if ("EXPLICIT_DELIVERY_RECOVERY".equals(jobIntent)) return "DELIVERY_RECOVERY";
        return "INITIAL_ATTACH";
    }

    private static String formatActivePhaseExplanation(String phase) {
        if (phase == null || phase.isBlank()) return "Đang xử lý đóng gói HLS";
        String up = phase.trim().toUpperCase(Locale.ROOT);
        if (up.contains("ENCOD")) return "Đang mã hóa";
        if (up.contains("UPLOAD") || up.contains("FINALIZ") || up.contains("COMMIT") || up.contains("PUBLISH")) {
            return "Đang lưu video";
        }
        if (up.contains("PROB") || up.contains("PREPAR") || up.contains("DOWNLOAD")) {
            return "Đang chuẩn bị nguồn";
        }
        return "Đang xử lý đóng gói HLS";
    }

    private static Integer resolveJobPercent(PackagingProgressView prog) {
        if (prog == null) return null;
        if (prog.encodePercent() != null) return Math.max(0, Math.min(100, (int) Math.round(prog.encodePercent())));
        if (prog.overallPercent() != null) return Math.max(0, Math.min(100, prog.overallPercent()));
        return null;
    }

    private static String formatIntakeFailureExplanation(SourceIntakeItemView i) {
        String code = i.failureCode();
        if ("SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED".equals(code)
                || (i.failureReason() != null && i.failureReason().contains("đã có video media asset"))) {
            return "Tập phim đã có video gắn sẵn — tệp gốc đã lưu an toàn, hãy chọn Dùng lại cùng tệp hoặc Lưu trữ.";
        }
        if ("RELOCATION_HASH_MISMATCH".equals(code)) {
            return "Tệp nguồn mới không trùng mã SHA-256 với video đang gắn — hãy dùng luồng thay thế video.";
        }
        if ("CONTENT_IDENTITY_MISMATCH".equals(code)) {
            return "Tệp nhận được không khớp mã SHA-256 toàn phần — vui lòng thử tải lên lại.";
        }
        if ("UNSUPPORTED_MEDIA_SOURCE".equals(code)) {
            return "Tệp nguồn không đáp ứng chính sách đóng gói HLS (cần từ 720p trở lên, SDR).";
        }
        if ("SOURCE_NOT_FOUND".equals(code)) {
            return "Không tìm thấy tệp MP4 nguồn trên máy xử lý.";
        }
        return sanitize(i.failureReason(), "Tiếp nhận nguồn video gặp lỗi.");
    }

    private static String formatPublicationLabel(ScreenPublicationStatus st) {
        if (st == null) return null;
        return switch (st) {
            case DRAFT -> "Bản nháp";
            case PUBLISHED -> "Công khai";
            case ARCHIVED -> "Đã lưu trữ";
        };
    }

    private static List<String> parseCsvTiers(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String extractSafeFilename(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.replace('\\', '/').trim();
        int idx = clean.lastIndexOf('/');
        String base = idx >= 0 ? clean.substring(idx + 1) : clean;
        return base.isBlank() ? null : base;
    }

    static String sanitize(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String clean = WINDOWS_ABSOLUTE_PATH.matcher(raw).replaceAll("[local-media]");
        clean = UNIX_ABSOLUTE_PATH.matcher(clean).replaceAll("[local-media]");
        clean = UUID_PATTERN.matcher(clean).replaceAll("");
        clean = clean.replaceAll("\\[\\s*\\]", "").replaceAll("\\s+", " ").trim();
        if (clean.isBlank()) return fallback;
        return clean.length() > 220 ? (clean.substring(0, 217) + "...") : clean;
    }

    private record RankedOperation(
            int priorityRank,
            Instant sortTimestamp,
            String operationId,
            String bucket,
            WorkspaceOperationView view
    ) {
    }

    private static final Comparator<RankedOperation> RANKED_COMPARATOR = Comparator
            .comparingInt(RankedOperation::priorityRank)
            .thenComparing(RankedOperation::sortTimestamp, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(RankedOperation::operationId, Comparator.reverseOrder());

    public record WorkerHealthPanelView(
            boolean telemetryAvailable,
            boolean metricsStaleOrOffline,
            WorkerHealthView primary,
            int totalWorkers,
            Instant observedAt
    ) {
    }

    public record WorkspaceSummaryView(
            long activeCount,
            long waitingCount,
            long needsAttentionCount,
            long recentCompletedCount,
            long historyCount,
            boolean hasActiveWork,
            boolean countsExact,
            String countsScopeNote
    ) {
    }

    public record OperationActionsView(
            String primaryAction,
            String episodeAdminUrl,
            String bulkIntakeUrl,
            String cutoverUrl,
            boolean canRetryJob,
            boolean canCancelJob,
            boolean canRetryIntake,
            boolean canRecoverRelocation,
            boolean canCancelIntake,
            boolean canArchiveIntake
    ) {
    }

    public record OperationDiagnosticsView(
            String rawIntakeStatus,
            String rawJobStatus,
            String rawReplacementStatus,
            String progressPhase,
            String encodingProfile,
            String intakeSourceMode,
            String failureCode,
            String sanitizedFailureReason,
            Integer attemptCount,
            Integer maxAttempts,
            String linkageNote,
            UUID resolvedByIntakeId,
            Instant createdAt,
            Instant updatedAt,
            Instant attemptStartedAt,
            Instant nextAttemptAt,
            Instant completedAt,
            Instant heartbeatAt
    ) {
    }

    public record WorkspaceOperationView(
            String operationId,
            String operationType,
            String sourceAction,
            UUID titleId,
            String titleName,
            UUID entryId,
            String entryTitle,
            Integer episodeNumber,
            String episodePublicationStatus,
            String episodePublicationLabel,
            boolean liveVideoProtected,
            UUID intakeId,
            UUID packagingJobId,
            UUID replacementId,
            UUID mediaAssetId,
            List<String> requestedRenditions,
            String originalFilename,
            String operatorStatusCode,
            String operatorStatusLabel,
            String statusTone,
            String statusExplanation,
            Integer progressPercent,
            Long uploadedOffsetBytes,
            Long declaredSizeBytes,
            Long etaSeconds,
            boolean awaitingFileReselection,
            boolean awaitingCutoverConfirmation,
            boolean checkpointRetained,
            boolean activityUnconfirmed,
            OperationActionsView actions,
            OperationDiagnosticsView diagnostics,
            Instant createdAt,
            Instant updatedAt,
            Instant attemptStartedAt,
            Instant nextAttemptAt,
            Instant completedAt
    ) {
        public WorkspaceOperationView(
                String operationId, String operationType, String sourceAction,
                UUID titleId, String titleName, UUID entryId, String entryTitle, Integer episodeNumber,
                String episodePublicationStatus, String episodePublicationLabel, boolean liveVideoProtected,
                UUID intakeId, UUID packagingJobId, UUID replacementId, UUID mediaAssetId,
                List<String> requestedRenditions, String originalFilename,
                String operatorStatusCode, String operatorStatusLabel, String statusTone, String statusExplanation,
                Integer progressPercent, Long uploadedOffsetBytes, Long declaredSizeBytes, Long etaSeconds,
                boolean awaitingFileReselection, boolean awaitingCutoverConfirmation, boolean checkpointRetained,
                OperationActionsView actions, OperationDiagnosticsView diagnostics,
                Instant createdAt, Instant updatedAt, Instant attemptStartedAt, Instant nextAttemptAt, Instant completedAt
        ) {
            this(operationId, operationType, sourceAction, titleId, titleName, entryId, entryTitle, episodeNumber,
                    episodePublicationStatus, episodePublicationLabel, liveVideoProtected,
                    intakeId, packagingJobId, replacementId, mediaAssetId, requestedRenditions, originalFilename,
                    operatorStatusCode, operatorStatusLabel, statusTone, statusExplanation,
                    progressPercent, uploadedOffsetBytes, declaredSizeBytes, etaSeconds,
                    awaitingFileReselection, awaitingCutoverConfirmation, checkpointRetained, false,
                    actions, diagnostics, createdAt, updatedAt, attemptStartedAt, nextAttemptAt, completedAt);
        }
    }

    public record ScreenMediaWorkspaceView(
            Instant observedAt,
            WorkerHealthPanelView workerHealth,
            WorkspaceSummaryView summary,
            List<WorkspaceOperationView> items,
            List<WorkspaceOperationView> history,
            int page,
            int size,
            long totalElements,
            int totalPages,
            boolean paginationBounded,
            String statusFilter,
            String searchQuery,
            int reachableElements,
            int reachablePages,
            boolean searchBounded,
            boolean historyLoaded,
            String scopeNotice
    ) {
        public ScreenMediaWorkspaceView(
                Instant observedAt,
                WorkerHealthPanelView workerHealth,
                WorkspaceSummaryView summary,
                List<WorkspaceOperationView> items,
                List<WorkspaceOperationView> history,
                int page,
                int size,
                long totalElements,
                int totalPages,
                boolean paginationBounded,
                String statusFilter,
                String searchQuery
        ) {
            this(observedAt, workerHealth, summary, items, history, page, size, totalElements, totalPages,
                    paginationBounded, statusFilter, searchQuery,
                    items != null ? items.size() : 0,
                    totalPages, false, true, null);
        }
    }
}
