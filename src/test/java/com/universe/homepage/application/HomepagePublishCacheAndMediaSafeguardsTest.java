package com.universe.homepage.application;

import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.GetActivePublishedHomepageSnapshotUseCase;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.UpdateHomepageMediaRightsUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.infrastructure.cache.CaffeinePublicHomepageSnapshotCache;
import com.universe.homepage.infrastructure.media.HomepageMediaAssetReferenceCheckAdapter;
import com.universe.media.application.asset.ChangeMediaVisibilityCommand;
import com.universe.media.application.asset.ChangeMediaVisibilityUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HomepagePublishCacheAndMediaSafeguardsTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T00:00:00Z");

    @Test
    void warmCacheServesZeroDbLoadsAndPreventsStaleGenerationOverwriteAndRevokesLastKnownGood() {
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);

        PublicHomepageSnapshotDTO rev1 = snapshotForRev(1);
        PublicHomepageSnapshotDTO rev2 = snapshotForRev(2);
        AtomicInteger loadCalls = new AtomicInteger(0);

        when(loader.loadPublishedFromDatabase()).thenAnswer(inv -> {
            int n = loadCalls.incrementAndGet();
            return n == 1 ? rev1 : rev2;
        });

        GetActivePublishedHomepageSnapshotUseCase useCase = new GetActivePublishedHomepageSnapshotUseCase(cache, loader);

        // Cold load -> 1 DB load; subsequent warm reads -> 0 additional DB loads
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(1);
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(1);
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(1);
        assertThat(loadCalls.get()).isEqualTo(1);

        // Generation fencing: advance generation, then stale refresh with older generation must NOT overwrite
        long oldGen = cache.currentGeneration();
        cache.invalidateAndAdvanceGeneration();
        cache.refreshIfGenerationMatches(oldGen, () -> snapshotForRev(99));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(2);

        // Transient DB failure after normal invalidation serves valid lastKnownGood (rev2)
        cache.invalidateAndAdvanceGeneration();
        when(loader.loadPublishedFromDatabase()).thenThrow(new RuntimeException("transient DB error"));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(2);

        // Explicit rights revocation clears BOTH cache AND lastKnownGood -> falls back to built-in HOME04 defaults
        cache.invalidateIncludingLastKnownGood();
        PublicHomepageSnapshotDTO afterRevoke = useCase.getActivePublishedSnapshot();
        assertThat(afterRevoke.usingBuiltInDefaults()).isTrue();
        assertThat(afterRevoke.revisionNumber()).isEqualTo(0);
    }

    @Test
    void publishEnforcesGlobalLockOrderMediaFirstThenHomepageStateAndRejectsStaleVersion() {
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);
        ClockPort clock = () -> FIXED_NOW;

        UUID assetHigh = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID assetLow = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID verHigh = UUID.randomUUID();
        UUID verLow = UUID.randomUUID();

        HomepageConfigurationPayload payload = payloadWithTwoAssets(assetHigh, verHigh, assetLow, verLow);
        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        HomepageRevision draft = new HomepageRevision(draftId, 0, HomepageRevisionStatus.DRAFT, payload, null, null, FIXED_NOW, actorId, null, null);
        HomepageConfigState state = new HomepageConfigState("DEFAULT", null, draftId, 3L, FIXED_NOW, actorId);

        when(repo.findState()).thenReturn(Optional.of(state));
        when(repo.findStateForUpdate()).thenReturn(Optional.of(state));
        when(repo.findRevisionById(draftId)).thenReturn(Optional.of(draft));
        when(repo.findMaxRevisionNumber()).thenReturn(4);
        when(ids.generate()).thenReturn(UUID.randomUUID());

        Map<com.universe.homepage.domain.HomepageAssetVersionKey, HomepageMediaAssetInfo> lockedMedia = Map.of(
                com.universe.homepage.domain.HomepageAssetVersionKey.of(assetLow, verLow), eligibleInfo(assetLow, verLow),
                com.universe.homepage.domain.HomepageAssetVersionKey.of(assetHigh, verHigh), eligibleInfo(assetHigh, verHigh)
        );
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(lockedMedia);
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of(
                com.universe.homepage.domain.HomepageAssetVersionKey.of(assetLow, verLow), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                com.universe.homepage.domain.HomepageAssetVersionKey.of(assetHigh, verHigh), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
        ));
        when(loader.loadPublishedFromDatabase()).thenReturn(snapshotForRev(5));

        PublishHomepageDraftUseCase publishUseCase = new PublishHomepageDraftUseCase(
                repo, mediaGateway, rightsRepo, cache, loader, ids, clock
        );

        // Stale optimistic version fails without mutating cache
        assertThatThrownBy(() -> publishUseCase.execute(new PublishHomepageDraftCommand(2L, "stale", actorId)))
                .isInstanceOf(HomepageOptimisticLockException.class);
        verify(cache, never()).invalidateAndAdvanceGeneration();

        // Matching version publishes monotonically to revision #5 and locks Media BEFORE homepage state
        HomepageRevision published = publishUseCase.execute(new PublishHomepageDraftCommand(3L, "Release 5", actorId));
        assertThat(published.revisionNumber()).isEqualTo(5);
        assertThat(published.status()).isEqualTo(HomepageRevisionStatus.PUBLISHED);

        InOrder order = inOrder(mediaGateway, repo);
        order.verify(mediaGateway).lockAndInspectPinnedRefsInOrder(any());
        order.verify(repo).findStateForUpdate();
        verify(cache).invalidateAndAdvanceGeneration();
    }

    @Test
    void close08dUatF04FindStateForUpdateStaleObjectTranslatesToOptimisticLockWithoutMutationOrCacheInvalidation() {
        // 1. Adapter-level reproduction of UAT-F04: findByConfigKeyForUpdate throws ObjectOptimisticLockingFailureException(StaleObjectStateException)
        var stateRepo = mock(com.universe.homepage.infrastructure.persistence.SpringDataHomepageConfigStateJpaRepository.class);
        var revRepo = mock(com.universe.homepage.infrastructure.persistence.SpringDataHomepageRevisionJpaRepository.class);
        var refRepo = mock(com.universe.homepage.infrastructure.persistence.SpringDataHomepageRevisionAssetRefJpaRepository.class);
        var codec = mock(com.universe.homepage.infrastructure.persistence.HomepagePayloadJsonCodec.class);
        ClockPort clock = () -> FIXED_NOW;

        var adapter = new com.universe.homepage.infrastructure.persistence.HomepagePersistenceAdapter(
                stateRepo, revRepo, refRepo, codec, clock
        );
        var staleCause = new org.hibernate.StaleObjectStateException(
                "com.universe.homepage.infrastructure.persistence.HomepageConfigStateJpaEntity", "DEFAULT"
        );
        when(stateRepo.findByConfigKeyForUpdate("DEFAULT"))
                .thenThrow(new org.springframework.orm.ObjectOptimisticLockingFailureException(
                        "com.universe.homepage.infrastructure.persistence.HomepageConfigStateJpaEntity", "DEFAULT", staleCause
                ));

        assertThatThrownBy(adapter::findStateForUpdate)
                .isInstanceOf(HomepageOptimisticLockException.class)
                .hasMessageContaining("thay đổi đồng thời");

        // Also translates raw jakarta.persistence.OptimisticLockException on lock-read
        org.mockito.Mockito.doThrow(new jakarta.persistence.OptimisticLockException("stale row"))
                .when(stateRepo).findByConfigKeyForUpdate("DEFAULT");
        assertThatThrownBy(adapter::findStateForUpdate)
                .isInstanceOf(HomepageOptimisticLockException.class);

        // 2. Use-case-level invariant: concurrent conflict during findStateForUpdate aborts cleanly with ZERO retries, ZERO writes, ZERO cache invalidation
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);

        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        HomepageRevision draft = new HomepageRevision(
                draftId, 0, HomepageRevisionStatus.DRAFT, HomepageDefaultsFactory.defaultPayload(),
                null, null, FIXED_NOW, actorId, null, null
        );
        HomepageConfigState preReadState = new HomepageConfigState("DEFAULT", null, draftId, 4L, FIXED_NOW, actorId);

        when(repo.findState()).thenReturn(Optional.of(preReadState));
        when(repo.findRevisionById(draftId)).thenReturn(Optional.of(draft));
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of());
        when(repo.findStateForUpdate()).thenThrow(new HomepageOptimisticLockException("concurrent state mutation"));

        PublishHomepageDraftUseCase publishUseCase = new PublishHomepageDraftUseCase(
                repo, mediaGateway, rightsRepo, cache, loader, ids, clock
        );

        assertThatThrownBy(() -> publishUseCase.execute(new PublishHomepageDraftCommand(4L, "Concurrent publish", actorId)))
                .isInstanceOf(HomepageOptimisticLockException.class);

        // Media locked before state lock attempt; ZERO retries, ZERO writes, ZERO cache invalidation
        InOrder order = inOrder(mediaGateway, repo);
        order.verify(mediaGateway).lockAndInspectPinnedRefsInOrder(any());
        order.verify(repo).findStateForUpdate();
        verify(repo, never()).saveRevision(any());
        verify(repo, never()).saveState(any());
        verify(repo, never()).replaceRevisionAssetRefs(any(), anyList());
        verify(cache, never()).invalidateAndAdvanceGeneration();
        verify(cache, never()).invalidateIncludingLastKnownGood();
    }

    @Test
    void restoreRevisionCopiesIntoDraftWithoutPublishing() {
        HomepageConfigurationRepositoryPort repo = mock(HomepageConfigurationRepositoryPort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        IdGeneratorPort ids = mock(IdGeneratorPort.class);
        ClockPort clock = () -> FIXED_NOW;

        UUID livePubId = UUID.randomUUID();
        UUID oldSupersededId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        HomepageRevision oldRev = new HomepageRevision(
                oldSupersededId, 2, HomepageRevisionStatus.SUPERSEDED,
                HomepageDefaultsFactory.defaultPayload(), "old", null, FIXED_NOW, actorId, FIXED_NOW, actorId
        );
        HomepageConfigState currentState = new HomepageConfigState("DEFAULT", livePubId, draftId, 7L, FIXED_NOW, actorId);

        when(repo.findRevisionById(oldSupersededId)).thenReturn(Optional.of(oldRev));
        when(repo.findStateForUpdate()).thenReturn(Optional.of(currentState));
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of());
        when(repo.saveState(any())).thenAnswer(inv -> inv.getArgument(0));

        RestoreHomepageRevisionToDraftUseCase restoreUseCase = new RestoreHomepageRevisionToDraftUseCase(repo, mediaGateway, ids, clock);
        HomepageConfigState nextState = restoreUseCase.execute(new RestoreHomepageRevisionCommand(7L, oldSupersededId, actorId));

        assertThat(nextState.publishedRevisionId()).isEqualTo(livePubId);
        assertThat(nextState.draftRevisionId()).isEqualTo(draftId);
    }

    @Test
    void revokingMediaRightsLocksMediaFirstInvalidatesLastKnownGoodAndVisibilityDowngradeBlocksProtectedAsset() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort mediaGateway = mock(HomepageMediaGatewayPort.class);
        ClockPort clock = () -> FIXED_NOW;
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        UpdateHomepageMediaRightsUseCase rightsUseCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, mediaGateway, clock);

        // INT-F02: Approving PUBLIC_RIGHTS_APPROVED without explicit mediaVersionId must fail closed
        assertThatThrownBy(() -> rightsUseCase.execute(
                new UpdateHomepageMediaRightsCommand(assetId, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "broad", actorId)
        )).isInstanceOf(IllegalArgumentException.class);
        verify(rightsRepo, never()).upsertRights(any(), any(), any(), any(), any());

        // INT-F02: Approving specific version succeeds, validates exact asset/version ownership, and acquires media lock FIRST (INT-F03 / INT-F09)
        com.universe.homepage.domain.HomepageAssetVersionKey exactKey =
                com.universe.homepage.domain.HomepageAssetVersionKey.of(assetId, versionId);
        when(mediaGateway.lockAndInspectPinnedKeysInOrder(List.of(exactKey))).thenReturn(Map.of(exactKey, eligibleInfo(assetId, versionId)));
        when(mediaGateway.lockAndInspectAssetsInOrder(List.of(assetId))).thenReturn(Map.of(assetId, eligibleInfo(assetId, versionId)));
        when(rightsRepo.findRightsByAssetId(assetId)).thenReturn(HomepageRightsStatus.PENDING_RIGHTS);

        rightsUseCase.execute(new UpdateHomepageMediaRightsCommand(
                assetId, versionId, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved v1", actorId
        ));
        InOrder approveOrder = inOrder(mediaGateway, rightsRepo);
        approveOrder.verify(mediaGateway).lockAndInspectPinnedKeysInOrder(List.of(exactKey));
        approveOrder.verify(rightsRepo).upsertVersionRights(assetId, versionId, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved v1", FIXED_NOW, actorId);
        verify(cache, never()).invalidateIncludingLastKnownGood();

        // Revoking at asset level locks media FIRST and invalidates BOTH cache and lastKnownGood
        rightsUseCase.execute(new UpdateHomepageMediaRightsCommand(assetId, HomepageRightsStatus.REVOKED, "Rights expired", actorId));
        verify(mediaGateway).lockAndInspectAssetsInOrder(List.of(assetId));
        verify(cache).invalidateIncludingLastKnownGood();

        // ChangeMediaVisibilityUseCase must lock FOR UPDATE and block PUBLIC -> PRIVATE when Homepage references asset
        HomepageConfigurationRepositoryPort hpRepo = mock(HomepageConfigurationRepositoryPort.class);
        when(hpRepo.findProtectedReferencingRevisionIds(eq(assetId), anyInt())).thenReturn(List.of(UUID.randomUUID()));
        HomepageMediaAssetReferenceCheckAdapter refCheckAdapter = new HomepageMediaAssetReferenceCheckAdapter(hpRepo);
        assertThat(refCheckAdapter.supports(MediaTypeDTO.IMAGE)).isTrue();
        assertThat(refCheckAdapter.supports(MediaTypeDTO.VIDEO)).isTrue();

        MediaAssetRepositoryPort mediaRepo = mock(MediaAssetRepositoryPort.class);
        MediaAsset publicImage = MediaAsset.registerInitial(assetId, MediaType.IMAGE, MediaVisibility.PUBLIC, FIXED_NOW);
        when(mediaRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(publicImage));

        ChangeMediaVisibilityUseCase changeVisibilityUseCase = new ChangeMediaVisibilityUseCase(
                mediaRepo, clock, List.of(refCheckAdapter)
        );
        assertThatThrownBy(() -> changeVisibilityUseCase.execute(new ChangeMediaVisibilityCommand(assetId, MediaVisibility.PRIVATE)))
                .isInstanceOf(MediaAssetReferencedException.class);
        verify(mediaRepo, never()).save(any());
    }

    private static PublicHomepageSnapshotDTO snapshotForRev(int revNumber) {
        PublicHomepageSnapshotDTO def = PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        return new PublicHomepageSnapshotDTO(
                UUID.randomUUID(), revNumber, false,
                def.hero(), def.novel(), def.screen(), def.wiki(), def.community(), def.footer()
        );
    }

    private static HomepageConfigurationPayload payloadWithTwoAssets(UUID a1, UUID v1, UUID a2, UUID v2) {
        Map<HomepageSceneKey, HomepageSceneConfig> map = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            map.put(key, new HomepageSceneConfig(
                    key, a1, v1, a2, v2,
                    false, null, null, false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
        }
        return new HomepageConfigurationPayload(2, map);
    }

    private static HomepageMediaAssetInfo eligibleInfo(UUID assetId, UUID versionId) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, 1, "IMAGE", "PUBLIC", "ACTIVE",
                "art.webp", "image/webp", 120_000L,
                "https://res.cloudinary.com/demo/image/upload/art.webp",
                "https://res.cloudinary.com/demo/image/upload/w_600/art.webp",
                false
        );
    }
}
