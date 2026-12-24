package com.universe.media.application.hls;

import com.universe.media.application.hls.HlsMasterManifestComposer.AudioRendition;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.StorageKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers Section 26 cases R, S, T, U: multi-prefix master manifest composition, arbitrary URL
 * fail-closed rejection, legacy combined/hybrid manifest regression, legacy purge prefix protection,
 * and safe audio compatibility/visibility validation.
 */
class HlsMultiPrefixManifestAndAudioReuseTest {

    private static final Instant NOW = Instant.parse("2026-12-24T11:00:00Z");

    @Test
    @DisplayName("T: Multi-prefix master manifest resolves independent immutable rendition prefixes with CODECS, RESOLUTION, FRAME-RATE, BANDWIDTH+audio, and private Worker URI")
    void multiPrefixDynamicAndSharedMasterManifest() {
        UUID assetId = UUID.randomUUID();
        UUID rnd4k = UUID.randomUUID();
        UUID rnd1080 = UUID.randomUUID();
        StorageKey pfx4k = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, rnd4k, HlsStorageKeyFormat.V2);
        StorageKey pfx1080 = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, rnd1080, HlsStorageKeyFormat.V2);
        StorageKey pkgPfx = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, assetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2);

        String renditionsJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":4,\"preset\":\"slow\","
                + "\"layout\":\"SHARED_IMMUTABLE_RENDITIONS\",\"video\":["
                + "{\"tier\":\"2160p\",\"renditionId\":\"" + rnd4k + "\",\"renditionPrefix\":\"" + pfx4k.value()
                + "\",\"playlist\":\"playlist.m3u8\",\"init\":\"init.mp4\",\"w\":3840,\"h\":1608,\"fps\":25.000,"
                + "\"codecs\":\"avc1.640033\",\"level\":\"5.1\",\"bandwidth\":12000000,\"avgBandwidth\":9500000},"
                + "{\"tier\":\"1080p\",\"renditionId\":\"" + rnd1080 + "\",\"renditionPrefix\":\"" + pfx1080.value()
                + "\",\"playlist\":\"playlist.m3u8\",\"init\":\"init.mp4\",\"w\":1920,\"h\":804,\"fps\":25.000,"
                + "\"codecs\":\"avc1.640028\",\"level\":\"4.0\",\"bandwidth\":4200000,\"avgBandwidth\":3200000}"
                + "]}";

        List<VideoVariant> parsed = MediaHlsPlaybackContractService.parseVideoVariants(
                renditionsJson, pkgPfx.value(), HlsEncodingProfile.EFFICIENT_H264_V1.id(), 147_200L, 128_000L
        );
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).variantBasePrefix()).isEqualTo(pfx4k.value());
        assertThat(parsed.get(1).variantBasePrefix()).isEqualTo(pfx1080.value());
        assertThat(parsed.get(0).bandwidth()).isEqualTo(12_147_200L);
        assertThat(parsed.get(0).codecs()).isEqualTo("avc1.640033,mp4a.40.2");
        assertThat(parsed.get(0).frameRate()).isEqualTo(25.0);

        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        String dynamicMaster = composer.composeAuthorizedDynamicMaster(
                "https://cdn.kiemlai.test",
                pkgPfx.value(),
                parsed,
                List.of(
                        new AudioRendition(HlsStorageDestination.PUBLIC_HLS, "vi", "Tiếng Việt", true, true,
                                "https://cdn.kiemlai.test/hls/a/pubtoken/playlist.m3u8"),
                        new AudioRendition(HlsStorageDestination.PRIVATE_HLS, "zh", "Thuyết minh VIP", false, false,
                                "https://audio.kiemlai.test/t/signed-jwt-token/playlist.m3u8")
                ),
                true
        );

        assertThat(dynamicMaster)
                .contains("#EXT-X-INDEPENDENT-SEGMENTS")
                .contains("https://cdn.kiemlai.test/" + pfx4k.value() + "playlist.m3u8")
                .contains("https://cdn.kiemlai.test/" + pfx1080.value() + "playlist.m3u8")
                .contains("FRAME-RATE=25.000")
                .contains("RESOLUTION=3840x1608")
                .contains("RESOLUTION=1920x804")
                .contains("CODECS=\"avc1.640033,mp4a.40.2\"")
                .contains("AUDIO=\"aud-main\"")
                .contains("https://audio.kiemlai.test/t/signed-jwt-token/playlist.m3u8");

        // Relative shared VIDEO_ONLY master resolves cleanly across hls/v/<pkg>/ -> ../../r/<rnd>/playlist.m3u8
        String relativeMaster = composer.composeSharedVideoOnlyMasterRelative(pkgPfx.value(), parsed, true);
        String r4kToken = pfx4k.value().substring("hls/r/".length());
        String r1080Token = pfx1080.value().substring("hls/r/".length());
        assertThat(relativeMaster)
                .contains("../../r/" + r4kToken + "playlist.m3u8")
                .contains("../../r/" + r1080Token + "playlist.m3u8");
    }

    @Test
    @DisplayName("T & S: Arbitrary URL in persisted renditionPrefix fails closed; static public master rejects private Worker URI")
    void rejectsArbitraryUrlAndPrivateLeakage() {
        String maliciousJson = "{\"profile\":\"efficient-h264-v1\",\"video\":[{"
                + "\"tier\":\"2160p\",\"renditionPrefix\":\"https://evil.example.com/hls/r/abc/\","
                + "\"playlist\":\"playlist.m3u8\",\"w\":3840,\"h\":2160,\"codecs\":\"avc1.640033\",\"bandwidth\":10000000}]}";
        assertThat(MediaHlsPlaybackContractService.parseVideoVariants(
                maliciousJson, "hls/v/pkg/", "efficient-h264-v1", 0L, 0L
        )).isEmpty();

        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        assertThatThrownBy(() -> composer.composeStaticPublicMaster(
                "https://cdn.kiemlai.test",
                "hls/v/pkg/",
                List.of(new VideoVariant(5_000_000L, "1920x1080", "avc1.640028", "1080p/playlist.m3u8")),
                List.of(new AudioRendition(HlsStorageDestination.PRIVATE_HLS, "vi", "VIP", true, true,
                        "https://audio.kiemlai.test/t/tok/playlist.m3u8"))
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-PUBLIC");
    }

    @Test
    @DisplayName("U: Legacy single-prefix manifests preserved and legacy purge scope cannot reach immutable rendition prefixes")
    void legacyManifestPreservedAndPurgeCannotReachRenditionPrefixes() {
        String legacyJson = "[{\"label\":\"1080p\",\"w\":1920,\"h\":1080,\"bandwidth\":5000000,\"codecs\":\"avc1.640028\"}]";
        List<VideoVariant> legacyVariants = MediaHlsPlaybackContractService.parseVideoVariants(
                legacyJson, "hls/v/legacytoken/", null, 0L, 0L
        );
        assertThat(legacyVariants).hasSize(1);
        assertThat(legacyVariants.get(0).variantBasePrefix()).isNull();
        assertThat(legacyVariants.get(0).relativePlaylistPath()).isEqualTo("1080p/playlist.m3u8");

        UUID assetId = UUID.randomUUID();
        StorageKey rndPfx = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2);
        assertThatThrownBy(() -> HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, rndPfx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Shared immutable rendition prefix");
    }

    @Test
    @DisplayName("R & S: Audio reuse compatibility rejects mismatched segment duration, excessive duration drift, and private-on-public downgrade")
    void audioRebindingCompatibilityValidation() {
        UUID vidAssetId = UUID.randomUUID();
        UUID audAssetId = UUID.randomUUID();
        UUID p1Id = UUID.randomUUID();
        UUID p2Id = UUID.randomUUID();

        TrackPackageRecord p1 = HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p1Id, vidAssetId, UUID.randomUUID(), "[]", 0L);
        TrackPackageRecord p2 = HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p2Id, vidAssetId, UUID.randomUUID(), "[]", 0L);

        MediaAsset publicAudio = MediaAsset.registerInitial(audAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "aud", NOW);

        // Compatible PUBLIC audio -> succeeds
        TrackPackageRecord compatibleAudio = new TrackPackageRecord(
                UUID.randomUUID(), audAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                "hls/a/tok/", "hls/a/tok/playlist.m3u8", "b".repeat(64),
                p1Id, 4, 120.2, 48000, 2, "{}", "{}", 1_000_000L, 32, "READY", NOW, NOW, NOW
        );
        CompleteVerifiedIncrementalHlsPublicationUseCase.validateDependentAudioPackagesCompatibleForRebinding(
                p1, p2, List.of(compatibleAudio), Map.of(audAssetId, publicAudio)
        );

        // Segment duration mismatch (6s vs 4s) -> rejected!
        TrackPackageRecord wrongSegDurAudio = new TrackPackageRecord(
                UUID.randomUUID(), audAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                "hls/a/tok2/", "hls/a/tok2/playlist.m3u8", "b".repeat(64),
                p1Id, 6, 120.0, 48000, 2, "{}", "{}", 1_000_000L, 22, "READY", NOW, NOW, NOW
        );
        assertThatThrownBy(() -> CompleteVerifiedIncrementalHlsPublicationUseCase.validateDependentAudioPackagesCompatibleForRebinding(
                p1, p2, List.of(wrongSegDurAudio), Map.of(audAssetId, publicAudio)
        )).isInstanceOf(HybridAudioPackageTargetConflictException.class).hasMessageContaining("segment duration");

        // Excessive duration drift (125s vs 120s) -> rejected!
        TrackPackageRecord driftedAudio = new TrackPackageRecord(
                UUID.randomUUID(), audAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                "hls/a/tok3/", "hls/a/tok3/playlist.m3u8", "b".repeat(64),
                p1Id, 4, 125.0, 48000, 2, "{}", "{}", 1_000_000L, 33, "READY", NOW, NOW, NOW
        );
        assertThatThrownBy(() -> CompleteVerifiedIncrementalHlsPublicationUseCase.validateDependentAudioPackagesCompatibleForRebinding(
                p1, p2, List.of(driftedAudio), Map.of(audAssetId, publicAudio)
        )).isInstanceOf(HybridAudioPackageTargetConflictException.class).hasMessageContaining("duration drift");

        // Private audio asset attempting PUBLIC_HLS binding -> rejected (no visibility downgrade!)
        MediaAsset privateAudio = MediaAsset.registerInitial(audAssetId, MediaType.AUDIO, MediaVisibility.PRIVATE, "vip", NOW);
        assertThatThrownBy(() -> CompleteVerifiedIncrementalHlsPublicationUseCase.validateDependentAudioPackagesCompatibleForRebinding(
                p1, p2, List.of(compatibleAudio), Map.of(audAssetId, privateAudio)
        )).isInstanceOf(HybridAudioPackageTargetConflictException.class).hasMessageContaining("PUBLIC_HLS");
    }
}
