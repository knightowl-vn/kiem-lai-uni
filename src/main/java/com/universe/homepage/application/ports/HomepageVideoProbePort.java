package com.universe.homepage.application.ports;

import java.nio.file.Path;

/**
 * Port for inspecting decorative MP4 video streams, codec, dimensions, duration, and audio-track absence
 * during Homepage decorative video upload validation (UIUX-HOME06C.2B V2).
 */
public interface HomepageVideoProbePort {

    HomepageVideoProbeMetadata probe(Path mp4File);

    record HomepageVideoProbeMetadata(
            String formatName,
            String videoCodec,
            int videoStreamCount,
            int audioStreamCount,
            int width,
            int height,
            double durationSeconds,
            long bitRateBps
    ) {
    }

    enum TimeoutPhase {
        SUBPROCESS_EXECUTION,
        STREAM_DRAIN
    }

    final class HomepageVideoProbeTimeoutException extends RuntimeException {
        private final TimeoutPhase phase;
        private final long timeoutMillis;
        private final long elapsedMillis;

        public HomepageVideoProbeTimeoutException(
                String message,
                TimeoutPhase phase,
                long timeoutMillis,
                long elapsedMillis
        ) {
            super(message);
            this.phase = phase;
            this.timeoutMillis = timeoutMillis;
            this.elapsedMillis = elapsedMillis;
        }

        public TimeoutPhase phase() {
            return phase;
        }

        public long timeoutMillis() {
            return timeoutMillis;
        }

        public long elapsedMillis() {
            return elapsedMillis;
        }
    }

    final class HomepageVideoProbeUnavailableException extends RuntimeException {
        public HomepageVideoProbeUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
