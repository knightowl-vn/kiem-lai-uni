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
@Table(name = "media_hls_video_renditions")
public class MediaHlsVideoRenditionJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "rendition_uuid", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String renditionUuid;

    @Column(name = "asset_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String assetId;

    @Column(name = "source_version_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String sourceVersionId;

    @Column(name = "source_version_number", nullable = false, updatable = false)
    private int sourceVersionNumber;

    @Column(name = "source_content_sha256", nullable = false, updatable = false, length = 64, columnDefinition = "CHAR(64)")
    private String sourceContentSha256;

    @Column(name = "quality_tier", nullable = false, updatable = false, length = 16)
    private String qualityTier;

    @Column(name = "encoding_profile", nullable = false, updatable = false, length = 40)
    private String encodingProfile;

    @Column(name = "effective_x264_preset", nullable = false, updatable = false, length = 16)
    private String effectiveX264Preset;

    @Column(name = "effective_segment_duration_seconds", nullable = false, updatable = false)
    private int effectiveSegmentDurationSeconds;

    @Column(name = "visibility_scope", nullable = false, updatable = false, length = 24)
    private String visibilityScope;

    @Column(name = "storage_provider_id", nullable = false, updatable = false, length = 50)
    private String storageProviderId;

    @Column(name = "storage_bucket_name", nullable = false, updatable = false, length = 100)
    private String storageBucketName;

    @Column(name = "rendition_prefix", nullable = false, updatable = false, length = 500)
    private String renditionPrefix;

    @Column(name = "playlist_key", nullable = false, updatable = false, length = 500)
    private String playlistKey;

    @Column(name = "init_segment_key", nullable = false, updatable = false, length = 500)
    private String initSegmentKey;

    @Column(name = "init_segment_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String initSegmentSha256;

    @Column(name = "actual_codec_string", length = 64)
    private String actualCodecString;

    @Column(name = "actual_width")
    private Integer actualWidth;

    @Column(name = "actual_height")
    private Integer actualHeight;

    @Column(name = "actual_frame_rate")
    private Double actualFrameRate;

    @Column(name = "actual_h264_profile", length = 32)
    private String actualH264Profile;

    @Column(name = "actual_h264_level", length = 16)
    private String actualH264Level;

    @Column(name = "verified_max_ref_frames")
    private Integer verifiedMaxRefFrames;

    @Column(name = "bitstream_provenance", length = 32)
    private String bitstreamProvenance;

    @Column(name = "color_metadata_json", length = 1000)
    private String colorMetadataJson;

    @Column(name = "segment_count")
    private Integer segmentCount;

    @Column(name = "duration_seconds")
    private Double durationSeconds;

    @Column(name = "segment_timeline_digest_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String segmentTimelineDigestSha256;

    @Column(name = "inventory_digest_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String inventoryDigestSha256;

    @Column(name = "peak_bitrate_bps")
    private Long peakBitrateBps;

    @Column(name = "average_bitrate_bps")
    private Long averageBitrateBps;

    @Column(name = "total_size_bytes")
    private Long totalSizeBytes;

    @Column(name = "object_count")
    private Integer objectCount;

    @Column(name = "objects_manifest_json", columnDefinition = "MEDIUMTEXT")
    private String objectsManifestJson;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "attempt_fence_token", nullable = false, updatable = true, length = 64)
    private String attemptFenceToken;

    @Column(name = "deletion_fence_token", length = 64)
    private String deletionFenceToken;

    @Column(name = "deletion_reserved_at")
    private Instant deletionReservedAt;

    @Column(name = "deletion_claim_expires_at")
    private Instant deletionClaimExpiresAt;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "purged_at")
    private Instant purgedAt;

    @Column(name = "last_failure_reason", length = 1000)
    private String lastFailureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    @Transient
    private boolean isNew = true;

    protected MediaHlsVideoRenditionJpaEntity() {
    }

    public MediaHlsVideoRenditionJpaEntity(
            String id,
            String renditionUuid,
            String assetId,
            String sourceVersionId,
            int sourceVersionNumber,
            String sourceContentSha256,
            String qualityTier,
            String encodingProfile,
            String effectiveX264Preset,
            int effectiveSegmentDurationSeconds,
            String visibilityScope,
            String storageProviderId,
            String storageBucketName,
            String renditionPrefix,
            String playlistKey,
            String initSegmentKey,
            String attemptFenceToken,
            String status,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.renditionUuid = renditionUuid;
        this.assetId = assetId;
        this.sourceVersionId = sourceVersionId;
        this.sourceVersionNumber = sourceVersionNumber;
        this.sourceContentSha256 = sourceContentSha256;
        this.qualityTier = qualityTier;
        this.encodingProfile = encodingProfile;
        this.effectiveX264Preset = effectiveX264Preset;
        this.effectiveSegmentDurationSeconds = effectiveSegmentDurationSeconds;
        this.visibilityScope = visibilityScope;
        this.storageProviderId = storageProviderId;
        this.storageBucketName = storageBucketName;
        this.renditionPrefix = renditionPrefix;
        this.playlistKey = playlistKey;
        this.initSegmentKey = initSegmentKey;
        this.attemptFenceToken = attemptFenceToken;
        this.status = status;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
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

    public void setExistingVersion(long version) {
        this.persistenceVersion = version;
        this.isNew = false;
    }

    public String getRenditionUuid() { return renditionUuid; }
    public String getAssetId() { return assetId; }
    public String getSourceVersionId() { return sourceVersionId; }
    public int getSourceVersionNumber() { return sourceVersionNumber; }
    public String getSourceContentSha256() { return sourceContentSha256; }
    public String getQualityTier() { return qualityTier; }
    public String getEncodingProfile() { return encodingProfile; }
    public String getEffectiveX264Preset() { return effectiveX264Preset; }
    public int getEffectiveSegmentDurationSeconds() { return effectiveSegmentDurationSeconds; }
    public String getVisibilityScope() { return visibilityScope; }
    public String getStorageProviderId() { return storageProviderId; }
    public String getStorageBucketName() { return storageBucketName; }
    public String getRenditionPrefix() { return renditionPrefix; }
    public String getPlaylistKey() { return playlistKey; }
    public String getInitSegmentKey() { return initSegmentKey; }
    public String getInitSegmentSha256() { return initSegmentSha256; }
    public void setInitSegmentSha256(String initSegmentSha256) { this.initSegmentSha256 = initSegmentSha256; }
    public String getActualCodecString() { return actualCodecString; }
    public void setActualCodecString(String actualCodecString) { this.actualCodecString = actualCodecString; }
    public Integer getActualWidth() { return actualWidth; }
    public void setActualWidth(Integer actualWidth) { this.actualWidth = actualWidth; }
    public Integer getActualHeight() { return actualHeight; }
    public void setActualHeight(Integer actualHeight) { this.actualHeight = actualHeight; }
    public Double getActualFrameRate() { return actualFrameRate; }
    public void setActualFrameRate(Double actualFrameRate) { this.actualFrameRate = actualFrameRate; }
    public String getActualH264Profile() { return actualH264Profile; }
    public void setActualH264Profile(String actualH264Profile) { this.actualH264Profile = actualH264Profile; }
    public String getActualH264Level() { return actualH264Level; }
    public void setActualH264Level(String actualH264Level) { this.actualH264Level = actualH264Level; }
    public Integer getVerifiedMaxRefFrames() { return verifiedMaxRefFrames; }
    public void setVerifiedMaxRefFrames(Integer verifiedMaxRefFrames) { this.verifiedMaxRefFrames = verifiedMaxRefFrames; }
    public String getBitstreamProvenance() { return bitstreamProvenance; }
    public void setBitstreamProvenance(String bitstreamProvenance) { this.bitstreamProvenance = bitstreamProvenance; }
    public String getColorMetadataJson() { return colorMetadataJson; }
    public void setColorMetadataJson(String colorMetadataJson) { this.colorMetadataJson = colorMetadataJson; }
    public Integer getSegmentCount() { return segmentCount; }
    public void setSegmentCount(Integer segmentCount) { this.segmentCount = segmentCount; }
    public Double getDurationSeconds() { return durationSeconds; }
    public void setDurationSeconds(Double durationSeconds) { this.durationSeconds = durationSeconds; }
    public String getSegmentTimelineDigestSha256() { return segmentTimelineDigestSha256; }
    public void setSegmentTimelineDigestSha256(String segmentTimelineDigestSha256) { this.segmentTimelineDigestSha256 = segmentTimelineDigestSha256; }
    public String getInventoryDigestSha256() { return inventoryDigestSha256; }
    public void setInventoryDigestSha256(String inventoryDigestSha256) { this.inventoryDigestSha256 = inventoryDigestSha256; }
    public Long getPeakBitrateBps() { return peakBitrateBps; }
    public void setPeakBitrateBps(Long peakBitrateBps) { this.peakBitrateBps = peakBitrateBps; }
    public Long getAverageBitrateBps() { return averageBitrateBps; }
    public void setAverageBitrateBps(Long averageBitrateBps) { this.averageBitrateBps = averageBitrateBps; }
    public Long getTotalSizeBytes() { return totalSizeBytes; }
    public void setTotalSizeBytes(Long totalSizeBytes) { this.totalSizeBytes = totalSizeBytes; }
    public Integer getObjectCount() { return objectCount; }
    public void setObjectCount(Integer objectCount) { this.objectCount = objectCount; }
    public String getObjectsManifestJson() { return objectsManifestJson; }
    public void setObjectsManifestJson(String objectsManifestJson) { this.objectsManifestJson = objectsManifestJson; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getAttemptFenceToken() { return attemptFenceToken; }
    void setAttemptFenceToken(String attemptFenceToken) { this.attemptFenceToken = attemptFenceToken; }
    public String getDeletionFenceToken() { return deletionFenceToken; }
    public void setDeletionFenceToken(String deletionFenceToken) { this.deletionFenceToken = deletionFenceToken; }
    public Instant getDeletionReservedAt() { return deletionReservedAt; }
    public void setDeletionReservedAt(Instant deletionReservedAt) { this.deletionReservedAt = deletionReservedAt; }
    public Instant getDeletionClaimExpiresAt() { return deletionClaimExpiresAt; }
    public void setDeletionClaimExpiresAt(Instant deletionClaimExpiresAt) { this.deletionClaimExpiresAt = deletionClaimExpiresAt; }
    public Instant getVerifiedAt() { return verifiedAt; }
    public void setVerifiedAt(Instant verifiedAt) { this.verifiedAt = verifiedAt; }
    public Instant getPurgedAt() { return purgedAt; }
    public void setPurgedAt(Instant purgedAt) { this.purgedAt = purgedAt; }
    public String getLastFailureReason() { return lastFailureReason; }
    public void setLastFailureReason(String lastFailureReason) { this.lastFailureReason = lastFailureReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public long getPersistenceVersion() { return persistenceVersion; }
}
