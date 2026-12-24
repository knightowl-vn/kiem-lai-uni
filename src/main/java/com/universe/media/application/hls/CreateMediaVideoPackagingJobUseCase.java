package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Enqueues a PENDING HLS packaging job for the authoritative current version of an ACTIVE VIDEO asset.
 * Enforces Global Lock Order: MediaAsset (FOR UPDATE) -> MediaVideoPackagingJob.
 */
@Service
public class CreateMediaVideoPackagingJobUseCase {

    private static final Logger log = LoggerFactory.getLogger(CreateMediaVideoPackagingJobUseCase.class);

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final ClockPort clockPort;
    private final HlsEncodingProfile defaultEncodingProfile;
    private final int defaultSegmentDurationSeconds;
    private final String defaultX264Preset;

    @Autowired
    public CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            @Value("${media.hls.packaging.profile:compat-h264-v1}") String defaultEncodingProfile,
            @Value("${media.hls.packaging.segment-duration-seconds:6}") int defaultSegmentDurationSeconds,
            @Value("${media.hls.packaging.x264-preset:veryfast}") String defaultX264Preset
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null."),
                clockPort,
                true,
                HlsEncodingProfile.parseRequired(defaultEncodingProfile),
                defaultSegmentDurationSeconds,
                HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset)
        );
    }

    public CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null."),
                clockPort,
                true,
                HlsEncodingProfile.COMPAT_H264_V1,
                ClaimMediaVideoPackagingJobUseCase.DEFAULT_SEGMENT_DURATION_SECONDS,
                "veryfast"
        );
    }

    public CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null."),
                clockPort,
                true,
                defaultEncodingProfile,
                defaultSegmentDurationSeconds,
                "veryfast"
        );
    }

    public CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds,
            String defaultX264Preset
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null."),
                clockPort,
                true,
                defaultEncodingProfile,
                defaultSegmentDurationSeconds,
                defaultX264Preset
        );
    }

    public CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            ClockPort clockPort
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                null,
                clockPort,
                false,
                HlsEncodingProfile.COMPAT_H264_V1,
                ClaimMediaVideoPackagingJobUseCase.DEFAULT_SEGMENT_DURATION_SECONDS,
                "veryfast"
        );
    }

    private CreateMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            boolean strictPackageWiring,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds,
            String defaultX264Preset
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null.");
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(mediaAssetVersionRepositoryPort, "MediaAssetVersionRepositoryPort cannot be null.");
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null.");
        this.hlsPackageRepositoryPort = strictPackageWiring
                ? Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null.")
                : hlsPackageRepositoryPort;
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.defaultEncodingProfile = Objects.requireNonNull(defaultEncodingProfile, "defaultEncodingProfile cannot be null.");
        ClaimMediaVideoPackagingJobUseCase.validateSegmentDurationSeconds(defaultSegmentDurationSeconds);
        this.defaultSegmentDurationSeconds = defaultSegmentDurationSeconds;
        this.defaultX264Preset = HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset);
    }

    @Transactional
    public MediaVideoPackagingJob execute(UUID assetId, int maxAttempts) {
        return execute(assetId, MediaVideoPackagingMode.LEGACY, maxAttempts);
    }

    @Transactional
    public MediaVideoPackagingJob execute(UUID assetId, MediaVideoPackagingMode packagingMode) {
        return execute(assetId, packagingMode, MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS);
    }

    @Transactional
    public MediaVideoPackagingJob execute(UUID assetId, MediaVideoPackagingMode packagingMode, int maxAttempts) {
        return executeWithOptionalPreallocatedJobId(null, assetId, packagingMode, null, null, maxAttempts);
    }

    @Transactional
    public MediaVideoPackagingJob execute(
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            String canonicalRequestedRenditions,
            int maxAttempts
    ) {
        return executeWithOptionalPreallocatedJobId(
                null, assetId, packagingMode, canonicalRequestedRenditions, null, maxAttempts
        );
    }

    @Transactional
    public MediaVideoPackagingJob execute(
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            String canonicalRequestedRenditions,
            HlsEncodingProfile requestedProfile,
            int maxAttempts
    ) {
        return executeWithOptionalPreallocatedJobId(
                null, assetId, packagingMode, canonicalRequestedRenditions, requestedProfile, maxAttempts
        );
    }

    /**
     * Durable preallocated-job-ID creation and terminal-job reconciliation (CP04-B B4).
     *
     * <p>Reconciles authoritatively by {@code preallocatedJobId} primary key across BOTH active
     * ({@code PENDING}/{@code LEASED}) and terminal ({@code SUCCEEDED}/{@code FAILED}/{@code CANCELLED})
     * job states, failing closed if the preexisting job row belongs to a different asset, source
     * version, packaging mode, or requested rendition selection.
     */
    @Transactional
    public MediaVideoPackagingJob executeWithPreallocatedJobId(
            UUID preallocatedJobId,
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            int maxAttempts
    ) {
        return executeWithPreallocatedJobId(preallocatedJobId, assetId, packagingMode, null, maxAttempts);
    }

    @Transactional
    public MediaVideoPackagingJob executeWithPreallocatedJobId(
            UUID preallocatedJobId,
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            String canonicalRequestedRenditions,
            int maxAttempts
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return executeWithOptionalPreallocatedJobId(
                preallocatedJobId, assetId, packagingMode, canonicalRequestedRenditions, null, maxAttempts
        );
    }

    @Transactional
    public MediaVideoPackagingJob executeWithPreallocatedJobId(
            UUID preallocatedJobId,
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            String canonicalRequestedRenditions,
            HlsEncodingProfile requestedProfile,
            int maxAttempts
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return executeWithOptionalPreallocatedJobId(
                preallocatedJobId, assetId, packagingMode, canonicalRequestedRenditions, requestedProfile, maxAttempts
        );
    }

    private MediaVideoPackagingJob executeWithOptionalPreallocatedJobId(
            UUID preallocatedJobId,
            UUID assetId,
            MediaVideoPackagingMode packagingMode,
            String canonicalRequestedRenditions,
            HlsEncodingProfile requestedProfile,
            int maxAttempts
    ) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
        }
        HlsRequestedRenditions validatedRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(canonicalRequestedRenditions);
        String effectiveRequestedRenditions = validatedRenditions != null ? validatedRenditions.toCanonicalCsv() : null;
        HlsEncodingProfile effectiveProfile = requestedProfile != null ? requestedProfile : defaultEncodingProfile;
        int effectiveSegmentDuration = effectiveProfile.effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
        String effectiveX264Preset = effectiveProfile.resolveX264Preset(defaultX264Preset);

        // STEP 1: MediaAsset lock FIRST
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        if (asset.getStatus() != MediaAssetStatus.ACTIVE) {
            throw new IllegalStateException("Cannot create HLS packaging job for non-ACTIVE asset [" + assetId + "]: " + asset.getStatus());
        }
        if (asset.getMediaType() != MediaType.VIDEO) {
            throw new IllegalArgumentException("HLS packaging is supported only for VIDEO assets, found: " + asset.getMediaType());
        }

        int currentVersionNumber = asset.getCurrentVersionNumber();
        MediaAssetVersion currentVersion = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(assetId, currentVersionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(assetId, currentVersionNumber));

        // STEP 2A (B4): If a durable preallocatedJobId was supplied, reconcile authoritatively by PK FIRST
        // (covers active AND terminal SUCCEEDED/FAILED/CANCELLED jobs without relying on uq_hls_job_one_active).
        if (preallocatedJobId != null) {
            Optional<MediaVideoPackagingJob> existingById =
                    packagingJobRepositoryPort.findByIdForUpdate(preallocatedJobId);
            if (existingById.isPresent()) {
                MediaVideoPackagingJob existing = existingById.get();
                if (!assetId.equals(existing.getAssetId())
                        || !currentVersion.getId().equals(existing.getSourceVersionId())) {
                    throw new IllegalStateException(
                            "Preallocated packaging job [" + preallocatedJobId + "] already exists for a different asset or source version "
                                    + "(assetId=" + existing.getAssetId() + ", sourceVersionId=" + existing.getSourceVersionId() + ")."
                    );
                }
                if (existing.getPackagingMode() != packagingMode) {
                    throw new MediaPackagingModeConflictException(
                            assetId,
                            currentVersion.getId(),
                            packagingMode.name(),
                            existing.getPackagingMode().name(),
                            existing.getId(),
                            "Preallocated packaging job [" + preallocatedJobId + "] already exists with conflicting packaging mode "
                                    + existing.getPackagingMode() + " (requested=" + packagingMode + ")."
                    );
                }
                if (!Objects.equals(existing.getRequestedRenditions(), effectiveRequestedRenditions)) {
                    throw new IllegalStateException(
                            "Preallocated packaging job [" + preallocatedJobId + "] already exists with conflicting requestedRenditions "
                                    + existing.getRequestedRenditions() + " (requested=" + effectiveRequestedRenditions + ")."
                    );
                }
                // Preserve safe idempotent replay by durable preallocatedJobId when global configuration
                // changed after original submission (requestedProfile == null), while still failing closed
                // if the caller explicitly requests a conflicting encodingProfile.
                if (requestedProfile != null && existing.effectiveEncodingProfile() != requestedProfile) {
                    throw new IllegalStateException(
                            "Preallocated packaging job [" + preallocatedJobId + "] already exists with conflicting encodingProfile "
                                    + existing.effectiveEncodingProfile().id() + " (requested=" + requestedProfile.id() + ")."
                    );
                }
                return existing;
            }
        }

        // STEP 2B: Re-use existing active job idempotently ONLY when its persisted packagingMode
        // AND requestedRenditions match. Fail closed on conflicting active job parameters.
        Optional<MediaVideoPackagingJob> existingActive =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(currentVersion.getId());
        if (existingActive.isPresent()) {
            MediaVideoPackagingJob active = existingActive.get();
            if (active.getPackagingMode() != packagingMode) {
                throw new MediaPackagingModeConflictException(
                        assetId,
                        currentVersion.getId(),
                        packagingMode.name(),
                        active.getPackagingMode().name(),
                        active.getId(),
                        "Cannot enqueue " + packagingMode + " HLS packaging job for asset [" + assetId
                                + "] v" + currentVersionNumber + ": active " + active.getPackagingMode()
                                + " job [" + active.getId() + "] (" + active.getStatus() + ") already exists."
                );
            }
            if (!Objects.equals(active.getRequestedRenditions(), effectiveRequestedRenditions)) {
                throw new MediaPackagingModeConflictException(
                        assetId,
                        currentVersion.getId(),
                        packagingMode.name(),
                        active.getPackagingMode().name(),
                        active.getId(),
                        "Cannot enqueue " + packagingMode + " HLS packaging job for asset [" + assetId
                                + "] v" + currentVersionNumber + " with requestedRenditions=" + effectiveRequestedRenditions
                                + ": active job [" + active.getId() + "] already running with requestedRenditions="
                                + active.getRequestedRenditions() + "."
                );
            }
            if (active.effectiveEncodingProfile() != effectiveProfile) {
                throw new MediaPackagingModeConflictException(
                        assetId,
                        currentVersion.getId(),
                        packagingMode.name(),
                        active.getPackagingMode().name(),
                        active.getId(),
                        "Cannot enqueue " + packagingMode + " HLS packaging job for asset [" + assetId
                                + "] v" + currentVersionNumber + " with encodingProfile=" + effectiveProfile.id()
                                + ": active job [" + active.getId() + "] already running with encodingProfile="
                                + active.effectiveEncodingProfile().id() + "."
                );
            }
            if (active.getEffectiveSegmentDurationSeconds() != null
                    && !active.getEffectiveSegmentDurationSeconds().equals(effectiveSegmentDuration)) {
                throw new MediaPackagingModeConflictException(
                        assetId,
                        currentVersion.getId(),
                        packagingMode.name(),
                        active.getPackagingMode().name(),
                        active.getId(),
                        "Cannot enqueue " + packagingMode + " HLS packaging job for asset [" + assetId
                                + "] v" + currentVersionNumber + " with effectiveSegmentDurationSeconds=" + effectiveSegmentDuration
                                + ": active job [" + active.getId() + "] already running with effectiveSegmentDurationSeconds="
                                + active.getEffectiveSegmentDurationSeconds() + "."
                );
            }
            if (active.getEffectiveX264Preset() != null
                    && !active.getEffectiveX264Preset().equals(effectiveX264Preset)) {
                throw new MediaPackagingModeConflictException(
                        assetId,
                        currentVersion.getId(),
                        packagingMode.name(),
                        active.getPackagingMode().name(),
                        active.getId(),
                        "Cannot enqueue " + packagingMode + " HLS packaging job for asset [" + assetId
                                + "] v" + currentVersionNumber + " with effectiveX264Preset=" + effectiveX264Preset
                                + ": active job [" + active.getId() + "] already running with effectiveX264Preset="
                                + active.getEffectiveX264Preset() + "."
                );
            }
            return active;
        }

        Instant now = clockPort.now();
        UUID effectiveJobId = preallocatedJobId != null ? preallocatedJobId : UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                effectiveJobId,
                assetId,
                currentVersion.getId(),
                currentVersionNumber,
                packagingMode,
                effectiveRequestedRenditions,
                effectiveProfile,
                effectiveSegmentDuration,
                effectiveX264Preset,
                maxAttempts,
                now
        );

        return packagingJobRepositoryPort.save(job);
    }

    @Transactional
    public MediaVideoPackagingJob execute(UUID assetId) {
        return execute(assetId, MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS);
    }

    /**
     * Version-fenced automatic enqueue entry point for post-commit Media VIDEO upload and
     * source-version replacement events. Never overwrites newer authoritative versions and skips
     * when READY packages or terminal jobs already exist for the target source version.
     */
    @Transactional
    public AutoPackagingEnqueueResult executeIfEligibleForVersion(
            UUID assetId,
            int expectedVersionNumber,
            int maxAttempts
    ) {
        return executeIfEligibleForVersion(assetId, expectedVersionNumber, null, maxAttempts);
    }

    /**
     * Version-fenced automatic enqueue entry point validating both authoritative version number
     * and optional version UUID before creating at most one PENDING packaging job.
     */
    @Transactional
    public AutoPackagingEnqueueResult executeIfEligibleForVersion(
            UUID assetId,
            int expectedVersionNumber,
            UUID expectedVersionId,
            int maxAttempts
    ) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        if (expectedVersionNumber < 1) {
            throw new IllegalArgumentException("expectedVersionNumber must be >= 1: " + expectedVersionNumber);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
        }
        return executeAutoEnqueue(assetId, expectedVersionNumber, expectedVersionId, maxAttempts);
    }

    /**
     * Authoritative-current-version automatic enqueue entry point for restore events when
     * explicitly enabled. Applies the exact same READY, active-job, and terminal-job guards.
     */
    @Transactional
    public AutoPackagingEnqueueResult executeIfEligibleForCurrentVersion(
            UUID assetId,
            int maxAttempts
    ) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
        }
        return executeAutoEnqueue(assetId, null, null, maxAttempts);
    }

    private AutoPackagingEnqueueResult executeAutoEnqueue(
            UUID assetId,
            Integer expectedVersionNumber,
            UUID expectedVersionId,
            int maxAttempts
    ) {
        if (hlsPackageRepositoryPort == null) {
            throw new IllegalStateException(
                    "Cannot evaluate automatic HLS packaging eligibility for asset [" + assetId
                            + "]: required MediaVideoHlsPackageRepositoryPort is unavailable (fail-closed)."
            );
        }

        // STEP 1: Acquire MediaAsset FOR UPDATE FIRST (Global Lock Order)
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findByIdForUpdate(assetId);
        if (assetOpt.isEmpty()) {
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_INELIGIBLE_ASSET);
        }

        MediaAsset asset = assetOpt.get();
        if (asset.getStatus() != MediaAssetStatus.ACTIVE || asset.getMediaType() != MediaType.VIDEO) {
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_INELIGIBLE_ASSET);
        }

        int currentVersionNumber = asset.getCurrentVersionNumber();
        if (expectedVersionNumber != null && currentVersionNumber != expectedVersionNumber) {
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_STALE_VERSION);
        }

        MediaAssetVersion currentVersion = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(assetId, currentVersionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(assetId, currentVersionNumber));

        if (expectedVersionId != null && !expectedVersionId.equals(currentVersion.getId())) {
            log.warn("Expected MediaAssetVersion UUID mismatch during HLS auto-enqueue: assetId={}, versionNumber={}, expectedVersionId={}, actualVersionId={}",
                    assetId, currentVersionNumber, expectedVersionId, currentVersion.getId());
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_STALE_VERSION);
        }

        // STEP 2: Deduplicate against READY package first (unique on source_version_id + active_ready_flag)
        if (hlsPackageRepositoryPort.findReadyBySourceVersionId(currentVersion.getId()).isPresent()) {
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_READY);
        }

        // STEP 3: Reuse active LEGACY PENDING/LEASED job idempotently; fail closed on opposite-mode conflict
        Optional<MediaVideoPackagingJob> existingActive =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(currentVersion.getId());
        if (existingActive.isPresent()) {
            MediaVideoPackagingJob active = existingActive.get();
            if (active.getPackagingMode() != MediaVideoPackagingMode.LEGACY) {
                log.warn("Skipping LEGACY HLS auto-enqueue due to active {} packaging job [{}] on assetId={}, sourceVersionId={}.",
                        active.getPackagingMode(), active.getId(), assetId, currentVersion.getId());
                return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_MODE_CONFLICT);
            }
            return AutoPackagingEnqueueResult.reusedActive(active);
        }

        // STEP 4: Conservative mode-scoped terminal-job guard (LEGACY SUCCEEDED / FAILED / CANCELLED only)
        Optional<MediaVideoPackagingJobStatus> terminalStatus =
                packagingJobRepositoryPort.findHighestPriorityTerminalStatusBySourceVersionIdAndPackagingMode(
                        currentVersion.getId(),
                        MediaVideoPackagingMode.LEGACY
                );
        if (terminalStatus.isPresent()) {
            if (terminalStatus.get() == MediaVideoPackagingJobStatus.SUCCEEDED) {
                log.warn("Inconsistent LEGACY HLS state detected during auto-enqueue: SUCCEEDED LEGACY job exists without READY legacy package for assetId={}, sourceVersionId={}, versionNumber={}. Skipping automatic enqueue for reconciliation.",
                        assetId, currentVersion.getId(), currentVersionNumber);
            }
            return AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_TERMINAL_JOB);
        }

        Instant now = clockPort.now();
        int autoSegDur = defaultEncodingProfile.effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
        String autoPreset = defaultEncodingProfile.resolveX264Preset(defaultX264Preset);
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(),
                assetId,
                currentVersion.getId(),
                currentVersionNumber,
                MediaVideoPackagingMode.LEGACY,
                null,
                defaultEncodingProfile,
                autoSegDur,
                autoPreset,
                maxAttempts,
                now
        );

        MediaVideoPackagingJob saved = packagingJobRepositoryPort.save(job);
        return AutoPackagingEnqueueResult.created(saved);
    }
}
