package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRunOutcome;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackPackagingTarget;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.PlaybackReadinessQuery;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsDualDestinationStorageAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("local-ffmpeg")
@EnabledIf("isFfmpegAvailable")
@DisplayName("MS08-HLS-HYBRID-RUNTIME-INTEGRATION01: Real Worker + Downloader + FFmpeg + Dual Mock R2 + Playback Contract E2E")
class HybridHlsWorkerRealFfmpegIntegrationTest {

    private static final String PUBLIC_BUCKET = "kiemlai-pub-worker-e2e";
    private static final String PRIVATE_BUCKET = "kiemlai-priv-worker-e2e";
    private static final String ENDPOINT = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("local");

    static boolean isFfmpegAvailable() {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        try {
            var ff = runner.execute(List.of("ffmpeg", "-version"), cwd, Duration.ofSeconds(5), 4096);
            var fp = runner.execute(List.of("ffprobe", "-version"), cwd, Duration.ofSeconds(5), 4096);
            return ff.exitCode() == 0 && fp.exitCode() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    @Test
    @DisplayName("Real RunOneHlsPackagingJobUseCase drives Downloader -> FFmpeg -> Dual R2 -> Playback Manifest (Public-only without Worker/KV) & cleans scratch")
    void realWorkerEndToEndProducesPlayablePublicHybridHlsAndCleansTemp(@TempDir Path tempDir) throws Exception {
        Path originDir = Files.createDirectories(tempDir.resolve("origin"));
        Path downloadTempDir = Files.createDirectories(tempDir.resolve("download-temp"));
        Path ffmpegScratchDir = Files.createDirectories(tempDir.resolve("ffmpeg-scratch"));
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();

        Path videoMp4 = originDir.resolve("episode.mp4");
        Path pubAudioWav = originDir.resolve("orig-pub.wav");
        Path privAudioWav = originDir.resolve("dub-priv.wav");

        runChecked(runner, originDir, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000", "-shortest",
                videoMp4.toString()
        ));
        runChecked(runner, originDir, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=520:sample_rate=48000:duration=6",
                "-ac", "2", pubAudioWav.toString()
        ));
        runChecked(runner, originDir, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=6",
                "-ac", "2", privAudioWav.toString()
        ));

        byte[] videoBytes = Files.readAllBytes(videoMp4);
        byte[] pubAudioBytes = Files.readAllBytes(pubAudioWav);
        byte[] privAudioBytes = Files.readAllBytes(privAudioWav);

        UUID videoAssetId = UUID.randomUUID();
        UUID pubAudioAssetId = UUID.randomUUID();
        UUID privAudioAssetId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-06T12:00:00Z");
        ClockPort clock = () -> now;

        Map<StorageKey, byte[]> originBlobs = Map.of(
                StorageKey.of("videos/ep.mp4"), videoBytes,
                StorageKey.of("audios/pub.wav"), pubAudioBytes,
                StorageKey.of("audios/priv.wav"), privAudioBytes
        );

        BinaryStoragePort originStorage = mock(BinaryStoragePort.class);
        when(originStorage.openRange(any(), any(long.class), any(long.class))).thenAnswer(inv -> {
            StorageKey key = inv.getArgument(0);
            long offset = inv.getArgument(1);
            long len = inv.getArgument(2);
            byte[] data = originBlobs.get(key);
            return new ByteArrayInputStream(data, (int) offset, (int) len);
        });
        StorageProviderResolverPort resolverPort = providerId -> originStorage;

        HlsPackagingProperties packProps = HlsPackagingProperties.localDefaults(ffmpegScratchDir);
        HlsSourceDownloadProperties downloadProps = new HlsSourceDownloadProperties(
                downloadTempDir, 8L * 1024L * 1024L, 100L * 1024L * 1024L, 1, 10L,
                Duration.ofMinutes(5), 1024L, ffmpegScratchDir
        );
        MediaVideoSourceDownloader downloader = new MediaVideoSourceDownloader(resolverPort, downloadProps, packProps);

        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(packProps, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(packProps, runner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                packProps, new HlsFfmpegExecutionGate(packProps), probe, packager, new LocalHlsPackageVerifier(probe)
        );

        FakeS3 publicS3 = new FakeS3(PUBLIC_BUCKET);
        FakeS3 privateS3 = new FakeS3(PRIVATE_BUCKET);
        HybridR2HlsStorageProperties storageProps = new HybridR2HlsStorageProperties(
                true,
                PUBLIC_BUCKET, ENDPOINT, "pub-ak", "pub-sk", "auto", "https://cdn.kiemlai.vn",
                PRIVATE_BUCKET, ENDPOINT, "priv-ak", "priv-sk", "auto",
                false
        );

        Map<UUID, MediaAsset> assets = new ConcurrentHashMap<>();
        Map<String, MediaAssetVersion> versions = new ConcurrentHashMap<>();
        assets.put(videoAssetId, MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, null, now));
        versions.put(videoAssetId + ":1", MediaAssetVersion.create(
                UUID.randomUUID(), videoAssetId, 1,
                StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("videos/ep.mp4")),
                null, sha256(videoBytes), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), videoBytes.length, "episode.mp4", now
        ));
        assets.put(pubAudioAssetId, MediaAsset.registerInitial(pubAudioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, null, now));
        versions.put(pubAudioAssetId + ":1", MediaAssetVersion.create(
                UUID.randomUUID(), pubAudioAssetId, 1,
                StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("audios/pub.wav")),
                null, sha256(pubAudioBytes), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("audio/wav"), pubAudioBytes.length, "orig-pub.wav", now
        ));
        assets.put(privAudioAssetId, MediaAsset.registerInitial(privAudioAssetId, MediaType.AUDIO, MediaVisibility.PRIVATE, null, now));
        versions.put(privAudioAssetId + ":1", MediaAssetVersion.create(
                UUID.randomUUID(), privAudioAssetId, 1,
                StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("audios/priv.wav")),
                null, sha256(privAudioBytes), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("audio/wav"), privAudioBytes.length, "dub-priv.wav", now
        ));

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
        when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));

        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        when(versionRepo.findByAssetIdAndVersionNumber(any(), anyInt()))
                .thenAnswer(inv -> Optional.ofNullable(versions.get(inv.getArgument(0) + ":" + inv.getArgument(1))));

        Map<UUID, MediaVideoHlsPackage> legacyPkgs = new ConcurrentHashMap<>();
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        when(legacyPkgRepo.save(any())).thenAnswer(inv -> {
            MediaVideoHlsPackage p = inv.getArgument(0);
            legacyPkgs.put(p.getId(), p);
            return p;
        });
        when(legacyPkgRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(legacyPkgs.get(inv.getArgument(0))));

        Map<UUID, MediaVideoPackagingJob> jobMap = new ConcurrentHashMap<>();
        MediaVideoPackagingJobRepositoryPort jobRepo = inMemoryJobRepo(jobMap);

        PlatformTransactionManager noopTx = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition d) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus s) {}
            @Override public void rollback(TransactionStatus s) {}
        };

        InMemoryTrackStore trackStore = new InMemoryTrackStore();
        CreateMediaVideoPackagingJobUseCase createJob = new CreateMediaVideoPackagingJobUseCase(assetRepo, versionRepo, jobRepo, legacyPkgRepo, clock);
        ClaimMediaVideoPackagingJobUseCase claimJob = new ClaimMediaVideoPackagingJobUseCase(assetRepo, jobRepo, legacyPkgRepo, clock, noopTx);
        HeartbeatMediaVideoPackagingJobUseCase heartbeat = new HeartbeatMediaVideoPackagingJobUseCase(jobRepo, clock);
        FailMediaVideoPackagingJobUseCase failJob = new FailMediaVideoPackagingJobUseCase(assetRepo, jobRepo, legacyPkgRepo, clock);
        CompleteVerifiedHybridHlsPackagingJobUseCase completeHybrid =
                new CompleteVerifiedHybridHlsPackagingJobUseCase(assetRepo, versionRepo, jobRepo, legacyPkgRepo, trackStore, clock);

        MediaHlsAudioTrackTargetProvider targetProvider = vid -> vid.equals(videoAssetId)
                ? List.of(
                        new AudioTrackPackagingTarget(pubAudioAssetId, "PUBLIC"),
                        new AudioTrackPackagingTarget(privAudioAssetId, "PRIVATE")
                )
                : List.of();

        try (R2HlsDualDestinationStorageAdapter dualStorage =
                     new R2HlsDualDestinationStorageAdapter(storageProps, publicS3.client, privateS3.client)) {

            HybridHlsPackagingCoordinator coordinator = new HybridHlsPackagingCoordinator(engine, dualStorage, trackStore);
            ProcessClaimedHybridHlsPackagingLeaseUseCase leaseProcessor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                    new ResolveMediaVideoSourceSnapshotUseCase(assetRepo, versionRepo),
                    new ResolveMediaAudioSourceSnapshotUseCase(assetRepo, versionRepo),
                    downloader,
                    downloader,
                    coordinator,
                    trackStore,
                    List.of(targetProvider),
                    completeHybrid,
                    failJob,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                    PUBLIC_BUCKET,
                    new HlsPackagingArtifactLimits(5000, 64L * 1024L * 1024L, Duration.ofSeconds(30), Duration.ofMinutes(10))
            );

            HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                    "real-ffmpeg-worker", 1, Duration.ofMinutes(5), Duration.ofSeconds(30),
                    Duration.ofSeconds(15), Duration.ofMinutes(30), Duration.ofSeconds(10),
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, PUBLIC_BUCKET, 6,
                    MediaVideoPackagingMode.HYBRID
            );
            HlsWorkerAdmissionPort admission = new HlsWorkerAdmissionPort() {
                @Override
                public AdmissionDecision tryAcquire() {
                    return AdmissionDecision.admitted(new AdmissionLease() {
                        private boolean rel = false;
                        @Override public void release() { rel = true; }
                        @Override public boolean isReleased() { return rel; }
                    });
                }
                @Override public int availablePermits() { return 1; }
                @Override public int maxConcurrentPermits() { return 1; }
            };

            RunOneHlsPackagingJobUseCase runOne = new RunOneHlsPackagingJobUseCase(
                    admission, claimJob, heartbeat, leaseProcessor, policy, clock
            );
            try {
                // Enqueue durable HYBRID job and execute via real worker runtime
                MediaVideoPackagingJob job = createJob.execute(videoAssetId, MediaVideoPackagingMode.HYBRID);
                HlsWorkerRunOutcome runOutcome = runOne.runOnce();

                assertThat(runOutcome.status())
                        .as("Worker outcome diagnostic: %s", runOutcome.diagnosticReason())
                        .isEqualTo(HlsWorkerRuntimeStatus.SUCCESS);
                assertThat(runOutcome.safelyDrained()).isTrue();
                assertThat(jobRepo.findById(job.getId()).orElseThrow().getStatus())
                        .isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

                // Verify dual-bucket isolation: VIDEO_ONLY + PUBLIC audio in PUBLIC_HLS; PRIVATE audio ONLY in PRIVATE_HLS
                var videoPkg = trackStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
                var pubAudioPkg = trackStore.findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
                var privAudioPkg = trackStore.findReadyPackage(privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS).orElseThrow();

                assertThat(pubAudioPkg.targetVideoPackageId()).isEqualTo(videoPkg.id());
                assertThat(privAudioPkg.targetVideoPackageId()).isEqualTo(videoPkg.id());
                assertThat(publicS3.objects.keySet()).anyMatch(k -> k.startsWith(videoPkg.basePrefix()));
                assertThat(publicS3.objects.keySet()).anyMatch(k -> k.startsWith(pubAudioPkg.basePrefix()));
                assertThat(publicS3.objects.keySet()).noneMatch(k -> k.startsWith(privAudioPkg.basePrefix()));
                assertThat(privateS3.objects.keySet()).anyMatch(k -> k.startsWith(privAudioPkg.basePrefix()));
                assertThat(privateS3.objects.keySet()).noneMatch(k -> k.startsWith(videoPkg.basePrefix()));

                // Verify local temp download dir and FFmpeg scratch dir are completely clean (no leftover files)
                try (Stream<Path> dlEntries = Files.list(downloadTempDir);
                     Stream<Path> scEntries = Files.list(ffmpegScratchDir)) {
                    assertThat(dlEntries.toList()).isEmpty();
                    assertThat(scEntries.toList()).isEmpty();
                }

                // Verify existing MediaHlsPlaybackContractService serves public-only Hybrid HLS WITHOUT Worker/KV
                HybridHlsPlaybackProperties playProps = new HybridHlsPlaybackProperties();
                playProps.setEnabled(true);
                playProps.setPublicCdnBaseUrl("https://cdn.kiemlai.vn");
                // Intentionally leave privateWorkerBaseUrl blank & zero KV sync to prove public-only works!
                MediaHlsPlaybackContractService playbackService = new MediaHlsPlaybackContractService(
                        playProps, trackStore, new HlsPlaybackTokenService(playProps)
                );

                UUID entryId = UUID.randomUUID();
                UUID pubTrackId = UUID.randomUUID();
                List<AudioTrackPlaybackInput> publicTracks = List.of(
                        new AudioTrackPlaybackInput(pubTrackId, pubAudioAssetId, 1, "vi", "Original", true, false, 1L)
                );
                assertThat(playbackService.evaluatePlaybackReadiness(
                        new PlaybackReadinessQuery(entryId, videoAssetId, 1, publicTracks)
                )).isTrue();

                String masterPlaylist = playbackService.composeAuthorizedMasterPlaylist(
                        new MasterPlaylistCompositionRequest(entryId, videoAssetId, 1, null, publicTracks, now)
                ).orElseThrow();
                assertThat(masterPlaylist)
                        .contains("#EXTM3U")
                        .contains("https://cdn.kiemlai.vn/" + pubAudioPkg.entryManifestKey())
                        .contains("https://cdn.kiemlai.vn/" + videoPkg.basePrefix());
            } finally {
                runOne.shutdown();
            }
        }
    }

    private static ContentHash sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return ContentHash.of(HexFormat.of().formatHex(md.digest(bytes)).toLowerCase(Locale.ROOT));
    }

    private static void runChecked(BoundedSubprocessRunner runner, Path cwd, List<String> cmd) throws Exception {
        var res = runner.execute(cmd, cwd, Duration.ofSeconds(30), 65536);
        assertThat(res.exitCode()).as("Command failed: %s -> %s", cmd, res.output()).isZero();
    }

    private static MediaVideoPackagingJobRepositoryPort inMemoryJobRepo(Map<UUID, MediaVideoPackagingJob> store) {
        return new MediaVideoPackagingJobRepositoryPort() {
            @Override public MediaVideoPackagingJob save(MediaVideoPackagingJob job) { store.put(job.getId(), job); return job; }
            @Override public Optional<MediaVideoPackagingJob> findById(UUID id) { return Optional.ofNullable(store.get(id)); }
            @Override public Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id) { return Optional.ofNullable(store.get(id)); }
            @Override public Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID svId) {
                return store.values().stream()
                        .filter(j -> svId.equals(j.getSourceVersionId())
                                && (j.getStatus() == MediaVideoPackagingJobStatus.PENDING || j.getStatus() == MediaVideoPackagingJobStatus.LEASED))
                        .findFirst();
            }
            @Override public Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID svId) { return Optional.empty(); }
            @Override public List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID aId) { return List.of(); }
            @Override public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit) {
                return findClaimableCandidates(MediaVideoPackagingMode.LEGACY, now, limit);
            }
            @Override public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
                    MediaVideoPackagingMode mode, Instant now, int limit) {
                return store.values().stream()
                        .filter(j -> j.getPackagingMode() == mode && j.isClaimableAt(now))
                        .sorted(Comparator.comparing(MediaVideoPackagingJob::getCreatedAt))
                        .limit(limit)
                        .map(j -> new MediaVideoPackagingJobCandidate(j.getId(), j.getAssetId()))
                        .toList();
            }
            @Override public int updateHeartbeatIfLeaseMatches(UUID id, String owner, long gen, Instant now, Instant hb, Instant exp, Instant upd) { return 1; }
            @Override public boolean existsByAssetId(UUID assetId) { return false; }
        };
    }

    private static final class FakeS3 {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final S3Client client;

        FakeS3(String expectedBucket) {
            this.client = mock(S3Client.class);
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                RequestBody body = inv.getArgument(1);
                assertThat(req.bucket()).isEqualTo(expectedBucket);
                try (InputStream in = body.contentStreamProvider().newStream()) {
                    objects.put(req.key(), in.readAllBytes());
                }
                return PutObjectResponse.builder().eTag("etag").build();
            });
            when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                String prefix = req.prefix() != null ? req.prefix() : "";
                List<S3Object> matched = objects.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(prefix))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(matched).isTruncated(false).build();
            });
            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                byte[] data = objects.get(req.key());
                if (data == null) {
                    throw NoSuchKeyException.builder().message("Missing key: " + req.key()).build();
                }
                return new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) data.length).build(),
                        AbortableInputStream.create(new ByteArrayInputStream(data))
                );
            });
        }
    }

    private static final class InMemoryTrackStore implements MediaHlsTrackPackagePort {
        final Map<UUID, TrackPackageRecord> map = new LinkedHashMap<>();

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackage(
                UUID assetId, int sourceVersionNumber, HlsPackageMode mode, HlsStorageDestination dest
        ) {
            return map.values().stream()
                    .filter(r -> "READY".equals(r.status())
                            && assetId.equals(r.assetId())
                            && r.sourceVersionNumber() == sourceVersionNumber
                            && r.packageMode() == mode
                            && r.destination() == dest)
                    .findFirst();
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findById(UUID packageId) {
            return Optional.ofNullable(map.get(packageId));
        }

        @Override
        public synchronized Optional<TrackPackageRecord> findReadyPackageForUpdate(
                UUID assetId, int sourceVersionNumber, HlsPackageMode mode, HlsStorageDestination dest
        ) {
            return findReadyPackage(assetId, sourceVersionNumber, mode, dest);
        }

        @Override public boolean hasAnyPublicPackageExposure(UUID assetId) { return false; }
        @Override public synchronized boolean existsByAssetId(UUID assetId) { return map.values().stream().anyMatch(r -> assetId.equals(r.assetId())); }
        @Override public synchronized boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) { return false; }
        @Override public synchronized boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
            return targetVideoPackageId != null && map.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && "READY".equals(r.status())
                            && targetVideoPackageId.equals(r.targetVideoPackageId()));
        }
        @Override public synchronized List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return map.values().stream().filter(r -> assetId.equals(r.assetId())).toList();
        }
        @Override public synchronized TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) { map.put(record.id(), record); return record; }
        @Override public void markSupersededWithoutRemoteDelete(UUID id, Instant s, Instant p) {}
        @Override public void markAbandonedWithoutRemoteDelete(UUID id, String r, Instant a, Instant p) {}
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
