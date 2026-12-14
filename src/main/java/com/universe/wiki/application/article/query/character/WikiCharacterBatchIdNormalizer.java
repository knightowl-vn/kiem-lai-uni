package com.universe.wiki.application.article.query.character;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Shared batch-ID normalization and strict bound validation for Wiki character lookup contracts.
 *
 * <p>Never silently truncates valid input: when distinct non-null IDs exceed {@code maxBatchSize},
 * throws {@link IllegalArgumentException}.
 */
final class WikiCharacterBatchIdNormalizer {

    private WikiCharacterBatchIdNormalizer() {
    }

    static Set<UUID> normalize(Collection<UUID> articleIds, int maxBatchSize) {
        if (articleIds == null || articleIds.isEmpty()) {
            return Set.of();
        }

        Set<UUID> distinct = new LinkedHashSet<>();
        for (UUID id : articleIds) {
            if (id != null) {
                distinct.add(id);
                if (distinct.size() > maxBatchSize) {
                    throw new IllegalArgumentException(
                            "Số lượng ID nhân vật Wiki trong một lần tra cứu không được vượt quá "
                                    + maxBatchSize
                                    + "."
                    );
                }
            }
        }
        return distinct;
    }
}
