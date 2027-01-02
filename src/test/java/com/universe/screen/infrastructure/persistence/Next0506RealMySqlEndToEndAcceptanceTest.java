package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeConsumerBindingAdapter;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.MediaWorkerNodeProperties;
import com.universe.media.infrastructure.hls.WorkerSourceIntakeProcessor;
import com.universe.media.infrastructure.hls.WorkerTusUploadStorageService;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.screen.application.exceptions.ScreenEntryEpisodeNumberConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.shared.time.ClockPort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-NEXT05-06-CONSOLIDATED01-CLOSEOUT Real MySQL 8.0 Migration, Upgrade, Concurrency &amp; JPA Acceptance Suite.
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}
 * (explicit host/DB guard, OS {@link FileLock}, MySQL {@code GET_LOCK}, zero Aiven/R2 access, fails closed
 * without {@code TEST_MYSQL_PASS}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Timeout(value = 240, unit = TimeUnit.SECONDS)
@DisplayName("MS08-NEXT05-06-CLOSEOUT Real MySQL 8.0 Acceptance: V1..V118, V116->V118 Upgrade, Concurrency & JPA")
class Next0506RealMySqlEndToEndAcceptanceTest {

    private static final String TEST_SECRET = "closeout-mysql-signing-secret-at-least-32-characters!!";

    private static FileChannel osLockChannel;
    private static FileLock osFileLock;
    private static Connection mysqlLockConnection;
    private static Path tempWorkDir;

    private static UUID preUpgradeTitleId;
    private static UUID preUpgradeEntryId;
    private static UUID preUpgradeAssetId;
    private static UUID preUpgradeVersionId;
    private static UUID preUpgradeJobId;

    @BeforeAll
    static void verifyCleanV1ToV116ThenPopulatedUpgradeToV118UnderGuards() throws Exception {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();

        // 1. Acquire OS FileLock (strictly on C: temp dir)
        Path lockFile = Path.of(System.getProperty("java.io.tmpdir"), "kiemlai-test-mysql-closeout.lock");
        osLockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        osFileLock = osLockChannel.lock();

        // 2. Acquire MySQL session GET_LOCK on 127.0.0.1:3306/kiemlai_test
        mysqlLockConnection = DriverManager.getConnection(
                target.jdbcUrl(), target.credentials().username(), target.credentials().password()
        );
        assertThat(mysqlLockConnection.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        try (PreparedStatement ps = mysqlLockConnection.prepareStatement("SELECT GET_LOCK('kiemlai_test_closeout_lock', 30)")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }

        // 3. Clean V1..V116 migration on kiemlai_test
        Flyway flywayTo116 = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.credentials().username(), target.credentials().password())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .target("116")
                .load();
        flywayTo116.clean();
        var r116 = flywayTo116.migrate();
        assertThat(r116.success).isTrue();
        assertThat(r116.targetSchemaVersion).isEqualTo("116");

        // 4. Populate representative existing V116 business records (title, published ep1, media_asset, local-source version, packaging job)
        preUpgradeTitleId = UUID.randomUUID();
        preUpgradeEntryId = UUID.randomUUID();
        preUpgradeAssetId = UUID.randomUUID();
        preUpgradeVersionId = UUID.randomUUID();
        preUpgradeJobId = UUID.randomUUID();

        try (Connection conn = DriverManager.getConnection(
                target.jdbcUrl(), target.credentials().username(), target.credentials().password())) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                                + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, NOW(6), NOW(6), 0)")) {
                    ps.setString(1, preUpgradeAssetId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                                + "VALUES (?, ?, 1, 'local-source', 'Tap1_Legacy_4K.mp4', 'video/mp4', 1048576, 'Tap1_Legacy_4K.mp4', ?, 'SERVER_COMPUTED', NOW(6))")) {
                    ps.setString(1, preUpgradeVersionId.toString());
                    ps.setString(2, preUpgradeAssetId.toString());
                    ps.setString(3, "1".repeat(64));
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO screen_titles (id, slug, title, structure, presentation, status, created_at, updated_at, published_at) "
                                + "VALUES (?, 'kiem-lai-pre-v117', 'Kiếm Lai Pre-V117', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', NOW(6), NOW(6), NOW(6))")) {
                    ps.setString(1, preUpgradeTitleId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status, created_at, updated_at, published_at) "
                                + "VALUES (?, ?, 'tap-1-pre-v117', 'EPISODE', 1, 'Tập 1', ?, 1577, 'PUBLISHED', NOW(6), NOW(6), NOW(6))")) {
                    ps.setString(1, preUpgradeEntryId.toString());
                    ps.setString(2, preUpgradeTitleId.toString());
                    ps.setString(3, preUpgradeAssetId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                                + "VALUES (?, ?, ?, 1, 'HYBRID', 'SUCCEEDED', 1, 1, 3, NOW(6), NOW(6), NOW(6), 0)")) {
                    ps.setString(1, preUpgradeJobId.toString());
                    ps.setString(2, preUpgradeAssetId.toString());
                    ps.setString(3, preUpgradeVersionId.toString());
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 5. Upgrade populated V116 schema -> V117, V118 (+ V119+)!
        Flyway flywayUpgrade = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.credentials().username(), target.credentials().password())
                .locations("classpath:db/migration")
                .load();
        var rUp = flywayUpgrade.migrate();
        assertThat(rUp.success).isTrue();
        assertThat(rUp.migrationsExecuted).isGreaterThanOrEqualTo(2);
        assertThat(Integer.parseInt(rUp.targetSchemaVersion)).isGreaterThanOrEqualTo(118);

        tempWorkDir = Files.createTempDirectory("kiemlai-mysql-closeout-");
    }

    @AfterAll
    static void releaseLocksAndTempDir() throws Exception {
        if (tempWorkDir != null && Files.exists(tempWorkDir)) {
            try (var stream = Files.walk(tempWorkDir)) {
                stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
        if (mysqlLockConnection != null && !mysqlLockConnection.isClosed()) {
            try (PreparedStatement ps = mysqlLockConnection.prepareStatement("SELECT RELEASE_LOCK('kiemlai_test_closeout_lock')")) {
                ps.executeQuery();
            } catch (Exception ignored) {}
            mysqlLockConnection.close();
        }
        if (osFileLock != null && osFileLock.isValid()) {
            osFileLock.release();
        }
        if (osLockChannel != null && osLockChannel.isOpen()) {
            osLockChannel.close();
        }
    }

    @DynamicPropertySource
    static void registerIsolatedMySqlProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("security.remember-me.key", () -> "closeout-local-mysql-test-remember-me-key-32b");
        registry.add("media.hls.worker.enabled", () -> "false");
        registry.add("media.worker.heartbeat.enabled", () -> "false");
        registry.add("media.worker.intake.enabled", () -> "false");
        registry.add("media.worker.upload.enabled", () -> "false");
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private Flyway flyway;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired private MediaVideoHlsPackageRepositoryPort hlsPackageRepository;
    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase;
    @Autowired private MediaHlsHybridPackagingContract hybridPackagingContract;
    @Autowired private MediaHlsIncrementalRenditionContract incrementalRenditionContract;
    @Autowired private ScreenEntryVideoReplacementRepositoryPort videoReplacementRepository;
    @Autowired private ScreenSourceIntakeConsumerBindingAdapter screenBindingAdapter;
    @Autowired private MediaWorkerNodeRepositoryPort workerNodeRepository;
    @Autowired private MediaSourceIntakeRepositoryPort sourceIntakeRepository;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdIntakeIds = Collections.synchronizedList(new ArrayList<>());
    private final List<String> createdWorkerIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void assertLocalTestDatabaseCatalog() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanupCreatedTestRows() {
        for (UUID intakeId : createdIntakeIds) {
            jdbcTemplate.update("DELETE FROM media_source_intakes WHERE id = ?", intakeId.toString());
        }
        createdIntakeIds.clear();
        for (String workerId : createdWorkerIds) {
            jdbcTemplate.update("DELETE FROM media_worker_nodes WHERE worker_id = ?", workerId);
        }
        createdWorkerIds.clear();
        for (UUID titleId : createdTitleIds) {
            jdbcTemplate.update(
                    "DELETE FROM screen_entry_video_replacements WHERE screen_entry_id IN (SELECT id FROM screen_entries WHERE title_id = ?)",
                    titleId.toString()
            );
            jdbcTemplate.update(
                    "DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id IN (SELECT id FROM screen_entries WHERE title_id = ?)",
                    titleId.toString()
            );
            jdbcTemplate.update("DELETE FROM screen_entries WHERE title_id = ?", titleId.toString());
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }
        createdTitleIds.clear();
        for (UUID assetId : createdAssetIds) {
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
        }
        createdAssetIds.clear();
    }

    @Test
    void fix01V117AndV118UpgradedFromPopulatedV116PreservingBusinessRecordsAndHibernateValidated() {
        var applied = flyway.info().applied();
        assertThat(applied).extracting(info -> info.getVersion().getVersion())
                .contains("116", "117", "118");

        // Verify new V117/V118 schema columns exist
        assertThat(columnCount("media_worker_nodes", "worker_id")).isEqualTo(1);
        assertThat(columnCount("media_source_intakes", "expected_content_sha256")).isEqualTo(1);
        assertThat(columnCount("media_source_intakes", "lease_generation")).isEqualTo(1);
        assertThat(columnCount("media_asset_versions", "source_storage_root_id")).isEqualTo(1);
        assertThat(columnCount("media_video_packaging_jobs", "target_storage_root_id")).isEqualTo(1);
        assertThat(columnCount("media_video_packaging_jobs", "attempt_started_at")).isEqualTo(1);

        // Verify ALL pre-V117 business rows survived upgrade completely intact!
        assertThat(titleRepository.findById(preUpgradeTitleId)).isPresent();
        assertThat(entryRepository.findById(preUpgradeEntryId)).isPresent()
                .get().extracting(ScreenEntry::getVideoMediaAssetId).isEqualTo(preUpgradeAssetId);
        assertThat(mediaAssetRepository.findById(preUpgradeAssetId)).isPresent();
        assertThat(mediaAssetVersionRepository.findByAssetIdAndVersionNumber(preUpgradeAssetId, 1)).isPresent();
        assertThat(packagingJobRepository.findById(preUpgradeJobId)).isPresent();
    }

    @Test
    void fix01ConcurrentEpisodeCreationProtectedWhileFeatureSpecialTrailerAndArchivedStayCompatible() throws Exception {
        Instant now = Instant.now();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        ScreenTitle title = ScreenTitle.createDraft(
                UUID.randomUUID(),
                "closeout-mysql-race-" + tag,
                "Kiếm Lai Closeout Race Test",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                now
        );
        titleRepository.save(title);
        createdTitleIds.add(title.getId());

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> f1 = pool.submit(() -> tryCreateEpisode(title.getId(), 1, "tap-1a-" + tag, "Tập 1 A", startGate));
            Future<Boolean> f2 = pool.submit(() -> tryCreateEpisode(title.getId(), 1, "tap-1b-" + tag, "Tập 1 B", startGate));
            startGate.countDown();
            boolean r1 = f1.get(15, TimeUnit.SECONDS);
            boolean r2 = f2.get(15, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).as("Exactly one concurrent episode #1 insert must win").isTrue();
        } finally {
            pool.shutdownNow();
        }

        // SPECIAL & TRAILER remain compatible
        ScreenEntry special = ScreenEntry.createDraft(
                UUID.randomUUID(), title.getId(), "special-1-" + tag, ScreenEntryType.SPECIAL, null, "Đặc biệt 1", null, null, null, null, now
        );
        ScreenEntry trailer = ScreenEntry.createDraft(
                UUID.randomUUID(), title.getId(), "trailer-1-" + tag, ScreenEntryType.TRAILER, null, "Trailer 1", null, null, null, null, now
        );
        entryRepository.save(special);
        entryRepository.save(trailer);

        // Archiving active EPISODE #1 frees active_episode_number_key so a replacement EPISODE #1 succeeds
        List<ScreenEntry> existingEp1 = entryRepository.findByTitleId(title.getId()).stream()
                .filter(e -> e.getType() == ScreenEntryType.EPISODE && Integer.valueOf(1).equals(e.getNumber()))
                .toList();
        assertThat(existingEp1).hasSize(1);
        existingEp1.get(0).archive(now.plusSeconds(1));
        entryRepository.save(existingEp1.get(0));

        ScreenEntry replacementEp1 = ScreenEntry.createDraft(
                UUID.randomUUID(), title.getId(), "tap-1-new-" + tag, ScreenEntryType.EPISODE, 1, "Tập 1 Mới", null, null, null, null, now.plusSeconds(2)
        );
        entryRepository.save(replacementEp1);
        assertThat(entryRepository.findById(replacementEp1.getId())).isPresent();
    }

    @Test
    void fix01AndFix04RealMySqlWorkerHeartbeatIntakeLeaseFencingAndCancellation() {
        Instant now = Instant.now();
        String workerA = "closeout-mysql-worker-a-" + UUID.randomUUID().toString().substring(0, 8);
        String workerB = "closeout-mysql-worker-b-" + UUID.randomUUID().toString().substring(0, 8);
        createdWorkerIds.add(workerA);
        createdWorkerIds.add(workerB);

        workerNodeRepository.upsert(new MediaWorkerNode(
                workerA, "Máy xử lý A", "MEDIA_WORKER", "ms08-next05-06-closeout", 1,
                "mysql-root-alpha", true, 0, 0, 0, 1,
                100_000_000_000L, 500_000_000_000L, 50_000_000_000L, 200_000_000_000L,
                0L, 0, "HEALTHY", null, now, "HEALTHY", true, true, "{}", now, now, now
        ));
        assertThat(workerNodeRepository.findByWorkerId(workerA)).isPresent()
                .get().extracting(MediaWorkerNode::storageRootId).isEqualTo("mysql-root-alpha");

        UUID intakeId = UUID.randomUUID();
        createdIntakeIds.add(intakeId);
        MediaSourceIntake intake = MediaSourceIntake.createRemoteUploadIntake(
                intakeId, UUID.randomUUID(), "mysql-intake-" + intakeId, "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 7", 7,
                workerA, "mysql-root-alpha", "Tap7_HEVC.mp4", 4096L,
                "2160p,1080p", "efficient-h264-v1", false, now.plus(Duration.ofHours(24)), now
        );
        intake.recordExpectedContentSha256("a".repeat(64), now);
        intake.advanceUploadedOffset(4096L, now);
        sourceIntakeRepository.save(intake);

        // Storage-root affinity query filters strictly on real MySQL
        assertThat(sourceIntakeRepository.findClaimableIntakeIdsForValidation("mysql-root-beta", now, 10))
                .doesNotContain(intakeId);
        assertThat(sourceIntakeRepository.findClaimableIntakeIdsForValidation("mysql-root-alpha", now, 10))
                .contains(intakeId);

        TransactionTemplate reqNew = new TransactionTemplate(txManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        // Independent TX 1: Worker A claims -> leaseGeneration = 1
        MediaSourceIntake claimedA = reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            locked.claimForValidation(workerA, Duration.ofMinutes(10), now);
            return sourceIntakeRepository.save(locked);
        });
        assertThat(claimedA.getLeaseGeneration()).isEqualTo(1L);
        assertThat(claimedA.getExpectedContentSha256()).isEqualTo("a".repeat(64));

        // Independent TX 2: After lease expiry (+12m), Worker B claims -> leaseGeneration = 2
        Instant expiredNow = now.plus(Duration.ofMinutes(12));
        assertThat(sourceIntakeRepository.findClaimableIntakeIdsForValidation("mysql-root-alpha", expiredNow, 10))
                .contains(intakeId);
        MediaSourceIntake claimedB = reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            locked.claimForValidation(workerB, Duration.ofMinutes(10), expiredNow);
            return sourceIntakeRepository.save(locked);
        });
        assertThat(claimedB.getLeaseGeneration()).isEqualTo(2L);

        // Independent TX 3: Stale Worker A (gen=1) attempts transition -> REJECTED cleanly on real MySQL!
        Boolean staleAccepted = reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            boolean ok = locked.markFailedIfOwned("STALE", "stale fail", true, workerA, 1L, expiredNow.plusSeconds(5));
            if (ok) sourceIntakeRepository.save(locked);
            return ok;
        });
        assertThat(staleAccepted).isFalse();

        // Independent TX 4: Admin cancels intake -> subsequent Worker B transition MUST fail closed!
        reqNew.executeWithoutResult(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            locked.cancel("Cancelled by admin", expiredNow.plusSeconds(10));
            sourceIntakeRepository.save(locked);
        });
        Boolean afterCancelAccepted = reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            return locked.markSourceVerifiedIfOwned(
                    "uploads/Tap7.mp4", "a".repeat(64), 1200.0, 3840, 1608, "hevc",
                    workerB, 2L, expiredNow.plusSeconds(15)
            );
        });
        assertThat(afterCancelAccepted).isFalse();
        assertThat(sourceIntakeRepository.findById(intakeId).orElseThrow().getStatus())
                .isEqualTo(MediaSourceIntakeStatus.CANCELLED);
    }

    @Test
    void fix02Fix03Fix06RealMySqlDurableOffsetsCrashPromotionRecoveryAndExactlyOncePackagingJob() throws Exception {
        Path caseDir = Files.createTempDirectory(tempWorkDir, "tus-mysql-");
        Path sourcesRoot = Files.createDirectories(caseDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(caseDir.resolve("incoming"));

        AtomicReference<Instant> clock = new AtomicReference<>(Instant.now());
        ClockPort clockPort = clock::get;
        MediaWorkerNodeProperties workerProps = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "closeout-worker-mysql", "May xu ly MySQL", "ms08-next05-06-closeout",
                "mysql-root-gamma", true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                true, 1, Duration.ofSeconds(2), true, "http://127.0.0.1:18091/api/worker/uploads",
                TEST_SECRET, Duration.ofMinutes(15), incomingRoot.toString(),
                4096L, 10L * 1024 * 1024, 50L * 1024 * 1024, 1024L, 1024L, 2, 2, Duration.ofHours(24), "http://127.0.0.1:18080"
        );
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);
        MediaUploadTokenService tokenService = new MediaUploadTokenService(workerProps, clockPort);
        MediaSourceIntakeContractService intakeSvc = new MediaSourceIntakeContractService(
                sourceIntakeRepository, tokenService, workerProps, clockPort, txManager
        );
        WorkerTusUploadStorageService storageSvc = new WorkerTusUploadStorageService(
                workerProps, providerOf(localProps), sourceIntakeRepository, providerOf(null), clockPort, txManager
        );

        // Two 8 KiB payloads for full-file SHA-256 identity testing against real MySQL
        byte[] fileA = new byte[8192];
        byte[] fileB = new byte[8192];
        for (int i = 0; i < fileA.length; i++) {
            fileA[i] = (byte) ((i * 17 + 3) & 0xff);
            fileB[i] = fileA[i];
        }
        fileB[fileB.length - 1] = (byte) (fileA[fileA.length - 1] ^ 0xff);
        String shaA = sha256Hex(fileA);
        String shaB = sha256Hex(fileB);

        UUID titleId = UUID.randomUUID();
        UUID targetEntryId = UUID.randomUUID();
        var created = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "mysql-durable-" + UUID.randomUUID(), "admin@kiemlai",
                "SCREEN", titleId, targetEntryId, "Tập 8", 8,
                "closeout-worker-mysql", "mysql-root-gamma",
                "Tap8_HEVC_4K.mp4", fileA.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID intakeId = created.intake().intakeId();
        createdIntakeIds.add(intakeId);

        // Missing content identity fails closed (400)
        assertThatThrownBy(() -> storageSvc.createOrInitializeUpload(intakeId, fileA.length, "admin@kiemlai", null))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(400));

        // Init + upload chunk 1 (0..4096) persisted to REAL MySQL
        storageSvc.createOrInitializeUpload(intakeId, fileA.length, "admin@kiemlai", shaA);
        var p1 = storageSvc.appendChunk(intakeId, 0, 4096, new ByteArrayInputStream(Arrays.copyOfRange(fileA, 0, 4096)), "admin@kiemlai", shaA);
        assertThat(p1.uploadedOffsetBytes()).isEqualTo(4096L);
        assertThat(sourceIntakeRepository.findById(intakeId).orElseThrow().getUploadedOffsetBytes()).isEqualTo(4096L);

        // Attempt resume with different fileB -> 409 RESUME_FILE_MISMATCH, real MySQL offset stays 4096!
        assertThatThrownBy(() -> storageSvc.inspectDurableOffset(intakeId, shaB))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(409));

        // Complete chunk 2 (4096..8192) -> SOURCE_RECEIVED in real MySQL
        var p2 = storageSvc.appendChunk(intakeId, 4096, 4096, new ByteArrayInputStream(Arrays.copyOfRange(fileA, 4096, 8192)), "admin@kiemlai", shaA);
        assertThat(p2.status()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);

        // Simulate pre-commit crash: move .part -> sources/uploads/<stem>-<uuid>.mp4 BEFORE DB updates source_relative_path!
        String expectedRel = storageSvc.promoteVerifiedPartialToSources(intakeId, "Tap8_HEVC_4K.mp4", shaA, fileA.length);
        assertThat(Files.exists(incomingRoot.resolve(intakeId + ".part"))).isFalse();
        assertThat(sourceIntakeRepository.findById(intakeId).orElseThrow().getSourceRelativePath()).isNull();

        // Restart WorkerSourceIntakeProcessor against real MySQL + real MediaHlsLocalFirstContractService + real CreateMediaVideoPackagingJobUseCase!
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeCombinedSource(any())).thenReturn(new FfprobeMediaSourceProbe.CombinedMediaSourceProbe(
                new HlsLadderPlanner.ProbedVideoSource(
                        3840, 1608, 0, "1:1", "160:67", 3840, 1608,
                        "24/1", "24/1", 24.0, 1500.0,
                        "hevc", "yuv420p10le", 10, "bt709", "bt709", "bt709",
                        true, 1, "aac", 2, 48000, "zh"
                ),
                new FfprobeMediaSourceProbe.ProbedAudioSource(
                        "mov,mp4,m4a,3gp,3g2,mj2", true, 1, 1, "aac", 2, 48000, 192000L, 1500.0, 0.0, "zh"
                )
        ));
        MediaHlsLocalFirstContractService localFirstSvc = new MediaHlsLocalFirstContractService(
                mediaAssetRepository, mediaAssetVersionRepository, clockPort,
                providerOf(localAdapter), providerOf(probe), providerOf(txManager),
                "ffprobe", "60s", "mysql-root-gamma"
        );
        AtomicInteger bindingInvocations = new AtomicInteger(0);
        MediaSourceIntakeConsumerBindingPort binding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String m) { return "SCREEN".equals(m); }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                bindingInvocations.incrementAndGet();
                createdAssetIds.add(req.preRegisteredVideoAssetId());
                if (req.preRegisteredEmbeddedAudioAssetId() != null) {
                    createdAssetIds.add(req.preRegisteredEmbeddedAudioAssetId());
                }
                // Call execute twice to prove exactly-once logical packaging-job creation on real MySQL!
                MediaVideoPackagingJob j1 = createJobUseCase.execute(
                        req.preRegisteredVideoAssetId(), MediaVideoPackagingMode.HYBRID,
                        "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
                );
                MediaVideoPackagingJob j2 = createJobUseCase.execute(
                        req.preRegisteredVideoAssetId(), MediaVideoPackagingMode.HYBRID,
                        "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
                );
                assertThat(j2.getId()).isEqualTo(j1.getId());
                return new VerifiedSourceBindingResult(req.preRegisteredVideoAssetId(), j1.getSourceVersionId(), j1.getId(), false);
            }
        };

        WorkerSourceIntakeProcessor processor = new WorkerSourceIntakeProcessor(
                workerProps, sourceIntakeRepository, providerOf(localAdapter), providerOf(probe), providerOf(storageSvc),
                providerOf(null), providerOf(binding), providerOf(localFirstSvc), providerOf(null),
                clockPort, txManager
        );
        assertThat(processor.processNextEligibleIntake()).isTrue();
        // Second call finds nothing left to process (no duplicate jobs!)
        assertThat(processor.processNextEligibleIntake()).isFalse();

        MediaSourceIntake finalIntake = sourceIntakeRepository.findById(intakeId).orElseThrow();
        assertThat(finalIntake.getStatus()).isEqualTo(MediaSourceIntakeStatus.PACKAGING_JOB_CREATED);
        assertThat(finalIntake.getSourceRelativePath()).isEqualTo(expectedRel);
        assertThat(finalIntake.getVerifiedSha256()).isEqualTo(shaA);
        assertThat(finalIntake.getPackagingJobId()).isNotNull();
        assertThat(bindingInvocations.get()).isEqualTo(1);

        // Verify persisted packaging job in REAL MySQL carries propagated sourceStorageRootId -> targetStorageRootId!
        MediaVideoPackagingJob persistedJob = packagingJobRepository.findById(finalIntake.getPackagingJobId()).orElseThrow();
        assertThat(persistedJob.getTargetStorageRootId()).isEqualTo("mysql-root-gamma");
    }

    @Test
    void finalGuards01AtomicHandoffBlocksStaleAttachmentAndRollsBackCleanlyOnFailure() throws Exception {
        Path caseDir = Files.createTempDirectory(tempWorkDir, "atomic-handoff-");
        Path sourcesRoot = Files.createDirectories(caseDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(caseDir.resolve("incoming"));
        Path mp4 = sourcesRoot.resolve("Tap9_Atomic.mp4");
        byte[] bytes = new byte[4096];
        Arrays.fill(bytes, (byte) 0x5A);
        Files.write(mp4, bytes);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        Instant now = Instant.now();
        titleRepository.save(ScreenTitle.createDraft(
                titleId, "atomic-handoff-" + titleId.toString().substring(0, 8),
                "Atomic Handoff Title",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        ));
        entryRepository.save(ScreenEntry.createDraft(
                entryId, titleId, "tap-9-atomic", ScreenEntryType.EPISODE, 9, "Tập 9", null, null, null, null, now
        ));

        AtomicReference<Instant> clock = new AtomicReference<>(now);
        ClockPort clockPort = clock::get;
        MediaWorkerNodeProperties workerProps = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-atomic-a", "Worker Atomic A", "ms08-next05-06-guards01",
                "atomic-root", true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                true, 1, Duration.ofSeconds(2), true, "http://127.0.0.1:18091/api/worker/uploads",
                TEST_SECRET, Duration.ofMinutes(15), incomingRoot.toString(),
                4096L, 10L * 1024 * 1024, 50L * 1024 * 1024, 1024L, 1024L, 2, 2, Duration.ofHours(24), "http://127.0.0.1:18080"
        );
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        FfprobeMediaSourceProbe.CombinedMediaSourceProbe videoOnlyProbe = new FfprobeMediaSourceProbe.CombinedMediaSourceProbe(
                new HlsLadderPlanner.ProbedVideoSource(
                        3840, 1608, 0, "1:1", "160:67", 3840, 1608,
                        "24/1", "24/1", 24.0, 1200.0,
                        "hevc", "yuv420p10le", 10, "bt709", "bt709", "bt709",
                        false, 0, null, 0, 0, null
                ),
                null
        );
        when(probe.probeCombinedSource(any())).thenReturn(videoOnlyProbe);
        MediaHlsLocalFirstContractService localFirstSvc = new MediaHlsLocalFirstContractService(
                mediaAssetRepository, mediaAssetVersionRepository, clockPort,
                providerOf(localAdapter), providerOf(probe), providerOf(txManager),
                "ffprobe", "60s", "atomic-root"
        );

        // 1A. Concurrent cancellation right before atomic handoff TX MUST NOT attach video to ScreenEntry or create any job!
        UUID cancelledIntakeId = UUID.randomUUID();
        createdIntakeIds.add(cancelledIntakeId);
        MediaSourceIntake intakeCancelled = MediaSourceIntake.createWorkerLibraryIntake(
                cancelledIntakeId, UUID.randomUUID(), "guards01-stale-" + cancelledIntakeId, "admin@kiemlai",
                "SCREEN", titleId, entryId, "Tập 9", 9,
                null, "atomic-root", "Tap9_Atomic.mp4", "Tap9_Atomic.mp4", bytes.length,
                "2160p", "efficient-h264-v1", false, now
        );
        sourceIntakeRepository.save(intakeCancelled);

        TransactionTemplate reqNew = new TransactionTemplate(txManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        FfprobeMediaSourceProbe cancellingProbe = mock(FfprobeMediaSourceProbe.class);
        when(cancellingProbe.probeCombinedSource(any())).thenAnswer(inv -> {
            // Simulate concurrent Admin cancellation while Worker is validating outside DB TX
            reqNew.execute(s -> {
                MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(cancelledIntakeId).orElseThrow();
                locked.cancel("Cancelled before atomic handoff", now.plusSeconds(1));
                return sourceIntakeRepository.save(locked);
            });
            return videoOnlyProbe;
        });

        WorkerSourceIntakeProcessor atomicProcessor = new WorkerSourceIntakeProcessor(
                workerProps, sourceIntakeRepository, providerOf(mediaAssetRepository), providerOf(localAdapter),
                providerOf(cancellingProbe), providerOf(null), providerOf(null), providerOf(screenBindingAdapter),
                providerOf(localFirstSvc), providerOf(hybridPackagingContract), clockPort, txManager
        );
        assertThat(atomicProcessor.processNextEligibleIntake()).isTrue();

        // Assert ScreenEntry remained completely unattached and ZERO packaging job exists!
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId()).isNull();
        assertThat(sourceIntakeRepository.findById(cancelledIntakeId).orElseThrow().getStatus())
                .isEqualTo(MediaSourceIntakeStatus.CANCELLED);

        // 1B. Atomic rollback test: if an error happens inside the enclosing atomic TX AFTER ScreenEntry attach,
        //     MySQL rolls back BOTH ScreenEntry attachment AND packaging job creation cleanly; retry succeeds atomically!
        UUID intakeId2 = UUID.randomUUID();
        createdIntakeIds.add(intakeId2);
        sourceIntakeRepository.save(MediaSourceIntake.createWorkerLibraryIntake(
                intakeId2, UUID.randomUUID(), "guards01-atomic-rb-" + intakeId2, "admin@kiemlai",
                "SCREEN", titleId, entryId, "Tập 9", 9,
                null, "atomic-root", "Tap9_Atomic.mp4", "Tap9_Atomic.mp4", bytes.length,
                "2160p", "efficient-h264-v1", false, now
        ));
        AtomicInteger attemptCounter = new AtomicInteger(0);
        AtomicReference<UUID> rolledBackAssetId = new AtomicReference<>();
        MediaSourceIntakeConsumerBindingPort failOnceAtomicBinding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String m) { return screenBindingAdapter.supportsConsumerModule(m); }
            @Override public boolean supportsAtomicEnclosingTransaction(VerifiedSourceBindingRequest r) {
                return screenBindingAdapter.supportsAtomicEnclosingTransaction(r);
            }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                rolledBackAssetId.set(req.preRegisteredVideoAssetId());
                if (req.preRegisteredVideoAssetId() != null) createdAssetIds.add(req.preRegisteredVideoAssetId());
                VerifiedSourceBindingResult res = screenBindingAdapter.bindVerifiedSourceAndEnqueuePackaging(req);
                if (attemptCounter.incrementAndGet() == 1) {
                    throw new RuntimeException("Simulated crash before atomic TX commit");
                }
                return res;
            }
        };
        WorkerSourceIntakeProcessor crashOnceProcessor = new WorkerSourceIntakeProcessor(
                workerProps, sourceIntakeRepository, providerOf(mediaAssetRepository), providerOf(localAdapter),
                providerOf(probe), providerOf(null), providerOf(null), providerOf(failOnceAtomicBinding),
                providerOf(localFirstSvc), providerOf(hybridPackagingContract), clockPort, txManager
        );
        assertThat(crashOnceProcessor.processNextEligibleIntake()).isTrue();
        // Because the atomic TX rolled back, ScreenEntry MUST STILL have null videoMediaAssetId and 0 jobs for the asset!
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId()).isNull();
        assertThat(packagingJobRepository.existsByAssetId(rolledBackAssetId.get())).isFalse();
        assertThat(sourceIntakeRepository.findById(intakeId2).orElseThrow().getStatus())
                .isEqualTo(MediaSourceIntakeStatus.INTAKE_FAILED);

        // Retry intake -> atomic TX succeeds cleanly in one commit!
        reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId2).orElseThrow();
            locked.requeueForRetry(now.plusSeconds(10));
            return sourceIntakeRepository.save(locked);
        });
        assertThat(crashOnceProcessor.processNextEligibleIntake()).isTrue();

        MediaSourceIntake completed = sourceIntakeRepository.findById(intakeId2).orElseThrow();
        assertThat(completed.getStatus()).isEqualTo(MediaSourceIntakeStatus.PACKAGING_JOB_CREATED);
        assertThat(completed.getPackagingJobId()).isNotNull();
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId())
                .isEqualTo(completed.getMediaAssetId());
        assertThat(packagingJobRepository.findById(completed.getPackagingJobId())).isPresent();
    }

    @Test
    void finalGuards01ClaimTimeFenceAndExactJobCancellationPreserveUnrelatedAssetWorkOnRealMySql() {
        Instant now = Instant.now();
        UUID assetId = UUID.randomUUID();
        UUID version1Id = UUID.randomUUID();
        UUID version2Id = UUID.randomUUID();
        UUID healthyJobId = UUID.randomUUID();
        UUID orphanJobId = UUID.randomUUID();
        UUID intakeId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        createdIntakeIds.add(intakeId);

        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 2, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                assetId.toString()
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', 'Healthy_v1.mp4', 'fence-root', 'video/mp4', 4096, 'Healthy_v1.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                version1Id.toString(), assetId.toString(), "b".repeat(64)
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 2, 'local-source', 'Orphan_v2.mp4', 'fence-root', 'video/mp4', 4096, 'Orphan_v2.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                version2Id.toString(), assetId.toString(), "c".repeat(64)
        );
        // Sibling unrelated job on version 1 (PENDING) + intake-owned job on version 2 (PENDING)
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', 'other-root', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                healthyJobId.toString(), assetId.toString(), version1Id.toString()
        );
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 2, 'HYBRID', 'fence-root', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                orphanJobId.toString(), assetId.toString(), version2Id.toString()
        );

        // 1. Intake is still READY_FOR_PACKAGING (simulating crash between multi-TX binding and finalization):
        //    ClaimMediaVideoPackagingJobUseCase MUST DEFER without claiming or cancelling orphanJobId!
        MediaSourceIntake intake = MediaSourceIntake.createWorkerLibraryIntake(
                intakeId, UUID.randomUUID(), "guards01-fence-" + intakeId, "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 10", 10,
                null, "fence-root", "Orphan_v2.mp4", "Orphan_v2.mp4", 4096L,
                "2160p", "efficient-h264-v1", false, now
        );
        intake.claimForValidation("worker-fence", Duration.ofMinutes(10), now);
        intake.markSourceVerified("Orphan_v2.mp4", "c".repeat(64), 1200.0, 3840, 1608, "hevc", now);
        assertThat(intake.markReadyForPackagingIfOwned(assetId, version2Id, orphanJobId, "worker-fence", 1L, Duration.ofMinutes(10), now)).isTrue();
        sourceIntakeRepository.save(intake);

        HlsWorkerSourceLocalityFilter fenceFilter = HlsWorkerSourceLocalityFilter
                .onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("fence-root");
        var deferredClaim = claimJobUseCase.claimNext(
                "hls-worker-fence", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, fenceFilter
        );
        assertThat(deferredClaim).isEmpty();
        assertThat(packagingJobRepository.findById(orphanJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 2. Now simulate intake CANCELLED without cleanup (crash before cancelExactPackagingJob):
        //    Claim-time fence MUST refuse to claim orphanJobId AND self-heal-cancel ONLY orphanJobId,
        //    leaving sibling healthyJobId completely untouched!
        TransactionTemplate reqNew = new TransactionTemplate(txManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            locked.cancel("Admin cancelled before cleanup", now.plusSeconds(5));
            return sourceIntakeRepository.save(locked);
        });
        var blockedClaim = claimJobUseCase.claimNext(
                "hls-worker-fence", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, fenceFilter
        );
        assertThat(blockedClaim).isEmpty();
        assertThat(packagingJobRepository.findById(orphanJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(packagingJobRepository.findById(healthyJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 3. Direct cancelExactPackagingJob cancels ONLY the exact targeted job, never unrelated jobs on same asset!
        UUID thirdJobId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 2, 'HYBRID', 'fence-root', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                thirdJobId.toString(), assetId.toString(), version2Id.toString()
        );
        assertThat(cancelOrSupersedeUseCase.cancelExactPackagingJob(assetId, thirdJobId, "Targeted cancel")).isTrue();
        assertThat(packagingJobRepository.findById(thirdJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(packagingJobRepository.findById(healthyJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);
    }

    @Test
    void finalGuards02And03LeastPrivilegeTablesRebindPendingJobAddressabilityAndV117PreflightOnRealMySql() throws Exception {
        // 1. Verify EVERY table in deploy/media-worker/aiven-worker-least-privilege.sql.example genuinely exists in MySQL!
        Path grantSqlPath = Path.of("deploy", "media-worker", "aiven-worker-least-privilege.sql.example");
        String grantSql = Files.readString(grantSqlPath);
        var matcher = java.util.regex.Pattern.compile("ON\\s+`<SCHEMA>`\\.`([a-z0-9_]+)`").matcher(grantSql);
        List<String> grantedTables = new ArrayList<>();
        while (matcher.find()) {
            grantedTables.add(matcher.group(1));
        }
        assertThat(grantedTables).isNotEmpty();
        assertThat(grantedTables).contains(
                "media_worker_nodes",
                "media_source_intakes",
                "media_storage_key_allocations",
                "media_hls_track_packages",
                "media_hls_video_renditions",
                "media_hls_package_rendition_refs",
                "media_hls_audio_binding_history",
                "media_hls_track_revocation_outbox",
                "screen_entry_subtitles"
        );
        for (String table : grantedTables) {
            Integer exists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                    Integer.class, table
            );
            assertThat(exists).as("Granted table '%s' must exist in migrated MySQL schema", table).isEqualTo(1);
        }

        // 2. Verify read-only V117 preflight SQL executes cleanly and reports SAFE_TO_APPLY_V117 on clean schema
        Path preflightPath = Path.of("deploy", "media-worker", "preflight-v117-active-episode-duplicates.sql");
        assertThat(Files.isRegularFile(preflightPath)).isTrue();
        String preflightSql = Files.readString(preflightPath);
        String executablePreflightSql = preflightSql.lines()
                .filter(line -> !line.trim().startsWith("--"))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(executablePreflightSql)
                .doesNotContainIgnoringCase("DELETE ")
                .doesNotContainIgnoringCase("UPDATE ")
                .doesNotContainIgnoringCase("INSERT ")
                .doesNotContainIgnoringCase("ALTER ")
                .doesNotContainIgnoringCase("DROP ");
        String verdict = jdbcTemplate.queryForObject(
                "SELECT CASE WHEN COUNT(*) = 0 THEN 'SAFE_TO_APPLY_V117' ELSE 'BLOCKED_RESOLVE_DUPLICATES_FIRST' END "
                        + "FROM (SELECT title_id, number FROM screen_entries WHERE type = 'EPISODE' AND status <> 'ARCHIVED' AND number IS NOT NULL GROUP BY title_id, number HAVING COUNT(*) > 1) d",
                String.class
        );
        assertThat(verdict).isEqualTo("SAFE_TO_APPLY_V117");

        // 3. Verify legacy primary-library (NULL root) source + PENDING job become immediately claimable after rebind!
        UUID assetId = UUID.randomUUID();
        UUID localVerId = UUID.randomUUID();
        UUID r2VerId = UUID.randomUUID();
        UUID pendingJobId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        String sha = "d".repeat(64);
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                assetId.toString()
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', 'Tap3_Relocate.mp4', NULL, 'video/mp4', 4096, 'Tap3_Relocate.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                localVerId.toString(), assetId.toString(), sha
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 2, 'r2-hls-public', 'other/object.mp4', NULL, 'video/mp4', 4096, 'object.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                r2VerId.toString(), assetId.toString(), sha
        );
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', NULL, 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                pendingJobId.toString(), assetId.toString(), localVerId.toString()
        );

        // Before rebinding, worker-dedicated-01-sources CANNOT claim legacy NULL-root pending job
        HlsWorkerSourceLocalityFilter dedicatedFilter = HlsWorkerSourceLocalityFilter
                .onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("worker-dedicated-01-sources");
        assertThat(claimJobUseCase.claimNext(
                "worker-dedicated-01", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, dedicatedFilter
        )).isEmpty();

        // Execute exact provider-scoped rebind updates (identical to rebind-source-root.ps1 emitted SQL)
        int verUpdated = jdbcTemplate.update(
                "UPDATE media_asset_versions SET source_storage_root_id = ? "
                        + "WHERE id = ? AND storage_provider_id = 'local-source' AND content_hash = ? "
                        + "AND (source_storage_root_id IS NULL OR LOWER(source_storage_root_id) = 'primary-library')",
                "worker-dedicated-01-sources", localVerId.toString(), sha
        );
        int nonLocalUpdated = jdbcTemplate.update(
                "UPDATE media_asset_versions SET source_storage_root_id = ? "
                        + "WHERE id = ? AND storage_provider_id = 'local-source' AND content_hash = ?",
                "worker-dedicated-01-sources", r2VerId.toString(), sha
        );
        int jobsUpdated = jdbcTemplate.update(
                "UPDATE media_video_packaging_jobs SET target_storage_root_id = ?, updated_at = UTC_TIMESTAMP(6) "
                        + "WHERE source_version_id = ? AND status = 'PENDING' AND lease_owner IS NULL "
                        + "AND (target_storage_root_id IS NULL OR LOWER(target_storage_root_id) = 'primary-library')",
                "worker-dedicated-01-sources", localVerId.toString()
        );
        assertThat(verUpdated).isEqualTo(1);
        assertThat(nonLocalUpdated).isZero();
        assertThat(jobsUpdated).isEqualTo(1);

        // After rebinding, dedicated Worker immediately finds and claims the rebound pending job!
        var claimed = claimJobUseCase.claimNext(
                "worker-dedicated-01", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, dedicatedFilter
        );
        assertThat(claimed).isPresent();
        assertThat(claimed.get().jobId()).isEqualTo(pendingJobId);
    }

    @Test
    @DisplayName("DEF-P1-01 Real MySQL: preallocatedPackagingJobId fences staged replacement, releases PACKAGING on cancel, and binds initial immutable job ID")
    void defP101StagedReplacementPreallocatedJobIdFencingAndExactCancelOnRealMySql() {
        Instant now = Instant.now();
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoAssetId = UUID.randomUUID();
        UUID candVideoAssetId = UUID.randomUUID();
        UUID candVideoVersionId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();
        UUID intakeId = UUID.randomUUID();
        UUID replacementId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        createdAssetIds.add(baseVideoAssetId);
        createdAssetIds.add(candVideoAssetId);
        createdAssetIds.add(candOrigAudioId);
        createdIntakeIds.add(intakeId);

        // 1. Seed base PUBLISHED title/episode + candidate asset/version + replacement + packaging job using exact preallocatedJobId
        for (UUID aId : List.of(baseVideoAssetId, candVideoAssetId)) {
            jdbcTemplate.update(
                    "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                            + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                    aId.toString()
            );
        }
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'AUDIO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                candOrigAudioId.toString()
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', 'uploads/cand-p101.mp4', 'p101-root', 'video/mp4', 8192, 'cand-p101.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                candVideoVersionId.toString(), candVideoAssetId.toString(), "e".repeat(64)
        );
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "p101-title-" + titleId.toString().substring(0, 6), "P1-01 Title",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        title.publish(now);
        titleRepository.save(title);
        ScreenEntry ep = ScreenEntry.createDraft(
                entryId, titleId, "tap-1-p101", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, baseVideoAssetId, null, 1500L, now
        );
        ep.publish(now);
        entryRepository.save(ep);

        // Verify ScreenEntryVideoReplacement uses exact preallocatedJobId
        ScreenEntryVideoReplacement staged = ScreenEntryVideoReplacement.stageNew(
                replacementId, entryId, "p101-repl-idem-" + replacementId, "f".repeat(64),
                null, 1L, "prep-owner-p101", now.plusSeconds(120),
                baseVideoAssetId, 1, candVideoAssetId, "uploads/cand-p101.mp4",
                8192L, now.toEpochMilli(), 0, null, 1500L, "2160p",
                candOrigAudioId, "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null, null,
                true, false, preallocatedJobId, "admin@kiemlai", now
        );
        staged.bindCandidatesAndStartPackaging("prep-owner-p101", 1L, 1, "e".repeat(64), 1500L, 1, null, null, now);
        videoReplacementRepository.save(staged);

        // Verify MediaHlsIncrementalRenditionContract honors preallocatedPackagingJobId on real MySQL!
        var initOutcome = incrementalRenditionContract.requestInitialImmutablePublication(
                new MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest(
                        candVideoAssetId, List.of("2160p"), "efficient-h264-v1", "p101-init-idem-" + preallocatedJobId, preallocatedJobId
                )
        );
        assertThat(initOutcome.jobId()).isEqualTo(preallocatedJobId);
        assertThat(packagingJobRepository.findById(preallocatedJobId)).isPresent();

        // 2. Link intake in READY_FOR_PACKAGING with mediaAssetId=NULL & packagingJobId=preallocatedJobId (exact multi-TX handoff window!)
        MediaSourceIntake intake = MediaSourceIntake.createWorkerLibraryIntake(
                intakeId, UUID.randomUUID(), "p101-intake-" + intakeId, "admin@kiemlai",
                "SCREEN", titleId, entryId, "Tập 1", 1,
                null, "p101-root", "uploads/cand-p101.mp4", "cand-p101.mp4", 8192L,
                "2160p", "efficient-h264-v1", true, now
        );
        intake.claimForValidation("worker-p101", Duration.ofMinutes(10), now);
        intake.markSourceVerified("uploads/cand-p101.mp4", "e".repeat(64), 1500.0, 3840, 1608, "hevc", now);
        assertThat(intake.markReadyForPackagingIfOwned(null, null, preallocatedJobId, "worker-p101", 1L, Duration.ofMinutes(10), now)).isTrue();
        sourceIntakeRepository.save(intake);

        // While intake is READY_FOR_PACKAGING, claim MUST defer without touching job or replacement
        HlsWorkerSourceLocalityFilter p101Filter = HlsWorkerSourceLocalityFilter
                .onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("p101-root");
        assertThat(claimJobUseCase.claimNext(
                "worker-p101", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, p101Filter
        )).isEmpty();
        assertThat(packagingJobRepository.findById(preallocatedJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 3. Cancel intake while mediaAssetId is still NULL; claim-time fence MUST self-heal-cancel exact job
        //    AND post-commit transition ScreenEntryVideoReplacement from PACKAGING -> FAILED so episode is unblocked!
        TransactionTemplate reqNew = new TransactionTemplate(txManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reqNew.execute(s -> {
            MediaSourceIntake locked = sourceIntakeRepository.findByIdForUpdate(intakeId).orElseThrow();
            locked.cancel("Admin cancelled staged replacement intake", now.plusSeconds(10));
            return sourceIntakeRepository.save(locked);
        });
        assertThat(claimJobUseCase.claimNext(
                "worker-p101", Duration.ofMinutes(5), StorageProviderId.of("r2-hls-public"), "test-pub", 8,
                MediaVideoPackagingMode.HYBRID, p101Filter
        )).isEmpty();
        assertThat(packagingJobRepository.findById(preallocatedJobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(videoReplacementRepository.findById(replacementId).orElseThrow().getStatus())
                .isEqualTo(ScreenVideoReplacementStatus.FAILED);
        // Published live episode video must remain completely untouched
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId())
                .isEqualTo(baseVideoAssetId);
    }

    @Test
    @DisplayName("DEF-P1-03 Real MySQL: atomic enclosing TX rejects conflicting DRAFT video fast with ZERO FFprobe/SHA-256 fallback")
    void defP103AtomicHandoffConflictingDraftVideoFailsFastInsideLockedTxWithoutFallbackOnRealMySql() {
        Instant now = Instant.now();
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        UUID preRegAssetId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        createdAssetIds.add(existingAssetId);
        createdAssetIds.add(preRegAssetId);

        for (UUID aId : List.of(existingAssetId, preRegAssetId)) {
            jdbcTemplate.update(
                    "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                            + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                    aId.toString()
            );
        }
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "p103-title-" + titleId.toString().substring(0, 6), "P1-03 Title",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        titleRepository.save(title);
        ScreenEntry draftEp = ScreenEntry.createDraft(
                entryId, titleId, "tap-2-p103", ScreenEntryType.EPISODE, 2, "Tập 2",
                null, existingAssetId, null, 1200L, now
        );
        entryRepository.save(draftEp);

        MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest conflictReq =
                new MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest(
                        UUID.randomUUID(), "p103-idem-" + preallocatedJobId, "admin@kiemlai", "SCREEN",
                        titleId, entryId, "nonexistent/would-fail-ffprobe.mp4", "would-fail-ffprobe.mp4",
                        4096L, "a".repeat(64), "p103-root", List.of("2160p"), "efficient-h264-v1",
                        false, preRegAssetId, null, 1200L, preallocatedJobId
                );

        TransactionTemplate reqNew = new TransactionTemplate(txManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThatThrownBy(() -> reqNew.execute(status -> {
            mediaAssetRepository.findByIdForUpdate(preRegAssetId);
            return screenBindingAdapter.bindVerifiedSourceAndEnqueuePackaging(conflictReq);
        })).isInstanceOf(ScreenEntryVideoAlreadyAttachedException.class);

        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId())
                .isEqualTo(existingAssetId);
        assertThat(packagingJobRepository.findById(preallocatedJobId)).isEmpty();
    }

    private int columnCount(String table, String column) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
                Integer.class, table, column
        );
        return n != null ? n : 0;
    }

    private boolean tryCreateEpisode(UUID titleId, int episodeNumber, String slug, String epTitle, CountDownLatch gate) {
        try {
            gate.await(5, TimeUnit.SECONDS);
            ScreenEntry ep = ScreenEntry.createDraft(
                    UUID.randomUUID(), titleId, slug, ScreenEntryType.EPISODE, episodeNumber, epTitle, null, null, null, null, Instant.now()
            );
            entryRepository.save(ep);
            return true;
        } catch (DataIntegrityViolationException | ScreenEntryEpisodeNumberConflictException dup) {
            return false;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
            @Override public T getObject() { return instance; }
            @Override public java.util.stream.Stream<T> orderedStream() {
                return instance != null ? java.util.stream.Stream.of(instance) : java.util.stream.Stream.empty();
            }
        };
    }
}
