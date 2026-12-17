package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidatePageDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListHomepageMediaCandidatesUseCase {

    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;

    public ListHomepageMediaCandidatesUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
    }

    @Transactional(readOnly = true)
    public List<AdminHomepageMediaCandidateDTO> execute(String clientTag, int limit) {
        return mapWithRights(mediaGateway.listPickerCandidates(clientTag, limit));
    }

    public static final String IMAGE_CLIENT_TAG = "homepage";
    public static final String VIDEO_CLIENT_TAG = "homepage.video";

    @Transactional(readOnly = true)
    public AdminHomepageMediaCandidatePageDTO executePage(
            String clientTag,
            Instant upperBound,
            Instant afterCreatedAt,
            UUID afterAssetId,
            int limit
    ) {
        HomepageMediaGatewayPort.HomepageMediaCandidatePage page =
                mediaGateway.listPickerCandidatesPage(clientTag, upperBound, afterCreatedAt, afterAssetId, limit);
        return new AdminHomepageMediaCandidatePageDTO(
                mapWithRights(page.items()),
                page.hasMore(),
                page.upperBound(),
                page.nextAfterCreatedAt(),
                page.nextAfterAssetId()
        );
    }

    /**
     * Typed keyset pagination ensuring image slots strictly list {@code IMAGE} assets under {@code homepage}
     * and decorative video slots strictly list {@code VIDEO} assets under {@code homepage.video} (UIUX-HOME06C.2B V3).
     */
    @Transactional(readOnly = true)
    public AdminHomepageMediaCandidatePageDTO executePageForMediaType(
            String mediaType,
            Instant upperBound,
            Instant afterCreatedAt,
            UUID afterAssetId,
            int limit
    ) {
        String normalizedType = mediaType == null ? "" : mediaType.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"IMAGE".equals(normalizedType) && !"VIDEO".equals(normalizedType)) {
            throw new IllegalArgumentException("Loại tài sản Media phải là IMAGE hoặc VIDEO.");
        }
        String effectiveTag = "VIDEO".equals(normalizedType) ? VIDEO_CLIENT_TAG : IMAGE_CLIENT_TAG;
        HomepageMediaGatewayPort.HomepageMediaCandidatePage page =
                mediaGateway.listPickerCandidatesPage(effectiveTag, upperBound, afterCreatedAt, afterAssetId, limit);
        List<HomepageMediaAssetInfo> filtered = page.items().stream()
                .filter(info -> normalizedType.equalsIgnoreCase(info.mediaType()))
                .toList();
        return new AdminHomepageMediaCandidatePageDTO(
                mapWithRights(filtered),
                page.hasMore(),
                page.upperBound(),
                page.nextAfterCreatedAt(),
                page.nextAfterAssetId()
        );
    }

    private List<AdminHomepageMediaCandidateDTO> mapWithRights(List<HomepageMediaAssetInfo> infos) {
        if (infos == null || infos.isEmpty()) {
            return List.of();
        }
        List<HomepageAssetVersionKey> versionKeys = infos.stream()
                .map(info -> HomepageAssetVersionKey.of(info.assetId(), info.currentVersionId()))
                .distinct()
                .toList();
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(versionKeys);

        return infos.stream().map(info -> {
            HomepageAssetVersionKey key = HomepageAssetVersionKey.of(info.assetId(), info.currentVersionId());
            HomepageRightsStatus rights = rightsByVersionKey.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS);
            boolean publishEligible = "ACTIVE".equals(info.status())
                    && "PUBLIC".equals(info.visibility())
                    && !info.protectedMediaSource()
                    && HomepageRightsStatus.isPermittedForHomepage(rights)
                    && info.publicDeliveryUrl() != null && !info.publicDeliveryUrl().isBlank();
            return new AdminHomepageMediaCandidateDTO(
                    info.assetId(),
                    info.currentVersionId(),
                    info.currentVersionNumber(),
                    info.mediaType(),
                    info.visibility(),
                    info.status(),
                    info.originalFilename(),
                    info.mimeType(),
                    info.sizeBytes(),
                    info.publicDeliveryUrl(),
                    info.thumbnailUrl(),
                    info.protectedMediaSource(),
                    rights.name(),
                    publishEligible
            );
        }).toList();
    }
}
