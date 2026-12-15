package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "homepage_media_rights")
public class HomepageMediaRightsJpaEntity {

    @Id
    @Column(name = "media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String mediaAssetId;

    @Column(name = "rights_status", nullable = false, length = 32)
    private String rightsStatus;

    @Column(name = "rights_note", length = 255)
    private String rightsNote;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "updated_by_user_id", length = 36, columnDefinition = "CHAR(36)")
    private String updatedByUserId;

    public HomepageMediaRightsJpaEntity() {
    }

    public String getMediaAssetId() { return mediaAssetId; }
    public void setMediaAssetId(String mediaAssetId) { this.mediaAssetId = mediaAssetId; }

    public String getRightsStatus() { return rightsStatus; }
    public void setRightsStatus(String rightsStatus) { this.rightsStatus = rightsStatus; }

    public String getRightsNote() { return rightsNote; }
    public void setRightsNote(String rightsNote) { this.rightsNote = rightsNote; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public String getUpdatedByUserId() { return updatedByUserId; }
    public void setUpdatedByUserId(String updatedByUserId) { this.updatedByUserId = updatedByUserId; }
}
