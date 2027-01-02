package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenSourceIntakePort;
import com.universe.screen.application.ports.ScreenSourceIntakePort.SourceIntakeItemView;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthOverview;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.ScreenMediaWorkspaceView;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase.ScreenMediaOperationsPageView;
import com.universe.shared.exceptions.BaseApplicationException;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import tools.jackson.databind.ObjectMapper;

import java.security.Principal;
import java.util.List;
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
    private static final String ACTIVE_MENU = "screen";
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"'<>|]+");
    private static final Pattern UNIX_ABSOLUTE_PATH = Pattern.compile("(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/){2,}[^\\s\"'<>|]*");

    private final ManageScreenMediaOperationsUseCase mediaOperationsUseCase;
    private final ScreenSourceIntakePort sourceIntakePort;
    private final ScreenWorkerHealthPort workerHealthPort;
    private final GetScreenMediaWorkspaceUseCase workspaceUseCase;
    private final ObjectMapper objectMapper;

    public AdminScreenMediaOperationsController(
            ManageScreenMediaOperationsUseCase mediaOperationsUseCase
    ) {
        this(mediaOperationsUseCase, null, null, null, null);
    }

    public AdminScreenMediaOperationsController(
            ManageScreenMediaOperationsUseCase mediaOperationsUseCase,
            ScreenSourceIntakePort sourceIntakePort
    ) {
        this(mediaOperationsUseCase, sourceIntakePort, null, null, null);
    }

    public AdminScreenMediaOperationsController(
            ManageScreenMediaOperationsUseCase mediaOperationsUseCase,
            ScreenSourceIntakePort sourceIntakePort,
            ScreenWorkerHealthPort workerHealthPort
    ) {
        this(mediaOperationsUseCase, sourceIntakePort, workerHealthPort, null, null);
    }

    @Autowired
    public AdminScreenMediaOperationsController(
            ManageScreenMediaOperationsUseCase mediaOperationsUseCase,
            @Autowired(required = false) ScreenSourceIntakePort sourceIntakePort,
            @Autowired(required = false) ScreenWorkerHealthPort workerHealthPort,
            @Autowired(required = false) GetScreenMediaWorkspaceUseCase workspaceUseCase,
            @Autowired(required = false) ObjectMapper objectMapper
    ) {
        this.mediaOperationsUseCase = Objects.requireNonNull(
                mediaOperationsUseCase, "ManageScreenMediaOperationsUseCase cannot be null."
        );
        this.sourceIntakePort = sourceIntakePort;
        this.workerHealthPort = workerHealthPort;
        this.workspaceUseCase = workspaceUseCase;
        this.objectMapper = objectMapper;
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
        ScreenMediaWorkspaceView workspace = workspaceUseCase != null
                ? workspaceUseCase.getWorkspace(status, query, page, size, 20)
                : null;
        if (workspace != null) {
            model.addAttribute("workspace", workspace);
            model.addAttribute("workspaceInitialJson", serializeSafeInlineJson(workspace));
            model.addAttribute("primaryWorker", workspace.workerHealth() != null ? workspace.workerHealth().primary() : null);
            model.addAttribute("queuePage", null);
        } else {
            ScreenMediaOperationsPageView initialPage = mediaOperationsUseCase.getOperationsQueuePage(
                    status, query, page, size
            );
            WorkerHealthView primaryWorker = resolveInitialPrimaryWorker();
            model.addAttribute("workspace", null);
            model.addAttribute("workspaceInitialJson", null);
            model.addAttribute("queuePage", initialPage);
            model.addAttribute("primaryWorker", primaryWorker);
        }
        model.addAttribute("statusFilter", status != null ? status : "ALL");
        model.addAttribute("searchQuery", query != null ? query : "");
        model.addAttribute("pageTitle", "Quản lý Screen");
        model.addAttribute("pageSubtitle", "Hàng đợi tiếp nhận nguồn, mã hóa HLS và tình trạng máy xử lý media");
        model.addAttribute("activeMenu", ACTIVE_MENU);
        model.addAttribute("activeWorkspaceTab", "queue");
        return "admin/screen/media-operations";
    }

    @GetMapping(value = "/api/workspace", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<ScreenMediaWorkspaceView> getWorkspace(
            @RequestParam(value = "status", defaultValue = "ALL") String status,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "historyLimit", defaultValue = "20") int historyLimit,
            @RequestParam(value = "includeHistory", defaultValue = "true") boolean includeHistory,
            HttpServletResponse response
    ) {
        disableCaching(response);
        if (workspaceUseCase == null) {
            throw new IllegalStateException("Dịch vụ tổng hợp hàng đợi chưa khả dụng.");
        }
        ScreenMediaWorkspaceView view = includeHistory
                ? workspaceUseCase.getWorkspace(status, query, page, size, historyLimit)
                : workspaceUseCase.getWorkspace(status, query, page, size, historyLimit, false);
        return ResponseEntity.ok(view);
    }

    private WorkerHealthView resolveInitialPrimaryWorker() {
        if (workerHealthPort == null) {
            return null;
        }
        try {
            WorkerHealthOverview overview = workerHealthPort.getWorkerHealthOverview();
            if (overview != null && overview.primary() != null) {
                return overview.primary();
            }
            List<WorkerHealthView> workers = workerHealthPort.listWorkerHealth();
            if (workers != null && !workers.isEmpty()) {
                return workers.get(0);
            }
            return workerHealthPort.getPrimaryWorkerHealth();
        } catch (RuntimeException ex) {
            log.warn("Unable to read durable worker health telemetry for media operations SSR: {}", ex.getMessage());
            return null;
        }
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

    @GetMapping(value = "/api/intakes", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<List<SourceIntakeItemView>> getActiveIntakes(HttpServletResponse response) {
        disableCaching(response);
        if (sourceIntakePort == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(sourceIntakePort.listActiveAndRecent(50));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> cancelIntake(
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        if (sourceIntakePort == null) {
            throw new IllegalStateException("Dịch vụ tiếp nhận nguồn chưa khả dụng.");
        }
        String actor = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim() : "admin";
        return ResponseEntity.ok(sourceIntakePort.cancelIntake(intakeId, actor, "Hủy từ Hàng đợi xử lý media.", forceOverride));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> retryIntake(
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        if (sourceIntakePort == null) {
            throw new IllegalStateException("Dịch vụ tiếp nhận nguồn chưa khả dụng.");
        }
        String actor = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim() : "admin";
        return ResponseEntity.ok(sourceIntakePort.retryIntake(intakeId, actor, forceOverride));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/recover-relocation", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> recoverIntakeRelocation(
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        if (sourceIntakePort == null) {
            throw new IllegalStateException("Dịch vụ tiếp nhận nguồn chưa khả dụng.");
        }
        String actor = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim() : "admin";
        return ResponseEntity.ok(sourceIntakePort.recoverFailedIntakeAsRelocation(intakeId, actor, forceOverride));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/archive", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> archiveFailedIntake(
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        if (sourceIntakePort == null) {
            throw new IllegalStateException("Dịch vụ tiếp nhận nguồn chưa khả dụng.");
        }
        String actor = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim() : "admin";
        return ResponseEntity.ok(sourceIntakePort.archiveFailedIntake(intakeId, actor, forceOverride));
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

    @ExceptionHandler(BaseApplicationException.class)
    @ResponseBody
    public ResponseEntity<QueueApiError> handleDomainAppException(BaseApplicationException ex) {
        String errCode = ex.getErrorCode() != null ? ex.getErrorCode() : "";
        HttpStatus status = switch (errCode) {
            case "INTAKE_ACTOR_FORBIDDEN" -> HttpStatus.FORBIDDEN;
            case "ACTIVE_INTAKE_ALREADY_EXISTS" -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(status)
                .body(new QueueApiError(errCode, sanitize(ex.getMessage(), "Thao tác hàng đợi không hợp lệ.")));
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

    private String serializeSafeInlineJson(ScreenMediaWorkspaceView workspace) {
        if (workspace == null || objectMapper == null) {
            return null;
        }
        try {
            String raw = objectMapper.writeValueAsString(workspace);
            return raw.replace("<", "\\u003c")
                    .replace(">", "\\u003e")
                    .replace("&", "\\u0026")
                    .replace("\u2028", "\\u2028")
                    .replace("\u2029", "\\u2029");
        } catch (RuntimeException ex) {
            log.warn("Unable to serialize initial SSR workspace snapshot: {}", ex.getMessage());
            return null;
        }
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
