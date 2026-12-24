package com.universe.media.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable ownership reference linking a logical HLS video package ({@code media_hls_track_packages})
 * to a physical immutable video rendition ({@link MediaHlsVideoRendition}).
 *
 * <p>Ownership invariants:
 * <ul>
 *     <li>Enforces same-asset and same-source-version binding ({@code assetId}, {@code sourceVersionId},
 *     {@code sourceVersionNumber}).</li>
 *     <li>Enforces deterministic ordering via {@code sortOrder >= 0}.</li>
 *     <li>Requires a non-blank {@code reservationToken} for {@link HlsPackageRenditionRefRole#IN_PROGRESS_PUBLICATION}
 *     references so in-flight publications protect referenced renditions against deletion.</li>
 * </ul>
 */
public record MediaHlsPackageRenditionRef(
        UUID id,
        UUID packageId,
        UUID renditionId,
        UUID assetId,
        UUID sourceVersionId,
        int sourceVersionNumber,
        String qualityTier,
        int sortOrder,
        HlsPackageRenditionRefRole refRole,
        String reservationToken,
        Instant createdAt
) {
    public static final int MAX_RESERVATION_TOKEN_LENGTH = 64;

    public MediaHlsPackageRenditionRef {
        Objects.requireNonNull(id, "id cannot be null.");
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1, got: " + sourceVersionNumber);
        }
        qualityTier = MediaHlsVideoRendition.validateQualityTier(qualityTier);
        if (sortOrder < 0) {
            throw new IllegalArgumentException("sortOrder must be >= 0, got: " + sortOrder);
        }
        Objects.requireNonNull(refRole, "refRole cannot be null.");
        if (refRole == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
            if (reservationToken == null || reservationToken.isBlank()) {
                throw new IllegalArgumentException(
                        "IN_PROGRESS_PUBLICATION reference requires a non-blank reservationToken."
                );
            }
            String trimmed = reservationToken.trim();
            if (trimmed.length() > MAX_RESERVATION_TOKEN_LENGTH) {
                throw new IllegalArgumentException(
                        "reservationToken exceeds max length " + MAX_RESERVATION_TOKEN_LENGTH
                );
            }
            reservationToken = trimmed;
        } else {
            if (reservationToken != null && !reservationToken.isBlank()) {
                throw new IllegalArgumentException(
                        "reservationToken is permitted only for IN_PROGRESS_PUBLICATION references, not " + refRole + "."
                );
            }
            reservationToken = null;
        }
        Objects.requireNonNull(createdAt, "createdAt cannot be null.");
    }

    public MediaHlsPackageRenditionRef withRole(HlsPackageRenditionRefRole newRole, String newReservationToken) {
        return new MediaHlsPackageRenditionRef(
                id,
                packageId,
                renditionId,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                qualityTier,
                sortOrder,
                newRole,
                newReservationToken,
                createdAt
        );
    }
}
