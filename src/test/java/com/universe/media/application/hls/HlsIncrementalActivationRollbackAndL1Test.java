package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.ActivationResult;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.AudioDependencyLockSetChangedException;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase.RollbackResult;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.AudioBindingHistoryRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.AssetRenditionStorageSnapshot;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaHlsVideoRenditionJpaEntity;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsPackageRenditionRefJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackPackageJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackRevocationOutboxJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsVideoRenditionJpaRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers Section 26 cases G, H, N, Q, V, W, X, Y, Z: atomic activation with audio rebinding,
 * stale-lease and source-replacement rejection, deadlock/lock-set retry, reservation fencing,
 * protected O(1) rollback, Hibernate L1 pending-change flush safety, and deduplicated storage accounting.
 */
class HlsIncrementalActivationRollbackAndL1Test {

    private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

    @Test
    @DisplayName("V, X, R: Atomic incremental activation supersedes P1->ROLLBACK_RETAINED, promotes P2->READY/ACTIVE, rebinds audio, and protected rollback P2->P1 restores everything with zero re-encode")
    void atomicActivationAndProtectedRollbackCycle() {
        InMemoryIncrementalState state = new InMemoryIncrementalState();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();

        MediaAsset videoAsset = MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep1", NOW);
        MediaAsset audioAsset = MediaAsset.registerInitial(audioAssetId, MediaType.AUDIO, MediaVisibility.PRIVATE, "vip-dub", NOW);
        state.assets.put(videoAssetId, videoAsset);
        state.assets.put(audioAssetId, audioAsset);

        // Seed P1 (4K-only READY) + R4K + dependent PRIVATE AUDIO_ONLY A1 targeting P1
        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(videoAssetId, verId, "2160p");
        MediaHlsVideoRendition r1080 = HlsIncrementalJobIntentAndContractTest.verifiedRendition(videoAssetId, verId, "1080p");
        state.renditions.put(r4k.getId(), r4k);
        state.renditions.put(r1080.getId(), r1080);

        UUID p1Id = UUID.randomUUID();
        String p1Json = IncrementalHlsRenditionCoordinator.buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", List.of(r4k)
        );
        TrackPackageRecord p1 = HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p1Id, videoAssetId, verId, p1Json, 1L);
        state.packages.put(p1Id, p1);
        state.refs.add(new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p1Id, r4k.getId(), videoAssetId, verId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, NOW
        ));

        UUID a1Id = UUID.randomUUID();
        TrackPackageRecord a1 = new TrackPackageRecord(
                a1Id, audioAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS, "r2-hls", "priv-bucket",
                "hls/a/priv1/", "hls/a/priv1/playlist.m3u8", "b".repeat(64),
                p1Id, 4, 120.0, 48000, 2, "{}", "{}", 2_000_000L, 32, "READY", NOW, NOW, NOW
        );
        state.packages.put(a1Id, a1);

        // Create and claim incremental job (+1080p)
        String resToken = "inc:tok-1080";
        HlsIncrementalJobIntent intent = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"), Map.of("2160p", r4k.getId()), List.of("1080p"), resToken
        );
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, verId, 1, MediaVideoPackagingMode.HYBRID,
                "2160p,1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p1Id, 1L,
                intent.toCanonicalJson(), "key-1080", 3, NOW
        );
        job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(10), NOW);
        state.jobs.put(jobId, job);

        UUID attemptPkgUuid = UUID.randomUUID();
        StorageKey legacyAttemptPfx = HlsPackageKeyValidator.buildCanonicalPrefix(videoAssetId, 1, attemptPkgUuid);
        MediaVideoHlsPackage attemptPkg = MediaVideoHlsPackage.startProcessing(
                attemptPkgId, videoAssetId, verId, 1, attemptPkgUuid, 1,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", legacyAttemptPfx, 4, NOW
        );
        state.legacyAttemptPackages.put(attemptPkgId, attemptPkg);

        // Stage P2 PROCESSING + acquire IN_PROGRESS_PUBLICATION on R4K
        UUID p2Id = UUID.randomUUID();
        UUID p2Uuid = UUID.randomUUID();
        StorageKey p2Prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, p2Uuid, HlsStorageKeyFormat.V2
        );
        TrackPackageRecord p2Processing = new TrackPackageRecord(
                p2Id, videoAssetId, verId, 1, p2Uuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", p2Prefix.value(), p2Prefix.value() + "master.m3u8", null,
                null, 4, null, null, null, null, null, 0L, 0, "PROCESSING", NOW, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        state.publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                videoAssetId, jobId, attemptPkgId, "worker-1", 1L, verId, 1,
                p2Processing, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)), resToken, List.of()
        );
        assertThat(state.refsForPackage(p2Id)).hasSize(1);
        assertThat(state.refsForPackage(p2Id).get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);

        // Execute atomic activation with valid receipt
        HlsRenditionObjectInventory r4kInv = r4k.parsedAuthoritativeInventory().orElseThrow();
        RemoteVerificationReceipt r4kReceipt = new RemoteVerificationReceipt(
                r4k.getId(), 0L, r4k.getStorageProviderId(), r4k.getStorageBucketName(), r4k.getRenditionPrefix(),
                r4kInv.canonicalInventoryDigest(), r4kInv.playlistSha256(), r4k.getInitSegmentSha256(),
                r4kInv.objectCount(), r4kInv.totalSizeBytes(), true, true, true, NOW, NOW.plus(Duration.ofMinutes(15))
        );
        String p2Json = IncrementalHlsRenditionCoordinator.buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", List.of(r4k, r1080)
        );
        TrackPackageRecord p2ReadyState = new TrackPackageRecord(
                p2Id, videoAssetId, verId, 1, p2Uuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", p2Prefix.value(), p2Prefix.value() + "master.m3u8", "c".repeat(64),
                null, 4, 120.0, null, null, p2Json, "{}", 650L, 7, "READY", NOW, NOW, NOW,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );

        ActivationResult act = state.publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                videoAssetId, jobId, attemptPkgId, "worker-1", 1L, verId, 1, p1Id, 1L, p2Id, p2ReadyState,
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0), new RenditionAttachmentSpec(r1080.getId(), 1)),
                Map.of(r4k.getId(), r4kReceipt), resToken, Set.of(audioAssetId), true, List.of()
        );

        assertThat(act.activeVideoPackage().id()).isEqualTo(p2Id);
        assertThat(act.activeVideoPackage().status()).isEqualTo("READY");
        assertThat(act.supersededVideoPackageId()).isEqualTo(p1Id);
        assertThat(act.reboundAudioPackageCount()).isEqualTo(1);
        assertThat(act.completedJobOrNull().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        // Verify P1 is SUPERSEDED with ROLLBACK_RETAINED ref on R4K, P2 is READY with ACTIVE_PACKAGE refs, A1 rebound to P2
        assertThat(state.packages.get(p1Id).status()).isEqualTo("SUPERSEDED");
        assertThat(state.refsForPackage(p1Id)).allSatisfy(ref ->
                assertThat(ref.refRole()).isEqualTo(HlsPackageRenditionRefRole.ROLLBACK_RETAINED));
        assertThat(state.refsForPackage(p2Id)).hasSize(2).allSatisfy(ref ->
                assertThat(ref.refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE));
        assertThat(state.packages.get(a1Id).targetVideoPackageId()).isEqualTo(p2Id);
        assertThat(state.audioBindingHistory).hasSize(1);
        assertThat(state.audioBindingHistory.get(0).transitionType()).isEqualTo("INCREMENTAL_ACTIVATION");

        // Now execute protected O(1) rollback P2 -> P1!
        when(state.storagePort.inspectRemoteObjectDigest(any(), any(), any(), any()))
                .thenReturn(new RemoteObjectDigestResult(true, 400L, ContentHash.of(p1.entryManifestSha256()), 1, "OK"));
        when(state.storagePort.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.COMPLETE_MATCH, r4k.getRenditionPrefix(),
                r4kInv.objectCount(), r4kInv.totalSizeBytes(), true, true, true,
                r4kInv.playlistSha256(), r4k.getInitSegmentSha256(),
                List.of(), List.of(), List.of(), 1, 2, NOW, "OK"
        ));

        RollbackResult rb = state.rollbackUseCase.execute(videoAssetId, p1Id, p2Id);
        assertThat(rb.restoredActiveVideoPackage().id()).isEqualTo(p1Id);
        assertThat(rb.supersededPreviousActivePackageId()).isEqualTo(p2Id);
        assertThat(rb.restoredAudioBindingCount()).isEqualTo(1);
        assertThat(state.packages.get(p1Id).status()).isEqualTo("READY");
        assertThat(state.packages.get(p2Id).status()).isEqualTo("SUPERSEDED");
        assertThat(state.refsForPackage(p1Id)).allSatisfy(ref ->
                assertThat(ref.refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE));
        assertThat(state.refsForPackage(p2Id)).allSatisfy(ref ->
                assertThat(ref.refRole()).isEqualTo(HlsPackageRenditionRefRole.ROLLBACK_RETAINED));
        assertThat(state.packages.get(a1Id).targetVideoPackageId()).isEqualTo(p1Id);
        assertThat(state.audioBindingHistory).hasSize(2);
        assertThat(state.audioBindingHistory.get(1).transitionType()).isEqualTo("ROLLBACK_RESTORE");
    }

    @Test
    @DisplayName("OPT05B-FINAL01: EXPLICIT_DELIVERY_RECOVERY supersedes legacy READY package, activates 4K-only SHARED_IMMUTABLE_RENDITIONS, and does NOT blindly rebind unverified prior audio")
    void explicitDeliveryRecoveryActivatesSharedImmutableAndLeavesUnverifiedPriorAudioForStage2Rebuild() {
        InMemoryIncrementalState state = new InMemoryIncrementalState();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        MediaAsset videoAsset = MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep-legacy-pub", NOW);
        MediaAsset audioAsset = MediaAsset.registerInitial(audioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "ep-legacy-aud", NOW);
        state.assets.put(videoAssetId, videoAsset);
        state.assets.put(audioAssetId, audioAsset);

        // Historical legacy exclusive READY video package P_legacy + expired/unverified AUDIO_ONLY A_legacy
        UUID pLegacyId = UUID.randomUUID();
        UUID pLegacyUuid = UUID.randomUUID();
        StorageKey pLegacyPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, pLegacyUuid, HlsStorageKeyFormat.V1);
        TrackPackageRecord pLegacy = new TrackPackageRecord(
                pLegacyId, videoAssetId, verId, 1, pLegacyUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", pLegacyPrefix.value(), pLegacyPrefix.value() + "master.m3u8", "a".repeat(64),
                null, 6, 120.0, null, null, "[{\"tier\":\"2160p\"},{\"tier\":\"1080p\"},{\"tier\":\"720p\"}]", "{}",
                900L, 12, "READY", NOW.minusSeconds(3600), NOW.minusSeconds(3600), NOW.minusSeconds(3600),
                null, null, HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 1L
        );
        state.packages.put(pLegacyId, pLegacy);

        UUID aLegacyId = UUID.randomUUID();
        UUID aLegacyUuid = UUID.randomUUID();
        StorageKey aLegacyPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, audioAssetId, 1, aLegacyUuid, HlsStorageKeyFormat.V1);
        TrackPackageRecord aLegacy = new TrackPackageRecord(
                aLegacyId, audioAssetId, audioVerId, 1, aLegacyUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", aLegacyPrefix.value(), aLegacyPrefix.value() + "playlist.m3u8", "b".repeat(64),
                pLegacyId, 6, 120.0, 48000, 2, null, "{}", 150L, 4, "READY", NOW.minusSeconds(3600), NOW.minusSeconds(3600), NOW.minusSeconds(3600),
                null, null, HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 1L
        );
        state.packages.put(aLegacyId, aLegacy);

        // Freshly encoded verified 4K-only immutable rendition under efficient-h264-v1
        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(videoAssetId, verId, "2160p");
        state.renditions.put(r4k.getId(), r4k);

        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, verId, 1, MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY, pLegacyId, 1L, null, "recover-4k-only", 3, NOW
        );
        job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(10), NOW);
        state.jobs.put(jobId, job);

        UUID pNewId = UUID.randomUUID();
        UUID pNewUuid = UUID.randomUUID();
        StorageKey pNewPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, pNewUuid, HlsStorageKeyFormat.V2);
        TrackPackageRecord pNewProcessing = new TrackPackageRecord(
                pNewId, videoAssetId, verId, 1, pNewUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", pNewPrefix.value(), pNewPrefix.value() + "master.m3u8", null,
                null, 4, null, null, null, null, null, 0L, 0, "PROCESSING", NOW, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        String resToken = "pub:" + jobId + ":g1";
        state.publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                videoAssetId, jobId, attemptPkgId, "worker-1", 1L, verId, 1,
                pNewProcessing, List.of(), resToken, List.of()
        );

        String pNewJson = IncrementalHlsRenditionCoordinator.buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", List.of(r4k)
        );
        TrackPackageRecord pNewReady = new TrackPackageRecord(
                pNewId, videoAssetId, verId, 1, pNewUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", pNewPrefix.value(), pNewPrefix.value() + "master.m3u8", "d".repeat(64),
                null, 4, 120.0, null, null, pNewJson, "{}", 420L, 4, "READY", NOW, NOW, NOW,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );

        ActivationResult act = state.publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                videoAssetId, jobId, attemptPkgId, "worker-1", 1L, verId, 1, pLegacyId, 1L, pNewId, pNewReady,
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                Map.of(), resToken, Set.of(), false, List.of()
        );

        assertThat(act.activeVideoPackage().id()).isEqualTo(pNewId);
        assertThat(act.activeVideoPackage().status()).isEqualTo("READY");
        assertThat(act.activeVideoPackage().effectiveStorageLayout()).isEqualTo(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
        assertThat(act.supersededVideoPackageId()).isEqualTo(pLegacyId);
        assertThat(state.packages.get(pLegacyId).status()).isEqualTo("SUPERSEDED");
        // Critical: unverified prior audio on P_legacy MUST NOT be rebound onto P_new during EXPLICIT_DELIVERY_RECOVERY
        assertThat(act.reboundAudioPackageCount()).isZero();
        assertThat(state.packages.get(aLegacyId).targetVideoPackageId()).isEqualTo(pLegacyId);
        assertThat(state.audioBindingHistory).isEmpty();
        // R4K is now ACTIVE_PACKAGE on P_new, ready for subsequent zero-copy 1080p addition!
        assertThat(state.refsForPackage(pNewId)).hasSize(1);
        assertThat(state.refsForPackage(pNewId).get(0).refRole()).isEqualTo(HlsPackageRenditionRefRole.ACTIVE_PACKAGE);
    }

    @Test
    @DisplayName("N, Q, W: Stale worker lease rejected, wrong reservation token cannot release candidate refs, and deadlock retry recovers full unit")
    void staleLeaseReservationFencingAndDeadlockRetry() {
        InMemoryIncrementalState state = new InMemoryIncrementalState();
        UUID videoAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        MediaAsset videoAsset = MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep2", NOW);
        state.assets.put(videoAssetId, videoAsset);

        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(videoAssetId, verId, "2160p");
        state.renditions.put(r4k.getId(), r4k);

        UUID candId = UUID.randomUUID();
        UUID candUuid = UUID.randomUUID();
        StorageKey candPfx = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, candUuid, HlsStorageKeyFormat.V2);
        TrackPackageRecord candPkg = new TrackPackageRecord(
                candId, videoAssetId, verId, 1, candUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", candPfx.value(), candPfx.value() + "master.m3u8", null,
                null, 4, null, null, null, null, null, 0L, 0, "PROCESSING", NOW, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        state.packages.put(candId, candPkg);
        state.refs.add(new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), candId, r4k.getId(), videoAssetId, verId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "token-owner-A", NOW
        ));

        // Q: Stale attempt with wrong reservationToken cannot release owner-A's references!
        assertThatThrownBy(() -> state.publicationUseCase.releaseFailedCandidateAttempt(
                videoAssetId, candId, "token-stale-B", "stale cleanup"
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("another attempt");
        assertThat(state.refsForPackage(candId)).hasSize(1);

        // Correct reservationToken releases ONLY this candidate's refs cleanly!
        state.publicationUseCase.releaseFailedCandidateAttempt(videoAssetId, candId, "token-owner-A", "aborted");
        assertThat(state.packages.get(candId).status()).isEqualTo("ABANDONED");
        assertThat(state.refsForPackage(candId)).isEmpty();

        // N: Stale lease generation rejected during staging
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, verId, 1, MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", 3, NOW
        );
        job.claimOrReclaimLease("worker-2", attemptPkgId, Duration.ofMinutes(10), NOW);
        state.jobs.put(jobId, job);
        assertThatThrownBy(() -> state.publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                videoAssetId, jobId, attemptPkgId, "worker-1", 1L, verId, 1,
                candPkg, List.of(), "tok", List.of()
        )).isInstanceOf(StalePackagingLeaseException.class);

        // Deadlock & concurrent AudioDependencyLockSetChangedException bounded retry succeeds on 3rd attempt
        AtomicInteger attempts = new AtomicInteger(0);
        String outcome = CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(3, () -> {
            int n = attempts.incrementAndGet();
            if (n == 1) throw new DeadlockLoserDataAccessException("MySQL 1213 deadlock", null);
            if (n == 2) throw new AudioDependencyLockSetChangedException(Set.of(UUID.randomUUID()));
            return "COMMITTED";
        });
        assertThat(outcome).isEqualTo("COMMITTED");
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("Y: JpaMediaHlsVideoRenditionAdapter flushes pending managed changes BEFORE L1 detach/current-read reload inside write TX")
    void hibernateL1PendingChangesFlushedBeforeCurrentReadReloadInWriteTransaction() {
        SpringDataMediaHlsVideoRenditionJpaRepository rndRepo = mock(SpringDataMediaHlsVideoRenditionJpaRepository.class);
        SpringDataMediaHlsPackageRenditionRefJpaRepository refRepo = mock(SpringDataMediaHlsPackageRenditionRefJpaRepository.class);
        SpringDataMediaHlsTrackPackageJpaRepository pkgRepo = mock(SpringDataMediaHlsTrackPackageJpaRepository.class);
        EntityManager em = mock(EntityManager.class);

        JpaMediaHlsVideoRenditionAdapter adapter = new JpaMediaHlsVideoRenditionAdapter(rndRepo, refRepo, pkgRepo);
        ReflectionTestUtils.setField(adapter, "entityManager", em);

        UUID rndId = UUID.randomUUID();
        MediaHlsVideoRendition domain = HlsIncrementalJobIntentAndContractTest.verifiedRendition(UUID.randomUUID(), UUID.randomUUID(), "2160p");
        MediaHlsVideoRenditionJpaEntity entity = new MediaHlsVideoRenditionJpaEntity(
                rndId.toString(), domain.getRenditionUuid().toString(), domain.getAssetId().toString(),
                domain.getSourceVersionId().toString(), 1, domain.getSourceContentSha256().value(),
                "2160p", "efficient-h264-v1", "slow", 4, "PUBLIC_DELIVERY", "r2-hls", "pub-bucket",
                domain.getRenditionPrefix().value(), domain.getPlaylistKey().value(), domain.getInitSegmentKey().value(),
                "fence", "STAGING", NOW, NOW
        );
        when(em.getReference(MediaHlsVideoRenditionJpaEntity.class, rndId.toString())).thenReturn(entity);
        when(rndRepo.findByIdForUpdate(rndId.toString())).thenReturn(Optional.of(entity));

        // Simulate active read-write enclosing atomic activation transaction!
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        try {
            adapter.findByIdForUpdate(rndId);
            InOrder order = inOrder(em, rndRepo);
            // CRITICAL: flush() MUST run strictly BEFORE detach() so pending managed mutations are never discarded!
            order.verify(em).flush();
            order.verify(em).getReference(MediaHlsVideoRenditionJpaEntity.class, rndId.toString());
            order.verify(em).detach(entity);
            order.verify(rndRepo).findByIdForUpdate(rndId.toString());
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        }

        // In read-only context, flush() is NOT invoked
        EntityManager readOnlyEm = mock(EntityManager.class);
        ReflectionTestUtils.setField(adapter, "entityManager", readOnlyEm);
        when(readOnlyEm.getReference(MediaHlsVideoRenditionJpaEntity.class, rndId.toString())).thenReturn(entity);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        try {
            adapter.findByIdForUpdate(rndId);
            verify(readOnlyEm, never()).flush();
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        }
    }

    @Test
    @DisplayName("Z: Storage accounting computes unique bytes(R4K)+bytes(R1080) without double-counting R4K across P1 and P2")
    void storageAccountingDeduplicatesSharedRenditionBytes() {
        UUID assetId = UUID.randomUUID();
        long r4kBytes = 100_000_000L;
        long r1080Bytes = 35_000_000L;
        long p1ManifestBytes = 320L;
        long p2ManifestBytes = 580L;
        long audioBytes = 12_000_000L;

        MediaHlsVideoRenditionPort port = mock(MediaHlsVideoRenditionPort.class);
        when(port.summarizeStorageByAssetId(assetId)).thenReturn(new AssetRenditionStorageSnapshot(
                r4kBytes + r1080Bytes,              // unique verified rendition bytes
                (r4kBytes) + (r4kBytes + r1080Bytes), // logical package referenced bytes (P1 + P2)
                0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                p1ManifestBytes + p2ManifestBytes,  // sharedRefVideoPackageManifestBytes
                0L, audioBytes,
                2L, 2L, 1L, 0L
        ));
        HlsRenditionStorageAccountingService svc = new HlsRenditionStorageAccountingService(port);
        AssetHlsStorageReport report = svc.summarizeForAsset(assetId);

        assertThat(report.verifiedUniqueRenditionBytes()).isEqualTo(r4kBytes + r1080Bytes);
        assertThat(report.logicalPackageReferencedBytes()).isEqualTo(2 * r4kBytes + r1080Bytes);
        assertThat(report.deduplicatedSavedBytes()).isEqualTo(r4kBytes);
        assertThat(report.sharedRefVideoPackageManifestBytes()).isEqualTo(p1ManifestBytes + p2ManifestBytes);
        assertThat(report.totalUniqueRecordedNonPurgedBytes())
                .isEqualTo(r4kBytes + r1080Bytes + p1ManifestBytes + p2ManifestBytes + audioBytes);
        assertThat(report.liveR2BillingVerified()).isFalse();
        assertThat(report.metadataBasis()).isEqualTo(HlsRenditionStorageAccountingService.METADATA_BASIS);
    }

    @Test
    @DisplayName("Hardening: RollbackHlsVideoPackageUseCase enforces T1->T2->T7-2->T8->T9 lock order and rebind fails closed without history repo")
    void rollbackEnforcesGlobalLockOrderAndRebindFailsClosedWithoutHistoryRepository() {
        InMemoryIncrementalState state = new InMemoryIncrementalState();
        UUID videoAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        state.assets.put(videoAssetId, MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep-lock", NOW));

        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(videoAssetId, verId, "2160p");
        state.renditions.put(r4k.getId(), r4k);
        HlsRenditionObjectInventory r4kInv = r4k.parsedAuthoritativeInventory().orElseThrow();

        UUID p1Id = UUID.randomUUID();
        UUID p2Id = UUID.randomUUID();
        String p1Json = IncrementalHlsRenditionCoordinator.buildSharedRenditionsJson(
                HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", List.of(r4k)
        );
        TrackPackageRecord p1Sup = InMemoryIncrementalState.withStatus(
                HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p1Id, videoAssetId, verId, p1Json, 1L),
                "SUPERSEDED", null
        );
        TrackPackageRecord p2Ready = HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p2Id, videoAssetId, verId, p1Json, 2L);
        state.packages.put(p1Id, p1Sup);
        state.packages.put(p2Id, p2Ready);
        state.refs.add(new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p1Id, r4k.getId(), videoAssetId, verId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null, NOW
        ));
        state.refs.add(new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p2Id, r4k.getId(), videoAssetId, verId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, NOW
        ));

        when(state.storagePort.inspectRemoteObjectDigest(any(), any(), any(), any()))
                .thenReturn(new RemoteObjectDigestResult(true, 400L, ContentHash.of(p1Sup.entryManifestSha256()), 1, "OK"));
        when(state.storagePort.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.COMPLETE_MATCH, r4k.getRenditionPrefix(),
                r4kInv.objectCount(), r4kInv.totalSizeBytes(), true, true, true,
                r4kInv.playlistSha256(), r4k.getInitSegmentSha256(),
                List.of(), List.of(), List.of(), 1, 2, NOW, "OK"
        ));

        state.rollbackUseCase.execute(videoAssetId, p1Id, p2Id);

        // Verify strict Global Lock Order: T1 MediaAsset -> T2 Job -> T7-2 TrackPackages -> T8 Renditions -> T9 Refs!
        InOrder lockOrder = inOrder(state.assetRepo, state.jobRepo, state.trackPort, state.rndPort);
        lockOrder.verify(state.assetRepo).findByIdForUpdate(videoAssetId);
        lockOrder.verify(state.jobRepo).findActiveBySourceVersionIdForUpdate(verId);
        lockOrder.verify(state.trackPort).findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        lockOrder.verify(state.rndPort).findByIdsForUpdateOrderByIdAsc(List.of(r4k.getId()));
        lockOrder.verify(state.rndPort).findRefsByPackageIdForUpdateOrderBySortOrderAsc(p1Id);

        // Verify JpaMediaHlsTrackPackageAdapter.rebindAudioPackageTargetVideo fails closed without history repo
        JpaMediaHlsTrackPackageAdapter adapterNoHistory = new JpaMediaHlsTrackPackageAdapter(
                mock(SpringDataMediaHlsTrackPackageJpaRepository.class),
                mock(SpringDataMediaHlsTrackRevocationOutboxJpaRepository.class)
        );
        assertThatThrownBy(() -> adapterNoHistory.rebindAudioPackageTargetVideo(
                UUID.randomUUID(), p1Id, p2Id, "INCREMENTAL_ACTIVATION", null, NOW
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("audioBindingHistoryRepository is required");
    }

    private static final class InMemoryIncrementalState {
        final Map<UUID, MediaAsset> assets = new LinkedHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new LinkedHashMap<>();
        final Map<UUID, MediaVideoHlsPackage> legacyAttemptPackages = new LinkedHashMap<>();
        final Map<UUID, TrackPackageRecord> packages = new LinkedHashMap<>();
        final Map<UUID, MediaHlsVideoRendition> renditions = new LinkedHashMap<>();
        final List<MediaHlsPackageRenditionRef> refs = new ArrayList<>();
        final List<AudioBindingHistoryRecord> audioBindingHistory = new ArrayList<>();

        final HlsDualDestinationStoragePort storagePort = mock(HlsDualDestinationStoragePort.class);
        final HlsRenditionRemoteVerificationService remoteVerifier = new HlsRenditionRemoteVerificationService(storagePort, () -> NOW);
        final MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        final MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        final MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        final MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        final CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
        final RollbackHlsVideoPackageUseCase rollbackUseCase;

        InMemoryIncrementalState() {
            when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));

            when(jobRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findActiveBySourceVersionIdForUpdate(any())).thenAnswer(inv -> {
                UUID verId = inv.getArgument(0);
                return jobs.values().stream()
                        .filter(j -> verId.equals(j.getSourceVersionId())
                                && (j.getStatus() == MediaVideoPackagingJobStatus.PENDING
                                        || j.getStatus() == MediaVideoPackagingJobStatus.LEASED))
                        .findFirst();
            });
            when(jobRepo.save(any())).thenAnswer(inv -> {
                MediaVideoPackagingJob j = inv.getArgument(0);
                jobs.put(j.getId(), j);
                return j;
            });

            MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
            when(legacyPkgRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(legacyAttemptPackages.get(inv.getArgument(0))));
            when(legacyPkgRepo.save(any())).thenAnswer(inv -> {
                MediaVideoHlsPackage p = inv.getArgument(0);
                legacyAttemptPackages.put(p.getId(), p);
                return p;
            });

            when(trackPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(packages.get(inv.getArgument(0))));
            when(trackPort.findByAssetIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()))
                        .sorted(Comparator.comparing(p -> p.id().toString()))
                        .toList();
            });
            when(trackPort.findReadyPackage(any(), any(Integer.class), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                int ver = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()) && p.sourceVersionNumber() == ver
                                && p.packageMode() == mode && p.destination() == dest && "READY".equals(p.status()))
                        .findFirst();
            });
            when(trackPort.saveNewProcessingPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.activateProcessingPackageToReady(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord ready = inv.getArgument(1);
                packages.put(id, ready);
                return ready;
            });
            when(trackPort.restoreSupersededPackageToReady(any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                TrackPackageRecord restored = withStatus(cur, "READY", cur.targetVideoPackageId());
                packages.put(id, restored);
                return restored;
            });
            org.mockito.Mockito.doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                packages.put(id, withStatus(cur, "SUPERSEDED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markSupersededWithoutRemoteDelete(any(), any(), any());
            org.mockito.Mockito.doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                packages.put(id, withStatus(cur, "ABANDONED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markAbandonedWithoutRemoteDelete(any(), any(), any(), any());
            when(trackPort.findReadyAudioPackagesTargetingVideoPackage(any())).thenAnswer(inv -> findAudioTargeting(inv.getArgument(0)));
            when(trackPort.findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(any())).thenAnswer(inv -> findAudioTargeting(inv.getArgument(0)));
            org.mockito.Mockito.doAnswer(inv -> {
                UUID audioPkgId = inv.getArgument(0);
                UUID fromId = inv.getArgument(1);
                UUID toId = inv.getArgument(2);
                String type = inv.getArgument(3);
                UUID jId = inv.getArgument(4);
                Instant at = inv.getArgument(5);
                TrackPackageRecord cur = packages.get(audioPkgId);
                packages.put(audioPkgId, withStatus(cur, cur.status(), toId));
                audioBindingHistory.add(new AudioBindingHistoryRecord(UUID.randomUUID(), audioPkgId, fromId, toId, type, jId, at));
                return null;
            }).when(trackPort).rebindAudioPackageTargetVideo(any(), any(), any(), any(), any(), any());

            when(rndPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdsForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                List<UUID> ids = inv.getArgument(0);
                return ids.stream().map(renditions::get).filter(java.util.Objects::nonNull).toList();
            });
            when(rndPort.save(any())).thenAnswer(inv -> {
                MediaHlsVideoRendition r = inv.getArgument(0);
                renditions.put(r.getId(), r);
                return r;
            });
            when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(any())).thenAnswer(inv -> refsForPackage(inv.getArgument(0)));
            when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(any())).thenAnswer(inv -> refsForPackage(inv.getArgument(0)));
            when(rndPort.saveRef(any())).thenAnswer(inv -> {
                MediaHlsPackageRenditionRef ref = inv.getArgument(0);
                refs.add(ref);
                return ref;
            });
            when(rndPort.updateRefRoleForPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                HlsPackageRenditionRefRole newRole = inv.getArgument(1);
                String newTok = inv.getArgument(2);
                int updated = 0;
                for (int i = 0; i < refs.size(); i++) {
                    MediaHlsPackageRenditionRef r = refs.get(i);
                    if (pid.equals(r.packageId())) {
                        refs.set(i, new MediaHlsPackageRenditionRef(
                                r.id(), r.packageId(), r.renditionId(), r.assetId(), r.sourceVersionId(),
                                r.sourceVersionNumber(), r.qualityTier(), r.sortOrder(), newRole, newTok, r.createdAt()
                        ));
                        updated++;
                    }
                }
                return updated;
            });
            when(rndPort.deleteRefsByPackageId(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                int before = refs.size();
                refs.removeIf(r -> pid.equals(r.packageId()));
                return before - refs.size();
            });

            HlsRenditionOwnershipService ownershipService = new HlsRenditionOwnershipService(assetRepo, trackPort, rndPort, () -> NOW);
            this.publicationUseCase = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                    assetRepo, null, jobRepo, legacyPkgRepo, trackPort, rndPort, ownershipService, remoteVerifier, () -> NOW
            );
            this.rollbackUseCase = new RollbackHlsVideoPackageUseCase(
                    assetRepo, jobRepo, trackPort, rndPort, ownershipService, remoteVerifier, () -> NOW, null
            );
        }

        List<MediaHlsPackageRenditionRef> refsForPackage(UUID pkgId) {
            return refs.stream().filter(r -> pkgId.equals(r.packageId()))
                    .sorted(Comparator.comparingInt(MediaHlsPackageRenditionRef::sortOrder))
                    .toList();
        }

        private List<TrackPackageRecord> findAudioTargeting(UUID videoPkgId) {
            return packages.values().stream()
                    .filter(p -> "READY".equals(p.status())
                            && p.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && videoPkgId.equals(p.targetVideoPackageId()))
                    .sorted(Comparator.comparing(p -> p.id().toString()))
                    .toList();
        }

        private static TrackPackageRecord withStatus(TrackPackageRecord c, String status, UUID targetVideoId) {
            return new TrackPackageRecord(
                    c.id(), c.assetId(), c.sourceVersionId(), c.sourceVersionNumber(), c.packageUuid(),
                    c.packageMode(), c.destination(), c.storageProviderId(), c.storageBucketName(),
                    c.basePrefix(), c.entryManifestKey(), c.entryManifestSha256(), targetVideoId,
                    c.segmentDurationSeconds(), c.durationSeconds(), c.sampleRateHz(), c.channels(),
                    c.renditionsJson(), c.artifactsManifestJson(), c.totalSizeBytes(), c.objectCount(),
                    status, c.createdAt(), c.verifiedAt(), c.readyAt(), c.encodingProfile(),
                    c.effectiveX264Preset(), c.storageLayout(), c.persistenceVersion()
            );
        }
    }
}
