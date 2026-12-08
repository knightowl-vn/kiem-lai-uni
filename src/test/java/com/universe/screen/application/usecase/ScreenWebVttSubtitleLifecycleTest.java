package com.universe.screen.application.usecase;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.storage.MediaStorageRoutingService;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.application.dto.PublicScreenWatchDTO;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.dto.ScreenPlaybackDeliveryInfo;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.WebVttContentPayload;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.WebVttVersionReference;
import com.universe.screen.application.ports.ScreenVideoDeliveryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.infrastructure.media.ScreenTrackMediaContractAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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

@ExtendWith(MockitoExtension.class)
class ScreenWebVttSubtitleLifecycleTest {

    private static final String VALID_VTT = """
            WEBVTT

            00:00:01.000 --> 00:00:04.500
            Trần Bình An bước vào Ly Châu Động Thiên.
            """;

    private static final String INVALID_SRT = """
            1
            00:00:01,000 --> 00:00:04,500
            Đây là định dạng SRT không hợp lệ.
            """;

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

    @Mock
    private ScreenVideoDeliveryPort videoDeliveryPort;

    @Test
    void validatorAcceptsUtf8WebVttWithOptionalBomAndRejectsSrtBinaryAndOversized() throws Exception {
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        var res = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt; charset=utf-8", "vi.vtt"
        );
        assertThat(res.canonicalMimeType()).isEqualTo("text/vtt");
        assertThat(res.sanitizedFilename()).isEqualTo("vi.vtt");
        assertThat(res.sizeBytes()).isEqualTo(vttBytes.length);

        // UTF-8 BOM accepted
        byte[] bomVtt = ("\uFEFF" + VALID_VTT).getBytes(StandardCharsets.UTF_8);
        var bomRes = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(bomVtt), bomVtt.length, "text/plain", "vi-bom.vtt"
        );
        assertThat(bomRes.canonicalMimeType()).isEqualTo("text/vtt");

        // SRT rejected by extension/MIME and content
        byte[] srtBytes = INVALID_SRT.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(srtBytes), srtBytes.length, "application/x-subrip", "ep1.srt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SRT");

        // SRT timestamps disguised with WEBVTT header rejected
        byte[] disguisedSrt = ("WEBVTT\n\n00:00:01,000 --> 00:00:03,000\nXin chao\n").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(disguisedSrt), disguisedSrt.length, "text/vtt", "disguised.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("comma");

        // Invalid UTF-8 binary rejected
        byte[] badUtf8 = new byte[]{'W', 'E', 'B', 'V', 'T', 'T', '\n', (byte) 0xFF, (byte) 0xFE};
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(badUtf8), badUtf8.length, "text/vtt", "bad.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTF-8");

        // Oversized (> 2 MiB) rejected
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(vttBytes), ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES + 1L, "text/vtt", "huge.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("2 MiB");
    }

    @Test
    void routingServiceRoutesScreenSubtitleDocumentToR2WhileKeepingGenericDocumentFailClosed() {
        MediaStorageRoutingService routing = new MediaStorageRoutingService("b2-bucket", "r2-bucket");
        UUID entryId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();

        assertThat(routing.resolveWriteProvider(MediaType.DOCUMENT, "screen.subtitle:" + entryId))
                .isEqualTo(StorageProviderId.of("r2"));
        assertThat(routing.generateStorageKey(MediaType.DOCUMENT, "screen.subtitle:" + entryId, assetId, 1).value())
                .startsWith("objects/screen/subtitles/");

        // Generic DOCUMENT still fails closed
        assertThatThrownBy(() -> routing.resolveWriteProvider(MediaType.DOCUMENT, null))
                .isInstanceOf(StorageException.class);
        assertThatThrownBy(() -> routing.resolveWriteProvider(MediaType.DOCUMENT, "wiki.doc"))
                .isInstanceOf(StorageException.class);
    }

    @Test
    void adapterUploadsWebVttAsDocumentWithStrictVisibilityParity() {
        UUID entryId = UUID.randomUUID();
        UUID createdId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any())).thenReturn(new UploadMediaAssetResponseDTO(createdId));

        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        UUID id = adapter.uploadWebVttSubtitleAsset(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "vi.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );

        assertThat(id).isEqualTo(createdId);
        ArgumentCaptor<UploadMediaAssetRequestDTO> captor = ArgumentCaptor.forClass(UploadMediaAssetRequestDTO.class);
        verify(mediaContract).uploadAsset(captor.capture());
        assertThat(captor.getValue().mediaType()).isEqualTo(MediaTypeDTO.DOCUMENT);
        assertThat(captor.getValue().mimeType()).isEqualTo("text/vtt");
        // AUD-26 Layer A: New draft subtitle uploads MUST always start PRIVATE regardless of accessMode
        assertThat(captor.getValue().visibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);
        assertThat(captor.getValue().clientTag()).isEqualTo("screen.subtitle:" + entryId);
    }

    @Test
    void safeSubtitleReplacementPreservesOldAssetOnInvalidUploadAndSwapsAtomicallyOnValidUpload() {
        Instant now = Instant.parse("2026-12-06T12:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID subtitleId = UUID.randomUUID();
        UUID oldAssetId = UUID.randomUUID();
        UUID newAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now
        );
        ScreenEntrySubtitle existing = ScreenEntrySubtitle.createDraft(
                subtitleId, entryId, oldAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        existing.publish(now);

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class)
        );

        // 1. Invalid SRT replacement fails BEFORE touching Media or DB; existing subtitle remains untouched!
        byte[] srtBytes = INVALID_SRT.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                titleId, entryId, subtitleId, new ByteArrayInputStream(srtBytes), srtBytes.length, "text/srt", "bad.srt"
        )).isInstanceOf(IllegalArgumentException.class);
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());
        assertThat(existing.getSubtitleMediaAssetId()).isEqualTo(oldAssetId);

        // 2. Valid WebVTT replacement swaps media asset atomically while preserving PUBLISHED status & metadata
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findById(subtitleId)).thenReturn(Optional.of(existing));
        when(subtitleRepository.findByIdForUpdate(subtitleId)).thenReturn(Optional.of(existing));
        when(trackMediaContractPort.uploadWebVttSubtitleAsset(
                any(InputStream.class), anyLong(), eq("vi-v2.vtt"), eq(ScreenTrackAccessMode.PUBLIC), eq(entryId)
        )).thenReturn(newAssetId);
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newAssetId))
                .thenReturn(new ScreenTrackAssetSnapshot(newAssetId, 1, "text/vtt", null, "ACTIVE"));
        when(subtitleRepository.save(any(ScreenEntrySubtitle.class))).thenAnswer(inv -> inv.getArgument(0));

        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        ScreenEntrySubtitleDTO replaced = useCase.replaceSubtitleFile(
                titleId, entryId, subtitleId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "vi-v2.vtt"
        );
        assertThat(replaced.id()).isEqualTo(subtitleId);
        assertThat(replaced.subtitleMediaAssetId()).isEqualTo(newAssetId);
        assertThat(replaced.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(replaced.isDefault()).isTrue();
    }

    @Test
    void publicWatchExposesOnlyPublishedPublicActiveSubtitlesAndHidesDraftArchivedAndPrivate() {
        Instant now = Instant.parse("2026-12-06T12:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID pubSubAsset = UUID.randomUUID();
        UUID privSubAsset = UUID.randomUUID();
        UUID draftSubAsset = UUID.randomUUID();
        UUID archivedSubAsset = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        title.publish(now);
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, videoAssetId, null, 120L, now
        );
        entry.publish(now);

        ScreenEntrySubtitle pubSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, pubSubAsset, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        pubSub.publish(now);

        ScreenEntrySubtitle privSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, privSubAsset, "en", "VIP Sub", ScreenTrackAccessMode.PRIVATE, false, 1, now
        );
        privSub.publish(now);

        ScreenEntrySubtitle draftSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, draftSubAsset, "zh", "Draft Sub", ScreenTrackAccessMode.PUBLIC, false, 2, now
        );

        ScreenEntrySubtitle archivedSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, archivedSubAsset, "ja", "Archived Sub", ScreenTrackAccessMode.PUBLIC, false, 3, now
        );
        archivedSub.archive(now);

        when(titleRepository.findPublishedBySlug("kiem-lai")).thenReturn(Optional.of(title));
        when(entryRepository.findPublishedByTitleIdAndSlug(titleId, "tap-1")).thenReturn(Optional.of(entry));
        when(videoDeliveryPort.resolvePlaybackDelivery(videoAssetId))
                .thenReturn(Optional.of(new ScreenPlaybackDeliveryInfo(videoAssetId, "/media/assets/" + videoAssetId + "/content", "video/mp4")));
        when(entryRepository.findPublishedByTitleId(titleId)).thenReturn(List.of(entry));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of(pubSub, privSub, draftSub, archivedSub));
        when(trackMediaContractPort.findActiveAssetVersion(pubSubAsset, "DOCUMENT"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(pubSubAsset, 1, true)));

        GetPublicScreenWatchUseCase watchUseCase = new GetPublicScreenWatchUseCase(
                titleRepository, entryRepository, videoDeliveryPort,
                (a, w) -> Optional.empty(), subtitleRepository, trackMediaContractPort
        );

        PublicScreenWatchDTO dto = watchUseCase.execute("kiem-lai", "tap-1");
        assertThat(dto.subtitles()).hasSize(1);
        assertThat(dto.subtitles().get(0).subtitleId()).isEqualTo(pubSub.getId());
        assertThat(dto.subtitles().get(0).languageCode()).isEqualTo("vi");
        assertThat(dto.subtitles().get(0).url()).isEqualTo("/media/assets/" + pubSubAsset + "/content");
    }

    @Test
    void adminSubtitlePreviewLoadsScopedDraftAndPrivateSubtitlesWithoutMutatingVisibilityAndRejectsCrossEntry() {
        Instant now = Instant.parse("2026-12-08T06:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID otherEntryId = UUID.randomUUID();
        UUID subtitleId = UUID.randomUUID();
        UUID subAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now
        );
        ScreenEntrySubtitle draftPrivateSub = ScreenEntrySubtitle.createDraft(
                subtitleId, entryId, subAssetId, "vi", "Tiếng Việt Nháp", ScreenTrackAccessMode.PRIVATE, false, 0, now
        );

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class)
        );

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findById(subtitleId)).thenReturn(Optional.of(draftPrivateSub));
        byte[] validBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        WebVttVersionReference versionRef = new WebVttVersionReference(subAssetId, 1, "sha256-test", validBytes.length);
        when(trackMediaContractPort.resolveWebVttSubtitleVersion(subAssetId, ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES))
                .thenReturn(Optional.of(versionRef));
        when(trackMediaContractPort.readWebVttSubtitleContent(versionRef, ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES))
                .thenReturn(Optional.of(new WebVttContentPayload(subAssetId, 1, "sha256-test", validBytes)));

        WebVttContentPayload previewPayload = useCase.loadSubtitlePreviewContent(titleId, entryId, subtitleId);
        assertThat(new String(previewPayload.content(), StandardCharsets.UTF_8)).isEqualTo(VALID_VTT);
        verify(subtitleRepository, never()).save(any());
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());

        // Cross-entry subtitle must fail closed with 404 (ScreenMediaAssetNotFoundException)
        ScreenEntry otherEntry = ScreenEntry.createDraft(
                otherEntryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", now
        );
        when(entryRepository.findById(otherEntryId)).thenReturn(Optional.of(otherEntry));
        assertThatThrownBy(() -> useCase.loadSubtitlePreviewContent(titleId, otherEntryId, subtitleId))
                .isInstanceOf(ScreenMediaAssetNotFoundException.class);
    }

    @Test
    void cp02R2SubtitlePreviewExecutesMetadataInReadOnlyTransactionAndBinaryReadStrictlyOutsideTransaction() throws Exception {
        // Method itself must NOT carry @Transactional so remote binary I/O never holds a DB connection
        var method = ManageScreenEntryTracksUseCase.class.getMethod("loadSubtitlePreviewContent", UUID.class, UUID.class, UUID.class);
        assertThat(method.getAnnotation(org.springframework.transaction.annotation.Transactional.class)).isNull();

        Instant now = Instant.parse("2026-12-08T07:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID subtitleId = UUID.randomUUID();
        UUID subAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now
        );
        ScreenEntrySubtitle subtitle = ScreenEntrySubtitle.createDraft(
                subtitleId, entryId, subAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PRIVATE, false, 0, now
        );

        var txEvents = new java.util.ArrayList<String>();
        var trackingTxManager = new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() { return new Object(); }
            @Override
            protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
                txEvents.add("BEGIN:readOnly=" + definition.isReadOnly());
            }
            @Override
            protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                txEvents.add("COMMIT");
            }
            @Override
            protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
                txEvents.add("ROLLBACK");
            }
        };

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class), trackingTxManager
        );

        byte[] validBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        WebVttVersionReference versionRef = new WebVttVersionReference(subAssetId, 1, "sha256-tx-test", validBytes.length);

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findById(subtitleId)).thenReturn(Optional.of(subtitle));
        when(trackMediaContractPort.resolveWebVttSubtitleVersion(subAssetId, ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES))
                .thenAnswer(inv -> {
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                    txEvents.add("PHASE_A_METADATA");
                    return Optional.of(versionRef);
                });
        when(trackMediaContractPort.readWebVttSubtitleContent(versionRef, ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES))
                .thenAnswer(inv -> {
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    txEvents.add("PHASE_B_BINARY_READ");
                    return Optional.of(new WebVttContentPayload(subAssetId, 1, "sha256-tx-test", validBytes));
                });

        WebVttContentPayload payload = useCase.loadSubtitlePreviewContent(titleId, entryId, subtitleId);
        assertThat(payload.content()).isEqualTo(validBytes);
        assertThat(txEvents).containsExactly(
                "BEGIN:readOnly=true",
                "PHASE_A_METADATA",
                "COMMIT",
                "PHASE_B_BINARY_READ"
        );
    }

    @Test
    void adapterLoadsWebVttSubtitleContentFromMediaContractWithoutMutatingVisibility() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-08T06:00:00Z");
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);

        MediaVersionDTO version = new MediaVersionDTO(
                versionId, assetId, 1, null, "text/vtt", vttBytes.length, "vi.vtt", now
        );
        MediaAssetDetailDTO detail = new MediaAssetDetailDTO(
                assetId, MediaTypeDTO.DOCUMENT, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE,
                1, now, now, version
        );
        MediaAssetVersionSnapshotDTO snapshot = new MediaAssetVersionSnapshotDTO(
                assetId, 1, "sha256-hash", "text/vtt", vttBytes.length, "vi.vtt"
        );
        MediaAssetVersionContentDTO opened = new MediaAssetVersionContentDTO(
                assetId, 1, "sha256-hash", "text/vtt", vttBytes.length, new ByteArrayInputStream(vttBytes)
        );

        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(detail));
        when(mediaContract.getCurrentVersionSnapshot(assetId)).thenReturn(Optional.of(snapshot));
        when(mediaContract.openVersionContent(new MediaAssetVersionReferenceDTO(assetId, 1, "sha256-hash")))
                .thenReturn(opened);

        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);
        Optional<WebVttContentPayload> payload = adapter.loadWebVttSubtitleContent(assetId, ScreenWebVttUploadValidator.MAX_WEBVTT_SIZE_BYTES);
        assertThat(payload).isPresent();
        assertThat(payload.get().content()).isEqualTo(vttBytes);
        assertThat(payload.get().versionNumber()).isEqualTo(1);
        verify(mediaContract, never()).changeVisibility(any());
    }
}
