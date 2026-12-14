package com.universe.screen.application.ports;

import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Screen-local application port for authorized Admin-only Wiki character eligibility validation
 * and stale-reference diagnostics.
 *
 * <p>Strictly separated from {@link ScreenWikiCharacterPublicPort}. Implementations transparently
 * chunk collections larger than the underlying Wiki contract batch limit without silent truncation,
 * perform zero Media image delivery work, and propagate authorization or lookup failures cleanly.
 */
public interface ScreenWikiCharacterAdminPort {

    /**
     * Validates which requested Wiki article UUIDs currently satisfy
     * {@code CHARACTER + PUBLISHED} (point-in-time validation snapshot).
     */
    Set<UUID> findEligibleCharacterIds(Collection<UUID> wikiArticleIds);

    /**
     * Resolves minimal Admin diagnostic snapshots for existing Wiki character references.
     *
     * <p>Confirmed absent articles are returned with {@code MISSING}; lookup/infrastructure
     * failures throw {@link com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException}
     * rather than converting failures into {@code MISSING}.
     */
    Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(Collection<UUID> wikiArticleIds);
}
