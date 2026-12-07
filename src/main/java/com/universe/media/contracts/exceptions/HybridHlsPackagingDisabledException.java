package com.universe.media.contracts.exceptions;

/**
 * Thrown fail-closed when a caller attempts to request asynchronous Hybrid HLS packaging
 * while {@code media.hls.hybrid.request.enabled} is disabled.
 */
public class HybridHlsPackagingDisabledException extends RuntimeException {

    public HybridHlsPackagingDisabledException(String message) {
        super(message);
    }
}
