package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackPackagingTarget;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-B Screen Worker Candidate Fencing & Active Candidate Reference Guard Tests")
class ScreenV106WorkerFencingAndLockOrderTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    @Mock
    private ScreenEntryRepositoryPort entryRepo;
    @Mock
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepo;
    @Mock
    private ScreenEntryVideoReplacementRepositoryPort replacementRepo;

    @Test
    @DisplayName("B5: ScreenHlsAudioTrackTargetAdapter recognizes active/terminal/disabled candidates unconditionally, never falling through on terminal candidate, while allowing post-cutover new-job live packaging")
    void candidateRecognitionAndFencingEnforcedAcrossAllStates() {
        UUID entryId = UUID.randomUUID();
        UUID baseVidId = UUID.randomUUID();
        UUID candVidId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();
        UUID candDubAudioId = UUID.randomUUID();
        UUID replJobId = UUID.randomUUID();
        UUID postCutoverNewJobId = UUID.randomUUID();

        ScreenEntryVideoReplacement packagingRepl = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), entryId, "k1", SHA_A, null, 1L,
                null, null, 1L,
                baseVidId, 1,
                candVidId, 1, "ep1-v2.mp4", 10_000L, 1_700_000_000L, "fk-v", SHA_B, 1200L,
                candOrigAudioId, 1, "zh", "Gốc",
                candDubAudioId, 1, "ep1-v2-vi.m4a", 2_000L, 1_700_000_001L, "fk-d", SHA_A, "vi", "Lồng tiếng",
                ScreenVideoReplacementOptionalDubStatus.PENDING, null,
                true, false, replJobId, T0,
                ScreenVideoReplacementStatus.PACKAGING, null, null,
                "admin", null, null, T0, T0, null, null, null, null, null, 1L
        );

        // 1. Flag enabled + PACKAGING + matching jobId -> returns required PUBLIC original + optional PRIVATE dub, fence ALLOWS
        when(replacementRepo.findByCandidateVideoMediaAssetId(candVidId)).thenReturn(Optional.of(packagingRepl));
        when(replacementRepo.findByCandidateVideoMediaAssetIdForUpdate(candVidId)).thenReturn(Optional.of(packagingRepl));

        ScreenHlsAudioTrackTargetAdapter enabledAdapter = new ScreenHlsAudioTrackTargetAdapter(
                entryRepo, audioTrackRepo, replacementRepo, true
        );
        List<AudioTrackPackagingTarget> targets = enabledAdapter.findAudioTrackTargetsForJob(candVidId, replJobId, "screen.repl-vid:x");
        assertThat(targets).containsExactly(
                new AudioTrackPackagingTarget(candOrigAudioId, "PUBLIC", false),
                new AudioTrackPackagingTarget(candDubAudioId, "PRIVATE", true)
        );
        CandidatePackagingFenceAssessment allowFence = enabledAdapter.assessPackagingJobFence(candVidId, replJobId, "screen.repl-vid:x");
        assertThat(allowFence.candidateOwned()).isTrue();
        assertThat(allowFence.allowExecution()).isTrue();

        // 1B. R5-A: Un-fenced request (jobId == null) on active PACKAGING candidate is REJECTED
        CandidatePackagingFenceAssessment nullJobFence = enabledAdapter.assessPackagingJobFence(candVidId, null, "screen.repl-vid:x");
        assertThat(nullJobFence.candidateOwned()).isTrue();
        assertThat(nullJobFence.allowExecution()).isFalse();

        // 2. Flag DISABLED -> defers without cancelling (does NOT fall through to live!)
        ScreenHlsAudioTrackTargetAdapter disabledAdapter = new ScreenHlsAudioTrackTargetAdapter(
                entryRepo, audioTrackRepo, replacementRepo, false
        );
        assertThat(disabledAdapter.findAudioTrackTargetsForJob(candVidId, replJobId, "screen.repl-vid:x")).isEmpty();
        CandidatePackagingFenceAssessment deferFence = disabledAdapter.assessPackagingJobFence(candVidId, replJobId, "screen.repl-vid:x");
        assertThat(deferFence.candidateOwned()).isTrue();
        assertThat(deferFence.allowExecution()).isFalse();
        assertThat(deferFence.deferWithoutCancelling()).isTrue();

        // 3. CANCELLED replacement -> fence CANCELS (never falls through to live!)
        packagingRepl.markCancelled("admin", "CANCELLED", "Admin stopped", T0.plusSeconds(10));
        CandidatePackagingFenceAssessment cancelFence = enabledAdapter.assessPackagingJobFence(candVidId, replJobId, "screen.repl-vid:x");
        assertThat(cancelFence.candidateOwned()).isTrue();
        assertThat(cancelFence.allowExecution()).isFalse();
        assertThat(cancelFence.deferWithoutCancelling()).isFalse();
        assertThat(enabledAdapter.findAudioTrackTargetsForJob(candVidId, replJobId, "screen.repl-vid:x")).isEmpty();
        verifyNoInteractions(entryRepo, audioTrackRepo);

        // 4. CUTOVER_COMMITTED: historical jobId is fenced/cancelled, but a NEW live jobId delegates cleanly to live entry!
        ScreenEntryVideoReplacement cutoverRepl = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), entryId, "k2", SHA_A, null, 2L,
                null, null, 1L,
                baseVidId, 1,
                candVidId, 1, "ep1-v2.mp4", 10_000L, 1_700_000_000L, "fk-v", SHA_B, 1200L,
                candOrigAudioId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, replJobId, T0,
                ScreenVideoReplacementStatus.CUTOVER_COMMITTED, null, null,
                "admin", "admin", null, T0, T0.plusSeconds(30), T0.plusSeconds(20), T0.plusSeconds(30), null, null, null, 3L
        );
        when(replacementRepo.findByCandidateVideoMediaAssetIdForUpdate(candVidId)).thenReturn(Optional.of(cutoverRepl));

        CandidatePackagingFenceAssessment historicalJobFence =
                enabledAdapter.assessPackagingJobFence(candVidId, replJobId, "screen.repl-vid:x");
        assertThat(historicalJobFence.allowExecution()).isFalse();

        CandidatePackagingFenceAssessment postCutoverNewJobFence =
                enabledAdapter.assessPackagingJobFence(candVidId, postCutoverNewJobId, "screen.repl-vid:x");
        assertThat(postCutoverNewJobFence.candidateOwned()).isFalse();
        assertThat(postCutoverNewJobFence.allowExecution()).isTrue();

        // Post-cutover fresh live packaging request admission (jobId == null) also delegates cleanly
        CandidatePackagingFenceAssessment postCutoverNullJobFence =
                enabledAdapter.assessPackagingJobFence(candVidId, null, "screen.repl-vid:x");
        assertThat(postCutoverNullJobFence.candidateOwned()).isFalse();
        assertThat(postCutoverNullJobFence.allowExecution()).isTrue();
    }

    @Test
    @DisplayName("B8: Video and Audio reference check adapters block archiving/deleting/purging active candidate replacement assets while allowing terminal ones")
    void referenceCheckAdaptersProtectActiveCandidateAssetsOnly() {
        UUID entryId = UUID.randomUUID();
        UUID baseVidId = UUID.randomUUID();
        UUID candVidId = UUID.randomUUID();
        UUID candOrigAudioId = UUID.randomUUID();

        ScreenEntryVideoReplacement activeRepl = ScreenEntryVideoReplacement.stageNew(
                UUID.randomUUID(), entryId, "k-ref", SHA_A, null, 1L,
                "prep-1", T0.plusSeconds(120),
                baseVidId, 1,
                candVidId, "ep1-v2.mp4", 10_000L, 1_700_000_000L, "fk-v", 1200L,
                candOrigAudioId, "zh", "Gốc",
                null, null, null, null, null, null, null,
                true, false, UUID.randomUUID(), "admin", T0
        );

        when(entryRepo.findEntryIdsByVideoMediaAssetId(candVidId)).thenReturn(List.of());
        when(replacementRepo.findByCandidateVideoMediaAssetId(candVidId)).thenReturn(Optional.of(activeRepl));

        ScreenMediaAssetReferenceCheckAdapter videoRefCheck =
                new ScreenMediaAssetReferenceCheckAdapter(entryRepo, replacementRepo);
        assertThatThrownBy(() -> videoRefCheck.ensureNotReferenced(candVidId))
                .isInstanceOf(MediaAssetReferencedException.class);

        when(replacementRepo.findByCandidateAudioMediaAssetId(candOrigAudioId)).thenReturn(Optional.of(activeRepl));
        ScreenAudioTrackMediaAssetReferenceCheckAdapter audioRefCheck =
                new ScreenAudioTrackMediaAssetReferenceCheckAdapter(audioTrackRepo, replacementRepo);
        assertThatThrownBy(() -> audioRefCheck.ensureNotReferenced(candOrigAudioId))
                .isInstanceOf(MediaAssetReferencedException.class);

        // Once terminal CANCELLED -> reference guards permit archive/delete/purge
        activeRepl.markCancelled("admin", "CANCELLED", "done", T0.plusSeconds(5));
        when(audioTrackRepo.findTrackIdsByAudioMediaAssetId(candOrigAudioId)).thenReturn(List.of());
        videoRefCheck.ensureNotReferenced(candVidId);
        audioRefCheck.ensureNotReferenced(candOrigAudioId);
    }
}
