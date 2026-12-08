package com.universe.media.infrastructure.persistence;

import com.universe.media.application.asset.PurgeDeletedMediaAssetCommand;
import com.universe.media.application.asset.PurgeDeletedMediaAssetUseCase;
import com.universe.media.application.asset.PurgeMediaAssetMetadataService;
import com.universe.media.application.hls.ClaimHlsPackagePurgeUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedHlsPackagePurgeLease;
import com.universe.media.application.hls.CompleteHlsPackagePurgeUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsAutoEnqueueProperties;
import com.universe.media.application.hls.HlsPurgeDiagnosticsService;
import com.universe.media.application.hls.OptInHlsPackagingEnqueueCoordinator;
import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.application.storage.MediaStorageCutoverBarrier;
import com.universe.media.application.storage.StorageKeyAllocationService;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        MediaAssetPersistenceAdapter.class,
        MediaAssetVersionPersistenceAdapter.class,
        MediaImageVariantPersistenceAdapter.class,
        MediaVideoHlsPackagePersistenceAdapter.class,
        MediaVideoPackagingJobPersistenceAdapter.class,
        JpaMediaHlsTrackPackageAdapter.class,
        PurgeMediaAssetMetadataService.class,
        CreateMediaVideoPackagingJobUseCase.class,
        OptInHlsPackagingEnqueueCoordinator.class,
        ClaimMediaVideoPackagingJobUseCase.class,
        FailMediaVideoPackagingJobUseCase.class,
        ClaimHlsPackagePurgeUseCase.class,
        CompleteHlsPackagePurgeUseCase.class,
        MediaVideoHlsPurgeDiagnosticsIntegrationTest.TestConfig.class
})
@DisplayName("MS-08 HLS-2B3C2A1: Isolated MySQL Read-Only Purge Planning & Non-Mutation Integration Tests")
class MediaVideoHlsPurgeDiagnosticsIntegrationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-01T00:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId OUTPUT_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final String OUTPUT_BUCKET = "kiemlai-hls-priv";
    private static final ContentHash SHA = ContentHash.of(
            "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
    );

    @TestConfiguration
    static class TestConfig {
        @Bean public AtomicReference<Instant> clockRef() { return new AtomicReference<>(BASE_TIME); }
        @Bean public ClockPort clockPort(AtomicReference<Instant> clockRef) { return clockRef::get; }

        @Bean
        public MediaAssetReferenceCheckPort mediaAssetReferenceCheckPort() {
            return new MediaAssetReferenceCheckPort() {
                @Override public boolean supports(MediaTypeDTO mediaType) { return true; }
                @Override public void ensureNotReferenced(UUID mediaAssetId) {}
            };
        }

        @Bean public StorageKeyAllocationService storageKeyAllocationService() { return Mockito.mock(StorageKeyAllocationService.class); }
        @Bean public MediaStorageCutoverBarrier mediaStorageCutoverBarrier() {
            MediaStorageCutoverBarrier barrier = Mockito.mock(MediaStorageCutoverBarrier.class);
            Mockito.when(barrier.isCutoverActive()).thenReturn(false);
            return barrier;
        }
        @Bean public HlsAutoEnqueueProperties hlsAutoEnqueueProperties() { return new HlsAutoEnqueueProperties(false, false); }

        @Bean
        public HlsPurgeDiagnosticsService hlsPurgeDiagnosticsService(
                HlsPackagePurgeDiagnosticsPort diagnosticsPort,
                ClockPort clockPort
        ) {
            return new HlsPurgeDiagnosticsService(diagnosticsPort, clockPort);
        }
    }

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private AtomicReference<Instant> clockRef;

    @Autowired private MediaAssetPersistenceAdapter assetAdapter;
    @Autowired private MediaAssetVersionPersistenceAdapter versionAdapter;
    @Autowired private MediaImageVariantPersistenceAdapter variantAdapter;
    @Autowired private MediaVideoHlsPackagePersistenceAdapter pkgAdapter;
    @Autowired private MediaVideoPackagingJobPersistenceAdapter jobAdapter;
    @Autowired private JpaMediaHlsTrackPackageAdapter trackPackageAdapter;
    @Autowired private PurgeMediaAssetMetadataService purgeMetadataService;
    @Autowired private ClaimHlsPackagePurgeUseCase claimPurgeUseCase;
    @Autowired private HlsPurgeDiagnosticsService diagnosticsService;

    private final List<UUID> createdAssetIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clockRef.set(BASE_TIME);
        createdAssetIds.clear();
        jdbcTemplate.update("DELETE FROM media_video_packaging_jobs");
        jdbcTemplate.update("DELETE FROM media_video_hls_packages");
    }

    @AfterEach
    void tearDown() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (UUID assetId : createdAssetIds) {
                String id = assetId.toString();
                jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", id);
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", id);
            }
        });
    }

    private record SeededAsset(UUID assetId, UUID versionId) {
    }

    private SeededAsset seedDeletedAssetWithVersion(Instant ts) {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            assetAdapter.save(MediaAsset.rehydrate(
                    assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.DELETED, 1, ts, ts
            ));
            versionAdapter.save(MediaAssetVersion.create(
                    verId, assetId, 1,
                    new StorageLocation(SOURCE_PROVIDER, StorageKey.of("videos/" + assetId + "/v1.mp4")),
                    null, SHA, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"),
                    1024L, "v1.mp4", ts
            ));
        });
        return new SeededAsset(assetId, verId);
    }

    private MediaVideoHlsPackage savePackage(
            UUID assetId,
            UUID verId,
            int attemptNum,
            MediaVideoHlsPackageStatus status,
            Instant createdAt,
            Instant updatedAt,
            Instant supersededAt,
            Instant purgeAfter,
            Long totalSizeBytes
    ) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/" + assetId + "/v1/" + pkgUuid + "/";
        return new TransactionTemplate(transactionManager).execute(s -> pkgAdapter.save(
                MediaVideoHlsPackage.rehydrate(
                        UUID.randomUUID(), assetId, verId, 1, pkgUuid, attemptNum,
                        OUTPUT_PROVIDER, OUTPUT_BUCKET,
                        StorageKey.of(prefix), StorageKey.of(prefix + "master.m3u8"),
                        7, "FMP4", 6,
                        status == MediaVideoHlsPackageStatus.READY ? "[{\"label\":\"720p\"}]" : null,
                        status == MediaVideoHlsPackageStatus.READY ? SHA : null,
                        totalSizeBytes,
                        status == MediaVideoHlsPackageStatus.READY ? 10 : null,
                        status, "err",
                        createdAt,
                        status == MediaVideoHlsPackageStatus.READY ? createdAt.plusSeconds(10) : null,
                        status == MediaVideoHlsPackageStatus.READY ? createdAt.plusSeconds(11) : null,
                        supersededAt,
                        purgeAfter,
                        updatedAt,
                        null
                )
        ));
    }

    @Test
    @DisplayName("C2A1 IT 15, 16, 17, 20: Read-only diagnostics selects indexed candidates, never mutates versions/statuses, and preserves tombstones/asset delete guard")
    void diagnosticsReadsIndexedStateWithoutMutationsAndPreservesTombstones() {
        assertThat(AopUtils.isAopProxy(diagnosticsService)).isTrue();

        Instant now = BASE_TIME.plus(Duration.ofDays(10));
        clockRef.set(now);

        SeededAsset seeded = seedDeletedAssetWithVersion(BASE_TIME);
        UUID assetId = seeded.assetId();
        UUID verId = seeded.versionId();

        MediaVideoHlsPackage failedElapsed = savePackage(
                assetId, verId, 1, MediaVideoHlsPackageStatus.FAILED,
                BASE_TIME, BASE_TIME, null, BASE_TIME.plus(Duration.ofHours(24)), null
        );
        MediaVideoHlsPackage failedNotElapsed = savePackage(
                assetId, verId, 2, MediaVideoHlsPackageStatus.FAILED,
                now.minus(Duration.ofHours(2)), now.minus(Duration.ofHours(2)), null, now.plus(Duration.ofHours(22)), null
        );
        MediaVideoHlsPackage supersededElapsed = savePackage(
                assetId, verId, 3, MediaVideoHlsPackageStatus.SUPERSEDED,
                BASE_TIME, BASE_TIME.plus(Duration.ofDays(1)), BASE_TIME.plus(Duration.ofDays(1)),
                BASE_TIME.plus(Duration.ofDays(8)), 20_480L
        );
        MediaVideoHlsPackage readyProtected = savePackage(
                assetId, verId, 4, MediaVideoHlsPackageStatus.READY,
                BASE_TIME, BASE_TIME, null, null, 40_960L
        );
        MediaVideoHlsPackage purgedTombstone = savePackage(
                assetId, verId, 5, MediaVideoHlsPackageStatus.PURGED,
                BASE_TIME, BASE_TIME.plus(Duration.ofDays(2)), null, null, 10_240L
        );

        // Capture exact DB persistence_version + status + purge_after BEFORE running diagnostics
        List<Map<String, Object>> beforeRows = jdbcTemplate.queryForList(
                "SELECT id, status, persistence_version, purge_after FROM media_video_hls_packages ORDER BY id ASC"
        );

        HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot snapshot = diagnosticsService.generatePlanSnapshot(
                new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(25, 25, 5, true, Duration.ofHours(36))
        );

        assertThat(snapshot.remoteDeletionPermitted()).isFalse();
        assertThat(snapshot.statusCountsExact()).isTrue();
        assertThat(snapshot.eligibleCandidateCountInSample()).isEqualTo(2);
        assertThat(snapshot.categoryCounts().get(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.FAILED_RETENTION_ELAPSED))
                .isEqualTo(1);
        assertThat(snapshot.categoryCounts().get(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.FAILED_RETENTION_NOT_ELAPSED))
                .isEqualTo(1);
        assertThat(snapshot.categoryCounts().get(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.SUPERSEDED_RETENTION_ELAPSED))
                .isEqualTo(1);
        assertThat(snapshot.categoryCounts().get(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.READY_PROTECTED))
                .isEqualTo(1);
        assertThat(snapshot.categoryCounts().get(HlsPurgeDiagnosticsService.HlsPurgeDiagnosticCategory.PURGED_TOMBSTONE))
                .isEqualTo(1);

        // #16 & #17: ZERO persistence version bump and ZERO transition to PURGING
        List<Map<String, Object>> afterRows = jdbcTemplate.queryForList(
                "SELECT id, status, persistence_version, purge_after FROM media_video_hls_packages ORDER BY id ASC"
        );
        assertThat(afterRows).isEqualTo(beforeRows);
        assertThat(pkgAdapter.findById(failedElapsed.getId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.FAILED);
        assertThat(pkgAdapter.findById(failedNotElapsed.getId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.FAILED);
        assertThat(pkgAdapter.findById(supersededElapsed.getId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.SUPERSEDED);
        assertThat(pkgAdapter.findById(readyProtected.getId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);
        assertThat(pkgAdapter.findById(purgedTombstone.getId()).orElseThrow().getStatus()).isEqualTo(MediaVideoHlsPackageStatus.PURGED);

        // #20: PURGED tombstone remains & PurgeDeletedMediaAssetUseCase continues failing closed
        BinaryStoragePort storageSpy = Mockito.mock(BinaryStoragePort.class);
        StorageProviderResolverPort resolver = id -> storageSpy;
        MediaAssetReferenceCheckPort noRefPort = new MediaAssetReferenceCheckPort() {
            @Override public boolean supports(MediaTypeDTO mediaType) { return true; }
            @Override public void ensureNotReferenced(UUID mediaAssetId) {}
        };
        PurgeDeletedMediaAssetUseCase purgeAssetUseCase = new PurgeDeletedMediaAssetUseCase(
                assetAdapter, versionAdapter, variantAdapter, resolver, purgeMetadataService,
                clockRef::get, null, null, List.of(noRefPort), pkgAdapter, jobAdapter, trackPackageAdapter
        );
        assertThatThrownBy(() -> purgeAssetUseCase.execute(new PurgeDeletedMediaAssetCommand(assetId)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HLS packaging jobs or packages exist");
    }

    @Test
    @DisplayName("C2A1 IT 18, 19: Concurrent diagnostics vs ClaimHlsPackagePurgeUseCase runs deadlock-free and enforces bounded snapshot limits")
    void concurrentDiagnosticsAndBoundedLimitUnderManyCandidates() throws Exception {
        Instant now = BASE_TIME.plus(Duration.ofDays(5));
        clockRef.set(now);

        SeededAsset seeded = seedDeletedAssetWithVersion(BASE_TIME);
        UUID assetId = seeded.assetId();
        UUID verId = seeded.versionId();

        for (int i = 1; i <= 5; i++) {
            savePackage(
                    assetId, verId, i, MediaVideoHlsPackageStatus.FAILED,
                    BASE_TIME, BASE_TIME, null, BASE_TIME.plus(Duration.ofHours(24)), null
            );
        }

        // #19: Strict bounded snapshot truncation with limit = 2
        HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot limited = diagnosticsService.generatePlanSnapshot(
                new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(2, 2, 0, false, Duration.ofHours(36))
        );
        assertThat(limited.sampleTruncated()).isTrue();
        assertThat(limited.eligibleCandidateCountInSample()).isLessThanOrEqualTo(3);
        assertThat(limited.statusCountsExact()).isFalse();

        // #18: Concurrent diagnostics alongside ClaimHlsPackagePurgeUseCase succeeds without lock wait or deadlock
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot> diagFuture = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return diagnosticsService.generatePlanSnapshot();
            });
            Future<Optional<ClaimedHlsPackagePurgeLease>> claimFuture = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return claimPurgeUseCase.claimNext(Duration.ofMinutes(5));
            });

            HlsPurgeDiagnosticsService.HlsPurgeDiagnosticSnapshot concurrentSnap = diagFuture.get(10, TimeUnit.SECONDS);
            Optional<ClaimedHlsPackagePurgeLease> claimed = claimFuture.get(10, TimeUnit.SECONDS);

            assertThat(concurrentSnap.remoteDeletionPermitted()).isFalse();
            assertThat(claimed).isPresent();
        } finally {
            pool.shutdownNow();
        }
    }
}
