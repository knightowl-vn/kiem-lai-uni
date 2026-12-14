package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScreenMediaAssetReferenceCheckAdapterTest {

    private static final UUID ASSET_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TRACK_ID_1 = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID TRACK_ID_2 = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID SUBTITLE_ID_1 = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID SUBTITLE_ID_2 = UUID.fromString("66666666-6666-6666-6666-666666666666");

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    @Mock
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;

    private ScreenMediaAssetReferenceCheckAdapter adapter;
    private ScreenAudioTrackMediaAssetReferenceCheckAdapter audioAdapter;
    private ScreenSubtitleMediaAssetReferenceCheckAdapter subtitleAdapter;

    @BeforeEach
    void setUp() {
        adapter = new ScreenMediaAssetReferenceCheckAdapter(entryRepository);
        audioAdapter = new ScreenAudioTrackMediaAssetReferenceCheckAdapter(audioTrackRepository);
        subtitleAdapter = new ScreenSubtitleMediaAssetReferenceCheckAdapter(subtitleRepository);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("null asset ID is treated as a safe no-op")
    void whenAssetIdIsNull_thenDoesNothing() {
        assertThatCode(() -> adapter.ensureNotReferenced(null))
                .doesNotThrowAnyException();

        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetIdForUpdate(null);
        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetId(null);
    }

    @Test
    @DisplayName("in active transaction: unreferenced asset passes without exception using locked read")
    void whenInTransaction_andAssetNotReferenced_thenPassesSuccessfully() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        when(entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID))
                .thenReturn(List.of());

        assertThatCode(() -> adapter.ensureNotReferenced(ASSET_ID))
                .doesNotThrowAnyException();

        verify(entryRepository).findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID);
        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetId(ASSET_ID);
    }

    @Test
    @DisplayName("in active transaction: referenced asset throws MediaAssetReferencedException with locked read")
    void whenInTransaction_andAssetIsReferenced_thenThrowsMediaAssetReferencedException() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        when(entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID))
                .thenReturn(List.of(ENTRY_ID));

        assertThatThrownBy(() -> adapter.ensureNotReferenced(ASSET_ID))
                .isInstanceOf(MediaAssetReferencedException.class)
                .hasMessageContaining(ASSET_ID.toString())
                .hasMessageContaining(ENTRY_ID.toString())
                .satisfies(ex -> {
                    MediaAssetReferencedException refEx = (MediaAssetReferencedException) ex;
                    assertThat(refEx.getErrorCode()).isEqualTo("MEDIA_ASSET_REFERENCED");
                    assertThat(refEx.getMediaAssetId()).isEqualTo(ASSET_ID);
                });

        verify(entryRepository).findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID);
        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetId(ASSET_ID);
    }

    @Test
    @DisplayName("outside transaction: unreferenced asset passes without exception using non-locking read")
    void whenOutsideTransaction_andAssetNotReferenced_thenPassesSuccessfully() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        when(entryRepository.findEntryIdsByVideoMediaAssetId(ASSET_ID))
                .thenReturn(List.of());

        assertThatCode(() -> adapter.ensureNotReferenced(ASSET_ID))
                .doesNotThrowAnyException();

        verify(entryRepository).findEntryIdsByVideoMediaAssetId(ASSET_ID);
        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID);
    }

    @Test
    @DisplayName("outside transaction: referenced asset throws MediaAssetReferencedException using non-locking read")
    void whenOutsideTransaction_andAssetIsReferenced_thenThrowsMediaAssetReferencedException() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        when(entryRepository.findEntryIdsByVideoMediaAssetId(ASSET_ID))
                .thenReturn(List.of(ENTRY_ID));

        assertThatThrownBy(() -> adapter.ensureNotReferenced(ASSET_ID))
                .isInstanceOf(MediaAssetReferencedException.class)
                .hasMessageContaining(ASSET_ID.toString())
                .hasMessageContaining(ENTRY_ID.toString())
                .satisfies(ex -> {
                    MediaAssetReferencedException refEx = (MediaAssetReferencedException) ex;
                    assertThat(refEx.getErrorCode()).isEqualTo("MEDIA_ASSET_REFERENCED");
                    assertThat(refEx.getMediaAssetId()).isEqualTo(ASSET_ID);
                });

        verify(entryRepository).findEntryIdsByVideoMediaAssetId(ASSET_ID);
        verify(entryRepository, never()).findEntryIdsByVideoMediaAssetIdForUpdate(ASSET_ID);
    }

    @Test
    @DisplayName("supports declared media type VIDEO and rejects non-VIDEO types")
    void testSupportsMediaType() {
        assertThat(adapter.supports(MediaTypeDTO.VIDEO)).isTrue();
        assertThat(adapter.supports(MediaTypeDTO.IMAGE)).isFalse();
        assertThat(adapter.supports(MediaTypeDTO.AUDIO)).isFalse();
        assertThat(adapter.supports(MediaTypeDTO.DOCUMENT)).isFalse();
        assertThat(adapter.supports(null)).isFalse();
    }

    @Nested
    @DisplayName("ScreenAudioTrackMediaAssetReferenceCheckAdapter (REF-01 AUDIO)")
    class AudioTrackReferenceCheckTests {

        @Test
        @DisplayName("supports AUDIO exclusively")
        void supportsAudioOnly() {
            assertThat(audioAdapter.supports(MediaTypeDTO.AUDIO)).isTrue();
            assertThat(audioAdapter.supports(MediaTypeDTO.VIDEO)).isFalse();
            assertThat(audioAdapter.supports(MediaTypeDTO.IMAGE)).isFalse();
            assertThat(audioAdapter.supports(MediaTypeDTO.DOCUMENT)).isFalse();
            assertThat(audioAdapter.supports(null)).isFalse();
        }

        @Test
        @DisplayName("null audio asset ID is a safe no-op")
        void nullAudioAssetIdNoOp() {
            assertThatCode(() -> audioAdapter.ensureNotReferenced(null)).doesNotThrowAnyException();
            verify(audioTrackRepository, never()).findTrackIdsByAudioMediaAssetIdForUpdate(null);
            verify(audioTrackRepository, never()).findTrackIdsByAudioMediaAssetId(null);
        }

        @Test
        @DisplayName("in active transaction: unreferenced AUDIO passes using locked read")
        void inTxUnreferencedAudioPasses() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            when(audioTrackRepository.findTrackIdsByAudioMediaAssetIdForUpdate(ASSET_ID)).thenReturn(List.of());

            assertThatCode(() -> audioAdapter.ensureNotReferenced(ASSET_ID)).doesNotThrowAnyException();

            verify(audioTrackRepository).findTrackIdsByAudioMediaAssetIdForUpdate(ASSET_ID);
            verify(audioTrackRepository, never()).findTrackIdsByAudioMediaAssetId(ASSET_ID);
        }

        @Test
        @DisplayName("in active transaction: referenced or shared AUDIO throws MediaAssetReferencedException")
        void inTxReferencedAudioThrows() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            when(audioTrackRepository.findTrackIdsByAudioMediaAssetIdForUpdate(ASSET_ID))
                    .thenReturn(List.of(TRACK_ID_1, TRACK_ID_2));

            assertThatThrownBy(() -> audioAdapter.ensureNotReferenced(ASSET_ID))
                    .isInstanceOf(MediaAssetReferencedException.class)
                    .hasMessageContaining(ASSET_ID.toString())
                    .hasMessageContaining(TRACK_ID_1.toString())
                    .hasMessageContaining(TRACK_ID_2.toString());

            verify(audioTrackRepository).findTrackIdsByAudioMediaAssetIdForUpdate(ASSET_ID);
            verify(audioTrackRepository, never()).findTrackIdsByAudioMediaAssetId(ASSET_ID);
        }

        @Test
        @DisplayName("outside transaction: referenced AUDIO throws using non-locking read; unreferenced passes")
        void outsideTxAudioUsesNonLockingRead() {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            when(audioTrackRepository.findTrackIdsByAudioMediaAssetId(ASSET_ID)).thenReturn(List.of());
            assertThatCode(() -> audioAdapter.ensureNotReferenced(ASSET_ID)).doesNotThrowAnyException();

            when(audioTrackRepository.findTrackIdsByAudioMediaAssetId(ASSET_ID)).thenReturn(List.of(TRACK_ID_1));
            assertThatThrownBy(() -> audioAdapter.ensureNotReferenced(ASSET_ID))
                    .isInstanceOf(MediaAssetReferencedException.class)
                    .hasMessageContaining(TRACK_ID_1.toString());

            verify(audioTrackRepository, never()).findTrackIdsByAudioMediaAssetIdForUpdate(ASSET_ID);
        }
    }

    @Nested
    @DisplayName("ScreenSubtitleMediaAssetReferenceCheckAdapter (REF-01 DOCUMENT)")
    class SubtitleReferenceCheckTests {

        @Test
        @DisplayName("supports DOCUMENT exclusively")
        void supportsDocumentOnly() {
            assertThat(subtitleAdapter.supports(MediaTypeDTO.DOCUMENT)).isTrue();
            assertThat(subtitleAdapter.supports(MediaTypeDTO.VIDEO)).isFalse();
            assertThat(subtitleAdapter.supports(MediaTypeDTO.AUDIO)).isFalse();
            assertThat(subtitleAdapter.supports(MediaTypeDTO.IMAGE)).isFalse();
            assertThat(subtitleAdapter.supports(null)).isFalse();
        }

        @Test
        @DisplayName("null subtitle asset ID is a safe no-op")
        void nullSubtitleAssetIdNoOp() {
            assertThatCode(() -> subtitleAdapter.ensureNotReferenced(null)).doesNotThrowAnyException();
            verify(subtitleRepository, never()).findSubtitleIdsBySubtitleMediaAssetIdForUpdate(null);
            verify(subtitleRepository, never()).findSubtitleIdsBySubtitleMediaAssetId(null);
        }

        @Test
        @DisplayName("in active transaction: unreferenced DOCUMENT passes using locked read")
        void inTxUnreferencedDocumentPasses() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetIdForUpdate(ASSET_ID)).thenReturn(List.of());

            assertThatCode(() -> subtitleAdapter.ensureNotReferenced(ASSET_ID)).doesNotThrowAnyException();

            verify(subtitleRepository).findSubtitleIdsBySubtitleMediaAssetIdForUpdate(ASSET_ID);
            verify(subtitleRepository, never()).findSubtitleIdsBySubtitleMediaAssetId(ASSET_ID);
        }

        @Test
        @DisplayName("in active transaction: referenced or shared subtitle DOCUMENT throws MediaAssetReferencedException")
        void inTxReferencedDocumentThrows() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetIdForUpdate(ASSET_ID))
                    .thenReturn(List.of(SUBTITLE_ID_1, SUBTITLE_ID_2));

            assertThatThrownBy(() -> subtitleAdapter.ensureNotReferenced(ASSET_ID))
                    .isInstanceOf(MediaAssetReferencedException.class)
                    .hasMessageContaining(ASSET_ID.toString())
                    .hasMessageContaining(SUBTITLE_ID_1.toString())
                    .hasMessageContaining(SUBTITLE_ID_2.toString());

            verify(subtitleRepository).findSubtitleIdsBySubtitleMediaAssetIdForUpdate(ASSET_ID);
            verify(subtitleRepository, never()).findSubtitleIdsBySubtitleMediaAssetId(ASSET_ID);
        }

        @Test
        @DisplayName("outside transaction: referenced DOCUMENT throws using non-locking read; unreferenced passes")
        void outsideTxDocumentUsesNonLockingRead() {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(ASSET_ID)).thenReturn(List.of());
            assertThatCode(() -> subtitleAdapter.ensureNotReferenced(ASSET_ID)).doesNotThrowAnyException();

            when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(ASSET_ID)).thenReturn(List.of(SUBTITLE_ID_1));
            assertThatThrownBy(() -> subtitleAdapter.ensureNotReferenced(ASSET_ID))
                    .isInstanceOf(MediaAssetReferencedException.class)
                    .hasMessageContaining(SUBTITLE_ID_1.toString());

            verify(subtitleRepository, never()).findSubtitleIdsBySubtitleMediaAssetIdForUpdate(ASSET_ID);
        }
    }
}
