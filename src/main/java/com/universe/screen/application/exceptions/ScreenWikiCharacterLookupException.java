package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

/**
 * Thrown when a cross-context Wiki character contract lookup fails transiently or unexpectedly.
 *
 * <p>Distinguishes infrastructure/lookup unavailability from confirmed {@code MISSING} articles
 * and from fail-closed {@code AccessDeniedException} authorization rejections.
 */
public class ScreenWikiCharacterLookupException extends BaseApplicationException {

    public ScreenWikiCharacterLookupException(String message, Throwable cause) {
        super("SCREEN_WIKI_CHARACTER_LOOKUP_UNAVAILABLE", message, cause);
    }

    public ScreenWikiCharacterLookupException(String message) {
        super("SCREEN_WIKI_CHARACTER_LOOKUP_UNAVAILABLE", message);
    }
}
