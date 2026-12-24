package com.universe.media.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure, framework-free domain policy evaluating whether an existing immutable
 * {@link MediaHlsVideoRendition} may be reused without re-encoding in a future
 * incremental HLS video package.
 *
 * <p>Design principles (MS08-VIDEO-OPTIMIZATION04A hardened):
 * <ul>
 *     <li>Strictly distinguishes physical existence, exact object inventory identity, content integrity,
 *     and metadata compatibility. Never returns {@link Decision#SAFE_TO_REUSE} on incomplete evidence.</li>
 *     <li>Bounded verification strategy: binds {@link RemoteVerificationReceipt} to rendition identity,
 *     persistence generation, storage provider/bucket/prefix, exact expected object inventory digest,
 *     playlist/init evidence, immutable publication integrity guarantee, and explicit validity window —
 *     without requiring full video-segment re-download/re-hashing on every incremental publication.</li>
 *     <li>Nominal playlist {@code #EXTINF} durations alone do NOT prove media timeline compatibility:
 *     requires grounded {@link MediaTimelineProof} (media timeline origin, independent keyframes,
 *     PTS/DTS compatibility, and audio timeline alignment). When grounded proof is absent (e.g., prior
 *     to OPTIMIZATION04B extractor support), returns {@link Decision#REVERIFICATION_REQUIRED} or
 *     {@link Decision#UNKNOWN_PROVENANCE}, never {@link Decision#SAFE_TO_REUSE}.</li>
 *     <li>Canonical timeline and inventory digests are platform-independent (explicit {@code '\n'} line
 *     separators and {@link BigDecimal} scale normalization).</li>
 * </ul>
 */
public final class HlsRenditionReusePolicy {

    public static final double MAX_FRAME_RATE_DRIFT_FPS = 0.05;
    public static final double MAX_VIDEO_DURATION_DRIFT_SECONDS = 0.50;
    public static final Duration DEFAULT_MAX_REMOTE_RECEIPT_AGE = Duration.ofHours(24);

    public enum Decision {
        SAFE_TO_REUSE,
        REVERIFICATION_REQUIRED,
        INCOMPATIBLE,
        UNKNOWN_PROVENANCE,
        UNAVAILABLE_OR_RETIRED
    }

    public record ReuseEvaluation(
            Decision decision,
            String reasonCode,
            String detail
    ) {
        public ReuseEvaluation {
            Objects.requireNonNull(decision, "decision cannot be null.");
            Objects.requireNonNull(reasonCode, "reasonCode cannot be null.");
            Objects.requireNonNull(detail, "detail cannot be null.");
        }

        public boolean isSafeToReuse() {
            return decision == Decision.SAFE_TO_REUSE;
        }
    }

    /**
     * Grounded media timeline compatibility evidence beyond nominal {@code #EXTINF} playlist tags.
     *
     * <p>All four grounded checks (actual fMP4/media timeline origin, independent keyframes/IDR,
     * PTS/DTS timescale &amp; monotonicity, and shared audio timeline alignment) must be explicitly
     * verified before {@link Decision#SAFE_TO_REUSE} can be granted.
     */
    public record MediaTimelineProof(
            boolean mediaTimelineOriginVerified,
            boolean independentKeyframesVerified,
            boolean ptsDtsCompatibilityVerified,
            boolean audioTimelineAlignmentVerified,
            ContentHash expectedSegmentTimelineDigestSha256,
            Double observedMaxBoundarySkewSeconds,
            Double policyMaxAllowedBoundarySkewSeconds
    ) {
        public MediaTimelineProof {
            if (observedMaxBoundarySkewSeconds != null
                    && (!Double.isFinite(observedMaxBoundarySkewSeconds) || observedMaxBoundarySkewSeconds < 0.0)) {
                throw new IllegalArgumentException("observedMaxBoundarySkewSeconds must be finite and >= 0.");
            }
            if (policyMaxAllowedBoundarySkewSeconds != null
                    && (!Double.isFinite(policyMaxAllowedBoundarySkewSeconds) || policyMaxAllowedBoundarySkewSeconds < 0.0)) {
                throw new IllegalArgumentException("policyMaxAllowedBoundarySkewSeconds must be finite and >= 0.");
            }
        }
    }

    public record ReuseTarget(
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            ContentHash sourceContentSha256,
            HlsEncodingProfile requiredEncodingProfile,
            String requiredEffectiveX264Preset,
            int requiredSegmentDurationSeconds,
            HlsRenditionVisibilityScope requiredVisibilityScope,
            StorageProviderId requiredStorageProviderId,
            String requiredStorageBucketName,
            double expectedFrameRate,
            double expectedDurationSeconds,
            int expectedSegmentCount,
            MediaTimelineProof mediaTimelineProof,
            String expectedColorMetadataJson
    ) {
        public ReuseTarget {
            Objects.requireNonNull(assetId, "assetId cannot be null.");
            Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
            if (sourceVersionNumber < 1) {
                throw new IllegalArgumentException("sourceVersionNumber must be >= 1.");
            }
            Objects.requireNonNull(sourceContentSha256, "sourceContentSha256 cannot be null.");
            Objects.requireNonNull(requiredEncodingProfile, "requiredEncodingProfile cannot be null.");
            requiredEffectiveX264Preset = HlsEncodingProfile.validateEffectivePresetForProfile(
                    requiredEncodingProfile,
                    HlsEncodingProfile.validateX264PresetRequired(requiredEffectiveX264Preset)
            );
            if (requiredSegmentDurationSeconds < MediaHlsVideoRendition.MIN_SEGMENT_DURATION_SECONDS
                    || requiredSegmentDurationSeconds > MediaHlsVideoRendition.MAX_SEGMENT_DURATION_SECONDS) {
                throw new IllegalArgumentException("Invalid requiredSegmentDurationSeconds: " + requiredSegmentDurationSeconds);
            }
            Objects.requireNonNull(requiredVisibilityScope, "requiredVisibilityScope cannot be null.");
            Objects.requireNonNull(requiredStorageProviderId, "requiredStorageProviderId cannot be null.");
            if (requiredStorageBucketName == null || requiredStorageBucketName.isBlank()) {
                throw new IllegalArgumentException("requiredStorageBucketName cannot be blank.");
            }
            requiredStorageBucketName = requiredStorageBucketName.trim();
            if (!Double.isFinite(expectedFrameRate) || expectedFrameRate <= 0.0) {
                throw new IllegalArgumentException("expectedFrameRate must be finite and > 0.");
            }
            if (!Double.isFinite(expectedDurationSeconds) || expectedDurationSeconds <= 0.0) {
                throw new IllegalArgumentException("expectedDurationSeconds must be finite and > 0.");
            }
            if (expectedSegmentCount < 1) {
                throw new IllegalArgumentException("expectedSegmentCount must be >= 1.");
            }
        }
    }

    /**
     * Bounded remote verification receipt binding physical object existence, exact object inventory
     * identity, playlist/init evidence, immutable publication integrity guarantees, and explicit
     * validity scope to one exact rendition generation — without requiring full video-segment re-download.
     */
    public record RemoteVerificationReceipt(
            UUID renditionId,
            long expectedPersistenceVersion,
            StorageProviderId storageProviderId,
            String storageBucketName,
            StorageKey verifiedPrefix,
            ContentHash verifiedInventoryDigestSha256,
            ContentHash verifiedPlaylistSha256,
            ContentHash verifiedInitSegmentSha256,
            int verifiedObjectCount,
            long verifiedTotalBytes,
            boolean playlistVerifiedPresent,
            boolean allSegmentsVerifiedPresent,
            boolean immutableIntegrityVerified,
            Instant verifiedAt,
            Instant validUntil
    ) {
        public RemoteVerificationReceipt {
            Objects.requireNonNull(renditionId, "renditionId cannot be null.");
            if (expectedPersistenceVersion < 0L) {
                throw new IllegalArgumentException("expectedPersistenceVersion must be >= 0.");
            }
            Objects.requireNonNull(storageProviderId, "storageProviderId cannot be null.");
            if (storageBucketName == null || storageBucketName.isBlank()) {
                throw new IllegalArgumentException("storageBucketName cannot be blank.");
            }
            storageBucketName = storageBucketName.trim();
            Objects.requireNonNull(verifiedPrefix, "verifiedPrefix cannot be null.");
            Objects.requireNonNull(verifiedInventoryDigestSha256, "verifiedInventoryDigestSha256 cannot be null.");
            Objects.requireNonNull(verifiedPlaylistSha256, "verifiedPlaylistSha256 cannot be null.");
            Objects.requireNonNull(verifiedInitSegmentSha256, "verifiedInitSegmentSha256 cannot be null.");
            if (verifiedObjectCount < 1) {
                throw new IllegalArgumentException("verifiedObjectCount must be >= 1.");
            }
            if (verifiedTotalBytes <= 0L) {
                throw new IllegalArgumentException("verifiedTotalBytes must be > 0.");
            }
            Objects.requireNonNull(verifiedAt, "verifiedAt cannot be null.");
            Objects.requireNonNull(validUntil, "validUntil cannot be null.");
            if (!validUntil.isAfter(verifiedAt)) {
                throw new IllegalArgumentException("validUntil must be strictly after verifiedAt.");
            }
        }
    }

    public record ObjectInventoryEntry(
            String relativePath,
            long sizeBytes,
            String integrityToken
    ) {
        public ObjectInventoryEntry {
            if (relativePath == null || relativePath.isBlank()
                    || relativePath.contains("\n") || relativePath.contains("\r") || relativePath.contains("|")) {
                throw new IllegalArgumentException("Invalid relativePath for inventory digest: " + relativePath);
            }
            if (sizeBytes < 0L) {
                throw new IllegalArgumentException("sizeBytes must be >= 0.");
            }
            if (integrityToken == null || integrityToken.isBlank()
                    || integrityToken.contains("\n") || integrityToken.contains("\r") || integrityToken.contains("|")) {
                throw new IllegalArgumentException("Invalid integrityToken for inventory digest.");
            }
            relativePath = relativePath.trim();
            integrityToken = integrityToken.trim();
        }
    }

    public ReuseEvaluation evaluate(
            MediaHlsVideoRendition candidate,
            ReuseTarget target,
            RemoteVerificationReceipt remoteReceipt,
            Instant now
    ) {
        return evaluate(candidate, target, remoteReceipt, now, DEFAULT_MAX_REMOTE_RECEIPT_AGE);
    }

    public ReuseEvaluation evaluate(
            MediaHlsVideoRendition candidate,
            ReuseTarget target,
            RemoteVerificationReceipt remoteReceipt,
            Instant now,
            Duration maxReceiptAge
    ) {
        Objects.requireNonNull(candidate, "candidate cannot be null.");
        Objects.requireNonNull(target, "target cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Objects.requireNonNull(maxReceiptAge, "maxReceiptAge cannot be null.");
        if (maxReceiptAge.isNegative() || maxReceiptAge.isZero()) {
            throw new IllegalArgumentException("maxReceiptAge must be strictly positive.");
        }

        // 1. Lifecycle availability
        if (!candidate.getStatus().isReusableCandidate()) {
            return new ReuseEvaluation(
                    Decision.UNAVAILABLE_OR_RETIRED,
                    "RENDITION_NOT_AVAILABLE",
                    "Rendition status is " + candidate.getStatus() + "; only VERIFIED_AVAILABLE renditions may be reused."
            );
        }

        // 2. Identity, source content, visibility, and authorized storage destination match
        if (!candidate.getAssetId().equals(target.assetId())) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "ASSET_MISMATCH", "Cross-asset rendition reuse is strictly forbidden.");
        }
        if (!candidate.getSourceVersionId().equals(target.sourceVersionId())
                || candidate.getSourceVersionNumber() != target.sourceVersionNumber()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "SOURCE_VERSION_MISMATCH", "Rendition belongs to a different source version.");
        }
        if (!candidate.getSourceContentSha256().equals(target.sourceContentSha256())) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "SOURCE_SHA256_MISMATCH", "Source binary SHA-256 differs from target source content.");
        }
        if (candidate.getVisibilityScope() != target.requiredVisibilityScope()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "VISIBILITY_SCOPE_MISMATCH", "Cross-visibility reuse is forbidden.");
        }
        if (!candidate.getStorageProviderId().equals(target.requiredStorageProviderId())
                || !candidate.getStorageBucketName().equals(target.requiredStorageBucketName())) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "STORAGE_DESTINATION_MISMATCH", "Candidate storage provider or bucket differs from target destination.");
        }

        // 3. Encoding profile, effective preset, and segment duration policy
        if (candidate.getEncodingProfile() != target.requiredEncodingProfile()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "ENCODING_PROFILE_MISMATCH",
                    "Candidate profile '" + candidate.getEncodingProfile().id() + "' != '" + target.requiredEncodingProfile().id() + "'.");
        }
        if (!candidate.getEffectiveX264Preset().equals(target.requiredEffectiveX264Preset())) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "EFFECTIVE_PRESET_MISMATCH",
                    "Candidate effective preset '" + candidate.getEffectiveX264Preset() + "' != '" + target.requiredEffectiveX264Preset() + "'.");
        }
        if (candidate.getEffectiveSegmentDurationSeconds() != target.requiredSegmentDurationSeconds()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "SEGMENT_DURATION_MISMATCH",
                    "Cannot mix " + candidate.getEffectiveSegmentDurationSeconds() + "s rendition with "
                            + target.requiredSegmentDurationSeconds() + "s target segment policy.");
        }

        // 4. Bitstream & inventory provenance completeness
        if (candidate.getActualCodecString() == null || candidate.getActualCodecString().isBlank()
                || candidate.getActualH264Profile() == null || candidate.getActualH264Profile().isBlank()
                || candidate.getActualH264Level() == null || candidate.getActualH264Level().isBlank()
                || candidate.getBitstreamProvenance() == null
                || candidate.getInitSegmentSha256() == null
                || candidate.getSegmentTimelineDigestSha256() == null
                || candidate.getInventoryDigestSha256() == null
                || candidate.getActualFrameRate() == null
                || candidate.getSegmentCount() == null
                || candidate.getDurationSeconds() == null
                || candidate.getTotalSizeBytes() == null
                || candidate.getObjectCount() == null) {
            return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_VERIFIED_PROVENANCE",
                    "Candidate rendition lacks required verified codec, bitstream, timeline, or inventory provenance.");
        }
        if (candidate.getBitstreamProvenance() == HlsBitstreamProvenance.LEGACY_UNVERIFIED) {
            return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "LEGACY_UNVERIFIED_PROVENANCE",
                    "Legacy unverified provenance cannot prove reuse eligibility.");
        }
        if (target.requiredEncodingProfile().requiresStrictBitstreamMetadata()) {
            if (candidate.getBitstreamProvenance() != HlsBitstreamProvenance.SPS_AVCC_VERIFIED) {
                return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_STRICT_SPS_PROVENANCE",
                        "Strict profile requires SPS_AVCC_VERIFIED provenance.");
            }
            if (candidate.getVerifiedMaxRefFrames() == null) {
                return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_VERIFIED_REF_FRAMES",
                        "Strict profile requires verifiedMaxRefFrames provenance.");
            }
            if (!"High".equals(candidate.getActualH264Profile().trim())
                    || candidate.getVerifiedMaxRefFrames() < 1
                    || candidate.getVerifiedMaxRefFrames() > MediaHlsVideoRendition.MAX_EFFICIENT_REF_FRAMES) {
                return new ReuseEvaluation(Decision.INCOMPATIBLE, "H264_CONFORMANCE_MISMATCH",
                        "Candidate H.264 profile/reference frames violate efficient-h264-v1 constraints.");
            }
        }
        if (!candidate.getActualCodecString().trim().startsWith("avc1.")) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "CODEC_FAMILY_MISMATCH",
                    "Only H.264 (avc1.*) renditions are compatible with this delivery ladder.");
        }

        // 5. Color metadata compatibility
        if (target.expectedColorMetadataJson() != null && !target.expectedColorMetadataJson().isBlank()) {
            if (candidate.getColorMetadataJson() == null || candidate.getColorMetadataJson().isBlank()) {
                return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_COLOR_METADATA",
                        "Candidate lacks color metadata required to confirm SDR/color switching compatibility.");
            }
            if (!candidate.getColorMetadataJson().trim().equals(target.expectedColorMetadataJson().trim())) {
                return new ReuseEvaluation(Decision.INCOMPATIBLE, "COLOR_METADATA_MISMATCH",
                        "Candidate color metadata differs from target ladder color space.");
            }
        }

        // 6. Frame rate, segment count, video duration, and grounded media timeline proof
        if (Math.abs(candidate.getActualFrameRate() - target.expectedFrameRate()) > MAX_FRAME_RATE_DRIFT_FPS) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "FRAME_RATE_MISMATCH",
                    "Candidate frame rate deviates from target.");
        }
        if (candidate.getSegmentCount() != target.expectedSegmentCount()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "SEGMENT_COUNT_MISMATCH",
                    "Candidate segment count does not match target.");
        }
        if (Math.abs(candidate.getDurationSeconds() - target.expectedDurationSeconds()) > MAX_VIDEO_DURATION_DRIFT_SECONDS) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "VIDEO_DURATION_MISMATCH",
                    "Candidate video duration deviates from target.");
        }

        MediaTimelineProof timelineProof = target.mediaTimelineProof();
        if (timelineProof == null) {
            return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_MEDIA_TIMELINE_PROOF",
                    "Grounded media timeline proof is absent; nominal #EXTINF durations alone never prove switching compatibility.");
        }
        if (!timelineProof.mediaTimelineOriginVerified()
                || !timelineProof.independentKeyframesVerified()
                || !timelineProof.ptsDtsCompatibilityVerified()
                || !timelineProof.audioTimelineAlignmentVerified()) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "INCOMPLETE_MEDIA_TIMELINE_PROOF",
                    "Media timeline origin, independent keyframes, PTS/DTS compatibility, and audio alignment must all be verified before reuse.");
        }

        boolean exactDigestMatch = timelineProof.expectedSegmentTimelineDigestSha256() != null
                && timelineProof.expectedSegmentTimelineDigestSha256().equals(candidate.getSegmentTimelineDigestSha256());
        if (!exactDigestMatch) {
            if (timelineProof.observedMaxBoundarySkewSeconds() == null
                    || timelineProof.policyMaxAllowedBoundarySkewSeconds() == null) {
                return new ReuseEvaluation(Decision.UNKNOWN_PROVENANCE, "MISSING_BOUNDARY_SKEW_PROOF",
                        "Timeline digest differs and no explicit observed/policy boundary skew proof was supplied.");
            }
            if (timelineProof.observedMaxBoundarySkewSeconds() > timelineProof.policyMaxAllowedBoundarySkewSeconds()) {
                return new ReuseEvaluation(Decision.INCOMPATIBLE, "SEGMENT_BOUNDARY_TIMELINE_SKEW",
                        "Observed segment boundary skew exceeds caller-authorized timeline policy threshold.");
            }
        }

        // 7. Bounded remote verification receipt (existence + exact inventory identity + integrity + validity scope)
        if (remoteReceipt == null) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_RECEIPT_MISSING",
                    "Remote verification receipt is required; database metadata alone never proves physical R2 objects exist.");
        }
        if (!remoteReceipt.renditionId().equals(candidate.getId())
                || (candidate.getPersistenceVersion() != null
                    && remoteReceipt.expectedPersistenceVersion() != candidate.getPersistenceVersion().longValue())
                || !remoteReceipt.storageProviderId().equals(candidate.getStorageProviderId())
                || !remoteReceipt.storageBucketName().equals(candidate.getStorageBucketName())
                || !remoteReceipt.verifiedPrefix().equals(candidate.getRenditionPrefix())) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_RECEIPT_BINDING_MISMATCH",
                    "Remote verification receipt does not match candidate rendition identity, generation, provider, bucket, or prefix.");
        }
        if (!remoteReceipt.playlistVerifiedPresent() || !remoteReceipt.allSegmentsVerifiedPresent()) {
            return new ReuseEvaluation(Decision.UNAVAILABLE_OR_RETIRED, "REMOTE_OBJECTS_MISSING",
                    "Remote verification reported missing playlist or media segments.");
        }

        // Authoritative inventory & playlist hash trust boundary: lightweight projections without
        // hydrated objectsManifestJson cannot establish playlist/inventory parity and fail closed.
        var inventoryOpt = candidate.parsedAuthoritativeInventory();
        if (inventoryOpt.isEmpty()) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "AUTHORITATIVE_INVENTORY_NOT_HYDRATED",
                    "Full authoritative object inventory must be hydrated to verify playlist hash and inventory parity.");
        }
        HlsRenditionObjectInventory authoritativeInventory = inventoryOpt.get();
        if (!authoritativeInventory.canonicalInventoryDigest().equals(candidate.getInventoryDigestSha256())
                || authoritativeInventory.objectCount() != candidate.getObjectCount()
                || authoritativeInventory.totalSizeBytes() != candidate.getTotalSizeBytes()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "AUTHORITATIVE_INVENTORY_INTEGRITY_MISMATCH",
                    "Stored objectsManifestJson does not match recorded inventory digest, object count, or total bytes.");
        }
        if (!remoteReceipt.verifiedPlaylistSha256().equals(authoritativeInventory.playlistSha256())) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "REMOTE_PLAYLIST_HASH_MISMATCH",
                    "Remote verifiedPlaylistSha256 does not match authoritative stored playlist SHA-256.");
        }
        if (!remoteReceipt.verifiedInventoryDigestSha256().equals(candidate.getInventoryDigestSha256())
                || !remoteReceipt.verifiedInitSegmentSha256().equals(candidate.getInitSegmentSha256())
                || remoteReceipt.verifiedObjectCount() != candidate.getObjectCount()
                || remoteReceipt.verifiedTotalBytes() != candidate.getTotalSizeBytes()) {
            return new ReuseEvaluation(Decision.INCOMPATIBLE, "REMOTE_INVENTORY_IDENTITY_MISMATCH",
                    "Remote object inventory digest, init segment hash, object count, or total bytes diverge from immutable rendition record.");
        }
        if (!remoteReceipt.immutableIntegrityVerified()) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_INTEGRITY_UNVERIFIED",
                    "Physical existence and inventory match, but immutable content integrity guarantee is unverified.");
        }
        if (remoteReceipt.verifiedAt().isAfter(now)) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_RECEIPT_FUTURE_TIMESTAMP",
                    "Remote verification receipt timestamp is in the future.");
        }
        if (!now.isBefore(remoteReceipt.validUntil())) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_RECEIPT_EXPIRED",
                    "Remote verification receipt validity window has expired.");
        }
        Duration receiptAge = Duration.between(remoteReceipt.verifiedAt(), now);
        if (receiptAge.compareTo(maxReceiptAge) > 0) {
            return new ReuseEvaluation(Decision.REVERIFICATION_REQUIRED, "REMOTE_RECEIPT_STALE",
                    "Remote verification receipt exceeds max freshness age.");
        }

        return new ReuseEvaluation(Decision.SAFE_TO_REUSE, "VERIFIED_COMPATIBLE",
                "Rendition satisfies identity, profile, grounded timeline, inventory identity, and fresh integrity receipt checks.");
    }

    /**
     * Platform-independent SHA-256 digest over canonical per-segment durations using explicit
     * {@code '\n'} line separators and fixed 3-decimal {@link BigDecimal} rounding ({@code HALF_UP}).
     */
    public static ContentHash computeSegmentTimelineDigest(List<Double> segmentDurationsSeconds) {
        if (segmentDurationsSeconds == null || segmentDurationsSeconds.isEmpty()) {
            throw new IllegalArgumentException("segmentDurationsSeconds cannot be null or empty.");
        }
        StringBuilder canonical = new StringBuilder(segmentDurationsSeconds.size() * 8);
        for (Double duration : segmentDurationsSeconds) {
            if (duration == null || !Double.isFinite(duration) || duration <= 0.0) {
                throw new IllegalArgumentException("Every segment duration must be finite and > 0.");
            }
            BigDecimal normalized = BigDecimal.valueOf(duration).setScale(3, RoundingMode.HALF_UP);
            canonical.append(normalized.toPlainString()).append('\n');
        }
        return sha256Utf8(canonical.toString());
    }

    /**
     * Platform-independent SHA-256 digest over an immutable rendition's complete object inventory
     * (sorted by {@code relativePath ASC}, joined with explicit {@code '\n'}).
     */
    public static ContentHash computeObjectInventoryDigest(List<ObjectInventoryEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Object inventory entries cannot be null or empty.");
        }
        List<ObjectInventoryEntry> sorted = entries.stream()
                .peek(e -> Objects.requireNonNull(e, "Inventory entry cannot be null."))
                .sorted(Comparator.comparing(ObjectInventoryEntry::relativePath))
                .toList();
        StringBuilder canonical = new StringBuilder(sorted.size() * 64);
        String previousPath = null;
        for (ObjectInventoryEntry entry : sorted) {
            if (entry.relativePath().equals(previousPath)) {
                throw new IllegalArgumentException("Duplicate relativePath in object inventory: " + entry.relativePath());
            }
            previousPath = entry.relativePath();
            canonical.append(entry.relativePath())
                    .append('|')
                    .append(entry.sizeBytes())
                    .append('|')
                    .append(entry.integrityToken())
                    .append('\n');
        }
        return sha256Utf8(canonical.toString());
    }

    private static ContentHash sha256Utf8(String canonicalText) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(canonicalText.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return ContentHash.of(hex.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest unavailable.", e);
        }
    }
}
