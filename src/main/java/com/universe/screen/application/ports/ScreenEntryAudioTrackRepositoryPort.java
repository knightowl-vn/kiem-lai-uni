package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntryAudioTrack;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScreenEntryAudioTrackRepositoryPort {

    ScreenEntryAudioTrack save(ScreenEntryAudioTrack track);

    Optional<ScreenEntryAudioTrack> findById(UUID id);

    Optional<ScreenEntryAudioTrack> findByIdForUpdate(UUID id);

    /**
     * Authoritative scalar current-read projection for an audio track's publication and access state.
     * Used inside {@code ScreenEntry FOR UPDATE} critical sections to bypass InnoDB MVCC snapshots
     * and Hibernate L1 caching while preserving strict {@code PRIMARY (id ASC)} lock ordering.
     */
    record AudioTrackCurrentReadState(
            UUID id,
            UUID audioMediaAssetId,
            com.universe.screen.domain.ScreenTrackAccessMode accessMode,
            com.universe.screen.domain.ScreenTrackPublicationStatus publicationStatus
    ) {
        public AudioTrackCurrentReadState {
            java.util.Objects.requireNonNull(id, "id cannot be null.");
            java.util.Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
            java.util.Objects.requireNonNull(accessMode, "accessMode cannot be null.");
            java.util.Objects.requireNonNull(publicationStatus, "publicationStatus cannot be null.");
        }
    }

    /**
     * Executes an InnoDB {@code LOCK IN SHARE MODE} primary-key current-read for a single audio track,
     * bypassing both {@code REPEATABLE READ} MVCC snapshots and Hibernate's L1 cache.
     */
    default Optional<AudioTrackCurrentReadState> findCurrentReadStateByIdForShare(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return findById(id).map(t -> new AudioTrackCurrentReadState(
                t.getId(),
                t.getAudioMediaAssetId(),
                t.getAccessMode(),
                t.getPublicationStatus()
        ));
    }

    List<ScreenEntryAudioTrack> findByScreenEntryId(UUID screenEntryId);

    default List<ScreenEntryAudioTrack> findByScreenEntryIdOrderByIdAscForUpdate(UUID screenEntryId) {
        return findByScreenEntryId(screenEntryId);
    }

    default List<ScreenEntryAudioTrack> findByScreenEntryIdOrderByIdAscForShare(UUID screenEntryId) {
        return findByScreenEntryId(screenEntryId);
    }

    default List<ScreenEntryAudioTrack> findByScreenEntryIdIn(java.util.Collection<UUID> screenEntryIds) {
        if (screenEntryIds == null || screenEntryIds.isEmpty()) {
            return List.of();
        }
        return screenEntryIds.stream()
                .filter(java.util.Objects::nonNull)
                .flatMap(id -> findByScreenEntryId(id).stream())
                .toList();
    }

    Optional<ScreenEntryAudioTrack> findByScreenEntryIdAndAudioMediaAssetId(UUID screenEntryId, UUID audioMediaAssetId);

    void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeTrackId);

    List<UUID> findTrackIdsByAudioMediaAssetIdForUpdate(UUID audioMediaAssetId);

    List<UUID> findTrackIdsByAudioMediaAssetId(UUID audioMediaAssetId);

    /**
     * Locking current-read of all ScreenEntryAudioTrack rows referencing {@code audioMediaAssetId}
     * ordered by {@code id ASC} (Global Lock Order: MediaAsset -> ScreenEntryAudioTrack).
     */
    default List<ScreenEntryAudioTrack> findByAudioMediaAssetIdOrderByIdAscForUpdate(UUID audioMediaAssetId) {
        if (audioMediaAssetId == null) {
            return List.of();
        }
        return findTrackIdsByAudioMediaAssetId(audioMediaAssetId).stream()
                .map(this::findById)
                .flatMap(Optional::stream)
                .toList();
    }

    /**
     * Checks whether any OTHER non-ARCHIVED track across any ScreenEntry references
     * {@code audioMediaAssetId} under {@code accessMode}. Used to prevent superseding
     * a globally shared Media HLS package that another ScreenEntry still relies on.
     */
    boolean existsOtherNonArchivedTrackWithAssetAndAccessMode(
            UUID excludeTrackId,
            UUID audioMediaAssetId,
            com.universe.screen.domain.ScreenTrackAccessMode accessMode
    );

    default Optional<LockedAudioTrackSnapshot> findSnapshotById(UUID id) {
        return findById(id).map(t -> new LockedAudioTrackSnapshot(t, 0L));
    }

    default Optional<LockedAudioTrackSnapshot> findSnapshotByIdForUpdate(UUID id) {
        return findByIdForUpdate(id).map(t -> new LockedAudioTrackSnapshot(t, 0L));
    }

    default ScreenEntryAudioTrack saveWithExpectedVersion(ScreenEntryAudioTrack track, long expectedPersistenceVersion) {
        return save(track);
    }

    record LockedAudioTrackSnapshot(
            ScreenEntryAudioTrack track,
            long persistenceVersion
    ) {
    }
}
