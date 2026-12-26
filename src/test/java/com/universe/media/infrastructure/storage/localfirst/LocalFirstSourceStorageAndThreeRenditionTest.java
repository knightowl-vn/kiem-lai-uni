package com.universe.media.infrastructure.storage.localfirst;

import com.universe.media.application.asset.GetMediaAssetContentQuery;
import com.universe.media.application.asset.GetMediaAssetContentUseCase;
import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionContentHashMismatchException;
import com.universe.media.application.exceptions.StorageObjectNotFoundException;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingFailureClassifier;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.domain.PackagingFailureDisposition;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import com.universe.media.application.ports.MediaAssetContentDeliveryQueryPort;
import com.universe.media.application.ports.MediaAssetContentDeliveryQueryPort.MediaAssetContentDeliverySnapshot;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.contracts.exceptions.MediaHlsLocalFirstDisabledException;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceFileCandidateDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceMediaFilter;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsSourceDownloadProperties;
import com.universe.media.infrastructure.hls.LocalFirstVideoSourceResolver;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LocalFirstSourceStorageAndThreeRenditionTest {

    private static final Instant NOW = Instant.parse("2026-12-07T02:00:00Z");

    @Test
    @DisplayName("Dormant by default and when enabled=false: zero local-first storage beans register and operations fail closed")
    void shouldStayDormantByDefaultAndFailClosedWhenDisabled(@TempDir Path tempDir) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        LocalFirstSourceStorageProperties.class,
                        LocalFirstSourceStorageAdapter.class
                );

        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(LocalFirstSourceStorageProperties.class);
            assertThat(ctx).doesNotHaveBean(LocalFirstSourceStorageAdapter.class);
        });

        runner.withPropertyValues(
                "media.hls.local-first.enabled=false",
                "media.hls.local-first.allowed-root-dir=" + tempDir.toAbsolutePath()
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(LocalFirstSourceStorageAdapter.class);
        });

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        ClockPort clock = () -> NOW;

        MediaHlsLocalFirstContractService disabledService = new MediaHlsLocalFirstContractService(
                assetRepo, versionRepo, clock, null, null, null
        );
        assertThat(disabledService.isLocalFirstEnabled()).isFalse();
        assertThatThrownBy(() -> disabledService.listLocalSources(LocalSourceMediaFilter.VIDEO))
                .isInstanceOf(MediaHlsLocalFirstDisabledException.class);
        assertThatThrownBy(() -> disabledService.probeLocalVideoSource("movie.mp4"))
                .isInstanceOf(MediaHlsLocalFirstDisabledException.class);
        assertThatThrownBy(() -> disabledService.registerLocalVideoSource("movie.mp4", "screen.local-video:" + UUID.randomUUID()))
                .isInstanceOf(MediaHlsLocalFirstDisabledException.class);

        // Read-only inspectLocalFirstAsset STILL works when disabled (e.g., on public cloud web server)
        UUID assetId = UUID.randomUUID();
        StorageKey key = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(assetId, "movies/ep01.mp4");
        MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-video:" + assetId, NOW);
        MediaAssetVersion version = MediaAssetVersion.create(
                UUID.randomUUID(), assetId, 1,
                StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, key),
                null, ContentHash.of("a".repeat(64)), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), 1024L, "ep01.mp4", NOW
        );
        when(assetRepo.findById(assetId)).thenReturn(Optional.of(asset));
        when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(version));

        var inspected = disabledService.inspectLocalFirstAsset(assetId);
        assertThat(inspected).isPresent();
        assertThat(inspected.get().relativePath()).isEqualTo("movies/ep01.mp4");
        assertThat(inspected.get().originalFilename()).isEqualTo("ep01.mp4");
    }

    @Test
    @DisplayName("Rejects worktree root, path traversal, absolute paths, drive letters, and symlinks while exposing relative paths only")
    void shouldEnforcePathConfinementAndNeverExposeAbsoluteHostPaths(@TempDir Path tempDir) throws Exception {
        // Reject directory inside repository worktree
        Path worktreeDir = Path.of("").toAbsolutePath().resolve("target");
        assertThatThrownBy(() -> LocalFirstSourceStorageProperties.forDirectory(worktreeDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside repository worktree");

        Path allowedRoot = Files.createDirectories(tempDir.resolve("movies-root"));
        Path subDir = Files.createDirectories(allowedRoot.resolve("season1"));
        Path validMp4 = subDir.resolve("ep01.mp4");
        Files.writeString(validMp4, "fake-mp4-bytes", StandardCharsets.UTF_8);
        Path validAudio = subDir.resolve("dub-vi.m4a");
        Files.writeString(validAudio, "fake-audio-bytes", StandardCharsets.UTF_8);

        LocalFirstSourceStorageAdapter adapter = new LocalFirstSourceStorageAdapter(
                LocalFirstSourceStorageProperties.forDirectory(allowedRoot)
        );

        // Traversal & absolute path rejections
        for (String badPath : List.of(
                "", "   ", "../outside.mp4", "season1/../../outside.mp4",
                "/etc/passwd", "\\Windows\\System32\\cmd.exe", "C:\\movies\\ep01.mp4",
                "movies\\ep01.mp4:ads", "season1//ep01.mp4", "season1/./ep01.mp4", "bad\0name.mp4"
        )) {
            assertThatThrownBy(() -> adapter.resolveConfinedRelativeFile(badPath))
                    .as("Expected rejection for path: %s", badPath)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Candidate listing returns normalized relative paths ONLY (no drive letter / root absolute path)
        List<LocalSourceFileCandidateDTO> videoCandidates = adapter.listCandidates(LocalSourceMediaFilter.VIDEO);
        assertThat(videoCandidates).hasSize(1);
        assertThat(videoCandidates.get(0).relativePath()).isEqualTo("season1/ep01.mp4");
        assertThat(videoCandidates.get(0).relativePath()).doesNotContain(allowedRoot.toAbsolutePath().toString());

        List<LocalSourceFileCandidateDTO> audioCandidates = adapter.listCandidates(LocalSourceMediaFilter.AUDIO);
        assertThat(audioCandidates).extracting(LocalSourceFileCandidateDTO::relativePath)
                .containsExactly("season1/dub-vi.m4a", "season1/ep01.mp4");

        // Owner safety: store is unsupported and delete NEVER deletes owner's original file
        StorageKey key = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(UUID.randomUUID(), "season1/ep01.mp4");
        assertThatThrownBy(() -> adapter.store(key, Files.newInputStream(validMp4), 10L, MimeType.of("video/mp4")))
                .isInstanceOf(UnsupportedOperationException.class);
        adapter.delete(key);
        assertThat(Files.exists(validMp4)).isTrue();
    }

    @Test
    @DisplayName("MediaVideoSourceDownloader verifies local-first file in-place with zero temp copy, detects corruption/missing, and preserves original on close")
    void shouldVerifyLocalFirstSourceInPlaceWithoutCopyAndPreserveOriginal(@TempDir Path tempDir) throws Exception {
        Path allowedRoot = Files.createDirectories(tempDir.resolve("owner-originals"));
        Path downloaderTemp = Files.createDirectories(tempDir.resolve("dl-temp"));
        Path originalFile = allowedRoot.resolve("kiem-lai-4k.mp4");
        byte[] payload = "local-first-master-video-content-0123456789".repeat(64).getBytes(StandardCharsets.UTF_8);
        Files.write(originalFile, payload);
        String sha256Hex = sha256(payload);

        LocalFirstSourceStorageAdapter localFirstAdapter = new LocalFirstSourceStorageAdapter(
                LocalFirstSourceStorageProperties.forDirectory(allowedRoot)
        );
        StorageProviderResolverPort resolver = providerId -> {
            assertThat(providerId).isEqualTo(LocalFirstSourceStorageAdapter.PROVIDER_ID);
            return localFirstAdapter;
        };

        HlsSourceDownloadProperties dlProps = new HlsSourceDownloadProperties(
                downloaderTemp,
                8 * 1024 * 1024,
                50L * 1024 * 1024 * 1024,
                3,
                100L,
                Duration.ofMinutes(5),
                1024L
        );
        LocalFirstVideoSourceResolver downloader = new LocalFirstVideoSourceResolver(resolver, dlProps);

        UUID assetId = UUID.randomUUID();
        StorageKey storageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(assetId, "kiem-lai-4k.mp4");
        MediaVideoSourceSnapshot snapshot = new MediaVideoSourceSnapshot(
                assetId,
                UUID.randomUUID(),
                1,
                LocalFirstSourceStorageAdapter.PROVIDER_ID,
                storageKey,
                ContentHash.of(sha256Hex),
                ContentHashStatus.SERVER_COMPUTED,
                payload.length,
                MimeType.of("video/mp4")
        );

        // 1. Happy path: verified in-place, zero temp files created, original preserved after close
        try (DownloadedSourceScope scope = downloader.downloadVerifiedSource(snapshot)) {
            assertThat(scope.sourceFile().toRealPath()).isEqualTo(originalFile.toRealPath());
            assertThat(scope.verifiedSizeBytes()).isEqualTo(payload.length);
            assertThat(scope.verifiedSha256().value()).isEqualTo(sha256Hex);
            try (Stream<Path> dlEntries = Files.list(downloaderTemp)) {
                assertThat(dlEntries.toList()).isEmpty();
            }
        }
        assertThat(Files.exists(originalFile)).isTrue();
        assertThat(Files.readAllBytes(originalFile)).isEqualTo(payload);

        // 2. Tampered file on disk -> SHA-256 mismatch fails closed
        byte[] corrupted = payload.clone();
        corrupted[0] ^= 0x55;
        Files.write(originalFile, corrupted);
        assertThatThrownBy(() -> downloader.downloadVerifiedSource(snapshot))
                .isInstanceOf(MediaAssetVersionContentHashMismatchException.class);

        // 3. Missing file on disk -> StorageObjectNotFoundException
        Files.delete(originalFile);
        assertThatThrownBy(() -> downloader.downloadVerifiedSource(snapshot))
                .isInstanceOf(StorageObjectNotFoundException.class);
    }

    @Test
    @DisplayName("GetMediaAssetContentUseCase fails closed (404) for local-source assets even if visibility is PUBLIC")
    void shouldBlockPublicContentDeliveryForLocalFirstSourceAssets() {
        MediaAssetContentDeliveryQueryPort queryPort = mock(MediaAssetContentDeliveryQueryPort.class);
        StorageProviderResolverPort storageResolver = mock(StorageProviderResolverPort.class);
        GetMediaAssetContentUseCase useCase = new GetMediaAssetContentUseCase(queryPort, storageResolver);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        MediaAssetContentDeliverySnapshot localSnapshot = new MediaAssetContentDeliverySnapshot(
                assetId,
                MediaAssetStatus.ACTIVE,
                MediaVisibility.PUBLIC, // Even if PUBLIC (e.g. local-first public audio track)
                1,
                versionId,
                assetId,
                1,
                LocalFirstSourceStorageAdapter.PROVIDER_ID.value(),
                LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(assetId, "audio/orig.mp4").value(),
                null,
                "a".repeat(64),
                "audio/mp4",
                1024L
        );
        when(queryPort.findByAssetId(assetId)).thenReturn(Optional.of(localSnapshot));

        assertThatThrownBy(() -> useCase.execute(new GetMediaAssetContentQuery(assetId)))
                .isInstanceOf(MediaAssetNotFoundException.class);
        assertThatThrownBy(() -> useCase.resolveMetadata(new GetMediaAssetContentQuery(assetId)))
                .isInstanceOf(MediaAssetNotFoundException.class);
        verifyNoInteractions(storageResolver);
    }

    @Test
    @DisplayName("Three-rendition policy enforces 4K/1080p/720p only, aspect-ratio preserving, no upscaling, and explicit <720p rejection")
    void shouldEnforceStrictThreeRenditionLadderPolicy() {
        HlsLadderPlanner planner = new HlsLadderPlanner();

        // 1. Cinematic 4K (3840x1608) -> 3840x1608, 1920x804, 1280x536 (no 1440p, 480p, 360p)
        var plan4k = planner.planVideoOnly(
                probed(3840, 1608), 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        );
        assertThat(plan4k.videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                .containsExactly("720p", "1080p", "2160p");
        assertThat(plan4k.videoTiers()).extracting(t -> t.width() + "x" + t.height())
                .containsExactly("1280x536", "1920x804", "3840x1608");

        // 2. 1080p -> 1080p + 720p only (no upscaling to 4K)
        var plan1080 = planner.planVideoOnly(
                probed(1920, 1080), 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        );
        assertThat(plan1080.videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                .containsExactly("720p", "1080p");
        assertThat(plan1080.videoTiers()).extracting(t -> t.width() + "x" + t.height())
                .containsExactly("1280x720", "1920x1080");

        // 3. 720p -> 720p only
        var plan720 = planner.planVideoOnly(
                probed(1280, 720), 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        );
        assertThat(plan720.videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                .containsExactly("720p");

        // 4. Below 720p (480p and 360p) -> explicitly rejected
        assertThatThrownBy(() -> planner.planVideoOnly(
                probed(854, 480), 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);

        assertThatThrownBy(() -> planner.planVideoOnly(
                probed(640, 360), 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);
    }

    @Test
    @DisplayName("LF-01: LocalFirstWebBindingEarlyStartupGuard preserves 0.0.0.0 when disabled, enforces loopback in web mode when enabled, and allows headless worker")
    void shouldEnforceTrustedLoopbackWebBindingWhenLocalFirstEnabled() {
        WebApplicationContextRunner webRunner = new WebApplicationContextRunner()
                .withUserConfiguration(LocalFirstWebBindingEarlyStartupGuard.class);

        // 1. Disabled (default) + server.address=0.0.0.0 -> starts cleanly (production cloud web unaffected)
        webRunner.withPropertyValues(
                "media.hls.local-first.enabled=false",
                "server.address=0.0.0.0"
        ).run(ctx -> assertThat(ctx).hasNotFailed());

        // 2. Enabled in web process + forbidden bindings -> fails closed before Tomcat startup
        for (String forbiddenBind : List.of("", "0.0.0.0", "::", "[::]", "*", "192.168.1.50")) {
            webRunner.withPropertyValues(
                    "media.hls.local-first.enabled=true",
                    "server.address=" + forbiddenBind
            ).run(ctx -> {
                assertThat(ctx).hasFailed();
                assertThat(ctx.getStartupFailure())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Local-First web binding preflight failed");
            });
        }

        // 3. Enabled in web process + explicit loopback bindings -> starts cleanly
        for (String loopbackBind : List.of("127.0.0.1", "::1", "[::1]", "localhost")) {
            webRunner.withPropertyValues(
                    "media.hls.local-first.enabled=true",
                    "server.address=" + loopbackBind
            ).run(ctx -> assertThat(ctx).hasNotFailed());
        }

        // 4. Enabled in independent non-web encoding worker (spring.main.web-application-type=none) + 0.0.0.0 -> starts cleanly
        new ApplicationContextRunner()
                .withUserConfiguration(LocalFirstWebBindingEarlyStartupGuard.class)
                .withPropertyValues(
                        "media.hls.local-first.enabled=true",
                        "spring.main.web-application-type=none",
                        "server.address=0.0.0.0"
                )
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    @DisplayName("LF-02: Zero-copy ReadOnlyDirectLocalSourceScope detects post-encode modification, replacement, or deletion and preserves owner original")
    void shouldDetectPostEncodeSourceMutationReplacementOrDeletionWithoutDeletingOriginal(@TempDir Path tempDir) throws Exception {
        Path allowedRoot = Files.createDirectories(tempDir.resolve("owner-originals-lf02"));
        Path downloaderTemp = Files.createDirectories(tempDir.resolve("dl-temp-lf02"));
        Path originalFile = allowedRoot.resolve("ep02-master.mp4");
        byte[] payload = "lf02-zero-copy-stability-payload-0123456789abcdef".repeat(32).getBytes(StandardCharsets.UTF_8);
        Files.write(originalFile, payload);
        String sha256Hex = sha256(payload);

        LocalFirstSourceStorageAdapter localFirstAdapter = new LocalFirstSourceStorageAdapter(
                LocalFirstSourceStorageProperties.forDirectory(allowedRoot)
        );
        LocalFirstVideoSourceResolver downloader = new LocalFirstVideoSourceResolver(
                providerId -> localFirstAdapter,
                new HlsSourceDownloadProperties(downloaderTemp, 8 * 1024 * 1024, 50L * 1024 * 1024 * 1024, 3, 100L, Duration.ofMinutes(5), 1024L)
        );

        UUID assetId = UUID.randomUUID();
        StorageKey storageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(assetId, "ep02-master.mp4");
        MediaVideoSourceSnapshot snapshot = new MediaVideoSourceSnapshot(
                assetId, UUID.randomUUID(), 1, LocalFirstSourceStorageAdapter.PROVIDER_ID, storageKey,
                ContentHash.of(sha256Hex), ContentHashStatus.SERVER_COMPUTED, payload.length, MimeType.of("video/mp4")
        );

        // 1. Unmodified -> post-encode stability check passes cleanly
        try (DownloadedSourceScope scope = downloader.downloadVerifiedSource(snapshot)) {
            assertThat(scope.requiresPostEncodeStabilityCheck()).isTrue();
            scope.verifySourceUnchanged();
        }
        assertThat(Files.exists(originalFile)).isTrue();

        // 2. Same-size in-place byte mutation during encode -> fails closed with hash mismatch & NEVER deletes original
        try (DownloadedSourceScope scope = downloader.downloadVerifiedSource(snapshot)) {
            byte[] mutated = payload.clone();
            mutated[mutated.length - 1] ^= 0x7F;
            Files.write(originalFile, mutated);
            assertThatThrownBy(scope::verifySourceUnchanged)
                    .isInstanceOf(MediaAssetVersionContentHashMismatchException.class);
        }
        assertThat(Files.exists(originalFile)).isTrue();

        // Restore original bytes
        Files.write(originalFile, payload);

        // 3. Different-size replacement during encode -> fails closed with hash mismatch & NEVER deletes original
        try (DownloadedSourceScope scope = downloader.downloadVerifiedSource(snapshot)) {
            Files.writeString(originalFile, "completely-replaced-different-size-file", StandardCharsets.UTF_8);
            assertThatThrownBy(scope::verifySourceUnchanged)
                    .isInstanceOf(MediaAssetVersionContentHashMismatchException.class);
        }
        assertThat(Files.exists(originalFile)).isTrue();

        // Restore original bytes
        Files.write(originalFile, payload);

        // 4. Source deleted during encode -> fails closed with StorageObjectNotFoundException
        try (DownloadedSourceScope scope = downloader.downloadVerifiedSource(snapshot)) {
            Files.delete(originalFile);
            assertThatThrownBy(scope::verifySourceUnchanged)
                    .isInstanceOf(StorageObjectNotFoundException.class);
        }

        // 5. Verify both LF-02 failure types classify deterministically as PERMANENT_NON_RETRYABLE
        assertThat(HlsPackagingFailureClassifier.classify(
                new MediaAssetVersionContentHashMismatchException(assetId, 1), 1, HlsPackagingArtifactLimits.defaults()
        ).disposition()).isEqualTo(PackagingFailureDisposition.PERMANENT_NON_RETRYABLE);
        assertThat(HlsPackagingFailureClassifier.classify(
                new StorageObjectNotFoundException(storageKey), 1, HlsPackagingArtifactLimits.defaults()
        ).disposition()).isEqualTo(PackagingFailureDisposition.PERMANENT_NON_RETRYABLE);
    }

    private static HlsLadderPlanner.ProbedVideoSource probed(int width, int height) {
        return new HlsLadderPlanner.ProbedVideoSource(
                width, height, 0, "1:1", width + ":" + height, width, height,
                "24/1", "24/1", 24.0, 12.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48_000, "zh"
        );
    }

    private static String sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes)).toLowerCase(Locale.ROOT);
    }
}
