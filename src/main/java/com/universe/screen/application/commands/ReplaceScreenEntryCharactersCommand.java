package com.universe.screen.application.commands;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Command requesting atomic ordered-list replacement of a {@code ScreenEntry}'s Wiki character
 * associations, guarded by the mandatory entry-bound concurrency state token.
 *
 * <p>Preserves {@code null} {@code orderedWikiArticleIds} (distinct from explicit empty list
 * {@link List#of()}) and preserves {@code null} elements so the use case can enforce authorization
 * first and reject invalid payloads explicitly.
 */
public record ReplaceScreenEntryCharactersCommand(
        UUID titleId,
        UUID entryId,
        String expectedStateToken,
        List<UUID> orderedWikiArticleIds
) {
    public ReplaceScreenEntryCharactersCommand {
        if (orderedWikiArticleIds != null) {
            orderedWikiArticleIds = Collections.unmodifiableList(new ArrayList<>(orderedWikiArticleIds));
        }
    }
}
