package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueueJobView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueuePageView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkerAndQueueSummaryView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenTitle;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Screen application orchestrator for the Central Media Operations Queue ("Hàng đợi xử lý media").
 *
 * <p>Performance by Design:
 * <ul>
 *   <li>Paginated query (max 50 items/page) over the existing persistent packaging job queue.</li>
 *   <li>Batch-resolves associated {@link ScreenEntry}, staged {@link ScreenEntryVideoReplacement}, and
 *       parent {@link ScreenTitle} metadata in flat {@code IN (...)} queries (ZERO N+1).</li>
 *   <li>Strictly read-only on page load and polling; zero scratch scans, zero R2 remote calls.</li>
 * </ul>
 */
@Service
public class ManageScreenMediaOperationsUseCase {

    private final ScreenMediaOperationsPort mediaOperationsPort;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ScreenTitleRepositoryPort titleRepository;

    public ManageScreenMediaOperationsUseCase(
            ScreenMediaOperationsPort mediaOperationsPort,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenTitleRepositoryPort titleRepository
    ) {
        this.mediaOperationsPort = Objects.requireNonNull(mediaOperationsPort, "ScreenMediaOperationsPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.replacementRepository = Objects.requireNonNull(replacementRepository, "ScreenEntryVideoReplacementRepositoryPort cannot be null.");
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
    }

    public ScreenMediaOperationsPageView getOperationsQueuePage(
            String statusFilter,
            String searchQuery,
            int page,
            int size
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(50, size));

        List<UUID> searchAssetIds = null;
        if (searchQuery != null && !searchQuery.isBlank()) {
            searchAssetIds = entryRepository.findVideoMediaAssetIdsMatchingSearch(searchQuery.trim(), 200);
        }

        MediaQueuePageView rawPage = mediaOperationsPort.getOperationsQueuePage(
                statusFilter,
                searchAssetIds,
                safePage,
                safeSize
        );

        List<MediaQueueJobView> jobs = rawPage.items();
        if (jobs.isEmpty()) {
            return new ScreenMediaOperationsPageView(
                    rawPage.summary(),
                    List.of(),
                    rawPage.page(),
                    rawPage.size(),
                    rawPage.totalElements(),
                    rawPage.totalPages()
            );
        }

        // Batch-resolve ScreenEntry and Staged Replacement candidates in 2 flat IN-queries (ZERO N+1)
        Set<UUID> pageAssetIds = new LinkedHashSet<>();
        for (MediaQueueJobView j : jobs) {
            if (j.assetId() != null) {
                pageAssetIds.add(j.assetId());
            }
        }

        Map<UUID, ScreenEntry> entryByAssetId = new LinkedHashMap<>();
        for (ScreenEntry entry : entryRepository.findByVideoMediaAssetIdIn(pageAssetIds)) {
            if (entry.getVideoMediaAssetId() != null) {
                entryByAssetId.putIfAbsent(entry.getVideoMediaAssetId(), entry);
            }
        }

        // For any asset not directly attached to an entry, check staged replacement candidate bindings
        Set<UUID> unresolvedAssetIds = new LinkedHashSet<>();
        for (UUID assetId : pageAssetIds) {
            if (!entryByAssetId.containsKey(assetId)) {
                unresolvedAssetIds.add(assetId);
            }
        }

        Map<UUID, ScreenEntryVideoReplacement> replacementByCandidateAssetId = new LinkedHashMap<>();
        Set<UUID> replacementEntryIds = new LinkedHashSet<>();
        if (!unresolvedAssetIds.isEmpty()) {
            for (ScreenEntryVideoReplacement repl : replacementRepository.findByCandidateVideoMediaAssetIdIn(unresolvedAssetIds)) {
                if (repl.getCandidateVideoMediaAssetId() != null) {
                    replacementByCandidateAssetId.putIfAbsent(repl.getCandidateVideoMediaAssetId(), repl);
                    if (repl.getScreenEntryId() != null) {
                        replacementEntryIds.add(repl.getScreenEntryId());
                    }
                }
            }
        }

        Map<UUID, ScreenEntry> replacementEntriesById = new LinkedHashMap<>();
        if (!replacementEntryIds.isEmpty()) {
            for (ScreenEntry entry : entryRepository.findAllByIdIn(replacementEntryIds)) {
                replacementEntriesById.put(entry.getId(), entry);
            }
        }

        Set<UUID> titleIds = new LinkedHashSet<>();
        for (ScreenEntry entry : entryByAssetId.values()) {
            if (entry.getTitleId() != null) {
                titleIds.add(entry.getTitleId());
            }
        }
        for (ScreenEntry entry : replacementEntriesById.values()) {
            if (entry.getTitleId() != null) {
                titleIds.add(entry.getTitleId());
            }
        }
        Map<UUID, ScreenTitle> titlesById = titleIds.isEmpty()
                ? Map.of()
                : titleRepository.findTitlesByIds(titleIds);

        List<ScreenMediaOperationsRowView> rows = new ArrayList<>(jobs.size());
        for (MediaQueueJobView job : jobs) {
            ScreenEntry matchedEntry = entryByAssetId.get(job.assetId());
            boolean isReplacementJob = false;
            if (matchedEntry == null) {
                ScreenEntryVideoReplacement repl = replacementByCandidateAssetId.get(job.assetId());
                if (repl != null) {
                    matchedEntry = replacementEntriesById.get(repl.getScreenEntryId());
                    isReplacementJob = true;
                }
            }
            ScreenTitle matchedTitle = matchedEntry != null ? titlesById.get(matchedEntry.getTitleId()) : null;

            String operationKind = resolveOperationKind(job.jobIntent(), isReplacementJob);
            String episodeAdminUrl = (matchedTitle != null && matchedEntry != null)
                    ? ("/admin/screen/titles/" + matchedTitle.getId() + "/entries/" + matchedEntry.getId())
                    : null;

            rows.add(new ScreenMediaOperationsRowView(
                    job.jobId(),
                    job.assetId(),
                    matchedTitle != null ? matchedTitle.getId() : null,
                    matchedTitle != null ? matchedTitle.getTitle() : null,
                    matchedEntry != null ? matchedEntry.getId() : null,
                    matchedEntry != null ? matchedEntry.getTitle() : null,
                    matchedEntry != null ? matchedEntry.getNumber() : null,
                    episodeAdminUrl,
                    job.sourceFilename(),
                    job.requestedRenditions(),
                    operationKind,
                    job.jobIntent(),
                    job.status(),
                    job.encodingProfile(),
                    job.attemptCount(),
                    job.maxAttempts(),
                    job.cancellable(),
                    job.retryEligible(),
                    job.checkpointRetained(),
                    job.progress(),
                    job.lastError(),
                    job.createdAt(),
                    job.updatedAt(),
                    job.heartbeatAt(),
                    job.attemptStartedAt(),
                    job.nextAttemptAt(),
                    job.completedAt()
            ));
        }

        return new ScreenMediaOperationsPageView(
                rawPage.summary(),
                rows,
                rawPage.page(),
                rawPage.size(),
                rawPage.totalElements(),
                rawPage.totalPages()
        );
    }

    public boolean cancelJob(UUID jobId, String reason) {
        return mediaOperationsPort.cancelJobById(jobId, reason);
    }

    public IncrementalJobRequestOutcomeView retryFailedJob(UUID jobId, String idempotencyKey) {
        return mediaOperationsPort.retryFailedJobById(jobId, idempotencyKey);
    }

    private static String resolveOperationKind(String jobIntent, boolean isReplacementJob) {
        if (isReplacementJob) {
            return "STAGED_REPLACEMENT";
        }
        if ("INCREMENTAL_ADD_RENDITIONS".equals(jobIntent)) {
            return "INCREMENTAL_ADD";
        }
        if ("EXPLICIT_DELIVERY_RECOVERY".equals(jobIntent)) {
            return "DELIVERY_RECOVERY";
        }
        return "INITIAL_PUBLICATION";
    }

    public record ScreenMediaOperationsRowView(
            UUID jobId,
            UUID assetId,
            UUID titleId,
            String titleName,
            UUID entryId,
            String entryTitle,
            Integer episodeNumber,
            String episodeAdminUrl,
            String sourceFilename,
            List<String> requestedRenditions,
            String operationKind,
            String jobIntent,
            String status,
            String encodingProfile,
            int attemptCount,
            int maxAttempts,
            boolean cancellable,
            boolean retryEligible,
            boolean checkpointRetained,
            PackagingProgressView progress,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant heartbeatAt,
            Instant attemptStartedAt,
            Instant nextAttemptAt,
            Instant completedAt
    ) {
        public ScreenMediaOperationsRowView(
                UUID jobId, UUID assetId, UUID titleId, String titleName,
                UUID entryId, String entryTitle, Integer episodeNumber, String episodeAdminUrl,
                String sourceFilename, List<String> requestedRenditions, String operationKind,
                String jobIntent, String status, String encodingProfile,
                int attemptCount, int maxAttempts, boolean cancellable, boolean retryEligible,
                boolean checkpointRetained, PackagingProgressView progress, String lastError,
                Instant createdAt, Instant updatedAt, Instant heartbeatAt, Instant nextAttemptAt, Instant completedAt
        ) {
            this(jobId, assetId, titleId, titleName, entryId, entryTitle, episodeNumber, episodeAdminUrl,
                    sourceFilename, requestedRenditions, operationKind, jobIntent, status, encodingProfile,
                    attemptCount, maxAttempts, cancellable, retryEligible, checkpointRetained, progress, lastError,
                    createdAt, updatedAt, heartbeatAt, null, nextAttemptAt, completedAt);
        }
    }

    public record ScreenMediaOperationsPageView(
            WorkerAndQueueSummaryView summary,
            List<ScreenMediaOperationsRowView> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
    }
}
