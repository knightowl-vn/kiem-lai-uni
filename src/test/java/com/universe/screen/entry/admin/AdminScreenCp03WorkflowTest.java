package com.universe.screen.entry.admin;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.hls.UnsupportedHlsSourceMediaException;
import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ArchiveScreenTitleUseCase;
import com.universe.screen.application.usecase.AttachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.CreateScreenEntryUseCase;
import com.universe.screen.application.usecase.CreateScreenFranchiseUseCase;
import com.universe.screen.application.usecase.CreateScreenTitleUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.PublishScreenTitleUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.UpdateScreenFranchiseUseCase;
import com.universe.screen.application.usecase.UpdateScreenTitleUseCase;
import com.universe.screen.domain.ScreenAiringStatus;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.entry.admin.AdminScreenEntryLocalFirstController.LocalFirstApiError;
import com.universe.screen.entry.admin.form.CreateScreenFranchiseForm;
import com.universe.screen.entry.admin.form.CreateScreenTitleForm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdminScreenCp03WorkflowTest {

    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");

    @Test
    @DisplayName("AUD-21: AdminScreenEntryLocalFirstController maps Media BaseApplicationExceptions to clean 400/404/503 JSON without leaking absolute host paths")
    void localFirstControllerMapsMediaExceptionsCleanlyWithoutPathLeaks() {
        AdminScreenEntryLocalFirstController controller = new AdminScreenEntryLocalFirstController(
                mock(ManageScreenEntryLocalFirstIngestUseCase.class)
        );

        ResponseEntity<LocalFirstApiError> unsupported = controller.handleMediaApplicationException(
                new UnsupportedHlsSourceMediaException("Thời lượng lệch quá 2 giây cho tệp C:\\Users\\Owner\\Videos\\ep01.m4a")
        );
        assertThat(unsupported.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unsupported.getBody().code()).isEqualTo("UNSUPPORTED_LOCAL_FIRST_MEDIA");
        assertThat(unsupported.getBody().message()).doesNotContain("C:\\Users").contains("[local-media]");

        ResponseEntity<LocalFirstApiError> missing = controller.handleMediaApplicationException(
                new StorageException("File does not exist: E:\\PrivateMedia\\secret.mp4")
        );
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getBody().code()).isEqualTo("LOCAL_FIRST_SOURCE_NOT_FOUND");
        assertThat(missing.getBody().message()).doesNotContain("E:\\PrivateMedia");

        ResponseEntity<LocalFirstApiError> timeout = controller.handleMediaApplicationException(
                new StorageException("ffprobe timed out on /var/owner/media/ep01.mp4")
        );
        assertThat(timeout.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(timeout.getBody().code()).isEqualTo("LOCAL_FIRST_PROBE_UNAVAILABLE");
        assertThat(timeout.getBody().message()).doesNotContain("/var/owner/media");

        ResponseEntity<LocalFirstApiError> generic = controller.handleMediaApplicationException(
                new StorageException("Cannot read local source /mnt/disk/private/ep01.mp4")
        );
        assertThat(generic.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(generic.getBody().code()).isEqualTo("LOCAL_FIRST_STORAGE_ERROR");
        assertThat(generic.getBody().message()).doesNotContain("/mnt/disk/private").contains("[local-media]");
    }

    @Test
    @DisplayName("AUD-28: CreateScreenEntryUseCase auto-generates unique slug when blank and preserves explicit slug override")
    void createEntryAutoGeneratesUniqueSlugWhenBlank() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        UUID titleId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai", "Kiếm Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, NOW, NOW, 26
        );
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));

        CreateScreenEntryUseCase useCase = new CreateScreenEntryUseCase(titleRepo, entryRepo, () -> NOW);

        // 1. Blank slug -> auto-generated from Vietnamese title
        when(entryRepo.existsByTitleIdAndSlug(titleId, "tap-01-thieu-nien")).thenReturn(false);
        ScreenEntryDTO first = useCase.execute(new CreateScreenEntryCommand(
                titleId, "   ", ScreenEntryType.EPISODE, 1, "Tập 01: Thiếu Niên", null, null
        ));
        assertThat(first.slug()).isEqualTo("tap-01-thieu-nien");

        // 2. Collision -> appends -2 automatically
        when(entryRepo.existsByTitleIdAndSlug(titleId, "tap-01-thieu-nien")).thenReturn(true);
        when(entryRepo.existsByTitleIdAndSlug(titleId, "tap-01-thieu-nien-2")).thenReturn(false);
        ScreenEntryDTO second = useCase.execute(new CreateScreenEntryCommand(
                titleId, null, ScreenEntryType.EPISODE, 2, "Tập 01: Thiếu Niên", null, null
        ));
        assertThat(second.slug()).isEqualTo("tap-01-thieu-nien-2");

        // 3. Explicit slug preserved
        when(entryRepo.existsByTitleIdAndSlug(titleId, "custom-ep-3")).thenReturn(false);
        ScreenEntryDTO third = useCase.execute(new CreateScreenEntryCommand(
                titleId, "custom-ep-3", ScreenEntryType.EPISODE, 3, "Tập 3", null, null
        ));
        assertThat(third.slug()).isEqualTo("custom-ep-3");
    }

    @Test
    @DisplayName("AUD-31 & AUD-28: Early dub validation fails BEFORE video registration; valid ingest uses single-pass registration and auto-populates unset duration without extra ffprobe")
    void localFirstIngestValidatesDubEarlyAndAutoPopulatesUnsetDurationAtomically() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceUseCase = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai", "Kiếm Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, NOW, NOW, 26
        );
        ScreenEntry draftNoDuration = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", NOW);

        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftNoDuration));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(localPort.isLocalFirstEnabled()).thenReturn(true);

        LocalVideoProbeView videoProbe = new LocalVideoProbeView(
                "ep01.mp4", "ep01.mp4", 1024L, 1920, 1080, 1920, 1080, 1425.4,
                "h264", true, 1, "aac", 2, 48000, "zh", List.of(), true, null
        );
        when(localPort.probeLocalVideo("ep01.mp4")).thenReturn(videoProbe);

        ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachUseCase, replaceUseCase, tracksUseCase, hybridUseCase
        );

        // 1. AUD-31: Incompatible dub fails in Phase 1 with ZERO video registration or attach/DB mutations!
        when(localPort.probeLocalAudio("bad-dub.m4a", 1425.4))
                .thenThrow(new UnsupportedHlsSourceMediaException("Thời lượng file lồng tiếng lệch quá 2 giây."));
        assertThatThrownBy(() -> useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null,
                true, "zh", null, true, false,
                "bad-dub.m4a", "vi", null
        ))).isInstanceOf(UnsupportedHlsSourceMediaException.class);
        verify(localPort, never()).registerLocalVideo(any(), any());
        verify(localPort, never()).registerLocalVideoWithOptionalEmbeddedAudio(any(), any(), anyBoolean(), any());
        verifyNoInteractions(attachUseCase, replaceUseCase, tracksUseCase, hybridUseCase);

        // 2. AUD-15 & AUD-28: Valid ingest calls single-pass combined registration AND passes 1425L probed duration without extra ffprobe
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        when(localPort.registerLocalVideoWithOptionalEmbeddedAudio(
                eq("ep01.mp4"), eq(entryId), eq(true), eq(ScreenTrackAccessMode.PUBLIC)
        )).thenReturn(new RegisteredLocalVideoAndEmbeddedAudioView(
                new RegisteredLocalMediaView(videoAssetId, 1, "VIDEO", "PRIVATE", "ep01.mp4", "ep01.mp4", 1024L, "a".repeat(64), "video/mp4"),
                new RegisteredLocalMediaView(audioAssetId, 1, "AUDIO", "PUBLIC", "ep01.mp4", "ep01.mp4", 1024L, "a".repeat(64), "video/mp4")
        ));
        ScreenEntryDTO attachedWithDuration = new ScreenEntryDTO(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, videoAssetId, null, 1425L, ScreenPublicationStatus.DRAFT, null, NOW, NOW
        );
        when(attachUseCase.execute(titleId, entryId, videoAssetId, 1425L)).thenReturn(attachedWithDuration);
        UUID origTrackId = UUID.randomUUID();
        ScreenEntryAudioTrackDTO draftOrigTrack = new ScreenEntryAudioTrackDTO(
                origTrackId, entryId, audioAssetId, ScreenTrackKind.ORIGINAL, "zh",
                "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC,
                ScreenTrackPublicationStatus.DRAFT, true, 0, 1L, NOW, NOW
        );
        ScreenEntryAudioTrackDTO publishedOrigTrack = new ScreenEntryAudioTrackDTO(
                origTrackId, entryId, audioAssetId, ScreenTrackKind.ORIGINAL, "zh",
                "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC,
                ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                eq(titleId), eq(entryId), eq(audioAssetId),
                eq(ScreenTrackKind.ORIGINAL),
                eq(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION), eq(videoAssetId), eq(1),
                any(), any(),
                eq(ScreenTrackAccessMode.PUBLIC), anyBoolean(), org.mockito.ArgumentMatchers.anyInt()
        )).thenReturn(draftOrigTrack);
        when(tracksUseCase.publishAudioTrack(titleId, entryId, origTrackId)).thenReturn(publishedOrigTrack);

        LocalFirstVideoIngestResult res = useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null,
                true, "zh", null, true, false,
                null, null, null
        ));

        assertThat(res.updatedDurationSeconds()).isEqualTo(1425L);
        verify(localPort, times(2)).probeLocalVideo("ep01.mp4"); // 1 for failed dub test + 1 for valid ingest (no extra ffprobe!)
        verify(localPort, times(1)).registerLocalVideoWithOptionalEmbeddedAudio("ep01.mp4", entryId, true, ScreenTrackAccessMode.PUBLIC);
        verify(localPort, never()).registerLocalVideo(any(), any());
        verify(attachUseCase, times(1)).execute(titleId, entryId, videoAssetId, 1425L);
    }

    @Test
    @DisplayName("AUD-28: AttachScreenEntryVideoUseCase populates unset duration atomically, preserves explicit duration, and writes nothing on failed attach")
    void attachVideoPopulatesUnsetDurationPreservesExplicitAndSkipsOnFailure() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaValidationPort valPort = mock(ScreenMediaValidationPort.class);
        ScreenMediaVisibilityPort visPort = mock(ScreenMediaVisibilityPort.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        ScreenTitle draftTitle = new ScreenTitle(
                titleId, "kiem-lai", "Kiếm Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, NOW, NOW, 26
        );

        AttachScreenEntryVideoUseCase useCase = new AttachScreenEntryVideoUseCase(
                titleRepo, entryRepo, valPort, visPort, () -> NOW
        );

        // 1. Unset duration -> populated inside the exact same attach save
        ScreenEntry unsetEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", NOW);
        when(titleRepo.existsById(titleId)).thenReturn(true);
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(draftTitle));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(unsetEntry));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));

        ScreenEntryDTO savedUnset = useCase.execute(titleId, entryId, videoId, 1380L);
        assertThat(savedUnset.durationSeconds()).isEqualTo(1380L);
        verify(entryRepo, times(1)).save(unsetEntry);

        // 2. Explicit duration -> NEVER overwritten
        ScreenEntry explicitEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null, null, null, 1500L, NOW
        );
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(explicitEntry));
        ScreenEntryDTO savedExplicit = useCase.execute(titleId, entryId, videoId, 1380L);
        assertThat(savedExplicit.durationSeconds()).isEqualTo(1500L);

        // 3. Failed attach (ARCHIVED entry) -> duration remains null and save is never called
        UUID archivedEntryId = UUID.randomUUID();
        ScreenEntry archivedEntry = ScreenEntry.createDraft(archivedEntryId, titleId, "tap-3", ScreenEntryType.EPISODE, 3, "Tập 3", NOW);
        archivedEntry.archive(NOW);
        when(entryRepo.findByIdForUpdate(archivedEntryId)).thenReturn(Optional.of(archivedEntry));
        assertThatThrownBy(() -> useCase.execute(titleId, archivedEntryId, videoId, 1380L))
                .isInstanceOf(IllegalStateException.class);
        assertThat(archivedEntry.getDurationSeconds()).isNull();
        verify(entryRepo, never()).save(archivedEntry);
    }

    @Test
    @DisplayName("AUD-28: Title and Franchise create controllers preserve user inputs in flash form and clear multipart files on validation failure")
    void createTitleAndFranchisePreserveFormInputsOnValidationError() {
        AdminScreenTitleCommandController titleController = new AdminScreenTitleCommandController(
                mock(CreateScreenTitleUseCase.class),
                mock(UpdateScreenTitleUseCase.class),
                mock(PublishScreenTitleUseCase.class),
                mock(ArchiveScreenTitleUseCase.class)
        );

        CreateScreenTitleForm titleForm = new CreateScreenTitleForm();
        titleForm.setTitle("Kiếm Lai Điện Ảnh");
        titleForm.setOriginalTitle("剑来 电影");
        titleForm.setStructure(ScreenStructure.FEATURE);
        titleForm.setPresentation(ScreenPresentation.ANIMATION_3D);
        titleForm.setAiringStatus(ScreenAiringStatus.ONGOING); // Invalid for FEATURE!
        titleForm.setPosterFile(new MockMultipartFile("posterFile", "p.jpg", "image/jpeg", new byte[]{1, 2, 3}));

        RedirectAttributesModelMap titleRedirect = new RedirectAttributesModelMap();
        String titleView = titleController.createTitle(titleForm, titleRedirect);

        assertThat(titleView).isEqualTo("redirect:/admin/screen/titles/new");
        assertThat(titleRedirect.getFlashAttributes().get("errorMessage")).isNotNull();
        CreateScreenTitleForm preservedTitle = (CreateScreenTitleForm) titleRedirect.getFlashAttributes().get("form");
        assertThat(preservedTitle).isNotNull();
        assertThat(preservedTitle.getTitle()).isEqualTo("Kiếm Lai Điện Ảnh");
        assertThat(preservedTitle.getOriginalTitle()).isEqualTo("剑来 电影");
        assertThat(preservedTitle.getPosterFile()).isNull();
        assertThat(preservedTitle.getBackdropFile()).isNull();

        AdminScreenFranchiseCommandController franchiseController = new AdminScreenFranchiseCommandController(
                mock(CreateScreenFranchiseUseCase.class),
                mock(UpdateScreenFranchiseUseCase.class),
                mock(com.universe.screen.application.usecase.AddScreenFranchiseMemberUseCase.class),
                mock(com.universe.screen.application.usecase.UpdateScreenFranchiseMemberOrderUseCase.class),
                mock(com.universe.screen.application.usecase.RemoveScreenFranchiseMemberUseCase.class)
        );
        CreateScreenFranchiseForm franchiseForm = new CreateScreenFranchiseForm();
        franchiseForm.setName("Kiếm Lai Vũ Trụ");
        franchiseForm.setSlug(""); // Invalid blank slug

        RedirectAttributesModelMap franchiseRedirect = new RedirectAttributesModelMap();
        String franchiseView = franchiseController.createFranchise(franchiseForm, franchiseRedirect);

        assertThat(franchiseView).isEqualTo("redirect:/admin/screen/franchises/new");
        CreateScreenFranchiseForm preservedFranchise = (CreateScreenFranchiseForm) franchiseRedirect.getFlashAttributes().get("form");
        assertThat(preservedFranchise).isNotNull();
        assertThat(preservedFranchise.getName()).isEqualTo("Kiếm Lai Vũ Trụ");
    }

    @Test
    @DisplayName("CP03-R1: ManageScreenEntryLocalFirstIngestUseCase passes Phase 1B fingerprint to registration, re-validates dub against authoritative verifiedProbe, and binds auto-duration strictly to verifiedProbe")
    void localFirstIngestRevalidatesDubAndBindsDurationToAuthoritativeVerifiedProbe() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceUseCase = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai", "Kiếm Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, NOW, NOW, 26
        );
        ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", NOW);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(localPort.isLocalFirstEnabled()).thenReturn(true);

        LocalSourceFileFingerprint fp = new LocalSourceFileFingerprint("ep02.mp4", 4096L, NOW, "key-1");
        LocalVideoProbeView phase1Probe = new LocalVideoProbeView(
                "ep02.mp4", "ep02.mp4", 4096L, 1920, 1080, 1920, 1080, 1200.0,
                "h264", true, 1, "aac", 2, 48000, "zh", List.of(), true, null, fp
        );
        // Simulate authoritative registration probe reporting a different duration (1215.0s)
        LocalVideoProbeView verifiedProbe = new LocalVideoProbeView(
                "ep02.mp4", "ep02.mp4", 4096L, 1920, 1080, 1920, 1080, 1215.0,
                "h264", true, 1, "aac", 2, 48000, "zh", List.of(), true, null, fp
        );
        when(localPort.probeLocalVideo("ep02.mp4")).thenReturn(phase1Probe);
        when(localPort.probeLocalAudio("dub02.m4a", 1200.0))
                .thenReturn(new LocalAudioProbeView("dub02.m4a", "dub02.m4a", 1024L, "aac", 2, 48000, 1200.2, "vi", false));
        when(localPort.probeLocalAudio("dub02.m4a", 1215.0))
                .thenThrow(new UnsupportedHlsSourceMediaException("Thời lượng lệch > 2.0s so với video đã đăng ký."));

        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        when(localPort.registerLocalVideoWithOptionalEmbeddedAudio(
                eq("ep02.mp4"), eq(entryId), eq(true), eq(ScreenTrackAccessMode.PUBLIC), eq(fp)
        )).thenReturn(new RegisteredLocalVideoAndEmbeddedAudioView(
                new RegisteredLocalMediaView(videoAssetId, 1, "VIDEO", "PRIVATE", "ep02.mp4", "ep02.mp4", 4096L, "a".repeat(64), "video/mp4"),
                new RegisteredLocalMediaView(audioAssetId, 1, "AUDIO", "PUBLIC", "ep02.mp4", "ep02.mp4", 4096L, "a".repeat(64), "video/mp4"),
                verifiedProbe
        ));

        ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachUseCase, replaceUseCase, tracksUseCase, hybridUseCase
        );

        // 1. Dub incompatible with authoritative verifiedProbe duration -> rejected BEFORE any Screen DB mutations!
        assertThatThrownBy(() -> useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep02.mp4", false, null,
                true, "zh", null, true, false,
                "dub02.m4a", "vi", null
        ))).isInstanceOf(UnsupportedHlsSourceMediaException.class);
        verifyNoInteractions(attachUseCase, replaceUseCase, tracksUseCase, hybridUseCase);

        // 2. Without conflicting dub, auto-populated durationSeconds uses authoritative verifiedProbe (1215L), NOT stale Phase 1B (1200L)
        ScreenEntryDTO attached = new ScreenEntryDTO(
                entryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2",
                null, videoAssetId, null, 1215L, ScreenPublicationStatus.DRAFT, null, NOW, NOW
        );
        when(attachUseCase.execute(titleId, entryId, videoAssetId, 1215L)).thenReturn(attached);
        UUID trackId = UUID.randomUUID();
        ScreenEntryAudioTrackDTO trackDto = new ScreenEntryAudioTrackDTO(
                trackId, entryId, audioAssetId, ScreenTrackKind.ORIGINAL, "zh",
                "Tập 02 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC,
                ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                eq(titleId), eq(entryId), eq(audioAssetId),
                eq(ScreenTrackKind.ORIGINAL), any(), any(),
                eq(ScreenTrackAccessMode.PUBLIC), anyBoolean(), org.mockito.ArgumentMatchers.anyInt()
        )).thenReturn(trackDto);

        LocalFirstVideoIngestResult res = useCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep02.mp4", false, null,
                true, "zh", null, false, false,
                null, null, null
        ));
        assertThat(res.updatedDurationSeconds()).isEqualTo(1215L);
        assertThat(res.probe().durationSeconds()).isEqualTo(1215.0);
        verify(attachUseCase, times(1)).execute(titleId, entryId, videoAssetId, 1215L);
    }
}
