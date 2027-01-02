package com.universe.media.domain;

import java.util.Locale;

/**
 * Explicit operator intent for how a verified source intake interacts with a consumer target
 * that may already have a bound video source (MS08-REMOTE-WORKER-LIVE-FINAL01).
 */
public enum MediaSourceAction {
    INITIAL_ATTACH,
    RELOCATE_SAME_SOURCE,
    REPLACE_DIFFERENT_SOURCE;

    public static MediaSourceAction parseOrDefault(String raw, boolean confirmStagedReplacement) {
        if (raw == null || raw.isBlank()) {
            return confirmStagedReplacement ? REPLACE_DIFFERENT_SOURCE : INITIAL_ATTACH;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        for (MediaSourceAction action : values()) {
            if (action.name().equals(norm)) {
                return action;
            }
        }
        throw new IllegalArgumentException("Thao tác nguồn không được hỗ trợ: " + raw);
    }
}
