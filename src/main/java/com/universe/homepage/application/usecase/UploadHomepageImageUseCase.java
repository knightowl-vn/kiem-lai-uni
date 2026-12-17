package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Validates, spools, and uploads a Homepage artwork image through the authoritative Media module contract
 * (UIUX-HOME06C.1).
 *
 * <p>Invariants:
 * <ul>
 *   <li>Accepts only JPEG, PNG, and WEBP images up to 10 MiB, verified by declared MIME type, filename extension,
 *       actual streamed byte length, and binary magic-byte header signature.</li>
 *   <li>Server-controlled {@code homepage} client tag assignment via {@link HomepageMediaGatewayPort}.</li>
 *   <li>Never auto-grants {@link HomepageRightsStatus#PUBLIC_RIGHTS_APPROVED}, never auto-saves the Homepage draft,
 *       never publishes, and never mutates the public Homepage cache.</li>
 * </ul>
 */
@Service
public class UploadHomepageImageUseCase {

    public static final long MAX_IMAGE_SIZE_BYTES = 10L * 1024 * 1024; // 10 MiB
    public static final Set<String> SUPPORTED_MIME_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp");
    private static final int MAX_FILENAME_LENGTH = 200;

    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;

    public UploadHomepageImageUseCase(
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
    }

    public AdminHomepageMediaCandidateDTO execute(
            InputStream content,
            long declaredSizeBytes,
            String contentType,
            String originalFilename
    ) {
        if (content == null) {
            throw new IllegalArgumentException("Vui lòng chọn một tệp ảnh hợp lệ.");
        }
        if (declaredSizeBytes <= 0) {
            throw new IllegalArgumentException("Tệp ảnh không được để trống.");
        }
        if (declaredSizeBytes > MAX_IMAGE_SIZE_BYTES) {
            throw new IllegalArgumentException("Ảnh tải lên không được vượt quá 10 MB.");
        }

        String normalizedMime = normalizeMime(contentType);
        if (!SUPPORTED_MIME_TYPES.contains(normalizedMime)) {
            throw new IllegalArgumentException("Chỉ hỗ trợ ảnh định dạng JPG, PNG hoặc WEBP.");
        }

        String normalizedFilename = normalizeFilename(originalFilename);
        String extension = extractExtension(normalizedFilename);
        if (!SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new IllegalArgumentException("Đuôi tệp không hợp lệ. Chỉ hỗ trợ JPG, PNG hoặc WEBP.");
        }

        Path spoolFile = null;
        try {
            try {
                spoolFile = Files.createTempFile("homepage-upload-spool-", ".tmp");
            } catch (IOException ex) {
                throw new UncheckedIOException("Không thể tạo tệp tạm để xử lý ảnh tải lên.", ex);
            }

            byte[] header = new byte[12];
            int headerRead = 0;
            long actualSizeBytes = 0;
            try (OutputStream out = Files.newOutputStream(spoolFile)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = content.read(buffer)) != -1) {
                    if (headerRead < header.length) {
                        int toCopy = Math.min(read, header.length - headerRead);
                        System.arraycopy(buffer, 0, header, headerRead, toCopy);
                        headerRead += toCopy;
                    }
                    actualSizeBytes += read;
                    if (actualSizeBytes > MAX_IMAGE_SIZE_BYTES) {
                        throw new IllegalArgumentException("Ảnh tải lên không được vượt quá 10 MB.");
                    }
                    out.write(buffer, 0, read);
                }
            } catch (IOException ex) {
                throw new UncheckedIOException("Không thể đọc dữ liệu ảnh tải lên.", ex);
            }

            if (actualSizeBytes == 0) {
                throw new IllegalArgumentException("Tệp ảnh không được để trống.");
            }

            if (!matchesMagicBytes(normalizedMime, header, headerRead)) {
                throw new IllegalArgumentException("Nội dung tệp không khớp định dạng ảnh JPG, PNG hoặc WEBP.");
            }

            HomepageMediaAssetInfo uploaded;
            try (InputStream uploadIn = Files.newInputStream(spoolFile)) {
                uploaded = mediaGateway.uploadHomepageImage(
                        uploadIn,
                        actualSizeBytes,
                        normalizedMime,
                        normalizedFilename
                );
            } catch (IOException ex) {
                throw new UncheckedIOException("Không thể đọc tệp tạm để gửi sang hệ thống Media.", ex);
            }

            // Owner policy (CLOSE01 Addendum): do not fabricate approval rows/notes; newly uploaded eligible
            // assets are immediately usable unless explicitly REVOKED.
            HomepageRightsStatus rights = rightsRepository.findRightsByAssetVersion(
                    uploaded.assetId(),
                    uploaded.currentVersionId()
            );
            if (rights == null) {
                rights = HomepageRightsStatus.PENDING_RIGHTS;
            }
            boolean publishEligible = "ACTIVE".equals(uploaded.status())
                    && "PUBLIC".equals(uploaded.visibility())
                    && !uploaded.protectedMediaSource()
                    && HomepageRightsStatus.isPermittedForHomepage(rights)
                    && uploaded.publicDeliveryUrl() != null && !uploaded.publicDeliveryUrl().isBlank();

            return new AdminHomepageMediaCandidateDTO(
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
                    rights.name(),
                    publishEligible
            );
        } finally {
            if (spoolFile != null) {
                try {
                    Files.deleteIfExists(spoolFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String normalizeMime(String contentType) {
        if (contentType == null) {
            return "";
        }
        String trimmed = contentType.trim().toLowerCase(Locale.ROOT);
        int semi = trimmed.indexOf(';');
        return semi >= 0 ? trimmed.substring(0, semi).trim() : trimmed;
    }

    private static String normalizeFilename(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new IllegalArgumentException("Tên tệp ảnh không hợp lệ.");
        }
        String normalized = originalFilename.trim().replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash < normalized.length() - 1) {
            normalized = normalized.substring(lastSlash + 1);
        }
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("Tên tệp ảnh không hợp lệ.");
        }
        if (normalized.length() > MAX_FILENAME_LENGTH) {
            String ext = extractExtension(normalized);
            int maxBase = MAX_FILENAME_LENGTH - (ext.isEmpty() ? 0 : ext.length() + 1);
            normalized = normalized.substring(0, Math.max(1, maxBase)) + (ext.isEmpty() ? "" : "." + ext);
        }
        return normalized;
    }

    private static String extractExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean matchesMagicBytes(String mime, byte[] h, int len) {
        return switch (mime) {
            case "image/jpeg" -> len >= 3
                    && (h[0] & 0xFF) == 0xFF
                    && (h[1] & 0xFF) == 0xD8
                    && (h[2] & 0xFF) == 0xFF;
            case "image/png" -> len >= 8
                    && (h[0] & 0xFF) == 0x89
                    && (h[1] & 0xFF) == 0x50
                    && (h[2] & 0xFF) == 0x4E
                    && (h[3] & 0xFF) == 0x47
                    && (h[4] & 0xFF) == 0x0D
                    && (h[5] & 0xFF) == 0x0A
                    && (h[6] & 0xFF) == 0x1A
                    && (h[7] & 0xFF) == 0x0A;
            case "image/webp" -> len >= 12
                    && (h[0] & 0xFF) == 0x52
                    && (h[1] & 0xFF) == 0x49
                    && (h[2] & 0xFF) == 0x46
                    && (h[3] & 0xFF) == 0x46
                    && (h[8] & 0xFF) == 0x57
                    && (h[9] & 0xFF) == 0x45
                    && (h[10] & 0xFF) == 0x42
                    && (h[11] & 0xFF) == 0x50;
            default -> false;
        };
    }
}
