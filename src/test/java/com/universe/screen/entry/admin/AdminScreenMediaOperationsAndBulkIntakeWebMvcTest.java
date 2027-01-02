package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkerAndQueueSummaryView;
import com.universe.screen.application.ports.ScreenSourceIntakePort;
import com.universe.screen.application.ports.ScreenSourceIntakePort.SourceIntakeItemView;
import com.universe.screen.application.ports.ScreenSourceIntakePort.UploadClientConfigView;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.OperationActionsView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.OperationDiagnosticsView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.ScreenMediaWorkspaceView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.WorkerHealthPanelView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.WorkspaceOperationView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.WorkspaceSummaryView;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeDiscoveryView;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakePreviewResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeSubmitResult;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase.ScreenMediaOperationsPageView;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

@WebMvcTest(controllers = {
        AdminScreenMediaOperationsController.class,
        AdminScreenBulkIntakeController.class,
        AdminScreenWorkerHealthController.class
})
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-mvc-slice-32bytes"
})
@DisplayName("Phase D & E: Admin Media Operations & Bulk Intake WebMvc Auth + CSRF Tests")
class AdminScreenMediaOperationsAndBulkIntakeWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ManageScreenMediaOperationsUseCase mediaOperationsUseCase;

    @MockitoBean
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @MockitoBean
    private ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase;

    @MockitoBean
    private ScreenWorkerHealthPort workerHealthPort;

    @MockitoBean
    private ScreenSourceIntakePort sourceIntakePort;

    @MockitoBean
    private GetScreenMediaWorkspaceUseCase workspaceUseCase;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockitoBean
    private AccountStatusFilter accountStatusFilter;

    @MockitoBean
    private CustomAuthenticationFailureHandler customAuthenticationFailureHandler;

    @MockitoBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockitoBean
    private UserDetailsService userDetailsService;

    private final UUID titleId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();
    private final UUID intakeId = UUID.randomUUID();

    @BeforeEach
    void setup() throws Exception {
        doAnswer(inv -> {
            FilterChain chain = inv.getArgument(2);
            chain.doFilter((ServletRequest) inv.getArgument(0), (ServletResponse) inv.getArgument(1));
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());

        WorkerAndQueueSummaryView summary = new WorkerAndQueueSummaryView(
                "ONLINE", "worker-1", Instant.now(), 1, 2, 1, 0, 3, 0, "HEALTHY", null
        );
        when(mediaOperationsUseCase.getOperationsQueuePage(any(), any(), anyInt(), anyInt()))
                .thenReturn(new ScreenMediaOperationsPageView(summary, List.of(), 0, 20, 0, 0));
        when(mediaOperationsUseCase.cancelJob(eq(jobId), any())).thenReturn(true);
        when(mediaOperationsUseCase.retryFailedJob(eq(jobId), any())).thenReturn(
                new IncrementalJobRequestOutcomeView("ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING", UUID.randomUUID(), 1, List.of("2160p"), List.of("2160p"), List.of(), "ok")
        );
        Instant now = Instant.parse("2026-12-27T10:00:00Z");
        when(sourceIntakePort.archiveFailedIntake(eq(intakeId), any(), eq(false))).thenReturn(
                new SourceIntakeItemView(
                        intakeId, UUID.randomUUID(), "k-arch", "admin",
                        titleId, UUID.randomUUID(), "Tập 4", 4,
                        "REMOTE_UPLOAD", "worker-kali-01", "worker-kali-01-sources",
                        "uploads/ep4.mp4", "ep4.mp4", 1024L, 1024L, 100,
                        "2160p", "efficient-h264-v1", false, "INITIAL_ATTACH",
                        "CANCELLED", "a".repeat(64), null, null, null, null,
                        null, null, "ARCHIVED_BY_ADMIN", "Đã lưu trữ bởi quản trị viên.",
                        false, 1, null, now, now, now, true, null
                )
        );
        ScreenTitleDTO titleDto = new ScreenTitleDTO(
                titleId, "kiem-lai", "Kiếm Lai", "剑来", null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED,
                now, now, now, 26, null, 2024, "CN", null, null, null
        );
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(titleDto);
        when(bulkIntakeUseCase.getUploadClientConfig()).thenReturn(
                new UploadClientConfigView(true, "https://media.kiemlaiuni.com/api/worker/uploads", 16777216L, 21474836480L, "worker-dedicated-01-sources", "WEB_ONLY")
        );
        when(bulkIntakeUseCase.isAsyncIntakeEnabled()).thenReturn(true);
        WorkerHealthView liveWorker = new WorkerHealthView(
                "worker-dedicated-01", "Máy xử lý chuyên dụng 01", "MEDIA_WORKER", "ONLINE_IDLE",
                "ms08-next05-06", 1, true, "worker-dedicated-01-sources",
                true, 0, 0, 0, 1, 2L,
                120_000_000_000L, 500_000_000_000L, 60_000_000_000L, 120_000_000_000L,
                2_147_483_648L, 2, "HEALTHY", null, now, "HEALTHY",
                "READY", true, true, now, now.minusSeconds(3600), false, null
        );
        when(workerHealthPort.getPrimaryWorkerHealth()).thenReturn(liveWorker);
        when(workerHealthPort.listWorkerHealth()).thenReturn(List.of(liveWorker));
        when(workspaceUseCase.getWorkspace(any(), any(), anyInt(), anyInt(), anyInt())).thenAnswer(inv -> {
            WorkerHealthView primary = null;
            boolean avail = true;
            try {
                List<WorkerHealthView> listed = workerHealthPort.listWorkerHealth();
                primary = (listed != null && !listed.isEmpty()) ? listed.get(0) : workerHealthPort.getPrimaryWorkerHealth();
            } catch (RuntimeException ex) {
                avail = false;
            }
            return new ScreenMediaWorkspaceView(
                    now,
                    new WorkerHealthPanelView(avail, !avail || primary == null || !"ONLINE_IDLE".equals(primary.observedState()), primary, primary != null && primary.workerId() != null ? 1 : 0, now),
                    new WorkspaceSummaryView(1, 2, 0, 3, 1, true, true, "ok"),
                    List.of(),
                    List.of(),
                    0, 20, 0, 0, false, "ALL", ""
            );
        });
        when(bulkIntakeUseCase.discoverSources(titleId)).thenReturn(
                new BulkIntakeDiscoveryView(titleId, "Kiếm Lai", "SERIES", true, true, "efficient-h264-v1", 50, List.of(), List.of())
        );
        when(bulkIntakeUseCase.previewBatch(eq(titleId), any())).thenReturn(
                new BulkIntakePreviewResult(titleId, 1, 1, 0, 0, 0, 1, 1000L, List.of())
        );
        when(bulkIntakeUseCase.submitBatch(eq(titleId), any(), any())).thenReturn(
                new BulkIntakeSubmitResult(titleId, 1, 1, 0, 0, List.of())
        );
    }

    @Test
    @WithMockUser(roles = "USER")
    @DisplayName("Regular USER is denied access to Media Operations and Bulk Intake endpoints")
    void regularUserIsDenied() throws Exception {
        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get("/admin/screen/media-operations/api/workspace"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get("/admin/screen/worker-health"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get("/admin/screen/worker-health/api/status"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake", titleId))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("POST mutations enforce CSRF and succeed when CSRF token is present")
    void adminPostEndpointsEnforceCsrfAndSucceed() throws Exception {
        mockMvc.perform(post("/admin/screen/media-operations/api/jobs/{jobId}/cancel", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post("/admin/screen/media-operations/api/jobs/{jobId}/cancel", jobId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"test\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled").value(true));

        mockMvc.perform(post("/admin/screen/media-operations/api/jobs/{jobId}/retry", jobId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"k1\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.outcome").value("ENQUEUED"));

        mockMvc.perform(post("/admin/screen/media-operations/api/intakes/{intakeId}/archive", intakeId)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post("/admin/screen/media-operations/api/intakes/{intakeId}/archive", intakeId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.failureCode").value("ARCHIVED_BY_ADMIN"))
                .andExpect(jsonPath("$.resolved").value(true));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/bulk-intake/api/submit", titleId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[]}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post("/admin/screen/media-operations/api/intakes/{intakeId}/archive", intakeId)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post("/admin/screen/media-operations/api/intakes/{intakeId}/archive", intakeId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.failureCode").value("ARCHIVED_BY_ADMIN"))
                .andExpect(jsonPath("$.resolved").value(true));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/bulk-intake/api/submit", titleId)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[]}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.acceptedCount").value(1));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("ADMIN SSR and JSON read endpoints render cleanly")
    void adminReadEndpointsSucceed() throws Exception {
        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/screen/media-operations"));

        mockMvc.perform(get("/admin/screen/media-operations/api/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.workerHealthState").value("ONLINE"))
                .andExpect(jsonPath("$.summary.waitingCount").value(2));

        mockMvc.perform(get("/admin/screen/media-operations/api/workspace"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workerHealth.telemetryAvailable").value(true))
                .andExpect(jsonPath("$.workerHealth.primary.observedState").value("ONLINE_IDLE"))
                .andExpect(jsonPath("$.summary.activeCount").value(1))
                .andExpect(jsonPath("$.summary.waitingCount").value(2));

        WorkerHealthView primaryWorker = workerHealthPort.getPrimaryWorkerHealth();
        when(workspaceUseCase.getWorkspace(any(), any(), anyInt(), anyInt(), anyInt(), eq(false))).thenReturn(
                new ScreenMediaWorkspaceView(
                        Instant.parse("2026-12-27T10:00:00Z"),
                        new WorkerHealthPanelView(true, false, primaryWorker, 1, Instant.parse("2026-12-27T10:00:00Z")),
                        new WorkspaceSummaryView(1, 2, 0, 3, 4, true, true, "ok"),
                        List.of(), List.of(), 0, 20, 0, 0, false, "ALL", "", 0, 0, false, false, null
                )
        );
        mockMvc.perform(get("/admin/screen/media-operations/api/workspace").param("includeHistory", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.historyLoaded").value(false))
                .andExpect(jsonPath("$.summary.historyCount").value(4));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake", titleId))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/screen/bulk-intake"));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake/api/sources", titleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultEncodingProfile").value("efficient-h264-v1"));

        mockMvc.perform(get("/admin/screen/worker-health"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/screen/worker-health"));

        mockMvc.perform(get("/admin/screen/worker-health/api/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.primary.workerId").value("worker-dedicated-01"))
                .andExpect(jsonPath("$.primary.observedState").value("ONLINE_IDLE"));
    }

    @Test
    @WithMockUser(roles = "SUPER_ADMIN")
    @DisplayName("CONSOLIDATE01: SUPER_ADMIN gets single active Screen sidebar item and workspace nav across queue, worker-health, and bulk-intake")
    void superAdminSeesConsolidatedSidebarAndWorkspaceNav() throws Exception {
        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")))
                .andExpect(content().string(not(containsString("<span>Hàng đợi xử lý media</span>"))))
                .andExpect(content().string(not(containsString("<span>Máy xử lý media</span>"))))
                .andExpect(content().string(containsString("Danh sách phim")))
                .andExpect(content().string(containsString("Hàng đợi")))
                .andExpect(content().string(containsString("Đang hoạt động (rảnh)")))
                .andExpect(content().string(containsString("Chi tiết kỹ thuật")))
                .andExpect(content().string(not(containsString("id=\"opsWorkerDetails\" class=\"kl-disclosure kl-worker-disclosure\" open=\"open\""))));

        mockMvc.perform(get("/admin/screen/worker-health"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")))
                .andExpect(content().string(containsString("Danh sách phim")))
                .andExpect(content().string(containsString("Hàng đợi")));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake", titleId))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")))
                .andExpect(content().string(containsString("<h1>Thêm video</h1>")))
                .andExpect(content().string(containsString("id=\"bulkWorkerBar\"")))
                .andExpect(content().string(containsString("Kiểm tra kết nối")))
                .andExpect(content().string(containsString("id=\"bulkAdvancedOptions\"")))
                .andExpect(content().string(containsString("Tùy chọn nâng cao")))
                .andExpect(content().string(containsString("target=\"_blank\"")))
                .andExpect(content().string(not(containsString("id=\"bulkStepper\""))))
                .andExpect(content().string(not(containsString("Bước 1/4"))));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("CONSOLIDATE01: Media Operations renders truthful no-worker, low-disk/degraded-R2, and unavailable telemetry states without fabricating healthy status")
    void mediaOperationsRendersTruthfulWorkerStates() throws Exception {
        Instant now = Instant.parse("2026-12-27T10:00:00Z");

        // 1. No registered worker
        WorkerHealthView noWorker = new WorkerHealthView(
                null, "Chưa có máy xử lý đăng ký", "UNKNOWN", "OFFLINE",
                "UNKNOWN", 0, false, null, false, 0, 0, 0, 1, 0L,
                null, null, null, null, null, 0,
                "UNKNOWN", null, null, "UNKNOWN", "UNKNOWN", false, false,
                null, null, false,
                "Chưa ghi nhận tín hiệu từ máy xử lý media. Phát video HLS công khai vẫn hoạt động bình thường."
        );
        when(workerHealthPort.listWorkerHealth()).thenReturn(List.of());
        when(workerHealthPort.getPrimaryWorkerHealth()).thenReturn(noWorker);

        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Chưa có máy xử lý đăng ký")))
                .andExpect(content().string(containsString("Đĩa trống: Chưa có dữ liệu")))
                .andExpect(content().string(not(containsString("Đang hoạt động (rảnh)"))));

        // 2. Low disk + Degraded R2
        WorkerHealthView degradedWorker = new WorkerHealthView(
                "worker-kali-01", "Kali Worker", "MEDIA_WORKER", "STORAGE_LOW",
                "ms08-next05-06", 1, true, "worker-kali-01-sources",
                false, 0, 0, 1, 1, 3L,
                200_000_000L, 500_000_000_000L, 150_000_000L, 120_000_000_000L,
                5_000_000_000L, 4, "DEGRADED_OPEN", "R2 503 timeout", now, "HEALTHY",
                "CONFIGURED", true, true, now, now.minusSeconds(3600), true,
                "Dung lượng đĩa khả dụng thấp — tạm ngưng nhận thêm tệp tải lên cho đến khi giải phóng dung lượng."
        );
        when(workerHealthPort.listWorkerHealth()).thenReturn(List.of(degradedWorker));
        when(workerHealthPort.getPrimaryWorkerHealth()).thenReturn(degradedWorker);

        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Dung lượng đĩa thấp")))
                .andExpect(content().string(containsString("Tạm ngắt bảo vệ R2")))
                .andExpect(content().string(containsString("R2 503 timeout")));

        // 3. Telemetry unavailable (exception from port) -> fails truthfully, never fabricates healthy
        when(workerHealthPort.listWorkerHealth()).thenThrow(new IllegalStateException("DB telemetry timeout"));

        mockMvc.perform(get("/admin/screen/media-operations"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Chưa xác minh")))
                .andExpect(content().string(containsString("Không thể đọc dữ liệu trạng thái máy xử lý")))
                .andExpect(content().string(not(containsString("Đang hoạt động (rảnh)"))));
    }
}
