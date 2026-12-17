package com.universe.homepage.domain;

import com.universe.homepage.contracts.dto.HomepageMotionEasing;
import com.universe.homepage.contracts.dto.HomepageMotionPreset;
import com.universe.homepage.contracts.dto.HomepageMotionReplayMode;

import java.util.Locale;
import java.util.Set;

/**
 * Pure value object for controlled per-device text entrance motion (Shared Contract v1.3).
 *
 * <p>All parameters are strictly bounded and typed; never stores arbitrary CSS, keyframes, or JS.
 */
public record HomepageTextMotionConfig(
        String preset,
        Integer durationMs,
        Integer delayMs,
        Integer distancePx,
        String easing,
        String replayMode
) {

    public static final int DURATION_MIN_MS = 200;
    public static final int DURATION_MAX_MS = 2000;
    public static final int DEFAULT_DURATION_MS = 1000;

    public static final int DELAY_MIN_MS = 0;
    public static final int DELAY_MAX_MS = 800;
    public static final int DEFAULT_DELAY_MS = 0;

    public static final int DISTANCE_MIN_PX = 0;
    public static final int DISTANCE_MAX_PX = 80;
    public static final int DEFAULT_DISTANCE_PX = 32;

    public static final String DEFAULT_PRESET = HomepageMotionPreset.DEFAULT.name();
    public static final String DEFAULT_EASING = HomepageMotionEasing.EASE_OUT.name();
    public static final String DEFAULT_REPLAY_MODE = HomepageMotionReplayMode.EVERY_ENTRY.name();

    public static final Set<String> ALLOWED_PRESETS = Set.of(
            "DEFAULT",
            "NONE",
            "FADE_IN",
            "FADE_UP",
            "FADE_DOWN",
            "SLIDE_RIGHT",
            "SLIDE_LEFT",
            "ZOOM_IN",
            "BLUR_REVEAL",
            "STAGGER_REVEAL"
    );

    public static final Set<String> ALLOWED_EASINGS = Set.of(
            "EASE_OUT",
            "EASE_IN_OUT",
            "CINEMATIC",
            "LINEAR"
    );

    public static final Set<String> ALLOWED_REPLAY_MODES = Set.of(
            "EVERY_ENTRY",
            "ONCE_PER_PAGE"
    );

    public static boolean isAllowedPreset(String value) {
        return value == null || ALLOWED_PRESETS.contains(value);
    }

    public static boolean isAllowedEasing(String value) {
        return value == null || ALLOWED_EASINGS.contains(value);
    }

    public static boolean isAllowedReplayMode(String value) {
        return value == null || ALLOWED_REPLAY_MODES.contains(value);
    }

    public static HomepageTextMotionConfig defaultCustomMotion() {
        return new HomepageTextMotionConfig(
                HomepageMotionPreset.FADE_UP.name(),
                DEFAULT_DURATION_MS,
                DEFAULT_DELAY_MS,
                DEFAULT_DISTANCE_PX,
                DEFAULT_EASING,
                DEFAULT_REPLAY_MODE
        );
    }

    public HomepageTextMotionConfig normalized() {
        String p = normalizeUpper(preset);
        if (p == null) {
            p = DEFAULT_PRESET;
        }
        String e = normalizeUpper(easing);
        if (e == null) {
            e = DEFAULT_EASING;
        }
        String r = normalizeUpper(replayMode);
        if (r == null) {
            r = DEFAULT_REPLAY_MODE;
        }
        Integer dur = durationMs != null ? durationMs : DEFAULT_DURATION_MS;
        Integer del = delayMs != null ? delayMs : DEFAULT_DELAY_MS;
        Integer dist = distancePx != null ? distancePx : DEFAULT_DISTANCE_PX;
        return new HomepageTextMotionConfig(p, dur, del, dist, e, r);
    }

    public boolean isNativeDefault() {
        String p = normalizeUpper(preset);
        return p == null || DEFAULT_PRESET.equals(p);
    }

    private static String normalizeUpper(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }
}
