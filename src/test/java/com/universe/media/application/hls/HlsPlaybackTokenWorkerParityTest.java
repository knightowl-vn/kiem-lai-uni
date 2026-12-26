package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies Java-to-Cloudflare-Worker token signing, key rotation, prefix-asset binding,
 * revocation epoch enforcement, and canonical path formatting parity.
 */
class HlsPlaybackTokenWorkerParityTest {

    private static final String SECRET_K1 = "test-signing-secret-k1-0123456789abcdef";
    private static final String SECRET_K2 = "test-signing-secret-k2-fedcba9876543210";

    @Test
    void issuesAndVerifiesWorkerCompatibleTokensWithKeyRotationAndStrictPrefixAssetParity() {
        UUID userId = UUID.fromString("55555555-5555-4555-8555-555555555555");
        UUID entryId = UUID.fromString("44444444-4444-4444-8444-444444444444");
        UUID trackId = UUID.fromString("33333333-3333-4333-8333-333333333333");
        UUID assetId = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID pkgUuid = UUID.fromString("22222222-2222-4222-8222-222222222222");
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        String legacyV1Prefix = "objects/hls/audio/" + assetId + "/v1/" + pkgUuid + "/";
        Instant now = Instant.ofEpochSecond(1760000100L);

        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setActiveKeyId("k2");
        props.setSigningKeys(Map.of("k1", SECRET_K1, "k2", SECRET_K2));
        props.setTokenTtl(Duration.ofSeconds(120));
        props.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");

        HlsPlaybackTokenService service = new HlsPlaybackTokenService(props);
        var issued = service.issuePrivateAudioToken(userId, entryId, trackId, assetId, prefix, 3L, now);

        assertThat(issued.keyId()).isEqualTo("k2");
        assertThat(issued.workerPlaylistUrl())
                .startsWith("https://audio.kiemlai.vn/t/")
                .endsWith("/playlist.m3u8");
        assertThat(issued.compactToken()).matches("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$");
        assertThat(issued.toString()).doesNotContain(issued.compactToken()).contains("[REDACTED]");

        var verified = service.verifyToken(issued.compactToken(), 3L, now.plusSeconds(60));
        assertThat(verified.keyId()).isEqualTo("k2");
        assertThat(verified.entryId()).isEqualTo(entryId);
        assertThat(verified.trackId()).isEqualTo(trackId);
        assertThat(verified.audioAssetId()).isEqualTo(assetId);
        assertThat(verified.basePrefix()).isEqualTo(prefix);
        assertThat(verified.revocationEpoch()).isEqualTo(3L);

        // Revocation epoch floor > token epoch fails closed
        assertThatThrownBy(() -> service.verifyToken(issued.compactToken(), 4L, now.plusSeconds(10)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("revoked");

        // Expired token fails closed
        assertThatThrownBy(() -> service.verifyToken(issued.compactToken(), 1L, now.plusSeconds(121)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("expired");

        // Legacy V1 prefix fails closed at issuance
        assertThatThrownBy(() -> service.issuePrivateAudioToken(userId, entryId, trackId, assetId, legacyV1Prefix, 3L, now))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("canonical V2 compact prefix");

        // Non-AUDIO_ONLY V2 video prefix fails closed at issuance
        String videoPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        assertThatThrownBy(() -> service.issuePrivateAudioToken(userId, entryId, trackId, assetId, videoPrefix, 3L, now))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
