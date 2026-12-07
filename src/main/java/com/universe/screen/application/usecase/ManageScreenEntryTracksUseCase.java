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
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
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
                (PlatformTransactionManager) null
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
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort,
                hlsTrackTransitionPort,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null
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
        } else {
            this.transactionTemplate = null;
        }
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

        // Verify ownership before uploading binary to Media
        requireEntryBelongsToTitle(titleId, entryId, false);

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
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        Objects.requireNonNull(trackKind, "trackKind cannot be null.");
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        // Global Lock Protocol: lock MediaAsset FOR UPDATE FIRST, then lock ScreenEntry FOR UPDATE SECOND
        trackMediaContractPort.lockAndValidateAudioAsset(audioMediaAssetId);
        requireLockedEntryBelongsToTitle(titleId, entryId);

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
        requireEntryBelongsToTitle(titleId, entryId, true);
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
        requireEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntryAudioTrack track = requireAudioTrackForEntry(entryId, trackId);
        Instant now = Instant.now();
        boolean alreadyArchived = track.getPublicationStatus() == com.universe.screen.domain.ScreenTrackPublicationStatus.ARCHIVED;
        ScreenEntryAudioTrack saved;
        if (alreadyArchived) {
            saved = track;
        } else {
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

        requireEntryBelongsToTitle(titleId, entryId, false);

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

        requireEntryBelongsToTitle(titleId, entryId, false);
        ScreenEntrySubtitle existingSnapshot = subtitleRepository.findById(subtitleId)
                .orElseThrow(() -> new IllegalArgumentException("Subtitle track not found: " + subtitleId));
        if (!entryId.equals(existingSnapshot.getScreenEntryId())) {
            throw new IllegalArgumentException("Subtitle track does not belong to ScreenEntry: " + entryId);
        }

        UUID uploadedAssetId = trackMediaContractPort.uploadWebVttSubtitleAsset(
                validated.stream(),
                validated.sizeBytes(),
                validated.sanitizedFilename(),
                existingSnapshot.getAccessMode(),
                entryId
        );

        Supplier<ScreenEntrySubtitleDTO> swapWork = () -> swapSubtitleAssetInTx(titleId, entryId, subtitleId, uploadedAssetId);
        if (transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return transactionTemplate.execute(status -> swapWork.get());
        }
        return swapWork.get();
    }

    private ScreenEntrySubtitleDTO swapSubtitleAssetInTx(
            UUID titleId,
            UUID entryId,
            UUID subtitleId,
            UUID newSubtitleMediaAssetId
    ) {
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        // Global Lock Protocol: lock MediaAsset FOR UPDATE FIRST, then lock ScreenEntry FOR UPDATE SECOND
        trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newSubtitleMediaAssetId);
        requireLockedEntryBelongsToTitle(titleId, entryId);
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        subtitle.replaceMediaAsset(newSubtitleMediaAssetId, Instant.now());
        return ScreenEntrySubtitleDTO.fromDomain(subtitleRepository.save(subtitle));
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
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        // Global Lock Protocol: lock MediaAsset FOR UPDATE FIRST, then lock ScreenEntry FOR UPDATE SECOND
        trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(subtitleMediaAssetId);
        requireLockedEntryBelongsToTitle(titleId, entryId);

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
        requireEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        if (subtitle.isDefault() && subtitle.getAccessMode() == ScreenTrackAccessMode.PUBLIC) {
            subtitleRepository.clearDefaultForScreenEntry(entryId, subtitle.getId());
        }
        subtitle.publish(Instant.now());
        return ScreenEntrySubtitleDTO.fromDomain(subtitleRepository.save(subtitle));
    }

    @Transactional
    public ScreenEntrySubtitleDTO archiveSubtitle(UUID titleId, UUID entryId, UUID subtitleId) {
        requireEntryBelongsToTitle(titleId, entryId, true);
        ScreenEntrySubtitle subtitle = requireSubtitleForEntry(entryId, subtitleId);
        subtitle.archive(Instant.now());
        return ScreenEntrySubtitleDTO.fromDomain(subtitleRepository.save(subtitle));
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
