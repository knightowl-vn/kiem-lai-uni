package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.UUID;

/**
 * Thrown when a duplicate {@code (screen_entry_id, wiki_article_id)} association violates
 * the authoritative uniqueness constraint in Screen persistence.
 */
public class DuplicateScreenEntryCharacterException extends BaseApplicationException {

    public DuplicateScreenEntryCharacterException(UUID screenEntryId, UUID wikiArticleId) {
        super("SCREEN_ENTRY_CHARACTER_DUPLICATE",
                "Nhân vật Wiki (" + wikiArticleId + ") đã được gắn với ScreenEntry (" + screenEntryId + ").");
    }

    public DuplicateScreenEntryCharacterException(UUID screenEntryId, UUID wikiArticleId, Throwable cause) {
        super("SCREEN_ENTRY_CHARACTER_DUPLICATE",
                "Nhân vật Wiki (" + wikiArticleId + ") đã được gắn với ScreenEntry (" + screenEntryId + ").", cause);
    }

    public DuplicateScreenEntryCharacterException(String message, Throwable cause) {
        super("SCREEN_ENTRY_CHARACTER_DUPLICATE", message, cause);
    }
}
