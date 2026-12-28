package com.universe.media.application.hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.StorageKey;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/**
 * Authoritative producer of {@link RemoteVerificationReceipt} bound to a specific immutable
 * {@link MediaHlsVideoRendition} generation (MS08-VIDEO-OPTIMIZATION04B).
 *
 * <p><strong>Verification &amp; Trust Contract:</strong>
 * <ul>
 *     <li>Requires full hydrated {@link HlsRenditionObjectInventory} ({@code objects_manifest_json})
 *     — lightweight projections without authoritative inventory fail closed immediately.</li>
 *     <li>Performs bounded paginated {@code ListObjectsV2} exact-key/exact-size inspection plus
 *     streamed {@code GET} SHA-256 verification of {@code playlist.m3u8} and {@code init*.mp4}
 *     (never treating S3/R2 ETag as SHA-256 and avoiding full video segment downloads by default).</li>
 *     <li>Enforces bounded request count, pagination, concurrency ({@link Semaphore}), timeout,
 *     retry policy, and explicit receipt TTL ({@link #DEFAULT_RECEIPT_TTL}).</li>
 *     <li><strong>Operational Limitation:</strong> A successful receipt proves remote object state
 *     at {@code verifiedAt}; an external bucket lifecycle rule or operator can still delete objects
 *     afterwards. Actual R2 lifecycle safety remains a separate operational acceptance gate.</li>
 * </ul>
 */
@Service
public class HlsRenditionRemoteVerificationService {

    public static final Duration DEFAULT_RECEIPT_TTL = Duration.ofMinutes(15);
    public static final Duration RECEIPT_REFRESH_SAFETY_MARGIN = Duration.ofMinutes(2);
    public static final Duration DEFAULT_INSPECTION_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_LIST_PAGES = 50;
    public static final int DEFAULT_MAX_KEYS = 5_000;
    public static final int DEFAULT_MAX_CONCURRENT_VERIFICATIONS = 2;
    public static final int DEFAULT_MAX_TRANSIENT_RETRIES = 2;

    public enum ReceiptProductionStatus {
        VERIFIED_RECEIPT_ISSUED,
        INVENTORY_NOT_HYDRATED,
        STORAGE_UNAVAILABLE,
        MISSING_REMOTE_OBJECTS,
        CONTENT_OR_INVENTORY_MISMATCH,
        INSPECTION_FAILED
    }

    public record ReceiptProductionResult(
            ReceiptProductionStatus status,
            RemoteVerificationReceipt receipt,
            List<String> missingRelativePaths,
            List<String> unexpectedKeys,
            List<String> sizeMismatchedRelativePaths,
            int listRequestCount,
            int getRequestCount,
            String detail
    ) {
        public boolean isVerified() {
            return status == ReceiptProductionStatus.VERIFIED_RECEIPT_ISSUED && receipt != null;
        }
    }

    private final HlsDualDestinationStoragePort storagePort;
    private final ClockPort clockPort;
    private final Duration receiptTtl;
    private final Duration inspectionTimeout;
    private final int maxListPages;
    private final int maxKeys;
    private final int maxTransientRetries;
    private final Semaphore concurrencyLimiter;

    @Autowired
    public HlsRenditionRemoteVerificationService(
            ObjectProvider<HlsDualDestinationStoragePort> storagePortProvider,
            ClockPort clockPort
    ) {
        this(
                storagePortProvider != null ? storagePortProvider.getIfAvailable() : null,
                clockPort,
                DEFAULT_RECEIPT_TTL,
                DEFAULT_INSPECTION_TIMEOUT,
                DEFAULT_MAX_LIST_PAGES,
                DEFAULT_MAX_KEYS,
                DEFAULT_MAX_CONCURRENT_VERIFICATIONS,
                DEFAULT_MAX_TRANSIENT_RETRIES
        );
    }

    public HlsRenditionRemoteVerificationService(
            HlsDualDestinationStoragePort storagePort,
            ClockPort clockPort
    ) {
        this(
                storagePort,
                clockPort,
                DEFAULT_RECEIPT_TTL,
                DEFAULT_INSPECTION_TIMEOUT,
                DEFAULT_MAX_LIST_PAGES,
                DEFAULT_MAX_KEYS,
                DEFAULT_MAX_CONCURRENT_VERIFICATIONS,
                DEFAULT_MAX_TRANSIENT_RETRIES
        );
    }

    public HlsRenditionRemoteVerificationService(
            HlsDualDestinationStoragePort storagePort,
            ClockPort clockPort,
            Duration receiptTtl,
            Duration inspectionTimeout,
            int maxListPages,
            int maxKeys,
            int maxConcurrentVerifications,
            int maxTransientRetries
    ) {
        this.storagePort = storagePort;
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        if (receiptTtl == null || receiptTtl.isNegative() || receiptTtl.isZero()) {
            throw new IllegalArgumentException("receiptTtl must be strictly positive.");
        }
        if (inspectionTimeout == null || inspectionTimeout.isNegative() || inspectionTimeout.isZero()) {
            throw new IllegalArgumentException("inspectionTimeout must be strictly positive.");
        }
        if (maxListPages < 1 || maxKeys < 3 || maxConcurrentVerifications < 1 || maxTransientRetries < 0) {
            throw new IllegalArgumentException("Invalid bounded verification configuration.");
        }
        this.receiptTtl = receiptTtl;
        this.inspectionTimeout = inspectionTimeout;
        this.maxListPages = maxListPages;
        this.maxKeys = maxKeys;
        this.maxTransientRetries = maxTransientRetries;
        this.concurrencyLimiter = new Semaphore(maxConcurrentVerifications, true);
    }

    public ReceiptProductionResult produceReceipt(
            MediaHlsVideoRendition hydratedRendition,
            boolean verifyAllSegmentsViaGet,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(hydratedRendition, "hydratedRendition cannot be null.");
        Optional<HlsRenditionObjectInventory> inventoryOpt = hydratedRendition.parsedAuthoritativeInventory();
        if (inventoryOpt.isEmpty()) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.INVENTORY_NOT_HYDRATED,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    0,
                    "Full objects_manifest_json inventory must be hydrated before producing a remote verification receipt."
            );
        }
        if (storagePort == null) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.STORAGE_UNAVAILABLE,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    0,
                    "Dual-destination HLS storage port is not enabled or available."
            );
        }

        HlsRenditionObjectInventory inventory = inventoryOpt.get();
        HlsStorageDestination destination = toDestination(hydratedRendition.getVisibilityScope());
        HlsRemoteRenditionInspectionCommand cmd = new HlsRemoteRenditionInspectionCommand(
                destination,
                hydratedRendition.getStorageBucketName(),
                hydratedRendition.getRenditionPrefix(),
                hydratedRendition.getPlaylistKey(),
                hydratedRendition.getInitSegmentKey(),
                inventory,
                verifyAllSegmentsViaGet,
                maxListPages,
                maxKeys,
                inspectionTimeout,
                abortCheck != null ? abortCheck : () -> false
        );

        boolean acquired = false;
        try {
            concurrencyLimiter.acquire();
            acquired = true;
            HlsRemoteRenditionInspection inspection = executeWithBoundedRetry(cmd);
            return translateInspection(hydratedRendition, inventory, inspection);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.INSPECTION_FAILED,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    0,
                    "Interrupted while waiting for remote verification concurrency permit."
            );
        } catch (HlsStorageAuthorizationException authEx) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.STORAGE_UNAVAILABLE,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    0,
                    "R2_AUTHORIZATION_FAILED: " + authEx.getMessage()
            );
        } catch (RuntimeException ex) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.INSPECTION_FAILED,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    0,
                    "Remote rendition verification failed: " + ex.getMessage()
            );
        } finally {
            if (acquired) {
                concurrencyLimiter.release();
            }
        }
    }

    /**
     * Bounded single-object verification for package entry manifests (e.g., {@code master.m3u8}
     * on legacy or rollback-retained packages) without listing or downloading full segments.
     */
    public RemoteObjectDigestResult inspectEntryManifestObject(
            HlsStorageDestination destination,
            String bucketName,
            StorageKey entryManifestKey,
            ContentHash expectedSha256
    ) {
        if (storagePort == null) {
            return new RemoteObjectDigestResult(false, 0L, null, 0, "Storage port unavailable.");
        }
        return storagePort.inspectRemoteObjectDigest(destination, bucketName, entryManifestKey, expectedSha256);
    }

    /**
     * Revalidates that an already-issued receipt still matches the current locked rendition
     * generation and remains inside its validity window at activation time.
     */
    public boolean isReceiptStillValidForLockedRendition(
            MediaHlsVideoRendition lockedRendition,
            RemoteVerificationReceipt receipt,
            Instant lockedNow
    ) {
        if (!matchesLockedRenditionIgnoringExpiry(lockedRendition, receipt)) {
            return false;
        }
        return !receipt.verifiedAt().isAfter(lockedNow) && lockedNow.isBefore(receipt.validUntil());
    }

    /**
     * Returns {@code true} strictly when a receipt matches the locked rendition's exact identity,
     * persistence version, inventory digest, init digest, object count, total bytes, and integrity
     * flags, and failed ONLY because its validity TTL expired prior to activation.
     */
    public boolean isReceiptExpiredOnlyForLockedRendition(
            MediaHlsVideoRendition lockedRendition,
            RemoteVerificationReceipt receipt,
            Instant lockedNow
    ) {
        if (lockedNow == null || !matchesLockedRenditionIgnoringExpiry(lockedRendition, receipt)) {
            return false;
        }
        return !receipt.verifiedAt().isAfter(lockedNow) && !lockedNow.isBefore(receipt.validUntil());
    }

    /**
     * Returns {@code true} when a receipt should be refreshed strictly outside DB transactions
     * before entering evaluation or atomic publication.
     */
    public boolean needsRefreshBeforeUse(
            MediaHlsVideoRendition rendition,
            RemoteVerificationReceipt receipt,
            Instant now,
            Duration safetyMargin
    ) {
        if (now == null || !matchesLockedRenditionIgnoringExpiry(rendition, receipt)) {
            return true;
        }
        if (receipt.verifiedAt().isAfter(now)) {
            return true;
        }
        Duration margin = (safetyMargin != null && !safetyMargin.isNegative()) ? safetyMargin : Duration.ZERO;
        return !now.plus(margin).isBefore(receipt.validUntil());
    }

    private static boolean matchesLockedRenditionIgnoringExpiry(
            MediaHlsVideoRendition lockedRendition,
            RemoteVerificationReceipt receipt
    ) {
        if (lockedRendition == null || receipt == null) {
            return false;
        }
        long currentVersion = lockedRendition.getPersistenceVersion() != null
                ? lockedRendition.getPersistenceVersion()
                : 0L;
        if (!receipt.renditionId().equals(lockedRendition.getId())
                || receipt.expectedPersistenceVersion() != currentVersion
                || !receipt.storageProviderId().equals(lockedRendition.getStorageProviderId())
                || !receipt.storageBucketName().equals(lockedRendition.getStorageBucketName())
                || !receipt.verifiedPrefix().equals(lockedRendition.getRenditionPrefix())) {
            return false;
        }
        if (!receipt.playlistVerifiedPresent()
                || !receipt.allSegmentsVerifiedPresent()
                || !receipt.immutableIntegrityVerified()) {
            return false;
        }
        return lockedRendition.getInventoryDigestSha256() != null
                && receipt.verifiedInventoryDigestSha256().equals(lockedRendition.getInventoryDigestSha256())
                && lockedRendition.getInitSegmentSha256() != null
                && receipt.verifiedInitSegmentSha256().equals(lockedRendition.getInitSegmentSha256())
                && lockedRendition.getObjectCount() != null
                && receipt.verifiedObjectCount() == lockedRendition.getObjectCount()
                && lockedRendition.getTotalSizeBytes() != null
                && receipt.verifiedTotalBytes() == lockedRendition.getTotalSizeBytes();
    }

    private HlsRemoteRenditionInspection executeWithBoundedRetry(HlsRemoteRenditionInspectionCommand cmd) {
        RuntimeException lastEx = null;
        for (int attempt = 0; attempt <= maxTransientRetries; attempt++) {
            try {
                HlsRemoteRenditionInspection inspection = storagePort.inspectRemoteRendition(cmd);
                if (inspection.status() != RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT
                        || attempt >= maxTransientRetries) {
                    return inspection;
                }
            } catch (HlsStorageAuthorizationException authEx) {
                throw authEx;
            } catch (RuntimeException ex) {
                lastEx = ex;
                if (attempt >= maxTransientRetries) {
                    throw ex;
                }
            }
        }
        if (lastEx != null) {
            throw lastEx;
        }
        throw new IllegalStateException("Remote inspection retry loop terminated unexpectedly.");
    }

    private ReceiptProductionResult translateInspection(
            MediaHlsVideoRendition rendition,
            HlsRenditionObjectInventory inventory,
            HlsRemoteRenditionInspection inspection
    ) {
        if (inspection.status() == RemoteInspectionStatus.MISSING_OBJECTS
                || !inspection.playlistVerifiedPresent()
                || !inspection.allSegmentsVerifiedPresent()
                || !inspection.missingRelativePaths().isEmpty()) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.MISSING_REMOTE_OBJECTS,
                    null,
                    inspection.missingRelativePaths(),
                    inspection.unexpectedKeys(),
                    inspection.sizeMismatchedRelativePaths(),
                    inspection.listRequestCount(),
                    inspection.getRequestCount(),
                    inspection.diagnosticDetail() != null
                            ? inspection.diagnosticDetail()
                            : "One or more expected immutable rendition objects are missing in remote storage."
            );
        }

        if (inspection.status() != RemoteInspectionStatus.COMPLETE_MATCH) {
            ReceiptProductionStatus mapped = inspection.status() == RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT
                    ? ReceiptProductionStatus.INSPECTION_FAILED
                    : ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH;
            return new ReceiptProductionResult(
                    mapped,
                    null,
                    inspection.missingRelativePaths(),
                    inspection.unexpectedKeys(),
                    inspection.sizeMismatchedRelativePaths(),
                    inspection.listRequestCount(),
                    inspection.getRequestCount(),
                    inspection.diagnosticDetail() != null
                            ? inspection.diagnosticDetail()
                            : "Remote rendition inspection failed with status " + inspection.status()
            );
        }

        if (inspection.observedPlaylistSha256() == null
                || inspection.observedInitSegmentSha256() == null
                || !inspection.observedPlaylistSha256().equals(inventory.playlistSha256())
                || !inspection.observedInitSegmentSha256().equals(rendition.getInitSegmentSha256())
                || inspection.observedObjectCount() != inventory.objectCount()
                || inspection.observedTotalBytes() != inventory.totalSizeBytes()) {
            return new ReceiptProductionResult(
                    ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH,
                    null,
                    inspection.missingRelativePaths(),
                    inspection.unexpectedKeys(),
                    inspection.sizeMismatchedRelativePaths(),
                    inspection.listRequestCount(),
                    inspection.getRequestCount(),
                    "Remote playlist/init digest, object count, or total bytes diverged from authoritative rendition inventory."
            );
        }

        Instant verifiedAt = clockPort.now();
        Instant validUntil = verifiedAt.plus(receiptTtl);
        long persistenceVersion = rendition.getPersistenceVersion() != null ? rendition.getPersistenceVersion() : 0L;

        RemoteVerificationReceipt receipt = new RemoteVerificationReceipt(
                rendition.getId(),
                persistenceVersion,
                rendition.getStorageProviderId(),
                rendition.getStorageBucketName(),
                rendition.getRenditionPrefix(),
                inventory.canonicalInventoryDigest(),
                inspection.observedPlaylistSha256(),
                inspection.observedInitSegmentSha256(),
                inspection.observedObjectCount(),
                inspection.observedTotalBytes(),
                true,
                true,
                inspection.immutableContentIntegrityVerified(),
                verifiedAt,
                validUntil
        );

        return new ReceiptProductionResult(
                ReceiptProductionStatus.VERIFIED_RECEIPT_ISSUED,
                receipt,
                List.of(),
                List.of(),
                List.of(),
                inspection.listRequestCount(),
                inspection.getRequestCount(),
                "Verified exact key set, sizes, playlist SHA-256, and init segment SHA-256."
        );
    }

    private static HlsStorageDestination toDestination(HlsRenditionVisibilityScope scope) {
        return switch (scope) {
            case PUBLIC_DELIVERY -> HlsStorageDestination.PUBLIC_HLS;
            case PRIVATE_DELIVERY -> HlsStorageDestination.PRIVATE_HLS;
        };
    }
}
