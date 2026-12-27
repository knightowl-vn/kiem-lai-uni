package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDisabledException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementNotFoundException;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.CommitVideoReplacementCutoverCommand;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementStatusSummary;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.shared.exceptions.BaseApplicationException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Admin REST backend contract for staged published-video replacements (CP04-B B11).
 *
 * <p>Protected automatically under {@code /admin/**} ADMIN authorization and CSRF rules.
 * Mutation endpoints enforce {@code media.hls.local-first.staged-replacement.enabled=true}
 * (default {@code false}) and loopback-only Local-First request origin checks.
 * Status GET reads remain strictly read-only and never enqueue packaging jobs.
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements")
public class AdminScreenEntryVideoReplacementController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenEntryVideoReplacementController.class);
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"'<>|]+");
    private static final Pattern UNIX_ABSOLUTE_PATH = Pattern.compile("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*");

    private final ManageScreenEntryVideoReplacementUseCase replacementUseCase;

    public AdminScreenEntryVideoReplacementController(
            ManageScreenEntryVideoReplacementUseCase replacementUseCase
    ) {
        this.replacementUseCase = Objects.requireNonNull(
                replacementUseCase,
                "ManageScreenEntryVideoReplacementUseCase cannot be null."
        );
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementStatusSummary> getReplacementStatus(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId
    ) {
        return ResponseEntity.ok(replacementUseCase.getReplacementStatus(titleId, entryId));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementOperationResult> stageReplacement(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody StageVideoReplacementRequest request,
            HttpServletRequest servletRequest,
            Authentication authentication
    ) {
        enforceLoopbackOrigin(servletRequest);
        ReplacementOperationResult result = replacementUseCase.stageReplacement(new StageVideoReplacementCommand(
                titleId,
                entryId,
                request.idempotencyKey(),
                request.candidateVideoRelativePath(),
                request.originalAudioLanguage(),
                request.originalAudioLabel(),
                request.candidateDubbedAudioRelativePath(),
                request.dubbedAudioLanguage(),
                request.dubbedAudioLabel(),
                request.archiveSupersededOriginalAudio(),
                request.updateDurationOnCutover(),
                request.supersedesReplacementId(),
                resolvePrincipalId(authentication),
                request.requestedVideoRenditions(),
                request.encodingProfile()
        ));
        if (result.inProgressAccepted()) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping(value = "/{replacementId}/recover", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementOperationResult> recoverReplacement(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID replacementId,
            HttpServletRequest servletRequest
    ) {
        enforceLoopbackOrigin(servletRequest);
        ReplacementOperationResult result = replacementUseCase.recoverReplacement(titleId, entryId, replacementId);
        return ResponseEntity.ok(result);
    }

    @PostMapping(value = "/{replacementId}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementOperationResult> retryFailedReplacement(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID replacementId,
            @RequestBody(required = false) RetryVideoReplacementRequest request,
            HttpServletRequest servletRequest,
            Authentication authentication
    ) {
        enforceLoopbackOrigin(servletRequest);
        String newKey = request != null ? request.idempotencyKey() : null;
        ReplacementOperationResult result = replacementUseCase.retryFailedReplacement(
                titleId,
                entryId,
                replacementId,
                newKey,
                resolvePrincipalId(authentication)
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping(value = "/{replacementId}/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementOperationResult> cancelReplacement(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID replacementId,
            @RequestBody(required = false) CancelVideoReplacementRequest request,
            HttpServletRequest servletRequest,
            Authentication authentication
    ) {
        enforceLoopbackOrigin(servletRequest);
        String reason = request != null ? request.reason() : null;
        ReplacementOperationResult result = replacementUseCase.cancelReplacement(
                titleId,
                entryId,
                replacementId,
                resolvePrincipalId(authentication),
                reason
        );
        return ResponseEntity.ok(result);
    }

    @PostMapping(value = "/{replacementId}/cutover", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplacementOperationResult> commitCutover(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID replacementId,
            @RequestBody(required = false) CommitCutoverRequest request,
            HttpServletRequest servletRequest,
            Authentication authentication
    ) {
        enforceLoopbackOrigin(servletRequest);
        ReplacementOperationResult result = replacementUseCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId,
                entryId,
                replacementId,
                request != null ? request.expectedGeneration() : null,
                request != null ? request.expectedPersistenceVersion() : null,
                request != null ? request.updateDurationOnCutover() : null,
                resolvePrincipalId(authentication)
        ));
        return ResponseEntity.ok(result);
    }

    private static void enforceLoopbackOrigin(HttpServletRequest request) {
        if (request == null) {
            return;
        }
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || remoteAddr.isBlank()) {
            throw new ScreenVideoReplacementLoopbackForbiddenException();
        }
        try {
            InetAddress address = InetAddress.getByName(remoteAddr.trim());
            if (!address.isLoopbackAddress()) {
                throw new ScreenVideoReplacementLoopbackForbiddenException();
            }
        } catch (ScreenVideoReplacementLoopbackForbiddenException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ScreenVideoReplacementLoopbackForbiddenException();
        }
    }

    private static String resolvePrincipalId(Authentication authentication) {
        if (authentication != null && authentication.getName() != null && !authentication.getName().isBlank()) {
            return authentication.getName().trim();
        }
        throw new org.springframework.security.access.AccessDeniedException(
                "Authenticated Admin principal identity is required for staged video replacement operations."
        );
    }

    @ExceptionHandler(ScreenVideoReplacementLoopbackForbiddenException.class)
    public ResponseEntity<ReplacementApiError> handleLoopbackForbidden(ScreenVideoReplacementLoopbackForbiddenException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new ReplacementApiError("LOOPBACK_ORIGIN_REQUIRED", ex.getMessage()));
    }

    @ExceptionHandler({
            ScreenVideoReplacementDisabledException.class,
            ScreenLocalFirstDisabledException.class,
            ScreenHybridPackagingDisabledException.class
    })
    public ResponseEntity<ReplacementApiError> handleDisabled(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ReplacementApiError("STAGED_REPLACEMENT_DISABLED", sanitizePathMessage(
                        ex.getMessage(),
                        "Tính năng thay thế video có kiểm soát hiện đang tắt."
                )));
    }

    @ExceptionHandler({
            ScreenTitleNotFoundException.class,
            ScreenEntryNotFoundException.class,
            ScreenVideoReplacementNotFoundException.class,
            ScreenMediaAssetNotFoundException.class
    })
    public ResponseEntity<ReplacementApiError> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ReplacementApiError("NOT_FOUND", sanitizePathMessage(ex.getMessage(), "Không tìm thấy tài nguyên.")));
    }

    @ExceptionHandler({
            ScreenVideoReplacementConflictException.class,
            ScreenHybridPackagingConflictException.class
    })
    public ResponseEntity<ReplacementApiError> handleConflict(RuntimeException ex) {
        String code = ex instanceof BaseApplicationException base && base.getErrorCode() != null
                ? base.getErrorCode()
                : "CONFLICT";
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ReplacementApiError(code, sanitizePathMessage(ex.getMessage(), "Xung đột trạng thái bản thay thế video.")));
    }

    @ExceptionHandler(ScreenInvalidHlsRenditionSelectionException.class)
    public ResponseEntity<ReplacementApiError> handleInvalidRenditionSelection(
            ScreenInvalidHlsRenditionSelectionException ex
    ) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ReplacementApiError(
                        ScreenInvalidHlsRenditionSelectionException.ERROR_CODE,
                        sanitizePathMessage(ex.getMessage(), "Lựa chọn mức chất lượng video không hợp lệ.")
                ));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<ReplacementApiError> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ReplacementApiError("INVALID_REPLACEMENT_REQUEST", sanitizePathMessage(
                        ex.getMessage(),
                        "Yêu cầu thay thế video không hợp lệ."
                )));
    }

    @ExceptionHandler(BaseApplicationException.class)
    public ResponseEntity<ReplacementApiError> handleBaseApp(BaseApplicationException ex) {
        String code = ex.getErrorCode() != null ? ex.getErrorCode() : "REPLACEMENT_ERROR";
        log.warn("Staged video replacement API error [{}]: {}", code, ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ReplacementApiError(code, sanitizePathMessage(
                        ex.getMessage(),
                        "Không thể xử lý yêu cầu thay thế video."
                )));
    }

    private static String sanitizePathMessage(String message, String fallback) {
        if (message == null || message.isBlank()) {
            return fallback;
        }
        String sanitized = WINDOWS_ABSOLUTE_PATH.matcher(message).replaceAll("[local-media]");
        sanitized = UNIX_ABSOLUTE_PATH.matcher(sanitized).replaceAll("[local-media]");
        sanitized = sanitized.replaceAll("\\s{2,}", " ").trim();
        return sanitized.isBlank() ? fallback : sanitized;
    }

    private static final class ScreenVideoReplacementLoopbackForbiddenException extends RuntimeException {
        ScreenVideoReplacementLoopbackForbiddenException() {
            super("Thao tác thay thế video Local-First chỉ được phép thực thi từ máy cục bộ (loopback).");
        }
    }

    public record StageVideoReplacementRequest(
            @NotBlank String idempotencyKey,
            @NotBlank String candidateVideoRelativePath,
            String originalAudioLanguage,
            String originalAudioLabel,
            String candidateDubbedAudioRelativePath,
            String dubbedAudioLanguage,
            String dubbedAudioLabel,
            Boolean archiveSupersededOriginalAudio,
            Boolean updateDurationOnCutover,
            UUID supersedesReplacementId,
            List<String> requestedVideoRenditions,
            String encodingProfile
    ) {
        public StageVideoReplacementRequest(
                String idempotencyKey,
                String candidateVideoRelativePath,
                String originalAudioLanguage,
                String originalAudioLabel,
                String candidateDubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                Boolean archiveSupersededOriginalAudio,
                Boolean updateDurationOnCutover,
                UUID supersedesReplacementId,
                List<String> requestedVideoRenditions
        ) {
            this(
                    idempotencyKey,
                    candidateVideoRelativePath,
                    originalAudioLanguage,
                    originalAudioLabel,
                    candidateDubbedAudioRelativePath,
                    dubbedAudioLanguage,
                    dubbedAudioLabel,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    supersedesReplacementId,
                    requestedVideoRenditions,
                    null
            );
        }

        public StageVideoReplacementRequest(
                String idempotencyKey,
                String candidateVideoRelativePath,
                String originalAudioLanguage,
                String originalAudioLabel,
                String candidateDubbedAudioRelativePath,
                String dubbedAudioLanguage,
                String dubbedAudioLabel,
                Boolean archiveSupersededOriginalAudio,
                Boolean updateDurationOnCutover,
                UUID supersedesReplacementId
        ) {
            this(
                    idempotencyKey,
                    candidateVideoRelativePath,
                    originalAudioLanguage,
                    originalAudioLabel,
                    candidateDubbedAudioRelativePath,
                    dubbedAudioLanguage,
                    dubbedAudioLabel,
                    archiveSupersededOriginalAudio,
                    updateDurationOnCutover,
                    supersedesReplacementId,
                    null,
                    null
            );
        }
    }

    public record RetryVideoReplacementRequest(String idempotencyKey) {
    }

    public record CancelVideoReplacementRequest(String reason) {
    }

    public record CommitCutoverRequest(
            Long expectedGeneration,
            Long expectedPersistenceVersion,
            Boolean updateDurationOnCutover
    ) {
    }

    public record ReplacementApiError(String code, String message) {
    }
}
