package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.commands.UpdateScreenEntryCommand;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterSelectionException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException.ConflictReason;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.application.usecase.ArchiveScreenEntryUseCase;
import com.universe.screen.application.usecase.GetAdminScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.ScreenEntryCharacterReplacementTxExecutor;
import com.universe.screen.application.usecase.ScreenEntryCharacterSnapshotReader;
import com.universe.screen.application.usecase.SearchScreenAdminWikiCharactersUseCase;
import com.universe.screen.application.usecase.UpdateScreenEntryUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.infrastructure.security.SpringSecurityScreenAdminAuthorizationAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterAdminAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.id.UuidGeneratorAdapter;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import com.universe.wiki.application.article.query.character.WikiCharacterAdminQueryService;
import com.universe.wiki.application.article.query.character.WikiCharacterPublicQueryService;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.infrastructure.persistence.article.WikiArticleQueryAdapter;
import com.universe.wiki.infrastructure.security.SpringSecurityWikiAdminAuthorizationAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 45, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryCharacterPersistenceAdapter.class,
        SpringSecurityScreenAdminAuthorizationAdapter.class,
        ScreenWikiCharacterPublicAdapter.class,
        ScreenWikiCharacterAdminAdapter.class,
        ScreenEntryCharacterSnapshotReader.class,
        ScreenEntryCharacterReplacementTxExecutor.class,
        SearchScreenAdminWikiCharactersUseCase.class,
        GetAdminScreenEntryCharactersUseCase.class,
        ReplaceScreenEntryCharactersUseCase.class,
        UpdateScreenEntryUseCase.class,
        ArchiveScreenEntryUseCase.class,
        WikiArticleQueryAdapter.class,
        ArticleTypePathMapper.class,
        SpringSecurityWikiAdminAuthorizationAdapter.class,
        WikiCharacterPublicQueryService.class,
        WikiCharacterAdminQueryService.class,
        UuidGeneratorAdapter.class,
        ScreenEntryCharacterReplacementMySQLIntegrationTest.TestSupportConfig.class
})
@DisplayName("ScreenEntryCharacter Real MySQL Integration, Concurrency & K1A Wiki Contract Tests")
class ScreenEntryCharacterReplacementMySQLIntegrationTest {

    private static final String WIKI_TEST_USER_ID = "88888888-8888-8888-8888-888888888891";
    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");
    private static final Instant T2 = Instant.parse("2026-12-13T10:10:00Z");

    @TestConfiguration
    static class TestSupportConfig {

        @Bean
        MutableTestClock clockPort() {
            return new MutableTestClock(T1);
        }

        @Bean
        InterleavingHooks interleavingHooks() {
            return new InterleavingHooks();
        }

        @Bean(name = "instrumentedSnapshotReader", autowireCandidate = false)
        ScreenEntryCharacterSnapshotReader instrumentedSnapshotReader(
                ScreenTitleRepositoryPort titleRepository,
                ScreenEntryRepositoryPort entryRepository,
                ScreenEntryCharacterRepositoryPort characterRepository,
                InterleavingHooks hooks
        ) {
            ScreenEntryCharacterRepositoryPort delegatingCharacterRepository = new ScreenEntryCharacterRepositoryPort() {
                @Override
                public ScreenEntryCharacter save(ScreenEntryCharacter character) {
                    return characterRepository.save(character);
                }

                @Override
                public List<ScreenEntryCharacter> saveAll(Collection<ScreenEntryCharacter> characters) {
                    return characterRepository.saveAll(characters);
                }

                @Override
                public Optional<ScreenEntryCharacter> findById(UUID id) {
                    return characterRepository.findById(id);
                }

                @Override
                public List<ScreenEntryCharacter> findByScreenEntryId(UUID screenEntryId) {
                    return characterRepository.findByScreenEntryId(screenEntryId);
                }

                @Override
                public List<ScreenEntryCharacter> findByScreenEntryIdForUpdate(UUID screenEntryId) {
                    return characterRepository.findByScreenEntryIdForUpdate(screenEntryId);
                }

                @Override
                public List<ScreenEntryCharacter> findByScreenEntryIdIn(Collection<UUID> screenEntryIds) {
                    return characterRepository.findByScreenEntryIdIn(screenEntryIds);
                }

                @Override
                public int deleteByScreenEntryIdAndIds(UUID screenEntryId, Collection<UUID> associationIds) {
                    return characterRepository.deleteByScreenEntryIdAndIds(screenEntryId, associationIds);
                }

                @Override
                public Optional<Long> findCharacterRevision(UUID screenEntryId) {
                    Optional<Long> revision = characterRepository.findCharacterRevision(screenEntryId);
                    Runnable hook = hooks.afterFindCharacterRevision.get();
                    if (hook != null) {
                        hook.run();
                    }
                    return revision;
                }

                @Override
                public Optional<Long> findCharacterRevisionForUpdate(UUID screenEntryId) {
                    return characterRepository.findCharacterRevisionForUpdate(screenEntryId);
                }

                @Override
                public boolean advanceCharacterRevision(UUID screenEntryId, long expectedRevision) {
                    return characterRepository.advanceCharacterRevision(screenEntryId, expectedRevision);
                }
            };
            return new ScreenEntryCharacterSnapshotReader(titleRepository, entryRepository, delegatingCharacterRepository);
        }

        @Bean(name = "instrumentedGetAdminUseCase", autowireCandidate = false)
        GetAdminScreenEntryCharactersUseCase instrumentedGetAdminUseCase(
                ScreenAdminAuthorizationPort adminAuthorizationPort,
                ScreenTitleRepositoryPort titleRepository,
                ScreenEntryRepositoryPort entryRepository,
                ScreenEntryCharacterRepositoryPort characterRepository,
                ScreenWikiCharacterAdminPort wikiAdminPort,
                ScreenWikiCharacterPublicPort wikiPublicPort,
                InterleavingHooks hooks
        ) {
            ScreenWikiCharacterAdminPort observingAdminPort = new ScreenWikiCharacterAdminPort() {
                @Override
                public Set<UUID> findEligibleCharacterIds(Collection<UUID> wikiArticleIds) {
                    return wikiAdminPort.findEligibleCharacterIds(wikiArticleIds);
                }

                @Override
                public Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(
                        Collection<UUID> wikiArticleIds
                ) {
                    hooks.txActiveDuringDiagnostics.set(TransactionSynchronizationManager.isActualTransactionActive());
                    return wikiAdminPort.findCharacterDiagnosticsByIds(wikiArticleIds);
                }
            };
            ScreenWikiCharacterPublicPort observingPublicPort = new ScreenWikiCharacterPublicPort() {
                @Override
                public ScreenWikiCharacterSearchResultDTO searchPublishedCharacters(String query, int limit) {
                    return wikiPublicPort.searchPublishedCharacters(query, limit);
                }

                @Override
                public Map<UUID, ScreenPublicWikiCharacterSummaryDTO> findPublishedCharactersByIds(
                        Collection<UUID> wikiArticleIds
                ) {
                    hooks.txActiveDuringPublicSummary.set(TransactionSynchronizationManager.isActualTransactionActive());
                    return wikiPublicPort.findPublishedCharactersByIds(wikiArticleIds);
                }
            };
            return new GetAdminScreenEntryCharactersUseCase(
                    adminAuthorizationPort,
                    instrumentedSnapshotReader(titleRepository, entryRepository, characterRepository, hooks),
                    observingAdminPort,
                    observingPublicPort
            );
        }

        @Bean(name = "instrumentedReplaceUseCase", autowireCandidate = false)
        ReplaceScreenEntryCharactersUseCase instrumentedReplaceUseCase(
                ScreenAdminAuthorizationPort adminAuthorizationPort,
                ScreenEntryCharacterSnapshotReader snapshotReader,
                ScreenWikiCharacterAdminPort wikiAdminPort,
                ScreenEntryCharacterReplacementTxExecutor replacementTxExecutor,
                InterleavingHooks hooks
        ) {
            ScreenWikiCharacterAdminPort pausingAdminPort = new ScreenWikiCharacterAdminPort() {
                @Override
                public Set<UUID> findEligibleCharacterIds(Collection<UUID> wikiArticleIds) {
                    Set<UUID> eligible = wikiAdminPort.findEligibleCharacterIds(wikiArticleIds);
                    Runnable hook = hooks.afterValidateEligible.get();
                    if (hook != null) {
                        hook.run();
                    }
                    return eligible;
                }

                @Override
                public Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> findCharacterDiagnosticsByIds(
                        Collection<UUID> wikiArticleIds
                ) {
                    return wikiAdminPort.findCharacterDiagnosticsByIds(wikiArticleIds);
                }
            };
            return new ReplaceScreenEntryCharactersUseCase(
                    adminAuthorizationPort,
                    snapshotReader,
                    pausingAdminPort,
                    replacementTxExecutor
            );
        }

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
                    Map<UUID, String> urls = new LinkedHashMap<>();
                    for (UUID id : assetIds) {
                        if (id != null) {
                            urls.put(id, "https://cdn.kiemlai.test/w" + targetWidth + "_" + id + ".webp");
                        }
                    }
                    return urls;
                }

                @Override
                public Optional<String> resolvePublicCoverUrl(UUID assetId, Integer targetWidth, boolean fallbackToSource) {
                    return Optional.ofNullable(assetId)
                            .map(id -> "https://cdn.kiemlai.test/w" + targetWidth + "_" + id + ".webp");
                }
            };
        }

        @Bean
        ScreenMediaVisibilityPort screenMediaVisibilityPort() {
            return new ScreenMediaVisibilityPort() {
                @Override
                public void lockAndValidateActiveVideoAsset(UUID videoMediaAssetId) {
                }

                @Override
                public com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID videoMediaAssetId) {
                    return null;
                }

                @Override
                public void validateVideoProvenance(UUID videoMediaAssetId, UUID screenEntryId) {
                }

                @Override
                public void makeVideoPublic(UUID videoMediaAssetId, UUID screenEntryId) {
                }

                @Override
                public void makeVideoPrivate(UUID videoMediaAssetId, UUID screenEntryId) {
                }
            };
        }
    }

    static class InterleavingHooks {
        final AtomicReference<Runnable> afterValidateEligible = new AtomicReference<>();
        final AtomicReference<Runnable> afterFindCharacterRevision = new AtomicReference<>();
        final AtomicReference<Boolean> txActiveDuringDiagnostics = new AtomicReference<>();
        final AtomicReference<Boolean> txActiveDuringPublicSummary = new AtomicReference<>();

        void reset() {
            afterValidateEligible.set(null);
            afterFindCharacterRevision.set(null);
            txActiveDuringDiagnostics.set(null);
            txActiveDuringPublicSummary.set(null);
        }
    }

    static class MutableTestClock implements ClockPort {
        private final AtomicReference<Instant> current;

        MutableTestClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        @Override
        public Instant now() {
            return current.get();
        }
    }

    @DynamicPropertySource
    static void configureDatabaseProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private ScreenTitleRepositoryPort titleRepository;
    @Autowired
    private ScreenEntryRepositoryPort entryRepository;
    @Autowired
    private ScreenEntryCharacterRepositoryPort characterRepository;
    @Autowired
    private SearchScreenAdminWikiCharactersUseCase searchUseCase;
    @Autowired
    private GetAdminScreenEntryCharactersUseCase getAdminCharactersUseCase;
    @Autowired
    private ReplaceScreenEntryCharactersUseCase replaceUseCase;
    @Autowired
    private UpdateScreenEntryUseCase updateEntryUseCase;
    @Autowired
    private ArchiveScreenEntryUseCase archiveEntryUseCase;
    @Autowired
    private MutableTestClock clock;
    @Autowired
    private IdGeneratorPort idGeneratorPort;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private InterleavingHooks interleavingHooks;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID titleId;
    private UUID entry1Id;
    private UUID entry2Id;
    private UUID wikiCharA;
    private UUID wikiCharB;
    private UUID wikiCharC;
    private UUID wikiCharDraft;
    private UUID wikiCharArchived;
    private UUID wikiLocationPublished;
    private UUID coverA;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        interleavingHooks.reset();
        clock.set(T1);
        titleId = UUID.randomUUID();
        entry1Id = UUID.randomUUID();
        entry2Id = UUID.randomUUID();
        wikiCharA = UUID.randomUUID();
        wikiCharB = UUID.randomUUID();
        wikiCharC = UUID.randomUUID();
        wikiCharDraft = UUID.randomUUID();
        wikiCharArchived = UUID.randomUUID();
        wikiLocationPublished = UUID.randomUUID();
        coverA = UUID.randomUUID();

        cleanWikiTestData();
        seedScreenFixture();
        seedWikiFixture();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        interleavingHooks.reset();
        jdbcTemplate.update("DELETE FROM screen_entries WHERE title_id = ?", titleId.toString());
        jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        cleanWikiTestData();
    }

    private void seedScreenFixture() {
        titleRepository.save(ScreenTitle.createDraft(
                titleId,
                "k1c-title-" + titleId.toString().substring(0, 8),
                "Kiếm Lai K1C",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                T0
        ));
        entryRepository.save(ScreenEntry.createDraft(
                entry1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0
        ));
        entryRepository.save(ScreenEntry.createDraft(
                entry2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", T0
        ));
    }

    private void seedWikiFixture() {
        String suffix = titleId.toString().substring(0, 8);
        seedWikiArticle(wikiCharA, "Trần Bình An K1C", "tran-binh-an-" + suffix, "CHARACTER", "PUBLISHED", coverA);
        seedWikiAlias(UUID.randomUUID(), wikiCharA, "Tiểu Bình An K1C", "tiểu bình an k1c");
        seedWikiArticle(wikiCharB, "Ninh Diêu K1C", "ninh-dieu-" + suffix, "CHARACTER", "PUBLISHED", null);
        seedWikiArticle(wikiCharC, "Tề Tĩnh Xuân K1C", "te-tinh-xuan-" + suffix, "CHARACTER", "PUBLISHED", null);
        seedWikiArticle(wikiCharDraft, "Nhân Vật Nháp K1C", "nv-nhap-" + suffix, "CHARACTER", "DRAFT", null);
        seedWikiArticle(wikiCharArchived, "Nhân Vật Lưu Trữ K1C", "nv-luu-tru-" + suffix, "CHARACTER", "ARCHIVED", null);
        seedWikiArticle(wikiLocationPublished, "Ly Châu Động Thiên K1C", "ly-chau-" + suffix, "LOCATION", "PUBLISHED", null);
    }

    private void seedWikiArticle(UUID id, String title, String slug, String type, String status, UUID coverId) {
        jdbcTemplate.update("""
                INSERT INTO wiki_articles (
                    id, title, slug, article_type, summary, content, status,
                    cover_media_asset_id, cover_position_x, cover_position_y,
                    created_by, updated_by, published_by, archived_by,
                    aggregate_version, persistence_version,
                    created_at, updated_at, published_at, archived_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 45, 30, ?, ?, ?, ?, 1, 0, ?, ?, ?, ?)
                """,
                id.toString(),
                title,
                slug,
                type,
                "Tóm tắt " + title,
                "Nội dung " + title,
                status,
                coverId != null ? coverId.toString() : null,
                WIKI_TEST_USER_ID,
                WIKI_TEST_USER_ID,
                "PUBLISHED".equals(status) ? WIKI_TEST_USER_ID : null,
                "ARCHIVED".equals(status) ? WIKI_TEST_USER_ID : null,
                Timestamp.from(T0),
                Timestamp.from(T0),
                "PUBLISHED".equals(status) ? Timestamp.from(T0) : null,
                "ARCHIVED".equals(status) ? Timestamp.from(T0) : null
        );
    }

    private void seedWikiAlias(UUID id, UUID articleId, String alias, String normalizedAlias) {
        jdbcTemplate.update("""
                INSERT INTO wiki_article_aliases (id, article_id, alias, normalized_alias, created_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                id.toString(), articleId.toString(), alias, normalizedAlias, Timestamp.from(T0));
    }

    private void cleanWikiTestData() {
        jdbcTemplate.update(
                "DELETE FROM wiki_article_aliases WHERE article_id IN (SELECT id FROM wiki_articles WHERE created_by = ?)",
                WIKI_TEST_USER_ID
        );
        jdbcTemplate.update("DELETE FROM wiki_articles WHERE created_by = ?", WIKI_TEST_USER_ID);
    }

    private static void authenticateAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "k1c-tester@kiemlai.local",
                        "N/A",
                        AuthorityUtils.createAuthorityList(role)
                )
        );
    }

    @Test
    @DisplayName("MYSQL-01, MYSQL-04 & Real K1A Wiki DB: Full CRUD lifecycle, minimal diff, no-op, durable empty-list revision, live Wiki drift diagnostics, and auth")
    void shouldExecuteFullLifecycleWithRealWikiContractsAndAuth() {
        // Unauthenticated & ROLE_USER fail closed across all 3 use cases
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        assertThatThrownBy(() -> searchUseCase.execute("Bình An")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> getAdminCharactersUseCase.execute(titleId, entry1Id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, token0, List.of(wikiCharA))
        )).isInstanceOf(AccessDeniedException.class);

        authenticateAs("ROLE_USER");
        assertThatThrownBy(() -> searchUseCase.execute("Bình An")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> getAdminCharactersUseCase.execute(titleId, entry1Id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, token0, List.of(wikiCharA))
        )).isInstanceOf(AccessDeniedException.class);

        authenticateAs("ROLE_ADMIN");

        // Search returns only PUBLISHED CHARACTER (including alias match)
        ScreenWikiCharacterSearchResultDTO searchResult = searchUseCase.execute("Tiểu Bình An K1C");
        assertThat(searchResult.items()).hasSize(1);
        assertThat(searchResult.items().get(0).character().wikiArticleId()).isEqualTo(wikiCharA);
        assertThat(searchResult.items().get(0).character().displayCoverImageUrl()).contains(coverA.toString());

        // Reject newly added DRAFT, ARCHIVED, NON_CHARACTER, MISSING against real K1A Wiki DB
        UUID missingWikiId = UUID.randomUUID();
        assertThatThrownBy(() -> replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, token0, List.of(wikiCharA, wikiCharDraft, wikiCharArchived, wikiLocationPublished, missingWikiId)
        )))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class)
                .satisfies(ex -> assertThat(((InvalidScreenEntryCharacterSelectionException) ex).getInvalidWikiArticleIds())
                        .containsExactlyInAnyOrder(wikiCharDraft, wikiCharArchived, wikiLocationPublished, missingWikiId));
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(0L);
        assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();

        // Attach [A, B] -> rev 0 -> 1
        clock.set(T1);
        ReplaceScreenEntryCharactersResultDTO attach1 = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, token0, List.of(wikiCharA, wikiCharB)
        ));
        assertThat(attach1.mutated()).isTrue();
        assertThat(attach1.characterRevision()).isEqualTo(1L);
        UUID assocAId = attach1.items().get(0).associationId();
        UUID assocBId = attach1.items().get(1).associationId();

        // Logical no-op [A, B] -> mutated=false, rev stays 1
        clock.set(T2);
        ReplaceScreenEntryCharactersResultDTO noOp = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, attach1.stateToken(), List.of(wikiCharA, wikiCharB)
        ));
        assertThat(noOp.mutated()).isFalse();
        assertThat(noOp.characterRevision()).isEqualTo(1L);

        // Keep A at 0 (untouched updatedAt=T1), replace B with C at 1 -> rev 1 -> 2
        ReplaceScreenEntryCharactersResultDTO keepAAddC = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, attach1.stateToken(), List.of(wikiCharA, wikiCharC)
        ));
        assertThat(keepAAddC.mutated()).isTrue();
        assertThat(keepAAddC.characterRevision()).isEqualTo(2L);
        assertThat(keepAAddC.items().get(0).associationId()).isEqualTo(assocAId);
        assertThat(keepAAddC.items().get(0).createdAt()).isEqualTo(T1);
        assertThat(keepAAddC.items().get(0).updatedAt()).isEqualTo(T1);
        assertThat(keepAAddC.items().get(1).wikiArticleId()).isEqualTo(wikiCharC);
        assertThat(keepAAddC.items().get(1).createdAt()).isEqualTo(T2);

        // Reorder [C, A] -> preserves both IDs and createdAt, advances rev 2 -> 3
        ReplaceScreenEntryCharactersResultDTO reordered = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, keepAAddC.stateToken(), List.of(wikiCharC, wikiCharA)
        ));
        assertThat(reordered.characterRevision()).isEqualTo(3L);
        assertThat(reordered.items().get(1).associationId()).isEqualTo(assocAId);
        assertThat(reordered.items().get(1).createdAt()).isEqualTo(T1);
        assertThat(reordered.items().get(1).updatedAt()).isEqualTo(T2);

        // Simulate live Wiki lifecycle drift: transition C to DRAFT in DB, and inspect Admin diagnostics
        jdbcTemplate.update(
                "UPDATE wiki_articles SET status = 'DRAFT', published_by = NULL, published_at = NULL WHERE id = ?",
                wikiCharC.toString()
        );
        AdminScreenEntryCharacterListDTO adminList = getAdminCharactersUseCase.execute(titleId, entry1Id);
        assertThat(adminList.characterRevision()).isEqualTo(3L);
        assertThat(adminList.staleCount()).isEqualTo(1);
        assertThat(adminList.items().get(0).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER);
        assertThat(adminList.items().get(0).displayCoverImageUrl()).isNull();
        assertThat(adminList.items().get(1).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.ELIGIBLE);
        assertThat(adminList.items().get(1).displayCoverImageUrl()).contains(coverA.toString());

        // Retained stale DRAFT character can still be reordered or removed without failing validation!
        ReplaceScreenEntryCharactersResultDTO cleared = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, adminList.stateToken(), List.of()
        ));
        assertThat(cleared.mutated()).isTrue();
        assertThat(cleared.items()).isEmpty();
        assertThat(cleared.characterRevision()).isEqualTo(4L);

        // MYSQL-04: Empty list retains durable revision=4; stale token rev=3 is rejected!
        assertThatThrownBy(() -> replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, adminList.stateToken(), List.of(wikiCharA)
        )))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.STALE_STATE_TOKEN));
        assertThat(assocBId).isNotNull();
    }

    @Test
    @DisplayName("MYSQL-02A: Simultaneous two-thread barrier race on same entry produces 1 winner and 1 STALE_STATE_TOKEN")
    void shouldSerializeConcurrentWritersWithExactlyOneWinnerAndOneConflict() throws Exception {
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<ReplaceScreenEntryCharactersResultDTO> winners = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        Runnable task1 = () -> {
            authenticateAs("ROLE_ADMIN");
            try {
                ready.countDown();
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                winners.add(replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                        titleId, entry1Id, token0, List.of(wikiCharA, wikiCharB)
                )));
            } catch (Throwable ex) {
                errors.add(ex);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };

        Runnable task2 = () -> {
            authenticateAs("ROLE_ADMIN");
            try {
                ready.countDown();
                assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
                winners.add(replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                        titleId, entry1Id, token0, List.of(wikiCharC)
                )));
            } catch (Throwable ex) {
                errors.add(ex);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };

        Thread t1 = new Thread(task1, "k1c-race-1");
        Thread t2 = new Thread(task2, "k1c-race-2");
        t1.start();
        t2.start();
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        t1.join(10000);
        t2.join(10000);

        assertThat(t1.isAlive()).isFalse();
        assertThat(t2.isAlive()).isFalse();
        assertThat(winners).hasSize(1);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).isInstanceOf(ScreenEntryCharacterConflictException.class);
        assertThat(((ScreenEntryCharacterConflictException) errors.get(0)).getReason())
                .isEqualTo(ConflictReason.STALE_STATE_TOKEN);

        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(1L);
        List<ScreenEntryCharacter> persisted = characterRepository.findByScreenEntryId(entry1Id);
        List<UUID> winnerWikiIds = winners.get(0).items().stream()
                .map(i -> i.wikiArticleId())
                .toList();
        assertThat(persisted).extracting(ScreenEntryCharacter::getWikiArticleId)
                .containsExactlyElementsOf(winnerWikiIds);
    }

    @Test
    @DisplayName("MYSQL-03, MYSQL-05A & MYSQL-06: ABA rejection, sequential save-before-archive & post-archive rejection, and unrelated ScreenEntry update preservation")
    void shouldEnforceAbaArchiveProtectionAndUnrelatedUpdatePreservation() {
        authenticateAs("ROLE_ADMIN");

        // 0 -> 1: [A]
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        ReplaceScreenEntryCharactersResultDTO r1 = replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, token0, List.of(wikiCharA))
        );
        // 1 -> 2: [B]
        ReplaceScreenEntryCharactersResultDTO r2 = replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, r1.stateToken(), List.of(wikiCharB))
        );
        // 2 -> 3: [A] (ABA!)
        ReplaceScreenEntryCharactersResultDTO r3 = replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, r2.stateToken(), List.of(wikiCharA))
        );

        // MYSQL-03: Stale session holding r1 token (rev 1, when list was also [A]) MUST be rejected!
        assertThatThrownBy(() -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, r1.stateToken(), List.of(wikiCharA, wikiCharC))
        ))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.STALE_STATE_TOKEN));

        // MYSQL-06: Unrelated UpdateScreenEntryUseCase preserves character rows and character_revision=3
        updateEntryUseCase.execute(new UpdateScreenEntryCommand(
                titleId, entry1Id, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1 (Cập nhật)", "Mô tả mới", 1400L
        ));
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(3L);
        assertThat(characterRepository.findByScreenEntryId(entry1Id))
                .extracting(ScreenEntryCharacter::getWikiArticleId)
                .containsExactly(wikiCharA);

        // MYSQL-05: Archiving entry retains character rows and rejects subsequent character replacement
        archiveEntryUseCase.execute(titleId, entry1Id);
        assertThat(characterRepository.findByScreenEntryId(entry1Id))
                .extracting(ScreenEntryCharacter::getWikiArticleId)
                .containsExactly(wikiCharA);

        assertThatThrownBy(() -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, r3.stateToken(), List.of(wikiCharA, wikiCharB))
        ))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.ENTRY_ARCHIVED));
    }

    @Test
    @DisplayName("MYSQL-07 & MYSQL-08: Real Phase B atomic rollback after DELETE+saveAll, ambient tx rejection, and post-lock saveAll fresh-tx visibility")
    void shouldRollBackPhaseBAtomicallyAndRejectAmbientTransaction() {
        authenticateAs("ROLE_ADMIN");

        // Seed [A, B] at rev 1
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        ReplaceScreenEntryCharactersResultDTO seeded = replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, token0, List.of(wikiCharA, wikiCharB))
        );
        UUID originalAssocA = seeded.items().get(0).associationId();
        UUID originalAssocB = seeded.items().get(1).associationId();

        // MYSQL-08: Real Spring Propagation.NEVER proxy rejects ambient READ_COMMITTED and REPEATABLE_READ tx
        TransactionTemplate ambientReadCommitted = new TransactionTemplate(transactionManager);
        ambientReadCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> ambientReadCommitted.executeWithoutResult(status -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, seeded.stateToken(), List.of(wikiCharB))
        ))).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate ambientRepeatableRead = new TransactionTemplate(transactionManager);
        ambientRepeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> ambientRepeatableRead.executeWithoutResult(status -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, seeded.stateToken(), List.of(wikiCharB))
        ))).isInstanceOf(IllegalTransactionStateException.class);

        // MYSQL-08: Fresh Phase B REQUIRES_NEW persistence context reorders [A, B] -> [B, A] cleanly via saveAll without stale snapshot
        clock.set(T2);
        ReplaceScreenEntryCharactersResultDTO reordered = replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, seeded.stateToken(), List.of(wikiCharB, wikiCharA))
        );
        assertThat(reordered.characterRevision()).isEqualTo(2L);
        assertThat(reordered.items()).extracting(i -> i.associationId()).containsExactly(originalAssocB, originalAssocA);
        assertThat(reordered.items()).extracting(i -> i.createdAt()).containsExactly(T1, T1);
        assertThat(reordered.items()).extracting(i -> i.updatedAt()).containsExactly(T2, T2);

        // MYSQL-07: Trigger real failure AFTER deleteByScreenEntryIdAndIds + saveAllAndFlush by setting rev = Long.MAX_VALUE
        jdbcTemplate.update(
                "UPDATE screen_entries SET character_revision = ? WHERE id = ?",
                Long.MAX_VALUE,
                entry1Id.toString()
        );
        String tokenMax = ScreenEntryCharacterStateToken.encode(entry1Id, Long.MAX_VALUE);

        assertThatThrownBy(() -> replaceUseCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entry1Id, tokenMax, List.of(wikiCharC))
        )).isInstanceOf(IllegalStateException.class);

        // Verify complete atomic rollback: original rows [B, A] intact with original IDs, [C] not persisted, revision unchanged
        List<ScreenEntryCharacter> afterRollback = characterRepository.findByScreenEntryId(entry1Id);
        assertThat(afterRollback).hasSize(2);
        assertThat(afterRollback).extracting(ScreenEntryCharacter::getId).containsExactly(originalAssocB, originalAssocA);
        assertThat(afterRollback).extracting(ScreenEntryCharacter::getWikiArticleId).containsExactly(wikiCharB, wikiCharA);
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(Long.MAX_VALUE);
        assertThat(idGeneratorPort.generate()).isNotNull();
    }

    @Test
    @DisplayName("MYSQL-02B (FIX-02): Deterministic prepared Command A paused after Phase A Wiki validation is rejected in Phase B when Command B commits first")
    void shouldRejectPreparedCommandWhenCompetingCommitWinsBeforePhaseB() throws Exception {
        ReplaceScreenEntryCharactersUseCase instrumentedReplace = applicationContext.getBean(
                "instrumentedReplaceUseCase",
                ReplaceScreenEntryCharactersUseCase.class
        );
        assertThat(AopUtils.isAopProxy(instrumentedReplace)).isTrue();

        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        CountDownLatch commandAPrepared = new CountDownLatch(1);
        CountDownLatch commandBCommitted = new CountDownLatch(1);
        AtomicReference<Throwable> commandAError = new AtomicReference<>();
        AtomicReference<ReplaceScreenEntryCharactersResultDTO> commandAResult = new AtomicReference<>();

        interleavingHooks.afterValidateEligible.set(() -> {
            commandAPrepared.countDown();
            try {
                if (!commandBCommitted.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for Command B commit");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(ex);
            }
        });

        Thread threadA = new Thread(() -> {
            authenticateAs("ROLE_ADMIN");
            try {
                commandAResult.set(instrumentedReplace.execute(new ReplaceScreenEntryCharactersCommand(
                        titleId, entry1Id, token0, List.of(wikiCharA, wikiCharC)
                )));
            } catch (Throwable ex) {
                commandAError.set(ex);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }, "k1c-fix02-cmd-a");

        threadA.start();
        ReplaceScreenEntryCharactersResultDTO commandBResult;
        try {
            assertThat(commandAPrepared.await(10, TimeUnit.SECONDS))
                    .as("Command A must complete Phase A snapshot and real Wiki validation before pause")
                    .isTrue();

            // Command B commits replacement [] -> [B] using the same original token0 (rev 0 -> 1)
            authenticateAs("ROLE_ADMIN");
            commandBResult = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                    titleId, entry1Id, token0, List.of(wikiCharB)
            ));
            assertThat(commandBResult.mutated()).isTrue();
            assertThat(commandBResult.characterRevision()).isEqualTo(1L);
        } finally {
            commandBCommitted.countDown();
        }

        threadA.join(10000);
        assertThat(threadA.isAlive()).isFalse();
        assertThat(commandAResult.get()).isNull();
        assertThat(commandAError.get()).isInstanceOf(ScreenEntryCharacterConflictException.class);
        ScreenEntryCharacterConflictException conflict = (ScreenEntryCharacterConflictException) commandAError.get();
        assertThat(conflict.getReason()).isEqualTo(ConflictReason.STALE_STATE_TOKEN);
        assertThat(conflict.getExpectedRevision()).isEqualTo(0L);
        assertThat(conflict.getActualRevision()).isEqualTo(1L);

        // Verify final persisted DB state matches Command B strictly with zero partial writes from Command A
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(1L);
        List<ScreenEntryCharacter> persisted = characterRepository.findByScreenEntryId(entry1Id);
        assertThat(persisted).hasSize(1);
        assertThat(persisted.get(0).getId()).isEqualTo(commandBResult.items().get(0).associationId());
        assertThat(persisted.get(0).getWikiArticleId()).isEqualTo(wikiCharB);
    }

    @Test
    @DisplayName("MYSQL-05B (FIX-03): Deterministic archive-versus-save interleaving rejects prepared replacement in Phase B while preserving existing rows and revision")
    void shouldRejectPreparedReplacementWhenEntryArchivedBeforePhaseB() throws Exception {
        ReplaceScreenEntryCharactersUseCase instrumentedReplace = applicationContext.getBean(
                "instrumentedReplaceUseCase",
                ReplaceScreenEntryCharactersUseCase.class
        );
        assertThat(AopUtils.isAopProxy(instrumentedReplace)).isTrue();

        // Seed [A] at rev 1 on editable DRAFT entry
        authenticateAs("ROLE_ADMIN");
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        ReplaceScreenEntryCharactersResultDTO seeded = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, token0, List.of(wikiCharA)
        ));
        UUID originalAssocA = seeded.items().get(0).associationId();
        Instant originalCreatedAt = seeded.items().get(0).createdAt();
        Instant originalUpdatedAt = seeded.items().get(0).updatedAt();

        CountDownLatch commandAPrepared = new CountDownLatch(1);
        CountDownLatch archiveCommitted = new CountDownLatch(1);
        AtomicReference<Throwable> commandAError = new AtomicReference<>();
        AtomicReference<ReplaceScreenEntryCharactersResultDTO> commandAResult = new AtomicReference<>();

        interleavingHooks.afterValidateEligible.set(() -> {
            commandAPrepared.countDown();
            try {
                if (!archiveCommitted.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for ArchiveScreenEntryUseCase commit");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(ex);
            }
        });

        Thread threadA = new Thread(() -> {
            authenticateAs("ROLE_ADMIN");
            try {
                commandAResult.set(instrumentedReplace.execute(new ReplaceScreenEntryCharactersCommand(
                        titleId, entry1Id, seeded.stateToken(), List.of(wikiCharA, wikiCharB)
                )));
            } catch (Throwable ex) {
                commandAError.set(ex);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }, "k1c-fix03-archive-race");

        threadA.start();
        try {
            assertThat(commandAPrepared.await(10, TimeUnit.SECONDS))
                    .as("Command A must finish Phase A while entry is still editable")
                    .isTrue();

            // Independently archive the ScreenEntry and commit BEFORE Command A enters Phase B
            archiveEntryUseCase.execute(titleId, entry1Id);
        } finally {
            archiveCommitted.countDown();
        }

        threadA.join(10000);
        assertThat(threadA.isAlive()).isFalse();
        assertThat(commandAResult.get()).isNull();
        assertThat(commandAError.get()).isInstanceOf(ScreenEntryCharacterConflictException.class);
        assertThat(((ScreenEntryCharacterConflictException) commandAError.get()).getReason())
                .isEqualTo(ConflictReason.ENTRY_ARCHIVED);

        // Verify existing association [A] and revision=1 remain completely untouched after rejected replacement
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(1L);
        List<ScreenEntryCharacter> persisted = characterRepository.findByScreenEntryId(entry1Id);
        assertThat(persisted).hasSize(1);
        assertThat(persisted.get(0).getId()).isEqualTo(originalAssocA);
        assertThat(persisted.get(0).getWikiArticleId()).isEqualTo(wikiCharA);
        assertThat(persisted.get(0).getCreatedAt()).isEqualTo(originalCreatedAt);
        assertThat(persisted.get(0).getUpdatedAt()).isEqualTo(originalUpdatedAt);
    }

    @Test
    @DisplayName("MYSQL-09 (FIX-04): Physical REPEATABLE READ snapshot guarantees coherent list/token across concurrent write and rejects ambient transactions")
    void shouldServeCoherentListAndTokenSnapshotAcrossConcurrentWriteAndRejectAmbientTx() throws Exception {
        GetAdminScreenEntryCharactersUseCase instrumentedGetAdmin = applicationContext.getBean(
                "instrumentedGetAdminUseCase",
                GetAdminScreenEntryCharactersUseCase.class
        );
        ScreenEntryCharacterSnapshotReader instrumentedSnapshotReader = applicationContext.getBean(
                "instrumentedSnapshotReader",
                ScreenEntryCharacterSnapshotReader.class
        );
        assertThat(AopUtils.isAopProxy(instrumentedGetAdmin)).isTrue();
        assertThat(AopUtils.isAopProxy(instrumentedSnapshotReader)).isTrue();

        authenticateAs("ROLE_ADMIN");

        // Ambient READ_COMMITTED and REPEATABLE_READ transactions rejected on real Spring proxy
        TransactionTemplate ambientReadCommitted = new TransactionTemplate(transactionManager);
        ambientReadCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> ambientReadCommitted.executeWithoutResult(
                status -> getAdminCharactersUseCase.execute(titleId, entry1Id)
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate ambientRepeatableRead = new TransactionTemplate(transactionManager);
        ambientRepeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> ambientRepeatableRead.executeWithoutResult(
                status -> getAdminCharactersUseCase.execute(titleId, entry1Id)
        )).isInstanceOf(IllegalTransactionStateException.class);

        // Seed initial state: [A] at rev 1
        String token0 = ScreenEntryCharacterStateToken.encode(entry1Id, 0L);
        ReplaceScreenEntryCharactersResultDTO initial = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entry1Id, token0, List.of(wikiCharA)
        ));
        assertThat(initial.characterRevision()).isEqualTo(1L);

        CountDownLatch readerObservedRev1 = new CountDownLatch(1);
        CountDownLatch writerCommittedRev2 = new CountDownLatch(1);
        AtomicReference<AdminScreenEntryCharacterListDTO> readerResult = new AtomicReference<>();
        AtomicReference<Throwable> readerError = new AtomicReference<>();

        // Pause Reader inside its real REPEATABLE_READ snapshot transaction strictly between
        // findCharacterRevision() and findByScreenEntryId()
        interleavingHooks.afterFindCharacterRevision.set(() -> {
            readerObservedRev1.countDown();
            try {
                if (!writerCommittedRev2.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for concurrent writer commit");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(ex);
            }
        });

        Thread readerThread = new Thread(() -> {
            authenticateAs("ROLE_ADMIN");
            try {
                readerResult.set(instrumentedGetAdmin.execute(titleId, entry1Id));
            } catch (Throwable ex) {
                readerError.set(ex);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }, "k1c-fix04-coherent-reader");

        readerThread.start();
        try {
            assertThat(readerObservedRev1.await(10, TimeUnit.SECONDS))
                    .as("Reader must establish REPEATABLE_READ snapshot and read revision=1 before concurrent write")
                    .isTrue();

            // Commit a real replacement [A] -> [B, C], rev 1 -> 2 while Reader is mid-snapshot
            ReplaceScreenEntryCharactersResultDTO updated = replaceUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                    titleId, entry1Id, initial.stateToken(), List.of(wikiCharB, wikiCharC)
            ));
            assertThat(updated.characterRevision()).isEqualTo(2L);

            // Confirm MySQL committed state is already rev=2, [B, C]
            assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(2L);
            assertThat(characterRepository.findByScreenEntryId(entry1Id))
                    .extracting(ScreenEntryCharacter::getWikiArticleId)
                    .containsExactly(wikiCharB, wikiCharC);
        } finally {
            writerCommittedRev2.countDown();
        }

        readerThread.join(10000);
        assertThat(readerThread.isAlive()).isFalse();
        if (readerError.get() != null) {
            throw new AssertionError("Coherent snapshot reader failed", readerError.get());
        }

        // Reader MUST return strictly coherent (rev=1, [A]) — never torn (rev=1, [B, C]) or (rev=2, [A])
        AdminScreenEntryCharacterListDTO snapshotList = readerResult.get();
        assertThat(snapshotList).isNotNull();
        assertThat(snapshotList.characterRevision()).isEqualTo(1L);
        assertThat(snapshotList.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entry1Id, 1L));
        assertThat(snapshotList.items()).extracting(i -> i.wikiArticleId()).containsExactly(wikiCharA);

        // Wiki enrichment MUST run outside the completed Screen snapshot transaction
        assertThat(interleavingHooks.txActiveDuringDiagnostics.get()).isFalse();
        assertThat(interleavingHooks.txActiveDuringPublicSummary.get()).isFalse();

        // Subsequent fresh invocation observes the newly committed coherent state (rev=2, [B, C])
        interleavingHooks.reset();
        AdminScreenEntryCharacterListDTO freshList = getAdminCharactersUseCase.execute(titleId, entry1Id);
        assertThat(freshList.characterRevision()).isEqualTo(2L);
        assertThat(freshList.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entry1Id, 2L));
        assertThat(freshList.items()).extracting(i -> i.wikiArticleId()).containsExactly(wikiCharB, wikiCharC);
    }
}
