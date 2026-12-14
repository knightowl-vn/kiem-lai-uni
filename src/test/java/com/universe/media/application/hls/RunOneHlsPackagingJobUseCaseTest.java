package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetCandidate;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackagePurgeCandidate;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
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
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MS-08 HLS-2B3B2: RunOneHlsPackagingJobUseCase Cancellation, Deadline & Shutdown Tests")
class RunOneHlsPackagingJobUseCaseTest {

    private static final Instant T0 = Instant.parse("2026-11-22T12:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId OUTPUT_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final String OUTPUT_BUCKET = "kiemlai-hls-priv";
    private static final byte[] SOURCE_BYTES = "worker-runtime-source-mp4-bytes".getBytes(StandardCharsets.UTF_8);
    private static final ContentHash SOURCE_HASH = sha256(SOURCE_BYTES);

    private static ContentHash sha256(byte[] data) {
        try {
            return ContentHash.of(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(data)
            ).toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class SimpleAdmissionPort implements HlsWorkerAdmissionPort {
        private final Semaphore sem = new Semaphore(1, true);
        private final AtomicInteger releaseCalls = new AtomicInteger(0);

        @Override public AdmissionDecision tryAcquire() {
            if (!sem.tryAcquire()) {
                return AdmissionDecision.rejected("CONCURRENCY_LIMIT_REACHED", "busy");
            }
            AtomicBoolean released = new AtomicBoolean(false);
            return AdmissionDecision.admitted(new AdmissionLease() {
                @Override public void release() {
                    if (released.compareAndSet(false, true)) {
                        releaseCalls.incrementAndGet();
                        sem.release();
                    }
                }
                @Override public boolean isReleased() { return released.get(); }
            });
        }
        @Override public int availablePermits() { return sem.availablePermits(); }
        @Override public int maxConcurrentPermits() { return 1; }
        int releaseCalls() { return releaseCalls.get(); }
    }

    private static final class InMemoryStores {
        final Map<UUID, MediaAsset> assets = new HashMap<>();
        final Map<UUID, MediaAssetVersion> versions = new HashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new HashMap<>();
        final Map<UUID, MediaVideoHlsPackage> packages = new HashMap<>();
        final AtomicReference<Instant> clock = new AtomicReference<>(T0);
        final ClockPort clockPort = clock::get;

        final MediaAssetRepositoryPort assetRepo = new MediaAssetRepositoryPort() {
            @Override public MediaAsset save(MediaAsset a) { assets.put(a.getId(), a); return a; }
            @Override public Optional<MediaAsset> findById(UUID id) { return Optional.ofNullable(assets.get(id)); }
            @Override public Optional<MediaAsset> findByIdForUpdate(UUID id) { return findById(id); }
            @Override public void deleteById(UUID id) { assets.remove(id); }
            @Override public List<MediaAsset> findExpiredDeleted(Instant c, int l) { return List.of(); }
            @Override public List<MediaAssetCandidate> findActiveByClientTagKeyset(
                    String c, Instant u, Instant l, UUID i, int lim) { return List.of(); }
        };

        final MediaAssetVersionRepositoryPort versionRepo = new MediaAssetVersionRepositoryPort() {
            @Override public MediaAssetVersion save(MediaAssetVersion v) { versions.put(v.getId(), v); return v; }
            @Override public Optional<MediaAssetVersion> findByAssetIdAndVersionNumber(UUID assetId, int ver) {
                return versions.values().stream()
                        .filter(v -> v.getAssetId().equals(assetId) && v.getVersionNumber() == ver)
                        .findFirst();
            }
            @Override public boolean existsByStorageLocation(StorageLocation loc) { return false; }
            @Override public List<MediaAssetVersion> findAllByAssetId(UUID assetId) {
                return versions.values().stream().filter(v -> v.getAssetId().equals(assetId)).toList();
            }
            @Override public void deleteByAssetId(UUID assetId) {}
            @Override public List<MediaAssetVersion> findByContentHash(ContentHash h) { return List.of(); }
        };

        final MediaVideoPackagingJobRepositoryPort jobRepo = new MediaVideoPackagingJobRepositoryPort() {
            @Override public MediaVideoPackagingJob save(MediaVideoPackagingJob job) {
                jobs.put(job.getId(), job);
                return job;
            }
            @Override public Optional<MediaVideoPackagingJob> findById(UUID id) { return Optional.ofNullable(jobs.get(id)); }
            @Override public Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id) { return findById(id); }
            @Override public Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID svId) { return Optional.empty(); }
            @Override public Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID svId) { return Optional.empty(); }
            @Override public List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
                return jobs.values().stream().filter(j -> j.getAssetId().equals(assetId))
                        .sorted(Comparator.comparing(j -> j.getId().toString())).toList();
            }
            @Override public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit) {
                return jobs.values().stream()
                        .filter(j -> j.isClaimableAt(now))
                        .limit(limit)
                        .map(j -> new MediaVideoPackagingJobCandidate(j.getId(), j.getAssetId()))
                        .toList();
            }
            @Override public synchronized int updateHeartbeatIfLeaseMatches(
                    UUID jobId, String owner, long gen, Instant now, Instant hbAt, Instant expiresAt, Instant updatedAt) {
                MediaVideoPackagingJob job = jobs.get(jobId);
                if (job == null
                        || job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                        || job.getLeaseGeneration() != gen
                        || !owner.equals(job.getLeaseOwner())
                        || !job.isLeaseActiveAt(now)) {
                    return 0;
                }
                MediaVideoPackagingJob updated = MediaVideoPackagingJob.rehydrate(
                        job.getId(), job.getAssetId(), job.getSourceVersionId(), job.getSourceVersionNumber(),
                        job.getStatus(), job.getLeaseGeneration(), job.getCurrentPackageId(), job.getAttemptCount(),
                        job.getMaxAttempts(), job.getLeaseOwner(), expiresAt, hbAt, job.getNextAttemptAt(),
                        job.getLastError(), job.getCreatedAt(), updatedAt, job.getCompletedAt(), job.getPersistenceVersion()
                );
                jobs.put(jobId, updated);
                return 1;
            }
            @Override public boolean existsByAssetId(UUID assetId) { return false; }
        };

        final MediaVideoHlsPackageRepositoryPort pkgRepo = new MediaVideoHlsPackageRepositoryPort() {
            @Override public MediaVideoHlsPackage save(MediaVideoHlsPackage pkg) {
                packages.put(pkg.getId(), pkg);
                return pkg;
            }
            @Override public Optional<MediaVideoHlsPackage> findById(UUID id) { return Optional.ofNullable(packages.get(id)); }
            @Override public Optional<MediaVideoHlsPackage> findByIdForUpdate(UUID id) { return findById(id); }
            @Override public Optional<MediaVideoHlsPackage> findReadyBySourceVersionId(UUID svId) { return Optional.empty(); }
            @Override public Optional<MediaVideoHlsPackage> findCurrentReadyByAssetId(UUID assetId) { return Optional.empty(); }
            @Override public List<MediaVideoHlsPackage> findBySourceVersionIdForUpdateOrderByIdAsc(UUID svId) {
                return packages.values().stream().filter(p -> p.getSourceVersionId().equals(svId)).toList();
            }
            @Override public List<MediaVideoHlsPackage> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) { return List.of(); }
            @Override public List<MediaVideoHlsPackage> findByAssetId(UUID assetId) { return List.of(); }
            @Override public List<MediaVideoHlsPackagePurgeCandidate> findPurgeEligibleCandidates(Instant n, int l) { return List.of(); }
            @Override public boolean existsByAssetId(UUID assetId) { return false; }
        };

        final PlatformTransactionManager txManager = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        };

        ClaimMediaVideoPackagingJobUseCase claimUseCase() {
            return new ClaimMediaVideoPackagingJobUseCase(assetRepo, jobRepo, pkgRepo, clockPort, txManager);
        }

        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase() {
            return new HeartbeatMediaVideoPackagingJobUseCase(jobRepo, clockPort);
        }

        CancelOrSupersedeMediaVideoPackagingUseCase cancelUseCase() {
            com.universe.media.application.ports.storage.MediaHlsTrackPackagePort emptyTrackPkgPort =
                    org.mockito.Mockito.mock(com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.class);
            org.mockito.Mockito.lenient()
                    .when(emptyTrackPkgPort.findByAssetIdForUpdateOrderByIdAsc(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(List.of());
            return new CancelOrSupersedeMediaVideoPackagingUseCase(assetRepo, jobRepo, pkgRepo, emptyTrackPkgPort, clockPort);
        }

        ProcessClaimedHlsPackagingLeaseUseCase coreUseCase(
                MediaVideoSourceDownloadPort dl,
                HlsLocalPackagingPort pkg,
                HlsPackageArtifactStoragePort st
        ) {
            return new ProcessClaimedHlsPackagingLeaseUseCase(
                    new ResolveMediaVideoSourceSnapshotUseCase(assetRepo, versionRepo),
                    dl,
                    pkg,
                    st,
                    new CompleteVerifiedHlsPackagingUseCase(assetRepo, jobRepo, pkgRepo, clockPort),
                    new FailMediaVideoPackagingJobUseCase(assetRepo, jobRepo, pkgRepo, clockPort),
                    OUTPUT_PROVIDER,
                    OUTPUT_BUCKET,
                    HlsPackagingArtifactLimits.defaults()
            );
        }
    }

    private static UUID seedPendingJob(InMemoryStores stores) {
        UUID assetId = UUID.randomUUID();
        UUID v1Id = UUID.randomUUID();
        stores.assets.put(assetId, MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, T0));
        stores.versions.put(v1Id, MediaAssetVersion.create(
                v1Id, assetId, 1,
                new StorageLocation(SOURCE_PROVIDER, StorageKey.of("videos/" + assetId + "/v1.mp4")),
                null, SOURCE_HASH, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"),
                (long) SOURCE_BYTES.length, "v1.mp4", T0
        ));
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(UUID.randomUUID(), assetId, v1Id, 1, 3, T0);
        stores.jobs.put(job.getId(), job);
        return job.getId();
    }

    private static HlsWorkerRuntimePolicy testPolicy(
            String workerId,
            Duration lease,
            Duration heartbeat,
            Duration maxAttempt,
            Duration shutdownGrace
    ) {
        return new HlsWorkerRuntimePolicy(
                workerId, 1, lease, heartbeat,
                HlsWorkerRuntimePolicy.recommendedSafetyMargin(lease, heartbeat),
                maxAttempt, shutdownGrace,
                OUTPUT_PROVIDER, OUTPUT_BUCKET, 6
        );
    }

    private static DownloadedSourceScope simpleSourceScope(Path file, MediaVideoSourceSnapshot snap) {
        return new DownloadedSourceScope() {
            private boolean closed = false;
            @Override public Path sourceFile() { return file; }
            @Override public MediaVideoSourceSnapshot snapshot() { return snap; }
            @Override public ContentHash verifiedSha256() { return SOURCE_HASH; }
            @Override public long verifiedSizeBytes() { return SOURCE_BYTES.length; }
            @Override public boolean isClosed() { return closed; }
            @Override public void close() throws IOException {
                closed = true;
                Files.deleteIfExists(file);
            }
        };
    }

    private static PreparedHlsPackageScope simplePreparedScope(
            PrepareLocalHlsPackageCommand cmd,
            AtomicBoolean activePinReleased,
            AtomicBoolean closeWhilePinOpenAttempted
    ) {
        HlsPackageIdentity id = HlsPackageIdentity.ofCanonical(
                cmd.assetId(), cmd.sourceVersionNumber(), cmd.packageUuid(), cmd.outputProviderId()
        );
        Map<StorageKey, byte[]> map = new HashMap<>();
        HlsArtifactDescriptor d1 = desc(id, "video/720p/init_0.mp4", HlsArtifactType.INIT_SEGMENT,
                MimeType.of("video/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "i0".getBytes(StandardCharsets.UTF_8), map);
        HlsArtifactDescriptor d2 = desc(id, "video/720p/seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT,
                MimeType.of("video/iso.segment"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "s0".getBytes(StandardCharsets.UTF_8), map);
        HlsArtifactDescriptor d3 = desc(id, "video/720p/playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST,
                MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, "#EXTM3U\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8), map);
        HlsArtifactDescriptor d4 = desc(id, "master.m3u8", HlsArtifactType.MASTER_MANIFEST,
                MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_3_MASTER_MANIFEST, "#EXTM3U\n#EXT-X-VERSION:7\n".getBytes(StandardCharsets.UTF_8), map);
        HlsExpectedArtifactManifest manifest = new HlsExpectedArtifactManifest(id, List.of(d1, d2, d3, d4), "[{\"label\":\"720p\"}]");
        AtomicBoolean closed = new AtomicBoolean(false);
        HlsArtifactStreamSource streamSource = new HlsArtifactStreamSource() {
            @Override public ActiveUploadScope openUploadScope() {
                return new ActiveUploadScope() {
                    @Override public boolean isCloseRequested() { return closed.get(); }
                    @Override public void close() { activePinReleased.set(true); }
                };
            }
            @Override public InputStream openArtifactStream(StorageKey key) {
                return new ByteArrayInputStream(map.get(key));
            }
            @Override public <T> T withArtifactStream(StorageKey key, ArtifactStreamReader<T> r) throws IOException {
                byte[] b = map.get(key);
                return r.read(new ByteArrayInputStream(b), b.length);
            }
            @Override public void close() {}
        };
        return new PreparedHlsPackageScope() {
            @Override public HlsExpectedArtifactManifest expectedManifest() { return manifest; }
            @Override public HlsArtifactStreamSource artifactStreamSource() { return streamSource; }
            @Override public int segmentDurationSeconds() { return cmd.segmentDurationSeconds(); }
            @Override public long totalSizeBytes() { return manifest.totalSizeBytes(); }
            @Override public int objectCount() { return manifest.objectCount(); }
            @Override public boolean isClosed() { return closed.get(); }
            @Override public void close() {
                if (!activePinReleased.get()) {
                    closeWhilePinOpenAttempted.set(true);
                }
                closed.set(true);
            }
        };
    }

    private static HlsArtifactDescriptor desc(
            HlsPackageIdentity id,
            String rel,
            HlsArtifactType type,
            MimeType mime,
            HlsUploadStage stage,
            byte[] bytes,
            Map<StorageKey, byte[]> map
    ) {
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(id.basePrefix(), rel);
        map.put(key, bytes);
        return new HlsArtifactDescriptor(rel, key, bytes.length, sha256(bytes), type, mime, stage);
    }

    private static HlsUploadedPackageVerification validVerification(HlsPackageUploadCommand cmd, Instant now) {
        HlsExpectedArtifactManifest m = cmd.expectedManifest();
        return HlsUploadedPackageVerification.fromRemoteVerification(
                cmd.bucketName(),
                m,
                new HlsUploadedPackageVerification.RemoteVerificationEvidence(
                        HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                        true, true, true, 1 + m.stage2MediaPlaylists().size() + 1,
                        m.masterManifestSha256(), m.totalSizeBytes(), m.objectCount(), now
                )
        );
    }

    @Test
    @DisplayName("15.4 Tests 29-39: Active cancellation across download, ffprobe/encode/inventory, upload/verify, and pre-READY propagates interrupt cleanly")
    void activeCancellationAcrossAllLongRunningStages(@TempDir Path tmp) throws Exception {
        for (String cancelStage : List.of("download", "encode", "upload", "verify-complete")) {
            InMemoryStores stores = new InMemoryStores();
            UUID jobId = seedPendingJob(stores);
            SimpleAdmissionPort admission = new SimpleAdmissionPort();
            Path srcFile = Files.write(tmp.resolve("src-" + cancelStage + ".mp4"), SOURCE_BYTES);

            CountDownLatch enteredTargetStage = new CountDownLatch(1);
            CountDownLatch allowStageAdvance = new CountDownLatch(1);
            AtomicBoolean interruptedObserved = new AtomicBoolean(false);
            AtomicBoolean pinReleased = new AtomicBoolean(true);
            AtomicBoolean closeWhilePinned = new AtomicBoolean(false);

            MediaVideoSourceDownloadPort dl = snap -> {
                if ("download".equals(cancelStage)) {
                    enteredTargetStage.countDown();
                    try {
                        allowStageAdvance.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        interruptedObserved.set(true);
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("download interrupted", ie);
                    }
                }
                return simpleSourceScope(srcFile, snap);
            };
            HlsLocalPackagingPort pkg = cmd -> {
                if ("encode".equals(cancelStage)) {
                    enteredTargetStage.countDown();
                    try {
                        allowStageAdvance.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        interruptedObserved.set(true);
                        Thread.currentThread().interrupt();
                        throw new HlsLocalPackagingException("ffmpeg interrupted", ie);
                    }
                }
                return simplePreparedScope(cmd, pinReleased, closeWhilePinned);
            };
            HlsPackageArtifactStoragePort st = new HlsPackageArtifactStoragePort() {
                @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                    if ("upload".equals(cancelStage)) {
                        pinReleased.set(false);
                        enteredTargetStage.countDown();
                        try {
                            allowStageAdvance.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            interruptedObserved.set(true);
                            Thread.currentThread().interrupt();
                            pinReleased.set(true);
                            throw new RuntimeException("upload interrupted", ie);
                        }
                    } else if ("verify-complete".equals(cancelStage)) {
                        HlsUploadedPackageVerification v = validVerification(cmd, T0.plusSeconds(1));
                        enteredTargetStage.countDown();
                        try {
                            allowStageAdvance.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            interruptedObserved.set(true);
                            Thread.currentThread().interrupt();
                        }
                        return v;
                    }
                    return validVerification(cmd, T0.plusSeconds(1));
                }
                @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) {
                    throw new AssertionError();
                }
                @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {
                    throw new AssertionError("No purge allowed");
                }
            };

            RunOneHlsPackagingJobUseCase runOne = new RunOneHlsPackagingJobUseCase(
                    admission,
                    stores.claimUseCase(),
                    stores.heartbeatUseCase(),
                    stores.coreUseCase(dl, pkg, st),
                    testPolicy("cancel-worker", Duration.ofSeconds(10), Duration.ofMillis(20), Duration.ofSeconds(30), Duration.ofSeconds(2)),
                    stores.clockPort
            );

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<HlsWorkerRunOutcome> future = pool.submit(runOne::runOnce);
                assertThat(enteredTargetStage.await(5, TimeUnit.SECONDS)).isTrue();

                // Cancel job in DB (simulating replace/delete/archive) -> next heartbeat returns false -> interrupts active thread!
                stores.cancelUseCase().cancelAllForAssetDeletion(
                        stores.jobs.get(jobId).getAssetId(),
                        "cancelled mid-" + cancelStage
                );
                if ("verify-complete".equals(cancelStage)) {
                    allowStageAdvance.countDown();
                }

                HlsWorkerRunOutcome outcome = future.get(5, TimeUnit.SECONDS);
                assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
                assertThat(outcome.safelyDrained()).isTrue();
                assertThat(stores.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
                assertThat(stores.packages.values())
                        .allSatisfy(p -> assertThat(p.getStatus()).isNotEqualTo(MediaVideoHlsPackageStatus.READY));
                assertThat(admission.availablePermits()).isEqualTo(1);
                if (!"verify-complete".equals(cancelStage)) {
                    assertThat(interruptedObserved.get()).isTrue();
                }
                assertThat(closeWhilePinned.get()).isFalse();
            } finally {
                allowStageAdvance.countDown();
                pool.shutdownNow();
                runOne.shutdown();
            }
        }
    }

    @Test
    @DisplayName("15.5 Tests 40-46: Attempt deadline enforced even with succeeding heartbeats; stage failure with live lease stays TRANSIENT_FAILURE")
    void attemptDeadlineCannotBeBypassedByHeartbeatsAndDistinguishesStageTimeout(@TempDir Path tmp) throws Exception {
        // #40 & #44: Overall deadline (90ms) fires during download even though heartbeats every 15ms succeed!
        InMemoryStores stores = new InMemoryStores();
        UUID jobId = seedPendingJob(stores);
        SimpleAdmissionPort admission = new SimpleAdmissionPort();
        Path srcFile = Files.write(tmp.resolve("src-deadline.mp4"), SOURCE_BYTES);

        CountDownLatch inDownload = new CountDownLatch(1);
        CountDownLatch releaseDownload = new CountDownLatch(1);
        AtomicBoolean interruptedInDownload = new AtomicBoolean(false);

        MediaVideoSourceDownloadPort blockingDl = snap -> {
            inDownload.countDown();
            try {
                releaseDownload.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                interruptedInDownload.set(true);
                Thread.currentThread().interrupt();
                throw new RuntimeException("interrupted on attempt deadline", ie);
            }
            return simpleSourceScope(srcFile, snap);
        };

        RunOneHlsPackagingJobUseCase deadlineRun = new RunOneHlsPackagingJobUseCase(
                admission,
                stores.claimUseCase(),
                stores.heartbeatUseCase(),
                stores.coreUseCase(blockingDl, cmd -> { throw new AssertionError(); }, new HlsPackageArtifactStoragePort() {
                    @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                    @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                    @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                }),
                testPolicy("deadline-wrk", Duration.ofSeconds(10), Duration.ofMillis(15), Duration.ofMillis(90), Duration.ofSeconds(2)),
                stores.clockPort
        );

        try {
            HlsWorkerRunOutcome timedOutOutcome = deadlineRun.runOnce();
            assertThat(inDownload.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(timedOutOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.ATTEMPT_TIMED_OUT);
            assertThat(timedOutOutcome.safelyDrained()).isTrue();
            assertThat(interruptedInDownload.get()).isTrue();
            assertThat(timedOutOutcome.heartbeatSuccessCount()).isGreaterThanOrEqualTo(1);
            assertThat(stores.packages.values())
                    .allSatisfy(p -> assertThat(p.getStatus()).isNotEqualTo(MediaVideoHlsPackageStatus.READY));
            assertThat(admission.availablePermits()).isEqualTo(1);
        } finally {
            releaseDownload.countDown();
            deadlineRun.shutdown();
        }

        // #46: Stage-level exception while lease & attempt deadline remain valid -> TRANSIENT_FAILURE (retryable)
        InMemoryStores transientStores = new InMemoryStores();
        UUID tjId = seedPendingJob(transientStores);
        RunOneHlsPackagingJobUseCase transientRun = new RunOneHlsPackagingJobUseCase(
                new SimpleAdmissionPort(),
                transientStores.claimUseCase(),
                transientStores.heartbeatUseCase(),
                transientStores.coreUseCase(
                        snap -> { throw new HlsLocalPackagingException("ffmpeg transient IO error"); },
                        cmd -> { throw new AssertionError(); },
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("stage-err-wrk", Duration.ofSeconds(10), Duration.ofMillis(20), Duration.ofMinutes(5), Duration.ofSeconds(2)),
                transientStores.clockPort
        );
        try {
            HlsWorkerRunOutcome out = transientRun.runOnce();
            assertThat(out.status()).isEqualTo(HlsWorkerRuntimeStatus.TRANSIENT_FAILURE);
            assertThat(transientStores.jobs.get(tjId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        } finally {
            transientRun.shutdown();
        }
    }

    @Test
    @DisplayName("15.6 Tests 47-59: Graceful shutdown, unresponsive I/O produces NOT_SAFELY_DRAINED retaining permit until unwind, idempotent shutdown")
    void shutdownGraceUnresponsiveDrainAndPermitRetention(@TempDir Path tmp) throws Exception {
        // #47 & #57 & #59: Idle shutdown idempotency and rejecting subsequent runOnce
        InMemoryStores idleStores = new InMemoryStores();
        RunOneHlsPackagingJobUseCase idleRuntime = new RunOneHlsPackagingJobUseCase(
                new SimpleAdmissionPort(),
                idleStores.claimUseCase(),
                idleStores.heartbeatUseCase(),
                idleStores.coreUseCase(s -> { throw new AssertionError(); }, c -> { throw new AssertionError(); }, new HlsPackageArtifactStoragePort() {
                    @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                    @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                    @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                }),
                testPolicy("idle-wrk", Duration.ofSeconds(10), Duration.ofMillis(20), Duration.ofSeconds(30), Duration.ofMillis(100)),
                idleStores.clockPort
        );
        HlsWorkerShutdownResult s1 = idleRuntime.shutdown();
        HlsWorkerShutdownResult s2 = idleRuntime.shutdown();
        assertThat(s1.safelyDrained()).isTrue();
        assertThat(s2.safelyDrained()).isTrue();
        assertThat(idleRuntime.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED);

        // #54 & #55: Physical thread refuses interrupt beyond shutdownGrace (60ms) -> NOT_SAFELY_DRAINED and permit retained!
        InMemoryStores hungStores = new InMemoryStores();
        seedPendingJob(hungStores);
        SimpleAdmissionPort hungAdmission = new SimpleAdmissionPort();
        Path srcFile = Files.write(tmp.resolve("src-hung.mp4"), SOURCE_BYTES);

        CountDownLatch insideUnresponsiveIo = new CountDownLatch(1);
        CountDownLatch releaseUnresponsiveIo = new CountDownLatch(1);
        CountDownLatch workerActuallyExited = new CountDownLatch(1);

        MediaVideoSourceDownloadPort hungDownload = snap -> {
            insideUnresponsiveIo.countDown();
            while (releaseUnresponsiveIo.getCount() > 0L) {
                try {
                    releaseUnresponsiveIo.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignoredIgnoreInterrupt) {
                    // Simulate blocked uninterruptible network socket I/O!
                }
            }
            workerActuallyExited.countDown();
            return simpleSourceScope(srcFile, snap);
        };

        RunOneHlsPackagingJobUseCase hungRuntime = new RunOneHlsPackagingJobUseCase(
                hungAdmission,
                hungStores.claimUseCase(),
                hungStores.heartbeatUseCase(),
                hungStores.coreUseCase(
                        hungDownload,
                        cmd -> { throw new AssertionError(); },
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("hung-wrk", Duration.ofSeconds(10), Duration.ofMillis(20), Duration.ofSeconds(30), Duration.ofMillis(60)),
                hungStores.clockPort
        );

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HlsWorkerRunOutcome> runFuture = pool.submit(hungRuntime::runOnce);
            assertThat(insideUnresponsiveIo.await(5, TimeUnit.SECONDS)).isTrue();

            HlsWorkerShutdownResult shutdownRes = hungRuntime.shutdown();
            assertThat(shutdownRes.safelyDrained()).isFalse();
            assertThat(shutdownRes.remainingActiveTaskCount()).isEqualTo(1);
            // #55: Admission permit MUST remain held while physical task is still running!
            assertThat(hungAdmission.availablePermits()).isZero();

            HlsWorkerRunOutcome runOutcome = runFuture.get(5, TimeUnit.SECONDS);
            assertThat(runOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(runOutcome.safelyDrained()).isFalse();
            assertThat(hungAdmission.availablePermits()).isZero();

            // Unblock physical I/O -> thread cleans up and releases permit once!
            releaseUnresponsiveIo.countDown();
            assertThat(workerActuallyExited.await(5, TimeUnit.SECONDS)).isTrue();
            long waitPermitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (hungAdmission.availablePermits() == 0 && System.nanoTime() < waitPermitDeadline) {
                Thread.sleep(10L);
            }
            assertThat(hungAdmission.availablePermits()).isEqualTo(1);
        } finally {
            releaseUnresponsiveIo.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Blocker A (A1, A2, A6, A7): Heartbeat rejected during uninterruptible download or upload enters bounded drain immediately instead of waiting 120m")
    void heartbeatRejectedDuringUninterruptibleIoTriggersImmediateBoundedDrain(@TempDir Path tmp) throws Exception {
        for (String stage : List.of("download", "upload")) {
            InMemoryStores stores = new InMemoryStores();
            UUID jobId = seedPendingJob(stores);
            SimpleAdmissionPort admission = new SimpleAdmissionPort();
            Path srcFile = Files.write(tmp.resolve("unint-" + stage + ".mp4"), SOURCE_BYTES);

            CountDownLatch enteredBlockedStage = new CountDownLatch(1);
            CountDownLatch releaseBlockedIo = new CountDownLatch(1);
            CountDownLatch physicalExited = new CountDownLatch(1);
            AtomicReference<HeartbeatMediaVideoPackagingJobUseCase> hbDelegate =
                    new AtomicReference<>(stores.heartbeatUseCase());

            HeartbeatMediaVideoPackagingJobUseCase controlledHb = new HeartbeatMediaVideoPackagingJobUseCase(
                    stores.jobRepo, stores.clockPort
            ) {
                @Override
                public boolean execute(UUID jId, String wId, long gen, Duration ext) {
                    return hbDelegate.get().execute(jId, wId, gen, ext);
                }
            };

            MediaVideoSourceDownloadPort dl = snap -> {
                if ("download".equals(stage)) {
                    enteredBlockedStage.countDown();
                    while (releaseBlockedIo.getCount() > 0L) {
                        try {
                            releaseBlockedIo.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException ignoredUninterruptibleSocket) {
                            // Deliberately ignore interrupt like blocked socket I/O
                        }
                    }
                    physicalExited.countDown();
                    throw new RuntimeException("unblocked after drain timeout");
                }
                return simpleSourceScope(srcFile, snap);
            };
            HlsLocalPackagingPort pkg = cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false));
            HlsPackageArtifactStoragePort st = new HlsPackageArtifactStoragePort() {
                @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                    if ("upload".equals(stage)) {
                        enteredBlockedStage.countDown();
                        while (releaseBlockedIo.getCount() > 0L) {
                            try {
                                releaseBlockedIo.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ignoredUninterruptibleUpload) {
                                // Deliberately ignore interrupt like hung HTTP PUT
                            }
                        }
                        physicalExited.countDown();
                        throw new RuntimeException("unblocked upload");
                    }
                    return validVerification(cmd, T0.plusSeconds(1));
                }
                @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) { throw new AssertionError("No purge"); }
            };

            // Note huge 120-minute maxAttemptDuration vs tiny 60ms shutdownGrace!
            RunOneHlsPackagingJobUseCase runOne = new RunOneHlsPackagingJobUseCase(
                    admission,
                    stores.claimUseCase(),
                    controlledHb,
                    stores.coreUseCase(dl, pkg, st),
                    testPolicy("blocker-a-" + stage, Duration.ofSeconds(30), Duration.ofMillis(15), Duration.ofMinutes(120), Duration.ofMillis(60)),
                    stores.clockPort
            );

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<HlsWorkerRunOutcome> fut = pool.submit(runOne::runOnce);
                assertThat(enteredBlockedStage.await(5, TimeUnit.SECONDS)).isTrue();

                // Force authoritative heartbeat false (simulating lease lost/reclaimed)
                hbDelegate.set(new HeartbeatMediaVideoPackagingJobUseCase(stores.jobRepo, stores.clockPort) {
                    @Override public boolean execute(UUID jId, String wId, long gen, Duration ext) { return false; }
                });

                // Must return NOT_SAFELY_DRAINED within bounded grace (~60ms), NEVER waiting 120m!
                HlsWorkerRunOutcome outcome = fut.get(3, TimeUnit.SECONDS);
                assertThat(outcome.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
                assertThat(outcome.safelyDrained()).isFalse();
                assertThat(outcome.elapsedDuration()).isLessThan(Duration.ofSeconds(3));
                assertThat(outcome.diagnosticReason()).contains("Heartbeat rejected");
                // A6: Permit still held while uninterruptible I/O is alive
                assertThat(admission.availablePermits()).isZero();
                // A7: Zero READY package & job remains LEASED (never mutated with stale failure)
                assertThat(stores.packages.values())
                        .allSatisfy(p -> assertThat(p.getStatus()).isNotEqualTo(MediaVideoHlsPackageStatus.READY));
                assertThat(stores.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.LEASED);

                // Unblock -> permit releases exactly once
                releaseBlockedIo.countDown();
                assertThat(physicalExited.await(5, TimeUnit.SECONDS)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (admission.availablePermits() == 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10L);
                }
                assertThat(admission.availablePermits()).isEqualTo(1);
            } finally {
                releaseBlockedIo.countDown();
                pool.shutdownNow();
                runOne.shutdown();
            }
        }
    }

    @Test
    @DisplayName("Blocker A (A3, A4, A5, A8): Safety deadline expiry & direct thread interrupt start bounded drain; unwind within grace yields STALE_OR_CANCELLED; normal path keeps SUCCESS")
    void leaseDeadlineExceededAndThreadInterruptStartBoundedDrain(@TempDir Path tmp) throws Exception {
        // A3: Confirmed lease safety deadline exceeded via ClockPort while heartbeats fail transiently
        InMemoryStores deadlineStores = new InMemoryStores();
        seedPendingJob(deadlineStores);
        SimpleAdmissionPort dlAdmission = new SimpleAdmissionPort();
        CountDownLatch inDl = new CountDownLatch(1);
        CountDownLatch releaseDl = new CountDownLatch(1);

        HeartbeatMediaVideoPackagingJobUseCase failingHb = new HeartbeatMediaVideoPackagingJobUseCase(
                deadlineStores.jobRepo, deadlineStores.clockPort
        ) {
            @Override public boolean execute(UUID jId, String wId, long gen, Duration ext) {
                throw new RuntimeException("transient DB outage");
            }
        };

        RunOneHlsPackagingJobUseCase rtDeadline = new RunOneHlsPackagingJobUseCase(
                dlAdmission,
                deadlineStores.claimUseCase(),
                failingHb,
                deadlineStores.coreUseCase(
                        snap -> {
                            inDl.countDown();
                            while (releaseDl.getCount() > 0L) {
                                try {
                                    releaseDl.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                }
                            }
                            throw new RuntimeException("done");
                        },
                        cmd -> { throw new AssertionError(); },
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("a3-deadline", Duration.ofSeconds(10), Duration.ofMillis(15), Duration.ofMinutes(120), Duration.ofMillis(60)),
                deadlineStores.clockPort
        );

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HlsWorkerRunOutcome> f = pool.submit(rtDeadline::runOnce);
            assertThat(inDl.await(5, TimeUnit.SECONDS)).isTrue();
            // Advance clock past 10s lease safety deadline without shutdownRequested
            deadlineStores.clock.set(T0.plusSeconds(12));
            HlsWorkerRunOutcome out = f.get(3, TimeUnit.SECONDS);
            assertThat(out.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(out.safelyDrained()).isFalse();
            assertThat(dlAdmission.availablePermits()).isZero();
        } finally {
            releaseDl.countDown();
            pool.shutdownNow();
            rtDeadline.shutdown();
        }

        // A4 & A5: Direct worker thread interruption without shutdownRequested unwinds within grace -> STALE_OR_CANCELLED
        InMemoryStores unwindStores = new InMemoryStores();
        seedPendingJob(unwindStores);
        SimpleAdmissionPort unwindAdmission = new SimpleAdmissionPort();
        AtomicReference<Thread> capturedWorkerThread = new AtomicReference<>();
        CountDownLatch readyToInterrupt = new CountDownLatch(1);
        CountDownLatch releaseOnInterrupt = new CountDownLatch(1);

        RunOneHlsPackagingJobUseCase rtUnwind = new RunOneHlsPackagingJobUseCase(
                unwindAdmission,
                unwindStores.claimUseCase(),
                unwindStores.heartbeatUseCase(),
                unwindStores.coreUseCase(
                        snap -> {
                            capturedWorkerThread.set(Thread.currentThread());
                            readyToInterrupt.countDown();
                            try {
                                releaseOnInterrupt.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException("unwound cleanly inside grace", ie);
                            }
                            throw new AssertionError("should have interrupted");
                        },
                        cmd -> { throw new AssertionError(); },
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand c) { throw new AssertionError(); }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("a4-unwind", Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(120), Duration.ofSeconds(2)),
                unwindStores.clockPort
        );

        ExecutorService pool2 = Executors.newSingleThreadExecutor();
        try {
            Future<HlsWorkerRunOutcome> f2 = pool2.submit(rtUnwind::runOnce);
            assertThat(readyToInterrupt.await(5, TimeUnit.SECONDS)).isTrue();
            capturedWorkerThread.get().interrupt();
            HlsWorkerRunOutcome out2 = f2.get(3, TimeUnit.SECONDS);
            assertThat(out2.status()).isEqualTo(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED);
            assertThat(out2.safelyDrained()).isTrue();
            assertThat(unwindAdmission.availablePermits()).isEqualTo(1);
        } finally {
            releaseOnInterrupt.countDown();
            pool2.shutdownNow();
            rtUnwind.shutdown();
        }

        // A8: Normal happy path preserves SUCCESS cleanly
        InMemoryStores okStores = new InMemoryStores();
        UUID okJobId = seedPendingJob(okStores);
        SimpleAdmissionPort okAdmission = new SimpleAdmissionPort();
        Path okSrc = Files.write(tmp.resolve("ok-src.mp4"), SOURCE_BYTES);
        RunOneHlsPackagingJobUseCase rtOk = new RunOneHlsPackagingJobUseCase(
                okAdmission,
                okStores.claimUseCase(),
                okStores.heartbeatUseCase(),
                okStores.coreUseCase(
                        snap -> simpleSourceScope(okSrc, snap),
                        cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                                return validVerification(cmd, T0.plusSeconds(1));
                            }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand c) { throw new AssertionError(); }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("a8-ok", Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(5), Duration.ofSeconds(2)),
                okStores.clockPort
        );
        try {
            HlsWorkerRunOutcome okOut = rtOk.runOnce();
            assertThat(okOut.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
            assertThat(okOut.safelyDrained()).isTrue();
            assertThat(okStores.jobs.get(okJobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(okAdmission.availablePermits()).isEqualTo(1);
        } finally {
            rtOk.shutdown();
        }
    }

    @Test
    @DisplayName("CORRECTIVE02 5A & 5B: Physically blocked heartbeat holds permit and active attempt, preserves committed READY outcome, and restores permit once on exit")
    void blockedHeartbeatHoldsAdmissionPermitActiveAttemptAndPreservesCommittedReadyUntilHeartbeatDrains(
            @TempDir Path tmp
    ) throws Exception {
        // Part 1: Heartbeat blocks uninterruptibly in simulated JDBC while B1 commits READY -> NOT_SAFELY_DRAINED preserves READY & holds permit
        InMemoryStores stores = new InMemoryStores();
        UUID jobId = seedPendingJob(stores);
        SimpleAdmissionPort admission = new SimpleAdmissionPort();
        Path src = Files.write(tmp.resolve("hb-ready-src.mp4"), SOURCE_BYTES);

        CountDownLatch hbEnteredLatch = new CountDownLatch(1);
        CountDownLatch releaseHbLatch = new CountDownLatch(1);
        HeartbeatMediaVideoPackagingJobUseCase blockedHb = new HeartbeatMediaVideoPackagingJobUseCase(
                stores.jobRepo, stores.clockPort
        ) {
            @Override
            public boolean execute(UUID jId, String wId, long gen, Duration ext) {
                hbEnteredLatch.countDown();
                while (releaseHbLatch.getCount() > 0L) {
                    try {
                        releaseHbLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                return super.execute(jId, wId, gen, ext);
            }
        };

        AtomicInteger claimCount = new AtomicInteger(0);
        ClaimMediaVideoPackagingJobUseCase countingClaim = new ClaimMediaVideoPackagingJobUseCase(
                stores.assetRepo, stores.jobRepo, stores.pkgRepo, stores.clockPort, stores.txManager
        ) {
            @Override
            public Optional<ClaimedVideoPackagingLease> claimNext(
                    String workerId, Duration leaseDuration, StorageProviderId outProvider, String outBucket, int segDur
            ) {
                claimCount.incrementAndGet();
                return super.claimNext(workerId, leaseDuration, outProvider, outBucket, segDur);
            }
        };

        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admission,
                countingClaim,
                blockedHb,
                stores.coreUseCase(
                        snap -> {
                            try {
                                assertThat(hbEnteredLatch.await(5, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            return simpleSourceScope(src, snap);
                        },
                        cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                                return validVerification(cmd, T0.plusSeconds(2));
                            }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand cmd) {
                                throw new AssertionError();
                            }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("hb-block-ready", Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMinutes(10), Duration.ofMillis(60)),
                stores.clockPort
        );

        try {
            HlsWorkerRunOutcome out = runtime.runOnce();
            // Heartbeat remained stuck -> NOT_SAFELY_DRAINED, but committed READY / SUCCEEDED is strictly preserved!
            assertThat(out.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(out.safelyDrained()).isFalse();
            assertThat(out.stage()).isEqualTo("HEARTBEAT_DRAIN_TIMEOUT");
            assertThat(out.coreOutcome()).isNotNull();
            assertThat(out.coreOutcome().status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
            assertThat(stores.jobs.get(jobId).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
            assertThat(stores.packages.values().iterator().next().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);

            // 5A checks while heartbeat remains blocked
            assertThat(admission.availablePermits()).isZero();
            assertThat(admission.releaseCalls()).isZero();
            assertThat(runtime.activePhysicalAttemptCount()).isEqualTo(1);
            assertThat(claimCount.get()).isEqualTo(1);

            HlsWorkerRunOutcome rejectedSecond = runtime.runOnce();
            assertThat(rejectedSecond.status()).isEqualTo(HlsWorkerRuntimeStatus.ADMISSION_REJECTED);
            assertThat(claimCount.get()).isEqualTo(1);

            HlsWorkerShutdownResult blockedShutdown = runtime.shutdown();
            assertThat(blockedShutdown.safelyDrained()).isFalse();
            assertThat(blockedShutdown.remainingActiveTaskCount()).isEqualTo(1);
            assertThat(admission.availablePermits()).isZero();
            assertThat(admission.releaseCalls()).isZero();

            // Release blocked heartbeat -> scheduler terminates -> permit restored ONCE, activeAttempt cleared.
            releaseHbLatch.countDown();
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (admission.availablePermits() == 0 && System.nanoTime() < waitDeadline) {
                Thread.sleep(10L);
            }
            assertThat(admission.availablePermits()).isEqualTo(1);
            assertThat(admission.releaseCalls()).isEqualTo(1);
            assertThat(runtime.activePhysicalAttemptCount()).isZero();
            HlsWorkerShutdownResult cleanShutdown = runtime.shutdown();
            assertThat(cleanShutdown.safelyDrained()).isTrue();
            assertThat(cleanShutdown.remainingActiveTaskCount()).isZero();
            assertThat(admission.releaseCalls()).isEqualTo(1);
        } finally {
            releaseHbLatch.countDown();
            runtime.shutdown();
        }

        // Part 2 (5A #12): Stale/reclaimed lease cancellation while heartbeat is blocked -> zero ordinary fail mutation
        InMemoryStores staleStores = new InMemoryStores();
        UUID staleJobId = seedPendingJob(staleStores);
        SimpleAdmissionPort staleAdmission = new SimpleAdmissionPort();
        Path staleSrc = Files.write(tmp.resolve("hb-stale-src.mp4"), SOURCE_BYTES);
        CountDownLatch staleHbEntered = new CountDownLatch(1);
        CountDownLatch releaseStaleHb = new CountDownLatch(1);
        AtomicInteger failCalls = new AtomicInteger(0);

        FailMediaVideoPackagingJobUseCase spyFail = new FailMediaVideoPackagingJobUseCase(
                staleStores.assetRepo, staleStores.jobRepo, staleStores.pkgRepo, staleStores.clockPort
        ) {
            @Override
            public MediaVideoPackagingJob execute(
                    UUID assetId, UUID jId, String wId, long expectedGen,
                    PackagingFailureDisposition disp, String reason, Duration backoff
            ) {
                failCalls.incrementAndGet();
                return super.execute(assetId, jId, wId, expectedGen, disp, reason, backoff);
            }
        };
        HeartbeatMediaVideoPackagingJobUseCase staleBlockedHb = new HeartbeatMediaVideoPackagingJobUseCase(
                staleStores.jobRepo, staleStores.clockPort
        ) {
            @Override
            public boolean execute(UUID jId, String wId, long gen, Duration ext) {
                staleHbEntered.countDown();
                while (releaseStaleHb.getCount() > 0L) {
                    try {
                        releaseStaleHb.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                return false;
            }
        };
        ProcessClaimedHlsPackagingLeaseUseCase staleCore = new ProcessClaimedHlsPackagingLeaseUseCase(
                new ResolveMediaVideoSourceSnapshotUseCase(staleStores.assetRepo, staleStores.versionRepo),
                snap -> {
                    try {
                        assertThat(staleHbEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    // Simulate another worker reclaiming the lease at higher generation while B1 was running
                    MediaVideoPackagingJob current = staleStores.jobs.get(staleJobId);
                    MediaVideoPackagingJob reclaimed = MediaVideoPackagingJob.rehydrate(
                            current.getId(), current.getAssetId(), current.getSourceVersionId(),
                            current.getSourceVersionNumber(), MediaVideoPackagingJobStatus.LEASED,
                            current.getLeaseGeneration() + 1L, UUID.randomUUID(), current.getAttemptCount() + 1,
                            current.getMaxAttempts(), "other-worker", T0.plusSeconds(60), T0.plusSeconds(31),
                            current.getNextAttemptAt(), null, current.getCreatedAt(), T0.plusSeconds(31),
                            null, current.getPersistenceVersion()
                    );
                    staleStores.jobs.put(staleJobId, reclaimed);
                    return simpleSourceScope(staleSrc, snap);
                },
                cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                new HlsPackageArtifactStoragePort() {
                    @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                        return validVerification(cmd, T0.plusSeconds(2));
                    }
                    @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand cmd) {
                        throw new AssertionError();
                    }
                    @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                },
                new CompleteVerifiedHlsPackagingUseCase(staleStores.assetRepo, staleStores.jobRepo, staleStores.pkgRepo, staleStores.clockPort),
                spyFail,
                OUTPUT_PROVIDER,
                OUTPUT_BUCKET,
                HlsPackagingArtifactLimits.defaults()
        );
        RunOneHlsPackagingJobUseCase staleRuntime = new RunOneHlsPackagingJobUseCase(
                staleAdmission,
                staleStores.claimUseCase(),
                staleBlockedHb,
                staleCore,
                testPolicy("hb-stale", Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMinutes(10), Duration.ofMillis(60)),
                staleStores.clockPort
        );
        try {
            HlsWorkerRunOutcome staleOut = staleRuntime.runOnce();
            assertThat(staleOut.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(failCalls.get()).isZero();
            assertThat(staleStores.jobs.get(staleJobId).getLeaseOwner()).isEqualTo("other-worker");
            assertThat(staleAdmission.availablePermits()).isZero();
            releaseStaleHb.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (staleAdmission.availablePermits() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertThat(staleAdmission.availablePermits()).isEqualTo(1);
            assertThat(staleAdmission.releaseCalls()).isEqualTo(1);
        } finally {
            releaseStaleHb.countDown();
            staleRuntime.shutdown();
        }
    }

    @Test
    @DisplayName("CORRECTIVE02 5B & 5C: Concurrent heartbeat/B1/R2 exits and supervisor cleanup failures release admission permit exactly once")
    void concurrentHeartbeatB1AndDetachedUploadCompletionAlwaysRestoresPermitExactlyOnce(
            @TempDir Path tmp
    ) throws Exception {
        // 1. Concurrent finish between blocked heartbeat exit and detached R2 PhysicalUploadHandle exit
        InMemoryStores stores = new InMemoryStores();
        seedPendingJob(stores);
        SimpleAdmissionPort admission = new SimpleAdmissionPort();
        Path src = Files.write(tmp.resolve("race-hb-r2.mp4"), SOURCE_BYTES);

        CountDownLatch hbBlocked = new CountDownLatch(1);
        CountDownLatch r2DetachedHandleAcquired = new CountDownLatch(1);
        java.util.concurrent.CyclicBarrier releaseBothBarrier = new java.util.concurrent.CyclicBarrier(2);
        AtomicReference<com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver.PhysicalUploadHandle> detachedHandleRef =
                new AtomicReference<>();

        HeartbeatMediaVideoPackagingJobUseCase racingHb = new HeartbeatMediaVideoPackagingJobUseCase(
                stores.jobRepo, stores.clockPort
        ) {
            @Override
            public boolean execute(UUID jId, String wId, long gen, Duration ext) {
                hbBlocked.countDown();
                try {
                    releaseBothBarrier.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
                return true;
            }
        };

        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admission,
                stores.claimUseCase(),
                racingHb,
                stores.coreUseCase(
                        snap -> {
                            try {
                                assertThat(hbBlocked.await(5, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            return simpleSourceScope(src, snap);
                        },
                        cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                                detachedHandleRef.set(cmd.physicalUploadObserver().onUploadStarted());
                                r2DetachedHandleAcquired.countDown();
                                throw new IllegalStateException("Simulated R2 detach with open physical handle");
                            }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand cmd) {
                                throw new AssertionError();
                            }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("hb-r2-race", Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMinutes(10), Duration.ofMillis(60)),
                stores.clockPort
        );

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            HlsWorkerRunOutcome out = runtime.runOnce();
            assertThat(out.status()).isEqualTo(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED);
            assertThat(r2DetachedHandleAcquired.getCount()).isZero();
            assertThat(admission.availablePermits()).isZero();
            assertThat(admission.releaseCalls()).isZero();

            // Release both detached R2 handle and blocked heartbeat simultaneously across CyclicBarrier(2).
            pool.submit(() -> {
                try {
                    releaseBothBarrier.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                } finally {
                    detachedHandleRef.get().close();
                }
            }).get(5, TimeUnit.SECONDS);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (admission.availablePermits() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertThat(admission.availablePermits()).isEqualTo(1);
            assertThat(admission.releaseCalls()).isEqualTo(1);
        } finally {
            if (detachedHandleRef.get() != null) {
                detachedHandleRef.get().close();
            }
            pool.shutdownNow();
            runtime.shutdown();
        }

        // 2. Supervisor stop() throwing unexpected cleanup exception after READY preserves SUCCESS & releases permit!
        InMemoryStores excStores = new InMemoryStores();
        seedPendingJob(excStores);
        SimpleAdmissionPort excAdmission = new SimpleAdmissionPort();
        Path excSrc = Files.write(tmp.resolve("exc-stop-src.mp4"), SOURCE_BYTES);

        RunOneHlsPackagingJobUseCase excRuntime = new RunOneHlsPackagingJobUseCase(
                excAdmission,
                excStores.claimUseCase(),
                excStores.heartbeatUseCase(),
                excStores.coreUseCase(
                        snap -> simpleSourceScope(excSrc, snap),
                        cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                                return validVerification(cmd, T0.plusSeconds(1));
                            }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand cmd) {
                                throw new AssertionError();
                            }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("hb-stop-throws", Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(5), Duration.ofSeconds(1)),
                excStores.clockPort,
                System::nanoTime,
                (threadName, onTerminated) -> new java.util.concurrent.ScheduledThreadPoolExecutor(1) {
                    @Override
                    public void shutdown() {
                        super.shutdownNow();
                        onTerminated.run();
                        throw new RuntimeException("Simulated supervisor stop cleanup error");
                    }
                }
        );
        try {
            HlsWorkerRunOutcome excOut = excRuntime.runOnce();
            // Committed READY outcome MUST still be SUCCESS and permit must be restored once!
            assertThat(excOut.status()).isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
            assertThat(excOut.safelyDrained()).isTrue();
            assertThat(excOut.cleanupFailure()).hasMessageContaining("Simulated supervisor stop cleanup error");
            assertThat(excAdmission.availablePermits()).isEqualTo(1);
            assertThat(excAdmission.releaseCalls()).isEqualTo(1);
        } finally {
            excRuntime.shutdown();
        }
    }

    @Test
    @DisplayName("CI-01 regression: tight back-to-back runOnce() on single-concurrency pool never rejects with CLAIM_OR_RUNTIME_ERROR")
    void backToBackRunOnceOnSingleConcurrencyPoolNeverRejectsWithClaimOrRuntimeError(@TempDir Path tmp) throws Exception {
        InMemoryStores stores = new InMemoryStores();
        SimpleAdmissionPort admission = new SimpleAdmissionPort();

        RunOneHlsPackagingJobUseCase runtime = new RunOneHlsPackagingJobUseCase(
                admission,
                stores.claimUseCase(),
                stores.heartbeatUseCase(),
                stores.coreUseCase(
                        snap -> {
                            try {
                                Path src = Files.write(tmp.resolve("src-" + snap.assetId() + ".mp4"), SOURCE_BYTES);
                                return simpleSourceScope(src, snap);
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        },
                        cmd -> simplePreparedScope(cmd, new AtomicBoolean(true), new AtomicBoolean(false)),
                        new HlsPackageArtifactStoragePort() {
                            @Override public HlsUploadedPackageVerification uploadAndVerifyPackage(HlsPackageUploadCommand cmd) {
                                return validVerification(cmd, T0.plusSeconds(1));
                            }
                            @Override public HlsUploadedPackageVerification verifyRemotePackage(HlsRemotePackageVerificationCommand cmd) {
                                throw new AssertionError();
                            }
                            @Override public void purgePackagePrefix(StorageProviderId p, String b, StorageKey k) {}
                        }
                ),
                testPolicy("ci01-handoff-stress", Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(5), Duration.ofSeconds(1)),
                stores.clockPort
        );

        int iterations = 50;
        try {
            for (int i = 0; i < iterations; i++) {
                seedPendingJob(stores);
                HlsWorkerRunOutcome out = runtime.runOnce();
                assertThat(out.status())
                        .as("Back-to-back runOnce iteration %d must never suffer pool handoff rejection", i)
                        .isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
                assertThat(out.safelyDrained()).isTrue();
            }
            assertThat(admission.availablePermits()).isEqualTo(1);
            assertThat(admission.releaseCalls()).isEqualTo(iterations);
        } finally {
            runtime.shutdown();
        }
    }
}
