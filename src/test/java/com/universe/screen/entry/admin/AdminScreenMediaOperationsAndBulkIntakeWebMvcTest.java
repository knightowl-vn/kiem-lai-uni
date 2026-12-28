package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkerAndQueueSummaryView;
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
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

@WebMvcTest(controllers = {
        AdminScreenMediaOperationsController.class,
        AdminScreenBulkIntakeController.class
})
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-mvc-slice-32bytes"
})
@DisplayName("Phase D & E: Admin Media Operations & Bulk Intake WebMvc Auth + CSRF Tests")
class AdminScreenMediaOperationsAndBulkIntakeWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ManageScreenMediaOperationsUseCase mediaOperationsUseCase;

    @MockBean
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @MockBean
    private ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockBean
    private AccountStatusFilter accountStatusFilter;

    @MockBean
    private CustomAuthenticationFailureHandler customAuthenticationFailureHandler;

    @MockBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockBean
    private UserDetailsService userDetailsService;

    private final UUID titleId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();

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
        ScreenTitleDTO titleDto = new ScreenTitleDTO(
                titleId, "kiem-lai", "Kiếm Lai", "剑来", null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED,
                now, now, now, 26, null, 2024, "CN", null, null, null
        );
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(titleDto);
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

        mockMvc.perform(post("/admin/screen/titles/{titleId}/bulk-intake/api/submit", titleId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[]}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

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

        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake", titleId))
                .andExpect(status().isOk())
                .andExpect(view().name("admin/screen/bulk-intake"));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/bulk-intake/api/sources", titleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultEncodingProfile").value("efficient-h264-v1"));
    }
}
