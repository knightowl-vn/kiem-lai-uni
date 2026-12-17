package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "homepage_media_version_rights")
public class HomepageMediaVersionRightsJpaEntity {

    @EmbeddedId
    private HomepageMediaVersionRightsId id;

    @Column(name = "rights_status", nullable = false, length = 32)
    private String rightsStatus;

    @Column(name = "rights_note", length = 255)
    private String rightsNote;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "updated_by_user_id", length = 36, columnDefinition = "CHAR(36)")
    private String updatedByUserId;

    public HomepageMediaVersionRightsJpaEntity() {
    }

    public HomepageMediaVersionRightsId getId() {
        return id;
    }

    public void setId(HomepageMediaVersionRightsId id) {
        this.id = id;
    }

    public String getRightsStatus() {
        return rightsStatus;
    }

    public void setRightsStatus(String rightsStatus) {
        this.rightsStatus = rightsStatus;
    }

    public String getRightsNote() {
        return rightsNote;
    }

    public void setRightsNote(String rightsNote) {
        this.rightsNote = rightsNote;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getUpdatedByUserId() {
        return updatedByUserId;
    }

    public void setUpdatedByUserId(String updatedByUserId) {
        this.updatedByUserId = updatedByUserId;
    }
}
