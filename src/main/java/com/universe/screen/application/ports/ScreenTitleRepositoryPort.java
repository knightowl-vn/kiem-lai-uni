package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTitle;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Repository port for {@link ScreenTitle}.
 */
public interface ScreenTitleRepositoryPort {

    ScreenTitle save(ScreenTitle title);

    Optional<ScreenTitle> findById(UUID id);

    Optional<ScreenTitle> findByIdForUpdate(UUID id);

    /**
     * Executes an InnoDB {@code LOCK IN SHARE MODE} scalar current-read for a ScreenTitle's
     * authoritative publication status, bypassing MVCC snapshots and Hibernate L1 cache while
     * permitting concurrent shared access across sibling entries.
     */
    default Optional<com.universe.screen.domain.ScreenPublicationStatus> findStatusByIdForShare(UUID id) {
        return findById(id).map(ScreenTitle::getStatus);
    }

    Optional<ScreenTitle> findBySlug(String slug);

    Optional<ScreenTitle> findPublishedById(UUID id);

    Optional<ScreenTitle> findPublishedBySlug(String slug);

    List<ScreenTitle> findByFranchiseId(UUID franchiseId);

    List<ScreenTitle> findPublishedByFranchiseId(UUID franchiseId);

    List<ScreenTitle> findAll();

    Map<UUID, ScreenTitle> findTitlesByIds(Set<UUID> titleIds);

    record ScreenTitlePage(
            List<ScreenTitle> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
        public ScreenTitlePage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    ScreenTitlePage findPublishedTitles(int page, int size);

    default List<ScreenTitle> findPublishedSearchCandidates(String foldedQuery, String escapedFoldedQuery, int limit) {
        return List.of();
    }

    boolean existsById(UUID id);

    boolean existsBySlug(String slug);
}
