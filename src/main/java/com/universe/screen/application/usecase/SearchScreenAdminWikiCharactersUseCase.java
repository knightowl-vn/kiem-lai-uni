package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * Authorized Admin application use case for searching attachable published Wiki characters
 * for ScreenEntry character management.
 *
 * <p>Enforces fail-closed Admin authorization before blank short-circuiting and delegates
 * outside any Screen database transaction to {@link ScreenWikiCharacterPublicPort}.
 */
@Service
public class SearchScreenAdminWikiCharactersUseCase {

    private final ScreenAdminAuthorizationPort adminAuthorizationPort;
    private final ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    public SearchScreenAdminWikiCharactersUseCase(
            ScreenAdminAuthorizationPort adminAuthorizationPort,
            ScreenWikiCharacterPublicPort wikiCharacterPublicPort
    ) {
        this.adminAuthorizationPort = Objects.requireNonNull(
                adminAuthorizationPort,
                "ScreenAdminAuthorizationPort cannot be null."
        );
        this.wikiCharacterPublicPort = Objects.requireNonNull(
                wikiCharacterPublicPort,
                "ScreenWikiCharacterPublicPort cannot be null."
        );
    }

    public ScreenWikiCharacterSearchResultDTO execute(String query) {
        return execute(query, ScreenWikiCharacterPublicPort.DEFAULT_SEARCH_LIMIT);
    }

    public ScreenWikiCharacterSearchResultDTO execute(String query, int limit) {
        adminAuthorizationPort.requireAdminAccess();

        if (query == null || query.isBlank()) {
            return new ScreenWikiCharacterSearchResultDTO("", List.of());
        }

        int normalizedLimit = limit <= 0
                ? ScreenWikiCharacterPublicPort.DEFAULT_SEARCH_LIMIT
                : Math.min(limit, ScreenWikiCharacterPublicPort.MAX_SEARCH_LIMIT);

        return wikiCharacterPublicPort.searchPublishedCharacters(query, normalizedLimit);
    }
}
