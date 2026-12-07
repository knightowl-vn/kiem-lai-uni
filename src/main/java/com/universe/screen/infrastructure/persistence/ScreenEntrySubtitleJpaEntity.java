package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;

import java.time.Instant;

@Entity
@Table(
        name = "screen_entry_subtitles",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uq_screen_subtitle_entry_asset",
                        columnNames = {"screen_entry_id", "subtitle_media_asset_id"}
                )
        },
        indexes = {
                @Index(
                        name = "idx_screen_subtitle_entry_pub_order",
                        columnList = "screen_entry_id, publication_status, display_order, created_at"
                )
        }
)
public class ScreenEntrySubtitleJpaEntity {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "screen_entry_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String screenEntryId;

    @Column(name = "subtitle_media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String subtitleMediaAssetId;

    @Column(name = "language_code", nullable = false, length = 16)
    private String languageCode;

    @Column(name = "display_label", nullable = false, length = 100)
    private String displayLabel;

    @Column(name = "format", nullable = false, length = 16)
    private String format;

    @Column(name = "access_mode", nullable = false, length = 16)
    private String accessMode;

    @Column(name = "publication_status", nullable = false, length = 20)
    private String publicationStatus;

    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    protected ScreenEntrySubtitleJpaEntity() {
    }

    public ScreenEntrySubtitleJpaEntity(
            String id,
            String screenEntryId,
            String subtitleMediaAssetId,
            String languageCode,
            String displayLabel,
            String format,
            String accessMode,
            String publicationStatus,
            boolean isDefault,
            int displayOrder,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.screenEntryId = screenEntryId;
        this.subtitleMediaAssetId = subtitleMediaAssetId;
        this.languageCode = languageCode;
        this.displayLabel = displayLabel;
        this.format = format;
        this.accessMode = accessMode;
        this.publicationStatus = publicationStatus;
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public String getId() {
        return id;
    }

    public String getScreenEntryId() {
        return screenEntryId;
    }

    public String getSubtitleMediaAssetId() {
        return subtitleMediaAssetId;
    }

    public void setSubtitleMediaAssetId(String subtitleMediaAssetId) {
        this.subtitleMediaAssetId = subtitleMediaAssetId;
    }

    public String getLanguageCode() {
        return languageCode;
    }

    public String getDisplayLabel() {
        return displayLabel;
    }

    public void setDisplayLabel(String displayLabel) {
        this.displayLabel = displayLabel;
    }

    public String getFormat() {
        return format;
    }

    public String getAccessMode() {
        return accessMode;
    }

    public void setAccessMode(String accessMode) {
        this.accessMode = accessMode;
    }

    public String getPublicationStatus() {
        return publicationStatus;
    }

    public void setPublicationStatus(String publicationStatus) {
        this.publicationStatus = publicationStatus;
    }

    public boolean isDefault() {
        return isDefault;
    }

    public void setDefault(boolean aDefault) {
        isDefault = aDefault;
    }

    public int getDisplayOrder() {
        return displayOrder;
    }

    public void setDisplayOrder(int displayOrder) {
        this.displayOrder = displayOrder;
    }

    public Instant getCreatedAt() {
        return createdAt;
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
