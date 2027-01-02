package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaSourceIntakeConsumerBindingPort.VerifiedSourceBindingRequest;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.usecase.AttachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementDetailView;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Focused regression tests for DEF-P1-01 (preallocatedPackagingJobId propagation through staged replacement
 * and fallback local-first ingest) and DEF-P1-03 (never fall through into expensive FFprobe/SHA-256
 * {@link ManageScreenEntryLocalFirstIngestUseCase#ingestLocalVideo} when a DRAFT episode already has a
 * conflicting video attached or an enclosing DB transaction is active).
 */
@DisplayName("DEF-P1-01 & DEF-P1-03: ScreenSourceIntakeConsumerBindingAdapter Fencing & Lock Safety")
class ScreenSourceIntakeP1FencingAndFallbackTest {

    @Test
    @DisplayName("DEF-P1-03: DRAFT entry with existing different video and confirmStagedReplacement=false fails fast WITHOUT calling ingestLocalVideo")
    void draftWithExistingDifferentVideoFailsFastWithoutCallingIngestLocalVideo() {
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);
        AttachScreenEntryVideoUseCase attachUseCase = mock(AttachScreenEntryVideoUseCase.class);
        ManageScreenEntryHybridPackagingUseCase hybridUseCase = mock(ManageScreenEntryHybridPackagingUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        UUID preRegAssetId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();

        ScreenEntry draftWithVideo = ScreenEntry.createDraft(
                entryId, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null, existingAssetId, null, null, Instant.now()
        );
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftWithVideo));

        ScreenSourceIntakeConsumerBindingAdapter adapter = new ScreenSourceIntakeConsumerBindingAdapter(
                entryRepo, ingestUseCase, null, attachUseCase, null, null, hybridUseCase
        );

        VerifiedSourceBindingRequest req = new VerifiedSourceBindingRequest(
                UUID.randomUUID(), "idem-conflict-1", "admin@kiemlai", "SCREEN",
                titleId, entryId, "uploads/tap2.mp4", "tap2.mp4", 4096L, "a".repeat(64),
                "worker-kali-01-sources", List.of("2160p"), "efficient-h264-v1",
                false, preRegAssetId, null, 1200L, preallocatedJobId
        );

        assertThatThrownBy(() -> adapter.bindVerifiedSourceAndEnqueuePackaging(req))
                .isInstanceOf(ScreenEntryVideoAlreadyAttachedException.class);

        verify(ingestUseCase, never()).ingestLocalVideo(any(IngestLocalVideoCommand.class));
        verify(attachUseCase, never()).execute(any(), any(), any(), any());
    }

    @Test
    @DisplayName("DEF-P1-01: PUBLISHED staged replacement propagates preallocatedPackagingJobId to StageVideoReplacementCommand")
    void publishedStagedReplacementPropagatesPreallocatedPackagingJobId() {
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);
        ManageScreenEntryVideoReplacementUseCase replacementUseCase = mock(ManageScreenEntryVideoReplacementUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        UUID candidateAssetId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();

        ScreenEntry publishedEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, existingAssetId, null, null, Instant.now()
        );
        publishedEntry.publish(Instant.now());
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(publishedEntry));

        ReplacementDetailView detail = new ReplacementDetailView(
                UUID.randomUUID(), entryId, "idem-repl-1", null, 1L, "PACKAGING",
                existingAssetId, 1, candidateAssetId, 1, "uploads/tap1-new.mp4", 1500L,
                UUID.randomUUID(), "zh", "Âm thanh gốc", null, null, "NONE", null,
                true, false, preallocatedJobId, Instant.now(), "PENDING", 0, 3, null, null,
                Instant.now(), Instant.now(), null, null, null, null, null, 0L, List.of(),
                List.of("2160p"), null, null, null
        );
        when(replacementUseCase.stageReplacement(any(StageVideoReplacementCommand.class)))
                .thenReturn(new ReplacementOperationResult(false, detail));

        ScreenSourceIntakeConsumerBindingAdapter adapter = new ScreenSourceIntakeConsumerBindingAdapter(
                entryRepo, ingestUseCase, replacementUseCase, null, null, null, null
        );

        VerifiedSourceBindingRequest req = new VerifiedSourceBindingRequest(
                UUID.randomUUID(), "idem-repl-1", "admin@kiemlai", "SCREEN",
                titleId, entryId, "uploads/tap1-new.mp4", "tap1-new.mp4", 4096L, "b".repeat(64),
                "worker-kali-01-sources", List.of("2160p"), "efficient-h264-v1",
                true, null, null, 1500L, preallocatedJobId
        );

        var res = adapter.bindVerifiedSourceAndEnqueuePackaging(req);
        assertThat(res.packagingJobId()).isEqualTo(preallocatedJobId);

        ArgumentCaptor<StageVideoReplacementCommand> captor = ArgumentCaptor.forClass(StageVideoReplacementCommand.class);
        verify(replacementUseCase).stageReplacement(captor.capture());
        // Verify preallocatedPackagingJobId is actually carried on the command (not silently dropped!)
        assertThat(captor.getValue().preallocatedPackagingJobId()).isEqualTo(preallocatedJobId);
    }

    @Test
    @DisplayName("DEF-P1-01: DRAFT replacement fallback propagates preallocatedPackagingJobId to IngestLocalVideoCommand")
    void draftReplacementFallbackPropagatesPreallocatedPackagingJobId() {
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID existingAssetId = UUID.randomUUID();
        UUID newAssetId = UUID.randomUUID();
        UUID preallocatedJobId = UUID.randomUUID();

        ScreenEntry draftEntry = ScreenEntry.createDraft(
                entryId, titleId, "tap-3", ScreenEntryType.EPISODE, 3, "Tập 3", null, existingAssetId, null, null, Instant.now()
        );
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(draftEntry));

        LocalFirstVideoIngestResult ingestResult = new LocalFirstVideoIngestResult(
                entryId, newAssetId, "uploads/tap3-v2.mp4", "tap3-v2.mp4", 4096L, null, null,
                new HybridPackagingRequestOutcomeView("ENQUEUED", preallocatedJobId, "PENDING", newAssetId, 1, null),
                null, null, false, "Tập 3", false, 1500L, "INITIAL_OR_FULL", "SHARED_IMMUTABLE_RENDITIONS"
        );
        when(ingestUseCase.ingestLocalVideo(any(IngestLocalVideoCommand.class))).thenReturn(ingestResult);

        ScreenSourceIntakeConsumerBindingAdapter adapter = new ScreenSourceIntakeConsumerBindingAdapter(
                entryRepo, ingestUseCase, null, null, null, null, null
        );

        VerifiedSourceBindingRequest req = new VerifiedSourceBindingRequest(
                UUID.randomUUID(), "idem-draft-repl-1", "admin@kiemlai", "SCREEN",
                titleId, entryId, "uploads/tap3-v2.mp4", "tap3-v2.mp4", 4096L, "c".repeat(64),
                "worker-kali-01-sources", List.of("2160p"), "efficient-h264-v1",
                true, null, null, 1500L, preallocatedJobId
        );

        var res = adapter.bindVerifiedSourceAndEnqueuePackaging(req);
        assertThat(res.packagingJobId()).isEqualTo(preallocatedJobId);

        ArgumentCaptor<IngestLocalVideoCommand> captor = ArgumentCaptor.forClass(IngestLocalVideoCommand.class);
        verify(ingestUseCase).ingestLocalVideo(captor.capture());
        assertThat(captor.getValue().preallocatedPackagingJobId()).isEqualTo(preallocatedJobId);
    }
}
