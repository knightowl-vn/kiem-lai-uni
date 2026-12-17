package com.universe.homepage.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort.ExtractedPoster;
import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.application.usecase.GenerateHomepageVideoPosterUseCase;
import com.universe.homepage.application.usecase.PrepareAndUploadHomepageVideoUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.infrastructure.media.HomepageMediaGatewayAdapter;
import com.universe.homepage.infrastructure.persistence.HomepagePayloadJsonCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2C-CLOSE05-MASTER regression suite for automatic & explicit video poster generation,
 * deterministic Cloudinary reuse, fast-path & prepared upload inline extraction, partial-failure
 * video preservation, provenance persistence without DB migrations, and publish readiness.
 */
@ExtendWith(MockitoExtension.class)
class GenerateHomepageVideoPosterUseCaseTest {

    private static final byte[] MP4_BYTES = new byte[]{
            0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0, 'm', 'p', '4', '1'
    };
    private static final byte[] FAKE_JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};

    @TempDir
    Path tempDir;

    @Mock
    private HomepageMediaGatewayPort mediaGateway;
    @Mock
    private HomepageVideoProbePort videoProbePort;
    @Mock
    private HomepageVideoPosterPort videoPosterPort;
    @Mock
    private HomepageVideoPreparePort videoPreparePort;

    private static HomepageMediaAssetInfo imageAsset(UUID assetId, UUID versionId, String filename) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                filename, "image/jpeg", 42_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/" + filename,
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/" + filename,
                false
        );
    }

    private static HomepageMediaAssetInfo videoAsset(UUID assetId, UUID versionId, String filename) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                filename, "video/mp4", 1_400_000L,
                "https://home-media.kiemlaiuni.com/homepage/videos/" + versionId,
                null,
                false
        );
    }

    @Test
    @DisplayName("CLOSE05-UC-1: Video-only fast-path upload extracts poster from local validated video bytes, routes to Cloudinary homepage tag, and returns AUTO_VIDEO_FRAME provenance")
    void fastPathVideoUploadGeneratesAutoPosterInline() {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID posterVer = UUID.randomUUID();

        when(videoProbePort.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 1280, 720, 6.0d, 1_800_000L
        ));
        when(mediaGateway.uploadHomepageVideo(any(), anyLong(), anyString(), anyString()))
                .thenReturn(videoAsset(videoId, videoVer, "hero-loop.mp4"));
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto")).thenReturn(List.of());
        when(videoPosterPort.extractPoster(any(), eq(6.0d), eq(null)))
                .thenReturn(new ExtractedPoster(FAKE_JPEG, "image/jpeg", "jpg", 1000, 1280, 720));
        when(mediaGateway.uploadHomepageVideoPoster(any(), eq((long) FAKE_JPEG.length), eq("image/jpeg"), anyString(), eq(videoVer), eq("auto")))
                .thenReturn(imageAsset(posterId, posterVer, "hero-loop-poster-1000ms.jpg"));

        GenerateHomepageVideoPosterUseCase posterUseCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort
        );
        UploadHomepageVideoUseCase uploadUseCase = new UploadHomepageVideoUseCase(mediaGateway, videoProbePort);

        UploadHomepageVideoUseCase.VideoUploadWithPosterResult result = uploadUseCase.executeForSceneWithPoster(
                new ByteArrayInputStream(MP4_BYTES),
                MP4_BYTES.length,
                "video/mp4",
                "hero-loop.mp4",
                "HERO",
                HomepageMediaSlotKey.DESKTOP_VIDEO,
                true,
                true,
                null,
                posterUseCase
        );

        assertThat(result.video().assetId()).isEqualTo(videoId);
        assertThat(result.video().currentVersionId()).isEqualTo(videoVer);
        assertThat(result.generatedPoster()).isNotNull();
        assertThat(result.generatedPoster().assetId()).isEqualTo(posterId);
        assertThat(result.generatedPoster().publishEligible()).isTrue();
        assertThat(result.posterProvenance()).isEqualTo(HomepagePosterProvenance.autoVideoFrame(videoId, videoVer, 1000));
        assertThat(result.posterReused()).isFalse();
        assertThat(result.posterError()).isNull();
        // Zero remote re-download during inline upload!
        verify(mediaGateway, never()).downloadAuthoritativeVideoToTempFile(any(), any(), anyLong());
    }

    @Test
    @DisplayName("CLOSE05-UC-2: Poster failure during video upload preserves uploaded R2 video and returns non-blocking posterError")
    void posterFailurePreservesUploadedR2VideoWithoutRollback() {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();

        when(videoProbePort.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 1280, 720, 6.0d, 1_800_000L
        ));
        when(mediaGateway.uploadHomepageVideo(any(), anyLong(), anyString(), anyString()))
                .thenReturn(videoAsset(videoId, videoVer, "hero-loop.mp4"));
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto")).thenReturn(List.of());
        when(videoPosterPort.extractPoster(any(), eq(6.0d), eq(null)))
                .thenThrow(new HomepageVideoPosterPort.HomepageVideoPosterTimeoutException(
                        "Quá thời gian trích xuất ảnh chờ từ video trên máy chủ.", 20_000L, 20_050L
                ));

        GenerateHomepageVideoPosterUseCase posterUseCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort
        );
        UploadHomepageVideoUseCase uploadUseCase = new UploadHomepageVideoUseCase(mediaGateway, videoProbePort);

        UploadHomepageVideoUseCase.VideoUploadWithPosterResult result = uploadUseCase.executeForSceneWithPoster(
                new ByteArrayInputStream(MP4_BYTES),
                MP4_BYTES.length,
                "video/mp4",
                "hero-loop.mp4",
                "HERO",
                HomepageMediaSlotKey.DESKTOP_VIDEO,
                true,
                true,
                null,
                posterUseCase
        );

        assertThat(result.video().assetId()).isEqualTo(videoId);
        assertThat(result.generatedPoster()).isNull();
        assertThat(result.posterProvenance()).isNull();
        assertThat(result.posterError()).contains("Quá thời gian trích xuất ảnh chờ");
    }

    @Test
    @DisplayName("CLOSE05-UC-3: Prepared video upload extracts poster from FINAL normalized output file (not un-normalized source)")
    void preparedVideoUploadExtractsPosterFromFinalNormalizedOutput() throws Exception {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID posterVer = UUID.randomUUID();

        when(videoPreparePort.isEnabled()).thenReturn(true);
        // First probe = oversized 1922x1080 source; second probe = normalized 1920x1080 output
        when(videoProbePort.probe(any()))
                .thenReturn(new HomepageVideoProbeMetadata("mp4", "h264", 1, 0, 1922, 1080, 5.0d, 2_000_000L))
                .thenReturn(new HomepageVideoProbeMetadata("mp4", "h264", 1, 0, 1920, 1080, 5.0d, 1_600_000L));
        org.mockito.Mockito.doAnswer(inv -> {
            Path out = inv.getArgument(1, Path.class);
            Files.write(out, MP4_BYTES);
            return null;
        }).when(videoPreparePort).prepare(any(), any(), any());

        when(mediaGateway.uploadHomepageVideo(any(), anyLong(), anyString(), anyString()))
                .thenReturn(videoAsset(videoId, videoVer, "hero-1922.mp4"));
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto")).thenReturn(List.of());
        when(videoPosterPort.extractPoster(any(), eq(5.0d), eq(null)))
                .thenReturn(new ExtractedPoster(FAKE_JPEG, "image/jpeg", "jpg", 1000, 1920, 1080));
        when(mediaGateway.uploadHomepageVideoPoster(any(), eq((long) FAKE_JPEG.length), eq("image/jpeg"), anyString(), eq(videoVer), eq("auto")))
                .thenReturn(imageAsset(posterId, posterVer, "hero-1922-poster-1000ms.jpg"));

        GenerateHomepageVideoPosterUseCase posterUseCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort
        );
        PrepareAndUploadHomepageVideoUseCase prepUseCase = new PrepareAndUploadHomepageVideoUseCase(
                mediaGateway, videoProbePort, videoPreparePort
        );

        PrepareAndUploadHomepageVideoUseCase.PrepareHomepageVideoCommand cmd =
                new PrepareAndUploadHomepageVideoUseCase.PrepareHomepageVideoCommand(
                        new ByteArrayInputStream(MP4_BYTES), MP4_BYTES.length, "video/mp4", "hero-1922.mp4",
                        "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO, true, "NATIVE", 50, 50, 0.0d, null
                );

        UploadHomepageVideoUseCase.VideoUploadWithPosterResult result = prepUseCase.executeWithPoster(
                cmd, true, null, posterUseCase
        );

        assertThat(result.video().assetId()).isEqualTo(videoId);
        assertThat(result.generatedPoster()).isNotNull();
        assertThat(result.generatedPoster().assetId()).isEqualTo(posterId);
        assertThat(result.posterProvenance().source()).isEqualTo(HomepagePosterProvenance.SOURCE_AUTO_VIDEO_FRAME);
        // Verify poster extracted from prepared output (file name starts with homepage-video-prepared-)
        verify(videoPosterPort).extractPoster(
                org.mockito.ArgumentMatchers.argThat(p -> p.getFileName().toString().startsWith("homepage-video-prepared-")),
                eq(5.0d),
                eq(null)
        );
    }

    @Test
    @DisplayName("CLOSE05-UC-4: Selecting an existing Media Library video deterministically reuses existing poster with ZERO FFmpeg or duplicate Cloudinary upload")
    void storedVideoSelectionDeterministicallyReusesExistingPoster() {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID existingPosterId = UUID.randomUUID();
        UUID existingPosterVer = UUID.randomUUID();

        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(videoId, videoVer),
                videoAsset(videoId, videoVer, "library-loop.mp4")
        ));
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto"))
                .thenReturn(List.of(imageAsset(existingPosterId, existingPosterVer, "library-loop-poster-1000ms.jpg")));

        GenerateHomepageVideoPosterUseCase useCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort
        );
        GenerateHomepageVideoPosterUseCase.VideoPosterResult result =
                useCase.generateOrReuseForStoredVideo(videoId, videoVer, null);

        assertThat(result.reusedExisting()).isTrue();
        assertThat(result.poster().assetId()).isEqualTo(existingPosterId);
        assertThat(result.provenance().source()).isEqualTo(HomepagePosterProvenance.SOURCE_AUTO_VIDEO_FRAME);
        assertThat(result.provenance().sourceVideoVersionId()).isEqualTo(videoVer);

        verify(mediaGateway, never()).downloadAuthoritativeVideoToTempFile(any(), any(), anyLong());
        verify(videoPosterPort, never()).extractPoster(any(), anyDouble(), any());
        verify(mediaGateway, never()).uploadHomepageVideoPoster(any(), anyLong(), anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("CLOSE05-UC-5: Explicit frame timestamp extracts via authoritative MediaContract stream, quantizes to 100ms key, cleans temp file, and records EXPLICIT_VIDEO_FRAME")
    void explicitFrameSelectionStreamsAuthoritativelyAndCleansTempFile() throws Exception {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID posterVer = UUID.randomUUID();
        Path downloaded = Files.write(tempDir.resolve("authoritative-video.mp4"), MP4_BYTES);

        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(videoId, videoVer),
                videoAsset(videoId, videoVer, "library-loop.mp4")
        ));
        // 2540ms quantizes to 2500ms -> key "t2500"
        when(mediaGateway.findReusableVideoPosters(videoVer, "t2500")).thenReturn(List.of());
        when(mediaGateway.downloadAuthoritativeVideoToTempFile(eq(videoId), eq(videoVer), anyLong()))
                .thenReturn(downloaded);
        when(videoProbePort.probe(downloaded))
                .thenReturn(new HomepageVideoProbeMetadata("mp4", "h264", 1, 0, 1280, 720, 8.0d, 1_500_000L));
        when(videoPosterPort.extractPoster(downloaded, 8.0d, 2500))
                .thenReturn(new ExtractedPoster(FAKE_JPEG, "image/jpeg", "jpg", 2500, 1280, 720));
        when(mediaGateway.uploadHomepageVideoPoster(any(), eq((long) FAKE_JPEG.length), eq("image/jpeg"), anyString(), eq(videoVer), eq("t2500")))
                .thenReturn(imageAsset(posterId, posterVer, "library-loop-poster-2500ms.jpg"));

        GenerateHomepageVideoPosterUseCase useCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort
        );
        GenerateHomepageVideoPosterUseCase.VideoPosterResult result =
                useCase.generateOrReuseForStoredVideo(videoId, videoVer, 2540);

        assertThat(result.reusedExisting()).isFalse();
        assertThat(result.poster().assetId()).isEqualTo(posterId);
        assertThat(result.provenance()).isEqualTo(HomepagePosterProvenance.explicitVideoFrame(videoId, videoVer, 2500));
        // Downloaded authoritative temp file must be deleted in finally
        assertThat(Files.exists(downloaded)).isFalse();
    }

    @Test
    @DisplayName("CLOSE05-UC-6: Poster clientTag always starts with homepage.poster. (<= 63 chars) for Cloudinary kiemlai/homepage/ routing without HLS")
    void posterClientTagMatchesCloudinaryHomepageRoutingContract() {
        UUID ver = UUID.fromString("12345678-90ab-cdef-1234-567890abcdef");
        String autoTag = HomepageMediaGatewayAdapter.buildPosterClientTag(ver, "auto");
        String explicitTag = HomepageMediaGatewayAdapter.buildPosterClientTag(ver, "t120000");

        assertThat(autoTag).startsWith("homepage.poster.").hasSizeLessThanOrEqualTo(64);
        assertThat(explicitTag).startsWith("homepage.poster.").hasSizeLessThanOrEqualTo(64);
        assertThat(autoTag).isNotEqualTo(explicitTag);
    }

    @Test
    @DisplayName("CLOSE05-UC-7: Publish readiness passes for video + auto poster, blocks video without poster with actionable Vietnamese message, skips disabled custom scene, and provenance round-trips in JSON without DB migration")
    void publishReadinessAndPayloadJsonProvenanceCompatibility() {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID posterVer = UUID.randomUUID();
        UUID sharedImgId = UUID.randomUUID();
        UUID sharedImgVer = UUID.randomUUID();

        HomepageConfigurationPayload base = HomepageDefaultsFactory.defaultPayload();
        HomepagePosterProvenance prov = HomepagePosterProvenance.autoVideoFrame(videoId, videoVer, 1000);

        // Give every core scene valid images so HERO video + auto poster is isolated cleanly
        List<HomepageSceneConfig> scenesWithPoster = new ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            if ("HERO".equals(s.sceneIdKey())) {
                scenesWithPoster.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        posterId, posterVer, sharedImgId, sharedImgVer,
                        true, videoId, videoVer, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                        prov, null
                ));
            } else {
                scenesWithPoster.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        sharedImgId, sharedImgVer, sharedImgId, sharedImgVer,
                        false, null, null, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                        null, null
                ));
            }
        }
        HomepageConfigurationPayload payloadWithPoster = new HomepageConfigurationPayload(
                HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenesWithPoster
        );

        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> mediaMap = new HashMap<>();
        mediaMap.put(HomepageAssetVersionKey.of(posterId, posterVer),
                imageAsset(posterId, posterVer, "hero-poster.jpg").toEligibilitySnapshot(HomepageRightsStatus.PENDING_RIGHTS));
        mediaMap.put(HomepageAssetVersionKey.of(videoId, videoVer),
                videoAsset(videoId, videoVer, "hero.mp4").toEligibilitySnapshot(HomepageRightsStatus.PENDING_RIGHTS));
        mediaMap.put(HomepageAssetVersionKey.of(sharedImgId, sharedImgVer),
                imageAsset(sharedImgId, sharedImgVer, "shared.webp").toEligibilitySnapshot(HomepageRightsStatus.PENDING_RIGHTS));

        // 1. Video WITH eligible generated poster -> publish ready (0 blockers)
        HomepageValidationResult validResult = HomepageConfigurationValidator.validateForPublishByVersion(
                payloadWithPoster, mediaMap
        );
        assertThat(validResult.isValid()).isTrue();

        // 2. Provenance survives JSON serialize -> deserialize cleanly
        HomepagePayloadJsonCodec codec = new HomepagePayloadJsonCodec(new ObjectMapper());
        String json = codec.serialize(payloadWithPoster);
        HomepageConfigurationPayload restored = codec.deserialize(json);
        assertThat(restored.scene(HomepageSceneKey.HERO).desktopPosterProvenance()).isEqualTo(prov);
        assertThat(restored.scene(HomepageSceneKey.HERO).mobilePosterProvenance()).isNull();

        // Legacy payload JSON without desktopPosterProvenance field still deserializes cleanly to null
        String legacyJson = json.replace("\"desktopPosterProvenance\"", "\"_ignoredField\"");
        HomepageConfigurationPayload legacyRestored = codec.deserialize(legacyJson);
        assertThat(legacyRestored.scene(HomepageSceneKey.HERO).desktopPosterProvenance()).isNull();

        // 3. Video WITHOUT fallback poster -> actionable Vietnamese blocker message
        List<HomepageSceneConfig> scenesNoPoster = new ArrayList<>(scenesWithPoster);
        HomepageSceneConfig h = scenesNoPoster.get(0);
        scenesNoPoster.set(0, new HomepageSceneConfig(
                h.sceneIdKey(), false, true, h.adminName(), h.navLabel(), h.ctaDestination(),
                null, null, sharedImgId, sharedImgVer,
                true, videoId, videoVer, false, null, null,
                h.focalDesktopX(), h.focalDesktopY(), h.focalMobileX(), h.focalMobileY(),
                h.contentDesktopX(), h.contentDesktopY(), h.contentMobileX(), h.contentMobileY(),
                h.heading(), h.subtitle(), h.tagline(), h.description(), h.ctaLabel(), h.copyrightLine(), h.altText(),
                h.typographyDesktop(), h.typographyMobile(), h.motionDesktop(), h.motionMobile(),
                null, null
        ));
        HomepageValidationResult blocked = HomepageConfigurationValidator.validateForPublishByVersion(
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenesNoPoster), mediaMap
        );
        assertThat(blocked.isValid()).isFalse();
        assertThat(blocked.blockers()).anySatisfy(issue -> {
            assertThat(issue.code()).isEqualTo("MEDIA_REQUIRED");
            assertThat(issue.message()).contains("chưa có ảnh chờ (poster)");
        });

        // 4. Revoked poster version still blocks publish cleanly
        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> revokedMap = new HashMap<>(mediaMap);
        revokedMap.put(HomepageAssetVersionKey.of(posterId, posterVer),
                imageAsset(posterId, posterVer, "hero-poster.jpg").toEligibilitySnapshot(HomepageRightsStatus.REVOKED));
        HomepageValidationResult revokedBlocked = HomepageConfigurationValidator.validateForPublishByVersion(
                payloadWithPoster, revokedMap
        );
        assertThat(revokedBlocked.isValid()).isFalse();

        // 5. Disabled custom scene with video and no poster does NOT block publication
        HomepageSceneConfig disabledCustom = new HomepageSceneConfig(
                "CUSTOM_COMICS01", true, false, "Truyện tranh", "Truyện tranh", "/novel",
                null, null, null, null,
                true, videoId, videoVer, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Kiếm Lai Truyện Tranh", null, "Minh họa", "Khám phá chương mới", "Xem truyện", null, "Ảnh truyện tranh",
                null, null, null, null, null, null
        );
        List<HomepageSceneConfig> scenesWithDisabled = new ArrayList<>(scenesWithPoster);
        scenesWithDisabled.add(scenesWithDisabled.size() - 1, disabledCustom); // before FOOTER
        HomepageValidationResult disabledResult = HomepageConfigurationValidator.validateForPublishByVersion(
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenesWithDisabled), mediaMap
        );
        assertThat(disabledResult.isValid()).isTrue();
    }
}
