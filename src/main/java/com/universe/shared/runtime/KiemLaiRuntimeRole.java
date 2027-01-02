package com.universe.shared.runtime;

import java.util.Locale;

/**
 * Explicit runtime deployment role for KiemLai Universe processes (MS08-NEXT05-06 Stage C).
 */
public enum KiemLaiRuntimeRole {
    /**
     * Integrated developer/maintenance workstation mode running Web + optional local Worker
     * in a single JVM (preserved for .\start-web.ps1).
     */
    LOCAL_DEV_INTEGRATED,

    /**
     * Public & Admin Web server only: zero FFmpeg, zero Worker disk, zero packaging scheduler.
     * Public HLS playback remains fully available even when the dedicated Worker is offline.
     */
    WEB_ONLY,

    /**
     * Dedicated 24/7 Media Worker: background intake validation, resumable upload receiver
     * on loopback (behind Cloudflare Tunnel), FFmpeg packaging, R2 HLS upload, and durable heartbeat.
     * Flyway disabled; zero public Web/OAuth2/SMTP secrets required.
     */
    MEDIA_WORKER;

    public static KiemLaiRuntimeRole parseOrDefault(String raw) {
        if (raw == null || raw.isBlank()) {
            return LOCAL_DEV_INTEGRATED;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case "LOCAL_DEV_INTEGRATED", "INTEGRATED", "LOCAL" -> LOCAL_DEV_INTEGRATED;
            case "WEB_ONLY", "WEB" -> WEB_ONLY;
            case "MEDIA_WORKER", "WORKER" -> MEDIA_WORKER;
            default -> throw new IllegalArgumentException(
                    "Unsupported kiemlai.runtime.role '" + raw
                            + "'. Allowed values: LOCAL_DEV_INTEGRATED, WEB_ONLY, MEDIA_WORKER."
            );
        };
    }
}
