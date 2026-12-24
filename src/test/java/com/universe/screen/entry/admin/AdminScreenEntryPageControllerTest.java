package com.universe.screen.entry.admin;

import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenEntryListUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.entry.admin.form.CreateScreenEntryForm;
import com.universe.screen.entry.admin.form.EditScreenEntryForm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ui.ConcurrentModel;
import org.springframework.ui.Model;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminScreenEntryPageController Unit Tests")
class AdminScreenEntryPageControllerTest {

    @Mock
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @Mock
    private GetScreenEntryListUseCase getScreenEntryListUseCase;

    @Mock
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @Mock
    private MediaContract mediaContract;

    private AdminScreenEntryPageController controller;

    private final UUID titleId = UUID.randomUUID();
    private final UUID entryId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-10-06T10:00:00Z");

    private ScreenTitleDTO sampleTitle;
    private ScreenEntryDTO sampleEntry;

    @BeforeEach
    void setUp() {
        controller = new AdminScreenEntryPageController(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase,
                mediaContract
        );

        sampleTitle = new ScreenTitleDTO(
                titleId, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, now, now
        );

        sampleEntry = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", null, null, 1200L, ScreenPublicationStatus.DRAFT,
                null, now, now
        );
    }

    @Test
    @DisplayName("Page: listPage renders entries template with title and entries")
    void shouldRenderListPage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryListUseCase.execute(titleId)).thenReturn(List.of(sampleEntry));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.listPage(titleId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entries");
        assertThat(model.getAttribute("title")).isEqualTo(sampleTitle);
        assertThat(model.getAttribute("entries")).isEqualTo(List.of(sampleEntry));
        assertThat(model.getAttribute("activeMenu")).isEqualTo("screen");
        assertThat(model.getAttribute("activeSubMenu")).isEqualTo("titles");
    }

    @Test
    @DisplayName("Page: listPage redirects to /admin/screen/titles when title not found")
    void shouldRedirectWhenTitleNotFoundOnList() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenThrow(new ScreenTitleNotFoundException(titleId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.listPage(titleId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("Page: createPage renders entry-create template with compatible types")
    void shouldRenderCreatePage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.createPage(titleId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-create");
        assertThat(model.getAttribute("title")).isEqualTo(sampleTitle);
        assertThat(model.getAttribute("form")).isNotNull();
        assertThat(model.getAttribute("types")).isNotNull();
    }

    @Test
    @DisplayName("Page: createPage retains flashed form when already present in model")
    void shouldRetainFlashedFormOnCreatePage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);

        CreateScreenEntryForm flashedForm = new CreateScreenEntryForm("Nhập dở dang", "slug-loi", ScreenEntryType.FEATURE, null, "Tóm tắt dở dang", 1800L);
        Model model = new ConcurrentModel();
        model.addAttribute("form", flashedForm);
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.createPage(titleId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-create");
        assertThat(model.getAttribute("form")).isSameAs(flashedForm);
    }

    @Test
    @DisplayName("Page: createPage redirects to /admin/screen/titles when title not found")
    void shouldRedirectWhenTitleNotFoundOnCreate() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenThrow(new ScreenTitleNotFoundException(titleId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.createPage(titleId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("Page: detailPage renders entry-detail template with entry details")
    void shouldRenderDetailPage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(sampleEntry);

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-detail");
        assertThat(model.getAttribute("title")).isEqualTo(sampleTitle);
        assertThat(model.getAttribute("entry")).isEqualTo(sampleEntry);
        assertThat(model.getAttribute("videoVisibility")).isNull();
        assertThat(model.getAttribute("videoAssetStatus")).isNull();
    }

    @Test
    @DisplayName("Page: detailPage populates videoVisibility and videoAssetStatus when video is attached and found in mediaContract")
    void shouldInspectVideoVisibilityWhenVideoAttached() {
        UUID videoAssetId = UUID.randomUUID();
        ScreenEntryDTO entryWithVideo = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", videoAssetId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );

        MediaAssetDetailDTO detail = new MediaAssetDetailDTO(
                videoAssetId,
                MediaTypeDTO.VIDEO,
                MediaVisibilityDTO.PRIVATE,
                MediaAssetStatusDTO.ACTIVE,
                1,
                now,
                now,
                null
        );

        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(entryWithVideo);
        when(mediaContract.getAssetDetail(videoAssetId)).thenReturn(Optional.of(detail));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-detail");
        assertThat(model.getAttribute("videoVisibility")).isEqualTo("PRIVATE");
        assertThat(model.getAttribute("videoAssetStatus")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("Page: detailPage sets videoVisibility UNAVAILABLE when attached video is not found in mediaContract")
    void shouldSetVideoVisibilityUnavailableWhenMediaAssetNotFound() {
        UUID videoAssetId = UUID.randomUUID();
        ScreenEntryDTO entryWithVideo = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", videoAssetId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );

        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(entryWithVideo);
        when(mediaContract.getAssetDetail(videoAssetId)).thenReturn(Optional.empty());

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-detail");
        assertThat(model.getAttribute("videoVisibility")).isEqualTo("UNAVAILABLE");
        assertThat(model.getAttribute("videoAssetStatus")).isNull();
    }

    @Test
    @DisplayName("Page: detailPage sets videoVisibility UNKNOWN when mediaContract is null")
    void shouldDefaultToUnknownWhenMediaContractIsNull() {
        AdminScreenEntryPageController fallbackController = new AdminScreenEntryPageController(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase
        );

        UUID videoAssetId = UUID.randomUUID();
        ScreenEntryDTO entryWithVideo = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", videoAssetId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );

        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(entryWithVideo);

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = fallbackController.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-detail");
        assertThat(model.getAttribute("videoVisibility")).isEqualTo("UNKNOWN");
        assertThat(model.getAttribute("videoAssetStatus")).isNull();
    }

    @Test
    @DisplayName("Page: detailPage redirects to /admin/screen/titles when title not found")
    void shouldRedirectWhenTitleNotFoundOnDetail() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenThrow(new ScreenTitleNotFoundException(titleId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("Page: detailPage redirects to entries list when entry not found")
    void shouldRedirectWhenEntryNotFoundOnDetail() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenThrow(new ScreenEntryNotFoundException(entryId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.detailPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles/" + titleId + "/entries");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("Page: editPage renders entry-edit template with populated form")
    void shouldRenderEditPage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(sampleEntry);

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.editPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-edit");
        assertThat(model.getAttribute("title")).isEqualTo(sampleTitle);
        assertThat(model.getAttribute("entry")).isEqualTo(sampleEntry);
        assertThat(model.getAttribute("form")).isNotNull();
    }

    @Test
    @DisplayName("Page: editPage retains flashed form when already present in model")
    void shouldRetainFlashedFormOnEditPage() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(sampleEntry);

        EditScreenEntryForm flashedForm = new EditScreenEntryForm("Tiêu đề sửa dở", "slug-sua-loi", ScreenEntryType.FEATURE, null, "Tóm tắt sửa", 2000L, null, null);
        Model model = new ConcurrentModel();
        model.addAttribute("form", flashedForm);
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.editPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-edit");
        assertThat(model.getAttribute("form")).isSameAs(flashedForm);
        assertThat(flashedForm.getVideoMediaAssetId()).isEqualTo(sampleEntry.videoMediaAssetId() != null ? sampleEntry.videoMediaAssetId().toString() : null);
    }

    @Test
    @DisplayName("Page: editPage redirects to /admin/screen/titles when title not found")
    void shouldRedirectWhenTitleNotFoundOnEdit() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenThrow(new ScreenTitleNotFoundException(titleId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.editPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("Page: editPage redirects to entries list when entry not found")
    void shouldRedirectWhenEntryNotFoundOnEdit() {
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenThrow(new ScreenEntryNotFoundException(entryId));

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.editPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("redirect:/admin/screen/titles/" + titleId + "/entries");
        assertThat(redirectAttributes.getFlashAttributes()).containsKey("errorMessage");
    }

    @Test
    @DisplayName("UX02-C2 Page: editPage populates formatted timeline fields and timelineModes")
    void shouldPopulateFormattedEntryTimelineAndModesOnEditPage() {
        ScreenEntryDTO entryWithTimeline = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", null, null, 1200L, ScreenPublicationStatus.DRAFT,
                null, now, now,
                com.universe.screen.domain.ScreenTimelineMode.OVERRIDE, 15L, 105L,
                com.universe.screen.domain.ScreenTimelineMode.DISABLED, null
        );
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(entryWithTimeline);

        Model model = new ConcurrentModel();
        RedirectAttributesModelMap redirectAttributes = new RedirectAttributesModelMap();

        String view = controller.editPage(titleId, entryId, model, null, redirectAttributes);

        assertThat(view).isEqualTo("admin/screen/entry-edit");
        EditScreenEntryForm form = (EditScreenEntryForm) model.getAttribute("form");
        assertThat(form).isNotNull();
        assertThat(form.getIntroMode()).isEqualTo(com.universe.screen.domain.ScreenTimelineMode.OVERRIDE);
        assertThat(form.getIntroStart()).isEqualTo("00:15");
        assertThat(form.getIntroEnd()).isEqualTo("01:45");
        assertThat(form.getOutroMode()).isEqualTo(com.universe.screen.domain.ScreenTimelineMode.DISABLED);
        assertThat(form.getOutroStart()).isNull();
        assertThat(model.getAttribute("timelineModes")).isEqualTo(com.universe.screen.domain.ScreenTimelineMode.values());
    }

    @Test
    @DisplayName("CP04-C1 Page: detailPage computes stagedReplacementEligible only when feature+Local-First enabled, Title & Entry PUBLISHED, and video attached")
    void shouldComputeStagedReplacementEligibilityStrictly() {
        com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract localFirst =
                org.mockito.Mockito.mock(com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.class);
        when(localFirst.isLocalFirstEnabled()).thenReturn(true);

        AdminScreenEntryPageController enabledController = new AdminScreenEntryPageController(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase,
                mediaContract,
                localFirst,
                true
        );

        UUID videoAssetId = UUID.randomUUID();
        ScreenTitleDTO publishedTitle = new ScreenTitleDTO(
                titleId, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, now, now, now
        );
        ScreenEntryDTO publishedEntry = new ScreenEntryDTO(
                entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", videoAssetId, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );
        when(getScreenTitleDetailUseCase.execute(titleId)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(titleId, entryId)).thenReturn(publishedEntry);

        Model model = new ConcurrentModel();
        enabledController.detailPage(titleId, entryId, model, null, new RedirectAttributesModelMap());

        assertThat(model.getAttribute("stagedReplacementEnabled")).isEqualTo(true);
        assertThat(model.getAttribute("stagedReplacementEligible")).isEqualTo(true);

        // Disabled controller keeps stagedReplacementEligible false
        Model disabledModel = new ConcurrentModel();
        controller.detailPage(titleId, entryId, disabledModel, null, new RedirectAttributesModelMap());
        assertThat(disabledModel.getAttribute("stagedReplacementEnabled")).isEqualTo(false);
        assertThat(disabledModel.getAttribute("stagedReplacementEligible")).isEqualTo(false);
        assertThat(disabledModel.getAttribute("incrementalRenditionsEnabled")).isEqualTo(false);
        assertThat(disabledModel.getAttribute("defaultHlsEncodingProfile")).isEqualTo("compat-h264-v1");

        // OPT05: Incremental renditions flag enabled exposes true + configured default profile cleanly
        AdminScreenEntryPageController incEnabledController = new AdminScreenEntryPageController(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase,
                mediaContract,
                localFirst,
                true,
                true,
                "efficient-h264-v1"
        );
        Model incModel = new ConcurrentModel();
        incEnabledController.detailPage(titleId, entryId, incModel, null, new RedirectAttributesModelMap());
        assertThat(incModel.getAttribute("incrementalRenditionsEnabled")).isEqualTo(true);
        assertThat(incModel.getAttribute("defaultHlsEncodingProfile")).isEqualTo("efficient-h264-v1");
    }
}
