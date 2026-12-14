package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.UUID;

public class ScreenVideoReplacementNotFoundException extends BaseApplicationException {

    public ScreenVideoReplacementNotFoundException(UUID replacementId) {
        super(
                "SCREEN_VIDEO_REPLACEMENT_NOT_FOUND",
                "Không tìm thấy bản thay thế video [" + replacementId + "]."
        );
    }
}
