package com.universe.media.infrastructure.persistence;

import com.universe.media.domain.MediaSourceAction;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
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
@Table(name = "media_source_intakes")
public class MediaSourceIntakeJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "batch_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String batchId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 128)
    private String idempotencyKey;

    @Column(name = "actor_principal", nullable = false, updatable = false, length = 120)
    private String actorPrincipal;

    @Column(name = "consumer_module", nullable = false, updatable = false, length = 32)
    private String consumerModule = "SCREEN";

    @Column(name = "consumer_title_id", updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String consumerTitleId;

    @Column(name = "consumer_target_id", updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String consumerTargetId;

    @Column(name = "consumer_target_label", length = 200)
    private String consumerTargetLabel;

    @Column(name = "consumer_episode_number")
    private Integer consumerEpisodeNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_mode", nullable = false, updatable = false, length = 24)
    private MediaSourceIntakeMode sourceMode;

    @Column(name = "target_worker_id", length = 100)
    private String targetWorkerId;

    @Column(name = "target_storage_root_id", nullable = false, length = 64)
    private String targetStorageRootId = "primary-library";

    @Column(name = "source_relative_path", length = 500)
    private String sourceRelativePath;

    @Column(name = "original_filename", nullable = false, length = 255)
    private String originalFilename;

    @Column(name = "declared_size_bytes", nullable = false)
    private long declaredSizeBytes;

    @Column(name = "uploaded_offset_bytes", nullable = false)
    private long uploadedOffsetBytes;

    @Column(name = "requested_renditions", length = 32)
    private String requestedRenditions;

    @Column(name = "encoding_profile", nullable = false, length = 40)
    private String encodingProfile = "efficient-h264-v1";

    @Column(name = "confirm_staged_replacement", nullable = false)
    private boolean confirmStagedReplacement;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_action", nullable = false, length = 32)
    private MediaSourceAction sourceAction = MediaSourceAction.INITIAL_ATTACH;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private MediaSourceIntakeStatus status;

    @Column(name = "expected_content_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String expectedContentSha256;

    @Column(name = "verified_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String verifiedSha256;

    @Column(name = "probed_duration_seconds")
    private Double probedDurationSeconds;

    @Column(name = "probed_width")
    private Integer probedWidth;

    @Column(name = "probed_height")
    private Integer probedHeight;

    @Column(name = "probed_video_codec", length = 32)
    private String probedVideoCodec;

    @Column(name = "media_asset_id", length = 36, columnDefinition = "CHAR(36)")
    private String mediaAssetId;

    @Column(name = "media_asset_version_id", length = 36, columnDefinition = "CHAR(36)")
    private String mediaAssetVersionId;

    @Column(name = "packaging_job_id", length = 36, columnDefinition = "CHAR(36)")
    private String packagingJobId;

    @Column(name = "failure_code", length = 64)
    private String failureCode;

    @Column(name = "failure_reason", length = 1000)
    private String failureReason;

    @Column(name = "retry_eligible", nullable = false)
    private boolean retryEligible;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "lease_generation", nullable = false)
    private long leaseGeneration;

    @Column(name = "lease_owner", length = 100)
    private String leaseOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "upload_expires_at")
    private Instant uploadExpiresAt;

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

    public MediaSourceIntakeJpaEntity() {}

    @Override
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    @Override
    public boolean isNew() { return isNew; }

    @PostPersist
    @PostLoad
    void markNotNew() { this.isNew = false; }

    public String getBatchId() { return batchId; }
    public void setBatchId(String batchId) { this.batchId = batchId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getActorPrincipal() { return actorPrincipal; }
    public void setActorPrincipal(String actorPrincipal) { this.actorPrincipal = actorPrincipal; }
    public String getConsumerModule() { return consumerModule; }
    public void setConsumerModule(String consumerModule) { this.consumerModule = consumerModule; }
    public String getConsumerTitleId() { return consumerTitleId; }
    public void setConsumerTitleId(String consumerTitleId) { this.consumerTitleId = consumerTitleId; }
    public String getConsumerTargetId() { return consumerTargetId; }
    public void setConsumerTargetId(String consumerTargetId) { this.consumerTargetId = consumerTargetId; }
    public String getConsumerTargetLabel() { return consumerTargetLabel; }
    public void setConsumerTargetLabel(String consumerTargetLabel) { this.consumerTargetLabel = consumerTargetLabel; }
    public Integer getConsumerEpisodeNumber() { return consumerEpisodeNumber; }
    public void setConsumerEpisodeNumber(Integer consumerEpisodeNumber) { this.consumerEpisodeNumber = consumerEpisodeNumber; }
    public MediaSourceIntakeMode getSourceMode() { return sourceMode; }
    public void setSourceMode(MediaSourceIntakeMode sourceMode) { this.sourceMode = sourceMode; }
    public String getTargetWorkerId() { return targetWorkerId; }
    public void setTargetWorkerId(String targetWorkerId) { this.targetWorkerId = targetWorkerId; }
    public String getTargetStorageRootId() { return targetStorageRootId; }
    public void setTargetStorageRootId(String targetStorageRootId) { this.targetStorageRootId = targetStorageRootId; }
    public String getSourceRelativePath() { return sourceRelativePath; }
    public void setSourceRelativePath(String sourceRelativePath) { this.sourceRelativePath = sourceRelativePath; }
    public String getOriginalFilename() { return originalFilename; }
    public void setOriginalFilename(String originalFilename) { this.originalFilename = originalFilename; }
    public long getDeclaredSizeBytes() { return declaredSizeBytes; }
    public void setDeclaredSizeBytes(long declaredSizeBytes) { this.declaredSizeBytes = declaredSizeBytes; }
    public long getUploadedOffsetBytes() { return uploadedOffsetBytes; }
    public void setUploadedOffsetBytes(long uploadedOffsetBytes) { this.uploadedOffsetBytes = uploadedOffsetBytes; }
    public String getRequestedRenditions() { return requestedRenditions; }
    public void setRequestedRenditions(String requestedRenditions) { this.requestedRenditions = requestedRenditions; }
    public String getEncodingProfile() { return encodingProfile; }
    public void setEncodingProfile(String encodingProfile) { this.encodingProfile = encodingProfile; }
    public boolean isConfirmStagedReplacement() { return confirmStagedReplacement; }
    public void setConfirmStagedReplacement(boolean confirmStagedReplacement) { this.confirmStagedReplacement = confirmStagedReplacement; }
    public MediaSourceAction getSourceAction() { return sourceAction != null ? sourceAction : MediaSourceAction.INITIAL_ATTACH; }
    public void setSourceAction(MediaSourceAction sourceAction) { this.sourceAction = sourceAction != null ? sourceAction : MediaSourceAction.INITIAL_ATTACH; }
    public MediaSourceIntakeStatus getStatus() { return status; }
    public void setStatus(MediaSourceIntakeStatus status) { this.status = status; }
    public String getExpectedContentSha256() { return expectedContentSha256; }
    public void setExpectedContentSha256(String expectedContentSha256) { this.expectedContentSha256 = expectedContentSha256; }
    public String getVerifiedSha256() { return verifiedSha256; }
    public void setVerifiedSha256(String verifiedSha256) { this.verifiedSha256 = verifiedSha256; }
    public Double getProbedDurationSeconds() { return probedDurationSeconds; }
    public void setProbedDurationSeconds(Double probedDurationSeconds) { this.probedDurationSeconds = probedDurationSeconds; }
    public Integer getProbedWidth() { return probedWidth; }
    public void setProbedWidth(Integer probedWidth) { this.probedWidth = probedWidth; }
    public Integer getProbedHeight() { return probedHeight; }
    public void setProbedHeight(Integer probedHeight) { this.probedHeight = probedHeight; }
    public String getProbedVideoCodec() { return probedVideoCodec; }
    public void setProbedVideoCodec(String probedVideoCodec) { this.probedVideoCodec = probedVideoCodec; }
    public String getMediaAssetId() { return mediaAssetId; }
    public void setMediaAssetId(String mediaAssetId) { this.mediaAssetId = mediaAssetId; }
    public String getMediaAssetVersionId() { return mediaAssetVersionId; }
    public void setMediaAssetVersionId(String mediaAssetVersionId) { this.mediaAssetVersionId = mediaAssetVersionId; }
    public String getPackagingJobId() { return packagingJobId; }
    public void setPackagingJobId(String packagingJobId) { this.packagingJobId = packagingJobId; }
    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public boolean isRetryEligible() { return retryEligible; }
    public void setRetryEligible(boolean retryEligible) { this.retryEligible = retryEligible; }
    public int getAttemptCount() { return attemptCount; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }
    public long getLeaseGeneration() { return leaseGeneration; }
    public void setLeaseGeneration(long leaseGeneration) { this.leaseGeneration = leaseGeneration; }
    public String getLeaseOwner() { return leaseOwner; }
    public void setLeaseOwner(String leaseOwner) { this.leaseOwner = leaseOwner; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public void setLeaseExpiresAt(Instant leaseExpiresAt) { this.leaseExpiresAt = leaseExpiresAt; }
    public Instant getUploadExpiresAt() { return uploadExpiresAt; }
    public void setUploadExpiresAt(Instant uploadExpiresAt) { this.uploadExpiresAt = uploadExpiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
    public Long getPersistenceVersion() { return persistenceVersion; }
    public void setPersistenceVersion(Long persistenceVersion) { this.persistenceVersion = persistenceVersion; }
}
