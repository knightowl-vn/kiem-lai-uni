package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneId;
import com.universe.homepage.domain.HomepageSceneKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Direct authorized decorative MP4 upload use case for the Homepage editor (UIUX-HOME06C.2B V2).
 *
 * <p>Format policy grounded in all 7 accepted HOME04 decorative MP4 derivatives:
 * <ul>
 *     <li>Container: MP4 ({@code video/mp4}, ISO BMFF {@code ftyp} signature).</li>
 *     <li>Codec: H.264 ({@code h264}), single video stream, strictly zero audio streams.</li>
 *     <li>Size ceiling: Desktop {@code <= 10 MiB}, Mobile {@code <= 5 MiB} (enforced on streamed bytes).</li>
 *     <li>Duration: Desktop {@code 1.0s–15.0s}, Mobile {@code 1.0s–12.0s}.</li>
 *     <li>Dimensions: Desktop {@code 640x360..1920x1080}, Mobile {@code 360x480..1080x1920}.</li>
 *     <li>Bitrate: Desktop {@code <= 8 Mbps}, Mobile {@code <= 4 Mbps}.</li>
 *     <li>Never grants {@code PUBLIC_RIGHTS_APPROVED}; returns fail-closed {@code PENDING_RIGHTS}.</li>
 * </ul>
 */
@Service
public class UploadHomepageVideoUseCase {

    public static final long MAX_DESKTOP_VIDEO_BYTES = 10L * 1024L * 1024L; // 10 MiB
    public static final long MAX_MOBILE_VIDEO_BYTES = 5L * 1024L * 1024L;   // 5 MiB
    public static final double MIN_DURATION_SECONDS = 1.0d;
    public static final double MAX_DESKTOP_DURATION_SECONDS = 15.0d;
    public static final double MAX_MOBILE_DURATION_SECONDS = 12.0d;
    public static final long MAX_DESKTOP_BITRATE_BPS = 8_000_000L;
    public static final long MAX_MOBILE_BITRATE_BPS = 4_000_000L;
    public static final String CANONICAL_VIDEO_MIME = "video/mp4";

    private static final Logger log = LoggerFactory.getLogger(UploadHomepageVideoUseCase.class);
    private static final int BUFFER_SIZE = 8192;
    private static final Set<String> ALLOWED_MP4_BRANDS = Set.of(
            "isom", "iso2", "iso3", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "M4V ", "dash"
    );

    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageVideoProbePort videoProbePort;

    public UploadHomepageVideoUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageVideoProbePort videoProbePort
    ) {
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.videoProbePort = Objects.requireNonNull(videoProbePort, "videoProbePort must not be null");
    }

    public AdminHomepageMediaCandidateDTO execute(
            InputStream content,
            long declaredSizeBytes,
            String rawMimeType,
            String rawFilename,
            HomepageSceneKey sceneKey,
            HomepageMediaSlotKey slotKey
    ) {
        return executeForScene(content, declaredSizeBytes, rawMimeType, rawFilename,
                sceneKey != null ? sceneKey.name() : null, slotKey, true);
    }

    public AdminHomepageMediaCandidateDTO execute(
            InputStream content,
            long declaredSizeBytes,
            String rawMimeType,
            String rawFilename,
            HomepageSceneKey sceneKey,
            HomepageMediaSlotKey slotKey,
            boolean publicStorageAcknowledged
    ) {
        return executeForScene(content, declaredSizeBytes, rawMimeType, rawFilename,
                sceneKey != null ? sceneKey.name() : null, slotKey, publicStorageAcknowledged);
    }

    public AdminHomepageMediaCandidateDTO executeForScene(
            InputStream content,
            long declaredSizeBytes,
            String rawMimeType,
            String rawFilename,
            String rawSceneKey,
            HomepageMediaSlotKey slotKey,
            boolean publicStorageAcknowledged
    ) {
        return executeForSceneWithPoster(
                content, declaredSizeBytes, rawMimeType, rawFilename, rawSceneKey, slotKey,
                publicStorageAcknowledged, false, null, null
        ).video();
    }

    public VideoUploadWithPosterResult executeForSceneWithPoster(
            InputStream content,
            long declaredSizeBytes,
            String rawMimeType,
            String rawFilename,
            String rawSceneKey,
            HomepageMediaSlotKey slotKey,
            boolean publicStorageAcknowledged,
            boolean generatePoster,
            Integer posterTimestampMs,
            GenerateHomepageVideoPosterUseCase posterUseCase
    ) {
        validateSceneAndSlot(rawSceneKey, slotKey);
        if (content == null) {
            throw new IllegalArgumentException("Vui lòng chọn tệp video MP4 hợp lệ.");
        }

        boolean isMobile = slotKey == HomepageMediaSlotKey.MOBILE_VIDEO;
        long maxBytes = isMobile ? MAX_MOBILE_VIDEO_BYTES : MAX_DESKTOP_VIDEO_BYTES;
        String maxLabel = isMobile ? "5 MB" : "10 MB";

        if (declaredSizeBytes <= 0) {
            throw new IllegalArgumentException("Tệp video rỗng. Vui lòng chọn tệp MP4 khác.");
        }
        if (declaredSizeBytes > maxBytes) {
            throw new VideoPayloadTooLargeException(
                    "Video nền " + (isMobile ? "Mobile" : "Desktop") + " vượt quá giới hạn tối đa " + maxLabel + "."
            );
        }

        String safeFilename = normalizeAndValidateFilename(rawFilename);
        validateDeclaredMimeType(rawMimeType);

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("homepage-video-upload-", ".mp4");
            long actualBytes = spoolWithLimit(content, tempFile, maxBytes, isMobile, maxLabel);
            if (actualBytes <= 0) {
                throw new IllegalArgumentException("Tệp video rỗng. Vui lòng chọn tệp MP4 khác.");
            }

            validateMp4ContainerSignature(tempFile);
            HomepageVideoProbeMetadata probe = videoProbePort.probe(tempFile);
            validateProbedMetadata(probe, actualBytes, isMobile);

            HomepageMediaAssetInfo uploaded;
            try (InputStream uploadIn = Files.newInputStream(tempFile)) {
                uploaded = mediaGateway.uploadHomepageVideo(uploadIn, actualBytes, CANONICAL_VIDEO_MIME, safeFilename);
            }

            // Owner policy (CLOSE01 Addendum): newly uploaded eligible decorative videos are immediately usable
            // without a separate manual rights-approval step; do not fabricate approval DB rows/notes.
            boolean publishEligible = "ACTIVE".equals(uploaded.status())
                    && "PUBLIC".equals(uploaded.visibility())
                    && !uploaded.protectedMediaSource()
                    && uploaded.publicDeliveryUrl() != null && !uploaded.publicDeliveryUrl().isBlank();
            AdminHomepageMediaCandidateDTO videoDto = new AdminHomepageMediaCandidateDTO(
                    uploaded.assetId(),
                    uploaded.currentVersionId(),
                    uploaded.currentVersionNumber(),
                    uploaded.mediaType(),
                    uploaded.visibility(),
                    uploaded.status(),
                    uploaded.originalFilename(),
                    uploaded.mimeType(),
                    uploaded.sizeBytes(),
                    uploaded.publicDeliveryUrl(),
                    uploaded.thumbnailUrl(),
                    uploaded.protectedMediaSource(),
                    HomepageRightsStatus.PENDING_RIGHTS.name(),
                    publishEligible
            );

            AdminHomepageMediaCandidateDTO posterDto = null;
            HomepagePosterProvenance posterProvenance = null;
            boolean posterReused = false;
            String posterError = null;

            if (generatePoster && posterUseCase != null && uploaded.assetId() != null && uploaded.currentVersionId() != null) {
                try {
                    GenerateHomepageVideoPosterUseCase.VideoPosterResult posterResult =
                            posterUseCase.generateFromLocalValidatedVideo(
                                    tempFile,
                                    probe.durationSeconds(),
                                    uploaded.assetId(),
                                    uploaded.currentVersionId(),
                                    safeFilename,
                                    posterTimestampMs
                            );
                    posterDto = posterResult.poster();
                    posterProvenance = posterResult.provenance();
                    posterReused = posterResult.reusedExisting();
                } catch (RuntimeException posterEx) {
                    // Preserve the successfully uploaded R2 video; never delete across providers on poster failure.
                    log.warn("Automatic poster generation failed after successful Homepage video upload [asset={}]: {}",
                            uploaded.assetId(), posterEx.getMessage());
                    posterError = formatSafePosterError(posterEx);
                }
            }

            return new VideoUploadWithPosterResult(videoDto, posterDto, posterProvenance, posterReused, posterError);
        } catch (IOException ex) {
            throw new IllegalStateException("Không thể xử lý tệp video tải lên.", ex);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    static String formatSafePosterError(RuntimeException ex) {
        if (ex == null) {
            return "Video đã tải lên thành công nhưng chưa tạo được ảnh chờ tự động. Bạn có thể thử tạo lại poster hoặc chọn ảnh chờ thủ công.";
        }
        String msg = ex.getMessage();
        if (msg != null && !msg.isBlank()
                && (msg.contains("ảnh chờ") || msg.contains("poster") || msg.contains("khung hình") || msg.contains("Quá thời gian"))) {
            return msg;
        }
        return "Video đã tải lên thành công nhưng chưa tạo được ảnh chờ tự động. Bạn có thể thử tạo lại poster hoặc chọn ảnh chờ thủ công.";
    }

    public record VideoUploadWithPosterResult(
            AdminHomepageMediaCandidateDTO video,
            AdminHomepageMediaCandidateDTO generatedPoster,
            HomepagePosterProvenance posterProvenance,
            boolean posterReused,
            String posterError
    ) {
    }

    static void validateSceneAndSlot(String rawSceneKey, HomepageMediaSlotKey slotKey) {
        if (rawSceneKey == null || rawSceneKey.isBlank() || slotKey == null || !slotKey.isVideoSlot()) {
            throw new IllegalArgumentException("Vị trí tải video nền không hợp lệ.");
        }
        String normalizedKey = HomepageSceneId.normalizeKey(rawSceneKey)
                .orElseThrow(() -> new IllegalArgumentException("Mã phân cảnh không hợp lệ cho video nền."));
        if (HomepageSceneId.isCustomKey(normalizedKey)) {
            // Custom cinematic scenes support both Desktop and Mobile decorative MP4 video.
            return;
        }
        HomepageSceneKey sceneKey = HomepageSceneId.toCoreKey(normalizedKey)
                .orElseThrow(() -> new IllegalArgumentException("Mã phân cảnh không hợp lệ cho video nền."));
        if (slotKey == HomepageMediaSlotKey.DESKTOP_VIDEO && !sceneKey.supportsDesktopVideo()) {
            throw new IllegalArgumentException("Phân cảnh " + sceneKey.displayName() + " không hỗ trợ video nền Desktop.");
        }
        if (slotKey == HomepageMediaSlotKey.MOBILE_VIDEO && !sceneKey.supportsMobileVideo()) {
            throw new IllegalArgumentException("Phân cảnh " + sceneKey.displayName() + " không hỗ trợ video nền Mobile.");
        }
    }

    static String normalizeAndValidateFilename(String rawFilename) {
        String base = (rawFilename == null) ? "" : rawFilename.trim();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        if (base.isBlank() || !base.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            throw new IllegalArgumentException("Chỉ hỗ trợ video định dạng MP4 (.mp4).");
        }
        if (base.length() > 160) {
            base = base.substring(base.length() - 160);
        }
        return base;
    }

    static void validateDeclaredMimeType(String rawMimeType) {
        if (rawMimeType == null || rawMimeType.isBlank()) {
            return;
        }
        String normalized = rawMimeType.trim().toLowerCase(Locale.ROOT);
        int semi = normalized.indexOf(';');
        if (semi >= 0) {
            normalized = normalized.substring(0, semi).trim();
        }
        if (!CANONICAL_VIDEO_MIME.equals(normalized) && !"application/octet-stream".equals(normalized)) {
            throw new IllegalArgumentException("Chỉ hỗ trợ video định dạng MP4 (video/mp4).");
        }
    }

    private static long spoolWithLimit(
            InputStream content,
            Path tempFile,
            long maxBytes,
            boolean isMobile,
            String maxLabel
    ) throws IOException {
        long total = 0L;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(tempFile)) {
            int read;
            while ((read = content.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new VideoPayloadTooLargeException(
                            "Video nền " + (isMobile ? "Mobile" : "Desktop") + " vượt quá giới hạn tối đa " + maxLabel + "."
                    );
                }
                out.write(buffer, 0, read);
            }
            out.flush();
        }
        return total;
    }

    static void validateMp4ContainerSignature(Path file) throws IOException {
        byte[] header = new byte[32];
        int read;
        try (InputStream in = Files.newInputStream(file)) {
            read = in.readNBytes(header, 0, header.length);
        }
        if (read < 12) {
            throw new IllegalArgumentException("Tệp video MP4 không hợp lệ hoặc bị hỏng.");
        }
        if (header[4] != 'f' || header[5] != 't' || header[6] != 'y' || header[7] != 'p') {
            throw new IllegalArgumentException("Chữ ký tệp không khớp định dạng MP4 hợp lệ.");
        }
        String majorBrand = new String(header, 8, 4, StandardCharsets.US_ASCII);
        if (!ALLOWED_MP4_BRANDS.contains(majorBrand)) {
            throw new IllegalArgumentException("Định dạng container MP4 (" + majorBrand.trim() + ") không được hỗ trợ cho video nền.");
        }
    }

    static void validateProbedMetadata(HomepageVideoProbeMetadata meta, long actualBytes, boolean isMobile) {
        if (meta == null) {
            throw new IllegalArgumentException("Không thể xác minh thông tin luồng video MP4.");
        }
        String fmt = meta.formatName() == null ? "" : meta.formatName().toLowerCase(Locale.ROOT);
        if (!fmt.contains("mp4") && !fmt.contains("mov")) {
            throw new IllegalArgumentException("Tệp tải lên không phải container MP4 hợp lệ.");
        }
        if (meta.videoStreamCount() != 1) {
            throw new IllegalArgumentException("Video nền phải chứa đúng 1 luồng hình ảnh hợp lệ.");
        }

        List<String> failedChecks = new ArrayList<>();
        String primaryMessage = null;

        if (!"h264".equalsIgnoreCase(meta.videoCodec())) {
            failedChecks.add("CODEC");
            primaryMessage = "Video nền chỉ hỗ trợ mã hóa H.264 (AVC) — tệp hiện dùng codec "
                    + (meta.videoCodec() == null || meta.videoCodec().isBlank() ? "không xác định" : meta.videoCodec()) + ".";
        }
        if (meta.audioStreamCount() > 0) {
            failedChecks.add("AUDIO");
            if (primaryMessage == null) {
                primaryMessage = "Video nền trang chủ không được chứa âm thanh (phát hiện "
                        + meta.audioStreamCount() + " luồng âm thanh; hãy xuất tệp MP4 không âm thanh hoặc dùng công cụ Chuẩn hóa video).";
            }
        }

        double maxDuration = isMobile ? MAX_MOBILE_DURATION_SECONDS : MAX_DESKTOP_DURATION_SECONDS;
        if (meta.durationSeconds() < MIN_DURATION_SECONDS || meta.durationSeconds() > maxDuration) {
            failedChecks.add("DURATION");
            if (primaryMessage == null) {
                primaryMessage = String.format(
                        Locale.ROOT,
                        "Thời lượng video nền %s hiện là %.1f giây (yêu cầu trong khoảng 1–%d giây).",
                        isMobile ? "Mobile" : "Desktop",
                        meta.durationSeconds(),
                        (int) maxDuration
                );
            }
        }

        boolean badDimensions = isMobile
                ? (meta.width() < 360 || meta.width() > 1080 || meta.height() < 480 || meta.height() > 1920)
                : (meta.width() < 640 || meta.width() > 1920 || meta.height() < 360 || meta.height() > 1080);
        if (badDimensions) {
            failedChecks.add("DIMENSIONS");
            if (primaryMessage == null) {
                primaryMessage = isMobile
                        ? "Kích thước video Mobile hiện là " + meta.width() + "×" + meta.height()
                        + " px (yêu cầu trong khoảng 360×480 đến 1080×1920 px)."
                        : "Kích thước video Desktop hiện là " + meta.width() + "×" + meta.height()
                        + " px (yêu cầu trong khoảng 640×360 đến 1920×1080 px).";
            }
        }

        long effectiveBitrate = meta.bitRateBps() > 0
                ? meta.bitRateBps()
                : Math.round((actualBytes * 8.0d) / Math.max(0.1d, meta.durationSeconds()));
        long maxBitrate = isMobile ? MAX_MOBILE_BITRATE_BPS : MAX_DESKTOP_BITRATE_BPS;
        if (effectiveBitrate > maxBitrate) {
            failedChecks.add("BITRATE");
            if (primaryMessage == null) {
                primaryMessage = String.format(
                        Locale.ROOT,
                        "Tốc độ bit video hiện khoảng %.1f Mbps, vượt quá giới hạn tối đa %d Mbps.",
                        effectiveBitrate / 1_000_000.0d,
                        maxBitrate / 1_000_000L
                );
            }
        }

        if (!failedChecks.isEmpty()) {
            boolean minDimSufficient = isMobile
                    ? (meta.width() >= 360 && meta.height() >= 480)
                    : (meta.width() >= 640 && meta.height() >= 360);
            boolean preparable = minDimSufficient
                    && meta.width() <= 4096
                    && meta.height() <= 4096
                    && meta.durationSeconds() >= MIN_DURATION_SECONDS
                    && meta.durationSeconds() <= 120.0d;
            boolean durationExceeded = meta.durationSeconds() > maxDuration;
            boolean nativeAspectCompatible = isNativeAspectCompatibleAfterDownscale(meta.width(), meta.height(), isMobile);
            boolean autoPreparable = preparable && nativeAspectCompatible && !durationExceeded;
            VideoDiagnostics diagnostics = new VideoDiagnostics(
                    meta.width(),
                    meta.height(),
                    Math.round(meta.durationSeconds() * 100.0d) / 100.0d,
                    effectiveBitrate,
                    meta.videoCodec(),
                    meta.audioStreamCount(),
                    actualBytes,
                    preparable,
                    autoPreparable,
                    nativeAspectCompatible,
                    durationExceeded,
                    List.copyOf(failedChecks)
            );
            throw new HomepageVideoValidationException(primaryMessage, diagnostics);
        }
    }

    static boolean isNativeAspectCompatibleAfterDownscale(int width, int height, boolean isMobile) {
        int minW = isMobile ? 360 : 640;
        int maxW = isMobile ? 1080 : 1920;
        int minH = isMobile ? 480 : 360;
        int maxH = isMobile ? 1920 : 1080;
        if (width < minW || height < minH || width > 4096 || height > 4096) {
            return false;
        }
        int targetW = width & ~1;
        int targetH = height & ~1;
        if (targetW > maxW || targetH > maxH) {
            double scale = Math.min((double) maxW / (double) targetW, (double) maxH / (double) targetH);
            targetW = Math.max(0, ((int) Math.floor(targetW * scale)) & ~1);
            targetH = Math.max(0, ((int) Math.floor(targetH * scale)) & ~1);
        }
        return targetW >= minW && targetH >= minH && targetW <= maxW && targetH <= maxH;
    }

    public record VideoDiagnostics(
            int width,
            int height,
            double durationSeconds,
            long bitRateBps,
            String videoCodec,
            int audioStreamCount,
            long sizeBytes,
            boolean preparable,
            boolean autoPreparable,
            boolean nativeAspectCompatible,
            boolean durationExceeded,
            List<String> failedChecks
    ) {
        public VideoDiagnostics(
                int width,
                int height,
                double durationSeconds,
                long bitRateBps,
                String videoCodec,
                int audioStreamCount,
                long sizeBytes,
                boolean preparable,
                List<String> failedChecks
        ) {
            this(
                    width, height, durationSeconds, bitRateBps, videoCodec, audioStreamCount, sizeBytes,
                    preparable, preparable, true, false, failedChecks
            );
        }
    }

    public static final class HomepageVideoValidationException extends IllegalArgumentException {
        private final VideoDiagnostics diagnostics;

        public HomepageVideoValidationException(String message, VideoDiagnostics diagnostics) {
            super(message);
            this.diagnostics = diagnostics;
        }

        public VideoDiagnostics diagnostics() {
            return diagnostics;
        }
    }

    public static final class VideoPayloadTooLargeException extends IllegalArgumentException {
        public VideoPayloadTooLargeException(String message) {
            super(message);
        }
    }
}
