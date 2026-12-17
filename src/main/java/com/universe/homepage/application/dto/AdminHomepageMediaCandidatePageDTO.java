package com.universe.homepage.application.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Bounded keyset-paginated response DTO for Admin Homepage Media Picker candidates.
 */
public record AdminHomepageMediaCandidatePageDTO(
        List<AdminHomepageMediaCandidateDTO> items,
        boolean hasMore,
        Instant upperBound,
        Instant nextAfterCreatedAt,
        UUID nextAfterAssetId
) {
    public AdminHomepageMediaCandidatePageDTO {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
