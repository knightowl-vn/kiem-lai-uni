package com.universe.media.application.ports.storage;

/**
 * Narrow lifecycle bridge allowing {@link HlsPackageArtifactStoragePort} implementations
 * to bind asynchronously active or detached physical upload execution to an owning worker
 * attempt's resource-admission drain barrier without exposing storage SDK types to callers
 * (MS-08 HLS-2B3B2).
 */
@FunctionalInterface
public interface HlsPhysicalUploadLifecycleObserver {

    HlsPhysicalUploadLifecycleObserver NO_OP = () -> () -> {};

    /**
     * Marks an upload operation as physically active. The returned handle MUST be closed once all
     * physical upload workers and cleanup associated with this upload have terminated (including
     * after detached timeouts or interruptions). Implementations must be idempotent on {@code close()}.
     */
    PhysicalUploadHandle onUploadStarted();

    interface PhysicalUploadHandle extends AutoCloseable {
        @Override
        void close();
    }
}
