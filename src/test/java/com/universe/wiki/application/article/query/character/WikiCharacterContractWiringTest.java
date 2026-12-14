package com.universe.wiki.application.article.query.character;

import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.infrastructure.media.WikiPublicCoverImageDeliveryAdapter;
import com.universe.wiki.infrastructure.security.SpringSecurityWikiAdminAuthorizationAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("WikiCharacter Contracts Spring Wiring Tests")
class WikiCharacterContractWiringTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Wires separate public and authorized Admin beans and enforces Admin security boundary")
    void shouldWireSeparatePublicAndAdminContractsWithSecurityAndMediaBoundaries() {
        WikiArticleQueryPort queryPort = mock(WikiArticleQueryPort.class);
        MediaContract mediaContract = mock(MediaContract.class);

        UUID charId = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();

        when(queryPort.findPublishedCharacterSummariesByIds(Set.of(charId)))
                .thenReturn(List.of(new WikiCharacterSummaryRecord(
                        charId, "Trần Bình An", "tran-binh-an", "CHARACTER", "PUBLISHED", coverId, 50, 50
                )));
        when(mediaContract.resolvePublicImageDeliveryUrls(any(), eq(300), eq(true)))
                .thenReturn(Map.of(coverId, "https://res.cloudinary.com/demo/w300_char.webp"));
        when(queryPort.findPublishedCharacterIdsByIds(Set.of(charId)))
                .thenReturn(Set.of(charId));
        when(queryPort.findCharacterDiagnosticsByIds(Set.of(charId)))
                .thenReturn(Map.of(charId, new WikiCharacterDiagnosticRecord(charId, "Trần Bình An", "CHARACTER", "PUBLISHED")));

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        ArticleTypePathMapper.class,
                        WikiPublicCoverImageDeliveryAdapter.class,
                        SpringSecurityWikiAdminAuthorizationAdapter.class,
                        WikiCharacterPublicQueryService.class,
                        WikiCharacterAdminQueryService.class
                )
                .withBean(WikiArticleQueryPort.class, () -> queryPort)
                .withBean(MediaContract.class, () -> mediaContract);

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(WikiCharacterPublicContract.class);
            assertThat(context).hasSingleBean(WikiCharacterAdminContract.class);

            WikiCharacterPublicContract publicContract = context.getBean(WikiCharacterPublicContract.class);
            WikiCharacterAdminContract adminContract = context.getBean(WikiCharacterAdminContract.class);
            assertThat(publicContract).isNotSameAs(adminContract);

            // 1. Admin contract fails closed when unauthenticated or ROLE_USER (zero Media calls)
            SecurityContextHolder.clearContext();
            assertThatThrownBy(() -> adminContract.findEligibleCharacterIds(List.of(charId)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> adminContract.findCharacterDiagnosticsByIds(List.of(charId)))
                    .isInstanceOf(AccessDeniedException.class);

            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("user@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_USER"))
            );
            assertThatThrownBy(() -> adminContract.findEligibleCharacterIds(List.of(charId)))
                    .isInstanceOf(AccessDeniedException.class);
            verifyNoInteractions(mediaContract);

            // 2. Authorized ROLE_ADMIN succeeds with zero Media calls
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_ADMIN"))
            );
            assertThat(adminContract.findEligibleCharacterIds(List.of(charId))).containsExactly(charId);
            Map<UUID, WikiCharacterAdminDiagnosticDTO> diag = adminContract.findCharacterDiagnosticsByIds(List.of(charId));
            assertThat(diag.get(charId).state()).isEqualTo(WikiCharacterDiagnosticState.ELIGIBLE);
            verifyNoInteractions(mediaContract);

            // 3. Public contract works unauthenticated and batches cover delivery via MediaContract
            SecurityContextHolder.clearContext();
            Map<UUID, WikiPublicCharacterSummaryDTO> publicMap = publicContract.findPublishedCharactersByIds(List.of(charId));
            assertThat(publicMap).containsOnlyKeys(charId);
            assertThat(publicMap.get(charId).canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an");
            assertThat(publicMap.get(charId).displayCoverImageUrl()).isEqualTo("https://res.cloudinary.com/demo/w300_char.webp");
            verify(mediaContract, times(1)).resolvePublicImageDeliveryUrls(any(), eq(300), eq(true));
        });
    }
}
