package com.universe.screen.application.usecase;

import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;

import java.util.Objects;

/**
 * Pure domain-aligned display-name generator deriving human-readable Vietnamese media labels
 * from authoritative {@link ScreenEntry} metadata without ever mutating owner source filenames
 * or versioned collision-safe storage keys.
 *
 * <p>Examples:
 * <ul>
 *   <li>{@code EPISODE #1} -> {@code Tập 01 - Video}, {@code Tập 01 - Âm thanh gốc}, {@code Tập 01 - Lồng tiếng}</li>
 *   <li>{@code EPISODE #12} -> {@code Tập 12 - Video}, {@code Tập 12 - Âm thanh gốc}, {@code Tập 12 - Lồng tiếng}</li>
 *   <li>{@code FEATURE} -> {@code <Title> - Video} (or {@code Bản chiếu rạp - Video})</li>
 *   <li>{@code SPECIAL #2} -> {@code Tập đặc biệt 02 - Video}</li>
 *   <li>{@code TRAILER} -> {@code Trailer - Video}</li>
 * </ul>
 */
public final class ScreenEntryMediaDisplayNamePolicy {

    public static final String DEFAULT_ORIGINAL_AUDIO_LANGUAGE = "zh";
    public static final String DEFAULT_DUBBED_AUDIO_LANGUAGE = "vi";

    private static final int MAX_PREFIX_LENGTH = 80;
    private static final int MAX_TRACK_LABEL_LENGTH = 100;

    private ScreenEntryMediaDisplayNamePolicy() {
    }

    public static String videoDisplayName(ScreenEntry entry) {
        Objects.requireNonNull(entry, "entry cannot be null.");
        return videoDisplayName(entry.getType(), entry.getNumber(), entry.getTitle());
    }

    public static String videoDisplayName(ScreenEntryType type, Integer number, String entryTitle) {
        return clampLabel(resolveEntryPrefix(type, number, entryTitle) + " - Video");
    }

    public static String originalAudioDisplayName(ScreenEntry entry) {
        Objects.requireNonNull(entry, "entry cannot be null.");
        return originalAudioDisplayName(entry.getType(), entry.getNumber(), entry.getTitle());
    }

    public static String originalAudioDisplayName(ScreenEntryType type, Integer number, String entryTitle) {
        return clampLabel(resolveEntryPrefix(type, number, entryTitle) + " - Âm thanh gốc");
    }

    public static String dubbedAudioDisplayName(ScreenEntry entry, int existingDubbedTrackCount) {
        Objects.requireNonNull(entry, "entry cannot be null.");
        return dubbedAudioDisplayName(entry.getType(), entry.getNumber(), entry.getTitle(), existingDubbedTrackCount);
    }

    public static String dubbedAudioDisplayName(
            ScreenEntryType type,
            Integer number,
            String entryTitle,
            int existingDubbedTrackCount
    ) {
        String base = resolveEntryPrefix(type, number, entryTitle) + " - Lồng tiếng";
        if (existingDubbedTrackCount > 0) {
            base = base + " " + (existingDubbedTrackCount + 1);
        }
        return clampLabel(base);
    }

    public static String resolveEntryPrefix(ScreenEntryType type, Integer number, String entryTitle) {
        if (type == ScreenEntryType.EPISODE && number != null && number > 0) {
            return "Tập " + formatPaddedNumber(number);
        }
        if (type == ScreenEntryType.SPECIAL) {
            if (number != null && number > 0) {
                return "Tập đặc biệt " + formatPaddedNumber(number);
            }
            String cleanTitle = normalizeTitlePrefix(entryTitle);
            return cleanTitle != null ? cleanTitle : "Tập đặc biệt";
        }
        if (type == ScreenEntryType.TRAILER) {
            if (number != null && number > 0) {
                return "Trailer " + formatPaddedNumber(number);
            }
            return "Trailer";
        }
        if (type == ScreenEntryType.FEATURE) {
            String cleanTitle = normalizeTitlePrefix(entryTitle);
            return cleanTitle != null ? cleanTitle : "Bản chiếu rạp";
        }
        String cleanTitle = normalizeTitlePrefix(entryTitle);
        return cleanTitle != null ? cleanTitle : "Video";
    }

    private static String formatPaddedNumber(int number) {
        return number < 10 ? "0" + number : Integer.toString(number);
    }

    private static String normalizeTitlePrefix(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return null;
        }
        String trimmed = rawTitle.trim();
        if (trimmed.length() > MAX_PREFIX_LENGTH) {
            return trimmed.substring(0, MAX_PREFIX_LENGTH).trim();
        }
        return trimmed;
    }

    private static String clampLabel(String label) {
        if (label.length() <= MAX_TRACK_LABEL_LENGTH) {
            return label;
        }
        return label.substring(0, MAX_TRACK_LABEL_LENGTH).trim();
    }
}
