package com.universe.homepage.application;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UploadHomepageImageUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageValidationIssue;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2B-CLOSE01 Addendum regression suite verifying:
 * <ol>
 *   <li>Newly uploaded IMAGE and VIDEO are immediately usable and publishable without manual approval.</li>
 *   <li>Existing absent / PENDING_RIGHTS assets remain usable; explicitly REVOKED assets remain strictly blocked.</li>
 *   <li>Full backend draft lifecycle (Upload -> Save Draft -> GetAdminState -> Preview Saved Draft -> Publish)
 *       preserves exact asset/version identity, original filename, authoritative URLs, Desktop/Mobile independence,
 *       and leaves unrelated scenes untouched without fabricating approval DB records.</li>
 * </ol>
 */
class HomepageEligibilityAndDraftHydrationClose01Test {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final byte[] VALID_JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};

    private static byte[] syntheticMp4Bytes() {
        byte[] out = new byte[64];
        out[3] = 20;
        out[4] = 'f'; out[5] = 't'; out[6] = 'y'; out[7] = 'p';
        out[8] = 'i'; out[9] = 's'; out[10] = 'o'; out[11] = 'm';
        return out;
    }

    @Test
    @DisplayName("CLOSE01-1: Upload IMAGE & VIDEO -> Save Draft -> Rehydrate State -> Saved Draft Preview -> Publish without manual approval")
    void fullUploadSaveDraftReloadPreviewAndPublishSucceedsWithoutManualApproval() {
        InMemoryHomepageRepo repo = new InMemoryHomepageRepo();
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        HomepageVideoProbePort videoProbe = mock(HomepageVideoProbePort.class);
        PublicHomepageSnapshotCachePort cachePort = mock(PublicHomepageSnapshotCachePort.class);

        UUID actorId = UUID.randomUUID();
        UUID heroDeskImgId = UUID.randomUUID();
        UUID heroDeskImgVer = UUID.randomUUID();
        UUID heroDeskVidId = UUID.randomUUID();
        UUID heroDeskVidVer = UUID.randomUUID();
        UUID sharedOtherImgId = UUID.randomUUID();
        UUID sharedOtherImgVer = UUID.randomUUID();

        HomepageMediaAssetInfo heroImgInfo = new HomepageMediaAssetInfo(
                heroDeskImgId, heroDeskImgVer, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "hero-sky-390kb.jpg", "image/jpeg", 399_360L,
                "https://res.cloudinary.com/demo/image/upload/v1/hero-sky.jpg",
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero-sky.jpg",
                false
        );
        HomepageMediaAssetInfo heroVidInfo = new HomepageMediaAssetInfo(
                heroDeskVidId, heroDeskVidVer, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                "hero-loop.mp4", "video/mp4", 1_400_000L,
                "https://home-media.kiemlaiuni.com/homepage/videos/hero-loop-v1",
                null,
                false
        );
        HomepageMediaAssetInfo otherImgInfo = new HomepageMediaAssetInfo(
                sharedOtherImgId, sharedOtherImgVer, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "scene-default.webp", "image/webp", 120_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/scene-default.webp",
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/scene-default.webp",
                false
        );

        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> pinnedLookup = Map.of(
                HomepageAssetVersionKey.of(heroDeskImgId, heroDeskImgVer), heroImgInfo,
                HomepageAssetVersionKey.of(heroDeskVidId, heroDeskVidVer), heroVidInfo,
                HomepageAssetVersionKey.of(sharedOtherImgId, sharedOtherImgVer), otherImgInfo
        );

        when(mediaGateway.uploadHomepageImage(any(), eq((long) VALID_JPEG.length), eq("image/jpeg"), eq("hero-sky-390kb.jpg")))
                .thenReturn(heroImgInfo);
        when(videoProbe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1280, 720, 5.2d, 1_800_000L
        ));
        when(mediaGateway.uploadHomepageVideo(any(), eq(64L), eq("video/mp4"), eq("hero-loop.mp4")))
                .thenReturn(heroVidInfo);
        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(pinnedLookup);
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(pinnedLookup);
        // Zero manual approval rows in DB (absent / PENDING_RIGHTS)
        when(rightsRepo.findRightsByAssetVersion(any(), any())).thenReturn(HomepageRightsStatus.PENDING_RIGHTS);
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of());

        // 1. Upload IMAGE & VIDEO -> immediately publishEligible=true, never fabricates approval rows, never auto-saves/publishes
        UploadHomepageImageUseCase uploadImageUseCase = new UploadHomepageImageUseCase(mediaGateway, rightsRepo);
        AdminHomepageMediaCandidateDTO uploadedImg = uploadImageUseCase.execute(
                new ByteArrayInputStream(VALID_JPEG), VALID_JPEG.length, "image/jpeg", "hero-sky-390kb.jpg"
        );
        assertThat(uploadedImg.publishEligible()).isTrue();
        assertThat(uploadedImg.originalFilename()).isEqualTo("hero-sky-390kb.jpg");

        UploadHomepageVideoUseCase uploadVideoUseCase = new UploadHomepageVideoUseCase(mediaGateway, videoProbe);
        AdminHomepageMediaCandidateDTO uploadedVid = uploadVideoUseCase.execute(
                new ByteArrayInputStream(syntheticMp4Bytes()), 64L, "video/mp4", "hero-loop.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        );
        assertThat(uploadedVid.publishEligible()).isTrue();
        assertThat(repo.findState()).isEmpty();

        verify(rightsRepo, never()).upsertRights(any(), any(), any(), any(), any());
        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());

        // 2. Save Draft with uploaded Hero Desktop image + video, independent Mobile slot & unrelated scenes
        HomepageConfigurationPayload draftPayload = buildFullPayload(
                heroDeskImgId, heroDeskImgVer, heroDeskVidId, heroDeskVidVer, sharedOtherImgId, sharedOtherImgVer
        );
        SaveHomepageDraftUseCase saveDraftUseCase = new SaveHomepageDraftUseCase(repo, mediaGateway, UUID::randomUUID, () -> FIXED_NOW);
        HomepageConfigState savedState = saveDraftUseCase.execute(
                new SaveHomepageDraftCommand(0L, draftPayload, "Save Hero media", actorId)
        );
        assertThat(savedState.publishedRevisionId()).isNull();

        // 3. Rehydrate Admin state (simulates post-save refresh & full page reload)
        GetAdminHomepageStateUseCase getStateUseCase = new GetAdminHomepageStateUseCase(repo, mediaGateway, rightsRepo);
        AdminHomepageOverviewDTO overview = getStateUseCase.execute();
        assertThat(overview.publishValidation().isValid()).isTrue();
        assertThat(overview.draftPayload().scene(HomepageSceneKey.HERO).desktopImageAssetId()).isEqualTo(heroDeskImgId);
        assertThat(overview.draftPayload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(heroDeskImgVer);
        assertThat(overview.draftPayload().scene(HomepageSceneKey.HERO).mobileImageAssetId()).isEqualTo(sharedOtherImgId);
        assertThat(overview.draftPayload().scene(HomepageSceneKey.NOVEL).desktopImageAssetId()).isEqualTo(sharedOtherImgId);

        AdminHomepageMediaCandidateDTO hydratedImg = overview.referencedMedia().get(heroDeskImgId);
        assertThat(hydratedImg).isNotNull();
        assertThat(hydratedImg.originalFilename()).isEqualTo("hero-sky-390kb.jpg");
        assertThat(hydratedImg.publicDeliveryUrl()).isEqualTo(heroImgInfo.publicDeliveryUrl());
        assertThat(hydratedImg.thumbnailUrl()).isEqualTo(heroImgInfo.thumbnailUrl());
        assertThat(hydratedImg.publishEligible()).isTrue();

        AdminHomepageMediaCandidateDTO hydratedVid = overview.referencedMedia().get(heroDeskVidId);
        assertThat(hydratedVid).isNotNull();
        assertThat(hydratedVid.originalFilename()).isEqualTo("hero-loop.mp4");
        assertThat(hydratedVid.publicDeliveryUrl()).isEqualTo(heroVidInfo.publicDeliveryUrl());
        assertThat(hydratedVid.publishEligible()).isTrue();

        // 4. Shared Preview of saved draft renders exact image & video
        PublicHomepageSnapshotDTO draftPreview = getStateUseCase.loadPreviewSnapshot("draft", null);
        assertThat(draftPreview.hero().desktopImageUrl()).isEqualTo(heroImgInfo.publicDeliveryUrl());
        assertThat(draftPreview.hero().desktopImageVersionId()).isEqualTo(heroDeskImgVer);
        assertThat(draftPreview.hero().desktopVideoEnabled()).isTrue();
        assertThat(draftPreview.hero().desktopVideoUrl()).isEqualTo(heroVidInfo.publicDeliveryUrl());

        // 5. Explicit Publication succeeds WITHOUT manual rights approval and serves live public snapshot
        HomepagePublishedSnapshotLoader snapshotLoader = new HomepagePublishedSnapshotLoader(repo, mediaGateway, rightsRepo);
        PublishHomepageDraftUseCase publishUseCase = new PublishHomepageDraftUseCase(
                repo, mediaGateway, rightsRepo, cachePort, snapshotLoader, UUID::randomUUID, () -> FIXED_NOW
        );
        HomepageRevision published = publishUseCase.execute(
                new PublishHomepageDraftCommand(savedState.version(), "Publish Hero", actorId)
        );
        assertThat(published.revisionNumber()).isEqualTo(1);
        assertThat(published.status()).isEqualTo(HomepageRevisionStatus.PUBLISHED);

        PublicHomepageSnapshotDTO live = snapshotLoader.loadPublishedFromDatabase();
        assertThat(live.usingBuiltInDefaults()).isFalse();
        assertThat(live.hero().desktopImageUrl()).isEqualTo(heroImgInfo.publicDeliveryUrl());
        assertThat(live.hero().desktopVideoEnabled()).isTrue();
        assertThat(live.hero().desktopVideoUrl()).isEqualTo(heroVidInfo.publicDeliveryUrl());
    }

    @Test
    @DisplayName("CLOSE01-2: Explicitly REVOKED asset remains blocked from publication and fails closed on public snapshot")
    void revokedAssetRemainsStrictlyBlockedFromPublishAndPublicDelivery() {
        InMemoryHomepageRepo repo = new InMemoryHomepageRepo();
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cachePort = mock(PublicHomepageSnapshotCachePort.class);

        UUID actorId = UUID.randomUUID();
        UUID revokedImgId = UUID.randomUUID();
        UUID revokedImgVer = UUID.randomUUID();
        UUID okImgId = UUID.randomUUID();
        UUID okImgVer = UUID.randomUUID();

        HomepageMediaAssetInfo revokedInfo = new HomepageMediaAssetInfo(
                revokedImgId, revokedImgVer, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "revoked.jpg", "image/jpeg", 50_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/revoked.jpg",
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/revoked.jpg",
                false
        );
        HomepageMediaAssetInfo okInfo = new HomepageMediaAssetInfo(
                okImgId, okImgVer, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "ok.webp", "image/webp", 50_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/ok.webp",
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/ok.webp",
                false
        );

        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lookup = Map.of(
                HomepageAssetVersionKey.of(revokedImgId, revokedImgVer), revokedInfo,
                HomepageAssetVersionKey.of(okImgId, okImgVer), okInfo
        );
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(lookup);
        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(lookup);
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(revokedImgId, revokedImgVer), HomepageRightsStatus.REVOKED
        ));

        HomepageConfigurationPayload payload = buildFullPayload(
                revokedImgId, revokedImgVer, null, null, okImgId, okImgVer
        );
        SaveHomepageDraftUseCase saveDraftUseCase = new SaveHomepageDraftUseCase(repo, mediaGateway, UUID::randomUUID, () -> FIXED_NOW);
        HomepageConfigState saved = saveDraftUseCase.execute(new SaveHomepageDraftCommand(0L, payload, "Draft", actorId));

        HomepagePublishedSnapshotLoader loader = new HomepagePublishedSnapshotLoader(repo, mediaGateway, rightsRepo);
        PublishHomepageDraftUseCase publishUseCase = new PublishHomepageDraftUseCase(
                repo, mediaGateway, rightsRepo, cachePort, loader, UUID::randomUUID, () -> FIXED_NOW
        );

        assertThatThrownBy(() -> publishUseCase.execute(new PublishHomepageDraftCommand(saved.version(), "Try publish revoked", actorId)))
                .isInstanceOf(HomepagePublishBlockedException.class)
                .satisfies(ex -> {
                    HomepagePublishBlockedException pbe = (HomepagePublishBlockedException) ex;
                    assertThat(pbe.getValidationResult().blockers())
                            .extracting(HomepageValidationIssue::code)
                            .contains("MEDIA_RIGHTS_REVOKED");
                });

        // Public mapper also fails closed to built-in defaults if a previously published asset becomes REVOKED
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 1, HomepageRevisionStatus.PUBLISHED, payload, "Old pub", null, FIXED_NOW, actorId, FIXED_NOW, actorId
        );
        PublicHomepageSnapshotDTO snap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev,
                lookup,
                Map.of(HomepageAssetVersionKey.of(revokedImgId, revokedImgVer), HomepageRightsStatus.REVOKED)
        );
        assertThat(snap.usingBuiltInDefaults()).isTrue();
    }

    private static HomepageConfigurationPayload buildFullPayload(
            UUID heroDeskImgId, UUID heroDeskImgVer,
            UUID heroDeskVidId, UUID heroDeskVidVer,
            UUID otherImgId, UUID otherImgVer
    ) {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            if (key == HomepageSceneKey.HERO) {
                scenes.put(key, new HomepageSceneConfig(
                        key,
                        heroDeskImgId, heroDeskImgVer,
                        otherImgId, otherImgVer,
                        heroDeskVidId != null, heroDeskVidId, heroDeskVidVer,
                        false, null, null,
                        d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                        d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                        d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                        null, null
                ));
            } else {
                scenes.put(key, new HomepageSceneConfig(
                        key,
                        otherImgId, otherImgVer,
                        otherImgId, otherImgVer,
                        false, null, null, false, null, null,
                        d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                        d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                        d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                        null, null
                ));
            }
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenes);
    }

    private static final class InMemoryHomepageRepo implements HomepageConfigurationRepositoryPort {
        private HomepageConfigState state;
        private final Map<UUID, HomepageRevision> revisions = new LinkedHashMap<>();
        private final Map<UUID, List<HomepageAssetVersionRef>> refsByRev = new HashMap<>();

        @Override
        public Optional<HomepageConfigState> findState() {
            return Optional.ofNullable(state);
        }

        @Override
        public Optional<HomepageConfigState> findStateForUpdate() {
            return Optional.ofNullable(state);
        }

        @Override
        public HomepageConfigState saveState(HomepageConfigState next) {
            this.state = new HomepageConfigState(
                    next.configKey(),
                    next.publishedRevisionId(),
                    next.draftRevisionId(),
                    next.version() + 1,
                    next.updatedAt(),
                    next.updatedByUserId()
            );
            return this.state;
        }

        @Override
        public Optional<HomepageRevision> findRevisionById(UUID revisionId) {
            return Optional.ofNullable(revisions.get(revisionId));
        }

        @Override
        public int findMaxRevisionNumber() {
            return revisions.values().stream().mapToInt(HomepageRevision::revisionNumber).max().orElse(0);
        }

        @Override
        public HomepageRevision saveRevision(HomepageRevision revision) {
            revisions.put(revision.id(), revision);
            return revision;
        }

        @Override
        public void replaceRevisionAssetRefs(UUID revisionId, List<HomepageAssetVersionRef> refs) {
            refsByRev.put(revisionId, List.copyOf(refs));
        }

        @Override
        public List<HomepageRevision> findPublishedAndRetainedHistory(int maxEntries) {
            return revisions.values().stream()
                    .filter(r -> r.status() == HomepageRevisionStatus.PUBLISHED || r.status() == HomepageRevisionStatus.SUPERSEDED)
                    .limit(maxEntries)
                    .toList();
        }

        @Override
        public List<UUID> findProtectedReferencingRevisionIdsForUpdate(UUID mediaAssetId, int retainedSupersededLimit) {
            return List.of();
        }

        @Override
        public List<UUID> findProtectedReferencingRevisionIds(UUID mediaAssetId, int retainedSupersededLimit) {
            return List.of();
        }
    }
}
