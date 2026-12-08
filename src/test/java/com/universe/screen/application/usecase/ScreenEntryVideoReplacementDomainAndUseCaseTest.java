package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementDisabledException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryTitleBinding;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingJobView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.CommitVideoReplacementCutoverCommand;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementStatusSummary;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-B ScreenEntryVideoReplacement Domain & Orchestration Use Case Tests")
class ScreenEntryVideoReplacementDomainAndUseCaseTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final String SHA_C = "c".repeat(64);

    @Mock
    private ScreenTitleRepositoryPort titleRepository;
    @Mock
    private ScreenEntryRepositoryPort entryRepository;
    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Mock
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Mock
    private ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    @Mock
    private ScreenLocalFirstSourcePort localFirstSourcePort;
    @Mock
    private ScreenHybridPackagingPort hybridPackagingPort;
    @Mock
    private ScreenMediaVisibilityPort mediaVisibilityPort;

    private AtomicReference<Instant> nowRef;
    private ClockPort clock;
    private PlatformTransactionManager txManager;

    @BeforeEach
    void setUp() {
        nowRef = new AtomicReference<>(T0);
        clock = nowRef::get;
        txManager = new NoOpTransactionManager();
    }

    private ManageScreenEntryVideoReplacementUseCase newUseCase(boolean enabled) {
        return new ManageScreenEntryVideoReplacementUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                replacementRepository,
                localFirstSourcePort,
                hybridPackagingPort,
                mediaVisibilityPort,
                clock,
                txManager,
                enabled,
                Duration.ofSeconds(120)
        );
    }

    @Test
    @DisplayName("Domain state machine enforces all 7 states, lease fencing, optional dub terminal gate, and terminal immutability")
    void domainStateMachineEnforcesLifecycleAndInvariants() {
        UUID replId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID candDubAudioId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        ScreenEntryVideoReplacement repl = ScreenEntryVideoReplacement.stageNew(
                replId, entryId, "idem-key-1", SHA_A, null, 1L,
                "prep-owner-1", T0.plusSeconds(120),
                baseVideoId, 1,
                candVideoId, "kiem-lai/ep01-v2.mp4", 10_000L, 1_700_000_000L, "fk-vid", 1420L,
                candOrigAudioId, "zh", "Âm thanh gốc",
                candDubAudioId, "kiem-lai/ep01-v2-vi.m4a", 2_000L, 1_700_000_001L, "fk-dub", "vi", "Lồng tiếng",
                true, false, jobId, "admin", T0
        );

        assertThat(repl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.STAGED);
        assertThat(repl.getOptionalDubStatus()).isEqualTo(ScreenVideoReplacementOptionalDubStatus.PENDING);
        assertThat(repl.isPreparationLeaseActiveAt(T0.plusSeconds(60))).isTrue();
        assertThat(repl.isPreparationLeaseActiveAt(T0.plusSeconds(120))).isFalse();

        // Active lease cannot be taken over
        assertThatThrownBy(() -> repl.takeOverExpiredPreparationLease("prep-owner-2", T0.plusSeconds(240), T0.plusSeconds(60)))
                .isInstanceOf(IllegalStateException.class);

        // Stale owner cannot bind
        assertThatThrownBy(() -> repl.bindCandidatesAndStartPackaging(
                "wrong-owner", 1L, 1, SHA_B, 1420L, 1, 1, SHA_C, T0.plusSeconds(10)
        )).isInstanceOf(IllegalStateException.class);

        // Expired lease CAN be taken over, incrementing preparationAttempt
        repl.takeOverExpiredPreparationLease("prep-owner-2", T0.plusSeconds(300), T0.plusSeconds(130));
        assertThat(repl.getPreparationOwnerId()).isEqualTo("prep-owner-2");
        assertThat(repl.getPreparationAttempt()).isEqualTo(2L);

        // Old owner attempt 1 is now rejected
        assertThatThrownBy(() -> repl.bindCandidatesAndStartPackaging(
                "prep-owner-1", 1L, 1, SHA_B, 1420L, 1, 1, SHA_C, T0.plusSeconds(135)
        )).isInstanceOf(IllegalStateException.class);

        // New owner binds candidates -> PACKAGING
        repl.bindCandidatesAndStartPackaging(
                "prep-owner-2", 2L, 1, SHA_B, 1420L, 1, 1, SHA_C, T0.plusSeconds(140)
        );
        assertThat(repl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.PACKAGING);
        assertThat(repl.getPreparationOwnerId()).isNull();
        assertThat(repl.getPreparationLeaseExpiresAt()).isNull();

        // Cannot become READY_FOR_CUTOVER before packagingJobCreatedAt is set
        assertThatThrownBy(() -> repl.markReadyForCutover(
                ScreenVideoReplacementOptionalDubStatus.READY, null, T0.plusSeconds(150)
        )).isInstanceOf(IllegalStateException.class);

        repl.markPackagingJobCreated(T0.plusSeconds(145), T0.plusSeconds(145));

        // Cannot become READY_FOR_CUTOVER while optional dub is still PENDING
        assertThatThrownBy(() -> repl.markReadyForCutover(
                ScreenVideoReplacementOptionalDubStatus.PENDING, null, T0.plusSeconds(150)
        )).isInstanceOf(IllegalStateException.class);

        // Optional dub FAILED still allows READY_FOR_CUTOVER (dub isolated!)
        repl.markReadyForCutover(ScreenVideoReplacementOptionalDubStatus.FAILED, "Dub codec mismatch", T0.plusSeconds(160));
        assertThat(repl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.READY_FOR_CUTOVER);
        assertThat(repl.getOptionalDubStatus()).isEqualTo(ScreenVideoReplacementOptionalDubStatus.FAILED);
        assertThat(repl.getDubFailureReason()).isEqualTo("Dub codec mismatch");

        // Manual cutover -> CUTOVER_COMMITTED
        repl.markCutoverCommitted("owner-admin", T0.plusSeconds(170));
        assertThat(repl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.CUTOVER_COMMITTED);
        assertThat(repl.getCutoverAt()).isEqualTo(T0.plusSeconds(170));

        // Terminal states are strictly immutable
        assertThatThrownBy(() -> repl.markCancelled("admin", "CANCEL", "too late", T0.plusSeconds(180)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> repl.markFailed("ERR", "too late", T0.plusSeconds(180)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> repl.markSuperseded("SUPERSEDED", "too late", T0.plusSeconds(180)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Feature flag disabled blocks all mutations while GET status remains strictly read-only and never enqueues jobs")
    void featureFlagDisabledBlocksMutationsWhileGetRemainsReadOnly() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, videoId, 1200L);

        when(titleRepository.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findRecentByScreenEntryId(eq(entryId), anyInt())).thenReturn(List.of());

        ManageScreenEntryVideoReplacementUseCase disabledUseCase = newUseCase(false);

        // GET succeeds cleanly without side effects
        ReplacementStatusSummary summary = disabledUseCase.getReplacementStatus(titleId, entryId);
        assertThat(summary.stagedReplacementEnabled()).isFalse();
        assertThat(summary.activeVideoMediaAssetId()).isEqualTo(videoId);
        assertThat(summary.currentReplacement()).isNull();
        verifyNoInteractions(hybridPackagingPort, localFirstSourcePort, mediaVisibilityPort);

        // Mutations fail closed with ScreenVideoReplacementDisabledException
        assertThatThrownBy(() -> disabledUseCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "key-1", "ep01-v2.mp4", "zh", "Gốc",
                null, null, null, true, false, null, "admin"
        ))).isInstanceOf(ScreenVideoReplacementDisabledException.class);

        assertThatThrownBy(() -> disabledUseCase.recoverReplacement(titleId, entryId, UUID.randomUUID()))
                .isInstanceOf(ScreenVideoReplacementDisabledException.class);

        assertThatThrownBy(() -> disabledUseCase.retryFailedReplacement(titleId, entryId, UUID.randomUUID(), "key-2", "admin"))
                .isInstanceOf(ScreenVideoReplacementDisabledException.class);

        assertThatThrownBy(() -> disabledUseCase.cancelReplacement(titleId, entryId, UUID.randomUUID(), "admin", "stop"))
                .isInstanceOf(ScreenVideoReplacementDisabledException.class);

        assertThatThrownBy(() -> disabledUseCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, UUID.randomUUID(), 1L, 0L, null, "admin"
        ))).isInstanceOf(ScreenVideoReplacementDisabledException.class);
    }

    @Test
    @DisplayName("Idempotency returns existing CUTOVER_COMMITTED row on post-cutover retry with same key and same semantic inputs (baseLive excluded from fingerprint)")
    void postCutoverIdempotentRetryReturnsCommittedRowWithoutCreatingDuplicate() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID oldBaseVideoId = UUID.randomUUID();
        UUID newLiveVideoId = UUID.randomUUID(); // Entry already moved to newLiveVideoId after cutover!
        UUID origAudioId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entryAfterCutover = publishedEntry(entryId, titleId, newLiveVideoId, 1200L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entryAfterCutover));

        String expectedFp = ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                entryId, "ep01-v2.mp4", null, "zh", "Âm thanh gốc", null, null, true, false
        );
        ScreenEntryVideoReplacement committed = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "idem-post-cutover", expectedFp, null, 1L,
                null, null, 1L,
                oldBaseVideoId, 1,
                newLiveVideoId, 1, "ep01-v2.mp4", 50_000L, 1_700_000_000L, "fk-v2", SHA_A, 1200L,
                origAudioId, 1, "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false,
                jobId, T0.plusSeconds(10),
                ScreenVideoReplacementStatus.CUTOVER_COMMITTED, null, null,
                "admin", "admin", null,
                T0, T0.plusSeconds(30), T0.plusSeconds(20), T0.plusSeconds(30), null, null, null,
                3L
        );

        when(replacementRepository.findByScreenEntryIdAndIdempotencyKey(entryId, "idem-post-cutover"))
                .thenReturn(Optional.of(committed));
        when(hybridPackagingPort.findPackagingJobById(jobId)).thenReturn(
                Optional.of(new PackagingJobView(
                        jobId, newLiveVideoId, 1, "HYBRID", "SUCCEEDED", 1, 3, null,
                        T0.plusSeconds(10), T0.plusSeconds(20), T0.plusSeconds(20)
                ))
        );
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        ReplacementOperationResult result = useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "idem-post-cutover", "ep01-v2.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin"
        ));

        assertThat(result.inProgressAccepted()).isFalse();
        assertThat(result.replacement().replacementId()).isEqualTo(replId);
        assertThat(result.replacement().status()).isEqualTo("CUTOVER_COMMITTED");
        verify(replacementRepository, never()).save(any());
        verify(localFirstSourcePort, never()).registerReplacementVideoAndOriginalAudioIdempotent(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Idempotency rejects reuse of the same key with different semantic inputs (409 Conflict)")
    void idempotencyRejectsSameKeyWithDifferentInputs() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);

        ScreenEntryVideoReplacement existing = ScreenEntryVideoReplacement.stageNew(
                UUID.randomUUID(), entryId, "same-key", SHA_A, null, 1L,
                "prep-1", T0.plusSeconds(120),
                baseVideoId, 1,
                UUID.randomUUID(), "ep01-v2.mp4", 50_000L, 1_700_000_000L, "fk-v2", 1200L,
                UUID.randomUUID(), "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null,
                true, false, UUID.randomUUID(), "admin", T0
        );
        when(replacementRepository.findByScreenEntryIdAndIdempotencyKey(entryId, "same-key"))
                .thenReturn(Optional.of(existing));

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        assertThatThrownBy(() -> useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "same-key", "ep01-v3.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class);
    }

    @Test
    @DisplayName("Stage -> prepare -> bind -> durable packagingJobId creation succeeds and keeps live entry untouched")
    void stagePreparesCandidatesAndEnqueuesDurablePackagingJobWithoutTouchingLiveEntry() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);

        LocalSourceFileFingerprint videoFp = new LocalSourceFileFingerprint(
                "ep01-v2.mp4", 50_000L, Instant.ofEpochMilli(1_700_000_000L), "fk-v2"
        );
        LocalVideoProbeView probe = sampleVideoProbe("ep01-v2.mp4", 1205.0, videoFp);
        when(localFirstSourcePort.probeLocalVideo("ep01-v2.mp4")).thenReturn(probe);
        when(entryRepository.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(baseVideoId));
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForShare(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByScreenEntryIdAndIdempotencyKey(entryId, "stage-ok-1"))
                .thenReturn(Optional.empty());
        when(replacementRepository.findMaxCandidateGenerationByScreenEntryId(entryId)).thenReturn(0L);

        AtomicReference<ScreenEntryVideoReplacement> stored = new AtomicReference<>();
        when(replacementRepository.save(any(ScreenEntryVideoReplacement.class))).thenAnswer(inv -> {
            ScreenEntryVideoReplacement r = inv.getArgument(0);
            stored.set(r);
            return r;
        });
        when(replacementRepository.findById(any(UUID.class))).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(replacementRepository.findByIdForUpdate(any(UUID.class))).thenAnswer(inv -> Optional.ofNullable(stored.get()));

        when(localFirstSourcePort.registerReplacementVideoAndOriginalAudioIdempotent(
                any(UUID.class), any(UUID.class), any(UUID.class), eq("ep01-v2.mp4"), eq(videoFp), any(Runnable.class)
        )).thenAnswer(inv -> {
            UUID vidId = inv.getArgument(1);
            UUID audId = inv.getArgument(2);
            return new RegisteredLocalVideoAndEmbeddedAudioView(
                    new RegisteredLocalMediaView(vidId, 1, "VIDEO", "PRIVATE", "ep01-v2.mp4", "ep01-v2.mp4", 50_000L, SHA_A, "video/mp4"),
                    new RegisteredLocalMediaView(audId, 1, "AUDIO", "PRIVATE", "ep01-v2-orig.m4a", "ep01-v2.mp4", 4_000L, SHA_B, "audio/mp4"),
                    probe
            );
        });

        when(hybridPackagingPort.requestHybridPackagingWithJobId(any(UUID.class), any(UUID.class), any()))
                .thenAnswer(inv -> new HybridPackagingRequestOutcomeView(
                        "ENQUEUED", inv.getArgument(0), "PENDING", inv.getArgument(1), 1, null
                ));
        when(hybridPackagingPort.findPackagingJobById(any(UUID.class)))
                .thenAnswer(inv -> Optional.of(new PackagingJobView(
                        inv.getArgument(0), stored.get().getCandidateVideoMediaAssetId(), 1, "HYBRID",
                        "PENDING", 0, 3, null, T0, T0, null
                )));
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        ReplacementOperationResult result = useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "stage-ok-1", "ep01-v2.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin"
        ));

        assertThat(result.inProgressAccepted()).isFalse();
        assertThat(result.replacement().status()).isEqualTo("PACKAGING");
        assertThat(result.replacement().packagingJobId()).isNotNull();
        assertThat(result.replacement().packagingJobCreatedAt()).isNotNull();
        // Live entry still points to original baseVideoId and was never saved!
        assertThat(entry.getVideoMediaAssetId()).isEqualTo(baseVideoId);
        verify(entryRepository, never()).save(any());
        // Duration diff = 5s (>2s) produces a review warning
        assertThat(result.replacement().reviewWarnings()).anyMatch(w -> w.contains("chênh") || w.contains("Thời lượng"));
    }

    @Test
    @DisplayName("Atomic cutover swaps live video, preserves entry metadata/legacy/standalone tracks, archives ONLY exact-version embedded original, and honors duration opt-in")
    void atomicCutoverSwapsVideoPreservesTracksAndArchivesOnlyExactVersionEmbeddedOriginal() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID candDubAudioId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();

        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        Instant originalPublishedAt = entry.getPublishedAt();
        String originalSlug = entry.getSlug();

        // 1. Exact-version embedded original of baseVideoId v1 -> SHOULD be archived
        ScreenEntryAudioTrack matchingEmbeddedOrig = ScreenEntryAudioTrack.rehydrate(
                UUID.randomUUID(), entryId, UUID.randomUUID(), ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, baseVideoId, 1,
                "zh", "Gốc cũ", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED,
                true, 0, 1L, T0.minusSeconds(3600), T0.minusSeconds(3600)
        );
        // 2. Embedded original from a DIFFERENT version (v2 vs v1) -> MUST BE PRESERVED
        ScreenEntryAudioTrack differentVersionEmbedded = ScreenEntryAudioTrack.rehydrate(
                UUID.randomUUID(), entryId, UUID.randomUUID(), ScreenTrackKind.ORIGINAL,
                ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION, baseVideoId, 2,
                "zh", "Gốc bản khác", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED,
                false, 1, 1L, T0.minusSeconds(3600), T0.minusSeconds(3600)
        );
        // 3. Legacy track with NULL provenance -> MUST BE PRESERVED
        ScreenEntryAudioTrack legacyNullProvenance = ScreenEntryAudioTrack.rehydrate(
                UUID.randomUUID(), entryId, UUID.randomUUID(), ScreenTrackKind.ORIGINAL,
                null, null, null,
                "en", "Legacy track", ScreenTrackAccessMode.PUBLIC, ScreenTrackPublicationStatus.PUBLISHED,
                false, 2, 1L, T0.minusSeconds(3600), T0.minusSeconds(3600)
        );
        // 4. Standalone PRIVATE dub track -> MUST BE PRESERVED
        ScreenEntryAudioTrack existingPrivateDub = ScreenEntryAudioTrack.rehydrate(
                UUID.randomUUID(), entryId, UUID.randomUUID(), ScreenTrackKind.DUBBED,
                ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL, null, null,
                "vi", "Lồng tiếng cũ", ScreenTrackAccessMode.PRIVATE, ScreenTrackPublicationStatus.PUBLISHED,
                false, 3, 1L, T0.minusSeconds(3600), T0.minusSeconds(3600)
        );

        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "idem-cutover", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep01-v2.mp4", 50_000L, 1_700_000_000L, "fk-v2", SHA_B, 1250L,
                candOrigAudioId, 1, "zh", "Âm thanh gốc mới",
                candDubAudioId, 1, "ep01-v2-vi.m4a", 5_000L, 1_700_000_001L, "fk-dub", SHA_C, "vi", "Lồng tiếng mới",
                ScreenVideoReplacementOptionalDubStatus.READY, null,
                true, false,
                jobId, T0.plusSeconds(5),
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null,
                T0, T0.plusSeconds(15), T0.plusSeconds(15), null, null, null, null,
                2L
        );

        // Pre-discovery
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findById(replId)).thenReturn(Optional.of(readyRepl));
        when(mediaVisibilityPort.isLocalFirstHlsOnlyVideo(baseVideoId)).thenReturn(true);

        // Cutover TX locks
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(titleRepository.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByIdForUpdate(replId)).thenReturn(Optional.of(readyRepl));
        when(audioTrackRepository.findByScreenEntryIdOrderByIdAscForUpdate(entryId))
                .thenReturn(List.of(matchingEmbeddedOrig, differentVersionEmbedded, legacyNullProvenance, existingPrivateDub));

        // T7 READY HLS verification for candidate video + PUBLIC original + READY PRIVATE dub
        when(hybridPackagingPort.getHybridPackagingStatusForShare(eq(candVideoId), any())).thenReturn(
                new HybridPackagingStatusView(
                        candVideoId, 1, true, UUID.randomUUID(), jobId, "SUCCEEDED", 1, 3, null, T0,
                        List.of(
                                new AudioTrackPackagingStatusView(candOrigAudioId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID()),
                                new AudioTrackPackagingStatusView(candDubAudioId, "PRIVATE", "PRIVATE_HLS", 1, true, true, UUID.randomUUID())
                        ),
                        true, true, null, false, false
                )
        );
        when(audioTrackRepository.save(any(ScreenEntryAudioTrack.class))).thenAnswer(inv -> inv.getArgument(0));
        when(entryRepository.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(replacementRepository.save(any(ScreenEntryVideoReplacement.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(hybridPackagingPort.findPackagingJobById(jobId)).thenReturn(
                Optional.of(new PackagingJobView(
                        jobId, candVideoId, 1, "HYBRID", "SUCCEEDED", 1, 3, null,
                        T0.plusSeconds(5), T0.plusSeconds(15), T0.plusSeconds(15)
                ))
        );
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        ReplacementOperationResult result = useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, 2L, Boolean.TRUE, "owner-admin"
        ));

        assertThat(result.replacement().status()).isEqualTo("CUTOVER_COMMITTED");
        // Live entry updated atomically while preserving ID, slug, publishedAt
        assertThat(entry.getId()).isEqualTo(entryId);
        assertThat(entry.getSlug()).isEqualTo(originalSlug);
        assertThat(entry.getPublishedAt()).isEqualTo(originalPublishedAt);
        assertThat(entry.getVideoMediaAssetId()).isEqualTo(candVideoId);
        // Duration updated because opt-in override was Boolean.TRUE
        assertThat(entry.getDurationSeconds()).isEqualTo(1250L);

        // Exact-version embedded original was archived; all others preserved!
        assertThat(matchingEmbeddedOrig.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(differentVersionEmbedded.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(legacyNullProvenance.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(existingPrivateDub.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);

        // New original + dub tracks saved with exact provenance
        ArgumentCaptor<ScreenEntryAudioTrack> savedTracks = ArgumentCaptor.forClass(ScreenEntryAudioTrack.class);
        verify(audioTrackRepository, atLeast(2)).save(savedTracks.capture());
        assertThat(savedTracks.getAllValues()).anySatisfy(t -> {
            assertThat(t.getAudioMediaAssetId()).isEqualTo(candOrigAudioId);
            assertThat(t.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
            assertThat(t.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
            assertThat(t.isDefault()).isTrue();
            assertThat(t.isEmbeddedExtractionOf(candVideoId, 1)).isTrue();
        });
        assertThat(savedTracks.getAllValues()).anySatisfy(t -> {
            assertThat(t.getAudioMediaAssetId()).isEqualTo(candDubAudioId);
            assertThat(t.getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
            assertThat(t.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
            assertThat(t.getSourceOrigin()).isEqualTo(ScreenAudioTrackSourceOrigin.STANDALONE_LOCAL);
        });
    }

    @Test
    @DisplayName("Cutover rejects candidate missing READY compatible PUBLIC original audio and leaves live entry completely untouched")
    void cutoverRejectsMissingPublicAudioAndPreservesLiveEntry() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();

        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "idem-no-pub-audio", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep01-v2.mp4", 50_000L, 1_700_000_000L, "fk-v2", SHA_B, 1200L,
                candOrigAudioId, 1, "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false,
                jobId, T0.plusSeconds(5),
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null,
                T0, T0.plusSeconds(15), T0.plusSeconds(15), null, null, null, null,
                2L
        );

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findById(replId)).thenReturn(Optional.of(readyRepl));
        when(mediaVisibilityPort.isLocalFirstHlsOnlyVideo(baseVideoId)).thenReturn(true);
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(titleRepository.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByIdForUpdate(replId)).thenReturn(Optional.of(readyRepl));
        when(audioTrackRepository.findByScreenEntryIdOrderByIdAscForUpdate(entryId)).thenReturn(List.of());

        // Candidate original audio is NOT READY!
        when(hybridPackagingPort.getHybridPackagingStatusForShare(eq(candVideoId), any())).thenReturn(
                new HybridPackagingStatusView(
                        candVideoId, 1, true, UUID.randomUUID(), jobId, "SUCCEEDED", 1, 3, null, T0,
                        List.of(new AudioTrackPackagingStatusView(candOrigAudioId, "PUBLIC", "PUBLIC_HLS", 1, false, false, null)),
                        false, false, "Missing public audio", false, false
                )
        );

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        assertThatThrownBy(() -> useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, 2L, null, "owner-admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class);

        assertThat(entry.getVideoMediaAssetId()).isEqualTo(baseVideoId);
        verify(entryRepository, never()).save(any());
    }

    @Test
    @DisplayName("ArchiveScreenEntryUseCase atomically cancels active staged replacement (PARENT_ARCHIVED)")
    void archiveEntryCancelsActiveStagedReplacementAtomically() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        ScreenEntryVideoReplacement activeRepl = ScreenEntryVideoReplacement.stageNew(
                UUID.randomUUID(), entryId, "active-repl", SHA_A, null, 1L,
                "prep-1", T0.plusSeconds(120),
                baseVideoId, 1,
                candVideoId, "ep01-v2.mp4", 50_000L, 1_700_000_000L, "fk-v2", 1200L,
                UUID.randomUUID(), "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null,
                true, false, UUID.randomUUID(), "admin", T0
        );

        when(titleRepository.existsById(titleId)).thenReturn(true);
        when(entryRepository.findVideoMediaAssetIdById(entryId)).thenReturn(Optional.of(baseVideoId));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(replacementRepository.findActiveByScreenEntryIdForUpdate(entryId)).thenReturn(Optional.of(activeRepl));
        when(replacementRepository.save(any(ScreenEntryVideoReplacement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        ArchiveScreenEntryUseCase archiveUseCase = new ArchiveScreenEntryUseCase(
                titleRepository, entryRepository, mediaVisibilityPort, clock,
                replacementRepository, subtitleRepository
        );
        archiveUseCase.execute(titleId, entryId);

        assertThat(entry.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
        assertThat(activeRepl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.CANCELLED);
        assertThat(activeRepl.getFailureCode()).isEqualTo("PARENT_ARCHIVED");
        verify(replacementRepository).save(activeRepl);
    }

    @Test
    @DisplayName("R3: Cutover rejects candidate video, original audio, and READY optional dub version mismatches and leaves live entry untouched")
    void cutoverRejectsCandidateVersionMismatchesForVideoOriginalAudioAndDub() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID candDubAudioId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();

        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "idem-r3-ver", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep01-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-v2", SHA_B, 1200L,
                candOrigAudioId, 1, "zh", "Âm thanh gốc",
                candDubAudioId, 1, "ep01-v2-vi.m4a", 5_000L, 1_700_000_001L, 0, "fk-dub", SHA_C, "vi", "Lồng tiếng",
                ScreenVideoReplacementOptionalDubStatus.READY, null,
                true, false, jobId, T0.plusSeconds(5),
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null, T0, T0.plusSeconds(15), T0.plusSeconds(15), null, null, null, null, 2L
        );

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findById(replId)).thenReturn(Optional.of(readyRepl));
        when(mediaVisibilityPort.isLocalFirstHlsOnlyVideo(baseVideoId)).thenReturn(true);
        when(titleRepository.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByIdForUpdate(replId)).thenReturn(Optional.of(readyRepl));

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);

        // 1. Candidate video version drifted to v2 (bound v1) -> rejected!
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(baseVideoId)).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(candVideoId)).thenReturn(2);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(candOrigAudioId)).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(candDubAudioId)).thenReturn(1);
        assertThatThrownBy(() -> useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, 2L, null, "owner-admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class)
                .extracting(e -> ((ScreenVideoReplacementConflictException) e).getErrorCode())
                .isEqualTo("CANDIDATE_VIDEO_VERSION_MISMATCH");

        // 2. Candidate original audio version drifted to v2 (bound v1) -> rejected!
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(candVideoId)).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(candOrigAudioId)).thenReturn(2);
        assertThatThrownBy(() -> useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, 2L, null, "owner-admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class)
                .extracting(e -> ((ScreenVideoReplacementConflictException) e).getErrorCode())
                .isEqualTo("CANDIDATE_ORIGINAL_AUDIO_VERSION_MISMATCH");

        // 3. Candidate READY optional dub version drifted to v2 (bound v1) -> rejected!
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(candOrigAudioId)).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(candDubAudioId)).thenReturn(2);
        assertThatThrownBy(() -> useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, 2L, null, "owner-admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class)
                .extracting(e -> ((ScreenVideoReplacementConflictException) e).getErrorCode())
                .isEqualTo("CANDIDATE_DUB_AUDIO_VERSION_MISMATCH");

        // Live entry and tracks were NEVER mutated!
        assertThat(entry.getVideoMediaAssetId()).isEqualTo(baseVideoId);
        verify(entryRepository, never()).save(any());
        verify(audioTrackRepository, never()).save(any());
    }

    @Test
    @DisplayName("R4: Sub-millisecond mtime survives lossless round-trip into recovery, expired owner is rejected, and bounded heartbeat renews active lease")
    void subMsMtimeRecoveryAndBoundedLeaseRenewalAndExpiredOwnerFencing() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID baseVideoId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        // 1. Domain: expired lease rejected on renew/bind/fail
        Instant subMsInstant = Instant.ofEpochSecond(1_700_000_000L, 654_321_987L);
        ScreenEntryVideoReplacement staged = ScreenEntryVideoReplacement.stageNew(
                replId, entryId, "idem-r4", SHA_A, null, 1L,
                "prep-owner-1", T0.plusSeconds(120),
                baseVideoId, 1,
                candVideoId, "ep01-subms.mp4", 50_000L,
                subMsInstant.toEpochMilli(), ScreenEntryVideoReplacement.extractSubmsNanos(subMsInstant),
                "fk-subms", 1200L,
                candOrigId, "zh", "Gốc",
                null, null, null, null, null, null, null, null,
                true, false, jobId, "admin", T0
        );
        assertThat(staged.getCandidateVideoSourceMtimeInstant()).isEqualTo(subMsInstant);
        assertThat(staged.isActiveOwnerAt("prep-owner-1", 1L, T0.plusSeconds(120))).isFalse();
        assertThatThrownBy(() -> staged.renewPreparationLease("prep-owner-1", 1L, T0.plusSeconds(240), T0.plusSeconds(120)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> staged.bindCandidatesAndStartPackaging("prep-owner-1", 1L, 1, SHA_B, 1200L, 1, null, null, T0.plusSeconds(120)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> staged.markFailedByOwner("prep-owner-1", 1L, "ERR", "expired", T0.plusSeconds(120)))
                .isInstanceOf(IllegalStateException.class);

        // 2. Recovery takes over expired lease, reconstructs EXACT sub-ms Instant, and heartbeat renews lease once clock advances past TTL/3
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        nowRef.set(T0.plusSeconds(150)); // expired!
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForShare(entryId)).thenReturn(Optional.of(entry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
        when(replacementRepository.findById(replId)).thenReturn(Optional.of(staged));
        when(replacementRepository.findByIdForUpdate(replId)).thenReturn(Optional.of(staged));
        when(replacementRepository.save(any(ScreenEntryVideoReplacement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(hybridPackagingPort.requestHybridPackagingWithJobId(eq(jobId), eq(candVideoId), any()))
                .thenReturn(new HybridPackagingRequestOutcomeView("ENQUEUED", jobId, "PENDING", candVideoId, 1, null));
        when(hybridPackagingPort.findPackagingJobById(jobId)).thenReturn(Optional.empty());

        AtomicReference<LocalSourceFileFingerprint> capturedFp = new AtomicReference<>();
        AtomicReference<Instant> expiryAfterRenewal = new AtomicReference<>();
        when(localFirstSourcePort.registerReplacementVideoAndOriginalAudioIdempotent(
                eq(replId), eq(candVideoId), eq(candOrigId), eq("ep01-subms.mp4"), any(LocalSourceFileFingerprint.class), any(Runnable.class)
        )).thenAnswer(inv -> {
            LocalSourceFileFingerprint fp = inv.getArgument(4);
            Runnable heartbeat = inv.getArgument(5);
            capturedFp.set(fp);
            // Advance clock by 50s (> 120s/3 = 40s) during streaming hash -> triggers short-TX lease renewal!
            nowRef.set(T0.plusSeconds(200));
            heartbeat.run();
            expiryAfterRenewal.set(staged.getPreparationLeaseExpiresAt());
            return new RegisteredLocalVideoAndEmbeddedAudioView(
                    new RegisteredLocalMediaView(candVideoId, 1, "VIDEO", "PRIVATE", "ep01-subms.mp4", "ep01-subms.mp4", 50_000L, SHA_B, "video/mp4"),
                    new RegisteredLocalMediaView(candOrigId, 1, "AUDIO", "PRIVATE", "ep01-orig.m4a", "ep01-subms.mp4", 4_000L, SHA_C, "audio/mp4"),
                    sampleVideoProbe("ep01-subms.mp4", 1200.0, fp)
            );
        });

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        ReplacementOperationResult recovered = useCase.recoverReplacement(titleId, entryId, replId);

        assertThat(recovered.replacement().status()).isEqualTo("PACKAGING");
        assertThat(capturedFp.get().lastModifiedAt()).isEqualTo(subMsInstant);
        // Lease was renewed at T0+200 -> extended to T0+320!
        assertThat(expiryAfterRenewal.get()).isEqualTo(T0.plusSeconds(320));
        assertThat(staged.getPreparationAttempt()).isEqualTo(2L);
    }

    @Test
    @DisplayName("R5-A/B/C: Fenced cancel during enqueue reloads terminal state; cutover locks T4 entries in canonical CHAR(36) ASC; worker outcome uses findByIdForShare")
    void enqueueCancelFenceCanonicalEntryLockOrderAndWorkerForShareRead() {
        UUID titleId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        UUID otherTitleId = UUID.fromString("00000000-0000-0000-0000-000000000005");
        UUID smallerOtherEntryId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID entryId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        UUID baseVideoId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigId = UUID.randomUUID();
        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        ScreenTitle title = publishedTitle(titleId);
        ScreenEntry entry = publishedEntry(entryId, titleId, baseVideoId, 1200L);
        ScreenEntry otherEntry = publishedEntry(smallerOtherEntryId, otherTitleId, baseVideoId, 1200L);

        // 1. R5-B: Canonical T4 locking when smallerOtherEntryId < entryId on shared cloud-MP4 base video
        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "idem-r5b", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-v2", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, T0,
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null, T0, T0, T0, null, null, null, null, 1L
        );

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findById(replId)).thenReturn(Optional.of(readyRepl));
        when(mediaVisibilityPort.isLocalFirstHlsOnlyVideo(baseVideoId)).thenReturn(false);
        when(entryRepository.findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(baseVideoId, entryId))
                .thenReturn(List.of(new EntryTitleBinding(smallerOtherEntryId, otherTitleId)));
        when(mediaVisibilityPort.lockAndValidateActiveVideoAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(mediaVisibilityPort.lockAndValidateActiveAudioAssetReturningVersion(any(UUID.class))).thenReturn(1);
        when(titleRepository.findStatusByIdForShare(otherTitleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
        when(titleRepository.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepository.findByIdForShare(smallerOtherEntryId)).thenReturn(Optional.of(otherEntry));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByIdForUpdate(replId)).thenReturn(Optional.of(readyRepl));
        when(audioTrackRepository.findByScreenEntryIdOrderByIdAscForUpdate(entryId)).thenReturn(List.of());
        when(hybridPackagingPort.getHybridPackagingStatusForShare(eq(candVideoId), any())).thenReturn(
                new HybridPackagingStatusView(
                        candVideoId, 1, true, UUID.randomUUID(), jobId, "SUCCEEDED", 1, 3, null, T0,
                        List.of(new AudioTrackPackagingStatusView(candOrigId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())),
                        true, true, null, false, false
                )
        );
        when(audioTrackRepository.save(any(ScreenEntryAudioTrack.class))).thenAnswer(inv -> inv.getArgument(0));
        when(entryRepository.save(any(ScreenEntry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(replacementRepository.save(any(ScreenEntryVideoReplacement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(hybridPackagingPort.findPackagingJobById(jobId)).thenReturn(Optional.empty());
        when(audioTrackRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(subtitleRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        ManageScreenEntryVideoReplacementUseCase useCase = newUseCase(true);
        useCase.commitCutover(new CommitVideoReplacementCutoverCommand(titleId, entryId, replId, 1L, 1L, null, "owner-admin"));

        // Verify strict canonical T3 (otherTitleId < titleId) and T4 (smallerOtherEntryId < entryId) lock order!
        InOrder lockOrder = inOrder(titleRepository, entryRepository);
        lockOrder.verify(titleRepository).findStatusByIdForShare(otherTitleId);
        lockOrder.verify(titleRepository).findByIdForUpdate(titleId);
        lockOrder.verify(entryRepository).findByIdForShare(smallerOtherEntryId);
        lockOrder.verify(entryRepository).findByIdForUpdate(entryId);
        // Base video was shared by another PUBLISHED entry under a PUBLISHED title -> NOT demoted to private!
        verify(mediaVisibilityPort, never()).makeVideoPrivate(any(), any());

        // 2. R5-A: Concurrent cancel fenced during enqueue reloads authoritative CANCELLED row cleanly
        UUID replCancelId = UUID.randomUUID();
        UUID cancelJobId = UUID.randomUUID();
        ScreenEntryVideoReplacement packagingRow = ScreenEntryVideoReplacement.rehydrate(
                replCancelId, entryId, "idem-r5a", SHA_A, null, 2L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep-v3.mp4", 50_000L, 1_700_000_000L, 0, "fk-v3", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, cancelJobId, null,
                ScreenVideoReplacementStatus.PACKAGING, null, null,
                "admin", null, null, T0, T0, null, null, null, null, null, 1L
        );
        ScreenEntryVideoReplacement cancelledRow = ScreenEntryVideoReplacement.rehydrate(
                replCancelId, entryId, "idem-r5a", SHA_A, null, 2L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep-v3.mp4", 50_000L, 1_700_000_000L, 0, "fk-v3", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, cancelJobId, null,
                ScreenVideoReplacementStatus.CANCELLED, "ADMIN_CANCELLED", "Cancelled concurrently",
                "admin", null, "admin", T0, T0, null, null, T0, null, null, 2L
        );
        when(replacementRepository.findById(replCancelId))
                .thenReturn(Optional.of(packagingRow))
                .thenReturn(Optional.of(packagingRow))
                .thenReturn(Optional.of(cancelledRow));
        when(hybridPackagingPort.requestHybridPackagingWithJobId(eq(cancelJobId), eq(candVideoId), any()))
                .thenThrow(new ScreenHybridPackagingConflictException("Fenced by CANCELLED candidate", null, true));
        when(hybridPackagingPort.findPackagingJobById(cancelJobId)).thenReturn(Optional.empty());

        ReplacementOperationResult fencedRes = useCase.recoverReplacement(titleId, entryId, replCancelId);
        assertThat(fencedRes.replacement().status()).isEqualTo("CANCELLED");

        // 3. R5-C: handleWorkerPackagingOutcome uses authoritative findByIdForShare(entryId)
        UUID workerReplId = UUID.randomUUID();
        UUID workerJobId = UUID.randomUUID();
        ScreenEntryVideoReplacement workerRepl = ScreenEntryVideoReplacement.rehydrate(
                workerReplId, entryId, "idem-r5c", SHA_A, null, 3L,
                null, null, 1L,
                candVideoId, 1,
                UUID.randomUUID(), 1, "ep-v4.mp4", 50_000L, 1_700_000_000L, 0, "fk-v4", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, workerJobId, T0,
                ScreenVideoReplacementStatus.PACKAGING, null, null,
                "admin", null, null, T0, T0, null, null, null, null, null, 1L
        );
        when(replacementRepository.findByCandidateVideoMediaAssetId(workerRepl.getCandidateVideoMediaAssetId()))
                .thenReturn(Optional.of(workerRepl));
        when(titleRepository.findStatusByIdForShare(titleId)).thenReturn(Optional.of(ScreenPublicationStatus.PUBLISHED));
        when(entryRepository.findByIdForShare(entryId)).thenReturn(Optional.of(entry));
        when(replacementRepository.findByIdForUpdate(workerReplId)).thenReturn(Optional.of(workerRepl));
        when(hybridPackagingPort.getHybridPackagingStatusForShare(eq(workerRepl.getCandidateVideoMediaAssetId()), any()))
                .thenReturn(new HybridPackagingStatusView(
                        workerRepl.getCandidateVideoMediaAssetId(), 1, true, UUID.randomUUID(), workerJobId,
                        "SUCCEEDED", 1, 3, null, T0,
                        List.of(new AudioTrackPackagingStatusView(candOrigId, "PUBLIC", "PUBLIC_HLS", 1, true, true, UUID.randomUUID())),
                        true, true, null, false, false
                ));

        useCase.handleWorkerPackagingOutcome(
                workerRepl.getCandidateVideoMediaAssetId(), workerJobId, true, false, false, null, false, null, null
        );
        verify(entryRepository, times(1)).findByIdForShare(entryId);
        assertThat(workerRepl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.READY_FOR_CUTOVER);
    }

    private static LocalVideoProbeView sampleVideoProbe(String path, double durationSec, LocalSourceFileFingerprint fp) {
        return new LocalVideoProbeView(
                path, path, fp.sizeBytes(), 1920, 1080, 1920, 1080, durationSec, "h264",
                true, 1, "aac", 2, 48000, "zh", List.of(), true, null, fp
        );
    }

    private static ScreenTitle publishedTitle(UUID titleId) {
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0.minusSeconds(7200)
        );
        title.publish(T0.minusSeconds(3600));
        return title;
    }

    private static ScreenEntry publishedEntry(UUID entryId, UUID titleId, UUID videoAssetId, Long durationSeconds) {
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, videoAssetId, null, durationSeconds, T0.minusSeconds(7200)
        );
        entry.publish(T0.minusSeconds(3600));
        return entry;
    }

    private static final class NoOpTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }
}
