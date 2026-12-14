package com.universe.media.infrastructure.hls;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Stateful line-by-line parser for FFmpeg {@code -progress pipe:1 -nostats} stdout telemetry (CP06-E1).
 *
 * <p>Emits an immutable {@link FfmpegProgressSample} whenever a {@code progress=continue} or
 * {@code progress=end} block terminator arrives. Safely ignores {@code N/A}, negative, or malformed
 * fields without throwing or stalling subprocess stdout draining.
 */
public final class FfmpegProgressParser {

    public record FfmpegProgressSample(
            double encodedSeconds,
            Double fps,
            Double speedX,
            boolean ended
    ) {
    }

    private final Consumer<FfmpegProgressSample> sampleConsumer;

    private Double currentOutTimeSeconds = null;
    private Double currentFps = null;
    private Double currentSpeedX = null;

    public FfmpegProgressParser(Consumer<FfmpegProgressSample> sampleConsumer) {
        this.sampleConsumer = Objects.requireNonNull(sampleConsumer, "sampleConsumer cannot be null.");
    }

    public void acceptLine(String rawLine) {
        if (rawLine == null) {
            return;
        }
        String line = rawLine.trim();
        if (line.isEmpty()) {
            return;
        }
        int eq = line.indexOf('=');
        if (eq <= 0 || eq == line.length() - 1) {
            return;
        }
        String key = line.substring(0, eq).trim();
        String val = line.substring(eq + 1).trim();
        if (val.isEmpty() || "N/A".equalsIgnoreCase(val)) {
            return;
        }

        switch (key) {
            case "out_time_us" -> {
                Long us = parseNonNegativeLong(val);
                if (us != null) {
                    currentOutTimeSeconds = us / 1_000_000.0;
                }
            }
            case "out_time_ms" -> {
                // FFmpeg emits out_time_ms in microseconds in many versions; prefer out_time_us if already set
                if (currentOutTimeSeconds == null) {
                    Long raw = parseNonNegativeLong(val);
                    if (raw != null) {
                        currentOutTimeSeconds = raw / 1_000_000.0;
                    }
                }
            }
            case "fps" -> {
                Double parsed = parseNonNegativeDouble(val);
                if (parsed != null) {
                    currentFps = parsed;
                }
            }
            case "speed" -> {
                String cleaned = val.endsWith("x") || val.endsWith("X")
                        ? val.substring(0, val.length() - 1).trim()
                        : val;
                Double parsed = parseNonNegativeDouble(cleaned);
                if (parsed != null) {
                    currentSpeedX = parsed;
                }
            }
            case "progress" -> {
                boolean ended = "end".equalsIgnoreCase(val);
                if (ended || "continue".equalsIgnoreCase(val)) {
                    double encSec = currentOutTimeSeconds != null ? Math.max(0.0, currentOutTimeSeconds) : 0.0;
                    sampleConsumer.accept(new FfmpegProgressSample(encSec, currentFps, currentSpeedX, ended));
                    // Reset per-block fields for the next FFmpeg progress stanza
                    currentOutTimeSeconds = null;
                    currentFps = null;
                    currentSpeedX = null;
                }
            }
            default -> {
                // Ignore unrelated FFmpeg progress keys (bitrate, total_size, dup_frames, drop_frames, etc.)
            }
        }
    }

    private static Long parseNonNegativeLong(String raw) {
        try {
            long parsed = Long.parseLong(raw);
            return parsed >= 0L ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Double parseNonNegativeDouble(String raw) {
        try {
            double parsed = Double.parseDouble(raw);
            return (Double.isFinite(parsed) && parsed >= 0.0) ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
