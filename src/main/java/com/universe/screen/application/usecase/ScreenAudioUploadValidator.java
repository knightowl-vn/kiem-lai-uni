package com.universe.screen.application.usecase;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Streaming validator for Screen independent audio track uploads.
 * Inspects at most {@value #HEADER_PEEK_BYTES} leading bytes via a non-closing {@link PushbackInputStream}
 * without buffering the full payload in memory.
 */
public final class ScreenAudioUploadValidator {

    public static final long MAX_AUDIO_SIZE_BYTES = 50L * 1024L * 1024L; // 50 MiB
    public static final int HEADER_PEEK_BYTES = 16;

    private static final Map<String, String> EXTENSION_TO_CANONICAL_MIME = Map.ofEntries(
            Map.entry(".mp3", "audio/mpeg"),
            Map.entry(".m4a", "audio/mp4"),
            Map.entry(".mp4", "audio/mp4"),
            Map.entry(".aac", "audio/aac"),
            Map.entry(".wav", "audio/wav"),
            Map.entry(".ogg", "audio/ogg"),
            Map.entry(".oga", "audio/ogg"),
            Map.entry(".opus", "audio/ogg"),
            Map.entry(".flac", "audio/flac"),
            Map.entry(".webm", "audio/webm")
    );

    private static final Map<String, String> MIME_ALIASES = Map.ofEntries(
            Map.entry("audio/mpeg", "audio/mpeg"),
            Map.entry("audio/mp3", "audio/mpeg"),
            Map.entry("audio/mp4", "audio/mp4"),
            Map.entry("audio/x-m4a", "audio/mp4"),
            Map.entry("audio/m4a", "audio/mp4"),
            Map.entry("audio/aac", "audio/aac"),
            Map.entry("audio/x-aac", "audio/aac"),
            Map.entry("audio/wav", "audio/wav"),
            Map.entry("audio/x-wav", "audio/wav"),
            Map.entry("audio/wave", "audio/wav"),
            Map.entry("audio/ogg", "audio/ogg"),
            Map.entry("audio/opus", "audio/ogg"),
            Map.entry("audio/flac", "audio/flac"),
            Map.entry("audio/x-flac", "audio/flac"),
            Map.entry("audio/webm", "audio/webm")
    );

    private ScreenAudioUploadValidator() {
    }

    public static ValidatedAudioUpload validateAndPrepare(
            InputStream content,
            long sizeBytes,
            String declaredMimeType,
            String originalFilename
    ) {
        Objects.requireNonNull(content, "Audio content stream cannot be null.");
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("Audio file cannot be empty.");
        }
        if (sizeBytes > MAX_AUDIO_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "Audio file size exceeds the maximum allowed limit of 50 MiB."
            );
        }

        String sanitizedFilename = sanitizeFilename(originalFilename);
        String canonicalMime = resolveCanonicalAudioMime(declaredMimeType, sanitizedFilename);

        PushbackInputStream pushback = new NonClosingPushbackInputStream(content, HEADER_PEEK_BYTES);
        byte[] header = new byte[HEADER_PEEK_BYTES];
        int totalRead = 0;
        try {
            while (totalRead < HEADER_PEEK_BYTES) {
                int n = pushback.read(header, totalRead, HEADER_PEEK_BYTES - totalRead);
                if (n == -1) {
                    break;
                }
                totalRead += n;
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to inspect uploaded audio file header.", ex);
        }

        if (totalRead < 4) {
            throw new IllegalArgumentException("Uploaded audio file is too small to contain a valid audio header.");
        }
        if (!matchesSupportedAudioSignature(canonicalMime, header, totalRead)) {
            throw new IllegalArgumentException(
                    "Uploaded file binary header does not match supported audio format (" + canonicalMime + ")."
            );
        }

        try {
            pushback.unread(header, 0, totalRead);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to rewind audio header inspection stream.", ex);
        }

        return new ValidatedAudioUpload(pushback, canonicalMime, sanitizedFilename);
    }

    static String resolveCanonicalAudioMime(String declaredMimeType, String sanitizedFilename) {
        String normalizedMime = normalizeMime(declaredMimeType);
        if (normalizedMime != null && !normalizedMime.equals("application/octet-stream")) {
            String mapped = MIME_ALIASES.get(normalizedMime);
            if (mapped != null) {
                return mapped;
            }
            throw new IllegalArgumentException(
                    "Unsupported audio MIME type '" + normalizedMime
                            + "'. Supported formats: MP3, M4A/MP4, AAC, WAV, OGG/OPUS, FLAC, WEBM."
            );
        }

        String lowerName = sanitizedFilename.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : EXTENSION_TO_CANONICAL_MIME.entrySet()) {
            if (lowerName.endsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        throw new IllegalArgumentException(
                "Unsupported audio file extension. Supported formats: MP3, M4A, AAC, WAV, OGG, OPUS, FLAC, WEBM."
        );
    }

    static boolean matchesSupportedAudioSignature(String canonicalMime, byte[] header, int len) {
        return switch (canonicalMime) {
            case "audio/mpeg" -> isMp3(header, len);
            case "audio/mp4" -> isIsoBmff(header, len);
            case "audio/aac" -> isAdtsAac(header, len) || isIsoBmff(header, len) || isId3(header, len);
            case "audio/wav" -> isWav(header, len);
            case "audio/ogg" -> isOgg(header, len);
            case "audio/flac" -> isFlac(header, len);
            case "audio/webm" -> isWebm(header, len);
            default -> false;
        };
    }

    private static boolean isId3(byte[] h, int len) {
        return len >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3';
    }

    private static boolean isMp3(byte[] h, int len) {
        if (isId3(h, len)) {
            return true;
        }
        if (len < 2) {
            return false;
        }
        int b0 = h[0] & 0xFF;
        int b1 = h[1] & 0xFF;
        // MPEG Audio frame sync: 11 sync bits + valid version (not 01) + valid layer (not 00)
        return b0 == 0xFF && (b1 & 0xE0) == 0xE0 && (b1 & 0x18) != 0x08 && (b1 & 0x06) != 0x00;
    }

    private static boolean isIsoBmff(byte[] h, int len) {
        return len >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p';
    }

    private static boolean isAdtsAac(byte[] h, int len) {
        if (len < 2) {
            return false;
        }
        int b0 = h[0] & 0xFF;
        int b1 = h[1] & 0xFF;
        return b0 == 0xFF && (b1 & 0xF6) == 0xF0;
    }

    private static boolean isWav(byte[] h, int len) {
        return len >= 12
                && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E';
    }

    private static boolean isOgg(byte[] h, int len) {
        return len >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S';
    }

    private static boolean isFlac(byte[] h, int len) {
        return len >= 4 && h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C';
    }

    private static boolean isWebm(byte[] h, int len) {
        return len >= 4
                && (h[0] & 0xFF) == 0x1A
                && (h[1] & 0xFF) == 0x45
                && (h[2] & 0xFF) == 0xDF
                && (h[3] & 0xFF) == 0xA3;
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
            return "audio-track.bin";
        }
        String base = rawFilename.replace('\\', '/');
        int lastSlash = base.lastIndexOf('/');
        if (lastSlash >= 0) {
            base = base.substring(lastSlash + 1);
        }
        String cleaned = base.replaceAll("[\\r\\n\\t\\x00-\\x1F]", "").trim();
        if (cleaned.isBlank()) {
            return "audio-track.bin";
        }
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    public record ValidatedAudioUpload(
            InputStream stream,
            String canonicalMimeType,
            String sanitizedFilename
    ) {
    }

    private static final class NonClosingPushbackInputStream extends PushbackInputStream {
        NonClosingPushbackInputStream(InputStream in, int size) {
            super(in, size);
        }

        @Override
        public void close() {
            // Caller retains ownership of the underlying MultipartFile InputStream.
        }
    }
}
