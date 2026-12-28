package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.exceptions.ScreenEntryVideoAlreadyAttachedException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalFirstAssetSnapshot;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceCandidateView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeBatchRequest;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeItemInput;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakePreviewResult;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeSubmitResult;
import com.universe.screen.application.usecase.ManageScreenEntryLocalFirstIngestUseCase.LocalFirstVideoIngestResult;
import com.universe.screen.application.usecase.ScreenBulkEpisodeFilenameParser.FilenameSuggestion;
import com.universe.screen.application.usecase.ScreenBulkEpisodeFilenameParser.MatchConfidence;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Phase E: Bulk Episode Filename Parser & Intake Preview/Submit Unit Tests")
class ScreenBulkEpisodeFilenameParserAndIntakeTest {

    @Test
    @DisplayName("Natural numeric ordering sorts Tap1, Tap2, Tap10 and Vietnamese Tập filenames accurately")
    void naturalNumericOrderingHandlesEpisodesAndVietnameseUnicode() {
        List<String> files = new ArrayList<>(List.of(
                "Kiem_Lai_Phan1_Tap10_4K.mp4",
                "Kiem_Lai_Phan1_Tap2_4K.mp4",
                "Kiem_Lai_Phan1_Tap1_4K.mp4",
                "Kiem_Lai_Phan2_Tap1_4K.mp4"
        ));
        files.sort(ScreenBulkEpisodeFilenameParser.NATURAL_COMPARATOR);
        assertThat(files).containsExactly(
                "Kiem_Lai_Phan1_Tap1_4K.mp4",
                "Kiem_Lai_Phan1_Tap2_4K.mp4",
                "Kiem_Lai_Phan1_Tap10_4K.mp4",
                "Kiem_Lai_Phan2_Tap1_4K.mp4"
        );
    }

    @Test
    @DisplayName("Filename parser extracts season/episode cleanly, strips 4K/1080p/x264 noise, and flags ambiguous files")
    void filenameParserHandlesVietnameseQualityNoiseSpecialsAndAmbiguity() {
        FilenameSuggestion ep1 = ScreenBulkEpisodeFilenameParser.suggestFromFilename("Kiem_Lai_Phan1_Tap1_4K.mp4");
        assertThat(ep1.seasonNumber()).isEqualTo(1);
        assertThat(ep1.episodeNumber()).isEqualTo(1);
        assertThat(ep1.confidence()).isEqualTo(MatchConfidence.HIGH);

        FilenameSuggestion ep10 = ScreenBulkEpisodeFilenameParser.suggestFromFilename("Kiếm Lai Phần 1 Tập 10 1080p x264 60fps.mp4");
        assertThat(ep10.seasonNumber()).isEqualTo(1);
        assertThat(ep10.episodeNumber()).isEqualTo(10);
        assertThat(ep10.confidence()).isEqualTo(MatchConfidence.HIGH);

        FilenameSuggestion s2e1 = ScreenBulkEpisodeFilenameParser.suggestFromFilename("Kiem_Lai_Phan2_Tap1_2160p.mp4");
        assertThat(s2e1.seasonNumber()).isEqualTo(2);
        assertThat(s2e1.episodeNumber()).isEqualTo(1);

        FilenameSuggestion sp = ScreenBulkEpisodeFilenameParser.suggestFromFilename("Kiem_Lai_Dac_Biet_4K.mp4");
        assertThat(sp.specialEpisode()).isTrue();
        assertThat(sp.episodeNumber()).isNull();

        FilenameSuggestion ambiguous = ScreenBulkEpisodeFilenameParser.suggestFromFilename("video_01_02_1080p.mp4");
        assertThat(ambiguous.confidence()).isEqualTo(MatchConfidence.AMBIGUOUS);
        assertThat(ambiguous.episodeNumber()).isNull();
    }

    @Test
    @DisplayName("Preview & Submit enforce duplicate rejection, published protection, missing episode creation, and partial success")
    void previewAndSubmitEnforceAllSafetyRulesAndPartialSuccess() {
        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.randomUUID();
        UUID ep2Id = UUID.randomUUID();
        UUID existingPubVideoId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-27T10:00:00Z");

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        title.publish(now);
        ScreenEntry ep1Published = ScreenEntry.createDraft(
                ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null,
                existingPubVideoId, null, 1576L, now
        );
        ep1Published.publish(now);
        ScreenEntry ep2Draft = ScreenEntry.createDraft(
                ep2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null,
                null, null, null, now
        );

        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenLocalFirstSourcePort sourcePort = mock(ScreenLocalFirstSourcePort.class);
        CreateScreenEntryUseCase createUseCase = mock(CreateScreenEntryUseCase.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);

        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(sourcePort.isLocalFirstEnabled()).thenReturn(true);
        when(sourcePort.listLocalSources("VIDEO")).thenReturn(List.of(
                new LocalSourceCandidateView("Kiem_Lai_Phan1_Tap1_4K.mp4", "Kiem_Lai_Phan1_Tap1_4K.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Kiem_Lai_Phan1_Tap2_4K.mp4", "Kiem_Lai_Phan1_Tap2_4K.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Kiem_Lai_Phan1_Tap3_4K.mp4", "Kiem_Lai_Phan1_Tap3_4K.mp4", 1_000_000L, "VIDEO", now)
        ));
        when(entryRepo.findByTitleId(titleId)).thenReturn(List.of(ep1Published, ep2Draft));
        when(entryRepo.findById(ep1Id)).thenReturn(Optional.of(ep1Published));
        when(entryRepo.findById(ep2Id)).thenReturn(Optional.of(ep2Draft));

        UUID ep3Id = UUID.randomUUID();
        ScreenEntry ep3Created = ScreenEntry.createDraft(
                ep3Id, titleId, "tap-3", ScreenEntryType.EPISODE, 3, "Tập 3", null,
                null, null, null, now
        );
        when(createUseCase.execute(any(CreateScreenEntryCommand.class))).thenReturn(ScreenEntryDTO.from(ep3Created));
        when(entryRepo.findById(ep3Id)).thenReturn(Optional.of(ep3Created));
        when(ingestUseCase.ingestLocalVideo(any())).thenAnswer(inv -> {
            var cmd = (ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand) inv.getArgument(0);
            UUID videoAssetId = UUID.randomUUID();
            return new LocalFirstVideoIngestResult(
                    cmd.entryId(),
                    videoAssetId,
                    cmd.relativePath(),
                    cmd.relativePath(),
                    1_000_000L,
                    null,
                    null,
                    new com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView(
                            "ENQUEUED", UUID.randomUUID(), "PENDING", videoAssetId, 1, null
                    ),
                    null
            );
        });

        ManageScreenBulkEpisodeIntakeUseCase useCase = new ManageScreenBulkEpisodeIntakeUseCase(
                titleRepo, entryRepo, sourcePort, createUseCase, ingestUseCase, null, "efficient-h264-v1", true
        );

        BulkIntakeBatchRequest req = new BulkIntakeBatchRequest(
                "batch-1",
                "efficient-h264-v1",
                List.of("2160p"),
                List.of(
                        // Published ep1 without replacement confirmation -> must be blocked
                        new BulkIntakeItemInput("r1", "Kiem_Lai_Phan1_Tap1_4K.mp4", "EXISTING_ENTRY", ep1Id, null, null, false, null, null, null),
                        // Existing draft ep2 -> valid
                        new BulkIntakeItemInput("r2", "Kiem_Lai_Phan1_Tap2_4K.mp4", "EXISTING_ENTRY", ep2Id, null, null, false, null, null, null),
                        // Duplicate source file -> must be rejected
                        new BulkIntakeItemInput("r3", "Kiem_Lai_Phan1_Tap2_4K.mp4", "CREATE_EPISODE", null, 4, "Tập 4", false, null, null, null),
                        // Missing ep3 with explicit creation -> valid
                        new BulkIntakeItemInput("r4", "Kiem_Lai_Phan1_Tap3_4K.mp4", "CREATE_EPISODE", null, 3, "Tập 3", false, null, null, null)
                )
        );

        BulkIntakePreviewResult preview = useCase.previewBatch(titleId, req);
        assertThat(preview.totalSelected()).isEqualTo(4);
        assertThat(preview.validCount()).isEqualTo(2);
        assertThat(preview.duplicateCount()).isEqualTo(1);
        assertThat(preview.existingPublishedCount()).isEqualTo(1);
        assertThat(preview.episodesToCreateCount()).isEqualTo(1);
        assertThat(preview.rows().get(0).statusCode()).isEqualTo("REPLACEMENT_CONFIRMATION_REQUIRED");
        assertThat(preview.rows().get(2).statusCode()).isEqualTo("DUPLICATE_SOURCE");
        assertThat(preview.rows().get(3).statusCode()).isEqualTo("WILL_CREATE_EPISODE");

        BulkIntakeSubmitResult submit = useCase.submitBatch(titleId, req, "owner");
        assertThat(submit.acceptedCount()).isEqualTo(2);
        assertThat(submit.failedCount()).isEqualTo(2);
        assertThat(submit.items().get(0).status()).isEqualTo("REPLACEMENT_CONFIRMATION_REQUIRED");
        assertThat(submit.items().get(1).status()).isEqualTo("ACCEPTED");
        assertThat(submit.items().get(2).status()).isEqualTo("VALIDATION_FAILED");
        assertThat(submit.items().get(3).status()).isEqualTo("ACCEPTED");
        assertThat(submit.items().get(3).createdNewEntry()).isTrue();
    }

    @Test
    @DisplayName("HOTFIX01: Per-item profile error, episode creation error, cross-mode duplicate target, and different-source retry are isolated per row")
    void hotfix01PerItemFailureIsolationCrossModeDuplicateAndDifferentSourceRetrySafety() {
        UUID titleId = UUID.randomUUID();
        UUID ep2Id = UUID.randomUUID();
        UUID ep5Id = UUID.randomUUID();
        UUID ep5ExistingAssetId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-27T10:00:00Z");

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, now
        );
        ScreenEntry ep2Draft = ScreenEntry.createDraft(
                ep2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", null,
                null, null, null, now
        );
        ScreenEntry ep5DraftWithVideoA = ScreenEntry.createDraft(
                ep5Id, titleId, "tap-5", ScreenEntryType.EPISODE, 5, "Tập 5", null,
                ep5ExistingAssetId, null, 1200L, now
        );

        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenLocalFirstSourcePort sourcePort = mock(ScreenLocalFirstSourcePort.class);
        CreateScreenEntryUseCase createUseCase = mock(CreateScreenEntryUseCase.class);
        ManageScreenEntryLocalFirstIngestUseCase ingestUseCase = mock(ManageScreenEntryLocalFirstIngestUseCase.class);

        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(sourcePort.isLocalFirstEnabled()).thenReturn(true);
        when(sourcePort.listLocalSources("VIDEO")).thenReturn(List.of(
                new LocalSourceCandidateView("Tap2_Valid.mp4", "Tap2_Valid.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Tap2_CrossModeDup.mp4", "Tap2_CrossModeDup.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Tap3_BadProfile.mp4", "Tap3_BadProfile.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Tap4_CreateFails.mp4", "Tap4_CreateFails.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Tap5_DifferentSource.mp4", "Tap5_DifferentSource.mp4", 1_000_000L, "VIDEO", now),
                new LocalSourceCandidateView("Tap6_AfterErrors.mp4", "Tap6_AfterErrors.mp4", 1_000_000L, "VIDEO", now)
        ));
        when(sourcePort.inspectLocalFirstAsset(ep5ExistingAssetId)).thenReturn(Optional.of(
                new LocalFirstAssetSnapshot(
                        ep5ExistingAssetId, "VIDEO", "ACTIVE", "PRIVATE", 1, "tag",
                        "Tap5_Original.mp4", "Tap5_Original.mp4", 1_000_000L, "video/mp4", "a".repeat(64)
                )
        ));
        when(entryRepo.findByTitleId(titleId)).thenReturn(List.of(ep2Draft, ep5DraftWithVideoA));
        when(entryRepo.findById(ep2Id)).thenReturn(Optional.of(ep2Draft));
        when(entryRepo.findById(ep5Id)).thenReturn(Optional.of(ep5DraftWithVideoA));

        UUID ep6Id = UUID.randomUUID();
        ScreenEntry ep6Created = ScreenEntry.createDraft(
                ep6Id, titleId, "tap-6", ScreenEntryType.EPISODE, 6, "Tập 6", null,
                null, null, null, now
        );
        when(createUseCase.execute(any(CreateScreenEntryCommand.class))).thenAnswer(inv -> {
            CreateScreenEntryCommand cmd = inv.getArgument(0);
            if (Integer.valueOf(4).equals(cmd.number())) {
                throw new IllegalStateException("Simulated persistence failure creating episode 4");
            }
            return ScreenEntryDTO.from(ep6Created);
        });
        when(entryRepo.findById(ep6Id)).thenReturn(Optional.of(ep6Created));

        when(ingestUseCase.ingestLocalVideo(any())).thenAnswer(inv -> {
            var cmd = (ManageScreenEntryLocalFirstIngestUseCase.IngestLocalVideoCommand) inv.getArgument(0);
            if (ep5Id.equals(cmd.entryId())) {
                assertThat(cmd.replaceExisting())
                        .as("Retried unconfirmed submission MUST pass replaceExisting=false so a different source cannot silently overwrite")
                        .isFalse();
                throw new ScreenEntryVideoAlreadyAttachedException(ep5Id, ep5ExistingAssetId);
            }
            UUID videoAssetId = UUID.randomUUID();
            return new LocalFirstVideoIngestResult(
                    cmd.entryId(), videoAssetId, cmd.relativePath(), cmd.relativePath(), 1_000_000L,
                    null, null,
                    new com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView(
                            "ENQUEUED", UUID.randomUUID(), "PENDING", videoAssetId, 1, null
                    ),
                    null
            );
        });

        ManageScreenBulkEpisodeIntakeUseCase useCase = new ManageScreenBulkEpisodeIntakeUseCase(
                titleRepo, entryRepo, sourcePort, createUseCase, ingestUseCase, null, "efficient-h264-v1", true
        );

        BulkIntakeBatchRequest req = new BulkIntakeBatchRequest(
                "batch-hotfix01",
                "efficient-h264-v1",
                List.of("2160p"),
                List.of(
                        // Row 1: valid EXISTING_ENTRY ep2
                        new BulkIntakeItemInput("r1", "Tap2_Valid.mp4", "EXISTING_ENTRY", ep2Id, null, null, false, null, null, null),
                        // Row 2: CREATE_EPISODE(2) colliding with Row 1 EXISTING_ENTRY(ep2) -> rejected per-row
                        new BulkIntakeItemInput("r2", "Tap2_CrossModeDup.mp4", "CREATE_EPISODE", null, 2, "Tập 2", false, null, null, null),
                        // Row 3: invalid per-row encodingProfile -> caught per-row, MUST NOT abort batch
                        new BulkIntakeItemInput("r3", "Tap3_BadProfile.mp4", "CREATE_EPISODE", null, 3, "Tập 3", false, null, "invalid-profile-xyz", null),
                        // Row 4: createEntryUseCase throws RuntimeException -> caught per-row, MUST NOT abort batch
                        new BulkIntakeItemInput("r4", "Tap4_CreateFails.mp4", "CREATE_EPISODE", null, 4, "Tập 4", false, null, null, null),
                        // Row 5: EXISTING_ENTRY ep5 with DIFFERENT source & confirm=false -> fails closed, never silently replaces
                        new BulkIntakeItemInput("r5", "Tap5_DifferentSource.mp4", "EXISTING_ENTRY", ep5Id, null, null, false, null, null, null),
                        // Row 6: valid CREATE_EPISODE(6) AFTER rows 2..5 failed -> MUST still succeed!
                        new BulkIntakeItemInput("r6", "Tap6_AfterErrors.mp4", "CREATE_EPISODE", null, 6, "Tập 6", false, null, null, null)
                )
        );

        BulkIntakeSubmitResult result = useCase.submitBatch(titleId, req, "owner");
        assertThat(result.totalSubmitted()).isEqualTo(6);
        assertThat(result.acceptedCount()).isEqualTo(2);
        assertThat(result.failedCount()).isEqualTo(4);
        assertThat(result.items().get(0).status()).isEqualTo("ACCEPTED");
        assertThat(result.items().get(1).status()).isEqualTo("VALIDATION_FAILED");
        assertThat(result.items().get(2).status()).isEqualTo("VALIDATION_FAILED");
        assertThat(result.items().get(3).status()).isEqualTo("FAILED");
        assertThat(result.items().get(4).status()).isEqualTo("CONFLICTING_ACTIVE_JOB");
        assertThat(result.items().get(5).status()).isEqualTo("ACCEPTED");
        assertThat(result.items().get(5).createdNewEntry()).isTrue();
    }
}
