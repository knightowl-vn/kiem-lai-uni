package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaImageVariantPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaPublicImageBatchDeliveryQueryPersistenceAdapter;
import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.PublicScreenTitleDetailDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenStageImageDeliveryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenVideoDeliveryPort;
import com.universe.screen.application.usecase.GetAdminScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenTitleCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.PublicScreenCharacterSnapshotReader;
import com.universe.screen.application.usecase.ReplaceScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.ScreenEntryCharacterReplacementTxExecutor;
import com.universe.screen.application.usecase.ScreenEntryCharacterSnapshotReader;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.ExplainRowSnapshot;
import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.MeasurementSnapshot;
import com.universe.screen.infrastructure.persistence.PublicScreenCharacterMeasurementSupport.SqlBreakdown;
import com.universe.screen.infrastructure.security.SpringSecurityScreenAdminAuthorizationAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterAdminAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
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
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MS08-K4 Physical MySQL 8.0 End-to-End Acceptance, Real Media SQL Batching,
 * Structured Measurement Export, EXPLAIN Capture, and Real JpaTransactionManager
 * Watch Failure-Isolation Suite.
 *
 * <p>Runs strictly against the isolated {@code kiemlai_test} MySQL database enforced by
 * {@link TestDatabaseSupport}. Emits deterministic {@code MS08_K4_MEASUREMENT} and
 * {@code MS08_K4_EXPLAIN} lines to standard output so GitHub Actions CI logs capture
 * complete retrievable evidence without modifying production code or applied migrations.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryCharacterPersistenceAdapter.class,
        ScreenFranchisePersistenceAdapter.class,
        ScreenFranchiseMembershipPersistenceAdapter.class,
        SpringSecurityScreenAdminAuthorizationAdapter.class,
        ScreenWikiCharacterPublicAdapter.class,
        ScreenWikiCharacterAdminAdapter.class,
        ScreenEntryCharacterSnapshotReader.class,
        ScreenEntryCharacterReplacementTxExecutor.class,
        GetAdminScreenEntryCharactersUseCase.class,
        ReplaceScreenEntryCharactersUseCase.class,
        PublicScreenCharacterSnapshotReader.class,
        GetPublicScreenTitleCharactersUseCase.class,
        GetPublicScreenEntryCharactersUseCase.class,
        GetPublicScreenTitleDetailUseCase.class,
        WikiArticleQueryAdapter.class,
        ArticleTypePathMapper.class,
        SpringSecurityWikiAdminAuthorizationAdapter.class,
        WikiCharacterPublicQueryService.class,
        WikiCharacterAdminQueryService.class,
        MediaAssetPersistenceAdapter.class,
        MediaAssetVersionPersistenceAdapter.class,
        MediaImageVariantPersistenceAdapter.class,
        MediaPublicImageBatchDeliveryQueryPersistenceAdapter.class,
        ResolveMediaPublicImageDeliveryUrlUseCase.class,
        UuidGeneratorAdapter.class,
        PublicScreenCharacterEndToEndMySQLAcceptanceTest.K4MeasurementConfig.class
})
@DisplayName("MS08-K4 Public Screen Character End-to-End Real MySQL Acceptance & Measurement Tests")
class PublicScreenCharacterEndToEndMySQLAcceptanceTest {

    private static final String WIKI_TEST_USER_ID = "88888888-8888-8888-8888-888888888894";
    private static final String MEDIA_CLIENT_TAG = "k4-mysql-acceptance-test";
    private static final String CLOUDINARY_BASE = "https://res.cloudinary.com/kiemlai-k4-test/image/upload";
    private static final Instant T0 = Instant.parse("2026-12-14T01:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-14T02:00:00Z");

    @DynamicPropertySource
    static void configureDatabaseProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    static final class JdbcMetrics {
        final AtomicInteger connectionAcquisitions = new AtomicInteger();
        final AtomicInteger activeConnections = new AtomicInteger();
        final AtomicInteger maxConcurrentConnections = new AtomicInteger();
        final AtomicInteger setAutoCommitFalseCalls = new AtomicInteger();
        final AtomicInteger setReadOnlyTrueCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger rollbackCalls = new AtomicInteger();
        final AtomicBoolean injectNextReadOnlyCommitFailure = new AtomicBoolean(false);
        final AtomicInteger injectedCommitFailureCount = new AtomicInteger();
        final List<String> executedSql = new CopyOnWriteArrayList<>();

        void reset() {
            connectionAcquisitions.set(0);
            activeConnections.set(0);
            maxConcurrentConnections.set(0);
            setAutoCommitFalseCalls.set(0);
            setReadOnlyTrueCalls.set(0);
            commitCalls.set(0);
            rollbackCalls.set(0);
            injectNextReadOnlyCommitFailure.set(false);
            injectedCommitFailureCount.set(0);
            executedSql.clear();
        }

        void onConnectionAcquired() {
            connectionAcquisitions.incrementAndGet();
            int current = activeConnections.incrementAndGet();
            maxConcurrentConnections.accumulateAndGet(current, Math::max);
        }

        void onConnectionClosed() {
            activeConnections.updateAndGet(v -> Math.max(0, v - 1));
        }

        SqlBreakdown breakdown() {
            return SqlBreakdown.classify(executedSql);
        }
    }

    /**
     * Thin test-only counting & fault-injection wrapper around the REAL production
     * {@link ResolveMediaPublicImageDeliveryUrlUseCase} so all normal scenarios execute
     * genuine MySQL Media JOIN SQL across {@code media_assets}, {@code media_asset_versions},
     * and {@code media_image_variants}.
     */
    static final class RealMediaDelegatingCoverDeliveryPort implements WikiPublicCoverImageDeliveryPort {
        private final ResolveMediaPublicImageDeliveryUrlUseCase realUseCase;
        final AtomicInteger batchCallCount = new AtomicInteger();
        final AtomicBoolean failNextCall = new AtomicBoolean(false);

        RealMediaDelegatingCoverDeliveryPort(ResolveMediaPublicImageDeliveryUrlUseCase realUseCase) {
            this.realUseCase = realUseCase;
        }

        void reset() {
            batchCallCount.set(0);
            failNextCall.set(false);
        }

        @Override
        public Map<UUID, String> resolvePublicCoverUrls(
                Collection<UUID> assetIds,
                Integer targetWidth,
                boolean fallbackToSource
        ) {
            batchCallCount.incrementAndGet();
            if (failNextCall.compareAndSet(true, false)) {
                throw new RuntimeException("Simulated Media cover lookup outage (test-only fault injection)");
            }
            if (assetIds == null || assetIds.isEmpty()) {
                return Collections.emptyMap();
            }
            return realUseCase.executeBatch(assetIds, targetWidth, fallbackToSource);
        }

        @Override
        public Optional<String> resolvePublicCoverUrl(UUID assetId, Integer targetWidth, boolean fallbackToSource) {
            if (assetId == null) {
                return Optional.empty();
            }
            return realUseCase.execute(assetId, targetWidth, fallbackToSource);
        }
    }

    @TestConfiguration
    static class K4MeasurementConfig {

        static final JdbcMetrics METRICS = new JdbcMetrics();

        @Bean
        JdbcMetrics jdbcMetrics() {
            return METRICS;
        }

        @Bean
        ClockPort clockPort() {
            return () -> T1;
        }

        @Bean
        RealMediaDelegatingCoverDeliveryPort wikiPublicCoverImageDeliveryPort(
                ResolveMediaPublicImageDeliveryUrlUseCase realUseCase
        ) {
            return new RealMediaDelegatingCoverDeliveryPort(realUseCase);
        }

        @Bean
        ScreenVideoDeliveryPort screenVideoDeliveryPort() {
            return assetId -> Optional.empty();
        }

        @Bean
        ScreenStageImageDeliveryPort screenStageImageDeliveryPort() {
            return (assetId, targetWidth) -> Optional.empty();
        }

        @Bean
        static BeanPostProcessor jdbcMetricsDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if ("dataSource".equals(beanName) && bean instanceof DataSource target) {
                        return Proxy.newProxyInstance(
                                DataSource.class.getClassLoader(),
                                new Class<?>[]{DataSource.class},
                                (proxy, method, args) -> {
                                    Object result = invokeUnwrapping(method, target, args);
                                    if ("getConnection".equals(method.getName()) && result instanceof Connection conn) {
                                        METRICS.onConnectionAcquired();
                                        return wrapConnection(conn);
                                    }
                                    return result;
                                }
                        );
                    }
                    return bean;
                }
            };
        }

        private static Object invokeUnwrapping(Method method, Object target, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException ex) {
                throw ex.getTargetException();
            }
        }

        private static Connection wrapConnection(Connection delegate) {
            AtomicBoolean connectionReadOnlyFlag = new AtomicBoolean(false);
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("setAutoCommit".equals(name) && args != null && args.length == 1 && Boolean.FALSE.equals(args[0])) {
                            METRICS.setAutoCommitFalseCalls.incrementAndGet();
                        } else if ("setReadOnly".equals(name) && args != null && args.length == 1) {
                            boolean ro = Boolean.TRUE.equals(args[0]);
                            connectionReadOnlyFlag.set(ro);
                            if (ro) {
                                METRICS.setReadOnlyTrueCalls.incrementAndGet();
                            }
                        } else if ("commit".equals(name)) {
                            if (connectionReadOnlyFlag.get()
                                    && METRICS.injectNextReadOnlyCommitFailure.compareAndSet(true, false)) {
                                METRICS.injectedCommitFailureCount.incrementAndGet();
                                try {
                                    delegate.rollback();
                                } catch (SQLException ignored) {
                                    // Best-effort cleanup so MySQL does not reject subsequent setReadOnly(false)
                                }
                                throw new SQLException(
                                        "Injected test-only JDBC commit failure on isolated REQUIRES_NEW read-only connection",
                                        "HY000"
                                );
                            }
                            METRICS.commitCalls.incrementAndGet();
                        } else if ("rollback".equals(name)) {
                            METRICS.rollbackCalls.incrementAndGet();
                        } else if ("close".equals(name)) {
                            connectionReadOnlyFlag.set(false);
                            METRICS.onConnectionClosed();
                        }
                        Object result = invokeUnwrapping(method, delegate, args);
                        if ("prepareStatement".equals(name) && args != null && args.length >= 1
                                && args[0] instanceof String sql && result instanceof PreparedStatement ps) {
                            return wrapPreparedStatement(ps, sql);
                        }
                        if ("createStatement".equals(name) && result instanceof Statement st) {
                            return wrapStatement(st);
                        }
                        return result;
                    }
            );
        }

        private static PreparedStatement wrapPreparedStatement(PreparedStatement delegate, String sql) {
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("execute".equals(name) || "executeQuery".equals(name) || "executeUpdate".equals(name)) {
                            METRICS.executedSql.add(sql);
                        }
                        return invokeUnwrapping(method, delegate, args);
                    }
            );
        }

        private static Statement wrapStatement(Statement delegate) {
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if (("execute".equals(name) || "executeQuery".equals(name) || "executeUpdate".equals(name))
                                && args != null && args.length >= 1 && args[0] instanceof String sql) {
                            METRICS.executedSql.add(sql);
                        }
                        return invokeUnwrapping(method, delegate, args);
                    }
            );
        }
    }

    @Autowired
    private ScreenTitleRepositoryPort titleRepository;

    @Autowired
    private ScreenEntryRepositoryPort entryRepository;

    @Autowired
    private ScreenEntryCharacterRepositoryPort characterRepository;

    @Autowired
    private GetAdminScreenEntryCharactersUseCase getAdminCharactersUseCase;

    @Autowired
    private ReplaceScreenEntryCharactersUseCase replaceCharactersUseCase;

    @Autowired
    private GetPublicScreenTitleDetailUseCase getPublicTitleDetailUseCase;

    @Autowired
    private GetPublicScreenTitleCharactersUseCase getPublicTitleCharactersUseCase;

    @Autowired
    private GetPublicScreenEntryCharactersUseCase getPublicEntryCharactersUseCase;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcMetrics metrics;

    @Autowired
    private RealMediaDelegatingCoverDeliveryPort coverDeliveryPort;

    private final List<UUID> createdTitleIds = new ArrayList<>();
    private final List<MeasurementSnapshot> capturedSnapshots = new ArrayList<>();

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        metrics.reset();
        coverDeliveryPort.reset();
        capturedSnapshots.clear();
        cleanupWikiAndMediaFixtures();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        metrics.injectNextReadOnlyCommitFailure.set(false);
        for (UUID titleId : createdTitleIds) {
            jdbcTemplate.update("DELETE FROM screen_entries WHERE title_id = ?", titleId.toString());
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }
        createdTitleIds.clear();
        cleanupWikiAndMediaFixtures();
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "k4-admin@kiemlai.local",
                        "N/A",
                        AuthorityUtils.createAuthorityList("ROLE_ADMIN")
                )
        );
    }

    private void cleanupWikiAndMediaFixtures() {
        jdbcTemplate.update(
                "DELETE FROM wiki_article_aliases WHERE article_id IN (SELECT id FROM wiki_articles WHERE created_by = ?)",
                WIKI_TEST_USER_ID
        );
        jdbcTemplate.update("DELETE FROM wiki_articles WHERE created_by = ?", WIKI_TEST_USER_ID);
        jdbcTemplate.update(
                "DELETE FROM media_image_variants WHERE version_id IN (SELECT v.id FROM media_asset_versions v JOIN media_assets a ON a.id = v.asset_id WHERE a.client_tag = ?)",
                MEDIA_CLIENT_TAG
        );
        jdbcTemplate.update(
                "DELETE FROM media_asset_versions WHERE asset_id IN (SELECT id FROM media_assets WHERE client_tag = ?)",
                MEDIA_CLIENT_TAG
        );
        jdbcTemplate.update("DELETE FROM media_assets WHERE client_tag = ?", MEDIA_CLIENT_TAG);
    }

    private ScreenTitle seedTitle(String slug, String titleName, ScreenStructure structure, ScreenPublicationStatus status) {
        UUID id = UUID.randomUUID();
        createdTitleIds.add(id);
        ScreenTitle title = new ScreenTitle(
                id,
                slug,
                titleName,
                null,
                "Tóm tắt " + titleName,
                structure,
                ScreenPresentation.ANIMATION_3D,
                null,
                null,
                status,
                status == ScreenPublicationStatus.PUBLISHED ? T0 : null,
                T0,
                T0,
                structure == ScreenStructure.SERIES ? 200 : null
        );
        return titleRepository.save(title);
    }

    private ScreenEntry seedEntry(
            UUID titleId,
            String slug,
            ScreenEntryType type,
            Integer number,
            ScreenPublicationStatus status
    ) {
        UUID id = UUID.randomUUID();
        ScreenEntry entry = new ScreenEntry(
                id,
                titleId,
                slug,
                type,
                number,
                slug,
                null,
                null,
                null,
                1440L,
                status,
                status == ScreenPublicationStatus.PUBLISHED ? T0 : null,
                T0,
                T0
        );
        return entryRepository.save(entry);
    }

    private UUID seedPublicCloudinaryImageAsset() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        String hashHex = (assetId.toString().replace("-", "") + versionId.toString().replace("-", ""));
        String sourceUrl = CLOUDINARY_BASE + "/k4/" + assetId + "/source.jpg";
        String variantUrl = CLOUDINARY_BASE + "/c_scale,w_300/k4/" + assetId + "/w300.webp";

        jdbcTemplate.update("""
                INSERT INTO media_assets (
                    id, media_type, visibility, status, current_version_number,
                    created_at, updated_at, client_tag, persistence_version
                ) VALUES (?, 'IMAGE', 'PUBLIC', 'ACTIVE', 1, ?, ?, ?, 0)
                """,
                assetId.toString(), Timestamp.from(T0), Timestamp.from(T0), MEDIA_CLIENT_TAG
        );
        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    public_url, content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (?, ?, 1, 'cloudinary', ?, ?, ?, 'image/jpeg', 12048, 'portrait.jpg', ?)
                """,
                versionId.toString(),
                assetId.toString(),
                "k4-test/" + assetId + "/v1.jpg",
                sourceUrl,
                hashHex,
                Timestamp.from(T0)
        );
        jdbcTemplate.update("""
                INSERT INTO media_image_variants (
                    id, version_id, variant_key, target_width, public_url, mime_type, created_at
                ) VALUES (?, ?, 'w300', 300, ?, 'image/webp', ?)
                """,
                variantId.toString(),
                versionId.toString(),
                variantUrl,
                Timestamp.from(T0)
        );
        return assetId;
    }

    private UUID seedWikiArticle(String title, String slug, String articleType, String status, UUID coverId) {
        UUID id = UUID.randomUUID();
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
                articleType,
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
        return id;
    }

    private record MeasuredResult<T>(T value, MeasurementSnapshot snapshot) {
    }

    private <T> MeasuredResult<T> measureAndExport(
            String scenarioName,
            int publishedEntryCount,
            int associationCount,
            int uniqueWikiCharacterCount,
            String mediaBoundaryMode,
            Supplier<T> action,
            java.util.function.ToIntFunction<T> returnedCountExtractor,
            java.util.function.Predicate<T> unavailableExtractor
    ) {
        metrics.reset();
        coverDeliveryPort.reset();
        if ("SIMULATED_MEDIA_OUTAGE".equals(mediaBoundaryMode)) {
            coverDeliveryPort.failNextCall.set(true);
        }
        long startNanos = System.nanoTime();
        T result = action.get();
        long durationMicros = Math.max(1L, (System.nanoTime() - startNanos) / 1_000L);

        MeasurementSnapshot snapshot = new MeasurementSnapshot(
                scenarioName,
                publishedEntryCount,
                associationCount,
                uniqueWikiCharacterCount,
                returnedCountExtractor.applyAsInt(result),
                unavailableExtractor.test(result),
                mediaBoundaryMode,
                coverDeliveryPort.batchCallCount.get(),
                metrics.breakdown(),
                metrics.connectionAcquisitions.get(),
                metrics.maxConcurrentConnections.get(),
                metrics.setAutoCommitFalseCalls.get(),
                metrics.setReadOnlyTrueCalls.get(),
                metrics.commitCalls.get(),
                metrics.rollbackCalls.get(),
                durationMicros
        );
        capturedSnapshots.add(snapshot);
        System.out.println(snapshot.toEvidenceLine());
        return new MeasuredResult<>(result, snapshot);
    }

    private List<ExplainRowSnapshot> captureAndExportExplain(
            String queryName,
            String shapeFidelity,
            String explainSql,
            Object... args
    ) {
        List<Map<String, Object>> rawRows = jdbcTemplate.queryForList(explainSql, args);
        List<ExplainRowSnapshot> rows = ExplainRowSnapshot.fromExplainResult(queryName, shapeFidelity, rawRows);
        for (ExplainRowSnapshot row : rows) {
            System.out.println(row.toEvidenceLine());
        }
        return rows;
    }

    @Test
    @DisplayName("K4-E2E-01: Real MySQL Admin-to-Public workflow verifies canonical dedup, real Media SQL portraits, publication/privacy matrix, Wiki rename/republish, and zero Title Detail SSR character SQL")
    void shouldVerifyEndToEndPublicationMatrixRenameAndZeroInitialSsrCharacterWork() {
        String titleSlug = "k4-series-" + UUID.randomUUID().toString().substring(0, 8);
        ScreenTitle seriesTitle = seedTitle(titleSlug, "Kiếm Lai K4", ScreenStructure.SERIES, ScreenPublicationStatus.PUBLISHED);
        ScreenTitle draftTitle = seedTitle("k4-draft-" + UUID.randomUUID().toString().substring(0, 8), "Draft K4", ScreenStructure.SERIES, ScreenPublicationStatus.DRAFT);

        ScreenEntry ep1 = seedEntry(seriesTitle.getId(), "tap-1", ScreenEntryType.EPISODE, 1, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry ep2 = seedEntry(seriesTitle.getId(), "tap-2", ScreenEntryType.EPISODE, 2, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry sp1 = seedEntry(seriesTitle.getId(), "sp-1", ScreenEntryType.SPECIAL, 1, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry tr1 = seedEntry(seriesTitle.getId(), "tr-1", ScreenEntryType.TRAILER, 1, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry draftEp = seedEntry(seriesTitle.getId(), "tap-draft", ScreenEntryType.EPISODE, 3, ScreenPublicationStatus.DRAFT);
        ScreenEntry archivedEp = seedEntry(seriesTitle.getId(), "tap-arch", ScreenEntryType.EPISODE, 4, ScreenPublicationStatus.ARCHIVED);

        UUID coverA = seedPublicCloudinaryImageAsset();
        UUID coverB = seedPublicCloudinaryImageAsset();
        UUID charA = seedWikiArticle("Trần Bình An", "k4-tran-binh-an-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", coverA);
        UUID charB = seedWikiArticle("Ninh Diêu", "k4-ninh-dieu-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", coverB);
        UUID charC = seedWikiArticle("Tề Tĩnh Xuân", "k4-te-tinh-xuan-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", null);
        UUID charDraftOnly = seedWikiArticle("Ẩn Sĩ Nháp", "k4-draft-char-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", null);
        UUID charArchivedOnly = seedWikiArticle("Nhân Vật Lưu Trữ", "k4-arch-char-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", null);
        UUID charWillUnpublish = seedWikiArticle("Lục Trầm", "k4-luc-tram-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", null);

        authenticateAsAdmin();
        AdminScreenEntryCharacterListDTO ep1Init = getAdminCharactersUseCase.execute(seriesTitle.getId(), ep1.getId());
        replaceCharactersUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                seriesTitle.getId(), ep1.getId(), ep1Init.stateToken(), List.of(charB, charA)
        ));

        AdminScreenEntryCharacterListDTO ep2Init = getAdminCharactersUseCase.execute(seriesTitle.getId(), ep2.getId());
        replaceCharactersUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                seriesTitle.getId(), ep2.getId(), ep2Init.stateToken(), List.of(charA, charWillUnpublish, charC)
        ));

        AdminScreenEntryCharacterListDTO sp1Init = getAdminCharactersUseCase.execute(seriesTitle.getId(), sp1.getId());
        replaceCharactersUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                seriesTitle.getId(), sp1.getId(), sp1Init.stateToken(), List.of(charC)
        ));

        AdminScreenEntryCharacterListDTO tr1Init = getAdminCharactersUseCase.execute(seriesTitle.getId(), tr1.getId());
        replaceCharactersUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                seriesTitle.getId(), tr1.getId(), tr1Init.stateToken(), List.of(charB)
        ));

        AdminScreenEntryCharacterListDTO draftEpInit = getAdminCharactersUseCase.execute(seriesTitle.getId(), draftEp.getId());
        replaceCharactersUseCase.execute(new ReplaceScreenEntryCharactersCommand(
                seriesTitle.getId(), draftEp.getId(), draftEpInit.stateToken(), List.of(charDraftOnly)
        ));

        characterRepository.save(ScreenEntryCharacter.create(UUID.randomUUID(), archivedEp.getId(), charArchivedOnly, 0, T0));

        jdbcTemplate.update(
                "UPDATE wiki_articles SET status = 'DRAFT', published_at = NULL, published_by = NULL WHERE id = ?",
                charWillUnpublish.toString()
        );

        SecurityContextHolder.clearContext();

        // 1. Title Detail initial SSR performs ZERO character, Wiki, or Media portrait SQL
        MeasuredResult<PublicScreenTitleDetailDTO> detailMeasured = measureAndExport(
                "TITLE_DETAIL_INITIAL_SSR_BEFORE_TAB",
                4,
                7,
                4,
                "REAL_MEDIA_SQL",
                () -> getPublicTitleDetailUseCase.execute(titleSlug),
                d -> 0,
                d -> false
        );
        assertThat(detailMeasured.value().slug()).isEqualTo(titleSlug);
        assertThat(detailMeasured.snapshot().sql().screenEntryCharactersSql()).isZero();
        assertThat(detailMeasured.snapshot().sql().wikiSql()).isZero();
        assertThat(detailMeasured.snapshot().sql().mediaSql()).isZero();
        assertThat(detailMeasured.snapshot().mediaBatchPortCalls()).isZero();

        // 2. Lazy Title Detail aggregation executes REAL Screen, Wiki, and Media SQL and returns [charB, charA, charC]
        MeasuredResult<PublicScreenCharacterListDTO> titleMeasured = measureAndExport(
                "TITLE_CHARACTERS_REPRESENTATIVE_MULTI_EPISODE",
                4,
                7,
                4,
                "REAL_MEDIA_SQL",
                () -> getPublicTitleCharactersUseCase.execute(titleSlug),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        PublicScreenCharacterListDTO titleChars = titleMeasured.value();
        assertThat(titleChars.unavailable()).isFalse();
        assertThat(titleChars.items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactly(charB, charA, charC);
        // Real Media JOIN SQL resolved actual Cloudinary w300 variant URLs for coverB and coverA!
        assertThat(titleChars.items().get(0).displayCoverImageUrl())
                .isEqualTo(CLOUDINARY_BASE + "/c_scale,w_300/k4/" + coverB + "/w300.webp");
        assertThat(titleChars.items().get(1).displayCoverImageUrl())
                .isEqualTo(CLOUDINARY_BASE + "/c_scale,w_300/k4/" + coverA + "/w300.webp");
        assertThat(titleMeasured.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(titleMeasured.snapshot().sql().wikiSql()).isEqualTo(1);
        assertThat(titleMeasured.snapshot().sql().mediaSql()).isEqualTo(1);
        assertThat(titleMeasured.snapshot().mediaBatchPortCalls()).isEqualTo(1);

        // 3. Watch page strictly scoped to current entry in Admin display_order
        PublicScreenCharacterListDTO ep2Chars = getPublicEntryCharactersUseCase.loadForWatchSafely(seriesTitle.getId(), ep2.getId());
        assertThat(ep2Chars.unavailable()).isFalse();
        assertThat(ep2Chars.items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactly(charA, charC);

        // 4. Draft title fails closed
        assertThatThrownBy(() -> getPublicTitleCharactersUseCase.execute(draftTitle.getSlug()))
                .isInstanceOf(PublishedScreenTitleNotFoundException.class);

        // 5. Wiki rename + slug change + republish dynamically reflected with zero Screen writes
        String renamedSlug = "k4-tran-binh-an-renamed-" + UUID.randomUUID().toString().substring(0, 6);
        jdbcTemplate.update(
                "UPDATE wiki_articles SET title = 'Trần Bình An (Ẩn Quan)', slug = ? WHERE id = ?",
                renamedSlug, charA.toString()
        );
        jdbcTemplate.update(
                "UPDATE wiki_articles SET status = 'PUBLISHED', published_at = ?, published_by = ? WHERE id = ?",
                Timestamp.from(T1), WIKI_TEST_USER_ID, charWillUnpublish.toString()
        );

        PublicScreenCharacterListDTO refreshed = getPublicTitleCharactersUseCase.execute(titleSlug);
        assertThat(refreshed.items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactly(charB, charA, charWillUnpublish, charC);
        assertThat(refreshed.items().get(1).title()).isEqualTo("Trần Bình An (Ẩn Quan)");
        assertThat(refreshed.items().get(1).canonicalUrl()).isEqualTo("/wiki/character/" + renamedSlug);
    }

    @Test
    @DisplayName("K4-PERF-02: Real MySQL & real Media SQL measurements across all representative Title Detail & Watch cardinalities plus non-brittle EXPLAIN export")
    void shouldMeasureRepresentativeScenariosWithRealMediaSqlAndExportExplainPlans() {
        // Fixture 1: Published title with 0 published entries
        String zeroEntriesSlug = "k4-zero-entries-" + UUID.randomUUID().toString().substring(0, 8);
        seedTitle(zeroEntriesSlug, "Kiếm Lai Trống Tập", ScreenStructure.SERIES, ScreenPublicationStatus.PUBLISHED);

        MeasuredResult<PublicScreenCharacterListDTO> zeroEntriesRes = measureAndExport(
                "TITLE_CHARACTERS_ZERO_PUBLISHED_ENTRIES",
                0,
                0,
                0,
                "REAL_MEDIA_SQL",
                () -> getPublicTitleCharactersUseCase.execute(zeroEntriesSlug),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(zeroEntriesRes.value().isEmptyAvailable()).isTrue();
        assertThat(zeroEntriesRes.snapshot().sql().screenEntryCharactersSql()).isZero();
        assertThat(zeroEntriesRes.snapshot().sql().wikiSql()).isZero();
        assertThat(zeroEntriesRes.snapshot().sql().mediaSql()).isZero();

        // Fixture 2: Published title with 2 published entries and 0 character associations
        String zeroAssocSlug = "k4-zero-assocs-" + UUID.randomUUID().toString().substring(0, 8);
        ScreenTitle zeroAssocTitle = seedTitle(zeroAssocSlug, "Kiếm Lai Trống Nhân Vật", ScreenStructure.SERIES, ScreenPublicationStatus.PUBLISHED);
        seedEntry(zeroAssocTitle.getId(), "tap-1", ScreenEntryType.EPISODE, 1, ScreenPublicationStatus.PUBLISHED);
        seedEntry(zeroAssocTitle.getId(), "tap-2", ScreenEntryType.EPISODE, 2, ScreenPublicationStatus.PUBLISHED);

        MeasuredResult<PublicScreenCharacterListDTO> zeroAssocRes = measureAndExport(
                "TITLE_CHARACTERS_PUBLISHED_ENTRIES_ZERO_ASSOCS",
                2,
                0,
                0,
                "REAL_MEDIA_SQL",
                () -> getPublicTitleCharactersUseCase.execute(zeroAssocSlug),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(zeroAssocRes.value().isEmptyAvailable()).isTrue();
        assertThat(zeroAssocRes.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(zeroAssocRes.snapshot().sql().wikiSql()).isZero();
        assertThat(zeroAssocRes.snapshot().sql().mediaSql()).isZero();

        // Fixture 3: Large title (125 episodes -> 275 unique Wiki characters with real Media covers)
        // + dedicated Watch benchmark entries at 0, 15, 100, and 250 associations!
        String longSlug = "k4-large-" + UUID.randomUUID().toString().substring(0, 8);
        ScreenTitle largeTitle = seedTitle(longSlug, "Kiếm Lai Đại Quy Mô", ScreenStructure.SERIES, ScreenPublicationStatus.PUBLISHED);

        List<ScreenEntry> episodeEntries = new ArrayList<>(125);
        List<UUID> expectedTitleWikiOrder = new ArrayList<>(275);
        List<UUID> seededMediaIds = new ArrayList<>(275);
        List<ScreenEntryCharacter> allAssocs = new ArrayList<>(640);

        for (int ep = 1; ep <= 125; ep++) {
            ScreenEntry entry = seedEntry(largeTitle.getId(), "tap-" + ep, ScreenEntryType.EPISODE, ep, ScreenPublicationStatus.PUBLISHED);
            episodeEntries.add(entry);
            int charCount = ep <= 25 ? 3 : 2; // 25*3 + 100*2 = 275 unique Wiki characters
            for (int c = 0; c < charCount; c++) {
                UUID coverId = seedPublicCloudinaryImageAsset();
                seededMediaIds.add(coverId);
                UUID wikiId = seedWikiArticle(
                        "Nhân vật " + ep + "-" + c,
                        "k4-char-" + ep + "-" + c + "-" + UUID.randomUUID().toString().substring(0, 6),
                        "CHARACTER",
                        "PUBLISHED",
                        coverId
                );
                expectedTitleWikiOrder.add(wikiId);
                allAssocs.add(ScreenEntryCharacter.create(UUID.randomUUID(), entry.getId(), wikiId, c, T0));
            }
        }

        ScreenEntry watch0Entry = seedEntry(largeTitle.getId(), "sp-0", ScreenEntryType.SPECIAL, 1, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry watch15Entry = seedEntry(largeTitle.getId(), "sp-15", ScreenEntryType.SPECIAL, 2, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry watch100Entry = seedEntry(largeTitle.getId(), "sp-100", ScreenEntryType.SPECIAL, 3, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry watch250Entry = seedEntry(largeTitle.getId(), "sp-250", ScreenEntryType.SPECIAL, 4, ScreenPublicationStatus.PUBLISHED);

        for (int i = 0; i < 15; i++) {
            allAssocs.add(ScreenEntryCharacter.create(UUID.randomUUID(), watch15Entry.getId(), expectedTitleWikiOrder.get(i), i, T0));
        }
        for (int i = 0; i < 100; i++) {
            allAssocs.add(ScreenEntryCharacter.create(UUID.randomUUID(), watch100Entry.getId(), expectedTitleWikiOrder.get(i), i, T0));
        }
        for (int i = 0; i < 250; i++) {
            allAssocs.add(ScreenEntryCharacter.create(UUID.randomUUID(), watch250Entry.getId(), expectedTitleWikiOrder.get(i), i, T0));
        }
        characterRepository.saveAll(allAssocs);

        // Scenario A: Large Title Detail (125 episodes + 4 specials = 129 published entries, 275 unique Wiki chars)
        MeasuredResult<PublicScreenCharacterListDTO> largeTitleRes = measureAndExport(
                "TITLE_CHARACTERS_LARGE_129_ENTRIES_275_CHARS",
                129,
                allAssocs.size(),
                275,
                "REAL_MEDIA_SQL",
                () -> getPublicTitleCharactersUseCase.execute(longSlug),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(largeTitleRes.value().unavailable()).isFalse();
        assertThat(largeTitleRes.value().items()).hasSize(275);
        assertThat(largeTitleRes.value().items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactlyElementsOf(expectedTitleWikiOrder);
        assertThat(largeTitleRes.snapshot().sql().screenEntryCharactersSql()).isEqualTo(2);
        assertThat(largeTitleRes.snapshot().sql().wikiSql()).isEqualTo(3);
        assertThat(largeTitleRes.snapshot().sql().mediaSql()).isEqualTo(3);
        assertThat(largeTitleRes.snapshot().mediaBatchPortCalls()).isEqualTo(3);
        assertThat(largeTitleRes.snapshot().rollbackCalls()).isZero();

        // Scenario B: Watch 0 associations
        MeasuredResult<PublicScreenCharacterListDTO> watch0Res = measureAndExport(
                "WATCH_ENTRY_0_ASSOCS",
                1,
                0,
                0,
                "REAL_MEDIA_SQL",
                () -> getPublicEntryCharactersUseCase.loadForWatchSafely(largeTitle.getId(), watch0Entry.getId()),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(watch0Res.value().isEmptyAvailable()).isTrue();
        assertThat(watch0Res.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(watch0Res.snapshot().sql().wikiSql()).isZero();
        assertThat(watch0Res.snapshot().sql().mediaSql()).isZero();

        // Scenario C: Watch 15 associations (representative 10-20 range)
        MeasuredResult<PublicScreenCharacterListDTO> watch15Res = measureAndExport(
                "WATCH_ENTRY_15_ASSOCS",
                1,
                15,
                15,
                "REAL_MEDIA_SQL",
                () -> getPublicEntryCharactersUseCase.loadForWatchSafely(largeTitle.getId(), watch15Entry.getId()),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(watch15Res.value().items()).hasSize(15);
        assertThat(watch15Res.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(watch15Res.snapshot().sql().wikiSql()).isEqualTo(1);
        assertThat(watch15Res.snapshot().sql().mediaSql()).isEqualTo(1);

        // Scenario D: Watch 100 associations (exact single-batch boundary)
        MeasuredResult<PublicScreenCharacterListDTO> watch100Res = measureAndExport(
                "WATCH_ENTRY_100_ASSOCS",
                1,
                100,
                100,
                "REAL_MEDIA_SQL",
                () -> getPublicEntryCharactersUseCase.loadForWatchSafely(largeTitle.getId(), watch100Entry.getId()),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(watch100Res.value().items()).hasSize(100);
        assertThat(watch100Res.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(watch100Res.snapshot().sql().wikiSql()).isEqualTo(1);
        assertThat(watch100Res.snapshot().sql().mediaSql()).isEqualTo(1);

        // Scenario E: Watch 250 associations (exact K1C maximum per entry -> 3 Wiki + 3 real Media batches)
        MeasuredResult<PublicScreenCharacterListDTO> watch250Res = measureAndExport(
                "WATCH_ENTRY_250_ASSOCS",
                1,
                250,
                250,
                "REAL_MEDIA_SQL",
                () -> getPublicEntryCharactersUseCase.loadForWatchSafely(largeTitle.getId(), watch250Entry.getId()),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(watch250Res.value().items()).hasSize(250);
        assertThat(watch250Res.value().items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactlyElementsOf(expectedTitleWikiOrder.subList(0, 250));
        assertThat(watch250Res.snapshot().sql().screenEntryCharactersSql()).isEqualTo(1);
        assertThat(watch250Res.snapshot().sql().wikiSql()).isEqualTo(3);
        assertThat(watch250Res.snapshot().sql().mediaSql()).isEqualTo(3);

        // Scenario F: Watch unavailable due to simulated Media outage
        MeasuredResult<PublicScreenCharacterListDTO> watchUnavailableRes = measureAndExport(
                "WATCH_ENTRY_UNAVAILABLE_MEDIA_OUTAGE",
                1,
                15,
                15,
                "SIMULATED_MEDIA_OUTAGE",
                () -> getPublicEntryCharactersUseCase.loadForWatchSafely(largeTitle.getId(), watch15Entry.getId()),
                r -> r.items().size(),
                PublicScreenCharacterListDTO::unavailable
        );
        assertThat(watchUnavailableRes.value().unavailable()).isTrue();
        assertThat(watchUnavailableRes.value().items()).isEmpty();

        // Schema index presence check via information_schema (durable structural invariant, non-brittle)
        List<String> screenCharIndexes = jdbcTemplate.queryForList("""
                SELECT DISTINCT index_name
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'screen_entry_characters'
                """, String.class);
        assertThat(screenCharIndexes).contains(
                "PRIMARY",
                "uq_screen_entry_characters_entry_wiki",
                "idx_screen_entry_characters_entry_order"
        );

        // Capture & export EXPLAIN plans for all 4 production query shapes WITHOUT brittle optimizer-index assertions
        List<ExplainRowSnapshot> explainSingle = captureAndExportExplain(
                "EXPLAIN_SCREEN_SINGLE_ENTRY",
                "REPRESENTATIVE_PRODUCTION_MATCH",
                """
                EXPLAIN SELECT id, screen_entry_id, wiki_article_id, display_order, created_at, updated_at
                FROM screen_entry_characters
                WHERE screen_entry_id = ?
                ORDER BY display_order ASC, id ASC
                """,
                watch250Entry.getId().toString()
        );
        assertThat(explainSingle).isNotEmpty();
        assertThat(explainSingle.get(0).possibleKeys()).contains("idx_screen_entry_characters_entry_order");

        List<ExplainRowSnapshot> explainBatch = captureAndExportExplain(
                "EXPLAIN_SCREEN_BATCH_IN_ENTRIES",
                "REPRESENTATIVE_PRODUCTION_MATCH",
                """
                EXPLAIN SELECT id, screen_entry_id, wiki_article_id, display_order, created_at, updated_at
                FROM screen_entry_characters
                WHERE screen_entry_id IN (?, ?, ?)
                ORDER BY screen_entry_id ASC, display_order ASC, id ASC
                """,
                episodeEntries.get(0).getId().toString(),
                episodeEntries.get(1).getId().toString(),
                episodeEntries.get(2).getId().toString()
        );
        assertThat(explainBatch).isNotEmpty();
        assertThat(explainBatch.get(0).possibleKeys()).contains("idx_screen_entry_characters_entry_order");

        List<ExplainRowSnapshot> explainWiki = captureAndExportExplain(
                "EXPLAIN_WIKI_BATCH_SUMMARIES",
                "REPRESENTATIVE_PRODUCTION_MATCH",
                """
                EXPLAIN SELECT id, title, slug, article_type, status, cover_media_asset_id, cover_position_x, cover_position_y
                FROM wiki_articles
                WHERE id IN (?, ?, ?)
                  AND article_type = 'CHARACTER'
                  AND status = 'PUBLISHED'
                """,
                expectedTitleWikiOrder.get(0).toString(),
                expectedTitleWikiOrder.get(1).toString(),
                expectedTitleWikiOrder.get(2).toString()
        );
        assertThat(explainWiki).isNotEmpty();

        List<ExplainRowSnapshot> explainMedia = captureAndExportExplain(
                "EXPLAIN_MEDIA_BATCH_PUBLIC_IMAGE",
                "EXACT_PRODUCTION_NATIVE_SQL",
                """
                EXPLAIN SELECT
                    a.id as assetId, a.status as status, a.visibility as visibility,
                    a.media_type as mediaType, a.current_version_number as currentVersionNumber,
                    v.id as versionId, v.version_number as versionNumber,
                    v.storage_provider_id as storageProviderId, v.public_url as versionPublicUrl,
                    iv.id as variantId, iv.public_url as variantPublicUrl
                FROM media_assets a
                JOIN media_asset_versions v
                    ON v.asset_id = a.id AND v.version_number = a.current_version_number
                LEFT JOIN media_image_variants iv
                    ON iv.version_id = v.id AND iv.variant_key = 'w300'
                WHERE a.id IN (?, ?, ?)
                  AND a.media_type = 'IMAGE'
                  AND a.status = 'ACTIVE'
                  AND a.visibility = 'PUBLIC'
                  AND v.storage_provider_id = 'cloudinary'
                """,
                seededMediaIds.get(0).toString(),
                seededMediaIds.get(1).toString(),
                seededMediaIds.get(2).toString()
        );
        assertThat(explainMedia).isNotEmpty();
        assertThat(capturedSnapshots).hasSize(8);
    }

    @Test
    @DisplayName("K4-TX-03: Real MySQL JpaTransactionManager isolates Watch optional character failure across physical REQUIRES_NEW rollback, simulated Media outage, and test-only injected JDBC commit failure")
    void shouldIsolateWatchOptionalCharacterFailureFromOuterRealMySqlTransaction() {
        String slug = "k4-tx-" + UUID.randomUUID().toString().substring(0, 8);
        ScreenTitle title = seedTitle(slug, "Kiếm Lai TX Isolation", ScreenStructure.FEATURE, ScreenPublicationStatus.PUBLISHED);
        ScreenEntry featureEntry = seedEntry(title.getId(), "ban-chieu-chinh", ScreenEntryType.FEATURE, null, ScreenPublicationStatus.PUBLISHED);
        UUID coverId = seedPublicCloudinaryImageAsset();
        UUID charA = seedWikiArticle("Lý Nhị", "k4-ly-nhi-" + UUID.randomUUID().toString().substring(0, 6), "CHARACTER", "PUBLISHED", coverId);
        characterRepository.save(ScreenEntryCharacter.create(UUID.randomUUID(), featureEntry.getId(), charA, 0, T0));

        TransactionTemplate outerWriteTx = new TransactionTemplate(transactionManager);

        // Case A: Application exception (wrong entry ID) inside physical MySQL REQUIRES_NEW triggers physical rollback of inner tx only
        metrics.reset();
        String marker1 = "Outer Committed After Physical REQUIRES_NEW Rollback";
        PublicScreenCharacterListDTO innerFailResult = outerWriteTx.execute(status -> {
            jdbcTemplate.update("UPDATE screen_titles SET title = ? WHERE id = ?", marker1, title.getId().toString());
            PublicScreenCharacterListDTO watchRes = getPublicEntryCharactersUseCase.loadForWatchSafely(title.getId(), UUID.randomUUID());
            assertThat(status.isRollbackOnly()).isFalse();
            return watchRes;
        });

        assertThat(innerFailResult).isNotNull();
        assertThat(innerFailResult.unavailable()).isTrue();
        assertThat(metrics.rollbackCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.commitCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT title FROM screen_titles WHERE id = ?", String.class, title.getId().toString()
        )).isEqualTo(marker1);

        // Case B: Simulated Media outage during Wiki resolution inside active outer real MySQL tx
        metrics.reset();
        coverDeliveryPort.reset();
        coverDeliveryPort.failNextCall.set(true);
        String marker2 = "Outer Committed After Simulated Media Outage";
        PublicScreenCharacterListDTO mediaFailResult = outerWriteTx.execute(status -> {
            jdbcTemplate.update("UPDATE screen_titles SET title = ? WHERE id = ?", marker2, title.getId().toString());
            PublicScreenCharacterListDTO watchRes = getPublicEntryCharactersUseCase.loadForWatchSafely(title.getId(), featureEntry.getId());
            assertThat(status.isRollbackOnly()).isFalse();
            return watchRes;
        });

        assertThat(mediaFailResult).isNotNull();
        assertThat(mediaFailResult.unavailable()).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT title FROM screen_titles WHERE id = ?", String.class, title.getId().toString()
        )).isEqualTo(marker2);

        // Case C: Test-only injected JDBC Connection.commit() SQLException on the isolated REQUIRES_NEW read-only connection
        metrics.reset();
        coverDeliveryPort.reset();
        metrics.injectNextReadOnlyCommitFailure.set(true);
        String marker3 = "Outer Committed After Injected JDBC Commit Failure";
        PublicScreenCharacterListDTO commitFailResult = outerWriteTx.execute(status -> {
            jdbcTemplate.update("UPDATE screen_titles SET title = ? WHERE id = ?", marker3, title.getId().toString());
            PublicScreenCharacterListDTO watchRes = getPublicEntryCharactersUseCase.loadForWatchSafely(title.getId(), featureEntry.getId());
            assertThat(status.isRollbackOnly()).isFalse();
            return watchRes;
        });

        assertThat(commitFailResult).isNotNull();
        assertThat(commitFailResult.unavailable()).isTrue();
        assertThat(metrics.injectedCommitFailureCount.get()).isEqualTo(1);
        assertThat(metrics.commitCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT title FROM screen_titles WHERE id = ?", String.class, title.getId().toString()
        )).isEqualTo(marker3);
    }
}
