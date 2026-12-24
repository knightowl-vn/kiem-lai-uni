package com.universe.screen.application.exceptions;

public class ScreenIncrementalHlsConflictException extends RuntimeException {

    private final String code;

    public ScreenIncrementalHlsConflictException(String code, String message) {
        super(message);
        this.code = code != null && !code.isBlank() ? code : "INCREMENTAL_HLS_CONFLICT";
    }

    public ScreenIncrementalHlsConflictException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code != null && !code.isBlank() ? code : "INCREMENTAL_HLS_CONFLICT";
    }

    public String getCode() {
        return code;
    }
}
