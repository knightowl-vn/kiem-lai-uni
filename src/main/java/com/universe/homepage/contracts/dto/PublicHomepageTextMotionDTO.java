package com.universe.homepage.contracts.dto;

/**
 * Immutable public rendering contract for per-device scene text entrance motion (Shared Contract v1.3).
 *
 * <p>{@code null} or {@link HomepageMotionPreset#DEFAULT} on core scenes emits zero custom motion attributes
 * and preserves the locked HOME04 native choreography verbatim.
 */
public record PublicHomepageTextMotionDTO(
        HomepageMotionPreset preset,
        int durationMs,
        int delayMs,
        int distancePx,
        HomepageMotionEasing easing,
        HomepageMotionReplayMode replayMode
) {
}
