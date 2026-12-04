package com.universe.media.application.hls;

import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import com.universe.media.application.ports.MediaVideoHlsPackagePurgeCandidate;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3C2A1: Read-Only Purge Diagnostics Planner & Eligibility Unit Tests")
class HlsPurgeDiagnosticsServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant NOW = T0.plus(Duration.ofDays(10));
    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");
    private static final ContentHash SHA = ContentHash.of(
            "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
    );

    private static MediaVideoHlsPackage pkg(
            UUID assetId,
            UUID versionId,
            int verNum,
            UUID pkgUuid,
            StorageProviderId provider,
            String bucket,
            String basePrefix,
            MediaVideoHlsPackageStatus status,
            String failureReason,
            Instant createdAt,
            Instant supersededAt,
            Instant purgeAfter,
            Instant updatedAt,
            Long totalSizeBytes
    ) {
        return MediaVideoHlsPackage.rehydrate(
                UUID.randomUUID(),
                assetId,
                versionId,
                verNum,
                pkgUuid,
                1,
                provider,
                bucket,
                StorageKey.of(basePrefix),
                StorageKey.of(basePrefix + "master.m3u8"),
                7,
                "FMP4",
                6,
                status == MediaVideoHlsPackageStatus.READY ? "[{\"label\":\"720p\"}]" : null,
                status == MediaVideoHlsPackageStatus.READY ? SHA : null,
                totalSizeBytes,
                status == MediaVideoHlsPackageStatus.READY ? 12 : null,
                status,
                failureReason,
                createdAt,
                status == MediaVideoHlsPackageStatus.READY ? createdAt.plusSeconds(10) : null,
                status == MediaVideoHlsPackageStatus.READY ? createdAt.plusSeconds(11) : null,
                supersededAt,
                purgeAfter,
                updatedAt,
                2L
        );
    }

    private static String canonicalPrefix(UUID assetId, int verNum, UUID pkgUuid) {
        return "objects/hls/" + assetId + "/v" + verNum + "/" + pkgUuid + "/";
    }

    @Test
    @DisplayName("C2A1 Tests 4-7: Validates bounded query options and executes strictly read-only port calls without mutations")
    void queryValidationAndStrictReadOnlyExecution() {
        HlsPackagePurgeDiagnosticsPort mockPort = mock(HlsPackagePurgeDiagnosticsPort.class);
        when(mockPort.findPurgeEligibleCandidates(any(), anyInt())).thenReturn(List.of());
        when(mockPort.findCleanupQueuePackagesReadOnly(anyInt())).thenReturn(List.of());
        when(mockPort.findSampleByStatusReadOnly(any(), anyInt())).thenReturn(List.of());

        HlsPurgeDiagnosticsService service = new HlsPurgeDiagnosticsService(mockPort, () -> NOW);

        // #7: Reject invalid bounds
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                0, 10, 5, false, Duration.ofHours(36)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                101, 10, 5, false, Duration.ofHours(36)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                10, 101, 5, false, Duration.ofHours(36)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                10, 10, 21, false, Duration.ofHours(36)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                10, 10, 5, false, Duration.ofHours(29)
        )).isInstanceOf(IllegalArgumentException.class);

        // #4, #5, #6: Read-only invocation only calls read methods; zero mutation or storage dependencies
        HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot snapshot = service.generatePlanSnapshot();
        assertThat(snapshot.executionMode()).isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeExecutionMode.READ_ONLY_DRY_RUN);
        assertThat(snapshot.remoteDeletionPermitted()).isFalse();
        assertThat(snapshot.scanTimestamp()).isEqualTo(NOW);
        assertThat(snapshot.quietHorizonTarget()).isEqualTo(Duration.ofHours(36));
        assertThat(snapshot.statusCountsExact()).isFalse();

        verify(mockPort).findPurgeEligibleCandidates(NOW, 25);
        verify(mockPort).findCleanupQueuePackagesReadOnly(25);
        verify(mockPort).findSampleByStatusReadOnly(MediaVideoHlsPackageStatus.READY, 5);
        verify(mockPort).findSampleByStatusReadOnly(MediaVideoHlsPackageStatus.PROCESSING, 5);
        verify(mockPort).findSampleByStatusReadOnly(MediaVideoHlsPackageStatus.PURGED, 5);
        verifyNoMoreInteractions(mockPort);

        // Compile-time / structural verification: service fields do not reference Claim, Complete, or Storage ports
        for (var field : HlsPurgeDiagnosticsService.class.getDeclaredFields()) {
            assertThat(field.getType().getSimpleName())
                    .doesNotContain("Claim")
                    .doesNotContain("Complete")
                    .doesNotContain("Storage")
                    .doesNotContain("S3");
        }
    }

    @Test
    @DisplayName("C2A1 Tests 8-13: Distinguishes all 11+ categories, enforces Correction 2 (PURGING/FAILED updatedAt non-durable), and classifies invalid rows NOT_VERIFIABLE")
    void distinguishesAllExpectedStatesAndAppliesCorrectionTwoSafely() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();

        // 1. FAILED retention NOT elapsed (failed 2h ago)
        UUID uFailedRecent = UUID.randomUUID();
        MediaVideoHlsPackage failedNotElapsed = pkg(
                assetId, verId, 1, uFailedRecent, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uFailedRecent),
                MediaVideoHlsPackageStatus.FAILED, "encode err",
                NOW.minus(Duration.ofHours(3)), null, NOW.plus(Duration.ofHours(22)), NOW.minus(Duration.ofHours(2)), null
        );

        // 2. FAILED retention elapsed (failed 30h ago, purgeAfter 6h ago)
        UUID uFailedElapsed = UUID.randomUUID();
        MediaVideoHlsPackage failedElapsed = pkg(
                assetId, verId, 1, uFailedElapsed, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uFailedElapsed),
                MediaVideoHlsPackageStatus.FAILED, "encode err",
                NOW.minus(Duration.ofHours(32)), null, NOW.minus(Duration.ofHours(6)), NOW.minus(Duration.ofHours(30)), null
        );

        // 3. ABANDONED retention NOT elapsed
        UUID uAbandonedRecent = UUID.randomUUID();
        MediaVideoHlsPackage abandonedNotElapsed = pkg(
                assetId, verId, 1, uAbandonedRecent, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uAbandonedRecent),
                MediaVideoHlsPackageStatus.ABANDONED, "lease lost",
                NOW.minus(Duration.ofHours(10)), null, NOW.plus(Duration.ofHours(15)), NOW.minus(Duration.ofHours(9)), null
        );

        // 4. ABANDONED retention elapsed
        UUID uAbandonedElapsed = UUID.randomUUID();
        MediaVideoHlsPackage abandonedElapsed = pkg(
                assetId, verId, 1, uAbandonedElapsed, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uAbandonedElapsed),
                MediaVideoHlsPackageStatus.ABANDONED, "lease lost",
                NOW.minus(Duration.ofHours(50)), null, NOW.minus(Duration.ofHours(20)), NOW.minus(Duration.ofHours(44)), null
        );

        // 5. SUPERSEDED 7d retention NOT elapsed (superseded 40h ago -> >36h planning target, <7d retention!)
        UUID uSupRecent = UUID.randomUUID();
        MediaVideoHlsPackage supersededNotElapsed = pkg(
                assetId, verId, 1, uSupRecent, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uSupRecent),
                MediaVideoHlsPackageStatus.SUPERSEDED, null,
                NOW.minus(Duration.ofDays(3)), NOW.minus(Duration.ofHours(40)),
                NOW.minus(Duration.ofHours(40)).plus(Duration.ofDays(7)), NOW.minus(Duration.ofHours(40)), 10_000L
        );

        // 6. SUPERSEDED 7d retention elapsed (superseded 8d ago)
        UUID uSupElapsed = UUID.randomUUID();
        MediaVideoHlsPackage supersededElapsed = pkg(
                assetId, verId, 1, uSupElapsed, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uSupElapsed),
                MediaVideoHlsPackageStatus.SUPERSEDED, null,
                NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)),
                NOW.minus(Duration.ofDays(1)), NOW.minus(Duration.ofDays(8)), 25_000L
        );

        // 7. PURGING active claim from FAILED (updatedAt = NOW - 1m must NOT reset reclaim/planning logic)
        UUID uPurgingActive = UUID.randomUUID();
        MediaVideoHlsPackage purgingActive = pkg(
                assetId, verId, 1, uPurgingActive, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uPurgingActive),
                MediaVideoHlsPackageStatus.PURGING, "encode err | [purge-error: S3 503 https://secret.example?X-Amz-Signature=abc]",
                NOW.minus(Duration.ofDays(4)), null, NOW.plus(Duration.ofMinutes(4)), NOW.minus(Duration.ofMinutes(1)), 5_000L
        );

        // 8. PURGING expired/reclaimable claim WITH durable supersededAt (updatedAt = NOW - 1m does NOT reset 8d supersededAt!)
        UUID uPurgingExpiredSuperseded = UUID.randomUUID();
        MediaVideoHlsPackage purgingExpiredSuperseded = pkg(
                assetId, verId, 1, uPurgingExpiredSuperseded, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uPurgingExpiredSuperseded),
                MediaVideoHlsPackageStatus.PURGING, "[purge-error: Timeout]",
                NOW.minus(Duration.ofDays(9)), NOW.minus(Duration.ofDays(8)),
                NOW.minus(Duration.ofMinutes(2)), NOW.minus(Duration.ofSeconds(30)), 15_000L
        );

        // 9. READY (protected)
        UUID uReady = UUID.randomUUID();
        MediaVideoHlsPackage readyPkg = pkg(
                assetId, verId, 1, uReady, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uReady),
                MediaVideoHlsPackageStatus.READY, null,
                NOW.minus(Duration.ofDays(5)), null, null, NOW.minus(Duration.ofDays(5)), 50_000L
        );

        // 10. PROCESSING (protected)
        UUID uProcessing = UUID.randomUUID();
        MediaVideoHlsPackage processingPkg = pkg(
                assetId, verId, 1, uProcessing, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uProcessing),
                MediaVideoHlsPackageStatus.PROCESSING, null,
                NOW.minus(Duration.ofMinutes(5)), null, null, NOW.minus(Duration.ofMinutes(5)), null
        );

        // 11. PURGED (tombstone)
        UUID uPurged = UUID.randomUUID();
        MediaVideoHlsPackage purgedPkg = pkg(
                assetId, verId, 1, uPurged, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uPurged),
                MediaVideoHlsPackageStatus.PURGED, null,
                NOW.minus(Duration.ofDays(12)), null, null, NOW.minus(Duration.ofDays(1)), 12_000L
        );

        // 12. Invalid / incomplete metadata cases (#13): null purgeAfter on FAILED + foreign provider on ABANDONED
        UUID uMissingPurgeAfter = UUID.randomUUID();
        MediaVideoHlsPackage missingPurgeAfter = pkg(
                assetId, verId, 1, uMissingPurgeAfter, R2_HLS, "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uMissingPurgeAfter),
                MediaVideoHlsPackageStatus.FAILED, "err",
                NOW.minus(Duration.ofDays(5)), null, null, NOW.minus(Duration.ofDays(5)), null
        );
        UUID uForeignProvider = UUID.randomUUID();
        MediaVideoHlsPackage foreignProvider = pkg(
                assetId, verId, 1, uForeignProvider, StorageProviderId.of("r2-movie"), "kiemlai-hls-priv",
                canonicalPrefix(assetId, 1, uForeignProvider),
                MediaVideoHlsPackageStatus.ABANDONED, "err",
                NOW.minus(Duration.ofDays(5)), null, NOW.minus(Duration.ofDays(4)), NOW.minus(Duration.ofDays(5)), null
        );

        List<MediaVideoHlsPackage> cleanupRows = List.of(
                failedNotElapsed, failedElapsed,
                abandonedNotElapsed, abandonedElapsed,
                supersededNotElapsed, supersededElapsed,
                purgingActive, purgingExpiredSuperseded,
                missingPurgeAfter, foreignProvider
        );

        Map<MediaVideoHlsPackageStatus, Long> exactCounts = new EnumMap<>(MediaVideoHlsPackageStatus.class);
        for (MediaVideoHlsPackageStatus s : MediaVideoHlsPackageStatus.values()) {
            exactCounts.put(s, 0L);
        }
        exactCounts.put(MediaVideoHlsPackageStatus.READY, 42L);
        exactCounts.put(MediaVideoHlsPackageStatus.PURGED, 99L);

        HlsPackagePurgeDiagnosticsPort fakePort = new HlsPackagePurgeDiagnosticsPort() {
            @Override public List<MediaVideoHlsPackagePurgeCandidate> findPurgeEligibleCandidates(Instant now, int limit) {
                return cleanupRows.stream()
                        .filter(p -> p.isPurgeEligibleAt(now))
                        .limit(limit)
                        .map(p -> new MediaVideoHlsPackagePurgeCandidate(p.getId(), p.getAssetId()))
                        .toList();
            }
            @Override public List<MediaVideoHlsPackage> findAllByIdsReadOnly(Collection<UUID> ids) {
                return cleanupRows.stream().filter(p -> ids.contains(p.getId())).toList();
            }
            @Override public List<MediaVideoHlsPackage> findCleanupQueuePackagesReadOnly(int limit) {
                return cleanupRows.stream().limit(limit).toList();
            }
            @Override public List<MediaVideoHlsPackage> findSampleByStatusReadOnly(MediaVideoHlsPackageStatus status, int limit) {
                return switch (status) {
                    case READY -> List.of(readyPkg);
                    case PROCESSING -> List.of(processingPkg);
                    case PURGED -> List.of(purgedPkg);
                    default -> List.of();
                };
            }
            @Override public Map<MediaVideoHlsPackageStatus, Long> countPackagesByStatusReadOnly() {
                return Map.copyOf(exactCounts);
            }
        };

        HlsPurgeDiagnosticsService service = new HlsPurgeDiagnosticsService(fakePort, () -> NOW);
        HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot snapshot = service.generatePlanSnapshot(
                new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(50, 50, 5, true, Duration.ofHours(36))
        );

        assertThat(snapshot.remoteDeletionPermitted()).isFalse();
        assertThat(snapshot.executionMode()).isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeExecutionMode.READ_ONLY_DRY_RUN);
        assertThat(snapshot.inspectedRowCount()).isEqualTo(13);
        // Eligible in sample: failedElapsed, abandonedElapsed, supersededElapsed, purgingExpiredSuperseded = 4
        // (foreignProvider has valid timestamps internally so filter only skipped missingPurgeAfter unless validated; assessPackage classifies foreignProvider as NOT_VERIFIABLE!)
        assertThat(snapshot.eligibleCandidateCountInSample()).isEqualTo(4);
        assertThat(snapshot.statusCountsExact()).isTrue();
        assertThat(snapshot.countsByStatus().get(MediaVideoHlsPackageStatus.READY)).isEqualTo(42L);
        assertThat(snapshot.oldestObservedEligibleAt()).isEqualTo(NOW.minus(Duration.ofDays(1)));

        Map<UUID, HlsPurgeDiagnosticsService.HlsPurgeCandidateAssessment> byPkgId =
                snapshot.candidates().stream().collect(java.util.stream.Collectors.toMap(
                        HlsPurgeDiagnosticsService.HlsPurgeCandidateAssessment::packageId,
                        a -> a
                ));

        // Verify exact classifications + Correction 2 invariants
        assertThat(byPkgId.get(failedNotElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.FAILED_RETENTION_NOT_ELAPSED);
        assertThat(byPkgId.get(failedElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.FAILED_RETENTION_ELAPSED);
        assertThat(byPkgId.get(failedElapsed.getId()).quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA);

        assertThat(byPkgId.get(abandonedNotElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.ABANDONED_RETENTION_NOT_ELAPSED);
        assertThat(byPkgId.get(abandonedElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.ABANDONED_RETENTION_ELAPSED);
        assertThat(byPkgId.get(abandonedElapsed.getId()).quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA);

        assertThat(byPkgId.get(supersededNotElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.SUPERSEDED_RETENTION_NOT_ELAPSED);
        assertThat(byPkgId.get(supersededNotElapsed.getId()).quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.TARGET_SATISFIED_PLANNING_ONLY);

        assertThat(byPkgId.get(supersededElapsed.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.SUPERSEDED_RETENTION_ELAPSED);
        assertThat(byPkgId.get(supersededElapsed.getId()).quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.TARGET_SATISFIED_PLANNING_ONLY);

        // Active PURGING: claimActive=true, quietHorizon=NOT_VERIFIABLE_WITH_CURRENT_SCHEMA, URL scrubbed from error!
        var activePurgeView = byPkgId.get(purgingActive.getId());
        assertThat(activePurgeView.category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.PURGING_CLAIM_ACTIVE);
        assertThat(activePurgeView.purgingClaimActive()).isTrue();
        assertThat(activePurgeView.purgingClaimExpired()).isFalse();
        assertThat(activePurgeView.quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.NOT_VERIFIABLE_WITH_CURRENT_SCHEMA);
        assertThat(activePurgeView.recordedPurgeErrorClassification())
                .doesNotContain("X-Amz-Signature")
                .contains("[URL_REDACTED]");

        // #12: PURGING with recent updatedAt still keeps durable 8d supersededAt quiet horizon intact!
        var expiredPurgeSup = byPkgId.get(purgingExpiredSuperseded.getId());
        assertThat(expiredPurgeSup.category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.PURGING_CLAIM_EXPIRED);
        assertThat(expiredPurgeSup.purgingClaimActive()).isFalse();
        assertThat(expiredPurgeSup.purgingClaimExpired()).isTrue();
        assertThat(expiredPurgeSup.retentionOrClaimEligibleNow()).isTrue();
        assertThat(expiredPurgeSup.quietHorizonAssessment())
                .isEqualTo(HlsPurgeDiagnosticsService.QuietHorizonAssessment.TARGET_SATISFIED_PLANNING_ONLY);
        assertThat(expiredPurgeSup.recordedPurgeErrorClassification()).isEqualTo("Timeout");

        assertThat(byPkgId.get(readyPkg.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.READY_PROTECTED);
        assertThat(byPkgId.get(processingPkg.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.PROCESSING_PROTECTED);
        assertThat(byPkgId.get(purgedPkg.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.PURGED_TOMBSTONE);

        // #13: Missing purgeAfter and foreign provider MUST return NOT_VERIFIABLE and NOT eligible
        assertThat(byPkgId.get(missingPurgeAfter.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.NOT_VERIFIABLE);
        assertThat(byPkgId.get(missingPurgeAfter.getId()).retentionOrClaimEligibleNow()).isFalse();
        assertThat(byPkgId.get(foreignProvider.getId()).category())
                .isEqualTo(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.NOT_VERIFIABLE);
        assertThat(byPkgId.get(foreignProvider.getId()).retentionOrClaimEligibleNow()).isFalse();

        assertThat(snapshot.candidates()).allSatisfy(a -> assertThat(a.remoteDeletionPermitted()).isFalse());
    }
}
