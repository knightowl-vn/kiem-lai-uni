package com.universe.homepage.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.contracts.dto.HomepageMotionEasing;
import com.universe.homepage.contracts.dto.HomepageMotionPreset;
import com.universe.homepage.contracts.dto.HomepageMotionReplayMode;
import com.universe.homepage.contracts.dto.PublicHomepageSceneDTO;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.infrastructure.persistence.HomepagePayloadJsonCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Comprehensive DB-free regression coverage for UIUX-HOME06C.2C:
 * Dynamic Cinematic Scenes, Allowlisted Destinations, Controlled Text Motion,
 * v2/v3 Backward Compatibility, Exact-Version Admin Hydration, and Custom Video Upload.
 */
class HomepageDynamicScenesAndTextMotionTest {

    private final HomepagePayloadJsonCodec codec = new HomepagePayloadJsonCodec(new ObjectMapper());

    @Test
    @DisplayName("D6-1: Allows 1 to 4 custom scenes inserted between core scenes and rejects 5th custom scene (even if disabled)")
    void enforcesCustomSceneCountBoundsIncludingDisabledScenes() {
        List<HomepageSceneConfig> base = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        // Insert 4 custom scenes at valid positions (between HERO and FOOTER)
        HomepageSceneConfig comics = HomepageDefaultsFactory.defaultCustomScene(
                "CUSTOM_A1B2C3D4E501", "Truyện tranh", "Truyện tranh",
                "Truyện tranh Kiếm Lai", "Chuyển thể truyện tranh màu sắp ra mắt.",
                "Sắp ra mắt", null, null, null
        );
        HomepageSceneConfig fanart = HomepageDefaultsFactory.defaultCustomScene(
                "CUSTOM_A1B2C3D4E502", "Fanart", "Fanart",
                "Tranh cộng đồng", "Tuyển tập minh họa từ độc giả Kiếm Lai.",
                null, null, "Khám phá cộng đồng", "/community"
        );
        HomepageSceneConfig maps = HomepageDefaultsFactory.defaultCustomScene(
                "CUSTOM_A1B2C3D4E503", "Bản đồ", "Bản đồ",
                "Bản đồ Hạo Nhiên Thiên Hạ", "Khám phá các châu và địa danh kinh điển.",
                null, null, "Tra cứu địa danh", "/wiki?type=location"
        );
        HomepageSceneConfig hiddenCustom = new HomepageSceneConfig(
                "CUSTOM_A1B2C3D4E504", true, false, "Sự kiện ẩn", "Sự kiện", null,
                null, null, null, null, false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Sự kiện đặc biệt", null, null, "Đang chuẩn bị nội dung.", null, null, "Sự kiện",
                null, null, HomepageTextMotionConfig.defaultCustomMotion(), HomepageTextMotionConfig.defaultCustomMotion()
        );

        // Insert Comics right after NOVEL (index 2), others before FOOTER
        base.add(2, comics);
        base.add(base.size() - 1, fanart);
        base.add(base.size() - 1, maps);
        base.add(base.size() - 1, hiddenCustom);

        HomepageConfigurationPayload validTen = new HomepageConfigurationPayload(3, base);
        assertThat(validTen.orderedScenes()).hasSize(10);
        assertThat(HomepageConfigurationValidator.validateForDraftSave(validTen).isValid()).isTrue();

        // Adding a 5th custom scene (even disabled) MUST be rejected
        List<HomepageSceneConfig> eleven = new ArrayList<>(base);
        eleven.add(eleven.size() - 1, new HomepageSceneConfig(
                "CUSTOM_A1B2C3D4E505", true, false, "Thứ 5", "Thứ 5", null,
                null, null, null, null, false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Vượt giới hạn", null, null, "Không được phép vượt quá 4 phân cảnh tùy chỉnh.", null, null, "Alt",
                null, null, null, null
        ));
        HomepageValidationResult exceeded = HomepageConfigurationValidator.validateForDraftSave(
                new HomepageConfigurationPayload(3, eleven)
        );
        assertThat(exceeded.isValid()).isFalse();
        assertThat(exceeded.blockers()).extracting(HomepageValidationIssue::code)
                .contains("CUSTOM_SCENE_LIMIT_EXCEEDED", "SCENE_LIMIT_EXCEEDED");
    }

    @Test
    @DisplayName("D6-2: Enforces HERO first, FOOTER last, core relative order, and non-disableable core scenes")
    void enforcesCoreTopologyInvariants() {
        List<HomepageSceneConfig> defaultScenes = HomepageDefaultsFactory.defaultPayload().orderedScenes();
        HomepageSceneConfig custom = HomepageDefaultsFactory.defaultCustomScene(
                "CUSTOM_112233445566", "Truyện tranh", "Truyện tranh",
                "Truyện tranh", "Mô tả", null, null, null, null
        );

        // Custom scene placed before HERO -> blocked
        List<HomepageSceneConfig> beforeHero = new ArrayList<>(defaultScenes);
        beforeHero.add(0, custom);
        assertThat(HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, beforeHero)).blockers())
                .extracting(HomepageValidationIssue::code).contains("HERO_MUST_BE_FIRST");

        // Custom scene placed after FOOTER -> blocked
        List<HomepageSceneConfig> afterFooter = new ArrayList<>(defaultScenes);
        afterFooter.add(custom);
        assertThat(HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, afterFooter)).blockers())
                .extracting(HomepageValidationIssue::code).contains("FOOTER_MUST_BE_LAST");

        // Swapping NOVEL and SCREEN core order -> blocked
        List<HomepageSceneConfig> swappedCore = new ArrayList<>(defaultScenes);
        HomepageSceneConfig novel = swappedCore.get(1);
        HomepageSceneConfig screen = swappedCore.get(2);
        swappedCore.set(1, screen);
        swappedCore.set(2, novel);
        assertThat(HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, swappedCore)).blockers())
                .extracting(HomepageValidationIssue::code).contains("CORE_SCENE_ORDER_VIOLATION");

        // Disabling a core scene -> blocked
        List<HomepageSceneConfig> disabledCore = new ArrayList<>(defaultScenes);
        HomepageSceneConfig w = HomepageDefaultsFactory.defaultScene(HomepageSceneKey.WIKI);
        disabledCore.set(3, new HomepageSceneConfig(
                w.sceneIdKey(), false, false, w.adminName(), w.navLabel(), w.ctaDestination(),
                null, null, null, null, false, null, null, false, null, null,
                w.focalDesktopX(), w.focalDesktopY(), w.focalMobileX(), w.focalMobileY(),
                w.contentDesktopX(), w.contentDesktopY(), w.contentMobileX(), w.contentMobileY(),
                w.heading(), w.subtitle(), w.tagline(), w.description(), w.ctaLabel(), w.copyrightLine(), w.altText(),
                null, null, null, null
        ));
        assertThat(HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, disabledCore)).blockers())
                .extracting(HomepageValidationIssue::code).contains("CORE_SCENE_CANNOT_BE_DISABLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://evil.example.com",
            "http://example.com",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "/comics",
            "/admin/homepage"
    })
    @DisplayName("D6-3: Rejects external URLs, executable schemes, and unimplemented routes on custom scene CTA destination")
    void rejectsDisallowedCustomSceneDestinations(String unsafeDestination) {
        List<HomepageSceneConfig> scenes = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        scenes.add(scenes.size() - 1, HomepageDefaultsFactory.defaultCustomScene(
                "CUSTOM_DEADBEEF0001", "Truyện tranh", "Truyện tranh",
                "Truyện tranh", "Mô tả hợp lệ", null, null, "Xem ngay", unsafeDestination
        ));

        HomepageValidationResult res = HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, scenes));
        assertThat(res.isValid()).isFalse();
        assertThat(res.blockers()).extracting(HomepageValidationIssue::code).contains("DISALLOWED_CTA_DESTINATION");
    }

    @Test
    @DisplayName("D6-4: Validates all 10 text-motion presets, bounds, easings, replay modes, and rejects custom motion on FOOTER")
    void validatesTextMotionPresetsBoundsAndFooterProhibition() {
        for (HomepageMotionPreset preset : HomepageMotionPreset.values()) {
            List<HomepageSceneConfig> scenes = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
            HomepageSceneConfig hero = scenes.get(0).withMotion(
                    new HomepageTextMotionConfig(preset.name(), 1000, 200, 40, HomepageMotionEasing.CINEMATIC.name(), HomepageMotionReplayMode.ONCE_PER_PAGE.name()),
                    new HomepageTextMotionConfig(preset.name(), 600, 0, 24, HomepageMotionEasing.EASE_OUT.name(), HomepageMotionReplayMode.EVERY_ENTRY.name())
            );
            scenes.set(0, hero);
            assertThat(HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, scenes)).isValid())
                    .as("Preset %s should be valid", preset)
                    .isTrue();
        }

        // Out-of-bounds motion parameters + FOOTER custom motion -> rejected
        List<HomepageSceneConfig> invalid = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        invalid.set(0, invalid.get(0).withMotion(
                new HomepageTextMotionConfig("UNKNOWN_FX", 150, 900, 120, "BOUNCE", "ALWAYS"),
                new HomepageTextMotionConfig("FADE_UP", 2500, -10, -5, "EASE_OUT", "EVERY_ENTRY")
        ));
        invalid.set(5, invalid.get(5).withMotion(
                new HomepageTextMotionConfig("FADE_IN", 800, 0, 0, "EASE_OUT", "EVERY_ENTRY"),
                null
        ));

        HomepageValidationResult res = HomepageConfigurationValidator.validateForDraftSave(new HomepageConfigurationPayload(3, invalid));
        assertThat(res.isValid()).isFalse();
        assertThat(res.blockers()).extracting(HomepageValidationIssue::code).contains(
                "INVALID_MOTION_PRESET",
                "INVALID_MOTION_EASING",
                "INVALID_MOTION_REPLAY_MODE",
                "MOTION_DURATION_OUT_OF_RANGE",
                "MOTION_DELAY_OUT_OF_RANGE",
                "MOTION_DISTANCE_OUT_OF_RANGE",
                "FOOTER_MOTION_FORBIDDEN"
        );
    }

    @Test
    @DisplayName("D6-5: JSON codec reads legacy v2 6-scene JSON and round-trips v3 ordered custom scenes + motion + refs")
    void jsonCodecBackwardCompatibilityAndV3RoundTrip() {
        // 1. Legacy v2 map-only payload (no orderedScenes, no motionDesktop/motionMobile, no custom scenes)
        String legacyV2Json = "{\"schemaVersion\":2,\"scenes\":{"
                + "\"HERO\":{\"focalDesktopX\":50,\"focalDesktopY\":48,\"focalMobileX\":50,\"focalMobileY\":42,\"contentDesktopX\":50,\"contentDesktopY\":6,\"contentMobileX\":50,\"contentMobileY\":96,\"heading\":\"Kiếm Lai\",\"subtitle\":\"Universe\",\"tagline\":\"Nhất kiếm, khai thiên.\",\"ctaLabel\":\"Khám phá\",\"altText\":\"Hero\"},"
                + "\"NOVEL\":{\"focalDesktopX\":64,\"focalDesktopY\":46,\"focalMobileX\":50,\"focalMobileY\":22,\"contentDesktopX\":0,\"contentDesktopY\":50,\"contentMobileX\":0,\"contentMobileY\":96,\"heading\":\"Tiểu thuyết\",\"description\":\"Mô tả\",\"ctaLabel\":\"Đọc\",\"altText\":\"Novel\"},"
                + "\"SCREEN\":{\"focalDesktopX\":92,\"focalDesktopY\":34,\"focalMobileX\":50,\"focalMobileY\":8,\"contentDesktopX\":100,\"contentDesktopY\":50,\"contentMobileX\":0,\"contentMobileY\":96,\"heading\":\"Phim\",\"description\":\"Mô tả\",\"ctaLabel\":\"Xem\",\"altText\":\"Screen\"},"
                + "\"WIKI\":{\"focalDesktopX\":56,\"focalDesktopY\":36,\"focalMobileX\":50,\"focalMobileY\":24,\"contentDesktopX\":0,\"contentDesktopY\":94,\"contentMobileX\":0,\"contentMobileY\":96,\"heading\":\"Wiki\",\"description\":\"Mô tả\",\"ctaLabel\":\"Wiki\",\"altText\":\"Wiki\"},"
                + "\"COMMUNITY\":{\"focalDesktopX\":54,\"focalDesktopY\":32,\"focalMobileX\":50,\"focalMobileY\":34,\"contentDesktopX\":0,\"contentDesktopY\":94,\"contentMobileX\":0,\"contentMobileY\":96,\"heading\":\"Cộng đồng\",\"description\":\"Mô tả\",\"ctaLabel\":\"Tham gia\",\"altText\":\"Comm\"},"
                + "\"FOOTER\":{\"focalDesktopX\":50,\"focalDesktopY\":42,\"focalMobileX\":50,\"focalMobileY\":42,\"heading\":\"Kiếm Lai Universe\",\"tagline\":\"Nhất kiếm\",\"description\":\"Desc\",\"copyrightLine\":\"© KL\",\"altText\":\"\"}"
                + "}}";

        HomepageConfigurationPayload v2 = codec.deserialize(legacyV2Json);
        assertThat(v2.orderedScenes()).hasSize(6);
        assertThat(v2.orderedScenes()).extracting(HomepageSceneConfig::sceneIdKey)
                .containsExactly("HERO", "NOVEL", "SCREEN", "WIKI", "COMMUNITY", "FOOTER");
        assertThat(v2.scene(HomepageSceneKey.HERO).motionDesktop()).isNull();
        assertThat(v2.scene(HomepageSceneKey.HERO).effectiveDesktopMotion()).isNull();

        // 2. Schema v3 with custom scene between NOVEL & SCREEN + pinned media + independent motion
        UUID customImgId = UUID.randomUUID();
        UUID customImgVer = UUID.randomUUID();
        List<HomepageSceneConfig> v3Scenes = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        HomepageSceneConfig custom = new HomepageSceneConfig(
                "CUSTOM_C011C011C011", true, true, "Truyện tranh", "Truyện tranh", null,
                customImgId, customImgVer, customImgId, customImgVer,
                false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Truyện tranh", "Sắp ra mắt", "Nét vẽ thủy mặc", "Chuyển thể truyện tranh Kiếm Lai.",
                null, null, "Ảnh bìa truyện tranh",
                null, null,
                new HomepageTextMotionConfig("STAGGER_REVEAL", 1200, 150, 36, "CINEMATIC", "ONCE_PER_PAGE"),
                new HomepageTextMotionConfig("BLUR_REVEAL", 800, 0, 16, "EASE_OUT", "EVERY_ENTRY")
        );
        v3Scenes.add(2, custom);

        HomepageConfigurationPayload originalV3 = new HomepageConfigurationPayload(3, v3Scenes);
        String serialized = codec.serialize(originalV3);
        HomepageConfigurationPayload restoredV3 = codec.deserialize(serialized);

        assertThat(restoredV3.orderedScenes()).extracting(HomepageSceneConfig::sceneIdKey)
                .containsExactly("HERO", "NOVEL", "CUSTOM_C011C011C011", "SCREEN", "WIKI", "COMMUNITY", "FOOTER");
        HomepageSceneConfig restoredCustom = restoredV3.sceneByKey("CUSTOM_C011C011C011");
        assertThat(restoredCustom).isNotNull();
        assertThat(restoredCustom.domId()).isEqualTo("sceneCustom_C011C011C011");
        assertThat(restoredCustom.motionDesktop().preset()).isEqualTo("STAGGER_REVEAL");
        assertThat(restoredCustom.motionMobile().preset()).isEqualTo("BLUR_REVEAL");
        assertThat(restoredV3.extractAssetVersionRefs())
                .anySatisfy(ref -> {
                    assertThat(ref.sceneKey()).isEqualTo("CUSTOM_C011C011C011");
                    assertThat(ref.mediaAssetId()).isEqualTo(customImgId);
                    assertThat(ref.mediaVersionId()).isEqualTo(customImgVer);
                });
    }

    @Test
    @DisplayName("D6-6: Public snapshot maps enabled custom scenes in order, omits hidden custom scenes, and preserves CLOSE01 no-manual-approval policy")
    void publicSnapshotMappingRespectsOrderEnabledStateAndClose01Policy() {
        List<HomepageSceneConfig> scenes = new ArrayList<>();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaMap = new HashMap<>();
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsMap = new HashMap<>();

        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            UUID dId = UUID.randomUUID(), dVer = UUID.randomUUID();
            UUID mId = UUID.randomUUID(), mVer = UUID.randomUUID();
            scenes.add(new HomepageSceneConfig(
                    key, dId, dVer, mId, mVer,
                    false, null, null, false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
            mediaMap.put(HomepageAssetVersionKey.of(dId, dVer), eligibleImageInfo(dId, dVer, "d.webp"));
            mediaMap.put(HomepageAssetVersionKey.of(mId, mVer), eligibleImageInfo(mId, mVer, "m.webp"));
            // PENDING_RIGHTS allowed without manual approval (CLOSE01 policy)
            rightsMap.put(HomepageAssetVersionKey.of(dId, dVer), HomepageRightsStatus.PENDING_RIGHTS);
            rightsMap.put(HomepageAssetVersionKey.of(mId, mVer), HomepageRightsStatus.PENDING_RIGHTS);
        }

        UUID cId = UUID.randomUUID(), cVer = UUID.randomUUID();
        mediaMap.put(HomepageAssetVersionKey.of(cId, cVer), eligibleImageInfo(cId, cVer, "comics.webp"));
        rightsMap.put(HomepageAssetVersionKey.of(cId, cVer), HomepageRightsStatus.PENDING_RIGHTS);

        HomepageSceneConfig enabledCustom = new HomepageSceneConfig(
                "CUSTOM_AA11BB22CC33", true, true, "Truyện tranh", "Truyện tranh", null,
                cId, cVer, cId, cVer, false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Truyện tranh", "Sắp ra mắt", null, "Thế giới Kiếm Lai phiên bản truyện tranh.",
                null, null, "Minh họa truyện tranh",
                null, null,
                new HomepageTextMotionConfig("ZOOM_IN", 900, 100, 0, "CINEMATIC", "ONCE_PER_PAGE"),
                null
        );
        HomepageSceneConfig hiddenCustom = new HomepageSceneConfig(
                "CUSTOM_FF99EE88DD77", true, false, "Bản nháp ẩn", "Ẩn", null,
                null, null, null, null, false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Chưa sẵn sàng", null, null, "Đang soạn.", null, null, "Alt",
                null, null, null, null
        );

        // Insert enabled custom right after HERO (index 1), hidden custom before FOOTER
        scenes.add(1, enabledCustom);
        scenes.add(scenes.size() - 1, hiddenCustom);

        HomepageConfigurationPayload payload = new HomepageConfigurationPayload(3, scenes);
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 5, HomepageRevisionStatus.PUBLISHED, payload,
                "Add Comics scene", null, Instant.now(), null, Instant.now(), null
        );

        PublicHomepageSnapshotDTO snapshot = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev, mediaMap, rightsMap
        );
        assertThat(snapshot.usingBuiltInDefaults()).isFalse();
        assertThat(snapshot.orderedScenes()).hasSize(7); // 6 core + 1 enabled custom (hidden excluded!)
        assertThat(snapshot.orderedScenes()).extracting(PublicHomepageSceneDTO::sceneId)
                .containsExactly("sceneHero", "sceneCustom_AA11BB22CC33", "sceneNovel", "sceneScreen", "sceneWiki", "sceneCommunity", "sceneFooter");
        assertThat(snapshot.secondSceneId()).isEqualTo("sceneCustom_AA11BB22CC33");
        PublicHomepageSceneDTO comicsDto = snapshot.orderedScenes().get(1);
        assertThat(comicsDto.custom()).isTrue();
        assertThat(comicsDto.ctaHref()).isNull(); // Coming soon -> no broken link!
        assertThat(comicsDto.motionDesktop().preset()).isEqualTo(HomepageMotionPreset.ZOOM_IN);

        // Revoking the enabled custom scene's artwork MUST fail closed to built-in defaults
        rightsMap.put(HomepageAssetVersionKey.of(cId, cVer), HomepageRightsStatus.REVOKED);
        PublicHomepageSnapshotDTO revokedFallback = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev, mediaMap, rightsMap
        );
        assertThat(revokedFallback.usingBuiltInDefaults()).isTrue();
    }

    @Test
    @DisplayName("D6-7: GetAdminHomepageStateUseCase hydrates distinct pinned versions of the same MediaAsset into referencedMediaByVersion")
    void adminStateHydratesExactVersionKeyedMediaWithoutSubstitution() {
        UUID sharedAssetId = UUID.randomUUID();
        UUID ver1Id = UUID.randomUUID();
        UUID ver2Id = UUID.randomUUID();

        List<HomepageSceneConfig> draftScenes = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        HomepageSceneConfig h = draftScenes.get(0);
        draftScenes.set(0, new HomepageSceneConfig(
                HomepageSceneKey.HERO,
                sharedAssetId, ver1Id,
                sharedAssetId, ver2Id,
                false, null, null, false, null, null,
                h.focalDesktopX(), h.focalDesktopY(), h.focalMobileX(), h.focalMobileY(),
                h.contentDesktopX(), h.contentDesktopY(), h.contentMobileX(), h.contentMobileY(),
                h.heading(), h.subtitle(), h.tagline(), null, h.ctaLabel(), null, h.altText(),
                null, null
        ));
        HomepageConfigurationPayload draftPayload = new HomepageConfigurationPayload(3, draftScenes);
        UUID draftRevId = UUID.randomUUID();
        HomepageRevision draftRev = new HomepageRevision(
                draftRevId, 0, HomepageRevisionStatus.DRAFT, draftPayload, null, null, Instant.now(), null, null, null
        );

        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);

        when(repo.findState()).thenReturn(Optional.of(new HomepageConfigState("DEFAULT", null, draftRevId, 2L, Instant.now(), null)));
        when(repo.findRevisionById(draftRevId)).thenReturn(Optional.of(draftRev));
        when(repo.findPublishedAndRetainedHistory(11)).thenReturn(List.of());
        when(mediaGateway.inspectPinnedRefs(anyCollection())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(sharedAssetId, ver1Id), eligibleImageInfo(sharedAssetId, ver1Id, "hero-v1.jpg"),
                HomepageAssetVersionKey.of(sharedAssetId, ver2Id), eligibleImageInfo(sharedAssetId, ver2Id, "hero-v2.jpg")
        ));
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of());

        GetAdminHomepageStateUseCase useCase = new GetAdminHomepageStateUseCase(repo, mediaGateway, rightsRepo);
        AdminHomepageOverviewDTO overview = useCase.execute();

        AdminHomepageMediaCandidateDTO v1Dto = overview.referencedMediaByVersion().get(sharedAssetId + ":" + ver1Id);
        AdminHomepageMediaCandidateDTO v2Dto = overview.referencedMediaByVersion().get(sharedAssetId + ":" + ver2Id);
        assertThat(v1Dto).isNotNull();
        assertThat(v2Dto).isNotNull();
        assertThat(v1Dto.originalFilename()).isEqualTo("hero-v1.jpg");
        assertThat(v2Dto.originalFilename()).isEqualTo("hero-v2.jpg");
        assertThat(v1Dto.publicDeliveryUrl()).isNotEqualTo(v2Dto.publicDeliveryUrl());
        assertThat(overview.maxCustomScenes()).isEqualTo(HomepageConfigurationPayload.MAX_CUSTOM_SCENES);
        assertThat(overview.allowedDestinations()).isNotEmpty();
    }

    @Test
    @DisplayName("D6-8: UploadHomepageVideoUseCase accepts Desktop & Mobile MP4 for custom scene keys and rejects FOOTER")
    void customSceneSupportsDesktopAndMobileDecorativeVideoUpload() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, probe);

        byte[] fakeMp4 = new byte[32];
        fakeMp4[4] = 'f'; fakeMp4[5] = 't'; fakeMp4[6] = 'y'; fakeMp4[7] = 'p';
        fakeMp4[8] = 'i'; fakeMp4[9] = 's'; fakeMp4[10] = 'o'; fakeMp4[11] = 'm';

        when(probe.probe(any())).thenReturn(new HomepageVideoProbePort.HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 720, 1280, 5.0d, 1_500_000L
        ));
        UUID vidId = UUID.randomUUID(), vidVer = UUID.randomUUID();
        when(gateway.uploadHomepageVideo(any(), anyLong(), anyString(), anyString())).thenReturn(
                new HomepageMediaAssetInfo(
                        vidId, vidVer, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                        "comics-mobile.mp4", "video/mp4", 32L,
                        "https://home-media.kiemlaiuni.com/homepage/videos/comics.mp4",
                        null, false
                )
        );

        AdminHomepageMediaCandidateDTO uploaded = useCase.executeForScene(
                new ByteArrayInputStream(fakeMp4), fakeMp4.length, "video/mp4", "comics-mobile.mp4",
                "CUSTOM_1234567890AB", HomepageMediaSlotKey.MOBILE_VIDEO, true
        );
        assertThat(uploaded.assetId()).isEqualTo(vidId);
        assertThat(uploaded.publishEligible()).isTrue();

        assertThatThrownBy(() -> useCase.executeForScene(
                new ByteArrayInputStream(fakeMp4), fakeMp4.length, "video/mp4", "footer.mp4",
                "FOOTER", HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("CLOSE01-F02: HomepageTextMotionConfig normalization matches JS defaults (1000/0/32) and preserves explicit zero")
    void motionConfigJavaNormalizationMatchesSharedContractDefaultsAndExplicitZero() {
        HomepageTextMotionConfig fromNulls = new HomepageTextMotionConfig(
                "FADE_UP", null, null, null, null, null
        ).normalized();
        assertThat(fromNulls.preset()).isEqualTo("FADE_UP");
        assertThat(fromNulls.durationMs()).isEqualTo(1000);
        assertThat(fromNulls.delayMs()).isEqualTo(0);
        assertThat(fromNulls.distancePx()).isEqualTo(32);
        assertThat(fromNulls.easing()).isEqualTo("EASE_OUT");
        assertThat(fromNulls.replayMode()).isEqualTo("EVERY_ENTRY");

        HomepageTextMotionConfig explicitZero = new HomepageTextMotionConfig(
                "FADE_UP", 600, 0, 0, "LINEAR", "ONCE_PER_PAGE"
        ).normalized();
        assertThat(explicitZero.durationMs()).isEqualTo(600);
        assertThat(explicitZero.delayMs()).isEqualTo(0);
        assertThat(explicitZero.distancePx()).isEqualTo(0);
        assertThat(explicitZero.easing()).isEqualTo("LINEAR");
        assertThat(explicitZero.replayMode()).isEqualTo("ONCE_PER_PAGE");
    }

    @Test
    @DisplayName("CLOSE02-E7: SaveHomepageDraftUseCase preserves custom scenes, ordering, and Desktop/Mobile text motion (including explicit 0)")
    void saveDraftPreservesCustomScenesOrderingAndTextMotion() {
        List<HomepageSceneConfig> scenes = new ArrayList<>(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        HomepageSceneConfig heroWithMotion = scenes.get(0).withMotion(
                new HomepageTextMotionConfig("FADE_UP", 800, 0, 0, "CINEMATIC", "ONCE_PER_PAGE"),
                new HomepageTextMotionConfig("SLIDE_RIGHT", 700, 100, 24, "EASE_OUT", "EVERY_ENTRY")
        );
        scenes.set(0, heroWithMotion);
        HomepageSceneConfig customComics = new HomepageSceneConfig(
                "CUSTOM_112233445566", true, true, "Truyện Tranh", "Truyện Tranh", "/novel",
                null, null, null, null,
                false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Truyện Tranh Kiếm Lai", "Minh họa", null, "Thế giới truyện tranh đang mở ra.", "Khám phá", null, "Ảnh truyện tranh",
                null, null,
                new HomepageTextMotionConfig("ZOOM_IN", 900, 50, 0, "EASE_IN_OUT", "EVERY_ENTRY"),
                new HomepageTextMotionConfig("FADE_IN", 650, 0, 0, "LINEAR", "ONCE_PER_PAGE")
        );
        scenes.add(2, customComics);

        HomepageConfigurationPayload input = new HomepageConfigurationPayload(3, scenes);
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(anyCollection())).thenReturn(Map.of());
        when(repo.findStateForUpdate()).thenReturn(Optional.empty());
        final HomepageRevision[] captured = new HomepageRevision[1];
        when(repo.saveRevision(any())).thenAnswer(inv -> {
            captured[0] = inv.getArgument(0);
            return captured[0];
        });
        when(repo.saveState(any())).thenAnswer(inv -> inv.getArgument(0));

        com.universe.homepage.application.usecase.SaveHomepageDraftUseCase useCase =
                new com.universe.homepage.application.usecase.SaveHomepageDraftUseCase(
                        repo, mediaGateway, UUID::randomUUID, Instant::now
                );
        useCase.execute(new com.universe.homepage.application.dto.SaveHomepageDraftCommand(0L, input, "Test custom + motion", UUID.randomUUID()));

        assertThat(captured[0]).isNotNull();
        HomepageConfigurationPayload saved = captured[0].payload();
        assertThat(saved.orderedScenes()).hasSize(7);
        assertThat(saved.orderedScenes().get(2).sceneIdKey()).isEqualTo("CUSTOM_112233445566");
        assertThat(saved.orderedScenes().get(2).adminName()).isEqualTo("Truyện Tranh");
        assertThat(saved.orderedScenes().get(2).motionDesktop().preset()).isEqualTo("ZOOM_IN");
        assertThat(saved.orderedScenes().get(2).motionMobile().preset()).isEqualTo("FADE_IN");
        assertThat(saved.orderedScenes().get(0).motionDesktop().delayMs()).isEqualTo(0);
        assertThat(saved.orderedScenes().get(0).motionDesktop().distancePx()).isEqualTo(0);
        assertThat(saved.orderedScenes().get(0).motionMobile().preset()).isEqualTo("SLIDE_RIGHT");
    }

    private static HomepageMediaAssetInfo eligibleImageInfo(UUID assetId, UUID versionId, String filename) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                filename, "image/webp", 120_000L,
                "https://res.cloudinary.com/demo/image/upload/kiemlai/homepage/" + versionId + ".webp",
                "https://res.cloudinary.com/demo/image/upload/w_600/kiemlai/homepage/" + versionId + ".webp",
                false
        );
    }
}
