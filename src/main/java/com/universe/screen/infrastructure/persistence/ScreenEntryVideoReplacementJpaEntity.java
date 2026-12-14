package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;

import java.time.Instant;

/**
 * JPA entity mapping {@code screen_entry_video_replacements}.
 *
 * <p>The MySQL stored generated column {@code active_candidate_flag} is intentionally NOT
 * mapped as a mutable persistence field; it is derived exclusively by the database.
 */
@Entity
@Table(
        name = "screen_entry_video_replacements",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_screen_vid_repl_entry_idemp", columnNames = {"screen_entry_id", "idempotency_key"}),
                @UniqueConstraint(name = "uq_screen_vid_repl_cand_video", columnNames = {"candidate_video_media_asset_id"}),
                @UniqueConstraint(name = "uq_screen_vid_repl_cand_orig_audio", columnNames = {"candidate_original_audio_media_asset_id"}),
                @UniqueConstraint(name = "uq_screen_vid_repl_cand_dub_audio", columnNames = {"candidate_dubbed_audio_media_asset_id"}),
                @UniqueConstraint(name = "uq_screen_vid_repl_packaging_job", columnNames = {"packaging_job_id"})
        },
        indexes = {
                @Index(name = "idx_screen_vid_repl_entry_status_updated", columnList = "screen_entry_id, status, updated_at"),
                @Index(name = "idx_screen_vid_repl_supersedes", columnList = "supersedes_replacement_id")
        }
)
public class ScreenEntryVideoReplacementJpaEntity {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "screen_entry_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String screenEntryId;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Column(name = "request_semantic_fingerprint_sha256", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String requestSemanticFingerprintSha256;

    @Column(name = "supersedes_replacement_id", length = 36, columnDefinition = "CHAR(36)")
    private String supersedesReplacementId;

    @Column(name = "candidate_generation", nullable = false)
    private long candidateGeneration;

    @Column(name = "preparation_owner_id", length = 100)
    private String preparationOwnerId;

    @Column(name = "preparation_lease_expires_at")
    private Instant preparationLeaseExpiresAt;

    @Column(name = "preparation_attempt", nullable = false)
    private long preparationAttempt;

    @Column(name = "base_live_video_media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String baseLiveVideoMediaAssetId;

    @Column(name = "base_live_video_version_number", nullable = false)
    private int baseLiveVideoVersionNumber;

    @Column(name = "candidate_video_media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String candidateVideoMediaAssetId;

    @Column(name = "candidate_video_version_number")
    private Integer candidateVideoVersionNumber;

    @Column(name = "candidate_video_relative_path", nullable = false, length = 500)
    private String candidateVideoRelativePath;

    @Column(name = "candidate_video_source_size_bytes", nullable = false)
    private long candidateVideoSourceSizeBytes;

    @Column(name = "candidate_video_source_mtime_epoch_ms", nullable = false)
    private long candidateVideoSourceMtimeEpochMs;

    @Column(name = "candidate_video_source_mtime_subms_nanos", nullable = false)
    private int candidateVideoSourceMtimeSubmsNanos;

    @Column(name = "candidate_video_source_file_key", length = 255)
    private String candidateVideoSourceFileKey;

    @Column(name = "candidate_video_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String candidateVideoSha256;

    @Column(name = "candidate_video_duration_seconds")
    private Long candidateVideoDurationSeconds;

    @Column(name = "requested_renditions", updatable = false, length = 32)
    private String requestedRenditions;

    @Column(name = "candidate_original_audio_media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String candidateOriginalAudioMediaAssetId;

    @Column(name = "candidate_original_audio_version_number")
    private Integer candidateOriginalAudioVersionNumber;

    @Column(name = "candidate_original_audio_language", nullable = false, length = 16)
    private String candidateOriginalAudioLanguage;

    @Column(name = "candidate_original_audio_label", nullable = false, length = 100)
    private String candidateOriginalAudioLabel;

    @Column(name = "candidate_dubbed_audio_media_asset_id", length = 36, columnDefinition = "CHAR(36)")
    private String candidateDubbedAudioMediaAssetId;

    @Column(name = "candidate_dubbed_audio_version_number")
    private Integer candidateDubbedAudioVersionNumber;

    @Column(name = "candidate_dubbed_audio_relative_path", length = 500)
    private String candidateDubbedAudioRelativePath;

    @Column(name = "candidate_dubbed_audio_source_size_bytes")
    private Long candidateDubbedAudioSourceSizeBytes;

    @Column(name = "candidate_dubbed_audio_source_mtime_epoch_ms")
    private Long candidateDubbedAudioSourceMtimeEpochMs;

    @Column(name = "candidate_dubbed_audio_source_mtime_subms_nanos")
    private Integer candidateDubbedAudioSourceMtimeSubmsNanos;

    @Column(name = "candidate_dubbed_audio_source_file_key", length = 255)
    private String candidateDubbedAudioSourceFileKey;

    @Column(name = "candidate_dubbed_audio_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String candidateDubbedAudioSha256;

    @Column(name = "candidate_dubbed_audio_language", length = 16)
    private String candidateDubbedAudioLanguage;

    @Column(name = "candidate_dubbed_audio_label", length = 100)
    private String candidateDubbedAudioLabel;

    @Column(name = "optional_dub_status", nullable = false, length = 20)
    private String optionalDubStatus;

    @Column(name = "dub_failure_reason", length = 1000)
    private String dubFailureReason;

    @Column(name = "archive_superseded_original_audio", nullable = false)
    private boolean archiveSupersededOriginalAudio;

    @Column(name = "update_duration_on_cutover", nullable = false)
    private boolean updateDurationOnCutover;

    @Column(name = "packaging_job_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String packagingJobId;

    @Column(name = "packaging_job_created_at")
    private Instant packagingJobCreatedAt;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "failure_code", length = 64)
    private String failureCode;

    @Column(name = "failure_reason", length = 1000)
    private String failureReason;

    @Column(name = "initiated_by_principal_id", length = 100)
    private String initiatedByPrincipalId;

    @Column(name = "confirmed_by_principal_id", length = 100)
    private String confirmedByPrincipalId;

    @Column(name = "cancelled_by_principal_id", length = 100)
    private String cancelledByPrincipalId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "ready_at")
    private Instant readyAt;

    @Column(name = "cutover_at")
    private Instant cutoverAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "failed_at")
    private Instant failedAt;

    @Column(name = "superseded_at")
    private Instant supersededAt;

    @Version
    @Column(name = "persistence_version", nullable = false)
    private long persistenceVersion;

    protected ScreenEntryVideoReplacementJpaEntity() {
    }

    public ScreenEntryVideoReplacementJpaEntity(
            String id,
            String screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            String supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            long preparationAttempt,
            String baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            String candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            String candidateVideoSha256,
            Long candidateVideoDurationSeconds,
            String requestedRenditions,
            String candidateOriginalAudioMediaAssetId,
            Integer candidateOriginalAudioVersionNumber,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            String candidateDubbedAudioMediaAssetId,
            Integer candidateDubbedAudioVersionNumber,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioSha256,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            String optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            String packagingJobId,
            Instant packagingJobCreatedAt,
            String status,
            String failureCode,
            String failureReason,
            String initiatedByPrincipalId,
            String confirmedByPrincipalId,
            String cancelledByPrincipalId,
            Instant createdAt,
            Instant updatedAt,
            Instant readyAt,
            Instant cutoverAt,
            Instant cancelledAt,
            Instant failedAt,
            Instant supersededAt
    ) {
        this.id = id;
        this.screenEntryId = screenEntryId;
        this.idempotencyKey = idempotencyKey;
        this.requestSemanticFingerprintSha256 = requestSemanticFingerprintSha256;
        this.supersedesReplacementId = supersedesReplacementId;
        this.candidateGeneration = candidateGeneration;
        this.preparationOwnerId = preparationOwnerId;
        this.preparationLeaseExpiresAt = preparationLeaseExpiresAt;
        this.preparationAttempt = preparationAttempt;
        this.baseLiveVideoMediaAssetId = baseLiveVideoMediaAssetId;
        this.baseLiveVideoVersionNumber = baseLiveVideoVersionNumber;
        this.candidateVideoMediaAssetId = candidateVideoMediaAssetId;
        this.candidateVideoVersionNumber = candidateVideoVersionNumber;
        this.candidateVideoRelativePath = candidateVideoRelativePath;
        this.candidateVideoSourceSizeBytes = candidateVideoSourceSizeBytes;
        this.candidateVideoSourceMtimeEpochMs = candidateVideoSourceMtimeEpochMs;
        this.candidateVideoSourceMtimeSubmsNanos = candidateVideoSourceMtimeSubmsNanos;
        this.candidateVideoSourceFileKey = candidateVideoSourceFileKey;
        this.candidateVideoSha256 = candidateVideoSha256;
        this.candidateVideoDurationSeconds = candidateVideoDurationSeconds;
        this.requestedRenditions = requestedRenditions;
        this.candidateOriginalAudioMediaAssetId = candidateOriginalAudioMediaAssetId;
        this.candidateOriginalAudioVersionNumber = candidateOriginalAudioVersionNumber;
        this.candidateOriginalAudioLanguage = candidateOriginalAudioLanguage;
        this.candidateOriginalAudioLabel = candidateOriginalAudioLabel;
        this.candidateDubbedAudioMediaAssetId = candidateDubbedAudioMediaAssetId;
        this.candidateDubbedAudioVersionNumber = candidateDubbedAudioVersionNumber;
        this.candidateDubbedAudioRelativePath = candidateDubbedAudioRelativePath;
        this.candidateDubbedAudioSourceSizeBytes = candidateDubbedAudioSourceSizeBytes;
        this.candidateDubbedAudioSourceMtimeEpochMs = candidateDubbedAudioSourceMtimeEpochMs;
        this.candidateDubbedAudioSourceMtimeSubmsNanos = candidateDubbedAudioSourceMtimeSubmsNanos;
        this.candidateDubbedAudioSourceFileKey = candidateDubbedAudioSourceFileKey;
        this.candidateDubbedAudioSha256 = candidateDubbedAudioSha256;
        this.candidateDubbedAudioLanguage = candidateDubbedAudioLanguage;
        this.candidateDubbedAudioLabel = candidateDubbedAudioLabel;
        this.optionalDubStatus = optionalDubStatus;
        this.dubFailureReason = dubFailureReason;
        this.archiveSupersededOriginalAudio = archiveSupersededOriginalAudio;
        this.updateDurationOnCutover = updateDurationOnCutover;
        this.packagingJobId = packagingJobId;
        this.packagingJobCreatedAt = packagingJobCreatedAt;
        this.status = status;
        this.failureCode = failureCode;
        this.failureReason = failureReason;
        this.initiatedByPrincipalId = initiatedByPrincipalId;
        this.confirmedByPrincipalId = confirmedByPrincipalId;
        this.cancelledByPrincipalId = cancelledByPrincipalId;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.readyAt = readyAt;
        this.cutoverAt = cutoverAt;
        this.cancelledAt = cancelledAt;
        this.failedAt = failedAt;
        this.supersededAt = supersededAt;
    }

    public String getId() { return id; }
    public String getScreenEntryId() { return screenEntryId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestSemanticFingerprintSha256() { return requestSemanticFingerprintSha256; }
    public String getSupersedesReplacementId() { return supersedesReplacementId; }
    public long getCandidateGeneration() { return candidateGeneration; }
    public String getPreparationOwnerId() { return preparationOwnerId; }
    public void setPreparationOwnerId(String preparationOwnerId) { this.preparationOwnerId = preparationOwnerId; }
    public Instant getPreparationLeaseExpiresAt() { return preparationLeaseExpiresAt; }
    public void setPreparationLeaseExpiresAt(Instant preparationLeaseExpiresAt) { this.preparationLeaseExpiresAt = preparationLeaseExpiresAt; }
    public long getPreparationAttempt() { return preparationAttempt; }
    public void setPreparationAttempt(long preparationAttempt) { this.preparationAttempt = preparationAttempt; }
    public String getBaseLiveVideoMediaAssetId() { return baseLiveVideoMediaAssetId; }
    public int getBaseLiveVideoVersionNumber() { return baseLiveVideoVersionNumber; }
    public String getCandidateVideoMediaAssetId() { return candidateVideoMediaAssetId; }
    public Integer getCandidateVideoVersionNumber() { return candidateVideoVersionNumber; }
    public void setCandidateVideoVersionNumber(Integer candidateVideoVersionNumber) { this.candidateVideoVersionNumber = candidateVideoVersionNumber; }
    public String getCandidateVideoRelativePath() { return candidateVideoRelativePath; }
    public long getCandidateVideoSourceSizeBytes() { return candidateVideoSourceSizeBytes; }
    public long getCandidateVideoSourceMtimeEpochMs() { return candidateVideoSourceMtimeEpochMs; }
    public int getCandidateVideoSourceMtimeSubmsNanos() { return candidateVideoSourceMtimeSubmsNanos; }
    public String getCandidateVideoSourceFileKey() { return candidateVideoSourceFileKey; }
    public String getCandidateVideoSha256() { return candidateVideoSha256; }
    public void setCandidateVideoSha256(String candidateVideoSha256) { this.candidateVideoSha256 = candidateVideoSha256; }
    public Long getCandidateVideoDurationSeconds() { return candidateVideoDurationSeconds; }
    public void setCandidateVideoDurationSeconds(Long candidateVideoDurationSeconds) { this.candidateVideoDurationSeconds = candidateVideoDurationSeconds; }
    public String getRequestedRenditions() { return requestedRenditions; }
    public String getCandidateOriginalAudioMediaAssetId() { return candidateOriginalAudioMediaAssetId; }
    public Integer getCandidateOriginalAudioVersionNumber() { return candidateOriginalAudioVersionNumber; }
    public void setCandidateOriginalAudioVersionNumber(Integer candidateOriginalAudioVersionNumber) { this.candidateOriginalAudioVersionNumber = candidateOriginalAudioVersionNumber; }
    public String getCandidateOriginalAudioLanguage() { return candidateOriginalAudioLanguage; }
    public String getCandidateOriginalAudioLabel() { return candidateOriginalAudioLabel; }
    public String getCandidateDubbedAudioMediaAssetId() { return candidateDubbedAudioMediaAssetId; }
    public Integer getCandidateDubbedAudioVersionNumber() { return candidateDubbedAudioVersionNumber; }
    public void setCandidateDubbedAudioVersionNumber(Integer candidateDubbedAudioVersionNumber) { this.candidateDubbedAudioVersionNumber = candidateDubbedAudioVersionNumber; }
    public String getCandidateDubbedAudioRelativePath() { return candidateDubbedAudioRelativePath; }
    public Long getCandidateDubbedAudioSourceSizeBytes() { return candidateDubbedAudioSourceSizeBytes; }
    public Long getCandidateDubbedAudioSourceMtimeEpochMs() { return candidateDubbedAudioSourceMtimeEpochMs; }
    public Integer getCandidateDubbedAudioSourceMtimeSubmsNanos() { return candidateDubbedAudioSourceMtimeSubmsNanos; }
    public String getCandidateDubbedAudioSourceFileKey() { return candidateDubbedAudioSourceFileKey; }
    public String getCandidateDubbedAudioSha256() { return candidateDubbedAudioSha256; }
    public void setCandidateDubbedAudioSha256(String candidateDubbedAudioSha256) { this.candidateDubbedAudioSha256 = candidateDubbedAudioSha256; }
    public String getCandidateDubbedAudioLanguage() { return candidateDubbedAudioLanguage; }
    public String getCandidateDubbedAudioLabel() { return candidateDubbedAudioLabel; }
    public String getOptionalDubStatus() { return optionalDubStatus; }
    public void setOptionalDubStatus(String optionalDubStatus) { this.optionalDubStatus = optionalDubStatus; }
    public String getDubFailureReason() { return dubFailureReason; }
    public void setDubFailureReason(String dubFailureReason) { this.dubFailureReason = dubFailureReason; }
    public boolean isArchiveSupersededOriginalAudio() { return archiveSupersededOriginalAudio; }
    public boolean isUpdateDurationOnCutover() { return updateDurationOnCutover; }
    public String getPackagingJobId() { return packagingJobId; }
    public Instant getPackagingJobCreatedAt() { return packagingJobCreatedAt; }
    public void setPackagingJobCreatedAt(Instant packagingJobCreatedAt) { this.packagingJobCreatedAt = packagingJobCreatedAt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public String getInitiatedByPrincipalId() { return initiatedByPrincipalId; }
    public String getConfirmedByPrincipalId() { return confirmedByPrincipalId; }
    public void setConfirmedByPrincipalId(String confirmedByPrincipalId) { this.confirmedByPrincipalId = confirmedByPrincipalId; }
    public String getCancelledByPrincipalId() { return cancelledByPrincipalId; }
    public void setCancelledByPrincipalId(String cancelledByPrincipalId) { this.cancelledByPrincipalId = cancelledByPrincipalId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Instant getReadyAt() { return readyAt; }
    public void setReadyAt(Instant readyAt) { this.readyAt = readyAt; }
    public Instant getCutoverAt() { return cutoverAt; }
    public void setCutoverAt(Instant cutoverAt) { this.cutoverAt = cutoverAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public void setCancelledAt(Instant cancelledAt) { this.cancelledAt = cancelledAt; }
    public Instant getFailedAt() { return failedAt; }
    public void setFailedAt(Instant failedAt) { this.failedAt = failedAt; }
    public Instant getSupersededAt() { return supersededAt; }
    public void setSupersededAt(Instant supersededAt) { this.supersededAt = supersededAt; }
    public long getPersistenceVersion() { return persistenceVersion; }
}
