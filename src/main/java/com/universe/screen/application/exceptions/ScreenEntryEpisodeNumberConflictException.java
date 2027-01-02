package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.UUID;

/**
 * Thrown when concurrent or duplicate requests attempt to create an active EPISODE
 * with an episode number that already exists on the same {@code ScreenTitle}.
 */
public class ScreenEntryEpisodeNumberConflictException extends BaseApplicationException {

    private final UUID titleId;
    private final Integer episodeNumber;

    public ScreenEntryEpisodeNumberConflictException(UUID titleId, Integer episodeNumber) {
        this(titleId, episodeNumber, null);
    }

    public ScreenEntryEpisodeNumberConflictException(UUID titleId, Integer episodeNumber, Throwable cause) {
        super(
                "SCREEN_ENTRY_EPISODE_NUMBER_CONFLICT",
                "Tập " + episodeNumber + " đã tồn tại trong tựa phim này — vui lòng chọn tập hiện có thay vì tạo trùng.",
                cause
        );
        this.titleId = titleId;
        this.episodeNumber = episodeNumber;
    }

    public UUID getTitleId() {
        return titleId;
    }

    public Integer getEpisodeNumber() {
        return episodeNumber;
    }
}
