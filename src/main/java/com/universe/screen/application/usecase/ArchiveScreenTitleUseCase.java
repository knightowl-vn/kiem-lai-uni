package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleVideoConflictException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ArchiveScreenTitleUseCase {

    private static final Logger LOGGER = LoggerFactory.getLogger(ArchiveScreenTitleUseCase.class);
    private static final int MAX_RETRIES = 3;

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ClockPort clockPort;
    private final TransactionTemplate transactionTemplate;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public ArchiveScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort, (TransactionTemplate) null, null, null);
    }

    @Autowired
    public ArchiveScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            @Autowired(required = false) PlatformTransactionManager transactionManager,
            ObjectProvider<ScreenEntryVideoReplacementRepositoryPort> replacementRepositoryProvider,
            ObjectProvider<ScreenEntrySubtitleRepositoryPort> subtitleRepositoryProvider
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort,
                transactionManager != null ? new TransactionTemplate(transactionManager) : null,
                replacementRepositoryProvider != null ? replacementRepositoryProvider.getIfAvailable() : null,
                subtitleRepositoryProvider != null ? subtitleRepositoryProvider.getIfAvailable() : null);
    }

    public ArchiveScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            TransactionTemplate transactionTemplate
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort, transactionTemplate, null, null);
    }

    public ArchiveScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            TransactionTemplate transactionTemplate,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.mediaVisibilityPort = Objects.requireNonNull(mediaVisibilityPort, "ScreenMediaVisibilityPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.transactionTemplate = transactionTemplate;
        this.replacementRepository = replacementRepository;
        this.subtitleRepository = subtitleRepository;
        if (this.transactionTemplate != null) {
            this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    public ScreenTitleDTO execute(UUID titleId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");

        if (transactionTemplate == null) {
            List<ScreenEntryRepositoryPort.EntryVideoBinding> preliminaryBindings = discoverPreliminaryBindings(titleId);
            return executeInTransaction(titleId, preliminaryBindings);
        }

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            List<ScreenEntryRepositoryPort.EntryVideoBinding> preliminaryBindings = discoverPreliminaryBindings(titleId);
            try {
                return transactionTemplate.execute(status -> executeInTransaction(titleId, preliminaryBindings));
            } catch (ScreenTitleVideoConflictException ex) {
                if (attempt == MAX_RETRIES) {
                    throw ex;
                }
                LOGGER.info("Dynamic asset set conflict archiving ScreenTitle [{}]. Retrying (attempt {}/{})",
                        titleId, attempt, MAX_RETRIES);
            }
        }
        throw new IllegalStateException("Max retries exceeded for title archival: " + titleId);
    }

    private List<ScreenEntryRepositoryPort.EntryVideoBinding> discoverPreliminaryBindings(UUID titleId) {
        List<ScreenEntry> preliminaryEntries = entryRepository.findByTitleId(titleId);
        return preliminaryEntries.stream()
                .sorted(java.util.Comparator.comparing(entry -> entry.getId().toString()))
                .map(entry -> new ScreenEntryRepositoryPort.EntryVideoBinding(entry.getId(), entry.getVideoMediaAssetId()))
                .toList();
    }

    private ScreenTitleDTO executeInTransaction(
            UUID titleId,
            List<ScreenEntryRepositoryPort.EntryVideoBinding> preliminaryBindings
    ) {
        List<UUID> preliminaryVideoAssetIds = preliminaryBindings.stream()
                .map(ScreenEntryRepositoryPort.EntryVideoBinding::videoMediaAssetId)
                .filter(Objects::nonNull)
                .distinct()
                .sorted(java.util.Comparator.comparing(UUID::toString))
                .toList();

        // STEP 1 (T1 -> T2): Global Lock Protocol - MediaAssets locked FIRST in canonical CHAR(36) UUID string ascending order
        for (UUID videoAssetId : preliminaryVideoAssetIds) {
            mediaVisibilityPort.lockAndInspectVideoMediaAsset(videoAssetId);
            mediaVisibilityPort.preLockPackagingJobsForVideoAsset(videoAssetId);
        }

        // STEP 2: Load ScreenTitle with lock
        ScreenTitle title = titleRepository.findByIdForUpdate(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));

        // STEP 3: Post-lock Authoritative Consistency Check (fresh scalar current-read bypassing Hibernate L1 cache)
        List<ScreenEntryRepositoryPort.EntryVideoBinding> authoritativeBindings =
                entryRepository.findEntryVideoBindingsByTitleIdCurrentRead(titleId).stream()
                        .sorted(java.util.Comparator.comparing(binding -> binding.entryId().toString()))
                        .toList();

        if (!preliminaryBindings.equals(authoritativeBindings)) {
            throw new ScreenTitleVideoConflictException(
                    titleId,
                    preliminaryBindings,
                    authoritativeBindings
            );
        }

        Instant archivedAt = clockPort.now();
        title.archive(archivedAt);

        ScreenTitle saved = titleRepository.save(title);

        // STEP 4 (T5, CP04-B B8): Atomically cancel active staged video replacements on all child entries
        List<UUID> childEntryIds = authoritativeBindings.stream()
                .map(ScreenEntryRepositoryPort.EntryVideoBinding::entryId)
                .toList();
        if (replacementRepository != null && !childEntryIds.isEmpty()) {
            List<ScreenEntryVideoReplacement> activeReplacements =
                    replacementRepository.findActiveByScreenEntryIdInOrderByIdAscForUpdate(childEntryIds);
            for (ScreenEntryVideoReplacement repl : activeReplacements) {
                repl.markCancelled(null, "PARENT_ARCHIVED", "Tựa phim đã được lưu trữ (ARCHIVED).", archivedAt);
                replacementRepository.save(repl);
            }
        }

        // STEP 5: P0-A Reconcile videos of affected child entries: demote ONLY IF unreferenced,
        // and cancel active packaging jobs ONLY IF no entry outside this archived title references the asset (F-05).
        java.util.Set<UUID> childEntryIdSet = new java.util.HashSet<>(childEntryIds);
        java.util.Set<UUID> cancelledAssets = new java.util.HashSet<>();
        for (ScreenEntryRepositoryPort.EntryVideoBinding binding : authoritativeBindings) {
            UUID videoAssetId = binding.videoMediaAssetId();
            if (videoAssetId != null) {
                boolean hasOther = entryRepository.hasOtherPublishedReference(videoAssetId, null);
                if (!hasOther) {
                    mediaVisibilityPort.makeVideoPrivate(videoAssetId, binding.entryId());
                }
                if (cancelledAssets.add(videoAssetId)) {
                    List<UUID> referencingEntryIds =
                            entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(videoAssetId);
                    boolean hasExternalRef = referencingEntryIds != null
                            && referencingEntryIds.stream().anyMatch(id -> !childEntryIdSet.contains(id));
                    if (!hasExternalRef) {
                        mediaVisibilityPort.cancelActivePackagingJobsForVideoAsset(
                                videoAssetId,
                                "Screen title [" + titleId + "] archived."
                        );
                    }
                }
            }
        }

        // STEP 6 (T6, AUD-26 Layer A): Reference-aware subtitle visibility demotion to PRIVATE
        if (subtitleRepository != null && !childEntryIds.isEmpty()) {
            java.util.Set<UUID> seenSubAssets = new java.util.LinkedHashSet<>();
            for (ScreenEntrySubtitle sub : subtitleRepository.findByScreenEntryIdIn(childEntryIds)) {
                if (sub != null && sub.getSubtitleMediaAssetId() != null && seenSubAssets.add(sub.getSubtitleMediaAssetId())) {
                    if (!subtitleRepository.hasEligiblePublicReferenceForShare(sub.getSubtitleMediaAssetId())) {
                        mediaVisibilityPort.changeSubtitleMediaVisibility(sub.getSubtitleMediaAssetId(), false);
                    }
                }
            }
        }

        return toDTO(saved);
    }

    private static ScreenTitleDTO toDTO(ScreenTitle title) {
        return ScreenTitleDTO.from(title);
    }
}
