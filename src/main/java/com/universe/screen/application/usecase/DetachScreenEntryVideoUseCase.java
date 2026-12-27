package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Use case to safely detach an attached video from a ScreenEntry.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Title/Entry relationship validation.</li>
 *   <li>Entry must have an attached video.</li>
 *   <li>Stale expected current video check to protect against concurrent modifications.</li>
 *   <li>Publication invariant: Cannot detach video from a PUBLISHED entry (entry must be ARCHIVED or replaced).</li>
 *   <li>Preserves publication timestamps, thumbnail, duration, and all other metadata.</li>
 *   <li>Does NOT delete or modify the MediaAsset or its storage objects.</li>
 * </ul>
 */
@Service
@Transactional
public class DetachScreenEntryVideoUseCase {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ClockPort clockPort;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenLocalFirstSourcePort localFirstSourcePort;
    private final ScreenMediaVisibilityPort mediaVisibilityPort;

    public DetachScreenEntryVideoUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ClockPort clockPort
    ) {
        this(titleRepository, entryRepository, clockPort,
                (ScreenEntryAudioTrackRepositoryPort) null, (ScreenLocalFirstSourcePort) null, null);
    }

    @Autowired
    public DetachScreenEntryVideoUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ClockPort clockPort,
            ObjectProvider<ScreenEntryAudioTrackRepositoryPort> audioTrackRepositoryProvider,
            ObjectProvider<ScreenLocalFirstSourcePort> localFirstSourcePortProvider,
            ObjectProvider<ScreenMediaVisibilityPort> mediaVisibilityPortProvider
    ) {
        this(
                titleRepository,
                entryRepository,
                clockPort,
                audioTrackRepositoryProvider != null ? audioTrackRepositoryProvider.getIfAvailable() : null,
                localFirstSourcePortProvider != null ? localFirstSourcePortProvider.getIfAvailable() : null,
                mediaVisibilityPortProvider != null ? mediaVisibilityPortProvider.getIfAvailable() : null
        );
    }

    public DetachScreenEntryVideoUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ClockPort clockPort,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort
    ) {
        this(titleRepository, entryRepository, clockPort, audioTrackRepository, localFirstSourcePort, null);
    }

    public DetachScreenEntryVideoUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ClockPort clockPort,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenLocalFirstSourcePort localFirstSourcePort,
            ScreenMediaVisibilityPort mediaVisibilityPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.audioTrackRepository = audioTrackRepository;
        this.localFirstSourcePort = localFirstSourcePort;
        this.mediaVisibilityPort = mediaVisibilityPort;
    }

    public ScreenEntryDTO execute(UUID titleId, UUID entryId, UUID expectedVideoMediaAssetId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");
        Objects.requireNonNull(expectedVideoMediaAssetId, "Expected video MediaAsset ID cannot be null.");

        if (!titleRepository.existsById(titleId)) {
            throw new ScreenTitleNotFoundException(titleId);
        }

        // Global Lock Order (T1 -> T2 -> T4): lock expected MediaAsset & pre-lock active packaging jobs BEFORE ScreenEntry.
        if (mediaVisibilityPort != null) {
            mediaVisibilityPort.lockAndInspectVideoMediaAsset(expectedVideoMediaAssetId);
            mediaVisibilityPort.preLockPackagingJobsForVideoAsset(expectedVideoMediaAssetId);
        }

        ScreenEntry entry = entryRepository.findByIdForUpdate(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));

        if (!entry.getTitleId().equals(titleId)) {
            throw new ScreenEntryNotFoundException(entryId);
        }

        if (entry.getVideoMediaAssetId() == null) {
            throw new ScreenEntryVideoNotAttachedException(entryId);
        }

        if (!entry.getVideoMediaAssetId().equals(expectedVideoMediaAssetId)) {
            throw new ScreenEntryVideoConflictException(entryId, expectedVideoMediaAssetId, entry.getVideoMediaAssetId());
        }

        if (entry.getStatus() == ScreenPublicationStatus.PUBLISHED) {
            throw new IllegalStateException("Không thể gỡ bỏ video khỏi Screen Entry đang ở trạng thái PUBLISHED. Vui lòng lưu trữ (Archive) entry hoặc sử dụng tính năng thay thế (Replace) video.");
        }

        Instant now = clockPort.now();
        entry.detachVideo(now);

        ScreenEntry saved = entryRepository.save(entry);
        archiveDetachedLocalVideoEmbeddedOriginalAudio(entryId, expectedVideoMediaAssetId, now);
        // F-05: Cancel active packaging jobs for detached video asset ONLY if no other entry still references it.
        if (mediaVisibilityPort != null) {
            List<UUID> remainingRefs = entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(expectedVideoMediaAssetId);
            boolean hasOtherRef = remainingRefs != null && remainingRefs.stream().anyMatch(id -> !entryId.equals(id));
            if (!hasOtherRef) {
                mediaVisibilityPort.cancelActivePackagingJobsForVideoAsset(
                        expectedVideoMediaAssetId,
                        "Video detached from Screen entry [" + entryId + "]."
                );
            }
        }
        return toDTO(saved);
    }

    /**
     * AUD-22: When detaching a Local-First video from a non-PUBLISHED entry, archive only
     * embedded ORIGINAL audio tracks whose authoritative source identity (relativePath + sizeBytes
     * + SHA-256 contentHash + entry-scoped provenance) matches the detached video directly.
     * Unrelated manual standalone audio and cloud-uploaded audio tracks are strictly preserved.
     * Lock order preserved: ScreenEntry FOR UPDATE -> ScreenEntryAudioTrack FOR UPDATE (id ASC).
     */
    private void archiveDetachedLocalVideoEmbeddedOriginalAudio(
            UUID entryId,
            UUID detachedVideoMediaAssetId,
            Instant now
    ) {
        if (audioTrackRepository == null || localFirstSourcePort == null) {
            return;
        }
        Optional<LocalFirstAssetSnapshot> detachedVideoSnapOpt =
                localFirstSourcePort.inspectLocalFirstAsset(detachedVideoMediaAssetId);
        if (detachedVideoSnapOpt.isEmpty()) {
            return;
        }
        LocalFirstAssetSnapshot detachedVideoSnap = detachedVideoSnapOpt.get();
        if (detachedVideoSnap.relativePath() == null || detachedVideoSnap.relativePath().isBlank()
                || detachedVideoSnap.contentHash() == null || detachedVideoSnap.contentHash().isBlank()) {
            return;
        }

        String expectedLocalAudioTag = "screen.local-audio:" + entryId;
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId).stream()
                .filter(Objects::nonNull)
                .sorted(java.util.Comparator.comparing(t -> t.getId().toString()))
                .toList();

        for (ScreenEntryAudioTrack track : tracks) {
            if (track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED
                    || track.getTrackKind() != ScreenTrackKind.ORIGINAL) {
                continue;
            }
            Optional<LocalFirstAssetSnapshot> trackSnapOpt =
                    localFirstSourcePort.inspectLocalFirstAsset(track.getAudioMediaAssetId());
            if (trackSnapOpt.isEmpty()) {
                continue;
            }
            LocalFirstAssetSnapshot trackSnap = trackSnapOpt.get();
            boolean exactSourceMatch = detachedVideoSnap.sizeBytes() == trackSnap.sizeBytes()
                    && detachedVideoSnap.relativePath().trim().equalsIgnoreCase(
                            trackSnap.relativePath() != null ? trackSnap.relativePath().trim() : "")
                    && trackSnap.contentHash() != null
                    && detachedVideoSnap.contentHash().equalsIgnoreCase(trackSnap.contentHash().trim());
            boolean provenanceMatches = expectedLocalAudioTag.equals(trackSnap.clientTag())
                    || trackSnap.clientTag() == null;
            if (exactSourceMatch && provenanceMatches) {
                audioTrackRepository.findByIdForUpdate(track.getId()).ifPresent(locked -> {
                    if (locked.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED) {
                        locked.archive(now);
                        audioTrackRepository.save(locked);
                    }
                });
            }
        }
    }

    private static ScreenEntryDTO toDTO(ScreenEntry entry) {
        return ScreenEntryDTO.from(entry);
    }
}
