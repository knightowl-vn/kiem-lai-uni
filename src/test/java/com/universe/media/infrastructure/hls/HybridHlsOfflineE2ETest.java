package com.universe.media.infrastructure.hls;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.hls.HlsMasterManifestComposer;
import com.universe.media.application.hls.HlsMasterManifestComposer.AudioRendition;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.HlsRevocationOutboxDispatcher;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.PlaybackReadinessQuery;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsDualDestinationStorageAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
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
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("local-ffmpeg")
@EnabledIf("isOfflineRuntimeAvailable")
@DisplayName("MS-08 HLS-OFFLINE-MASTER01 (CP10-CP11): Full Offline E2E + Java-Worker Parity")
class HybridHlsOfflineE2ETest {

    private static final String PUBLIC_BUCKET = "kiemlai-pub-e2e";
    private static final String PRIVATE_BUCKET = "kiemlai-priv-e2e";
    private static final String ENDPOINT = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
    private static final String NODE_CMD = "node";

    static boolean isOfflineRuntimeAvailable() {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        try {
            var ff = runner.execute(List.of("ffmpeg", "-version"), cwd, Duration.ofSeconds(5), 4096);
            var fp = runner.execute(List.of("ffprobe", "-version"), cwd, Duration.ofSeconds(5), 4096);
            var node = runner.execute(List.of(NODE_CMD, "--version"), cwd, Duration.ofSeconds(5), 4096);
            return ff.exitCode() == 0 && fp.exitCode() == 0 && node.exitCode() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    @Test
    @DisplayName("Real FFmpeg -> Dual Mock R2 -> Shared VIDEO_ONLY + Public/Private Audio -> Manifests -> Real Worker JS Parity")
    void fullOfflineHybridPipelineWithJavaAndNodeWorkerParity(@TempDir Path tempDir) throws Exception {
        Path mediaDir = Files.createDirectories(tempDir.resolve("media"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch"));
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();

        Path videoMp4 = mediaDir.resolve("episode.mp4");
        Path dubWav = mediaDir.resolve("dub-vi.wav");
        runChecked(runner, mediaDir, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000", "-shortest",
                videoMp4.toString()
        ));
        runChecked(runner, mediaDir, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=6",
                "-ac", "2", dubWav.toString()
        ));

        FakeS3 publicS3 = new FakeS3(PUBLIC_BUCKET);
        FakeS3 privateS3 = new FakeS3(PRIVATE_BUCKET);
        HybridR2HlsStorageProperties storageProps = new HybridR2HlsStorageProperties(
                true,
                PUBLIC_BUCKET, ENDPOINT, "pub-ak", "pub-sk", "auto", "https://cdn.kiemlai.vn",
                PRIVATE_BUCKET, ENDPOINT, "priv-ak", "priv-sk", "auto"
        );

        HlsPackagingProperties packProps = HlsPackagingProperties.localDefaults(scratchDir);
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(packProps, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(packProps, runner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                packProps, new HlsFfmpegExecutionGate(packProps), probe, packager, new LocalHlsPackageVerifier(probe)
        );

        InMemoryTrackPackageStore pkgStore = new InMemoryTrackPackageStore();

        try (R2HlsDualDestinationStorageAdapter storageAdapter =
                     new R2HlsDualDestinationStorageAdapter(storageProps, publicS3.client, privateS3.client)) {

            HybridHlsAudioPackagingCoordinator coordinator = new HybridHlsAudioPackagingCoordinator(engine, storageAdapter, pkgStore);

            UUID videoAssetId = UUID.randomUUID();
            UUID videoVersionId = UUID.randomUUID();
            UUID origAudioAssetId = UUID.randomUUID();
            UUID dubAudioAssetId = UUID.randomUUID();
            UUID entryId = UUID.randomUUID();
            UUID origTrackId = UUID.randomUUID();
            UUID dubTrackId = UUID.randomUUID();

            // 1. Package canonical V2 VIDEO_ONLY into PUBLIC_HLS as SHARED_IMMUTABLE_RENDITIONS
            UUID videoPkgUuid = UUID.randomUUID();
            MediaHlsTrackPackagePort.TrackPackageRecord videoPkg;
            try (var localVideo = engine.packageVideoOnlySource(videoMp4, null, HlsStorageKeyFormat.V2)) {
                var inv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                        localVideo, videoAssetId, 1, videoPkgUuid,
                        StorageProviderId.of("r2-hls"), HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
                );
                var verif = storageAdapter.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(
                        HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, inv.expectedManifest(), inv.openArtifactStreamSource()
                ));
                Instant nowPkg = Instant.now();
                videoPkg = pkgStore.saveNewReadyPackage(new MediaHlsTrackPackagePort.TrackPackageRecord(
                        UUID.randomUUID(), videoAssetId, videoVersionId, 1, videoPkgUuid,
                        HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                        "r2-hls", PUBLIC_BUCKET,
                        inv.expectedManifest().identity().basePrefix().value(),
                        inv.expectedManifest().identity().entryManifestKey().value(),
                        verif.entryManifestSha256().value(),
                        null, localVideo.plan().segmentDurationSeconds(), localVideo.probedSource().durationSeconds(),
                        null, null, localVideo.verificationReport().renditionsSummaryJson(),
                        com.universe.media.application.hls.HlsTypedPackageManifestJsonCodec.serialize(inv.expectedManifest()),
                        verif.verifiedTotalBytes(), verif.verifiedObjectCount(),
                        "READY", nowPkg, verif.verifiedAt(), nowPkg,
                        localVideo.plan().encodingProfile().id(), localVideo.plan().effectiveX264Preset(),
                        HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, null
                ));
            }
            assertThat(videoPkg.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
            assertThat(publicS3.objects.keySet()).anyMatch(k -> k.startsWith(videoPkg.basePrefix()));
            assertThat(privateS3.objects).isEmpty();

            // 2. Package ORIGINAL AUDIO_ONLY to PUBLIC_HLS
            var origAudioPkg = coordinator.packageAudioOnlyTrack(
                    origAudioAssetId, UUID.randomUUID(), 1, videoMp4,
                    HlsStorageDestination.PUBLIC_HLS, videoPkg.id(), 0,
                    videoPkg.durationSeconds(), 2.0, "lease-3", l -> true
            );
            assertThat(origAudioPkg.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);

            // 3. Stale lease fencing blocks commit without corrupting store
            UUID staleAudioAssetId = UUID.randomUUID();
            assertThatThrownBy(() -> coordinator.packageAudioOnlyTrack(
                    staleAudioAssetId, UUID.randomUUID(), 1, dubWav,
                    HlsStorageDestination.PRIVATE_HLS, videoPkg.id(), 0,
                    videoPkg.durationSeconds(), 2.0, "stale-lease", l -> false
            )).isInstanceOf(StalePackagingLeaseException.class);
            assertThat(pkgStore.findReadyPackage(staleAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                    .isEmpty();

            // 4. Missing file / failed dubbing leaves existing READY video + original audio untouched
            assertThatThrownBy(() -> coordinator.packageAudioOnlyTrack(
                    UUID.randomUUID(), UUID.randomUUID(), 1, mediaDir.resolve("missing.wav"),
                    HlsStorageDestination.PRIVATE_HLS, videoPkg.id(), 0,
                    videoPkg.durationSeconds(), 2.0, "lease-fail", l -> true
            )).isInstanceOf(RuntimeException.class);
            assertThat(pkgStore.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                    .isPresent();

            // 5. Package Private Dubbed AUDIO_ONLY cleanly to PRIVATE_HLS
            var privDubPkg = coordinator.packageAudioOnlyTrack(
                    dubAudioAssetId, UUID.randomUUID(), 1, dubWav,
                    HlsStorageDestination.PRIVATE_HLS, videoPkg.id(), 0,
                    videoPkg.durationSeconds(), 2.0, "lease-4", l -> true
            );
            assertThat(privDubPkg.destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
            assertThat(privateS3.objects.keySet()).anyMatch(k -> k.startsWith(privDubPkg.basePrefix()));

            // 6. Initialize revocation outbox & synchronize before private token activation (fail-closed)
            InMemoryKvTarget kvTarget = new InMemoryKvTarget();
            pkgStore.enqueueRevocationIdempotent("track:" + dubTrackId + ":epoch:1", "TRACK", "track:" + dubTrackId, 1L, Instant.now());
            pkgStore.enqueueRevocationIdempotent("entry:" + entryId + ":init", "ENTRY", "entry:" + entryId, 1L, Instant.now());

            String secretK1 = "e2e-signing-secret-k1-0123456789abcdef";
            HybridHlsPlaybackProperties playProps = new HybridHlsPlaybackProperties();
            playProps.setEnabled(true);
            playProps.setActiveKeyId("k1");
            playProps.setSigningKeys(Map.of("k1", secretK1));
            playProps.setPublicCdnBaseUrl("https://cdn.kiemlai.vn");
            playProps.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");
            playProps.setTokenTtl(Duration.ofSeconds(300));

            Instant now = Instant.now();
            HlsPlaybackTokenService tokenSvc = new HlsPlaybackTokenService(playProps);
            MediaHlsPlaybackContractService playbackSvc = new MediaHlsPlaybackContractService(playProps, pkgStore, tokenSvc);

            // Before dispatcher runs: public track is READY, private track is excluded until KV floor synced
            assertThat(playbackSvc.evaluatePlaybackReadiness(new PlaybackReadinessQuery(
                    entryId, videoAssetId, 1,
                    List.of(new AudioTrackPlaybackInput(origTrackId, origAudioAssetId, 1, "zh", "Original", true, false, 1L))
            ))).isTrue();
            assertThat(playbackSvc.evaluatePlaybackReadiness(new PlaybackReadinessQuery(
                    entryId, videoAssetId, 1,
                    List.of(new AudioTrackPlaybackInput(dubTrackId, dubAudioAssetId, 1, "vi", "Long tieng VIP", false, true, 1L))
            ))).isFalse();

            // Dispatch pending outbox events cleanly
            HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(pkgStore, kvTarget, 5);
            assertThat(dispatcher.dispatchDueBatch(10, now).acknowledgedCount()).isEqualTo(2);

            HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
            String publicMaster = composer.composeStaticPublicMaster(
                    "https://cdn.kiemlai.vn",
                    videoPkg.basePrefix(),
                    List.of(new VideoVariant(2_500_000L, "1280x720", "avc1.64001f", "720p/playlist.m3u8")),
                    List.of(new AudioRendition(
                            HlsStorageDestination.PUBLIC_HLS, "zh", "Original", true, true,
                            "https://cdn.kiemlai.vn/" + origAudioPkg.entryManifestKey()
                    ))
            );
            assertThat(publicMaster)
                    .contains("https://cdn.kiemlai.vn/" + origAudioPkg.entryManifestKey())
                    .doesNotContain("/t/")
                    .doesNotContain("audio.kiemlai.vn");

            String entitledMaster = playbackSvc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                    entryId,
                    videoAssetId,
                    1,
                    UUID.randomUUID(),
                    List.of(
                            new AudioTrackPlaybackInput(origTrackId, origAudioAssetId, 1, "zh", "Original", true, false, 1L),
                            new AudioTrackPlaybackInput(dubTrackId, dubAudioAssetId, 1, "vi", "Long tieng VIP", false, true, 1L)
                    ),
                    now
            )).orElseThrow();

            String workerUri = entitledMaster.lines()
                    .filter(l -> l.contains("https://audio.kiemlai.vn/t/"))
                    .map(l -> {
                        int start = l.indexOf("https://audio.kiemlai.vn/t/");
                        int end = l.indexOf('"', start);
                        return l.substring(start, end);
                    })
                    .findFirst()
                    .orElseThrow();

            // 7. Cross-runtime verification: invoke REAL Node Worker JS with initialized KV JSON + REAL FFmpeg playlist bytes!
            byte[] realPrivPlaylistBytes = privateS3.objects.get(privDubPkg.entryManifestKey());
            assertThat(realPrivPlaylistBytes).isNotNull();

            Path workerScript = Path.of("cloudflare-worker", "private-hls-audio-worker", "worker.js")
                    .toAbsolutePath()
                    .normalize();
            String playlistB64 = Base64.getEncoder().encodeToString(realPrivPlaylistBytes);
            String workerUrlUri = workerScript.toUri().toString();
            String nodeScript = """
                    import assert from 'node:assert/strict';
                    const { handlePrivateHlsRequest } = await import(process.env.WORKER_URI);
                    const playlistBytes = Uint8Array.from(Buffer.from(process.env.PLAYLIST_B64, 'base64'));
                    const kv = new Map([
                      ['track:' + process.env.TRACK_ID, process.env.INIT_TRACK_KV],
                      ['entry:' + process.env.ENTRY_ID, process.env.INIT_ENTRY_KV]
                    ]);
                    const env = {
                      ALLOWED_ORIGINS: 'https://kiemlai.vn',
                      HLS_TOKEN_SECRET_K1: process.env.SECRET_K1,
                      NOW_SECONDS_OVERRIDE: Number(process.env.NOW_SEC),
                      HLS_REVOCATION_KV: { async get(k) { return kv.has(k) ? kv.get(k) : null; } },
                      PRIVATE_HLS_BUCKET: {
                        async get(k) {
                          return k === process.env.OBJ_KEY ? { size: playlistBytes.length, body: playlistBytes } : null;
                        }
                      }
                    };
                    const resOk = await handlePrivateHlsRequest(new Request(process.env.REQ_URL, { headers: { Origin: 'https://kiemlai.vn' } }), env);
                    assert.equal(resOk.status, 200);
                    const body = await resOk.text();
                    assert.match(body, /^#EXTM3U/);
                    kv.set('track:' + process.env.TRACK_ID, JSON.stringify({ revokedBeforeEpoch: 2, seq: 2 }));
                    const resRevoked = await handlePrivateHlsRequest(new Request(process.env.REQ_URL, { headers: { Origin: 'https://kiemlai.vn' } }), env);
                    assert.equal(resRevoked.status, 403);
                    console.log('JAVA_TO_WORKER_PARITY_OK');
                    """;

            ProcessBuilder pb = new ProcessBuilder(NODE_CMD, "--input-type=module", "-e", nodeScript);
            pb.environment().put("WORKER_URI", workerUrlUri);
            pb.environment().put("PLAYLIST_B64", playlistB64);
            pb.environment().put("SECRET_K1", secretK1);
            pb.environment().put("NOW_SEC", String.valueOf(now.plusSeconds(5).getEpochSecond()));
            pb.environment().put("OBJ_KEY", privDubPkg.entryManifestKey());
            pb.environment().put("REQ_URL", workerUri);
            pb.environment().put("TRACK_ID", dubTrackId.toString());
            pb.environment().put("ENTRY_ID", entryId.toString());
            pb.environment().put("INIT_TRACK_KV", kvTarget.jsonFor("track:" + dubTrackId));
            pb.environment().put("INIT_ENTRY_KV", kvTarget.jsonFor("entry:" + entryId));
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.waitFor();
            assertThat(code).withFailMessage("Node worker verification failed (%s): %s", code, output).isZero();
            assertThat(output).contains("JAVA_TO_WORKER_PARITY_OK");
        }
    }

    private static void runChecked(BoundedSubprocessRunner runner, Path workDir, List<String> cmd) throws Exception {
        var res = runner.execute(cmd, workDir, Duration.ofSeconds(30), 16_384);
        if (res.exitCode() != 0) {
            throw new IllegalStateException("Command failed: " + String.join(" ", cmd) + "\n" + res.output());
        }
    }

    private static final class InMemoryKvTarget implements HlsRevocationKvTargetPort {
        private final Map<String, String> store = new ConcurrentHashMap<>();

        @Override
        public void upsertRevocationFloorIfNewer(String scopeKey, long scopeSequence, long revokedBeforeEpoch, Instant updatedAt) {
            store.put(scopeKey, "{\"revokedBeforeEpoch\":" + revokedBeforeEpoch + ",\"seq\":" + scopeSequence + "}");
        }

        String jsonFor(String scopeKey) {
            return store.get(scopeKey);
        }
    }

    private static final class InMemoryTrackPackageStore implements MediaHlsTrackPackagePort {
        private final Map<UUID, TrackPackageRecord> rows = new ConcurrentHashMap<>();
        private final Map<UUID, RevocationOutboxRecord> outbox = new ConcurrentHashMap<>();

        @Override
        public Optional<TrackPackageRecord> findReadyPackage(UUID assetId, int versionNumber, HlsPackageMode mode, HlsStorageDestination dest) {
            if (versionNumber <= 0) {
                throw new IllegalArgumentException("versionNumber must be >= 1");
            }
            return rows.values().stream()
                    .filter(r -> assetId.equals(r.assetId())
                            && r.sourceVersionNumber() == versionNumber
                            && r.packageMode() == mode
                            && r.destination() == dest
                            && "READY".equals(r.status()))
                    .findFirst();
        }

        @Override
        public Optional<TrackPackageRecord> findById(UUID packageId) {
            return Optional.ofNullable(rows.get(packageId));
        }

        @Override
        public Optional<TrackPackageRecord> findReadyPackageForUpdate(UUID assetId, int versionNumber, HlsPackageMode mode, HlsStorageDestination dest) {
            return findReadyPackage(assetId, versionNumber, mode, dest);
        }

        @Override
        public boolean hasAnyPublicPackageExposure(UUID assetId) {
            return rows.values().stream()
                    .anyMatch(r -> assetId.equals(r.assetId())
                            && r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && r.destination() == HlsStorageDestination.PUBLIC_HLS
                            && ("READY".equals(r.status()) || "SUPERSEDED".equals(r.status()) || "PURGING".equals(r.status())));
        }

        @Override
        public boolean existsByAssetId(UUID assetId) {
            return rows.values().stream().anyMatch(r -> assetId.equals(r.assetId()));
        }

        @Override
        public boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) {
            return rows.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && r.targetVideoPackageId() != null
                            && rows.values().stream().anyMatch(v ->
                                    v.id().equals(r.targetVideoPackageId()) && videoAssetId.equals(v.assetId())));
        }

        @Override
        public boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
            return targetVideoPackageId != null && rows.values().stream().anyMatch(r ->
                    r.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && "READY".equals(r.status())
                            && targetVideoPackageId.equals(r.targetVideoPackageId()));
        }

        @Override
        public List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return rows.values().stream()
                    .filter(r -> assetId.equals(r.assetId()))
                    .sorted(java.util.Comparator.comparing(r -> r.id().toString()))
                    .toList();
        }

        @Override
        public void markAbandonedWithoutRemoteDelete(UUID packageId, String failureReason, Instant abandonedAt, Instant purgeAfter) {
        }

        @Override
        public TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) {
            rows.put(record.id(), record);
            return record;
        }

        @Override public TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord sealVerifiedProcessingPackage(UUID packageId, TrackPackageRecord verifiedProcessingState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findProcessingPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId, HlsPackageMode packageMode, HlsStorageDestination destination) { return List.of(); }
        @Override public TrackPackageRecord activateProcessingPackageToReady(UUID packageId, TrackPackageRecord verifiedReadyState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findProcessingAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) { return List.of(); }
        @Override public void rebindAudioPackageTargetVideo(UUID audioPackageId, UUID expectedFromVideoPackageId, UUID toVideoPackageId, String transitionType, UUID jobId, Instant transitionedAt) { throw new UnsupportedOperationException(); }
        @Override public List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) { return List.of(); }

        @Override
        public void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
        }

        @Override
        public RevocationOutboxRecord enqueueRevocationIdempotent(String idempotencyKey, String scopeType, String scopeKey, long revokedBeforeEpoch, Instant now) {
            Instant nowMicros = com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            return outbox.values().stream()
                    .filter(r -> idempotencyKey.equals(r.idempotencyKey()))
                    .findFirst()
                    .orElseGet(() -> {
                        long seq = outbox.values().stream().filter(r -> scopeKey.equals(r.scopeKey())).count() + 1L;
                        RevocationOutboxRecord created = new RevocationOutboxRecord(UUID.randomUUID(), idempotencyKey, scopeType, scopeKey, seq, revokedBeforeEpoch, "PENDING", 0, nowMicros, 0L);
                        outbox.put(created.eventId(), created);
                        return created;
                    });
        }

        @Override
        public List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit) {
            Instant nowMicros = com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            return outbox.values().stream()
                    .filter(e -> "PENDING".equals(e.status()) && !e.nextAttemptAt().isAfter(nowMicros))
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence) {
            return outbox.values().stream().anyMatch(e ->
                    scopeKey.equals(e.scopeKey())
                            && e.scopeSequence() < scopeSequence
                            && ("PENDING".equals(e.status()) || "FAILED".equals(e.status())));
        }

        @Override
        public DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil) {
            Instant nowMicros = com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            Instant leaseMicros = com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter.toDbMicros(leaseUntil);
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || !"PENDING".equals(r.status()) || r.nextAttemptAt().isAfter(nowMicros)) {
                return DispatchClaimOutcome.skipped();
            }
            RevocationOutboxRecord claimed = new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), r.status(), r.attemptCount(), leaseMicros, r.claimVersion() + 1L
            );
            outbox.put(eventId, claimed);
            return DispatchClaimOutcome.claimed(claimed);
        }

        @Override
        public boolean markOutboxAcknowledgedIfClaimHeld(UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion, Instant acknowledgedAt) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || !"PENDING".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null && !expectedLeaseUntil.equals(r.nextAttemptAt())) {
                return false;
            }
            outbox.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L
            ));
            return true;
        }

        @Override
        public boolean markOutboxRetryOrFailedIfClaimHeld(UUID eventId, Instant expectedLeaseUntil, Long expectedClaimVersion, int nextAttemptCount, Instant nextAttemptAt, boolean terminalFailed, String lastError, Instant now) {
            RevocationOutboxRecord r = outbox.get(eventId);
            if (r == null || "ACKNOWLEDGED".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null && !expectedLeaseUntil.equals(r.nextAttemptAt())) {
                return false;
            }
            outbox.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), terminalFailed ? "FAILED" : "PENDING", nextAttemptCount, nextAttemptAt, r.claimVersion() + 1L
            ));
            return true;
        }

        @Override
        public boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch) {
            return isAck("track:" + trackId, requiredTrackEpoch) && isAck("entry:" + entryId, 1L);
        }

        private boolean isAck(String scopeKey, long minEpoch) {
            List<RevocationOutboxRecord> scopeEvents = outbox.values().stream().filter(r -> scopeKey.equals(r.scopeKey())).toList();
            return !scopeEvents.isEmpty()
                    && scopeEvents.stream().allMatch(r -> "ACKNOWLEDGED".equals(r.status()))
                    && scopeEvents.stream().anyMatch(r -> r.revokedBeforeEpoch() >= minEpoch);
        }
    }

    private static final class FakeS3 {
        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        private final S3Client client = mock(S3Client.class);

        FakeS3(String expectedBucket) {
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Wrong bucket " + req.bucket());
                }
                if ("*".equals(req.ifNoneMatch()) && objects.containsKey(req.key())) {
                    throw S3Exception.builder()
                            .statusCode(412)
                            .awsErrorDetails(AwsErrorDetails.builder().errorCode("PreconditionFailed").build())
                            .message("Exists")
                            .build();
                }
                try (InputStream in = ((RequestBody) inv.getArgument(1)).contentStreamProvider().newStream()) {
                    objects.put(req.key(), in.readAllBytes());
                }
                return PutObjectResponse.builder().build();
            });
            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                byte[] b = objects.get(req.key());
                if (b == null) {
                    throw NoSuchKeyException.builder().statusCode(404).message("NoSuchKey").build();
                }
                return new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) b.length).contentType("application/octet-stream").build(),
                        AbortableInputStream.create(new ByteArrayInputStream(b))
                );
            });
            when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                List<S3Object> list = objects.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(req.prefix()))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(list).isTruncated(false).build();
            });
            when(client.deleteObject(any(DeleteObjectRequest.class))).thenThrow(new AssertionError("DELETE forbidden"));
            when(client.deleteObjects(any(DeleteObjectsRequest.class))).thenThrow(new AssertionError("DELETEs forbidden"));
        }
    }
}
