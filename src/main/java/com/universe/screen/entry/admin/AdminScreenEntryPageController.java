package com.universe.screen.entry.admin;

import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalFirstAssetInfoDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenMediaOperationsPort;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.EpisodeMediaReadinessView;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenEntryListUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ScreenEntryMediaDisplayNamePolicy;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTimelineMode;
import com.universe.screen.entry.admin.form.CreateScreenEntryForm;
import com.universe.screen.entry.admin.form.EditScreenEntryForm;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Controller
@RequestMapping("/admin/screen/titles/{titleId}/entries")
public class AdminScreenEntryPageController {

    private static final Logger log = LoggerFactory.getLogger(AdminScreenEntryPageController.class);

    private static final String ACTIVE_MENU = "screen";
    private static final String ACTIVE_SUB_MENU = "titles";

    private final GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;
    private final GetScreenEntryListUseCase getScreenEntryListUseCase;
    private final GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;
    private final MediaContract mediaContract;
    private final MediaHlsLocalFirstContract mediaHlsLocalFirstContract;
    private final ScreenMediaOperationsPort mediaOperationsPort;
    private final boolean stagedReplacementEnabled;
    private final boolean incrementalRenditionsEnabled;
    private final String defaultHlsEncodingProfile;

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase
    ) {
        this(getScreenTitleDetailUseCase, getScreenEntryListUseCase, getScreenEntryDetailUseCase, null, null, false, false, "compat-h264-v1");
    }

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            MediaContract mediaContract
    ) {
        this(getScreenTitleDetailUseCase, getScreenEntryListUseCase, getScreenEntryDetailUseCase, mediaContract, null, false, false, "compat-h264-v1");
    }

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            MediaContract mediaContract,
            MediaHlsLocalFirstContract mediaHlsLocalFirstContract
    ) {
        this(getScreenTitleDetailUseCase, getScreenEntryListUseCase, getScreenEntryDetailUseCase, mediaContract, mediaHlsLocalFirstContract, false, false, "compat-h264-v1");
    }

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            MediaContract mediaContract,
            MediaHlsLocalFirstContract mediaHlsLocalFirstContract,
            boolean stagedReplacementEnabled
    ) {
        this(getScreenTitleDetailUseCase, getScreenEntryListUseCase, getScreenEntryDetailUseCase, mediaContract, mediaHlsLocalFirstContract, stagedReplacementEnabled, false, "compat-h264-v1");
    }

    @Autowired
    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            @Autowired(required = false) MediaContract mediaContract,
            @Autowired(required = false) MediaHlsLocalFirstContract mediaHlsLocalFirstContract,
            @Autowired(required = false) ScreenMediaOperationsPort mediaOperationsPort,
            @Value("${media.hls.local-first.staged-replacement.enabled:false}") boolean stagedReplacementEnabled,
            @Value("${media.hls.packaging.profile:compat-h264-v1}") String defaultHlsEncodingProfile
    ) {
        this(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase,
                mediaContract,
                mediaHlsLocalFirstContract,
                mediaOperationsPort,
                stagedReplacementEnabled,
                true,
                defaultHlsEncodingProfile
        );
    }

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            MediaContract mediaContract,
            MediaHlsLocalFirstContract mediaHlsLocalFirstContract,
            boolean stagedReplacementEnabled,
            boolean incrementalRenditionsEnabled,
            String defaultHlsEncodingProfile
    ) {
        this(
                getScreenTitleDetailUseCase,
                getScreenEntryListUseCase,
                getScreenEntryDetailUseCase,
                mediaContract,
                mediaHlsLocalFirstContract,
                null,
                stagedReplacementEnabled,
                incrementalRenditionsEnabled,
                defaultHlsEncodingProfile
        );
    }

    public AdminScreenEntryPageController(
            GetScreenTitleDetailUseCase getScreenTitleDetailUseCase,
            GetScreenEntryListUseCase getScreenEntryListUseCase,
            GetScreenEntryDetailUseCase getScreenEntryDetailUseCase,
            MediaContract mediaContract,
            MediaHlsLocalFirstContract mediaHlsLocalFirstContract,
            ScreenMediaOperationsPort mediaOperationsPort,
            boolean stagedReplacementEnabled,
            boolean incrementalRenditionsEnabled,
            String defaultHlsEncodingProfile
    ) {
        this.getScreenTitleDetailUseCase = Objects.requireNonNull(getScreenTitleDetailUseCase, "GetScreenTitleDetailUseCase cannot be null.");
        this.getScreenEntryListUseCase = Objects.requireNonNull(getScreenEntryListUseCase, "GetScreenEntryListUseCase cannot be null.");
        this.getScreenEntryDetailUseCase = Objects.requireNonNull(getScreenEntryDetailUseCase, "GetScreenEntryDetailUseCase cannot be null.");
        this.mediaContract = mediaContract;
        this.mediaHlsLocalFirstContract = mediaHlsLocalFirstContract;
        this.mediaOperationsPort = mediaOperationsPort;
        this.stagedReplacementEnabled = stagedReplacementEnabled;
        this.incrementalRenditionsEnabled = incrementalRenditionsEnabled;
        this.defaultHlsEncodingProfile = (defaultHlsEncodingProfile != null && !defaultHlsEncodingProfile.isBlank())
                ? defaultHlsEncodingProfile.trim()
                : "compat-h264-v1";
    }

    @GetMapping({"", "/"})
    public String listPage(
            @PathVariable UUID titleId,
            Model model,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);

        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            List<ScreenEntryDTO> entries = getScreenEntryListUseCase.execute(titleId);

            java.util.Map<UUID, EpisodeMediaReadinessView> mediaSummaries = java.util.Map.of();
            if (mediaOperationsPort != null && entries != null && !entries.isEmpty()) {
                List<UUID> videoAssetIds = entries.stream()
                        .map(ScreenEntryDTO::videoMediaAssetId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                if (!videoAssetIds.isEmpty()) {
                    try {
                        mediaSummaries = mediaOperationsPort.summarizeEpisodeMediaStates(videoAssetIds);
                    } catch (Exception ex) {
                        log.warn("Failed to batch-summarize episode HLS readiness for title {}: {}", titleId, ex.getMessage());
                    }
                }
            }

            model.addAttribute("title", title);
            model.addAttribute("entries", entries);
            model.addAttribute("mediaSummaries", mediaSummaries);
            model.addAttribute("pageTitle", "Danh sách tập — " + title.title());
            model.addAttribute("activeMenu", ACTIVE_MENU);
            model.addAttribute("activeSubMenu", ACTIVE_SUB_MENU);

            return "admin/screen/entries";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
        }
    }

    public String listPage(UUID titleId, Model model, HttpServletResponse response) {
        return listPage(titleId, model, response, new RedirectAttributesModelMap());
    }

    @GetMapping("/new")
    public String createPage(
            @PathVariable UUID titleId,
            Model model,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);

        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            List<ScreenEntryType> compatibleTypes = Arrays.stream(ScreenEntryType.values())
                    .filter(t -> t.isCompatibleWith(title.structure()))
                    .toList();

            model.addAttribute("title", title);
            if (!model.containsAttribute("form") || model.getAttribute("form") == null) {
                model.addAttribute("form", new CreateScreenEntryForm());
            }
            model.addAttribute("types", compatibleTypes);
            model.addAttribute("pageTitle", "Tạo Screen Entry - " + title.title());
            model.addAttribute("activeMenu", ACTIVE_MENU);
            model.addAttribute("activeSubMenu", ACTIVE_SUB_MENU);

            return "admin/screen/entry-create";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
        }
    }

    public String createPage(UUID titleId, Model model, HttpServletResponse response) {
        return createPage(titleId, model, response, new RedirectAttributesModelMap());
    }

    @GetMapping("/{entryId}")
    public String detailPage(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            Model model,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);

        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            ScreenEntryDTO entry = getScreenEntryDetailUseCase.execute(titleId, entryId);

            String videoVisibility = null;
            String videoAssetStatus = null;
            boolean localFirstEnabled = mediaHlsLocalFirstContract != null && mediaHlsLocalFirstContract.isLocalFirstEnabled();
            boolean videoIsLocalFirst = false;
            String videoLocalRelativePath = null;
            if (entry.videoMediaAssetId() != null) {
                if (mediaContract != null) {
                    try {
                        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(entry.videoMediaAssetId());
                        if (detailOpt.isPresent()) {
                            MediaAssetDetailDTO detail = detailOpt.get();
                            videoVisibility = detail.visibility() != null ? detail.visibility().name() : "UNKNOWN";
                            videoAssetStatus = detail.status() != null ? detail.status().name() : null;
                        } else {
                            videoVisibility = "UNAVAILABLE";
                        }
                    } catch (Exception e) {
                        log.warn("Failed to inspect MediaAsset {} for ScreenEntry {}: {}",
                                entry.videoMediaAssetId(), entry.id(), e.getMessage());
                        videoVisibility = "UNAVAILABLE";
                    }
                } else {
                    videoVisibility = "UNKNOWN";
                }
                if (mediaHlsLocalFirstContract != null) {
                    try {
                        Optional<LocalFirstAssetInfoDTO> localOpt =
                                mediaHlsLocalFirstContract.inspectLocalFirstAsset(entry.videoMediaAssetId());
                        if (localOpt.isPresent()) {
                            LocalFirstAssetInfoDTO localInfo = localOpt.get();
                            videoIsLocalFirst = true;
                            videoLocalRelativePath = localInfo.relativePath();
                        }
                    } catch (Exception e) {
                        log.warn("Failed to inspect local-first metadata for asset {}: {}",
                                entry.videoMediaAssetId(), e.getMessage());
                    }
                }
            }

            String videoDisplayName = ScreenEntryMediaDisplayNamePolicy.videoDisplayName(
                    entry.type(), entry.number(), entry.title()
            );
            String defaultOriginalAudioDisplayName = ScreenEntryMediaDisplayNamePolicy.originalAudioDisplayName(
                    entry.type(), entry.number(), entry.title()
            );
            String defaultDubbedAudioDisplayName = ScreenEntryMediaDisplayNamePolicy.dubbedAudioDisplayName(
                    entry.type(), entry.number(), entry.title(), 0
            );

            boolean stagedReplacementEligible = stagedReplacementEnabled
                    && localFirstEnabled
                    && title.status() == ScreenPublicationStatus.PUBLISHED
                    && entry.status() == ScreenPublicationStatus.PUBLISHED
                    && entry.videoMediaAssetId() != null;

            model.addAttribute("title", title);
            model.addAttribute("entry", entry);
            model.addAttribute("videoDisplayName", videoDisplayName);
            model.addAttribute("defaultOriginalAudioDisplayName", defaultOriginalAudioDisplayName);
            model.addAttribute("defaultDubbedAudioDisplayName", defaultDubbedAudioDisplayName);
            model.addAttribute("videoVisibility", videoVisibility);
            model.addAttribute("videoAssetStatus", videoAssetStatus);
            model.addAttribute("localFirstEnabled", localFirstEnabled);
            model.addAttribute("stagedReplacementEnabled", stagedReplacementEnabled);
            model.addAttribute("stagedReplacementEligible", stagedReplacementEligible);
            model.addAttribute("incrementalRenditionsEnabled", incrementalRenditionsEnabled);
            model.addAttribute("defaultHlsEncodingProfile", defaultHlsEncodingProfile);
            model.addAttribute("videoIsLocalFirst", videoIsLocalFirst);
            model.addAttribute("videoLocalRelativePath", videoLocalRelativePath);
            model.addAttribute("pageTitle", "Chi tiết Screen Entry - " + entry.title());
            model.addAttribute("activeMenu", ACTIVE_MENU);
            model.addAttribute("activeSubMenu", ACTIVE_SUB_MENU);

            return "admin/screen/entry-detail";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
        } catch (ScreenEntryNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles/" + titleId + "/entries";
        }
    }

    public String detailPage(UUID titleId, UUID entryId, Model model, HttpServletResponse response) {
        return detailPage(titleId, entryId, model, response, new RedirectAttributesModelMap());
    }

    @GetMapping("/{entryId}/edit")
    public String editPage(
            @PathVariable UUID titleId,
            @PathVariable UUID entryId,
            Model model,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        disableCaching(response);

        try {
            ScreenTitleDTO title = getScreenTitleDetailUseCase.execute(titleId);
            ScreenEntryDTO entry = getScreenEntryDetailUseCase.execute(titleId, entryId);
            List<ScreenEntryType> compatibleTypes = Arrays.stream(ScreenEntryType.values())
                    .filter(t -> t.isCompatibleWith(title.structure()))
                    .toList();

            model.addAttribute("title", title);
            model.addAttribute("entry", entry);
            if (!model.containsAttribute("form") || model.getAttribute("form") == null) {
                EditScreenEntryForm form = new EditScreenEntryForm(
                        entry.title(),
                        entry.slug(),
                        entry.type(),
                        entry.number(),
                        entry.synopsis(),
                        entry.durationSeconds(),
                        entry.videoMediaAssetId() != null ? entry.videoMediaAssetId().toString() : null,
                        entry.thumbnailMediaAssetId() != null ? entry.thumbnailMediaAssetId().toString() : null,
                        entry.introMode() != null ? entry.introMode() : ScreenTimelineMode.INHERIT,
                        entry.formattedIntroStart(),
                        entry.formattedIntroEnd(),
                        entry.outroMode() != null ? entry.outroMode() : ScreenTimelineMode.INHERIT,
                        entry.formattedOutroStart(),
                        entry.formattedOutroEnd()
                );
                model.addAttribute("form", form);
            } else {
                Object existingForm = model.getAttribute("form");
                if (existingForm instanceof EditScreenEntryForm editForm) {
                    if (editForm.getVideoMediaAssetId() == null && entry.videoMediaAssetId() != null) {
                        editForm.setVideoMediaAssetId(entry.videoMediaAssetId().toString());
                    }
                    if (editForm.getThumbnailMediaAssetId() == null && entry.thumbnailMediaAssetId() != null) {
                        editForm.setThumbnailMediaAssetId(entry.thumbnailMediaAssetId().toString());
                    }
                }
            }
            model.addAttribute("types", compatibleTypes);
            model.addAttribute("timelineModes", ScreenTimelineMode.values());
            model.addAttribute("pageTitle", "Chỉnh sửa Screen Entry - " + entry.title());
            model.addAttribute("activeMenu", ACTIVE_MENU);
            model.addAttribute("activeSubMenu", ACTIVE_SUB_MENU);

            return "admin/screen/entry-edit";
        } catch (ScreenTitleNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles";
        } catch (ScreenEntryNotFoundException ex) {
            redirectAttributes.addFlashAttribute("errorMessage", ex.getMessage());
            return "redirect:/admin/screen/titles/" + titleId + "/entries";
        }
    }

    public String editPage(UUID titleId, UUID entryId, Model model, HttpServletResponse response) {
        return editPage(titleId, entryId, model, response, new RedirectAttributesModelMap());
    }

    private void disableCaching(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            response.setHeader("Pragma", "no-cache");
            response.setDateHeader("Expires", 0);
        }
    }
}
