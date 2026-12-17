package com.universe.homepage.entry.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidatePageDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.RestoreHomepageRevisionCommand;
import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.usecase.GenerateHomepageVideoPosterUseCase;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.PrepareAndUploadHomepageVideoUseCase;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UploadHomepageImageUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepagePosterProvenance;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneId;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageScrimConfig;
import com.universe.homepage.domain.HomepageTextBackdropConfig;
import com.universe.homepage.domain.HomepageTextMotionConfig;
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
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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

    private static final Logger log = LoggerFactory.getLogger(AdminHomepageController.class);

    private static final String NO_STORE_CACHE_HEADER =
            CacheControl.noStore().mustRevalidate().cachePrivate().getHeaderValue();

    private static final int MAX_WORKING_PREVIEW_PAYLOAD_CHARS = 131_072;
    private static final TypeReference<Map<String, SceneInputBody>> SCENE_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<SceneInputBody>> SCENE_LIST_TYPE = new TypeReference<>() {};

    private final GetAdminHomepageStateUseCase getAdminStateUseCase;
    private final SaveHomepageDraftUseCase saveDraftUseCase;
    private final PublishHomepageDraftUseCase publishDraftUseCase;
    private final RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase;
    private final RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase;
    private final ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase;
    private final UploadHomepageImageUseCase uploadHomepageImageUseCase;
    private final UploadHomepageVideoUseCase uploadHomepageVideoUseCase;
    private final PrepareAndUploadHomepageVideoUseCase prepareAndUploadHomepageVideoUseCase;
    private final GenerateHomepageVideoPosterUseCase generateHomepageVideoPosterUseCase;
    private final UserIdentityContract userIdentityContract;
    private final ObjectMapper objectMapper;

    public AdminHomepageController(
            GetAdminHomepageStateUseCase getAdminStateUseCase,
            SaveHomepageDraftUseCase saveDraftUseCase,
            PublishHomepageDraftUseCase publishDraftUseCase,
            RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase,
            RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase,
            ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase,
            UploadHomepageImageUseCase uploadHomepageImageUseCase,
            UploadHomepageVideoUseCase uploadHomepageVideoUseCase,
            org.springframework.beans.factory.ObjectProvider<PrepareAndUploadHomepageVideoUseCase> prepareAndUploadHomepageVideoUseCaseProvider,
            org.springframework.beans.factory.ObjectProvider<GenerateHomepageVideoPosterUseCase> generateHomepageVideoPosterUseCaseProvider,
            UserIdentityContract userIdentityContract,
            ObjectMapper objectMapper
    ) {
        this.getAdminStateUseCase = Objects.requireNonNull(getAdminStateUseCase, "getAdminStateUseCase must not be null");
        this.saveDraftUseCase = Objects.requireNonNull(saveDraftUseCase, "saveDraftUseCase must not be null");
        this.publishDraftUseCase = Objects.requireNonNull(publishDraftUseCase, "publishDraftUseCase must not be null");
        this.restoreRevisionUseCase = Objects.requireNonNull(restoreRevisionUseCase, "restoreRevisionUseCase must not be null");
        this.restoreDefaultsUseCase = Objects.requireNonNull(restoreDefaultsUseCase, "restoreDefaultsUseCase must not be null");
        this.listMediaCandidatesUseCase = Objects.requireNonNull(listMediaCandidatesUseCase, "listMediaCandidatesUseCase must not be null");
        this.uploadHomepageImageUseCase = Objects.requireNonNull(uploadHomepageImageUseCase, "uploadHomepageImageUseCase must not be null");
        this.uploadHomepageVideoUseCase = Objects.requireNonNull(uploadHomepageVideoUseCase, "uploadHomepageVideoUseCase must not be null");
        this.prepareAndUploadHomepageVideoUseCase = prepareAndUploadHomepageVideoUseCaseProvider != null
                ? prepareAndUploadHomepageVideoUseCaseProvider.getIfAvailable()
                : null;
        this.generateHomepageVideoPosterUseCase = generateHomepageVideoPosterUseCaseProvider != null
                ? generateHomepageVideoPosterUseCaseProvider.getIfAvailable()
                : null;
        this.userIdentityContract = Objects.requireNonNull(userIdentityContract, "userIdentityContract must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @GetMapping
    public String overviewPage(Model model, HttpServletResponse response) {
        applyNoStoreHeaders(response);
        model.addAttribute("pageTitle", "Quản lý trang chủ");
        model.addAttribute("pageSubtitle", "Quản lý phân cảnh trang chủ, ảnh/video nền, bố cục, kiểu chữ và chuyển động chữ");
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
            label = snapshot.revisionNumber() > 0
                    ? "Xem trước phiên bản lịch sử #" + snapshot.revisionNumber()
                    : "Xem trước phiên bản lịch sử";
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
        return "home";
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
            return "home";
        }

        try {
            HomepageConfigurationPayload payload = parsePreviewPayloadJson(payloadJson);
            HomepageValidationResult validation = HomepageConfigurationValidator.validateForDraftSave(payload);
            if (!validation.isValid()) {
                response.setStatus(HttpStatus.BAD_REQUEST.value());
                model.addAttribute("homepage", getAdminStateUseCase.loadPreviewSnapshot("draft", null));
                model.addAttribute("isAdminPreview", true);
                model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
                model.addAttribute("previewSourceKind", "invalid");
                model.addAttribute("adminPreviewBannerLabel", "Dữ liệu xem trước chưa hợp lệ");
                model.addAttribute("previewErrorMessage", validation.blockers().get(0).message());
                return "home";
            }

            PublicHomepageSnapshotDTO snapshot = getAdminStateUseCase.buildPreviewSnapshotFromPayload(null, 0, payload);
            model.addAttribute("homepage", snapshot);
            model.addAttribute("isAdminPreview", true);
            model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
            model.addAttribute("previewSourceKind", "working");
            model.addAttribute("adminPreviewBannerLabel", "Xem trước bản chỉnh sửa chưa lưu");
            return "home";
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("homepage", getAdminStateUseCase.loadPreviewSnapshot("draft", null));
            model.addAttribute("isAdminPreview", true);
            model.addAttribute("previewTheme", "dark".equalsIgnoreCase(theme) ? "dark" : "light");
            model.addAttribute("previewSourceKind", "invalid");
            model.addAttribute("adminPreviewBannerLabel", "Dữ liệu xem trước không hợp lệ");
            model.addAttribute("previewErrorMessage", "Không thể đọc cấu hình xem trước: " + ex.getMessage());
            return "home";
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
    public ResponseEntity<?> listMediaCandidates(
            @RequestParam(name = "tag", defaultValue = "homepage") String tag,
            @RequestParam(name = "mediaType", required = false) String mediaType,
            @RequestParam(name = "limit", defaultValue = "24") int limit,
            @RequestParam(name = "paged", defaultValue = "false") boolean paged,
            @RequestParam(name = "upperBound", required = false) String upperBoundParam,
            @RequestParam(name = "afterCreatedAt", required = false) String afterCreatedAtParam,
            @RequestParam(name = "afterAssetId", required = false) UUID afterAssetId
    ) {
        try {
            if (paged) {
                Instant upperBound = parseOptionalInstant(upperBoundParam);
                Instant afterCreatedAt = parseOptionalInstant(afterCreatedAtParam);
                AdminHomepageMediaCandidatePageDTO page = (mediaType != null && !mediaType.isBlank())
                        ? listMediaCandidatesUseCase.executePageForMediaType(
                                mediaType, upperBound, afterCreatedAt, afterAssetId, limit
                        )
                        : listMediaCandidatesUseCase.executePage(
                                tag, upperBound, afterCreatedAt, afterAssetId, limit
                        );
                return ResponseEntity.ok()
                        .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                        .body(page);
            }
            List<AdminHomepageMediaCandidateDTO> candidates = listMediaCandidatesUseCase.execute(tag, limit);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(candidates);
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILTER",
                    "Thẻ lọc hoặc con trỏ thư viện Media không hợp lệ.",
                    null
            );
        } catch (RuntimeException ex) {
            log.error("Failed to list Homepage media picker candidates (tag={}, mediaType={}, limit={}, paged={})",
                    tag, mediaType, limit, paged, ex);
            return errorResponse(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "MEDIA_PICKER_LOAD_FAILED",
                    "Không thể tải danh sách tài sản Media lúc này. Vui lòng thử lại sau.",
                    null
            );
        }
    }

    /**
     * Direct authorized image upload endpoint for the Homepage editor (UIUX-HOME06C.1).
     *
     * <p>Protected by {@code /admin/**} role policy ({@code ADMIN}/{@code SUPER_ADMIN}) and CSRF.
     * Reuses {@code MediaContract.uploadAsset(...)} with server-controlled {@code homepage} client tag.
     * Never grants {@code PUBLIC_RIGHTS_APPROVED}, never saves draft, and never publishes automatically.
     */
    @PostMapping(value = "/api/media-upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public ResponseEntity<?> uploadHomepageImage(
            @RequestParam("file") MultipartFile file
    ) {
        if (file == null || file.isEmpty()) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Vui lòng chọn một tệp ảnh hợp lệ (JPG, PNG hoặc WEBP).",
                    null
            );
        }
        if (file.getSize() > UploadHomepageImageUseCase.MAX_IMAGE_SIZE_BYTES) {
            return errorResponse(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "MEDIA_FILE_TOO_LARGE",
                    "Ảnh tải lên vượt quá giới hạn tối đa 10 MB.",
                    null
            );
        }
        try (InputStream in = file.getInputStream()) {
            AdminHomepageMediaCandidateDTO uploaded = uploadHomepageImageUseCase.execute(
                    in,
                    file.getSize(),
                    file.getContentType(),
                    file.getOriginalFilename()
            );
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(uploaded);
        } catch (IllegalArgumentException ex) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    ex.getMessage(),
                    null
            );
        } catch (IOException ex) {
            log.error("Failed to read uploaded Homepage image stream", ex);
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Không thể đọc tệp ảnh tải lên. Vui lòng chọn lại tệp hợp lệ.",
                    null
            );
        } catch (RuntimeException ex) {
            log.error("Failed to upload Homepage image via MediaContract", ex);
            return errorResponse(
                    HttpStatus.BAD_GATEWAY,
                    "MEDIA_UPLOAD_FAILED",
                    "Không thể tải ảnh lên hệ thống lưu trữ lúc này. Vui lòng kiểm tra cấu hình lưu trữ hoặc thử lại sau.",
                    null
            );
        }
    }

    /**
     * Direct authorized decorative MP4 video upload endpoint for the Homepage editor (UIUX-HOME06C.2B).
     *
     * <p>Protected by {@code /admin/**} role policy ({@code ADMIN}/{@code SUPER_ADMIN}) and CSRF.
     * Validates MP4 container, H.264 codec, absence of audio, dimensions, duration, size ceiling,
     * and scene/device eligibility before routing through the isolated {@code r2-homepage} provider.
     * Never saves draft or publishes automatically.
     */
    @PostMapping(value = "/api/media-upload-video", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public ResponseEntity<?> uploadHomepageVideo(
            @RequestParam("file") MultipartFile file,
            @RequestParam("sceneKey") String rawSceneKey,
            @RequestParam("slot") String rawSlot,
            @RequestParam(value = "generatePoster", defaultValue = "false") boolean generatePoster,
            @RequestParam(value = "posterTimestampMs", required = false) Integer posterTimestampMs
    ) {
        if (file == null || file.isEmpty()) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Vui lòng chọn tệp video MP4 hợp lệ.",
                    null
            );
        }
        String normalizedSceneKey = HomepageSceneId.normalizeKey(rawSceneKey).orElse(null);
        HomepageMediaSlotKey slotKey = parseVideoSlot(rawSlot);
        if (normalizedSceneKey == null || slotKey == null) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_VIDEO_SLOT",
                    "Phân cảnh hoặc vị trí video nền không hợp lệ.",
                    null
            );
        }
        long maxBytes = slotKey == HomepageMediaSlotKey.MOBILE_VIDEO
                ? UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES
                : UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES;
        if (file.getSize() > maxBytes) {
            return errorResponse(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "MEDIA_FILE_TOO_LARGE",
                    "Video nền " + (slotKey == HomepageMediaSlotKey.MOBILE_VIDEO ? "Mobile" : "Desktop")
                            + " vượt quá giới hạn tối đa " + (slotKey == HomepageMediaSlotKey.MOBILE_VIDEO ? "5 MB" : "10 MB") + ".",
                    null
            );
        }
        try (InputStream in = file.getInputStream()) {
            if (generatePoster && generateHomepageVideoPosterUseCase != null) {
                UploadHomepageVideoUseCase.VideoUploadWithPosterResult withPoster =
                        uploadHomepageVideoUseCase.executeForSceneWithPoster(
                                in,
                                file.getSize(),
                                file.getContentType(),
                                file.getOriginalFilename(),
                                normalizedSceneKey,
                                slotKey,
                                true,
                                true,
                                posterTimestampMs,
                                generateHomepageVideoPosterUseCase
                        );
                return ResponseEntity.status(HttpStatus.CREATED)
                        .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                        .body(VideoUploadResponseBody.from(withPoster));
            }
            Optional<HomepageSceneKey> coreSceneOpt = HomepageSceneId.toCoreKey(normalizedSceneKey);
            AdminHomepageMediaCandidateDTO uploaded = coreSceneOpt.isPresent()
                    ? uploadHomepageVideoUseCase.execute(
                            in,
                            file.getSize(),
                            file.getContentType(),
                            file.getOriginalFilename(),
                            coreSceneOpt.get(),
                            slotKey
                    )
                    : uploadHomepageVideoUseCase.executeForScene(
                            in,
                            file.getSize(),
                            file.getContentType(),
                            file.getOriginalFilename(),
                            normalizedSceneKey,
                            slotKey,
                            true
                    );
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(uploaded);
        } catch (UploadHomepageVideoUseCase.VideoPayloadTooLargeException ex) {
            return errorResponse(HttpStatus.PAYLOAD_TOO_LARGE, "MEDIA_FILE_TOO_LARGE", ex.getMessage(), null);
        } catch (UploadHomepageVideoUseCase.HomepageVideoValidationException ex) {
            return errorResponseWithDetails(HttpStatus.BAD_REQUEST, "INVALID_MEDIA_FILE", ex.getMessage(), ex.diagnostics());
        } catch (HomepageVideoProbePort.HomepageVideoProbeTimeoutException ex) {
            log.warn("Homepage decorative video probe timed out (phase={}, timeoutMs={}, elapsedMs={})",
                    ex.phase(), ex.timeoutMillis(), ex.elapsedMillis());
            return errorResponse(HttpStatus.GATEWAY_TIMEOUT, "VIDEO_PROBE_TIMEOUT", ex.getMessage(), null);
        } catch (HomepageVideoProbePort.HomepageVideoProbeUnavailableException ex) {
            log.error("Homepage decorative video probe service unavailable", ex);
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "VIDEO_PROBE_UNAVAILABLE", ex.getMessage(), null);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_MEDIA_FILE", ex.getMessage(), null);
        } catch (IOException ex) {
            log.error("Failed to read uploaded Homepage decorative video stream", ex);
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Không thể đọc tệp video tải lên. Vui lòng chọn lại tệp MP4 hợp lệ.",
                    null
            );
        } catch (RuntimeException ex) {
            log.error("Failed to upload Homepage decorative video via MediaContract", ex);
            return errorResponse(
                    HttpStatus.BAD_GATEWAY,
                    "MEDIA_UPLOAD_FAILED",
                    "Không thể tải video lên kho lưu trữ R2 lúc này. Vui lòng kiểm tra cấu hình kích hoạt R2 Homepage hoặc thử lại sau.",
                    null
            );
        }
    }

    /**
     * Explicit opt-in bounded FFmpeg video preparation & upload endpoint (UIUX-HOME06C.2C-CLOSE03).
     *
     * <p>Requires explicit {@code confirmPrepare=true}, enforces bounded input limits (<= 50 MiB, <= 120s, <= 4096px),
     * bounded concurrency, bounded FFmpeg lifetime, post-transcode FFprobe validation, and routes exclusively
     * through {@code r2-homepage} immutable keys (zero MS08 HLS enqueue).
     */
    @PostMapping(value = "/api/media-prepare-video", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public ResponseEntity<?> prepareAndUploadHomepageVideo(
            @RequestParam("file") MultipartFile file,
            @RequestParam("sceneKey") String rawSceneKey,
            @RequestParam("slot") String rawSlot,
            @RequestParam(value = "confirmPrepare", defaultValue = "false") boolean confirmPrepare,
            @RequestParam(value = "aspectMode", defaultValue = "NATIVE") String aspectMode,
            @RequestParam(value = "focalX", defaultValue = "50") int focalX,
            @RequestParam(value = "focalY", defaultValue = "50") int focalY,
            @RequestParam(value = "trimStartSeconds", defaultValue = "0") double trimStartSeconds,
            @RequestParam(value = "trimDurationSeconds", required = false) Double trimDurationSeconds,
            @RequestParam(value = "generatePoster", defaultValue = "false") boolean generatePoster,
            @RequestParam(value = "posterTimestampMs", required = false) Integer posterTimestampMs
    ) {
        if (prepareAndUploadHomepageVideoUseCase == null) {
            return errorResponse(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "VIDEO_PREPARE_UNAVAILABLE",
                    "Tính năng chuẩn hóa video hiện chưa được kích hoạt trên máy chủ.",
                    null
            );
        }
        if (file == null || file.isEmpty()) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Vui lòng chọn tệp video MP4 hợp lệ.",
                    null
            );
        }
        String normalizedSceneKey = HomepageSceneId.normalizeKey(rawSceneKey).orElse(null);
        HomepageMediaSlotKey slotKey = parseVideoSlot(rawSlot);
        if (normalizedSceneKey == null || slotKey == null) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_VIDEO_SLOT",
                    "Phân cảnh hoặc vị trí video nền không hợp lệ.",
                    null
            );
        }
        if (file.getSize() > PrepareAndUploadHomepageVideoUseCase.MAX_PREPARE_SOURCE_BYTES) {
            return errorResponse(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "MEDIA_FILE_TOO_LARGE",
                    "Tệp video nguồn vượt quá giới hạn tối đa 50 MB cho phép chuẩn hóa trên máy chủ.",
                    null
            );
        }
        try (InputStream in = file.getInputStream()) {
            PrepareAndUploadHomepageVideoUseCase.PrepareHomepageVideoCommand cmd =
                    new PrepareAndUploadHomepageVideoUseCase.PrepareHomepageVideoCommand(
                            in,
                            file.getSize(),
                            file.getContentType(),
                            file.getOriginalFilename(),
                            normalizedSceneKey,
                            slotKey,
                            confirmPrepare,
                            aspectMode,
                            focalX,
                            focalY,
                            trimStartSeconds,
                            trimDurationSeconds
                    );
            if (generatePoster && generateHomepageVideoPosterUseCase != null) {
                UploadHomepageVideoUseCase.VideoUploadWithPosterResult withPoster =
                        prepareAndUploadHomepageVideoUseCase.executeWithPoster(
                                cmd, true, posterTimestampMs, generateHomepageVideoPosterUseCase
                        );
                return ResponseEntity.status(HttpStatus.CREATED)
                        .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                        .body(VideoUploadResponseBody.from(withPoster));
            }
            AdminHomepageMediaCandidateDTO uploaded = prepareAndUploadHomepageVideoUseCase.execute(cmd);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(uploaded);
        } catch (UploadHomepageVideoUseCase.VideoPayloadTooLargeException ex) {
            return errorResponse(HttpStatus.PAYLOAD_TOO_LARGE, "MEDIA_FILE_TOO_LARGE", ex.getMessage(), null);
        } catch (UploadHomepageVideoUseCase.HomepageVideoValidationException ex) {
            return errorResponseWithDetails(HttpStatus.BAD_REQUEST, "INVALID_MEDIA_FILE", ex.getMessage(), ex.diagnostics());
        } catch (HomepageVideoPreparePort.HomepageVideoPrepareBusyException ex) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, "VIDEO_PREPARE_BUSY", ex.getMessage(), null);
        } catch (HomepageVideoPreparePort.HomepageVideoPrepareTimeoutException ex) {
            log.warn("Homepage decorative video preparation timed out (timeoutMs={}, elapsedMs={})",
                    ex.timeoutMillis(), ex.elapsedMillis());
            return errorResponse(HttpStatus.GATEWAY_TIMEOUT, "VIDEO_PREPARE_TIMEOUT", ex.getMessage(), null);
        } catch (HomepageVideoPreparePort.HomepageVideoPrepareUnavailableException ex) {
            log.warn("Homepage decorative video preparation unavailable: {}", ex.getMessage());
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "VIDEO_PREPARE_UNAVAILABLE", ex.getMessage(), null);
        } catch (HomepageVideoProbePort.HomepageVideoProbeTimeoutException ex) {
            log.warn("Homepage decorative video probe timed out during preparation (phase={}, timeoutMs={}, elapsedMs={})",
                    ex.phase(), ex.timeoutMillis(), ex.elapsedMillis());
            return errorResponse(HttpStatus.GATEWAY_TIMEOUT, "VIDEO_PROBE_TIMEOUT", ex.getMessage(), null);
        } catch (HomepageVideoProbePort.HomepageVideoProbeUnavailableException ex) {
            log.error("Homepage decorative video probe service unavailable during preparation", ex);
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "VIDEO_PROBE_UNAVAILABLE", ex.getMessage(), null);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_MEDIA_FILE", ex.getMessage(), null);
        } catch (IOException ex) {
            log.error("Failed to read uploaded Homepage decorative video stream for preparation", ex);
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MEDIA_FILE",
                    "Không thể đọc tệp video tải lên. Vui lòng chọn lại tệp MP4 hợp lệ.",
                    null
            );
        } catch (RuntimeException ex) {
            log.error("Failed to prepare and upload Homepage decorative video via MediaContract", ex);
            return errorResponse(
                    HttpStatus.BAD_GATEWAY,
                    "MEDIA_UPLOAD_FAILED",
                    "Không thể chuẩn hóa hoặc tải video lên kho lưu trữ R2 lúc này. Vui lòng thử lại sau.",
                    null
            );
        }
    }

    /**
     * Authorized bounded video poster reuse/extraction endpoint (UIUX-HOME06C.2C-CLOSE05-MASTER).
     *
     * <p>Used when selecting an existing Media Library video, retrying poster generation after a poster
     * failure without re-uploading the video, or explicitly selecting a poster timestamp frame.
     * Operates strictly on authoritative MediaContract asset/version identity (never arbitrary remote URLs).
     */
    @PostMapping("/api/media-video-poster")
    @ResponseBody
    public ResponseEntity<?> generateOrReuseHomepageVideoPoster(@RequestBody GenerateVideoPosterRequestBody body) {
        if (generateHomepageVideoPosterUseCase == null) {
            return errorResponse(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "VIDEO_POSTER_UNAVAILABLE",
                    "Dịch vụ tạo ảnh chờ tự động từ video hiện chưa sẵn sàng trên máy chủ.",
                    null
            );
        }
        if (body == null || body.videoAssetId() == null) {
            return errorResponse(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "Thiếu định danh video nguồn để tạo ảnh chờ.",
                    null
            );
        }
        try {
            GenerateHomepageVideoPosterUseCase.VideoPosterResult result =
                    generateHomepageVideoPosterUseCase.generateOrReuseForStoredVideo(
                            body.videoAssetId(),
                            body.videoVersionId(),
                            body.timestampMs()
                    );
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                    .body(result);
        } catch (HomepageVideoPosterPort.HomepageVideoPosterBusyException ex) {
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, "VIDEO_POSTER_BUSY", ex.getMessage(), null);
        } catch (HomepageVideoPosterPort.HomepageVideoPosterTimeoutException ex) {
            return errorResponse(HttpStatus.GATEWAY_TIMEOUT, "VIDEO_POSTER_TIMEOUT", ex.getMessage(), null);
        } catch (HomepageVideoPosterPort.HomepageVideoPosterUnavailableException ex) {
            return errorResponse(HttpStatus.SERVICE_UNAVAILABLE, "VIDEO_POSTER_UNAVAILABLE", ex.getMessage(), null);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_MEDIA_FILE", ex.getMessage(), null);
        } catch (RuntimeException ex) {
            log.error("Failed to generate or reuse Homepage video poster for asset [{}]", body.videoAssetId(), ex);
            return errorResponse(
                    HttpStatus.BAD_GATEWAY,
                    "MEDIA_UPLOAD_FAILED",
                    "Không thể tạo hoặc lưu ảnh chờ từ video lúc này. Bạn có thể thử lại hoặc chọn ảnh chờ thủ công.",
                    null
            );
        }
    }

    private static HomepageMediaSlotKey parseVideoSlot(String rawSlot) {
        if (rawSlot == null || rawSlot.isBlank()) {
            return null;
        }
        try {
            HomepageMediaSlotKey slot = HomepageMediaSlotKey.valueOf(rawSlot.trim().toUpperCase(java.util.Locale.ROOT));
            return slot.isVideoSlot() ? slot : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseBody
    public ResponseEntity<ApiErrorBody> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        return errorResponse(
                HttpStatus.PAYLOAD_TOO_LARGE,
                "MEDIA_FILE_TOO_LARGE",
                "Tệp tải lên vượt quá giới hạn dung lượng tối đa cho phép (10 MB).",
                null
        );
    }

    private static Instant parseOptionalInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return Instant.parse(raw.trim());
    }

    @PostMapping("/api/draft")
    @ResponseBody
    public ResponseEntity<?> saveDraft(
            @RequestBody SaveDraftRequestBody body,
            HttpServletRequest request,
            Authentication authentication
    ) {
        if (body == null || ((body.orderedScenes() == null || body.orderedScenes().isEmpty()) && body.scenes() == null)) {
            return errorResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Thiếu dữ liệu cấu hình phân cảnh.", null);
        }
        try {
            HomepageConfigurationPayload payload = (body.orderedScenes() != null && !body.orderedScenes().isEmpty())
                    ? parseOrderedPayload(body.orderedScenes())
                    : parsePayload(body.scenes());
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

    @ExceptionHandler({
            HomepageOptimisticLockException.class,
            ObjectOptimisticLockingFailureException.class,
            OptimisticLockException.class
    })
    @ResponseBody
    public ResponseEntity<ApiErrorBody> handleOptimisticLockConflict(Exception ex) {
        log.warn("Homepage optimistic lock conflict handled safely as HTTP 409: {}", ex.getClass().getSimpleName());
        String message = (ex instanceof HomepageOptimisticLockException && ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : "Cấu hình trang chủ đã bị thay đổi đồng thời bởi phiên khác. Vui lòng tải lại trước khi lưu hoặc xuất bản.";
        return errorResponse(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", message, null);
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
                .body(new ApiErrorBody(code, message, validation, null));
    }

    private static ResponseEntity<ApiErrorBody> errorResponseWithDetails(
            HttpStatus status,
            String code,
            String message,
            Object details
    ) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_HEADER)
                .body(new ApiErrorBody(code, message, null, details));
    }

    private HomepageConfigurationPayload parsePreviewPayloadJson(String payloadJson) throws JsonProcessingException {
        JsonNode root = objectMapper.readTree(payloadJson);
        if (root == null || root.isNull()) {
            throw new IllegalArgumentException("Dữ liệu cấu hình trang chủ rỗng.");
        }
        if (root.isArray()) {
            List<SceneInputBody> ordered = objectMapper.convertValue(root, SCENE_LIST_TYPE);
            return parseOrderedPayload(ordered);
        }
        if (root.isObject() && root.has("orderedScenes") && root.get("orderedScenes").isArray()) {
            List<SceneInputBody> ordered = objectMapper.convertValue(root.get("orderedScenes"), SCENE_LIST_TYPE);
            return parseOrderedPayload(ordered);
        }
        Map<String, SceneInputBody> sceneInputs = objectMapper.convertValue(root, SCENE_MAP_TYPE);
        return parsePayload(sceneInputs);
    }

    private static HomepageConfigurationPayload parseOrderedPayload(List<SceneInputBody> orderedInputs) {
        if (orderedInputs == null || orderedInputs.isEmpty()) {
            throw new IllegalArgumentException("Danh sách phân cảnh không được để trống.");
        }
        List<HomepageSceneConfig> ordered = new ArrayList<>(orderedInputs.size());
        for (SceneInputBody s : orderedInputs) {
            if (s == null) {
                throw new IllegalArgumentException("Dữ liệu phân cảnh không được rỗng.");
            }
            String rawKey = (s.sceneIdKey() != null && !s.sceneIdKey().isBlank()) ? s.sceneIdKey() : s.sceneKey();
            String normalizedKey = HomepageSceneId.requireValidKey(rawKey);
            ordered.add(toSceneConfig(normalizedKey, s));
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, ordered);
    }

    private static HomepageConfigurationPayload parsePayload(Map<String, SceneInputBody> sceneInputs) {
        List<HomepageSceneConfig> ordered = new ArrayList<>(sceneInputs.size());
        for (Map.Entry<String, SceneInputBody> entry : sceneInputs.entrySet()) {
            String normalizedKey = HomepageSceneId.requireValidKey(entry.getKey());
            SceneInputBody s = entry.getValue();
            if (s == null) {
                throw new IllegalArgumentException("Dữ liệu phân cảnh không được rỗng: " + normalizedKey);
            }
            ordered.add(toSceneConfig(normalizedKey, s));
        }
        // If only the 6 core scenes were sent as a map without explicit ordering, normalize to canonical order
        boolean allCore = ordered.size() == HomepageSceneKey.values().length
                && ordered.stream().noneMatch(HomepageSceneConfig::custom);
        if (allCore) {
            Map<HomepageSceneKey, HomepageSceneConfig> coreMap = new EnumMap<>(HomepageSceneKey.class);
            for (HomepageSceneConfig c : ordered) {
                c.coreKey().ifPresent(k -> coreMap.put(k, c));
            }
            if (coreMap.size() == HomepageSceneKey.values().length) {
                return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, coreMap);
            }
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, ordered);
    }

    private static HomepageSceneConfig toSceneConfig(String normalizedKey, SceneInputBody s) {
        boolean isCustom = HomepageSceneId.isCustomKey(normalizedKey);
        boolean enabled = !isCustom || (s.enabled() == null || s.enabled());
        return new HomepageSceneConfig(
                normalizedKey,
                isCustom,
                enabled,
                s.adminName(),
                s.navLabel(),
                s.ctaDestination(),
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
                toTypography(s.typographyMobile()),
                toMotion(s.motionDesktop()),
                toMotion(s.motionMobile()),
                toPosterProvenance(s.desktopPosterProvenance()),
                toPosterProvenance(s.mobilePosterProvenance()),
                toScrim(s.scrimDesktop()),
                toScrim(s.scrimMobile()),
                toTextBackdrop(s.textBackdropDesktop()),
                toTextBackdrop(s.textBackdropMobile())
        );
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

    private static HomepageTextMotionConfig toMotion(MotionInputBody m) {
        if (m == null) {
            return null;
        }
        return new HomepageTextMotionConfig(
                m.preset(),
                m.durationMs(),
                m.delayMs(),
                m.distancePx(),
                m.easing(),
                m.replayMode()
        ).normalized();
    }

    private static HomepagePosterProvenance toPosterProvenance(PosterProvenanceInputBody p) {
        if (p == null) {
            return null;
        }
        return new HomepagePosterProvenance(
                p.source(),
                p.sourceVideoAssetId(),
                p.sourceVideoVersionId(),
                p.timestampMs()
        ).normalized();
    }

    private static HomepageScrimConfig toScrim(ScrimInputBody s) {
        if (s == null) {
            return null;
        }
        return new HomepageScrimConfig(
                s.enabled() == null || s.enabled(),
                s.color() != null ? s.color() : HomepageScrimConfig.DEFAULT_COLOR,
                s.opacityPercent() != null ? s.opacityPercent() : HomepageScrimConfig.DEFAULT_OPACITY_PERCENT,
                s.anchor() != null ? s.anchor() : HomepageScrimConfig.ANCHOR_BOTTOM,
                s.heightPercent() != null ? s.heightPercent() : HomepageScrimConfig.DEFAULT_HEIGHT_PERCENT,
                s.softnessPercent() != null ? s.softnessPercent() : HomepageScrimConfig.DEFAULT_SOFTNESS_PERCENT,
                s.offsetPercent() != null ? s.offsetPercent() : HomepageScrimConfig.DEFAULT_OFFSET_PERCENT
        );
    }

    private static HomepageTextBackdropConfig toTextBackdrop(TextBackdropInputBody tb) {
        if (tb == null) {
            return null;
        }
        return new HomepageTextBackdropConfig(
                tb.enabled() == null || tb.enabled(),
                tb.color() != null ? tb.color() : HomepageTextBackdropConfig.DEFAULT_COLOR,
                tb.opacityPercent() != null ? tb.opacityPercent() : HomepageTextBackdropConfig.DEFAULT_OPACITY_PERCENT,
                tb.softnessPercent() != null ? tb.softnessPercent() : HomepageTextBackdropConfig.DEFAULT_SOFTNESS_PERCENT,
                tb.extentPercent() != null ? tb.extentPercent() : HomepageTextBackdropConfig.DEFAULT_EXTENT_PERCENT
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SaveDraftRequestBody(
            long expectedStateVersion,
            String changeNote,
            Map<String, SceneInputBody> scenes,
            List<SceneInputBody> orderedScenes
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TypographyInputBody(
            String fontFamily,
            Integer headingScale,
            Integer subtitleScale,
            Integer descriptionScale,
            String fontWeight,
            String textColor,
            String textAlign
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MotionInputBody(
            String preset,
            Integer durationMs,
            Integer delayMs,
            Integer distancePx,
            String easing,
            String replayMode
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PosterProvenanceInputBody(
            String source,
            UUID sourceVideoAssetId,
            UUID sourceVideoVersionId,
            Integer timestampMs
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScrimInputBody(
            Boolean enabled,
            String color,
            Integer opacityPercent,
            String anchor,
            Integer heightPercent,
            Integer softnessPercent,
            Integer offsetPercent
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TextBackdropInputBody(
            Boolean enabled,
            String color,
            Integer opacityPercent,
            Integer softnessPercent,
            Integer extentPercent
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GenerateVideoPosterRequestBody(
            UUID videoAssetId,
            UUID videoVersionId,
            Integer timestampMs
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VideoUploadResponseBody(
            @JsonUnwrapped AdminHomepageMediaCandidateDTO video,
            AdminHomepageMediaCandidateDTO generatedPoster,
            HomepagePosterProvenance posterProvenance,
            Boolean posterReused,
            String posterError
    ) {
        static VideoUploadResponseBody from(UploadHomepageVideoUseCase.VideoUploadWithPosterResult r) {
            return new VideoUploadResponseBody(
                    r.video(),
                    r.generatedPoster(),
                    r.posterProvenance(),
                    r.generatedPoster() != null ? r.posterReused() : null,
                    r.posterError()
            );
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SceneInputBody(
            String sceneIdKey,
            String sceneKey,
            Boolean custom,
            Boolean enabled,
            String adminName,
            String navLabel,
            String ctaDestination,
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
            TypographyInputBody typographyMobile,
            MotionInputBody motionDesktop,
            MotionInputBody motionMobile,
            PosterProvenanceInputBody desktopPosterProvenance,
            PosterProvenanceInputBody mobilePosterProvenance,
            ScrimInputBody scrimDesktop,
            ScrimInputBody scrimMobile,
            TextBackdropInputBody textBackdropDesktop,
            TextBackdropInputBody textBackdropMobile
    ) {}

    public record ApiErrorBody(
            String code,
            String message,
            HomepageValidationResult validation,
            Object details
    ) {
        public ApiErrorBody(String code, String message, HomepageValidationResult validation) {
            this(code, message, validation, null);
        }
    }
}
