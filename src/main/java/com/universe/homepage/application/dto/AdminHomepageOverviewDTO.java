package com.universe.homepage.application.dto;

import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageValidationResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record AdminHomepageOverviewDTO(
        long stateVersion,
        UUID publishedRevisionId,
        int publishedRevisionNumber,
        Instant publishedAt,
        UUID draftRevisionId,
        int draftRevisionNumber,
        Instant updatedAt,
        boolean hasPublishedRevision,
        boolean hasDraftChanges,
        HomepageConfigurationPayload draftPayload,
        HomepageConfigurationPayload publishedPayload,
        HomepageValidationResult publishValidation,
        Map<UUID, AdminHomepageMediaCandidateDTO> referencedMedia,
        List<AdminHomepageRevisionSummaryDTO> history
) {
}
