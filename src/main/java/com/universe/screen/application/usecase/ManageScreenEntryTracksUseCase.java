package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingExpectation;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Application service managing independent audio and WebVTT subtitle track bindings on {@link ScreenEntry}.
 * Does not execute remote storage or FFmpeg packaging inside database transactions.
 */
@Service
public class ManageScreenEntryTracksUseCase {

    public static final int MAX_TX_CONCURRENCY_ATTEMPTS = 5;

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;
    private final ScreenTrackMediaContractPort trackMediaContractPort;
    private final ScreenHlsTrackTransitionPort hlsTrackTransitionPort;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate readOnlyTransactionTemplate;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;
    private final ScreenHybridPackagingPort hybridPackagingPort;

    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.subtitleRepository = Objects.requireNonNull(subtitleRepository, "subtitleRepository cannot be null.");
        this.trackMediaContractPort = Objects.requireNonNull(trackMediaContractPort, "trackMediaContractPort cannot be null.");
        this.hlsTrackTransitionPort = null;
        this.transactionTemplate = null;
        this.readOnlyTransactionTemplate = null;
        this.mediaVisibilityPort = null;
        this.hybridPackagingPort = null;
    }

    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort,
                hlsTrackTransitionPort,
                (PlatformTransactionManager) null,
                null,
                null
        );
    }

    @Autowired
    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectProvider<ScreenMediaVisibilityPort> mediaVisibilityPortProvider,
            ObjectProvider<ScreenHybridPackagingPort> hybridPackagingPortProvider
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort,
                hlsTrackTransitionPort,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null,
                mediaVisibilityPortProvider != null ? mediaVisibilityPortProvider.getIfAvailable() : null,
                hybridPackagingPortProvider != null ? hybridPackagingPortProvider.getIfAvailable() : null
        );
    }

    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            PlatformTransactionManager transactionManager
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort,
                hlsTrackTransitionPort,
                transactionManager,
                null,
                null
        );
    }

    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            PlatformTransactionManager transactionManager,
            ScreenMediaVisibilityPort mediaVisibilityPort,
            ScreenHybridPackagingPort hybridPackagingPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.subtitleRepository = Objects.requireNonNull(subtitleRepository, "subtitleRepository cannot be null.");
        this.trackMediaContractPort = Objects.requireNonNull(trackMediaContractPort, "trackMediaContractPort cannot be null.");
        this.hlsTrackTransitionPort = Objects.requireNonNull(
                hlsTrackTransitionPort,
                "hlsTrackTransitionPort cannot be null in active Spring wiring (fail-closed revocation)."
        );
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.transactionTemplate = tt;

            TransactionTemplate readOnlyTt = new TransactionTemplate(transactionManager);
            readOnlyTt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            readOnlyTt.setReadOnly(true);
            this.readOnlyTransactionTemplate = readOnlyTt;
        } else {
            this.transactionTemplate = null;
            this.readOnlyTransactionTemplate = null;
        }
        this.mediaVisibilityPort = mediaVisibilityPort;
        this.hybridPackagingPort = hybridPackagingPort;
    }

    @Transactional(readOnly = true)
    public EntryTracksSnapshot listTracks(UUID titleId, UUID entryId) {
        requireEntryBelongsToTitle(titleId, entryId, false);
        List<ScreenEntryAudioTrackDTO> audioTracks = audioTrackRepository.findByScreenEntryId(entryId).stream()
                .map(ScreenEntryAudioTrackDTO::fromDomain)
                .toList();
        List<ScreenEntrySubtitleDTO> subtitles = subtitleRepository.findByScreenEntryId(entryId).stream()
                .map(ScreenEntrySubtitleDTO::fromDomain)
                .toList();
        return new EntryTracksSnapshot(audioTracks, subtitles);
    }

    /**
     * Streams a validated audio file to Media-owned storage OUTSIDE any Screen database transaction,
     * then binds the resulting MediaAsset to the ScreenEntry inside a short atomic transaction.
     */
    public ScreenEntryAudioTrackDTO uploadAndAttachAudioTrack(
            UUID titleId,
            UUID entryId,
            InputStream audioContent,
            long sizeBytes,
            String declaredMimeType,
            String originalFilename,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(audioContent, "audioContent cannot be null.");
        Objects.requireNonNull(trackKind, "trackKind cannot be null.");
        if (languageCode == null || languageCode.isBlank()) {
            throw new IllegalArgumentException("languageCode cannot be blank.");
        }
        if (displayLabel == null || displayLabel.isBlank()) {
            throw new IllegalArgumentException("displayLabel cannot be blank.");
        }
        ScreenTrackAccessMode resolvedMode = accessMode != null
                ? accessMode
                : ScreenTrackAccessMode.defaultForKind(trackKind);
        if (resolvedMode == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE audio track cannot be marked as public default.");
        }

        // Validate stream header and size before touching DB or remote storage
        ScreenAudioUploadValidator.ValidatedAudioUpload validated = ScreenAudioUploadValidator.validateAndPrepare(
                audioContent,
                sizeBytes,
                declaredMimeType,
                originalFilename
        );

        // Verify ownership and active lifecycle before uploading binary to Media
        requireMutableEntryBelongsToTitle(titleId, entryId, false);

        // Remote upload happens strictly outside any Screen DB transaction
        UUID uploadedAudioAssetId = trackMediaContractPort.uploadAudioAsset(
                validated.stream(),
                sizeBytes,
                validated.canonicalMimeType(),
                validated.sanitizedFilename(),
                resolvedMode,
                entryId
        );

        Supplier<ScreenEntryAudioTrackDTO> attachWork = () -> attachAudioTrack(
                titleId,
                entryId,
                uploadedAudioAssetId,
                trackKind,
                ScreenAudioTrackSourceOrigin.CLOUD_UPLOAD,
                null,
                null,
                languageCode,
                displayLabel,
                resolvedMode,
                isDefault,
                displayOrder
        );
        if (transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return transactionTemplate.execute(status -> attachWork.get());
        }
        return attachWork.get();
    }

    @Transactional
    public ScreenEntryAudioTrackDTO attachAudioTrack(
            UUID titleId,
            UUID entryId,
            UUID audioMediaAssetId,
            ScreenTrackKind trackKind,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
        return attachAudioTrack(
                titleId,
                entryId,
                audioMediaAssetId,
                trackKind,
                null,
                null,
                null,
                languageCode,
                displayLabel,
                accessMode,
                isDefault,
                displayOrder
        );
    }

    @Transactional
    public ScreenEntryAudioTrackDTO attachAudioTrack(
            UUID titleId,
            UUID entryId,
            UUID audioMediaAssetId,
            ScreenTrackKind trackKind,
            ScreenAudioTrackSourceOrigin sourceOrigin,
            UUID derivedFromVideoMediaAssetId,
            Integer derivedFromVideoVersionNumber,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        Objects.requireNonNull(trackKind, "trackKind cannot be null.");
        // Fast-fail missing title check, then strict Global Lock Protocol:
        // MediaAsset FOR UPDATE (1) -> ScreenTitle LOCK IN SHARE MODE (2) -> ScreenEntry FOR UPDATE (3).
        titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        trackMediaContractPort.lockAndValidateAudioAsset(audioMediaAssetId);
        ScreenPublicationStatus currentTitleStatus = titleRepository.findStatusByIdForShare(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = requireLockedEntryBelongsToTitle(titleId, entryId);
        requireNotArchivedForTrackMutation(currentTitleStatus, entry);

        ScreenTrackAccessMode resolvedMode = accessMode != null
                ? accessMode
                : ScreenTrackAccessMode.defaultForKind(trackKind);
        if (resolvedMode == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE audio track cannot be marked as public default.");
        }

        Optional<ScreenEntryAudioTrack> existingOpt =
                audioTrackRepository.findByScreenEntryIdAndAudioMediaAssetId(entryId, audioMediaAssetId);
        if (existingOpt.isPresent()) {
            return ScreenEntryAudioTrackDTO.fromDomain(existingOpt.get());
        }

        UUID newId = UUID.randomUUID();
        if (isDefault) {
            audioTrackRepository.clearDefaultForScreenEntry(entryId, newId);
        }
        ScreenEntryAudioTrack created = ScreenEntryAudioTrack.createDraft(
                newId,
                entryId,
                audioMediaAssetId,
                trackKind,
                sourceOrigin,
                derivedFromVideoMediaAssetId,
                derivedFromVideoVersionNumber,
                languageCode,
                displayLabel,
                resolvedMode,
                isDefault,
                displayOrder,
                Instant.now()
        );
        return ScreenEntryAudioTrackDTO.fromDomain(audioTrackRepository.save(created));
    }

    public ScreenEntryAudioTrackDTO publishAudioTrack(UUID titleId, UUID entryId, UUID trackId) {
        return executeAtomicallyWithBoundedRetry(() -> publishAudioTrackInTx(titleId, entryId, trackId));
    }

    private ScreenEntryAudioTrackDTO publishAudioTrackInTx(UUID titleId, UUID entryId, UUID trackId) {
        requireMutableEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntryAudioTrack track = requireAudioTrackForEntry(entryId, trackId);
        if (track.isDefault() && track.getAccessMode() == ScreenTrackAccessMode.PUBLIC) {
            audioTrackRepository.clearDefaultForScreenEntry(entryId, track.getId());
        }
        Instant now = Instant.now();
        track.publish(now);
        ScreenEntryAudioTrack saved = audioTrackRepository.save(track);
        if (saved.getAccessMode() == ScreenTrackAccessMode.PRIVATE && hlsTrackTransitionPort != null) {
            hlsTrackTransitionPort.ensurePrivateTrackRevocationInitialized(
                    saved.getId(),
                    saved.getScreenEntryId(),
                    saved.getRevocationEpoch(),
                    now
            );
        }
        return ScreenEntryAudioTrackDTO.fromDomain(saved);
    }

    public ScreenEntryAudioTrackDTO archiveAudioTrack(UUID titleId, UUID entryId, UUID trackId) {
        return executeAtomicallyWithBoundedRetry(() -> archiveAudioTrackInTx(titleId, entryId, trackId));
    }

    private ScreenEntryAudioTrackDTO archiveAudioTrackInTx(UUID titleId, UUID entryId, UUID trackId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(trackId, "trackId cannot be null.");

        // Global Lock Protocol (no pre-lock non-locking SELECT so InnoDB REPEATABLE READ never opens
        // a stale MVCC snapshot prior to acquiring ScreenEntry FOR UPDATE):
        // ScreenTitle LOCK IN SHARE MODE (1) -> ScreenEntry FOR UPDATE (2) -> ScreenEntryAudioTrack PRIMARY id ASC (3).
        // Never acquire MediaAsset locks after ScreenEntry or audio-track locks.
        titleRepository.findStatusByIdForShare(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = requireLockedEntryBelongsToTitle(titleId, entryId);

        boolean needsLiveLocalFirstAudioGuard = entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                && entry.getVideoMediaAssetId() != null
                && mediaVisibilityPort != null
                && mediaVisibilityPort.isLocalFirstHlsOnlyVideo(entry.getVideoMediaAssetId());

        ScreenEntryAudioTrack track;
        List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> siblingCurrentStates = List.of();
        if (needsLiveLocalFirstAudioGuard) {
            // Discover candidate tracks for this entry, then acquire current-read locks strictly by PRIMARY KEY
            // in ascending UUID::toString order (FOR UPDATE on target track, LOCK IN SHARE MODE scalar current-read
            // on sibling tracks). Bypasses both InnoDB REPEATABLE READ MVCC snapshots and Hibernate L1 cache,
            // while matching Worker's PRIMARY (id ASC) ordering with zero MediaAsset lock inversion.
            java.util.LinkedHashSet<UUID> candidateIds = new java.util.LinkedHashSet<>();
            candidateIds.add(trackId);
            for (ScreenEntryAudioTrack t : audioTrackRepository.findByScreenEntryId(entryId)) {
                if (t != null && t.getId() != null) {
                    candidateIds.add(t.getId());
                }
            }
            List<UUID> sortedIds = candidateIds.stream()
                    .sorted(java.util.Comparator.comparing(UUID::toString))
                    .toList();

            ScreenEntryAudioTrack lockedTarget = null;
            java.util.ArrayList<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> siblings =
                    new java.util.ArrayList<>(Math.max(0, sortedIds.size() - 1));
            for (UUID id : sortedIds) {
                if (trackId.equals(id)) {
                    lockedTarget = requireAudioTrackForEntry(entryId, trackId);
                } else {
                    audioTrackRepository.findCurrentReadStateByIdForShare(id).ifPresent(siblings::add);
                }
            }
            if (lockedTarget == null) {
                throw new IllegalArgumentException("Audio track not found: " + trackId);
            }
            track = lockedTarget;
            siblingCurrentStates = List.copyOf(siblings);
        } else {
            track = requireAudioTrackForEntry(entryId, trackId);
        }

        Instant now = Instant.now();
        boolean alreadyArchived = track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED;
        ScreenEntryAudioTrack saved;
        if (alreadyArchived) {
            saved = track;
        } else {
            if (needsLiveLocalFirstAudioGuard) {
                verifyArchiveDoesNotBreakLiveLocalFirstPublicAudio(entry, track, siblingCurrentStates);
            }
            track.archive(now);
            saved = audioTrackRepository.save(track);
        }
        if (saved.getAccessMode() == ScreenTrackAccessMode.PRIVATE && hlsTrackTransitionPort != null) {
            hlsTrackTransitionPort.ensurePrivateTrackRevocationInitialized(
                    saved.getId(),
                    saved.getScreenEntryId(),
                    saved.getRevocationEpoch(),
                    now
            );
        }
        return ScreenEntryAudioTrackDTO.fromDomain(saved);
    }

    /**
     * AUD-08 / CP01-R1: Protects a live PUBLISHED Local-First (HLS-only) entry from losing its last
     * compatible READY PUBLISHED PUBLIC audio track. Evaluates authoritative current-read sibling track
     * states (acquired under {@code PRIMARY id ASC LOCK IN SHARE MODE}) together with read-only non-locking
     * Media Hybrid packaging status while holding {@code ScreenEntry FOR UPDATE}, reusing the single
     * authoritative readiness evaluator from {@link PublishScreenEntryUseCase}.
     */
    private void verifyArchiveDoesNotBreakLiveLocalFirstPublicAudio(
            ScreenEntry entry,
            ScreenEntryAudioTrack targetTrack,
            List<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> siblingCurrentStates
    ) {
        if (entry == null
                || entry.getStatus() != ScreenPublicationStatus.PUBLISHED
                || entry.getVideoMediaAssetId() == null) {
            return;
        }
        if (targetTrack.getPublicationStatus() != ScreenTrackPublicationStatus.PUBLISHED
                || targetTrack.getAccessMode() != ScreenTrackAccessMode.PUBLIC) {
            return;
        }
        if (hybridPackagingPort == null) {
            throw new IllegalStateException(
                    "Không thể xác minh trạng thái âm thanh công khai của tập phim đang phát sóng (PUBLISHED) để lưu trữ luồng âm thanh này."
            );
        }

        java.util.ArrayList<ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState> allCurrentStates =
                new java.util.ArrayList<>(siblingCurrentStates.size() + 1);
        allCurrentStates.add(new ScreenEntryAudioTrackRepositoryPort.AudioTrackCurrentReadState(
                targetTrack.getId(),
                targetTrack.getAudioMediaAssetId(),
                targetTrack.getAccessMode(),
                targetTrack.getPublicationStatus()
        ));
        allCurrentStates.addAll(siblingCurrentStates);

        List<AudioTrackPackagingExpectation> allExpectations = allCurrentStates.stream()
                .filter(t -> t != null && t.publicationStatus() != ScreenTrackPublicationStatus.ARCHIVED)
                .map(t -> new AudioTrackPackagingExpectation(t.audioMediaAssetId(), t.accessMode()))
                .toList();

        HybridPackagingStatusView status = hybridPackagingPort.getHybridPackagingStatus(
                entry.getVideoMediaAssetId(),
                allExpectations
        );

        PublishScreenEntryUseCase.PublicHlsReadinessAssessment remainingAssessment =
                PublishScreenEntryUseCase.evaluatePublicHlsReadinessFromStates(siblingCurrentStates, status);
        if (remainingAssessment.publicPlaybackReady()) {
            return;
        }

        boolean hasOtherPublishedPublicTrack = siblingCurrentStates.stream().anyMatch(t ->
                t != null
                        && t.publicationStatus() == ScreenTrackPublicationStatus.PUBLISHED
                        && t.accessMode() == ScreenTrackAccessMode.PUBLIC
        );
        boolean targetIsReadyCompatiblePublicAudio =
                PublishScreenEntryUseCase.isReadyCompatiblePublishedPublicAudio(targetTrack, status);

        if (!hasOtherPublishedPublicTrack || targetIsReadyCompatiblePublicAudio) {
            throw new IllegalStateException(
                    "Không thể lưu trữ luồng âm thanh công khai này vì tập phim đang ở trạng thái Đã xuất bản (PUBLISHED) "
                            + "và cần ít nhất một luồng âm thanh PUBLIC đã xuất bản và sẵn sàng (READY) để duy trì phát sóng. "
                            + "Vui lòng xuất bản và đóng gói sẵn sàng một luồng âm thanh công khai thay thế trước khi lưu trữ."
            );
        }
    }

    private <T> T executeAtomicallyWithBoundedRetry(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive() || transactionTemplate == null) {
            return work.get();
        }
        for (int attempt = 1; attempt <= MAX_TX_CONCURRENCY_ATTEMPTS; attempt++) {
            try {
                return transactionTemplate.execute(status -> work.get());
            } catch (ScreenTrackConcurrentModificationException ex) {
                if (attempt >= MAX_TX_CONCURRENCY_ATTEMPTS) {
                    throw ex;
                }
                if (!Thread.currentThread().isInterrupted()) {
                    long baseMillis = Math.min(40L, 5L * attempt);
                    long jitterMillis = ThreadLocalRandom.current().nextLong(0L, 6L);
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(baseMillis + jitterMillis));
                }
            }
        }
        throw new IllegalStateException("Track mutation retry loop exhausted unexpectedly.");
    }

    @Transactional
    public ScreenEntryAudioTrackDTO updateAudioTrackPresentation(
            UUID titleId,
            UUID entryId,
            UUID trackId,
            String displayLabel,
            boolean isDefault,
            int displayOrder
    ) {
        requireEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntryAudioTrack track = requireAudioTrackForEntry(entryId, trackId);
        if (track.getAccessMode() == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE audio track cannot be marked as public default.");
        }
        if (isDefault) {
            audioTrackRepository.clearDefaultForScreenEntry(entryId, track.getId());
        }
        track.updatePresentation(displayLabel, isDefault, displayOrder, Instant.now());
        return ScreenEntryAudioTrackDTO.fromDomain(audioTrackRepository.save(track));
    }

    /**
     * Validates and uploads a WebVTT subtitle file outside any Screen DB transaction,
     * then binds it to the ScreenEntry inside a short atomic transaction.
     */
    public ScreenEntrySubtitleDTO uploadAndAttachSubtitle(
            UUID titleId,
            UUID entryId,
            InputStream subtitleContent,
            long sizeBytes,
            String declaredMimeType,
            String originalFilename,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(subtitleContent, "subtitleContent cannot be null.");
        if (languageCode == null || languageCode.isBlank()) {
            throw new IllegalArgumentException("languageCode cannot be blank.");
        }
        if (displayLabel == null || displayLabel.isBlank()) {
            throw new IllegalArgumentException("displayLabel cannot be blank.");
        }
        ScreenTrackAccessMode resolvedMode = accessMode != null ? accessMode : ScreenTrackAccessMode.PUBLIC;
        if (resolvedMode == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE subtitle track cannot be marked as public default.");
        }

        ScreenWebVttUploadValidator.ValidatedWebVttUpload validated = ScreenWebVttUploadValidator.validateAndPrepare(
                subtitleContent, sizeBytes, declaredMimeType, originalFilename
        );

        requireMutableEntryBelongsToTitle(titleId, entryId, false);

        UUID uploadedAssetId = trackMediaContractPort.uploadWebVttSubtitleAsset(
                validated.stream(),
                validated.sizeBytes(),
                validated.sanitizedFilename(),
                resolvedMode,
                entryId
        );

        Supplier<ScreenEntrySubtitleDTO> attachWork = () -> attachSubtitle(
                titleId, entryId, uploadedAssetId, languageCode, displayLabel, resolvedMode, isDefault, displayOrder
        );
        if (transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return transactionTemplate.execute(status -> attachWork.get());
        }
        return attachWork.get();
    }

    /**
     * Safely replaces an existing subtitle's WebVTT binary. Validates the new file and uploads it
     * to Media outside any Screen DB transaction; if validation or upload fails, the prior subtitle
     * binding remains completely intact.
     */
    public ScreenEntrySubtitleDTO replaceSubtitleFile(
            UUID titleId,
            UUID entryId,
            UUID subtitleId,
            InputStream subtitleContent,
            long sizeBytes,
            String declaredMimeType,
            String originalFilename
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(subtitleId, "subtitleId cannot be null.");
        Objects.requireNonNull(subtitleContent, "subtitleContent cannot be null.");

        ScreenWebVttUploadValidator.ValidatedWebVttUpload validated = ScreenWebVttUploadValidator.validateAndPrepare(
                subtitleContent, sizeBytes, declaredMimeType, originalFilename
        );

        requireMutableEntryBelongsToTitle(titleId, entryId, false);
        ScreenEntrySubtitle existingSnapshot = subtitleRepository.findById(subtitleId)
                .orElseThrow(() -> new IllegalArgumentException("Subtitle track not found: " + subtitleId));
        if (!entryId.equals(existingSnapshot.getScreenEntryId())) {
            throw new IllegalArgumentException("Subtitle track does not belong to ScreenEntry: " + entryId);
        }
        if (existingSnapshot.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Không thể thay thế tệp cho phụ đề đã lưu trữ (ARCHIVED).");
        }
        UUID preliminaryOldAssetId = existingSnapshot.getSubtitleMediaAssetId();

        UUID uploadedAssetId = trackMediaContractPort.uploadWebVttSubtitleAsset(
                validated.stream(),
                validated.sizeBytes(),
                validated.sanitizedFilename(),
                existingSnapshot.getAccessMode(),
                entryId
        );

        Supplier<ScreenEntrySubtitleDTO> swapWork = () -> swapSubtitleAssetInTx(
                titleId, entryId, subtitleId, preliminaryOldAssetId, uploadedAssetId
        );
        if (transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return transactionTemplate.execute(status -> swapWork.get());
        }
        return swapWork.get();
    }

    private ScreenEntrySubtitleDTO swapSubtitleAssetInTx(
            UUID titleId,
            UUID entryId,
            UUID subtitleId,
            UUID preliminaryOldAssetId,
            UUID newSubtitleMediaAssetId
    ) {
        // Strict Global Lock Protocol:
        // T1 MediaAssets ({old, new} in CHAR(36) UUID ASC) -> T3 ScreenTitle(S) -> T4 ScreenEntry(X) -> T6 Subtitle(X)
        titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        if (preliminaryOldAssetId != null && !preliminaryOldAssetId.equals(newSubtitleMediaAssetId)) {
            if (preliminaryOldAssetId.toString().compareTo(newSubtitleMediaAssetId.toString()) < 0) {
                trackMediaContractPort.lockSubtitleAssetForVisibilityUpdate(preliminaryOldAssetId);
                trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newSubtitleMediaAssetId);
            } else {
                trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newSubtitleMediaAssetId);
                trackMediaContractPort.lockSubtitleAssetForVisibilityUpdate(preliminaryOldAssetId);
            }
        } else {
            trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newSubtitleMediaAssetId);
        }

        ScreenPublicationStatus currentTitleStatus = titleRepository.findStatusByIdForShare(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = requireLockedEntryBelongsToTitle(titleId, entryId);
        requireNotArchivedForTrackMutation(currentTitleStatus, entry);
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        if (subtitle.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw new IllegalStateException("Không thể thay thế tệp cho phụ đề đã lưu trữ (ARCHIVED).");
        }
        UUID actualOldAssetId = subtitle.getSubtitleMediaAssetId();
        subtitle.replaceMediaAsset(newSubtitleMediaAssetId, Instant.now());
        ScreenEntrySubtitle saved = subtitleRepository.save(subtitle);

        // AUD-26 Layer A: Promote new asset ONLY iff effectively publicly available; demote detached old asset
        // ONLY iff zero other eligible published public subtitle references remain.
        boolean newShouldBePublic = currentTitleStatus == ScreenPublicationStatus.PUBLISHED
                && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                && saved.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED
                && saved.getAccessMode() == ScreenTrackAccessMode.PUBLIC;
        trackMediaContractPort.changeSubtitleAssetVisibility(newSubtitleMediaAssetId, newShouldBePublic);
        if (actualOldAssetId != null && !actualOldAssetId.equals(newSubtitleMediaAssetId)) {
            if (!subtitleRepository.hasEligiblePublicReferenceForShare(actualOldAssetId)) {
                trackMediaContractPort.changeSubtitleAssetVisibility(actualOldAssetId, false);
            }
        }
        return ScreenEntrySubtitleDTO.fromDomain(saved);
    }

    @Transactional
    public ScreenEntrySubtitleDTO attachSubtitle(
            UUID titleId,
            UUID entryId,
            UUID subtitleMediaAssetId,
            String languageCode,
            String displayLabel,
            ScreenTrackAccessMode accessMode,
            boolean isDefault,
            int displayOrder
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(subtitleMediaAssetId, "subtitleMediaAssetId cannot be null.");
        // Fast-fail missing title check, then strict Global Lock Protocol:
        // MediaAsset FOR UPDATE (1) -> ScreenTitle LOCK IN SHARE MODE (2) -> ScreenEntry FOR UPDATE (3).
        titleRepository.findById(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(subtitleMediaAssetId);
        ScreenPublicationStatus currentTitleStatus = titleRepository.findStatusByIdForShare(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = requireLockedEntryBelongsToTitle(titleId, entryId);
        requireNotArchivedForTrackMutation(currentTitleStatus, entry);

        ScreenTrackAccessMode resolvedMode = accessMode != null ? accessMode : ScreenTrackAccessMode.PUBLIC;
        if (resolvedMode == ScreenTrackAccessMode.PRIVATE && isDefault) {
            throw new IllegalArgumentException("PRIVATE subtitle track cannot be marked as public default.");
        }

        Optional<ScreenEntrySubtitle> existingOpt =
                subtitleRepository.findByScreenEntryIdAndSubtitleMediaAssetId(entryId, subtitleMediaAssetId);
        if (existingOpt.isPresent()) {
            return ScreenEntrySubtitleDTO.fromDomain(existingOpt.get());
        }

        UUID newId = UUID.randomUUID();
        if (isDefault) {
            subtitleRepository.clearDefaultForScreenEntry(entryId, newId);
        }
        ScreenEntrySubtitle created = ScreenEntrySubtitle.createDraft(
                newId,
                entryId,
                subtitleMediaAssetId,
                languageCode,
                displayLabel,
                resolvedMode,
                isDefault,
                displayOrder,
                Instant.now()
        );
        return ScreenEntrySubtitleDTO.fromDomain(subtitleRepository.save(created));
    }

    @Transactional
    public ScreenEntrySubtitleDTO publishSubtitle(UUID titleId, UUID entryId, UUID subtitleId) {
        // Pre-discover subtitle asset ID for T1 MediaAsset lock FIRST (Global Lock Order: T1 -> T3 -> T4 -> T6)
        UUID preliminarySubAssetId = subtitleRepository.findById(subtitleId)
                .map(ScreenEntrySubtitle::getSubtitleMediaAssetId)
                .orElse(null);
        if (preliminarySubAssetId != null) {
            trackMediaContractPort.lockSubtitleAssetForVisibilityUpdate(preliminarySubAssetId);
        }
        ScreenEntry entry = requireMutableEntryBelongsToTitle(titleId, entryId, true);
        ScreenPublicationStatus titleStatus = titleRepository.findStatusByIdForShare(titleId)
                .orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        if (subtitle.isDefault() && subtitle.getAccessMode() == ScreenTrackAccessMode.PUBLIC) {
            subtitleRepository.clearDefaultForScreenEntry(entryId, subtitle.getId());
        }
        subtitle.publish(Instant.now());
        ScreenEntrySubtitle saved = subtitleRepository.save(subtitle);
        // AUD-26 Layer A: Promote subtitle MediaAsset to PUBLIC strictly when title, entry, and subtitle
        // are all PUBLISHED and accessMode == PUBLIC.
        if (saved.getSubtitleMediaAssetId() != null) {
            boolean shouldBePublic = titleStatus == ScreenPublicationStatus.PUBLISHED
                    && entry.getStatus() == ScreenPublicationStatus.PUBLISHED
                    && saved.getAccessMode() == ScreenTrackAccessMode.PUBLIC;
            if (shouldBePublic) {
                trackMediaContractPort.changeSubtitleAssetVisibility(saved.getSubtitleMediaAssetId(), true);
            }
        }
        return ScreenEntrySubtitleDTO.fromDomain(saved);
    }

    @Transactional
    public ScreenEntrySubtitleDTO archiveSubtitle(UUID titleId, UUID entryId, UUID subtitleId) {
        // Pre-discover subtitle asset ID for T1 MediaAsset lock FIRST (Global Lock Order: T1 -> T3 -> T4 -> T6)
        UUID preliminarySubAssetId = subtitleRepository.findById(subtitleId)
                .map(ScreenEntrySubtitle::getSubtitleMediaAssetId)
                .orElse(null);
        if (preliminarySubAssetId != null) {
            trackMediaContractPort.lockSubtitleAssetForVisibilityUpdate(preliminarySubAssetId);
        }
        requireEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        subtitle.archive(Instant.now());
        ScreenEntrySubtitle saved = subtitleRepository.save(subtitle);
        // AUD-26 Layer A: Reference-aware visibility demotion — demote to PRIVATE strictly when zero
        // other eligible PUBLISHED PUBLIC subtitle references remain!
        if (saved.getSubtitleMediaAssetId() != null
                && !subtitleRepository.hasEligiblePublicReferenceForShare(saved.getSubtitleMediaAssetId())) {
            trackMediaContractPort.changeSubtitleAssetVisibility(saved.getSubtitleMediaAssetId(), false);
        }
        return ScreenEntrySubtitleDTO.fromDomain(saved);
    }

    /**
     * Resolves and validates WebVTT subtitle content for authenticated Admin preview.
     *
     * <p><strong>Transaction Boundary (CP02-R2):</strong>
     * <ul>
     *   <li>Phase A runs inside a short bounded read-only database transaction to validate
     *       {@code titleId -> entryId -> subtitleId} ownership and capture an immutable Media
     *       version reference.</li>
     *   <li>Phase B executes strictly OUTSIDE any Screen or Media database transaction to read
     *       bounded binary bytes ({@code <= 2 MiB}) from storage and re-validate UTF-8 WebVTT
     *       without mutating visibility or publication state.</li>
     * </ul>
     */
    public ScreenTrackMediaContractPort.WebVttContentPayload loadSubtitlePreviewContent(
            UUID titleId,
            UUID entryId,
            UUID subtitleId
    ) {
        Objects.requireNonNull(subtitleId, "subtitleId cannot be null.");

        // Phase A: bounded read-only metadata validation & immutable version resolution
        ScreenTrackMediaContractPort.WebVttVersionReference versionRef = executeInReadOnlyTransaction(() -> {
            requireEntryBelongsToTitle(titleId, entryId, false);
            ScreenEntrySubtitle subtitle = subtitleRepository.findById(subtitleId)
                    .filter(s -> entryId.equals(s.getScreenEntryId()))
                    .orElseThrow(() -> new com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException(subtitleId));
            return trackMediaContractPort
                    .resolveWebVttSubtitleVersion(
                            subtitle.getSubtitleMediaAssetId(),
                            ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES
                    )
                    .orElseThrow(() -> new com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException(
                            subtitle.getSubtitleMediaAssetId()
                    ));
        });

        // Phase B: remote/external binary content retrieval strictly outside any DB transaction
        ScreenTrackMediaContractPort.WebVttContentPayload payload = trackMediaContractPort
                .readWebVttSubtitleContent(
                        versionRef,
                        ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES
                )
                .orElseThrow(() -> new com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException(
                        versionRef.assetId()
                ));

        // Fail closed if stored bytes are no longer valid UTF-8 WebVTT
        ScreenWebVttUploadValidator.validateAndPrepare(
                new java.io.ByteArrayInputStream(payload.content()),
                payload.content().length,
                "text/vtt",
                "preview.vtt"
        );
        return payload;
    }

    private <T> T executeInReadOnlyTransaction(Supplier<T> work) {
        if (readOnlyTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return readOnlyTransactionTemplate.execute(status -> work.get());
        }
        return work.get();
    }

    private ScreenEntry requireMutableEntryBelongsToTitle(UUID titleId, UUID entryId, boolean forUpdate) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        ScreenPublicationStatus titleStatus = forUpdate
                ? titleRepository.findStatusByIdForShare(titleId)
                        .orElseThrow(() -> new ScreenTitleNotFoundException(titleId))
                : titleRepository.findById(titleId)
                        .orElseThrow(() -> new ScreenTitleNotFoundException(titleId))
                        .getStatus();
        ScreenEntry entry = forUpdate
                ? requireLockedEntryBelongsToTitle(titleId, entryId)
                : requireUnlockedEntryBelongsToTitle(titleId, entryId);
        requireNotArchivedForTrackMutation(titleStatus, entry);
        return entry;
    }

    private static void requireNotArchivedForTrackMutation(ScreenPublicationStatus titleStatus, ScreenEntry entry) {
        if (titleStatus == ScreenPublicationStatus.ARCHIVED
                || entry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw new IllegalStateException(
                    "Không thể gắn, thay thế hoặc xuất bản luồng âm thanh/phụ đề cho tập phim hoặc tựa phim đã lưu trữ (ARCHIVED)."
            );
        }
    }

    private ScreenEntry requireEntryBelongsToTitle(UUID titleId, UUID entryId, boolean forUpdate) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        return forUpdate ? requireLockedEntryBelongsToTitle(titleId, entryId) : requireUnlockedEntryBelongsToTitle(titleId, entryId);
    }

    private ScreenEntry requireLockedEntryBelongsToTitle(UUID titleId, UUID entryId) {
        ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        return entry;
    }

    private ScreenEntry requireUnlockedEntryBelongsToTitle(UUID titleId, UUID entryId) {
        ScreenEntry entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
        return entry;
    }

    private ScreenEntryAudioTrack requireAudioTrackForEntry(UUID entryId, UUID trackId) {
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        ScreenEntryAudioTrack track = audioTrackRepository.findByIdForUpdate(trackId)
                .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
        if (!entryId.equals(track.getScreenEntryId())) {
            throw new IllegalArgumentException("Audio track does not belong to ScreenEntry: " + entryId);
        }
        return track;
    }

    private ScreenEntrySubtitle requireSubtitleForEntry(UUID entryId, UUID subtitleId) {
        Objects.requireNonNull(subtitleId, "subtitleId cannot be null.");
        ScreenEntrySubtitle subtitle = subtitleRepository.findByIdForUpdate(subtitleId)
                .orElseThrow(() -> new IllegalArgumentException("Subtitle track not found: " + subtitleId));
        if (!entryId.equals(subtitle.getScreenEntryId())) {
            throw new IllegalArgumentException("Subtitle track does not belong to ScreenEntry: " + entryId);
        }
        return subtitle;
    }

    public record EntryTracksSnapshot(
            List<ScreenEntryAudioTrackDTO> audioTracks,
            List<ScreenEntrySubtitleDTO> subtitles
    ) {
    }
}
