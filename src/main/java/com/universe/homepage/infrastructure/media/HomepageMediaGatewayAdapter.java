package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery;
import com.universe.media.contracts.dto.MediaAssetCandidateDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Media gateway adapter interacting exclusively through {@link MediaContract} public contracts.
 *
 * <p>Supports exact pinned immutable {@code (assetId, versionId)} lookup and public delivery URL resolution
 * (ADM-F05): never substitutes the asset's current version when a pinned version ID is explicitly provided.
 * Never touches Media domain, JPA repositories, or MS08 protected storage/HLS internals.
 */
@Component
public class HomepageMediaGatewayAdapter implements HomepageMediaGatewayPort {

    private static final String THUMB_VARIANT = "w600";
    private static final String DEFAULT_PICKER_CLIENT_TAG = "homepage";

    private final MediaContract mediaContract;

    public HomepageMediaGatewayAdapter(MediaContract mediaContract) {
        this.mediaContract = Objects.requireNonNull(mediaContract, "mediaContract must not be null");
    }

    @Override
    public Map<UUID, HomepageMediaAssetInfo> inspectAssets(Collection<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> distinct = assetIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return Map.of();
        }

        Map<UUID, String> publicSourceUrls = mediaContract.resolvePublicImageDeliveryUrls(distinct, (String) null, true);
        Map<UUID, String> publicThumbUrls = mediaContract.resolvePublicImageDeliveryUrls(distinct, THUMB_VARIANT, true);

        Map<UUID, HomepageMediaAssetInfo> result = new LinkedHashMap<>();
        for (UUID assetId : distinct) {
            Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(assetId);
            if (detailOpt.isEmpty()) {
                continue;
            }
            MediaAssetDetailDTO detail = detailOpt.get();
            result.put(assetId, toInfoForVersion(
                    detail,
                    detail.currentVersion(),
                    detail.currentVersion() != null,
                    publicSourceUrls.get(assetId),
                    publicThumbUrls.get(assetId)
            ));
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> inspectPinnedRefs(Collection<HomepageAssetVersionRef> refs) {
        if (refs == null || refs.isEmpty()) {
            return Map.of();
        }
        Set<HomepageAssetVersionKey> distinctKeys = collectDistinctKeys(refs);
        if (distinctKeys.isEmpty()) {
            return Map.of();
        }

        Set<UUID> assetIds = new LinkedHashSet<>();
        for (HomepageAssetVersionKey key : distinctKeys) {
            assetIds.add(key.assetId());
        }
        Map<UUID, MediaAssetDetailDTO> detailsById = new HashMap<>();
        for (UUID assetId : assetIds) {
            mediaContract.getAssetDetail(assetId).ifPresent(d -> detailsById.put(assetId, d));
        }
        return resolvePinnedKeys(distinctKeys, detailsById);
    }

    @Override
    public Map<UUID, HomepageMediaAssetInfo> lockAndInspectAssetsInOrder(List<UUID> sortedAssetIds) {
        if (sortedAssetIds == null || sortedAssetIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> sortedDistinct = sortedAssetIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();

        Map<UUID, MediaAssetDetailDTO> lockedDetails = lockAssetsInOrder(sortedDistinct);
        Map<UUID, String> publicSourceUrls = mediaContract.resolvePublicImageDeliveryUrls(sortedDistinct, (String) null, true);
        Map<UUID, String> publicThumbUrls = mediaContract.resolvePublicImageDeliveryUrls(sortedDistinct, THUMB_VARIANT, true);

        Map<UUID, HomepageMediaAssetInfo> result = new HashMap<>();
        for (Map.Entry<UUID, MediaAssetDetailDTO> entry : lockedDetails.entrySet()) {
            UUID id = entry.getKey();
            MediaAssetDetailDTO detail = entry.getValue();
            result.put(id, toInfoForVersion(
                    detail,
                    detail.currentVersion(),
                    detail.currentVersion() != null,
                    publicSourceUrls.get(id),
                    publicThumbUrls.get(id)
            ));
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedRefsInOrder(
            Collection<HomepageAssetVersionRef> refs
    ) {
        if (refs == null || refs.isEmpty()) {
            return Map.of();
        }
        Set<HomepageAssetVersionKey> distinctKeys = collectDistinctKeys(refs);
        if (distinctKeys.isEmpty()) {
            return Map.of();
        }

        // Global Lock Order: acquire FOR UPDATE on all distinct MediaAssets in deterministic ascending UUID order FIRST
        Set<UUID> sortedAssetIds = new TreeSet<>();
        for (HomepageAssetVersionKey key : distinctKeys) {
            sortedAssetIds.add(key.assetId());
        }
        Map<UUID, MediaAssetDetailDTO> lockedDetails = lockAssetsInOrder(List.copyOf(sortedAssetIds));
        return resolvePinnedKeys(distinctKeys, lockedDetails);
    }

    @Override
    public List<HomepageMediaAssetInfo> listPickerCandidates(String clientTag, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 30));
        String effectiveTag = (clientTag == null || clientTag.isBlank()) ? DEFAULT_PICKER_CLIENT_TAG : clientTag.trim();
        List<MediaAssetCandidateDTO> candidates = mediaContract.findActiveAssetsByClientTagKeyset(
                new FindActiveMediaAssetsKeysetQuery(effectiveTag, null, null, null, safeLimit)
        );
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = candidates.stream().map(MediaAssetCandidateDTO::assetId).filter(Objects::nonNull).toList();
        Map<UUID, HomepageMediaAssetInfo> inspected = inspectAssets(ids);
        List<HomepageMediaAssetInfo> ordered = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            HomepageMediaAssetInfo info = inspected.get(id);
            if (info != null) {
                ordered.add(info);
            }
        }
        return List.copyOf(ordered);
    }

    private Map<UUID, MediaAssetDetailDTO> lockAssetsInOrder(List<UUID> sortedDistinctAssetIds) {
        Map<UUID, MediaAssetDetailDTO> lockedDetails = new LinkedHashMap<>();
        for (UUID assetId : sortedDistinctAssetIds) {
            try {
                MediaAssetDetailDTO detail = mediaContract.lockAndValidateActiveAsset(assetId, null);
                if (detail != null) {
                    lockedDetails.put(assetId, detail);
                }
            } catch (RuntimeException ex) {
                // Fallback to read inspection so validator surfaces exact structured blocker
                mediaContract.getAssetDetail(assetId).ifPresent(d -> lockedDetails.put(assetId, d));
            }
        }
        return lockedDetails;
    }

    private Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> resolvePinnedKeys(
            Set<HomepageAssetVersionKey> distinctKeys,
            Map<UUID, MediaAssetDetailDTO> detailsById
    ) {
        // Batch-resolve current-version URLs ONLY for unpinned keys (versionId == null)
        Set<UUID> unpinnedAssetIds = new LinkedHashSet<>();
        for (HomepageAssetVersionKey key : distinctKeys) {
            if (key.versionId() == null) {
                unpinnedAssetIds.add(key.assetId());
            }
        }
        Map<UUID, String> unpinnedSourceUrls = unpinnedAssetIds.isEmpty()
                ? Map.of()
                : mediaContract.resolvePublicImageDeliveryUrls(unpinnedAssetIds, (String) null, true);
        Map<UUID, String> unpinnedThumbUrls = unpinnedAssetIds.isEmpty()
                ? Map.of()
                : mediaContract.resolvePublicImageDeliveryUrls(unpinnedAssetIds, THUMB_VARIANT, true);

        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> result = new LinkedHashMap<>();
        for (HomepageAssetVersionKey key : distinctKeys) {
            MediaAssetDetailDTO detail = detailsById.get(key.assetId());
            if (detail == null) {
                continue;
            }
            if (key.versionId() == null) {
                result.put(key, toInfoForVersion(
                        detail,
                        detail.currentVersion(),
                        detail.currentVersion() != null,
                        unpinnedSourceUrls.get(key.assetId()),
                        unpinnedThumbUrls.get(key.assetId())
                ));
            } else {
                // Exact pinned immutable version lookup — NEVER fall back to currentVersion when missing!
                Optional<MediaVersionDTO> pinnedVersionOpt = mediaContract.getAssetVersion(key.assetId(), key.versionId());
                if (pinnedVersionOpt.isEmpty()
                        && detail.currentVersion() != null
                        && key.versionId().equals(detail.currentVersion().id())) {
                    // Support lightweight contract stubs where currentVersion matches exact pinned ID
                    pinnedVersionOpt = Optional.of(detail.currentVersion());
                }
                if (pinnedVersionOpt.isEmpty()) {
                    result.put(key, toInfoForVersion(detail, null, false, null, null));
                    continue;
                }
                MediaVersionDTO pinnedVersion = pinnedVersionOpt.get();
                String versionSourceUrl = mediaContract
                        .resolvePublicImageVersionDeliveryUrl(key.assetId(), key.versionId(), null, true)
                        .orElse(null);
                String versionThumbUrl = mediaContract
                        .resolvePublicImageVersionDeliveryUrl(key.assetId(), key.versionId(), THUMB_VARIANT, true)
                        .orElse(versionSourceUrl);
                result.put(key, toInfoForVersion(detail, pinnedVersion, true, versionSourceUrl, versionThumbUrl));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static Set<HomepageAssetVersionKey> collectDistinctKeys(Collection<HomepageAssetVersionRef> refs) {
        Set<HomepageAssetVersionKey> keys = new LinkedHashSet<>();
        for (HomepageAssetVersionRef ref : refs) {
            if (ref != null && ref.mediaAssetId() != null) {
                keys.add(HomepageAssetVersionKey.of(ref));
            }
        }
        return keys;
    }

    private static HomepageMediaAssetInfo toInfoForVersion(
            MediaAssetDetailDTO detail,
            MediaVersionDTO version,
            boolean versionExists,
            String resolvedPublicImageUrl,
            String resolvedThumbUrl
    ) {
        UUID versionId = version != null ? version.id() : null;
        int versionNumber = version != null ? version.versionNumber() : 0;
        String origFilename = version != null ? version.originalFilename() : null;
        String mimeType = version != null ? version.mimeType() : null;
        long sizeBytes = version != null ? version.sizeBytes() : 0L;

        boolean isActive = detail.status() == MediaAssetStatusDTO.ACTIVE;
        boolean isPublic = detail.visibility() == MediaVisibilityDTO.PUBLIC;
        boolean isImage = detail.mediaType() == MediaTypeDTO.IMAGE;
        boolean isVideo = detail.mediaType() == MediaTypeDTO.VIDEO;

        String resolvedUrl = null;
        boolean protectedSource = false;

        if (!versionExists || version == null) {
            resolvedUrl = null;
        } else if (isImage) {
            resolvedUrl = sanitizePublicHttpsUrl(resolvedPublicImageUrl);
            if (resolvedUrl == null && isActive && isPublic) {
                resolvedUrl = sanitizePublicHttpsUrl(version.publicUrl());
            }
        } else if (isVideo) {
            String candidateVideoUrl = sanitizePublicHttpsUrl(version.publicUrl());
            if (candidateVideoUrl == null || isProtectedStorageUrl(candidateVideoUrl)) {
                protectedSource = true;
            } else {
                resolvedUrl = candidateVideoUrl;
            }
        } else {
            protectedSource = true;
        }

        String resolvedThumb = versionExists ? sanitizePublicHttpsUrl(resolvedThumbUrl) : null;
        if (resolvedThumb == null && isImage && versionExists) {
            resolvedThumb = resolvedUrl;
        }

        return new HomepageMediaAssetInfo(
                detail.id(),
                versionId,
                versionNumber,
                versionExists,
                detail.mediaType() != null ? detail.mediaType().name() : "UNKNOWN",
                detail.visibility() != null ? detail.visibility().name() : "PRIVATE",
                detail.status() != null ? detail.status().name() : "DELETED",
                origFilename,
                mimeType,
                sizeBytes,
                resolvedUrl,
                resolvedThumb,
                protectedSource
        );
    }

    private static String sanitizePublicHttpsUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String trimmed = url.trim();
        if (!trimmed.startsWith("https://")) {
            return null;
        }
        if (trimmed.contains("/media/assets/") && trimmed.contains("/content")) {
            return null;
        }
        return trimmed;
    }

    private static boolean isProtectedStorageUrl(String url) {
        String lower = url.toLowerCase();
        return lower.contains("backblazeb2.com")
                || lower.contains("r2-hls-private")
                || lower.contains("r2-movie")
                || lower.contains(".m3u8");
    }
}
