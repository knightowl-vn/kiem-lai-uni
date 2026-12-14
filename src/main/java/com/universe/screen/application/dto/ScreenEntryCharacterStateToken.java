package com.universe.screen.application.dto;

import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterStateTokenException;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deterministic, JavaScript-safe concurrency state token bound to a specific
 * {@code ScreenEntry} UUID and its durable {@code character_revision}.
 *
 * <p>Canonical format: {@code v1:<canonical-lowercase-entry-uuid>:<non-negative-revision>}.
 */
public record ScreenEntryCharacterStateToken(
        UUID screenEntryId,
        long characterRevision,
        String value
) {

    public static final String VERSION_PREFIX = "v1";
    private static final Pattern NON_NEGATIVE_LONG_PATTERN = Pattern.compile("0|[1-9][0-9]{0,18}");

    public ScreenEntryCharacterStateToken {
        Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        if (characterRevision < 0L) {
            throw new IllegalArgumentException("characterRevision cannot be negative: " + characterRevision);
        }
        Objects.requireNonNull(value, "value cannot be null.");
    }

    public static String encode(UUID screenEntryId, long characterRevision) {
        Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        if (characterRevision < 0L) {
            throw new IllegalArgumentException("characterRevision cannot be negative: " + characterRevision);
        }
        return VERSION_PREFIX + ":" + screenEntryId + ":" + characterRevision;
    }

    public static ScreenEntryCharacterStateToken decodeAndVerifyForEntry(String rawToken, UUID expectedEntryId) {
        Objects.requireNonNull(expectedEntryId, "expectedEntryId cannot be null.");
        if (rawToken == null || rawToken.isBlank()) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Thiếu mã trạng thái đồng bộ (stateToken) cho danh sách nhân vật."
            );
        }
        if (!rawToken.equals(rawToken.trim())) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật không hợp lệ (chứa khoảng trắng thừa)."
            );
        }

        String[] parts = rawToken.split(":", -1);
        if (parts.length != 3 || !VERSION_PREFIX.equals(parts[0])) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật không đúng định dạng hoặc phiên bản không được hỗ trợ."
            );
        }

        UUID parsedEntryId;
        try {
            parsedEntryId = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException ex) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật chứa ID tập phim không hợp lệ.",
                    ex
            );
        }

        if (!parsedEntryId.toString().equals(parts[1])) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật chứa ID tập phim không chuẩn hóa."
            );
        }

        if (!NON_NEGATIVE_LONG_PATTERN.matcher(parts[2]).matches()) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật chứa số phiên bản không hợp lệ."
            );
        }

        long parsedRevision;
        try {
            parsedRevision = Long.parseLong(parts[2]);
        } catch (NumberFormatException ex) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật chứa số phiên bản vượt giới hạn.",
                    ex
            );
        }

        if (!parsedEntryId.equals(expectedEntryId)) {
            throw new InvalidScreenEntryCharacterStateTokenException(
                    "Mã trạng thái danh sách nhân vật không khớp với ScreenEntry đang chỉnh sửa."
            );
        }

        return new ScreenEntryCharacterStateToken(parsedEntryId, parsedRevision, rawToken);
    }
}
