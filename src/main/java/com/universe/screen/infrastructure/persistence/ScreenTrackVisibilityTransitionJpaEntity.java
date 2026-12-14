package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.time.Instant;

@Entity
@Table(
        name = "screen_track_visibility_transitions",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_screen_track_vis_trans_idemp", columnNames = {"idempotency_key"})
        },
        indexes = {
                @Index(name = "idx_screen_track_vis_trans_track_phase", columnList = "track_id, phase, updated_at"),
                @Index(name = "idx_screen_track_vis_trans_phase_lease", columnList = "phase, lease_expires_at")
        }
)
public class ScreenTrackVisibilityTransitionJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "transition_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String transitionId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 160)
    private String idempotencyKey;

    @Column(name = "title_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String titleId;

    @Column(name = "entry_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String entryId;

    @Column(name = "track_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String trackId;

    @Column(name = "audio_media_asset_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String audioMediaAssetId;

    @Column(name = "source_version_number", nullable = false, updatable = false)
    private int sourceVersionNumber;

    @Column(name = "requested_access_mode", nullable = false, updatable = false, length = 16)
    private String requestedAccessMode;

    @Column(name = "phase", nullable = false, length = 24)
    private String phase;

    @Column(name = "owner_instance_id", length = 120)
    private String ownerInstanceId;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "claim_generation", nullable = false)
    private long claimGeneration = 1L;

    @Column(name = "source_package_id", length = 36, columnDefinition = "CHAR(36)")
    private String sourcePackageId;

    @Column(name = "target_package_uuid", length = 36, columnDefinition = "CHAR(36)")
    private String targetPackageUuid;

    @Column(name = "target_destination", length = 20)
    private String targetDestination;

    @Column(name = "target_base_prefix", length = 500)
    private String targetBasePrefix;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(name = "recovery_note", length = 500)
    private String recoveryNote;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    @Transient
    private boolean isNew = true;

    protected ScreenTrackVisibilityTransitionJpaEntity() {
    }

    public ScreenTrackVisibilityTransitionJpaEntity(
            String transitionId,
            String idempotencyKey,
            String titleId,
            String entryId,
            String trackId,
            String audioMediaAssetId,
            int sourceVersionNumber,
            String requestedAccessMode,
            String phase,
            String ownerInstanceId,
            Instant leaseExpiresAt,
            String sourcePackageId,
            String targetDestination,
            Instant now
    ) {
        this.transitionId = transitionId;
        this.idempotencyKey = idempotencyKey;
        this.titleId = titleId;
        this.entryId = entryId;
        this.trackId = trackId;
        this.audioMediaAssetId = audioMediaAssetId;
        this.sourceVersionNumber = sourceVersionNumber;
        this.requestedAccessMode = requestedAccessMode;
        this.phase = phase;
        this.ownerInstanceId = ownerInstanceId;
        this.leaseExpiresAt = leaseExpiresAt;
        this.claimGeneration = 1L;
        this.sourcePackageId = sourcePackageId;
        this.targetDestination = targetDestination;
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public String getId() {
        return transitionId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public String getTransitionId() {
        return transitionId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getTitleId() {
        return titleId;
    }

    public String getEntryId() {
        return entryId;
    }

    public String getTrackId() {
        return trackId;
    }

    public String getAudioMediaAssetId() {
        return audioMediaAssetId;
    }

    public int getSourceVersionNumber() {
        return sourceVersionNumber;
    }

    public String getRequestedAccessMode() {
        return requestedAccessMode;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(String phase) {
        this.phase = phase;
    }

    public String getOwnerInstanceId() {
        return ownerInstanceId;
    }

    public void setOwnerInstanceId(String ownerInstanceId) {
        this.ownerInstanceId = ownerInstanceId;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public long getClaimGeneration() {
        return claimGeneration;
    }

    public void setClaimGeneration(long claimGeneration) {
        this.claimGeneration = claimGeneration;
    }

    public String getSourcePackageId() {
        return sourcePackageId;
    }

    public void setSourcePackageId(String sourcePackageId) {
        this.sourcePackageId = sourcePackageId;
    }

    public String getTargetPackageUuid() {
        return targetPackageUuid;
    }

    public void setTargetPackageUuid(String targetPackageUuid) {
        this.targetPackageUuid = targetPackageUuid;
    }

    public String getTargetDestination() {
        return targetDestination;
    }

    public void setTargetDestination(String targetDestination) {
        this.targetDestination = targetDestination;
    }

    public String getTargetBasePrefix() {
        return targetBasePrefix;
    }

    public void setTargetBasePrefix(String targetBasePrefix) {
        this.targetBasePrefix = targetBasePrefix;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getRecoveryNote() {
        return recoveryNote;
    }

    public void setRecoveryNote(String recoveryNote) {
        this.recoveryNote = recoveryNote;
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
}
