package com.universe.media.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;

@Entity
@Table(name = "media_hls_package_rendition_refs")
public class MediaHlsPackageRenditionRefJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "package_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String packageId;

    @Column(name = "rendition_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String renditionId;

    @Column(name = "asset_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String assetId;

    @Column(name = "source_version_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String sourceVersionId;

    @Column(name = "source_version_number", nullable = false, updatable = false)
    private int sourceVersionNumber;

    @Column(name = "quality_tier", nullable = false, updatable = false, length = 16)
    private String qualityTier;

    @Column(name = "sort_order", nullable = false, updatable = false)
    private int sortOrder;

    @Column(name = "ref_role", nullable = false, length = 32)
    private String refRole;

    @Column(name = "reservation_token", length = 64)
    private String reservationToken;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean isNew = true;

    protected MediaHlsPackageRenditionRefJpaEntity() {
    }

    public MediaHlsPackageRenditionRefJpaEntity(
            String id,
            String packageId,
            String renditionId,
            String assetId,
            String sourceVersionId,
            int sourceVersionNumber,
            String qualityTier,
            int sortOrder,
            String refRole,
            String reservationToken,
            Instant createdAt
    ) {
        this.id = id;
        this.packageId = packageId;
        this.renditionId = renditionId;
        this.assetId = assetId;
        this.sourceVersionId = sourceVersionId;
        this.sourceVersionNumber = sourceVersionNumber;
        this.qualityTier = qualityTier;
        this.sortOrder = sortOrder;
        this.refRole = refRole;
        this.reservationToken = reservationToken;
        this.createdAt = createdAt;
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

    public String getPackageId() { return packageId; }
    public String getRenditionId() { return renditionId; }
    public String getAssetId() { return assetId; }
    public String getSourceVersionId() { return sourceVersionId; }
    public int getSourceVersionNumber() { return sourceVersionNumber; }
    public String getQualityTier() { return qualityTier; }
    public int getSortOrder() { return sortOrder; }
    public String getRefRole() { return refRole; }
    public void setRefRole(String refRole) { this.refRole = refRole; }
    public String getReservationToken() { return reservationToken; }
    public void setReservationToken(String reservationToken) { this.reservationToken = reservationToken; }
    public Instant getCreatedAt() { return createdAt; }
}
