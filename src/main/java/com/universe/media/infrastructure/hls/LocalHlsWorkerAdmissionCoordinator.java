package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsWorkerAdmissionPort;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded in-process concurrency and conservative disk-budget admission coordinator
 * checked before claiming an HLS packaging job from MySQL (MS-08 HLS-2B3B2).
 *
 * <p>Uses overflow-safe arithmetic and same-volume {@link FileStore} checks; fails closed
 * whenever disk usability cannot be safely established.
 */
public class LocalHlsWorkerAdmissionCoordinator implements HlsWorkerAdmissionPort {

    /**
     * Volume snapshot returned by {@link DiskVolumeInspector}.
     */
    public record DiskVolumeSnapshot(Object volumeIdentity, long usableBytes) {
    }

    @FunctionalInterface
    public interface DiskVolumeInspector {
        DiskVolumeSnapshot inspect(Path directory) throws IOException;
    }

    private final int maxConcurrentJobs;
    private final Semaphore semaphore;
    private final Path tempRootDir;
    private final Path scratchRootDir;
    private final long minTempFreeBytes;
    private final long minScratchFreeBytes;
    private final long minExtraHeadroomBytes;
    private final DiskVolumeInspector diskVolumeInspector;

    public LocalHlsWorkerAdmissionCoordinator(
            HlsWorkerRuntimeProperties workerProperties,
            HlsSourceDownloadProperties sourceDownloadProperties,
            HlsPackagingProperties packagingProperties
    ) {
        this(
                Objects.requireNonNull(workerProperties, "workerProperties cannot be null.").maxConcurrentJobs(),
                Objects.requireNonNull(sourceDownloadProperties, "sourceDownloadProperties cannot be null.").tempRootDir(),
                Objects.requireNonNull(packagingProperties, "packagingProperties cannot be null.").scratchRootDir(),
                sourceDownloadProperties.minFreeDiskBytes(),
                packagingProperties.minFreeScratchBytes(),
                workerProperties.minAdmissionHeadroomBytes(),
                LocalHlsWorkerAdmissionCoordinator::defaultInspectDirectory
        );
    }

    public LocalHlsWorkerAdmissionCoordinator(
            int maxConcurrentJobs,
            Path tempRootDir,
            Path scratchRootDir,
            long minTempFreeBytes,
            long minScratchFreeBytes,
            long minExtraHeadroomBytes,
            DiskVolumeInspector diskVolumeInspector
    ) {
        if (maxConcurrentJobs < 1) {
            throw new IllegalArgumentException("maxConcurrentJobs must be >= 1, got: " + maxConcurrentJobs);
        }
        this.maxConcurrentJobs = maxConcurrentJobs;
        this.semaphore = new Semaphore(maxConcurrentJobs, true);
        this.tempRootDir = Objects.requireNonNull(tempRootDir, "tempRootDir cannot be null.");
        this.scratchRootDir = Objects.requireNonNull(scratchRootDir, "scratchRootDir cannot be null.");
        if (minTempFreeBytes < 0L || minScratchFreeBytes < 0L || minExtraHeadroomBytes < 0L) {
            throw new IllegalArgumentException("Minimum disk headroom thresholds must not be negative.");
        }
        this.minTempFreeBytes = minTempFreeBytes;
        this.minScratchFreeBytes = minScratchFreeBytes;
        this.minExtraHeadroomBytes = minExtraHeadroomBytes;
        this.diskVolumeInspector = Objects.requireNonNull(diskVolumeInspector, "diskVolumeInspector cannot be null.");
    }

    @Override
    public AdmissionDecision tryAcquire() {
        if (!semaphore.tryAcquire()) {
            return AdmissionDecision.rejected(
                    "CONCURRENCY_LIMIT_REACHED",
                    "No worker concurrency permit available (maxConcurrentJobs=" + maxConcurrentJobs + ")."
            );
        }
        try {
            AdmissionDecision diskCheck = evaluateDiskBudgets();
            if (!diskCheck.admitted()) {
                semaphore.release();
                return diskCheck;
            }
            return AdmissionDecision.admitted(new SemaphoreAdmissionLease(semaphore));
        } catch (Throwable ex) {
            semaphore.release();
            return AdmissionDecision.rejected(
                    "DISK_BUDGET_UNVERIFIABLE",
                    "Failed verifying worker disk budget: " + ex.getMessage()
            );
        }
    }

    @Override
    public int availablePermits() {
        return semaphore.availablePermits();
    }

    @Override
    public int maxConcurrentPermits() {
        return maxConcurrentJobs;
    }

    private AdmissionDecision evaluateDiskBudgets() {
        final DiskVolumeSnapshot tempSnap;
        final DiskVolumeSnapshot scratchSnap;
        try {
            tempSnap = diskVolumeInspector.inspect(tempRootDir);
            scratchSnap = diskVolumeInspector.inspect(scratchRootDir);
        } catch (IOException | RuntimeException ex) {
            return AdmissionDecision.rejected(
                    "DISK_BUDGET_UNVERIFIABLE",
                    "Cannot safely determine worker disk availability: " + ex.getMessage()
            );
        }

        if (tempSnap == null || scratchSnap == null
                || tempSnap.volumeIdentity() == null || scratchSnap.volumeIdentity() == null
                || tempSnap.usableBytes() <= 0L || scratchSnap.usableBytes() <= 0L) {
            return AdmissionDecision.rejected(
                    "DISK_BUDGET_UNVERIFIABLE",
                    "Disk inspector returned missing or non-positive usable space."
            );
        }

        try {
            boolean sameVolume = tempSnap.volumeIdentity().equals(scratchSnap.volumeIdentity());
            if (sameVolume) {
                long combinedRequired = Math.addExact(
                        Math.addExact(minTempFreeBytes, minScratchFreeBytes),
                        minExtraHeadroomBytes
                );
                long available = Math.min(tempSnap.usableBytes(), scratchSnap.usableBytes());
                if (available < combinedRequired) {
                    return AdmissionDecision.rejected(
                            "INSUFFICIENT_DISK_SPACE",
                            "Shared volume usable disk (" + available + " bytes) below conservative admission minimum ("
                                    + combinedRequired + " bytes)."
                    );
                }
            } else {
                long requiredTemp = Math.addExact(minTempFreeBytes, minExtraHeadroomBytes);
                long requiredScratch = Math.addExact(minScratchFreeBytes, minExtraHeadroomBytes);
                if (tempSnap.usableBytes() < requiredTemp) {
                    return AdmissionDecision.rejected(
                            "INSUFFICIENT_DISK_SPACE",
                            "Source temp volume usable disk (" + tempSnap.usableBytes()
                                    + " bytes) below admission minimum (" + requiredTemp + " bytes)."
                    );
                }
                if (scratchSnap.usableBytes() < requiredScratch) {
                    return AdmissionDecision.rejected(
                            "INSUFFICIENT_DISK_SPACE",
                            "HLS scratch volume usable disk (" + scratchSnap.usableBytes()
                                    + " bytes) below admission minimum (" + requiredScratch + " bytes)."
                    );
                }
            }
        } catch (ArithmeticException overflow) {
            return AdmissionDecision.rejected(
                    "DISK_BUDGET_OVERFLOW",
                    "Disk admission threshold arithmetic overflowed signed 64-bit bounds."
            );
        }

        return new AdmissionDecision(true, new NoOpLeasePlaceholder(), null, null);
    }

    private static DiskVolumeSnapshot defaultInspectDirectory(Path dir) throws IOException {
        Path normalized = dir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("Configured directory must not be a symbolic link: " + normalized);
        }
        Files.createDirectories(normalized);
        if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Configured directory is not a safe regular directory: " + normalized);
        }
        Path realDir = normalized.toRealPath();
        FileStore store = Files.getFileStore(realDir);
        return new DiskVolumeSnapshot(store, store.getUsableSpace());
    }

    private static final class SemaphoreAdmissionLease implements AdmissionLease {
        private final Semaphore semaphore;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private SemaphoreAdmissionLease(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void release() {
            if (released.compareAndSet(false, true)) {
                semaphore.release();
            }
        }

        @Override
        public boolean isReleased() {
            return released.get();
        }
    }

    private static final class NoOpLeasePlaceholder implements AdmissionLease {
        @Override public void release() {}
        @Override public boolean isReleased() { return true; }
    }
}
