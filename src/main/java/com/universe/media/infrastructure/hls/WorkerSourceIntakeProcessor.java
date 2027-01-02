package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalVideoAndEmbeddedAudioDTO;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.BindingPrecheckResult;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.PrecheckDecision;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest;
import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingResult;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.shared.exceptions.BaseApplicationException;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dedicated background source-intake validation &amp; job-enqueue processor
 * (MS08-NEXT05-06 Stage A/E + FINAL01 FIX-03, FIX-04, FIX-06, FIX-07).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Runs strictly outside FFmpeg's packaging scheduler thread so source verification and disk I/O
 *       never block active encoding or HTTP confirmation responses.</li>
 *   <li>Enforces authoritative {@code (leaseOwner, leaseGeneration)} ownership fencing across every
 *       state transition, lease renewal, and consumer binding handoff (FIX-04).</li>
 *   <li>Recovers deterministically after a crash between source promotion and DB commit without
 *       re-uploading or duplicating attachments (FIX-03).</li>
 *   <li>Registers verified sources once via Media's internal trusted contract (1 ffprobe, 1 SHA-256,
 *       0 copies) while preserving storage root affinity and mutation detection (FIX-06).</li>
 *   <li>Periodically cleans expired incomplete partial uploads without ever touching received,
 *       validating, or finalized originals (FIX-07).</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "media.worker.intake", name = "enabled", havingValue = "true")
public class WorkerSourceIntakeProcessor implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerSourceIntakeProcessor.class);
    private static final int STREAM_HASH_BUFFER_BYTES = 1024 * 1024;
    private static final Duration VALIDATION_LEASE_DURATION = Duration.ofMinutes(10);
    private static final long CLEANUP_INTERVAL_MS = Duration.ofMinutes(10).toMillis();
    private static final long[] IDLE_BACKOFF_SCHEDULE_MS = new long[]{2_000L, 5_000L, 10_000L, 15_000L, 30_000L};

    private final MediaWorkerNodeProperties workerProperties;
    private final MediaSourceIntakeRepositoryPort intakeRepository;
    private final MediaAssetRepositoryPort mediaAssetRepositoryOrNull;
    private final LocalFirstSourceStorageAdapter localStorageAdapterOrNull;
    private final FfprobeMediaSourceProbe ffprobeOrNull;
    private final WorkerTusUploadStorageService tusStorageOrNull;
    private final MediaWorkerNodeHeartbeatService heartbeatServiceOrNull;
    private final MediaHlsLocalFirstContractService localFirstContractServiceOrNull;
    private final MediaHlsHybridPackagingContract hybridPackagingContractOrNull;
    private volatile HlsLocalEncodeCheckpointStore checkpointStoreOrNull;
    private final AtomicLong lastCheckpointSweepRunMs = new AtomicLong(0L);
    private static final long CHECKPOINT_SWEEP_INTERVAL_MS = Duration.ofMinutes(30).toMillis();

    @Autowired(required = false)
    public void setCheckpointStore(ObjectProvider<HlsLocalEncodeCheckpointStore> provider) {
        this.checkpointStoreOrNull = provider != null ? provider.getIfAvailable() : null;
    }
    private final List<MediaSourceIntakeConsumerBindingPort> consumerBindingPorts;
    private final ClockPort clockPort;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    private final HlsLadderPlanner ladderPlanner = new HlsLadderPlanner();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong lastCleanupRunMs = new AtomicLong(0L);
    private final AtomicInteger consecutiveIdleTicks = new AtomicInteger(0);
    private final AtomicBoolean tickActive = new AtomicBoolean(false);
    private final AtomicReference<ScheduledFuture<?>> nextPollFuture = new AtomicReference<>(null);
    private volatile ScheduledExecutorService executor;

    public WorkerSourceIntakeProcessor(
            MediaWorkerNodeProperties workerProperties,
            MediaSourceIntakeRepositoryPort intakeRepository,
            ObjectProvider<LocalFirstSourceStorageAdapter> localStorageAdapterProvider,
            ObjectProvider<FfprobeMediaSourceProbe> ffprobeProvider,
            ObjectProvider<WorkerTusUploadStorageService> tusStorageProvider,
            ObjectProvider<MediaWorkerNodeHeartbeatService> heartbeatServiceProvider,
            ObjectProvider<MediaSourceIntakeConsumerBindingPort> consumerBindingPortsProvider,
            ObjectProvider<MediaHlsLocalFirstContractService> localFirstContractServiceProvider,
            ObjectProvider<MediaHlsHybridPackagingContract> hybridPackagingContractProvider,
            ClockPort clockPort,
            PlatformTransactionManager txManager
    ) {
        this(
                workerProperties,
                intakeRepository,
                null,
                localStorageAdapterProvider,
                ffprobeProvider,
                tusStorageProvider,
                heartbeatServiceProvider,
                consumerBindingPortsProvider,
                localFirstContractServiceProvider,
                hybridPackagingContractProvider,
                clockPort,
                txManager
        );
    }

    @Autowired
    public WorkerSourceIntakeProcessor(
            MediaWorkerNodeProperties workerProperties,
            MediaSourceIntakeRepositoryPort intakeRepository,
            ObjectProvider<MediaAssetRepositoryPort> mediaAssetRepositoryProvider,
            ObjectProvider<LocalFirstSourceStorageAdapter> localStorageAdapterProvider,
            ObjectProvider<FfprobeMediaSourceProbe> ffprobeProvider,
            ObjectProvider<WorkerTusUploadStorageService> tusStorageProvider,
            ObjectProvider<MediaWorkerNodeHeartbeatService> heartbeatServiceProvider,
            ObjectProvider<MediaSourceIntakeConsumerBindingPort> consumerBindingPortsProvider,
            ObjectProvider<MediaHlsLocalFirstContractService> localFirstContractServiceProvider,
            ObjectProvider<MediaHlsHybridPackagingContract> hybridPackagingContractProvider,
            ClockPort clockPort,
            PlatformTransactionManager txManager
    ) {
        this.workerProperties = Objects.requireNonNull(workerProperties, "workerProperties cannot be null.");
        this.intakeRepository = Objects.requireNonNull(intakeRepository, "intakeRepository cannot be null.");
        this.mediaAssetRepositoryOrNull = mediaAssetRepositoryProvider != null ? mediaAssetRepositoryProvider.getIfAvailable() : null;
        this.localStorageAdapterOrNull = localStorageAdapterProvider != null ? localStorageAdapterProvider.getIfAvailable() : null;
        this.ffprobeOrNull = ffprobeProvider != null ? ffprobeProvider.getIfAvailable() : null;
        this.tusStorageOrNull = tusStorageProvider != null ? tusStorageProvider.getIfAvailable() : null;
        this.heartbeatServiceOrNull = heartbeatServiceProvider != null ? heartbeatServiceProvider.getIfAvailable() : null;
        this.localFirstContractServiceOrNull = localFirstContractServiceProvider != null ? localFirstContractServiceProvider.getIfAvailable() : null;
        this.hybridPackagingContractOrNull = hybridPackagingContractProvider != null ? hybridPackagingContractProvider.getIfAvailable() : null;
        this.consumerBindingPorts = consumerBindingPortsProvider != null
                ? consumerBindingPortsProvider.orderedStream().toList()
                : List.of();
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        TransactionTemplate wt = new TransactionTemplate(txManager);
        wt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.writeTx = wt;
        TransactionTemplate rt = new TransactionTemplate(txManager);
        rt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rt.setReadOnly(true);
        this.readTx = rt;
    }

    /**
     * Claims and processes at most one eligible intake item matching this Worker's {@code storageRootId}.
     * Safe to invoke synchronously from integration tests.
     */
    public boolean processNextEligibleIntake() {
        Instant now = clockPort.now();
        List<UUID> candidates = readTx.execute(s ->
                intakeRepository.findClaimableIntakeIdsForValidation(workerProperties.storageRootId(), now, 10)
        );
        if (candidates == null || candidates.isEmpty()) {
            return false;
        }
        for (UUID candidateId : candidates) {
            MediaSourceIntake claimed = tryClaimIntake(candidateId);
            if (claimed != null) {
                executeClaimedIntake(claimed);
                return true;
            }
        }
        return false;
    }

    MediaSourceIntake tryClaimIntake(UUID intakeId) {
        return writeTx.execute(s -> {
            MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId).orElse(null);
            if (intake == null) {
                return null;
            }
            if (!workerProperties.storageRootId().equalsIgnoreCase(intake.getTargetStorageRootId())) {
                return null;
            }
            Instant now = clockPort.now();
            boolean eligible = intake.getStatus().isClaimableForValidation()
                    || ((intake.getStatus() == MediaSourceIntakeStatus.VALIDATING_SOURCE
                            || intake.getStatus() == MediaSourceIntakeStatus.SOURCE_VERIFIED
                            || intake.getStatus() == MediaSourceIntakeStatus.READY_FOR_PACKAGING)
                        && (intake.getLeaseExpiresAt() == null || !intake.getLeaseExpiresAt().isAfter(now)));
            if (!eligible) {
                return null;
            }
            if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD
                    && intake.getUploadedOffsetBytes() != intake.getDeclaredSizeBytes()) {
                return null;
            }
            intake.claimForValidation(workerProperties.workerId(), VALIDATION_LEASE_DURATION, now);
            return intakeRepository.save(intake);
        });
    }

    void executeClaimedIntake(MediaSourceIntake intake) {
        final String claimOwner = intake.getLeaseOwner();
        final long claimGeneration = intake.getLeaseGeneration();
        if (heartbeatServiceOrNull != null) {
            heartbeatServiceOrNull.incrementActiveValidations();
        }
        try {
            if (localStorageAdapterOrNull == null || ffprobeOrNull == null) {
                failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "WORKER_NOT_READY",
                        "Máy xử lý chưa bật Local-First hoặc ffprobe.", true);
                return;
            }

            // 1. Locate physical file on Worker storage (with FIX-03 crash-recovery reconciliation!)
            Path sourceFile;
            String relativePath;
            if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD) {
                if (intake.getSourceRelativePath() != null && !intake.getSourceRelativePath().isBlank()) {
                    relativePath = intake.getSourceRelativePath();
                    sourceFile = localStorageAdapterOrNull.resolveConfinedRelativeFile(relativePath);
                } else {
                    if (tusStorageOrNull == null) {
                        failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "UPLOAD_STORE_MISSING",
                                "Không tìm thấy dịch vụ lưu trữ tải lên.", true);
                        return;
                    }
                    Path partialPath = tusStorageOrNull.resolvePartialFilePath(intake.getId());
                    Path deterministicFinalPath = tusStorageOrNull.resolveDeterministicFinalFilePath(
                            intake.getOriginalFilename(), intake.getId()
                    );
                    if (Files.isRegularFile(partialPath, LinkOption.NOFOLLOW_LINKS)) {
                        sourceFile = partialPath;
                        relativePath = null;
                    } else if (Files.isRegularFile(deterministicFinalPath, LinkOption.NOFOLLOW_LINKS)) {
                        // FIX-03 Crash recovery: Worker died after moving .part -> uploads/<stem>-<uuid>.mp4
                        // before DB commit persisted source_relative_path!
                        sourceFile = deterministicFinalPath;
                        relativePath = WorkerTusUploadStorageService.resolveDeterministicFinalRelativePath(
                                intake.getOriginalFilename(), intake.getId()
                        );
                        log.info("Recovered promoted source file after pre-commit crash for intake {}: {}",
                                intake.getId(), relativePath);
                    } else {
                        failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "SOURCE_NOT_FOUND",
                                "Không tìm thấy tệp MP4 nguồn hợp lệ trên máy xử lý.", false);
                        return;
                    }
                }
            } else {
                relativePath = intake.getSourceRelativePath();
                sourceFile = localStorageAdapterOrNull.resolveConfinedRelativeFile(relativePath);
            }

            if (!Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sourceFile)) {
                failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "SOURCE_NOT_FOUND",
                        "Không tìm thấy tệp MP4 nguồn hợp lệ trên máy xử lý.", false);
                return;
            }
            BasicFileAttributes preAttrs = Files.readAttributes(sourceFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            long actualSize = preAttrs.size();
            if (actualSize <= 0L || (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD && actualSize != intake.getDeclaredSizeBytes())) {
                failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "SOURCE_SIZE_MISMATCH",
                        "Kích thước tệp không khớp dữ liệu đã tiếp nhận.", false);
                return;
            }

            // 2. Single combined ffprobe + three-rendition & true-HDR policy check
            FfprobeMediaSourceProbe.CombinedMediaSourceProbe combined = ffprobeOrNull.probeCombinedSource(sourceFile);
            HlsLadderPlanner.ProbedVideoSource video = combined.video();
            try {
                ladderPlanner.planVideoOnly(
                        video,
                        6,
                        HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                        HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
                );
            } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
                if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD && relativePath == null && tusStorageOrNull != null) {
                    tusStorageOrNull.deletePartialQuietly(intake.getId());
                }
                failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "UNSUPPORTED_MEDIA_SOURCE", ex.getMessage(), false);
                return;
            }

            // Renew lease before streaming SHA-256 and abort immediately if superseded/cancelled (FIX-04)
            if (!renewOwnershipOrAbort(intake.getId(), claimOwner, claimGeneration)) {
                return;
            }

            // 3. Single 1 MiB buffered streaming SHA-256 pass
            String sha256 = computeBufferedSha256(sourceFile, actualSize);

            // 3b. For REMOTE_UPLOAD, fail closed if authoritative expectedContentSha256 is missing or mismatches actual bytes!
            if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD) {
                String expectedIdentity = intake.getExpectedContentSha256();
                if (expectedIdentity == null || expectedIdentity.length() != 64) {
                    if (relativePath == null && tusStorageOrNull != null) {
                        tusStorageOrNull.deletePartialQuietly(intake.getId());
                    }
                    failIntakeIfOwned(
                            intake.getId(), claimOwner, claimGeneration,
                            "MISSING_CONTENT_IDENTITY",
                            "Phiên tải lên thiếu mã xác thực SHA-256 toàn phần của tệp gốc — từ chối tiếp nhận.",
                            false
                    );
                    return;
                }
                if (!MessageDigest.isEqual(
                        expectedIdentity.toLowerCase(Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        sha256.toLowerCase(Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                    if (relativePath == null && tusStorageOrNull != null) {
                        tusStorageOrNull.deletePartialQuietly(intake.getId());
                    }
                    failIntakeIfOwned(
                            intake.getId(), claimOwner, claimGeneration,
                            "CONTENT_IDENTITY_MISMATCH",
                            "Nội dung tệp nhận được không khớp mã SHA-256 toàn phần đã khai báo (nghi ngờ trộn tệp hoặc lỗi truyền tải) — đã hủy tiếp nhận.",
                            false
                    );
                    return;
                }
            }

            // Re-check ownership strictly before moving physical files (FIX-04)
            if (!renewOwnershipOrAbort(intake.getId(), claimOwner, claimGeneration)) {
                return;
            }

            // 4. For REMOTE_UPLOAD, crash-safely promote verified partial file into sources/uploads/<stem>-<uuid>.mp4 (FIX-03)
            if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD && relativePath == null) {
                relativePath = tusStorageOrNull.promoteVerifiedPartialToSources(
                        intake.getId(), intake.getOriginalFilename(), sha256, actualSize
                );
                if (ffprobeOrNull != null && localStorageAdapterOrNull != null) {
                    try {
                        Path promotedPath = localStorageAdapterOrNull.resolveConfinedRelativeFile(relativePath);
                        ffprobeOrNull.cachePromotedCombinedProbe(promotedPath, combined);
                    } catch (RuntimeException ignored) {
                        // Cache warm is strictly best-effort
                    }
                }
            }
            final String finalRelPath = relativePath;

            // 5. Persist SOURCE_VERIFIED state durably under ownership fencing BEFORE consumer binding (FIX-04)
            MediaSourceIntake verified = writeTx.execute(s -> {
                MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intake.getId()).orElse(null);
                if (locked == null) {
                    return null;
                }
                boolean updated = locked.markSourceVerifiedIfOwned(
                        finalRelPath,
                        sha256,
                        video.durationSeconds(),
                        video.displayWidth(),
                        video.displayHeight(),
                        video.videoCodec(),
                        claimOwner,
                        claimGeneration,
                        clockPort.now()
                );
                return updated ? intakeRepository.save(locked) : null;
            });
            if (verified == null) {
                log.info("Aborted stale or cancelled source intake {} at SOURCE_VERIFIED boundary (gen={}).",
                        intake.getId(), claimGeneration);
                return;
            }

            // 5b. Locate consumer binding port & run pre-registration conflict / relocation check BEFORE Step 6
            //     (DEF-01 / DEF-02: prevents orphan MediaAsset creation on conflict and skips asset creation for same-source relocation).
            MediaSourceIntakeConsumerBindingPort bindingPort = consumerBindingPorts.stream()
                    .filter(p -> p.supportsConsumerModule(verified.getConsumerModule()))
                    .findFirst()
                    .orElse(null);
            if (bindingPort == null) {
                failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "NO_CONSUMER_BINDING",
                        "Không tìm thấy bộ liên kết mô-đun tiêu thụ cho " + verified.getConsumerModule(), true);
                return;
            }

            Long durationSec = (Double.isFinite(video.durationSeconds()) && video.durationSeconds() >= 0.5)
                    ? Math.max(1L, Math.round(video.durationSeconds()))
                    : null;
            List<String> requestedRenditions = parseRenditions(verified.getRequestedRenditions());
            String sourceActionName = verified.getSourceAction().name();
            VerifiedSourceBindingRequest precheckReq = new VerifiedSourceBindingRequest(
                    verified.getId(),
                    verified.getIdempotencyKey(),
                    verified.getActorPrincipal(),
                    verified.getConsumerModule(),
                    verified.getConsumerTitleId(),
                    verified.getConsumerTargetId(),
                    finalRelPath,
                    verified.getOriginalFilename(),
                    actualSize,
                    sha256,
                    verified.getTargetStorageRootId(),
                    requestedRenditions,
                    verified.getEncodingProfile(),
                    verified.isConfirmStagedReplacement(),
                    verified.getMediaAssetId(),
                    null,
                    durationSec,
                    verified.getPackagingJobId(),
                    sourceActionName
            );
            BindingPrecheckResult precheck = bindingPort.precheckVerifiedSourceBinding(precheckReq);
            if (precheck != null && precheck.decision() == PrecheckDecision.REJECT_PERMANENT) {
                failIntakeIfOwned(
                        intake.getId(),
                        claimOwner,
                        claimGeneration,
                        precheck.errorCode() != null ? precheck.errorCode() : "INTAKE_BINDING_CONFLICT",
                        precheck.message() != null ? precheck.message() : "Xung đột nguồn trên tập phim đích.",
                        false
                );
                return;
            }

            // 6. Authoritative Media-owned pre-verified registration (FIX-06: 0 extra ffprobe, 0 extra SHA-256).
            //    Executed ONLY when precheck permits new asset registration (never on conflicts or same-source relocations).
            UUID preRegisteredVideoId = verified.getMediaAssetId();
            UUID preRegisteredEmbeddedAudioId = null;
            if (precheck != null && precheck.decision() == PrecheckDecision.RELOCATE_EXISTING_SAME_SOURCE) {
                preRegisteredVideoId = precheck.existingVideoAssetId();
                preRegisteredEmbeddedAudioId = precheck.existingEmbeddedAudioAssetId();
            } else if ((precheck == null || precheck.decision() == PrecheckDecision.PROCEED_NEW_ASSET_REGISTRATION)
                    && !verified.isConfirmStagedReplacement()
                    && preRegisteredVideoId == null
                    && localFirstContractServiceOrNull != null
                    && verified.getConsumerTargetId() != null) {
                boolean immutableUpload = verified.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD;
                String modulePrefix = verified.getConsumerModule() != null && !verified.getConsumerModule().isBlank()
                        ? verified.getConsumerModule().trim().toLowerCase(Locale.ROOT)
                        : "media";
                String videoTag = modulePrefix + ".local-video:" + verified.getConsumerTargetId();
                String audioTag = modulePrefix + ".local-audio:" + verified.getConsumerTargetId();
                RegisteredLocalVideoAndEmbeddedAudioDTO reg = localFirstContractServiceOrNull.registerPreVerifiedWorkerIntakeSource(
                        finalRelPath,
                        videoTag,
                        true,
                        MediaVisibilityDTO.PUBLIC,
                        audioTag,
                        sha256,
                        actualSize,
                        verified.getTargetStorageRootId(),
                        immutableUpload,
                        preAttrs.lastModifiedTime() != null ? preAttrs.lastModifiedTime().toInstant() : null,
                        preAttrs.fileKey() != null ? String.valueOf(preAttrs.fileKey()) : null,
                        combined
                );
                preRegisteredVideoId = reg.video() != null ? reg.video().assetId() : null;
                preRegisteredEmbeddedAudioId = reg.embeddedAudio() != null ? reg.embeddedAudio().assetId() : null;
            }

            UUID candidateJobId = verified.getPackagingJobId() != null ? verified.getPackagingJobId() : UUID.randomUUID();
            VerifiedSourceBindingRequest initialBindingRequest = new VerifiedSourceBindingRequest(
                    verified.getId(),
                    verified.getIdempotencyKey(),
                    verified.getActorPrincipal(),
                    verified.getConsumerModule(),
                    verified.getConsumerTitleId(),
                    verified.getConsumerTargetId(),
                    finalRelPath,
                    verified.getOriginalFilename(),
                    actualSize,
                    sha256,
                    verified.getTargetStorageRootId(),
                    requestedRenditions,
                    verified.getEncodingProfile(),
                    verified.isConfirmStagedReplacement(),
                    preRegisteredVideoId,
                    preRegisteredEmbeddedAudioId,
                    durationSec,
                    candidateJobId,
                    sourceActionName
            );

            // 7. Atomic single-TX handoff (FINAL-GUARDS01) for DB-only pre-verified consumer binding:
            //    Locks strictly in monotonic Global Lock Order:
            //      T0 (MediaSourceIntake) -> T1 (MediaAsset id ASC) -> T2 (PackagingJobs) -> T3/T4/T5 (Consumer)
            //    Eliminates the window between consumer attachment, packaging job creation, and PACKAGING_JOB_CREATED.
            if (bindingPort.supportsAtomicEnclosingTransaction(initialBindingRequest)) {
                final UUID finalPreRegVideoId = preRegisteredVideoId;
                final UUID finalPreRegAudioId = preRegisteredEmbeddedAudioId;
                try {
                    writeTx.execute(s -> {
                        MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intake.getId()).orElse(null);
                        if (locked == null
                                || !locked.isOwnedBy(claimOwner, claimGeneration)
                                || locked.getStatus() == MediaSourceIntakeStatus.CANCELLED
                                || locked.getStatus() == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED) {
                            log.info("Aborted stale or cancelled source intake {} inside atomic handoff TX (gen={}).",
                                    intake.getId(), claimGeneration);
                            return null;
                        }
                        preLockAssetsAndJobsInGlobalOrder(finalPreRegVideoId, finalPreRegAudioId);
                        UUID authoritativeJobId = locked.getPackagingJobId() != null
                                ? locked.getPackagingJobId()
                                : candidateJobId;
                        VerifiedSourceBindingRequest atomicReq = authoritativeJobId.equals(candidateJobId)
                                ? initialBindingRequest
                                : withPreallocatedJobId(initialBindingRequest, authoritativeJobId);
                        VerifiedSourceBindingResult bound = bindingPort.bindVerifiedSourceAndEnqueuePackaging(atomicReq);
                        boolean ok = bound.packagingJobId() != null
                                ? locked.markPackagingJobCreatedIfOwned(
                                        bound.mediaAssetId(),
                                        bound.mediaAssetVersionId(),
                                        bound.packagingJobId(),
                                        claimOwner,
                                        claimGeneration,
                                        clockPort.now()
                                )
                                : locked.markSourceRelocatedOrBoundIfOwned(
                                        bound.mediaAssetId(),
                                        bound.mediaAssetVersionId(),
                                        null,
                                        claimOwner,
                                        claimGeneration,
                                        clockPort.now()
                                );
                        if (!ok) {
                            throw new StaleIntakeOwnershipRollbackException(
                                    "Intake ownership lost inside atomic handoff for " + intake.getId()
                            );
                        }
                        intakeRepository.save(locked);
                        if (locked.getConsumerTargetId() != null) {
                            intakeRepository.markPriorFailedIntakesSuperseded(
                                    locked.getConsumerTargetId(), locked.getId(), clockPort.now()
                            );
                        }
                        return null;
                    });
                } catch (StaleIntakeOwnershipRollbackException rolledBack) {
                    log.info("Rolled back atomic intake handoff after ownership loss: {}", rolledBack.getMessage());
                }
                return;
            }

            // 7b. Durable fenced multi-TX handoff (for staged replacements or external REQUIRES_NEW consumer bindings):
            //     Persist READY_FOR_PACKAGING with durable preallocated packagingJobId BEFORE binding so:
            //       (a) stale/cancelled intakes abort BEFORE touching consumer state,
            //       (b) ClaimMediaVideoPackagingJobUseCase defers/cancels this exact job if handoff is incomplete or cancelled,
            //       (c) crash recovery reuses the exact persisted packagingJobId idempotently, and
            //       (d) loss of ownership cancels ONLY the exact owned jobId (never asset-wide cancellation).
            final UUID preRegVideoIdForReady = preRegisteredVideoId;
            MediaSourceIntake ready = writeTx.execute(s -> {
                MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intake.getId()).orElse(null);
                if (locked == null) {
                    return null;
                }
                boolean ok = locked.markReadyForPackagingIfOwned(
                        preRegVideoIdForReady,
                        null,
                        candidateJobId,
                        claimOwner,
                        claimGeneration,
                        VALIDATION_LEASE_DURATION,
                        clockPort.now()
                );
                return ok ? intakeRepository.save(locked) : null;
            });
            if (ready == null) {
                log.info("Aborted stale or cancelled source intake {} at READY_FOR_PACKAGING boundary (gen={}).",
                        intake.getId(), claimGeneration);
                return;
            }

            VerifiedSourceBindingRequest durableBindingReq = ready.getPackagingJobId().equals(candidateJobId)
                    ? initialBindingRequest
                    : withPreallocatedJobId(initialBindingRequest, ready.getPackagingJobId());
            VerifiedSourceBindingResult bound = bindingPort.bindVerifiedSourceAndEnqueuePackaging(durableBindingReq);

            Boolean finalized = writeTx.execute(s -> {
                MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intake.getId()).orElse(null);
                if (locked == null) {
                    return false;
                }
                boolean ok = locked.markPackagingJobCreatedIfOwned(
                        bound.mediaAssetId(),
                        bound.mediaAssetVersionId(),
                        bound.packagingJobId(),
                        claimOwner,
                        claimGeneration,
                        clockPort.now()
                );
                if (ok) {
                    intakeRepository.save(locked);
                    if (locked.getConsumerTargetId() != null) {
                        intakeRepository.markPriorFailedIntakesSuperseded(
                                locked.getConsumerTargetId(), locked.getId(), clockPort.now()
                        );
                    }
                }
                return ok;
            });
            if (!Boolean.TRUE.equals(finalized)) {
                log.warn("Intake {} was cancelled or superseded during multi-TX binding (gen={}); cancelling exact packaging job {}.",
                        intake.getId(), claimGeneration, bound.packagingJobId());
                if (hybridPackagingContractOrNull != null
                        && bound.mediaAssetId() != null
                        && bound.packagingJobId() != null) {
                    try {
                        hybridPackagingContractOrNull.cancelExactPackagingJob(
                                bound.mediaAssetId(),
                                bound.packagingJobId(),
                                "Hủy tác vụ do phiên tiếp nhận nguồn đã bị hủy hoặc hết quyền sở hữu."
                        );
                    } catch (RuntimeException cancelEx) {
                        log.warn("Deferred exact cancel of packaging job {} (asset={}) to claim-time fence: {}",
                                bound.packagingJobId(), bound.mediaAssetId(), cancelEx.getMessage());
                    }
                }
            }
        } catch (BaseApplicationException ex) {
            failIntakeIfOwned(
                    intake.getId(),
                    claimOwner,
                    claimGeneration,
                    ex.getErrorCode() != null && !ex.getErrorCode().isBlank() ? ex.getErrorCode() : "INTAKE_CONFLICT",
                    ex.getMessage(),
                    false
            );
        } catch (IllegalArgumentException | IllegalStateException ex) {
            failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "INTAKE_VALIDATION_ERROR", ex.getMessage(), false);
        } catch (Exception ex) {
            log.warn("Background source intake {} failed: {}", intake.getId(), ex.getMessage());
            failIntakeIfOwned(intake.getId(), claimOwner, claimGeneration, "INTAKE_PROCESSING_ERROR", ex.getMessage(), true);
        } finally {
            if (heartbeatServiceOrNull != null) {
                heartbeatServiceOrNull.decrementActiveValidations();
            }
        }
    }

    private void preLockAssetsAndJobsInGlobalOrder(UUID videoAssetId, UUID audioAssetIdOrNull) {
        if (mediaAssetRepositoryOrNull != null && videoAssetId != null) {
            if (audioAssetIdOrNull != null && !videoAssetId.equals(audioAssetIdOrNull)) {
                if (videoAssetId.toString().compareTo(audioAssetIdOrNull.toString()) <= 0) {
                    mediaAssetRepositoryOrNull.findByIdForUpdate(videoAssetId);
                    mediaAssetRepositoryOrNull.findByIdForUpdate(audioAssetIdOrNull);
                } else {
                    mediaAssetRepositoryOrNull.findByIdForUpdate(audioAssetIdOrNull);
                    mediaAssetRepositoryOrNull.findByIdForUpdate(videoAssetId);
                }
            } else {
                mediaAssetRepositoryOrNull.findByIdForUpdate(videoAssetId);
            }
        }
        if (hybridPackagingContractOrNull != null && videoAssetId != null) {
            hybridPackagingContractOrNull.preLockPackagingJobsForAssetInCurrentTransaction(videoAssetId);
        }
    }

    private static VerifiedSourceBindingRequest withPreallocatedJobId(
            VerifiedSourceBindingRequest req,
            UUID preallocatedJobId
    ) {
        return new VerifiedSourceBindingRequest(
                req.intakeId(),
                req.idempotencyKey(),
                req.actorPrincipal(),
                req.consumerModule(),
                req.consumerTitleId(),
                req.consumerTargetId(),
                req.sourceRelativePath(),
                req.originalFilename(),
                req.sizeBytes(),
                req.verifiedSha256(),
                req.targetStorageRootId(),
                req.requestedRenditions(),
                req.encodingProfile(),
                req.confirmStagedReplacement(),
                req.preRegisteredVideoAssetId(),
                req.preRegisteredEmbeddedAudioAssetId(),
                req.probedDurationSeconds(),
                preallocatedJobId,
                req.sourceAction()
        );
    }

    private static final class StaleIntakeOwnershipRollbackException extends RuntimeException {
        StaleIntakeOwnershipRollbackException(String message) {
            super(message);
        }
    }

    private boolean renewOwnershipOrAbort(UUID intakeId, String claimOwner, long claimGeneration) {
        return Boolean.TRUE.equals(writeTx.execute(s -> {
            MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intakeId).orElse(null);
            if (locked == null) {
                return false;
            }
            boolean renewed = locked.renewValidationLease(claimOwner, claimGeneration, VALIDATION_LEASE_DURATION, clockPort.now());
            if (renewed) {
                intakeRepository.save(locked);
            }
            return renewed;
        }));
    }

    private void failIntakeIfOwned(
            UUID intakeId,
            String claimOwner,
            long claimGeneration,
            String code,
            String reason,
            boolean retryEligible
    ) {
        writeTx.execute(s -> {
            intakeRepository.findByIdForUpdate(intakeId).ifPresent(locked -> {
                if (locked.markFailedIfOwned(code, reason, retryEligible, claimOwner, claimGeneration, clockPort.now())) {
                    intakeRepository.save(locked);
                }
            });
            return null;
        });
    }

    private static String computeBufferedSha256(Path file, long expectedSize) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
        byte[] buf = new byte[STREAM_HASH_BUFFER_BYTES];
        long total = 0L;
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                digest.update(buf, 0, read);
                total += read;
            }
        }
        if (total != expectedSize) {
            throw new IOException("File size changed during SHA-256 verification.");
        }
        return HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT);
    }

    private static List<String> parseRenditions(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of("2160p");
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /**
     * Immediately wakes up the idle-backed-off intake poller when a local tus upload completes
     * ({@code SOURCE_RECEIVED}), avoiding any idle backoff delay while still slashing idle WAN queries (DEF-10).
     */
    public void signalIntakeReady() {
        consecutiveIdleTicks.set(0);
        if (!running.get()) {
            return;
        }
        ScheduledExecutorService exec = this.executor;
        if (exec == null || exec.isShutdown()) {
            return;
        }
        if (tickActive.get()) {
            return;
        }
        ScheduledFuture<?> pending = nextPollFuture.getAndSet(null);
        if (pending != null) {
            pending.cancel(false);
        }
        scheduleNextPoll(exec, 50L);
    }

    long computeNextIdleDelayMs(int idleTicks) {
        long baseMs = Math.max(500L, workerProperties.intakePollInterval().toMillis());
        int idx = Math.max(0, Math.min(idleTicks - 1, IDLE_BACKOFF_SCHEDULE_MS.length - 1));
        return Math.max(baseMs, IDLE_BACKOFF_SCHEDULE_MS[idx]);
    }

    private void scheduleNextPoll(ScheduledExecutorService exec, long delayMs) {
        if (!running.get() || exec == null || exec.isShutdown()) {
            return;
        }
        ScheduledFuture<?> future = exec.schedule(() -> runPollCycle(exec), Math.max(50L, delayMs), TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev = nextPollFuture.getAndSet(future);
        if (prev != null && prev != future) {
            prev.cancel(false);
        }
    }

    private void runPollCycle(ScheduledExecutorService exec) {
        if (!running.get()) {
            return;
        }
        tickActive.set(true);
        long nextDelayMs;
        try {
            boolean processed = processNextEligibleIntake();
            maybeRunExpiredPartialCleanup();
            if (processed) {
                consecutiveIdleTicks.set(0);
                nextDelayMs = 250L;
            } else {
                int idleCount = consecutiveIdleTicks.incrementAndGet();
                nextDelayMs = computeNextIdleDelayMs(idleCount);
            }
        } catch (Exception ex) {
            log.warn("Background source-intake poll tick failed: {}", ex.getMessage());
            int idleCount = consecutiveIdleTicks.incrementAndGet();
            nextDelayMs = Math.max(5_000L, computeNextIdleDelayMs(idleCount));
        } finally {
            tickActive.set(false);
        }
        scheduleNextPoll(exec, nextDelayMs);
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        consecutiveIdleTicks.set(0);
        long basePollMs = Math.max(500L, workerProperties.intakePollInterval().toMillis());
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "media-source-intake-worker");
            t.setDaemon(true);
            return t;
        });
        this.executor = exec;
        scheduleNextPoll(exec, 1500L);
        log.info("Started dedicated background source-intake processor (basePoll={}ms, idleBackoffMax=30000ms, storageRootId={}).",
                basePollMs, workerProperties.storageRootId());
    }

    private void maybeRunExpiredPartialCleanup() {
        long nowMs = clockPort.now().toEpochMilli();
        if (tusStorageOrNull != null) {
            long prev = lastCleanupRunMs.get();
            if (nowMs - prev >= CLEANUP_INTERVAL_MS && lastCleanupRunMs.compareAndSet(prev, nowMs)) {
                try {
                    int cleaned = tusStorageOrNull.cleanupExpiredPartialUploads();
                    if (cleaned > 0) {
                        log.info("Cleaned {} expired incomplete partial upload(s).", cleaned);
                    }
                } catch (RuntimeException ex) {
                    log.warn("Periodic expired partial upload cleanup failed: {}", ex.getMessage());
                }
            }
        }
        HlsLocalEncodeCheckpointStore cpStore = this.checkpointStoreOrNull;
        if (cpStore != null) {
            long prevCp = lastCheckpointSweepRunMs.get();
            if (nowMs - prevCp >= CHECKPOINT_SWEEP_INTERVAL_MS && lastCheckpointSweepRunMs.compareAndSet(prevCp, nowMs)) {
                try {
                    int evicted = cpStore.sweepExpiredAndEnforceDiskBudget();
                    if (evicted > 0) {
                        log.info("Periodic idle sweep evicted {} expired/over-budget local encode checkpoint(s).", evicted);
                    }
                } catch (RuntimeException ex) {
                    log.warn("Periodic local checkpoint sweep failed: {}", ex.getMessage());
                }
            }
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledFuture<?> pending = nextPollFuture.getAndSet(null);
        if (pending != null) {
            pending.cancel(false);
        }
        ScheduledExecutorService exec = this.executor;
        this.executor = null;
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 500;
    }
}
