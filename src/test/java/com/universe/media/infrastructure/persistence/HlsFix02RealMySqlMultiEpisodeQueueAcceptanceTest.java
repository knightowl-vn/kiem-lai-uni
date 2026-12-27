package com.universe.media.infrastructure.persistence;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRunOutcome;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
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
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRequestOutcome;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsEncodingProfile;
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
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.time.ClockPort;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-SCREEN-MEDIA-COMPREHENSIVE-FIX02-FINAL01 Section 3 & Section 4 Real MySQL 8.0
 * Multi-Episode Queue Integration Acceptance Test.
 *
 * <p>Persists 1 real {@code ScreenTitle}, 5 real {@code ScreenEntry} episodes, 5 real distinct
 * {@code MediaAsset}/{@code MediaAssetVersion} sources backed by real FFmpeg-generated MP4 files,
 * and 5 independent {@code MediaVideoPackagingJob} records in {@code localhost:3306/kiemlai_test}.
 * Verifies real JPA persistence, DB constraints, FIFO claim ordering, default concurrency=1,
 * duplicate idempotency, cancellation isolation, source-failure isolation, shared R2 outage gating
 * WITH bounded pre-claim readiness probing across expired cooldowns (Section 4), queue persistence
 * across worker restart, and zero cross-episode publication.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT04B_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 360, unit = TimeUnit.SECONDS)
@DisplayName("MS08-FIX02-FINAL01 Section 3 & 4 Real MySQL 8.0 Five-Episode Queue Integration Acceptance")
class HlsFix02RealMySqlMultiEpisodeQueueAcceptanceTest {

    private static volatile HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease heldLease;

    private final List<UUID> createdTitleIds = new CopyOnWriteArrayList<>();
    private final List<UUID> createdEntryIds = new CopyOnWriteArrayList<>();
    private final List<UUID> createdAssetIds = new CopyOnWriteArrayList<>();
    private final List<Path> tempDirsToClean = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class IsolatedNoR2QueueConfig {
        @Bean
        @Primary
        HlsDualDestinationStoragePort isolatedQueueStoragePort() {
            return new HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.FilesystemControlledStoragePort(
                    null, new AtomicBoolean(false)
            );
        }
    }

    @DynamicPropertySource
    static void configureRealLocalMySql(DynamicPropertyRegistry registry) {
        HlsVideoRenditionMySqlGuard.ValidatedTarget target = HlsVideoRenditionMySqlGuard.validateAndResolve();
        heldLease = HlsVideoRenditionMySqlGuard.acquireExclusiveFixtureLease(target);
        HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.applySafeLocalMySqlProperties(registry, target, true);
    }

    @Autowired private ScreenTitleRepositoryPort screenTitleRepository;
    @Autowired private ScreenEntryRepositoryPort screenEntryRepository;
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
    void cleanupAllAndReleaseLease() {
        try {
            for (UUID eid : createdEntryIds) {
                jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", eid.toString());
            }
            for (UUID tid : createdTitleIds) {
                jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", tid.toString());
            }
            HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.cleanupAssetsFromMySql(jdbcTemplate, createdAssetIds);
        } finally {
            for (Path dir : tempDirsToClean) {
                HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.deleteDirectoryQuietly(dir);
            }
            if (heldLease != null) {
                heldLease.close();
                heldLease = null;
            }
        }
    }

    @Test
    @DisplayName("Section 3 & 4: Real MySQL 5-episode queue — FIFO, concurrency=1, idempotency, cancel & failure isolation, persistent R2 403 readiness-probe gate, restart continuity, zero cross-episode publication")
    void realMySqlFiveIndependentEpisodesQueueAndStorageOutageProbeRecovery() throws Exception {
        Assumptions.assumeTrue(HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.isFfmpegAvailable(),
                "ffmpeg must be available on PATH for real synthetic MP4 processing");

        Path tempRoot = Files.createTempDirectory("kiemlai-fix02-5ep-mysql-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path fakeR2Root = Files.createDirectories(tempRoot.resolve("fake-r2"));

        Instant now = clockPort.now();
        UUID titleId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        String uniqueSlug = "kiem-lai-fix02-q5-" + titleId.toString().substring(0, 8);
        screenTitleRepository.save(new ScreenTitle(
                titleId, uniqueSlug, "Kiếm Lai Season 1 (FIX02 Q5)", null, "Synthetic real-MySQL queue test",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null,
                ScreenPublicationStatus.DRAFT, null, now, now, 5
        ));

        // 1. Create 5 real ScreenEntry rows + 5 real distinct MediaAsset/MediaAssetVersion + 5 valid FFmpeg MP4s + 5 queued jobs
        List<UUID> entryIds = new ArrayList<>();
        List<UUID> assetIds = new ArrayList<>();
        List<UUID> versionIds = new ArrayList<>();
        List<UUID> jobIds = new ArrayList<>();
        Map<UUID, Path> mp4ByAsset = new LinkedHashMap<>();
        Map<UUID, ContentHash> shaByAsset = new LinkedHashMap<>();
        Map<UUID, Long> sizeByAsset = new LinkedHashMap<>();
        String[] colors = {"0x112233", "0x223344", "0x334455", "0x445566", "0x556677"};

        for (int ep = 1; ep <= 5; ep++) {
            UUID aid = UUID.randomUUID();
            UUID vid = UUID.randomUUID();
            UUID eid = UUID.randomUUID();
            createdAssetIds.add(aid);
            createdEntryIds.add(eid);

            Path mp4 = tempRoot.resolve("Kiem_Lai_Phan1_Tap" + ep + ".mp4");
            // Valid FFmpeg MP4 for Episodes 1,3,4,5; intentionally corrupted/unreadable file for Episode 2 (isolated source failure)
            if (ep == 2) {
                Files.writeString(mp4, "intentionally-corrupt-source-episode-2-not-mp4");
            } else {
                HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.generateSyntheticMp4(mp4, 1280, 720, 2, colors[ep - 1]);
            }
            byte[] bytes = Files.readAllBytes(mp4);
            ContentHash sha = HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.sha256(bytes);

            assetRepository.save(MediaAsset.rehydrate(
                    aid, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "fix02-q5-ep" + ep, now, now
            ));
            versionRepository.save(MediaAssetVersion.rehydrate(
                    vid, aid, 1,
                    StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/ep" + ep + ".mp4")),
                    null, sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), bytes.length,
                    mp4.getFileName().toString(), now
            ));
            screenEntryRepository.save(new ScreenEntry(
                    eid, titleId, "tap-" + ep, ScreenEntryType.EPISODE, ep, "Tập " + ep, null,
                    aid, null, 2L, ScreenPublicationStatus.DRAFT, null, now, now
            ));

            // Small stagger so created_at ordering in MySQL is deterministic FIFO (ep1 < ep2 < ep3 < ep4 < ep5)
            Thread.sleep(25L);
            var req = incrementalContractService.requestInitialImmutablePublication(
                    new InitialImmutablePublicationRequest(aid, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "q5-ep" + ep)
            );
            assertThat(req.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

            entryIds.add(eid);
            assetIds.add(aid);
            versionIds.add(vid);
            jobIds.add(req.jobId());
            mp4ByAsset.put(aid, mp4);
            shaByAsset.put(aid, sha);
            sizeByAsset.put(aid, (long) bytes.length);
        }

        // Verify real persisted episode-to-source & job-to-source associations in MySQL
        for (int i = 0; i < 5; i++) {
            ScreenEntry persistedEntry = screenEntryRepository.findById(entryIds.get(i)).orElseThrow();
            assertThat(persistedEntry.getVideoMediaAssetId()).isEqualTo(assetIds.get(i));
            MediaVideoPackagingJob persistedJob = jobRepository.findById(jobIds.get(i)).orElseThrow();
            assertThat(persistedJob.getAssetId()).isEqualTo(assetIds.get(i));
            assertThat(persistedJob.getSourceVersionId()).isEqualTo(versionIds.get(i));
            assertThat(persistedJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        }

        // 2. Duplicate submission idempotency against real MySQL constraints
        var dupEp1 = incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetIds.get(0), List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "q5-ep1-dup")
        );
        assertThat(dupEp1.outcome()).isEqualTo(IncrementalRequestOutcome.REUSED_ACTIVE_JOB);
        assertThat(dupEp1.jobId()).isEqualTo(jobIds.get(0));

        // 3. Cancel waiting Episode 3 through actual contract -> ONLY Episode 3 is CANCELLED
        boolean cancelRes = incrementalContractService.cancelActiveIncrementalJob(assetIds.get(2), jobIds.get(2), "Owner cancelled Ep3");
        assertThat(cancelRes).isTrue();
        assertThat(jobRepository.findById(jobIds.get(2)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(jobRepository.findById(jobIds.get(0)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(jobRepository.findById(jobIds.get(1)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(jobRepository.findById(jobIds.get(3)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(jobRepository.findById(jobIds.get(4)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 4. Build real worker with concurrency=1, real FFmpeg, real MySQL claim/publish, and controllable R2 storage + health gate
        AtomicReference<Instant> gateClockRef = new AtomicReference<>(clockPort.now());
        HlsStorageHealthGate healthGate = new HlsStorageHealthGate(gateClockRef::get);
        AtomicBoolean r2Outage403 = new AtomicBoolean(false);
        AtomicInteger recoveryProbeCalls = new AtomicInteger(0);

        HlsDualDestinationStoragePort controlledStorage = new HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.FilesystemControlledStoragePort(
                fakeR2Root, r2Outage403
        ) {
            @Override
            public HlsStorageCapabilityProbeResult verifyBucketWriteReadDeleteCapability(
                    HlsStorageDestination destination, java.util.function.BooleanSupplier abortCheck
            ) {
                if (r2Outage403.get()) {
                    return new HlsStorageCapabilityProbeResult(
                            destination, configuredBucketFor(destination),
                            false, false, false, true, "_preflight/denied",
                            "STORAGE_AUTHORIZATION_OR_CONFIG_ERROR", "Simulated persistent R2 403"
                    );
                }
                return super.verifyBucketWriteReadDeleteCapability(destination, abortCheck);
            }
        };

        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                scratchRoot.toString(), 64L * 1024 * 1024, "ultrafast", 2,
                HlsEncodingProfile.COMPAT_H264_V1.id(), "300m", "360m", "420m"
        );
        var countingEngine = HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest.createCountingEngine(pkgProps);
        HlsLocalEncodeCheckpointStore cpStore = new HlsLocalEncodeCheckpointStore(scratchRoot, countingEngine.scratchOwnership(), clockPort);
        HlsRenditionRemoteVerificationService remoteVerifier = new HlsRenditionRemoteVerificationService(controlledStorage, clockPort);
        IncrementalHlsRenditionCoordinator coordinator = new IncrementalHlsRenditionCoordinator(
                countingEngine, controlledStorage, trackPackagePort, renditionPort, remoteVerifier, publicationUseCase,
                clockPort, HlsStorageKeyFormat.V2, cpStore
        );
        HybridHlsAudioPackagingCoordinator audioCoord = new HybridHlsAudioPackagingCoordinator(
                countingEngine, controlledStorage, trackPackagePort, clockPort
        );

        ResolveMediaVideoSourceSnapshotUseCase resolveVideo = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
        when(resolveVideo.resolve(any())).thenAnswer(inv -> {
            com.universe.media.application.hls.ClaimedVideoPackagingLease l = inv.getArgument(0);
            UUID aid = l.assetId();
            return new MediaVideoSourceSnapshot(
                    aid, l.sourceVersionId(), 1, StorageProviderId.of("local-source"),
                    StorageKey.of("local/" + mp4ByAsset.get(aid).getFileName()),
                    shaByAsset.get(aid), ContentHashStatus.SERVER_COMPUTED, sizeByAsset.get(aid), MimeType.of("video/mp4")
            );
        });
        MediaVideoSourceDownloadPort videoDl = mock(MediaVideoSourceDownloadPort.class);
        when(videoDl.downloadVerifiedSource(any())).thenAnswer(inv -> {
            MediaVideoSourceSnapshot snap = inv.getArgument(0);
            Path src = mp4ByAsset.get(snap.assetId());
            return new DownloadedSourceScope() {
                private boolean closed = false;
                @Override public Path sourceFile() { return src; }
                @Override public MediaVideoSourceSnapshot snapshot() { return snap; }
                @Override public ContentHash verifiedSha256() { return snap.expectedContentHash(); }
                @Override public long verifiedSizeBytes() { return snap.expectedSizeBytes(); }
                @Override public boolean isClosed() { return closed; }
                @Override public void close() { closed = true; }
            };
        });

        ProcessClaimedHybridHlsPackagingLeaseUseCase leaseProcessor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                resolveVideo, mock(ResolveMediaAudioSourceSnapshotUseCase.class),
                videoDl, mock(MediaAudioSourceDownloadPort.class),
                audioCoord, trackPackagePort, List.of(), retentionPolicy, failJobUseCase,
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                new HlsPackagingArtifactLimits(500, 50_000_000L, Duration.ofSeconds(5), Duration.ofSeconds(30)),
                coordinator, healthGate
        );

        AtomicInteger activePermitsInUse = new AtomicInteger(0);
        AtomicInteger maxObservedConcurrency = new AtomicInteger(0);
        HlsWorkerAdmissionPort admissionPort = new HlsWorkerAdmissionPort() {
            @Override
            public AdmissionDecision tryAcquire() {
                int nowActive = activePermitsInUse.incrementAndGet();
                maxObservedConcurrency.accumulateAndGet(nowActive, Math::max);
                AtomicBoolean released = new AtomicBoolean(false);
                return AdmissionDecision.admitted(new AdmissionLease() {
                    @Override public void release() {
                        if (released.compareAndSet(false, true)) {
                            activePermitsInUse.decrementAndGet();
                        }
                    }
                    @Override public boolean isReleased() { return released.get(); }
                });
            }
            @Override public int availablePermits() { return Math.max(0, 1 - activePermitsInUse.get()); }
            @Override public int maxConcurrentPermits() { return 1; }
        };

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-mysql-q5", 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofSeconds(5), StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                2, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.any(), Duration.ofMinutes(480)
        );
        HlsStorageHealthGate.StorageReadinessProbe recoveryProbe = () -> {
            recoveryProbeCalls.incrementAndGet();
            coordinator.verifyStorageReadinessForJob(() -> false, HlsStorageDestination.PUBLIC_HLS, HlsStorageDestination.PRIVATE_HLS);
        };

        RunOneHlsPackagingJobUseCase worker1 = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimJobUseCase, heartbeatUseCase, leaseProcessor, policy, clockPort
        );
        worker1.setStorageHealthGate(healthGate);
        worker1.setStorageRecoveryProbe(recoveryProbe);

        // Tick 1 (FIFO): Episode 1 encodes with real FFmpeg & publishes atomically to MySQL!
        HlsWorkerRunOutcome t1 = worker1.runOnce();
        assertThat(t1.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        assertThat(t1.jobId()).isEqualTo(jobIds.get(0));
        assertThat(jobRepository.findById(jobIds.get(0)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        assertThat(trackPackagePort.findReadyPackage(assetIds.get(0), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isPresent();

        // Tick 2 (FIFO): Episode 2 fails with corrupted source (isolated failure; does NOT block Episode 4 or 5!)
        HlsWorkerRunOutcome t2 = worker1.runOnce();
        assertThat(t2.jobId()).isEqualTo(jobIds.get(1));
        assertThat(t2.status()).isIn(HlsWorkerRuntimeStatus.PERMANENT_FAILURE, HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
        assertThat(trackPackagePort.findReadyPackage(assetIds.get(1), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(healthGate.isOpen()).as("Isolated source error on Episode 2 must NOT open R2 storage health gate").isFalse();

        // Tick 3 (FIFO, skipping CANCELLED Ep3): Inject persistent R2 403 -> Episode 4 fails preflight (0 FFmpeg!) & opens gate
        int encodesBeforeEp4 = countingEngine.videoEncodeCount();
        r2Outage403.set(true);
        HlsWorkerRunOutcome t3 = worker1.runOnce();
        assertThat(t3.jobId()).isEqualTo(jobIds.get(3));
        assertThat(t3.status()).isEqualTo(HlsWorkerRuntimeStatus.PERMANENT_FAILURE);
        assertThat(countingEngine.videoEncodeCount()).as("R2 preflight 403 must launch ZERO FFmpeg encodes").isEqualTo(encodesBeforeEp4);
        assertThat(healthGate.isOpen()).isTrue();

        // Tick 4 (During cooldown): Episode 5 stays untouched in PENDING (OPERATIONAL_BLOCKED, 0 probes)
        HlsWorkerRunOutcome t4 = worker1.runOnce();
        assertThat(t4.status()).isEqualTo(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED);
        assertThat(jobRepository.findById(jobIds.get(4)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // Tick 5 & 6 (Section 4 CRITICAL): Cooldown #1 (+6m) & Cooldown #2 (+11m) expire while R2 STILL returns 403!
        // Readiness probe MUST fail and re-open gate BEFORE claiming Episode 5 -> Episode 5 remains PENDING!
        gateClockRef.set(gateClockRef.get().plus(Duration.ofMinutes(6)));
        assertThat(worker1.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED);
        assertThat(recoveryProbeCalls.get()).isEqualTo(1);
        assertThat(jobRepository.findById(jobIds.get(4)).orElseThrow().getStatus())
                .as("Section 4: Expired cooldown #1 under persistent 403 must NOT consume Episode 5")
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        gateClockRef.set(gateClockRef.get().plus(Duration.ofMinutes(11)));
        assertThat(worker1.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED);
        assertThat(recoveryProbeCalls.get()).isEqualTo(2);
        assertThat(jobRepository.findById(jobIds.get(4)).orElseThrow().getStatus())
                .as("Section 4: Expired cooldown #2 under persistent 403 must NOT consume Episode 5")
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 5. Simulate worker restart + owner fixes R2 credentials + cooldown expires -> probe passes -> Episode 5 claimed & published!
        worker1.shutdown();
        r2Outage403.set(false);
        gateClockRef.set(gateClockRef.get().plus(Duration.ofMinutes(16)));
        RunOneHlsPackagingJobUseCase restartedWorker = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimJobUseCase, heartbeatUseCase, leaseProcessor, policy, clockPort
        );
        restartedWorker.setStorageHealthGate(healthGate);
        restartedWorker.setStorageRecoveryProbe(recoveryProbe);

        HlsWorkerRunOutcome t7 = restartedWorker.runOnce();
        assertThat(t7.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        assertThat(t7.jobId()).isEqualTo(jobIds.get(4));
        assertThat(recoveryProbeCalls.get()).isEqualTo(3);
        assertThat(healthGate.isOpen()).isFalse();

        // Final DB integrity assertions: zero cross-episode publication, concurrency=1
        assertThat(maxObservedConcurrency.get()).isEqualTo(1);
        var ep1Pkg = trackPackagePort.findReadyPackage(assetIds.get(0), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
        var ep5Pkg = trackPackagePort.findReadyPackage(assetIds.get(4), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
        assertThat(ep1Pkg.sourceVersionId()).isEqualTo(versionIds.get(0));
        assertThat(ep5Pkg.sourceVersionId()).isEqualTo(versionIds.get(4));
        assertThat(ep1Pkg.id()).isNotEqualTo(ep5Pkg.id());
        assertThat(trackPackagePort.findReadyPackage(assetIds.get(1), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(trackPackagePort.findReadyPackage(assetIds.get(2), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(trackPackagePort.findReadyPackage(assetIds.get(3), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(jobRepository.findById(jobIds.get(2)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(jobRepository.findById(jobIds.get(4)).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        restartedWorker.shutdown();
        System.out.printf("FIX02_FINAL01_5EP_MYSQL_ACCEPT_OK: ep1Pkg=%s ep5Pkg=%s probes=%d maxConcurrency=%d%n",
                ep1Pkg.id(), ep5Pkg.id(), recoveryProbeCalls.get(), maxObservedConcurrency.get());
    }
}
