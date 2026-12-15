package com.universe.homepage.application.dto;

import java.time.Instant;
import java.util.UUID;

public record AdminHomepageRevisionSummaryDTO(
        UUID revisionId,
        int revisionNumber,
        String status,
        String changeNote,
        UUID sourceRevisionId,
        Instant createdAt,
        UUID createdByUserId,
        Instant publishedAt,
        UUID publishedByUserId
) {
}
