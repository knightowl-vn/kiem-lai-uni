package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-OFFLINE-MASTER01 (CP04): Dual-Destination R2 Storage Contract Tests")
class HlsDualDestinationStorageAdapterTest {

    private static final String PUBLIC_BUCKET = "kiemlai-public-hls-test";
    private static final String PRIVATE_BUCKET = "kiemlai-private-hls-test";
    private static final String ENDPOINT = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");

    @Test
    @DisplayName("Dormant by default; rejects identical public/private buckets and r2.dev CDN domain")
    void shouldEnforceDormancyDistinctBucketsAndValidCdnDomain() {
        new ApplicationContextRunner()
                .withUserConfiguration(HybridR2HlsStorageProperties.class, R2HlsDualDestinationStorageAdapter.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(HybridR2HlsStorageProperties.class);
                    assertThat(ctx).doesNotHaveBean(R2HlsDualDestinationStorageAdapter.class);
                });

        R2HlsStorageProperties pubProps = baseProps(PUBLIC_BUCKET);
        R2HlsStorageProperties sameBucketPriv = baseProps(PUBLIC_BUCKET);
        assertThatThrownBy(() -> new HybridR2HlsStorageProperties(true, pubProps, sameBucketPriv, "https://cdn.kiemlai.example", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct isolated R2 buckets");

        R2HlsStorageProperties privProps = baseProps(PRIVATE_BUCKET);
        assertThatThrownBy(() -> new HybridR2HlsStorageProperties(true, pubProps, privProps, "https://pub-123.r2.dev", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("r2.dev");

        assertThatThrownBy(() -> new HybridR2HlsStorageProperties(true, pubProps, privProps, null, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publicCdnBaseUrl");
    }

    @Test
    @DisplayName("Uploads PUBLIC VIDEO_ONLY and PRIVATE AUDIO_ONLY to isolated buckets with If-None-Match, zero DELETEs, and safe failure isolation")
    void shouldIsolatePublicVideoAndPrivateAudioAcrossTwoBuckets() {
        HybridR2HlsStorageProperties hybridProps = new HybridR2HlsStorageProperties(
                true, baseProps(PUBLIC_BUCKET), baseProps(PRIVATE_BUCKET), "https://cdn-media.kiemlai.example/", false
        );
        InMemoryS3Store publicS3 = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store privateS3 = new InMemoryS3Store(PRIVATE_BUCKET);

        try (R2HlsDualDestinationStorageAdapter adapter =
                     new R2HlsDualDestinationStorageAdapter(hybridProps, publicS3.client, privateS3.client)) {
            assertThat(adapter.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS)).isEqualTo(PUBLIC_BUCKET);
            assertThat(adapter.configuredBucketFor(HlsStorageDestination.PRIVATE_HLS)).isEqualTo(PRIVATE_BUCKET);
            assertThat(adapter.resolvePublicCdnBaseUrl()).contains("https://cdn-media.kiemlai.example");

            // 1. Upload shared VIDEO_ONLY to PUBLIC_HLS with transient PUT retry recovery
            publicS3.failPutTransientOnce.set(true);
            TypedPackageFixture videoFixture = createVideoOnlyFixture();
            HlsTypedPackageVerification videoReceipt = adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, videoFixture.manifest, videoFixture.source)
            );
            assertThat(videoReceipt.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
            assertThat(videoReceipt.packageMode()).isEqualTo(HlsPackageMode.VIDEO_ONLY);
            assertThat(videoReceipt.verifiedObjectCount()).isEqualTo(4);
            assertThat(publicS3.stored).hasSize(4);
            assertThat(privateS3.stored).isEmpty();
            assertThat(publicS3.lastPut.ifNoneMatch()).isEqualTo("*");

            // 2. Upload dubbed AUDIO_ONLY to PRIVATE_HLS
            TypedPackageFixture dubFixture = createAudioOnlyFixture(HlsStorageDestination.PRIVATE_HLS);
            HlsTypedPackageVerification dubReceipt = adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, dubFixture.manifest, dubFixture.source)
            );
            assertThat(dubReceipt.destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
            assertThat(dubReceipt.packageMode()).isEqualTo(HlsPackageMode.AUDIO_ONLY);
            assertThat(dubReceipt.verifiedObjectCount()).isEqualTo(3);
            assertThat(privateS3.stored).hasSize(3);
            assertThat(publicS3.stored).hasSize(4);

            // 3. Wrong-bucket rejection & destination mismatch fail closed
            assertThatThrownBy(() -> new HlsTypedPackageUploadCommand(
                    HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, videoFixture.manifest, videoFixture.source
            )).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PUBLIC_BUCKET, dubFixture.manifest, dubFixture.source)
            )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mismatch");

            // 4. Re-uploading identical immutable objects reconciles HTTP 412 idempotently; altering payload rejects 412 mismatch
            adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, dubFixture.manifest, dubFixture.source)
            );
            StorageKey segKey = dubFixture.manifest.stage1BinaryArtifacts().get(1).objectKey();
            privateS3.stored.put(segKey.value(), "TAMPERED-SEGMENT-BYTES".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, dubFixture.manifest, dubFixture.source)
            )).isInstanceOf(StorageObjectAlreadyExistsException.class);
            // Tamper fails remote verification
            assertThatThrownBy(() -> adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, dubFixture.manifest, true)
            )).isInstanceOf(StorageException.class);

            // Public video remains intact after private audio failures
            assertThat(adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, videoFixture.manifest, true)
            ).verifiedObjectCount()).isEqualTo(4);

            // 5. Missing private object & non-destructive typed copy test
            StorageKey copiedPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.AUDIO_ONLY, videoFixture.manifest.identity().assetId(), 1, UUID.randomUUID()
            );
            privateS3.stored.remove(segKey.value());
            assertThatThrownBy(() -> adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, dubFixture.manifest, false)
            )).isInstanceOf(StorageException.class);

            // Re-upload clean second private audio and non-destructively copy to PUBLIC_HLS with matching identity
            UUID cleanAssetId = UUID.randomUUID();
            TypedPackageFixture cleanPriv = createAudioOnlyFixture(HlsStorageDestination.PRIVATE_HLS, cleanAssetId);
            StorageKey matchingCopiedPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.AUDIO_ONLY, cleanAssetId, 1, UUID.randomUUID()
            );
            adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, cleanPriv.manifest, cleanPriv.source)
            );
            HlsTypedPackageVerification copiedReceipt = adapter.copyTypedPackageNonDestructively(
                    cleanPriv.manifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    matchingCopiedPrefix
            );
            assertThat(copiedReceipt.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
            assertThat(copiedReceipt.verifiedObjectCount()).isEqualTo(3);
            assertThat(publicS3.stored.keySet()).anyMatch(k -> k.startsWith(matchingCopiedPrefix.value()));
            assertThat(publicS3.deleteCalls.get()).isZero();
            assertThat(privateS3.deleteCalls.get()).isZero();

            // 6. Lease-heartbeat loss mid-copy aborts cleanly BEFORE final verification and without DELETE
            StorageKey abortedPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.AUDIO_ONLY, cleanAssetId, 1, UUID.randomUUID()
            );
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> adapter.copyTypedPackageNonDestructively(
                    cleanPriv.manifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    abortedPrefix,
                    () -> checks.incrementAndGet() < 3
            )).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("lease");
            assertThat(publicS3.stored.keySet()).noneMatch(k -> k.startsWith(abortedPrefix.value()) && k.endsWith("playlist.m3u8"));
            assertThat(publicS3.deleteCalls.get()).isZero();
            assertThat(privateS3.deleteCalls.get()).isZero();
        }
    }

    @Test
    @DisplayName("Section 5 Copy Integrity: rejects corrupted bytes, extra keys, truncated reads, retry exhaustion, and 412 mismatches with zero DELETEs")
    void shouldEnforceManifestIntegrityAndStreamingFailuresOnCrossBucketCopy() {
        HybridR2HlsStorageProperties hybridProps = new HybridR2HlsStorageProperties(
                true, baseProps(PUBLIC_BUCKET), baseProps(PRIVATE_BUCKET), "https://cdn-media.kiemlai.example/", false
        );

        UUID assetId = UUID.randomUUID();
        TypedPackageFixture srcFixture = createAudioOnlyFixture(HlsStorageDestination.PUBLIC_HLS, assetId);
        StorageKey srcPrefix = srcFixture.manifest.identity().basePrefix();
        StorageKey targetPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, assetId, 1, UUID.randomUUID()
        );
        StorageKey segSrcKey = srcFixture.manifest.stage1BinaryArtifacts().get(1).objectKey();

        // Case A: Unexpected valid-named extra segment key under source prefix is rejected before copy completes
        InMemoryS3Store pubA = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store privA = new InMemoryS3Store(PRIVATE_BUCKET);
        try (R2HlsDualDestinationStorageAdapter a = new R2HlsDualDestinationStorageAdapter(hybridProps, pubA.client, privA.client)) {
            a.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, srcFixture.manifest, srcFixture.source));
            pubA.stored.put(srcPrefix.value() + "seg_00999.m4s", "EXTRA".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> a.copyTypedPackageNonDestructively(srcFixture.manifest, HlsStorageDestination.PRIVATE_HLS, targetPrefix))
                    .isInstanceOf(StorageException.class);
            assertThat(privA.stored).isEmpty();
            assertThat(pubA.deleteCalls.get()).isZero();
        }

        // Case B: Corrupted source bytes on S3 fail SHA-256 verification before copy
        InMemoryS3Store pubB = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store privB = new InMemoryS3Store(PRIVATE_BUCKET);
        try (R2HlsDualDestinationStorageAdapter b = new R2HlsDualDestinationStorageAdapter(hybridProps, pubB.client, privB.client)) {
            b.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, srcFixture.manifest, srcFixture.source));
            pubB.stored.put(segSrcKey.value(), "XXXXX".getBytes(StandardCharsets.UTF_8)); // same 5 bytes, corrupt SHA-256!
            assertThatThrownBy(() -> b.copyTypedPackageNonDestructively(srcFixture.manifest, HlsStorageDestination.PRIVATE_HLS, targetPrefix))
                    .isInstanceOf(StorageException.class);
            assertThat(privB.stored).isEmpty();
        }

        // Case C: Truncated stream read (short read) aborts verification AND streaming copy cleanly
        InMemoryS3Store pubC = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store privC = new InMemoryS3Store(PRIVATE_BUCKET);
        try (R2HlsDualDestinationStorageAdapter c = new R2HlsDualDestinationStorageAdapter(hybridProps, pubC.client, privC.client)) {
            c.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, srcFixture.manifest, srcFixture.source));
            // Trigger truncation strictly when segSrcKey itself is fetched
            pubC.truncateKeyBodyOnNextGet.set(segSrcKey.value());
            assertThatThrownBy(() -> c.copyTypedPackageNonDestructively(srcFixture.manifest, HlsStorageDestination.PRIVATE_HLS, targetPrefix))
                    .isInstanceOf(StorageException.class);
            // Also verify persistent truncated reads during streaming copy exhaust retries cleanly with StorageException
            StorageKey targetSegKey = HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, targetPrefix, "seg_00000.m4s");
            HlsTypedArtifactDescriptor targetSegDesc = new HlsTypedArtifactDescriptor(
                    HlsPackageMode.AUDIO_ONLY, "seg_00000.m4s", targetSegKey, 5L,
                    srcFixture.manifest.stage1BinaryArtifacts().get(1).sha256(),
                    srcFixture.manifest.stage1BinaryArtifacts().get(1).artifactType(),
                    srcFixture.manifest.stage1BinaryArtifacts().get(1).contentType(),
                    srcFixture.manifest.stage1BinaryArtifacts().get(1).uploadStage()
            );
            pubC.persistentTruncateKey.set(segSrcKey.value());
            R2HlsPackageStorageAdapter pubDirect = new R2HlsPackageStorageAdapter(baseProps(PUBLIC_BUCKET), pubC.client);
            R2HlsPackageStorageAdapter privDirect = new R2HlsPackageStorageAdapter(baseProps(PRIVATE_BUCKET), privC.client);
            assertThatThrownBy(() -> privDirect.copyArtifactFromAdapterStreaming(pubDirect, segSrcKey, targetSegDesc))
                    .isInstanceOf(StorageException.class);
        }

        // Case D: Retry exhaustion on persistent PutObject failure aborts copy cleanly
        InMemoryS3Store pubD = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store privD = new InMemoryS3Store(PRIVATE_BUCKET);
        try (R2HlsDualDestinationStorageAdapter d = new R2HlsDualDestinationStorageAdapter(hybridProps, pubD.client, privD.client)) {
            d.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, srcFixture.manifest, srcFixture.source));
            privD.alwaysFailPut.set(true);
            assertThatThrownBy(() -> d.copyTypedPackageNonDestructively(srcFixture.manifest, HlsStorageDestination.PRIVATE_HLS, targetPrefix))
                    .isInstanceOf(StorageException.class);
            assertThat(privD.deleteCalls.get()).isZero();
        }
    }

    @Test
    @DisplayName("HB-01 Remote Cancellation: aborts during source verification, streaming copy, and post-verification late completion with zero DELETEs")
    void shouldObserveCancellationAcrossSourceVerifyStreamingCopyAndPostVerify() {
        HybridR2HlsStorageProperties hybridProps = new HybridR2HlsStorageProperties(
                true, baseProps(PUBLIC_BUCKET), baseProps(PRIVATE_BUCKET), "https://cdn-media.kiemlai.example/", false
        );
        UUID assetId = UUID.randomUUID();
        TypedPackageFixture srcFixture = createAudioOnlyFixture(HlsStorageDestination.PRIVATE_HLS, assetId);
        InMemoryS3Store pub = new InMemoryS3Store(PUBLIC_BUCKET);
        InMemoryS3Store priv = new InMemoryS3Store(PRIVATE_BUCKET);

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(hybridProps, pub.client, priv.client)) {
            adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, srcFixture.manifest, srcFixture.source)
            );

            // 1. Cancellation fires during source verification GET -> aborts before copying any artifact to PUBLIC_HLS
            AtomicInteger srcChecks = new AtomicInteger(0);
            StorageKey target1 = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, assetId, 1, UUID.randomUUID());
            assertThatThrownBy(() -> adapter.copyTypedPackageNonDestructively(
                    srcFixture.manifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    target1,
                    () -> srcChecks.incrementAndGet() <= 2
            )).isInstanceOf(IllegalStateException.class);
            assertThat(pub.stored).isEmpty();
            assertThat(pub.deleteCalls.get()).isZero();
            assertThat(priv.deleteCalls.get()).isZero();

            // 2. Cancellation fires strictly AFTER final destination verification finishes (late completion rejection!)
            AtomicBoolean alive = new AtomicBoolean(true);
            StorageKey target2 = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, assetId, 1, UUID.randomUUID());
            AtomicInteger totalCalls = new AtomicInteger(0);
            // Count how many keepAlive checks a full healthy copy makes on this 3-artifact package, then cancel on the very last check
            StorageKey probeTarget = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, assetId, 1, UUID.randomUUID());
            adapter.copyTypedPackageNonDestructively(
                    srcFixture.manifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    probeTarget,
                    () -> {
                        totalCalls.incrementAndGet();
                        return true;
                    }
            );
            int finalCheckIndex = totalCalls.get();
            assertThat(finalCheckIndex).isGreaterThan(5);

            AtomicInteger lateCalls = new AtomicInteger(0);
            assertThatThrownBy(() -> adapter.copyTypedPackageNonDestructively(
                    srcFixture.manifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    target2,
                    () -> {
                        if (lateCalls.incrementAndGet() >= finalCheckIndex) {
                            alive.set(false);
                            return false;
                        }
                        return alive.get();
                    }
            )).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("after remote destination verification");
            assertThat(pub.deleteCalls.get()).isZero();
            assertThat(priv.deleteCalls.get()).isZero();
        }
    }

    private static R2HlsStorageProperties baseProps(String bucket) {
        return new R2HlsStorageProperties(
                bucket, ENDPOINT, "ak-test", "sk-test", "auto",
                2, 5, 15, 30, 2, 64L * 1024L, 100, 30, 100, 100, false
        );
    }

    private record TypedPackageFixture(HlsTypedPackageManifest manifest, HlsArtifactStreamSource source) {
    }

    private static TypedPackageFixture createVideoOnlyFixture() {
        UUID assetId = UUID.randomUUID();
        UUID pkgId = UUID.randomUUID();
        HlsTypedPackageIdentity id = HlsTypedPackageIdentity.ofVideoOnly(assetId, 1, pkgId, R2_HLS, HlsStorageDestination.PUBLIC_HLS);
        Map<StorageKey, byte[]> payloads = new ConcurrentHashMap<>();
        List<HlsTypedArtifactDescriptor> descriptors = List.of(
                desc(id, "video/720p/init.mp4", HlsArtifactType.INIT_SEGMENT, "video/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "INIT".getBytes(StandardCharsets.UTF_8), payloads),
                desc(id, "video/720p/seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT, "video/iso.segment", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "SEG0".getBytes(StandardCharsets.UTF_8), payloads),
                desc(id, "video/720p/playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, "#EXTM3U\n".getBytes(StandardCharsets.UTF_8), payloads),
                desc(id, "master.m3u8", HlsArtifactType.MASTER_MANIFEST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_3_MASTER_MANIFEST, "#EXTM3U\n".getBytes(StandardCharsets.UTF_8), payloads)
        );
        return new TypedPackageFixture(
                new HlsTypedPackageManifest(id, descriptors, "{\"video\":[{\"label\":\"720p\"}],\"audio\":null}"),
                new MapStreamSource(payloads)
        );
    }

    private static TypedPackageFixture createAudioOnlyFixture(HlsStorageDestination dest) {
        return createAudioOnlyFixture(dest, UUID.randomUUID());
    }

    private static TypedPackageFixture createAudioOnlyFixture(HlsStorageDestination dest, UUID assetId) {
        UUID pkgId = UUID.randomUUID();
        HlsTypedPackageIdentity id = HlsTypedPackageIdentity.ofAudioOnly(assetId, 1, pkgId, R2_HLS, dest);
        Map<StorageKey, byte[]> payloads = new ConcurrentHashMap<>();
        List<HlsTypedArtifactDescriptor> descriptors = List.of(
                desc(id, "init.mp4", HlsArtifactType.INIT_SEGMENT, "audio/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "AINIT".getBytes(StandardCharsets.UTF_8), payloads),
                desc(id, "seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT, "audio/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, "ASEG0".getBytes(StandardCharsets.UTF_8), payloads),
                desc(id, "playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, "#EXTM3U\n".getBytes(StandardCharsets.UTF_8), payloads)
        );
        return new TypedPackageFixture(
                new HlsTypedPackageManifest(id, descriptors, "{\"mode\":\"AUDIO_ONLY\"}"),
                new MapStreamSource(payloads)
        );
    }

    private static HlsTypedArtifactDescriptor desc(
            HlsTypedPackageIdentity id,
            String rel,
            HlsArtifactType type,
            String mime,
            HlsUploadStage stage,
            byte[] bytes,
            Map<StorageKey, byte[]> map
    ) {
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(id.packageMode(), id.basePrefix(), rel);
        map.put(key, bytes);
        return new HlsTypedArtifactDescriptor(id.packageMode(), rel, key, bytes.length, sha256(bytes), type, MimeType.of(mime), stage);
    }

    private static ContentHash sha256(byte[] b) {
        try {
            return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)).toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class MapStreamSource implements HlsArtifactStreamSource {
        private final Map<StorageKey, byte[]> map;

        private MapStreamSource(Map<StorageKey, byte[]> map) {
            this.map = map;
        }

        @Override
        public ActiveUploadScope openUploadScope() {
            return new ActiveUploadScope() {
                @Override
                public boolean isCloseRequested() {
                    return false;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public InputStream openArtifactStream(StorageKey objectKey) throws IOException {
            byte[] b = map.get(objectKey);
            if (b == null) {
                throw new IOException("Missing key: " + objectKey.value());
            }
            return new ByteArrayInputStream(b);
        }

        @Override
        public <T> T withArtifactStream(StorageKey objectKey, ArtifactStreamReader<T> reader) throws IOException {
            byte[] b = map.get(objectKey);
            if (b == null) {
                throw new IOException("Missing key: " + objectKey.value());
            }
            return reader.read(new ByteArrayInputStream(b), b.length);
        }

        @Override
        public void close() {
        }
    }

    private static final class InMemoryS3Store {
        private final Map<String, byte[]> stored = new ConcurrentHashMap<>();
        private final AtomicInteger deleteCalls = new AtomicInteger(0);
        private final AtomicBoolean failPutTransientOnce = new AtomicBoolean(false);
        private final AtomicBoolean alwaysFailPut = new AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicReference<String> truncateKeyBodyOnNextGet =
                new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicReference<String> persistentTruncateKey =
                new java.util.concurrent.atomic.AtomicReference<>();
        private volatile PutObjectRequest lastPut;
        private final S3Client client = mock(S3Client.class);

        private InMemoryS3Store(String expectedBucket) {
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket access rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                if (alwaysFailPut.get()) {
                    throw SdkClientException.create("Simulated persistent S3 PUT exhaustion");
                }
                if (failPutTransientOnce.compareAndSet(true, false)) {
                    throw SdkClientException.create("Simulated transient failure");
                }
                RequestBody body = inv.getArgument(1);
                byte[] bytes;
                try (InputStream in = body.contentStreamProvider().newStream()) {
                    bytes = in.readAllBytes();
                } catch (IOException ioEx) {
                    throw SdkClientException.create("Stream failure reading RequestBody: " + ioEx.getMessage(), ioEx);
                }
                lastPut = req;
                if ("*".equals(req.ifNoneMatch()) && stored.containsKey(req.key())) {
                    throw S3Exception.builder()
                            .statusCode(412)
                            .awsErrorDetails(AwsErrorDetails.builder().errorCode("PreconditionFailed").build())
                            .message("Precondition Failed")
                            .build();
                }
                stored.put(req.key(), bytes);
                return PutObjectResponse.builder().build();
            });

            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket GET rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                byte[] b = stored.get(req.key());
                if (b == null) {
                    throw NoSuchKeyException.builder().statusCode(404).message("NoSuchKey").build();
                }
                if (truncateKeyBodyOnNextGet.compareAndSet(req.key(), null)
                        || req.key().equals(persistentTruncateKey.get())) {
                    byte[] truncated = java.util.Arrays.copyOf(b, Math.max(1, b.length - 2));
                    return new ResponseInputStream<>(
                            GetObjectResponse.builder().contentLength((long) b.length).contentType("application/octet-stream").build(),
                            AbortableInputStream.create(new ByteArrayInputStream(truncated))
                    );
                }
                return new ResponseInputStream<>(
                        GetObjectResponse.builder().contentLength((long) b.length).contentType("application/octet-stream").build(),
                        AbortableInputStream.create(new ByteArrayInputStream(b))
                );
            });

            when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket LIST rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                List<S3Object> objs = stored.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(req.prefix()))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(objs).isTruncated(false).build();
            });

            when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(inv -> {
                deleteCalls.incrementAndGet();
                throw new AssertionError("DELETE forbidden");
            });
            when(client.deleteObjects(any(DeleteObjectsRequest.class))).thenAnswer(inv -> {
                deleteCalls.incrementAndGet();
                throw new AssertionError("DELETEs forbidden");
            });
        }
    }
}
