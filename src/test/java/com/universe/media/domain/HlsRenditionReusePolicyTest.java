package com.universe.media.domain;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.domain.HlsRenditionReusePolicy.Decision;
import com.universe.media.domain.HlsRenditionReusePolicy.MediaTimelineProof;
import com.universe.media.domain.HlsRenditionReusePolicy.ObjectInventoryEntry;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionReusePolicy.ReuseEvaluation;
import com.universe.media.domain.HlsRenditionReusePolicy.ReuseTarget;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlsRenditionReusePolicyTest {

    private static final ContentHash SOURCE_SHA = ContentHash.of("1".repeat(64));
    private static final ContentHash OTHER_SHA = ContentHash.of("2".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("3".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("4".repeat(64));
    private static final ContentHash WRONG_PLAYLIST_SHA = ContentHash.of("5".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("6".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("7".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("8".repeat(64));
    private static final ContentHash TIMELINE_A =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));
    private static final ContentHash TIMELINE_B =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(7.2, 8.8, 5.64));
    private static final HlsRenditionObjectInventory INVENTORY_OBJ = HlsRenditionObjectInventory.of(List.of(
            new HlsRenditionObjectInventory.Entry("playlist.m3u8", 512L, PLAYLIST_SHA),
            new HlsRenditionObjectInventory.Entry("init.mp4", 1624L, INIT_SHA),
            new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 8_000_000L, SEG1_SHA),
            new HlsRenditionObjectInventory.Entry("seg_00002.m4s", 8_000_000L, SEG2_SHA),
            new HlsRenditionObjectInventory.Entry("seg_00003.m4s", 7_602_688L, SEG3_SHA)
    ));
    private static final ContentHash INVENTORY_MISMATCH =
            HlsRenditionReusePolicy.computeObjectInventoryDigest(List.of(
                    new ObjectInventoryEntry("seg_00001.m4s", 8_000_000L, "9".repeat(64)),
                    new ObjectInventoryEntry("playlist.m3u8", 512L, PLAYLIST_SHA.value()),
                    new ObjectInventoryEntry("init.mp4", 1624L, INIT_SHA.value())
            ));
    private static final String COLOR_SDR = "{\"primaries\":\"bt709\",\"transfer\":\"bt709\",\"pixFmt\":\"yuv420p\"}";
    private static final Instant T0 = Instant.parse("2026-04-20T00:00:00Z");

    private final HlsRenditionReusePolicy policy = new HlsRenditionReusePolicy();

    @Test
    void platformIndependentTimelineAndInventoryDigestsUseExplicitLfLineSeparators() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] expectedBytes = md.digest("8.000\n8.000\n5.640\n".getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte b : expectedBytes) {
            hex.append(String.format("%02x", b));
        }
        assertEquals(ContentHash.of(hex.toString()), TIMELINE_A);

        ContentHash reordered = HlsRenditionReusePolicy.computeObjectInventoryDigest(List.of(
                new ObjectInventoryEntry("init.mp4", 1624L, INIT_SHA.value()),
                new ObjectInventoryEntry("playlist.m3u8", 512L, PLAYLIST_SHA.value()),
                new ObjectInventoryEntry("seg_00001.m4s", 8_000_000L, SEG1_SHA.value()),
                new ObjectInventoryEntry("seg_00002.m4s", 8_000_000L, SEG2_SHA.value()),
                new ObjectInventoryEntry("seg_00003.m4s", 7_602_688L, SEG3_SHA.value())
        ));
        assertEquals(INVENTORY_OBJ.canonicalInventoryDigest(), reordered);
    }

    @Test
    void compatible4kRenditionWithGroundedTimelineProofAndMatchingAuthoritativePlaylistEvaluatesSafeToReuse() {
        MediaHlsVideoRendition r4k = buildVerified4kRendition(1L, INVENTORY_OBJ.toCanonicalJson());
        ReuseTarget target = defaultTargetFor(r4k, groundedProof(TIMELINE_A, 0.0, 0.25));
        RemoteVerificationReceipt receipt = freshReceiptFor(r4k, 1L, PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600));

        ReuseEvaluation eval = policy.evaluate(r4k, target, receipt, T0.plusSeconds(120));

        assertEquals(Decision.SAFE_TO_REUSE, eval.decision());
        assertTrue(eval.isSafeToReuse());
        assertEquals("VERIFIED_COMPATIBLE", eval.reasonCode());
    }

    @Test
    void enforcesAuthoritativePlaylistHashComparisonAndRejectsUnhydratedProjection() {
        // Unhydrated lightweight projection (objectsManifestJson == null) -> REVERIFICATION_REQUIRED (NEVER SAFE_TO_REUSE!)
        MediaHlsVideoRendition projection = buildVerified4kRendition(1L, null);
        ReuseTarget projTarget = defaultTargetFor(projection, groundedProof(TIMELINE_A, 0.0, 0.25));
        RemoteVerificationReceipt projReceipt = freshReceiptFor(projection, 1L, PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600));
        ReuseEvaluation unhydratedEval = policy.evaluate(projection, projTarget, projReceipt, T0.plusSeconds(120));
        assertEquals(Decision.REVERIFICATION_REQUIRED, unhydratedEval.decision());
        assertEquals("AUTHORITATIVE_INVENTORY_NOT_HYDRATED", unhydratedEval.reasonCode());

        // Hydrated rendition with mismatched remote verifiedPlaylistSha256 -> INCOMPATIBLE!
        MediaHlsVideoRendition hydrated = buildVerified4kRendition(1L, INVENTORY_OBJ.toCanonicalJson());
        ReuseTarget target = defaultTargetFor(hydrated, groundedProof(TIMELINE_A, 0.0, 0.25));
        RemoteVerificationReceipt wrongPlaylistReceipt = freshReceiptFor(
                hydrated, 1L, WRONG_PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600)
        );
        ReuseEvaluation playlistMismatch = policy.evaluate(hydrated, target, wrongPlaylistReceipt, T0.plusSeconds(120));
        assertEquals(Decision.INCOMPATIBLE, playlistMismatch.decision());
        assertEquals("REMOTE_PLAYLIST_HASH_MISMATCH", playlistMismatch.reasonCode());
    }

    @Test
    void nominalPlaylistDurationsWithoutGroundedMediaTimelineProofNeverReturnSafeToReuse() {
        MediaHlsVideoRendition r4k = buildVerified4kRendition(1L, INVENTORY_OBJ.toCanonicalJson());
        RemoteVerificationReceipt receipt = freshReceiptFor(r4k, 1L, PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600));

        assertEquals("MISSING_MEDIA_TIMELINE_PROOF",
                policy.evaluate(r4k, defaultTargetFor(r4k, null), receipt, T0.plusSeconds(120)).reasonCode());

        MediaTimelineProof unverifiedPts = new MediaTimelineProof(true, true, false, true, TIMELINE_A, 0.0, 0.25);
        assertEquals(Decision.REVERIFICATION_REQUIRED,
                policy.evaluate(r4k, defaultTargetFor(r4k, unverifiedPts), receipt, T0.plusSeconds(120)).decision());

        MediaTimelineProof skewed = new MediaTimelineProof(true, true, true, true, TIMELINE_B, 0.80, 0.25);
        assertEquals("SEGMENT_BOUNDARY_TIMELINE_SKEW",
                policy.evaluate(r4k, defaultTargetFor(r4k, skewed), receipt, T0.plusSeconds(120)).reasonCode());
    }

    @Test
    void strengthensReceiptBindingGenerationInventoryIdentityIntegrityAndValidityWindow() {
        MediaHlsVideoRendition r4k = buildVerified4kRendition(2L, INVENTORY_OBJ.toCanonicalJson());
        ReuseTarget target = defaultTargetFor(r4k, groundedProof(TIMELINE_A, 0.0, 0.25));

        assertEquals("REMOTE_RECEIPT_MISSING", policy.evaluate(r4k, target, null, T0.plusSeconds(120)).reasonCode());

        RemoteVerificationReceipt staleGen = freshReceiptFor(r4k, 1L, PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600));
        assertEquals("REMOTE_RECEIPT_BINDING_MISMATCH",
                policy.evaluate(r4k, target, staleGen, T0.plusSeconds(120)).reasonCode());

        RemoteVerificationReceipt inventoryMismatch = new RemoteVerificationReceipt(
                r4k.getId(), 2L, r4k.getStorageProviderId(), r4k.getStorageBucketName(),
                r4k.getRenditionPrefix(), INVENTORY_MISMATCH, PLAYLIST_SHA, INIT_SHA,
                r4k.getObjectCount(), r4k.getTotalSizeBytes(), true, true, true,
                T0.plusSeconds(60), T0.plusSeconds(3600)
        );
        assertEquals("REMOTE_INVENTORY_IDENTITY_MISMATCH",
                policy.evaluate(r4k, target, inventoryMismatch, T0.plusSeconds(120)).reasonCode());

        RemoteVerificationReceipt unverifiedIntegrity = new RemoteVerificationReceipt(
                r4k.getId(), 2L, r4k.getStorageProviderId(), r4k.getStorageBucketName(),
                r4k.getRenditionPrefix(), INVENTORY_OBJ.canonicalInventoryDigest(), PLAYLIST_SHA, INIT_SHA,
                r4k.getObjectCount(), r4k.getTotalSizeBytes(), true, true, false,
                T0.plusSeconds(60), T0.plusSeconds(3600)
        );
        assertEquals("REMOTE_INTEGRITY_UNVERIFIED",
                policy.evaluate(r4k, target, unverifiedIntegrity, T0.plusSeconds(120)).reasonCode());

        RemoteVerificationReceipt expiredWindow = freshReceiptFor(r4k, 2L, PLAYLIST_SHA, T0.plusSeconds(10), T0.plusSeconds(100));
        assertEquals("REMOTE_RECEIPT_EXPIRED",
                policy.evaluate(r4k, target, expiredWindow, T0.plusSeconds(120)).reasonCode());

        RemoteVerificationReceipt missingObj = new RemoteVerificationReceipt(
                r4k.getId(), 2L, r4k.getStorageProviderId(), r4k.getStorageBucketName(),
                r4k.getRenditionPrefix(), INVENTORY_OBJ.canonicalInventoryDigest(), PLAYLIST_SHA, INIT_SHA,
                r4k.getObjectCount(), r4k.getTotalSizeBytes(), false, false, false,
                T0.plusSeconds(60), T0.plusSeconds(3600)
        );
        assertEquals(Decision.UNAVAILABLE_OR_RETIRED,
                policy.evaluate(r4k, target, missingObj, T0.plusSeconds(120)).decision());
    }

    @Test
    void rejectsCrossSourceMixedSegmentDurationAndUnavailableStates() {
        MediaHlsVideoRendition r4k = buildVerified4kRendition(1L, INVENTORY_OBJ.toCanonicalJson());
        RemoteVerificationReceipt receipt = freshReceiptFor(r4k, 1L, PLAYLIST_SHA, T0.plusSeconds(60), T0.plusSeconds(3600));
        MediaTimelineProof proof = groundedProof(TIMELINE_A, 0.0, 0.25);

        ReuseTarget otherSha = new ReuseTarget(
                r4k.getAssetId(), r4k.getSourceVersionId(), 1, OTHER_SHA,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                25.0, 21.64, 3, proof, COLOR_SDR
        );
        assertEquals("SOURCE_SHA256_MISMATCH", policy.evaluate(r4k, otherSha, receipt, T0.plusSeconds(120)).reasonCode());

        ReuseTarget sixSecondTarget = new ReuseTarget(
                r4k.getAssetId(), r4k.getSourceVersionId(), 1, SOURCE_SHA,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                25.0, 21.64, 3, proof, COLOR_SDR
        );
        assertEquals("SEGMENT_DURATION_MISMATCH", policy.evaluate(r4k, sixSecondTarget, receipt, T0.plusSeconds(120)).reasonCode());

        r4k.reserveForDeletion("fence-1", T0.plusSeconds(100), T0.plusSeconds(700));
        assertEquals(Decision.UNAVAILABLE_OR_RETIRED,
                policy.evaluate(r4k, defaultTargetFor(r4k, proof), receipt, T0.plusSeconds(120)).decision());
        assertFalse(policy.evaluate(r4k, defaultTargetFor(r4k, proof), receipt, T0.plusSeconds(120)).isSafeToReuse());
    }

    private static MediaTimelineProof groundedProof(ContentHash digest, Double observedSkew, Double maxAllowedSkew) {
        return new MediaTimelineProof(true, true, true, true, digest, observedSkew, maxAllowedSkew);
    }

    private static MediaHlsVideoRendition buildVerified4kRendition(long version, String manifestJson) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        return MediaHlsVideoRendition.reconstitute(
                UUID.randomUUID(), renditionUuid, assetId, versionId, 1, SOURCE_SHA,
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlistKey, initKey, "attempt-1",
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, COLOR_SDR,
                3, 21.64, TIMELINE_A, INVENTORY_OBJ.canonicalInventoryDigest(),
                8_500_000L, 7_100_000L, INVENTORY_OBJ.totalSizeBytes(), INVENTORY_OBJ.objectCount(),
                manifestJson, T0.plusSeconds(20), HlsVideoRenditionStatus.VERIFIED_AVAILABLE,
                null, null, null, null, null, T0, T0.plusSeconds(20), version
        );
    }

    private static ReuseTarget defaultTargetFor(MediaHlsVideoRendition r, MediaTimelineProof proof) {
        return new ReuseTarget(
                r.getAssetId(), r.getSourceVersionId(), r.getSourceVersionNumber(), r.getSourceContentSha256(),
                r.getEncodingProfile(), r.getEffectiveX264Preset(), r.getEffectiveSegmentDurationSeconds(),
                r.getVisibilityScope(), r.getStorageProviderId(), r.getStorageBucketName(),
                r.getActualFrameRate(), r.getDurationSeconds(), r.getSegmentCount(),
                proof, r.getColorMetadataJson()
        );
    }

    private static RemoteVerificationReceipt freshReceiptFor(
            MediaHlsVideoRendition r,
            long persistenceVersion,
            ContentHash playlistSha,
            Instant verifiedAt,
            Instant validUntil
    ) {
        return new RemoteVerificationReceipt(
                r.getId(), persistenceVersion, r.getStorageProviderId(), r.getStorageBucketName(),
                r.getRenditionPrefix(), r.getInventoryDigestSha256(), playlistSha, r.getInitSegmentSha256(),
                r.getObjectCount(), r.getTotalSizeBytes(), true, true, true, verifiedAt, validUntil
        );
    }
}
