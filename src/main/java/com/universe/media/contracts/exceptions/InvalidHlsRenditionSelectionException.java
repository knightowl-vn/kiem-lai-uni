package com.universe.media.contracts.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.List;

/**
 * Thrown fail-closed (HTTP 400) when a caller supplies an invalid, empty, unknown,
 * or source-incompatible HLS video rendition selection.
 */
public class InvalidHlsRenditionSelectionException extends BaseApplicationException {

    public static final String ERROR_CODE = "INVALID_HLS_RENDITION_SELECTION";

    private final List<String> requestedRenditions;
    private final List<String> supportedRenditions;

    public InvalidHlsRenditionSelectionException(String message) {
        this(message, List.of(), List.of());
    }

    public InvalidHlsRenditionSelectionException(
            String message,
            List<String> requestedRenditions,
            List<String> supportedRenditions
    ) {
        super(ERROR_CODE, message);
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
