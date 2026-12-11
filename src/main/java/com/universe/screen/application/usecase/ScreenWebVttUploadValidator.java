package com.universe.screen.application.usecase;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Strict WebVTT subtitle validator for Screen subtitle uploads and replacements.
 * Enforces UTF-8 integrity, bounded payload size (<= 2 MiB), authentic {@code WEBVTT} header,
 * and rejects SRT files or SRT comma-decimal cue timings.
 */
public final class ScreenWebVttUploadValidator {

    public static final int MAX_WEBVTT_SIZE_BYTES = 2 * 1024 * 1024; // 2 MiB
    public static final String CANONICAL_WEBVTT_MIME = "text/vtt";

    private static final Pattern SRT_TIMESTAMP_LINE = Pattern.compile(
            "^\\d{1,2}:\\d{2}:\\d{2},\\d{3}\\s+-->\\s+\\d{1,2}:\\d{2}:\\d{2},\\d{3}.*$"
    );
    private static final Pattern WEBVTT_TIMING_LINE = Pattern.compile(
            "^((?:\\d{2,}:)?\\d{2}:\\d{2}\\.\\d{3})[ \\t]+-->[ \\t]+((?:\\d{2,}:)?\\d{2}:\\d{2}\\.\\d{3})(?:[ \\t]+(.*))?$"
    );
    private static final Pattern CUE_SETTING_VERTICAL = Pattern.compile("^vertical:(rl|lr)$");
    private static final Pattern CUE_SETTING_LINE = Pattern.compile(
            "^line:(?:auto|-?\\d+|\\d+(?:\\.\\d+)?%)(?:,(?:start|center|end))?$"
    );
    private static final Pattern CUE_SETTING_POSITION = Pattern.compile(
            "^position:\\d+(?:\\.\\d+)?%(?:,(?:line-left|center|line-right|auto))?$"
    );
    private static final Pattern CUE_SETTING_SIZE = Pattern.compile("^size:\\d+(?:\\.\\d+)?%$");
    private static final Pattern CUE_SETTING_ALIGN = Pattern.compile("^align:(start|center|end|left|right)$");
    private static final Pattern CUE_SETTING_REGION = Pattern.compile("^region:[^\\s]+$");
    private static final Pattern UNSAFE_STYLE_PATTERN = Pattern.compile(
            "(?i)(?:javascript\\s*:|vbscript\\s*:|expression\\s*\\(|@import\\b|url\\s*\\(|-moz-binding|behavior\\s*:|<\\s*/?\\s*(?:script|style)\\b)"
    );
    private static final Pattern UNSAFE_CUE_PAYLOAD_PATTERN = Pattern.compile(
            "(?i)(?:<\\s*/?\\s*(?:script|iframe|object|embed|style)\\b|javascript\\s*:|<[^>]*\\bon[a-z]+\\s*=)"
    );

    private ScreenWebVttUploadValidator() {
    }

    public static ValidatedWebVttUpload validateAndPrepare(
            InputStream content,
            long declaredSizeBytes,
            String declaredMimeType,
            String originalFilename
    ) {
        Objects.requireNonNull(content, "Subtitle content stream cannot be null.");
        if (declaredSizeBytes <= 0) {
            throw new IllegalArgumentException("WebVTT subtitle file cannot be empty.");
        }
        if (declaredSizeBytes > MAX_WEBVTT_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "WebVTT subtitle file exceeds the maximum allowed limit of 2 MiB."
            );
        }

        String sanitizedFilename = sanitizeFilename(originalFilename);
        validateMimeAndExtension(declaredMimeType, sanitizedFilename);

        byte[] bytes = readBounded(content, MAX_WEBVTT_SIZE_BYTES);
        if (bytes.length == 0) {
            throw new IllegalArgumentException("WebVTT subtitle file cannot be empty.");
        }

        String decoded = decodeStrictUtf8(bytes);
        validateWebVttSyntax(decoded);

        return new ValidatedWebVttUpload(
                new ByteArrayInputStream(bytes),
                bytes.length,
                CANONICAL_WEBVTT_MIME,
                sanitizedFilename
        );
    }

    private static void validateMimeAndExtension(String declaredMimeType, String sanitizedFilename) {
        String lowerName = sanitizedFilename.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".srt")) {
            throw new IllegalArgumentException(
                    "SRT subtitles are not supported. Please convert the subtitle to WebVTT (.vtt)."
            );
        }

        String normalizedMime = normalizeMime(declaredMimeType);
        if (normalizedMime != null) {
            if (normalizedMime.equals("application/x-subrip")
                    || normalizedMime.equals("text/srt")
                    || normalizedMime.equals("text/x-srt")) {
                throw new IllegalArgumentException(
                        "SRT subtitles are not supported. Please upload a valid WebVTT (.vtt) file."
                );
            }
            boolean allowedMime = normalizedMime.equals("text/vtt")
                    || normalizedMime.equals("text/plain")
                    || normalizedMime.equals("application/octet-stream");
            if (!allowedMime) {
                throw new IllegalArgumentException(
                        "Unsupported subtitle MIME type '" + normalizedMime + "'. Expected text/vtt (.vtt)."
                );
            }
        }

        if (!lowerName.endsWith(".vtt") && !"text/vtt".equals(normalizedMime)) {
            throw new IllegalArgumentException(
                    "Subtitle file must have a .vtt extension or text/vtt MIME type."
            );
        }
    }

    private static byte[] readBounded(InputStream content, int maxBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try {
            int n;
            while ((n = content.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IllegalArgumentException(
                            "WebVTT subtitle file exceeds the maximum allowed limit of 2 MiB."
                    );
                }
                out.write(buf, 0, n);
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read uploaded WebVTT subtitle stream.", ex);
        }
        return out.toByteArray();
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(
                    "WebVTT subtitle file must be valid UTF-8 text.", ex
            );
        }
    }

    private static void validateWebVttSyntax(String text) {
        String normalized = text;
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        if (normalized.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("WebVTT subtitle file contains illegal NUL bytes.");
        }

        String[] lines = normalized.split("\\r\\n|\\n|\\r", -1);
        String firstLine = lines.length > 0 ? lines[0] : "";
        boolean validHeader = firstLine.equals("WEBVTT")
                || firstLine.startsWith("WEBVTT ")
                || firstLine.startsWith("WEBVTT\t");
        if (!validHeader) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT file: first line must start with 'WEBVTT' (SRT files are not accepted)."
            );
        }

        // Header block (lines after WEBVTT until the first blank line): allow W3C metadata, forbid cue timing arrows
        int idx = 1;
        while (idx < lines.length && !lines[idx].trim().isEmpty()) {
            String headerMetaLine = lines[idx].trim();
            if (SRT_TIMESTAMP_LINE.matcher(headerMetaLine).matches()) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT timestamp format detected (comma milliseconds from SRT are not allowed; use dot '.' decimals)."
                );
            }
            if (headerMetaLine.contains("-->")) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT structure: missing blank line separating WEBVTT header from cue timing line."
                );
            }
            idx++;
        }

        // Parse subsequent blocks separated by blank lines
        while (idx < lines.length) {
            while (idx < lines.length && lines[idx].trim().isEmpty()) {
                idx++;
            }
            if (idx >= lines.length) {
                break;
            }
            int blockStart = idx;
            while (idx < lines.length && !lines[idx].trim().isEmpty()) {
                idx++;
            }
            int blockEnd = idx;
            validateWebVttBlock(lines, blockStart, blockEnd);
        }
    }

    private static void validateWebVttBlock(String[] lines, int start, int end) {
        String firstRaw = lines[start];
        String firstTrimmed = firstRaw.trim();

        // NOTE block (comments): allowed without cue parsing
        if (firstTrimmed.equals("NOTE") || firstTrimmed.startsWith("NOTE ") || firstTrimmed.startsWith("NOTE\t")) {
            return;
        }

        // REGION block: allow valid region definitions without timing arrows or unsafe payloads
        if (firstTrimmed.equals("REGION") || firstTrimmed.startsWith("REGION ") || firstTrimmed.startsWith("REGION\t")) {
            for (int i = start + 1; i < end; i++) {
                String line = lines[i];
                if (line.contains("-->")) {
                    throw new IllegalArgumentException("Invalid WebVTT REGION block: timing arrow '-->' is not allowed.");
                }
                if (UNSAFE_STYLE_PATTERN.matcher(line).find()) {
                    throw new IllegalArgumentException("Invalid WebVTT REGION block: unsafe directive detected.");
                }
            }
            return;
        }

        // STYLE block: allow safe ::cue rules, reject timing arrows and dangerous CSS directives
        if (firstTrimmed.equals("STYLE") || firstTrimmed.startsWith("STYLE ") || firstTrimmed.startsWith("STYLE\t")) {
            for (int i = start + 1; i < end; i++) {
                String line = lines[i];
                if (line.contains("-->")) {
                    throw new IllegalArgumentException("Invalid WebVTT STYLE block: timing arrow '-->' is not allowed.");
                }
                if (UNSAFE_STYLE_PATTERN.matcher(line).find()) {
                    throw new IllegalArgumentException(
                            "Invalid WebVTT STYLE block: unsafe CSS directive (such as url(), @import, expression(), or javascript:) is not allowed."
                    );
                }
            }
            return;
        }

        // Cue block: optional cue identifier followed by timing line and payload lines
        int timingIndex = start;
        if (!firstRaw.contains("-->")) {
            if (start + 1 >= end || !lines[start + 1].contains("-->")) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT block at line " + (start + 1) + ": expected cue timing line ('HH:MM:SS.mmm --> HH:MM:SS.mmm')."
                );
            }
            timingIndex = start + 1;
        }

        String timingLine = lines[timingIndex].trim();
        if (SRT_TIMESTAMP_LINE.matcher(timingLine).matches()) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT timestamp format detected (comma milliseconds from SRT are not allowed; use dot '.' decimals)."
            );
        }

        var matcher = WEBVTT_TIMING_LINE.matcher(timingLine);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT cue timing syntax at line " + (timingIndex + 1) + ": '" + timingLine + "'."
            );
        }

        long startMs = parseWebVttTimestampMs(matcher.group(1), timingIndex + 1);
        long endMs = parseWebVttTimestampMs(matcher.group(2), timingIndex + 1);
        if (endMs <= startMs) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT cue timing interval at line " + (timingIndex + 1)
                            + ": end timestamp must be strictly greater than start timestamp."
            );
        }

        String settings = matcher.group(3);
        if (settings != null && !settings.isBlank()) {
            validateCueSettings(settings.trim(), timingIndex + 1);
        }

        // Validate cue payload lines
        for (int i = timingIndex + 1; i < end; i++) {
            String payloadLine = lines[i];
            if (payloadLine.contains("-->")) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT cue payload at line " + (i + 1) + ": unexpected '-->' inside cue text."
                );
            }
            if (UNSAFE_CUE_PAYLOAD_PATTERN.matcher(payloadLine).find()) {
                throw new IllegalArgumentException(
                        "Unsafe HTML/script construct rejected in WebVTT cue payload at line " + (i + 1) + "."
                );
            }
        }
    }

    private static long parseWebVttTimestampMs(String timestamp, int lineNumber) {
        int dotIdx = timestamp.indexOf('.');
        String hms = timestamp.substring(0, dotIdx);
        long millis = Long.parseLong(timestamp.substring(dotIdx + 1));
        String[] parts = hms.split(":");
        long hours = 0L;
        long minutes;
        long seconds;
        if (parts.length == 3) {
            hours = Long.parseLong(parts[0]);
            minutes = Long.parseLong(parts[1]);
            seconds = Long.parseLong(parts[2]);
        } else if (parts.length == 2) {
            minutes = Long.parseLong(parts[0]);
            seconds = Long.parseLong(parts[1]);
        } else {
            throw new IllegalArgumentException("Invalid WebVTT timestamp at line " + lineNumber + ": " + timestamp);
        }
        if (minutes > 59 || seconds > 59) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT timestamp range at line " + lineNumber + ": minutes and seconds must be 00..59."
            );
        }
        return (((hours * 60L) + minutes) * 60L + seconds) * 1000L + millis;
    }

    private static void validateCueSettings(String settings, int lineNumber) {
        String[] tokens = settings.split("[ \\t]+");
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            boolean valid = CUE_SETTING_VERTICAL.matcher(token).matches()
                    || CUE_SETTING_LINE.matcher(token).matches()
                    || CUE_SETTING_POSITION.matcher(token).matches()
                    || CUE_SETTING_SIZE.matcher(token).matches()
                    || CUE_SETTING_ALIGN.matcher(token).matches()
                    || CUE_SETTING_REGION.matcher(token).matches();
            if (!valid) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT cue setting at line " + lineNumber + ": '" + token + "'."
                );
            }
        }
    }

    private static String normalizeMime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        int semi = trimmed.indexOf(';');
        return semi >= 0 ? trimmed.substring(0, semi).trim() : trimmed;
    }

    private static String sanitizeFilename(String rawFilename) {
        if (rawFilename == null || rawFilename.isBlank()) {
            return "subtitle.vtt";
        }
        String base = rawFilename.replace('\\', '/');
        int lastSlash = base.lastIndexOf('/');
        if (lastSlash >= 0) {
            base = base.substring(lastSlash + 1);
        }
        String cleaned = base.replaceAll("[\\r\\n\\t\\x00-\\x1F]", "").trim();
        if (cleaned.isBlank()) {
            return "subtitle.vtt";
        }
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    public record ValidatedWebVttUpload(
            InputStream stream,
            long sizeBytes,
            String canonicalMimeType,
            String sanitizedFilename
    ) {
    }
}
