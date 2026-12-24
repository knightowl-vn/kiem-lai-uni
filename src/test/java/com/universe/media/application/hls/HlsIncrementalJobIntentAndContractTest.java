package com.universe.media.application.hls;

import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.DeliveryRecoveryAssessment;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.HistoricalMetadataState;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.PhysicalAvailabilityState;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.RecoveryDecision;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.AddMissingRenditionsRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRequestOutcome;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaHlsVideoRendition.VerifiedRenditionEvidence;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers Section 26 cases A, B, C, D, O, P and OPTIMIZATION05 backend contract handoff.
 */
class HlsIncrementalJobIntentAndContractTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
    private static final ContentHash SOURCE_SHA = ContentHash.of("1".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("2".repeat(64));
    private static final ContentHash TIMELINE_SHA = ContentHash.of("3".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("4".repeat(64));
    private static final ContentHash SEG_SHA = ContentHash.of("5".repeat(64));

    @Test
    @DisplayName("C: HlsIncrementalJobIntent enforces set invariants and deterministic JSON round-trip")
    void incrementalJobIntentEnforcesSetInvariantsAndRoundTrip() {
        UUID r4k = UUID.randomUUID();
        HlsIncrementalJobIntent intent = new HlsIncrementalJobIntent(
                List.of("1080p"),
                List.of("2160p", "1080p"),
                Map.of("2160p", r4k),
                List.of("1080p"),
                "inc:token-1"
        );
        String json = intent.toCanonicalJson();
        HlsIncrementalJobIntent parsed = HlsIncrementalJobIntent.parseStrict(json);
        assertThat(parsed).isEqualTo(intent);
        assertThat(parsed.missingRequestedRenditions().toCanonicalCsv()).isEqualTo("1080p");
        assertThat(parsed.targetRequestedRenditions().toCanonicalCsv()).isEqualTo("2160p,1080p");

        // Reject overlap between reuse and missing
        assertThatThrownBy(() -> new HlsIncrementalJobIntent(
                List.of("2160p"), List.of("2160p"), Map.of("2160p", r4k), List.of("2160p"), "tok"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot be both reusable and missing");

        // Reject target mismatch (silent broadening/narrowing)
        assertThatThrownBy(() -> new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p", "720p"), Map.of("2160p", r4k), List.of("1080p"), "tok"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must equal reuse");
    }

    @Test
    @DisplayName("A: Feature gate fails closed when media.hls.incremental-renditions.enabled=false")
    void featureGateFailsClosedWhenDisabled() {
        TestHarness h = new TestHarness(false);
        assertThatThrownBy(() -> h.service.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(h.assetId, List.of("2160p"), "efficient-h264-v1", "k1")
        )).isInstanceOf(HybridHlsPackagingDisabledException.class);

        assertThatThrownBy(() -> h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, UUID.randomUUID(), null, List.of("1080p"), "k2")
        )).isInstanceOf(HybridHlsPackagingDisabledException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2160p", "1080p", "720p", "2160p,1080p", "2160p,720p", "1080p,720p", "2160p,1080p,720p"})
    @DisplayName("B: All seven canonical rendition combinations accepted for initial immutable publication")
    void allSevenRenditionCombinationsAccepted(String csv) {
        TestHarness h = new TestHarness(true);
        List<String> tiers = Arrays.asList(csv.split(","));
        IncrementalJobRequestResultDTO res = h.service.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(h.assetId, tiers, "efficient-h264-v1", "init-" + csv)
        );
        assertThat(res.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);
        assertThat(res.jobIntent()).isEqualTo(HlsPackagingJobIntent.INITIAL_OR_FULL.name());
        assertThat(res.targetRenditions()).containsExactlyElementsOf(tiers);
        assertThat(res.encodeOnlyTiers()).containsExactlyElementsOf(tiers);
        assertThat(res.reuseTiers()).isEmpty();
    }

    @Test
    @DisplayName("B: Rejects empty or arbitrary rendition identifiers (never accepts FFmpeg arguments)")
    void rejectsInvalidRenditionSelection() {
        TestHarness h = new TestHarness(true);
        assertThatThrownBy(() -> h.service.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(h.assetId, List.of("-crf 18"), null, "bad-1")
        )).isInstanceOf(InvalidHlsRenditionSelectionException.class);
        assertThatThrownBy(() -> h.service.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(h.assetId, List.of(), null, "bad-2")
        )).isInstanceOf(InvalidHlsRenditionSelectionException.class);
    }

    @Test
    @DisplayName("C & D: Deterministic add-1080p encodes ONLY 1080p, reuses 4K, handles idempotency replay and ALREADY_SATISFIED")
    void deterministicAddMissingRenditionAndIdempotency() {
        TestHarness h = new TestHarness(true);
        UUID p1Id = UUID.randomUUID();
        MediaHlsVideoRendition r4k = verifiedRendition(h.assetId, h.versionId, "2160p");
        TrackPackageRecord p1 = sharedReadyPackage(p1Id, h.assetId, h.versionId, "[\"2160p\"]", 1L);
        MediaHlsPackageRenditionRef ref4k = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p1Id, r4k.getId(), h.assetId, h.versionId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, NOW
        );

        when(h.trackPackagePort.findReadyPackageForUpdate(h.assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(p1));
        when(h.renditionPort.findRefsByPackageIdOrderBySortOrderAsc(p1Id)).thenReturn(List.of(ref4k));
        when(h.renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(p1Id)).thenReturn(List.of(ref4k));
        when(h.renditionPort.findByIdsForUpdateOrderByIdAsc(List.of(r4k.getId()))).thenReturn(List.of(r4k));

        // 1. Honest ALREADY_SATISFIED when requesting 2160p again under matching contract
        IncrementalJobRequestResultDTO already = h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 1L, List.of("2160p"), null)
        );
        assertThat(already.outcome()).isEqualTo(IncrementalRequestOutcome.ALREADY_SATISFIED);
        assertThat(already.encodeOnlyTiers()).isEmpty();
        assertThat(already.reuseTiers()).containsExactly("2160p");
        assertThat(already.jobId()).isNull();

        // 2. Request adding 1080p -> target=[2160p, 1080p], encodeOnly=[1080p], reuse=[2160p]
        IncrementalJobRequestResultDTO added = h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 1L, List.of("1080p"), "add-1080-k1")
        );
        assertThat(added.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);
        assertThat(added.jobIntent()).isEqualTo(HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name());
        assertThat(added.targetRenditions()).containsExactly("2160p", "1080p");
        assertThat(added.encodeOnlyTiers()).containsExactly("1080p");
        assertThat(added.reuseTiers()).containsExactly("2160p");

        // 3. Replay with same idempotency key -> REPLAYED_BY_IDEMPOTENCY_KEY
        when(h.jobRepo.findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(h.versionId, "add-1080-k1"))
                .thenReturn(Optional.of(h.lastSavedJob));
        IncrementalJobRequestResultDTO replayed = h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 1L, List.of("1080p"), "add-1080-k1")
        );
        assertThat(replayed.outcome()).isEqualTo(IncrementalRequestOutcome.REPLAYED_BY_IDEMPOTENCY_KEY);
        assertThat(replayed.jobId()).isEqualTo(added.jobId());

        // 4. Conflicting idempotency key payload -> rejected
        assertThatThrownBy(() -> h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 1L, List.of("720p"), "add-1080-k1")
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("different requested additions");
    }

    @Test
    @DisplayName("O & P: Stale active package/version fencing and conflicting active job rejection")
    void stalePackageFencingAndConcurrentConflictRejection() {
        TestHarness h = new TestHarness(true);
        UUID p1Id = UUID.randomUUID();
        MediaHlsVideoRendition r4k = verifiedRendition(h.assetId, h.versionId, "2160p");
        TrackPackageRecord p1 = sharedReadyPackage(p1Id, h.assetId, h.versionId, "[\"2160p\"]", 5L);
        MediaHlsPackageRenditionRef ref4k = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p1Id, r4k.getId(), h.assetId, h.versionId, 1,
                "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, NOW
        );
        when(h.trackPackagePort.findReadyPackageForUpdate(h.assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(p1));
        when(h.renditionPort.findRefsByPackageIdOrderBySortOrderAsc(p1Id)).thenReturn(List.of(ref4k));
        when(h.renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(p1Id)).thenReturn(List.of(ref4k));
        when(h.renditionPort.findByIdsForUpdateOrderByIdAsc(List.of(r4k.getId()))).thenReturn(List.of(r4k));

        // Stale active package ID
        assertThatThrownBy(() -> h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, UUID.randomUUID(), 5L, List.of("1080p"), null)
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("Stale expectedActiveVideoPackageId");

        // Stale package persistence generation
        assertThatThrownBy(() -> h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 4L, List.of("1080p"), null)
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("Stale expectedActiveVideoPackageVersion");

        // Active job already adding 1080p -> same request reuses active job, different request (720p) throws conflict
        HlsIncrementalJobIntent activeIntent = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"), Map.of("2160p", r4k.getId()), List.of("1080p"), "inc:tok"
        );
        MediaVideoPackagingJob activeJob = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), h.assetId, h.versionId, 1, MediaVideoPackagingMode.HYBRID,
                "2160p,1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p1Id, 5L,
                activeIntent.toCanonicalJson(), null, 3, NOW
        );
        when(h.jobRepo.findActiveBySourceVersionIdForUpdate(h.versionId)).thenReturn(Optional.of(activeJob));

        IncrementalJobRequestResultDTO reused = h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 5L, List.of("1080p"), null)
        );
        assertThat(reused.outcome()).isEqualTo(IncrementalRequestOutcome.REUSED_ACTIVE_JOB);

        assertThatThrownBy(() -> h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, p1Id, 5L, List.of("720p"), null)
        )).isInstanceOf(MediaPackagingModeConflictException.class);
    }

    @Test
    @DisplayName("Legacy exclusive package rejected for zero-copy add; explicit recovery preserves sourceVersionId")
    void legacyExclusivePackageRequiresExplicitRecoveryPreservingSourceVersion() {
        TestHarness h = new TestHarness(true);
        UUID legacyPkgId = UUID.randomUUID();
        TrackPackageRecord legacyPkg = new TrackPackageRecord(
                legacyPkgId, h.assetId, h.versionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", "hls/v/abc/", "hls/v/abc/master.m3u8", "a".repeat(64),
                null, 4, 120.0, null, null, "[\"2160p\"]", null, 50_000_000L, 35, "READY",
                NOW, NOW, NOW, "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
        );
        when(h.trackPackagePort.findReadyPackageForUpdate(h.assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyPkg));

        IncrementalJobRequestResultDTO blocked = h.service.requestAddMissingRenditions(
                new AddMissingRenditionsRequest(h.assetId, legacyPkgId, null, List.of("1080p"), null)
        );
        assertThat(blocked.outcome()).isEqualTo(IncrementalRequestOutcome.RECOVERY_REQUIRED);
        assertThat(blocked.detail()).contains("EXCLUSIVE_PACKAGE_PREFIX");

        // Explicit delivery recovery succeeds preserving exact same sourceVersionId
        IncrementalJobRequestResultDTO recovery = h.service.requestExplicitDeliveryRecovery(
                new ExplicitDeliveryRecoveryRequest(h.assetId, h.versionId, List.of("2160p", "1080p"), "efficient-h264-v1", "rec-1")
        );
        assertThat(recovery.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);
        assertThat(recovery.jobIntent()).isEqualTo(HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY.name());
        assertThat(h.lastSavedJob.getSourceVersionId()).isEqualTo(h.versionId);
        assertThat(h.lastSavedJob.getExpectedActiveVideoPackageId()).isEqualTo(legacyPkgId);
    }

    @Test
    @DisplayName("OPTIMIZATION05 status DTO & active job cancellation work cleanly")
    void statusDtoAndActiveJobCancellation() {
        TestHarness h = new TestHarness(true);
        UUID p1Id = UUID.randomUUID();
        TrackPackageRecord p1 = sharedReadyPackage(p1Id, h.assetId, h.versionId,
                "{\"profile\":\"efficient-h264-v1\",\"segDur\":4,\"video\":[{\"tier\":\"2160p\"}]}", 2L);
        MediaHlsVideoRendition r4k = verifiedRendition(h.assetId, h.versionId, "2160p");

        when(h.recoveryService.assessDeliveryAvailability(h.assetId, false)).thenReturn(
                new DeliveryRecoveryAssessment(
                        h.assetId, h.versionId, 1, true, SOURCE_SHA,
                        HistoricalMetadataState.READY_SHARED_IMMUTABLE, p1Id,
                        PhysicalAvailabilityState.VERIFIED_PRESENT, RecoveryDecision.SAFE_TO_REUSE_FOR_INCREMENTAL,
                        true, true, false, List.of(), 1, 2, "VERIFIED_PHYSICAL_AVAILABILITY", "OK"
                )
        );
        when(h.storageAccountingService.summarizeForAsset(h.assetId)).thenReturn(
                new AssetHlsStorageReport(
                        h.assetId, HlsRenditionStorageAccountingService.METADATA_BASIS, false,
                        50_000_000L, 50_000_000L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 400L, 0L, 5_000_000L,
                        55_000_400L, false, 1L, 1L, 0L, 0L
                )
        );
        when(h.trackPackagePort.findById(p1Id)).thenReturn(Optional.of(p1));
        when(h.renditionPort.findVerifiedByAssetAndSourceVersion(h.assetId, h.versionId)).thenReturn(List.of(r4k));
        when(h.trackPackagePort.findSupersededVideoPackagesByAssetAndSourceVersion(h.assetId, h.versionId))
                .thenReturn(List.of());

        IncrementalRenditionStatusDTO status = h.service.getIncrementalRenditionStatus(h.assetId, false);
        assertThat(status.currentAvailableTiers()).containsExactly("2160p");
        assertThat(status.missingStandardTiers()).containsExactly("1080p", "720p");
        assertThat(status.estimatedAdditionalBytesByMissingTier()).containsKeys("1080p", "720p");
        assertThat(status.recordedStorageReport().metadataBasis())
                .isEqualTo(HlsRenditionStorageAccountingService.METADATA_BASIS);

        // Active job cancellation
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), h.assetId, h.versionId, 1, MediaVideoPackagingMode.HYBRID,
                "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow", 3, NOW
        );
        when(h.jobRepo.findByIdForUpdate(job.getId())).thenReturn(Optional.of(job));
        boolean cancelled = h.service.cancelActiveIncrementalJob(h.assetId, job.getId(), "Operator abort");
        assertThat(cancelled).isTrue();
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
    }

    private static final class TestHarness {
        final UUID assetId = UUID.randomUUID();
        final UUID versionId = UUID.randomUUID();
        final MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        final MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        final MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        final MediaHlsTrackPackagePort trackPackagePort = mock(MediaHlsTrackPackagePort.class);
        final MediaHlsVideoRenditionPort renditionPort = mock(MediaHlsVideoRenditionPort.class);
        final HlsRenditionStorageAccountingService storageAccountingService = mock(HlsRenditionStorageAccountingService.class);
        final HlsDeliveryAvailabilityAndRecoveryService recoveryService = mock(HlsDeliveryAvailabilityAndRecoveryService.class);
        final RollbackHlsVideoPackageUseCase rollbackUseCase = mock(RollbackHlsVideoPackageUseCase.class);
        final ClockPort clockPort = () -> NOW;
        final MediaHlsIncrementalRenditionContractService service;
        MediaVideoPackagingJob lastSavedJob;

        TestHarness(boolean enabled) {
            MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep1", NOW);
            MediaAssetVersion version = MediaAssetVersion.create(
                    versionId, assetId, 1,
                    new StorageLocation(StorageProviderId.of("local-source"), StorageKey.of("videos/ep1.mp4")),
                    null, SOURCE_SHA, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), 1_000_000L, "ep1.mp4", NOW
            );
            when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
            when(assetRepo.findById(assetId)).thenReturn(Optional.of(asset));
            when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(version));
            when(jobRepo.save(any())).thenAnswer(inv -> {
                lastSavedJob = inv.getArgument(0);
                return lastSavedJob;
            });
            this.service = new MediaHlsIncrementalRenditionContractService(
                    assetRepo, versionRepo, jobRepo, trackPackagePort, renditionPort,
                    storageAccountingService, recoveryService, rollbackUseCase, clockPort,
                    null, enabled, HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow"
            );
        }
    }

    static MediaHlsVideoRendition verifiedRendition(UUID assetId, UUID versionId, String tier) {
        UUID rndUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, rndUuid, HlsStorageKeyFormat.V2);
        StorageKey pl = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey init = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), rndUuid, assetId, versionId, 1, SOURCE_SHA, tier,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 4, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", prefix, pl, init, "fence-1", NOW
        );
        HlsRenditionObjectInventory inv = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", 256L, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", 1024L, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1_000_000L, SEG_SHA)
        ));
        r.markVerifiedAvailable("fence-1", new VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"space\":\"bt709\"}",
                1, 4.0, TIMELINE_SHA, inv.canonicalInventoryDigest(),
                10_000_000L, 8_000_000L, inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), NOW
        ), NOW);
        return r;
    }

    static TrackPackageRecord sharedReadyPackage(UUID pkgId, UUID assetId, UUID versionId, String renditionsJson, Long version) {
        UUID pkgUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2);
        return new TrackPackageRecord(
                pkgId, assetId, versionId, 1, pkgUuid, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "pub-bucket", prefix.value(), prefix.value() + "master.m3u8", "a".repeat(64),
                null, 4, 120.0, null, null, renditionsJson, "{}", 400L, 4, "READY",
                NOW, NOW, NOW, "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, version
        );
    }
}
