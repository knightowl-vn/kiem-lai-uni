package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "homepage_revision_asset_refs")
public class HomepageRevisionAssetRefJpaEntity {

    @EmbeddedId
    private HomepageRevisionAssetRefId id;

    @Column(name = "media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String mediaAssetId;

    @Column(name = "media_version_id", length = 36, columnDefinition = "CHAR(36)")
    private String mediaVersionId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public HomepageRevisionAssetRefJpaEntity() {
    }

    public HomepageRevisionAssetRefId getId() { return id; }
    public void setId(HomepageRevisionAssetRefId id) { this.id = id; }

    public String getMediaAssetId() { return mediaAssetId; }
    public void setMediaAssetId(String mediaAssetId) { this.mediaAssetId = mediaAssetId; }

    public String getMediaVersionId() { return mediaVersionId; }
    public void setMediaVersionId(String mediaVersionId) { this.mediaVersionId = mediaVersionId; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
