package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaWorkerHealthContract;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Independent 30-second Worker heartbeat reporter writing bounded operational telemetry
 * to {@code media_worker_nodes} (MS08-NEXT05-06 Stage C).
 *
 * <p>Runs on its own single-thread daemon executor so heartbeats remain live and accurate:
 * <ul>
 *   <li>During multi-hour 4K FFmpeg encodes (fixes AUD-02 stale tick timestamp).</li>
 *   <li>While the Worker is online and idle (fixes AUD-02 false OFFLINE in Web-only mode).</li>
 *   <li>While receiving concurrent remote source uploads and validating intakes.</li>
 *   <li>Surfaces the JVM-local {@link HlsStorageHealthGate} R2 breaker state to Web without
 *       triggering remote R2 requests on Admin dashboard polls (fixes AUD-03).</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "media.worker.heartbeat", name = "enabled", havingValue = "true")
public class MediaWorkerNodeHeartbeatService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(MediaWorkerNodeHeartbeatService.class);
    private static final long CHECKPOINT_INVENTORY_CACHE_TTL_MS = 5L * 60_000L;

    private final MediaWorkerNodeProperties properties;
    private final MediaWorkerNodeRepositoryPort workerNodeRepository;
    private final ClockPort clockPort;
    private final HlsPackagingWorkerScheduler schedulerOrNull;
    private final HlsStorageHealthGate storageHealthGateOrNull;
    private final HlsPackagingProperties packagingPropertiesOrNull;
    private final LocalFirstSourceStorageProperties localFirstPropertiesOrNull;
    private final HlsLocalEncodeCheckpointStore checkpointStoreOrNull;

    private final AtomicInteger activeTransfers = new AtomicInteger(0);
    private final AtomicInteger activeValidations = new AtomicInteger(0);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Instant startedAt;
    private volatile ScheduledExecutorService executor;
    private volatile long cachedCheckpointBytes = 0L;
    private volatile int cachedCheckpointCount = 0;
    private volatile long lastCheckpointInventoryRefreshMs = Long.MIN_VALUE;

    @Autowired
    public MediaWorkerNodeHeartbeatService(
            MediaWorkerNodeProperties properties,
            MediaWorkerNodeRepositoryPort workerNodeRepository,
            ClockPort clockPort,
            ObjectProvider<HlsPackagingWorkerScheduler> schedulerProvider,
            ObjectProvider<HlsStorageHealthGate> storageHealthGateProvider,
            ObjectProvider<HlsPackagingProperties> packagingPropertiesProvider,
            ObjectProvider<LocalFirstSourceStorageProperties> localFirstPropertiesProvider,
            ObjectProvider<HlsLocalEncodeCheckpointStore> checkpointStoreProvider
    ) {
        this.properties = Objects.requireNonNull(properties, "properties cannot be null.");
        this.workerNodeRepository = Objects.requireNonNull(workerNodeRepository, "workerNodeRepository cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.schedulerOrNull = schedulerProvider != null ? schedulerProvider.getIfAvailable() : null;
        this.storageHealthGateOrNull = storageHealthGateProvider != null ? storageHealthGateProvider.getIfAvailable() : null;
        this.packagingPropertiesOrNull = packagingPropertiesProvider != null ? packagingPropertiesProvider.getIfAvailable() : null;
        this.localFirstPropertiesOrNull = localFirstPropertiesProvider != null ? localFirstPropertiesProvider.getIfAvailable() : null;
        this.checkpointStoreOrNull = checkpointStoreProvider != null ? checkpointStoreProvider.getIfAvailable() : null;
    }

    public void incrementActiveTransfers() { activeTransfers.incrementAndGet(); }
    public void decrementActiveTransfers() { activeTransfers.updateAndGet(v -> Math.max(0, v - 1)); }
    public int activeTransferCount() { return activeTransfers.get(); }

    public void incrementActiveValidations() { activeValidations.incrementAndGet(); }
    public void decrementActiveValidations() { activeValidations.updateAndGet(v -> Math.max(0, v - 1)); }
    public int activeValidationCount() { return activeValidations.get(); }

    /**
     * Publishes one immediate bounded heartbeat snapshot to {@code media_worker_nodes}.
     * Safe to invoke from tests or startup without blocking packaging threads.
     */
    public MediaWorkerNode publishHeartbeatOnce() {
        Instant now = clockPort.now();
        if (this.startedAt == null) {
            this.startedAt = now;
        }

        String effectiveWorkerId = (schedulerOrNull != null && schedulerOrNull.workerId() != null && !schedulerOrNull.workerId().isBlank())
                ? schedulerOrNull.workerId()
                : properties.workerId();

        int activeJobs = (schedulerOrNull != null && schedulerOrNull.isInTick()) ? 1 : 0;
        int maxConcurrency = packagingPropertiesOrNull != null ? Math.max(1, packagingPropertiesOrNull.maxConcurrentEncodes()) : 1;

        long[] sourceDisk = probeDiskSpace(localFirstPropertiesOrNull != null ? localFirstPropertiesOrNull.allowedRootDir() : null);
        long[] scratchDisk = probeDiskSpace(packagingPropertiesOrNull != null ? packagingPropertiesOrNull.scratchRootDir() : null);

        long checkpointBytes = this.cachedCheckpointBytes;
        int checkpointCount = this.cachedCheckpointCount;
        long nowMs = now.toEpochMilli();
        if (checkpointStoreOrNull != null
                && (lastCheckpointInventoryRefreshMs == Long.MIN_VALUE
                    || (nowMs - lastCheckpointInventoryRefreshMs) >= CHECKPOINT_INVENTORY_CACHE_TTL_MS)) {
            try {
                HlsLocalEncodeCheckpointStore.CheckpointInventorySummary inv = checkpointStoreOrNull.summarizeInventory();
                checkpointBytes = inv.totalBytes();
                checkpointCount = inv.checkpointCount();
                this.cachedCheckpointBytes = checkpointBytes;
                this.cachedCheckpointCount = checkpointCount;
                this.lastCheckpointInventoryRefreshMs = nowMs;
            } catch (RuntimeException ignored) {
                // Non-fatal: keep last cached values or 0 if checkpoint root is not initialized yet
            }
        }

        String r2State = "UNKNOWN";
        String r2Reason = null;
        Instant r2ObservedAt = null;
        if (storageHealthGateOrNull != null) {
            HlsStorageHealthGate.StorageHealthSnapshot gate = storageHealthGateOrNull.snapshot();
            if (gate.open()) {
                r2State = "DEGRADED_OPEN";
                r2Reason = gate.reason();
                r2ObservedAt = now;
            } else if (gate.lastVerifiedHealthyAt() != null) {
                r2State = "HEALTHY";
                r2ObservedAt = gate.lastVerifiedHealthyAt();
            } else {
                // Truthful UNKNOWN until an actual R2 operation or readiness probe succeeds (DEF-P2-07)
                r2State = "UNKNOWN";
                r2ObservedAt = null;
            }
        }

        boolean ffmpegReady = packagingPropertiesOrNull != null && packagingPropertiesOrNull.enabled();
        boolean uploadReady = properties.uploadEnabled();
        boolean hasEnoughSpace = (sourceDisk[0] < 0L || sourceDisk[0] >= properties.minFreeSourceBytes())
                && (scratchDisk[0] < 0L || scratchDisk[0] >= properties.minFreeScratchBytes());
        boolean acceptingUploads = uploadReady && hasEnoughSpace;

        String capabilities = "{\"tus\":\"1.0.0-subset\",\"hevcSdr10Bit\":true,\"incrementalHls\":true,\"storageRootId\":\""
                + properties.storageRootId().replace("\"", "") + "\"}";

        MediaWorkerNode node = new MediaWorkerNode(
                effectiveWorkerId,
                properties.displayName(),
                properties.runtimeRole(),
                properties.softwareVersion(),
                MediaWorkerHealthContract.CURRENT_PROTOCOL_VERSION,
                properties.storageRootId(),
                acceptingUploads,
                activeTransfers.get(),
                activeValidations.get(),
                activeJobs,
                maxConcurrency,
                sourceDisk[0] >= 0L ? sourceDisk[0] : null,
                sourceDisk[1] >= 0L ? sourceDisk[1] : null,
                scratchDisk[0] >= 0L ? scratchDisk[0] : null,
                scratchDisk[1] >= 0L ? scratchDisk[1] : null,
                checkpointBytes,
                checkpointCount,
                r2State,
                r2Reason,
                r2ObservedAt,
                "HEALTHY",
                ffmpegReady,
                uploadReady,
                capabilities,
                now,
                this.startedAt,
                now
        );
        return workerNodeRepository.upsert(node);
    }

    private static long[] probeDiskSpace(Path dir) {
        if (dir == null) {
            return new long[]{-1L, -1L};
        }
        try {
            Path target = dir;
            while (target != null && !Files.exists(target)) {
                target = target.getParent();
            }
            if (target == null) {
                return new long[]{-1L, -1L};
            }
            FileStore store = Files.getFileStore(target);
            return new long[]{store.getUsableSpace(), store.getTotalSpace()};
        } catch (IOException | SecurityException ex) {
            return new long[]{-1L, -1L};
        }
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        this.startedAt = clockPort.now();
        long intervalMs = Math.max(1_000L, properties.heartbeatInterval().toMillis());
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "media-worker-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.executor = exec;
        exec.scheduleWithFixedDelay(() -> {
            try {
                publishHeartbeatOnce();
            } catch (RuntimeException ex) {
                log.warn("Media Worker heartbeat update failed (will retry next interval): {}", ex.getMessage());
            }
        }, 0L, intervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService exec = this.executor;
        this.executor = null;
        if (exec != null) {
            exec.shutdownNow();
            try {
                exec.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 5;
    }
}
