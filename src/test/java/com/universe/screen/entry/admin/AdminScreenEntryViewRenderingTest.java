package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.oauth.GoogleOAuthUserService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.domain.UserRole;
import com.universe.identity.infrastructure.persistence.SpringDataUserJpaRepository;
import com.universe.identity.infrastructure.persistence.UserJpaEntity;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenEntryListUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.entry.admin.form.CreateScreenEntryForm;
import com.universe.screen.entry.admin.form.EditScreenEntryForm;
import com.universe.shared.security.AuthenticatedEmailResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminScreenEntryPageController.class)
@Import({SecurityBeanConfig.class, AdminScreenEntryViewRenderingTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-1234567890123456",
        "security.remember-me.secure-cookie=false"
})
class AdminScreenEntryViewRenderingTest {

    private static final String ADMIN_EMAIL = "admin@universe.local";
    private static final UUID TITLE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        public GoogleOAuthSuccessHandler googleOAuthSuccessHandler() {
            return new GoogleOAuthSuccessHandler(Mockito.mock(GoogleOAuthUserService.class));
        }

        @Bean
        public CustomAuthenticationFailureHandler authenticationFailureHandler() {
            return new CustomAuthenticationFailureHandler(new SafeReturnToValidator());
        }

        @Bean
        public AccountStatusFilter accountStatusFilter(SpringDataUserJpaRepository userRepository) {
            return new AccountStatusFilter(
                    com.universe.identity.infrastructure.security.AccountStatusFilterTestSupport
                            .queryPort(userRepository)
            );
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private SpringDataUserJpaRepository springDataUserJpaRepository;

    @MockBean
    private UserIdentityContract userIdentityContract;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @MockBean
    private GetScreenEntryListUseCase getScreenEntryListUseCase;

    @MockBean
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @MockBean
    private MediaContract mediaContract;

    @MockBean
    private com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract mediaHlsLocalFirstContract;

    private ScreenTitleDTO sampleTitle;
    private ScreenEntryDTO sampleEntry;

    @BeforeEach
    void setUp() {
        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail(ADMIN_EMAIL);
        adminEntity.setDisplayName("Admin User");
        adminEntity.setPublicHandle("admin_user");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);

        when(springDataUserJpaRepository.findByEmail(ADMIN_EMAIL)).thenReturn(Optional.of(adminEntity));

        sampleTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis phim...",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, Instant.now(), Instant.now()
        );

        sampleEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1...", UUID.randomUUID(), UUID.randomUUID(), 1200L, ScreenPublicationStatus.DRAFT,
                null, Instant.now(), Instant.now()
        );
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entries list page renders table with badges, links, and sidebar active")
    void shouldRenderEntriesListPage() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryListUseCase.execute(TITLE_ID)).thenReturn(List.of(sampleEntry));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries", TITLE_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Danh sách Screen Entry")))
                .andExpect(content().string(containsString("Kiếm Lai")))
                .andExpect(content().string(containsString("Tập 1: Xuất Thế")))
                .andExpect(content().string(containsString("tap-1")))
                .andExpect(content().string(containsString("EPISODE")))
                .andExpect(content().string(containsString("#1")))
                .andExpect(content().string(containsString("1200s")))
                .andExpect(content().string(containsString("DRAFT")))
                .andExpect(content().string(containsString("+ Thêm Screen Entry")))
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entries list page renders empty state when list is empty")
    void shouldRenderEmptyStateOnEntriesList() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryListUseCase.execute(TITLE_ID)).thenReturn(Collections.emptyList());

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries", TITLE_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Chưa có Screen Entry nào")))
                .andExpect(content().string(containsString("Tạo Screen Entry mới")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-create page renders form with compatible types and sidebar active")
    void shouldRenderEntryCreatePage() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/new", TITLE_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Tạo Screen Entry cho")))
                .andExpect(content().string(containsString("Kiếm Lai")))
                .andExpect(content().string(containsString("Tiêu đề entry")))
                .andExpect(content().string(containsString("Slug URL")))
                .andExpect(content().string(containsString("Loại entry (Type)")))
                .andExpect(content().string(containsString("Thứ tự / Số tập (Number)")))
                .andExpect(content().string(containsString("Thời lượng (giây)")))
                .andExpect(content().string(containsString("Tạo Screen Entry")))
                .andExpect(content().string(containsString("id=\"numberRequiredMark\"")))
                .andExpect(content().string(containsString("id=\"numberHint\"")))
                .andExpect(content().string(containsString("syncNumberField")))
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-create page preserves flashed form input on validation retry")
    void shouldRenderEntryCreatePageWithPreservedForm() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);

        CreateScreenEntryForm flashedForm = new CreateScreenEntryForm(
                "Tập 1: Thu nghiem do dang",
                "tap-1-dang-do",
                ScreenEntryType.EPISODE,
                1,
                "Tom tat nhap do dang can giu lai",
                1500L
        );

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/new", TITLE_ID)
                        .flashAttr("form", flashedForm))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"Tập 1: Thu nghiem do dang\"")))
                .andExpect(content().string(containsString("value=\"tap-1-dang-do\"")))
                .andExpect(content().string(containsString("Tom tat nhap do dang can giu lai")))
                .andExpect(content().string(containsString("value=\"1500\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail page renders details, publication status, and action buttons")
    void shouldRenderEntryDetailPage() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("CHI TIẾT TẬP PHIM")))
                .andExpect(content().string(containsString("Tập 1: Xuất Thế")))
                .andExpect(content().string(containsString("tap-1")))
                .andExpect(content().string(containsString("data-entry-type=\"EPISODE\"")))
                .andExpect(content().string(containsString("Tập phim")))
                .andExpect(content().string(containsString("20 phút")))
                .andExpect(content().string(containsString("Vòng đời xuất bản")))
                .andExpect(content().string(containsString("Bản nháp")))
                .andExpect(content().string(containsString("Xuất bản")))
                .andExpect(content().string(containsString("Lưu trữ")))
                .andExpect(content().string(containsString("Chỉnh sửa")))
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail page renders legacy video recovery panel (inspect/discard-only) without retired uploader script")
    void shouldRenderEntryDetailPageWithVideoRecoveryPanel() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"videoRecoveryPanel\"")))
                .andExpect(content().string(containsString("Phiên tải lên MP4 cũ — Kiểm tra &amp; Hủy an toàn (Legacy)")))
                .andExpect(content().string(containsString("id=\"refreshRecoveryBtn\"")))
                .andExpect(content().string(containsString("id=\"recoveryAlertBox\"")))
                .andExpect(content().string(containsString("id=\"recoveryLoadingSpinner\"")))
                .andExpect(content().string(containsString("id=\"recoveryEmptyMessage\"")))
                .andExpect(content().string(containsString("id=\"recoverySessionList\"")))
                .andExpect(content().string(containsString("allowLegacyAttach: false")))
                .andExpect(content().string(not(containsString("/js/screen/screen-video-uploader.js"))))
                .andExpect(content().string(containsString("/js/screen/screen-video-recovery.js")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail page does not expose video detach form or legacy MP4 upload when entry is PUBLISHED (C5)")
    void shouldNotRenderVideoDetachFormWhenEntryIsPublished() throws Exception {
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1...", UUID.randomUUID(), UUID.randomUUID(), 1200L, ScreenPublicationStatus.PUBLISHED,
                null, Instant.now(), Instant.now()
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Tập phim đang ở trạng thái PUBLISHED")))
                .andExpect(content().string(containsString("id=\"adminAttachedVideoPlayer\"")))
                .andExpect(content().string(not(containsString("id=\"uploadVideoView\""))))
                .andExpect(content().string(not(containsString("id=\"toggleReplaceBtn\""))))
                .andExpect(content().string(not(containsString("/video/detach"))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-edit page renders edit form and read-only media references")
    void shouldRenderEntryEditPage() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/edit", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Chỉnh sửa Screen Entry")))
                .andExpect(content().string(containsString("Tập 1: Xuất Thế")))
                .andExpect(content().string(containsString("tap-1")))
                .andExpect(content().string(containsString("Tài nguyên Media (Read-only)")))
                .andExpect(content().string(containsString("Video Media Asset ID:")))
                .andExpect(content().string(containsString("Thumbnail Media Asset ID:")))
                .andExpect(content().string(containsString("Cập nhật Screen Entry")))
                .andExpect(content().string(containsString("id=\"numberRequiredMark\"")))
                .andExpect(content().string(containsString("id=\"numberHint\"")))
                .andExpect(content().string(containsString("syncNumberField")))
                .andExpect(content().string(containsString("href=\"/admin/screen/titles\" class=\"sidebar-link  active\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-edit page preserves flashed form input and retains read-only media references")
    void shouldRenderEntryEditPageWithPreservedForm() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        EditScreenEntryForm flashedForm = new EditScreenEntryForm(
                "Tập 1 Sửa Lỗi",
                "tap-1-sua-loi",
                ScreenEntryType.EPISODE,
                2,
                "Noi dung sua doi do dang",
                1800L,
                null,
                null
        );

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/edit", TITLE_ID, ENTRY_ID)
                        .flashAttr("form", flashedForm))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"Tập 1 Sửa Lỗi\"")))
                .andExpect(content().string(containsString("value=\"tap-1-sua-loi\"")))
                .andExpect(content().string(containsString("Noi dung sua doi do dang")))
                .andExpect(content().string(containsString("value=\"1800\"")))
                .andExpect(content().string(containsString(sampleEntry.videoMediaAssetId().toString())))
                .andExpect(content().string(containsString(sampleEntry.thumbnailMediaAssetId().toString())));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-create page displays field-level validation errors from flashed BindingResult")
    void shouldRenderEntryCreatePageWithFieldErrors() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);

        CreateScreenEntryForm form = new CreateScreenEntryForm();
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(form, "form");
        bindingResult.addError(new FieldError("form", "title", "", false, null, null, "Tiêu đề không được để trống."));
        bindingResult.addError(new FieldError("form", "number", "abc", false, null, null, "Số tập/thứ tự không hợp lệ."));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/new", TITLE_ID)
                        .flashAttr("form", form)
                        .flashAttr(BindingResult.MODEL_KEY_PREFIX + "form", bindingResult))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Tiêu đề không được để trống.")))
                .andExpect(content().string(containsString("Số tập/thứ tự không hợp lệ.")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-edit page displays field-level validation errors from flashed BindingResult")
    void shouldRenderEntryEditPageWithFieldErrors() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        EditScreenEntryForm form = new EditScreenEntryForm();
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(form, "form");
        bindingResult.addError(new FieldError("form", "number", "-5", false, null, null, "Số tập/thứ tự không hợp lệ."));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/edit", TITLE_ID, ENTRY_ID)
                        .flashAttr("form", form)
                        .flashAttr(BindingResult.MODEL_KEY_PREFIX + "form", bindingResult))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Số tập/thứ tự không hợp lệ.")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-create page preserves initial number value and uses safe JS init")
    void shouldRenderEntryCreatePageWithInitialNumberAndSafeScriptInit() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);

        CreateScreenEntryForm form = new CreateScreenEntryForm("Tập 5", "tap-5", ScreenEntryType.EPISODE, 5, null, null);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/new", TITLE_ID)
                        .flashAttr("form", form))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"5\"")))
                .andExpect(content().string(containsString("syncNumberField(false)")))
                .andExpect(content().string(containsString("syncNumberField(true)")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail renders reconciliation button when Title & Entry are PUBLISHED and video is PRIVATE")
    void shouldRenderReconcileButtonWhenTitleAndEntryPublishedAndVideoPrivate() throws Exception {
        UUID videoId = UUID.randomUUID();
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, Instant.now(), Instant.now(), Instant.now()
        );
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt...", videoId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );

        MediaAssetDetailDTO mediaDetail = new MediaAssetDetailDTO(
                videoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE,
                1, Instant.now(), Instant.now(), null
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntry);
        when(mediaContract.getAssetDetail(videoId)).thenReturn(Optional.of(mediaDetail));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"videoVisibilityPanel\"")))
                .andExpect(content().string(containsString("PRIVATE")))
                .andExpect(content().string(containsString("id=\"reconcileVisibilityBtn\"")))
                .andExpect(content().string(containsString("Đồng bộ công khai video")))
                .andExpect(content().string(containsString("Tựa phim và Tập phim đã PUBLISHED nhưng video hiện đang ở chế độ PRIVATE")))
                .andExpect(content().string(containsString("id=\"publicWatchLink\"")))
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai/watch/tap-1\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail renders PUBLIC status and Watch link without reconcile button when already PUBLIC")
    void shouldRenderPublicStatusAndWatchLinkWhenVideoAlreadyPublic() throws Exception {
        UUID videoId = UUID.randomUUID();
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, Instant.now(), Instant.now(), Instant.now()
        );
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt...", videoId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );

        MediaAssetDetailDTO mediaDetail = new MediaAssetDetailDTO(
                videoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE,
                1, Instant.now(), Instant.now(), null
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntry);
        when(mediaContract.getAssetDetail(videoId)).thenReturn(Optional.of(mediaDetail));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"videoVisibilityPanel\"")))
                .andExpect(content().string(containsString("PUBLIC")))
                .andExpect(content().string(containsString("Video đã được công khai trên hệ thống Media")))
                .andExpect(content().string(not(containsString("id=\"reconcileVisibilityBtn\""))))
                .andExpect(content().string(containsString("id=\"publicWatchLink\"")))
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai/watch/tap-1\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail does not render reconcile button when entry is DRAFT even if video is PRIVATE")
    void shouldNotRenderReconcileButtonWhenEntryIsDraft() throws Exception {
        UUID videoId = UUID.randomUUID();
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, Instant.now(), Instant.now(), Instant.now()
        );
        ScreenEntryDTO draftEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt...", videoId, null, 1200L, ScreenPublicationStatus.DRAFT,
                null, Instant.now(), Instant.now()
        );

        MediaAssetDetailDTO mediaDetail = new MediaAssetDetailDTO(
                videoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE,
                1, Instant.now(), Instant.now(), null
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(draftEntry);
        when(mediaContract.getAssetDetail(videoId)).thenReturn(Optional.of(mediaDetail));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("PRIVATE")))
                .andExpect(content().string(not(containsString("id=\"reconcileVisibilityBtn\""))))
                .andExpect(content().string(containsString("Video đang ở chế độ PRIVATE. Quyền phát sóng công khai sẽ tự động kích hoạt")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail does not render reconcile button when Title is DRAFT even if entry is PUBLISHED")
    void shouldNotRenderReconcileButtonWhenTitleIsDraft() throws Exception {
        UUID videoId = UUID.randomUUID();
        ScreenTitleDTO draftTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, Instant.now(), Instant.now()
        );
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt...", videoId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );

        MediaAssetDetailDTO mediaDetail = new MediaAssetDetailDTO(
                videoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE,
                1, Instant.now(), Instant.now(), null
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(draftTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntry);
        when(mediaContract.getAssetDetail(videoId)).thenReturn(Optional.of(mediaDetail));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("PRIVATE")))
                .andExpect(content().string(not(containsString("id=\"reconcileVisibilityBtn\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail does not render visibility panel when no video attached")
    void shouldNotRenderVisibilityPanelWhenNoVideoAttached() throws Exception {
        ScreenEntryDTO noVideoEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt...", null, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(noVideoEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("id=\"videoVisibilityPanel\""))))
                .andExpect(content().string(not(containsString("id=\"reconcileVisibilityBtn\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("UX02-C2 Rendering: GET entry-edit and entry-detail render Intro/Outro timeline modes, inherited preview, override inputs, and disabled labels")
    void shouldRenderTimelineSectionInEntryEditAndDetailPages() throws Exception {
        ScreenTitleDTO titleWithDefaults = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis phim...",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, Instant.now(), Instant.now(),
                24, null, 2024, "Trung Quốc", null, null, null,
                0L, 105L, 1210L
        );
        ScreenEntryDTO entryWithTimeline = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1...", UUID.randomUUID(), UUID.randomUUID(), 1500L, ScreenPublicationStatus.DRAFT,
                null, Instant.now(), Instant.now(),
                com.universe.screen.domain.ScreenTimelineMode.OVERRIDE, 15L, 110L,
                com.universe.screen.domain.ScreenTimelineMode.DISABLED, null
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(titleWithDefaults);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(entryWithTimeline);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/edit", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"entryTimelineSection\"")))
                .andExpect(content().string(containsString("name=\"updateTimeline\" value=\"true\"")))
                .andExpect(content().string(containsString("Mốc thời gian Intro / Outro")))
                .andExpect(content().string(containsString("Kế thừa từ phần phim")))
                .andExpect(content().string(containsString("Tùy chỉnh cho tập này")))
                .andExpect(content().string(containsString("Không có Intro")))
                .andExpect(content().string(containsString("Không có Outro")))
                .andExpect(content().string(containsString("00:00 – 01:45")))
                .andExpect(content().string(containsString("20:10")))
                .andExpect(content().string(containsString("value=\"00:15\"")))
                .andExpect(content().string(containsString("value=\"01:50\"")))
                .andExpect(content().string(containsString("syncIntroModeFields")))
                .andExpect(content().string(containsString("syncOutroModeFields")));

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Mốc Intro")))
                .andExpect(content().string(containsString("Tùy chỉnh cho tập này")))
                .andExpect(content().string(containsString("00:15 – 01:50")))
                .andExpect(content().string(containsString("Mốc Outro")))
                .andExpect(content().string(containsString("Không có Outro")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("Rendering: GET entry-detail organizes editor into 4 accessible tabs and hides Advanced tools and UUIDs from primary views")
    void shouldRenderSimplifiedPrimaryMediaWorkflowWithCollapsedSecondarySections() throws Exception {
        ScreenEntryDTO noVideoDraft = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1...", null, null, 1200L, ScreenPublicationStatus.DRAFT,
                null, Instant.now(), Instant.now()
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(noVideoDraft);

        String html = mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("role=\"tablist\"")))
                .andExpect(content().string(containsString("id=\"tabBtnInfo\"")))
                .andExpect(content().string(containsString("id=\"tabBtnVideo\"")))
                .andExpect(content().string(containsString("id=\"tabBtnTracks\"")))
                .andExpect(content().string(containsString("id=\"tabBtnAdvanced\"")))
                .andExpect(content().string(containsString("id=\"tabPanelInfo\"")))
                .andExpect(content().string(containsString("id=\"tabPanelVideo\"")))
                .andExpect(content().string(containsString("id=\"tabPanelTracks\"")))
                .andExpect(content().string(containsString("id=\"tabPanelAdvanced\"")))
                .andExpect(content().string(containsString("Video phát sóng")))
                .andExpect(content().string(containsString("id=\"simpleProcessingBadge\"")))
                .andExpect(content().string(containsString("Chưa có video")))
                .andExpect(content().string(not(containsString("id=\"toggleReplaceBtn\""))))
                .andExpect(content().string(not(containsString("id=\"uploadVideoView\""))))
                .andExpect(content().string(containsString("id=\"openManualAudioBtn\"")))
                .andExpect(content().string(containsString("id=\"openSubtitleUploadBtn\"")))
                .andExpect(content().string(containsString("Thêm phụ đề")))
                .andExpect(content().string(containsString("id=\"subtitleUploadDrawer\"")))
                .andExpect(content().string(containsString("id=\"hybridSubtitleUploadForm\"")))
                .andExpect(content().string(containsString("id=\"simpleLocalFirstDisabledNotice\"")))
                .andExpect(content().string(containsString("Hybrid HLS (Local-First)")))
                .andExpect(content().string(containsString("/js/screen/screen-admin-entry-tabs.js")))
                .andExpect(content().string(containsString("/css/screen/screen-admin-entry.css")))
                .andReturn().getResponse().getContentAsString();

        // Resource-oriented placement proof:
        // Video tab owns legacy videoRecoveryPanel, localFirstIngestCard, and hybridOverallBadge (zero direct MP4 upload UI)
        int videoStart = html.indexOf("id=\"tabPanelVideo\"");
        int tracksStart = html.indexOf("id=\"tabPanelTracks\"");
        int advStart = html.indexOf("id=\"tabPanelAdvanced\"");
        String videoTabHtml = html.substring(videoStart, tracksStart);
        String tracksTabHtml = html.substring(tracksStart, advStart);
        String advTabHtml = html.substring(advStart);

        org.assertj.core.api.Assertions.assertThat(videoTabHtml)
                .doesNotContain("id=\"toggleReplaceBtn\"")
                .doesNotContain("id=\"uploadVideoView\"")
                .contains("id=\"videoRecoveryPanel\"")
                .contains("id=\"videoAdvancedOptionsGroup\"")
                .contains("id=\"localFirstIngestCard\"")
                .contains("id=\"hybridOverallBadge\"");

        // Audio & Subtitles tab owns manual Multi-Audio form + consistent ORIGINAL placeholder + subtitles
        org.assertj.core.api.Assertions.assertThat(tracksTabHtml)
                .contains("id=\"audioAdvancedOptionsGroup\"")
                .contains("id=\"hybridAudioAttachForm\"")
                .contains("placeholder=\"Tập 01 - Âm thanh gốc\"")
                .contains("id=\"hybridSubtitleUploadForm\"");

        // Advanced tab contains ONLY shared diagnostics (never video upload, recovery, or manual audio forms)
        org.assertj.core.api.Assertions.assertThat(advTabHtml)
                .contains("Entry ID")
                .doesNotContain("id=\"uploadVideoView\"")
                .doesNotContain("id=\"videoRecoveryPanel\"")
                .doesNotContain("id=\"hybridAudioAttachForm\"")
                .doesNotContain("id=\"localFirstIngestCard\"");

        // When Local-First is enabled on a DRAFT entry, primary Video action & Thêm lồng tiếng render
        when(mediaHlsLocalFirstContract.isLocalFirstEnabled()).thenReturn(true);
        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"openSimpleVideoPickerBtn\"")))
                .andExpect(content().string(containsString("Chọn video")))
                .andExpect(content().string(containsString("id=\"openSimpleDubPickerBtn\"")))
                .andExpect(content().string(containsString("Thêm lồng tiếng")));

        // Raw UUIDs live in Nâng cao tab, NOT in Thông tin or Video tabs
        int infoStart = html.indexOf("id=\"tabPanelInfo\"");
        String primaryTabsHtml = html.substring(infoStart, tracksStart);
        org.assertj.core.api.Assertions.assertThat(primaryTabsHtml)
                .doesNotContain("Entry ID")
                .doesNotContain("Video Media Asset ID")
                .doesNotContain("Thumbnail Media Asset ID");
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("AUD-07 Rendering: PUBLISHED entry replacement notice never instructs operators to Archive or mentions V106")
    void shouldRenderTruthfulPublishedReplacementNoticeWithoutArchiveGuidance() throws Exception {
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis phim...",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, Instant.now(), Instant.now(), Instant.now()
        );
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1...", UUID.randomUUID(), null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntry);
        when(mediaHlsLocalFirstContract.isLocalFirstEnabled()).thenReturn(true);

        String html = mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"simplePublishedReplacementNotice\"")))
                .andExpect(content().string(containsString("chưa hỗ trợ thay thế trực tiếp video Local-First")))
                .andExpect(content().string(not(containsString("V106"))))
                .andReturn()
                .getResponse()
                .getContentAsString();
        int noticeStart = html.indexOf("id=\"simplePublishedReplacementNotice\"");
        int noticeEnd = html.indexOf("</div>", noticeStart);
        String noticeHtml = html.substring(noticeStart, noticeEnd);
        org.assertj.core.api.Assertions.assertThat(noticeHtml)
                .doesNotContain("Archive")
                .doesNotContain("Lưu trữ")
                .doesNotContain("V106");
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("AUD-20 Rendering: PUBLISHED entry (even with null video) hides Simple & Advanced Local-First forms; ARCHIVED shows read-only notice; dub formats match backend (.opus, no .webm)")
    void shouldGuardLocalFirstFormsOnPublishedAndArchivedAndMatchSupportedAudioFormats() throws Exception {
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, Instant.now(), Instant.now(), Instant.now()
        );
        ScreenEntryDTO publishedNoVideo = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, null, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                Instant.now(), Instant.now(), Instant.now()
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedNoVideo);
        when(mediaHlsLocalFirstContract.isLocalFirstEnabled()).thenReturn(true);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"simplePublishedReplacementNotice\"")))
                .andExpect(content().string(containsString("id=\"advancedLocalFirstPublishedNotice\"")))
                .andExpect(content().string(not(containsString("id=\"simpleVideoIngestForm\""))))
                .andExpect(content().string(not(containsString("id=\"localFirstVideoForm\""))))
                .andExpect(content().string(containsString("(.m4a, .mp3, .aac, .wav, .ogg, .opus, .flac)")))
                .andExpect(content().string(not(containsString(".flac, .webm)"))));

        // ARCHIVED entry renders read-only notices and hides mutation pickers/forms
        ScreenEntryDTO archivedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, null, null, 1200L, ScreenPublicationStatus.ARCHIVED,
                Instant.now(), Instant.now(), Instant.now()
        );
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(archivedEntry);
        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"simpleArchivedReadOnlyNotice\"")))
                .andExpect(content().string(containsString("id=\"advancedLocalFirstArchivedNotice\"")))
                .andExpect(content().string(not(containsString("id=\"openSimpleVideoPickerBtn\""))))
                .andExpect(content().string(not(containsString("id=\"simpleVideoIngestForm\""))))
                .andExpect(content().string(not(containsString("id=\"localFirstVideoForm\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("AUD-28 Rendering: entry-create slug input is optional (auto-generated when blank) and entry-detail exposes inline manual refresh & publish readiness hooks")
    void shouldRenderOptionalSlugOnEntryCreateAndCp03HooksOnEntryDetail() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        String createHtml = mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/new", TITLE_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("tùy chọn — tự động sinh nếu để trống")))
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(createHtml)
                .doesNotContain("id=\"slug\" name=\"slug\" value=\"\" required");

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"entryPublishBtn\"")))
                .andExpect(content().string(containsString("id=\"entryPublishReadinessHint\"")))
                .andExpect(content().string(containsString("id=\"entryDurationValue\"")))
                .andExpect(content().string(containsString("id=\"simpleManualRefreshBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtLineAlign\"")))
                .andExpect(content().string(containsString("aria-expanded=\"false\"")))
                .andExpect(content().string(containsString("data-title-status=\"DRAFT\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H4 Rendering: entry-detail renders Subtitle Studio cue editing, timing, overlap, long-document navigation, and undo/redo controls")
    void shouldRenderSubtitleStudioH4EditingAndHistoryControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/js/screen/screen-webvtt-editing-core.js")))
                .andExpect(content().string(containsString("id=\"vttFmtUndoBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtRedoBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtAddCueBeforeBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtAddCueAfterBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtAddCueAtPlayheadBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDeleteCueBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtCueNavBar\"")))
                .andExpect(content().string(containsString("id=\"vttFmtCueJumpInput\"")))
                .andExpect(content().string(containsString("id=\"vttFmtCueStartInput\"")))
                .andExpect(content().string(containsString("id=\"vttFmtCueEndInput\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSetStartFromPlayheadBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSetEndFromPlayheadBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtApplyTimingBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtApplyCueTextBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtOverlapSummaryBadge\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSelectedCueOverlapWarn\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H5 Rendering: entry-detail renders account/entry scoping attributes, draft-store script, local recovery/conflict controls, and JSON backup actions")
    void shouldRenderSubtitleStudioH5DraftRecoveryAndBackupControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-title-id=\"" + TITLE_ID + "\"")))
                .andExpect(content().string(containsString("data-entry-id=\"" + ENTRY_ID + "\"")))
                .andExpect(content().string(containsString("data-account-id=\"")))
                .andExpect(content().string(containsString("/js/screen/screen-webvtt-draft-store.js")))
                .andExpect(content().string(containsString("id=\"hybridLocalDraftBanner\"")))
                .andExpect(content().string(containsString("id=\"openRecoverableLocalDraftBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftStatus\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftRecoveryBox\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftRestoreBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftDiscardBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftForkBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftTakeoverBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtDraftBackupStoredBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtBackupExportBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtBackupImportBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtBackupImportInput\"")))
                .andExpect(content().string(containsString("Khôi phục bản nháp")))
                .andExpect(content().string(containsString("Xóa bản nháp")))
                .andExpect(content().string(containsString("Xuất bản sao lưu")))
                .andExpect(content().string(containsString("Nhập bản sao lưu")))
                .andExpect(content().string(containsString("không tự đồng bộ sang thiết bị khác")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H6 Rendering: entry-detail renders preset-store script, multi-selection, batch formatting, follow-playback, and reusable user presets controls")
    void shouldRenderSubtitleStudioH6ProductivityControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/js/screen/screen-webvtt-preset-store.js")))
                .andExpect(content().string(containsString("id=\"vttFmtFollowPlaybackToggle\"")))
                .andExpect(content().string(containsString("id=\"vttFmtResumeFollowBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSelectionCountBadge\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSelectAllCuesBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtClearSelectionBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtScopeBatch\"")))
                .andExpect(content().string(containsString("id=\"vttFmtBatchSummaryBar\"")))
                .andExpect(content().string(containsString("id=\"vttFmtBatchResetFormattingBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtUserPresetsGroup\"")))
                .andExpect(content().string(containsString("id=\"vttFmtUserPresetNameInput\"")))
                .andExpect(content().string(containsString("id=\"vttFmtUserPresetCaptureSource\"")))
                .andExpect(content().string(containsString("id=\"vttFmtSaveNewPresetBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPresetExportBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPresetImportBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPresetImportInput\"")))
                .andExpect(content().string(containsString("Tự động cuộn theo video")))
                .andExpect(content().string(containsString("Tiếp tục theo video")))
                .andExpect(content().string(containsString("Mẫu định dạng của tôi")))
                .andExpect(content().string(containsString("Xuất bộ mẫu")))
                .andExpect(content().string(containsString("Nhập bộ mẫu")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H7A Rendering: entry-detail renders visual positioning overlay, full-frame 0-100% numeric controls, positionAlign, and 9 quick anchors")
    void shouldRenderSubtitleStudioH7AVisualPositioningControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"vttFmtPositionOverlay\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPosFrame\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPosGuides\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPosPeerLayer\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPosHandle\"")))
                .andExpect(content().string(containsString("id=\"vttFmtVisualPosToggle\"")))
                .andExpect(content().string(containsString("id=\"vttFmtVisualPosBar\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPosSnapToggle\"")))
                .andExpect(content().string(containsString("id=\"vttFmtVisualPosSeekCueBtn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPositionNum\"")))
                .andExpect(content().string(containsString("id=\"vttFmtPositionAlign\"")))
                .andExpect(content().string(containsString("id=\"vttFmtLineNum\"")))
                .andExpect(content().string(containsString("id=\"vttFmtWidthNum\"")))
                .andExpect(content().string(containsString("id=\"vttFmtQuickAnchors\"")))
                .andExpect(content().string(containsString("data-quick-anchor=\"top-left\"")))
                .andExpect(content().string(containsString("data-quick-anchor=\"middle-left\"")))
                .andExpect(content().string(containsString("data-quick-anchor=\"bottom-right\"")))
                .andExpect(content().string(containsString("Kéo thả vị trí phụ đề")))
                .andExpect(content().string(containsString("Neo chiều ngang")))
                .andExpect(content().string(containsString("line-left")))
                .andExpect(content().string(containsString("line-right")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H7B Rendering: entry-detail loads self-hosted subtitle font CSS and renders font preview, line spacing, and Author Style Lock controls")
    void shouldRenderSubtitleStudioH7BTypographyAndAuthorLockControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/css/screen/screen-subtitle-fonts.css")))
                .andExpect(content().string(containsString("id=\"vttFmtFontPreview\"")))
                .andExpect(content().string(containsString("id=\"vttFmtFontPreviewText\"")))
                .andExpect(content().string(containsString("id=\"vttFmtLineHeight\"")))
                .andExpect(content().string(containsString("id=\"vttFmtLineHeightValue\"")))
                .andExpect(content().string(containsString("id=\"vttFmtLineHeightResetBtn\"")))
                .andExpect(content().string(containsString("Giãn cách dòng:")))
                .andExpect(content().string(containsString("id=\"vttFmtAuthorLock\"")))
                .andExpect(content().string(containsString("id=\"vttFmtAuthorLockMixedTag\"")))
                .andExpect(content().string(containsString("Cố định định dạng do Admin thiết lập")))
                .andExpect(content().string(containsString("Giữ nguyên phong cách chữ đã biên tập, không cho tùy chỉnh phụ đề của người xem ghi đè.")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H7C0A Rendering: entry-detail loads shared subtitle layer renderer assets and mounts independent layer stage + overlap cycling button")
    void shouldRenderSubtitleStudioH7C0AIndependentLayerStageAndControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/css/screen/screen-subtitle-layers.css")))
                .andExpect(content().string(containsString("/js/screen/screen-subtitle-layer-renderer.js")))
                .andExpect(content().string(containsString("id=\"vttFmtSubtitleLayerStage\"")))
                .andExpect(content().string(containsString("id=\"vttFmtVisualPosCycleLayerBtn\"")))
                .andExpect(content().string(containsString("Chuyển lớp chồng")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-H7C1 Rendering: entry-detail renders Hiệu ứng phụ đề controls with four Vietnamese fade modes and duration inputs")
    void shouldRenderSubtitleStudioH7C1EffectsControls() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"vttFmtEffectsGroup\"")))
                .andExpect(content().string(containsString("Hiệu ứng phụ đề")))
                .andExpect(content().string(containsString("id=\"vttFmtEffectMode\"")))
                .andExpect(content().string(containsString("Không hiệu ứng")))
                .andExpect(content().string(containsString("Hiện dần")))
                .andExpect(content().string(containsString("Mờ dần")))
                .andExpect(content().string(containsString("Hiện dần và mờ dần")))
                .andExpect(content().string(containsString("id=\"vttFmtFadeIn\"")))
                .andExpect(content().string(containsString("id=\"vttFmtFadeInNum\"")))
                .andExpect(content().string(containsString("id=\"vttFmtFadeOut\"")))
                .andExpect(content().string(containsString("id=\"vttFmtFadeOutNum\"")))
                .andExpect(content().string(containsString("id=\"vttFmtEffectResetBtn\"")));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("MS08-K2 Rendering: entry-detail renders lazy Nhân vật tab and character API contract for EPISODE, FEATURE, SPECIAL, and TRAILER")
    void shouldRenderLazyCharactersTabForAllEligibleEntryTypes() throws Exception {
        for (ScreenEntryType entryType : List.of(
                ScreenEntryType.EPISODE,
                ScreenEntryType.FEATURE,
                ScreenEntryType.SPECIAL,
                ScreenEntryType.TRAILER
        )) {
            Integer number = entryType == ScreenEntryType.EPISODE ? 1 : null;
            ScreenEntryDTO typedEntry = new ScreenEntryDTO(
                    ENTRY_ID, TITLE_ID, "slug-" + entryType.name().toLowerCase(), entryType, number,
                    "Mục " + entryType.name(), "Tóm tắt", null, null, 600L,
                    ScreenPublicationStatus.DRAFT, null, Instant.now(), Instant.now()
            );
            when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
            when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(typedEntry);

            mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("id=\"tabBtnCharacters\"")))
                    .andExpect(content().string(containsString("data-tab-key=\"characters\"")))
                    .andExpect(content().string(containsString("id=\"tabPanelCharacters\"")))
                    .andExpect(content().string(containsString("Nhân vật xuất hiện")))
                    .andExpect(content().string(containsString("data-characters-api=\"/admin/screen/titles/" + TITLE_ID + "/entries/" + ENTRY_ID + "/characters\"")))
                    .andExpect(content().string(containsString("/js/screen/screen-admin-characters.js")))
                    .andExpect(content().string(containsString("id=\"characterSearchInput\"")))
                    .andExpect(content().string(containsString("id=\"charactersSaveBtn\"")))
                    .andExpect(content().string(containsString("id=\"charactersConflictBox\"")));
        }
    }
}
