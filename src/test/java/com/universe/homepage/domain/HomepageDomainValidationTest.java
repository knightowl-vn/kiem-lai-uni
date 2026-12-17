package com.universe.homepage.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.dto.HomepageFontFamily;
import com.universe.homepage.contracts.dto.HomepageFontWeight;
import com.universe.homepage.contracts.dto.PublicHomepageTypographyDTO;
import com.universe.homepage.infrastructure.persistence.HomepagePayloadJsonCodec;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HomepageDomainValidationTest {

    @Test
    void defaultsMatchExactLockedHome04CoordinatesAndPassDraftValidation() {
        HomepageConfigurationPayload defaults = HomepageDefaultsFactory.defaultPayload();

        assertThat(defaults.orderedScenes()).hasSize(6);
        assertThat(defaults.scene(HomepageSceneKey.HERO).focalDesktopX()).isEqualTo(50);
        assertThat(defaults.scene(HomepageSceneKey.HERO).focalDesktopY()).isEqualTo(48);
        assertThat(defaults.scene(HomepageSceneKey.HERO).contentDesktopX()).isEqualTo(50);
        assertThat(defaults.scene(HomepageSceneKey.HERO).contentDesktopY()).isEqualTo(6);
        assertThat(defaults.scene(HomepageSceneKey.SCREEN).focalDesktopX()).isEqualTo(92);
        assertThat(defaults.scene(HomepageSceneKey.SCREEN).focalDesktopY()).isEqualTo(34);
        assertThat(defaults.scene(HomepageSceneKey.SCREEN).focalMobileX()).isEqualTo(50);
        assertThat(defaults.scene(HomepageSceneKey.SCREEN).focalMobileY()).isEqualTo(8);
        assertThat(defaults.scene(HomepageSceneKey.FOOTER).contentDesktopX()).isNull();
        assertThat(defaults.scene(HomepageSceneKey.FOOTER).typographyDesktop()).isNull();

        HomepageValidationResult draftCheck = HomepageConfigurationValidator.validateForDraftSave(defaults);
        assertThat(draftCheck.isValid()).isTrue();
    }

    @Test
    void rejectsFooterContentPositionTypographyAndUnsupportedVideoSlots() {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageDefaultsFactory.defaultPayload().coreScenes());
        HomepageSceneConfig footer = scenes.get(HomepageSceneKey.FOOTER);
        scenes.put(HomepageSceneKey.FOOTER, new HomepageSceneConfig(
                HomepageSceneKey.FOOTER,
                null, null, null, null,
                true, UUID.randomUUID(), null,
                false, null, null,
                50, 42, 50, 42,
                50, 50, null, null,
                footer.heading(), null, footer.tagline(), footer.description(), null, footer.copyrightLine(), "",
                new HomepageTypographyConfig("SOURCE_SERIF_4", 110, null, null, "BOLD", "#FFFFFF", "CENTER"),
                null
        ));

        HomepageSceneConfig hero = scenes.get(HomepageSceneKey.HERO);
        scenes.put(HomepageSceneKey.HERO, new HomepageSceneConfig(
                HomepageSceneKey.HERO,
                null, null, null, null,
                false, null, null,
                true, UUID.randomUUID(), null,
                50, 48, 50, 42,
                50, 6, 50, 96,
                hero.heading(), hero.subtitle(), hero.tagline(), null, hero.ctaLabel(), null, hero.altText(),
                null, null
        ));

        HomepageValidationResult res = HomepageConfigurationValidator.validateForDraftSave(
                new HomepageConfigurationPayload(2, scenes)
        );
        assertThat(res.isValid()).isFalse();
        assertThat(res.blockers()).extracting(HomepageValidationIssue::code).contains(
                "UNSUPPORTED_VIDEO_SLOT",
                "FOOTER_CONTENT_POSITION_FORBIDDEN",
                "FOOTER_TYPOGRAPHY_FORBIDDEN"
        );
    }

    @Test
    void enforcesTypographyAllowlistsResponsiveBoundsAndVerifiedWoff2Weights() {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageDefaultsFactory.defaultPayload().coreScenes());
        HomepageSceneConfig novel = scenes.get(HomepageSceneKey.NOVEL);
        scenes.put(HomepageSceneKey.NOVEL, new HomepageSceneConfig(
                HomepageSceneKey.NOVEL,
                null, null, null, null,
                false, null, null, false, null, null,
                64, 46, 50, 22,
                0, 50, 0, 96,
                "<script>alert(1)</script>", null, null, novel.description(), novel.ctaLabel(), null, novel.altText(),
                new HomepageTypographyConfig("Comic Sans MS", 160, 110, 145, "EXTRA_BOLD", "red", "JUSTIFY"),
                new HomepageTypographyConfig("BE_VIETNAM_PRO", 130, null, 125, "MEDIUM", "#FAF7F0", "LEFT")
        ));

        HomepageValidationResult res = HomepageConfigurationValidator.validateForDraftSave(
                new HomepageConfigurationPayload(2, scenes)
        );
        assertThat(res.isValid()).isFalse();
        assertThat(res.blockers()).extracting(HomepageValidationIssue::code).contains(
                "DISALLOWED_MARKUP_OR_URL",
                "INVALID_FONT_FAMILY",
                "INVALID_FONT_WEIGHT",
                "INVALID_TEXT_COLOR",
                "INVALID_TEXT_ALIGN",
                "HEADING_SCALE_OUT_OF_RANGE",
                "SUBTITLE_SCALE_NOT_APPLICABLE",
                "DESCRIPTION_SCALE_OUT_OF_RANGE"
        );

        // Verified self-hosted WOFF2 weight mappings (no missing 500 on Source Serif 4)
        PublicHomepageTypographyDTO serifMedium = PublicHomepageSnapshotMapper.toTypographyDto(
                new HomepageTypographyConfig("SOURCE_SERIF_4", 100, null, null, "MEDIUM", null, null)
        );
        PublicHomepageTypographyDTO sansMedium = PublicHomepageSnapshotMapper.toTypographyDto(
                new HomepageTypographyConfig("BE_VIETNAM_PRO", 100, null, null, "MEDIUM", null, null)
        );
        assertThat(serifMedium.fontFamily()).isEqualTo(HomepageFontFamily.SOURCE_SERIF_4);
        assertThat(serifMedium.fontWeight()).isEqualTo(HomepageFontWeight.MEDIUM);
        assertThat(serifMedium.resolvedHeadingWeightNumber()).isEqualTo(600);
        assertThat(sansMedium.resolvedHeadingWeightNumber()).isEqualTo(500);
    }

    @Test
    void publishValidationAllowsEligiblePendingRightsAssetsAndBlocksRevokedAndPrivateAssets() {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        Map<UUID, HomepageMediaEligibilitySnapshot> eligiblePendingMedia = new HashMap<>();
        Map<UUID, HomepageMediaEligibilitySnapshot> blockedRevokedAndPrivateMedia = new HashMap<>();

        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            UUID deskId = UUID.randomUUID();
            UUID deskVer = UUID.randomUUID();
            UUID mobId = UUID.randomUUID();
            UUID mobVer = UUID.randomUUID();

            scenes.put(key, new HomepageSceneConfig(
                    key,
                    deskId, deskVer, mobId, mobVer,
                    false, null, null, false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
            eligiblePendingMedia.put(deskId, new HomepageMediaEligibilitySnapshot(deskId, deskVer, true, true, true, true, true, false, false, true, HomepageRightsStatus.PENDING_RIGHTS));
            eligiblePendingMedia.put(mobId, new HomepageMediaEligibilitySnapshot(mobId, mobVer, true, true, true, true, true, false, false, true, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED));

            blockedRevokedAndPrivateMedia.put(deskId, new HomepageMediaEligibilitySnapshot(deskId, deskVer, true, true, true, true, true, false, false, true, HomepageRightsStatus.REVOKED));
            blockedRevokedAndPrivateMedia.put(mobId, new HomepageMediaEligibilitySnapshot(mobId, mobVer, true, true, true, false, true, false, false, true, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED));
        }

        HomepageConfigurationPayload payload = new HomepageConfigurationPayload(2, scenes);

        HomepageValidationResult blockedResult = HomepageConfigurationValidator.validateForPublish(payload, blockedRevokedAndPrivateMedia);
        assertThat(blockedResult.isValid()).isFalse();
        assertThat(blockedResult.blockers()).extracting(HomepageValidationIssue::code).contains(
                "MEDIA_RIGHTS_REVOKED",
                "MEDIA_NOT_PUBLIC"
        );

        // Owner policy (CLOSE01 Addendum): eligible assets with PENDING_RIGHTS or PUBLIC_RIGHTS_APPROVED pass without manual approval
        HomepageValidationResult eligibleResult = HomepageConfigurationValidator.validateForPublish(payload, eligiblePendingMedia);
        assertThat(eligibleResult.isValid()).isTrue();
    }

    @Test
    void payloadJsonCodecRoundTripsSchemaV2WithTypographyAndPinnedVersions() {
        HomepagePayloadJsonCodec codec = new HomepagePayloadJsonCodec(new ObjectMapper());
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageDefaultsFactory.defaultPayload().coreScenes());
        HomepageSceneConfig hero = scenes.get(HomepageSceneKey.HERO);
        UUID assetId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID versionId = UUID.fromString("22222222-2222-2222-2222-222222222222");

        scenes.put(HomepageSceneKey.HERO, new HomepageSceneConfig(
                HomepageSceneKey.HERO,
                assetId, versionId, assetId, versionId,
                false, null, null, false, null, null,
                50, 48, 50, 42,
                50, 12, 50, 88,
                hero.heading(), hero.subtitle(), hero.tagline(), null, hero.ctaLabel(), null, hero.altText(),
                new HomepageTypographyConfig("BE_VIETNAM_PRO", 115, 105, null, "MEDIUM", "#faf7f0", "CENTER"),
                null
        ));

        HomepageConfigurationPayload original = new HomepageConfigurationPayload(2, scenes);
        String json = codec.serialize(original);
        HomepageConfigurationPayload restored = codec.deserialize(json);

        assertThat(restored.schemaVersion()).isEqualTo(2);
        assertThat(restored.scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(versionId);
        assertThat(restored.scene(HomepageSceneKey.HERO).contentDesktopY()).isEqualTo(12);
        assertThat(restored.scene(HomepageSceneKey.HERO).typographyDesktop().textColor()).isEqualTo("#FAF7F0");
        assertThat(restored.scene(HomepageSceneKey.FOOTER).contentDesktopX()).isNull();
        assertThat(restored.scene(HomepageSceneKey.FOOTER).typographyDesktop()).isNull();
    }
}
