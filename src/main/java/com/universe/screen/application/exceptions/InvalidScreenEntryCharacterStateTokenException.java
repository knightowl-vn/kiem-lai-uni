package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

/**
 * Thrown when a submitted ScreenEntry character-list concurrency state token is missing,
 * malformed, uses an unsupported format/version, or does not match the target {@code ScreenEntry}.
 */
public class InvalidScreenEntryCharacterStateTokenException extends BaseApplicationException {

    public InvalidScreenEntryCharacterStateTokenException(String message) {
        super("SCREEN_ENTRY_CHARACTER_INVALID_STATE_TOKEN", message);
    }

    public InvalidScreenEntryCharacterStateTokenException(String message, Throwable cause) {
        super("SCREEN_ENTRY_CHARACTER_INVALID_STATE_TOKEN", message, cause);
    }
}
