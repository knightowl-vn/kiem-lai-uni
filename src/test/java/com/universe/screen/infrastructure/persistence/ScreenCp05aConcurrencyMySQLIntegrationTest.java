package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsRenditionOwnershipService;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HlsWorkerSourceLocalityMode;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO;
import com.universe.screen.application.exceptions.ScreenEntryVideoConflictException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalSourceFileFingerprint;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.LocalVideoProbeView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalMediaView;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort.RegisteredLocalVideoAndEmbeddedAudioView;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ArchiveScreenEntryUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.CommitVideoReplacementCutoverCommand;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.screen.infrastructure.media.ScreenHlsAudioTrackTargetAdapter;
import com.universe.screen.infrastructure.media.ScreenHybridPackagingAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.aop.support.AopUtils;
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
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Non-destructive real MySQL 8 concurrency & worker source-locality integration suite (MS08 CP05-A A2 + A5).
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
 * Performs ZERO {@code DROP DATABASE} / schema resets; tracks and removes ONLY test-owned UUID fixtures
 * created during each test in strict foreign-key-safe order.
 *
 * <p>Covers:
 * <ol>
 *   <li>A2: Real MySQL JPQL source-locality claim isolation ({@code CLOUD_ONLY} vs {@code LOCAL_FIRST_ONLY}) without starvation.</li>
 *   <li>C02/C03: Concurrent {@code stageReplacement} with competing keys on the same entry (single winner, clean business conflict).</li>
 *   <li>C06: Concurrent {@code commitCutover} vs {@code ArchiveScreenEntryUseCase} (zero deadlocks, deterministic consistent state).</li>
 *   <li>C07: Concurrent {@code commitCutover} vs {@code commitCutover} (strictly single winner, zero double track mutation).</li>
 *   <li>C10: Concurrent worker completion ({@code completeVerifiedHybridJob}) vs {@code cancelReplacement} (fenced terminal state).</li>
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
        "media.hls.hybrid.request.enabled=true",
        "media.hls.local-first.staged-replacement.enabled=true"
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
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenEntrySubtitlePersistenceAdapter.class,
        ScreenEntryVideoReplacementPersistenceAdapter.class,
        ScreenHlsAudioTrackTargetAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        ClaimMediaVideoPackagingJobUseCase.class,
        HlsRenditionOwnershipService.class,
        HlsRenditionRemoteVerificationService.class,
        CompleteVerifiedIncrementalHlsPublicationUseCase.class,
        MediaHlsHybridPackagingContractService.class,
        ScreenHybridPackagingAdapter.class,
        ArchiveScreenEntryUseCase.class,
        ScreenCp05aConcurrencyMySQLIntegrationTest.TestWiringConfig.class
})
@DisplayName("MS08 CP05-A Non-Destructive Real MySQL 8 Concurrency & Worker Locality Integration (kiemlai_test)")
class ScreenCp05aConcurrencyMySQLIntegrationTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-09T03:00:00Z");
    private static final Instant ISOLATED_QUEUE_DEFAULT_NOW = Instant.parse("2000-01-02T00:00:00Z");
    private static final StorageProviderId LOCAL_SOURCE = LocalFirstSourceStorageProperties.PROVIDER_ID;
    private static final StorageProviderId CLOUD_R2_MOVIE = StorageProviderId.of("r2-movie");
    private static final StorageProviderId CLOUD_B2 = StorageProviderId.of("b2");
    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");

    private static final AtomicReference<Instant> CLOCK_REF = new AtomicReference<>(T0);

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
    private MediaVideoHlsPackageRepositoryPort hlsPackageRepository;
    @Autowired
    private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired
    private ScreenTitleRepositoryPort titleRepository;
    @Autowired
    private ScreenEntryRepositoryPort entryRepository;
    @Autowired
    private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Autowired
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Autowired
    private ScreenEntryVideoReplacementRepositoryPort replacementRepository;
    @Autowired
    private ScreenHybridPackagingPort hybridPackagingPort;
    @Autowired
    private ScreenHlsAudioTrackTargetAdapter audioTrackTargetAdapter;
    @Autowired
    private ClaimMediaVideoPackagingJobUseCase claimPackagingJobUseCase;
    @Autowired
    private CompleteVerifiedIncrementalHlsPublicationUseCase completeIncrementalUseCase;
    @Autowired
    private ArchiveScreenEntryUseCase archiveScreenEntryUseCase;
    @Autowired
    private ScreenMediaVisibilityPort screenMediaVisibilityPort;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdReplacementIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdPackagingJobIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyTargetAndResetClock() throws Exception {
        CLOCK_REF.set(T0);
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

        // 1. Screen child tables strictly BEFORE screen_entries and screen_titles
        for (UUID replId : replacementIds) {
            jdbcTemplate.update(
                    "UPDATE screen_entry_video_replacements SET supersedes_replacement_id = NULL WHERE id = ? OR supersedes_replacement_id = ?",
                    replId.toString(),
                    replId.toString()
            );
        }
        for (UUID entryId : ownedEntryIds) {
            jdbcTemplate.update(
                    "UPDATE screen_entry_video_replacements SET supersedes_replacement_id = NULL WHERE screen_entry_id = ?",
                    entryId.toString()
            );
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_track_visibility_transitions WHERE entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_subtitles WHERE screen_entry_id = ?", entryId.toString());
        }
        for (UUID replId : replacementIds) {
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE id = ?", replId.toString());
        }
        for (UUID entryId : ownedEntryIds) {
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entryId.toString());
        }
        for (UUID titleId : titleIds) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }

        // 2. Media child tables strictly BEFORE media_asset_versions and media_assets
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

    private static List<UUID> snapshotIds(List<UUID> tracked) {
        synchronized (tracked) {
            return new ArrayList<>(new LinkedHashSet<>(tracked));
        }
    }

    @Test
    @Order(1)
    @DisplayName("A2-MySQL: Real InnoDB JPQL source-locality claim isolates local-source vs cloud jobs without starvation")
    void realMySqlSourceLocalityClaimIsolatesLocalAndCloudJobsWithoutStarvation() {
        // Use a verified isolated historical claim window strictly earlier than any pre-existing row
        // in kiemlai_test so this non-destructive test can NEVER claim or mutate unrelated jobs.
        Instant isolatedNow = resolveVerifiedIsolatedClaimClockNow();
        CLOCK_REF.set(isolatedNow);

        // Seed: older LEGACY local-source, older HYBRID local-source, and younger HYBRID cloud r2-movie
        SeededPackagingFixture legacyLocalJob = seedPendingJob(
                LOCAL_SOURCE, MediaVideoPackagingMode.LEGACY, isolatedNow.minusSeconds(200)
        );
        SeededPackagingFixture localJob = seedPendingJob(
                LOCAL_SOURCE, MediaVideoPackagingMode.HYBRID, isolatedNow.minusSeconds(120)
        );
        SeededPackagingFixture cloudJob = seedPendingJob(
                CLOUD_R2_MOVIE, MediaVideoPackagingMode.HYBRID, isolatedNow.minusSeconds(30)
        );

        // 1. Cloud worker (localFirstEnabled=false -> EXCLUDE local-source) claims ONLY cloudJob
        //    even though older HYBRID localJob sits ahead of it in the queue.
        HlsWorkerSourceLocalityFilter cloudOnly = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(false);
        Optional<ClaimedVideoPackagingLease> cloudClaim = claimPackagingJobUseCase.claimNext(
                "mysql-cloud-worker", Duration.ofMinutes(5), R2_HLS, "kiemlai-hls-pub", 6,
                MediaVideoPackagingMode.HYBRID, cloudOnly
        );
        assertThat(cloudClaim).isPresent();
        assertThat(cloudClaim.get().jobId()).isEqualTo(cloudJob.jobId);

        // Canonical local-source job was NEVER touched by the cloud worker
        MediaVideoPackagingJob untouchedLocal = packagingJobRepository.findById(localJob.jobId).orElseThrow();
        assertThat(untouchedLocal.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(untouchedLocal.getAttemptCount()).isZero();
        assertThat(untouchedLocal.getLeaseOwner()).isNull();

        // Second cloud-worker claim returns empty: cloud worker NEVER claims canonical local-source jobs
        assertThat(claimPackagingJobUseCase.claimNext(
                "mysql-cloud-worker", Duration.ofMinutes(5), R2_HLS, "kiemlai-hls-pub", 6,
                MediaVideoPackagingMode.HYBRID, cloudOnly
        )).isEmpty();

        // 2. Seed an older cloud B2 job strictly ahead of localJob; local-first worker must still
        //    skip cloud B2 + LEGACY jobs and claim localJob without starvation.
        SeededPackagingFixture olderCloudB2Job = seedPendingJob(
                CLOUD_B2, MediaVideoPackagingMode.HYBRID, isolatedNow.minusSeconds(150)
        );

        HlsWorkerSourceLocalityFilter localOnly = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(true);
        Optional<ClaimedVideoPackagingLease> localClaim = claimPackagingJobUseCase.claimNext(
                "mysql-local-worker", Duration.ofMinutes(5), R2_HLS, "kiemlai-hls-pub", 6,
                MediaVideoPackagingMode.HYBRID, localOnly
        );
        assertThat(localClaim).isPresent();
        assertThat(localClaim.get().jobId()).isEqualTo(localJob.jobId);

        // Cloud B2 job and LEGACY local job remain completely untouched
        MediaVideoPackagingJob untouchedB2 = packagingJobRepository.findById(olderCloudB2Job.jobId).orElseThrow();
        assertThat(untouchedB2.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(untouchedB2.getAttemptCount()).isZero();
        assertThat(untouchedB2.getLeaseOwner()).isNull();

        MediaVideoPackagingJob untouchedLegacy = packagingJobRepository.findById(legacyLocalJob.jobId).orElseThrow();
        assertThat(untouchedLegacy.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(untouchedLegacy.getAttemptCount()).isZero();
        assertThat(untouchedLegacy.getLeaseOwner()).isNull();

        // Second local-first-only claim returns empty: local-first worker NEVER claims cloud or LEGACY jobs
        assertThat(claimPackagingJobUseCase.claimNext(
                "mysql-local-worker", Duration.ofMinutes(5), R2_HLS, "kiemlai-hls-pub", 6,
                MediaVideoPackagingMode.HYBRID, localOnly
        )).isEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("C03: Concurrent stageReplacement with competing keys on same entry yields strictly 1 active winner and clean conflict")
    void concurrentStageReplacementWithDifferentKeysYieldsSingleWinner() throws Exception {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:c03", LOCAL_SOURCE);
        UUID titleId = seedPublishedTitle("c03-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "c03-ep-1", 1);

        ManageScreenEntryVideoReplacementUseCase useCase = buildReplacementUseCase(new StubLocalFirstSourcePort());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger businessConflicts = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> runCompetingStage(useCase, titleId, entryId, "c03-key-alpha", "ep-alpha.mp4", ready, go, wins, businessConflicts, unexpectedErrors));
            Future<?> f2 = pool.submit(() -> runCompetingStage(useCase, titleId, entryId, "c03-key-beta", "ep-beta.mp4", ready, go, wins, businessConflicts, unexpectedErrors));
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(wins.get()).isEqualTo(1);
        assertThat(businessConflicts.get()).isEqualTo(1);
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screen_entry_video_replacements WHERE screen_entry_id = ? AND active_candidate_flag = 1",
                Integer.class,
                entryId.toString()
        );
        assertThat(activeCount).isEqualTo(1);
    }

    @Test
    @Order(3)
    @DisplayName("C06: Concurrent commitCutover vs ArchiveScreenEntryUseCase yields zero deadlocks and strictly consistent DB state")
    void concurrentCutoverVsArchiveEntryYieldsDeterministicConsistentState() throws Exception {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:c06-base", LOCAL_SOURCE);
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:c06-cand", LOCAL_SOURCE);
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:c06-orig", LOCAL_SOURCE);
        UUID titleId = seedPublishedTitle("c06-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "c06-ep-1", 1);

        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        UUID readyVidPkgId = seedReadyTrackPackage(candVideoId, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, null, 4);
        seedReadyTrackPackage(candOrigId, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, readyVidPkgId, 3);

        replacementRepository.save(buildReadyReplacement(replId, entryId, "c06-race", baseVideoId, candVideoId, candOrigId, jobId));

        assertThat(AopUtils.isAopProxy(archiveScreenEntryUseCase))
                .as("ArchiveScreenEntryUseCase must run through its Spring @Transactional proxy")
                .isTrue();
        ManageScreenEntryVideoReplacementUseCase replacementUseCase = buildReplacementUseCase(new StubLocalFirstSourcePort());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger cutoverWins = new AtomicInteger();
        AtomicInteger archiveWins = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> cutoverFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    replacementUseCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                            titleId, entryId, replId, 1L, null, null, "owner-admin"
                    ));
                    cutoverWins.incrementAndGet();
                } catch (ScreenVideoReplacementConflictException expectedLoss) {
                    // Valid when archive won first
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
            });
            Future<?> archiveFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    archiveScreenEntryUseCase.execute(titleId, entryId);
                    archiveWins.incrementAndGet();
                } catch (ScreenEntryVideoConflictException expectedStaleRead) {
                    // Valid when cutover changed videoMediaAssetId between preliminary read and FOR UPDATE lock
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
            });
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            cutoverFuture.get(30, TimeUnit.SECONDS);
            archiveFuture.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(cutoverWins.get() + archiveWins.get()).isGreaterThanOrEqualTo(1);

        ScreenEntry finalEntry = entryRepository.findById(entryId).orElseThrow();
        ScreenEntryVideoReplacement finalRepl = replacementRepository.findById(replId).orElseThrow();
        // Terminal invariant: NEVER an active replacement on an ARCHIVED entry!
        assertThat(finalRepl.getStatus()).isIn(
                ScreenVideoReplacementStatus.CUTOVER_COMMITTED,
                ScreenVideoReplacementStatus.CANCELLED
        );
        if (finalRepl.getStatus() == ScreenVideoReplacementStatus.CANCELLED) {
            assertThat(finalEntry.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(finalEntry.getVideoMediaAssetId()).isEqualTo(baseVideoId);
        } else {
            assertThat(finalEntry.getVideoMediaAssetId()).isEqualTo(candVideoId);
        }
    }

    @Test
    @Order(4)
    @DisplayName("C07: Concurrent commitCutover vs commitCutover yields strictly 1 winner and zero duplicate audio tracks")
    void concurrentCutoverVsCutoverYieldsSingleWinnerAndNoDuplicateTracks() throws Exception {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:c07-base", LOCAL_SOURCE);
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:c07-cand", LOCAL_SOURCE);
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:c07-orig", LOCAL_SOURCE);
        UUID titleId = seedPublishedTitle("c07-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "c07-ep-1", 1);

        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        UUID readyVidPkgId = seedReadyTrackPackage(candVideoId, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, null, 4);
        seedReadyTrackPackage(candOrigId, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, readyVidPkgId, 3);
        replacementRepository.save(buildReadyReplacement(replId, entryId, "c07-race", baseVideoId, candVideoId, candOrigId, jobId));

        ManageScreenEntryVideoReplacementUseCase useCase = buildReplacementUseCase(new StubLocalFirstSourcePort());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Runnable task = () -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                            titleId, entryId, replId, 1L, 0L, null, "owner-admin"
                    ));
                    wins.incrementAndGet();
                } catch (ScreenVideoReplacementConflictException expectedLoss) {
                    conflicts.incrementAndGet();
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
            };
            Future<?> f1 = pool.submit(task);
            Future<?> f2 = pool.submit(task);
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId()).isEqualTo(candVideoId);
        List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId);
        assertThat(tracks.stream().filter(t -> candOrigId.equals(t.getAudioMediaAssetId())).count()).isEqualTo(1L);
    }

    @Test
    @Order(5)
    @DisplayName("C10: Concurrent worker completion vs cancelReplacement fences stale completion and keeps live entry untouched")
    void concurrentWorkerCompletionVsCancelFencesTerminalState() throws Exception {
        // Isolate claimNext() from any pre-existing jobs in kiemlai_test before seeding
        Instant isolatedNow = resolveVerifiedIsolatedClaimClockNow();
        CLOCK_REF.set(isolatedNow);

        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:c10-base", LOCAL_SOURCE, isolatedNow.minusSeconds(120));
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:c10-cand", LOCAL_SOURCE, isolatedNow.minusSeconds(120));
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:c10-orig", LOCAL_SOURCE, isolatedNow.minusSeconds(120));
        UUID titleId = seedPublishedTitle("c10-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "c10-ep-1", 1);

        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        MediaAssetVersion candVidVer = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(candVideoId, 1).orElseThrow();
        MediaVideoPackagingJob pendingJob = MediaVideoPackagingJob.createPending(
                jobId, candVideoId, candVidVer.getId(), 1, MediaVideoPackagingMode.HYBRID, 3, isolatedNow.minusSeconds(10)
        );
        packagingJobRepository.save(pendingJob);

        ScreenEntryVideoReplacement packagingRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "c10-race", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "c10-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-c10", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, isolatedNow.minusSeconds(10),
                ScreenVideoReplacementStatus.PACKAGING, null, null,
                "admin", null, null, isolatedNow.minusSeconds(10), isolatedNow.minusSeconds(10), null, null, null, null, null, 0L
        );
        replacementRepository.save(packagingRepl);

        // Claim the job cleanly via production ClaimMediaVideoPackagingJobUseCase
        ClaimedVideoPackagingLease lease = claimPackagingJobUseCase.claimNext(
                "c10-worker", Duration.ofMinutes(5), R2_HLS, "kiemlai-hls-pub", 6,
                MediaVideoPackagingMode.HYBRID, HlsWorkerSourceLocalityFilter.onlyProvider(LOCAL_SOURCE)
        ).orElseThrow();
        assertThat(lease.jobId()).isEqualTo(jobId);

        // Seed verified READY VIDEO_ONLY + PUBLIC AUDIO_ONLY packages matching the claimed lease
        UUID readyVidPkgId = seedReadyTrackPackage(candVideoId, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, null, 4);
        seedReadyTrackPackage(candOrigId, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, readyVidPkgId, 3);

        ManageScreenEntryVideoReplacementUseCase replacementUseCase = buildReplacementUseCase(new StubLocalFirstSourcePort());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger workerCompleteWins = new AtomicInteger();
        AtomicInteger workerFencedLosses = new AtomicInteger();
        AtomicInteger cancelWins = new AtomicInteger();
        List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> workerFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    completeIncrementalUseCase.completeJobAfterAudioReady(
                            candVideoId,
                            jobId,
                            lease.packageId(),
                            "c10-worker",
                            lease.leaseGeneration(),
                            1,
                            readyVidPkgId,
                            List.of(audioTrackTargetAdapter)
                    );
                    workerCompleteWins.incrementAndGet();
                } catch (StalePackagingLeaseException expectedFenced) {
                    workerFencedLosses.incrementAndGet();
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
            });
            Future<?> cancelFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    replacementUseCase.cancelReplacement(titleId, entryId, replId, "admin", "cancel during completion");
                    cancelWins.incrementAndGet();
                } catch (Throwable t) {
                    unexpectedErrors.add(t);
                }
            });
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            workerFuture.get(30, TimeUnit.SECONDS);
            cancelFuture.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors).isEmpty();
        assertThat(cancelWins.get()).isEqualTo(1);
        assertThat(workerCompleteWins.get() + workerFencedLosses.get()).isEqualTo(1);

        // 1. Persisted replacement MUST remain CANCELLED with zero resurrection to READY_FOR_CUTOVER
        ScreenEntryVideoReplacement finalRepl = replacementRepository.findById(replId).orElseThrow();
        assertThat(finalRepl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.CANCELLED);
        assertThat(finalRepl.getReadyAt()).isNull();
        assertThat(finalRepl.getCutoverAt()).isNull();
        assertThat(finalRepl.getCancelledAt()).isNotNull();

        // 2. Active replacement lookup MUST be empty
        assertThat(replacementRepository.findActiveByScreenEntryId(entryId)).isEmpty();

        // 3. Accepted status API intentionally surfaces the latest historical terminal replacement (CANCELLED)
        ManageScreenEntryVideoReplacementUseCase.ReplacementStatusSummary statusSummary =
                replacementUseCase.getReplacementStatus(titleId, entryId);
        assertThat(statusSummary.activeVideoMediaAssetId()).isEqualTo(baseVideoId);
        assertThat(statusSummary.currentReplacement()).isNotNull();
        assertThat(statusSummary.currentReplacement().replacementId()).isEqualTo(replId);
        assertThat(statusSummary.currentReplacement().status()).isEqualTo("CANCELLED");
        assertThat(statusSummary.currentReplacement().readyAt()).isNull();
        assertThat(statusSummary.currentReplacement().cutoverAt()).isNull();

        // 4. Original live video remains attached
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId()).isEqualTo(baseVideoId);

        // 5. Packaging job outcome strictly conforms to the actual winning transaction order
        MediaVideoPackagingJob finalJob = packagingJobRepository.findById(jobId).orElseThrow();
        if (workerCompleteWins.get() == 1) {
            assertThat(workerFencedLosses.get()).isZero();
            assertThat(finalJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);
        } else {
            assertThat(workerFencedLosses.get()).isEqualTo(1);
            assertThat(finalJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private void runCompetingStage(
            ManageScreenEntryVideoReplacementUseCase useCase,
            UUID titleId,
            UUID entryId,
            String key,
            String relPath,
            CountDownLatch ready,
            CountDownLatch go,
            AtomicInteger wins,
            AtomicInteger businessConflicts,
            List<Throwable> unexpectedErrors
    ) {
        ready.countDown();
        try {
            go.await(15, TimeUnit.SECONDS);
            ReplacementOperationResult res = useCase.stageReplacement(new StageVideoReplacementCommand(
                    titleId, entryId, key, relPath, "zh", "Âm thanh gốc",
                    null, null, null, true, false, null, "owner-admin"
            ));
            createdReplacementIds.add(res.replacement().replacementId());
            createdPackagingJobIds.add(res.replacement().packagingJobId());
            wins.incrementAndGet();
        } catch (ScreenVideoReplacementConflictException expectedConflict) {
            businessConflicts.incrementAndGet();
        } catch (Throwable t) {
            unexpectedErrors.add(t);
        }
    }

    private Instant resolveVerifiedIsolatedClaimClockNow() {
        Timestamp earliestTs = jdbcTemplate.queryForObject("""
                SELECT MIN(LEAST(
                    COALESCE(next_attempt_at, TIMESTAMP '2099-01-01 00:00:00'),
                    COALESCE(created_at,      TIMESTAMP '2099-01-01 00:00:00'),
                    COALESCE(lease_expires_at, TIMESTAMP '2099-01-01 00:00:00')
                ))
                FROM media_video_packaging_jobs
                """, Timestamp.class);

        Instant isolatedNow = ISOLATED_QUEUE_DEFAULT_NOW;
        if (earliestTs != null) {
            Instant earliestInstant = earliestTs.toInstant();
            if (!earliestInstant.isAfter(isolatedNow)) {
                isolatedNow = earliestInstant.minusSeconds(172_800L);
            }
        }
        assertThat(isolatedNow)
                .as("Isolated claim clock must remain within valid MySQL TIMESTAMP range")
                .isAfter(Instant.parse("1980-01-01T00:00:00Z"));

        Timestamp isolatedSqlTs = Timestamp.from(isolatedNow);
        List<String> blockingPreexistingJobs = jdbcTemplate.query(
                """
                SELECT j.id, j.packaging_mode, j.status, j.next_attempt_at, j.lease_expires_at, v.storage_provider_id
                FROM media_video_packaging_jobs j
                JOIN media_asset_versions v ON v.id = j.source_version_id
                WHERE j.packaging_mode = 'HYBRID'
                  AND (
                    (j.status = 'PENDING' AND j.next_attempt_at <= ?)
                    OR (j.status = 'LEASED' AND (j.lease_expires_at IS NULL OR j.lease_expires_at <= ?))
                  )
                ORDER BY j.next_attempt_at ASC, j.created_at ASC, j.id ASC
                """,
                (rs, rowNum) -> "id=" + rs.getString("id")
                        + ", mode=" + rs.getString("packaging_mode")
                        + ", status=" + rs.getString("status")
                        + ", provider=" + rs.getString("storage_provider_id")
                        + ", nextAttemptAt=" + rs.getTimestamp("next_attempt_at")
                        + ", leaseExpiresAt=" + rs.getTimestamp("lease_expires_at"),
                isolatedSqlTs,
                isolatedSqlTs
        );

        assertThat(blockingPreexistingJobs)
                .as("Refusing to call claimNext(): pre-existing eligible HYBRID jobs exist at isolated clock %s and could be mutated", isolatedNow)
                .isEmpty();

        return isolatedNow;
    }

    private ManageScreenEntryVideoReplacementUseCase buildReplacementUseCase(ScreenLocalFirstSourcePort localFirstSourcePort) {
        return new ManageScreenEntryVideoReplacementUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                replacementRepository,
                localFirstSourcePort,
                hybridPackagingPort,
                screenMediaVisibilityPort,
                CLOCK_REF::get,
                transactionManager,
                true,
                Duration.ofSeconds(30)
        );
    }

    private record SeededPackagingFixture(UUID assetId, UUID versionId, UUID jobId) {}

    private SeededPackagingFixture seedPendingJob(
            StorageProviderId provider,
            MediaVideoPackagingMode mode,
            Instant createdAt
    ) {
        UUID assetId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "cp05a.a2:" + UUID.randomUUID(), provider, createdAt);
        MediaAssetVersion ver = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(assetId, 1).orElseThrow();
        UUID jobId = UUID.randomUUID();
        createdPackagingJobIds.add(jobId);
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, assetId, ver.getId(), 1, mode, 3, createdAt
        );
        packagingJobRepository.save(job);
        return new SeededPackagingFixture(assetId, ver.getId(), jobId);
    }

    private ScreenEntryVideoReplacement buildReadyReplacement(
            UUID replId,
            UUID entryId,
            String idempotencyKey,
            UUID baseVideoId,
            UUID candVideoId,
            UUID candOrigId,
            UUID jobId
    ) {
        return ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, idempotencyKey, SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "ep-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-ready", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, T0,
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null, T0, T0, T0, null, null, null, null, 0L
        );
    }

    private UUID seedActiveMediaAsset(MediaType type, MediaVisibility visibility, String clientTag, StorageProviderId provider) {
        return seedActiveMediaAsset(type, visibility, clientTag, provider, T0);
    }

    private UUID seedActiveMediaAsset(MediaType type, MediaVisibility visibility, String clientTag, StorageProviderId provider, Instant createdAt) {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        MediaAsset asset = MediaAsset.registerInitial(assetId, type, visibility, clientTag, createdAt);
        mediaAssetRepository.save(asset);
        String mime = type == MediaType.AUDIO ? "audio/mp4" : "video/mp4";
        MediaAssetVersion ver = MediaAssetVersion.create(
                UUID.randomUUID(),
                assetId,
                1,
                new StorageLocation(provider, StorageKey.of(provider.value() + "/" + assetId + "/v1.bin")),
                null,
                ContentHash.of(SHA_A),
                MimeType.of(mime),
                4096L,
                "v1.bin",
                createdAt
        );
        mediaAssetVersionRepository.save(ver);
        return assetId;
    }

    private UUID seedPublishedTitle(String slug) {
        UUID titleId = UUID.randomUUID();
        createdTitleIds.add(titleId);
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, slug, "Title " + slug, ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0.minusSeconds(100)
        );
        title.publish(T0.minusSeconds(50));
        titleRepository.save(title);
        return titleId;
    }

    private UUID seedPublishedEntry(UUID titleId, UUID videoAssetId, String slug, int number) {
        UUID entryId = UUID.randomUUID();
        createdEntryIds.add(entryId);
        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, slug, ScreenEntryType.EPISODE, number, "Tập " + number,
                null, videoAssetId, null, 1200L, T0.minusSeconds(100)
        );
        entry.publish(T0.minusSeconds(50));
        entryRepository.save(entry);
        return entryId;
    }

    private UUID seedReadyTrackPackage(
            UUID assetId,
            HlsPackageMode mode,
            HlsStorageDestination dest,
            UUID targetVideoPkgId,
            int objectCount
    ) {
        MediaAssetVersion ver = mediaAssetVersionRepository.findByAssetIdAndVersionNumber(assetId, 1).orElseThrow();
        UUID pkgId = UUID.randomUUID();
        createdTrackPackageIds.add(pkgId);
        UUID pkgUuid = UUID.randomUUID();
        Instant readyTs = CLOCK_REF.get();
        TrackPackageRecord rec = trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                pkgId, assetId, ver.getId(), 1, pkgUuid, mode, dest,
                "r2-hls",
                dest == HlsStorageDestination.PUBLIC_HLS ? "hls-pub" : "hls-priv",
                "objects/hls/" + assetId + "/v1/" + pkgUuid + "/",
                "objects/hls/" + assetId + "/v1/" + pkgUuid + (mode == HlsPackageMode.VIDEO_ONLY ? "/master.m3u8" : "/playlist.m3u8"),
                SHA_A, targetVideoPkgId, 6, 1200.0, null, null, "[]",
                8192L, objectCount, "READY", readyTs, readyTs, readyTs
        ));
        return rec.id();
    }

    private final class StubLocalFirstSourcePort implements ScreenLocalFirstSourcePort {

        @Override public boolean isLocalFirstEnabled() { return true; }
        @Override public List<LocalSourceCandidateView> listLocalSources(String mediaKindFilter) { return List.of(); }

        @Override
        public LocalVideoProbeView probeLocalVideo(String relativePath) {
            LocalSourceFileFingerprint fp = new LocalSourceFileFingerprint(relativePath, 40_960L, T0, "fk-" + relativePath);
            return new LocalVideoProbeView(
                    relativePath, relativePath, fp.sizeBytes(), 1920, 1080, 1920, 1080, 1200.0, "h264",
                    true, 1, "aac", 2, 48000, "zh", List.of(), true, null, fp
            );
        }

        @Override public LocalAudioProbeView probeLocalAudio(String relativePath) { throw new UnsupportedOperationException(); }
        @Override public RegisteredLocalMediaView registerLocalVideo(String relativePath, UUID entryId) { throw new UnsupportedOperationException(); }
        @Override public RegisteredLocalMediaView registerLocalAudio(String relativePath, ScreenTrackAccessMode accessMode, UUID entryId) { throw new UnsupportedOperationException(); }
        @Override public Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId) { return Optional.empty(); }

        @Override
        public RegisteredLocalVideoAndEmbeddedAudioView registerReplacementVideoAndOriginalAudioIdempotent(
                UUID replacementId,
                UUID preallocatedVideoAssetId,
                UUID preallocatedOriginalAudioAssetId,
                String relativePath,
                LocalSourceFileFingerprint expectedSourceFingerprint,
                Runnable progressHeartbeat
        ) {
            createdReplacementIds.add(replacementId);
            createdAssetIds.add(preallocatedVideoAssetId);
            createdAssetIds.add(preallocatedOriginalAudioAssetId);
            ensureRegisteredAsset(preallocatedVideoAssetId, MediaType.VIDEO, "screen.repl-vid:" + replacementId, "video/mp4");
            ensureRegisteredAsset(preallocatedOriginalAudioAssetId, MediaType.AUDIO, "screen.repl-aud:" + replacementId, "audio/mp4");
            return new RegisteredLocalVideoAndEmbeddedAudioView(
                    new RegisteredLocalMediaView(preallocatedVideoAssetId, 1, "VIDEO", "PRIVATE", relativePath, relativePath, 40_960L, SHA_A, "video/mp4"),
                    new RegisteredLocalMediaView(preallocatedOriginalAudioAssetId, 1, "AUDIO", "PRIVATE", relativePath, relativePath, 4_096L, SHA_B, "audio/mp4"),
                    probeLocalVideo(relativePath)
            );
        }

        private void ensureRegisteredAsset(UUID assetId, MediaType type, String clientTag, String mime) {
            createdAssetIds.add(assetId);
            if (mediaAssetRepository.findById(assetId).isEmpty()) {
                MediaAsset asset = MediaAsset.registerInitial(assetId, type, MediaVisibility.PRIVATE, clientTag, CLOCK_REF.get());
                mediaAssetRepository.save(asset);
                mediaAssetVersionRepository.save(MediaAssetVersion.create(
                        UUID.randomUUID(), assetId, 1,
                        new StorageLocation(LOCAL_SOURCE, StorageKey.of(LOCAL_SOURCE.value() + "/" + assetId + "/v1")),
                        null, ContentHash.of(SHA_A), MimeType.of(mime), 4096L, "v1", CLOCK_REF.get()
                ));
            }
        }
    }

    private static final class RealMySqlMediaVisibilityStub implements ScreenMediaVisibilityPort {
        private final MediaAssetRepositoryPort mediaAssetRepository;

        private RealMySqlMediaVisibilityStub(MediaAssetRepositoryPort mediaAssetRepository) {
            this.mediaAssetRepository = mediaAssetRepository;
        }

        @Override
        public void lockAndValidateActiveVideoAsset(UUID videoMediaAssetId) {
            mediaAssetRepository.findByIdForUpdate(videoMediaAssetId).orElseThrow();
        }

        @Override
        public int lockAndValidateActiveVideoAssetReturningVersion(UUID videoMediaAssetId) {
            return mediaAssetRepository.findByIdForUpdate(videoMediaAssetId).orElseThrow().getCurrentVersionNumber();
        }

        @Override
        public int lockAndValidateActiveAudioAssetReturningVersion(UUID audioMediaAssetId) {
            return mediaAssetRepository.findByIdForUpdate(audioMediaAssetId).orElseThrow().getCurrentVersionNumber();
        }

        @Override
        public ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID videoMediaAssetId) {
            MediaAsset locked = mediaAssetRepository.findByIdForUpdate(videoMediaAssetId).orElseThrow();
            return new ScreenMediaAssetInspectionDTO(
                    locked.getId(),
                    locked.getMediaType().name(),
                    locked.getStatus().name()
            );
        }

        @Override public void validateVideoProvenance(UUID videoMediaAssetId, UUID expectedEntryId) {}
        @Override public void makeVideoPublic(UUID videoMediaAssetId, UUID targetEntryId) {}
        @Override public void makeVideoPrivate(UUID videoMediaAssetId, UUID targetEntryId) {}
        @Override public boolean isLocalFirstHlsOnlyVideo(UUID videoMediaAssetId) { return true; }
    }

    @TestConfiguration
    static class TestWiringConfig {
        @Bean
        ClockPort clockPort() {
            return CLOCK_REF::get;
        }

        @Bean
        ScreenMediaVisibilityPort screenMediaVisibilityPort(MediaAssetRepositoryPort mediaAssetRepository) {
            return new RealMySqlMediaVisibilityStub(mediaAssetRepository);
        }
    }
}
