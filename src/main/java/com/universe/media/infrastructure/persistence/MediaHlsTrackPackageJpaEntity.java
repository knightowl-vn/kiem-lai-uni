package com.universe.media.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.time.Instant;

@Entity
@Table(name = "media_hls_track_packages")
public class MediaHlsTrackPackageJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "asset_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String assetId;

    @Column(name = "source_version_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String sourceVersionId;

    @Column(name = "source_version_number", nullable = false, updatable = false)
    private int sourceVersionNumber;

    @Column(name = "package_uuid", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String packageUuid;

    @Column(name = "package_mode", nullable = false, updatable = false, length = 20)
    private String packageMode;

    @Column(name = "storage_destination", nullable = false, updatable = false, length = 20)
    private String storageDestination;

    @Column(name = "storage_provider_id", nullable = false, updatable = false, length = 50)
    private String storageProviderId;

    @Column(name = "storage_bucket_name", nullable = false, updatable = false, length = 100)
    private String storageBucketName;

    @Column(name = "base_prefix", nullable = false, updatable = false, length = 500)
    private String basePrefix;

    @Column(name = "entry_manifest_key", nullable = false, updatable = false, length = 500)
    private String entryManifestKey;

    @Column(name = "entry_manifest_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String entryManifestSha256;

    @Column(name = "target_video_package_id", length = 36, columnDefinition = "CHAR(36)")
    private String targetVideoPackageId;

    @Column(name = "segment_duration_seconds", nullable = false, updatable = false)
    private int segmentDurationSeconds;

    @Column(name = "encoding_profile", updatable = false, length = 40)
    private String encodingProfile;

    @Column(name = "effective_x264_preset", updatable = false, length = 16)
    private String effectiveX264Preset;

    @Column(name = "storage_layout", updatable = false, length = 32)
    private String storageLayout;

    @Column(name = "duration_seconds")
    private Double durationSeconds;

    @Column(name = "sample_rate_hz")
    private Integer sampleRateHz;

    @Column(name = "channels")
    private Integer channels;

    @Column(name = "renditions_json", length = 2000)
    private String renditionsJson;

    @Column(name = "artifacts_manifest_json", columnDefinition = "MEDIUMTEXT")
    private String artifactsManifestJson;

    @Column(name = "total_size_bytes")
    private Long totalSizeBytes;

    @Column(name = "object_count")
    private Integer objectCount;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "failure_reason", length = 1000)
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "ready_at")
    private Instant readyAt;

    @Column(name = "superseded_at")
    private Instant supersededAt;

    @Column(name = "purge_after")
    private Instant purgeAfter;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    @Transient
    private boolean isNew = true;

    protected MediaHlsTrackPackageJpaEntity() {
    }

    public MediaHlsTrackPackageJpaEntity(
            String id,
            String assetId,
            String sourceVersionId,
            int sourceVersionNumber,
            String packageUuid,
            String packageMode,
            String storageDestination,
            String storageProviderId,
            String storageBucketName,
            String basePrefix,
            String entryManifestKey,
            String targetVideoPackageId,
            int segmentDurationSeconds,
            String status,
            Instant createdAt
    ) {
        this.id = id;
        this.assetId = assetId;
        this.sourceVersionId = sourceVersionId;
        this.sourceVersionNumber = sourceVersionNumber;
        this.packageUuid = packageUuid;
        this.packageMode = packageMode;
        this.storageDestination = storageDestination;
        this.storageProviderId = storageProviderId;
        this.storageBucketName = storageBucketName;
        this.basePrefix = basePrefix;
        this.entryManifestKey = entryManifestKey;
        this.targetVideoPackageId = targetVideoPackageId;
        this.segmentDurationSeconds = segmentDurationSeconds;
        this.status = status;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public String getAssetId() {
        return assetId;
    }

    public String getSourceVersionId() {
        return sourceVersionId;
    }

    public int getSourceVersionNumber() {
        return sourceVersionNumber;
    }

    public String getPackageUuid() {
        return packageUuid;
    }

    public String getPackageMode() {
        return packageMode;
    }

    public String getStorageDestination() {
        return storageDestination;
    }

    public String getStorageProviderId() {
        return storageProviderId;
    }

    public String getStorageBucketName() {
        return storageBucketName;
    }

    public String getBasePrefix() {
        return basePrefix;
    }

    public String getEntryManifestKey() {
        return entryManifestKey;
    }

    public String getEntryManifestSha256() {
        return entryManifestSha256;
    }

    public void setEntryManifestSha256(String entryManifestSha256) {
        this.entryManifestSha256 = entryManifestSha256;
    }

    public String getTargetVideoPackageId() {
        return targetVideoPackageId;
    }

    public void setTargetVideoPackageId(String targetVideoPackageId) {
        this.targetVideoPackageId = targetVideoPackageId;
    }

    public int getSegmentDurationSeconds() {
        return segmentDurationSeconds;
    }

    public String getEncodingProfile() {
        return encodingProfile;
    }

    public void setEncodingProfile(String encodingProfile) {
        this.encodingProfile = encodingProfile;
    }

    public String getEffectiveX264Preset() {
        return effectiveX264Preset;
    }

    public void setEffectiveX264Preset(String effectiveX264Preset) {
        this.effectiveX264Preset = effectiveX264Preset;
    }

    public String getStorageLayout() {
        return storageLayout;
    }

    public void setStorageLayout(String storageLayout) {
        this.storageLayout = storageLayout;
    }

    public Double getDurationSeconds() {
        return durationSeconds;
    }

    public void setDurationSeconds(Double durationSeconds) {
        this.durationSeconds = durationSeconds;
    }

    public Integer getSampleRateHz() {
        return sampleRateHz;
    }

    public void setSampleRateHz(Integer sampleRateHz) {
        this.sampleRateHz = sampleRateHz;
    }

    public Integer getChannels() {
        return channels;
    }

    public void setChannels(Integer channels) {
        this.channels = channels;
    }

    public String getRenditionsJson() {
        return renditionsJson;
    }

    public void setRenditionsJson(String renditionsJson) {
        this.renditionsJson = renditionsJson;
    }

    public String getArtifactsManifestJson() {
        return artifactsManifestJson;
    }

    public void setArtifactsManifestJson(String artifactsManifestJson) {
        this.artifactsManifestJson = artifactsManifestJson;
    }

    public Long getTotalSizeBytes() {
        return totalSizeBytes;
    }

    public void setTotalSizeBytes(Long totalSizeBytes) {
        this.totalSizeBytes = totalSizeBytes;
    }

    public Integer getObjectCount() {
        return objectCount;
    }

    public void setObjectCount(Integer objectCount) {
        this.objectCount = objectCount;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getVerifiedAt() {
        return verifiedAt;
    }

    public void setVerifiedAt(Instant verifiedAt) {
        this.verifiedAt = verifiedAt;
    }

    public Instant getReadyAt() {
        return readyAt;
    }

    public void setReadyAt(Instant readyAt) {
        this.readyAt = readyAt;
    }

    public Instant getSupersededAt() {
        return supersededAt;
    }

    public void setSupersededAt(Instant supersededAt) {
        this.supersededAt = supersededAt;
    }

    public Instant getPurgeAfter() {
        return purgeAfter;
    }

    public void setPurgeAfter(Instant purgeAfter) {
        this.purgeAfter = purgeAfter;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public long getPersistenceVersion() {
        return persistenceVersion;
    }
}
