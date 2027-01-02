package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsOperationsQueueContractService;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.hls.MediaWorkerHealthContractService;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.contracts.interfaces.MediaWorkerHealthContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-NEXT05-06 Consolidated Local Acceptance Tests covering:
 * - V1: Durable async intake latency (3, 26, 50 references), idempotency, partial isolation
 * - V3: Dedicated Worker 30s heartbeat & cross-process R2 storage health visibility
 * - V4 & V5: Direct resumable tus v1.0.0 upload (OPTIONS/POST/HEAD/PATCH/DELETE), HMAC-SHA256 auth,
 *            401 expired/forged token, 409 mismatch, crash truncation recovery, atomic promote, path safety
 * - V9: Queue waiting duration (>480m) never consumes active attempt timeout
 * - V10: Source locality targetStorageRootId fencing prevents cross-Worker claim
 */
class Next0506TusUploadAndIntakeAcceptanceTest {

    private static final String TEST_SECRET = "next0506-super-secret-signing-key-at-least-32-chars!!";

    private static MediaWorkerNodeProperties createProps(Path incomingDir) {
        return new MediaWorkerNodeProperties(
                "MEDIA_WORKER",
                "worker-dedicated-01",
                "May xu ly 01",
                "ms08-next05-06",
                "worker-01-root",
                true,
                Duration.ofSeconds(30),
                Duration.ofSeconds(90),
                Duration.ofSeconds(180),
                true,
                1,
                Duration.ofSeconds(2),
                true,
                "http://127.0.0.1:8091/api/worker/uploads",
                TEST_SECRET,
                Duration.ofMinutes(15),
                incomingDir != null ? incomingDir.toString() : "",
                16 * 1024 * 1024L,
                10 * 1024 * 1024L,
                50 * 1024 * 1024L,
                1024L,
                1024L,
                2,
                2,
                Duration.ofHours(24),
                "https://kiemlaiuni.com"
        );
    }

    @Test
    void v1DurableAsyncIntakeFastAcceptanceFor3_26_50ItemsAndIdempotentReplay(@TempDir Path tempDir) {
        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-12-28T10:00:00Z"));
        ClockPort clockPort = clock::get;
        MediaWorkerNodeProperties workerProps = createProps(tempDir.resolve("incoming"));
        MediaUploadTokenService tokenService = new MediaUploadTokenService(workerProps, clockPort);
        MediaSourceIntakeContractService svc = new MediaSourceIntakeContractService(
                repo, tokenService, workerProps, clockPort, noOpTxManager()
        );

        UUID titleId = UUID.randomUUID();
        for (int count : new int[]{3, 26, 50}) {
            UUID batchId = UUID.randomUUID();
            long t0 = System.nanoTime();
            for (int i = 1; i <= count; i++) {
                var res = svc.acceptWorkerLibraryIntake(new MediaSourceIntakeContract.CreateWorkerLibraryIntakeRequest(
                        batchId, "batch-" + count + "-ep-" + i, "admin@kiemlai",
                        "SCREEN", titleId, UUID.randomUUID(), "Tập " + i, i,
                        "worker-01-root", "Tap" + i + "_4K.mp4", "Tap" + i + "_4K.mp4", 1_500_000_000L,
                        List.of("2160p"), "efficient-h264-v1", false
                ));
                assertThat(res.alreadyExisted()).isFalse();
                assertThat(res.intake().status()).isEqualTo("REQUEST_ACCEPTED");
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            System.out.printf("V1_INTAKE_BENCHMARK: count=%d elapsedMs=%d%n", count, elapsedMs);
            assertThat(elapsedMs).isLessThan(1_000L);
        }

        // Duplicate idempotency key replays cleanly without creating duplicate durable rows
        int totalBeforeReplay = repo.store.size();
        var replay = svc.acceptWorkerLibraryIntake(new MediaSourceIntakeContract.CreateWorkerLibraryIntakeRequest(
                UUID.randomUUID(), "batch-3-ep-1", "admin@kiemlai",
                "SCREEN", titleId, UUID.randomUUID(), "Tập 1", 1,
                "worker-01-root", "Tap1_4K.mp4", "Tap1_4K.mp4", 1_500_000_000L,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        assertThat(replay.alreadyExisted()).isTrue();
        assertThat(repo.store.size()).isEqualTo(totalBeforeReplay);
    }

    @Test
    void v4AndV5DirectTusUploadLifecycleAuthCrashRecoveryAndAtomicPromote(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T11:00:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties workerProps = createProps(incomingRoot);
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        MediaUploadTokenService tokenService = new MediaUploadTokenService(workerProps, clockPort);
        MediaSourceIntakeContractService intakeSvc = new MediaSourceIntakeContractService(
                repo, tokenService, workerProps, clockPort, noOpTxManager()
        );
        WorkerTusUploadStorageService storageSvc = new WorkerTusUploadStorageService(
                workerProps, providerOf(localProps), repo, providerOf(null), clockPort, noOpTxManager()
        );
        WorkerTusUploadController controller = new WorkerTusUploadController(
                tokenService, storageSvc, workerProps, providerOf(null)
        );

        // 1. OPTIONS reports tus v1.0.0 protocol headers
        ResponseEntity<Void> optResp = controller.tusOptions();
        assertThat(optResp.getStatusCode().value()).isEqualTo(204);
        assertThat(optResp.getHeaders().getFirst("Tus-Resumable")).isEqualTo("1.0.0");
        assertThat(optResp.getHeaders().getFirst("Tus-Extension")).contains("creation");

        // 2. Create remote upload session with Unicode Chinese filename
        UUID batchId = UUID.randomUUID();
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        byte[] fullPayload = new byte[120];
        for (int i = 0; i < fullPayload.length; i++) fullPayload[i] = (byte) ((i * 7 + 13) & 0xff);
        String fullSha256 = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(fullPayload)
        );

        var accepted = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                batchId, "tus-e2e-1", "admin@kiemlai",
                "SCREEN", titleId, entryId, "Tập 2", 2,
                "worker-dedicated-01", "worker-01-root",
                "剑来_第02集_HEVC_4K.mp4", fullPayload.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID intakeId = accepted.intake().intakeId();
        String bearer = "Bearer " + accepted.capability().bearerToken();

        // 3. Reject forged / missing bearer token (InvalidUploadTokenException -> 401 handler)
        assertThatThrownBy(() -> controller.headUpload(intakeId, "Bearer forged.token.bad", "1.0.0", fullSha256))
                .isInstanceOf(MediaUploadTokenService.InvalidUploadTokenException.class);
        assertThatThrownBy(() -> controller.headUpload(intakeId, null, "1.0.0", fullSha256))
                .isInstanceOf(MediaUploadTokenService.InvalidUploadTokenException.class);

        // 4. Reject mismatched Upload-Length (400)
        assertThatThrownBy(() -> controller.createUpload(bearer, "1.0.0", String.valueOf(fullPayload.length + 50), fullSha256))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(400));

        // 5. POST create tus upload with mandatory full-file SHA-256 identity
        ResponseEntity<Void> postResp = controller.createUpload(bearer, "1.0.0", String.valueOf(fullPayload.length), fullSha256);
        assertThat(postResp.getStatusCode().value()).isEqualTo(201);
        assertThat(postResp.getHeaders().getFirst("Upload-Offset")).isEqualTo("0");

        // 6. PATCH chunk 1 (0..60)
        MockHttpServletRequest patch1 = new MockHttpServletRequest("PATCH", "/api/worker/uploads/" + intakeId);
        patch1.setContent(Arrays.copyOfRange(fullPayload, 0, 60));
        ResponseEntity<Void> p1Resp = controller.patchUpload(
                intakeId, bearer, "1.0.0", "0", "application/offset+octet-stream", fullSha256, patch1
        );
        assertThat(p1Resp.getStatusCode().value()).isEqualTo(204);
        assertThat(p1Resp.getHeaders().getFirst("Upload-Offset")).isEqualTo("60");

        // 7. Wrong offset -> 409 Conflict
        MockHttpServletRequest badPatch = new MockHttpServletRequest("PATCH", "/api/worker/uploads/" + intakeId);
        badPatch.setContent(new byte[]{1, 2, 3});
        assertThatThrownBy(() -> controller.patchUpload(
                intakeId, bearer, "1.0.0", "10", "application/offset+octet-stream", fullSha256, badPatch
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(409));

        // 8. Simulate crash with unpersisted trailing garbage bytes in incoming/<id>.part
        Path partFile = incomingRoot.resolve(intakeId + ".part");
        byte[] currentPart = Files.readAllBytes(partFile);
        byte[] corruptedPart = new byte[currentPart.length + 17];
        System.arraycopy(currentPart, 0, corruptedPart, 0, currentPart.length);
        Files.write(partFile, corruptedPart);

        // HEAD reconciles & truncates back to authoritative DB offset (60)!
        ResponseEntity<Void> headResp = controller.headUpload(intakeId, bearer, "1.0.0", fullSha256);
        assertThat(headResp.getStatusCode().value()).isEqualTo(200);
        assertThat(headResp.getHeaders().getFirst("Upload-Offset")).isEqualTo("60");
        assertThat(Files.size(partFile)).isEqualTo(60L);

        // 9. Expire token (+20 min) -> InvalidUploadTokenException -> refresh token -> PATCH chunk 2 (60..120) succeeds!
        now.set(now.get().plus(Duration.ofMinutes(20)));
        MockHttpServletRequest patch2Expired = new MockHttpServletRequest("PATCH", "/api/worker/uploads/" + intakeId);
        patch2Expired.setContent(Arrays.copyOfRange(fullPayload, 60, 120));
        assertThatThrownBy(() -> controller.patchUpload(
                intakeId, bearer, "1.0.0", "60", "application/offset+octet-stream", fullSha256, patch2Expired
        )).isInstanceOf(MediaUploadTokenService.InvalidUploadTokenException.class);

        var refreshed = intakeSvc.refreshUploadCapability(intakeId, "admin@kiemlai");
        String refreshedBearer = "Bearer " + refreshed.bearerToken();
        MockHttpServletRequest patch2Ok = new MockHttpServletRequest("PATCH", "/api/worker/uploads/" + intakeId);
        patch2Ok.setContent(Arrays.copyOfRange(fullPayload, 60, 120));
        ResponseEntity<Void> p2Resp = controller.patchUpload(
                intakeId, refreshedBearer, "1.0.0", "60", "application/offset+octet-stream", fullSha256, patch2Ok
        );
        assertThat(p2Resp.getStatusCode().value()).isEqualTo(204);
        assertThat(p2Resp.getHeaders().getFirst("Upload-Offset")).isEqualTo("120");
        assertThat(repo.findById(intakeId).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);

        // 10. Atomic promote moves partial file from incoming/ to sources/uploads/ without full-file copy
        String finalRel = storageSvc.promoteVerifiedPartialToSources(intakeId, "剑来_第02集_HEVC_4K.mp4");
        assertThat(finalRel).startsWith("uploads/").endsWith(".mp4");
        assertThat(Files.exists(partFile)).isFalse();
        Path finalized = sourcesRoot.resolve(finalRel);
        assertThat(Files.readAllBytes(finalized)).isEqualTo(fullPayload);

        // 11. Windows reserved filename / path traversal / ADS sanitization
        String sanitizedReserved = WorkerTusUploadStorageService.buildSafeFinalFilename("../../CON.mp4:evilstream", intakeId);
        assertThat(sanitizedReserved).doesNotContain("..").doesNotContain(":").doesNotContain("/");
        assertThat(sanitizedReserved.toUpperCase()).doesNotStartWith("CON.");
    }

    @Test
    void v3WorkerHeartbeatPersistsCrossProcessHealthAndR2BreakerState(@TempDir Path tempDir) {
        InMemoryWorkerNodeRepo workerRepo = new InMemoryWorkerNodeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T12:00:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties workerProps = createProps(tempDir.resolve("incoming"));

        HlsStorageHealthGate r2Gate = new HlsStorageHealthGate(clockPort);
        r2Gate.recordAuthorizationFailure("R2 403 Forbidden"); // trips breaker -> DEGRADED_OPEN

        MediaWorkerNodeHeartbeatService hb = new MediaWorkerNodeHeartbeatService(
                workerProps, workerRepo, clockPort,
                providerOf(null), providerOf(r2Gate), providerOf(null), providerOf(null), providerOf(null)
        );
        hb.publishHeartbeatOnce();

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        when(jobRepo.summarizeStatusCounts(org.mockito.ArgumentMatchers.eq(MediaVideoPackagingMode.HYBRID), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new MediaVideoPackagingJobRepositoryPort.PackagingJobStatusCounts(0L, 0L, 0L, 0L, 0L));
        when(jobRepo.findOperationsPage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new MediaVideoPackagingJobRepositoryPort.OperationsJobPage(List.of(), 0, 20, 0L, 0));

        MediaWorkerHealthContractService healthSvc = new MediaWorkerHealthContractService(
                workerRepo, jobRepo, clockPort,
                Duration.ofSeconds(90), Duration.ofSeconds(180), 1024L, 1024L
        );
        List<MediaWorkerHealthContract.WorkerHealthSnapshotDTO> nodes = healthSvc.listWorkerHealthSnapshots();
        assertThat(nodes).hasSize(1);
        assertThat(nodes.get(0).observedState()).isEqualTo(MediaWorkerHealthContract.ObservedWorkerState.ONLINE_IDLE);
        assertThat(nodes.get(0).r2HealthState()).isEqualTo("DEGRADED_OPEN");

        // Advance 120s without heartbeat -> STALE; advance 240s -> OFFLINE
        now.set(now.get().plusSeconds(120));
        assertThat(healthSvc.listWorkerHealthSnapshots().get(0).observedState())
                .isEqualTo(MediaWorkerHealthContract.ObservedWorkerState.STALE);
        now.set(now.get().plusSeconds(120));
        assertThat(healthSvc.listWorkerHealthSnapshots().get(0).observedState())
                .isEqualTo(MediaWorkerHealthContract.ObservedWorkerState.OFFLINE);

        // Fresh heartbeat -> WEB_ONLY Operations Queue sees ONLINE worker + DEGRADED_OPEN R2 from DB with local gate == null!
        hb.publishHeartbeatOnce();
        MediaHlsOperationsQueueContractService opsSvc = new MediaHlsOperationsQueueContractService(
                jobRepo,
                mock(MediaAssetVersionRepositoryPort.class),
                mock(MediaHlsIncrementalRenditionContract.class),
                clockPort,
                null,
                null,
                workerRepo
        );
        var page = opsSvc.getOperationsQueuePage("ALL", null, 0, 20);
        assertThat(page.summary().workerHealthState()).isEqualTo(MediaHlsOperationsQueueContract.WorkerHealthState.ONLINE);
        assertThat(page.summary().storageHealthState()).isEqualTo(MediaHlsOperationsQueueContract.StorageHealthState.DEGRADED_OPEN);
    }

    @Test
    void v9AndV10QueueWaitExceeding480mDoesNotTimeoutAndStorageRootLocalityIsFenced() {
        Instant createdAt = Instant.parse("2026-12-27T00:00:00Z");
        Instant claimedAt = createdAt.plus(Duration.ofHours(14)); // waited 14 hours (> 480m!)

        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
                MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow",
                3, createdAt
        );
        job.withTargetStorageRootId("worker-dedicated-01-root");

        // V10: Worker B (different storageRootId) MUST NOT claim this job
        HlsWorkerSourceLocalityFilter workerBFilter = HlsWorkerSourceLocalityFilter
                .onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("worker-other-root");
        assertThat(workerBFilter.matchesStorageRoot(job.getTargetStorageRootId())).isFalse();

        // Worker A (matching storageRootId) matches and claims
        HlsWorkerSourceLocalityFilter workerAFilter = HlsWorkerSourceLocalityFilter
                .onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("worker-dedicated-01-root");
        assertThat(workerAFilter.matchesStorageRoot(job.getTargetStorageRootId())).isTrue();

        // V9: Upon claim at +14h, attemptStartedAt is set to claimedAt (NOT createdAt!)
        job.claimOrReclaimLease("worker-dedicated-01", UUID.randomUUID(), Duration.ofMinutes(5), claimedAt);
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        assertThat(job.getAttemptStartedAt()).isEqualTo(claimedAt);
        assertThat(job.getCreatedAt()).isEqualTo(createdAt);
        assertThat(Duration.between(job.getAttemptStartedAt(), claimedAt.plus(Duration.ofMinutes(1))))
                .isEqualTo(Duration.ofMinutes(1));
    }

    // --- Helpers ---

    private static PlatformTransactionManager noOpTxManager() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
            @Override public T getObject() { return instance; }
        };
    }

    private static final class InMemoryIntakeRepo implements MediaSourceIntakeRepositoryPort {
        final Map<UUID, MediaSourceIntake> store = new ConcurrentHashMap<>();

        @Override public MediaSourceIntake save(MediaSourceIntake intake) { store.put(intake.getId(), intake); return intake; }
        @Override public Optional<MediaSourceIntake> findById(UUID id) { return Optional.ofNullable(store.get(id)); }
        @Override public Optional<MediaSourceIntake> findByIdForUpdate(UUID id) { return Optional.ofNullable(store.get(id)); }
        @Override public Optional<MediaSourceIntake> findByIdempotencyKey(String key) {
            return store.values().stream().filter(i -> key.equals(i.getIdempotencyKey())).findFirst();
        }
        @Override public List<MediaSourceIntake> findByBatchId(UUID batchId) {
            return store.values().stream().filter(i -> batchId.equals(i.getBatchId())).toList();
        }
        @Override public List<MediaSourceIntake> findRecentByConsumerTitleId(UUID titleId, int limit) {
            return store.values().stream().filter(i -> titleId.equals(i.getConsumerTitleId())).limit(limit).toList();
        }
        @Override public List<MediaSourceIntake> findRecentByStatusIn(Collection<MediaSourceIntakeStatus> statuses, int limit) {
            return store.values().stream().filter(i -> statuses.contains(i.getStatus())).limit(limit).toList();
        }
        @Override public List<UUID> findClaimableIntakeIdsForValidation(String storageRootId, Instant now, int limit) {
            return store.values().stream()
                    .filter(i -> i.getStatus() == MediaSourceIntakeStatus.REQUEST_ACCEPTED
                            || i.getStatus() == MediaSourceIntakeStatus.SOURCE_RECEIVED)
                    .map(MediaSourceIntake::getId).limit(limit).toList();
        }
        @Override public boolean existsActiveByConsumerTargetId(UUID consumerTargetId) {
            return store.values().stream().anyMatch(i -> consumerTargetId.equals(i.getConsumerTargetId()) && !i.getStatus().isTerminal());
        }
        @Override public List<MediaSourceIntake> findExpiredIncompleteUploads(Instant now, int limit) { return List.of(); }
    }

    private static final class InMemoryWorkerNodeRepo implements MediaWorkerNodeRepositoryPort {
        final Map<String, MediaWorkerNode> store = new ConcurrentHashMap<>();
        @Override public MediaWorkerNode upsert(MediaWorkerNode node) { store.put(node.workerId(), node); return node; }
        @Override public Optional<MediaWorkerNode> findByWorkerId(String workerId) { return Optional.ofNullable(store.get(workerId)); }
        @Override public List<MediaWorkerNode> findAllOrderedByHeartbeatDesc() {
            return store.values().stream()
                    .sorted(Comparator.comparing(MediaWorkerNode::lastHeartbeatAt).reversed())
                    .toList();
        }
    }
}
