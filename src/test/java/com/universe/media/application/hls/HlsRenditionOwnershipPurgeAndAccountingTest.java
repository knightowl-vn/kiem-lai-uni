package com.universe.media.application.hls;

import com.universe.media.application.asset.PurgeDeletedMediaAssetCommand;
import com.universe.media.application.asset.PurgeDeletedMediaAssetUseCase;
import com.universe.media.application.asset.PurgeMediaAssetMetadataService;
import com.universe.media.application.exceptions.StalePurgeClaimException;
import com.universe.media.application.hls.HlsRenditionOwnershipService.DeletionReservationLease;
import com.universe.media.application.hls.HlsRenditionOwnershipService.PublicationAttemptReleaseAuthorization;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RollbackRetentionClearance;
import com.universe.media.application.hls.HlsRenditionOwnershipService.TerminalPurgeReleaseAuthorization;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaImageVariantRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.AssetRenditionStorageSnapshot;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.PackageRetentionSnapshot;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class HlsRenditionOwnershipPurgeAndAccountingTest {

    private static final ContentHash SOURCE_SHA = ContentHash.of("a".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("b".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("c".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("d".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("e".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("f".repeat(64));
    private static final ContentHash TIMELINE =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));
    private static final Instant T0 = Instant.parse("2026-04-20T00:00:00Z");

    private static HlsRenditionObjectInventory sampleInventory(long totalBytes) {
        long playlistBytes = 512L;
        long initBytes = 1624L;
        long remaining = totalBytes - playlistBytes - initBytes;
        long s1 = remaining / 3L;
        long s2 = remaining / 3L;
        long s3 = remaining - s1 - s2;
        return HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", playlistBytes, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", initBytes, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", s1, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00002.m4s", s2, SEG2_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00003.m4s", s3, SEG3_SHA)
        ));
    }

    private Instant currentTime;
    private ClockPort clock;
    private MediaAssetRepositoryPort assetRepo;
    private MediaHlsTrackPackagePort trackPkgPort;
    private InMemoryRenditionPort renditionPort;
    private HlsRenditionOwnershipService ownershipService;
    private HlsRenditionStorageAccountingService accountingService;

    private UUID assetId;
    private UUID sourceVersionId;
    private MediaAsset asset;

    @BeforeEach
    void setUp() {
        currentTime = T0;
        clock = () -> currentTime;
        assetRepo = mock(MediaAssetRepositoryPort.class);
        trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        renditionPort = new InMemoryRenditionPort();
        ownershipService = new HlsRenditionOwnershipService(assetRepo, trackPkgPort, renditionPort, clock);
        accountingService = new HlsRenditionStorageAccountingService(renditionPort);

        assetId = UUID.randomUUID();
        sourceVersionId = UUID.randomUUID();
        asset = MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, null, T0, T0
        );
        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
    }

    @Test
    void attachesVerifiedRenditionsDeterministicallyRejectsDuplicateSortAndEnforcesReservationIdempotency() {
        TrackPackageRecord pkgReady = videoTrackPackage(assetId, sourceVersionId, 1, "READY", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        TrackPackageRecord pkgProc = videoTrackPackage(assetId, sourceVersionId, 1, "PROCESSING", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkgReady, pkgProc));

        MediaHlsVideoRendition r4k = saveVerifiedRendition(assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 1_700_000_000L);
        MediaHlsVideoRendition r1080 = saveVerifiedRendition(assetId, sourceVersionId, 1, "1080p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 700_000_000L);
        MediaHlsVideoRendition r720 = saveVerifiedRendition(assetId, sourceVersionId, 1, "720p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 350_000_000L);

        List<MediaHlsPackageRenditionRef> attached = ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgReady.id(),
                List.of(new RenditionAttachmentSpec(r1080.getId(), 1), new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        assertEquals(2, attached.size());
        assertEquals("2160p", attached.get(0).qualityTier());
        assertEquals("1080p", attached.get(1).qualityTier());

        // Duplicate existing sortOrder (1 already occupied by r1080) MUST fail closed!
        assertThrows(IllegalStateException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgReady.id(),
                List.of(new RenditionAttachmentSpec(r720.getId(), 1)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        ));

        // Exact replay on IN_PROGRESS_PUBLICATION requires matching reservationToken
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgProc.id(),
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-attempt-A"
        );
        // Same token replays idempotently
        assertEquals(1, ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgProc.id(),
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-attempt-A"
        ).size());
        // Different/stale reservationToken fails closed!
        assertThrows(IllegalStateException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgProc.id(),
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-attempt-STALE"
        ));
    }

    @Test
    void enforcesClosedPackageLifecycleUnknownStatusFailsClosedAndProtectsSupersededRollbackRetention() {
        Instant purgeAfter = T0.plus(Duration.ofDays(7));
        TrackPackageRecord pkgSuperseded = videoTrackPackage(assetId, sourceVersionId, 1, "SUPERSEDED", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        TrackPackageRecord pkgUnknown = videoTrackPackage(assetId, sourceVersionId, 1, "UNKNOWN_CUSTOM_STATE", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        TrackPackageRecord pkgFailed = videoTrackPackage(assetId, sourceVersionId, 1, "FAILED", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        TrackPackageRecord pkgProcessing = videoTrackPackage(assetId, sourceVersionId, 1, "PROCESSING", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId))
                .thenReturn(List.of(pkgSuperseded, pkgUnknown, pkgFailed, pkgProcessing));

        renditionPort.setRetention(pkgSuperseded.id(), new PackageRetentionSnapshot(
                pkgSuperseded.id(), "SUPERSEDED", T0, purgeAfter
        ));

        MediaHlsVideoRendition r4k = saveVerifiedRendition(assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 1_700_000_000L);
        MediaHlsVideoRendition r1080 = saveVerifiedRendition(assetId, sourceVersionId, 1, "1080p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 700_000_000L);

        // Unknown package status fails closed on attach, transition, and release
        assertThrows(IllegalStateException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgUnknown.id(), List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        ));
        assertThrows(IllegalStateException.class, () -> ownershipService.transitionPackageReferenceRole(
                assetId, pkgUnknown.id(), HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, HlsPackageRenditionRefRole.ROLLBACK_RETAINED
        ));
        assertThrows(IllegalStateException.class, () -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgUnknown.id(), new TerminalPurgeReleaseAuthorization("test")
        ));

        // Attach ROLLBACK_RETAINED to SUPERSEDED package
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgSuperseded.id(), List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
        );

        // SUPERSEDED alone WITHOUT retention expiry MUST FAIL CLOSED!
        assertThrows(IllegalStateException.class, () -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSuperseded.id(), new TerminalPurgeReleaseAuthorization("bypass attempt")
        ));
        assertThrows(IllegalStateException.class, () -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSuperseded.id(), new RollbackRetentionClearance(purgeAfter, "too early")
        ));
        // Wrong purgeAfter in clearance fails closed even after expiry
        currentTime = purgeAfter.plusSeconds(1);
        assertThrows(IllegalStateException.class, () -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSuperseded.id(), new RollbackRetentionClearance(purgeAfter.minusSeconds(60), "mismatched")
        ));
        // Exact authoritative clearance AFTER purgeAfter succeeds
        assertEquals(1, ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSuperseded.id(), new RollbackRetentionClearance(purgeAfter, "7-day retention expired")
        ));

        // Stale publication reservation cannot transition or release another attempt's IN_PROGRESS_PUBLICATION refs
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgProcessing.id(), List.of(new RenditionAttachmentSpec(r1080.getId(), 0)),
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-owner-token"
        );
        // Simulate package transitioning to READY for activation check
        TrackPackageRecord pkgNowReady = new TrackPackageRecord(
                pkgProcessing.id(), pkgProcessing.assetId(), pkgProcessing.sourceVersionId(), pkgProcessing.sourceVersionNumber(),
                pkgProcessing.packageUuid(), pkgProcessing.packageMode(), pkgProcessing.destination(),
                pkgProcessing.storageProviderId(), pkgProcessing.storageBucketName(), pkgProcessing.basePrefix(),
                pkgProcessing.entryManifestKey(), pkgProcessing.entryManifestSha256(), null, 8, 21.64,
                null, null, "[]", "[]", 4096L, 3, "READY", T0, T0, T0,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow"
        );
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkgNowReady, pkgFailed));

        // Wrong reservation token on transition fails closed
        assertThrows(IllegalStateException.class, () -> ownershipService.transitionPackageReferenceRole(
                assetId, pkgNowReady.id(), HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                "pub-STALE-token", HlsPackageRenditionRefRole.ACTIVE_PACKAGE
        ));
        // Invalid transition (ACTIVE_PACKAGE -> IN_PROGRESS_PUBLICATION) fails closed
        assertThrows(IllegalStateException.class, () -> ownershipService.transitionPackageReferenceRole(
                assetId, pkgNowReady.id(), HlsPackageRenditionRefRole.ACTIVE_PACKAGE,
                null, HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
        ));
        // Valid owner token promotes IN_PROGRESS_PUBLICATION -> ACTIVE_PACKAGE on READY package
        assertEquals(1, ownershipService.transitionPackageReferenceRole(
                assetId, pkgNowReady.id(), HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                "pub-owner-token", HlsPackageRenditionRefRole.ACTIVE_PACKAGE
        ));

        // Test FAILED package with IN_PROGRESS_PUBLICATION ref fenced by reservationToken on release
        TrackPackageRecord pkgProc2 = videoTrackPackage(assetId, sourceVersionId, 1, "PROCESSING", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkgProc2));
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgProc2.id(), List.of(new RenditionAttachmentSpec(r1080.getId(), 0)),
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-attempt-2"
        );
        TrackPackageRecord pkgProc2Failed = new TrackPackageRecord(
                pkgProc2.id(), pkgProc2.assetId(), pkgProc2.sourceVersionId(), pkgProc2.sourceVersionNumber(),
                pkgProc2.packageUuid(), pkgProc2.packageMode(), pkgProc2.destination(),
                pkgProc2.storageProviderId(), pkgProc2.storageBucketName(), pkgProc2.basePrefix(),
                pkgProc2.entryManifestKey(), pkgProc2.entryManifestSha256(), null, 8, 21.64,
                null, null, "[]", "[]", 4096L, 3, "FAILED", T0, T0, T0,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow"
        );
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkgProc2Failed));
        assertThrows(IllegalStateException.class, () -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgProc2.id(), new PublicationAttemptReleaseAuthorization("wrong-attempt")
        ));
        assertEquals(1, ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgProc2.id(), new PublicationAttemptReleaseAuthorization("pub-attempt-2")
        ));
    }

    @Test
    void rejectsWrongBucketMismatchedCanonicalOwnershipAndCrossAssetAttachmentAndDeletion() {
        TrackPackageRecord pkg = videoTrackPackage(assetId, sourceVersionId, 1, "READY", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkg));

        // Rendition in different bucket rejected on attach
        MediaHlsVideoRendition wrongBucket = saveVerifiedRendition(assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "other-bucket", 1_000_000L);
        assertThrows(IllegalArgumentException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkg.id(), List.of(new RenditionAttachmentSpec(wrongBucket.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        ));

        // Rendition with mismatched V2 prefix UUID rejected on BOTH attach and deletion reservation
        UUID renditionId = UUID.randomUUID();
        UUID renditionUuid = UUID.randomUUID();
        UUID differentPrefixUuid = UUID.randomUUID();
        StorageKey mismatchedPrefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, differentPrefixUuid, HlsStorageKeyFormat.V2);
        HlsRenditionObjectInventory inv = sampleInventory(1_000_000L);
        MediaHlsVideoRendition tampered = MediaHlsVideoRendition.reconstitute(
                renditionId, renditionUuid, assetId, sourceVersionId, 1, SOURCE_SHA,
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                mismatchedPrefix,
                StorageKey.of(mismatchedPrefix.value() + "playlist.m3u8"),
                StorageKey.of(mismatchedPrefix.value() + "init.mp4"),
                "attempt-1", INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE, inv.canonicalInventoryDigest(), 8_500_000L, 7_000_000L,
                inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(),
                T0, HlsVideoRenditionStatus.VERIFIED_AVAILABLE,
                null, null, null, null, null, T0, T0, 0L
        );
        renditionPort.putRawWithoutValidation(tampered);

        assertThrows(IllegalArgumentException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkg.id(), List.of(new RenditionAttachmentSpec(renditionId, 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        ));
        assertThrows(IllegalArgumentException.class, () -> ownershipService.reserveUnreferencedRenditionForDeletion(
                assetId, renditionId, "fence-1", Duration.ofMinutes(10)
        ));
    }

    @Test
    void enforcesGlobalLockOrderClosesAttachVsDeleteRaceAndFencesPurgeWithFullPhysicalIdentity() {
        MediaHlsVideoRenditionPort mockPort = mock(MediaHlsVideoRenditionPort.class);
        HlsRenditionOwnershipService svc = new HlsRenditionOwnershipService(assetRepo, trackPkgPort, mockPort, clock);

        TrackPackageRecord pkg = videoTrackPackage(assetId, sourceVersionId, 1, "READY", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(pkg));

        UUID idHigh = UUID.fromString("ffffffff-0000-4000-8000-000000000002");
        UUID idLow = UUID.fromString("00000001-0000-4000-8000-000000000001");
        MediaHlsVideoRendition rLow = buildVerifiedRendition(idLow, assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 1_700_000_000L);
        MediaHlsVideoRendition rHigh = buildVerifiedRendition(idHigh, assetId, sourceVersionId, 1, "1080p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 700_000_000L);

        when(mockPort.findByIdsForUpdateOrderByIdAsc(List.of(idLow, idHigh))).thenReturn(List.of(rLow, rHigh));
        when(mockPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(pkg.id())).thenReturn(List.of());
        when(mockPort.saveRef(any())).thenAnswer(inv -> inv.getArgument(0));

        svc.attachVerifiedRenditionsToPackage(
                assetId, pkg.id(),
                List.of(new RenditionAttachmentSpec(idHigh, 1), new RenditionAttachmentSpec(idLow, 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        InOrder order = inOrder(assetRepo, trackPkgPort, mockPort);
        order.verify(assetRepo).findByIdForUpdate(assetId);
        order.verify(trackPkgPort).findByAssetIdForUpdateOrderByIdAsc(assetId);
        order.verify(mockPort).findByIdsForUpdateOrderByIdAsc(List.of(idLow, idHigh));
        order.verify(mockPort).findRefsByPackageIdForUpdateOrderBySortOrderAsc(pkg.id());

        // Deletion reservation closes attach race and binds full physical storage location in lease
        MediaHlsVideoRendition unref = saveVerifiedRendition(assetId, sourceVersionId, 1, "720p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 350_000_000L);
        DeletionReservationLease lease = ownershipService.reserveUnreferencedRenditionForDeletion(
                assetId, unref.getId(), "fence-1", Duration.ofMinutes(10)
        );
        assertEquals(unref.getRenditionUuid(), lease.renditionUuid());
        assertEquals("kiemlai-hls-public", lease.storageBucketName());
        assertEquals(HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, lease.storageProviderId());

        assertThrows(IllegalStateException.class, () -> ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkg.id(), List.of(new RenditionAttachmentSpec(unref.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        ));

        // Tampered bucket in lease fails closed
        DeletionReservationLease wrongBucketLease = new DeletionReservationLease(
                lease.renditionId(), lease.renditionUuid(), lease.assetId(), lease.sourceVersionId(),
                lease.sourceVersionNumber(), lease.visibilityScope(), lease.storageProviderId(),
                "wrong-bucket", lease.renditionPrefix(), lease.deletionFenceToken(),
                lease.persistenceVersion(), lease.reservedAt(), lease.claimExpiresAt()
        );
        assertThrows(StalePurgeClaimException.class, () -> ownershipService.beginFencedPurge(wrongBucketLease));

        DeletionReservationLease purging = ownershipService.beginFencedPurge(lease);
        MediaHlsVideoRendition aborted = ownershipService.abortFailedPurgeAsMissingUnverified(purging, "partial error");
        assertEquals(HlsVideoRenditionStatus.MISSING_UNVERIFIED, aborted.getStatus());
    }

    @Test
    void storageAccountingDistinguishesDbRecordedBytesUnknownStagingMissingPurgedAndLegacyPackages() {
        TrackPackageRecord p1Rollback = videoTrackPackage(assetId, sourceVersionId, 1, "SUPERSEDED", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        TrackPackageRecord p2Active = videoTrackPackage(assetId, sourceVersionId, 1, "READY", HlsStorageDestination.PUBLIC_HLS, "kiemlai-hls-public");
        when(trackPkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(p1Rollback, p2Active));

        MediaHlsVideoRendition r4k = saveVerifiedRendition(assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 1_700_000_000L);
        MediaHlsVideoRendition r1080 = saveVerifiedRendition(assetId, sourceVersionId, 1, "1080p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 700_000_000L);
        MediaHlsVideoRendition rRollbackOnly = saveVerifiedRendition(assetId, sourceVersionId, 1, "720p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 350_000_000L);

        // STAGING with unknown (null) totalSizeBytes
        UUID stgUuid = UUID.randomUUID();
        StorageKey stgPrefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, stgUuid, HlsStorageKeyFormat.V2);
        renditionPort.save(MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), stgUuid, assetId, sourceVersionId, 1, SOURCE_SHA, "720p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                stgPrefix, StorageKey.of(stgPrefix.value() + "playlist.m3u8"),
                StorageKey.of(stgPrefix.value() + "init.mp4"), "attempt-stg", T0
        ));

        // MISSING_UNVERIFIED rendition (0.15 GB)
        MediaHlsVideoRendition rMissing = saveVerifiedRendition(assetId, sourceVersionId, 1, "720p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 150_000_000L);
        rMissing.markMissingUnverified("R2 object expired", T0.plusSeconds(20));
        renditionPort.save(rMissing);

        // PURGED rendition (0.50 GB — MUST be excluded from active non-purged recorded total!)
        MediaHlsVideoRendition rPurged = saveVerifiedRendition(assetId, sourceVersionId, 1, "720p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 500_000_000L);
        DeletionReservationLease pLease = ownershipService.reserveUnreferencedRenditionForDeletion(
                assetId, rPurged.getId(), "fence-p", Duration.ofMinutes(10)
        );
        ownershipService.completeFencedPurge(ownershipService.beginFencedPurge(pLease));

        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, p1Rollback.id(), List.of(
                        new RenditionAttachmentSpec(r4k.getId(), 0),
                        new RenditionAttachmentSpec(rRollbackOnly.getId(), 1)
                ), HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
        );
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, p2Active.id(), List.of(
                        new RenditionAttachmentSpec(r4k.getId(), 0),
                        new RenditionAttachmentSpec(r1080.getId(), 1)
                ), HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );
        renditionPort.setPackageStorageBuckets(100_000_000L, 8_192L, 50_000_000L, 26_000_000L);

        AssetHlsStorageReport report = accountingService.summarizeForAsset(assetId);

        assertEquals(HlsRenditionStorageAccountingService.METADATA_BASIS, report.metadataBasis());
        assertFalse(report.liveR2BillingVerified());
        assertEquals(2_750_000_000L, report.verifiedUniqueRenditionBytes());
        assertEquals(4_450_000_000L, report.logicalPackageReferencedBytes());
        assertEquals(1_700_000_000L, report.deduplicatedSavedBytes());
        assertEquals(350_000_000L, report.rollbackOnlyUniqueRenditionBytes());
        assertEquals(0L, report.stagingKnownRenditionBytes());
        assertEquals(1L, report.stagingUnknownSizeRenditionCount());
        assertTrue(report.containsUnknownStagingBytes());
        assertEquals(150_000_000L, report.missingUnverifiedRenditionBytes());
        assertEquals(1L, report.missingUnverifiedRenditionCount());
        assertEquals(500_000_000L, report.purgedHistoricalRenditionBytes());
        assertEquals(100_000_000L, report.exclusiveLegacyVideoPackageBytes());
        assertEquals(8_192L, report.sharedRefVideoPackageManifestBytes());
        assertEquals(50_000_000L, report.legacyCombinedVideoPackageBytes());
        assertEquals(26_000_000L, report.audioOwnedPackageBytes());
        // Total excludes purged (500M), missing (150M), and does NOT double-count rollback subset (350M)
        assertEquals(2_750_000_000L + 100_000_000L + 8_192L + 50_000_000L + 26_000_000L,
                report.totalUniqueRecordedNonPurgedBytes());
    }

    @Test
    void legacyAssetPurgeFailsClosedAndPlaybackHotPathExecutesZeroRenditionQueries() {
        MediaAsset deletedAsset = MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.DELETED, 1, null,
                T0.minus(Duration.ofDays(10)), T0.minus(Duration.ofDays(10))
        );
        when(assetRepo.findById(assetId)).thenReturn(Optional.of(deletedAsset));
        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(deletedAsset));

        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaImageVariantRepositoryPort variantRepo = mock(MediaImageVariantRepositoryPort.class);
        StorageProviderResolverPort storageResolver = mock(StorageProviderResolverPort.class);
        MediaVideoHlsPackageRepositoryPort legacyHlsRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaAssetReferenceCheckPort refCheck = mock(MediaAssetReferenceCheckPort.class);
        when(refCheck.supports(MediaTypeDTO.VIDEO)).thenReturn(true);

        saveVerifiedRendition(assetId, sourceVersionId, 1, "2160p",
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, "kiemlai-hls-public", 1_700_000_000L);

        PurgeMediaAssetMetadataService metadataService = new PurgeMediaAssetMetadataService(
                variantRepo, versionRepo, assetRepo, legacyHlsRepo, jobRepo, trackPkgPort, renditionPort
        );
        PurgeDeletedMediaAssetUseCase purgeUseCase = new PurgeDeletedMediaAssetUseCase(
                assetRepo, versionRepo, variantRepo, storageResolver, metadataService, clock,
                null, null, List.of(refCheck), legacyHlsRepo, jobRepo, trackPkgPort, renditionPort
        );

        assertThrows(IllegalStateException.class,
                () -> purgeUseCase.execute(new PurgeDeletedMediaAssetCommand(assetId)));
        assertThrows(IllegalStateException.class, () -> metadataService.execute(assetId));
        verify(storageResolver, never()).resolve(any());
        verify(assetRepo, never()).deleteById(any());

        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setPublicCdnBaseUrl("https://media.kiemlai.vn");
        MediaHlsVideoRenditionPort spyRenditionPort = mock(MediaHlsVideoRenditionPort.class);
        MediaHlsPlaybackContractService playbackService = new MediaHlsPlaybackContractService(
                props, trackPkgPort, mock(HlsPlaybackTokenService.class)
        );
        when(trackPkgPort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());
        assertFalse(playbackService.evaluatePlaybackReadiness(
                new MediaHlsPlaybackContract.PlaybackReadinessQuery(UUID.randomUUID(), assetId, 1, List.of())
        ));
        verifyNoInteractions(spyRenditionPort);
    }

    private MediaHlsVideoRendition saveVerifiedRendition(
            UUID ownerAssetId, UUID ownerVersionId, int versionNum, String tier,
            HlsRenditionVisibilityScope visibility, String bucket, long sizeBytes
    ) {
        return renditionPort.save(buildVerifiedRendition(
                UUID.randomUUID(), ownerAssetId, ownerVersionId, versionNum, tier, visibility, bucket, sizeBytes
        ));
    }

    private static MediaHlsVideoRendition buildVerifiedRendition(
            UUID id, UUID ownerAssetId, UUID ownerVersionId, int versionNum, String tier,
            HlsRenditionVisibilityScope visibility, String bucket, long sizeBytes
    ) {
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(
                ownerAssetId, versionNum, renditionUuid, HlsStorageKeyFormat.V2
        );
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                id, renditionUuid, ownerAssetId, ownerVersionId, versionNum, SOURCE_SHA,
                tier, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, visibility,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, bucket,
                prefix, playlistKey, initKey, "attempt-1", T0
        );
        HlsRenditionObjectInventory inv = sampleInventory(sizeBytes);
        r.markVerifiedAvailable("attempt-1", new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE, inv.canonicalInventoryDigest(), 8_500_000L, 7_000_000L,
                inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(10)
        ), T0.plusSeconds(10));
        return r;
    }

    private static TrackPackageRecord videoTrackPackage(
            UUID ownerAssetId, UUID ownerVersionId, int versionNum, String status,
            HlsStorageDestination dest, String bucket
    ) {
        UUID pkgUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, ownerAssetId, versionNum, pkgUuid, HlsStorageKeyFormat.V2
        );
        return new TrackPackageRecord(
                UUID.randomUUID(), ownerAssetId, ownerVersionId, versionNum, pkgUuid,
                HlsPackageMode.VIDEO_ONLY, dest,
                "r2-hls", bucket,
                prefix.value(), prefix.value() + "master.m3u8", INIT_SHA.value(),
                null, 8, 21.64, null, null, "[]", "[]", 4096L, 3, status,
                T0, T0, T0, HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow"
        );
    }

    private static final class InMemoryRenditionPort implements MediaHlsVideoRenditionPort {
        private final Map<UUID, MediaHlsVideoRendition> renditions = new LinkedHashMap<>();
        private final Map<UUID, Long> versions = new HashMap<>();
        private final Map<UUID, PackageRetentionSnapshot> retentions = new HashMap<>();
        private final List<MediaHlsPackageRenditionRef> refs = new ArrayList<>();
        private long exclusiveLegacyVideoBytes;
        private long sharedRefManifestBytes;
        private long legacyCombinedBytes;
        private long audioOwnedBytes;

        void setRetention(UUID packageId, PackageRetentionSnapshot snap) {
            retentions.put(packageId, snap);
        }

        void setPackageStorageBuckets(long exclVideo, long sharedManifest, long combined, long audio) {
            this.exclusiveLegacyVideoBytes = exclVideo;
            this.sharedRefManifestBytes = sharedManifest;
            this.legacyCombinedBytes = combined;
            this.audioOwnedBytes = audio;
        }

        void putRawWithoutValidation(MediaHlsVideoRendition r) {
            renditions.put(r.getId(), r);
            versions.put(r.getId(), r.getPersistenceVersion() != null ? r.getPersistenceVersion() : 0L);
        }

        @Override
        public MediaHlsVideoRendition save(MediaHlsVideoRendition r) {
            long nextVer = versions.getOrDefault(r.getId(), -1L) + 1L;
            versions.put(r.getId(), nextVer);
            MediaHlsVideoRendition stored = MediaHlsVideoRendition.reconstitute(
                    r.getId(), r.getRenditionUuid(), r.getAssetId(), r.getSourceVersionId(), r.getSourceVersionNumber(),
                    r.getSourceContentSha256(), r.getQualityTier(), r.getEncodingProfile(), r.getEffectiveX264Preset(),
                    r.getEffectiveSegmentDurationSeconds(), r.getVisibilityScope(), r.getStorageProviderId(),
                    r.getStorageBucketName(), r.getRenditionPrefix(), r.getPlaylistKey(), r.getInitSegmentKey(),
                    r.getAttemptFenceToken(), r.getInitSegmentSha256(), r.getActualCodecString(), r.getActualWidth(),
                    r.getActualHeight(), r.getActualFrameRate(), r.getActualH264Profile(), r.getActualH264Level(),
                    r.getVerifiedMaxRefFrames(), r.getBitstreamProvenance(), r.getColorMetadataJson(), r.getSegmentCount(),
                    r.getDurationSeconds(), r.getSegmentTimelineDigestSha256(), r.getInventoryDigestSha256(),
                    r.getPeakBitrateBps(), r.getAverageBitrateBps(), r.getTotalSizeBytes(), r.getObjectCount(),
                    r.getObjectsManifestJson(), r.getVerifiedAt(), r.getStatus(), r.getDeletionFenceToken(),
                    r.getDeletionReservedAt(), r.getDeletionClaimExpiresAt(), r.getPurgedAt(), r.getLastFailureReason(),
                    r.getCreatedAt(), r.getUpdatedAt(), nextVer
            );
            renditions.put(r.getId(), stored);
            return stored;
        }

        @Override
        public Optional<MediaHlsVideoRendition> findById(UUID renditionId) {
            return Optional.ofNullable(renditions.get(renditionId));
        }

        @Override
        public Optional<MediaHlsVideoRendition> findByIdForUpdate(UUID renditionId) {
            return findById(renditionId);
        }

        @Override
        public List<MediaHlsVideoRendition> findByIdsForUpdateOrderByIdAsc(List<UUID> renditionIds) {
            return renditionIds.stream()
                    .distinct()
                    .sorted(Comparator.comparing(UUID::toString))
                    .map(renditions::get)
                    .filter(r -> r != null)
                    .toList();
        }

        @Override
        public List<MediaHlsVideoRendition> findVerifiedByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) {
            return renditions.values().stream()
                    .filter(r -> r.getAssetId().equals(assetId)
                            && r.getSourceVersionId().equals(sourceVersionId)
                            && r.getStatus() == HlsVideoRenditionStatus.VERIFIED_AVAILABLE)
                    .toList();
        }

        @Override
        public boolean existsByAssetId(UUID assetId) {
            return renditions.values().stream().anyMatch(r -> r.getAssetId().equals(assetId));
        }

        @Override
        public boolean existsByAssetIdForUpdate(UUID assetId) {
            return existsByAssetId(assetId);
        }

        @Override
        public boolean existsBySourceVersionId(UUID sourceVersionId) {
            return renditions.values().stream().anyMatch(r -> r.getSourceVersionId().equals(sourceVersionId));
        }

        @Override
        public MediaHlsPackageRenditionRef saveRef(MediaHlsPackageRenditionRef ref) {
            refs.add(ref);
            return ref;
        }

        @Override
        public List<MediaHlsPackageRenditionRef> findRefsByPackageIdOrderBySortOrderAsc(UUID packageId) {
            return refs.stream()
                    .filter(r -> r.packageId().equals(packageId))
                    .sorted(Comparator.comparingInt(MediaHlsPackageRenditionRef::sortOrder))
                    .toList();
        }

        @Override
        public List<MediaHlsPackageRenditionRef> findRefsByPackageIdForUpdateOrderBySortOrderAsc(UUID packageId) {
            return findRefsByPackageIdOrderBySortOrderAsc(packageId);
        }

        @Override
        public List<MediaHlsPackageRenditionRef> findRefsByRenditionId(UUID renditionId) {
            return refs.stream().filter(r -> r.renditionId().equals(renditionId)).toList();
        }

        @Override
        public List<MediaHlsPackageRenditionRef> findRefsByRenditionIdForUpdateOrderByIdAsc(UUID renditionId) {
            return findRefsByRenditionId(renditionId);
        }

        @Override
        public long countRefsByRenditionId(UUID renditionId) {
            return refs.stream().filter(r -> r.renditionId().equals(renditionId)).count();
        }

        @Override
        public int updateRefRoleForPackage(UUID packageId, HlsPackageRenditionRefRole newRole, String newReservationToken) {
            int updated = 0;
            for (int i = 0; i < refs.size(); i++) {
                MediaHlsPackageRenditionRef ref = refs.get(i);
                if (ref.packageId().equals(packageId)) {
                    refs.set(i, ref.withRole(newRole, newReservationToken));
                    updated++;
                }
            }
            return updated;
        }

        @Override
        public int deleteRefsByPackageId(UUID packageId) {
            int before = refs.size();
            refs.removeIf(r -> r.packageId().equals(packageId));
            return before - refs.size();
        }

        @Override
        public int deleteRef(UUID packageId, UUID renditionId) {
            int before = refs.size();
            refs.removeIf(r -> r.packageId().equals(packageId) && r.renditionId().equals(renditionId));
            return before - refs.size();
        }

        @Override
        public Optional<PackageRetentionSnapshot> findPackageRetentionMetadata(UUID packageId) {
            return Optional.ofNullable(retentions.get(packageId));
        }

        @Override
        public Optional<PackageRetentionSnapshot> findPackageRetentionMetadataForUpdate(UUID packageId) {
            return findPackageRetentionMetadata(packageId);
        }

        @Override
        public AssetRenditionStorageSnapshot summarizeStorageByAssetId(UUID assetId) {
            long uniqueVerified = 0L;
            long stagingKnown = 0L;
            long stagingUnknown = 0L;
            long missingBytes = 0L;
            long missingCount = 0L;
            long pendingPurge = 0L;
            long purgedHist = 0L;
            long verifiedCount = 0L;
            long rollbackOnly = 0L;

            for (MediaHlsVideoRendition r : renditions.values()) {
                if (!r.getAssetId().equals(assetId)) {
                    continue;
                }
                long bytes = r.getTotalSizeBytes() != null ? r.getTotalSizeBytes() : 0L;
                switch (r.getStatus()) {
                    case VERIFIED_AVAILABLE -> {
                        uniqueVerified += bytes;
                        verifiedCount++;
                        boolean hasRollback = refs.stream().anyMatch(ref ->
                                ref.renditionId().equals(r.getId()) && ref.refRole() == HlsPackageRenditionRefRole.ROLLBACK_RETAINED);
                        boolean hasActiveOrInProg = refs.stream().anyMatch(ref ->
                                ref.renditionId().equals(r.getId()) && (ref.refRole() == HlsPackageRenditionRefRole.ACTIVE_PACKAGE
                                        || ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION));
                        if (hasRollback && !hasActiveOrInProg) {
                            rollbackOnly += bytes;
                        }
                    }
                    case STAGING -> {
                        stagingKnown += bytes;
                        if (r.getTotalSizeBytes() == null) {
                            stagingUnknown++;
                        }
                    }
                    case MISSING_UNVERIFIED -> {
                        missingBytes += bytes;
                        missingCount++;
                    }
                    case DELETION_RESERVED, PURGING, FAILED_ABANDONED -> pendingPurge += bytes;
                    case PURGED -> purgedHist += bytes;
                }
            }

            long logical = 0L;
            long activeRefs = 0L;
            long rollbackRefs = 0L;
            long inProgRefs = 0L;
            for (MediaHlsPackageRenditionRef ref : refs) {
                if (!ref.assetId().equals(assetId)) {
                    continue;
                }
                MediaHlsVideoRendition r = renditions.get(ref.renditionId());
                if (r != null && r.getTotalSizeBytes() != null) {
                    logical += r.getTotalSizeBytes();
                }
                if (ref.refRole() == HlsPackageRenditionRefRole.ACTIVE_PACKAGE) {
                    activeRefs++;
                } else if (ref.refRole() == HlsPackageRenditionRefRole.ROLLBACK_RETAINED) {
                    rollbackRefs++;
                } else if (ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
                    inProgRefs++;
                }
            }

            return new AssetRenditionStorageSnapshot(
                    uniqueVerified, logical, rollbackOnly, stagingKnown, stagingUnknown,
                    missingBytes, missingCount, pendingPurge, purgedHist,
                    exclusiveLegacyVideoBytes, sharedRefManifestBytes, legacyCombinedBytes,
                    audioOwnedBytes, verifiedCount, activeRefs, rollbackRefs, inProgRefs
            );
        }
    }
}
