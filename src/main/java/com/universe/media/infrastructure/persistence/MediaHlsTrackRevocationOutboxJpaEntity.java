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
@Table(name = "media_hls_track_revocation_outbox")
public class MediaHlsTrackRevocationOutboxJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "event_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String eventId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 160)
    private String idempotencyKey;

    @Column(name = "scope_type", nullable = false, updatable = false, length = 24)
    private String scopeType;

    @Column(name = "scope_key", nullable = false, updatable = false, length = 160)
    private String scopeKey;

    @Column(name = "scope_sequence", nullable = false, updatable = false)
    private long scopeSequence;

    @Column(name = "revoked_before_epoch", nullable = false, updatable = false)
    private long revokedBeforeEpoch;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    @Transient
    private boolean isNew = true;

    protected MediaHlsTrackRevocationOutboxJpaEntity() {
    }

    public MediaHlsTrackRevocationOutboxJpaEntity(
            String eventId,
            String idempotencyKey,
            String scopeType,
            String scopeKey,
            long scopeSequence,
            long revokedBeforeEpoch,
            Instant now
    ) {
        this.eventId = eventId;
        this.idempotencyKey = idempotencyKey;
        this.scopeType = scopeType;
        this.scopeKey = scopeKey;
        this.scopeSequence = scopeSequence;
        this.revokedBeforeEpoch = revokedBeforeEpoch;
        this.status = "PENDING";
        this.attemptCount = 0;
        this.nextAttemptAt = now;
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
        return eventId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public String getEventId() {
        return eventId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getScopeType() {
        return scopeType;
    }

    public String getScopeKey() {
        return scopeKey;
    }

    public long getScopeSequence() {
        return scopeSequence;
    }

    public long getRevokedBeforeEpoch() {
        return revokedBeforeEpoch;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public void setAttemptCount(int attemptCount) {
        this.attemptCount = attemptCount;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public void setAcknowledgedAt(Instant acknowledgedAt) {
        this.acknowledgedAt = acknowledgedAt;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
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
