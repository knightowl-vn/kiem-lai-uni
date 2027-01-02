package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort.EntryVideoBinding;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort.ReplacementAccountingLink;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort.ReplacementStatusCounts;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.JobStatusSummaryView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueueJobView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.MediaQueuePageView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkerAndQueueSummaryView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort.WorkspacePackagingWindowView;
import com.universe.screen.application.ports.ScreenSourceIntakePort;
import com.universe.screen.application.ports.ScreenSourceIntakePort.IntakeWorkspaceCountsView;
import com.universe.screen.application.ports.ScreenSourceIntakePort.SourceIntakeItemView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthOverview;
import com.universe.screen.application.ports.ScreenWorkerHealthPort.WorkerHealthView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.ScreenMediaWorkspaceView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.WorkspaceOperationView;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MS08-MEDIA-UX-TIMELINE02: Unified Workspace Read Model — 22 Operation & Worker Freshness Scenarios")
class GetScreenMediaWorkspaceUseCaseTest {

    private static final Instant NOW = Instant.parse("2027-01-01T14:00:00Z");

    private ScreenMediaOperationsPort mediaOpsPort;
    private ScreenEntryRepositoryPort entryRepo;
    private ScreenEntryVideoReplacementRepositoryPort replRepo;
    private ScreenTitleRepositoryPort titleRepo;
    private ScreenSourceIntakePort intakePort;
    private ScreenWorkerHealthPort workerPort;
    private GetScreenMediaWorkspaceUseCase useCase;

    private final UUID titleId = UUID.randomUUID();
    private ScreenTitle title;

    @BeforeEach
    void setup() {
        mediaOpsPort = mock(ScreenMediaOperationsPort.class);
        entryRepo = mock(ScreenEntryRepositoryPort.class);
        replRepo = mock(ScreenEntryVideoReplacementRepositoryPort.class);
        titleRepo = mock(ScreenTitleRepositoryPort.class);
        intakePort = mock(ScreenSourceIntakePort.class);
        workerPort = mock(ScreenWorkerHealthPort.class);
        useCase = new GetScreenMediaWorkspaceUseCase(
                mediaOpsPort, entryRepo, replRepo, titleRepo, intakePort, workerPort, () -> NOW
        );

        title = ScreenTitle.createDraft(
                titleId, "kiem-lai", "Kiếm Lai", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, NOW.minusSeconds(3600)
        );
        when(titleRepo.findTitlesByIds(any())).thenReturn(Map.of(titleId, title));
        when(entryRepo.findByVideoMediaAssetIdIn(any())).thenReturn(List.of());
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of());
        when(entryRepo.findEntryVideoBindingsMatchingSearch(any(), anyInt())).thenReturn(List.of());
        when(replRepo.findActiveReplacements(anyInt())).thenReturn(List.of());
        when(replRepo.findActiveReplacementsMatchingSearch(any(), any(), anyInt())).thenReturn(List.of());
        when(replRepo.findFailedReplacements(anyInt())).thenReturn(List.of());
        when(replRepo.findFailedReplacementsMatchingSearch(any(), any(), anyInt())).thenReturn(List.of());
        when(replRepo.findRecentTerminalReplacements(anyInt())).thenReturn(List.of());
        when(replRepo.findByPackagingJobIdIn(any())).thenReturn(List.of());
        when(replRepo.findReplacementLinksForAccounting(any(), anyInt())).thenReturn(List.of());
        when(replRepo.summarizeStatusCounts(any())).thenReturn(ReplacementStatusCounts.empty());
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(IntakeWorkspaceCountsView.empty());
        when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(List.of());
        when(intakePort.listOperationalAndUnresolvedIntakesMatchingSearch(any(), any(), anyInt())).thenReturn(List.of());
        when(intakePort.listRecentRelocationsWithoutJob(any(), anyInt())).thenReturn(List.of());
        when(intakePort.listRecentRelocationsWithoutJobMatchingSearch(any(), any(), any(), anyInt())).thenReturn(List.of());
        when(intakePort.listRecentHistoryIntakes(anyInt())).thenReturn(List.of());
        when(intakePort.findByPackagingJobIdIn(any())).thenReturn(List.of());
        when(mediaOpsPort.findJobsByIds(any())).thenReturn(List.of());
        when(mediaOpsPort.summarizeJobStatusesByIds(any())).thenReturn(List.of());

        WorkerHealthView online = worker("worker-kali-01", "ONLINE_BUSY", "HEALTHY", false, null);
        when(workerPort.getWorkerHealthOverview()).thenReturn(new WorkerHealthOverview(online, List.of(online)));
        when(workerPort.getWorkerHealthOverviewWithPendingJobs(anyLong())).thenReturn(new WorkerHealthOverview(online, List.of(online)));
        when(mediaOpsPort.getOperationsQueuePage(any(), any(), anyInt(), anyInt())).thenReturn(
                new MediaQueuePageView(emptyQueueSummary("ONLINE"), List.of(), 0, 20, 0, 0)
        );
        when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt())).thenReturn(null);
    }

    @Test
    @DisplayName("Scenarios 1-5: Intake waiting, partial transfer (never claims live upload), worker offline, received, and active validation")
    void intakeLifecycleAndDurableOffsetTruthfulness() {
        UUID ep1 = UUID.randomUUID(), ep2 = UUID.randomUUID(), ep3 = UUID.randomUUID(), ep4 = UUID.randomUUID();
        ScreenEntry e1 = draftEntry(ep1, 1, null), e2 = draftEntry(ep2, 2, null),
                e3 = draftEntry(ep3, 3, null), e4 = draftEntry(ep4, 4, null);
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of(e1, e2, e3, e4));

        SourceIntakeItemView waiting = intake(ep1, 1, "WAITING_FOR_TRANSFER", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 1000L, null, null, false, null);
        SourceIntakeItemView partial = intake(ep2, 2, "RECEIVING_SOURCE", "REMOTE_UPLOAD", "INITIAL_ATTACH", 400L, 1000L, null, null, false, null);
        SourceIntakeItemView received = intake(ep3, 3, "SOURCE_RECEIVED", "REMOTE_UPLOAD", "INITIAL_ATTACH", 1000L, 1000L, null, null, false, null);
        SourceIntakeItemView validating = intake(ep4, 4, "VALIDATING_SOURCE", "REMOTE_UPLOAD", "INITIAL_ATTACH", 1000L, 1000L, null, null, false, null);
        when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(List.of(waiting, partial, received, validating));
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(1, 3, 0, 0, 0));

        // Online worker
        ScreenMediaWorkspaceView wsOnline = useCase.getWorkspace("ALL", "", 0, 20, 20);
        assertThat(wsOnline.summary().activeCount()).isEqualTo(1);
        assertThat(wsOnline.summary().waitingCount()).isEqualTo(3);

        WorkspaceOperationView opWaiting = byId(wsOnline.items(), "INT:" + waiting.intakeId());
        assertThat(opWaiting.operatorStatusLabel()).isEqualTo("Đang chuẩn bị");
        assertThat(opWaiting.awaitingFileReselection()).isTrue();
        assertThat(opWaiting.statusExplanation()).contains("Chưa gửi video");
        assertThat(opWaiting.actions().primaryAction()).isEqualTo("RESUME_UPLOAD");
        assertThat(opWaiting.actions().bulkIntakeUrl()).contains("/bulk-intake");

        WorkspaceOperationView opPartial = byId(wsOnline.items(), "INT:" + partial.intakeId());
        // Must NEVER claim live transferring solely from DB RECEIVING_SOURCE!
        assertThat(opPartial.operatorStatusLabel()).isEqualTo("Chờ xử lý");
        assertThat(opPartial.progressPercent()).isEqualTo(40);
        assertThat(opPartial.uploadedOffsetBytes()).isEqualTo(400L);
        assertThat(opPartial.awaitingFileReselection()).isTrue();
        assertThat(opPartial.statusExplanation()).contains("40%").contains("Chọn lại video để tiếp tục");

        WorkspaceOperationView opReceived = byId(wsOnline.items(), "INT:" + received.intakeId());
        assertThat(opReceived.operatorStatusLabel()).isEqualTo("Chờ xử lý");
        assertThat(opReceived.statusExplanation()).contains("Đã tiếp nhận nguồn");

        WorkspaceOperationView opVal = byId(wsOnline.items(), "INT:" + validating.intakeId());
        assertThat(opVal.operatorStatusLabel()).isEqualTo("Đang xử lý");
        assertThat(opVal.episodePublicationLabel()).isEqualTo("Bản nháp");

        // Scenario 3: Worker OFFLINE -> waiting/partial intakes truthfully switch to "Chờ máy xử lý" & stale flag
        WorkerHealthView offline = worker("worker-kali-01", "OFFLINE", "UNKNOWN", false, "Máy xử lý ngoại tuyến");
        when(workerPort.getWorkerHealthOverviewWithPendingJobs(anyLong())).thenReturn(new WorkerHealthOverview(offline, List.of(offline)));
        ScreenMediaWorkspaceView wsOffline = useCase.getWorkspace("ALL", "", 0, 20, 20);
        assertThat(wsOffline.workerHealth().metricsStaleOrOffline()).isTrue();
        assertThat(byId(wsOffline.items(), "INT:" + partial.intakeId()).operatorStatusLabel()).isEqualTo("Chờ máy xử lý");
        assertThat(byId(wsOffline.items(), "INT:" + received.intakeId()).operatorStatusLabel()).isEqualTo("Chờ máy xử lý");
        // P2-A: VALIDATING_SOURCE under OFFLINE worker cannot confirm live execution
        WorkspaceOperationView opValOffline = byId(wsOffline.items(), "INT:" + validating.intakeId());
        assertThat(opValOffline.activityUnconfirmed()).isTrue();
        assertThat(opValOffline.operatorStatusLabel()).isEqualTo("Chờ máy xử lý");
        assertThat(opValOffline.statusTone()).isEqualTo("warning");
        assertThat(opValOffline.diagnostics().rawIntakeStatus()).isEqualTo("VALIDATING_SOURCE");
    }

    @Test
    @DisplayName("Scenarios 6-18 & 22: Packaging jobs, intake handoff lineage, relocation without/with job, superseded/archived/failed intakes, multi-op episode, missing linkage")
    void packagingJobsRelocationsFailuresHistoryAndMissingLinkage() {
        UUID ep5 = UUID.randomUUID(), ep6 = UUID.randomUUID(), ep7 = UUID.randomUUID(), ep8 = UUID.randomUUID();
        UUID a5 = UUID.randomUUID(), a6 = UUID.randomUUID(), a7 = UUID.randomUUID(), a8 = UUID.randomUUID();
        ScreenEntry e5 = draftEntry(ep5, 5, a5), e6 = draftEntry(ep6, 6, a6),
                e7 = publishedEntry(ep7, 7, a7), e8 = draftEntry(ep8, 8, a8);
        when(entryRepo.findByVideoMediaAssetIdIn(any())).thenReturn(List.of(e5, e6, e7, e8));
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of(e5, e6, e7, e8));

        // Scenario 6 & 8: Active encoding job with exact linked intake handoff
        UUID jEncodeId = UUID.randomUUID();
        MediaQueueJobView jEncode = job(jEncodeId, a5, "LEASED", "INITIAL_OR_FULL", "ENCODING_VIDEO", 62.0, 300L, null, false, true, false);
        SourceIntakeItemView linkedIntake = intake(ep5, 5, "PACKAGING_JOB_CREATED", "REMOTE_UPLOAD", "INITIAL_ATTACH", 1000L, 1000L, a5, jEncodeId, true, null);

        // Scenario 9: Active R2 upload job
        UUID jUploadId = UUID.randomUUID();
        MediaQueueJobView jUpload = job(jUploadId, a6, "LEASED", "INCREMENTAL_ADD_RENDITIONS", "UPLOADING_RENDITIONS", 91.0, 45L, null, false, true, false);
        SourceIntakeItemView relocWithJob = intake(ep6, 6, "PACKAGING_JOB_CREATED", "REMOTE_UPLOAD", "RELOCATE_SAME_SOURCE", 1000L, 1000L, a6, jUploadId, true, null);

        // Scenario 10: Succeeded job on DRAFT episode (must NOT imply auto-publish!)
        UUID jDoneId = UUID.randomUUID();
        MediaQueueJobView jDone = job(jDoneId, a8, "SUCCEEDED", "INITIAL_OR_FULL", null, null, null, null, false, false, false);

        // Scenario 13 & 18: Failed job on ep7 + ALSO a distinct active intake on same ep7!
        UUID jFailId = UUID.randomUUID();
        MediaQueueJobView jFail = job(jFailId, a7, "FAILED", "INITIAL_OR_FULL", null, null, null,
                "Upload failed for C:\\secret\\ep7.mp4 asset " + a7, true, false, true);
        SourceIntakeItemView ep7NewIntake = intake(ep7, 7, "WAITING_FOR_TRANSFER", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 2000L, null, null, false, null);

        // Scenario 11: Unresolved failed intake (eligible for relocation recovery + archive)
        SourceIntakeItemView unresolvedFail = new SourceIntakeItemView(
                UUID.randomUUID(), UUID.randomUUID(), "k-fail", "admin",
                titleId, ep8, "Tập 8", 8, "REMOTE_UPLOAD", "worker-kali-01", "root",
                "uploads/ep8.mp4", "ep8.mp4", 1000L, 1000L, 100, "2160p", "efficient-h264-v1",
                false, "INITIAL_ATTACH", "INTAKE_FAILED", "a".repeat(64),
                null, null, null, null, null, null,
                "SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED", "ScreenEntry [" + ep8 + "] đã có video media asset",
                false, 1, null, NOW.minusSeconds(500), NOW.minusSeconds(400), null, false, null
        );

        // Scenario 16: Completed same-source relocation with NO new packaging job
        SourceIntakeItemView relocNoJob = intake(ep7, 7, "PACKAGING_JOB_CREATED", "REMOTE_UPLOAD", "RELOCATE_SAME_SOURCE", 1000L, 1000L, a7, null, true, null);

        // Scenario 12, 14, 15, 22: History items (superseded failure, archived, cancelled, missing linked job)
        SourceIntakeItemView supersededFail = new SourceIntakeItemView(
                UUID.randomUUID(), UUID.randomUUID(), "k-sup", "admin",
                titleId, ep5, "Tập 5", 5, "REMOTE_UPLOAD", "worker-kali-01", "root",
                null, "ep5_old.mp4", 1000L, 1000L, 100, "2160p", "efficient-h264-v1",
                false, "INITIAL_ATTACH", "INTAKE_FAILED", null, null, null, null, null, null, null,
                "SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED", "Old err", false, 1, null,
                NOW.minusSeconds(1200), NOW.minusSeconds(1100), null, true, linkedIntake.intakeId()
        );
        SourceIntakeItemView archivedIntake = new SourceIntakeItemView(
                UUID.randomUUID(), UUID.randomUUID(), "k-arch", "admin",
                titleId, ep8, "Tập 8", 8, "REMOTE_UPLOAD", "worker-kali-01", "root",
                null, "ep8_arch.mp4", 1000L, 0L, 0, "2160p", "efficient-h264-v1",
                false, "INITIAL_ATTACH", "CANCELLED", null, null, null, null, null, null, null,
                "ARCHIVED_BY_ADMIN", "Đã lưu trữ", false, 0, null,
                NOW.minusSeconds(900), NOW.minusSeconds(800), NOW.minusSeconds(800), true, null
        );
        UUID ghostJobId = UUID.randomUUID();
        SourceIntakeItemView orphanHistory = intake(ep8, 8, "PACKAGING_JOB_CREATED", "REMOTE_UPLOAD", "INITIAL_ATTACH", 1000L, 1000L, a8, ghostJobId, true, null);

        when(mediaOpsPort.getOperationsQueuePage(any(), any(), anyInt(), anyInt())).thenReturn(
                new MediaQueuePageView(
                        new WorkerAndQueueSummaryView("ONLINE", "worker-kali-01", NOW, 1, 0, 2, 1, 1, 0, "HEALTHY", null),
                        List.of(jEncode, jUpload, jFail, jDone), 0, 20, 4, 1
                )
        );
        when(intakePort.findByPackagingJobIdIn(any())).thenReturn(List.of(linkedIntake, relocWithJob));
        when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(List.of(ep7NewIntake, unresolvedFail));
        when(intakePort.listRecentRelocationsWithoutJob(any(), anyInt())).thenReturn(List.of(relocNoJob));
        when(intakePort.listRecentHistoryIntakes(anyInt())).thenReturn(List.of(supersededFail, archivedIntake, orphanHistory));
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(0, 1, 1, 1, 3));

        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "", 0, 20, 20);

        // Accurate combined counters (no double counting, superseded excluded)
        assertThat(ws.summary().activeCount()).isEqualTo(2);
        assertThat(ws.summary().waitingCount()).isEqualTo(1);
        assertThat(ws.summary().needsAttentionCount()).isEqualTo(2); // jFail + unresolvedFail (NOT supersededFail!)
        assertThat(ws.summary().recentCompletedCount()).isEqualTo(2); // jDone + relocNoJob

        // Encoding job has linked intake lineage
        WorkspaceOperationView opEnc = byId(ws.items(), "JOB:" + jEncodeId);
        assertThat(opEnc.operatorStatusLabel()).isEqualTo("Đang xử lý");
        assertThat(opEnc.statusExplanation()).isEqualTo("Đang mã hóa");
        assertThat(opEnc.intakeId()).isEqualTo(linkedIntake.intakeId());
        assertThat(opEnc.diagnostics().linkageNote()).contains("LINKED_INTAKE");

        // R2 upload job with relocation lineage
        WorkspaceOperationView opUp = byId(ws.items(), "JOB:" + jUploadId);
        assertThat(opUp.statusExplanation()).isEqualTo("Đang lưu video");
        assertThat(opUp.sourceAction()).isEqualTo("RELOCATE_SAME_SOURCE");

        // Succeeded job keeps DRAFT publication distinct
        WorkspaceOperationView opDone = byId(ws.items(), "JOB:" + jDoneId);
        assertThat(opDone.operatorStatusLabel()).isEqualTo("Sẵn sàng");
        assertThat(opDone.episodePublicationLabel()).isEqualTo("Bản nháp");
        assertThat(opDone.statusExplanation()).contains("chưa tự động xuất bản");

        // Failed job sanitizes absolute path & UUID, retains checkpoint hint
        WorkspaceOperationView opFail = byId(ws.items(), "JOB:" + jFailId);
        assertThat(opFail.operatorStatusLabel()).isEqualTo("Cần xử lý");
        assertThat(opFail.statusExplanation()).doesNotContain("C:\\secret").doesNotContain(a7.toString());
        assertThat(opFail.checkpointRetained()).isTrue();
        assertThat(opFail.actions().canRetryJob()).isTrue();

        // Scenario 18: Both ep7 failed job AND ep7 new intake remain distinct!
        assertThat(byId(ws.items(), "INT:" + ep7NewIntake.intakeId())).isNotNull();

        // Scenario 11: Unresolved failed intake offers relocation recovery + archive
        WorkspaceOperationView opUnres = byId(ws.items(), "INT:" + unresolvedFail.intakeId());
        assertThat(opUnres.actions().canRecoverRelocation()).isTrue();
        assertThat(opUnres.actions().canArchiveIntake()).isTrue();

        // Scenario 16: Same-source relocation with no new job is valid completed op
        WorkspaceOperationView opReloc = byId(ws.items(), "INT:" + relocNoJob.intakeId());
        assertThat(opReloc.operatorStatusLabel()).isEqualTo("Sẵn sàng");
        assertThat(opReloc.diagnostics().linkageNote()).isEqualTo("SAME_SOURCE_RELOCATION_NO_NEW_JOB");

        // History: superseded excluded from active list, archived labeled "Đã lưu trữ", missing job flagged
        assertThat(ws.items().stream().map(WorkspaceOperationView::operationId))
                .doesNotContain("INT:" + supersededFail.intakeId(), "INT:" + archivedIntake.intakeId());
        WorkspaceOperationView hArch = byId(ws.history(), "INT:" + archivedIntake.intakeId());
        assertThat(hArch.operatorStatusLabel()).isEqualTo("Đã lưu trữ");
        assertThat(hArch.actions().canArchiveIntake()).isFalse();
        assertThat(hArch.actions().canRetryIntake()).isFalse();

        WorkspaceOperationView hOrphan = byId(ws.history(), "INT:" + orphanHistory.intakeId());
        assertThat(hOrphan.diagnostics().linkageNote()).isEqualTo("MISSING_LINKED_JOB");
    }

    @Test
    @DisplayName("Scenarios 19-21: Staged replacement merges with exact packaging job (zero duplicate), keeps READY_FOR_CUTOVER actionable after job succeeds, and protects live PUBLISHED video")
    void stagedReplacementDeduplicationAndCutoverPreservation() {
        UUID ep9 = UUID.randomUUID(), ep10 = UUID.randomUUID();
        UUID liveA9 = UUID.randomUUID(), candA9 = UUID.randomUUID(), job9Id = UUID.randomUUID();
        UUID liveA10 = UUID.randomUUID(), candA10 = UUID.randomUUID(), job10Id = UUID.randomUUID();
        ScreenEntry e9 = publishedEntry(ep9, 9, liveA9);
        ScreenEntry e10 = publishedEntry(ep10, 10, liveA10);
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of(e9, e10));

        ScreenEntryVideoReplacement replPackaging = replacement(ep9, liveA9, candA9, job9Id, ScreenVideoReplacementStatus.PACKAGING);
        ScreenEntryVideoReplacement replCutover = replacement(ep10, liveA10, candA10, job10Id, ScreenVideoReplacementStatus.READY_FOR_CUTOVER);
        when(replRepo.findActiveReplacements(anyInt())).thenReturn(List.of(replPackaging, replCutover));
        when(replRepo.summarizeStatusCounts(any())).thenReturn(new ReplacementStatusCounts(0, 1, 1, 0, 0, 0));

        MediaQueueJobView j9 = job(job9Id, candA9, "LEASED", "INITIAL_OR_FULL", "ENCODING_VIDEO", 35.0, 600L, null, false, true, false);
        MediaQueueJobView j10 = job(job10Id, candA10, "SUCCEEDED", "INITIAL_OR_FULL", null, null, null, null, false, false, false);
        when(mediaOpsPort.findJobsByIds(any())).thenReturn(List.of(j9, j10));
        when(mediaOpsPort.getOperationsQueuePage(any(), any(), anyInt(), anyInt())).thenReturn(
                new MediaQueuePageView(
                        new WorkerAndQueueSummaryView("ONLINE", "worker-kali-01", NOW, 1, 0, 1, 0, 1, 0, "HEALTHY", null),
                        List.of(j9, j10), 0, 20, 2, 1
                )
        );

        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "", 0, 20, 20);

        // Exactly 2 unified operations — NEVER 4 (zero duplication of replacement + linked job!)
        assertThat(ws.items()).hasSize(2);
        assertThat(ws.items()).allMatch(op -> "STAGED_REPLACEMENT".equals(op.operationType()));

        // Counters: 1 active (packaging), 1 waiting (awaiting cutover), 0 recentCompleted (cutover not committed yet!)
        assertThat(ws.summary().activeCount()).isEqualTo(1);
        assertThat(ws.summary().waitingCount()).isEqualTo(1);
        assertThat(ws.summary().recentCompletedCount()).isEqualTo(0);

        WorkspaceOperationView opPack = byId(ws.items(), "REPL:" + replPackaging.getId());
        assertThat(opPack.operatorStatusLabel()).isEqualTo("Đang xử lý");
        assertThat(opPack.progressPercent()).isEqualTo(35);
        assertThat(opPack.episodePublicationLabel()).isEqualTo("Công khai");
        assertThat(opPack.liveVideoProtected()).isTrue();
        assertThat(opPack.actions().canCancelJob()).isTrue();

        WorkspaceOperationView opCut = byId(ws.items(), "REPL:" + replCutover.getId());
        assertThat(opCut.operatorStatusLabel()).isEqualTo("Sẵn sàng");
        assertThat(opCut.awaitingCutoverConfirmation()).isTrue();
        assertThat(opCut.statusExplanation()).contains("Chờ xác nhận chuyển đổi").contains("chưa thay đổi");
        assertThat(opCut.actions().primaryAction()).isEqualTo("OPEN_CUTOVER");
        assertThat(opCut.actions().cutoverUrl()).contains("#stagedReplacementSection");
    }

    @Test
    @DisplayName("Worker freshness: unavailable telemetry fails truthfully without fabricating healthy status")
    void workerTelemetryUnavailableFailsTruthfully() {
        when(workerPort.getWorkerHealthOverviewWithPendingJobs(anyLong())).thenThrow(new IllegalStateException("DB read error"));
        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "", 0, 20, 20);
        assertThat(ws.workerHealth().telemetryAvailable()).isFalse();
        assertThat(ws.workerHealth().metricsStaleOrOffline()).isTrue();
        assertThat(ws.workerHealth().primary()).isNull();
    }

    @Test
    @DisplayName("Pagination & bounded port calls: multi-page deterministic slicing across mixed operations uses strictly O(1) batched port calls (ZERO N+1)")
    void multiPagePaginationAndBoundedPortCalls() {
        UUID ep1 = UUID.randomUUID(), ep2 = UUID.randomUUID(), ep3 = UUID.randomUUID(), ep4 = UUID.randomUUID();
        UUID a1 = UUID.randomUUID(), a2 = UUID.randomUUID();
        ScreenEntry e1 = draftEntry(ep1, 1, a1), e2 = draftEntry(ep2, 2, a2),
                e3 = draftEntry(ep3, 3, null), e4 = draftEntry(ep4, 4, null);
        when(entryRepo.findByVideoMediaAssetIdIn(any())).thenReturn(List.of(e1, e2));
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of(e3, e4));

        MediaQueueJobView j1 = job(UUID.randomUUID(), a1, "LEASED", "INITIAL_OR_FULL", "ENCODING_VIDEO", 50.0, 200L, null, false, true, false);
        MediaQueueJobView j2 = job(UUID.randomUUID(), a2, "PENDING", "INITIAL_OR_FULL", null, null, null, null, false, true, false);
        SourceIntakeItemView i3 = intake(ep3, 3, "WAITING_FOR_TRANSFER", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 1000L, null, null, false, null);
        SourceIntakeItemView i4 = intake(ep4, 4, "INTAKE_FAILED", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 1000L, null, null, false, null);

        when(mediaOpsPort.getOperationsQueuePage(any(), any(), anyInt(), anyInt())).thenReturn(
                new MediaQueuePageView(
                        new WorkerAndQueueSummaryView("ONLINE", "worker-kali-01", NOW, 1, 1, 1, 0, 0, 0, "HEALTHY", null),
                        List.of(j1, j2), 0, 10, 2, 1
                )
        );
        when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(List.of(i3, i4));
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(0, 1, 1, 0, 0));

        ScreenMediaWorkspaceView p0 = useCase.getWorkspace("ALL", "", 0, 2, 20);
        ScreenMediaWorkspaceView p1 = useCase.getWorkspace("ALL", "", 1, 2, 20);

        assertThat(p0.totalElements()).isEqualTo(4L);
        assertThat(p0.totalPages()).isEqualTo(2);
        assertThat(p0.items()).hasSize(2);
        assertThat(p1.items()).hasSize(2);
        // Deterministic ordering: LEASED (rank 0) -> FAILED (rank 1) -> PENDING (rank 2) -> WAITING_FOR_TRANSFER (rank 3)
        assertThat(p0.items().get(0).operationId()).isEqualTo("JOB:" + j1.jobId());
        assertThat(p0.items().get(1).operationId()).isEqualTo("INT:" + i4.intakeId());
        assertThat(p1.items().get(0).operationId()).isEqualTo("JOB:" + j2.jobId());
        assertThat(p1.items().get(1).operationId()).isEqualTo("INT:" + i3.intakeId());

        // Exact O(1) batched port call counts across 2 workspace invocations (zero per-row calls!)
        verify(workerPort, times(2)).getWorkerHealthOverviewWithPendingJobs(anyLong());
        verify(intakePort, times(2)).summarizeWorkspaceIntakeCounts(any());
        verify(replRepo, times(2)).summarizeStatusCounts(any());
        verify(titleRepo, times(2)).findTitlesByIds(any());
        verify(entryRepo, times(2)).findByVideoMediaAssetIdIn(any());
        verify(entryRepo, times(2)).findAllByIdIn(any());
    }

    @Test
    @DisplayName("CORRECTIVE01 P1-A: Boundary datasets 20/21, 49/50/51 jobs, 99/100/101 intakes, 99/100/101 replacements, 199/200/201 ops, and Integer.MAX_VALUE page safety")
    void paginationBoundariesAndOverflowProtection() {
        // 1. 20 vs 21 ops
        assertJobBoundary(20, 20, false, 1, 20);
        assertJobBoundary(21, 21, false, 2, 1);

        // 2. 49, 50, 51 packaging jobs (proves old 50-clamp is fixed via dedicated workspace window!)
        assertJobBoundary(49, 49, false, 3, 9);
        assertJobBoundary(50, 50, false, 3, 10);
        assertJobBoundary(51, 51, false, 3, 11);

        // 3. 199, 200, 201 packaging jobs (201 truthfully marks paginationBounded=true, reachablePages=10, pages 0..9 navigable)
        assertJobBoundary(199, 199, false, 10, 19);
        assertJobBoundary(200, 200, false, 10, 20);
        assertJobBoundary(201, 200, true, 10, 20);

        // 4. Integer.MAX_VALUE page input -> zero integer overflow, returns empty page safely
        ScreenMediaWorkspaceView absurdPage = useCase.getWorkspace("ALL", "", Integer.MAX_VALUE, 20, 20);
        assertThat(absurdPage.items()).isEmpty();
        assertThat(absurdPage.page()).isEqualTo(Integer.MAX_VALUE);

        // 5. 99, 100, 101 operational intakes (all 101 reachable within 200 window)
        for (int n : new int[]{99, 100, 101}) {
            List<SourceIntakeItemView> list = new java.util.ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                list.add(intake(UUID.randomUUID(), i + 1, "WAITING_FOR_TRANSFER", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 1000L, null, null, false, null));
            }
            when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt()))
                    .thenReturn(new WorkspacePackagingWindowView(0, 0, 0, 0, 0, List.of(), 0));
            when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(0, n, 0, 0, 0));
            when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(list);
            when(replRepo.summarizeStatusCounts(any())).thenReturn(ReplacementStatusCounts.empty());

            ScreenMediaWorkspaceView lastPage = useCase.getWorkspace("ALL", "", (n - 1) / 20, 20, 20);
            assertThat(lastPage.totalElements()).isEqualTo(n);
            assertThat(lastPage.reachableElements()).isEqualTo(n);
            assertThat(lastPage.paginationBounded()).isFalse();
            assertThat(lastPage.items()).hasSize(n % 20 == 0 ? 20 : n % 20);
        }

        // 6. 99, 100, 101 active replacements (all 101 reachable & exact accounting!)
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(IntakeWorkspaceCountsView.empty());
        when(intakePort.listOperationalAndUnresolvedIntakes(anyInt())).thenReturn(List.of());
        for (int n : new int[]{99, 100, 101}) {
            List<ScreenEntryVideoReplacement> repls = new java.util.ArrayList<>(n);
            List<ReplacementAccountingLink> links = new java.util.ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                UUID uncreatedJobId = UUID.randomUUID();
                ScreenEntryVideoReplacement r = replacement(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), uncreatedJobId, ScreenVideoReplacementStatus.STAGED);
                repls.add(r);
                links.add(new ReplacementAccountingLink(r.getId(), r.getStatus(), uncreatedJobId, null));
            }
            when(replRepo.summarizeStatusCounts(any())).thenReturn(new ReplacementStatusCounts(n, 0, 0, 0, 0, 0));
            when(replRepo.findActiveReplacements(anyInt())).thenReturn(repls);
            when(replRepo.findReplacementLinksForAccounting(any(), anyInt())).thenReturn(links);

            ScreenMediaWorkspaceView lastPage = useCase.getWorkspace("ALL", "", (n - 1) / 20, 20, 20);
            assertThat(lastPage.totalElements()).isEqualTo(n);
            assertThat(lastPage.reachableElements()).isEqualTo(n);
            assertThat(lastPage.paginationBounded()).isFalse();
            assertThat(lastPage.summary().waitingCount()).isEqualTo(n);
            assertThat(lastPage.summary().countsExact()).isTrue();
            assertThat(lastPage.items()).hasSize(n % 20 == 0 ? 20 : n % 20);
        }
    }

    private void assertJobBoundary(int totalJobs, int expectedReachable, boolean expectedBounded, int expectedReachablePages, int expectedLastPageCount) {
        List<MediaQueueJobView> returned = new java.util.ArrayList<>(expectedReachable);
        for (int i = 0; i < expectedReachable; i++) {
            returned.add(job(UUID.randomUUID(), UUID.randomUUID(), "PENDING", "INITIAL_OR_FULL", null, null, null, null, false, true, false));
        }
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(IntakeWorkspaceCountsView.empty());
        when(replRepo.summarizeStatusCounts(any())).thenReturn(ReplacementStatusCounts.empty());
        when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt())).thenReturn(
                new WorkspacePackagingWindowView(totalJobs, 0, 0, 0, 0, returned, totalJobs)
        );

        java.util.Set<String> seenIds = new java.util.LinkedHashSet<>();
        for (int p = 0; p < expectedReachablePages; p++) {
            ScreenMediaWorkspaceView view = useCase.getWorkspace("ALL", "", p, 20, 20);
            assertThat(view.totalElements()).isEqualTo(totalJobs);
            assertThat(view.reachableElements()).isEqualTo(expectedReachable);
            assertThat(view.reachablePages()).isEqualTo(expectedReachablePages);
            assertThat(view.paginationBounded()).isEqualTo(expectedBounded);
            if (expectedBounded) {
                assertThat(view.scopeNotice()).isNotBlank();
            }
            if (p == expectedReachablePages - 1) {
                assertThat(view.items()).hasSize(expectedLastPageCount);
            } else {
                assertThat(view.items()).hasSize(20);
            }
            for (WorkspaceOperationView item : view.items()) {
                assertThat(seenIds.add(item.operationId())).as("No duplicate op across pages").isTrue();
            }
        }
        assertThat(seenIds).hasSize(expectedReachable);
    }

    @Test
    @DisplayName("CORRECTIVE01 P1-B & P1-C: Exact deduplicated counters for all replacement cases, no CUTOVER_COMMITTED double-count, no candidateAssetId false merge, and truthful >500 cap")
    void exactDeduplicatedCountersAndStrictLinkage() {
        UUID eCut = UUID.randomUUID(), eFailNoJob = UUID.randomUUID(), eFailWithFailJob = UUID.randomUUID(),
                eFailWithOkJob = UUID.randomUUID(), ePackNoJob = UUID.randomUUID(), eReady = UUID.randomUUID();
        UUID aCandShared = UUID.randomUUID();
        UUID jCutId = UUID.randomUUID(), jFailSameId = UUID.randomUUID(), jOkThenReplFailedId = UUID.randomUUID(),
                jReadyId = UUID.randomUUID(), jDistinctOnSameCandAssetId = UUID.randomUUID();

        ScreenEntryVideoReplacement rCut = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), eCut, "cut-1", "a".repeat(64), null, 1L, "o1", NOW.plusSeconds(60), 1L,
                UUID.randomUUID(), 1, aCandShared, 1, "uploads/cut.mp4", 1000L, NOW.toEpochMilli(), 0,
                null, "b".repeat(64), 100L, "2160p", UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null, true, false, jCutId, NOW.minusSeconds(200),
                ScreenVideoReplacementStatus.CUTOVER_COMMITTED, null, null, "admin", "admin", null,
                NOW.minusSeconds(300), NOW.minusSeconds(20), NOW.minusSeconds(40), NOW.minusSeconds(20), null, null, null, 1L
        );
        ScreenEntryVideoReplacement rReady = replacement(eReady, UUID.randomUUID(), UUID.randomUUID(), jReadyId, ScreenVideoReplacementStatus.READY_FOR_CUTOVER);
        UUID uncreatedPackJobId = UUID.randomUUID();
        UUID uncreatedFailJobId = UUID.randomUUID();
        ScreenEntryVideoReplacement rPackNoJob = replacement(ePackNoJob, UUID.randomUUID(), UUID.randomUUID(), uncreatedPackJobId, ScreenVideoReplacementStatus.PACKAGING);
        ScreenEntryVideoReplacement rFailNoJob = replacement(eFailNoJob, UUID.randomUUID(), UUID.randomUUID(), uncreatedFailJobId, ScreenVideoReplacementStatus.FAILED);
        ScreenEntryVideoReplacement rFailWithFailJob = replacement(eFailWithFailJob, UUID.randomUUID(), UUID.randomUUID(), jFailSameId, ScreenVideoReplacementStatus.FAILED);
        ScreenEntryVideoReplacement rFailWithOkJob = replacement(eFailWithOkJob, UUID.randomUUID(), UUID.randomUUID(), jOkThenReplFailedId, ScreenVideoReplacementStatus.FAILED);

        MediaQueueJobView jCut = job(jCutId, aCandShared, "SUCCEEDED", "INITIAL_OR_FULL", null, null, null, null, false, false, false);
        MediaQueueJobView jReady = job(jReadyId, rReady.getCandidateVideoMediaAssetId(), "SUCCEEDED", "INITIAL_OR_FULL", null, null, null, null, false, false, false);
        MediaQueueJobView jFailSame = job(jFailSameId, rFailWithFailJob.getCandidateVideoMediaAssetId(), "FAILED", "INITIAL_OR_FULL", null, null, null, "FFmpeg fail", true, false, false);
        MediaQueueJobView jOkThenReplFail = job(jOkThenReplFailedId, rFailWithOkJob.getCandidateVideoMediaAssetId(), "SUCCEEDED", "INITIAL_OR_FULL", null, null, null, null, false, false, false);
        // Distinct incremental job on the EXACT SAME candidateVideoMediaAssetId as rCut (must NOT be suppressed!)
        MediaQueueJobView jDistinctSameAsset = job(jDistinctOnSameCandAssetId, aCandShared, "PENDING", "INCREMENTAL_ADD_RENDITIONS", null, null, null, null, false, true, false);

        when(replRepo.summarizeStatusCounts(any())).thenReturn(new ReplacementStatusCounts(0, 1, 1, 3, 1, 1));
        when(replRepo.findActiveReplacements(anyInt())).thenReturn(List.of(rReady, rPackNoJob));
        when(replRepo.findFailedReplacements(anyInt())).thenReturn(List.of(rFailNoJob, rFailWithFailJob, rFailWithOkJob));
        when(replRepo.findRecentTerminalReplacements(anyInt())).thenReturn(List.of(rCut));
        when(replRepo.findReplacementLinksForAccounting(any(), anyInt())).thenReturn(List.of(
                new ReplacementAccountingLink(rCut.getId(), ScreenVideoReplacementStatus.CUTOVER_COMMITTED, jCutId, NOW.minusSeconds(20)),
                new ReplacementAccountingLink(rReady.getId(), ScreenVideoReplacementStatus.READY_FOR_CUTOVER, jReadyId, null),
                new ReplacementAccountingLink(rPackNoJob.getId(), ScreenVideoReplacementStatus.PACKAGING, uncreatedPackJobId, null),
                new ReplacementAccountingLink(rFailNoJob.getId(), ScreenVideoReplacementStatus.FAILED, uncreatedFailJobId, null),
                new ReplacementAccountingLink(rFailWithFailJob.getId(), ScreenVideoReplacementStatus.FAILED, jFailSameId, null),
                new ReplacementAccountingLink(rFailWithOkJob.getId(), ScreenVideoReplacementStatus.FAILED, jOkThenReplFailedId, null)
        ));
        when(mediaOpsPort.findJobsByIds(any())).thenReturn(List.of(jReady, jFailSame, jOkThenReplFail));
        when(mediaOpsPort.summarizeJobStatusesByIds(any())).thenReturn(List.of(
                new JobStatusSummaryView(jCutId, "SUCCEEDED", NOW.minusSeconds(30))
        ));
        // jobWindow has: 1 waiting (jDistinctSameAsset), 0 active, 1 failed (jFailSame), 3 recentCompleted (jCut, jReady, jOkThenReplFail)
        when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt())).thenReturn(
                new WorkspacePackagingWindowView(1, 0, 1, 3, 0,
                        List.of(jDistinctSameAsset, jFailSame, jCut, jReady, jOkThenReplFail), 5)
        );

        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "", 0, 20, 20);

        // Waiting = 1 (jDistinctSameAsset) + 1 (rReady) + 1 (rPackNoJob) = 3
        assertThat(ws.summary().waitingCount()).isEqualTo(3);
        // Needs attention = 1 (jFailSame/rFailWithFailJob counted ONCE) + 1 (rFailNoJob) + 1 (rFailWithOkJob) = 3
        assertThat(ws.summary().needsAttentionCount()).isEqualTo(3);
        // Recent completed = 3 - 3 overlaps (jReady, jCut, jOkThenReplFail) + 1 (recentCutoverCommittedCount for rCut) = 1 (NO DOUBLE COUNT!)
        assertThat(ws.summary().recentCompletedCount()).isEqualTo(1);
        assertThat(ws.summary().countsExact()).isTrue();

        // Distinct job on same candidate asset MUST NOT be suppressed!
        assertThat(ws.items().stream().map(WorkspaceOperationView::operationId))
                .contains("JOB:" + jDistinctOnSameCandAssetId, "REPL:" + rFailNoJob.getId(), "REPL:" + rFailWithOkJob.getId(), "JOB:" + jFailSameId)
                .doesNotContain("REPL:" + rFailWithFailJob.getId(), "JOB:" + jReadyId, "JOB:" + jOkThenReplFailedId);

        // COMPLETED filter must NOT include READY_FOR_CUTOVER!
        ScreenMediaWorkspaceView wsCompleted = useCase.getWorkspace("COMPLETED", "", 0, 20, 20);
        assertThat(wsCompleted.items().stream().map(WorkspaceOperationView::operationId))
                .doesNotContain("REPL:" + rReady.getId());

        // > 500 relevant replacements must truthfully set countsExact = false
        when(replRepo.summarizeStatusCounts(any())).thenReturn(new ReplacementStatusCounts(505, 0, 0, 0, 0, 0));
        ScreenMediaWorkspaceView wsOverCap = useCase.getWorkspace("ALL", "", 0, 20, 20);
        assertThat(wsOverCap.summary().countsExact()).isFalse();
        assertThat(wsOverCap.summary().countsScopeNote()).contains("500");
    }

    @Test
    @DisplayName("CORRECTIVE01 P2-A & P2-B: Stale/offline worker preserves last-known progress without live ETA, and includeHistory=false skips history queries")
    void staleWorkerTruthfulActivityAndOptionalHistorySkip() {
        UUID ep1 = UUID.randomUUID(), a1 = UUID.randomUUID(), j1Id = UUID.randomUUID();
        UUID ep2 = UUID.randomUUID(), a2Live = UUID.randomUUID(), a2Cand = UUID.randomUUID(), j2Id = UUID.randomUUID();
        ScreenEntry e1 = draftEntry(ep1, 1, a1);
        ScreenEntry e2 = publishedEntry(ep2, 2, a2Live);
        when(entryRepo.findByVideoMediaAssetIdIn(any())).thenReturn(List.of(e1));
        when(entryRepo.findAllByIdIn(any())).thenReturn(List.of(e1, e2));

        WorkerHealthView staleWorker = worker("worker-kali-01", "STALE", "HEALTHY", false, "Tín hiệu máy xử lý đang chậm");
        when(workerPort.getWorkerHealthOverviewWithPendingJobs(anyLong()))
                .thenReturn(new WorkerHealthOverview(staleWorker, List.of(staleWorker)));

        MediaQueueJobView j1 = job(j1Id, a1, "LEASED", "INITIAL_OR_FULL", "ENCODING_VIDEO", 64.0, 240L, null, false, true, false);
        MediaQueueJobView j2 = job(j2Id, a2Cand, "LEASED", "INITIAL_OR_FULL", "UPLOADING_RENDITIONS", 48.0, 180L, null, false, true, false);
        ScreenEntryVideoReplacement r2 = replacement(ep2, a2Live, a2Cand, j2Id, ScreenVideoReplacementStatus.PACKAGING);

        when(replRepo.summarizeStatusCounts(any())).thenReturn(new ReplacementStatusCounts(0, 1, 0, 0, 0, 5));
        when(replRepo.findActiveReplacements(anyInt())).thenReturn(List.of(r2));
        when(replRepo.findReplacementLinksForAccounting(any(), anyInt())).thenReturn(
                List.of(new ReplacementAccountingLink(r2.getId(), ScreenVideoReplacementStatus.PACKAGING, j2Id, null))
        );
        when(mediaOpsPort.findJobsByIds(any())).thenReturn(List.of(j2));
        when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt())).thenReturn(
                new WorkspacePackagingWindowView(0, 2, 0, 0, 0, List.of(j1, j2), 2)
        );
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(0, 0, 0, 0, 12));

        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "", 0, 20, 20, false);

        // P2-A: LEASED job & PACKAGING replacement under STALE worker preserve last-known % but clear live ETA & mark unconfirmed!
        WorkspaceOperationView opJob = byId(ws.items(), "JOB:" + j1Id);
        assertThat(opJob.activityUnconfirmed()).isTrue();
        assertThat(opJob.progressPercent()).isEqualTo(64);
        assertThat(opJob.etaSeconds()).isNull();
        assertThat(opJob.operatorStatusLabel()).isEqualTo("Chờ máy xử lý");
        assertThat(opJob.statusTone()).isEqualTo("warning");
        assertThat(opJob.statusExplanation()).contains("ghi nhận lần cuối");
        assertThat(opJob.diagnostics().rawJobStatus()).isEqualTo("LEASED");

        WorkspaceOperationView opRepl = byId(ws.items(), "REPL:" + r2.getId());
        assertThat(opRepl.activityUnconfirmed()).isTrue();
        assertThat(opRepl.progressPercent()).isEqualTo(48);
        assertThat(opRepl.etaSeconds()).isNull();
        assertThat(opRepl.operatorStatusLabel()).isEqualTo("Chờ máy xử lý");
        assertThat(opRepl.diagnostics().rawReplacementStatus()).isEqualTo("PACKAGING");

        // P2-B: includeHistory=false skips history queries while keeping global historyCount accurate!
        assertThat(ws.historyLoaded()).isFalse();
        assertThat(ws.history()).isEmpty();
        assertThat(ws.summary().historyCount()).isEqualTo(17L); // 12 + 5
        verify(intakePort, never()).listRecentHistoryIntakes(anyInt());
        verify(replRepo, never()).findRecentTerminalReplacements(anyInt());
    }

    @Test
    @DisplayName("CORRECTIVE01 P1-C: Search uses SQL-side filtered queries and flags searchBounded when search hits cap")
    void searchUsesSqlSideFilterAndReportsSearchBounded() {
        List<EntryVideoBinding> cappedBindings = new java.util.ArrayList<>(200);
        for (int i = 0; i < 200; i++) {
            cappedBindings.add(new EntryVideoBinding(UUID.randomUUID(), UUID.randomUUID()));
        }
        when(entryRepo.findEntryVideoBindingsMatchingSearch("Kiem", 200)).thenReturn(cappedBindings);
        when(intakePort.summarizeWorkspaceIntakeCounts(any())).thenReturn(new IntakeWorkspaceCountsView(0, 1, 0, 0, 0));
        SourceIntakeItemView oldMatch = intake(cappedBindings.get(0).entryId(), 99, "WAITING_FOR_TRANSFER", "REMOTE_UPLOAD", "INITIAL_ATTACH", 0L, 1000L, null, null, false, null);
        when(intakePort.listOperationalAndUnresolvedIntakesMatchingSearch(any(), any(), anyInt())).thenReturn(List.of(oldMatch));
        when(mediaOpsPort.getWorkspacePackagingWindow(any(), any(), anyInt())).thenReturn(
                new WorkspacePackagingWindowView(0, 0, 0, 0, 0, List.of(), 0)
        );

        ScreenMediaWorkspaceView ws = useCase.getWorkspace("ALL", "Kiem", 0, 20, 20);
        assertThat(ws.searchBounded()).isTrue();
        assertThat(ws.scopeNotice()).contains("giới hạn");
        assertThat(ws.items()).hasSize(1);
        verify(intakePort).listOperationalAndUnresolvedIntakesMatchingSearch(any(), any(), anyInt());
    }

    private static WorkspaceOperationView byId(List<WorkspaceOperationView> list, String id) {
        return list.stream().filter(o -> id.equals(o.operationId())).findFirst()
                .orElseThrow(() -> new AssertionError("Expected operation " + id + " in " + list.stream().map(WorkspaceOperationView::operationId).toList()));
    }

    private ScreenEntry draftEntry(UUID id, int ep, UUID assetId) {
        return ScreenEntry.createDraft(id, titleId, "tap-" + ep, ScreenEntryType.EPISODE, ep, "Tập " + ep, null, assetId, null, 1200L, NOW.minusSeconds(1000));
    }

    private ScreenEntry publishedEntry(UUID id, int ep, UUID assetId) {
        return new ScreenEntry(id, titleId, "tap-" + ep, ScreenEntryType.EPISODE, ep, "Tập " + ep, null,
                assetId, null, 1200L, ScreenPublicationStatus.PUBLISHED, NOW.minusSeconds(900), NOW.minusSeconds(1000), NOW.minusSeconds(900));
    }

    private SourceIntakeItemView intake(UUID entryId, int ep, String status, String mode, String action,
                                        long offset, long size, UUID assetId, UUID jobId, boolean resolved, UUID resolvedBy) {
        int pct = size > 0 ? (int) Math.round(offset * 100.0 / size) : 0;
        return new SourceIntakeItemView(
                UUID.randomUUID(), UUID.randomUUID(), "k-" + UUID.randomUUID(), "admin",
                titleId, entryId, "Tập " + ep, ep, mode, "worker-kali-01", "worker-kali-01-sources",
                "uploads/ep" + ep + ".mp4", "Ep" + ep + ".mp4", size, offset, pct,
                "2160p,1080p", "efficient-h264-v1", false, action, status,
                null, null, null, null, null, assetId, jobId,
                null, null, "INTAKE_FAILED".equals(status), 1, null,
                NOW.minusSeconds(300), NOW.minusSeconds(100), resolved ? NOW.minusSeconds(50) : null, resolved, resolvedBy
        );
    }

    private MediaQueueJobView job(UUID jobId, UUID assetId, String status, String intent, String phase,
                                  Double encodePct, Long eta, String err, boolean retry, boolean cancel, boolean checkpoint) {
        Integer pctInt = encodePct != null ? encodePct.intValue() : null;
        PackagingProgressView prog = phase != null
                ? new PackagingProgressView(phase, pctInt, pctInt,
                null, null, null, null, eta, List.of("2160p"), List.of(), 0, 0, 0, 0, 0, false, NOW.toEpochMilli(), null, null, checkpoint, null)
                : null;
        return new MediaQueueJobView(
                jobId, assetId, UUID.randomUUID(), 1, "Ep.mp4", intent, status,
                List.of("2160p"), "efficient-h264-v1", 1, 3, cancel, retry, checkpoint, prog, err,
                NOW.minusSeconds(400), NOW.minusSeconds(60), NOW.minusSeconds(10), NOW.minusSeconds(200), null,
                "SUCCEEDED".equals(status) ? NOW.minusSeconds(30) : null
        );
    }

    private ScreenEntryVideoReplacement replacement(UUID entryId, UUID liveAsset, UUID candAsset, UUID jobId, ScreenVideoReplacementStatus status) {
        UUID effectiveJobId = jobId != null ? jobId : UUID.randomUUID();
        return ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), entryId, "repl-" + UUID.randomUUID(), "a".repeat(64),
                null, 1L, "owner-1", NOW.plusSeconds(300), 1L,
                liveAsset, 1, candAsset, 1, "uploads/new_ep.mp4", 2048L, NOW.toEpochMilli(), 0,
                null, "b".repeat(64), 1200L, "2160p,1080p",
                UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, effectiveJobId, jobId != null ? NOW.minusSeconds(300) : null,
                status,
                status == ScreenVideoReplacementStatus.FAILED ? "REPLACEMENT_FAILED" : null,
                status == ScreenVideoReplacementStatus.FAILED ? "Replacement failed" : null,
                "admin", null, null,
                NOW.minusSeconds(400), NOW.minusSeconds(30),
                status == ScreenVideoReplacementStatus.READY_FOR_CUTOVER ? NOW.minusSeconds(30) : null,
                null, null,
                status == ScreenVideoReplacementStatus.FAILED ? NOW.minusSeconds(30) : null,
                null, 1L
        );
    }

    private static WorkerHealthView worker(String id, String state, String r2, boolean alert, String notice) {
        return new WorkerHealthView(
                id, "Kali Worker", "MEDIA_WORKER", state, "ms08-next05-06", 1, true, "root",
                "ONLINE_IDLE".equals(state) || "ONLINE_BUSY".equals(state),
                0, 0, "ONLINE_BUSY".equals(state) ? 1 : 0, 1, 0L,
                120_000_000_000L, 500_000_000_000L, 60_000_000_000L, 120_000_000_000L,
                1_000_000_000L, 1, r2, null, NOW, "HEALTHY", "CONFIGURED", true, true,
                NOW.minusSeconds(10), NOW.minusSeconds(3600), alert, notice
        );
    }

    private static WorkerAndQueueSummaryView emptyQueueSummary(String state) {
        return new WorkerAndQueueSummaryView(state, "worker-kali-01", NOW, 1, 0, 0, 0, 0, 0, "HEALTHY", null);
    }
}
