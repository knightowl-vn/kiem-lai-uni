package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleVideoConflictException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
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
public class PublishScreenTitleUseCase {

    private static final Logger LOGGER = LoggerFactory.getLogger(PublishScreenTitleUseCase.class);
    private static final int MAX_RETRIES = 3;

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ClockPort clockPort;
    private final TransactionTemplate transactionTemplate;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenHybridPackagingPort hybridPackagingPort;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public PublishScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort,
                (TransactionTemplate) null, null, null, null);
    }

    @Autowired
    public PublishScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            @Autowired(required = false) PlatformTransactionManager transactionManager,
            ObjectProvider<ScreenEntryAudioTrackRepositoryPort> audioTrackRepositoryProvider,
            ObjectProvider<ScreenHybridPackagingPort> hybridPackagingPortProvider,
            ObjectProvider<ScreenEntrySubtitleRepositoryPort> subtitleRepositoryProvider
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort,
                transactionManager != null ? new TransactionTemplate(transactionManager) : null,
                audioTrackRepositoryProvider != null ? audioTrackRepositoryProvider.getIfAvailable() : null,
                hybridPackagingPortProvider != null ? hybridPackagingPortProvider.getIfAvailable() : null,
                subtitleRepositoryProvider != null ? subtitleRepositoryProvider.getIfAvailable() : null);
    }

    public PublishScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            TransactionTemplate transactionTemplate
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort, transactionTemplate, null, null, null);
    }

    public PublishScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            TransactionTemplate transactionTemplate,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort
    ) {
        this(titleRepository, entryRepository, mediaVisibilityPort, clockPort, transactionTemplate,
                audioTrackRepository, hybridPackagingPort, null);
    }

    public PublishScreenTitleUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ClockPort clockPort,
            TransactionTemplate transactionTemplate,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenHybridPackagingPort hybridPackagingPort,
            ScreenEntrySubtitleRepositoryPort subtitleRepository
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.mediaVisibilityPort = Objects.requireNonNull(mediaVisibilityPort, "ScreenMediaVisibilityPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.transactionTemplate = transactionTemplate;
        this.audioTrackRepository = audioTrackRepository;
        this.hybridPackagingPort = hybridPackagingPort;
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
            // CP04-B B7 Defect 3 Fix: Run pre-lock discovery strictly OUTSIDE REQUIRES_NEW so the
            // write transaction's first read is a locking T1/T3/T4/T6/T7 current read with zero
            // stale pre-lock InnoDB REPEATABLE READ snapshot!
            List<ScreenEntryRepositoryPort.EntryVideoBinding> preliminaryBindings = discoverPreliminaryBindings(titleId);
            try {
                return transactionTemplate.execute(status -> executeInTransaction(titleId, preliminaryBindings));
            } catch (ScreenTitleVideoConflictException ex) {
                if (attempt == MAX_RETRIES) {
                    throw ex;
                }
                LOGGER.info("Dynamic asset set conflict publishing ScreenTitle [{}]. Retrying (attempt {}/{})",
                        titleId, attempt, MAX_RETRIES);
            }
        }
        throw new IllegalStateException("Max retries exceeded for title publication: " + titleId);
    }

    private List<ScreenEntryRepositoryPort.EntryVideoBinding> discoverPreliminaryBindings(UUID titleId) {
        List<ScreenEntry> preliminaryPublished = entryRepository.findPublishedByTitleId(titleId);
        return preliminaryPublished.stream()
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

        // STEP 1: Global Lock Protocol - MediaAssets locked FIRST in canonical CHAR(36) UUID string ascending order
        for (UUID videoAssetId : preliminaryVideoAssetIds) {
            mediaVisibilityPort.lockAndValidateActiveVideoAsset(videoAssetId);
        }

        // STEP 2: Load ScreenTitle with lock
        ScreenTitle title = titleRepository.findByIdForUpdate(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));

        // STEP 3: Post-lock Authoritative Consistency Check (fresh scalar current-read bypassing Hibernate L1 cache)
        List<ScreenEntryRepositoryPort.EntryVideoBinding> authoritativeBindings =
                entryRepository.findPublishedEntryVideoBindingsByTitleIdCurrentRead(titleId).stream()
                        .sorted(java.util.Comparator.comparing(binding -> binding.entryId().toString()))
                        .toList();

        if (!preliminaryBindings.equals(authoritativeBindings)) {
            throw new ScreenTitleVideoConflictException(
                    titleId,
                    preliminaryBindings,
                    authoritativeBindings
            );
        }

        // LF-03: Verify every PUBLISHED Local-First (HLS-only) child entry has READY VIDEO_ONLY + READY PUBLISHED PUBLIC AUDIO_ONLY
        for (ScreenEntryRepositoryPort.EntryVideoBinding binding : authoritativeBindings) {
            if (binding.videoMediaAssetId() != null
                    && mediaVisibilityPort.isLocalFirstHlsOnlyVideo(binding.videoMediaAssetId())) {
                PublishScreenEntryUseCase.verifyLocalFirstPublicHlsReadiness(
                        binding.entryId(),
                        binding.videoMediaAssetId(),
                        audioTrackRepository,
                        hybridPackagingPort,
                        "xuất bản tựa phim có tập phim Local-First (HLS-only)"
                );
            }
        }

        Instant publishedAt = clockPort.now();
        title.publish(publishedAt);

        ScreenTitle saved = titleRepository.save(title);

        // STEP 4: Reconcile videos attached to child entries to PUBLIC with target-bound provenance
        for (ScreenEntryRepositoryPort.EntryVideoBinding binding : authoritativeBindings) {
            if (binding.videoMediaAssetId() != null) {
                mediaVisibilityPort.makeVideoPublic(binding.videoMediaAssetId(), binding.entryId());
            }
        }

        // STEP 5 (AUD-26 Layer A): Promote eligible PUBLISHED PUBLIC subtitles on PUBLISHED child entries
        if (subtitleRepository != null && !authoritativeBindings.isEmpty()) {
            List<UUID> publishedEntryIds = authoritativeBindings.stream()
                    .map(ScreenEntryRepositoryPort.EntryVideoBinding::entryId)
                    .toList();
            for (ScreenEntrySubtitle sub : subtitleRepository.findByScreenEntryIdIn(publishedEntryIds)) {
                if (sub != null
                        && sub.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED
                        && sub.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                        && sub.getSubtitleMediaAssetId() != null) {
                    mediaVisibilityPort.changeSubtitleMediaVisibility(sub.getSubtitleMediaAssetId(), true);
                }
            }
        }

        return toDTO(saved);
    }

    private static ScreenTitleDTO toDTO(ScreenTitle title) {
        return ScreenTitleDTO.from(title);
    }
}
