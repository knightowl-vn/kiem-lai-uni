package com.universe.homepage.application.ports;

import java.nio.file.Path;

/**
 * Bounded FFmpeg video preparation port for optional administrator-confirmed normalization of
 * non-compliant decorative Homepage MP4 uploads (UIUX-HOME06C.2C-CLOSE03).
 *
 * <p>Strictly scoped to short silent H.264 decorative Homepage clips — never a general-purpose
 * transcoding pipeline and never connected to MS08 Screen/HLS packaging.
 */
public interface HomepageVideoPreparePort {

    boolean isEnabled();

    void prepare(Path inputFile, Path outputFile, VideoPrepareSpec spec);

    record VideoPrepareSpec(
            int cropX,
            int cropY,
            int cropWidth,
            int cropHeight,
            int targetWidth,
            int targetHeight,
            double trimStartSeconds,
            double trimDurationSeconds,
            long targetVideoBitrateKbps
    ) {
        public VideoPrepareSpec {
            if (cropX < 0 || cropY < 0 || cropWidth <= 0 || cropHeight <= 0) {
                throw new IllegalArgumentException("Thông số vùng cắt video không hợp lệ.");
            }
            if (targetWidth <= 0 || targetHeight <= 0) {
                throw new IllegalArgumentException("Kích thước đầu ra video không hợp lệ.");
            }
            if (trimStartSeconds < 0.0d || !Double.isFinite(trimStartSeconds)
                    || trimDurationSeconds <= 0.0d || !Double.isFinite(trimDurationSeconds)) {
                throw new IllegalArgumentException("Khoảng thời gian cắt video không hợp lệ.");
            }
            if (targetVideoBitrateKbps < 200L || targetVideoBitrateKbps > 8_000L) {
                throw new IllegalArgumentException("Tốc độ bit mục tiêu nằm ngoài giới hạn an toàn.");
            }
        }
    }

    final class HomepageVideoPrepareTimeoutException extends RuntimeException {
        private final long timeoutMillis;
        private final long elapsedMillis;

        public HomepageVideoPrepareTimeoutException(String message, long timeoutMillis, long elapsedMillis) {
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

    final class HomepageVideoPrepareBusyException extends RuntimeException {
        public HomepageVideoPrepareBusyException(String message) {
            super(message);
        }
    }

    final class HomepageVideoPrepareUnavailableException extends RuntimeException {
        public HomepageVideoPrepareUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
