package com.universe.media.infrastructure.persistence;

import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.application.asset.RegisterMediaAssetVersionCommand;
import com.universe.media.application.asset.RegisterMediaAssetVersionUseCase;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsAutoEnqueueProperties;
import com.universe.media.application.hls.HlsLocalPackagingPort;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
import com.universe.media.application.hls.HlsWorkerSchedulingPolicy;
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
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        MediaVideoHlsWorkerSchedulerIntegrationTest.TestConfig.class
})
@DisplayName("MS-08 HLS-2B3C1: Isolated MySQL Controlled Scheduler & Multi-Scheduler Integration Tests")
class MediaVideoHlsWorkerSchedulerIntegrationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-03T12:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId OUTPUT_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final String OUTPUT_BUCKET = "kiemlai-hls-priv";
    private static final byte[] SOURCE_BYTES = "mysql-scheduler-it-source-mp4-bytes".getBytes(StandardCharsets.UTF_8);
    private static final ContentHash SOURCE_SHA256 = sha256(SOURCE_BYTES);

    @FunctionalInterface
    interface StageHook {
        void onStage(String workerThread, String stage);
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
        @Bean public List<Boolean> txFlags() { return Collections.synchronizedList(new ArrayList<>()); }
        @Bean public AtomicInteger remotePurgeCount() { return new AtomicInteger(0); }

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
                    Path f = Files.write(dir.resolve("sched-src-" + UUID.randomUUID() + ".mp4"), SOURCE_BYTES);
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
                Map<StorageKey, byte[]> map = new ConcurrentHashMap<>();
                List<HlsArtifactDescriptor> artifacts = List.of(
                        artifact(id, "video/720p/init.mp4", HlsArtifactType.INIT_SEGMENT,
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
                List<Boolean> txFlags,
                AtomicInteger remotePurgeCount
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
                @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {
                    remotePurgeCount.incrementAndGet();
                    throw new AssertionError("Remote purge must never be called by C1 scheduler!");
                }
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
    @Autowired private AtomicInteger remotePurgeCount;

    @Autowired private MediaAssetPersistenceAdapter assetAdapter;
    @Autowired private MediaAssetVersionPersistenceAdapter versionAdapter;
    @Autowired private MediaVideoPackagingJobPersistenceAdapter jobAdapter;
    @Autowired private MediaVideoHlsPackagePersistenceAdapter pkgAdapter;

    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimUseCase;
    @Autowired private HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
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
        remotePurgeCount.set(0);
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

    private UUID seedAssetAndPendingJob(int maxAttempts) {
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
        return createJobUseCase.execute(assetId, maxAttempts).getId();
    }

    private RunOneHlsPackagingJobUseCase newRuntime(HlsWorkerAdmissionPort admission, String workerId) {
        Duration lease = Duration.ofSeconds(30);
        Duration hb = Duration.ofSeconds(10);
        return new RunOneHlsPackagingJobUseCase(
                admission, claimUseCase, heartbeatUseCase, coreUseCase,
                new HlsWorkerRuntimePolicy(
                        workerId, 1, lease, hb,
                        HlsWorkerRuntimePolicy.recommendedSafetyMargin(lease, hb),
                        Duration.ofMinutes(2), Duration.ofSeconds(2),
                        OUTPUT_PROVIDER, OUTPUT_BUCKET, 6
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

    private static void awaitCondition(long timeoutSeconds, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(15L);
        }
    }

    @Test
    @DisplayName("C1 IT 31, 36, 37, 40: Scheduler claims PENDING job, publishes READY offline without open outer TX or remote purge, then idles & stops cleanly")
    void schedulerClaimsPendingJobPublishesReadyWithoutOuterTxOrRemotePurge() throws Exception {
        UUID jobId = seedAssetAndPendingJob(3);
        HlsWorkerAdmissionPort admission = singlePermitAdmission();
        RunOneHlsPackagingJobUseCase runtime = newRuntime(admission, "sched-it-worker-1");
        HlsWorkerSchedulingPolicy policy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofSeconds(10), 0.0d
        );
        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(runtime, policy);

        try {
            scheduler.start();
            // Tick 1 processes PENDING -> SUCCEEDED; Tick 2 (after 20ms follow-up) sees IDLE!
            awaitCondition(10, () -> scheduler.completedTickCount() >= 2L);

            MediaVideoPackagingJob doneJob = jobAdapter.findById(jobId).orElseThrow();
            assertThat(doneJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            MediaVideoHlsPackage readyPkg = pkgAdapter.findById(doneJob.getCurrentPackageId()).orElseThrow();
            assertThat(readyPkg.getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);

            assertThat(scheduler.lastOutcome().orElseThrow().status()).isEqualTo(HlsWorkerRuntimeStatus.IDLE);
            assertThat(txFlags).isNotEmpty().allSatisfy(inTx -> assertThat(inTx).isFalse());
            assertThat(remotePurgeCount.get()).isZero();
        } finally {
            assertThat(scheduler.stop().safelyDrained()).isTrue();
            assertThat(admission.availablePermits()).isEqualTo(1);
            assertThat(Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().contains("sched-it-worker-1"))
                    .filter(Thread::isAlive)
                    .count()).isZero();
        }
    }

    @Test
    @DisplayName("C1 IT 32: Scheduler reclaims expired LEASED job, then settles exhausted attempts to terminal FAILED cleanly")
    void schedulerReclaimsExpiredLeaseAndStopsRetryAtTerminalFailed() throws Exception {
        UUID jobId = seedAssetAndPendingJob(2);
        // Attempt 1 is stale leased by a dead worker
        claimUseCase.claimNext("dead-worker", Duration.ofSeconds(30), OUTPUT_PROVIDER, OUTPUT_BUCKET, 6).orElseThrow();
        clockRef.set(BASE_TIME.plusSeconds(45));

        stageHookRef.set((thread, stage) -> {
            if ("upload".equals(stage)) {
                throw new RuntimeException("Simulated upload failure on final attempt");
            }
        });

        HlsWorkerAdmissionPort admission = singlePermitAdmission();
        RunOneHlsPackagingJobUseCase runtime = newRuntime(admission, "sched-it-reclaim");
        HlsWorkerSchedulingPolicy policy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(25), 0.0d
        );
        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(runtime, policy);

        try {
            scheduler.start();
            // Tick 1 reclaims expired job (attempt 2 / 2, lease gen 2), fails cleanly to terminal FAILED; Tick 2 sees IDLE
            awaitCondition(10, () -> scheduler.completedTickCount() >= 2L);

            MediaVideoPackagingJob finalJob = jobAdapter.findById(jobId).orElseThrow();
            assertThat(finalJob.getAttemptCount()).isEqualTo(2);
            assertThat(finalJob.getLeaseGeneration()).isEqualTo(2L);
            assertThat(finalJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
            assertThat(scheduler.lastOutcome().orElseThrow().status()).isEqualTo(HlsWorkerRuntimeStatus.IDLE);
            assertThat(remotePurgeCount.get()).isZero();
        } finally {
            assertThat(scheduler.stop().safelyDrained()).isTrue();
            assertThat(admission.availablePermits()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("C1 IT 33: Two concurrent HlsPackagingWorkerScheduler instances race on 1 job: 1 wins READY, 1 sees IDLE, uq_hls_pkg_one_ready preserved")
    void concurrentSchedulersRaceCleanlyPreservingUniqueReadyConstraint() throws Exception {
        UUID jobId = seedAssetAndPendingJob(3);
        UUID sourceVersionId = jobAdapter.findById(jobId).orElseThrow().getSourceVersionId();

        CyclicBarrier claimBarrier = new CyclicBarrier(2);
        AtomicInteger totalClaims = new AtomicInteger(0);

        ClaimMediaVideoPackagingJobUseCase synchronizedClaim = new ClaimMediaVideoPackagingJobUseCase(
                assetAdapter, jobAdapter, pkgAdapter, clockRef::get, transactionManager
        ) {
            @Override
            public Optional<ClaimedVideoPackagingLease> claimNext(
                    String workerId, Duration leaseDuration, StorageProviderId outputProviderId, String outputBucketName, int segmentDurationSeconds
            ) {
                try { claimBarrier.await(5, TimeUnit.SECONDS); } catch (Exception e) { throw new RuntimeException(e); }
                totalClaims.incrementAndGet();
                return claimUseCase.claimNext(workerId, leaseDuration, outputProviderId, outputBucketName, segmentDurationSeconds);
            }
        };

        RunOneHlsPackagingJobUseCase racingA = new RunOneHlsPackagingJobUseCase(
                singlePermitAdmission(),
                synchronizedClaim,
                heartbeatUseCase, coreUseCase,
                new HlsWorkerRuntimePolicy(
                        "sched-race-A", 1, Duration.ofSeconds(30), Duration.ofSeconds(10),
                        HlsWorkerRuntimePolicy.recommendedSafetyMargin(Duration.ofSeconds(30), Duration.ofSeconds(10)),
                        Duration.ofMinutes(2), Duration.ofSeconds(2), OUTPUT_PROVIDER, OUTPUT_BUCKET, 6
                ),
                clockRef::get
        );
        RunOneHlsPackagingJobUseCase racingB = new RunOneHlsPackagingJobUseCase(
                singlePermitAdmission(),
                synchronizedClaim,
                heartbeatUseCase, coreUseCase,
                new HlsWorkerRuntimePolicy(
                        "sched-race-B", 1, Duration.ofSeconds(30), Duration.ofSeconds(10),
                        HlsWorkerRuntimePolicy.recommendedSafetyMargin(Duration.ofSeconds(30), Duration.ofSeconds(10)),
                        Duration.ofMinutes(2), Duration.ofSeconds(2), OUTPUT_PROVIDER, OUTPUT_BUCKET, 6
                ),
                clockRef::get
        );

        HlsWorkerSchedulingPolicy policy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60), 0.0d
        );
        HlsPackagingWorkerScheduler schedA = new HlsPackagingWorkerScheduler(racingA, policy);
        HlsPackagingWorkerScheduler schedB = new HlsPackagingWorkerScheduler(racingB, policy);

        try {
            schedA.start();
            schedB.start();
            awaitCondition(10, () -> schedA.completedTickCount() >= 1L && schedB.completedTickCount() >= 1L);

            assertThat(totalClaims.get()).isEqualTo(2);
            List<HlsWorkerRuntimeStatus> outcomes = List.of(
                    schedA.lastOutcome().orElseThrow().status(),
                    schedB.lastOutcome().orElseThrow().status()
            );
            assertThat(outcomes).containsExactlyInAnyOrder(HlsWorkerRuntimeStatus.SUCCESS, HlsWorkerRuntimeStatus.IDLE);

            MediaVideoPackagingJob doneJob = jobAdapter.findById(jobId).orElseThrow();
            assertThat(doneJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(pkgAdapter.findReadyBySourceVersionId(sourceVersionId)).isPresent();
            assertThat(remotePurgeCount.get()).isZero();
        } finally {
            assertThat(schedA.stop().safelyDrained()).isTrue();
            assertThat(schedB.stop().safelyDrained()).isTrue();
        }
    }

    @Test
    @DisplayName("C1 IT 34 & 35: Superseded source version and archived/deleted assets block READY publication via scheduler")
    void supersededVersionAndDeletedAssetBlockReadyPublicationThroughScheduler() throws Exception {
        // #34: Superseded source version during active tick
        UUID jobV1 = seedAssetAndPendingJob(3);
        UUID asset1 = jobAdapter.findById(jobV1).orElseThrow().getAssetId();
        UUID v1Id = jobAdapter.findById(jobV1).orElseThrow().getSourceVersionId();

        CountDownLatch inUpload1 = new CountDownLatch(1);
        CountDownLatch releaseUpload1 = new CountDownLatch(1);
        stageHookRef.set((t, s) -> {
            if ("upload".equals(s) && inUpload1.getCount() > 0L) {
                inUpload1.countDown();
                try { releaseUpload1.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        });

        HlsWorkerSchedulingPolicy policy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60), 0.0d
        );
        HlsPackagingWorkerScheduler sched1 = new HlsPackagingWorkerScheduler(
                newRuntime(singlePermitAdmission(), "sched-superseded"), policy
        );
        try {
            sched1.start();
            assertThat(inUpload1.await(5, TimeUnit.SECONDS)).isTrue();

            registerVersionUseCase.execute(new RegisterMediaAssetVersionCommand(
                    asset1, SOURCE_PROVIDER.value(), "videos/" + asset1 + "/v2.mp4",
                    null, SOURCE_SHA256.value(), "video/mp4",
                    (long) SOURCE_BYTES.length, "v2.mp4"
            ));
            releaseUpload1.countDown();

            awaitCondition(10, () -> sched1.completedTickCount() >= 1L);
            assertThat(sched1.lastOutcome().orElseThrow().status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
            assertThat(pkgAdapter.findReadyBySourceVersionId(v1Id)).isEmpty();
        } finally {
            releaseUpload1.countDown();
            assertThat(sched1.stop().safelyDrained()).isTrue();
        }

        // #35a: Archived asset
        UUID jobArchived = seedAssetAndPendingJob(3);
        UUID assetArchived = jobAdapter.findById(jobArchived).orElseThrow().getAssetId();
        UUID verArchived = jobAdapter.findById(jobArchived).orElseThrow().getSourceVersionId();

        CountDownLatch inUpload2 = new CountDownLatch(1);
        CountDownLatch releaseUpload2 = new CountDownLatch(1);
        stageHookRef.set((t, s) -> {
            if ("upload".equals(s) && inUpload2.getCount() > 0L) {
                inUpload2.countDown();
                try { releaseUpload2.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        });

        HlsPackagingWorkerScheduler sched2 = new HlsPackagingWorkerScheduler(
                newRuntime(singlePermitAdmission(), "sched-archived"), policy
        );
        try {
            sched2.start();
            assertThat(inUpload2.await(5, TimeUnit.SECONDS)).isTrue();
            archiveAssetUseCase.execute(new ArchiveMediaAssetCommand(assetArchived));
            releaseUpload2.countDown();

            awaitCondition(10, () -> sched2.completedTickCount() >= 1L);
            assertThat(sched2.lastOutcome().orElseThrow().status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
            assertThat(pkgAdapter.findReadyBySourceVersionId(verArchived)).isEmpty();
        } finally {
            releaseUpload2.countDown();
            assertThat(sched2.stop().safelyDrained()).isTrue();
        }

        // #35b: Deleted asset
        UUID jobDeleted = seedAssetAndPendingJob(3);
        UUID assetDeleted = jobAdapter.findById(jobDeleted).orElseThrow().getAssetId();
        UUID verDeleted = jobAdapter.findById(jobDeleted).orElseThrow().getSourceVersionId();

        CountDownLatch inUpload3 = new CountDownLatch(1);
        CountDownLatch releaseUpload3 = new CountDownLatch(1);
        stageHookRef.set((t, s) -> {
            if ("upload".equals(s) && inUpload3.getCount() > 0L) {
                inUpload3.countDown();
                try { releaseUpload3.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            }
        });

        HlsPackagingWorkerScheduler sched3 = new HlsPackagingWorkerScheduler(
                newRuntime(singlePermitAdmission(), "sched-deleted"), policy
        );
        try {
            sched3.start();
            assertThat(inUpload3.await(5, TimeUnit.SECONDS)).isTrue();
            deleteAssetUseCase.execute(new DeleteMediaAssetCommand(assetDeleted));
            releaseUpload3.countDown();

            awaitCondition(10, () -> sched3.completedTickCount() >= 1L);
            assertThat(sched3.lastOutcome().orElseThrow().status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
            assertThat(pkgAdapter.findReadyBySourceVersionId(verDeleted)).isEmpty();
            assertThat(remotePurgeCount.get()).isZero();
        } finally {
            releaseUpload3.countDown();
            assertThat(sched3.stop().safelyDrained()).isTrue();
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
