package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.exceptions.MediaHlsLocalFirstDisabledException;
import com.universe.media.contracts.exceptions.MediaLocalFirstRegistrationMetadataConflictException;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * Media-owned implementation of {@link MediaHlsLocalFirstContract}.
 *
 * <p>Performance and Safety Invariants:
 * <ul>
 *   <li>All browsing, {@code ffprobe} metadata inspection, and streaming SHA-256 hashing run
 *       strictly <strong>outside</strong> any database transaction using an 8 KiB streaming buffer
 *       (zero multi-GB heap buffering, zero file copies, zero cloud uploads).</li>
 *   <li>Only the final metadata write ({@link MediaAsset} + {@link MediaAssetVersion}) executes
 *       inside a short bounded transaction.</li>
 *   <li>Read-only {@link #inspectLocalFirstAsset(UUID)} operates cleanly even when
 *       {@code media.hls.local-first.enabled=false} so public web nodes identify HLS-only local-first
 *       assets authoritatively without touching any local filesystem.</li>
 *   <li>Enforces the strict three-rendition policy ({@code 4K}, {@code 1080p}, {@code 720p} only,
 *       aspect-ratio preserving, no upscaling, explicit rejection below {@code 720p}).</li>
 * </ul>
 */
@Service
public class MediaHlsLocalFirstContractService implements MediaHlsLocalFirstContract {

    private static final int HASH_BUFFER_BYTES = 1024 * 1024;
    private static final long HASH_HEARTBEAT_INTERVAL_BYTES = 8L * 1024L * 1024L;
    private static final int DEFAULT_SEGMENT_DURATION_SECONDS = 6;

    private static final LocalSourceFileHasher DEFAULT_STREAMING_HASHER = new LocalSourceFileHasher() {
        @Override
        public ContentHash computeSha256(Path realFile, long expectedSize, String normalizedRelative) {
            return computeStreamingSha256(realFile, expectedSize, normalizedRelative, null);
        }

        @Override
        public ContentHash computeSha256(Path realFile, long expectedSize, String normalizedRelative, Runnable progressHeartbeat) {
            return computeStreamingSha256(realFile, expectedSize, normalizedRelative, progressHeartbeat);
        }
    };

    @FunctionalInterface
    public interface LocalSourceFileHasher {
        ContentHash computeSha256(Path realFile, long expectedSize, String normalizedRelative);

        default ContentHash computeSha256(Path realFile, long expectedSize, String normalizedRelative, Runnable progressHeartbeat) {
            if (progressHeartbeat != null) {
                progressHeartbeat.run();
            }
            ContentHash hash = computeSha256(realFile, expectedSize, normalizedRelative);
            if (progressHeartbeat != null) {
                progressHeartbeat.run();
            }
            return hash;
        }
    }

    @FunctionalInterface
    public interface LocalSourceFileIdentityReader {
        BasicFileAttributes readAttributes(Path realFile) throws IOException;
    }

    private record VerifiedFileSnapshot(
            String normalizedRelativePath,
            Path realPath,
            long sizeBytes,
            FileTime lastModifiedTime,
            Object fileKey
    ) {
        LocalSourceFileFingerprintDTO toFingerprintDto() {
            return new LocalSourceFileFingerprintDTO(
                    normalizedRelativePath,
                    sizeBytes,
                    lastModifiedTime != null ? lastModifiedTime.toInstant() : null,
                    fileKey != null ? String.valueOf(fileKey) : null
            );
        }
    }

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final ClockPort clockPort;
    private final LocalFirstSourceStorageAdapter localStorageAdapter;
    private final FfprobeMediaSourceProbe ffprobeSourceProbe;
    private final HlsLadderPlanner ladderPlanner;
    private final TransactionTemplate writeTransactionTemplate;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final TransactionTemplate readOnlyTransactionTemplate;
    private final LocalSourceFileHasher sourceFileHasher;
    private final LocalSourceFileIdentityReader fileIdentityReader;
    private final String defaultStorageRootId;
    private volatile MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPortOrNull;

    @Autowired(required = false)
    public void setPackagingJobRepositoryPort(ObjectProvider<MediaVideoPackagingJobRepositoryPort> provider) {
        this.packagingJobRepositoryPortOrNull = provider != null ? provider.getIfAvailable() : null;
    }

    public void setPackagingJobRepositoryPortDirect(MediaVideoPackagingJobRepositoryPort port) {
        this.packagingJobRepositoryPortOrNull = port;
    }

    @Autowired
    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            ObjectProvider<LocalFirstSourceStorageAdapter> localStorageAdapterProvider,
            ObjectProvider<FfprobeMediaSourceProbe> ffprobeSourceProbeProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            @Value("${media.hls.packaging.ffprobe-path:ffprobe}") String ffprobeExecutable,
            @Value("${media.hls.packaging.probe-timeout:60s}") String probeTimeoutRaw,
            @Value("${media.worker.storage-root-id:primary-library}") String defaultStorageRootId
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                clockPort,
                localStorageAdapterProvider != null ? localStorageAdapterProvider.getIfAvailable() : null,
                resolveOrBuildProbe(
                        localStorageAdapterProvider != null ? localStorageAdapterProvider.getIfAvailable() : null,
                        ffprobeSourceProbeProvider != null ? ffprobeSourceProbeProvider.getIfAvailable() : null,
                        ffprobeExecutable,
                        probeTimeoutRaw
                ),
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null,
                DEFAULT_STREAMING_HASHER,
                MediaHlsLocalFirstContractService::readNoFollowAttributes,
                defaultStorageRootId
        );
    }

    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            LocalFirstSourceStorageAdapter localStorageAdapter,
            FfprobeMediaSourceProbe ffprobeSourceProbe,
            PlatformTransactionManager transactionManager
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                clockPort,
                localStorageAdapter,
                ffprobeSourceProbe,
                transactionManager,
                DEFAULT_STREAMING_HASHER,
                MediaHlsLocalFirstContractService::readNoFollowAttributes,
                HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID
        );
    }

    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            LocalFirstSourceStorageAdapter localStorageAdapter,
            FfprobeMediaSourceProbe ffprobeSourceProbe,
            PlatformTransactionManager transactionManager,
            LocalSourceFileHasher sourceFileHasher
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                clockPort,
                localStorageAdapter,
                ffprobeSourceProbe,
                transactionManager,
                sourceFileHasher,
                MediaHlsLocalFirstContractService::readNoFollowAttributes,
                HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID
        );
    }

    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            LocalFirstSourceStorageAdapter localStorageAdapter,
            FfprobeMediaSourceProbe ffprobeSourceProbe,
            PlatformTransactionManager transactionManager,
            LocalSourceFileHasher sourceFileHasher,
            LocalSourceFileIdentityReader fileIdentityReader
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                clockPort,
                localStorageAdapter,
                ffprobeSourceProbe,
                transactionManager,
                sourceFileHasher,
                fileIdentityReader,
                HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID
        );
    }

    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            LocalFirstSourceStorageAdapter localStorageAdapter,
            FfprobeMediaSourceProbe ffprobeSourceProbe,
            PlatformTransactionManager transactionManager,
            LocalSourceFileHasher sourceFileHasher,
            LocalSourceFileIdentityReader fileIdentityReader,
            String defaultStorageRootId
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort, "MediaAssetVersionRepositoryPort cannot be null."
        );
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.localStorageAdapter = localStorageAdapter;
        this.ffprobeSourceProbe = ffprobeSourceProbe;
        this.ladderPlanner = new HlsLadderPlanner();
        this.sourceFileHasher = Objects.requireNonNull(sourceFileHasher, "LocalSourceFileHasher cannot be null.");
        this.fileIdentityReader = Objects.requireNonNull(fileIdentityReader, "LocalSourceFileIdentityReader cannot be null.");
        String normRoot = HlsWorkerSourceLocalityFilter.normalizeStorageRootId(defaultStorageRootId);
        this.defaultStorageRootId = normRoot != null ? normRoot : HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID;
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
            TransactionTemplate rn = new TransactionTemplate(transactionManager);
            rn.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTransactionTemplate = rn;
            TransactionTemplate ro = new TransactionTemplate(transactionManager);
            ro.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            ro.setReadOnly(true);
            this.readOnlyTransactionTemplate = ro;
        } else {
            this.writeTransactionTemplate = null;
            this.requiresNewTransactionTemplate = null;
            this.readOnlyTransactionTemplate = null;
        }
    }

    private static FfprobeMediaSourceProbe resolveOrBuildProbe(
            LocalFirstSourceStorageAdapter storageAdapter,
            FfprobeMediaSourceProbe existingBean,
            String ffprobeExecutable,
            String probeTimeoutRaw
    ) {
        if (existingBean != null) {
            return existingBean;
        }
        if (storageAdapter == null) {
            // Dormant when media.hls.local-first.enabled=false: never touch ffprobe configuration
            return null;
        }
        String exe = (ffprobeExecutable != null && !ffprobeExecutable.isBlank()) ? ffprobeExecutable.trim() : "ffprobe";
        Duration timeout = (probeTimeoutRaw != null && !probeTimeoutRaw.isBlank())
                ? DurationStyle.detectAndParse(probeTimeoutRaw.trim())
                : Duration.ofSeconds(60);
        return new FfprobeMediaSourceProbe(exe, new BoundedSubprocessRunner(), timeout);
    }

    @Override
    public boolean isLocalFirstEnabled() {
        return localStorageAdapter != null && localStorageAdapter.properties().enabled();
    }

    @Override
    public boolean isLocalSourceFilePhysicallyAccessible(String relativePath) {
        if (!isLocalFirstEnabled() || relativePath == null || relativePath.isBlank()) {
            return false;
        }
        try {
            String normalized = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
            Path resolved = localStorageAdapter.resolveConfinedRelativeFile(normalized);
            return Files.isRegularFile(resolved, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(resolved)
                    && Files.isReadable(resolved);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    @Override
    public List<LocalSourceFileCandidateDTO> listLocalSources(LocalSourceMediaFilter filter) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        return adapter.listCandidates(filter);
    }

    @Override
    public LocalVideoSourceProbeDTO probeLocalVideoSource(String relativePath) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("probeLocalVideoSource");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedVideoFilename(filename)) {
            throw new IllegalArgumentException("Chỉ chấp nhận tệp video định dạng .mp4: " + filename);
        }

        VerifiedFileSnapshot snapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        LocalVideoSourceProbeDTO probeDto = buildVideoProbeDtoForSnapshot(snapshot, filename);
        verifyFileSnapshotUnchanged(adapter, snapshot, "kiểm tra thông số video");
        return probeDto;
    }

    private LocalVideoSourceProbeDTO buildVideoProbeDtoForSnapshot(VerifiedFileSnapshot snapshot, String filename) {
        HlsLadderPlanner.ProbedVideoSource probed = invokeVideoProbe(snapshot.realPath(), snapshot.normalizedRelativePath());
        return buildVideoProbeDtoFromProbed(snapshot, filename, probed);
    }

    private LocalVideoSourceProbeDTO buildVideoProbeDtoFromProbed(
            VerifiedFileSnapshot snapshot,
            String filename,
            HlsLadderPlanner.ProbedVideoSource probed
    ) {

        List<LocalVideoTierPreviewDTO> eligibleTiers;
        boolean eligible;
        String rejectionReason;
        try {
            HlsLadderPlanner.HlsPackagingPlan plan = ladderPlanner.planVideoOnly(
                    probed,
                    DEFAULT_SEGMENT_DURATION_SECONDS,
                    HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                    HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT
            );
            eligibleTiers = plan.videoTiers().stream()
                    .map(t -> new LocalVideoTierPreviewDTO(
                            t.label(),
                            formatTierDisplayLabel(t),
                            t.width(),
                            t.height(),
                            t.crf(),
                            t.maxrateKbps()
                    ))
                    .toList();
            eligible = !eligibleTiers.isEmpty();
            rejectionReason = null;
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            eligibleTiers = List.of();
            eligible = false;
            rejectionReason = ex.getMessage();
        }

        Double effectiveFrameRate = (Double.isFinite(probed.effectiveFps()) && probed.effectiveFps() > 0.0)
                ? probed.effectiveFps()
                : null;
        return new LocalVideoSourceProbeDTO(
                snapshot.normalizedRelativePath(),
                filename,
                snapshot.sizeBytes(),
                probed.rawWidth(),
                probed.rawHeight(),
                probed.displayWidth(),
                probed.displayHeight(),
                probed.durationSeconds(),
                probed.videoCodec(),
                probed.hasAudio(),
                probed.audioStreamCount(),
                probed.audioCodec(),
                probed.audioChannels(),
                probed.audioSampleRateHz(),
                probed.audioLanguage(),
                eligibleTiers,
                eligible,
                rejectionReason,
                snapshot.toFingerprintDto(),
                effectiveFrameRate
        );
    }

    @Override
    public LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath) {
        return probeLocalAudioSource(relativePath, null);
    }

    @Override
    public LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath, Double targetVideoDurationSeconds) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("probeLocalAudioSource");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        Path realFile = adapter.resolveConfinedRelativeFile(normalizedRelative);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedAudioFilename(filename)) {
            throw new IllegalArgumentException(
                    "Định dạng tệp âm thanh không được hỗ trợ (" + filename
                            + "). Các định dạng Local-First được hỗ trợ: .m4a, .aac, .mp3, .wav, .flac, .ogg, .opus, .mp4."
            );
        }

        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        FfprobeMediaSourceProbe.ProbedAudioSource probed = invokeAudioProbe(beforeSnapshot.realPath(), normalizedRelative);
        validateAudioCompatibilityWithPlanner(probed, targetVideoDurationSeconds, normalizedRelative);
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra tệp âm thanh");

        return new LocalAudioSourceProbeDTO(
                normalizedRelative,
                filename,
                beforeSnapshot.sizeBytes(),
                probed.audioCodec(),
                probed.channels(),
                probed.sampleRateHz(),
                probed.durationSeconds(),
                probed.language(),
                probed.hasVideoStream(),
                beforeSnapshot.toFingerprintDto()
        );
    }

    @Override
    public RegisteredLocalSourceDTO registerLocalVideoSource(String relativePath, String clientTag) {
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath,
                clientTag,
                false,
                null,
                null
        ).video();
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath,
                videoClientTag,
                includeEmbeddedAudio,
                embeddedAudioVisibility,
                embeddedAudioClientTag,
                null
        );
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerLocalVideoWithOptionalEmbeddedAudio");

        MediaVisibility domainAudioVisibility = null;
        if (includeEmbeddedAudio) {
            Objects.requireNonNull(embeddedAudioVisibility, "embeddedAudioVisibility cannot be null when includeEmbeddedAudio is true.");
            domainAudioVisibility = toDomainVisibility(embeddedAudioVisibility);
        }

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedVideoFilename(filename)) {
            throw new IllegalArgumentException("Chỉ chấp nhận tệp video định dạng .mp4: " + filename);
        }

        // STEP 1: Capture authoritative server-side physical snapshot (realPath, fileKey, size, mtime)
        // strictly outside any DB transaction, and fail closed if the file changed since Phase 1B probing.
        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        if (expectedSourceFingerprint != null) {
            verifyExpectedFingerprintMatches(beforeSnapshot, expectedSourceFingerprint);
        }

        // STEP 2: Single combined ffprobe subprocess for both video and optional embedded audio (MS08-NEXT05-06 I/O)
        FfprobeMediaSourceProbe.CombinedMediaSourceProbe combined =
                invokeCombinedProbe(beforeSnapshot.realPath(), beforeSnapshot.normalizedRelativePath());
        LocalVideoSourceProbeDTO probe = buildVideoProbeDtoFromProbed(beforeSnapshot, filename, combined.video());
        if (!probe.eligibleForThreeRenditionPolicy()) {
            throw new UnsupportedHlsSourceMediaException(
                    "Nguồn video không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probe.policyRejectionReason() != null ? probe.policyRejectionReason() : "Độ phân giải dưới 720p hoặc không hỗ trợ.")
            );
        }

        String audioMime = null;
        if (includeEmbeddedAudio) {
            if (!probe.hasEmbeddedAudio() || combined.primaryAudioOrNull() == null) {
                throw new UnsupportedHlsSourceMediaException(
                        "Tệp video nguồn '" + probe.relativePath() + "' không có luồng âm thanh nhúng hợp lệ."
                );
            }
            Double targetVideoDuration = (Double.isFinite(probe.durationSeconds()) && probe.durationSeconds() > 0.0)
                    ? probe.durationSeconds()
                    : null;
            validateAudioCompatibilityWithPlanner(combined.primaryAudioOrNull(), targetVideoDuration, probe.relativePath());
            audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(probe.filename());
        }
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra thông số nguồn trước khi đăng ký");

        // STEP 3: Single streaming SHA-256 pass over the verified unchanged local file (AUD-15 / CP03-R1)
        ContentHash contentHash = sourceFileHasher.computeSha256(
                beforeSnapshot.realPath(), beforeSnapshot.sizeBytes(), beforeSnapshot.normalizedRelativePath()
        );
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra mã băm SHA-256");

        // STEP 4: Persist VIDEO (and optionally embedded AUDIO reusing the same verified hash) in one short DB TX
        final MediaVisibility finalAudioVisibility = domainAudioVisibility;
        final String finalAudioMime = audioMime;
        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(status -> persistVideoAndOptionalEmbeddedAudio(
                    videoClientTag,
                    includeEmbeddedAudio,
                    finalAudioVisibility,
                    embeddedAudioClientTag,
                    finalAudioMime,
                    probe,
                    beforeSnapshot.sizeBytes(),
                    contentHash
            ));
        }
        return persistVideoAndOptionalEmbeddedAudio(
                videoClientTag,
                includeEmbeddedAudio,
                finalAudioVisibility,
                embeddedAudioClientTag,
                finalAudioMime,
                probe,
                beforeSnapshot.sizeBytes(),
                contentHash
        );
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
            UUID preallocatedVideoAssetId,
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            UUID preallocatedEmbeddedAudioAssetId,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
                preallocatedVideoAssetId,
                relativePath,
                videoClientTag,
                includeEmbeddedAudio,
                preallocatedEmbeddedAudioAssetId,
                embeddedAudioVisibility,
                embeddedAudioClientTag,
                expectedSourceFingerprint,
                null
        );
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
            UUID preallocatedVideoAssetId,
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            UUID preallocatedEmbeddedAudioAssetId,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        Objects.requireNonNull(preallocatedVideoAssetId, "preallocatedVideoAssetId cannot be null.");
        if (includeEmbeddedAudio) {
            Objects.requireNonNull(
                    preallocatedEmbeddedAudioAssetId,
                    "preallocatedEmbeddedAudioAssetId cannot be null when includeEmbeddedAudio is true."
            );
            if (preallocatedVideoAssetId.equals(preallocatedEmbeddedAudioAssetId)) {
                throw new IllegalArgumentException("preallocatedVideoAssetId and preallocatedEmbeddedAudioAssetId must be distinct.");
            }
        }
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerLocalVideoWithOptionalEmbeddedAudioIdempotent");

        MediaVisibility domainAudioVisibility = null;
        if (includeEmbeddedAudio) {
            Objects.requireNonNull(embeddedAudioVisibility, "embeddedAudioVisibility cannot be null when includeEmbeddedAudio is true.");
            domainAudioVisibility = toDomainVisibility(embeddedAudioVisibility);
        }

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedVideoFilename(filename)) {
            throw new IllegalArgumentException("Chỉ chấp nhận tệp video định dạng .mp4: " + filename);
        }

        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        if (expectedSourceFingerprint != null) {
            verifyExpectedFingerprintMatches(beforeSnapshot, expectedSourceFingerprint);
        }

        FfprobeMediaSourceProbe.CombinedMediaSourceProbe combined =
                invokeCombinedProbe(beforeSnapshot.realPath(), beforeSnapshot.normalizedRelativePath());
        LocalVideoSourceProbeDTO probe = buildVideoProbeDtoFromProbed(beforeSnapshot, filename, combined.video());
        if (!probe.eligibleForThreeRenditionPolicy()) {
            throw new UnsupportedHlsSourceMediaException(
                    "Nguồn video không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probe.policyRejectionReason() != null ? probe.policyRejectionReason() : "Độ phân giải dưới 720p hoặc không hỗ trợ.")
            );
        }
        invokeProgressHeartbeat(progressHeartbeat);

        String audioMime = null;
        if (includeEmbeddedAudio) {
            if (!probe.hasEmbeddedAudio() || combined.primaryAudioOrNull() == null) {
                throw new UnsupportedHlsSourceMediaException(
                        "Tệp video nguồn '" + probe.relativePath() + "' không có luồng âm thanh nhúng hợp lệ."
                );
            }
            Double targetVideoDuration = (Double.isFinite(probe.durationSeconds()) && probe.durationSeconds() > 0.0)
                    ? probe.durationSeconds()
                    : null;
            validateAudioCompatibilityWithPlanner(combined.primaryAudioOrNull(), targetVideoDuration, probe.relativePath());
            audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(probe.filename());
        }
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra thông số nguồn trước khi đăng ký");
        invokeProgressHeartbeat(progressHeartbeat);

        // Single streaming SHA-256 pass reused for both video and embedded original audio (CP-03 AUD-21)
        ContentHash contentHash = sourceFileHasher.computeSha256(
                beforeSnapshot.realPath(), beforeSnapshot.sizeBytes(), beforeSnapshot.normalizedRelativePath(), progressHeartbeat
        );
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra mã băm SHA-256");
        invokeProgressHeartbeat(progressHeartbeat);

        RegisteredLocalSourceDTO video = persistRegisteredLocalSourceIdempotent(
                preallocatedVideoAssetId,
                MediaType.VIDEO,
                MediaVisibility.PRIVATE,
                videoClientTag,
                probe.relativePath(),
                probe.filename(),
                MimeType.of("video/mp4"),
                beforeSnapshot.sizeBytes(),
                contentHash
        );
        RegisteredLocalSourceDTO embeddedAudio = null;
        if (includeEmbeddedAudio) {
            embeddedAudio = persistRegisteredLocalSourceIdempotent(
                    preallocatedEmbeddedAudioAssetId,
                    MediaType.AUDIO,
                    domainAudioVisibility,
                    embeddedAudioClientTag,
                    probe.relativePath(),
                    probe.filename(),
                    MimeType.of(audioMime),
                    beforeSnapshot.sizeBytes(),
                    contentHash
            );
        }
        return new RegisteredLocalVideoAndEmbeddedAudioDTO(video, embeddedAudio, probe);
    }

    @Override
    public RegisteredLocalSourceDTO registerLocalAudioSourceIdempotent(
            UUID preallocatedAudioAssetId,
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        return registerLocalAudioSourceIdempotent(
                preallocatedAudioAssetId,
                relativePath,
                visibility,
                clientTag,
                expectedSourceFingerprint,
                null
        );
    }

    @Override
    public RegisteredLocalSourceDTO registerLocalAudioSourceIdempotent(
            UUID preallocatedAudioAssetId,
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        Objects.requireNonNull(preallocatedAudioAssetId, "preallocatedAudioAssetId cannot be null.");
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerLocalAudioSourceIdempotent");

        Objects.requireNonNull(visibility, "visibility cannot be null.");
        MediaVisibility domainVisibility = toDomainVisibility(visibility);

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedAudioFilename(filename)) {
            throw new IllegalArgumentException(
                    "Định dạng tệp âm thanh không được hỗ trợ (" + filename
                            + "). Các định dạng Local-First được hỗ trợ: .m4a, .aac, .mp3, .wav, .flac, .ogg, .opus, .mp4."
            );
        }
        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        if (expectedSourceFingerprint != null) {
            verifyExpectedFingerprintMatches(beforeSnapshot, expectedSourceFingerprint);
        }
        FfprobeMediaSourceProbe.ProbedAudioSource probed = invokeAudioProbe(beforeSnapshot.realPath(), normalizedRelative);
        validateAudioCompatibilityWithPlanner(probed, null, normalizedRelative);
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra tệp âm thanh trước khi đăng ký");
        invokeProgressHeartbeat(progressHeartbeat);

        String audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(filename);
        ContentHash contentHash = sourceFileHasher.computeSha256(
                beforeSnapshot.realPath(), beforeSnapshot.sizeBytes(), normalizedRelative, progressHeartbeat
        );
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra mã băm SHA-256 âm thanh");
        invokeProgressHeartbeat(progressHeartbeat);

        return persistRegisteredLocalSourceIdempotent(
                preallocatedAudioAssetId,
                MediaType.AUDIO,
                domainVisibility,
                clientTag,
                normalizedRelative,
                filename,
                MimeType.of(audioMime),
                beforeSnapshot.sizeBytes(),
                contentHash
        );
    }

    private RegisteredLocalSourceDTO persistRegisteredLocalSourceIdempotent(
            UUID preallocatedAssetId,
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash
    ) {
        try {
            if (requiresNewTransactionTemplate != null) {
                return requiresNewTransactionTemplate.execute(status ->
                        doPersistOrVerifyPreallocatedLocalSource(
                                preallocatedAssetId,
                                mediaType,
                                visibility,
                                clientTag,
                                normalizedRelativePath,
                                originalFilename,
                                mimeType,
                                sizeBytes,
                                contentHash
                        )
                );
            }
            return doPersistOrVerifyPreallocatedLocalSource(
                    preallocatedAssetId,
                    mediaType,
                    visibility,
                    clientTag,
                    normalizedRelativePath,
                    originalFilename,
                    mimeType,
                    sizeBytes,
                    contentHash
            );
        } catch (DataIntegrityViolationException raceEx) {
            // Reconcile strictly OUTSIDE the rolled-back REQUIRES_NEW transaction.
            if (readOnlyTransactionTemplate != null) {
                return readOnlyTransactionTemplate.execute(status ->
                        verifyPreexistingRegisteredLocalSource(
                                preallocatedAssetId,
                                mediaType,
                                visibility,
                                clientTag,
                                normalizedRelativePath,
                                originalFilename,
                                mimeType,
                                sizeBytes,
                                contentHash
                        )
                );
            }
            return verifyPreexistingRegisteredLocalSource(
                    preallocatedAssetId,
                    mediaType,
                    visibility,
                    clientTag,
                    normalizedRelativePath,
                    originalFilename,
                    mimeType,
                    sizeBytes,
                    contentHash
            );
        }
    }

    private RegisteredLocalSourceDTO doPersistOrVerifyPreallocatedLocalSource(
            UUID preallocatedAssetId,
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash
    ) {
        Optional<MediaAsset> existingOpt = mediaAssetRepositoryPort.findByIdForUpdate(preallocatedAssetId);
        if (existingOpt.isPresent()) {
            return verifyExistingMediaAssetMatches(
                    existingOpt.get(),
                    preallocatedAssetId,
                    mediaType,
                    visibility,
                    clientTag,
                    normalizedRelativePath,
                    originalFilename,
                    mimeType,
                    sizeBytes,
                    contentHash
            );
        }

        UUID versionId = UUID.randomUUID();
        Instant now = clockPort.now();
        StorageKey storageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(
                preallocatedAssetId, normalizedRelativePath
        );
        StorageLocation location = StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, storageKey);

        MediaAsset asset = MediaAsset.registerInitial(preallocatedAssetId, mediaType, visibility, clientTag, now);
        MediaAssetVersion version = MediaAssetVersion.create(
                versionId,
                preallocatedAssetId,
                1,
                location,
                null,
                contentHash,
                ContentHashStatus.SERVER_COMPUTED,
                mimeType,
                sizeBytes,
                originalFilename,
                now
        ).withSourceStorageRootId(defaultStorageRootId);

        mediaAssetRepositoryPort.save(asset);
        mediaAssetVersionRepositoryPort.save(version);

        return new RegisteredLocalSourceDTO(
                preallocatedAssetId,
                1,
                toMediaTypeDto(mediaType),
                toVisibilityDto(visibility),
                originalFilename,
                normalizedRelativePath,
                sizeBytes,
                contentHash.value(),
                mimeType.value()
        );
    }

    private RegisteredLocalSourceDTO verifyPreexistingRegisteredLocalSource(
            UUID preallocatedAssetId,
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash
    ) {
        MediaAsset existing = mediaAssetRepositoryPort.findById(preallocatedAssetId)
                .orElseThrow(() -> new MediaLocalFirstRegistrationMetadataConflictException(
                        preallocatedAssetId,
                        "Xung đột đăng ký tài sản Media [" + preallocatedAssetId + "] nhưng không tìm thấy bản ghi tồn tại."
                ));
        return verifyExistingMediaAssetMatches(
                existing,
                preallocatedAssetId,
                mediaType,
                visibility,
                clientTag,
                normalizedRelativePath,
                originalFilename,
                mimeType,
                sizeBytes,
                contentHash
        );
    }

    private RegisteredLocalSourceDTO verifyExistingMediaAssetMatches(
            MediaAsset existing,
            UUID preallocatedAssetId,
            MediaType expectedMediaType,
            MediaVisibility expectedVisibility,
            String expectedClientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType expectedMimeType,
            long expectedSizeBytes,
            ContentHash expectedContentHash
    ) {
        if (existing.getStatus() != MediaAssetStatus.ACTIVE
                || existing.getMediaType() != expectedMediaType
                || existing.getVisibility() != expectedVisibility
                || existing.getCurrentVersionNumber() != 1
                || !Objects.equals(existing.getClientTag(), expectedClientTag)) {
            throw new MediaLocalFirstRegistrationMetadataConflictException(
                    preallocatedAssetId,
                    "Tài sản Media [" + preallocatedAssetId + "] đã tồn tại với siêu dữ liệu không khớp (status="
                            + existing.getStatus() + ", type=" + existing.getMediaType()
                            + ", visibility=" + existing.getVisibility()
                            + ", version=" + existing.getCurrentVersionNumber()
                            + ", clientTag=" + existing.getClientTag() + ")."
            );
        }
        MediaAssetVersion v1 = mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(preallocatedAssetId, 1)
                .orElseThrow(() -> new MediaLocalFirstRegistrationMetadataConflictException(
                        preallocatedAssetId,
                        "Tài sản Media [" + preallocatedAssetId + "] tồn tại nhưng thiếu phiên bản v1."
                ));
        StorageKey expectedKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(
                preallocatedAssetId, normalizedRelativePath
        );
        if (!LocalFirstSourceStorageAdapter.PROVIDER_ID.equals(v1.getStorageLocation().providerId())
                || !expectedKey.equals(v1.getStorageLocation().key())
                || v1.getSizeBytes() != expectedSizeBytes
                || !expectedContentHash.equals(v1.getContentHash())
                || !expectedMimeType.equals(v1.getMimeType())) {
            throw new MediaLocalFirstRegistrationMetadataConflictException(
                    preallocatedAssetId,
                    "Phiên bản v1 của tài sản Media [" + preallocatedAssetId
                            + "] không khớp tệp nguồn, kích thước hoặc mã băm SHA-256 đã xác minh."
            );
        }
        return new RegisteredLocalSourceDTO(
                preallocatedAssetId,
                1,
                toMediaTypeDto(expectedMediaType),
                toVisibilityDto(expectedVisibility),
                originalFilename,
                normalizedRelativePath,
                expectedSizeBytes,
                expectedContentHash.value(),
                expectedMimeType.value()
        );
    }

    @Override
    public RegisteredLocalSourceDTO registerLocalAudioSource(
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag
    ) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerLocalAudioSource");

        Objects.requireNonNull(visibility, "visibility cannot be null.");
        MediaVisibility domainVisibility = toDomainVisibility(visibility);

        // STEP 1: Capture snapshot, probe & validate decodable audio stream, and hash file OUTSIDE any DB TX
        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedAudioFilename(filename)) {
            throw new IllegalArgumentException(
                    "Định dạng tệp âm thanh không được hỗ trợ (" + filename
                            + "). Các định dạng Local-First được hỗ trợ: .m4a, .aac, .mp3, .wav, .flac, .ogg, .opus, .mp4."
            );
        }
        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        FfprobeMediaSourceProbe.ProbedAudioSource probed = invokeAudioProbe(beforeSnapshot.realPath(), normalizedRelative);
        validateAudioCompatibilityWithPlanner(probed, null, normalizedRelative);
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra tệp âm thanh trước khi đăng ký");

        String audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(filename);
        ContentHash contentHash = sourceFileHasher.computeSha256(
                beforeSnapshot.realPath(), beforeSnapshot.sizeBytes(), normalizedRelative
        );
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "kiểm tra mã băm SHA-256 âm thanh");

        // STEP 2: Persist MediaAsset + MediaAssetVersion in short DB TX
        // Note: local-source assets are ALWAYS blocked from /media/assets/{id}/content regardless of visibility.
        return persistRegisteredLocalSource(
                MediaType.AUDIO,
                domainVisibility,
                clientTag,
                normalizedRelative,
                filename,
                MimeType.of(audioMime),
                beforeSnapshot.sizeBytes(),
                contentHash
        );
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<LocalFirstAssetInfoDTO> inspectLocalFirstAsset(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return Optional.empty();
        }
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findById(mediaAssetId);
        if (assetOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAsset asset = assetOpt.get();
        if (asset.getCurrentVersionNumber() < 1) {
            return Optional.empty();
        }
        Optional<MediaAssetVersion> versionOpt = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(mediaAssetId, asset.getCurrentVersionNumber());
        if (versionOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetVersion version = versionOpt.get();
        if (!LocalFirstSourceStorageAdapter.PROVIDER_ID.equals(version.getStorageLocation().providerId())) {
            return Optional.empty();
        }
        String relativePath = null;
        try {
            relativePath = LocalFirstSourceStorageAdapter.extractRelativePathFromStorageKey(
                    version.getStorageLocation().key()
            );
        } catch (IllegalArgumentException ignored) {
            // Preserve non-throwing inspection even if key format is unexpected
        }
        boolean physicallyAccessible = relativePath != null && !relativePath.isBlank()
                && isLocalSourceFilePhysicallyAccessible(relativePath);
        return Optional.of(new LocalFirstAssetInfoDTO(
                asset.getId(),
                toMediaTypeDto(asset.getMediaType()),
                toStatusDto(asset.getStatus()),
                toVisibilityDto(asset.getVisibility()),
                asset.getCurrentVersionNumber(),
                asset.getClientTag(),
                version.getOriginalFilename(),
                relativePath,
                version.getSizeBytes(),
                version.getMimeType().value(),
                version.getContentHash() != null ? version.getContentHash().value() : null,
                physicallyAccessible,
                version.getSourceStorageRootId()
        ));
    }

    @Override
    @Transactional
    public RelocatedLocalSourceDTO relocateLocalSourceVersion(
            UUID mediaAssetId,
            String verifiedSha256,
            long expectedSizeBytes,
            String newStorageRootId,
            String newRelativePath
    ) {
        Objects.requireNonNull(mediaAssetId, "mediaAssetId cannot be null.");
        if (verifiedSha256 == null || !verifiedSha256.trim().toLowerCase(Locale.ROOT).matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException("Mã SHA-256 đã xác minh không hợp lệ để chuyển nguồn.");
        }
        if (expectedSizeBytes <= 0L) {
            throw new IllegalArgumentException("Kích thước tệp nguồn phải dương.");
        }
        String normalizedRoot = HlsWorkerSourceLocalityFilter.normalizeStorageRootId(newStorageRootId);
        if (normalizedRoot == null) {
            throw new IllegalArgumentException("Mã kho nguồn đích (storageRootId) không hợp lệ.");
        }
        String normalizedRelPath = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(newRelativePath);
        String expectedShaLower = verifiedSha256.trim().toLowerCase(Locale.ROOT);

        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(mediaAssetId)
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy MediaAsset để chuyển nguồn: " + mediaAssetId));
        if (asset.getStatus() != MediaAssetStatus.ACTIVE) {
            throw new IllegalStateException("MediaAsset [" + mediaAssetId + "] không ở trạng thái ACTIVE.");
        }
        if (asset.getCurrentVersionNumber() < 1) {
            throw new IllegalStateException("MediaAsset [" + mediaAssetId + "] chưa có phiên bản nguồn hợp lệ.");
        }
        MediaAssetVersion version = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(mediaAssetId, asset.getCurrentVersionNumber())
                .orElseThrow(() -> new IllegalStateException("Không tìm thấy phiên bản hiện tại của MediaAsset [" + mediaAssetId + "]."));

        if (!LocalFirstSourceStorageAdapter.PROVIDER_ID.equals(version.getStorageLocation().providerId())) {
            throw new IllegalStateException("Chỉ hỗ trợ chuyển nguồn cho tài sản local-source.");
        }
        if (version.getContentHash() == null
                || !expectedShaLower.equalsIgnoreCase(version.getContentHash().value())
                || version.getSizeBytes() != expectedSizeBytes) {
            throw new IllegalStateException(
                    "RELOCATION_HASH_MISMATCH: Tệp mới không trùng mã SHA-256 hoặc kích thước với nguồn đang gắn — cần xác nhận thay thế rõ ràng."
            );
        }

        String newStorageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(mediaAssetId, normalizedRelPath).value();
        String previousRoot = version.getSourceStorageRootId();
        boolean unchanged = normalizedRoot.equalsIgnoreCase(previousRoot != null ? previousRoot : HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID)
                && newStorageKey.equals(version.getStorageLocation().key().value());
        if (!unchanged) {
            boolean updated = mediaAssetVersionRepositoryPort.relocateVerifiedLocalSourceLocation(
                    version.getId(),
                    mediaAssetId,
                    version.getVersionNumber(),
                    LocalFirstSourceStorageAdapter.PROVIDER_ID.value(),
                    version.getContentHash().value(),
                    expectedSizeBytes,
                    normalizedRoot,
                    newStorageKey
            );
            if (!updated) {
                throw new IllegalStateException("Không thể cập nhật vị trí nguồn đồng thời cho MediaAsset [" + mediaAssetId + "].");
            }
        }

        int reboundPending = 0;
        MediaVideoPackagingJobRepositoryPort jobRepo = this.packagingJobRepositoryPortOrNull;
        if (jobRepo != null) {
            reboundPending = jobRepo.rebindUnleasedPendingJobsStorageRoot(
                    version.getId(),
                    normalizedRoot,
                    clockPort.now()
            );
        }
        return new RelocatedLocalSourceDTO(
                mediaAssetId,
                version.getId(),
                version.getVersionNumber(),
                previousRoot,
                normalizedRoot,
                normalizedRelPath,
                reboundPending
        );
    }

    @Override
    public String computeLocalSourceContentHash(String relativePath) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("computeLocalSourceContentHash");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        VerifiedFileSnapshot beforeSnapshot = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        ContentHash hash = sourceFileHasher.computeSha256(
                beforeSnapshot.realPath(), beforeSnapshot.sizeBytes(), normalizedRelative
        );
        verifyFileSnapshotUnchanged(adapter, beforeSnapshot, "tính mã băm SHA-256");
        return hash.value();
    }

    /**
     * Authoritative Media-internal registration for sources already probed and SHA-256 hashed
     * by {@code WorkerSourceIntakeProcessor} (FIX-06: eliminates duplicate ffprobe &amp; SHA-256 passes).
     *
     * <p>Never exposed to external HTTP controllers. For externally mutable Worker-library files,
     * verifies file attributes remain unchanged and re-computes full SHA-256 if any mutation occurred.
     */
    public RegisteredLocalVideoAndEmbeddedAudioDTO registerPreVerifiedWorkerIntakeSource(
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            String verifiedSha256,
            long expectedSizeBytes,
            String sourceStorageRootId,
            boolean immutableManagedUpload,
            Instant expectedLastModifiedAt,
            String expectedFileKeySignature,
            FfprobeMediaSourceProbe.CombinedMediaSourceProbe combinedProbe
    ) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerPreVerifiedWorkerIntakeSource");
        Objects.requireNonNull(combinedProbe, "combinedProbe cannot be null.");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        String filename = extractFilename(normalizedRelative);
        VerifiedFileSnapshot current = captureVerifiedFileSnapshot(adapter, normalizedRelative);
        if (current.sizeBytes() != expectedSizeBytes) {
            throw new StorageException("Kích thước tệp nguồn đã thay đổi trước khi đăng ký: " + normalizedRelative);
        }

        ContentHash effectiveHash = ContentHash.of(verifiedSha256);
        if (!immutableManagedUpload) {
            Instant curMod = current.lastModifiedTime() != null ? current.lastModifiedTime().toInstant() : null;
            String curKey = current.fileKey() != null ? String.valueOf(current.fileKey()) : null;
            boolean statChanged = !Objects.equals(expectedLastModifiedAt, curMod)
                    || ((expectedFileKeySignature != null || curKey != null) && !Objects.equals(expectedFileKeySignature, curKey));
            if (statChanged) {
                effectiveHash = sourceFileHasher.computeSha256(current.realPath(), current.sizeBytes(), normalizedRelative);
                verifyFileSnapshotUnchanged(adapter, current, "xác minh lại SHA-256 tệp thư viện");
            }
        }

        LocalVideoSourceProbeDTO probeDto = buildVideoProbeDtoFromProbed(current, filename, combinedProbe.video());
        if (!probeDto.eligibleForThreeRenditionPolicy()) {
            throw new UnsupportedHlsSourceMediaException(
                    "Nguồn video không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probeDto.policyRejectionReason() != null ? probeDto.policyRejectionReason() : "Không hỗ trợ.")
            );
        }

        boolean attachEmbedded = includeEmbeddedAudio && probeDto.hasEmbeddedAudio() && combinedProbe.primaryAudioOrNull() != null;
        String audioMime = null;
        MediaVisibility domainAudioVis = null;
        if (attachEmbedded) {
            Double targetDur = (Double.isFinite(probeDto.durationSeconds()) && probeDto.durationSeconds() > 0.0)
                    ? probeDto.durationSeconds() : null;
            validateAudioCompatibilityWithPlanner(combinedProbe.primaryAudioOrNull(), targetDur, normalizedRelative);
            audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(filename);
            domainAudioVis = toDomainVisibility(embeddedAudioVisibility != null ? embeddedAudioVisibility : MediaVisibilityDTO.PUBLIC);
        }

        String effectiveRoot = HlsWorkerSourceLocalityFilter.normalizeStorageRootId(sourceStorageRootId);
        if (effectiveRoot == null) {
            effectiveRoot = defaultStorageRootId;
        }
        final ContentHash finalHash = effectiveHash;
        final String finalRoot = effectiveRoot;
        final boolean finalAttachEmbedded = attachEmbedded;
        final MediaVisibility finalAudioVis = domainAudioVis;
        final String finalAudioMime = audioMime;

        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(s -> persistPreVerifiedAssetsInTx(
                    videoClientTag, finalAttachEmbedded, finalAudioVis, embeddedAudioClientTag, finalAudioMime,
                    probeDto, current.sizeBytes(), finalHash, finalRoot
            ));
        }
        return persistPreVerifiedAssetsInTx(
                videoClientTag, finalAttachEmbedded, finalAudioVis, embeddedAudioClientTag, finalAudioMime,
                probeDto, current.sizeBytes(), finalHash, finalRoot
        );
    }

    private RegisteredLocalVideoAndEmbeddedAudioDTO persistPreVerifiedAssetsInTx(
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibility embeddedAudioVisibility,
            String embeddedAudioClientTag,
            String embeddedAudioMime,
            LocalVideoSourceProbeDTO verifiedProbe,
            long sizeBytes,
            ContentHash contentHash,
            String storageRootId
    ) {
        RegisteredLocalSourceDTO video = doPersistRegisteredLocalSourceWithRoot(
                MediaType.VIDEO, MediaVisibility.PRIVATE, videoClientTag,
                verifiedProbe.relativePath(), verifiedProbe.filename(), MimeType.of("video/mp4"),
                sizeBytes, contentHash, storageRootId
        );
        RegisteredLocalSourceDTO embeddedAudio = null;
        if (includeEmbeddedAudio) {
            embeddedAudio = doPersistRegisteredLocalSourceWithRoot(
                    MediaType.AUDIO, embeddedAudioVisibility, embeddedAudioClientTag,
                    verifiedProbe.relativePath(), verifiedProbe.filename(), MimeType.of(embeddedAudioMime),
                    sizeBytes, contentHash, storageRootId
            );
        }
        return new RegisteredLocalVideoAndEmbeddedAudioDTO(video, embeddedAudio, verifiedProbe);
    }

    private RegisteredLocalSourceDTO doPersistRegisteredLocalSourceWithRoot(
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash,
            String storageRootId
    ) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = clockPort.now();
        StorageKey storageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(assetId, normalizedRelativePath);
        StorageLocation location = StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, storageKey);
        MediaAsset asset = MediaAsset.registerInitial(assetId, mediaType, visibility, clientTag, now);
        MediaAssetVersion version = MediaAssetVersion.create(
                versionId, assetId, 1, location, null, contentHash,
                ContentHashStatus.SERVER_COMPUTED, mimeType, sizeBytes, originalFilename, now
        ).withSourceStorageRootId(storageRootId);
        mediaAssetRepositoryPort.save(asset);
        mediaAssetVersionRepositoryPort.save(version);
        return new RegisteredLocalSourceDTO(
                assetId, 1, toMediaTypeDto(mediaType), toVisibilityDto(visibility),
                originalFilename, normalizedRelativePath, sizeBytes, contentHash.value(), mimeType.value()
        );
    }

    private RegisteredLocalVideoAndEmbeddedAudioDTO persistVideoAndOptionalEmbeddedAudio(
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibility embeddedAudioVisibility,
            String embeddedAudioClientTag,
            String embeddedAudioMime,
            LocalVideoSourceProbeDTO verifiedProbe,
            long sizeBytes,
            ContentHash contentHash
    ) {
        RegisteredLocalSourceDTO video = doPersistRegisteredLocalSource(
                MediaType.VIDEO,
                MediaVisibility.PRIVATE,
                videoClientTag,
                verifiedProbe.relativePath(),
                verifiedProbe.filename(),
                MimeType.of("video/mp4"),
                sizeBytes,
                contentHash
        );
        RegisteredLocalSourceDTO embeddedAudio = null;
        if (includeEmbeddedAudio) {
            embeddedAudio = doPersistRegisteredLocalSource(
                    MediaType.AUDIO,
                    embeddedAudioVisibility,
                    embeddedAudioClientTag,
                    verifiedProbe.relativePath(),
                    verifiedProbe.filename(),
                    MimeType.of(embeddedAudioMime),
                    sizeBytes,
                    contentHash
            );
        }
        return new RegisteredLocalVideoAndEmbeddedAudioDTO(video, embeddedAudio, verifiedProbe);
    }

    private void validateAudioCompatibilityWithPlanner(
            FfprobeMediaSourceProbe.ProbedAudioSource probed,
            Double targetVideoDurationSeconds,
            String normalizedRelative
    ) {
        try {
            ladderPlanner.planAudioOnly(
                    probed,
                    DEFAULT_SEGMENT_DURATION_SECONDS,
                    targetVideoDurationSeconds,
                    HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS
            );
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            throw new UnsupportedHlsSourceMediaException(
                    formatVietnameseAudioValidationError(probed, targetVideoDurationSeconds, normalizedRelative, ex),
                    ex
            );
        }
    }

    private static String formatVietnameseAudioValidationError(
            FfprobeMediaSourceProbe.ProbedAudioSource probed,
            Double targetVideoDurationSeconds,
            String normalizedRelative,
            HlsLadderPlanner.UnsupportedHlsSourceException ex
    ) {
        String rawMsg = ex.getMessage() != null ? ex.getMessage() : "";
        if (rawMsg.contains("diverges from target video duration") && targetVideoDurationSeconds != null) {
            double drift = Math.abs(probed.durationSeconds() - targetVideoDurationSeconds);
            return String.format(
                    Locale.ROOT,
                    "Thời lượng tệp âm thanh '%s' (%.1fs) lệch quá mức cho phép so với video gốc (%.1fs; độ lệch %.1fs > tối đa %.1fs). Vui lòng kiểm tra lại đúng tệp âm thanh của tập phim.",
                    normalizedRelative,
                    probed.durationSeconds(),
                    targetVideoDurationSeconds,
                    drift,
                    HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS
            );
        }
        if (rawMsg.contains("start timestamp")) {
            return String.format(
                    Locale.ROOT,
                    "Mốc bắt đầu của tệp âm thanh '%s' (%.2fs) nằm ngoài phạm vi đồng bộ cho phép [-0.05s, +0.25s]. Vui lòng căn chỉnh lại thời gian bắt đầu trước khi gắn.",
                    normalizedRelative,
                    probed.startTimeSeconds()
            );
        }
        if (rawMsg.contains("Unsupported source audio codec")) {
            return "Codec âm thanh '" + (probed.audioCodec() != null ? probed.audioCodec() : "unknown")
                    + "' của tệp '" + normalizedRelative
                    + "' không được hỗ trợ để đóng gói HLS (hỗ trợ: AAC, MP3, FLAC, ALAC, Opus, Vorbis, AC3/EAC3, MP2, PCM).";
        }
        if (rawMsg.contains("Unsupported source container format") || rawMsg.contains("Missing source container format_name")) {
            return "Định dạng container của tệp âm thanh '" + normalizedRelative
                    + "' không được hỗ trợ để đóng gói HLS (format=" + (probed.formatName() != null ? probed.formatName() : "unknown") + ").";
        }
        return "Tệp âm thanh '" + normalizedRelative + "' không đạt yêu cầu đóng gói HLS: " + sanitizeProbeError(rawMsg);
    }

    private static BasicFileAttributes readNoFollowAttributes(Path realFile) throws IOException {
        return Files.readAttributes(realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private VerifiedFileSnapshot captureVerifiedFileSnapshot(
            LocalFirstSourceStorageAdapter adapter,
            String normalizedRelative
    ) {
        Path confinedFile = adapter.resolveConfinedRelativeFile(normalizedRelative);
        try {
            Path realFile = confinedFile.toRealPath();
            BasicFileAttributes attrs = fileIdentityReader.readAttributes(realFile);
            if (attrs == null || !attrs.isRegularFile() || Files.isSymbolicLink(realFile)) {
                throw new StorageException(
                        "Tệp nguồn nội bộ không hợp lệ hoặc không phải tệp thường: " + normalizedRelative
                );
            }
            long sizeBytes = attrs.size();
            long maxBytes = adapter.properties().maxSourceBytes();
            if (sizeBytes <= 0L) {
                throw new IllegalArgumentException("Tệp nguồn nội bộ bị rỗng: " + normalizedRelative);
            }
            if (sizeBytes > maxBytes) {
                throw new IllegalArgumentException(
                        "Tệp nguồn nội bộ vượt quá giới hạn dung lượng cho phép (" + maxBytes + " bytes): " + normalizedRelative
                );
            }
            return new VerifiedFileSnapshot(
                    normalizedRelative,
                    realFile,
                    sizeBytes,
                    attrs.lastModifiedTime(),
                    attrs.fileKey()
            );
        } catch (IllegalArgumentException | StorageException e) {
            throw e;
        } catch (IOException e) {
            throw new StorageException("Không thể đọc định danh tệp nguồn nội bộ: " + normalizedRelative, e);
        }
    }

    private static void verifyExpectedFingerprintMatches(
            VerifiedFileSnapshot current,
            LocalSourceFileFingerprintDTO expected
    ) {
        String expectedPath = expected.normalizedRelativePath() != null
                ? LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(expected.normalizedRelativePath())
                : null;
        if (expectedPath == null || !expectedPath.equals(current.normalizedRelativePath())) {
            throw new StorageException(
                    "Đường dẫn tệp nguồn nội bộ không khớp với phiên kiểm tra trước đó: " + current.normalizedRelativePath()
            );
        }
        Instant currentModified = current.lastModifiedTime() != null ? current.lastModifiedTime().toInstant() : null;
        String currentFileKeySig = current.fileKey() != null ? String.valueOf(current.fileKey()) : null;
        boolean fileKeyMismatch = (expected.fileKeySignature() != null || currentFileKeySig != null)
                && !Objects.equals(expected.fileKeySignature(), currentFileKeySig);
        if (current.sizeBytes() != expected.sizeBytes()
                || !Objects.equals(currentModified, expected.lastModifiedAt())
                || fileKeyMismatch) {
            throw new StorageException(
                    "Tệp nguồn nội bộ đã bị thay đổi hoặc thay thế giữa bước kiểm tra và đăng ký: "
                            + current.normalizedRelativePath()
            );
        }
    }

    private void verifyFileSnapshotUnchanged(
            LocalFirstSourceStorageAdapter adapter,
            VerifiedFileSnapshot expected,
            String operationStage
    ) {
        final Path resolvedAfter;
        try {
            resolvedAfter = adapter.resolveConfinedRelativeFile(expected.normalizedRelativePath());
        } catch (IllegalArgumentException unsafePathOrLink) {
            throw new StorageException(
                    "Tệp nguồn nội bộ bị thay thế đường dẫn hoặc liên kết không hợp lệ trong quá trình "
                            + operationStage + ": " + expected.normalizedRelativePath(),
                    unsafePathOrLink
            );
        }
        try {
            Path realAfter = resolvedAfter.toRealPath();
            if (!realAfter.equals(expected.realPath())) {
                throw new StorageException(
                        "Đường dẫn thực tế của tệp nguồn nội bộ đã thay đổi trong quá trình "
                                + operationStage + ": " + expected.normalizedRelativePath()
                );
            }
            BasicFileAttributes afterAttrs = fileIdentityReader.readAttributes(realAfter);
            boolean fileKeyChanged = expected.fileKey() != null || (afterAttrs != null && afterAttrs.fileKey() != null)
                    ? !Objects.equals(expected.fileKey(), afterAttrs != null ? afterAttrs.fileKey() : null)
                    : false;
            if (afterAttrs == null
                    || !afterAttrs.isRegularFile()
                    || Files.isSymbolicLink(realAfter)
                    || afterAttrs.size() != expected.sizeBytes()
                    || !Objects.equals(expected.lastModifiedTime(), afterAttrs.lastModifiedTime())
                    || fileKeyChanged) {
                throw new StorageException(
                        "Tệp nguồn nội bộ đã bị thay đổi hoặc thay thế trong quá trình "
                                + operationStage + ": " + expected.normalizedRelativePath()
                );
            }
        } catch (StorageException e) {
            throw e;
        } catch (IOException e) {
            throw new StorageException(
                    "Không thể xác minh tính toàn vẹn tệp nguồn nội bộ trong quá trình "
                            + operationStage + ": " + expected.normalizedRelativePath(),
                    e
            );
        }
    }

    private RegisteredLocalSourceDTO persistRegisteredLocalSource(
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash
    ) {
        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(status -> doPersistRegisteredLocalSource(
                    mediaType, visibility, clientTag, normalizedRelativePath, originalFilename, mimeType, sizeBytes, contentHash
            ));
        }
        return doPersistRegisteredLocalSource(
                mediaType, visibility, clientTag, normalizedRelativePath, originalFilename, mimeType, sizeBytes, contentHash
        );
    }

    private RegisteredLocalSourceDTO doPersistRegisteredLocalSource(
            MediaType mediaType,
            MediaVisibility visibility,
            String clientTag,
            String normalizedRelativePath,
            String originalFilename,
            MimeType mimeType,
            long sizeBytes,
            ContentHash contentHash
    ) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = clockPort.now();

        StorageKey storageKey = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(
                assetId, normalizedRelativePath
        );
        StorageLocation location = StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, storageKey);

        MediaAsset asset = MediaAsset.registerInitial(assetId, mediaType, visibility, clientTag, now);
        MediaAssetVersion version = MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                location,
                null,
                contentHash,
                ContentHashStatus.SERVER_COMPUTED,
                mimeType,
                sizeBytes,
                originalFilename,
                now
        ).withSourceStorageRootId(defaultStorageRootId);

        mediaAssetRepositoryPort.save(asset);
        mediaAssetVersionRepositoryPort.save(version);

        return new RegisteredLocalSourceDTO(
                assetId,
                1,
                toMediaTypeDto(mediaType),
                toVisibilityDto(visibility),
                originalFilename,
                normalizedRelativePath,
                sizeBytes,
                contentHash.value(),
                mimeType.value()
        );
    }

    private LocalFirstSourceStorageAdapter requireEnabledAdapter() {
        if (localStorageAdapter == null || !localStorageAdapter.properties().enabled()) {
            throw new MediaHlsLocalFirstDisabledException(
                    "Tính năng Local-First chưa được bật (media.hls.local-first.enabled=false)."
            );
        }
        return localStorageAdapter;
    }

    private static void requireOutsideTransaction(String operation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Local-first filesystem/ffprobe operation [" + operation
                            + "] must execute strictly outside any active database transaction."
            );
        }
    }

    private FfprobeMediaSourceProbe.CombinedMediaSourceProbe invokeCombinedProbe(Path realFile, String normalizedRelative) {
        if (ffprobeSourceProbe == null) {
            throw new StorageException("ffprobe chưa sẵn sàng để kiểm tra tệp nguồn nội bộ.");
        }
        try {
            FfprobeMediaSourceProbe.CombinedMediaSourceProbe combined = ffprobeSourceProbe.probeCombinedSource(realFile);
            if (combined != null) {
                return combined;
            }
            HlsLadderPlanner.ProbedVideoSource video = ffprobeSourceProbe.probeSource(realFile);
            FfprobeMediaSourceProbe.ProbedAudioSource audio = null;
            if (video != null && video.hasAudio()) {
                audio = ffprobeSourceProbe.probeAudioSource(realFile, 0);
                if (audio == null) {
                    audio = ffprobeSourceProbe.probeAudioSource(realFile);
                }
            }
            return new FfprobeMediaSourceProbe.CombinedMediaSourceProbe(video, audio);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new StorageException("Kiểm tra thông số nguồn (ffprobe) bị gián đoạn cho: " + normalizedRelative, ie);
        } catch (TimeoutException te) {
            throw new StorageException("Kiểm tra thông số nguồn (ffprobe) vượt quá thời gian cho phép: " + normalizedRelative, te);
        } catch (IOException ioe) {
            throw new IllegalArgumentException(
                    "Không thể đọc thông số video hợp lệ từ tệp '" + normalizedRelative + "': " + sanitizeProbeError(ioe.getMessage()),
                    ioe
            );
        }
    }

    private HlsLadderPlanner.ProbedVideoSource invokeVideoProbe(Path realFile, String normalizedRelative) {
        if (ffprobeSourceProbe == null) {
            throw new StorageException("ffprobe chưa sẵn sàng để kiểm tra tệp nguồn nội bộ.");
        }
        try {
            return ffprobeSourceProbe.probeSource(realFile);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new StorageException("Kiểm tra thông số video (ffprobe) bị gián đoạn cho: " + normalizedRelative, ie);
        } catch (TimeoutException te) {
            throw new StorageException("Kiểm tra thông số video (ffprobe) vượt quá thời gian cho phép: " + normalizedRelative, te);
        } catch (IOException ioe) {
            throw new IllegalArgumentException(
                    "Không thể đọc thông số video hợp lệ từ tệp '" + normalizedRelative + "': " + sanitizeProbeError(ioe.getMessage()),
                    ioe
            );
        }
    }

    private FfprobeMediaSourceProbe.ProbedAudioSource invokeAudioProbe(Path realFile, String normalizedRelative) {
        if (ffprobeSourceProbe == null) {
            throw new StorageException("ffprobe chưa sẵn sàng để kiểm tra tệp âm thanh nội bộ.");
        }
        try {
            return ffprobeSourceProbe.probeAudioSource(realFile, 0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new StorageException("Kiểm tra thông số âm thanh (ffprobe) bị gián đoạn cho: " + normalizedRelative, ie);
        } catch (TimeoutException te) {
            throw new StorageException("Kiểm tra thông số âm thanh (ffprobe) vượt quá thời gian cho phép: " + normalizedRelative, te);
        } catch (IOException ioe) {
            throw new IllegalArgumentException(
                    "Không thể đọc luồng âm thanh hợp lệ từ tệp '" + normalizedRelative + "': " + sanitizeProbeError(ioe.getMessage()),
                    ioe
            );
        }
    }

    private static long readValidatedFileSize(Path realFile, long maxBytes, String normalizedRelative) {
        try {
            long size = Files.size(realFile);
            if (size <= 0L) {
                throw new IllegalArgumentException("Tệp nguồn nội bộ bị rỗng: " + normalizedRelative);
            }
            if (size > maxBytes) {
                throw new IllegalArgumentException(
                        "Tệp nguồn nội bộ vượt quá giới hạn dung lượng cho phép (" + maxBytes + " bytes): " + normalizedRelative
                );
            }
            return size;
        } catch (IOException e) {
            throw new StorageException("Không thể đọc kích thước tệp nguồn nội bộ: " + normalizedRelative, e);
        }
    }

    static ContentHash computeStreamingSha256(Path realFile, long expectedSize, String normalizedRelative) {
        return computeStreamingSha256(realFile, expectedSize, normalizedRelative, null);
    }

    static ContentHash computeStreamingSha256(
            Path realFile,
            long expectedSize,
            String normalizedRelative,
            Runnable progressHeartbeat
    ) {
        invokeProgressHeartbeat(progressHeartbeat);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable.", e);
        }
        byte[] buffer = new byte[HASH_BUFFER_BYTES];
        long totalRead = 0L;
        long bytesSinceHeartbeat = 0L;
        try (InputStream in = Files.newInputStream(realFile, StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new StorageException("Quá trình tính mã băm SHA-256 bị gián đoạn cho: " + normalizedRelative);
                }
                digest.update(buffer, 0, read);
                totalRead += read;
                bytesSinceHeartbeat += read;
                if (totalRead > expectedSize) {
                    throw new StorageException("Tệp nguồn nội bộ bị thay đổi kích thước trong khi đăng ký: " + normalizedRelative);
                }
                if (progressHeartbeat != null && bytesSinceHeartbeat >= HASH_HEARTBEAT_INTERVAL_BYTES) {
                    bytesSinceHeartbeat = 0L;
                    progressHeartbeat.run();
                }
            }
        } catch (IOException e) {
            throw new StorageException("Lỗi đọc tệp nguồn nội bộ khi tính SHA-256: " + normalizedRelative, e);
        }
        if (totalRead != expectedSize) {
            throw new StorageException("Kích thước đọc thực tế không khớp với tệp nguồn nội bộ: " + normalizedRelative);
        }
        invokeProgressHeartbeat(progressHeartbeat);
        return ContentHash.of(HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT));
    }

    private static void invokeProgressHeartbeat(Runnable progressHeartbeat) {
        if (progressHeartbeat != null) {
            progressHeartbeat.run();
        }
    }

    private static String formatTierDisplayLabel(HlsLadderPlanner.VideoTierSpec tier) {
        String tierLabel = "2160p".equals(tier.label()) ? "4K (2160p)" : tier.label();
        return tierLabel + " — " + tier.width() + "x" + tier.height();
    }

    private static String extractFilename(String normalizedRelative) {
        int slash = normalizedRelative.lastIndexOf('/');
        String filename = slash >= 0 ? normalizedRelative.substring(slash + 1) : normalizedRelative;
        if (filename.length() > 255) {
            return filename.substring(filename.length() - 255);
        }
        return filename;
    }

    private static String sanitizeProbeError(String message) {
        if (message == null || message.isBlank()) {
            return "Không có chi tiết lỗi.";
        }
        // Strip potential absolute host paths to avoid leaking workstation paths in UI errors
        String cleaned = message.replaceAll("[A-Za-z]:\\\\[^\\s\"']+", "<local-file>")
                .replaceAll("/(?:[^\\s\"']+/)*[^\\s\"']+", "<local-file>");
        return cleaned.length() > 240 ? cleaned.substring(0, 240) + "..." : cleaned;
    }

    private static MediaVisibility toDomainVisibility(MediaVisibilityDTO dto) {
        return switch (dto) {
            case PUBLIC -> MediaVisibility.PUBLIC;
            case PRIVATE -> MediaVisibility.PRIVATE;
            case RESTRICTED -> MediaVisibility.RESTRICTED;
        };
    }

    private static MediaVisibilityDTO toVisibilityDto(MediaVisibility visibility) {
        return switch (visibility) {
            case PUBLIC -> MediaVisibilityDTO.PUBLIC;
            case PRIVATE -> MediaVisibilityDTO.PRIVATE;
            case RESTRICTED -> MediaVisibilityDTO.RESTRICTED;
        };
    }

    private static MediaTypeDTO toMediaTypeDto(MediaType mediaType) {
        return switch (mediaType) {
            case IMAGE -> MediaTypeDTO.IMAGE;
            case AUDIO -> MediaTypeDTO.AUDIO;
            case VIDEO -> MediaTypeDTO.VIDEO;
            case DOCUMENT -> MediaTypeDTO.DOCUMENT;
        };
    }

    private static MediaAssetStatusDTO toStatusDto(com.universe.media.domain.MediaAssetStatus status) {
        return switch (status) {
            case ACTIVE -> MediaAssetStatusDTO.ACTIVE;
            case ARCHIVED -> MediaAssetStatusDTO.ARCHIVED;
            case DELETED -> MediaAssetStatusDTO.DELETED;
        };
    }
}
