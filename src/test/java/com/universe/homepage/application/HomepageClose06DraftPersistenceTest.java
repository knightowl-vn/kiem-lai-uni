package com.universe.homepage.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort.ExtractedPoster;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.usecase.GenerateHomepageVideoPosterUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageScrimDTO;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.dto.PublicHomepageTextBackdropDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageScrimConfig;
import com.universe.homepage.domain.HomepageTextBackdropConfig;
import com.universe.homepage.domain.HomepageTextMotionConfig;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.infrastructure.media.HomepageMediaGatewayAdapter;
import com.universe.homepage.infrastructure.persistence.HomepagePayloadJsonCodec;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2C-CLOSE06 comprehensive regression suite:
 * 1. Actual {@link SaveHomepageDraftUseCase} provenance & scrim persistence (reproduced pre-fix failure).
 * 2. Exact historical pinned video version retrieval (never silently substituting a newer current version).
 * 3. Poster reuse eligibility, explicit REVOKED exclusion, truthful timestamp (never fabricating 0ms),
 *    and concurrent single-flight upload deduplication.
 * 4. Scrim overlay domain validation, Public snapshot mapping, Desktop/Mobile independence,
 *    and Mobile 390x844 oversized white lower scrim regression guard.
 */
@ExtendWith(MockitoExtension.class)
class HomepageClose06DraftPersistenceTest {

    private static final byte[] FAKE_JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};

    @TempDir
    Path tempDir;

    @Mock
    private HomepageConfigurationRepositoryPort repository;
    @Mock
    private HomepageMediaGatewayPort mediaGateway;
    @Mock
    private HomepageMediaRightsRepositoryPort rightsRepository;
    @Mock
    private HomepageVideoProbePort videoProbePort;
    @Mock
    private HomepageVideoPosterPort videoPosterPort;

    private static HomepageMediaAssetInfo imageAsset(UUID assetId, UUID versionId, String filename) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                filename, "image/jpeg", 42_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/" + filename,
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/" + filename,
                false
        );
    }

    @Test
    @DisplayName("CLOSE06-1: SaveHomepageDraftUseCase preserves desktop AUTO, mobile EXPLICIT, MANUAL, null provenance, scrim Desktop/Mobile, exact versions, custom scenes, and text motion")
    void saveDraftPreservesAllPosterProvenanceTypesScrimExactVersionsCustomScenesAndMotion() {
        UUID actorId = UUID.randomUUID();
        UUID draftRevId = UUID.randomUUID();
        UUID heroDeskImg = UUID.randomUUID();
        UUID heroDeskImgVer = UUID.randomUUID();
        UUID heroDeskVid = UUID.randomUUID();
        UUID heroDeskVidVer = UUID.randomUUID();
        UUID novelMobImg = UUID.randomUUID();
        UUID novelMobImgVer = UUID.randomUUID();
        UUID novelMobVid = UUID.randomUUID();
        UUID novelMobVidVer = UUID.randomUUID();
        UUID screenDeskImg = UUID.randomUUID();
        UUID screenDeskImgVer = UUID.randomUUID();
        UUID customDeskImg = UUID.randomUUID();
        UUID customDeskImgVer = UUID.randomUUID();

        HomepagePosterProvenance heroAutoProv = HomepagePosterProvenance.autoVideoFrame(heroDeskVid, heroDeskVidVer, 1000);
        HomepagePosterProvenance novelExplicitProv = HomepagePosterProvenance.explicitVideoFrame(novelMobVid, novelMobVidVer, 2500);
        HomepagePosterProvenance screenManualProv = HomepagePosterProvenance.manual();
        HomepageTextMotionConfig customMotion = new HomepageTextMotionConfig("FADE_UP", 900, 100, 28, "EASE_OUT", "EVERY_ENTRY");
        HomepageScrimConfig heroDeskScrim = new HomepageScrimConfig(true, "#1A2233", 45, "TOP", 32, 75, 5);
        HomepageScrimConfig novelMobScrim = new HomepageScrimConfig(false, "#0C1018", 0, "BOTTOM", 35, 70, 0);

        HomepageConfigurationPayload defaults = HomepageDefaultsFactory.defaultPayload();
        List<HomepageSceneConfig> scenes = new ArrayList<>();
        for (HomepageSceneConfig s : defaults.orderedScenes()) {
            if ("HERO".equals(s.sceneIdKey())) {
                scenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        heroDeskImg, heroDeskImgVer, s.mobileImageAssetId(), s.mobileImageVersionId(),
                        true, heroDeskVid, heroDeskVidVer, false, null, null,
                        42, 38, s.focalMobileX(), s.focalMobileY(),
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                        heroAutoProv, null,
                        heroDeskScrim, null
                ));
            } else if ("NOVEL".equals(s.sceneIdKey())) {
                scenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        s.desktopImageAssetId(), s.desktopImageVersionId(), novelMobImg, novelMobImgVer,
                        false, null, null, true, novelMobVid, novelMobVidVer,
                        s.focalDesktopX(), s.focalDesktopY(), 55, 30,
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                        null, novelExplicitProv,
                        null, novelMobScrim
                ));
            } else if ("SCREEN".equals(s.sceneIdKey())) {
                scenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        screenDeskImg, screenDeskImgVer, s.mobileImageAssetId(), s.mobileImageVersionId(),
                        false, null, null, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                        screenManualProv, null,
                        null, null
                ));
            } else {
                scenes.add(s);
            }
        }
        HomepageSceneConfig customComics = new HomepageSceneConfig(
                "CUSTOM_COMICS01", true, true, "Truyện tranh", "Truyện tranh", "/novel",
                customDeskImg, customDeskImgVer, null, null,
                false, null, null, false, null, null,
                48, 44, 50, 45, 24, 52, 50, 66,
                "Truyện tranh Kiếm Lai", "BỘ SƯU TẬP", "Họa quyển", "Khám phá nét vẽ thủy mặc", "Xem ngay", null, "Minh họa truyện tranh",
                null, null, customMotion, customMotion,
                null, null,
                new HomepageScrimConfig(true, "#2D1B4E", 60, "BOTTOM", 40, 80, 0), null
        );
        scenes.add(scenes.size() - 1, customComics);

        HomepageConfigurationPayload inputPayload = new HomepageConfigurationPayload(
                HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenes
        );

        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(heroDeskImg, heroDeskImgVer), imageAsset(heroDeskImg, heroDeskImgVer, "hero-p.jpg")
        ));
        when(repository.findStateForUpdate()).thenReturn(Optional.empty());
        when(repository.saveState(any())).thenAnswer(inv -> inv.getArgument(0));

        IdGeneratorPort idGen = () -> draftRevId;
        ClockPort clock = () -> Instant.parse("2026-12-16T15:00:00Z");
        SaveHomepageDraftUseCase useCase = new SaveHomepageDraftUseCase(repository, mediaGateway, idGen, clock);

        useCase.execute(new SaveHomepageDraftCommand(0L, inputPayload, "Lưu thử CLOSE06", actorId));

        ArgumentCaptor<HomepageRevision> savedCaptor = ArgumentCaptor.forClass(HomepageRevision.class);
        verify(repository).saveRevision(savedCaptor.capture());
        HomepageConfigurationPayload saved = savedCaptor.getValue().payload();

        // 1. Provenance & exact versions preserved
        assertThat(saved.scene(HomepageSceneKey.HERO).desktopPosterProvenance()).isEqualTo(heroAutoProv);
        assertThat(saved.scene(HomepageSceneKey.HERO).mobilePosterProvenance()).isNull();
        assertThat(saved.scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(heroDeskImgVer);
        assertThat(saved.scene(HomepageSceneKey.HERO).desktopVideoVersionId()).isEqualTo(heroDeskVidVer);
        assertThat(saved.scene(HomepageSceneKey.HERO).scrimDesktop()).isEqualTo(heroDeskScrim);
        assertThat(saved.scene(HomepageSceneKey.HERO).scrimMobile()).isNull();

        assertThat(saved.scene(HomepageSceneKey.NOVEL).mobilePosterProvenance()).isEqualTo(novelExplicitProv);
        assertThat(saved.scene(HomepageSceneKey.NOVEL).desktopPosterProvenance()).isNull();
        assertThat(saved.scene(HomepageSceneKey.NOVEL).mobileImageVersionId()).isEqualTo(novelMobImgVer);
        assertThat(saved.scene(HomepageSceneKey.NOVEL).mobileVideoVersionId()).isEqualTo(novelMobVidVer);
        assertThat(saved.scene(HomepageSceneKey.NOVEL).scrimDesktop()).isNull();
        assertThat(saved.scene(HomepageSceneKey.NOVEL).scrimMobile()).isEqualTo(novelMobScrim);

        assertThat(saved.scene(HomepageSceneKey.SCREEN).desktopPosterProvenance()).isEqualTo(screenManualProv);
        assertThat(saved.scene(HomepageSceneKey.WIKI).desktopPosterProvenance()).isNull();

        HomepageSceneConfig savedCustom = saved.sceneByKey("CUSTOM_COMICS01");
        assertThat(savedCustom).isNotNull();
        assertThat(savedCustom.desktopImageVersionId()).isEqualTo(customDeskImgVer);
        assertThat(savedCustom.motionDesktop()).isEqualTo(customMotion);
        assertThat(savedCustom.scrimDesktop().color()).isEqualTo("#2D1B4E");

        // 2. JSON serialize & reload round-trip preserves provenance + scrim identically
        HomepagePayloadJsonCodec codec = new HomepagePayloadJsonCodec(new ObjectMapper());
        HomepageConfigurationPayload reloaded = codec.deserialize(codec.serialize(saved));
        assertThat(reloaded.scene(HomepageSceneKey.HERO).desktopPosterProvenance()).isEqualTo(heroAutoProv);
        assertThat(reloaded.scene(HomepageSceneKey.HERO).scrimDesktop()).isEqualTo(heroDeskScrim);
        assertThat(reloaded.scene(HomepageSceneKey.NOVEL).mobilePosterProvenance()).isEqualTo(novelExplicitProv);
        assertThat(reloaded.scene(HomepageSceneKey.NOVEL).scrimMobile()).isEqualTo(novelMobScrim);
        assertThat(reloaded.scene(HomepageSceneKey.SCREEN).desktopPosterProvenance()).isEqualTo(screenManualProv);
        assertThat(reloaded.scene(HomepageSceneKey.WIKI).desktopPosterProvenance()).isNull();
        assertThat(reloaded.sceneByKey("CUSTOM_COMICS01").scrimDesktop().color()).isEqualTo("#2D1B4E");
    }

    @Test
    @DisplayName("CLOSE06-2: Historical pinned video version streams exact v1 when current has advanced to v2, and fails explicitly without substituting v2 if v1 snapshot is unavailable")
    void historicalPinnedVideoVersionNeverSilentlySubstitutesCurrentVersion() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID v1Id = UUID.randomUUID();
        UUID v2Id = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-16T15:00:00Z");

        MediaVersionDTO v1Dto = new MediaVersionDTO(v1Id, assetId, 1, "https://home-media.kiemlaiuni.com/homepage/videos/v1", "video/mp4", 100L, "v1.mp4", now);
        MediaVersionDTO v2Dto = new MediaVersionDTO(v2Id, assetId, 2, "https://home-media.kiemlaiuni.com/homepage/videos/v2", "video/mp4", 200L, "v2.mp4", now);
        MediaAssetDetailDTO detailAtV2 = new MediaAssetDetailDTO(
                assetId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE,
                2, now, now, v2Dto
        );

        MediaContract mediaContract = mock(MediaContract.class);
        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(detailAtV2));
        when(mediaContract.getAssetVersion(assetId, v1Id)).thenReturn(Optional.of(v1Dto));
        when(mediaContract.resolvePublicDecorativeVideoVersionDeliveryUrl(assetId, v1Id))
                .thenReturn(Optional.of("https://home-media.kiemlaiuni.com/homepage/videos/v1"));

        // Case A: MediaContract provides exact historical v1 snapshot -> opens exact v1 binary (NOT v2!)
        when(mediaContract.getVersionSnapshot(assetId, v1Id)).thenReturn(Optional.of(
                new MediaAssetVersionSnapshotDTO(assetId, 1, "hash-v1-sha256", "video/mp4", 12L, "v1.mp4")
        ));
        byte[] v1Bytes = new byte[]{0, 0, 0, 12, 'f', 't', 'y', 'p', 'v', '1', 'o', 'k'};
        when(mediaContract.openVersionContent(new MediaAssetVersionReferenceDTO(assetId, 1, "hash-v1-sha256")))
                .thenReturn(new MediaAssetVersionContentDTO(assetId, 1, "hash-v1-sha256", "video/mp4", v1Bytes.length, new ByteArrayInputStream(v1Bytes)));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, () -> now);
        Path downloaded = adapter.downloadAuthoritativeVideoToTempFile(assetId, v1Id, 1_000_000L);
        try {
            assertThat(Files.readAllBytes(downloaded)).isEqualTo(v1Bytes);
        } finally {
            Files.deleteIfExists(downloaded);
        }
        verify(mediaContract).openVersionContent(new MediaAssetVersionReferenceDTO(assetId, 1, "hash-v1-sha256"));

        // Case B: Historical v1 snapshot unavailable while current is v2 -> fails explicitly in Vietnamese, NEVER opens v2!
        when(mediaContract.getVersionSnapshot(assetId, v1Id)).thenReturn(Optional.empty());
        when(mediaContract.getCurrentVersionSnapshot(assetId)).thenReturn(Optional.of(
                new MediaAssetVersionSnapshotDTO(assetId, 2, "hash-v2-sha256", "video/mp4", 200L, "v2.mp4")
        ));

        assertThatThrownBy(() -> adapter.downloadAuthoritativeVideoToTempFile(assetId, v1Id, 1_000_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("phiên bản video lịch sử đã ghim (v1)");
    }

    @Test
    @DisplayName("CLOSE06-3: Poster reuse skips REVOKED candidates, preserves truthful nullable timestamp (never fabricating 0ms), and deduplicates concurrent generation requests")
    void posterReuseEnforcesRevocationTruthfulTimestampAndConcurrentSingleFlight() throws Exception {
        UUID videoId = UUID.randomUUID();
        UUID videoVer = UUID.randomUUID();
        UUID revokedPosterId = UUID.randomUUID();
        UUID revokedPosterVer = UUID.randomUUID();
        UUID goodPosterId = UUID.randomUUID();
        UUID goodPosterVer = UUID.randomUUID();
        Path localVideo = Files.write(tempDir.resolve("clip.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});

        // 1. Candidate 1 is REVOKED, candidate 2 is eligible with legacy filename (unknown timestamp) -> skips REVOKED, returns timestampMs == null (NOT 0!)
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto")).thenReturn(List.of(
                imageAsset(revokedPosterId, revokedPosterVer, "clip-poster-1000ms.jpg"),
                imageAsset(goodPosterId, goodPosterVer, "legacy-reused-poster.jpg")
        ));
        when(rightsRepository.findRightsByAssetVersionKeys(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(revokedPosterId, revokedPosterVer), HomepageRightsStatus.REVOKED,
                HomepageAssetVersionKey.of(goodPosterId, goodPosterVer), HomepageRightsStatus.PENDING_RIGHTS
        ));

        GenerateHomepageVideoPosterUseCase useCase = new GenerateHomepageVideoPosterUseCase(
                mediaGateway, videoProbePort, videoPosterPort, rightsRepository
        );
        GenerateHomepageVideoPosterUseCase.VideoPosterResult reused = useCase.generateFromLocalValidatedVideo(
                localVideo, 5.0d, videoId, videoVer, "clip.mp4", null
        );
        assertThat(reused.reusedExisting()).isTrue();
        assertThat(reused.poster().assetId()).isEqualTo(goodPosterId);
        assertThat(reused.provenance().source()).isEqualTo(HomepagePosterProvenance.SOURCE_AUTO_VIDEO_FRAME);
        assertThat(reused.provenance().timestampMs()).isNull(); // Never fabricated 0ms!

        // 2. Deterministic filename timestamp IS preserved accurately when known (1400ms)
        when(mediaGateway.findReusableVideoPosters(videoVer, "auto")).thenReturn(List.of(
                imageAsset(goodPosterId, goodPosterVer, "clip-poster-1400ms.jpg")
        ));
        GenerateHomepageVideoPosterUseCase.VideoPosterResult reusedKnown = useCase.generateFromLocalValidatedVideo(
                localVideo, 5.0d, videoId, videoVer, "clip.mp4", null
        );
        assertThat(reusedKnown.provenance().timestampMs()).isEqualTo(1400);

        // 3. Concurrent requests for same (videoVersionId, "auto") run FFmpeg & upload EXACTLY ONCE (single-flight)
        UUID concurrentVidVer = UUID.randomUUID();
        UUID freshPosterId = UUID.randomUUID();
        UUID freshPosterVer = UUID.randomUUID();
        AtomicReference<HomepageMediaAssetInfo> storedPoster = new AtomicReference<>(null);
        AtomicInteger extractCalls = new AtomicInteger(0);
        AtomicInteger uploadCalls = new AtomicInteger(0);
        CountDownLatch insideExtract = new CountDownLatch(1);

        when(mediaGateway.findReusableVideoPosters(concurrentVidVer, "auto"))
                .thenAnswer(inv -> storedPoster.get() != null ? List.of(storedPoster.get()) : List.of());
        when(videoPosterPort.extractPoster(any(), eq(5.0d), eq(null))).thenAnswer(inv -> {
            extractCalls.incrementAndGet();
            insideExtract.countDown();
            Thread.sleep(250L);
            return new ExtractedPoster(FAKE_JPEG, "image/jpeg", "jpg", 1200, 1280, 720);
        });
        when(mediaGateway.uploadHomepageVideoPoster(any(), anyLong(), anyString(), anyString(), eq(concurrentVidVer), eq("auto")))
                .thenAnswer(inv -> {
                    uploadCalls.incrementAndGet();
                    HomepageMediaAssetInfo created = imageAsset(freshPosterId, freshPosterVer, "clip-poster-1200ms.jpg");
                    storedPoster.set(created);
                    return created;
                });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<GenerateHomepageVideoPosterUseCase.VideoPosterResult> f1 = pool.submit(() ->
                    useCase.generateFromLocalValidatedVideo(localVideo, 5.0d, videoId, concurrentVidVer, "clip.mp4", null));
            assertThat(insideExtract.await(2, TimeUnit.SECONDS)).isTrue();
            Future<GenerateHomepageVideoPosterUseCase.VideoPosterResult> f2 = pool.submit(() ->
                    useCase.generateFromLocalValidatedVideo(localVideo, 5.0d, videoId, concurrentVidVer, "clip.mp4", null));

            GenerateHomepageVideoPosterUseCase.VideoPosterResult r1 = f1.get(5, TimeUnit.SECONDS);
            GenerateHomepageVideoPosterUseCase.VideoPosterResult r2 = f2.get(5, TimeUnit.SECONDS);
            assertThat(extractCalls.get()).isEqualTo(1);
            assertThat(uploadCalls.get()).isEqualTo(1);
            assertThat(r1.reusedExisting()).isFalse();
            assertThat(r2.reusedExisting()).isTrue();
            assertThat(r2.poster().assetId()).isEqualTo(freshPosterId);
            assertThat(r2.provenance().timestampMs()).isEqualTo(1200);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("CLOSE06-4: Scrim validation, Public snapshot mapping, Desktop/Mobile independence, and Mobile 390x844 white-overlay regression guard")
    void scrimValidationSnapshotMappingAndMobileWhiteOverlayRegression() throws Exception {
        // 1. PublicHomepageScrimDTO CSS generation: TOP, BOTTOM, LEFT, RIGHT (CLOSE08C/CLOSE08D UAT-F01: directional gradient only, zero cross-axis mask)
        PublicHomepageScrimDTO bottom = new PublicHomepageScrimDTO(true, "#1E293B", 60, "BOTTOM", 40, 75, 0);
        assertThat(bottom.toCssBackground()).startsWith("linear-gradient(0deg, rgba(30,41,59,0.600)");
        PublicHomepageScrimDTO top = new PublicHomepageScrimDTO(true, "#3B1D5A", 50, "TOP", 35, 100, 10);
        assertThat(top.toCssBackground()).startsWith("linear-gradient(180deg, rgba(59,29,90,0) 0%");
        PublicHomepageScrimDTO left = new PublicHomepageScrimDTO(true, "#0C1018", 50, "LEFT", 45, 67, 0);
        assertThat(left.toCssBackground()).startsWith("linear-gradient(90deg, rgba(12,16,24,0.500) 0%");
        PublicHomepageScrimDTO right = new PublicHomepageScrimDTO(true, "#0C1018", 50, "RIGHT", 45, 100, 15);
        assertThat(right.toCssBackground()).startsWith("linear-gradient(270deg, rgba(12,16,24,0) 0%, rgba(12,16,24,0) 13.0%, rgba(12,16,24,0.500) 15%");
        PublicHomepageScrimDTO off = new PublicHomepageScrimDTO(false, "#FFFFFF", 90, "BOTTOM", 80, 0, 0);
        assertThat(off.toCssBackground()).isEqualTo("none");
        assertThat(HomepageScrimConfig.isValidAnchor("TOP")).isTrue();
        assertThat(HomepageScrimConfig.isValidAnchor("BOTTOM")).isTrue();
        assertThat(HomepageScrimConfig.isValidAnchor("LEFT")).isTrue();
        assertThat(HomepageScrimConfig.isValidAnchor("RIGHT")).isTrue();
        assertThat(HomepageScrimConfig.isValidAnchor("DIAGONAL")).isFalse();

        // 2. Validator rejects invalid hex (CSS injection), invalid anchor, out-of-bounds, and FOOTER scrim
        HomepageConfigurationPayload base = HomepageDefaultsFactory.defaultPayload();
        List<HomepageSceneConfig> invalidScenes = new ArrayList<>(base.orderedScenes());
        HomepageSceneConfig h = invalidScenes.get(0);
        invalidScenes.set(0, new HomepageSceneConfig(
                h.sceneIdKey(), false, true, h.adminName(), h.navLabel(), h.ctaDestination(),
                null, null, null, null, false, null, null, false, null, null,
                50, 48, 50, 42, 50, 18, 50, 76,
                h.heading(), h.subtitle(), h.tagline(), h.description(), h.ctaLabel(), h.copyrightLine(), h.altText(),
                null, null, null, null, null, null,
                new HomepageScrimConfig(true, "red;url(evil)", 150, "DIAGONAL", 99, 50, 50), null
        ));
        HomepageSceneConfig f = invalidScenes.get(invalidScenes.size() - 1);
        invalidScenes.set(invalidScenes.size() - 1, new HomepageSceneConfig(
                f.sceneIdKey(), false, true, f.adminName(), f.navLabel(), f.ctaDestination(),
                null, null, null, null, false, null, null, false, null, null,
                50, 42, 50, 42, null, null, null, null,
                f.heading(), f.subtitle(), f.tagline(), f.description(), f.ctaLabel(), f.copyrightLine(), f.altText(),
                null, null, null, null, null, null,
                new HomepageScrimConfig(true, "#0C1018", 50, "BOTTOM", 35, 70, 0), null
        ));
        HomepageValidationResult invalidRes = HomepageConfigurationValidator.validateForDraftSave(
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, invalidScenes)
        );
        assertThat(invalidRes.isValid()).isFalse();
        assertThat(invalidRes.blockers()).extracting("code")
                .contains("INVALID_SCRIM_COLOR", "INVALID_SCRIM_ANCHOR", "INVALID_SCRIM_BOUNDS", "FOOTER_SCRIM_FORBIDDEN");

        // 3. Snapshot mapper preserves independent Desktop/Mobile scrims on published & preview snapshots
        UUID sharedImg = UUID.randomUUID();
        UUID sharedVer = UUID.randomUUID();
        List<HomepageSceneConfig> validScenes = new ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            HomepageScrimConfig sd = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageScrimConfig(true, "#112233", 45, "TOP", 30, 80, 0)
                    : ("SCREEN".equals(s.sceneIdKey())
                        ? new HomepageScrimConfig(true, "#0C1018", 55, "LEFT", 42, 67, 0) : null);
            HomepageScrimConfig sm = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageScrimConfig(false, "#0C1018", 0, "BOTTOM", 35, 70, 0)
                    : ("SCREEN".equals(s.sceneIdKey())
                        ? new HomepageScrimConfig(true, "#141312", 50, "RIGHT", 40, 80, 5) : null);
            validScenes.add(new HomepageSceneConfig(
                    s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                    sharedImg, sharedVer, sharedImg, sharedVer,
                    false, null, null, false, null, null,
                    s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                    s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                    s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                    s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                    null, null, sd, sm
            ));
        }
        HomepageRevision pubRev = new HomepageRevision(
                UUID.randomUUID(), 1, HomepageRevisionStatus.PUBLISHED,
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, validScenes),
                "publish scrim", null, Instant.now(), UUID.randomUUID(), Instant.now(), UUID.randomUUID()
        );
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mMap = new HashMap<>();
        mMap.put(HomepageAssetVersionKey.of(sharedImg, sharedVer), imageAsset(sharedImg, sharedVer, "shared.webp"));
        PublicHomepageSnapshotDTO snapshot = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                pubRev, mMap, Map.of()
        );
        assertThat(snapshot.novel().scrimDesktop()).isNotNull();
        assertThat(snapshot.novel().scrimDesktop().anchor()).isEqualTo("TOP");
        assertThat(snapshot.novel().scrimDesktop().color()).isEqualTo("#112233");
        assertThat(snapshot.novel().scrimMobile()).isNotNull();
        assertThat(snapshot.novel().scrimMobile().enabled()).isFalse();
        assertThat(snapshot.novel().scrimMobile().toCssBackground()).isEqualTo("none");
        assertThat(snapshot.screen().scrimDesktop().anchor()).isEqualTo("LEFT");
        assertThat(snapshot.screen().scrimDesktop().toCssBackground()).startsWith("linear-gradient(90deg,");
        assertThat(snapshot.screen().scrimMobile().anchor()).isEqualTo("RIGHT");
        assertThat(snapshot.screen().scrimMobile().toCssBackground()).startsWith("linear-gradient(270deg,");
        assertThat(snapshot.hero().scrimDesktop()).isNull();

        // JSON codec round-trip preserves LEFT & RIGHT anchors identically
        HomepagePayloadJsonCodec scrimCodec = new HomepagePayloadJsonCodec(new ObjectMapper());
        HomepageConfigurationPayload scrimReloaded = scrimCodec.deserialize(scrimCodec.serialize(pubRev.payload()));
        assertThat(scrimReloaded.scene(HomepageSceneKey.SCREEN).scrimDesktop().anchor()).isEqualTo("LEFT");
        assertThat(scrimReloaded.scene(HomepageSceneKey.SCREEN).scrimMobile().anchor()).isEqualTo("RIGHT");

        // 4. Mobile 390x844 oversized white lower scrim regression guard on home-cinema.css:
        // Previously .kl-scene--novel .kl-scene__scrim painted rgba(244,241,236, 0.88..0.99) rising up to 34% from top!
        String css = Files.readString(Path.of("src/main/resources/static/css/home-cinema.css"));
        assertThat(css).doesNotContain("rgba(244, 241, 236, 0.99) 100%");
        assertThat(css).doesNotContain("rgba(244, 241, 236, 0.88) 70%");
        assertThat(css).contains("data-scrim-mobile=\"custom\"");
        assertThat(css).contains("data-scrim-mobile=\"off\"");
        assertThat(css).contains("data-scrim-desktop=\"custom\"");
        assertThat(css).contains("data-scrim-desktop=\"off\"");
        assertThat(css).doesNotContain("--kl-scrim-mask-desktop");
        assertThat(css).doesNotContain("--kl-scrim-mask-mobile");
        assertThat(css).contains("--kl-tb-mask-desktop");
        assertThat(css).contains("--kl-tb-mask-mobile");
    }

    @Test
    @DisplayName("CLOSE08-TEXT-BACKDROP: Domain validation, CSS parity, SaveHomepageDraftUseCase persistence, legacy JSON compatibility, and snapshot mapping")
    void textBackdropValidationPersistenceCssParityAndLegacyCompatibility() throws Exception {
        // 1. Rectangular-only CSS output matches JS home-scrim.js formula byte-for-byte (CLOSE08A)
        PublicHomepageTextBackdropDTO soft100 = new PublicHomepageTextBackdropDTO(true, "#f4f1ec", 88, 100, 40);
        assertThat(soft100.toCssBackground()).isEqualTo("linear-gradient(0deg, rgba(244,241,236,0.880), rgba(244,241,236,0.880))");
        assertThat(soft100.toCssBackground()).doesNotContain("radial-gradient");
        assertThat(soft100.toCssMaskImage()).isEqualTo(
                "linear-gradient(90deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) 14.4%, rgba(0,0,0,1) 32.0%, rgba(0,0,0,1) 68.0%, rgba(0,0,0,0.42) 85.6%, rgba(0,0,0,0) 100%), "
                        + "linear-gradient(180deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) 14.4%, rgba(0,0,0,1) 32.0%, rgba(0,0,0,1) 68.0%, rgba(0,0,0,0.42) 85.6%, rgba(0,0,0,0) 100%)"
        );
        assertThat(soft100.toCssInsetDesktop()).isEqualTo("-72px -86px");
        assertThat(soft100.toCssBorderRadius()).isEqualTo("0px");

        PublicHomepageTextBackdropDTO crisp = new PublicHomepageTextBackdropDTO(true, "#10141C", 70, 0, 0);
        assertThat(crisp.toCssBackground()).isEqualTo("linear-gradient(0deg, rgba(16,20,28,0.700), rgba(16,20,28,0.700))");
        assertThat(crisp.toCssMaskImage()).isEqualTo("none");
        assertThat(crisp.toCssInsetMobile()).isEqualTo("-12px -16px");
        assertThat(crisp.toCssBorderRadius()).isEqualTo("0px");

        assertThat(new PublicHomepageTextBackdropDTO(false, "#0C1018", 80, 90, 35).toCssBackground()).isEqualTo("none");
        assertThat(new PublicHomepageTextBackdropDTO(false, "#0C1018", 80, 90, 35).toCssMaskImage()).isEqualTo("none");
        assertThat(new PublicHomepageTextBackdropDTO(true, "#0C1018", 0, 90, 35).toCssBackground()).isEqualTo("none");
        assertThat(new PublicHomepageTextBackdropDTO(true, "#0C1018", 0, 90, 35).toCssMaskImage()).isEqualTo("none");
        assertThat(new PublicHomepageTextBackdropDTO(true, "url(evil)", 50, 50, 35).toCssBackground())
                .contains("rgba(12,16,24,0.500)")
                .doesNotContain("evil");

        // 2. Validator rejects invalid hex, out-of-bounds values, and FOOTER text backdrop
        HomepageConfigurationPayload base = HomepageDefaultsFactory.defaultPayload();
        List<HomepageSceneConfig> invalidScenes = new ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            if ("NOVEL".equals(s.sceneIdKey())) {
                invalidScenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        null, null, null, null, false, null, null, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        null, null, null, null, null, null, null, null,
                        new HomepageTextBackdropConfig(true, "javascript:alert(1)", 150, -5, 99), null
                ));
            } else if ("FOOTER".equals(s.sceneIdKey())) {
                invalidScenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        null, null, null, null, false, null, null, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        null, null, null, null,
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        null, null, null, null, null, null, null, null,
                        new HomepageTextBackdropConfig(true, "#0C1018", 60, 80, 20), null
                ));
            } else {
                invalidScenes.add(s);
            }
        }
        HomepageValidationResult invalidRes = HomepageConfigurationValidator.validateForDraftSave(
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, invalidScenes)
        );
        assertThat(invalidRes.isValid()).isFalse();
        assertThat(invalidRes.blockers()).extracting("code")
                .contains("INVALID_TEXT_BACKDROP_COLOR", "INVALID_TEXT_BACKDROP_BOUNDS", "FOOTER_TEXT_BACKDROP_FORBIDDEN");

        // 3. SaveHomepageDraftUseCase + JSON codec round-trip preserves independent Desktop custom (explicit 0 softness)
        //    and Mobile off (enabled=false) alongside existing poster provenance & scrim!
        HomepageConfigurationRepositoryPort repository = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        UUID imgId = UUID.randomUUID();
        UUID imgVer = UUID.randomUUID();
        HomepageTextBackdropConfig deskTb = new HomepageTextBackdropConfig(true, "#F4F1EC", 85, 0, 0);
        HomepageTextBackdropConfig mobTb = new HomepageTextBackdropConfig(false, "#0C1018", 0, 90, 35);
        HomepagePosterProvenance prov = new HomepagePosterProvenance(HomepagePosterProvenance.SOURCE_MANUAL, null, null, null);
        List<HomepageSceneConfig> validScenes = new ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            if ("NOVEL".equals(s.sceneIdKey())) {
                validScenes.add(new HomepageSceneConfig(
                        s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                        imgId, imgVer, imgId, imgVer, false, null, null, false, null, null,
                        s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                        35, 50, s.contentMobileX(), s.contentMobileY(),
                        s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                        null, null, null, null, prov, null, null, null,
                        deskTb, mobTb
                ));
            } else {
                validScenes.add(s);
            }
        }
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(imgId, imgVer), imageAsset(imgId, imgVer, "novel.webp")
        ));
        when(repository.findStateForUpdate()).thenReturn(Optional.empty());
        when(repository.saveState(any())).thenAnswer(inv -> inv.getArgument(0));
        SaveHomepageDraftUseCase useCase = new SaveHomepageDraftUseCase(
                repository, mediaGateway, UUID::randomUUID, () -> Instant.parse("2026-12-16T17:00:00Z")
        );
        useCase.execute(new SaveHomepageDraftCommand(
                0L, new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, validScenes), "CLOSE08", UUID.randomUUID()
        ));
        ArgumentCaptor<HomepageRevision> savedCap = ArgumentCaptor.forClass(HomepageRevision.class);
        verify(repository).saveRevision(savedCap.capture());
        HomepageConfigurationPayload saved = savedCap.getValue().payload();
        assertThat(saved.scene(HomepageSceneKey.NOVEL).textBackdropDesktop()).isEqualTo(deskTb);
        assertThat(saved.scene(HomepageSceneKey.NOVEL).textBackdropMobile()).isEqualTo(mobTb);
        assertThat(saved.scene(HomepageSceneKey.NOVEL).desktopPosterProvenance()).isEqualTo(prov);

        HomepagePayloadJsonCodec codec = new HomepagePayloadJsonCodec(new ObjectMapper());
        HomepageConfigurationPayload reloaded = codec.deserialize(codec.serialize(saved));
        assertThat(reloaded.scene(HomepageSceneKey.NOVEL).textBackdropDesktop()).isEqualTo(deskTb);
        assertThat(reloaded.scene(HomepageSceneKey.NOVEL).textBackdropMobile()).isEqualTo(mobTb);
        assertThat(reloaded.scene(HomepageSceneKey.HERO).textBackdropDesktop()).isNull();

        // 4. Legacy JSON without textBackdropDesktop/textBackdropMobile decodes cleanly to null
        String legacyJson = codec.serialize(HomepageDefaultsFactory.defaultPayload())
                .replace("\"textBackdropDesktop\":null,", "")
                .replace("\"textBackdropMobile\":null,", "");
        HomepageConfigurationPayload legacyReloaded = codec.deserialize(legacyJson);
        assertThat(legacyReloaded.scene(HomepageSceneKey.NOVEL).textBackdropDesktop()).isNull();
        assertThat(legacyReloaded.scene(HomepageSceneKey.NOVEL).textBackdropMobile()).isNull();

        // 5. Public home-cinema.css uses rectangular feathered mask (zero elliptical text-backdrop gradients)
        String css = Files.readString(Path.of("src/main/resources/static/css/home-cinema.css"));
        assertThat(css).doesNotContain("ellipse 74% 74%");
        assertThat(css).doesNotContain("ellipse 72% 72%");
        assertThat(css).doesNotContain("ellipse closest-side at 50% 50%");
        assertThat(css).contains("mask-composite: intersect;");
        assertThat(css).contains("-webkit-mask-composite: source-in;");
        assertThat(css).contains("--kl-tb-mask-desktop");
        assertThat(css).contains("--kl-tb-mask-mobile");
        assertThat(css).contains("data-text-backdrop-desktop=\"custom\"");
        assertThat(css).contains("data-text-backdrop-desktop=\"off\"");
        assertThat(css).contains("data-text-backdrop-mobile=\"custom\"");
        assertThat(css).contains("data-text-backdrop-mobile=\"off\"");
    }
}
