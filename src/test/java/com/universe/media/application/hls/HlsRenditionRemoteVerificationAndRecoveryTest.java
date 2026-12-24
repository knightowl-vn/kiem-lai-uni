package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.DeliveryRecoveryAssessment;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.PhysicalAvailabilityState;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.RecoveryDecision;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionResult;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionStatus;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionReusePolicy.Decision;
import com.universe.media.domain.HlsRenditionReusePolicy.MediaTimelineProof;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionReusePolicy.ReuseTarget;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.r2hls.R2HlsPackageStorageAdapter;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers Section 26 cases E, F, I, J, K, L, M: real RemoteVerificationReceipt producer,
 * missing-object recovery decisions, immutable If-None-Match overwrite protection, and
 * playlist/init/inventory integrity mismatches.
 */
class HlsRenditionRemoteVerificationAndRecoveryTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:30:00Z");
    private static final ContentHash SOURCE_SHA = ContentHash.of("1".repeat(64));
    private static final ContentHash TIMELINE_SHA = ContentHash.of("3".repeat(64));

    @Test
    @DisplayName("E, F, J, K: Receipt producer issues valid receipt for hydrated matching rendition and fails closed on missing/mismatched/expired")
    void receiptProducerAndReusePolicyIntegration() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(assetId, verId, "2160p");
        HlsRenditionObjectInventory inv = r4k.parsedAuthoritativeInventory().orElseThrow();

        HlsDualDestinationStoragePort storage = mock(HlsDualDestinationStoragePort.class);
        HlsRenditionRemoteVerificationService producer = new HlsRenditionRemoteVerificationService(storage, () -> NOW);

        // 1. Happy path: COMPLETE_MATCH produces valid receipt passing HlsRenditionReusePolicy
        when(storage.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.COMPLETE_MATCH, r4k.getRenditionPrefix(),
                inv.objectCount(), inv.totalSizeBytes(), true, true, true,
                inv.playlistSha256(), r4k.getInitSegmentSha256(),
                List.of(), List.of(), List.of(), 1, 2, NOW, "OK"
        ));
        ReceiptProductionResult res = producer.produceReceipt(r4k, false, () -> false);
        assertThat(res.isVerified()).isTrue();
        assertThat(res.listRequestCount()).isEqualTo(1);
        assertThat(res.getRequestCount()).isEqualTo(2);

        HlsRenditionReusePolicy policy = new HlsRenditionReusePolicy();
        MediaTimelineProof proof = new MediaTimelineProof(true, true, true, true, TIMELINE_SHA, 0.0, 0.04);
        ReuseTarget target = new ReuseTarget(
                assetId, verId, 1, SOURCE_SHA, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 4,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "pub-bucket", 25.0, 4.0, 1, proof, "{\"space\":\"bt709\"}"
        );
        assertThat(policy.evaluate(r4k, target, res.receipt(), NOW).decision()).isEqualTo(Decision.SAFE_TO_REUSE);

        // F: Incompatible encoding profile or segment duration fails closed
        ReuseTarget wrongSegTarget = new ReuseTarget(
                assetId, verId, 1, SOURCE_SHA, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY, HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                "pub-bucket", 25.0, 4.0, 1, proof, "{\"space\":\"bt709\"}"
        );
        assertThat(policy.evaluate(r4k, wrongSegTarget, res.receipt(), NOW).decision()).isEqualTo(Decision.INCOMPATIBLE);

        // J: Expired receipt fails closed (TTL = 15m)
        Instant afterExpiry = NOW.plus(Duration.ofMinutes(16));
        assertThat(producer.isReceiptStillValidForLockedRendition(r4k, res.receipt(), afterExpiry)).isFalse();
        assertThat(policy.evaluate(r4k, target, res.receipt(), afterExpiry).decision())
                .isEqualTo(Decision.REVERIFICATION_REQUIRED);

        // K: Playlist SHA-256 mismatch fails closed
        when(storage.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.COMPLETE_MATCH, r4k.getRenditionPrefix(),
                inv.objectCount(), inv.totalSizeBytes(), true, true, true,
                ContentHash.of("f".repeat(64)), r4k.getInitSegmentSha256(),
                List.of(), List.of(), List.of(), 1, 2, NOW, "tampered"
        ));
        ReceiptProductionResult badPlaylist = producer.produceReceipt(r4k, false, () -> false);
        assertThat(badPlaylist.isVerified()).isFalse();
        assertThat(badPlaylist.status()).isEqualTo(ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH);

        // I: Missing objects returns MISSING_REMOTE_OBJECTS (never issues receipt)
        when(storage.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.MISSING_OBJECTS, r4k.getRenditionPrefix(),
                2, 1280L, true, false, false,
                inv.playlistSha256(), r4k.getInitSegmentSha256(),
                List.of("seg_00001.m4s"), List.of(), List.of(), 1, 2, NOW, "missing seg_00001.m4s"
        ));
        ReceiptProductionResult missing = producer.produceReceipt(r4k, false, () -> false);
        assertThat(missing.isVerified()).isFalse();
        assertThat(missing.status()).isEqualTo(ReceiptProductionStatus.MISSING_REMOTE_OBJECTS);
        assertThat(missing.missingRelativePaths()).containsExactly("seg_00001.m4s");

        // J: Non-hydrated lightweight rendition (objectsManifestJson == null) fails closed immediately
        MediaHlsVideoRendition lightweight = MediaHlsVideoRendition.reconstitute(
                r4k.getId(), r4k.getRenditionUuid(), assetId, verId, 1, SOURCE_SHA, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 4, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket",
                r4k.getRenditionPrefix(), r4k.getPlaylistKey(), r4k.getInitSegmentKey(), "fence-1",
                r4k.getInitSegmentSha256(), r4k.getActualCodecString(), 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, r4k.getColorMetadataJson(), 1, 4.0,
                TIMELINE_SHA, inv.canonicalInventoryDigest(), 10_000_000L, 8_000_000L,
                inv.totalSizeBytes(), inv.objectCount(), null, NOW,
                r4k.getStatus(), null, null, null, null, null, NOW, NOW, 0L
        );
        ReceiptProductionResult unhydrated = producer.produceReceipt(lightweight, false, () -> false);
        assertThat(unhydrated.status()).isEqualTo(ReceiptProductionStatus.INVENTORY_NOT_HYDRATED);
    }

    @Test
    @DisplayName("I: Missing-object recovery service distinguishes empty-bucket legacy & immutable cases vs unverified source")
    void missingObjectRecoveryAssessmentDistinguishesAllCases() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep1", NOW);
        MediaAssetVersion verifiedSource = MediaAssetVersion.create(
                verId, assetId, 1,
                new StorageLocation(StorageProviderId.of("local-source"), StorageKey.of("v/ep1.mp4")),
                null, SOURCE_SHA, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), 10_000L, "ep1.mp4", NOW
        );

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        HlsDualDestinationStoragePort storage = mock(HlsDualDestinationStoragePort.class);
        HlsRenditionRemoteVerificationService verifier = new HlsRenditionRemoteVerificationService(storage, () -> NOW);
        HlsDeliveryAvailabilityAndRecoveryService recoveryService = new HlsDeliveryAvailabilityAndRecoveryService(
                assetRepo, versionRepo, trackPort, rndPort, verifier
        );

        when(assetRepo.findById(assetId)).thenReturn(Optional.of(asset));
        when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(verifiedSource));

        // Case A: READY legacy package in DB, but R2 bucket is empty (master.m3u8 missing)
        TrackPackageRecord legacyPkg = new TrackPackageRecord(
                UUID.randomUUID(), assetId, verId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                "hls/v/legacy/", "hls/v/legacy/master.m3u8", "a".repeat(64),
                null, 6, 120.0, null, null, "[\"1080p\"]", null, 5_000_000L, 25, "READY",
                NOW, NOW, NOW, "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
        );
        when(trackPort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyPkg));
        when(storage.inspectRemoteObjectDigest(any(), any(), any(), any()))
                .thenReturn(new RemoteObjectDigestResult(false, 0L, null, 1, "NoSuchKey"));

        DeliveryRecoveryAssessment legacyMissing = recoveryService.assessDeliveryAvailability(assetId, true);
        assertThat(legacyMissing.decision()).isEqualTo(RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED);
        assertThat(legacyMissing.physicalAvailabilityState()).isEqualTo(PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE);
        assertThat(legacyMissing.safeForZeroCopyReuse()).isFalse();
        assertThat(legacyMissing.eligibleForExplicitDeliveryRebuild()).isTrue();
        assertThat(legacyMissing.sourceIdentityVerified()).isTrue();

        // Case B: Shared immutable rendition exists in DB, but R2 objects expired/missing
        UUID p1Id = UUID.randomUUID();
        MediaHlsVideoRendition r4k = HlsIncrementalJobIntentAndContractTest.verifiedRendition(assetId, verId, "2160p");
        TrackPackageRecord sharedPkg = HlsIncrementalJobIntentAndContractTest.sharedReadyPackage(p1Id, assetId, verId, "[\"2160p\"]", 0L);
        MediaHlsPackageRenditionRef ref4k = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), p1Id, r4k.getId(), assetId, verId, 1, "2160p", 0, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, NOW
        );
        when(trackPort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(sharedPkg));
        when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(p1Id)).thenReturn(List.of(ref4k));
        when(rndPort.findById(r4k.getId())).thenReturn(Optional.of(r4k));
        when(storage.inspectRemoteRendition(any())).thenReturn(new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.MISSING_OBJECTS, r4k.getRenditionPrefix(),
                0, 0L, false, false, false, null, null,
                List.of("playlist.m3u8", "init.mp4", "seg_00001.m4s"), List.of(), List.of(), 1, 0, NOW, "Bucket empty"
        ));

        DeliveryRecoveryAssessment immutableMissing = recoveryService.assessDeliveryAvailability(assetId, true);
        assertThat(immutableMissing.decision()).isEqualTo(RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED);
        assertThat(immutableMissing.safeForZeroCopyReuse()).isFalse();
        assertThat(immutableMissing.eligibleForExplicitDeliveryRebuild()).isTrue();

        // Case D: Unverified source identity -> SOURCE_REPLACEMENT_REQUIRED
        MediaAssetVersion unverifiedSource = MediaAssetVersion.create(
                verId, assetId, 1,
                new StorageLocation(StorageProviderId.of("local-source"), StorageKey.of("v/ep1.mp4")),
                null, SOURCE_SHA, ContentHashStatus.CLIENT_DECLARED_UNVERIFIED, MimeType.of("video/mp4"), 10_000L, "ep1.mp4", NOW
        );
        when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(unverifiedSource));
        DeliveryRecoveryAssessment needSource = recoveryService.assessDeliveryAvailability(assetId, true);
        assertThat(needSource.decision()).isEqualTo(RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED);
        assertThat(needSource.sourceReplacementRequired()).isTrue();
    }

    @Test
    @DisplayName("L & M: R2HlsPackageStorageAdapter enforces If-None-Match:* create-only upload, rejects 412 conflicting bytes, and never trusts ETag")
    void r2AdapterCreateOnlyUploadAndBoundedInspection(@TempDir Path tempDir) throws Exception {
        byte[] initBytes = "fake-init-mp4-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] segBytes = "fake-seg-m4s-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] plBytes = "#EXTM3U\n#EXT-X-VERSION:7\n".getBytes(StandardCharsets.UTF_8);
        Path initFile = tempDir.resolve("init.mp4");
        Path segFile = tempDir.resolve("seg_00001.m4s");
        Path plFile = tempDir.resolve("playlist.m3u8");
        Files.write(initFile, initBytes);
        Files.write(segFile, segBytes);
        Files.write(plFile, plBytes);

        ContentHash initSha = sha256(initBytes);
        ContentHash segSha = sha256(segBytes);
        ContentHash plSha = sha256(plBytes);

        UUID assetId = UUID.randomUUID();
        UUID rndUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, rndUuid, HlsStorageKeyFormat.V2);
        StorageKey plKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        StorageKey segKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "seg_00001.m4s");

        HlsRenditionObjectInventory inv = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("init.mp4", initBytes.length, initSha),
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", plBytes.length, plSha),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", segBytes.length, segSha)
        ));

        S3Client s3 = mock(S3Client.class);
        List<PutObjectRequest> capturedPuts = new ArrayList<>();
        Map<String, byte[]> remoteStore = Map.of(
                initKey.value(), initBytes,
                segKey.value(), segBytes,
                plKey.value(), plBytes
        );

        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invoc -> {
            PutObjectRequest req = invoc.getArgument(0);
            capturedPuts.add(req);
            return PutObjectResponse.builder().eTag("\"not-a-sha256-etag\"").build();
        });
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder()
                .contents(
                        S3Object.builder().key(initKey.value()).size((long) initBytes.length).eTag("\"bogus-etag-1\"").build(),
                        S3Object.builder().key(plKey.value()).size((long) plBytes.length).eTag("\"bogus-etag-2\"").build(),
                        S3Object.builder().key(segKey.value()).size((long) segBytes.length).eTag("\"bogus-etag-3\"").build()
                )
                .isTruncated(false)
                .build());
        when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(invoc -> {
            GetObjectRequest req = invoc.getArgument(0);
            byte[] data = remoteStore.get(req.key());
            return new ResponseInputStream<>(
                    GetObjectResponse.builder().contentLength((long) data.length).build(),
                    AbortableInputStream.create(new ByteArrayInputStream(data))
            );
        });

        R2HlsStorageProperties props = new R2HlsStorageProperties(
                "pub-bucket", "https://acct.r2.cloudflarestorage.com", "ak", "sk",
                "auto", 2, 10, 30, 1, 10_000_000L, 1000, 60, 100, 1000, false
        );
        R2HlsPackageStorageAdapter adapter = new R2HlsPackageStorageAdapter(props, s3, "public, max-age=31536000, immutable");

        HlsRenditionUploadCommand cmd = new HlsRenditionUploadCommand(
                HlsStorageDestination.PUBLIC_HLS, "pub-bucket", assetId, 1, rndUuid,
                prefix, plKey, initKey, "fence-upload-1", inv,
                List.of(
                        new RenditionObjectToUpload("init.mp4", initKey, initBytes.length, initSha, HlsArtifactType.INIT_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_INIT, initFile),
                        new RenditionObjectToUpload("seg_00001.m4s", segKey, segBytes.length, segSha, HlsArtifactType.MEDIA_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_SEGMENT, segFile),
                        new RenditionObjectToUpload("playlist.m3u8", plKey, plBytes.length, plSha, HlsArtifactType.MEDIA_PLAYLIST, HlsPackageKeyValidator.MIME_HLS_PLAYLIST, plFile)
                ),
                () -> false
        );

        HlsRenditionUploadResult result = adapter.uploadImmutableRendition(cmd);
        assertThat(result.putRequestCount()).isEqualTo(3);
        assertThat(result.verifiedPlaylistSha256()).isEqualTo(plSha);
        assertThat(result.verifiedInitSegmentSha256()).isEqualTo(initSha);
        // Every PUT used create-only If-None-Match: * and uploaded playlist.m3u8 LAST!
        assertThat(capturedPuts).allSatisfy(p -> assertThat(p.ifNoneMatch()).isEqualTo("*"));
        assertThat(capturedPuts.get(2).key()).isEqualTo(plKey.value());

        // M: Conflicting 412 overwrite fails closed!
        S3Client conflictS3 = mock(S3Client.class);
        when(conflictS3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(412).message("Precondition Failed").build());
        when(conflictS3.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength(9L).build(),
                AbortableInputStream.create(new ByteArrayInputStream("DIFFERENT".getBytes(StandardCharsets.UTF_8)))
        ));
        R2HlsPackageStorageAdapter conflictAdapter = new R2HlsPackageStorageAdapter(props, conflictS3, "public, max-age=31536000, immutable");
        assertThatThrownBy(() -> conflictAdapter.uploadImmutableRendition(cmd))
                .isInstanceOf(StorageObjectAlreadyExistsException.class)
                .hasMessageContaining("init.mp4");

        // Bounded inspection verifies playlist & init via streamed GET SHA-256 (2 GETs, 1 LIST; NOT downloading segments)
        HlsRemoteRenditionInspection inspection = adapter.inspectRemoteRendition(
                new HlsRemoteRenditionInspectionCommand(
                        HlsStorageDestination.PUBLIC_HLS, "pub-bucket", prefix, plKey, initKey,
                        inv, false, 10, 100, Duration.ofSeconds(10), () -> false
                )
        );
        assertThat(inspection.status()).isEqualTo(RemoteInspectionStatus.COMPLETE_MATCH);
        assertThat(inspection.listRequestCount()).isEqualTo(1);
        assertThat(inspection.getRequestCount()).isEqualTo(2);
    }

    private static ContentHash sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        return ContentHash.of(HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT));
    }
}
