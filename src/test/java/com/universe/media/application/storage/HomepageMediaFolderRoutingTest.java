package com.universe.media.application.storage;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import com.cloudinary.Url;
import com.universe.media.application.ports.storage.StoredBinaryObject;
import com.universe.media.domain.ImageVariantSpec;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.infrastructure.storage.cloudinary.CloudinaryStorageAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression suite for the Homepage Media Folder Organization Addendum:
 * verifies dedicated {@code kiemlai/homepage/} Cloudinary routing,
 * Dynamic/Fixed folder compatibility, preservation of all other module folders,
 * untrusted tag isolation, and legacy {@code kiemlai/images/} compatibility.
 */
class HomepageMediaFolderRoutingTest {

    private final MediaStorageRoutingService routingService = new MediaStorageRoutingService(
            "b2-bucket", "r2-bucket", "r2-movie-bucket", false, "kiemlai-screen", true
    );

    @Test
    @DisplayName("FOLDER-1: Homepage IMAGE uploads route exclusively to kiemlai/homepage/ while preserving all other module folders")
    void routesHomepageImagesToDedicatedFolderAndPreservesAllOtherFolders() {
        UUID assetId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        // Dedicated Homepage folder (initial upload + version replacement + sub-tag)
        StorageKey initialKey = routingService.generateStorageKey(MediaType.IMAGE, "homepage", null, 1);
        StorageKey replaceKey = routingService.generateStorageKey(MediaType.IMAGE, "homepage", assetId, 2);
        StorageKey subTagKey = routingService.generateStorageKey(MediaType.IMAGE, "homepage.custom", null, 1);

        assertThat(initialKey.value()).startsWith("kiemlai/homepage/");
        assertThat(replaceKey.value()).startsWith("kiemlai/homepage/" + assetId + "_v2_");
        assertThat(subTagKey.value()).startsWith("kiemlai/homepage/");

        // Other modules MUST remain completely unchanged
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "screen.poster:kiem-lai", null, 1).value())
                .startsWith("kiemlai/screen/posters/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "screen.backdrop:kiem-lai", null, 1).value())
                .startsWith("kiemlai/screen/backdrops/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "wiki.article.cover", null, 1).value())
                .startsWith("kiemlai/wiki/covers/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "wiki.inline", null, 1).value())
                .startsWith("kiemlai/wiki/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "novel.cover", null, 1).value())
                .startsWith("kiemlai/novel/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "identity.avatar", null, 1).value())
                .startsWith("kiemlai/avatars/");

        // Generic / untrusted / path-traversal-like tags MUST NOT target kiemlai/homepage
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, null, null, 1).value())
                .startsWith("kiemlai/images/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "generic", null, 1).value())
                .startsWith("kiemlai/images/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "../homepage", null, 1).value())
                .startsWith("kiemlai/images/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "other/homepage", null, 1).value())
                .startsWith("kiemlai/images/");
        assertThat(routingService.generateStorageKey(MediaType.IMAGE, "homepage_evil", null, 1).value())
                .startsWith("kiemlai/images/");
    }

    @Test
    @DisplayName("FOLDER-2: CloudinaryStorageAdapter sets both public_id and asset_folder=kiemlai/homepage for Dynamic & Fixed Folder parity")
    @SuppressWarnings("unchecked")
    void cloudinaryAdapterSetsBothPublicIdAndAssetFolderForHomepageImages() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);

        StorageKey key = StorageKey.of("kiemlai/homepage/abc12345");
        when(uploader.upload(any(File.class), anyMap())).thenReturn(Map.of(
                "public_id", "kiemlai/homepage/abc12345",
                "secure_url", "https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/abc12345.webp"
        ));

        CloudinaryStorageAdapter adapter = new CloudinaryStorageAdapter(cloudinary);
        byte[] bytes = new byte[]{1, 2, 3, 4};
        StoredBinaryObject stored = adapter.store(
                key, new ByteArrayInputStream(bytes), bytes.length, MimeType.of("image/webp")
        );

        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(uploader).upload(any(File.class), paramsCaptor.capture());

        Map<String, Object> sent = paramsCaptor.getValue();
        assertThat(sent.get("public_id")).isEqualTo("kiemlai/homepage/abc12345");
        assertThat(sent.get("asset_folder")).isEqualTo("kiemlai/homepage");
        assertThat(sent.get("overwrite")).isEqualTo(false);
        assertThat(sent.get("resource_type")).isEqualTo("image");
        assertThat(stored.location().key().value()).isEqualTo("kiemlai/homepage/abc12345");
    }

    @Test
    @DisplayName("FOLDER-3: Legacy Homepage assets stored under kiemlai/images/ remain compatible for variant URL generation and deletion")
    void legacyImagesFolderAssetsRemainFullyCompatibleForVariantsAndDeletion() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        Url urlBuilder = mock(Url.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(cloudinary.url()).thenReturn(urlBuilder);
        when(urlBuilder.transformation(any())).thenReturn(urlBuilder);
        when(urlBuilder.secure(true)).thenReturn(urlBuilder);
        when(urlBuilder.generate("kiemlai/images/legacy-hero-1"))
                .thenReturn("https://res.cloudinary.com/demo/image/upload/c_scale,w_600/kiemlai/images/legacy-hero-1");
        when(uploader.destroy(any(), anyMap())).thenReturn(Map.of("result", "ok"));

        CloudinaryStorageAdapter adapter = new CloudinaryStorageAdapter(cloudinary);
        StorageKey legacyKey = StorageKey.of("kiemlai/images/legacy-hero-1");
        StorageLocation legacyLocation = StorageLocation.of(CloudinaryStorageAdapter.PROVIDER_ID, legacyKey);

        URI variantUri = adapter.generateVariantUrl(legacyLocation, ImageVariantSpec.of(600));
        assertThat(variantUri.toString()).contains("kiemlai/images/legacy-hero-1");

        adapter.delete(legacyKey);
        verify(uploader).destroy(org.mockito.ArgumentMatchers.eq("kiemlai/images/legacy-hero-1"), anyMap());
    }
}
