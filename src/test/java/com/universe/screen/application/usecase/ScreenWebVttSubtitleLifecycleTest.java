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
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), any(), any(), any());
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());
        assertThat(existing.getSubtitleMediaAssetId()).isEqualTo(oldAssetId);

        // 2. Valid WebVTT replacement swaps media asset atomically while preserving PUBLISHED status & metadata
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findById(subtitleId)).thenReturn(Optional.of(existing));
        when(subtitleRepository.findByIdForUpdate(subtitleId)).thenReturn(Optional.of(existing));
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(
                any(InputStream.class), anyLong(), eq("vi-v2.vtt"), eq(ScreenTrackAccessMode.PUBLIC), eq(entryId)
        )).thenReturn(ScreenTrackMediaContractPort.UploadedSubtitleAsset.newlyAllocated(newAssetId));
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

    @Test
    void imp06ValidatorEnforcesWebVttCueSyntaxIntervalsSettingsAndRejectsUnsafeConstructs() {
        // Valid complex WebVTT: header metadata, NOTE, REGION, safe STYLE ::cue, cue ID, overlapping cues, cue settings, multiline
        String complexValid = """
                WEBVTT - Kiếm Lai Phụ Đề
                Kind: captions
                Language: vi

                REGION
                id:top-region
                width:80%

                STYLE
                /* kiemlai-vtt-formatter-v1 */
                ::cue {
                  color: #ffffff;
                  background-color: rgba(0, 0, 0, 0.65);
                  text-shadow: 0 2px 6px rgba(0, 0, 0, 0.85);
                }

                NOTE Overlapping cues and header metadata are valid W3C WebVTT.

                cue-1
                00:00:01.000 --> 00:00:04.500 line:74% position:50% size:88% align:center
                Dòng 1: Trần Bình An bước vào thành.
                Dòng 2: Nâng cao tránh chữ cứng.

                00:00:03.000 --> 00:00:06.250 line:12% align:start
                Câu chồng thời gian hợp lệ.
                """;
        byte[] complexBytes = complexValid.getBytes(StandardCharsets.UTF_8);
        var validRes = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(complexBytes), complexBytes.length, "text/vtt", "complex.vtt"
        );
        assertThat(validRes.canonicalMimeType()).isEqualTo("text/vtt");

        // Header-only WEBVTT (0 cues) is valid
        byte[] headerOnly = "WEBVTT\n\n".getBytes(StandardCharsets.UTF_8);
        assertThat(ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(headerOnly), headerOnly.length, "text/vtt", "empty.vtt"
        ).sizeBytes()).isEqualTo(headerOnly.length);

        // Reversed/equal timing interval rejected
        byte[] equalTiming = "WEBVTT\n\n00:00:04.000 --> 00:00:04.000\nInvalid\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(equalTiming), equalTiming.length, "text/vtt", "eq.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strictly greater");

        // Invalid minutes/seconds >= 60 rejected
        byte[] badRange = "WEBVTT\n\n00:00:65.000 --> 00:01:02.000\nBad seconds\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(badRange), badRange.length, "text/vtt", "bad-range.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("00..59");

        // Unknown cue setting rejected
        byte[] badSetting = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000 evil:123\nHello\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(badSetting), badSetting.length, "text/vtt", "bad-setting.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cue setting");

        // Unsafe STYLE block (url()/javascript:) rejected
        byte[] unsafeStyle = "WEBVTT\n\nSTYLE\n::cue { background-image: url(https://evil.example/x); }\n\n00:00:01.000 --> 00:00:02.000\nHi\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(unsafeStyle), unsafeStyle.length, "text/vtt", "unsafe-style.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("STYLE");

        // Raw <script> or inline event handler in cue payload rejected
        byte[] xssCue = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n<script>alert(1)</script>\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(xssCue), xssCue.length, "text/vtt", "xss.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsafe");

        byte[] onErrorCue = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n<img src=x onerror=alert(1)>\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(onErrorCue), onErrorCue.length, "text/vtt", "onerror.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsafe");

        // Stray non-timing block without arrow rejected
        byte[] strayText = "WEBVTT\n\nNot a cue timing line at all\n".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(strayText), strayText.length, "text/vtt", "stray.vtt"
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void imp02imp03imp04imp05EnforcesLanguageUniquenessCompensationStaleGuardAndPresentationUpdate() {
        Instant now = Instant.parse("2026-12-09T03:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingSubId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        UUID uploadedAssetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now
        );
        ScreenEntrySubtitle existingPublishedVi = ScreenEntrySubtitle.createDraft(
                existingSubId, entryId, existingAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        existingPublishedVi.publish(now);

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class)
        );

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of(existingPublishedVi));
        when(subtitleRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of(existingPublishedVi));

        // IMP-03: Duplicate active canonical language fails fast BEFORE uploading binary
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "vi-dup.vtt", " VI ", "Tiếng Việt 2", ScreenTrackAccessMode.PUBLIC, false, 1
        )).isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class)
                .hasMessageContaining("đã có phụ đề cho ngôn ngữ này");
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), any(), any(), any());
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());

        // IMP-04: Uploading a DRAFT subtitle with isDefault=true cannot silently override a PUBLISHED default
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "en.vtt", "en", "English", ScreenTrackAccessMode.PUBLIC, true, 1
        )).isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class)
                .hasMessageContaining("mặc định");

        // IMP-02: Persistence failure after upload triggers best-effort MediaAsset compensation and rethrows original error
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("en.vtt"), eq(ScreenTrackAccessMode.PUBLIC), eq(entryId)))
                .thenReturn(ScreenTrackMediaContractPort.UploadedSubtitleAsset.newlyAllocated(uploadedAssetId));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(uploadedAssetId))
                .thenReturn(new ScreenTrackAssetSnapshot(uploadedAssetId, 1, "text/vtt", null, "ACTIVE"));
        when(subtitleRepository.save(any(ScreenEntrySubtitle.class)))
                .thenThrow(new IllegalStateException("Simulated DB failure"));

        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "en.vtt", "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Simulated DB failure");
        verify(trackMediaContractPort).tryCompensateUnreferencedSubtitleAsset(uploadedAssetId);

        // IMP-02: Stale expectedCurrentMediaAssetId rejected with 409 BEFORE upload
        when(subtitleRepository.findById(existingSubId)).thenReturn(Optional.of(existingPublishedVi));
        assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                titleId, entryId, existingSubId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "vi-stale.vtt", UUID.randomUUID()
        )).isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class);

        // IMP-05: updateSubtitlePresentation updates displayLabel, isDefault, displayOrder cleanly
        when(subtitleRepository.save(any(ScreenEntrySubtitle.class))).thenAnswer(inv -> inv.getArgument(0));
        ScreenEntrySubtitleDTO updated = useCase.updateSubtitlePresentation(
                titleId, entryId, existingSubId, "Tiếng Việt (Chuẩn)", true, 3
        );
        assertThat(updated.displayLabel()).isEqualTo("Tiếng Việt (Chuẩn)");
        assertThat(updated.isDefault()).isTrue();
        assertThat(updated.displayOrder()).isEqualTo(3);
    }

    @Test
    void imp01AdminPreviewPlaybackResolvesHlsForLocalFirstDraftAndPublishedEntriesWithoutMutatingState() {
        Instant now = Instant.parse("2026-12-10T03:15:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID audioTrackId = UUID.randomUUID();

        ScreenTitle draftTitle = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry draftEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, videoAssetId, null, 1500L, now
        );
        com.universe.screen.domain.ScreenEntryAudioTrack audioTrack = com.universe.screen.domain.ScreenEntryAudioTrack.createDraft(
                audioTrackId, entryId, audioAssetId, com.universe.screen.domain.ScreenTrackKind.ORIGINAL,
                "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );

        var hybridPlaybackPort = mock(com.universe.screen.application.ports.ScreenHybridPlaybackPort.class);
        var entitlementPort = mock(com.universe.screen.application.ports.ScreenTrackEntitlementPort.class);
        GetScreenHybridPlaybackUseCase playbackUseCase = new GetScreenHybridPlaybackUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                entitlementPort, hybridPlaybackPort, trackMediaContractPort
        );

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(draftTitle));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(hybridPlaybackPort.isHybridPlaybackEnabled()).thenReturn(true);
        when(trackMediaContractPort.findActiveAssetVersion(videoAssetId, "VIDEO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(videoAssetId, 1, false)));
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(audioTrack));
        when(trackMediaContractPort.findActiveAssetVersion(audioAssetId, "AUDIO"))
                .thenReturn(Optional.of(new ActiveAssetVersionInfo(audioAssetId, 1, false)));
        when(hybridPlaybackPort.composeAuthorizedMasterPlaylist(eq(entryId), eq(videoAssetId), eq(1), eq(null), any(), any()))
                .thenReturn(Optional.of("#EXTM3U\n#EXT-X-VERSION:7\n"));

        var status = playbackUseCase.getAdminPreviewPlaybackStatus(titleId, entryId);
        assertThat(status.available()).isTrue();
        assertThat(status.mode()).isEqualTo("HLS");
        assertThat(status.manifestUrl()).isEqualTo("/admin/screen/titles/" + titleId + "/entries/" + entryId + "/tracks/preview-manifest.m3u8");
        assertThat(playbackUseCase.getAdminPreviewMasterPlaylist(titleId, entryId))
                .contains("#EXTM3U\n#EXT-X-VERSION:7\n");
    }

    @Test
    void r2TransactionSafetyCompensatesOnlyOnDefinitiveRollbackAndPreservesOnCommitUncertainReusedOrOuterTx() {
        Instant now = Instant.parse("2026-12-09T04:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingSubId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now);
        ScreenEntrySubtitle existingSub = ScreenEntrySubtitle.createDraft(
                existingSubId, entryId, existingAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, false, 0, now
        );

        // Helper configurable transaction manager simulating real commit, rollback, flush/commit rollback, and uncertain STATUS_UNKNOWN
        var commitBehavior = new java.util.concurrent.atomic.AtomicReference<String>("COMMIT");
        var txManager = new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {}
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                String mode = commitBehavior.get();
                if ("COMMIT_FAIL_ROLLBACK".equals(mode)) {
                    throw new org.springframework.dao.DataIntegrityViolationException("Simulated flush/commit constraint rollback");
                }
                if ("COMMIT_UNCERTAIN".equals(mode)) {
                    throw new org.springframework.transaction.TransactionSystemException("Simulated uncertain commit socket drop") {
                    };
                }
            }
            @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
        };
        // Note: Spring's AbstractPlatformTransactionManager triggers afterCompletion(STATUS_ROLLED_BACK) on doCommit
        // RuntimeException ONLY when rollbackOnCommitFailure is true; when false (default), doCommit TransactionSystemException
        // triggers STATUS_UNKNOWN (uncertain outcome)!

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class), txManager
        );

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of());
        when(subtitleRepository.save(any(ScreenEntrySubtitle.class))).thenAnswer(inv -> inv.getArgument(0));

        // 1. Successful commit NEVER calls compensation
        UUID assetCommitOk = UUID.randomUUID();
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("ok.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(assetCommitOk, true));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(assetCommitOk))
                .thenReturn(new ScreenTrackAssetSnapshot(assetCommitOk, 1, "text/vtt", null, "ACTIVE"));
        useCase.uploadAndAttachSubtitle(titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "ok.vtt", "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1);
        verify(trackMediaContractPort, never()).tryCompensateUnreferencedSubtitleAsset(assetCommitOk);

        // 2. Active outer transaction rejected fail-closed BEFORE any upload
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                    titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "outer.vtt", "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1
            )).isInstanceOf(IllegalStateException.class).hasMessageContaining("outside an active database transaction");
            assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                    titleId, entryId, existingSubId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "outer-rep.vtt"
            )).isInstanceOf(IllegalStateException.class).hasMessageContaining("outside an active database transaction");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        // 3. Uncertain commit outcome (STATUS_UNKNOWN) MUST PRESERVE uploaded asset (NO compensation!)
        commitBehavior.set("COMMIT_UNCERTAIN");
        txManager.setRollbackOnCommitFailure(false);
        UUID assetUncertain = UUID.randomUUID();
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("uncertain.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(assetUncertain, true));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(assetUncertain))
                .thenReturn(new ScreenTrackAssetSnapshot(assetUncertain, 1, "text/vtt", null, "ACTIVE"));
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "uncertain.vtt", "ja", "Japanese", ScreenTrackAccessMode.PUBLIC, false, 2
        )).isInstanceOf(org.springframework.transaction.TransactionSystemException.class);
        verify(trackMediaContractPort, never()).tryCompensateUnreferencedSubtitleAsset(assetUncertain);

        // 4. Flush/commit failure with definitive rollback (rollbackOnCommitFailure=true -> STATUS_ROLLED_BACK) DOES compensate!
        commitBehavior.set("COMMIT_FAIL_ROLLBACK");
        txManager.setRollbackOnCommitFailure(true);
        UUID assetCommitRollback = UUID.randomUUID();
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("flush-rb.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(assetCommitRollback, true));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(assetCommitRollback))
                .thenReturn(new ScreenTrackAssetSnapshot(assetCommitRollback, 1, "text/vtt", null, "ACTIVE"));
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "flush-rb.vtt", "ko", "Korean", ScreenTrackAccessMode.PUBLIC, false, 3
        )).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        verify(trackMediaContractPort).tryCompensateUnreferencedSubtitleAsset(assetCommitRollback);

        // 5. Reused / non-newly-allocated asset is NEVER compensated even on definitive rollback
        UUID assetReused = UUID.randomUUID();
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("reused.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(assetReused, false));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(assetReused))
                .thenReturn(new ScreenTrackAssetSnapshot(assetReused, 2, "text/vtt", null, "ACTIVE"));
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "reused.vtt", "fr", "French", ScreenTrackAccessMode.PUBLIC, false, 4
        )).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        verify(trackMediaContractPort, never()).tryCompensateUnreferencedSubtitleAsset(assetReused);

        // 6. Compensation failure preserves primary exception untouched
        UUID assetCompFail = UUID.randomUUID();
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("compfail.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(assetCompFail, true));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(assetCompFail))
                .thenReturn(new ScreenTrackAssetSnapshot(assetCompFail, 1, "text/vtt", null, "ACTIVE"));
        when(trackMediaContractPort.tryCompensateUnreferencedSubtitleAsset(assetCompFail))
                .thenThrow(new RuntimeException("Compensation DB timeout"));
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "compfail.vtt", "de", "German", ScreenTrackAccessMode.PUBLIC, false, 5
        )).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("Simulated flush/commit constraint rollback");

        // 7. Adapter ownership guard refuses to delete non-v1 or PUBLIC or referenced Media assets
        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);
        UUID publicOrMultiVerId = UUID.randomUUID();
        MediaVersionDTO v2 = new MediaVersionDTO(UUID.randomUUID(), publicOrMultiVerId, 2, null, "text/vtt", 100L, "v2.vtt", now);
        when(mediaContract.getAssetDetail(publicOrMultiVerId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                publicOrMultiVerId, MediaTypeDTO.DOCUMENT, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 2, now, now, v2
        )));
        assertThat(adapter.tryCompensateUnreferencedSubtitleAsset(publicOrMultiVerId)).isFalse();
        verify(mediaContract, never()).delete(publicOrMultiVerId);

        UUID referencedId = UUID.randomUUID();
        MediaVersionDTO v1 = new MediaVersionDTO(UUID.randomUUID(), referencedId, 1, null, "text/vtt", 100L, "v1.vtt", now);
        when(mediaContract.getAssetDetail(referencedId)).thenReturn(Optional.of(new MediaAssetDetailDTO(
                referencedId, MediaTypeDTO.DOCUMENT, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, now, now, v1
        )));
        org.mockito.Mockito.doThrow(new com.universe.media.contracts.exceptions.MediaAssetReferencedException(referencedId, "Still referenced"))
                .when(mediaContract).delete(referencedId);
        assertThat(adapter.tryCompensateUnreferencedSubtitleAsset(referencedId)).isFalse();

        // 8. Adapter refuses compensation when getAssetDetail is unavailable (never deletes uninspectable asset)
        UUID absentDetailId = UUID.randomUUID();
        when(mediaContract.getAssetDetail(absentDetailId)).thenReturn(Optional.empty());
        assertThat(adapter.tryCompensateUnreferencedSubtitleAsset(absentDetailId)).isFalse();
        verify(mediaContract, never()).delete(absentDetailId);
    }

    @Test
    void conservativeOwnershipUsesMediaContractAuthorityPreservesUnknownOrReusedAndForbidsDuplicateFallbackUpload() {
        Instant now = Instant.parse("2026-12-10T06:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID subId = UUID.randomUUID();
        UUID existingSubAssetId = UUID.randomUUID();
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);

        // 1. Adapter uses UploadMediaAssetResponseDTO as sole authority — NEVER infers ownership from getAssetDetail
        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);

        UUID confirmedNewId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any()))
                .thenReturn(UploadMediaAssetResponseDTO.newlyAllocated(confirmedNewId));
        ScreenTrackMediaContractPort.UploadedSubtitleAsset confirmedResult = adapter.uploadWebVttSubtitleAssetWithOwnership(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "new.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );
        assertThat(confirmedResult.assetId()).isEqualTo(confirmedNewId);
        assertThat(confirmedResult.newlyAllocated()).isTrue();
        verify(mediaContract, never()).getAssetDetail(confirmedNewId);

        // Unknown ownership (1-arg DTO with newlyAllocated=null) MUST report newlyAllocated=false even if asset looks PRIVATE/ACTIVE/DOCUMENT/v1
        UUID unknownOwnerId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any()))
                .thenReturn(new UploadMediaAssetResponseDTO(unknownOwnerId));
        ScreenTrackMediaContractPort.UploadedSubtitleAsset unknownResult = adapter.uploadWebVttSubtitleAssetWithOwnership(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "unknown.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );
        assertThat(unknownResult.assetId()).isEqualTo(unknownOwnerId);
        assertThat(unknownResult.newlyAllocated()).isFalse();
        verify(mediaContract, never()).getAssetDetail(unknownOwnerId);

        // Explicitly reused asset (newlyAllocated=Boolean.FALSE) MUST report newlyAllocated=false
        UUID reusedOwnerId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any()))
                .thenReturn(new UploadMediaAssetResponseDTO(reusedOwnerId, Boolean.FALSE));
        ScreenTrackMediaContractPort.UploadedSubtitleAsset reusedResult = adapter.uploadWebVttSubtitleAssetWithOwnership(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "reused.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );
        assertThat(reusedResult.assetId()).isEqualTo(reusedOwnerId);
        assertThat(reusedResult.newlyAllocated()).isFalse();

        // 2. Conservative default port implementation reports newlyAllocated=false when delegating to legacy uploadWebVttSubtitleAsset
        UUID legacyPortAssetId = UUID.randomUUID();
        ScreenTrackMediaContractPort legacyPort = new ScreenTrackMediaContractPort() {
            @Override
            public ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId) {
                throw new UnsupportedOperationException();
            }
            @Override
            public ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId) {
                throw new UnsupportedOperationException();
            }
            @Override
            public UUID uploadWebVttSubtitleAsset(InputStream c, long s, String f, ScreenTrackAccessMode m, UUID e) {
                return legacyPortAssetId;
            }
        };
        ScreenTrackMediaContractPort.UploadedSubtitleAsset legacyResult = legacyPort.uploadWebVttSubtitleAssetWithOwnership(
                new ByteArrayInputStream(vttBytes), vttBytes.length, "legacy.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );
        assertThat(legacyResult.assetId()).isEqualTo(legacyPortAssetId);
        assertThat(legacyResult.newlyAllocated()).isFalse();

        // 3. Missing upload result fails closed WITHOUT triggering any duplicate uploadWebVttSubtitleAsset fallback!
        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now);
        ScreenEntrySubtitle existingSub = ScreenEntrySubtitle.createDraft(
                subId, entryId, existingSubAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, false, 0, now
        );
        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class)
        );
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findById(subId)).thenReturn(Optional.of(existingSub));

        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("null-res.vtt"), any(), eq(entryId)))
                .thenReturn(null);
        assertThatThrownBy(() -> useCase.uploadAndAttachSubtitle(
                titleId, entryId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "null-res.vtt", "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("empty subtitle asset result");
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());

        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("null-rep.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(null, true));
        assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                titleId, entryId, subId, new ByteArrayInputStream(vttBytes), vttBytes.length,
                "text/vtt", "null-rep.vtt"
        )).isInstanceOf(IllegalStateException.class).hasMessageContaining("empty replacement subtitle asset result");
        verify(trackMediaContractPort, never()).uploadWebVttSubtitleAsset(any(), anyLong(), any(), any(), any());
    }

    @Test
    void r3ReplacementWithoutClientExpectationAndPublishArchiveFenceAgainstStalePreliminaryAsset() {
        Instant now = Instant.parse("2026-12-09T05:00:00Z");
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID subId = UUID.randomUUID();
        UUID staleAssetId = UUID.randomUUID();
        UUID concurrentlyCommittedAssetId = UUID.randomUUID();
        UUID newlyUploadedAssetId = UUID.randomUUID();
        byte[] vttBytes = VALID_VTT.getBytes(StandardCharsets.UTF_8);

        ScreenTitle title = ScreenTitle.createDraft(titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now);
        title.publish(now);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", now);
        entry.publish(now);

        ScreenEntrySubtitle preliminarySnapshot = ScreenEntrySubtitle.createDraft(
                subId, entryId, staleAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        preliminarySnapshot.publish(now);
        ScreenEntrySubtitle lockedUpdatedSubtitle = ScreenEntrySubtitle.createDraft(
                subId, entryId, concurrentlyCommittedAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, now
        );
        lockedUpdatedSubtitle.publish(now);

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, mock(ScreenHlsTrackTransitionPort.class)
        );

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subtitleRepository.findById(subId)).thenReturn(Optional.of(preliminarySnapshot));
        when(subtitleRepository.findByIdForUpdate(subId)).thenReturn(Optional.of(lockedUpdatedSubtitle));
        when(trackMediaContractPort.uploadWebVttSubtitleAssetWithOwnership(any(), anyLong(), eq("stale-race.vtt"), any(), eq(entryId)))
                .thenReturn(new ScreenTrackMediaContractPort.UploadedSubtitleAsset(newlyUploadedAssetId, true));
        when(trackMediaContractPort.lockAndValidateWebVttSubtitleAsset(newlyUploadedAssetId))
                .thenReturn(new ScreenTrackAssetSnapshot(newlyUploadedAssetId, 1, "text/vtt", null, "ACTIVE"));

        // 1. Replace WITHOUT expectedCurrentMediaAssetId (null) still rejects when preliminary asset changed before lock!
        assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                titleId, entryId, subId, new ByteArrayInputStream(vttBytes), vttBytes.length, "text/vtt", "stale-race.vtt"
        )).isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class);
        verify(subtitleRepository, never()).save(any());
        verify(trackMediaContractPort, never()).changeSubtitleAssetVisibility(any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(trackMediaContractPort).tryCompensateUnreferencedSubtitleAsset(newlyUploadedAssetId);

        // 2. publishSubtitle & archiveSubtitle reject when preliminary asset changed before T6 lock
        assertThatThrownBy(() -> useCase.publishSubtitle(titleId, entryId, subId))
                .isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class);
        assertThatThrownBy(() -> useCase.archiveSubtitle(titleId, entryId, subId))
                .isInstanceOf(com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException.class);
        verify(trackMediaContractPort, never()).changeSubtitleAssetVisibility(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void validatorAcceptsH7BManagedTypographyLineHeightAndAuthorStyleLockWhileRejectingUnsafeCss() throws Exception {
        String h7bVtt = """
                WEBVTT

                STYLE
                /* kiemlai-vtt-formatter-v1; track-style=1 */
                ::cue {
                  background-color: transparent;
                }
                ::cue(.kl-ul) {
                  font-family: "Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif;
                  font-size: 100%;
                  color: #ffffff;
                  background-color: rgba(0, 0, 0, 0.55);
                }
                ::cue(.kl-lock) {
                  font-family: "Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif;
                  font-size: 100%;
                  color: #ffffff;
                  background-color: rgba(0, 0, 0, 0.55);
                }
                ::cue(.kl-c0) {
                  font-family: "Charm", "Noto Serif", Georgia, cursive;
                  font-size: 130%;
                  line-height: 1.05;
                  color: #fef08a;
                  background-color: transparent;
                }

                00:04:17.000 --> 00:04:19.500 line:25%,start position:8%,line-left align:start size:40%
                <c.kl-c0.kl-lock>Trần
                <b>Bình</b>
                An</c>

                00:04:17.000 --> 00:04:19.500 line:88%,end position:50% align:center size:88%
                <c.kl-ul>Kiếm khí dài ba vạn dặm.</c>
                """;
        byte[] bytes = h7bVtt.getBytes(StandardCharsets.UTF_8);
        var res = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(bytes), bytes.length, "text/vtt", "ep1-h7b.vtt"
        );
        assertThat(res.canonicalMimeType()).isEqualTo("text/vtt");
        assertThat(res.sizeBytes()).isEqualTo(bytes.length);

        // H7B Corrective01: explicit default line-height reset (::cue(.kl-tr) + line-height: normal) and explicit lock-intent metadata (cue-ul=0; cue-lock=...)
        String h7bCorrectiveVtt = """
                WEBVTT

                STYLE
                /* kiemlai-vtt-formatter-v1; cue-ul=0 */
                ::cue {
                  font-family: "Be Vietnam Pro", "Segoe UI", "Noto Sans", Arial, sans-serif;
                  font-size: 100%;
                  color: #ffffff;
                  background-color: rgba(0, 0, 0, 0.55);
                }
                ::cue(.kl-tr) {
                  line-height: 1.85;
                }
                ::cue(.kl-c0) {
                  line-height: normal;
                }

                00:00:01.000 --> 00:00:03.000
                <c.kl-c0.kl-tr>Trần Bình An
                Thiếu niên tiểu trấn</c>

                00:00:04.000 --> 00:00:06.000
                <c.kl-tr>Kiếm khí dài ba vạn dặm.</c>
                """;
        byte[] corrBytes = h7bCorrectiveVtt.getBytes(StandardCharsets.UTF_8);
        var corrRes = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(corrBytes), corrBytes.length, "text/vtt", "ep1-h7b-corr01.vtt"
        );
        assertThat(corrRes.canonicalMimeType()).isEqualTo("text/vtt");
        assertThat(corrRes.sizeBytes()).isEqualTo(corrBytes.length);

        // H7C0B: placement-only independent-layer WebVTT using backward-compatible NOTE intent marker
        String h7c0bPlacementOnlyVtt = """
                WEBVTT

                NOTE kiemlai-independent-layers-v1

                00:04:17.000 --> 00:04:19.500 line:24%,start position:18%,line-left align:start size:32%
                Trần
                Bình
                An

                00:04:17.000 --> 00:04:19.500 line:24%,start position:18%,line-left align:start size:34%
                Thiếu
                niên
                tiểu
                trấn
                """;
        byte[] h7c0bBytes = h7c0bPlacementOnlyVtt.getBytes(StandardCharsets.UTF_8);
        var h7c0bRes = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(h7c0bBytes), h7c0bBytes.length, "text/vtt", "ep1-h7c0b-placement-only.vtt"
        );
        assertThat(h7c0bRes.canonicalMimeType()).isEqualTo("text/vtt");
        assertThat(h7c0bRes.sizeBytes()).isEqualTo(h7c0bBytes.length);
        assertThat(new String(h7c0bRes.stream().readAllBytes(), StandardCharsets.UTF_8))
                .contains("NOTE kiemlai-independent-layers-v1")
                .contains("line:24%,start position:18%,line-left align:start size:32%");

        // H7C1: media-time-synchronized fade effects metadata stored in standard WebVTT NOTE kiemlai-effects-v1 block
        String h7c1EffectsVtt = """
                WEBVTT

                NOTE kiemlai-independent-layers-v1

                NOTE kiemlai-effects-v1
                track fadeIn=300 fadeOut=300
                cue 0 fadeIn=600 fadeOut=0
                cue 1 fadeIn=0 fadeOut=0

                00:04:17.000 --> 00:04:21.000 line:24%,start position:18%,line-left align:start size:32%
                Trần
                Bình
                An

                00:04:17.000 --> 00:04:21.000 line:88%,end position:50% align:center size:88%
                Kiếm khí dài ba vạn dặm.
                """;
        byte[] h7c1Bytes = h7c1EffectsVtt.getBytes(StandardCharsets.UTF_8);
        var h7c1Res = ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(h7c1Bytes), h7c1Bytes.length, "text/vtt", "ep1-h7c1-effects.vtt"
        );
        assertThat(h7c1Res.canonicalMimeType()).isEqualTo("text/vtt");
        assertThat(h7c1Res.sizeBytes()).isEqualTo(h7c1Bytes.length);
        assertThat(new String(h7c1Res.stream().readAllBytes(), StandardCharsets.UTF_8))
                .contains("NOTE kiemlai-independent-layers-v1")
                .contains("NOTE kiemlai-effects-v1")
                .contains("track fadeIn=300 fadeOut=300")
                .contains("cue 0 fadeIn=600 fadeOut=0")
                .contains("cue 1 fadeIn=0 fadeOut=0");

        String unsafeFontUrlVtt = """
                WEBVTT

                STYLE
                @font-face { font-family: 'Evil'; src: url('https://evil.example/a.woff2'); }

                00:00:01.000 --> 00:00:03.000
                Xin chào
                """;
        byte[] badBytes = unsafeFontUrlVtt.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ScreenWebVttUploadValidator.validateAndPrepare(
                new ByteArrayInputStream(badBytes), badBytes.length, "text/vtt", "unsafe.vtt"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsafe CSS directive");
    }
}
