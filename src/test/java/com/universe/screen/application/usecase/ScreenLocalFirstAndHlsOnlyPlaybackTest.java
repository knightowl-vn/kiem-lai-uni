package com.universe.screen.application.usecase;

import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.ChangeMediaVisibilityRequestDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalFirstAssetInfoDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.screen.application.dto.PublicScreenWatchDTO;
import com.universe.screen.application.dto.ReconcileScreenVideoVisibilityResult;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenLocalFirstPartialIngestException;
import com.universe.screen.application.exceptions.ScreenVideoProvenanceException;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalAudioProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoTierView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.entry.admin.AdminScreenEntryLocalFirstController;
import com.universe.screen.infrastructure.policy.FailClosedDefaultScreenTrackEntitlementAdapter;
import com.universe.screen.infrastructure.media.ScreenHybridPackagingAdapter;
import com.universe.screen.infrastructure.media.ScreenHybridPlaybackAdapter;
import com.universe.screen.infrastructure.media.ScreenMediaVisibilityAdapter;
import com.universe.screen.infrastructure.media.ScreenTrackMediaContractAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScreenLocalFirstAndHlsOnlyPlaybackTest {

    private static final Instant NOW = Instant.parse("2026-12-07T02:30:00Z");

    @Test
    @DisplayName("ScreenMediaVisibilityAdapter accepts local-first target provenance, rejects foreign local tag, and keeps local source PRIVATE on publish")
    void shouldValidateLocalFirstProvenanceAndNeverFlipLocalSourceToPublic() {
        MediaContract mediaContract = mock(MediaContract.class);
        MediaHlsLocalFirstContract localContract = mock(MediaHlsLocalFirstContract.class);
        ScreenMediaVisibilityAdapter adapter = new ScreenMediaVisibilityAdapter(
                mediaContract, null, null, null, localContract
        );

        UUID entryId = UUID.randomUUID();
        UUID otherEntryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();

        when(localContract.inspectLocalFirstAsset(videoAssetId)).thenReturn(Optional.of(new LocalFirstAssetInfoDTO(
                videoAssetId, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE,
                1, "screen.local-video:" + entryId, "ep01.mp4", "movies/ep01.mp4", 4096L, "video/mp4"
        )));

        // Valid provenance for owning entry
        adapter.validateVideoProvenance(videoAssetId, entryId);
        assertThat(adapter.isLocalFirstHlsOnlyVideo(videoAssetId)).isTrue();

        // Foreign entry rejected fail-closed
        assertThatThrownBy(() -> adapter.validateVideoProvenance(videoAssetId, otherEntryId))
                .isInstanceOf(ScreenVideoProvenanceException.class);

        // makeVideoPublic MUST keep local-first source PRIVATE (never PUBLIC!)
        adapter.makeVideoPublic(videoAssetId, entryId);
        ArgumentCaptor<ChangeMediaVisibilityRequestDTO> visCaptor = ArgumentCaptor.forClass(ChangeMediaVisibilityRequestDTO.class);
        verify(mediaContract).changeVisibility(visCaptor.capture());
        assertThat(visCaptor.getValue().newVisibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);
    }

    @Test
    @DisplayName("PublishScreenEntryUseCase requires verified compatible READY Hybrid HLS for local-first entries and preserves PRIVATE source")
    void shouldGateLocalFirstPublicationOnVerifiedHybridHlsReadiness() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

        PublishScreenEntryUseCase useCase = new PublishScreenEntryUseCase(
                titleRepo, entryRepo, visibilityPort, () -> NOW, audioRepo, hybridPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID audioId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, videoId, null, 1200L, NOW);

        when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(videoId));
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));
        when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);

        ScreenEntryAudioTrack publishedAudio = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, audioId, ScreenTrackKind.ORIGINAL, "zh", "Am thanh goc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        publishedAudio.publish(NOW);
        when(audioRepo.findByScreenEntryIdOrderByIdAscForShare(entryId)).thenReturn(List.of(publishedAudio));

        // 1. Not ready yet -> publication blocked fail-closed
        when(hybridPort.getHybridPackagingStatusForShare(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, false, null, UUID.randomUUID(), "PENDING", 0, 3, null, NOW, List.of(), false
        ));
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local-First (HLS-only)");

        // 2. Compatible VIDEO_ONLY + published AUDIO_ONLY READY -> publication succeeds
        when(hybridPort.getHybridPackagingStatusForShare(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                List.of(new AudioTrackPackagingStatusView(audioId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())),
                true
        ));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));

        ScreenEntryDTO published = useCase.execute(titleId, entryId);
        assertThat(published.status()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
    }

    @Test
    @DisplayName("ReconcileScreenEntryVideoVisibilityUseCase keeps local-first source PRIVATE even on PUBLISHED entries")
    void shouldKeepLocalFirstVideoPrivateOnReconcile() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);

        ReconcileScreenEntryVideoVisibilityUseCase useCase = new ReconcileScreenEntryVideoVisibilityUseCase(
                titleRepo, entryRepo, visibilityPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, videoId, null, 1200L, NOW);
        entry.publish(NOW);

        when(titleRepo.existsById(titleId)).thenReturn(true);
        when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(videoId));
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);

        ReconcileScreenVideoVisibilityResult res = useCase.execute(titleId, entryId);
        assertThat(res.reconciledVisibility()).isEqualTo("PRIVATE");
        assertThat(res.outcome()).isEqualTo(ReconcileScreenVideoVisibilityResult.Outcome.KEPT_PRIVATE);
        verify(visibilityPort).makeVideoPrivate(videoId, entryId);
    }

    @Test
    @DisplayName("GetPublicScreenWatchUseCase enables canonical verified HLS-only playback without direct MP4 URLs")
    void shouldSupportHlsOnlyPublicWatchWithoutCloudMp4Url() {
        UUID localVideoId = UUID.randomUUID();

        // GetPublicScreenWatchUseCase marks local-first HLS-only entry playable with videoDeliveryUrl == null when HLS READY
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        GetScreenHybridPlaybackUseCase hybridPlayback = mock(GetScreenHybridPlaybackUseCase.class);

        GetPublicScreenWatchUseCase watchUseCase = new GetPublicScreenWatchUseCase(
                titleRepo, entryRepo,
                (id, w) -> Optional.empty(), null, null, hybridPlayback
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, localVideoId, null, 1200L, NOW);
        entry.publish(NOW);

        when(titleRepo.findPublishedBySlug("kiem-lai")).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedByTitleIdAndSlug(titleId, "tap-1")).thenReturn(Optional.of(entry));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(entry));

        // HLS READY -> playable HLS-only (videoDeliveryUrl == null)
        when(hybridPlayback.getPlaybackConfigForLoadedEntry(title, entry, null)).thenReturn(Optional.of(new HybridPlaybackConfigView(
                true, "/api/screen/entries/" + entryId + "/playback-manifest.m3u8", null, List.of()
        )));
        PublicScreenWatchDTO readyWatch = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(readyWatch.isPlayable()).isTrue();
        assertThat(readyWatch.videoDeliveryUrl()).isNull();
        assertThat(readyWatch.videoMimeType()).isNull();

        // HLS disabled or NOT ready -> fail closed (isPlayable == false)
        when(hybridPlayback.getPlaybackConfigForLoadedEntry(title, entry, null)).thenReturn(Optional.empty());
        PublicScreenWatchDTO unreadyWatch = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(unreadyWatch.isPlayable()).isFalse();
        assertThat(unreadyWatch.videoDeliveryUrl()).isNull();
    }

    @Test
    @DisplayName("ManageScreenEntryLocalFirstIngestUseCase & AdminScreenEntryLocalFirstController fail closed when disabled and orchestrate local ingest when enabled")
    void shouldFailClosedWhenDisabledAndOrchestrateLocalIngestWhenEnabled() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );
        AdminScreenEntryLocalFirstController controller = new AdminScreenEntryLocalFirstController(ingestUseCase);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        // 1. Disabled -> 503 LOCAL_FIRST_DISABLED
        when(localPort.isLocalFirstEnabled()).thenReturn(false);
        assertThatThrownBy(() -> ingestUseCase.listLocalSources(titleId, entryId, "VIDEO"))
                .isInstanceOf(ScreenLocalFirstDisabledException.class);
        var disabledResp = controller.handleLocalFirstDisabled(new ScreenLocalFirstDisabledException("disabled"));
        assertThat(disabledResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(disabledResp.getBody().code()).isEqualTo("LOCAL_FIRST_DISABLED");

        // 2. Enabled -> registers local video + attaches + registers embedded original audio + enqueues Hybrid job
        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, null, null, 1200L, NOW);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());

        LocalVideoProbeView probe4k = new LocalVideoProbeView(
                "movies/ep01.mp4", "ep01.mp4", 10_000_000L,
                3840, 1608, 3840, 1608, 1200.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(
                        new LocalVideoTierView("720p", "720p — 1280x536", 1280, 536, 23, 2800),
                        new LocalVideoTierView("1080p", "1080p — 1920x804", 1920, 804, 22, 5000),
                        new LocalVideoTierView("2160p", "4K (2160p) — 3840x1608", 3840, 1608, 22, 14000)
                ),
                true, null
        );
        UUID regVideoId = UUID.randomUUID();
        UUID regAudioId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        when(localPort.probeLocalVideo("movies/ep01.mp4")).thenReturn(probe4k);
        when(localPort.registerLocalVideo("movies/ep01.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                regVideoId, 1, "VIDEO", "PRIVATE", "ep01.mp4", "movies/ep01.mp4", 10_000_000L, "a".repeat(64), "video/mp4"
        ));
        when(attachVideo.execute(titleId, entryId, regVideoId)).thenReturn(ScreenEntryDTO.from(entry));
        when(localPort.registerLocalAudio("movies/ep01.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                regAudioId, 1, "AUDIO", "PUBLIC", "ep01.mp4", "movies/ep01.mp4", 10_000_000L, "a".repeat(64), "audio/mp4"
        ));
        ScreenEntryAudioTrackDTO draftTrack = new ScreenEntryAudioTrackDTO(
                trackId, entryId, regAudioId, ScreenTrackKind.ORIGINAL, "zh", "Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.DRAFT, true, 0, 1L, NOW, NOW
        );
        ScreenEntryAudioTrackDTO pubTrack = new ScreenEntryAudioTrackDTO(
                trackId, entryId, regAudioId, ScreenTrackKind.ORIGINAL, "zh", "Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, regAudioId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, regVideoId, 1,
                "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        )).thenReturn(draftTrack);
        when(tracksUseCase.publishAudioTrack(titleId, entryId, trackId)).thenReturn(pubTrack);
        when(hybridUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                "ENQUEUED", jobId, "PENDING", regVideoId, 1, null
        ));

        var result = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "movies/ep01.mp4", false, null, true, "zh", "Âm thanh gốc", true, true
        ));

        assertThat(result.videoMediaAssetId()).isEqualTo(regVideoId);
        assertThat(result.embeddedOriginalAudioTrack()).isNotNull();
        assertThat(result.embeddedOriginalAudioTrack().publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(result.packagingOutcome()).isNotNull();
        assertThat(result.packagingOutcome().outcome()).isEqualTo("ENQUEUED");
    }

    @Test
    @DisplayName("LF-03: PublishScreenEntryUseCase rejects PRIVATE-only READY audio and succeeds only when compatible PUBLIC audio in PUBLIC_HLS is READY")
    void shouldRejectPrivateOnlyAudioReadinessAndPreservePrivateAudioWhenPublicAudioIsReady() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

        PublishScreenEntryUseCase useCase = new PublishScreenEntryUseCase(
                titleRepo, entryRepo, visibilityPort, () -> NOW, audioRepo, hybridPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID privAudioId = UUID.randomUUID();
        UUID pubAudioId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tap 2", null, videoId, null, 1200L, NOW);

        when(entryRepo.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(videoId));
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));
        when(visibilityPort.isLocalFirstHlsOnlyVideo(videoId)).thenReturn(true);

        ScreenEntryAudioTrack publishedPrivAudio = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, privAudioId, ScreenTrackKind.VOICE_OVER, "vi", "Thuyet minh VIP",
                ScreenTrackAccessMode.PRIVATE, false, 1, NOW
        );
        publishedPrivAudio.publish(NOW);

        // 1. PRIVATE-only READY audio -> MUST fail closed (cannot publish a PUBLIC local-first entry with PRIVATE audio only)
        when(audioRepo.findByScreenEntryIdOrderByIdAscForShare(entryId)).thenReturn(List.of(publishedPrivAudio));
        when(hybridPort.getHybridPackagingStatusForShare(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                List.of(new AudioTrackPackagingStatusView(privAudioId, "PRIVATE", "PRIVATE_HLS", 1, true, true, UUID.randomUUID())),
                true
        ));
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLIC");

        // 2. Compatible READY PUBLIC audio in PUBLIC_HLS + independently packaged READY PRIVATE audio -> succeeds
        ScreenEntryAudioTrack publishedPubAudio = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, pubAudioId, ScreenTrackKind.ORIGINAL, "zh", "Am thanh goc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        publishedPubAudio.publish(NOW);
        when(audioRepo.findByScreenEntryIdOrderByIdAscForShare(entryId)).thenReturn(List.of(publishedPubAudio, publishedPrivAudio));
        when(hybridPort.getHybridPackagingStatusForShare(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                List.of(
                        new AudioTrackPackagingStatusView(pubAudioId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                        new AudioTrackPackagingStatusView(privAudioId, "PRIVATE", "PRIVATE_HLS", 1, true, true, UUID.randomUUID())
                ),
                true
        ));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));

        ScreenEntryDTO published = useCase.execute(titleId, entryId);
        assertThat(published.status()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
    }

    @Test
    @DisplayName("LF-03: Prevents unready local-first replacement on PUBLISHED entries, gates PublishScreenTitleUseCase, and fails fast in ingest")
    void shouldBlockUnreadyLocalFirstReplacementOnPublishedEntryAndGateTitlePublish() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenMediaValidationPort validationPort = mock(ScreenMediaValidationPort.class);
        ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID oldVideoId = UUID.randomUUID();
        UUID newLocalVideoId = UUID.randomUUID();

        ScreenTitle publishedTitle = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        publishedTitle.publish(NOW);
        ScreenEntry publishedEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, oldVideoId, null, 1200L, NOW);
        publishedEntry.publish(NOW);

        when(titleRepo.existsById(titleId)).thenReturn(true);
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(publishedTitle));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(publishedEntry));
        when(visibilityPort.isLocalFirstHlsOnlyVideo(newLocalVideoId)).thenReturn(true);
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(hybridPort.getHybridPackagingStatus(eq(newLocalVideoId), any())).thenReturn(new HybridPackagingStatusView(
                newLocalVideoId, 1, false, null, null, null, 0, 3, null, null, List.of(), false
        ));

        ReplaceScreenEntryVideoUseCase replaceUseCase = new ReplaceScreenEntryVideoUseCase(
                titleRepo, entryRepo, validationPort, visibilityPort, () -> NOW, audioRepo, hybridPort
        );

        // 1. Replacing video on a PUBLISHED entry with unready local-first video -> rejected fail-closed without mutating entry
        assertThatThrownBy(() -> replaceUseCase.execute(titleId, entryId, newLocalVideoId, oldVideoId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local-First (HLS-only)");
        verify(entryRepo, never()).save(any());
        assertThat(publishedEntry.getVideoMediaAssetId()).isEqualTo(oldVideoId);

        // 2. Replacing video on a DRAFT entry with unready local-first video -> allowed (packaging happens while DRAFT)
        ScreenEntry draftEntry = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "tap-draft", ScreenEntryType.EPISODE, 2, "Tap Draft", null, oldVideoId, null, 1200L, NOW);
        when(entryRepo.findByIdForUpdate(draftEntry.getId())).thenReturn(Optional.of(draftEntry));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));
        ScreenEntryDTO draftReplaced = replaceUseCase.execute(titleId, draftEntry.getId(), newLocalVideoId, oldVideoId);
        assertThat(draftReplaced.videoMediaAssetId()).isEqualTo(newLocalVideoId);

        // 3. PublishScreenTitleUseCase rejects publishing a title whose PUBLISHED local-first entry lacks READY PUBLIC HLS
        ScreenTitle draftTitle = ScreenTitle.createDraft(UUID.randomUUID(), "kiem-lai-s2", "Kiem Lai S2", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry unreadyLocalChild = ScreenEntry.createDraft(UUID.randomUUID(), draftTitle.getId(), "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, newLocalVideoId, null, 1200L, NOW);
        unreadyLocalChild.publish(NOW);
        when(titleRepo.findByIdForUpdate(draftTitle.getId())).thenReturn(Optional.of(draftTitle));
        when(entryRepo.findPublishedByTitleId(draftTitle.getId())).thenReturn(List.of(unreadyLocalChild));
        when(entryRepo.findPublishedEntryVideoBindingsByTitleIdCurrentRead(draftTitle.getId())).thenReturn(List.of(
                new ScreenEntryRepositoryPort.EntryVideoBinding(unreadyLocalChild.getId(), newLocalVideoId)
        ));
        when(audioRepo.findByScreenEntryId(unreadyLocalChild.getId())).thenReturn(List.of());

        PublishScreenTitleUseCase publishTitleUseCase = new PublishScreenTitleUseCase(
                titleRepo, entryRepo, visibilityPort, () -> NOW, (TransactionTemplate) null, audioRepo, hybridPort
        );
        assertThatThrownBy(() -> publishTitleUseCase.execute(draftTitle.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local-First (HLS-only)");

        // 4. ManageScreenEntryLocalFirstIngestUseCase fails fast BEFORE probing/hashing when entry is already PUBLISHED
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(publishedTitle));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(publishedEntry));
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort,
                mock(AttachScreenEntryVideoUseCase.class), replaceUseCase,
                mock(ManageScreenEntryTracksUseCase.class), mock(ManageScreenEntryHybridPackagingUseCase.class)
        );
        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "movies/new-4k.mp4", true, oldVideoId, true, "zh", "Am thanh goc", true, true
        )))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLISHED");
        verify(localPort, never()).probeLocalVideo(any());
        verify(localPort, never()).registerLocalVideo(any(), any());
    }

    @Test
    @DisplayName("LF-03 real contract wiring: public HLS-only playback works with local-first disabled (no local FS), preserves cloud MP4, and omits PRIVATE audio")
    void shouldWireRealMediaAndScreenContractsForPublicHlsOnlyWatchWithoutLocalFilesystemAccess() {
        // Real Media repositories backed by in-memory maps (simulating cloud web server with media.hls.local-first.enabled=false)
        Map<UUID, MediaAsset> mediaAssets = new LinkedHashMap<>();
        Map<UUID, MediaAssetVersion> mediaVersions = new LinkedHashMap<>();
        Map<String, TrackPackageRecord> readyPackages = new LinkedHashMap<>();

        MediaAssetRepositoryPort mediaAssetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort mediaVersionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);

        when(mediaAssetRepo.findById(any(UUID.class))).thenAnswer(inv -> Optional.ofNullable(mediaAssets.get(inv.getArgument(0))));
        when(mediaVersionRepo.findByAssetIdAndVersionNumber(any(UUID.class), any(Integer.class))).thenAnswer(inv -> {
            MediaAssetVersion v = mediaVersions.get(inv.getArgument(0));
            return (v != null && v.getVersionNumber() == (Integer) inv.getArgument(1)) ? Optional.of(v) : Optional.empty();
        });
        when(jobRepo.findByAssetIdForUpdateOrderByIdAsc(any(UUID.class))).thenReturn(List.of());
        when(trackPkgPort.findReadyPackage(any(UUID.class), any(Integer.class), any(HlsPackageMode.class), any(HlsStorageDestination.class)))
                .thenAnswer(inv -> {
                    String k = inv.getArgument(0) + ":" + inv.getArgument(1) + ":" + inv.getArgument(2) + ":" + inv.getArgument(3);
                    return Optional.ofNullable(readyPackages.get(k));
                });
        when(trackPkgPort.findReadyPackageForUpdate(any(UUID.class), any(Integer.class), any(HlsPackageMode.class), any(HlsStorageDestination.class)))
                .thenAnswer(inv -> {
                    String k = inv.getArgument(0) + ":" + inv.getArgument(1) + ":" + inv.getArgument(2) + ":" + inv.getArgument(3);
                    return Optional.ofNullable(readyPackages.get(k));
                });

        // Local-first contract service in CLOUD WEB mode (localAdapter == null -> zero local filesystem access!)
        MediaHlsLocalFirstContractService cloudWebLocalFirstContract = new MediaHlsLocalFirstContractService(
                mediaAssetRepo, mediaVersionRepo, () -> NOW, null, null, null
        );
        assertThat(cloudWebLocalFirstContract.isLocalFirstEnabled()).isFalse();

        // Seed local-first video (PRIVATE), local-first PUBLIC original audio, local-first PRIVATE VIP audio, and legacy cloud MP4
        UUID titleId = UUID.randomUUID();
        UUID hlsEntryId = UUID.randomUUID();
        UUID cloudEntryId = UUID.randomUUID();
        UUID localVideoId = UUID.randomUUID();
        UUID pubAudioId = UUID.randomUUID();
        UUID privAudioId = UUID.randomUUID();
        UUID cloudVideoId = UUID.randomUUID();

        mediaAssets.put(localVideoId, MediaAsset.registerInitial(localVideoId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-video:" + hlsEntryId, NOW));
        mediaVersions.put(localVideoId, MediaAssetVersion.create(
                UUID.randomUUID(), localVideoId, 1,
                StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(localVideoId, "movies/ep01-4k.mp4")),
                null, ContentHash.of("1".repeat(64)), ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), 500_000_000L, "ep01-4k.mp4", NOW
        ));
        mediaAssets.put(pubAudioId, MediaAsset.registerInitial(pubAudioId, MediaType.AUDIO, MediaVisibility.PUBLIC, "screen.local-audio:" + hlsEntryId, NOW));
        mediaVersions.put(pubAudioId, MediaAssetVersion.create(
                UUID.randomUUID(), pubAudioId, 1,
                StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(pubAudioId, "movies/ep01-4k.mp4")),
                null, ContentHash.of("2".repeat(64)), ContentHashStatus.SERVER_COMPUTED, MimeType.of("audio/mp4"), 500_000_000L, "ep01-4k.mp4", NOW
        ));
        mediaAssets.put(privAudioId, MediaAsset.registerInitial(privAudioId, MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.local-audio:" + hlsEntryId, NOW));
        mediaVersions.put(privAudioId, MediaAssetVersion.create(
                UUID.randomUUID(), privAudioId, 1,
                StorageLocation.of(LocalFirstSourceStorageAdapter.PROVIDER_ID, LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(privAudioId, "movies/vip-dub.m4a")),
                null, ContentHash.of("3".repeat(64)), ContentHashStatus.SERVER_COMPUTED, MimeType.of("audio/mp4"), 50_000_000L, "vip-dub.m4a", NOW
        ));

        // Seed verified READY VIDEO_ONLY (PUBLIC_HLS) + PRIVATE AUDIO_ONLY (PRIVATE_HLS) initially
        UUID videoPkgId = UUID.randomUUID();
        UUID privAudioPkgId = UUID.randomUUID();
        UUID pubAudioPkgId = UUID.randomUUID();
        String videoPrefix = "hls/video/" + localVideoId + "/v1/" + videoPkgId + "/";
        String privAudioPrefix = "hls/audio/" + privAudioId + "/v1/" + privAudioPkgId + "/";
        String pubAudioPrefix = "hls/audio/" + pubAudioId + "/v1/" + pubAudioPkgId + "/";

        String videoRenditionsJson = "{\"video\":["
                + "{\"tier\":\"2160p\",\"bandwidth\":14000000,\"w\":3840,\"h\":1608,\"codecs\":\"avc1.640033\",\"playlist\":\"video/2160p/playlist.m3u8\"},"
                + "{\"tier\":\"1080p\",\"bandwidth\":5000000,\"w\":1920,\"h\":804,\"codecs\":\"avc1.640028\",\"playlist\":\"video/1080p/playlist.m3u8\"},"
                + "{\"tier\":\"720p\",\"bandwidth\":2800000,\"w\":1280,\"h\":536,\"codecs\":\"avc1.64001f\",\"playlist\":\"video/720p/playlist.m3u8\"}"
                + "]}";

        readyPackages.put(localVideoId + ":1:VIDEO_ONLY:PUBLIC_HLS", new TrackPackageRecord(
                videoPkgId, localVideoId, mediaVersions.get(localVideoId).getId(), 1, videoPkgId,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                videoPrefix, videoPrefix + "video/2160p/playlist.m3u8", "a".repeat(64), null,
                6, 1200.0, null, null, videoRenditionsJson, "{}",
                120_000_000L, 400, MediaVideoHlsPackageStatus.READY.name(), NOW, NOW, NOW,
                null, null, com.universe.media.domain.HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                null
        ));
        readyPackages.put(privAudioId + ":1:AUDIO_ONLY:PRIVATE_HLS", new TrackPackageRecord(
                privAudioPkgId, privAudioId, mediaVersions.get(privAudioId).getId(), 1, privAudioPkgId,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS, "r2-hls", "kiemlai-hls-private",
                privAudioPrefix, privAudioPrefix + "playlist.m3u8", "b".repeat(64), videoPkgId,
                6, 1200.0, 48000, 2, "{}", "{}",
                12_000_000L, 200, MediaVideoHlsPackageStatus.READY.name(), NOW, NOW, NOW
        ));

        // Wire REAL Media contract services & REAL Screen adapters!
        MediaHlsHybridPackagingContractService realMediaPackaging = new MediaHlsHybridPackagingContractService(
                mediaAssetRepo, mediaVersionRepo, jobRepo, trackPkgPort, mock(CreateMediaVideoPackagingJobUseCase.class), false
        );
        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://cdn.kiemlai.test");
        MediaHlsPlaybackContractService realMediaPlayback = new MediaHlsPlaybackContractService(
                playbackProps, trackPkgPort, new HlsPlaybackTokenService(playbackProps)
        );

        MediaContract mediaContract = mock(MediaContract.class);
        MediaAssetDetailDTO localVideoDetail = new MediaAssetDetailDTO(
                localVideoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW,
                new MediaVersionDTO(mediaVersions.get(localVideoId).getId(), localVideoId, 1, null, "video/mp4", 500_000_000L, "ep01-4k.mp4", NOW)
        );
        when(mediaContract.getAssetDetail(localVideoId)).thenReturn(Optional.of(localVideoDetail));
        when(mediaContract.lockAndValidateActiveAsset(localVideoId, MediaTypeDTO.VIDEO)).thenReturn(localVideoDetail);
        when(mediaContract.getAssetDetail(pubAudioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                pubAudioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW,
                new MediaVersionDTO(mediaVersions.get(pubAudioId).getId(), pubAudioId, 1, null, "audio/mp4", 500_000_000L, "ep01-4k.mp4", NOW)
        )));
        when(mediaContract.getAssetDetail(privAudioId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                privAudioId, MediaTypeDTO.AUDIO, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW,
                new MediaVersionDTO(mediaVersions.get(privAudioId).getId(), privAudioId, 1, null, "audio/mp4", 50_000_000L, "vip-dub.m4a", NOW)
        )));
        when(mediaContract.getAssetDetail(cloudVideoId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                cloudVideoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, NOW, NOW,
                new MediaVersionDTO(UUID.randomUUID(), cloudVideoId, 1, null, "video/mp4", 20_000_000L, "legacy-cloud.mp4", NOW)
        )));

        ScreenHybridPackagingAdapter realScreenPackaging = new ScreenHybridPackagingAdapter(realMediaPackaging);
        ScreenHybridPlaybackAdapter realScreenPlayback = new ScreenHybridPlaybackAdapter(realMediaPlayback);
        ScreenTrackMediaContractAdapter realTrackMediaAdapter = new ScreenTrackMediaContractAdapter(mediaContract);
        ScreenMediaVisibilityAdapter realVisibilityAdapter = new ScreenMediaVisibilityAdapter(
                mediaContract, null, null, null, cloudWebLocalFirstContract
        );

        // Screen repositories
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenEntrySubtitleRepositoryPort subtitleRepo = mock(ScreenEntrySubtitleRepositoryPort.class);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiem Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry hlsEntry = ScreenEntry.createDraft(hlsEntryId, titleId, "tap-1-4k", ScreenEntryType.EPISODE, 1, "Tap 1 4K", null, localVideoId, null, 1200L, NOW);
        ScreenEntry cloudEntry = ScreenEntry.createDraft(cloudEntryId, titleId, "tap-cloud", ScreenEntryType.EPISODE, 2, "Tap Cloud", null, cloudVideoId, null, 1200L, NOW);
        cloudEntry.publish(NOW);

        ScreenEntryAudioTrack privTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), hlsEntryId, privAudioId, ScreenTrackKind.VOICE_OVER, "vi", "VIP Dub", ScreenTrackAccessMode.PRIVATE, false, 1, NOW
        );
        privTrack.publish(NOW);
        ScreenEntryAudioTrack pubTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), hlsEntryId, pubAudioId, ScreenTrackKind.ORIGINAL, "zh", "Am thanh goc", ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        pubTrack.publish(NOW);

        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepo.findPublishedBySlug("kiem-lai")).thenReturn(Optional.of(title));
        when(entryRepo.findVideoMediaAssetIdById(hlsEntryId)).thenReturn(Optional.of(localVideoId));
        when(entryRepo.findByIdForUpdate(hlsEntryId)).thenReturn(Optional.of(hlsEntry));
        when(entryRepo.findById(hlsEntryId)).thenReturn(Optional.of(hlsEntry));
        when(entryRepo.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(subtitleRepo.findByScreenEntryId(any(UUID.class))).thenReturn(List.of());

        PublishScreenEntryUseCase publishEntryUseCase = new PublishScreenEntryUseCase(
                titleRepo, entryRepo, realVisibilityAdapter, () -> NOW, audioRepo, realScreenPackaging
        );

        // 1. With PRIVATE-only READY audio -> real Media contract + Screen publish rejects fail-closed!
        when(audioRepo.findByScreenEntryId(hlsEntryId)).thenReturn(List.of(privTrack));
        when(audioRepo.findByScreenEntryIdOrderByIdAscForShare(hlsEntryId)).thenReturn(List.of(privTrack));
        assertThatThrownBy(() -> publishEntryUseCase.execute(titleId, hlsEntryId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLIC");

        // 2. Add compatible READY PUBLIC audio in PUBLIC_HLS -> publish succeeds & preserves PRIVATE source!
        readyPackages.put(pubAudioId + ":1:AUDIO_ONLY:PUBLIC_HLS", new TrackPackageRecord(
                pubAudioPkgId, pubAudioId, mediaVersions.get(pubAudioId).getId(), 1, pubAudioPkgId,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-hls-public",
                pubAudioPrefix, pubAudioPrefix + "playlist.m3u8", "c".repeat(64), videoPkgId,
                6, 1200.0, 48000, 2, "{}", "{}",
                12_000_000L, 200, MediaVideoHlsPackageStatus.READY.name(), NOW, NOW, NOW
        ));
        when(audioRepo.findByScreenEntryId(hlsEntryId)).thenReturn(List.of(pubTrack, privTrack));
        when(audioRepo.findByScreenEntryIdOrderByIdAscForShare(hlsEntryId)).thenReturn(List.of(pubTrack, privTrack));

        ScreenEntryDTO publishedDto = publishEntryUseCase.execute(titleId, hlsEntryId);
        assertThat(publishedDto.status()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        ArgumentCaptor<ChangeMediaVisibilityRequestDTO> visCap = ArgumentCaptor.forClass(ChangeMediaVisibilityRequestDTO.class);
        verify(mediaContract).changeVisibility(visCap.capture());
        assertThat(visCap.getValue().newVisibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);

        // 3. Public watch via REAL GetScreenHybridPlaybackUseCase + REAL GetPublicScreenWatchUseCase (zero local FS!)
        when(titleRepo.findPublishedById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedById(hlsEntryId)).thenReturn(Optional.of(hlsEntry));
        when(entryRepo.findPublishedById(cloudEntryId)).thenReturn(Optional.of(cloudEntry));
        when(entryRepo.findPublishedByTitleIdAndSlug(titleId, "tap-1-4k")).thenReturn(Optional.of(hlsEntry));
        when(entryRepo.findPublishedByTitleIdAndSlug(titleId, "tap-cloud")).thenReturn(Optional.of(cloudEntry));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(hlsEntry, cloudEntry));
        when(entryRepo.findPublishedEpisodesByTitleId(titleId)).thenReturn(List.of(hlsEntry, cloudEntry));

        GetScreenHybridPlaybackUseCase realHybridPlaybackUseCase = new GetScreenHybridPlaybackUseCase(
                titleRepo, entryRepo, audioRepo, subtitleRepo,
                new FailClosedDefaultScreenTrackEntitlementAdapter(),
                realScreenPlayback,
                realTrackMediaAdapter
        );
        GetPublicScreenWatchUseCase realPublicWatchUseCase = new GetPublicScreenWatchUseCase(
                titleRepo, entryRepo,
                (id, w) -> Optional.empty(), null, null, realHybridPlaybackUseCase
        );

        PublicScreenWatchDTO hlsOnlyWatch = realPublicWatchUseCase.execute("kiem-lai", "tap-1-4k");
        assertThat(hlsOnlyWatch.isPlayable()).isTrue();
        assertThat(hlsOnlyWatch.videoDeliveryUrl()).isNull();

        Optional<String> composedPlaylist = realHybridPlaybackUseCase.getAuthorizedMasterPlaylist(hlsEntryId, null);
        assertThat(composedPlaylist).isPresent();
        String m3u8 = composedPlaylist.get();
        assertThat(m3u8)
                .contains("RESOLUTION=3840x1608")
                .contains("RESOLUTION=1920x804")
                .contains("RESOLUTION=1280x536")
                .contains("https://cdn.kiemlai.test/" + videoPrefix + "video/2160p/playlist.m3u8")
                .contains("https://cdn.kiemlai.test/" + videoPrefix + "video/1080p/playlist.m3u8")
                .contains("https://cdn.kiemlai.test/" + videoPrefix + "video/720p/playlist.m3u8")
                .contains("https://cdn.kiemlai.test/" + pubAudioPrefix + "playlist.m3u8")
                .doesNotContain(privAudioPrefix)
                .doesNotContain("VIP Dub")
                .doesNotContain("ep01-4k.mp4")
                .doesNotContain("/media/assets/");

        // 4. Unpackaged legacy cloud MP4 entry has zero direct MP4 fallback (fails closed as unplayable)
        when(entryRepo.findById(cloudEntryId)).thenReturn(Optional.of(cloudEntry));
        when(audioRepo.findByScreenEntryId(cloudEntryId)).thenReturn(List.of());
        PublicScreenWatchDTO cloudWatch = realPublicWatchUseCase.execute("kiem-lai", "tap-cloud");
        assertThat(cloudWatch.isPlayable()).isFalse();
        assertThat(cloudWatch.videoDeliveryUrl()).isNull();
    }

    @Test
    @DisplayName("ScreenEntryMediaDisplayNamePolicy generates episode-based Vietnamese display names for video, original audio, and multiple dubbed tracks")
    void shouldGenerateEpisodeBasedDisplayNamesWithoutRenamingSourceFiles() {
        UUID titleId = UUID.randomUUID();
        ScreenEntry ep1 = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế", null, null, null, 1200L, NOW);
        ScreenEntry ep12 = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "tap-12", ScreenEntryType.EPISODE, 12, "Tập 12", null, null, null, 1200L, NOW);
        ScreenEntry feature = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "ban-chieu-rap", ScreenEntryType.FEATURE, null, "Kiếm Lai Bản Chiếu Rạp", null, null, null, 5400L, NOW);
        ScreenEntry special = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "ova-2", ScreenEntryType.SPECIAL, 2, "OVA 2", null, null, null, 900L, NOW);
        ScreenEntry trailer = ScreenEntry.createDraft(UUID.randomUUID(), titleId, "trailer", ScreenEntryType.TRAILER, null, "Trailer 1", null, null, null, 120L, NOW);

        assertThat(ScreenEntryMediaDisplayNamePolicy.videoDisplayName(ep1)).isEqualTo("Tập 01 - Video");
        assertThat(ScreenEntryMediaDisplayNamePolicy.originalAudioDisplayName(ep1)).isEqualTo("Tập 01 - Âm thanh gốc");
        assertThat(ScreenEntryMediaDisplayNamePolicy.dubbedAudioDisplayName(ep1, 0)).isEqualTo("Tập 01 - Lồng tiếng");
        assertThat(ScreenEntryMediaDisplayNamePolicy.dubbedAudioDisplayName(ep1, 1)).isEqualTo("Tập 01 - Lồng tiếng 2");

        assertThat(ScreenEntryMediaDisplayNamePolicy.videoDisplayName(ep12)).isEqualTo("Tập 12 - Video");
        assertThat(ScreenEntryMediaDisplayNamePolicy.videoDisplayName(feature)).isEqualTo("Kiếm Lai Bản Chiếu Rạp - Video");
        assertThat(ScreenEntryMediaDisplayNamePolicy.originalAudioDisplayName(special)).isEqualTo("Tập đặc biệt 02 - Âm thanh gốc");
        assertThat(ScreenEntryMediaDisplayNamePolicy.videoDisplayName(trailer)).isEqualTo("Trailer - Video");
    }

    @Test
    @DisplayName("Simplified Admin ingest enforces server-side episode naming, optional PRIVATE dubbed audio, single HYBRID job, and missing-audio guidance")
    void shouldApplyServerDefaultsAndHandleOptionalDubbedAudioAndMissingEmbeddedAudio() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry ep1 = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, null, null, 1200L, NOW);

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(ep1));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());

        UUID videoId = UUID.randomUUID();
        UUID origAudioId = UUID.randomUUID();
        UUID dubAudioId = UUID.randomUUID();
        UUID origTrackId = UUID.randomUUID();
        UUID dubTrackId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        LocalVideoProbeView probeWithUndLang = new LocalVideoProbeView(
                "KiemLai_Tap01_4K_Raw.mp4", "KiemLai_Tap01_4K_Raw.mp4", 3_500_000_000L,
                3840, 1608, 3840, 1608, 1260.0, "h264",
                true, 1, "aac", 2, 48000, "und",
                List.of(new LocalVideoTierView("2160p", "4K (2160p) — 3840x1608", 3840, 1608, 22, 14000)),
                true, null
        );
        when(localPort.probeLocalVideo("KiemLai_Tap01_4K_Raw.mp4")).thenReturn(probeWithUndLang);
        when(localPort.registerLocalVideo("KiemLai_Tap01_4K_Raw.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                videoId, 1, "VIDEO", "PRIVATE", "KiemLai_Tap01_4K_Raw.mp4", "KiemLai_Tap01_4K_Raw.mp4", 3_500_000_000L, "a".repeat(64), "video/mp4"
        ));
        when(attachVideo.execute(titleId, entryId, videoId)).thenReturn(ScreenEntryDTO.from(ep1));
        when(localPort.registerLocalAudio("KiemLai_Tap01_4K_Raw.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                origAudioId, 1, "AUDIO", "PUBLIC", "KiemLai_Tap01_4K_Raw.mp4", "KiemLai_Tap01_4K_Raw.mp4", 3_500_000_000L, "a".repeat(64), "audio/mp4"
        ));
        when(localPort.registerLocalAudio("KiemLai_Tap01_Dub_VI.m4a", ScreenTrackAccessMode.PRIVATE, entryId)).thenReturn(new RegisteredLocalMediaView(
                dubAudioId, 1, "AUDIO", "PRIVATE", "KiemLai_Tap01_Dub_VI.m4a", "KiemLai_Tap01_Dub_VI.m4a", 24_000_000L, "b".repeat(64), "audio/mp4"
        ));
        when(localPort.probeLocalAudio("KiemLai_Tap01_Dub_VI.m4a")).thenReturn(new LocalAudioProbeView(
                "KiemLai_Tap01_Dub_VI.m4a", "KiemLai_Tap01_Dub_VI.m4a", 24_000_000L,
                "aac", 2, 48000, 1260.0, "und", false
        ));

        ScreenEntryAudioTrackDTO origDraft = new ScreenEntryAudioTrackDTO(
                origTrackId, entryId, origAudioId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.DRAFT, true, 0, 1L, NOW, NOW
        );
        ScreenEntryAudioTrackDTO origPub = new ScreenEntryAudioTrackDTO(
                origTrackId, entryId, origAudioId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        ScreenEntryAudioTrackDTO dubDraft = new ScreenEntryAudioTrackDTO(
                dubTrackId, entryId, dubAudioId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng",
                ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.DRAFT, false, 1, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, origAudioId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, videoId, 1,
                "zh", "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        )).thenReturn(origDraft);
        when(tracksUseCase.publishAudioTrack(titleId, entryId, origTrackId)).thenReturn(origPub);
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, dubAudioId, ScreenTrackKind.DUBBED,
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL, null, null,
                "vi", "Tập 01 - Lồng tiếng", ScreenTrackAccessMode.PRIVATE, false, 1
        )).thenReturn(dubDraft);
        when(hybridUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                "ENQUEUED", jobId, "PENDING", videoId, 1, null
        ));

        // Minimal client request: null language/label overrides + optional dubbed audio path
        var result = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "KiemLai_Tap01_4K_Raw.mp4", false, null,
                true, null, null, true, true,
                "KiemLai_Tap01_Dub_VI.m4a", null, null
        ));

        assertThat(result.videoDisplayName()).isEqualTo("Tập 01 - Video");
        assertThat(result.embeddedAudioMissing()).isFalse();
        assertThat(result.embeddedOriginalAudioTrack()).isNotNull();
        assertThat(result.embeddedOriginalAudioTrack().displayLabel()).isEqualTo("Tập 01 - Âm thanh gốc");
        assertThat(result.embeddedOriginalAudioTrack().languageCode()).isEqualTo("zh");
        assertThat(result.dubbedAudioTrack()).isNotNull();
        assertThat(result.dubbedAudioTrack().trackKind()).isEqualTo(ScreenTrackKind.DUBBED);
        assertThat(result.dubbedAudioTrack().accessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(result.dubbedAudioTrack().isDefault()).isFalse();
        assertThat(result.dubbedAudioTrack().displayLabel()).isEqualTo("Tập 01 - Lồng tiếng");
        assertThat(result.packagingOutcome()).isNotNull();
        // Exactly ONE canonical immutable HLS publication request enqueued for video + original + dubbed together
        verify(incrementalPort).requestInitialImmutablePublication(eq(videoId), any(), any(), any());

        // Video with NO embedded audio sets embeddedAudioMissing=true with clear Vietnamese guidance
        LocalVideoProbeView probeSilent = new LocalVideoProbeView(
                "silent.mp4", "silent.mp4", 1_000_000_000L,
                1920, 1080, 1920, 1080, 1200.0, "h264",
                false, 0, null, 0, 0, null,
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        );
        when(localPort.probeLocalVideo("silent.mp4")).thenReturn(probeSilent);
        when(localPort.registerLocalVideo("silent.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                videoId, 1, "VIDEO", "PRIVATE", "silent.mp4", "silent.mp4", 1_000_000_000L, "c".repeat(64), "video/mp4"
        ));
        var silentResult = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "silent.mp4", false, null, true, null, null, true, false
        ));
        assertThat(silentResult.embeddedAudioMissing()).isTrue();
        assertThat(silentResult.embeddedOriginalAudioTrack()).isNull();
        assertThat(silentResult.packagingNotice()).contains("không có luồng âm thanh nhúng sẵn");
    }

    @Test
    @DisplayName("Independent Add Dubbed Audio works on PUBLISHED entries without re-encoding video, enforces PRIVATE DUBBED defaults, and auto-enqueues Hybrid job")
    void shouldAddPrivateDubbedAudioLaterOnPublishedEntryWithAutoDisplayOrderAndAutoEnqueue() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );
        AdminScreenEntryLocalFirstController controller = new AdminScreenEntryLocalFirstController(ingestUseCase);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingVideoId = UUID.randomUUID();
        UUID existingOrigAudioId = UUID.randomUUID();
        UUID existingDubAudioId = UUID.randomUUID();
        UUID newDubAudioId = UUID.randomUUID();
        UUID newDubTrackId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        title.publish(NOW);
        ScreenEntry publishedEp = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, existingVideoId, null, 1200L, NOW);
        publishedEp.publish(NOW);

        ScreenEntryAudioTrack existingOrig = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, existingOrigAudioId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        ScreenEntryAudioTrack existingDub = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, existingDubAudioId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng",
                ScreenTrackAccessMode.PRIVATE, false, 1, NOW
        );

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(publishedEp));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(existingOrig, existingDub));
        when(localPort.registerLocalAudio("dubs/ep01-dub-v2.m4a", ScreenTrackAccessMode.PRIVATE, entryId)).thenReturn(new RegisteredLocalMediaView(
                newDubAudioId, 1, "AUDIO", "PRIVATE", "ep01-dub-v2.m4a", "dubs/ep01-dub-v2.m4a", 20_000_000L, "d".repeat(64), "audio/mp4"
        ));
        when(localPort.probeLocalAudio("dubs/ep01-dub-v2.m4a")).thenReturn(new LocalAudioProbeView(
                "dubs/ep01-dub-v2.m4a", "ep01-dub-v2.m4a", 20_000_000L,
                "aac", 2, 48000, 1200.0, "vi", false
        ));
        ScreenEntryAudioTrackDTO attachedDub = new ScreenEntryAudioTrackDTO(
                newDubTrackId, entryId, newDubAudioId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng 2",
                ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.DRAFT, false, 2, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, newDubAudioId, ScreenTrackKind.DUBBED,
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL, null, null,
                "vi", "Tập 01 - Lồng tiếng 2", ScreenTrackAccessMode.PRIVATE, false, 2
        )).thenReturn(attachedDub);
        when(hybridUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                "ENQUEUED", jobId, "PENDING", existingVideoId, 1, null
        ));

        var response = controller.addDubbedAudio(
                titleId, entryId,
                new AdminScreenEntryLocalFirstController.AddDubbedLocalAudioRequest("dubs/ep01-dub-v2.m4a", null, null)
        );
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().audioTrack().trackKind()).isEqualTo(ScreenTrackKind.DUBBED);
        assertThat(response.getBody().audioTrack().accessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(response.getBody().audioTrack().isDefault()).isFalse();
        assertThat(response.getBody().audioTrack().displayLabel()).isEqualTo("Tập 01 - Lồng tiếng 2");
        assertThat(response.getBody().audioTrack().displayOrder()).isEqualTo(2);
        assertThat(response.getBody().packagingOutcome()).isNotNull();
        assertThat(response.getBody().packagingOutcome().outcome()).isEqualTo("ENQUEUED");

        // Never touches or replaces the published video!
        verifyNoInteractions(attachVideo);
        verifyNoInteractions(replaceVideo);
    }

    @Test
    @DisplayName("UX-01: Invalid optional dub fails in Phase 1 BEFORE any video registration or Screen DB mutation; Phase 2 registration failure leaves Screen untouched")
    void shouldRejectInvalidOptionalDubBeforeAnyVideoMutationAndAvoidScreenMutationOnPhase2Failure() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry ep1 = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, null, null, 1200L, NOW);

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(ep1));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());

        LocalVideoProbeView validVideoProbe = new LocalVideoProbeView(
                "ep01.mp4", "ep01.mp4", 2_000_000_000L,
                1920, 1080, 1920, 1080, 1200.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        );
        when(localPort.probeLocalVideo("ep01.mp4")).thenReturn(validVideoProbe);

        // 1. Invalid optional dub fails upfront during Phase 1 probe -> ZERO video registration or Screen mutations!
        when(localPort.probeLocalAudio("bad-dub.txt")).thenThrow(new IllegalArgumentException("Định dạng tệp âm thanh không được hỗ trợ: bad-dub.txt"));
        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null, true, null, null, true, true,
                "bad-dub.txt", null, null
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bad-dub.txt");
        verify(localPort, never()).registerLocalVideo(any(), any());
        verifyNoInteractions(attachVideo, replaceVideo, tracksUseCase, hybridUseCase);

        // 2. Failure during Phase 2 dubbed audio hashing/registration -> ZERO Screen DB mutations!
        when(localPort.probeLocalAudio("corrupt-dub.m4a")).thenReturn(new LocalAudioProbeView(
                "corrupt-dub.m4a", "corrupt-dub.m4a", 5_000_000L, "aac", 2, 48000, 1200.0, "vi", false
        ));
        when(localPort.registerLocalVideo("ep01.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                UUID.randomUUID(), 1, "VIDEO", "PRIVATE", "ep01.mp4", "ep01.mp4", 2_000_000_000L, "a".repeat(64), "video/mp4"
        ));
        when(localPort.registerLocalAudio("ep01.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                UUID.randomUUID(), 1, "AUDIO", "PUBLIC", "ep01.mp4", "ep01.mp4", 2_000_000_000L, "a".repeat(64), "audio/mp4"
        ));
        when(localPort.registerLocalAudio("corrupt-dub.m4a", ScreenTrackAccessMode.PRIVATE, entryId))
                .thenThrow(new IllegalStateException("I/O error while hashing dubbed audio"));

        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null, true, null, null, true, true,
                "corrupt-dub.m4a", null, null
        )))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("I/O error");
        verifyNoInteractions(attachVideo, replaceVideo, tracksUseCase, hybridUseCase);
    }

    @Test
    @DisplayName("UX-01: Failures after video attachment report truthful partial completion metadata via ScreenLocalFirstPartialIngestException")
    void shouldReportTruthfulPartialCompletionWhenFailureOccursAfterVideoAttachment() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );
        AdminScreenEntryLocalFirstController controller = new AdminScreenEntryLocalFirstController(ingestUseCase);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID origAudioId = UUID.randomUUID();
        UUID origTrackId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry ep1 = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, null, null, 1200L, NOW);

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(ep1));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(localPort.probeLocalVideo("ep01.mp4")).thenReturn(new LocalVideoProbeView(
                "ep01.mp4", "ep01.mp4", 2_000_000_000L,
                1920, 1080, 1920, 1080, 1200.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        ));
        when(localPort.registerLocalVideo("ep01.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                videoId, 1, "VIDEO", "PRIVATE", "ep01.mp4", "ep01.mp4", 2_000_000_000L, "a".repeat(64), "video/mp4"
        ));
        when(localPort.registerLocalAudio("ep01.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                origAudioId, 1, "AUDIO", "PUBLIC", "ep01.mp4", "ep01.mp4", 2_000_000_000L, "a".repeat(64), "audio/mp4"
        ));
        when(attachVideo.execute(titleId, entryId, videoId)).thenReturn(ScreenEntryDTO.from(ep1));

        // Scenario A: Original audio attach fails AFTER video attach committed
        when(tracksUseCase.attachAudioTrack(
                any(), any(), eq(origAudioId), any(),
                eq(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION), eq(videoId), eq(1),
                any(), any(), any(), eq(true), eq(0)
        )).thenThrow(new RuntimeException("DB lock timeout on audio track"));

        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null, true, null, null, true, true
        )))
                .isInstanceOf(ScreenLocalFirstPartialIngestException.class)
                .satisfies(ex -> {
                    ScreenLocalFirstPartialIngestException pe = (ScreenLocalFirstPartialIngestException) ex;
                    assertThat(pe.getFailedStage()).isEqualTo("ATTACH_ORIGINAL_AUDIO");
                    assertThat(pe.isVideoAttached()).isTrue();
                    assertThat(pe.getVideoMediaAssetId()).isEqualTo(videoId);
                    assertThat(pe.isOriginalAudioAttached()).isFalse();
                    assertThat(pe.isPackagingEnqueued()).isFalse();
                    assertThat(pe.isRecoverableByRetry()).isTrue();
                    var resp = controller.handlePartialIngestFailure(pe);
                    assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
                    assertThat(resp.getBody().code()).isEqualTo("PARTIAL_INGEST_FAILURE");
                    assertThat(resp.getBody().videoAttached()).isTrue();
                    assertThat(resp.getBody().videoMediaAssetId()).isEqualTo(videoId);
                });

        // Scenario B: Enqueue fails AFTER video + original audio attached
        ScreenEntryAudioTrackDTO origDto = new ScreenEntryAudioTrackDTO(
                origTrackId, entryId, origAudioId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                any(), any(), eq(origAudioId), any(),
                eq(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION), eq(videoId), eq(1),
                any(), any(), any(), eq(true), eq(0)
        )).thenReturn(origDto);
        when(tracksUseCase.publishAudioTrack(titleId, entryId, origTrackId)).thenReturn(origDto);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Transient packaging queue error"));

        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null, true, null, null, true, true
        )))
                .isInstanceOf(ScreenLocalFirstPartialIngestException.class)
                .satisfies(ex -> {
                    ScreenLocalFirstPartialIngestException pe = (ScreenLocalFirstPartialIngestException) ex;
                    assertThat(pe.getFailedStage()).isEqualTo("ENQUEUE_PACKAGING");
                    assertThat(pe.isVideoAttached()).isTrue();
                    assertThat(pe.isOriginalAudioAttached()).isTrue();
                    assertThat(pe.isPackagingEnqueued()).isFalse();
                });
    }

    @Test
    @DisplayName("UX-02: ManageScreenEntryHybridPackagingUseCase computes authoritative publicPlaybackReady rejecting PRIVATE-only and DRAFT PUBLIC audio while preserving public readiness during optional private dub jobs")
    void shouldComputeTruthfulAuthoritativePublicPlaybackReadinessAcrossAllAudioStates() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenHybridPackagingPort hybridPort = mock(ScreenHybridPackagingPort.class);

        ManageScreenEntryHybridPackagingUseCase useCase = new ManageScreenEntryHybridPackagingUseCase(
                titleRepo, entryRepo, audioRepo, hybridPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID pubAudioId = UUID.randomUUID();
        UUID privAudioId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, videoId, null, 1200L, NOW);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));

        // 1. PRIVATE-only READY audio (exact reviewer repro: videoOnlyReady=true, hybridPlaybackArtifactsReady=true, only PRIVATE_HLS audio)
        ScreenEntryAudioTrack privTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, privAudioId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng",
                ScreenTrackAccessMode.PRIVATE, false, 1, NOW
        );
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(privTrack));
        when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, videoPkgId, UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                List.of(new AudioTrackPackagingStatusView(privAudioId, "PRIVATE", "PRIVATE_HLS", 1, true, true, UUID.randomUUID())),
                true
        ));
        HybridPackagingStatusView privOnlyStatus = useCase.getHybridPackagingStatus(titleId, entryId);
        assertThat(privOnlyStatus.hybridPlaybackArtifactsReady()).isTrue();
        assertThat(privOnlyStatus.publicPlaybackReady()).isFalse();
        assertThat(privOnlyStatus.publicReadinessReason()).isEqualTo("NO_PUBLIC_AUDIO");

        // 2. Unpublished (DRAFT) PUBLIC audio READY in PUBLIC_HLS -> still NOT publicly playable!
        ScreenEntryAudioTrack draftPubTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, pubAudioId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(draftPubTrack));
        when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, videoPkgId, UUID.randomUUID(), "SUCCEEDED", 1, 3, null, NOW,
                List.of(new AudioTrackPackagingStatusView(pubAudioId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())),
                true
        ));
        HybridPackagingStatusView draftPubStatus = useCase.getHybridPackagingStatus(titleId, entryId);
        assertThat(draftPubStatus.publicPlaybackReady()).isFalse();
        assertThat(draftPubStatus.publicReadinessReason()).isEqualTo("PUBLIC_AUDIO_UNPUBLISHED");
        assertThat(draftPubStatus.hasUnpublishedPublicAudio()).isTrue();

        // 3. Compatible READY PUBLISHED PUBLIC audio + PENDING/unready optional PRIVATE dub -> publicPlaybackReady=TRUE + dub pending flag TRUE!
        draftPubTrack.publish(NOW);
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(draftPubTrack, privTrack));
        when(hybridPort.getHybridPackagingStatus(eq(videoId), any())).thenReturn(new HybridPackagingStatusView(
                videoId, 1, true, videoPkgId, UUID.randomUUID(), "PENDING", 0, 3, null, NOW,
                List.of(
                        new AudioTrackPackagingStatusView(pubAudioId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                        new AudioTrackPackagingStatusView(privAudioId, "PRIVATE", "PRIVATE_HLS", 1, false, false, null)
                ),
                true
        ));
        HybridPackagingStatusView pubReadyWithPendingDub = useCase.getHybridPackagingStatus(titleId, entryId);
        assertThat(pubReadyWithPendingDub.publicPlaybackReady()).isTrue();
        assertThat(pubReadyWithPendingDub.publicReadinessReason()).isEqualTo("READY");
        assertThat(pubReadyWithPendingDub.hasPendingOrUnreadyOptionalPrivateAudio()).isTrue();
    }

    @Test
    @DisplayName("UX-03: Retries reconcile identical source hashes without duplicating video or dubs, never reuse modified files, and archive stale original audio on draft replacement")
    void shouldReconcileIdenticalRetriesRejectChangedHashReuseAndArchiveStaleOriginalOnDraftReplace() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingVideoId = UUID.randomUUID();
        UUID existingDubAssetId = UUID.randomUUID();
        UUID existingDubTrackId = UUID.randomUUID();
        String dubHashV1 = "1".repeat(64);
        String dubHashV2 = "2".repeat(64);
        String videoHashV1 = "a".repeat(64);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, existingVideoId, null, 1200L, NOW);
        ScreenEntryAudioTrack existingDubTrack = ScreenEntryAudioTrack.createDraft(
                existingDubTrackId, entryId, existingDubAssetId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng",
                ScreenTrackAccessMode.PRIVATE, false, 1, NOW
        );

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(existingDubTrack));

        // 1. Repeated addDubbedAudioTrack with identical (relativePath, sizeBytes, contentHash) reconciles -> ZERO duplicate!
        when(localPort.probeLocalAudio("dubs/ep01.m4a")).thenReturn(new LocalAudioProbeView(
                "dubs/ep01.m4a", "ep01.m4a", 15_000_000L, "aac", 2, 48000, 1200.0, "vi", false
        ));
        when(localPort.inspectLocalFirstAsset(existingDubAssetId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                existingDubAssetId, "AUDIO", "ACTIVE", "PRIVATE", 1,
                "screen.local-audio:" + entryId, "ep01.m4a", "dubs/ep01.m4a", 15_000_000L, "audio/mp4", dubHashV1
        )));
        when(localPort.computeLocalSourceContentHash("dubs/ep01.m4a")).thenReturn(dubHashV1);
        when(hybridUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                "REUSED_ACTIVE_JOB", UUID.randomUUID(), "PENDING", existingVideoId, 1, null
        ));

        var reconciledDub = ingestUseCase.addDubbedAudioTrack(new ManageScreenEntryLocalFirstIngestUseCase.AddDubbedLocalAudioCommand(
                titleId, entryId, "dubs/ep01.m4a", null, null
        ));
        assertThat(reconciledDub.reconciledExisting()).isTrue();
        assertThat(reconciledDub.audioTrack().id()).isEqualTo(existingDubTrackId);
        verify(localPort, never()).registerLocalAudio(eq("dubs/ep01.m4a"), any(), any());
        verify(tracksUseCase, never()).attachAudioTrack(any(), any(), any(), any(), any(), any(), any(), any(Boolean.class), any(Integer.class));

        // 2. Same path & size, DIFFERENT SHA-256 contentHash (file modified on disk) -> MUST NOT reuse old asset!
        UUID newDubAssetId = UUID.randomUUID();
        when(localPort.computeLocalSourceContentHash("dubs/ep01.m4a")).thenReturn(dubHashV2);
        when(localPort.registerLocalAudio("dubs/ep01.m4a", ScreenTrackAccessMode.PRIVATE, entryId)).thenReturn(new RegisteredLocalMediaView(
                newDubAssetId, 1, "AUDIO", "PRIVATE", "ep01.m4a", "dubs/ep01.m4a", 15_000_000L, dubHashV2, "audio/mp4"
        ));
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, newDubAssetId, ScreenTrackKind.DUBBED,
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL, null, null,
                "vi", "Tập 01 - Lồng tiếng 2", ScreenTrackAccessMode.PRIVATE, false, 2
        )).thenReturn(new ScreenEntryAudioTrackDTO(
                UUID.randomUUID(), entryId, newDubAssetId, ScreenTrackKind.DUBBED, "vi", "Tập 01 - Lồng tiếng 2",
                ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.DRAFT, false, 2, 1L, NOW, NOW
        ));
        var freshDub = ingestUseCase.addDubbedAudioTrack(new ManageScreenEntryLocalFirstIngestUseCase.AddDubbedLocalAudioCommand(
                titleId, entryId, "dubs/ep01.m4a", null, null
        ));
        assertThat(freshDub.reconciledExisting()).isFalse();
        verify(localPort).registerLocalAudio("dubs/ep01.m4a", ScreenTrackAccessMode.PRIVATE, entryId);

        // 3. Lost-response retry of ingestLocalVideo with identical video (path+size+hash) reconciles video without AlreadyAttached error
        when(localPort.probeLocalVideo("ep01.mp4")).thenReturn(new LocalVideoProbeView(
                "ep01.mp4", "ep01.mp4", 2_000_000_000L,
                1920, 1080, 1920, 1080, 1200.0, "h264",
                false, 0, null, 0, 0, null,
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        ));
        when(localPort.inspectLocalFirstAsset(existingVideoId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                existingVideoId, "VIDEO", "ACTIVE", "PRIVATE", 1,
                "screen.local-video:" + entryId, "ep01.mp4", "ep01.mp4", 2_000_000_000L, "video/mp4", videoHashV1
        )));
        when(localPort.computeLocalSourceContentHash("ep01.mp4")).thenReturn(videoHashV1);
        var reconciledVid = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01.mp4", false, null, false, null, null, true, true
        ));
        assertThat(reconciledVid.reconciledExistingVideo()).isTrue();
        assertThat(reconciledVid.videoMediaAssetId()).isEqualTo(existingVideoId);
        verify(localPort, never()).registerLocalVideo(eq("ep01.mp4"), any());

        // 4. Draft video replacement archives old ORIGINAL audio so stale incompatible original audio is NOT kept as public default!
        UUID oldOrigTrackId = UUID.randomUUID();
        UUID oldOrigAssetId = UUID.randomUUID();
        UUID newVideoId = UUID.randomUUID();
        UUID newOrigAssetId = UUID.randomUUID();
        UUID newOrigTrackId = UUID.randomUUID();
        ScreenEntryAudioTrack oldOrigTrack = ScreenEntryAudioTrack.createDraft(
                oldOrigTrackId, entryId, oldOrigAssetId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        oldOrigTrack.publish(NOW);

        // Before replacement: oldOrigTrack is active (embedded in superseded ep01.mp4); after archiveAudioTrack: list returns empty
        when(localPort.inspectLocalFirstAsset(oldOrigAssetId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                oldOrigAssetId, "AUDIO", "ACTIVE", "PUBLIC", 1,
                "screen.local-audio:" + entryId, "ep01.mp4", "ep01.mp4", 2_000_000_000L, "audio/mp4", videoHashV1
        )));
        when(audioRepo.findByScreenEntryId(entryId)).thenReturn(List.of(oldOrigTrack), List.of());
        when(localPort.probeLocalVideo("ep01-v2.mp4")).thenReturn(new LocalVideoProbeView(
                "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L,
                1920, 1080, 1920, 1080, 1210.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        ));
        when(localPort.registerLocalVideo("ep01-v2.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                newVideoId, 1, "VIDEO", "PRIVATE", "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, "b".repeat(64), "video/mp4"
        ));
        when(localPort.registerLocalAudio("ep01-v2.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                newOrigAssetId, 1, "AUDIO", "PUBLIC", "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, "b".repeat(64), "audio/mp4"
        ));
        when(replaceVideo.execute(titleId, entryId, newVideoId, existingVideoId)).thenReturn(ScreenEntryDTO.from(draftEntry));
        ScreenEntryAudioTrackDTO newOrigDto = new ScreenEntryAudioTrackDTO(
                newOrigTrackId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, newVideoId, 1,
                "zh", "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        )).thenReturn(newOrigDto);
        when(tracksUseCase.publishAudioTrack(titleId, entryId, newOrigTrackId)).thenReturn(newOrigDto);

        var replacedRes = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01-v2.mp4", true, existingVideoId, true, null, null, true, true
        ));
        assertThat(replacedRes.reconciledExistingVideo()).isFalse();
        verify(tracksUseCase).archiveAudioTrack(titleId, entryId, oldOrigTrackId);
        verify(tracksUseCase).attachAudioTrack(
                titleId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, newVideoId, 1,
                "zh", "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        );
    }

    @Test
    @DisplayName("Draft replacement recovery: retry after superseded ORIGINAL archival failure reconciles video, finishes stale cleanup, preserves manual tracks, and avoids duplicates")
    void shouldResumeSupersededOriginalAudioArchivalOnRetryPreservingManualTracksAndAvoidingDuplicates() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachVideo = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceVideo = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        com.universe.screen.application.ports.ScreenIncrementalHlsPort incrementalPort =
                mock(com.universe.screen.application.ports.ScreenIncrementalHlsPort.class);
        when(incrementalPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(incrementalPort.requestInitialImmutablePublication(any(), any(), any(), any())).thenAnswer(inv ->
                new com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING",
                        inv.getArgument(0), 1, List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                )
        );

        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localPort, attachVideo, replaceVideo, tracksUseCase, hybridUseCase, incrementalPort
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID oldVideoId = UUID.randomUUID();
        UUID newVideoId = UUID.randomUUID();
        UUID oldOrigAssetId = UUID.randomUUID();
        UUID oldOrigTrackId = UUID.randomUUID();
        UUID manualStandaloneAssetId = UUID.randomUUID();
        UUID manualStandaloneTrackId = UUID.randomUUID();
        UUID manualCloudAssetId = UUID.randomUUID();
        UUID manualCloudTrackId = UUID.randomUUID();
        UUID newOrigAssetId = UUID.randomUUID();
        UUID newOrigTrackId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        String oldVideoHash = "1".repeat(64);
        String newVideoHash = "2".repeat(64);
        String manualAudioHash = "3".repeat(64);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW);
        ScreenEntry draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, oldVideoId, null, 1200L, NOW);

        // Stateful track collection representing live DB state across Attempt 1 -> Attempt 2 -> Attempt 3
        ScreenEntryAudioTrack oldEmbeddedOrig = ScreenEntryAudioTrack.createDraft(
                oldOrigTrackId, entryId, oldOrigAssetId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        oldEmbeddedOrig.publish(NOW);

        ScreenEntryAudioTrack manualStandaloneOrig = ScreenEntryAudioTrack.createDraft(
                manualStandaloneTrackId, entryId, manualStandaloneAssetId, ScreenTrackKind.ORIGINAL, "vi", "Bản master riêng",
                ScreenTrackAccessMode.PUBLIC, false, 1, NOW
        );
        manualStandaloneOrig.publish(NOW);

        ScreenEntryAudioTrack manualCloudOrig = ScreenEntryAudioTrack.createDraft(
                manualCloudTrackId, entryId, manualCloudAssetId, ScreenTrackKind.ORIGINAL, "en", "Cloud Original",
                ScreenTrackAccessMode.PUBLIC, false, 2, NOW
        );

        java.util.List<ScreenEntryAudioTrack> liveTracks = new java.util.ArrayList<>(
                List.of(oldEmbeddedOrig, manualStandaloneOrig, manualCloudOrig)
        );

        when(localPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenAnswer(inv -> Optional.of(draftEntry));
        when(audioRepo.findByScreenEntryId(entryId)).thenAnswer(inv -> List.copyOf(liveTracks));

        when(localPort.probeLocalVideo("ep01-v2.mp4")).thenReturn(new LocalVideoProbeView(
                "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L,
                1920, 1080, 1920, 1080, 1210.0, "h264",
                true, 1, "aac", 2, 48000, "zh",
                List.of(new LocalVideoTierView("1080p", "1080p — 1920x1080", 1920, 1080, 22, 5000)),
                true, null
        ));
        when(localPort.inspectLocalFirstAsset(oldVideoId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                oldVideoId, "VIDEO", "ACTIVE", "PRIVATE", 1,
                "screen.local-video:" + entryId, "ep01.mp4", "ep01.mp4", 2_000_000_000L, "video/mp4", oldVideoHash
        )));
        when(localPort.inspectLocalFirstAsset(newVideoId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                newVideoId, "VIDEO", "ACTIVE", "PRIVATE", 1,
                "screen.local-video:" + entryId, "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, "video/mp4", newVideoHash
        )));
        when(localPort.inspectLocalFirstAsset(oldOrigAssetId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                oldOrigAssetId, "AUDIO", "ACTIVE", "PUBLIC", 1,
                "screen.local-audio:" + entryId, "ep01.mp4", "ep01.mp4", 2_000_000_000L, "audio/mp4", oldVideoHash
        )));
        when(localPort.inspectLocalFirstAsset(manualStandaloneAssetId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                manualStandaloneAssetId, "AUDIO", "ACTIVE", "PUBLIC", 1,
                "screen.local-audio:" + entryId, "manual-ost.m4a", "audio/manual-ost.m4a", 30_000_000L, "audio/mp4", manualAudioHash
        )));
        when(localPort.inspectLocalFirstAsset(manualCloudAssetId)).thenReturn(Optional.empty());
        when(localPort.inspectLocalFirstAsset(newOrigAssetId)).thenReturn(Optional.of(new LocalFirstAssetSnapshot(
                newOrigAssetId, "AUDIO", "ACTIVE", "PUBLIC", 1,
                "screen.local-audio:" + entryId, "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, "audio/mp4", newVideoHash
        )));
        when(localPort.computeLocalSourceContentHash("ep01-v2.mp4")).thenReturn(newVideoHash);

        when(localPort.registerLocalVideo("ep01-v2.mp4", entryId)).thenReturn(new RegisteredLocalMediaView(
                newVideoId, 1, "VIDEO", "PRIVATE", "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, newVideoHash, "video/mp4"
        ));
        when(localPort.registerLocalAudio("ep01-v2.mp4", ScreenTrackAccessMode.PUBLIC, entryId)).thenReturn(new RegisteredLocalMediaView(
                newOrigAssetId, 1, "AUDIO", "PUBLIC", "ep01-v2.mp4", "ep01-v2.mp4", 2_500_000_000L, newVideoHash, "audio/mp4"
        ));

        // Step 2: New video replacement commits to draftEntry
        when(replaceVideo.execute(titleId, entryId, newVideoId, oldVideoId)).thenAnswer(inv -> {
            draftEntry.replaceVideo(newVideoId, NOW);
            return ScreenEntryDTO.from(draftEntry);
        });

        // Step 3: First archival attempt fails transiently; second attempt succeeds and archives oldEmbeddedOrig
        java.util.concurrent.atomic.AtomicInteger archiveCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        when(tracksUseCase.archiveAudioTrack(titleId, entryId, oldOrigTrackId)).thenAnswer(inv -> {
            if (archiveCalls.incrementAndGet() == 1) {
                throw new RuntimeException("Transient lock timeout while archiving old ORIGINAL track");
            }
            oldEmbeddedOrig.archive(NOW);
            return ScreenEntryAudioTrackDTO.fromDomain(oldEmbeddedOrig);
        });

        ScreenEntryAudioTrack newOrigDomainTrack = ScreenEntryAudioTrack.createDraft(
                newOrigTrackId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL, "zh", "Tập 01 - Âm thanh gốc",
                ScreenTrackAccessMode.PUBLIC, true, 0, NOW
        );
        when(tracksUseCase.attachAudioTrack(
                titleId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, newVideoId, 1,
                "zh", "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        )).thenAnswer(inv -> {
            liveTracks.add(newOrigDomainTrack);
            return ScreenEntryAudioTrackDTO.fromDomain(newOrigDomainTrack);
        });
        when(tracksUseCase.publishAudioTrack(titleId, entryId, newOrigTrackId)).thenAnswer(inv -> {
            newOrigDomainTrack.publish(NOW);
            return ScreenEntryAudioTrackDTO.fromDomain(newOrigDomainTrack);
        });
        when(hybridUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(new HybridPackagingRequestOutcomeView(
                "ENQUEUED", jobId, "PENDING", newVideoId, 1, null
        ));

        // ATTEMPT 1: Video replaces cleanly, archival fails -> PARTIAL_INGEST_FAILURE returned truthfully
        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01-v2.mp4", true, oldVideoId, true, null, null, true, true
        )))
                .isInstanceOf(ScreenLocalFirstPartialIngestException.class)
                .satisfies(ex -> {
                    ScreenLocalFirstPartialIngestException pe = (ScreenLocalFirstPartialIngestException) ex;
                    assertThat(pe.getFailedStage()).isEqualTo("ARCHIVE_SUPERSEDED_ORIGINAL_AUDIO");
                    assertThat(pe.isVideoAttached()).isTrue();
                    assertThat(pe.getVideoMediaAssetId()).isEqualTo(newVideoId);
                    assertThat(pe.isOriginalAudioAttached()).isFalse();
                    assertThat(pe.isPackagingEnqueued()).isFalse();
                    assertThat(pe.isRecoverableByRetry()).isTrue();
                });
        assertThat(draftEntry.getVideoMediaAssetId()).isEqualTo(newVideoId);
        assertThat(oldEmbeddedOrig.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);

        // Concurrent/stale expectedCurrentVideoMediaAssetId (oldVideoId) MUST still be rejected fail-closed!
        assertThatThrownBy(() -> ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01-v2.mp4", true, oldVideoId, true, null, null, true, true
        ))).isInstanceOf(com.universe.screen.application.exceptions.ScreenEntryVideoConflictException.class);

        // ATTEMPT 2: Identical retry with refreshed expectedCurrentVideoMediaAssetId = newVideoId
        // Reconciles already-attached video, resumes superseded ORIGINAL archival, attaches new default ORIGINAL audio, and enqueues Hybrid job!
        var retryResult = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01-v2.mp4", true, newVideoId, true, null, null, true, true
        ));
        assertThat(retryResult.reconciledExistingVideo()).isTrue();
        assertThat(retryResult.videoMediaAssetId()).isEqualTo(newVideoId);
        assertThat(retryResult.embeddedOriginalAudioTrack()).isNotNull();
        assertThat(retryResult.embeddedOriginalAudioTrack().id()).isEqualTo(newOrigTrackId);
        assertThat(retryResult.embeddedOriginalAudioTrack().isDefault()).isTrue();
        assertThat(retryResult.embeddedOriginalAudioTrack().publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(retryResult.packagingOutcome()).isNotNull();

        // Superseded embedded ORIGINAL archived; manually managed standalone .m4a and cloud tracks NEVER archived!
        assertThat(oldEmbeddedOrig.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(manualStandaloneOrig.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(manualCloudOrig.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.DRAFT);
        verify(tracksUseCase, never()).archiveAudioTrack(titleId, entryId, manualStandaloneTrackId);
        verify(tracksUseCase, never()).archiveAudioTrack(titleId, entryId, manualCloudTrackId);
        // Video was registered and replaced ONCE total (never duplicated on retry!)
        verify(localPort, org.mockito.Mockito.times(1)).registerLocalVideo("ep01-v2.mp4", entryId);
        verify(replaceVideo, org.mockito.Mockito.times(1)).execute(titleId, entryId, newVideoId, oldVideoId);

        // ATTEMPT 3: Repeated identical retry AFTER recovery completes -> preserves newOrigTrack, zero duplicates!
        var repeatResult = ingestUseCase.ingestLocalVideo(new IngestLocalVideoCommand(
                titleId, entryId, "ep01-v2.mp4", true, newVideoId, true, null, null, true, true
        ));
        assertThat(repeatResult.reconciledExistingVideo()).isTrue();
        assertThat(repeatResult.embeddedOriginalAudioTrack().id()).isEqualTo(newOrigTrackId);
        verify(tracksUseCase, never()).archiveAudioTrack(titleId, entryId, newOrigTrackId);
        verify(tracksUseCase, org.mockito.Mockito.times(1)).attachAudioTrack(
                titleId, entryId, newOrigAssetId, ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, newVideoId, 1,
                "zh", "Tập 01 - Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0
        );
    }
}
