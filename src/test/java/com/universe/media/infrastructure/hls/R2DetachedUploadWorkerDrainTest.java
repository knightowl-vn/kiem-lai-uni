package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingOutcomeStatus;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRunOutcome;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
import com.universe.media.application.hls.HlsWorkerShutdownResult;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.hls.VerifiedHlsPackageReceipt;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsRemotePackageVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadedPackageVerification;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.r2hls.R2HlsPackageStorageAdapter;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3B2-CORRECTIVE01: Real R2 Detached Upload Drain & Admission Permit Ownership Tests")
class R2DetachedUploadWorkerDrainTest {

    private static final String WORKER_ID = "worker-r2-drain-01";
    private static final String BUCKET = "kiemlai-hls-priv";
    private static final StorageProviderId R2_HLS = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final UUID JOB_ID = UUID.fromString("10101010-2020-3030-4040-505050505050");
    private static final UUID ASSET_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID SOURCE_VERSION_ID = UUID.fromString("22222222-3333-4444-5555-666666666666");
    private static final UUID PACKAGE_ID = UUID.fromString("33333333-4444-5555-6666-777777777777");
    private static final UUID PACKAGE_UUID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    private static final ContentHash SOURCE_HASH = ContentHash.of(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    );

    @Test
    @DisplayName("B1-B5, B7, B9: Detached R2 upload after heartbeat rejection keeps permit held, blocks 2nd run, ignores premature shutdown, preserves scratch, then releases once cleanly")
    void detachedUploadAfterHeartbeatLossHoldsPermitBlocksNextRunIgnoresPrematureShutdownPreservesScratchAndReleasesExactlyOnceOnExit(
            @TempDir Path tempDir
    ) throws Exception {
        Path downloadTempRoot = Files.createDirectories(tempDir.resolve("src-temp"));
        Path scratchRoot = Files.createDirectories(tempDir.resolve("hls-scratch"));
        Path sourceFile = Files.write(downloadTempRoot.resolve("source.mp4"), new byte[]{1, 2, 3, 4});

        ClockPort clockPort = Instant::now;
        ClaimedVideoPackagingLease lease = sampleLease(clockPort.now().plusSeconds(10));

        LocalHlsWorkerAdmissionCoordinator realAdmission = createAdmissionCoordinator(downloadTempRoot, scratchRoot);
        CountingAdmissionPort admissionPort = new CountingAdmissionPort(realAdmission);

        CountDownLatch putStartedLatch = new CountDownLatch(1);
        CountDownLatch releasePutLatch = new CountDownLatch(1);
        AtomicBoolean allowHeartbeat = new AtomicBoolean(true);

        S3Client s3Client = mock(S3Client.class);
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
            putStartedLatch.countDown();
            awaitUninterruptibly(releasePutLatch);
            return PutObjectResponse.builder().build();
        });

        R2HlsPackageStorageAdapter r2Adapter = new R2HlsPackageStorageAdapter(shortTimeoutR2Props(), s3Client);
        LocalFfmpegHlsPackagingPortAdapter localPackagingPort = new LocalFfmpegHlsPackagingPortAdapter(
                createSyntheticEngine(scratchRoot)
        );

        ClaimMediaVideoPackagingJobUseCase claimUseCase = mockClaimUseCase(lease);
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(heartbeatUseCase.execute(any(), any(), anyLong(), any())).thenAnswer(inv -> allowHeartbeat.get());

        ResolveMediaVideoSourceSnapshotUseCase resolveSnapshotUseCase = mockResolveSnapshotUseCase();
        MediaVideoSourceDownloadPort downloadPort = snapshot -> nonClosingTempSourceScope(snapshot, sourceFile);
        CompleteVerifiedHlsPackagingUseCase completeUseCase = mock(CompleteVerifiedHlsPackagingUseCase.class);
        FailMediaVideoPackagingJobUseCase failUseCase = mockFailUseCase();

        ProcessClaimedHlsPackagingLeaseUseCase coreUseCase = new ProcessClaimedHlsPackagingLeaseUseCase(
                resolveSnapshotUseCase,
                downloadPort,
                localPackagingPort,
                r2Adapter,
                completeUseCase,
                failUseCase,
                R2_HLS,
                BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                WORKER_ID,
                1,
                Duration.ofSeconds(10),
                Duration.ofMillis(40),
                Duration.ofMillis(20),
                Duration.ofMinutes(2),
                Duration.ofMillis(80),
                R2_HLS,
                BUCKET,
                6
        );
        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admissionPort,
                claimUseCase,
                heartbeatUseCase,
                coreUseCase,
                policy,
                clockPort
        );

        ExecutorService testRunner = Executors.newSingleThreadExecutor();
        try {
            Future<HlsWorkerRunOutcome> runFuture = testRunner.submit(runtime::runOnce);

            // Wait until the R2 executor thread is physically blocked inside S3Client.putObject(...)
            assertThat(putStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(admissionPort.availablePermits()).isZero();

            // Simulate lease loss detected by heartbeat while R2 S3 putObject is still blocked.
            allowHeartbeat.set(false);

            // Runtime must wake on heartbeat cancellation + B1 exit and finish bounded drain WITHOUT waiting 2m.
            HlsWorkerRunOutcome outcome = runFuture.get(6, TimeUnit.SECONDS);
            assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(outcome.safelyDrained()).isFalse();
            assertThat(outcome.stage()).isEqualTo("DETACHED_UPLOAD_DRAIN_TIMEOUT");
            assertThat(outcome.diagnosticReason()).contains("Detached storage upload workers");
            assertThat(outcome.elapsedDuration()).isLessThan(Duration.ofSeconds(8));

            // B1 & B2: While detached physical upload worker still runs, permit remains occupied (0 free).
            assertThat(admissionPort.availablePermits()).isZero();
            assertThat(admissionPort.releaseCalls()).isZero();

            // B3: Second invocation must be rejected at admission without claiming any DB job.
            HlsWorkerRunOutcome secondRun = runtime.runOnce();
            assertThat(secondRun.status()).isEqualTo(HlsWorkerRuntimeStatus.ADMISSION_REJECTED);
            assertThat(secondRun.diagnosticReason()).contains("CONCURRENCY_LIMIT_REACHED");
            verify(claimUseCase, times(1)).claimNext(any(), any(), any(), any(), anyInt());

            // B7: Shutdown while detached work stays active returns safelyDrained=false without premature permit release.
            HlsWorkerShutdownResult shutdownWhileDetached = runtime.shutdown();
            assertThat(shutdownWhileDetached.safelyDrained()).isFalse();
            assertThat(shutdownWhileDetached.remainingActiveTaskCount()).isGreaterThanOrEqualTo(1);
            assertThat(admissionPort.availablePermits()).isZero();
            assertThat(admissionPort.releaseCalls()).isZero();

            // B5: Packaging scratch directory and artifact files remain intact while detached reader holds active scope.
            assertThat(countRegularFiles(scratchRoot)).isGreaterThan(0L);

            // B9: Detached upload failure must never issue R2 delete calls.
            verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
            verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));

            // Now let the detached S3 upload worker finish and exit cleanly.
            releasePutLatch.countDown();
            awaitUntil(() -> admissionPort.availablePermits() == 1, Duration.ofSeconds(5));

            // B4 & B5: Permit returned exactly once, scratch directory deleted by final ActiveUsagePin close, still zero deletes.
            assertThat(admissionPort.availablePermits()).isEqualTo(1);
            assertThat(admissionPort.releaseCalls()).isEqualTo(1);
            HlsWorkerShutdownResult shutdownAfterDrain = runtime.shutdown();
            assertThat(shutdownAfterDrain.safelyDrained()).isTrue();
            assertThat(shutdownAfterDrain.remainingActiveTaskCount()).isZero();
            assertThat(admissionPort.availablePermits()).isEqualTo(1);
            assertThat(admissionPort.releaseCalls()).isEqualTo(1);
            assertThat(countRegularFiles(scratchRoot)).isZero();
            assertThat(countEntries(scratchRoot)).isZero();
            verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
            verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
            verify(completeUseCase, never()).completeWithVerifiedReceipt(any(), any(), any(), any(), anyLong(), any());
        } finally {
            releasePutLatch.countDown();
            testRunner.shutdownNow();
            runtime.shutdown();
        }
    }

    @Test
    @DisplayName("B6: Detached upload finishing BEFORE B1 thread holds permit until B1 exits, and simultaneous exit releases permit exactly once")
    void detachedUploadFinishingBeforeB1ThreadHoldsPermitUntilB1ExitsAndRacesWithoutDoubleRelease(
            @TempDir Path tempDir
    ) throws Exception {
        // Part A: Detached R2 worker exits BEFORE B1 thread finishes failUseCase.
        Path downloadTempRoot = Files.createDirectories(tempDir.resolve("partA-src"));
        Path scratchRoot = Files.createDirectories(tempDir.resolve("partA-scratch"));
        Path sourceFile = Files.write(downloadTempRoot.resolve("source.mp4"), new byte[]{1, 2, 3});

        ClockPort clockPort = Instant::now;
        ClaimedVideoPackagingLease lease = sampleLease(clockPort.now().plusSeconds(30));

        CountingAdmissionPort admissionPort = new CountingAdmissionPort(
                createAdmissionCoordinator(downloadTempRoot, scratchRoot)
        );

        CountDownLatch releasePutLatch = new CountDownLatch(1);
        CountDownLatch enteredScopeCloseLatch = new CountDownLatch(1);
        CountDownLatch enteredFailUseCaseLatch = new CountDownLatch(1);
        CountDownLatch allowFailUseCaseExitLatch = new CountDownLatch(1);

        S3Client s3Client = mock(S3Client.class);
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
            awaitUninterruptibly(releasePutLatch);
            return PutObjectResponse.builder().build();
        });

        R2HlsPackageStorageAdapter r2Adapter = new R2HlsPackageStorageAdapter(shortTimeoutR2Props(), s3Client);
        LocalFfmpegHlsPackagingPortAdapter realPackagingPort = new LocalFfmpegHlsPackagingPortAdapter(
                createSyntheticEngine(scratchRoot)
        );
        com.universe.media.application.hls.HlsLocalPackagingPort signalingPackagingPort = cmd -> {
            com.universe.media.application.hls.PreparedHlsPackageScope delegate = realPackagingPort.preparePackage(cmd);
            return new com.universe.media.application.hls.PreparedHlsPackageScope() {
                @Override public int segmentDurationSeconds() { return delegate.segmentDurationSeconds(); }
                @Override public com.universe.media.application.ports.storage.HlsExpectedArtifactManifest expectedManifest() { return delegate.expectedManifest(); }
                @Override public HlsArtifactStreamSource artifactStreamSource() { return delegate.artifactStreamSource(); }
                @Override public int objectCount() { return delegate.objectCount(); }
                @Override public long totalSizeBytes() { return delegate.totalSizeBytes(); }
                @Override public boolean isClosed() { return delegate.isClosed(); }
                @Override
                public void close() throws IOException {
                    enteredScopeCloseLatch.countDown();
                    delegate.close();
                }
            };
        };

        FailMediaVideoPackagingJobUseCase failUseCase = mock(FailMediaVideoPackagingJobUseCase.class);
        when(failUseCase.execute(any(), any(), any(), anyLong(), any(PackagingFailureDisposition.class), any(), any()))
                .thenAnswer(inv -> {
                    enteredFailUseCaseLatch.countDown();
                    awaitUninterruptibly(allowFailUseCaseExitLatch);
                    return mock(MediaVideoPackagingJob.class);
                });

        ProcessClaimedHlsPackagingLeaseUseCase coreUseCase = new ProcessClaimedHlsPackagingLeaseUseCase(
                mockResolveSnapshotUseCase(),
                snapshot -> nonClosingTempSourceScope(snapshot, sourceFile),
                signalingPackagingPort,
                r2Adapter,
                mock(CompleteVerifiedHlsPackagingUseCase.class),
                failUseCase,
                R2_HLS,
                BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );

        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(heartbeatUseCase.execute(any(), any(), anyLong(), any())).thenReturn(true);

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                WORKER_ID,
                1,
                Duration.ofSeconds(30),
                Duration.ofSeconds(5),
                Duration.ofSeconds(1),
                Duration.ofMinutes(2),
                Duration.ofMillis(200),
                R2_HLS,
                BUCKET,
                6
        );
        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admissionPort,
                mockClaimUseCase(lease),
                heartbeatUseCase,
                coreUseCase,
                policy,
                clockPort
        );

        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<HlsWorkerRunOutcome> runFuture = runner.submit(runtime::runOnce);

            // After 1s uploadStageTimeout + 1s awaitZeroPhysicalWorkers, R2 detaches and throws StorageException,
            // reaching preparedScope.close() while the detached S3 thread still runs.
            assertThat(enteredScopeCloseLatch.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(admissionPort.availablePermits()).isZero();

            // Unblock S3 worker BEFORE B1 reaches/leaves failUseCase -> detached worker finishes FIRST!
            releasePutLatch.countDown();
            assertThat(enteredFailUseCaseLatch.await(5, TimeUnit.SECONDS)).isTrue();
            // Permit MUST remain held (0 free) while B1 thread itself has not exited yet!
            assertThat(admissionPort.availablePermits()).isZero();
            assertThat(admissionPort.releaseCalls()).isZero();

            // Now let B1 thread exit -> safelyDrained=true and permit released ONCE (1, not 2!).
            allowFailUseCaseExitLatch.countDown();
            HlsWorkerRunOutcome outcome = runFuture.get(5, TimeUnit.SECONDS);
            assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
            assertThat(outcome.safelyDrained()).isTrue();
            assertThat(admissionPort.availablePermits()).isEqualTo(1);
            assertThat(admissionPort.releaseCalls()).isEqualTo(1);
            assertThat(countEntries(scratchRoot)).isZero();
        } finally {
            releasePutLatch.countDown();
            allowFailUseCaseExitLatch.countDown();
            runner.shutdownNow();
            runtime.shutdown();
        }

        // Part B: Simultaneous barrier race between detached child PhysicalUploadHandle exit and B1 thread exit.
        for (int trial = 0; trial < 8; trial++) {
            Path bSrc = Files.createDirectories(tempDir.resolve("race-src-" + trial));
            Path bScratch = Files.createDirectories(tempDir.resolve("race-scratch-" + trial));
            CountingAdmissionPort raceAdmission = new CountingAdmissionPort(createAdmissionCoordinator(bSrc, bScratch));
            CyclicBarrier startRaceBarrier = new CyclicBarrier(2);
            CountDownLatch childReleased = new CountDownLatch(1);
            ExecutorService childPool = Executors.newSingleThreadExecutor();

            HlsPackageArtifactStoragePort racePort = new HlsPackageArtifactStoragePort() {
                @Override
                public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand command) {
                    HlsPhysicalUploadLifecycleObserver.PhysicalUploadHandle handle =
                            command.physicalUploadObserver().onUploadStarted();
                    childPool.submit(() -> {
                        try {
                            startRaceBarrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        } finally {
                            handle.close();
                            childReleased.countDown();
                        }
                    });
                    try {
                        startRaceBarrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                    throw new StorageException("Simulated concurrent failure while detached worker races to close handle.");
                }

                @Override
                public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand command) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void purgePackagePrefix(StorageProviderId providerId, String bucketName, StorageKey validatedBasePrefix) {
                    throw new UnsupportedOperationException();
                }
            };

            ProcessClaimedHlsPackagingLeaseUseCase raceCore = new ProcessClaimedHlsPackagingLeaseUseCase(
                    mockResolveSnapshotUseCase(),
                    snapshot -> nonClosingTempSourceScope(snapshot, sourceFile),
                    new LocalFfmpegHlsPackagingPortAdapter(createSyntheticEngine(bScratch)),
                    racePort,
                    mock(CompleteVerifiedHlsPackagingUseCase.class),
                    mockFailUseCase(),
                    R2_HLS,
                    BUCKET,
                    HlsPackagingArtifactLimits.defaults()
            );
            RunOneHlsPackagingJobUseCase raceRuntime = new RunOneHlsPackagingJobUseCase(
                    raceAdmission,
                    mockClaimUseCase(lease),
                    heartbeatUseCase,
                    raceCore,
                    new HlsWorkerRuntimePolicy(
                            WORKER_ID, 1, Duration.ofSeconds(30), Duration.ofSeconds(5),
                            Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(2),
                            R2_HLS, BUCKET, 6
                    ),
                    clockPort
            );
            try {
                HlsWorkerRunOutcome raceOutcome = raceRuntime.runOnce();
                assertThat(childReleased.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(raceOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
                assertThat(raceAdmission.availablePermits()).isEqualTo(1);
                assertThat(raceAdmission.releaseCalls()).isEqualTo(1);
            } finally {
                childPool.shutdownNow();
                raceRuntime.shutdown();
            }
        }
    }

    @Test
    @DisplayName("B8: Pre-upload failures and leaked openUploadScope maintain permit until final scope close and clean scratch")
    void preUploadOrOpenUploadScopeFailureAlwaysRestoresPermitAndScratchCleanly(@TempDir Path tempDir) throws Exception {
        Path downloadTempRoot = Files.createDirectories(tempDir.resolve("src-temp"));
        Path scratchRoot = Files.createDirectories(tempDir.resolve("hls-scratch"));
        Path sourceFile = Files.write(downloadTempRoot.resolve("source.mp4"), new byte[]{9, 8, 7});

        ClockPort clockPort = Instant::now;
        ClaimedVideoPackagingLease lease = sampleLease(clockPort.now().plusSeconds(30));
        CountingAdmissionPort admissionPort = new CountingAdmissionPort(
                createAdmissionCoordinator(downloadTempRoot, scratchRoot)
        );
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(heartbeatUseCase.execute(any(), any(), anyLong(), any())).thenReturn(true);

        // Case 1: Pre-upload synchronous S3 rejection -> immediate cleanup + permit restored.
        S3Client immediateFailS3 = mock(S3Client.class);
        when(immediateFailS3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(new StorageException("Pre-upload immediate failure."));
        R2HlsPackageStorageAdapter realR2 = new R2HlsPackageStorageAdapter(shortTimeoutR2Props(), immediateFailS3);

        ProcessClaimedHlsPackagingLeaseUseCase core1 = new ProcessClaimedHlsPackagingLeaseUseCase(
                mockResolveSnapshotUseCase(),
                snapshot -> nonClosingTempSourceScope(snapshot, sourceFile),
                new LocalFfmpegHlsPackagingPortAdapter(createSyntheticEngine(scratchRoot)),
                realR2,
                mock(CompleteVerifiedHlsPackagingUseCase.class),
                mockFailUseCase(),
                R2_HLS,
                BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );
        RunOneHlsPackagingJobUseCase runtime1 = new RunOneHlsPackagingJobUseCase(
                admissionPort,
                mockClaimUseCase(lease),
                heartbeatUseCase,
                core1,
                new HlsWorkerRuntimePolicy(
                        WORKER_ID, 1, Duration.ofSeconds(30), Duration.ofSeconds(5),
                        Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofMillis(100),
                        R2_HLS, BUCKET, 6
                ),
                clockPort
        );
        try {
            HlsWorkerRunOutcome out1 = runtime1.runOnce();
            assertThat(out1.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
            assertThat(out1.safelyDrained()).isTrue();
            assertThat(admissionPort.availablePermits()).isEqualTo(1);
            assertThat(admissionPort.releaseCalls()).isEqualTo(1);
            assertThat(countEntries(scratchRoot)).isZero();
        } finally {
            runtime1.shutdown();
        }

        // Case 2: Storage adapter opens ActiveUploadScope via openUploadScope() and fails without closing it.
        AtomicReference<HlsArtifactStreamSource.ActiveUploadScope> leakedScopeRef = new AtomicReference<>();
        AtomicBoolean allowHeartbeatCase2 = new AtomicBoolean(true);
        HeartbeatMediaVideoPackagingJobUseCase hbCase2 = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbCase2.execute(any(), any(), anyLong(), any())).thenAnswer(inv -> allowHeartbeatCase2.get());

        HlsPackageArtifactStoragePort leakingScopePort = new HlsPackageArtifactStoragePort() {
            @Override
            public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand command) {
                leakedScopeRef.set(command.artifactSource().openUploadScope());
                allowHeartbeatCase2.set(false);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(10L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                throw new StorageException("Interrupted/failed with still-open ActiveUploadScope.");
            }

            @Override
            public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand command) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void purgePackagePrefix(StorageProviderId providerId, String bucketName, StorageKey validatedBasePrefix) {
                throw new UnsupportedOperationException();
            }
        };

        CountingAdmissionPort admissionPort2 = new CountingAdmissionPort(
                createAdmissionCoordinator(downloadTempRoot, scratchRoot)
        );
        ProcessClaimedHlsPackagingLeaseUseCase core2 = new ProcessClaimedHlsPackagingLeaseUseCase(
                mockResolveSnapshotUseCase(),
                snapshot -> nonClosingTempSourceScope(snapshot, sourceFile),
                new LocalFfmpegHlsPackagingPortAdapter(createSyntheticEngine(scratchRoot)),
                leakingScopePort,
                mock(CompleteVerifiedHlsPackagingUseCase.class),
                mockFailUseCase(),
                R2_HLS,
                BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );
        RunOneHlsPackagingJobUseCase runtime2 = new RunOneHlsPackagingJobUseCase(
                admissionPort2,
                mockClaimUseCase(lease),
                hbCase2,
                core2,
                new HlsWorkerRuntimePolicy(
                        WORKER_ID, 1, Duration.ofSeconds(10), Duration.ofMillis(30),
                        Duration.ofMillis(15), Duration.ofSeconds(30), Duration.ofMillis(60),
                        R2_HLS, BUCKET, 6
                ),
                clockPort
        );
        try {
            HlsWorkerRunOutcome out2 = runtime2.runOnce();
            assertThat(out2.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(admissionPort2.availablePermits()).isZero();
            assertThat(admissionPort2.releaseCalls()).isZero();
            assertThat(countRegularFiles(scratchRoot)).isGreaterThan(0L);

            // Closing the leaked upload scope closes PhysicalWorkToken + ActiveUsagePin -> deletes scratch & releases permit ONCE!
            leakedScopeRef.get().close();
            assertThat(admissionPort2.availablePermits()).isEqualTo(1);
            assertThat(admissionPort2.releaseCalls()).isEqualTo(1);
            assertThat(countEntries(scratchRoot)).isZero();
        } finally {
            HlsArtifactStreamSource.ActiveUploadScope leaked = leakedScopeRef.get();
            if (leaked != null) {
                leaked.close();
            }
            runtime2.shutdown();
        }
    }

    @Test
    @DisplayName("B10: Happy-path full-stack upload with mocked S3 succeeds cleanly, verifies 7 objects, clears scratch, and releases permit once")
    void happyPathFullStackWithMockedS3CompletesReadyClearsScratchAndRestoresPermit(
            @TempDir Path tempDir
    ) throws Exception {
        Path downloadTempRoot = Files.createDirectories(tempDir.resolve("src-temp"));
        Path scratchRoot = Files.createDirectories(tempDir.resolve("hls-scratch"));
        Path sourceFile = Files.write(downloadTempRoot.resolve("source.mp4"), new byte[]{4, 5, 6});

        ClockPort clockPort = Instant::now;
        ClaimedVideoPackagingLease lease = sampleLease(clockPort.now().plusSeconds(30));
        CountingAdmissionPort admissionPort = new CountingAdmissionPort(
                createAdmissionCoordinator(downloadTempRoot, scratchRoot)
        );

        Map<String, byte[]> uploadedObjects = new ConcurrentHashMap<>();
        S3Client inMemoryS3 = mock(S3Client.class);
        when(inMemoryS3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
            PutObjectRequest req = inv.getArgument(0);
            RequestBody body = inv.getArgument(1);
            try (java.io.InputStream in = body.contentStreamProvider().newStream()) {
                uploadedObjects.put(req.key(), in.readAllBytes());
            }
            return PutObjectResponse.builder().build();
        });
        when(inMemoryS3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
            ListObjectsV2Request req = inv.getArgument(0);
            String prefix = req.prefix() == null ? "" : req.prefix();
            List<S3Object> objs = uploadedObjects.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(prefix))
                    .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                    .toList();
            return ListObjectsV2Response.builder().isTruncated(false).contents(objs).build();
        });
        when(inMemoryS3.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
            GetObjectRequest req = inv.getArgument(0);
            byte[] bytes = uploadedObjects.get(req.key());
            return new ResponseInputStream<>(
                    GetObjectResponse.builder().contentLength((long) bytes.length).build(),
                    AbortableInputStream.create(new ByteArrayInputStream(bytes))
            );
        });

        R2HlsPackageStorageAdapter realR2 = new R2HlsPackageStorageAdapter(happyPathR2Props(), inMemoryS3);
        CompleteVerifiedHlsPackagingUseCase completeUseCase = mock(CompleteVerifiedHlsPackagingUseCase.class);
        when(completeUseCase.completeWithVerifiedReceipt(
                any(), any(), any(), any(), anyLong(), any(VerifiedHlsPackageReceipt.class)
        )).thenReturn(mock(MediaVideoHlsPackage.class));

        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(heartbeatUseCase.execute(any(), any(), anyLong(), any())).thenReturn(true);

        ProcessClaimedHlsPackagingLeaseUseCase coreUseCase = new ProcessClaimedHlsPackagingLeaseUseCase(
                mockResolveSnapshotUseCase(),
                snapshot -> nonClosingTempSourceScope(snapshot, sourceFile),
                new LocalFfmpegHlsPackagingPortAdapter(createSyntheticEngine(scratchRoot)),
                realR2,
                completeUseCase,
                mockFailUseCase(),
                R2_HLS,
                BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );
        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admissionPort,
                mockClaimUseCase(lease),
                heartbeatUseCase,
                coreUseCase,
                new HlsWorkerRuntimePolicy(
                        WORKER_ID, 1, Duration.ofSeconds(30), Duration.ofSeconds(5),
                        Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(2),
                        R2_HLS, BUCKET, 6
                ),
                clockPort
        );

        try {
            HlsWorkerRunOutcome outcome = runtime.runOnce();
            assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
            assertThat(outcome.safelyDrained()).isTrue();
            assertThat(outcome.coreOutcome()).isNotNull();
            assertThat(outcome.coreOutcome().status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
            assertThat(uploadedObjects).hasSize(7);
            assertThat(admissionPort.availablePermits()).isEqualTo(1);
            assertThat(admissionPort.releaseCalls()).isEqualTo(1);
            assertThat(countEntries(scratchRoot)).isZero();
            verify(completeUseCase, times(1)).completeWithVerifiedReceipt(
                    eq(ASSET_ID),
                    eq(JOB_ID),
                    eq(PACKAGE_ID),
                    eq(WORKER_ID),
                    eq(1L),
                    any(VerifiedHlsPackageReceipt.class)
            );
        } finally {
            runtime.shutdown();
        }
    }

    private static ClaimedVideoPackagingLease sampleLease(Instant leaseExpiresAt) {
        String prefix = "objects/hls/" + ASSET_ID + "/v1/" + PACKAGE_UUID + "/";
        return new ClaimedVideoPackagingLease(
                JOB_ID,
                ASSET_ID,
                SOURCE_VERSION_ID,
                1,
                PACKAGE_ID,
                PACKAGE_UUID,
                1L,
                1,
                R2_HLS,
                BUCKET,
                StorageKey.of(prefix),
                StorageKey.of(prefix + "master.m3u8"),
                leaseExpiresAt,
                6
        );
    }

    private static ClaimMediaVideoPackagingJobUseCase mockClaimUseCase(ClaimedVideoPackagingLease lease) {
        ClaimMediaVideoPackagingJobUseCase claimUseCase = mock(ClaimMediaVideoPackagingJobUseCase.class);
        when(claimUseCase.claimNext(any(), any(), any(), any(), anyInt())).thenReturn(Optional.of(lease));
        return claimUseCase;
    }

    private static ResolveMediaVideoSourceSnapshotUseCase mockResolveSnapshotUseCase() {
        ResolveMediaVideoSourceSnapshotUseCase useCase = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
        when(useCase.resolve(any(ClaimedVideoPackagingLease.class))).thenReturn(new MediaVideoSourceSnapshot(
                ASSET_ID,
                SOURCE_VERSION_ID,
                1,
                StorageProviderId.of("backblaze-b2"),
                StorageKey.of("videos/source.mp4"),
                SOURCE_HASH,
                ContentHashStatus.SERVER_COMPUTED,
                4L,
                MimeType.of("video/mp4")
        ));
        return useCase;
    }

    private static FailMediaVideoPackagingJobUseCase mockFailUseCase() {
        FailMediaVideoPackagingJobUseCase failUseCase = mock(FailMediaVideoPackagingJobUseCase.class);
        when(failUseCase.execute(any(), any(), any(), anyLong(), any(PackagingFailureDisposition.class), any(), any()))
                .thenReturn(mock(MediaVideoPackagingJob.class));
        return failUseCase;
    }

    private static DownloadedSourceScope nonClosingTempSourceScope(MediaVideoSourceSnapshot snapshot, Path sourceFile) {
        return new DownloadedSourceScope() {
            private volatile boolean closed;

            @Override
            public Path sourceFile() {
                if (closed) {
                    throw new IllegalStateException("closed");
                }
                return sourceFile;
            }

            @Override
            public MediaVideoSourceSnapshot snapshot() {
                return snapshot;
            }

            @Override
            public ContentHash verifiedSha256() {
                return snapshot.expectedContentHash();
            }

            @Override
            public long verifiedSizeBytes() {
                return snapshot.expectedSizeBytes();
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public void close() {
                closed = true;
            }
        };
    }

    private static LocalHlsWorkerAdmissionCoordinator createAdmissionCoordinator(Path tempRoot, Path scratchRoot) {
        return new LocalHlsWorkerAdmissionCoordinator(
                1,
                tempRoot,
                scratchRoot,
                0L,
                0L,
                0L,
                dir -> new LocalHlsWorkerAdmissionCoordinator.DiskVolumeSnapshot("test-vol", 10L * 1024L * 1024L * 1024L)
        );
    }

    private static R2HlsStorageProperties shortTimeoutR2Props() {
        return new R2HlsStorageProperties(
                BUCKET,
                "https://example.r2.cloudflarestorage.com",
                "access",
                "secret",
                "auto",
                2,
                1,
                1,
                1,
                0,
                64L * 1024L * 1024L,
                5000,
                60,
                1000,
                5000,
                false
        );
    }

    private static R2HlsStorageProperties happyPathR2Props() {
        return new R2HlsStorageProperties(
                BUCKET,
                "https://example.r2.cloudflarestorage.com",
                "access",
                "secret",
                "auto",
                2,
                15,
                30,
                30,
                0,
                64L * 1024L * 1024L,
                5000,
                60,
                1000,
                5000,
                false
        );
    }

    private static LocalFfmpegHlsPackagingEngine createSyntheticEngine(Path scratchRoot) {
        HlsLadderPlanner.ProbedVideoSource probed = new HlsLadderPlanner.ProbedVideoSource(
                1280, 720, 0, "1:1", "", 1280, 720,
                "24/1", "24/1", 24.0, 6.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48_000, "und"
        );
        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, Duration.ofMinutes(1), Duration.ofSeconds(10),
                scratchRoot, 0L, "veryfast", 6
        );
        HlsFfmpegExecutionGate gate = new HlsFfmpegExecutionGate(props);
        BoundedSubprocessRunner dummyRunner = new BoundedSubprocessRunner((cmd, dir) -> {
            throw new AssertionError("No OS subprocess should run in unit tests");
        });
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, dummyRunner) {
            @Override
            public HlsLadderPlanner.ProbedVideoSource probeSource(Path sourceFile) {
                return probed;
            }

            @Override
            public HlsPlaylistProbe probeHlsMediaPlaylist(Path playlistPath) {
                String p = playlistPath.toString().replace('\\', '/');
                if (p.contains("audio/main")) {
                    return new HlsPlaylistProbe(1, "audio", "aac", 0, 0, 48_000, 2, 6.0, 280);
                }
                return new HlsPlaylistProbe(1, "video", "h264", 1280, 720, 0, 0, 6.0, 144);
            }
        };
        FfmpegHlsPackager syntheticPackager = new FfmpegHlsPackager(props, dummyRunner) {
            @Override
            public PackagingExecution packageToDirectory(
                    Path sourceFile,
                    Path outputRoot,
                    HlsLadderPlanner.HlsPackagingPlan plan
            ) throws IOException {
                writeSyntheticSingleTierPackage(outputRoot, plan);
                return new PackagingExecution(outputRoot, plan, List.of("synthetic"), 5L, "");
            }
        };
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        return new LocalFfmpegHlsPackagingEngine(props, gate, probe, syntheticPackager, verifier);
    }

    private static void writeSyntheticSingleTierPackage(
            Path root,
            HlsLadderPlanner.HlsPackagingPlan plan
    ) throws IOException {
        StringBuilder master = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n");
        if (plan.includeAudio()) {
            Files.createDirectories(root.resolve("audio/main"));
            master.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"group_aud\",NAME=\"main\",DEFAULT=YES,CHANNELS=\"2\",URI=\"audio/main/playlist.m3u8\"\n");
            Files.writeString(root.resolve("audio/main/playlist.m3u8"), buildPlaylist("init_a.mp4", plan.segmentDurationSeconds()), StandardCharsets.UTF_8);
            Files.write(root.resolve("audio/main/init_a.mp4"), bmffPair("ftyp", "moov"));
            Files.write(root.resolve("audio/main/seg_00000.m4s"), bmffPair("moof", "mdat"));
        }
        HlsLadderPlanner.VideoTierSpec tier = plan.videoTiers().get(0);
        Path dir = Files.createDirectories(root.resolve("video/" + tier.label()));
        master.append(String.format(
                Locale.ROOT,
                "#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%dx%d,CODECS=\"avc1.64001f,mp4a.40.2\",AUDIO=\"group_aud\"\n%s\n",
                tier.maxrateKbps() * 1000L, tier.width(), tier.height(), tier.playlistRelativeUri()
        ));
        Files.writeString(dir.resolve("playlist.m3u8"), buildPlaylist("init_0.mp4", plan.segmentDurationSeconds()), StandardCharsets.UTF_8);
        Files.write(dir.resolve("init_0.mp4"), bmffPair("ftyp", "moov"));
        Files.write(dir.resolve("seg_00000.m4s"), bmffPair("moof", "mdat"));
        Files.writeString(root.resolve("master.m3u8"), master.toString(), StandardCharsets.UTF_8);
    }

    private static String buildPlaylist(String initName, int segDuration) {
        return "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:" + segDuration + "\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n"
                + "#EXT-X-MAP:URI=\"" + initName + "\"\n"
                + "#EXTINF:" + segDuration + ".000000,\nseg_00000.m4s\n#EXT-X-ENDLIST\n";
    }

    private static byte[] bmffPair(String box1, String box2) {
        ByteBuffer buf = ByteBuffer.allocate(32);
        buf.putInt(16).put(box1.getBytes(StandardCharsets.US_ASCII)).putLong(0L);
        buf.putInt(16).put(box2.getBytes(StandardCharsets.US_ASCII)).putLong(0L);
        return buf.array();
    }

    private static long countRegularFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    private static long countEntries(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.count();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // Simulate uninterruptible HTTP SDK socket/stream shutdown wait
            }
        }
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(15L);
        }
    }

    private static final class CountingAdmissionPort implements HlsWorkerAdmissionPort {
        private final HlsWorkerAdmissionPort delegate;
        private final AtomicInteger releaseCalls = new AtomicInteger();

        private CountingAdmissionPort(HlsWorkerAdmissionPort delegate) {
            this.delegate = delegate;
        }

        @Override
        public AdmissionDecision tryAcquire() {
            AdmissionDecision decision = delegate.tryAcquire();
            if (!decision.admitted()) {
                return decision;
            }
            AdmissionLease inner = decision.lease();
            return AdmissionDecision.admitted(new AdmissionLease() {
                @Override
                public void release() {
                    releaseCalls.incrementAndGet();
                    inner.release();
                }

                @Override
                public boolean isReleased() {
                    return inner.isReleased();
                }
            });
        }

        @Override
        public int availablePermits() {
            return delegate.availablePermits();
        }

        @Override
        public int maxConcurrentPermits() {
            return delegate.maxConcurrentPermits();
        }

        int releaseCalls() {
            return releaseCalls.get();
        }
    }
}
