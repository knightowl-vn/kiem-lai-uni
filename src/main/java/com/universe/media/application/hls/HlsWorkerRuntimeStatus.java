package com.universe.media.application.hls;

/**
 * Runtime execution status returned by a controlled run-once worker invocation (MS-08 HLS-2B3B2).
 */
public enum HlsWorkerRuntimeStatus {
    SUCCESS,
    IDLE,
    ADMISSION_REJECTED,
    SHUTDOWN_REQUESTED,
    STALE_OR_CANCELLED,
    ATTEMPT_TIMED_OUT,
    TRANSIENT_FAILURE,
    PERMANENT_FAILURE,
    OPERATIONAL_BLOCKED,
    CLAIM_OR_RUNTIME_ERROR,
    NOT_SAFELY_DRAINED
}
