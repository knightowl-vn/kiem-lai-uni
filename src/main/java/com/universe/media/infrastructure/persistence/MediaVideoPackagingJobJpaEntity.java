package com.universe.media.infrastructure.persistence;

import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.time.Instant;

@Entity
@Table(name = "media_video_packaging_jobs")
public class MediaVideoPackagingJobJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "asset_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String assetId;

    @Column(name = "source_version_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String sourceVersionId;

    @Column(name = "source_version_number", nullable = false, updatable = false)
    private int sourceVersionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "packaging_mode", nullable = false, updatable = false, length = 20)
    private MediaVideoPackagingMode packagingMode = MediaVideoPackagingMode.LEGACY;

    @Column(name = "target_storage_root_id", updatable = false, length = 64)
    private String targetStorageRootId;

    @Column(name = "requested_renditions", updatable = false, length = 32)
    private String requestedRenditions;

    @Column(name = "encoding_profile", updatable = false, length = 40)
    private String encodingProfile;

    @Column(name = "effective_segment_duration_seconds", updatable = false)
    private Integer effectiveSegmentDurationSeconds;

    @Column(name = "effective_x264_preset", updatable = false, length = 16)
    private String effectiveX264Preset;

    @Column(name = "job_intent", updatable = false, length = 32)
    private String jobIntent;

    @Column(name = "expected_active_video_package_id", updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String expectedActiveVideoPackageId;

    @Column(name = "expected_active_video_package_version", updatable = false)
    private Long expectedActiveVideoPackageVersion;

    @Column(name = "incremental_intent_json", updatable = false, length = 2000)
    private String incrementalIntentJson;

    @Column(name = "request_idempotency_key", updatable = false, length = 128)
    private String requestIdempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private MediaVideoPackagingJobStatus status;

    @Column(name = "lease_generation", nullable = false)
    private long leaseGeneration;

    @Column(name = "current_package_id", length = 36, columnDefinition = "CHAR(36)")
    private String currentPackageId;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "max_attempts", nullable = false, updatable = false)
    private int maxAttempts;

    @Column(name = "lease_owner", length = 100)
    private String leaseOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "heartbeat_at")
    private Instant heartbeatAt;

    @Column(name = "attempt_started_at")
    private Instant attemptStartedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "progress_phase", length = 32)
    private HlsPackagingProgressPhase progressPhase;

    @JdbcTypeCode(SqlTypes.TINYINT)
    @Column(name = "progress_percent")
    private Integer progressPercent;

    @Column(name = "progress_json", length = 1500)
    private String progressJson;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private Long persistenceVersion;

    @Transient
    private boolean isNew = true;

    public MediaVideoPackagingJobJpaEntity() {
    }

    @Override
    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.isNew = false;
    }

    public String getAssetId() { return assetId; }
    public void setAssetId(String assetId) { this.assetId = assetId; }
    public String getSourceVersionId() { return sourceVersionId; }
    public void setSourceVersionId(String sourceVersionId) { this.sourceVersionId = sourceVersionId; }
    public int getSourceVersionNumber() { return sourceVersionNumber; }
    public void setSourceVersionNumber(int sourceVersionNumber) { this.sourceVersionNumber = sourceVersionNumber; }
    public MediaVideoPackagingMode getPackagingMode() { return packagingMode; }
    public void setPackagingMode(MediaVideoPackagingMode packagingMode) { this.packagingMode = packagingMode; }
    public String getTargetStorageRootId() { return targetStorageRootId; }
    public void setTargetStorageRootId(String targetStorageRootId) { this.targetStorageRootId = targetStorageRootId; }
    public String getRequestedRenditions() { return requestedRenditions; }
    public void setRequestedRenditions(String requestedRenditions) { this.requestedRenditions = requestedRenditions; }
    public String getEncodingProfile() { return encodingProfile; }
    public void setEncodingProfile(String encodingProfile) { this.encodingProfile = encodingProfile; }
    public Integer getEffectiveSegmentDurationSeconds() { return effectiveSegmentDurationSeconds; }
    public void setEffectiveSegmentDurationSeconds(Integer effectiveSegmentDurationSeconds) {
        this.effectiveSegmentDurationSeconds = effectiveSegmentDurationSeconds;
    }
    public String getEffectiveX264Preset() { return effectiveX264Preset; }
    public void setEffectiveX264Preset(String effectiveX264Preset) { this.effectiveX264Preset = effectiveX264Preset; }
    public String getJobIntent() { return jobIntent; }
    public void setJobIntent(String jobIntent) { this.jobIntent = jobIntent; }
    public String getExpectedActiveVideoPackageId() { return expectedActiveVideoPackageId; }
    public void setExpectedActiveVideoPackageId(String expectedActiveVideoPackageId) {
        this.expectedActiveVideoPackageId = expectedActiveVideoPackageId;
    }
    public Long getExpectedActiveVideoPackageVersion() { return expectedActiveVideoPackageVersion; }
    public void setExpectedActiveVideoPackageVersion(Long expectedActiveVideoPackageVersion) {
        this.expectedActiveVideoPackageVersion = expectedActiveVideoPackageVersion;
    }
    public String getIncrementalIntentJson() { return incrementalIntentJson; }
    public void setIncrementalIntentJson(String incrementalIntentJson) {
        this.incrementalIntentJson = incrementalIntentJson;
    }
    public String getRequestIdempotencyKey() { return requestIdempotencyKey; }
    public void setRequestIdempotencyKey(String requestIdempotencyKey) {
        this.requestIdempotencyKey = requestIdempotencyKey;
    }
    public MediaVideoPackagingJobStatus getStatus() { return status; }
    public void setStatus(MediaVideoPackagingJobStatus status) { this.status = status; }
    public long getLeaseGeneration() { return leaseGeneration; }
    public void setLeaseGeneration(long leaseGeneration) { this.leaseGeneration = leaseGeneration; }
    public String getCurrentPackageId() { return currentPackageId; }
    public void setCurrentPackageId(String currentPackageId) { this.currentPackageId = currentPackageId; }
    public int getAttemptCount() { return attemptCount; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }
    public int getMaxAttempts() { return maxAttempts; }
    public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
    public String getLeaseOwner() { return leaseOwner; }
    public void setLeaseOwner(String leaseOwner) { this.leaseOwner = leaseOwner; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public void setLeaseExpiresAt(Instant leaseExpiresAt) { this.leaseExpiresAt = leaseExpiresAt; }
    public Instant getHeartbeatAt() { return heartbeatAt; }
    public void setHeartbeatAt(Instant heartbeatAt) { this.heartbeatAt = heartbeatAt; }
    public Instant getAttemptStartedAt() { return attemptStartedAt; }
    public void setAttemptStartedAt(Instant attemptStartedAt) { this.attemptStartedAt = attemptStartedAt; }
    public HlsPackagingProgressPhase getProgressPhase() { return progressPhase; }
    public void setProgressPhase(HlsPackagingProgressPhase progressPhase) { this.progressPhase = progressPhase; }
    public Integer getProgressPercent() { return progressPercent; }
    public void setProgressPercent(Integer progressPercent) { this.progressPercent = progressPercent; }
    public String getProgressJson() { return progressJson; }
    public void setProgressJson(String progressJson) { this.progressJson = progressJson; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public void setNextAttemptAt(Instant nextAttemptAt) { this.nextAttemptAt = nextAttemptAt; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
    public Long getPersistenceVersion() { return persistenceVersion; }
    public void setPersistenceVersion(Long persistenceVersion) { this.persistenceVersion = persistenceVersion; }
}
