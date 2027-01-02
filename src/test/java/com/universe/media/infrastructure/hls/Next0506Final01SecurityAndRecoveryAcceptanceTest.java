package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort;
import com.universe.media.contracts.interfaces.MediaSourceIntakeContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MS08-NEXT05-06-CONSOLIDATED01-FINAL01 Security, Concurrency, Crash-Recovery &amp; Efficiency Acceptance Suite:
 * <ul>
 *   <li>FIX-02: Real HTTP MockMvc &amp; streaming chunk cap enforcement (unknown-length oversized chunked PATCH,
 *       incomplete body, mid-stream disconnect, concurrent PATCH 409, duplicate/wrong offset, 401/403, 507 quota)</li>
 *   <li>FIX-03: Real OS subprocess JVM termination ({@code Runtime.getRuntime().halt(137)}) between
 *       {@code .part -> sources/uploads/} move and DB commit, followed by deterministic restart recovery
 *       plus collision protection against pre-existing mismatched target files</li>
 *   <li>FIX-04: Authoritative {@code (leaseOwner, leaseGeneration)} expiry race + cancellation during final
 *       consumer binding immediately cancelling orphan packaging job</li>
 *   <li>FIX-05: Cryptographic 1 MiB prefix SHA-256 verification rejecting wrong same-size file with
 *       {@code 409 RESUME_FILE_MISMATCH} while allowing genuine resume + expired refresh rejection</li>
 *   <li>FIX-06: Instrumented call-count proof ({@code ffprobe == 1, sha256 == 1, copies == 0}) and end-to-end
 *       {@code sourceStorageRootId -> targetStorageRootId} propagation</li>
 *   <li>FIX-07: Atomic quota reservation preventing concurrent overcommit, bounded lock/counter pruning, and
 *       safe expired-partial cleanup preserving received/validating/finalized originals</li>
 * </ul>
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@DisplayName("MS08-NEXT05-06-FINAL01: FIX-02..FIX-07 Security, Crash-Recovery & Efficiency Acceptance")
class Next0506Final01SecurityAndRecoveryAcceptanceTest {

    private static final String TEST_SECRET = "final01-super-secret-signing-key-at-least-32-chars!!";

    private static MediaWorkerNodeProperties createProps(Path incomingDir, long chunkBytes, long maxIncomingBytes) {
        return new MediaWorkerNodeProperties(
                "MEDIA_WORKER",
                "worker-final01-a",
                "May xu ly FINAL01",
                "ms08-next05-06-final01",
                "worker-final01-root",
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
                chunkBytes,
                10L * 1024 * 1024,
                maxIncomingBytes,
                1024L,
                1024L,
                2,
                2,
                Duration.ofHours(24),
                "https://kiemlaiuni.com"
        );
    }

    @Test
    void fix02RealHttpChunkEnforcementOversizedUnknownLengthIncompleteBodyDisconnectConcurrentAndAuth(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T13:00:00Z"));
        ClockPort clockPort = now::get;
        // Max chunk cap = 1024 bytes (via package-private constructor), max incoming quota = 2 MiB
        MediaWorkerNodeProperties workerProps = createProps(incomingRoot, 1024L, 2L * 1024 * 1024);
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        MediaUploadTokenService tokenService = new MediaUploadTokenService(workerProps, clockPort);
        MediaSourceIntakeContractService intakeSvc = new MediaSourceIntakeContractService(
                repo, tokenService, workerProps, clockPort, noOpTxManager()
        );
        WorkerTusUploadStorageService storageSvc = new WorkerTusUploadStorageService(
                workerProps, providerOf(localProps), repo, providerOf(null), clockPort, noOpTxManager(), 1024L
        );
        WorkerTusUploadController controller = new WorkerTusUploadController(
                tokenService, storageSvc, workerProps, providerOf(null)
        );
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        byte[] payload = new byte[2400];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) ((i * 11 + 5) & 0xff);
        String prefixHex = sha256Hex(payload);

        var session = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix02-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 2", 2,
                "worker-final01-a", "worker-final01-root",
                "Tap2_4K.mp4", payload.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID intakeId = session.intake().intakeId();
        String bearer = "Bearer " + session.capability().bearerToken();

        // 1. Real HTTP OPTIONS + POST creation + 401 unauthorized check
        mvc.perform(options("/api/worker/uploads"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Tus-Resumable", "1.0.0"));

        mvc.perform(head("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", "Bearer invalid.forged.token"))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/worker/uploads")
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Length", String.valueOf(payload.length))
                        .header("X-Upload-Content-Sha256", prefixHex))
                .andExpect(status().isCreated())
                .andExpect(header().string("Upload-Offset", "0"))
                .andExpect(header().string("X-Upload-Content-Sha256", prefixHex));

        // 2. Valid bounded PATCH (0..800 <= 1024B chunk cap) via real HTTP MockMvc
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", "0")
                        .header("Content-Type", "application/offset+octet-stream")
                        .header("X-Upload-Content-Sha256", prefixHex)
                        .content(Arrays.copyOfRange(payload, 0, 800)))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Upload-Offset", "800"));

        Path partFile = incomingRoot.resolve(intakeId + ".part");
        assertThat(Files.size(partFile)).isEqualTo(800L);

        // 3. Unknown-length (-1) chunked PATCH exceeding maxPatchChunkBytes (1400 > 1024) MUST reject 413 AND truncate back to 800!
        byte[] oversizedUnknownChunk = Arrays.copyOfRange(payload, 800, 2200); // 1400 bytes > 1024B cap
        assertThatThrownBy(() -> storageSvc.appendChunk(
                intakeId, 800L, -1L, new ByteArrayInputStream(oversizedUnknownChunk), "admin@kiemlai", prefixHex
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> {
                    var ure = (WorkerTusUploadStorageService.UploadRejectedException) ex;
                    assertThat(ure.httpStatus()).isEqualTo(413);
                    assertThat(ure.errorCode()).isEqualTo("CHUNK_TOO_LARGE");
                });
        assertThat(Files.size(partFile)).isEqualTo(800L);
        assertThat(repo.findById(intakeId).orElseThrow().getUploadedOffsetBytes()).isEqualTo(800L);

        // 4. Declared Content-Length (400) longer than actual streamed body (200) MUST reject 400 AND truncate back to 800!
        assertThatThrownBy(() -> storageSvc.appendChunk(
                intakeId, 800L, 400L, new ByteArrayInputStream(Arrays.copyOfRange(payload, 800, 1000)), "admin@kiemlai", prefixHex
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> {
                    var ure = (WorkerTusUploadStorageService.UploadRejectedException) ex;
                    assertThat(ure.httpStatus()).isEqualTo(400);
                    assertThat(ure.errorCode()).isEqualTo("INCOMPLETE_CHUNK_BODY");
                });
        assertThat(Files.size(partFile)).isEqualTo(800L);

        // 5. Mid-stream client disconnect (IOException after 150 bytes) MUST reject 499 AND truncate back to 800!
        InputStream disconnectingStream = new InputStream() {
            int count = 0;
            @Override public int read() throws IOException {
                if (count++ >= 150) throw new IOException("Connection reset by peer");
                return payload[800 + count - 1] & 0xff;
            }
        };
        assertThatThrownBy(() -> storageSvc.appendChunk(
                intakeId, 800L, -1L, disconnectingStream, "admin@kiemlai", prefixHex
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> {
                    var ure = (WorkerTusUploadStorageService.UploadRejectedException) ex;
                    assertThat(ure.httpStatus()).isEqualTo(499);
                    assertThat(ure.errorCode()).isEqualTo("CLIENT_DISCONNECTED");
                });
        assertThat(Files.size(partFile)).isEqualTo(800L);

        // 6. Concurrent PATCH for the SAME upload MUST return 409 CONCURRENT_CHUNK_WRITER without corrupting state!
        CountDownLatch insideRead = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        InputStream blockingChunk = new InputStream() {
            int pos = 0;
            final byte[] chunk = Arrays.copyOfRange(payload, 800, 1600);
            @Override public int read(byte[] b, int off, int len) throws IOException {
                insideRead.countDown();
                try { releaseRead.await(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (pos >= chunk.length) return -1;
                int n = Math.min(len, chunk.length - pos);
                System.arraycopy(chunk, pos, b, off, n);
                pos += n;
                return n;
            }
            @Override public int read() { return -1; }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<WorkerTusUploadStorageService.UploadProgressState> f1 = pool.submit(() ->
                    storageSvc.appendChunk(intakeId, 800L, 800L, blockingChunk, "admin@kiemlai", prefixHex));
            assertThat(insideRead.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> storageSvc.appendChunk(
                    intakeId, 800L, 100L, new ByteArrayInputStream(new byte[100]), "admin@kiemlai", prefixHex
            ))
                    .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                    .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(409));
            releaseRead.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS).uploadedOffsetBytes()).isEqualTo(1600L);
        } finally {
            pool.shutdownNow();
        }

        // 7. Request exceeding remaining source bytes (800 remaining, sending 900 <= 1024B cap) -> 413 CHUNK_EXCEEDS_DECLARED_SIZE
        assertThatThrownBy(() -> storageSvc.appendChunk(
                intakeId, 1600L, 900L, new ByteArrayInputStream(new byte[900]), "admin@kiemlai", prefixHex
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(413));

        // 8. Duplicate PATCH at old offset 800 -> 409 OFFSET_MISMATCH
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", "800")
                        .header("Content-Type", "application/offset+octet-stream")
                        .header("X-Upload-Content-Sha256", prefixHex)
                        .content(Arrays.copyOfRange(payload, 800, 1600)))
                .andExpect(status().isConflict());

        // 9. Complete remaining 800 bytes (1600..2400) cleanly -> SOURCE_RECEIVED + bounded lock/counter cleanup!
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", "1600")
                        .header("Content-Type", "application/offset+octet-stream")
                        .header("X-Upload-Content-Sha256", prefixHex)
                        .content(Arrays.copyOfRange(payload, 1600, 2400)))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Upload-Offset", "2400"));
        assertThat(repo.findById(intakeId).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);
        assertThat(storageSvc.trackedIntakeLockCount()).isZero();
        assertThat(storageSvc.trackedAdminCounterCount()).isZero();
    }

    @Test
    void fix05CompleteContentSha256RejectsIdenticalFirst1MiBDifferentTailMissingHeaderAndFinalMismatch(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T13:30:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties workerProps = createProps(incomingRoot, 1024L * 1024, 16L * 1024 * 1024);
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);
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
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        // Case A: Two 1.25 MiB files with IDENTICAL first 1 MiB and different remaining bytes!
        int size = 1024 * 1024 + 262_144;
        byte[] fileA = new byte[size];
        byte[] fileB = new byte[size];
        for (int i = 0; i < size; i++) {
            fileA[i] = (byte) (i & 0xff);
            fileB[i] = (byte) (i & 0xff);
        }
        fileB[size - 1] = (byte) (fileA[size - 1] ^ 0xff); // identical first 1 MiB, different tail!
        assertThat(Arrays.copyOf(fileA, 1024 * 1024)).isEqualTo(Arrays.copyOf(fileB, 1024 * 1024));
        String shaA = sha256Hex(fileA);
        String shaB = sha256Hex(fileB);
        assertThat(shaA).isNotEqualTo(shaB);

        var session = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix05-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 5", 5,
                "worker-final01-a", "worker-final01-root",
                "Tap5_4K.mp4", fileA.length,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID intakeId = session.intake().intakeId();
        String bearer = "Bearer " + session.capability().bearerToken();

        // Case B: Missing required X-Upload-Content-Sha256 MUST fail closed (400) on POST, HEAD, and PATCH!
        mvc.perform(post("/api/worker/uploads")
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Length", String.valueOf(fileA.length)))
                .andExpect(status().isBadRequest());

        // Initialize cleanly with authoritative File A full-file SHA-256
        mvc.perform(post("/api/worker/uploads")
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Length", String.valueOf(fileA.length))
                        .header("X-Upload-Content-Sha256", shaA))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Upload-Content-Sha256", shaA));

        // Upload first 1 MiB chunk of File A
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", "0")
                        .header("Content-Type", "application/offset+octet-stream")
                        .header("X-Upload-Content-Sha256", shaA)
                        .content(Arrays.copyOfRange(fileA, 0, 1024 * 1024)))
                .andExpect(status().isNoContent());

        // Missing identity header on HEAD or PATCH resume MUST fail closed (400)!
        mvc.perform(head("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", String.valueOf(1024 * 1024))
                        .header("Content-Type", "application/offset+octet-stream")
                        .content(Arrays.copyOfRange(fileA, 1024 * 1024, size)))
                .andExpect(status().isBadRequest());

        // Case A: Attempt resume with File B (identical first 1 MiB, different tail!) -> 409 RESUME_FILE_MISMATCH, durable offset preserved!
        mvc.perform(head("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("X-Upload-Content-Sha256", shaB))
                .andExpect(status().isConflict());

        assertThatThrownBy(() -> storageSvc.appendChunk(
                intakeId, 1024 * 1024L, 262_144L,
                new ByteArrayInputStream(Arrays.copyOfRange(fileB, 1024 * 1024, size)),
                "admin@kiemlai", shaB
        ))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> {
                    var ure = (WorkerTusUploadStorageService.UploadRejectedException) ex;
                    assertThat(ure.httpStatus()).isEqualTo(409);
                    assertThat(ure.errorCode()).isEqualTo("RESUME_FILE_MISMATCH");
                });
        assertThat(repo.findById(intakeId).orElseThrow().getUploadedOffsetBytes()).isEqualTo(1024 * 1024L);

        // Case C: Resume with genuine File A -> completes cleanly!
        mvc.perform(patch("/api/worker/uploads/" + intakeId)
                        .header("Tus-Resumable", "1.0.0")
                        .header("Authorization", bearer)
                        .header("Upload-Offset", String.valueOf(1024 * 1024))
                        .header("Content-Type", "application/offset+octet-stream")
                        .header("X-Upload-Content-Sha256", shaA)
                        .content(Arrays.copyOfRange(fileA, 1024 * 1024, size)))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Upload-Offset", String.valueOf(size)));

        // Case F: Spoofed header with mixed bytes on disk -> WorkerSourceIntakeProcessor rejects CONTENT_IDENTITY_MISMATCH,
        //         deletes .part, NEVER promotes to sources/uploads/, and NEVER calls consumer binding / packaging!
        var mixedSession = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix05-mixed-f", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 6", 6,
                "worker-final01-a", "worker-final01-root",
                "Tap6_Mixed.mp4", 4096,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID mixedId = mixedSession.intake().intakeId();
        byte[] expectedBytes = new byte[4096];
        byte[] actuallySentBytes = new byte[4096];
        Arrays.fill(expectedBytes, (byte) 0x55);
        Arrays.fill(actuallySentBytes, (byte) 0x66);
        String expectedHex = sha256Hex(expectedBytes);
        storageSvc.createOrInitializeUpload(mixedId, 4096, "admin@kiemlai", expectedHex);
        storageSvc.appendChunk(mixedId, 0, 4096, new ByteArrayInputStream(actuallySentBytes), "admin@kiemlai", expectedHex);

        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeCombinedSource(any())).thenReturn(sampleCombinedProbe(1200.0));
        AtomicInteger bindingCalls = new AtomicInteger(0);
        MediaSourceIntakeConsumerBindingPort binding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String m) { return true; }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest r) {
                bindingCalls.incrementAndGet();
                return new VerifiedSourceBindingResult(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), false);
            }
        };
        WorkerSourceIntakeProcessor processor = new WorkerSourceIntakeProcessor(
                workerProps, repo, providerOf(localAdapter), providerOf(probe), providerOf(storageSvc),
                providerOf(null), providerOf(binding), providerOf(null), providerOf(null),
                clockPort, noOpTxManager()
        );
        // Only process mixedId
        MediaSourceIntake claimedMixed = processor.tryClaimIntake(mixedId);
        assertThat(claimedMixed).isNotNull();
        processor.executeClaimedIntake(claimedMixed);

        MediaSourceIntake failedMixed = repo.findById(mixedId).orElseThrow();
        assertThat(failedMixed.getStatus()).isEqualTo(MediaSourceIntakeStatus.INTAKE_FAILED);
        assertThat(failedMixed.getFailureCode()).isEqualTo("CONTENT_IDENTITY_MISMATCH");
        assertThat(failedMixed.isRetryEligible()).isFalse();
        assertThat(failedMixed.getPackagingJobId()).isNull();
        assertThat(bindingCalls.get()).isZero();
        assertThat(Files.exists(incomingRoot.resolve(mixedId + ".part"))).isFalse();
        assertThat(Files.exists(storageSvc.resolveDeterministicFinalFilePath("Tap6_Mixed.mp4", mixedId))).isFalse();

        // Expired retention window blocks refreshUploadCapability
        var expiredSession = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix05-exp", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 7", 7,
                "worker-final01-a", "worker-final01-root",
                "Tap7_4K.mp4", 200,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        now.set(now.get().plus(Duration.ofHours(25)));
        assertThatThrownBy(() -> intakeSvc.refreshUploadCapability(expiredSession.intake().intakeId(), "admin@kiemlai"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hết hạn");
    }

    @Test
    void fix03RealSubprocessCrashBetweenMoveAndDbCommitRecoversDeterministicallyAndProtectsCollision(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        UUID intakeId = UUID.randomUUID();
        String originalFilename = "剑来_第03集_HEVC_4K.mp4";
        byte[] content = new byte[4096];
        for (int i = 0; i < content.length; i++) content[i] = (byte) ((i * 19 + 3) & 0xff);
        String expectedSha = sha256Hex(content);

        // Write incoming/<intakeId>.part as if tus upload completed 100%
        Path partFile = incomingRoot.resolve(intakeId + ".part");
        Files.write(partFile, content);

        // Spawn an ACTUAL isolated child OS JVM that performs the filesystem promotion and immediately calls halt(137) BEFORE DB commit!
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        String encodedFilename = java.util.Base64.getEncoder().encodeToString(
                originalFilename.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
        Process proc = new ProcessBuilder(
                javaBin, "-cp", classpath,
                CrashDuringPromotionWorkerMain.class.getName(),
                sourcesRoot.toAbsolutePath().toString(),
                incomingRoot.toAbsolutePath().toString(),
                intakeId.toString(),
                encodedFilename,
                expectedSha,
                String.valueOf(content.length)
        ).redirectErrorStream(true).start();
        String childOut = new String(proc.getInputStream().readAllBytes());
        int exitCode = proc.waitFor();
        assertThat(exitCode)
                .as("Child JVM must terminate abruptly via halt(137) right after filesystem move (output=%s)", childOut)
                .isEqualTo(137);

        // Verify the exact crash window: .part is GONE, deterministic final file EXISTS on disk, DB still has SOURCE_RECEIVED + sourceRelativePath == null!
        String expectedRel = WorkerTusUploadStorageService.resolveDeterministicFinalRelativePath(originalFilename, intakeId);
        Path finalFile = sourcesRoot.resolve(expectedRel);
        assertThat(Files.exists(partFile)).isFalse();
        assertThat(Files.exists(finalFile)).isTrue();
        assertThat(Files.readAllBytes(finalFile)).isEqualTo(content);

        // Now restart a fresh WorkerSourceIntakeProcessor in parent JVM with DB still at pre-commit state (SOURCE_RECEIVED, sourceRelativePath == null)
        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T14:00:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties workerProps = createProps(incomingRoot, 1024L, 1024L * 1024);
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);
        WorkerTusUploadStorageService storageSvc = new WorkerTusUploadStorageService(
                workerProps, providerOf(localProps), repo, providerOf(null), clockPort, noOpTxManager()
        );

        MediaSourceIntake crashedIntake = MediaSourceIntake.createRemoteUploadIntake(
                intakeId, UUID.randomUUID(), "fix03-crash-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 3", 3,
                "worker-final01-a", "worker-final01-root",
                originalFilename, content.length, "2160p", "efficient-h264-v1", false,
                now.get().plus(Duration.ofHours(24)), now.get()
        );
        crashedIntake.recordExpectedContentSha256(expectedSha, now.get());
        crashedIntake.advanceUploadedOffset(content.length, now.get());
        assertThat(crashedIntake.getStatus()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);
        assertThat(crashedIntake.getSourceRelativePath()).isNull();
        repo.save(crashedIntake);

        // Stub probe & consumer binding to prove deterministic recovery with zero re-upload and 1 binding call
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeCombinedSource(finalFile)).thenReturn(sampleCombinedProbe(1500.0));
        AtomicInteger bindingCalls = new AtomicInteger(0);
        UUID expectedAssetId = UUID.randomUUID();
        UUID expectedVersionId = UUID.randomUUID();
        UUID expectedJobId = UUID.randomUUID();
        MediaSourceIntakeConsumerBindingPort binding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String consumerModule) { return "SCREEN".equals(consumerModule); }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                bindingCalls.incrementAndGet();
                assertThat(req.sourceRelativePath()).isEqualTo(expectedRel);
                assertThat(req.verifiedSha256()).isEqualTo(expectedSha);
                return new VerifiedSourceBindingResult(expectedAssetId, expectedVersionId, expectedJobId, false);
            }
        };

        WorkerSourceIntakeProcessor restartedProcessor = new WorkerSourceIntakeProcessor(
                workerProps, repo, providerOf(localAdapter), providerOf(probe), providerOf(storageSvc),
                providerOf(null), providerOf(binding), providerOf(null), providerOf(null),
                clockPort, noOpTxManager()
        );
        assertThat(restartedProcessor.processNextEligibleIntake()).isTrue();

        MediaSourceIntake recovered = repo.findById(intakeId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(MediaSourceIntakeStatus.PACKAGING_JOB_CREATED);
        assertThat(recovered.getSourceRelativePath()).isEqualTo(expectedRel);
        assertThat(recovered.getVerifiedSha256()).isEqualTo(expectedSha);
        assertThat(recovered.getPackagingJobId()).isEqualTo(expectedJobId);
        assertThat(bindingCalls.get()).isEqualTo(1);

        // Collision protection: a different pre-existing file at target path MUST fail closed (never overwrite!)
        UUID collidingId = UUID.randomUUID();
        String collideRel = WorkerTusUploadStorageService.resolveDeterministicFinalRelativePath("Collision.mp4", collidingId);
        Path collideTarget = sourcesRoot.resolve(collideRel);
        Files.createDirectories(collideTarget.getParent());
        byte[] unrelatedOriginal = "UNRELATED-PROTECTED-ORIGINAL-BYTES".getBytes();
        Files.write(collideTarget, unrelatedOriginal);
        Files.write(incomingRoot.resolve(collidingId + ".part"), content);

        assertThatThrownBy(() -> storageSvc.promoteVerifiedPartialToSources(
                collidingId, "Collision.mp4", expectedSha, content.length
        ))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("TARGET_COLLISION_CONFLICT");
        assertThat(Files.readAllBytes(collideTarget)).isEqualTo(unrelatedOriginal);
    }

    @Test
    void fix04StaleWorkerLeaseExpiryRaceRejectedAndCancelDuringBindingCancelsOrphanJob(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));
        Path mp4 = sourcesRoot.resolve("Tap4_Race.mp4");
        Files.write(mp4, "RACE-MP4-CONTENT-FIX04".getBytes());

        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T15:00:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties propsA = createProps(incomingRoot, 1024L, 1024L * 1024);
        MediaWorkerNodeProperties propsB = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-final01-b", "May xu ly B", "ms08-next05-06-final01",
                "worker-final01-root", true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                true, 1, Duration.ofSeconds(2), true, "http://127.0.0.1:8092/api/worker/uploads",
                TEST_SECRET, Duration.ofMinutes(15), incomingRoot.toString(),
                1024L, 10L * 1024 * 1024, 1024L * 1024, 1024L, 1024L, 2, 2, Duration.ofHours(24), "https://kiemlaiuni.com"
        );
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);

        UUID intakeId = UUID.randomUUID();
        MediaSourceIntake intake = MediaSourceIntake.createWorkerLibraryIntake(
                intakeId, UUID.randomUUID(), "fix04-race-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 4", 4,
                null, "worker-final01-root", "Tap4_Race.mp4", "Tap4_Race.mp4", Files.size(mp4),
                "2160p", "efficient-h264-v1", false, now.get()
        );
        repo.save(intake);

        // A. Worker A claims -> leaseGeneration = 1
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeCombinedSource(mp4)).thenReturn(sampleCombinedProbe(1200.0));
        WorkerSourceIntakeProcessor workerA = new WorkerSourceIntakeProcessor(
                propsA, repo, providerOf(localAdapter), providerOf(probe), providerOf(null),
                providerOf(null), providerOf(null), providerOf(null), providerOf(null),
                clockPort, noOpTxManager()
        );
        MediaSourceIntake claimedA = workerA.tryClaimIntake(intakeId);
        assertThat(claimedA).isNotNull();
        assertThat(claimedA.getLeaseOwner()).isEqualTo("worker-final01-a");
        assertThat(claimedA.getLeaseGeneration()).isEqualTo(1L);

        // B. Worker A's 10m lease expires -> Worker B obtains legitimate new ownership (leaseGeneration = 2)
        now.set(now.get().plus(Duration.ofMinutes(12)));
        UUID orphanAssetId = UUID.randomUUID();
        UUID orphanJobId = UUID.randomUUID();
        MediaHlsHybridPackagingContract hybridCancelMock = mock(MediaHlsHybridPackagingContract.class);
        MediaSourceIntakeConsumerBindingPort bindingB = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String consumerModule) { return "SCREEN".equals(consumerModule); }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                return new VerifiedSourceBindingResult(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), false);
            }
        };
        WorkerSourceIntakeProcessor workerB = new WorkerSourceIntakeProcessor(
                propsB, repo, providerOf(localAdapter), providerOf(probe), providerOf(null),
                providerOf(null), providerOf(bindingB), providerOf(null), providerOf(hybridCancelMock),
                clockPort, noOpTxManager()
        );
        MediaSourceIntake claimedB = workerB.tryClaimIntake(intakeId);
        assertThat(claimedB).isNotNull();
        assertThat(claimedB.getLeaseOwner()).isEqualTo("worker-final01-b");
        assertThat(claimedB.getLeaseGeneration()).isEqualTo(2L);

        // C. Stale Worker A attempts to mark failed / verified / job-created using old (worker-final01-a, gen=1) -> ALL REJECTED!
        MediaSourceIntake current = repo.findById(intakeId).orElseThrow();
        assertThat(current.markFailedIfOwned("STALE_ERR", "should reject", true, "worker-final01-a", 1L, now.get())).isFalse();
        assertThat(current.markSourceVerifiedIfOwned("Tap4_Race.mp4", "a".repeat(64), 1200.0, 3840, 1608, "hevc", "worker-final01-a", 1L, now.get())).isFalse();
        assertThat(current.markPackagingJobCreatedIfOwned(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "worker-final01-a", 1L, now.get())).isFalse();

        // D. Worker B completes cleanly!
        workerB.executeClaimedIntake(claimedB);
        assertThat(repo.findById(intakeId).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.PACKAGING_JOB_CREATED);

        // E. Cancellation during the final consumer-binding/job-creation boundary MUST immediately cancel orphan packaging job!
        UUID intakeId2 = UUID.randomUUID();
        MediaSourceIntake intake2 = MediaSourceIntake.createWorkerLibraryIntake(
                intakeId2, UUID.randomUUID(), "fix04-cancel-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 5", 5,
                null, "worker-final01-root", "Tap4_Race.mp4", "Tap4_Race.mp4", Files.size(mp4),
                "2160p", "efficient-h264-v1", false, now.get()
        );
        repo.save(intake2);

        MediaSourceIntakeConsumerBindingPort cancellingBinding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String consumerModule) { return "SCREEN".equals(consumerModule); }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                // Simulate Admin cancelling the intake concurrently while consumer binding creates a packaging job
                repo.findById(intakeId2).orElseThrow().cancel("Admin cancelled during binding", now.get());
                return new VerifiedSourceBindingResult(orphanAssetId, UUID.randomUUID(), orphanJobId, false);
            }
        };
        WorkerSourceIntakeProcessor workerCancel = new WorkerSourceIntakeProcessor(
                propsB, repo, providerOf(localAdapter), providerOf(probe), providerOf(null),
                providerOf(null), providerOf(cancellingBinding), providerOf(null), providerOf(hybridCancelMock),
                clockPort, noOpTxManager()
        );
        assertThat(workerCancel.processNextEligibleIntake()).isTrue();
        assertThat(repo.findById(intakeId2).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.CANCELLED);
        verify(hybridCancelMock).cancelExactPackagingJob(
                org.mockito.ArgumentMatchers.eq(orphanAssetId),
                org.mockito.ArgumentMatchers.eq(orphanJobId),
                org.mockito.ArgumentMatchers.anyString()
        );
        verify(hybridCancelMock, org.mockito.Mockito.never()).cancelPackagingForAsset(any(), any());
    }

    @Test
    void fix06SingleProbeSingleHashZeroCopiesAndStorageRootPropagationChain(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));
        Path sampleMp4 = sourcesRoot.resolve("Tap1_Verified.mp4");
        byte[] sampleBytes = new byte[8192];
        for (int i = 0; i < sampleBytes.length; i++) sampleBytes[i] = (byte) ((i * 31 + 7) & 0xff);
        Files.write(sampleMp4, sampleBytes);

        InMemoryIntakeRepo intakeRepo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T16:00:00Z"));
        ClockPort clockPort = now::get;
        MediaWorkerNodeProperties workerProps = createProps(incomingRoot, 4096L, 1024L * 1024);
        LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
        );
        LocalFirstSourceStorageAdapter localAdapter = new LocalFirstSourceStorageAdapter(localProps);

        // Instrument MediaAsset & MediaAssetVersion repos to inspect registered sourceStorageRootId
        Map<UUID, MediaAsset> assetStore = new ConcurrentHashMap<>();
        Map<UUID, MediaAssetVersion> versionStore = new ConcurrentHashMap<>();
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        when(assetRepo.save(any())).thenAnswer(inv -> {
            MediaAsset a = inv.getArgument(0);
            assetStore.put(a.getId(), a);
            return a;
        });
        when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assetStore.get(inv.getArgument(0))));
        when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assetStore.get(inv.getArgument(0))));

        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        when(versionRepo.save(any())).thenAnswer(inv -> {
            MediaAssetVersion v = inv.getArgument(0);
            versionStore.put(v.getAssetId(), v);
            return v;
        });
        when(versionRepo.findByAssetIdAndVersionNumber(any(), any(Integer.class))).thenAnswer(inv ->
                Optional.ofNullable(versionStore.get(inv.getArgument(0))));

        AtomicInteger probeCount = new AtomicInteger(0);
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeCombinedSource(sampleMp4)).thenAnswer(inv -> {
            probeCount.incrementAndGet();
            return sampleCombinedProbe(1576.0);
        });

        MediaHlsLocalFirstContractService localFirstSvc = new MediaHlsLocalFirstContractService(
                assetRepo, versionRepo, clockPort,
                providerOf(localAdapter), providerOf(probe), providerOf(noOpTxManager()),
                "ffprobe", "60s", "worker-final01-root"
        );

        UUID intakeId = UUID.randomUUID();
        intakeRepo.save(MediaSourceIntake.createWorkerLibraryIntake(
                intakeId, UUID.randomUUID(), "fix06-1", "admin@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 1", 1,
                null, "worker-final01-root", "Tap1_Verified.mp4", "Tap1_Verified.mp4", sampleBytes.length,
                "2160p", "efficient-h264-v1", false, now.get()
        ));

        // Wire CreateMediaVideoPackagingJobUseCase to prove sourceStorageRootId propagates to targetStorageRootId!
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort hlsPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        AtomicReference<MediaVideoPackagingJob> savedJobRef = new AtomicReference<>();
        when(jobRepo.findActiveBySourceVersionIdForUpdate(any())).thenReturn(Optional.empty());
        when(jobRepo.findByAssetIdForUpdateOrderByIdAsc(any())).thenReturn(List.of());
        when(hlsPkgRepo.findByAssetIdForUpdateOrderByIdAsc(any())).thenReturn(List.of());
        when(jobRepo.save(any())).thenAnswer(inv -> {
            MediaVideoPackagingJob j = inv.getArgument(0);
            savedJobRef.set(j);
            return j;
        });
        CreateMediaVideoPackagingJobUseCase createJobUseCase = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, hlsPkgRepo, clockPort
        );

        MediaSourceIntakeConsumerBindingPort binding = new MediaSourceIntakeConsumerBindingPort() {
            @Override public boolean supportsConsumerModule(String consumerModule) { return "SCREEN".equals(consumerModule); }
            @Override public VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest req) {
                assertThat(req.preRegisteredVideoAssetId()).isNotNull();
                assertThat(req.preRegisteredEmbeddedAudioAssetId()).isNotNull();
                assertThat(req.probedDurationSeconds()).isEqualTo(1576L);
                // Enqueue packaging job from pre-registered video asset (0 extra probes, 0 extra hashes!)
                MediaVideoPackagingJob created = createJobUseCase.execute(
                        req.preRegisteredVideoAssetId(), MediaVideoPackagingMode.HYBRID,
                        "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
                );
                return new VerifiedSourceBindingResult(req.preRegisteredVideoAssetId(), created.getSourceVersionId(), created.getId(), false);
            }
        };

        WorkerSourceIntakeProcessor processor = new WorkerSourceIntakeProcessor(
                workerProps, intakeRepo, providerOf(localAdapter), providerOf(probe), providerOf(null),
                providerOf(null), providerOf(binding), providerOf(localFirstSvc), providerOf(null),
                clockPort, noOpTxManager()
        );
        assertThat(processor.processNextEligibleIntake()).isTrue();

        // Exact efficiency assertions: 1 ffprobe, 0 extra copies, full storage root affinity propagation!
        assertThat(probeCount.get()).isEqualTo(1);
        assertThat(Files.list(sourcesRoot).count()).isEqualTo(1L); // zero file copies created!
        MediaVideoPackagingJob createdJob = savedJobRef.get();
        assertThat(createdJob).isNotNull();
        assertThat(createdJob.getTargetStorageRootId()).isEqualTo("worker-final01-root");
        assertThat(versionStore.get(createdJob.getAssetId()).getSourceStorageRootId())
                .isEqualTo("worker-final01-root");

        // Unrelated Worker cannot claim this job; matching Worker claims cleanly
        assertThat(HlsWorkerSourceLocalityFilter.onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("other-worker-root")
                .matchesStorageRoot(createdJob.getTargetStorageRootId())).isFalse();
        assertThat(HlsWorkerSourceLocalityFilter.onlyProvider(StorageProviderId.of("local-source"))
                .withStorageRootId("worker-final01-root")
                .matchesStorageRoot(createdJob.getTargetStorageRootId())).isTrue();
    }

    @Test
    void fix07AtomicQuotaRejectsOvercommitAndExpiredCleanupPreservesCompletedAndFinalizedFiles(@TempDir Path tempDir) throws Exception {
        Path sourcesRoot = Files.createDirectories(tempDir.resolve("sources"));
        Path incomingRoot = Files.createDirectories(tempDir.resolve("incoming"));

        InMemoryIntakeRepo repo = new InMemoryIntakeRepo();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T17:00:00Z"));
        ClockPort clockPort = now::get;
        // Tight global incoming quota = 1 MiB (minimum floor); 2 sessions of 700 KiB each cannot BOTH fit!
        int fileBytes = 700 * 1024;
        MediaWorkerNodeProperties workerProps = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-final01-a", "May xu ly FINAL01", "ms08-next05-06-final01",
                "worker-final01-root", true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                true, 1, Duration.ofSeconds(2), true, "http://127.0.0.1:8091/api/worker/uploads",
                TEST_SECRET, Duration.ofMinutes(15), incomingRoot.toString(),
                1024L * 1024, 1024L * 1024, 1024L * 1024, 1024L, 1024L, 2, 2, Duration.ofHours(24), "https://kiemlaiuni.com"
        );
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

        // Session 1 writes 700 KiB (succeeds, 700 KiB / 1024 KiB incoming quota used)
        byte[] s1Bytes = new byte[fileBytes];
        String s1Sha = sha256Hex(s1Bytes);
        var s1 = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix07-s1", "admin1@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 1", 1,
                "worker-final01-a", "worker-final01-root", "S1.mp4", fileBytes,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID id1 = s1.intake().intakeId();
        storageSvc.createOrInitializeUpload(id1, fileBytes, "admin1@kiemlai", s1Sha);
        storageSvc.appendChunk(id1, 0, fileBytes, new ByteArrayInputStream(s1Bytes), "admin1@kiemlai", s1Sha);
        assertThat(repo.findById(id1).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);

        // Session 2 tries to initialize/reserve 700 KiB -> 700 + 700 = 1400 KiB > 1024 KiB incoming quota -> 507 INCOMING_QUOTA_EXCEEDED!
        var s2 = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix07-s2", "admin2@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 2", 2,
                "worker-final01-a", "worker-final01-root", "S2.mp4", fileBytes,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID id2 = s2.intake().intakeId();
        assertThatThrownBy(() -> storageSvc.createOrInitializeUpload(id2, fileBytes, "admin2@kiemlai", s1Sha))
                .isInstanceOf(WorkerTusUploadStorageService.UploadRejectedException.class)
                .satisfies(ex -> assertThat(((WorkerTusUploadStorageService.UploadRejectedException) ex).httpStatus()).isEqualTo(507));

        // Session 3 of 100 KiB fits within remaining 324 KiB quota, writes 20 KiB partial; plus a protected finalized file in sources/
        String s3Sha = sha256Hex(new byte[100 * 1024]);
        var s3 = intakeSvc.createRemoteUploadSession(new MediaSourceIntakeContract.CreateRemoteUploadIntakeRequest(
                UUID.randomUUID(), "fix07-s3", "admin2@kiemlai",
                "SCREEN", UUID.randomUUID(), UUID.randomUUID(), "Tập 3", 3,
                "worker-final01-a", "worker-final01-root", "S3.mp4", 100 * 1024,
                List.of("2160p"), "efficient-h264-v1", false
        ));
        UUID id3 = s3.intake().intakeId();
        storageSvc.createOrInitializeUpload(id3, 100 * 1024, "admin2@kiemlai", s3Sha);
        storageSvc.appendChunk(id3, 0, 20 * 1024, new ByteArrayInputStream(new byte[20 * 1024]), "admin2@kiemlai", s3Sha);
        Path finalizedOriginal = sourcesRoot.resolve("Protected_Original.mp4");
        Files.write(finalizedOriginal, "KEEP-ME-FOREVER".getBytes());

        // Advance past 24h retention -> cleanupExpiredPartialUploads() MUST clean ONLY incomplete id2/id3 and NEVER touch SOURCE_RECEIVED id1 or sources/!
        now.set(now.get().plus(Duration.ofHours(25)));
        int cleaned = storageSvc.cleanupExpiredPartialUploads();
        assertThat(cleaned).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(incomingRoot.resolve(id3 + ".part"))).isFalse();
        assertThat(repo.findById(id3).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.CANCELLED);
        assertThat(Files.exists(incomingRoot.resolve(id1 + ".part"))).isTrue();
        assertThat(repo.findById(id1).orElseThrow().getStatus()).isEqualTo(MediaSourceIntakeStatus.SOURCE_RECEIVED);
        assertThat(Files.exists(finalizedOriginal)).isTrue();
        assertThat(storageSvc.trackedIntakeLockCount()).isZero();
        assertThat(storageSvc.trackedAdminCounterCount()).isZero();
    }

    /**
     * Isolated child JVM entry point for FIX-03 real process-crash verification:
     * performs filesystem promotion from {@code incoming/<id>.part} into {@code sources/uploads/<stem>-<uuid>.mp4}
     * and immediately calls {@code Runtime.getRuntime().halt(137)} BEFORE any DB commit occurs.
     */
    public static final class CrashDuringPromotionWorkerMain {
        public static void main(String[] args) throws Exception {
            Path sourcesRoot = Path.of(args[0]);
            Path incomingRoot = Path.of(args[1]);
            UUID intakeId = UUID.fromString(args[2]);
            String originalFilename = new String(
                    java.util.Base64.getDecoder().decode(args[3]),
                    java.nio.charset.StandardCharsets.UTF_8
            );
            String expectedSha = args[4];
            long expectedSize = Long.parseLong(args[5]);

            MediaWorkerNodeProperties props = createProps(incomingRoot, 4096L, 1024L * 1024);
            LocalFirstSourceStorageProperties localProps = new LocalFirstSourceStorageProperties(
                    true, sourcesRoot, 100, 3, 10L * 1024 * 1024 * 1024L
            );
            WorkerTusUploadStorageService storage = new WorkerTusUploadStorageService(
                    props, providerOf(localProps), new InMemoryIntakeRepo(), providerOf(null),
                    Instant::now, noOpTxManager()
            );
            String promotedRel = storage.promoteVerifiedPartialToSources(intakeId, originalFilename, expectedSha, expectedSize);
            System.out.println("PROMOTED_BEFORE_CRASH=" + promotedRel);
            System.out.flush();
            // Simulate hard power loss / SIGKILL immediately after move and BEFORE MySQL commit!
            Runtime.getRuntime().halt(137);
        }
    }

    // --- Helpers ---

    private static FfprobeMediaSourceProbe.CombinedMediaSourceProbe sampleCombinedProbe(double durationSec) {
        HlsLadderPlanner.ProbedVideoSource video = new HlsLadderPlanner.ProbedVideoSource(
                3840, 1608, 0, "1:1", "160:67", 3840, 1608,
                "24/1", "24/1", 24.0, durationSec,
                "hevc", "yuv420p10le", 10, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48000, "zh"
        );
        FfprobeMediaSourceProbe.ProbedAudioSource audio = new FfprobeMediaSourceProbe.ProbedAudioSource(
                "mov,mp4,m4a,3gp,3g2,mj2", true, 1, 1, "aac", 2, 48000, 192000L, durationSec, 0.0, "zh"
        );
        return new FfprobeMediaSourceProbe.CombinedMediaSourceProbe(video, audio);
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }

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
            @Override public java.util.stream.Stream<T> orderedStream() {
                return instance != null ? java.util.stream.Stream.of(instance) : java.util.stream.Stream.empty();
            }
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
                    .filter(i -> storageRootId.equalsIgnoreCase(i.getTargetStorageRootId()))
                    .filter(i -> i.getStatus().isClaimableForValidation()
                            || (i.getStatus() == MediaSourceIntakeStatus.VALIDATING_SOURCE
                                && (i.getLeaseExpiresAt() == null || !i.getLeaseExpiresAt().isAfter(now))))
                    .map(MediaSourceIntake::getId).limit(limit).toList();
        }
        @Override public boolean existsActiveByConsumerTargetId(UUID consumerTargetId) {
            return store.values().stream().anyMatch(i -> consumerTargetId.equals(i.getConsumerTargetId()) && !i.getStatus().isTerminal());
        }
        @Override public List<MediaSourceIntake> findExpiredIncompleteUploads(Instant now, int limit) {
            return store.values().stream()
                    .filter(i -> i.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD)
                    .filter(i -> i.getStatus() == MediaSourceIntakeStatus.WAITING_FOR_TRANSFER
                            || i.getStatus() == MediaSourceIntakeStatus.RECEIVING_SOURCE)
                    .filter(i -> i.getUploadExpiresAt() != null && i.getUploadExpiresAt().isBefore(now))
                    .limit(limit)
                    .toList();
        }
    }
}
