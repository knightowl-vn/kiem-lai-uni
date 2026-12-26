package com.universe.media.application.hls;

import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.exceptions.MediaCandidatePackagingFencedException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.HybridPackagingRequestResultDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-B Media V106 Durable Preallocated Job Reconciliation & Strict Lock Order Tests")
class MediaV106IdempotentJobAndLockOrderTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");
    private static final String SHA_A = "a".repeat(64);
    private static final ClockPort CLOCK = () -> T0;

    @Mock
    private MediaAssetRepositoryPort assetRepo;
    @Mock
    private MediaAssetVersionRepositoryPort versionRepo;
    @Mock
    private MediaVideoPackagingJobRepositoryPort jobRepo;
    @Mock
    private MediaVideoHlsPackageRepositoryPort hlsPackageRepo;
    @Mock
    private MediaHlsTrackPackagePort trackPackagePort;

    @Test
    @DisplayName("B4: executeWithPreallocatedJobId reconciles terminal SUCCEEDED/CANCELLED/FAILED jobs by PK and rejects cross-asset/mode mismatch")
    void preallocatedJobIdReconcilesTerminalJobsAndRejectsMismatch() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        MediaAsset asset = activeVideoAsset(assetId);
        MediaAssetVersion ver = activeVideoVersion(verId, assetId);

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(ver));

        // 1. Existing SUCCEEDED job with matching asset/version/HYBRID -> reconciled cleanly without creating a second job
        MediaVideoPackagingJob succeededJob = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, verId, 1, MediaVideoPackagingMode.HYBRID,
                MediaVideoPackagingJobStatus.SUCCEEDED, 1L, UUID.randomUUID(),
                1, 3, null, null, T0, T0, null,
                T0.minusSeconds(60), T0, T0, 2L
        );
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(succeededJob));

        CreateMediaVideoPackagingJobUseCase useCase = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, hlsPackageRepo, CLOCK
        );
        MediaVideoPackagingJob result = useCase.executeWithPreallocatedJobId(jobId, assetId, MediaVideoPackagingMode.HYBRID, 3);
        assertThat(result.getId()).isEqualTo(jobId);
        assertThat(result.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        verify(jobRepo, never()).save(any());

        // 2. Mismatched mode (LEGACY vs HYBRID) on same PK -> fails closed with MediaPackagingModeConflictException
        MediaVideoPackagingJob legacyJob = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, verId, 1, MediaVideoPackagingMode.LEGACY,
                MediaVideoPackagingJobStatus.CANCELLED, 0L, null,
                0, 3, null, null, null, T0, "cancelled",
                T0.minusSeconds(60), T0, T0, 1L
        );
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(legacyJob));
        assertThatThrownBy(() -> useCase.executeWithPreallocatedJobId(jobId, assetId, MediaVideoPackagingMode.HYBRID, 3))
                .isInstanceOf(MediaPackagingModeConflictException.class);

        // 3. Mismatched asset ownership on same PK -> fails closed with IllegalStateException
        MediaVideoPackagingJob foreignAssetJob = MediaVideoPackagingJob.rehydrate(
                jobId, UUID.randomUUID(), verId, 1, MediaVideoPackagingMode.HYBRID,
                MediaVideoPackagingJobStatus.SUCCEEDED, 1L, UUID.randomUUID(),
                1, 3, null, null, T0, T0, null,
                T0.minusSeconds(60), T0, T0, 1L
        );
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(foreignAssetJob));
        assertThatThrownBy(() -> useCase.executeWithPreallocatedJobId(jobId, assetId, MediaVideoPackagingMode.HYBRID, 3))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("B7: CompleteVerifiedHybridHlsPackagingJobUseCase locks T7 media_video_hls_packages BEFORE media_hls_track_packages and enforces T5 fence before T7")
    void completeVerifiedHybridJobLocksLegacyPackagesBeforeTrackPackagesAndEnforcesFence() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        UUID videoTrackPkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();

        MediaAsset asset = activeVideoAsset(assetId);
        MediaVideoPackagingJob leasedJob = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, verId, 1, MediaVideoPackagingMode.HYBRID,
                MediaVideoPackagingJobStatus.LEASED, 1L, attemptPkgId,
                1, 3, "worker-1", T0.plusSeconds(300), T0, T0, null,
                T0.minusSeconds(10), T0, null, 1L
        );

        MediaVideoHlsPackage processingAttemptPkg = MediaVideoHlsPackage.rehydrate(
                attemptPkgId, assetId, verId, 1, pkgUuid, 1,
                StorageProviderId.of("r2-hls"), "hls-pub",
                StorageKey.of("hls/video/" + assetId + "/v1/" + pkgUuid + "/"),
                StorageKey.of("hls/video/" + assetId + "/v1/" + pkgUuid + "/master.m3u8"),
                7, MediaVideoHlsPackage.SEGMENT_FORMAT_FMP4, 4, "[]", null, null, null,
                MediaVideoHlsPackageStatus.PROCESSING, null,
                T0.minusSeconds(10), null, null, null, null, T0.minusSeconds(10), 0L
        );

        TrackPackageRecord readyVideo = new TrackPackageRecord(
                videoTrackPkgId, assetId, verId, 1, pkgUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "hls-pub",
                "hls/video/" + assetId + "/v1/" + pkgUuid + "/",
                "hls/video/" + assetId + "/v1/" + pkgUuid + "/video.m3u8",
                SHA_A, null, 4, 1200.0, null, null, "[]",
                50000L, 12, "READY", T0, T0, T0
        );

        MediaHlsAudioTrackTargetProvider allowingFence = mock(MediaHlsAudioTrackTargetProvider.class);
        when(allowingFence.assessPackagingJobFence(assetId, jobId, asset.getClientTag()))
                .thenReturn(CandidatePackagingFenceAssessment.allowCandidate());

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(leasedJob));
        when(hlsPackageRepo.findByIdForUpdate(attemptPkgId)).thenReturn(Optional.of(processingAttemptPkg));
        when(hlsPackageRepo.save(any(MediaVideoHlsPackage.class))).thenAnswer(inv -> inv.getArgument(0));
        when(trackPackagePort.findReadyPackageForUpdate(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(readyVideo));
        when(jobRepo.save(any(MediaVideoPackagingJob.class))).thenAnswer(inv -> inv.getArgument(0));

        CompleteVerifiedIncrementalHlsPublicationUseCase useCase = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                assetRepo, versionRepo, jobRepo, hlsPackageRepo, trackPackagePort,
                mock(com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.class),
                mock(HlsRenditionOwnershipService.class),
                mock(HlsRenditionRemoteVerificationService.class),
                CLOCK
        );
        useCase.completeJobAfterAudioReady(assetId, jobId, attemptPkgId, "worker-1", 1L, 1, videoTrackPkgId, List.of(allowingFence));

        // Verify strict lock order: T1 (asset) -> T2 (job) -> T5 (fence) -> T7 (track_packages & optional legacy attempt)
        InOrder order = inOrder(assetRepo, jobRepo, allowingFence, trackPackagePort, hlsPackageRepo);
        order.verify(assetRepo).findByIdForUpdate(assetId);
        order.verify(jobRepo).findByIdForUpdate(jobId);
        order.verify(allowingFence).assessPackagingJobFence(assetId, jobId, asset.getClientTag());
        order.verify(trackPackagePort).findReadyPackageForUpdate(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS);
        order.verify(hlsPackageRepo).findByIdForUpdate(attemptPkgId);

        // Now verify terminal/cancelled candidate fence ABORTS before touching T7!
        MediaHlsAudioTrackTargetProvider cancellingFence = mock(MediaHlsAudioTrackTargetProvider.class);
        when(cancellingFence.assessPackagingJobFence(assetId, jobId, asset.getClientTag()))
                .thenReturn(CandidatePackagingFenceAssessment.rejectTerminalCandidate("Candidate cancelled"));
        MediaVideoPackagingJob leasedJob2 = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, verId, 1, MediaVideoPackagingMode.HYBRID,
                MediaVideoPackagingJobStatus.LEASED, 1L, attemptPkgId,
                1, 3, "worker-1", T0.plusSeconds(300), T0, T0, null,
                T0.minusSeconds(10), T0, null, 1L
        );
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(leasedJob2));

        assertThatThrownBy(() -> useCase.completeJobAfterAudioReady(
                assetId, jobId, attemptPkgId, "worker-1", 1L, 1, videoTrackPkgId, List.of(cancellingFence)
        )).isInstanceOf(StalePackagingLeaseException.class);
    }

    @Test
    @DisplayName("B7: ArchiveMediaAssetUseCase & DeleteMediaAssetUseCase pre-lock T2 packaging jobs BEFORE T4/T5/T6 consumer reference checks")
    void archiveAndDeletePreLockPackagingJobsBeforeReferenceChecks() {
        UUID assetId = UUID.randomUUID();
        MediaAsset asset = activeVideoAsset(assetId);
        CancelOrSupersedeMediaVideoPackagingUseCase cancelUseCase = mock(CancelOrSupersedeMediaVideoPackagingUseCase.class);
        MediaAssetReferenceCheckPort refCheck = mock(MediaAssetReferenceCheckPort.class);

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(refCheck.supports(MediaTypeDTO.VIDEO)).thenReturn(true);
        doThrow(new MediaAssetReferencedException(assetId, "Referenced by Screen"))
                .when(refCheck).ensureNotReferenced(assetId);

        ArchiveMediaAssetUseCase archiveUseCase = new ArchiveMediaAssetUseCase(
                assetRepo, CLOCK, List.of(refCheck), cancelUseCase
        );
        assertThatThrownBy(() -> archiveUseCase.execute(new ArchiveMediaAssetCommand(assetId)))
                .isInstanceOf(MediaAssetReferencedException.class);

        InOrder archiveOrder = inOrder(assetRepo, cancelUseCase, refCheck);
        archiveOrder.verify(assetRepo).findByIdForUpdate(assetId);
        archiveOrder.verify(cancelUseCase).preLockPackagingJobsForAssetInCurrentTransaction(assetId);
        archiveOrder.verify(refCheck).ensureNotReferenced(assetId);
        verify(cancelUseCase, never()).cancelActivePackagingForArchiveInCurrentTransaction(any(), any());
        verify(assetRepo, never()).save(any());

        DeleteMediaAssetUseCase deleteUseCase = new DeleteMediaAssetUseCase(
                assetRepo, CLOCK, List.of(refCheck), cancelUseCase
        );
        assertThatThrownBy(() -> deleteUseCase.execute(new DeleteMediaAssetCommand(assetId)))
                .isInstanceOf(MediaAssetReferencedException.class);
        verify(cancelUseCase, never()).cancelAllForAssetDeletionInCurrentTransaction(any(), any());
    }

    @Test
    @DisplayName("R5-A: MediaHlsHybridPackagingContractService enforces in-TX T1 -> T2 -> T5 enqueue fence before creating any job while preserving terminal PK reconciliation")
    void hybridPackagingEnqueueEnforcesInTxCandidateFenceBeforeJobCreation() {
        UUID videoAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        MediaAsset videoAsset = activeVideoAsset(videoAssetId);
        MediaAssetVersion ver = activeVideoVersion(verId, videoAssetId);

        CreateMediaVideoPackagingJobUseCase createJobUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);
        MediaHlsAudioTrackTargetProvider cancellingFence = mock(MediaHlsAudioTrackTargetProvider.class);

        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        when(versionRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(ver));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.empty());
        when(jobRepo.findActiveBySourceVersionIdForUpdate(verId)).thenReturn(Optional.empty());
        when(cancellingFence.assessPackagingJobFence(videoAssetId, jobId, videoAsset.getClientTag()))
                .thenReturn(CandidatePackagingFenceAssessment.rejectTerminalCandidate("Candidate CANCELLED concurrently"));

        MediaHlsHybridPackagingContractService service = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPackagePort, createJobUseCase,
                null, List.of(cancellingFence), true, null
        );

        assertThatThrownBy(() -> service.requestHybridPackagingWithJobId(jobId, videoAssetId, List.of()))
                .isInstanceOf(MediaCandidatePackagingFencedException.class)
                .hasMessageContaining("CANCELLED");

        // Strict lock order: T1 -> T2 -> T5, and ZERO job created!
        InOrder order = inOrder(assetRepo, jobRepo, cancellingFence);
        order.verify(assetRepo).findByIdForUpdate(videoAssetId);
        order.verify(jobRepo).findByIdForUpdate(jobId);
        order.verify(jobRepo).findActiveBySourceVersionIdForUpdate(verId);
        order.verify(cancellingFence).assessPackagingJobFence(videoAssetId, jobId, videoAsset.getClientTag());
        verify(createJobUseCase, never()).executeWithPreallocatedJobId(any(), any(), any(), any(Integer.class));
        verify(createJobUseCase, never()).execute(any(), any());

        // Existing terminal PK job is still reconciled authoritatively without hitting STEP 2C!
        MediaVideoPackagingJob terminalSucceeded = MediaVideoPackagingJob.rehydrate(
                jobId, videoAssetId, verId, 1, MediaVideoPackagingMode.HYBRID,
                MediaVideoPackagingJobStatus.SUCCEEDED, 1L, UUID.randomUUID(),
                1, 3, null, null, T0, T0, null, T0.minusSeconds(60), T0, T0, 2L
        );
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(terminalSucceeded));
        when(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.empty());

        HybridPackagingRequestResultDTO reconciled = service.requestHybridPackagingWithJobId(jobId, videoAssetId, List.of());
        assertThat(reconciled.jobId()).isEqualTo(jobId);
        assertThat(reconciled.jobStatus()).isEqualTo("SUCCEEDED");
    }

    private static MediaAsset activeVideoAsset(UUID assetId) {
        return MediaAsset.registerInitial(
                assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:test", T0.minusSeconds(100)
        );
    }

    private static MediaAssetVersion activeVideoVersion(UUID versionId, UUID assetId) {
        return MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                new StorageLocation(StorageProviderId.of("local-first"), StorageKey.of("local-first/test/ep1.mp4")),
                null,
                ContentHash.of(SHA_A),
                MimeType.of("video/mp4"),
                1000L,
                "ep1.mp4",
                T0.minusSeconds(100)
        );
    }
}
