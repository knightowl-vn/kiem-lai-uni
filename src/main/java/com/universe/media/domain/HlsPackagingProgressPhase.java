package com.universe.media.domain;

/**
 * Bounded durable execution phases persisted in {@code media_video_packaging_jobs.progress_phase}
 * (V107 {@code chk_hls_job_progress_phase_v107}).
 */
public enum HlsPackagingProgressPhase {
    QUEUED,
    PROBING_SOURCE,
    ENCODING_VIDEO,
    UPLOADING_VIDEO,
    VERIFYING_VIDEO,
    PROCESSING_AUDIO,
    FINALIZING,
    COMPLETED,
    FAILED,
    CANCELLED;

    public static HlsPackagingProgressPhase fromNullableString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return HlsPackagingProgressPhase.valueOf(raw.trim());
    }
}
