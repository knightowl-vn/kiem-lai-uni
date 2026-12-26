package com.universe.screen.entry.admin;

import com.universe.screen.application.dto.ReconcileScreenVideoVisibilityResult;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.usecase.DetachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ReconcileScreenEntryVideoVisibilityUseCase;
import com.universe.screen.entry.admin.dto.ReconcileScreenVideoVisibilityResponse;
import com.universe.screen.entry.admin.dto.ScreenVideoErrorResponse;
import com.universe.shared.exceptions.BaseApplicationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical Admin REST controller for ScreenEntry video detachment and visibility reconciliation
 * (legacy direct MP4 upload, multipart session, and direct MP4 streaming endpoints retired in
 * MS08-VIDEO-LEGACY-RETIREMENT02).
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/video")
public class AdminScreenEntryVideoController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenEntryVideoController.class);

    public static final class AdminScreenVideoValidationException extends RuntimeException {
        public AdminScreenVideoValidationException(String message) {
            super(message);
        }

        public AdminScreenVideoValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;
    private final GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;
    private final DetachScreenEntryVideoUseCase detachScreenEntryVideoUseCase;
    private final ReconcileScreenEntryVideoVisibilityUseCase reconcileScreenEntryVideoVisibilityUseCase;

    public AdminScreenEntryVideoController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            DetachScreenEntryVideoUseCase detachScreenEntryVideoUseCase,
            ReconcileScreenEntryVideoVisibilityUseCase reconcileScreenEntryVideoVisibilityUseCase
    ) {
        this.getScreenTitleDetailUseCase = Objects.requireNonNull(getScreenTitleDetailUseCase, "GetScreenTitleDetailUseCase cannot be null.");
        this.getScreenEntryDetailUseCase = Objects.requireNonNull(getScreenEntryDetailUseCase, "GetScreenEntryDetailUseCase cannot be null.");
        this.detachScreenEntryVideoUseCase = Objects.requireNonNull(detachScreenEntryVideoUseCase, "DetachScreenEntryVideoUseCase cannot be null.");
        this.reconcileScreenEntryVideoVisibilityUseCase = Objects.requireNonNull(reconcileScreenEntryVideoVisibilityUseCase, "ReconcileScreenEntryVideoVisibilityUseCase cannot be null.");
    }

    @PostMapping(value = "/detach", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> detachVideo(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestBody(required = false) Map<String, String> payload,
            Authentication authentication
    ) {
        getScreenTitleDetailUseCase.execute(titleId);
        getScreenEntryDetailUseCase.execute(titleId, entryId);
        resolvePrincipalId(authentication);

        if (payload == null || !payload.containsKey("expectedVideoMediaAssetId")) {
            throw new AdminScreenVideoValidationException("expectedVideoMediaAssetId không được để trống khi thực hiện gỡ bỏ video.");
        }
        String raw = payload.get("expectedVideoMediaAssetId");
        if (raw == null || raw.isBlank()) {
            throw new AdminScreenVideoValidationException("expectedVideoMediaAssetId không được để trống khi thực hiện gỡ bỏ video.");
        }
        UUID expectedVideoMediaAssetId;
        try {
            expectedVideoMediaAssetId = UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new AdminScreenVideoValidationException("expectedVideoMediaAssetId không đúng định dạng UUID: " + raw);
        }

        ScreenEntryDTO detached = detachScreenEntryVideoUseCase.execute(
                titleId,
                entryId,
                expectedVideoMediaAssetId
        );

        return ResponseEntity.ok(Map.of(
                "status", "DETACHED",
                "entryId", detached.id(),
                "message", "Đã gỡ bỏ video khỏi Screen Entry thành công. Video gốc vẫn được bảo toàn an toàn trên hệ thống Media."
        ));
    }

    @PostMapping(value = "/reconcile", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReconcileScreenVideoVisibilityResponse> reconcileVideoVisibility(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            Authentication authentication
    ) {
        resolvePrincipalId(authentication);
        ReconcileScreenVideoVisibilityResult result =
                reconcileScreenEntryVideoVisibilityUseCase.execute(titleId, entryId);

        return ResponseEntity.ok(new ReconcileScreenVideoVisibilityResponse(
                result.titleId(),
                result.entryId(),
                result.videoMediaAssetId(),
                result.reconciledVisibility(),
                result.outcome().name(),
                result.message()
        ));
    }

    private String resolvePrincipalId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new AccessDeniedException("Yêu cầu đăng nhập hợp lệ với quyền quản trị.");
        }
        return authentication.getName();
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ScreenVideoErrorResponse> handleAccessDenied(AccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("ACCESS_DENIED", "Bạn không có quyền thực hiện thao tác này."));
    }

    @ExceptionHandler({ScreenTitleNotFoundException.class, ScreenEntryNotFoundException.class, ScreenMediaAssetNotFoundException.class})
    public ResponseEntity<ScreenVideoErrorResponse> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler({ScreenEntryVideoConflictException.class, ScreenEntryVideoNotAttachedException.class})
    public ResponseEntity<ScreenVideoErrorResponse> handleConflict(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("CONFLICT", ex.getMessage()));
    }

    @ExceptionHandler({
            AdminScreenVideoValidationException.class,
            InvalidScreenMediaAssetTypeException.class,
            IllegalArgumentException.class,
            HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ScreenVideoErrorResponse> handleBadRequest(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("BAD_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ScreenVideoErrorResponse> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("UNSUPPORTED_MEDIA_TYPE", ex.getMessage()));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ScreenVideoErrorResponse> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("METHOD_NOT_ALLOWED", ex.getMessage()));
    }

    @ExceptionHandler(BaseApplicationException.class)
    public ResponseEntity<ScreenVideoErrorResponse> handleBaseApp(BaseApplicationException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse(ex.getErrorCode(), ex.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ScreenVideoErrorResponse> handleUnexpected(Exception ex) {
        log.error("Unexpected error in AdminScreenEntryVideoController", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ScreenVideoErrorResponse("INTERNAL_ERROR", "Đã xảy ra lỗi hệ thống không mong muốn."));
    }
}
