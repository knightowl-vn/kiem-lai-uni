package com.universe.screen.entry.admin;

import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeBatchRequest;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeDiscoveryView;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakePreviewResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeSubmitResult;
import jakarta.servlet.http.HttpServletResponse;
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
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.security.Principal;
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

    public AdminScreenBulkIntakeController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase
    ) {
        this.getScreenTitleDetailUseCase = Objects.requireNonNull(
                getScreenTitleDetailUseCase, "GetScreenTitleDetailUseCase cannot be null."
        );
        this.bulkIntakeUseCase = Objects.requireNonNull(
                bulkIntakeUseCase, "ManageScreenBulkEpisodeIntakeUseCase cannot be null."
        );
    }

    @GetMapping({"", "/"})
    public String bulkIntakePage(
            @PathVariable UUID titleId,
            Model model,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);
        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            model.addAttribute("title", title);
            model.addAttribute("pageTitle", "Thêm video hàng loạt — " + title.title());
            model.addAttribute("activeMenu", ACTIVE_MENU);
            return "admin/screen/bulk-intake";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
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
