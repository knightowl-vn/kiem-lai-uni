package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionOwnershipService;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsPackagingProgressSnapshot.TierProgress;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Non-destructive real MySQL 8 production-path integration suite for MS08 CP06 / V107 (Corrective01 R7).
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
 * Performs ZERO {@code DROP DATABASE} / destructive resets; cleans up ONLY test-owned UUID fixtures
 * in strict FK-safe order inside {@link #cleanUpTestOwnedFixtures()}.
 *
 * <p>Validates real Hibernate {@code ddl-auto=validate}, Flyway V107 schema, production JPA repositories,
 * production use cases, and real 2-TX InnoDB concurrency across:
 * <ol>
 *   <li>Hibernate {@code ddl-auto=validate} + durable {@link MediaVideoPackagingJob} JPA round-trip
 *       (null legacy selection + all 7 canonical {@code requested_renditions} + bounded progress fields).</li>
 *   <li>Durable {@link ScreenEntryVideoReplacement} JPA round-trip with {@code requested_renditions}.</li>
 *   <li>Real production {@link HeartbeatMediaVideoPackagingJobUseCase#executeWithProgress} fenced UPDATE
 *       (active lease accepted; stale generation &amp; wrong worker rejected with 0 rows updated).</li>
 *   <li>Real 2-TX competing {@link ClaimMediaVideoPackagingJobUseCase} reclaim concurrency + delayed
 *       stale-generation heartbeat/progress callback rejection.</li>
 *   <li>Retry failure progress reset via {@link FailMediaVideoPackagingJobUseCase}.</li>
 *   <li>Real MySQL repackaging transaction behavior: audio-less in-place supersession vs fail-closed
 *       rejection when compatible READY {@code AUDIO_ONLY} depends on the live {@code VIDEO_ONLY} package.</li>
 * </ol>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "media.hls.hybrid.request.enabled=true"
})
@EntityScan(basePackages = {
        "com.universe.screen.infrastructure.persistence",
        "com.universe.media.infrastructure.persistence"
})
@EnableJpaRepositories(basePackages = {
        "com.universe.screen.infrastructure.persistence",
        "com.universe.media.infrastructure.persistence"
})
@Import({
        MediaAssetPersistenceAdapter.class,
        MediaAssetVersionPersistenceAdapter.class,
        MediaVideoHlsPackagePersistenceAdapter.class,
        MediaVideoPackagingJobPersistenceAdapter.class,
        JpaMediaHlsTrackPackageAdapter.class,
        JpaMediaHlsVideoRenditionAdapter.class,
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryVideoReplacementPersistenceAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        ClaimMediaVideoPackagingJobUseCase.class,
        HeartbeatMediaVideoPackagingJobUseCase.class,
        FailMediaVideoPackagingJobUseCase.class,
        HlsPackagingRetentionPolicy.class,
        HlsRenditionOwnershipService.class,
        HlsRenditionRemoteVerificationService.class,
        CompleteVerifiedIncrementalHlsPublicationUseCase.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        MediaHlsHybridPackagingContractService.class,
        ScreenV107ProductionPathsMySQLIntegrationTest.TestWiringConfig.class
})
@DisplayName("MS08 CP06 / V107 Non-Destructive Real MySQL 8 Production-Path Integration (kiemlai_test)")
class ScreenV107ProductionPathsMySQLIntegrationTest {

    private static final String SHA_A = "a".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-09T12:00:00Z");
    private static final StorageProviderId PROVIDER_R2_HLS = StorageProviderId.of("r2-hls");

    private static final AtomicReference<Instant> CLOCK_REF = new AtomicReference<>(T0);
    private StorageProviderId isolatedProviderId;

    @DynamicPropertySource
    static void registerValidatedMySqlProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
    }

    @Autowired
    private DataSource dataSource;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired
    private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired
    private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired
    private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired
    private ScreenTitleRepositoryPort titleRepository;
    @Autowired
    private ScreenEntryRepositoryPort entryRepository;
    @Autowired
    private ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    @Autowired
    private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired
    private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired
    private HeartbeatMediaVideoPackagingJobUseCase heartbeatJobUseCase;
    @Autowired
    private FailMediaVideoPackagingJobUseCase failJobUseCase;
    @Autowired
    private MediaHlsHybridPackagingContractService hybridContractService;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdReplacementIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdPackagingJobIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyTargetAndResetClock() throws Exception {
        CLOCK_REF.set(T0);
        isolatedProviderId = StorageProviderId.of("local-v107-" + UUID.randomUUID().toString().substring(0, 8));
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanUpTestOwnedFixtures() {
        List<UUID> titleIds = snapshotIds(createdTitleIds);
        List<UUID> entryIds = snapshotIds(createdEntryIds);
        List<UUID> replacementIds = snapshotIds(createdReplacementIds);
        List<UUID> trackPackageIds = snapshotIds(createdTrackPackageIds);
        List<UUID> packagingJobIds = snapshotIds(createdPackagingJobIds);
        List<UUID> assetIds = snapshotIds(createdAssetIds);

        LinkedHashSet<UUID> ownedEntryIds = new LinkedHashSet<>(entryIds);
        for (UUID titleId : titleIds) {
            List<String> childEntryIds = jdbcTemplate.queryForList(
                    "SELECT id FROM screen_entries WHERE title_id = ?",
                    String.class,
                    titleId.toString()
            );
            for (String childEntryId : childEntryIds) {
                ownedEntryIds.add(UUID.fromString(childEntryId));
            }
        }

        // 1. Screen children strictly BEFORE screen_entries and screen_titles
        for (UUID replId : replacementIds) {
            jdbcTemplate.update(
                    "UPDATE screen_entry_video_replacements SET supersedes_replacement_id = NULL WHERE id = ? OR supersedes_replacement_id = ?",
                    replId.toString(), replId.toString()
            );
        }
        for (UUID entryId : ownedEntryIds) {
            jdbcTemplate.update(
                    "UPDATE screen_entry_video_replacements SET supersedes_replacement_id = NULL WHERE screen_entry_id = ?",
                    entryId.toString()
            );
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entryId.toString());
        }
        for (UUID replId : replacementIds) {
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE id = ?", replId.toString());
        }
        for (UUID titleId : titleIds) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }

        // 2. Media children strictly BEFORE parents: AUDIO_ONLY before VIDEO_ONLY; jobs before legacy packages; versions before assets
        for (UUID pkgId : trackPackageIds) {
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE target_video_package_id = ?", pkgId.toString());
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'AUDIO_ONLY'", assetId.toString());
        }
        for (UUID pkgId : trackPackageIds) {
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", pkgId.toString());
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", assetId.toString());
        }
        for (UUID jobId : packagingJobIds) {
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE id = ?", jobId.toString());
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
        }

        createdTitleIds.clear();
        createdEntryIds.clear();
        createdReplacementIds.clear();
        createdTrackPackageIds.clear();
        createdPackagingJobIds.clear();
        createdAssetIds.clear();
    }

    @Test
    @Order(1)
    @DisplayName("P1: Hibernate ddl-auto=validate + durable MediaVideoPackagingJob JPA round-trip across null and all 7 canonical renditions")
    void durablePackagingJobJpaRoundTripCoversNullAndAllSevenCanonicalRenditions() {
        List<String> valuesToVerify = new ArrayList<>();
        valuesToVerify.add(null);
        valuesToVerify.addAll(HlsRequestedRenditions.CANONICAL_CSV_VALUES);

        for (String canonical : valuesToVerify) {
            UUID assetId = seedActiveVideoAsset("v107.p1." + (canonical == null ? "null" : canonical));
            MediaVideoPackagingJob created = createJobUseCase.execute(
                    assetId, MediaVideoPackagingMode.HYBRID, canonical, MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS
            );
            createdPackagingJobIds.add(created.getId());

            MediaVideoPackagingJob reloaded = packagingJobRepository.findById(created.getId()).orElseThrow();
            assertThat(reloaded.getRequestedRenditions()).isEqualTo(canonical);
            assertThat(reloaded.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.QUEUED);
            assertThat(reloaded.getProgressPercent()).isNull();
            assertThat(reloaded.getProgressJson()).isNull();
        }
    }

    @Test
    @Order(2)
    @DisplayName("P2: Durable ScreenEntryVideoReplacement JPA round-trip with null and canonical requested_renditions")
    void durableStagedReplacementJpaRoundTripCoversRequestedRenditions() {
        UUID liveVideoId = seedActiveVideoAsset("v107.p2.live");
        UUID titleId = seedPublishedTitle("v107-p2-" + UUID.randomUUID().toString().substring(0, 8));
        UUID entryId = seedPublishedEntry(titleId, liveVideoId, "ep-1");

        UUID replId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        ScreenEntryVideoReplacement repl = ScreenEntryVideoReplacement.stageNew(
                replId,
                entryId,
                "v107-p2-idemp-" + replId.toString().substring(0, 8),
                SHA_A,
                null,
                1L,
                "prep-owner-1",
                T0.plusSeconds(300),
                liveVideoId,
                1,
                UUID.randomUUID(),
                "ep1-4k.mp4",
                100_000L,
                T0.toEpochMilli(),
                0,
                "fk-v107-p2",
                1200L,
                "2160p,1080p",
                UUID.randomUUID(),
                "zh",
                "Âm thanh gốc",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                false,
                UUID.randomUUID(),
                "admin-v107",
                T0
        );
        replacementRepository.save(repl);

        ScreenEntryVideoReplacement reloaded = replacementRepository.findById(replId).orElseThrow();
        assertThat(reloaded.getRequestedRenditions()).isEqualTo("2160p,1080p");
    }

    @Test
    @Order(3)
    @DisplayName("P3: Production HeartbeatMediaVideoPackagingJobUseCase fenced UPDATE persists progress for active generation and rejects stale generation / wrong worker")
    void productionHeartbeatUseCaseEnforcesLeaseGenerationFencingInMySQL() {
        UUID assetId = seedActiveVideoAsset("v107.p3.hb");
        MediaVideoPackagingJob job = createJobUseCase.execute(
                assetId, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3
        );
        createdPackagingJobIds.add(job.getId());

        ClaimedVideoPackagingLease lease = claimSpecificJob("worker-a", job.getId(), Duration.ofMinutes(5));
        assertThat(lease.leaseGeneration()).isEqualTo(1L);
        assertThat(lease.requestedRenditions()).isEqualTo("2160p,1080p");

        CLOCK_REF.set(T0.plusSeconds(15));
        HlsPackagingProgressSnapshot snap = new HlsPackagingProgressSnapshot(
                1,
                HlsPackagingProgressPhase.ENCODING_VIDEO,
                null,
                42,
                252.0,
                600.0,
                1.4,
                32.0,
                248L,
                List.of("2160p", "1080p"),
                List.of(new TierProgress("2160p", 40, 38, "ENCODING"), new TierProgress("1080p", 40, 39, "ENCODING")),
                77,
                220_000_000L,
                3,
                18_000_000L,
                2,
                false,
                CLOCK_REF.get().toEpochMilli(),
                CLOCK_REF.get().toEpochMilli()
        );

        // Wrong worker -> rejected (0 rows updated)
        boolean wrongWorker = heartbeatJobUseCase.executeWithProgress(
                job.getId(), MediaVideoPackagingMode.HYBRID, "worker-rogue", 1L, Duration.ofMinutes(5), snap
        );
        assertThat(wrongWorker).isFalse();

        // Wrong generation -> rejected (0 rows updated)
        boolean wrongGen = heartbeatJobUseCase.executeWithProgress(
                job.getId(), MediaVideoPackagingMode.HYBRID, "worker-a", 99L, Duration.ofMinutes(5), snap
        );
        assertThat(wrongGen).isFalse();

        // Active lease -> accepted (1 row updated)
        boolean activeOk = heartbeatJobUseCase.executeWithProgress(
                job.getId(), MediaVideoPackagingMode.HYBRID, "worker-a", 1L, Duration.ofMinutes(5), snap
        );
        assertThat(activeOk).isTrue();

        MediaVideoPackagingJob updated = packagingJobRepository.findById(job.getId()).orElseThrow();
        assertThat(updated.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.ENCODING_VIDEO);
        assertThat(updated.getProgressPercent()).isNull();
        assertThat(HlsPackagingProgressSnapshot.fromJsonOrNull(updated.getProgressJson())).isEqualTo(snap);
        assertThat(updated.getHeartbeatAt()).isEqualTo(T0.plusSeconds(15));
    }

    @Test
    @Order(4)
    @DisplayName("P4: Real 2-TX competing reclaim concurrency + delayed stale-generation progress rejection")
    void competingReclaimConcurrencyAndDelayedStaleProgressCallbackRejection() throws Exception {
        UUID assetId = seedActiveVideoAsset("v107.p4.reclaim");
        MediaVideoPackagingJob job = createJobUseCase.execute(
                assetId, MediaVideoPackagingMode.HYBRID, "1080p,720p", 3
        );
        createdPackagingJobIds.add(job.getId());

        ClaimedVideoPackagingLease gen1 = claimSpecificJob("worker-gen1", job.getId(), Duration.ofSeconds(30));
        assertThat(gen1.leaseGeneration()).isEqualTo(1L);

        // Record gen1 progress before lease expiry
        CLOCK_REF.set(T0.plusSeconds(10));
        HlsPackagingProgressSnapshot gen1Snap = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.ENCODING_VIDEO, null, List.of("1080p", "720p"), CLOCK_REF.get().toEpochMilli()
        );
        assertThat(heartbeatJobUseCase.executeWithProgress(
                job.getId(), MediaVideoPackagingMode.HYBRID, "worker-gen1", 1L, Duration.ofSeconds(30), gen1Snap
        )).isTrue();

        // Advance past lease expiry so gen1 expires; two competing workers race to reclaim in parallel transactions!
        CLOCK_REF.set(T0.plusSeconds(90));
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<ClaimedVideoPackagingLease>> f1 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return claimJobUseCase.claimNext(
                        "worker-reclaim-A", Duration.ofMinutes(5), PROVIDER_R2_HLS, "kiemlai-hls-public",
                        6, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.onlyProvider(isolatedProviderId)
                );
            });
            Future<Optional<ClaimedVideoPackagingLease>> f2 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return claimJobUseCase.claimNext(
                        "worker-reclaim-B", Duration.ofMinutes(5), PROVIDER_R2_HLS, "kiemlai-hls-public",
                        6, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.onlyProvider(isolatedProviderId)
                );
            });
            startGate.countDown();

            Optional<ClaimedVideoPackagingLease> r1 = f1.get(30, TimeUnit.SECONDS);
            Optional<ClaimedVideoPackagingLease> r2 = f2.get(30, TimeUnit.SECONDS);

            // Filter specifically to our test-owned jobId in case unrelated queue entries exist
            List<ClaimedVideoPackagingLease> winnersForThisJob = new ArrayList<>();
            r1.filter(l -> l.jobId().equals(job.getId())).ifPresent(winnersForThisJob::add);
            r2.filter(l -> l.jobId().equals(job.getId())).ifPresent(winnersForThisJob::add);
            assertThat(winnersForThisJob).hasSize(1);
            ClaimedVideoPackagingLease gen2 = winnersForThisJob.get(0);
            assertThat(gen2.leaseGeneration()).isEqualTo(2L);

            // Reclaim MUST have reset stale gen1 progress telemetry cleanly
            MediaVideoPackagingJob afterReclaim = packagingJobRepository.findById(job.getId()).orElseThrow();
            assertThat(afterReclaim.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.PROBING_SOURCE);
            assertThat(afterReclaim.getProgressPercent()).isNull();
            assertThat(afterReclaim.getProgressJson()).isNull();

            // Delayed stale gen1 progress callback MUST be rejected (0 rows updated), leaving gen2 untouched!
            CLOCK_REF.set(T0.plusSeconds(100));
            boolean staleRes = heartbeatJobUseCase.executeWithProgress(
                    job.getId(), MediaVideoPackagingMode.HYBRID, "worker-gen1", 1L, Duration.ofMinutes(5), gen1Snap
            );
            assertThat(staleRes).isFalse();

            MediaVideoPackagingJob stillGen2 = packagingJobRepository.findById(job.getId()).orElseThrow();
            assertThat(stillGen2.getLeaseGeneration()).isEqualTo(2L);
            assertThat(stillGen2.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.PROBING_SOURCE);
            assertThat(stillGen2.getProgressJson()).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(5)
    @DisplayName("P5: FailMediaVideoPackagingJobUseCase retry resets durable progress columns in MySQL")
    void retryFailureResetsProgressColumnsDurably() {
        UUID assetId = seedActiveVideoAsset("v107.p5.retry");
        MediaVideoPackagingJob job = createJobUseCase.execute(
                assetId, MediaVideoPackagingMode.HYBRID, "720p", 3
        );
        createdPackagingJobIds.add(job.getId());

        ClaimedVideoPackagingLease lease = claimSpecificJob("worker-retry", job.getId(), Duration.ofMinutes(5));
        CLOCK_REF.set(T0.plusSeconds(10));
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.ENCODING_VIDEO, null, List.of("720p"), CLOCK_REF.get().toEpochMilli()
        );
        assertThat(heartbeatJobUseCase.executeWithProgress(
                job.getId(), MediaVideoPackagingMode.HYBRID, "worker-retry", lease.leaseGeneration(), Duration.ofMinutes(5), snap
        )).isTrue();

        CLOCK_REF.set(T0.plusSeconds(20));
        MediaVideoPackagingJob retried = failJobUseCase.execute(
                assetId, job.getId(), "worker-retry", lease.leaseGeneration(),
                MediaVideoPackagingMode.HYBRID, PackagingFailureDisposition.TRANSIENT_RETRYABLE,
                "Transient R2 timeout", Duration.ofSeconds(30)
        );
        assertThat(retried.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        MediaVideoPackagingJob reloaded = packagingJobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getProgressPhase()).isEqualTo(HlsPackagingProgressPhase.QUEUED);
        assertThat(reloaded.getProgressPercent()).isNull();
        assertThat(reloaded.getProgressJson()).isNull();
    }

    @Test
    @Order(6)
    @DisplayName("P6: Real MySQL candidate validation and audio-backed live playback continuity fail-closed")
    void repackagingTransactionRespectsAudioBackedLivePlaybackContinuityInMySQL() {
        // Case A: Candidate video validation enforces requested renditions parity against locked job
        UUID draftVideoId = seedActiveVideoAsset("v107.p6.draft");
        UUID draftVerId = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(draftVideoId, 1).orElseThrow().getId();

        MediaVideoPackagingJob draftJob = createJobUseCase.execute(
                draftVideoId, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3
        );
        createdPackagingJobIds.add(draftJob.getId());
        ClaimedVideoPackagingLease draftLease = claimSpecificJob("worker-p6a", draftJob.getId(), Duration.ofMinutes(5));
        assertThat(draftLease.packageId())
                .as("V115 canonical HYBRID lease must not allocate a legacy media_video_hls_packages tracking row")
                .isNull();

        MediaVideoPackagingJob lockedJob = packagingJobRepository.findById(draftJob.getId()).orElseThrow();
        HlsRequestedRenditions expected = HlsRequestedRenditions.fromCanonicalCsvOrNull(lockedJob.getRequestedRenditions());
        String expectedProfile = lockedJob.effectiveEncodingProfile().id();
        String expectedPreset = lockedJob.getEffectiveX264Preset() != null ? lockedJob.getEffectiveX264Preset() : "veryfast";
        int expectedSegDur = lockedJob.getEffectiveSegmentDurationSeconds() != null ? lockedJob.getEffectiveSegmentDurationSeconds() : 6;
        TrackPackageRecord matchingCandidate = buildReadyVideoCandidate(
                draftVideoId, draftVerId,
                "[{\"label\":\"2160p\",\"w\":3840,\"h\":2160,\"segs\":4},{\"label\":\"1080p\",\"w\":1920,\"h\":1080,\"segs\":4}]",
                expectedProfile, expectedPreset, expectedSegDur
        );
        HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(lockedJob, expected, matchingCandidate);

        TrackPackageRecord mismatchedCandidate = buildReadyVideoCandidate(
                draftVideoId, draftVerId,
                "[{\"label\":\"1080p\",\"w\":1920,\"h\":1080,\"segs\":4}]",
                expectedProfile, expectedPreset, expectedSegDur
        );
        assertThatThrownBy(() -> HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(
                lockedJob, expected, mismatchedCandidate
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestedRenditions");

        // Case B: Audio-backed READY VIDEO_ONLY rejects rendition-changing in-place repackaging fail-closed!
        UUID liveVideoId = seedActiveVideoAsset("v107.p6.live");
        UUID liveVideoVerId = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(liveVideoId, 1).orElseThrow().getId();
        UUID liveAudioId = seedActiveAudioAsset("v107.p6.audio");
        UUID liveAudioVerId = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(liveAudioId, 1).orElseThrow().getId();

        TrackPackageRecord liveVideoPkg = seedReadyVideoPackage(liveVideoId, liveVideoVerId, "[{\"label\":\"1080p\",\"w\":1920,\"h\":1080,\"segs\":4}]");
        TrackPackageRecord liveAudioPkg = seedReadyAudioPackage(liveAudioId, liveAudioVerId, liveVideoPkg.id());
        assertThat(trackPackagePort.existsReadyAudioPackageTargetingVideoPackage(liveVideoPkg.id())).isTrue();

        assertThatThrownBy(() -> hybridContractService.requestHybridPackaging(
                liveVideoId,
                List.of(new ExpectedAudioTrackDTO(liveAudioId, "PUBLIC")),
                List.of("2160p", "1080p")
        )).isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("staged video replacement");

        // Live VIDEO_ONLY and AUDIO_ONLY remain 100% READY and compatible!
        assertThat(trackPackagePort.findById(liveVideoPkg.id()).orElseThrow().status()).isEqualTo("READY");
        assertThat(trackPackagePort.findById(liveAudioPkg.id()).orElseThrow().status()).isEqualTo("READY");
    }

    private ClaimedVideoPackagingLease claimSpecificJob(String workerId, UUID targetJobId, Duration leaseDuration) {
        // Scoped to isolatedProviderId so shared kiemlai_test queue residue can never be claimed or mutated
        Optional<ClaimedVideoPackagingLease> claimed = claimJobUseCase.claimNext(
                workerId, leaseDuration, PROVIDER_R2_HLS, "kiemlai-hls-public",
                6, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.onlyProvider(isolatedProviderId)
        );
        assertThat(claimed).as("Expected to claim isolated test job %s", targetJobId).isPresent();
        assertThat(claimed.get().jobId()).isEqualTo(targetJobId);
        return claimed.get();
    }

    private UUID seedActiveVideoAsset(String clientTag) {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, clientTag, T0);
        mediaAssetRepository.save(asset);
        MediaAssetVersion ver = MediaAssetVersion.create(
                UUID.randomUUID(), assetId, 1,
                new StorageLocation(isolatedProviderId, StorageKey.of("ref/" + assetId + "/source.mp4")),
                null, ContentHash.of(SHA_A), MimeType.of("video/mp4"), 1_048_576L, "source.mp4", T0
        );
        mediaAssetVersionRepository.save(ver);
        return assetId;
    }

    private UUID seedActiveAudioAsset(String clientTag) {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.AUDIO, MediaVisibility.PUBLIC, clientTag, T0);
        mediaAssetRepository.save(asset);
        MediaAssetVersion ver = MediaAssetVersion.create(
                UUID.randomUUID(), assetId, 1,
                new StorageLocation(isolatedProviderId, StorageKey.of("ref/" + assetId + "/audio.m4a")),
                null, ContentHash.of(SHA_A), MimeType.of("audio/mp4"), 262_144L, "audio.m4a", T0
        );
        mediaAssetVersionRepository.save(ver);
        return assetId;
    }

    private TrackPackageRecord seedReadyVideoPackage(UUID videoAssetId, UUID verId, String renditionsJson) {
        TrackPackageRecord rec = buildReadyVideoCandidate(videoAssetId, verId, renditionsJson, "compat-h264-v1", "veryfast", 6);
        createdTrackPackageIds.add(rec.id());
        return trackPackagePort.saveNewReadyPackage(rec);
    }

    private TrackPackageRecord buildReadyVideoCandidate(
            UUID videoAssetId,
            UUID verId,
            String renditionsJson,
            String encodingProfile,
            String effectiveX264Preset,
            int segmentDurationSeconds
    ) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, videoAssetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        return new TrackPackageRecord(
                UUID.randomUUID(), videoAssetId, verId, 1, pkgUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", prefix, prefix + "master.m3u8", SHA_A,
                null, segmentDurationSeconds, 120.0, null, null, renditionsJson, "{}", 50_000L, 6, "READY",
                T0, T0, T0, encodingProfile, effectiveX264Preset,
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
    }

    private TrackPackageRecord seedReadyAudioPackage(UUID audioAssetId, UUID verId, UUID targetVideoPkgId) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, audioAssetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        TrackPackageRecord rec = new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, verId, 1, pkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", prefix, prefix + "playlist.m3u8", SHA_A,
                targetVideoPkgId, 6, 120.0, 48000, 2,
                "{\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":4}}",
                "{}", 12_000L, 4, "READY", T0, T0, T0,
                "compat-h264-v1", "veryfast",
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        createdTrackPackageIds.add(rec.id());
        return trackPackagePort.saveNewReadyPackage(rec);
    }

    private UUID seedPublishedTitle(String slug) {
        UUID titleId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        ScreenTitle title = ScreenTitle.createDraft(titleId, slug, "V107 Test Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0);
        title.publish(T0);
        titleRepository.save(title);
        return titleId;
    }

    private UUID seedPublishedEntry(UUID titleId, UUID videoAssetId, String slug) {
        UUID entryId = UUID.randomUUID();
        createdEntryIds.add(entryId);
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, slug, ScreenEntryType.EPISODE, 1, "Tap 1",
                null, videoAssetId, null, 120L, T0.minusSeconds(100)
        );
        entry.publish(T0.minusSeconds(50));
        entryRepository.save(entry);
        return entryId;
    }

    private static List<UUID> snapshotIds(List<UUID> tracked) {
        synchronized (tracked) {
            return new ArrayList<>(new LinkedHashSet<>(tracked));
        }
    }

    @TestConfiguration
    static class TestWiringConfig {
        @Bean
        ClockPort clockPort() {
            return CLOCK_REF::get;
        }
    }
}
