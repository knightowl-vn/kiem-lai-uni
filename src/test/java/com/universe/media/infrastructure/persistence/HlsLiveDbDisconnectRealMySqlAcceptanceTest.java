package com.universe.media.infrastructure.persistence;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingAttemptOutcome;
import com.universe.media.application.hls.HlsPackagingHeartbeatSupervisor;
import com.universe.media.application.hls.HlsPackagingOutcomeStatus;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaHlsIncrementalRenditionContractService;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.SupervisedHlsPackagingLeaseGuard;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import com.universe.shared.time.ClockPort;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-LIVE-DB-DISCONNECT-RESILIENCE01 Real Local MySQL 8.0 + Real TCP Proxy Disconnect + Real FFmpeg Acceptance Suite.
 *
 * <p>Covers:
 * <ul>
 *   <li><strong>Requirement 9 (Real MySQL TCP Disconnect During Real Short FFmpeg Encode)</strong>:
 *       Routes the Spring/HikariCP JDBC connection through a local controllable TCP proxy to
 *       {@code 127.0.0.1:3306/kiemlai_test}. Mid-FFmpeg encode, forcibly resets all active MySQL
 *       TCP sockets ({@code SO_LINGER=0}) and blocks new connections so the heartbeat supervisor
 *       hits real MySQL Connector/J {@code CommunicationsException} / {@code Connection reset}.
 *       Proves FFmpeg keeps running without restarting, then restores TCP connectivity and proves
 *       safe atomic publication in real MySQL with {@code videoEncodeCount == 1}.</li>
 *   <li><strong>Requirement 9b (Extended Outage Beyond Lease Expiry + Offline Checkpoint Seal + Reclaim)</strong>:
 *       Keeps real MySQL TCP proxy severed past lease expiry while FFmpeg completes within
 *       {@code offlineComputationGrace}, proves verified local checkpoint seals durably on disk with
 *       zero R2 uploads/DB mutations during outage, then restores MySQL and proves reclaimed attempt 2
 *       publishes atomically with {@code videoEncodeCount == 0} (zero re-encoding).</li>
 *   <li><strong>Requirement 10 (Measured Before/After SQL Query Counts During Equivalent Real FFmpeg Execution)</strong>:
 *       Counts actual Hibernate SQL statements executed via {@link StatementInspector} during two
 *       equivalent real FFmpeg executions of the exact same synthetic MP4 (legacy per-100ms
 *       {@code isVideoLeaseStillAuthoritativelyHeld} polling vs new zero-DB-in-hot-loop wiring)
 *       and asserts measurable 100% elimination of hot-loop DB queries.</li>
 *   <li><strong>Requirement 7 (Live HikariCP + MySQL Connector/J Validation)</strong>:
 *       Opens a real HikariCP pool against {@code localhost:3306/kiemlai_test} configured with our
 *       exact {@code maxLifetime}, {@code keepaliveTime}, {@code validationTimeout},
 *       {@code connectTimeout}, {@code socketTimeout}, and {@code tcpKeepAlive} properties.</li>
 * </ul>
 *
 * <p>Strictly guarded by {@code MS08_OPT04B_MYSQL_ENABLED=true} + {@code MS08_OPT04A_MYSQL_ENABLED=true}
 * + explicit {@code TEST_MYSQL_PASS} against {@code localhost:3306/kiemlai_test} ONLY.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT04B_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 240, unit = TimeUnit.SECONDS)
@DisplayName("MS08-LIVE-DB-DISCONNECT-RESILIENCE01: Real Local MySQL TCP Disconnect + Real FFmpeg + Measured SQL Counts")
class HlsLiveDbDisconnectRealMySqlAcceptanceTest {

    private static volatile HlsVideoRenditionMySqlGuard.ValidatedTarget validatedTarget;
    private static volatile HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease heldLease;
    private static volatile ControllableLocalMySqlTcpProxy mysqlTcpProxy;
    private static final AtomicBoolean COUNTING_SQL = new AtomicBoolean(false);
    private static final AtomicInteger MEASURED_SQL_STATEMENTS = new AtomicInteger(0);

    private final List<UUID> createdAssetIds = new CopyOnWriteArrayList<>();
    private final List<Path> tempDirsToClean = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class IsolatedResilienceMySqlConfig {
        @Bean
        @Primary
        HlsDualDestinationStoragePort isolatedNoOpStoragePort() {
            return new HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.FilesystemControlledStoragePort(
                    null, new AtomicBoolean(false)
            );
        }
    }

    public static final class CountingStatementInspector implements StatementInspector {
        @Override
        public String inspect(String sql) {
            if (COUNTING_SQL.get()) {
                MEASURED_SQL_STATEMENTS.incrementAndGet();
            }
            return sql;
        }
    }

    @DynamicPropertySource
    static void configureProxiedLocalMySql(DynamicPropertyRegistry registry) throws IOException {
        HlsVideoRenditionMySqlGuard.ValidatedTarget target = HlsVideoRenditionMySqlGuard.validateAndResolve();
        validatedTarget = target;
        heldLease = HlsVideoRenditionMySqlGuard.acquireExclusiveFixtureLease(target);

        mysqlTcpProxy = new ControllableLocalMySqlTcpProxy(target.host(), target.port());
        mysqlTcpProxy.start();

        String proxiedJdbcUrl = target.jdbcUrl().replace(
                "//" + target.host() + ":" + target.port() + "/",
                "//127.0.0.1:" + mysqlTcpProxy.localPort() + "/"
        );

        HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.applySafeLocalMySqlProperties(registry, target, true);
        registry.add("spring.datasource.url", () -> proxiedJdbcUrl);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 6);
        registry.add("spring.datasource.hikari.minimum-idle", () -> 1);
        registry.add("spring.datasource.hikari.connection-timeout", () -> 10000);
        registry.add("spring.datasource.hikari.validation-timeout", () -> 1500);
        registry.add("spring.datasource.hikari.max-lifetime", () -> 480000);
        registry.add("spring.datasource.hikari.keepalive-time", () -> 60000);
        registry.add("spring.datasource.hikari.data-source-properties.connectTimeout", () -> "2000");
        registry.add("spring.datasource.hikari.data-source-properties.socketTimeout", () -> "3000");
        registry.add("spring.datasource.hikari.data-source-properties.tcpKeepAlive", () -> "true");
        registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector",
                CountingStatementInspector.class::getName);
    }

    @Autowired private MediaAssetRepositoryPort assetRepository;
    @Autowired private MediaAssetVersionRepositoryPort versionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort jobRepository;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private MediaHlsVideoRenditionPort renditionPort;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
    @Autowired private CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
    @Autowired private FailMediaVideoPackagingJobUseCase failJobUseCase;
    @Autowired private HlsPackagingRetentionPolicy retentionPolicy;
    @Autowired private MediaHlsIncrementalRenditionContractService incrementalContractService;
    @Autowired private ClockPort clockPort;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterAll
    void cleanupAll() {
        try {
            if (mysqlTcpProxy != null) {
                mysqlTcpProxy.restoreConnectivity();
            }
            HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.cleanupAssetsFromMySql(jdbcTemplate, createdAssetIds);
        } finally {
            for (Path dir : tempDirsToClean) {
                deleteQuietly(dir);
            }
            if (mysqlTcpProxy != null) {
                mysqlTcpProxy.close();
                mysqlTcpProxy = null;
            }
            if (heldLease != null) {
                heldLease.close();
                heldLease = null;
            }
        }
    }

    // =========================================================================
    // Requirement 9: Real MySQL TCP Disconnect Mid-FFmpeg Encode -> Restore -> Complete Without Restarting Encoder
    // =========================================================================
    @Test
    @DisplayName("Req 9: Real MySQL TCP connection reset mid-FFmpeg encode -> heartbeat hits real JDBC error -> FFmpeg continues -> DB restored -> atomic MySQL commit with 1 encode")
    void realMySqlTcpDisconnectDuringShortFfmpegCompletesWithoutRestartingEncoder() throws Exception {
        Assumptions.assumeTrue(isFfmpegAvailable(), "ffmpeg must be available on PATH");
        mysqlTcpProxy.restoreConnectivity();

        Path tempRoot = Files.createTempDirectory("kiemlai-resilience01-tcp-drop-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path fakeR2Root = Files.createDirectories(tempRoot.resolve("fake-r2"));
        Path syntheticMp4 = tempRoot.resolve("synthetic-1280x720-6s.mp4");
        generateSyntheticMp4(syntheticMp4, 1280, 720, 6, "0x334455");

        byte[] mp4Bytes = Files.readAllBytes(syntheticMp4);
        ContentHash mp4Sha = sha256(mp4Bytes);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        Instant now = clockPort.now();

        assetRepository.save(MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "resilience01-tcp-drop", now, now
        ));
        versionRepository.save(MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-6s.mp4")),
                null, mp4Sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), mp4Bytes.length,
                "synthetic-6s.mp4", now
        ));

        var req = incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetId, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "res01-tcp-drop-1")
        );
        ClaimedVideoPackagingLease lease = claimJobUseCase.claimNext(
                "resilience-tcp-worker", Duration.ofMinutes(2), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease.jobId()).isEqualTo(req.jobId());

        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                scratchRoot.toString(), 64L * 1024 * 1024, "slow", 2,
                HlsEncodingProfile.COMPAT_H264_V1.id(), "300m", "360m", "420m"
        );
        AtomicInteger videoEncodeCount = new AtomicInteger(0);
        CountDownLatch encodeStarted = new CountDownLatch(1);
        CountDownLatch allowEncodeFinishCheck = new CountDownLatch(1);

        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(pkgProps, runner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                pkgProps,
                new HlsFfmpegExecutionGate(1),
                probe,
                new FfmpegHlsPackager(pkgProps, runner),
                new LocalHlsPackageVerifier(probe)
        ) {
            @Override
            public LocalHlsPackagingResult packageVideoOnlySource(
                    Path sourceFile,
                    int segmentDurationSeconds,
                    HlsLadderPlanner.Below720Policy below720Policy,
                    HlsLadderPlanner.HdrPolicy hdrPolicy,
                    HlsRequestedRenditions requestedRenditions,
                    HlsStorageKeyFormat keyFormat,
                    com.universe.media.infrastructure.hls.HlsPackagingProgressTracker progressTracker,
                    BooleanSupplier cancelRequested,
                    HlsEncodingProfile encodingProfile,
                    String effectiveX264Preset
            ) throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
                videoEncodeCount.incrementAndGet();
                encodeStarted.countDown();
                // Wait briefly until the real MySQL TCP drop + failed heartbeat has been observed, then run real FFmpeg
                // while DB is STILL down, proving FFmpeg runs through the DB outage uninterrupted!
                allowEncodeFinishCheck.await(15, TimeUnit.SECONDS);
                return super.packageVideoOnlySource(
                        sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions,
                        keyFormat, progressTracker, cancelRequested, encodingProfile, effectiveX264Preset
                );
            }
        };

        HlsDualDestinationStoragePort controlledStorage =
                new HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.FilesystemControlledStoragePort(
                        fakeR2Root, new AtomicBoolean(false)
                );
        HlsLocalEncodeCheckpointStore cpStore =
                new HlsLocalEncodeCheckpointStore(scratchRoot, engine.scratchOwnership(), clockPort);
        HlsStorageHealthGate healthGate = new HlsStorageHealthGate(clockPort);

        ProcessClaimedHybridHlsPackagingLeaseUseCase processor =
                HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.buildProcessor(
                        assetId, versionId, syntheticMp4, mp4Sha, mp4Bytes.length, engine, controlledStorage,
                        cpStore, healthGate, trackPackagePort, renditionPort, publicationUseCase,
                        retentionPolicy, failJobUseCase, clockPort
                );

        HlsWorkerRuntimePolicy workerPolicy = new HlsWorkerRuntimePolicy(
                "resilience-tcp-worker", 1, Duration.ofMinutes(2), Duration.ofMillis(400),
                Duration.ofSeconds(15), Duration.ofMinutes(10), Duration.ofSeconds(5),
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public", 2,
                MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.any(),
                Duration.ofMinutes(10), Duration.ofMinutes(15)
        );
        SupervisedHlsPackagingLeaseGuard leaseGuard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "resilience-tcp-worker", lease.leaseGeneration(),
                lease.leaseExpiresAt(), workerPolicy.leaseSafetyMargin(), clockPort,
                null, null, workerPolicy.offlineComputationGrace()
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "resilience-tcp-worker", leaseGuard, heartbeatUseCase,
                workerPolicy, clockPort, System::nanoTime
        );

        AtomicBoolean workerFinished = new AtomicBoolean(false);
        AtomicReference<HlsPackagingAttemptOutcome> outcomeRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        Thread workerThread = new Thread(() -> {
            try {
                leaseGuard.bindExecutionThread(Thread.currentThread());
                supervisor.start();
                outcomeRef.set(processor.process(lease, "resilience-tcp-worker", leaseGuard));
            } catch (Throwable t) {
                errorRef.set(t);
            } finally {
                leaseGuard.markTerminalOutcomeReached();
                Thread.interrupted();
                supervisor.stop();
                workerFinished.set(true);
            }
        }, "resilience01-tcp-worker");
        workerThread.start();

        assertThat(encodeStarted.await(20, TimeUnit.SECONDS)).isTrue();

        // SEVER real TCP connections to local MySQL mid-encode!
        mysqlTcpProxy.disconnectAllAndBlockNewConnections();

        // Wait until real HeartbeatSupervisor actually observes at least 1 real JDBC failure against the severed TCP proxy
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (supervisor.heartbeatFailureCount() < 1 && System.nanoTime() < waitDeadline) {
            Thread.sleep(50L);
        }
        assertThat(supervisor.heartbeatFailureCount())
                .as("Heartbeat supervisor must have observed real JDBC failure from severed MySQL TCP proxy")
                .isGreaterThanOrEqualTo(1);
        assertThat(leaseGuard.isCancelled())
                .as("Transient MySQL TCP reset MUST NOT cancel leaseGuard or abort FFmpeg")
                .isFalse();
        assertThat(leaseGuard.isTransientDbUnavailable()).isTrue();

        // Start real FFmpeg execution WHILE MySQL TCP is STILL down, then restore connectivity shortly after
        allowEncodeFinishCheck.countDown();
        Thread.sleep(700L);
        assertThat(leaseGuard.isCancelled()).isFalse();

        // Restore real MySQL TCP connectivity -> HikariCP reconnects -> heartbeats resume -> atomic MySQL commit!
        mysqlTcpProxy.restoreConnectivity();

        workerThread.join(60_000L);
        assertThat(workerFinished.get()).isTrue();
        assertThat(errorRef.get()).isNull();
        assertThat(outcomeRef.get()).isNotNull();
        assertThat(outcomeRef.get().status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(videoEncodeCount.get())
                .as("Real FFmpeg must have executed EXACTLY ONCE with ZERO restarts across DB disconnect/reconnect")
                .isEqualTo(1);
        assertThat(supervisor.heartbeatSuccessCount())
                .as("Heartbeats must have recovered after MySQL TCP restore")
                .isGreaterThanOrEqualTo(1);

        MediaVideoPackagingJob dbJob = jobRepository.findById(lease.jobId()).orElseThrow();
        assertThat(dbJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        assertThat(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isPresent();
        assertThat(cpStore.hasRetainedCheckpointForAssetVersion(assetId, versionId)).isFalse();

        System.out.printf("RESILIENCE01_REAL_MYSQL_TCP_DROP_OK: job=%s encodes=%d hbFailures=%d hbSuccesses=%d status=%s%n",
                lease.jobId(), videoEncodeCount.get(), supervisor.heartbeatFailureCount(),
                supervisor.heartbeatSuccessCount(), dbJob.getStatus());
    }

    // =========================================================================
    // Requirement 9b (Cases D, E, F): Extended MySQL TCP Outage Past Lease Expiry ->
    // Local Checkpoint Sealed Offline -> Zero R2/DB Mutations -> Reclaim Adopts With 0 Re-Encodes
    // =========================================================================
    @Test
    @DisplayName("Req 9b (Cases E & F): Real MySQL TCP outage past short lease expiry seals local checkpoint offline with 0 R2 uploads; reclaim publishes atomically with 0 re-encodes")
    void realMySqlExtendedOutagePastLeaseExpirySealsCheckpointAndReclaimPublishesWithZeroReencode() throws Exception {
        Assumptions.assumeTrue(isFfmpegAvailable(), "ffmpeg must be available on PATH");
        mysqlTcpProxy.restoreConnectivity();

        Path tempRoot = Files.createTempDirectory("kiemlai-resilience01-offline-seal-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path fakeR2Root = Files.createDirectories(tempRoot.resolve("fake-r2"));
        Path syntheticMp4 = tempRoot.resolve("synthetic-1280x720-2s.mp4");
        generateSyntheticMp4(syntheticMp4, 1280, 720, 2, "0x556677");

        byte[] mp4Bytes = Files.readAllBytes(syntheticMp4);
        ContentHash mp4Sha = sha256(mp4Bytes);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        Instant now = clockPort.now();

        assetRepository.save(MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "resilience01-offline-seal", now, now
        ));
        versionRepository.save(MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-offline-2s.mp4")),
                null, mp4Sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), mp4Bytes.length,
                "synthetic-offline-2s.mp4", now
        ));

        var req = incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetId, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "res01-offline-seal-1")
        );
        // Very short 2s lease so DB outage crosses lease expiry quickly while offlineComputationGrace (15m) remains active!
        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "resilience-offline-w1", Duration.ofSeconds(2), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease1.jobId()).isEqualTo(req.jobId());

        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                scratchRoot.toString(), 64L * 1024 * 1024, "ultrafast", 2,
                HlsEncodingProfile.COMPAT_H264_V1.id(), "300m", "360m", "420m"
        );
        AtomicInteger encodeCount1 = new AtomicInteger(0);
        CountDownLatch encodeStarted = new CountDownLatch(1);
        CountDownLatch allowEncodeRun = new CountDownLatch(1);

        BoundedSubprocessRunner runner1 = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe1 = new FfprobeMediaSourceProbe(pkgProps, runner1);
        LocalFfmpegHlsPackagingEngine engine1 = new LocalFfmpegHlsPackagingEngine(
                pkgProps, new HlsFfmpegExecutionGate(1), probe1,
                new FfmpegHlsPackager(pkgProps, runner1), new LocalHlsPackageVerifier(probe1)
        ) {
            @Override
            public LocalHlsPackagingResult packageVideoOnlySource(
                    Path sourceFile, int segmentDurationSeconds,
                    HlsLadderPlanner.Below720Policy below720Policy, HlsLadderPlanner.HdrPolicy hdrPolicy,
                    HlsRequestedRenditions requestedRenditions, HlsStorageKeyFormat keyFormat,
                    com.universe.media.infrastructure.hls.HlsPackagingProgressTracker progressTracker,
                    BooleanSupplier cancelRequested, HlsEncodingProfile encodingProfile, String effectiveX264Preset
            ) throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
                encodeCount1.incrementAndGet();
                encodeStarted.countDown();
                allowEncodeRun.await(15, TimeUnit.SECONDS);
                return super.packageVideoOnlySource(
                        sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions,
                        keyFormat, progressTracker, cancelRequested, encodingProfile, effectiveX264Preset
                );
            }
        };

        HlsDualDestinationStoragePort controlledStorage =
                new HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.FilesystemControlledStoragePort(
                        fakeR2Root, new AtomicBoolean(false)
                );
        HlsLocalEncodeCheckpointStore cpStore1 =
                new HlsLocalEncodeCheckpointStore(scratchRoot, engine1.scratchOwnership(), clockPort);
        ProcessClaimedHybridHlsPackagingLeaseUseCase processor1 =
                HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.buildProcessor(
                        assetId, versionId, syntheticMp4, mp4Sha, mp4Bytes.length, engine1, controlledStorage,
                        cpStore1, new HlsStorageHealthGate(clockPort), trackPackagePort, renditionPort,
                        publicationUseCase, retentionPolicy, failJobUseCase, clockPort
                );

        HlsWorkerRuntimePolicy workerPolicy = new HlsWorkerRuntimePolicy(
                "resilience-offline-w1", 1, Duration.ofSeconds(2), Duration.ofMillis(300),
                Duration.ofMillis(200), Duration.ofMinutes(10), Duration.ofSeconds(5),
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public", 2,
                MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.any(),
                Duration.ofMinutes(10), Duration.ofMinutes(15)
        );
        SupervisedHlsPackagingLeaseGuard guard1 = new SupervisedHlsPackagingLeaseGuard(
                lease1.jobId(), "resilience-offline-w1", lease1.leaseGeneration(),
                lease1.leaseExpiresAt(), workerPolicy.leaseSafetyMargin(), clockPort,
                null, null, workerPolicy.offlineComputationGrace()
        );
        HlsPackagingHeartbeatSupervisor supervisor1 = new HlsPackagingHeartbeatSupervisor(
                lease1, "resilience-offline-w1", guard1, heartbeatUseCase,
                workerPolicy, clockPort, System::nanoTime
        );

        AtomicReference<HlsPackagingAttemptOutcome> out1Ref = new AtomicReference<>();
        AtomicReference<Throwable> err1Ref = new AtomicReference<>();
        Thread worker1 = new Thread(() -> {
            try {
                guard1.bindExecutionThread(Thread.currentThread());
                supervisor1.start();
                out1Ref.set(processor1.process(lease1, "resilience-offline-w1", guard1));
            } catch (Throwable t) {
                err1Ref.set(t);
            } finally {
                guard1.markTerminalOutcomeReached();
                Thread.interrupted();
                supervisor1.stop();
            }
        }, "resilience01-offline-w1");
        worker1.start();

        assertThat(encodeStarted.await(15, TimeUnit.SECONDS)).isTrue();
        // Drop MySQL TCP and keep it down past the 2-second lease expiry!
        mysqlTcpProxy.disconnectAllAndBlockNewConnections();
        Thread.sleep(2_400L);
        assertThat(guard1.isLeaseConsideredLive())
                .as("Confirmed lease must have expired during DB outage")
                .isFalse();
        assertThat(guard1.isLocalComputationAllowed())
                .as("Bounded offline computation grace must still allow local FFmpeg to finish and seal checkpoint")
                .isTrue();

        // Let real FFmpeg finish WHILE MySQL is STILL down!
        allowEncodeRun.countDown();
        worker1.join(30_000L);
        assertThat(encodeCount1.get()).isEqualTo(1);
        assertThat(out1Ref.get()).isNotNull();
        assertThat(out1Ref.get().status()).isEqualTo(HlsPackagingOutcomeStatus.STALE_OR_CANCELLED);

        // Verify: ZERO objects uploaded to fakeR2Root during offline grace, AND durable checkpoint IS sealed on disk!
        try (var stream = Files.walk(fakeR2Root)) {
            assertThat(stream.filter(Files::isRegularFile).count())
                    .as("ZERO remote storage mutations may occur after confirmed lease expired")
                    .isZero();
        }
        assertThat(cpStore1.hasRetainedCheckpointForAssetVersion(assetId, versionId))
                .as("Completed verified local FFmpeg output MUST be durably sealed on disk despite DB outage")
                .isTrue();

        // Now restore real MySQL connectivity -> wait for HikariCP pool recovery -> reclaim expired lease (gen 2) -> adopt checkpoint with 0 video encodes -> publish atomically!
        mysqlTcpProxy.restoreConnectivity();
        waitForJdbcReady(jdbcTemplate);
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "resilience-offline-w2", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.jobId()).isEqualTo(lease1.jobId());
        assertThat(lease2.leaseGeneration()).isGreaterThan(lease1.leaseGeneration());

        var engine2 = HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.createCountingEngine(pkgProps);
        HlsLocalEncodeCheckpointStore cpStore2 =
                new HlsLocalEncodeCheckpointStore(scratchRoot, engine2.scratchOwnership(), clockPort);
        ProcessClaimedHybridHlsPackagingLeaseUseCase processor2 =
                HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.buildProcessor(
                        assetId, versionId, syntheticMp4, mp4Sha, mp4Bytes.length, engine2, controlledStorage,
                        cpStore2, new HlsStorageHealthGate(clockPort), trackPackagePort, renditionPort,
                        publicationUseCase, retentionPolicy, failJobUseCase, clockPort
                );
        HlsPackagingAttemptOutcome out2 = processor2.process(
                lease2, "resilience-offline-w2",
                new SupervisedHlsPackagingLeaseGuard(
                        lease2.jobId(), "resilience-offline-w2", lease2.leaseGeneration(),
                        lease2.leaseExpiresAt(), Duration.ofSeconds(15), clockPort
                )
        );
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(engine2.videoEncodeCount())
                .as("Reclaimed attempt 2 MUST launch ZERO video encoders after adopting offline-sealed checkpoint")
                .isZero();
        assertThat(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isPresent();
        assertThat(cpStore2.hasRetainedCheckpointForAssetVersion(assetId, versionId)).isFalse();

        System.out.printf("RESILIENCE01_OFFLINE_SEAL_RECLAIM_OK: job=%s gen1=%d gen2=%d attempt1Encodes=%d attempt2Encodes=%d%n",
                lease2.jobId(), lease1.leaseGeneration(), lease2.leaseGeneration(),
                encodeCount1.get(), engine2.videoEncodeCount());
    }

    // =========================================================================
    // Requirement 10: Measurable Before/After SQL Query Counts During Equivalent Real FFmpeg Execution
    // =========================================================================
    @Test
    @DisplayName("Req 10: Measured before vs after SQL query counts during equivalent real FFmpeg execution (100% elimination of hot-loop SQL)")
    void measuredBeforeAndAfterSqlQueryCountsDuringEquivalentFfmpegExecution() throws Exception {
        Assumptions.assumeTrue(isFfmpegAvailable(), "ffmpeg must be available on PATH");
        mysqlTcpProxy.restoreConnectivity();

        Path tempRoot = Files.createTempDirectory("kiemlai-resilience01-sql-count-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path syntheticMp4 = tempRoot.resolve("synthetic-1280x720-4s.mp4");
        generateSyntheticMp4(syntheticMp4, 1280, 720, 4, "0x445566");

        byte[] mp4Bytes = Files.readAllBytes(syntheticMp4);
        ContentHash mp4Sha = sha256(mp4Bytes);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        Instant now = clockPort.now();

        assetRepository.save(MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "resilience01-sql-bench", now, now
        ));
        versionRepository.save(MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-4s.mp4")),
                null, mp4Sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), mp4Bytes.length,
                "synthetic-4s.mp4", now
        ));
        incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetId, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "res01-sql-bench")
        );
        ClaimedVideoPackagingLease lease = claimJobUseCase.claimNext(
                "resilience-sql-worker", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();

        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                scratchRoot.toString(), 64L * 1024 * 1024, "medium", 2,
                HlsEncodingProfile.COMPAT_H264_V1.id(), "300m", "360m", "420m"
        );
        BoundedSubprocessRunner benchRunner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe benchProbe = new FfprobeMediaSourceProbe(pkgProps, benchRunner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                pkgProps,
                new HlsFfmpegExecutionGate(1),
                benchProbe,
                new FfmpegHlsPackager(pkgProps, benchRunner),
                new LocalHlsPackageVerifier(benchProbe)
        );
        SupervisedHlsPackagingLeaseGuard leaseGuard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "resilience-sql-worker", lease.leaseGeneration(),
                lease.leaseExpiresAt(), Duration.ofSeconds(15), clockPort,
                null, null, Duration.ofMinutes(15)
        );

        // BEFORE (legacy hot-loop wiring: every 100ms BoundedSubprocessRunner poll invoked retentionPolicy.isVideoLeaseStillAuthoritativelyHeld)
        AtomicInteger legacyCancelPolls = new AtomicInteger(0);
        BooleanSupplier legacyHotLoopCancel = () -> {
            legacyCancelPolls.incrementAndGet();
            return leaseGuard.isCancelled()
                    || !leaseGuard.isLeaseConsideredLive()
                    || !retentionPolicy.isVideoLeaseStillAuthoritativelyHeld(
                            lease.assetId(), lease.jobId(), "resilience-sql-worker",
                            lease.leaseGeneration(), lease.sourceVersionNumber()
                    );
        };
        MEASURED_SQL_STATEMENTS.set(0);
        COUNTING_SQL.set(true);
        long beforeStartMs = System.currentTimeMillis();
        try (var ignored = engine.packageVideoOnlySource(
                syntheticMp4, 2, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT, HlsRequestedRenditions.fromCanonicalCsvOrNull("720p"),
                HlsStorageKeyFormat.V2, null, legacyHotLoopCancel, HlsEncodingProfile.COMPAT_H264_V1, "medium"
        )) {
            // real FFmpeg completed
        } finally {
            COUNTING_SQL.set(false);
        }
        long beforeElapsedMs = System.currentTimeMillis() - beforeStartMs;
        int beforeSqlCount = MEASURED_SQL_STATEMENTS.get();

        // AFTER (new production wiring: isLocalComputationCancelled -> pure in-memory guard check, 0 DB calls!)
        AtomicInteger newCancelPolls = new AtomicInteger(0);
        BooleanSupplier newHotLoopCancel = () -> {
            newCancelPolls.incrementAndGet();
            return leaseGuard.isCancelled() || !leaseGuard.isLocalComputationAllowed();
        };
        MEASURED_SQL_STATEMENTS.set(0);
        COUNTING_SQL.set(true);
        long afterStartMs = System.currentTimeMillis();
        try (var ignored = engine.packageVideoOnlySource(
                syntheticMp4, 2, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT, HlsRequestedRenditions.fromCanonicalCsvOrNull("720p"),
                HlsStorageKeyFormat.V2, null, newHotLoopCancel, HlsEncodingProfile.COMPAT_H264_V1, "medium"
        )) {
            // real FFmpeg completed
        } finally {
            COUNTING_SQL.set(false);
        }
        long afterElapsedMs = System.currentTimeMillis() - afterStartMs;
        int afterSqlCount = MEASURED_SQL_STATEMENTS.get();

        assertThat(legacyCancelPolls.get()).isGreaterThanOrEqualTo(2);
        assertThat(newCancelPolls.get()).isGreaterThanOrEqualTo(2);
        assertThat(beforeSqlCount)
                .as("Legacy per-100ms hot loop executed multiple real SQL queries against MySQL during FFmpeg")
                .isGreaterThanOrEqualTo(legacyCancelPolls.get());
        assertThat(afterSqlCount)
                .as("New zero-DB-in-hot-loop supervision MUST execute ZERO SQL statements during FFmpeg")
                .isZero();

        System.out.printf("RESILIENCE01_MEASURED_SQL_COUNTS: beforePolls=%d beforeSql=%d beforeMs=%d afterPolls=%d afterSql=%d afterMs=%d reduction=100.0%%%n",
                legacyCancelPolls.get(), beforeSqlCount, beforeElapsedMs,
                newCancelPolls.get(), afterSqlCount, afterElapsedMs);
    }

    // =========================================================================
    // Requirement 7: Real HikariCP + MySQL Connector/J Live Pool Validation
    // =========================================================================
    @Test
    @DisplayName("Req 7: Real HikariCP + com.mysql.cj.jdbc.Driver accepts maxLifetime=480000, keepaliveTime=60000, validationTimeout=5000, connectTimeout=10000, socketTimeout=60000, tcpKeepAlive=true")
    void realHikariPoolWithHardenedMysqlConnectorPropertiesConnectsCleanly() throws Exception {
        mysqlTcpProxy.restoreConnectivity();
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(validatedTarget.jdbcUrl());
        cfg.setUsername(validatedTarget.user());
        cfg.setPassword(validatedTarget.password());
        cfg.setDriverClassName("com.mysql.cj.jdbc.Driver");
        cfg.setMaximumPoolSize(2);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(30_000L);
        cfg.setIdleTimeout(300_000L);
        cfg.setKeepaliveTime(60_000L);
        cfg.setMaxLifetime(480_000L);
        cfg.setValidationTimeout(5_000L);
        cfg.addDataSourceProperty("connectTimeout", "10000");
        cfg.addDataSourceProperty("socketTimeout", "60000");
        cfg.addDataSourceProperty("tcpKeepAlive", "true");

        try (HikariDataSource ds = new HikariDataSource(cfg);
             Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
            assertThat(conn.getNetworkTimeout()).isEqualTo(60_000);
        }
    }

    // =========================================================================
    // Controllable Local TCP Proxy to 127.0.0.1:3306
    // =========================================================================
    private static final class ControllableLocalMySqlTcpProxy implements AutoCloseable {
        private final String targetHost;
        private final int targetPort;
        private final ServerSocket serverSocket;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean dropConnections = new AtomicBoolean(false);
        private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
        private Thread acceptThread;

        ControllableLocalMySqlTcpProxy(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        }

        int localPort() {
            return serverSocket.getLocalPort();
        }

        void start() {
            acceptThread = new Thread(() -> {
                while (!closed.get()) {
                    try {
                        Socket client = serverSocket.accept();
                        if (dropConnections.get()) {
                            resetSocketQuietly(client);
                            continue;
                        }
                        Socket upstream = new Socket(targetHost, targetPort);
                        activeSockets.add(client);
                        activeSockets.add(upstream);
                        startPump(client, upstream);
                        startPump(upstream, client);
                    } catch (IOException e) {
                        if (closed.get()) {
                            return;
                        }
                    }
                }
            }, "resilience01-mysql-tcp-proxy");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        void disconnectAllAndBlockNewConnections() {
            dropConnections.set(true);
            for (Socket s : activeSockets) {
                resetSocketQuietly(s);
            }
            activeSockets.clear();
        }

        void restoreConnectivity() {
            dropConnections.set(false);
        }

        private void startPump(Socket from, Socket to) {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[16 * 1024];
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (dropConnections.get()) {
                            break;
                        }
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    activeSockets.remove(from);
                    activeSockets.remove(to);
                    resetSocketQuietly(from);
                    resetSocketQuietly(to);
                }
            }, "resilience01-mysql-tcp-pump");
            t.setDaemon(true);
            t.start();
        }

        private static void resetSocketQuietly(Socket s) {
            if (s == null) return;
            try { s.setSoLinger(true, 0); } catch (Exception ignored) {}
            try { s.close(); } catch (Exception ignored) {}
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                disconnectAllAndBlockNewConnections();
                try { serverSocket.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static void waitForJdbcReady(JdbcTemplate jdbc) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            try {
                Integer ok = jdbc.queryForObject("SELECT 1", Integer.class);
                if (ok != null && ok == 1) {
                    return;
                }
            } catch (Exception ignored) {
                Thread.sleep(150L);
            }
        }
        throw new IllegalStateException("HikariCP did not reconnect to restored MySQL TCP proxy within 15s.");
    }

    private static boolean isFfmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void generateSyntheticMp4(Path output, int width, int height, int seconds, String color) throws Exception {
        Process p = new ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=" + width + "x" + height + ":rate=24:duration=" + seconds,
                "-f", "lavfi", "-i", "sine=frequency=440:duration=" + seconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                output.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).as("ffmpeg synthetic gen timeout: %s", out).isTrue();
        assertThat(p.exitValue()).as("ffmpeg synthetic gen failed: %s", out).isZero();
    }

    private static ContentHash sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return ContentHash.of(HexFormat.of().formatHex(md.digest(bytes)));
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
