package com.universe.media.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, framework-free durable incremental rendition publication intent persisted on a
 * {@link MediaVideoPackagingJob} so retries, restarts, and activation fencing never
 * reinterpret an incremental addition request as a replacement or full rebuild.
 */
public record HlsIncrementalJobIntent(
        List<String> requestedAdditionTiers,
        List<String> targetRenditionTiers,
        Map<String, UUID> expectedReusableRenditionIds,
        List<String> missingEncodeTiers,
        String reservationToken
) {
    public static final int MAX_JSON_LENGTH = 2000;
    private static final List<String> CANONICAL_TIER_ORDER = List.of("2160p", "1080p", "720p");

    private static final Pattern STRING_ARRAY_FIELD = Pattern.compile(
            "\"([a-zA-Z0-9_]+)\"\\s*:\\s*\\[([^\\]]*)\\]"
    );
    private static final Pattern STRING_TOKEN = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern REUSE_MAP_FIELD = Pattern.compile(
            "\"reusableRenditions\"\\s*:\\s*\\{([^}]*)\\}"
    );
    private static final Pattern REUSE_ENTRY = Pattern.compile(
            "\"([^\"]+)\"\\s*:\\s*\"([0-9a-fA-F-]{36})\""
    );
    private static final Pattern RESERVATION_TOKEN_FIELD = Pattern.compile(
            "\"reservationToken\"\\s*:\\s*\"([^\"]+)\""
    );

    public HlsIncrementalJobIntent {
        requestedAdditionTiers = normalizeCanonicalTierList(requestedAdditionTiers, "requestedAdditionTiers", false);
        targetRenditionTiers = normalizeCanonicalTierList(targetRenditionTiers, "targetRenditionTiers", false);
        missingEncodeTiers = normalizeCanonicalTierList(missingEncodeTiers, "missingEncodeTiers", false);

        Objects.requireNonNull(expectedReusableRenditionIds, "expectedReusableRenditionIds cannot be null.");
        if (expectedReusableRenditionIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Incremental addition intent requires at least one reusable rendition identity."
            );
        }
        Map<String, UUID> orderedReuse = new LinkedHashMap<>();
        List<String> sortedKeys = new ArrayList<>(expectedReusableRenditionIds.keySet());
        sortedKeys.sort(Comparator.comparingInt(HlsIncrementalJobIntent::tierRank));
        for (String tier : sortedKeys) {
            validateStandardTier(tier, "expectedReusableRenditionIds");
            UUID id = Objects.requireNonNull(
                    expectedReusableRenditionIds.get(tier),
                    "Reusable rendition UUID cannot be null for tier " + tier
            );
            orderedReuse.put(tier, id);
        }
        expectedReusableRenditionIds = java.util.Collections.unmodifiableMap(orderedReuse);

        if (reservationToken == null || reservationToken.isBlank() || reservationToken.trim().length() > 64) {
            throw new IllegalArgumentException("reservationToken must be 1..64 non-blank characters.");
        }
        reservationToken = reservationToken.trim();
        if (reservationToken.contains("\"") || reservationToken.contains("\\")
                || reservationToken.contains("\n") || reservationToken.contains("\r")) {
            throw new IllegalArgumentException("Unsafe characters in reservationToken.");
        }

        // Set invariants: reuse ∩ missing = ∅, reuse ∪ missing = target, requestedAdditions == missing
        Set<String> reuseSet = expectedReusableRenditionIds.keySet();
        Set<String> missingSet = new LinkedHashSet<>(missingEncodeTiers);
        Set<String> targetSet = new LinkedHashSet<>(targetRenditionTiers);
        Set<String> addSet = new LinkedHashSet<>(requestedAdditionTiers);

        for (String m : missingSet) {
            if (reuseSet.contains(m)) {
                throw new IllegalArgumentException("Tier '" + m + "' cannot be both reusable and missing.");
            }
        }
        Set<String> union = new LinkedHashSet<>(reuseSet);
        union.addAll(missingSet);
        if (!union.equals(targetSet)) {
            throw new IllegalArgumentException(
                    "targetRenditionTiers " + targetSet + " must equal reuse " + reuseSet + " U missing " + missingSet
            );
        }
        if (!addSet.equals(missingSet)) {
            throw new IllegalArgumentException(
                    "requestedAdditionTiers " + addSet + " must match missingEncodeTiers " + missingSet
            );
        }
    }

    public HlsRequestedRenditions targetRequestedRenditions() {
        return Objects.requireNonNull(HlsRequestedRenditions.fromRequestOrNull(targetRenditionTiers));
    }

    public HlsRequestedRenditions missingRequestedRenditions() {
        return Objects.requireNonNull(HlsRequestedRenditions.fromRequestOrNull(missingEncodeTiers));
    }

    public String toCanonicalJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"add\":");
        appendStringArray(sb, requestedAdditionTiers);
        sb.append(",\"target\":");
        appendStringArray(sb, targetRenditionTiers);
        sb.append(",\"missing\":");
        appendStringArray(sb, missingEncodeTiers);
        sb.append(",\"reusableRenditions\":{");
        int i = 0;
        for (Map.Entry<String, UUID> entry : expectedReusableRenditionIds.entrySet()) {
            if (i++ > 0) {
                sb.append(',');
            }
            sb.append('"').append(entry.getKey()).append("\":\"").append(entry.getValue()).append('"');
        }
        sb.append("},\"reservationToken\":\"").append(reservationToken).append("\"}");
        String result = sb.toString();
        if (result.length() > MAX_JSON_LENGTH) {
            throw new IllegalArgumentException("Serialized HlsIncrementalJobIntent exceeds max length " + MAX_JSON_LENGTH);
        }
        return result;
    }

    public static HlsIncrementalJobIntent parseStrict(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("incrementalIntentJson cannot be null or blank.");
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}") || trimmed.length() > MAX_JSON_LENGTH) {
            throw new IllegalArgumentException("Malformed incrementalIntentJson envelope.");
        }

        List<String> add = null;
        List<String> target = null;
        List<String> missing = null;
        Matcher arrMatcher = STRING_ARRAY_FIELD.matcher(trimmed);
        while (arrMatcher.find()) {
            String key = arrMatcher.group(1);
            List<String> values = parseStringArray(arrMatcher.group(2));
            switch (key) {
                case "add" -> add = values;
                case "target" -> target = values;
                case "missing" -> missing = values;
                default -> {
                }
            }
        }

        Matcher mapMatcher = REUSE_MAP_FIELD.matcher(trimmed);
        if (!mapMatcher.find()) {
            throw new IllegalArgumentException("incrementalIntentJson missing reusableRenditions map.");
        }
        Map<String, UUID> reusable = new LinkedHashMap<>();
        Matcher entryMatcher = REUSE_ENTRY.matcher(mapMatcher.group(1));
        while (entryMatcher.find()) {
            String tier = entryMatcher.group(1);
            UUID id = UUID.fromString(entryMatcher.group(2));
            if (reusable.put(tier, id) != null) {
                throw new IllegalArgumentException("Duplicate tier '" + tier + "' in reusableRenditions.");
            }
        }

        Matcher tokenMatcher = RESERVATION_TOKEN_FIELD.matcher(trimmed);
        if (!tokenMatcher.find()) {
            throw new IllegalArgumentException("incrementalIntentJson missing reservationToken.");
        }
        String token = tokenMatcher.group(1);

        return new HlsIncrementalJobIntent(add, target, reusable, missing, token);
    }

    private static List<String> parseStringArray(String body) {
        List<String> items = new ArrayList<>();
        Matcher m = STRING_TOKEN.matcher(body);
        while (m.find()) {
            items.add(m.group(1));
        }
        return items;
    }

    private static void appendStringArray(StringBuilder sb, List<String> values) {
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(values.get(i)).append('"');
        }
        sb.append(']');
    }

    private static List<String> normalizeCanonicalTierList(List<String> raw, String field, boolean allowEmpty) {
        if (raw == null || (!allowEmpty && raw.isEmpty())) {
            throw new IllegalArgumentException(field + " cannot be null or empty.");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String t : raw) {
            validateStandardTier(t, field);
            if (!unique.add(t)) {
                throw new IllegalArgumentException("Duplicate tier '" + t + "' in " + field + ".");
            }
        }
        List<String> sorted = new ArrayList<>(unique);
        sorted.sort(Comparator.comparingInt(HlsIncrementalJobIntent::tierRank));
        return List.copyOf(sorted);
    }

    private static void validateStandardTier(String tier, String field) {
        if (tier == null || !CANONICAL_TIER_ORDER.contains(tier)) {
            throw new IllegalArgumentException("Unsupported tier '" + tier + "' in " + field + ". Allowed: " + CANONICAL_TIER_ORDER);
        }
    }

    private static int tierRank(String tier) {
        int idx = CANONICAL_TIER_ORDER.indexOf(tier);
        return idx >= 0 ? idx : Integer.MAX_VALUE;
    }
}
