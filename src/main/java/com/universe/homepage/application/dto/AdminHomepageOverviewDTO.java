package com.universe.homepage.application.dto;

import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDestinationRegistry;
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
        List<AdminHomepageRevisionSummaryDTO> history,
        Map<String, AdminHomepageMediaCandidateDTO> referencedMediaByVersion,
        List<HomepageDestinationRegistry.DestinationOption> allowedDestinations,
        int maxCustomScenes
) {

    /**
     * Backward-compatible 14-arg constructor for existing tests.
     */
    public AdminHomepageOverviewDTO(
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
        this(
                stateVersion,
                publishedRevisionId,
                publishedRevisionNumber,
                publishedAt,
                draftRevisionId,
                draftRevisionNumber,
                updatedAt,
                hasPublishedRevision,
                hasDraftChanges,
                draftPayload,
                publishedPayload,
                publishValidation,
                referencedMedia,
                history,
                Map.of(),
                HomepageDestinationRegistry.allowedOptions(),
                HomepageConfigurationPayload.MAX_CUSTOM_SCENES
        );
    }
}
