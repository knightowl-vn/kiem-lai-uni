package com.universe.media.infrastructure.hls;

/**
 * Warmup-gated Exponentially Weighted Moving Average (EWMA) ETA estimator for HLS encoding (CP06-E1).
 *
 * <p>Invariants:
 * <ul>
 *   <li>Returns {@code null} (honest unavailable ETA) during warmup: until at least
 *       {@code minWarmupWallSeconds} (default 10s) have elapsed OR at least
 *       {@code minWarmupEncodedFraction} (default 3%) of total duration has been encoded.</li>
 *   <li>Smooths encode rate (media seconds per wall-clock second) with {@code alpha = 0.25}.</li>
 *   <li>Never returns negative, NaN, or Infinite values; returns {@code null} when speed is zero
 *       or unmeasurable, and clamps to a sane upper bound (7 days).</li>
 * </ul>
 */
public final class EwmaEtaEstimator {

    public static final double DEFAULT_ALPHA = 0.25;
    public static final double DEFAULT_MIN_WARMUP_WALL_SECONDS = 10.0;
    public static final double DEFAULT_MIN_WARMUP_ENCODED_FRACTION = 0.03;
    public static final long DEFAULT_STALE_WINDOW_MILLIS = 25_000L;
    public static final long MAX_ETA_SECONDS = 7L * 24L * 3600L;
    private static final double MIN_MEASURABLE_RATE = 0.0005;

    private final double alpha;
    private final double minWarmupWallSeconds;
    private final double minWarmupEncodedFraction;
    private final long staleWindowMillis;
    private final double totalDurationSeconds;
    private final long startWallMillis;

    private long lastSampleWallMillis;
    private double lastEncodedSeconds;
    private Double ewmaMediaSecondsPerWallSecond;

    public EwmaEtaEstimator(double totalDurationSeconds, long startWallMillis) {
        this(
                totalDurationSeconds,
                startWallMillis,
                DEFAULT_ALPHA,
                DEFAULT_MIN_WARMUP_WALL_SECONDS,
                DEFAULT_MIN_WARMUP_ENCODED_FRACTION,
                DEFAULT_STALE_WINDOW_MILLIS
        );
    }

    public EwmaEtaEstimator(
            double totalDurationSeconds,
            long startWallMillis,
            double alpha,
            double minWarmupWallSeconds,
            double minWarmupEncodedFraction
    ) {
        this(
                totalDurationSeconds,
                startWallMillis,
                alpha,
                minWarmupWallSeconds,
                minWarmupEncodedFraction,
                DEFAULT_STALE_WINDOW_MILLIS
        );
    }

    public EwmaEtaEstimator(
            double totalDurationSeconds,
            long startWallMillis,
            double alpha,
            double minWarmupWallSeconds,
            double minWarmupEncodedFraction,
            long staleWindowMillis
    ) {
        if (!Double.isFinite(totalDurationSeconds) || totalDurationSeconds <= 0.0) {
            throw new IllegalArgumentException("totalDurationSeconds must be finite > 0.");
        }
        if (!Double.isFinite(alpha) || alpha <= 0.0 || alpha > 1.0) {
            throw new IllegalArgumentException("alpha must be in (0, 1].");
        }
        if (staleWindowMillis <= 0L) {
            throw new IllegalArgumentException("staleWindowMillis must be > 0.");
        }
        this.totalDurationSeconds = totalDurationSeconds;
        this.startWallMillis = startWallMillis;
        this.lastSampleWallMillis = startWallMillis;
        this.lastEncodedSeconds = 0.0;
        this.alpha = alpha;
        this.minWarmupWallSeconds = Math.max(0.0, minWarmupWallSeconds);
        this.minWarmupEncodedFraction = Math.max(0.0, minWarmupEncodedFraction);
        this.staleWindowMillis = staleWindowMillis;
    }

    /**
     * Records a new progress sample and returns the smoothed remaining video-encode ETA in seconds,
     * or {@code null} if still in warmup, speed is unmeasurable, or encoded media time has stagnated
     * past {@link #staleWindowMillis}.
     */
    public synchronized Long update(double encodedSeconds, Double reportedSpeedX, long nowWallMillis) {
        if (!Double.isFinite(encodedSeconds) || encodedSeconds < 0.0) {
            return null;
        }
        double clampedEncoded = Math.min(totalDurationSeconds, Math.max(lastEncodedSeconds, encodedSeconds));
        long elapsedWallMs = Math.max(0L, nowWallMillis - startWallMillis);
        double elapsedWallSec = elapsedWallMs / 1000.0;

        long deltaWallMs = Math.max(0L, nowWallMillis - lastSampleWallMillis);
        double deltaEncoded = clampedEncoded - lastEncodedSeconds;

        // If media time did not advance and has stagnated beyond staleWindowMillis, invalidate ETA.
        if (deltaEncoded <= 0.0 && deltaWallMs > staleWindowMillis) {
            return null;
        }

        Double observedRate = null;
        if (deltaWallMs >= 100L && deltaEncoded > 0.0) {
            double instantRate = deltaEncoded / (deltaWallMs / 1000.0);
            if (Double.isFinite(instantRate) && instantRate >= MIN_MEASURABLE_RATE) {
                observedRate = instantRate;
            }
        }
        // Only fall back to FFmpeg-reported speed when media time actually advanced (never during a stall).
        if (observedRate == null && deltaEncoded > 0.0 && reportedSpeedX != null
                && Double.isFinite(reportedSpeedX) && reportedSpeedX >= MIN_MEASURABLE_RATE) {
            observedRate = reportedSpeedX;
        }

        if (observedRate != null) {
            if (ewmaMediaSecondsPerWallSecond == null) {
                ewmaMediaSecondsPerWallSecond = observedRate;
            } else {
                ewmaMediaSecondsPerWallSecond = alpha * observedRate + (1.0 - alpha) * ewmaMediaSecondsPerWallSecond;
            }
        }

        if (clampedEncoded > lastEncodedSeconds) {
            lastEncodedSeconds = clampedEncoded;
            lastSampleWallMillis = Math.max(lastSampleWallMillis, nowWallMillis);
        }

        return computeEtaAt(clampedEncoded, elapsedWallSec, nowWallMillis);
    }

    /**
     * Re-evaluates the video-encode ETA at {@code nowWallMillis}, returning {@code null} if
     * encoded media time has stagnated past {@link #staleWindowMillis}.
     */
    public synchronized Long currentEtaIfFresh(long nowWallMillis) {
        long elapsedWallMs = Math.max(0L, nowWallMillis - startWallMillis);
        return computeEtaAt(lastEncodedSeconds, elapsedWallMs / 1000.0, nowWallMillis);
    }

    private Long computeEtaAt(double currentEncoded, double elapsedWallSec, long nowWallMillis) {
        long stagnationMs = Math.max(0L, nowWallMillis - lastSampleWallMillis);
        if (stagnationMs > staleWindowMillis) {
            return null;
        }
        double encodedFraction = currentEncoded / totalDurationSeconds;
        boolean warmedUp = elapsedWallSec >= minWarmupWallSeconds || encodedFraction >= minWarmupEncodedFraction;
        if (!warmedUp) {
            return null;
        }
        if (ewmaMediaSecondsPerWallSecond == null
                || !Double.isFinite(ewmaMediaSecondsPerWallSecond)
                || ewmaMediaSecondsPerWallSecond < MIN_MEASURABLE_RATE) {
            return null;
        }

        double remainingMediaSec = Math.max(0.0, totalDurationSeconds - currentEncoded);
        double rawEta = remainingMediaSec / ewmaMediaSecondsPerWallSecond;
        if (!Double.isFinite(rawEta) || rawEta < 0.0) {
            return null;
        }
        long rounded = Math.round(rawEta);
        return Math.min(MAX_ETA_SECONDS, Math.max(0L, rounded));
    }

    public synchronized Double currentSmoothedSpeedX() {
        return ewmaMediaSecondsPerWallSecond;
    }
}
