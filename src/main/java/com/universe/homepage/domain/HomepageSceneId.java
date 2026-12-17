package com.universe.homepage.domain;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Validated stable scene identity supporting both the 6 mandatory core scenes
 * ({@link HomepageSceneKey}) and administrator-created custom scenes
 * ({@code CUSTOM_<8-32 uppercase alphanumeric>}) — Shared Contract v1.3.
 *
 * <p>Custom scene keys are opaque stable tokens never derived from user-entered titles,
 * preventing unsafe DOM IDs and surviving renames, reordering, and revision restoration.
 */
public final class HomepageSceneId {

    public static final String CUSTOM_KEY_PREFIX = "CUSTOM_";
    public static final String CUSTOM_DOM_ID_PREFIX = "sceneCustom_";
    public static final Pattern CUSTOM_KEY_PATTERN = Pattern.compile("^CUSTOM_[A-Z0-9]{8,32}$");
    public static final Pattern CUSTOM_DOM_ID_PATTERN = Pattern.compile("^sceneCustom_[A-Z0-9]{8,32}$");

    private HomepageSceneId() {
    }

    public static boolean isCoreKey(String raw) {
        return HomepageSceneKey.fromKeyOrDomId(raw).isPresent();
    }

    public static boolean isCustomKey(String raw) {
        return raw != null && CUSTOM_KEY_PATTERN.matcher(raw.trim()).matches();
    }

    public static boolean isValidKeyOrDomId(String raw) {
        return normalizeKey(raw).isPresent();
    }

    /**
     * Normalizes either a canonical key ({@code HERO}, {@code CUSTOM_A1B2C3D4E5F6}) or its
     * canonical DOM ID ({@code sceneHero}, {@code sceneCustom_A1B2C3D4E5F6}) into the canonical key.
     */
    public static Optional<String> normalizeKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        Optional<HomepageSceneKey> core = HomepageSceneKey.fromKeyOrDomId(trimmed);
        if (core.isPresent()) {
            return Optional.of(core.get().name());
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (CUSTOM_KEY_PATTERN.matcher(upper).matches()) {
            return Optional.of(upper);
        }
        if (trimmed.startsWith(CUSTOM_DOM_ID_PREFIX)) {
            String suffix = trimmed.substring(CUSTOM_DOM_ID_PREFIX.length()).toUpperCase(Locale.ROOT);
            String candidate = CUSTOM_KEY_PREFIX + suffix;
            if (CUSTOM_KEY_PATTERN.matcher(candidate).matches()) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public static String requireValidKey(String raw) {
        return normalizeKey(raw)
                .orElseThrow(() -> new IllegalArgumentException("Mã phân cảnh không hợp lệ: " + raw));
    }

    public static Optional<HomepageSceneKey> toCoreKey(String key) {
        return HomepageSceneKey.fromKeyOrDomId(key);
    }

    public static String toDomId(String canonicalKey) {
        String normalized = requireValidKey(canonicalKey);
        Optional<HomepageSceneKey> core = HomepageSceneKey.fromKeyOrDomId(normalized);
        if (core.isPresent()) {
            return core.get().domId();
        }
        return CUSTOM_DOM_ID_PREFIX + normalized.substring(CUSTOM_KEY_PREFIX.length());
    }

    public static String generateCustomKey() {
        String hex = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT).substring(0, 12);
        return CUSTOM_KEY_PREFIX + hex;
    }
}
