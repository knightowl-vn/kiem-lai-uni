package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntryCharacter;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Screen-owned repository port for {@link ScreenEntryCharacter} associations and the
 * per-entry durable character-list concurrency revision.
 *
 * <p>Operates strictly on Screen domain objects and scalar UUIDs. Never exposes JPA entities
 * and never queries Wiki or Media persistence.
 */
public interface ScreenEntryCharacterRepositoryPort {

    int MAX_BATCH_ENTRY_IDS = 100;

    /**
     * Persists a single new or updated entry–character association.
     */
    ScreenEntryCharacter save(ScreenEntryCharacter character);

    /**
     * Persists a batch of new and/or reordered entry–character associations in the current transaction.
     *
     * <p>Preserves association identity and {@code createdAt} for existing rows while letting
     * the database uniqueness constraint {@code (screen_entry_id, wiki_article_id)} remain authoritative.
     */
    List<ScreenEntryCharacter> saveAll(Collection<ScreenEntryCharacter> characters);

    Optional<ScreenEntryCharacter> findById(UUID id);

    /**
     * Retrieves all character associations for one {@code ScreenEntry} in deterministic order:
     * {@code display_order ASC, id ASC}.
     */
    List<ScreenEntryCharacter> findByScreenEntryId(UUID screenEntryId);

    /**
     * Executes an InnoDB locking current-read ({@code FOR UPDATE}) returning authoritative
     * character associations for {@code screenEntryId} ordered by {@code display_order ASC, id ASC}.
     *
     * <p>Requires an active write transaction ({@code Propagation.MANDATORY}). Bypasses stale
     * Hibernate L1 cache and stale MySQL {@code REPEATABLE READ} MVCC snapshots after acquiring
     * the parent {@code ScreenEntry} lock.
     */
    List<ScreenEntryCharacter> findByScreenEntryIdForUpdate(UUID screenEntryId);

    /**
     * Retrieves character associations for a bounded collection of {@code ScreenEntry} IDs in a
     * single deterministic query ordered by {@code screen_entry_id ASC, display_order ASC, id ASC}.
     *
     * <p>Input and batch semantics:
     * <ul>
     *   <li>{@code null}, empty, or all-{@code null} collections return {@link List#of()} with zero DB queries.</li>
     *   <li>{@code null} elements are ignored and duplicate entry IDs are deduplicated.</li>
     *   <li>Exceeding {@link #MAX_BATCH_ENTRY_IDS} distinct non-null entry IDs throws
     *       {@link IllegalArgumentException} without silent truncation.</li>
     *   <li>Does not collapse identical {@code wikiArticleId} values across distinct entries.</li>
     * </ul>
     */
    List<ScreenEntryCharacter> findByScreenEntryIdIn(Collection<UUID> screenEntryIds);

    /**
     * Deletes only the specified association rows owned by {@code screenEntryId}.
     * Returns the number of deleted rows; empty input performs zero DB queries.
     */
    int deleteByScreenEntryIdAndIds(UUID screenEntryId, Collection<UUID> associationIds);

    /**
     * Reads the current durable {@code character_revision} for {@code screenEntryId}
     * using a lightweight non-locking scalar query.
     */
    Optional<Long> findCharacterRevision(UUID screenEntryId);

    /**
     * Reads the authoritative durable {@code character_revision} for {@code screenEntryId}
     * using an InnoDB locking current-read ({@code FOR UPDATE}), bypassing Hibernate L1 cache
     * and stale MVCC snapshots.
     *
     * <p>Requires an active transaction ({@code Propagation.MANDATORY}).
     */
    Optional<Long> findCharacterRevisionForUpdate(UUID screenEntryId);

    /**
     * Atomically advances {@code screen_entries.character_revision} from {@code expectedRevision}
     * to {@code expectedRevision + 1} within the active transaction.
     *
     * <p>Returns {@code true} iff the target entry exists and its current revision matched
     * {@code expectedRevision}. Returns {@code false} if the entry does not exist or the revision
     * was concurrently advanced (stale revision / ABA protection). Throws
     * {@link IllegalArgumentException} if {@code expectedRevision < 0} and
     * {@link IllegalStateException} if {@code expectedRevision == Long.MAX_VALUE}.
     */
    boolean advanceCharacterRevision(UUID screenEntryId, long expectedRevision);
}
