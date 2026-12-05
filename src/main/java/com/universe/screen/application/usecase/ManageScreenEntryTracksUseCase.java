package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Application service managing independent audio and WebVTT subtitle track bindings on {@link ScreenEntry}.
 * Does not execute remote storage or FFmpeg packaging inside database transactions.
 */
@Service
public class ManageScreenEntryTracksUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;
    private final ScreenTrackMediaContractPort trackMediaContractPort;
    private final ScreenHlsTrackTransitionPort hlsTrackTransitionPort;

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
    }

    @Autowired
    public ManageScreenEntryTracksUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenEntrySubtitleRepositoryPort subtitleRepository,
            ScreenTrackMediaContractPort trackMediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort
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
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        Objects.requireNonNull(trackKind, "trackKind cannot be null.");
        requireEntryBelongsToTitle(titleId, entryId, true);
        trackMediaContractPort.lockAndValidateAudioAsset(audioMediaAssetId);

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

    @Transactional
    public ScreenEntryAudioTrackDTO publishAudioTrack(UUID titleId, UUID entryId, UUID trackId) {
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

    @Transactional
    public ScreenEntryAudioTrackDTO archiveAudioTrack(UUID titleId, UUID entryId, UUID trackId) {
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
        Objects.requireNonNull(subtitleMediaAssetId, "subtitleMediaAssetId cannot be null.");
        requireEntryBelongsToTitle(titleId, entryId, true);
        trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(subtitleMediaAssetId);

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
        ScreenEntry entry = (forUpdate ? entryRepository.findByIdForUpdate(entryId) : entryRepository.findById(entryId))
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
