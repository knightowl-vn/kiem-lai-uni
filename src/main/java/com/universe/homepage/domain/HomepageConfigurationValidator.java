package com.universe.homepage.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure deterministic server-side validator for Homepage draft saves and publications (Shared Contract v1.1).
 *
 * <p>Never trusts client-side validation or browser overflow flags as authoritative server validation.
 */
public final class HomepageConfigurationValidator {

    public static final int MAX_CHANGE_NOTE_LENGTH = 140;

    private static final Pattern DISALLOWED_MARKUP_OR_SCRIPT = Pattern.compile(
            "(?i)(<\\s*/?\\s*[a-z][^>]*>|javascript:|data:text/html|on[a-z]+\\s*=|https?://)"
    );

    private HomepageConfigurationValidator() {
    }

    /**
     * Validates structural invariants required for saving a draft (hard-rejects schema/bound/security violations).
     */
    public static HomepageValidationResult validateForDraftSave(HomepageConfigurationPayload payload) {
        List<HomepageValidationIssue> blockers = new ArrayList<>();
        List<HomepageValidationIssue> warnings = new ArrayList<>();

        if (payload == null) {
            blockers.add(blocker(null, "payload", "PAYLOAD_REQUIRED", "Dữ liệu cấu hình trang chủ không được để trống."));
            return new HomepageValidationResult(blockers, warnings);
        }

        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig cfg = payload.scene(key);
            if (cfg == null) {
                blockers.add(blocker(key, "scene", "SCENE_MISSING", "Thiếu cấu hình phân cảnh " + key.displayName() + "."));
                continue;
            }
            validateSceneStructure(key, cfg, blockers, warnings);
        }

        return new HomepageValidationResult(blockers, warnings);
    }

    /**
     * Validates both structural invariants and full publication eligibility (required artwork, copy,
     * ACTIVE + PUBLIC + matching MediaType, exact pinned version existence, non-MS08, and PUBLIC_RIGHTS_APPROVED).
     *
     * <p>Looks up each slot by exact {@link HomepageAssetVersionKey} ({@code (assetId, versionId)}) so
     * historical pinned versions are validated independently and never silently replaced by a newer version.
     */
    public static HomepageValidationResult validateForPublishByVersion(
            HomepageConfigurationPayload payload,
            Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> mediaByVersionKey
    ) {
        HomepageValidationResult structural = validateForDraftSave(payload);
        List<HomepageValidationIssue> blockers = new ArrayList<>(structural.blockers());
        List<HomepageValidationIssue> warnings = new ArrayList<>(structural.warnings());

        if (payload == null) {
            return new HomepageValidationResult(blockers, warnings);
        }

        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> safeMediaMap =
                mediaByVersionKey == null ? Map.of() : mediaByVersionKey;

        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig cfg = payload.scene(key);
            if (cfg == null) {
                continue;
            }
            validateRequiredPublishCopy(key, cfg, blockers);
            validateMediaSlotForPublish(key, HomepageMediaSlotKey.DESKTOP_IMAGE, true, cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), safeMediaMap, blockers);
            validateMediaSlotForPublish(key, HomepageMediaSlotKey.MOBILE_IMAGE, true, cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), safeMediaMap, blockers);
            if (cfg.desktopVideoEnabled()) {
                validateMediaSlotForPublish(key, HomepageMediaSlotKey.DESKTOP_VIDEO, true, cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), safeMediaMap, blockers);
            }
            if (cfg.mobileVideoEnabled()) {
                validateMediaSlotForPublish(key, HomepageMediaSlotKey.MOBILE_VIDEO, true, cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), safeMediaMap, blockers);
            }
        }

        return new HomepageValidationResult(blockers, warnings);
    }

    /**
     * Convenience overload indexing a per-asset map into exact version keys for single-version test callers.
     */
    public static HomepageValidationResult validateForPublish(
            HomepageConfigurationPayload payload,
            Map<UUID, HomepageMediaEligibilitySnapshot> mediaById
    ) {
        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> byVersion = new java.util.HashMap<>();
        if (mediaById != null) {
            for (Map.Entry<UUID, HomepageMediaEligibilitySnapshot> entry : mediaById.entrySet()) {
                HomepageMediaEligibilitySnapshot snap = entry.getValue();
                if (snap != null) {
                    byVersion.put(HomepageAssetVersionKey.of(entry.getKey(), snap.resolvedVersionId()), snap);
                    byVersion.put(HomepageAssetVersionKey.of(entry.getKey(), null), snap);
                }
            }
        }
        return validateForPublishByVersion(payload, byVersion);
    }

    public static void validateChangeNote(String changeNote) {
        if (changeNote != null && changeNote.length() > MAX_CHANGE_NOTE_LENGTH) {
            throw new IllegalArgumentException("Ghi chú phiên bản tối đa " + MAX_CHANGE_NOTE_LENGTH + " ký tự.");
        }
        if (changeNote != null && DISALLOWED_MARKUP_OR_SCRIPT.matcher(changeNote).find()) {
            throw new IllegalArgumentException("Ghi chú phiên bản không được chứa HTML, script hoặc liên kết ngoài.");
        }
    }

    private static void validateSceneStructure(
            HomepageSceneKey key,
            HomepageSceneConfig cfg,
            List<HomepageValidationIssue> blockers,
            List<HomepageValidationIssue> warnings
    ) {
        // 1. Focal coordinates (always 0..100 inclusive)
        validatePercent(key, "focalDesktopX", cfg.focalDesktopX(), blockers);
        validatePercent(key, "focalDesktopY", cfg.focalDesktopY(), blockers);
        validatePercent(key, "focalMobileX", cfg.focalMobileX(), blockers);
        validatePercent(key, "focalMobileY", cfg.focalMobileY(), blockers);

        // 2. Unsupported decorative video slot restrictions
        if (!key.supportsDesktopVideo() && (cfg.desktopVideoEnabled() || cfg.desktopVideoAssetId() != null || cfg.desktopVideoVersionId() != null)) {
            blockers.add(blocker(key, "desktopVideoEnabled", "UNSUPPORTED_VIDEO_SLOT",
                    "Phân cảnh " + key.displayName() + " không hỗ trợ video nền Desktop."));
        }
        if (!key.supportsMobileVideo() && (cfg.mobileVideoEnabled() || cfg.mobileVideoAssetId() != null || cfg.mobileVideoVersionId() != null)) {
            blockers.add(blocker(key, "mobileVideoEnabled", "UNSUPPORTED_VIDEO_SLOT",
                    "Phân cảnh " + key.displayName() + " không hỗ trợ video nền Mobile."));
        }

        // 3. Content positioning bounds & Footer fixed-layout invariant
        if (!key.supportsContentPosition()) {
            if (cfg.contentDesktopX() != null || cfg.contentDesktopY() != null
                    || cfg.contentMobileX() != null || cfg.contentMobileY() != null) {
                blockers.add(blocker(key, "contentPosition", "FOOTER_CONTENT_POSITION_FORBIDDEN",
                        "Chân trang có bố cục cố định và không cho phép tùy chỉnh tọa độ nội dung."));
            }
        } else {
            validateNullableRequiredPercent(key, "contentDesktopX", cfg.contentDesktopX(), blockers);
            validateNullableRequiredPercent(key, "contentDesktopY", cfg.contentDesktopY(), blockers);
            validateNullableRequiredPercent(key, "contentMobileX", cfg.contentMobileX(), blockers);
            validateNullableRequiredPercent(key, "contentMobileY", cfg.contentMobileY(), blockers);
        }

        // 4. Typography allowlists, bounds & scene applicability
        if (!key.supportsTypography()) {
            if (cfg.typographyDesktop() != null || cfg.typographyMobile() != null) {
                blockers.add(blocker(key, "typography", "FOOTER_TYPOGRAPHY_FORBIDDEN",
                        "Chân trang không hỗ trợ tùy chỉnh kiểu chữ."));
            }
        } else {
            validateTypography(key, "typographyDesktop", cfg.typographyDesktop(), false, blockers, warnings);
            validateTypography(key, "typographyMobile", cfg.typographyMobile(), true, blockers, warnings);
        }

        // 5. Plain-text copy bounds & anti-HTML/URL/JS check
        validateCopyField(key, "heading", cfg.heading(), key.maxHeadingLength(), blockers);
        validateCopyField(key, "subtitle", cfg.subtitle(), key.maxSubtitleLength(), blockers);
        validateCopyField(key, "tagline", cfg.tagline(), key.maxTaglineLength(), blockers);
        validateCopyField(key, "description", cfg.description(), key.maxDescriptionLength(), blockers);
        validateCopyField(key, "ctaLabel", cfg.ctaLabel(), key.maxCtaLabelLength(), blockers);
        validateCopyField(key, "copyrightLine", cfg.copyrightLine(), key.maxCopyrightLineLength(), blockers);
        if (key == HomepageSceneKey.FOOTER) {
            if (cfg.altText() != null && !cfg.altText().isEmpty()) {
                blockers.add(blocker(key, "altText", "FOOTER_ALT_MUST_BE_EMPTY",
                        "Ảnh chân trời trang trí ở Chân trang phải dùng alt rỗng."));
            }
        } else {
            validateCopyField(key, "altText", cfg.altText(), key.maxAltTextLength(), blockers);
        }
    }

    private static void validateTypography(
            HomepageSceneKey key,
            String prefix,
            HomepageTypographyConfig raw,
            boolean isMobile,
            List<HomepageValidationIssue> blockers,
            List<HomepageValidationIssue> warnings
    ) {
        if (raw == null) {
            return;
        }
        HomepageTypographyConfig t = raw.normalized();

        if (!HomepageTypographyConfig.isAllowedFontFamily(t.fontFamily())) {
            blockers.add(blocker(key, prefix + ".fontFamily", "INVALID_FONT_FAMILY",
                    "Phông chữ không nằm trong danh sách được phép (SOURCE_SERIF_4, BE_VIETNAM_PRO)."));
        }
        if (!HomepageTypographyConfig.isAllowedFontWeight(t.fontWeight())) {
            blockers.add(blocker(key, prefix + ".fontWeight", "INVALID_FONT_WEIGHT",
                    "Độ đậm chữ không hợp lệ (REGULAR, MEDIUM, BOLD)."));
        }
        if (!HomepageTypographyConfig.isValidHexColor(t.textColor())) {
            blockers.add(blocker(key, prefix + ".textColor", "INVALID_TEXT_COLOR",
                    "Màu chữ phải theo định dạng hex 6 ký tự (#RRGGBB)."));
        }
        if (!HomepageTypographyConfig.isAllowedTextAlign(t.textAlign())) {
            blockers.add(blocker(key, prefix + ".textAlign", "INVALID_TEXT_ALIGN",
                    "Căn lề chữ không hợp lệ (LEFT, CENTER, RIGHT)."));
        }

        int hMin = isMobile ? HomepageTypographyConfig.MOBILE_HEADING_MIN : HomepageTypographyConfig.DESKTOP_HEADING_MIN;
        int hMax = isMobile ? HomepageTypographyConfig.MOBILE_HEADING_MAX : HomepageTypographyConfig.DESKTOP_HEADING_MAX;
        int sMin = isMobile ? HomepageTypographyConfig.MOBILE_SUPPORT_MIN : HomepageTypographyConfig.DESKTOP_SUPPORT_MIN;
        int sMax = isMobile ? HomepageTypographyConfig.MOBILE_SUPPORT_MAX : HomepageTypographyConfig.DESKTOP_SUPPORT_MAX;

        if (t.headingScale() != null && (t.headingScale() < hMin || t.headingScale() > hMax)) {
            blockers.add(blocker(key, prefix + ".headingScale", "HEADING_SCALE_OUT_OF_RANGE",
                    "Tỷ lệ cỡ chữ tiêu đề phải trong khoảng " + hMin + "%–" + hMax + "%."));
        }

        if (!key.supportsSubtitleScale()) {
            if (t.subtitleScale() != null && t.subtitleScale() != 100) {
                blockers.add(blocker(key, prefix + ".subtitleScale", "SUBTITLE_SCALE_NOT_APPLICABLE",
                        "Phân cảnh " + key.displayName() + " không hỗ trợ tỷ lệ phụ đề/khẩu hiệu."));
            }
        } else if (t.subtitleScale() != null && (t.subtitleScale() < sMin || t.subtitleScale() > sMax)) {
            blockers.add(blocker(key, prefix + ".subtitleScale", "SUBTITLE_SCALE_OUT_OF_RANGE",
                    "Tỷ lệ phụ đề/khẩu hiệu phải trong khoảng " + sMin + "%–" + sMax + "%."));
        }

        if (!key.supportsDescriptionScale()) {
            if (t.descriptionScale() != null && t.descriptionScale() != 100) {
                blockers.add(blocker(key, prefix + ".descriptionScale", "DESCRIPTION_SCALE_NOT_APPLICABLE",
                        "Phân cảnh " + key.displayName() + " không hỗ trợ tỷ lệ mô tả."));
            }
        } else if (t.descriptionScale() != null && (t.descriptionScale() < sMin || t.descriptionScale() > sMax)) {
            blockers.add(blocker(key, prefix + ".descriptionScale", "DESCRIPTION_SCALE_OUT_OF_RANGE",
                    "Tỷ lệ mô tả phải trong khoảng " + sMin + "%–" + sMax + "%."));
        }

        if (key == HomepageSceneKey.NOVEL && t.textColor() != null) {
            warnings.add(warning(key, prefix + ".textColor", "NOVEL_THEME_CONTRAST_ADVISORY",
                    "Phân cảnh Tiểu thuyết tự đổi nền Sáng/Tối; hãy kiểm tra độ tương phản của màu chữ tùy chỉnh ở cả hai giao diện."));
        }
    }

    private static void validateCopyField(
            HomepageSceneKey key,
            String field,
            String value,
            int maxLen,
            List<HomepageValidationIssue> blockers
    ) {
        if (maxLen == 0) {
            if (value != null && !value.isEmpty()) {
                blockers.add(blocker(key, field, "FIELD_NOT_SUPPORTED",
                        "Trường " + field + " không áp dụng cho phân cảnh " + key.displayName() + "."));
            }
            return;
        }
        if (value == null) {
            return;
        }
        if (value.length() > maxLen) {
            blockers.add(blocker(key, field, "COPY_TOO_LONG",
                    "Trường " + field + " vượt quá giới hạn " + maxLen + " ký tự."));
        }
        if (DISALLOWED_MARKUP_OR_SCRIPT.matcher(value).find()) {
            blockers.add(blocker(key, field, "DISALLOWED_MARKUP_OR_URL",
                    "Trường " + field + " chỉ chấp nhận văn bản thuần (không cho phép HTML, script hoặc URL ngoài)."));
        }
    }

    private static void validateRequiredPublishCopy(
            HomepageSceneKey key,
            HomepageSceneConfig cfg,
            List<HomepageValidationIssue> blockers
    ) {
        requireNonBlank(key, "heading", cfg.heading(), blockers);
        if (key == HomepageSceneKey.HERO) {
            requireNonBlank(key, "subtitle", cfg.subtitle(), blockers);
            requireNonBlank(key, "tagline", cfg.tagline(), blockers);
            requireNonBlank(key, "ctaLabel", cfg.ctaLabel(), blockers);
            requireNonBlank(key, "altText", cfg.altText(), blockers);
        } else if (key == HomepageSceneKey.FOOTER) {
            requireNonBlank(key, "tagline", cfg.tagline(), blockers);
            requireNonBlank(key, "description", cfg.description(), blockers);
            requireNonBlank(key, "copyrightLine", cfg.copyrightLine(), blockers);
        } else {
            requireNonBlank(key, "description", cfg.description(), blockers);
            requireNonBlank(key, "ctaLabel", cfg.ctaLabel(), blockers);
            requireNonBlank(key, "altText", cfg.altText(), blockers);
        }
    }

    private static void validateMediaSlotForPublish(
            HomepageSceneKey key,
            HomepageMediaSlotKey slotKey,
            boolean required,
            UUID assetId,
            UUID versionId,
            Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> mediaByVersionKey,
            List<HomepageValidationIssue> blockers
    ) {
        if (assetId == null) {
            if (required) {
                blockers.add(blocker(key, slotKey.name(), "MEDIA_REQUIRED",
                        "Thiếu tài sản " + slotLabel(slotKey) + " cho phân cảnh " + key.displayName() + "."));
            }
            return;
        }

        HomepageMediaEligibilitySnapshot info = mediaByVersionKey.get(HomepageAssetVersionKey.of(assetId, versionId));
        if (info == null) {
            info = mediaByVersionKey.get(HomepageAssetVersionKey.of(assetId, null));
        }
        if (info == null || !info.exists()) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_NOT_FOUND",
                    "Không tìm thấy tài sản " + slotLabel(slotKey) + " (" + assetId + ")."));
            return;
        }
        if (versionId == null) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_VERSION_NOT_PINNED",
                    "Thiếu định danh phiên bản media đã ghim cho " + slotLabel(slotKey) + "."));
        } else if (!info.pinnedVersionExists() || !versionId.equals(info.resolvedVersionId())) {
            blockers.add(blocker(key, slotKey.name(), "PINNED_VERSION_NOT_FOUND",
                    "Phiên bản media đã ghim (" + versionId + ") cho " + slotLabel(slotKey)
                            + " không còn tồn tại hoặc không thuộc tài sản này. Vui lòng chọn lại ảnh mới thay vì tự động thay thế."));
            return;
        }
        if (!info.active()) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_NOT_ACTIVE",
                    "Tài sản " + slotLabel(slotKey) + " không còn ở trạng thái ACTIVE."));
        }
        if (!info.publicVisibility()) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_NOT_PUBLIC",
                    "Tài sản " + slotLabel(slotKey) + " chưa có quyền hiển thị PUBLIC."));
        }
        if (info.protectedMediaSource()) {
            blockers.add(blocker(key, slotKey.name(), "PROTECTED_MEDIA_FORBIDDEN",
                    "Không được phép dùng tài sản phim/media bảo vệ (MS08/private) trên Trang chủ công khai."));
        }
        if (slotKey.isVideoSlot() && !info.videoType()) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_TYPE_MISMATCH",
                    "Vị trí " + slotLabel(slotKey) + " yêu cầu tài sản loại VIDEO."));
        }
        if (!slotKey.isVideoSlot() && !info.imageType()) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_TYPE_MISMATCH",
                    "Vị trí " + slotLabel(slotKey) + " yêu cầu tài sản loại IMAGE."));
        }
        if (info.rightsStatus() != HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED) {
            blockers.add(blocker(key, slotKey.name(), "PUBLIC_RIGHTS_NOT_APPROVED",
                    "Tài sản " + slotLabel(slotKey) + " chưa được xác nhận bản quyền sử dụng công khai (trạng thái: "
                            + (info.rightsStatus() != null ? info.rightsStatus().name() : HomepageRightsStatus.PENDING_RIGHTS.name()) + ")."));
        }
        if (!info.hasPublicDeliveryUrl()) {
            blockers.add(blocker(key, slotKey.name(), "PUBLIC_DELIVERY_URL_UNAVAILABLE",
                    "Phiên bản media đã ghim cho " + slotLabel(slotKey) + " chưa có đường dẫn phân phối công khai hợp lệ."));
        }
    }

    private static void requireNonBlank(HomepageSceneKey key, String field, String value, List<HomepageValidationIssue> blockers) {
        if (value == null || value.isBlank()) {
            blockers.add(blocker(key, field, "COPY_REQUIRED",
                    "Trường " + field + " của phân cảnh " + key.displayName() + " không được để trống khi xuất bản."));
        }
    }

    private static void validatePercent(HomepageSceneKey key, String field, int val, List<HomepageValidationIssue> blockers) {
        if (val < 0 || val > 100) {
            blockers.add(blocker(key, field, "COORD_OUT_OF_RANGE",
                    "Giá trị " + field + " phải nằm trong khoảng 0..100."));
        }
    }

    private static void validateNullableRequiredPercent(HomepageSceneKey key, String field, Integer val, List<HomepageValidationIssue> blockers) {
        if (val == null || val < 0 || val > 100) {
            blockers.add(blocker(key, field, "COORD_OUT_OF_RANGE",
                    "Tọa độ " + field + " phải là số nguyên từ 0 đến 100."));
        }
    }

    private static String slotLabel(HomepageMediaSlotKey slot) {
        return switch (slot) {
            case DESKTOP_IMAGE -> "ảnh nền Desktop";
            case MOBILE_IMAGE -> "ảnh nền Mobile";
            case DESKTOP_VIDEO -> "video nền Desktop";
            case MOBILE_VIDEO -> "video nền Mobile";
        };
    }

    private static HomepageValidationIssue blocker(HomepageSceneKey key, String field, String code, String message) {
        return new HomepageValidationIssue(HomepageValidationIssue.Severity.BLOCKER, key, field, code, message);
    }

    private static HomepageValidationIssue warning(HomepageSceneKey key, String field, String code, String message) {
        return new HomepageValidationIssue(HomepageValidationIssue.Severity.WARNING, key, field, code, message);
    }
}
