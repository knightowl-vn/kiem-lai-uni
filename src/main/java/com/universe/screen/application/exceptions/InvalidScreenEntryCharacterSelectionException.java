package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Thrown when a submitted ScreenEntry character selection is structurally invalid
 * (null list, null element, duplicate Wiki UUID, exceeds bound) or attempts to attach
 * one or more newly added Wiki articles that are not currently eligible
 * ({@code CHARACTER + PUBLISHED}).
 */
public class InvalidScreenEntryCharacterSelectionException extends BaseApplicationException {

    private final Set<UUID> invalidWikiArticleIds;

    public InvalidScreenEntryCharacterSelectionException(String message) {
        this(message, Set.of());
    }

    public InvalidScreenEntryCharacterSelectionException(String message, Collection<UUID> invalidWikiArticleIds) {
        super("SCREEN_ENTRY_CHARACTER_INVALID_SELECTION", message);
        if (invalidWikiArticleIds == null || invalidWikiArticleIds.isEmpty()) {
            this.invalidWikiArticleIds = Set.of();
        } else {
            Set<UUID> copy = new LinkedHashSet<>();
            for (UUID id : invalidWikiArticleIds) {
                if (id != null) {
                    copy.add(id);
                }
            }
            this.invalidWikiArticleIds = Collections.unmodifiableSet(copy);
        }
    }

    public static InvalidScreenEntryCharacterSelectionException ineligibleNewCharacters(Collection<UUID> ineligibleIds) {
        return new InvalidScreenEntryCharacterSelectionException(
                "Một hoặc nhiều nhân vật Wiki mới chọn không tồn tại, chưa xuất bản hoặc không thuộc loại nhân vật hợp lệ.",
                ineligibleIds
        );
    }

    public Set<UUID> getInvalidWikiArticleIds() {
        return invalidWikiArticleIds;
    }
}
