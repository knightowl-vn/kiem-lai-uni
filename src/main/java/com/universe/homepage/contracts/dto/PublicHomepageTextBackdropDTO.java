package com.universe.homepage.contracts.dto;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Public rendering contract for per-device rectangular text-local readability backdrop
 * (UIUX-HOME06C.2C-CLOSE08A).
 *
 * <p>Exclusively renders a rectangular translucent card with square corners ({@code border-radius: 0px}).
 * At {@code softnessPercent == 0}, renders a crisp square-cornered rectangle ({@code mask-image: none}).
 * At {@code softnessPercent > 0}, progressively feathers all four rectangular sides via a separable
 * two-axis linear mask ({@code mask-composite: intersect}) without ever becoming elliptical or rounded.
 */
public record PublicHomepageTextBackdropDTO(
        boolean enabled,
        String color,
        int opacityPercent,
        int softnessPercent,
        int extentPercent
) {

    private static final Pattern HEX_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    /**
     * Produces a deterministic, injection-safe rectangular fill CSS value shared identically
     * with {@code home-scrim.js} ({@code KiemLaiHomeScrim.buildTextBackdropCss}).
     */
    public String toCssBackground() {
        if (!enabled || opacityPercent <= 0) {
            return "none";
        }
        String safeHex = (color != null && HEX_PATTERN.matcher(color.trim()).matches())
                ? color.trim().toUpperCase(Locale.ROOT)
                : "#0C1018";
        int r = Integer.parseInt(safeHex.substring(1, 3), 16);
        int g = Integer.parseInt(safeHex.substring(3, 5), 16);
        int b = Integer.parseInt(safeHex.substring(5, 7), 16);

        int safeOpacity = Math.max(0, Math.min(100, opacityPercent));
        double peakAlpha = safeOpacity / 100.0d;
        return String.format(
                Locale.ROOT,
                "linear-gradient(0deg, rgba(%d,%d,%d,%.3f), rgba(%d,%d,%d,%.3f))",
                r, g, b, peakAlpha,
                r, g, b, peakAlpha
        );
    }

    /**
     * Produces a deterministic two-axis rectangular edge-feathering CSS {@code mask-image}
     * (combined with {@code mask-composite: intersect} / {@code -webkit-mask-composite: source-in}).
     * Returns {@code "none"} when disabled, zero opacity, or {@code softnessPercent == 0}.
     */
    public String toCssMaskImage() {
        if (!enabled || opacityPercent <= 0) {
            return "none";
        }
        int safeSoftness = Math.max(0, Math.min(100, softnessPercent));
        if (safeSoftness == 0) {
            return "none";
        }
        double feather = (safeSoftness / 100.0d) * 32.0d;
        double mid = feather * 0.45d;
        double endInner = 100.0d - feather;
        double endMid = 100.0d - mid;

        return String.format(
                Locale.ROOT,
                "linear-gradient(90deg, rgba(0,0,0,0) 0%%, rgba(0,0,0,0.42) %.1f%%, rgba(0,0,0,1) %.1f%%, rgba(0,0,0,1) %.1f%%, rgba(0,0,0,0.42) %.1f%%, rgba(0,0,0,0) 100%%), "
                        + "linear-gradient(180deg, rgba(0,0,0,0) 0%%, rgba(0,0,0,0.42) %.1f%%, rgba(0,0,0,1) %.1f%%, rgba(0,0,0,1) %.1f%%, rgba(0,0,0,0.42) %.1f%%, rgba(0,0,0,0) 100%%)",
                mid, feather, endInner, endMid,
                mid, feather, endInner, endMid
        );
    }

    public String toCssInsetDesktop() {
        int safeExtent = Math.max(0, Math.min(60, extentPercent));
        int padY = (int) Math.round(16.0d + safeExtent * 1.4d);
        int padX = (int) Math.round(22.0d + safeExtent * 1.6d);
        return String.format(Locale.ROOT, "-%dpx -%dpx", padY, padX);
    }

    public String toCssInsetMobile() {
        int safeExtent = Math.max(0, Math.min(60, extentPercent));
        int padY = (int) Math.round(12.0d + safeExtent * 1.0d);
        int padX = (int) Math.round(16.0d + safeExtent * 1.2d);
        return String.format(Locale.ROOT, "-%dpx -%dpx", padY, padX);
    }

    /**
     * Always square corners ({@code "0px"}) per owner visual contract (CLOSE08A).
     */
    public String toCssBorderRadius() {
        return "0px";
    }
}
