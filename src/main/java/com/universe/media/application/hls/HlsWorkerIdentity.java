package com.universe.media.application.hls;

import java.net.InetAddress;
import java.util.Locale;
import java.util.UUID;

/**
 * Generates and validates bounded, non-PII worker instance identities fitting the 100-character
 * {@code lease_owner} column while remaining unique across concurrent JVM runtimes (MS-08 HLS-2B3B2).
 */
public final class HlsWorkerIdentity {

    public static final int MAX_LENGTH = 100;
    private static final String DEFAULT_PREFIX = "hls-wrk";

    private HlsWorkerIdentity() {
    }

    public static String generateInstanceId() {
        String hostToken = resolveSanitizedHostToken();
        String uniqueSuffix = UUID.randomUUID().toString();
        String candidate = DEFAULT_PREFIX + "-" + hostToken + "-" + uniqueSuffix;
        return validate(candidate);
    }

    public static String validate(String workerId) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        String trimmed = workerId.trim();
        if (trimmed.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("workerId length must be <= " + MAX_LENGTH + ", got: " + trimmed.length());
        }
        return trimmed;
    }

    private static String resolveSanitizedHostToken() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host == null || host.isBlank()) {
                return "node";
            }
            String sanitized = host.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
            sanitized = sanitized.replaceAll("^-+|-+$", "");
            if (sanitized.isEmpty()) {
                return "node";
            }
            return sanitized.length() > 24 ? sanitized.substring(0, 24) : sanitized;
        } catch (Exception ignored) {
            return "node";
        }
    }
}
