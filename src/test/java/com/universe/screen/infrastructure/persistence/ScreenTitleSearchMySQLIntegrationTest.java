package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.SearchPublishedScreenTitlesUseCase;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchItemDTO;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real MySQL 8 integration and EXPLAIN verification suite for Screen public search (VER-01 / Issue #98).
 *
 * <p>Covers all 17 required scenarios on real MySQL {@code utf8mb4_0900_ai_ci} collation:
 * exact title, exact originalTitle, prefix title, prefix originalTitle, contains title,
 * contains originalTitle, tie-breaking ({@code publishedAt DESC, id ASC}), Vietnamese diacritics
 * &amp; {@code Đ/đ} folding, CJK originalTitle, case-insensitivity, SQL LIKE wildcard escaping
 * ({@code %}, {@code _}, {@code \}), DRAFT/ARCHIVED exclusion, zero leakage from synopsis/slug/entries,
 * blank/null queries, limit clamping, and real MySQL {@code EXPLAIN} audit.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@EntityScan(basePackages = {
        "com.universe.screen.infrastructure.persistence"
})
@EnableJpaRepositories(basePackages = {
        "com.universe.screen.infrastructure.persistence"
})
@Import({
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        SearchPublishedScreenTitlesUseCase.class
})
@DisplayName("VER-01: ScreenTitleSearch Real MySQL 8 Integration & EXPLAIN Suite (kiemlai_test)")
class ScreenTitleSearchMySQLIntegrationTest {

    @DynamicPropertySource
    static void registerValidatedMySqlProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ScreenTitleRepositoryPort titleRepository;

    @Autowired
    private ScreenEntryPersistenceAdapter entryRepository;

    @Autowired
    private SearchPublishedScreenTitlesUseCase searchUseCase;

    private final Set<UUID> ownedTitleIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<UUID> ownedEntryIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        try (java.sql.Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
        token = "srch" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @AfterEach
    void cleanUpTestOwnedFixtures() {
        for (UUID entryId : new ArrayList<>(ownedEntryIds)) {
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entryId.toString());
        }
        for (UUID titleId : new ArrayList<>(ownedTitleIds)) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }
        ownedEntryIds.clear();
        ownedTitleIds.clear();
    }

    private ScreenTitle seedTitle(
            String title,
            String originalTitle,
            String synopsis,
            ScreenStructure structure,
            ScreenPresentation presentation,
            Instant publishedAt,
            String targetStatus
    ) {
        UUID id = UUID.randomUUID();
        ownedTitleIds.add(id);
        ScreenTitle domain = ScreenTitle.createDraft(
                id,
                token + "-" + id.toString().substring(0, 8),
                title,
                originalTitle,
                synopsis,
                structure,
                presentation,
                null,
                null,
                publishedAt
        );
        if ("PUBLISHED".equals(targetStatus)) {
            domain.publish(publishedAt);
        } else if ("ARCHIVED".equals(targetStatus)) {
            domain.publish(publishedAt);
            domain.archive(publishedAt.plusSeconds(10));
        }
        return titleRepository.save(domain);
    }

    @Test
    @DisplayName("Scenarios 1-7: Six-tier deterministic ranking (exact/prefix/contains title & originalTitle) and tie-breaking (publishedAt DESC, id ASC)")
    void sixTierDeterministicRankingAndTieBreaking() {
        Instant base = Instant.parse("2026-12-10T01:00:00Z");

        ScreenTitle r6ContainsOrig = seedTitle("Alpha Six", "ZZ " + token + " end", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(60), "PUBLISHED");
        ScreenTitle r5ContainsTitle = seedTitle("ZZ " + token + " end", "Other", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(50), "PUBLISHED");
        ScreenTitle r4PrefixOrig = seedTitle("Alpha Four", token + " prefix orig", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(40), "PUBLISHED");
        ScreenTitle r3PrefixTitle = seedTitle(token + " prefix title", "Other", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(30), "PUBLISHED");
        ScreenTitle r2ExactOrig = seedTitle("Alpha Two", token, null, ScreenStructure.FEATURE, ScreenPresentation.LIVE_ACTION, base.plusSeconds(20), "PUBLISHED");
        ScreenTitle r1ExactTitle = seedTitle(token, "Other", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(10), "PUBLISHED");

        // Tie-breaking within same rank (prefix title): newer publishedAt comes first
        ScreenTitle r3PrefixTitleNewer = seedTitle(token + " newer prefix", "Other", null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, base.plusSeconds(90), "PUBLISHED");

        ScreenTitleSearchResultDTO result = searchUseCase.searchPublishedTitles(token, 20);
        assertThat(result.items()).extracting(ScreenTitleSearchItemDTO::id).containsExactly(
                r1ExactTitle.getId(),
                r2ExactOrig.getId(),
                r3PrefixTitleNewer.getId(),
                r3PrefixTitle.getId(),
                r4PrefixOrig.getId(),
                r5ContainsTitle.getId(),
                r6ContainsOrig.getId()
        );
    }

    @Test
    @DisplayName("Scenarios 8-11: Vietnamese diacritics + Đ/đ folding, CJK originalTitle, case-insensitivity, and SQL LIKE wildcard escaping")
    void vietnameseFoldingCjkCaseInsensitivityAndWildcardEscaping() {
        Instant now = Instant.parse("2026-12-10T02:00:00Z");
        ScreenTitle vnTitle = seedTitle(
                "Động Thiên Kiếm Lai " + token,
                "剑来洞天 " + token,
                null,
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                now,
                "PUBLISHED"
        );
        ScreenTitle literalWildcard = seedTitle(
                "100%_test\\path " + token,
                null,
                null,
                ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION,
                now,
                "PUBLISHED"
        );
        ScreenTitle decoyNoWildcard = seedTitle(
                "100XtestYpath " + token,
                null,
                null,
                ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION,
                now,
                "PUBLISHED"
        );

        // Vietnamese Đ/đ + diacritics + uppercase folding
        assertThat(searchUseCase.searchPublishedTitles("DONG THIEN KIEM LAI " + token, 10).items())
                .extracting(ScreenTitleSearchItemDTO::id)
                .containsExactly(vnTitle.getId());

        // CJK originalTitle search
        assertThat(searchUseCase.searchPublishedTitles("剑来洞天 " + token, 10).items())
                .extracting(ScreenTitleSearchItemDTO::id)
                .containsExactly(vnTitle.getId());

        // SQL LIKE wildcards (%, _, \) escaped literally — must NOT match decoyNoWildcard
        assertThat(searchUseCase.searchPublishedTitles("100%_test\\path " + token, 10).items())
                .extracting(ScreenTitleSearchItemDTO::id)
                .containsExactly(literalWildcard.getId())
                .doesNotContain(decoyNoWildcard.getId());
    }

    @Test
    @DisplayName("Scenarios 12-16: Excludes DRAFT/ARCHIVED, prevents synopsis/slug/entry leakage, handles blank/null & limit clamping")
    void exclusionPrivacyBlankAndLimitClamping() {
        Instant now = Instant.parse("2026-12-10T03:00:00Z");
        ScreenTitle published1 = seedTitle(token + " Live 1", null, "secret-synopsis-" + token, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now.plusSeconds(10), "PUBLISHED");
        ScreenTitle published2 = seedTitle(token + " Live 2", null, null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now.plusSeconds(20), "PUBLISHED");
        ScreenTitle draft = seedTitle(token + " Draft Hidden", null, null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now.plusSeconds(30), "DRAFT");
        ScreenTitle archived = seedTitle(token + " Archived Hidden", null, null, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now.plusSeconds(40), "ARCHIVED");
        ScreenTitle synopsisOnly = seedTitle("Unrelated Visible Name", null, "only-in-synopsis-" + token, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now.plusSeconds(50), "PUBLISHED");

        // Attach a published entry whose title contains a unique secret needle; Screen search must NOT leak entry titles
        UUID entryId = UUID.randomUUID();
        ownedEntryIds.add(entryId);
        ScreenEntry ep = ScreenEntry.createDraft(
                entryId, synopsisOnly.getId(), "ep-secret-" + token,
                ScreenEntryType.EPISODE, 1, "entry-only-needle-" + token, now
        );
        ep.publish(now);
        entryRepository.save(ep);

        // Only published1 and published2 match token; draft, archived, synopsisOnly excluded
        ScreenTitleSearchResultDTO full = searchUseCase.searchPublishedTitles(token, 10);
        assertThat(full.items()).extracting(ScreenTitleSearchItemDTO::id)
                .containsExactly(published2.getId(), published1.getId())
                .doesNotContain(draft.getId(), archived.getId(), synopsisOnly.getId());

        // Synopsis-only and entry-only needles return 0 results
        assertThat(searchUseCase.searchPublishedTitles("only-in-synopsis-" + token, 10).items()).isEmpty();
        assertThat(searchUseCase.searchPublishedTitles("entry-only-needle-" + token, 10).items()).isEmpty();

        // Blank / null returns empty
        assertThat(searchUseCase.searchPublishedTitles(null, 10).items()).isEmpty();
        assertThat(searchUseCase.searchPublishedTitles("   ", 10).items()).isEmpty();

        // Limit clamping (exact limit = 1, <= 0 defaults safely, > max clamps safely)
        assertThat(searchUseCase.searchPublishedTitles(token, 1).items()).hasSize(1);
        assertThat(searchUseCase.searchPublishedTitles(token, 0).items()).hasSize(2);
        assertThat(searchUseCase.searchPublishedTitles(token, 999).items()).hasSize(2);
    }

    @Test
    @DisplayName("Scenario 17: Real MySQL EXPLAIN audits the exact production search query (status filter, 6-tier CASE ranking, publishedAt/id tie-break, LIMIT)")
    void realMySqlExplainAuditOnPublishedSearchQuery() {
        List<Map<String, Object>> plan = jdbcTemplate.queryForList("""
                EXPLAIN
                SELECT t.id, t.title, t.original_title, t.slug, t.published_at
                FROM screen_titles t
                WHERE t.status = 'PUBLISHED'
                  AND (
                    LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd')) LIKE LOWER(CONCAT('%', ?, '%')) ESCAPE '\\\\'
                    OR (
                      t.original_title IS NOT NULL
                      AND LOWER(REPLACE(REPLACE(t.original_title, 'Đ', 'd'), 'đ', 'd')) LIKE LOWER(CONCAT('%', ?, '%')) ESCAPE '\\\\'
                    )
                  )
                ORDER BY
                  CASE
                    WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd')) = LOWER(?) THEN 1
                    WHEN t.original_title IS NOT NULL
                         AND LOWER(REPLACE(REPLACE(t.original_title, 'Đ', 'd'), 'đ', 'd')) = LOWER(?) THEN 2
                    WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd')) LIKE LOWER(CONCAT(?, '%')) ESCAPE '\\\\' THEN 3
                    WHEN t.original_title IS NOT NULL
                         AND LOWER(REPLACE(REPLACE(t.original_title, 'Đ', 'd'), 'đ', 'd')) LIKE LOWER(CONCAT(?, '%')) ESCAPE '\\\\' THEN 4
                    WHEN LOWER(REPLACE(REPLACE(t.title, 'Đ', 'd'), 'đ', 'd')) LIKE LOWER(CONCAT('%', ?, '%')) ESCAPE '\\\\' THEN 5
                    ELSE 6
                  END ASC,
                  t.published_at DESC,
                  t.id ASC
                LIMIT 20
                """, token, token, token, token, token, token, token);

        assertThat(plan).hasSize(1);
        Map<String, Object> row = plan.get(0);
        assertThat(String.valueOf(row.get("table"))).isEqualTo("t");
        assertThat(String.valueOf(row.get("possible_keys"))).contains("idx_screen_titles_status");
        assertThat(row.get("type")).isNotNull();
        assertThat(row.get("rows")).isNotNull();
        assertThat(row.get("filtered")).isNotNull();
        // Record full plan row in stdout for owner/reviewer EXPLAIN evidence inspection
        System.out.println("[EXPLAIN_PRODUCTION_SCREEN_SEARCH] " + row);
    }
}
