package com.universe.media.infrastructure.persistence;

import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.application.asset.RegisterMediaAssetVersionCommand;
import com.universe.media.application.asset.RegisterMediaAssetVersionUseCase;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsAutoEnqueueProperties;
import com.universe.media.application.hls.HlsLocalPackagingPort;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingLeaseGuard;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRunOutcome;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.OptInHlsPackagingEnqueueCoordinator;
import com.universe.media.application.hls.PreparedHlsPackageScope;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.storage.HlsArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsExpectedArtifactManifest;
import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
import com.universe.media.application.ports.storage.HlsPackageIdentity;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRemotePackageVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.application.ports.storage.HlsUploadedPackageVerification;
import com.universe.media.application.storage.MediaStorageCutoverBarrier;
import com.universe.media.application.storage.StorageKeyAllocationService;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        MediaAssetPersistenceAdapter.class,
        MediaAssetVersionPersistenceAdapter.class,
        MediaImageVariantPersistenceAdapter.class,
        MediaVideoHlsPackagePersistenceAdapter.class,
        MediaVideoPackagingJobPersistenceAdapter.class,
        JpaMediaHlsTrackPackageAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        OptInHlsPackagingEnqueueCoordinator.class,
        ClaimMediaVideoPackagingJobUseCase.class,
        HeartbeatMediaVideoPackagingJobUseCase.class,
        FailMediaVideoPackagingJobUseCase.class,
        CompleteVerifiedHlsPackagingUseCase.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        ResolveMediaVideoSourceSnapshotUseCase.class,
        RegisterMediaAssetVersionUseCase.class,
        DeleteMediaAssetUseCase.class,
        ArchiveMediaAssetUseCase.class,
        MediaVideoHlsWorkerRuntimeIntegrationTest.TestConfig.class
})
@DisplayName("MS-08 HLS-2B3B2: Isolated MySQL Worker Runtime, Heartbeat & Multi-Worker Concurrency Integration Tests")
class MediaVideoHlsWorkerRuntimeIntegrationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-11-22T12:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId OUTPUT_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final String OUTPUT_BUCKET = "kiemlai-hls-priv";
    private static final byte[] SOURCE_BYTES = "mysql-runtime-it-source-mp4-bytes".getBytes(StandardCharsets.UTF_8);
    private static final ContentHash SOURCE_SHA256 = sha256(SOURCE_BYTES);

    @FunctionalInterface
    interface StageHook {
        void onStage(String workerId, String stage);
    }

    @TestConfiguration
    static class TestConfig {
        @Bean public AtomicReference<Instant> clockRef() { return new AtomicReference<>(BASE_TIME); }
        @Bean public ClockPort clockPort(AtomicReference<Instant> clockRef) { return clockRef::get; }

        @Bean
        public MediaAssetReferenceCheckPort mediaAssetReferenceCheckPort() {
            return new MediaAssetReferenceCheckPort() {
                @Override public boolean supports(MediaTypeDTO mediaType) { return true; }
                @Override public void ensureNotReferenced(UUID mediaAssetId) {}
            };
        }

        @Bean public StorageKeyAllocationService storageKeyAllocationService() { return Mockito.mock(StorageKeyAllocationService.class); }

        @Bean
        public MediaStorageCutoverBarrier mediaStorageCutoverBarrier() {
            MediaStorageCutoverBarrier barrier = Mockito.mock(MediaStorageCutoverBarrier.class);
            Mockito.when(barrier.isCutoverActive()).thenReturn(false);
            return barrier;
        }

        @Bean public HlsAutoEnqueueProperties hlsAutoEnqueueProperties() { return new HlsAutoEnqueueProperties(false, false); }
        @Bean public AtomicReference<StageHook> stageHookRef() { return new AtomicReference<>((w, s) -> {}); }
        @Bean public AtomicReference<Path> tempRootRef() { return new AtomicReference<>(); }
        @Bean public List<Boolean> txFlags() { return new ArrayList<>(); }

        @Bean
        public MediaVideoSourceDownloadPort fakeDownloadPort(
                AtomicReference<Path> tempRootRef,
                AtomicReference<StageHook> hookRef,
                List<Boolean> txFlags
        ) {
            return snapshot -> {
                txFlags.add(TransactionSynchronizationManager.isActualTransactionActive());
                hookRef.get().onStage(Thread.currentThread().getName(), "download");
                try {
                    Path dir = tempRootRef.get();
                    Files.createDirectories(dir);
                    Path f = Files.write(dir.resolve("src-" + UUID.randomUUID() + ".mp4"), SOURCE_BYTES);
                    return new DownloadedSourceScope() {
                        private boolean closed = false;
                        @Override public Path sourceFile() { return f; }
                        @Override public MediaVideoSourceSnapshot snapshot() { return snapshot; }
                        @Override public ContentHash verifiedSha256() { return SOURCE_SHA256; }
                        @Override public long verifiedSizeBytes() { return SOURCE_BYTES.length; }
                        @Override public boolean isClosed() { return closed; }
                        @Override public void close() throws IOException { closed = true; Files.deleteIfExists(f); }
                    };
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
        }

        @Bean
        public HlsLocalPackagingPort fakePackagingPort(AtomicReference<StageHook> hookRef, List<Boolean> txFlags) {
            return cmd -> {
                txFlags.add(TransactionSynchronizationManager.isActualTransactionActive());
                hookRef.get().onStage(Thread.currentThread().getName(), "package");
                HlsPackageIdentity id = HlsPackageIdentity.ofCanonical(
                        cmd.assetId(), cmd.sourceVersionNumber(), cmd.packageUuid(), cmd.outputProviderId()
                );
                Map<StorageKey, byte[]> map = new HashMap<>();
                List<HlsArtifactDescriptor> artifacts = List.of(
                        artifact(id, "video/720p/init_0.mp4", HlsArtifactType.INIT_SEGMENT,
                                MimeType.of("video/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "init".getBytes(StandardCharsets.UTF_8), map),
                        artifact(id, "video/720p/seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT,
                                MimeType.of("video/iso.segment"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "seg".getBytes(StandardCharsets.UTF_8), map),
                        artifact(id, "video/720p/playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST,
                                MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, "#EXTM3U\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8), map),
                        artifact(id, "master.m3u8", HlsArtifactType.MASTER_MANIFEST,
                                MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_3_MASTER_MANIFEST, "#EXTM3U\n#EXT-X-VERSION:7\n".getBytes(StandardCharsets.UTF_8), map)
                );
                HlsExpectedArtifactManifest m = new HlsExpectedArtifactManifest(id, artifacts, "[{\"label\":\"720p\"}]");
                return new PreparedHlsPackageScope() {
                    private final AtomicBoolean closed = new AtomicBoolean(false);
                    private final HlsArtifactStreamSource src = new HlsArtifactStreamSource() {
                        @Override public ActiveUploadScope openUploadScope() {
                            return new ActiveUploadScope() {
                                @Override public boolean isCloseRequested() { return closed.get(); }
                                @Override public void close() {}
                            };
                        }
                        @Override public InputStream openArtifactStream(StorageKey k) { return new ByteArrayInputStream(map.get(k)); }
                        @Override public <T> T withArtifactStream(StorageKey k, ArtifactStreamReader<T> r) throws IOException {
                            byte[] b = map.get(k);
                            return r.read(new ByteArrayInputStream(b), b.length);
                        }
                        @Override public void close() {}
                    };
                    @Override public HlsExpectedArtifactManifest expectedManifest() { return m; }
                    @Override public HlsArtifactStreamSource artifactStreamSource() { return src; }
                    @Override public int segmentDurationSeconds() { return cmd.segmentDurationSeconds(); }
                    @Override public long totalSizeBytes() { return m.totalSizeBytes(); }
                    @Override public int objectCount() { return m.objectCount(); }
                    @Override public boolean isClosed() { return closed.get(); }
                    @Override public void close() { closed.set(true); }
                };
            };
        }

        @Bean
        public HlsPackageArtifactStoragePort fakeStoragePort(
                AtomicReference<Instant> clockRef,
                AtomicReference<StageHook> hookRef,
                List<Boolean> txFlags
        ) {
            return new HlsPackageArtifactStoragePort() {
                @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                    txFlags.add(TransactionSynchronizationManager.isActualTransactionActive());
                    hookRef.get().onStage(Thread.currentThread().getName(), "upload");
                    HlsExpectedArtifactManifest m = cmd.expectedManifest();
                    return HlsUploadedPackageVerification.fromRemoteVerification(
                            cmd.bucketName(),
                            m,
                            new HlsUploadedPackageVerification.RemoteVerificationEvidence(
                                    HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                                    true, true, true, 1 + m.stage2MediaPlaylists().size() + 1,
                                    m.masterManifestSha256(), m.totalSizeBytes(), m.objectCount(),
                                    clockRef.get().plusSeconds(1)
                            )
                    );
                }
                @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) { throw new AssertionError(); }
            };
        }

        @Bean
        public ProcessClaimedHlsPackagingLeaseUseCase coreUseCase(
                ResolveMediaVideoSourceSnapshotUseCase resolveUseCase,
                MediaVideoSourceDownloadPort downloadPort,
                HlsLocalPackagingPort packagingPort,
                HlsPackageArtifactStoragePort storagePort,
                CompleteVerifiedHlsPackagingUseCase completeUseCase,
                FailMediaVideoPackagingJobUseCase failUseCase
        ) {
            return new ProcessClaimedHlsPackagingLeaseUseCase(
                    resolveUseCase, downloadPort, packagingPort, storagePort, completeUseCase, failUseCase,
                    OUTPUT_PROVIDER, OUTPUT_BUCKET, HlsPackagingArtifactLimits.defaults()
            );
        }
    }

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private AtomicReference<Instant> clockRef;
    @Autowired private AtomicReference<StageHook> stageHookRef;
    @Autowired private AtomicReference<Path> tempRootRef;
    @Autowired private List<Boolean> txFlags;

    @Autowired private MediaAssetPersistenceAdapter assetAdapter;
    @Autowired private MediaAssetVersionPersistenceAdapter versionAdapter;
    @Autowired private MediaVideoPackagingJobPersistenceAdapter jobAdapter;
    @Autowired private MediaVideoHlsPackagePersistenceAdapter pkgAdapter;

    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimUseCase;
    @Autowired private HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
    @Autowired private CompleteVerifiedHlsPackagingUseCase completeUseCase;
    @Autowired private FailMediaVideoPackagingJobUseCase failUseCase;
    @Autowired private RegisterMediaAssetVersionUseCase registerVersionUseCase;
    @Autowired private DeleteMediaAssetUseCase deleteAssetUseCase;
    @Autowired private ArchiveMediaAssetUseCase archiveAssetUseCase;
    @Autowired private ProcessClaimedHlsPackagingLeaseUseCase coreUseCase;

    private final List<UUID> createdAssetIds = new ArrayList<>();

    @BeforeEach
    void setUp(@TempDir Path tmp) {
        clockRef.set(BASE_TIME);
        stageHookRef.set((w, s) -> {});
        tempRootRef.set(tmp);
        txFlags.clear();
        createdAssetIds.clear();
        jdbcTemplate.update("DELETE FROM media_video_packaging_jobs");
        jdbcTemplate.update("DELETE FROM media_video_hls_packages");
    }

    @AfterEach
    void tearDown() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (UUID assetId : createdAssetIds) {
                String id = assetId.toString();
                jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", id);
            }
        });
    }

    private UUID seedAssetAndPendingJob() {
        UUID assetId = UUID.randomUUID();
        UUID v1Id = UUID.randomUUID();
        createdAssetIds.add(assetId);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            assetAdapter.save(MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, BASE_TIME));
            versionAdapter.save(MediaAssetVersion.create(
                    v1Id, assetId, 1,
                    new StorageLocation(SOURCE_PROVIDER, StorageKey.of("videos/" + assetId + "/v1.mp4")),
                    null, SOURCE_SHA256, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"),
                    (long) SOURCE_BYTES.length, "v1.mp4", BASE_TIME
            ));
        });
        return createJobUseCase.execute(assetId, 3).getId();
    }

    private RunOneHlsPackagingJobUseCase newRuntime(
            HlsWorkerAdmissionPort admission,
            String workerId,
            Duration lease,
            Duration hbInterval,
            Duration maxAttempt,
            Duration grace
    ) {
        return new RunOneHlsPackagingJobUseCase(
                admission,
                claimUseCase,
                heartbeatUseCase,
                coreUseCase,
                new HlsWorkerRuntimePolicy(
                        workerId, 1, lease, hbInterval,
                        HlsWorkerRuntimePolicy.recommendedSafetyMargin(lease, hbInterval),
                        maxAttempt, grace, OUTPUT_PROVIDER, OUTPUT_BUCKET, 6
                ),
                clockRef::get
        );
    }

    private static HlsWorkerAdmissionPort singlePermitAdmission() {
        Semaphore sem = new Semaphore(1, true);
        return new HlsWorkerAdmissionPort() {
            @Override public AdmissionDecision tryAcquire() {
                if (!sem.tryAcquire()) {
                    return AdmissionDecision.rejected("CONCURRENCY_LIMIT_REACHED", "busy");
                }
                AtomicBoolean released = new AtomicBoolean(false);
                return AdmissionDecision.admitted(new AdmissionLease() {
                    @Override public void release() {
                        if (released.compareAndSet(false, true)) sem.release();
                    }
                    @Override public boolean isReleased() { return released.get(); }
                });
            }
            @Override public int availablePermits() { return sem.availablePermits(); }
            @Override public int maxConcurrentPermits() { return 1; }
        };
    }

    @Test
    @DisplayName("15.7 Tests 60 & 68-72: Live MySQL roundtrip with real REQUIRES_NEW proxies, non-tx external stages, admission capacity block & clean shutdown")
    void mysqlRoundtripWithLiveHeartbeatsCapacityGateAndShutdown() throws Exception {
        assertThat(AopUtils.isAopProxy(heartbeatUseCase)).isTrue();
        assertThat(AopUtils.isAopProxy(completeUseCase)).isTrue();
        assertThat(AopUtils.isAopProxy(failUseCase)).isTrue();

        UUID jobId = seedAssetAndPendingJob();
        HlsWorkerAdmissionPort admission = singlePermitAdmission();

        // #71: Holding admission capacity prevents DB claim cleanly (job stays PENDING gen 0)
        HlsWorkerAdmissionPort.AdmissionDecision preHeld = admission.tryAcquire();
        RunOneHlsPackagingJobUseCase rtBlocked = newRuntime(
                admission, "it-rt-blocked", Duration.ofSeconds(10), Duration.ofMillis(20), Duration.ofMinutes(1), Duration.ofSeconds(2)
        );
        try {
            HlsWorkerRunOutcome rejected = rtBlocked.runOnce();
            assertThat(rejected.status()).isEqualTo(HlsWorkerRuntimeStatus.ADMISSION_REJECTED);
            assertThat(jobAdapter.findById(jobId).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
            assertThat(jobAdapter.findById(jobId).orElseThrow().getLeaseGeneration()).isZero();
        } finally {
            preHeld.lease().release();
            rtBlocked.shutdown();
        }

        // #60 & #68 & #69 & #70: Hold upload briefly so at least 1 real REQUIRES_NEW MySQL heartbeat executes while external stages run non-tx
        CountDownLatch uploadPaused = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        stageHookRef.set((w, stage) -> {
            if ("upload".equals(stage)) {
                uploadPaused.countDown();
                try {
                    assertThat(releaseUpload.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        RunOneHlsPackagingJobUseCase rtHappy = newRuntime(
                admission, "it-rt-happy", Duration.ofSeconds(30), Duration.ofMillis(25), Duration.ofMinutes(1), Duration.ofSeconds(2)
        );
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<HlsWorkerRunOutcome> future = exec.submit(rtHappy::runOnce);
            assertThat(uploadPaused.await(10, TimeUnit.SECONDS)).isTrue();
            // Let real DB heartbeat tick at least once while paused in upload
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (jobAdapter.findById(jobId).orElseThrow().getLeaseExpiresAt()
                    .equals(BASE_TIME.plusSeconds(30)) && System.nanoTime() < deadline) {
                clockRef.set(BASE_TIME.plusSeconds(2));
                Thread.sleep(25L);
            }
            releaseUpload.countDown();

            HlsWorkerRunOutcome outcome = future.get(10, TimeUnit.SECONDS);
            assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
            assertThat(outcome.heartbeatSuccessCount()).isGreaterThanOrEqualTo(1);
            assertThat(txFlags).containsExactly(false, false, false);
            assertThat(jobAdapter.findById(jobId).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(pkgAdapter.findById(outcome.packageId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);
            assertThat(rtHappy.shutdown().safelyDrained()).isTrue();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        } finally {
            releaseUpload.countDown();
            exec.shutdownNow();
            rtHappy.shutdown();
        }
    }

    @Test
    @DisplayName("15.7 Tests 61-63: Real DB concurrent replace, delete, and archive terminate heartbeat and cancel attempt cleanly")
    void concurrentReplaceDeleteArchiveKillHeartbeatAndCancelWorker() throws Exception {
        for (String op : List.of("replace", "delete", "archive")) {
            clockRef.set(BASE_TIME);
            UUID jobId = seedAssetAndPendingJob();
            UUID assetId = jobAdapter.findById(jobId).orElseThrow().getAssetId();
            HlsWorkerAdmissionPort admission = singlePermitAdmission();

            CountDownLatch inUpload = new CountDownLatch(1);
            CountDownLatch releaseUpload = new CountDownLatch(1);
            stageHookRef.set((w, stage) -> {
                if ("upload".equals(stage)) {
                    inUpload.countDown();
                    try {
                        releaseUpload.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

            RunOneHlsPackagingJobUseCase rt = newRuntime(
                    admission, "it-rt-" + op, Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMinutes(1), Duration.ofSeconds(2)
            );
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<HlsWorkerRunOutcome> future = exec.submit(rt::runOnce);
                assertThat(inUpload.await(10, TimeUnit.SECONDS)).isTrue();

                switch (op) {
                    case "replace" -> registerVersionUseCase.execute(new RegisterMediaAssetVersionCommand(
                            assetId, SOURCE_PROVIDER.value(), "videos/" + assetId + "/v2.mp4", null,
                            sha256("v2-mp4".getBytes(StandardCharsets.UTF_8)).value(), "video/mp4", 6L, "v2.mp4"
                    ));
                    case "delete" -> deleteAssetUseCase.execute(new DeleteMediaAssetCommand(assetId));
                    case "archive" -> archiveAssetUseCase.execute(new ArchiveMediaAssetCommand(assetId));
                }

                HlsWorkerRunOutcome outcome = future.get(10, TimeUnit.SECONDS);
                assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
                assertThat(jobAdapter.findById(jobId).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
                assertThat(pkgAdapter.findReadyBySourceVersionId(jobAdapter.findById(jobId).orElseThrow().getSourceVersionId()))
                        .isEmpty();
                assertThat(admission.availablePermits()).isEqualTo(1);
            } finally {
                releaseUpload.countDown();
                exec.shutdownNow();
                rt.shutdown();
            }
        }
    }

    @Test
    @DisplayName("15.7 Tests 64-67: Worker A lease expires, Worker B reclaims gen 2; Worker A heartbeat, READY, and failure reporting all fail fenced while B succeeds")
    void multiWorkerGenerationFencingPreventsStaleReadyAndFailure() throws Exception {
        UUID jobId = seedAssetAndPendingJob();
        HlsWorkerAdmissionPort admissionA = singlePermitAdmission();
        HlsWorkerAdmissionPort admissionB = singlePermitAdmission();

        // Advance past Worker A's 30s lease while A is paused in fake external upload
        CountDownLatch aPausedInUpload = new CountDownLatch(1);
        CountDownLatch allowAResume = new CountDownLatch(1);
        stageHookRef.set((workerThread, stage) -> {
            if ("upload".equals(stage) && aPausedInUpload.getCount() > 0L) {
                aPausedInUpload.countDown();
                try {
                    allowAResume.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // Simulate blocked HTTP socket ignoring interrupt momentarily, then returning receipt to test Checkpoint 7/8 DB fencing!
                }
            }
        });

        RunOneHlsPackagingJobUseCase workerA = newRuntime(
                admissionA, "worker-A", Duration.ofSeconds(30), Duration.ofSeconds(20), Duration.ofMinutes(2), Duration.ofSeconds(2)
        );
        RunOneHlsPackagingJobUseCase workerB = newRuntime(
                admissionB, "worker-B", Duration.ofSeconds(30), Duration.ofMillis(25), Duration.ofMinutes(2), Duration.ofSeconds(2)
        );

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HlsWorkerRunOutcome> futureA = pool.submit(workerA::runOnce);
            assertThat(aPausedInUpload.await(10, TimeUnit.SECONDS)).isTrue();

            MediaVideoPackagingJob claimedByA = jobAdapter.findById(jobId).orElseThrow();
            assertThat(claimedByA.getLeaseGeneration()).isEqualTo(1L);
            UUID packageA = claimedByA.getCurrentPackageId();

            // Clock expires A's lease -> Worker B reclaims gen 2 under new package UUID/prefix and finishes cleanly!
            clockRef.set(BASE_TIME.plusSeconds(45));
            HlsWorkerRunOutcome outcomeB = workerB.runOnce();
            assertThat(outcomeB.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
            assertThat(outcomeB.leaseGeneration()).isEqualTo(2L);
            assertThat(outcomeB.packageId()).isNotEqualTo(packageA);

            // Now A resumes -> A's heartbeat returns false, cannot complete READY or fail job!
            assertThat(heartbeatUseCase.execute(jobId, "worker-A", 1L, Duration.ofSeconds(30))).isFalse();
            allowAResume.countDown();

            HlsWorkerRunOutcome outcomeA = futureA.get(10, TimeUnit.SECONDS);
            assertThat(outcomeA.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);

            MediaVideoPackagingJob finalJob = jobAdapter.findById(jobId).orElseThrow();
            assertThat(finalJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(finalJob.getLeaseGeneration()).isEqualTo(2L);
            assertThat(finalJob.getCurrentPackageId()).isEqualTo(outcomeB.packageId());
            assertThat(pkgAdapter.findById(packageA).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.ABANDONED);
            assertThat(pkgAdapter.findById(outcomeB.packageId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);
        } finally {
            allowAResume.countDown();
            pool.shutdownNow();
            workerA.shutdown();
            workerB.shutdown();
        }
    }

    private static HlsArtifactDescriptor artifact(
            HlsPackageIdentity id,
            String rel,
            HlsArtifactType type,
            MimeType mime,
            HlsUploadStage stage,
            byte[] content,
            Map<StorageKey, byte[]> map
    ) {
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(id.basePrefix(), rel);
        map.put(key, content);
        return new HlsArtifactDescriptor(rel, key, content.length, sha256(content), type, mime, stage);
    }

    private static ContentHash sha256(byte[] data) {
        try {
            return ContentHash.of(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(data)
            ).toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
