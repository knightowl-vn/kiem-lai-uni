package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
     * UUID order FIRST, then resolves each exact pinned {@code (mediaAssetId, mediaVersionId)} key without
     * ever silently substituting a newer version.
     */
    Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedKeysInOrder(
            Collection<HomepageAssetVersionKey> keys
    );

    /**
     * Acquires pessimistic FOR UPDATE locks on all distinct referenced MediaAsset rows in deterministic ascending
     * UUID order FIRST, then resolves each exact pinned {@code (mediaAssetId, mediaVersionId)} reference without
     * ever silently substituting a newer version.
     */
    Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedRefsInOrder(
            Collection<HomepageAssetVersionRef> refs
    );

    /**
     * Lists bounded active public image/video candidates for the Admin Media Picker (first page).
     */
    List<HomepageMediaAssetInfo> listPickerCandidates(String clientTag, int limit);

    /**
     * Lists a bounded keyset-paginated page of active Media candidates for the Admin Media Picker.
     */
    HomepageMediaCandidatePage listPickerCandidatesPage(
            String clientTag,
            Instant upperBound,
            Instant afterCreatedAt,
            UUID afterAssetId,
            int limit
    );

    /**
     * Uploads a validated Homepage image through the authoritative Media module contract, assigning the
     * server-controlled {@code homepage} client tag, generating a best-effort thumbnail variant, and returning
     * the newly registered asset/version metadata without granting public usage-rights approval.
     */
    HomepageMediaAssetInfo uploadHomepageImage(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename
    );

    /**
     * Uploads a validated Homepage decorative MP4 video through the authoritative Media module contract
     * using the trusted {@code homepage.video} purpose into {@code r2-homepage} without granting
     * public usage-rights approval or triggering MS08 HLS packaging.
     */
    default HomepageMediaAssetInfo uploadHomepageVideo(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename
    ) {
        throw new UnsupportedOperationException("uploadHomepageVideo is not supported by this HomepageMediaGatewayPort implementation.");
    }

    /**
     * Looks up an existing ACTIVE/PUBLIC/IMAGE Homepage poster previously generated for the exact
     * {@code (videoVersionId, posterKey)} tuple so repeated selections or retries reuse the exact
     * same Cloudinary poster without duplicate FFmpeg work or duplicate uploads (CLOSE05-MASTER).
     */
    default Optional<HomepageMediaAssetInfo> findReusableVideoPoster(UUID videoVersionId, String posterKey) {
        return Optional.empty();
    }

    /**
     * Returns all bounded candidate posters matching {@code (videoVersionId, posterKey)} so application
     * use cases can enforce complete Homepage eligibility and explicit revocation checks before reuse (CLOSE06).
     */
    default List<HomepageMediaAssetInfo> findReusableVideoPosters(UUID videoVersionId, String posterKey) {
        return findReusableVideoPoster(videoVersionId, posterKey).map(List::of).orElseGet(List::of);
    }

    /**
     * Uploads a validated Homepage video poster image through {@link com.universe.media.contracts.interfaces.MediaContract}
     * using a deterministic {@code homepage.poster.*} clientTag so MediaStorageRoutingService routes it to
     * Cloudinary {@code kiemlai/homepage/} and future lookups can deterministically reuse it.
     */
    default HomepageMediaAssetInfo uploadHomepageVideoPoster(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename,
            UUID videoVersionId,
            String posterKey
    ) {
        return uploadHomepageImage(content, sizeBytes, mimeType, originalFilename);
    }

    /**
     * Streams an authoritative stored Homepage VIDEO version into a bounded local temporary file
     * exclusively through {@link com.universe.media.contracts.interfaces.MediaContract} (never user-supplied URLs).
     */
    default Path downloadAuthoritativeVideoToTempFile(UUID videoAssetId, UUID videoVersionId, long maxBytes) {
        throw new UnsupportedOperationException("downloadAuthoritativeVideoToTempFile is not supported by this HomepageMediaGatewayPort implementation.");
    }

    record HomepageMediaCandidatePage(
            List<HomepageMediaAssetInfo> items,
            boolean hasMore,
            Instant upperBound,
            Instant nextAfterCreatedAt,
            UUID nextAfterAssetId
    ) {
        public HomepageMediaCandidatePage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
