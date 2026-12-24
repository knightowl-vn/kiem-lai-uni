package com.universe.media.domain;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsVideoRenditionDomainAndPrefixTest {

    private static final ContentHash SOURCE_SHA = ContentHash.of("a".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("b".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("c".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("d".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("e".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("f".repeat(64));
    private static final ContentHash TIMELINE_DIGEST =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));
    private static final Instant T0 = Instant.parse("2026-04-20T00:00:00Z");

    static HlsRenditionObjectInventory sampleInventory(long totalBytes) {
        long playlistBytes = 512L;
        long initBytes = 1624L;
        long remaining = totalBytes - playlistBytes - initBytes;
        long seg1 = remaining / 3L;
        long seg2 = remaining / 3L;
        long seg3 = remaining - seg1 - seg2;
        return HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", playlistBytes, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", initBytes, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", seg1, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00002.m4s", seg2, SEG2_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00003.m4s", seg3, SEG3_SHA)
        ));
    }

    @Test
    void stagingToVerifiedAvailableEnforcesImmutableEfficientProfileStrictSpsAndAuthoritativeInventory() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");

        HlsRenditionObjectInventory inv = sampleInventory(23_604_824L);

        MediaHlsVideoRendition rendition = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, versionId, 1, SOURCE_SHA,
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlistKey, initKey, "attempt-1", T0
        );

        assertEquals(HlsVideoRenditionStatus.STAGING, rendition.getStatus());
        assertFalse(rendition.getStatus().isReusableCandidate());

        // Reject unrelated empty "[]" inventory JSON
        var emptyInvEvidence = new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(),
                8_500_000L, 7_200_000L, inv.totalSizeBytes(), inv.objectCount(), "[]", T0.plusSeconds(30)
        );
        assertThrows(IllegalArgumentException.class,
                () -> rendition.markVerifiedAvailable("attempt-1", emptyInvEvidence, T0.plusSeconds(30)));

        // Reject caller-supplied digest diverging from objectsManifestJson
        var digestMismatchEvidence = new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, ContentHash.of("9".repeat(64)),
                8_500_000L, 7_200_000L, inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(30)
        );
        assertThrows(IllegalArgumentException.class,
                () -> rendition.markVerifiedAvailable("attempt-1", digestMismatchEvidence, T0.plusSeconds(30)));

        // Reject non-SPS provenance under EFFICIENT_H264_V1
        var weakEvidence = new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.FFPROBE_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(),
                8_500_000L, 7_200_000L, inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(30)
        );
        assertThrows(IllegalArgumentException.class,
                () -> rendition.markVerifiedAvailable("attempt-1", weakEvidence, T0.plusSeconds(30)));

        var validEvidence = new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(),
                8_500_000L, 7_200_000L, inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(30)
        );
        assertThrows(IllegalStateException.class,
                () -> rendition.markVerifiedAvailable("wrong-attempt", validEvidence, T0.plusSeconds(30)));

        rendition.markVerifiedAvailable("attempt-1", validEvidence, T0.plusSeconds(30));

        assertEquals(HlsVideoRenditionStatus.VERIFIED_AVAILABLE, rendition.getStatus());
        assertTrue(rendition.getStatus().isReusableCandidate());
        assertEquals(inv.canonicalInventoryDigest(), rendition.getInventoryDigestSha256());
        assertEquals(PLAYLIST_SHA, rendition.authoritativePlaylistSha256().orElseThrow());
        assertEquals(HlsVideoRenditionTier.P2160, rendition.standardTier().orElseThrow());

        assertThrows(IllegalStateException.class,
                () -> rendition.markVerifiedAvailable("attempt-1", validEvidence, T0.plusSeconds(60)));
    }

    @Test
    void objectInventoryParserRejectsUnsafePathsDuplicatesMissingPlaylistAndMalformedJson() {
        assertThrows(IllegalArgumentException.class, () -> HlsRenditionObjectInventory.parseStrict("[]"));
        assertThrows(IllegalArgumentException.class, () -> HlsRenditionObjectInventory.parseStrict("not-json"));
        assertThrows(IllegalArgumentException.class, () -> HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", 512L, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("../init.mp4", 1624L, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1000L, SEG1_SHA)
        )));
        assertThrows(IllegalArgumentException.class, () -> HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("init.mp4", 1624L, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1000L, SEG1_SHA)
        )));
        assertThrows(IllegalArgumentException.class, () -> HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", 512L, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", 1624L, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1000L, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1000L, SEG1_SHA)
        )));
    }

    @Test
    void efficientProfileRejectsNonSlowPresetAndNonInProgressRefRejectsReservationToken() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");

        assertThrows(IllegalArgumentException.class, () -> MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, versionId, 1, SOURCE_SHA,
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, "veryfast", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlistKey, initKey, "attempt-1", T0
        ));

        assertThrows(IllegalArgumentException.class, () -> new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), assetId, versionId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, "unexpected-token", T0
        ));
        assertThrows(IllegalArgumentException.class, () -> new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), assetId, versionId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "   ", T0
        ));
    }

    @Test
    void deletionReservationFencingAndFailedCleanupNeverRestoreVerifiedAvailable() {
        MediaHlsVideoRendition rendition = createVerifiedRendition("1080p", HlsStorageKeyFormat.V2);

        rendition.reserveForDeletion("fence-A", T0.plusSeconds(100), T0.plusSeconds(700));
        assertEquals(HlsVideoRenditionStatus.DELETION_RESERVED, rendition.getStatus());
        assertFalse(rendition.getStatus().acceptsNewPackageReferences());

        assertThrows(IllegalStateException.class, () -> rendition.beginPurge("fence-WRONG", T0.plusSeconds(110)));
        assertThrows(IllegalStateException.class, () -> rendition.beginPurge("fence-A", T0.plusSeconds(700)));

        rendition.beginPurge("fence-A", T0.plusSeconds(120));
        rendition.abortPurgeAsMissingUnverified("fence-A", "Partial delete interrupted", T0.plusSeconds(130));

        assertEquals(HlsVideoRenditionStatus.MISSING_UNVERIFIED, rendition.getStatus());
        assertNull(rendition.getDeletionFenceToken());
        assertFalse(rendition.getStatus().isReusableCandidate());

        rendition.reserveForDeletion("fence-B", T0.plusSeconds(200), T0.plusSeconds(800));
        rendition.beginPurge("fence-B", T0.plusSeconds(210));
        rendition.markPurged("fence-B", T0.plusSeconds(220));

        assertEquals(HlsVideoRenditionStatus.PURGED, rendition.getStatus());
        assertTrue(rendition.getStatus().isTerminal());
        assertNotNull(rendition.getPurgedAt());
    }

    @Test
    void canonicalPhysicalOwnershipRejectsMismatchedIdentityWrongKeysWrongBucketAndLegacyPrefixes() {
        UUID assetId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        UUID otherUuid = UUID.randomUUID();
        UUID packageUuid = UUID.randomUUID();

        StorageKey v2Prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey v1Prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V1);
        StorageKey playlist = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(v2Prefix, "playlist.m3u8");
        StorageKey init = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(v2Prefix, "init.mp4");
        StorageKey v2VideoPkgPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, packageUuid, HlsStorageKeyFormat.V2
        );

        var parsedV2 = HlsPackageKeyValidator.validateRenditionOwnership(
                assetId, 1, renditionUuid, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "kiemlai-hls-public", v2Prefix, playlist, init
        );
        assertEquals(renditionUuid, parsedV2.renditionUuid());

        assertThrows(IllegalArgumentException.class, () -> HlsPackageKeyValidator.validateRenditionOwnership(
                assetId, 1, otherUuid, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "kiemlai-hls-public", v2Prefix, playlist, init
        ));
        assertThrows(IllegalArgumentException.class, () -> HlsPackageKeyValidator.validateRenditionOwnership(
                assetId, 1, renditionUuid, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                StorageKeyAllocation.CANONICAL_BUCKETLESS_SENTINEL, v2Prefix, playlist, init
        ));
        assertThrows(IllegalArgumentException.class, () -> HlsPackageKeyValidator.validateRenditionOwnership(
                assetId, 1, packageUuid, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "kiemlai-hls-public", v2VideoPkgPrefix,
                StorageKey.of(v2VideoPkgPrefix.value() + "playlist.m3u8"),
                StorageKey.of(v2VideoPkgPrefix.value() + "init.mp4")
        ));

        for (HlsPackageMode mode : HlsPackageMode.values()) {
            assertThrows(IllegalArgumentException.class,
                    () -> HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(mode, v2Prefix));
            assertThrows(IllegalArgumentException.class,
                    () -> HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(mode, v1Prefix));
        }
        assertThrows(IllegalArgumentException.class,
                () -> HlsPackageKeyValidator.validatePurgeScope(
                        HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public", v2Prefix
                ));

        HlsPackageKeyValidator.assertDisjointPrefixes(v2VideoPkgPrefix, v2Prefix);
        assertThrows(IllegalArgumentException.class,
                () -> HlsPackageKeyValidator.assertDisjointPrefixes(v2Prefix, v2Prefix));
    }

    static MediaHlsVideoRendition createVerifiedRendition(String tier, HlsStorageKeyFormat format) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, format);
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        HlsRenditionObjectInventory inv = sampleInventory(9_500_000L);
        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, versionId, 1, SOURCE_SHA,
                tier, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlistKey, initKey, "attempt-1", T0
        );
        r.markVerifiedAvailable("attempt-1", new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640028", 1920, 804, 25.0, "High", "4.0", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED,
                "{\"primaries\":\"bt709\",\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(),
                3_500_000L, 2_800_000L, inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(),
                T0.plusSeconds(10)
        ), T0.plusSeconds(10));
        return r;
    }
}
