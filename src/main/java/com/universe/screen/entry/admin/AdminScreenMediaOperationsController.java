package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase.ScreenMediaOperationsPageView;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Admin Screen Central Media Operations Queue ("Hàng đợi xử lý media") controller.
 *
 * <p>Protected automatically under {@code /admin/**} ADMIN authorization and CSRF rules.
 * Serves both the SSR Thymeleaf operations shell and bounded JSON API endpoints for
 * consolidated polling and safe job actions (cancel / retry).
 */
@Controller
@RequestMapping("/admin/screen/media-operations")
public class AdminScreenMediaOperationsController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenMediaOperationsController.class);
    private static final String ACTIVE_MENU = "screen-media-ops";
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"'<>|]+");
    private static final Pattern UNIX_ABSOLUTE_PATH = Pattern.compile("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*");

    private final ManageScreenMediaOperationsUseCase mediaOperationsUseCase;

    public AdminScreenMediaOperationsController(
            ManageScreenMediaOperationsUseCase mediaOperationsUseCase
    ) {
        this.mediaOperationsUseCase = Objects.requireNonNull(
                mediaOperationsUseCase, "ManageScreenMediaOperationsUseCase cannot be null."
        );
    }

    @GetMapping({"", "/"})
    public String operationsPage(
            @RequestParam(value = "status", defaultValue = "ALL") String status,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            Model model,
            HttpServletResponse response
    ) {
        disableCaching(response);
        ScreenMediaOperationsPageView initialPage = mediaOperationsUseCase.getOperationsQueuePage(
                status, query, page, size
        );
        model.addAttribute("queuePage", initialPage);
        model.addAttribute("statusFilter", status != null ? status : "ALL");
        model.addAttribute("searchQuery", query != null ? query : "");
        model.addAttribute("pageTitle", "Hàng đợi xử lý media");
        model.addAttribute("activeMenu", ACTIVE_MENU);
        return "admin/screen/media-operations";
    }

    @GetMapping(value = "/api/jobs", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<ScreenMediaOperationsPageView> getQueueJobs(
            @RequestParam(value = "status", defaultValue = "ALL") String status,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            HttpServletResponse response
    ) {
        disableCaching(response);
        return ResponseEntity.ok(mediaOperationsUseCase.getOperationsQueuePage(status, query, page, size));
    }

    @PostMapping(value = "/api/jobs/{jobId}/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<CancelQueueJobResponse> cancelQueueJob(
            @PathVariable UUID jobId,
            @RequestBody(required = false) CancelQueueJobRequest request
    ) {
        String reason = request != null ? request.reason() : "Hủy từ Hàng đợi xử lý media.";
        boolean cancelled = mediaOperationsUseCase.cancelJob(jobId, reason);
        return ResponseEntity.ok(new CancelQueueJobResponse(jobId, cancelled));
    }

    @PostMapping(value = "/api/jobs/{jobId}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<IncrementalJobRequestOutcomeView> retryQueueJob(
            @PathVariable UUID jobId,
            @RequestBody(required = false) RetryQueueJobRequest request
    ) {
        String idempotencyKey = request != null ? request.idempotencyKey() : null;
        IncrementalJobRequestOutcomeView outcome = mediaOperationsUseCase.retryFailedJob(jobId, idempotencyKey);
        HttpStatus status = "ENQUEUED".equals(outcome.outcome()) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(outcome);
    }

    @ExceptionHandler(ScreenIncrementalHlsDisabledException.class)
    @ResponseBody
    public ResponseEntity<QueueApiError> handleDisabled(ScreenIncrementalHlsDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new QueueApiError("INCREMENTAL_HLS_DISABLED", sanitize(ex.getMessage(), "Tính năng xử lý HLS đang tắt.")));
    }

    @ExceptionHandler(ScreenIncrementalHlsConflictException.class)
    @ResponseBody
    public ResponseEntity<QueueApiError> handleConflict(ScreenIncrementalHlsConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new QueueApiError(ex.getCode(), sanitize(ex.getMessage(), "Trạng thái tác vụ đã thay đổi.")));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    @ResponseBody
    public ResponseEntity<QueueApiError> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new QueueApiError("INVALID_QUEUE_ACTION", sanitize(ex.getMessage(), "Thao tác hàng đợi không hợp lệ.")));
    }

    @ExceptionHandler(RuntimeException.class)
    @ResponseBody
    public ResponseEntity<QueueApiError> handleUnexpected(RuntimeException ex) {
        log.warn("Unexpected error in AdminScreenMediaOperationsController: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new QueueApiError("QUEUE_ERROR", "Không thể hoàn tất thao tác hàng đợi lúc này."));
    }

    private static void disableCaching(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            response.setHeader("Pragma", "no-cache");
            response.setDateHeader("Expires", 0);
        }
    }

    private static String sanitize(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String clean = WINDOWS_ABSOLUTE_PATH.matcher(raw).replaceAll("[local-media]");
        clean = UNIX_ABSOLUTE_PATH.matcher(clean).replaceAll("[local-media]").trim();
        return clean.isBlank() ? fallback : clean;
    }

    public record CancelQueueJobRequest(@Size(max = 250) String reason) {
    }

    public record RetryQueueJobRequest(@Size(max = 128) String idempotencyKey) {
    }

    public record CancelQueueJobResponse(UUID jobId, boolean cancelled) {
    }

    public record QueueApiError(String code, String message) {
    }
}
