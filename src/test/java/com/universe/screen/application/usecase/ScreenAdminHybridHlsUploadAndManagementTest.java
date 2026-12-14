package com.universe.screen.application.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.entry.admin.AdminScreenEntryTrackController;
import com.universe.screen.infrastructure.media.ScreenTrackMediaContractAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScreenAdminHybridHlsUploadAndManagementTest {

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
    private MediaContract mediaContract;

    private static byte[] sampleMp3Bytes() {
        byte[] data = new byte[32];
        data[0] = 'I';
        data[1] = 'D';
        data[2] = '3';
        data[3] = 0x03;
        data[4] = 0x00;
        for (int i = 5; i < data.length; i++) {
            data[i] = (byte) (i * 7);
        }
        return data;
    }

    private static byte[] sampleM4aBytes() {
        byte[] data = new byte[24];
        data[3] = 0x18;
        data[4] = 'f';
        data[5] = 't';
        data[6] = 'y';
        data[7] = 'p';
        data[8] = 'M';
        data[9] = '4';
        data[10] = 'A';
        data[11] = ' ';
        return data;
    }

    private static byte[] sampleWavBytes() {
        byte[] data = new byte[20];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, data, 0, 4);
        System.arraycopy("WAVE".getBytes(StandardCharsets.US_ASCII), 0, data, 8, 4);
        return data;
    }

    @Test
    void validatorAcceptsAuthenticAudioHeadersAndPreservesFullStreamBytes() throws Exception {
        byte[] mp3 = sampleMp3Bytes();
        var resMp3 = ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(mp3), mp3.length, "audio/mp3; charset=binary", "soundtrack.mp3"
        );
        assertThat(resMp3.canonicalMimeType()).isEqualTo("audio/mpeg");
        assertThat(resMp3.sanitizedFilename()).isEqualTo("soundtrack.mp3");
        assertThat(resMp3.stream().readAllBytes()).isEqualTo(mp3);

        byte[] m4a = sampleM4aBytes();
        var resM4a = ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(m4a), m4a.length, "application/octet-stream", "C:\\fakepath\\voice.m4a"
        );
        assertThat(resM4a.canonicalMimeType()).isEqualTo("audio/mp4");
        assertThat(resM4a.sanitizedFilename()).isEqualTo("voice.m4a");
        assertThat(resM4a.stream().readAllBytes()).isEqualTo(m4a);

        byte[] wav = sampleWavBytes();
        var resWav = ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(wav), wav.length, "audio/x-wav", "dub.wav"
        );
        assertThat(resWav.canonicalMimeType()).isEqualTo("audio/wav");
        assertThat(resWav.stream().readAllBytes()).isEqualTo(wav);
    }

    @Test
    void validatorRejectsSpoofedContentEmptyAndOversizedAudio() {
        byte[] html = "<html><body>not audio</body></html>".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(html), html.length, "audio/mpeg", "fake.mp3"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("binary header");

        assertThatThrownBy(() -> ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(new byte[0]), 0L, "audio/mpeg", "empty.mp3"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        assertThatThrownBy(() -> ScreenAudioUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(sampleMp3Bytes()),
                ScreenAudioUploadValidator.MAX_AUDIO_SIZE_BYTES + 1,
                "audio/mpeg",
                "huge.mp3"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("50 MiB");
    }

    @Test
    void adapterUploadsAudioWithStrictVisibilityParityAndScreenClientTag() {
        UUID entryId = UUID.randomUUID();
        UUID createdId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any())).thenReturn(new UploadMediaAssetResponseDTO(createdId));

        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);
        UUID returned = adapter.uploadAudioAsset(
                new ByteArrayInputStream(sampleM4aBytes()),
                24L,
                "audio/mp4",
                "voice.m4a",
                ScreenTrackAccessMode.PRIVATE,
                entryId
        );

        assertThat(returned).isEqualTo(createdId);
        ArgumentCaptor<UploadMediaAssetRequestDTO> captor = ArgumentCaptor.forClass(UploadMediaAssetRequestDTO.class);
        verify(mediaContract).uploadAsset(captor.capture());
        UploadMediaAssetRequestDTO req = captor.getValue();
        assertThat(req.mediaType()).isEqualTo(MediaTypeDTO.AUDIO);
        assertThat(req.visibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);
        assertThat(req.clientTag()).isEqualTo("screen.audio:" + entryId);
        assertThat(req.mimeType()).isEqualTo("audio/mp4");
        assertThat(req.originalFilename()).isEqualTo("voice.m4a");
    }

    @Test
    void uploadAndAttachStreamsOutsideTransactionThenAttachesAtomicallyInsideTransaction() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID uploadedAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, Instant.now()
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", Instant.now()
        );

        AtomicBoolean txActive = new AtomicBoolean(false);
        AtomicBoolean uploadSawActiveTx = new AtomicBoolean(true);
        AtomicBoolean attachSawActiveTx = new AtomicBoolean(false);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                txActive.set(true);
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                txActive.set(false);
            }

            @Override
            public void rollback(TransactionStatus status) {
                txActive.set(false);
            }
        };

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(trackMediaContractPort.uploadAudioAsset(
                any(InputStream.class), anyLong(), eq("audio/mpeg"), eq("soundtrack.mp3"), eq(ScreenTrackAccessMode.PUBLIC), eq(entryId)
        )).thenAnswer(inv -> {
            uploadSawActiveTx.set(txActive.get());
            return uploadedAssetId;
        });
        when(trackMediaContractPort.lockAndValidateAudioAsset(uploadedAssetId))
                .thenReturn(new ScreenTrackAssetSnapshot(uploadedAssetId, 1, "audio/mpeg", null, "ACTIVE"));
        when(audioTrackRepository.findByScreenEntryIdAndAudioMediaAssetId(entryId, uploadedAssetId))
                .thenReturn(Optional.empty());
        when(audioTrackRepository.save(any(ScreenEntryAudioTrack.class))).thenAnswer(inv -> {
            attachSawActiveTx.set(txActive.get());
            return inv.getArgument(0);
        });

        var useCase = new ManageScreenEntryTracksUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMediaContractPort,
                mock(com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.class),
                txManager
        );

        byte[] mp3 = sampleMp3Bytes();
        ScreenEntryAudioTrackDTO created = useCase.uploadAndAttachAudioTrack(
                titleId, entryId, new ByteArrayInputStream(mp3), mp3.length,
                "audio/mpeg", "soundtrack.mp3",
                ScreenTrackKind.ORIGINAL, "vi", "Tiếng Việt gốc",
                ScreenTrackAccessMode.PUBLIC, true, 1
        );

        assertThat(uploadSawActiveTx.get()).isFalse();
        assertThat(attachSawActiveTx.get()).isTrue();
        assertThat(created.audioMediaAssetId()).isEqualTo(uploadedAssetId);
        assertThat(created.accessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        assertThat(created.isDefault()).isTrue();
        assertThat(created.displayLabel()).isEqualTo("Tiếng Việt gốc");
    }

    @Test
    void uploadAndAttachRejectsPrivateDefaultAndInvalidOwnershipBeforeUploading() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        var useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository, trackMediaContractPort
        );

        byte[] mp3 = sampleMp3Bytes();
        assertThatThrownBy(() -> useCase.uploadAndAttachAudioTrack(
                titleId, entryId, new ByteArrayInputStream(mp3), mp3.length,
                "audio/mpeg", "dub.mp3",
                ScreenTrackKind.DUBBED, "vi", "Lồng tiếng VIP",
                ScreenTrackAccessMode.PRIVATE, true, 0
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PRIVATE");

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, Instant.now()
        );
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> useCase.uploadAndAttachAudioTrack(
                titleId, entryId, new ByteArrayInputStream(mp3), mp3.length,
                "audio/mpeg", "dub.mp3",
                ScreenTrackKind.DUBBED, "vi", "Lồng tiếng VIP",
                ScreenTrackAccessMode.PRIVATE, false, 0
        )).isInstanceOf(ScreenEntryNotFoundException.class);

        verify(trackMediaContractPort, never()).uploadAudioAsset(any(), anyLong(), any(), any(), any(), any());
    }

    @Test
    void controllerHandlesAudioUploadAndHybridPackagingStatusAndErrorCodes() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();

        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenTrackVisibilityTransitionUseCase transitionUseCase = mock(ManageScreenTrackVisibilityTransitionUseCase.class);
        ManageScreenEntryHybridPackagingUseCase packagingUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        AdminScreenEntryTrackController controller = new AdminScreenEntryTrackController(
                tracksUseCase, transitionUseCase, packagingUseCase
        );

        ScreenEntryAudioTrackDTO dto = new ScreenEntryAudioTrackDTO(
                UUID.randomUUID(), entryId, assetId, ScreenTrackKind.VOICE_OVER, "vi", "Thuyết minh",
                ScreenTrackAccessMode.PUBLIC, com.universe.screen.domain.ScreenTrackPublicationStatus.DRAFT,
                false, 0, 1L, Instant.now(), Instant.now()
        );
        when(tracksUseCase.uploadAndAttachAudioTrack(
                eq(titleId), eq(entryId), any(InputStream.class), eq((long) sampleMp3Bytes().length),
                eq("audio/mpeg"), eq("vo.mp3"), eq(ScreenTrackKind.VOICE_OVER), eq("vi"),
                eq("Thuyết minh"), eq(ScreenTrackAccessMode.PUBLIC), eq(false), eq(0)
        )).thenReturn(dto);

        MockMultipartFile file = new MockMultipartFile("file", "vo.mp3", "audio/mpeg", sampleMp3Bytes());
        var uploadResp = controller.uploadAndAttachAudioTrack(
                titleId, entryId, file, ScreenTrackKind.VOICE_OVER, "vi", "Thuyết minh",
                ScreenTrackAccessMode.PUBLIC, false, 0
        );
        assertThat(uploadResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(uploadResp.getBody()).isEqualTo(dto);

        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.mp3", "audio/mpeg", new byte[0]);
        assertThatThrownBy(() -> controller.uploadAndAttachAudioTrack(
                titleId, entryId, emptyFile, ScreenTrackKind.VOICE_OVER, "vi", "Thuyết minh",
                ScreenTrackAccessMode.PUBLIC, false, 0
        )).isInstanceOf(IllegalArgumentException.class);

        var disabledResp = controller.handleHybridPackagingDisabled(
                new ScreenHybridPackagingDisabledException("Disabled")
        );
        assertThat(disabledResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(disabledResp.getBody().code()).isEqualTo("HYBRID_PACKAGING_DISABLED");

        var conflictResp = controller.handleHybridPackagingConflict(
                new ScreenHybridPackagingConflictException("Mode conflict")
        );
        assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflictResp.getBody().code()).isEqualTo("PACKAGING_MODE_CONFLICT");

        HybridPackagingStatusView statusView = new HybridPackagingStatusView(
                assetId, 1, true, UUID.randomUUID(), UUID.randomUUID(), "SUCCEEDED", 1, 3, null, Instant.now(),
                List.of(), true
        );
        when(packagingUseCase.requestHybridPackaging(titleId, entryId))
                .thenReturn(new HybridPackagingRequestOutcomeView("ALREADY_READY", statusView.latestJobId(), "SUCCEEDED", assetId, 1, statusView));
        var pkgResp = controller.requestHybridPackaging(titleId, entryId);
        assertThat(pkgResp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void serializedHybridPackagingContractPreservesAuthoritativeJobStatusesAndOutcomes() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-07T01:00:00Z");

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenTrackVisibilityTransitionUseCase transitionUseCase = mock(ManageScreenTrackVisibilityTransitionUseCase.class);
        ManageScreenEntryHybridPackagingUseCase packagingUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);
        AdminScreenEntryTrackController controller = new AdminScreenEntryTrackController(
                tracksUseCase, transitionUseCase, packagingUseCase
        );

        // Verify PENDING -> LEASED -> SUCCEEDED (ready and incomplete), FAILED, CANCELLED, NONE
        for (String durableStatus : List.of("PENDING", "LEASED", "SUCCEEDED", "FAILED", "CANCELLED", "NONE")) {
            boolean ready = "SUCCEEDED".equals(durableStatus);
            HybridPackagingStatusView statusView = new HybridPackagingStatusView(
                    videoAssetId,
                    1,
                    ready,
                    ready ? videoPkgId : null,
                    "NONE".equals(durableStatus) ? null : jobId,
                    durableStatus,
                    "NONE".equals(durableStatus) ? 0 : 1,
                    "NONE".equals(durableStatus) ? 0 : 3,
                    "FAILED".equals(durableStatus) ? "FFmpeg transient error" : null,
                    "NONE".equals(durableStatus) ? null : now,
                    List.of(new com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView(
                            audioAssetId, "PUBLIC", "PUBLIC_HLS", 1, ready, ready, ready ? UUID.randomUUID() : null
                    )),
                    ready
            );
            when(packagingUseCase.getHybridPackagingStatus(titleId, entryId)).thenReturn(statusView);

            var resp = controller.getHybridPackagingStatus(titleId, entryId);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode json = mapper.readTree(mapper.writeValueAsString(resp.getBody()));
            assertThat(json.get("latestJobStatus").asText()).isEqualTo(durableStatus);
            assertThat(json.get("videoOnlyReady").asBoolean()).isEqualTo(ready);
            assertThat(json.get("hybridPlaybackArtifactsReady").asBoolean()).isEqualTo(ready);
            assertThat(json.get("audioTracks")).hasSize(1);
        }

        // Verify ENQUEUED (202), REUSED_ACTIVE_JOB (202), and ALREADY_READY (200)
        HybridPackagingStatusView pendingStatus = new HybridPackagingStatusView(
                videoAssetId, 1, false, null, jobId, "PENDING", 0, 3, null, now, List.of(), false
        );
        when(packagingUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(
                new HybridPackagingRequestOutcomeView("ENQUEUED", jobId, "PENDING", videoAssetId, 1, pendingStatus)
        );
        var enqueuedResp = controller.requestHybridPackaging(titleId, entryId);
        assertThat(enqueuedResp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode enqueuedJson = mapper.readTree(mapper.writeValueAsString(enqueuedResp.getBody()));
        assertThat(enqueuedJson.get("outcome").asText()).isEqualTo("ENQUEUED");
        assertThat(enqueuedJson.get("jobStatus").asText()).isEqualTo("PENDING");
        assertThat(enqueuedJson.get("status").get("latestJobStatus").asText()).isEqualTo("PENDING");

        HybridPackagingStatusView leasedStatus = new HybridPackagingStatusView(
                videoAssetId, 1, false, null, jobId, "LEASED", 1, 3, null, now, List.of(), false
        );
        when(packagingUseCase.requestHybridPackaging(titleId, entryId)).thenReturn(
                new HybridPackagingRequestOutcomeView("REUSED_ACTIVE_JOB", jobId, "LEASED", videoAssetId, 1, leasedStatus)
        );
        var reusedResp = controller.requestHybridPackaging(titleId, entryId);
        assertThat(reusedResp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode reusedJson = mapper.readTree(mapper.writeValueAsString(reusedResp.getBody()));
        assertThat(reusedJson.get("outcome").asText()).isEqualTo("REUSED_ACTIVE_JOB");
        assertThat(reusedJson.get("jobStatus").asText()).isEqualTo("LEASED");
        assertThat(reusedJson.get("status").get("latestJobStatus").asText()).isEqualTo("LEASED");
    }
}
