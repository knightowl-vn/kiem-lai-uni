package com.universe.screen.entry.admin;

import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenSourceIntakePort.RemoteUploadCapabilityView;
import com.universe.screen.application.ports.ScreenSourceIntakePort.SourceIntakeItemView;
import com.universe.screen.application.ports.ScreenSourceIntakePort.UploadClientConfigView;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthOverview;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.AsyncBatchAcceptedResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeBatchRequest;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeDiscoveryView;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakePreviewResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeSubmitResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.RemoteUploadBatchRequest;
import com.universe.shared.exceptions.BaseApplicationException;
import jakarta.servlet.http.HttpServletResponse;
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
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.security.Principal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Admin Screen Bulk Episode Intake & Source Mapping controller ("Thêm video hàng loạt", Phase E).
 *
 * <p>Protected automatically under {@code /admin/**} ADMIN authorization and CSRF rules.
 * Confined strictly to local-first sources inside the configured allowed root directory.
 */
@Controller
@RequestMapping("/admin/screen/titles/{titleId}/bulk-intake")
public class AdminScreenBulkIntakeController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenBulkIntakeController.class);
    private static final String ACTIVE_MENU = "screen";

    private final GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;
    private final ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase;
    private final ScreenWorkerHealthPort workerHealthPort;

    public AdminScreenBulkIntakeController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase
    ) {
        this(getScreenTitleDetailUseCase, bulkIntakeUseCase, null);
    }

    @Autowired
    public AdminScreenBulkIntakeController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase,
            @Autowired(required = false) ScreenWorkerHealthPort workerHealthPort
    ) {
        this.getScreenTitleDetailUseCase = Objects.requireNonNull(
                getScreenTitleDetailUseCase, "GetScreenTitleDetailUseCase cannot be null."
        );
        this.bulkIntakeUseCase = Objects.requireNonNull(
                bulkIntakeUseCase, "ManageScreenBulkEpisodeIntakeUseCase cannot be null."
        );
        this.workerHealthPort = workerHealthPort;
    }

    @GetMapping({"", "/"})
    public String bulkIntakePage(
            @PathVariable UUID titleId,
            Model model,
            Principal principal,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);
        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            UploadClientConfigView uploadConfig = bulkIntakeUseCase.getUploadClientConfig();
            WorkerHealthView primaryWorker = resolveInitialPrimaryWorker();
            model.addAttribute("title", title);
            model.addAttribute("uploadConfig", uploadConfig);
            model.addAttribute("primaryWorker", primaryWorker);
            model.addAttribute("asyncIntakeEnabled", bulkIntakeUseCase.isAsyncIntakeEnabled());
            model.addAttribute("localFirstEnabled", bulkIntakeUseCase.isLocalFirstEnabled());
            model.addAttribute("currentActor", resolveActor(principal));
            model.addAttribute("pageTitle", "Quản lý Screen");
            model.addAttribute("activeMenu", ACTIVE_MENU);
            return "admin/screen/bulk-intake";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
        }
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
            log.warn("Unable to read durable worker health telemetry for bulk intake SSR: {}", ex.getMessage());
            return null;
        }
    }

    @GetMapping(value = "/api/sources", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<BulkIntakeDiscoveryView> discoverSources(
            @PathVariable UUID titleId,
            HttpServletResponse response
    ) {
        disableCaching(response);
        return ResponseEntity.ok(bulkIntakeUseCase.discoverSources(titleId));
    }

    @PostMapping(
            value = "/api/preview",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @ResponseBody
    public ResponseEntity<BulkIntakePreviewResult> previewBatch(
            @PathVariable UUID titleId,
            @RequestBody BulkIntakeBatchRequest request
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.previewBatch(titleId, request));
    }

    @PostMapping(
            value = "/api/submit",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @ResponseBody
    public ResponseEntity<BulkIntakeSubmitResult> submitBatch(
            @PathVariable UUID titleId,
            @RequestBody BulkIntakeBatchRequest request,
            Principal principal
    ) {
        String actor = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim()
                : "admin";
        BulkIntakeSubmitResult result = bulkIntakeUseCase.submitBatch(titleId, request, actor);
        HttpStatus status = (result.acceptedCount() > 0 || result.alreadyQueuedCount() > 0)
                ? HttpStatus.ACCEPTED
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(result);
    }

    @PostMapping(
            value = "/api/submit-async",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @ResponseBody
    public ResponseEntity<AsyncBatchAcceptedResult> submitBatchAsync(
            @PathVariable UUID titleId,
            @RequestBody BulkIntakeBatchRequest request,
            Principal principal
    ) {
        String actor = resolveActor(principal);
        AsyncBatchAcceptedResult result = bulkIntakeUseCase.submitBatchAsync(titleId, request, actor);
        HttpStatus status = (result.acceptedCount() > 0 || result.alreadyQueuedCount() > 0)
                ? HttpStatus.ACCEPTED
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(result);
    }

    @PostMapping(
            value = "/api/preview-remote",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @ResponseBody
    public ResponseEntity<BulkIntakePreviewResult> previewRemoteUploadBatch(
            @PathVariable UUID titleId,
            @RequestBody RemoteUploadBatchRequest request
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.previewRemoteUploadBatch(titleId, request));
    }

    @PostMapping(
            value = "/api/upload-sessions",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    @ResponseBody
    public ResponseEntity<AsyncBatchAcceptedResult> createRemoteUploadSessions(
            @PathVariable UUID titleId,
            @RequestBody RemoteUploadBatchRequest request,
            Principal principal
    ) {
        String actor = resolveActor(principal);
        AsyncBatchAcceptedResult result = bulkIntakeUseCase.createRemoteUploadSessions(titleId, request, actor);
        HttpStatus status = (result.acceptedCount() > 0 || result.alreadyQueuedCount() > 0)
                ? HttpStatus.ACCEPTED
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(result);
    }

    @PostMapping(value = "/api/upload-sessions/{intakeId}/refresh-token", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<RemoteUploadCapabilityView> refreshUploadToken(
            @PathVariable UUID titleId,
            @PathVariable UUID intakeId,
            Principal principal
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.refreshUploadCapability(titleId, intakeId, resolveActor(principal)));
    }

    @GetMapping(value = "/api/intakes", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<List<SourceIntakeItemView>> listTitleIntakes(
            @PathVariable UUID titleId,
            @RequestParam(value = "batchId", required = false) UUID batchId,
            HttpServletResponse response
    ) {
        disableCaching(response);
        return ResponseEntity.ok(bulkIntakeUseCase.listTitleIntakes(titleId, batchId));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> cancelIntake(
            @PathVariable UUID titleId,
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.cancelIntake(
                titleId, intakeId, resolveActor(principal), "Hủy bởi quản trị viên.", forceOverride
        ));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> retryIntake(
            @PathVariable UUID titleId,
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.retryIntake(titleId, intakeId, resolveActor(principal), forceOverride));
    }

    @PostMapping(value = "/api/intakes/{intakeId}/recover-relocation", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<SourceIntakeItemView> recoverIntakeRelocation(
            @PathVariable UUID titleId,
            @PathVariable UUID intakeId,
            @RequestParam(value = "forceOverride", defaultValue = "false") boolean forceOverride,
            Principal principal
    ) {
        return ResponseEntity.ok(bulkIntakeUseCase.recoverFailedIntakeAsRelocation(
                titleId, intakeId, resolveActor(principal), forceOverride
        ));
    }

    private static String resolveActor(Principal principal) {
        return (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim()
                : "admin";
    }

    @ExceptionHandler(ScreenTitleNotFoundException.class)
    @ResponseBody
    public ResponseEntity<BulkIntakeApiError> handleNotFound(ScreenTitleNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new BulkIntakeApiError("NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(ScreenLocalFirstDisabledException.class)
    @ResponseBody
    public ResponseEntity<BulkIntakeApiError> handleLocalFirstDisabled(ScreenLocalFirstDisabledException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new BulkIntakeApiError("LOCAL_FIRST_DISABLED", ex.getMessage()));
    }

    @ExceptionHandler(BaseApplicationException.class)
    @ResponseBody
    public ResponseEntity<BulkIntakeApiError> handleDomainApplicationException(BaseApplicationException ex) {
        String errCode = ex.getErrorCode() != null ? ex.getErrorCode() : "";
        HttpStatus status = switch (errCode) {
            case "INTAKE_ACTOR_FORBIDDEN" -> HttpStatus.FORBIDDEN;
            case "ACTIVE_INTAKE_ALREADY_EXISTS" -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(status)
                .body(new BulkIntakeApiError(errCode, ex.getMessage()));
    }

    @ExceptionHandler({ScreenInvalidHlsRenditionSelectionException.class, IllegalArgumentException.class, IllegalStateException.class})
    @ResponseBody
    public ResponseEntity<BulkIntakeApiError> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new BulkIntakeApiError("INVALID_BULK_INTAKE_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(RuntimeException.class)
    @ResponseBody
    public ResponseEntity<BulkIntakeApiError> handleUnexpected(RuntimeException ex) {
        log.warn("Unexpected error in AdminScreenBulkIntakeController: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new BulkIntakeApiError("BULK_INTAKE_ERROR", "Không thể hoàn tất thao tác thêm video hàng loạt lúc này."));
    }

    private static void disableCaching(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            response.setHeader("Pragma", "no-cache");
            response.setDateHeader("Expires", 0);
        }
    }

    public record BulkIntakeApiError(String code, String message) {
    }
}
