package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.StalePurgeClaimException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.PackageRetentionSnapshot;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Transactional ownership and deletion-reservation coordinator for immutable HLS video renditions
 * ({@code media_hls_video_renditions}) and package references ({@code media_hls_package_rendition_refs}).
 *
 * <p><strong>Strict Global Lock Order (Deadlock Prevention):</strong>
 * <ol>
 *     <li>{@code MediaAsset (FOR UPDATE)}</li>
 *     <li>{@code media_hls_track_packages (FOR UPDATE, ORDER BY id ASC)} when package state is involved</li>
 *     <li>{@code media_hls_video_renditions (FOR UPDATE, ORDER BY id ASC)}</li>
 *     <li>{@code media_hls_package_rendition_refs} reads/writes</li>
 * </ol>
 *
 * <p><strong>Hardened Lifecycle &amp; Physical Ownership Guarantees:</strong>
 * <ul>
 *     <li>Closed package lifecycle allowlist: unknown package statuses always fail closed.</li>
 *     <li>{@code SUPERSEDED} alone never clears {@code ROLLBACK_RETAINED} protection; releasing references
 *     for a {@code SUPERSEDED} package requires authoritative rollback-retention expiration
 *     ({@code superseded_at != null && purge_after != null && now >= purge_after}) AND an explicit
 *     {@link RollbackRetentionClearance}.</li>
 *     <li>{@code IN_PROGRESS_PUBLICATION} references are fenced by exact {@code reservationToken}:
 *     stale publication attempts cannot replay, transition, or release another attempt's references.</li>
 *     <li>Enforces canonical physical rendition ownership ({@link HlsPackageKeyValidator#validateRenditionOwnership}),
 *     provider/bucket/visibility parity, and prefix disjointness at every write boundary.</li>
 *     <li>Strictly DB-only state &amp; fencing transitions; zero remote R2 calls, zero background deletion worker.</li>
 * </ul>
 */
@Service
public class HlsRenditionOwnershipService {

    /**
     * Closed allowlist of track package lifecycle statuses defined in {@code V101}.
     * Unknown or null values fail closed immediately.
     */
    public enum KnownTrackPackageStatus {
        PROCESSING,
        READY,
        FAILED,
        ABANDONED,
        SUPERSEDED,
        PURGING,
        PURGED;

        public static KnownTrackPackageStatus parseRequired(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalStateException("Track package status cannot be null or blank (fail-closed).");
            }
            try {
                return KnownTrackPackageStatus.valueOf(raw.trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("Unknown track package lifecycle status '" + raw + "' (fail-closed).", ex);
            }
        }
    }

    public record RenditionAttachmentSpec(
            UUID renditionId,
            int sortOrder
    ) {
        public RenditionAttachmentSpec {
            Objects.requireNonNull(renditionId, "renditionId cannot be null.");
            if (sortOrder < 0) {
                throw new IllegalArgumentException("sortOrder must be >= 0, got: " + sortOrder);
            }
        }
    }

    /**
     * Explicit authorization proof required to release package-to-rendition references on a retired package.
     */
    public sealed interface ReferenceReleaseAuthorization
            permits RollbackRetentionClearance, PublicationAttemptReleaseAuthorization, TerminalPurgeReleaseAuthorization {
    }

    /**
     * Authoritative rollback-retention clearance required before releasing {@code ROLLBACK_RETAINED}
     * references from a {@code SUPERSEDED} package. Must match the database's authoritative {@code purge_after}
     * timestamp and prove the retention window has elapsed.
     */
    public record RollbackRetentionClearance(
            Instant expectedAuthoritativePurgeAfter,
            String clearanceReason
    ) implements ReferenceReleaseAuthorization {
        public RollbackRetentionClearance {
            Objects.requireNonNull(expectedAuthoritativePurgeAfter, "expectedAuthoritativePurgeAfter cannot be null.");
            if (clearanceReason == null || clearanceReason.isBlank()) {
                throw new IllegalArgumentException("clearanceReason cannot be blank.");
            }
            clearanceReason = clearanceReason.trim();
        }
    }

    /**
     * Fenced authorization proving the caller owns the {@code IN_PROGRESS_PUBLICATION} reservation
     * being released from a {@code FAILED} or {@code ABANDONED} package.
     */
    public record PublicationAttemptReleaseAuthorization(
            String expectedReservationToken
    ) implements ReferenceReleaseAuthorization {
        public PublicationAttemptReleaseAuthorization {
            if (expectedReservationToken == null || expectedReservationToken.isBlank()) {
                throw new IllegalArgumentException("expectedReservationToken cannot be blank.");
            }
            expectedReservationToken = expectedReservationToken.trim();
        }
    }

    /**
     * Authorization for releasing references from packages already in terminal {@code PURGING} or {@code PURGED}
     * status (past rollback retention).
     */
    public record TerminalPurgeReleaseAuthorization(
            String auditReason
    ) implements ReferenceReleaseAuthorization {
        public TerminalPurgeReleaseAuthorization {
            if (auditReason == null || auditReason.isBlank()) {
                throw new IllegalArgumentException("auditReason cannot be blank.");
            }
            auditReason = auditReason.trim();
        }
    }

    public record DeletionReservationLease(
            UUID renditionId,
            UUID renditionUuid,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            HlsRenditionVisibilityScope visibilityScope,
            StorageProviderId storageProviderId,
            String storageBucketName,
            StorageKey renditionPrefix,
            String deletionFenceToken,
            long persistenceVersion,
            Instant reservedAt,
            Instant claimExpiresAt
    ) {
    }

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final ClockPort clockPort;

    public HlsRenditionOwnershipService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            ClockPort clockPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "mediaAssetRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
    }

    /**
     * Atomically attaches verified immutable renditions to a {@code VIDEO_ONLY} track package.
     */
    @Transactional
    public List<MediaHlsPackageRenditionRef> attachVerifiedRenditionsToPackage(
            UUID assetId,
            UUID packageId,
            List<RenditionAttachmentSpec> attachments,
            HlsPackageRenditionRefRole refRole,
            String reservationToken
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(refRole, "refRole cannot be null.");
        if (attachments == null || attachments.isEmpty()) {
            throw new IllegalArgumentException("At least one rendition attachment is required.");
        }
        String normalizedToken = validateReservationTokenForRole(refRole, reservationToken);

        Set<UUID> requestedIds = new HashSet<>();
        Set<Integer> requestedSortOrders = new HashSet<>();
        for (RenditionAttachmentSpec spec : attachments) {
            Objects.requireNonNull(spec, "attachment spec cannot be null.");
            if (!requestedIds.add(spec.renditionId())) {
                throw new IllegalArgumentException("Duplicate renditionId in attachment request: " + spec.renditionId());
            }
            if (!requestedSortOrders.add(spec.sortOrder())) {
                throw new IllegalArgumentException("Duplicate sortOrder in attachment request: " + spec.sortOrder());
            }
        }

        // STEP 1: MediaAsset lock FIRST
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        // STEP 2: TrackPackages lock SECOND (ORDER BY id ASC)
        TrackPackageRecord targetPackage = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(asset.getId()).stream()
                .filter(p -> packageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Track package [" + packageId + "] not found under MediaAsset [" + assetId + "]."
                ));

        if (targetPackage.packageMode() != HlsPackageMode.VIDEO_ONLY) {
            throw new IllegalArgumentException(
                    "Only VIDEO_ONLY packages may attach video renditions; package [" + packageId
                            + "] has mode " + targetPackage.packageMode() + "."
            );
        }

        // Closed package status <-> reference role compatibility check
        KnownTrackPackageStatus pkgStatus = KnownTrackPackageStatus.parseRequired(targetPackage.status());
        validatePackageStatusAllowsAttachRole(packageId, pkgStatus, refRole);

        // STEP 3: VideoRenditions lock THIRD in deterministic UUID string ASC order
        List<UUID> sortedRenditionIds = attachments.stream()
                .map(RenditionAttachmentSpec::renditionId)
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<MediaHlsVideoRendition> lockedRenditions = renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRenditionIds);
        Map<UUID, MediaHlsVideoRendition> renditionById = new HashMap<>();
        for (MediaHlsVideoRendition rendition : lockedRenditions) {
            renditionById.put(rendition.getId(), rendition);
        }
        if (renditionById.size() != sortedRenditionIds.size()) {
            throw new IllegalArgumentException("One or more requested video renditions do not exist.");
        }

        HlsRenditionVisibilityScope requiredVisibility = toVisibilityScope(targetPackage.destination());
        StorageProviderId packageProviderId = StorageProviderId.of(targetPackage.storageProviderId());
        String packageBucket = HlsPackageKeyValidator.validateBucketName(targetPackage.storageBucketName());
        StorageKey packagePrefix = StorageKey.of(targetPackage.basePrefix());

        // Inspect existing refs on this package for idempotency, sortOrder collision, tier uniqueness, and reservation consistency
        List<MediaHlsPackageRenditionRef> existingRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        Map<UUID, MediaHlsPackageRenditionRef> existingByRenditionId = new HashMap<>();
        Map<String, UUID> existingTierOwner = new HashMap<>();
        Map<Integer, UUID> existingSortOwner = new HashMap<>();
        for (MediaHlsPackageRenditionRef existing : existingRefs) {
            if (existing.refRole() != refRole) {
                throw new IllegalStateException(
                        "Package [" + packageId + "] already holds references with role " + existing.refRole()
                                + "; cannot mix with " + refRole + "."
                );
            }
            if (refRole == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                    && !Objects.equals(existing.reservationToken(), normalizedToken)) {
                throw new IllegalStateException(
                        "Package [" + packageId + "] is already reserved by a different publication attempt."
                );
            }
            existingByRenditionId.put(existing.renditionId(), existing);
            existingTierOwner.put(existing.qualityTier(), existing.renditionId());
            existingSortOwner.put(existing.sortOrder(), existing.renditionId());
        }

        Set<String> newTiersInBatch = new HashSet<>();
        for (RenditionAttachmentSpec spec : attachments) {
            MediaHlsVideoRendition rendition = renditionById.get(spec.renditionId());
            if (!rendition.getAssetId().equals(targetPackage.assetId())
                    || !rendition.getSourceVersionId().equals(targetPackage.sourceVersionId())
                    || rendition.getSourceVersionNumber() != targetPackage.sourceVersionNumber()) {
                throw new IllegalArgumentException(
                        "Cross-asset or cross-source-version attachment rejected for rendition ["
                                + rendition.getId() + "] and package [" + packageId + "]."
                );
            }
            if (rendition.getVisibilityScope() != requiredVisibility
                    || !rendition.getStorageProviderId().equals(packageProviderId)
                    || !rendition.getStorageBucketName().equals(packageBucket)) {
                throw new IllegalArgumentException(
                        "Storage provider, bucket, or visibility mismatch between package [" + packageId
                                + "] and rendition [" + rendition.getId() + "]."
                );
            }
            if (!rendition.getStatus().acceptsNewPackageReferences()) {
                throw new IllegalStateException(
                        "Rendition [" + rendition.getId() + "] is in status " + rendition.getStatus()
                                + " and cannot accept new package references (deletion reservation or unavailable)."
                );
            }

            // Authoritative canonical physical ownership & disjointness check
            HlsPackageKeyValidator.validateRenditionOwnership(
                    rendition.getAssetId(),
                    rendition.getSourceVersionNumber(),
                    rendition.getRenditionUuid(),
                    rendition.getStorageProviderId(),
                    rendition.getStorageBucketName(),
                    rendition.getRenditionPrefix(),
                    rendition.getPlaylistKey(),
                    rendition.getInitSegmentKey()
            );
            HlsPackageKeyValidator.assertDisjointPrefixes(packagePrefix, rendition.getRenditionPrefix());

            UUID existingOwnerForTier = existingTierOwner.get(rendition.getQualityTier());
            if (existingOwnerForTier != null && !existingOwnerForTier.equals(rendition.getId())) {
                throw new IllegalStateException(
                        "Package [" + packageId + "] already owns quality tier '" + rendition.getQualityTier()
                                + "' via rendition [" + existingOwnerForTier + "]."
                );
            }
            UUID existingOwnerForSort = existingSortOwner.get(spec.sortOrder());
            if (existingOwnerForSort != null && !existingOwnerForSort.equals(rendition.getId())) {
                throw new IllegalStateException(
                        "Package [" + packageId + "] already occupies sortOrder " + spec.sortOrder()
                                + " with rendition [" + existingOwnerForSort + "]."
                );
            }
            if (!newTiersInBatch.add(rendition.getQualityTier())) {
                throw new IllegalArgumentException(
                        "Duplicate quality tier '" + rendition.getQualityTier() + "' in attachment batch."
                );
            }
        }

        Instant lockedNow = clockPort.now();
        List<RenditionAttachmentSpec> orderedBySort = attachments.stream()
                .sorted(Comparator.comparingInt(RenditionAttachmentSpec::sortOrder))
                .toList();

        List<MediaHlsPackageRenditionRef> savedRefs = new ArrayList<>();
        for (RenditionAttachmentSpec spec : orderedBySort) {
            MediaHlsPackageRenditionRef existing = existingByRenditionId.get(spec.renditionId());
            if (existing != null) {
                if (existing.sortOrder() == spec.sortOrder()
                        && existing.refRole() == refRole
                        && Objects.equals(existing.reservationToken(), normalizedToken)) {
                    savedRefs.add(existing);
                    continue;
                }
                throw new IllegalStateException(
                        "Existing reference for (package=" + packageId + ", rendition=" + spec.renditionId()
                                + ") conflicts with requested sortOrder, refRole, or reservationToken."
                );
            }
            MediaHlsVideoRendition rendition = renditionById.get(spec.renditionId());
            MediaHlsPackageRenditionRef newRef = new MediaHlsPackageRenditionRef(
                    UUID.randomUUID(),
                    packageId,
                    rendition.getId(),
                    targetPackage.assetId(),
                    targetPackage.sourceVersionId(),
                    targetPackage.sourceVersionNumber(),
                    rendition.getQualityTier(),
                    spec.sortOrder(),
                    refRole,
                    normalizedToken,
                    lockedNow
            );
            savedRefs.add(renditionPort.saveRef(newRef));
        }
        return List.copyOf(savedRefs);
    }

    /**
     * Performs a strictly validated, fenced role transition for all references owned by {@code packageId}.
     *
     * <p>Permitted transitions:
     * <ul>
     *     <li>{@code IN_PROGRESS_PUBLICATION -> ACTIVE_PACKAGE}: ONLY when package is {@code READY}
     *     and every existing reference matches {@code expectedReservationToken}.</li>
     *     <li>{@code ACTIVE_PACKAGE -> ROLLBACK_RETAINED}: ONLY when package is {@code SUPERSEDED}.</li>
     *     <li>{@code ROLLBACK_RETAINED -> ACTIVE_PACKAGE}: ONLY when package is {@code READY} (O(1) rollback).</li>
     * </ul>
     */
    @Transactional
    public int transitionPackageReferenceRole(
            UUID assetId,
            UUID packageId,
            HlsPackageRenditionRefRole expectedCurrentRole,
            String expectedReservationToken,
            HlsPackageRenditionRefRole targetRole
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(expectedCurrentRole, "expectedCurrentRole cannot be null.");
        Objects.requireNonNull(targetRole, "targetRole cannot be null.");

        if (expectedCurrentRole == targetRole) {
            throw new IllegalArgumentException("No-op or self role transition rejected: " + targetRole);
        }

        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        TrackPackageRecord pkg = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(asset.getId()).stream()
                .filter(p -> packageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Track package [" + packageId + "] not found under MediaAsset [" + assetId + "]."
                ));

        KnownTrackPackageStatus pkgStatus = KnownTrackPackageStatus.parseRequired(pkg.status());
        validateAllowedRoleTransition(packageId, pkgStatus, expectedCurrentRole, targetRole);

        List<MediaHlsPackageRenditionRef> existingRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        if (existingRefs.isEmpty()) {
            throw new IllegalStateException("Package [" + packageId + "] has no rendition references to transition.");
        }

        String normalizedExpectedToken = null;
        if (expectedCurrentRole == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
            if (expectedReservationToken == null || expectedReservationToken.isBlank()) {
                throw new IllegalArgumentException(
                        "Transitioning IN_PROGRESS_PUBLICATION references requires expectedReservationToken."
                );
            }
            normalizedExpectedToken = expectedReservationToken.trim();
        }

        for (MediaHlsPackageRenditionRef ref : existingRefs) {
            if (ref.refRole() != expectedCurrentRole) {
                throw new IllegalStateException(
                        "Reference [" + ref.id() + "] on package [" + packageId + "] has role " + ref.refRole()
                                + ", expected " + expectedCurrentRole + "."
                );
            }
            if (expectedCurrentRole == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                    && !Objects.equals(ref.reservationToken(), normalizedExpectedToken)) {
                throw new IllegalStateException(
                        "Stale publication attempt rejected: reservationToken mismatch on package [" + packageId + "]."
                );
            }
        }

        return renditionPort.updateRefRoleForPackage(packageId, targetRole, null);
    }

    /**
     * Atomically transfers {@code IN_PROGRESS_PUBLICATION} reference ownership on a resumable
     * {@code PROCESSING} candidate package to a newer lease generation's reservation token
     * (e.g., after worker restart or lease reclaim), immediately fencing out any prior stale worker.
     */
    @Transactional
    public int transferInProgressPublicationReservation(
            UUID assetId,
            UUID packageId,
            String requiredCurrentTokenPrefix,
            String newReservationToken
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        if (requiredCurrentTokenPrefix == null || requiredCurrentTokenPrefix.isBlank()) {
            throw new IllegalArgumentException("requiredCurrentTokenPrefix cannot be blank.");
        }
        if (newReservationToken == null || newReservationToken.isBlank()) {
            throw new IllegalArgumentException("newReservationToken cannot be blank.");
        }
        String normalizedPrefix = requiredCurrentTokenPrefix.trim();
        String normalizedNewToken = newReservationToken.trim();

        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        TrackPackageRecord pkg = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(asset.getId()).stream()
                .filter(p -> packageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Track package [" + packageId + "] not found under MediaAsset [" + assetId + "]."
                ));
        KnownTrackPackageStatus pkgStatus = KnownTrackPackageStatus.parseRequired(pkg.status());
        if (pkgStatus != KnownTrackPackageStatus.PROCESSING) {
            throw new IllegalStateException(
                    "Cannot transfer IN_PROGRESS_PUBLICATION reservation on non-PROCESSING package [" + packageId
                            + "] (status=" + pkgStatus + ")."
            );
        }

        List<MediaHlsPackageRenditionRef> existingRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        if (existingRefs.isEmpty()) {
            throw new IllegalStateException(
                    "Candidate package [" + packageId + "] has no IN_PROGRESS_PUBLICATION references to adopt."
            );
        }
        for (MediaHlsPackageRenditionRef ref : existingRefs) {
            if (ref.refRole() != HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
                throw new IllegalStateException(
                        "Candidate package [" + packageId + "] reference [" + ref.id()
                                + "] has unexpected role " + ref.refRole() + " (expected IN_PROGRESS_PUBLICATION)."
                );
            }
            if (ref.reservationToken() == null || !ref.reservationToken().startsWith(normalizedPrefix)) {
                throw new IllegalStateException(
                        "Candidate package [" + packageId + "] reference [" + ref.id()
                                + "] reservation token does not belong to job prefix '" + normalizedPrefix + "'."
                );
            }
        }
        return renditionPort.updateRefRoleForPackage(
                packageId,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                normalizedNewToken
        );
    }

    /**
     * Releases package-to-rendition reference rows ONLY with explicit lifecycle-matched authorization.
     *
     * <p><strong>Rollback Protection Guarantee:</strong> {@code SUPERSEDED} alone NEVER unlocks
     * {@code ROLLBACK_RETAINED} references — authoritative DB {@code superseded_at} and
     * {@code purge_after <= lockedNow} plus a matching {@link RollbackRetentionClearance} are mandatory.
     */
    @Transactional
    public int releaseReferencesForRetiredPackage(
            UUID assetId,
            UUID packageId,
            ReferenceReleaseAuthorization authorization
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(authorization, "ReferenceReleaseAuthorization cannot be null (fail-closed).");

        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        TrackPackageRecord pkg = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(asset.getId()).stream()
                .filter(p -> packageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Track package [" + packageId + "] not found under MediaAsset [" + assetId + "]."
                ));

        KnownTrackPackageStatus pkgStatus = KnownTrackPackageStatus.parseRequired(pkg.status());
        if (pkgStatus == KnownTrackPackageStatus.READY || pkgStatus == KnownTrackPackageStatus.PROCESSING) {
            throw new IllegalStateException(
                    "Cannot release rendition references for live or in-progress package [" + packageId
                            + "] in status " + pkgStatus + "."
            );
        }

        List<MediaHlsPackageRenditionRef> existingRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        Instant lockedNow = clockPort.now();

        switch (pkgStatus) {
            case SUPERSEDED -> {
                if (!(authorization instanceof RollbackRetentionClearance clearance)) {
                    throw new IllegalStateException(
                            "Releasing references for SUPERSEDED package [" + packageId
                                    + "] requires explicit RollbackRetentionClearance."
                    );
                }
                PackageRetentionSnapshot retention = renditionPort.findPackageRetentionMetadataForUpdate(packageId)
                        .orElseThrow(() -> new IllegalStateException(
                                "Authoritative retention metadata unavailable for SUPERSEDED package ["
                                        + packageId + "] (fail-closed)."
                        ));
                if (!"SUPERSEDED".equals(retention.status())
                        || retention.supersededAt() == null
                        || retention.purgeAfter() == null) {
                    throw new IllegalStateException(
                            "SUPERSEDED package [" + packageId
                                    + "] lacks authoritative supersededAt/purgeAfter retention timestamps (fail-closed)."
                    );
                }
                if (!retention.purgeAfter().equals(clearance.expectedAuthoritativePurgeAfter())) {
                    throw new IllegalStateException(
                            "RollbackRetentionClearance purgeAfter does not match authoritative database purge_after for package ["
                                    + packageId + "]."
                    );
                }
                if (lockedNow.isBefore(retention.purgeAfter())) {
                    throw new IllegalStateException(
                            "Cannot release ROLLBACK_RETAINED references for SUPERSEDED package [" + packageId
                                    + "] before rollback retention expires (purgeAfter=" + retention.purgeAfter()
                                    + ", now=" + lockedNow + ")."
                    );
                }
            }
            case FAILED, ABANDONED -> {
                boolean hasInProgressRefs = existingRefs.stream()
                        .anyMatch(r -> r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);
                if (hasInProgressRefs) {
                    if (!(authorization instanceof PublicationAttemptReleaseAuthorization pubAuth)) {
                        throw new IllegalStateException(
                                "Releasing IN_PROGRESS_PUBLICATION references on " + pkgStatus + " package [" + packageId
                                        + "] requires PublicationAttemptReleaseAuthorization with matching reservationToken."
                        );
                    }
                    for (MediaHlsPackageRenditionRef ref : existingRefs) {
                        if (ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                                && !Objects.equals(ref.reservationToken(), pubAuth.expectedReservationToken())) {
                            throw new IllegalStateException(
                                    "Stale publication attempt cannot release references owned by another attempt on package ["
                                            + packageId + "]."
                            );
                        }
                    }
                } else if (!(authorization instanceof TerminalPurgeReleaseAuthorization)
                        && !(authorization instanceof PublicationAttemptReleaseAuthorization)) {
                    throw new IllegalStateException(
                            "Unsupported release authorization for " + pkgStatus + " package [" + packageId + "]."
                    );
                }
            }
            case PURGING, PURGED -> {
                if (!(authorization instanceof TerminalPurgeReleaseAuthorization)
                        && !(authorization instanceof RollbackRetentionClearance)) {
                    throw new IllegalStateException(
                            "Releasing references for " + pkgStatus + " package [" + packageId
                                    + "] requires TerminalPurgeReleaseAuthorization."
                    );
                }
            }
            default -> throw new IllegalStateException("Unsupported package status for reference release: " + pkgStatus);
        }

        return renditionPort.deleteRefsByPackageId(packageId);
    }

    /**
     * Durably reserves an unreferenced rendition for future deletion under strict locks,
     * canonical physical ownership validation, and deletion fencing.
     */
    @Transactional
    public DeletionReservationLease reserveUnreferencedRenditionForDeletion(
            UUID assetId,
            UUID renditionId,
            String deletionFenceToken,
            Duration claimDuration
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        Objects.requireNonNull(claimDuration, "claimDuration cannot be null.");
        if (claimDuration.isNegative() || claimDuration.isZero()
                || claimDuration.compareTo(MediaHlsVideoRendition.MAX_DELETION_CLAIM_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "claimDuration must be > 0 and <= " + MediaHlsVideoRendition.MAX_DELETION_CLAIM_DURATION
                            + ", got: " + claimDuration
            );
        }

        // STEP 1: MediaAsset lock FIRST
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        // STEP 2: VideoRendition lock SECOND
        MediaHlsVideoRendition rendition = renditionPort.findByIdForUpdate(renditionId)
                .orElseThrow(() -> new IllegalArgumentException("Video rendition not found: " + renditionId));
        if (!asset.getId().equals(rendition.getAssetId())) {
            throw new IllegalArgumentException(
                    "Video rendition [" + renditionId + "] does not belong to MediaAsset [" + assetId + "]."
            );
        }

        // Canonical physical ownership guard: never reserve a legacy package prefix or mismatched prefix
        HlsPackageKeyValidator.validateRenditionOwnership(
                rendition.getAssetId(),
                rendition.getSourceVersionNumber(),
                rendition.getRenditionUuid(),
                rendition.getStorageProviderId(),
                rendition.getStorageBucketName(),
                rendition.getRenditionPrefix(),
                rendition.getPlaylistKey(),
                rendition.getInitSegmentKey()
        );

        // Authoritative InnoDB current-read locking check (MediaAsset -> VideoRendition -> Reference rows FOR UPDATE).
        // Prevents stale REPEATABLE READ consistent-read snapshots from overlooking committed references.
        List<MediaHlsPackageRenditionRef> currentRefs =
                renditionPort.findRefsByRenditionIdForUpdateOrderByIdAsc(renditionId);
        if (!currentRefs.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot reserve video rendition [" + renditionId + "] for deletion: " + currentRefs.size()
                            + " active/rollback/in-progress package reference(s) still protect it."
            );
        }

        Instant lockedNow = clockPort.now();
        Instant claimExpiresAt = lockedNow.plus(claimDuration);
        rendition.reserveForDeletion(deletionFenceToken, lockedNow, claimExpiresAt);
        MediaHlsVideoRendition saved = renditionPort.save(rendition);

        long persistedVersion = saved.getPersistenceVersion() != null ? saved.getPersistenceVersion() : 0L;
        return toLease(saved, persistedVersion);
    }

    /**
     * Fenced DB-only transition {@code DELETION_RESERVED -> PURGING}.
     */
    @Transactional
    public DeletionReservationLease beginFencedPurge(DeletionReservationLease lease) {
        Objects.requireNonNull(lease, "lease cannot be null.");
        LockedLeaseContext ctx = lockAndValidateLease(lease, HlsVideoRenditionStatus.DELETION_RESERVED);
        if (!renditionPort.findRefsByRenditionIdForUpdateOrderByIdAsc(lease.renditionId()).isEmpty()) {
            throw new StalePurgeClaimException(
                    "Refusing purge start for rendition [" + lease.renditionId() + "]: unexpected reference detected."
            );
        }
        ctx.rendition().beginPurge(lease.deletionFenceToken(), ctx.lockedNow());
        MediaHlsVideoRendition saved = renditionPort.save(ctx.rendition());
        long nextVersion = saved.getPersistenceVersion() != null ? saved.getPersistenceVersion() : 0L;
        return toLease(saved, nextVersion);
    }

    /**
     * Fenced DB-only completion {@code PURGING -> PURGED}.
     */
    @Transactional
    public MediaHlsVideoRendition completeFencedPurge(DeletionReservationLease lease) {
        Objects.requireNonNull(lease, "lease cannot be null.");
        LockedLeaseContext ctx = lockAndValidateLease(lease, HlsVideoRenditionStatus.PURGING);
        ctx.rendition().markPurged(lease.deletionFenceToken(), ctx.lockedNow());
        return renditionPort.save(ctx.rendition());
    }

    /**
     * Records a failed or aborted cleanup attempt, transitioning strictly to {@code MISSING_UNVERIFIED}.
     */
    @Transactional
    public MediaHlsVideoRendition abortFailedPurgeAsMissingUnverified(
            DeletionReservationLease lease,
            String failureReason
    ) {
        Objects.requireNonNull(lease, "lease cannot be null.");
        mediaAssetRepositoryPort.findByIdForUpdate(lease.assetId())
                .orElseThrow(() -> new MediaAssetNotFoundException(lease.assetId()));
        MediaHlsVideoRendition rendition = renditionPort.findByIdForUpdate(lease.renditionId())
                .orElseThrow(() -> new StalePurgeClaimException(
                        "Video rendition [" + lease.renditionId() + "] no longer exists."
                ));
        validateLeasePhysicalIdentity(lease, rendition);
        if (rendition.getPersistenceVersion() != null
                && rendition.getPersistenceVersion().longValue() != lease.persistenceVersion()) {
            throw new StalePurgeClaimException(
                    "Stale persistence version for rendition [" + lease.renditionId() + "]."
            );
        }
        Instant lockedNow = clockPort.now();
        try {
            rendition.abortPurgeAsMissingUnverified(lease.deletionFenceToken(), failureReason, lockedNow);
        } catch (IllegalStateException ex) {
            throw new StalePurgeClaimException(ex.getMessage());
        }
        return renditionPort.save(rendition);
    }

    private LockedLeaseContext lockAndValidateLease(
            DeletionReservationLease lease,
            HlsVideoRenditionStatus requiredStatus
    ) {
        mediaAssetRepositoryPort.findByIdForUpdate(lease.assetId())
                .orElseThrow(() -> new MediaAssetNotFoundException(lease.assetId()));
        MediaHlsVideoRendition rendition = renditionPort.findByIdForUpdate(lease.renditionId())
                .orElseThrow(() -> new StalePurgeClaimException(
                        "Video rendition [" + lease.renditionId() + "] no longer exists."
                ));
        validateLeasePhysicalIdentity(lease, rendition);
        if (rendition.getStatus() != requiredStatus) {
            throw new StalePurgeClaimException(
                    "Rendition [" + lease.renditionId() + "] expected status " + requiredStatus
                            + ", actual " + rendition.getStatus() + "."
            );
        }
        if (rendition.getDeletionFenceToken() == null
                || !rendition.getDeletionFenceToken().equals(lease.deletionFenceToken())) {
            throw new StalePurgeClaimException(
                    "Stale deletion fence token for rendition [" + lease.renditionId() + "]."
            );
        }
        if (rendition.getPersistenceVersion() != null
                && rendition.getPersistenceVersion().longValue() != lease.persistenceVersion()) {
            throw new StalePurgeClaimException(
                    "Stale persistence version for rendition [" + lease.renditionId() + "]: expected "
                            + lease.persistenceVersion() + ", actual " + rendition.getPersistenceVersion() + "."
            );
        }
        Instant lockedNow = clockPort.now();
        if (rendition.isDeletionReservationExpiredAt(lockedNow)) {
            throw new StalePurgeClaimException(
                    "Expired deletion reservation claim for rendition [" + lease.renditionId() + "]."
            );
        }
        return new LockedLeaseContext(rendition, lockedNow);
    }

    private static void validateLeasePhysicalIdentity(
            DeletionReservationLease lease,
            MediaHlsVideoRendition rendition
    ) {
        if (!rendition.getId().equals(lease.renditionId())
                || !rendition.getRenditionUuid().equals(lease.renditionUuid())
                || !rendition.getAssetId().equals(lease.assetId())
                || !rendition.getSourceVersionId().equals(lease.sourceVersionId())
                || rendition.getSourceVersionNumber() != lease.sourceVersionNumber()
                || rendition.getVisibilityScope() != lease.visibilityScope()
                || !rendition.getStorageProviderId().equals(lease.storageProviderId())
                || !rendition.getStorageBucketName().equals(lease.storageBucketName())
                || !rendition.getRenditionPrefix().equals(lease.renditionPrefix())) {
            throw new StalePurgeClaimException(
                    "Deletion lease physical identity mismatch for rendition [" + lease.renditionId() + "]."
            );
        }
    }

    private static DeletionReservationLease toLease(MediaHlsVideoRendition saved, long persistedVersion) {
        return new DeletionReservationLease(
                saved.getId(),
                saved.getRenditionUuid(),
                saved.getAssetId(),
                saved.getSourceVersionId(),
                saved.getSourceVersionNumber(),
                saved.getVisibilityScope(),
                saved.getStorageProviderId(),
                saved.getStorageBucketName(),
                saved.getRenditionPrefix(),
                saved.getDeletionFenceToken(),
                persistedVersion,
                saved.getDeletionReservedAt(),
                saved.getDeletionClaimExpiresAt()
        );
    }

    private static String validateReservationTokenForRole(HlsPackageRenditionRefRole role, String token) {
        if (role == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException(
                        "IN_PROGRESS_PUBLICATION requires a non-blank reservationToken."
                );
            }
            return token.trim();
        }
        if (token != null && !token.isBlank()) {
            throw new IllegalArgumentException(
                    "reservationToken is forbidden for role " + role + "."
            );
        }
        return null;
    }

    private static void validatePackageStatusAllowsAttachRole(
            UUID packageId,
            KnownTrackPackageStatus status,
            HlsPackageRenditionRefRole role
    ) {
        boolean allowed = switch (status) {
            case READY -> role == HlsPackageRenditionRefRole.ACTIVE_PACKAGE;
            case PROCESSING -> role == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION;
            case SUPERSEDED -> role == HlsPackageRenditionRefRole.ROLLBACK_RETAINED;
            case FAILED, ABANDONED, PURGING, PURGED -> false;
        };
        if (!allowed) {
            throw new IllegalStateException(
                    "Cannot attach role " + role + " to package [" + packageId + "] in lifecycle status " + status + "."
            );
        }
    }

    private static void validateAllowedRoleTransition(
            UUID packageId,
            KnownTrackPackageStatus status,
            HlsPackageRenditionRefRole from,
            HlsPackageRenditionRefRole to
    ) {
        boolean allowed = (from == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                && to == HlsPackageRenditionRefRole.ACTIVE_PACKAGE
                && status == KnownTrackPackageStatus.READY)
                || (from == HlsPackageRenditionRefRole.ACTIVE_PACKAGE
                && to == HlsPackageRenditionRefRole.ROLLBACK_RETAINED
                && status == KnownTrackPackageStatus.SUPERSEDED)
                || (from == HlsPackageRenditionRefRole.ROLLBACK_RETAINED
                && to == HlsPackageRenditionRefRole.ACTIVE_PACKAGE
                && status == KnownTrackPackageStatus.READY);
        if (!allowed) {
            throw new IllegalStateException(
                    "Disallowed reference role transition " + from + " -> " + to
                            + " for package [" + packageId + "] in status " + status + "."
            );
        }
    }

    private record LockedLeaseContext(MediaHlsVideoRendition rendition, Instant lockedNow) {
    }

    public static HlsRenditionVisibilityScope toVisibilityScope(HlsStorageDestination destination) {
        Objects.requireNonNull(destination, "destination cannot be null.");
        return switch (destination) {
            case PUBLIC_HLS -> HlsRenditionVisibilityScope.PUBLIC_DELIVERY;
            case PRIVATE_HLS -> HlsRenditionVisibilityScope.PRIVATE_DELIVERY;
        };
    }
}
