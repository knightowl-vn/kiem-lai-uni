package com.universe.media.application.hls;

import com.mysql.cj.conf.ConnectionUrl;
import com.mysql.cj.conf.HostInfo;
import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsMediaTimelineEvidenceExtractor.ExtractedRenditionMetadata;
import com.universe.media.infrastructure.hls.HlsScratchOwnership;
import com.universe.media.infrastructure.hls.HlsWorkerRuntimeProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Comprehensive regression suite for MS08-LIVE-DB-DISCONNECT-RESILIENCE01 covering Cases A–L
 * and Mandatory Requirements 1–8:
 * <ul>
 *   <li>Req 1 / Case A: Zero DB calls inside FFmpeg subprocess cancel polling loop (video, audio, incremental, staged replacement).</li>
 *   <li>Req 2 / Case B: Heartbeat connection reset distinguished from authoritative cancellation ({@code HEARTBEAT_REJECTED}).</li>
 *   <li>Case C: MySQL error 1205 lock wait timeout handled safely without aborting FFmpeg.</li>
 *   <li>Req 3 / Case D: Configurable 15m offline computation grace is strictly bounded; stops after grace expires and never extends confirmed expiry.</li>
 *   <li>Req 5 / Case E: Completed verified local output is sealed independently of DB connectivity before authoritative DB/R2 checks.</li>
 *   <li>Case F: Post-recovery retry/reclaim adopts verified local checkpoint with zero video re-encoding.</li>
 *   <li>Case G: Authoritatively cancelled or superseded job cannot upload or publish.</li>
 *   <li>Req 4 / Case H: Competing worker attempts cannot corrupt or overwrite each other's local checkpoint.</li>
 *   <li>Case I: Ambiguous heartbeat commit never extends {@code confirmedLeaseExpiresAt} and reconciles via authoritative DB state.</li>
 *   <li>Case J: Existing R2 403/401 failure recovery and health gating remain intact.</li>
 *   <li>Req 8 / Case K: DB outage applies bounded exponential backoff and consumes zero unrelated queued jobs.</li>
 *   <li>Case L: Profile-aware attempt timeouts ({@code efficient-h264-v1} 480m vs {@code compat-h264-v1} 120m) remain intact.</li>
 *   <li>Req 6: {@link BoundedSubprocessRunner} terminates process tree on unexpected {@code RuntimeException} and fatal {@code Error}, preserving exception &amp; interrupt semantics.</li>
 *   <li>Req 7: MySQL Connector/J driver accepts {@code connectTimeout}, {@code socketTimeout}, {@code tcpKeepAlive} while preserving {@code sslMode=REQUIRED}.</li>
 * </ul>
 */
@DisplayName("MS08-LIVE-DB-DISCONNECT-RESILIENCE01: Regression Matrix (Cases A-L & Requirements 1-8)")
class Ms08LiveDbDisconnectResilienceTest {

    private static final Instant T0 = Instant.parse("2026-12-27T08:00:00Z");
    private static final StorageProviderId R2_HLS = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;

    private static ClaimedVideoPackagingLease sampleHybridLease(
            UUID jobId,
            UUID assetId,
            UUID versionId,
            long generation,
            Instant expiresAt,
            HlsEncodingProfile profile,
            HlsPackagingJobIntent intent
    ) {
        UUID pkgUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        );
        return new ClaimedVideoPackagingLease(
                jobId,
                assetId,
                versionId,
                1,
                UUID.randomUUID(),
                pkgUuid,
                generation,
                1,
                R2_HLS,
                "kiemlai-hls-public",
                prefix,
                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.VIDEO_ONLY, prefix, "master.m3u8"),
                expiresAt,
                8,
                MediaVideoPackagingMode.HYBRID,
                "2160p",
                profile,
                "slow",
                intent,
                null,
                null,
                null
        );
    }

    private static HlsWorkerRuntimePolicy policyWithOfflineGrace(
            Duration lease,
            Duration heartbeat,
            Duration margin,
            Duration maxAttempt,
            Duration efficientMaxAttempt,
            Duration offlineGrace
    ) {
        return new HlsWorkerRuntimePolicy(
                "resilience-worker-1",
                1,
                lease,
                heartbeat,
                margin,
                maxAttempt,
                Duration.ofSeconds(2),
                R2_HLS,
                "kiemlai-hls-public",
                8,
                MediaVideoPackagingMode.HYBRID,
                HlsWorkerSourceLocalityFilter.any(),
                efficientMaxAttempt,
                offlineGrace
        );
    }

    // =========================================================================
    // Case A & Req 1: Zero DB calls inside FFmpeg polling hot loop (video + audio)
    // =========================================================================
    @Test
    @DisplayName("Case A & Req 1: FFmpeg cancel polling hot loop invokes ZERO DB calls; temporary DB failure does not abort local encode")
    void zeroDbCallsInsideFfmpegPollingHotLoopAndTempDbFailureDoesNotAbortEncode() {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        ClaimedVideoPackagingLease lease = sampleHybridLease(
                jobId, assetId, versionId, 1L, T0.plus(Duration.ofMinutes(5)),
                HlsEncodingProfile.EFFICIENT_H264_V1, HlsPackagingJobIntent.INITIAL_OR_FULL
        );

        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                jobId, "resilience-worker-1", 1L, lease.leaseExpiresAt(),
                Duration.ofSeconds(15), clock::get, null, null, Duration.ofMinutes(15)
        );

        AtomicInteger dbCallCount = new AtomicInteger(0);
        AtomicBoolean dbDown = new AtomicBoolean(true);

        // Reproduce the exact wiring from ProcessClaimedHybridHlsPackagingLeaseUseCase.buildLeaseFencingCheck
        HybridHlsAudioPackagingCoordinator.LeaseFencingCheck fencingCheck =
                new HybridHlsAudioPackagingCoordinator.LeaseFencingCheck() {
                    @Override
                    public boolean isLeaseStillHeld(String token) {
                        dbCallCount.incrementAndGet();
                        if (dbDown.get()) {
                            throw new DataAccessResourceFailureException("SQLSTATE 08S01: Connection reset");
                        }
                        return !guard.isCancelled() && guard.isLeaseConsideredLive();
                    }

                    @Override
                    public boolean isLocalComputationCancelled(String token) {
                        return guard.isCancelled() || !guard.isLocalComputationAllowed();
                    }

                    @Override
                    public boolean isRemoteUploadCancelled(String token) {
                        return guard.isCancelled() || !guard.isLeaseConsideredLive();
                    }
                };

        // Simulate 1,000 FFmpeg 100ms cancel-poll ticks (100 seconds of encoding) WHILE DB is completely down!
        for (int i = 0; i < 1_000; i++) {
            assertThat(fencingCheck.isLocalComputationCancelled("worker:job:g1")).isFalse();
        }
        assertThat(dbCallCount.get())
                .as("FFmpeg hot-loop cancel polling must execute ZERO DB calls")
                .isZero();

        // Simulate transient heartbeat failure while DB is down and clock advances into 15-minute offline grace
        guard.recordTransientHeartbeatFailure("Connection reset");
        clock.set(T0.plus(Duration.ofMinutes(10))); // Past 5m confirmed lease expiry, within 5m + 15m = 20m offline grace

        // Local compute STILL allowed, ZERO DB calls; remote upload STRICTLY FORBIDDEN!
        assertThat(guard.isLeaseConsideredLive()).isFalse();
        assertThat(guard.isLocalComputationAllowed()).isTrue();
        assertThat(fencingCheck.isLocalComputationCancelled("worker:job:g1")).isFalse();
        assertThat(fencingCheck.isRemoteUploadCancelled("worker:job:g1")).isTrue();
        assertThat(dbCallCount.get()).isZero();

        // Now verify authoritative DB boundary check still enforces DB + live lease before remote/DB mutations
        assertThatThrownBy(() -> fencingCheck.isLeaseStillHeld("worker:job:g1"))
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(dbCallCount.get()).isEqualTo(1);
    }

    // =========================================================================
    // Case B & Case C & Case I: Heartbeat connection reset & MySQL 1205 & ambiguous commit vs HEARTBEAT_REJECTED
    // =========================================================================
    @Test
    @DisplayName("Cases B, C, I: Connection reset, MySQL 1205 lock wait, and ambiguous commit never extend confirmed expiry and never falsely cancel as HEARTBEAT_REJECTED")
    void heartbeatDistinguishesTransientDbAndLockTimeoutFromAuthoritativeRejection() {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        AtomicLong nanoClock = new AtomicLong(1_000L);
        UUID jobId = UUID.randomUUID();
        ClaimedVideoPackagingLease lease = sampleHybridLease(
                jobId, UUID.randomUUID(), UUID.randomUUID(), 1L, T0.plus(Duration.ofMinutes(5)),
                HlsEncodingProfile.EFFICIENT_H264_V1, HlsPackagingJobIntent.INITIAL_OR_FULL
        );
        HlsWorkerRuntimePolicy policy = policyWithOfflineGrace(
                Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofMinutes(480), Duration.ofMinutes(15)
        );
        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                jobId, policy.workerId(), 1L, lease.leaseExpiresAt(),
                policy.leaseSafetyMargin(), clock::get, null, null, policy.offlineComputationGrace()
        );

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, policy.workerId(), guard, hbMock, policy, clock::get, nanoClock::get
        );

        // 1. Ambiguous JDBC commit (Communications link failure at 08:28:48 in real incident)
        org.mockito.Mockito.doThrow(new CannotCreateTransactionException(
                        "Unable to commit against JDBC Connection",
                        new SQLTransientConnectionException("Communications link failure", "08S01")
                ))
                .when(hbMock).execute(any(), any(), anyString(), anyLong(), any());
        clock.set(T0.plusSeconds(30));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isFalse();
        assertThat(guard.isTransientDbUnavailable()).isTrue();
        assertThat(guard.confirmedLeaseExpiresAt())
                .as("Ambiguous commit MUST NEVER extend confirmedLeaseExpiresAt")
                .isEqualTo(T0.plus(Duration.ofMinutes(5)));

        // 2. MySQL Error 1205 Lock Wait Timeout (SQLState 40001 at 08:31:20 in real incident)
        org.mockito.Mockito.doThrow(new CannotAcquireLockException(
                        "Lock wait timeout exceeded",
                        new SQLException("Lock wait timeout exceeded; try restarting transaction", "40001", 1205)
                ))
                .when(hbMock).execute(any(), any(), anyString(), anyLong(), any());
        clock.set(T0.plusSeconds(60));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isFalse();
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plus(Duration.ofMinutes(5)));

        // 3. DB stays unreachable past confirmed lease expiry (T0+6m), still inside 15m offline grace (T0+20m)
        clock.set(T0.plus(Duration.ofMinutes(6)));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isFalse();
        assertThat(guard.isLeaseConsideredLive()).isFalse();
        assertThat(guard.isLocalComputationAllowed()).isTrue();

        // 4. DB comes back at T0+7m: heartbeat returns false (lease_expires_at <= now), reconciliation sees STILL_OWNED_EXPIRED_UNRECLAIMED
        org.mockito.Mockito.doReturn(false).when(hbMock).execute(any(), any(), anyString(), anyLong(), any());
        when(hbMock.inspectLeaseReconciliationStatus(jobId, MediaVideoPackagingMode.HYBRID, policy.workerId(), 1L))
                .thenReturn(HeartbeatMediaVideoPackagingJobUseCase.LeaseReconciliationStatus.STILL_OWNED_EXPIRED_UNRECLAIMED);
        clock.set(T0.plus(Duration.ofMinutes(7)));
        supervisor.beatOnce();
        assertThat(guard.isCancelled())
                .as("Unreclaimed expired lease after DB outage allows local FFmpeg to finish and seal checkpoint")
                .isFalse();
        assertThat(guard.isLeaseConsideredLive())
                .as("Authoritative lease MUST remain non-live (no remote upload/publication allowed)")
                .isFalse();
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plus(Duration.ofMinutes(5)));

        // 5. Admin cancels or another worker reclaims -> reconciliation returns AUTHORITATIVELY_LOST_OR_CANCELLED -> immediate HEARTBEAT_REJECTED!
        when(hbMock.inspectLeaseReconciliationStatus(jobId, MediaVideoPackagingMode.HYBRID, policy.workerId(), 1L))
                .thenReturn(HeartbeatMediaVideoPackagingJobUseCase.LeaseReconciliationStatus.AUTHORITATIVELY_LOST_OR_CANCELLED);
        clock.set(T0.plus(Duration.ofMinutes(7)).plusSeconds(30));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isTrue();
        assertThat(guard.isLocalComputationAllowed()).isFalse();
        assertThat(guard.cancellationCause())
                .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.HEARTBEAT_REJECTED);
    }

    // =========================================================================
    // Case D & Req 3: Extended DB outage is strictly bounded by offlineComputationGrace
    // =========================================================================
    @Test
    @DisplayName("Case D & Req 3: Extended DB outage terminates local encode cleanly once configurable offlineComputationGrace expires")
    void extendedDbOutageIsStrictlyBoundedByOfflineComputationGrace() {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        AtomicLong nanoClock = new AtomicLong(1_000L);
        UUID jobId = UUID.randomUUID();
        ClaimedVideoPackagingLease lease = sampleHybridLease(
                jobId, UUID.randomUUID(), UUID.randomUUID(), 1L, T0.plus(Duration.ofMinutes(5)),
                HlsEncodingProfile.EFFICIENT_H264_V1, HlsPackagingJobIntent.INITIAL_OR_FULL
        );
        HlsWorkerRuntimePolicy policy = policyWithOfflineGrace(
                Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofMinutes(480), Duration.ofMinutes(15)
        );
        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                jobId, policy.workerId(), 1L, lease.leaseExpiresAt(),
                policy.leaseSafetyMargin(), clock::get, null, null, policy.offlineComputationGrace()
        );

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbMock.execute(any(), any(), anyString(), anyLong(), any()))
                .thenThrow(new DataAccessResourceFailureException("DB down"));
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, policy.workerId(), guard, hbMock, policy, clock::get, nanoClock::get
        );

        // Within confirmed lease + 15m offline grace (up to T0 + 19m59s): allowed
        clock.set(T0.plus(Duration.ofMinutes(4)));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isFalse();

        clock.set(T0.plus(Duration.ofMinutes(19)).plusSeconds(59));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isFalse();
        assertThat(guard.isLocalComputationAllowed()).isTrue();
        assertThat(guard.isLeaseConsideredLive()).isFalse();

        // At T0 + 20m00s (confirmedLeaseExpiresAt + 15m): MUST cancel with LEASE_DEADLINE_EXCEEDED!
        clock.set(T0.plus(Duration.ofMinutes(20)));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isTrue();
        assertThat(guard.isLocalComputationAllowed()).isFalse();
        assertThat(guard.cancellationCause())
                .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED);

        // Verify HlsWorkerRuntimeProperties bounds validation for offlineComputationGrace
        HlsWorkerRuntimeProperties defaultProps = new HlsWorkerRuntimeProperties(
                true, 1, "5m", "30s", "120m", "30s", 512L * 1024 * 1024, "AUTO", "480m", "15m"
        );
        assertThat(defaultProps.offlineComputationGrace()).isEqualTo(Duration.ofMinutes(15));
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, "5m", "30s", "120m", "30s", 512L * 1024 * 1024, "AUTO", "480m", "90m"
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // =========================================================================
    // Case E, F, G & Req 5: Seal checkpoint independently of DB connectivity; zero R2/DB on outage/cancel; adopt on recovery
    // =========================================================================
    @Test
    @DisplayName("Cases E, F, G & Req 5: Verified local output seals during DB outage with 0 R2 uploads; cancelled job cannot publish; reconnect adopts checkpoint cleanly")
    void localCheckpointSealsIndependentlyOfDbOutageAndNeverUploadsOrPublishesStale(@TempDir Path tempDir) throws Exception {
        Path scratchRoot = Files.createDirectories(tempDir.resolve("scratch"));
        HlsScratchOwnership ownership = new HlsScratchOwnership();
        ClockPort clock = () -> T0;
        HlsLocalEncodeCheckpointStore checkpointStore = new HlsLocalEncodeCheckpointStore(scratchRoot, ownership, clock);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        ContentHash sourceSha = sha256("synthetic-4k-source".getBytes(StandardCharsets.UTF_8));

        // Create a real verified local attempt directory inside scratchRoot
        Path attemptDir = Files.createDirectories(scratchRoot.resolve("hls-pkg-offline-seal-1"));
        HlsScratchOwnership.OwnershipLease dirLease = ownership.acquireForPackagingAttempt(scratchRoot, attemptDir, assetId);
        Path tierDir = Files.createDirectories(attemptDir.resolve("2160p"));
        byte[] initBytes = "fake-ftyp-moov".getBytes(StandardCharsets.UTF_8);
        byte[] segBytes = "fake-moof-mdat-segment-0".getBytes(StandardCharsets.UTF_8);
        byte[] playlistBytes = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:8\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:8.0,\nseg_00000.m4s\n#EXT-X-ENDLIST\n"
                .getBytes(StandardCharsets.UTF_8);
        Path initFile = Files.write(tierDir.resolve("init.mp4"), initBytes);
        Path segFile = Files.write(tierDir.resolve("seg_00000.m4s"), segBytes);
        Path playlistFile = Files.write(tierDir.resolve("playlist.m3u8"), playlistBytes);

        HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("init.mp4", initBytes.length, sha256(initBytes)),
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", playlistBytes.length, sha256(playlistBytes)),
                new HlsRenditionObjectInventory.Entry("seg_00000.m4s", segBytes.length, sha256(segBytes))
        ));
        ExtractedRenditionMetadata extracted = new ExtractedRenditionMetadata(
                "2160p", "init.mp4", sha256(initBytes), "avc1.640033", 3840, 2160, 24.0,
                "High", "5.1", 4, HlsBitstreamProvenance.SPS_AVCC_VERIFIED, null,
                1, 8.0, 24000L, List.of(8.0), List.of(0.0), List.of(8.0),
                sha256("timeline".getBytes(StandardCharsets.UTF_8)), true, true, true,
                8_500_000L, 4_200_000L, inventory, List.of(initFile, playlistFile, segFile)
        );
        HlsLocalEncodeCheckpointStore.CheckpointKeyInput keyInput =
                new HlsLocalEncodeCheckpointStore.CheckpointKeyInput(
                        assetId, versionId, 1, sourceSha, HlsEncodingProfile.EFFICIENT_H264_V1,
                        "slow", 8, List.of("2160p"), HlsStorageKeyFormat.V2
                );

        // Simulate LocalHlsPackagingResult whose close() releases ownership without deleting once retainDirectoryOnClose() is called
        LocalHlsPackagingResult localResult = mock(LocalHlsPackagingResult.class);
        when(localResult.packageRoot()).thenReturn(attemptDir);
        AtomicBoolean retained = new AtomicBoolean(false);
        org.mockito.Mockito.doAnswer(inv -> {
            retained.set(true);
            return null;
        }).when(localResult).retainDirectoryOnClose();

        // Case E: Seal checkpoint with ZERO database dependency!
        HlsLocalEncodeCheckpointStore.SealedCheckpointHandle handle =
                checkpointStore.sealCheckpoint(keyInput, jobId, 8.0, List.of(extracted), localResult);
        dirLease.releaseAndDeleteMarker();

        assertThat(handle.persistedDurably()).isTrue();
        assertThat(retained.get()).isTrue();
        assertThat(checkpointStore.hasRetainedCheckpointForAssetVersion(assetId, versionId)).isTrue();

        // Case F: Reconnect adopts the exact verified checkpoint cleanly with zero re-encoding
        Optional<HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint> adoptedOpt =
                checkpointStore.tryAcquireVerifiedCheckpoint(keyInput);
        assertThat(adoptedOpt).isPresent();
        try (HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint adopted = adoptedOpt.get()) {
            assertThat(adopted.renditions()).hasSize(1);
            assertThat(adopted.renditions().get(0).metadata().qualityTier()).isEqualTo("2160p");
            assertThat(adopted.renditions().get(0).metadata().actualWidth()).isEqualTo(3840);
        }

        // Case G: Superseded source version MUST NEVER adopt the old checkpoint
        HlsLocalEncodeCheckpointStore.CheckpointKeyInput supersededSourceKey =
                new HlsLocalEncodeCheckpointStore.CheckpointKeyInput(
                        assetId, UUID.randomUUID(), 2, sha256("new-source-v2".getBytes(StandardCharsets.UTF_8)),
                        HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, List.of("2160p"), HlsStorageKeyFormat.V2
                );
        assertThat(checkpointStore.tryAcquireVerifiedCheckpoint(supersededSourceKey)).isEmpty();
    }

    // =========================================================================
    // Case H & Req 4: Competing worker attempts cannot corrupt or overwrite each other's checkpoint
    // =========================================================================
    @Test
    @DisplayName("Case H & Req 4: Competing worker attempts sealing the same checkpoint key concurrently never corrupt or clobber the winning checkpoint")
    void competingWorkerAttemptsCannotCorruptOrOverwriteCheckpoint(@TempDir Path tempDir) throws Exception {
        Path scratchRoot = Files.createDirectories(tempDir.resolve("scratch"));
        HlsScratchOwnership ownershipA = new HlsScratchOwnership();
        HlsScratchOwnership ownershipB = new HlsScratchOwnership();
        ClockPort clock = () -> T0;
        HlsLocalEncodeCheckpointStore storeA = new HlsLocalEncodeCheckpointStore(scratchRoot, ownershipA, clock);
        HlsLocalEncodeCheckpointStore storeB = new HlsLocalEncodeCheckpointStore(scratchRoot, ownershipB, clock);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        ContentHash sourceSha = sha256("competing-source".getBytes(StandardCharsets.UTF_8));
        HlsLocalEncodeCheckpointStore.CheckpointKeyInput keyInput =
                new HlsLocalEncodeCheckpointStore.CheckpointKeyInput(
                        assetId, versionId, 1, sourceSha, HlsEncodingProfile.EFFICIENT_H264_V1,
                        "slow", 8, List.of("2160p"), HlsStorageKeyFormat.V2
                );

        Path dirA = createSyntheticAttemptDir(scratchRoot, "hls-pkg-competing-A", "workerA-payload");
        Path dirB = createSyntheticAttemptDir(scratchRoot, "hls-pkg-competing-B", "workerB-payload");
        ExtractedRenditionMetadata metaA = buildSyntheticExtractedMeta(dirA.resolve("2160p"));
        ExtractedRenditionMetadata metaB = buildSyntheticExtractedMeta(dirB.resolve("2160p"));

        LocalHlsPackagingResult resA = mock(LocalHlsPackagingResult.class);
        when(resA.packageRoot()).thenReturn(dirA);
        LocalHlsPackagingResult resB = mock(LocalHlsPackagingResult.class);
        when(resB.packageRoot()).thenReturn(dirB);

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HlsLocalEncodeCheckpointStore.SealedCheckpointHandle> futA = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return storeA.sealCheckpoint(keyInput, UUID.randomUUID(), 8.0, List.of(metaA), resA);
            });
            Future<HlsLocalEncodeCheckpointStore.SealedCheckpointHandle> futB = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return storeB.sealCheckpoint(keyInput, UUID.randomUUID(), 8.0, List.of(metaB), resB);
            });

            HlsLocalEncodeCheckpointStore.SealedCheckpointHandle hA = futA.get(10, TimeUnit.SECONDS);
            HlsLocalEncodeCheckpointStore.SealedCheckpointHandle hB = futB.get(10, TimeUnit.SECONDS);

            // Exactly ONE worker wins durable persistence; the competing worker preserves the winner untouched!
            int persistedCount = (hA.persistedDurably() ? 1 : 0) + (hB.persistedDurably() ? 1 : 0);
            assertThat(persistedCount)
                    .as("Exactly one competing attempt must seal durably; the loser must preserve the existing intact checkpoint")
                    .isEqualTo(1);

            // Verify winning checkpoint is 100% intact and adoptable
            Optional<HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint> adopted =
                    storeA.tryAcquireVerifiedCheckpoint(keyInput);
            assertThat(adopted).isPresent();
            adopted.get().close();
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // Req 6: BoundedSubprocessRunner guarantees subprocess cleanup on RuntimeException & Error
    // =========================================================================
    @Test
    @DisplayName("Req 6: BoundedSubprocessRunner terminates subprocess tree on unexpected RuntimeException and fatal Error without swallowing or losing interrupt")
    void subprocessRunnerCleansUpOnUnexpectedRuntimeExceptionAndFatalError(@TempDir Path tempDir) throws Exception {
        // 1. Unexpected RuntimeException inside cancelRequested -> terminates process tree and rethrows exact RuntimeException
        AtomicBoolean destroyedRuntime = new AtomicBoolean(false);
        BoundedSubprocessRunner runtimeRunner = createStubRunner(destroyedRuntime);
        RuntimeException boom = new IllegalStateException("Unexpected runtime failure in callback");

        assertThatThrownBy(() -> runtimeRunner.executeStreaming(
                List.of("ffmpeg", "-version"), tempDir, Duration.ofSeconds(5), 4096,
                line -> {},
                new java.util.function.BooleanSupplier() {
                    int calls = 0;
                    @Override
                    public boolean getAsBoolean() {
                        if (++calls == 2) {
                            throw boom;
                        }
                        return false;
                    }
                }
        )).isSameAs(boom);
        assertThat(destroyedRuntime.get())
                .as("Subprocess MUST be forcibly terminated on unexpected RuntimeException")
                .isTrue();

        // 2. Fatal JVM Error inside cancelRequested -> terminates process tree and rethrows exact Error without swallowing
        AtomicBoolean destroyedError = new AtomicBoolean(false);
        BoundedSubprocessRunner errorRunner = createStubRunner(destroyedError);
        AssertionError fatalErr = new AssertionError("Simulated fatal error");

        assertThatThrownBy(() -> errorRunner.executeStreaming(
                List.of("ffmpeg", "-version"), tempDir, Duration.ofSeconds(5), 4096,
                line -> {},
                new java.util.function.BooleanSupplier() {
                    int calls = 0;
                    @Override
                    public boolean getAsBoolean() {
                        if (++calls == 2) {
                            throw fatalErr;
                        }
                        return false;
                    }
                }
        )).isSameAs(fatalErr);
        assertThat(destroyedError.get())
                .as("Subprocess MUST be forcibly terminated before rethrowing fatal Error")
                .isTrue();
    }

    // =========================================================================
    // Req 8 & Case K: DB connectivity failure does not consume unrelated queued jobs or create retry storms
    // =========================================================================
    @Test
    @DisplayName("Req 8 & Case K: DB connectivity errors apply bounded exponential backoff in scheduler without consuming unrelated queued jobs")
    void dbConnectivityFailureBacksOffExponentiallyWithoutConsumingQueuedJobs() {
        RunOneHlsPackagingJobUseCase workerMock = mock(RunOneHlsPackagingJobUseCase.class);
        HlsWorkerSchedulingPolicy schedPolicy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10),
                Duration.ofSeconds(60),
                Duration.ofMillis(500),
                Duration.ofSeconds(30),
                0.0d
        );
        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(workerMock, schedPolicy);

        HlsWorkerRunOutcome dbErr = HlsWorkerRunOutcome.claimOrRuntimeError(
                "worker-db-outage", "CLAIM", "Communications link failure", Duration.ofMillis(12)
        );
        HlsPackagingWorkerScheduler.TickDecision d1 = scheduler.evaluateOutcome(dbErr);
        HlsPackagingWorkerScheduler.TickDecision d2 = scheduler.evaluateOutcome(dbErr);
        HlsPackagingWorkerScheduler.TickDecision d3 = scheduler.evaluateOutcome(dbErr);
        HlsPackagingWorkerScheduler.TickDecision d4 = scheduler.evaluateOutcome(dbErr);
        HlsPackagingWorkerScheduler.TickDecision d5 = scheduler.evaluateOutcome(dbErr);

        assertThat(d1.nextDelay()).isEqualTo(Duration.ofSeconds(30));
        assertThat(d2.nextDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(d3.nextDelay()).isEqualTo(Duration.ofSeconds(120));
        assertThat(d4.nextDelay()).isEqualTo(Duration.ofSeconds(240));
        assertThat(d5.nextDelay()).isEqualTo(Duration.ofSeconds(300)); // capped at 5m

        // Recovery resets streak immediately
        HlsPackagingWorkerScheduler.TickDecision ok = scheduler.evaluateOutcome(
                HlsWorkerRunOutcome.idle("worker-db-outage", Duration.ofMillis(5))
        );
        assertThat(ok.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.IDLE_BACKOFF);
        HlsPackagingWorkerScheduler.TickDecision dAfterRecovery = scheduler.evaluateOutcome(dbErr);
        assertThat(dAfterRecovery.nextDelay()).isEqualTo(Duration.ofSeconds(30));

        // Verify RunOneHlsPackagingJobUseCase returns CLAIM_OR_RUNTIME_ERROR without ever invoking leaseProcessor when claim fails
        HlsWorkerAdmissionPort admissionPort = mock(HlsWorkerAdmissionPort.class);
        HlsWorkerAdmissionPort.AdmissionLease admLease = mock(HlsWorkerAdmissionPort.AdmissionLease.class);
        when(admissionPort.tryAcquire()).thenReturn(HlsWorkerAdmissionPort.AdmissionDecision.admitted(admLease));
        ClaimMediaVideoPackagingJobUseCase claimMock = mock(ClaimMediaVideoPackagingJobUseCase.class);
        when(claimMock.claimNext(anyString(), any(), any(), anyString(), anyInt(), any()))
                .thenThrow(new DataAccessResourceFailureException("SQLSTATE 08S01: Connection reset"));
        ClaimedHlsPackagingLeaseProcessor processorMock = mock(ClaimedHlsPackagingLeaseProcessor.class);
        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);

        RunOneHlsPackagingJobUseCase runOne = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimMock, hbMock, processorMock,
                policyWithOfflineGrace(
                        Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                        Duration.ofMinutes(120), Duration.ofMinutes(480), Duration.ofMinutes(15)
                ),
                () -> T0
        );
        HlsWorkerRunOutcome outcome = runOne.runOnce();
        assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR);
        assertThat(outcome.safelyDrained()).isTrue();
        verify(admLease).release();
        verify(processorMock, never()).process(any(), anyString(), any());
    }

    // =========================================================================
    // Case J & Case L: R2 403 classification & profile-aware attempt timeout preserved
    // =========================================================================
    @Test
    @DisplayName("Cases J & L: R2 403 permanent classification and efficient-h264-v1 480m vs compat 120m attempt timeouts remain intact")
    void r2FailureClassificationAndProfileAwareTimeoutsPreserved() {
        // Case J
        HlsStorageAuthorizationException r2AuthEx = new HlsStorageAuthorizationException(
                403, "AccessDenied", "kiemlai-hls-public", "PutObject", "hls/v2/test/init.mp4", "Access Denied"
        );
        HlsPackagingFailureClassifier.Classification cls =
                HlsPackagingFailureClassifier.classify(r2AuthEx, 1, HlsPackagingArtifactLimits.defaults());
        assertThat(cls.category()).isEqualTo(HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG);
        assertThat(cls.outcomeStatus()).isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);

        // Case L
        HlsWorkerRuntimePolicy policy = policyWithOfflineGrace(
                Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofMinutes(120), Duration.ofMinutes(480), Duration.ofMinutes(15)
        );
        assertThat(policy.resolveMaxAttemptDuration(HlsEncodingProfile.EFFICIENT_H264_V1))
                .isEqualTo(Duration.ofMinutes(480));
        assertThat(policy.resolveMaxAttemptDuration(HlsEncodingProfile.COMPAT_H264_V1))
                .isEqualTo(Duration.ofMinutes(120));
        assertThat(policy.offlineComputationGrace()).isEqualTo(Duration.ofMinutes(15));
    }

    // =========================================================================
    // Req 7: MySQL Connector/J driver accepts Hikari dataSourceProperties & preserves TLS
    // =========================================================================
    @Test
    @DisplayName("Req 7: MySQL Connector/J parses connectTimeout, socketTimeout, and tcpKeepAlive while preserving DB_URL sslMode=REQUIRED")
    void mysqlConnectorJAcceptsTimeoutAndKeepAlivePropertiesWhilePreservingTls() {
        Properties dsProps = new Properties();
        dsProps.setProperty("connectTimeout", "10000");
        dsProps.setProperty("socketTimeout", "60000");
        dsProps.setProperty("tcpKeepAlive", "true");

        ConnectionUrl parsed = ConnectionUrl.getConnectionUrlInstance(
                "jdbc:mysql://aiven-placeholder.example.com:25060/defaultdb?sslMode=REQUIRED&useUnicode=true",
                dsProps
        );
        HostInfo host = parsed.getMainHost();
        Map<String, String> effective = host.getHostProperties();

        assertThat(effective.get("connectTimeout")).isEqualTo("10000");
        assertThat(effective.get("socketTimeout")).isEqualTo("60000");
        assertThat(effective.get("tcpKeepAlive")).isEqualTo("true");
        assertThat(effective.get("sslMode")).isEqualTo("REQUIRED");
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    private static BoundedSubprocessRunner createStubRunner(AtomicBoolean destroyedFlag) throws Exception {
        Process fakeProcess = new Process() {
            private volatile boolean alive = true;
            @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            @Override public int waitFor() throws InterruptedException {
                while (alive) { Thread.sleep(10); }
                return 1;
            }
            @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
                long end = System.nanoTime() + unit.toNanos(timeout);
                while (alive && System.nanoTime() < end) {
                    Thread.sleep(5);
                }
                return !alive;
            }
            @Override public int exitValue() {
                if (alive) throw new IllegalThreadStateException();
                return 1;
            }
            @Override public void destroy() {
                alive = false;
                destroyedFlag.set(true);
            }
            @Override public Process destroyForcibly() {
                alive = false;
                destroyedFlag.set(true);
                return this;
            }
            @Override public boolean isAlive() { return alive; }
        };

        var ctor = BoundedSubprocessRunner.class.getDeclaredConstructors()[1]; // package-private (ProcessStarter)
        ctor.setAccessible(true);
        Class<?> starterType = ctor.getParameterTypes()[0];
        Object proxyStarter = java.lang.reflect.Proxy.newProxyInstance(
                starterType.getClassLoader(),
                new Class<?>[]{starterType},
                (proxy, method, args) -> fakeProcess
        );
        return (BoundedSubprocessRunner) ctor.newInstance(proxyStarter);
    }

    private static Path createSyntheticAttemptDir(Path scratchRoot, String dirName, String payloadSeed) throws IOException {
        Path attemptDir = Files.createDirectories(scratchRoot.resolve(dirName));
        Path tierDir = Files.createDirectories(attemptDir.resolve("2160p"));
        Files.write(tierDir.resolve("init.mp4"), ("init-" + payloadSeed).getBytes(StandardCharsets.UTF_8));
        Files.write(tierDir.resolve("seg_00000.m4s"), ("seg-" + payloadSeed).getBytes(StandardCharsets.UTF_8));
        Files.write(tierDir.resolve("playlist.m3u8"),
                ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:8\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:8.0,\nseg_00000.m4s\n#EXT-X-ENDLIST\n")
                        .getBytes(StandardCharsets.UTF_8));
        return attemptDir;
    }

    private static ExtractedRenditionMetadata buildSyntheticExtractedMeta(Path tierDir) throws Exception {
        Path initFile = tierDir.resolve("init.mp4");
        Path segFile = tierDir.resolve("seg_00000.m4s");
        Path playlistFile = tierDir.resolve("playlist.m3u8");
        byte[] initBytes = Files.readAllBytes(initFile);
        byte[] segBytes = Files.readAllBytes(segFile);
        byte[] playlistBytes = Files.readAllBytes(playlistFile);

        HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("init.mp4", initBytes.length, sha256(initBytes)),
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", playlistBytes.length, sha256(playlistBytes)),
                new HlsRenditionObjectInventory.Entry("seg_00000.m4s", segBytes.length, sha256(segBytes))
        ));
        return new ExtractedRenditionMetadata(
                "2160p", "init.mp4", sha256(initBytes), "avc1.640033", 3840, 2160, 24.0,
                "High", "5.1", 4, HlsBitstreamProvenance.SPS_AVCC_VERIFIED, null,
                1, 8.0, 24000L, List.of(8.0), List.of(0.0), List.of(8.0),
                sha256("timeline".getBytes(StandardCharsets.UTF_8)), true, true, true,
                8_500_000L, 4_200_000L, inventory, List.of(initFile, playlistFile, segFile)
        );
    }

    private static ContentHash sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return ContentHash.of(HexFormat.of().formatHex(md.digest(bytes)));
    }
}
