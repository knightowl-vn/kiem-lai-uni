package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryVideoBinding;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Screen-owned adapter implementing {@link MediaHlsAudioTrackTargetProvider}.
 *
 * <p>Resolves authoritative non-archived audio tracks attached to any ScreenEntry referencing
 * {@code videoMediaAssetId} in at most 2 bounded SQL queries (zero N+1) and performs locked
 * publication-time reference assessment respecting Global Lock Order ({@code MediaAsset -> Screen}).
 */
@Component
public class ScreenHlsAudioTrackTargetAdapter implements MediaHlsAudioTrackTargetProvider {

    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    public ScreenHlsAudioTrackTargetAdapter(
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository
    ) {
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(
                audioTrackRepository, "ScreenEntryAudioTrackRepositoryPort cannot be null."
        );
    }

    @Override
    @Transactional(readOnly = true)
    public List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID videoMediaAssetId) {
        if (videoMediaAssetId == null) {
            return List.of();
        }
        List<UUID> entryIds = entryRepository.findEntryIdsByVideoMediaAssetId(videoMediaAssetId);
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryIdIn(entryIds);
        if (tracks == null || tracks.isEmpty()) {
            return List.of();
        }
        Map<String, AudioTrackPackagingTarget> deduplicated = new LinkedHashMap<>();
        for (ScreenEntryAudioTrack track : tracks) {
            if (track == null || track.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
                continue;
            }
            String mode = track.getAccessMode().name();
            String key = track.getAudioMediaAssetId() + ":" + mode;
            deduplicated.putIfAbsent(
                    key,
                    new AudioTrackPackagingTarget(track.getAudioMediaAssetId(), mode)
            );
        }
        return List.copyOf(deduplicated.values());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
            UUID videoMediaAssetId,
            UUID audioMediaAssetId,
            String accessMode
    ) {
        if (videoMediaAssetId == null || audioMediaAssetId == null) {
            return AudioTrackReferenceAssessment.ambiguous();
        }
        String normalizedMode = MediaHlsAudioTrackTargetProvider.normalizeAccessMode(accessMode);

        // Lock all ScreenEntryAudioTrack rows referencing audioMediaAssetId in id ASC order
        // (caller already holds MediaAsset FOR UPDATE on both video and audio assets).
        List<ScreenEntryAudioTrack> lockedTracks =
                audioTrackRepository.findByAudioMediaAssetIdOrderByIdAscForUpdate(audioMediaAssetId);
        if (lockedTracks == null || lockedTracks.isEmpty()) {
            return new AudioTrackReferenceAssessment(false, false, false);
        }

        List<ScreenEntryAudioTrack> activeMatchingTracks = lockedTracks.stream()
                .filter(t -> t != null
                        && t.getPublicationStatus() != ScreenTrackPublicationStatus.ARCHIVED
                        && normalizedMode.equals(t.getAccessMode().name()))
                .toList();
        if (activeMatchingTracks.isEmpty()) {
            return new AudioTrackReferenceAssessment(false, false, false);
        }

        Set<UUID> entryIds = new LinkedHashSet<>();
        for (ScreenEntryAudioTrack track : activeMatchingTracks) {
            entryIds.add(track.getScreenEntryId());
        }

        Map<UUID, UUID> entryToVideo = new HashMap<>();
        List<EntryVideoBinding> bindings = entryRepository.findEntryVideoBindingsByEntryIds(entryIds);
        if (bindings != null) {
            for (EntryVideoBinding binding : bindings) {
                if (binding != null) {
                    entryToVideo.put(binding.entryId(), binding.videoMediaAssetId());
                }
            }
        }

        boolean targetVideoEligible = false;
        boolean referencedByOtherActiveVideoTarget = false;
        boolean ambiguousOrUnattachedReference = false;

        for (ScreenEntryAudioTrack track : activeMatchingTracks) {
            UUID boundVideoId = entryToVideo.get(track.getScreenEntryId());
            if (boundVideoId == null) {
                ambiguousOrUnattachedReference = true;
            } else if (videoMediaAssetId.equals(boundVideoId)) {
                targetVideoEligible = true;
            } else {
                referencedByOtherActiveVideoTarget = true;
            }
        }

        return new AudioTrackReferenceAssessment(
                targetVideoEligible,
                referencedByOtherActiveVideoTarget,
                ambiguousOrUnattachedReference
        );
    }
}
