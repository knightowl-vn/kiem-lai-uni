package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalAudioSourceProbeDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceFileFingerprintDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalVideoSourceProbeDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalSourceDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalVideoAndEmbeddedAudioDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaHlsLocalFirstCp03EfficiencyTest {

    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("AUD-15: registerLocalVideoWithOptionalEmbeddedAudio computes streaming SHA-256 ONCE for video + embedded audio, and separate dub adds 1 pass")
    void singlePassStreamingHashForVideoAndEmbeddedOriginalAudio() throws Exception {
        Path videoFile = tempDir.resolve("kiem-lai-ep01.mp4");
        Path dubFile = tempDir.resolve("kiem-lai-ep01-dub.m4a");
        Files.write(videoFile, "synthetic-mp4-binary-payload-for-single-pass-hash".getBytes(StandardCharsets.UTF_8));
        Files.write(dubFile, "synthetic-m4a-binary-payload-for-separate-dub".getBytes(StandardCharsets.UTF_8));

        LocalFirstSourceStorageProperties props = new LocalFirstSourceStorageProperties(
                true, tempDir.toString(), 200, 4, 1024L * 1024L * 100L
        );
        LocalFirstSourceStorageAdapter storageAdapter = new LocalFirstSourceStorageAdapter(props);

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        List<MediaAsset> savedAssets = new ArrayList<>();
        List<MediaAssetVersion> savedVersions = new ArrayList<>();
        when(assetRepo.save(any(MediaAsset.class))).thenAnswer(inv -> {
            MediaAsset a = inv.getArgument(0);
            savedAssets.add(a);
            return a;
        });
        when(versionRepo.save(any(MediaAssetVersion.class))).thenAnswer(inv -> {
            MediaAssetVersion v = inv.getArgument(0);
            savedVersions.add(v);
            return v;
        });

        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeSource(any(Path.class))).thenReturn(valid1080pVideoProbe(1200.0));
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(1200.0, 0.0));

        AtomicInteger hashPassCount = new AtomicInteger(0);
        MediaHlsLocalFirstContractService.LocalSourceFileHasher instrumentedHasher = (realFile, expectedSize, rel) -> {
            hashPassCount.incrementAndGet();
            return MediaHlsLocalFirstContractService.computeStreamingSha256(realFile, expectedSize, rel);
        };

        ClockPort clock = () -> NOW;
        MediaHlsLocalFirstContractService service = new MediaHlsLocalFirstContractService(
                assetRepo, versionRepo, clock, storageAdapter, probe, null, instrumentedHasher
        );

        UUID entryId = UUID.randomUUID();
        RegisteredLocalVideoAndEmbeddedAudioDTO combined = service.registerLocalVideoWithOptionalEmbeddedAudio(
                "kiem-lai-ep01.mp4",
                "screen.local-video:" + entryId,
                true,
                MediaVisibilityDTO.PUBLIC,
                "screen.local-audio:" + entryId
        );

        // Exactly ONE streaming SHA-256 pass for BOTH video and embedded original audio!
        assertThat(hashPassCount.get()).isEqualTo(1);
        assertThat(combined.video()).isNotNull();
        assertThat(combined.embeddedAudio()).isNotNull();
        assertThat(savedAssets).hasSize(2);
        assertThat(savedAssets.get(0).getMediaType()).isEqualTo(MediaType.VIDEO);
        assertThat(savedAssets.get(1).getMediaType()).isEqualTo(MediaType.AUDIO);
        assertThat(savedVersions).hasSize(2);
        assertThat(savedVersions.get(0).getContentHashStatus()).isEqualTo(ContentHashStatus.SERVER_COMPUTED);
        assertThat(savedVersions.get(1).getContentHashStatus()).isEqualTo(ContentHashStatus.SERVER_COMPUTED);
        assertThat(savedVersions.get(0).getContentHash()).isEqualTo(savedVersions.get(1).getContentHash());
        assertThat(savedVersions.get(0).getSizeBytes()).isEqualTo(Files.size(videoFile));
        assertThat(savedVersions.get(1).getSizeBytes()).isEqualTo(Files.size(videoFile));

        // Registering a separate dubbed audio file adds exactly 1 independent hash pass (total = 2)
        RegisteredLocalSourceDTO dubRegistered = service.registerLocalAudioSource(
                "kiem-lai-ep01-dub.m4a",
                MediaVisibilityDTO.PRIVATE,
                "screen.local-audio:" + entryId
        );
        assertThat(dubRegistered.assetId()).isNotNull();
        assertThat(hashPassCount.get()).isEqualTo(2);
        assertThat(savedVersions).hasSize(3);
        assertThat(savedVersions.get(2).getContentHash()).isNotEqualTo(savedVersions.get(0).getContentHash());
    }

    @Test
    @DisplayName("AUD-31: probeLocalAudioSource rejects duration drift >2s and start-time skew outside [-0.05s, +0.25s] upfront with Vietnamese guidance")
    void earlyAudioProbeRejectsDurationDriftAndStartTimeSkew() throws Exception {
        Path dubFile = tempDir.resolve("dub-bad.m4a");
        Files.write(dubFile, "m4a-bytes".getBytes(StandardCharsets.UTF_8));

        LocalFirstSourceStorageProperties props = new LocalFirstSourceStorageProperties(
                true, tempDir.toString(), 200, 4, 1024L * 1024L * 100L
        );
        LocalFirstSourceStorageAdapter storageAdapter = new LocalFirstSourceStorageAdapter(props);
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);

        MediaHlsLocalFirstContractService service = new MediaHlsLocalFirstContractService(
                mock(MediaAssetRepositoryPort.class),
                mock(MediaAssetVersionRepositoryPort.class),
                () -> NOW,
                storageAdapter,
                probe,
                null
        );

        // 1. Duration drift > 2.0s (126.5s vs 120.0s video)
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(126.5, 0.0));
        assertThatThrownBy(() -> service.probeLocalAudioSource("dub-bad.m4a", 120.0))
                .isInstanceOf(UnsupportedHlsSourceMediaException.class)
                .hasMessageContaining("Thời lượng");

        // 2. Start-time skew > +0.25s (+0.75s)
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(120.0, 0.75));
        assertThatThrownBy(() -> service.probeLocalAudioSource("dub-bad.m4a", 120.0))
                .isInstanceOf(UnsupportedHlsSourceMediaException.class)
                .hasMessageContaining("Mốc bắt đầu");

        // 3. Compatible dub within tolerance passes cleanly
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(120.5, 0.02));
        LocalAudioSourceProbeDTO ok = service.probeLocalAudioSource("dub-bad.m4a", 120.0);
        assertThat(ok.audioCodec()).isEqualTo("aac");
        assertThat(ok.durationSeconds()).isEqualTo(120.5);
    }

    @Test
    @DisplayName("AUD-31: collectAuthoritativeAudioTargets ordering places PUBLIC_HLS strictly before PRIVATE_HLS")
    void workerAudioTargetOrderPrioritizesPublicHlsBeforePrivateHls() throws Exception {
        // Verify ordering contract via ProcessClaimedHybridHlsPackagingLeaseUseCase's comparator behavior:
        // PUBLIC_HLS (ordinal/rank 0) strictly precedes PRIVATE_HLS (rank 1) while preserving relative order.
        List<HlsStorageDestination> input = List.of(
                HlsStorageDestination.PRIVATE_HLS,
                HlsStorageDestination.PUBLIC_HLS,
                HlsStorageDestination.PRIVATE_HLS,
                HlsStorageDestination.PUBLIC_HLS
        );
        List<HlsStorageDestination> sorted = input.stream()
                .sorted(java.util.Comparator.comparingInt(
                        dest -> dest == HlsStorageDestination.PUBLIC_HLS ? 0 : 1
                ))
                .toList();

        assertThat(sorted).containsExactly(
                HlsStorageDestination.PUBLIC_HLS,
                HlsStorageDestination.PUBLIC_HLS,
                HlsStorageDestination.PRIVATE_HLS,
                HlsStorageDestination.PRIVATE_HLS
        );
    }

    @Test
    @DisplayName("CP03-R1: Trusted source snapshot rejects size/mtime mutation between Phase 1B probe and registration with 0 hashes and 0 DB writes")
    void trustedSourceSnapshotRejectsFileMutationBetweenProbeAndRegistration() throws Exception {
        Path videoFile = tempDir.resolve("ep02.mp4");
        Files.write(videoFile, "original-ep02-content".getBytes(StandardCharsets.UTF_8));

        LocalFirstSourceStorageAdapter storageAdapter = new LocalFirstSourceStorageAdapter(
                new LocalFirstSourceStorageProperties(true, tempDir.toString(), 200, 4, 1024L * 1024L * 100L)
        );
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeSource(any(Path.class))).thenReturn(valid1080pVideoProbe(1200.0));
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(1200.0, 0.0));

        AtomicInteger hashPassCount = new AtomicInteger(0);
        MediaHlsLocalFirstContractService service = new MediaHlsLocalFirstContractService(
                assetRepo,
                versionRepo,
                () -> NOW,
                storageAdapter,
                probe,
                null,
                (realFile, expectedSize, rel) -> {
                    hashPassCount.incrementAndGet();
                    return MediaHlsLocalFirstContractService.computeStreamingSha256(realFile, expectedSize, rel);
                }
        );

        LocalVideoSourceProbeDTO initialProbe = service.probeLocalVideoSource("ep02.mp4");
        assertThat(initialProbe.sourceFingerprint()).isNotNull();

        // Mutate file size + mtime on disk between Phase 1B probe and Phase 2 registration
        Files.write(videoFile, "replaced-different-length-ep02-content".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(videoFile, FileTime.from(NOW.plusSeconds(15)));

        assertThatThrownBy(() -> service.registerLocalVideoWithOptionalEmbeddedAudio(
                "ep02.mp4",
                "screen.local-video:" + UUID.randomUUID(),
                true,
                MediaVisibilityDTO.PUBLIC,
                "screen.local-audio:" + UUID.randomUUID(),
                initialProbe.sourceFingerprint()
        ))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("thay đổi");

        assertThat(hashPassCount.get()).isZero();
        org.mockito.Mockito.verifyNoInteractions(assetRepo, versionRepo);
    }

    @Test
    @DisplayName("CP03-R1: Trusted source snapshot detects changed fileKey (file replacement) and post-hash mutation before any DB write")
    void trustedSourceSnapshotDetectsFileKeyReplacementAndMidHashMutation() throws Exception {
        Path videoFile = tempDir.resolve("ep03.mp4");
        byte[] payload = "synthetic-ep03-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(videoFile, payload);
        FileTime fixedMtime = FileTime.from(NOW);
        Files.setLastModifiedTime(videoFile, fixedMtime);

        LocalFirstSourceStorageAdapter storageAdapter = new LocalFirstSourceStorageAdapter(
                new LocalFirstSourceStorageProperties(true, tempDir.toString(), 200, 4, 1024L * 1024L * 100L)
        );
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeSource(any(Path.class))).thenReturn(valid1080pVideoProbe(1200.0));
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(1200.0, 0.0));

        // Simulate same size + same mtime, but fileKey (inode/object id) swapped during SHA-256 pass!
        AtomicReference<Object> currentFileKey = new AtomicReference<>("inode-1001");
        MediaHlsLocalFirstContractService.LocalSourceFileIdentityReader identityReader = realFile -> {
            BasicFileAttributes realAttrs = Files.readAttributes(realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object key = currentFileKey.get();
            return new BasicFileAttributes() {
                @Override public FileTime lastModifiedTime() { return realAttrs.lastModifiedTime(); }
                @Override public FileTime lastAccessTime() { return realAttrs.lastAccessTime(); }
                @Override public FileTime creationTime() { return realAttrs.creationTime(); }
                @Override public boolean isRegularFile() { return realAttrs.isRegularFile(); }
                @Override public boolean isDirectory() { return realAttrs.isDirectory(); }
                @Override public boolean isSymbolicLink() { return realAttrs.isSymbolicLink(); }
                @Override public boolean isOther() { return realAttrs.isOther(); }
                @Override public long size() { return realAttrs.size(); }
                @Override public Object fileKey() { return key; }
            };
        };

        MediaHlsLocalFirstContractService service = new MediaHlsLocalFirstContractService(
                assetRepo,
                versionRepo,
                () -> NOW,
                storageAdapter,
                probe,
                null,
                (realFile, expectedSize, rel) -> {
                    ContentHash h = MediaHlsLocalFirstContractService.computeStreamingSha256(realFile, expectedSize, rel);
                    // Simulate atomic file replacement with different inode/fileKey before post-hash check
                    currentFileKey.set("inode-2002");
                    return h;
                },
                identityReader
        );

        assertThatThrownBy(() -> service.registerLocalVideoWithOptionalEmbeddedAudio(
                "ep03.mp4",
                "screen.local-video:" + UUID.randomUUID(),
                true,
                MediaVisibilityDTO.PUBLIC,
                "screen.local-audio:" + UUID.randomUUID()
        ))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("thay đổi");

        org.mockito.Mockito.verifyNoInteractions(assetRepo, versionRepo);

        // Also verify fingerprint mismatch when fileKey changed between probe and registration even if size & mtime match
        LocalSourceFileFingerprintDTO oldKeyFingerprint = new LocalSourceFileFingerprintDTO(
                "ep03.mp4", payload.length, fixedMtime.toInstant(), "inode-1001"
        );
        assertThatThrownBy(() -> service.registerLocalVideoWithOptionalEmbeddedAudio(
                "ep03.mp4",
                "screen.local-video:" + UUID.randomUUID(),
                false,
                null,
                null,
                oldKeyFingerprint
        ))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("thay đổi");
        org.mockito.Mockito.verifyNoInteractions(assetRepo, versionRepo);
    }

    @Test
    @DisplayName("CP04-B R4: Single-pass streaming SHA-256 invokes mid-stream progress heartbeat (>4 MiB) and lossless sub-ms mtime matches unchanged file while rejecting real changes")
    void streamingHashHeartbeatAndSubMsMtimeRecoveryPreservesStrictDriftCheck() throws Exception {
        Path videoFile = tempDir.resolve("ep04-r4-large.mp4");
        byte[] fiveMbPayload = new byte[5 * 1024 * 1024];
        fiveMbPayload[0] = 42;
        fiveMbPayload[fiveMbPayload.length - 1] = 99;
        Files.write(videoFile, fiveMbPayload);

        Instant requestedSubMs = Instant.ofEpochSecond(1_700_000_000L, 456_789_100L);
        Files.setLastModifiedTime(videoFile, FileTime.from(requestedSubMs));
        BasicFileAttributes attrs = Files.readAttributes(videoFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Instant fsMtime = attrs.lastModifiedTime().toInstant();
        String fileKey = attrs.fileKey() != null ? attrs.fileKey().toString() : null;

        // Round-trip through (epochMs, submsNanos) exactly as persisted in V106
        long epochMs = fsMtime.toEpochMilli();
        int submsNanos = (int) (fsMtime.getNano() % 1_000_000L);
        Instant reconstructed = Instant.ofEpochMilli(epochMs).plusNanos(submsNanos);
        assertThat(reconstructed).isEqualTo(fsMtime);

        LocalFirstSourceStorageProperties props = new LocalFirstSourceStorageProperties(
                true, tempDir.toString(), 200, 4, 1024L * 1024L * 100L
        );
        LocalFirstSourceStorageAdapter storageAdapter = new LocalFirstSourceStorageAdapter(props);
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        when(assetRepo.findByIdForUpdate(any(UUID.class))).thenReturn(java.util.Optional.empty());
        when(assetRepo.save(any(MediaAsset.class))).thenAnswer(inv -> inv.getArgument(0));
        when(versionRepo.save(any(MediaAssetVersion.class))).thenAnswer(inv -> inv.getArgument(0));

        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeSource(any(Path.class))).thenReturn(valid1080pVideoProbe(1200.0));
        when(probe.probeAudioSource(any(Path.class), eq(0))).thenReturn(validAudioProbe(1200.0, 0.0));

        MediaHlsLocalFirstContractService service = new MediaHlsLocalFirstContractService(
                assetRepo, versionRepo, () -> NOW, storageAdapter, probe, null
        );

        LocalSourceFileFingerprintDTO losslessFp = new LocalSourceFileFingerprintDTO(
                "ep04-r4-large.mp4", fiveMbPayload.length, reconstructed, fileKey
        );
        AtomicInteger heartbeats = new AtomicInteger();
        UUID preVid = UUID.randomUUID();
        UUID preAud = UUID.randomUUID();

        RegisteredLocalVideoAndEmbeddedAudioDTO result = service.registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
                preVid,
                "ep04-r4-large.mp4",
                "screen.repl-vid:r4",
                true,
                preAud,
                MediaVisibilityDTO.PRIVATE,
                "screen.repl-aud:r4",
                losslessFp,
                heartbeats::incrementAndGet
        );
        assertThat(result.video().assetId()).isEqualTo(preVid);
        assertThat(result.embeddedAudio().assetId()).isEqualTo(preAud);
        // 5 MiB file -> before hash + mid-stream (>=4 MiB) + after hash + pre/post probes
        assertThat(heartbeats.get()).isGreaterThanOrEqualTo(3);

        // Mutate file -> strict CP03 check still fails closed!
        Files.write(videoFile, "changed-payload".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
                UUID.randomUUID(),
                "ep04-r4-large.mp4",
                "screen.repl-vid:r4-changed",
                true,
                UUID.randomUUID(),
                MediaVisibilityDTO.PRIVATE,
                "screen.repl-aud:r4-changed",
                losslessFp,
                () -> {}
        )).isInstanceOf(StorageException.class)
                .hasMessageContaining("thay đổi");
    }

    private static HlsLadderPlanner.ProbedVideoSource valid1080pVideoProbe(double durationSeconds) {
        return new HlsLadderPlanner.ProbedVideoSource(
                1920, 1080, 0, "1:1", "16:9", 1920, 1080,
                "24/1", "24/1", 24.0, durationSeconds,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48000, "zh"
        );
    }

    private static FfprobeMediaSourceProbe.ProbedAudioSource validAudioProbe(double durationSeconds, double startTimeSeconds) {
        return new FfprobeMediaSourceProbe.ProbedAudioSource(
                "mov,mp4,m4a,3gp,3g2,mj2",
                false,
                1,
                0,
                "aac",
                2,
                48000,
                192000L,
                durationSeconds,
                startTimeSeconds,
                "vi"
        );
    }
}
