package com.universe.homepage.infrastructure.persistence;

import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.GetActivePublishedHomepageSnapshotUseCase;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UpdateHomepageMediaRightsUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageTypographyConfig;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
import com.universe.homepage.infrastructure.cache.CaffeinePublicHomepageSnapshotCache;
import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.ChangeMediaVisibilityCommand;
import com.universe.media.application.asset.ChangeMediaVisibilityUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.domain.MediaVisibility;
import com.universe.test.TestDatabaseSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real isolated MySQL 8 integration suite verifying:
 * <ul>
 *   <li>Flyway V109 + V110 schema & Hibernate {@code ddl-auto=validate}</li>
 *   <li>Draft save, draft/publish isolation, optimistic locking, atomic publication, failed-publish preservation</li>
 *   <li>Historical revision restore preserving exact pinned Media version (V1) after V2 is uploaded</li>
 *   <li>INT-F02 conservative fail-closed version-scoped rights (V2 never inherits V1 approval)</li>
 *   <li>INT-F01 real Spring AOP {@code AFTER_COMMIT} {@code REQUIRES_NEW} cache refresh & rollback isolation</li>
 *   <li>INT-F03 Media lifecycle guards & deterministic concurrent publish vs. rights revocation under {@link CountDownLatch}</li>
 *   <li>Warm-cache 0 homepage SQL statements via Hibernate {@link Statistics}</li>
 *   <li>Restart hydration & revocation fallback to built-in HOME04 defaults</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.flyway.enabled=true",
        "security.remember-me.key=mysql-integration-test-remember-me-key-1234567890",
        "spring.mail.username=test@localhost",
        "spring.mail.password=test-only-mail-pass",
        "spring.security.oauth2.client.registration.google.client-id=test-google-client-id",
        "spring.security.oauth2.client.registration.google.client-secret=test-google-client-secret",
        "cloudinary.cloud_name=test-cloud",
        "cloudinary.api_key=test-key",
        "cloudinary.api_secret=test-secret"
})
class HomepageMySQLPersistenceAndTransactionIntegrationTest {

    private static final Instant FIXED_TIME = Instant.parse("2026-12-16T03:30:00Z");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private SaveHomepageDraftUseCase saveDraftUseCase;
    @Autowired private PublishHomepageDraftUseCase publishDraftUseCase;
    @Autowired private RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase;
    @Autowired private RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase;
    @Autowired private UpdateHomepageMediaRightsUseCase updateRightsUseCase;
    @Autowired private PublicHomepageReadContract publicHomepageReadContract;
    @Autowired private HomepagePublishedSnapshotLoader snapshotLoader;
    @Autowired private PublicHomepageSnapshotCachePort snapshotCache;
    @Autowired private HomepageConfigurationRepositoryPort homepageRepository;
    @Autowired private ChangeMediaVisibilityUseCase changeMediaVisibilityUseCase;
    @Autowired private ArchiveMediaAssetUseCase archiveMediaAssetUseCase;
    @Autowired private DeleteMediaAssetUseCase deleteMediaAssetUseCase;

    private UUID actorId;
    private final java.util.List<UUID> createdMediaAssetIds = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        actorId = UUID.randomUUID();
        createdMediaAssetIds.clear();
        cleanupHomepageTables();
        snapshotCache.invalidateIncludingLastKnownGood();
    }

    @AfterEach
    void tearDown() {
        cleanupHomepageTables();
        for (UUID assetId : createdMediaAssetIds) {
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
        }
        createdMediaAssetIds.clear();
        snapshotCache.invalidateIncludingLastKnownGood();
    }

    @Test
    @DisplayName("I5-1: V109 + V110 tables/constraints exist; draft save, optimistic lock, atomic publish, warm-cache 0 SQL, and restart hydration")
    void draftSaveOptimisticLockPublishWarmCacheZeroSqlAndRestartHydration() {
        // Verify isolated test DB identity and Flyway V109/V110 tables
        String dbName = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        assertThat(dbName).endsWith("_test").doesNotContain("kiemlai_universe");

        List<String> tables = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                String.class
        );
        assertThat(tables).containsExactlyInAnyOrder(
                "homepage_revisions",
                "homepage_config_state",
                "homepage_revision_asset_refs",
                "homepage_media_rights",
                "homepage_media_version_rights"
        );

        // Seed synthetic eligible Cloudinary image asset V1 + version-scoped approval
        UUID assetId = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        String urlV1 = "https://res.cloudinary.com/demo/image/upload/v1/home-v1.webp";
        insertSyntheticImageAsset(assetId, 1, "PUBLIC", "ACTIVE");
        insertSyntheticImageVersion(verV1, assetId, 1, urlV1, "home-v1.webp");

        // 1. Create and save draft (unapproved rights still allowed in DRAFT, blocked on PUBLISH)
        HomepageConfigurationPayload draftPayload = payloadWithAsset(assetId, verV1, "Kiếm Lai Bản Nháp 1", 50, 42, 115);
        HomepageConfigState afterSave = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, draftPayload, "Initial draft", actorId)
        );
        assertThat(afterSave.version()).isEqualTo(1L);
        assertThat(afterSave.draftRevisionId()).isNotNull();
        assertThat(afterSave.publishedRevisionId()).isNull();

        // Draft/publication isolation: Public still serves built-in defaults
        PublicHomepageSnapshotDTO beforePublish = publicHomepageReadContract.getActivePublishedSnapshot();
        assertThat(beforePublish.usingBuiltInDefaults()).isTrue();
        assertThat(beforePublish.hero().heading()).isEqualTo("Kiếm Lai");

        // Optimistic concurrency: stale version 0 rejected
        assertThatThrownBy(() -> saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, draftPayload, "Stale save", actorId)
        )).isInstanceOf(HomepageOptimisticLockException.class);

        // CLOSE01 Addendum: Explicitly REVOKED version blocks publish cleanly while leaving published state untouched
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV1, HomepageRightsStatus.REVOKED, "Temporarily blocked", actorId
        ));
        assertThatThrownBy(() -> publishDraftUseCase.execute(
                new PublishHomepageDraftCommand(afterSave.version(), "Blocked while revoked", actorId)
        )).isInstanceOf(HomepagePublishBlockedException.class);
        assertThat(homepageRepository.findState().orElseThrow().publishedRevisionId()).isNull();

        // Internal UpdateHomepageMediaRightsUseCase still rejects broad asset-level PUBLIC_RIGHTS_APPROVED without versionId
        assertThatThrownBy(() -> updateRightsUseCase.execute(
                new UpdateHomepageMediaRightsCommand(assetId, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Invalid broad", actorId)
        )).isInstanceOf(IllegalArgumentException.class);

        // Clearing revocation back to PENDING_RIGHTS makes eligible asset publishable without manual approval
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV1, HomepageRightsStatus.PENDING_RIGHTS, "Unblocked", actorId
        ));

        // 2. Atomic publication + INT-F01 AFTER_COMMIT REQUIRES_NEW cache refresh
        HomepageRevision pub1 = publishDraftUseCase.execute(
                new PublishHomepageDraftCommand(afterSave.version(), "Release #1", actorId)
        );
        assertThat(pub1.revisionNumber()).isEqualTo(1);
        assertThat(pub1.status()).isEqualTo(HomepageRevisionStatus.PUBLISHED);

        // Reference index consistency in MySQL
        Integer pubRefCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM homepage_revision_asset_refs WHERE revision_id = ? AND media_asset_id = ? AND media_version_id = ?",
                Integer.class,
                pub1.id().toString(),
                assetId.toString(),
                verV1.toString()
        );
        assertThat(pubRefCount).isEqualTo(12); // 6 scenes * (desktop + mobile)

        // Warm-cache 0 SQL verification: afterCommit ALREADY proactively refreshed cache in fresh REQUIRES_NEW tx!
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        for (int i = 0; i < 10; i++) {
            PublicHomepageSnapshotDTO warm = publicHomepageReadContract.getActivePublishedSnapshot();
            assertThat(warm.usingBuiltInDefaults()).isFalse();
            assertThat(warm.revisionNumber()).isEqualTo(1);
            assertThat(warm.hero().heading()).isEqualTo("Kiếm Lai Bản Nháp 1");
            assertThat(warm.hero().desktopImageUrl()).isEqualTo(urlV1);
            assertThat(warm.hero().desktopImageVersionId()).isEqualTo(verV1);
            assertThat(warm.hero().contentDesktopX()).isEqualTo(50);
            assertThat(warm.hero().contentDesktopY()).isEqualTo(42);
            assertThat(warm.hero().typographyDesktop().headingScale()).isEqualTo(115);
        }
        assertThat(stats.getPrepareStatementCount())
                .as("Warm cache reads must execute 0 homepage SQL statements")
                .isZero();

        // 3. Restart hydration simulation: brand new empty Caffeine cache hydrates persisted rev #1 from MySQL
        CaffeinePublicHomepageSnapshotCache restartedCache = new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        GetActivePublishedHomepageSnapshotUseCase restartedReadUseCase =
                new GetActivePublishedHomepageSnapshotUseCase(restartedCache, snapshotLoader);
        restartedReadUseCase.hydrateOnStartup();
        stats.clear();
        PublicHomepageSnapshotDTO hydrated = restartedReadUseCase.getActivePublishedSnapshot();
        assertThat(hydrated.revisionNumber()).isEqualTo(1);
        assertThat(hydrated.hero().desktopImageUrl()).isEqualTo(urlV1);
        assertThat(stats.getPrepareStatementCount()).isZero();
    }

    @Test
    @DisplayName("I5-2: INT-F02 version-scoped rights, V1 pinning after V2 upload, historical restore, and Media lifecycle guards")
    void versionScopedRightsPinningRestoreAndMediaLifecycleSafeguards() {
        UUID assetId = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID verV2 = UUID.randomUUID();
        String urlV1 = "https://res.cloudinary.com/demo/image/upload/v1/art-v1.webp";
        String urlV2 = "https://res.cloudinary.com/demo/image/upload/v2/art-v2.webp";

        insertSyntheticImageAsset(assetId, 1, "PUBLIC", "ACTIVE");
        insertSyntheticImageVersion(verV1, assetId, 1, urlV1, "art-v1.webp");
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "V1 approved", actorId
        ));

        // Publish R1 pinned to V1
        HomepageConfigState s1 = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, payloadWithAsset(assetId, verV1, "Bản V1", 50, 30, 100), "R1", actorId)
        );
        HomepageRevision rev1 = publishDraftUseCase.execute(new PublishHomepageDraftCommand(s1.version(), "Pub R1", actorId));
        assertThat(rev1.revisionNumber()).isEqualTo(1);

        // Upload V2 onto the SAME assetA (current_version_number -> 2)
        jdbcTemplate.update("UPDATE media_assets SET current_version_number = 2 WHERE id = ?", assetId.toString());
        insertSyntheticImageVersion(verV2, assetId, 2, urlV2, "art-v2.webp");

        // Explicitly revoking V2 blocks publishing V2 while keeping existing published R1 (V1) intact and live!
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV2, HomepageRightsStatus.REVOKED, "V2 blocked", actorId
        ));
        long stateVer = homepageRepository.findState().orElseThrow().version();
        HomepageConfigState s2 = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(stateVer, payloadWithAsset(assetId, verV2, "Bản V2 Bị Chặn", 50, 30, 100), "Draft V2", actorId)
        );
        assertThatThrownBy(() -> publishDraftUseCase.execute(
                new PublishHomepageDraftCommand(s2.version(), "Try V2 revoked", actorId)
        )).isInstanceOf(HomepagePublishBlockedException.class);

        // Existing published R1 (V1) stays intact and live!
        PublicHomepageSnapshotDTO stillV1 = publicHomepageReadContract.getActivePublishedSnapshot();
        assertThat(stillV1.revisionNumber()).isEqualTo(1);
        assertThat(stillV1.hero().desktopImageVersionId()).isEqualTo(verV1);
        assertThat(stillV1.hero().desktopImageUrl()).isEqualTo(urlV1);

        // Unblock V2 -> publish R2 pinned to V2 without requiring manual PUBLIC_RIGHTS_APPROVED
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV2, HomepageRightsStatus.PENDING_RIGHTS, "V2 unblocked", actorId
        ));
        HomepageRevision rev2 = publishDraftUseCase.execute(new PublishHomepageDraftCommand(s2.version(), "Pub R2", actorId));
        assertThat(rev2.revisionNumber()).isEqualTo(2);
        assertThat(publicHomepageReadContract.getActivePublishedSnapshot().hero().desktopImageUrl()).isEqualTo(urlV2);

        // Restore historical R1 into draft -> does NOT publish automatically, preserves V1 (not V2!)
        long verAfterR2 = homepageRepository.findState().orElseThrow().version();
        HomepageConfigState afterRestore = restoreRevisionUseCase.execute(
                new RestoreHomepageRevisionCommand(verAfterR2, rev1.id(), actorId)
        );
        assertThat(afterRestore.publishedRevisionId()).isEqualTo(rev2.id());
        assertThat(publicHomepageReadContract.getActivePublishedSnapshot().revisionNumber()).isEqualTo(2);

        HomepageRevision restoredDraft = homepageRepository.findRevisionById(afterRestore.draftRevisionId()).orElseThrow();
        assertThat(restoredDraft.payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(verV1);

        // Publish restored draft -> R3 serves exact pinned historical V1 URL even while V2 is current!
        HomepageRevision rev3 = publishDraftUseCase.execute(
                new PublishHomepageDraftCommand(afterRestore.version(), "Re-publish V1", actorId)
        );
        assertThat(rev3.revisionNumber()).isEqualTo(3);
        PublicHomepageSnapshotDTO restoredLive = publicHomepageReadContract.getActivePublishedSnapshot();
        assertThat(restoredLive.revisionNumber()).isEqualTo(3);
        assertThat(restoredLive.hero().desktopImageVersionId()).isEqualTo(verV1);
        assertThat(restoredLive.hero().desktopImageUrl()).isEqualTo(urlV1);

        // Media lifecycle safeguards: PUBLIC -> PRIVATE, Archive, and Delete are ALL blocked by Homepage reference guard
        assertThatThrownBy(() -> changeMediaVisibilityUseCase.execute(
                new ChangeMediaVisibilityCommand(assetId, MediaVisibility.PRIVATE)
        )).isInstanceOf(MediaAssetReferencedException.class);
        assertThatThrownBy(() -> archiveMediaAssetUseCase.execute(new ArchiveMediaAssetCommand(assetId)))
                .isInstanceOf(MediaAssetReferencedException.class);
        assertThatThrownBy(() -> deleteMediaAssetUseCase.execute(new DeleteMediaAssetCommand(assetId)))
                .isInstanceOf(MediaAssetReferencedException.class);

        // Restore defaults into draft does NOT unpublish live R3
        long verAfterR3 = homepageRepository.findState().orElseThrow().version();
        HomepageConfigState afterDef = restoreDefaultsUseCase.execute(verAfterR3, actorId);
        assertThat(afterDef.publishedRevisionId()).isEqualTo(rev3.id());
        assertThat(publicHomepageReadContract.getActivePublishedSnapshot().revisionNumber()).isEqualTo(3);
    }

    @Test
    @DisplayName("I5-3: INT-F01 rollback never promotes cache + INT-F03 deterministic concurrent publish vs. rights revocation")
    void rollbackIsolationAndDeterministicConcurrentPublishVsRevocation() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        String urlV1 = "https://res.cloudinary.com/demo/image/upload/v1/race-v1.webp";

        insertSyntheticImageAsset(assetId, 1, "PUBLIC", "ACTIVE");
        insertSyntheticImageVersion(verV1, assetId, 1, urlV1, "race-v1.webp");
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved", actorId
        ));

        HomepageConfigState saved = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, payloadWithAsset(assetId, verV1, "Rollback Test", 50, 50, 100), "Draft", actorId)
        );

        // Part A (INT-F01): Outer transaction rolls back after PublishHomepageDraftUseCase finishes -> cache MUST NOT promote!
        TransactionTemplate rollbackTx = new TransactionTemplate(transactionManager);
        rollbackTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        long genBeforeRollback = snapshotCache.currentGeneration();
        rollbackTx.executeWithoutResult(status -> {
            publishDraftUseCase.execute(new PublishHomepageDraftCommand(saved.version(), "Will roll back", actorId));
            status.setRollbackOnly();
        });
        assertThat(snapshotCache.currentGeneration()).isEqualTo(genBeforeRollback);
        assertThat(publicHomepageReadContract.getActivePublishedSnapshot().usingBuiltInDefaults()).isTrue();
        assertThat(homepageRepository.findState().orElseThrow().publishedRevisionId()).isNull();

        // Part B (INT-F03): Deterministic concurrent Publish vs. Rights Revocation via CountDownLatch
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            long expectedVersion = homepageRepository.findState().orElseThrow().version();
            Future<String> publishFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    publishDraftUseCase.execute(new PublishHomepageDraftCommand(expectedVersion, "Race pub", actorId));
                    return "PUBLISHED";
                } catch (HomepagePublishBlockedException blocked) {
                    return "BLOCKED";
                }
            });
            Future<String> revokeFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                        assetId, verV1, HomepageRightsStatus.REVOKED, "Revoked during race", actorId
                ));
                return "REVOKED";
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            String pubOutcome = publishFuture.get(15, TimeUnit.SECONDS);
            String revOutcome = revokeFuture.get(15, TimeUnit.SECONDS);

            assertThat(revOutcome).isEqualTo("REVOKED");
            assertThat(pubOutcome).isIn("PUBLISHED", "BLOCKED");

            // Regardless of which lock order winner committed first, final public read MUST fail closed to built-in defaults!
            PublicHomepageSnapshotDTO finalSnap = publicHomepageReadContract.getActivePublishedSnapshot();
            assertThat(finalSnap.usingBuiltInDefaults())
                    .as("Revoked version must never remain deliverable after concurrent publish/revoke race (outcome=%s)", pubOutcome)
                    .isTrue();
            assertThat(finalSnap.hero().desktopImageUrl()).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("I5-4: INT-F09 rights ownership & asset-wide REVOKED kill-switch + INT-F11 non-Cloudinary raw URL fail-closed in MySQL")
    void versionRightsOwnershipValidationAssetRevokedKillSwitchAndAuthoritativeDeliveryInMySQL() {
        UUID assetA = UUID.randomUUID();
        UUID verA1 = UUID.randomUUID();
        UUID assetB = UUID.randomUUID();
        UUID verB1 = UUID.randomUUID();
        UUID localAsset = UUID.randomUUID();
        UUID localVer = UUID.randomUUID();

        insertSyntheticImageAsset(assetA, 1, "PUBLIC", "ACTIVE");
        insertSyntheticImageVersion(verA1, assetA, 1, "https://res.cloudinary.com/demo/image/upload/v1/a1.webp", "a1.webp");
        insertSyntheticImageAsset(assetB, 1, "PUBLIC", "ACTIVE");
        insertSyntheticImageVersion(verB1, assetB, 1, "https://res.cloudinary.com/demo/image/upload/v1/b1.webp", "b1.webp");

        // INT-F09: Nonexistent asset, nonexistent version, and cross-asset (assetA, verB1) are ALL rejected before DB persistence
        assertThatThrownBy(() -> updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                UUID.randomUUID(), verA1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "missing asset", actorId
        ))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, UUID.randomUUID(), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "missing version", actorId
        ))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verB1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "cross-asset version", actorId
        ))).isInstanceOf(IllegalArgumentException.class);

        Integer versionRightsRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM homepage_media_version_rights", Integer.class
        );
        assertThat(versionRightsRows).isZero();

        // INT-F09: Asset-wide REVOKED kill-switch prevents approving individual version and overrides any prior version approval
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, HomepageRightsStatus.REVOKED, "Global kill-switch", actorId
        ));
        assertThatThrownBy(() -> updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verA1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Must not bypass kill-switch", actorId
        ))).isInstanceOf(IllegalStateException.class);

        // INT-F11: Non-Cloudinary provider with raw HTTPS public_url MUST fail closed (no raw publicUrl fallback!)
        insertSyntheticImageAsset(localAsset, 1, "PUBLIC", "ACTIVE");
        Timestamp ts = Timestamp.from(FIXED_TIME);
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, public_url, content_hash, content_hash_status, mime_type, size_bytes, original_filename, created_at) "
                        + "VALUES (?, ?, 1, 'local', ?, 'https://unapproved.example.com/bypass.webp', ?, 'SERVER_COMPUTED', 'image/webp', 32000, 'bypass.webp', ?)",
                localVer.toString(), localAsset.toString(), "homepage/local/" + localVer, "b".repeat(64), ts
        );
        updateRightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                localAsset, localVer, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved synthetic non-cloudinary", actorId
        ));

        HomepageConfigState savedLocal = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, payloadWithAsset(localAsset, localVer, "Bypass Attempt", 50, 50, 100), "Local provider draft", actorId)
        );
        assertThatThrownBy(() -> publishDraftUseCase.execute(
                new PublishHomepageDraftCommand(savedLocal.version(), "Must block non-cloudinary", actorId)
        )).isInstanceOf(HomepagePublishBlockedException.class);
        assertThat(publicHomepageReadContract.getActivePublishedSnapshot().usingBuiltInDefaults()).isTrue();
    }

    private void cleanupHomepageTables() {
        jdbcTemplate.update("UPDATE homepage_config_state SET published_revision_id = NULL, draft_revision_id = NULL");
        jdbcTemplate.update("DELETE FROM homepage_config_state");
        jdbcTemplate.update("DELETE FROM homepage_revision_asset_refs");
        jdbcTemplate.update("UPDATE homepage_revisions SET source_revision_id = NULL");
        jdbcTemplate.update("DELETE FROM homepage_revisions");
        jdbcTemplate.update("DELETE FROM homepage_media_version_rights");
        jdbcTemplate.update("DELETE FROM homepage_media_rights");
    }

    private void insertSyntheticImageAsset(UUID assetId, int currentVerNum, String visibility, String status) {
        createdMediaAssetIds.add(assetId);
        Timestamp ts = Timestamp.from(FIXED_TIME);
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'IMAGE', ?, ?, ?, 'homepage', ?, ?, 0)",
                assetId.toString(), visibility, status, currentVerNum, ts, ts
        );
    }

    private void insertSyntheticImageVersion(UUID versionId, UUID assetId, int verNum, String publicUrl, String filename) {
        Timestamp ts = Timestamp.from(FIXED_TIME);
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, public_url, content_hash, content_hash_status, mime_type, size_bytes, original_filename, created_at) "
                        + "VALUES (?, ?, ?, 'cloudinary', ?, ?, ?, 'SERVER_COMPUTED', 'image/webp', 64000, ?, ?)",
                versionId.toString(),
                assetId.toString(),
                verNum,
                "homepage/test/" + versionId,
                publicUrl,
                String.format("%064x", verNum),
                filename,
                ts
        );
    }

    private static HomepageConfigurationPayload payloadWithAsset(
            UUID assetId,
            UUID versionId,
            String heroHeading,
            int posX,
            int posY,
            int headingScale
    ) {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            scenes.put(key, new HomepageSceneConfig(
                    key,
                    assetId, versionId,
                    assetId, versionId,
                    false, null, null,
                    false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(),
                    d.focalMobileX(), d.focalMobileY(),
                    key == HomepageSceneKey.HERO ? Integer.valueOf(posX) : d.contentDesktopX(),
                    key == HomepageSceneKey.HERO ? Integer.valueOf(posY) : d.contentDesktopY(),
                    d.contentMobileX(), d.contentMobileY(),
                    key == HomepageSceneKey.HERO ? heroHeading : d.heading(),
                    d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    key == HomepageSceneKey.HERO && headingScale != 100
                            ? new HomepageTypographyConfig("BE_VIETNAM_PRO", headingScale, 100, null, "BOLD", "#FAF7F0", "CENTER")
                            : null,
                    null
            ));
        }
        return new HomepageConfigurationPayload(2, scenes);
    }
}
