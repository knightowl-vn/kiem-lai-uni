package com.universe.media.application.hls;

import com.universe.media.application.hls.HlsMasterManifestComposer.AudioRendition;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTokenIssueRequest;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackEntitlementPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackEntitlementDecision;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.entry.web.ScreenHybridPlaybackController;
import com.universe.screen.infrastructure.media.ScreenHybridPlaybackAdapter;
import com.universe.screen.infrastructure.policy.FailClosedDefaultScreenTrackEntitlementAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HlsHybridManifestAndAuthTest {

    @Mock
    private MediaHlsTrackPackagePort trackPackagePort;

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    @Mock
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;

    @Mock
    private ScreenTrackMediaContractPort trackMediaContractPort;

    private final Instant t0 = Instant.parse("2026-12-01T10:00:00Z");

    @Test
    void staticPublicMasterExcludesPrivateTracksTokensAndWorkerHosts() {
        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        String master = composer.composeStaticPublicMaster(
                "https://cdn.kiemlai.vn/",
                "objects/hls/video/11111111-1111-4111-8111-111111111111/v1/22222222-2222-4222-8222-222222222222/",
                List.of(new VideoVariant(3_500_000L, "1920x1080", "avc1.640028", "1080p/playlist.m3u8")),
                List.of(new AudioRendition(
                        HlsStorageDestination.PUBLIC_HLS,
                        "zh",
                        "Original Mandarin",
                        true,
                        true,
                        "https://cdn.kiemlai.vn/objects/hls/audio/33333333-3333-4333-8333-333333333333/v1/44444444-4444-4444-8444-444444444444/playlist.m3u8"
                ))
        );

        assertThat(master)
                .startsWith("#EXTM3U")
                .contains("https://cdn.kiemlai.vn/objects/hls/video/")
                .contains("https://cdn.kiemlai.vn/objects/hls/audio/")
                .doesNotContain("/t/")
                .doesNotContain("r2.dev");

        assertThatThrownBy(() -> composer.composeStaticPublicMaster(
                "https://cdn.kiemlai.vn",
                "objects/hls/video/11111111-1111-4111-8111-111111111111/v1/22222222-2222-4222-8222-222222222222/",
                List.of(new VideoVariant(3_500_000L, "1920x1080", "avc1.640028", "1080p/playlist.m3u8")),
                List.of(new AudioRendition(
                        HlsStorageDestination.PRIVATE_HLS,
                        "vi",
                        "Private Dub",
                        false,
                        false,
                        "https://audio.kiemlai.vn/t/tok/playlist.m3u8"
                ))
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void composerRejectsManifestHeaderInjectionAndUnsafePaths() {
        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        assertThatThrownBy(() -> composer.composeAuthorizedDynamicMaster(
                "https://cdn.kiemlai.vn",
                "objects/hls/video/11111111-1111-4111-8111-111111111111/v1/22222222-2222-4222-8222-222222222222/",
                List.of(new VideoVariant(2_000_000L, "1280x720", "avc1.64001f", "720p/playlist.m3u8")),
                List.of(new AudioRendition(
                        HlsStorageDestination.PUBLIC_HLS,
                        "vi",
                        "Evil\"#EXT-X-KEY",
                        true,
                        true,
                        "https://cdn.kiemlai.vn/objects/hls/audio/a/v1/b/playlist.m3u8"
                ))
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> composer.composeAuthorizedDynamicMaster(
                "https://pub-123.r2.dev",
                "objects/hls/video/11111111-1111-4111-8111-111111111111/v1/22222222-2222-4222-8222-222222222222/",
                List.of(new VideoVariant(2_000_000L, "1280x720", "avc1.64001f", "720p/playlist.m3u8")),
                List.of(new AudioRendition(
                        HlsStorageDestination.PUBLIC_HLS,
                        "vi",
                        "Valid",
                        true,
                        true,
                        "https://cdn.kiemlai.vn/objects/hls/audio/a/v1/b/playlist.m3u8"
                ))
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tokenServiceSupportsDualKeyRotationEpochRevocationExpiryAndRedaction() {
        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setActiveKeyId("k1");
        props.setSigningKeys(Map.of(
                "k1", "secret-key-one-0123456789abcdef",
                "k2", "secret-key-two-fedcba9876543210"
        ));
        props.setTokenTtl(Duration.ofSeconds(120));
        props.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");

        HlsPlaybackTokenService svc = new HlsPlaybackTokenService(props);
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String pfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioAssetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        String legacyV1Pfx = "objects/hls/audio/" + audioAssetId + "/v1/" + pkgUuid + "/";

        assertThatThrownBy(() -> svc.issuePrivateAudioToken(UUID.randomUUID(), entryId, trackId, audioAssetId, legacyV1Pfx, 2L, t0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("canonical V2 compact prefix");

        var issuedK1 = svc.issuePrivateAudioToken(UUID.randomUUID(), entryId, trackId, audioAssetId, pfx, 2L, t0);
        assertThat(issuedK1.toString()).doesNotContain(issuedK1.compactToken());
        assertThat(issuedK1.workerPlaylistUrl()).startsWith("https://audio.kiemlai.vn/t/").endsWith("/playlist.m3u8");

        var verified = svc.verifyToken(issuedK1.compactToken(), 2L, t0.plusSeconds(30));
        assertThat(verified.keyId()).isEqualTo("k1");
        assertThat(verified.basePrefix()).isEqualTo(pfx);

        props.setActiveKeyId("k2");
        assertThat(svc.verifyToken(issuedK1.compactToken(), 2L, t0.plusSeconds(60)).keyId()).isEqualTo("k1");
        var issuedK2 = svc.issuePrivateAudioToken(UUID.randomUUID(), entryId, trackId, audioAssetId, pfx, 2L, t0);
        assertThat(svc.verifyToken(issuedK2.compactToken(), 2L, t0.plusSeconds(60)).keyId()).isEqualTo("k2");

        assertThatThrownBy(() -> svc.verifyToken(issuedK1.compactToken(), 2L, t0.plusSeconds(121)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> svc.verifyToken(issuedK1.compactToken(), 3L, t0.plusSeconds(10)))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void enforcesExactVersionPinningTargetVideoAffinityAndRevocationSyncBeforeManifestAndToken() {
        HybridHlsPlaybackProperties props = activePlaybackProps();
        HlsPlaybackTokenService tokenSvc = new HlsPlaybackTokenService(props);
        MediaHlsPlaybackContractService svc = new MediaHlsPlaybackContractService(props, trackPackagePort, tokenSvc);

        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID videoPkgV2Id = UUID.randomUUID();
        UUID wrongVideoPkgId = UUID.randomUUID();

        String v2Pfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 2, videoPkgV2Id, HlsStorageKeyFormat.V2
        ).value();
        String r1080Pfx = HlsPackageKeyValidator.buildRenditionPrefix(
                videoAssetId, 2, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String a2Pfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioAssetId, 2, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String videoRenditionsJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"tier\":\"1080p\",\"renditionPrefix\":\""
                + r1080Pfx + "\",\"playlist\":\"playlist.m3u8\",\"resolution\":\"1920x1080\",\"codecs\":\"avc1.640028\",\"bandwidth\":5000000}]}";

        TrackPackageRecord readyVideoV2 = pkg(
                videoPkgV2Id, videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                v2Pfx, "master.m3u8", null, videoRenditionsJson, "READY"
        );
        TrackPackageRecord legacyLayoutVideoV2 = new TrackPackageRecord(
                videoPkgV2Id, videoAssetId, UUID.randomUUID(), 2, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "bucket",
                "objects/hls/video/" + videoAssetId + "/v2/" + videoPkgV2Id + "/",
                "objects/hls/video/" + videoAssetId + "/v2/" + videoPkgV2Id + "/master.m3u8",
                "c".repeat(64), null, 6, 600.0, null, null, videoRenditionsJson, null, 50000L, 10,
                "READY", t0, t0, t0, "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX, 0L
        );
        TrackPackageRecord supersededVideoV2 = pkg(
                videoPkgV2Id, videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                v2Pfx, "master.m3u8", null, videoRenditionsJson, "SUPERSEDED"
        );
        TrackPackageRecord audioMatchingV2 = pkg(
                UUID.randomUUID(), audioAssetId, 2, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                a2Pfx, "playlist.m3u8", videoPkgV2Id, "[]", "READY"
        );
        TrackPackageRecord audioWrongTarget = pkg(
                UUID.randomUUID(), audioAssetId, 2, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                a2Pfx, "playlist.m3u8", wrongVideoPkgId, "[]", "READY"
        );

        // 0. Legacy EXCLUSIVE_PACKAGE_PREFIX / V1 VIDEO_ONLY fails closed cleanly
        when(trackPackagePort.findReadyPackage(videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyLayoutVideoV2));
        assertThat(svc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                entryId, videoAssetId, 2, UUID.randomUUID(),
                List.of(new AudioTrackPlaybackInput(trackId, audioAssetId, 2, "vi", "VIP", false, true, 1L)),
                t0
        ))).isEmpty();

        // 1. Superseded video fails composition cleanly
        when(trackPackagePort.findReadyPackage(videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(supersededVideoV2));
        assertThat(svc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                entryId, videoAssetId, 2, UUID.randomUUID(),
                List.of(new AudioTrackPlaybackInput(trackId, audioAssetId, 2, "vi", "VIP", false, true, 1L)),
                t0
        ))).isEmpty();

        // 2. Active READY video v2 + Unsynchronized KV revocation -> omits private track & refuses token!
        when(trackPackagePort.findReadyPackage(videoAssetId, 2, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(readyVideoV2));
        when(trackPackagePort.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).thenReturn(false);
        assertThat(svc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                entryId, videoAssetId, 2, UUID.randomUUID(),
                List.of(new AudioTrackPlaybackInput(trackId, audioAssetId, 2, "vi", "VIP", false, true, 1L)),
                t0
        ))).isEmpty();
        assertThat(svc.issuePrivateAudioToken(new AudioTokenIssueRequest(
                UUID.randomUUID(), entryId, videoAssetId, 2, trackId, audioAssetId, 2, 1L, t0
        ))).isEmpty();

        // 3. Synchronized KV + wrong targetVideoPackageId -> rejected!
        when(trackPackagePort.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).thenReturn(true);
        when(trackPackagePort.findReadyPackage(audioAssetId, 2, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(audioWrongTarget));
        assertThat(svc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                entryId, videoAssetId, 2, UUID.randomUUID(),
                List.of(new AudioTrackPlaybackInput(trackId, audioAssetId, 2, "vi", "VIP", false, true, 1L)),
                t0
        ))).isEmpty();
        assertThat(svc.issuePrivateAudioToken(new AudioTokenIssueRequest(
                UUID.randomUUID(), entryId, videoAssetId, 2, trackId, audioAssetId, 2, 1L, t0
        ))).isEmpty();

        // 4. Old audio v1 missing when active audio version = v2 (no cross-version mixing)
        when(trackPackagePort.findReadyPackage(audioAssetId, 2, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.empty());
        assertThat(svc.issuePrivateAudioToken(new AudioTokenIssueRequest(
                UUID.randomUUID(), entryId, videoAssetId, 2, trackId, audioAssetId, 2, 1L, t0
        ))).isEmpty();

        // 5. Exact pinned v2 + exact matching targetVideoPackageId + KV sync -> succeeds cleanly!
        when(trackPackagePort.findReadyPackage(audioAssetId, 2, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(audioMatchingV2));
        var master = svc.composeAuthorizedMasterPlaylist(new MasterPlaylistCompositionRequest(
                entryId, videoAssetId, 2, UUID.randomUUID(),
                List.of(new AudioTrackPlaybackInput(trackId, audioAssetId, 2, "vi", "VIP", false, true, 1L)),
                t0
        ));
        assertThat(master).isPresent();
        assertThat(master.get()).contains("https://audio.kiemlai.vn/t/");
        assertThat(svc.issuePrivateAudioToken(new AudioTokenIssueRequest(
                UUID.randomUUID(), entryId, videoAssetId, 2, trackId, audioAssetId, 2, 1L, t0
        ))).isPresent();
    }

    @Test
    void playbackConfigEnforcesReadinessAndOmitsDeniedPrivateMetadataForAnonymousAndUnentitledViewers() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID pubAudioAssetId = UUID.randomUUID();
        UUID privAudioAssetId = UUID.randomUUID();
        UUID pubTrackId = UUID.randomUUID();
        UUID privTrackId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "tien-nghich", "Tien Nghich", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, t0);
        title.publish(t0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null, videoAssetId, null, 600L, t0);
        entry.publish(t0);

        ScreenEntryAudioTrack pubOrig = ScreenEntryAudioTrack.createDraft(
                pubTrackId, entryId, pubAudioAssetId, ScreenTrackKind.ORIGINAL, "zh", "Original", ScreenTrackAccessMode.PUBLIC, true, 0, t0
        );
        pubOrig.publish(t0);
        ScreenEntryAudioTrack privDub = ScreenEntryAudioTrack.createDraft(
                privTrackId, entryId, privAudioAssetId, ScreenTrackKind.DUBBED, "vi", "Secret VIP Dub", ScreenTrackAccessMode.PRIVATE, false, 1, t0
        );
        privDub.publish(t0);

        HybridHlsPlaybackProperties props = activePlaybackProps();
        props.setEnabled(false); // Start dormant
        HlsPlaybackTokenService tokenSvc = new HlsPlaybackTokenService(props);
        MediaHlsPlaybackContractService playbackSvc = new MediaHlsPlaybackContractService(props, trackPackagePort, tokenSvc);
        GetScreenHybridPlaybackUseCase useCase = new GetScreenHybridPlaybackUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                new FailClosedDefaultScreenTrackEntitlementAdapter(),
                new ScreenHybridPlaybackAdapter(playbackSvc),
                trackMediaContractPort
        );
        ScreenHybridPlaybackController controller = new ScreenHybridPlaybackController(useCase);

        // 1. Dormant -> 404 Not Found with no-store headers
        var dormantResp = controller.getPlaybackManifest(entryId, null);
        assertThat(dormantResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(dormantResp.getHeaders().getCacheControl()).isEqualTo("private, no-store");
        assertThat(dormantResp.getHeaders().getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(controller.getPlaybackConfig(entryId, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 2. Enabled BUT HLS packages not READY yet -> config returns 404 (preserves MP4 fallback!)
        props.setEnabled(true);
        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findPublishedById(entryId)).thenReturn(Optional.of(entry));
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(pubOrig, privDub));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(trackMediaContractPort.findActiveAssetVersion(videoAssetId, "VIDEO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(videoAssetId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersion(pubAudioAssetId, "AUDIO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(pubAudioAssetId, 1, true)));
        when(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());
        assertThat(controller.getPlaybackConfig(entryId, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 3. Compatible READY packages present -> config enabled, ZERO denied private track metadata or tokenRenewalUrl leaked!
        String vPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, videoPkgId, HlsStorageKeyFormat.V2
        ).value();
        String r1080Pfx = HlsPackageKeyValidator.buildRenditionPrefix(
                videoAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String aPubPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, pubAudioAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String videoRenditionsJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"tier\":\"1080p\",\"renditionPrefix\":\""
                + r1080Pfx + "\",\"playlist\":\"playlist.m3u8\",\"bandwidth\":3500000,\"resolution\":\"1920x1080\",\"codecs\":\"avc1.640028\"}]}";
        when(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(pkg(
                        videoPkgId, videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                        vPfx, "master.m3u8", null, videoRenditionsJson, "READY"
                )));
        when(trackPackagePort.findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(pkg(
                        UUID.randomUUID(), pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                        aPubPfx, "playlist.m3u8", videoPkgId, "[]", "READY"
                )));

        // Anonymous config
        var anonCfg = controller.getPlaybackConfig(entryId, null);
        assertThat(anonCfg.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(anonCfg.getBody()).isNotNull();
        assertThat(anonCfg.getBody().tokenRenewalUrl()).isNull();

        // Authenticated-but-unentitled viewer also gets ZERO private metadata or tokenRenewalUrl and 403 on token endpoint
        UUID unentitledUser = UUID.randomUUID();
        assertThat(useCase.getPlaybackConfig(entryId, unentitledUser)).get()
                .extracting(GetScreenHybridPlaybackUseCase.HybridPlaybackConfigView::tokenRenewalUrl)
                .isNull();
        assertThatThrownBy(() -> useCase.renewPrivateAudioToken(entryId, privTrackId, unentitledUser))
                .isInstanceOf(GetScreenHybridPlaybackUseCase.PrivateTrackEntitlementDeniedException.class);

        // 4. Entitled viewer (custom policy port + synchronized KV) gets tokenRenewalUrl AND Worker URI cleanly
        String aPrivPfx = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, privAudioAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        UUID entitledUser = UUID.randomUUID();
        when(trackMediaContractPort.findActiveAssetVersion(privAudioAssetId, "AUDIO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(privAudioAssetId, 1, false)));
        when(trackPackagePort.findReadyPackage(privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(pkg(
                        UUID.randomUUID(), privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                        aPrivPfx, "playlist.m3u8", videoPkgId, "[]", "READY"
                )));
        when(trackPackagePort.areTrackAndEntryRevocationsSynchronized(privTrackId, entryId, 1L)).thenReturn(true);

        ScreenTrackEntitlementPort vipPolicy = new ScreenTrackEntitlementPort() {
            @Override
            public ScreenTrackEntitlementDecision evaluateAudioTrackAccess(ScreenTitle t, ScreenEntry e, ScreenEntryAudioTrack tr, UUID viewer) {
                if (tr.getAccessMode() == ScreenTrackAccessMode.PUBLIC) return ScreenTrackEntitlementDecision.PUBLIC;
                return entitledUser.equals(viewer) ? ScreenTrackEntitlementDecision.ENTITLED : ScreenTrackEntitlementDecision.DENIED;
            }
            @Override
            public ScreenTrackEntitlementDecision evaluateSubtitleAccess(ScreenTitle t, ScreenEntry e, com.universe.screen.domain.ScreenEntrySubtitle s, UUID viewer) {
                return ScreenTrackEntitlementDecision.PUBLIC;
            }
        };
        GetScreenHybridPlaybackUseCase entitledUseCase = new GetScreenHybridPlaybackUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                vipPolicy, new ScreenHybridPlaybackAdapter(playbackSvc), trackMediaContractPort
        );
        var vipCfg = entitledUseCase.getPlaybackConfig(entryId, entitledUser).orElseThrow();
        assertThat(vipCfg.tokenRenewalUrl()).endsWith("/audio-token");
        var vipManifest = entitledUseCase.getAuthorizedMasterPlaylist(entryId, entitledUser).orElseThrow();
        assertThat(vipManifest).contains("https://audio.kiemlai.vn/t/").contains("Secret VIP Dub");
    }

    private static HybridHlsPlaybackProperties activePlaybackProps() {
        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setSigningKeys(Map.of("k1", "secret-key-one-0123456789abcdef"));
        props.setPublicCdnBaseUrl("https://cdn.kiemlai.vn");
        props.setPrivateWorkerBaseUrl("https://audio.kiemlai.vn");
        return props;
    }

    private TrackPackageRecord pkg(
            UUID id, UUID assetId, int ver, HlsPackageMode mode, HlsStorageDestination dest,
            String basePrefix, String relManifest, UUID targetVideoPkgId, String renditionsJson, String status
    ) {
        HlsTrackPackageStorageLayout layout = mode == HlsPackageMode.VIDEO_ONLY
                ? HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS
                : HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX;
        return new TrackPackageRecord(
                id, assetId, UUID.randomUUID(), ver, UUID.randomUUID(),
                mode, dest, "r2-hls", "bucket",
                basePrefix, basePrefix + relManifest, "c".repeat(64),
                targetVideoPkgId, 8, 600.0, null, null,
                renditionsJson, null, 50000L, 10, status, t0, t0, t0,
                "efficient-h264-v1", "slow", layout, 0L
        );
    }
}
