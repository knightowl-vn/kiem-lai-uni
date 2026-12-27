package com.universe.media.application.hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort.HlsStorageCapabilityProbeResult;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.CheckpointKeyInput;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.SealedCheckpointHandle;
import com.universe.media.infrastructure.hls.HlsMediaTimelineEvidenceExtractor;
import com.universe.media.infrastructure.hls.HlsPackagingProgressTracker;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.HlsScratchOwnership;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaHlsVideoRenditionJpaEntity;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsPackageRenditionRefJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackPackageJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsVideoRenditionJpaRepository;
import com.universe.media.infrastructure.storage.r2hls.R2HlsBucketClient;
import com.universe.media.infrastructure.storage.r2hls.R2HlsBucketConfig;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ArchiveScreenEntryUseCase;
import com.universe.screen.application.usecase.DetachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.GetPublicScreenWatchUseCase;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController;
import com.universe.screen.entry.web.ScreenHybridPlaybackController;
import com.universe.shared.time.ClockPort;
import jakarta.persistence.Column;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Production regression & multi-episode queue acceptance suite for MS08-SCREEN-MEDIA-COMPREHENSIVE-FIX02.
 * Covers F-01 through F-15 plus 5-episode multi-episode queue verification.
 */
@DisplayName("MS08-SCREEN-MEDIA-COMPREHENSIVE-FIX02 Regression & 5-Episode Queue Suite")
class Ms08ComprehensiveFix02RegressionTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_C = "c".repeat(64);

    // =========================================================================
    // F-01: JPA checkpoint adoption (STAGING->STAGING rotation allowed, immutable after STAGING)
    // =========================================================================
    @Test
    @DisplayName("F-01: JpaMediaHlsVideoRenditionAdapter allows STAGING->STAGING attemptFenceToken rotation and forbids mutation after STAGING")
    void f01_jpaAdapterAllowsStagingFenceRotationAndForbidsPostStagingMutation() throws Exception {
        Field fenceField = MediaHlsVideoRenditionJpaEntity.class.getDeclaredField("attemptFenceToken");
        Column col = fenceField.getAnnotation(Column.class);
        assertNotNull(col);
        assertTrue(col.updatable(), "F-01: attempt_fence_token must be updatable for STAGING->STAGING ownership transfer");

        SpringDataMediaHlsVideoRenditionJpaRepository renditionRepo = mock(SpringDataMediaHlsVideoRenditionJpaRepository.class);
        SpringDataMediaHlsPackageRenditionRefJpaRepository refRepo = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.class);
        SpringDataMediaHlsTrackPackageJpaRepository trackRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        JpaMediaHlsVideoRenditionAdapter adapter = new JpaMediaHlsVideoRenditionAdapter(renditionRepo, refRepo, trackRepo);

        UUID renditionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID sourceVersionId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        String prefix = "hls/r/" + toBase64UrlUuid(renditionUuid) + "/";
        String playlistKey = prefix + "playlist.m3u8";
        String initKey = prefix + "init_0.mp4";

        MediaHlsVideoRenditionJpaEntity existingStaging = new MediaHlsVideoRenditionJpaEntity(
                renditionId.toString(), renditionUuid.toString(), assetId.toString(), sourceVersionId.toString(),
                1, SHA_A, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY.name(), "r2-hls", "kiemlai-hls-public",
                prefix, playlistKey, initKey, "job1:g1", HlsVideoRenditionStatus.STAGING.name(), t0, t0
        );
        when(renditionRepo.findByIdForUpdate(renditionId.toString())).thenReturn(Optional.of(existingStaging));
        when(renditionRepo.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        // 1. Legitimate STAGING->STAGING rotation succeeds and persists rotated token
        MediaHlsVideoRendition loaded = adapter.findByIdForUpdate(renditionId).orElseThrow();
        loaded.rotateStagingAttemptFenceToken("job2:g1", t0.plusSeconds(60));
        MediaHlsVideoRendition saved = adapter.save(loaded);
        assertEquals("job2:g1", saved.getAttemptFenceToken());
        assertEquals("job2:g1", existingStaging.getAttemptFenceToken());
        verify(renditionRepo, times(1)).saveAndFlush(existingStaging);

        // 2. Post-STAGING (FAILED_ABANDONED) mutation of attemptFenceToken remains strictly forbidden
        MediaHlsVideoRenditionJpaEntity abandonedRow = new MediaHlsVideoRenditionJpaEntity(
                renditionId.toString(), renditionUuid.toString(), assetId.toString(), sourceVersionId.toString(),
                1, SHA_A, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY.name(), "r2-hls", "kiemlai-hls-public",
                prefix, playlistKey, initKey, "job2:g1", HlsVideoRenditionStatus.FAILED_ABANDONED.name(), t0, t0
        );
        when(renditionRepo.findByIdForUpdate(renditionId.toString())).thenReturn(Optional.of(abandonedRow));
        MediaHlsVideoRendition tamperingIncoming = MediaHlsVideoRendition.reconstitute(
                renditionId, renditionUuid, assetId, sourceVersionId, 1, ContentHash.of(SHA_A),
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                StorageKey.of(prefix), StorageKey.of(playlistKey), StorageKey.of(initKey),
                "job3:g9",
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null,
                HlsVideoRenditionStatus.FAILED_ABANDONED, null, null, null, null, "tamper", t0, t0, 0L
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> adapter.save(tamperingIncoming));
        assertTrue(ex.getMessage().contains("attemptFenceToken"), "Must reject post-STAGING attemptFenceToken change");
    }

    // =========================================================================
    // F-02: Real 2nd-JVM forced-crash recovery + live-process lock protection
    // =========================================================================
    @Test
    @DisplayName("F-02: Live 2nd-JVM lock is protected; after destroyForcibly crash, checkpoint is reclaimed, adopted, and TTL-swept cleanly")
    void f02_liveSubprocessProtectedAndAbruptCrashReclaimedForAdoptionAndTtlSweep(@TempDir Path tempDir) throws Exception {
        Path scratchRoot = tempDir.resolve("scratch");
        Files.createDirectories(scratchRoot);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID ownerJobId = UUID.randomUUID();

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        ProcessBuilder pb = new ProcessBuilder(
                javaBin, "-cp", classpath,
                SubprocessCheckpointHolderMain.class.getName(),
                scratchRoot.toAbsolutePath().toString(),
                assetId.toString(),
                versionId.toString(),
                ownerJobId.toString()
        );
        pb.redirectErrorStream(true);
        Process child = pb.start();
        String readyLine = null;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("READY|")) {
                    readyLine = line;
                    break;
                }
            }
        }
        assertNotNull(readyLine, "Child JVM must acquire OS lock, seal checkpoint, and signal READY");
        String[] parts = readyLine.split("\\|");
        String attemptDirName = parts[1];
        String checkpointKey = parts[2];

        AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-12-26T10:05:00Z"));
        ClockPort clockPort = clock::get;
        HlsScratchOwnership restartedOwnership = new HlsScratchOwnership();
        HlsLocalEncodeCheckpointStore restartedStore = new HlsLocalEncodeCheckpointStore(
                scratchRoot, restartedOwnership, clockPort
        );
        CheckpointKeyInput keyInput = buildKeyInput(assetId, versionId);

        try {
            // 1. While child JVM is ALIVE holding OS kernel FileLock -> NEVER reclaim or evict!
            Optional<AdoptedLocalCheckpoint> whileLive = restartedStore.tryAcquireVerifiedCheckpoint(keyInput);
            assertTrue(whileLive.isEmpty(), "F-02: Must NEVER reclaim checkpoint while live process holds OS lock");

            clock.set(Instant.parse("2026-12-27T11:05:00Z"));
            assertEquals(0, restartedStore.sweepExpiredAndEnforceDiskBudget(),
                    "F-02: Must NEVER evict checkpoint while live process holds OS lock");
            clock.set(Instant.parse("2026-12-26T10:05:00Z"));
        } finally {
            // 2. Simulate abrupt JVM termination (kill -9 / power loss) leaving orphan .owner.lock on disk
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "Child JVM must exit after destroyForcibly");
        }

        Path markerFile = scratchRoot.resolve("." + attemptDirName + ".owner.lock");
        Path attemptDir = scratchRoot.resolve(attemptDirName);
        Path manifestFile = scratchRoot.resolve(".checkpoints").resolve("chk-" + checkpointKey + ".json");
        assertTrue(Files.exists(markerFile), "Orphan .owner.lock marker remains after abrupt JVM termination");

        // 3. Restarted process reclaims abandoned marker via OS kernel FileLock and adopts verified checkpoint!
        Optional<AdoptedLocalCheckpoint> adoptedOpt = restartedStore.tryAcquireVerifiedCheckpoint(keyInput);
        assertTrue(adoptedOpt.isPresent(), "F-02: Restarted process must reclaim abandoned .owner.lock and adopt checkpoint");
        try (AdoptedLocalCheckpoint adopted = adoptedOpt.get()) {
            assertEquals(checkpointKey, adopted.checkpointKey());
            assertEquals(1, adopted.renditions().size());
            assertEquals("2160p", adopted.renditions().get(0).metadata().qualityTier());
        }

        // 4. Advance clock past 24h TTL -> sweep cleanly removes expired checkpoint & directory!
        clock.set(Instant.parse("2026-12-27T11:05:00Z"));
        int swept = restartedStore.sweepExpiredAndEnforceDiskBudget();
        assertEquals(1, swept, "F-02: TTL sweep must clean expired checkpoint after crash recovery");
        assertFalse(Files.exists(attemptDir), "Expired checkpoint directory must be removed");
        assertFalse(Files.exists(manifestFile), "Expired checkpoint manifest must be removed");
    }

    // =========================================================================
    // F-03: Durable failure progress & truthful retained checkpoint reporting
    // =========================================================================
    @Test
    @DisplayName("F-03: FailMediaVideoPackagingJobUseCase persists UPLOAD_FAILED_CHECKPOINT_RETAINED and CANCELLED never claims retention")
    void f03_durableFailureProgressPersistedAndCancelledNeverClaimsRetained(@TempDir Path tempDir) throws Exception {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        AtomicReference<Instant> clock = new AtomicReference<>(t0.plusSeconds(30));
        ClockPort clockPort = clock::get;

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        String workerId = HlsWorkerIdentity.validate("worker-fix02");

        MediaAsset asset = MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.ACTIVE, 1, "fix02-f03", t0, t0
        );
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, assetId, versionId, 1, MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow", HlsPackagingJobIntent.INITIAL_OR_FULL,
                null, null, null, "fix02-f03", 3, t0
        );
        job.claimOrReclaimLease(workerId, null, Duration.ofMinutes(10), t0);

        SupervisedHlsPackagingLeaseGuard leaseGuard = new SupervisedHlsPackagingLeaseGuard(
                jobId, workerId, 1L, t0.plusSeconds(600), Duration.ofSeconds(30), clockPort
        );
        HlsPackagingProgressTracker tracker = new HlsPackagingProgressTracker(
                List.of("2160p"), leaseGuard::updateProgress, () -> clock.get().toEpochMilli()
        );
        tracker.markEncodeCompleteAwaitingUpload(120.0, List.of("2160p"));
        tracker.markUploadFailedCheckpointRetained("UPLOADING_VIDEO");

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort pkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(jobRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        FailMediaVideoPackagingJobUseCase failUseCase = new FailMediaVideoPackagingJobUseCase(
                assetRepo, jobRepo, pkgRepo, clockPort
        );
        MediaVideoPackagingJob failed = failUseCase.execute(
                assetId, jobId, workerId, 1L, MediaVideoPackagingMode.HYBRID,
                PackagingFailureDisposition.PERMANENT_NON_RETRYABLE, "R2 403 AccessDenied",
                Duration.ZERO, leaseGuard.latestProgress().orElse(null)
        );
        assertEquals(MediaVideoPackagingJobStatus.FAILED, failed.getStatus());
        HlsPackagingProgressSnapshot parsedFailed = HlsPackagingProgressSnapshot.fromJsonOrNull(failed.getProgressJson());
        assertNotNull(parsedFailed);
        assertTrue(parsedFailed.checkpointRetained());
        assertEquals("UPLOAD_FAILED_CHECKPOINT_RETAINED", parsedFailed.detailStage());
        assertEquals("UPLOADING_VIDEO", parsedFailed.failedPhase());

        // Verify contract service reports checkpointRetained=true when checkpoint exists on disk,
        // false after TTL expiry, and ALWAYS false when job is CANCELLED
        Path scratchRoot = tempDir.resolve("scratch-f03");
        Files.createDirectories(scratchRoot);
        HlsScratchOwnership ownership = new HlsScratchOwnership();
        HlsLocalEncodeCheckpointStore cpStore = new HlsLocalEncodeCheckpointStore(scratchRoot, ownership, clockPort);
        Path attemptDir = createSyntheticAttemptDir(scratchRoot, "hls-pkg-f03");
        LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult localMock =
                mock(LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult.class);
        when(localMock.packageRoot()).thenReturn(attemptDir);
        cpStore.sealCheckpoint(buildKeyInput(assetId, versionId), jobId, 6.0,
                List.of(buildExtractedMetadata(attemptDir.resolve("2160p"))), localMock);

        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        HlsRenditionStorageAccountingService accounting = mock(HlsRenditionStorageAccountingService.class);
        HlsDeliveryAvailabilityAndRecoveryService recovery = mock(HlsDeliveryAvailabilityAndRecoveryService.class);
        RollbackHlsVideoPackageUseCase rollback = mock(RollbackHlsVideoPackageUseCase.class);

        when(recovery.assessDeliveryAvailability(assetId, false)).thenReturn(
                new HlsDeliveryAvailabilityAndRecoveryService.DeliveryRecoveryAssessment(
                        assetId, versionId, 1, true, ContentHash.of(SHA_A),
                        HlsDeliveryAvailabilityAndRecoveryService.HistoricalMetadataState.NONE, null,
                        HlsDeliveryAvailabilityAndRecoveryService.PhysicalAvailabilityState.NOT_CHECKED,
                        HlsDeliveryAvailabilityAndRecoveryService.RecoveryDecision.NO_DELIVERY_MEDIA_YET,
                        false, true, false, List.of(), 0, 0, "NO_READY", "No ready package"
                )
        );
        when(trackPort.findReadyPackage(eq(assetId), eq(1), eq(HlsPackageMode.VIDEO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS)))
                .thenReturn(Optional.empty());
        when(rndPort.findVerifiedByAssetAndSourceVersion(assetId, versionId)).thenReturn(List.of());
        when(trackPort.findSupersededVideoPackagesByAssetAndSourceVersion(assetId, versionId)).thenReturn(List.of());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(versionId, MediaVideoPackagingMode.HYBRID))
                .thenReturn(Optional.of(failed));

        MediaHlsIncrementalRenditionContractService contractService = new MediaHlsIncrementalRenditionContractService(
                assetRepo, verRepo, jobRepo, trackPort, rndPort, accounting, recovery, rollback,
                clockPort, null, true, HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow", cpStore
        );

        IncrementalRenditionStatusDTO statusWhenPresent = contractService.getIncrementalRenditionStatus(assetId, false);
        assertNotNull(statusWhenPresent.activeJob());
        assertTrue(statusWhenPresent.activeJob().progress().checkpointRetained(),
                "FAILED job with valid disk checkpoint must report checkpointRetained=true");
        assertEquals("UPLOAD_FAILED_CHECKPOINT_RETAINED", statusWhenPresent.activeJob().progress().detailStage());

        // Advance clock past TTL -> checkpoint expired -> must report checkpointRetained=false!
        clock.set(t0.plus(Duration.ofHours(26)));
        IncrementalRenditionStatusDTO statusWhenExpired = contractService.getIncrementalRenditionStatus(assetId, false);
        assertFalse(statusWhenExpired.activeJob().progress().checkpointRetained(),
                "FAILED job with expired checkpoint must truthfully report checkpointRetained=false");

        // Reset clock, cancel job -> CANCELLED must NEVER report checkpointRetained=true!
        clock.set(t0.plusSeconds(60));
        failed.cancel("Admin cancelled", clock.get());
        IncrementalRenditionStatusDTO statusWhenCancelled = contractService.getIncrementalRenditionStatus(assetId, false);
        assertFalse(statusWhenCancelled.activeJob().progress().checkpointRetained(),
                "CANCELLED job must NEVER report checkpointRetained=true");
        assertNull(statusWhenCancelled.activeJob().progress().detailStage());
    }

    // =========================================================================
    // F-04: Staged replacement preserves efficient-h264-v1
    // =========================================================================
    @Test
    @DisplayName("F-04: Staged replacement preallocated job preserves efficient-h264-v1 instead of falling back to compat-h264-v1")
    void f04_stagedReplacementPreallocatedJobPreservesEfficientProfile() {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();

        MediaAsset asset = MediaAsset.rehydrate(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.ACTIVE, 1, "f04", t0, t0);
        MediaAssetVersion ver = MediaAssetVersion.rehydrate(
                verId, assetId, 1, StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/ep1.mp4")),
                null, ContentHash.of(SHA_A), ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), 1024L, "ep1.mp4", t0
        );
        MediaVideoPackagingJob expectedJob = MediaVideoPackagingJob.createPending(
                preallocatedJobId, assetId, verId, 1, MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow", HlsPackagingJobIntent.INITIAL_OR_FULL,
                null, null, null, "f04", 3, t0
        );

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createJob = mock(CreateMediaVideoPackagingJobUseCase.class);

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(verRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(ver));
        when(jobRepo.findById(preallocatedJobId)).thenReturn(Optional.empty());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(verId, MediaVideoPackagingMode.HYBRID)).thenReturn(Optional.empty());
        when(trackPort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).thenReturn(Optional.empty());
        when(createJob.executeWithPreallocatedJobId(
                eq(preallocatedJobId), eq(assetId), eq(MediaVideoPackagingMode.HYBRID),
                eq("2160p"), eq(HlsEncodingProfile.EFFICIENT_H264_V1), eq(MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS)
        )).thenReturn(expectedJob);

        MediaHlsHybridPackagingContractService svc = new MediaHlsHybridPackagingContractService(
                assetRepo, verRepo, jobRepo, trackPort, createJob, null, List.of(), true, null,
                HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow"
        );
        MediaHlsHybridPackagingContract.HybridPackagingRequestResultDTO res =
                svc.requestHybridPackagingWithJobId(preallocatedJobId, assetId, List.of(), List.of("2160p"), "efficient-h264-v1");
        assertEquals(preallocatedJobId, res.jobId());
        verify(createJob, times(1)).executeWithPreallocatedJobId(
                eq(preallocatedJobId), eq(assetId), eq(MediaVideoPackagingMode.HYBRID),
                eq("2160p"), eq(HlsEncodingProfile.EFFICIENT_H264_V1), eq(MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS)
        );
    }

    // =========================================================================
    // F-05: Archive / Detach cancels active packaging jobs without interrupting unrelated episodes
    // =========================================================================
    @Test
    @DisplayName("F-05: ArchiveScreenEntry and DetachScreenEntryVideo cancel unshared active jobs while preserving shared episodes")
    void f05_archiveAndDetachCancelUnsharedJobsAndPreserveSharedEpisodes() {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        ClockPort clock = () -> t0;
        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.randomUUID();
        UUID ep2Id = UUID.randomUUID();
        UUID asset1 = UUID.randomUUID();

        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaVisibilityPort visPort = mock(ScreenMediaVisibilityPort.class);
        when(titleRepo.existsById(titleId)).thenReturn(true);

        ScreenEntry ep1 = new ScreenEntry(
                ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null,
                asset1, null, 1500L, ScreenPublicationStatus.DRAFT, null, t0, t0
        );
        when(entryRepo.findVideoMediaAssetIdById(ep1Id)).thenReturn(Optional.of(asset1));
        when(entryRepo.findByIdForUpdate(ep1Id)).thenReturn(Optional.of(ep1));
        when(entryRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(entryRepo.hasOtherPublishedReference(asset1, ep1Id)).thenReturn(false);

        // Case 1: Only ep1 references asset1 -> archive cancels active packaging jobs
        when(entryRepo.findEntryIdsByVideoMediaAssetIdForUpdate(asset1)).thenReturn(List.of(ep1Id));
        ArchiveScreenEntryUseCase archiveUseCase = new ArchiveScreenEntryUseCase(titleRepo, entryRepo, visPort, clock);
        archiveUseCase.execute(titleId, ep1Id);
        verify(visPort, times(1)).preLockPackagingJobsForVideoAsset(asset1);
        verify(visPort, times(1)).cancelActivePackagingJobsForVideoAsset(eq(asset1), contains(ep1Id.toString()));

        // Case 2: Unrelated episode ep2 ALSO references asset1 -> detach on ep1 MUST NOT cancel ep2's jobs!
        reset(visPort);
        ScreenEntry ep1Draft = new ScreenEntry(
                ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null,
                asset1, null, 1500L, ScreenPublicationStatus.DRAFT, null, t0, t0
        );
        when(entryRepo.findByIdForUpdate(ep1Id)).thenReturn(Optional.of(ep1Draft));
        when(entryRepo.findEntryIdsByVideoMediaAssetIdForUpdate(asset1)).thenReturn(List.of(ep2Id));
        DetachScreenEntryVideoUseCase detachUseCase = new DetachScreenEntryVideoUseCase(
                titleRepo, entryRepo, clock, null, null, visPort
        );
        detachUseCase.execute(titleId, ep1Id, asset1);
        verify(visPort, never()).cancelActivePackagingJobsForVideoAsset(any(), any());
    }

    // =========================================================================
    // F-07: Oversize checkpoint handling & post-seal count/bytes eviction
    // =========================================================================
    @Test
    @DisplayName("F-07: Oversize checkpoint returns persistedDurably=false and post-seal sweep enforces exact maxRetainedCheckpoints")
    void f07_oversizeCheckpointNotMarkedRetainedAndExactCountEnforced(@TempDir Path tempDir) throws Exception {
        Path scratchRoot = tempDir.resolve("scratch-f07");
        Files.createDirectories(scratchRoot);
        AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-12-26T10:00:00Z"));
        ClockPort clockPort = clock::get;
        HlsScratchOwnership ownership = new HlsScratchOwnership();

        // Part A: Oversize returns persistedDurably=false and writes no manifest
        HlsLocalEncodeCheckpointStore tinyStore = new HlsLocalEncodeCheckpointStore(
                scratchRoot, ownership, clockPort, Duration.ofHours(24), 3, 10L
        );
        Path oversizeDir = createSyntheticAttemptDir(scratchRoot, "hls-pkg-f07-oversize");
        LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult localOversize =
                mock(LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult.class);
        when(localOversize.packageRoot()).thenReturn(oversizeDir);
        SealedCheckpointHandle oversizeHandle = tinyStore.sealCheckpoint(
                buildKeyInput(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 6.0,
                List.of(buildExtractedMetadata(oversizeDir.resolve("2160p"))), localOversize
        );
        assertFalse(oversizeHandle.persistedDurably(), "F-07: Oversize checkpoint must return persistedDurably=false");
        verify(localOversize, never()).retainDirectoryOnClose();

        // Part B: maxRetainedCheckpoints=2 keeps strictly <= 2 checkpoints after sealing 3
        HlsLocalEncodeCheckpointStore capTwoStore = new HlsLocalEncodeCheckpointStore(
                scratchRoot, ownership, clockPort, Duration.ofHours(24), 2, 100_000_000L
        );
        for (int i = 1; i <= 3; i++) {
            clock.set(clock.get().plusSeconds(10));
            Path dir = createSyntheticAttemptDir(scratchRoot, "hls-pkg-f07-cap-" + i);
            LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult mockLocal =
                    mock(LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult.class);
            when(mockLocal.packageRoot()).thenReturn(dir);
            SealedCheckpointHandle h = capTwoStore.sealCheckpoint(
                    buildKeyInput(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), 6.0,
                    List.of(buildExtractedMetadata(dir.resolve("2160p"))), mockLocal
            );
            assertTrue(h.persistedDurably());
        }
        long manifestCount;
        try (var stream = Files.list(scratchRoot.resolve(".checkpoints"))) {
            manifestCount = stream.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        }
        assertEquals(2L, manifestCount, "F-07: Post-seal sweep must strictly enforce maxRetainedCheckpoints=2");
    }

    // =========================================================================
    // F-09: R2 ListObjectsV2 403 -> HlsStorageAuthorizationException & partial-upload skip + concurrent upload
    // =========================================================================
    @Test
    @DisplayName("F-09: R2HlsBucketClient classifies ListObjectsV2 403 as HlsStorageAuthorizationException and skips MD5-matched objects on partial retry")
    void f09_r2ListObjects403ThrowsAuthExceptionAndPartialRetrySkipsVerifiedObjects(@TempDir Path tempDir) throws Exception {
        R2HlsBucketConfig config = new R2HlsBucketConfig(
                "kiemlai-hls-public", "https://example.r2.cloudflarestorage.com", "ak", "sk", "auto",
                4, 10, 30, 60, 2, 10_000_000L, 1000, false
        );
        S3Client s3 = mock(S3Client.class);
        try (R2HlsBucketClient client = new R2HlsBucketClient(config, s3)) {
            UUID assetId = UUID.randomUUID();
            UUID rndUuid = UUID.randomUUID();
            String prefix = "hls/r/" + toBase64UrlUuid(rndUuid) + "/";
            Path tierDir = tempDir.resolve("2160p");
            Files.createDirectories(tierDir);
            byte[] initBytes = "init-data-fix02".getBytes(StandardCharsets.UTF_8);
            byte[] seg0Bytes = "seg0-data-fix02".getBytes(StandardCharsets.UTF_8);
            byte[] seg1Bytes = "seg1-data-fix02".getBytes(StandardCharsets.UTF_8);
            byte[] plBytes = "#EXTM3U\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8);
            Files.write(tierDir.resolve("init_0.mp4"), initBytes);
            Files.write(tierDir.resolve("seg_00000.m4s"), seg0Bytes);
            Files.write(tierDir.resolve("seg_00001.m4s"), seg1Bytes);
            Files.write(tierDir.resolve("playlist.m3u8"), plBytes);

            HlsRenditionObjectInventory inv = HlsRenditionObjectInventory.of(List.of(
                    new HlsRenditionObjectInventory.Entry("init_0.mp4", initBytes.length, sha256(initBytes)),
                    new HlsRenditionObjectInventory.Entry("playlist.m3u8", plBytes.length, sha256(plBytes)),
                    new HlsRenditionObjectInventory.Entry("seg_00000.m4s", seg0Bytes.length, sha256(seg0Bytes)),
                    new HlsRenditionObjectInventory.Entry("seg_00001.m4s", seg1Bytes.length, sha256(seg1Bytes))
            ));

            // Part A: ListObjectsV2 403 in inspectRemoteRendition must throw HlsStorageAuthorizationException!
            S3Exception s3403 = (S3Exception) S3Exception.builder()
                    .statusCode(403)
                    .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").errorMessage("Access Denied").build())
                    .message("Access Denied")
                    .build();
            when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenThrow(s3403);
            assertThrows(HlsStorageAuthorizationException.class, () ->
                    client.inspectRemoteRendition(new HlsRemoteRenditionInspectionCommand(
                            HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public", StorageKey.of(prefix),
                            StorageKey.of(prefix + "playlist.m3u8"), StorageKey.of(prefix + "init_0.mp4"),
                            inv, false, 5, 100, Duration.ofSeconds(10), () -> false
                    ))
            );

            // Part B: Partial upload retry -> init_0.mp4 and seg_00000.m4s ALREADY on R2 with matching size + MD5 ETag!
            Map<String, byte[]> remote = new ConcurrentHashMap<>();
            remote.put(prefix + "init_0.mp4", initBytes);
            remote.put(prefix + "seg_00000.m4s", seg0Bytes);
            AtomicInteger putCalls = new AtomicInteger(0);
            List<String> putOrder = java.util.Collections.synchronizedList(new ArrayList<>());

            when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(i -> {
                List<S3Object> objs = new ArrayList<>();
                for (Map.Entry<String, byte[]> e : remote.entrySet()) {
                    objs.add(S3Object.builder()
                            .key(e.getKey())
                            .size((long) e.getValue().length)
                            .eTag("\"" + md5Hex(e.getValue()) + "\"")
                            .build());
                }
                return ListObjectsV2Response.builder().contents(objs).isTruncated(false).build();
            });
            when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(i -> {
                PutObjectRequest req = i.getArgument(0);
                RequestBody body = i.getArgument(1);
                byte[] bytes = body.contentStreamProvider().newStream().readAllBytes();
                remote.put(req.key(), bytes);
                putCalls.incrementAndGet();
                putOrder.add(req.key().substring(prefix.length()));
                return PutObjectResponse.builder().eTag("\"" + md5Hex(bytes) + "\"").build();
            });
            when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(i -> {
                GetObjectRequest req = i.getArgument(0);
                byte[] bytes = remote.get(req.key());
                return new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) bytes.length).build(),
                        AbortableInputStream.create(new ByteArrayInputStream(bytes))
                );
            });

            List<RenditionObjectToUpload> toUpload = List.of(
                    new RenditionObjectToUpload("init_0.mp4", StorageKey.of(prefix + "init_0.mp4"), initBytes.length, sha256(initBytes), HlsArtifactType.INIT_SEGMENT, MimeType.of("video/mp4"), tierDir.resolve("init_0.mp4")),
                    new RenditionObjectToUpload("seg_00000.m4s", StorageKey.of(prefix + "seg_00000.m4s"), seg0Bytes.length, sha256(seg0Bytes), HlsArtifactType.MEDIA_SEGMENT, MimeType.of("video/iso.segment"), tierDir.resolve("seg_00000.m4s")),
                    new RenditionObjectToUpload("seg_00001.m4s", StorageKey.of(prefix + "seg_00001.m4s"), seg1Bytes.length, sha256(seg1Bytes), HlsArtifactType.MEDIA_SEGMENT, MimeType.of("video/iso.segment"), tierDir.resolve("seg_00001.m4s")),
                    new RenditionObjectToUpload("playlist.m3u8", StorageKey.of(prefix + "playlist.m3u8"), plBytes.length, sha256(plBytes), HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), tierDir.resolve("playlist.m3u8"))
            );
            HlsRenditionUploadResult res = client.uploadImmutableRendition(new HlsRenditionUploadCommand(
                    HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public", assetId, 1, rndUuid,
                    StorageKey.of(prefix), StorageKey.of(prefix + "playlist.m3u8"), StorageKey.of(prefix + "init_0.mp4"),
                    "job-f09:g1", inv, toUpload, () -> false, (rel, sz) -> {}
            ));
            assertEquals(2, putCalls.get(), "F-09: Must skip the 2 MD5-matched preexisting objects and PUT only seg_00001.m4s + playlist.m3u8");
            assertEquals(2, res.putRequestCount());
            assertEquals("playlist.m3u8", putOrder.get(putOrder.size() - 1), "playlist.m3u8 must ALWAYS be uploaded last");
        }
    }

    // =========================================================================
    // F-11: CancelOrSupersede demotes ACTIVE_PACKAGE refs on SUPERSEDED packages
    // =========================================================================
    @Test
    @DisplayName("F-11: CancelOrSupersedeMediaVideoPackagingUseCase demotes ACTIVE_PACKAGE refs to ROLLBACK_RETAINED when superseding READY package")
    void f11_cancelOrSupersedeDemotesActivePackageRefsOnSupersededPackage() {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID pkgId = UUID.randomUUID();
        UUID rndId = UUID.randomUUID();

        MediaAsset asset = MediaAsset.rehydrate(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.ACTIVE, 1, "f11", t0, t0);
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);

        TrackPackageRecord readyPkg = new TrackPackageRecord(
                pkgId, assetId, verId, 1, UUID.randomUUID(), HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                "hls/v/abc/", "hls/v/abc/master.m3u8", SHA_A, null, 6, 120.0, null, null,
                "{}", "{}", 100L, 1, "READY", t0, t0, t0,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, null
        );
        MediaHlsPackageRenditionRef activeRef = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), pkgId, rndId, assetId, verId, 1, "2160p", 0,
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, t0
        );
        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(jobRepo.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of());
        when(legacyPkgRepo.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of());
        when(trackPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(readyPkg));
        when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(pkgId)).thenReturn(List.of(activeRef));

        CancelOrSupersedeMediaVideoPackagingUseCase uc = new CancelOrSupersedeMediaVideoPackagingUseCase(
                assetRepo, jobRepo, legacyPkgRepo, trackPort, rndPort, () -> t0
        );
        uc.cancelAllForAssetDeletion(assetId, "Asset deleted");

        verify(trackPort, times(1)).markSupersededWithoutRemoteDelete(eq(pkgId), eq(t0), any());
        verify(rndPort, times(1)).updateRefRoleForPackage(pkgId, HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null);
    }

    // =========================================================================
    // F-12: Single-tier 4K duration verification against source + avoid_negative_ts
    // =========================================================================
    @Test
    @DisplayName("F-12: FfmpegHlsPackager adds -avoid_negative_ts make_zero and LocalHlsPackageVerifier rejects truncated single-tier 4K output")
    void f12_videoAvoidNegativeTsAndTruncatedSingleTierRejected(@TempDir Path tempDir) throws Exception {
        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 4, "60m", "30s",
                tempDir.toString(), 1024L, "slow", 6,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "300m", "360m", "420m"
        );
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, new BoundedSubprocessRunner());
        HlsLadderPlanner planner = new HlsLadderPlanner();
        HlsLadderPlanner.ProbedVideoSource source4k = new HlsLadderPlanner.ProbedVideoSource(
                3840, 2160, 0, "1:1", "16:9", 3840, 2160, "24/1", "24/1", 24.0, 1500.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", false, 0, null, 0, 0, null
        );
        HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                source4k, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                com.universe.media.domain.HlsRequestedRenditions.ofTiers(List.of(com.universe.media.domain.HlsVideoRenditionTier.P2160)),
                false, HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        );
        List<String> cmd = packager.buildFfmpegCommand(tempDir.resolve("input.mp4"), plan, false);
        int idx = cmd.indexOf("-avoid_negative_ts");
        assertTrue(idx > 0 && "make_zero".equals(cmd.get(idx + 1)),
                "F-12: Video FFmpeg command must include -avoid_negative_ts make_zero");

        // Verify truncated duration check rejects 900s output vs 1500s source
        Method checkMethod = LocalHlsPackageVerifier.class.getDeclaredMethod(
                "verifyOutputDurationMatchesSource", String.class, double.class, double.class, double.class, int.class
        );
        checkMethod.setAccessible(true);
        // Valid within tolerance (1499.5s vs 1500.0s) passes
        assertDoesNotThrow(() -> checkMethod.invoke(null, "2160p", 1499.5, 1499.5, 1500.0, 6));
        // Truncated (900.0s vs 1500.0s) throws HlsPackageVerificationException
        var invEx = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> checkMethod.invoke(null, "2160p", 900.0, 900.0, 1500.0, 6));
        assertInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class, invEx.getCause());
    }

    // =========================================================================
    // F-14 & F-15: Batch size, principal fail-closed, Safari publicOnly manifest & SSR viewerUserId
    // =========================================================================
    @Test
    @DisplayName("F-14 & F-15: Principal fails closed, candidate batch=50, Safari publicOnly forces null viewer, Watch passes viewerUserId")
    void f14AndF15_securityBatchSizeAndSafariPublicOnly() throws Exception {
        assertEquals(50, ClaimMediaVideoPackagingJobUseCase.DEFAULT_CANDIDATE_BATCH_SIZE);

        // F-14: AdminScreenEntryVideoReplacementController.resolvePrincipalId fails closed on null Authentication
        Method resolvePrincipal = AdminScreenEntryVideoReplacementController.class.getDeclaredMethod(
                "resolvePrincipalId", org.springframework.security.core.Authentication.class
        );
        resolvePrincipal.setAccessible(true);
        var invEx = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> resolvePrincipal.invoke(null, (Object) null));
        assertInstanceOf(AccessDeniedException.class, invEx.getCause());

        // F-15: ScreenHybridPlaybackController publicOnly=true strictly passes viewerUserId=null
        GetScreenHybridPlaybackUseCase hybridUc = mock(GetScreenHybridPlaybackUseCase.class);
        UUID entryId = UUID.randomUUID();
        when(hybridUc.getAuthorizedMasterPlaylistWithSourceIdentity(eq(entryId), isNull()))
                .thenReturn(Optional.of(new GetScreenHybridPlaybackUseCase.AuthorizedMasterPlaylistView("#EXTM3U\n", "hls:a:v1")));
        ScreenHybridPlaybackController ctrl = new ScreenHybridPlaybackController(hybridUc);
        ResponseEntity<String> resp = ctrl.getPlaybackManifest(entryId, null, true, null);
        assertEquals(200, resp.getStatusCode().value());
        verify(hybridUc, times(1)).getAuthorizedMasterPlaylistWithSourceIdentity(eq(entryId), isNull());

        // F-15: HybridPlaybackConfigView carries hasPublicAudio
        var mixedCfg = new GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView(
                true, "/api/screen/entries/" + entryId + "/playback-manifest.m3u8",
                "/api/screen/entries/" + entryId + "/audio-token", List.of(), "hls:a:v1", true, true
        );
        assertTrue(mixedCfg.hasPublicAudio());
        assertNotNull(mixedCfg.tokenRenewalUrl());
    }

    // =========================================================================
    // Section 3 + F-06 + F-08: 5-Episode Multi-Episode Queue Acceptance
    // =========================================================================
    @Test
    @DisplayName("Section 3 + F-06 + F-08: Five distinct episodes queue independently, concurrency=1, cancel isolated, failure isolated, R2 outage gated, restart preserved")
    void section3_fiveDistinctEpisodesQueueWithConcurrencyOneCancelIsolationAndR2HealthGate(@TempDir Path tempDir) throws Exception {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        AtomicReference<Instant> clock = new AtomicReference<>(t0);
        ClockPort clockPort = clock::get;

        // 5 distinct synthetic source files for 5 distinct episodes
        List<UUID> assetIds = new ArrayList<>();
        List<UUID> versionIds = new ArrayList<>();
        List<UUID> jobIds = new ArrayList<>();
        Map<UUID, Path> sourceByAsset = new LinkedHashMap<>();
        Map<UUID, MediaAsset> assets = new ConcurrentHashMap<>();
        Map<UUID, MediaAssetVersion> versions = new ConcurrentHashMap<>();
        Map<UUID, MediaVideoPackagingJob> jobs = new ConcurrentHashMap<>();
        Map<UUID, UUID> publishedSourceByAsset = new ConcurrentHashMap<>();

        for (int ep = 1; ep <= 5; ep++) {
            UUID aid = UUID.randomUUID();
            UUID vid = UUID.randomUUID();
            UUID jid = UUID.randomUUID();
            Path src = tempDir.resolve("Kiem_Lai_Phan1_Tap" + ep + "_4K.mp4");
            byte[] content = ("synthetic-mp4-episode-" + ep).getBytes(StandardCharsets.UTF_8);
            Files.write(src, content);
            ContentHash sha = sha256(content);

            assetIds.add(aid);
            versionIds.add(vid);
            jobIds.add(jid);
            sourceByAsset.put(aid, src);

            assets.put(aid, MediaAsset.rehydrate(aid, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "ep-" + ep, t0, t0));
            versions.put(vid, MediaAssetVersion.rehydrate(
                    vid, aid, 1, StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/ep" + ep + ".mp4")),
                    null, sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), content.length, src.getFileName().toString(), t0
            ));
            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                    jid, aid, vid, 1, MediaVideoPackagingMode.HYBRID, "2160p",
                    HlsEncodingProfile.EFFICIENT_H264_V1, 8,
                    "slow", HlsPackagingJobIntent.INITIAL_OR_FULL,
                    null, null, null, "batch-ep-" + ep, 3, t0.plusSeconds(ep)
            );
            jobs.put(jid, job);
        }

        // Duplicate submission idempotency check via CreateMediaVideoPackagingJobUseCase
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        when(assetRepo.findByIdForUpdate(any())).thenAnswer(i -> Optional.ofNullable(assets.get(i.getArgument(0))));
        when(verRepo.findByAssetIdAndVersionNumber(any(), eq(1))).thenAnswer(i -> {
            UUID aid = i.getArgument(0);
            return versions.values().stream().filter(v -> v.getAssetId().equals(aid)).findFirst();
        });
        when(verRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(versions.get(i.getArgument(0))));
        when(jobRepo.findByIdForUpdate(any())).thenAnswer(i -> Optional.ofNullable(jobs.get(i.getArgument(0))));
        when(jobRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(jobs.get(i.getArgument(0))));
        when(jobRepo.save(any())).thenAnswer(i -> {
            MediaVideoPackagingJob j = i.getArgument(0);
            jobs.put(j.getId(), j);
            return j;
        });
        when(jobRepo.findActiveBySourceVersionIdForUpdate(any())).thenAnswer(i -> {
            UUID vid = i.getArgument(0);
            return jobs.values().stream()
                    .filter(j -> j.getSourceVersionId().equals(vid)
                            && (j.getStatus() == MediaVideoPackagingJobStatus.PENDING || j.getStatus() == MediaVideoPackagingJobStatus.LEASED))
                    .findFirst();
        });
        when(jobRepo.findClaimableCandidates(eq(MediaVideoPackagingMode.HYBRID), any(Instant.class), anyInt()))
                .thenAnswer(i -> {
                    Instant now = i.getArgument(1);
                    return jobs.values().stream()
                            .filter(j -> j.isClaimableAt(now))
                            .sorted(Comparator.comparing(MediaVideoPackagingJob::getCreatedAt).thenComparing(j -> j.getId().toString()))
                            .map(j -> new MediaVideoPackagingJobCandidate(j.getId(), j.getAssetId()))
                            .toList();
                });

        CreateMediaVideoPackagingJobUseCase createUseCase = new CreateMediaVideoPackagingJobUseCase(assetRepo, verRepo, jobRepo, clockPort);
        MediaVideoPackagingJob dupEp1 = createUseCase.execute(assetIds.get(0), MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        assertEquals(jobIds.get(0), dupEp1.getId(), "Duplicate submission for Episode 1 must reuse existing active job");

        // Cancel Episode 3 while waiting -> must affect ONLY Episode 3
        clock.set(t0.plusSeconds(10));
        jobs.get(jobIds.get(2)).cancel("Admin cancelled Episode 3", clockPort.now());
        assertEquals(MediaVideoPackagingJobStatus.CANCELLED, jobs.get(jobIds.get(2)).getStatus());
        assertEquals(MediaVideoPackagingJobStatus.PENDING, jobs.get(jobIds.get(0)).getStatus());
        assertEquals(MediaVideoPackagingJobStatus.PENDING, jobs.get(jobIds.get(1)).getStatus());
        assertEquals(MediaVideoPackagingJobStatus.PENDING, jobs.get(jobIds.get(3)).getStatus());
        assertEquals(MediaVideoPackagingJobStatus.PENDING, jobs.get(jobIds.get(4)).getStatus());

        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        ClaimMediaVideoPackagingJobUseCase claimUseCase = new ClaimMediaVideoPackagingJobUseCase(
                assetRepo, verRepo, jobRepo, legacyPkgRepo, clockPort, txMgr, List.of(), null
        );
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        HlsWorkerAdmissionPort admissionPort = new HlsWorkerAdmissionPort() {
            @Override
            public AdmissionDecision tryAcquire() {
                AtomicBoolean released = new AtomicBoolean(false);
                return AdmissionDecision.admitted(new AdmissionLease() {
                    @Override public void release() { released.set(true); }
                    @Override public boolean isReleased() { return released.get(); }
                });
            }
            @Override public int availablePermits() { return 1; }
            @Override public int maxConcurrentPermits() { return 1; }
        };
        HlsStorageHealthGate healthGate = new HlsStorageHealthGate(clockPort);

        AtomicBoolean injectSharedR2403OnEp4 = new AtomicBoolean(true);
        AtomicInteger maxObservedConcurrency = new AtomicInteger(0);
        AtomicInteger activeNow = new AtomicInteger(0);
        List<UUID> processedOrder = new ArrayList<>();

        ClaimedHlsPackagingLeaseProcessor processor = (lease, workerId, leaseGuard) -> {
            int cur = activeNow.incrementAndGet();
            maxObservedConcurrency.accumulateAndGet(cur, Math::max);
            try {
                processedOrder.add(lease.assetId());
                MediaVideoPackagingJob j = jobs.get(lease.jobId());
                // Episode 2 fails with isolated source error (must NOT block Episode 4 & 5)
                if (lease.assetId().equals(assetIds.get(1))) {
                    j.recordPermanentFailure(workerId, lease.leaseGeneration(), "Isolated Episode 2 unsupported source", clockPort.now());
                    return HlsPackagingAttemptOutcome.failure(
                            HlsPackagingOutcomeStatus.PERMANENT_FAILURE, lease, j, "UNSUPPORTED_MEDIA", "Isolated Episode 2 error", null
                    );
                }
                // Episode 4 hits shared R2 403 outage first -> opens HlsStorageHealthGate!
                if (lease.assetId().equals(assetIds.get(3)) && injectSharedR2403OnEp4.compareAndSet(true, false)) {
                    healthGate.recordAuthorizationFailure("R2 403 AccessDenied");
                    j.recordPermanentFailure(workerId, lease.leaseGeneration(), "R2 403 AccessDenied", clockPort.now());
                    return HlsPackagingAttemptOutcome.failure(
                            HlsPackagingOutcomeStatus.PERMANENT_FAILURE, lease, j,
                            HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG, "R2 403 AccessDenied", null
                    );
                }
                // Healthy episode completes and publishes strictly its own source
                healthGate.recordSuccess();
                publishedSourceByAsset.put(lease.assetId(), lease.sourceVersionId());
                j.markSucceeded(workerId, lease.leaseGeneration(), lease.packageId(), clockPort.now());
                return HlsPackagingAttemptOutcome.successHybrid(lease, j, "Published " + lease.assetId(), null);
            } finally {
                activeNow.decrementAndGet();
            }
        };

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-q5", 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofSeconds(5), StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                6, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.any(), Duration.ofMinutes(480)
        );
        RunOneHlsPackagingJobUseCase worker = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimUseCase, heartbeatUseCase, processor, policy, clockPort
        );
        worker.setStorageHealthGate(healthGate);

        // Tick 1 -> Episode 1 SUCCEEDED
        assertEquals(HlsWorkerRuntimeStatus.SUCCESS, worker.runOnce().status());
        assertEquals(MediaVideoPackagingJobStatus.SUCCEEDED, jobs.get(jobIds.get(0)).getStatus());
        assertEquals(versionIds.get(0), publishedSourceByAsset.get(assetIds.get(0)));

        // Tick 2 -> Episode 2 isolated permanent failure (Episode 3 was cancelled so skipped!)
        assertEquals(HlsWorkerRuntimeStatus.PERMANENT_FAILURE, worker.runOnce().status());
        assertEquals(MediaVideoPackagingJobStatus.FAILED, jobs.get(jobIds.get(1)).getStatus());

        // Tick 3 -> Episode 4 hits shared R2 403 -> opens storage health gate!
        assertEquals(HlsWorkerRuntimeStatus.PERMANENT_FAILURE, worker.runOnce().status());
        assertTrue(healthGate.isOpen(), "F-06: R2 403 must open HlsStorageHealthGate");

        // Tick 4 -> Episode 5 is PRESERVED in PENDING (NOT claimed, NOT failed!)
        HlsWorkerRunOutcome gatedOutcome = worker.runOnce();
        assertEquals(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED, gatedOutcome.status());
        assertEquals(MediaVideoPackagingJobStatus.PENDING, jobs.get(jobIds.get(4)).getStatus(),
                "F-06: Shared R2 outage MUST NOT destroy queued Episode 5!");

        // Simulate worker restart + cooldown elapsed (6 min) -> new worker instance picks up preserved Episode 5!
        worker.shutdown();
        clock.set(clock.get().plus(Duration.ofMinutes(6)));
        RunOneHlsPackagingJobUseCase restartedWorker = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimUseCase, heartbeatUseCase, processor, policy, clockPort
        );
        restartedWorker.setStorageHealthGate(healthGate);

        assertEquals(HlsWorkerRuntimeStatus.SUCCESS, restartedWorker.runOnce().status());
        assertEquals(MediaVideoPackagingJobStatus.SUCCEEDED, jobs.get(jobIds.get(4)).getStatus());
        assertEquals(versionIds.get(4), publishedSourceByAsset.get(assetIds.get(4)));
        assertFalse(healthGate.isOpen(), "Gate must close after half-open success");

        // Final invariants: concurrency=1, zero cross-episode publication, Episode 3 still CANCELLED
        assertEquals(1, maxObservedConcurrency.get());
        assertEquals(MediaVideoPackagingJobStatus.CANCELLED, jobs.get(jobIds.get(2)).getStatus());
        assertNull(publishedSourceByAsset.get(assetIds.get(1)));
        assertNull(publishedSourceByAsset.get(assetIds.get(2)));
        assertEquals(Set.of(assetIds.get(0), assetIds.get(4)), publishedSourceByAsset.keySet());
        restartedWorker.shutdown();
    }

    // =========================================================================
    // FIX02-FINAL01 Section 4: Persistent R2 403 must NOT consume queued jobs across expired cooldowns
    // =========================================================================
    @Test
    @DisplayName("FIX02-FINAL01 Section 4: Persistent R2 403 across expired cooldowns probes storage first without consuming unrelated queued jobs")
    void section4_persistentR2AuthOutageProbesBeforeClaimingAndPreservesAllQueuedJobs() {
        Instant t0 = Instant.parse("2026-12-26T10:00:00Z");
        AtomicReference<Instant> clock = new AtomicReference<>(t0);
        ClockPort clockPort = clock::get;

        HlsStorageHealthGate healthGate = new HlsStorageHealthGate(clockPort);
        ClaimMediaVideoPackagingJobUseCase claimUseCase = mock(ClaimMediaVideoPackagingJobUseCase.class);
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        ClaimedHlsPackagingLeaseProcessor processor = mock(ClaimedHlsPackagingLeaseProcessor.class);
        HlsWorkerAdmissionPort admissionPort = new HlsWorkerAdmissionPort() {
            @Override
            public AdmissionDecision tryAcquire() {
                AtomicBoolean released = new AtomicBoolean(false);
                return AdmissionDecision.admitted(new AdmissionLease() {
                    @Override public void release() { released.set(true); }
                    @Override public boolean isReleased() { return released.get(); }
                });
            }
            @Override public int availablePermits() { return 1; }
            @Override public int maxConcurrentPermits() { return 1; }
        };
        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-probe-gate", 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofSeconds(5), StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                8, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.any(), Duration.ofMinutes(480)
        );

        AtomicBoolean r2StillReturning403 = new AtomicBoolean(true);
        AtomicInteger probeCalls = new AtomicInteger(0);
        RunOneHlsPackagingJobUseCase worker = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimUseCase, heartbeatUseCase, processor, policy, clockPort
        );
        worker.setStorageHealthGate(healthGate);
        worker.setStorageRecoveryProbe(() -> {
            probeCalls.incrementAndGet();
            if (r2StillReturning403.get()) {
                throw new HlsStorageAuthorizationException(403, "AccessDenied", "kiemlai-hls-public", "PREFLIGHT", "_probe", "Still 403");
            }
        });

        // Initial auth failure opens gate (5 min cooldown)
        healthGate.recordAuthorizationFailure("Initial R2 403 AccessDenied");
        assertTrue(healthGate.isOpen());

        // During cooldown -> blocked, 0 probes, 0 DB claims
        assertEquals(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED, worker.runOnce().status());
        assertEquals(0, probeCalls.get());
        verify(claimUseCase, never()).claimNext(any(), any(), any(), any(), anyInt(), any());

        // Cooldown #1 expires (+6m) while R2 STILL 403 -> probe runs, fails 403, re-opens (10m cooldown), ZERO DB claims!
        clock.set(clock.get().plus(Duration.ofMinutes(6)));
        HlsWorkerRunOutcome afterCooldown1 = worker.runOnce();
        assertEquals(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED, afterCooldown1.status());
        assertEquals(1, probeCalls.get());
        assertTrue(healthGate.isOpen(), "Gate must re-open after failed readiness probe");
        verify(claimUseCase, never()).claimNext(any(), any(), any(), any(), anyInt(), any());

        // Cooldown #2 expires (+11m) while R2 STILL 403 -> probe runs, fails 403, re-opens (15m max cooldown), ZERO DB claims!
        clock.set(clock.get().plus(Duration.ofMinutes(11)));
        HlsWorkerRunOutcome afterCooldown2 = worker.runOnce();
        assertEquals(HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED, afterCooldown2.status());
        assertEquals(2, probeCalls.get());
        assertTrue(healthGate.isOpen());
        verify(claimUseCase, never()).claimNext(any(), any(), any(), any(), anyInt(), any());

        // Owner replaces R2 credentials -> Cooldown #3 expires (+16m) -> probe SUCCEEDS -> gate closes -> worker now claims cleanly!
        r2StillReturning403.set(false);
        clock.set(clock.get().plus(Duration.ofMinutes(16)));
        when(claimUseCase.claimNext(any(), any(), any(), any(), anyInt(), any())).thenReturn(Optional.empty());
        HlsWorkerRunOutcome recovered = worker.runOnce();
        assertEquals(HlsWorkerRuntimeStatus.IDLE, recovered.status());
        assertEquals(3, probeCalls.get());
        assertFalse(healthGate.isOpen(), "Gate must close once bounded readiness probe succeeds");
        verify(claimUseCase, times(1)).claimNext(any(), any(), any(), any(), anyInt(), any());
        worker.shutdown();
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    static CheckpointKeyInput buildKeyInput(UUID assetId, UUID versionId) {
        return new CheckpointKeyInput(
                assetId, versionId, 1, ContentHash.of(SHA_A),
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6, List.of("2160p"), HlsStorageKeyFormat.V2
        );
    }

    static Path createSyntheticAttemptDir(Path scratchRoot, String dirName) throws Exception {
        Path attemptDir = scratchRoot.resolve(dirName);
        Files.createDirectories(attemptDir.resolve("2160p"));
        Files.writeString(attemptDir.resolve("2160p/playlist.m3u8"), "#EXTM3U\n#EXT-X-ENDLIST\n", StandardCharsets.UTF_8);
        Files.write(attemptDir.resolve("2160p/init_0.mp4"), "synthetic-init-bytes".getBytes(StandardCharsets.UTF_8));
        Files.write(attemptDir.resolve("2160p/seg_00000.m4s"), "synthetic-segment-bytes".getBytes(StandardCharsets.UTF_8));
        return attemptDir;
    }

    static HlsMediaTimelineEvidenceExtractor.ExtractedRenditionMetadata buildExtractedMetadata(Path tierDir) throws Exception {
        List<HlsRenditionObjectInventory.Entry> entries = new ArrayList<>();
        List<Path> paths = new ArrayList<>();
        for (String name : List.of("init_0.mp4", "playlist.m3u8", "seg_00000.m4s")) {
            Path p = tierDir.resolve(name);
            byte[] data = Files.readAllBytes(p);
            entries.add(new HlsRenditionObjectInventory.Entry(name, data.length, sha256(data)));
            paths.add(p);
        }
        HlsRenditionObjectInventory inv = HlsRenditionObjectInventory.of(entries);
        return new HlsMediaTimelineEvidenceExtractor.ExtractedRenditionMetadata(
                "2160p", "init_0.mp4", entries.get(0).sha256(), "avc1.640033", 3840, 2160, 24.0,
                "High", "5.1", 4, HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{}", 1, 6.0, 90000L,
                List.of(6.0), List.of(0.0), List.of(6.0), ContentHash.of(SHA_C), true, true, true,
                6_000_000L, 4_500_000L, inv, paths
        );
    }

    private static ContentHash sha256(byte[] data) throws Exception {
        return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
    }

    private static String md5Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
    }

    private static String toBase64UrlUuid(UUID u) {
        byte[] bytes = new byte[16];
        long msb = u.getMostSignificantBits();
        long lsb = u.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) bytes[i] = (byte) (msb >>> (8 * (7 - i)));
        for (int i = 8; i < 16; i++) bytes[i] = (byte) (lsb >>> (8 * (7 - (i - 8))));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static final class SubprocessCheckpointHolderMain {
        public static void main(String[] args) throws Exception {
            Path scratchRoot = Path.of(args[0]);
            UUID assetId = UUID.fromString(args[1]);
            UUID versionId = UUID.fromString(args[2]);
            UUID ownerJobId = UUID.fromString(args[3]);
            Instant now = Instant.parse("2026-12-26T10:00:00Z");
            ClockPort clockPort = () -> now;
            HlsScratchOwnership ownership = new HlsScratchOwnership();
            HlsLocalEncodeCheckpointStore store = new HlsLocalEncodeCheckpointStore(scratchRoot, ownership, clockPort);

            String dirName = "hls-pkg-fix02-child-holder";
            Path attemptDir = createSyntheticAttemptDir(scratchRoot, dirName);
            HlsScratchOwnership.OwnershipLease lease =
                    ownership.acquireForPackagingAttempt(scratchRoot, attemptDir, assetId);
            LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult local =
                    mock(LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult.class);
            when(local.packageRoot()).thenReturn(attemptDir);
            SealedCheckpointHandle handle = store.sealCheckpoint(
                    buildKeyInput(assetId, versionId), ownerJobId, 6.0,
                    List.of(buildExtractedMetadata(attemptDir.resolve("2160p"))), local
            );
            System.out.println("READY|" + dirName + "|" + handle.checkpointKey() + "|lockHeld=" + (lease != null));
            System.out.flush();
            Thread.sleep(60_000L);
        }
    }
}
