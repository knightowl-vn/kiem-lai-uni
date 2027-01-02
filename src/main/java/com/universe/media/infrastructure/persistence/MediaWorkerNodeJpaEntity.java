package com.universe.media.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "media_worker_nodes")
public class MediaWorkerNodeJpaEntity {

    @Id
    @Column(name = "worker_id", nullable = false, length = 100)
    private String workerId;

    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;

    @Column(name = "runtime_role", nullable = false, length = 32)
    private String runtimeRole;

    @Column(name = "software_version", nullable = false, length = 64)
    private String softwareVersion;

    @Column(name = "protocol_version", nullable = false)
    private int protocolVersion = 1;

    @Column(name = "storage_root_id", length = 64)
    private String storageRootId;

    @Column(name = "accepting_uploads", nullable = false)
    private boolean acceptingUploads;

    @Column(name = "active_source_transfers", nullable = false)
    private int activeSourceTransfers;

    @Column(name = "active_source_validations", nullable = false)
    private int activeSourceValidations;

    @Column(name = "active_packaging_jobs", nullable = false)
    private int activePackagingJobs;

    @Column(name = "max_packaging_concurrency", nullable = false)
    private int maxPackagingConcurrency = 1;

    @Column(name = "source_free_bytes")
    private Long sourceFreeBytes;

    @Column(name = "source_total_bytes")
    private Long sourceTotalBytes;

    @Column(name = "scratch_free_bytes")
    private Long scratchFreeBytes;

    @Column(name = "scratch_total_bytes")
    private Long scratchTotalBytes;

    @Column(name = "checkpoint_used_bytes")
    private Long checkpointUsedBytes;

    @Column(name = "checkpoint_count", nullable = false)
    private int checkpointCount;

    @Column(name = "r2_health_state", nullable = false, length = 24)
    private String r2HealthState = "UNKNOWN";

    @Column(name = "r2_health_reason", length = 500)
    private String r2HealthReason;

    @Column(name = "r2_health_observed_at")
    private Instant r2HealthObservedAt;

    @Column(name = "db_health_state", nullable = false, length = 24)
    private String dbHealthState = "UNKNOWN";

    @Column(name = "ffmpeg_ready", nullable = false)
    private boolean ffmpegReady;

    @Column(name = "upload_listener_ready", nullable = false)
    private boolean uploadListenerReady;

    @Column(name = "capabilities_json", length = 500)
    private String capabilitiesJson;

    @Column(name = "last_heartbeat_at", nullable = false)
    private Instant lastHeartbeatAt;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public MediaWorkerNodeJpaEntity() {}

    public String getWorkerId() { return workerId; }
    public void setWorkerId(String workerId) { this.workerId = workerId; }
    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public String getRuntimeRole() { return runtimeRole; }
    public void setRuntimeRole(String runtimeRole) { this.runtimeRole = runtimeRole; }
    public String getSoftwareVersion() { return softwareVersion; }
    public void setSoftwareVersion(String softwareVersion) { this.softwareVersion = softwareVersion; }
    public int getProtocolVersion() { return protocolVersion; }
    public void setProtocolVersion(int protocolVersion) { this.protocolVersion = protocolVersion; }
    public String getStorageRootId() { return storageRootId; }
    public void setStorageRootId(String storageRootId) { this.storageRootId = storageRootId; }
    public boolean isAcceptingUploads() { return acceptingUploads; }
    public void setAcceptingUploads(boolean acceptingUploads) { this.acceptingUploads = acceptingUploads; }
    public int getActiveSourceTransfers() { return activeSourceTransfers; }
    public void setActiveSourceTransfers(int activeSourceTransfers) { this.activeSourceTransfers = activeSourceTransfers; }
    public int getActiveSourceValidations() { return activeSourceValidations; }
    public void setActiveSourceValidations(int activeSourceValidations) { this.activeSourceValidations = activeSourceValidations; }
    public int getActivePackagingJobs() { return activePackagingJobs; }
    public void setActivePackagingJobs(int activePackagingJobs) { this.activePackagingJobs = activePackagingJobs; }
    public int getMaxPackagingConcurrency() { return maxPackagingConcurrency; }
    public void setMaxPackagingConcurrency(int maxPackagingConcurrency) { this.maxPackagingConcurrency = maxPackagingConcurrency; }
    public Long getSourceFreeBytes() { return sourceFreeBytes; }
    public void setSourceFreeBytes(Long sourceFreeBytes) { this.sourceFreeBytes = sourceFreeBytes; }
    public Long getSourceTotalBytes() { return sourceTotalBytes; }
    public void setSourceTotalBytes(Long sourceTotalBytes) { this.sourceTotalBytes = sourceTotalBytes; }
    public Long getScratchFreeBytes() { return scratchFreeBytes; }
    public void setScratchFreeBytes(Long scratchFreeBytes) { this.scratchFreeBytes = scratchFreeBytes; }
    public Long getScratchTotalBytes() { return scratchTotalBytes; }
    public void setScratchTotalBytes(Long scratchTotalBytes) { this.scratchTotalBytes = scratchTotalBytes; }
    public Long getCheckpointUsedBytes() { return checkpointUsedBytes; }
    public void setCheckpointUsedBytes(Long checkpointUsedBytes) { this.checkpointUsedBytes = checkpointUsedBytes; }
    public int getCheckpointCount() { return checkpointCount; }
    public void setCheckpointCount(int checkpointCount) { this.checkpointCount = checkpointCount; }
    public String getR2HealthState() { return r2HealthState; }
    public void setR2HealthState(String r2HealthState) { this.r2HealthState = r2HealthState; }
    public String getR2HealthReason() { return r2HealthReason; }
    public void setR2HealthReason(String r2HealthReason) { this.r2HealthReason = r2HealthReason; }
    public Instant getR2HealthObservedAt() { return r2HealthObservedAt; }
    public void setR2HealthObservedAt(Instant r2HealthObservedAt) { this.r2HealthObservedAt = r2HealthObservedAt; }
    public String getDbHealthState() { return dbHealthState; }
    public void setDbHealthState(String dbHealthState) { this.dbHealthState = dbHealthState; }
    public boolean isFfmpegReady() { return ffmpegReady; }
    public void setFfmpegReady(boolean ffmpegReady) { this.ffmpegReady = ffmpegReady; }
    public boolean isUploadListenerReady() { return uploadListenerReady; }
    public void setUploadListenerReady(boolean uploadListenerReady) { this.uploadListenerReady = uploadListenerReady; }
    public String getCapabilitiesJson() { return capabilitiesJson; }
    public void setCapabilitiesJson(String capabilitiesJson) { this.capabilitiesJson = capabilitiesJson; }
    public Instant getLastHeartbeatAt() { return lastHeartbeatAt; }
    public void setLastHeartbeatAt(Instant lastHeartbeatAt) { this.lastHeartbeatAt = lastHeartbeatAt; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
