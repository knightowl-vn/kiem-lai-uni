package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenFranchise;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal identity-oriented repository port for {@link ScreenFranchise}.
 */
public interface ScreenFranchiseRepositoryPort {

    /**
     * Persists or updates a {@link ScreenFranchise}.
     *
     * @param franchise franchise aggregate to persist
     * @return persisted franchise
     * @throws com.universe.screen.application.exceptions.ScreenFranchiseSlugAlreadyExistsException if unique slug conflict occurs
     */
    ScreenFranchise save(ScreenFranchise franchise);

    Optional<ScreenFranchise> findById(UUID id);

    default boolean supportsBatchFindByIds() {
        return false;
    }

    default Map<UUID, ScreenFranchise> findByIds(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, ScreenFranchise> result = new LinkedHashMap<>();
        for (UUID id : ids) {
            if (id != null && !result.containsKey(id)) {
                findById(id).ifPresent(f -> result.put(id, f));
            }
        }
        return result;
    }

    Optional<ScreenFranchise> findBySlug(String slug);

    List<ScreenFranchise> findAll();

    boolean existsById(UUID id);

    boolean existsBySlug(String slug);
}
