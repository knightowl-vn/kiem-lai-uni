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
        name = "screen_entry_audio_tracks",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uq_screen_audio_track_entry_asset",
                        columnNames = {"screen_entry_id", "audio_media_asset_id"}
                )
        },
        indexes = {
                @Index(
                        name = "idx_screen_audio_track_entry_pub_order",
                        columnList = "screen_entry_id, publication_status, display_order, created_at"
                ),
                @Index(
                        name = "idx_screen_audio_track_media_asset",
                        columnList = "audio_media_asset_id"
                ),
                @Index(
                        name = "idx_screen_audio_track_derived_video",
                        columnList = "derived_from_video_media_asset_id"
                )
        }
)
public class ScreenEntryAudioTrackJpaEntity {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "screen_entry_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String screenEntryId;

    @Column(name = "audio_media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String audioMediaAssetId;

    @Column(name = "track_kind", nullable = false, length = 20)
    private String trackKind;

    @Column(name = "source_origin", length = 30)
    private String sourceOrigin;

    @Column(name = "derived_from_video_media_asset_id", length = 36, columnDefinition = "CHAR(36)")
    private String derivedFromVideoMediaAssetId;

    @Column(name = "derived_from_video_version_number")
    private Integer derivedFromVideoVersionNumber;

    @Column(name = "language_code", nullable = false, length = 16)
    private String languageCode;

    @Column(name = "display_label", nullable = false, length = 100)
    private String displayLabel;

    @Column(name = "access_mode", nullable = false, length = 16)
    private String accessMode;

    @Column(name = "publication_status", nullable = false, length = 20)
    private String publicationStatus;

    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    @Column(name = "revocation_epoch", nullable = false)
    private long revocationEpoch;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    protected ScreenEntryAudioTrackJpaEntity() {
    }

    public ScreenEntryAudioTrackJpaEntity(
            String id,
            String screenEntryId,
            String audioMediaAssetId,
            String trackKind,
            String sourceOrigin,
            String derivedFromVideoMediaAssetId,
            Integer derivedFromVideoVersionNumber,
            String languageCode,
            String displayLabel,
            String accessMode,
            String publicationStatus,
            boolean isDefault,
            int displayOrder,
            long revocationEpoch,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.id = id;
        this.screenEntryId = screenEntryId;
        this.audioMediaAssetId = audioMediaAssetId;
        this.trackKind = trackKind;
        this.sourceOrigin = sourceOrigin;
        this.derivedFromVideoMediaAssetId = derivedFromVideoMediaAssetId;
        this.derivedFromVideoVersionNumber = derivedFromVideoVersionNumber;
        this.languageCode = languageCode;
        this.displayLabel = displayLabel;
        this.accessMode = accessMode;
        this.publicationStatus = publicationStatus;
        this.isDefault = isDefault;
        this.displayOrder = displayOrder;
        this.revocationEpoch = revocationEpoch;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public ScreenEntryAudioTrackJpaEntity(
            String id,
            String screenEntryId,
            String audioMediaAssetId,
            String trackKind,
            String languageCode,
            String displayLabel,
            String accessMode,
            String publicationStatus,
            boolean isDefault,
            int displayOrder,
            long revocationEpoch,
            Instant createdAt,
            Instant updatedAt
    ) {
        this(
                id,
                screenEntryId,
                audioMediaAssetId,
                trackKind,
                null,
                null,
                null,
                languageCode,
                displayLabel,
                accessMode,
                publicationStatus,
                isDefault,
                displayOrder,
                revocationEpoch,
                createdAt,
                updatedAt
        );
    }

    public String getId() {
        return id;
    }

    public String getScreenEntryId() {
        return screenEntryId;
    }

    public String getAudioMediaAssetId() {
        return audioMediaAssetId;
    }

    public String getTrackKind() {
        return trackKind;
    }

    public String getSourceOrigin() {
        return sourceOrigin;
    }

    public String getDerivedFromVideoMediaAssetId() {
        return derivedFromVideoMediaAssetId;
    }

    public Integer getDerivedFromVideoVersionNumber() {
        return derivedFromVideoVersionNumber;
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

    public long getRevocationEpoch() {
        return revocationEpoch;
    }

    public void setRevocationEpoch(long revocationEpoch) {
        this.revocationEpoch = revocationEpoch;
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
