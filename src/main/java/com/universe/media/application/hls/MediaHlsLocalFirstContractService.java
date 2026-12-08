package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.exceptions.MediaHlsLocalFirstDisabledException;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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

    private static final int HASH_BUFFER_BYTES = 8192;
    private static final int DEFAULT_SEGMENT_DURATION_SECONDS = 6;

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final ClockPort clockPort;
    private final LocalFirstSourceStorageAdapter localStorageAdapter;
    private final FfprobeMediaSourceProbe ffprobeSourceProbe;
    private final HlsLadderPlanner ladderPlanner;
    private final TransactionTemplate writeTransactionTemplate;

    @Autowired
    public MediaHlsLocalFirstContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            ClockPort clockPort,
            ObjectProvider<LocalFirstSourceStorageAdapter> localStorageAdapterProvider,
            ObjectProvider<FfprobeMediaSourceProbe> ffprobeSourceProbeProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            @Value("${media.hls.packaging.ffprobe-path:ffprobe}") String ffprobeExecutable,
            @Value("${media.hls.packaging.probe-timeout:60s}") String probeTimeoutRaw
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
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null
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
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
        } else {
            this.writeTransactionTemplate = null;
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
    public List<LocalSourceFileCandidateDTO> listLocalSources(LocalSourceMediaFilter filter) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        return adapter.listCandidates(filter);
    }

    @Override
    public LocalVideoSourceProbeDTO probeLocalVideoSource(String relativePath) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("probeLocalVideoSource");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        Path realFile = adapter.resolveConfinedRelativeFile(normalizedRelative);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedVideoFilename(filename)) {
            throw new IllegalArgumentException("Chỉ chấp nhận tệp video định dạng .mp4: " + filename);
        }

        long sizeBytes = readValidatedFileSize(realFile, adapter.properties().maxSourceBytes(), normalizedRelative);
        HlsLadderPlanner.ProbedVideoSource probed = invokeVideoProbe(realFile, normalizedRelative);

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

        return new LocalVideoSourceProbeDTO(
                normalizedRelative,
                filename,
                sizeBytes,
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
                rejectionReason
        );
    }

    @Override
    public LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("probeLocalAudioSource");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        Path realFile = adapter.resolveConfinedRelativeFile(normalizedRelative);
        String filename = extractFilename(normalizedRelative);
        if (!LocalFirstSourceStorageAdapter.isSupportedAudioFilename(filename)) {
            throw new IllegalArgumentException("Định dạng tệp âm thanh không được hỗ trợ: " + filename);
        }

        long sizeBytes = readValidatedFileSize(realFile, adapter.properties().maxSourceBytes(), normalizedRelative);
        FfprobeMediaSourceProbe.ProbedAudioSource probed = invokeAudioProbe(realFile, normalizedRelative);

        return new LocalAudioSourceProbeDTO(
                normalizedRelative,
                filename,
                sizeBytes,
                probed.audioCodec(),
                probed.channels(),
                probed.sampleRateHz(),
                probed.durationSeconds(),
                probed.language(),
                probed.hasVideoStream()
        );
    }

    @Override
    public RegisteredLocalSourceDTO registerLocalVideoSource(String relativePath, String clientTag) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("registerLocalVideoSource");

        // STEP 1: Probe and enforce strict 3-rendition policy OUTSIDE any DB transaction
        LocalVideoSourceProbeDTO probe = probeLocalVideoSource(relativePath);
        if (!probe.eligibleForThreeRenditionPolicy()) {
            throw new UnsupportedHlsSourceMediaException(
                    "Nguồn video không đạt chính sách 3 mức chất lượng (4K / 1080p / 720p): "
                            + (probe.policyRejectionReason() != null ? probe.policyRejectionReason() : "Độ phân giải dưới 720p hoặc không hỗ trợ.")
            );
        }

        Path realFile = adapter.resolveConfinedRelativeFile(probe.relativePath());
        long sizeBytes = readValidatedFileSize(realFile, adapter.properties().maxSourceBytes(), probe.relativePath());
        ContentHash contentHash = computeStreamingSha256(realFile, sizeBytes, probe.relativePath());

        // STEP 2: Persist MediaAsset (always PRIVATE for local-first video) + MediaAssetVersion in short DB TX
        return persistRegisteredLocalSource(
                MediaType.VIDEO,
                MediaVisibility.PRIVATE,
                clientTag,
                probe.relativePath(),
                probe.filename(),
                MimeType.of("video/mp4"),
                sizeBytes,
                contentHash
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

        // STEP 1: Probe decodable audio stream and hash file OUTSIDE any DB transaction
        LocalAudioSourceProbeDTO probe = probeLocalAudioSource(relativePath);
        Path realFile = adapter.resolveConfinedRelativeFile(probe.relativePath());
        long sizeBytes = readValidatedFileSize(realFile, adapter.properties().maxSourceBytes(), probe.relativePath());
        String audioMime = LocalFirstSourceStorageAdapter.resolveAudioMimeTypeForFilename(probe.filename());
        ContentHash contentHash = computeStreamingSha256(realFile, sizeBytes, probe.relativePath());

        // STEP 2: Persist MediaAsset + MediaAssetVersion in short DB TX
        // Note: local-source assets are ALWAYS blocked from /media/assets/{id}/content regardless of visibility.
        return persistRegisteredLocalSource(
                MediaType.AUDIO,
                domainVisibility,
                clientTag,
                probe.relativePath(),
                probe.filename(),
                MimeType.of(audioMime),
                sizeBytes,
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
                version.getContentHash() != null ? version.getContentHash().value() : null
        ));
    }

    @Override
    public String computeLocalSourceContentHash(String relativePath) {
        LocalFirstSourceStorageAdapter adapter = requireEnabledAdapter();
        requireOutsideTransaction("computeLocalSourceContentHash");

        String normalizedRelative = LocalFirstSourceStorageAdapter.normalizeAndValidateRelativePath(relativePath);
        Path realFile = adapter.resolveConfinedRelativeFile(normalizedRelative);
        long sizeBytes = readValidatedFileSize(realFile, adapter.properties().maxSourceBytes(), normalizedRelative);
        return computeStreamingSha256(realFile, sizeBytes, normalizedRelative).value();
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
        );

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

    private static ContentHash computeStreamingSha256(Path realFile, long expectedSize, String normalizedRelative) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable.", e);
        }
        byte[] buffer = new byte[HASH_BUFFER_BYTES];
        long totalRead = 0L;
        try (InputStream in = Files.newInputStream(realFile, StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new StorageException("Quá trình tính mã băm SHA-256 bị gián đoạn cho: " + normalizedRelative);
                }
                digest.update(buffer, 0, read);
                totalRead += read;
                if (totalRead > expectedSize) {
                    throw new StorageException("Tệp nguồn nội bộ bị thay đổi kích thước trong khi đăng ký: " + normalizedRelative);
                }
            }
        } catch (IOException e) {
            throw new StorageException("Lỗi đọc tệp nguồn nội bộ khi tính SHA-256: " + normalizedRelative, e);
        }
        if (totalRead != expectedSize) {
            throw new StorageException("Kích thước đọc thực tế không khớp với tệp nguồn nội bộ: " + normalizedRelative);
        }
        return ContentHash.of(HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT));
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
