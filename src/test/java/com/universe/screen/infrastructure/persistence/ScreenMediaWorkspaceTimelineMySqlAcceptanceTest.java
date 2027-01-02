package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionOwnershipService;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsIncrementalRenditionContractService;
import com.universe.media.application.hls.MediaHlsOperationsQueueContractService;
import com.universe.media.application.hls.MediaSourceIntakeContractService;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.hls.MediaWorkerHealthContractService;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaSourceAction;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.MediaWorkerNodeProperties;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaSourceIntakePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaWorkerNodePersistenceAdapter;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.ScreenMediaWorkspaceView;
import com.universe.screen.application.usecase.GetScreenMediaWorkspaceUseCase.WorkspaceOperationView;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.screen.infrastructure.media.ScreenMediaOperationsAdapter;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeAdapter;
import com.universe.screen.infrastructure.media.ScreenWorkerHealthAdapter;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Non-destructive real MySQL 8 acceptance &amp; SQL/EXPLAIN verification suite for
 * {@code MS08-MEDIA-UX-TIMELINE02} (strictly confined to {@code 127.0.0.1:3306/kiemlai_test}).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.flyway.enabled=true",
        "media.hls.incremental-renditions.enabled=true"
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
        MediaSourceIntakePersistenceAdapter.class,
        MediaWorkerNodePersistenceAdapter.class,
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
        HlsRenditionStorageAccountingService.class,
        HlsDeliveryAvailabilityAndRecoveryService.class,
        CompleteVerifiedIncrementalHlsPublicationUseCase.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        RollbackHlsVideoPackageUseCase.class,
        MediaHlsIncrementalRenditionContractService.class,
        MediaHlsOperationsQueueContractService.class,
        MediaSourceIntakeContractService.class,
        MediaWorkerHealthContractService.class,
        ScreenMediaOperationsAdapter.class,
        ScreenSourceIntakeAdapter.class,
        ScreenWorkerHealthAdapter.class,
        GetScreenMediaWorkspaceUseCase.class,
        ScreenMediaWorkspaceTimelineMySqlAcceptanceTest.TestWiringConfig.class
})
@DisplayName("MS08-MEDIA-UX-TIMELINE02 Real MySQL Acceptance: Unified Read Model, Deduplication, Pagination, Bounded SQL & EXPLAIN")
class ScreenMediaWorkspaceTimelineMySqlAcceptanceTest {

    private static final Instant T0 = Instant.parse("2027-01-01T12:00:00Z");
    private static final AtomicReference<Instant> CLOCK_REF = new AtomicReference<>(T0);

    @DynamicPropertySource
    static void registerValidatedMySqlProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired private MediaSourceIntakeRepositoryPort intakeRepository;
    @Autowired private MediaWorkerNodeRepositoryPort workerNodeRepository;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private GetScreenMediaWorkspaceUseCase workspaceUseCase;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdJobIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdIntakeIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdReplIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());
    private final List<String> createdWorkerIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setup() throws Exception {
        CLOCK_REF.set(T0);
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanup() {
        for (UUID id : new ArrayList<>(createdReplIds)) {
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE id = ?", id.toString());
        }
        for (UUID id : new ArrayList<>(createdIntakeIds)) {
            jdbcTemplate.update("DELETE FROM media_source_intakes WHERE id = ?", id.toString());
        }
        for (UUID id : new ArrayList<>(createdJobIds)) {
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE id = ?", id.toString());
        }
        for (UUID id : new ArrayList<>(createdEntryIds)) {
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", id.toString());
        }
        for (UUID id : new ArrayList<>(createdTitleIds)) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", id.toString());
        }
        for (UUID id : new ArrayList<>(createdAssetIds)) {
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", id.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", id.toString());
        }
        for (String wid : new ArrayList<>(createdWorkerIds)) {
            jdbcTemplate.update("DELETE FROM media_worker_nodes WHERE worker_id = ?", wid);
        }
        createdReplIds.clear();
        createdIntakeIds.clear();
        createdJobIds.clear();
        createdEntryIds.clear();
        createdTitleIds.clear();
        createdAssetIds.clear();
        createdWorkerIds.clear();
    }

    @Test
    @DisplayName("Mixed operations across MySQL tables: zero double-counting, deterministic multi-page pagination, search, bounded SQL count, and EXPLAIN verification")
    void mixedOperationsPaginationDeduplicationBoundedSqlAndExplain() {
        String runTag = "tl02-" + UUID.randomUUID().toString().substring(0, 8);
        StorageProviderId provider = StorageProviderId.of("prov-" + runTag);

        // Register a live worker heartbeat
        String workerId = "worker-" + runTag;
        workerNodeRepository.upsert(new MediaWorkerNode(
                workerId, "Kali Timeline02 Worker", "MEDIA_WORKER", "ms08-timeline02", 1,
                "worker-kali-01-sources", true, 0, 0, 1, 1,
                120_000_000_000L, 500_000_000_000L, 60_000_000_000L, 120_000_000_000L,
                1_000_000_000L, 1, "HEALTHY", null, T0, "HEALTHY", true, true, null,
                T0.minusSeconds(5), T0.minusSeconds(3600), T0.minusSeconds(5)
        ));
        createdWorkerIds.add(workerId);

        UUID titleId = UUID.randomUUID();
        titleRepository.save(ScreenTitle.createDraft(
                titleId, "kiem-lai-" + runTag, "Kiếm Lai " + runTag,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        ));
        createdTitleIds.add(titleId);

        // 1. Ep 1: Active LEASED packaging job + linked completed intake (must merge into 1 JOB op!)
        UUID a1 = createVideoAsset(provider, runTag, 1);
        UUID e1 = createEntry(titleId, runTag, 1, a1, ScreenPublicationStatus.DRAFT);
        MediaVideoPackagingJob j1 = createJobUseCase.execute(a1, MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        createdJobIds.add(j1.getId());
        claimJobUseCase.claimNext(workerId, Duration.ofMinutes(5), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 6, MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.onlyProvider(provider));
        // Historical superseded failed intake on Ep 1 + newer completed intake handed off to j1
        MediaSourceIntake ep1OldFail = MediaSourceIntake.createRemoteUploadIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-oldfail-" + runTag, "admin", "SCREEN",
                titleId, e1, "Tập 1", 1, workerId, "worker-kali-01-sources",
                "Ep1_old.mp4", 1024L, "2160p", "efficient-h264-v1", false, T0.plusSeconds(3600), T0.minusSeconds(120)
        );
        ep1OldFail.markFailed("SCREEN_ENTRY_VIDEO_ALREADY_ATTACHED", "Old failure", false, T0.minusSeconds(100));
        intakeRepository.save(ep1OldFail);
        createdIntakeIds.add(ep1OldFail.getId());

        MediaSourceIntake ep1DoneIntake = MediaSourceIntake.createWorkerLibraryIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-done1-" + runTag, "admin", "SCREEN",
                titleId, e1, "Tập 1", 1, workerId, "worker-kali-01-sources",
                "uploads/Ep1.mp4", "Ep1.mp4", 1024L, "2160p", "efficient-h264-v1", false, T0.minusSeconds(80)
        );
        ep1DoneIntake.claimForValidation(workerId, Duration.ofMinutes(5), T0.minusSeconds(75));
        ep1DoneIntake.markSourceVerified("uploads/Ep1.mp4", "1".repeat(64), 1200.0, 3840, 2160, "h264", T0.minusSeconds(70));
        ep1DoneIntake.markPackagingJobCreated(a1, UUID.randomUUID(), j1.getId(), T0.minusSeconds(60));
        intakeRepository.save(ep1DoneIntake);
        createdIntakeIds.add(ep1DoneIntake.getId());

        // 2. Ep 2: PENDING packaging job
        UUID a2 = createVideoAsset(provider, runTag, 2);
        createEntry(titleId, runTag, 2, a2, ScreenPublicationStatus.DRAFT);
        MediaVideoPackagingJob j2 = createJobUseCase.execute(a2, MediaVideoPackagingMode.HYBRID, "1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        createdJobIds.add(j2.getId());

        // 3. Ep 3: Unattached entry with WAITING_FOR_TRANSFER intake (searchable by title even without video asset!)
        UUID e3 = createEntry(titleId, runTag, 3, null, ScreenPublicationStatus.DRAFT);
        MediaSourceIntake ep3Wait = MediaSourceIntake.createRemoteUploadIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-wait3-" + runTag, "admin", "SCREEN",
                titleId, e3, "Tập 3", 3, workerId, "worker-kali-01-sources",
                "Ep3_" + runTag + ".mp4", 2048L, "2160p", "efficient-h264-v1", false, T0.plusSeconds(3600), T0.minusSeconds(30)
        );
        intakeRepository.save(ep3Wait);
        createdIntakeIds.add(ep3Wait.getId());

        // 4. Ep 4: Genuine unresolved INTAKE_FAILED
        UUID e4 = createEntry(titleId, runTag, 4, null, ScreenPublicationStatus.DRAFT);
        MediaSourceIntake ep4Fail = MediaSourceIntake.createRemoteUploadIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-fail4-" + runTag, "admin", "SCREEN",
                titleId, e4, "Tập 4", 4, workerId, "worker-kali-01-sources",
                "Ep4_" + runTag + ".mp4", 2048L, "2160p", "efficient-h264-v1", false, T0.plusSeconds(3600), T0.minusSeconds(40)
        );
        ep4Fail.markFailed("UNSUPPORTED_MEDIA_SOURCE", "Resolution too low", true, T0.minusSeconds(20));
        intakeRepository.save(ep4Fail);
        createdIntakeIds.add(ep4Fail.getId());

        // 5. Ep 5: PUBLISHED entry with READY_FOR_CUTOVER staged replacement + linked SUCCEEDED job (must NOT duplicate!)
        UUID a5Live = createVideoAsset(provider, runTag, 50);
        UUID a5Cand = createVideoAsset(provider, runTag, 51);
        UUID e5 = createEntry(titleId, runTag, 5, a5Live, ScreenPublicationStatus.PUBLISHED);
        MediaVideoPackagingJob j5 = createJobUseCase.execute(a5Cand, MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        createdJobIds.add(j5.getId());
        Instant t5Done = T0.plusSeconds(10);
        jdbcTemplate.update("UPDATE media_video_packaging_jobs SET status = 'SUCCEEDED', completed_at = ?, updated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(t5Done), java.sql.Timestamp.from(t5Done), j5.getId().toString());
        ScreenEntryVideoReplacement r5 = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), e5, "repl5-" + runTag, "a".repeat(64),
                null, 1L, "owner-1", T0.plusSeconds(300), 1L,
                a5Live, 1, a5Cand, 1, "uploads/Ep5_new.mp4", 4096L, T0.toEpochMilli(), 0,
                null, "5".repeat(64), 1200L, "2160p",
                UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, j5.getId(), T0,
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null, "admin", null, null,
                T0, t5Done, t5Done,
                null, null, null, null, 0L
        );
        replacementRepository.save(r5);
        createdReplIds.add(r5.getId());

        // 6. Ep 6: Same-source relocation with NO new packaging job
        UUID a6 = createVideoAsset(provider, runTag, 6);
        UUID e6 = createEntry(titleId, runTag, 6, a6, ScreenPublicationStatus.PUBLISHED);
        MediaSourceIntake ep6Reloc = MediaSourceIntake.createWorkerLibraryIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-reloc6-" + runTag, "admin", "SCREEN",
                titleId, e6, "Tập 6", 6, workerId, "worker-kali-01-sources",
                "uploads/Ep6.mp4", "Ep6.mp4", 1024L, "2160p", "efficient-h264-v1", false, T0.minusSeconds(45)
        ).withSourceAction(MediaSourceAction.RELOCATE_SAME_SOURCE);
        ep6Reloc.claimForValidation(workerId, Duration.ofMinutes(5), T0.minusSeconds(40));
        ep6Reloc.markSourceVerified("uploads/Ep6.mp4", "6".repeat(64), 1200.0, 3840, 2160, "h264", T0.minusSeconds(35));
        ep6Reloc.markSourceRelocatedOrBoundIfOwned(a6, UUID.randomUUID(), null, workerId, ep6Reloc.getLeaseGeneration(), T0.minusSeconds(25));
        intakeRepository.save(ep6Reloc);
        createdIntakeIds.add(ep6Reloc.getId());

        CLOCK_REF.set(T0.plusSeconds(15));

        // Measure bounded Hibernate SQL statement count for ONE getWorkspace() call
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();

        ScreenMediaWorkspaceView page0 = workspaceUseCase.getWorkspace("ALL", runTag, 0, 3, 20);
        long sqlCountPage0 = stats.getPrepareStatementCount();
        stats.clear();
        ScreenMediaWorkspaceView page1 = workspaceUseCase.getWorkspace("ALL", runTag, 1, 3, 20);
        long sqlCountPage1 = stats.getPrepareStatementCount();
        stats.clear();
        ScreenMediaWorkspaceView unfiltered = workspaceUseCase.getWorkspace("ALL", "", 0, 20, 20);
        long sqlCountUnfiltered = stats.getPrepareStatementCount();
        stats.clear();
        ScreenMediaWorkspaceView unfilteredPollNoHistory = workspaceUseCase.getWorkspace("ALL", "", 0, 20, 20, false);
        long sqlCountUnfilteredPollNoHistory = stats.getPrepareStatementCount();
        stats.clear();
        ScreenMediaWorkspaceView searchPollNoHistory = workspaceUseCase.getWorkspace("ALL", runTag, 0, 3, 20, false);
        long sqlCountSearchPollNoHistory = stats.getPrepareStatementCount();
        System.out.println("CORRECTIVE01_MYSQL_SQL_COUNTS: searchPage0=" + sqlCountPage0
                + ", searchPage1=" + sqlCountPage1
                + ", searchPollNoHistory=" + sqlCountSearchPollNoHistory
                + ", unfilteredPage0=" + sqlCountUnfiltered
                + ", unfilteredPollNoHistory=" + sqlCountUnfilteredPollNoHistory);

        // Verify total unified operations for runTag = 6 (j1, j2, ep3Wait, ep4Fail, r5, ep6Reloc) — ZERO duplicates!
        assertThat(page0.totalElements()).isEqualTo(6L);
        assertThat(page0.totalPages()).isEqualTo(2);
        assertThat(page0.items()).hasSize(3);
        assertThat(page1.items()).hasSize(3);

        List<String> combinedIds = new ArrayList<>();
        page0.items().forEach(o -> combinedIds.add(o.operationId()));
        page1.items().forEach(o -> combinedIds.add(o.operationId()));
        assertThat(combinedIds).hasSize(6).doesNotHaveDuplicates();
        assertThat(combinedIds).containsExactlyInAnyOrder(
                "JOB:" + j1.getId(),
                "JOB:" + j2.getId(),
                "INT:" + ep3Wait.getId(),
                "INT:" + ep4Fail.getId(),
                "REPL:" + r5.getId(),
                "INT:" + ep6Reloc.getId()
        );
        // Active LEASED j1 must appear first on page 0
        assertThat(page0.items().get(0).operationId()).isEqualTo("JOB:" + j1.getId());
        assertThat(page0.items().get(0).intakeId()).isEqualTo(ep1DoneIntake.getId());
        // Superseded ep1OldFail MUST NOT appear in active items
        assertThat(combinedIds).doesNotContain("INT:" + ep1OldFail.getId());
        // Linked j5 MUST NOT appear separately from r5
        assertThat(combinedIds).doesNotContain("JOB:" + j5.getId());
        // Bounded SQL count (strictly O(1) constant across pages, reduced vs TIMELINE02 baseline 24/26!)
        assertThat(sqlCountPage0).isEqualTo(sqlCountPage1);
        assertThat(sqlCountUnfiltered).isLessThanOrEqualTo(22L);
        assertThat(sqlCountUnfilteredPollNoHistory).isLessThan(sqlCountUnfiltered);
        assertThat(sqlCountSearchPollNoHistory).isLessThan(sqlCountPage0);
        assertThat(unfilteredPollNoHistory.historyLoaded()).isFalse();
        assertThat(unfilteredPollNoHistory.history()).isEmpty();
        assertThat(unfilteredPollNoHistory.summary().historyCount()).isEqualTo(unfiltered.summary().historyCount());
        assertThat(unfiltered.workerHealth().telemetryAvailable()).isTrue();
        assertThat(unfiltered.summary().countsExact()).isTrue();

        // Verify EXPLAIN plans on hot workspace queries against real MySQL 8 schema
        List<Map<String, Object>> expUnresolved = jdbcTemplate.queryForList("""
                EXPLAIN SELECT COUNT(f.id) FROM media_source_intakes f
                WHERE f.status = 'INTAKE_FAILED'
                  AND (f.consumer_target_id IS NULL OR NOT EXISTS (
                      SELECT 1 FROM media_source_intakes c
                      WHERE c.consumer_target_id = f.consumer_target_id
                        AND c.status = 'PACKAGING_JOB_CREATED'
                        AND c.id <> f.id
                        AND COALESCE(c.completed_at, c.updated_at) > COALESCE(f.updated_at, f.created_at)
                        AND c.created_at >= f.created_at
                  ))
                """);
        List<Map<String, Object>> expByJob = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM media_source_intakes WHERE packaging_job_id IN (?, ?)",
                j1.getId().toString(), j5.getId().toString()
        );
        List<Map<String, Object>> expReplByJob = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM screen_entry_video_replacements WHERE packaging_job_id IN (?)",
                j5.getId().toString()
        );
        List<Map<String, Object>> expOpsJobs = jdbcTemplate.queryForList("""
                EXPLAIN SELECT * FROM media_video_packaging_jobs
                WHERE packaging_mode = 'HYBRID'
                ORDER BY updated_at DESC, id DESC LIMIT 20
                """);
        System.out.println("EXPLAIN_UNRESOLVED_FAILED=" + expUnresolved);
        System.out.println("EXPLAIN_INTAKE_BY_JOB=" + expByJob);
        System.out.println("EXPLAIN_REPL_BY_JOB=" + expReplByJob);
        System.out.println("EXPLAIN_OPS_JOBS=" + expOpsJobs);

        assertThat(expUnresolved).isNotEmpty();
        assertThat(expByJob.get(0).get("key")).isEqualTo("idx_media_source_intakes_packaging_job");
        assertThat(expReplByJob.get(0).get("key")).isEqualTo("uq_screen_vid_repl_packaging_job");
    }

    @Test
    @DisplayName("CORRECTIVE01 Real MySQL Boundary: 51 packaging jobs reachable across 3 pages (legacy /api/jobs stays <=50), CUTOVER_COMMITTED no double-count, standalone FAILED replacement counted, older search target found behind 105 newer intakes, and new query EXPLAINs")
    void realMySqlBoundary51JobsCountersAndDeepSearch() {
        String runTag = "c01-" + UUID.randomUUID().toString().substring(0, 8);
        StorageProviderId provider = StorageProviderId.of("prov-" + runTag);
        String workerId = "worker-" + runTag;
        workerNodeRepository.upsert(new MediaWorkerNode(
                workerId, "Kali Corrective01 Worker", "MEDIA_WORKER", "ms08-corrective01", 1,
                "worker-kali-01-sources", true, 0, 0, 0, 1,
                120_000_000_000L, 500_000_000_000L, 60_000_000_000L, 120_000_000_000L,
                0L, 0, "HEALTHY", null, T0, "HEALTHY", true, true, null,
                T0.minusSeconds(5), T0.minusSeconds(3600), T0.minusSeconds(5)
        ));
        createdWorkerIds.add(workerId);

        UUID titleId = UUID.randomUUID();
        titleRepository.save(ScreenTitle.createDraft(
                titleId, "kiem-lai-" + runTag, "Kiếm Lai " + runTag,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        ));
        createdTitleIds.add(titleId);

        // 1. Insert 51 HYBRID PENDING packaging jobs under runTag
        for (int i = 1; i <= 51; i++) {
            UUID assetId = createVideoAsset(provider, runTag, i);
            createEntry(titleId, runTag, i, assetId, ScreenPublicationStatus.DRAFT);
            MediaVideoPackagingJob job = createJobUseCase.execute(
                    assetId, MediaVideoPackagingMode.HYBRID, "1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
            );
            createdJobIds.add(job.getId());
        }

        // 2. Verify legacy persistence adapter findOperationsPage STILL clamps to 50!
        var legacyPage = packagingJobRepository.findOperationsPage(MediaVideoPackagingMode.HYBRID, null, null, 0, 200);
        assertThat(legacyPage.size()).isEqualTo(50);
        assertThat(legacyPage.items().size()).isLessThanOrEqualTo(50);

        // 3. Verify all 51 packaging jobs are reachable across pages 0, 1, 2 in unified workspace!
        ScreenMediaWorkspaceView p0 = workspaceUseCase.getWorkspace("WAITING", runTag, 0, 20, 20);
        ScreenMediaWorkspaceView p1 = workspaceUseCase.getWorkspace("WAITING", runTag, 1, 20, 20);
        ScreenMediaWorkspaceView p2 = workspaceUseCase.getWorkspace("WAITING", runTag, 2, 20, 20);
        assertThat(p0.totalElements()).isEqualTo(51L);
        assertThat(p0.reachableElements()).isEqualTo(51);
        assertThat(p0.reachablePages()).isEqualTo(3);
        assertThat(p0.paginationBounded()).isFalse();
        assertThat(p0.items()).hasSize(20);
        assertThat(p1.items()).hasSize(20);
        assertThat(p2.items()).hasSize(11);
        Set<String> ids51 = new java.util.LinkedHashSet<>();
        p0.items().forEach(o -> ids51.add(o.operationId()));
        p1.items().forEach(o -> ids51.add(o.operationId()));
        p2.items().forEach(o -> ids51.add(o.operationId()));
        assertThat(ids51).hasSize(51);

        // 4. CUTOVER_COMMITTED + linked SUCCEEDED job within 24h -> must NOT double-count!
        ScreenMediaWorkspaceView baselineBeforeRepl = workspaceUseCase.getWorkspace("ALL", "", 0, 20, 20, false);
        long baseCompleted = baselineBeforeRepl.summary().recentCompletedCount();
        long baseAttention = baselineBeforeRepl.summary().needsAttentionCount();

        UUID aLiveCut = createVideoAsset(provider, runTag, 201);
        UUID aCandCut = createVideoAsset(provider, runTag, 202);
        UUID eCut = createEntry(titleId, runTag, 201, aLiveCut, ScreenPublicationStatus.PUBLISHED);
        MediaVideoPackagingJob jCut = createJobUseCase.execute(aCandCut, MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        createdJobIds.add(jCut.getId());
        Instant tDone = T0.plusSeconds(5);
        jdbcTemplate.update("UPDATE media_video_packaging_jobs SET status = 'SUCCEEDED', completed_at = ?, updated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(tDone), java.sql.Timestamp.from(tDone), jCut.getId().toString());
        ScreenEntryVideoReplacement rCut = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), eCut, "cut-" + runTag, "a".repeat(64),
                null, 1L, "owner-1", T0.plusSeconds(300), 1L,
                aLiveCut, 1, aCandCut, 1, "uploads/cut_" + runTag + ".mp4", 4096L, T0.toEpochMilli(), 0,
                null, "7".repeat(64), 1200L, "2160p",
                UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jCut.getId(), T0,
                ScreenVideoReplacementStatus.CUTOVER_COMMITTED, null, null, "admin", "admin", null,
                T0, tDone, tDone, tDone, null, null, null, 0L
        );
        replacementRepository.save(rCut);
        createdReplIds.add(rCut.getId());

        // 5. Standalone FAILED replacement (pre-allocated packagingJobId with NO packaging job row) + FAILED replacement WITH FAILED job
        UUID aLiveF1 = createVideoAsset(provider, runTag, 203);
        UUID aCandF1 = createVideoAsset(provider, runTag, 206);
        UUID eFail1 = createEntry(titleId, runTag, 203, aLiveF1, ScreenPublicationStatus.PUBLISHED);
        ScreenEntryVideoReplacement rFailNoJob = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), eFail1, "fail1-" + runTag, "c".repeat(64),
                null, 1L, "owner-1", T0.plusSeconds(300), 1L,
                aLiveF1, 1, aCandF1, 1, "uploads/fail_no_job_" + runTag + ".mp4", 4096L, T0.toEpochMilli(), 0,
                null, "8".repeat(64), 1200L, "2160p",
                UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, UUID.randomUUID(), null,
                ScreenVideoReplacementStatus.FAILED, "AUDIO_TRACK_INVALID", "Candidate audio probe failed", "admin", null, null,
                T0, tDone, null, null, null, tDone, null, 0L
        );
        replacementRepository.save(rFailNoJob);
        createdReplIds.add(rFailNoJob.getId());

        UUID aLiveF2 = createVideoAsset(provider, runTag, 204);
        UUID aCandF2 = createVideoAsset(provider, runTag, 205);
        UUID eFail2 = createEntry(titleId, runTag, 204, aLiveF2, ScreenPublicationStatus.PUBLISHED);
        MediaVideoPackagingJob jFail2 = createJobUseCase.execute(aCandF2, MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3);
        createdJobIds.add(jFail2.getId());
        jdbcTemplate.update("UPDATE media_video_packaging_jobs SET status = 'FAILED', last_error = 'FFmpeg error', updated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(tDone), jFail2.getId().toString());
        ScreenEntryVideoReplacement rFailWithJob = ScreenEntryVideoReplacement.rehydrate(
                UUID.randomUUID(), eFail2, "fail2-" + runTag, "d".repeat(64),
                null, 1L, "owner-1", T0.plusSeconds(300), 1L,
                aLiveF2, 1, aCandF2, 1, "uploads/fail_with_job_" + runTag + ".mp4", 4096L, T0.toEpochMilli(), 0,
                null, "9".repeat(64), 1200L, "2160p",
                UUID.randomUUID(), 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jFail2.getId(), T0,
                ScreenVideoReplacementStatus.FAILED, "PACKAGING_FAILED", "FFmpeg error", "admin", null, null,
                T0, tDone, null, null, null, tDone, null, 0L
        );
        replacementRepository.save(rFailWithJob);
        createdReplIds.add(rFailWithJob.getId());

        CLOCK_REF.set(T0.plusSeconds(20));
        ScreenMediaWorkspaceView afterRepl = workspaceUseCase.getWorkspace("FAILED", runTag, 0, 20, 20);
        // recentCompleted delta = +1 (rCut counted ONCE, NOT +2!)
        assertThat(afterRepl.summary().recentCompletedCount()).isEqualTo(baseCompleted + 1L);
        // needsAttention delta = +2 (rFailNoJob + jFail2/rFailWithJob counted ONCE, NOT +1 and NOT +3!)
        assertThat(afterRepl.summary().needsAttentionCount()).isEqualTo(baseAttention + 2L);
        assertThat(afterRepl.items().stream().map(WorkspaceOperationView::operationId))
                .containsExactlyInAnyOrder("REPL:" + rFailNoJob.getId(), "JOB:" + jFail2.getId());

        // 6. Older matching intake buried behind 105 newer unrelated intakes MUST STILL BE FOUND via SQL search!
        String uniqueOldNeedle = "needle-old-" + runTag;
        UUID oldEntryId = createEntry(titleId, runTag, 500, null, ScreenPublicationStatus.DRAFT);
        MediaSourceIntake oldIntake = MediaSourceIntake.createRemoteUploadIntake(
                UUID.randomUUID(), UUID.randomUUID(), "k-old-" + runTag, "admin", "SCREEN",
                titleId, oldEntryId, "Tập 500", 500, workerId, "worker-kali-01-sources",
                uniqueOldNeedle + ".mp4", 2048L, "1080p", "efficient-h264-v1", false, T0.plusSeconds(3600), T0.minusSeconds(5000)
        );
        intakeRepository.save(oldIntake);
        createdIntakeIds.add(oldIntake.getId());

        for (int k = 1; k <= 105; k++) {
            MediaSourceIntake noise = MediaSourceIntake.createRemoteUploadIntake(
                    UUID.randomUUID(), UUID.randomUUID(), "k-noise-" + k + "-" + runTag, "admin", "SCREEN",
                    titleId, null, "Noise " + k, null, workerId, "worker-kali-01-sources",
                    "unrelated_batch_" + k + ".mp4", 1024L, "1080p", "efficient-h264-v1", false, T0.plusSeconds(3600), T0.minusSeconds(105 - k)
            );
            intakeRepository.save(noise);
            createdIntakeIds.add(noise.getId());
        }

        ScreenMediaWorkspaceView foundOld = workspaceUseCase.getWorkspace("ALL", uniqueOldNeedle, 0, 20, 20);
        assertThat(foundOld.items()).hasSize(1);
        assertThat(foundOld.items().get(0).operationId()).isEqualTo("INT:" + oldIntake.getId());

        // 7. Overflow-safe absurd page input on real MySQL
        ScreenMediaWorkspaceView hugePage = workspaceUseCase.getWorkspace("ALL", runTag, Integer.MAX_VALUE, 20, 20);
        assertThat(hugePage.items()).isEmpty();

        // 8. EXPLAIN verification on new CORRECTIVE01 queries
        List<Map<String, Object>> expJobSummaries = jdbcTemplate.queryForList(
                "EXPLAIN SELECT id, status, completed_at FROM media_video_packaging_jobs WHERE id IN (?, ?)",
                jCut.getId().toString(), jFail2.getId().toString()
        );
        List<Map<String, Object>> expReplAccounting = jdbcTemplate.queryForList(
                "EXPLAIN SELECT id, status, packaging_job_id, cutover_at FROM screen_entry_video_replacements " +
                        "WHERE status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER', 'FAILED') " +
                        "OR (status = 'CUTOVER_COMMITTED' AND cutover_at >= ?) ORDER BY updated_at DESC, id DESC LIMIT 500",
                java.sql.Timestamp.from(T0.minus(Duration.ofHours(24)))
        );
        List<Map<String, Object>> expEntrySearch = jdbcTemplate.queryForList(
                "EXPLAIN SELECT e.id, e.video_media_asset_id FROM screen_entries e JOIN screen_titles t ON t.id = e.title_id " +
                        "WHERE LOWER(e.title) LIKE '%test%' OR LOWER(t.title) LIKE '%test%' ORDER BY e.updated_at DESC, e.id DESC LIMIT 200"
        );
        System.out.println("EXPLAIN_JOB_SUMMARIES_BY_ID=" + expJobSummaries);
        System.out.println("EXPLAIN_REPL_ACCOUNTING=" + expReplAccounting);
        System.out.println("EXPLAIN_ENTRY_BINDINGS_SEARCH=" + expEntrySearch);
        assertThat(expJobSummaries.get(0).get("key")).isEqualTo("PRIMARY");
    }

    private UUID createVideoAsset(StorageProviderId provider, String runTag, int seq) {
        UUID assetId = UUID.randomUUID();
        mediaAssetRepository.save(MediaAsset.registerInitial(
                assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "tl02." + runTag + "." + seq, T0
        ));
        createdAssetIds.add(assetId);
        mediaAssetVersionRepository.save(MediaAssetVersion.create(
                UUID.randomUUID(), assetId, 1,
                new StorageLocation(provider, StorageKey.of("ref/" + assetId + "/Ep" + seq + ".mp4")),
                null, ContentHash.of(String.format("%064d", seq)), MimeType.of("video/mp4"),
                1024L * seq, "Ep" + seq + ".mp4", T0
        ));
        return assetId;
    }

    private UUID createEntry(UUID titleId, String runTag, int ep, UUID assetId, ScreenPublicationStatus status) {
        UUID entryId = UUID.randomUUID();
        ScreenEntry e = status == ScreenPublicationStatus.PUBLISHED
                ? new ScreenEntry(entryId, titleId, "tap-" + ep + "-" + runTag, ScreenEntryType.EPISODE, ep,
                "Tập " + ep, null, assetId, null, 1200L, ScreenPublicationStatus.PUBLISHED, T0, T0, T0)
                : ScreenEntry.createDraft(entryId, titleId, "tap-" + ep + "-" + runTag, ScreenEntryType.EPISODE, ep,
                "Tập " + ep, null, assetId, null, 1200L, T0);
        entryRepository.save(e);
        createdEntryIds.add(entryId);
        return entryId;
    }

    @TestConfiguration
    static class TestWiringConfig {
        @Bean
        ClockPort clockPort() {
            return CLOCK_REF::get;
        }

        @Bean
        HlsStorageHealthGate hlsStorageHealthGate(ClockPort clockPort) {
            return new HlsStorageHealthGate(clockPort);
        }

        @Bean
        MediaWorkerNodeProperties mediaWorkerNodeProperties() {
            return new MediaWorkerNodeProperties(
                    "WEB_ONLY", "worker-test", "Test Worker", "ms08-timeline02", "worker-kali-01-sources",
                    false, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                    false, 1, Duration.ofSeconds(2),
                    false, "https://media.kiemlaiuni.com", "", Duration.ofMinutes(60),
                    "", 16777216L, 21474836480L, 26843545600L, 536870912L, 536870912L,
                    2, 2, Duration.ofHours(24), "http://127.0.0.1:8080"
            );
        }

        @Bean
        MediaUploadTokenService mediaUploadTokenService(MediaWorkerNodeProperties props, ClockPort clockPort) {
            return new MediaUploadTokenService(props, clockPort);
        }
    }
}
