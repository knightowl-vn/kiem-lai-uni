package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.exceptions.MediaSourceIntakeActiveTargetConflictException;
import com.universe.media.application.exceptions.MediaSourceIntakeActorAccessDeniedException;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.BindingPrecheckResult;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.PrecheckDecision;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingResult;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract.SourceIntakeItemDTO;
import com.universe.media.domain.MediaSourceAction;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeConsumerBindingAdapter;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MS08-REMOTE-WORKER-LIVE-FINAL01 Dedicated Real MySQL 8.0 V119 Acceptance Suite.
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}
 * (explicit loopback/DB guard, OS {@link FileLock}, MySQL {@code GET_LOCK}, zero Aiven/R2 access,
 * fails closed without {@code TEST_MYSQL_PASS}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Timeout(value = 240, unit = TimeUnit.SECONDS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("MS08-REMOTE-WORKER-LIVE-FINAL01 Real MySQL 8.0 V119 Acceptance Suite")
class V119RealMySqlAcceptanceTest {

    private static final String TEST_SECRET = "v119-mysql-acceptance-signing-secret-at-least-32-chars!!";
    private static final String HASH_EP4 = "2ab0ce08ab46f2a291910a80bbd064c9f5f23b9b13f3d83f1bcc1fb411a0552b";
    private static final String HASH_DIFFERENT = "f".repeat(64);
    private static final long SIZE_EP4 = 909_022_010L;

    private static FileChannel osLockChannel;
    private static FileLock osFileLock;
    private static Connection mysqlLockConnection;
    private static Path tempWorkDir;

    private static UUID preV119AssetId;
    private static UUID preV119VersionId;
    private static UUID preV119JobId;
    private static UUID preV119FailedIntakeId;

    @BeforeAll
    static void verifyFreshV119AndPopulatedV118ToV119Upgrade() throws Exception {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();

        Path lockFile = Path.of(System.getProperty("java.io.tmpdir"), "kiemlai-test-mysql-closeout.lock");
        osLockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        osFileLock = osLockChannel.lock();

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

        // 1. Verify clean fresh V1..V119 schema migration
        Flyway freshFlyway = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.credentials().username(), target.credentials().password())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load();
        freshFlyway.clean();
        var freshRes = freshFlyway.migrate();
        assertThat(freshRes.success).isTrue();
        assertThat(freshRes.targetSchemaVersion).isEqualTo("119");

        // 2. Verify populated V118 -> V119 upgrade with mixed-case storage roots & pre-existing intakes
        Flyway flywayTo118 = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.credentials().username(), target.credentials().password())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .target("118")
                .load();
        flywayTo118.clean();
        var r118 = flywayTo118.migrate();
        assertThat(r118.success).isTrue();
        assertThat(r118.targetSchemaVersion).isEqualTo("118");

        preV119AssetId = UUID.randomUUID();
        preV119VersionId = UUID.randomUUID();
        preV119JobId = UUID.randomUUID();
        preV119FailedIntakeId = UUID.randomUUID();
        UUID preV119TargetId = UUID.randomUUID();

        try (Connection conn = DriverManager.getConnection(
                target.jdbcUrl(), target.credentials().username(), target.credentials().password())) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                                + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)")) {
                    ps.setString(1, preV119AssetId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                                + "VALUES (?, ?, 1, 'local-source', ?, '  Worker-Kali-01-Sources  ', 'video/mp4', 1024, 'pre-v119.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))")) {
                    ps.setString(1, preV119VersionId.toString());
                    ps.setString(2, preV119AssetId.toString());
                    ps.setString(3, "ref/" + preV119AssetId + "/uploads/pre-v119.mp4");
                    ps.setString(4, "a".repeat(64));
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                                + "VALUES (?, ?, ?, 1, 'HYBRID', ' Worker-Kali-01-Sources ', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)")) {
                    ps.setString(1, preV119JobId.toString());
                    ps.setString(2, preV119AssetId.toString());
                    ps.setString(3, preV119VersionId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_target_id, source_mode, target_storage_root_id, original_filename, declared_size_bytes, uploaded_offset_bytes, encoding_profile, confirm_staged_replacement, status, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                                + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, 'REMOTE_UPLOAD', ' Worker-Kali-01-Sources ', 'pre-v119.mp4', 1024, 1024, 'efficient-h264-v1', 0, 'INTAKE_FAILED', 1, 1, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)")) {
                    ps.setString(1, preV119FailedIntakeId.toString());
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.setString(3, "pre-v119-idemp-" + preV119FailedIntakeId);
                    ps.setString(4, preV119TargetId.toString());
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        Flyway upgradeTo119 = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.credentials().username(), target.credentials().password())
                .locations("classpath:db/migration")
                .load();
        var r119 = upgradeTo119.migrate();
        assertThat(r119.success).isTrue();
        assertThat(r119.migrationsExecuted).isEqualTo(1);
        assertThat(r119.targetSchemaVersion).isEqualTo("119");

        tempWorkDir = Files.createTempDirectory("kiemlai-v119-mysql-");
    }

    @AfterAll
    static void releaseLocks() throws Exception {
        if (tempWorkDir != null && Files.exists(tempWorkDir)) {
            try (var stream = Files.walk(tempWorkDir)) {
                stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
        if (mysqlLockConnection != null && !mysqlLockConnection.isClosed()) {
            try (PreparedStatement ps = mysqlLockConnection.prepareStatement("SELECT RELEASE_LOCK('kiemlai_test_closeout_lock')")) {
                ps.executeQuery();
            } catch (Exception ignored) {}
            mysqlLockConnection.close();
        }
        if (osFileLock != null && osFileLock.isValid()) osFileLock.release();
        if (osLockChannel != null && osLockChannel.isOpen()) osLockChannel.close();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("security.remember-me.key", () -> "v119-local-mysql-test-remember-me-key-32b");
        registry.add("media.hls.worker.enabled", () -> "false");
        registry.add("media.hls.local-first.enabled", () -> "true");
        registry.add("media.hls.local-first.allowed-root-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("media.worker.heartbeat.enabled", () -> "false");
        registry.add("media.worker.intake.enabled", () -> "false");
        registry.add("media.worker.upload.enabled", () -> "true");
        registry.add("media.worker.upload.signing-secret", () -> TEST_SECRET);
        registry.add("media.worker.upload.public-base-url", () -> "https://media.kiemlaiuni.com");
        registry.add("media.worker.storage-root-id", () -> "worker-kali-01-sources");
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MediaSourceIntakeContractService intakeService;
    @Autowired private MediaSourceIntakeRepositoryPort intakeRepository;
    @Autowired private ScreenSourceIntakeConsumerBindingAdapter bindingAdapter;
    @Autowired private PlatformTransactionManager txManager;

    @Test
    @Order(1)
    @DisplayName("1. V118->V119 upgrade normalizes mixed-case storage roots, defaults source_action, and populates active_target_guard")
    void upgradeNormalizedStorageRootsAndDefaultedSourceAction() {
        String verRoot = jdbcTemplate.queryForObject(
                "SELECT source_storage_root_id FROM media_asset_versions WHERE id = ?",
                String.class, preV119VersionId.toString());
        String jobRoot = jdbcTemplate.queryForObject(
                "SELECT target_storage_root_id FROM media_video_packaging_jobs WHERE id = ?",
                String.class, preV119JobId.toString());
        Map<String, Object> intakeRow = jdbcTemplate.queryForMap(
                "SELECT target_storage_root_id, source_action, active_target_guard FROM media_source_intakes WHERE id = ?",
                preV119FailedIntakeId.toString());

        assertThat(verRoot).isEqualTo("worker-kali-01-sources");
        assertThat(jobRoot).isEqualTo("worker-kali-01-sources");
        assertThat(intakeRow.get("target_storage_root_id")).isEqualTo("worker-kali-01-sources");
        assertThat(intakeRow.get("source_action")).isEqualTo("INITIAL_ATTACH");
        assertThat(intakeRow.get("active_target_guard")).isNull();
    }

    @Test
    @Order(2)
    @DisplayName("2. Real MySQL uq_media_source_intakes_active_target enforces concurrency-safe active-target exclusivity")
    void concurrentActiveTargetUniquenessEnforcedByRealMySqlConstraint() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);
        List<UUID> createdIds = new ArrayList<>();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String admin = i == 0 ? "adminA@kiemlai.vn" : "adminB@kiemlai.vn";
                final String key = "v119-race-" + i + "-" + UUID.randomUUID();
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(10, TimeUnit.SECONDS);
                        var created = intakeService.createRemoteUploadSession(new CreateRemoteUploadIntakeRequest(
                                UUID.randomUUID(), key, admin, "SCREEN", titleId, targetId,
                                "Tập 4", 4, null, "worker-kali-01-sources", "Tap4.mp4", 4096L,
                                List.of("2160p"), "efficient-h264-v1", false, "INITIAL_ATTACH"
                        ));
                        synchronized (createdIds) {
                            createdIds.add(created.intake().intakeId());
                        }
                        successes.incrementAndGet();
                    } catch (MediaSourceIntakeActiveTargetConflictException ex) {
                        conflicts.incrementAndGet();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        assertThat(createdIds).hasSize(1);

        // Verify stored generated column active_target_guard == targetId while active
        String guardActive = jdbcTemplate.queryForObject(
                "SELECT active_target_guard FROM media_source_intakes WHERE id = ?",
                String.class, createdIds.get(0).toString());
        assertThat(guardActive).isEqualTo(targetId.toString());

        // Cancel active intake -> active_target_guard becomes NULL -> subsequent intake succeeds cleanly
        intakeService.cancelIntake(createdIds.get(0), "adminOverride@kiemlai.vn", "test release", true);
        String guardAfterCancel = jdbcTemplate.queryForObject(
                "SELECT active_target_guard FROM media_source_intakes WHERE id = ?",
                String.class, createdIds.get(0).toString());
        assertThat(guardAfterCancel).isNull();

        var second = intakeService.createRemoteUploadSession(new CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "v119-after-cancel-" + UUID.randomUUID(), "adminA@kiemlai.vn",
                "SCREEN", titleId, targetId, "Tập 4", 4, null, "worker-kali-01-sources",
                "Tap4.mp4", 4096L, List.of("2160p"), "efficient-h264-v1", false, "INITIAL_ATTACH"
        ));
        assertThat(second.intake().status()).isEqualTo("WAITING_FOR_TRANSFER");
        intakeService.cancelIntake(second.intake().intakeId(), "adminA@kiemlai.vn", "cleanup", false);
    }

    @Test
    @Order(3)
    @DisplayName("3. Atomic video+embedded-audio relocation, repeated idempotent recovery, pending-job rebind & healthy HLS preservation")
    void sameSourceRelocationAtomicityRepeatedRecoveryPendingJobRebindAndHlsPreservation() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVersionId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID audioVersionId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID pendingJobId = UUID.randomUUID();
        UUID leasedJobId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID audioPkgId = UUID.randomUUID();
        UUID intakeId = UUID.randomUUID();

        // Seed exact Episode 4 shape: DRAFT entry, NULL source_storage_root_id on video + embedded audio,
        // healthy READY HLS packages (2160p), 1 unleased PENDING job, 1 LEASED job, and 1 INTAKE_FAILED intake
        jdbcTemplate.update(
                "INSERT INTO screen_titles (id, slug, title, structure, presentation, status, created_at, updated_at) "
                        + "VALUES (?, ?, 'Kiếm Lai V119 Test', 'SERIES', 'ANIMATION_3D', 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                titleId.toString(), "kiem-lai-v119-" + titleId.toString().substring(0, 8));
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                videoAssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', ?, NULL, 'video/mp4', ?, 'ep4.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                videoVersionId.toString(), videoAssetId.toString(),
                "ref/" + videoAssetId + "/raw_SS1/ep4.mp4", SIZE_EP4, HASH_EP4);
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'AUDIO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                audioAssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', ?, NULL, 'video/mp4', ?, 'ep4.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                audioVersionId.toString(), audioAssetId.toString(),
                "ref/" + audioAssetId + "/raw_SS1/ep4.mp4", SIZE_EP4, HASH_EP4);
        jdbcTemplate.update(
                "INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'EPISODE', 4, 'Tập 4', ?, 1200, 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                entryId.toString(), titleId.toString(), "tap-4-v119-" + entryId.toString().substring(0, 8), videoAssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, source_origin, derived_from_video_media_asset_id, derived_from_video_version_number, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'ORIGINAL', 'EMBEDDED_VIDEO_EXTRACTION', ?, 1, 'zh', 'Âm thanh gốc', 'PUBLIC', 'PUBLISHED', 1, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                trackId.toString(), entryId.toString(), audioAssetId.toString(), videoAssetId.toString());

        // Healthy READY HLS track packages (must remain 100% untouched!)
        jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, entry_manifest_sha256, segment_duration_seconds, renditions_json, total_size_bytes, object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls-public', 'hls-pub', 'hls/v/healthyEp4/', 'hls/v/healthyEp4/master.m3u8', ?, 8, ?, 1048576, 12, 'READY', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                videoPkgId.toString(), videoAssetId.toString(), videoVersionId.toString(), UUID.randomUUID().toString(),
                "1".repeat(64), "{\"profile\":\"efficient-h264-v1\",\"video\":[{\"tier\":\"2160p\"}]}");
        jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, entry_manifest_sha256, segment_duration_seconds, total_size_bytes, object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PUBLIC_HLS', 'r2-hls-public', 'hls-pub', 'hls/a/healthyEp4/', 'hls/a/healthyEp4/playlist.m3u8', ?, 8, 262144, 6, 'READY', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                audioPkgId.toString(), audioAssetId.toString(), audioVersionId.toString(), UUID.randomUUID().toString(),
                "2".repeat(64));

        // 1 unleased PENDING job on videoVersionId (MUST be rebound) + 1 LEASED job on audioVersionId (MUST NOT be rebound)
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', 'primary-library', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                pendingJobId.toString(), videoAssetId.toString(), videoVersionId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_owner, lease_expires_at, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', 'primary-library', 'LEASED', 'other-worker', DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 10 MINUTE), 1, 1, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                leasedJobId.toString(), audioAssetId.toString(), audioVersionId.toString());

        // Failed intake with retained promoted path + verified SHA-256
        String promotedRel = "uploads/ep4-" + intakeId + ".mp4";
        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, consumer_episode_number, source_mode, target_storage_root_id, source_relative_path, original_filename, declared_size_bytes, uploaded_offset_bytes, requested_renditions, encoding_profile, confirm_staged_replacement, source_action, status, expected_content_sha256, verified_sha256, failure_code, failure_reason, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, ?, 4, 'REMOTE_UPLOAD', 'worker-kali-01-sources', ?, 'ep4.mp4', ?, ?, '2160p', 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'INTAKE_FAILED', ?, ?, 'INTAKE_PROCESSING_ERROR', 'ScreenEntry already attached', 1, 1, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                intakeId.toString(), UUID.randomUUID().toString(), "v119-rec-" + intakeId,
                titleId.toString(), entryId.toString(), promotedRel, SIZE_EP4, SIZE_EP4, HASH_EP4, HASH_EP4);

        Integer assetCountBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_assets", Integer.class);

        // 1. Repeated recovery is idempotent
        SourceIntakeItemDTO rec1 = intakeService.recoverFailedIntakeAsRelocation(intakeId, "admin@kiemlai.vn", false);
        SourceIntakeItemDTO rec2 = intakeService.recoverFailedIntakeAsRelocation(intakeId, "admin@kiemlai.vn", false);
        assertThat(rec1.status()).isEqualTo("SOURCE_RECEIVED");
        assertThat(rec1.sourceAction()).isEqualTo("RELOCATE_SAME_SOURCE");
        assertThat(rec2.status()).isEqualTo("SOURCE_RECEIVED");
        assertThat(rec2.sourceAction()).isEqualTo("RELOCATE_SAME_SOURCE");

        // 2. Mismatching SHA-256 fails closed without touching DB
        VerifiedSourceBindingRequest mismatchReq = new VerifiedSourceBindingRequest(
                intakeId, "v119-rec-" + intakeId, "admin@kiemlai.vn", "SCREEN", titleId, entryId,
                promotedRel, "ep4.mp4", SIZE_EP4, HASH_DIFFERENT, "worker-kali-01-sources",
                List.of("2160p"), "efficient-h264-v1", false, null, null, 1200L, null, "RELOCATE_SAME_SOURCE"
        );
        BindingPrecheckResult mismatchPre = bindingAdapter.precheckVerifiedSourceBinding(mismatchReq);
        assertThat(mismatchPre.decision()).isEqualTo(PrecheckDecision.REJECT_PERMANENT);
        assertThat(mismatchPre.errorCode()).isEqualTo("RELOCATION_HASH_MISMATCH");

        // 3. Matching SHA-256 precheck + atomic relocation inside TransactionTemplate
        VerifiedSourceBindingRequest matchReq = new VerifiedSourceBindingRequest(
                intakeId, "v119-rec-" + intakeId, "admin@kiemlai.vn", "SCREEN", titleId, entryId,
                promotedRel, "ep4.mp4", SIZE_EP4, HASH_EP4, "worker-kali-01-sources",
                List.of("2160p"), "efficient-h264-v1", false, null, null, 1200L, null, "RELOCATE_SAME_SOURCE"
        );
        BindingPrecheckResult okPre = bindingAdapter.precheckVerifiedSourceBinding(matchReq);
        assertThat(okPre.decision()).isEqualTo(PrecheckDecision.RELOCATE_EXISTING_SAME_SOURCE);
        assertThat(okPre.existingVideoAssetId()).isEqualTo(videoAssetId);
        assertThat(okPre.existingEmbeddedAudioAssetId()).isEqualTo(audioAssetId);

        TransactionTemplate tx = new TransactionTemplate(txManager);
        VerifiedSourceBindingResult bindRes = tx.execute(s -> bindingAdapter.bindVerifiedSourceAndEnqueuePackaging(matchReq));
        assertThat(bindRes).isNotNull();
        assertThat(bindRes.mediaAssetId()).isEqualTo(videoAssetId);
        assertThat(bindRes.mediaAssetVersionId()).isEqualTo(videoVersionId);
        // Existing READY 2160p HLS already satisfies requested 2160p -> NO unnecessary re-encode job!
        assertThat(bindRes.packagingJobId()).isNull();
        assertThat(bindRes.alreadyQueued()).isTrue();

        // Verify BOTH video and embedded audio relocated atomically
        Map<String, Object> vRow = jdbcTemplate.queryForMap(
                "SELECT source_storage_root_id, storage_key FROM media_asset_versions WHERE id = ?", videoVersionId.toString());
        Map<String, Object> aRow = jdbcTemplate.queryForMap(
                "SELECT source_storage_root_id, storage_key FROM media_asset_versions WHERE id = ?", audioVersionId.toString());
        assertThat(vRow.get("source_storage_root_id")).isEqualTo("worker-kali-01-sources");
        assertThat(vRow.get("storage_key")).isEqualTo("ref/" + videoAssetId + "/" + promotedRel);
        assertThat(aRow.get("source_storage_root_id")).isEqualTo("worker-kali-01-sources");
        assertThat(aRow.get("storage_key")).isEqualTo("ref/" + audioAssetId + "/" + promotedRel);

        // Verify pending job rebound, leased job untouched
        assertThat(jdbcTemplate.queryForObject(
                "SELECT target_storage_root_id FROM media_video_packaging_jobs WHERE id = ?",
                String.class, pendingJobId.toString())).isEqualTo("worker-kali-01-sources");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT target_storage_root_id FROM media_video_packaging_jobs WHERE id = ?",
                String.class, leasedJobId.toString())).isEqualTo("primary-library");

        // Verify ZERO duplicate assets created and healthy HLS packages preserved untouched
        Integer assetCountAfter = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_assets", Integer.class);
        assertThat(assetCountAfter).isEqualTo(assetCountBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, videoPkgId.toString()))
                .isEqualTo("READY");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, audioPkgId.toString()))
                .isEqualTo("READY");

        // Mark intake completed and confirm repeated recovery call after completion is still idempotent
        MediaSourceIntake reloaded = intakeRepository.findById(intakeId).orElseThrow();
        reloaded.claimForValidation("worker-kali-01", Duration.ofMinutes(5), Instant.now());
        reloaded.markSourceVerifiedIfOwned(promotedRel, HASH_EP4, 1200.0, 3840, 1608, "hevc",
                reloaded.getLeaseOwner(), reloaded.getLeaseGeneration(), Instant.now());
        reloaded.markSourceRelocatedOrBoundIfOwned(videoAssetId, videoVersionId, null,
                reloaded.getLeaseOwner(), reloaded.getLeaseGeneration(), Instant.now());
        intakeRepository.save(reloaded);

        SourceIntakeItemDTO recAfterDone = intakeService.recoverFailedIntakeAsRelocation(intakeId, "admin@kiemlai.vn", false);
        assertThat(recAfterDone.status()).isEqualTo("PACKAGING_JOB_CREATED");
    }

    @Test
    @Order(4)
    @DisplayName("4. Real MySQL EXPLAIN proves index usage on media_source_intakes and media_video_packaging_jobs without LOWER() full scan")
    void actualMySqlExplainPlansProveIndexUsage() {
        // Seed enough distinct rows so MySQL optimizer picks index access rather than tiny-table scan
        for (int i = 0; i < 40; i++) {
            UUID id = UUID.randomUUID();
            String st = (i % 5 == 0) ? "SOURCE_RECEIVED" : "PACKAGING_JOB_CREATED";
            String root = (i % 2 == 0) ? "worker-kali-01-sources" : "primary-library";
            jdbcTemplate.update(
                    "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, source_mode, target_storage_root_id, original_filename, declared_size_bytes, uploaded_offset_bytes, encoding_profile, confirm_staged_replacement, source_action, status, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                            + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', 'REMOTE_UPLOAD', ?, 'f.mp4', 1024, 1024, 'efficient-h264-v1', 0, 'INITIAL_ATTACH', ?, 0, 0, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                    id.toString(), UUID.randomUUID().toString(), "explain-intake-" + id, root, st);
        }
        jdbcTemplate.execute("ANALYZE TABLE media_source_intakes");
        jdbcTemplate.execute("ANALYZE TABLE media_video_packaging_jobs");

        List<Map<String, Object>> intakeExplain = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM media_source_intakes "
                        + "WHERE status IN ('REQUEST_ACCEPTED', 'SOURCE_RECEIVED', 'VALIDATING_SOURCE') "
                        + "AND target_storage_root_id = 'worker-kali-01-sources' "
                        + "ORDER BY updated_at ASC LIMIT 10");
        System.out.println("EXPLAIN_MEDIA_SOURCE_INTAKES=" + intakeExplain);
        assertThat(intakeExplain).isNotEmpty();
        assertThat(String.valueOf(intakeExplain.get(0).get("key"))).isEqualTo("idx_media_source_intakes_status_root");
        assertThat(String.valueOf(intakeExplain.get(0).get("type"))).isNotEqualToIgnoringCase("ALL");

        List<Map<String, Object>> jobExplain = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM media_video_packaging_jobs "
                        + "WHERE status = 'PENDING' "
                        + "AND next_attempt_at <= UTC_TIMESTAMP(6) "
                        + "AND target_storage_root_id = 'worker-kali-01-sources' "
                        + "ORDER BY next_attempt_at ASC LIMIT 10");
        System.out.println("EXPLAIN_MEDIA_VIDEO_PACKAGING_JOBS=" + jobExplain);
        assertThat(jobExplain).isNotEmpty();
        assertThat(jobExplain.get(0).get("key")).isNotNull();
    }

    @Test
    @Order(5)
    @DisplayName("5. Existing staged replacement-intake compatibility (REPLACE_DIFFERENT_SOURCE + confirm_staged_replacement=true)")
    void existingReplacementIntakeCompatibility() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO screen_titles (id, slug, title, structure, presentation, status, created_at, updated_at, published_at) "
                        + "VALUES (?, ?, 'Kiếm Lai Repl Test', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                titleId.toString(), "kiem-lai-repl-" + titleId.toString().substring(0, 8));
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                videoAssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status, created_at, updated_at, published_at) "
                        + "VALUES (?, ?, ?, 'EPISODE', 6, 'Tập 6', ?, 1200, 'PUBLISHED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                entryId.toString(), titleId.toString(), "tap-6-repl-" + entryId.toString().substring(0, 8), videoAssetId.toString());

        var session = intakeService.createRemoteUploadSession(new CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "v119-repl-" + UUID.randomUUID(), "admin@kiemlai.vn",
                "SCREEN", titleId, entryId, "Tập 6", 6, null, "worker-kali-01-sources",
                "Tap6_New.mp4", 8192L, List.of("2160p"), "efficient-h264-v1", true, "REPLACE_DIFFERENT_SOURCE"
        ));
        assertThat(session.intake().sourceAction()).isEqualTo("REPLACE_DIFFERENT_SOURCE");
        assertThat(session.intake().confirmStagedReplacement()).isTrue();

        VerifiedSourceBindingRequest replPreReq = new VerifiedSourceBindingRequest(
                session.intake().intakeId(), "v119-repl-key", "admin@kiemlai.vn", "SCREEN", titleId, entryId,
                "uploads/Tap6_New.mp4", "Tap6_New.mp4", 8192L, HASH_DIFFERENT, "worker-kali-01-sources",
                List.of("2160p"), "efficient-h264-v1", true, null, null, 1200L, null, "REPLACE_DIFFERENT_SOURCE"
        );
        BindingPrecheckResult replPre = bindingAdapter.precheckVerifiedSourceBinding(replPreReq);
        assertThat(replPre.decision()).isEqualTo(PrecheckDecision.PROCEED_REPLACEMENT_WITHOUT_PREREGISTRATION);

        intakeService.cancelIntake(session.intake().intakeId(), "admin@kiemlai.vn", "cleanup", false);
    }

    @Test
    @Order(6)
    @DisplayName("6. SIMPLIFY01: Lineage resolution resolves superseded failures, preserves genuine unresolved errors, and atomic supersession works cleanly")
    void simplify01LineageResolutionAndAtomicSupersession() {
        UUID titleId = UUID.randomUUID();
        UUID ep3TargetId = UUID.randomUUID();
        UUID ep7TargetId = UUID.randomUUID();
        UUID ep3FailedOldId = UUID.randomUUID();
        UUID ep3SucceededNewId = UUID.randomUUID();
        UUID ep7UnresolvedFailId = UUID.randomUUID();
        UUID ep7AssetId = UUID.randomUUID();
        UUID ep7VersionId = UUID.randomUUID();
        UUID ep7UnrelatedJobId = UUID.randomUUID();
        UUID ep3ActiveJobId = UUID.randomUUID();
        UUID ep3AssetId = UUID.randomUUID();
        UUID ep3VersionId = UUID.randomUUID();

        // Seed Ep 3 active encoding job + historical INTAKE_FAILED (t-60m) + newer PACKAGING_JOB_CREATED (t-5m)
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                ep3AssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', ?, 'worker-kali-01-sources', 'video/mp4', 4096, 'ep3.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                ep3VersionId.toString(), ep3AssetId.toString(), "ref/" + ep3AssetId + "/uploads/ep3.mp4", "3".repeat(64));
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_owner, lease_expires_at, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', 'worker-kali-01-sources', 'LEASED', 'worker-kali-01', DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 20 MINUTE), 1, 1, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                ep3ActiveJobId.toString(), ep3AssetId.toString(), ep3VersionId.toString());

        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, consumer_target_label, consumer_episode_number, source_mode, target_storage_root_id, source_relative_path, original_filename, declared_size_bytes, uploaded_offset_bytes, requested_renditions, encoding_profile, confirm_staged_replacement, source_action, status, verified_sha256, failure_code, failure_reason, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, ?, 'Tập 3', 3, 'REMOTE_UPLOAD', 'worker-kali-01-sources', 'uploads/ep3-old.mp4', 'ep3.mp4', 4096, 4096, '2160p', 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'INTAKE_FAILED', ?, 'SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED', 'ScreenEntry already attached', 0, 1, 1, DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 60 MINUTE), DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 55 MINUTE), 0)",
                ep3FailedOldId.toString(), UUID.randomUUID().toString(), "simp-ep3-old-" + ep3FailedOldId,
                titleId.toString(), ep3TargetId.toString(), "3".repeat(64));
        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, consumer_target_label, consumer_episode_number, source_mode, target_storage_root_id, source_relative_path, original_filename, declared_size_bytes, uploaded_offset_bytes, requested_renditions, encoding_profile, confirm_staged_replacement, source_action, status, verified_sha256, media_asset_id, packaging_job_id, retry_eligible, attempt_count, lease_generation, created_at, updated_at, completed_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, ?, 'Tập 3', 3, 'REMOTE_UPLOAD', 'worker-kali-01-sources', 'uploads/ep3-new.mp4', 'ep3.mp4', 4096, 4096, '2160p', 'efficient-h264-v1', 0, 'RELOCATE_SAME_SOURCE', 'PACKAGING_JOB_CREATED', ?, ?, ?, 0, 1, 1, DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 10 MINUTE), DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE), DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE), 0)",
                ep3SucceededNewId.toString(), UUID.randomUUID().toString(), "simp-ep3-new-" + ep3SucceededNewId,
                titleId.toString(), ep3TargetId.toString(), "3".repeat(64), ep3AssetId.toString(), ep3ActiveJobId.toString());

        // Seed Ep 7 genuine unresolved INTAKE_FAILED with an unrelated PENDING job (NO newer completed intake!)
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                ep7AssetId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, source_storage_root_id, mime_type, size_bytes, original_filename, content_hash, content_hash_status, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', ?, 'worker-kali-01-sources', 'video/mp4', 4096, 'ep7.mp4', ?, 'SERVER_COMPUTED', UTC_TIMESTAMP(6))",
                ep7VersionId.toString(), ep7AssetId.toString(), "ref/" + ep7AssetId + "/uploads/ep7.mp4", "7".repeat(64));
        jdbcTemplate.update(
                "INSERT INTO media_video_packaging_jobs (id, asset_id, source_version_id, source_version_number, packaging_mode, target_storage_root_id, status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 1, 'HYBRID', 'worker-kali-01-sources', 'PENDING', 0, 0, 3, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                ep7UnrelatedJobId.toString(), ep7AssetId.toString(), ep7VersionId.toString());
        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, consumer_target_label, consumer_episode_number, source_mode, target_storage_root_id, source_relative_path, original_filename, declared_size_bytes, uploaded_offset_bytes, requested_renditions, encoding_profile, confirm_staged_replacement, source_action, status, verified_sha256, failure_code, failure_reason, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, ?, 'Tập 7', 7, 'REMOTE_UPLOAD', 'worker-kali-01-sources', 'uploads/ep7-bad.mp4', 'ep7.mp4', 4096, 4096, '2160p', 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'INTAKE_FAILED', ?, 'RELOCATION_HASH_MISMATCH', 'Hash mismatch', 0, 1, 1, DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 4 MINUTE), DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 4 MINUTE), 0)",
                ep7UnresolvedFailId.toString(), UUID.randomUUID().toString(), "simp-ep7-fail-" + ep7UnresolvedFailId,
                titleId.toString(), ep7TargetId.toString(), "8".repeat(64));

        // 1. Web-only read-time lineage resolution resolves Ep 3 WITHOUT touching DB, while Ep 7 stays unresolved!
        List<SourceIntakeItemDTO> recent = intakeService.listActiveAndRecent(50);
        SourceIntakeItemDTO ep3OldDto = recent.stream().filter(i -> ep3FailedOldId.equals(i.intakeId())).findFirst().orElseThrow();
        SourceIntakeItemDTO ep7FailDto = recent.stream().filter(i -> ep7UnresolvedFailId.equals(i.intakeId())).findFirst().orElseThrow();
        assertThat(ep3OldDto.resolved()).isTrue();
        assertThat(ep3OldDto.resolvedByIntakeId()).isEqualTo(ep3SucceededNewId);
        assertThat(ep7FailDto.resolved()).isFalse();
        assertThat(ep7FailDto.resolvedByIntakeId()).isNull();

        // 2. Repeated recoverFailedIntakeAsRelocation on already-superseded Ep 3 auto-closes it cleanly
        // without creating duplicate assets/jobs or disturbing Ep 3's active LEASED packaging job
        Integer jobsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_video_packaging_jobs", Integer.class);
        SourceIntakeItemDTO recovered = intakeService.recoverFailedIntakeAsRelocation(ep3FailedOldId, "admin@kiemlai.vn", false);
        assertThat(recovered.status()).isEqualTo("CANCELLED");
        assertThat(recovered.failureCode()).isEqualTo("RESOLVED_BY_NEWER_INTAKE");
        assertThat(recovered.resolved()).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_video_packaging_jobs", Integer.class)).isEqualTo(jobsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM media_video_packaging_jobs WHERE id = ?", String.class, ep3ActiveJobId.toString()))
                .isEqualTo("LEASED");

        // 3. Atomic Worker-side markPriorFailedIntakesSuperseded closes prior INTAKE_FAILED rows for exact target only
        UUID ep4TargetId = UUID.randomUUID();
        UUID ep4FailedOldId = UUID.randomUUID();
        UUID ep4NewId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, source_mode, target_storage_root_id, original_filename, declared_size_bytes, uploaded_offset_bytes, encoding_profile, confirm_staged_replacement, source_action, status, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'admin@kiemlai.vn', 'SCREEN', ?, ?, 'REMOTE_UPLOAD', 'worker-kali-01-sources', 'ep4.mp4', 4096, 4096, 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'INTAKE_FAILED', 0, 1, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                ep4FailedOldId.toString(), UUID.randomUUID().toString(), "simp-ep4-old-" + ep4FailedOldId, titleId.toString(), ep4TargetId.toString());

        TransactionTemplate tx = new TransactionTemplate(txManager);
        int superseded = Boolean.TRUE.equals(tx.execute(s -> intakeRepository.markPriorFailedIntakesSuperseded(ep4TargetId, ep4NewId, Instant.now()) == 1)) ? 1 : 0;
        assertThat(superseded).isEqualTo(1);
        Map<String, Object> ep4After = jdbcTemplate.queryForMap(
                "SELECT status, failure_code FROM media_source_intakes WHERE id = ?", ep4FailedOldId.toString());
        assertThat(ep4After.get("status")).isEqualTo("CANCELLED");
        assertThat(ep4After.get("failure_code")).isEqualTo("RESOLVED_BY_NEWER_INTAKE");
        // Ep 7 (different target) remains untouched INTAKE_FAILED
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_source_intakes WHERE id = ?", String.class, ep7UnresolvedFailId.toString()))
                .isEqualTo("INTAKE_FAILED");
    }

    @Test
    @Order(7)
    @DisplayName("7. SIMPLIFY01: archiveFailedIntake enforces actor ownership/Admin override, is idempotent, and preserves all media assets/HLS/jobs")
    void simplify01ArchiveFailedIntakeEnforcesOwnershipAndPreservesAllAssets() {
        UUID titleId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();
        UUID failedId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO media_source_intakes (id, batch_id, idempotency_key, actor_principal, consumer_module, consumer_title_id, consumer_target_id, source_mode, target_storage_root_id, source_relative_path, original_filename, declared_size_bytes, uploaded_offset_bytes, encoding_profile, confirm_staged_replacement, source_action, status, retry_eligible, attempt_count, lease_generation, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, ?, 'owner-admin@kiemlai.vn', 'SCREEN', ?, ?, 'REMOTE_UPLOAD', 'worker-kali-01-sources', 'uploads/ep8.mp4', 'ep8.mp4', 4096, 4096, 'efficient-h264-v1', 0, 'INITIAL_ATTACH', 'INTAKE_FAILED', 0, 1, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 0)",
                failedId.toString(), UUID.randomUUID().toString(), "simp-arch-" + failedId, titleId.toString(), targetId.toString());

        Integer assetsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_assets", Integer.class);
        Integer versionsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_asset_versions", Integer.class);
        Integer pkgsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_hls_track_packages", Integer.class);
        Integer jobsBefore = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_video_packaging_jobs", Integer.class);

        // Cross-admin without override is rejected
        assertThatThrownBy(() -> intakeService.archiveFailedIntake(failedId, "other-admin@kiemlai.vn", false))
                .isInstanceOf(MediaSourceIntakeActorAccessDeniedException.class);

        // Owner archives cleanly
        SourceIntakeItemDTO archived = intakeService.archiveFailedIntake(failedId, "owner-admin@kiemlai.vn", false);
        assertThat(archived.status()).isEqualTo("CANCELLED");
        assertThat(archived.failureCode()).isEqualTo("ARCHIVED_BY_ADMIN");
        assertThat(archived.resolved()).isTrue();
        assertThat(archived.retryEligible()).isFalse();

        // Repeated archive is idempotent (including with admin override)
        SourceIntakeItemDTO archivedAgain = intakeService.archiveFailedIntake(failedId, "other-admin@kiemlai.vn", true);
        assertThat(archivedAgain.status()).isEqualTo("CANCELLED");
        assertThat(archivedAgain.failureCode()).isEqualTo("ARCHIVED_BY_ADMIN");

        // Zero deletion of assets, versions, HLS packages, or jobs
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_assets", Integer.class)).isEqualTo(assetsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_asset_versions", Integer.class)).isEqualTo(versionsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_hls_track_packages", Integer.class)).isEqualTo(pkgsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_video_packaging_jobs", Integer.class)).isEqualTo(jobsBefore);

        // Active WAITING_FOR_TRANSFER intake cannot be archived
        var active = intakeService.createRemoteUploadSession(new CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "simp-active-no-arch-" + UUID.randomUUID(), "owner-admin@kiemlai.vn",
                "SCREEN", titleId, UUID.randomUUID(), "Tập 9", 9, null, "worker-kali-01-sources",
                "Tap9.mp4", 4096L, List.of("2160p"), "efficient-h264-v1", false, "INITIAL_ATTACH"
        ));
        assertThatThrownBy(() -> intakeService.archiveFailedIntake(active.intake().intakeId(), "owner-admin@kiemlai.vn", false))
                .isInstanceOf(IllegalStateException.class);
        intakeService.cancelIntake(active.intake().intakeId(), "owner-admin@kiemlai.vn", "cleanup", false);
    }

    @Test
    @Order(8)
    @DisplayName("8. SIMPLIFY01: Real MySQL EXPLAIN on findCompletedByConsumerTargetIdIn uses idx_media_source_intakes_target (no full scan)")
    void simplify01LineageLookupUsesCompositeTargetIndex() {
        jdbcTemplate.execute("ANALYZE TABLE media_source_intakes");
        List<Map<String, Object>> plan = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM media_source_intakes "
                        + "WHERE consumer_target_id IN ('" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "') "
                        + "AND status = 'PACKAGING_JOB_CREATED'");
        System.out.println("EXPLAIN_LINEAGE_RESOLUTION=" + plan);
        assertThat(plan).isNotEmpty();
        assertThat(String.valueOf(plan.get(0).get("key"))).isEqualTo("idx_media_source_intakes_target");
        assertThat(String.valueOf(plan.get(0).get("type"))).isNotEqualToIgnoringCase("ALL");
    }
}
