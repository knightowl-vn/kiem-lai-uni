package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.domain.HlsPackagingProgressSnapshot;

import java.util.Optional;

/**
 * Liveness and cooperative cancellation boundary queried between major pipeline stages
 * while executing a claimed HLS packaging lease (MS-08 HLS-2B3B1 / HLS-2B3B2).
 */
public interface HlsPackagingLeaseGuard {

    /**
     * Exact-once token representing active or detached physical work bound to this attempt.
     */
    interface PhysicalWorkToken extends AutoCloseable {
        @Override
        void close();
    }

    boolean isCancelled();

    boolean isLeaseConsideredLive();

    /**
     * Indicates whether purely local computation (e.g. FFmpeg encoding into local scratch)
     * may continue. Defaults to {@link #isLeaseConsideredLive()}, while supervised guards
     * configured with a bounded offline computation grace may return {@code true} strictly
     * for local compute during temporary DB connectivity interruptions without extending
     * authoritative lease expiry or permitting remote uploads/publication.
     */
    default boolean isLocalComputationAllowed() {
        return isLeaseConsideredLive();
    }

    Optional<String> cancellationReason();

    default void ensureActive() {
        if (isCancelled()) {
            throw new StalePackagingLeaseException(
                    "Packaging attempt cancelled: " + cancellationReason().orElse("lease cancelled")
            );
        }
        if (!isLeaseConsideredLive()) {
            throw new StalePackagingLeaseException(
                    "Packaging lease is no longer considered live: " + cancellationReason().orElse("lease expired or lost")
            );
        }
    }

    /**
     * Registers a child physical-work activity (e.g., an active upload scope or detached upload
     * coordinator) whose completion is required before worker admission capacity may be released.
     */
    default PhysicalWorkToken acquirePhysicalWorkToken(String activityLabel) {
        return () -> {};
    }

    /**
     * Returns an upload lifecycle observer binding physical/detached storage uploads to this attempt.
     */
    default HlsPhysicalUploadLifecycleObserver uploadLifecycleObserver() {
        return () -> acquirePhysicalWorkToken("storage-upload")::close;
    }

    /**
     * Publishes the latest in-memory progress snapshot for this attempt so the heartbeat
     * supervisor can piggyback it onto the next fenced heartbeat UPDATE (CP06-E1).
     */
    default void updateProgress(HlsPackagingProgressSnapshot snapshot) {
        // Default no-op for minimal guards
    }

    /**
     * Returns the latest in-memory progress snapshot reported by the active attempt, if any.
     */
    default Optional<HlsPackagingProgressSnapshot> latestProgress() {
        return Optional.empty();
    }
}
