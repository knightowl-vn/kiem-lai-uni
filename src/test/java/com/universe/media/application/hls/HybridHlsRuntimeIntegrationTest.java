package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingRequestOutcome;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.entry.admin.AdminScreenEntryTrackController;
import com.universe.screen.infrastructure.media.ScreenHlsAudioTrackTargetAdapter;
import com.universe.screen.infrastructure.media.ScreenHybridPackagingAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MS08-HLS-HYBRID-RUNTIME-INTEGRATION01: Durable Job, Admin Boundary, Worker Execution & Fencing Tests")
class HybridHlsRuntimeIntegrationTest {

    private static final String PUBLIC_BUCKET = "kiemlai-hls-pub";
    private static final String PRIVATE_BUCKET = "kiemlai-hls-priv";
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId HLS_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final ContentHash HASH_VIDEO = ContentHash.of("1".repeat(64));
    private static final ContentHash HASH_AUDIO_PUB = ContentHash.of("2".repeat(64));
    private static final ContentHash HASH_AUDIO_PRIV = ContentHash.of("3".repeat(64));
    private static final ContentHash HASH_MANIFEST = ContentHash.of("a".repeat(64));

    private static PlatformTransactionManager createSerializingTxManager() {
        ReentrantLock txLock = new ReentrantLock(true);
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                txLock.lock();
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                if (txLock.isHeldByCurrentThread()) {
                    txLock.unlock();
                }
            }

            @Override
            public void rollback(TransactionStatus status) {
                if (txLock.isHeldByCurrentThread()) {
                    txLock.unlock();
                }
            }
        };
    }

    private static final HlsWorkerAdmissionPort ALWAYS_ADMIT = new HlsWorkerAdmissionPort() {
        @Override
        public AdmissionDecision tryAcquire() {
            return AdmissionDecision.admitted(new AdmissionLease() {
                private boolean released = false;
                @Override public void release() { released = true; }
                @Override public boolean isReleased() { return released; }
            });
        }

        @Override public int availablePermits() { return 1; }
        @Override public int maxConcurrentPermits() { return 1; }
    };

    @Test
    @DisplayName("Full runtime path: Admin request -> duplicate reuse -> durable claim -> VIDEO_ONLY + PUBLIC/PRIVATE AUDIO_ONLY -> READY reuse & status")
    void fullRuntimeRequestClaimProcessAndReadyReuse(@TempDir Path tmp) throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID pubAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");
        UUID privAudioAssetId = h.registerAudioAsset(MediaVisibility.PRIVATE, HASH_AUDIO_PRIV, "audio/wav");

        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, pubAudioAssetId, ScreenTrackAccessMode.PUBLIC, true);
        h.attachAudioTrack(entryId, privAudioAssetId, ScreenTrackAccessMode.PRIVATE, false);

        // 1. Admin requests packaging -> 202 ACCEPTED, ENQUEUED (zero FFmpeg in HTTP)
        ResponseEntity<HybridPackagingRequestOutcomeView> firstResp = h.adminController.requestHybridPackaging(titleId, entryId);
        assertThat(firstResp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(firstResp.getBody()).isNotNull();
        assertThat(firstResp.getBody().outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED.name());
        UUID jobId = firstResp.getBody().jobId();
        assertThat(jobId).isNotNull();
        assertThat(h.videoEncodeCalls.get()).isZero();
        assertThat(h.audioEncodeCalls.get()).isZero();

        // 2. Duplicate Admin request while PENDING -> 202 ACCEPTED, REUSED_ACTIVE_JOB with same jobId
        ResponseEntity<HybridPackagingRequestOutcomeView> dupResp = h.adminController.requestHybridPackaging(titleId, entryId);
        assertThat(dupResp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(dupResp.getBody()).isNotNull();
        assertThat(dupResp.getBody().outcome()).isEqualTo(PackagingRequestOutcome.REUSED_ACTIVE_JOB.name());
        assertThat(dupResp.getBody().jobId()).isEqualTo(jobId);

        // 3. Worker claims and executes real Hybrid orchestration path
        HlsWorkerRunOutcome outcome = h.runOne.runOnce();
        assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        assertThat(outcome.safelyDrained()).isTrue();
        assertThat(h.videoEncodeCalls.get()).isEqualTo(1);
        assertThat(h.audioEncodeCalls.get()).isEqualTo(2);

        // Verify VIDEO_ONLY in PUBLIC_HLS, PUBLIC audio in PUBLIC_HLS, PRIVATE audio in PRIVATE_HLS
        TrackPackageRecord videoPkg = h.trackPkgStore
                .findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        TrackPackageRecord pubAudioPkg = h.trackPkgStore
                .findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        TrackPackageRecord privAudioPkg = h.trackPkgStore
                .findReadyPackage(privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS)
                .orElseThrow();

        assertThat(pubAudioPkg.targetVideoPackageId()).isEqualTo(videoPkg.id());
        assertThat(privAudioPkg.targetVideoPackageId()).isEqualTo(videoPkg.id());
        assertThat(h.trackPkgStore.findReadyPackage(privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();

        // Durable job is SUCCEEDED; legacy tracking attempt package is ABANDONED (never fabricated READY)
        MediaVideoPackagingJob completedJob = h.jobRepo.findById(jobId).orElseThrow();
        assertThat(completedJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        MediaVideoHlsPackage trackingAttempt = h.legacyPkgRepo.findById(completedJob.getCurrentPackageId()).orElseThrow();
        assertThat(trackingAttempt.getStatus()).isEqualTo(MediaVideoHlsPackageStatus.ABANDONED);

        // All local temporary downloaded source files cleaned up
        assertThat(h.createdTempFiles).allSatisfy(p -> assertThat(Files.exists(p)).isFalse());

        // 4. Admin status endpoint reflects READY video + compatible audio tracks
        ResponseEntity<HybridPackagingStatusView> statusResp = h.adminController.getHybridPackagingStatus(titleId, entryId);
        assertThat(statusResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        HybridPackagingStatusView status = statusResp.getBody();
        assertThat(status).isNotNull();
        assertThat(status.videoOnlyReady()).isTrue();
        assertThat(status.readyVideoPackageId()).isEqualTo(videoPkg.id());
        assertThat(status.latestJobStatus()).isEqualTo("SUCCEEDED");
        assertThat(status.hybridPlaybackArtifactsReady()).isTrue();
        assertThat(status.audioTracks()).hasSize(2);
        assertThat(status.audioTracks()).allSatisfy(t -> {
            assertThat(t.ready()).isTrue();
            assertThat(t.compatibleWithReadyVideo()).isTrue();
        });

        // 5. Re-requesting packaging when everything is compatible READY -> 200 OK ALREADY_READY, zero new jobs
        ResponseEntity<HybridPackagingRequestOutcomeView> alreadyResp = h.adminController.requestHybridPackaging(titleId, entryId);
        assertThat(alreadyResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(alreadyResp.getBody()).isNotNull();
        assertThat(alreadyResp.getBody().outcome()).isEqualTo(PackagingRequestOutcome.ALREADY_READY.name());

        // 6. Attach a new 3rd audio track -> new job reuses READY VIDEO_ONLY and first 2 audio tracks (0 video download/encode!)
        UUID thirdAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, ContentHash.of("4".repeat(64)), "audio/mp4");
        h.attachAudioTrack(entryId, thirdAudioAssetId, ScreenTrackAccessMode.PUBLIC, false);

        ResponseEntity<HybridPackagingRequestOutcomeView> secondReq = h.adminController.requestHybridPackaging(titleId, entryId);
        assertThat(secondReq.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(secondReq.getBody().outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED.name());

        int videoDownloadsBefore = h.videoDownloadCalls.get();
        HlsWorkerRunOutcome secondOutcome = h.runOne.runOnce();
        assertThat(secondOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        assertThat(h.videoDownloadCalls.get()).isEqualTo(videoDownloadsBefore);
        assertThat(h.videoEncodeCalls.get()).isEqualTo(1); // zero video re-encode
        assertThat(h.audioEncodeCalls.get()).isEqualTo(3); // only 3rd audio encoded
        assertThat(h.trackPkgStore.findReadyPackage(thirdAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .get()
                .extracting(TrackPackageRecord::targetVideoPackageId)
                .isEqualTo(videoPkg.id());
    }

    @Test
    @DisplayName("Protected (non-PUBLIC) audio asset is NEVER uploaded to PUBLIC_HLS and fails permanently")
    void protectedAudioRejectedForPublicDestination(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        // Audio asset is PRIVATE in Media, but Screen track misconfigured as PUBLIC -> Media enforces fail-closed!
        UUID protectedAudioId = h.registerAudioAsset(MediaVisibility.PRIVATE, HASH_AUDIO_PRIV, "audio/wav");

        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, protectedAudioId, ScreenTrackAccessMode.PUBLIC, true);

        HybridPackagingRequestOutcomeView req = h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);
        HlsWorkerRunOutcome outcome = h.runOne.runOnce();

        assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.PERMANENT_FAILURE);
        assertThat(h.audioEncodeCalls.get()).isZero();
        assertThat(h.trackPkgStore.findReadyPackage(protectedAudioId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();
        MediaVideoPackagingJob job = h.jobRepo.findById(req.jobId()).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
        assertThat(job.getLastError()).contains("PUBLIC_HLS");
    }

    @Test
    @DisplayName("Concurrent worker claims against one durable job execute exactly once while second worker sees IDLE")
    void concurrentClaimsExecuteExactlyOnce(@TempDir Path tmp) throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);

        RunOneHlsPackagingJobUseCase worker2 = h.createSecondWorker("hybrid-worker-2");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HlsWorkerRunOutcome> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return h.runOne.runOnce();
            });
            Future<HlsWorkerRunOutcome> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return worker2.runOnce();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            HlsWorkerRunOutcome o1 = f1.get(10, TimeUnit.SECONDS);
            HlsWorkerRunOutcome o2 = f2.get(10, TimeUnit.SECONDS);
            List<HlsWorkerRuntimeStatus> statuses = List.of(o1.status(), o2.status());
            assertThat(statuses).containsExactlyInAnyOrder(HlsWorkerRuntimeStatus.SUCCESS, HlsWorkerRuntimeStatus.IDLE);
            assertThat(h.videoEncodeCalls.get()).isEqualTo(1);
        } finally {
            worker2.shutdown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Source-version change before claim cancels job and produces zero READY packages")
    void sourceVersionMismatchRejected(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        h.registerScreenEntry(titleId, entryId, videoAssetId);

        HybridPackagingRequestOutcomeView req = h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);

        // Video advances to v2 before worker claims v1 job
        h.advanceVideoVersion(videoAssetId, ContentHash.of("9".repeat(64)));

        HlsWorkerRunOutcome outcome = h.runOne.runOnce();
        assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.IDLE);
        MediaVideoPackagingJob job = h.jobRepo.findById(req.jobId()).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(h.trackPkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();
        assertThat(h.videoEncodeCalls.get()).isZero();
    }

    @Test
    @DisplayName("Lease loss mid-execution blocks READY persistence and returns STALE_OR_CANCELLED with temp cleanup")
    void staleLeaseBlocksReadyPublicationAndCleansTemp(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        HybridPackagingRequestOutcomeView req = h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);

        // Simulate lease expiration right before coordinator attempts to persist READY
        h.onBeforeVideoCoordinatorSave = () -> clock.advance(Duration.ofMinutes(10));

        HlsWorkerRunOutcome outcome = h.runOne.runOnce();
        assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
        assertThat(h.trackPkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();
        MediaVideoPackagingJob job = h.jobRepo.findById(req.jobId()).orElseThrow();
        // Stale worker did NOT overwrite job to SUCCEEDED or FAILED
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        // Temp files cleaned up
        assertThat(h.createdTempFiles).allSatisfy(p -> assertThat(Files.exists(p)).isFalse());
    }

    @Test
    @DisplayName("Transient upload/encode failure schedules retry with cleanup, then retry succeeds cleanly")
    void transientFailureRetriesCleanlyAndCleansTemp(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID pubAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, pubAudioAssetId, ScreenTrackAccessMode.PUBLIC, true);

        HybridPackagingRequestOutcomeView req = h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);

        // Fail first audio upload attempt with transient StorageException
        AtomicInteger audioFailOnce = new AtomicInteger(1);
        h.onAudioCoordinatorExecute = () -> {
            if (audioFailOnce.getAndDecrement() > 0) {
                throw new StorageException("Simulated transient R2 503 during AUDIO_ONLY upload");
            }
        };

        HlsWorkerRunOutcome firstAttempt = h.runOne.runOnce();
        assertThat(firstAttempt.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
        MediaVideoPackagingJob afterFail = h.jobRepo.findById(req.jobId()).orElseThrow();
        assertThat(afterFail.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(afterFail.getAttemptCount()).isEqualTo(1);
        assertThat(afterFail.getLastError()).contains("Simulated transient R2 503");
        // Video READY package persisted cleanly on attempt #1, and all temp files deleted
        assertThat(h.trackPkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isPresent();
        assertThat(h.createdTempFiles).allSatisfy(p -> assertThat(Files.exists(p)).isFalse());

        // Advance past retry backoff -> attempt #2 reuses VIDEO_ONLY (0 video re-encode) and completes AUDIO_ONLY
        clock.advance(Duration.ofMinutes(2));
        HlsWorkerRunOutcome secondAttempt = h.runOne.runOnce();
        assertThat(secondAttempt.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        assertThat(h.videoEncodeCalls.get()).isEqualTo(1);
        MediaVideoPackagingJob afterRetry = h.jobRepo.findById(req.jobId()).orElseThrow();
        assertThat(afterRetry.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        assertThat(afterRetry.getAttemptCount()).isEqualTo(2);
        assertThat(h.trackPkgStore.findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isPresent();
    }

    @Test
    @DisplayName("Video version update triggers non-destructive supersession of old-target AUDIO_ONLY package")
    void videoVersionUpdateProducesCompatibleNewAudioPackage(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID pubAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, pubAudioAssetId, ScreenTrackAccessMode.PUBLIC, true);

        // Package v1
        h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);
        assertThat(h.runOne.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        TrackPackageRecord videoV1 = h.trackPkgStore
                .findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        TrackPackageRecord audioForV1 = h.trackPkgStore
                .findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        assertThat(audioForV1.targetVideoPackageId()).isEqualTo(videoV1.id());

        // Advance video to v2 while audio remains v1
        h.advanceVideoVersion(videoAssetId, ContentHash.of("8".repeat(64)));
        HybridPackagingRequestOutcomeView v2Req = h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);
        assertThat(v2Req.outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED.name());
        assertThat(v2Req.videoSourceVersionNumber()).isEqualTo(2);

        assertThat(h.runOne.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        TrackPackageRecord videoV2 = h.trackPkgStore
                .findReadyPackage(videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        TrackPackageRecord audioForV2 = h.trackPkgStore
                .findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();

        assertThat(videoV2.id()).isNotEqualTo(videoV1.id());
        assertThat(audioForV2.id()).isNotEqualTo(audioForV1.id());
        assertThat(audioForV2.targetVideoPackageId()).isEqualTo(videoV2.id());
        assertThat(h.trackPkgStore.supersededIds).contains(audioForV1.id());
    }

    @Test
    @DisplayName("RI-01: Lease loss strictly AFTER advisory pre-save check is rejected atomically at VIDEO_ONLY and AUDIO_ONLY READY publish")
    void ri01_leaseLostAfterAdvisoryPreSaveCheckRejectedAtomicallyForVideoAndAudio(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID pubAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, pubAudioAssetId, ScreenTrackAccessMode.PUBLIC, true);

        // Case A: Lease expires strictly AFTER advisory pre-save check returns true and BEFORE atomic VIDEO_ONLY publish
        h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);
        h.onAfterVideoAdvisoryCheckBeforePublish = () -> {
            clock.advance(Duration.ofMinutes(10)); // expires active 5-min lease right before atomic publish
        };
        HlsWorkerRunOutcome videoRaceOutcome = h.runOne.runOnce();
        assertThat(videoRaceOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
        assertThat(h.trackPkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();

        // Now allow reclaim + VIDEO_ONLY publish, but lose lease strictly AFTER audio advisory check and BEFORE atomic AUDIO_ONLY publish
        h.onAfterVideoAdvisoryCheckBeforePublish = () -> {};
        h.onAfterAudioAdvisoryCheckBeforePublish = () -> {
            clock.advance(Duration.ofMinutes(10)); // expires active 5-min lease right before atomic audio publish
        };
        HlsWorkerRunOutcome audioRaceOutcome = h.runOne.runOnce();
        assertThat(audioRaceOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
        // VIDEO_ONLY succeeded while lease was valid, but stale AUDIO_ONLY publish was atomically rejected
        assertThat(h.trackPkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isPresent();
        assertThat(h.trackPkgStore.findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isEmpty();
    }

    @Test
    @DisplayName("RI-02: Disabled Hybrid request admission fails closed with 503 and creates zero durable jobs")
    void ri02_disabledHybridAdmissionFailsClosedWithZeroDbWrites(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        h.registerScreenEntry(titleId, entryId, videoAssetId);

        assertThatThrownBy(() -> h.disabledAdminController.requestHybridPackaging(titleId, entryId))
                .isInstanceOf(ScreenHybridPackagingDisabledException.class);
        assertThat(h.jobs).isEmpty();

        // Verify controller exception mapping returns 503 SERVICE_UNAVAILABLE
        ResponseEntity<AdminScreenEntryTrackController.TrackApiError> errorResp =
                h.disabledAdminController.handleHybridPackagingDisabled(
                        new ScreenHybridPackagingDisabledException("disabled")
                );
        assertThat(errorResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorResp.getBody().code()).isEqualTo("HYBRID_PACKAGING_DISABLED");

        // Read-only status remains safely callable when request admission is disabled
        ResponseEntity<HybridPackagingStatusView> statusResp =
                h.disabledAdminController.getHybridPackagingStatus(titleId, entryId);
        assertThat(statusResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(statusResp.getBody().latestJobStatus()).isEqualTo("NONE");
    }

    @Test
    @DisplayName("RI-02: LEGACY and HYBRID queues are isolated across claim, conflicts, heartbeat, failure, completion, and status")
    void ri02_queueModeIsolationOppositeModeConflictsAndModeScopedLifecycle(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryHybridId = UUID.randomUUID();
        UUID entryLegacyId = UUID.randomUUID();
        UUID hybridVideoId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID legacyVideoId = h.registerVideoAsset(MediaVisibility.PUBLIC, ContentHash.of("9".repeat(64)));
        h.registerScreenEntry(titleId, entryHybridId, hybridVideoId);
        h.registerScreenEntry(titleId, entryLegacyId, legacyVideoId);

        // 1. Enqueue HYBRID job -> LEGACY worker cannot claim it; LEGACY auto-enqueue returns SKIPPED_MODE_CONFLICT
        HybridPackagingRequestOutcomeView hybridReq = h.manageHybridUseCase.requestHybridPackaging(titleId, entryHybridId);
        assertThat(hybridReq.outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED.name());
        MediaVideoPackagingJob hybridJob = h.jobRepo.findById(hybridReq.jobId()).orElseThrow();
        assertThat(hybridJob.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);

        assertThat(h.claimUseCase.claimNext("legacy-w1", Duration.ofMinutes(5), HLS_PROVIDER, "legacy-bkt", 6, MediaVideoPackagingMode.LEGACY))
                .isEmpty();
        AutoPackagingEnqueueResult autoConflict = h.createJobUseCase.executeIfEligibleForVersion(hybridVideoId, 1, 3);
        assertThat(autoConflict.status()).isEqualTo(AutoPackagingEnqueueStatus.SKIPPED_MODE_CONFLICT);

        // 2. Enqueue LEGACY job on second video -> HYBRID worker cannot claim it; HYBRID Admin request fails closed with 409 CONFLICT
        MediaVideoPackagingJob legacyJob = h.createJobUseCase.execute(legacyVideoId, MediaVideoPackagingMode.LEGACY);
        assertThat(legacyJob.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.LEGACY);

        assertThatThrownBy(() -> h.manageHybridUseCase.requestHybridPackaging(titleId, entryLegacyId))
                .isInstanceOf(ScreenHybridPackagingConflictException.class);
        ResponseEntity<AdminScreenEntryTrackController.TrackApiError> conflictResp =
                h.adminController.handleHybridPackagingConflict(new ScreenHybridPackagingConflictException("conflict"));
        assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflictResp.getBody().code()).isEqualTo("PACKAGING_MODE_CONFLICT");

        // 3. Mode-fenced heartbeat, failure, and completion reject opposite-mode leases
        ClaimedVideoPackagingLease claimedHybrid = h.claimUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(claimedHybrid.jobId()).isEqualTo(hybridJob.getId());
        assertThat(claimedHybrid.packagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);

        // Legacy heartbeat & legacy failure & legacy completion MUST reject HYBRID job
        assertThat(h.heartbeatUseCase.execute(
                claimedHybrid.jobId(), MediaVideoPackagingMode.LEGACY, "hybrid-w1", claimedHybrid.leaseGeneration(), Duration.ofMinutes(5)
        )).isFalse();
        assertThat(h.heartbeatUseCase.execute(
                claimedHybrid.jobId(), MediaVideoPackagingMode.HYBRID, "hybrid-w1", claimedHybrid.leaseGeneration(), Duration.ofMinutes(5)
        )).isTrue();
        assertThatThrownBy(() -> h.failUseCase.execute(
                claimedHybrid.assetId(), claimedHybrid.jobId(), "hybrid-w1", claimedHybrid.leaseGeneration(),
                MediaVideoPackagingMode.LEGACY, PackagingFailureDisposition.TRANSIENT_RETRYABLE, "wrong mode", Duration.ofSeconds(10)
        )).isInstanceOf(StalePackagingLeaseException.class);
        assertThatThrownBy(() -> h.legacyCompleteUseCase.completeWithVerifiedReceipt(
                claimedHybrid.assetId(), claimedHybrid.jobId(), claimedHybrid.packageId(), "hybrid-w1",
                claimedHybrid.leaseGeneration(),
                new VerifiedHlsPackageReceipt(HASH_MANIFEST, 4096L, 5, "[]", clock.now())
        )).isInstanceOf(StalePackagingLeaseException.class);

        // 4. Complete LEGACY job -> Hybrid status on legacyVideoId STILL reports NONE (not SUCCEEDED!) and allows Hybrid enqueue
        ClaimedVideoPackagingLease claimedLegacy = h.claimUseCase.claimNext(
                "legacy-w1", Duration.ofMinutes(5), HLS_PROVIDER, "legacy-bkt", 6, MediaVideoPackagingMode.LEGACY
        ).orElseThrow();
        assertThat(claimedLegacy.jobId()).isEqualTo(legacyJob.getId());
        h.legacyCompleteUseCase.completeWithVerifiedReceipt(
                claimedLegacy.assetId(), claimedLegacy.jobId(), claimedLegacy.packageId(), "legacy-w1",
                claimedLegacy.leaseGeneration(),
                new VerifiedHlsPackageReceipt(HASH_MANIFEST, 4096L, 5, "[]", clock.now())
        );

        HybridPackagingStatusView hybridStatusAfterLegacySucceeded =
                h.manageHybridUseCase.getHybridPackagingStatus(titleId, entryLegacyId);
        assertThat(hybridStatusAfterLegacySucceeded.latestJobStatus()).isEqualTo("NONE");
        assertThat(hybridStatusAfterLegacySucceeded.videoOnlyReady()).isFalse();

        // Hybrid request succeeds after LEGACY job completed
        HybridPackagingRequestOutcomeView hybridAfterLegacy =
                h.manageHybridUseCase.requestHybridPackaging(titleId, entryLegacyId);
        assertThat(hybridAfterLegacy.outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED.name());
    }

    @Test
    @DisplayName("RI-03: Shared audio referenced by another active ScreenEntry is protected fail-closed and NEVER superseded")
    void ri03_sharedAudioReferencedByAnotherActiveEntryIsProtectedFailClosed(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entry1Id = UUID.randomUUID();
        UUID entry2Id = UUID.randomUUID();
        UUID video1Id = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID video2Id = h.registerVideoAsset(MediaVisibility.PUBLIC, ContentHash.of("7".repeat(64)));
        UUID sharedAudioId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");

        h.registerScreenEntry(titleId, entry1Id, video1Id);
        h.entries.put(entry2Id, ScreenEntry.createDraft(
                entry2Id, titleId, "ep-2", ScreenEntryType.FEATURE, null,
                "Feature 2", null, video2Id, null, 12L, clock.now()
        ));
        h.attachAudioTrack(entry1Id, sharedAudioId, ScreenTrackAccessMode.PUBLIC, true);
        h.attachAudioTrack(entry2Id, sharedAudioId, ScreenTrackAccessMode.PUBLIC, true);

        // 1. Entry 1 packages cleanly -> AP1 targets VP1
        h.manageHybridUseCase.requestHybridPackaging(titleId, entry1Id);
        assertThat(h.runOne.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        TrackPackageRecord vp1 = h.trackPkgStore
                .findReadyPackage(video1Id, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        TrackPackageRecord ap1 = h.trackPkgStore
                .findReadyPackage(sharedAudioId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        assertThat(ap1.targetVideoPackageId()).isEqualTo(vp1.id());

        // 2. Entry 2 attempts to package V2 + sharedAudioId -> blocked fail-closed (permanent AUDIO_PACKAGE_TARGET_CONFLICT)
        HybridPackagingRequestOutcomeView req2 = h.manageHybridUseCase.requestHybridPackaging(titleId, entry2Id);
        HlsWorkerRunOutcome outcome2 = h.runOne.runOnce();
        assertThat(outcome2.status()).isEqualTo(HlsWorkerRuntimeStatus.PERMANENT_FAILURE);
        assertThat(outcome2.coreOutcome()).isNotNull();
        assertThat(outcome2.coreOutcome().failureCategory()).isEqualTo("AUDIO_PACKAGE_TARGET_CONFLICT");
        assertThat(outcome2.diagnosticReason()).contains("Refusing to supersede READY AUDIO_ONLY package");

        // AP1 MUST remain READY bound to VP1 — Entry 1 never loses its audio
        TrackPackageRecord ap1After = h.trackPkgStore
                .findReadyPackage(sharedAudioId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        assertThat(ap1After.id()).isEqualTo(ap1.id());
        assertThat(ap1After.targetVideoPackageId()).isEqualTo(vp1.id());
        assertThat(h.trackPkgStore.supersededIds).doesNotContain(ap1.id());

        MediaVideoPackagingJob job2 = h.jobRepo.findById(req2.jobId()).orElseThrow();
        assertThat(job2.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
    }

    @Test
    @DisplayName("RI-03: Eligible supersession + replacement READY insert is atomic and rolls back old READY on insert failure")
    void ri03_atomicSupersessionRollsBackIfReplacementInsertFails(@TempDir Path tmp) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryRuntimeHarness h = new InMemoryRuntimeHarness(clock, tmp);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = h.registerVideoAsset(MediaVisibility.PUBLIC, HASH_VIDEO);
        UUID pubAudioAssetId = h.registerAudioAsset(MediaVisibility.PUBLIC, HASH_AUDIO_PUB, "audio/wav");
        h.registerScreenEntry(titleId, entryId, videoAssetId);
        h.attachAudioTrack(entryId, pubAudioAssetId, ScreenTrackAccessMode.PUBLIC, true);

        // Package v1 cleanly
        h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);
        assertThat(h.runOne.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
        TrackPackageRecord audioForV1 = h.trackPkgStore
                .findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();

        // Advance video to v2 (audio v1 now eligible for supersession because only entryId references it)
        h.advanceVideoVersion(videoAssetId, ContentHash.of("6".repeat(64)));
        h.manageHybridUseCase.requestHybridPackaging(titleId, entryId);

        // Simulate transactional failure inside saveNewReadyPackage for AUDIO_ONLY (rolls back supersession)
        h.trackPkgStore.failNextAudioSaveWithRollback = true;
        HlsWorkerRunOutcome failedRun = h.runOne.runOnce();
        assertThat(failedRun.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);

        // Prior READY audio package MUST remain READY (supersession rolled back atomically)
        TrackPackageRecord audioStillReady = h.trackPkgStore
                .findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS)
                .orElseThrow();
        assertThat(audioStillReady.id()).isEqualTo(audioForV1.id());
        assertThat(audioStillReady.status()).isEqualTo("READY");
    }

    @Test
    @DisplayName("RI-03: Unknown, blank, or null logical access modes are rejected explicitly and never mapped to PUBLIC_HLS")
    void ri03_unknownOrBlankAccessModesRejectedExplicitlyNeverMappedToPublic() {
        for (String invalid : new String[]{null, "", "   ", "RESTRICTED", "INTERNAL", "PUBLIC_HLS", "PRIVATE_HLS"}) {
            assertThatThrownBy(() -> ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> MediaHlsAudioTrackTargetProvider.normalizeAccessMode(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ExpectedAudioTrackDTO(UUID.randomUUID(), invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode("PUBLIC"))
                .isEqualTo(HlsStorageDestination.PUBLIC_HLS);
        assertThat(ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode("PRIVATE"))
                .isEqualTo(HlsStorageDestination.PRIVATE_HLS);
    }

    // -------------------------------------------------------------------------
    // Focused In-Memory Durable Runtime Harness
    // -------------------------------------------------------------------------

    private static final class MutableClock implements ClockPort {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        @Override
        public Instant now() {
            return current.get();
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }
    }

    private static final class InMemoryRuntimeHarness {
        final MutableClock clock;
        final Path tempDir;
        final Map<UUID, MediaAsset> assets = new ConcurrentHashMap<>();
        final Map<String, MediaAssetVersion> versionsByAssetVer = new ConcurrentHashMap<>();
        final Map<UUID, MediaVideoHlsPackage> legacyPackages = new ConcurrentHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new ConcurrentHashMap<>();
        final Map<UUID, ScreenTitle> titles = new ConcurrentHashMap<>();
        final Map<UUID, ScreenEntry> entries = new ConcurrentHashMap<>();
        final List<ScreenEntryAudioTrack> audioTracks = new CopyOnWriteArrayList<>();

        final InMemoryTrackPackageStore trackPkgStore = new InMemoryTrackPackageStore();
        final List<Path> createdTempFiles = new CopyOnWriteArrayList<>();
        final AtomicInteger videoDownloadCalls = new AtomicInteger();
        final AtomicInteger audioDownloadCalls = new AtomicInteger();
        final AtomicInteger videoEncodeCalls = new AtomicInteger();
        final AtomicInteger audioEncodeCalls = new AtomicInteger();

        volatile Runnable onBeforeVideoCoordinatorSave = () -> {};
        volatile Runnable onAfterVideoAdvisoryCheckBeforePublish = () -> {};
        volatile Runnable onAudioCoordinatorExecute = () -> {};
        volatile Runnable onAfterAudioAdvisoryCheckBeforePublish = () -> {};

        final MediaAssetRepositoryPort assetRepo;
        final MediaAssetVersionRepositoryPort versionRepo;
        final MediaVideoHlsPackageRepositoryPort legacyPkgRepo;
        final MediaVideoPackagingJobRepositoryPort jobRepo;
        final CreateMediaVideoPackagingJobUseCase createJobUseCase;
        final ClaimMediaVideoPackagingJobUseCase claimUseCase;
        final HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
        final FailMediaVideoPackagingJobUseCase failUseCase;
        final CompleteVerifiedHlsPackagingUseCase legacyCompleteUseCase;
        final CompleteVerifiedHybridHlsPackagingJobUseCase completeHybridUseCase;
        final ProcessClaimedHybridHlsPackagingLeaseUseCase hybridLeaseProcessor;
        final RunOneHlsPackagingJobUseCase runOne;
        final MediaHlsHybridPackagingContractService enabledContractService;
        final MediaHlsHybridPackagingContractService disabledContractService;
        final ManageScreenEntryHybridPackagingUseCase manageHybridUseCase;
        final AdminScreenEntryTrackController adminController;
        final AdminScreenEntryTrackController disabledAdminController;
        final MediaHlsAudioTrackTargetProvider targetProvider;

        InMemoryRuntimeHarness(MutableClock clock, Path tempDir) {
            this.clock = clock;
            this.tempDir = tempDir;

            this.assetRepo = mock(MediaAssetRepositoryPort.class);
            when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));

            this.versionRepo = mock(MediaAssetVersionRepositoryPort.class);
            when(versionRepo.findByAssetIdAndVersionNumber(any(), anyInt())).thenAnswer(inv ->
                    Optional.ofNullable(versionsByAssetVer.get(inv.getArgument(0) + ":" + inv.getArgument(1))));

            this.legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
            when(legacyPkgRepo.save(any())).thenAnswer(inv -> {
                MediaVideoHlsPackage pkg = inv.getArgument(0);
                legacyPackages.put(pkg.getId(), pkg);
                return pkg;
            });
            when(legacyPkgRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(legacyPackages.get(inv.getArgument(0))));
            when(legacyPkgRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(legacyPackages.get(inv.getArgument(0))));
            when(legacyPkgRepo.findReadyBySourceVersionId(any())).thenAnswer(inv -> {
                UUID svId = inv.getArgument(0);
                return legacyPackages.values().stream()
                        .filter(p -> svId.equals(p.getSourceVersionId()) && p.getStatus() == MediaVideoHlsPackageStatus.READY)
                        .findFirst();
            });
            when(legacyPkgRepo.findBySourceVersionIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID svId = inv.getArgument(0);
                return legacyPackages.values().stream()
                        .filter(p -> svId.equals(p.getSourceVersionId()))
                        .sorted(Comparator.comparing(p -> p.getId().toString()))
                        .toList();
            });

            this.jobRepo = new InMemoryPackagingJobRepo(jobs);

            this.createJobUseCase =
                    new CreateMediaVideoPackagingJobUseCase(assetRepo, versionRepo, jobRepo, legacyPkgRepo, clock);
            this.claimUseCase = new ClaimMediaVideoPackagingJobUseCase(
                    assetRepo, jobRepo, legacyPkgRepo, clock, createSerializingTxManager()
            );
            this.heartbeatUseCase = new HeartbeatMediaVideoPackagingJobUseCase(jobRepo, clock);
            this.failUseCase = new FailMediaVideoPackagingJobUseCase(assetRepo, jobRepo, legacyPkgRepo, clock);
            this.legacyCompleteUseCase = new CompleteVerifiedHlsPackagingUseCase(assetRepo, jobRepo, legacyPkgRepo, clock);
            this.completeHybridUseCase = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                    assetRepo, versionRepo, jobRepo, legacyPkgRepo, trackPkgStore, clock
            );

            ResolveMediaVideoSourceSnapshotUseCase resolveVideo =
                    new ResolveMediaVideoSourceSnapshotUseCase(assetRepo, versionRepo);
            ResolveMediaAudioSourceSnapshotUseCase resolveAudio =
                    new ResolveMediaAudioSourceSnapshotUseCase(assetRepo, versionRepo);

            MediaVideoSourceDownloadPort videoDownloadPort = snap -> {
                videoDownloadCalls.incrementAndGet();
                return createTempDownloadedScope(snap, ".mp4");
            };
            MediaAudioSourceDownloadPort audioDownloadPort = snap -> {
                audioDownloadCalls.incrementAndGet();
                return createTempDownloadedScope(snap.toDownloadMetadataSnapshot(), ".audio");
            };

            // Stub coordinator delegating final publication to the REAL atomic ReadyTrackPackagePublisher
            HybridHlsPackagingCoordinator coordinator = mock(HybridHlsPackagingCoordinator.class);
            when(coordinator.ensureVideoOnlyPackagedOnce(any(), any(), anyInt(), any(), anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        UUID assetId = inv.getArgument(0);
                        UUID versionId = inv.getArgument(1);
                        int verNum = inv.getArgument(2);
                        String leaseToken = inv.getArgument(4);
                        HybridHlsPackagingCoordinator.LeaseFencingCheck leaseCheck = inv.getArgument(5);
                        HybridHlsPackagingCoordinator.ReadyTrackPackagePublisher publisher = inv.getArgument(7);

                        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
                            throw new HybridHlsPackagingCoordinator.StalePackagingLeaseException("Stale pre-encode lease");
                        }
                        videoEncodeCalls.incrementAndGet();
                        onBeforeVideoCoordinatorSave.run();
                        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
                            throw new HybridHlsPackagingCoordinator.StalePackagingLeaseException("Stale pre-save lease");
                        }
                        // Deterministic hook strictly AFTER advisory check passed, BEFORE atomic publish
                        onAfterVideoAdvisoryCheckBeforePublish.run();
                        UUID pkgId = UUID.randomUUID();
                        UUID pkgUuid = UUID.randomUUID();
                        String prefix = HlsPackageKeyValidator
                                .buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, assetId, verNum, pkgUuid).value();
                        com.universe.media.domain.HlsEncodingProfile effectiveProfile = inv.getArgument(11);
                        Integer effectiveSegDur = inv.getArgument(12);
                        String effectivePreset = inv.getArgument(13);
                        Instant now = clock.now();
                        TrackPackageRecord rec = new TrackPackageRecord(
                                pkgId, assetId, versionId, verNum, pkgUuid,
                                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                                HLS_PROVIDER.value(), PUBLIC_BUCKET, prefix, prefix + "master.m3u8",
                                HASH_MANIFEST.value(), null, effectiveSegDur != null ? effectiveSegDur : 6, 12.0, null, null,
                                "[{\"tier\":\"720p\",\"playlist\":\"video/720p/playlist.m3u8\"}]", "{}",
                                4096L, 5, "READY", now, now, now,
                                effectiveProfile != null ? effectiveProfile.id() : "compat-h264-v1",
                                effectivePreset,
                                com.universe.media.domain.HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX,
                                1L
                        );
                        return publisher != null ? publisher.publish(rec) : trackPkgStore.saveNewReadyPackage(rec);
                    });

            when(coordinator.packageAudioOnlyTrack(any(), any(), anyInt(), any(), any(), any(), anyInt(), any(), anyDouble(), anyInt(), anyString(), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        UUID audioId = inv.getArgument(0);
                        UUID versionId = inv.getArgument(1);
                        int verNum = inv.getArgument(2);
                        HlsStorageDestination dest = inv.getArgument(4);
                        UUID targetVideoPkgId = inv.getArgument(5);
                        int segDur = inv.getArgument(9);
                        String leaseToken = inv.getArgument(10);
                        HybridHlsPackagingCoordinator.LeaseFencingCheck leaseCheck = inv.getArgument(11);
                        HybridHlsPackagingCoordinator.ReadyTrackPackagePublisher publisher = inv.getArgument(13);

                        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
                            throw new HybridHlsPackagingCoordinator.StalePackagingLeaseException("Stale pre-audio lease");
                        }
                        onAudioCoordinatorExecute.run();
                        audioEncodeCalls.incrementAndGet();
                        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
                            throw new HybridHlsPackagingCoordinator.StalePackagingLeaseException("Stale pre-audio-save lease");
                        }
                        // Deterministic hook strictly AFTER advisory check passed, BEFORE atomic publish
                        onAfterAudioAdvisoryCheckBeforePublish.run();
                        Instant now = clock.now();
                        UUID pkgId = UUID.randomUUID();
                        UUID pkgUuid = UUID.randomUUID();
                        String prefix = HlsPackageKeyValidator
                                .buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, audioId, verNum, pkgUuid).value();
                        String bucket = dest == HlsStorageDestination.PUBLIC_HLS ? PUBLIC_BUCKET : PRIVATE_BUCKET;
                        TrackPackageRecord rec = new TrackPackageRecord(
                                pkgId, audioId, versionId, verNum, pkgUuid,
                                HlsPackageMode.AUDIO_ONLY, dest,
                                HLS_PROVIDER.value(), bucket, prefix, prefix + "playlist.m3u8",
                                HASH_MANIFEST.value(), targetVideoPkgId, segDur, 12.0, 48000, 2,
                                "{\"audio\":true}", "{}", 2048L, 4, "READY", now, now, now
                        );
                        return publisher != null ? publisher.publish(rec) : trackPkgStore.saveNewReadyPackage(rec);
                    });

            ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
            when(titleRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(titles.get(inv.getArgument(0))));

            ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
            when(entryRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(entries.get(inv.getArgument(0))));
            when(entryRepo.findEntryIdsByVideoMediaAssetId(any())).thenAnswer(inv -> {
                UUID vid = inv.getArgument(0);
                return entries.values().stream()
                        .filter(e -> vid.equals(e.getVideoMediaAssetId()))
                        .map(ScreenEntry::getId)
                        .toList();
            });
            when(entryRepo.findEntryVideoBindingsByEntryIds(any())).thenAnswer(inv -> {
                Collection<UUID> eids = inv.getArgument(0);
                return eids.stream()
                        .map(entries::get)
                        .filter(e -> e != null)
                        .sorted(Comparator.comparing(ScreenEntry::getId))
                        .map(e -> new ScreenEntryRepositoryPort.EntryVideoBinding(e.getId(), e.getVideoMediaAssetId()))
                        .toList();
            });

            ScreenEntryAudioTrackRepositoryPort audioTrackRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
            when(audioTrackRepo.findByScreenEntryId(any())).thenAnswer(inv -> {
                UUID eid = inv.getArgument(0);
                return audioTracks.stream().filter(t -> eid.equals(t.getScreenEntryId())).toList();
            });
            when(audioTrackRepo.findByScreenEntryIdIn(any())).thenAnswer(inv -> {
                Collection<UUID> eids = inv.getArgument(0);
                return audioTracks.stream().filter(t -> eids.contains(t.getScreenEntryId())).toList();
            });
            when(audioTrackRepo.findByAudioMediaAssetIdOrderByIdAscForUpdate(any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                return audioTracks.stream()
                        .filter(t -> aid.equals(t.getAudioMediaAssetId()))
                        .sorted(Comparator.comparing(t -> t.getId().toString()))
                        .toList();
            });

            this.targetProvider = new ScreenHlsAudioTrackTargetAdapter(entryRepo, audioTrackRepo);

            this.hybridLeaseProcessor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                    resolveVideo,
                    resolveAudio,
                    videoDownloadPort,
                    audioDownloadPort,
                    coordinator,
                    trackPkgStore,
                    List.of(targetProvider),
                    completeHybridUseCase,
                    failUseCase,
                    HLS_PROVIDER,
                    PUBLIC_BUCKET,
                    new HlsPackagingArtifactLimits(1000, 64L * 1024L * 1024L, Duration.ofSeconds(30), Duration.ofMinutes(10))
            );

            this.runOne = createSecondWorker("hybrid-worker-1");

            this.enabledContractService = new MediaHlsHybridPackagingContractService(
                    assetRepo, versionRepo, jobRepo, trackPkgStore, createJobUseCase, true
            );
            this.disabledContractService = new MediaHlsHybridPackagingContractService(
                    assetRepo, versionRepo, jobRepo, trackPkgStore, createJobUseCase, false
            );
            this.manageHybridUseCase = new ManageScreenEntryHybridPackagingUseCase(
                    titleRepo, entryRepo, audioTrackRepo, new ScreenHybridPackagingAdapter(enabledContractService)
            );
            this.adminController = new AdminScreenEntryTrackController(
                    mock(ManageScreenEntryTracksUseCase.class),
                    mock(ManageScreenTrackVisibilityTransitionUseCase.class),
                    manageHybridUseCase
            );
            this.disabledAdminController = new AdminScreenEntryTrackController(
                    mock(ManageScreenEntryTracksUseCase.class),
                    mock(ManageScreenTrackVisibilityTransitionUseCase.class),
                    new ManageScreenEntryHybridPackagingUseCase(
                            titleRepo, entryRepo, audioTrackRepo, new ScreenHybridPackagingAdapter(disabledContractService)
                    )
            );
        }

        RunOneHlsPackagingJobUseCase createSecondWorker(String workerId) {
            HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                    workerId, 1, Duration.ofMinutes(5), Duration.ofSeconds(30),
                    Duration.ofSeconds(15), Duration.ofMinutes(30), Duration.ofSeconds(5),
                    HLS_PROVIDER, PUBLIC_BUCKET, 6,
                    MediaVideoPackagingMode.HYBRID
            );
            return new RunOneHlsPackagingJobUseCase(
                    ALWAYS_ADMIT, claimUseCase, heartbeatUseCase, hybridLeaseProcessor, policy, clock
            );
        }

        UUID registerVideoAsset(MediaVisibility vis, ContentHash hash) {
            UUID assetId = UUID.randomUUID();
            Instant now = clock.now();
            MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, vis, null, now);
            MediaAssetVersion v1 = MediaAssetVersion.create(
                    UUID.randomUUID(), assetId, 1,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("videos/" + assetId + "/v1.mp4")),
                    null, hash, ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of("video/mp4"), 1024L, "video.mp4", now
            );
            assets.put(assetId, asset);
            versionsByAssetVer.put(assetId + ":1", v1);
            return assetId;
        }

        void advanceVideoVersion(UUID videoAssetId, ContentHash newHash) {
            MediaAsset asset = assets.get(videoAssetId);
            Instant now = clock.now();
            int nextVer = asset.registerNextVersion(now);
            MediaAssetVersion vNext = MediaAssetVersion.create(
                    UUID.randomUUID(), videoAssetId, nextVer,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("videos/" + videoAssetId + "/v" + nextVer + ".mp4")),
                    null, newHash, ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of("video/mp4"), 2048L, "video-v" + nextVer + ".mp4", now
            );
            versionsByAssetVer.put(videoAssetId + ":" + nextVer, vNext);
        }

        UUID registerAudioAsset(MediaVisibility vis, ContentHash hash, String mime) {
            UUID assetId = UUID.randomUUID();
            Instant now = clock.now();
            MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.AUDIO, vis, null, now);
            MediaAssetVersion v1 = MediaAssetVersion.create(
                    UUID.randomUUID(), assetId, 1,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("audios/" + assetId + "/v1.wav")),
                    null, hash, ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of(mime), 512L, "audio.wav", now
            );
            assets.put(assetId, asset);
            versionsByAssetVer.put(assetId + ":1", v1);
            return assetId;
        }

        void registerScreenEntry(UUID titleId, UUID entryId, UUID videoAssetId) {
            Instant now = clock.now();
            titles.put(titleId, ScreenTitle.createDraft(
                    titleId, "test-title-" + titleId.toString().substring(0, 8), "Test Title",
                    ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, now
            ));
            entries.put(entryId, ScreenEntry.createDraft(
                    entryId, titleId, "ep-1", ScreenEntryType.FEATURE, null,
                    "Feature", null, videoAssetId, null, 12L, now
            ));
        }

        void attachAudioTrack(UUID entryId, UUID audioAssetId, ScreenTrackAccessMode mode, boolean isDefault) {
            audioTracks.add(ScreenEntryAudioTrack.createDraft(
                    UUID.randomUUID(), entryId, audioAssetId, ScreenTrackKind.ORIGINAL,
                    "vi", "Vietnamese", mode, isDefault, audioTracks.size(), clock.now()
            ));
        }

        private DownloadedSourceScope createTempDownloadedScope(MediaVideoSourceSnapshot snap, String suffix) {
            try {
                Path f = Files.createTempFile(tempDir, "test-src-", suffix);
                Files.writeString(f, "synthetic-source");
                createdTempFiles.add(f);
                return new DownloadedSourceScope() {
                    private boolean closed = false;

                    @Override
                    public Path sourceFile() {
                        if (closed) {
                            throw new IllegalStateException("closed");
                        }
                        return f;
                    }

                    @Override public MediaVideoSourceSnapshot snapshot() { return snap; }
                    @Override public ContentHash verifiedSha256() { return snap.expectedContentHash(); }
                    @Override public long verifiedSizeBytes() { return snap.expectedSizeBytes(); }
                    @Override public boolean isClosed() { return closed; }

                    @Override
                    public void close() throws IOException {
                        closed = true;
                        Files.deleteIfExists(f);
                    }
                };
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        }
    }

    private static final class InMemoryPackagingJobRepo implements MediaVideoPackagingJobRepositoryPort {
        private final Map<UUID, MediaVideoPackagingJob> store;

        InMemoryPackagingJobRepo(Map<UUID, MediaVideoPackagingJob> store) {
            this.store = store;
        }

        @Override
        public synchronized MediaVideoPackagingJob save(MediaVideoPackagingJob job) {
            store.put(job.getId(), job);
            return job;
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJob> findById(UUID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID sourceVersionId) {
            return store.values().stream()
                    .filter(j -> sourceVersionId.equals(j.getSourceVersionId()))
                    .filter(j -> j.getStatus() == MediaVideoPackagingJobStatus.PENDING
                            || j.getStatus() == MediaVideoPackagingJobStatus.LEASED)
                    .findFirst();
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJob> findLatestBySourceVersionId(UUID sourceVersionId) {
            return store.values().stream()
                    .filter(j -> sourceVersionId.equals(j.getSourceVersionId()))
                    .max(Comparator.comparing(MediaVideoPackagingJob::getCreatedAt)
                            .thenComparing(j -> j.getId().toString()));
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJob> findLatestBySourceVersionIdAndPackagingMode(
                UUID sourceVersionId, MediaVideoPackagingMode mode
        ) {
            return store.values().stream()
                    .filter(j -> sourceVersionId.equals(j.getSourceVersionId()) && j.getPackagingMode() == mode)
                    .max(Comparator.comparing(MediaVideoPackagingJob::getCreatedAt)
                            .thenComparing(j -> j.getId().toString()));
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID sourceVersionId) {
            return highestPriority(store.values().stream()
                    .filter(j -> sourceVersionId.equals(j.getSourceVersionId()))
                    .map(MediaVideoPackagingJob::getStatus)
                    .toList());
        }

        @Override
        public synchronized Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionIdAndPackagingMode(
                UUID sourceVersionId, MediaVideoPackagingMode mode
        ) {
            return highestPriority(store.values().stream()
                    .filter(j -> sourceVersionId.equals(j.getSourceVersionId()) && j.getPackagingMode() == mode)
                    .map(MediaVideoPackagingJob::getStatus)
                    .toList());
        }

        private static Optional<MediaVideoPackagingJobStatus> highestPriority(List<MediaVideoPackagingJobStatus> statuses) {
            if (statuses.contains(MediaVideoPackagingJobStatus.SUCCEEDED)) {
                return Optional.of(MediaVideoPackagingJobStatus.SUCCEEDED);
            }
            if (statuses.contains(MediaVideoPackagingJobStatus.FAILED)) {
                return Optional.of(MediaVideoPackagingJobStatus.FAILED);
            }
            if (statuses.contains(MediaVideoPackagingJobStatus.CANCELLED)) {
                return Optional.of(MediaVideoPackagingJobStatus.CANCELLED);
            }
            return Optional.empty();
        }

        @Override
        public synchronized List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return store.values().stream().filter(j -> assetId.equals(j.getAssetId())).toList();
        }

        @Override
        public synchronized List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit) {
            return findClaimableCandidates(MediaVideoPackagingMode.LEGACY, now, limit);
        }

        @Override
        public synchronized List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
                MediaVideoPackagingMode mode, Instant now, int limit
        ) {
            return store.values().stream()
                    .filter(j -> j.getPackagingMode() == mode && j.isClaimableAt(now))
                    .sorted(Comparator.comparing(MediaVideoPackagingJob::getNextAttemptAt)
                            .thenComparing(MediaVideoPackagingJob::getCreatedAt))
                    .limit(limit)
                    .map(j -> new MediaVideoPackagingJobCandidate(j.getId(), j.getAssetId()))
                    .toList();
        }

        @Override
        public synchronized int updateHeartbeatIfLeaseMatches(
                UUID jobId, String leaseOwner, long leaseGeneration,
                Instant now, Instant heartbeatAt, Instant leaseExpiresAt, Instant updatedAt
        ) {
            return updateHeartbeatIfLeaseMatches(
                    jobId, MediaVideoPackagingMode.LEGACY, leaseOwner, leaseGeneration,
                    now, heartbeatAt, leaseExpiresAt, updatedAt
            );
        }

        @Override
        public synchronized int updateHeartbeatIfLeaseMatches(
                UUID jobId, MediaVideoPackagingMode mode, String leaseOwner, long leaseGeneration,
                Instant now, Instant heartbeatAt, Instant leaseExpiresAt, Instant updatedAt
        ) {
            MediaVideoPackagingJob job = store.get(jobId);
            if (job == null
                    || job.getPackagingMode() != mode
                    || job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                    || !leaseOwner.equals(job.getLeaseOwner())
                    || job.getLeaseGeneration() != leaseGeneration
                    || !job.isLeaseActiveAt(now)) {
                return 0;
            }
            return 1;
        }

        @Override
        public synchronized boolean existsByAssetId(UUID assetId) {
            return store.values().stream().anyMatch(j -> assetId.equals(j.getAssetId()));
        }
    }

    private static final class InMemoryTrackPackageStore implements MediaHlsTrackPackagePort {
        final Map<UUID, TrackPackageRecord> records = new LinkedHashMap<>();
        final List<UUID> supersededIds = new ArrayList<>();
        volatile boolean failNextAudioSaveWithRollback = false;
        private TrackPackageRecord lastSupersededSnapshot = null;

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackage(
                UUID assetId, int sourceVersionNumber, HlsPackageMode packageMode, HlsStorageDestination destination
        ) {
            return records.values().stream()
                    .filter(r -> "READY".equals(r.status())
                            && assetId.equals(r.assetId())
                            && r.sourceVersionNumber() == sourceVersionNumber
                            && r.packageMode() == packageMode
                            && r.destination() == destination)
                    .findFirst();
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findById(UUID packageId) {
            return Optional.ofNullable(records.get(packageId));
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackageForUpdate(
                UUID assetId, int sourceVersionNumber, HlsPackageMode packageMode, HlsStorageDestination destination
        ) {
            return findReadyPackage(assetId, sourceVersionNumber, packageMode, destination);
        }

        @Override
        public synchronized boolean hasAnyPublicPackageExposure(UUID assetId) {
            return records.values().stream()
                    .anyMatch(r -> assetId.equals(r.assetId()) && r.destination() == HlsStorageDestination.PUBLIC_HLS);
        }

        @Override
        public synchronized boolean existsByAssetId(UUID assetId) {
            return records.values().stream().anyMatch(r -> assetId.equals(r.assetId()));
        }

        @Override
        public synchronized boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) {
            return records.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && r.targetVideoPackageId() != null
                            && records.values().stream().anyMatch(v ->
                                    v.id().equals(r.targetVideoPackageId()) && videoAssetId.equals(v.assetId())));
        }

        @Override
        public synchronized boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
            return targetVideoPackageId != null && records.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && "READY".equals(r.status())
                            && targetVideoPackageId.equals(r.targetVideoPackageId()));
        }

        @Override
        public synchronized List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return records.values().stream()
                    .filter(r -> assetId.equals(r.assetId()))
                    .sorted(java.util.Comparator.comparing(r -> r.id().toString()))
                    .toList();
        }

        @Override
        public synchronized void markAbandonedWithoutRemoteDelete(UUID packageId, String failureReason, Instant abandonedAt, Instant purgeAfter) {
            TrackPackageRecord existing = records.get(packageId);
            if (existing != null && "PROCESSING".equals(existing.status())) {
                records.put(packageId, new TrackPackageRecord(
                        existing.id(), existing.assetId(), existing.sourceVersionId(), existing.sourceVersionNumber(),
                        existing.packageUuid(), existing.packageMode(), existing.destination(),
                        existing.storageProviderId(), existing.storageBucketName(), existing.basePrefix(),
                        existing.entryManifestKey(), existing.entryManifestSha256(), existing.targetVideoPackageId(),
                        existing.segmentDurationSeconds(), existing.durationSeconds(), existing.sampleRateHz(),
                        existing.channels(), existing.renditionsJson(), existing.artifactsManifestJson(),
                        existing.totalSizeBytes(), existing.objectCount(), "ABANDONED",
                        existing.createdAt(), existing.verifiedAt(), existing.readyAt()
                ));
            }
        }

        @Override
        public synchronized TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) {
            if (failNextAudioSaveWithRollback && record.packageMode() == HlsPackageMode.AUDIO_ONLY) {
                failNextAudioSaveWithRollback = false;
                if (lastSupersededSnapshot != null) {
                    records.put(lastSupersededSnapshot.id(), lastSupersededSnapshot);
                    supersededIds.remove(lastSupersededSnapshot.id());
                    lastSupersededSnapshot = null;
                }
                throw new IllegalStateException("Simulated persistence failure triggering TX rollback");
            }
            lastSupersededSnapshot = null;
            records.put(record.id(), record);
            return record;
        }

        @Override
        public synchronized void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
            TrackPackageRecord existing = records.get(packageId);
            if (existing != null) {
                lastSupersededSnapshot = existing;
                supersededIds.add(packageId);
                records.put(packageId, new TrackPackageRecord(
                        existing.id(), existing.assetId(), existing.sourceVersionId(), existing.sourceVersionNumber(),
                        existing.packageUuid(), existing.packageMode(), existing.destination(),
                        existing.storageProviderId(), existing.storageBucketName(), existing.basePrefix(),
                        existing.entryManifestKey(), existing.entryManifestSha256(), existing.targetVideoPackageId(),
                        existing.segmentDurationSeconds(), existing.durationSeconds(), existing.sampleRateHz(),
                        existing.channels(), existing.renditionsJson(), existing.artifactsManifestJson(),
                        existing.totalSizeBytes(), existing.objectCount(), "SUPERSEDED",
                        existing.createdAt(), existing.verifiedAt(), existing.readyAt()
                ));
            }
        }

        @Override public RevocationOutboxRecord enqueueRevocationIdempotent(String k, String t, String s, long e, Instant n) { return null; }
        @Override public List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant n, int l) { return List.of(); }
        @Override public boolean hasUnacknowledgedOlderOutboxEvent(String s, long seq) { return false; }
        @Override public DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID id, Instant n, Instant l) { return DispatchClaimOutcome.skipped(); }
        @Override public boolean markOutboxAcknowledgedIfClaimHeld(UUID id, Instant e, Long v, Instant a) { return false; }
        @Override public boolean markOutboxRetryOrFailedIfClaimHeld(UUID id, Instant e, Long v, int c, Instant na, boolean tf, String err, Instant n) { return false; }
        @Override public boolean areTrackAndEntryRevocationsSynchronized(UUID t, UUID e, long ep) { return false; }
        @Override public TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord sealVerifiedProcessingPackage(UUID packageId, TrackPackageRecord verifiedProcessingState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findProcessingPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId, HlsPackageMode packageMode, HlsStorageDestination destination) { return List.of(); }
        @Override public TrackPackageRecord activateProcessingPackageToReady(UUID packageId, TrackPackageRecord verifiedReadyState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) { return List.of(); }
        @Override public void rebindAudioPackageTargetVideo(UUID audioPackageId, UUID expectedFromVideoPackageId, UUID toVideoPackageId, String transitionType, UUID jobId, Instant transitionedAt) { throw new UnsupportedOperationException(); }
        @Override public List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) { return List.of(); }
    }
}
