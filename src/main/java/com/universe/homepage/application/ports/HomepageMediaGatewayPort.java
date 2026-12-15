package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Outbound port decoupling Homepage application use cases from Media module contracts.
 */
public interface HomepageMediaGatewayPort {

    /**
     * Batch-resolves current-version metadata and approved public delivery URLs for the specified asset IDs.
     */
    Map<UUID, HomepageMediaAssetInfo> inspectAssets(Collection<UUID> assetIds);

    /**
     * Resolves exact pinned version metadata and public delivery URLs for each {@link HomepageAssetVersionRef}.
     *
     * <p>When {@code ref.mediaVersionId() != null}, resolves ONLY that exact immutable version (never substituting
     * the asset's current version if missing or mismatched). When {@code ref.mediaVersionId() == null}, resolves
     * the asset's current version for initial selection.
     */
    Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> inspectPinnedRefs(Collection<HomepageAssetVersionRef> refs);

    /**
     * Acquires pessimistic FOR UPDATE locks on referenced MediaAsset rows in deterministic ascending UUID order
     * (Global Lock Order: MediaAsset FIRST -> Homepage state/refs SECOND) and returns authoritative locked metadata.
     */
    Map<UUID, HomepageMediaAssetInfo> lockAndInspectAssetsInOrder(List<UUID> sortedAssetIds);

    /**
     * Acquires pessimistic FOR UPDATE locks on all distinct referenced MediaAsset rows in deterministic ascending
     * UUID order FIRST, then resolves each exact pinned {@code (mediaAssetId, mediaVersionId)} reference without
     * ever silently substituting a newer version.
     */
    Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedRefsInOrder(
            Collection<HomepageAssetVersionRef> refs
    );

    /**
     * Lists bounded active public image/video candidates for the Admin Media Picker.
     */
    List<HomepageMediaAssetInfo> listPickerCandidates(String clientTag, int limit);
}
