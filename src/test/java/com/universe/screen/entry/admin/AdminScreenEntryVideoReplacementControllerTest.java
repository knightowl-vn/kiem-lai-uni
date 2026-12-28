package com.universe.screen.entry.admin;

import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDisabledException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementNotFoundException;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementDetailView;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementStatusSummary;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController.CancelVideoReplacementRequest;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController.CommitCutoverRequest;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController.ReplacementApiError;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController.RetryVideoReplacementRequest;
import com.universe.screen.entry.admin.AdminScreenEntryVideoReplacementController.StageVideoReplacementRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-B AdminScreenEntryVideoReplacementController Backend REST Contract Tests")
class AdminScreenEntryVideoReplacementControllerTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

    @Mock
    private ManageScreenEntryVideoReplacementUseCase useCase;

    private AdminScreenEntryVideoReplacementController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        controller = new AdminScreenEntryVideoReplacementController(useCase);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("GET status returns 200 read-only payload even from non-loopback admin address")
    void getStatusReturnsOk() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID activeVideoId = UUID.randomUUID();
        ReplacementDetailView detail = sampleDetail(UUID.randomUUID(), entryId, "PACKAGING");
        when(useCase.getReplacementStatus(titleId, entryId)).thenReturn(
                new ReplacementStatusSummary(true, titleId, entryId, "PUBLISHED", activeVideoId, 1200L, detail, List.of(detail))
        );

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements", titleId, entryId)
                        .with(req -> {
                            req.setRemoteAddr("203.0.113.10");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stagedReplacementEnabled").value(true))
                .andExpect(jsonPath("$.currentReplacement.status").value("PACKAGING"))
                .andExpect(jsonPath("$.currentReplacement.reviewWarnings[0]").value("Cảnh báo mẫu"));
    }

    @Test
    @DisplayName("POST stage enforces loopback origin (403 on remote IP), returns 201 Created and 202 Accepted on active preparation lease")
    void postStageEnforcesLoopbackAndReturns201Or202() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        String body = """
                {
                  "idempotencyKey": "idem-1",
                  "candidateVideoRelativePath": "kiem-lai/ep01-v2.mp4",
                  "originalAudioLanguage": "zh",
                  "originalAudioLabel": "Âm thanh gốc",
                  "archiveSupersededOriginalAudio": true,
                  "updateDurationOnCutover": false
                }
                """;

        // 1. Remote IP -> 403 LOOPBACK_ORIGIN_REQUIRED before touching useCase
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.5");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("LOOPBACK_ORIGIN_REQUIRED"));
        verifyNoInteractions(useCase);

        // 2. Loopback IP + inProgressAccepted=false -> 201 Created
        when(useCase.stageReplacement(any())).thenReturn(
                new ReplacementOperationResult(false, sampleDetail(replId, entryId, "PACKAGING"))
        );
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        }))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.inProgressAccepted").value(false))
                .andExpect(jsonPath("$.replacement.status").value("PACKAGING"));

        // 3. Loopback IP + inProgressAccepted=true -> 202 Accepted
        when(useCase.stageReplacement(any())).thenReturn(
                new ReplacementOperationResult(true, sampleDetail(replId, entryId, "STAGED"))
        );
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> {
                            req.setRemoteAddr("::1");
                            return req;
                        }))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.inProgressAccepted").value(true));
    }

    @Test
    @DisplayName("POST recover, retry, cancel, and cutover endpoints map cleanly on loopback")
    void lifecycleActionEndpointsMapCleanly() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        UUID retryReplId = UUID.randomUUID();

        when(useCase.recoverReplacement(titleId, entryId, replId))
                .thenReturn(new ReplacementOperationResult(false, sampleDetail(replId, entryId, "PACKAGING")));
        when(useCase.retryFailedReplacement(eq(titleId), eq(entryId), eq(replId), eq("retry-key-2"), eq("owner")))
                .thenReturn(new ReplacementOperationResult(false, sampleDetail(retryReplId, entryId, "PACKAGING")));
        when(useCase.cancelReplacement(eq(titleId), eq(entryId), eq(replId), eq("owner"), eq("Admin hủy")))
                .thenReturn(new ReplacementOperationResult(false, sampleDetail(replId, entryId, "CANCELLED")));
        when(useCase.commitCutover(any()))
                .thenReturn(new ReplacementOperationResult(false, sampleDetail(replId, entryId, "CUTOVER_COMMITTED")));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements/{replacementId}/recover",
                        titleId, entryId, replId)
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replacement.status").value("PACKAGING"));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements/{replacementId}/retry",
                        titleId, entryId, replId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"retry-key-2\"}")
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.replacement.replacementId").value(retryReplId.toString()));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements/{replacementId}/cancel",
                        titleId, entryId, replId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Admin hủy\"}")
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replacement.status").value("CANCELLED"));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements/{replacementId}/cutover",
                        titleId, entryId, replId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedGeneration\":1,\"expectedPersistenceVersion\":2,\"updateDurationOnCutover\":true}")
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replacement.status").value("CUTOVER_COMMITTED"));

        verify(useCase).recoverReplacement(titleId, entryId, replId);
        verify(useCase).commitCutover(any());
    }

    @Test
    @DisplayName("Exception handlers map disabled(503), not-found(404), conflict(409), and sanitize host filesystem paths")
    void exceptionHandlersMapStatusCodesAndSanitizePaths() {
        ResponseEntity<ReplacementApiError> disabled = controller.handleDisabled(
                new ScreenVideoReplacementDisabledException()
        );
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(disabled.getBody().code()).isEqualTo("STAGED_REPLACEMENT_DISABLED");

        ResponseEntity<ReplacementApiError> notFound = controller.handleNotFound(
                new ScreenVideoReplacementNotFoundException(UUID.randomUUID())
        );
        assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<ReplacementApiError> conflict = controller.handleConflict(
                new ScreenVideoReplacementConflictException("CONFLICT", "Xung đột với tệp C:\\Users\\Owner\\Videos\\secret.mp4")
        );
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody().message()).doesNotContain("C:\\Users").contains("[local-media]");
    }

    @Test
    @DisplayName("OPT05B: POST stage forwards explicit encodingProfile and 4K-only requestedVideoRenditions to use case")
    void opt05bPostStageForwardsEncodingProfileAndFourKOnlyRenditions() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        String body = """
                {
                  "idempotencyKey": "idem-opt05b-4k",
                  "candidateVideoRelativePath": "kiem-lai/ep01-4k.mp4",
                  "originalAudioLanguage": "zh",
                  "originalAudioLabel": "Âm thanh gốc",
                  "archiveSupersededOriginalAudio": true,
                  "updateDurationOnCutover": false,
                  "requestedVideoRenditions": ["2160p"],
                  "encodingProfile": "efficient-h264-v1"
                }
                """;
        when(useCase.stageReplacement(any())).thenReturn(
                new ReplacementOperationResult(false, sampleDetail(replId, entryId, "PACKAGING"))
        );

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video-replacements", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .principal(new TestingAuthenticationToken("owner", "n/a"))
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            return req;
                        }))
                .andExpect(status().isCreated());

        var captor = org.mockito.ArgumentCaptor.forClass(ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand.class);
        verify(useCase).stageReplacement(captor.capture());
        assertThat(captor.getValue().requestedVideoRenditions()).containsExactly("2160p");
        assertThat(captor.getValue().encodingProfile()).isEqualTo("efficient-h264-v1");
    }

    private static ReplacementDetailView sampleDetail(UUID replId, UUID entryId, String status) {
        return new ReplacementDetailView(
                replId, entryId, "idem-1", null, 1L, status,
                UUID.randomUUID(), 1,
                UUID.randomUUID(), 1, "kiem-lai/ep01-v2.mp4", 1200L,
                UUID.randomUUID(), "zh", "Âm thanh gốc",
                null, null, "NONE", null,
                true, false,
                UUID.randomUUID(), T0, "PENDING", 0, 3,
                null, null,
                T0, T0, null, null, null, null, null,
                1L, List.of("Cảnh báo mẫu")
        );
    }
}
