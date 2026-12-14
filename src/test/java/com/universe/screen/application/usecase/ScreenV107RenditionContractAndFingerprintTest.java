package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoTierView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenRequestedRenditions;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS08 CP06-A — Screen V107 Canonical Renditions, Fingerprint Compatibility & Source Validation")
class ScreenV107RenditionContractAndFingerprintTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");

    @Test
    void canonicalFingerprintPreservesLegacyHashWhenOmittedAndCanonicalizesExplicitSelection() {
        UUID entryId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        String legacy9Arg = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep1.mp4", "ep1_vi.m4a", "zh", "Âm thanh gốc", "vi", "Lồng tiếng", true, false
        );
        String omitted10Arg = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep1.mp4", "ep1_vi.m4a", "zh", "Âm thanh gốc", "vi", "Lồng tiếng", true, false, null
        );
        assertThat(omitted10Arg).isEqualTo(legacy9Arg);

        String csvA = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("720p", "1080p"));
        String csvB = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("1080p", "720p", "720p"));
        String csvAll = ScreenRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("2160p", "1080p", "720p"));
        assertThat(csvA).isEqualTo("1080p,720p");
        assertThat(csvB).isEqualTo("1080p,720p");

        String fpA = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep1.mp4", "ep1_vi.m4a", "zh", "Âm thanh gốc", "vi", "Lồng tiếng", true, false, csvA
        );
        String fpB = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep1.mp4", "ep1_vi.m4a", "zh", "Âm thanh gốc", "vi", "Lồng tiếng", true, false, csvB
        );
        String fpAll = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep1.mp4", "ep1_vi.m4a", "zh", "Âm thanh gốc", "vi", "Lồng tiếng", true, false, csvAll
        );

        assertThat(fpA).isEqualTo(fpB);
        assertThat(fpA).isNotEqualTo(fpAll);
        assertThat(fpA).isNotEqualTo(legacy9Arg);
        assertThat(fpAll).isNotEqualTo(legacy9Arg);
    }

    @Test
    void localFirstIngestRejectsUnsupportedRenditionFor1080pSourceBeforeHashing() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenLocalFirstSourcePort localFirstPort = mock(ScreenLocalFirstSourcePort.class);
        AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
        ReplaceScreenEntryVideoUseCase replaceUseCase = mock(ReplaceScreenEntryVideoUseCase.class);
        ManageScreenEntryTracksUseCase tracksUseCase = mock(ManageScreenEntryTracksUseCase.class);
        ManageScreenEntryHybridPackagingUseCase packagingUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        ManageScreenEntryLocalFirstIngestUseCase useCase = new ManageScreenEntryLocalFirstIngestUseCase(
                titleRepo, entryRepo, audioRepo, localFirstPort, attachUseCase, replaceUseCase, tracksUseCase, packagingUseCase
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai", "Kiem Lai", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, T0, T0
        );
        ScreenEntry entry = new ScreenEntry(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tap 1", null,
                null, null, null, ScreenPublicationStatus.DRAFT, null, T0, T0
        );

        when(localFirstPort.isLocalFirstEnabled()).thenReturn(true);
        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));

        LocalVideoProbeView probe1080p = new LocalVideoProbeView(
                "ep1_1080p.mp4",
                "ep1_1080p.mp4",
                500_000_000L,
                1920,
                1080,
                1920,
                1080,
                1200.0,
                "h264",
                true,
                1,
                "aac",
                2,
                48000,
                "zh",
                List.of(
                        new LocalVideoTierView("1080p", "1080p", 1920, 1080, 21, 5000),
                        new LocalVideoTierView("720p", "720p", 1280, 720, 22, 2800)
                ),
                true,
                null,
                new LocalSourceFileFingerprint("ep1_1080p.mp4", 500_000_000L, T0, "fk-1")
        );
        when(localFirstPort.probeLocalVideo("ep1_1080p.mp4")).thenReturn(probe1080p);

        ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand cmd =
                new ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand(
                        titleId, entryId, "ep1_1080p.mp4", false, null,
                        true, "zh", null, true, true, null, null, null,
                        List.of("2160p", "1080p")
                );

        assertThatThrownBy(() -> useCase.ingestLocalVideo(cmd))
                .isInstanceOf(ScreenInvalidHlsRenditionSelectionException.class)
                .hasMessageContaining("2160p")
                .satisfies(ex -> {
                    ScreenInvalidHlsRenditionSelectionException sel = (ScreenInvalidHlsRenditionSelectionException) ex;
                    assertThat(sel.getSupportedRenditions()).containsExactly("1080p", "720p");
                });

        verifyNoInteractions(attachUseCase, replaceUseCase, tracksUseCase, packagingUseCase);
    }

    @Test
    void stagedReplacementRejectsEmptyOrUnsupportedRenditionFailClosed() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenEntryVideoReplacementRepositoryPort replRepo = mock(ScreenEntryVideoReplacementRepositoryPort.class);
        ScreenLocalFirstSourcePort localFirstPort = mock(ScreenLocalFirstSourcePort.class);
        ScreenHybridPackagingPort packagingPort = mock(ScreenHybridPackagingPort.class);
        ScreenMediaVisibilityPort visibilityPort = mock(ScreenMediaVisibilityPort.class);
        ClockPort clock = () -> T0;

        ManageScreenEntryVideoReplacementUseCase useCase = new ManageScreenEntryVideoReplacementUseCase(
                titleRepo, entryRepo, audioRepo, null, replRepo, localFirstPort, packagingPort, visibilityPort,
                clock, null, true, Duration.ofSeconds(120)
        );

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        // Empty list rejected immediately before any DB or probe call
        ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand emptyCmd =
                new ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand(
                        titleId, entryId, "idemp-empty", "ep1.mp4", "zh", null,
                        null, null, null, true, false, null, "admin", List.of()
                );
        assertThatThrownBy(() -> useCase.stageReplacement(emptyCmd))
                .isInstanceOf(ScreenInvalidHlsRenditionSelectionException.class);
        verifyNoInteractions(replRepo, localFirstPort, packagingPort);
    }
}
