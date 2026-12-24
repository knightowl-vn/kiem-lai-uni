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
@Table(name = "media_hls_audio_binding_history")
public class MediaHlsAudioBindingHistoryJpaEntity implements Persistable<String> {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "audio_package_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String audioPackageId;

    @Column(name = "from_video_package_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String fromVideoPackageId;

    @Column(name = "to_video_package_id", nullable = false, updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String toVideoPackageId;

    @Column(name = "transition_type", nullable = false, updatable = false, length = 32)
    private String transitionType;

    @Column(name = "job_id", updatable = false, length = 36, columnDefinition = "CHAR(36)")
    private String jobId;

    @Column(name = "transitioned_at", nullable = false, updatable = false)
    private Instant transitionedAt;

    @Transient
    private boolean isNew = true;

    protected MediaHlsAudioBindingHistoryJpaEntity() {
    }

    public MediaHlsAudioBindingHistoryJpaEntity(
            String id,
            String audioPackageId,
            String fromVideoPackageId,
            String toVideoPackageId,
            String transitionType,
            String jobId,
            Instant transitionedAt
    ) {
        this.id = id;
        this.audioPackageId = audioPackageId;
        this.fromVideoPackageId = fromVideoPackageId;
        this.toVideoPackageId = toVideoPackageId;
        this.transitionType = transitionType;
        this.jobId = jobId;
        this.transitionedAt = transitionedAt;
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

    public String getAudioPackageId() {
        return audioPackageId;
    }

    public String getFromVideoPackageId() {
        return fromVideoPackageId;
    }

    public String getToVideoPackageId() {
        return toVideoPackageId;
    }

    public String getTransitionType() {
        return transitionType;
    }

    public String getJobId() {
        return jobId;
    }

    public Instant getTransitionedAt() {
        return transitionedAt;
    }
}
