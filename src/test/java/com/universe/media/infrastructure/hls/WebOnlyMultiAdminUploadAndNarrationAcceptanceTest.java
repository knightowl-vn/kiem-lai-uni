package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.novel.infrastructure.narration.audio.FfmpegMp3ConcatChapterAudioAssemblerAdapter;
import com.universe.novel.infrastructure.narration.audio.FfmpegMp3SegmentAudioEncoderAdapter;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.CreateScreenEntryUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DEPLOYMENT-CLOSEOUT Focused Acceptance Tests:
 * 1. Verifies WEB_ONLY separates intake submission (`media.worker.intake.submission-enabled=true`)
 *    from Worker-side intake execution (`media.worker.intake.enabled=false`) and local Screen Worker
 *    disablement (`media.hls.local-first.enabled=false`, `media.worker.upload.enabled=false`).
 * 2. Verifies two distinct Admin actors on WEB_ONLY can concurrently create durable intakes,
 *    mint isolated scoped HMAC-SHA256 upload tokens, stream resumable tus v1.0.0 chunks directly
 *    to dedicated MEDIA_WORKER (`worker-kali-01`), reject cross-intake token misuse, and safely
 *    retry/cancel intakes without disabling Narration Web-side FFmpeg adapters.
 */
class WebOnlyMultiAdminUploadAndNarrationAcceptanceTest {

    private static final String SHARED_SECRET = "closeout-shared-signing-secret-for-web-only-and-kali-worker-64ch";

    @Test
    void webOnlyProfileSeparatesIntakeSubmissionFromWorkerExecutionAndPreservesNarrationFfmpeg() throws Exception {
        Properties webOnlyProps = new Properties();
        try (var in = new ClassPathResource("application-web-only.properties").getInputStream()) {
            webOnlyProps.load(in);
        }
        assertThat(webOnlyProps.getProperty("kiemlai.runtime.role")).isEqualTo("WEB_ONLY");
        assertThat(webOnlyProps.getProperty("media.hls.worker.enabled")).isEqualTo("false");
        assertThat(webOnlyProps.getProperty("media.hls.packaging.enabled")).isEqualTo("false");
        assertThat(webOnlyProps.getProperty("media.hls.local-first.enabled")).isEqualTo("false");
        assertThat(webOnlyProps.getProperty("media.worker.upload.enabled")).isEqualTo("false");
        assertThat(webOnlyProps.getProperty("media.worker.intake.enabled")).isEqualTo("false");
        assertThat(webOnlyProps.getProperty("media.worker.intake.submission-enabled")).isEqualTo("true");

        // Narration Web-side FFmpeg adapters are NOT gated by media.hls.* or media.worker.* flags
        assertThat(FfmpegMp3SegmentAudioEncoderAdapter.class
                .isAnnotationPresent(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class)).isFalse();
        assertThat(FfmpegMp3ConcatChapterAudioAssemblerAdapter.class
                .isAnnotationPresent(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class)).isFalse();

        // Worker-side intake processor IS strictly gated by media.worker.intake.enabled=true
        var intakeWorkerCond = WorkerSourceIntakeProcessor.class
                .getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(intakeWorkerCond).isNotNull();
        assertThat(intakeWorkerCond.prefix()).isEqualTo("media.worker.intake");
        assertThat(intakeWorkerCond.name()).containsExactly("enabled");
        assertThat(intakeWorkerCond.havingValue()).isEqualTo("true");
    }

    @Test
    void multiAdminConcurrentDirectUploadsOnWebOnlyToDedicatedKaliWorkerWithScopedTokensAndSafeRetry(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        InMemoryIntakeRepo sharedDb = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-29T12:00:00Z"));
        ClockPort clock = now::get;

        // Node 1: Windows WEB_ONLY (worker/intake/upload execution all FALSE, remote origin & secret configured)
        MediaWorkerNodeProperties webOnlyProps = new MediaWorkerNodeProperties(
                "WEB_ONLY", "", "Web Node", "closeout", "worker-kali-01-sources",
                false, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                false, 1, Duration.ofSeconds(2),
                false, "https://media.kiemlaiuni.com", SHARED_SECRET, Duration.ofMinutes(60),
                "", 16 * 1024 * 1024L, 21474836480L, 64424509440L,
                1024L, 1024L, 4, 2, Duration.ofHours(24), "http://127.0.0.1:8080"
        );
        MediaUploadTokenService webTokenSvc = new MediaUploadTokenService(webOnlyProps, clock);
        MediaSourceIntakeContractService webIntakeSvc = new MediaSourceIntakeContractService(
                sharedDb, webTokenSvc, webOnlyProps, clock, noOpTxManager()
        );
        ScreenSourceIntakeAdapter screenIntakeAdapter = new ScreenSourceIntakeAdapter(webIntakeSvc);
        ScreenLocalFirstSourcePort localFirstOffPort = mock(ScreenLocalFirstSourcePort.class);
        when(localFirstOffPort.isLocalFirstEnabled()).thenReturn(false);

        ManageScreenBulkEpisodeIntakeUseCase webBulkUseCase = new ManageScreenBulkEpisodeIntakeUseCase(
                mock(ScreenTitleRepositoryPort.class),
                mock(ScreenEntryRepositoryPort.class),
                localFirstOffPort,
                mock(CreateScreenEntryUseCase.class),
                mock(ManageScreenEntryLocalFirstIngestUseCase.class),
                null,
                screenIntakeAdapter,
                "efficient-h264-v1",
                true,
                true
        );

        assertThat(webBulkUseCase.isLocalFirstEnabled()).isFalse();
        assertThat(webBulkUseCase.isAsyncIntakeEnabled()).isTrue();
        var clientCfg = webBulkUseCase.getUploadClientConfig();
        assertThat(clientCfg.remoteUploadConfigured()).isTrue();
        assertThat(clientCfg.uploadPublicBaseUrl()).isEqualTo("https://media.kiemlaiuni.com");
        assertThat(clientCfg.activeStorageRootId()).isEqualTo("worker-kali-01-sources");
        assertThat(clientCfg.runtimeRole()).isEqualTo("WEB_ONLY");

        // Node 2: Dedicated Kali MEDIA_WORKER (`worker-kali-01`, storageRootId `worker-kali-01-sources`, 4 global / 2 per-Admin)
        MediaWorkerNodeProperties kaliProps = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-kali-01", "May xu ly chuyen dung Kali 01", "closeout", "worker-kali-01-sources",
                true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                true, 1, Duration.ofSeconds(2),
                true, "https://media.kiemlaiuni.com", SHARED_SECRET, Duration.ofMinutes(60),
                incomingRoot.toString(), 16 * 1024 * 1024L, 21474836480L, 64424509440L,
                1024L, 1024L, 4, 2, Duration.ofHours(24), "http://127.0.0.1:8080,http://localhost:8080"
        );
        LocalFirstSourceStorageProperties kaliLocalProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 200, 4, 50L * 1024 * 1024 * 1024L
        );
        MediaUploadTokenService kaliTokenSvc = new MediaUploadTokenService(kaliProps, clock);
        WorkerTusUploadStorageService kaliStorageSvc = new WorkerTusUploadStorageService(
                kaliProps, providerOf(kaliLocalProps), sharedDb, providerOf(null), clock, noOpTxManager()
        );
        WorkerTusUploadController kaliUploadCtrl = new WorkerTusUploadController(
                kaliTokenSvc, kaliStorageSvc, kaliProps, providerOf(null)
        );

        UUID titleId = UUID.randomUUID();
        byte[] payloadA = new byte[128];
        byte[] payloadB = new byte[160];
        for (int i = 0; i < payloadA.length; i++) payloadA[i] = (byte) ((i * 5 + 3) & 0xff);
        for (int i = 0; i < payloadB.length; i++) payloadB[i] = (byte) ((i * 9 + 7) & 0xff);
        String shaA = sha256(payloadA);
        String shaB = sha256(payloadB);

        // Admin A and Admin B concurrently authorize durable uploads on WEB_ONLY
        var sessionA = webIntakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "adminA-ep3", "admin-a@kiemlai.vn",
                "SCREEN", titleId, UUID.randomUUID(), "Tập 3", 3,
                null, "worker-kali-01-sources", "KiemLai_Tap03_HEVC.mp4", payloadA.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        var sessionB = webIntakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "adminB-ep4", "admin-b@kiemlai.vn",
                "SCREEN", titleId, UUID.randomUUID(), "Tập 4", 4,
                null, "worker-kali-01-sources", "KiemLai_Tap04_HEVC.mp4", payloadB.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));

        assertThat(sessionA.intake().status()).isEqualTo("WAITING_FOR_TRANSFER");
        assertThat(sessionA.intake().retryEligible()).isFalse();
        assertThat(sessionA.capability().uploadEndpointUrl()).isEqualTo("https://media.kiemlaiuni.com/api/worker/uploads");
        assertThat(sessionB.intake().actorPrincipal()).isEqualTo("admin-b@kiemlai.vn");
        assertThat(sessionB.capability().uploadEndpointUrl()).isEqualTo("https://media.kiemlaiuni.com/api/worker/uploads");

        String authA = "Bearer " + sessionA.capability().bearerToken();
        String authB = "Bearer " + sessionB.capability().bearerToken();

        // Cross-intake token isolation: Admin A's token MUST be rejected for Admin B's intake
        assertThatThrownBy(() -> kaliUploadCtrl.headUpload(sessionB.intake().intakeId(), authA, "1.0.0", shaB))
                .isInstanceOf(MediaUploadTokenService.InvalidUploadTokenException.class)
                .hasMessageContaining("does not match");

        // Both Admin A and Admin B upload directly to Kali Worker via tus v1.0.0 (with chunked resume)
        ResponseEntity<Void> createA = kaliUploadCtrl.createUpload(authA, "1.0.0", Long.toString(payloadA.length), shaA);
        ResponseEntity<Void> createB = kaliUploadCtrl.createUpload(authB, "1.0.0", Long.toString(payloadB.length), shaB);
        assertThat(createA.getStatusCode().value()).isEqualTo(201);
        assertThat(createB.getStatusCode().value()).isEqualTo(201);

        // Interleaved chunked transfer
        patchChunk(kaliUploadCtrl, sessionA.intake().intakeId(), authA, 0L, Arrays.copyOfRange(payloadA, 0, 64), shaA);
        patchChunk(kaliUploadCtrl, sessionB.intake().intakeId(), authB, 0L, Arrays.copyOfRange(payloadB, 0, 80), shaB);

        // HEAD check returns independent durable offsets
        assertThat(kaliUploadCtrl.headUpload(sessionA.intake().intakeId(), authA, "1.0.0", shaA)
                .getHeaders().getFirst("Upload-Offset")).isEqualTo("64");
        assertThat(kaliUploadCtrl.headUpload(sessionB.intake().intakeId(), authB, "1.0.0", shaB)
                .getHeaders().getFirst("Upload-Offset")).isEqualTo("80");

        // Finish both transfers -> both reach SOURCE_RECEIVED independently
        patchChunk(kaliUploadCtrl, sessionA.intake().intakeId(), authA, 64L, Arrays.copyOfRange(payloadA, 64, 128), shaA);
        patchChunk(kaliUploadCtrl, sessionB.intake().intakeId(), authB, 80L, Arrays.copyOfRange(payloadB, 80, 160), shaB);

        assertThat(webIntakeSvc.getIntake(sessionA.intake().intakeId()).orElseThrow().status()).isEqualTo("SOURCE_RECEIVED");
        assertThat(webIntakeSvc.getIntake(sessionB.intake().intakeId()).orElseThrow().status()).isEqualTo("SOURCE_RECEIVED");

        // Safe retry after transient validation failure: cross-Admin without override is rejected (DEF-07),
        // while the owning Admin restores SOURCE_RECEIVED with zero re-upload!
        MediaSourceIntake failedIntake = sharedDb.store.get(sessionA.intake().intakeId());
        failedIntake.markFailed("TRANSIENT_PROBE_ERROR", "Temporary worker restart", true, clock.now());
        sharedDb.save(failedIntake);
        assertThatThrownBy(() -> webIntakeSvc.retryIntake(sessionA.intake().intakeId(), "admin-b@kiemlai.vn"))
                .isInstanceOf(com.universe.media.application.exceptions.MediaSourceIntakeActorAccessDeniedException.class);
        var retried = webIntakeSvc.retryIntake(sessionA.intake().intakeId(), "admin-a@kiemlai.vn");
        assertThat(retried.status()).isEqualTo("SOURCE_RECEIVED");
        assertThat(retried.uploadedOffsetBytes()).isEqualTo(payloadA.length);

        // Safe cancellation from WEB_ONLY: cross-Admin without override is rejected; explicit Admin override succeeds
        assertThatThrownBy(() -> webIntakeSvc.cancelIntake(sessionB.intake().intakeId(), "admin-a@kiemlai.vn", "Huy thu nghiem"))
                .isInstanceOf(com.universe.media.application.exceptions.MediaSourceIntakeActorAccessDeniedException.class);
        var cancelled = webIntakeSvc.cancelIntake(sessionB.intake().intakeId(), "admin-a@kiemlai.vn", "Huy thu nghiem", true);
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
    }

    private static void patchChunk(
            WorkerTusUploadController ctrl,
            UUID intakeId,
            String auth,
            long offset,
            byte[] bytes,
            String sha
    ) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("PATCH", "/api/worker/uploads/" + intakeId);
        req.setContentType(WorkerTusUploadController.TUS_CONTENT_TYPE);
        req.setContent(bytes);
        ResponseEntity<Void> resp = ctrl.patchUpload(
                intakeId, auth, "1.0.0", Long.toString(offset),
                WorkerTusUploadController.TUS_CONTENT_TYPE, sha, req
        );
        assertThat(resp.getStatusCode().value()).isEqualTo(204);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return instance; }
            @Override public T getObject(Object... args) { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
        };
    }

    private static PlatformTransactionManager noOpTxManager() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    private static final class InMemoryIntakeRepo implements MediaSourceIntakeRepositoryPort {
        final Map<UUID, MediaSourceIntake> store = new ConcurrentHashMap<>();
        @Override public MediaSourceIntake save(MediaSourceIntake intake) { store.put(intake.getId(), intake); return intake; }
        @Override public Optional<MediaSourceIntake> findById(UUID intakeId) { return Optional.ofNullable(store.get(intakeId)); }
        @Override public Optional<MediaSourceIntake> findByIdForUpdate(UUID intakeId) { return Optional.ofNullable(store.get(intakeId)); }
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
            return List.of();
        }
        @Override public boolean existsActiveByConsumerTargetId(UUID consumerTargetId) {
            return store.values().stream().anyMatch(i -> consumerTargetId.equals(i.getConsumerTargetId()));
        }
        @Override public List<MediaSourceIntake> findExpiredIncompleteUploads(Instant now, int limit) {
            return List.of();
        }
    }
}
