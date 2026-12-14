package com.universe.screen.infrastructure.wiki;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Internal helper normalizing and chunking distinct non-null UUIDs into bounded batches
 * conforming to Wiki character contract batch limits without silent truncation.
 */
final class ScreenWikiCharacterChunkSupport {

    private ScreenWikiCharacterChunkSupport() {
    }

    static List<List<UUID>> chunkDistinctNonNullIds(Collection<UUID> ids, int maxBatchSize) {
        if (maxBatchSize <= 0) {
            throw new IllegalArgumentException("maxBatchSize must be positive.");
        }
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }

        Set<UUID> distinct = new LinkedHashSet<>();
        for (UUID id : ids) {
            if (id != null) {
                distinct.add(id);
            }
        }
        if (distinct.isEmpty()) {
            return List.of();
        }

        List<UUID> ordered = new ArrayList<>(distinct);
        int total = ordered.size();
        List<List<UUID>> chunks = new ArrayList<>((total + maxBatchSize - 1) / maxBatchSize);
        for (int start = 0; start < total; start += maxBatchSize) {
            int end = Math.min(start + maxBatchSize, total);
            chunks.add(List.copyOf(ordered.subList(start, end)));
        }
        return List.copyOf(chunks);
    }
}
