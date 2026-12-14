package com.universe.screen.application.exceptions;

/**
 * Thrown when updating a {@code ScreenTitle}'s {@code ScreenStructure} would violate
 * {@code ScreenEntryCompatibility} with one or more existing child {@code ScreenEntry} rows.
 *
 * <p>Extends {@link IllegalArgumentException} to preserve domain/application compatibility
 * while allowing Admin controllers to flash a safe, actionable Vietnamese validation error.
 */
public class InvalidScreenTitleStructureChangeException extends IllegalArgumentException {

    public InvalidScreenTitleStructureChangeException(String message) {
        super(message);
    }
}
