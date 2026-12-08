package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

/**
 * Infrastructure-translated duplicate unique-key violation on {@code screen_entry_video_replacements},
 * allowing application use cases to converge cleanly outside the rolled-back reservation transaction
 * without depending on Spring DAO packages.
 */
public class ScreenVideoReplacementDuplicateKeyException extends BaseApplicationException {

    public ScreenVideoReplacementDuplicateKeyException(String message, Throwable cause) {
        super("SCREEN_VIDEO_REPLACEMENT_DUPLICATE_KEY", message, cause);
    }
}
