package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Cancels or supersedes HLS packaging jobs and packages for version replacement, archival, or asset
 * deletion while strictly adhering to the Global Lock Order:
 * MediaAsset (FOR UPDATE) -> MediaVideoPackagingJob (FOR UPDATE, id ASC) -> MediaVideoHlsPackage (FOR UPDATE, id ASC).
 */
@Service
public class CancelOrSupersedeMediaVideoPackagingUseCase {

    public static final Duration SUPERSEDED_RETENTION_GRACE = Duration.ofDays(7);

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final ClockPort clockPort;

    @Autowired
    public CancelOrSupersedeMediaVideoPackagingUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            @Autowired(required = false) MediaHlsVideoRenditionPort renditionPort,
            ClockPort clockPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null.");
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null.");
        this.hlsPackageRepositoryPort = Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null.");
        this.trackPackagePort = trackPackagePort;
        this.renditionPort = renditionPort;
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    public CancelOrSupersedeMediaVideoPackagingUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this(mediaAssetRepositoryPort, packagingJobRepositoryPort, hlsPackageRepositoryPort, trackPackagePort, null, clockPort);
    }

    public CancelOrSupersedeMediaVideoPackagingUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort
    ) {
        this(mediaAssetRepositoryPort, packagingJobRepositoryPort, hlsPackageRepositoryPort, null, null, clockPort);
    }

    /**
     * Standalone transactional entry point that cancels active jobs and abandons/supersedes packages
     * belonging to source versions older than {@code newAuthoritativeVersionNumber}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void cancelAndSupersedeOlderVersions(
            UUID assetId,
            int newAuthoritativeVersionNumber,
            String reason
    ) {
        executeCancelAndSupersedeOlderVersions(assetId, newAuthoritativeVersionNumber, reason);
    }

    /**
     * Joins an already-active Media transaction (holding parent {@code MediaAsset FOR UPDATE}) to cancel
     * and supersede HLS work for versions older than {@code newAuthoritativeVersionNumber} atomically.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelAndSupersedeOlderVersionsInCurrentTransaction(
            UUID assetId,
            int newAuthoritativeVersionNumber,
            String reason
    ) {
        executeCancelAndSupersedeOlderVersions(assetId, newAuthoritativeVersionNumber, reason);
    }

    /**
     * Standalone transactional entry point that cancels all active/failed jobs and marks non-terminal
     * packages ABANDONED/SUPERSEDED upon asset deletion.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void cancelAllForAssetDeletion(UUID assetId, String reason) {
        executeCancelAllForAssetDeletion(assetId, reason);
    }

    /**
     * Joins an already-active Media deletion transaction (holding parent {@code MediaAsset FOR UPDATE})
     * to cancel HLS work and supersede READY packages atomically with soft deletion.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelAllForAssetDeletionInCurrentTransaction(UUID assetId, String reason) {
        executeCancelAllForAssetDeletion(assetId, reason);
    }

    /**
     * Pre-locks T2 {@code media_video_packaging_jobs} for {@code assetId} in {@code id ASC} order
     * strictly AFTER T1 {@code media_assets} lock and BEFORE consumer reference checks (T4/T5/T6),
     * enforcing monotonic Global Lock Order ({@code T1 -> T2 -> T4/T5/T6 -> T7}) without mutating
     * any rows if reference checks subsequently reject the archive or delete operation.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void preLockPackagingJobsForAssetInCurrentTransaction(UUID assetId) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        packagingJobRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
    }

    /**
     * Cancels ONLY the exact packaging job identified by {@code jobId} on {@code assetId} under
     * Global Lock Order ({@code T1 MediaAsset -> T2 Job -> T7 job-owned PROCESSING package}),
     * without affecting any other job or healthy {@code READY} package on the same asset.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean cancelExactPackagingJob(UUID assetId, UUID jobId, String reason) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        Objects.requireNonNull(jobId, "Job ID cannot be null.");

        // STEP 1: MediaAsset lock FIRST
        if (mediaAssetRepositoryPort.findByIdForUpdate(assetId).isEmpty()) {
            return false;
        }
        // STEP 2: Exact Job lock SECOND
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId).orElse(null);
        if (job == null || !assetId.equals(job.getAssetId())) {
            return false;
        }
        if (job.getStatus() != MediaVideoPackagingJobStatus.PENDING
                && job.getStatus() != MediaVideoPackagingJobStatus.LEASED) {
            return false;
        }
        Instant now = clockPort.now();
        String effectiveReason = (reason != null && !reason.isBlank())
                ? reason.trim()
                : "Cancelled exact packaging job [" + jobId + "].";
        job.cancel(effectiveReason, now);
        packagingJobRepositoryPort.save(job);

        // STEP 3: Abandon ONLY this job's legacy PROCESSING package if present; NEVER touch READY or sibling jobs
        if (job.getCurrentPackageId() != null) {
            Instant abandonPurgeAfter = MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(now);
            hlsPackageRepositoryPort.findByIdForUpdate(job.getCurrentPackageId()).ifPresent(pkg -> {
                if (pkg.getStatus() == MediaVideoHlsPackageStatus.PROCESSING) {
                    pkg.markAbandoned(effectiveReason, abandonPurgeAfter, now);
                    hlsPackageRepositoryPort.save(pkg);
                }
            });
        }
        return true;
    }

    /**
     * Joins an already-active Media archival transaction (holding parent {@code MediaAsset FOR UPDATE})
     * to cancel active PENDING/LEASED jobs and abandon in-flight PROCESSING packages while preserving
     * READY and terminal packages intact.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelActivePackagingForArchiveInCurrentTransaction(UUID assetId, String reason) {
        executeCancelActivePackagingForArchive(assetId, reason);
    }

    private void executeCancelAndSupersedeOlderVersions(
            UUID assetId,
            int newAuthoritativeVersionNumber,
            String reason
    ) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        if (newAuthoritativeVersionNumber < 1) {
            throw new IllegalArgumentException("newAuthoritativeVersionNumber must be >= 1.");
        }

        // STEP 1: MediaAsset lock FIRST
        mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        Instant now = clockPort.now();
        Instant purgeAfter = MediaVideoHlsPackage.computeSupersededPurgeAfter(now);
        String effectiveReason = reason != null ? reason : "Superseded by asset version " + newAuthoritativeVersionNumber;

        // STEP 2: Job locks SECOND (id ASC)
        List<MediaVideoPackagingJob> jobs = packagingJobRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoPackagingJob job : jobs) {
            if (job.getSourceVersionNumber() < newAuthoritativeVersionNumber
                    && (job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                    || job.getStatus() == MediaVideoPackagingJobStatus.LEASED)) {
                job.cancel(effectiveReason, now);
                packagingJobRepositoryPort.save(job);
            }
        }

        // STEP 3: Package locks THIRD (id ASC) - legacy V100 packages + Hybrid V101 track packages
        List<MediaVideoHlsPackage> packages = hlsPackageRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoHlsPackage pkg : packages) {
            if (pkg.getSourceVersionNumber() >= newAuthoritativeVersionNumber) {
                continue;
            }
            abandonOrSupersedePackage(pkg, effectiveReason, purgeAfter, purgeAfter, now);
        }

        if (trackPackagePort == null) {
            throw new IllegalStateException(
                    "Cannot cancel/supersede HLS packages for asset [ID: " + assetId
                            + "]: required MediaHlsTrackPackagePort is unavailable (fail-closed)."
            );
        }
        List<TrackPackageRecord> trackPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (TrackPackageRecord trackPkg : trackPackages) {
            if (trackPkg.sourceVersionNumber() >= newAuthoritativeVersionNumber) {
                continue;
            }
            abandonOrSupersedeTrackPackage(trackPkg, effectiveReason, purgeAfter, purgeAfter, now);
        }
    }

    private void executeCancelAllForAssetDeletion(UUID assetId, String reason) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");

        // STEP 1: MediaAsset lock FIRST
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        Instant now = clockPort.now();
        Instant purgeAfter = MediaVideoHlsPackage.computeSupersededPurgeAfter(now);
        String effectiveReason = reason != null ? reason : "Asset [" + asset.getId() + "] deleted/cancelled.";

        // STEP 2: Job locks SECOND (id ASC)
        List<MediaVideoPackagingJob> jobs = packagingJobRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoPackagingJob job : jobs) {
            if (job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                    || job.getStatus() == MediaVideoPackagingJobStatus.LEASED
                    || job.getStatus() == MediaVideoPackagingJobStatus.FAILED) {
                job.cancel(effectiveReason, now);
                packagingJobRepositoryPort.save(job);
            }
        }

        // STEP 3: Package locks THIRD (id ASC) - legacy V100 packages + Hybrid V101 track packages
        List<MediaVideoHlsPackage> packages = hlsPackageRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoHlsPackage pkg : packages) {
            abandonOrSupersedePackage(pkg, effectiveReason, purgeAfter, purgeAfter, now);
        }

        if (trackPackagePort == null) {
            throw new IllegalStateException(
                    "Cannot cancel/supersede HLS packages for asset deletion [ID: " + assetId
                            + "]: required MediaHlsTrackPackagePort is unavailable (fail-closed)."
            );
        }
        List<TrackPackageRecord> trackPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (TrackPackageRecord trackPkg : trackPackages) {
            abandonOrSupersedeTrackPackage(trackPkg, effectiveReason, purgeAfter, purgeAfter, now);
        }
    }

    private void executeCancelActivePackagingForArchive(UUID assetId, String reason) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");

        // STEP 1: MediaAsset lock FIRST
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        Instant now = clockPort.now();
        Instant abandonPurgeAfter = MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(now);
        String effectiveReason = reason != null ? reason : "Asset [" + asset.getId() + "] archived.";

        // STEP 2: Job locks SECOND (id ASC) - cancel only active PENDING/LEASED work
        List<MediaVideoPackagingJob> jobs = packagingJobRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoPackagingJob job : jobs) {
            if (job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                    || job.getStatus() == MediaVideoPackagingJobStatus.LEASED) {
                job.cancel(effectiveReason, now);
                packagingJobRepositoryPort.save(job);
            }
        }

        // STEP 3: Package locks THIRD (id ASC) - abandon PROCESSING only; preserve READY & terminal states
        List<MediaVideoHlsPackage> packages = hlsPackageRepositoryPort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (MediaVideoHlsPackage pkg : packages) {
            if (pkg.getStatus() == MediaVideoHlsPackageStatus.PROCESSING) {
                pkg.markAbandoned(effectiveReason, abandonPurgeAfter, now);
                hlsPackageRepositoryPort.save(pkg);
            }
        }

        if (trackPackagePort == null) {
            throw new IllegalStateException(
                    "Cannot cancel active HLS packages for asset archive [ID: " + assetId
                            + "]: required MediaHlsTrackPackagePort is unavailable (fail-closed)."
            );
        }
        List<TrackPackageRecord> trackPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(assetId);
        for (TrackPackageRecord trackPkg : trackPackages) {
            if ("PROCESSING".equals(trackPkg.status())) {
                trackPackagePort.markAbandonedWithoutRemoteDelete(
                        trackPkg.id(),
                        effectiveReason,
                        now,
                        abandonPurgeAfter
                );
                releaseInProgressRefsForAbandonedTrackPackage(trackPkg.id());
            }
        }
    }

    private void abandonOrSupersedeTrackPackage(
            TrackPackageRecord trackPkg,
            String effectiveReason,
            Instant abandonPurgeAfter,
            Instant supersedePurgeAfter,
            Instant now
    ) {
        if ("PROCESSING".equals(trackPkg.status())) {
            trackPackagePort.markAbandonedWithoutRemoteDelete(
                    trackPkg.id(),
                    effectiveReason,
                    now,
                    abandonPurgeAfter
            );
            releaseInProgressRefsForAbandonedTrackPackage(trackPkg.id());
        } else if ("READY".equals(trackPkg.status())) {
            trackPackagePort.markSupersededWithoutRemoteDelete(
                    trackPkg.id(),
                    now,
                    supersedePurgeAfter
            );
            demoteActiveRefsForSupersededTrackPackage(trackPkg.id());
        }
    }

    private void demoteActiveRefsForSupersededTrackPackage(UUID packageId) {
        if (renditionPort == null || packageId == null) {
            return;
        }
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        boolean hasActiveRefs = refs.stream().anyMatch(r -> r.refRole() == HlsPackageRenditionRefRole.ACTIVE_PACKAGE);
        if (hasActiveRefs) {
            // Preserve healthy rollback references while ensuring SUPERSEDED packages never retain ACTIVE_PACKAGE role.
            renditionPort.updateRefRoleForPackage(packageId, HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null);
        }
    }

    private void releaseInProgressRefsForAbandonedTrackPackage(UUID packageId) {
        if (renditionPort == null || packageId == null) {
            return;
        }
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(packageId);
        if (!refs.isEmpty() && refs.stream().allMatch(r -> r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION)) {
            renditionPort.deleteRefsByPackageId(packageId);
        }
    }

    private void abandonOrSupersedePackage(
            MediaVideoHlsPackage pkg,
            String effectiveReason,
            Instant abandonPurgeAfter,
            Instant supersedePurgeAfter,
            Instant now
    ) {
        if (pkg.getStatus() == MediaVideoHlsPackageStatus.PROCESSING) {
            pkg.markAbandoned(effectiveReason, abandonPurgeAfter, now);
            hlsPackageRepositoryPort.save(pkg);
        } else if (pkg.getStatus() == MediaVideoHlsPackageStatus.READY) {
            pkg.markSuperseded(supersedePurgeAfter, now);
            hlsPackageRepositoryPort.save(pkg);
        }
    }
}
