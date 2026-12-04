package com.universe.media.application.ports;

import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Strictly read-only, non-locking query port for HLS purge planning and diagnostics
 * (MS-08 HLS-2B3C2A1).
 *
 * <p>Intentionally excludes all state mutations, {@code FOR UPDATE} locking queries,
 * and remote storage deletion operations so diagnostic planning callers cannot mutate
 * database tombstones or invoke R2 deletion even by accident.
 */
public interface HlsPackagePurgeDiagnosticsPort {

    int MAX_DIAGNOSTIC_LIMIT = 100;

    /**
     * Bounded lock-free candidate query returning currently claim-eligible packages via the exact
     * same indexed predicate used by {@code ClaimHlsPackagePurgeUseCase}.
     */
    List<MediaVideoHlsPackagePurgeCandidate> findPurgeEligibleCandidates(Instant now, int limit);

    /**
     * Non-locking primary-key lookup for bounded inspected package IDs.
     */
    List<MediaVideoHlsPackage> findAllByIdsReadOnly(Collection<UUID> ids);

    /**
     * Bounded non-locking scan over cleanup-lifecycle states ({@code FAILED}, {@code ABANDONED},
     * {@code SUPERSEDED}, {@code PURGING}) ordered deterministically by {@code purgeAfter ASC, id ASC}.
     */
    List<MediaVideoHlsPackage> findCleanupQueuePackagesReadOnly(int limit);

    /**
     * Bounded non-locking sample of packages in a specific status (e.g. protected {@code READY}/
     * {@code PROCESSING} or {@code PURGED} tombstones) without full-table sorting.
     */
    List<MediaVideoHlsPackage> findSampleByStatusReadOnly(MediaVideoHlsPackageStatus status, int limit);

    /**
     * Returns indexed aggregate counts grouped by {@link MediaVideoHlsPackageStatus}.
     * Callers should request this only when exact global status totals are explicitly desired.
     */
    Map<MediaVideoHlsPackageStatus, Long> countPackagesByStatusReadOnly();
}
