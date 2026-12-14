package com.universe.screen.application.usecase;

import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaContract.MediaAssetCurrentPlaybackMetadataDTO;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.screen.application.dto.PublicScreenEntryDTO;
import com.universe.screen.application.dto.PublicScreenTitleDetailDTO;
import com.universe.screen.application.dto.PublicScreenWatchDTO;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseMembershipRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseRepositoryPort;
import com.universe.screen.application.ports.ScreenStageImageDeliveryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackEntitlementPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenVideoDeliveryPort;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchItemDTO;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenFranchise;
import com.universe.screen.domain.ScreenFranchiseMembership;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.entry.web.ScreenHybridPlaybackController;
import com.universe.screen.infrastructure.media.ScreenHybridPlaybackAdapter;
import com.universe.screen.infrastructure.media.ScreenTrackMediaContractAdapter;
import com.universe.screen.infrastructure.media.ScreenVideoDeliveryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ScreenCp03ReadPathOptimizationTest {

    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");

    @Test
    @DisplayName("AUD-16B: Watch use case avoids duplicate episode list query, batches subtitle lookups, and sets public-only SSR hybridBootstrapManifestUrl")
    void watchUseCaseEliminatesDuplicateQueriesAndSetsSafeHybridBootstrap() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenVideoDeliveryPort videoDeliveryPort = mock(ScreenVideoDeliveryPort.class);
        ScreenStageImageDeliveryPort imagePort = (id, width) -> Optional.empty();
        ScreenEntrySubtitleRepositoryPort subtitleRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
        ScreenTrackMediaContractPort trackMediaPort = mock(ScreenTrackMediaContractPort.class);
        GetScreenHybridPlaybackUseCase hybridUseCase = mock(GetScreenHybridPlaybackUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.randomUUID();
        UUID ep2Id = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID subAsset1 = UUID.randomUUID();
        UUID subAsset2 = UUID.randomUUID();

        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai", "Kiếm Lai", null, "Mô tả",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW, 26
        );
        ScreenEntry ep1 = new ScreenEntry(ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, videoId, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep2 = new ScreenEntry(ep2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null, UUID.randomUUID(), null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);

        when(titleRepo.findPublishedBySlug("kiem-lai")).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedByTitleIdAndSlug(titleId, "tap-1")).thenReturn(Optional.of(ep1));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(ep1, ep2));
        when(videoDeliveryPort.resolvePlaybackDelivery(videoId)).thenReturn(Optional.empty());
        when(hybridUseCase.getPlaybackConfigForLoadedEntry(title, ep1, null)).thenReturn(
                Optional.of(new GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView(
                        true,
                        "/api/screen/entries/" + ep1Id + "/playback-manifest.m3u8",
                        null,
                        List.of(
                                new GetScreenHybridPlaybackUseCase.SubtitleView(UUID.randomUUID(), "vi", "Tiếng Việt", true, "/api/screen/subtitles/1.vtt"),
                                new GetScreenHybridPlaybackUseCase.SubtitleView(UUID.randomUUID(), "en", "English", false, "/api/screen/subtitles/2.vtt")
                        ),
                        "hls:" + videoId + ":v1"
                ))
        );

        GetPublicScreenWatchUseCase watchUseCase = new GetPublicScreenWatchUseCase(
                titleRepo, entryRepo, videoDeliveryPort, imagePort, subtitleRepo, trackMediaPort, hybridUseCase
        );

        PublicScreenWatchDTO dto = watchUseCase.execute("kiem-lai", "tap-1");

        // Zero duplicate findPublishedEpisodesByTitleId call; next episode derived in-memory!
        verify(entryRepo, never()).findPublishedEpisodesByTitleId(any());
        verify(subtitleRepo, never()).findByScreenEntryId(any());
        assertThat(dto.nextEntry()).isNotNull();
        assertThat(dto.nextEntry().id()).isEqualTo(ep2Id);
        assertThat(dto.isPlayable()).isTrue();
        assertThat(dto.videoDeliveryUrl()).isNull();
        assertThat(dto.hybridBootstrapManifestUrl()).isEqualTo(
                "/api/screen/entries/" + ep1Id + "/playback-manifest.m3u8?expectedSource="
                        + URLEncoder.encode("hls:" + videoId + ":v1", StandardCharsets.UTF_8)
        );
        assertThat(dto.videoProgressKey()).isEqualTo("hls:" + videoId + ":v1");
        assertThat(dto.subtitles()).hasSize(2);

        // When tokenRenewalUrl is non-null (user-specific), SSR bootstrap MUST stay null
        when(hybridUseCase.getPlaybackConfigForLoadedEntry(title, ep1, null)).thenReturn(
                Optional.of(new GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView(
                        true,
                        "/api/screen/entries/" + ep1Id + "/playback-manifest.m3u8",
                        "/api/screen/entries/" + ep1Id + "/private-token",
                        List.of(),
                        "hls:" + videoId + ":v1",
                        true
                ))
        );
        PublicScreenWatchDTO privateDto = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(privateDto.hybridBootstrapManifestUrl()).isNull();

        // CP03-R2: Even when anonymous tokenRenewalUrl is null, published PRIVATE audio tracks disable SSR bootstrap
        // so authenticated viewers are never suppressed from fetching personalized /hybrid-playback-config!
        when(hybridUseCase.getPlaybackConfigForLoadedEntry(title, ep1, null)).thenReturn(
                Optional.of(new GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView(
                        true,
                        "/api/screen/entries/" + ep1Id + "/playback-manifest.m3u8",
                        null,
                        List.of(),
                        "hls:" + videoId + ":v1",
                        true
                ))
        );
        PublicScreenWatchDTO hasPrivateTracksDto = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(hasPrivateTracksDto.hybridBootstrapManifestUrl()).isNull();

        // Lightweight redirect check makes ONLY 2 repository lookups and zero media/hybrid calls
        watchUseCase.verifyPublishedEntryExists("kiem-lai", "tap-1");
        verify(titleRepo, times(4)).findPublishedBySlug("kiem-lai");
        verify(entryRepo, times(4)).findPublishedByTitleIdAndSlug(titleId, "tap-1");
        verify(videoDeliveryPort, times(3)).resolvePlaybackDelivery(any());

        // Fallback subtitle batch lookup when hybrid disabled uses 1 batch call instead of N per-subtitle calls
        when(hybridUseCase.getPlaybackConfigForLoadedEntry(title, ep1, null)).thenReturn(Optional.empty());
        ScreenEntrySubtitle sub1 = ScreenEntrySubtitle.rehydrate(UUID.randomUUID(), ep1Id, subAsset1, "vi", "Tiếng Việt", "WEBVTT", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, NOW, NOW);
        ScreenEntrySubtitle sub2 = ScreenEntrySubtitle.rehydrate(UUID.randomUUID(), ep1Id, subAsset2, "en", "English", "WEBVTT", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, false, 1, NOW, NOW);
        when(subtitleRepo.findByScreenEntryId(ep1Id)).thenReturn(List.of(sub1, sub2));
        when(trackMediaPort.supportsBatchActiveAssetVersionLookup()).thenReturn(true);
        when(trackMediaPort.findActiveAssetVersions(anyCollection(), eq("DOCUMENT")))
                .thenReturn(Map.of(
                        subAsset1, new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(subAsset1, 1, true),
                        subAsset2, new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(subAsset2, 1, true)
                ));

        PublicScreenWatchDTO fallbackDto = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(fallbackDto.subtitles()).hasSize(2);
        verify(trackMediaPort, times(1)).findActiveAssetVersions(anyCollection(), eq("DOCUMENT"));
        verify(trackMediaPort, never()).findActiveAssetVersion(any(), any());
    }

    @Test
    @DisplayName("AUD-25: Title Detail recognizes HLS-only playability, preserves MAX(number) gap semantics without extra query, and batches multi-franchise lookups")
    void titleDetailRecognizesHlsOnlyPlayabilityPreservesMaxGapAndBatchesFranchises() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenFranchiseMembershipRepositoryPort membershipRepo = mock(ScreenFranchiseMembershipRepositoryPort.class);
        ScreenFranchiseRepositoryPort franchiseRepo = mock(ScreenFranchiseRepositoryPort.class);
        ScreenVideoDeliveryPort videoDeliveryPort = mock(ScreenVideoDeliveryPort.class);
        ScreenStageImageDeliveryPort imagePort = (id, width) -> Optional.empty();
        GetScreenHybridPlaybackUseCase hybridUseCase = mock(GetScreenHybridPlaybackUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai-hls", "Kiếm Lai HLS", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW, 26
        );

        // Gaps in episode numbering: #1 and #12 -> MAX must be 12 (NOT count=2!)
        ScreenEntry ep1 = new ScreenEntry(UUID.randomUUID(), titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, videoId, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep12 = new ScreenEntry(UUID.randomUUID(), titleId, "tap-12", ScreenEntryType.EPISODE, 12, "Tập 12", null, UUID.randomUUID(), null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);

        UUID f1Id = UUID.randomUUID();
        UUID f2Id = UUID.randomUUID();
        ScreenFranchise f1 = new ScreenFranchise(f1Id, "f-one", "Franchise 1");
        ScreenFranchise f2 = new ScreenFranchise(f2Id, "f-two", "Franchise 2");
        ScreenFranchiseMembership m1 = new ScreenFranchiseMembership(UUID.randomUUID(), f1Id, titleId, 0);
        ScreenFranchiseMembership m2 = new ScreenFranchiseMembership(UUID.randomUUID(), f2Id, titleId, 1);

        when(titleRepo.findPublishedBySlug("kiem-lai-hls")).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(ep12, ep1));
        when(videoDeliveryPort.resolvePlaybackDelivery(videoId)).thenReturn(Optional.empty());
        when(hybridUseCase.isPublicPlaybackReadyForLoadedEntry(title, ep1)).thenReturn(true);

        when(membershipRepo.findByTitleId(titleId)).thenReturn(List.of(m1, m2));
        when(franchiseRepo.supportsBatchFindByIds()).thenReturn(true);
        when(franchiseRepo.findByIds(List.of(f1Id, f2Id))).thenReturn(Map.of(f1Id, f1, f2Id, f2));
        when(titleRepo.supportsBatchFindPublishedByFranchiseIds()).thenReturn(true);
        when(titleRepo.findPublishedByFranchiseIds(List.of(f1Id, f2Id))).thenReturn(Map.of(
                f1Id, List.of(title),
                f2Id, List.of(title)
        ));

        GetPublicScreenTitleDetailUseCase useCase = new GetPublicScreenTitleDetailUseCase(
                titleRepo, entryRepo, membershipRepo, franchiseRepo, videoDeliveryPort, imagePort, hybridUseCase
        );

        PublicScreenTitleDetailDTO readyResult = useCase.execute("kiem-lai-hls");

        // 1. MAX(number) gap semantics preserved without calling findLatestPublishedEpisodeNumberByTitleId
        assertThat(readyResult.latestPublishedEpisodeNumber()).isEqualTo(12);
        verify(entryRepo, never()).findLatestPublishedEpisodeNumberByTitleId(any());

        // 2. HLS-only READY default entry is playable=true
        assertThat(readyResult.entries().get(0).hasPlayableVideo()).isTrue();

        // 3. Multi-franchise navigation batched into 2 calls (0 per-franchise N+1 lookups) preserving order
        assertThat(readyResult.franchises()).hasSize(2);
        assertThat(readyResult.franchises().get(0).id()).isEqualTo(f1Id);
        assertThat(readyResult.franchises().get(1).id()).isEqualTo(f2Id);
        verify(franchiseRepo, times(1)).findByIds(List.of(f1Id, f2Id));
        verify(franchiseRepo, never()).findById(any());
        verify(titleRepo, times(1)).findPublishedByFranchiseIds(List.of(f1Id, f2Id));
        verify(titleRepo, never()).findPublishedByFranchiseId(any());

        // 4. Unready or PRIVATE-only HLS entry returns playable=false
        when(hybridUseCase.isPublicPlaybackReadyForLoadedEntry(title, ep1)).thenReturn(false);
        PublicScreenTitleDetailDTO unreadyResult = useCase.execute("kiem-lai-hls");
        assertThat(unreadyResult.entries().get(0).hasPlayableVideo()).isFalse();
    }

    @Test
    @DisplayName("AUD-25: ScreenTitleSearchItemDTO serves w300 poster variant with /content fallback and safe null handling")
    void searchItemDtoUsesW300PosterVariant() {
        UUID posterId = UUID.randomUUID();
        ScreenTitleSearchItemDTO withPoster = new ScreenTitleSearchItemDTO(
                UUID.randomUUID(), "Kiếm Lai", "剑来", "kiem-lai",
                "/screen/kiem-lai", "SERIES", "ANIMATION_3D", 2024, posterId, NOW
        );
        assertThat(withPoster.displayPosterUrl()).isEqualTo("/media/assets/" + posterId + "/variants/w300");
        assertThat(withPoster.fallbackPosterUrl()).isEqualTo("/media/assets/" + posterId + "/content");

        ScreenTitleSearchItemDTO withoutPoster = new ScreenTitleSearchItemDTO(
                UUID.randomUUID(), "Kiếm Lai", null, "kiem-lai",
                "/screen/kiem-lai", "FEATURE", "LIVE_ACTION", 2025, null, NOW
        );
        assertThat(withoutPoster.displayPosterUrl()).isNull();
        assertThat(withoutPoster.fallbackPosterUrl()).isNull();
    }

    @Test
    @DisplayName("CP03-R2: ScreenHybridPlaybackController returns 200 + X-Screen-Source-Identity on match/omitted and fails closed with 409 Conflict on expectedSource mismatch")
    void manifestEndpointEnforcesExpectedSourceIdentityPinning() {
        GetScreenHybridPlaybackUseCase hybridUseCase = mock(GetScreenHybridPlaybackUseCase.class);
        ScreenHybridPlaybackController controller = new ScreenHybridPlaybackController(hybridUseCase);
        UUID entryId = UUID.randomUUID();
        String authoritativeSource = "hls:" + UUID.randomUUID() + ":v2";

        when(hybridUseCase.getAuthorizedMasterPlaylistWithSourceIdentity(entryId, null))
                .thenReturn(Optional.of(new GetScreenHybridPlaybackUseCase.AuthorizedMasterPlaylistView(
                        "#EXTM3U\n#EXT-X-VERSION:6\n",
                        authoritativeSource
                )));

        // 1. Matching expectedSource -> 200 OK with X-Screen-Source-Identity
        ResponseEntity<String> matched = controller.getPlaybackManifest(entryId, authoritativeSource, null);
        assertThat(matched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(matched.getHeaders().getFirst(ScreenHybridPlaybackController.SOURCE_IDENTITY_HEADER))
                .isEqualTo(authoritativeSource);
        assertThat(matched.getBody()).contains("#EXTM3U");

        // 2. Mismatched stale SSR expectedSource -> 409 Conflict with zero playlist body
        ResponseEntity<String> conflict = controller.getPlaybackManifest(entryId, "hls:stale-asset:v1", null);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getHeaders().getFirst(ScreenHybridPlaybackController.SOURCE_IDENTITY_HEADER))
                .isEqualTo(authoritativeSource);
        assertThat(conflict.getBody()).isNull();

        // 3. Omitted expectedSource -> backward compatible 200 OK
        ResponseEntity<String> unpinned = controller.getPlaybackManifest(entryId, null, null);
        assertThat(unpinned.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(unpinned.getBody()).contains("#EXTM3U");
    }

    @Test
    @DisplayName("CP03-R3: Public Title Detail truthfully evaluates playability across ALL entries (default + non-default HLS, unready, PRIVATE-only, MP4, empty, incompatible) in bounded O(1) batched queries")
    void titleDetailTruthfullyResolvesAllEntriesPlayabilityWithoutNPlusOne() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenFranchiseMembershipRepositoryPort membershipRepo = mock(ScreenFranchiseMembershipRepositoryPort.class);
        ScreenFranchiseRepositoryPort franchiseRepo = mock(ScreenFranchiseRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenEntrySubtitleRepositoryPort subtitleRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
        ScreenTrackEntitlementPort entitlementPort = mock(ScreenTrackEntitlementPort.class);
        MediaContract mediaContract = mock(MediaContract.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(
                MediaHlsTrackPackagePort.class,
                withSettings().extraInterfaces(MediaHlsTrackPackageBatchReadPort.class)
        );
        MediaHlsTrackPackageBatchReadPort batchPkgPort = (MediaHlsTrackPackageBatchReadPort) trackPkgPort;

        UUID titleId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai-series", "Kiếm Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW, 26
        );

        // 7 distinct entries covering every CP03-R3 acceptance scenario:
        UUID ep1Id = UUID.fromString("00000000-0000-0000-0000-000000000001"); // Default READY HLS-only -> TRUE
        UUID ep2Id = UUID.fromString("00000000-0000-0000-0000-000000000002"); // Non-default READY HLS-only -> TRUE
        UUID ep3Id = UUID.fromString("00000000-0000-0000-0000-000000000003"); // Non-default UNREADY HLS-only -> FALSE
        UUID ep4Id = UUID.fromString("00000000-0000-0000-0000-000000000004"); // PRIVATE-only audio -> FALSE
        UUID ep5Id = UUID.fromString("00000000-0000-0000-0000-000000000005"); // Playable progressive MP4 -> TRUE
        UUID ep6Id = UUID.fromString("00000000-0000-0000-0000-000000000006"); // Published entry with NO video -> FALSE
        UUID ep7Id = UUID.fromString("00000000-0000-0000-0000-000000000007"); // Incompatible audio targetVideoPackageId -> FALSE

        UUID v1 = UUID.randomUUID(), a1 = UUID.randomUUID();
        UUID v2 = UUID.randomUUID(), a2 = UUID.randomUUID();
        UUID v3 = UUID.randomUUID(), a3 = UUID.randomUUID();
        UUID v4 = UUID.randomUUID(), a4 = UUID.randomUUID();
        UUID v5Mp4 = UUID.randomUUID();
        UUID v7 = UUID.randomUUID(), a7 = UUID.randomUUID();

        ScreenEntry ep1 = new ScreenEntry(ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, v1, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep2 = new ScreenEntry(ep2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null, v2, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep3 = new ScreenEntry(ep3Id, titleId, "tap-3", ScreenEntryType.EPISODE, 3, "Tập 3", null, v3, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep4 = new ScreenEntry(ep4Id, titleId, "tap-4", ScreenEntryType.EPISODE, 4, "Tập 4", null, v4, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep5 = new ScreenEntry(ep5Id, titleId, "tap-5", ScreenEntryType.EPISODE, 5, "Tập 5", null, v5Mp4, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep6 = new ScreenEntry(ep6Id, titleId, "tap-6", ScreenEntryType.EPISODE, 6, "Tập 6", null, null, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);
        ScreenEntry ep7 = new ScreenEntry(ep7Id, titleId, "tap-7", ScreenEntryType.EPISODE, 7, "Tập 7", null, v7, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW);

        when(titleRepo.findPublishedBySlug("kiem-lai-series")).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(ep7, ep6, ep5, ep4, ep3, ep2, ep1));
        when(membershipRepo.findByTitleId(titleId)).thenReturn(List.of());

        ScreenEntryAudioTrack t1 = ScreenEntryAudioTrack.rehydrate(UUID.randomUUID(), ep1Id, a1, ScreenTrackKind.ORIGINAL, "zh", "Gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW);
        ScreenEntryAudioTrack t2 = ScreenEntryAudioTrack.rehydrate(UUID.randomUUID(), ep2Id, a2, ScreenTrackKind.ORIGINAL, "zh", "Gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW);
        ScreenEntryAudioTrack t3 = ScreenEntryAudioTrack.rehydrate(UUID.randomUUID(), ep3Id, a3, ScreenTrackKind.ORIGINAL, "zh", "Gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW);
        ScreenEntryAudioTrack t4Priv = ScreenEntryAudioTrack.rehydrate(UUID.randomUUID(), ep4Id, a4, ScreenTrackKind.DUBBED, "vi", "Lồng tiếng", ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.PUBLISHED, false, 1, 1L, NOW, NOW);
        ScreenEntryAudioTrack t7 = ScreenEntryAudioTrack.rehydrate(UUID.randomUUID(), ep7Id, a7, ScreenTrackKind.ORIGINAL, "zh", "Gốc", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED, true, 0, 1L, NOW, NOW);

        when(audioRepo.findByScreenEntryIdIn(anyCollection())).thenReturn(List.of(t1, t2, t3, t4Priv, t7));
        when(entitlementPort.evaluateAudioTrackAccess(eq(title), any(), any(), eq(null))).thenAnswer(inv -> {
            ScreenEntryAudioTrack tr = inv.getArgument(2);
            return tr.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                    ? ScreenTrackEntitlementDecision.PUBLIC
                    : ScreenTrackEntitlementDecision.DENIED;
        });

        Map<UUID, MediaAssetCurrentPlaybackMetadataDTO> allMediaMeta = Map.ofEntries(
                Map.entry(v1, new MediaAssetCurrentPlaybackMetadataDTO(v1, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE, 1, "video/mp4", true)),
                Map.entry(v2, new MediaAssetCurrentPlaybackMetadataDTO(v2, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE, 1, "video/mp4", true)),
                Map.entry(v3, new MediaAssetCurrentPlaybackMetadataDTO(v3, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE, 1, "video/mp4", true)),
                Map.entry(v4, new MediaAssetCurrentPlaybackMetadataDTO(v4, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE, 1, "video/mp4", true)),
                Map.entry(v5Mp4, new MediaAssetCurrentPlaybackMetadataDTO(v5Mp4, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PUBLIC, 1, "video/mp4", false)),
                Map.entry(v7, new MediaAssetCurrentPlaybackMetadataDTO(v7, MediaTypeDTO.VIDEO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PRIVATE, 1, "video/mp4", true)),
                Map.entry(a1, new MediaAssetCurrentPlaybackMetadataDTO(a1, MediaTypeDTO.AUDIO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PUBLIC, 1, "audio/mp4", true)),
                Map.entry(a2, new MediaAssetCurrentPlaybackMetadataDTO(a2, MediaTypeDTO.AUDIO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PUBLIC, 1, "audio/mp4", true)),
                Map.entry(a3, new MediaAssetCurrentPlaybackMetadataDTO(a3, MediaTypeDTO.AUDIO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PUBLIC, 1, "audio/mp4", true)),
                Map.entry(a7, new MediaAssetCurrentPlaybackMetadataDTO(a7, MediaTypeDTO.AUDIO, MediaAssetStatusDTO.ACTIVE, MediaVisibilityDTO.PUBLIC, 1, "audio/mp4", true))
        );
        when(mediaContract.supportsBatchCurrentMetadataLookup()).thenReturn(true);
        when(mediaContract.getAssetsCurrentPlaybackMetadata(anyCollection())).thenAnswer(inv -> {
            Collection<UUID> ids = inv.getArgument(0);
            Map<UUID, MediaAssetCurrentPlaybackMetadataDTO> sub = new java.util.LinkedHashMap<>();
            for (UUID id : ids) {
                if (allMediaMeta.containsKey(id)) {
                    sub.put(id, allMediaMeta.get(id));
                }
            }
            return sub;
        });

        UUID v1PkgId = UUID.randomUUID();
        UUID v2PkgId = UUID.randomUUID();
        UUID v7PkgId = UUID.randomUUID();
        UUID unrelatedVideoPkgId = UUID.randomUUID();
        String renditionsJson = "[{\"tier\":\"1080p\",\"playlist\":\"1080p/playlist.m3u8\",\"resolution\":\"1920x1080\",\"bandwidth\":5000000}]";

        when(batchPkgPort.findReadyPackagesByAssetIds(anyCollection(), eq(HlsPackageMode.VIDEO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS)))
                .thenReturn(List.of(
                        readyPkg(v1PkgId, v1, 1, HlsPackageMode.VIDEO_ONLY, null, renditionsJson),
                        readyPkg(v2PkgId, v2, 1, HlsPackageMode.VIDEO_ONLY, null, renditionsJson),
                        readyPkg(v7PkgId, v7, 1, HlsPackageMode.VIDEO_ONLY, null, renditionsJson)
                        // v3 intentionally missing (unready)
                ));
        when(batchPkgPort.findReadyPackagesByAssetIds(anyCollection(), eq(HlsPackageMode.AUDIO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS)))
                .thenReturn(List.of(
                        readyPkg(UUID.randomUUID(), a1, 1, HlsPackageMode.AUDIO_ONLY, v1PkgId, null),
                        readyPkg(UUID.randomUUID(), a2, 1, HlsPackageMode.AUDIO_ONLY, v2PkgId, null),
                        readyPkg(UUID.randomUUID(), a7, 1, HlsPackageMode.AUDIO_ONLY, unrelatedVideoPkgId, null) // incompatible targetVideoPackageId!
                ));

        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://cdn.example.com");
        MediaHlsPlaybackContractService playbackService = new MediaHlsPlaybackContractService(
                playbackProps, trackPkgPort, mock(HlsPlaybackTokenService.class)
        );
        GetScreenHybridPlaybackUseCase realHybridUseCase = new GetScreenHybridPlaybackUseCase(
                titleRepo, entryRepo, audioRepo, subtitleRepo, entitlementPort,
                new ScreenHybridPlaybackAdapter(playbackService),
                new ScreenTrackMediaContractAdapter(mediaContract)
        );
        ScreenVideoDeliveryAdapter realVideoDeliveryAdapter = new ScreenVideoDeliveryAdapter(mediaContract);

        GetPublicScreenTitleDetailUseCase realTitleDetailUseCase = new GetPublicScreenTitleDetailUseCase(
                titleRepo, entryRepo, membershipRepo, franchiseRepo,
                realVideoDeliveryAdapter, (id, width) -> Optional.empty(), realHybridUseCase
        );

        PublicScreenTitleDetailDTO dto = realTitleDetailUseCase.execute("kiem-lai-series");

        Map<UUID, Boolean> playabilityById = dto.entries().stream()
                .collect(java.util.stream.Collectors.toMap(PublicScreenEntryDTO::id, PublicScreenEntryDTO::hasPlayableVideo));
        assertThat(playabilityById.get(ep1Id)).as("Default READY HLS-only").isTrue();
        assertThat(playabilityById.get(ep2Id)).as("Non-default READY HLS-only").isTrue();
        assertThat(playabilityById.get(ep3Id)).as("Non-default unready HLS-only").isFalse();
        assertThat(playabilityById.get(ep4Id)).as("PRIVATE-only audio").isFalse();
        assertThat(playabilityById.get(ep5Id)).as("Playable progressive MP4").isTrue();
        assertThat(playabilityById.get(ep6Id)).as("Published entry with no video").isFalse();
        assertThat(playabilityById.get(ep7Id)).as("Incompatible audio package targetVideoPackageId").isFalse();

        // Bounded O(1) batched query proof (ZERO per-episode N+1 calls across 7 episodes!):
        verify(audioRepo, times(1)).findByScreenEntryIdIn(anyCollection());
        verify(audioRepo, never()).findByScreenEntryId(any());
        verify(batchPkgPort, times(1)).findReadyPackagesByAssetIds(anyCollection(), eq(HlsPackageMode.VIDEO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS));
        verify(batchPkgPort, times(1)).findReadyPackagesByAssetIds(anyCollection(), eq(HlsPackageMode.AUDIO_ONLY), eq(HlsStorageDestination.PUBLIC_HLS));
        verify(trackPkgPort, never()).findReadyPackage(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any());
        verify(mediaContract, never()).getAssetDetail(any());
        // Total Media metadata calls = 3 fixed batches (1 video MP4 check + 1 HLS VIDEO versions + 1 HLS AUDIO versions), independent of episode count!
        verify(mediaContract, times(3)).getAssetsCurrentPlaybackMetadata(anyCollection());
    }

    private static TrackPackageRecord readyPkg(
            UUID id,
            UUID assetId,
            int version,
            HlsPackageMode mode,
            UUID targetVideoPkgId,
            String renditionsJson
    ) {
        return new TrackPackageRecord(
                id, assetId, UUID.randomUUID(), version, UUID.randomUUID(),
                mode, HlsStorageDestination.PUBLIC_HLS, "cloudflare-r2", "public-hls",
                "hls/" + id, "hls/" + id + "/master.m3u8", "a".repeat(64),
                targetVideoPkgId, 6, 1200.0, 48000, 2, renditionsJson,
                null, 102400L, 20, "READY", NOW, NOW, NOW
        );
    }
}
