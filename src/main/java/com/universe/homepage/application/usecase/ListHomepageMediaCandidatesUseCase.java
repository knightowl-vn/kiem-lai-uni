package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
        List<HomepageMediaAssetInfo> infos = mediaGateway.listPickerCandidates(clientTag, limit);
        if (infos.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = infos.stream().map(HomepageMediaAssetInfo::assetId).toList();
        Map<UUID, HomepageRightsStatus> rightsById = rightsRepository.findRightsByAssetIds(ids);

        return infos.stream().map(info -> {
            HomepageRightsStatus rights = rightsById.getOrDefault(info.assetId(), HomepageRightsStatus.PENDING_RIGHTS);
            boolean publishEligible = "ACTIVE".equals(info.status())
                    && "PUBLIC".equals(info.visibility())
                    && !info.protectedMediaSource()
                    && rights == HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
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
