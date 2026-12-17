package com.universe.homepage.domain;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure deterministic server-side validator for Homepage draft saves and publications (Shared Contract v1.3).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Core topology invariants: 6 mandatory core scenes, HERO first, FOOTER last, core relative order preserved,
 *       core scenes cannot be deleted, duplicated, or disabled.</li>
 *   <li>Controlled custom-scene limits: up to {@link HomepageConfigurationPayload#MAX_CUSTOM_SCENES} custom scenes
 *       ({@link HomepageConfigurationPayload#MAX_TOTAL_SCENES} total configured/enabled scenes).</li>
 *   <li>Allowlisted internal CTA destination registry ({@link HomepageDestinationRegistry}).</li>
 *   <li>Typed, bounded per-device text entrance motion ({@link HomepageTextMotionConfig}); forbidden on FOOTER.</li>
 *   <li>CLOSE01 Media eligibility policy: eligible ACTIVE/PUBLIC Homepage assets usable without manual approval;
 *       explicitly REVOKED assets remain blocked.</li>
 * </ul>
 */
public final class HomepageConfigurationValidator {

    public static final int MAX_CHANGE_NOTE_LENGTH = 140;

    private static final Pattern DISALLOWED_MARKUP_OR_SCRIPT = Pattern.compile(
            "(?i)(<\\s*/?\\s*[a-z][^>]*>|javascript:|data:text/html|on[a-z]+\\s*=|https?://)"
    );

    private HomepageConfigurationValidator() {
    }

    /**
     * Validates structural invariants required for saving a draft (hard-rejects topology/schema/bound/security violations).
     */
    public static HomepageValidationResult validateForDraftSave(HomepageConfigurationPayload payload) {
        List<HomepageValidationIssue> blockers = new ArrayList<>();
        List<HomepageValidationIssue> warnings = new ArrayList<>();

        if (payload == null) {
            blockers.add(blocker(null, "payload", "PAYLOAD_REQUIRED", "Dữ liệu cấu hình trang chủ không được để trống."));
            return new HomepageValidationResult(blockers, warnings);
        }

        List<HomepageSceneConfig> ordered = payload.orderedScenes();
        validateTopologyAndOrder(ordered, blockers);

        for (HomepageSceneConfig cfg : ordered) {
            validateSceneStructure(cfg, blockers, warnings);
        }

        return new HomepageValidationResult(blockers, warnings);
    }

    /**
     * Validates both structural invariants and full publication eligibility for all enabled scenes.
     *
     * <p>Preserves CLOSE01 policy: eligible ACTIVE + PUBLIC + non-protected + exact-pinned-version assets
     * are publishable unless explicitly {@code REVOKED}.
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

        for (HomepageSceneConfig cfg : payload.orderedScenes()) {
            if (!cfg.enabled()) {
                // Disabled custom scenes are validated structurally above but do not block live publication
                // if their draft artwork/copy is still in progress.
                continue;
            }
            validateRequiredPublishCopy(cfg, blockers);
            validateMediaSlotForPublish(cfg, HomepageMediaSlotKey.DESKTOP_IMAGE, true, cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), safeMediaMap, blockers);
            validateMediaSlotForPublish(cfg, HomepageMediaSlotKey.MOBILE_IMAGE, true, cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), safeMediaMap, blockers);
            if (cfg.desktopVideoEnabled()) {
                validateMediaSlotForPublish(cfg, HomepageMediaSlotKey.DESKTOP_VIDEO, true, cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), safeMediaMap, blockers);
            }
            if (cfg.mobileVideoEnabled()) {
                validateMediaSlotForPublish(cfg, HomepageMediaSlotKey.MOBILE_VIDEO, true, cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), safeMediaMap, blockers);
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
        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> byVersion = new HashMap<>();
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

    private static void validateTopologyAndOrder(
            List<HomepageSceneConfig> ordered,
            List<HomepageValidationIssue> blockers
    ) {
        if (ordered == null || ordered.isEmpty()) {
            blockers.add(blocker(null, "orderedScenes", "SCENES_EMPTY", "Danh sách phân cảnh trang chủ không được để trống."));
            return;
        }

        if (ordered.size() > HomepageConfigurationPayload.MAX_TOTAL_SCENES) {
            blockers.add(blocker(null, "orderedScenes", "SCENE_LIMIT_EXCEEDED",
                    "Trang chủ tối đa " + HomepageConfigurationPayload.MAX_TOTAL_SCENES
                            + " phân cảnh (6 phân cảnh cốt lõi và tối đa " + HomepageConfigurationPayload.MAX_CUSTOM_SCENES + " phân cảnh tùy chỉnh)."));
        }

        int customCount = 0;
        int enabledCount = 0;
        Set<String> seenKeys = new HashSet<>();
        List<HomepageSceneKey> observedCoreOrder = new ArrayList<>(HomepageSceneKey.values().length);

        for (HomepageSceneConfig cfg : ordered) {
            if (!seenKeys.add(cfg.sceneIdKey())) {
                blockers.add(blocker(cfg.sceneIdKey(), "sceneIdKey", "DUPLICATE_SCENE_KEY",
                        "Mã phân cảnh bị trùng lặp: " + cfg.sceneIdKey() + "."));
            }
            if (cfg.enabled()) {
                enabledCount++;
            }
            if (cfg.custom()) {
                customCount++;
                if (!HomepageSceneId.isCustomKey(cfg.sceneIdKey())) {
                    blockers.add(blocker(cfg.sceneIdKey(), "sceneIdKey", "INVALID_CUSTOM_SCENE_KEY",
                            "Mã phân cảnh tùy chỉnh không hợp lệ: " + cfg.sceneIdKey() + "."));
                }
            } else {
                HomepageSceneKey core = cfg.sceneKey();
                if (core != null) {
                    observedCoreOrder.add(core);
                    if (!cfg.enabled()) {
                        blockers.add(blocker(core.name(), "enabled", "CORE_SCENE_CANNOT_BE_DISABLED",
                                "Phân cảnh cốt lõi " + core.displayName() + " không thể bị ẩn hoặc vô hiệu hóa."));
                    }
                }
            }
        }

        if (customCount > HomepageConfigurationPayload.MAX_CUSTOM_SCENES) {
            blockers.add(blocker(null, "orderedScenes", "CUSTOM_SCENE_LIMIT_EXCEEDED",
                    "Chỉ hỗ trợ tối đa " + HomepageConfigurationPayload.MAX_CUSTOM_SCENES + " phân cảnh tùy chỉnh (kể cả phân cảnh đang ẩn)."));
        }
        if (enabledCount > HomepageConfigurationPayload.MAX_TOTAL_SCENES) {
            blockers.add(blocker(null, "orderedScenes", "ENABLED_SCENE_LIMIT_EXCEEDED",
                    "Tổng số phân cảnh đang hiển thị không được vượt quá " + HomepageConfigurationPayload.MAX_TOTAL_SCENES + "."));
        }

        // Verify all 6 mandatory core scenes exist
        for (HomepageSceneKey required : HomepageSceneKey.values()) {
            if (!observedCoreOrder.contains(required)) {
                blockers.add(blocker(required.name(), "scene", "SCENE_MISSING",
                        "Thiếu phân cảnh cốt lõi bắt buộc: " + required.displayName() + "."));
            }
        }

        // Verify HERO is strictly first and FOOTER is strictly last
        if (!ordered.isEmpty() && ordered.get(0).sceneKey() != HomepageSceneKey.HERO) {
            blockers.add(blocker(ordered.get(0).sceneIdKey(), "order", "HERO_MUST_BE_FIRST",
                    "Phân cảnh Mở đầu (HERO) phải luôn đứng ở vị trí đầu tiên."));
        }
        if (!ordered.isEmpty() && ordered.get(ordered.size() - 1).sceneKey() != HomepageSceneKey.FOOTER) {
            blockers.add(blocker(ordered.get(ordered.size() - 1).sceneIdKey(), "order", "FOOTER_MUST_BE_LAST",
                    "Chân trang (FOOTER) phải luôn đứng ở vị trí cuối cùng."));
        }

        // Verify relative order of the 6 core scenes matches HERO -> NOVEL -> SCREEN -> WIKI -> COMMUNITY -> FOOTER
        if (observedCoreOrder.size() == HomepageSceneKey.values().length) {
            HomepageSceneKey[] canonical = HomepageSceneKey.values();
            for (int i = 0; i < canonical.length; i++) {
                if (observedCoreOrder.get(i) != canonical[i]) {
                    blockers.add(blocker(observedCoreOrder.get(i).name(), "order", "CORE_SCENE_ORDER_VIOLATION",
                            "Thứ tự tương đối của 6 phân cảnh cốt lõi (Mở đầu → Tiểu thuyết → Phim → Wiki → Cộng đồng → Chân trang) phải được giữ nguyên."));
                    break;
                }
            }
        }
    }

    private static void validateSceneStructure(
            HomepageSceneConfig cfg,
            List<HomepageValidationIssue> blockers,
            List<HomepageValidationIssue> warnings
    ) {
        String key = cfg.sceneIdKey();
        HomepageSceneKey coreKey = cfg.sceneKey();

        // 0. Custom scene metadata & allowlisted internal destination
        if (cfg.custom()) {
            if (cfg.adminName() == null || cfg.adminName().isBlank()) {
                blockers.add(blocker(key, "adminName", "CUSTOM_ADMIN_NAME_REQUIRED",
                        "Tên quản trị của phân cảnh tùy chỉnh không được để trống."));
            } else {
                validateCopyField(cfg, "adminName", cfg.adminName(), HomepageSceneConfig.CUSTOM_MAX_ADMIN_NAME_LENGTH, blockers);
            }
            if (cfg.navLabel() == null || cfg.navLabel().isBlank()) {
                blockers.add(blocker(key, "navLabel", "CUSTOM_NAV_LABEL_REQUIRED",
                        "Nhãn thanh điều hướng của phân cảnh tùy chỉnh không được để trống."));
            } else {
                validateCopyField(cfg, "navLabel", cfg.navLabel(), HomepageSceneConfig.CUSTOM_MAX_NAV_LABEL_LENGTH, blockers);
            }
            if (!HomepageDestinationRegistry.isAllowed(cfg.ctaDestination())) {
                blockers.add(blocker(key, "ctaDestination", "DISALLOWED_CTA_DESTINATION",
                        "Đích liên kết CTA không nằm trong danh sách đường dẫn nội bộ được phép."));
            }
        }

        // 1. Focal coordinates (always 0..100 inclusive)
        validatePercent(key, "focalDesktopX", cfg.focalDesktopX(), blockers);
        validatePercent(key, "focalDesktopY", cfg.focalDesktopY(), blockers);
        validatePercent(key, "focalMobileX", cfg.focalMobileX(), blockers);
        validatePercent(key, "focalMobileY", cfg.focalMobileY(), blockers);

        // 2. Unsupported decorative video slot restrictions
        if (!cfg.supportsDesktopVideo() && (cfg.desktopVideoEnabled() || cfg.desktopVideoAssetId() != null || cfg.desktopVideoVersionId() != null)) {
            blockers.add(blocker(key, "desktopVideoEnabled", "UNSUPPORTED_VIDEO_SLOT",
                    "Phân cảnh " + cfg.displayLabel() + " không hỗ trợ video nền Desktop."));
        }
        if (!cfg.supportsMobileVideo() && (cfg.mobileVideoEnabled() || cfg.mobileVideoAssetId() != null || cfg.mobileVideoVersionId() != null)) {
            blockers.add(blocker(key, "mobileVideoEnabled", "UNSUPPORTED_VIDEO_SLOT",
                    "Phân cảnh " + cfg.displayLabel() + " không hỗ trợ video nền Mobile."));
        }

        // 3. Content positioning bounds & Footer fixed-layout invariant
        if (!cfg.supportsContentPosition()) {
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
        if (!cfg.supportsTypography()) {
            if (cfg.typographyDesktop() != null || cfg.typographyMobile() != null) {
                blockers.add(blocker(key, "typography", "FOOTER_TYPOGRAPHY_FORBIDDEN",
                        "Chân trang không hỗ trợ tùy chỉnh kiểu chữ."));
            }
        } else {
            validateTypography(cfg, "typographyDesktop", cfg.typographyDesktop(), false, blockers, warnings);
            validateTypography(cfg, "typographyMobile", cfg.typographyMobile(), true, blockers, warnings);
        }

        // 5. Controlled text entrance motion (v1.3 — forbidden on FOOTER)
        if (!cfg.supportsTextMotion()) {
            if (cfg.motionDesktop() != null || cfg.motionMobile() != null) {
                blockers.add(blocker(key, "motion", "FOOTER_MOTION_FORBIDDEN",
                        "Chân trang không hỗ trợ tùy chỉnh chuyển động chữ."));
            }
        } else {
            validateTextMotion(key, "motionDesktop", cfg.motionDesktop(), blockers);
            validateTextMotion(key, "motionMobile", cfg.motionMobile(), blockers);
        }

        // 5b. Controlled background scrim overlay (CLOSE06 Addendum — forbidden on FOOTER)
        if (!cfg.supportsScrim()) {
            if (cfg.scrimDesktop() != null || cfg.scrimMobile() != null) {
                blockers.add(blocker(key, "scrim", "FOOTER_SCRIM_FORBIDDEN",
                        "Chân trang không hỗ trợ tùy chỉnh lớp phủ scrim."));
            }
        } else {
            validateScrim(key, "scrimDesktop", cfg.scrimDesktop(), blockers);
            validateScrim(key, "scrimMobile", cfg.scrimMobile(), blockers);
        }

        // 5c. Controlled text-local readability backdrop (CLOSE08 — forbidden on FOOTER)
        if (!cfg.supportsTextBackdrop()) {
            if (cfg.textBackdropDesktop() != null || cfg.textBackdropMobile() != null) {
                blockers.add(blocker(key, "textBackdrop", "FOOTER_TEXT_BACKDROP_FORBIDDEN",
                        "Chân trang không hỗ trợ tùy chỉnh nền chữ."));
            }
        } else {
            validateTextBackdrop(key, "textBackdropDesktop", cfg.textBackdropDesktop(), blockers);
            validateTextBackdrop(key, "textBackdropMobile", cfg.textBackdropMobile(), blockers);
        }

        // 6. Plain-text copy bounds & anti-HTML/URL/JS check
        validateCopyField(cfg, "heading", cfg.heading(), cfg.maxHeadingLength(), blockers);
        validateCopyField(cfg, "subtitle", cfg.subtitle(), cfg.maxSubtitleLength(), blockers);
        validateCopyField(cfg, "tagline", cfg.tagline(), cfg.maxTaglineLength(), blockers);
        validateCopyField(cfg, "description", cfg.description(), cfg.maxDescriptionLength(), blockers);
        validateCopyField(cfg, "ctaLabel", cfg.ctaLabel(), cfg.maxCtaLabelLength(), blockers);
        validateCopyField(cfg, "copyrightLine", cfg.copyrightLine(), cfg.maxCopyrightLineLength(), blockers);
        if (coreKey == HomepageSceneKey.FOOTER) {
            if (cfg.altText() != null && !cfg.altText().isEmpty()) {
                blockers.add(blocker(key, "altText", "FOOTER_ALT_MUST_BE_EMPTY",
                        "Ảnh chân trời trang trí ở Chân trang phải dùng alt rỗng."));
            }
        } else {
            validateCopyField(cfg, "altText", cfg.altText(), cfg.maxAltTextLength(), blockers);
        }
    }

    private static void validateScrim(
            String sceneKey,
            String prefix,
            HomepageScrimConfig raw,
            List<HomepageValidationIssue> blockers
    ) {
        if (raw == null) {
            return;
        }
        if (raw.color() != null && !HomepageScrimConfig.isValidColor(raw.color())) {
            blockers.add(blocker(sceneKey, prefix + ".color", "INVALID_SCRIM_COLOR",
                    "Màu lớp phủ scrim phải là mã hex hợp lệ dạng #RRGGBB."));
        }
        if (raw.anchor() != null && !HomepageScrimConfig.isValidAnchor(raw.anchor())) {
            blockers.add(blocker(sceneKey, prefix + ".anchor", "INVALID_SCRIM_ANCHOR",
                    "Vị trí neo lớp phủ scrim chỉ hỗ trợ TOP, BOTTOM, LEFT hoặc RIGHT."));
        }
        if (raw.opacityPercent() < HomepageScrimConfig.MIN_OPACITY_PERCENT
                || raw.opacityPercent() > HomepageScrimConfig.MAX_OPACITY_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".opacityPercent", "INVALID_SCRIM_BOUNDS",
                    "Độ mờ lớp phủ scrim phải nằm trong khoảng 0–100%."));
        }
        if (raw.heightPercent() < HomepageScrimConfig.MIN_HEIGHT_PERCENT
                || raw.heightPercent() > HomepageScrimConfig.MAX_HEIGHT_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".heightPercent", "INVALID_SCRIM_BOUNDS",
                    "Phạm vi vùng phủ scrim phải nằm trong khoảng 10–85%."));
        }
        if (raw.softnessPercent() < HomepageScrimConfig.MIN_SOFTNESS_PERCENT
                || raw.softnessPercent() > HomepageScrimConfig.MAX_SOFTNESS_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".softnessPercent", "INVALID_SCRIM_BOUNDS",
                    "Độ chuyển mềm lớp phủ scrim phải nằm trong khoảng 0–100%."));
        }
        if (raw.offsetPercent() < HomepageScrimConfig.MIN_OFFSET_PERCENT
                || raw.offsetPercent() > HomepageScrimConfig.MAX_OFFSET_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".offsetPercent", "INVALID_SCRIM_BOUNDS",
                    "Độ dịch chuyển lớp phủ scrim phải nằm trong khoảng 0–30%."));
        }
    }

    private static void validateTextBackdrop(
            String sceneKey,
            String prefix,
            HomepageTextBackdropConfig raw,
            List<HomepageValidationIssue> blockers
    ) {
        if (raw == null) {
            return;
        }
        if (raw.color() != null && !HomepageTextBackdropConfig.isValidColor(raw.color())) {
            blockers.add(blocker(sceneKey, prefix + ".color", "INVALID_TEXT_BACKDROP_COLOR",
                    "Màu nền chữ phải là mã hex hợp lệ dạng #RRGGBB."));
        }
        if (raw.opacityPercent() < HomepageTextBackdropConfig.MIN_OPACITY_PERCENT
                || raw.opacityPercent() > HomepageTextBackdropConfig.MAX_OPACITY_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".opacityPercent", "INVALID_TEXT_BACKDROP_BOUNDS",
                    "Độ mờ nền chữ phải nằm trong khoảng 0–100%."));
        }
        if (raw.softnessPercent() < HomepageTextBackdropConfig.MIN_SOFTNESS_PERCENT
                || raw.softnessPercent() > HomepageTextBackdropConfig.MAX_SOFTNESS_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".softnessPercent", "INVALID_TEXT_BACKDROP_BOUNDS",
                    "Độ chuyển mềm nền chữ phải nằm trong khoảng 0–100%."));
        }
        if (raw.extentPercent() < HomepageTextBackdropConfig.MIN_EXTENT_PERCENT
                || raw.extentPercent() > HomepageTextBackdropConfig.MAX_EXTENT_PERCENT) {
            blockers.add(blocker(sceneKey, prefix + ".extentPercent", "INVALID_TEXT_BACKDROP_BOUNDS",
                    "Độ lan rộng nền chữ phải nằm trong khoảng 0–60%."));
        }
    }

    private static void validateTextMotion(
            String sceneKey,
            String prefix,
            HomepageTextMotionConfig raw,
            List<HomepageValidationIssue> blockers
    ) {
        if (raw == null) {
            return;
        }
        HomepageTextMotionConfig m = raw.normalized();
        if (!HomepageTextMotionConfig.isAllowedPreset(m.preset())) {
            blockers.add(blocker(sceneKey, prefix + ".preset", "INVALID_MOTION_PRESET",
                    "Kiểu hiệu ứng chuyển động chữ không hợp lệ."));
        }
        if (!HomepageTextMotionConfig.isAllowedEasing(m.easing())) {
            blockers.add(blocker(sceneKey, prefix + ".easing", "INVALID_MOTION_EASING",
                    "Đường cong nhịp độ chuyển động không hợp lệ."));
        }
        if (!HomepageTextMotionConfig.isAllowedReplayMode(m.replayMode())) {
            blockers.add(blocker(sceneKey, prefix + ".replayMode", "INVALID_MOTION_REPLAY_MODE",
                    "Chế độ phát lại chuyển động không hợp lệ."));
        }
        if (m.durationMs() == null
                || m.durationMs() < HomepageTextMotionConfig.DURATION_MIN_MS
                || m.durationMs() > HomepageTextMotionConfig.DURATION_MAX_MS) {
            blockers.add(blocker(sceneKey, prefix + ".durationMs", "MOTION_DURATION_OUT_OF_RANGE",
                    "Thời lượng chuyển động phải từ " + HomepageTextMotionConfig.DURATION_MIN_MS
                            + " đến " + HomepageTextMotionConfig.DURATION_MAX_MS + " ms."));
        }
        if (m.delayMs() == null
                || m.delayMs() < HomepageTextMotionConfig.DELAY_MIN_MS
                || m.delayMs() > HomepageTextMotionConfig.DELAY_MAX_MS) {
            blockers.add(blocker(sceneKey, prefix + ".delayMs", "MOTION_DELAY_OUT_OF_RANGE",
                    "Độ trễ chuyển động phải từ " + HomepageTextMotionConfig.DELAY_MIN_MS
                            + " đến " + HomepageTextMotionConfig.DELAY_MAX_MS + " ms."));
        }
        if (m.distancePx() == null
                || m.distancePx() < HomepageTextMotionConfig.DISTANCE_MIN_PX
                || m.distancePx() > HomepageTextMotionConfig.DISTANCE_MAX_PX) {
            blockers.add(blocker(sceneKey, prefix + ".distancePx", "MOTION_DISTANCE_OUT_OF_RANGE",
                    "Khoảng cách di chuyển phải từ " + HomepageTextMotionConfig.DISTANCE_MIN_PX
                            + " đến " + HomepageTextMotionConfig.DISTANCE_MAX_PX + " px."));
        }
    }

    private static void validateTypography(
            HomepageSceneConfig cfg,
            String prefix,
            HomepageTypographyConfig raw,
            boolean isMobile,
            List<HomepageValidationIssue> blockers,
            List<HomepageValidationIssue> warnings
    ) {
        if (raw == null) {
            return;
        }
        String key = cfg.sceneIdKey();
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

        if (!cfg.supportsSubtitleScale()) {
            if (t.subtitleScale() != null && t.subtitleScale() != 100) {
                blockers.add(blocker(key, prefix + ".subtitleScale", "SUBTITLE_SCALE_NOT_APPLICABLE",
                        "Phân cảnh " + cfg.displayLabel() + " không hỗ trợ tỷ lệ phụ đề/khẩu hiệu."));
            }
        } else if (t.subtitleScale() != null && (t.subtitleScale() < sMin || t.subtitleScale() > sMax)) {
            blockers.add(blocker(key, prefix + ".subtitleScale", "SUBTITLE_SCALE_OUT_OF_RANGE",
                    "Tỷ lệ phụ đề/khẩu hiệu phải trong khoảng " + sMin + "%–" + sMax + "%."));
        }

        if (!cfg.supportsDescriptionScale()) {
            if (t.descriptionScale() != null && t.descriptionScale() != 100) {
                blockers.add(blocker(key, prefix + ".descriptionScale", "DESCRIPTION_SCALE_NOT_APPLICABLE",
                        "Phân cảnh " + cfg.displayLabel() + " không hỗ trợ tỷ lệ mô tả."));
            }
        } else if (t.descriptionScale() != null && (t.descriptionScale() < sMin || t.descriptionScale() > sMax)) {
            blockers.add(blocker(key, prefix + ".descriptionScale", "DESCRIPTION_SCALE_OUT_OF_RANGE",
                    "Tỷ lệ mô tả phải trong khoảng " + sMin + "%–" + sMax + "%."));
        }

        if (cfg.sceneKey() == HomepageSceneKey.NOVEL && t.textColor() != null) {
            warnings.add(warning(key, prefix + ".textColor", "NOVEL_THEME_CONTRAST_ADVISORY",
                    "Phân cảnh Tiểu thuyết tự đổi nền Sáng/Tối; hãy kiểm tra độ tương phản của màu chữ tùy chỉnh ở cả hai giao diện."));
        }
    }

    private static void validateCopyField(
            HomepageSceneConfig cfg,
            String field,
            String value,
            int maxLen,
            List<HomepageValidationIssue> blockers
    ) {
        String key = cfg.sceneIdKey();
        if (maxLen == 0) {
            if (value != null && !value.isEmpty()) {
                blockers.add(blocker(key, field, "FIELD_NOT_SUPPORTED",
                        "Trường " + field + " không áp dụng cho phân cảnh " + cfg.displayLabel() + "."));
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
            HomepageSceneConfig cfg,
            List<HomepageValidationIssue> blockers
    ) {
        HomepageSceneKey coreKey = cfg.sceneKey();
        requireNonBlank(cfg, "heading", cfg.heading(), blockers);
        if (coreKey == HomepageSceneKey.HERO) {
            requireNonBlank(cfg, "subtitle", cfg.subtitle(), blockers);
            requireNonBlank(cfg, "tagline", cfg.tagline(), blockers);
            requireNonBlank(cfg, "ctaLabel", cfg.ctaLabel(), blockers);
            requireNonBlank(cfg, "altText", cfg.altText(), blockers);
        } else if (coreKey == HomepageSceneKey.FOOTER) {
            requireNonBlank(cfg, "tagline", cfg.tagline(), blockers);
            requireNonBlank(cfg, "description", cfg.description(), blockers);
            requireNonBlank(cfg, "copyrightLine", cfg.copyrightLine(), blockers);
        } else if (cfg.custom()) {
            requireNonBlank(cfg, "description", cfg.description(), blockers);
            requireNonBlank(cfg, "altText", cfg.altText(), blockers);
            if (HomepageDestinationRegistry.normalize(cfg.ctaDestination()) != null) {
                requireNonBlank(cfg, "ctaLabel", cfg.ctaLabel(), blockers);
            }
        } else {
            requireNonBlank(cfg, "description", cfg.description(), blockers);
            requireNonBlank(cfg, "ctaLabel", cfg.ctaLabel(), blockers);
            requireNonBlank(cfg, "altText", cfg.altText(), blockers);
        }
    }

    private static void validateMediaSlotForPublish(
            HomepageSceneConfig cfg,
            HomepageMediaSlotKey slotKey,
            boolean required,
            UUID assetId,
            UUID versionId,
            Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> mediaByVersionKey,
            List<HomepageValidationIssue> blockers
    ) {
        String key = cfg.sceneIdKey();
        if (assetId == null) {
            if (required) {
                boolean videoHasNoPoster = (slotKey == HomepageMediaSlotKey.DESKTOP_IMAGE && cfg.desktopVideoEnabled() && cfg.desktopVideoAssetId() != null)
                        || (slotKey == HomepageMediaSlotKey.MOBILE_IMAGE && cfg.mobileVideoEnabled() && cfg.mobileVideoAssetId() != null);
                String msg = videoHasNoPoster
                        ? "Video nền " + (slotKey == HomepageMediaSlotKey.MOBILE_IMAGE ? "Mobile" : "Desktop")
                          + " của phân cảnh " + cfg.displayLabel()
                          + " chưa có ảnh chờ (poster). Hãy tạo poster tự động hoặc chọn ảnh chờ thay thế."
                        : "Thiếu nền " + (slotKey == HomepageMediaSlotKey.MOBILE_IMAGE ? "Mobile" : "Desktop")
                          + " cho phân cảnh " + cfg.displayLabel() + ".";
                blockers.add(blocker(key, slotKey.name(), "MEDIA_REQUIRED", msg));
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
                            + " không còn tồn tại hoặc không thuộc tài sản này. Vui lòng chọn lại tệp mới thay vì tự động thay thế."));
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
        if (!HomepageRightsStatus.isPermittedForHomepage(info.rightsStatus())) {
            blockers.add(blocker(key, slotKey.name(), "MEDIA_RIGHTS_REVOKED",
                    "Tài sản " + slotLabel(slotKey) + " đã bị thu hồi hoặc chặn sử dụng công khai (REVOKED)."));
        }
        if (!info.hasPublicDeliveryUrl()) {
            blockers.add(blocker(key, slotKey.name(), "PUBLIC_DELIVERY_URL_UNAVAILABLE",
                    "Phiên bản media đã ghim cho " + slotLabel(slotKey) + " chưa có đường dẫn phân phối công khai hợp lệ."));
        }
    }

    private static void requireNonBlank(HomepageSceneConfig cfg, String field, String value, List<HomepageValidationIssue> blockers) {
        if (value == null || value.isBlank()) {
            blockers.add(blocker(cfg.sceneIdKey(), field, "COPY_REQUIRED",
                    "Trường " + field + " của phân cảnh " + cfg.displayLabel() + " không được để trống khi xuất bản."));
        }
    }

    private static void validatePercent(String key, String field, int val, List<HomepageValidationIssue> blockers) {
        if (val < 0 || val > 100) {
            blockers.add(blocker(key, field, "COORD_OUT_OF_RANGE",
                    "Giá trị " + field + " phải nằm trong khoảng 0..100."));
        }
    }

    private static void validateNullableRequiredPercent(String key, String field, Integer val, List<HomepageValidationIssue> blockers) {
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

    private static HomepageValidationIssue blocker(String key, String field, String code, String message) {
        return new HomepageValidationIssue(HomepageValidationIssue.Severity.BLOCKER, key, field, code, message);
    }

    private static HomepageValidationIssue warning(String key, String field, String code, String message) {
        return new HomepageValidationIssue(HomepageValidationIssue.Severity.WARNING, key, field, code, message);
    }
}
