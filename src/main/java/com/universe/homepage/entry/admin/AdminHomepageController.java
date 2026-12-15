package com.universe.homepage.entry.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageTypographyConfig;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
import com.universe.homepage.domain.exception.HomepageRevisionNotFoundException;
import com.universe.homepage.domain.exception.HomepageValidationException;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.contracts.dto.UserDTO;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.infrastructure.security.AuthenticatedRequestIdentityAccessor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Thin Admin MVC & JSON API controller for Homepage management ({@code /admin/homepage/**}).
 *
 * <p>Authorization ({@code hasAnyRole("ADMIN", "SUPER_ADMIN")}) and CSRF are enforced by {@code SecurityBeanConfig}.
 * Every Admin response carries {@code Cache-Control: no-store, no-cache, must-revalidate, max-age=0}.
 */
@Controller
@RequestMapping("/admin/homepage")
public class AdminHomepageController {

    private static final String NO_STORE_CACHE_HEADER =
            CacheControl.noStore().mustRevalidate().cachePrivate().getHeaderValue();

    private static final int MAX_WORKING_PREVIEW_PAYLOAD_CHARS = 65_536;
    private static final TypeReference<Map<String, SceneInputBody>> SCENE_MAP_TYPE = new TypeReference<>() {};

    private final GetAdminHomepageStateUseCase getAdminStateUseCase;
    private final SaveHomepageDraftUseCase saveDraftUseCase;
    private final PublishHomepageDraftUseCase publishDraftUseCase;
    private final RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase;
    private final RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase;
    private final ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase;
    private final UserIdentityContract userIdentityContract;
    private final ObjectMapper objectMapper;

    public AdminHomepageController(
            GetAdminHomepageStateUseCase getAdminStateUseCase,
            SaveHomepageDraftUseCase saveDraftUseCase,
            PublishHomepageDraftUseCase publishDraftUseCase,
            RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase,
            RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase,
            ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase,
            UserIdentityContract userIdentityContract,
            ObjectMapper objectMapper
    ) {
        this.getAdminStateUseCase = Objects.requireNonNull(getAdminStateUseCase, "getAdminStateUseCase must not be null");
        this.saveDraftUseCase = Objects.requireNonNull(saveDraftUseCase, "saveDraftUseCase must not be null");
        this.publishDraftUseCase = Objects.requireNonNull(publishDraftUseCase, "publishDraftUseCase must not be null");
        this.restoreRevisionUseCase = Objects.requireNonNull(restoreRevisionUseCase, "restoreRevisionUseCase must not be null");
        this.restoreDefaultsUseCase = Objects.requireNonNull(restoreDefaultsUseCase, "restoreDefaultsUseCase must not be null");
        this.listMediaCandidatesUseCase = Objects.requireNonNull(listMediaCandidatesUseCase, "listMediaCandidatesUseCase must not be null");
        this.userIdentityContract = Objects.requireNonNull(userIdentityContract, "userIdentityContract must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @GetMapping
    public String overviewPage(Model model, HttpServletResponse response) {
        applyNoStoreHeaders(response);
        model.addAttribute("pageTitle", "Quản lý trang chủ");
        model.addAttribute("pageSubtitle", "Cập nhật ảnh nền, căn chỉnh bố cục và nội dung 6 phân cảnh trang chủ");
        model.addAttribute("activeMenu", "homepage");
        return "admin/homepage/index";
    }

    @GetMapping("/preview")
    public String previewPage(
            @RequestParam(name = "source", defaultValue = "draft") String source,
            @RequestParam(name = "revisionId", required = false) UUID revisionId,
            @RequestParam(name = "theme", defaultValue = "light") String theme,
            Model model,
            HttpServletResponse response
    ) {
        applyNoStoreHeaders(response);
        response.setHeader("X-Robots-Tag", "noindex, nofollow");

        PublicHomepageSnapshotDTO snapshot = getAdminStateUseCase.loadPreviewSnapshot(source, revisionId);
        String label;
        String sourceKind;
        if (revisionId != null) {
            label = "Xem trước phiên bản lịch sử #" + snapshot.revisionNumber();
            sourceKind = "revision";
        } else if ("published".equalsIgnoreCase(source)) {
            label = "Xem trước bản đang xuất bản";
            sourceKind = "published";
        } else {
            label = "Xem trước bản nháp đã lưu";
            sourceKind = "draft";
        }

        model.addAttribute("homepage", snapshot);
        model.addAttribute("isAdminPreview", true);
        model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
        model.addAttribute("previewSourceKind", sourceKind);
        model.addAttribute("adminPreviewBannerLabel", label);
        return "admin/homepage/preview";
    }

    /**
     * Authorized, CSRF-protected POST preview for unsaved working editor changes (ADM-F08).
     *
     * <p>Performs server-side typed parsing and structural validation, resolves pinned media read-only,
     * never writes to DB, never mutates the saved draft or published revision, and never touches public cache.
     */
    @PostMapping("/preview")
    public String previewWorkingState(
            @RequestParam(name = "payloadJson") String payloadJson,
            @RequestParam(name = "theme", defaultValue = "light") String theme,
            Model model,
            HttpServletResponse response
    ) {
        applyNoStoreHeaders(response);
        response.setHeader("X-Robots-Tag", "noindex, nofollow");

        if (payloadJson == null || payloadJson.isBlank() || payloadJson.length() > MAX_WORKING_PREVIEW_PAYLOAD_CHARS) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("homepage", getAdminStateUseCase.loadPreviewSnapshot("draft", null));
            model.addAttribute("isAdminPreview", true);
            model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
            model.addAttribute("previewSourceKind", "invalid");
            model.addAttribute("adminPreviewBannerLabel", "Dữ liệu xem trước không hợp lệ");
            model.addAttribute("previewErrorMessage", "Dữ liệu xem trước rỗng hoặc vượt quá giới hạn cho phép.");
            return "admin/homepage/preview";
        }

        try {
            Map<String, SceneInputBody> sceneInputs = objectMapper.readValue(payloadJson, SCENE_MAP_TYPE);
            HomepageConfigurationPayload payload = parsePayload(sceneInputs);
            HomepageValidationResult validation = HomepageConfigurationValidator.validateForDraftSave(payload);
            if (!validation.isValid()) {
                response.setStatus(HttpStatus.BAD_REQUEST.value());
                model.addAttribute("homepage", getAdminStateUseCase.loadPreviewSnapshot("draft", null));
                model.addAttribute("isAdminPreview", true);
                model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
                model.addAttribute("previewSourceKind", "invalid");
                model.addAttribute("adminPreviewBannerLabel", "Dữ liệu xem trước chưa hợp lệ");
                model.addAttribute("previewErrorMessage", validation.blockers().get(0).message());
                return "admin/homepage/preview";
            }

            PublicHomepageSnapshotDTO snapshot = getAdminStateUseCase.buildPreviewSnapshotFromPayload(null, 0, payload);
            model.addAttribute("homepage", snapshot);
            model.addAttribute("isAdminPreview", true);
            model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
            model.addAttribute("previewSourceKind", "working");
            model.addAttribute("adminPreviewBannerLabel", "Xem trước bản chỉnh sửa chưa lưu");
            return "admin/homepage/preview";
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("homepage", getAdminStateUseCase.loadPreviewSnapshot("draft", null));
            model.addAttribute("isAdminPreview", true);
            model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
            model.addAttribute("previewSourceKind", "invalid");
            model.addAttribute("adminPreviewBannerLabel", "Dữ liệu xem trước không hợp lệ");
            model.addAttribute("previewErrorMessage", "Không thể đọc cấu hình xem trước: " + ex.getMessage());
            return "admin/homepage/preview";
        }
    }

    @GetMapping("/api/state")
    @ResponseBody
    public ResponseEntity<AdminHomepageOverviewDTO> getState() {
        AdminHomepageOverviewDTO overview = getAdminStateUseCase.execute();
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                .body(overview);
    }

    @GetMapping("/api/media-candidates")
    @ResponseBody
    public ResponseEntity<List<AdminHomepageMediaCandidateDTO>> listMediaCandidates(
            @RequestParam(name = "tag", defaultValue = "homepage") String tag,
            @RequestParam(name = "limit", defaultValue = "24") int limit
    ) {
        List<AdminHomepageMediaCandidateDTO> candidates = listMediaCandidatesUseCase.execute(tag, limit);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                .body(candidates);
    }

    @PostMapping("/api/draft")
    @ResponseBody
    public ResponseEntity<?> saveDraft(
            @RequestBody SaveDraftRequestBody body,
            HttpServletRequest request,
            Authentication authentication
    ) {
        if (body == null || body.scenes() == null) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu dữ liệu cấu hình phân cảnh.", null);
        }
        try {
            HomepageConfigurationPayload payload = parsePayload(body.scenes());
            UUID actorId = resolveActorUserId(request, authentication);
            saveDraftUseCase.execute(new SaveHomepageDraftCommand(
                    body.expectedStateVersion(),
                    payload,
                    body.changeNote(),
                    actorId
            ));
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(getAdminStateUseCase.execute());
        } catch (HomepageValidationException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", ex.getMessage(), ex.getValidationResult());
        } catch (HomepageOptimisticLockException ex) {
            return errorResponse(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ex.getMessage(), null);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", ex.getMessage(), null);
        }
    }

    @PostMapping("/api/publish")
    @ResponseBody
    public ResponseEntity<?> publishDraft(
            @RequestBody PublishRequestBody body,
            HttpServletRequest request,
            Authentication authentication
    ) {
        if (body == null) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu thông tin phiên bản xuất bản.", null);
        }
        try {
            UUID actorId = resolveActorUserId(request, authentication);
            HomepageRevision published = publishDraftUseCase.execute(new PublishHomepageDraftCommand(
                    body.expectedStateVersion(),
                    body.changeNote(),
                    actorId
            ));
            AdminHomepageOverviewDTO refreshed = getAdminStateUseCase.execute();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(Map.of(
                            "publishedRevisionNumber", published.revisionNumber(),
                            "publishedRevisionId", published.id(),
                            "state", refreshed
                    ));
        } catch (HomepagePublishBlockedException ex) {
            return errorResponse(HttpStatus.UNPROCESSABLE_ENTITY, "PUBLISH_BLOCKED", ex.getMessage(), ex.getValidationResult());
        } catch (HomepageOptimisticLockException ex) {
            return errorResponse(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ex.getMessage(), null);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), null);
        }
    }

    @PostMapping("/api/restore-revision")
    @ResponseBody
    public ResponseEntity<?> restoreRevision(
            @RequestBody RestoreRevisionRequestBody body,
            HttpServletRequest request,
            Authentication authentication
    ) {
        if (body == null || body.sourceRevisionId() == null) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu mã phiên bản cần khôi phục.", null);
        }
        try {
            UUID actorId = resolveActorUserId(request, authentication);
            restoreRevisionUseCase.execute(new RestoreHomepageRevisionCommand(
                    body.expectedStateVersion(),
                    body.sourceRevisionId(),
                    actorId
            ));
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(getAdminStateUseCase.execute());
        } catch (HomepageRevisionNotFoundException ex) {
            return errorResponse(HttpStatus.NOT_FOUND, "REVISION_NOT_FOUND", ex.getMessage(), null);
        } catch (HomepageOptimisticLockException ex) {
            return errorResponse(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ex.getMessage(), null);
        }
    }

    @PostMapping("/api/restore-defaults")
    @ResponseBody
    public ResponseEntity<?> restoreDefaults(
            @RequestBody RestoreDefaultsRequestBody body,
            HttpServletRequest request,
            Authentication authentication
    ) {
        if (body == null) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu phiên bản trạng thái hiện tại.", null);
        }
        try {
            UUID actorId = resolveActorUserId(request, authentication);
            restoreDefaultsUseCase.execute(body.expectedStateVersion(), actorId);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(getAdminStateUseCase.execute());
        } catch (HomepageOptimisticLockException ex) {
            return errorResponse(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ex.getMessage(), null);
        }
    }

    private UUID resolveActorUserId(HttpServletRequest request, Authentication authentication) {
        return AuthenticatedRequestIdentityAccessor.find(request)
                .map(AuthenticatedRequestIdentity::userId)
                .orElseGet(() -> {
                    if (authentication != null && authentication.getName() != null && !authentication.getName().isBlank()) {
                        return userIdentityContract.findByEmail(authentication.getName().trim())
                                .map(UserDTO::id)
                                .orElse(null);
                    }
                    return null;
                });
    }

    private static void applyNoStoreHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER);
        response.setHeader("Pragma", "no-cache");
    }

    private static ResponseEntity<ApiErrorBody> errorResponse(
            HttpStatus status,
            String code,
            String message,
            HomepageValidationResult validation
    ) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                .body(new ApiErrorBody(code, message, validation));
    }

    private static HomepageConfigurationPayload parsePayload(Map<String, SceneInputBody> sceneInputs) {
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        for (Map.Entry<String, SceneInputBody> entry : sceneInputs.entrySet()) {
            HomepageSceneKey key = HomepageSceneKey.fromKeyOrDomId(entry.getKey())
                    .orElseThrow(() -> new IllegalArgumentException("Mã phân cảnh không hợp lệ: " + entry.getKey()));
            SceneInputBody s = entry.getValue();
            if (s == null) {
                throw new IllegalArgumentException("Dữ liệu phân cảnh không được rỗng: " + key.name());
            }
            scenes.put(key, new HomepageSceneConfig(
                    key,
                    s.desktopImageAssetId(),
                    s.desktopImageVersionId(),
                    s.mobileImageAssetId(),
                    s.mobileImageVersionId(),
                    s.desktopVideoEnabled(),
                    s.desktopVideoAssetId(),
                    s.desktopVideoVersionId(),
                    s.mobileVideoEnabled(),
                    s.mobileVideoAssetId(),
                    s.mobileVideoVersionId(),
                    s.focalDesktopX(),
                    s.focalDesktopY(),
                    s.focalMobileX(),
                    s.focalMobileY(),
                    s.contentDesktopX(),
                    s.contentDesktopY(),
                    s.contentMobileX(),
                    s.contentMobileY(),
                    s.heading(),
                    s.subtitle(),
                    s.tagline(),
                    s.description(),
                    s.ctaLabel(),
                    s.copyrightLine(),
                    s.altText(),
                    toTypography(s.typographyDesktop()),
                    toTypography(s.typographyMobile())
            ));
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenes);
    }

    private static HomepageTypographyConfig toTypography(TypographyInputBody t) {
        if (t == null) {
            return null;
        }
        return new HomepageTypographyConfig(
                t.fontFamily(),
                t.headingScale(),
                t.subtitleScale(),
                t.descriptionScale(),
                t.fontWeight(),
                t.textColor(),
                t.textAlign()
        ).normalized();
    }

    public record SaveDraftRequestBody(
            long expectedStateVersion,
            String changeNote,
            Map<String, SceneInputBody> scenes
    ) {}

    public record PublishRequestBody(
            long expectedStateVersion,
            String changeNote
    ) {}

    public record RestoreRevisionRequestBody(
            long expectedStateVersion,
            UUID sourceRevisionId
    ) {}

    public record RestoreDefaultsRequestBody(
            long expectedStateVersion
    ) {}

    public record TypographyInputBody(
            String fontFamily,
            Integer headingScale,
            Integer subtitleScale,
            Integer descriptionScale,
            String fontWeight,
            String textColor,
            String textAlign
    ) {}

    public record SceneInputBody(
            UUID desktopImageAssetId,
            UUID desktopImageVersionId,
            UUID mobileImageAssetId,
            UUID mobileImageVersionId,
            boolean desktopVideoEnabled,
            UUID desktopVideoAssetId,
            UUID desktopVideoVersionId,
            boolean mobileVideoEnabled,
            UUID mobileVideoAssetId,
            UUID mobileVideoVersionId,
            int focalDesktopX,
            int focalDesktopY,
            int focalMobileX,
            int focalMobileY,
            Integer contentDesktopX,
            Integer contentDesktopY,
            Integer contentMobileX,
            Integer contentMobileY,
            String heading,
            String subtitle,
            String tagline,
            String description,
            String ctaLabel,
            String copyrightLine,
            String altText,
            TypographyInputBody typographyDesktop,
            TypographyInputBody typographyMobile
    ) {}

    public record ApiErrorBody(
            String code,
            String message,
            HomepageValidationResult validation
    ) {}
}
