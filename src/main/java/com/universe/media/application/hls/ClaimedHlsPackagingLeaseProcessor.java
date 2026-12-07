package com.universe.media.application.hls;

/**
 * Strategy contract for executing one already-claimed {@link ClaimedVideoPackagingLease}
 * strictly outside any active database transaction under {@link RunOneHlsPackagingJobUseCase}.
 */
@FunctionalInterface
public interface ClaimedHlsPackagingLeaseProcessor {

    HlsPackagingAttemptOutcome process(
            ClaimedVideoPackagingLease lease,
            String workerId,
            HlsPackagingLeaseGuard leaseGuard
    );
}
