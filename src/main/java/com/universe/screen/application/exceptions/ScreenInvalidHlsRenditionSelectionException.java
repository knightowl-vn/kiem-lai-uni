package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.List;

/**
 * Screen-owned exception thrown fail-closed (HTTP 400) when requested HLS video renditions
 * are empty, unknown, or incompatible with the probed source video resolution.
 */
public class ScreenInvalidHlsRenditionSelectionException extends BaseApplicationException {

    public static final String ERROR_CODE = "INVALID_HLS_RENDITION_SELECTION";

    private final List<String> requestedRenditions;
    private final List<String> supportedRenditions;

    public ScreenInvalidHlsRenditionSelectionException(String message) {
        this(message, List.of(), List.of(), null);
    }

    public ScreenInvalidHlsRenditionSelectionException(
            String message,
            List<String> requestedRenditions,
            List<String> supportedRenditions
    ) {
        this(message, requestedRenditions, supportedRenditions, null);
    }

    public ScreenInvalidHlsRenditionSelectionException(
            String message,
            List<String> requestedRenditions,
            List<String> supportedRenditions,
            Throwable cause
    ) {
        super(ERROR_CODE, message, cause);
        this.requestedRenditions = requestedRenditions != null ? List.copyOf(requestedRenditions) : List.of();
        this.supportedRenditions = supportedRenditions != null ? List.copyOf(supportedRenditions) : List.of();
    }

    public List<String> getRequestedRenditions() {
        return requestedRenditions;
    }

    public List<String> getSupportedRenditions() {
        return supportedRenditions;
    }
}
