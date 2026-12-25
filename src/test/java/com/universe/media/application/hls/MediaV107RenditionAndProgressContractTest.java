package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsPackagingProgressSnapshot.TierProgress;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionTier;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS08 CP06-A — Media V107 Durable Rendition Selection & Fenced Progress Contract")
class MediaV107RenditionAndProgressContractTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");

    @Test
    void canonicalRenditionsSupportExactSevenCombinationsAndRejectInvalidInputs() {
        assertThat(HlsRequestedRenditions.fromRequestOrNull(null)).isNull();
        assertThat(HlsRequestedRenditions.fromCanonicalCsvOrNull(null)).isNull();

        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("2160p"))).isEqualTo("2160p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("1080p"))).isEqualTo("1080p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("720p"))).isEqualTo("720p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("1080p", "2160p"))).isEqualTo("2160p,1080p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("720p", "2160p", "720p"))).isEqualTo("2160p,720p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("720p", "1080p"))).isEqualTo("1080p,720p");
        assertThat(HlsRequestedRenditions.normalizeCanonicalCsvOrNull(List.of("720p", "2160p", "1080p")))
                .isEqualTo("2160p,1080p,720p");

        assertThat(HlsRequestedRenditions.CANONICAL_CSV_VALUES).hasSize(7);
        assertThat(HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p,720p")
                .matchesActualRenditionIds(List.of("720p", "2160p"))).isTrue();
        assertThat(HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p,720p")
                .matchesActualRenditionIds(List.of("2160p", "1080p", "720p"))).isFalse();

        assertThatThrownBy(() -> HlsRequestedRenditions.fromRequestOrNull(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromRequestOrNull(List.of("480p")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromRequestOrNull(List.of("1080P")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromRequestOrNull(List.of("   ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromCanonicalCsvOrNull("720p,1080p"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromCanonicalCsvOrNull("1080p,1080p"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromCanonicalCsvOrNull("1080P"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsRequestedRenditions.fromCanonicalCsvOrNull(""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void progressSnapshotRoundTripsBoundedJsonWithin1500CharsAndPreservesNulls() {
        HlsPackagingProgressSnapshot full = new HlsPackagingProgressSnapshot(
                HlsPackagingProgressSnapshot.CURRENT_SCHEMA_VERSION,
                HlsPackagingProgressPhase.ENCODING_VIDEO,
                64,
                72,
                1135.42,
                1577.15,
                1.48,
                35.52,
                298L,
                List.of("2160p", "1080p", "720p"),
                List.of(
                        new TierProgress("2160p", 189, 185, "ENCODING"),
                        new TierProgress("1080p", 189, 188, "ENCODING"),
                        new TierProgress("720p", 189, 189, "ENCODING")
                ),
                565,
                2_450_123_456L,
                4,
                24_500_000L,
                2,
                true,
                T0.toEpochMilli()
        );

        String json = full.toBoundedJson();
        assertThat(json.length()).isLessThan(500);
        assertThat(json.length()).isLessThanOrEqualTo(HlsPackagingProgressSnapshot.MAX_JSON_LENGTH);

        HlsPackagingProgressSnapshot parsed = HlsPackagingProgressSnapshot.fromJsonOrNull(json);
        assertThat(parsed).isEqualTo(full);

        // Null percent & ETA preserved truthfully (never fabricated as 0)
        HlsPackagingProgressSnapshot warmup = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.PROBING_SOURCE,
                null,
                List.of("1080p"),
                T0.toEpochMilli()
        );
        String warmupJson = warmup.toBoundedJson();
        assertThat(warmupJson).doesNotContain("\"pct\":");
        assertThat(warmupJson).doesNotContain("\"etaSec\":");
        HlsPackagingProgressSnapshot parsedWarmup = HlsPackagingProgressSnapshot.fromJsonOrNull(warmupJson);
        assertThat(parsedWarmup.overallPercent()).isNull();
        assertThat(parsedWarmup.etaSeconds()).isNull();
        assertThat(parsedWarmup.phase()).isEqualTo(HlsPackagingProgressPhase.PROBING_SOURCE);
    }

    @Test
    void jobLifecyclePersistsRequestedRenditionsAndResetsProgressOnClaimAndRetry() {
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID pkg1 = UUID.randomUUID();
        UUID pkg2 = UUID.randomUUID();

        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, assetId, versionId, 1, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3, T0
        );
        assertThat(job.getRequestedRenditions()).isEqualTo("2160p,1080p");
        assertThat(job.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.QUEUED);
        assertThat(job.getProgressPercent()).isNull();

        long gen1 = job.claimOrReclaimLease("worker-1", pkg1, Duration.ofMinutes(5), T0.plusSeconds(1));
        assertThat(gen1).isEqualTo(1L);
        assertThat(job.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.PROBING_SOURCE);
        assertThat(job.getProgressPercent()).isNull();
        assertThat(job.getProgressJson()).isNull();

        job.recordAttemptFailure("worker-1", gen1, "transient network", Duration.ofSeconds(10), T0.plusSeconds(30));
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(job.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.QUEUED);
        assertThat(job.getProgressPercent()).isNull();

        long gen2 = job.claimOrReclaimLease("worker-2", pkg2, Duration.ofMinutes(5), T0.plusSeconds(60));
        job.markSucceeded("worker-2", gen2, pkg2, T0.plusSeconds(120));
        assertThat(job.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        assertThat(job.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.COMPLETED);
        assertThat(job.getProgressPercent()).isEqualTo(100);
        assertThat(job.getRequestedRenditions()).isEqualTo("2160p,1080p");
    }

    @Test
    void heartbeatWithProgressEnforcesFencingAndPropagatesSnapshot() {
        MediaVideoPackagingJobRepositoryPort repo = mock(MediaVideoPackagingJobRepositoryPort.class);
        ClockPort clock = () -> T0;
        HeartbeatMediaVideoPackagingJobUseCase useCase = new HeartbeatMediaVideoPackagingJobUseCase(repo, clock);

        UUID jobId = UUID.randomUUID();
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.ENCODING_VIDEO, 42, List.of("1080p", "720p"), T0.toEpochMilli()
        );

        when(repo.updateHeartbeatAndProgressIfLeaseMatches(
                eq(jobId),
                eq(MediaVideoPackagingMode.HYBRID),
                eq("worker-a"),
                eq(2L),
                eq(T0),
                eq(T0),
                eq(T0.plusSeconds(120)),
                eq(HlsPackagingProgressPhase.ENCODING_VIDEO),
                eq(42),
                eq(snap.toBoundedJson()),
                eq(T0)
        )).thenReturn(1);

        boolean ok = useCase.executeWithProgress(
                jobId, MediaVideoPackagingMode.HYBRID, "worker-a", 2L, Duration.ofSeconds(120), snap
        );
        assertThat(ok).isTrue();

        // Stale generation returns 0 updated rows -> false
        boolean stale = useCase.executeWithProgress(
                jobId, MediaVideoPackagingMode.HYBRID, "worker-a", 1L, Duration.ofSeconds(120), snap
        );
        assertThat(stale).isFalse();
    }

    @Test
    void hybridContractRejectsInvalidRenditionsBeforeDbAndChecksReadyRenditionMatch() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createJobUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);

        MediaHlsHybridPackagingContractService service = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPkgPort, createJobUseCase, true
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();

        // Invalid rendition fails closed BEFORE touching any repository
        assertThatThrownBy(() -> service.requestHybridPackaging(videoAssetId, List.of(), List.of("480p")))
                .isInstanceOf(InvalidHlsRenditionSelectionException.class)
                .hasMessageContaining("480p");
        assertThatThrownBy(() -> service.requestHybridPackaging(videoAssetId, List.of(), List.of()))
                .isInstanceOf(InvalidHlsRenditionSelectionException.class);
        verifyNoInteractions(assetRepo, versionRepo, jobRepo, trackPkgPort, createJobUseCase);

        // Existing READY package has ONLY [1080p, 720p], caller explicitly requests [2160p, 1080p, 720p]:
        // must NOT return ALREADY_READY; must enqueue new job with canonical "2160p,1080p,720p".
        MediaAsset videoAsset = MediaAsset.registerInitial(
                videoAssetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen-entry-1", T0
        );
        MediaAssetVersion version = MediaAssetVersion.create(
                versionId,
                videoAssetId,
                1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/test.mp4")),
                null,
                ContentHash.of("a".repeat(64)),
                ContentHashStatus.SERVER_COMPUTED,
                MimeType.of("video/mp4"),
                1_000_000L,
                "test.mp4",
                T0
        );
        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        when(versionRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(version));
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.empty());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(versionId, MediaVideoPackagingMode.HYBRID))
                .thenReturn(Optional.empty());

        TrackPackageRecord ready1080And720 = new TrackPackageRecord(
                UUID.randomUUID(),
                videoAssetId,
                versionId,
                1,
                UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS,
                "r2_hls_public",
                "kiemlai-hls-public",
                "objects/hls/video/" + videoAssetId + "/v1/pkg/",
                "objects/hls/video/" + videoAssetId + "/v1/pkg/master.m3u8",
                "b".repeat(64),
                null,
                6,
                120.0,
                null,
                null,
                "[{\"tier\":\"1080p\"},{\"tier\":\"720p\"}]",
                null,
                100_000L,
                10,
                "READY",
                T0,
                T0,
                T0
        );
        when(trackPkgPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(ready1080And720));

        MediaVideoPackagingJob createdJob = MediaVideoPackagingJob.createPending(
                UUID.randomUUID(), videoAssetId, versionId, 1, MediaVideoPackagingMode.HYBRID, "2160p,1080p,720p", 3, T0
        );
        when(createJobUseCase.execute(
                videoAssetId,
                MediaVideoPackagingMode.HYBRID,
                "2160p,1080p,720p",
                HlsEncodingProfile.COMPAT_H264_V1,
                3
        )).thenReturn(createdJob);

        MediaHlsHybridPackagingContract.HybridPackagingRequestResultDTO res = service.requestHybridPackaging(
                videoAssetId, List.of(), List.of("720p", "2160p", "1080p")
        );
        assertThat(res.outcome()).isEqualTo(MediaHlsHybridPackagingContract.PackagingRequestOutcome.ENQUEUED);
        assertThat(res.status().latestJobRequestedRenditions()).containsExactly("2160p", "1080p", "720p");
        assertThat(res.status().readyVideoRenditions()).containsExactly("1080p", "720p");
        verify(createJobUseCase).execute(
                videoAssetId,
                MediaVideoPackagingMode.HYBRID,
                "2160p,1080p,720p",
                HlsEncodingProfile.COMPAT_H264_V1,
                3
        );

        // Active job with conflicting requestedRenditions must fail closed with MediaPackagingModeConflictException
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.of(createdJob));
        assertThatThrownBy(() -> service.requestHybridPackaging(videoAssetId, List.of(), List.of("1080p")))
                .isInstanceOf(MediaPackagingModeConflictException.class);
        verify(createJobUseCase, never()).execute(eq(videoAssetId), any(), eq("1080p"), any(), anyInt());
    }

    @Test
    void terminalJobProgressPreservesNullEncodePercentOnCancelledAndFailedAndReports100OnSucceeded() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createJobUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);

        MediaHlsHybridPackagingContractService service = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPkgPort, createJobUseCase, true
        );

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID cancelledJobId = UUID.randomUUID();
        UUID failedNoSnapshotJobId = UUID.randomUUID();
        UUID failedWarmupSnapshotJobId = UUID.randomUUID();
        UUID succeededJobId = UUID.randomUUID();

        MediaVideoPackagingJob cancelledJob = rehydrateTerminalJob(
                cancelledJobId, assetId, versionId,
                MediaVideoPackagingJobStatus.CANCELLED,
                HlsPackagingProgressPhase.CANCELLED,
                null,
                null,
                "cancelled before encode"
        );
        MediaVideoPackagingJob failedNoSnapshotJob = rehydrateTerminalJob(
                failedNoSnapshotJobId, assetId, versionId,
                MediaVideoPackagingJobStatus.FAILED,
                HlsPackagingProgressPhase.FAILED,
                null,
                null,
                "ffprobe failed before encode"
        );
        String warmupProgressJson = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.PROBING_SOURCE,
                null,
                List.of("1080p"),
                T0.toEpochMilli()
        ).toBoundedJson();
        MediaVideoPackagingJob failedWarmupSnapshotJob = rehydrateTerminalJob(
                failedWarmupSnapshotJobId, assetId, versionId,
                MediaVideoPackagingJobStatus.FAILED,
                HlsPackagingProgressPhase.FAILED,
                null,
                warmupProgressJson,
                "failed during source probe"
        );
        MediaVideoPackagingJob succeededJob = rehydrateTerminalJob(
                succeededJobId, assetId, versionId,
                MediaVideoPackagingJobStatus.SUCCEEDED,
                HlsPackagingProgressPhase.COMPLETED,
                100,
                null,
                null
        );

        when(jobRepo.findById(cancelledJobId)).thenReturn(Optional.of(cancelledJob));
        when(jobRepo.findById(failedNoSnapshotJobId)).thenReturn(Optional.of(failedNoSnapshotJob));
        when(jobRepo.findById(failedWarmupSnapshotJobId)).thenReturn(Optional.of(failedWarmupSnapshotJob));
        when(jobRepo.findById(succeededJobId)).thenReturn(Optional.of(succeededJob));

        MediaHlsHybridPackagingContract.PackagingProgressDTO cancelledProgress =
                service.findPackagingJobById(cancelledJobId).orElseThrow().progress();
        assertThat(cancelledProgress.phase()).isEqualTo("CANCELLED");
        assertThat(cancelledProgress.overallPercent()).isNull();
        assertThat(cancelledProgress.encodePercent()).isNull();

        MediaHlsHybridPackagingContract.PackagingProgressDTO failedNoSnapProgress =
                service.findPackagingJobById(failedNoSnapshotJobId).orElseThrow().progress();
        assertThat(failedNoSnapProgress.phase()).isEqualTo("FAILED");
        assertThat(failedNoSnapProgress.overallPercent()).isNull();
        assertThat(failedNoSnapProgress.encodePercent()).isNull();

        MediaHlsHybridPackagingContract.PackagingProgressDTO failedWarmupProgress =
                service.findPackagingJobById(failedWarmupSnapshotJobId).orElseThrow().progress();
        assertThat(failedWarmupProgress.phase()).isEqualTo("FAILED");
        assertThat(failedWarmupProgress.overallPercent()).isNull();
        assertThat(failedWarmupProgress.encodePercent()).isNull();

        MediaHlsHybridPackagingContract.PackagingProgressDTO succeededProgress =
                service.findPackagingJobById(succeededJobId).orElseThrow().progress();
        assertThat(succeededProgress.phase()).isEqualTo("COMPLETED");
        assertThat(succeededProgress.overallPercent()).isEqualTo(100);
        assertThat(succeededProgress.encodePercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("OPT05B: HlsPackagingProgressTracker emits truthful batch upload, verify, and finalizing snapshots without fabricating overallPercent")
    void opt05bProgressTrackerEmitsBatchUploadAndPhaseTelemetry() {
        java.util.List<HlsPackagingProgressSnapshot> emitted = new java.util.ArrayList<>();
        com.universe.media.infrastructure.hls.HlsPackagingProgressTracker tracker =
                new com.universe.media.infrastructure.hls.HlsPackagingProgressTracker(
                        List.of("2160p"),
                        emitted::add,
                        () -> T0.toEpochMilli()
                );

        tracker.beginVideoEncode(1200.0, List.of("2160p"));
        tracker.recordBatchUploadProgress(12, 120_000_000L, 8, 80_000_000L, "2160p", 12, 20);
        HlsPackagingProgressSnapshot uploadSnap = emitted.get(emitted.size() - 1);
        assertThat(uploadSnap.phase()).isEqualTo(HlsPackagingProgressPhase.UPLOADING_VIDEO);
        assertThat(uploadSnap.overallPercent()).isNull();
        assertThat(uploadSnap.uploadedFiles()).isEqualTo(12);
        assertThat(uploadSnap.uploadedBytes()).isEqualTo(120_000_000L);
        assertThat(uploadSnap.spoolPendingFiles()).isEqualTo(8);
        assertThat(uploadSnap.spoolPendingBytes()).isEqualTo(80_000_000L);
        assertThat(uploadSnap.toBoundedJson().length()).isLessThanOrEqualTo(HlsPackagingProgressSnapshot.MAX_JSON_LENGTH);

        tracker.markVerifyingVideo(true);
        assertThat(emitted.get(emitted.size() - 1).phase()).isEqualTo(HlsPackagingProgressPhase.VERIFYING_VIDEO);
        assertThat(emitted.get(emitted.size() - 1).overallPercent()).isNull();

        tracker.markFinalizing();
        assertThat(emitted.get(emitted.size() - 1).phase()).isEqualTo(HlsPackagingProgressPhase.FINALIZING);
        assertThat(emitted.get(emitted.size() - 1).overallPercent()).isNull();
    }

    private static MediaVideoPackagingJob rehydrateTerminalJob(
            UUID jobId,
            UUID assetId,
            UUID versionId,
            MediaVideoPackagingJobStatus status,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            String lastError
    ) {
        return MediaVideoPackagingJob.rehydrate(
                jobId,
                assetId,
                versionId,
                1,
                MediaVideoPackagingMode.HYBRID,
                "1080p",
                status,
                1L,
                null,
                1,
                3,
                null,
                null,
                null,
                progressPhase,
                progressPercent,
                progressJson,
                T0,
                lastError,
                T0,
                T0.plusSeconds(10),
                T0.plusSeconds(10),
                1L
        );
    }
}
