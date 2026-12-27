package com.universe.media.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable physical HLS video rendition aggregate owned by the Media bounded context.
 *
 * <p>Each rendition owns an isolated, immutable storage prefix (e.g., {@code hls/r/<token>/})
 * containing a single video tier's media playlist, fMP4 initialization segment, and media segments
 * for one exact {@code (assetId, sourceVersionId, sourceVersionNumber, sourceContentSha256)}.
 *
 * <p><strong>Immutability &amp; Fencing Invariants:</strong>
 * <ul>
 *     <li>Identity, encoding profile, effective preset, segment policy, storage location, and
 *     verified bitstream/timeline metadata are immutable once verified.</li>
 *     <li>Mutable state is restricted strictly to lifecycle transitions and fenced deletion reservation.</li>
 *     <li>Once {@link HlsVideoRenditionStatus#DELETION_RESERVED} or {@link HlsVideoRenditionStatus#PURGING},
 *     no new package reference may attach.</li>
 *     <li>Failed or aborted cleanup transitions to {@link HlsVideoRenditionStatus#MISSING_UNVERIFIED}
 *     and NEVER silently reverts to {@link HlsVideoRenditionStatus#VERIFIED_AVAILABLE}.</li>
 * </ul>
 */
public class MediaHlsVideoRendition {

    public static final Set<String> APPROVED_QUALITY_TIERS = Set.of("720p", "1080p", "2160p", "source");
    public static final int MIN_SEGMENT_DURATION_SECONDS = 2;
    public static final int MAX_SEGMENT_DURATION_SECONDS = 10;
    public static final int MAX_EFFICIENT_REF_FRAMES = 4;
    public static final Duration MAX_DELETION_CLAIM_DURATION = Duration.ofMinutes(60);
    public static final int MAX_FAILURE_REASON_LENGTH = 1000;
    public static final int MAX_FENCE_TOKEN_LENGTH = 64;

    private final UUID id;
    private final UUID renditionUuid;
    private final UUID assetId;
    private final UUID sourceVersionId;
    private final int sourceVersionNumber;
    private final ContentHash sourceContentSha256;
    private final String qualityTier;
    private final HlsEncodingProfile encodingProfile;
    private final String effectiveX264Preset;
    private final int effectiveSegmentDurationSeconds;
    private final HlsRenditionVisibilityScope visibilityScope;
    private final StorageProviderId storageProviderId;
    private final String storageBucketName;
    private final StorageKey renditionPrefix;
    private final StorageKey playlistKey;
    private final StorageKey initSegmentKey;
    private String attemptFenceToken;
    private final Instant createdAt;

    // Populated atomically on STAGING -> VERIFIED_AVAILABLE and immutable thereafter
    private ContentHash initSegmentSha256;
    private String actualCodecString;
    private Integer actualWidth;
    private Integer actualHeight;
    private Double actualFrameRate;
    private String actualH264Profile;
    private String actualH264Level;
    private Integer verifiedMaxRefFrames;
    private HlsBitstreamProvenance bitstreamProvenance;
    private String colorMetadataJson;
    private Integer segmentCount;
    private Double durationSeconds;
    private ContentHash segmentTimelineDigestSha256;
    private ContentHash inventoryDigestSha256;
    private Long peakBitrateBps;
    private Long averageBitrateBps;
    private Long totalSizeBytes;
    private Integer objectCount;
    private String objectsManifestJson;
    private Instant verifiedAt;

    // Lifecycle & deletion-fencing state
    private HlsVideoRenditionStatus status;
    private String deletionFenceToken;
    private Instant deletionReservedAt;
    private Instant deletionClaimExpiresAt;
    private Instant purgedAt;
    private String lastFailureReason;
    private Instant updatedAt;
    private Long persistenceVersion;

    public record VerifiedRenditionEvidence(
            ContentHash initSegmentSha256,
            String actualCodecString,
            int actualWidth,
            int actualHeight,
            double actualFrameRate,
            String actualH264Profile,
            String actualH264Level,
            Integer verifiedMaxRefFrames,
            HlsBitstreamProvenance bitstreamProvenance,
            String colorMetadataJson,
            int segmentCount,
            double durationSeconds,
            ContentHash segmentTimelineDigestSha256,
            ContentHash inventoryDigestSha256,
            long peakBitrateBps,
            long averageBitrateBps,
            long totalSizeBytes,
            int objectCount,
            String objectsManifestJson,
            Instant verifiedAt
    ) {
    }

    private MediaHlsVideoRendition(
            UUID id,
            UUID renditionUuid,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            ContentHash sourceContentSha256,
            String qualityTier,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset,
            int effectiveSegmentDurationSeconds,
            HlsRenditionVisibilityScope visibilityScope,
            StorageProviderId storageProviderId,
            String storageBucketName,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            String attemptFenceToken,
            ContentHash initSegmentSha256,
            String actualCodecString,
            Integer actualWidth,
            Integer actualHeight,
            Double actualFrameRate,
            String actualH264Profile,
            String actualH264Level,
            Integer verifiedMaxRefFrames,
            HlsBitstreamProvenance bitstreamProvenance,
            String colorMetadataJson,
            Integer segmentCount,
            Double durationSeconds,
            ContentHash segmentTimelineDigestSha256,
            ContentHash inventoryDigestSha256,
            Long peakBitrateBps,
            Long averageBitrateBps,
            Long totalSizeBytes,
            Integer objectCount,
            String objectsManifestJson,
            Instant verifiedAt,
            HlsVideoRenditionStatus status,
            String deletionFenceToken,
            Instant deletionReservedAt,
            Instant deletionClaimExpiresAt,
            Instant purgedAt,
            String lastFailureReason,
            Instant createdAt,
            Instant updatedAt,
            Long persistenceVersion
    ) {
        this.id = Objects.requireNonNull(id, "id cannot be null.");
        this.renditionUuid = Objects.requireNonNull(renditionUuid, "renditionUuid cannot be null.");
        this.assetId = Objects.requireNonNull(assetId, "assetId cannot be null.");
        this.sourceVersionId = Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1, got: " + sourceVersionNumber);
        }
        this.sourceVersionNumber = sourceVersionNumber;
        this.sourceContentSha256 = Objects.requireNonNull(sourceContentSha256, "sourceContentSha256 cannot be null.");
        this.qualityTier = validateQualityTier(qualityTier);
        this.encodingProfile = Objects.requireNonNull(encodingProfile, "encodingProfile cannot be null.");
        this.effectiveX264Preset = validateRequiredEffectivePreset(encodingProfile, effectiveX264Preset);
        if (effectiveSegmentDurationSeconds < MIN_SEGMENT_DURATION_SECONDS
                || effectiveSegmentDurationSeconds > MAX_SEGMENT_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    "effectiveSegmentDurationSeconds must be between " + MIN_SEGMENT_DURATION_SECONDS
                            + " and " + MAX_SEGMENT_DURATION_SECONDS + ", got: " + effectiveSegmentDurationSeconds
            );
        }
        this.effectiveSegmentDurationSeconds = effectiveSegmentDurationSeconds;
        this.visibilityScope = Objects.requireNonNull(visibilityScope, "visibilityScope cannot be null.");
        this.storageProviderId = Objects.requireNonNull(storageProviderId, "storageProviderId cannot be null.");
        if (storageBucketName == null || storageBucketName.isBlank()) {
            throw new IllegalArgumentException("storageBucketName cannot be blank.");
        }
        this.storageBucketName = storageBucketName.trim();
        this.renditionPrefix = validatePrefixKey(renditionPrefix);
        this.playlistKey = validateKeyUnderPrefix(playlistKey, this.renditionPrefix, "playlistKey");
        this.initSegmentKey = validateKeyUnderPrefix(initSegmentKey, this.renditionPrefix, "initSegmentKey");
        this.attemptFenceToken = validateFenceToken(attemptFenceToken, "attemptFenceToken");

        this.initSegmentSha256 = initSegmentSha256;
        this.actualCodecString = actualCodecString;
        this.actualWidth = actualWidth;
        this.actualHeight = actualHeight;
        this.actualFrameRate = actualFrameRate;
        this.actualH264Profile = actualH264Profile;
        this.actualH264Level = actualH264Level;
        this.verifiedMaxRefFrames = verifiedMaxRefFrames;
        this.bitstreamProvenance = bitstreamProvenance;
        this.colorMetadataJson = colorMetadataJson;
        this.segmentCount = segmentCount;
        this.durationSeconds = durationSeconds;
        this.segmentTimelineDigestSha256 = segmentTimelineDigestSha256;
        this.inventoryDigestSha256 = inventoryDigestSha256;
        this.peakBitrateBps = peakBitrateBps;
        this.averageBitrateBps = averageBitrateBps;
        this.totalSizeBytes = totalSizeBytes;
        this.objectCount = objectCount;
        this.objectsManifestJson = objectsManifestJson;
        this.verifiedAt = verifiedAt;

        this.status = Objects.requireNonNull(status, "status cannot be null.");
        this.deletionFenceToken = deletionFenceToken;
        this.deletionReservedAt = deletionReservedAt;
        this.deletionClaimExpiresAt = deletionClaimExpiresAt;
        this.purgedAt = purgedAt;
        this.lastFailureReason = lastFailureReason;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
        this.persistenceVersion = persistenceVersion;

        validateStateInvariants();
    }

    public static MediaHlsVideoRendition createStaging(
            UUID id,
            UUID renditionUuid,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            ContentHash sourceContentSha256,
            String qualityTier,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset,
            int effectiveSegmentDurationSeconds,
            HlsRenditionVisibilityScope visibilityScope,
            StorageProviderId storageProviderId,
            String storageBucketName,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            String attemptFenceToken,
            Instant createdAt
    ) {
        return new MediaHlsVideoRendition(
                id,
                renditionUuid,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                sourceContentSha256,
                qualityTier,
                encodingProfile,
                effectiveX264Preset,
                effectiveSegmentDurationSeconds,
                visibilityScope,
                storageProviderId,
                storageBucketName,
                renditionPrefix,
                playlistKey,
                initSegmentKey,
                attemptFenceToken,
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null,
                HlsVideoRenditionStatus.STAGING,
                null, null, null, null, null,
                createdAt,
                createdAt,
                null
        );
    }

    public static MediaHlsVideoRendition reconstitute(
            UUID id,
            UUID renditionUuid,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            ContentHash sourceContentSha256,
            String qualityTier,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset,
            int effectiveSegmentDurationSeconds,
            HlsRenditionVisibilityScope visibilityScope,
            StorageProviderId storageProviderId,
            String storageBucketName,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            String attemptFenceToken,
            ContentHash initSegmentSha256,
            String actualCodecString,
            Integer actualWidth,
            Integer actualHeight,
            Double actualFrameRate,
            String actualH264Profile,
            String actualH264Level,
            Integer verifiedMaxRefFrames,
            HlsBitstreamProvenance bitstreamProvenance,
            String colorMetadataJson,
            Integer segmentCount,
            Double durationSeconds,
            ContentHash segmentTimelineDigestSha256,
            ContentHash inventoryDigestSha256,
            Long peakBitrateBps,
            Long averageBitrateBps,
            Long totalSizeBytes,
            Integer objectCount,
            String objectsManifestJson,
            Instant verifiedAt,
            HlsVideoRenditionStatus status,
            String deletionFenceToken,
            Instant deletionReservedAt,
            Instant deletionClaimExpiresAt,
            Instant purgedAt,
            String lastFailureReason,
            Instant createdAt,
            Instant updatedAt,
            Long persistenceVersion
    ) {
        return new MediaHlsVideoRendition(
                id, renditionUuid, assetId, sourceVersionId, sourceVersionNumber, sourceContentSha256,
                qualityTier, encodingProfile, effectiveX264Preset, effectiveSegmentDurationSeconds,
                visibilityScope, storageProviderId, storageBucketName, renditionPrefix, playlistKey,
                initSegmentKey, attemptFenceToken, initSegmentSha256, actualCodecString, actualWidth,
                actualHeight, actualFrameRate, actualH264Profile, actualH264Level, verifiedMaxRefFrames,
                bitstreamProvenance, colorMetadataJson, segmentCount, durationSeconds,
                segmentTimelineDigestSha256, inventoryDigestSha256, peakBitrateBps, averageBitrateBps, totalSizeBytes,
                objectCount, objectsManifestJson, verifiedAt, status, deletionFenceToken,
                deletionReservedAt, deletionClaimExpiresAt, purgedAt, lastFailureReason,
                createdAt, updatedAt, persistenceVersion
        );
    }

    /**
     * Completes staging and seals immutable verified bitstream, timeline, and inventory evidence.
     */
    public void markVerifiedAvailable(
            String expectedAttemptFenceToken,
            VerifiedRenditionEvidence evidence,
            Instant now
    ) {
        Objects.requireNonNull(evidence, "evidence cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.STAGING) {
            throw new IllegalStateException(
                    "Only STAGING rendition may transition to VERIFIED_AVAILABLE; current status=" + this.status
            );
        }
        if (!this.attemptFenceToken.equals(expectedAttemptFenceToken)) {
            throw new IllegalStateException(
                    "Attempt fence token mismatch for rendition [" + this.id + "]."
            );
        }
        validateVerifiedEvidence(this.encodingProfile, this.renditionPrefix, this.initSegmentKey, evidence);

        HlsRenditionObjectInventory canonicalInventory =
                HlsRenditionObjectInventory.parseStrict(evidence.objectsManifestJson());

        this.initSegmentSha256 = evidence.initSegmentSha256();
        this.actualCodecString = evidence.actualCodecString().trim();
        this.actualWidth = evidence.actualWidth();
        this.actualHeight = evidence.actualHeight();
        this.actualFrameRate = evidence.actualFrameRate();
        this.actualH264Profile = evidence.actualH264Profile().trim();
        this.actualH264Level = evidence.actualH264Level().trim();
        this.verifiedMaxRefFrames = evidence.verifiedMaxRefFrames();
        this.bitstreamProvenance = evidence.bitstreamProvenance();
        this.colorMetadataJson = evidence.colorMetadataJson();
        this.segmentCount = evidence.segmentCount();
        this.durationSeconds = evidence.durationSeconds();
        this.segmentTimelineDigestSha256 = evidence.segmentTimelineDigestSha256();
        this.inventoryDigestSha256 = canonicalInventory.canonicalInventoryDigest();
        this.peakBitrateBps = evidence.peakBitrateBps();
        this.averageBitrateBps = evidence.averageBitrateBps();
        this.totalSizeBytes = evidence.totalSizeBytes();
        this.objectCount = evidence.objectCount();
        this.objectsManifestJson = canonicalInventory.toCanonicalJson();
        this.verifiedAt = evidence.verifiedAt();
        this.status = HlsVideoRenditionStatus.VERIFIED_AVAILABLE;
        this.lastFailureReason = null;
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Marks a failed staging attempt as {@link HlsVideoRenditionStatus#FAILED_ABANDONED}.
     */
    public void markFailedAbandoned(String reason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.STAGING) {
            throw new IllegalStateException(
                    "Only STAGING rendition may transition to FAILED_ABANDONED; current status=" + this.status
            );
        }
        this.status = HlsVideoRenditionStatus.FAILED_ABANDONED;
        this.lastFailureReason = truncateReason(reason);
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Rotates the staging attempt fence token when a newer lease generation safely adopts a
     * verified local encode checkpoint to resume remote upload (fencing out earlier attempts).
     */
    public void rotateStagingAttemptFenceToken(String newAttemptFenceToken, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.STAGING) {
            throw new IllegalStateException(
                    "Only STAGING rendition may rotate attemptFenceToken; current status=" + this.status
            );
        }
        if (newAttemptFenceToken == null || newAttemptFenceToken.isBlank() || newAttemptFenceToken.trim().length() > 64) {
            throw new IllegalArgumentException("newAttemptFenceToken must be 1..64 characters.");
        }
        this.attemptFenceToken = newAttemptFenceToken.trim();
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Marks physical object availability as missing or unverified (e.g., detected missing R2 object).
     * Never silently reverts to {@link HlsVideoRenditionStatus#VERIFIED_AVAILABLE}.
     */
    public void markMissingUnverified(String reason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.VERIFIED_AVAILABLE
                && this.status != HlsVideoRenditionStatus.STAGING) {
            throw new IllegalStateException(
                    "Cannot mark rendition MISSING_UNVERIFIED from status=" + this.status
            );
        }
        this.status = HlsVideoRenditionStatus.MISSING_UNVERIFIED;
        this.lastFailureReason = truncateReason(reason);
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Durably reserves an unreferenced rendition for future physical cleanup.
     *
     * <p>Callers MUST verify {@code countRefsByRenditionId(id) == 0} strictly under database locks
     * prior to invoking this transition. Once {@link HlsVideoRenditionStatus#DELETION_RESERVED},
     * no new package reference may attach.
     */
    public void reserveForDeletion(
            String fenceToken,
            Instant reservedAt,
            Instant claimExpiresAt
    ) {
        Objects.requireNonNull(reservedAt, "reservedAt cannot be null.");
        Objects.requireNonNull(claimExpiresAt, "claimExpiresAt cannot be null.");
        String validatedToken = validateFenceToken(fenceToken, "deletionFenceToken");
        validateDeletionClaimWindow(reservedAt, claimExpiresAt);

        if (!this.status.isEligibleForDeletionReservation()) {
            throw new IllegalStateException(
                    "Rendition [" + this.id + "] in status " + this.status
                            + " is not eligible for deletion reservation."
            );
        }

        this.status = HlsVideoRenditionStatus.DELETION_RESERVED;
        this.deletionFenceToken = validatedToken;
        this.deletionReservedAt = reservedAt;
        this.deletionClaimExpiresAt = claimExpiresAt;
        this.updatedAt = maxInstant(this.updatedAt, reservedAt);
    }

    /**
     * Reclaims an expired deletion/purge reservation by rotating the deletion fence token.
     * Never reverts the rendition to {@link HlsVideoRenditionStatus#VERIFIED_AVAILABLE}.
     */
    public void reclaimExpiredDeletionReservation(
            String newFenceToken,
            Instant now,
            Instant newClaimExpiresAt
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        Objects.requireNonNull(newClaimExpiresAt, "newClaimExpiresAt cannot be null.");
        String validatedToken = validateFenceToken(newFenceToken, "newFenceToken");
        validateDeletionClaimWindow(now, newClaimExpiresAt);

        if (this.status != HlsVideoRenditionStatus.DELETION_RESERVED
                && this.status != HlsVideoRenditionStatus.PURGING) {
            throw new IllegalStateException(
                    "Only DELETION_RESERVED or PURGING renditions may reclaim an expired reservation; status="
                            + this.status
            );
        }
        if (this.deletionClaimExpiresAt == null || now.isBefore(this.deletionClaimExpiresAt)) {
            throw new IllegalStateException(
                    "Active deletion reservation for rendition [" + this.id
                            + "] has not expired (expiresAt=" + this.deletionClaimExpiresAt + ", now=" + now + ")."
            );
        }

        this.status = HlsVideoRenditionStatus.DELETION_RESERVED;
        this.deletionFenceToken = validatedToken;
        this.deletionReservedAt = now;
        this.deletionClaimExpiresAt = newClaimExpiresAt;
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Transitions a reserved rendition to {@link HlsVideoRenditionStatus#PURGING} under active fence validation.
     */
    public void beginPurge(String expectedFenceToken, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.DELETION_RESERVED) {
            throw new IllegalStateException(
                    "Only DELETION_RESERVED rendition may begin purge; current status=" + this.status
            );
        }
        assertActiveDeletionFence(expectedFenceToken, now);
        this.status = HlsVideoRenditionStatus.PURGING;
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Completes a fenced purge after physical object cleanup has been confirmed.
     */
    public void markPurged(String expectedFenceToken, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.PURGING) {
            throw new IllegalStateException(
                    "Only PURGING rendition may transition to PURGED; current status=" + this.status
            );
        }
        assertActiveDeletionFence(expectedFenceToken, now);
        this.status = HlsVideoRenditionStatus.PURGED;
        this.purgedAt = now;
        this.lastFailureReason = null;
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    /**
     * Records a failed or aborted deletion/purge attempt.
     *
     * <p><strong>Fail-Closed Invariant:</strong> Always transitions to
     * {@link HlsVideoRenditionStatus#MISSING_UNVERIFIED} and NEVER restores
     * {@link HlsVideoRenditionStatus#VERIFIED_AVAILABLE}, because partial remote deletion
     * may already have occurred.
     */
    public void abortPurgeAsMissingUnverified(String expectedFenceToken, String reason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != HlsVideoRenditionStatus.DELETION_RESERVED
                && this.status != HlsVideoRenditionStatus.PURGING) {
            throw new IllegalStateException(
                    "Only DELETION_RESERVED or PURGING rendition may abort purge; current status=" + this.status
            );
        }
        if (this.deletionFenceToken == null || !this.deletionFenceToken.equals(expectedFenceToken)) {
            throw new IllegalStateException(
                    "Stale or mismatched deletion fence token for rendition [" + this.id + "]."
            );
        }
        this.status = HlsVideoRenditionStatus.MISSING_UNVERIFIED;
        this.deletionFenceToken = null;
        this.deletionReservedAt = null;
        this.deletionClaimExpiresAt = null;
        this.lastFailureReason = truncateReason(reason);
        this.updatedAt = maxInstant(this.updatedAt, now);
    }

    public boolean isDeletionReservationExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        return (this.status == HlsVideoRenditionStatus.DELETION_RESERVED
                || this.status == HlsVideoRenditionStatus.PURGING)
                && this.deletionClaimExpiresAt != null
                && !now.isBefore(this.deletionClaimExpiresAt);
    }

    public Optional<HlsVideoRenditionTier> standardTier() {
        return HlsVideoRenditionTier.fromExactId(this.qualityTier);
    }

    /**
     * Parses and validates the authoritative object inventory when hydrated (non-null {@code objectsManifestJson}).
     * Returns {@link Optional#empty()} on lightweight discovery projections where {@code objectsManifestJson} was omitted.
     */
    public Optional<HlsRenditionObjectInventory> parsedAuthoritativeInventory() {
        if (this.objectsManifestJson == null) {
            return Optional.empty();
        }
        return Optional.of(HlsRenditionObjectInventory.parseStrict(this.objectsManifestJson));
    }

    /**
     * Derives the authoritative playlist SHA-256 hash directly from the hydrated validated object inventory.
     * Avoids schema duplication while guaranteeing playlist integrity matches {@code inventoryDigestSha256}.
     */
    public Optional<ContentHash> authoritativePlaylistSha256() {
        return parsedAuthoritativeInventory().map(HlsRenditionObjectInventory::playlistSha256);
    }

    public String initSegmentRelativePath() {
        return this.initSegmentKey.value().substring(this.renditionPrefix.value().length());
    }

    private void assertActiveDeletionFence(String expectedFenceToken, Instant now) {
        if (this.deletionFenceToken == null || !this.deletionFenceToken.equals(expectedFenceToken)) {
            throw new IllegalStateException(
                    "Stale or mismatched deletion fence token for rendition [" + this.id + "]."
            );
        }
        if (this.deletionClaimExpiresAt == null || !now.isBefore(this.deletionClaimExpiresAt)) {
            throw new IllegalStateException(
                    "Expired deletion fence claim for rendition [" + this.id
                            + "] (expiresAt=" + this.deletionClaimExpiresAt + ", now=" + now + ")."
            );
        }
    }

    private void validateStateInvariants() {
        if (this.status == HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
            if (this.verifiedAt == null
                    || this.initSegmentSha256 == null
                    || this.actualCodecString == null || this.actualCodecString.isBlank()
                    || this.actualWidth == null || this.actualWidth <= 0
                    || this.actualHeight == null || this.actualHeight <= 0
                    || this.actualFrameRate == null || !Double.isFinite(this.actualFrameRate) || this.actualFrameRate <= 0.0
                    || this.actualH264Profile == null || this.actualH264Profile.isBlank()
                    || this.actualH264Level == null || this.actualH264Level.isBlank()
                    || this.bitstreamProvenance == null
                    || this.segmentCount == null || this.segmentCount < 1
                    || this.durationSeconds == null || !Double.isFinite(this.durationSeconds) || this.durationSeconds <= 0.0
                    || this.segmentTimelineDigestSha256 == null
                    || this.inventoryDigestSha256 == null
                    || this.peakBitrateBps == null || this.peakBitrateBps <= 0L
                    || this.averageBitrateBps == null || this.averageBitrateBps <= 0L
                    || this.averageBitrateBps > this.peakBitrateBps
                    || this.totalSizeBytes == null || this.totalSizeBytes <= 0L
                    || this.objectCount == null || this.objectCount < 3) {
                throw new IllegalArgumentException(
                        "VERIFIED_AVAILABLE rendition [" + this.id + "] is missing required verified evidence."
                );
            }
            if (this.encodingProfile.requiresStrictBitstreamMetadata()) {
                if (this.bitstreamProvenance != HlsBitstreamProvenance.SPS_AVCC_VERIFIED
                        || !"High".equals(this.actualH264Profile.trim())
                        || this.verifiedMaxRefFrames == null
                        || this.verifiedMaxRefFrames < 1
                        || this.verifiedMaxRefFrames > MAX_EFFICIENT_REF_FRAMES
                        || !this.actualCodecString.trim().startsWith("avc1.")) {
                    throw new IllegalArgumentException(
                            "VERIFIED_AVAILABLE rendition [" + this.id + "] violates strict profile '"
                                    + this.encodingProfile.id() + "' bitstream constraints."
                    );
                }
            }
            if (this.deletionFenceToken != null) {
                throw new IllegalArgumentException(
                        "VERIFIED_AVAILABLE rendition [" + this.id + "] must not hold a deletionFenceToken."
                );
            }
            if (this.objectsManifestJson != null) {
                validateInventoryMatchesVerifiedRecord(
                        this.renditionPrefix,
                        this.initSegmentKey,
                        this.initSegmentSha256,
                        this.inventoryDigestSha256,
                        this.objectCount,
                        this.totalSizeBytes,
                        this.objectsManifestJson
                );
            }
        }
        if (this.status == HlsVideoRenditionStatus.DELETION_RESERVED
                || this.status == HlsVideoRenditionStatus.PURGING) {
            if (this.deletionFenceToken == null || this.deletionFenceToken.isBlank()
                    || this.deletionReservedAt == null
                    || this.deletionClaimExpiresAt == null
                    || !this.deletionClaimExpiresAt.isAfter(this.deletionReservedAt)) {
                throw new IllegalArgumentException(
                        "Status " + this.status + " requires valid deletion fence token and reservation window."
                );
            }
        }
        if (this.status == HlsVideoRenditionStatus.PURGED && this.purgedAt == null) {
            throw new IllegalArgumentException("PURGED rendition [" + this.id + "] requires purgedAt timestamp.");
        }
    }

    private static void validateVerifiedEvidence(
            HlsEncodingProfile profile,
            StorageKey renditionPrefix,
            StorageKey initSegmentKey,
            VerifiedRenditionEvidence evidence
    ) {
        Objects.requireNonNull(evidence.initSegmentSha256(), "initSegmentSha256 is required.");
        if (evidence.actualCodecString() == null || evidence.actualCodecString().isBlank()) {
            throw new IllegalArgumentException("actualCodecString is required.");
        }
        if (evidence.actualWidth() <= 0 || evidence.actualHeight() <= 0) {
            throw new IllegalArgumentException("actualWidth and actualHeight must be > 0.");
        }
        if (!Double.isFinite(evidence.actualFrameRate()) || evidence.actualFrameRate() <= 0.0) {
            throw new IllegalArgumentException("actualFrameRate must be finite and > 0.");
        }
        if (evidence.actualH264Profile() == null || evidence.actualH264Profile().isBlank()) {
            throw new IllegalArgumentException("actualH264Profile is required.");
        }
        if (evidence.actualH264Level() == null || evidence.actualH264Level().isBlank()) {
            throw new IllegalArgumentException("actualH264Level is required.");
        }
        Objects.requireNonNull(evidence.bitstreamProvenance(), "bitstreamProvenance is required.");
        if (evidence.segmentCount() < 1) {
            throw new IllegalArgumentException("segmentCount must be >= 1.");
        }
        if (!Double.isFinite(evidence.durationSeconds()) || evidence.durationSeconds() <= 0.0) {
            throw new IllegalArgumentException("durationSeconds must be finite and > 0.");
        }
        Objects.requireNonNull(evidence.segmentTimelineDigestSha256(), "segmentTimelineDigestSha256 is required.");
        Objects.requireNonNull(evidence.inventoryDigestSha256(), "inventoryDigestSha256 is required.");
        if (evidence.peakBitrateBps() <= 0L || evidence.averageBitrateBps() <= 0L
                || evidence.averageBitrateBps() > evidence.peakBitrateBps()) {
            throw new IllegalArgumentException("Invalid peak/average bitrate bounds.");
        }
        if (evidence.totalSizeBytes() <= 0L || evidence.objectCount() < 3) {
            throw new IllegalArgumentException("totalSizeBytes must be > 0 and objectCount must be >= 3.");
        }
        Objects.requireNonNull(evidence.verifiedAt(), "verifiedAt is required.");
        validateInventoryMatchesVerifiedRecord(
                renditionPrefix,
                initSegmentKey,
                evidence.initSegmentSha256(),
                evidence.inventoryDigestSha256(),
                evidence.objectCount(),
                evidence.totalSizeBytes(),
                evidence.objectsManifestJson()
        );

        if (profile.requiresStrictBitstreamMetadata()) {
            if (evidence.bitstreamProvenance() != HlsBitstreamProvenance.SPS_AVCC_VERIFIED) {
                throw new IllegalArgumentException(
                        "Profile '" + profile.id() + "' requires SPS_AVCC_VERIFIED bitstream provenance; got: "
                                + evidence.bitstreamProvenance()
                );
            }
            if (!"High".equals(evidence.actualH264Profile().trim())) {
                throw new IllegalArgumentException(
                        "Profile '" + profile.id() + "' requires H.264 High profile; got: "
                                + evidence.actualH264Profile()
                );
            }
            if (evidence.verifiedMaxRefFrames() == null
                    || evidence.verifiedMaxRefFrames() < 1
                    || evidence.verifiedMaxRefFrames() > MAX_EFFICIENT_REF_FRAMES) {
                throw new IllegalArgumentException(
                        "Profile '" + profile.id() + "' requires verifiedMaxRefFrames in 1.."
                                + MAX_EFFICIENT_REF_FRAMES + "; got: " + evidence.verifiedMaxRefFrames()
                );
            }
            if (!evidence.actualCodecString().trim().startsWith("avc1.")) {
                throw new IllegalArgumentException(
                        "Profile '" + profile.id() + "' requires RFC 6381 avc1.* codec string; got: "
                                + evidence.actualCodecString()
                );
            }
        }
    }

    private static void validateInventoryMatchesVerifiedRecord(
            StorageKey renditionPrefix,
            StorageKey initSegmentKey,
            ContentHash expectedInitSha256,
            ContentHash expectedInventoryDigest,
            int expectedObjectCount,
            long expectedTotalSizeBytes,
            String objectsManifestJson
    ) {
        HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.parseStrict(objectsManifestJson);
        if (inventory.objectCount() != expectedObjectCount) {
            throw new IllegalArgumentException(
                    "Authoritative objectsManifestJson object count (" + inventory.objectCount()
                            + ") does not match recorded objectCount (" + expectedObjectCount + ")."
            );
        }
        if (inventory.totalSizeBytes() != expectedTotalSizeBytes) {
            throw new IllegalArgumentException(
                    "Authoritative objectsManifestJson totalSizeBytes (" + inventory.totalSizeBytes()
                            + ") does not match recorded totalSizeBytes (" + expectedTotalSizeBytes + ")."
            );
        }
        String initFileName = initSegmentKey.value().substring(renditionPrefix.value().length());
        ContentHash invInitSha = inventory.sha256ForRelativePath(initFileName)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Authoritative objectsManifestJson is missing initSegmentKey entry '" + initFileName + "'."
                ));
        if (!invInitSha.equals(expectedInitSha256)) {
            throw new IllegalArgumentException(
                    "Authoritative objectsManifestJson init SHA-256 does not match recorded initSegmentSha256."
            );
        }
        if (!inventory.canonicalInventoryDigest().equals(expectedInventoryDigest)) {
            throw new IllegalArgumentException(
                    "Authoritative objectsManifestJson canonical digest does not match recorded inventoryDigestSha256."
            );
        }
    }

    public static String validateQualityTier(String tier) {
        if (tier == null || !APPROVED_QUALITY_TIERS.contains(tier)) {
            throw new IllegalArgumentException(
                    "Unsupported HLS video quality tier '" + tier + "'. Allowed: " + APPROVED_QUALITY_TIERS
            );
        }
        return tier;
    }

    private static String validateRequiredEffectivePreset(HlsEncodingProfile profile, String preset) {
        String validated = HlsEncodingProfile.validateX264PresetRequired(preset);
        return HlsEncodingProfile.validateEffectivePresetForProfile(profile, validated);
    }

    private static StorageKey validatePrefixKey(StorageKey prefix) {
        Objects.requireNonNull(prefix, "renditionPrefix cannot be null.");
        String raw = prefix.value();
        if (raw.startsWith("/") || !raw.endsWith("/") || raw.contains("..") || raw.contains("\\")) {
            throw new IllegalArgumentException("Invalid immutable renditionPrefix: " + raw);
        }
        return prefix;
    }

    private static StorageKey validateKeyUnderPrefix(StorageKey key, StorageKey prefix, String label) {
        Objects.requireNonNull(key, label + " cannot be null.");
        String raw = key.value();
        if (!raw.startsWith(prefix.value()) || raw.length() <= prefix.value().length()
                || raw.contains("..") || raw.contains("\\")) {
            throw new IllegalArgumentException(label + " must reside strictly under renditionPrefix: " + raw);
        }
        return key;
    }

    private static String validateFenceToken(String token, String label) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(label + " cannot be null or blank.");
        }
        String trimmed = token.trim();
        if (trimmed.length() > MAX_FENCE_TOKEN_LENGTH) {
            throw new IllegalArgumentException(label + " exceeds max length " + MAX_FENCE_TOKEN_LENGTH);
        }
        return trimmed;
    }

    private static void validateDeletionClaimWindow(Instant reservedAt, Instant claimExpiresAt) {
        if (!claimExpiresAt.isAfter(reservedAt)) {
            throw new IllegalArgumentException("deletionClaimExpiresAt must be strictly after reservedAt.");
        }
        Duration claimDuration = Duration.between(reservedAt, claimExpiresAt);
        if (claimDuration.compareTo(MAX_DELETION_CLAIM_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "Deletion reservation claim duration exceeds maximum " + MAX_DELETION_CLAIM_DURATION
                            + ": " + claimDuration
            );
        }
    }

    private static String truncateReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "Unspecified failure";
        }
        String trimmed = reason.trim();
        return trimmed.length() > MAX_FAILURE_REASON_LENGTH
                ? trimmed.substring(0, MAX_FAILURE_REASON_LENGTH)
                : trimmed;
    }

    private static Instant maxInstant(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    public UUID getId() { return id; }
    public UUID getRenditionUuid() { return renditionUuid; }
    public UUID getAssetId() { return assetId; }
    public UUID getSourceVersionId() { return sourceVersionId; }
    public int getSourceVersionNumber() { return sourceVersionNumber; }
    public ContentHash getSourceContentSha256() { return sourceContentSha256; }
    public String getQualityTier() { return qualityTier; }
    public HlsEncodingProfile getEncodingProfile() { return encodingProfile; }
    public String getEffectiveX264Preset() { return effectiveX264Preset; }
    public int getEffectiveSegmentDurationSeconds() { return effectiveSegmentDurationSeconds; }
    public HlsRenditionVisibilityScope getVisibilityScope() { return visibilityScope; }
    public StorageProviderId getStorageProviderId() { return storageProviderId; }
    public String getStorageBucketName() { return storageBucketName; }
    public StorageKey getRenditionPrefix() { return renditionPrefix; }
    public StorageKey getPlaylistKey() { return playlistKey; }
    public StorageKey getInitSegmentKey() { return initSegmentKey; }
    public String getAttemptFenceToken() { return attemptFenceToken; }
    public ContentHash getInitSegmentSha256() { return initSegmentSha256; }
    public String getActualCodecString() { return actualCodecString; }
    public Integer getActualWidth() { return actualWidth; }
    public Integer getActualHeight() { return actualHeight; }
    public Double getActualFrameRate() { return actualFrameRate; }
    public String getActualH264Profile() { return actualH264Profile; }
    public String getActualH264Level() { return actualH264Level; }
    public Integer getVerifiedMaxRefFrames() { return verifiedMaxRefFrames; }
    public HlsBitstreamProvenance getBitstreamProvenance() { return bitstreamProvenance; }
    public String getColorMetadataJson() { return colorMetadataJson; }
    public Integer getSegmentCount() { return segmentCount; }
    public Double getDurationSeconds() { return durationSeconds; }
    public ContentHash getSegmentTimelineDigestSha256() { return segmentTimelineDigestSha256; }
    public ContentHash getInventoryDigestSha256() { return inventoryDigestSha256; }
    public Long getPeakBitrateBps() { return peakBitrateBps; }
    public Long getAverageBitrateBps() { return averageBitrateBps; }
    public Long getTotalSizeBytes() { return totalSizeBytes; }
    public Integer getObjectCount() { return objectCount; }
    public String getObjectsManifestJson() { return objectsManifestJson; }
    public Instant getVerifiedAt() { return verifiedAt; }
    public HlsVideoRenditionStatus getStatus() { return status; }
    public String getDeletionFenceToken() { return deletionFenceToken; }
    public Instant getDeletionReservedAt() { return deletionReservedAt; }
    public Instant getDeletionClaimExpiresAt() { return deletionClaimExpiresAt; }
    public Instant getPurgedAt() { return purgedAt; }
    public String getLastFailureReason() { return lastFailureReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Long getPersistenceVersion() { return persistenceVersion; }
}
