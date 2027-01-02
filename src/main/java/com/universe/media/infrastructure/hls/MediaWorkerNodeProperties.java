package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsWorkerIdentity;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * Bounded, role-aware configuration for dedicated Media Worker identity, heartbeat,
 * storage roots, resource quotas, and direct resumable upload receiver (MS08-NEXT05-06).
 */
@Component
public class MediaWorkerNodeProperties {

    private final String runtimeRole;
    private final String workerId;
    private final String displayName;
    private final String softwareVersion;
    private final String storageRootId;
    private final boolean heartbeatEnabled;
    private final Duration heartbeatInterval;
    private final Duration staleThreshold;
    private final Duration offlineThreshold;
    private final boolean intakeEnabled;
    private final int maxConcurrentValidations;
    private final Duration intakePollInterval;
    private final boolean uploadEnabled;
    private final String uploadPublicBaseUrl;
    private final String uploadSigningSecret;
    private final Duration uploadTokenTtl;
    private final Path incomingRootDir;
    private final long defaultChunkSizeBytes;
    private final long maxUploadFileBytes;
    private final long maxIncomingTotalBytes;
    private final long minFreeSourceBytes;
    private final long minFreeScratchBytes;
    private final int maxConcurrentTransfers;
    private final int maxConcurrentTransfersPerAdmin;
    private final Duration partialRetentionDuration;
    private final List<String> allowedOrigins;

    public MediaWorkerNodeProperties(
            @Value("${kiemlai.runtime.role:LOCAL_DEV_INTEGRATED}") String runtimeRole,
            @Value("${media.worker.id:}") String configuredWorkerId,
            @Value("${media.worker.display-name:KiemLai Media Worker}") String displayName,
            @Value("${media.worker.software-version:ms08-next05-06}") String softwareVersion,
            @Value("${media.worker.storage-root-id:primary-library}") String storageRootId,
            @Value("${media.worker.heartbeat.enabled:false}") boolean heartbeatEnabled,
            @Value("${media.worker.heartbeat.interval:30s}") Duration heartbeatInterval,
            @Value("${media.worker.heartbeat.stale-threshold:90s}") Duration staleThreshold,
            @Value("${media.worker.heartbeat.offline-threshold:180s}") Duration offlineThreshold,
            @Value("${media.worker.intake.enabled:false}") boolean intakeEnabled,
            @Value("${media.worker.intake.max-concurrent-validations:1}") int maxConcurrentValidations,
            @Value("${media.worker.intake.poll-interval:2s}") Duration intakePollInterval,
            @Value("${media.worker.upload.enabled:false}") boolean uploadEnabled,
            @Value("${media.worker.upload.public-base-url:}") String uploadPublicBaseUrl,
            @Value("${media.worker.upload.signing-secret:}") String uploadSigningSecret,
            @Value("${media.worker.upload.token-ttl:60m}") Duration uploadTokenTtl,
            @Value("${media.worker.upload.incoming-root-dir:}") String incomingRootDirRaw,
            @Value("${media.worker.upload.default-chunk-size-bytes:16777216}") long defaultChunkSizeBytes,
            @Value("${media.worker.upload.max-file-bytes:10737418240}") long maxUploadFileBytes,
            @Value("${media.worker.upload.max-incoming-total-bytes:26843545600}") long maxIncomingTotalBytes,
            @Value("${media.worker.storage.min-free-source-bytes:536870912}") long minFreeSourceBytes,
            @Value("${media.worker.storage.min-free-scratch-bytes:536870912}") long minFreeScratchBytes,
            @Value("${media.worker.upload.max-concurrent-transfers:2}") int maxConcurrentTransfers,
            @Value("${media.worker.upload.max-concurrent-transfers-per-admin:2}") int maxConcurrentTransfersPerAdmin,
            @Value("${media.worker.upload.partial-retention:24h}") Duration partialRetentionDuration,
            @Value("${media.worker.upload.allowed-origins:http://127.0.0.1:8080,http://localhost:8080}") String allowedOriginsRaw
    ) {
        this.runtimeRole = (runtimeRole != null && !runtimeRole.isBlank()) ? runtimeRole.trim() : "LOCAL_DEV_INTEGRATED";
        this.workerId = (configuredWorkerId != null && !configuredWorkerId.isBlank())
                ? configuredWorkerId.trim()
                : HlsWorkerIdentity.generateInstanceId();
        this.displayName = (displayName != null && !displayName.isBlank()) ? displayName.trim() : this.workerId;
        this.softwareVersion = (softwareVersion != null && !softwareVersion.isBlank()) ? softwareVersion.trim() : "ms08-next05-06";
        String normRoot = HlsWorkerSourceLocalityFilter.normalizeStorageRootId(storageRootId);
        this.storageRootId = normRoot != null ? normRoot : HlsWorkerSourceLocalityFilter.DEFAULT_STORAGE_ROOT_ID;
        this.heartbeatEnabled = heartbeatEnabled;
        this.heartbeatInterval = (heartbeatInterval != null && !heartbeatInterval.isZero() && !heartbeatInterval.isNegative())
                ? heartbeatInterval
                : Duration.ofSeconds(30);
        this.staleThreshold = (staleThreshold != null && !staleThreshold.isZero() && !staleThreshold.isNegative())
                ? staleThreshold
                : Duration.ofSeconds(90);
        this.offlineThreshold = (offlineThreshold != null && !offlineThreshold.isZero() && !offlineThreshold.isNegative())
                ? offlineThreshold
                : Duration.ofSeconds(180);
        this.intakeEnabled = intakeEnabled;
        this.maxConcurrentValidations = Math.max(1, Math.min(4, maxConcurrentValidations));
        this.intakePollInterval = (intakePollInterval != null && !intakePollInterval.isZero() && !intakePollInterval.isNegative())
                ? intakePollInterval
                : Duration.ofSeconds(2);
        this.uploadEnabled = uploadEnabled;
        this.uploadPublicBaseUrl = uploadPublicBaseUrl != null ? uploadPublicBaseUrl.trim().replaceAll("/+$", "") : "";
        this.uploadSigningSecret = uploadSigningSecret != null ? uploadSigningSecret.trim() : "";
        this.uploadTokenTtl = (uploadTokenTtl != null && !uploadTokenTtl.isZero() && !uploadTokenTtl.isNegative())
                ? uploadTokenTtl
                : Duration.ofMinutes(60);
        this.incomingRootDir = (incomingRootDirRaw != null && !incomingRootDirRaw.isBlank())
                ? Path.of(incomingRootDirRaw.trim()).toAbsolutePath().normalize()
                : null;
        this.defaultChunkSizeBytes = Math.max(1024L * 1024L, Math.min(64L * 1024L * 1024L, defaultChunkSizeBytes));
        this.maxUploadFileBytes = Math.max(1024L * 1024L, Math.min(50L * 1024L * 1024L * 1024L, maxUploadFileBytes));
        this.maxIncomingTotalBytes = Math.max(this.maxUploadFileBytes, maxIncomingTotalBytes);
        this.minFreeSourceBytes = Math.max(0L, minFreeSourceBytes);
        this.minFreeScratchBytes = Math.max(0L, minFreeScratchBytes);
        this.maxConcurrentTransfers = Math.max(1, Math.min(8, maxConcurrentTransfers));
        this.maxConcurrentTransfersPerAdmin = Math.max(1, Math.min(this.maxConcurrentTransfers, maxConcurrentTransfersPerAdmin));
        this.partialRetentionDuration = (partialRetentionDuration != null && !partialRetentionDuration.isNegative())
                ? partialRetentionDuration
                : Duration.ofHours(24);
        this.allowedOrigins = (allowedOriginsRaw == null || allowedOriginsRaw.isBlank())
                ? List.of()
                : Arrays.stream(allowedOriginsRaw.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty() && !"*".equals(s))
                        .distinct()
                        .toList();
    }

    public String runtimeRole() { return runtimeRole; }
    public String workerId() { return workerId; }
    public String displayName() { return displayName; }
    public String softwareVersion() { return softwareVersion; }
    public String storageRootId() { return storageRootId; }
    public boolean heartbeatEnabled() { return heartbeatEnabled; }
    public Duration heartbeatInterval() { return heartbeatInterval; }
    public Duration staleThreshold() { return staleThreshold; }
    public Duration offlineThreshold() { return offlineThreshold; }
    public boolean intakeEnabled() { return intakeEnabled; }
    public int maxConcurrentValidations() { return maxConcurrentValidations; }
    public Duration intakePollInterval() { return intakePollInterval; }
    public boolean uploadEnabled() { return uploadEnabled; }
    public String uploadPublicBaseUrl() { return uploadPublicBaseUrl; }
    public String uploadSigningSecret() { return uploadSigningSecret; }
    public Duration uploadTokenTtl() { return uploadTokenTtl; }
    public Path incomingRootDir() { return incomingRootDir; }
    public long defaultChunkSizeBytes() { return defaultChunkSizeBytes; }
    public long maxUploadFileBytes() { return maxUploadFileBytes; }
    public long maxIncomingTotalBytes() { return maxIncomingTotalBytes; }
    public long minFreeSourceBytes() { return minFreeSourceBytes; }
    public long minFreeScratchBytes() { return minFreeScratchBytes; }
    public int maxConcurrentTransfers() { return maxConcurrentTransfers; }
    public int maxConcurrentTransfersPerAdmin() { return maxConcurrentTransfersPerAdmin; }
    public Duration partialRetentionDuration() { return partialRetentionDuration; }
    public List<String> allowedOrigins() { return allowedOrigins; }
}
