package com.universe.wiki.contracts.dto.character;

/**
 * Diagnostic classification of an existing Wiki article reference inspected by authorized Admin workflows.
 */
public enum WikiCharacterDiagnosticState {

    /**
     * Existing Wiki article with {@code CHARACTER} type and {@code PUBLISHED} status.
     */
    ELIGIBLE,

    /**
     * Existing Wiki {@code CHARACTER} article currently in {@code DRAFT} status.
     */
    DRAFT_CHARACTER,

    /**
     * Existing Wiki {@code CHARACTER} article currently in {@code ARCHIVED} status.
     */
    ARCHIVED_CHARACTER,

    /**
     * Existing Wiki article whose current classification is not {@code CHARACTER}.
     */
    NON_CHARACTER,

    /**
     * No Wiki article row exists for the requested stable UUID.
     */
    MISSING
}
