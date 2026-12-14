package com.universe.screen.application.dto;

/**
 * Screen-owned Admin diagnostic classification for an existing ScreenEntry-to-Wiki character link.
 */
public enum ScreenWikiCharacterDiagnosticState {

    /**
     * Wiki article exists and is currently {@code CHARACTER} + {@code PUBLISHED}.
     */
    ELIGIBLE,

    /**
     * Wiki article exists as {@code CHARACTER} but is currently {@code DRAFT}.
     */
    DRAFT_CHARACTER,

    /**
     * Wiki article exists as {@code CHARACTER} but is currently {@code ARCHIVED}.
     */
    ARCHIVED_CHARACTER,

    /**
     * Wiki article exists but is no longer classified as {@code CHARACTER}.
     */
    NON_CHARACTER,

    /**
     * Wiki diagnostics lookup succeeded and confirmed no Wiki article exists for this UUID.
     */
    MISSING,

    /**
     * Wiki diagnostics lookup failed transiently; existence/status could not be verified.
     * Distinct from {@link #MISSING} so transient failures never misclassify valid rows as deleted.
     */
    UNAVAILABLE
}
