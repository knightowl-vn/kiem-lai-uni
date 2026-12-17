package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageValidationIssue;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * INT-F11 regression suite: proves {@link HomepageMediaGatewayAdapter} trusts ONLY the authoritative
 * {@link MediaContract} public image delivery resolver and never falls back to raw {@code version.publicUrl()}.
 */
class HomepageMediaGatewayDeliveryAuthorityTest {

    private static final Instant NOW = Instant.parse("2026-12-16T08:35:00Z");
    private static final String APPROVED_V1_URL = "https://res.cloudinary.com/demo/image/upload/v1/hero-v1.webp";
    private static final String APPROVED_V1_THUMB = "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-v1.webp";
    private static final String UNAPPROVED_RAW_URL = "https://unapproved.example.com/raw/bypass.webp";

    @Test
    @DisplayName("INT-F11-1: Eligible pinned image version resolves strictly through authoritative MediaContract")
    void eligiblePinnedImageResolvesThroughAuthoritativeContract() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID assetId = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID verV2 = UUID.randomUUID();

        MediaVersionDTO v1 = new MediaVersionDTO(verV1, assetId, 1, APPROVED_V1_URL, "image/webp", 50_000L, "hero-v1.webp", NOW);
        MediaVersionDTO v2Current = new MediaVersionDTO(verV2, assetId, 2, "https://res.cloudinary.com/demo/image/upload/v2/hero-v2.webp", "image/webp", 60_000L, "hero-v2.webp", NOW);
        MediaAssetDetailDTO detail = new MediaAssetDetailDTO(assetId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 2, NOW, NOW, v2Current);

        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(detail));
        when(mediaContract.getAssetVersion(assetId, verV1)).thenReturn(Optional.of(v1));
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(assetId, verV1, null, true))
                .thenReturn(Optional.of(APPROVED_V1_URL));
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(assetId, verV1, "w600", true))
                .thenReturn(Optional.of(APPROVED_V1_THUMB));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract);
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> inspected = adapter.inspectPinnedRefs(
                List.of(new HomepageAssetVersionRef(HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_IMAGE, assetId, verV1))
        );

        HomepageMediaAssetInfo info = inspected.get(HomepageAssetVersionKey.of(assetId, verV1));
        assertThat(info).isNotNull();
        assertThat(info.pinnedVersionExists()).isTrue();
        assertThat(info.currentVersionId()).isEqualTo(verV1);
        assertThat(info.publicDeliveryUrl()).isEqualTo(APPROVED_V1_URL);
        assertThat(info.thumbnailUrl()).isEqualTo(APPROVED_V1_THUMB);

        // Current-version batch resolver was NEVER called to substitute V2 for pinned V1
        verify(mediaContract, never()).resolvePublicImageDeliveryUrls(anyCollection(), nullable(String.class), anyBoolean());
    }

    @Test
    @DisplayName("INT-F11-2 & 3: Resolver rejection never falls back to raw version.publicUrl() and fails closed safely")
    void resolverRejectionNeverFallsBackToRawPublicUrlAndFailsClosedSafely() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID assetId = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();

        // Stored version has a raw HTTPS publicUrl (e.g. non-Cloudinary provider or unapproved host),
        // but authoritative resolver rejects it with Optional.empty().
        MediaVersionDTO rawUrlVersion = new MediaVersionDTO(verV1, assetId, 1, UNAPPROVED_RAW_URL, "image/webp", 50_000L, "bypass.webp", NOW);
        MediaAssetDetailDTO detail = new MediaAssetDetailDTO(assetId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, rawUrlVersion);

        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(detail));
        when(mediaContract.getAssetVersion(assetId, verV1)).thenReturn(Optional.of(rawUrlVersion));
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(assetId, verV1, null, true)).thenReturn(Optional.empty());
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(assetId, verV1, "w600", true)).thenReturn(Optional.empty());
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), nullable(String.class), anyBoolean())).thenReturn(Map.of());

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract);

        // 1. Pinned lookup must NOT fall back to UNAPPROVED_RAW_URL
        HomepageMediaAssetInfo pinnedInfo = adapter.inspectPinnedRefs(
                List.of(new HomepageAssetVersionRef(HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_IMAGE, assetId, verV1))
        ).get(HomepageAssetVersionKey.of(assetId, verV1));
        assertThat(pinnedInfo).isNotNull();
        assertThat(pinnedInfo.pinnedVersionExists()).isTrue();
        assertThat(pinnedInfo.publicDeliveryUrl()).isNull();
        assertThat(pinnedInfo.thumbnailUrl()).isNull();

        // 2. Unpinned / picker lookup must ALSO NOT fall back to UNAPPROVED_RAW_URL
        HomepageMediaAssetInfo currentInfo = adapter.inspectAssets(List.of(assetId)).get(assetId);
        assertThat(currentInfo).isNotNull();
        assertThat(currentInfo.publicDeliveryUrl()).isNull();
        assertThat(currentInfo.thumbnailUrl()).isNull();

        // 3. Publication validator rejects with PUBLIC_DELIVERY_URL_UNAVAILABLE even when rights are approved
        HomepageConfigurationPayload payload = payloadWithAsset(assetId, verV1);
        HomepageMediaEligibilitySnapshot eligibility = pinnedInfo.toEligibilitySnapshot(HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED);
        HomepageValidationResult validation = HomepageConfigurationValidator.validateForPublishByVersion(
                payload,
                Map.of(HomepageAssetVersionKey.of(assetId, verV1), eligibility)
        );
        assertThat(validation.isValid()).isFalse();
        assertThat(validation.blockers())
                .extracting(HomepageValidationIssue::code)
                .contains("PUBLIC_DELIVERY_URL_UNAVAILABLE");

        // 4. Public snapshot mapper fails closed to built-in HOME04 safe defaults (never renders raw URL)
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 1, HomepageRevisionStatus.PUBLISHED, payload, "pub", null, NOW, null, NOW, null
        );
        PublicHomepageSnapshotDTO publicSnap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev,
                Map.of(HomepageAssetVersionKey.of(assetId, verV1), pinnedInfo),
                Map.of(HomepageAssetVersionKey.of(assetId, verV1), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED)
        );
        assertThat(publicSnap.usingBuiltInDefaults()).isTrue();
        assertThat(publicSnap.hero().desktopImageUrl()).isNull();

        // 5. Preview snapshot mapper emits null URL so home.html renders safe SVG placeholder
        PublicHomepageSnapshotDTO previewSnap = PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                null, 0, payload,
                Map.of(HomepageAssetVersionKey.of(assetId, verV1), pinnedInfo),
                Map.of(HomepageAssetVersionKey.of(assetId, verV1), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED)
        );
        assertThat(previewSnap.hero().desktopImageUrl()).isNull();
    }

    @Test
    @DisplayName("INT-F11-4: Decorative VIDEO fails closed until HOME06C provider resolver exists; MS08/B2/R2 flagged protected")
    void decorativeVideoFailsClosedAndProtectedVideoSourcesStayFlagged() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();

        MediaVersionDTO rawVideo = new MediaVersionDTO(verId, assetId, 1, "https://cdn.example.com/loop.mp4", "video/mp4", 900_000L, "loop.mp4", NOW);
        MediaAssetDetailDTO videoDetail = new MediaAssetDetailDTO(assetId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, rawVideo);

        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(videoDetail));
        when(mediaContract.getAssetVersion(assetId, verId)).thenReturn(Optional.of(rawVideo));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract);
        HomepageMediaAssetInfo videoInfo = adapter.inspectPinnedRefs(
                List.of(new HomepageAssetVersionRef(HomepageSceneKey.SCREEN, HomepageMediaSlotKey.DESKTOP_VIDEO, assetId, verId))
        ).get(HomepageAssetVersionKey.of(assetId, verId));
        assertThat(videoInfo).isNotNull();
        assertThat(videoInfo.publicDeliveryUrl()).isNull();

        UUID protectedAssetId = UUID.randomUUID();
        UUID protectedVerId = UUID.randomUUID();
        MediaVersionDTO hlsVideo = new MediaVersionDTO(protectedVerId, protectedAssetId, 1, "https://r2-hls-private.example.com/ep1/master.m3u8", "application/vnd.apple.mpegurl", 1024L, "master.m3u8", NOW);
        MediaAssetDetailDTO protectedDetail = new MediaAssetDetailDTO(protectedAssetId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, hlsVideo);
        when(mediaContract.getAssetDetail(protectedAssetId)).thenReturn(Optional.of(protectedDetail));
        when(mediaContract.getAssetVersion(protectedAssetId, protectedVerId)).thenReturn(Optional.of(hlsVideo));

        HomepageMediaAssetInfo protectedInfo = adapter.inspectPinnedRefs(
                List.of(new HomepageAssetVersionRef(HomepageSceneKey.SCREEN, HomepageMediaSlotKey.DESKTOP_VIDEO, protectedAssetId, protectedVerId))
        ).get(HomepageAssetVersionKey.of(protectedAssetId, protectedVerId));
        assertThat(protectedInfo).isNotNull();
        assertThat(protectedInfo.publicDeliveryUrl()).isNull();
        assertThat(protectedInfo.protectedMediaSource()).isTrue();
    }

    @Test
    @DisplayName("V5-2: Eligible pinned r2-homepage decorative VIDEO resolves strictly through authoritative MediaContract and honors V110 rights")
    void eligiblePinnedDecorativeVideoResolvesThroughAuthoritativeContractAndHonorsRights() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID imgId = UUID.randomUUID();
        UUID imgVer = UUID.randomUUID();
        UUID vidId = UUID.randomUUID();
        UUID vidVer = UUID.randomUUID();
        String approvedVideoUrl = "https://home-media.kiemlaiuni.com/homepage/videos/hero-v1";

        MediaVersionDTO imgV = new MediaVersionDTO(imgVer, imgId, 1, APPROVED_V1_URL, "image/webp", 50_000L, "hero.webp", NOW);
        MediaAssetDetailDTO imgDetail = new MediaAssetDetailDTO(imgId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, imgV);

        MediaVersionDTO vidV = new MediaVersionDTO(vidVer, vidId, 1, approvedVideoUrl, "video/mp4", 1_200_000L, "hero-loop.mp4", NOW);
        MediaAssetDetailDTO vidDetail = new MediaAssetDetailDTO(vidId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, vidV);

        when(mediaContract.getAssetDetail(imgId)).thenReturn(Optional.of(imgDetail));
        when(mediaContract.getAssetVersion(imgId, imgVer)).thenReturn(Optional.of(imgV));
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(imgId, imgVer, null, true)).thenReturn(Optional.of(APPROVED_V1_URL));
        when(mediaContract.resolvePublicImageVersionDeliveryUrl(imgId, imgVer, "w600", true)).thenReturn(Optional.of(APPROVED_V1_THUMB));

        when(mediaContract.getAssetDetail(vidId)).thenReturn(Optional.of(vidDetail));
        when(mediaContract.getAssetVersion(vidId, vidVer)).thenReturn(Optional.of(vidV));
        when(mediaContract.resolvePublicDecorativeVideoVersionDeliveryUrl(vidId, vidVer)).thenReturn(Optional.of(approvedVideoUrl));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract);
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> inspected = adapter.inspectPinnedRefs(List.of(
                new HomepageAssetVersionRef(HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_IMAGE, imgId, imgVer),
                new HomepageAssetVersionRef(HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO, vidId, vidVer)
        ));

        HomepageMediaAssetInfo vidInfo = inspected.get(HomepageAssetVersionKey.of(vidId, vidVer));
        assertThat(vidInfo).isNotNull();
        assertThat(vidInfo.publicDeliveryUrl()).isEqualTo(approvedVideoUrl);
        assertThat(vidInfo.protectedMediaSource()).isFalse();

        // Build payload with Hero desktop video enabled
        Map<HomepageSceneKey, HomepageSceneConfig> map = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            boolean hero = key == HomepageSceneKey.HERO;
            map.put(key, new HomepageSceneConfig(
                    key, imgId, imgVer, imgId, imgVer,
                    hero, hero ? vidId : null, hero ? vidVer : null,
                    false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
        }
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 2, HomepageRevisionStatus.PUBLISHED, new HomepageConfigurationPayload(2, map), "pub", null, NOW, null, NOW, null
        );

        // 1. With video explicitly REVOKED -> Public snapshot omits video safely while serving eligible images
        PublicHomepageSnapshotDTO revokedVideoSnap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev, inspected,
                Map.of(
                        HomepageAssetVersionKey.of(imgId, imgVer), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                        HomepageAssetVersionKey.of(vidId, vidVer), HomepageRightsStatus.REVOKED
                )
        );
        assertThat(revokedVideoSnap.usingBuiltInDefaults()).isFalse();
        assertThat(revokedVideoSnap.hero().desktopVideoEnabled()).isFalse();
        assertThat(revokedVideoSnap.hero().desktopVideoUrl()).isNull();

        // 2. With video PENDING_RIGHTS (no manual approval required under CLOSE01 Addendum) -> Public snapshot emits authoritative Custom Domain video URL
        PublicHomepageSnapshotDTO approvedVideoSnap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev, inspected,
                Map.of(
                        HomepageAssetVersionKey.of(imgId, imgVer), HomepageRightsStatus.PENDING_RIGHTS,
                        HomepageAssetVersionKey.of(vidId, vidVer), HomepageRightsStatus.PENDING_RIGHTS
                )
        );
        assertThat(approvedVideoSnap.hero().desktopVideoEnabled()).isTrue();
        assertThat(approvedVideoSnap.hero().desktopVideoUrl()).isEqualTo(approvedVideoUrl);
    }

    private static HomepageConfigurationPayload payloadWithAsset(UUID assetId, UUID versionId) {
        Map<HomepageSceneKey, HomepageSceneConfig> map = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            map.put(key, new HomepageSceneConfig(
                    key, assetId, versionId, assetId, versionId,
                    false, null, null, false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
        }
        return new HomepageConfigurationPayload(2, map);
    }
}
