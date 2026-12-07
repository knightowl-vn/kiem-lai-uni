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

        String[] lines = normalized.split("\\r?\\n", -1);
        String firstLine = lines.length > 0 ? lines[0] : "";
        boolean validHeader = firstLine.equals("WEBVTT")
                || firstLine.startsWith("WEBVTT ")
                || firstLine.startsWith("WEBVTT\t");
        if (!validHeader) {
            throw new IllegalArgumentException(
                    "Invalid WebVTT file: first line must start with 'WEBVTT' (SRT files are not accepted)."
            );
        }

        for (String line : lines) {
            String trimmed = line.trim();
            if (SRT_TIMESTAMP_LINE.matcher(trimmed).matches()) {
                throw new IllegalArgumentException(
                        "Invalid WebVTT timestamp format detected (comma milliseconds from SRT are not allowed; use dot '.' decimals)."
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
