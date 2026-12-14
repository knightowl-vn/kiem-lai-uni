package com.universe.screen.infrastructure.persistence;

import java.time.Instant;

/**
 * Native SQL scalar projection for InnoDB locking current-reads of {@code screen_entry_characters},
 * bypassing Hibernate's L1 entity cache.
 */
public interface ScreenEntryCharacterRowProjection {

    String getId();

    String getScreenEntryId();

    String getWikiArticleId();

    int getDisplayOrder();

    Instant getCreatedAt();

    Instant getUpdatedAt();
}
