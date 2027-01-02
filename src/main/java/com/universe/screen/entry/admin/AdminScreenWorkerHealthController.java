package com.universe.screen.entry.admin;

import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthOverview;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Objects;

/**
 * Admin Screen Dedicated Media Worker Health page &amp; JSON endpoint (MS08-NEXT05-06 Stage C).
 *
 * <p>Reads strictly from durable DB-backed {@code media_worker_nodes} telemetry — never scans
 * Worker disk or makes live R2 probes on Admin polling cycles, and never exposes secrets or paths.
 */
@Controller
@RequestMapping("/admin/screen/worker-health")
public class AdminScreenWorkerHealthController {

    private static final String ACTIVE_MENU = "screen";

    private final ScreenWorkerHealthPort workerHealthPort;

    public AdminScreenWorkerHealthController(ScreenWorkerHealthPort workerHealthPort) {
        this.workerHealthPort = Objects.requireNonNull(workerHealthPort, "workerHealthPort cannot be null.");
    }

    @GetMapping({"", "/"})
    public String workerHealthPage(Model model, HttpServletResponse response) {
        disableCaching(response);
        WorkerHealthOverview overview = loadOverview();
        model.addAttribute("primaryWorker", overview.primary());
        model.addAttribute("workers", overview.workers());
        model.addAttribute("pageTitle", "Máy xử lý media");
        model.addAttribute("activeMenu", ACTIVE_MENU);
        model.addAttribute("activeWorkspaceTab", "queue");
        return "admin/screen/worker-health";
    }

    @GetMapping(value = "/api/status", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<WorkerHealthApiResponse> getWorkerHealthStatus(HttpServletResponse response) {
        disableCaching(response);
        WorkerHealthOverview overview = loadOverview();
        return ResponseEntity.ok(new WorkerHealthApiResponse(overview.primary(), overview.workers()));
    }

    private WorkerHealthOverview loadOverview() {
        WorkerHealthOverview overview = workerHealthPort.getWorkerHealthOverview();
        if (overview != null && overview.primary() != null) {
            return new WorkerHealthOverview(
                    overview.primary(),
                    overview.workers() != null ? overview.workers() : List.of()
            );
        }
        List<WorkerHealthView> workers = workerHealthPort.listWorkerHealth();
        List<WorkerHealthView> safeWorkers = workers != null ? workers : List.of();
        WorkerHealthView primary = !safeWorkers.isEmpty()
                ? safeWorkers.get(0)
                : workerHealthPort.getPrimaryWorkerHealth();
        return new WorkerHealthOverview(primary, safeWorkers);
    }

    private static void disableCaching(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            response.setHeader("Pragma", "no-cache");
            response.setDateHeader("Expires", 0);
        }
    }

    public record WorkerHealthApiResponse(
            WorkerHealthView primary,
            List<WorkerHealthView> workers
    ) {
    }
}
