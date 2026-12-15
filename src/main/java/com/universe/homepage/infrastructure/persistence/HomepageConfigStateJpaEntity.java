package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

@Entity
@Table(name = "homepage_config_state")
public class HomepageConfigStateJpaEntity {

    @Id
    @Column(name = "config_key", nullable = false, length = 32)
    private String configKey;

    @Column(name = "published_revision_id", length = 36, columnDefinition = "CHAR(36)")
    private String publishedRevisionId;

    @Column(name = "draft_revision_id", length = 36, columnDefinition = "CHAR(36)")
    private String draftRevisionId;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "updated_by_user_id", length = 36, columnDefinition = "CHAR(36)")
    private String updatedByUserId;

    public HomepageConfigStateJpaEntity() {
    }

    public String getConfigKey() { return configKey; }
    public void setConfigKey(String configKey) { this.configKey = configKey; }

    public String getPublishedRevisionId() { return publishedRevisionId; }
    public void setPublishedRevisionId(String publishedRevisionId) { this.publishedRevisionId = publishedRevisionId; }

    public String getDraftRevisionId() { return draftRevisionId; }
    public void setDraftRevisionId(String draftRevisionId) { this.draftRevisionId = draftRevisionId; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public String getUpdatedByUserId() { return updatedByUserId; }
    public void setUpdatedByUserId(String updatedByUserId) { this.updatedByUserId = updatedByUserId; }
}
