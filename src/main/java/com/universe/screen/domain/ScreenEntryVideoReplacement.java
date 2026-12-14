package com.universe.screen.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain aggregate root representing a durable staged published-video replacement
 * operation owned by the Screen bounded context.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Zero framework, persistence, or foreign Media imports (scalar UUID references only).</li>
 *   <li>Preallocated immutable candidate role UUIDs ({@code candidateVideoMediaAssetId},
 *       {@code candidateOriginalAudioMediaAssetId}, optional {@code candidateDubbedAudioMediaAssetId})
 *       and durable {@code packagingJobId} committed at {@code STAGED} reservation.</li>
 *   <li>Terminal states ({@code CUTOVER_COMMITTED}, {@code CANCELLED}, {@code FAILED},
 *       {@code SUPERSEDED}) are strictly immutable and can never be reopened.</li>
 *   <li>Optional PRIVATE dub must reach a terminal status ({@code NONE}, {@code READY}, or
 *       {@code FAILED}) before {@code READY_FOR_CUTOVER} or {@code CUTOVER_COMMITTED}.</li>
 *   <li>Mandatory PUBLIC original audio has zero bypass flag.</li>
 * </ul>
 */
public final class ScreenEntryVideoReplacement {

    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    public static final int MAX_RELATIVE_PATH_LENGTH = 500;
    public static final int MAX_FAILURE_CODE_LENGTH = 64;
    public static final int MAX_FAILURE_REASON_LENGTH = 1000;

    private final UUID id;
    private final UUID screenEntryId;
    private final String idempotencyKey;
    private final String requestSemanticFingerprintSha256;
    private final UUID supersedesReplacementId;
    private final long candidateGeneration;

    private String preparationOwnerId;
    private Instant preparationLeaseExpiresAt;
    private long preparationAttempt;

    private final UUID baseLiveVideoMediaAssetId;
    private final int baseLiveVideoVersionNumber;

    private final UUID candidateVideoMediaAssetId;
    private Integer candidateVideoVersionNumber;
    private final String candidateVideoRelativePath;
    private final long candidateVideoSourceSizeBytes;
    private final long candidateVideoSourceMtimeEpochMs;
    private final int candidateVideoSourceMtimeSubmsNanos;
    private final String candidateVideoSourceFileKey;
    private String candidateVideoSha256;
    private Long candidateVideoDurationSeconds;
    private final String requestedRenditions;

    private final UUID candidateOriginalAudioMediaAssetId;
    private Integer candidateOriginalAudioVersionNumber;
    private final String candidateOriginalAudioLanguage;
    private final String candidateOriginalAudioLabel;

    private final UUID candidateDubbedAudioMediaAssetId;
    private Integer candidateDubbedAudioVersionNumber;
    private final String candidateDubbedAudioRelativePath;
    private final Long candidateDubbedAudioSourceSizeBytes;
    private final Long candidateDubbedAudioSourceMtimeEpochMs;
    private final Integer candidateDubbedAudioSourceMtimeSubmsNanos;
    private final String candidateDubbedAudioSourceFileKey;
    private String candidateDubbedAudioSha256;
    private final String candidateDubbedAudioLanguage;
    private final String candidateDubbedAudioLabel;
    private ScreenVideoReplacementOptionalDubStatus optionalDubStatus;
    private String dubFailureReason;

    private final boolean archiveSupersededOriginalAudio;
    private final boolean updateDurationOnCutover;

    private final UUID packagingJobId;
    private Instant packagingJobCreatedAt;

    private ScreenVideoReplacementStatus status;
    private String failureCode;
    private String failureReason;

    private final String initiatedByPrincipalId;
    private String confirmedByPrincipalId;
    private String cancelledByPrincipalId;
    private final Instant createdAt;
    private Instant updatedAt;
    private Instant readyAt;
    private Instant cutoverAt;
    private Instant cancelledAt;
    private Instant failedAt;
    private Instant supersededAt;
    private final long persistenceVersion;

    private ScreenEntryVideoReplacement(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            long preparationAttempt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            String candidateVideoSha256,
            Long candidateVideoDurationSeconds,
            String requestedRenditions,
            UUID candidateOriginalAudioMediaAssetId,
            Integer candidateOriginalAudioVersionNumber,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            Integer candidateDubbedAudioVersionNumber,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioSha256,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            ScreenVideoReplacementOptionalDubStatus optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            Instant packagingJobCreatedAt,
            ScreenVideoReplacementStatus status,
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
            Instant supersededAt,
            long persistenceVersion
    ) {
        this.id = Objects.requireNonNull(id, "id cannot be null.");
        this.screenEntryId = Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        this.idempotencyKey = validateIdempotencyKey(idempotencyKey);
        this.requestSemanticFingerprintSha256 = validateSha256(
                requestSemanticFingerprintSha256, "requestSemanticFingerprintSha256"
        );
        this.supersedesReplacementId = supersedesReplacementId;
        if (candidateGeneration < 1) {
            throw new IllegalArgumentException("candidateGeneration must be >= 1: " + candidateGeneration);
        }
        this.candidateGeneration = candidateGeneration;
        this.preparationOwnerId = normalizeNullable(preparationOwnerId, 100);
        this.preparationLeaseExpiresAt = preparationLeaseExpiresAt;
        if (preparationAttempt < 1) {
            throw new IllegalArgumentException("preparationAttempt must be >= 1: " + preparationAttempt);
        }
        this.preparationAttempt = preparationAttempt;

        this.baseLiveVideoMediaAssetId = Objects.requireNonNull(
                baseLiveVideoMediaAssetId, "baseLiveVideoMediaAssetId cannot be null."
        );
        if (baseLiveVideoVersionNumber < 1) {
            throw new IllegalArgumentException("baseLiveVideoVersionNumber must be >= 1.");
        }
        this.baseLiveVideoVersionNumber = baseLiveVideoVersionNumber;

        this.candidateVideoMediaAssetId = Objects.requireNonNull(
                candidateVideoMediaAssetId, "candidateVideoMediaAssetId cannot be null."
        );
        validateNullableVersion(candidateVideoVersionNumber, "candidateVideoVersionNumber");
        this.candidateVideoVersionNumber = candidateVideoVersionNumber;
        this.candidateVideoRelativePath = validateRelativePath(candidateVideoRelativePath, "candidateVideoRelativePath");
        if (candidateVideoSourceSizeBytes <= 0L) {
            throw new IllegalArgumentException("candidateVideoSourceSizeBytes must be > 0.");
        }
        this.candidateVideoSourceSizeBytes = candidateVideoSourceSizeBytes;
        this.candidateVideoSourceMtimeEpochMs = candidateVideoSourceMtimeEpochMs;
        if (candidateVideoSourceMtimeSubmsNanos < 0 || candidateVideoSourceMtimeSubmsNanos > 999_999) {
            throw new IllegalArgumentException(
                    "candidateVideoSourceMtimeSubmsNanos must be in [0, 999999]: " + candidateVideoSourceMtimeSubmsNanos
            );
        }
        this.candidateVideoSourceMtimeSubmsNanos = candidateVideoSourceMtimeSubmsNanos;
        this.candidateVideoSourceFileKey = normalizeNullable(candidateVideoSourceFileKey, 255);
        this.candidateVideoSha256 = candidateVideoSha256 != null
                ? validateSha256(candidateVideoSha256, "candidateVideoSha256")
                : null;
        if (candidateVideoDurationSeconds != null && candidateVideoDurationSeconds <= 0L) {
            throw new IllegalArgumentException("candidateVideoDurationSeconds must be > 0.");
        }
        this.candidateVideoDurationSeconds = candidateVideoDurationSeconds;
        this.requestedRenditions = ScreenRequestedRenditions.validatePersistedCanonicalCsvOrNull(requestedRenditions);

        this.candidateOriginalAudioMediaAssetId = Objects.requireNonNull(
                candidateOriginalAudioMediaAssetId, "candidateOriginalAudioMediaAssetId cannot be null."
        );
        validateNullableVersion(candidateOriginalAudioVersionNumber, "candidateOriginalAudioVersionNumber");
        this.candidateOriginalAudioVersionNumber = candidateOriginalAudioVersionNumber;
        this.candidateOriginalAudioLanguage = ScreenEntryAudioTrack.normalizeLanguageCode(candidateOriginalAudioLanguage);
        this.candidateOriginalAudioLabel = ScreenEntryAudioTrack.normalizeDisplayLabel(candidateOriginalAudioLabel);

        this.candidateDubbedAudioMediaAssetId = candidateDubbedAudioMediaAssetId;
        validateNullableVersion(candidateDubbedAudioVersionNumber, "candidateDubbedAudioVersionNumber");
        this.candidateDubbedAudioVersionNumber = candidateDubbedAudioVersionNumber;
        this.candidateDubbedAudioRelativePath = candidateDubbedAudioRelativePath != null
                ? validateRelativePath(candidateDubbedAudioRelativePath, "candidateDubbedAudioRelativePath")
                : null;
        this.candidateDubbedAudioSourceSizeBytes = candidateDubbedAudioSourceSizeBytes;
        this.candidateDubbedAudioSourceMtimeEpochMs = candidateDubbedAudioSourceMtimeEpochMs;
        if (candidateDubbedAudioSourceMtimeSubmsNanos != null
                && (candidateDubbedAudioSourceMtimeSubmsNanos < 0 || candidateDubbedAudioSourceMtimeSubmsNanos > 999_999)) {
            throw new IllegalArgumentException(
                    "candidateDubbedAudioSourceMtimeSubmsNanos must be in [0, 999999]: " + candidateDubbedAudioSourceMtimeSubmsNanos
            );
        }
        this.candidateDubbedAudioSourceMtimeSubmsNanos = candidateDubbedAudioSourceMtimeSubmsNanos;
        this.candidateDubbedAudioSourceFileKey = normalizeNullable(candidateDubbedAudioSourceFileKey, 255);
        this.candidateDubbedAudioSha256 = candidateDubbedAudioSha256 != null
                ? validateSha256(candidateDubbedAudioSha256, "candidateDubbedAudioSha256")
                : null;
        this.candidateDubbedAudioLanguage = candidateDubbedAudioLanguage != null
                ? ScreenEntryAudioTrack.normalizeLanguageCode(candidateDubbedAudioLanguage)
                : null;
        this.candidateDubbedAudioLabel = candidateDubbedAudioLabel != null
                ? ScreenEntryAudioTrack.normalizeDisplayLabel(candidateDubbedAudioLabel)
                : null;
        this.optionalDubStatus = Objects.requireNonNull(optionalDubStatus, "optionalDubStatus cannot be null.");
        this.dubFailureReason = truncateNullable(dubFailureReason, MAX_FAILURE_REASON_LENGTH);

        this.archiveSupersededOriginalAudio = archiveSupersededOriginalAudio;
        this.updateDurationOnCutover = updateDurationOnCutover;

        this.packagingJobId = Objects.requireNonNull(packagingJobId, "packagingJobId cannot be null.");
        this.packagingJobCreatedAt = packagingJobCreatedAt;

        this.status = Objects.requireNonNull(status, "status cannot be null.");
        this.failureCode = normalizeNullable(failureCode, MAX_FAILURE_CODE_LENGTH);
        this.failureReason = truncateNullable(failureReason, MAX_FAILURE_REASON_LENGTH);

        this.initiatedByPrincipalId = normalizeNullable(initiatedByPrincipalId, 100);
        this.confirmedByPrincipalId = normalizeNullable(confirmedByPrincipalId, 100);
        this.cancelledByPrincipalId = normalizeNullable(cancelledByPrincipalId, 100);
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
        this.readyAt = readyAt;
        this.cutoverAt = cutoverAt;
        this.cancelledAt = cancelledAt;
        this.failedAt = failedAt;
        this.supersededAt = supersededAt;
        if (persistenceVersion < 0L) {
            throw new IllegalArgumentException("persistenceVersion cannot be negative.");
        }
        this.persistenceVersion = persistenceVersion;

        validateInvariants();
    }

    public static int extractSubmsNanos(Instant instant) {
        if (instant == null) {
            return 0;
        }
        return instant.getNano() % 1_000_000;
    }

    public static Instant reconstructInstant(long epochMs, int submsNanos) {
        if (submsNanos < 0 || submsNanos > 999_999) {
            throw new IllegalArgumentException("submsNanos must be in [0, 999999]: " + submsNanos);
        }
        return Instant.ofEpochMilli(epochMs).plusNanos(submsNanos);
    }

    public static ScreenEntryVideoReplacement stageNew(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            String candidateVideoSourceFileKey,
            Long candidateVideoDurationSeconds,
            UUID candidateOriginalAudioMediaAssetId,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            String initiatedByPrincipalId,
            Instant now
    ) {
        return stageNew(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                0,
                candidateVideoSourceFileKey,
                candidateVideoDurationSeconds,
                candidateOriginalAudioMediaAssetId,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioMediaAssetId != null ? 0 : null,
                candidateDubbedAudioSourceFileKey,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                initiatedByPrincipalId,
                now
        );
    }

    public static ScreenEntryVideoReplacement stageNew(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            Long candidateVideoDurationSeconds,
            UUID candidateOriginalAudioMediaAssetId,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            String initiatedByPrincipalId,
            Instant now
    ) {
        return stageNew(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                candidateVideoSourceMtimeSubmsNanos,
                candidateVideoSourceFileKey,
                candidateVideoDurationSeconds,
                null,
                candidateOriginalAudioMediaAssetId,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioSourceMtimeSubmsNanos,
                candidateDubbedAudioSourceFileKey,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                initiatedByPrincipalId,
                now
        );
    }

    public static ScreenEntryVideoReplacement stageNew(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            Long candidateVideoDurationSeconds,
            String requestedRenditions,
            UUID candidateOriginalAudioMediaAssetId,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            String initiatedByPrincipalId,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        ScreenVideoReplacementOptionalDubStatus initialDubStatus = candidateDubbedAudioMediaAssetId != null
                ? ScreenVideoReplacementOptionalDubStatus.PENDING
                : ScreenVideoReplacementOptionalDubStatus.NONE;
        return new ScreenEntryVideoReplacement(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                1L,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                null,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                candidateVideoSourceMtimeSubmsNanos,
                candidateVideoSourceFileKey,
                null,
                candidateVideoDurationSeconds,
                requestedRenditions,
                candidateOriginalAudioMediaAssetId,
                null,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                null,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioSourceMtimeSubmsNanos,
                candidateDubbedAudioSourceFileKey,
                null,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                initialDubStatus,
                null,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                null,
                ScreenVideoReplacementStatus.STAGED,
                null,
                null,
                initiatedByPrincipalId,
                null,
                null,
                now,
                now,
                null,
                null,
                null,
                null,
                null,
                0L
        );
    }

    public static ScreenEntryVideoReplacement rehydrate(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            long preparationAttempt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            String candidateVideoSourceFileKey,
            String candidateVideoSha256,
            Long candidateVideoDurationSeconds,
            UUID candidateOriginalAudioMediaAssetId,
            Integer candidateOriginalAudioVersionNumber,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            Integer candidateDubbedAudioVersionNumber,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioSha256,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            ScreenVideoReplacementOptionalDubStatus optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            Instant packagingJobCreatedAt,
            ScreenVideoReplacementStatus status,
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
            Instant supersededAt,
            long persistenceVersion
    ) {
        return rehydrate(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                preparationAttempt,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                candidateVideoVersionNumber,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                0,
                candidateVideoSourceFileKey,
                candidateVideoSha256,
                candidateVideoDurationSeconds,
                candidateOriginalAudioMediaAssetId,
                candidateOriginalAudioVersionNumber,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                candidateDubbedAudioVersionNumber,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioMediaAssetId != null ? 0 : null,
                candidateDubbedAudioSourceFileKey,
                candidateDubbedAudioSha256,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                optionalDubStatus,
                dubFailureReason,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                packagingJobCreatedAt,
                status,
                failureCode,
                failureReason,
                initiatedByPrincipalId,
                confirmedByPrincipalId,
                cancelledByPrincipalId,
                createdAt,
                updatedAt,
                readyAt,
                cutoverAt,
                cancelledAt,
                failedAt,
                supersededAt,
                persistenceVersion
        );
    }

    public static ScreenEntryVideoReplacement rehydrate(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            long preparationAttempt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            String candidateVideoSha256,
            Long candidateVideoDurationSeconds,
            UUID candidateOriginalAudioMediaAssetId,
            Integer candidateOriginalAudioVersionNumber,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            Integer candidateDubbedAudioVersionNumber,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioSha256,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            ScreenVideoReplacementOptionalDubStatus optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            Instant packagingJobCreatedAt,
            ScreenVideoReplacementStatus status,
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
            Instant supersededAt,
            long persistenceVersion
    ) {
        return rehydrate(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                preparationAttempt,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                candidateVideoVersionNumber,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                candidateVideoSourceMtimeSubmsNanos,
                candidateVideoSourceFileKey,
                candidateVideoSha256,
                candidateVideoDurationSeconds,
                null,
                candidateOriginalAudioMediaAssetId,
                candidateOriginalAudioVersionNumber,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                candidateDubbedAudioVersionNumber,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioSourceMtimeSubmsNanos,
                candidateDubbedAudioSourceFileKey,
                candidateDubbedAudioSha256,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                optionalDubStatus,
                dubFailureReason,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                packagingJobCreatedAt,
                status,
                failureCode,
                failureReason,
                initiatedByPrincipalId,
                confirmedByPrincipalId,
                cancelledByPrincipalId,
                createdAt,
                updatedAt,
                readyAt,
                cutoverAt,
                cancelledAt,
                failedAt,
                supersededAt,
                persistenceVersion
        );
    }

    public static ScreenEntryVideoReplacement rehydrate(
            UUID id,
            UUID screenEntryId,
            String idempotencyKey,
            String requestSemanticFingerprintSha256,
            UUID supersedesReplacementId,
            long candidateGeneration,
            String preparationOwnerId,
            Instant preparationLeaseExpiresAt,
            long preparationAttempt,
            UUID baseLiveVideoMediaAssetId,
            int baseLiveVideoVersionNumber,
            UUID candidateVideoMediaAssetId,
            Integer candidateVideoVersionNumber,
            String candidateVideoRelativePath,
            long candidateVideoSourceSizeBytes,
            long candidateVideoSourceMtimeEpochMs,
            int candidateVideoSourceMtimeSubmsNanos,
            String candidateVideoSourceFileKey,
            String candidateVideoSha256,
            Long candidateVideoDurationSeconds,
            String requestedRenditions,
            UUID candidateOriginalAudioMediaAssetId,
            Integer candidateOriginalAudioVersionNumber,
            String candidateOriginalAudioLanguage,
            String candidateOriginalAudioLabel,
            UUID candidateDubbedAudioMediaAssetId,
            Integer candidateDubbedAudioVersionNumber,
            String candidateDubbedAudioRelativePath,
            Long candidateDubbedAudioSourceSizeBytes,
            Long candidateDubbedAudioSourceMtimeEpochMs,
            Integer candidateDubbedAudioSourceMtimeSubmsNanos,
            String candidateDubbedAudioSourceFileKey,
            String candidateDubbedAudioSha256,
            String candidateDubbedAudioLanguage,
            String candidateDubbedAudioLabel,
            ScreenVideoReplacementOptionalDubStatus optionalDubStatus,
            String dubFailureReason,
            boolean archiveSupersededOriginalAudio,
            boolean updateDurationOnCutover,
            UUID packagingJobId,
            Instant packagingJobCreatedAt,
            ScreenVideoReplacementStatus status,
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
            Instant supersededAt,
            long persistenceVersion
    ) {
        return new ScreenEntryVideoReplacement(
                id,
                screenEntryId,
                idempotencyKey,
                requestSemanticFingerprintSha256,
                supersedesReplacementId,
                candidateGeneration,
                preparationOwnerId,
                preparationLeaseExpiresAt,
                preparationAttempt,
                baseLiveVideoMediaAssetId,
                baseLiveVideoVersionNumber,
                candidateVideoMediaAssetId,
                candidateVideoVersionNumber,
                candidateVideoRelativePath,
                candidateVideoSourceSizeBytes,
                candidateVideoSourceMtimeEpochMs,
                candidateVideoSourceMtimeSubmsNanos,
                candidateVideoSourceFileKey,
                candidateVideoSha256,
                candidateVideoDurationSeconds,
                requestedRenditions,
                candidateOriginalAudioMediaAssetId,
                candidateOriginalAudioVersionNumber,
                candidateOriginalAudioLanguage,
                candidateOriginalAudioLabel,
                candidateDubbedAudioMediaAssetId,
                candidateDubbedAudioVersionNumber,
                candidateDubbedAudioRelativePath,
                candidateDubbedAudioSourceSizeBytes,
                candidateDubbedAudioSourceMtimeEpochMs,
                candidateDubbedAudioSourceMtimeSubmsNanos,
                candidateDubbedAudioSourceFileKey,
                candidateDubbedAudioSha256,
                candidateDubbedAudioLanguage,
                candidateDubbedAudioLabel,
                optionalDubStatus,
                dubFailureReason,
                archiveSupersededOriginalAudio,
                updateDurationOnCutover,
                packagingJobId,
                packagingJobCreatedAt,
                status,
                failureCode,
                failureReason,
                initiatedByPrincipalId,
                confirmedByPrincipalId,
                cancelledByPrincipalId,
                createdAt,
                updatedAt,
                readyAt,
                cutoverAt,
                cancelledAt,
                failedAt,
                supersededAt,
                persistenceVersion
        );
    }

    public boolean hasOptionalDub() {
        return candidateDubbedAudioMediaAssetId != null;
    }

    public boolean isPreparationLeaseActiveAt(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        return status == ScreenVideoReplacementStatus.STAGED
                && preparationOwnerId != null
                && preparationLeaseExpiresAt != null
                && preparationLeaseExpiresAt.isAfter(now);
    }

    public boolean isOwnedBy(String ownerId, long expectedAttempt) {
        return ownerId != null
                && ownerId.equals(this.preparationOwnerId)
                && this.preparationAttempt == expectedAttempt;
    }

    /**
     * Authoritative lease ownership predicate (R4): requires {@code STAGED} state, matching
     * {@code (ownerId, preparationAttempt)}, AND a strictly unexpired preparation lease at {@code now}.
     */
    public boolean isActiveOwnerAt(String ownerId, long expectedAttempt, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        return isOwnedBy(ownerId, expectedAttempt) && isPreparationLeaseActiveAt(now);
    }

    public void renewPreparationLease(String ownerId, long expectedAttempt, Instant newLeaseExpiresAt, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.STAGED, "renewPreparationLease");
        if (!isActiveOwnerAt(ownerId, expectedAttempt, now)) {
            throw new IllegalStateException("Stale or expired preparation owner cannot renew lease for replacement " + id);
        }
        if (!newLeaseExpiresAt.isAfter(now)) {
            throw new IllegalArgumentException("newLeaseExpiresAt must be strictly after now.");
        }
        this.preparationLeaseExpiresAt = newLeaseExpiresAt;
        touch(now);
    }

    public void takeOverExpiredPreparationLease(String newOwnerId, Instant newLeaseExpiresAt, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.STAGED, "takeOverExpiredPreparationLease");
        if (isPreparationLeaseActiveAt(now)) {
            throw new IllegalStateException("Cannot take over an active unexpired preparation lease for replacement " + id);
        }
        String normalizedOwner = requireNonBlank(newOwnerId, 100, "newOwnerId");
        if (!newLeaseExpiresAt.isAfter(now)) {
            throw new IllegalArgumentException("newLeaseExpiresAt must be strictly after now.");
        }
        this.preparationOwnerId = normalizedOwner;
        this.preparationLeaseExpiresAt = newLeaseExpiresAt;
        this.preparationAttempt++;
        touch(now);
    }

    public void bindCandidatesAndStartPackaging(
            String ownerId,
            long expectedAttempt,
            int videoVersionNumber,
            String videoSha256,
            Long verifiedVideoDurationSeconds,
            int originalAudioVersionNumber,
            Integer dubbedAudioVersionNumber,
            String dubbedAudioSha256,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.STAGED, "bindCandidatesAndStartPackaging");
        if (!isActiveOwnerAt(ownerId, expectedAttempt, now)) {
            throw new IllegalStateException("Stale or expired preparation owner cannot bind candidate assets for replacement " + id);
        }
        if (videoVersionNumber < 1) {
            throw new IllegalArgumentException("videoVersionNumber must be >= 1.");
        }
        if (originalAudioVersionNumber < 1) {
            throw new IllegalArgumentException("originalAudioVersionNumber must be >= 1.");
        }
        String validatedVideoSha = validateSha256(videoSha256, "videoSha256");
        if (verifiedVideoDurationSeconds != null && verifiedVideoDurationSeconds <= 0L) {
            throw new IllegalArgumentException("verifiedVideoDurationSeconds must be > 0.");
        }
        String validatedDubSha = null;
        if (hasOptionalDub()) {
            if (dubbedAudioVersionNumber == null || dubbedAudioVersionNumber < 1) {
                throw new IllegalArgumentException("dubbedAudioVersionNumber must be >= 1 when optional dub is requested.");
            }
            validatedDubSha = validateSha256(dubbedAudioSha256, "dubbedAudioSha256");
        } else if (dubbedAudioVersionNumber != null || dubbedAudioSha256 != null) {
            throw new IllegalArgumentException("Unexpected dub binding values when no optional dub was requested.");
        }

        this.candidateVideoVersionNumber = videoVersionNumber;
        this.candidateVideoSha256 = validatedVideoSha;
        if (verifiedVideoDurationSeconds != null) {
            this.candidateVideoDurationSeconds = verifiedVideoDurationSeconds;
        }
        this.candidateOriginalAudioVersionNumber = originalAudioVersionNumber;
        this.candidateDubbedAudioVersionNumber = dubbedAudioVersionNumber;
        this.candidateDubbedAudioSha256 = validatedDubSha;
        this.preparationOwnerId = null;
        this.preparationLeaseExpiresAt = null;
        this.status = ScreenVideoReplacementStatus.PACKAGING;
        touch(now);
        validateInvariants();
    }

    public void markPackagingJobCreated(Instant jobCreatedAt, Instant now) {
        Objects.requireNonNull(jobCreatedAt, "jobCreatedAt cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != ScreenVideoReplacementStatus.PACKAGING
                && this.status != ScreenVideoReplacementStatus.READY_FOR_CUTOVER) {
            throw new IllegalStateException(
                    "Cannot mark packaging job created while replacement " + id + " is in state " + status
            );
        }
        if (this.packagingJobCreatedAt == null) {
            this.packagingJobCreatedAt = jobCreatedAt;
            touch(now);
        }
    }

    public void recordOptionalDubOutcome(
            ScreenVideoReplacementOptionalDubStatus outcome,
            String reason,
            Instant now
    ) {
        Objects.requireNonNull(outcome, "outcome cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.PACKAGING, "recordOptionalDubOutcome");
        if (!hasOptionalDub()) {
            if (outcome != ScreenVideoReplacementOptionalDubStatus.NONE) {
                throw new IllegalStateException("Cannot record dub outcome " + outcome + " when no optional dub exists.");
            }
            return;
        }
        if (outcome == ScreenVideoReplacementOptionalDubStatus.NONE) {
            throw new IllegalArgumentException("Optional dub outcome cannot be NONE when dub was requested.");
        }
        this.optionalDubStatus = outcome;
        this.dubFailureReason = outcome == ScreenVideoReplacementOptionalDubStatus.FAILED
                ? truncateNullable(reason, MAX_FAILURE_REASON_LENGTH)
                : null;
        touch(now);
        validateInvariants();
    }

    public void markReadyForCutover(
            ScreenVideoReplacementOptionalDubStatus finalDubStatus,
            String dubFailureReason,
            Instant now
    ) {
        Objects.requireNonNull(finalDubStatus, "finalDubStatus cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.PACKAGING, "markReadyForCutover");
        if (this.packagingJobCreatedAt == null) {
            throw new IllegalStateException("Cannot promote replacement " + id + " before packaging job creation is confirmed.");
        }
        if (!finalDubStatus.isTerminal()) {
            throw new IllegalStateException(
                    "Cannot promote replacement " + id + " to READY_FOR_CUTOVER while optional dub is PENDING."
            );
        }
        if (!hasOptionalDub() && finalDubStatus != ScreenVideoReplacementOptionalDubStatus.NONE) {
            throw new IllegalArgumentException("Expected NONE optionalDubStatus when no dub was requested.");
        }
        if (hasOptionalDub() && finalDubStatus == ScreenVideoReplacementOptionalDubStatus.NONE) {
            throw new IllegalArgumentException("Expected READY or FAILED optionalDubStatus when dub was requested.");
        }
        this.optionalDubStatus = finalDubStatus;
        this.dubFailureReason = finalDubStatus == ScreenVideoReplacementOptionalDubStatus.FAILED
                ? truncateNullable(dubFailureReason, MAX_FAILURE_REASON_LENGTH)
                : null;
        this.status = ScreenVideoReplacementStatus.READY_FOR_CUTOVER;
        this.readyAt = now;
        touch(now);
        validateInvariants();
    }

    public void markCutoverCommitted(String confirmedByPrincipalId, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.READY_FOR_CUTOVER, "markCutoverCommitted");
        if (!this.optionalDubStatus.isTerminal()) {
            throw new IllegalStateException("Cannot commit cutover while optional dub is PENDING.");
        }
        this.confirmedByPrincipalId = requireNonBlank(confirmedByPrincipalId, 100, "confirmedByPrincipalId");
        this.status = ScreenVideoReplacementStatus.CUTOVER_COMMITTED;
        this.cutoverAt = now;
        touch(now);
        validateInvariants();
    }

    public void markCancelled(String cancelledByPrincipalId, String reasonCode, String reason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status.isTerminal()) {
            throw new IllegalStateException(
                    "Cannot cancel replacement " + id + " because it is already terminal (" + status + ")."
            );
        }
        this.cancelledByPrincipalId = normalizeNullable(cancelledByPrincipalId, 100);
        this.failureCode = normalizeNullable(reasonCode, MAX_FAILURE_CODE_LENGTH);
        this.failureReason = truncateNullable(reason, MAX_FAILURE_REASON_LENGTH);
        this.preparationOwnerId = null;
        this.preparationLeaseExpiresAt = null;
        this.status = ScreenVideoReplacementStatus.CANCELLED;
        this.cancelledAt = now;
        touch(now);
        validateInvariants();
    }

    public void markFailed(String failureCode, String failureReason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status != ScreenVideoReplacementStatus.STAGED
                && this.status != ScreenVideoReplacementStatus.PACKAGING) {
            throw new IllegalStateException(
                    "Cannot mark replacement " + id + " FAILED from state " + status + "."
            );
        }
        this.failureCode = requireNonBlank(failureCode, MAX_FAILURE_CODE_LENGTH, "failureCode");
        this.failureReason = truncateNullable(failureReason, MAX_FAILURE_REASON_LENGTH);
        this.preparationOwnerId = null;
        this.preparationLeaseExpiresAt = null;
        this.status = ScreenVideoReplacementStatus.FAILED;
        this.failedAt = now;
        touch(now);
        validateInvariants();
    }

    public void markFailedByOwner(
            String ownerId,
            long expectedAttempt,
            String failureCode,
            String failureReason,
            Instant now
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        requireStatus(ScreenVideoReplacementStatus.STAGED, "markFailedByOwner");
        if (!isActiveOwnerAt(ownerId, expectedAttempt, now)) {
            throw new IllegalStateException("Stale or expired preparation owner cannot fail replacement " + id);
        }
        markFailed(failureCode, failureReason, now);
    }

    public void markSuperseded(String failureCode, String failureReason, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (this.status.isTerminal()) {
            throw new IllegalStateException(
                    "Cannot supersede terminal replacement " + id + " (" + status + ")."
            );
        }
        this.failureCode = normalizeNullable(failureCode, MAX_FAILURE_CODE_LENGTH);
        this.failureReason = truncateNullable(failureReason, MAX_FAILURE_REASON_LENGTH);
        this.preparationOwnerId = null;
        this.preparationLeaseExpiresAt = null;
        this.status = ScreenVideoReplacementStatus.SUPERSEDED;
        this.supersededAt = now;
        touch(now);
        validateInvariants();
    }

    private void requireStatus(ScreenVideoReplacementStatus expected, String operation) {
        if (this.status != expected) {
            throw new IllegalStateException(
                    "Operation " + operation + " requires replacement " + id + " in state " + expected
                            + ", found " + this.status
            );
        }
    }

    private void validateInvariants() {
        if (baseLiveVideoMediaAssetId.equals(candidateVideoMediaAssetId)
                || baseLiveVideoMediaAssetId.equals(candidateOriginalAudioMediaAssetId)
                || candidateVideoMediaAssetId.equals(candidateOriginalAudioMediaAssetId)) {
            throw new IllegalArgumentException("Base video, candidate video, and candidate original audio asset IDs must be distinct.");
        }
        if (candidateDubbedAudioMediaAssetId == null) {
            if (candidateDubbedAudioVersionNumber != null
                    || candidateDubbedAudioRelativePath != null
                    || candidateDubbedAudioSourceSizeBytes != null
                    || candidateDubbedAudioSourceMtimeEpochMs != null
                    || candidateDubbedAudioSourceMtimeSubmsNanos != null
                    || candidateDubbedAudioSourceFileKey != null
                    || candidateDubbedAudioSha256 != null
                    || candidateDubbedAudioLanguage != null
                    || candidateDubbedAudioLabel != null
                    || optionalDubStatus != ScreenVideoReplacementOptionalDubStatus.NONE
                    || dubFailureReason != null) {
                throw new IllegalArgumentException("Invalid optional dub metadata when candidateDubbedAudioMediaAssetId is null.");
            }
        } else {
            if (candidateDubbedAudioMediaAssetId.equals(baseLiveVideoMediaAssetId)
                    || candidateDubbedAudioMediaAssetId.equals(candidateVideoMediaAssetId)
                    || candidateDubbedAudioMediaAssetId.equals(candidateOriginalAudioMediaAssetId)) {
                throw new IllegalArgumentException("Optional dubbed audio asset ID must be distinct from base/candidate assets.");
            }
            if (candidateDubbedAudioRelativePath == null
                    || candidateDubbedAudioSourceSizeBytes == null
                    || candidateDubbedAudioSourceSizeBytes <= 0L
                    || candidateDubbedAudioSourceMtimeEpochMs == null
                    || candidateDubbedAudioSourceMtimeSubmsNanos == null
                    || candidateDubbedAudioLanguage == null
                    || candidateDubbedAudioLabel == null
                    || optionalDubStatus == ScreenVideoReplacementOptionalDubStatus.NONE) {
                throw new IllegalArgumentException("Incomplete optional dub bundle metadata.");
            }
        }
        if (status == ScreenVideoReplacementStatus.STAGED) {
            if (preparationOwnerId == null || preparationOwnerId.isBlank() || preparationLeaseExpiresAt == null) {
                throw new IllegalArgumentException("STAGED replacement must carry preparationOwnerId and preparationLeaseExpiresAt.");
            }
        }
        if (status == ScreenVideoReplacementStatus.PACKAGING
                || status == ScreenVideoReplacementStatus.READY_FOR_CUTOVER
                || status == ScreenVideoReplacementStatus.CUTOVER_COMMITTED) {
            if (candidateVideoVersionNumber == null
                    || candidateVideoSha256 == null
                    || candidateOriginalAudioVersionNumber == null) {
                throw new IllegalArgumentException("Bound candidate versions and video SHA-256 are required in state " + status);
            }
            if (hasOptionalDub() && (candidateDubbedAudioVersionNumber == null || candidateDubbedAudioSha256 == null)) {
                throw new IllegalArgumentException("Bound optional dub version and SHA-256 are required in state " + status);
            }
        }
        if (status == ScreenVideoReplacementStatus.READY_FOR_CUTOVER
                || status == ScreenVideoReplacementStatus.CUTOVER_COMMITTED) {
            if (!optionalDubStatus.isTerminal()) {
                throw new IllegalArgumentException("Optional dub must be terminal in state " + status);
            }
            if (readyAt == null || packagingJobCreatedAt == null) {
                throw new IllegalArgumentException("readyAt and packagingJobCreatedAt are required in state " + status);
            }
        }
        if (status == ScreenVideoReplacementStatus.CUTOVER_COMMITTED
                && (cutoverAt == null || confirmedByPrincipalId == null || confirmedByPrincipalId.isBlank())) {
            throw new IllegalArgumentException("cutoverAt and confirmedByPrincipalId are required in CUTOVER_COMMITTED.");
        }
        if (status == ScreenVideoReplacementStatus.CANCELLED && cancelledAt == null) {
            throw new IllegalArgumentException("cancelledAt is required in CANCELLED.");
        }
        if (status == ScreenVideoReplacementStatus.FAILED
                && (failedAt == null || failureCode == null || failureCode.isBlank())) {
            throw new IllegalArgumentException("failedAt and failureCode are required in FAILED.");
        }
        if (status == ScreenVideoReplacementStatus.SUPERSEDED && supersededAt == null) {
            throw new IllegalArgumentException("supersededAt is required in SUPERSEDED.");
        }
    }

    private void touch(Instant now) {
        if (now.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("Timestamp cannot precede createdAt.");
        }
        this.updatedAt = now.isAfter(this.updatedAt) ? now : this.updatedAt;
    }

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey cannot be blank.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException("idempotencyKey exceeds " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters.");
        }
        return trimmed;
    }

    private static String validateSha256(String raw, String field) {
        if (raw == null || raw.length() != 64) {
            throw new IllegalArgumentException(field + " must be a 64-character hex SHA-256 string.");
        }
        for (int i = 0; i < 64; i++) {
            char c = raw.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                throw new IllegalArgumentException(field + " contains non-hex character.");
            }
        }
        return raw.toLowerCase(java.util.Locale.ROOT);
    }

    private static String validateRelativePath(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " cannot be blank.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_RELATIVE_PATH_LENGTH) {
            throw new IllegalArgumentException(field + " exceeds " + MAX_RELATIVE_PATH_LENGTH + " characters.");
        }
        return trimmed;
    }

    private static void validateNullableVersion(Integer value, String field) {
        if (value != null && value < 1) {
            throw new IllegalArgumentException(field + " must be >= 1 when present, got: " + value);
        }
    }

    private static String requireNonBlank(String raw, int maxLen, String field) {
        String normalized = normalizeNullable(raw, maxLen);
        if (normalized == null) {
            throw new IllegalArgumentException(field + " cannot be blank.");
        }
        return normalized;
    }

    private static String normalizeNullable(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException("Value exceeds maximum length " + maxLen);
        }
        return trimmed;
    }

    private static String truncateNullable(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    public UUID getId() { return id; }
    public UUID getScreenEntryId() { return screenEntryId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestSemanticFingerprintSha256() { return requestSemanticFingerprintSha256; }
    public UUID getSupersedesReplacementId() { return supersedesReplacementId; }
    public long getCandidateGeneration() { return candidateGeneration; }
    public String getPreparationOwnerId() { return preparationOwnerId; }
    public Instant getPreparationLeaseExpiresAt() { return preparationLeaseExpiresAt; }
    public long getPreparationAttempt() { return preparationAttempt; }
    public UUID getBaseLiveVideoMediaAssetId() { return baseLiveVideoMediaAssetId; }
    public int getBaseLiveVideoVersionNumber() { return baseLiveVideoVersionNumber; }
    public UUID getCandidateVideoMediaAssetId() { return candidateVideoMediaAssetId; }
    public Integer getCandidateVideoVersionNumber() { return candidateVideoVersionNumber; }
    public String getCandidateVideoRelativePath() { return candidateVideoRelativePath; }
    public long getCandidateVideoSourceSizeBytes() { return candidateVideoSourceSizeBytes; }
    public long getCandidateVideoSourceMtimeEpochMs() { return candidateVideoSourceMtimeEpochMs; }
    public int getCandidateVideoSourceMtimeSubmsNanos() { return candidateVideoSourceMtimeSubmsNanos; }
    public Instant getCandidateVideoSourceMtimeInstant() {
        return reconstructInstant(candidateVideoSourceMtimeEpochMs, candidateVideoSourceMtimeSubmsNanos);
    }
    public String getCandidateVideoSourceFileKey() { return candidateVideoSourceFileKey; }
    public String getCandidateVideoSha256() { return candidateVideoSha256; }
    public Long getCandidateVideoDurationSeconds() { return candidateVideoDurationSeconds; }
    public String getRequestedRenditions() { return requestedRenditions; }
    public List<String> getRequestedRenditionsList() {
        return ScreenRequestedRenditions.toCanonicalListOrNull(requestedRenditions);
    }
    public UUID getCandidateOriginalAudioMediaAssetId() { return candidateOriginalAudioMediaAssetId; }
    public Integer getCandidateOriginalAudioVersionNumber() { return candidateOriginalAudioVersionNumber; }
    public String getCandidateOriginalAudioLanguage() { return candidateOriginalAudioLanguage; }
    public String getCandidateOriginalAudioLabel() { return candidateOriginalAudioLabel; }
    public UUID getCandidateDubbedAudioMediaAssetId() { return candidateDubbedAudioMediaAssetId; }
    public Integer getCandidateDubbedAudioVersionNumber() { return candidateDubbedAudioVersionNumber; }
    public String getCandidateDubbedAudioRelativePath() { return candidateDubbedAudioRelativePath; }
    public Long getCandidateDubbedAudioSourceSizeBytes() { return candidateDubbedAudioSourceSizeBytes; }
    public Long getCandidateDubbedAudioSourceMtimeEpochMs() { return candidateDubbedAudioSourceMtimeEpochMs; }
    public Integer getCandidateDubbedAudioSourceMtimeSubmsNanos() { return candidateDubbedAudioSourceMtimeSubmsNanos; }
    public Instant getCandidateDubbedAudioSourceMtimeInstant() {
        return candidateDubbedAudioSourceMtimeEpochMs != null && candidateDubbedAudioSourceMtimeSubmsNanos != null
                ? reconstructInstant(candidateDubbedAudioSourceMtimeEpochMs, candidateDubbedAudioSourceMtimeSubmsNanos)
                : null;
    }
    public String getCandidateDubbedAudioSourceFileKey() { return candidateDubbedAudioSourceFileKey; }
    public String getCandidateDubbedAudioSha256() { return candidateDubbedAudioSha256; }
    public String getCandidateDubbedAudioLanguage() { return candidateDubbedAudioLanguage; }
    public String getCandidateDubbedAudioLabel() { return candidateDubbedAudioLabel; }
    public ScreenVideoReplacementOptionalDubStatus getOptionalDubStatus() { return optionalDubStatus; }
    public String getDubFailureReason() { return dubFailureReason; }
    public boolean isArchiveSupersededOriginalAudio() { return archiveSupersededOriginalAudio; }
    public boolean isUpdateDurationOnCutover() { return updateDurationOnCutover; }
    public UUID getPackagingJobId() { return packagingJobId; }
    public Instant getPackagingJobCreatedAt() { return packagingJobCreatedAt; }
    public ScreenVideoReplacementStatus getStatus() { return status; }
    public String getFailureCode() { return failureCode; }
    public String getFailureReason() { return failureReason; }
    public String getInitiatedByPrincipalId() { return initiatedByPrincipalId; }
    public String getConfirmedByPrincipalId() { return confirmedByPrincipalId; }
    public String getCancelledByPrincipalId() { return cancelledByPrincipalId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getReadyAt() { return readyAt; }
    public Instant getCutoverAt() { return cutoverAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public Instant getFailedAt() { return failedAt; }
    public Instant getSupersededAt() { return supersededAt; }
    public long getPersistenceVersion() { return persistenceVersion; }
}
