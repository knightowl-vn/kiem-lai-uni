package com.universe.media.infrastructure.storage.r2homepage;

import com.universe.media.application.asset.RasterContentSignatureValidator;
import com.universe.media.application.asset.RegisterMediaAssetCommand;
import com.universe.media.application.asset.RegisterMediaAssetResult;
import com.universe.media.application.asset.RegisterMediaAssetUseCase;
import com.universe.media.application.asset.UploadMediaAssetCommand;
import com.universe.media.application.asset.UploadMediaAssetUseCase;
import com.universe.media.application.asset.VideoUploadValidator;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.hls.OptInHlsPackagingEnqueueCoordinator;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.application.ports.storage.StoredBinaryObject;
import com.universe.media.application.storage.MediaStorageRoutingService;
import com.universe.media.application.video.ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2B V1 & V5 regression suite:
 * verifies dormant-by-default {@code r2-homepage} configuration validation, namespace confinement,
 * trusted routing boundary, MS08 HLS auto-enqueue exclusion, and authoritative Custom Domain delivery resolution.
 */
class R2HomepageVideoStorageAndRoutingTest {

    private static final String APPROVED_BASE_URL = "https://home-media.kiemlaiuni.com";
    private static final String VALID_ENDPOINT = "https://account123.r2.cloudflarestorage.com";

    @Test
    @DisplayName("V1-1: R2HomepageVideoStorageProperties fails closed on missing/invalid/r2.dev config and masks secrets")
    void propertiesFailClosedOnInvalidConfigAndMaskSecrets() {
        R2HomepageVideoStorageProperties valid = new R2HomepageVideoStorageProperties(
                "kiemlai-screen", VALID_ENDPOINT, "AKIA_SECRET_KEY_ID", "SUPER_SECRET_VALUE", "auto",
                APPROVED_BASE_URL + "/"
        );
        assertThat(valid.bucket()).isEqualTo("kiemlai-screen");
        assertThat(valid.publicBaseUrl()).isEqualTo(APPROVED_BASE_URL);
        assertThat(valid.toString()).doesNotContain("AKIA_SECRET_KEY_ID").doesNotContain("SUPER_SECRET_VALUE");

        assertThatThrownBy(() -> new R2HomepageVideoStorageProperties(
                "kiemlai-screen", VALID_ENDPOINT, "ak", "sk", "auto", "https://pub-12345.r2.dev"
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("r2.dev");

        assertThatThrownBy(() -> new R2HomepageVideoStorageProperties(
                "kiemlai-screen", "http://insecure.example.com", "ak", "sk", "auto", APPROVED_BASE_URL
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("HTTPS");

        assertThatThrownBy(() -> new R2HomepageVideoStorageProperties(
                "", VALID_ENDPOINT, "ak", "sk", "auto", APPROVED_BASE_URL
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("V1-2: Routing isolates Homepage decorative VIDEO, blocks generic tag bypass, preserves IMAGE/Screen/B2, and fails closed when disabled")
    void routingEnforcesTrustedConsumerBoundaryAndPreservesExistingProviders() {
        MediaStorageRoutingService disabled = new MediaStorageRoutingService(
                "b2-bucket", "r2-audio", "r2-movie-bucket", true, "kiemlai-screen", false
        );
        assertThatThrownBy(() -> disabled.resolveWriteProvider(
                MediaType.VIDEO, MediaStorageRoutingService.HOMEPAGE_DECORATIVE_CONSUMER, MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG
        )).isInstanceOf(StorageException.class).hasMessageContaining("disabled");

        MediaStorageRoutingService enabled = new MediaStorageRoutingService(
                "b2-bucket", "r2-audio", "r2-movie-bucket", true, "kiemlai-screen", true
        );
        // Trusted Homepage decorative upload routes to r2-homepage under homepage/videos/
        assertThat(enabled.resolveWriteProvider(
                MediaType.VIDEO, MediaStorageRoutingService.HOMEPAGE_DECORATIVE_CONSUMER, MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG
        )).isEqualTo(MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER);
        StorageKey key = enabled.generateStorageKey(MediaType.VIDEO, MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG, null, 1);
        assertThat(key.value()).startsWith("homepage/videos/");

        // Generic upload caller passing arbitrary clientTag="homepage.video" CANNOT bypass ordinary VIDEO routing
        assertThat(enabled.resolveWriteProvider(MediaType.VIDEO, null, MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG))
                .isEqualTo(MediaStorageRoutingService.B2_PROVIDER);
        assertThat(enabled.resolveWriteProvider(MediaType.VIDEO, "untrusted-caller", MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG))
                .isEqualTo(MediaStorageRoutingService.B2_PROVIDER);

        // Existing IMAGE, Screen r2-movie, and ordinary VIDEO routing remain completely unchanged
        assertThat(enabled.resolveWriteProvider(MediaType.IMAGE, "homepage")).isEqualTo(MediaStorageRoutingService.CLOUDINARY_PROVIDER);
        assertThat(enabled.resolveWriteProvider(MediaType.VIDEO, "screen", "screen-video"))
                .isEqualTo(MediaStorageRoutingService.R2_MOVIE_PROVIDER);
        assertThat(enabled.resolveWriteProvider(MediaType.VIDEO, null, "generic-video"))
                .isEqualTo(MediaStorageRoutingService.B2_PROVIDER);
    }

    @Test
    @DisplayName("V1-3: R2HomepageVideoStorageAdapter confines all operations to homepage/videos/ and writes immutable cache metadata")
    void adapterConfinesNamespaceAndWritesImmutableHeaders() {
        S3Client s3 = mock(S3Client.class);
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenReturn(PutObjectResponse.builder().build());

        R2HomepageVideoStorageAdapter adapter = new R2HomepageVideoStorageAdapter("kiemlai-screen", APPROVED_BASE_URL, s3);
        byte[] payload = "mp4-bytes".getBytes(StandardCharsets.UTF_8);

        // Out-of-namespace keys rejected across store, open, and delete
        assertThatThrownBy(() -> adapter.store(StorageKey.of("objects/screen/ep1.mp4"), new ByteArrayInputStream(payload), payload.length, MimeType.of("video/mp4")))
                .isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> adapter.open(StorageKey.of("homepage/videos/../escape.mp4")))
                .isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> adapter.delete(StorageKey.of("other/key.mp4")))
                .isInstanceOf(StorageException.class);

        // In-namespace store sets If-None-Match=*, Content-Type=video/mp4, immutable Cache-Control, and returns approved Custom Domain URL
        StorageKey validKey = StorageKey.of("homepage/videos/" + UUID.randomUUID());
        StoredBinaryObject stored = adapter.store(validKey, new ByteArrayInputStream(payload), payload.length, MimeType.of("video/mp4"));
        assertThat(stored.location().providerId()).isEqualTo(R2HomepageVideoStorageAdapter.PROVIDER_ID);
        assertThat(stored.publicUrl()).isEqualTo(APPROVED_BASE_URL + "/" + validKey.value());

        ArgumentCaptor<PutObjectRequest> putCap = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3).putObject(putCap.capture(), any(RequestBody.class));
        assertThat(putCap.getValue().bucket()).isEqualTo("kiemlai-screen");
        assertThat(putCap.getValue().ifNoneMatch()).isEqualTo("*");
        assertThat(putCap.getValue().contentType()).isEqualTo("video/mp4");
        assertThat(putCap.getValue().cacheControl()).isEqualTo(R2HomepageVideoStorageAdapter.IMMUTABLE_CACHE_CONTROL);

        adapter.delete(validKey);
        verify(s3).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    @DisplayName("V1-4: Homepage decorative VIDEO never enqueues MS08 HLS packaging, while eligible Screen VIDEO still enqueues")
    void homepageVideoSkipsHlsAutoEnqueueWhileScreenVideoStillEnqueues() {
        MediaStorageRoutingService routing = new MediaStorageRoutingService(
                "b2-bucket", "r2-audio", "r2-movie-bucket", true, "kiemlai-screen", true
        );
        StorageProviderResolverPort resolver = mock(StorageProviderResolverPort.class);
        BinaryStoragePort r2HomepagePort = mock(BinaryStoragePort.class);
        BinaryStoragePort r2MoviePort = mock(BinaryStoragePort.class);
        RegisterMediaAssetUseCase registerUseCase = mock(RegisterMediaAssetUseCase.class);
        OptInHlsPackagingEnqueueCoordinator hlsCoordinator = mock(OptInHlsPackagingEnqueueCoordinator.class);

        when(resolver.resolve(MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER)).thenReturn(r2HomepagePort);
        when(resolver.resolve(MediaStorageRoutingService.R2_MOVIE_PROVIDER)).thenReturn(r2MoviePort);

        when(r2HomepagePort.store(any(), any(), any(Long.class), any())).thenAnswer(inv -> {
            StorageKey k = inv.getArgument(0);
            ((java.io.InputStream) inv.getArgument(1)).readAllBytes();
            return new StoredBinaryObject(StorageLocation.of(MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER, k), APPROVED_BASE_URL + "/" + k.value());
        });
        when(r2MoviePort.store(any(), any(), any(Long.class), any())).thenAnswer(inv -> {
            StorageKey k = inv.getArgument(0);
            ((java.io.InputStream) inv.getArgument(1)).readAllBytes();
            return new StoredBinaryObject(StorageLocation.of(MediaStorageRoutingService.R2_MOVIE_PROVIDER, k), null);
        });

        UUID homeAssetId = UUID.randomUUID();
        UUID homeVerId = UUID.randomUUID();
        UUID screenAssetId = UUID.randomUUID();
        UUID screenVerId = UUID.randomUUID();

        when(registerUseCase.execute(any(RegisterMediaAssetCommand.class))).thenAnswer(inv -> {
            RegisterMediaAssetCommand cmd = inv.getArgument(0);
            boolean isHome = MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG.equals(cmd.clientTag());
            return new RegisterMediaAssetResult(
                    isHome ? homeAssetId : screenAssetId,
                    isHome ? homeVerId : screenVerId,
                    1,
                    MediaType.VIDEO,
                    cmd.visibility(),
                    MediaAssetStatus.ACTIVE,
                    Instant.now()
            );
        });

        UploadMediaAssetUseCase useCase = new UploadMediaAssetUseCase(
                routing, resolver, registerUseCase, new RasterContentSignatureValidator(),
                new VideoUploadValidator(), null, null, hlsCoordinator
        );

        byte[] data = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0};

        // 1. Homepage decorative video -> zero HLS enqueue
        useCase.execute(new UploadMediaAssetCommand(
                new ByteArrayInputStream(data), data.length, "video/mp4", MediaType.VIDEO, MediaVisibility.PUBLIC,
                "hero-loop.mp4", MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG, MediaStorageRoutingService.HOMEPAGE_DECORATIVE_CONSUMER
        ));
        verify(hlsCoordinator, never()).enqueueVideoVersionIfEnabledSafely(any(), anyInt(), any());

        // 2. Screen video -> HLS enqueue still invoked cleanly
        useCase.execute(new UploadMediaAssetCommand(
                new ByteArrayInputStream(data), data.length, "video/mp4", MediaType.VIDEO, MediaVisibility.PRIVATE,
                "ep01.mp4", "screen-video", "screen"
        ));
        verify(hlsCoordinator).enqueueVideoVersionIfEnabledSafely(screenAssetId, 1, screenVerId);
    }

    @Test
    @DisplayName("V5-1: ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase allows only exact pinned r2-homepage Custom Domain URLs")
    void decorativeVideoResolverEnforcesOriginNamespaceProviderAndPinnedVersion() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-16T10:00:00Z");
        String validKey = "homepage/videos/" + UUID.randomUUID();
        String validUrl = APPROVED_BASE_URL + "/" + validKey;
        String validHash = "a".repeat(64);

        MediaAsset validAsset = MediaAsset.registerInitial(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaStorageRoutingService.HOMEPAGE_VIDEO_TAG, now
        );
        MediaAssetVersion validVersion = MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER, StorageKey.of(validKey)),
                validUrl, ContentHash.of(validHash), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), 1_000_000L, "hero.mp4", now
        );

        when(assetRepo.findById(assetId)).thenReturn(Optional.of(validAsset));
        when(versionRepo.findById(versionId)).thenReturn(Optional.of(validVersion));

        // 1. Enabled with approved Custom Domain -> resolves exact URL
        ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase enabledUseCase =
                new ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase(assetRepo, versionRepo, APPROVED_BASE_URL);
        assertThat(enabledUseCase.executeForVersion(assetId, versionId)).contains(validUrl);

        // 2. Disabled provider (null base URL) -> fails closed
        ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase disabledUseCase =
                new ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase(assetRepo, versionRepo, (String) null);
        assertThat(disabledUseCase.executeForVersion(assetId, versionId)).isEmpty();

        // 3. r2.dev base URL -> fails closed
        ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase r2DevUseCase =
                new ResolveMediaPublicDecorativeVideoDeliveryUrlUseCase(assetRepo, versionRepo, "https://pub-abc.r2.dev");
        assertThat(r2DevUseCase.executeForVersion(assetId, versionId)).isEmpty();

        // 4. Tampered publicUrl (different host) -> fails closed
        MediaAssetVersion tamperedUrl = MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(MediaStorageRoutingService.R2_HOMEPAGE_PROVIDER, StorageKey.of(validKey)),
                "https://evil.example.com/" + validKey, ContentHash.of(validHash), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), 1_000_000L, "hero.mp4", now
        );
        when(versionRepo.findById(versionId)).thenReturn(Optional.of(tamperedUrl));
        assertThat(enabledUseCase.executeForVersion(assetId, versionId)).isEmpty();

        // 5. Private Screen/B2 video provider -> fails closed
        MediaAssetVersion b2Version = MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(MediaStorageRoutingService.B2_PROVIDER, StorageKey.of(validKey)),
                validUrl, ContentHash.of(validHash), ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"), 1_000_000L, "hero.mp4", now
        );
        when(versionRepo.findById(versionId)).thenReturn(Optional.of(b2Version));
        assertThat(enabledUseCase.executeForVersion(assetId, versionId)).isEmpty();
    }
}
