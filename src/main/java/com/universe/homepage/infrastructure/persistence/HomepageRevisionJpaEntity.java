package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

@Entity
@Table(name = "homepage_revisions")
public class HomepageRevisionJpaEntity {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "revision_number", nullable = false)
    private int revisionNumber;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "schema_version", nullable = false)
    private int schemaVersion;

    @Column(name = "payload_json", nullable = false, columnDefinition = "LONGTEXT")
    private String payloadJson;

    @Column(name = "change_note", length = 140)
    private String changeNote;

    @Column(name = "source_revision_id", length = 36, columnDefinition = "CHAR(36)")
    private String sourceRevisionId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "created_by_user_id", length = 36, columnDefinition = "CHAR(36)")
    private String createdByUserId;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "published_by_user_id", length = 36, columnDefinition = "CHAR(36)")
    private String publishedByUserId;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    public HomepageRevisionJpaEntity() {
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public int getRevisionNumber() { return revisionNumber; }
    public void setRevisionNumber(int revisionNumber) { this.revisionNumber = revisionNumber; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }

    public String getPayloadJson() { return payloadJson; }
    public void setPayloadJson(String payloadJson) { this.payloadJson = payloadJson; }

    public String getChangeNote() { return changeNote; }
    public void setChangeNote(String changeNote) { this.changeNote = changeNote; }

    public String getSourceRevisionId() { return sourceRevisionId; }
    public void setSourceRevisionId(String sourceRevisionId) { this.sourceRevisionId = sourceRevisionId; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(String createdByUserId) { this.createdByUserId = createdByUserId; }

    public Instant getPublishedAt() { return publishedAt; }
    public void setPublishedAt(Instant publishedAt) { this.publishedAt = publishedAt; }

    public String getPublishedByUserId() { return publishedByUserId; }
    public void setPublishedByUserId(String publishedByUserId) { this.publishedByUserId = publishedByUserId; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }
}
