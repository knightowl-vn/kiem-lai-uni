package com.universe.media.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, framework-free validated object inventory for an immutable HLS video rendition.
 *
 * <p>Guarantees that {@code objects_manifest_json}, {@code inventory_digest_sha256},
 * {@code object_count}, {@code total_size_bytes}, {@code init_segment_sha256}, and the
 * authoritative playlist SHA-256 hash are derived from and bound to the exact same
 * validated set of flat prefix-relative objects ({@code playlist.m3u8}, {@code init*.mp4},
 * {@code seg_*.m4s}).
 */
public final class HlsRenditionObjectInventory {

    private static final Pattern SAFE_INIT_NAME = Pattern.compile("^init[a-zA-Z0-9_-]*\\.mp4$");
    private static final Pattern SAFE_SEGMENT_NAME = Pattern.compile("^seg_[0-9]+\\.m4s$");
    private static final Pattern ENTRY_JSON_PATTERN = Pattern.compile(
            "\\{\\s*\"path\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"sizeBytes\"\\s*:\\s*([0-9]+)\\s*,\\s*\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"\\s*\\}"
    );

    public record Entry(
            String relativePath,
            long sizeBytes,
            ContentHash sha256
    ) {
        public Entry {
            if (relativePath == null || relativePath.isBlank()) {
                throw new IllegalArgumentException("Inventory relativePath cannot be null or blank.");
            }
            relativePath = relativePath.trim();
            if (!isSafeFlatRenditionFilename(relativePath)) {
                throw new IllegalArgumentException(
                        "Unsafe or non-canonical rendition inventory filename: '" + relativePath + "'."
                );
            }
            if (sizeBytes <= 0L) {
                throw new IllegalArgumentException("Inventory entry sizeBytes must be > 0 for '" + relativePath + "'.");
            }
            Objects.requireNonNull(sha256, "Inventory entry sha256 cannot be null.");
        }
    }

    private final List<Entry> sortedEntries;
    private final Map<String, Entry> byPath;
    private final long totalSizeBytes;
    private final ContentHash canonicalInventoryDigest;

    private HlsRenditionObjectInventory(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Rendition object inventory cannot be empty.");
        }
        List<Entry> sorted = entries.stream()
                .peek(e -> Objects.requireNonNull(e, "Inventory entry cannot be null."))
                .sorted(Comparator.comparing(Entry::relativePath))
                .toList();

        Map<String, Entry> map = new LinkedHashMap<>(sorted.size());
        long sum = 0L;
        int initCount = 0;
        int segmentCount = 0;
        for (Entry e : sorted) {
            if (map.put(e.relativePath(), e) != null) {
                throw new IllegalArgumentException("Duplicate object path in rendition inventory: " + e.relativePath());
            }
            sum = Math.addExact(sum, e.sizeBytes());
            if (SAFE_INIT_NAME.matcher(e.relativePath()).matches()) {
                initCount++;
            } else if (SAFE_SEGMENT_NAME.matcher(e.relativePath()).matches()) {
                segmentCount++;
            }
        }
        if (!map.containsKey("playlist.m3u8")) {
            throw new IllegalArgumentException("Rendition object inventory must contain 'playlist.m3u8'.");
        }
        if (initCount < 1) {
            throw new IllegalArgumentException("Rendition object inventory must contain at least one init*.mp4 segment.");
        }
        if (segmentCount < 1) {
            throw new IllegalArgumentException("Rendition object inventory must contain at least one seg_*.m4s media segment.");
        }
        this.sortedEntries = List.copyOf(sorted);
        this.byPath = Map.copyOf(map);
        this.totalSizeBytes = sum;
        this.canonicalInventoryDigest = computeCanonicalDigest(this.sortedEntries);
    }

    public static HlsRenditionObjectInventory of(List<Entry> entries) {
        return new HlsRenditionObjectInventory(entries);
    }

    /**
     * Strictly parses canonical inventory JSON produced by {@link #toCanonicalJson()}.
     * Rejects empty arrays, trailing garbage, unknown keys, duplicate paths, unsafe paths, and invalid hashes.
     */
    public static HlsRenditionObjectInventory parseStrict(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Rendition objectsManifestJson cannot be null or blank.");
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            throw new IllegalArgumentException("Rendition objectsManifestJson must be a JSON array.");
        }
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) {
            throw new IllegalArgumentException("Rendition objectsManifestJson cannot be an empty array.");
        }

        List<Entry> parsed = new ArrayList<>();
        Matcher matcher = ENTRY_JSON_PATTERN.matcher(inner);
        int cursor = 0;
        while (cursor < inner.length()) {
            while (cursor < inner.length() && Character.isWhitespace(inner.charAt(cursor))) {
                cursor++;
            }
            if (!parsed.isEmpty()) {
                if (cursor >= inner.length() || inner.charAt(cursor) != ',') {
                    throw new IllegalArgumentException("Malformed rendition objectsManifestJson near index " + cursor);
                }
                cursor++;
                while (cursor < inner.length() && Character.isWhitespace(inner.charAt(cursor))) {
                    cursor++;
                }
            }
            if (!matcher.find(cursor) || matcher.start() != cursor) {
                throw new IllegalArgumentException("Malformed or unsupported entry in rendition objectsManifestJson near index " + cursor);
            }
            String path = matcher.group(1);
            long sizeBytes;
            try {
                sizeBytes = Long.parseLong(matcher.group(2));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Invalid sizeBytes in rendition objectsManifestJson.", ex);
            }
            ContentHash sha256 = ContentHash.of(matcher.group(3));
            parsed.add(new Entry(path, sizeBytes, sha256));
            cursor = matcher.end();
            while (cursor < inner.length() && Character.isWhitespace(inner.charAt(cursor))) {
                cursor++;
            }
        }
        return new HlsRenditionObjectInventory(parsed);
    }

    public String toCanonicalJson() {
        StringBuilder sb = new StringBuilder(sortedEntries.size() * 110 + 2);
        sb.append('[');
        for (int i = 0; i < sortedEntries.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Entry e = sortedEntries.get(i);
            sb.append("{\"path\":\"").append(e.relativePath())
                    .append("\",\"sizeBytes\":").append(e.sizeBytes())
                    .append(",\"sha256\":\"").append(e.sha256().value()).append("\"}");
        }
        sb.append(']');
        return sb.toString();
    }

    public List<Entry> entries() {
        return sortedEntries;
    }

    public int objectCount() {
        return sortedEntries.size();
    }

    public long totalSizeBytes() {
        return totalSizeBytes;
    }

    public ContentHash playlistSha256() {
        return byPath.get("playlist.m3u8").sha256();
    }

    public Optional<ContentHash> sha256ForRelativePath(String relativePath) {
        Entry e = byPath.get(relativePath);
        return e != null ? Optional.of(e.sha256()) : Optional.empty();
    }

    public ContentHash canonicalInventoryDigest() {
        return canonicalInventoryDigest;
    }

    public static boolean isSafeFlatRenditionFilename(String filename) {
        if (filename == null || filename.isEmpty()
                || filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            return false;
        }
        return "playlist.m3u8".equals(filename)
                || SAFE_INIT_NAME.matcher(filename).matches()
                || SAFE_SEGMENT_NAME.matcher(filename).matches();
    }

    private static ContentHash computeCanonicalDigest(List<Entry> sorted) {
        StringBuilder canonical = new StringBuilder(sorted.size() * 96);
        for (Entry e : sorted) {
            canonical.append(e.relativePath())
                    .append('|')
                    .append(e.sizeBytes())
                    .append('|')
                    .append(e.sha256().value())
                    .append('\n');
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return ContentHash.of(hex.toString());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable.", ex);
        }
    }
}
