package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchItemDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SearchScreenAdminWikiCharactersUseCase Unit Tests")
class SearchScreenAdminWikiCharactersUseCaseTest {

    @Mock
    private ScreenAdminAuthorizationPort adminAuthorizationPort;

    @Mock
    private ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    @Test
    @DisplayName("Enforces Admin authorization BEFORE blank short-circuiting")
    void shouldFailClosedBeforeBlankShortCircuit() {
        SearchScreenAdminWikiCharactersUseCase useCase = new SearchScreenAdminWikiCharactersUseCase(
                adminAuthorizationPort,
                wikiCharacterPublicPort
        );
        doThrow(new AccessDeniedException("Forbidden")).when(adminAuthorizationPort).requireAdminAccess();

        assertThatThrownBy(() -> useCase.execute("   "))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("Short-circuits blank query after auth and clamps limits before delegating to public Wiki port")
    void shouldShortCircuitBlankClampLimitsAndDelegate() {
        SearchScreenAdminWikiCharactersUseCase useCase = new SearchScreenAdminWikiCharactersUseCase(
                adminAuthorizationPort,
                wikiCharacterPublicPort
        );

        ScreenWikiCharacterSearchResultDTO blank = useCase.execute("  \t ");
        assertThat(blank.query()).isEmpty();
        assertThat(blank.items()).isEmpty();
        verifyNoInteractions(wikiCharacterPublicPort);

        UUID charId = UUID.randomUUID();
        ScreenWikiCharacterSearchResultDTO expected = new ScreenWikiCharacterSearchResultDTO(
                "Trần Bình An",
                List.of(new ScreenWikiCharacterSearchItemDTO(
                        new ScreenPublicWikiCharacterSummaryDTO(
                                charId, "Trần Bình An", "/wiki/character/tran-binh-an", null, null, null, 50, 50
                        ),
                        null
                ))
        );
        when(wikiCharacterPublicPort.searchPublishedCharacters("Trần Bình An", 20)).thenReturn(expected);
        when(wikiCharacterPublicPort.searchPublishedCharacters("Ninh Diêu", 5))
                .thenReturn(new ScreenWikiCharacterSearchResultDTO("Ninh Diêu", List.of()));

        assertThat(useCase.execute("Trần Bình An", 100)).isEqualTo(expected);
        assertThat(useCase.execute("Trần Bình An", 0)).isEqualTo(expected);
        assertThat(useCase.execute("Ninh Diêu", 5).query()).isEqualTo("Ninh Diêu");

        verify(wikiCharacterPublicPort).searchPublishedCharacters("Ninh Diêu", 5);
    }
}
