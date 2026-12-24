package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.AssetRenditionStorageSnapshot;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.StorageKey;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JpaMediaHlsVideoRenditionAdapterTest {

    private static final ContentHash SOURCE_SHA = ContentHash.of("a".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("b".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("c".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("d".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("e".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("f".repeat(64));
    private static final ContentHash TIMELINE =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));
    private static final HlsRenditionObjectInventory INVENTORY_23M = sampleInventory(23_604_824L);
    private static final HlsRenditionObjectInventory INVENTORY_99M = sampleInventory(99_999_999L);
    private static final Instant T0 = Instant.parse("2026-04-20T00:00:00Z");

    private static HlsRenditionObjectInventory sampleInventory(long totalBytes) {
        long p = 512L;
        long i = 1624L;
        long rem = totalBytes - p - i;
        long s1 = rem / 3L;
        long s2 = rem / 3L;
        long s3 = rem - s1 - s2;
        return HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", p, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", i, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", s1, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00002.m4s", s2, SEG2_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00003.m4s", s3, SEG3_SHA)
        ));
    }

    @Test
    void enforcesCanonicalOwnershipOptimisticVersionAndImmutabilityOnSave() {
        var rendRepo = mock(SpringDataMediaHlsVideoRenditionJpaRepository.class);
        var refRepo = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.class);
        var pkgRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        var legacyRepo = mock(SpringDataMediaVideoHlsPackageJpaRepository.class);
        var adapter = new JpaMediaHlsVideoRenditionAdapter(rendRepo, refRepo, pkgRepo, legacyRepo);

        UUID id = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);

        // 1. Mismatched V2 prefix UUID rejected before touching repository
        StorageKey wrongPrefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2);
        MediaHlsVideoRendition mismatchedPrefix = buildVerified(id, renditionUuid, assetId, versionId, wrongPrefix,
                INVENTORY_23M, INVENTORY_23M.toCanonicalJson(), HlsVideoRenditionStatus.VERIFIED_AVAILABLE, 1L);
        assertThrows(IllegalArgumentException.class, () -> adapter.save(mismatchedPrefix));
        verify(rendRepo, never()).findByIdForUpdate(id.toString());

        MediaHlsVideoRenditionJpaEntity existingEntity = verifiedEntity(id, renditionUuid, assetId, versionId, prefix, 2L,
                "VERIFIED_AVAILABLE", INVENTORY_23M.toCanonicalJson());
        when(rendRepo.findByIdForUpdate(id.toString())).thenReturn(Optional.of(existingEntity));

        // 2. Stale persistenceVersion rejected
        MediaHlsVideoRendition staleVersion = buildVerified(id, renditionUuid, assetId, versionId, prefix,
                INVENTORY_23M, INVENTORY_23M.toCanonicalJson(), HlsVideoRenditionStatus.VERIFIED_AVAILABLE, 1L);
        assertThrows(OptimisticLockingFailureException.class, () -> adapter.save(staleVersion));

        // 3. Projection (null objectsManifestJson) attempting to overwrite non-null inventory rejected
        MediaHlsVideoRendition projectionSave = buildVerified(id, renditionUuid, assetId, versionId, prefix,
                INVENTORY_23M, null, HlsVideoRenditionStatus.VERIFIED_AVAILABLE, 2L);
        assertThrows(IllegalStateException.class, () -> adapter.save(projectionSave));

        // 4. Attempting to mutate verified evidence (totalSizeBytes) on VERIFIED_AVAILABLE row rejected
        MediaHlsVideoRendition mutatedEvidence = buildVerified(id, renditionUuid, assetId, versionId, prefix,
                INVENTORY_99M, INVENTORY_99M.toCanonicalJson(), HlsVideoRenditionStatus.VERIFIED_AVAILABLE, 2L);
        assertThrows(IllegalStateException.class, () -> adapter.save(mutatedEvidence));

        // 5. Attempting to resurrect MISSING_UNVERIFIED -> VERIFIED_AVAILABLE rejected
        MediaHlsVideoRenditionJpaEntity missingEntity = verifiedEntity(id, renditionUuid, assetId, versionId, prefix, 3L,
                "MISSING_UNVERIFIED", INVENTORY_23M.toCanonicalJson());
        when(rendRepo.findByIdForUpdate(id.toString())).thenReturn(Optional.of(missingEntity));
        MediaHlsVideoRendition resurrect = buildVerified(id, renditionUuid, assetId, versionId, prefix,
                INVENTORY_23M, INVENTORY_23M.toCanonicalJson(), HlsVideoRenditionStatus.VERIFIED_AVAILABLE, 3L);
        assertThrows(IllegalStateException.class, () -> adapter.save(resurrect));
    }

    @Test
    void sortsAndDeduplicatesIdsBeforeLockingAndExcludesMediumTextOnDiscoveryProjection() {
        var rendRepo = mock(SpringDataMediaHlsVideoRenditionJpaRepository.class);
        var refRepo = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.class);
        var pkgRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        var adapter = new JpaMediaHlsVideoRenditionAdapter(rendRepo, refRepo, pkgRepo);

        UUID idHigh = UUID.fromString("ffffffff-0000-4000-8000-000000000002");
        UUID idLow = UUID.fromString("00000001-0000-4000-8000-000000000001");
        when(rendRepo.findByIdsForUpdateOrderByIdAsc(List.of(idLow.toString(), idHigh.toString())))
                .thenReturn(List.of());

        adapter.findByIdsForUpdateOrderByIdAsc(List.of(idHigh, idLow, idHigh));
        verify(rendRepo).findByIdsForUpdateOrderByIdAsc(List.of(idLow.toString(), idHigh.toString()));

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);

        var proj = mock(SpringDataMediaHlsVideoRenditionJpaRepository.RenditionMetadataProjection.class);
        when(proj.getId()).thenReturn(idLow.toString());
        when(proj.getRenditionUuid()).thenReturn(renditionUuid.toString());
        when(proj.getAssetId()).thenReturn(assetId.toString());
        when(proj.getSourceVersionId()).thenReturn(versionId.toString());
        when(proj.getSourceVersionNumber()).thenReturn(1);
        when(proj.getSourceContentSha256()).thenReturn(SOURCE_SHA.value());
        when(proj.getQualityTier()).thenReturn("2160p");
        when(proj.getEncodingProfile()).thenReturn(HlsEncodingProfile.EFFICIENT_H264_V1.id());
        when(proj.getEffectiveX264Preset()).thenReturn("slow");
        when(proj.getEffectiveSegmentDurationSeconds()).thenReturn(8);
        when(proj.getVisibilityScope()).thenReturn(HlsRenditionVisibilityScope.PUBLIC_DELIVERY.name());
        when(proj.getStorageProviderId()).thenReturn("r2-hls");
        when(proj.getStorageBucketName()).thenReturn("kiemlai-hls-public");
        when(proj.getRenditionPrefix()).thenReturn(prefix.value());
        when(proj.getPlaylistKey()).thenReturn(prefix.value() + "playlist.m3u8");
        when(proj.getInitSegmentKey()).thenReturn(prefix.value() + "init.mp4");
        when(proj.getAttemptFenceToken()).thenReturn("attempt-1");
        when(proj.getInitSegmentSha256()).thenReturn(INIT_SHA.value());
        when(proj.getActualCodecString()).thenReturn("avc1.640033");
        when(proj.getActualWidth()).thenReturn(3840);
        when(proj.getActualHeight()).thenReturn(1608);
        when(proj.getActualFrameRate()).thenReturn(25.0);
        when(proj.getActualH264Profile()).thenReturn("High");
        when(proj.getActualH264Level()).thenReturn("5.1");
        when(proj.getVerifiedMaxRefFrames()).thenReturn(4);
        when(proj.getBitstreamProvenance()).thenReturn("SPS_AVCC_VERIFIED");
        when(proj.getSegmentCount()).thenReturn(3);
        when(proj.getDurationSeconds()).thenReturn(21.64);
        when(proj.getSegmentTimelineDigestSha256()).thenReturn(TIMELINE.value());
        when(proj.getInventoryDigestSha256()).thenReturn(INVENTORY_23M.canonicalInventoryDigest().value());
        when(proj.getPeakBitrateBps()).thenReturn(8_500_000L);
        when(proj.getAverageBitrateBps()).thenReturn(7_000_000L);
        when(proj.getTotalSizeBytes()).thenReturn(23_604_824L);
        when(proj.getObjectCount()).thenReturn(5);
        when(proj.getStatus()).thenReturn("VERIFIED_AVAILABLE");
        when(proj.getVerifiedAt()).thenReturn(T0.plusSeconds(10));
        when(proj.getCreatedAt()).thenReturn(T0);
        when(proj.getUpdatedAt()).thenReturn(T0.plusSeconds(10));
        when(proj.getPersistenceVersion()).thenReturn(1L);

        when(rendRepo.findVerifiedMetadataByAssetAndSourceVersion(assetId.toString(), versionId.toString()))
                .thenReturn(List.of(proj));

        List<MediaHlsVideoRendition> discovered = adapter.findVerifiedByAssetAndSourceVersion(assetId, versionId);
        assertEquals(1, discovered.size());
        assertNull(discovered.get(0).getObjectsManifestJson());
        assertEquals(INVENTORY_23M.canonicalInventoryDigest(), discovered.get(0).getInventoryDigestSha256());
    }

    @Test
    void summarizeStorageByAssetIdSeparatesExclusiveSharedRefLegacyCombinedAndUnknownStaging() {
        var rendRepo = mock(SpringDataMediaHlsVideoRenditionJpaRepository.class);
        var refRepo = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.class);
        var pkgRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        var legacyRepo = mock(SpringDataMediaVideoHlsPackageJpaRepository.class);
        var adapter = new JpaMediaHlsVideoRenditionAdapter(rendRepo, refRepo, pkgRepo, legacyRepo);

        UUID assetId = UUID.randomUUID();
        String assetIdStr = assetId.toString();

        var verifiedAgg = mock(SpringDataMediaHlsVideoRenditionJpaRepository.RenditionStatusStorageAggregate.class);
        when(verifiedAgg.getStatus()).thenReturn("VERIFIED_AVAILABLE");
        when(verifiedAgg.getRenditionCount()).thenReturn(2L);
        when(verifiedAgg.getTotalBytes()).thenReturn(2_400_000_000L);
        when(verifiedAgg.getUnknownSizeCount()).thenReturn(0L);

        var stagingAgg = mock(SpringDataMediaHlsVideoRenditionJpaRepository.RenditionStatusStorageAggregate.class);
        when(stagingAgg.getStatus()).thenReturn("STAGING");
        when(stagingAgg.getRenditionCount()).thenReturn(1L);
        when(stagingAgg.getTotalBytes()).thenReturn(0L);
        when(stagingAgg.getUnknownSizeCount()).thenReturn(1L);

        var purgedAgg = mock(SpringDataMediaHlsVideoRenditionJpaRepository.RenditionStatusStorageAggregate.class);
        when(purgedAgg.getStatus()).thenReturn("PURGED");
        when(purgedAgg.getRenditionCount()).thenReturn(1L);
        when(purgedAgg.getTotalBytes()).thenReturn(500_000_000L);

        when(rendRepo.summarizeByAssetIdGroupedByStatus(assetIdStr)).thenReturn(List.of(verifiedAgg, stagingAgg, purgedAgg));

        var activeRefAgg = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.RefRoleAggregate.class);
        when(activeRefAgg.getRefRole()).thenReturn("ACTIVE_PACKAGE");
        when(activeRefAgg.getRefCount()).thenReturn(2L);
        when(activeRefAgg.getLogicalBytes()).thenReturn(2_400_000_000L);
        when(refRepo.summarizeRefLogicalStorageByAssetId(assetIdStr)).thenReturn(List.of(activeRefAgg));
        when(rendRepo.sumRollbackOnlyUniqueRenditionBytesByAssetId(assetIdStr)).thenReturn(0L);

        var videoPkgAgg = mock(SpringDataMediaHlsTrackPackageJpaRepository.TrackPackageModeStorageAggregate.class);
        when(videoPkgAgg.getPackageMode()).thenReturn("VIDEO_ONLY");
        when(videoPkgAgg.getExclusiveBytes()).thenReturn(120_000_000L);
        when(videoPkgAgg.getSharedRefBytes()).thenReturn(4_096L);

        var audioPkgAgg = mock(SpringDataMediaHlsTrackPackageJpaRepository.TrackPackageModeStorageAggregate.class);
        when(audioPkgAgg.getPackageMode()).thenReturn("AUDIO_ONLY");
        when(audioPkgAgg.getExclusiveBytes()).thenReturn(26_000_000L);
        when(audioPkgAgg.getSharedRefBytes()).thenReturn(0L);

        when(pkgRepo.summarizeNonPurgedBytesByAssetIdGroupedByMode(assetIdStr))
                .thenReturn(List.of(videoPkgAgg, audioPkgAgg));
        when(legacyRepo.sumNonPurgedBytesByAssetId(assetIdStr)).thenReturn(80_000_000L);

        AssetRenditionStorageSnapshot snap = adapter.summarizeStorageByAssetId(assetId);

        assertEquals(2_400_000_000L, snap.verifiedUniqueRenditionBytes());
        assertEquals(1L, snap.stagingUnknownSizeRenditionCount());
        assertEquals(500_000_000L, snap.purgedHistoricalRenditionBytes());
        assertEquals(120_000_000L, snap.exclusiveLegacyVideoPackageBytes());
        assertEquals(4_096L, snap.sharedRefVideoPackageManifestBytes());
        assertEquals(80_000_000L, snap.legacyCombinedVideoPackageBytes());
        assertEquals(26_000_000L, snap.audioOwnedPackageBytes());
    }

    private static MediaHlsVideoRendition buildVerified(
            UUID id, UUID renditionUuid, UUID assetId, UUID versionId, StorageKey prefix,
            HlsRenditionObjectInventory inv, String manifestJson, HlsVideoRenditionStatus status, long version
    ) {
        return MediaHlsVideoRendition.reconstitute(
                id, renditionUuid, assetId, versionId, 1, SOURCE_SHA, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix,
                StorageKey.of(prefix.value() + "playlist.m3u8"),
                StorageKey.of(prefix.value() + "init.mp4"),
                "attempt-1", INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE, inv.canonicalInventoryDigest(), 8_500_000L, 7_000_000L,
                inv.totalSizeBytes(), inv.objectCount(), manifestJson,
                T0.plusSeconds(10), status, null, null, null, null, null, T0, T0.plusSeconds(10), version
        );
    }

    private static MediaHlsVideoRenditionJpaEntity verifiedEntity(
            UUID id, UUID renditionUuid, UUID assetId, UUID versionId, StorageKey prefix,
            long version, String status, String manifestJson
    ) {
        MediaHlsVideoRenditionJpaEntity e = new MediaHlsVideoRenditionJpaEntity(
                id.toString(), renditionUuid.toString(), assetId.toString(), versionId.toString(), 1,
                SOURCE_SHA.value(), "2160p", HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY.name(), "r2-hls", "kiemlai-hls-public",
                prefix.value(), prefix.value() + "playlist.m3u8", prefix.value() + "init.mp4",
                "attempt-1", status, T0, T0.plusSeconds(10)
        );
        e.setInitSegmentSha256(INIT_SHA.value());
        e.setActualCodecString("avc1.640033");
        e.setActualWidth(3840);
        e.setActualHeight(1608);
        e.setActualFrameRate(25.0);
        e.setActualH264Profile("High");
        e.setActualH264Level("5.1");
        e.setVerifiedMaxRefFrames(4);
        e.setBitstreamProvenance("SPS_AVCC_VERIFIED");
        e.setColorMetadataJson("{\"pixFmt\":\"yuv420p\"}");
        e.setSegmentCount(3);
        e.setDurationSeconds(21.64);
        e.setSegmentTimelineDigestSha256(TIMELINE.value());
        e.setInventoryDigestSha256(INVENTORY_23M.canonicalInventoryDigest().value());
        e.setPeakBitrateBps(8_500_000L);
        e.setAverageBitrateBps(7_000_000L);
        e.setTotalSizeBytes(23_604_824L);
        e.setObjectCount(5);
        e.setObjectsManifestJson(manifestJson);
        e.setVerifiedAt(T0.plusSeconds(10));
        e.setExistingVersion(version);
        return e;
    }
}
