package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort.ExtractedPoster;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates or deterministically reuses an optimized static poster image for a Homepage decorative
 * MP4 video version (UIUX-HOME06C.2C-CLOSE05-MASTER / CLOSE06).
 *
 * <p>Guarantees:
 * <ul>
 *     <li>Validates every reusable poster candidate against the complete Homepage image eligibility
 *         contract including explicit {@code REVOKED} rights safeguards.</li>
 *     <li>Serializes concurrent generation requests for the same {@code (videoVersionId, posterKey)}
 *         via a bounded fixed-size striped lock table to prevent duplicate FFmpeg extraction and
 *         duplicate Cloudinary uploads.</li>
 *     <li>Preserves truthful extraction timestamps on reused auto-posters (parsed from deterministic
 *         poster filename when present, or {@code null} when unknown — never fabricating {@code 0 ms}).</li>
 *     <li>Extracts directly from local validated/prepared video bytes during upload (zero extra download).</li>
 *     <li>For Media Library videos, retries, or explicit frame changes, streams the exact pinned immutable
 *         stored video exclusively through {@link HomepageMediaGatewayPort#downloadAuthoritativeVideoToTempFile}.</li>
 * </ul>
 */
@Service
public class GenerateHomepageVideoPosterUseCase {

    private static final Logger log = LoggerFactory.getLogger(GenerateHomepageVideoPosterUseCase.class);
    private static final int LOCK_STRIPE_COUNT = 64;
    private static final Pattern POSTER_TIMESTAMP_FILENAME_PATTERN = Pattern.compile("-poster-(\\d{1,6})ms\\.[a-z0-9]+$");

    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageVideoProbePort videoProbePort;
    private final HomepageVideoPosterPort videoPosterPort;
    private final HomepageMediaRightsRepositoryPort rightsRepository;
    private final Object[] keyLockStripes;

    public GenerateHomepageVideoPosterUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageVideoProbePort videoProbePort,
            HomepageVideoPosterPort videoPosterPort
    ) {
        this(mediaGateway, videoProbePort, videoPosterPort, null);
    }

    @Autowired
    public GenerateHomepageVideoPosterUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageVideoProbePort videoProbePort,
            HomepageVideoPosterPort videoPosterPort,
            @Autowired(required = false) HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.videoProbePort = Objects.requireNonNull(videoProbePort, "videoProbePort must not be null");
        this.videoPosterPort = Objects.requireNonNull(videoPosterPort, "videoPosterPort must not be null");
        this.rightsRepository = rightsRepository;
        this.keyLockStripes = new Object[LOCK_STRIPE_COUNT];
        for (int i = 0; i < LOCK_STRIPE_COUNT; i++) {
            this.keyLockStripes[i] = new Object();
        }
    }

    public record VideoPosterResult(
            AdminHomepageMediaCandidateDTO poster,
            HomepagePosterProvenance provenance,
            boolean reusedExisting
    ) {
    }

    /**
     * Generates or reuses a poster from an already-validated local MP4 temp file (fast path or prepared output).
     */
    public VideoPosterResult generateFromLocalValidatedVideo(
            Path localVideoFile,
            double durationSeconds,
            UUID videoAssetId,
            UUID videoVersionId,
            String videoFilename,
            Integer explicitTimestampMs
    ) {
        Objects.requireNonNull(localVideoFile, "localVideoFile must not be null");
        Objects.requireNonNull(videoAssetId, "videoAssetId must not be null");
        Objects.requireNonNull(videoVersionId, "videoVersionId must not be null");

        Integer normalizedExplicitMs = normalizeExplicitTimestampMs(explicitTimestampMs);
        String posterKey = buildPosterKey(normalizedExplicitMs);

        synchronized (lockFor(videoVersionId, posterKey)) {
            Optional<ReusablePosterMatch> reusable = findEligibleReusablePoster(videoVersionId, posterKey);
            if (reusable.isPresent()) {
                return buildReusedResult(reusable.get(), videoAssetId, videoVersionId, normalizedExplicitMs);
            }

            ExtractedPoster extracted = videoPosterPort.extractPoster(localVideoFile, durationSeconds, normalizedExplicitMs);
            String posterFilename = buildPosterFilename(videoFilename, extracted.timestampMs(), extracted.extension());

            HomepageMediaAssetInfo uploaded = mediaGateway.uploadHomepageVideoPoster(
                    new ByteArrayInputStream(extracted.imageBytes()),
                    extracted.imageBytes().length,
                    extracted.mimeType(),
                    posterFilename,
                    videoVersionId,
                    posterKey
            );
            return buildFreshResult(uploaded, videoAssetId, videoVersionId, extracted.timestampMs(), normalizedExplicitMs != null);
        }
    }

    /**
     * Reuses an existing eligible poster or generates one from an authoritative stored Homepage VIDEO version
     * (used for Media Library selection, poster retry without video re-upload, and explicit frame selection).
     */
    public VideoPosterResult generateOrReuseForStoredVideo(
            UUID videoAssetId,
            UUID videoVersionId,
            Integer explicitTimestampMs
    ) {
        if (videoAssetId == null) {
            throw new IllegalArgumentException("Thiếu mã tài sản video nguồn để tạo ảnh chờ.");
        }
        HomepageAssetVersionRef ref = new HomepageAssetVersionRef(
                "HERO",
                HomepageMediaSlotKey.DESKTOP_VIDEO,
                videoAssetId,
                videoVersionId
        );
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> inspected = mediaGateway.inspectPinnedRefs(List.of(ref));
        HomepageMediaAssetInfo info = inspected.get(HomepageAssetVersionKey.of(videoAssetId, videoVersionId));
        if (info == null || info.assetId() == null || !info.pinnedVersionExists() || info.currentVersionId() == null) {
            throw new IllegalArgumentException("Không tìm thấy phiên bản video hợp lệ trong thư viện Media.");
        }
        HomepageRightsStatus videoRights = resolveRights(videoAssetId, info.currentVersionId());
        if (!info.toEligibilitySnapshot(videoRights).isEligibleForSlot(HomepageMediaSlotKey.DESKTOP_VIDEO, info.currentVersionId())) {
            throw new IllegalArgumentException("Video nguồn không đủ điều kiện công khai để tạo ảnh chờ.");
        }

        UUID resolvedVersionId = info.currentVersionId();
        Integer normalizedExplicitMs = normalizeExplicitTimestampMs(explicitTimestampMs);
        String posterKey = buildPosterKey(normalizedExplicitMs);

        synchronized (lockFor(resolvedVersionId, posterKey)) {
            Optional<ReusablePosterMatch> reusable = findEligibleReusablePoster(resolvedVersionId, posterKey);
            if (reusable.isPresent()) {
                return buildReusedResult(reusable.get(), videoAssetId, resolvedVersionId, normalizedExplicitMs);
            }

            Path downloadedTemp = null;
            try {
                downloadedTemp = mediaGateway.downloadAuthoritativeVideoToTempFile(
                        videoAssetId,
                        resolvedVersionId,
                        PrepareAndUploadHomepageVideoUseCase.MAX_PREPARE_SOURCE_BYTES
                );
                HomepageVideoProbeMetadata meta = videoProbePort.probe(downloadedTemp);
                double durationSeconds = meta != null ? meta.durationSeconds() : 3.0d;
                ExtractedPoster extracted = videoPosterPort.extractPoster(downloadedTemp, durationSeconds, normalizedExplicitMs);
                String posterFilename = buildPosterFilename(info.originalFilename(), extracted.timestampMs(), extracted.extension());

                HomepageMediaAssetInfo uploaded = mediaGateway.uploadHomepageVideoPoster(
                        new ByteArrayInputStream(extracted.imageBytes()),
                        extracted.imageBytes().length,
                        extracted.mimeType(),
                        posterFilename,
                        resolvedVersionId,
                        posterKey
                );
                log.info("Generated Homepage video poster for stored video [asset={}, version={}, tsMs={}] -> poster [asset={}]",
                        videoAssetId, resolvedVersionId, extracted.timestampMs(), uploaded.assetId());
                return buildFreshResult(uploaded, videoAssetId, resolvedVersionId, extracted.timestampMs(), normalizedExplicitMs != null);
            } finally {
                if (downloadedTemp != null) {
                    try {
                        Files.deleteIfExists(downloadedTemp);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private Optional<ReusablePosterMatch> findEligibleReusablePoster(UUID videoVersionId, String posterKey) {
        List<HomepageMediaAssetInfo> candidates = mediaGateway.findReusableVideoPosters(videoVersionId, posterKey);
        if (candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByKey = Map.of();
        if (rightsRepository != null) {
            List<HomepageAssetVersionKey> keys = candidates.stream()
                    .filter(c -> c != null && c.assetId() != null && c.currentVersionId() != null)
                    .map(c -> HomepageAssetVersionKey.of(c.assetId(), c.currentVersionId()))
                    .distinct()
                    .toList();
            if (!keys.isEmpty()) {
                Map<HomepageAssetVersionKey, HomepageRightsStatus> found = rightsRepository.findRightsByAssetVersionKeys(keys);
                if (found != null) {
                    rightsByKey = found;
                }
            }
        }
        for (HomepageMediaAssetInfo candidate : candidates) {
            if (candidate == null || candidate.assetId() == null || candidate.currentVersionId() == null) {
                continue;
            }
            HomepageAssetVersionKey key = HomepageAssetVersionKey.of(candidate.assetId(), candidate.currentVersionId());
            HomepageRightsStatus rights = rightsByKey.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS);
            if (candidate.toEligibilitySnapshot(rights).isEligibleForSlot(HomepageMediaSlotKey.DESKTOP_IMAGE, candidate.currentVersionId())) {
                return Optional.of(new ReusablePosterMatch(candidate, rights));
            }
        }
        return Optional.empty();
    }

    private HomepageRightsStatus resolveRights(UUID assetId, UUID versionId) {
        if (rightsRepository == null || assetId == null || versionId == null) {
            return HomepageRightsStatus.PENDING_RIGHTS;
        }
        HomepageRightsStatus status = rightsRepository.findRightsByAssetVersion(assetId, versionId);
        return status != null ? status : HomepageRightsStatus.PENDING_RIGHTS;
    }

    private Object lockFor(UUID videoVersionId, String posterKey) {
        String key = videoVersionId + ":" + posterKey;
        return keyLockStripes[Math.floorMod(key.hashCode(), LOCK_STRIPE_COUNT)];
    }

    public static String buildPosterKey(Integer explicitTimestampMs) {
        if (explicitTimestampMs == null) {
            return "auto";
        }
        // Quantize explicit timestamps to 100ms buckets for deterministic reuse & compact clientTag
        int quantized = Math.max(0, Math.min(HomepagePosterProvenance.MAX_TIMESTAMP_MS, (explicitTimestampMs / 100) * 100));
        return "t" + quantized;
    }

    static Integer parseTimestampFromPosterFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return null;
        }
        Matcher m = POSTER_TIMESTAMP_FILENAME_PATTERN.matcher(filename.trim().toLowerCase(Locale.ROOT));
        if (!m.find()) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(m.group(1));
            if (parsed >= 0 && parsed <= HomepagePosterProvenance.MAX_TIMESTAMP_MS) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static Integer normalizeExplicitTimestampMs(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < 0 || raw > HomepagePosterProvenance.MAX_TIMESTAMP_MS) {
            throw new IllegalArgumentException("Mốc thời gian chọn khung hình poster phải nằm trong khoảng 0 đến 120 giây.");
        }
        return (raw / 100) * 100;
    }

    private static String buildPosterFilename(String videoFilename, int timestampMs, String ext) {
        String base = (videoFilename == null || videoFilename.isBlank()) ? "homepage-video" : videoFilename.trim();
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        if (base.length() > 80) {
            base = base.substring(0, 80);
        }
        String safeExt = (ext == null || ext.isBlank()) ? "jpg" : ext.trim().toLowerCase(Locale.ROOT);
        return base + "-poster-" + timestampMs + "ms." + safeExt;
    }

    private static VideoPosterResult buildReusedResult(
            ReusablePosterMatch match,
            UUID videoAssetId,
            UUID videoVersionId,
            Integer explicitTimestampMs
    ) {
        // CLOSE06: Never falsely claim 0ms when reusing an automatic poster whose extraction timestamp is unknown.
        Integer truthfulTs = explicitTimestampMs != null
                ? explicitTimestampMs
                : parseTimestampFromPosterFilename(match.info().originalFilename());
        return buildResult(match.info(), match.rights(), videoAssetId, videoVersionId, truthfulTs, explicitTimestampMs != null, true);
    }

    private static VideoPosterResult buildFreshResult(
            HomepageMediaAssetInfo info,
            UUID videoAssetId,
            UUID videoVersionId,
            int extractedTimestampMs,
            boolean explicit
    ) {
        return buildResult(info, HomepageRightsStatus.PENDING_RIGHTS, videoAssetId, videoVersionId, extractedTimestampMs, explicit, false);
    }

    private static VideoPosterResult buildResult(
            HomepageMediaAssetInfo info,
            HomepageRightsStatus rights,
            UUID videoAssetId,
            UUID videoVersionId,
            Integer effectiveTimestampMs,
            boolean explicit,
            boolean reused
    ) {
        HomepageRightsStatus effectiveRights = rights != null ? rights : HomepageRightsStatus.PENDING_RIGHTS;
        boolean eligible = info.toEligibilitySnapshot(effectiveRights)
                .isEligibleForSlot(HomepageMediaSlotKey.DESKTOP_IMAGE, info.currentVersionId());
        if (!eligible) {
            throw new IllegalStateException("Ảnh chờ (poster) được tạo không đạt điều kiện hiển thị công khai trên Trang chủ.");
        }
        AdminHomepageMediaCandidateDTO dto = new AdminHomepageMediaCandidateDTO(
                info.assetId(),
                info.currentVersionId(),
                info.currentVersionNumber(),
                info.mediaType(),
                info.visibility(),
                info.status(),
                info.originalFilename(),
                info.mimeType(),
                info.sizeBytes(),
                info.publicDeliveryUrl(),
                info.thumbnailUrl(),
                info.protectedMediaSource(),
                effectiveRights.name(),
                true
        );
        HomepagePosterProvenance provenance = explicit
                ? HomepagePosterProvenance.explicitVideoFrame(videoAssetId, videoVersionId, effectiveTimestampMs != null ? effectiveTimestampMs : 0)
                : HomepagePosterProvenance.autoVideoFrame(videoAssetId, videoVersionId, effectiveTimestampMs);
        return new VideoPosterResult(dto, provenance, reused);
    }

    private record ReusablePosterMatch(HomepageMediaAssetInfo info, HomepageRightsStatus rights) {
    }
}
