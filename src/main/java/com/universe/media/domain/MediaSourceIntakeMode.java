package com.universe.media.domain;

/**
 * Source acquisition mode for durable asynchronous source intake (MS08-NEXT05-06).
 */
public enum MediaSourceIntakeMode {
    /**
     * Existing original MP4 already residing inside the Worker's configured source library.
     * Zero network transfer required; proceeds directly to background validation.
     */
    WORKER_LIBRARY,

    /**
     * Original MP4 transferred directly from an Admin browser to the dedicated Worker upload listener
     * via resumable chunked upload (tus v1.0.0 subset), then verified in background.
     */
    REMOTE_UPLOAD
}
