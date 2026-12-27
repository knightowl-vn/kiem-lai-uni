package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@Transactional
public class ArchiveScreenEntryUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ClockPort clockPort;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public ArchiveScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort,
                (ScreenEntryVideoReplacementRepositoryPort) null, (ScreenEntrySubtitleRepositoryPort) null);
    }

    @Autowired
    public ArchiveScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            ObjectProvider<ScreenEntryVideoReplacementRepositoryPort> replacementRepositoryProvider,
            ObjectProvider<ScreenEntrySubtitleRepositoryPort> subtitleRepositoryProvider
    ) {
        this(
                titleRepository,
                entryRepository,
                mediaVisibilityPort,
                clockPort,
                replacementRepositoryProvider != null ? replacementRepositoryProvider.getIfAvailable() : null,
                subtitleRepositoryProvider != null ? subtitleRepositoryProvider.getIfAvailable() : null
        );
    }

    public ArchiveScreenEntryUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            ScreenEntryVideoReplacementRepositoryPort replacementRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.mediaVisibilityPort = Objects.requireNonNull(mediaVisibilityPort, "ScreenMediaVisibilityPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.replacementRepository = replacementRepository;
        this.subtitleRepository = subtitleRepository;
    }

    public ScreenEntryDTO execute(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");

        if (!titleRepository.existsById(titleId)) {
            throw new ScreenTitleNotFoundException(titleId);
        }

        // Preliminary read of attached video to respect global lock order
        Optional<UUID> attachedVideoOpt = entryRepository.findVideoMediaAssetIdById(entryId);
        UUID preliminaryVideoAssetId = attachedVideoOpt.orElse(null);

        // STEP 1 (T1 -> T2): Global Lock Protocol - MediaAsset lock FIRST, then pre-lock packaging jobs (T2)
        if (preliminaryVideoAssetId != null) {
            mediaVisibilityPort.lockAndInspectVideoMediaAsset(preliminaryVideoAssetId);
            mediaVisibilityPort.preLockPackagingJobsForVideoAsset(preliminaryVideoAssetId);
        }

        // STEP 2 (T4): Global Lock Protocol - ScreenEntry lock SECOND
        ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));

        if (!entry.getTitleId().equals(titleId)) {
            throw new ScreenEntryNotFoundException(entryId);
        }

        // STEP 3: P0-C Stale Check - Authoritative locked videoMediaAssetId must match preliminary read
        UUID authoritativeVideoAssetId = entry.getVideoMediaAssetId();
        if (!Objects.equals(preliminaryVideoAssetId, authoritativeVideoAssetId)) {
            throw new ScreenEntryVideoConflictException(
                    entryId,
                    preliminaryVideoAssetId,
                    authoritativeVideoAssetId
            );
        }

        Instant archivedAt = clockPort.now();
        entry.archive(archivedAt);

        ScreenEntry saved = entryRepository.save(entry);

        // STEP 4 (T5, CP04-B B8): Atomically cancel any active staged video replacement for this entry
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> activeReplOpt =
                    replacementRepository.findActiveByScreenEntryIdForUpdate(entryId);
            if (activeReplOpt.isPresent()) {
                ScreenEntryVideoReplacement activeRepl = activeReplOpt.get();
                activeRepl.markCancelled(null, "PARENT_ARCHIVED", "Tập phim đã được lưu trữ (ARCHIVED).", archivedAt);
                replacementRepository.save(activeRepl);
            }
        }

        // STEP 5: P0-A Demote attached video to PRIVATE ONLY IF no other legitimate published reference exists
        // and cancel active packaging jobs ONLY IF no other entry references this video asset (F-05).
        if (authoritativeVideoAssetId != null) {
            boolean hasOther = entryRepository.hasOtherPublishedReference(authoritativeVideoAssetId, entryId);
            if (!hasOther) {
                mediaVisibilityPort.makeVideoPrivate(authoritativeVideoAssetId, entryId);
            }
            java.util.List<UUID> referencingEntryIds =
                    entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(authoritativeVideoAssetId);
            boolean hasOtherEntryRef = referencingEntryIds != null
                    && referencingEntryIds.stream().anyMatch(id -> !entryId.equals(id));
            if (!hasOtherEntryRef) {
                mediaVisibilityPort.cancelActivePackagingJobsForVideoAsset(
                        authoritativeVideoAssetId,
                        "Screen entry [" + entryId + "] archived."
                );
            }
        }

        // STEP 6 (T6, AUD-26 Layer A): Reference-aware subtitle visibility demotion to PRIVATE
        if (subtitleRepository != null) {
            for (ScreenEntrySubtitle sub : subtitleRepository.findByScreenEntryId(entryId)) {
                if (sub != null && sub.getSubtitleMediaAssetId() != null) {
                    if (!subtitleRepository.hasEligiblePublicReferenceForShare(sub.getSubtitleMediaAssetId())) {
                        mediaVisibilityPort.changeSubtitleMediaVisibility(sub.getSubtitleMediaAssetId(), false);
                    }
                }
            }
        }

        return toDTO(saved);
    }

    private static ScreenEntryDTO toDTO(ScreenEntry entry) {
        return ScreenEntryDTO.from(entry);
    }
}
