package com.universe.homepage.application;

import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.UpdateHomepageMediaRightsUseCase;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.infrastructure.media.HomepageMediaGatewayAdapter;
import com.universe.homepage.infrastructure.persistence.HomepageMediaRightsJpaEntity;
import com.universe.homepage.infrastructure.persistence.HomepageMediaRightsPersistenceAdapter;
import com.universe.homepage.infrastructure.persistence.HomepageMediaVersionRightsId;
import com.universe.homepage.infrastructure.persistence.HomepageMediaVersionRightsJpaEntity;
import com.universe.homepage.infrastructure.persistence.SpringDataHomepageMediaRightsJpaRepository;
import com.universe.homepage.infrastructure.persistence.SpringDataHomepageMediaVersionRightsJpaRepository;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetInspectionDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * INT-F09 regression suite: verifies authoritative Media asset/version ownership validation
 * before persisting version-specific usage-rights decisions, asset-wide REVOKED kill-switch
 * precedence, non-inheritance across versions, and failure isolation without cache corruption.
 */
class HomepageMediaRightsIdentityValidationTest {

    private static final Instant NOW = Instant.parse("2026-12-16T08:30:00Z");
    private static final ClockPort CLOCK = () -> NOW;

    @Test
    @DisplayName("INT-F09-1: Valid exact asset/version approval acquires Media lock first and persists without invalidating cache")
    void validExactAssetVersionApprovalPersistsAfterLockingMediaFirst() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        HomepageAssetVersionKey key = HomepageAssetVersionKey.of(assetA, verV1);

        when(gateway.lockAndInspectPinnedKeysInOrder(List.of(key)))
                .thenReturn(Map.of(key, assetVersionInfo(assetA, verV1, true)));
        when(rightsRepo.findRightsByAssetId(assetA)).thenReturn(HomepageRightsStatus.PENDING_RIGHTS);

        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, gateway, CLOCK);
        useCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved V1", actor
        ));

        InOrder order = inOrder(gateway, rightsRepo);
        order.verify(gateway).lockAndInspectPinnedKeysInOrder(List.of(key));
        order.verify(rightsRepo).upsertVersionRights(assetA, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Approved V1", NOW, actor);
        verify(cache, never()).invalidateIncludingLastKnownGood();
        verify(cache, never()).invalidateAndAdvanceGeneration();
    }

    @Test
    @DisplayName("INT-F09-2: Missing Media asset is rejected before persistence and never invalidates cache")
    void missingMediaAssetRejectedWithoutPersistingOrInvalidatingCache() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID missingAsset = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        when(gateway.lockAndInspectPinnedKeysInOrder(any())).thenReturn(Map.of());
        when(gateway.lockAndInspectAssetsInOrder(any())).thenReturn(Map.of());

        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, gateway, CLOCK);

        assertThatThrownBy(() -> useCase.execute(new UpdateHomepageMediaRightsCommand(
                missingAsset, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Missing asset", actor
        ))).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> useCase.execute(new UpdateHomepageMediaRightsCommand(
                missingAsset, HomepageRightsStatus.REVOKED, "Missing asset revoke", actor
        ))).isInstanceOf(IllegalArgumentException.class);

        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());
        verify(rightsRepo, never()).upsertRights(any(), any(), any(), any(), any());
        verify(cache, never()).invalidateIncludingLastKnownGood();
    }

    @Test
    @DisplayName("INT-F09-3: Missing Media version is rejected before persistence and never invalidates cache")
    void missingMediaVersionRejectedWithoutPersistingOrInvalidatingCache() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID assetA = UUID.randomUUID();
        UUID nonexistentVer = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        HomepageAssetVersionKey key = HomepageAssetVersionKey.of(assetA, nonexistentVer);

        when(gateway.lockAndInspectPinnedKeysInOrder(any()))
                .thenReturn(Map.of(key, assetVersionInfo(assetA, null, false)));

        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, gateway, CLOCK);

        assertThatThrownBy(() -> useCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, nonexistentVer, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "No such version", actor
        ))).isInstanceOf(IllegalArgumentException.class);

        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());
        verify(cache, never()).invalidateIncludingLastKnownGood();
    }

    @Test
    @DisplayName("INT-F09-4: Version belonging to another asset is rejected end-to-end through HomepageMediaGatewayAdapter")
    void versionBelongingToAnotherAssetRejectedEndToEnd() {
        MediaContract mediaContract = mock(MediaContract.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);

        UUID assetA = UUID.randomUUID();
        UUID assetB = UUID.randomUUID();
        UUID verOfA = UUID.randomUUID();
        UUID verOfB = UUID.randomUUID();
        UUID actor = UUID.randomUUID();

        MediaVersionDTO dtoOfA = new MediaVersionDTO(verOfA, assetA, 1, "https://res.cloudinary.com/demo/image/upload/v1/a.webp", "image/webp", 10_000L, "a.webp", NOW);
        MediaVersionDTO dtoOfB = new MediaVersionDTO(verOfB, assetB, 1, "https://res.cloudinary.com/demo/image/upload/v1/b.webp", "image/webp", 10_000L, "b.webp", NOW);
        MediaAssetDetailDTO detailA = new MediaAssetDetailDTO(assetA, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW, dtoOfA);

        when(mediaContract.getAssetDetail(assetA)).thenReturn(Optional.of(detailA));
        when(mediaContract.lockAndInspectAsset(assetA, null)).thenReturn(
                new MediaAssetInspectionDTO(assetA, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1)
        );
        // Even if a faulty contract stub returned verOfB (whose assetId == assetB), gateway MUST filter by assetA!
        when(mediaContract.getAssetVersion(assetA, verOfB)).thenReturn(Optional.of(dtoOfB));

        HomepageMediaGatewayAdapter realGateway = new HomepageMediaGatewayAdapter(mediaContract);
        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, realGateway, CLOCK);

        assertThatThrownBy(() -> useCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verOfB, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Cross-asset attempt", actor
        ))).isInstanceOf(IllegalArgumentException.class);

        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());
        verify(cache, never()).invalidateIncludingLastKnownGood();
    }

    @Test
    @DisplayName("INT-F09-5 & 6: Asset-wide REVOKED kill-switch remains authoritative and V1 approval never approves V2")
    void assetWideRevocationRemainsAuthoritativeAndV1ApprovalDoesNotApproveV2() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID verV2 = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        HomepageAssetVersionKey k1 = HomepageAssetVersionKey.of(assetA, verV1);

        when(gateway.lockAndInspectPinnedKeysInOrder(any())).thenReturn(Map.of(k1, assetVersionInfo(assetA, verV1, true)));
        when(rightsRepo.findRightsByAssetId(assetA)).thenReturn(HomepageRightsStatus.REVOKED);

        // 5a. Cannot approve a version while asset-wide REVOKED kill-switch is active
        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, gateway, CLOCK);
        assertThatThrownBy(() -> useCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verV1, HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED, "Try bypass revoke", actor
        ))).isInstanceOf(IllegalStateException.class);
        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());
        verify(cache, never()).invalidateIncludingLastKnownGood();

        // 5b & 6. Persistence adapter enforces: V1 approved does NOT approve V2, and asset-level REVOKED overrides V1!
        SpringDataHomepageMediaRightsJpaRepository assetJpa = mock(SpringDataHomepageMediaRightsJpaRepository.class);
        SpringDataHomepageMediaVersionRightsJpaRepository verJpa = mock(SpringDataHomepageMediaVersionRightsJpaRepository.class);
        HomepageMediaRightsPersistenceAdapter persistence = new HomepageMediaRightsPersistenceAdapter(assetJpa, verJpa);

        HomepageMediaVersionRightsJpaEntity v1Row = new HomepageMediaVersionRightsJpaEntity();
        v1Row.setId(new HomepageMediaVersionRightsId(assetA.toString(), verV1.toString()));
        v1Row.setRightsStatus(HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED.name());

        when(assetJpa.findByMediaAssetIdIn(anyCollection())).thenReturn(List.of());
        when(verJpa.findByIdMediaAssetIdIn(anyCollection())).thenReturn(List.of(v1Row));

        Map<HomepageAssetVersionKey, HomepageRightsStatus> resolvedBeforeRevoke = persistence.findRightsByAssetVersionKeys(
                List.of(HomepageAssetVersionKey.of(assetA, verV1), HomepageAssetVersionKey.of(assetA, verV2))
        );
        assertThat(resolvedBeforeRevoke.get(HomepageAssetVersionKey.of(assetA, verV1)))
                .isEqualTo(HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED);
        assertThat(resolvedBeforeRevoke.get(HomepageAssetVersionKey.of(assetA, verV2)))
                .isEqualTo(HomepageRightsStatus.PENDING_RIGHTS);

        // Now asset-wide REVOKED exists -> overrides V1 fail-closed!
        HomepageMediaRightsJpaEntity assetRevokedRow = new HomepageMediaRightsJpaEntity();
        assetRevokedRow.setMediaAssetId(assetA.toString());
        assetRevokedRow.setRightsStatus(HomepageRightsStatus.REVOKED.name());
        when(assetJpa.findByMediaAssetIdIn(anyCollection())).thenReturn(List.of(assetRevokedRow));

        Map<HomepageAssetVersionKey, HomepageRightsStatus> resolvedAfterRevoke = persistence.findRightsByAssetVersionKeys(
                List.of(HomepageAssetVersionKey.of(assetA, verV1), HomepageAssetVersionKey.of(assetA, verV2))
        );
        assertThat(resolvedAfterRevoke.get(HomepageAssetVersionKey.of(assetA, verV1)))
                .isEqualTo(HomepageRightsStatus.REVOKED);
        assertThat(resolvedAfterRevoke.get(HomepageAssetVersionKey.of(assetA, verV2)))
                .isEqualTo(HomepageRightsStatus.REVOKED);
    }

    @Test
    @DisplayName("INT-F09-7: Legitimate revocation of an existing historical version succeeds and invalidates cache")
    void revokingExistingHistoricalVersionSucceedsAndInvalidatesCache() {
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        PublicHomepageSnapshotCachePort cache = mock(PublicHomepageSnapshotCachePort.class);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID assetA = UUID.randomUUID();
        UUID verV1 = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        HomepageAssetVersionKey key = HomepageAssetVersionKey.of(assetA, verV1);

        // Even an ARCHIVED asset with historical V1 can still be legitimately revoked
        HomepageMediaAssetInfo archivedV1 = new HomepageMediaAssetInfo(
                assetA, verV1, 1, true, "IMAGE", "PUBLIC", "ARCHIVED",
                "old.webp", "image/webp", 20_000L, null, null, false
        );
        when(gateway.lockAndInspectPinnedKeysInOrder(any())).thenReturn(Map.of(key, archivedV1));

        UpdateHomepageMediaRightsUseCase useCase = new UpdateHomepageMediaRightsUseCase(rightsRepo, cache, gateway, CLOCK);
        useCase.execute(new UpdateHomepageMediaRightsCommand(
                assetA, verV1, HomepageRightsStatus.REVOKED, "Historical license ended", actor
        ));

        verify(rightsRepo).upsertVersionRights(assetA, verV1, HomepageRightsStatus.REVOKED, "Historical license ended", NOW, actor);
        verify(cache).invalidateIncludingLastKnownGood();
    }

    private static HomepageMediaAssetInfo assetVersionInfo(UUID assetId, UUID versionId, boolean exists) {
        return new HomepageMediaAssetInfo(
                assetId, versionId, exists ? 1 : 0, exists,
                "IMAGE", "PUBLIC", "ACTIVE",
                exists ? "v1.webp" : null, exists ? "image/webp" : null, exists ? 64_000L : 0L,
                exists ? "https://res.cloudinary.com/demo/image/upload/v1/v1.webp" : null,
                exists ? "https://res.cloudinary.com/demo/image/upload/v1/v1.webp" : null,
                false
        );
    }
}
