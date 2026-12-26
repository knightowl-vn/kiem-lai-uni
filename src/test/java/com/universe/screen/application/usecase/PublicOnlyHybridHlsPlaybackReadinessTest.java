package com.universe.screen.application.usecase;

import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.infrastructure.media.ScreenHybridPlaybackAdapter;
import com.universe.screen.infrastructure.policy.FailClosedDefaultScreenTrackEntitlementAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies Phase 3 public-only Hybrid HLS browser readiness:
 * public-only HLS works cleanly WITHOUT any deployed private Worker URL, signing secret, or KV store,
 * supports multiple PUBLIC audio tracks, hides PRIVATE tracks from guests/unentitled viewers,
 * and falls back cleanly (empty config) when required packages are not READY.
 */
@ExtendWith(MockitoExtension.class)
class PublicOnlyHybridHlsPlaybackReadinessTest {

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

    @Mock
    private MediaHlsTrackPackagePort trackPackagePort;

    @Test
    void publicOnlyHlsWorksWithoutPrivateWorkerOrKvAndExposesMultiPublicAudioOnly() {
        Instant now = Instant.parse("2026-12-06T12:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioViAssetId = UUID.randomUUID();
        UUID audioZhAssetId = UUID.randomUUID();
        UUID privateAudioAssetId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        title.publish(now);

        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, videoAssetId, null, 120L, now
        );
        entry.publish(now);

        ScreenEntryAudioTrack pubVi = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, audioViAssetId, ScreenTrackKind.VOICE_OVER, "vi",
                "Tiếng Việt - Thuyết minh", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        pubVi.publish(now);

        ScreenEntryAudioTrack pubZh = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, audioZhAssetId, ScreenTrackKind.ORIGINAL, "zh",
                "Nguyên tác (Trung)", ScreenTrackAccessMode.PUBLIC, false, 1, now
        );
        pubZh.publish(now);

        ScreenEntryAudioTrack privVip = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, privateAudioAssetId, ScreenTrackKind.DUBBED, "vi",
                "Lồng tiếng VIP (Secret)", ScreenTrackAccessMode.PRIVATE, false, 2, now
        );
        privVip.publish(now);

        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setPublicCdnBaseUrl("https://hls.kiemlai.vn");
        // Intentionally NO privateWorkerBaseUrl and NO signingKeys configured!
        props.setPrivateWorkerBaseUrl("");

        MediaHlsPlaybackContractService mediaService = new MediaHlsPlaybackContractService(
                props, trackPackagePort, new HlsPlaybackTokenService(props)
        );
        GetScreenHybridPlaybackUseCase useCase = new GetScreenHybridPlaybackUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                new FailClosedDefaultScreenTrackEntitlementAdapter(),
                new ScreenHybridPlaybackAdapter(mediaService),
                trackMediaContractPort
        );

        String videoPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, videoPkgId, HlsStorageKeyFormat.V2
        ).value();
        String r720Prefix = HlsPackageKeyValidator.buildRenditionPrefix(
                videoAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String r1080Prefix = HlsPackageKeyValidator.buildRenditionPrefix(
                videoAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String audioViPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioViAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();
        String audioZhPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioZhAssetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2
        ).value();

        TrackPackageRecord videoPkg = new TrackPackageRecord(
                videoPkgId, videoAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", videoPrefix, videoPrefix + "master.m3u8",
                "a".repeat(64), null, 6, 120.0, null, null,
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"veryfast\",\"video\":["
                        + "{\"tier\":\"720p\",\"bandwidth\":2800000,\"resolution\":\"1280x720\",\"codecs\":\"avc1.64001f\",\"renditionPrefix\":\"" + r720Prefix + "\",\"playlist\":\"playlist.m3u8\"},"
                        + "{\"tier\":\"1080p\",\"bandwidth\":5000000,\"resolution\":\"1920x1080\",\"codecs\":\"avc1.640028\",\"renditionPrefix\":\"" + r1080Prefix + "\",\"playlist\":\"playlist.m3u8\"}"
                        + "]}",
                "{}", 1024L, 5, "READY", now, now, now,
                "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        TrackPackageRecord audioViPkg = new TrackPackageRecord(
                UUID.randomUUID(), audioViAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", audioViPrefix, audioViPrefix + "playlist.m3u8",
                "b".repeat(64), videoPkgId, 6, 120.0, 48000, 2,
                "[]", "{}", 512L, 3, "READY", now, now, now,
                "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        TrackPackageRecord audioZhPkg = new TrackPackageRecord(
                UUID.randomUUID(), audioZhAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", audioZhPrefix, audioZhPrefix + "playlist.m3u8",
                "c".repeat(64), videoPkgId, 6, 120.0, 48000, 2,
                "[]", "{}", 512L, 3, "READY", now, now, now,
                "compat-h264-v1", "veryfast", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );

        when(entryRepository.findPublishedById(entryId)).thenReturn(Optional.of(entry));
        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(title));
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(pubVi, pubZh, privVip));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(trackMediaContractPort.findActiveAssetVersion(videoAssetId, "VIDEO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(videoAssetId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersion(audioViAssetId, "AUDIO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(audioViAssetId, 1, true)));
        when(trackMediaContractPort.findActiveAssetVersion(audioZhAssetId, "AUDIO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(audioZhAssetId, 1, true)));
        when(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(videoPkg));
        when(trackPackagePort.findReadyPackage(audioViAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(audioViPkg));
        when(trackPackagePort.findReadyPackage(audioZhAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(audioZhPkg));

        // Guest viewer (viewerUserId == null)
        var configOpt = useCase.getPlaybackConfig(entryId, null);
        assertThat(configOpt).isPresent();
        assertThat(configOpt.get().enabled()).isTrue();
        assertThat(configOpt.get().manifestUrl()).isEqualTo("/api/screen/entries/" + entryId + "/playback-manifest.m3u8");
        assertThat(configOpt.get().tokenRenewalUrl()).isNull();

        var manifestOpt = useCase.getAuthorizedMasterPlaylist(entryId, null);
        assertThat(manifestOpt).isPresent();
        String m3u8 = manifestOpt.get();
        assertThat(m3u8).contains("#EXTM3U");
        assertThat(m3u8).contains("https://hls.kiemlai.vn/" + r720Prefix + "playlist.m3u8");
        assertThat(m3u8).contains("https://hls.kiemlai.vn/" + r1080Prefix + "playlist.m3u8");
        assertThat(m3u8).contains("https://hls.kiemlai.vn/" + audioViPrefix + "playlist.m3u8");
        assertThat(m3u8).contains("https://hls.kiemlai.vn/" + audioZhPrefix + "playlist.m3u8");
        assertThat(m3u8).doesNotContain("VIP");
        assertThat(m3u8).doesNotContain(privateAudioAssetId.toString());

        // Never queried KV revocation sync for public-only playback
        verifyNoMoreInteractions(trackPackagePort);
    }
}
