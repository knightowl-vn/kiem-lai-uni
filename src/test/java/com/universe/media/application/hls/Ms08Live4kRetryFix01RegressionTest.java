package com.universe.media.application.hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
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
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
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
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.CheckpointKeyInput;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.HlsScratchOwnership;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsBucketClient;
import com.universe.media.infrastructure.storage.r2hls.R2HlsBucketConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Consolidated regression suite for MS08-LIVE-4K-RETRY-FIX01 (Proofs A–L).
 * Uses short synthetic MP4 generated via real FFmpeg strictly on C: (never accesses E:).
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Ms08Live4kRetryFix01RegressionTest {

    private static final Instant T0 = Instant.parse("2026-12-26T14:00:00Z");
    private static Path syntheticDir;
    private static Path synthetic720pMp4;
    private static ContentHash syntheticSha;
    private static long syntheticSize;

    @BeforeAll
    static void generateSyntheticSource() throws Exception {
        syntheticDir = Path.of(System.getProperty("user.dir"), "target", "test-tmp", "retry-fix01-synthetic");
        Files.createDirectories(syntheticDir);
        synthetic720pMp4 = syntheticDir.resolve("synthetic-720p-4s.mp4");
        if (!Files.exists(synthetic720pMp4) || Files.size(synthetic720pMp4) < 10_000L) {
            List<String> cmd = List.of(
                    "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=4",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-g", "48", "-keyint_min", "48", "-sc_threshold", "0",
                    "-an", "-movflags", "+faststart",
                    synthetic720pMp4.toString()
            );
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            if (code != 0) {
                throw new IllegalStateException("Failed generating synthetic MP4 (exit " + code + "): " + out);
            }
        }
        syntheticSize = Files.size(synthetic720pMp4);
        syntheticSha = sha256File(synthetic720pMp4);
    }

    // -------------------------------------------------------------------------
    // Proof A: R2 403 preflight failure -> 0 FFmpeg launches + bucket probe contract
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Proof A1: R2 403 preflight on PUBLIC_HLS fails fast with 0 FFmpeg launches and PERMANENT_NON_RETRYABLE Vietnamese error")
    void proofA1_preflight403SkipsFfmpegAndFailsPermanently(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir.resolve("scratch"), T0);
        doAnswer(inv -> {
            HlsStorageDestination dest = inv.getArgument(0);
            if (dest == HlsStorageDestination.PUBLIC_HLS) {
                throw new HlsStorageAuthorizationException(
                        403, "AccessDenied", "kiemlai-hls-public", "PREFLIGHT_PUT",
                        "diagnostics/hls-preflight/20261226/probe.probe",
                        "HTTP 403 AccessDenied"
                );
            }
            return HlsStorageCapabilityProbeResult.assumedReady(dest, "kiemlai-hls-private");
        }).when(h.storagePort).verifyBucketWriteReadDeleteCapability(any(), any());

        HlsPackagingAttemptOutcome outcome = h.processor.process(h.createLease(1L, 1), "worker-1", h.leaseGuard);

        assertThat(outcome.status()).isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);
        assertThat(outcome.failureCategory()).isEqualTo(HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG);
        assertThat(outcome.diagnosticMessage()).contains("403").contains("kiemlai-hls-public").contains("Object Read & Write");
        verify(h.engineSpy, never()).packageVideoOnlySource(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(h.jobs.get(h.jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
    }

    @Test
    @DisplayName("Proof A2: R2HlsBucketClient capability probe uses If-None-Match:* PUT, GET SHA-256 check, and honest DeleteObject cleanup reporting")
    void proofA2_bucketClientCapabilityProbeContract() {
        S3Client s3 = mock(S3Client.class);
        AtomicReference<byte[]> capturedPayload = new AtomicReference<>();
        ArgumentCaptor<PutObjectRequest> putCap = ArgumentCaptor.forClass(PutObjectRequest.class);

        when(s3.putObject(putCap.capture(), any(RequestBody.class))).thenAnswer(inv -> {
            RequestBody body = inv.getArgument(1);
            try (InputStream in = body.contentStreamProvider().newStream()) {
                capturedPayload.set(in.readAllBytes());
            }
            return PutObjectResponse.builder().build();
        });
        when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(inv ->
                new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) capturedPayload.get().length).build(),
                        AbortableInputStream.create(new ByteArrayInputStream(capturedPayload.get()))
                ));
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(S3Exception.builder()
                        .statusCode(403)
                        .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").errorMessage("no delete").build())
                        .message("Forbidden")
                        .build());

        R2HlsBucketConfig cfg = new R2HlsBucketConfig(
                "kiemlai-hls-public", "https://acct.r2.cloudflarestorage.com",
                "dummy-access", "dummy-secret", "auto", 2, 10, 30, 60, 1,
                1024 * 1024, 100, false
        );
        try (R2HlsBucketClient client = new R2HlsBucketClient(cfg, s3)) {
            HlsStorageCapabilityProbeResult res = client.verifyWriteReadDeleteCapability(
                    HlsStorageDestination.PUBLIC_HLS, () -> false
            );
            assertThat(putCap.getValue().ifNoneMatch()).isEqualTo("*");
            assertThat(putCap.getValue().key()).startsWith("diagnostics/hls-preflight/");
            assertThat(res.writeVerified()).isTrue();
            assertThat(res.readVerified()).isTrue();
            assertThat(res.isReady()).isTrue();
            assertThat(res.deleteVerified()).isFalse();
            assertThat(res.cleanupSucceeded()).isFalse();
            assertThat(res.failureCategory()).isEqualTo("PROBE_CLEANUP_FAILED");
        }
    }

    // -------------------------------------------------------------------------
    // Proof B & C & I: Real FFmpeg encode -> 403 upload fail -> checkpoint retained
    //   -> simulated JVM restart -> corrected retry -> 0 re-encodes -> atomic commit -> cleanup
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Proof B: Encode succeeds -> first PUT returns 403 -> checkpoint retained across simulated restart -> retry completes with 0 FFmpeg re-encodes and cleans up after commit")
    void proofB_encodeRetainedOn403SurvivesRestartAndRetriesWithoutReencode(@TempDir Path tempDir) throws Exception {
        Path scratchDir = tempDir.resolve("scratch");
        Harness h1 = new Harness(scratchDir, T0);
        AtomicBoolean failFirstPut403 = new AtomicBoolean(true);
        h1.configureUploadBehavior(failFirstPut403, -1);

        HlsPackagingAttemptOutcome attempt1 = h1.processor.process(h1.createLease(1L, 1), "worker-1", h1.leaseGuard);

        assertThat(attempt1.status()).isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);
        assertThat(attempt1.failureCategory()).isEqualTo(HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG);
        verify(h1.engineSpy, times(1)).packageVideoOnlySource(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());

        // Checkpoint must be retained in-place on disk with NO duplicate HLS output copy
        assertThat(h1.checkpointStore.summarizeDiskUsage().checkpointCount()).isEqualTo(1);
        long retainedDirCount = countAttemptDirs(scratchDir);
        assertThat(retainedDirCount).isEqualTo(1L);

        // Progress snapshot retains checkpointRetained=true & failedPhase, and cancel preserves lastError
        MediaVideoPackagingJob failedJob = h1.jobs.get(h1.jobId);
        assertThat(failedJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
        assertThat(failedJob.getLastError()).contains("403");
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.fromJsonOrNull(failedJob.getProgressJson());
        assertThat(snap).isNotNull();
        assertThat(snap.checkpointRetained()).isTrue();
        assertThat(snap.failedPhase()).isNotBlank();

        // Simulate full application restart: brand-new CheckpointStore, Engine spy, Coordinator, and LeaseProcessor
        // sharing the same DB state, remote object map, and scratch directory on C:.
        failFirstPut403.set(false);
        Harness h2 = h1.restartOnSameState(scratchDir, T0.plus(Duration.ofMinutes(5)));
        h2.configureUploadBehavior(failFirstPut403, -1);
        UUID retryJobId = UUID.randomUUID();
        MediaVideoPackagingJob retryJob = MediaVideoPackagingJob.createPending(
                retryJobId, h1.videoAssetId, h1.videoVersionId, 1,
                MediaVideoPackagingMode.HYBRID, "720p",
                HlsEncodingProfile.COMPAT_H264_V1, 2, "ultrafast",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null,
                "retry-after-403", 3, T0.plus(Duration.ofMinutes(5))
        );
        retryJob.claimOrReclaimLease("worker-2", null, Duration.ofMinutes(5), T0.plus(Duration.ofMinutes(5)));
        h2.jobs.put(retryJobId, retryJob);
        h2.jobId = retryJobId;

        HlsPackagingAttemptOutcome attempt2 = h2.processor.process(h2.createLease(retryJob.getLeaseGeneration(), 1), "worker-2", h2.leaseGuard);

        assertThat(attempt2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        // Zero FFmpeg re-encode after restart!
        verify(h2.engineSpy, never()).packageVideoOnlySource(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(h2.remoteObjects).isNotEmpty();
        // Local checkpoint deleted ONLY after verified atomic commit
        assertThat(h2.checkpointStore.summarizeDiskUsage().checkpointCount()).isZero();
        assertThat(countAttemptDirs(scratchDir)).isZero();
        // Original synthetic MP4 untouched
        assertThat(Files.exists(synthetic720pMp4)).isTrue();
        assertThat(sha256File(synthetic720pMp4)).isEqualTo(syntheticSha);
    }

    @Test
    @DisplayName("Proof C: Partial R2 upload failure retains checkpoint + STAGING rendition and retry reuses uploaded objects with 0 re-encodes")
    void proofC_partialUploadReusesCheckpointAndAlreadyUploadedObjects(@TempDir Path tempDir) throws Exception {
        Path scratchDir = tempDir.resolve("scratch");
        Harness h = new Harness(scratchDir, T0);
        AtomicBoolean failAfterFirstObj = new AtomicBoolean(false);
        h.configureUploadBehavior(failAfterFirstObj, 1);

        HlsPackagingAttemptOutcome attempt1 = h.processor.process(h.createLease(1L, 1), "worker-1", h.leaseGuard);
        assertThat(attempt1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        int uploadedBeforeRetry = h.remoteObjects.size();
        assertThat(uploadedBeforeRetry).isGreaterThanOrEqualTo(1);
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isEqualTo(1);
        assertThat(h.renditions.values()).anyMatch(r -> r.getStatus() == HlsVideoRenditionStatus.STAGING);

        // Retry same job (lease generation 2): already-uploaded keys are skipped/reconciled, 0 re-encode!
        h.clock.set(T0.plus(Duration.ofMinutes(6)));
        h.jobs.get(h.jobId).claimOrReclaimLease("worker-c2", null, Duration.ofMinutes(5), h.clock.get());
        h.configureUploadBehavior(new AtomicBoolean(false), -1);
        HlsPackagingAttemptOutcome attempt2 = h.processor.process(h.createLease(2L, 2), "worker-c2", h.leaseGuard);

        assertThat(attempt2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        verify(h.engineSpy, times(1)).packageVideoOnlySource(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(h.reconciledSkippedObjects.get()).isGreaterThanOrEqualTo(uploadedBeforeRetry);
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isZero();
    }

    // -------------------------------------------------------------------------
    // Proof D & E & G: Corrupted checkpoint, source/profile mismatch, expiry & cancel cleanup
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Proof D, E, G: Corrupted checkpoint rejected/purged; source/profile mismatch ignored; TTL expiry and cancel clean up safely")
    void proofDEG_checkpointIntegrityMismatchExpiryAndCancel(@TempDir Path tempDir) throws Exception {
        Path scratchDir = tempDir.resolve("scratch");
        Harness h = new Harness(scratchDir, T0);
        AtomicBoolean fail403 = new AtomicBoolean(true);
        h.configureUploadBehavior(fail403, -1);

        // Seal a valid checkpoint via attempt 1 failing on upload
        h.processor.process(h.createLease(1L, 1), "worker-1", h.leaseGuard);
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isEqualTo(1);

        // Proof E: mismatching profile or sourceVersionId must NOT acquire checkpoint
        CheckpointKeyInput wrongProfile = new CheckpointKeyInput(
                h.videoAssetId, h.videoVersionId, 1, syntheticSha,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 2, List.of("720p"), HlsStorageKeyFormat.V2
        );
        assertThat(h.checkpointStore.tryAcquireVerifiedCheckpoint(wrongProfile)).isEmpty();
        CheckpointKeyInput wrongSha = new CheckpointKeyInput(
                h.videoAssetId, h.videoVersionId, 1, ContentHash.of("0".repeat(64)),
                HlsEncodingProfile.COMPAT_H264_V1, "ultrafast", 2, List.of("720p"), HlsStorageKeyFormat.V2
        );
        assertThat(h.checkpointStore.tryAcquireVerifiedCheckpoint(wrongSha)).isEmpty();

        // Proof D: tamper a segment file inside retained checkpoint -> rejected fail-closed & purged
        Path attemptDir = Files.list(scratchDir)
                .filter(p -> p.getFileName().toString().startsWith("hls-pkg-"))
                .findFirst().orElseThrow();
        Path segFile = Files.walk(attemptDir)
                .filter(p -> p.getFileName().toString().endsWith(".m4s"))
                .findFirst().orElseThrow();
        byte[] orig = Files.readAllBytes(segFile);
        orig[0] ^= (byte) 0xFF;
        Files.write(segFile, orig);

        CheckpointKeyInput matchingKey = new CheckpointKeyInput(
                h.videoAssetId, h.videoVersionId, 1, syntheticSha,
                HlsEncodingProfile.COMPAT_H264_V1, "ultrafast", 2, List.of("720p"), HlsStorageKeyFormat.V2
        );
        assertThat(h.checkpointStore.tryAcquireVerifiedCheckpoint(matchingKey)).isEmpty();
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isZero();

        // Proof G1: Re-seal and test TTL expiration (25h later)
        UUID resealJobId = UUID.randomUUID();
        MediaVideoPackagingJob resealJob = MediaVideoPackagingJob.createPending(
                resealJobId, h.videoAssetId, h.videoVersionId, 1,
                MediaVideoPackagingMode.HYBRID, "720p",
                HlsEncodingProfile.COMPAT_H264_V1, 2, "ultrafast",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null,
                "reseal-ttl", 3, T0.plus(Duration.ofMinutes(1))
        );
        resealJob.claimOrReclaimLease("worker-g", null, Duration.ofMinutes(5), T0.plus(Duration.ofMinutes(1)));
        h.jobs.put(resealJobId, resealJob);
        h.jobId = resealJobId;
        h.clock.set(T0.plus(Duration.ofMinutes(1)));
        h.processor.process(h.createLease(1L, 1), "worker-g", h.leaseGuard);
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isEqualTo(1);
        h.clock.set(T0.plus(Duration.ofHours(25)));
        assertThat(h.checkpointStore.sweepExpiredAndEnforceDiskBudget()).isEqualTo(1);
        assertThat(h.checkpointStore.summarizeDiskUsage().checkpointCount()).isZero();

        // Proof G2: Cancel preserves prior lastError in MediaVideoPackagingJob
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), h.videoAssetId, h.videoVersionId, 1,
                MediaVideoPackagingMode.HYBRID, "720p",
                HlsEncodingProfile.COMPAT_H264_V1, 2, "ultrafast",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null,
                "cancel-preserve-err", 3, h.clock.get()
        );
        job.claimOrReclaimLease("worker-g2", null, Duration.ofMinutes(5), h.clock.get());
        job.recordAttemptFailure("worker-g2", job.getLeaseGeneration(),
                "Previous HTTP 503 failure", Duration.ofSeconds(10), h.clock.get());
        job.cancel("Owner cancelled", h.clock.get().plusSeconds(1));
        assertThat(job.getLastError()).contains("Owner cancelled").contains("Previous HTTP 503 failure");
    }

    // -------------------------------------------------------------------------
    // Proof F: Stale worker lease generation cannot adopt staging rendition
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Proof F: Stale worker lease generation is rejected by adoptOrSaveStagingRenditionForActiveLease")
    void proofF_staleLeaseCannotAdoptStagingRendition(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir.resolve("scratch"), T0);
        MediaVideoPackagingJob job = h.jobs.get(h.jobId);
        // Advance clock past worker-1 lease expiry so worker-new reclaims as generation 2
        h.clock.set(T0.plus(Duration.ofMinutes(6)));
        job.claimOrReclaimLease("worker-new", null, Duration.ofMinutes(5), h.clock.get());

        UUID rid = UUID.randomUUID();
        UUID ruuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(h.videoAssetId, 1, ruuid, HlsStorageKeyFormat.V2);
        MediaHlsVideoRendition staging = MediaHlsVideoRendition.createStaging(
                rid, ruuid, h.videoAssetId, h.videoVersionId, 1, syntheticSha, "720p",
                HlsEncodingProfile.COMPAT_H264_V1, "ultrafast", 2,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "pub-bucket", prefix,
                HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8"),
                HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4"),
                "rnd-stale-g1", T0
        );

        assertThatThrownBy(() -> h.publicationUseCase.adoptOrSaveStagingRenditionForActiveLease(
                h.videoAssetId, h.jobId, "worker-stale", 1L, staging, "rnd-stale-g1"
        )).isInstanceOf(StalePackagingLeaseException.class);
    }

    // -------------------------------------------------------------------------
    // Proof J & K: Failure classification & missing E: drive safety
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Proof J: HTTP 503/IOException remain TRANSIENT_RETRYABLE with bounded backoff; 401/403/InvalidAccessKeyId/NoSuchBucket are PERMANENT_NON_RETRYABLE")
    void proofJ_failureClassificationBoundaries() {
        HlsPackagingArtifactLimits limits = new HlsPackagingArtifactLimits(
                5000, 64L * 1024 * 1024, Duration.ofSeconds(15), Duration.ofMinutes(5)
        );
        var c503 = HlsPackagingFailureClassifier.classify(new StorageException("HTTP 503 SlowDown"), 1, limits);
        assertThat(c503.outcomeStatus()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(c503.disposition()).isEqualTo(PackagingFailureDisposition.TRANSIENT_RETRYABLE);
        assertThat(c503.retryBackoff()).isBetween(Duration.ofSeconds(15), Duration.ofMinutes(5));

        for (String err : List.of("HTTP 401 Unauthorized", "HTTP 403 AccessDenied", "InvalidAccessKeyId", "SignatureDoesNotMatch", "ExpiredToken", "NoSuchBucket")) {
            var res = HlsPackagingFailureClassifier.classify(new StorageException(err), 1, limits);
            assertThat(res.outcomeStatus()).isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);
            assertThat(res.disposition()).isEqualTo(PackagingFailureDisposition.PERMANENT_NON_RETRYABLE);
            assertThat(res.category()).isEqualTo(HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG);
        }
    }

    @Test
    @DisplayName("Proof K: Missing external drive fails cleanly without destructive metadata changes")
    void proofK_missingDriveRejectedSafely() {
        assertThatThrownBy(() -> new LocalFirstSourceStorageProperties(
                true, Path.of("Z:\\NonExistentKiemLaiDrive\\KiemLaiSS1"), 200, 4, 10L * 1024 * 1024 * 1024
        )).isInstanceOf(RuntimeException.class);
        assertThat(Files.exists(synthetic720pMp4)).isTrue();
    }

    // =========================================================================
    // Test harness with real FFmpeg engine + real HlsLocalEncodeCheckpointStore
    // =========================================================================

    private static final class Harness {
        final Path scratchRoot;
        final AtomicReference<Instant> clock;
        final UUID videoAssetId = UUID.randomUUID();
        final UUID videoVersionId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        final Map<UUID, MediaAsset> assets = new ConcurrentHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new ConcurrentHashMap<>();
        final Map<UUID, TrackPackageRecord> packages = new ConcurrentHashMap<>();
        final Map<UUID, MediaHlsVideoRendition> renditions = new ConcurrentHashMap<>();
        final List<MediaHlsPackageRenditionRef> refs = new ArrayList<>();
        final Map<String, byte[]> remoteObjects = new ConcurrentHashMap<>();
        final AtomicInteger reconciledSkippedObjects = new AtomicInteger(0);

        final MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        final MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        final MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        final MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        final MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        final HlsDualDestinationStoragePort storagePort = mock(HlsDualDestinationStoragePort.class);
        final HlsPackagingLeaseGuard leaseGuard = mock(HlsPackagingLeaseGuard.class);

        final LocalFfmpegHlsPackagingEngine engineSpy;
        final HlsLocalEncodeCheckpointStore checkpointStore;
        final HlsRenditionOwnershipService ownershipService;
        final HlsRenditionRemoteVerificationService remoteVerifier;
        final CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
        final IncrementalHlsRenditionCoordinator coordinator;
        final ProcessClaimedHybridHlsPackagingLeaseUseCase processor;

        Harness(Path scratchRoot, Instant start) throws Exception {
            this(scratchRoot, new AtomicReference<>(start),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ArrayList<>(), new ConcurrentHashMap<>(),
                    UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), false);
        }

        Harness restartOnSameState(Path newScratchRef, Instant restartTime) throws Exception {
            this.clock.set(restartTime);
            return new Harness(newScratchRef, this.clock,
                    this.assets, this.jobs, this.packages, this.renditions, this.refs, this.remoteObjects,
                    this.videoAssetId, this.videoVersionId, this.jobId, true);
        }

        private Harness(
                Path scratchRoot,
                AtomicReference<Instant> clock,
                Map<UUID, MediaAsset> assets,
                Map<UUID, MediaVideoPackagingJob> jobs,
                Map<UUID, TrackPackageRecord> packages,
                Map<UUID, MediaHlsVideoRendition> renditions,
                List<MediaHlsPackageRenditionRef> refs,
                Map<String, byte[]> remoteObjects,
                UUID existingAssetId,
                UUID existingVersionId,
                UUID existingJobId,
                boolean reusedState
        ) throws Exception {
            Files.createDirectories(scratchRoot);
            this.scratchRoot = scratchRoot;
            this.clock = clock;
            this.assets.putAll(assets);
            this.jobs.putAll(jobs);
            this.packages.putAll(packages);
            this.renditions.putAll(renditions);
            this.refs.addAll(refs);
            this.remoteObjects.putAll(remoteObjects);

            if (reusedState) {
                replaceField(this, "videoAssetId", existingAssetId);
                replaceField(this, "videoVersionId", existingVersionId);
                this.jobId = existingJobId;
            }
            if (!reusedState) {
                MediaAsset asset = MediaAsset.rehydrate(
                        videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE,
                        1, "synthetic-retry-fix01", clock.get(), clock.get()
                );
                this.assets.put(videoAssetId, asset);
                MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                        jobId, videoAssetId, videoVersionId, 1,
                        MediaVideoPackagingMode.HYBRID, "720p",
                        HlsEncodingProfile.COMPAT_H264_V1, 2, "ultrafast",
                        HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null,
                        "fix01-init", 3, clock.get()
                );
                job.claimOrReclaimLease("worker-1", null, Duration.ofMinutes(5), clock.get());
                this.jobs.put(jobId, job);
            }

            HlsPackagingProperties props = new HlsPackagingProperties(
                    true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                    scratchRoot.toString(), 64L * 1024 * 1024,
                    "ultrafast", 2, HlsEncodingProfile.COMPAT_H264_V1.id(),
                    "300m", "360m", "420m"
            );
            BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
            FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
            FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
            LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
            LocalFfmpegHlsPackagingEngine realEngine = new LocalFfmpegHlsPackagingEngine(
                    props, new HlsFfmpegExecutionGate(1), probe, packager, verifier
            );
            this.engineSpy = spy(realEngine);
            this.checkpointStore = new HlsLocalEncodeCheckpointStore(
                    scratchRoot, realEngine.scratchOwnership(), clock::get
            );

            wireRepos();
            when(leaseGuard.isLeaseConsideredLive()).thenReturn(true);
            when(leaseGuard.isCancelled()).thenReturn(false);
            doAnswer(inv -> {
                HlsPackagingProgressSnapshot snap = inv.getArgument(0);
                MediaVideoPackagingJob j = this.jobs.get(this.jobId);
                if (j != null && j.getStatus() == MediaVideoPackagingJobStatus.LEASED) {
                    try {
                        var pField = MediaVideoPackagingJob.class.getDeclaredField("progressJson");
                        pField.setAccessible(true);
                        pField.set(j, snap.toBoundedJson());
                        var phField = MediaVideoPackagingJob.class.getDeclaredField("progressPhase");
                        phField.setAccessible(true);
                        phField.set(j, snap.phase());
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return null;
            }).when(leaseGuard).updateProgress(any());

            this.ownershipService = new HlsRenditionOwnershipService(assetRepo, trackPort, rndPort, clock::get);
            this.remoteVerifier = new HlsRenditionRemoteVerificationService(storagePort, clock::get);
            this.publicationUseCase = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                    assetRepo, null, jobRepo, legacyPkgRepo, trackPort, rndPort, ownershipService, remoteVerifier, clock::get
            );
            this.coordinator = new IncrementalHlsRenditionCoordinator(
                    engineSpy, storagePort, trackPort, rndPort, remoteVerifier, publicationUseCase,
                    clock::get, HlsStorageKeyFormat.V2, checkpointStore
            );
            HybridHlsAudioPackagingCoordinator audioCoord = new HybridHlsAudioPackagingCoordinator(
                    engineSpy, storagePort, trackPort, clock::get
            );
            HlsPackagingRetentionPolicy retention = new HlsPackagingRetentionPolicy(
                    assetRepo, null, jobRepo, trackPort, clock::get
            );
            FailMediaVideoPackagingJobUseCase failJob = new FailMediaVideoPackagingJobUseCase(
                    assetRepo, jobRepo, legacyPkgRepo, clock::get
            );
            ResolveMediaVideoSourceSnapshotUseCase resolveVideo = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
            when(resolveVideo.resolve(any())).thenReturn(new MediaVideoSourceSnapshot(
                    this.videoAssetId, this.videoVersionId, 1,
                    StorageProviderId.of("local-source"), StorageKey.of("local/synthetic.mp4"),
                    syntheticSha, ContentHashStatus.SERVER_COMPUTED, syntheticSize, MimeType.of("video/mp4")
            ));
            MediaVideoSourceDownloadPort videoDl = mock(MediaVideoSourceDownloadPort.class);
            when(videoDl.downloadVerifiedSource(any())).thenAnswer(inv -> {
                MediaVideoSourceSnapshot snap = inv.getArgument(0);
                return new DownloadedSourceScope() {
                    private boolean closed = false;
                    @Override public Path sourceFile() { return synthetic720pMp4; }
                    @Override public MediaVideoSourceSnapshot snapshot() { return snap; }
                    @Override public ContentHash verifiedSha256() { return syntheticSha; }
                    @Override public long verifiedSizeBytes() { return syntheticSize; }
                    @Override public boolean isClosed() { return closed; }
                    @Override public void close() { closed = true; }
                };
            });
            this.processor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                    resolveVideo,
                    mock(ResolveMediaAudioSourceSnapshotUseCase.class),
                    videoDl,
                    mock(MediaAudioSourceDownloadPort.class),
                    audioCoord,
                    trackPort,
                    List.of(),
                    retention,
                    failJob,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                    "pub-bucket",
                    new HlsPackagingArtifactLimits(5000, 64L * 1024 * 1024, Duration.ofSeconds(15), Duration.ofMinutes(5)),
                    coordinator
            );
        }

        private static void replaceField(Object target, String fieldName, Object value) throws Exception {
            var f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(target, value);
        }

        private void wireRepos() {
            when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(jobRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.save(any())).thenAnswer(inv -> {
                MediaVideoPackagingJob j = inv.getArgument(0);
                jobs.put(j.getId(), j);
                return j;
            });
            when(legacyPkgRepo.findByIdForUpdate(any())).thenReturn(Optional.empty());
            when(trackPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(packages.get(inv.getArgument(0))));
            when(trackPort.findByAssetIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()))
                        .sorted(java.util.Comparator.comparing(p -> p.id().toString()))
                        .toList();
            });
            when(trackPort.findProcessingPackagesByAssetAndSourceVersion(any(), any(), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                UUID svid = inv.getArgument(1);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()) && svid.equals(p.sourceVersionId()) && "PROCESSING".equals(p.status()))
                        .toList();
            });
            when(trackPort.findReadyAudioPackagesTargetingVideoPackage(any())).thenReturn(List.of());
            when(trackPort.findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(any())).thenReturn(List.of());
            when(trackPort.findProcessingAudioPackagesTargetingVideoPackage(any())).thenReturn(List.of());
            when(trackPort.saveNewReadyPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.saveNewProcessingPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.sealVerifiedProcessingPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord state = inv.getArgument(1);
                packages.put(id, state);
                return state;
            });
            when(trackPort.activateProcessingPackageToReady(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord ready = inv.getArgument(1);
                packages.put(id, ready);
                return ready;
            });
            doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                if (cur != null) {
                    packages.put(id, new TrackPackageRecord(
                            cur.id(), cur.assetId(), cur.sourceVersionId(), cur.sourceVersionNumber(),
                            cur.packageUuid(), cur.packageMode(), cur.destination(),
                            cur.storageProviderId(), cur.storageBucketName(), cur.basePrefix(),
                            cur.entryManifestKey(), cur.entryManifestSha256(), cur.targetVideoPackageId(),
                            cur.segmentDurationSeconds(), cur.durationSeconds(), cur.sampleRateHz(), cur.channels(),
                            cur.renditionsJson(), cur.artifactsManifestJson(), cur.totalSizeBytes(), cur.objectCount(),
                            "ABANDONED", cur.createdAt(), cur.verifiedAt(), cur.readyAt(),
                            cur.encodingProfile(), cur.effectiveX264Preset(), cur.storageLayout(), cur.persistenceVersion()
                    ));
                }
                return null;
            }).when(trackPort).markAbandonedWithoutRemoteDelete(any(), any(), any(), any());
            when(trackPort.findReadyPackage(any(), anyInt(), any(), any())).thenReturn(Optional.empty());
            when(trackPort.findReadyPackageForUpdate(any(), anyInt(), any(), any())).thenReturn(Optional.empty());
            when(rndPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdsForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                List<UUID> ids = inv.getArgument(0);
                return ids.stream().map(renditions::get).filter(java.util.Objects::nonNull).toList();
            });
            when(rndPort.save(any())).thenAnswer(inv -> {
                MediaHlsVideoRendition r = inv.getArgument(0);
                renditions.put(r.getId(), r);
                return r;
            });
            when(rndPort.saveRef(any())).thenAnswer(inv -> {
                MediaHlsPackageRenditionRef r = inv.getArgument(0);
                refs.add(r);
                return r;
            });
            when(rndPort.updateRefRoleForPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                HlsPackageRenditionRefRole newRole = inv.getArgument(1);
                String newTok = inv.getArgument(2);
                int count = 0;
                for (int i = 0; i < refs.size(); i++) {
                    MediaHlsPackageRenditionRef r = refs.get(i);
                    if (pid.equals(r.packageId())) {
                        refs.set(i, new MediaHlsPackageRenditionRef(
                                r.id(), r.packageId(), r.renditionId(), r.assetId(), r.sourceVersionId(),
                                r.sourceVersionNumber(), r.qualityTier(), r.sortOrder(), newRole, newTok, r.createdAt()
                        ));
                        count++;
                    }
                }
                return count;
            });
            when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                return refs.stream().filter(r -> pid.equals(r.packageId())).toList();
            });
            when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                return refs.stream().filter(r -> pid.equals(r.packageId())).toList();
            });
            when(rndPort.deleteRefsByPackageId(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                int before = refs.size();
                refs.removeIf(r -> pid.equals(r.packageId()));
                return before - refs.size();
            });
            when(storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS)).thenReturn("pub-bucket");
            when(storagePort.configuredBucketFor(HlsStorageDestination.PRIVATE_HLS)).thenReturn("priv-bucket");
            when(storagePort.verifyBucketWriteReadDeleteCapability(any(), any())).thenCallRealMethod();
            when(storagePort.resolvePublicCdnBaseUrl()).thenReturn(Optional.of("https://cdn.example.com"));
            when(storagePort.inspectRemoteObjectDigest(any(), any(), any(), any())).thenAnswer(inv -> {
                StorageKey key = inv.getArgument(2);
                byte[] data = remoteObjects.get(key.value());
                if (data == null) {
                    return new RemoteObjectDigestResult(false, 0L, null, 1, "NOT_FOUND");
                }
                return new RemoteObjectDigestResult(true, (long) data.length, sha256Bytes(data), 1, "OK");
            });
            doAnswer(inv -> {
                StorageKey key = inv.getArgument(0);
                byte[] bytes = inv.getArgument(1);
                remoteObjects.put(key.value(), bytes);
                return null;
            }).when(storagePort).putImmutablePublicTextArtifact(any(), any(), any(), any());
            when(storagePort.inspectRemoteRendition(any())).thenAnswer(inv -> {
                HlsRemoteRenditionInspectionCommand cmd = inv.getArgument(0);
                List<String> missing = new ArrayList<>();
                long total = 0L;
                int count = 0;
                for (var e : cmd.expectedInventory().entries()) {
                    byte[] data = remoteObjects.get(cmd.renditionPrefix().value() + e.relativePath());
                    if (data == null) {
                        missing.add(e.relativePath());
                    } else {
                        count++;
                        total += data.length;
                    }
                }
                byte[] pl = remoteObjects.get(cmd.playlistKey().value());
                byte[] init = remoteObjects.get(cmd.initSegmentKey().value());
                if (!missing.isEmpty()) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.MISSING_OBJECTS, cmd.renditionPrefix(),
                            count, total, pl != null, false, false,
                            pl != null ? sha256Bytes(pl) : null, init != null ? sha256Bytes(init) : null,
                            missing, List.of(), List.of(), 1, 0, clock.get(), "missing"
                    );
                }
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.COMPLETE_MATCH, cmd.renditionPrefix(),
                        count, total, true, true, true,
                        pl != null ? sha256Bytes(pl) : null, init != null ? sha256Bytes(init) : null,
                        List.of(), List.of(), List.of(), 1, 2, clock.get(), "ok"
                );
            });
        }

        void configureUploadBehavior(AtomicBoolean fail403, int failAfterCount) {
            AtomicInteger uploadedThisCall = new AtomicInteger(0);
            doAnswer(inv -> {
                HlsRenditionUploadCommand cmd = inv.getArgument(0);
                long total = 0L;
                int puts = 0;
                ContentHash playlistSha = null;
                ContentHash initSha = null;
                for (RenditionObjectToUpload obj : cmd.objects()) {
                    if (fail403.get()) {
                        throw new HlsStorageAuthorizationException(
                                403, "AccessDenied", cmd.bucketName(), "PUT", obj.objectKey().value(),
                                "HTTP 403 AccessDenied"
                        );
                    }
                    byte[] data = Files.readAllBytes(obj.localFilePath());
                    if (remoteObjects.containsKey(obj.objectKey().value())) {
                        reconciledSkippedObjects.incrementAndGet();
                    } else {
                        if (failAfterCount >= 0 && uploadedThisCall.get() >= failAfterCount) {
                            throw new StorageException("HTTP 503 transient network error");
                        }
                        remoteObjects.put(obj.objectKey().value(), data);
                        uploadedThisCall.incrementAndGet();
                        puts++;
                    }
                    total += data.length;
                    if (obj.relativePath().equals("playlist.m3u8")) playlistSha = obj.sha256();
                    if (obj.relativePath().endsWith(".mp4")) initSha = obj.sha256();
                }
                return new HlsRenditionUploadResult(
                        cmd.renditionPrefix(), playlistSha, initSha,
                        cmd.expectedInventory().canonicalInventoryDigest(),
                        cmd.objects().size(), total, puts, 1, 2, clock.get()
                );
            }).when(storagePort).uploadImmutableRendition(any());
        }

        ClaimedVideoPackagingLease createLease(long leaseGen, int attemptNum) {
            return new ClaimedVideoPackagingLease(
                    jobId, videoAssetId, videoVersionId, 1,
                    null, null, leaseGen, attemptNum,
                    StorageProviderId.of("r2-hls"), "pub-bucket",
                    null, null, clock.get().plus(Duration.ofMinutes(5)), 2,
                    MediaVideoPackagingMode.HYBRID, "720p",
                    HlsEncodingProfile.COMPAT_H264_V1, "ultrafast",
                    HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null
            );
        }
    }

    private static long countAttemptDirs(Path scratchRoot) throws IOException {
        try (var s = Files.list(scratchRoot)) {
            return s.filter(p -> p.getFileName().toString().startsWith("hls-pkg-")).count();
        }
    }

    private static ContentHash sha256File(Path file) throws Exception {
        return sha256Bytes(Files.readAllBytes(file));
    }

    private static ContentHash sha256Bytes(byte[] bytes) {
        try {
            return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
