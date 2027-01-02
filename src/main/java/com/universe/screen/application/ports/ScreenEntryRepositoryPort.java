package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Repository port for {@link ScreenEntry}.
 */
public interface ScreenEntryRepositoryPort {

    ScreenEntry save(ScreenEntry entry);

    Optional<ScreenEntry> findById(UUID id);

    /**
     * Retrieves entry with pessimistic row-level lock (FOR UPDATE) for safe concurrent mutations.
     */
    Optional<ScreenEntry> findByIdForUpdate(UUID id);

    /**
     * Retrieves entry with pessimistic shared row-level lock (LOCK IN SHARE MODE / PESSIMISTIC_READ)
     * for authoritative current-read verification inside transactions without taking an exclusive lock.
     */
    default Optional<ScreenEntry> findByIdForShare(UUID id) {
        return findById(id);
    }

    Optional<ScreenEntry> findByTitleIdAndSlug(UUID titleId, String slug);

    Optional<ScreenEntry> findPublishedById(UUID id);

    Optional<ScreenEntry> findPublishedByTitleIdAndSlug(UUID titleId, String slug);

    /**
     * Generic retrieval of all entries for a title.
     * NOTE: GENERIC ENTRY ORDER != PUBLIC NAVIGATION ORDER.
     * Total order is deterministic by id ASC only.
     */
    List<ScreenEntry> findByTitleId(UUID titleId);

    /**
     * Authoritative scalar projection for an entry's current video MediaAsset binding.
     *
     * <p>Used by post-lock current-read consistency checks to bypass Hibernate L1 entity
     * identity caching and observe fresh database column values.
     *
     * @param entryId           non-null ScreenEntry UUID
     * @param videoMediaAssetId attached video MediaAsset UUID, or null if detached
     */
    record EntryVideoBinding(UUID entryId, UUID videoMediaAssetId) {
        public EntryVideoBinding {
            java.util.Objects.requireNonNull(entryId, "entryId cannot be null.");
        }
    }

    /**
     * Lightweight scalar projection containing only fields needed to format public comment origin badges.
     */
    record PublishedEntryOrigin(
            UUID id,
            String slug,
            ScreenEntryType type,
            Integer number
    ) {
        public PublishedEntryOrigin {
            Objects.requireNonNull(id, "id cannot be null.");
            Objects.requireNonNull(type, "type cannot be null.");
        }
    }

    /**
     * Lightweight scalar projection including parent {@code titleId} for cross-title batch
     * notification origin resolution.
     */
    record PublishedEntryOriginWithTitle(
            UUID id,
            UUID titleId,
            String slug,
            ScreenEntryType type,
            Integer number
    ) {
        public PublishedEntryOriginWithTitle {
            Objects.requireNonNull(id, "id cannot be null.");
            Objects.requireNonNull(titleId, "titleId cannot be null.");
            Objects.requireNonNull(type, "type cannot be null.");
        }
    }

    record EntryTitleBinding(UUID entryId, UUID titleId) {
        public EntryTitleBinding {
            Objects.requireNonNull(entryId, "entryId cannot be null.");
            Objects.requireNonNull(titleId, "titleId cannot be null.");
        }
    }

    default List<EntryTitleBinding> findPublishedEntryTitleBindingsByVideoMediaAssetIdExcludingForShare(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        return List.of();
    }

    /**
     * Non-locking discovery/drift-verification projection of other PUBLISHED {@code (entryId, titleId)}
     * rows sharing {@code videoMediaAssetId}, ordered by {@code entryId ASC}.
     */
    default List<EntryTitleBinding> findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        return List.of();
    }

    default List<UUID> findPublishedOtherTitleIdsByVideoMediaAssetIdExcluding(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        return List.of();
    }

    /**
     * Generic retrieval of published entries for a title (excludes DRAFT and ARCHIVED).
     * NOTE: GENERIC ENTRY ORDER != PUBLIC NAVIGATION ORDER.
     * Total order is deterministic by id ASC only.
     */
    List<ScreenEntry> findPublishedByTitleId(UUID titleId);

    /**
     * Retrieves lightweight origin metadata strictly for published entries belonging to {@code titleId}
     * whose IDs appear in {@code entryIds}.
     */
    default List<PublishedEntryOrigin> findPublishedEntryOriginsByTitleIdAndEntryIds(
            UUID titleId,
            Collection<UUID> entryIds
    ) {
        if (titleId == null || entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        Set<UUID> requestedIds = new LinkedHashSet<>();
        for (UUID entryId : entryIds) {
            if (entryId != null) {
                requestedIds.add(entryId);
            }
        }
        if (requestedIds.isEmpty()) {
            return List.of();
        }
        return findPublishedByTitleId(titleId).stream()
                .filter(entry -> entry != null && requestedIds.contains(entry.getId()))
                .map(entry -> new PublishedEntryOrigin(entry.getId(), entry.getSlug(), entry.getType(), entry.getNumber()))
                .toList();
    }

    /**
     * Batch resolves lightweight published entry origin metadata for the requested entry IDs.
     * Strictly returns only {@code PUBLISHED} entries.
     */
    default List<PublishedEntryOriginWithTitle> findPublishedEntryOriginsByEntryIds(Collection<UUID> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<PublishedEntryOriginWithTitle> results = new java.util.ArrayList<>();
        for (UUID entryId : entryIds) {
            if (entryId == null) {
                continue;
            }
            findPublishedById(entryId).ifPresent(entry -> results.add(new PublishedEntryOriginWithTitle(
                    entry.getId(),
                    entry.getTitleId(),
                    entry.getSlug(),
                    entry.getType(),
                    entry.getNumber()
            )));
        }
        return List.copyOf(results);
    }

    /**
     * Executes an InnoDB locking current-read returning authoritative scalar
     * {@code (entryId, videoMediaAssetId)} bindings for PUBLISHED child entries of a title,
     * bypassing Hibernate's L1 persistence context cache.
     *
     * @param titleId parent ScreenTitle UUID
     * @return list of bindings ordered by {@code entryId ASC}
     */
    default List<EntryVideoBinding> findPublishedEntryVideoBindingsByTitleIdCurrentRead(UUID titleId) {
        return findPublishedByTitleId(titleId).stream()
                .sorted(java.util.Comparator.comparing(entry -> entry.getId().toString()))
                .map(entry -> new EntryVideoBinding(entry.getId(), entry.getVideoMediaAssetId()))
                .toList();
    }

    /**
     * Executes an InnoDB locking current-read returning authoritative scalar
     * {@code (entryId, videoMediaAssetId)} bindings for all child entries of a title,
     * bypassing Hibernate's L1 persistence context cache.
     *
     * @param titleId parent ScreenTitle UUID
     * @return list of bindings ordered by {@code entryId ASC}
     */
    default List<EntryVideoBinding> findEntryVideoBindingsByTitleIdCurrentRead(UUID titleId) {
        return findByTitleId(titleId).stream()
                .sorted(java.util.Comparator.comparing(entry -> entry.getId().toString()))
                .map(entry -> new EntryVideoBinding(entry.getId(), entry.getVideoMediaAssetId()))
                .toList();
    }

    /**
     * SERIES episode navigation primitive.
     * Retrieves only PUBLISHED entries of type EPISODE with valid positive number,
     * ordered deterministically for previous/next playback navigation:
     * ORDER BY number ASC, id ASC.
     */
    List<ScreenEntry> findPublishedEpisodesByTitleId(UUID titleId);

    /**
     * Batch queries the maximum published episode number (type EPISODE, status PUBLISHED, number > 0)
     * for a collection of title IDs in a single query.
     *
     * @param titleIds collection of title UUIDs to query
     * @return map of title ID to latest published episode number (positive integer)
     */
    java.util.Map<UUID, Integer> findLatestPublishedEpisodeNumbersByTitleIds(java.util.Collection<UUID> titleIds);

    /**
     * Finds the maximum published episode number for a single title ID.
     *
     * @param titleId title UUID
     * @return maximum published episode number, or null if no published episodes exist
     */
    Integer findLatestPublishedEpisodeNumberByTitleId(UUID titleId);

    boolean existsById(UUID id);

    boolean existsByTitleIdAndSlug(UUID titleId, String slug);

    default boolean existsActiveEpisodeByTitleIdAndNumber(UUID titleId, int episodeNumber) {
        return false;
    }

    /**
     * Inspects entry IDs referencing a given video MediaAsset ID using a physical locking current-read.
     *
     * <p>Executes {@code SELECT id FROM screen_entries WHERE video_media_asset_id = ? FOR UPDATE}
     * ensuring latest committed data visibility under MySQL REPEATABLE READ.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @return list of ScreenEntry UUIDs currently referencing the asset
     */
    List<UUID> findEntryIdsByVideoMediaAssetIdForUpdate(UUID videoMediaAssetId);

    /**
     * Inspects entry IDs referencing a given video MediaAsset ID using a non-locking read query.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @return list of ScreenEntry UUIDs currently referencing the asset
     */
    List<UUID> findEntryIdsByVideoMediaAssetId(UUID videoMediaAssetId);

    /**
     * Retrieves the attached videoMediaAssetId for an entry using a lightweight scalar query.
     *
     * @param id ScreenEntry UUID
     * @return Optional containing the attached video MediaAsset UUID, or empty
     */
    Optional<UUID> findVideoMediaAssetIdById(UUID id);

    /**
     * Batched scalar projection returning {@code (entryId, videoMediaAssetId)} bindings for
     * the requested {@code entryIds} without hydrating full aggregates or taking ScreenEntry
     * row locks (preserving Global Lock Order when called after locking ScreenEntryAudioTrack).
     */
    default List<EntryVideoBinding> findEntryVideoBindingsByEntryIds(Collection<UUID> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        return entryIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .map(this::findById)
                .flatMap(Optional::stream)
                .sorted(java.util.Comparator.comparing(entry -> entry.getId().toString()))
                .map(e -> new EntryVideoBinding(e.getId(), e.getVideoMediaAssetId()))
                .toList();
    }

    /**
     * Checks whether any ScreenEntry (other than excludingEntryId if non-null)
     * references the specified videoMediaAssetId where both the entry and its parent title are PUBLISHED.
     *
     * <p>Executes an InnoDB locking current-read across referencing entries.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @param excludingEntryId optional ScreenEntry UUID to exclude from evaluation, or null
     * @return true if at least one other published reference under a published title exists, false otherwise
     */
    boolean hasOtherPublishedReference(UUID videoMediaAssetId, UUID excludingEntryId);

    /**
     * Batch resolves Screen entries attached to any of the given video MediaAsset IDs (ZERO N+1,
     * backed by {@code idx_screen_entries_video_media_asset_id}).
     */
    default List<ScreenEntry> findByVideoMediaAssetIdIn(Collection<UUID> videoMediaAssetIds) {
        return List.of();
    }

    /**
     * Batch resolves Screen entries by primary key IDs (ZERO N+1).
     */
    default List<ScreenEntry> findAllByIdIn(Collection<UUID> entryIds) {
        return List.of();
    }

    /**
     * Bounded search returning distinct video MediaAsset IDs whose associated ScreenTitle or ScreenEntry
     * matches the case-insensitive query fragment (for central Media Operations queue search).
     */
    default List<UUID> findVideoMediaAssetIdsMatchingSearch(String query, int limit) {
        return List.of();
    }

    /**
     * Bounded search returning distinct ScreenEntry IDs whose title/slug or parent ScreenTitle
     * matches the case-insensitive query fragment (including entries without a video MediaAsset yet).
     */
    default List<UUID> findEntryIdsMatchingSearch(String query, int limit) {
        return List.of();
    }

    /**
     * Single-query bounded search returning {@code (entryId, videoMediaAssetId)} bindings for entries
     * matching {@code query} by entry title/slug or parent ScreenTitle title/slug.
     */
    default List<EntryVideoBinding> findEntryVideoBindingsMatchingSearch(String query, int limit) {
        List<UUID> ids = findEntryIdsMatchingSearch(query, limit);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return ids.stream().map(id -> new EntryVideoBinding(id, null)).toList();
    }
}
