package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryVideoNotAttachedException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.DeliveryRecoveryAssessmentView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalStatusView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.ProtectedRollbackOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.RecordedStorageSummaryView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.RollbackCandidateView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.TierReuseEligibilityView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase.EntryIncrementalHlsStatusView;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("MS08-VIDEO-OPTIMIZATION05 ManageScreenEntryIncrementalHlsUseCase Tests (Cases A, B, D, E, G)")
class ManageScreenEntryIncrementalHlsUseCaseTest {

    private static final Instant T0 = Instant.parse("2026-12-24T10:00:00Z");

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    @Mock
    private ScreenIncrementalHlsPort incrementalHlsPort;

    @Mock
    private ScreenLocalFirstSourcePort localFirstSourcePort;

    private ManageScreenEntryIncrementalHlsUseCase useCase;
    private UUID titleId;
    private UUID entryId;
    private UUID videoAssetId;
    private UUID sourceVersionId;
    private UUID pkg1Id;
    private UUID pkg2Id;

    @BeforeEach
    void setUp() {
        titleId = UUID.randomUUID();
        entryId = UUID.randomUUID();
        videoAssetId = UUID.randomUUID();
        sourceVersionId = UUID.randomUUID();
        pkg1Id = UUID.randomUUID();
        pkg2Id = UUID.randomUUID();
        useCase = new ManageScreenEntryIncrementalHlsUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                incrementalHlsPort,
                localFirstSourcePort,
                "compat-h264-v1"
        );
    }

    static Stream<List<String>> allSevenRenditionCombinations() {
        return Stream.of(
                List.of("2160p"),
                List.of("1080p"),
                List.of("720p"),
                List.of("2160p", "1080p"),
                List.of("2160p", "720p"),
                List.of("1080p", "720p"),
                List.of("2160p", "1080p", "720p")
        );
    }

    @ParameterizedTest
    @MethodSource("allSevenRenditionCombinations")
    @DisplayName("Case A: Initial immutable publication accepts all 7 rendition combinations and efficient-h264-v1")
    void initialImmutablePublicationAcceptsAllSevenCombinations(List<String> tiers) {
        stubActiveTitleAndEntry(ScreenPublicationStatus.DRAFT, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        UUID jobId = UUID.randomUUID();
        when(incrementalHlsPort.requestInitialImmutablePublication(videoAssetId, tiers, "efficient-h264-v1", "idem-init"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", jobId, "INITIAL_OR_FULL", "PENDING", videoAssetId, 1, tiers, tiers, List.of(), "Enqueued"
                ));

        IncrementalJobRequestOutcomeView res = useCase.requestInitialImmutablePublication(
                titleId, entryId, tiers, "efficient-h264-v1", "idem-init"
        );

        assertThat(res.outcome()).isEqualTo("ENQUEUED");
        assertThat(res.targetRenditions()).containsExactlyElementsOf(tiers);
        verify(incrementalHlsPort).requestInitialImmutablePublication(videoAssetId, tiers, "efficient-h264-v1", "idem-init");
    }

    @Test
    @DisplayName("Case A: Initial publication supports compat-h264-v1, rejects empty tiers and unsupported profile")
    void initialPublicationValidatesProfileAndEmptySelection() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.DRAFT, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);

        when(incrementalHlsPort.requestInitialImmutablePublication(videoAssetId, List.of("2160p"), "compat-h264-v1", "k1"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INITIAL_OR_FULL", "PENDING", videoAssetId, 1,
                        List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                ));
        assertThat(useCase.requestInitialImmutablePublication(titleId, entryId, List.of("2160p"), "compat-h264-v1", "k1")
                .outcome()).isEqualTo("ENQUEUED");

        assertThatThrownBy(() -> useCase.requestInitialImmutablePublication(titleId, entryId, List.of(), "efficient-h264-v1", "k2"))
                .isInstanceOf(ScreenInvalidHlsRenditionSelectionException.class);

        assertThatThrownBy(() -> useCase.requestInitialImmutablePublication(titleId, entryId, List.of("2160p"), "av1-magic", "k3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Chế độ mã hóa không được hỗ trợ");
    }

    @Test
    @DisplayName("Case B: Incremental add 4K -> 4K+1080p and 4K+1080p -> 3 tiers, plus RECOVERY_REQUIRED without silent fallback")
    void incrementalAddMissingRenditionsAndRecoveryRequired() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.PUBLISHED, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);

        // 4K -> 4K + 1080p
        when(incrementalHlsPort.requestAddMissingRenditions(videoAssetId, pkg1Id, 3L, List.of("1080p"), "add-1080"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INCREMENTAL_ADD_RENDITIONS", "PENDING", videoAssetId, 1,
                        List.of("2160p", "1080p"), List.of("1080p"), List.of("2160p"), "Zero-copy reuse 2160p"
                ));
        IncrementalJobRequestOutcomeView add1080 = useCase.requestAddMissingRenditions(
                titleId, entryId, pkg1Id, 3L, List.of("1080p"), "add-1080"
        );
        assertThat(add1080.encodeOnlyTiers()).containsExactly("1080p");
        assertThat(add1080.reuseTiers()).containsExactly("2160p");

        // 4K + 1080p -> all three
        when(incrementalHlsPort.requestAddMissingRenditions(videoAssetId, pkg2Id, 4L, List.of("720p"), "add-720"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", UUID.randomUUID(), "INCREMENTAL_ADD_RENDITIONS", "PENDING", videoAssetId, 1,
                        List.of("2160p", "1080p", "720p"), List.of("720p"), List.of("2160p", "1080p"), "Zero-copy reuse"
                ));
        IncrementalJobRequestOutcomeView add720 = useCase.requestAddMissingRenditions(
                titleId, entryId, pkg2Id, 4L, List.of("720p"), "add-720"
        );
        assertThat(add720.encodeOnlyTiers()).containsExactly("720p");
        assertThat(add720.reuseTiers()).containsExactly("2160p", "1080p");

        // Missing objects -> RECOVERY_REQUIRED (no silent re-encode)
        when(incrementalHlsPort.requestAddMissingRenditions(videoAssetId, pkg1Id, 3L, List.of("1080p"), "add-missing"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "RECOVERY_REQUIRED", null, "INCREMENTAL_ADD_RENDITIONS", null, videoAssetId, 1,
                        List.of("2160p", "1080p"), List.of(), List.of(), "Missing remote objects"
                ));
        IncrementalJobRequestOutcomeView rec = useCase.requestAddMissingRenditions(
                titleId, entryId, pkg1Id, 3L, List.of("1080p"), "add-missing"
        );
        assertThat(rec.outcome()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(rec.jobId()).isNull();
    }

    @Test
    @DisplayName("Case D: Protected rollback and active job cancellation forward exact fencing IDs")
    void protectedRollbackAndCancelActiveJob() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.PUBLISHED, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);

        when(incrementalHlsPort.executeProtectedRollback(videoAssetId, pkg1Id, pkg2Id))
                .thenReturn(new ProtectedRollbackOutcomeView(videoAssetId, pkg1Id, pkg2Id, 2, 1, 1));
        ProtectedRollbackOutcomeView rb = useCase.executeProtectedRollback(titleId, entryId, pkg1Id, pkg2Id);
        assertThat(rb.restoredActivePackageId()).isEqualTo(pkg1Id);
        assertThat(rb.restoredAudioBindingCount()).isEqualTo(2);

        UUID jobId = UUID.randomUUID();
        when(incrementalHlsPort.cancelActiveIncrementalJob(videoAssetId, jobId, "stop")).thenReturn(true);
        assertThat(useCase.cancelActiveJob(titleId, entryId, jobId, "stop")).isTrue();
    }

    @Test
    @DisplayName("Case E: Status exposes bounded storage, missing-object honest state, local source availability without absolute path")
    void statusExposesStorageAvailabilityAndLocalSourceFilenameOnly() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.PUBLISHED, videoAssetId);
        ScreenEntryAudioTrack pubAudio = ScreenEntryAudioTrack.createDraft(
                UUID.randomUUID(), entryId, UUID.randomUUID(), ScreenTrackKind.ORIGINAL,
                "zh", "Âm thanh gốc", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of(pubAudio));
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(localFirstSourcePort.isLocalFirstEnabled()).thenReturn(true);
        when(localFirstSourcePort.inspectLocalFirstAsset(videoAssetId)).thenReturn(Optional.of(
                new LocalFirstAssetSnapshot(
                        videoAssetId, "VIDEO", "ACTIVE", "PUBLIC", 1, "screen.local-video:" + entryId,
                        "kiem-lai-ep01-4k.mp4", "kiem-lai/ep01-4k.mp4", 2_000_000_000L, "video/mp4", "abc123"
                )
        ));

        RecordedStorageSummaryView storage = new RecordedStorageSummaryView(
                "DATABASE_RECORDED_METADATA_NOT_LIVE_R2_BILLING", false,
                1_500_000_000L, 2_700_000_000L, 1_200_000_000L, 0L, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 4096L, 0L, 40_000_000L, 1_540_004_096L,
                false, 2L, 2L, 1L, 0L
        );
        DeliveryRecoveryAssessmentView assessment = new DeliveryRecoveryAssessmentView(
                "READY_SHARED_IMMUTABLE", pkg2Id, "VERIFIED_PRESENT", "SAFE_TO_REUSE_FOR_INCREMENTAL",
                true, false, false, List.of(), 2, 2, "VERIFIED", "Verified present"
        );
        when(incrementalHlsPort.getIncrementalRenditionStatus(videoAssetId, false)).thenReturn(new IncrementalStatusView(
                videoAssetId, sourceVersionId, 1, true, true, pkg2Id, 2L, "SHARED_IMMUTABLE_RENDITIONS",
                "efficient-h264-v1", 6, "medium", List.of("2160p", "1080p"), List.of("720p"),
                List.of(new TierReuseEligibilityView("2160p", UUID.randomUUID(), "VERIFIED_AVAILABLE", true, 1_200_000_000L, 260, "avc1.640033", "5.1", "ok")),
                null, Map.of("720p", 300_000_000L), "ESTIMATED_FROM_PROFILE_BITRATE_AND_DURATION_NOT_GUARANTEED",
                storage, assessment,
                List.of(new RollbackCandidateView(pkg1Id, List.of("2160p"), "efficient-h264-v1", 6, T0, T0, 1)),
                null
        ));

        EntryIncrementalHlsStatusView view = useCase.getStatus(titleId, entryId, false);
        assertThat(view.hasVideo()).isTrue();
        assertThat(view.localSourceFilename()).isEqualTo("kiem-lai-ep01-4k.mp4");
        assertThat(view.localSourceAvailable()).isTrue();
        assertThat(view.activeAudioTrackCount()).isEqualTo(1);
        assertThat(view.recordedStorageReport().verifiedUniqueRenditionBytes()).isEqualTo(1_500_000_000L);
        assertThat(view.recordedStorageReport().logicalPackageReferencedBytes()).isEqualTo(2_700_000_000L);
        assertThat(view.recordedStorageReport().deduplicatedSavedBytes()).isEqualTo(1_200_000_000L);
        assertThat(view.rollbackCandidates()).hasSize(1);
    }

    @Test
    @DisplayName("Case G: Feature flag disabled fails closed on mutations and suppresses remote verification")
    void featureFlagDisabledFailsClosed() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.DRAFT, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(false);

        when(incrementalHlsPort.getIncrementalRenditionStatus(videoAssetId, false)).thenReturn(new IncrementalStatusView(
                videoAssetId, sourceVersionId, 1, true, false, null, null, null,
                "compat-h264-v1", null, null, List.of(), List.of("2160p", "1080p", "720p"),
                List.of(), null, Map.of(), null, null, null, List.of(), null
        ));

        // Even if caller passes verifyRemote=true, disabled flag forces verifyRemote=false
        EntryIncrementalHlsStatusView st = useCase.getStatus(titleId, entryId, true);
        assertThat(st.incrementalFeatureEnabled()).isFalse();
        verify(incrementalHlsPort).getIncrementalRenditionStatus(videoAssetId, false);
        verify(incrementalHlsPort, never()).getIncrementalRenditionStatus(eq(videoAssetId), eq(true));

        assertThatThrownBy(() -> useCase.requestAddMissingRenditions(titleId, entryId, pkg1Id, 1L, List.of("1080p"), "k"))
                .isInstanceOf(ScreenIncrementalHlsDisabledException.class);
        assertThatThrownBy(() -> useCase.executeProtectedRollback(titleId, entryId, pkg1Id, pkg2Id))
                .isInstanceOf(ScreenIncrementalHlsDisabledException.class);
        assertThatThrownBy(() -> useCase.requestExplicitDeliveryRecovery(titleId, entryId, sourceVersionId, List.of("2160p"), "efficient-h264-v1", "k"))
                .isInstanceOf(ScreenIncrementalHlsDisabledException.class);
        assertThatThrownBy(() -> useCase.cancelActiveJob(titleId, entryId, UUID.randomUUID(), "r"))
                .isInstanceOf(ScreenIncrementalHlsDisabledException.class);
    }

    @Test
    @DisplayName("Case G: Archived entry and unattached video reject mutations fail-closed")
    void archivedEntryAndMissingVideoFailClosed() {
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);

        stubActiveTitleAndEntry(ScreenPublicationStatus.ARCHIVED, videoAssetId);
        assertThatThrownBy(() -> useCase.requestAddMissingRenditions(titleId, entryId, pkg1Id, 1L, List.of("1080p"), "k"))
                .isInstanceOf(ScreenIncrementalHlsConflictException.class)
                .hasMessageContaining("ARCHIVED");

        stubActiveTitleAndEntry(ScreenPublicationStatus.DRAFT, null);
        assertThatThrownBy(() -> useCase.requestInitialImmutablePublication(titleId, entryId, List.of("2160p"), "efficient-h264-v1", "k"))
                .isInstanceOf(ScreenEntryVideoNotAttachedException.class);

        // No video status returns clean empty view without calling media port
        EntryIncrementalHlsStatusView empty = useCase.getStatus(titleId, entryId, false);
        assertThat(empty.hasVideo()).isFalse();
        assertThat(empty.recoveryAssessment().historicalMetadataState()).isEqualTo("NONE");
        verify(incrementalHlsPort, never()).getIncrementalRenditionStatus(any(), anyBoolean());
    }

    @Test
    @DisplayName("OPT05B: Published episode status enriches source metadata and watch URL with zero extra queries, and supports 4K-only recovery")
    void opt05bPublishedEpisodeMetadataAndFourKOnlyRecovery() {
        stubActiveTitleAndEntry(ScreenPublicationStatus.PUBLISHED, videoAssetId);
        when(incrementalHlsPort.isIncrementalRenditionsEnabled()).thenReturn(true);
        when(localFirstSourcePort.isLocalFirstEnabled()).thenReturn(true);
        when(localFirstSourcePort.inspectLocalFirstAsset(videoAssetId)).thenReturn(Optional.of(
                new LocalFirstAssetSnapshot(
                        videoAssetId, "VIDEO", "ACTIVE", "PUBLIC", 1, "screen.local-video:" + entryId,
                        "kiem-lai-ep01-4k.mp4", "KiemLaiSS1/kiem-lai-ep01-4k.mp4", 2_200_000_000L, "video/mp4", "abc123"
                )
        ));
        ScreenIncrementalHlsPort.ActiveIncrementalJobView failedJob = new ScreenIncrementalHlsPort.ActiveIncrementalJobView(
                UUID.randomUUID(), "INITIAL_OR_FULL", "FAILED",
                List.of("2160p"), "efficient-h264-v1", 6, "medium", 3, 3,
                false, null, T0, T0.plusSeconds(30), "FFmpeg failed", T0.plusSeconds(29)
        );
        when(incrementalHlsPort.getIncrementalRenditionStatus(videoAssetId, false)).thenReturn(new IncrementalStatusView(
                videoAssetId, sourceVersionId, 1, true, true, pkg1Id, 1L, "LEGACY_PREFIX_PACKAGE",
                "compat-h264-v1", 6, null, List.of("2160p", "1080p", "720p"), List.of(),
                List.of(), failedJob, Map.of(), null, null, null, List.of(), null
        ));

        EntryIncrementalHlsStatusView st = useCase.getStatus(titleId, entryId, false);
        assertThat(st.localSourceFilename()).isEqualTo("kiem-lai-ep01-4k.mp4");
        assertThat(st.localSourceRelativePath()).isEqualTo("KiemLaiSS1/kiem-lai-ep01-4k.mp4");
        assertThat(st.localSourceSizeBytes()).isEqualTo(2_200_000_000L);
        assertThat(st.entryDurationSeconds()).isEqualTo(1500L);
        assertThat(st.publicWatchUrl()).isEqualTo("/screen/kiem-lai/watch/tap-1");
        assertThat(st.activeJob().lastError()).isEqualTo("FFmpeg failed");
        assertThat(st.activeJob().heartbeatAt()).isEqualTo(T0.plusSeconds(29));

        // Published episode with historical 3-tier legacy metadata explicitly requests 4K-only recovery
        UUID jobId = UUID.randomUUID();
        when(incrementalHlsPort.requestExplicitDeliveryRecovery(videoAssetId, sourceVersionId, List.of("2160p"), "efficient-h264-v1", "rec-4k-only"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", jobId, "INITIAL_OR_FULL", "PENDING", videoAssetId, 1,
                        List.of("2160p"), List.of("2160p"), List.of(), "Enqueued"
                ));
        IncrementalJobRequestOutcomeView recovered = useCase.requestExplicitDeliveryRecovery(
                titleId, entryId, sourceVersionId, List.of("2160p"), "efficient-h264-v1", "rec-4k-only"
        );
        assertThat(recovered.outcome()).isEqualTo("ENQUEUED");
        assertThat(recovered.targetRenditions()).containsExactly("2160p");
    }

    private void stubActiveTitleAndEntry(ScreenPublicationStatus entryStatus, UUID attachedVideoId) {
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        title.publish(T0);

        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                "Synopsis", attachedVideoId, null, 1500L, T0
        );
        if (entryStatus == ScreenPublicationStatus.PUBLISHED) {
            entry.publish(T0);
        } else if (entryStatus == ScreenPublicationStatus.ARCHIVED) {
            entry.archive(T0);
        }
        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
    }
}
