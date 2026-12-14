package com.universe.media.application.hls;

import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import com.universe.media.application.ports.MediaVideoHlsPackagePurgeCandidate;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Strictly read-only, non-mutating HLS package purge planning and diagnostic service
 * (MS-08 HLS-2B3C2A1).
 *
 * <p><strong>Architectural &amp; Safety Guarantees:</strong>
 * <ul>
 *   <li>Uses exclusively {@link HlsPackagePurgeDiagnosticsPort} (non-locking, read-only SQL queries).</li>
 *   <li>Never invokes {@code ClaimHlsPackagePurgeUseCase}, {@code CompleteHlsPackagePurgeUseCase},
 *       {@code HlsPackageArtifactStoragePort}, or any R2/S3 operation.</li>
 *   <li>Never treats mutable {@code updatedAt} on {@code PURGING}, {@code FAILED}, or {@code ABANDONED}
 *       rows as a durable quiet-horizon origin ({@code NOT_VERIFIABLE_WITH_CURRENT_SCHEMA}).</li>
 *   <li>Always reports {@code remoteDeletionPermitted = false}.</li>
 * </ul>
 */
public class HlsPurgeDiagnosticsService {

    public static final Duration CONSERVATIVE_QUIET_HORIZON_TARGET = Duration.ofHours(36);
    public static final Duration MIN_PLANNING_QUIET_HORIZON_TARGET = Duration.ofHours(30);
    public static final Duration MAX_PLANNING_QUIET_HORIZON_TARGET = Duration.ofDays(30);
    public static final int DEFAULT_CANDIDATE_LIMIT = 25;
    public static final int DEFAULT_CLEANUP_SAMPLE_LIMIT = 25;
    public static final int DEFAULT_PROTECTED_SAMPLE_PER_STATUS = 5;
    public static final int MAX_PROTECTED_SAMPLE_PER_STATUS = 20;

    private static final String PURGE_ERROR_MARKER = "[purge-error:";

    public enum HlsPurgeExecutionMode {
        READ_ONLY_DRY_RUN
    }

    public enum HlsPurgeDiagnosticCategory {
        FAILED_RETENTION_NOT_ELAPSED,
        FAILED_RETENTION_ELAPSED,
        ABANDONED_RETENTION_NOT_ELAPSED,
        ABANDONED_RETENTION_ELAPSED,
        SUPERSEDED_RETENTION_NOT_ELAPSED,
        SUPERSEDED_RETENTION_ELAPSED,
        PURGING_CLAIM_ACTIVE,
        PURGING_CLAIM_EXPIRED,
        READY_PROTECTED,
        PROCESSING_PROTECTED,
        PURGED_TOMBSTONE,
        NOT_VERIFIABLE
    }

    public enum QuietHorizonAssessment {
        TARGET_SATISFIED_PLANNING_ONLY,
        TARGET_NOT_ELAPSED,
        NOT_VERIFIABLE_WITH_CURRENT_SCHEMA,
        NOT_APPLICABLE
    }

    public record HlsPurgePlanQuery(
            int maxCandidates,
            int maxCleanupSample,
            int maxProtectedSamplePerStatus,
            boolean includeExactStatusCounts,
            Duration quietHorizonTarget
    ) {
        public HlsPurgePlanQuery {
            if (maxCandidates < 1 || maxCandidates > HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT) {
                throw new IllegalArgumentException(
                        "maxCandidates must be between 1 and " + HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT
                                + ", got: " + maxCandidates
                );
            }
            if (maxCleanupSample < 0 || maxCleanupSample > HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT) {
                throw new IllegalArgumentException(
                        "maxCleanupSample must be between 0 and " + HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT
                                + ", got: " + maxCleanupSample
                );
            }
            if (maxProtectedSamplePerStatus < 0 || maxProtectedSamplePerStatus > MAX_PROTECTED_SAMPLE_PER_STATUS) {
                throw new IllegalArgumentException(
                        "maxProtectedSamplePerStatus must be between 0 and " + MAX_PROTECTED_SAMPLE_PER_STATUS
                                + ", got: " + maxProtectedSamplePerStatus
                );
            }
            Objects.requireNonNull(quietHorizonTarget, "quietHorizonTarget cannot be null.");
            if (quietHorizonTarget.compareTo(MIN_PLANNING_QUIET_HORIZON_TARGET) < 0
                    || quietHorizonTarget.compareTo(MAX_PLANNING_QUIET_HORIZON_TARGET) > 0) {
                throw new IllegalArgumentException(
                        "quietHorizonTarget must be between " + MIN_PLANNING_QUIET_HORIZON_TARGET
                                + " and " + MAX_PLANNING_QUIET_HORIZON_TARGET + ", got: " + quietHorizonTarget
                );
            }
        }

        public static HlsPurgePlanQuery defaults() {
            return new HlsPurgePlanQuery(
                    DEFAULT_CANDIDATE_LIMIT,
                    DEFAULT_CLEANUP_SAMPLE_LIMIT,
                    DEFAULT_PROTECTED_SAMPLE_PER_STATUS,
                    false,
                    CONSERVATIVE_QUIET_HORIZON_TARGET
            );
        }
    }

    public record HlsPurgeCandidateAssessment(
            UUID packageId,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            UUID packageUuid,
            MediaVideoHlsPackageStatus status,
            HlsPurgeDiagnosticCategory category,
            String storageProviderId,
            String storageBucketName,
            String validatedCanonicalBasePrefix,
            Instant purgeAfter,
            Instant effectivePurgeEligibleAt,
            boolean retentionOrClaimEligibleNow,
            boolean purgingClaimActive,
            boolean purgingClaimExpired,
            String recordedPurgeErrorClassification,
            Long estimatedTotalSizeBytes,
            QuietHorizonAssessment quietHorizonAssessment,
            String remoteDeletionBlockedReason,
            boolean remoteDeletionPermitted
    ) {
    }

    public record HlsPurgeDiagnosticSnapshot(
            Instant scanTimestamp,
            HlsPurgeExecutionMode executionMode,
            boolean remoteDeletionPermitted,
            Duration quietHorizonTarget,
            int inspectedRowCount,
            int eligibleCandidateCountInSample,
            boolean sampleTruncated,
            Map<MediaVideoHlsPackageStatus, Long> countsByStatus,
            boolean statusCountsExact,
            Instant oldestObservedEligibleAt,
            long estimatedKnownTotalBytesInSample,
            int itemsWithKnownSizeCount,
            Map<HlsPurgeDiagnosticCategory, Integer> categoryCounts,
            List<HlsPurgeCandidateAssessment> candidates,
            List<String> operationalNotes
    ) {
    }

    private final HlsPackagePurgeDiagnosticsPort diagnosticsPort;
    private final ClockPort clockPort;
    private final HlsPurgePlanQuery defaultQuery;

    public HlsPurgeDiagnosticsService(
            HlsPackagePurgeDiagnosticsPort diagnosticsPort,
            ClockPort clockPort
    ) {
        this(diagnosticsPort, clockPort, HlsPurgePlanQuery.defaults());
    }

    public HlsPurgeDiagnosticsService(
            HlsPackagePurgeDiagnosticsPort diagnosticsPort,
            ClockPort clockPort,
            HlsPurgePlanQuery defaultQuery
    ) {
        this.diagnosticsPort = Objects.requireNonNull(diagnosticsPort, "HlsPackagePurgeDiagnosticsPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        this.defaultQuery = Objects.requireNonNull(defaultQuery, "defaultQuery cannot be null.");
    }

    @Transactional(readOnly = true)
    public HlsPurgeDiagnosticSnapshot generatePlanSnapshot() {
        return generatePlanSnapshot(defaultQuery);
    }

    @Transactional(readOnly = true)
    public HlsPurgeDiagnosticSnapshot generatePlanSnapshot(HlsPurgePlanQuery query) {
        Objects.requireNonNull(query, "HlsPurgePlanQuery cannot be null.");
        Instant scanNow = Objects.requireNonNull(clockPort.now(), "ClockPort.now() cannot be null.");

        // 1. Query currently claim-eligible IDs using the exact indexed candidate query (zero FOR UPDATE locks)
        List<MediaVideoHlsPackagePurgeCandidate> eligibleCandidates =
                diagnosticsPort.findPurgeEligibleCandidates(scanNow, query.maxCandidates());
        boolean eligibleTruncated = eligibleCandidates.size() >= query.maxCandidates();

        List<UUID> eligibleIds = eligibleCandidates.stream()
                .map(MediaVideoHlsPackagePurgeCandidate::packageId)
                .toList();

        // Preserve order and deduplicate inspected rows cleanly across eligible + cleanup + protected/tombstone samples
        Map<UUID, MediaVideoHlsPackage> inspectedMap = new LinkedHashMap<>();
        if (!eligibleIds.isEmpty()) {
            for (MediaVideoHlsPackage pkg : diagnosticsPort.findAllByIdsReadOnly(eligibleIds)) {
                inspectedMap.putIfAbsent(pkg.getId(), pkg);
            }
        }

        boolean cleanupTruncated = false;
        if (query.maxCleanupSample() > 0) {
            List<MediaVideoHlsPackage> cleanupSample =
                    diagnosticsPort.findCleanupQueuePackagesReadOnly(query.maxCleanupSample());
            cleanupTruncated = cleanupSample.size() >= query.maxCleanupSample();
            for (MediaVideoHlsPackage pkg : cleanupSample) {
                inspectedMap.putIfAbsent(pkg.getId(), pkg);
            }
        }

        boolean protectedTruncated = false;
        if (query.maxProtectedSamplePerStatus() > 0) {
            for (MediaVideoHlsPackageStatus protectedOrTombstone : List.of(
                    MediaVideoHlsPackageStatus.READY,
                    MediaVideoHlsPackageStatus.PROCESSING,
                    MediaVideoHlsPackageStatus.PURGED
            )) {
                List<MediaVideoHlsPackage> sample = diagnosticsPort.findSampleByStatusReadOnly(
                        protectedOrTombstone,
                        query.maxProtectedSamplePerStatus()
                );
                if (sample.size() >= query.maxProtectedSamplePerStatus()) {
                    protectedTruncated = true;
                }
                for (MediaVideoHlsPackage pkg : sample) {
                    inspectedMap.putIfAbsent(pkg.getId(), pkg);
                }
            }
        }

        EnumMap<HlsPurgeDiagnosticCategory, Integer> categoryCounts = new EnumMap<>(HlsPurgeDiagnosticCategory.class);
        for (HlsPurgeDiagnosticCategory cat : HlsPurgeDiagnosticCategory.values()) {
            categoryCounts.put(cat, 0);
        }

        EnumMap<MediaVideoHlsPackageStatus, Long> sampledStatusCounts = new EnumMap<>(MediaVideoHlsPackageStatus.class);
        for (MediaVideoHlsPackageStatus status : MediaVideoHlsPackageStatus.values()) {
            sampledStatusCounts.put(status, 0L);
        }

        List<HlsPurgeCandidateAssessment> assessments = new ArrayList<>(inspectedMap.size());
        int eligibleInSample = 0;
        Instant oldestEligibleAt = null;
        long knownTotalBytes = 0L;
        int knownSizeCount = 0;

        List<MediaVideoHlsPackage> orderedPackages = inspectedMap.values().stream()
                .sorted(Comparator
                        .comparing((MediaVideoHlsPackage p) -> p.getPurgeAfter() == null ? Instant.MAX : p.getPurgeAfter())
                        .thenComparing(p -> p.getId().toString()))
                .toList();

        for (MediaVideoHlsPackage pkg : orderedPackages) {
            HlsPurgeCandidateAssessment assessment = assessPackage(pkg, scanNow, query.quietHorizonTarget());
            assessments.add(assessment);

            categoryCounts.merge(assessment.category(), 1, Integer::sum);
            sampledStatusCounts.merge(assessment.status(), 1L, Long::sum);

            if (assessment.retentionOrClaimEligibleNow()) {
                eligibleInSample++;
                if (assessment.effectivePurgeEligibleAt() != null
                        && (oldestEligibleAt == null || assessment.effectivePurgeEligibleAt().isBefore(oldestEligibleAt))) {
                    oldestEligibleAt = assessment.effectivePurgeEligibleAt();
                }
            }
            if (assessment.estimatedTotalSizeBytes() != null) {
                knownTotalBytes = Math.addExact(knownTotalBytes, assessment.estimatedTotalSizeBytes());
                knownSizeCount++;
            }
        }

        final Map<MediaVideoHlsPackageStatus, Long> finalStatusCounts;
        final boolean statusCountsExact;
        if (query.includeExactStatusCounts()) {
            finalStatusCounts = diagnosticsPort.countPackagesByStatusReadOnly();
            statusCountsExact = true;
        } else {
            finalStatusCounts = Map.copyOf(sampledStatusCounts);
            statusCountsExact = false;
        }

        List<String> notes = List.of(
                "READ_ONLY_DRY_RUN: Zero database writes, zero FOR UPDATE locks, zero R2 DELETE calls (remoteDeletionPermitted=false).",
                "Quiet-horizon target (" + query.quietHorizonTarget() + ") is a conservative Option-B planning metric only and is NOT a mathematical cross-JVM write fence.",
                "FAILED/ABANDONED and non-superseded PURGING rows report quietHorizonAssessment=NOT_VERIFIABLE_WITH_CURRENT_SCHEMA because updatedAt is mutable.",
                statusCountsExact
                        ? "countsByStatus reflects indexed GROUP BY status across persisted rows."
                        : "countsByStatus reflects ONLY the bounded inspected sample (statusCountsExact=false)."
        );

        return new HlsPurgeDiagnosticSnapshot(
                scanNow,
                HlsPurgeExecutionMode.READ_ONLY_DRY_RUN,
                false,
                query.quietHorizonTarget(),
                assessments.size(),
                eligibleInSample,
                eligibleTruncated || cleanupTruncated || protectedTruncated,
                finalStatusCounts,
                statusCountsExact,
                oldestEligibleAt,
                knownTotalBytes,
                knownSizeCount,
                Map.copyOf(categoryCounts),
                List.copyOf(assessments),
                notes
        );
    }

    HlsPurgeCandidateAssessment assessPackage(
            MediaVideoHlsPackage pkg,
            Instant scanNow,
            Duration quietHorizonTarget
    ) {
        String providerStr = pkg.getStorageProviderId() != null ? pkg.getStorageProviderId().value() : null;
        String bucket = pkg.getStorageBucketName();
        String errorClassification = extractPurgeErrorClassification(pkg.getFailureReason());
        Long sizeEstimate = pkg.getTotalSizeBytes();

        String validatedPrefix = validatePrefixSafely(pkg);
        if (validatedPrefix == null) {
            return buildNotVerifiableAssessment(
                    pkg, providerStr, bucket, null, errorClassification, sizeEstimate,
                    "NOT_VERIFIABLE_INVALID_STORAGE_IDENTITY: provider, bucket, or canonical basePrefix failed strict validation."
            );
        }

        if (pkg.getUpdatedAt().isBefore(pkg.getCreatedAt())) {
            return buildNotVerifiableAssessment(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate,
                    "NOT_VERIFIABLE_INCONSISTENT_TIMESTAMPS: updatedAt precedes createdAt."
            );
        }

        MediaVideoHlsPackageStatus status = pkg.getStatus();
        return switch (status) {
            case READY -> new HlsPurgeCandidateAssessment(
                    pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                    pkg.getPackageUuid(), status, HlsPurgeDiagnosticCategory.READY_PROTECTED,
                    providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), null,
                    false, false, false, errorClassification, sizeEstimate,
                    QuietHorizonAssessment.NOT_APPLICABLE,
                    "PROTECTED_READY_PACKAGE: Active READY HLS packages are permanently excluded from purge.",
                    false
            );
            case PROCESSING -> new HlsPurgeCandidateAssessment(
                    pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                    pkg.getPackageUuid(), status, HlsPurgeDiagnosticCategory.PROCESSING_PROTECTED,
                    providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), null,
                    false, false, false, errorClassification, sizeEstimate,
                    QuietHorizonAssessment.NOT_APPLICABLE,
                    "PROTECTED_PROCESSING_ATTEMPT: In-flight PROCESSING attempts are excluded from purge.",
                    false
            );
            case PURGED -> new HlsPurgeCandidateAssessment(
                    pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                    pkg.getPackageUuid(), status, HlsPurgeDiagnosticCategory.PURGED_TOMBSTONE,
                    providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), null,
                    false, false, false, errorClassification, sizeEstimate,
                    QuietHorizonAssessment.NOT_APPLICABLE,
                    "PURGED_TOMBSTONE_RETAINED: Database row remains permanently as prefix-non-reuse tombstone and MediaAsset guard.",
                    false
            );
            case FAILED, ABANDONED -> assessFailedOrAbandoned(
                    pkg, status, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate, scanNow
            );
            case SUPERSEDED -> assessSuperseded(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate, scanNow, quietHorizonTarget
            );
            case PURGING -> assessPurging(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate, scanNow, quietHorizonTarget
            );
        };
    }

    private HlsPurgeCandidateAssessment assessFailedOrAbandoned(
            MediaVideoHlsPackage pkg,
            MediaVideoHlsPackageStatus status,
            String providerStr,
            String bucket,
            String validatedPrefix,
            String errorClassification,
            Long sizeEstimate,
            Instant scanNow
    ) {
        Optional<Instant> eligibleOpt = pkg.effectivePurgeEligibleAt();
        if (eligibleOpt.isEmpty()) {
            return buildNotVerifiableAssessment(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate,
                    "NOT_VERIFIABLE_MISSING_OR_INVALID_RETENTION_METADATA: purgeAfter or retention timestamps missing/invalid."
            );
        }
        Instant eligibleAt = eligibleOpt.get();
        boolean retentionElapsed = !eligibleAt.isAfter(scanNow);
        HlsPurgeDiagnosticCategory category = status == MediaVideoHlsPackageStatus.FAILED
                ? (retentionElapsed ? HlsPurgeDiagnosticCategory.FAILED_RETENTION_ELAPSED : HlsPurgeDiagnosticCategory.FAILED_RETENTION_NOT_ELAPSED)
                : (retentionElapsed ? HlsPurgeDiagnosticCategory.ABANDONED_RETENTION_ELAPSED : HlsPurgeDiagnosticCategory.ABANDONED_RETENTION_NOT_ELAPSED);

        String blockedReason = retentionElapsed
                ? "READ_ONLY_C2A1_DRY_RUN: DB 24h retention elapsed, but remote DELETE is disabled and immutable terminal origin cannot be proven independently of mutable updatedAt."
                : "RETENTION_NOT_ELAPSED: Retention floor (" + eligibleAt + ") has not elapsed at " + scanNow + ".";

        return new HlsPurgeCandidateAssessment(
                pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                pkg.getPackageUuid(), status, category,
                providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), eligibleAt,
                retentionElapsed, false, false, errorClassification, sizeEstimate,
                QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA,
                blockedReason,
                false
        );
    }

    private HlsPurgeCandidateAssessment assessSuperseded(
            MediaVideoHlsPackage pkg,
            String providerStr,
            String bucket,
            String validatedPrefix,
            String errorClassification,
            Long sizeEstimate,
            Instant scanNow,
            Duration quietHorizonTarget
    ) {
        Optional<Instant> eligibleOpt = pkg.effectivePurgeEligibleAt();
        Instant supersededAt = pkg.getSupersededAt();
        if (eligibleOpt.isEmpty() || supersededAt == null || supersededAt.isBefore(pkg.getCreatedAt())) {
            return buildNotVerifiableAssessment(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate,
                    "NOT_VERIFIABLE_SUPERSEDED_METADATA: Missing or invalid supersededAt / purgeAfter."
            );
        }

        Instant eligibleAt = eligibleOpt.get();
        boolean retentionElapsed = !eligibleAt.isAfter(scanNow);
        QuietHorizonAssessment quietAssessment = assessSupersededQuietHorizon(supersededAt, scanNow, quietHorizonTarget);

        HlsPurgeDiagnosticCategory category = retentionElapsed
                ? HlsPurgeDiagnosticCategory.SUPERSEDED_RETENTION_ELAPSED
                : HlsPurgeDiagnosticCategory.SUPERSEDED_RETENTION_NOT_ELAPSED;

        String blockedReason = retentionElapsed
                ? "READ_ONLY_C2A1_DRY_RUN: 7d SUPERSEDED retention elapsed, but remote DELETE is disabled pending C2B/C3 approval."
                : "RETENTION_NOT_ELAPSED: 7d SUPERSEDED floor (" + eligibleAt + ") has not elapsed at " + scanNow + ".";

        return new HlsPurgeCandidateAssessment(
                pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                pkg.getPackageUuid(), MediaVideoHlsPackageStatus.SUPERSEDED, category,
                providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), eligibleAt,
                retentionElapsed, false, false, errorClassification, sizeEstimate,
                quietAssessment,
                blockedReason,
                false
        );
    }

    private HlsPurgeCandidateAssessment assessPurging(
            MediaVideoHlsPackage pkg,
            String providerStr,
            String bucket,
            String validatedPrefix,
            String errorClassification,
            Long sizeEstimate,
            Instant scanNow,
            Duration quietHorizonTarget
    ) {
        Instant purgeAfter = pkg.getPurgeAfter();
        if (purgeAfter == null) {
            return buildNotVerifiableAssessment(
                    pkg, providerStr, bucket, validatedPrefix, errorClassification, sizeEstimate,
                    "NOT_VERIFIABLE_PURGING_MISSING_LEASE_DEADLINE: PURGING row has null purge_after."
            );
        }

        boolean claimActive = pkg.isPurgeClaimActiveAt(scanNow);
        boolean claimExpired = !claimActive;
        HlsPurgeDiagnosticCategory category = claimActive
                ? HlsPurgeDiagnosticCategory.PURGING_CLAIM_ACTIVE
                : HlsPurgeDiagnosticCategory.PURGING_CLAIM_EXPIRED;

        // Correction 2: Never treat PURGING.updatedAt as original failure/abandonment timestamp!
        // Only durable supersededAt (if set cleanly at transition time) survives claimForPurge/recordPurgeFailure mutations.
        QuietHorizonAssessment quietAssessment;
        if (pkg.getSupersededAt() != null && !pkg.getSupersededAt().isBefore(pkg.getCreatedAt())) {
            quietAssessment = assessSupersededQuietHorizon(pkg.getSupersededAt(), scanNow, quietHorizonTarget);
        } else {
            quietAssessment = QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA;
        }

        String blockedReason = claimActive
                ? "PURGING_CLAIM_ACTIVE_AND_C2A1_READONLY: Active purge claim until " + purgeAfter + "; remote DELETE disabled."
                : "READ_ONLY_C2A1_DRY_RUN: Expired PURGING claim reclaimable since " + purgeAfter
                        + " (reclaim eligibility does not consult mutable updatedAt), but remote DELETE is disabled.";

        return new HlsPurgeCandidateAssessment(
                pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                pkg.getPackageUuid(), MediaVideoHlsPackageStatus.PURGING, category,
                providerStr, bucket, validatedPrefix, purgeAfter, purgeAfter,
                claimExpired, claimActive, claimExpired, errorClassification, sizeEstimate,
                quietAssessment,
                blockedReason,
                false
        );
    }

    private static QuietHorizonAssessment assessSupersededQuietHorizon(
            Instant supersededAt,
            Instant scanNow,
            Duration quietHorizonTarget
    ) {
        try {
            Instant quietDeadline = supersededAt.plus(quietHorizonTarget);
            return !quietDeadline.isAfter(scanNow)
                    ? QuietHorizonAssessment.TARGET_SATISFIED_PLANNING_ONLY
                    : QuietHorizonAssessment.TARGET_NOT_ELAPSED;
        } catch (ArithmeticException | DateTimeException overflow) {
            return QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA;
        }
    }

    private HlsPurgeCandidateAssessment buildNotVerifiableAssessment(
            MediaVideoHlsPackage pkg,
            String providerStr,
            String bucket,
            String validatedPrefix,
            String errorClassification,
            Long sizeEstimate,
            String reason
    ) {
        return new HlsPurgeCandidateAssessment(
                pkg.getId(), pkg.getAssetId(), pkg.getSourceVersionId(), pkg.getSourceVersionNumber(),
                pkg.getPackageUuid(), pkg.getStatus(), HlsPurgeDiagnosticCategory.NOT_VERIFIABLE,
                providerStr, bucket, validatedPrefix, pkg.getPurgeAfter(), null,
                false, false, false, errorClassification, sizeEstimate,
                QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA,
                reason,
                false
        );
    }

    private static String validatePrefixSafely(MediaVideoHlsPackage pkg) {
        try {
            HlsPackageKeyValidator.validateRequiredProvider(pkg.getStorageProviderId());
            HlsPackageKeyValidator.validateBucketName(pkg.getStorageBucketName());
            HlsPackageKeyValidator.ParsedCanonicalPrefix parsed =
                    HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                            pkg.getAssetId(),
                            pkg.getSourceVersionNumber(),
                            pkg.getPackageUuid(),
                            pkg.getBasePrefix()
                    );
            if (!parsed.masterManifestKey().equals(pkg.getMasterManifestKey())) {
                return null;
            }
            return parsed.basePrefix().value();
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String extractPurgeErrorClassification(String failureReason) {
        if (failureReason == null || failureReason.isBlank()) {
            return null;
        }
        int markerStart = failureReason.indexOf(PURGE_ERROR_MARKER);
        if (markerStart < 0) {
            return null;
        }
        String afterMarker = failureReason.substring(markerStart + PURGE_ERROR_MARKER.length()).trim();
        if (afterMarker.endsWith("]")) {
            afterMarker = afterMarker.substring(0, afterMarker.length() - 1).trim();
        }
        if (afterMarker.isEmpty()) {
            return null;
        }
        // Scrub any URL query signatures or URL strings if ever persisted unexpectedly
        int schemeIdx = afterMarker.indexOf("://");
        if (schemeIdx >= 0) {
            afterMarker = afterMarker.substring(0, Math.max(0, schemeIdx)).trim() + "[URL_REDACTED]";
        }
        return afterMarker.length() > 240 ? afterMarker.substring(0, 240) : afterMarker;
    }
}
