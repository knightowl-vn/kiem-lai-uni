package com.universe.wiki.contracts.interfaces;

import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Authorized Admin-only Wiki character contract for eligibility validation and stale-reference diagnostics.
 *
 * <p>Separated from {@link WikiCharacterPublicContract} so ordinary public read paths never obtain
 * non-public Wiki lifecycle metadata. Every operation enforces fail-closed Admin authorization
 * ({@code ADMIN} or {@code SUPER_ADMIN}) at the application boundary.
 *
 * <p>Neither method resolves Media images or loads full article bodies.
 */
public interface WikiCharacterAdminContract {

    int MAX_BATCH_IDS = 100;

    /**
     * Validates which requested Wiki article UUIDs currently satisfy
     * {@code ArticleType.CHARACTER && ArticleStatus.PUBLISHED}.
     *
     * <p>Point-in-time validation snapshot only; does not establish cross-context atomicity
     * with subsequent mutations in another module. Performs zero Media image resolution.
     *
     * <p>Input and batch semantics:
     * <ul>
     *   <li>Admin authorization is enforced first before any early return.</li>
     *   <li>{@code null}, empty, or all-{@code null} collections return an empty set without DB calls.</li>
     *   <li>{@code null} elements are ignored; duplicate UUIDs are deduplicated.</li>
     *   <li>Exceeding {@link #MAX_BATCH_IDS} distinct non-null IDs throws {@link IllegalArgumentException}
     *       without silent truncation.</li>
     * </ul>
     *
     * @param articleIds stable Wiki article UUIDs to validate
     * @return unmodifiable set of currently eligible {@code PUBLISHED} {@code CHARACTER} UUIDs
     */
    Set<UUID> findEligibleCharacterIds(Collection<UUID> articleIds);

    /**
     * Resolves minimal Admin diagnostic snapshots for existing Wiki character references so
     * authorized Admin workflows can distinguish {@code ELIGIBLE}, {@code DRAFT_CHARACTER},
     * {@code ARCHIVED_CHARACTER}, {@code NON_CHARACTER}, and {@code MISSING}.
     *
     * <p>Missing rows are returned explicitly with {@code WikiCharacterDiagnosticState.MISSING};
     * repository or infrastructure lookup failures propagate instead of being converted into {@code MISSING}.
     * Performs zero Media image resolution.
     *
     * <p>Input and batch semantics:
     * <ul>
     *   <li>Admin authorization is enforced first before any early return.</li>
     *   <li>{@code null}, empty, or all-{@code null} collections return an empty map without DB calls.</li>
     *   <li>{@code null} elements are ignored; duplicate UUIDs are deduplicated preserving first-seen order.</li>
     *   <li>Exceeding {@link #MAX_BATCH_IDS} distinct non-null IDs throws {@link IllegalArgumentException}
     *       without silent truncation.</li>
     * </ul>
     *
     * @param articleIds stable Wiki article UUIDs to inspect
     * @return unmodifiable map keyed by every distinct requested UUID
     */
    Map<UUID, WikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(Collection<UUID> articleIds);
}
