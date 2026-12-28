package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.AddMissingRenditionsRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRequestOutcome;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HOTFIX01: MediaHlsOperationsQueueContractService Safe Retry & Source Fencing Tests")
class MediaHlsOperationsQueueSafeRetryTest {

    private static final Instant T0 = Instant.parse("2026-12-27T10:00:00Z");

    @Test
    @DisplayName("Retrying an obsolete INCREMENTAL_ADD_RENDITIONS job when all requested tiers are already available returns ALREADY_SATISFIED and NEVER calls delivery recovery")
    void obsoleteIncrementalRetryReturnsAlreadySatisfiedWithoutDeliveryRecovery() {
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID sourceVerId = UUID.randomUUID();
        UUID activePkgId = UUID.randomUUID();

        MediaVideoPackagingJob failedIncremental = buildFailedJob(
                jobId, assetId, sourceVerId, 1, "1080p", HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS
        );

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsIncrementalRenditionContract incContract = mock(MediaHlsIncrementalRenditionContract.class);
        ClockPort clock = () -> T0;

        when(jobRepo.findById(jobId)).thenReturn(Optional.of(failedIncremental));
        when(incContract.getIncrementalRenditionStatus(assetId, false)).thenReturn(
                buildStatus(assetId, sourceVerId, 1, activePkgId, 3L,
                        HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name(),
                        List.of("2160p", "1080p"))
        );

        MediaHlsOperationsQueueContractService service = new MediaHlsOperationsQueueContractService(
                jobRepo, verRepo, incContract, clock, (HlsPackagingWorkerScheduler) null, null
        );

        IncrementalJobRequestResultDTO result = service.retryFailedJobById(jobId, "retry-noop-1");

        assertThat(result.outcome()).isEqualTo(IncrementalRequestOutcome.ALREADY_SATISFIED);
        assertThat(result.jobId()).isNull();
        assertThat(result.encodeOnlyTiers()).isEmpty();
        assertThat(result.reuseTiers()).containsExactly("1080p");
        verify(incContract, never()).requestExplicitDeliveryRecovery(any());
        verify(incContract, never()).requestAddMissingRenditions(any());
        verify(incContract, never()).requestInitialImmutablePublication(any());
    }

    @Test
    @DisplayName("Retrying a failed job from an older source version fails closed and NEVER repackages the newer healthy source")
    void staleSourceVersionRetryFailsClosed() {
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID oldSourceVerId = UUID.randomUUID();
        UUID newerSourceVerId = UUID.randomUUID();
        UUID activePkgId = UUID.randomUUID();

        MediaVideoPackagingJob staleFailedJob = buildFailedJob(
                jobId, assetId, oldSourceVerId, 1, "2160p", HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY
        );

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsIncrementalRenditionContract incContract = mock(MediaHlsIncrementalRenditionContract.class);
        ClockPort clock = () -> T0;

        when(jobRepo.findById(jobId)).thenReturn(Optional.of(staleFailedJob));
        when(incContract.getIncrementalRenditionStatus(assetId, false)).thenReturn(
                buildStatus(assetId, newerSourceVerId, 2, activePkgId, 5L,
                        HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name(),
                        List.of("2160p"))
        );

        MediaHlsOperationsQueueContractService service = new MediaHlsOperationsQueueContractService(
                jobRepo, verRepo, incContract, clock, (HlsPackagingWorkerScheduler) null, null
        );

        assertThatThrownBy(() -> service.retryFailedJobById(jobId, "retry-stale-1"))
                .isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("v1");

        verify(incContract, never()).requestExplicitDeliveryRecovery(any());
        verify(incContract, never()).requestAddMissingRenditions(any());
        verify(incContract, never()).requestInitialImmutablePublication(any());
    }

    @Test
    @DisplayName("Retrying a failed INITIAL_OR_FULL job requesting 4K+1080p when 4K is already active adds only 1080p without triggering destructive rebuild")
    void initialFullRetryWithHealthy4kAddsOnlyMissing1080p() {
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID sourceVerId = UUID.randomUUID();
        UUID activePkgId = UUID.randomUUID();

        MediaVideoPackagingJob failedInitial = buildFailedJob(
                jobId, assetId, sourceVerId, 1, "2160p,1080p", HlsPackagingJobIntent.INITIAL_OR_FULL
        );

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsIncrementalRenditionContract incContract = mock(MediaHlsIncrementalRenditionContract.class);
        ClockPort clock = () -> T0;

        when(jobRepo.findById(jobId)).thenReturn(Optional.of(failedInitial));
        when(incContract.getIncrementalRenditionStatus(assetId, false)).thenReturn(
                buildStatus(assetId, sourceVerId, 1, activePkgId, 2L,
                        HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name(),
                        List.of("2160p"))
        );
        when(incContract.requestAddMissingRenditions(any())).thenReturn(
                new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.ENQUEUED, UUID.randomUUID(),
                        HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "PENDING",
                        assetId, 1, List.of("2160p", "1080p"), List.of("1080p"), List.of("2160p"), "ok"
                )
        );

        MediaHlsOperationsQueueContractService service = new MediaHlsOperationsQueueContractService(
                jobRepo, verRepo, incContract, clock, (HlsPackagingWorkerScheduler) null, null
        );

        IncrementalJobRequestResultDTO res = service.retryFailedJobById(jobId, "retry-add-1080p");
        assertThat(res.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

        ArgumentCaptor<AddMissingRenditionsRequest> captor = ArgumentCaptor.forClass(AddMissingRenditionsRequest.class);
        verify(incContract).requestAddMissingRenditions(captor.capture());
        assertThat(captor.getValue().requestedAdditions()).containsExactly("1080p");
        verify(incContract, never()).requestExplicitDeliveryRecovery(any());
    }

    @Test
    @DisplayName("Retrying an EXPLICIT_DELIVERY_RECOVERY job on the exact current source version routes to explicit delivery recovery with the job's sourceVersionId")
    void explicitRecoveryRetryOnMatchingSourceVersionSucceeds() {
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID sourceVerId = UUID.randomUUID();
        UUID activePkgId = UUID.randomUUID();

        MediaVideoPackagingJob failedRecovery = buildFailedJob(
                jobId, assetId, sourceVerId, 1, "2160p", HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY
        );

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaHlsIncrementalRenditionContract incContract = mock(MediaHlsIncrementalRenditionContract.class);
        ClockPort clock = () -> T0;

        when(jobRepo.findById(jobId)).thenReturn(Optional.of(failedRecovery));
        when(incContract.getIncrementalRenditionStatus(assetId, false)).thenReturn(
                buildStatus(assetId, sourceVerId, 1, activePkgId, 2L,
                        HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name(),
                        List.of("2160p"))
        );
        when(incContract.requestExplicitDeliveryRecovery(any())).thenReturn(
                new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.ENQUEUED, UUID.randomUUID(),
                        HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY.name(), "PENDING",
                        assetId, 1, List.of("2160p"), List.of("2160p"), List.of(), "ok"
                )
        );

        MediaHlsOperationsQueueContractService service = new MediaHlsOperationsQueueContractService(
                jobRepo, verRepo, incContract, clock, (HlsPackagingWorkerScheduler) null, null
        );

        IncrementalJobRequestResultDTO res = service.retryFailedJobById(jobId, "retry-rec-1");
        assertThat(res.outcome()).isEqualTo(IncrementalRequestOutcome.ENQUEUED);

        ArgumentCaptor<ExplicitDeliveryRecoveryRequest> captor = ArgumentCaptor.forClass(ExplicitDeliveryRecoveryRequest.class);
        verify(incContract).requestExplicitDeliveryRecovery(captor.capture());
        assertThat(captor.getValue().expectedSourceVersionId()).isEqualTo(sourceVerId);
    }

    private static MediaVideoPackagingJob buildFailedJob(
            UUID jobId,
            UUID assetId,
            UUID sourceVerId,
            int sourceVerNum,
            String requestedRenditions,
            HlsPackagingJobIntent intent
    ) {
        return MediaVideoPackagingJob.rehydrate(
                jobId, assetId, sourceVerId, sourceVerNum,
                MediaVideoPackagingMode.HYBRID, requestedRenditions,
                HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow",
                intent, null, null, null, "idemp-" + jobId,
                MediaVideoPackagingJobStatus.FAILED,
                1L, null, 1, 1, null, null, null,
                HlsPackagingProgressPhase.FAILED, null, null,
                T0, "R2 HTTP 403", T0, T0.plusSeconds(10), T0.plusSeconds(10), null
        );
    }

    private static IncrementalRenditionStatusDTO buildStatus(
            UUID assetId,
            UUID sourceVerId,
            int sourceVerNum,
            UUID activePkgId,
            Long activePkgVersion,
            String layout,
            List<String> currentTiers
    ) {
        return new IncrementalRenditionStatusDTO(
                assetId, sourceVerId, sourceVerNum, true, "a".repeat(64), true,
                activePkgId, activePkgVersion, layout,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(), 6, "slow",
                currentTiers, List.of(), List.of(), null,
                Map.of(), "est", null, null, List.of(), null
        );
    }
}
