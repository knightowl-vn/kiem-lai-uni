package com.universe.screen.entry.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.screen.application.dto.ReconcileScreenVideoVisibilityResult;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.usecase.DetachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ReconcileScreenEntryVideoVisibilityUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminScreenEntryVideoController Canonical Tests (detach & reconcile)")
class AdminScreenEntryVideoControllerTest {

    @Mock
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @Mock
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @Mock
    private DetachScreenEntryVideoUseCase detachScreenEntryVideoUseCase;

    @Mock
    private ReconcileScreenEntryVideoVisibilityUseCase reconcileScreenEntryVideoVisibilityUseCase;

    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    private final UUID titleId = UUID.randomUUID();
    private final UUID entryId = UUID.randomUUID();
    private final UUID assetId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-10-13T10:00:00Z");

    @BeforeEach
    void setUp() {
        AdminScreenEntryVideoController controller = new AdminScreenEntryVideoController(
                getScreenTitleDetailUseCase,
                getScreenEntryDetailUseCase,
                detachScreenEntryVideoUseCase,
                reconcileScreenEntryVideoVisibilityUseCase
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        objectMapper = new ObjectMapper();
    }

    private TestingAuthenticationToken authenticatedAdmin() {
        TestingAuthenticationToken token = new TestingAuthenticationToken("admin", "pass", "ROLE_ADMIN");
        token.setAuthenticated(true);
        return token;
    }

    @Test
    @DisplayName("POST /detach: successfully detaches video from entry and returns DETACHED")
    void shouldDetachVideoSuccessfully() throws Exception {
        UUID currentVideoId = UUID.randomUUID();
        stubTitleAndEntry(currentVideoId);

        ScreenEntryDTO detachedEntry = new ScreenEntryDTO(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", "Synopsis",
                null, null, 1200L, ScreenPublicationStatus.DRAFT, null, now, now.plusSeconds(10)
        );
        when(detachScreenEntryVideoUseCase.execute(titleId, entryId, currentVideoId)).thenReturn(detachedEntry);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", currentVideoId.toString())))
                        .principal(authenticatedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DETACHED"))
                .andExpect(jsonPath("$.entryId").value(entryId.toString()));

        verify(detachScreenEntryVideoUseCase).execute(titleId, entryId, currentVideoId);
    }

    @Test
    @DisplayName("POST /detach: rejects when expectedVideoMediaAssetId is missing or empty")
    void shouldRejectDetachWhenExpectedVideoMediaAssetIdMissing() throws Exception {
        stubTitleAndEntry(assetId);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(authenticatedAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("expectedVideoMediaAssetId không được để trống khi thực hiện gỡ bỏ video."));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("POST /detach: rejects malformed expectedVideoMediaAssetId UUID with 400")
    void shouldRejectDetachWhenExpectedVideoMediaAssetIdInvalidUuid() throws Exception {
        stubTitleAndEntry(assetId);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", "not-a-uuid")))
                        .principal(authenticatedAdmin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("POST /detach: maps conflict and not-attached exceptions to HTTP 409")
    void shouldMapDetachConflictsTo409() throws Exception {
        stubTitleAndEntry(assetId);
        when(detachScreenEntryVideoUseCase.execute(titleId, entryId, assetId))
                .thenThrow(new ScreenEntryVideoConflictException(entryId, assetId, UUID.randomUUID()));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", assetId.toString())))
                        .principal(authenticatedAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        doThrow(new ScreenEntryVideoNotAttachedException(entryId))
                .when(detachScreenEntryVideoUseCase).execute(titleId, entryId, assetId);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", assetId.toString())))
                        .principal(authenticatedAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));
    }

    @Test
    @DisplayName("POST /detach: sanitizes unexpected IllegalStateException into HTTP 500 without leaking secrets")
    void shouldNotDiscloseSensitiveMessageOnUnexpectedException() throws Exception {
        when(getScreenTitleDetailUseCase.execute(titleId))
                .thenThrow(new IllegalStateException("CRITICAL_LEAK: jdbc:mysql://root:superSecretPassword@10.0.0.1:3306/db"));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", assetId.toString())))
                        .principal(authenticatedAdmin()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Đã xảy ra lỗi hệ thống không mong muốn."))
                .andExpect(jsonPath("$.message").value(Matchers.not(Matchers.containsString("superSecretPassword"))));
    }

    @Test
    @DisplayName("POST /detach: rejects unauthenticated principal with HTTP 403")
    void shouldRejectUnauthenticatedPrincipalOnDetach() throws Exception {
        stubTitleAndEntry(assetId);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", assetId.toString()))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("ACCESS_DENIED"));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("POST /detach: rejects unsupported content type (415) and GET method (405)")
    void shouldRejectUnsupportedMediaTypeAndWrongMethodOnDetach() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain")
                        .principal(authenticatedAdmin()))
                .andExpect(status().isUnsupportedMediaType());

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    @DisplayName("POST /reconcile: successfully reconciles video visibility")
    void shouldReconcileVideoVisibilitySuccessfully() throws Exception {
        ReconcileScreenVideoVisibilityResult result = new ReconcileScreenVideoVisibilityResult(
                titleId, entryId, assetId, "PRIVATE", "PRIVATE",
                ReconcileScreenVideoVisibilityResult.Outcome.KEPT_PRIVATE, "Local-first video remains PRIVATE"
        );
        when(reconcileScreenEntryVideoVisibilityUseCase.execute(titleId, entryId)).thenReturn(result);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.titleId").value(titleId.toString()))
                .andExpect(jsonPath("$.entryId").value(entryId.toString()))
                .andExpect(jsonPath("$.videoMediaAssetId").value(assetId.toString()))
                .andExpect(jsonPath("$.reconciledVisibility").value("PRIVATE"))
                .andExpect(jsonPath("$.outcome").value("KEPT_PRIVATE"));
    }

    @Test
    @DisplayName("POST /reconcile: returns 404 when entry or title not found")
    void shouldReturn404WhenEntryOrTitleNotFoundOnReconcile() throws Exception {
        when(reconcileScreenEntryVideoVisibilityUseCase.execute(titleId, entryId))
                .thenThrow(new ScreenEntryNotFoundException(entryId));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        doThrow(new ScreenTitleNotFoundException(titleId))
                .when(reconcileScreenEntryVideoVisibilityUseCase).execute(titleId, entryId);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    @DisplayName("POST /reconcile: returns 200 with NO_VIDEO_ATTACHED outcome when no video attached")
    void shouldReturnNoVideoAttachedOutcomeOnReconcile() throws Exception {
        ReconcileScreenVideoVisibilityResult result = new ReconcileScreenVideoVisibilityResult(
                titleId, entryId, null, null, null,
                ReconcileScreenVideoVisibilityResult.Outcome.NO_VIDEO_ATTACHED, "No video attached"
        );
        when(reconcileScreenEntryVideoVisibilityUseCase.execute(titleId, entryId)).thenReturn(result);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("NO_VIDEO_ATTACHED"));
    }

    @Test
    @DisplayName("Retired legacy upload-session, attach, and direct MP4 streaming endpoints are no longer mapped (404)")
    void shouldNotExposeRetiredLegacyEndpoints() throws Exception {
        UUID sessionId = UUID.randomUUID();

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/upload-session", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/attach", titleId, entryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/upload-session/{sessionId}/discard",
                        titleId, entryId, sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/video/content", titleId, entryId)
                        .principal(authenticatedAdmin()))
                .andExpect(status().isNotFound());
    }

    private void stubTitleAndEntry(UUID currentVideoId) {
        ScreenTitleDTO title = new ScreenTitleDTO(
                titleId, "title-slug", "Title", null, null, ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION, null, null, ScreenPublicationStatus.PUBLISHED,
                null, now, now
        );
        ScreenEntryDTO entry = new ScreenEntryDTO(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", "Synopsis",
                currentVideoId, null, 1200L, ScreenPublicationStatus.DRAFT, null, now, now
        );
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(title);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(entry);
    }
}
