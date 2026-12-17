package com.universe.homepage.application.ports;

import java.nio.file.Path;

/**
 * Outbound port for bounded single-frame poster extraction from validated Homepage decorative MP4 videos
 * (UIUX-HOME06C.2C-CLOSE05-MASTER).
 */
public interface HomepageVideoPosterPort {

    /**
     * Whether bounded server-side video poster extraction is enabled.
     * Independently configurable from full-video transcoding so compliant videos can still obtain
     * automatic posters when {@code homepage.video.preparation.enabled=false}.
     */
    boolean isEnabled();

    /**
     * Extracts a single optimized static poster frame from an already-validated MP4 file without
     * transcoding the full video.
     *
     * @param videoFile            local validated MP4 path
     * @param videoDurationSeconds probed duration in seconds (used to bound candidate timestamps)
     * @param explicitTimestampMs  optional explicit timestamp in milliseconds; when {@code null}, uses
     *                             bounded deterministic non-blank candidate selection
     * @return validated static image bytes and extraction metadata
     */
    ExtractedPoster extractPoster(Path videoFile, double videoDurationSeconds, Integer explicitTimestampMs);

    record ExtractedPoster(
            byte[] imageBytes,
            String mimeType,
            String extension,
            int timestampMs,
            int width,
            int height
    ) {
    }

    final class HomepageVideoPosterTimeoutException extends RuntimeException {
        private final long timeoutMillis;
        private final long elapsedMillis;

        public HomepageVideoPosterTimeoutException(String message, long timeoutMillis, long elapsedMillis) {
            super(message);
            this.timeoutMillis = timeoutMillis;
            this.elapsedMillis = elapsedMillis;
        }

        public long timeoutMillis() {
            return timeoutMillis;
        }

        public long elapsedMillis() {
            return elapsedMillis;
        }
    }

    final class HomepageVideoPosterBusyException extends RuntimeException {
        public HomepageVideoPosterBusyException(String message) {
            super(message);
        }
    }

    final class HomepageVideoPosterUnavailableException extends RuntimeException {
        public HomepageVideoPosterUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
