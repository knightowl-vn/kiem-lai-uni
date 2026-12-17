package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery;
import com.universe.media.contracts.dto.GenerateImageVariantRequestDTO;
import com.universe.media.contracts.dto.MediaAssetCandidateDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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

    private static final Logger log = LoggerFactory.getLogger(HomepageMediaGatewayAdapter.class);
    private static final String THUMB_VARIANT = "w600";
    private static final int THUMB_VARIANT_WIDTH = 600;
    private static final String DEFAULT_PICKER_CLIENT_TAG = "homepage";
    private static final int MAX_PICKER_CLIENT_TAG_LENGTH = 64;

    private final MediaContract mediaContract;
    private final ClockPort clock;

    @Autowired
    public HomepageMediaGatewayAdapter(MediaContract mediaContract, ClockPort clock) {
        this.mediaContract = Objects.requireNonNull(mediaContract, "mediaContract must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public HomepageMediaGatewayAdapter(MediaContract mediaContract) {
        this(mediaContract, Instant::now);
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
            String resolvedVideoUrl = resolveAuthoritativeVideoUrl(detail, detail.currentVersion());
            result.put(assetId, toInfoForVersion(
                    detail,
                    detail.currentVersion(),
                    detail.currentVersion() != null,
                    publicSourceUrls.get(assetId),
                    publicThumbUrls.get(assetId),
                    resolvedVideoUrl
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
            String resolvedVideoUrl = resolveAuthoritativeVideoUrl(detail, detail.currentVersion());
            result.put(id, toInfoForVersion(
                    detail,
                    detail.currentVersion(),
                    detail.currentVersion() != null,
                    publicSourceUrls.get(id),
                    publicThumbUrls.get(id),
                    resolvedVideoUrl
            ));
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedKeysInOrder(
            Collection<HomepageAssetVersionKey> keys
    ) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        Set<HomepageAssetVersionKey> distinctKeys = new LinkedHashSet<>();
        for (HomepageAssetVersionKey key : keys) {
            if (key != null && key.assetId() != null) {
                distinctKeys.add(key);
            }
        }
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
    public Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockAndInspectPinnedRefsInOrder(
            Collection<HomepageAssetVersionRef> refs
    ) {
        if (refs == null || refs.isEmpty()) {
            return Map.of();
        }
        return lockAndInspectPinnedKeysInOrder(collectDistinctKeys(refs));
    }

    @Override
    public List<HomepageMediaAssetInfo> listPickerCandidates(String clientTag, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 30));
        String effectiveTag = resolveEffectiveClientTag(clientTag);
        Instant createdBeforeUpperBound = Objects.requireNonNull(clock.now(), "clock.now() must not be null");
        List<MediaAssetCandidateDTO> candidates = mediaContract.findActiveAssetsByClientTagKeyset(
                FindActiveMediaAssetsKeysetQuery.firstPage(effectiveTag, createdBeforeUpperBound, safeLimit)
        );
        return inspectCandidateIdsInOrder(candidates);
    }

    @Override
    public HomepageMediaCandidatePage listPickerCandidatesPage(
            String clientTag,
            Instant upperBound,
            Instant afterCreatedAt,
            UUID afterAssetId,
            int limit
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 30));
        String effectiveTag = resolveEffectiveClientTag(clientTag);
        if ((afterCreatedAt == null) != (afterAssetId == null)) {
            throw new IllegalArgumentException("Con trỏ phân trang Media không hợp lệ.");
        }

        Instant effectiveUpperBound = upperBound != null
                ? upperBound
                : Objects.requireNonNull(clock.now(), "clock.now() must not be null");

        int fetchSize = safeLimit + 1;
        FindActiveMediaAssetsKeysetQuery query = (afterCreatedAt == null)
                ? FindActiveMediaAssetsKeysetQuery.firstPage(effectiveTag, effectiveUpperBound, fetchSize)
                : FindActiveMediaAssetsKeysetQuery.nextPage(effectiveTag, effectiveUpperBound, afterCreatedAt, afterAssetId, fetchSize);

        List<MediaAssetCandidateDTO> rawCandidates = mediaContract.findActiveAssetsByClientTagKeyset(query);
        if (rawCandidates == null || rawCandidates.isEmpty()) {
            return new HomepageMediaCandidatePage(List.of(), false, effectiveUpperBound, null, null);
        }

        boolean hasMore = rawCandidates.size() > safeLimit;
        List<MediaAssetCandidateDTO> pageCandidates = hasMore
                ? rawCandidates.subList(0, safeLimit)
                : rawCandidates;

        List<HomepageMediaAssetInfo> items = inspectCandidateIdsInOrder(pageCandidates);
        MediaAssetCandidateDTO lastCandidate = pageCandidates.get(pageCandidates.size() - 1);
        return new HomepageMediaCandidatePage(
                items,
                hasMore,
                effectiveUpperBound,
                hasMore ? lastCandidate.createdAt() : null,
                hasMore ? lastCandidate.assetId() : null
        );
    }

    @Override
    public HomepageMediaAssetInfo uploadHomepageImage(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename
    ) {
        Objects.requireNonNull(content, "content must not be null");
        UploadMediaAssetRequestDTO uploadRequest = new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                mimeType,
                MediaTypeDTO.IMAGE,
                MediaVisibilityDTO.PUBLIC,
                originalFilename,
                DEFAULT_PICKER_CLIENT_TAG
        );
        UploadMediaAssetResponseDTO response = mediaContract.uploadAsset(uploadRequest);
        if (response == null || response.assetId() == null) {
            throw new IllegalStateException("MediaContract returned empty assetId after Homepage image upload.");
        }
        UUID assetId = response.assetId();

        // Best-effort w600 thumbnail variant for fast picker/overview rendering
        try {
            mediaContract.generateImageVariant(new GenerateImageVariantRequestDTO(assetId, THUMB_VARIANT_WIDTH));
        } catch (RuntimeException ex) {
            log.warn("Best-effort w{} variant generation failed for Homepage image asset [{}]: {}",
                    THUMB_VARIANT_WIDTH, assetId, ex.getMessage());
        }

        HomepageMediaAssetInfo inspected = inspectAssets(List.of(assetId)).get(assetId);
        if (inspected == null || inspected.currentVersionId() == null) {
            throw new IllegalStateException("Uploaded Homepage image asset [" + assetId + "] could not be inspected.");
        }
        return inspected;
    }

    @Override
    public HomepageMediaAssetInfo uploadHomepageVideo(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename
    ) {
        Objects.requireNonNull(content, "content must not be null");
        UploadMediaAssetResponseDTO response = mediaContract.uploadHomepageDecorativeVideo(
                content,
                sizeBytes,
                mimeType,
                originalFilename
        );
        if (response == null || response.assetId() == null) {
            throw new IllegalStateException("MediaContract returned empty assetId after Homepage video upload.");
        }
        UUID assetId = response.assetId();
        HomepageMediaAssetInfo inspected = inspectAssets(List.of(assetId)).get(assetId);
        if (inspected == null || inspected.currentVersionId() == null) {
            throw new IllegalStateException("Uploaded Homepage video asset [" + assetId + "] could not be inspected.");
        }
        return inspected;
    }

    @Override
    public Optional<HomepageMediaAssetInfo> findReusableVideoPoster(UUID videoVersionId, String posterKey) {
        List<HomepageMediaAssetInfo> all = findReusableVideoPosters(videoVersionId, posterKey);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    @Override
    public List<HomepageMediaAssetInfo> findReusableVideoPosters(UUID videoVersionId, String posterKey) {
        if (videoVersionId == null) {
            return List.of();
        }
        String posterTag = buildPosterClientTag(videoVersionId, posterKey);
        Instant upperBound = Objects.requireNonNull(clock.now(), "clock.now() must not be null");
        List<MediaAssetCandidateDTO> candidates = mediaContract.findActiveAssetsByClientTagKeyset(
                FindActiveMediaAssetsKeysetQuery.firstPage(posterTag, upperBound, 5)
        );
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<HomepageMediaAssetInfo> inspected = inspectCandidateIdsInOrder(candidates);
        List<HomepageMediaAssetInfo> eligible = new ArrayList<>();
        for (HomepageMediaAssetInfo info : inspected) {
            if (info != null
                    && info.assetId() != null
                    && info.currentVersionId() != null
                    && info.pinnedVersionExists()
                    && "IMAGE".equalsIgnoreCase(info.mediaType())
                    && "ACTIVE".equalsIgnoreCase(info.status())
                    && "PUBLIC".equalsIgnoreCase(info.visibility())
                    && !info.protectedMediaSource()
                    && info.publicDeliveryUrl() != null
                    && !info.publicDeliveryUrl().isBlank()) {
                eligible.add(info);
            }
        }
        return eligible;
    }

    @Override
    public HomepageMediaAssetInfo uploadHomepageVideoPoster(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename,
            UUID videoVersionId,
            String posterKey
    ) {
        Objects.requireNonNull(content, "content must not be null");
        String posterTag = buildPosterClientTag(videoVersionId, posterKey);
        UploadMediaAssetRequestDTO uploadRequest = new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                mimeType,
                MediaTypeDTO.IMAGE,
                MediaVisibilityDTO.PUBLIC,
                originalFilename,
                posterTag
        );
        UploadMediaAssetResponseDTO response = mediaContract.uploadAsset(uploadRequest);
        if (response == null || response.assetId() == null) {
            throw new IllegalStateException("MediaContract returned empty assetId after Homepage video poster upload.");
        }
        UUID assetId = response.assetId();
        try {
            mediaContract.generateImageVariant(new GenerateImageVariantRequestDTO(assetId, THUMB_VARIANT_WIDTH));
        } catch (RuntimeException ex) {
            log.warn("Best-effort w{} variant generation failed for Homepage video poster [{}]: {}",
                    THUMB_VARIANT_WIDTH, assetId, ex.getMessage());
        }
        HomepageMediaAssetInfo inspected = inspectAssets(List.of(assetId)).get(assetId);
        if (inspected == null || inspected.currentVersionId() == null) {
            throw new IllegalStateException("Uploaded Homepage video poster [" + assetId + "] could not be inspected.");
        }
        return inspected;
    }

    @Override
    public Path downloadAuthoritativeVideoToTempFile(UUID videoAssetId, UUID videoVersionId, long maxBytes) {
        Objects.requireNonNull(videoAssetId, "videoAssetId must not be null");
        MediaAssetDetailDTO detail = mediaContract.getAssetDetail(videoAssetId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tài sản video nguồn trong thư viện Media."));
        if (detail.mediaType() != MediaTypeDTO.VIDEO
                || detail.status() != MediaAssetStatusDTO.ACTIVE
                || detail.visibility() != MediaVisibilityDTO.PUBLIC) {
            throw new IllegalArgumentException("Video nguồn không đủ điều kiện công khai/hoạt động để trích xuất ảnh chờ.");
        }
        MediaVersionDTO resolvedVersion = (videoVersionId != null)
                ? mediaContract.getAssetVersion(videoAssetId, videoVersionId)
                        .orElseGet(() -> detail.currentVersion() != null && videoVersionId.equals(detail.currentVersion().id())
                                ? detail.currentVersion() : null)
                : detail.currentVersion();
        if (resolvedVersion == null || resolvedVersion.id() == null) {
            throw new IllegalArgumentException("Không tìm thấy phiên bản video đã ghim để trích xuất ảnh chờ.");
        }
        String approvedUrl = resolveAuthoritativeVideoUrl(detail, resolvedVersion);
        if (approvedUrl == null || approvedUrl.isBlank()) {
            throw new IllegalArgumentException("Video nguồn không thuộc kho phân phối trang chủ hợp lệ (r2-homepage).");
        }
        // CLOSE06: Resolve exact immutable version snapshot (supporting historical pinned versions without
        // ever silently substituting a newer current version).
        MediaAssetVersionSnapshotDTO snapshot = mediaContract.getVersionSnapshot(videoAssetId, resolvedVersion.id())
                .filter(s -> s.versionNumber() == resolvedVersion.versionNumber())
                .orElseGet(() -> mediaContract.getCurrentVersionSnapshot(videoAssetId)
                        .filter(s -> s.versionNumber() == resolvedVersion.versionNumber())
                        .orElse(null));
        if (snapshot == null) {
            throw new IllegalArgumentException(
                    "Không thể truy xuất dữ liệu nhị phân cho phiên bản video lịch sử đã ghim (v"
                            + resolvedVersion.versionNumber()
                            + "). Hãy chọn lại phiên bản hiện tại hoặc tải ảnh chờ thủ công."
            );
        }

        MediaAssetVersionContentDTO versionContent = mediaContract.openVersionContent(
                new MediaAssetVersionReferenceDTO(videoAssetId, snapshot.versionNumber(), snapshot.contentHash())
        );
        if (versionContent == null || versionContent.content() == null) {
            throw new IllegalStateException("Không thể đọc luồng dữ liệu video từ kho lưu trữ Media.");
        }

        Path tempFile = null;
        try (InputStream in = versionContent.content()) {
            tempFile = Files.createTempFile("homepage-lib-video-", ".mp4");
            long total = 0L;
            byte[] buf = new byte[8192];
            try (OutputStream out = Files.newOutputStream(tempFile)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new IllegalArgumentException("Tệp video nguồn vượt quá giới hạn dung lượng trích xuất ảnh chờ.");
                    }
                    out.write(buf, 0, read);
                }
                out.flush();
            }
            return tempFile;
        } catch (RuntimeException ex) {
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
            }
            throw ex;
        } catch (IOException ex) {
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
            }
            throw new IllegalStateException("Không thể tải tệp video nguồn để trích xuất ảnh chờ.", ex);
        }
    }

    public static String buildPosterClientTag(UUID videoVersionId, String posterKey) {
        if (videoVersionId == null) {
            return DEFAULT_PICKER_CLIENT_TAG;
        }
        String hex = videoVersionId.toString().replace("-", "");
        String safeKey = (posterKey == null || posterKey.isBlank())
                ? "auto"
                : posterKey.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (safeKey.isBlank()) {
            safeKey = "auto";
        }
        if (safeKey.length() > 14) {
            safeKey = safeKey.substring(0, 14);
        }
        // Format: "homepage.poster.<32-hex>.<key>" -> 16 + 32 + 1 + <=14 = <=63 chars (<= 64 char limit)
        // Starts with "homepage." -> MediaStorageRoutingService automatically routes to Cloudinary kiemlai/homepage/
        return "homepage.poster." + hex + "." + safeKey;
    }

    private String resolveEffectiveClientTag(String clientTag) {
        String effectiveTag = (clientTag == null || clientTag.isBlank()) ? DEFAULT_PICKER_CLIENT_TAG : clientTag.trim();
        if (effectiveTag.length() > MAX_PICKER_CLIENT_TAG_LENGTH) {
            throw new IllegalArgumentException("Thẻ lọc Media tối đa " + MAX_PICKER_CLIENT_TAG_LENGTH + " ký tự.");
        }
        return effectiveTag;
    }

    private List<HomepageMediaAssetInfo> inspectCandidateIdsInOrder(List<MediaAssetCandidateDTO> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = candidates.stream().map(MediaAssetCandidateDTO::assetId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return List.of();
        }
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
            // Pre-check existence read-only so nonexistent UUIDs never throw inside participating MANDATORY tx
            Optional<MediaAssetDetailDTO> preCheck = mediaContract.getAssetDetail(assetId);
            if (preCheck.isEmpty()) {
                continue;
            }
            // Acquire FOR UPDATE row lock in deterministic ascending UUID order without throwing on ARCHIVED/DELETED
            mediaContract.lockAndInspectAsset(assetId, null);
            // Re-read authoritative state under the held row lock
            mediaContract.getAssetDetail(assetId).ifPresent(d -> lockedDetails.put(assetId, d));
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
                String resolvedVideoUrl = resolveAuthoritativeVideoUrl(detail, detail.currentVersion());
                result.put(key, toInfoForVersion(
                        detail,
                        detail.currentVersion(),
                        detail.currentVersion() != null,
                        unpinnedSourceUrls.get(key.assetId()),
                        unpinnedThumbUrls.get(key.assetId()),
                        resolvedVideoUrl
                ));
            } else {
                // Exact pinned immutable version lookup — NEVER fall back to currentVersion when missing
                // or when the version belongs to a different MediaAsset (INT-F09 / ADM-F05).
                Optional<MediaVersionDTO> pinnedVersionOpt = mediaContract.getAssetVersion(key.assetId(), key.versionId())
                        .filter(v -> key.versionId().equals(v.id())
                                && (v.assetId() == null || key.assetId().equals(v.assetId())));
                if (pinnedVersionOpt.isEmpty()
                        && detail.currentVersion() != null
                        && key.versionId().equals(detail.currentVersion().id())
                        && (detail.currentVersion().assetId() == null || key.assetId().equals(detail.currentVersion().assetId()))) {
                    // Support lightweight contract stubs where currentVersion matches exact pinned ID and asset
                    pinnedVersionOpt = Optional.of(detail.currentVersion());
                }
                if (pinnedVersionOpt.isEmpty()) {
                    result.put(key, toInfoForVersion(detail, null, false, null, null, null));
                    continue;
                }
                MediaVersionDTO pinnedVersion = pinnedVersionOpt.get();
                String versionSourceUrl = null;
                String versionThumbUrl = null;
                String versionVideoUrl = null;
                if (detail.mediaType() == MediaTypeDTO.IMAGE) {
                    versionSourceUrl = mediaContract
                            .resolvePublicImageVersionDeliveryUrl(key.assetId(), key.versionId(), null, true)
                            .orElse(null);
                    versionThumbUrl = mediaContract
                            .resolvePublicImageVersionDeliveryUrl(key.assetId(), key.versionId(), THUMB_VARIANT, true)
                            .orElse(versionSourceUrl);
                } else if (detail.mediaType() == MediaTypeDTO.VIDEO) {
                    versionVideoUrl = resolveAuthoritativeVideoUrl(detail, pinnedVersion);
                }
                result.put(key, toInfoForVersion(detail, pinnedVersion, true, versionSourceUrl, versionThumbUrl, versionVideoUrl));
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

    private String resolveAuthoritativeVideoUrl(MediaAssetDetailDTO detail, MediaVersionDTO version) {
        if (detail == null || version == null || version.id() == null || detail.mediaType() != MediaTypeDTO.VIDEO) {
            return null;
        }
        return mediaContract.resolvePublicDecorativeVideoVersionDeliveryUrl(detail.id(), version.id()).orElse(null);
    }

    private static HomepageMediaAssetInfo toInfoForVersion(
            MediaAssetDetailDTO detail,
            MediaVersionDTO version,
            boolean versionExists,
            String resolvedPublicImageUrl,
            String resolvedThumbUrl,
            String resolvedPublicVideoUrl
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
            // INT-F11: Strictly trust ONLY the authoritative MediaContract public image delivery resolver.
            // Never fall back to raw version.publicUrl(), which could bypass provider/domain/status checks.
            resolvedUrl = (isActive && isPublic) ? sanitizePublicHttpsUrl(resolvedPublicImageUrl) : null;
        } else if (isVideo) {
            // V5: Strictly trust ONLY the authoritative MediaContract decorative video resolver (r2-homepage).
            // Never fall back to raw version.publicUrl(); flag private/MS08/B2/Screen sources as protected.
            String rawVideoUrl = version.publicUrl();
            String safeVideoUrl = (isActive && isPublic) ? sanitizePublicHttpsUrl(resolvedPublicVideoUrl) : null;
            if (safeVideoUrl != null && !isProtectedStorageUrl(safeVideoUrl)) {
                resolvedUrl = safeVideoUrl;
            } else {
                if (rawVideoUrl == null || rawVideoUrl.isBlank() || isProtectedStorageUrl(rawVideoUrl)) {
                    protectedSource = true;
                }
                resolvedUrl = null;
            }
        } else {
            protectedSource = true;
        }

        String resolvedThumb = (versionExists && isImage && isActive && isPublic)
                ? sanitizePublicHttpsUrl(resolvedThumbUrl)
                : null;
        if (resolvedThumb == null && isImage && versionExists && isActive && isPublic) {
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
