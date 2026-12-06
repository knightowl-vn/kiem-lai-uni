package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntryAudioTrack;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScreenEntryAudioTrackRepositoryPort {

    ScreenEntryAudioTrack save(ScreenEntryAudioTrack track);

    Optional<ScreenEntryAudioTrack> findById(UUID id);

    Optional<ScreenEntryAudioTrack> findByIdForUpdate(UUID id);

    List<ScreenEntryAudioTrack> findByScreenEntryId(UUID screenEntryId);

    Optional<ScreenEntryAudioTrack> findByScreenEntryIdAndAudioMediaAssetId(UUID screenEntryId, UUID audioMediaAssetId);

    void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeTrackId);

    List<UUID> findTrackIdsByAudioMediaAssetIdForUpdate(UUID audioMediaAssetId);

    List<UUID> findTrackIdsByAudioMediaAssetId(UUID audioMediaAssetId);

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
