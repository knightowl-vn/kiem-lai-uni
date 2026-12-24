package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.ProtectedRollbackOutcomeView;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase.EntryIncrementalHlsStatusView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Admin REST endpoints for incremental HLS rendition publication, bounded availability inspection,
 * explicit delivery recovery, active job cancellation, and protected rollback (MS08-VIDEO-OPTIMIZATION05).
 *
 * <p>Protected automatically under {@code /admin/**} ADMIN authorization and CSRF rules.
 * All mutating endpoints fail closed with HTTP 503 when {@code media.hls.incremental-renditions.enabled=false}.
 */
@RestController
@RequestMapping("/admin/screen/titles/{titleId}/entries/{entryId}/hls/incremental")
public class AdminScreenEntryIncrementalHlsController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenEntryIncrementalHlsController.class);
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"'<>|]+");
    private static final Pattern UNIX_ABSOLUTE_PATH = Pattern.compile("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*");

    private final ManageScreenEntryIncrementalHlsUseCase incrementalHlsUseCase;

    public AdminScreenEntryIncrementalHlsController(
            ManageScreenEntryIncrementalHlsUseCase incrementalHlsUseCase
    ) {
        this.incrementalHlsUseCase = Objects.requireNonNull(
                incrementalHlsUseCase, "ManageScreenEntryIncrementalHlsUseCase cannot be null."
        );
    }

    @GetMapping(value = "/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<EntryIncrementalHlsStatusView> getStatus(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @RequestParam(value = "verifyRemote", defaultValue = "false") boolean verifyRemote
    ) {
        return ResponseEntity.ok(incrementalHlsUseCase.getStatus(titleId, entryId, verifyRemote));
    }

    @PostMapping(
            value = "/initial",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<IncrementalJobRequestOutcomeView> requestInitialPublication(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody InitialImmutablePublicationApiRequest request
    ) {
        IncrementalJobRequestOutcomeView res = incrementalHlsUseCase.requestInitialImmutablePublication(
                titleId,
                entryId,
                request.selectedRenditions(),
                request.encodingProfile(),
                request.idempotencyKey()
        );
        HttpStatus status = "ENQUEUED".equals(res.outcome()) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(res);
    }

    @PostMapping(
            value = "/add-renditions",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<IncrementalJobRequestOutcomeView> requestAddRenditions(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody AddMissingRenditionsApiRequest request
    ) {
        IncrementalJobRequestOutcomeView res = incrementalHlsUseCase.requestAddMissingRenditions(
                titleId,
                entryId,
                request.expectedActiveVideoPackageId(),
                request.expectedActiveVideoPackageVersion(),
                request.requestedAdditions(),
                request.idempotencyKey()
        );
        HttpStatus status = "ENQUEUED".equals(res.outcome()) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(res);
    }

    @PostMapping(
            value = "/recover-delivery",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<IncrementalJobRequestOutcomeView> requestExplicitDeliveryRecovery(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody ExplicitDeliveryRecoveryApiRequest request
    ) {
        IncrementalJobRequestOutcomeView res = incrementalHlsUseCase.requestExplicitDeliveryRecovery(
                titleId,
                entryId,
                request.expectedSourceVersionId(),
                request.targetRenditions(),
                request.encodingProfile(),
                request.idempotencyKey()
        );
        HttpStatus status = "ENQUEUED".equals(res.outcome()) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(res);
    }

    @PostMapping(
            value = "/rollback",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ProtectedRollbackOutcomeView> executeProtectedRollback(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @Valid @RequestBody ProtectedRollbackApiRequest request
    ) {
        ProtectedRollbackOutcomeView res = incrementalHlsUseCase.executeProtectedRollback(
                titleId,
                entryId,
                request.targetRollbackPackageId(),
                request.expectedCurrentActivePackageId()
        );
        return ResponseEntity.ok(res);
    }

    @PostMapping(
            value = "/jobs/{jobId}/cancel",
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<CancelJobResponse> cancelActiveJob(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            @PathVariable UUID jobId,
            @RequestBody(required = false) CancelJobApiRequest request
    ) {
        String reason = request != null ? request.reason() : null;
        boolean cancelled = incrementalHlsUseCase.cancelActiveJob(titleId, entryId, jobId, reason);
        return ResponseEntity.ok(new CancelJobResponse(jobId, cancelled));
    }

    @ExceptionHandler(ScreenIncrementalHlsDisabledException.class)
    public ResponseEntity<IncrementalHlsApiError> handleDisabled(ScreenIncrementalHlsDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new IncrementalHlsApiError(
                        "INCREMENTAL_HLS_DISABLED",
                        sanitizeMessage(ex.getMessage(), "Tính năng quản lý chất lượng HLS bổ sung hiện đang tắt.")
                ));
    }

    @ExceptionHandler({ScreenTitleNotFoundException.class, ScreenEntryNotFoundException.class, ScreenMediaAssetNotFoundException.class})
    public ResponseEntity<IncrementalHlsApiError> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new IncrementalHlsApiError(
                        "NOT_FOUND",
                        sanitizeMessage(ex.getMessage(), "Không tìm thấy tập phim hoặc tài nguyên video.")
                ));
    }

    @ExceptionHandler(ScreenIncrementalHlsConflictException.class)
    public ResponseEntity<IncrementalHlsApiError> handleConflict(ScreenIncrementalHlsConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new IncrementalHlsApiError(
                        ex.getCode(),
                        sanitizeMessage(ex.getMessage(), "Trạng thái gói HLS đã thay đổi. Vui lòng tải lại trạng thái mới nhất.")
                ));
    }

    @ExceptionHandler(ScreenInvalidHlsRenditionSelectionException.class)
    public ResponseEntity<IncrementalHlsApiError> handleInvalidRenditions(ScreenInvalidHlsRenditionSelectionException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new IncrementalHlsApiError(
                        ScreenInvalidHlsRenditionSelectionException.ERROR_CODE,
                        sanitizeMessage(ex.getMessage(), "Lựa chọn mức chất lượng video không hợp lệ.")
                ));
    }

    @ExceptionHandler({
            ScreenEntryVideoNotAttachedException.class,
            IllegalArgumentException.class,
            MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<IncrementalHlsApiError> handleBadRequest(Exception ex) {
        String msg = ex instanceof MethodArgumentNotValidException || ex instanceof HttpMessageNotReadableException
                ? "Dữ liệu yêu cầu quản lý chất lượng HLS không hợp lệ."
                : sanitizeMessage(ex.getMessage(), "Yêu cầu quản lý chất lượng HLS không hợp lệ.");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new IncrementalHlsApiError("INVALID_INCREMENTAL_HLS_REQUEST", msg));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<IncrementalHlsApiError> handleUnexpected(RuntimeException ex) {
        log.warn("Unexpected error in AdminScreenEntryIncrementalHlsController: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new IncrementalHlsApiError(
                        "INCREMENTAL_HLS_ERROR",
                        "Không thể hoàn tất yêu cầu quản lý chất lượng HLS lúc này. Vui lòng thử lại sau."
                ));
    }

    private static String sanitizeMessage(String message, String fallback) {
        if (message == null || message.isBlank()) {
            return fallback;
        }
        String sanitized = WINDOWS_ABSOLUTE_PATH.matcher(message).replaceAll("[local-media]");
        sanitized = UNIX_ABSOLUTE_PATH.matcher(sanitized).replaceAll("[local-media]");
        sanitized = sanitized.replaceAll("\\s{2,}", " ").trim();
        return sanitized.isBlank() ? fallback : sanitized;
    }

    public record InitialImmutablePublicationApiRequest(
            @NotEmpty List<String> selectedRenditions,
            String encodingProfile,
            @Size(max = 128) String idempotencyKey
    ) {
    }

    public record AddMissingRenditionsApiRequest(
            @NotNull UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            @NotEmpty List<String> requestedAdditions,
            @Size(max = 128) String idempotencyKey
    ) {
    }

    public record ExplicitDeliveryRecoveryApiRequest(
            @NotNull UUID expectedSourceVersionId,
            @NotEmpty List<String> targetRenditions,
            String encodingProfile,
            @Size(max = 128) String idempotencyKey
    ) {
    }

    public record ProtectedRollbackApiRequest(
            @NotNull UUID targetRollbackPackageId,
            @NotNull UUID expectedCurrentActivePackageId
    ) {
    }

    public record CancelJobApiRequest(
            @Size(max = 250) String reason
    ) {
    }

    public record CancelJobResponse(
            UUID jobId,
            boolean cancelled
    ) {
    }

    public record IncrementalHlsApiError(
            String code,
            String message
    ) {
    }
}
