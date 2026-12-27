package com.universe.media.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure domain immutable value object representing durable, versioned, bounded HLS packaging
 * progress telemetry persisted alongside fenced lease heartbeats (V107).
 *
 * <p>Design invariants:
 * <ul>
 *   <li>{@code overallPercent} is nullable {@code 0..100}; {@code null} means unavailable/unmeasurable
 *       (never fabricated as {@code 0} before real measurement).</li>
 *   <li>{@code etaSeconds} is nullable {@code >= 0}; {@code null} during warmup or when speed is unmeasurable.</li>
 *   <li>Serialized compact JSON is strictly bounded to {@link #MAX_JSON_LENGTH} (1500 chars) with
 *       zero silent truncation and zero framework imports.</li>
 * </ul>
 */
public record HlsPackagingProgressSnapshot(
        int schemaVersion,
        HlsPackagingProgressPhase phase,
        Integer overallPercent,
        Integer encodePercent,
        Double encodedSeconds,
        Double totalDurationSeconds,
        Double encodeSpeed,
        Double encodeFps,
        Long etaSeconds,
        List<String> requestedRenditions,
        List<TierProgress> tiers,
        int uploadedFiles,
        long uploadedBytes,
        int spoolPendingFiles,
        long spoolPendingBytes,
        int inFlightUploads,
        boolean sourceFenced,
        Long updatedAtEpochMs,
        Long encodeProgressUpdatedAtEpochMs,
        String detailStage,
        boolean checkpointRetained,
        String failedPhase
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int MAX_JSON_LENGTH = 1500;
    public static final int MAX_TIERS = 3;

    public HlsPackagingProgressSnapshot(
            int schemaVersion,
            HlsPackagingProgressPhase phase,
            Integer overallPercent,
            Integer encodePercent,
            Double encodedSeconds,
            Double totalDurationSeconds,
            Double encodeSpeed,
            Double encodeFps,
            Long etaSeconds,
            List<String> requestedRenditions,
            List<TierProgress> tiers,
            int uploadedFiles,
            long uploadedBytes,
            int spoolPendingFiles,
            long spoolPendingBytes,
            int inFlightUploads,
            boolean sourceFenced,
            Long updatedAtEpochMs
    ) {
        this(
                schemaVersion,
                phase,
                overallPercent,
                encodePercent,
                encodedSeconds,
                totalDurationSeconds,
                encodeSpeed,
                encodeFps,
                etaSeconds,
                requestedRenditions,
                tiers,
                uploadedFiles,
                uploadedBytes,
                spoolPendingFiles,
                spoolPendingBytes,
                inFlightUploads,
                sourceFenced,
                updatedAtEpochMs,
                null,
                null,
                false,
                null
        );
    }

    public HlsPackagingProgressSnapshot(
            int schemaVersion,
            HlsPackagingProgressPhase phase,
            Integer overallPercent,
            Integer encodePercent,
            Double encodedSeconds,
            Double totalDurationSeconds,
            Double encodeSpeed,
            Double encodeFps,
            Long etaSeconds,
            List<String> requestedRenditions,
            List<TierProgress> tiers,
            int uploadedFiles,
            long uploadedBytes,
            int spoolPendingFiles,
            long spoolPendingBytes,
            int inFlightUploads,
            boolean sourceFenced,
            Long updatedAtEpochMs,
            Long encodeProgressUpdatedAtEpochMs
    ) {
        this(
                schemaVersion,
                phase,
                overallPercent,
                encodePercent,
                encodedSeconds,
                totalDurationSeconds,
                encodeSpeed,
                encodeFps,
                etaSeconds,
                requestedRenditions,
                tiers,
                uploadedFiles,
                uploadedBytes,
                spoolPendingFiles,
                spoolPendingBytes,
                inFlightUploads,
                sourceFenced,
                updatedAtEpochMs,
                encodeProgressUpdatedAtEpochMs,
                null,
                false,
                null
        );
    }

    public HlsPackagingProgressSnapshot {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1: " + schemaVersion);
        }
        Objects.requireNonNull(phase, "phase cannot be null.");
        if (overallPercent != null && (overallPercent < 0 || overallPercent > 100)) {
            throw new IllegalArgumentException("overallPercent must be in [0, 100]: " + overallPercent);
        }
        if (encodePercent != null && (encodePercent < 0 || encodePercent > 100)) {
            throw new IllegalArgumentException("encodePercent must be in [0, 100]: " + encodePercent);
        }
        if (encodedSeconds != null && (!Double.isFinite(encodedSeconds) || encodedSeconds < 0.0)) {
            throw new IllegalArgumentException("encodedSeconds must be finite >= 0: " + encodedSeconds);
        }
        if (totalDurationSeconds != null && (!Double.isFinite(totalDurationSeconds) || totalDurationSeconds <= 0.0)) {
            throw new IllegalArgumentException("totalDurationSeconds must be finite > 0: " + totalDurationSeconds);
        }
        if (encodeSpeed != null && (!Double.isFinite(encodeSpeed) || encodeSpeed < 0.0)) {
            throw new IllegalArgumentException("encodeSpeed must be finite >= 0: " + encodeSpeed);
        }
        if (encodeFps != null && (!Double.isFinite(encodeFps) || encodeFps < 0.0)) {
            throw new IllegalArgumentException("encodeFps must be finite >= 0: " + encodeFps);
        }
        if (etaSeconds != null && etaSeconds < 0L) {
            throw new IllegalArgumentException("etaSeconds must be >= 0: " + etaSeconds);
        }
        requestedRenditions = requestedRenditions != null ? List.copyOf(requestedRenditions) : List.of();
        if (requestedRenditions.size() > MAX_TIERS) {
            throw new IllegalArgumentException("requestedRenditions exceeds max tiers: " + requestedRenditions.size());
        }
        tiers = tiers != null ? List.copyOf(tiers) : List.of();
        if (tiers.size() > MAX_TIERS) {
            throw new IllegalArgumentException("tiers exceeds max tiers: " + tiers.size());
        }
        if (uploadedFiles < 0 || uploadedBytes < 0L || spoolPendingFiles < 0 || spoolPendingBytes < 0L || inFlightUploads < 0) {
            throw new IllegalArgumentException("Upload and spool counters must be >= 0.");
        }
        detailStage = normalizeOptionalField(detailStage, 48);
        failedPhase = normalizeOptionalField(failedPhase, 32);
    }

    private static String normalizeOptionalField(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    public record TierProgress(
            String id,
            Integer completedSegments,
            int uploadedSegments,
            String state
    ) {
        public TierProgress {
            if (id == null || id.isBlank() || id.length() > 16) {
                throw new IllegalArgumentException("Invalid tier id: " + id);
            }
            if ((completedSegments != null && completedSegments < 0) || uploadedSegments < 0) {
                throw new IllegalArgumentException("Segment counts must be >= 0.");
            }
            if (state == null || state.isBlank() || state.length() > 24) {
                throw new IllegalArgumentException("Invalid tier state: " + state);
            }
        }
    }

    public static HlsPackagingProgressSnapshot phaseOnly(
            HlsPackagingProgressPhase phase,
            Integer overallPercent,
            List<String> requestedRenditions,
            Long updatedAtEpochMs
    ) {
        return new HlsPackagingProgressSnapshot(
                CURRENT_SCHEMA_VERSION,
                phase,
                overallPercent,
                null,
                null,
                null,
                null,
                null,
                null,
                requestedRenditions != null ? requestedRenditions : List.of(),
                List.of(),
                0,
                0L,
                0,
                0L,
                0,
                false,
                updatedAtEpochMs
        );
    }

    /**
     * Serializes this snapshot to compact versioned JSON strictly bounded to {@link #MAX_JSON_LENGTH}.
     */
    public String toBoundedJson() {
        StringBuilder sb = new StringBuilder(384);
        sb.append('{');
        sb.append("\"v\":").append(schemaVersion);
        sb.append(",\"phase\":\"").append(phase.name()).append('"');
        if (overallPercent != null) {
            sb.append(",\"pct\":").append(overallPercent);
        }
        if (encodePercent != null) {
            sb.append(",\"encPct\":").append(encodePercent);
        }
        if (encodedSeconds != null) {
            sb.append(",\"encSec\":").append(formatDecimal(encodedSeconds));
        }
        if (totalDurationSeconds != null) {
            sb.append(",\"durSec\":").append(formatDecimal(totalDurationSeconds));
        }
        if (encodeSpeed != null) {
            sb.append(",\"spd\":").append(formatDecimal(encodeSpeed));
        }
        if (encodeFps != null) {
            sb.append(",\"fps\":").append(formatDecimal(encodeFps));
        }
        if (etaSeconds != null) {
            sb.append(",\"etaSec\":").append(etaSeconds);
        }
        if (!requestedRenditions.isEmpty()) {
            sb.append(",\"req\":[");
            for (int i = 0; i < requestedRenditions.size(); i++) {
                if (i > 0) sb.append(',');
                appendJsonString(sb, requestedRenditions.get(i));
            }
            sb.append(']');
        }
        if (!tiers.isEmpty()) {
            sb.append(",\"tiers\":[");
            for (int i = 0; i < tiers.size(); i++) {
                if (i > 0) sb.append(',');
                TierProgress t = tiers.get(i);
                sb.append("{\"id\":");
                appendJsonString(sb, t.id());
                if (t.completedSegments() != null) {
                    sb.append(",\"seg\":").append(t.completedSegments());
                }
                sb.append(",\"up\":").append(t.uploadedSegments());
                sb.append(",\"st\":");
                appendJsonString(sb, t.state());
                sb.append('}');
            }
            sb.append(']');
        }
        sb.append(",\"upFiles\":").append(uploadedFiles);
        sb.append(",\"upBytes\":").append(uploadedBytes);
        sb.append(",\"spFiles\":").append(spoolPendingFiles);
        sb.append(",\"spBytes\":").append(spoolPendingBytes);
        sb.append(",\"inFlight\":").append(inFlightUploads);
        if (sourceFenced) {
            sb.append(",\"srcFenced\":true");
        }
        if (updatedAtEpochMs != null) {
            sb.append(",\"ts\":").append(updatedAtEpochMs);
        }
        if (encodeProgressUpdatedAtEpochMs != null) {
            sb.append(",\"encTs\":").append(encodeProgressUpdatedAtEpochMs);
        }
        if (detailStage != null) {
            sb.append(",\"stage\":");
            appendJsonString(sb, detailStage);
        }
        if (checkpointRetained) {
            sb.append(",\"chkRet\":true");
        }
        if (failedPhase != null) {
            sb.append(",\"failPhase\":");
            appendJsonString(sb, failedPhase);
        }
        sb.append('}');

        String json = sb.toString();
        if (json.length() > MAX_JSON_LENGTH) {
            throw new IllegalStateException(
                    "Serialized HlsPackagingProgressSnapshot exceeds max length " + MAX_JSON_LENGTH + ": " + json.length()
            );
        }
        return json;
    }

    /**
     * Parses a previously serialized bounded progress JSON string back into a snapshot.
     * Returns {@code null} if {@code rawJson} is null or blank.
     */
    public static HlsPackagingProgressSnapshot fromJsonOrNull(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        String trimmed = rawJson.trim();
        if (trimmed.length() > MAX_JSON_LENGTH || !trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new IllegalArgumentException("Invalid progress_json envelope.");
        }
        JsonCursor cursor = new JsonCursor(trimmed);
        return cursor.parseSnapshot();
    }

    private static String formatDecimal(double value) {
        double rounded = Math.round(value * 100.0) / 100.0;
        if (rounded == Math.rint(rounded) && rounded <= Long.MAX_VALUE) {
            return Long.toString((long) rounded);
        }
        return String.format(Locale.ROOT, "%.2f", rounded);
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class JsonCursor {
        private final String s;
        private int pos;

        private JsonCursor(String s) {
            this.s = s;
            this.pos = 0;
        }

        private HlsPackagingProgressSnapshot parseSnapshot() {
            expect('{');
            int schemaVersion = CURRENT_SCHEMA_VERSION;
            HlsPackagingProgressPhase phase = null;
            Integer overallPercent = null;
            Integer encodePercent = null;
            Double encodedSeconds = null;
            Double totalDurationSeconds = null;
            Double encodeSpeed = null;
            Double encodeFps = null;
            Long etaSeconds = null;
            List<String> requestedRenditions = List.of();
            List<TierProgress> tiers = List.of();
            int uploadedFiles = 0;
            long uploadedBytes = 0L;
            int spoolPendingFiles = 0;
            long spoolPendingBytes = 0L;
            int inFlightUploads = 0;
            boolean sourceFenced = false;
            Long updatedAtEpochMs = null;
            Long encodeProgressUpdatedAtEpochMs = null;
            String detailStage = null;
            boolean checkpointRetained = false;
            String failedPhase = null;

            skipWs();
            while (peek() != '}') {
                String key = readString();
                skipWs();
                expect(':');
                skipWs();
                switch (key) {
                    case "v" -> schemaVersion = (int) readLong();
                    case "phase" -> phase = HlsPackagingProgressPhase.valueOf(readString());
                    case "pct" -> overallPercent = (int) readLong();
                    case "encPct" -> encodePercent = (int) readLong();
                    case "encSec" -> encodedSeconds = readDouble();
                    case "durSec" -> totalDurationSeconds = readDouble();
                    case "spd" -> encodeSpeed = readDouble();
                    case "fps" -> encodeFps = readDouble();
                    case "etaSec" -> etaSeconds = readLong();
                    case "req" -> requestedRenditions = readStringArray();
                    case "tiers" -> tiers = readTierArray();
                    case "upFiles" -> uploadedFiles = (int) readLong();
                    case "upBytes" -> uploadedBytes = readLong();
                    case "spFiles" -> spoolPendingFiles = (int) readLong();
                    case "spBytes" -> spoolPendingBytes = readLong();
                    case "inFlight" -> inFlightUploads = (int) readLong();
                    case "srcFenced" -> sourceFenced = readBoolean();
                    case "ts" -> updatedAtEpochMs = readLong();
                    case "encTs" -> encodeProgressUpdatedAtEpochMs = readLong();
                    case "stage" -> detailStage = readString();
                    case "chkRet" -> checkpointRetained = readBoolean();
                    case "failPhase" -> failedPhase = readString();
                    default -> skipValue();
                }
                skipWs();
                if (peek() == ',') {
                    pos++;
                    skipWs();
                } else if (peek() != '}') {
                    throw new IllegalArgumentException("Expected ',' or '}' at position " + pos);
                }
            }
            expect('}');
            skipWs();
            if (pos != s.length()) {
                throw new IllegalArgumentException("Trailing characters after progress JSON at position " + pos);
            }
            if (phase == null) {
                throw new IllegalArgumentException("Missing required 'phase' in progress JSON.");
            }
            return new HlsPackagingProgressSnapshot(
                    schemaVersion,
                    phase,
                    overallPercent,
                    encodePercent,
                    encodedSeconds,
                    totalDurationSeconds,
                    encodeSpeed,
                    encodeFps,
                    etaSeconds,
                    requestedRenditions,
                    tiers,
                    uploadedFiles,
                    uploadedBytes,
                    spoolPendingFiles,
                    spoolPendingBytes,
                    inFlightUploads,
                    sourceFenced,
                    updatedAtEpochMs,
                    encodeProgressUpdatedAtEpochMs,
                    detailStage,
                    checkpointRetained,
                    failedPhase
            );
        }

        private List<String> readStringArray() {
            expect('[');
            List<String> out = new ArrayList<>();
            skipWs();
            while (peek() != ']') {
                out.add(readString());
                skipWs();
                if (peek() == ',') {
                    pos++;
                    skipWs();
                } else if (peek() != ']') {
                    throw new IllegalArgumentException("Expected ',' or ']' at position " + pos);
                }
            }
            expect(']');
            return List.copyOf(out);
        }

        private List<TierProgress> readTierArray() {
            expect('[');
            List<TierProgress> out = new ArrayList<>();
            skipWs();
            while (peek() != ']') {
                expect('{');
                String id = null;
                Integer seg = null;
                int up = 0;
                String st = null;
                skipWs();
                while (peek() != '}') {
                    String k = readString();
                    skipWs();
                    expect(':');
                    skipWs();
                    switch (k) {
                        case "id" -> id = readString();
                        case "seg" -> seg = (int) readLong();
                        case "up" -> up = (int) readLong();
                        case "st" -> st = readString();
                        default -> skipValue();
                    }
                    skipWs();
                    if (peek() == ',') {
                        pos++;
                        skipWs();
                    } else if (peek() != '}') {
                        throw new IllegalArgumentException("Expected ',' or '}' in tier object at " + pos);
                    }
                }
                expect('}');
                out.add(new TierProgress(id, seg, up, st));
                skipWs();
                if (peek() == ',') {
                    pos++;
                    skipWs();
                } else if (peek() != ']') {
                    throw new IllegalArgumentException("Expected ',' or ']' in tiers array at " + pos);
                }
            }
            expect(']');
            return List.copyOf(out);
        }

        private void skipValue() {
            skipWs();
            char c = peek();
            if (c == '"') {
                readString();
            } else if (c == '{') {
                pos++;
                skipWs();
                while (peek() != '}') {
                    readString();
                    skipWs();
                    expect(':');
                    skipValue();
                    skipWs();
                    if (peek() == ',') {
                        pos++;
                        skipWs();
                    }
                }
                expect('}');
            } else if (c == '[') {
                pos++;
                skipWs();
                while (peek() != ']') {
                    skipValue();
                    skipWs();
                    if (peek() == ',') {
                        pos++;
                        skipWs();
                    }
                }
                expect(']');
            } else if (c == 't' || c == 'f') {
                readBoolean();
            } else if (c == 'n') {
                expectLiteral("null");
            } else {
                readNumberToken();
            }
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated escape in JSON string.");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape.");
                            }
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid JSON escape: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string.");
        }

        private long readLong() {
            return Long.parseLong(readNumberToken());
        }

        private double readDouble() {
            return Double.parseDouble(readNumberToken());
        }

        private String readNumberToken() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++;
                } else {
                    break;
                }
            }
            if (pos == start) {
                throw new IllegalArgumentException("Expected number at position " + pos);
            }
            return s.substring(start, pos);
        }

        private boolean readBoolean() {
            if (s.startsWith("true", pos)) {
                pos += 4;
                return true;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return false;
            }
            throw new IllegalArgumentException("Expected boolean at position " + pos);
        }

        private void expectLiteral(String lit) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected '" + lit + "' at position " + pos);
            }
            pos += lit.length();
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private char peek() {
            if (pos >= s.length()) {
                throw new IllegalArgumentException("Unexpected end of progress JSON.");
            }
            return s.charAt(pos);
        }

        private void expect(char expected) {
            char actual = peek();
            if (actual != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at position " + pos + ", found '" + actual + "'");
            }
            pos++;
        }
    }
}
