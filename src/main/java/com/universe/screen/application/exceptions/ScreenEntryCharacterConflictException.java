package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.Objects;
import java.util.UUID;

/**
 * Thrown when replacing a {@code ScreenEntry}'s character list conflicts with current
 * authoritative entry state (stale concurrency token, concurrent modification, or archived entry).
 */
public class ScreenEntryCharacterConflictException extends BaseApplicationException {

    public enum ConflictReason {
        STALE_STATE_TOKEN,
        ENTRY_ARCHIVED,
        CONCURRENT_MODIFICATION
    }

    private final UUID screenEntryId;
    private final ConflictReason reason;
    private final Long expectedRevision;
    private final Long actualRevision;

    private ScreenEntryCharacterConflictException(
            UUID screenEntryId,
            ConflictReason reason,
            Long expectedRevision,
            Long actualRevision,
            String message
    ) {
        super("SCREEN_ENTRY_CHARACTER_CONFLICT", message);
        this.screenEntryId = Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        this.reason = Objects.requireNonNull(reason, "reason cannot be null.");
        this.expectedRevision = expectedRevision;
        this.actualRevision = actualRevision;
    }

    public static ScreenEntryCharacterConflictException staleStateToken(
            UUID screenEntryId,
            long expectedRevision,
            long actualRevision
    ) {
        return new ScreenEntryCharacterConflictException(
                screenEntryId,
                ConflictReason.STALE_STATE_TOKEN,
                expectedRevision,
                actualRevision,
                "Danh sách nhân vật của ScreenEntry (" + screenEntryId
                        + ") đã thay đổi bởi phiên khác (kỳ vọng phiên bản " + expectedRevision
                        + ", hiện tại " + actualRevision + "). Vui lòng tải lại trước khi lưu."
        );
    }

    public static ScreenEntryCharacterConflictException entryArchived(UUID screenEntryId) {
        return new ScreenEntryCharacterConflictException(
                screenEntryId,
                ConflictReason.ENTRY_ARCHIVED,
                null,
                null,
                "Không thể chỉnh sửa danh sách nhân vật cho ScreenEntry đã lưu trữ (ARCHIVED): " + screenEntryId
        );
    }

    public static ScreenEntryCharacterConflictException concurrentModification(UUID screenEntryId) {
        return new ScreenEntryCharacterConflictException(
                screenEntryId,
                ConflictReason.CONCURRENT_MODIFICATION,
                null,
                null,
                "Phát hiện xung đột đồng thời khi cập nhật danh sách nhân vật của ScreenEntry: " + screenEntryId
        );
    }

    public UUID getScreenEntryId() {
        return screenEntryId;
    }

    public ConflictReason getReason() {
        return reason;
    }

    public Long getExpectedRevision() {
        return expectedRevision;
    }

    public Long getActualRevision() {
        return actualRevision;
    }
}
