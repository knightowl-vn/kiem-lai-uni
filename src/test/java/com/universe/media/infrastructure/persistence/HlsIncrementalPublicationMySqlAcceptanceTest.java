package com.universe.media.infrastructure.persistence;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.ActivationResult;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.AudioDependencyLockSetChangedException;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsRenditionOwnershipService;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionResult;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.hls.MediaHlsIncrementalRenditionContractService;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase.RollbackResult;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.AudioBindingHistoryRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.AddMissingRenditionsRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRequestOutcome;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MS08-VIDEO-OPTIMIZATION04B-MYSQL-ACCEPTANCE01: Production-Path Real MySQL 8.0 Acceptance Suite
 * (Cases A through G) exercising actual Spring services, JPA adapters, Flyway V114 migration,
 * Hibernate 6.6 validation &amp; L1 safety, InnoDB {@code REPEATABLE READ} concurrency, atomic
 * incremental activation, forced post-DML rollback, audio target rebinding + history, protected
 * O(1) rollback, playback hot-path SQL isolation, and bounded storage accounting.
 *
 * <p>Strictly disabled by default (zero database connections). Runs ONLY when BOTH
 * {@code MS08_OPT04B_MYSQL_ENABLED=true} and {@code MS08_OPT04A_MYSQL_ENABLED=true} plus explicit
 * {@code TEST_MYSQL_PASS} are set against local {@code localhost:3306/kiemlai_test}. Holds the
 * dual-layer {@link HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease} across the entire run,
 * fakes ONLY external R2 storage (zero live R2 calls), and cleans up all synthetic fixtures in
 * {@code @AfterAll}.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT04B_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@DisplayName("MS08-VIDEO-OPTIMIZATION04B+FIX02 Real MySQL 8.0 Acceptance Suite (Cases A-H, kiemlai_test)")
class HlsIncrementalPublicationMySqlAcceptanceTest {

    private static final String OPT04B_ENV = "MS08_OPT04B_MYSQL_ENABLED";
    private static final String OPT04B_PROP = "ms08.opt04b.mysql.enabled";

    private static final Instant T0 = Instant.parse("2026-12-24T12:00:00Z");
    private static final AtomicReference<Instant> TEST_CLOCK = new AtomicReference<>(T0);
    private static final CopyOnWriteArrayList<String> CAPTURED_SQL = new CopyOnWriteArrayList<>();

    private static final ContentHash SOURCE_SHA = ContentHash.of("1".repeat(64));
    private static final ContentHash AUDIO_SHA = ContentHash.of("2".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("b".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("c".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("d".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("e".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("f".repeat(64));
    private static final ContentHash TIMELINE_DIGEST =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));

    private static volatile boolean preBootExecuted = false;
    private static volatile HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease heldFixtureLease;
    private static volatile int cleanBootstrapMigrationCount = 0;
    private static volatile int cleanBootstrapMaxVersion = 0;

    // Pre-existing V113 historical fixture preserved across V113 -> V114 upgrade
    private static final UUID HIST_V113_ASSET_ID = UUID.fromString("55555555-1111-4111-8111-111111111101");
    private static final UUID HIST_V113_VERSION_ID = UUID.fromString("55555555-1111-4111-8111-111111111102");
    private static final UUID HIST_V113_PKG_ID = UUID.fromString("55555555-1111-4111-8111-111111111103");
    private static final UUID HIST_V113_PKG_UUID = UUID.fromString("55555555-1111-4111-8111-111111111104");
    private static final UUID HIST_V113_JOB_ID = UUID.fromString("55555555-1111-4111-8111-111111111105");
    private static final UUID HIST_V113_REND_ID = UUID.fromString("55555555-1111-4111-8111-111111111106");
    private static final UUID HIST_V113_REND_UUID = UUID.fromString("55555555-1111-4111-8111-111111111107");

    private final List<UUID> createdAssetIds = new CopyOnWriteArrayList<>();
    private final List<String> createdOutboxScopeKeys = new CopyOnWriteArrayList<>();

    public static final class CapturingStatementInspector implements StatementInspector {
        @Override
        public String inspect(String sql) {
            if (sql != null) {
                CAPTURED_SQL.add(sql);
            }
            return sql;
        }
    }

    /**
     * Pure in-memory isolated storage fake (ZERO live R2/network calls) tracking exact
     * PUT/COPY/DELETE/LIST/GET counters for remote verification &amp; protected rollback tests.
     */
    static final class IsolatedFakeStoragePort implements HlsDualDestinationStoragePort {
        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        private final AtomicInteger putCount = new AtomicInteger();
        private final AtomicInteger copyCount = new AtomicInteger();
        private final AtomicInteger deleteCount = new AtomicInteger();
        private final AtomicInteger listCount = new AtomicInteger();
        private final AtomicInteger getCount = new AtomicInteger();

        void reset() {
            objects.clear();
            resetCounters();
        }

        void resetCounters() {
            putCount.set(0);
            copyCount.set(0);
            deleteCount.set(0);
            listCount.set(0);
            getCount.set(0);
        }

        int putCount() { return putCount.get(); }
        int copyCount() { return copyCount.get(); }
        int deleteCount() { return deleteCount.get(); }
        int listCount() { return listCount.get(); }
        int getCount() { return getCount.get(); }

        void seedObject(String key, byte[] content) {
            objects.put(key, content.clone());
        }

        void removeObject(String key) {
            objects.remove(key);
        }

        void seedRenditionObjects(MediaHlsVideoRendition rendition, HlsRenditionObjectInventory inventory) {
            String prefix = rendition.getRenditionPrefix().value();
            for (HlsRenditionObjectInventory.Entry e : inventory.entries()) {
                // Store exact-size placeholder bytes (playlist & init carry real matching digests below)
                objects.put(prefix + e.relativePath(), new byte[(int) Math.min(e.sizeBytes(), 4096L)]);
            }
            // Also remember authoritative inventory sizing/hashes for inspection
            seededInventories.put(prefix, inventory);
            seededInitHashes.put(prefix, rendition.getInitSegmentSha256());
        }

        private final Map<String, HlsRenditionObjectInventory> seededInventories = new ConcurrentHashMap<>();
        private final Map<String, ContentHash> seededInitHashes = new ConcurrentHashMap<>();

        @Override
        public String configuredBucketFor(HlsStorageDestination destination) {
            return destination == HlsStorageDestination.PRIVATE_HLS ? "kiemlai-hls-private" : "kiemlai-hls-public";
        }

        @Override
        public Optional<String> resolvePublicCdnBaseUrl() {
            return Optional.of("https://cdn.kiemlai.test");
        }

        @Override
        public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
            putCount.incrementAndGet();
            throw new UnsupportedOperationException("Not used in MySQL acceptance suite.");
        }

        @Override
        public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command) {
            throw new UnsupportedOperationException("Not used in MySQL acceptance suite.");
        }

        @Override
        public void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl) {
            putCount.incrementAndGet();
            objects.put(objectKey.value(), contentBytes.clone());
        }

        @Override
        public HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand command) {
            listCount.incrementAndGet();
            String prefix = command.renditionPrefix().value();
            HlsRenditionObjectInventory expectedInv = command.expectedInventory();
            List<String> missing = new ArrayList<>();
            long observedBytes = 0L;
            int observedCount = 0;
            for (HlsRenditionObjectInventory.Entry e : expectedInv.entries()) {
                String fullKey = prefix + e.relativePath();
                if (!objects.containsKey(fullKey)) {
                    missing.add(e.relativePath());
                } else {
                    observedCount++;
                    observedBytes += e.sizeBytes();
                }
            }
            if (!missing.isEmpty()) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.MISSING_OBJECTS,
                        command.renditionPrefix(),
                        observedCount,
                        observedBytes,
                        !missing.contains("playlist.m3u8"),
                        false,
                        false,
                        null,
                        null,
                        List.copyOf(missing),
                        List.of(),
                        List.of(),
                        1,
                        0,
                        TEST_CLOCK.get(),
                        "Missing objects in isolated fake storage: " + missing
                );
            }
            // Simulate bounded GET of playlist.m3u8 + init.mp4 (2 GET requests)
            getCount.addAndGet(2);
            ContentHash playlistHash = expectedInv.playlistSha256();
            ContentHash initHash = seededInitHashes.getOrDefault(prefix, INIT_SHA);
            return new HlsRemoteRenditionInspection(
                    RemoteInspectionStatus.COMPLETE_MATCH,
                    command.renditionPrefix(),
                    observedCount,
                    observedBytes,
                    true,
                    true,
                    true,
                    playlistHash,
                    initHash,
                    List.of(),
                    List.of(),
                    List.of(),
                    1,
                    2,
                    TEST_CLOCK.get(),
                    "Verified exact key set, sizes, playlist SHA-256, and init SHA-256 in isolated fake storage."
            );
        }

        @Override
        public RemoteObjectDigestResult inspectRemoteObjectDigest(
                HlsStorageDestination destination,
                String bucketName,
                StorageKey objectKey,
                ContentHash expectedSha256
        ) {
            getCount.incrementAndGet();
            byte[] data = objects.get(objectKey.value());
            if (data == null) {
                return new RemoteObjectDigestResult(false, 0L, null, 1, "Object missing: " + objectKey.value());
            }
            ContentHash actual = sha256(data);
            return new RemoteObjectDigestResult(true, data.length, actual, 1, "OK");
        }
    }

    @TestConfiguration
    static class Opt04bMySqlTestConfig {
        @Bean
        @Primary
        ClockPort opt04bMySqlClockPort() {
            return TEST_CLOCK::get;
        }

        @Bean
        @Primary
        IsolatedFakeStoragePort isolatedFakeStoragePort() {
            return new IsolatedFakeStoragePort();
        }
    }

    @DynamicPropertySource
    static void configureIsolatedLocalMySql(DynamicPropertyRegistry registry) {
        String opt04bFlag = System.getProperty(OPT04B_PROP);
        if (opt04bFlag == null || opt04bFlag.isBlank()) {
            opt04bFlag = System.getenv(OPT04B_ENV);
        }
        if (!"true".equalsIgnoreCase(opt04bFlag)) {
            throw new IllegalStateException(
                    "MS08-OPT04B MySQL safety gate rejected execution: explicit " + OPT04B_ENV + "=true is required."
            );
        }
        HlsVideoRenditionMySqlGuard.ValidatedTarget target = HlsVideoRenditionMySqlGuard.validateAndResolve();

        if (!preBootExecuted) {
            // Acquire and HOLD dual-layer exclusivity lease (OS FileLock + MySQL GET_LOCK)
            heldFixtureLease = HlsVideoRenditionMySqlGuard.acquireExclusiveFixtureLease(target);
            var id = heldFixtureLease.serverIdentity();
            System.out.printf("OPT04B_MYSQL_PREFLIGHT: version=%s hostname=%s port=%d schema=%s advisoryLock=%s osLock=%s%n",
                    id.version(), id.hostname(), id.port(), id.currentDatabase(),
                    heldFixtureLease.advisoryLockName(), heldFixtureLease.osLockPath());

            // Phase 1: Clean empty-schema V1..V114 Flyway bootstrap
            TestDatabaseSupport.resetTestDatabase(target.schema());
            Flyway cleanFlyway = Flyway.configure()
                    .dataSource(target.jdbcUrl(), target.user(), target.password())
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .load();
            cleanFlyway.migrate();
            cleanFlyway.validate();
            MigrationInfo[] cleanInfos = cleanFlyway.info().all();
            cleanBootstrapMigrationCount = cleanInfos.length;
            int maxVer = 0;
            for (MigrationInfo mi : cleanInfos) {
                if (mi.getState() != MigrationState.SUCCESS) {
                    throw new IllegalStateException("Clean bootstrap migration not SUCCESS: " + mi.getScript());
                }
                maxVer = Math.max(maxVer, Integer.parseInt(mi.getVersion().getVersion()));
            }
            cleanBootstrapMaxVersion = maxVer;
            System.out.printf("OPT04B_CLEAN_BOOTSTRAP: applied=%d maxVersion=%d%n",
                    cleanBootstrapMigrationCount, cleanBootstrapMaxVersion);

            // Phase 2: Independent V114 -> V115 upgrade verification on pre-seeded historical data
            TestDatabaseSupport.resetTestDatabase(target.schema());
            Flyway v114Flyway = Flyway.configure()
                    .dataSource(target.jdbcUrl(), target.user(), target.password())
                    .locations("classpath:db/migration")
                    .target("114")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .load();
            v114Flyway.migrate();
            seedHistoricalV113Fixture(target);
            preBootExecuted = true;
        }

        TestDatabaseSupport.configureDynamicProperties(registry);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.baseline-on-migrate", () -> false);
        registry.add("spring.flyway.validate-on-migrate", () -> true);
        registry.add("spring.flyway.clean-disabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.open-in-view", () -> false);
        registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector",
                CapturingStatementInspector.class::getName);

        // Enable OPT04B incremental backend contracts & playback contract (ZERO workers, ZERO live R2!)
        registry.add("media.hls.incremental-renditions.enabled", () -> true);
        registry.add("media.hls.packaging.enabled", () -> false);
        registry.add("media.hls.worker.enabled", () -> false);
        registry.add("media.hls.hybrid.storage.enabled", () -> false);
        registry.add("media.hls.storage.r2.enabled", () -> false);
        registry.add("media.hls.hybrid.playback.enabled", () -> true);
        registry.add("media.hls.hybrid.playback.active-key-id", () -> "k-mysql-test");
        registry.add("media.hls.hybrid.playback.signing-keys.k-mysql-test",
                () -> "synthetic-opt04b-mysql-signing-secret-only-32bytes");
        registry.add("media.hls.hybrid.playback.public-cdn-base-url", () -> "https://cdn.kiemlai.test");
        registry.add("media.hls.hybrid.playback.private-worker-base-url", () -> "https://hls-worker.kiemlai.test");
        registry.add("identity.password-reset.token-cleanup.schedule.enabled", () -> false);
        registry.add("app.base-url", () -> "https://kiemlai.test.local");
        registry.add("security.remember-me.key", () -> "opt04b-synthetic-remember-me-key-only-000222");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> "opt04b-synthetic-client-id");
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "opt04b-synthetic-client-secret");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> 2525);
        registry.add("spring.mail.username", () -> "opt04b-disabled@example.test");
        registry.add("spring.mail.password", () -> "opt04b-synthetic-mail-disabled");
    }

    private static void seedHistoricalV113Fixture(HlsVideoRenditionMySqlGuard.ValidatedTarget target) {
        Timestamp ts = Timestamp.from(T0.minus(Duration.ofDays(2)));
        try (Connection conn = DriverManager.getConnection(target.jdbcUrl(), target.user(), target.password())) {
            conn.setAutoCommit(false);
            insertAssetAndVersionRaw(conn, HIST_V113_ASSET_ID, HIST_V113_VERSION_ID, "VIDEO", "PUBLIC",
                    "opt04b-hist-v113", "local-source", "opt04b/hist/ep1.mp4", SOURCE_SHA.value(), "video/mp4", ts);

            String pkgPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.VIDEO_ONLY, HIST_V113_ASSET_ID, 1, HIST_V113_PKG_UUID, HlsStorageKeyFormat.V2
            ).value();
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_hls_track_packages (
                        id, asset_id, source_version_id, source_version_number, package_uuid,
                        package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                        base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                        segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                        renditions_json, artifacts_manifest_json, total_size_bytes, object_count, status,
                        created_at, verified_at, ready_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                              ?, ?, ?, NULL, 8, 'efficient-h264-v1', 'slow', 21.64,
                              '{"profile":"efficient-h264-v1","segDur":8,"video":[{"tier":"2160p","w":3840,"h":1608,"codecs":"avc1.640033","bandwidth":8500000,"avgBandwidth":7000000,"playlist":"2160p/playlist.m3u8"}]}',
                              '[]', 23604824, 11, 'READY', ?, ?, ?, ?, 0)
                    """)) {
                ps.setString(1, HIST_V113_PKG_ID.toString());
                ps.setString(2, HIST_V113_ASSET_ID.toString());
                ps.setString(3, HIST_V113_VERSION_ID.toString());
                ps.setString(4, HIST_V113_PKG_UUID.toString());
                ps.setString(5, pkgPrefix);
                ps.setString(6, pkgPrefix + "master.m3u8");
                ps.setString(7, INIT_SHA.value());
                ps.setTimestamp(8, ts);
                ps.setTimestamp(9, ts);
                ps.setTimestamp(10, ts);
                ps.setTimestamp(11, ts);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_video_packaging_jobs (
                        id, asset_id, source_version_id, source_version_number, packaging_mode,
                        requested_renditions, encoding_profile, effective_segment_duration_seconds,
                        effective_x264_preset, status, lease_generation, attempt_count, max_attempts,
                        next_attempt_at, created_at, updated_at, completed_at, persistence_version
                    ) VALUES (?, ?, ?, 1, 'HYBRID', '2160p', 'efficient-h264-v1', 8, 'slow',
                              'SUCCEEDED', 1, 1, 3, ?, ?, ?, ?, 0)
                    """)) {
                ps.setString(1, HIST_V113_JOB_ID.toString());
                ps.setString(2, HIST_V113_ASSET_ID.toString());
                ps.setString(3, HIST_V113_VERSION_ID.toString());
                ps.setTimestamp(4, ts);
                ps.setTimestamp(5, ts);
                ps.setTimestamp(6, ts);
                ps.setTimestamp(7, ts);
                ps.executeUpdate();
            }

            String rendPrefix = HlsPackageKeyValidator.buildRenditionPrefix(
                    HIST_V113_ASSET_ID, 1, HIST_V113_REND_UUID, HlsStorageKeyFormat.V2
            ).value();
            HlsRenditionObjectInventory inv = sampleInventory(50_000_000L);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_hls_video_renditions (
                        id, rendition_uuid, asset_id, source_version_id, source_version_number,
                        source_content_sha256, quality_tier, encoding_profile, effective_x264_preset,
                        effective_segment_duration_seconds, visibility_scope, storage_provider_id,
                        storage_bucket_name, rendition_prefix, playlist_key, init_segment_key,
                        init_segment_sha256, actual_codec_string, actual_width, actual_height,
                        actual_frame_rate, actual_h264_profile, actual_h264_level, verified_max_ref_frames,
                        bitstream_provenance, segment_count, duration_seconds, segment_timeline_digest_sha256,
                        inventory_digest_sha256, peak_bitrate_bps, average_bitrate_bps, total_size_bytes,
                        object_count, objects_manifest_json, status, attempt_fence_token,
                        verified_at, created_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, ?, 1, ?, '2160p', 'efficient-h264-v1', 'slow', 8,
                              'PUBLIC_DELIVERY', 'r2-hls', 'kiemlai-hls-public', ?, ?, ?,
                              ?, 'avc1.640033', 3840, 1608, 25.0, 'High', '5.1', 4,
                              'SPS_AVCC_VERIFIED', 3, 21.64, ?, ?, 8500000, 7000000, ?, 5, ?,
                              'VERIFIED_AVAILABLE', 'hist-att-1', ?, ?, ?, 0)
                    """)) {
                ps.setString(1, HIST_V113_REND_ID.toString());
                ps.setString(2, HIST_V113_REND_UUID.toString());
                ps.setString(3, HIST_V113_ASSET_ID.toString());
                ps.setString(4, HIST_V113_VERSION_ID.toString());
                ps.setString(5, SOURCE_SHA.value());
                ps.setString(6, rendPrefix);
                ps.setString(7, rendPrefix + "playlist.m3u8");
                ps.setString(8, rendPrefix + "init.mp4");
                ps.setString(9, INIT_SHA.value());
                ps.setString(10, TIMELINE_DIGEST.value());
                ps.setString(11, inv.canonicalInventoryDigest().value());
                ps.setLong(12, inv.totalSizeBytes());
                ps.setString(13, inv.toCanonicalJson());
                ps.setTimestamp(14, ts);
                ps.setTimestamp(15, ts);
                ps.setTimestamp(16, ts);
                ps.executeUpdate();
            }
            conn.commit();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to seed V113 historical fixture: " + ex.getMessage(), ex);
        }
    }

    private static void insertAssetAndVersionRaw(
            Connection conn, UUID assetId, UUID versionId, String mediaType, String visibility,
            String clientTag, String providerId, String storageKey, String sha256, String mimeType, Timestamp ts
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, ?, ?, ?)
                """)) {
            ps.setString(1, assetId.toString());
            ps.setString(2, mediaType);
            ps.setString(3, visibility);
            ps.setString(4, clientTag);
            ps.setTimestamp(5, ts);
            ps.setTimestamp(6, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, content_hash, content_hash_status, size_bytes, mime_type,
                    storage_provider_id, storage_key, original_filename, created_at
                ) VALUES (?, ?, 1, ?, 'SERVER_COMPUTED', 1825810177, ?, ?, ?, 'ep1.mp4', ?)
                """)) {
            ps.setString(1, versionId.toString());
            ps.setString(2, assetId.toString());
            ps.setString(3, sha256);
            ps.setString(4, mimeType);
            ps.setString(5, providerId);
            ps.setString(6, storageKey);
            ps.setTimestamp(7, ts);
            ps.executeUpdate();
        }
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JpaMediaHlsVideoRenditionAdapter renditionAdapter;
    @Autowired private JpaMediaHlsTrackPackageAdapter trackPackageAdapter;
    @Autowired private MediaVideoPackagingJobPersistenceAdapter jobAdapter;
    @Autowired private MediaVideoHlsPackagePersistenceAdapter legacyHlsPackageAdapter;
    @Autowired private SpringDataMediaHlsTrackPackageJpaRepository trackPackageJpaRepository;
    @Autowired private HlsRenditionOwnershipService ownershipService;
    @Autowired private HlsRenditionStorageAccountingService accountingService;
    @Autowired private HlsRenditionRemoteVerificationService remoteVerificationService;
    @Autowired private MediaHlsIncrementalRenditionContractService contractService;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
    @Autowired private RollbackHlsVideoPackageUseCase rollbackUseCase;
    @Autowired private FailMediaVideoPackagingJobUseCase failJobUseCase;
    @Autowired private MediaHlsPlaybackContractService playbackContractService;
    @Autowired private IsolatedFakeStoragePort fakeStorage;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void resetPerTestClockAndFakeStorage() {
        TEST_CLOCK.set(T0);
        CAPTURED_SQL.clear();
        fakeStorage.reset();
    }

    @AfterAll
    void cleanUpSyntheticRowsAndReleaseFixtureExclusivityLock() {
        try {
            for (String scopeKey : createdOutboxScopeKeys) {
                jdbcTemplate.update("DELETE FROM media_hls_track_revocation_outbox WHERE scope_key = ?", scopeKey);
            }
            List<UUID> allAssets = new ArrayList<>(createdAssetIds);
            allAssets.add(HIST_V113_ASSET_ID);
            // Delete binding history first (ON DELETE RESTRICT FKs referencing media_hls_track_packages)
            for (UUID aid : allAssets) {
                String s = aid.toString();
                jdbcTemplate.update("""
                        DELETE FROM media_hls_audio_binding_history
                         WHERE audio_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?)
                            OR from_video_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?)
                            OR to_video_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?)
                        """, s, s, s);
            }
            // Clear target_video_package_id pointers on audio packages before deleting video packages
            for (UUID aid : allAssets) {
                String s = aid.toString();
                jdbcTemplate.update("UPDATE media_hls_track_packages SET target_video_package_id = NULL WHERE asset_id = ?", s);
            }
            for (UUID aid : allAssets) {
                String s = aid.toString();
                jdbcTemplate.update("DELETE FROM media_hls_package_rendition_refs WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_hls_video_renditions WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", s);
            }
        } finally {
            if (heldFixtureLease != null) {
                heldFixtureLease.close();
                heldFixtureLease = null;
            }
        }
    }

    // =========================================================================
    // CASE A — Schema, Migration (V1..V116 & V114->V116), Hibernate Validate, Constraints
    // =========================================================================

    @Test
    @Order(1)
    @DisplayName("CASE A: V1..V116 bootstrap, V114->V116 upgrade, Hibernate validate, historical preservation, V115 constraint relaxation, V116 index, and exact V114 constraint error codes")
    void caseASchemaMigrationHistoricalPreservationAndExactConstraints() throws Exception {
        // 1. Verify clean bootstrap and V114->V116 upgrade + Hibernate ddl-auto=validate (already passed at boot!)
        assertThat(cleanBootstrapMigrationCount).isGreaterThanOrEqualTo(116);
        assertThat(cleanBootstrapMaxVersion).isGreaterThanOrEqualTo(116);
        assertThat(heldFixtureLease).isNotNull();
        assertThat(heldFixtureLease.isActive()).isTrue();

        // Prove MySQL advisory lock is actively held by our lease connection
        try (Connection secondConn = dataSource.getConnection();
             PreparedStatement ps = secondConn.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            ps.setString(1, heldFixtureLease.advisoryLockName());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(0);
            }
        }

        // Verify V114, V115, and V116 Flyway history rows succeeded
        Integer v114Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '114' AND success = 1",
                Integer.class
        );
        assertThat(v114Success).isEqualTo(1);
        Integer v115Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '115' AND success = 1",
                Integer.class
        );
        assertThat(v115Success).isEqualTo(1);
        Integer v116Success = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '116' AND success = 1",
                Integer.class
        );
        assertThat(v116Success).isEqualTo(1);

        // Verify V116 composite index exact ordered column list
        List<String> v116IndexColumns = jdbcTemplate.queryForList("""
                SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS
                 WHERE TABLE_SCHEMA = DATABASE()
                   AND TABLE_NAME = 'media_hls_track_packages'
                   AND INDEX_NAME = 'idx_hls_track_pkg_target_video'
                 ORDER BY SEQ_IN_INDEX ASC
                """, String.class);
        assertThat(v116IndexColumns).containsExactly("target_video_package_id", "package_mode", "status");

        // Verify pre-existing V113 historical rows survived V113 -> V114 untouched with NULL new columns -> safe runtime defaults
        TrackPackageRecord histPkg = trackPackageAdapter.findById(HIST_V113_PKG_ID).orElseThrow();
        assertThat(histPkg.storageLayout()).isNull();
        assertThat(histPkg.effectiveStorageLayout()).isEqualTo(HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX);
        MediaVideoPackagingJob histJob = jobAdapter.findById(HIST_V113_JOB_ID).orElseThrow();
        assertThat(histJob.getJobIntent()).isNull();
        assertThat(histJob.effectiveJobIntent()).isEqualTo(HlsPackagingJobIntent.INITIAL_OR_FULL);
        assertThat(histJob.getExpectedActiveVideoPackageId()).isNull();
        assertThat(renditionAdapter.findById(HIST_V113_REND_ID)).isPresent();

        // Verify exact V114 columns & indexes in INFORMATION_SCHEMA
        Integer v114JobCols = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'media_video_packaging_jobs'
                   AND COLUMN_NAME IN ('job_intent','expected_active_video_package_id',
                       'expected_active_video_package_version','incremental_intent_json','request_idempotency_key')
                """, Integer.class);
        assertThat(v114JobCols).isEqualTo(5);

        Integer v114PkgCol = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'media_hls_track_packages'
                   AND COLUMN_NAME = 'storage_layout'
                """, Integer.class);
        assertThat(v114PkgCol).isEqualTo(1);

        Integer v114HistIndexes = jdbcTemplate.queryForObject("""
                SELECT COUNT(DISTINCT INDEX_NAME) FROM INFORMATION_SCHEMA.STATISTICS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'media_hls_audio_binding_history'
                   AND INDEX_NAME IN ('PRIMARY','idx_hls_aud_bind_hist_to','idx_hls_aud_bind_hist_audio')
                """, Integer.class);
        assertThat(v114HistIndexes).isEqualTo(3);

        // 2. Isolate EVERY V114 CHECK, UNIQUE, and FK constraint using valid fixtures & exact MySQL error codes!
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        seedAssetVersion(assetId, verId, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseA-vid");
        UUID audioAssetId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        seedAssetVersion(audioAssetId, audioVerId, "AUDIO", "PRIVATE", AUDIO_SHA, "opt04b-caseA-aud");

        UUID p1 = insertVideoTrackPackageRaw(assetId, verId, "READY", "SHARED_IMMUTABLE_RENDITIONS", null, null, 500L);
        UUID p2 = insertVideoTrackPackageRaw(assetId, verId, "SUPERSEDED", "SHARED_IMMUTABLE_RENDITIONS", T0, T0.plus(Duration.ofDays(7)), 500L);
        UUID a1 = insertAudioTrackPackageRaw(audioAssetId, audioVerId, "PRIVATE_HLS", p1, 21.64, 8, 2_000_000L);
        Timestamp ts = Timestamp.from(T0);

        // 2a. chk_hls_job_intent_v114 (MySQL 3819)
        Throwable errJobIntent = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    job_intent, status, lease_generation, attempt_count, max_attempts,
                    next_attempt_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'BOGUS_INTENT', 'FAILED', 0, 0, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), ts, ts, ts));
        assertMySqlError("chk_hls_job_intent_v114", errJobIntent, 3819, "chk_hls_job_intent_v114");

        // 2b. chk_hls_job_expected_pkg_ver_v114 (MySQL 3819)
        Throwable errNegVer = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    job_intent, expected_active_video_package_version, status, lease_generation,
                    attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'INITIAL_OR_FULL', -1, 'FAILED', 0, 0, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), ts, ts, ts));
        assertMySqlError("chk_hls_job_expected_pkg_ver_v114", errNegVer, 3819, "chk_hls_job_expected_pkg_ver_v114");

        // 2c. chk_hls_job_idemp_key_v114 (MySQL 3819)
        Throwable errBlankIdemp = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    request_idempotency_key, status, lease_generation, attempt_count, max_attempts,
                    next_attempt_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', '   ', 'FAILED', 0, 0, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), ts, ts, ts));
        assertMySqlError("chk_hls_job_idemp_key_v114", errBlankIdemp, 3819, "chk_hls_job_idemp_key_v114");

        // 2d. uq_hls_job_source_idemp_v114 (MySQL 1062)
        jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    request_idempotency_key, status, lease_generation, attempt_count, max_attempts,
                    next_attempt_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'dup-idemp-caseA', 'FAILED', 0, 0, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), ts, ts, ts);
        Throwable errDupIdemp = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    request_idempotency_key, status, lease_generation, attempt_count, max_attempts,
                    next_attempt_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'dup-idemp-caseA', 'CANCELLED', 0, 0, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), ts, ts, ts));
        assertMySqlError("uq_hls_job_source_idemp_v114", errDupIdemp, 1062, "uq_hls_job_source_idemp_v114");

        // 2e. chk_hls_track_pkg_storage_layout_v114 (MySQL 3819)
        Throwable errLayout = catchThrowable(() -> insertVideoTrackPackageRaw(
                assetId, verId, "ABANDONED", "BOGUS_LAYOUT", null, null, 100L));
        assertMySqlError("chk_hls_track_pkg_storage_layout_v114", errLayout, 3819, "chk_hls_track_pkg_storage_layout_v114");

        // 2f. chk_hls_aud_bind_hist_diff_pkg (MySQL 3819) — valid FKs, identical from/to!
        Throwable errSamePkg = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INCREMENTAL_ACTIVATION', NULL, ?)
                """, UUID.randomUUID().toString(), a1.toString(), p1.toString(), p1.toString(), ts));
        assertMySqlError("chk_hls_aud_bind_hist_diff_pkg", errSamePkg, 3819, "chk_hls_aud_bind_hist_diff_pkg");

        // 2g. chk_hls_aud_bind_hist_type (MySQL 3819) — valid FKs & diff packages, invalid transition_type!
        Throwable errType = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INVALID_TRANSITION', NULL, ?)
                """, UUID.randomUUID().toString(), a1.toString(), p1.toString(), p2.toString(), ts));
        assertMySqlError("chk_hls_aud_bind_hist_type", errType, 3819, "chk_hls_aud_bind_hist_type");

        // 2h. fk_hls_aud_bind_hist_audio / from / to (MySQL 1452)
        Throwable errFkAudio = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INCREMENTAL_ACTIVATION', NULL, ?)
                """, UUID.randomUUID().toString(), UUID.randomUUID().toString(), p1.toString(), p2.toString(), ts));
        assertMySqlError("fk_hls_aud_bind_hist_audio", errFkAudio, 1452, "fk_hls_aud_bind_hist_audio");

        Throwable errFkFrom = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INCREMENTAL_ACTIVATION', NULL, ?)
                """, UUID.randomUUID().toString(), a1.toString(), UUID.randomUUID().toString(), p2.toString(), ts));
        assertMySqlError("fk_hls_aud_bind_hist_from", errFkFrom, 1452, "fk_hls_aud_bind_hist_from");

        Throwable errFkTo = catchThrowable(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INCREMENTAL_ACTIVATION', NULL, ?)
                """, UUID.randomUUID().toString(), a1.toString(), p1.toString(), UUID.randomUUID().toString(), ts));
        assertMySqlError("fk_hls_aud_bind_hist_to", errFkTo, 1452, "fk_hls_aud_bind_hist_to");

        // 2i. Valid history INSERT succeeds, and ON DELETE RESTRICT blocks deleting referenced video/audio package (MySQL 1451)
        jdbcTemplate.update("""
                INSERT INTO media_hls_audio_binding_history (
                    id, audio_package_id, from_video_package_id, to_video_package_id,
                    transition_type, job_id, transitioned_at
                ) VALUES (?, ?, ?, ?, 'INCREMENTAL_ACTIVATION', NULL, ?)
                """, UUID.randomUUID().toString(), a1.toString(), p1.toString(), p2.toString(), ts);
        Throwable errRestrict = catchThrowable(() -> jdbcTemplate.update(
                "DELETE FROM media_hls_track_packages WHERE id = ?", p2.toString()));
        assertMySqlError("fk_hls_aud_bind_hist_to ON DELETE RESTRICT", errRestrict, 1451, "fk_hls_aud_bind_hist_to");

        System.out.println("OPT04B_CASE_A_SCHEMA_MIGRATION_CONSTRAINTS: PASS (114 migrations, V113->V114 preserved, 9 isolated SQL error codes verified)");
    }

    // =========================================================================
    // CASE B — Incremental Job Persistence, Fencing, Idempotency, Reclaim & Retry
    // =========================================================================

    @Test
    @Order(2)
    @DisplayName("CASE B: Incremental job persistence, immutable intent, idempotency replay, lease reclaim, and stale/conflict rejection")
    void caseBIncrementalJobPersistenceIdempotencyAndLeaseReclaim() {
        UUID videoAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        seedAssetVersion(videoAssetId, verId, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseB");

        MediaHlsVideoRendition r4k = saveVerifiedRendition(videoAssetId, verId, "2160p", 1_700_000_000L);
        UUID p1Id = insertSharedVideoTrackPackage(videoAssetId, verId, "READY", List.of(r4k), 512L);
        ownershipService.attachVerifiedRenditionsToPackage(
                videoAssetId, p1Id, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        TrackPackageRecord p1 = trackPackageAdapter.findById(p1Id).orElseThrow();

        // 1. Reject stale expectedActiveVideoPackageId & stale version
        assertThatThrownBy(() -> contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, UUID.randomUUID(), p1.persistenceVersion(), List.of("1080p"), "stale-1")
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("Stale expectedActiveVideoPackageId");

        assertThatThrownBy(() -> contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion() + 99L, List.of("1080p"), "stale-2")
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("Stale expectedActiveVideoPackageVersion");

        // 2. Honest ALREADY_SATISFIED for already-present 2160p
        IncrementalJobRequestResultDTO satisfied = contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion(), List.of("2160p"), null)
        );
        assertThat(satisfied.outcome()).isEqualTo(IncrementalRequestOutcome.ALREADY_SATISFIED);
        assertThat(satisfied.jobId()).isNull();

        // 3. Enqueue +1080p with idempotency key and verify full persisted intent in MySQL
        IncrementalJobRequestResultDTO enqueued = contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion(), List.of("1080p"), "caseB-add-1080")
        );
        assertThat(enqueued.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);
        assertThat(enqueued.targetRenditions()).containsExactly("2160p", "1080p");
        assertThat(enqueued.encodeOnlyTiers()).containsExactly("1080p");
        assertThat(enqueued.reuseTiers()).containsExactly("2160p");

        MediaVideoPackagingJob reloaded = jobAdapter.findById(enqueued.jobId()).orElseThrow();
        assertThat(reloaded.effectiveJobIntent()).isEqualTo(HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS);
        assertThat(reloaded.getExpectedActiveVideoPackageId()).isEqualTo(p1Id);
        assertThat(reloaded.getExpectedActiveVideoPackageVersion()).isEqualTo(p1.persistenceVersion());
        assertThat(reloaded.effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(reloaded.getEffectiveSegmentDurationSeconds()).isEqualTo(8);
        assertThat(reloaded.getEffectiveX264Preset()).isEqualTo("slow");
        assertThat(reloaded.getRequestIdempotencyKey()).isEqualTo("caseB-add-1080");
        HlsIncrementalJobIntent parsedIntent = HlsIncrementalJobIntent.parseStrict(reloaded.getIncrementalIntentJson());
        assertThat(parsedIntent.missingEncodeTiers()).containsExactly("1080p");
        assertThat(parsedIntent.expectedReusableRenditionIds()).containsEntry("2160p", r4k.getId());

        // 4. Idempotent replay with same key returns same job without creating a duplicate
        IncrementalJobRequestResultDTO replayed = contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion(), List.of("1080p"), "caseB-add-1080")
        );
        assertThat(replayed.outcome()).isEqualTo(IncrementalRequestOutcome.REPLAYED_BY_IDEMPOTENCY_KEY);
        assertThat(replayed.jobId()).isEqualTo(enqueued.jobId());

        // 5. Conflicting active job request (+720p) rejected with MediaPackagingModeConflictException
        assertThatThrownBy(() -> contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion(), List.of("720p"), "caseB-conflict-720")
        )).isInstanceOf(MediaPackagingModeConflictException.class);

        // 6. Claim lease with worker-1, advance clock past expiry, reclaim with worker-2 -> verify intent & fencing survive reclaim!
        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "worker-caseB-1", Duration.ofMinutes(5),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease1.jobId()).isEqualTo(enqueued.jobId());
        assertThat(lease1.leaseGeneration()).isEqualTo(1L);
        assertThat(lease1.jobIntent()).isEqualTo(HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS);
        assertThat(lease1.expectedActiveVideoPackageId()).isEqualTo(p1Id);
        assertThat(lease1.incrementalIntentJson()).isEqualTo(reloaded.getIncrementalIntentJson());

        // Expire lease1 and reclaim on worker-2
        TEST_CLOCK.set(T0.plus(Duration.ofMinutes(6)));
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "worker-caseB-2", Duration.ofMinutes(5),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.jobId()).isEqualTo(enqueued.jobId());
        assertThat(lease2.leaseGeneration()).isEqualTo(2L);
        assertThat(lease2.attemptNumber()).isEqualTo(2);
        assertThat(lease2.jobIntent()).isEqualTo(HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS);
        assertThat(lease2.expectedActiveVideoPackageId()).isEqualTo(p1Id);
        assertThat(lease2.expectedActiveVideoPackageVersion()).isEqualTo(p1.persistenceVersion());
        assertThat(lease2.incrementalIntentJson()).isEqualTo(reloaded.getIncrementalIntentJson());

        // Verify V115 decoupling: claimNext MUST NOT insert legacy media_video_hls_packages tracking rows!
        assertThat(lease1.packageId()).isNull();
        assertThat(lease2.packageId()).isNull();
        Integer legacyTrackingRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_video_hls_packages WHERE asset_id = ?",
                Integer.class,
                videoAssetId.toString()
        );
        assertThat(legacyTrackingRows).isZero();

        // Cancel active job cleanly so it does not linger in claimable queue for later cases
        assertThat(contractService.cancelActiveIncrementalJob(videoAssetId, enqueued.jobId(), "caseB complete")).isTrue();
        assertThat(jobAdapter.findById(enqueued.jobId()).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);

        System.out.println("OPT04B_CASE_B_INCREMENTAL_JOB_PERSISTENCE_RECLAIM: PASS (intent/fencing/idempotency/reclaim verified on MySQL)");
    }

    // =========================================================================
    // CASE C — Real Atomic Incremental Activation (P1 -> P2, R4K Reuse, Audio Rebind + History)
    // =========================================================================

    @Test
    @Order(3)
    @DisplayName("CASE C: Real atomic incremental activation (P1->SUPERSEDED/ROLLBACK_RETAINED, P2->READY/ACTIVE, R4K reused not duplicated, audio rebound + history, job SUCCEEDED)")
    void caseCRealAtomicIncrementalActivation() {
        ActivationFixture f = createActivationFixture("opt04b-caseC", true);

        ActivationResult result = publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                f.videoAssetId, f.jobId, f.attemptPackageId, "worker-caseC", f.leaseGeneration,
                f.videoVerId, 1, f.p1Id, f.p1Version, f.p2Id, f.p2ReadyState,
                List.of(new RenditionAttachmentSpec(f.r4k.getId(), 0), new RenditionAttachmentSpec(f.r1080.getId(), 1)),
                Map.of(f.r4k.getId(), f.r4kReceipt), f.reservationToken, Set.of(f.audioAssetId), true, List.of()
        );

        assertThat(result.activeVideoPackage().id()).isEqualTo(f.p2Id);
        assertThat(result.activeVideoPackage().status()).isEqualTo("READY");
        assertThat(result.supersededVideoPackageId()).isEqualTo(f.p1Id);
        assertThat(result.reboundAudioPackageCount()).isEqualTo(1);
        assertThat(result.completedJobOrNull()).isNotNull();
        assertThat(result.completedJobOrNull().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        // Verify committed state in a brand-new read transaction!
        inFreshTransaction(() -> {
            TrackPackageRecord p1Post = trackPackageAdapter.findById(f.p1Id).orElseThrow();
            TrackPackageRecord p2Post = trackPackageAdapter.findById(f.p2Id).orElseThrow();
            TrackPackageRecord a1Post = trackPackageAdapter.findById(f.a1Id).orElseThrow();

            assertThat(p1Post.status()).isEqualTo("SUPERSEDED");
            assertThat(p2Post.status()).isEqualTo("READY");
            assertThat(p2Post.effectiveStorageLayout()).isEqualTo(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
            assertThat(a1Post.targetVideoPackageId()).isEqualTo(f.p2Id);

            // Exactly one READY VIDEO_ONLY package exists
            Integer readyVideoCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'VIDEO_ONLY' AND status = 'READY'",
                    Integer.class, f.videoAssetId.toString()
            );
            assertThat(readyVideoCount).isEqualTo(1);

            // R4K rendition row was REUSED (not duplicated): total renditions == 2 (R4K + R1080)
            Integer renditionRowCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_video_renditions WHERE asset_id = ?",
                    Integer.class, f.videoAssetId.toString()
            );
            assertThat(renditionRowCount).isEqualTo(2);

            // Reference roles transitioned atomically: P1 -> ROLLBACK_RETAINED (R4K), P2 -> ACTIVE_PACKAGE (R4K, R1080)
            List<MediaHlsPackageRenditionRef> p1Refs = renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p1Id);
            assertThat(p1Refs).hasSize(1);
            assertThat(p1Refs.get(0).renditionId()).isEqualTo(f.r4k.getId());
            assertThat(p1Refs.get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.ROLLBACK_RETAINED);
            assertThat(p1Refs.get(0).reservationToken()).isNull();

            List<MediaHlsPackageRenditionRef> p2Refs = renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p2Id);
            assertThat(p2Refs).hasSize(2);
            assertThat(p2Refs.get(0).renditionId()).isEqualTo(f.r4k.getId());
            assertThat(p2Refs.get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE);
            assertThat(p2Refs.get(0).reservationToken()).isNull();
            assertThat(p2Refs.get(1).renditionId()).isEqualTo(f.r1080.getId());
            assertThat(p2Refs.get(1).refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE);
            assertThat(p2Refs.get(1).reservationToken()).isNull();

            // Binding history persisted atomically
            List<AudioBindingHistoryRecord> history = trackPackageAdapter.findAudioBindingHistoryByToVideoPackageId(f.p2Id);
            assertThat(history).hasSize(1);
            assertThat(history.get(0).audioPackageId()).isEqualTo(f.a1Id);
            assertThat(history.get(0).fromVideoPackageId()).isEqualTo(f.p1Id);
            assertThat(history.get(0).toVideoPackageId()).isEqualTo(f.p2Id);
            assertThat(history.get(0).transitionType()).isEqualTo("INCREMENTAL_ACTIVATION");
            assertThat(history.get(0).jobId()).isEqualTo(f.jobId);

            // Job SUCCEEDED and ZERO legacy media_video_hls_packages tracking rows created under V115
            assertThat(jobAdapter.findById(f.jobId).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(f.attemptPackageId).isNull();
            Integer legacyTrackingRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_video_hls_packages WHERE asset_id = ?",
                    Integer.class, f.videoAssetId.toString()
            );
            assertThat(legacyTrackingRows).isZero();
        });

        System.out.println("OPT04B_CASE_C_ATOMIC_ACTIVATION: PASS (P1->SUPERSEDED/ROLLBACK_RETAINED, P2->READY/ACTIVE, R4K reused, A1 rebound + history, job SUCCEEDED)");
    }

    // =========================================================================
    // CASE D — Forced Rollback After Real Production DML (Both Mid-UseCase & Full-Cutover Enclosing TX)
    // =========================================================================

    @Test
    @Order(4)
    @DisplayName("CASE D: Forced rollback after real production DML leaves P1 READY, P2 PROCESSING, audio bound to P1, zero partial history, job LEASED")
    void caseDForcedRollbackAfterRealProductionDml() {
        // ---- Sub-case D1: Full 6-step production DML flushed inside enclosing REQUIRED TX, then deterministic throw ----
        ActivationFixture f1 = createActivationFixture("opt04b-caseD1", true);

        TransactionTemplate requiredTx = new TransactionTemplate(transactionManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        assertThatThrownBy(() -> requiredTx.executeWithoutResult(status -> {
            // Invoke actual production use case (joins enclosing TX via Propagation.REQUIRED — NO REQUIRES_NEW splits!)
            ActivationResult inTxResult = publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                    f1.videoAssetId, f1.jobId, f1.attemptPackageId, "worker-caseD1", f1.leaseGeneration,
                    f1.videoVerId, 1, f1.p1Id, f1.p1Version, f1.p2Id, f1.p2ReadyState,
                    List.of(new RenditionAttachmentSpec(f1.r4k.getId(), 0), new RenditionAttachmentSpec(f1.r1080.getId(), 1)),
                    Map.of(f1.r4k.getId(), f1.r4kReceipt), f1.reservationToken, Set.of(f1.audioAssetId), true, List.of()
            );
            assertThat(inTxResult.activeVideoPackage().status()).isEqualTo("READY");

            // Prove real DML actually flushed to MySQL inside this uncommitted transaction!
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, f1.p1Id.toString()))
                    .isEqualTo("SUPERSEDED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, f1.p2Id.toString()))
                    .isEqualTo("READY");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT target_video_package_id FROM media_hls_track_packages WHERE id = ?", String.class, f1.a1Id.toString()))
                    .isEqualTo(f1.p2Id.toString());
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_audio_binding_history WHERE to_video_package_id = ?", Integer.class, f1.p2Id.toString()))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM media_video_packaging_jobs WHERE id = ?", String.class, f1.jobId.toString()))
                    .isEqualTo("SUCCEEDED");

            // Inject deterministic post-DML failure forcing full MySQL transaction rollback!
            throw new IllegalStateException("Deterministic post-DML failure injected to verify atomic rollback.");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("Deterministic post-DML failure");

        // Verify in a brand-new transaction that ZERO partial DML survived!
        assertFullPreActivationStateIntact(f1);

        // ---- Sub-case D2: Production-internal mid-cutover failure with NO outer transaction ----
        // Mutate P1's ref role directly to ROLLBACK_RETAINED so Step A (INSERT R1080 ref on P2) and
        // Step B1 (UPDATE P1 status='SUPERSEDED') BOTH flush real DML to MySQL, then Step B2
        // (transitionPackageReferenceRole P1 ACTIVE_PACKAGE -> ROLLBACK_RETAINED) throws inside
        // CompleteVerifiedIncrementalHlsPublicationUseCase's own @Transactional boundary!
        ActivationFixture f2 = createActivationFixture("opt04b-caseD2", true);
        jdbcTemplate.update(
                "UPDATE media_hls_package_rendition_refs SET ref_role = 'ROLLBACK_RETAINED' WHERE package_id = ?",
                f2.p1Id.toString()
        );

        assertThatThrownBy(() -> publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                f2.videoAssetId, f2.jobId, f2.attemptPackageId, "worker-caseD2", f2.leaseGeneration,
                f2.videoVerId, 1, f2.p1Id, f2.p1Version, f2.p2Id, f2.p2ReadyState,
                List.of(new RenditionAttachmentSpec(f2.r4k.getId(), 0), new RenditionAttachmentSpec(f2.r1080.getId(), 1)),
                Map.of(f2.r4k.getId(), f2.r4kReceipt), f2.reservationToken, Set.of(f2.audioAssetId), true, List.of()
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has role ROLLBACK_RETAINED, expected ACTIVE_PACKAGE");

        // Fresh transaction MUST prove Step A INSERT and Step B1 UPDATE were completely rolled back by @Transactional!
        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(f2.p1Id).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(f2.p2Id).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(trackPackageAdapter.findById(f2.a1Id).orElseThrow().targetVideoPackageId()).isEqualTo(f2.p1Id);
            List<MediaHlsPackageRenditionRef> p2Refs = renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f2.p2Id);
            assertThat(p2Refs).hasSize(1);
            assertThat(p2Refs.get(0).renditionId()).isEqualTo(f2.r4k.getId());
            assertThat(p2Refs.get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);
            assertThat(trackPackageAdapter.findAudioBindingHistoryByToVideoPackageId(f2.p2Id)).isEmpty();
            assertThat(jobAdapter.findById(f2.jobId).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        });

        // Clean up active jobs from D1 & D2
        contractService.cancelActiveIncrementalJob(f1.videoAssetId, f1.jobId, "caseD1 cleanup");
        contractService.cancelActiveIncrementalJob(f2.videoAssetId, f2.jobId, "caseD2 cleanup");

        System.out.println("OPT04B_CASE_D_FORCED_ROLLBACK_POST_DML: PASS (D1 full-6-step rollback + D2 mid-usecase @Transactional rollback verified in fresh TX)");
    }

    // =========================================================================
    // CASE E — InnoDB Concurrency, REPEATABLE READ Stale Snapshot, Hibernate L1 Flush/Reload,
    //          Concurrent Activation/Requests, Audio Lock-Set Discovery Retry, Opposite-Order Locking
    // =========================================================================

    @Test
    @Order(5)
    @DisplayName("CASE E: InnoDB REPEATABLE READ stale snapshot, Hibernate L1 pending-change flush/reload, concurrent activation, audio dependency lock-set retry, attach-vs-delete & opposite-order locking")
    void caseEInnodbConcurrencyHibernateL1AndBoundedRetry() throws Exception {
        TransactionTemplate outerRrTx = new TransactionTemplate(transactionManager);
        outerRrTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        outerRrTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        TransactionTemplate requiresNewTx = new TransactionTemplate(transactionManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requiresNewTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        // ---- E1: REPEATABLE READ stale snapshot + Hibernate L1 @Version eviction on track packages ----
        UUID e1Asset = UUID.randomUUID();
        UUID e1Ver = UUID.randomUUID();
        seedAssetVersion(e1Asset, e1Ver, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseE1");
        MediaHlsVideoRendition e1R4k = saveVerifiedRendition(e1Asset, e1Ver, "2160p", 1_700_000_000L);
        UUID e1P1 = insertSharedVideoTrackPackage(e1Asset, e1Ver, "READY", List.of(e1R4k), 512L);

        outerRrTx.executeWithoutResult(status -> {
            assertThat(jdbcTemplate.queryForObject("SELECT @@transaction_isolation", String.class))
                    .isEqualTo("REPEATABLE-READ");

            // Load P1 into Hibernate L1 + establish snapshot S0 (status=READY, persistenceVersion=0)
            TrackPackageRecord snapP1 = trackPackageAdapter.findById(e1P1).orElseThrow();
            assertThat(snapP1.status()).isEqualTo("READY");
            assertThat(snapP1.persistenceVersion()).isEqualTo(0L);

            // Concurrent TX supersedes P1 (bumps persistence_version -> 1) and commits!
            requiresNewTx.executeWithoutResult(s2 -> trackPackageAdapter.markSupersededWithoutRemoteDelete(
                    e1P1, T0.plusSeconds(5), T0.plus(Duration.ofDays(7))
            ));

            // Non-locking snapshot read still sees stale READY!
            assertThat(trackPackageAdapter.findReadyPackage(
                    e1Asset, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
            )).isPresent();

            // Hardened FOR UPDATE current-read MUST flush/evict stale L1 and read committed SUPERSEDED (v=1)
            // without throwing ObjectOptimisticLockingFailureException!
            List<TrackPackageRecord> currentLocked = trackPackageAdapter.findByAssetIdForUpdateOrderByIdAsc(e1Asset);
            assertThat(currentLocked).hasSize(1);
            assertThat(currentLocked.get(0).status()).isEqualTo("SUPERSEDED");
            assertThat(currentLocked.get(0).persistenceVersion()).isEqualTo(1L);
            status.setRollbackOnly();
        });
        System.out.println("OPT04B_CASE_E1_REPEATABLE_READ_L1_TRACK_PACKAGE: PASS (stale snapshot=READY, FOR UPDATE saw SUPERSEDED v=1 with zero L1 version clash)");

        // ---- E2: Real Hibernate L1 pending-change flush & reload (commit preserves; rollback discards) ----
        UUID e2Asset = UUID.randomUUID();
        UUID e2Ver = UUID.randomUUID();
        seedAssetVersion(e2Asset, e2Ver, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseE2");
        MediaHlsVideoRendition e2R4k = saveVerifiedRendition(e2Asset, e2Ver, "2160p", 1_700_000_000L);
        UUID e2P1 = insertSharedVideoTrackPackage(e2Asset, e2Ver, "PROCESSING", List.of(e2R4k), 512L);

        // E2a: Mutate managed Hibernate entity WITHOUT explicit saveAndFlush, trigger adapter FOR UPDATE reload -> commit MUST preserve mutation!
        requiresNewTx.executeWithoutResult(status -> {
            MediaHlsTrackPackageJpaEntity managed = trackPackageJpaRepository.findById(e2P1.toString()).orElseThrow();
            managed.setFailureReason("pending-unflushed-l1-mutation-commit");
            // Trigger L1 eviction + FOR UPDATE on BOTH renditionAdapter and trackPackageAdapter
            assertThat(renditionAdapter.findByIdForUpdate(e2R4k.getId())).isPresent();
            List<TrackPackageRecord> locked = trackPackageAdapter.findByAssetIdForUpdateOrderByIdAsc(e2Asset);
            assertThat(locked).hasSize(1);
        });
        String persistedReason = jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM media_hls_track_packages WHERE id = ?", String.class, e2P1.toString());
        assertThat(persistedReason).isEqualTo("pending-unflushed-l1-mutation-commit");

        // E2b: Same pending mutation followed by forced rollback MUST NOT survive!
        requiresNewTx.executeWithoutResult(status -> {
            MediaHlsTrackPackageJpaEntity managed = trackPackageJpaRepository.findById(e2P1.toString()).orElseThrow();
            managed.setFailureReason("pending-unflushed-l1-mutation-ROLLBACK");
            assertThat(renditionAdapter.findByIdForUpdate(e2R4k.getId())).isPresent();
            assertThat(trackPackageAdapter.findByAssetIdForUpdateOrderByIdAsc(e2Asset)).hasSize(1);
            status.setRollbackOnly();
        });
        String afterRollbackReason = jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM media_hls_track_packages WHERE id = ?", String.class, e2P1.toString());
        assertThat(afterRollbackReason).isEqualTo("pending-unflushed-l1-mutation-commit");
        System.out.println("OPT04B_CASE_E2_HIBERNATE_L1_PENDING_CHANGE_FLUSH: PASS (unflushed mutation preserved on commit, cleanly rolled back on abort)");

        // ---- E3: Concurrent audio dependency discovery (AudioDependencyLockSetChangedException + executeWithBoundedLockRetry) ----
        ActivationFixture fAudioRetry = createActivationFixture("opt04b-caseE3-aud", true);
        Set<UUID> discoveredAudioAssets = new LinkedHashSet<>(); // Intentionally EMPTY to simulate concurrent audio commit!
        AtomicInteger activationAttempts = new AtomicInteger();

        ActivationResult retryResult = CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(
                CompleteVerifiedIncrementalHlsPublicationUseCase.DEFAULT_MAX_DEADLOCK_RETRIES,
                () -> {
                    activationAttempts.incrementAndGet();
                    try {
                        return publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                                fAudioRetry.videoAssetId, fAudioRetry.jobId, fAudioRetry.attemptPackageId,
                                fAudioRetry.workerId, fAudioRetry.leaseGeneration, fAudioRetry.videoVerId, 1,
                                fAudioRetry.p1Id, fAudioRetry.p1Version, fAudioRetry.p2Id, fAudioRetry.p2ReadyState,
                                List.of(new RenditionAttachmentSpec(fAudioRetry.r4k.getId(), 0),
                                        new RenditionAttachmentSpec(fAudioRetry.r1080.getId(), 1)),
                                Map.of(fAudioRetry.r4k.getId(), fAudioRetry.r4kReceipt),
                                fAudioRetry.reservationToken, discoveredAudioAssets, true, List.of()
                        );
                    } catch (AudioDependencyLockSetChangedException missingAudio) {
                        discoveredAudioAssets.addAll(missingAudio.missingAudioAssetIds());
                        throw missingAudio;
                    }
                }
        );
        assertThat(activationAttempts.get()).isEqualTo(2);
        assertThat(discoveredAudioAssets).containsExactly(fAudioRetry.audioAssetId);
        assertThat(retryResult.reboundAudioPackageCount()).isEqualTo(1);
        assertThat(trackPackageAdapter.findById(fAudioRetry.a1Id).orElseThrow().targetVideoPackageId())
                .isEqualTo(fAudioRetry.p2Id);
        System.out.println("OPT04B_CASE_E3_CONCURRENT_AUDIO_LOCKSET_RETRY: PASS (attempt 1 threw AudioDependencyLockSetChangedException, attempt 2 locked T1 audio+video ASC and committed)");

        // ---- E4: Real multi-threaded concurrent incremental admission & activation races ----
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // E4a: 2 concurrent threads racing requestAddMissingRenditions (+1080p vs +720p) on same active P1
            UUID raceAdmAsset = UUID.randomUUID();
            UUID raceAdmVer = UUID.randomUUID();
            seedAssetVersion(raceAdmAsset, raceAdmVer, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseE4a");
            MediaHlsVideoRendition raceR4k = saveVerifiedRendition(raceAdmAsset, raceAdmVer, "2160p", 1_700_000_000L);
            UUID raceP1 = insertSharedVideoTrackPackage(raceAdmAsset, raceAdmVer, "READY", List.of(raceR4k), 512L);
            ownershipService.attachVerifiedRenditionsToPackage(
                    raceAdmAsset, raceP1, List.of(new RenditionAttachmentSpec(raceR4k.getId(), 0)),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
            );
            long raceP1Ver = trackPackageAdapter.findById(raceP1).orElseThrow().persistenceVersion();

            CyclicBarrier admBarrier = new CyclicBarrier(2);
            Future<UUID> adm1 = pool.submit(() -> {
                admBarrier.await(5, TimeUnit.SECONDS);
                try {
                    return contractService.requestAddMissingRenditions(
                            new AddMissingRenditionsRequest(raceAdmAsset, raceP1, raceP1Ver, List.of("1080p"), "race-adm-1080")
                    ).jobId();
                } catch (MediaPackagingModeConflictException | DataIntegrityViolationException | CannotAcquireLockException expected) {
                    return null;
                }
            });
            Future<UUID> adm2 = pool.submit(() -> {
                admBarrier.await(5, TimeUnit.SECONDS);
                try {
                    return contractService.requestAddMissingRenditions(
                            new AddMissingRenditionsRequest(raceAdmAsset, raceP1, raceP1Ver, List.of("720p"), "race-adm-720")
                    ).jobId();
                } catch (MediaPackagingModeConflictException | DataIntegrityViolationException | CannotAcquireLockException expected) {
                    return null;
                }
            });
            UUID winAdm1 = adm1.get(30, TimeUnit.SECONDS);
            UUID winAdm2 = adm2.get(30, TimeUnit.SECONDS);
            assertThat((winAdm1 != null) ^ (winAdm2 != null)).isTrue();
            UUID winningJobId = winAdm1 != null ? winAdm1 : winAdm2;
            Integer activeJobsCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_video_packaging_jobs WHERE source_version_id = ? AND status IN ('PENDING','LEASED')",
                    Integer.class, raceAdmVer.toString());
            assertThat(activeJobsCount).isEqualTo(1);
            contractService.cancelActiveIncrementalJob(raceAdmAsset, winningJobId, "race cleanup");

            // E4b: 2 concurrent threads racing activation on the same fixture -> exactly 1 succeeds, 1 rejected, 1 READY package, 0 torn states
            ActivationFixture fRace = createActivationFixture("opt04b-caseE4b", true);
            CyclicBarrier actBarrier = new CyclicBarrier(2);
            Future<Boolean> act1 = pool.submit(() -> runCompetingActivation(actBarrier, fRace, fRace.workerId));
            Future<Boolean> act2 = pool.submit(() -> runCompetingActivation(actBarrier, fRace, fRace.workerId));
            boolean w1 = act1.get(30, TimeUnit.SECONDS);
            boolean w2 = act2.get(30, TimeUnit.SECONDS);
            assertThat(w1 ^ w2).isTrue();
            Integer readyAfterRace = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'VIDEO_ONLY' AND status = 'READY'",
                    Integer.class, fRace.videoAssetId.toString());
            assertThat(readyAfterRace).isEqualTo(1);
            assertThat(trackPackageAdapter.findAudioBindingHistoryByToVideoPackageId(fRace.p2Id)).hasSize(1);

            // E4c: Attach vs deletion reservation race + opposite-order multi-rendition locking (zero deadlocks, zero torn states)
            UUID cAsset = UUID.randomUUID();
            UUID cVer = UUID.randomUUID();
            seedAssetVersion(cAsset, cVer, "VIDEO", "PUBLIC", SOURCE_SHA, "opt04b-caseE4c");
            MediaHlsVideoRendition cR4k = saveVerifiedRendition(cAsset, cVer, "2160p", 1_700_000_000L);
            MediaHlsVideoRendition cR1080 = saveVerifiedRendition(cAsset, cVer, "1080p", 700_000_000L);
            UUID cPkg1 = insertSharedVideoTrackPackage(cAsset, cVer, "READY", List.of(cR4k, cR1080), 512L);
            UUID cPkg2 = insertSharedVideoTrackPackage(cAsset, cVer, "SUPERSEDED", List.of(cR4k, cR1080), 512L);

            CyclicBarrier oppBarrier = new CyclicBarrier(2);
            Future<Integer> opp1 = pool.submit(() -> {
                oppBarrier.await(5, TimeUnit.SECONDS);
                return ownershipService.attachVerifiedRenditionsToPackage(
                        cAsset, cPkg1,
                        List.of(new RenditionAttachmentSpec(cR4k.getId(), 0), new RenditionAttachmentSpec(cR1080.getId(), 1)),
                        HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
                ).size();
            });
            Future<Integer> opp2 = pool.submit(() -> {
                oppBarrier.await(5, TimeUnit.SECONDS);
                return ownershipService.attachVerifiedRenditionsToPackage(
                        cAsset, cPkg2,
                        List.of(new RenditionAttachmentSpec(cR1080.getId(), 1), new RenditionAttachmentSpec(cR4k.getId(), 0)),
                        HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
                ).size();
            });
            assertThat(opp1.get(30, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(opp2.get(30, TimeUnit.SECONDS)).isEqualTo(2);

            // Attach vs deletion reservation race on an unreferenced 720p rendition
            MediaHlsVideoRendition cR720 = saveVerifiedRendition(cAsset, cVer, "720p", 350_000_000L);
            UUID cPkg3 = insertSharedVideoTrackPackage(cAsset, cVer, "PROCESSING", List.of(cR720), 256L);
            CyclicBarrier delBarrier = new CyclicBarrier(2);
            Future<Boolean> fAtt = pool.submit(() -> {
                delBarrier.await(5, TimeUnit.SECONDS);
                try {
                    ownershipService.attachVerifiedRenditionsToPackage(
                            cAsset, cPkg3, List.of(new RenditionAttachmentSpec(cR720.getId(), 0)),
                            HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "tok-race-720"
                    );
                    return true;
                } catch (IllegalStateException | CannotAcquireLockException expected) {
                    return false;
                }
            });
            Future<Boolean> fDel = pool.submit(() -> {
                delBarrier.await(5, TimeUnit.SECONDS);
                try {
                    ownershipService.reserveUnreferencedRenditionForDeletion(
                            cAsset, cR720.getId(), "fence-race-720", Duration.ofMinutes(10)
                    );
                    return true;
                } catch (IllegalStateException | CannotAcquireLockException expected) {
                    return false;
                }
            });
            boolean attWon = fAtt.get(30, TimeUnit.SECONDS);
            boolean delWon = fDel.get(30, TimeUnit.SECONDS);
            assertThat(attWon ^ delWon).isTrue();
            MediaHlsVideoRendition post720 = renditionAdapter.findById(cR720.getId()).orElseThrow();
            long post720Refs = renditionAdapter.countRefsByRenditionId(cR720.getId());
            if (attWon) {
                assertThat(post720.getStatus()).isEqualTo(HlsVideoRenditionStatus.VERIFIED_AVAILABLE);
                assertThat(post720Refs).isEqualTo(1L);
            } else {
                assertThat(post720.getStatus()).isEqualTo(HlsVideoRenditionStatus.DELETION_RESERVED);
                assertThat(post720Refs).isEqualTo(0L);
            }
            System.out.println("OPT04B_CASE_E4_CONCURRENT_RACES: PASS (admission=1/2, activation=1/2, oppositeOrder=2/2 deadlocks=0, attachVsDelete=mutuallyExclusive tornStates=0)");
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // CASE F — Protected O(1) Rollback (P2 -> P1), Zero PUT/COPY/DELETE, Missing-Object & Active-Job Rejection
    // =========================================================================

    @Test
    @Order(6)
    @DisplayName("CASE F: Real protected O(1) rollback P2->P1, audio restored + history, zero PUT/COPY/DELETE, missing-object & active-job rejection")
    void caseFProtectedRollbackAndFailClosedRejections() {
        ActivationFixture f = createActivationFixture("opt04b-caseF", true);

        // First commit P1 -> P2 cleanly so P1 is SUPERSEDED with ROLLBACK_RETAINED ref on R4K and A1 points to P2
        publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                f.videoAssetId, f.jobId, f.attemptPackageId, "worker-caseF", f.leaseGeneration,
                f.videoVerId, 1, f.p1Id, f.p1Version, f.p2Id, f.p2ReadyState,
                List.of(new RenditionAttachmentSpec(f.r4k.getId(), 0), new RenditionAttachmentSpec(f.r1080.getId(), 1)),
                Map.of(f.r4k.getId(), f.r4kReceipt), f.reservationToken, Set.of(f.audioAssetId), true, List.of()
        );

        // Seed P1's master.m3u8 and R4K's objects in isolated fake storage
        TrackPackageRecord p1Sup = trackPackageAdapter.findById(f.p1Id).orElseThrow();
        byte[] p1MasterBytes = "#EXTM3U\n#EXT-X-VERSION:7\n".getBytes(StandardCharsets.UTF_8);
        fakeStorage.seedObject(p1Sup.entryManifestKey(), p1MasterBytes);
        jdbcTemplate.update(
                "UPDATE media_hls_track_packages SET entry_manifest_sha256 = ? WHERE id = ?",
                sha256(p1MasterBytes).value(), f.p1Id.toString()
        );
        fakeStorage.seedRenditionObjects(f.r4k, f.r4k.parsedAuthoritativeInventory().orElseThrow());

        // 1. Missing-object rollback rejection: delete R4K segment -> rollback MUST fail closed, P2 remains READY!
        String r4kSeg1Key = f.r4k.getRenditionPrefix().value() + "seg_00001.m4s";
        fakeStorage.removeObject(r4kSeg1Key);
        assertThatThrownBy(() -> rollbackUseCase.execute(f.videoAssetId, f.p1Id, f.p2Id))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("failed remote verification");
        assertThat(trackPackageAdapter.findById(f.p2Id).orElseThrow().status()).isEqualTo("READY");
        assertThat(trackPackageAdapter.findById(f.a1Id).orElseThrow().targetVideoPackageId()).isEqualTo(f.p2Id);

        // Restore R4K segment, remove P1 master.m3u8 -> rollback MUST also fail closed!
        fakeStorage.seedRenditionObjects(f.r4k, f.r4k.parsedAuthoritativeInventory().orElseThrow());
        fakeStorage.removeObject(p1Sup.entryManifestKey());
        assertThatThrownBy(() -> rollbackUseCase.execute(f.videoAssetId, f.p1Id, f.p2Id))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("master.m3u8 is missing");
        assertThat(trackPackageAdapter.findById(f.p2Id).orElseThrow().status()).isEqualTo("READY");

        // Restore P1 master.m3u8; enqueue an active PENDING job (+720p) -> rollback MUST be rejected while job active!
        fakeStorage.seedObject(p1Sup.entryManifestKey(), p1MasterBytes);
        TrackPackageRecord p2Ready = trackPackageAdapter.findById(f.p2Id).orElseThrow();
        IncrementalJobRequestResultDTO activeAdd720 = contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(f.videoAssetId, f.p2Id, p2Ready.persistenceVersion(), List.of("720p"), "caseF-active-job")
        );
        assertThat(activeAdd720.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);
        assertThatThrownBy(() -> rollbackUseCase.execute(f.videoAssetId, f.p1Id, f.p2Id))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active packaging job");
        assertThat(trackPackageAdapter.findById(f.p2Id).orElseThrow().status()).isEqualTo("READY");

        // Cancel the active job, reset fake storage counters, and execute REAL protected O(1) rollback P2 -> P1!
        assertThat(contractService.cancelActiveIncrementalJob(f.videoAssetId, activeAdd720.jobId(), "allow rollback")).isTrue();
        fakeStorage.resetCounters();

        RollbackResult rb = rollbackUseCase.execute(f.videoAssetId, f.p1Id, f.p2Id);
        assertThat(rb.restoredActiveVideoPackage().id()).isEqualTo(f.p1Id);
        assertThat(rb.restoredActiveVideoPackage().status()).isEqualTo("READY");
        assertThat(rb.supersededPreviousActivePackageId()).isEqualTo(f.p2Id);
        assertThat(rb.restoredAudioBindingCount()).isEqualTo(1);

        // Zero write/copy/delete storage operations during rollback!
        assertThat(fakeStorage.putCount()).isZero();
        assertThat(fakeStorage.copyCount()).isZero();
        assertThat(fakeStorage.deleteCount()).isZero();
        assertThat(rb.remoteVerificationListRequests()).isEqualTo(1);
        assertThat(rb.remoteVerificationGetRequests()).isEqualTo(3); // master.m3u8 + playlist.m3u8 + init.mp4

        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(f.p1Id).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(f.p2Id).orElseThrow().status()).isEqualTo("SUPERSEDED");
            assertThat(trackPackageAdapter.findById(f.a1Id).orElseThrow().targetVideoPackageId()).isEqualTo(f.p1Id);

            // P1 refs restored to ACTIVE_PACKAGE; P2 refs retained as ROLLBACK_RETAINED
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p1Id))
                    .hasSize(1)
                    .allSatisfy(r -> assertThat(r.refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE));
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p2Id))
                    .hasSize(2)
                    .allSatisfy(r -> assertThat(r.refRole()).isEqualTo(HlsPackageRenditionRefRole.ROLLBACK_RETAINED));

            // Binding history contains BOTH INCREMENTAL_ACTIVATION (P1->P2) and ROLLBACK_RESTORE (P2->P1)
            List<AudioBindingHistoryRecord> rollbackHist = trackPackageAdapter.findAudioBindingHistoryByToVideoPackageId(f.p1Id);
            assertThat(rollbackHist).hasSize(1);
            assertThat(rollbackHist.get(0).fromVideoPackageId()).isEqualTo(f.p2Id);
            assertThat(rollbackHist.get(0).toVideoPackageId()).isEqualTo(f.p1Id);
            assertThat(rollbackHist.get(0).transitionType()).isEqualTo("ROLLBACK_RESTORE");
            assertThat(rollbackHist.get(0).jobId()).isNull();
        });

        System.out.println("OPT04B_CASE_F_PROTECTED_ROLLBACK: PASS (P2->P1 restored, A1 rebound + ROLLBACK_RESTORE history, PUT=0 COPY=0 DELETE=0, missing-object & active-job rejected)");
    }

    // =========================================================================
    // CASE G — Playback Hot-Path SQL Isolation, Legacy Preservation, Bounded Accounting, MySQL EXPLAIN Plans
    // =========================================================================

    @Test
    @Order(7)
    @DisplayName("CASE G: Multi-prefix playback + private audio auth, zero new hot-path SQL, legacy compatibility, bounded accounting, and real MySQL EXPLAIN plans")
    void caseGPlaybackHotPathIsolationAccountingAndExplainPlans() {
        ActivationFixture f = createActivationFixture("opt04b-caseG", true);
        publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                f.videoAssetId, f.jobId, f.attemptPackageId, "worker-caseG", f.leaseGeneration,
                f.videoVerId, 1, f.p1Id, f.p1Version, f.p2Id, f.p2ReadyState,
                List.of(new RenditionAttachmentSpec(f.r4k.getId(), 0), new RenditionAttachmentSpec(f.r1080.getId(), 1)),
                Map.of(f.r4k.getId(), f.r4kReceipt), f.reservationToken, Set.of(f.audioAssetId), true, List.of()
        );

        // Seed acknowledged revocation outbox epochs for private audio track + entry
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        seedAcknowledgedRevocationScope("track:" + trackId, "TRACK", 1L);
        seedAcknowledgedRevocationScope("entry:" + entryId, "ENTRY", 1L);

        // 1. Playback hot-path SQL capture for SHARED_IMMUTABLE_RENDITIONS multi-prefix P2 + rebound PRIVATE audio A1
        CAPTURED_SQL.clear();
        Optional<String> dynamicMasterOpt = playbackContractService.composeAuthorizedMasterPlaylist(
                new MasterPlaylistCompositionRequest(
                        entryId, f.videoAssetId, 1, UUID.randomUUID(),
                        List.of(new AudioTrackPlaybackInput(
                                trackId, f.audioAssetId, 1, "vi", "Tiếng Việt (VIP)", false, true, 1L
                        )),
                        T0
                )
        );
        List<String> playbackSql = List.copyOf(CAPTURED_SQL);
        assertThat(dynamicMasterOpt).isPresent();
        String masterM3u8 = dynamicMasterOpt.get();
        assertThat(masterM3u8).contains("https://cdn.kiemlai.test/" + f.r4k.getRenditionPrefix().value() + "playlist.m3u8");
        assertThat(masterM3u8).contains("https://cdn.kiemlai.test/" + f.r1080.getRenditionPrefix().value() + "playlist.m3u8");
        assertThat(masterM3u8).contains("https://hls-worker.kiemlai.test/t/");
        assertThat(masterM3u8).doesNotContain(trackPackageAdapter.findById(f.a1Id).orElseThrow().basePrefix());

        // Zero new playback hot-path tables/BLOBs!
        assertThat(playbackSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("media_hls_video_renditions"));
        assertThat(playbackSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("media_hls_package_rendition_refs"));
        assertThat(playbackSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("media_hls_audio_binding_history"));
        assertThat(playbackSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("artifacts_manifest_json"));
        assertThat(playbackSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("objects_manifest_json"));
        System.out.printf("OPT04B_CASE_G_PLAYBACK_HOT_PATH: sqlCount=%d newRenditionTableQueries=0 blobQueries=0 multiPrefix=VERIFIED privateAudioTokenized=VERIFIED%n",
                playbackSql.size());

        // 2. Verify retired Gen 2 EXCLUSIVE_PACKAGE_PREFIX playback fails closed (canonical Gen 3 only)
        UUID legacyAudioAsset = UUID.randomUUID();
        UUID legacyAudioVer = UUID.randomUUID();
        seedAssetVersion(legacyAudioAsset, legacyAudioVer, "AUDIO", "PUBLIC", AUDIO_SHA, "opt04b-caseG-legacy-aud");
        insertAudioTrackPackageRaw(legacyAudioAsset, legacyAudioVer, "PUBLIC_HLS", HIST_V113_PKG_ID, 21.64, 8, 1_500_000L);
        Optional<String> legacyMaster = playbackContractService.composeAuthorizedMasterPlaylist(
                new MasterPlaylistCompositionRequest(
                        UUID.randomUUID(), HIST_V113_ASSET_ID, 1, null,
                        List.of(new AudioTrackPlaybackInput(
                                UUID.randomUUID(), legacyAudioAsset, 1, "vi", "Tiếng Việt", true, false, 1L
                        )),
                        T0
                )
        );
        assertThat(legacyMaster).isEmpty();

        // 3. Real MySQL bounded storage accounting: unique bytes(R4K) + bytes(R1080) without double-counting R4K across P1 & P2
        CAPTURED_SQL.clear();
        AssetHlsStorageReport report = accountingService.summarizeForAsset(f.videoAssetId);
        List<String> accountingSql = List.copyOf(CAPTURED_SQL);
        assertThat(accountingSql).hasSize(5);
        assertThat(accountingSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("objects_manifest_json"));
        assertThat(report.verifiedUniqueRenditionBytes()).isEqualTo(1_700_000_000L + 700_000_000L);
        assertThat(report.logicalPackageReferencedBytes()).isEqualTo(1_700_000_000L + 1_700_000_000L + 700_000_000L);
        assertThat(report.deduplicatedSavedBytes()).isEqualTo(1_700_000_000L);
        assertThat(report.sharedRefVideoPackageManifestBytes()).isEqualTo(512L + 720L);
        assertThat(report.liveR2BillingVerified()).isFalse();
        assertThat(report.metadataBasis()).isEqualTo(HlsRenditionStorageAccountingService.METADATA_BASIS);

        // 4. Real MySQL EXPLAIN plans verifying V114 & playback indexes
        printAndAssertExplain("V114_AUD_BIND_HIST_BY_TO_PKG",
                "EXPLAIN SELECT * FROM media_hls_audio_binding_history WHERE to_video_package_id = ? ORDER BY transitioned_at ASC",
                f.p2Id.toString());
        printAndAssertExplain("V114_AUD_BIND_HIST_BY_AUDIO_PKG",
                "EXPLAIN SELECT * FROM media_hls_audio_binding_history WHERE audio_package_id = ? ORDER BY transitioned_at ASC",
                f.a1Id.toString());
        printAndAssertExplain("V114_JOB_IDEMPOTENCY_LOOKUP",
                "EXPLAIN SELECT * FROM media_video_packaging_jobs WHERE source_version_id = ? AND request_idempotency_key = ?",
                f.videoVerId.toString(), f.idempotencyKey);
        printAndAssertExplain("PLAYBACK_READY_TRACK_PKG",
                "EXPLAIN SELECT id, base_prefix, renditions_json, storage_layout FROM media_hls_track_packages WHERE asset_id = ? AND source_version_number = 1 AND package_mode = 'VIDEO_ONLY' AND storage_destination = 'PUBLIC_HLS' AND status = 'READY'",
                f.videoAssetId.toString());

        System.out.println("OPT04B_CASE_G_REGRESSION_ACCOUNTING_EXPLAIN: PASS (legacy preserved, unique=2.4GB dedupSaved=1.7GB, 5 bounded accounting SQL, 4 EXPLAIN plans verified)");
    }

    // =========================================================================
    // CASE H — FIX02 Real MySQL Staged Atomic Video + Audio Publication,
    //          Lease-Reclaim Candidate Adoption, Stale-Worker Fencing, & Rollback
    // =========================================================================

    @Test
    @Order(8)
    @DisplayName("CASE H (FIX02): Real MySQL staged atomic video+audio cutover, lease reclaim adoption, stale-worker fencing, forced post-DML rollback, and EXPLAIN verification")
    void caseHFix02StagedAtomicVideoAndAudioPublicationMySqlAcceptance() throws Exception {
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        seedAssetVersion(videoAssetId, videoVerId, "VIDEO", "PUBLIC", SOURCE_SHA, "fix02-caseH-vid");

        UUID audioAssetId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        seedAssetVersion(audioAssetId, audioVerId, "AUDIO", "PUBLIC", AUDIO_SHA, "fix02-caseH-aud");

        // 1. Seed historical legacy READY video + READY audio (6s segments)
        MediaHlsVideoRendition priorR4k = saveVerifiedRendition(videoAssetId, videoVerId, "2160p", 1_600_000_000L);
        UUID legacyVidPkgId = UUID.randomUUID();
        UUID legVidUuid = UUID.randomUUID();
        StorageKey legVidPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, legVidUuid, HlsStorageKeyFormat.V2
        );
        String priorRenditionsJson = buildSharedRenditionsJson(
                HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast", List.of(priorR4k)
        );
        trackPackageAdapter.saveNewReadyPackage(new TrackPackageRecord(
                legacyVidPkgId, videoAssetId, videoVerId, 1, legVidUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                legVidPfx.value(), legVidPfx.value() + "master.m3u8", "a".repeat(64), null, 6, 21.64,
                null, null, priorRenditionsJson,
                "{}", 900L, 12, "READY", T0.minusSeconds(3600), T0.minusSeconds(3600), T0.minusSeconds(3600),
                "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        ));
        ownershipService.attachVerifiedRenditionsToPackage(
                videoAssetId, legacyVidPkgId, List.of(new RenditionAttachmentSpec(priorR4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        TrackPackageRecord legacyVid = trackPackageAdapter.findById(legacyVidPkgId).orElseThrow();
        UUID legacyAudPkgId = insertAudioTrackPackageRaw(audioAssetId, audioVerId, "PUBLIC_HLS", legacyVidPkgId, 21.64, 6, 1_500_000L);

        // 2. Enqueue EXPLICIT_DELIVERY_RECOVERY job (4K-only, 8s, efficient-h264-v1) & claim lease g1
        String idempKey = "fix02-caseH-rec-" + UUID.randomUUID().toString().substring(0, 8);
        var recReq = contractService.requestExplicitDeliveryRecovery(
                new com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest(
                        videoAssetId,
                        videoVerId,
                        List.of("2160p"),
                        com.universe.media.domain.HlsEncodingProfile.EFFICIENT_H264_V1.id(),
                        idempKey
                )
        );
        assertThat(recReq.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "worker-fix02-1", Duration.ofMinutes(15),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease1.jobId()).isEqualTo(recReq.jobId());
        assertThat(lease1.leaseGeneration()).isEqualTo(1L);

        // 3. Stage verified 4K rendition + sealed PROCESSING VIDEO_ONLY candidate + staged PROCESSING AUDIO_ONLY candidate
        MediaHlsVideoRendition r4k = saveVerifiedRendition(videoAssetId, videoVerId, "2160p", 1_700_000_000L);
        fakeStorage.seedRenditionObjects(r4k, r4k.parsedAuthoritativeInventory().orElseThrow());
        ReceiptProductionResult r4kReceiptRes = remoteVerificationService.produceReceipt(r4k, false, () -> false);
        assertThat(r4kReceiptRes.isVerified()).isTrue();

        UUID candVidId = UUID.randomUUID();
        UUID candVidUuid = UUID.randomUUID();
        StorageKey candVidPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, candVidUuid, HlsStorageKeyFormat.V2
        );
        String tokG1 = "job:" + recReq.jobId() + ":g1";
        TrackPackageRecord candVidProcessing = new TrackPackageRecord(
                candVidId, videoAssetId, videoVerId, 1, candVidUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", candVidPfx.value(), candVidPfx.value() + "master.m3u8", null,
                null, 8, null, null, null, null, null, 0L, 0, "PROCESSING", T0, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                videoAssetId, recReq.jobId(), lease1.packageId(), "worker-fix02-1", 1L,
                videoVerId, 1, candVidProcessing, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)), tokG1, List.of()
        );
        TrackPackageRecord sealedVidState = new TrackPackageRecord(
                candVidId, videoAssetId, videoVerId, 1, candVidUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", candVidPfx.value(), candVidPfx.value() + "master.m3u8", "d".repeat(64),
                null, 8, 21.64, null, null,
                buildSharedRenditionsJson(HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow", List.of(r4k)),
                "{\"jobId\":\"" + recReq.jobId() + "\"}", 512L, 1 + r4k.getObjectCount(), "PROCESSING", T0, T0.plusSeconds(10), null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        publicationUseCase.sealVerifiedCandidateVideoPackage(
                videoAssetId, recReq.jobId(), lease1.packageId(), "worker-fix02-1", 1L,
                videoVerId, 1, candVidId, sealedVidState, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)), tokG1, List.of()
        );

        UUID candAudId = UUID.randomUUID();
        UUID candAudUuid = UUID.randomUUID();
        StorageKey candAudPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioAssetId, 1, candAudUuid, HlsStorageKeyFormat.V2
        );
        TrackPackageRecord candAudStaged = new TrackPackageRecord(
                candAudId, audioAssetId, audioVerId, 1, candAudUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", candAudPfx.value(), candAudPfx.value() + "playlist.m3u8", "e".repeat(64),
                candVidId, 8, 21.64, 48000, 2, "{\"audio\":{\"bandwidth\":128000}}", "{}", 1_600_000L, 5, "PROCESSING",
                T0, T0.plusSeconds(15), null, null, null, HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
        );
        publicationUseCase.stageVerifiedCandidateAudioPackage(
                videoAssetId, recReq.jobId(), lease1.packageId(), "worker-fix02-1", 1L,
                videoVerId, 1, candVidId, audioAssetId, audioVerId, 1,
                HlsStorageDestination.PUBLIC_HLS, candAudStaged, List.of()
        );

        // Concurrent playback visibility & candidate reference protection check:
        // legacy READY video + legacy READY audio MUST still be active & playable, and R4K MUST be protected by IN_PROGRESS_PUBLICATION ref!
        UUID playbackEntryId = UUID.randomUUID();
        UUID playbackTrackId = UUID.randomUUID();
        MasterPlaylistCompositionRequest playbackReq = new MasterPlaylistCompositionRequest(
                playbackEntryId, videoAssetId, 1, null,
                List.of(new AudioTrackPlaybackInput(
                        playbackTrackId, audioAssetId, 1, "zh", "Original", true, false, 1L
                )),
                T0
        );
        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(legacyVidPkgId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(legacyAudPkgId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(candVidId).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(trackPackageAdapter.findById(candAudId).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(trackPackageAdapter.findProcessingPackagesByAssetAndSourceVersion(
                    videoAssetId, videoVerId, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
            )).extracting(TrackPackageRecord::id).containsExactly(candVidId);
        });
        assertThat(playbackContractService.composeAuthorizedMasterPlaylist(playbackReq))
                .as("Playback while staged candidate is PROCESSING MUST still serve prior healthy READY video + audio")
                .isPresent()
                .get()
                .asString()
                .contains(priorR4k.getRenditionPrefix().value())
                .contains(trackPackageAdapter.findById(legacyAudPkgId).orElseThrow().entryManifestKey());
        assertThatThrownBy(() -> ownershipService.reserveUnreferencedRenditionForDeletion(
                videoAssetId, r4k.getId(), "fix02-caseH-del-check", Duration.ofMinutes(5)
        )).as("Candidate IN_PROGRESS_PUBLICATION ref MUST protect R4K from deletion reservation")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("protect it");

        // 4. Real Stage 2 transient failure via FailMediaVideoPackagingJobUseCase -> PENDING -> reclaim with worker-fix02-2 (g2) -> adopt candidate (g1 -> g2)
        MediaVideoPackagingJob failedTransient = failJobUseCase.execute(
                videoAssetId, recReq.jobId(), "worker-fix02-1", 1L,
                MediaVideoPackagingMode.HYBRID, PackagingFailureDisposition.TRANSIENT_RETRYABLE,
                "Simulated Stage 2 transient R2 503", Duration.ofSeconds(30)
        );
        assertThat(failedTransient.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        TEST_CLOCK.set(T0.plusSeconds(45));
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "worker-fix02-2", Duration.ofMinutes(15),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.jobId()).isEqualTo(recReq.jobId());
        assertThat(lease2.leaseGeneration()).isEqualTo(2L);

        String tokG2 = "job:" + recReq.jobId() + ":g2";
        publicationUseCase.adoptVerifiedCandidateVideoPackageForLease(
                videoAssetId, recReq.jobId(), lease2.packageId(), "worker-fix02-2", 2L,
                videoVerId, 1, candVidId, tokG1, tokG2, Map.of(r4k.getId(), r4kReceiptRes.receipt()), List.of()
        );

        // 5. Stale worker g1 MUST NOT abandon adopted candidate OR activate it!
        assertThatThrownBy(() -> publicationUseCase.releaseFailedCandidateAttempt(videoAssetId, candVidId, tokG1, "stale-worker-g1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Stale publication attempt");
        assertThat(trackPackageAdapter.findById(candVidId).orElseThrow().status()).isEqualTo("PROCESSING");
        assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(candVidId))
                .singleElement()
                .extracting(MediaHlsPackageRenditionRef::reservationToken)
                .isEqualTo(tokG2);

        List<CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate> stagedAudios = List.of(
                new CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate(
                        candAudId, audioAssetId, audioVerId, 1, HlsStorageDestination.PUBLIC_HLS, candAudStaged
                )
        );
        List<com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider> audioOwnershipProviders = List.of(
                new com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider() {
                    @Override
                    public List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID vidId) {
                        return videoAssetId.equals(vidId)
                                ? List.of(new AudioTrackPackagingTarget(audioAssetId, "PUBLIC", false))
                                : List.of();
                    }

                    @Override
                    public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
                            UUID vidId, UUID jId, String clientTag, UUID audId, String accessMode
                    ) {
                        return new AudioTrackReferenceAssessment(
                                videoAssetId.equals(vidId) && audioAssetId.equals(audId), false, false
                        );
                    }
                }
        );
        assertThatThrownBy(() -> publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                videoAssetId, recReq.jobId(), lease1.packageId(), "worker-fix02-1", 1L,
                videoVerId, 1, legacyVidPkgId, legacyVid.persistenceVersion(), candVidId, sealedVidState,
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                Map.of(r4k.getId(), r4kReceiptRes.receipt()), tokG1, stagedAudios, audioOwnershipProviders
        )).isInstanceOf(StalePackagingLeaseException.class);

        // 6. Forced post-DML rollback of activateStagedVideoAndAudioPackagesAtomically proves ZERO torn cutover!
        TransactionTemplate requiredTx = new TransactionTemplate(transactionManager);
        requiredTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        assertThatThrownBy(() -> requiredTx.executeWithoutResult(status -> {
            ActivationResult inTx = publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                    videoAssetId, recReq.jobId(), lease2.packageId(), "worker-fix02-2", 2L,
                    videoVerId, 1, legacyVidPkgId, legacyVid.persistenceVersion(), candVidId, sealedVidState,
                    List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                    Map.of(r4k.getId(), r4kReceiptRes.receipt()), tokG2, stagedAudios, audioOwnershipProviders
            );
            assertThat(inTx.activeVideoPackage().status()).isEqualTo("READY");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, candAudId.toString()))
                    .isEqualTo("READY");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, legacyVidPkgId.toString()))
                    .isEqualTo("SUPERSEDED");
            throw new IllegalStateException("Deterministic FIX02 post-DML rollback injection");
        })).isInstanceOf(IllegalStateException.class);

        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(legacyVidPkgId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(legacyAudPkgId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(candVidId).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(trackPackageAdapter.findById(candAudId).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(jobAdapter.findById(recReq.jobId()).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        });

        // 7. Real multi-threaded concurrent playback snapshot consistency across final atomic commit!
        // Verify Spring AOP proxy wraps MediaHlsPlaybackContractService in @Transactional(readOnly = true) so
        // InnoDB REPEATABLE READ guarantees EVERY playback manifest read sees EITHER (legacyVid + legacyAud)
        // OR (candVid + candAud), NEVER a torn read / empty Optional!
        assertThat(org.springframework.aop.support.AopUtils.isAopProxy(playbackContractService))
                .as("MediaHlsPlaybackContractService MUST be Spring-proxied for @Transactional(readOnly=true) snapshot consistency")
                .isTrue();
        String legacyAudManifestKey = trackPackageAdapter.findById(legacyAudPkgId).orElseThrow().entryManifestKey();
        String candAudManifestKey = candAudStaged.entryManifestKey();
        ExecutorService playbackPool = Executors.newFixedThreadPool(2);
        ActivationResult committed;
        try {
            CyclicBarrier cutoverBarrier = new CyclicBarrier(2);
            Future<List<Optional<String>>> readerFuture = playbackPool.submit(() -> {
                List<Optional<String>> observed = new ArrayList<>();
                cutoverBarrier.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < 20; i++) {
                    observed.add(playbackContractService.composeAuthorizedMasterPlaylist(playbackReq));
                }
                return observed;
            });
            Future<ActivationResult> writerFuture = playbackPool.submit(() -> {
                cutoverBarrier.await(5, TimeUnit.SECONDS);
                return publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                        videoAssetId, recReq.jobId(), lease2.packageId(), "worker-fix02-2", 2L,
                        videoVerId, 1, legacyVidPkgId, legacyVid.persistenceVersion(), candVidId, sealedVidState,
                        List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                        Map.of(r4k.getId(), r4kReceiptRes.receipt()), tokG2, stagedAudios, audioOwnershipProviders
                );
            });
            committed = writerFuture.get(30, TimeUnit.SECONDS);
            List<Optional<String>> concurrentManifests = readerFuture.get(30, TimeUnit.SECONDS);
            assertThat(concurrentManifests).hasSize(20);
            for (Optional<String> mOpt : concurrentManifests) {
                assertThat(mOpt)
                        .as("Concurrent playback across atomic cutover MUST NEVER suffer a torn read / 404")
                        .isPresent();
                String m = mOpt.get();
                boolean isConsistentLegacy = m.contains(priorR4k.getRenditionPrefix().value()) && m.contains(legacyAudManifestKey);
                boolean isConsistentNew = m.contains(r4k.getRenditionPrefix().value()) && m.contains(candAudManifestKey);
                assertThat(isConsistentLegacy ^ isConsistentNew)
                        .as("Every concurrent playback manifest MUST pair video+audio from the exact same atomic snapshot")
                        .isTrue();
            }
        } finally {
            playbackPool.shutdownNow();
            playbackPool.awaitTermination(5, TimeUnit.SECONDS);
        }
        assertThat(committed.activeVideoPackage().id()).isEqualTo(candVidId);
        assertThat(committed.supersededVideoPackageId()).isEqualTo(legacyVidPkgId);

        // Verify post-cutover playback serves ONLY the new immutable video + new verified audio
        assertThat(playbackContractService.composeAuthorizedMasterPlaylist(playbackReq))
                .isPresent()
                .get()
                .asString()
                .contains(r4k.getRenditionPrefix().value())
                .contains(candAudManifestKey);

        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(legacyVidPkgId).orElseThrow().status()).isEqualTo("SUPERSEDED");
            assertThat(trackPackageAdapter.findById(legacyAudPkgId).orElseThrow().status()).isEqualTo("SUPERSEDED");
            assertThat(trackPackageAdapter.findById(candVidId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(candAudId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(candAudId).orElseThrow().targetVideoPackageId()).isEqualTo(candVidId);
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(candVidId))
                    .singleElement()
                    .extracting(MediaHlsPackageRenditionRef::refRole)
                    .isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE);
            assertThat(jobAdapter.findById(recReq.jobId()).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        });

        // 8. Real MySQL cancellation & retention cleanup verification:
        // Stage a fresh recovery candidate on a second episode, cancel via contractService.cancelActiveIncrementalJob,
        // and verify staged candidate transitions to ABANDONED, IN_PROGRESS_PUBLICATION ref is deleted (allowing
        // subsequent deletion reservation with 0 leak), and prior READY video + audio remain untouched!
        UUID cancelVidAssetId = UUID.randomUUID();
        UUID cancelVidVerId = UUID.randomUUID();
        seedAssetVersion(cancelVidAssetId, cancelVidVerId, "VIDEO", "PUBLIC", SOURCE_SHA, "fix02-caseH-cancel-vid");
        UUID cancelPriorVidId = UUID.randomUUID();
        UUID cancelPriorUuid = UUID.randomUUID();
        StorageKey cancelPriorPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, cancelVidAssetId, 1, cancelPriorUuid, HlsStorageKeyFormat.V2
        );
        trackPackageAdapter.saveNewReadyPackage(new TrackPackageRecord(
                cancelPriorVidId, cancelVidAssetId, cancelVidVerId, 1, cancelPriorUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                cancelPriorPfx.value(), cancelPriorPfx.value() + "master.m3u8", "a".repeat(64), null, 6, 21.64,
                null, null,
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"video\":[{\"tier\":\"2160p\",\"playlist\":\"video/2160p/playlist.m3u8\",\"w\":3840,\"h\":1608,\"codecs\":\"avc1.640033\",\"bandwidth\":12000000}]}",
                "{}", 900L, 12, "READY", T0.minusSeconds(3600), T0.minusSeconds(3600), T0.minusSeconds(3600),
                null, null, HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
        ));
        var cancelReq = contractService.requestExplicitDeliveryRecovery(
                new com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest(
                        cancelVidAssetId, cancelVidVerId, List.of("2160p"),
                        HlsEncodingProfile.EFFICIENT_H264_V1.id(), "fix02-caseH-cancel-" + UUID.randomUUID().toString().substring(0, 8)
                )
        );
        ClaimedVideoPackagingLease cancelLease = claimJobUseCase.claimNext(
                "worker-fix02-cancel", Duration.ofMinutes(15),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(cancelLease.jobId()).isEqualTo(cancelReq.jobId());
        MediaHlsVideoRendition r4kCancel = saveVerifiedRendition(cancelVidAssetId, cancelVidVerId, "2160p", 1_700_000_000L);
        UUID cancelCandId = UUID.randomUUID();
        UUID cancelCandUuid = UUID.randomUUID();
        StorageKey cancelCandPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, cancelVidAssetId, 1, cancelCandUuid, HlsStorageKeyFormat.V2
        );
        String cancelTok = "job:" + cancelReq.jobId() + ":g1";
        publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                cancelVidAssetId, cancelReq.jobId(), cancelLease.packageId(), "worker-fix02-cancel", 1L,
                cancelVidVerId, 1,
                new TrackPackageRecord(
                        cancelCandId, cancelVidAssetId, cancelVidVerId, 1, cancelCandUuid, HlsPackageMode.VIDEO_ONLY,
                        HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public", cancelCandPfx.value(),
                        cancelCandPfx.value() + "master.m3u8", null, null, 8, null, null, null, null,
                        "{\"jobId\":\"" + cancelReq.jobId() + "\"}", 0L, 0, "PROCESSING", T0, null, null,
                        "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
                ),
                List.of(new RenditionAttachmentSpec(r4kCancel.getId(), 0)), cancelTok, List.of()
        );
        assertThat(contractService.cancelActiveIncrementalJob(cancelVidAssetId, cancelReq.jobId(), "caseH cancel cleanup")).isTrue();
        inFreshTransaction(() -> {
            assertThat(jobAdapter.findById(cancelReq.jobId()).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
            assertThat(trackPackageAdapter.findById(cancelPriorVidId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(cancelCandId).orElseThrow().status()).isEqualTo("ABANDONED");
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(cancelCandId)).isEmpty();
        });
        assertThat(ownershipService.reserveUnreferencedRenditionForDeletion(
                cancelVidAssetId, r4kCancel.getId(), "fix02-caseH-post-cancel-purge", Duration.ofMinutes(5)
        ).renditionId()).isEqualTo(r4kCancel.getId());

        printAndAssertExplain("FIX02_FIND_PROCESSING_CANDIDATES",
                "EXPLAIN SELECT * FROM media_hls_track_packages WHERE asset_id = ? AND source_version_id = ? AND package_mode = 'VIDEO_ONLY' AND storage_destination = 'PUBLIC_HLS' AND status = 'PROCESSING' ORDER BY created_at DESC",
                videoAssetId.toString(), videoVerId.toString());

        System.out.println("FIX02_CASE_H_STAGED_ATOMIC_PUBLICATION: PASS (staged PROCESSING video+audio, ref protection, Stage2 transient fail->reclaim g1->g2, stale worker fenced, forced post-DML rollback intact, 20/20 concurrent playback reads consistent across atomic cutover, cancel cleanup releases refs)");
    }

    // =========================================================================
    // CASE I — RETIREMENT02-FINAL01: V115 + Checked 15-Row Stored Procedure
    //          (dry-run, rollback on bad count, rollback on preservation fail,
    //           NULL/V2 legacy catch, purge_after=NULL, Gen 3 preservation,
    //           idempotent repeat, and post-transition 4K regeneration)
    // =========================================================================

    @Test
    @Order(9)
    @DisplayName("CASE I: RETIREMENT02-FINAL01 V115 decoupling + checked 15-row transition procedure, rollback gates, NULL/V2 catch, purge safety, Gen 3 preservation, idempotent repeat, and 4K regeneration")
    void caseIRetirement02V115TransitionDmlAndPostTransitionRegeneration() throws Exception {
        // Verify exact V115 CHECK constraint replacement (V114 -> V115 upgrade result)
        Integer v115CheckCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_hls_job_leased_fields_v115'
                """, Integer.class);
        Integer oldV100CheckCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'chk_hls_job_leased_fields'
                """, Integer.class);
        assertThat(v115CheckCount).isEqualTo(1);
        assertThat(oldV100CheckCount).isZero();

        // Capture baseline counts of existing test rows created by Cases A-H (cleaned up / isolated)
        // Use a dedicated fresh snapshot of non-Gen3 vs Gen3 packages; first temporarily move any
        // leftover READY packages from Cases A-H out of scope inside our test isolation check?
        // Actually Case I runs inside kiemlai_test after Cases A-H: check exact pre-existing legacy rows.
        // We assert deltas relative to pre-seeded state so Case I is deterministic both isolated and in-suite!
        int preLegacyVid = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM media_hls_track_packages
                WHERE status = 'READY' AND package_mode = 'VIDEO_ONLY'
                  AND (storage_layout IS NULL OR storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX' OR base_prefix NOT LIKE 'hls/%')
                """, Integer.class);
        int preLegacyAud = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM media_hls_track_packages a
                WHERE a.status = 'READY' AND a.package_mode = 'AUDIO_ONLY'
                  AND (
                      a.base_prefix NOT LIKE 'hls/%'
                      OR a.target_video_package_id IS NULL
                      OR EXISTS (
                          SELECT 1 FROM media_hls_track_packages v
                          WHERE v.id = a.target_video_package_id
                            AND v.package_mode = 'VIDEO_ONLY'
                            AND (v.storage_layout IS NULL OR v.storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX' OR v.base_prefix NOT LIKE 'hls/%')
                      )
                  )
                """, Integer.class);

        // Temporarily tag synthetic Case A-H media assets with 'screen.case-i-prev:' BEFORE seeding
        // Case I's own historical assets so the stored procedure's strict non-Screen ownership
        // precondition isolates Case I accurately (restored in finally!).
        List<Map<String, Object>> untaggedPreExisting = jdbcTemplate.queryForList("""
                SELECT DISTINCT a.id, a.client_tag
                FROM media_assets a
                JOIN media_asset_versions v ON v.asset_id = a.id
                WHERE v.storage_provider_id IN ('r2-movie', 'b2', 'local-source')
                  AND a.id NOT IN (SELECT video_media_asset_id FROM screen_entries WHERE video_media_asset_id IS NOT NULL)
                  AND a.id NOT IN (SELECT audio_media_asset_id FROM screen_entry_audio_tracks WHERE audio_media_asset_id IS NOT NULL)
                  AND a.id NOT IN (SELECT candidate_video_media_asset_id FROM screen_entry_video_replacements WHERE candidate_video_media_asset_id IS NOT NULL)
                  AND a.id NOT IN (SELECT candidate_original_audio_media_asset_id FROM screen_entry_video_replacements WHERE candidate_original_audio_media_asset_id IS NOT NULL)
                  AND a.id NOT IN (SELECT candidate_dubbed_audio_media_asset_id FROM screen_entry_video_replacements WHERE candidate_dubbed_audio_media_asset_id IS NOT NULL)
                  AND (a.client_tag IS NULL OR a.client_tag NOT LIKE 'screen.%')
                """);

        // 1. Seed exact Aiven-faithful 15-row legacy fixture + 3 historical Screen upload-session assets + 1 preserved Gen 3 V2 episode
        UUID titleLegacyId = UUID.randomUUID();
        UUID entryLegacyId = UUID.randomUUID();
        UUID titleGen3Id = UUID.randomUUID();
        UUID entryGen3Id = UUID.randomUUID();
        UUID subtitleAssetId = UUID.randomUUID();
        UUID subtitleVerId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        UUID videoV1AssetId = UUID.randomUUID();
        UUID videoV1VerId = UUID.randomUUID();
        UUID audioV2AssetId = UUID.randomUUID();
        UUID audioV2VerId = UUID.randomUUID();
        UUID audioV1AssetId = UUID.randomUUID();
        UUID audioV1VerId = UUID.randomUUID();
        UUID candVideoAssetId = UUID.randomUUID();
        UUID candVideoVerId = UUID.randomUUID();
        UUID candAudioAssetId = UUID.randomUUID();
        UUID candAudioVerId = UUID.randomUUID();
        UUID gen3VideoAssetId = UUID.randomUUID();
        UUID gen3VideoVerId = UUID.randomUUID();
        UUID gen3AudioAssetId = UUID.randomUUID();
        UUID gen3AudioVerId = UUID.randomUUID();
        // Exact live Aiven P2 reproduction: 1 deleted b2 + 1 deleted r2-movie + 1 active unattached r2-movie
        UUID histB2DeletedId = UUID.randomUUID();
        UUID histB2DeletedVerId = UUID.randomUUID();
        UUID histR2DeletedId = UUID.randomUUID();
        UUID histR2DeletedVerId = UUID.randomUUID();
        UUID histR2ActiveUnattachedId = UUID.randomUUID();
        UUID histR2ActiveUnattachedVerId = UUID.randomUUID();

        seedAssetVersion(videoAssetId, videoVerId, "VIDEO", "PRIVATE", SOURCE_SHA, "screen.local-video:" + entryLegacyId);
        seedAssetVersion(videoV1AssetId, videoV1VerId, "VIDEO", "PRIVATE", SOURCE_SHA, "screen.local-video:v1");
        seedAssetVersion(audioV2AssetId, audioV2VerId, "AUDIO", "PUBLIC", AUDIO_SHA, "screen.local-audio:" + entryLegacyId);
        seedAssetVersion(audioV1AssetId, audioV1VerId, "AUDIO", "PUBLIC", AUDIO_SHA, "screen.local-audio:v1");
        seedAssetVersion(subtitleAssetId, subtitleVerId, "DOCUMENT", "PUBLIC", AUDIO_SHA, "screen.sub:" + entryLegacyId);
        seedAssetVersion(candVideoAssetId, candVideoVerId, "VIDEO", "PRIVATE", SOURCE_SHA, "screen.repl-vid:caseI");
        seedAssetVersion(candAudioAssetId, candAudioVerId, "AUDIO", "PUBLIC", AUDIO_SHA, "screen.repl-aud:caseI");
        seedAssetVersion(gen3VideoAssetId, gen3VideoVerId, "VIDEO", "PRIVATE", SOURCE_SHA, "screen.local-video:" + entryGen3Id);
        seedAssetVersion(gen3AudioAssetId, gen3AudioVerId, "AUDIO", "PUBLIC", AUDIO_SHA, "screen.local-audio:" + entryGen3Id);
        seedAssetVersionWithProviderAndStatus(histB2DeletedId, histB2DeletedVerId, "VIDEO", "PRIVATE", "DELETED", "b2", SOURCE_SHA, null);
        seedAssetVersionWithProviderAndStatus(histR2DeletedId, histR2DeletedVerId, "VIDEO", "PRIVATE", "DELETED", "r2-movie", SOURCE_SHA, null);
        seedAssetVersionWithProviderAndStatus(histR2ActiveUnattachedId, histR2ActiveUnattachedVerId, "VIDEO", "PRIVATE", "ACTIVE", "r2-movie", SOURCE_SHA, "screen-video");

        Timestamp ts = Timestamp.from(T0.minusSeconds(1800));
        List<UUID> createdAllocIds = new ArrayList<>();
        List<UUID> createdSessionIds = new ArrayList<>();
        String currentSchema = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        String procSql = loadTrackedTransitionProcedureSql();
        String testFailTrigger = "trg_ret02_caseI_fail_preservation";

        try {
            // Two preserved Screen titles & episodes (1 legacy published + 1 valid Gen 3 published)
            jdbcTemplate.update("""
                    INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                    VALUES (?, ?, 'Case I Legacy Title', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                    """, titleLegacyId.toString(), "ret02-case-i-leg-" + titleLegacyId.toString().substring(0, 8), ts, ts, ts);
            jdbcTemplate.update("""
                    INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, status, published_at, created_at, updated_at)
                    VALUES (?, ?, 'ep-1', 'EPISODE', 1, 'Tập 1', ?, 'PUBLISHED', ?, ?, ?)
                    """, entryLegacyId.toString(), titleLegacyId.toString(), videoAssetId.toString(), ts, ts, ts);
            jdbcTemplate.update("""
                    INSERT INTO screen_entry_audio_tracks (
                        id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label,
                        access_mode, publication_status, is_default, display_order, revocation_epoch,
                        created_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, 'ORIGINAL', 'zh', 'Âm thanh gốc', 'PUBLIC', 'PUBLISHED', 1, 0, 1, ?, ?, 0)
                    """, UUID.randomUUID().toString(), entryLegacyId.toString(), audioV2AssetId.toString(), ts, ts);
            jdbcTemplate.update("""
                    INSERT INTO screen_entry_subtitles (
                        id, screen_entry_id, subtitle_media_asset_id, language_code, display_label,
                        format, access_mode, publication_status, is_default, display_order,
                        created_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, 'vi', 'Tiếng Việt', 'WEBVTT', 'PUBLIC', 'PUBLISHED', 1, 0, ?, ?, 0)
                    """, UUID.randomUUID().toString(), entryLegacyId.toString(), subtitleAssetId.toString(), ts, ts);

            jdbcTemplate.update("""
                    INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                    VALUES (?, ?, 'Case I Valid Gen 3 Title', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                    """, titleGen3Id.toString(), "ret02-case-i-g3-" + titleGen3Id.toString().substring(0, 8), ts, ts, ts);
            jdbcTemplate.update("""
                    INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, status, published_at, created_at, updated_at)
                    VALUES (?, ?, 'ep-g3', 'EPISODE', 1, 'Tập Gen 3', ?, 'PUBLISHED', ?, ?, ?)
                    """, entryGen3Id.toString(), titleGen3Id.toString(), gen3VideoAssetId.toString(), ts, ts, ts);

            // T1a targets (2 rows): 1 V2_COMPACT with NULL storage_layout + 1 V1_LEGACY with NULL storage_layout
            UUID legacyV2NullLayoutVidId = insertVideoTrackPackageRaw(
                    videoAssetId, videoVerId, "READY", null, null, null, 20_000_000L
            );
            UUID legacyV1NullLayoutVidId = insertVideoTrackPackageRawWithCustomPrefix(
                    videoV1AssetId, videoV1VerId, "READY", null,
                    "objects/hls/video/" + videoV1AssetId + "/v1/" + UUID.randomUUID() + "/", 18_000_000L
            );
            // T1b targets (2 rows): 1 V2_COMPACT audio targeting V2 legacy video + 1 V1_LEGACY audio targeting V1 legacy video
            UUID legacyV2AudId = insertAudioTrackPackageRaw(
                    audioV2AssetId, audioV2VerId, "PUBLIC_HLS", legacyV2NullLayoutVidId, 21.64, 6, 1_200_000L
            );
            UUID legacyV1AudId = insertAudioTrackPackageRawWithCustomPrefix(
                    audioV1AssetId, audioV1VerId, "PUBLIC_HLS", legacyV1NullLayoutVidId,
                    "objects/hls/audio/" + audioV1AssetId + "/v1/" + UUID.randomUUID() + "/", 1_100_000L
            );

            // Valid Gen 3 SHARED_IMMUTABLE_RENDITIONS + V2 episode (MUST remain READY and untouched!)
            MediaHlsVideoRendition gen3R4k = saveVerifiedRendition(gen3VideoAssetId, gen3VideoVerId, "2160p", 1_700_000_000L);
            UUID gen3VidPkgId = insertSharedVideoTrackPackage(gen3VideoAssetId, gen3VideoVerId, "READY", List.of(gen3R4k), 512L);
            ownershipService.attachVerifiedRenditionsToPackage(
                    gen3VideoAssetId, gen3VidPkgId, List.of(new RenditionAttachmentSpec(gen3R4k.getId(), 0)),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
            );
            UUID gen3AudPkgId = insertAudioTrackPackageRaw(
                    gen3AudioAssetId, gen3AudioVerId, "PUBLIC_HLS", gen3VidPkgId, 21.64, 8, 1_500_000L
            );

            // Confirm canonical playback FAILS CLOSED on legacy V2 NULL-layout video before transition
            UUID playbackTrackId = UUID.randomUUID();
            MasterPlaylistCompositionRequest legacyPlaybackReq = new MasterPlaylistCompositionRequest(
                    entryLegacyId, videoAssetId, 1, null,
                    List.of(new AudioTrackPlaybackInput(playbackTrackId, audioV2AssetId, 1, "zh", "Gốc", true, false, 1L)),
                    T0
            );
            assertThat(playbackContractService.composeAuthorizedMasterPlaylist(legacyPlaybackReq)).isEmpty();

            // T2 target (1 row): stale READY_FOR_CUTOVER staged replacement
            UUID staleReplId = UUID.randomUUID();
            UUID staleReplJobId = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO screen_entry_video_replacements (
                        id, screen_entry_id, idempotency_key, request_semantic_fingerprint_sha256,
                        candidate_generation, preparation_attempt,
                        base_live_video_media_asset_id, base_live_video_version_number,
                        candidate_video_media_asset_id, candidate_video_version_number,
                        candidate_video_relative_path, candidate_video_source_size_bytes,
                        candidate_video_source_mtime_epoch_ms, candidate_video_source_mtime_subms_nanos,
                        candidate_video_sha256, candidate_video_duration_seconds,
                        candidate_original_audio_media_asset_id, candidate_original_audio_version_number,
                        candidate_original_audio_language, candidate_original_audio_label,
                        optional_dub_status, archive_superseded_original_audio, update_duration_on_cutover,
                        packaging_job_id, packaging_job_created_at, status, initiated_by_principal_id,
                        created_at, updated_at, ready_at, persistence_version
                    ) VALUES (?, ?, ?, ?, 1, 1, ?, 1, ?, 1, 'ep1-new.mp4', 50000, 1700000000, 0, ?, 22,
                              ?, 1, 'zh', 'Gốc', 'NONE', 1, 0, ?, ?, 'READY_FOR_CUTOVER', 'admin', ?, ?, ?, 0)
                    """, staleReplId.toString(), entryLegacyId.toString(), "ret02-caseI-repl-" + staleReplId.toString().substring(0, 8),
                    SOURCE_SHA.value(), videoAssetId.toString(), candVideoAssetId.toString(),
                    SOURCE_SHA.value(), candAudioAssetId.toString(), staleReplJobId.toString(), ts, ts, ts, ts);

            // T3 targets (7 rows) + 3 COMPLETED sessions (untouched) & T4 targets (3 RESERVED allocations)
            // Group 1: 1 COMPLETING r2-movie (RESERVED alloc)
            UUID sCompleting = seedSessionAndAlloc(createdSessionIds, createdAllocIds, entryLegacyId, "r2-movie", "screen", "COMPLETING", "NONE", "mpu-comp-1", "RESERVED", null, ts);
            // Group 2: 1 ALLOCATED r2-movie (RESERVED alloc)
            UUID sAllocR2 = seedSessionAndAlloc(createdSessionIds, createdAllocIds, entryLegacyId, "r2-movie", "screen", "ALLOCATED", "NONE", null, "RESERVED", null, ts);
            // Group 3: 1 ALLOCATED b2 (RESERVED alloc)
            UUID sAllocB2 = seedSessionAndAlloc(createdSessionIds, createdAllocIds, entryLegacyId, "b2", "SCREEN", "ALLOCATED", "NONE", null, "RESERVED", null, ts);
            // Group 4: 4 ABORTED/PENDING b2 (TOMBSTONE allocs — NOT T4 targets)
            List<UUID> sAbortedPendingB2 = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                sAbortedPendingB2.add(seedSessionAndAlloc(
                        createdSessionIds, createdAllocIds, entryLegacyId, "b2", "screen", "ABORTED", "PENDING", "mpu-b2-" + i, "TOMBSTONE", null, ts
                ));
            }
            // Control: 3 COMPLETED sessions (2 r2-movie + 1 b2) registering the exact 3 unattached
            // historical Screen assets (1 deleted b2 + 1 deleted r2-movie + 1 active unattached r2-movie)
            List<UUID> sCompletedUntouched = List.of(
                    seedSessionAndAllocWithTarget(createdSessionIds, createdAllocIds, entryLegacyId, "r2-movie", "screen", "SCREEN_ENTRY", "COMPLETED", "NONE", "mpu-done-1", "COMMITTED", histR2DeletedId, ts),
                    seedSessionAndAllocWithTarget(createdSessionIds, createdAllocIds, entryLegacyId, "r2-movie", "SCREEN", "screen_entry", "COMPLETED", "NONE", "mpu-done-2", "COMMITTED", histR2ActiveUnattachedId, ts),
                    seedSessionAndAllocWithTarget(createdSessionIds, createdAllocIds, entryLegacyId, "b2", "screen", "SCREEN_ENTRY", "COMPLETED", "NONE", "mpu-done-3", "COMMITTED", histB2DeletedId, ts)
            );
            int expectedVid = preLegacyVid + 2;
            int expectedAud = preLegacyAud + 2;
            int expectedRepl = 1;
            int expectedSess = 7;
            int expectedAlloc = 3;

            for (Map<String, Object> row : untaggedPreExisting) {
                String aid = (String) row.get("id");
                String prevTag = (String) row.get("client_tag");
                jdbcTemplate.update(
                        "UPDATE media_assets SET client_tag = ? WHERE id = ?",
                        "screen.case-i-prev:" + (prevTag != null ? prevTag : "null"), aid
                );
            }
            // Reproduce Aiven MySQL 8.4 collation setup (schema/connection utf8mb4_0900_ai_ci,
            // target table CHAR(36) IDs utf8mb4_unicode_ci, pre-V31 wiki_images.media_asset_id utf8mb4_0900_ai_ci)
            String originalSchemaCollation = jdbcTemplate.queryForObject(
                    "SELECT DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = DATABASE()",
                    String.class
            );
            String originalWikiImgCollation = jdbcTemplate.queryForObject(
                    "SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wiki_images' AND COLUMN_NAME = 'media_asset_id'",
                    String.class
            );
            // Install the tracked stored procedure from tools/db/ms08-legacy-video-retirement-transition.sql
            int dryRunTargetCount;
            try {
                try (Connection conn = dataSource.getConnection();
                     java.sql.Statement st = conn.createStatement()) {
                    st.execute("ALTER DATABASE `" + currentSchema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
                    st.execute("ALTER TABLE wiki_images MODIFY COLUMN media_asset_id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL");
                    st.execute("SET NAMES utf8mb4 COLLATE utf8mb4_0900_ai_ci");
                    st.execute("DROP PROCEDURE IF EXISTS sp_ms08_legacy_video_retirement_transition");
                    st.execute(procSql);
                }
                Map<String, Object> routineColl = jdbcTemplate.queryForMap(
                        "SELECT DATABASE_COLLATION, COLLATION_CONNECTION FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = DATABASE() AND ROUTINE_NAME = 'sp_ms08_legacy_video_retirement_transition'"
                );
                assertThat(routineColl.get("DATABASE_COLLATION")).isEqualTo("utf8mb4_0900_ai_ci");
                assertThat(routineColl.get("COLLATION_CONNECTION")).isEqualTo("utf8mb4_0900_ai_ci");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'media_hls_track_packages' AND COLUMN_NAME = 'id'",
                        String.class
                )).isEqualTo("utf8mb4_unicode_ci");
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wiki_images' AND COLUMN_NAME = 'media_asset_id'",
                        String.class
                )).isEqualTo("utf8mb4_0900_ai_ci");

                // 0. Verify the historical one-time V115 guard STILL fails closed when schema is beyond V115
                Throwable v116GateEx = catchThrowable(() -> jdbcTemplate.queryForList(
                        "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 1)",
                        currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
                ));
                assertThat(v116GateEx).isNotNull();
                assertThat(findSqlException(v116GateEx).getMessage())
                        .contains("MS08_RET02_ABORT: Flyway V115 gate failed max=" + cleanBootstrapMaxVersion + " v115_ok=1 failed=0");

                // Temporarily replay historical V115 Flyway marker in isolated kiemlai_test ONLY
                // (never weakens tools/db/ms08-legacy-video-retirement-transition.sql; restored in finally!)
                List<Map<String, Object>> savedPostV115HistoryRows = jdbcTemplate.queryForList(
                        "SELECT installed_rank, version, description, type, script, checksum, installed_by, installed_on, execution_time, success "
                                + "FROM flyway_schema_history WHERE CAST(version AS UNSIGNED) > 115 ORDER BY installed_rank ASC"
                );
                jdbcTemplate.update("DELETE FROM flyway_schema_history WHERE CAST(version AS UNSIGNED) > 115");
                try {

                // A. Dry-run (p_dry_run=1): valid historical Screen assets (1 deleted b2, 1 deleted r2-movie,
                //    1 active unattached r2-movie) MUST pass P2 and return exact targets with ZERO mutations
                List<Map<String, Object>> dryRunRows = jdbcTemplate.queryForList(
                        "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 1)",
                        currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
                );
                dryRunTargetCount = dryRunRows.size();
                assertThat(dryRunRows).hasSize(expectedVid + expectedAud + expectedRepl + expectedSess + expectedAlloc);
                assertThat(dryRunRows.stream().map(r -> (String) r.get("target_id")))
                        .contains(legacyV2NullLayoutVidId.toString(), legacyV1NullLayoutVidId.toString(),
                                legacyV2AudId.toString(), legacyV1AudId.toString(), staleReplId.toString(),
                                sCompleting.toString(), sAllocR2.toString(), sAllocB2.toString());
                assertThat(trackPackageAdapter.findById(legacyV2NullLayoutVidId).orElseThrow().status()).isEqualTo("READY");
                assertThat(trackPackageAdapter.findById(legacyV1NullLayoutVidId).orElseThrow().status()).isEqualTo("READY");

                // A2. Negative P2 regression cases (each MUST abort with SQLSTATE 45000 and count=1!)
                // Neg 1: Genuine non-Screen asset on r2-movie while 7 T3 rows have NULL registered_asset_id
                UUID neg1AssetId = UUID.randomUUID();
                UUID neg1VerId = UUID.randomUUID();
                seedAssetVersionWithProviderAndStatus(neg1AssetId, neg1VerId, "VIDEO", "PRIVATE", "ACTIVE", "r2-movie", SOURCE_SHA, null);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 1: genuine non-Screen r2-movie asset with NULL registered_asset_id rows present");
                } finally {
                    deleteTempAsset(neg1AssetId);
                }

                // Neg 2: Unrelated upload session (consumer_context='homepage', target_entity_type='HOMEPAGE_SCENE')
                UUID neg2AssetId = UUID.randomUUID();
                UUID neg2VerId = UUID.randomUUID();
                List<UUID> neg2Sess = new ArrayList<>();
                List<UUID> neg2Alloc = new ArrayList<>();
                seedAssetVersionWithProviderAndStatus(neg2AssetId, neg2VerId, "VIDEO", "PRIVATE", "ACTIVE", "b2", SOURCE_SHA, null);
                seedSessionAndAllocWithTarget(neg2Sess, neg2Alloc, entryLegacyId, "b2", "homepage", "HOMEPAGE_SCENE", "COMPLETED", "NONE", "mpu-neg2", "COMMITTED", neg2AssetId, ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 2: unrelated homepage upload session must not establish Screen ownership");
                } finally {
                    deleteTempSessionsAndAllocs(neg2Sess, neg2Alloc);
                    deleteTempAsset(neg2AssetId);
                }

                // Neg 3: Unexpected target_entity_type under screen context ('SCREEN_TITLE')
                UUID neg3AssetId = UUID.randomUUID();
                UUID neg3VerId = UUID.randomUUID();
                List<UUID> neg3Sess = new ArrayList<>();
                List<UUID> neg3Alloc = new ArrayList<>();
                seedAssetVersionWithProviderAndStatus(neg3AssetId, neg3VerId, "VIDEO", "PRIVATE", "ACTIVE", "r2-movie", SOURCE_SHA, null);
                seedSessionAndAllocWithTarget(neg3Sess, neg3Alloc, entryLegacyId, "r2-movie", "screen", "SCREEN_TITLE", "COMPLETED", "NONE", "mpu-neg3", "COMMITTED", neg3AssetId, ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 3: unexpected target_entity_type=SCREEN_TITLE must fail closed");
                } finally {
                    deleteTempSessionsAndAllocs(neg3Sess, neg3Alloc);
                    deleteTempAsset(neg3AssetId);
                }

                // Neg 4a: Cross-module reference in homepage_media_rights must NOT be hidden by Screen session ownership
                jdbcTemplate.update("""
                        INSERT INTO homepage_media_rights (media_asset_id, rights_status, updated_at)
                        VALUES (?, 'PENDING_RIGHTS', ?)
                        """, histR2ActiveUnattachedId.toString(), ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 4a: homepage_media_rights cross-module ref on historical Screen asset must abort");
                } finally {
                    jdbcTemplate.update("DELETE FROM homepage_media_rights WHERE media_asset_id = ?", histR2ActiveUnattachedId.toString());
                }

                // Neg 4b: Cross-module reference in wiki_cover_orphans must NOT be hidden by Screen session ownership
                jdbcTemplate.update("""
                        INSERT INTO wiki_cover_orphans (media_asset_id, status, first_seen_orphan_at, created_at, updated_at)
                        VALUES (?, 'PENDING', ?, ?, ?)
                        """, histR2ActiveUnattachedId.toString(), ts, ts, ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 4b: wiki_cover_orphans cross-module ref on historical Screen asset must abort");
                } finally {
                    jdbcTemplate.update("DELETE FROM wiki_cover_orphans WHERE media_asset_id = ?", histR2ActiveUnattachedId.toString());
                }

                // Neg 4c: Secondary non-Screen upload session referencing same historical Screen asset must abort
                List<UUID> neg4cSess = new ArrayList<>();
                List<UUID> neg4cAlloc = new ArrayList<>();
                seedSessionAndAllocWithTarget(neg4cSess, neg4cAlloc, entryLegacyId, "r2-movie", "community", "COMMUNITY_POST", "COMPLETED", "NONE", "mpu-neg4c", "COMMITTED", histR2ActiveUnattachedId, ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 4c: non-Screen upload session sharing historical Screen asset must abort");
                } finally {
                    deleteTempSessionsAndAllocs(neg4cSess, neg4cAlloc);
                }

                // Neg 4d: Cross-module reference in wiki_images (pre-V31 table, utf8mb4_0900_ai_ci on Aiven) must abort
                UUID neg4dWikiImageId = UUID.randomUUID();
                jdbcTemplate.update("""
                        INSERT INTO wiki_images (id, content_hash, public_id, url, source_content_type, size_bytes, media_asset_id, created_at)
                        VALUES (?, ?, ?, 'https://example.invalid/wiki-neg4d.png', 'image/png', 1024, ?, ?)
                        """, neg4dWikiImageId.toString(), "f".repeat(64), "wiki-neg4d-" + neg4dWikiImageId.toString().substring(0, 8),
                        histR2ActiveUnattachedId.toString(), ts);
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 4d: wiki_images cross-module ref on historical Screen asset must abort");
                } finally {
                    jdbcTemplate.update("DELETE FROM wiki_images WHERE id = ?", neg4dWikiImageId.toString());
                }

                // Neg 5: Unexpected local-source ownership with non-Screen client_tag fails closed
                UUID neg5AssetId = UUID.randomUUID();
                UUID neg5VerId = UUID.randomUUID();
                seedAssetVersionWithProviderAndStatus(neg5AssetId, neg5VerId, "IMAGE", "PUBLIC", "ACTIVE", "local-source", SOURCE_SHA, "novel.cover");
                try {
                    assertP2AbortCount(currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc, 1,
                            "Neg 5: unexpected local-source ownership with novel.cover tag must fail closed");
                } finally {
                    deleteTempAsset(neg5AssetId);
                }

                // B. Rollback gate #1: wrong expected count -> SQLSTATE 45000, ZERO partial mutations!
                Throwable countMismatchEx = catchThrowable(() -> jdbcTemplate.queryForList(
                        "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 0)",
                        currentSchema, expectedVid - 1, expectedAud, expectedRepl, expectedSess, expectedAlloc
                ));
                assertThat(countMismatchEx).isNotNull();
                assertThat(findSqlException(countMismatchEx).getSQLState()).isEqualTo("45000");
                assertThat(findSqlException(countMismatchEx).getMessage()).contains("target count mismatch");
                assertThat(trackPackageAdapter.findById(legacyV2NullLayoutVidId).orElseThrow().status()).isEqualTo("READY");
                assertThat(trackPackageAdapter.findById(legacyV2AudId).orElseThrow().status()).isEqualTo("READY");
                assertThat(jdbcTemplate.queryForObject("SELECT status FROM screen_entry_video_replacements WHERE id = ?", String.class, staleReplId.toString()))
                        .isEqualTo("READY_FOR_CUTOVER");

                // C. Rollback gate #2: AFTER UPDATE trigger injects a rogue screen_titles row during T4
                //    so ALL 5 UPDATE statements (T1a, T1b, T2, T3, T4) execute and trip the procedure's own
                //    v_post_titles <> v_pre_titles preservation check before COMMIT!
                String rogueTitleId = UUID.randomUUID().toString();
                try (Connection conn = dataSource.getConnection();
                     java.sql.Statement st = conn.createStatement()) {
                    st.execute("DROP TRIGGER IF EXISTS " + testFailTrigger);
                    st.execute("""
                            CREATE TRIGGER %s AFTER UPDATE ON media_storage_key_allocations
                            FOR EACH ROW
                            BEGIN
                                IF NEW.allocation_status = 'TOMBSTONE' AND NOT EXISTS (
                                    SELECT 1 FROM screen_titles WHERE id = '%s'
                                ) THEN
                                    INSERT INTO screen_titles (id, slug, title, structure, presentation, status, created_at, updated_at)
                                    VALUES ('%s', 'rogue-case-i-title', 'Rogue Title', 'SERIES', 'ANIMATION_3D', 'DRAFT', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));
                                END IF;
                            END
                            """.formatted(testFailTrigger, rogueTitleId, rogueTitleId));
                }
                try {
                    Throwable presFailEx = catchThrowable(() -> jdbcTemplate.queryForList(
                            "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 0)",
                            currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
                    ));
                    assertThat(presFailEx).isNotNull();
                    assertThat(findSqlException(presFailEx).getSQLState()).isEqualTo("45000");
                    assertThat(findSqlException(presFailEx).getMessage()).contains("preservation check failed");
                    // Verify ALL prior T1a/T1b/T2/T3/T4 mutations AND the rogue screen_titles row rolled back atomically!
                    assertThat(trackPackageAdapter.findById(legacyV2NullLayoutVidId).orElseThrow().status()).isEqualTo("READY");
                    assertThat(trackPackageAdapter.findById(legacyV1NullLayoutVidId).orElseThrow().status()).isEqualTo("READY");
                    assertThat(trackPackageAdapter.findById(legacyV2AudId).orElseThrow().status()).isEqualTo("READY");
                    assertThat(jdbcTemplate.queryForObject("SELECT status FROM screen_entry_video_replacements WHERE id = ?", String.class, staleReplId.toString()))
                            .isEqualTo("READY_FOR_CUTOVER");
                    assertThat(jdbcTemplate.queryForObject("SELECT status FROM media_upload_sessions WHERE id = ?", String.class, sCompleting.toString()))
                            .isEqualTo("COMPLETING");
                    assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM screen_titles WHERE id = ?", Integer.class, rogueTitleId))
                            .isZero();
                } finally {
                    try (Connection conn = dataSource.getConnection();
                         java.sql.Statement st = conn.createStatement()) {
                        st.execute("DROP TRIGGER IF EXISTS " + testFailTrigger);
                    }
                }

                // D. Successful checked transition (exact counts incl. 2+2+1+7+3 = 15 Case I legacy rows)
                List<Map<String, Object>> commitSummary = jdbcTemplate.queryForList(
                        "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 0)",
                        currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
                );
                assertThat(commitSummary).hasSize(1);
                assertThat(((Number) commitSummary.get(0).get("video_pkgs_superseded")).intValue()).isEqualTo(expectedVid);
                assertThat(((Number) commitSummary.get(0).get("audio_pkgs_superseded")).intValue()).isEqualTo(expectedAud);
                assertThat(((Number) commitSummary.get(0).get("replacements_cancelled")).intValue()).isEqualTo(expectedRepl);
                assertThat(((Number) commitSummary.get(0).get("upload_sessions_aborted")).intValue()).isEqualTo(expectedSess);
                assertThat(((Number) commitSummary.get(0).get("key_allocations_tombstoned")).intValue()).isEqualTo(expectedAlloc);

                // E. Idempotent repeat execution (p_allow_idempotent_zero=1) updates 0/0/0/0/0 rows
                List<Map<String, Object>> repeatSummary = jdbcTemplate.queryForList(
                        "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 1, 0)",
                        currentSchema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
                );
                assertThat(repeatSummary).hasSize(1);
                assertThat(((Number) repeatSummary.get(0).get("total_rows_updated")).intValue()).isZero();
                } finally {
                    for (Map<String, Object> row : savedPostV115HistoryRows) {
                        jdbcTemplate.update("""
                                INSERT INTO flyway_schema_history (
                                    installed_rank, version, description, type, script, checksum,
                                    installed_by, installed_on, execution_time, success
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                                row.get("installed_rank"),
                                row.get("version"),
                                row.get("description"),
                                row.get("type"),
                                row.get("script"),
                                row.get("checksum"),
                                row.get("installed_by"),
                                row.get("installed_on"),
                                row.get("execution_time"),
                                row.get("success")
                        );
                    }
                }
            } finally {
                try (Connection conn = dataSource.getConnection();
                     java.sql.Statement st = conn.createStatement()) {
                    if (originalWikiImgCollation != null && !originalWikiImgCollation.isBlank()) {
                        st.execute("ALTER TABLE wiki_images MODIFY COLUMN media_asset_id CHAR(36) CHARACTER SET utf8mb4 COLLATE " + originalWikiImgCollation + " NULL");
                    }
                    if (originalSchemaCollation != null && !originalSchemaCollation.isBlank()) {
                        st.execute("ALTER DATABASE `" + currentSchema + "` CHARACTER SET utf8mb4 COLLATE " + originalSchemaCollation);
                    }
                } catch (Exception ignored) {
                }
                for (Map<String, Object> row : untaggedPreExisting) {
                    jdbcTemplate.update(
                            "UPDATE media_assets SET client_tag = ? WHERE id = ?",
                            row.get("client_tag"), row.get("id")
                    );
                }
            }

            // Verify transitioned legacy packages are SUPERSEDED with purge_after IS NULL (no accidental purge!)
            for (UUID legacyId : List.of(legacyV2NullLayoutVidId, legacyV1NullLayoutVidId, legacyV2AudId, legacyV1AudId)) {
                Map<String, Object> pkgRow = jdbcTemplate.queryForMap(
                        "SELECT status, purge_after FROM media_hls_track_packages WHERE id = ?", legacyId.toString()
                );
                assertThat(pkgRow.get("status")).isEqualTo("SUPERSEDED");
                assertThat(pkgRow.get("purge_after")).as("Legacy retired package must keep purge_after NULL").isNull();
            }
            // Verify valid Gen 3 video + audio packages remained READY and untouched!
            assertThat(trackPackageAdapter.findById(gen3VidPkgId).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(gen3AudPkgId).orElseThrow().status()).isEqualTo("READY");

            // Verify stale replacement cancelled, 3 COMPLETED sessions untouched, 7 sessions honestly closed
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM screen_entry_video_replacements WHERE id = ?", String.class, staleReplId.toString()))
                    .isEqualTo("CANCELLED");
            for (UUID doneId : sCompletedUntouched) {
                assertThat(jdbcTemplate.queryForObject("SELECT status FROM media_upload_sessions WHERE id = ?", String.class, doneId.toString()))
                        .isEqualTo("COMPLETED");
            }
            Map<String, Object> sCompRow = jdbcTemplate.queryForMap(
                    "SELECT status, cleanup_status, cleanup_error_detail FROM media_upload_sessions WHERE id = ?", sCompleting.toString()
            );
            assertThat(sCompRow.get("status")).isEqualTo("ABORTED");
            assertThat(sCompRow.get("cleanup_status")).isEqualTo("PENDING");
            assertThat((String) sCompRow.get("cleanup_error_detail")).isEqualTo("RETIRED_UPLOAD_WORKFLOW_PENDING_AUTHORIZED_CLOUD_CLEANUP");
            for (UUID uninitId : List.of(sAllocR2, sAllocB2)) {
                Map<String, Object> row = jdbcTemplate.queryForMap(
                        "SELECT status, cleanup_status, cleanup_error_detail FROM media_upload_sessions WHERE id = ?", uninitId.toString()
                );
                assertThat(row.get("status")).isEqualTo("ABORTED");
                assertThat(row.get("cleanup_status")).isEqualTo("NONE");
                assertThat((String) row.get("cleanup_error_detail")).isEqualTo("RETIRED_UPLOAD_WORKFLOW_NO_REMOTE_UPLOAD_INITIATED");
            }
            for (UUID pendId : sAbortedPendingB2) {
                assertThat(jdbcTemplate.queryForObject("SELECT cleanup_status FROM media_upload_sessions WHERE id = ?", String.class, pendId.toString()))
                        .isEqualTo("PENDING");
            }

            // Verify business data preserved 100%
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM screen_entries WHERE id = ?", String.class, entryLegacyId.toString()))
                    .isEqualTo("PUBLISHED");
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM screen_entry_audio_tracks WHERE screen_entry_id = ?", Integer.class, entryLegacyId.toString()))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM screen_entry_subtitles WHERE screen_entry_id = ?", Integer.class, entryLegacyId.toString()))
                    .isEqualTo(1);

            // F. Post-transition 4K-only immutable HLS regeneration on the preserved published episode (V115 NULL current_package_id!)
            var regenReq = contractService.requestInitialImmutablePublication(
                    new com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest(
                            videoAssetId, List.of("2160p"),
                            HlsEncodingProfile.EFFICIENT_H264_V1.id(),
                            "ret02-caseI-regen-" + UUID.randomUUID().toString().substring(0, 8)
                    )
            );
            assertThat(regenReq.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

            ClaimedVideoPackagingLease regenLease = claimJobUseCase.claimNext(
                    "worker-ret02-caseI", Duration.ofMinutes(15),
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                    8, MediaVideoPackagingMode.HYBRID
            ).orElseThrow();
            assertThat(regenLease.jobId()).isEqualTo(regenReq.jobId());
            assertThat(regenLease.packageId()).as("V115 canonical lease has NULL currentPackageId").isNull();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_video_hls_packages WHERE asset_id = ?", Integer.class, videoAssetId.toString()
            )).as("V115 canonical lease must insert ZERO rows into legacy media_video_hls_packages").isZero();

            MediaHlsVideoRendition regen4k = saveVerifiedRendition(videoAssetId, videoVerId, "2160p", 1_700_000_000L);
            fakeStorage.seedRenditionObjects(regen4k, regen4k.parsedAuthoritativeInventory().orElseThrow());
            ReceiptProductionResult regenReceipt = remoteVerificationService.produceReceipt(regen4k, false, () -> false);
            assertThat(regenReceipt.isVerified()).isTrue();

            UUID newVidPkgId = UUID.randomUUID();
            UUID newVidPkgUuid = UUID.randomUUID();
            StorageKey newVidPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, newVidPkgUuid, HlsStorageKeyFormat.V2
            );
            String regenTok = "job:" + regenReq.jobId() + ":g1";
            publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                    videoAssetId, regenReq.jobId(), null, "worker-ret02-caseI", 1L, videoVerId, 1,
                    new TrackPackageRecord(
                            newVidPkgId, videoAssetId, videoVerId, 1, newVidPkgUuid, HlsPackageMode.VIDEO_ONLY,
                            HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                            newVidPfx.value(), newVidPfx.value() + "master.m3u8", null, null, 8, null, null, null,
                            null, null, 0L, 0, "PROCESSING", T0, null, null, "efficient-h264-v1", "slow",
                            HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
                    ),
                    List.of(new RenditionAttachmentSpec(regen4k.getId(), 0)), regenTok, List.of()
            );
            TrackPackageRecord sealedRegenVid = new TrackPackageRecord(
                    newVidPkgId, videoAssetId, videoVerId, 1, newVidPkgUuid, HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                    newVidPfx.value(), newVidPfx.value() + "master.m3u8", "c".repeat(64), null, 8, 21.64, null, null,
                    buildSharedRenditionsJson(HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow", List.of(regen4k)),
                    "{\"jobId\":\"" + regenReq.jobId() + "\"}", 512L, 1 + regen4k.getObjectCount(), "PROCESSING", T0, T0.plusSeconds(5), null,
                    "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
            );
            publicationUseCase.sealVerifiedCandidateVideoPackage(
                    videoAssetId, regenReq.jobId(), null, "worker-ret02-caseI", 1L, videoVerId, 1,
                    newVidPkgId, sealedRegenVid, List.of(new RenditionAttachmentSpec(regen4k.getId(), 0)), regenTok, List.of()
            );

            UUID newAudPkgId = UUID.randomUUID();
            UUID newAudPkgUuid = UUID.randomUUID();
            StorageKey newAudPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.AUDIO_ONLY, audioV2AssetId, 1, newAudPkgUuid, HlsStorageKeyFormat.V2
            );
            TrackPackageRecord stagedRegenAud = new TrackPackageRecord(
                    newAudPkgId, audioV2AssetId, audioV2VerId, 1, newAudPkgUuid, HlsPackageMode.AUDIO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                    newAudPfx.value(), newAudPfx.value() + "playlist.m3u8", "b".repeat(64),
                    newVidPkgId, 8, 21.64, 48000, 2, "{\"audio\":{\"bandwidth\":128000}}", "{}", 1_500_000L, 5,
                    "PROCESSING", T0, T0.plusSeconds(8), null, null, null,
                    HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
            );
            publicationUseCase.stageVerifiedCandidateAudioPackage(
                    videoAssetId, regenReq.jobId(), null, "worker-ret02-caseI", 1L, videoVerId, 1,
                    newVidPkgId, audioV2AssetId, audioV2VerId, 1, HlsStorageDestination.PUBLIC_HLS, stagedRegenAud, List.of()
            );

            ActivationResult regenActivated = publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                    videoAssetId, regenReq.jobId(), null, "worker-ret02-caseI", 1L, videoVerId, 1,
                    null, null, newVidPkgId, sealedRegenVid,
                    List.of(new RenditionAttachmentSpec(regen4k.getId(), 0)),
                    Map.of(regen4k.getId(), regenReceipt.receipt()), regenTok,
                    List.of(new CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate(
                            newAudPkgId, audioV2AssetId, audioV2VerId, 1, HlsStorageDestination.PUBLIC_HLS, stagedRegenAud
                    )),
                    List.of()
            );
            assertThat(regenActivated.activeVideoPackage().id()).isEqualTo(newVidPkgId);
            assertThat(jobAdapter.findById(regenReq.jobId()).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_video_hls_packages WHERE asset_id = ?", Integer.class, videoAssetId.toString()
            )).isZero();

            assertThat(playbackContractService.composeAuthorizedMasterPlaylist(legacyPlaybackReq))
                    .isPresent().get().asString()
                    .contains(regen4k.getRenditionPrefix().value())
                    .contains(stagedRegenAud.entryManifestKey());

            System.out.printf("RETIREMENT02_FINAL01_CASE_I: PASS (V116 gate fails closed, V114->V115 CHECK verified, dryRun=%d targets, countMismatchRollback=PASS, midTxRollback=PASS, committed=%d+%d+%d+%d+%d, idempotentRepeat=0, purgeAfter=NULL, gen3Preserved=PASS, regenPlayable=PASS)%n",
                    dryRunTargetCount, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc);
        } finally {
            try (Connection conn = dataSource.getConnection();
                 java.sql.Statement st = conn.createStatement()) {
                st.execute("DROP TRIGGER IF EXISTS " + testFailTrigger);
                st.execute("DROP PROCEDURE IF EXISTS sp_ms08_legacy_video_retirement_transition");
            } catch (Exception ignored) {
            }
            for (UUID sid : createdSessionIds) {
                jdbcTemplate.update("DELETE FROM media_upload_sessions WHERE id = ?", sid.toString());
            }
            for (UUID aid : createdAllocIds) {
                jdbcTemplate.update("DELETE FROM media_storage_key_allocations WHERE id = ?", aid.toString());
            }
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE screen_entry_id = ?", entryLegacyId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_subtitles WHERE screen_entry_id = ?", entryLegacyId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id = ?", entryLegacyId.toString());
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id IN (?, ?)", entryLegacyId.toString(), entryGen3Id.toString());
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id IN (?, ?)", titleLegacyId.toString(), titleGen3Id.toString());
        }
    }

    // =========================================================================
    // CASE J — AUDIT-FIX01: V116 Composite Index EXPLAIN, Long-Duration Receipt
    //          Expiry & Refresh Activation, and Terminal Candidate/Audio Cleanup
    // =========================================================================

    @Test
    @Order(10)
    @DisplayName("CASE J (AUDIT-FIX01): V116 index EXPLAIN, long-duration receipt expiry/refresh activation, and terminal candidate/audio cleanup preserving shared refs")
    void caseJAuditFix01V116IndexExplainReceiptRefreshAndCandidateCleanup() {
        // J1 — V116 composite index real MySQL EXPLAIN & targeted PROCESSING audio query
        UUID sampleTargetVideoPkgId = null;
        UUID sampleReadyAudioPkgId = null;
        UUID sampleProcessingAudioPkgId = null;
        for (int i = 0; i < 12; i++) {
            UUID vidAssetId = UUID.randomUUID();
            UUID vidVerId = UUID.randomUUID();
            seedAssetVersion(vidAssetId, vidVerId, "VIDEO", "PUBLIC", SOURCE_SHA, "auditfix01-j1-vid-" + i);
            UUID audAssetId = UUID.randomUUID();
            UUID audVerId = UUID.randomUUID();
            seedAssetVersion(audAssetId, audVerId, "AUDIO", "PRIVATE", AUDIO_SHA, "auditfix01-j1-aud-" + i);

            UUID vidPkgId = insertVideoTrackPackageRaw(
                    vidAssetId, vidVerId, "READY", "SHARED_IMMUTABLE_RENDITIONS", null, null, 512L
            );
            UUID readyAudioId = insertAudioTrackPackageRaw(
                    audAssetId, audVerId, "PRIVATE_HLS", vidPkgId, 21.64, 8, 1_500_000L
            );
            UUID processingAudioId = insertAudioTrackPackageWithStatusRaw(
                    audAssetId, audVerId, "PRIVATE_HLS", vidPkgId, 21.64, 8, 1_500_000L, "PROCESSING"
            );
            if (i == 0) {
                sampleTargetVideoPkgId = vidPkgId;
                sampleReadyAudioPkgId = readyAudioId;
                sampleProcessingAudioPkgId = processingAudioId;
            }
        }
        jdbcTemplate.execute("ANALYZE TABLE media_hls_track_packages");

        String readyExplainSql = "EXPLAIN SELECT * FROM media_hls_track_packages "
                + "WHERE target_video_package_id = ? AND package_mode = 'AUDIO_ONLY' AND status = 'READY' "
                + "ORDER BY created_at ASC";
        List<Map<String, Object>> readyExplainRows = jdbcTemplate.queryForList(
                readyExplainSql, sampleTargetVideoPkgId.toString()
        );
        assertExplainUsesIndex("V116_READY_AUDIO_BY_TARGET_VIDEO", readyExplainRows, "idx_hls_track_pkg_target_video");

        String processingExplainSql = "EXPLAIN SELECT * FROM media_hls_track_packages "
                + "WHERE target_video_package_id = ? AND package_mode = 'AUDIO_ONLY' AND status = 'PROCESSING' "
                + "ORDER BY created_at ASC";
        List<Map<String, Object>> processingExplainRows = jdbcTemplate.queryForList(
                processingExplainSql, sampleTargetVideoPkgId.toString()
        );
        assertExplainUsesIndex("V116_PROCESSING_AUDIO_BY_TARGET_VIDEO", processingExplainRows, "idx_hls_track_pkg_target_video");

        List<TrackPackageRecord> processingMatches =
                trackPackageAdapter.findProcessingAudioPackagesTargetingVideoPackage(sampleTargetVideoPkgId);
        assertThat(processingMatches)
                .extracting(TrackPackageRecord::id)
                .containsExactly(sampleProcessingAudioPkgId)
                .doesNotContain(sampleReadyAudioPkgId);

        // J2 — Long-duration receipt expiry (>120m encode) fails closed without mutating DB; refreshed receipt activates atomically
        ActivationFixture receiptFixture = createActivationFixture("auditfix01-caseJ-receipt", true);
        RemoteVerificationReceipt freshReceipt = receiptFixture.r4kReceipt();
        RemoteVerificationReceipt expiredReceipt = new RemoteVerificationReceipt(
                freshReceipt.renditionId(),
                freshReceipt.expectedPersistenceVersion(),
                freshReceipt.storageProviderId(),
                freshReceipt.storageBucketName(),
                freshReceipt.verifiedPrefix(),
                freshReceipt.verifiedInventoryDigestSha256(),
                freshReceipt.verifiedPlaylistSha256(),
                freshReceipt.verifiedInitSegmentSha256(),
                freshReceipt.verifiedObjectCount(),
                freshReceipt.verifiedTotalBytes(),
                freshReceipt.playlistVerifiedPresent(),
                freshReceipt.allSegmentsVerifiedPresent(),
                freshReceipt.immutableIntegrityVerified(),
                T0.minus(Duration.ofMinutes(150)),
                T0.minus(Duration.ofMinutes(135))
        );

        Throwable expiredThrown = catchThrowable(() -> publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                receiptFixture.videoAssetId, receiptFixture.jobId, receiptFixture.attemptPackageId,
                receiptFixture.workerId, receiptFixture.leaseGeneration, receiptFixture.videoVerId, 1,
                receiptFixture.p1Id, receiptFixture.p1Version, receiptFixture.p2Id, receiptFixture.p2ReadyState,
                List.of(new RenditionAttachmentSpec(receiptFixture.r4k.getId(), 0),
                        new RenditionAttachmentSpec(receiptFixture.r1080.getId(), 1)),
                Map.of(receiptFixture.r4k.getId(), expiredReceipt),
                receiptFixture.reservationToken, Set.of(receiptFixture.audioAssetId), true, List.of()
        ));
        assertThat(expiredThrown)
                .isInstanceOf(CompleteVerifiedIncrementalHlsPublicationUseCase.RemoteReceiptExpiredBeforeActivationException.class);
        assertFullPreActivationStateIntact(receiptFixture);

        ActivationResult activatedAfterRefresh = publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                receiptFixture.videoAssetId, receiptFixture.jobId, receiptFixture.attemptPackageId,
                receiptFixture.workerId, receiptFixture.leaseGeneration, receiptFixture.videoVerId, 1,
                receiptFixture.p1Id, receiptFixture.p1Version, receiptFixture.p2Id, receiptFixture.p2ReadyState,
                List.of(new RenditionAttachmentSpec(receiptFixture.r4k.getId(), 0),
                        new RenditionAttachmentSpec(receiptFixture.r1080.getId(), 1)),
                Map.of(receiptFixture.r4k.getId(), freshReceipt),
                receiptFixture.reservationToken, Set.of(receiptFixture.audioAssetId), true, List.of()
        );
        assertThat(activatedAfterRefresh.activeVideoPackage().id()).isEqualTo(receiptFixture.p2Id);
        assertThat(trackPackageAdapter.findById(receiptFixture.p2Id).orElseThrow().status()).isEqualTo("READY");
        assertThat(trackPackageAdapter.findById(receiptFixture.p1Id).orElseThrow().status()).isEqualTo("SUPERSEDED");
        assertThat(trackPackageAdapter.findById(receiptFixture.a1Id).orElseThrow().targetVideoPackageId())
                .isEqualTo(receiptFixture.p2Id);
        assertThat(jobAdapter.findById(receiptFixture.jobId).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        Integer r4kRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_video_renditions WHERE asset_id = ? AND quality_tier = '2160p'",
                Integer.class, receiptFixture.videoAssetId.toString()
        );
        assertThat(r4kRows).isEqualTo(1);

        // J3 — Terminal cleanup abandons job-owned PROCESSING video + targeting AUDIO_ONLY and releases IN_PROGRESS refs,
        // while preserving READY P1, A1 -> P1, and P1's ACTIVE_PACKAGE ref to shared R4K
        ActivationFixture cleanupFixture = createActivationFixture("auditfix01-caseJ-cleanup", true);
        assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(cleanupFixture.p2Id))
                .hasSize(1)
                .allMatch(ref -> ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);

        jdbcTemplate.update(
                "UPDATE media_hls_track_packages SET artifacts_manifest_json = ? WHERE id = ?",
                "{\"jobId\":\"" + cleanupFixture.jobId + "\"}",
                cleanupFixture.p2Id.toString()
        );
        UUID pendingAudioPkgId = insertAudioTrackPackageWithStatusRaw(
                cleanupFixture.audioAssetId, cleanupFixture.audioVerId, "PRIVATE_HLS",
                cleanupFixture.p2Id, 21.64, 8, 1_800_000L, "PROCESSING"
        );

        publicationUseCase.abandonJobOwnedProcessingCandidates(
                cleanupFixture.videoAssetId, cleanupFixture.jobId, null, "AUDIT_FIX01_TERMINAL_CLEANUP"
        );

        TrackPackageRecord abandonedVideo = trackPackageAdapter.findById(cleanupFixture.p2Id).orElseThrow();
        assertThat(abandonedVideo.status()).isEqualTo("ABANDONED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT purge_after FROM media_hls_track_packages WHERE id = ?",
                Timestamp.class, cleanupFixture.p2Id.toString()
        )).isNotNull();

        TrackPackageRecord abandonedAudio = trackPackageAdapter.findById(pendingAudioPkgId).orElseThrow();
        assertThat(abandonedAudio.status()).isEqualTo("ABANDONED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT purge_after FROM media_hls_track_packages WHERE id = ?",
                Timestamp.class, pendingAudioPkgId.toString()
        )).isNotNull();

        assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(cleanupFixture.p2Id)).isEmpty();
        assertThat(trackPackageAdapter.findById(cleanupFixture.p1Id).orElseThrow().status()).isEqualTo("READY");
        assertThat(trackPackageAdapter.findById(cleanupFixture.a1Id).orElseThrow().status()).isEqualTo("READY");
        assertThat(trackPackageAdapter.findById(cleanupFixture.a1Id).orElseThrow().targetVideoPackageId())
                .isEqualTo(cleanupFixture.p1Id);

        List<MediaHlsPackageRenditionRef> r4kRefs = renditionAdapter.findRefsByRenditionId(cleanupFixture.r4k.getId());
        assertThat(r4kRefs)
                .filteredOn(ref -> ref.refRole() == HlsPackageRenditionRefRole.ACTIVE_PACKAGE
                        && cleanupFixture.p1Id.equals(ref.packageId()))
                .hasSize(1);
        assertThat(r4kRefs)
                .noneMatch(ref -> cleanupFixture.p2Id.equals(ref.packageId()));

        System.out.println("AUDIT_FIX01_CASE_J: PASS (V116 EXPLAIN READY+PROCESSING verified, expiredReceiptRejected=PASS, refreshedActivation=PASS, duplicate4k=0, abandonedVideoAndAudio=PASS, sharedP1RefPreserved=PASS)");
    }

    private void assertExplainUsesIndex(String label, List<Map<String, Object>> rows, String expectedIndex) {
        assertThat(rows).as(label + " EXPLAIN must return at least one row").isNotEmpty();
        boolean matched = false;
        for (Map<String, Object> row : rows) {
            String possibleKeys = String.valueOf(row.get("possible_keys"));
            String chosenKey = String.valueOf(row.get("key"));
            System.out.printf("AUDIT_FIX01_EXPLAIN[%s]: table=%s type=%s key=%s possible_keys=%s rows=%s extra=%s%n",
                    label, row.get("table"), row.get("type"), chosenKey,
                    possibleKeys, row.get("rows"), row.get("Extra"));
            if (possibleKeys.contains(expectedIndex) && expectedIndex.equals(chosenKey)) {
                matched = true;
            }
        }
        assertThat(matched)
                .as(label + " EXPLAIN must have possible_keys containing and key equal to " + expectedIndex)
                .isTrue();
    }

    private void assertP2AbortCount(
            String schema, int expectedVid, int expectedAud, int expectedRepl, int expectedSess, int expectedAlloc,
            int expectedViolationCount, String description
    ) {
        Throwable ex = catchThrowable(() -> jdbcTemplate.queryForList(
                "CALL sp_ms08_legacy_video_retirement_transition(?, ?, ?, ?, ?, ?, 0, 1)",
                schema, expectedVid, expectedAud, expectedRepl, expectedSess, expectedAlloc
        ));
        assertThat(ex).as(description).isNotNull();
        SQLException sqlEx = findSqlException(ex);
        assertThat((Object) sqlEx).as(description + " must throw SQLException").isNotNull();
        assertThat(sqlEx.getSQLState()).as(description + " SQLSTATE").isEqualTo("45000");
        assertThat(sqlEx.getMessage())
                .as(description + " message")
                .contains("MS08_RET02_ABORT: non-Screen assets on retired/local providers count=" + expectedViolationCount);
    }

    private void deleteTempSessionsAndAllocs(List<UUID> sessionIds, List<UUID> allocIds) {
        for (UUID sid : sessionIds) {
            jdbcTemplate.update("DELETE FROM media_upload_sessions WHERE id = ?", sid.toString());
        }
        for (UUID aid : allocIds) {
            jdbcTemplate.update("DELETE FROM media_storage_key_allocations WHERE id = ?", aid.toString());
        }
    }

    private void deleteTempAsset(UUID assetId) {
        String s = assetId.toString();
        jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", s);
        jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", s);
        createdAssetIds.remove(assetId);
    }

    private void seedAssetVersionWithProviderAndStatus(
            UUID assetId, UUID verId, String mediaType, String visibility, String status,
            String provider, ContentHash sha, String tag
    ) {
        createdAssetIds.add(assetId);
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?)
                """, assetId.toString(), mediaType, visibility, status, tag, ts, ts);
        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, content_hash, content_hash_status, size_bytes, mime_type,
                    storage_provider_id, storage_key, original_filename, created_at
                ) VALUES (?, ?, 1, ?, 'SERVER_COMPUTED', 1825810177, ?, ?, ?, 'ep.mp4', ?)
                """, verId.toString(), assetId.toString(), sha.value(),
                "AUDIO".equals(mediaType) ? "audio/mp4" : ("IMAGE".equals(mediaType) ? "image/png" : "video/mp4"),
                provider, "opt04b/" + (tag != null ? tag : assetId) + ".mp4", ts);
    }

    private UUID seedSessionAndAlloc(
            List<UUID> sessionIds, List<UUID> allocIds, UUID entryId,
            String provider, String consumerCtx, String sessionStatus, String cleanupStatus,
            String providerUploadId, String allocStatus, UUID registeredAssetId, Timestamp ts
    ) {
        return seedSessionAndAllocWithTarget(
                sessionIds, allocIds, entryId, provider, consumerCtx, "SCREEN_ENTRY",
                sessionStatus, cleanupStatus, providerUploadId, allocStatus, registeredAssetId, ts
        );
    }

    private UUID seedSessionAndAllocWithTarget(
            List<UUID> sessionIds, List<UUID> allocIds, UUID entryId,
            String provider, String consumerCtx, String targetEntityType, String sessionStatus, String cleanupStatus,
            String providerUploadId, String allocStatus, UUID registeredAssetId, Timestamp ts
    ) {
        UUID sid = UUID.randomUUID();
        UUID aid = UUID.randomUUID();
        sessionIds.add(sid);
        allocIds.add(aid);
        String bucket = "b2".equals(provider) ? "kiemlai-b2" : "kiemlai-movie";
        String key = "legacy/" + provider + "/" + sid + ".mp4";
        Timestamp completedAt = "COMPLETED".equals(sessionStatus) ? ts : null;
        jdbcTemplate.update("""
                INSERT INTO media_storage_key_allocations (
                    id, storage_provider_id, storage_bucket_name, storage_key, allocation_status,
                    allocated_by_type, allocated_by_id, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, ?, ?, 'UPLOAD_SESSION', ?, ?, ?, 0)
                """, aid.toString(), provider, bucket, key, allocStatus, sid.toString(), ts, ts);
        jdbcTemplate.update("""
                INSERT INTO media_upload_sessions (
                    id, initiator_principal_id, consumer_context, target_entity_type, target_entity_id,
                    idempotency_key, media_type, declared_mime_type, declared_size_bytes,
                    storage_provider_id, storage_bucket_name, storage_key, storage_allocation_id,
                    provider_upload_id, part_size_bytes, expected_part_count, declared_content_hash,
                    original_filename, client_tag, status, expires_at, registered_asset_id,
                    cleanup_status, cleanup_retry_count, created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, 'admin', ?, ?, ?, ?, 'VIDEO', 'video/mp4', 1048576,
                          ?, ?, ?, ?, ?, 26214400, 1, ?, 'legacy.mp4', 'screen-video', ?, ?, ?,
                          ?, 0, ?, ?, ?, 0)
                """, sid.toString(), consumerCtx, targetEntityType, entryId.toString(), "caseI-" + sid.toString().substring(0, 12),
                provider, bucket, key, aid.toString(), providerUploadId, SOURCE_SHA.value(),
                sessionStatus, Timestamp.from(T0.plusSeconds(3600)),
                registeredAssetId != null ? registeredAssetId.toString() : null,
                cleanupStatus, ts, ts, completedAt);
        return sid;
    }

    private UUID insertVideoTrackPackageRawWithCustomPrefix(
            UUID assetId, UUID verId, String status, String storageLayout, String prefix, long sizeBytes
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, storage_layout,
                    duration_seconds, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                          ?, ?, ?, NULL, 6, 'compat-h264-v1', 'veryfast', ?, 21.64,
                          '[]', '[]', ?, 4, ?, ?, ?, ?, ?, 0)
                """, pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", INIT_SHA.value(), storageLayout, sizeBytes, status, ts, ts, ts, ts);
        return pkgId;
    }

    private UUID insertAudioTrackPackageRawWithCustomPrefix(
            UUID audioAssetId, UUID audioVerId, String destination, UUID targetVideoPkgId, String prefix, long sizeBytes
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String bucket = "PRIVATE_HLS".equals(destination) ? "kiemlai-hls-private" : "kiemlai-hls-public";
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                    sample_rate_hz, channels, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', ?, 'r2-hls', ?,
                          ?, ?, ?, ?, 6, 'compat-h264-v1', 'veryfast', 21.64,
                          48000, 2, '{"audio":{"kbps":128,"peakBps":148000,"avgBps":128000}}', '[]', ?, 5,
                          'READY', ?, ?, ?, ?, 0)
                """, pkgId.toString(), audioAssetId.toString(), audioVerId.toString(), pkgUuid.toString(),
                destination, bucket, prefix, prefix + "playlist.m3u8", INIT_SHA.value(),
                targetVideoPkgId.toString(), sizeBytes, ts, ts, ts, ts);
        return pkgId;
    }

    private static String loadTrackedTransitionProcedureSql() throws Exception {
        java.nio.file.Path sqlPath = java.nio.file.Path.of("tools/db/ms08-legacy-video-retirement-transition.sql");
        String content = java.nio.file.Files.readString(sqlPath, StandardCharsets.UTF_8);
        int startIdx = content.indexOf("CREATE PROCEDURE sp_ms08_legacy_video_retirement_transition(");
        int endIdx = content.indexOf("END$$", startIdx);
        assertThat(startIdx).isGreaterThan(0);
        assertThat(endIdx).isGreaterThan(startIdx);
        return content.substring(startIdx, endIdx + "END".length());
    }

    // =========================================================================
    // Fixture & Assertion Helpers
    // =========================================================================

    private boolean runCompetingActivation(CyclicBarrier barrier, ActivationFixture f, String workerId) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try {
            publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                    f.videoAssetId, f.jobId, f.attemptPackageId, workerId, f.leaseGeneration,
                    f.videoVerId, 1, f.p1Id, f.p1Version, f.p2Id, f.p2ReadyState,
                    List.of(new RenditionAttachmentSpec(f.r4k.getId(), 0), new RenditionAttachmentSpec(f.r1080.getId(), 1)),
                    Map.of(f.r4k.getId(), f.r4kReceipt), f.reservationToken, Set.of(f.audioAssetId), true, List.of()
            );
            return true;
        } catch (StalePackagingLeaseException | IllegalStateException | CannotAcquireLockException expectedConflict) {
            return false;
        }
    }

    private void assertFullPreActivationStateIntact(ActivationFixture f) {
        inFreshTransaction(() -> {
            assertThat(trackPackageAdapter.findById(f.p1Id).orElseThrow().status()).isEqualTo("READY");
            assertThat(trackPackageAdapter.findById(f.p2Id).orElseThrow().status()).isEqualTo("PROCESSING");
            assertThat(trackPackageAdapter.findById(f.a1Id).orElseThrow().targetVideoPackageId()).isEqualTo(f.p1Id);

            List<MediaHlsPackageRenditionRef> p1Refs = renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p1Id);
            assertThat(p1Refs).hasSize(1);
            assertThat(p1Refs.get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE);

            List<MediaHlsPackageRenditionRef> p2Refs = renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(f.p2Id);
            assertThat(p2Refs).hasSize(1);
            assertThat(p2Refs.get(0).renditionId()).isEqualTo(f.r4k.getId());
            assertThat(p2Refs.get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);

            assertThat(trackPackageAdapter.findAudioBindingHistoryByToVideoPackageId(f.p2Id)).isEmpty();
            assertThat(jobAdapter.findById(f.jobId).orElseThrow().getStatus())
                    .isEqualTo(MediaVideoPackagingJobStatus.LEASED);
            assertThat(f.attemptPackageId).isNull();
            Integer legacyTrackingRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_video_hls_packages WHERE asset_id = ?",
                    Integer.class, f.videoAssetId.toString()
            );
            assertThat(legacyTrackingRows).isZero();
        });
    }

    private void inFreshTransaction(Runnable action) {
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> action.run());
    }

    private record ActivationFixture(
            UUID videoAssetId,
            UUID videoVerId,
            UUID audioAssetId,
            UUID audioVerId,
            UUID p1Id,
            long p1Version,
            UUID a1Id,
            MediaHlsVideoRendition r4k,
            MediaHlsVideoRendition r1080,
            RemoteVerificationReceipt r4kReceipt,
            UUID jobId,
            String idempotencyKey,
            String workerId,
            UUID attemptPackageId,
            long leaseGeneration,
            String reservationToken,
            UUID p2Id,
            TrackPackageRecord p2ReadyState
    ) {
    }

    private ActivationFixture createActivationFixture(String tag, boolean stageP2) {
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        seedAssetVersion(videoAssetId, videoVerId, "VIDEO", "PUBLIC", SOURCE_SHA, tag + "-vid");

        UUID audioAssetId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        seedAssetVersion(audioAssetId, audioVerId, "AUDIO", "PRIVATE", AUDIO_SHA, tag + "-aud");

        MediaHlsVideoRendition r4k = saveVerifiedRendition(videoAssetId, videoVerId, "2160p", 1_700_000_000L);
        MediaHlsVideoRendition r1080 = saveVerifiedRendition(videoAssetId, videoVerId, "1080p", 700_000_000L);

        UUID p1Id = insertSharedVideoTrackPackage(videoAssetId, videoVerId, "READY", List.of(r4k), 512L);
        ownershipService.attachVerifiedRenditionsToPackage(
                videoAssetId, p1Id, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        TrackPackageRecord p1 = trackPackageAdapter.findById(p1Id).orElseThrow();

        // Compatible dependent PRIVATE AUDIO_ONLY package A1 targeting P1
        UUID a1Id = insertAudioTrackPackageRaw(audioAssetId, audioVerId, "PRIVATE_HLS", p1Id, 21.64, 8, 2_000_000L);

        // Enqueue incremental +1080p job via real contract service & claim it with real claim use case
        String idempKey = tag + "-idemp-" + UUID.randomUUID().toString().substring(0, 8);
        IncrementalJobRequestResultDTO req = contractService.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(videoAssetId, p1Id, p1.persistenceVersion(), List.of("1080p"), idempKey)
        );
        assertThat(req.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

        String workerId = "worker-" + tag.substring(tag.indexOf('-') + 1);
        ClaimedVideoPackagingLease lease = claimJobUseCase.claimNext(
                workerId, Duration.ofMinutes(15),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease.jobId()).isEqualTo(req.jobId());

        HlsIncrementalJobIntent intent = HlsIncrementalJobIntent.parseStrict(lease.incrementalIntentJson());
        String resToken = intent.reservationToken();

        // Produce a valid RemoteVerificationReceipt for R4K using fake storage + real remote verification service
        fakeStorage.seedRenditionObjects(r4k, r4k.parsedAuthoritativeInventory().orElseThrow());
        ReceiptProductionResult receiptRes = remoteVerificationService.produceReceipt(r4k, false, () -> false);
        assertThat(receiptRes.isVerified()).isTrue();

        // Stage P2 PROCESSING candidate + acquire IN_PROGRESS_PUBLICATION ref on R4K via real production service
        UUID p2Id = UUID.randomUUID();
        UUID p2Uuid = UUID.randomUUID();
        StorageKey p2Prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, p2Uuid, HlsStorageKeyFormat.V2
        );
        String p2RenditionsJson = buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow", List.of(r4k, r1080)
        );
        TrackPackageRecord p2Processing = new TrackPackageRecord(
                p2Id, videoAssetId, videoVerId, 1, p2Uuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", p2Prefix.value(), p2Prefix.value() + "master.m3u8", null,
                null, 8, null, null, null, null, null, 0L, 0, "PROCESSING", T0, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        if (stageP2) {
            publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                    videoAssetId, lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                    videoVerId, 1, p2Processing, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                    resToken, List.of()
            );
        }

        int logicalObjectCount = 1 + (r4k.getObjectCount() != null ? r4k.getObjectCount() : 0)
                + (r1080.getObjectCount() != null ? r1080.getObjectCount() : 0);
        TrackPackageRecord p2ReadyState = new TrackPackageRecord(
                p2Id, videoAssetId, videoVerId, 1, p2Uuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", p2Prefix.value(), p2Prefix.value() + "master.m3u8",
                ContentHash.of("9".repeat(64)).value(),
                null, 8, 21.64, null, null, p2RenditionsJson, "[]", 720L, logicalObjectCount, "READY", T0, T0, T0,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );

        return new ActivationFixture(
                videoAssetId, videoVerId, audioAssetId, audioVerId, p1Id, p1.persistenceVersion(),
                a1Id, r4k, r1080, receiptRes.receipt(), lease.jobId(), idempKey, workerId,
                lease.packageId(), lease.leaseGeneration(), resToken, p2Id, p2ReadyState
        );
    }

    private void seedAssetVersion(
            UUID assetId, UUID verId, String mediaType, String visibility, ContentHash sha, String tag
    ) {
        createdAssetIds.add(assetId);
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, ?, ?, ?)
                """, assetId.toString(), mediaType, visibility, tag, ts, ts);
        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, content_hash, content_hash_status, size_bytes, mime_type,
                    storage_provider_id, storage_key, original_filename, created_at
                ) VALUES (?, ?, 1, ?, 'SERVER_COMPUTED', 1825810177, ?, 'local-source', ?, 'ep.mp4', ?)
                """, verId.toString(), assetId.toString(), sha.value(),
                "AUDIO".equals(mediaType) ? "audio/mp4" : "video/mp4",
                "opt04b/" + tag + ".mp4", ts);
    }

    private UUID insertSharedVideoTrackPackage(
            UUID assetId, UUID verId, String status, List<MediaHlsVideoRendition> renditions, long manifestSizeBytes
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        String renditionsJson = buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow", renditions
        );
        int logicalObjectCount = Math.max(4, 1 + renditions.stream()
                .mapToInt(r -> r.getObjectCount() != null ? r.getObjectCount() : 0)
                .sum());
        Timestamp ts = Timestamp.from(T0);
        Timestamp supAt = "SUPERSEDED".equals(status) ? ts : null;
        Timestamp purgeAfter = "SUPERSEDED".equals(status) ? Timestamp.from(T0.plus(Duration.ofDays(7))) : null;
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, storage_layout,
                    duration_seconds, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, superseded_at, purge_after,
                    updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                          ?, ?, ?, NULL, 8, 'efficient-h264-v1', 'slow', 'SHARED_IMMUTABLE_RENDITIONS',
                          21.64, ?, '[]', ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", INIT_SHA.value(), renditionsJson, manifestSizeBytes,
                logicalObjectCount, status, ts, ts, "READY".equals(status) || "SUPERSEDED".equals(status) ? ts : null,
                supAt, purgeAfter, ts
        );
        return pkgId;
    }

    private UUID insertVideoTrackPackageRaw(
            UUID assetId, UUID verId, String status, String storageLayout,
            Instant supersededAt, Instant purgeAfter, long sizeBytes
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, storage_layout,
                    duration_seconds, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, superseded_at, purge_after,
                    updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                          ?, ?, ?, NULL, 8, 'efficient-h264-v1', 'slow', ?, 21.64,
                          '[]', '[]', ?, 4, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", INIT_SHA.value(), storageLayout, sizeBytes, status,
                ts, ts, "READY".equals(status) || "SUPERSEDED".equals(status) ? ts : null,
                supersededAt != null ? Timestamp.from(supersededAt) : null,
                purgeAfter != null ? Timestamp.from(purgeAfter) : null,
                ts
        );
        return pkgId;
    }

    private UUID insertAudioTrackPackageRaw(
            UUID audioAssetId, UUID audioVerId, String destination, UUID targetVideoPkgId,
            double durationSeconds, int segDur, long sizeBytes
    ) {
        return insertAudioTrackPackageWithStatusRaw(
                audioAssetId, audioVerId, destination, targetVideoPkgId,
                durationSeconds, segDur, sizeBytes, "READY"
        );
    }

    private UUID insertAudioTrackPackageWithStatusRaw(
            UUID audioAssetId, UUID audioVerId, String destination, UUID targetVideoPkgId,
            double durationSeconds, int segDur, long sizeBytes, String status
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioAssetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        String bucket = "PRIVATE_HLS".equals(destination) ? "kiemlai-hls-private" : "kiemlai-hls-public";
        Timestamp ts = Timestamp.from(T0);
        Timestamp readyAt = "READY".equals(status) ? ts : null;
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                    sample_rate_hz, channels, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', ?, 'r2-hls', ?,
                          ?, ?, ?, ?, ?, 'efficient-h264-v1', 'slow', ?,
                          48000, 2, '{"audio":{"kbps":128,"peakBps":148000,"avgBps":128000}}', '[]', ?, 5,
                          ?, ?, ?, ?, ?, 0)
                """,
                pkgId.toString(), audioAssetId.toString(), audioVerId.toString(), pkgUuid.toString(),
                destination, bucket, prefix, prefix + "playlist.m3u8", INIT_SHA.value(),
                targetVideoPkgId.toString(), segDur, durationSeconds, sizeBytes, status, ts, ts, readyAt, ts
        );
        return pkgId;
    }

    private MediaHlsVideoRendition saveVerifiedRendition(
            UUID assetId, UUID verId, String tier, long sizeBytes
    ) {
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlist = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey init = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        HlsRenditionObjectInventory inv = sampleInventory(sizeBytes);
        int width = "2160p".equals(tier) ? 3840 : ("1080p".equals(tier) ? 1920 : 1280);
        int height = "2160p".equals(tier) ? 1608 : ("1080p".equals(tier) ? 804 : 536);
        String codec = "2160p".equals(tier) ? "avc1.640033" : ("1080p".equals(tier) ? "avc1.640028" : "avc1.64001f");
        String level = "2160p".equals(tier) ? "5.1" : ("1080p".equals(tier) ? "4.0" : "3.1");
        long peak = "2160p".equals(tier) ? 8_500_000L : ("1080p".equals(tier) ? 3_200_000L : 1_600_000L);
        long avg = "2160p".equals(tier) ? 7_000_000L : ("1080p".equals(tier) ? 2_500_000L : 1_200_000L);

        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, verId, 1, SOURCE_SHA,
                tier, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlist, init, "att-" + tier, T0
        );
        r.markVerifiedAvailable("att-" + tier, new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, codec, width, height, 25.0, "High", level, 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(), peak, avg,
                inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(5)
        ), T0.plusSeconds(5));
        return renditionAdapter.save(r);
    }

    private void seedAcknowledgedRevocationScope(String scopeKey, String scopeType, long epoch) {
        createdOutboxScopeKeys.add(scopeKey);
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_revocation_outbox (
                    event_id, idempotency_key, scope_type, scope_key, scope_sequence, revoked_before_epoch,
                    status, attempt_count, next_attempt_at, acknowledged_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, ?, 1, ?, 'ACKNOWLEDGED', 1, ?, ?, ?, ?, 0)
                """,
                UUID.randomUUID().toString(), "ack-" + scopeKey, scopeType, scopeKey,
                epoch, ts, ts, ts, ts
        );
    }

    private void printAndAssertExplain(String label, String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
        assertThat(rows).isNotEmpty();
        for (Map<String, Object> row : rows) {
            System.out.printf("OPT04B_EXPLAIN[%s]: table=%s type=%s key=%s possible_keys=%s extra=%s%n",
                    label, row.get("table"), row.get("type"), row.get("key"),
                    row.get("possible_keys"), row.get("Extra"));
        }
    }

    private static Throwable catchThrowable(Runnable runnable) {
        try {
            runnable.run();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private static void assertMySqlError(String label, Throwable thrown, int expectedErrorCode, String expectedMessageToken) {
        assertThat(thrown).as(label + " must fail at MySQL engine level").isNotNull();
        assertThat(thrown).isInstanceOf(DataAccessException.class);
        SQLException sqlEx = findSqlException(thrown);
        assertThat((Object) sqlEx).as(label + " must carry root SQLException").isNotNull();
        assertThat(sqlEx.getErrorCode())
                .as(label + " MySQL vendor error code (actual message: " + sqlEx.getMessage() + ")")
                .isEqualTo(expectedErrorCode);
        assertThat(sqlEx.getMessage())
                .as(label + " constraint name")
                .contains(expectedMessageToken);
        System.out.printf("OPT04B_CONSTRAINT[%s]: PASS vendorCode=%d sqlState=%s matched=%s%n",
                label, sqlEx.getErrorCode(), sqlEx.getSQLState(), expectedMessageToken);
    }

    private static SQLException findSqlException(Throwable t) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlEx) {
                return sqlEx;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private static HlsRenditionObjectInventory sampleInventory(long totalBytes) {
        long p = 512L;
        long i = 1624L;
        long rem = totalBytes - p - i;
        long s1 = rem / 3L;
        long s2 = rem / 3L;
        long s3 = rem - s1 - s2;
        return HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", p, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", i, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", s1, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00002.m4s", s2, SEG2_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00003.m4s", s3, SEG3_SHA)
        ));
    }

    private static String buildSharedRenditionsJson(
            HlsEncodingProfile profile,
            int segDur,
            String effectivePreset,
            List<MediaHlsVideoRendition> orderedRenditions
    ) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"profile\":\"").append(profile.id())
                .append("\",\"segDur\":").append(segDur)
                .append(",\"preset\":\"").append(effectivePreset)
                .append("\",\"layout\":\"").append(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name())
                .append("\",\"video\":[");
        for (int i = 0; i < orderedRenditions.size(); i++) {
            MediaHlsVideoRendition r = orderedRenditions.get(i);
            if (i > 0) sb.append(',');
            String initName = r.getInitSegmentKey().value().substring(r.getRenditionPrefix().value().length());
            sb.append("{\"tier\":\"").append(r.getQualityTier())
                    .append("\",\"renditionId\":\"").append(r.getId())
                    .append("\",\"renditionPrefix\":\"").append(r.getRenditionPrefix().value())
                    .append("\",\"playlist\":\"playlist.m3u8")
                    .append("\",\"init\":\"").append(initName)
                    .append("\",\"w\":").append(r.getActualWidth())
                    .append(",\"h\":").append(r.getActualHeight())
                    .append(",\"fps\":").append(String.format(Locale.ROOT, "%.3f", r.getActualFrameRate()))
                    .append(",\"codecs\":\"").append(r.getActualCodecString())
                    .append("\",\"level\":\"").append(r.getActualH264Level())
                    .append("\",\"bandwidth\":").append(r.getPeakBitrateBps())
                    .append(",\"avgBandwidth\":").append(r.getAverageBitrateBps())
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static ContentHash sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return ContentHash.of(HexFormat.of().formatHex(md.digest(bytes)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
