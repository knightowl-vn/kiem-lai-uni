package com.universe.homepage.application;

import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageValidationIssue;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
import com.universe.homepage.infrastructure.media.HomepageMediaAssetReferenceCheckAdapter;
import com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaImageVariantRepositoryPort;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageLocation;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADM-F05 regression suite: proves historical Media version pinning is preserved end-to-end across
 * restore-to-draft, unchanged re-save, publish, explicit replacement, missing-version rejection,
 * retained version protection, and exact version-pinned public delivery URL resolution.
 */
class HomepageRevisionIntegrityAndVersionPinningTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");
    private static final String V1_URL = "https://res.cloudinary.com/demo/image/upload/v1/hero-v1.webp";
    private static final String V2_URL = "https://res.cloudinary.com/demo/image/upload/v2/hero-v2.webp";

    @Test
    void restoreR1ReferencingV1AfterV2BecomesCurrentPreservesV1Verbatim() {
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);
        ClockPort clock = () -> NOW;

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID verV2 = UUID.randomUUID();
        UUID r1Id = UUID.randomUUID();
        UUID livePubId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        HomepageConfigurationPayload r1Payload = payloadWithSingleAssetAndVersion(assetA, verV1);
        HomepageRevision r1 = new HomepageRevision(
                r1Id, 1, HomepageRevisionStatus.SUPERSEDED, r1Payload, "R1 with V1", null, NOW, actorId, NOW, actorId
        );
        HomepageConfigState state = new HomepageConfigState("DEFAULT", livePubId, draftId, 4L, NOW, actorId);

        when(repo.findRevisionById(r1Id)).thenReturn(Optional.of(r1));
        when(repo.findStateForUpdate()).thenReturn(Optional.of(state));
        when(repo.saveState(any())).thenAnswer(inv -> inv.getArgument(0));
        // Even if gateway sees assetA's current version is V2, restore MUST retain V1!
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1), versionInfo(assetA, verV1, 1, true, V1_URL),
                HomepageAssetVersionKey.of(assetA, null), versionInfo(assetA, verV2, 2, true, V2_URL)
        ));

        RestoreHomepageRevisionToDraftUseCase restoreUseCase =
                new RestoreHomepageRevisionToDraftUseCase(repo, mediaGateway, ids, clock);
        HomepageConfigState nextState = restoreUseCase.execute(new RestoreHomepageRevisionCommand(4L, r1Id, actorId));

        ArgumentCaptor<HomepageRevision> savedDraftCap = ArgumentCaptor.forClass(HomepageRevision.class);
        verify(repo).saveRevision(savedDraftCap.capture());
        HomepageRevision savedDraft = savedDraftCap.getValue();

        assertThat(savedDraft.status()).isEqualTo(HomepageRevisionStatus.DRAFT);
        assertThat(savedDraft.payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(verV1);
        assertThat(savedDraft.payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isNotEqualTo(verV2);
        assertThat(nextState.publishedRevisionId()).isEqualTo(livePubId);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<HomepageAssetVersionRef>> refsCap = ArgumentCaptor.forClass(List.class);
        verify(repo).replaceRevisionAssetRefs(eq(draftId), refsCap.capture());
        assertThat(refsCap.getValue()).allSatisfy(ref -> assertThat(ref.mediaVersionId()).isEqualTo(verV1));
    }

    @Test
    void savingUnchangedRestoredDraftDoesNotRepinV1ToV2WhileExplicitReplacementPinsV2() {
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);
        ClockPort clock = () -> NOW;

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID verV2 = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        HomepageConfigState state = new HomepageConfigState("DEFAULT", null, draftId, 1L, NOW, actorId);
        when(repo.findStateForUpdate()).thenReturn(Optional.of(state));
        when(repo.saveState(any())).thenAnswer(inv -> inv.getArgument(0));
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1), versionInfo(assetA, verV1, 1, true, V1_URL),
                HomepageAssetVersionKey.of(assetA, verV2), versionInfo(assetA, verV2, 2, true, V2_URL),
                HomepageAssetVersionKey.of(assetA, null), versionInfo(assetA, verV2, 2, true, V2_URL)
        ));

        SaveHomepageDraftUseCase saveUseCase = new SaveHomepageDraftUseCase(repo, mediaGateway, ids, clock);

        // 1. Re-saving unchanged restored draft with V1 keeps V1 (does NOT repin to V2)
        saveUseCase.execute(new SaveHomepageDraftCommand(1L, payloadWithSingleAssetAndVersion(assetA, verV1), "keep V1", actorId));
        ArgumentCaptor<HomepageRevision> cap1 = ArgumentCaptor.forClass(HomepageRevision.class);
        verify(repo).saveRevision(cap1.capture());
        assertThat(cap1.getValue().payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(verV1);

        // 2. Explicit new unpinned selection (versionId == null) pins current V2
        saveUseCase.execute(new SaveHomepageDraftCommand(1L, payloadWithSingleAssetAndVersion(assetA, null), "new pick", actorId));
        ArgumentCaptor<HomepageRevision> cap2 = ArgumentCaptor.forClass(HomepageRevision.class);
        verify(repo, org.mockito.Mockito.times(2)).saveRevision(cap2.capture());
        assertThat(cap2.getAllValues().get(1).payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(verV2);
    }

    @Test
    void publishAllowsEligibleHistoricalV1AndRejectsMissingPinnedVersionWithoutSubstitutingV2() {
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);
        ClockPort clock = () -> NOW;

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID livePubId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        HomepageRevision draftWithV1 = new HomepageRevision(
                draftId, 0, HomepageRevisionStatus.DRAFT,
                payloadWithSingleAssetAndVersion(assetA, verV1), "restore V1", null, NOW, actorId, null, null
        );
        HomepageConfigState state = new HomepageConfigState("DEFAULT", livePubId, draftId, 5L, NOW, actorId);

        when(repo.findState()).thenReturn(Optional.of(state));
        when(repo.findStateForUpdate()).thenReturn(Optional.of(state));
        when(repo.findRevisionById(draftId)).thenReturn(Optional.of(draftWithV1));
        when(repo.findMaxRevisionNumber()).thenReturn(2);
        when(ids.generate()).thenReturn(UUID.randomUUID());
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
        ));
        when(loader.loadPublishedFromDatabase()).thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());

        PublishHomepageDraftUseCase publishUseCase = new PublishHomepageDraftUseCase(
                repo, mediaGateway, rightsRepo, cache, loader, ids, clock
        );

        // Case A: Missing historical V1 -> blocked with PINNED_VERSION_NOT_FOUND; published revision & cache untouched!
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1), versionInfo(assetA, null, 0, false, null)
        ));
        assertThatThrownBy(() -> publishUseCase.execute(new PublishHomepageDraftCommand(5L, "try missing V1", actorId)))
                .isInstanceOf(HomepagePublishBlockedException.class)
                .satisfies(ex -> {
                    HomepagePublishBlockedException pbe = (HomepagePublishBlockedException) ex;
                    assertThat(pbe.getValidationResult().blockers())
                            .extracting(HomepageValidationIssue::code)
                            .contains("PINNED_VERSION_NOT_FOUND");
                });
        verify(repo, never()).saveState(any());
        verify(cache, never()).invalidateAndAdvanceGeneration();

        // Case B: Historical V1 exists & is eligible -> publishes retaining exact V1!
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1), versionInfo(assetA, verV1, 1, true, V1_URL)
        ));
        HomepageRevision published = publishUseCase.execute(new PublishHomepageDraftCommand(5L, "publish V1", actorId));
        assertThat(published.revisionNumber()).isEqualTo(3);
        assertThat(published.payload().scene(HomepageSceneKey.HERO).desktopImageVersionId()).isEqualTo(verV1);
    }

    @Test
    void publicDeliveryResolverAndSnapshotLoaderServeExactPinnedHistoricalV1EvenWhenV2IsCurrent() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaImageVariantRepositoryPort variantRepo = mock(MediaImageVariantRepositoryPort.class);

        UUID assetA = UUID.randomUUID();
        UUID verV1Id = UUID.randomUUID();
        UUID otherAssetId = UUID.randomUUID();

        // Asset A is ACTIVE + PUBLIC + IMAGE, and its currentVersionNumber has advanced to 2 (V2)!
        MediaAsset asset = MediaAsset.registerInitial(assetA, MediaType.IMAGE, MediaVisibility.PUBLIC, NOW);
        asset.registerNextVersion(NOW.plusSeconds(10));
        assertThat(asset.getCurrentVersionNumber()).isEqualTo(2);

        MediaAssetVersion v1 = MediaAssetVersion.rehydrate(
                verV1Id,
                assetA,
                1,
                StorageLocation.of("cloudinary", "homepage/hero-v1"),
                V1_URL,
                ContentHash.of("a".repeat(64)),
                com.universe.media.domain.ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("image/webp"),
                95_000L,
                "hero-v1.webp",
                NOW
        );

        when(assetRepo.findById(assetA)).thenReturn(Optional.of(asset));
        when(versionRepo.findById(verV1Id)).thenReturn(Optional.of(v1));

        ResolveMediaPublicImageDeliveryUrlUseCase resolver =
                new ResolveMediaPublicImageDeliveryUrlUseCase(assetRepo, versionRepo, variantRepo);

        // Exact pinned V1 resolves to V1_URL even though asset currentVersionNumber == 2
        assertThat(resolver.executeForVersion(assetA, verV1Id, null, true)).contains(V1_URL);
        // Cross-asset version ID fails closed
        assertThat(resolver.executeForVersion(otherAssetId, verV1Id, null, true)).isEmpty();

        // Snapshot loader delivers V1_URL (not V2_URL) when published revision pins V1
        HomepageConfigurationRepositoryPort hpRepo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);

        UUID pubId = UUID.randomUUID();
        HomepageRevision pubRev = new HomepageRevision(
                pubId, 3, HomepageRevisionStatus.PUBLISHED,
                payloadWithSingleAssetAndVersion(assetA, verV1Id), "V1 live", null, NOW, null, NOW, null
        );
        when(hpRepo.findState()).thenReturn(Optional.of(new HomepageConfigState("DEFAULT", pubId, null, 3L, NOW, null)));
        when(hpRepo.findRevisionById(pubId)).thenReturn(Optional.of(pubRev));
        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1Id), versionInfo(assetA, verV1Id, 1, true, V1_URL)
        ));
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(assetA, verV1Id), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
        ));

        HomepagePublishedSnapshotLoader loader = new HomepagePublishedSnapshotLoader(hpRepo, mediaGateway, rightsRepo);
        PublicHomepageSnapshotDTO dto = loader.loadPublishedFromDatabase();

        assertThat(dto.usingBuiltInDefaults()).isFalse();
        assertThat(dto.hero().desktopImageVersionId()).isEqualTo(verV1Id);
        assertThat(dto.hero().desktopImageUrl()).isEqualTo(V1_URL);

        // CLOSE01 Addendum: Explicitly REVOKED V2 fails closed to built-in defaults, while absent/PENDING_RIGHTS eligible V2 is permitted
        UUID verV2Id = UUID.randomUUID();
        HomepageRevision revWithV2 = new HomepageRevision(
                UUID.randomUUID(), 4, HomepageRevisionStatus.PUBLISHED,
                payloadWithSingleAssetAndVersion(assetA, verV2Id), "V2 revoked", null, NOW, null, NOW, null
        );
        PublicHomepageSnapshotDTO v2RevokedSnap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                revWithV2,
                Map.of(HomepageAssetVersionKey.of(assetA, verV2Id), versionInfo(assetA, verV2Id, 2, true, V2_URL)),
                Map.of(
                        HomepageAssetVersionKey.of(assetA, verV1Id), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                        HomepageAssetVersionKey.of(assetA, verV2Id), HomepageRightsStatus.REVOKED
                )
        );
        assertThat(v2RevokedSnap.usingBuiltInDefaults()).isTrue();
        assertThat(v2RevokedSnap.hero().desktopImageUrl()).isNull();

        PublicHomepageSnapshotDTO v2EligibleSnap = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                revWithV2,
                Map.of(HomepageAssetVersionKey.of(assetA, verV2Id), versionInfo(assetA, verV2Id, 2, true, V2_URL)),
                Map.of()
        );
        assertThat(v2EligibleSnap.usingBuiltInDefaults()).isFalse();
        assertThat(v2EligibleSnap.hero().desktopImageUrl()).isEqualTo(V2_URL);

        // Retained historical revision protects assetA from delete/archive/purge
        when(hpRepo.findProtectedReferencingRevisionIds(eq(assetA), anyInt())).thenReturn(List.of(pubId));
        HomepageMediaAssetReferenceCheckAdapter refCheck = new HomepageMediaAssetReferenceCheckAdapter(hpRepo);
        assertThatThrownBy(() -> refCheck.ensureNotReferenced(assetA))
                .isInstanceOf(MediaAssetReferencedException.class);
    }

    private static HomepageConfigurationPayload payloadWithSingleAssetAndVersion(UUID assetId, UUID versionId) {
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

    private static HomepageMediaAssetInfo versionInfo(UUID assetId, UUID versionId, int versionNum, boolean exists, String url) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, versionNum, exists,
                "IMAGE", "PUBLIC", "ACTIVE",
                "hero-v" + versionNum + ".webp", "image/webp", 95_000L,
                url, url, false
        );
    }
}
