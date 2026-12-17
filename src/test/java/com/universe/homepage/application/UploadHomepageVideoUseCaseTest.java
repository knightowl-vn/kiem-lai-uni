package com.universe.homepage.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.infrastructure.media.FfprobeHomepageVideoProbeAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2B V2 regression suite for decorative MP4 validation, size/codec/audio/slot enforcement,
 * FFprobe JSON parsing, and fail-closed PENDING_RIGHTS return.
 */
class UploadHomepageVideoUseCaseTest {

    private static byte[] syntheticMp4Bytes(int size) {
        byte[] out = new byte[Math.max(size, 32)];
        out[3] = 20;
        out[4] = 'f'; out[5] = 't'; out[6] = 'y'; out[7] = 'p';
        out[8] = 'i'; out[9] = 's'; out[10] = 'o'; out[11] = 'm';
        return out;
    }

    @Test
    @DisplayName("V2-1 / CLOSE01: Valid silent H.264 MP4 uploads cleanly without manual approval and is immediately publishEligible")
    void validSilentH264Mp4UploadsCleanlyAndIsImmediatelyPublishEligible() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        byte[] bytes = syntheticMp4Bytes(4096);

        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 1280, 720, 5.04d, 1_800_000L
        ));
        when(gateway.uploadHomepageVideo(any(), eq((long) bytes.length), eq("video/mp4"), eq("novel-loop.mp4")))
                .thenReturn(new HomepageMediaAssetInfo(
                        assetId, versionId, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                        "novel-loop.mp4", "video/mp4", bytes.length,
                        "https://home-media.kiemlaiuni.com/homepage/videos/v1", null, false
                ));

        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, probe);
        AdminHomepageMediaCandidateDTO dto = useCase.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "novel-loop.mp4",
                HomepageSceneKey.NOVEL, HomepageMediaSlotKey.DESKTOP_VIDEO
        );

        assertThat(dto.assetId()).isEqualTo(assetId);
        assertThat(dto.currentVersionId()).isEqualTo(versionId);
        assertThat(dto.mediaType()).isEqualTo("VIDEO");
        assertThat(dto.rightsStatus()).isEqualTo("PENDING_RIGHTS");
        assertThat(dto.publishEligible()).isTrue();
        assertThat(dto.publicDeliveryUrl()).startsWith("https://home-media.kiemlaiuni.com/");
    }

    @Test
    @DisplayName("V2-2: Rejects disallowed scene/device slots, invalid signature, audio tracks, non-H.264, and oversized payloads")
    void rejectsInvalidVideoUploadsFailClosed() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, probe);
        byte[] mp4 = syntheticMp4Bytes(2048);

        // 1. Disallowed scene/device slots (FOOTER Desktop, HERO Mobile, WIKI Mobile)
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "footer.mp4",
                HomepageSceneKey.FOOTER, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "hero-m.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.MOBILE_VIDEO
        )).isInstanceOf(IllegalArgumentException.class);

        // 3. Disguised non-MP4 signature (GIF masquerading as .mp4)
        byte[] fakeGif = "GIF89a..........".getBytes(StandardCharsets.US_ASCII);
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(fakeGif), fakeGif.length, "video/mp4", "fake.mp4",
                HomepageSceneKey.NOVEL, HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Chữ ký");

        // 4. Oversized Mobile (> 5 MiB) and Desktop (> 10 MiB)
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES + 1, "video/mp4", "big-mobile.mp4",
                HomepageSceneKey.NOVEL, HomepageMediaSlotKey.MOBILE_VIDEO, true
        )).isInstanceOf(UploadHomepageVideoUseCase.VideoPayloadTooLargeException.class);
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES + 1, "video/mp4", "big-desktop.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(UploadHomepageVideoUseCase.VideoPayloadTooLargeException.class);

        // 5. Audio-bearing MP4 rejected
        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 1, 1280, 720, 5.0d, 1_500_000L
        ));
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "with-audio.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("âm thanh");

        // 6. Non-H.264 codec (vp9) rejected
        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4", "vp9", 1, 0, 1280, 720, 5.0d, 1_500_000L
        ));
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "vp9.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("H.264");

        // 7. Excessive duration (> 15s Desktop) rejected
        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1280, 720, 22.0d, 1_500_000L
        ));
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "long.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO, true
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Thời lượng");

        verify(gateway, never()).uploadHomepageVideo(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("V2-3: FfprobeHomepageVideoProbeAdapter parses valid silent H.264 and audio-bearing FFprobe JSON accurately")
    void ffprobeJsonParserExtractsStreamsDimensionsDurationAndAudioCount() {
        FfprobeHomepageVideoProbeAdapter adapter = new FfprobeHomepageVideoProbeAdapter("ffprobe", 10, new ObjectMapper());
        String silentJson = """
                {
                  "streams": [
                    { "codec_type": "video", "codec_name": "h264", "width": 1920, "height": 1080, "duration": "6.333333", "bit_rate": "2380768" }
                  ],
                  "format": { "format_name": "mov,mp4,m4a,3gp,3g2,mj2", "duration": "6.333333", "bit_rate": "2384590" }
                }
                """;
        HomepageVideoProbeMetadata meta = adapter.parseFfprobeJson(silentJson);
        assertThat(meta.videoCodec()).isEqualTo("h264");
        assertThat(meta.videoStreamCount()).isEqualTo(1);
        assertThat(meta.audioStreamCount()).isEqualTo(0);
        assertThat(meta.width()).isEqualTo(1920);
        assertThat(meta.height()).isEqualTo(1080);
        assertThat(meta.durationSeconds()).isCloseTo(6.333, org.assertj.core.data.Offset.offset(0.01));

        String audioJson = """
                {
                  "streams": [
                    { "codec_type": "video", "codec_name": "h264", "width": 1280, "height": 720 },
                    { "codec_type": "audio", "codec_name": "aac" }
                  ],
                  "format": { "format_name": "mp4", "duration": "4.5" }
                }
                """;
        assertThat(adapter.parseFfprobeJson(audioJson).audioStreamCount()).isEqualTo(1);
    }
}
