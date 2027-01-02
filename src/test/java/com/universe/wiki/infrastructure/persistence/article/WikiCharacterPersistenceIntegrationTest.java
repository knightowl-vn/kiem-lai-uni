package com.universe.wiki.infrastructure.persistence.article;

import com.universe.test.TestDatabaseSupport;
import com.universe.wiki.application.article.query.character.WikiCharacterAdminQueryService;
import com.universe.wiki.application.article.query.character.WikiCharacterPublicQueryService;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.infrastructure.security.SpringSecurityWikiAdminAuthorizationAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        WikiArticleQueryAdapter.class,
        ArticleTypePathMapper.class,
        SpringSecurityWikiAdminAuthorizationAdapter.class,
        WikiCharacterPublicQueryService.class,
        WikiCharacterAdminQueryService.class,
        WikiCharacterPersistenceIntegrationTest.StubCoverConfig.class
})
@DisplayName("WikiCharacterPersistenceIntegrationTest (Real MySQL)")
class WikiCharacterPersistenceIntegrationTest {

    private static final String TEST_USER_ID = "88888888-8888-8888-8888-888888888889";

    @Autowired
    private WikiCharacterPublicContract wikiCharacterPublicContract;

    @Autowired
    private WikiCharacterAdminContract wikiCharacterAdminContract;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TestConfiguration
    static class StubCoverConfig {
        @Bean
        WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort() {
            return new WikiPublicCoverImageDeliveryPort() {
                @Override
                public Map<UUID, String> resolvePublicCoverUrls(
                        Collection<UUID> assetIds,
                        Integer targetWidth,
                        boolean fallbackToSource
                ) {
                    if (assetIds == null || assetIds.isEmpty()) {
                        return Collections.emptyMap();
                    }
                    Map<UUID, String> map = new LinkedHashMap<>();
                    for (UUID assetId : assetIds) {
                        if (assetId != null) {
                            map.put(assetId, "https://res.cloudinary.com/kiemlai-test/w" + targetWidth + "_" + assetId + ".webp");
                        }
                    }
                    return map;
                }

                @Override
                public Optional<String> resolvePublicCoverUrl(UUID assetId, Integer targetWidth, boolean fallbackToSource) {
                    return Optional.ofNullable(assetId)
                            .map(id -> "https://res.cloudinary.com/kiemlai-test/w" + targetWidth + "_" + id + ".webp");
                }
            };
        }
    }

    @DynamicPropertySource
    static void configureDatabaseProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanTestData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanTestData();
    }

    private void authenticateAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "test@kiemlai.local",
                        "N/A",
                        AuthorityUtils.createAuthorityList(role)
                )
        );
    }

    private void cleanTestData() {
        jdbcTemplate.update(
                "DELETE FROM wiki_article_aliases WHERE article_id IN (SELECT id FROM wiki_articles WHERE created_by = ?)",
                TEST_USER_ID
        );
        jdbcTemplate.update("DELETE FROM wiki_articles WHERE created_by = ?", TEST_USER_ID);
    }

    private void seedArticle(
            UUID id,
            String title,
            String slug,
            String articleType,
            String status,
            UUID coverId,
            int posX,
            int posY
    ) {
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO wiki_articles (
                    id, title, slug, article_type, summary, content, status,
                    cover_media_asset_id, cover_position_x, cover_position_y,
                    created_by, updated_by, published_by, archived_by,
                    aggregate_version, persistence_version,
                    created_at, updated_at, published_at, archived_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0, ?, ?, ?, ?)
                """,
                id.toString(),
                title,
                slug,
                articleType,
                "Tóm tắt " + title,
                "Nội dung đầy đủ " + title,
                status,
                coverId != null ? coverId.toString() : null,
                posX,
                posY,
                TEST_USER_ID,
                TEST_USER_ID,
                "PUBLISHED".equals(status) ? TEST_USER_ID : null,
                "ARCHIVED".equals(status) ? TEST_USER_ID : null,
                Timestamp.from(now),
                Timestamp.from(now),
                "PUBLISHED".equals(status) ? Timestamp.from(now) : null,
                "ARCHIVED".equals(status) ? Timestamp.from(now) : null
        );
    }

    private void seedAlias(UUID id, UUID articleId, String alias, String normalizedAlias) {
        jdbcTemplate.update("""
                INSERT INTO wiki_article_aliases (
                    id, article_id, alias, normalized_alias, created_at
                ) VALUES (?, ?, ?, ?, ?)
                """,
                id.toString(),
                articleId.toString(),
                alias,
                normalizedAlias,
                Timestamp.from(Instant.now())
        );
    }

    @Test
    @DisplayName("CHARACTER + PUBLISHED filter executes BEFORE limiting in both title and alias search")
    void shouldFilterCharacterAndPublishedBeforeLimitingInTitleAndAliasSearch() {
        // Seed 25 high-ranking non-CHARACTER published articles whose titles/aliases match "Kiếm Tiên"
        for (int i = 1; i <= 25; i++) {
            UUID nonCharId = UUID.randomUUID();
            String type = (i % 2 == 0) ? "FACTION" : "ITEM";
            seedArticle(nonCharId, "Kiếm Tiên", "kiem-tien-nonchar-" + i, type, "PUBLISHED", null, 50, 50);
            seedAlias(UUID.randomUUID(), nonCharId, "Kiếm Tiên", "kiếm tiên");
        }
        // Seed draft and archived CHARACTER articles
        UUID draftCharId = UUID.randomUUID();
        UUID archivedCharId = UUID.randomUUID();
        seedArticle(draftCharId, "Kiếm Tiên", "kiem-tien-draft", "CHARACTER", "DRAFT", null, 50, 50);
        seedArticle(archivedCharId, "Kiếm Tiên", "kiem-tien-archived", "CHARACTER", "ARCHIVED", null, 50, 50);

        // Seed 2 eligible published CHARACTER articles with lower-tier contains matches
        UUID titleCharId = UUID.fromString("00000000-0000-0000-0000-000000000101");
        UUID aliasCharId = UUID.fromString("00000000-0000-0000-0000-000000000102");
        seedArticle(titleCharId, "Đông Hải Kiếm Tiên Lão Tổ", "dong-hai-kiem-tien", "CHARACTER", "PUBLISHED", null, 50, 50);
        seedArticle(aliasCharId, "Tạ Linh", "ta-linh", "CHARACTER", "PUBLISHED", null, 50, 50);
        seedAlias(UUID.randomUUID(), aliasCharId, "Vô Danh Kiếm Tiên Chi Tử", "vô danh kiếm tiên chi tử");

        WikiCharacterSearchResultDTO result = wikiCharacterPublicContract.searchPublishedCharacters("Kiếm Tiên", 5);

        assertThat(result.items()).hasSize(2);
        assertThat(result.items()).extracting(i -> i.character().id())
                .containsExactly(titleCharId, aliasCharId);
        assertThat(result.items().get(0).matchedAlias()).isNull();
        assertThat(result.items().get(1).matchedAlias()).isEqualTo("Vô Danh Kiếm Tiên Chi Tử");
    }

    @Test
    @DisplayName("Title + alias deduplication, Đ/đ folding, Unicode, and literal LIKE escaping work against MySQL")
    void shouldSupportDeduplicationVietnameseFoldingUnicodeAndLikeEscaping() {
        UUID charA = UUID.fromString("00000000-0000-0000-0000-000000000201");
        UUID charB = UUID.fromString("00000000-0000-0000-0000-000000000202");
        UUID charLiteral = UUID.fromString("00000000-0000-0000-0000-000000000203");
        UUID charWildcardTrap = UUID.fromString("00000000-0000-0000-0000-000000000204");

        seedArticle(charA, "Đạo Tổ Trần Bình An", "dao-to-tran-binh-an", "CHARACTER", "PUBLISHED", null, 50, 50);
        seedAlias(UUID.randomUUID(), charA, "Đạo Tổ", "đạo tổ");
        seedAlias(UUID.randomUUID(), charA, "Đạo Tổ Tiên Sinh", "đạo tổ tiên sinh");

        seedArticle(charB, "陈平安", "chen-ping-an", "CHARACTER", "PUBLISHED", null, 50, 50);
        seedArticle(charLiteral, "100% Real_Hero\\One", "real-hero-one", "CHARACTER", "PUBLISHED", null, 50, 50);
        seedArticle(charWildcardTrap, "1008 RealXHeroYOne", "trap-hero", "CHARACTER", "PUBLISHED", null, 50, 50);

        WikiCharacterSearchResultDTO vietnamese = wikiCharacterPublicContract.searchPublishedCharacters("dao to", 10);
        assertThat(vietnamese.items()).hasSize(1);
        assertThat(vietnamese.items().get(0).character().id()).isEqualTo(charA);
        // Exact alias (rank 2) beats title prefix (rank 3)
        assertThat(vietnamese.items().get(0).matchedAlias()).isEqualTo("Đạo Tổ");

        WikiCharacterSearchResultDTO unicode = wikiCharacterPublicContract.searchPublishedCharacters("陈平安", 10);
        assertThat(unicode.items()).hasSize(1);
        assertThat(unicode.items().get(0).character().id()).isEqualTo(charB);

        WikiCharacterSearchResultDTO literal = wikiCharacterPublicContract.searchPublishedCharacters("100% Real_Hero\\One", 10);
        assertThat(literal.items()).hasSize(1);
        assertThat(literal.items().get(0).character().id()).isEqualTo(charLiteral);
    }

    @Test
    @DisplayName("Batch public summary, Admin eligibility validation, and Admin diagnostics work end-to-end on MySQL")
    void shouldSupportBatchPublicSummaryAdminEligibilityAndAdminDiagnostics() {
        UUID eligibleId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID archivedId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();

        seedArticle(eligibleId, "Trần Bình An", "tran-binh-an", "CHARACTER", "PUBLISHED", coverId, 40, 60);
        seedArticle(draftId, "Nhân Vật Nháp", "nhan-vat-nhap", "CHARACTER", "DRAFT", null, 50, 50);
        seedArticle(archivedId, "Nhân Vật Lưu Trữ", "nhan-vat-luu-tru", "CHARACTER", "ARCHIVED", null, 50, 50);
        seedArticle(locationId, "Kiếm Khí Trường Thành", "kiem-khi-truong-thanh", "LOCATION", "PUBLISHED", null, 50, 50);

        List<UUID> requestedIds = List.of(eligibleId, draftId, archivedId, locationId, missingId, eligibleId);

        // 1. Public batch summary works without authentication and returns ONLY eligible PUBLISHED CHARACTER
        Map<UUID, WikiPublicCharacterSummaryDTO> publicSummaries =
                wikiCharacterPublicContract.findPublishedCharactersByIds(requestedIds);
        assertThat(publicSummaries.keySet()).containsExactly(eligibleId);
        WikiPublicCharacterSummaryDTO summary = publicSummaries.get(eligibleId);
        assertThat(summary.canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an");
        assertThat(summary.displayCoverImageUrl()).contains(coverId.toString());
        assertThat(summary.coverPositionX()).isEqualTo(40);
        assertThat(summary.coverPositionY()).isEqualTo(60);

        // 2. Admin contract denies unauthenticated and ROLE_USER
        assertThatThrownBy(() -> wikiCharacterAdminContract.findEligibleCharacterIds(requestedIds))
                .isInstanceOf(AccessDeniedException.class);
        authenticateAs("ROLE_USER");
        assertThatThrownBy(() -> wikiCharacterAdminContract.findCharacterDiagnosticsByIds(requestedIds))
                .isInstanceOf(AccessDeniedException.class);

        // 3. Authorized ROLE_ADMIN sees accurate eligibility and 5-state diagnostics
        authenticateAs("ROLE_ADMIN");
        Set<UUID> eligibleIds = wikiCharacterAdminContract.findEligibleCharacterIds(requestedIds);
        assertThat(eligibleIds).containsExactly(eligibleId);

        Map<UUID, WikiCharacterAdminDiagnosticDTO> diagnostics =
                wikiCharacterAdminContract.findCharacterDiagnosticsByIds(requestedIds);
        assertThat(diagnostics.keySet()).containsExactly(eligibleId, draftId, archivedId, locationId, missingId);
        assertThat(diagnostics.get(eligibleId).state()).isEqualTo(WikiCharacterDiagnosticState.ELIGIBLE);
        assertThat(diagnostics.get(draftId).state()).isEqualTo(WikiCharacterDiagnosticState.DRAFT_CHARACTER);
        assertThat(diagnostics.get(archivedId).state()).isEqualTo(WikiCharacterDiagnosticState.ARCHIVED_CHARACTER);
        assertThat(diagnostics.get(locationId).state()).isEqualTo(WikiCharacterDiagnosticState.NON_CHARACTER);
        assertThat(diagnostics.get(missingId).state()).isEqualTo(WikiCharacterDiagnosticState.MISSING);

        // 4. Lifecycle transition reflected immediately in both public and Admin contracts
        jdbcTemplate.update(
                "UPDATE wiki_articles SET status = 'ARCHIVED', archived_by = '88888888-8888-8888-8888-888888888889', archived_at = CURRENT_TIMESTAMP(6), updated_by = '88888888-8888-8888-8888-888888888889', updated_at = CURRENT_TIMESTAMP(6), aggregate_version = aggregate_version + 1 WHERE id = ?",
                eligibleId.toString()
        );
        assertThat(wikiCharacterPublicContract.findPublishedCharactersByIds(List.of(eligibleId))).isEmpty();
        assertThat(wikiCharacterAdminContract.findEligibleCharacterIds(List.of(eligibleId))).isEmpty();
        assertThat(wikiCharacterAdminContract.findCharacterDiagnosticsByIds(List.of(eligibleId))
                .get(eligibleId).state()).isEqualTo(WikiCharacterDiagnosticState.ARCHIVED_CHARACTER);
    }
}
