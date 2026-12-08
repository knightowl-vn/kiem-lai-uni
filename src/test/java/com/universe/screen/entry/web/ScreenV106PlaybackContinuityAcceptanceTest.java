package com.universe.screen.entry.web;

import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort.EntitledAudioTrackInput;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackEntitlementPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-D1 Playback Continuity Across Staged Replacement Cutover Acceptance Tests (PB-01..PB-10)")
class ScreenV106PlaybackContinuityAcceptanceTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

    @Mock
    private ScreenTitleRepositoryPort titleRepository;
    @Mock
    private ScreenEntryRepositoryPort entryRepository;
    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Mock
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Mock
    private ScreenTrackEntitlementPort entitlementPort;
    @Mock
    private ScreenHybridPlaybackPort hybridPlaybackPort;
    @Mock
    private ScreenTrackMediaContractPort trackMediaContractPort;

    private MockMvc mockMvc;

    private UUID titleId;
    private UUID entryId;
    private UUID oldVideoId;
    private UUID newVideoId;
    private UUID oldOrigAudioId;
    private UUID newOrigAudioId;
    private UUID preservedDubAudioId;
    private UUID publishedSubAssetId;
    private UUID draftSubAssetId;

    private ScreenTitle publishedTitle;
    private ScreenEntry liveEntry;
    private ScreenEntryAudioTrack oldOrigTrack;
    private ScreenEntryAudioTrack newOrigTrack;
    private ScreenEntryAudioTrack preservedDubTrack;
    private ScreenEntrySubtitle publishedSub;
    private ScreenEntrySubtitle draftSub;

    @BeforeEach
    void setUp() {
        GetScreenHybridPlaybackUseCase useCase = new GetScreenHybridPlaybackUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                entitlementPort,
                hybridPlaybackPort,
                trackMediaContractPort
        );
        mockMvc = MockMvcBuilders.standaloneSetup(new ScreenHybridPlaybackController(useCase)).build();

        titleId = UUID.randomUUID();
        entryId = UUID.randomUUID();
        oldVideoId = UUID.randomUUID();
        newVideoId = UUID.randomUUID();
        oldOrigAudioId = UUID.randomUUID();
        newOrigAudioId = UUID.randomUUID();
        preservedDubAudioId = UUID.randomUUID();
        publishedSubAssetId = UUID.randomUUID();
        draftSubAssetId = UUID.randomUUID();

        publishedTitle = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        publishedTitle.publish(T0);

        liveEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", oldVideoId, null, 1200L, T0
        );
        liveEntry.publish(T0);

        oldOrigTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, oldOrigAudioId, ScreenTrackKind.ORIGINAL,
                "zh", "Tập 01 - Âm thanh gốc (cũ)", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );
        oldOrigTrack.publish(T0);

        newOrigTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, newOrigAudioId, ScreenTrackKind.ORIGINAL,
                "zh", "Tập 01 - Âm thanh gốc (mới)", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );
        newOrigTrack.publish(T0);

        preservedDubTrack = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, preservedDubAudioId, ScreenTrackKind.DUBBED,
                "vi", "Tập 01 - Lồng tiếng", ScreenTrackAccessMode.PRIVATE, false, 1, T0
        );
        preservedDubTrack.publish(T0);

        publishedSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, publishedSubAssetId,
                "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );
        publishedSub.publish(T0);

        draftSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, draftSubAssetId,
                "en", "English (Draft)", ScreenTrackAccessMode.PUBLIC, false, 1, T0
        );

        when(hybridPlaybackPort.isHybridPlaybackEnabled()).thenReturn(true);
        when(entryRepository.findPublishedById(entryId)).thenReturn(Optional.of(liveEntry));
        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(publishedTitle));
        when(trackMediaContractPort.supportsBatchActiveAssetVersionLookup()).thenReturn(true);
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of(publishedSub, draftSub));
    }

    @Test
    @DisplayName("PB-01..PB-09: Pre-cutover serves old source, post-cutover serves new source + preserved subtitles, stale expectedSource returns 409, and no-store headers always set")
    void playbackContinuityBeforeAndAfterManualCutoverWithSourceIdentityPinning() throws Exception {
        // --- Phase 1: Pre-cutover (candidate is STAGED/PACKAGING/READY_FOR_CUTOVER; live entry still points to oldVideoId) ---
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(oldOrigTrack, preservedDubTrack));
        when(entitlementPort.evaluateAudioTrackAccess(eq(publishedTitle), eq(liveEntry), eq(oldOrigTrack), any()))
                .thenReturn(ScreenTrackEntitlementDecision.PUBLIC);
        when(entitlementPort.evaluateAudioTrackAccess(eq(publishedTitle), eq(liveEntry), eq(preservedDubTrack), any()))
                .thenReturn(ScreenTrackEntitlementDecision.DENIED);
        when(entitlementPort.evaluateSubtitleAccess(eq(publishedTitle), eq(liveEntry), eq(publishedSub), any()))
                .thenReturn(ScreenTrackEntitlementDecision.PUBLIC);
        when(entitlementPort.evaluateSubtitleAccess(eq(publishedTitle), eq(liveEntry), eq(draftSub), any()))
                .thenReturn(ScreenTrackEntitlementDecision.DENIED);

        when(trackMediaContractPort.findActiveAssetVersion(oldVideoId, "VIDEO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(oldVideoId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersions(any(), eq("AUDIO")))
                .thenReturn(Map.of(oldOrigAudioId, new ActiveAssetVersionInfo(oldOrigAudioId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersions(any(), eq("DOCUMENT")))
                .thenReturn(Map.of(publishedSubAssetId, new ActiveAssetVersionInfo(publishedSubAssetId, 1, true)));

        when(hybridPlaybackPort.evaluatePlaybackReadiness(eq(entryId), eq(oldVideoId), eq(1), anyList()))
                .thenReturn(true);
        when(hybridPlaybackPort.composeAuthorizedMasterPlaylist(eq(entryId), eq(oldVideoId), eq(1), any(), anyList(), any()))
                .thenReturn(Optional.of("#EXTM3U\n# old-video-playlist\n"));

        String oldSourceIdentity = "hls:" + oldVideoId + ":v1";

        mockMvc.perform(get("/api/screen/entries/{entryId}/hybrid-playback-config", entryId))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(jsonPath("$.sourceIdentity", is(oldSourceIdentity)))
                .andExpect(jsonPath("$.subtitles", hasSize(1)))
                .andExpect(jsonPath("$.subtitles[0].languageCode", is("vi")))
                .andExpect(jsonPath("$.subtitles[0].url", is("/media/assets/" + publishedSubAssetId + "/content")));

        mockMvc.perform(get("/api/screen/entries/{entryId}/playback-manifest.m3u8", entryId)
                        .param("expectedSource", oldSourceIdentity))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(ScreenHybridPlaybackController.SOURCE_IDENTITY_HEADER, oldSourceIdentity))
                .andExpect(content().string(containsString("old-video-playlist")));

        // --- Phase 2: Post-cutover (entry atomically switched to newVideoId; old original audio archived; new original audio published; preserved dub incompatible with newVideoId) ---
        liveEntry.replaceVideo(newVideoId, T0.plusSeconds(60));
        oldOrigTrack.archive(T0.plusSeconds(60));

        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(oldOrigTrack, newOrigTrack, preservedDubTrack));
        when(entitlementPort.evaluateAudioTrackAccess(eq(publishedTitle), eq(liveEntry), eq(oldOrigTrack), any()))
                .thenReturn(ScreenTrackEntitlementDecision.DENIED);
        when(entitlementPort.evaluateAudioTrackAccess(eq(publishedTitle), eq(liveEntry), eq(newOrigTrack), any()))
                .thenReturn(ScreenTrackEntitlementDecision.PUBLIC);

        when(trackMediaContractPort.findActiveAssetVersion(newVideoId, "VIDEO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(newVideoId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersions(any(), eq("AUDIO")))
                .thenReturn(Map.of(newOrigAudioId, new ActiveAssetVersionInfo(newOrigAudioId, 1, true)));

        when(hybridPlaybackPort.evaluatePlaybackReadiness(eq(entryId), eq(newVideoId), eq(1), anyList()))
                .thenReturn(true);
        when(hybridPlaybackPort.composeAuthorizedMasterPlaylist(eq(entryId), eq(newVideoId), eq(1), any(), anyList(), any()))
                .thenAnswer(inv -> {
                    List<EntitledAudioTrackInput> tracks = inv.getArgument(4);
                    // Only newOrigTrack is included (archived oldOrigTrack & unentitled/incompatible preservedDubTrack excluded)
                    boolean hasOnlyNewOrig = tracks.size() == 1 && newOrigAudioId.equals(tracks.get(0).audioMediaAssetId());
                    return hasOnlyNewOrig
                            ? Optional.of("#EXTM3U\n# new-video-playlist\n")
                            : Optional.empty();
                });

        String newSourceIdentity = "hls:" + newVideoId + ":v1";

        // Stale viewer requesting old expectedSource receives 409 Conflict with updated X-Screen-Source-Identity & private, no-store
        mockMvc.perform(get("/api/screen/entries/{entryId}/playback-manifest.m3u8", entryId)
                        .param("expectedSource", oldSourceIdentity))
                .andExpect(status().isConflict())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(ScreenHybridPlaybackController.SOURCE_IDENTITY_HEADER, newSourceIdentity));

        // Fresh viewer requesting config gets newSourceIdentity + preserved published subtitle (draft still hidden)
        mockMvc.perform(get("/api/screen/entries/{entryId}/hybrid-playback-config", entryId))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(jsonPath("$.sourceIdentity", is(newSourceIdentity)))
                .andExpect(jsonPath("$.subtitles", hasSize(1)))
                .andExpect(jsonPath("$.subtitles[0].url", is("/media/assets/" + publishedSubAssetId + "/content")));

        // Matching new expectedSource serves 200 OK with new master playlist
        mockMvc.perform(get("/api/screen/entries/{entryId}/playback-manifest.m3u8", entryId)
                        .param("expectedSource", newSourceIdentity))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(ScreenHybridPlaybackController.SOURCE_IDENTITY_HEADER, newSourceIdentity))
                .andExpect(content().string(containsString("new-video-playlist")));

        // Archived entry fails closed with 404 + private, no-store
        liveEntry.archive(T0.plusSeconds(120));
        when(entryRepository.findPublishedById(entryId)).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/screen/entries/{entryId}/hybrid-playback-config", entryId))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"));
    }
}
