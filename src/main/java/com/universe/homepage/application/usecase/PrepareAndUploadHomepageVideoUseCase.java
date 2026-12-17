package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort.VideoPrepareSpec;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * Explicit opt-in decorative video preparation & normalization use case (UIUX-HOME06C.2C-CLOSE03).
 *
 * <p>Allows administrators to normalize non-compliant MP4 uploads (oversized resolution, portrait/landscape
 * crop with user focal framing, segment trimming, audio stripping, H.264 encoding, bitrate/size optimization)
 * while strictly preserving:
 * <ul>
 *     <li>Separate bounded source-input ceilings ({@code <= 50 MiB}, {@code <= 120s}, {@code <= 4096x4096}).</li>
 *     <li>Explicit user confirmation gate ({@code confirmPrepare == true}).</li>
 *     <li>Never upscaling low-resolution sources or distorting aspect ratio.</li>
 *     <li>Post-preparation FFprobe validation against the exact final Desktop/Mobile upload policy before R2 upload.</li>
 *     <li>Zero MS08 HLS enqueue; uploads strictly through {@code r2-homepage} immutable keys.</li>
 * </ul>
 */
@Service
public class PrepareAndUploadHomepageVideoUseCase {

    public static final long MAX_PREPARE_SOURCE_BYTES = 50L * 1024L * 1024L; // 50 MiB bounded input
    public static final double MAX_PREPARE_SOURCE_DURATION_SECONDS = 120.0d;
    public static final int MAX_PREPARE_SOURCE_DIMENSION = 4096;

    private static final Logger log = LoggerFactory.getLogger(PrepareAndUploadHomepageVideoUseCase.class);
    private static final int BUFFER_SIZE = 8192;
    private static final long DESKTOP_MAX_TARGET_KBPS = 5_500L;
    private static final long MOBILE_MAX_TARGET_KBPS = 2_800L;
    private static final long MIN_TARGET_KBPS = 400L;

    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageVideoProbePort videoProbePort;
    private final HomepageVideoPreparePort videoPreparePort;

    public PrepareAndUploadHomepageVideoUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageVideoProbePort videoProbePort,
            HomepageVideoPreparePort videoPreparePort
    ) {
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.videoProbePort = Objects.requireNonNull(videoProbePort, "videoProbePort must not be null");
        this.videoPreparePort = Objects.requireNonNull(videoPreparePort, "videoPreparePort must not be null");
    }

    public record PrepareHomepageVideoCommand(
            InputStream content,
            long declaredSizeBytes,
            String rawMimeType,
            String rawFilename,
            String rawSceneKey,
            HomepageMediaSlotKey slotKey,
            boolean userConfirmed,
            String aspectMode,
            int focalX,
            int focalY,
            double trimStartSeconds,
            Double trimDurationSeconds
    ) {
    }

    public AdminHomepageMediaCandidateDTO execute(PrepareHomepageVideoCommand cmd) {
        return executeWithPoster(cmd, false, null, null).video();
    }

    public UploadHomepageVideoUseCase.VideoUploadWithPosterResult executeWithPoster(
            PrepareHomepageVideoCommand cmd,
            boolean generatePoster,
            Integer posterTimestampMs,
            GenerateHomepageVideoPosterUseCase posterUseCase
    ) {
        Objects.requireNonNull(cmd, "command must not be null");
        if (!cmd.userConfirmed()) {
            throw new IllegalArgumentException("Cần xác nhận rõ ràng của quản trị viên trước khi chuẩn hóa video.");
        }
        UploadHomepageVideoUseCase.validateSceneAndSlot(cmd.rawSceneKey(), cmd.slotKey());
        if (cmd.content() == null) {
            throw new IllegalArgumentException("Vui lòng chọn tệp video MP4 hợp lệ.");
        }
        if (cmd.declaredSizeBytes() <= 0L) {
            throw new IllegalArgumentException("Tệp video rỗng. Vui lòng chọn tệp MP4 khác.");
        }
        if (cmd.declaredSizeBytes() > MAX_PREPARE_SOURCE_BYTES) {
            throw new UploadHomepageVideoUseCase.VideoPayloadTooLargeException(
                    "Tệp video nguồn vượt quá giới hạn tối đa 50 MB cho phép chuẩn hóa trên máy chủ."
            );
        }
        if (!videoPreparePort.isEnabled()) {
            throw new HomepageVideoPreparePort.HomepageVideoPrepareUnavailableException(
                    "Tính năng chuẩn hóa video trên máy chủ hiện đang tắt để bảo vệ tài nguyên. Vui lòng nén/cắt video MP4 (H.264, không âm thanh) trên thiết bị rồi tải lên.",
                    null
            );
        }

        String safeFilename = UploadHomepageVideoUseCase.normalizeAndValidateFilename(cmd.rawFilename());
        UploadHomepageVideoUseCase.validateDeclaredMimeType(cmd.rawMimeType());

        boolean isMobile = cmd.slotKey() == HomepageMediaSlotKey.MOBILE_VIDEO;
        long finalMaxBytes = isMobile
                ? UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES
                : UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES;

        Path sourceTemp = null;
        Path preparedTemp = null;
        try {
            sourceTemp = Files.createTempFile("homepage-video-src-", ".mp4");
            long spooledSourceBytes = spoolBounded(cmd.content(), sourceTemp, MAX_PREPARE_SOURCE_BYTES);
            if (spooledSourceBytes <= 0L) {
                throw new IllegalArgumentException("Tệp video rỗng. Vui lòng chọn tệp MP4 khác.");
            }

            UploadHomepageVideoUseCase.validateMp4ContainerSignature(sourceTemp);
            HomepageVideoProbeMetadata sourceMeta = videoProbePort.probe(sourceTemp);
            VideoPrepareSpec spec = computeSafePrepareSpec(
                    sourceMeta,
                    isMobile,
                    cmd.aspectMode(),
                    cmd.focalX(),
                    cmd.focalY(),
                    cmd.trimStartSeconds(),
                    cmd.trimDurationSeconds(),
                    finalMaxBytes
            );

            preparedTemp = Files.createTempFile("homepage-video-prepared-", ".mp4");
            videoPreparePort.prepare(sourceTemp, preparedTemp, spec);

            long preparedBytes = Files.size(preparedTemp);
            if (preparedBytes <= 0L) {
                throw new IllegalArgumentException("Tệp video sau khi chuẩn hóa rỗng hoặc không hợp lệ.");
            }
            if (preparedBytes > finalMaxBytes) {
                throw new UploadHomepageVideoUseCase.VideoPayloadTooLargeException(
                        "Video sau khi chuẩn hóa vẫn vượt quá giới hạn " + (isMobile ? "5 MB" : "10 MB")
                                + ". Hãy rút ngắn thời lượng đoạn video rồi thử lại."
                );
            }

            // Mandatory post-preparation validation against exact final Homepage policy BEFORE R2 upload
            UploadHomepageVideoUseCase.validateMp4ContainerSignature(preparedTemp);
            HomepageVideoProbeMetadata preparedMeta = videoProbePort.probe(preparedTemp);
            UploadHomepageVideoUseCase.validateProbedMetadata(preparedMeta, preparedBytes, isMobile);

            HomepageMediaAssetInfo uploaded;
            try (InputStream uploadIn = Files.newInputStream(preparedTemp)) {
                uploaded = mediaGateway.uploadHomepageVideo(
                        uploadIn,
                        preparedBytes,
                        UploadHomepageVideoUseCase.CANONICAL_VIDEO_MIME,
                        safeFilename
                );
            }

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
                    // Extract strictly from final normalized preparedTemp (never un-normalized sourceTemp)
                    GenerateHomepageVideoPosterUseCase.VideoPosterResult posterResult =
                            posterUseCase.generateFromLocalValidatedVideo(
                                    preparedTemp,
                                    preparedMeta.durationSeconds(),
                                    uploaded.assetId(),
                                    uploaded.currentVersionId(),
                                    safeFilename,
                                    posterTimestampMs
                            );
                    posterDto = posterResult.poster();
                    posterProvenance = posterResult.provenance();
                    posterReused = posterResult.reusedExisting();
                } catch (RuntimeException posterEx) {
                    log.warn("Automatic poster generation failed after prepared Homepage video upload [asset={}]: {}",
                            uploaded.assetId(), posterEx.getMessage());
                    posterError = UploadHomepageVideoUseCase.formatSafePosterError(posterEx);
                }
            }

            return new UploadHomepageVideoUseCase.VideoUploadWithPosterResult(
                    videoDto, posterDto, posterProvenance, posterReused, posterError
            );
        } catch (IOException ex) {
            throw new IllegalStateException("Không thể xử lý tệp video chuẩn hóa.", ex);
        } finally {
            deleteQuietly(sourceTemp);
            deleteQuietly(preparedTemp);
        }
    }

    /**
     * Computes deterministic, aspect-ratio-preserving crop, downscale, trim, and bitrate parameters.
     * Never upscales low-resolution sources and never stretches aspect ratio.
     */
    public static VideoPrepareSpec computeSafePrepareSpec(
            HomepageVideoProbeMetadata src,
            boolean isMobile,
            String rawAspectMode,
            int rawFocalX,
            int rawFocalY,
            double rawTrimStart,
            Double rawTrimDuration,
            long finalMaxBytes
    ) {
        if (src == null) {
            throw new IllegalArgumentException("Không thể đọc thông tin tệp video nguồn.");
        }
        String fmt = src.formatName() == null ? "" : src.formatName().toLowerCase(Locale.ROOT);
        if (!fmt.contains("mp4") && !fmt.contains("mov")) {
            throw new IllegalArgumentException("Tệp nguồn không phải container MP4 hợp lệ.");
        }
        if (src.videoStreamCount() != 1 || src.width() <= 0 || src.height() <= 0) {
            throw new IllegalArgumentException("Video nguồn phải chứa đúng 1 luồng hình ảnh hợp lệ.");
        }
        if (src.width() > MAX_PREPARE_SOURCE_DIMENSION || src.height() > MAX_PREPARE_SOURCE_DIMENSION) {
            throw new IllegalArgumentException(
                    "Độ phân giải tệp nguồn (" + src.width() + "×" + src.height()
                            + " px) vượt quá giới hạn tối đa 4096×4096 px cho chuẩn hóa máy chủ."
            );
        }
        if (src.durationSeconds() < UploadHomepageVideoUseCase.MIN_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    String.format(Locale.ROOT, "Video nguồn quá ngắn (%.1f giây; tối thiểu 1 giây).", src.durationSeconds())
            );
        }
        if (src.durationSeconds() > MAX_PREPARE_SOURCE_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    String.format(Locale.ROOT, "Video nguồn quá dài (%.1f giây; tối đa 120 giây để chuẩn hóa trên máy chủ).", src.durationSeconds())
            );
        }

        int minW = isMobile ? 360 : 640;
        int maxW = isMobile ? 1080 : 1920;
        int minH = isMobile ? 480 : 360;
        int maxH = isMobile ? 1920 : 1080;

        if (src.width() < minW || src.height() < minH) {
            throw new IllegalArgumentException(
                    "Video nguồn có độ phân giải " + src.width() + "×" + src.height()
                            + " px thấp hơn mức tối thiểu " + minW + "×" + minH
                            + " px (hệ thống không tự phóng to video chất lượng thấp)."
            );
        }

        int focalX = Math.max(0, Math.min(100, rawFocalX));
        int focalY = Math.max(0, Math.min(100, rawFocalY));
        double targetAspect = resolveTargetAspect(rawAspectMode, src.width(), src.height());

        // 1. Largest sub-rectangle of desired aspect ratio fitting inside src without upscaling or distortion
        int cropW;
        int cropH;
        if (targetAspect <= 0.0d) {
            cropW = toEvenDown(src.width());
            cropH = toEvenDown(src.height());
        } else {
            double srcAspect = (double) src.width() / (double) src.height();
            if (srcAspect > targetAspect) {
                cropH = toEvenDown(src.height());
                cropW = toEvenDown((int) Math.floor(cropH * targetAspect));
            } else {
                cropW = toEvenDown(src.width());
                cropH = toEvenDown((int) Math.floor(cropW / targetAspect));
            }
        }
        cropW = Math.min(toEvenDown(src.width()), cropW);
        cropH = Math.min(toEvenDown(src.height()), cropH);

        if (cropW < minW || cropH < minH) {
            throw new IllegalArgumentException(
                    "Sau khi cắt theo tỷ lệ đã chọn, kích thước khung hình còn " + cropW + "×" + cropH
                            + " px, thấp hơn mức tối thiểu " + minW + "×" + minH
                            + " px (không phóng to video). Hãy chọn tỷ lệ khác hoặc nguồn độ phân giải cao hơn."
            );
        }

        int maxOffsetX = Math.max(0, src.width() - cropW);
        int maxOffsetY = Math.max(0, src.height() - cropH);
        int cropX = toEvenDown((int) Math.round(maxOffsetX * (focalX / 100.0d)));
        int cropY = toEvenDown((int) Math.round(maxOffsetY * (focalY / 100.0d)));

        // 2. Uniform aspect-ratio-preserving downscale ONLY when cropped region exceeds slot bounds
        int targetW = cropW;
        int targetH = cropH;
        if (cropW > maxW || cropH > maxH) {
            double scale = Math.min((double) maxW / (double) cropW, (double) maxH / (double) cropH);
            targetW = toEvenDown((int) Math.floor(cropW * scale));
            targetH = toEvenDown((int) Math.floor(cropH * scale));
        }

        if (targetW < minW || targetH < minH || targetW > maxW || targetH > maxH) {
            throw new IllegalArgumentException(
                    "Tỷ lệ khung hình sau chuẩn hóa (" + targetW + "×" + targetH
                            + " px) không nằm trong giới hạn " + minW + "×" + minH + " đến " + maxW + "×" + maxH
                            + " px cho " + (isMobile ? "Mobile" : "Desktop") + ". Hãy chọn tỷ lệ cắt phù hợp (ví dụ "
                            + (isMobile ? "9:16 hoặc 3:4" : "16:9 hoặc 16:10") + ")."
            );
        }

        // 3. Bounded segment selection (1..15s Desktop, 1..12s Mobile)
        // Never silently slice an arbitrary segment of a longer video when no explicit trim duration was chosen.
        double maxSlotDuration = isMobile
                ? UploadHomepageVideoUseCase.MAX_MOBILE_DURATION_SECONDS
                : UploadHomepageVideoUseCase.MAX_DESKTOP_DURATION_SECONDS;
        double safeStart = (!Double.isFinite(rawTrimStart) || rawTrimStart < 0.0d) ? 0.0d : rawTrimStart;
        if (safeStart >= src.durationSeconds() - UploadHomepageVideoUseCase.MIN_DURATION_SECONDS + 0.001d) {
            throw new IllegalArgumentException("Thời điểm bắt đầu cắt vượt quá thời lượng khả dụng của video nguồn.");
        }
        double availableAfterStart = src.durationSeconds() - safeStart;
        boolean explicitTrimProvided = rawTrimDuration != null && Double.isFinite(rawTrimDuration) && rawTrimDuration > 0.0d;
        if (availableAfterStart > maxSlotDuration && !explicitTrimProvided) {
            throw new IllegalArgumentException(
                    String.format(
                            Locale.ROOT,
                            "Video dài %.1f giây (vượt giới hạn tối đa %d giây). Vui lòng mở Tùy chỉnh nâng cao để chọn đoạn thời gian cắt mong muốn.",
                            src.durationSeconds(),
                            (int) maxSlotDuration
                    )
            );
        }
        double requestedDur = explicitTrimProvided ? rawTrimDuration : availableAfterStart;
        double effectiveDur = Math.min(requestedDur, Math.min(availableAfterStart, maxSlotDuration));
        if (effectiveDur < UploadHomepageVideoUseCase.MIN_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    "Đoạn video được chọn quá ngắn (tối thiểu 1 giây)."
            );
        }
        // Keep a tiny safety margin below maxSlotDuration so container rounding never exceeds 15.0s / 12.0s
        if (effectiveDur > maxSlotDuration - 0.1d) {
            effectiveDur = maxSlotDuration - 0.1d;
        }

        // 4. Bitrate & file-size budget optimization (85% safety margin under finalMaxBytes)
        long sizeBudgetKbps = (long) Math.floor(((finalMaxBytes * 0.85d) * 8.0d) / (effectiveDur * 1000.0d));
        long slotCapKbps = isMobile ? MOBILE_MAX_TARGET_KBPS : DESKTOP_MAX_TARGET_KBPS;
        long targetKbps = Math.max(MIN_TARGET_KBPS, Math.min(slotCapKbps, sizeBudgetKbps));

        return new VideoPrepareSpec(
                cropX, cropY, cropW, cropH,
                targetW, targetH,
                safeStart, effectiveDur,
                targetKbps
        );
    }

    private static double resolveTargetAspect(String rawMode, int srcW, int srcH) {
        String mode = rawMode == null ? "NATIVE" : rawMode.trim().toUpperCase(Locale.ROOT);
        return switch (mode) {
            case "", "NATIVE" -> 0.0d;
            case "16:9" -> 16.0d / 9.0d;
            case "16:10" -> 16.0d / 10.0d;
            case "9:16" -> 9.0d / 16.0d;
            case "3:4" -> 3.0d / 4.0d;
            default -> throw new IllegalArgumentException("Tỷ lệ khung hình cắt video không được hỗ trợ: " + rawMode);
        };
    }

    private static int toEvenDown(int value) {
        return Math.max(0, value & ~1);
    }

    private static long spoolBounded(InputStream content, Path tempFile, long maxBytes) throws IOException {
        long total = 0L;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(tempFile)) {
            int read;
            while ((read = content.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new UploadHomepageVideoUseCase.VideoPayloadTooLargeException(
                            "Tệp video nguồn vượt quá giới hạn tối đa 50 MB cho phép chuẩn hóa trên máy chủ."
                    );
                }
                out.write(buffer, 0, read);
            }
            out.flush();
        }
        return total;
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
    }
}
