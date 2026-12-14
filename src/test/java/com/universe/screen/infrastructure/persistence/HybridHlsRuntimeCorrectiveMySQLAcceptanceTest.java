package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.AutoPackagingEnqueueResult;
import com.universe.media.application.hls.AutoPackagingEnqueueStatus;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HybridAudioPackageTargetConflictException;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.VerifiedHlsPackageReceipt;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.HybridPackagingRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.HybridPackagingStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingRequestOutcome;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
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
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.infrastructure.media.ScreenHlsAudioTrackTargetAdapter;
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
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
 * Prepared real MySQL 8 acceptance test suite for MS08-HLS-HYBRID-RUNTIME-INTEGRATION01-CORRECTIVE01
 * (RI-01 through RI-04), exercising real JPA repositories, InnoDB row locks, V105 constraints,
 * Hibernate {@code ddl-auto=validate}, two-transaction concurrency, atomic rollback, and queue-mode
 * isolation.
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
 * Execute ONLY under explicit owner-authorized local MySQL acceptance.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "media.hls.hybrid.request.enabled=true",
        "media.hls.hybrid.transitions.enabled=false"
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
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenHlsAudioTrackTargetAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        ClaimMediaVideoPackagingJobUseCase.class,
        HeartbeatMediaVideoPackagingJobUseCase.class,
        FailMediaVideoPackagingJobUseCase.class,
        CompleteVerifiedHlsPackagingUseCase.class,
        CompleteVerifiedHybridHlsPackagingJobUseCase.class,
        MediaHlsHybridPackagingContractService.class,
        HybridHlsRuntimeCorrectiveMySQLAcceptanceTest.TestWiringConfig.class
})
@DisplayName("MS08 Hybrid HLS Runtime Integration Corrective01 Real MySQL 8 Acceptance (RI-01..RI-04)")
class HybridHlsRuntimeCorrectiveMySQLAcceptanceTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-06T12:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId HLS_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final ContentHash HASH_1 = ContentHash.of("1".repeat(64));
    private static final ContentHash HASH_2 = ContentHash.of("2".repeat(64));
    private static final ContentHash HASH_MANIFEST = ContentHash.of("a".repeat(64));
    private static final String PUBLIC_BUCKET = "kiemlai-hls-pub";
    private static final String PRIVATE_BUCKET = "kiemlai-hls-priv";
    private static final String LEGACY_BUCKET = "kiemlai-hls-legacy";

    @TestConfiguration
    static class TestWiringConfig {
        @Bean
        public AtomicReference<Instant> testClockRef() {
            return new AtomicReference<>(BASE_TIME);
        }

        @Bean
        public ClockPort clockPort(AtomicReference<Instant> testClockRef) {
            return testClockRef::get;
        }
    }

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.resolveAndValidateTarget().configureDynamicProperties(registry);
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private AtomicReference<Instant> testClockRef;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired private MediaVideoHlsPackageRepositoryPort legacyPackageRepository;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Autowired private ScreenHlsAudioTrackTargetAdapter audioTrackTargetAdapter;
    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
    @Autowired private FailMediaVideoPackagingJobUseCase failJobUseCase;
    @Autowired private CompleteVerifiedHlsPackagingUseCase legacyCompleteUseCase;
    @Autowired private CompleteVerifiedHybridHlsPackagingJobUseCase completeHybridUseCase;
    @Autowired private MediaHlsHybridPackagingContractService enabledHybridContractService;

    private final List<UUID> trackedTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAudioTrackIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyLocalIsolationTarget() throws SQLException {
        testClockRef.set(BASE_TIME);
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getMetaData().getURL()).contains("3306").contains("kiemlai_test");
            assertThat(conn.getCatalog()).isEqualTo("kiemlai_test");
        }
    }

    @AfterEach
    void cleanupFixtures() {
        synchronized (trackedTrackPackageIds) {
            for (UUID id : trackedTrackPackageIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", id.toString());
            }
            trackedTrackPackageIds.clear();
        }
        synchronized (trackedAssetIds) {
            for (UUID assetId : trackedAssetIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", assetId.toString());
                jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", assetId.toString());
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
            }
        }
        synchronized (trackedAudioTrackIds) {
            for (UUID id : trackedAudioTrackIds) {
                jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE id = ?", id.toString());
            }
            trackedAudioTrackIds.clear();
        }
        synchronized (trackedEntryIds) {
            for (UUID id : trackedEntryIds) {
                jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", id.toString());
            }
            trackedEntryIds.clear();
        }
        synchronized (trackedTitleIds) {
            for (UUID id : trackedTitleIds) {
                jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", id.toString());
            }
            trackedTitleIds.clear();
        }
        synchronized (trackedAssetIds) {
            for (UUID assetId : trackedAssetIds) {
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
            }
            trackedAssetIds.clear();
        }
    }

    @Test
    @Order(1)
    @DisplayName("T1. Disabled Hybrid admission creates zero DB rows; enabled admission creates durable HYBRID job")
    void disabledAdmissionFailsClosedAndEnabledCreatesDurableHybridJob() {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");

        MediaHlsHybridPackagingContractService disabledSvc = new MediaHlsHybridPackagingContractService(
                mediaAssetRepository, mediaAssetVersionRepository, packagingJobRepository,
                trackPackagePort, createJobUseCase, false, transactionManager
        );

        assertThatThrownBy(() -> disabledSvc.requestHybridPackaging(video.assetId(), List.of()))
                .isInstanceOf(HybridHlsPackagingDisabledException.class);
        assertThat(packagingJobRepository.existsByAssetId(video.assetId())).isFalse();

        HybridPackagingRequestResultDTO enqueued = enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());
        assertThat(enqueued.outcome()).isEqualTo(PackagingRequestOutcome.ENQUEUED);
        MediaVideoPackagingJob persisted = packagingJobRepository.findById(enqueued.jobId()).orElseThrow();
        assertThat(persisted.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);
        assertThat(persisted.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // Duplicate request reuses active HYBRID job idempotently
        HybridPackagingRequestResultDTO reused = enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());
        assertThat(reused.outcome()).isEqualTo(PackagingRequestOutcome.REUSED_ACTIVE_JOB);
        assertThat(reused.jobId()).isEqualTo(enqueued.jobId());
    }

    @Test
    @Order(2)
    @DisplayName("T2. LEGACY and HYBRID queue isolation + opposite-mode active-job conflicts + cross-process claim safety")
    void queueModeIsolationAndOppositeModeConflictsAcrossSeparateTransactions() {
        SeededAsset hybridVideo = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        SeededAsset legacyVideo = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");

        // Enqueue HYBRID on hybridVideo -> LEGACY claim ignores it, LEGACY auto-enqueue returns SKIPPED_MODE_CONFLICT
        HybridPackagingRequestResultDTO hReq = enabledHybridContractService.requestHybridPackaging(hybridVideo.assetId(), List.of());
        assertThat(claimJobUseCase.claimNext("legacy-proc", Duration.ofMinutes(5), HLS_PROVIDER, LEGACY_BUCKET, 6, MediaVideoPackagingMode.LEGACY))
                .isEmpty();
        AutoPackagingEnqueueResult autoConflict = createJobUseCase.executeIfEligibleForVersion(hybridVideo.assetId(), 1, 3);
        assertThat(autoConflict.status()).isEqualTo(AutoPackagingEnqueueStatus.SKIPPED_MODE_CONFLICT);

        // Enqueue LEGACY on legacyVideo -> HYBRID claim ignores legacyVideo and claims ONLY hybridVideo
        MediaVideoPackagingJob legacyJob = createJobUseCase.execute(legacyVideo.assetId(), MediaVideoPackagingMode.LEGACY);
        assertThatThrownBy(() -> enabledHybridContractService.requestHybridPackaging(legacyVideo.assetId(), List.of()))
                .isInstanceOf(MediaPackagingModeConflictException.class);

        ClaimedVideoPackagingLease claimedHybrid = claimJobUseCase.claimNext(
                "hybrid-proc", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(claimedHybrid.jobId()).isEqualTo(hReq.jobId());
        assertThat(claimedHybrid.packagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);

        // Second HYBRID claim returns empty even though LEGACY job is still PENDING
        assertThat(claimJobUseCase.claimNext("hybrid-proc-2", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID))
                .isEmpty();

        // LEGACY worker claims ONLY the LEGACY job
        ClaimedVideoPackagingLease claimedLegacy = claimJobUseCase.claimNext(
                "legacy-proc", Duration.ofMinutes(5), HLS_PROVIDER, LEGACY_BUCKET, 6, MediaVideoPackagingMode.LEGACY
        ).orElseThrow();
        assertThat(claimedLegacy.jobId()).isEqualTo(legacyJob.getId());
        assertThat(claimedLegacy.packagingMode()).isEqualTo(MediaVideoPackagingMode.LEGACY);
    }

    @Test
    @Order(3)
    @DisplayName("T3. Mode-aware retry, reclaim, heartbeat, failure, and terminal-status separation")
    void modeAwareRetryReclaimAndTerminalStatusSeparation() {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");

        // Enqueue and claim HYBRID job
        HybridPackagingRequestResultDTO req = enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());
        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();

        // Wrong-mode heartbeat and wrong-mode failure rejected
        assertThat(heartbeatUseCase.execute(lease1.jobId(), MediaVideoPackagingMode.LEGACY, "hybrid-w1", lease1.leaseGeneration(), Duration.ofMinutes(5)))
                .isFalse();
        assertThatThrownBy(() -> failJobUseCase.execute(
                video.assetId(), lease1.jobId(), "hybrid-w1", lease1.leaseGeneration(),
                MediaVideoPackagingMode.LEGACY, PackagingFailureDisposition.TRANSIENT_RETRYABLE, "wrong mode", Duration.ofSeconds(10)
        )).isInstanceOf(StalePackagingLeaseException.class);

        // Transient HYBRID failure returns job to PENDING while preserving packaging_mode = HYBRID
        MediaVideoPackagingJob retryPending = failJobUseCase.execute(
                video.assetId(), lease1.jobId(), "hybrid-w1", lease1.leaseGeneration(),
                MediaVideoPackagingMode.HYBRID, PackagingFailureDisposition.TRANSIENT_RETRYABLE, "transient R2 error", Duration.ofSeconds(30)
        );
        assertThat(retryPending.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(retryPending.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);

        // Advance past retry backoff: LEGACY worker still cannot claim retry; HYBRID worker claims attempt 2
        testClockRef.set(BASE_TIME.plusSeconds(60));
        assertThat(claimJobUseCase.claimNext("legacy-w", Duration.ofMinutes(5), HLS_PROVIDER, LEGACY_BUCKET, 6, MediaVideoPackagingMode.LEGACY))
                .isEmpty();
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "hybrid-w2", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.leaseGeneration()).isEqualTo(2L);

        // Expire lease 2: LEGACY worker cannot reclaim; HYBRID worker reclaims attempt 3
        testClockRef.set(BASE_TIME.plus(Duration.ofMinutes(10)));
        assertThat(claimJobUseCase.claimNext("legacy-w", Duration.ofMinutes(5), HLS_PROVIDER, LEGACY_BUCKET, 6, MediaVideoPackagingMode.LEGACY))
                .isEmpty();
        ClaimedVideoPackagingLease lease3 = claimJobUseCase.claimNext(
                "hybrid-w3", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease3.leaseGeneration()).isEqualTo(3L);

        // Publish VIDEO_ONLY + complete HYBRID job -> verify LEGACY auto-enqueue does NOT see HYBRID SUCCEEDED as LEGACY terminal
        TrackPackageRecord videoPkg = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video.assetId(), lease3.jobId(), lease3.packageId(), "hybrid-w3", lease3.leaseGeneration(),
                video.versionId(), 1, candidateVideoRecord(video.assetId(), video.versionId(), 1)
        );
        trackedTrackPackageIds.add(videoPkg.id());
        completeHybridUseCase.completeVerifiedHybridJob(
                video.assetId(), lease3.jobId(), lease3.packageId(), "hybrid-w3", lease3.leaseGeneration(), videoPkg.id()
        );

        AutoPackagingEnqueueResult legacyAutoAfterHybrid = createJobUseCase.executeIfEligibleForVersion(video.assetId(), 1, 3);
        assertThat(legacyAutoAfterHybrid.status()).isEqualTo(AutoPackagingEnqueueStatus.CREATED);
        assertThat(legacyAutoAfterHybrid.job().getPackagingMode()).isEqualTo(MediaVideoPackagingMode.LEGACY);
    }

    @Test
    @Order(4)
    @DisplayName("T4. Fenced VIDEO_ONLY & AUDIO_ONLY READY publication + SUCCEEDED completion with ABANDONED tracking attempt")
    void fencedVideoAndAudioReadyPublicationAndSucceededCompletion() {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        SeededAsset pubAudio = seedAsset(MediaType.AUDIO, MediaVisibility.PUBLIC, "audio/wav");
        SeededAsset privAudio = seedAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/wav");

        UUID titleId = seedTitle();
        UUID entryId = seedEntry(titleId, video.assetId());
        seedAudioTrack(entryId, pubAudio.assetId(), ScreenTrackAccessMode.PUBLIC, true);
        seedAudioTrack(entryId, privAudio.assetId(), ScreenTrackAccessMode.PRIVATE, false);

        HybridPackagingRequestResultDTO req = enabledHybridContractService.requestHybridPackaging(
                video.assetId(),
                List.of(
                        new ExpectedAudioTrackDTO(pubAudio.assetId(), "PUBLIC"),
                        new ExpectedAudioTrackDTO(privAudio.assetId(), "PRIVATE")
                )
        );
        ClaimedVideoPackagingLease lease = claimJobUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();

        TrackPackageRecord videoPkg = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video.assetId(), lease.jobId(), lease.packageId(), "hybrid-w1", lease.leaseGeneration(),
                video.versionId(), 1, candidateVideoRecord(video.assetId(), video.versionId(), 1)
        );
        trackedTrackPackageIds.add(videoPkg.id());

        TrackPackageRecord pubAudioPkg = completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video.assetId(), lease.jobId(), lease.packageId(), "hybrid-w1", lease.leaseGeneration(),
                1, videoPkg.id(), pubAudio.assetId(), pubAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS,
                candidateAudioRecord(pubAudio.assetId(), pubAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoPkg.id()),
                List.of(audioTrackTargetAdapter)
        );
        trackedTrackPackageIds.add(pubAudioPkg.id());

        TrackPackageRecord privAudioPkg = completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video.assetId(), lease.jobId(), lease.packageId(), "hybrid-w1", lease.leaseGeneration(),
                1, videoPkg.id(), privAudio.assetId(), privAudio.versionId(), 1, HlsStorageDestination.PRIVATE_HLS,
                candidateAudioRecord(privAudio.assetId(), privAudio.versionId(), 1, HlsStorageDestination.PRIVATE_HLS, videoPkg.id()),
                List.of(audioTrackTargetAdapter)
        );
        trackedTrackPackageIds.add(privAudioPkg.id());

        MediaVideoPackagingJob doneJob = completeHybridUseCase.completeVerifiedHybridJob(
                video.assetId(), lease.jobId(), lease.packageId(), "hybrid-w1", lease.leaseGeneration(), videoPkg.id()
        );
        assertThat(doneJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        MediaVideoHlsPackage trackingAttempt = legacyPackageRepository.findById(lease.packageId()).orElseThrow();
        assertThat(trackingAttempt.getStatus()).isEqualTo(MediaVideoHlsPackageStatus.ABANDONED);

        HybridPackagingStatusDTO status = enabledHybridContractService.getHybridPackagingStatus(
                video.assetId(),
                List.of(
                        new ExpectedAudioTrackDTO(pubAudio.assetId(), "PUBLIC"),
                        new ExpectedAudioTrackDTO(privAudio.assetId(), "PRIVATE")
                )
        );
        assertThat(status.videoOnlyReady()).isTrue();
        assertThat(status.latestJobStatus()).isEqualTo("SUCCEEDED");
        assertThat(status.hybridPlaybackArtifactsReady()).isTrue();
    }

    @Test
    @Order(5)
    @DisplayName("T5. Real two-transaction InnoDB concurrent reclaim vs atomic READY publication rejects stale generation")
    void concurrentReclaimVersusAtomicReadyPublicationRejectsStaleAttempt() throws Exception {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());

        ClaimedVideoPackagingLease staleLease = claimJobUseCase.claimNext(
                "worker-stale", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();

        // Advance clock past lease expiry so worker-winner can reclaim in a separate transaction
        testClockRef.set(BASE_TIME.plus(Duration.ofMinutes(6)));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch winnerLockedAsset = new CountDownLatch(1);
        CountDownLatch releaseWinner = new CountDownLatch(1);
        try {
            // Tx1 holds MediaAsset FOR UPDATE while reclaiming lease (gen=2)
            Future<ClaimedVideoPackagingLease> winnerFuture = pool.submit(() -> {
                TransactionTemplate tt = new TransactionTemplate(transactionManager);
                tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tt.executeWithoutResult(status -> {
                    mediaAssetRepository.findByIdForUpdate(video.assetId()).orElseThrow();
                    winnerLockedAsset.countDown();
                    try {
                        assertThat(releaseWinner.await(10, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                return claimJobUseCase.claimNext(
                        "worker-winner", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
                ).orElseThrow();
            });

            assertThat(winnerLockedAsset.await(10, TimeUnit.SECONDS)).isTrue();
            releaseWinner.countDown();
            ClaimedVideoPackagingLease winnerLease = winnerFuture.get(15, TimeUnit.SECONDS);
            assertThat(winnerLease.leaseGeneration()).isEqualTo(2L);

            // Stale worker attempts atomic VIDEO_ONLY READY publish -> rejected fail-closed with zero READY rows
            assertThatThrownBy(() -> completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                    video.assetId(), staleLease.jobId(), staleLease.packageId(), "worker-stale",
                    staleLease.leaseGeneration(), video.versionId(), 1,
                    candidateVideoRecord(video.assetId(), video.versionId(), 1)
            )).isInstanceOf(StalePackagingLeaseException.class);

            assertThat(trackPackagePort.findReadyPackage(
                    video.assetId(), 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
            )).isEmpty();
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Order(6)
    @DisplayName("T6. Real MySQL atomic audio supersession rolls back old READY when replacement insert fails")
    void realMysqlAtomicAudioSupersessionRollsBackOnReplacementConstraintFailure() {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        SeededAsset audio = seedAsset(MediaType.AUDIO, MediaVisibility.PUBLIC, "audio/wav");
        UUID titleId = seedTitle();
        UUID entryId = seedEntry(titleId, video.assetId());
        seedAudioTrack(entryId, audio.assetId(), ScreenTrackAccessMode.PUBLIC, true);

        // Package v1
        enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());
        ClaimedVideoPackagingLease leaseV1 = claimJobUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        TrackPackageRecord vp1 = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video.assetId(), leaseV1.jobId(), leaseV1.packageId(), "hybrid-w1", leaseV1.leaseGeneration(),
                video.versionId(), 1, candidateVideoRecord(video.assetId(), video.versionId(), 1)
        );
        trackedTrackPackageIds.add(vp1.id());
        TrackPackageRecord ap1 = completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video.assetId(), leaseV1.jobId(), leaseV1.packageId(), "hybrid-w1", leaseV1.leaseGeneration(),
                1, vp1.id(), audio.assetId(), audio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS,
                candidateAudioRecord(audio.assetId(), audio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, vp1.id()),
                List.of(audioTrackTargetAdapter)
        );
        trackedTrackPackageIds.add(ap1.id());
        completeHybridUseCase.completeVerifiedHybridJob(
                video.assetId(), leaseV1.jobId(), leaseV1.packageId(), "hybrid-w1", leaseV1.leaseGeneration(), vp1.id()
        );

        // Advance video to v2 and publish VP2
        UUID videoV2Id = advanceAssetVersion(video.assetId(), "video/mp4");
        enabledHybridContractService.requestHybridPackaging(video.assetId(), List.of());
        ClaimedVideoPackagingLease leaseV2 = claimJobUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        TrackPackageRecord vp2 = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video.assetId(), leaseV2.jobId(), leaseV2.packageId(), "hybrid-w1", leaseV2.leaseGeneration(),
                videoV2Id, 2, candidateVideoRecord(video.assetId(), videoV2Id, 2)
        );
        trackedTrackPackageIds.add(vp2.id());

        // Construct candidate colliding with ap1.packageUuid() -> real MySQL uq_hls_track_pkg_uuid failure AFTER markSuperseded
        TrackPackageRecord collidingCandidate = candidateAudioRecordWithPackageUuid(
                audio.assetId(), audio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, vp2.id(), ap1.packageUuid()
        );
        assertThatThrownBy(() -> completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video.assetId(), leaseV2.jobId(), leaseV2.packageId(), "hybrid-w1", leaseV2.leaseGeneration(),
                2, vp2.id(), audio.assetId(), audio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS,
                collidingCandidate, List.of(audioTrackTargetAdapter)
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Real MySQL rollback MUST preserve ap1 as READY (not SUPERSEDED!)
        TrackPackageRecord ap1AfterRollback = trackPackagePort.findById(ap1.id()).orElseThrow();
        assertThat(ap1AfterRollback.status()).isEqualTo("READY");
        assertThat(ap1AfterRollback.targetVideoPackageId()).isEqualTo(vp1.id());
    }

    @Test
    @Order(7)
    @DisplayName("T7. Real MySQL existing referenced audio protection preserves shared audio for sibling ScreenEntry")
    void realMysqlSharedAudioProtectionRefusesSupersession() {
        SeededAsset video1 = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        SeededAsset video2 = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");
        SeededAsset sharedAudio = seedAsset(MediaType.AUDIO, MediaVisibility.PUBLIC, "audio/wav");

        UUID titleId = seedTitle();
        UUID entry1 = seedEntry(titleId, video1.assetId());
        UUID entry2 = seedEntry(titleId, video2.assetId());
        seedAudioTrack(entry1, sharedAudio.assetId(), ScreenTrackAccessMode.PUBLIC, true);
        seedAudioTrack(entry2, sharedAudio.assetId(), ScreenTrackAccessMode.PUBLIC, true);

        // Entry 1 packages V1 -> VP1 and sharedAudio -> AP1
        enabledHybridContractService.requestHybridPackaging(video1.assetId(), List.of());
        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "hybrid-w1", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        TrackPackageRecord vp1 = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video1.assetId(), lease1.jobId(), lease1.packageId(), "hybrid-w1", lease1.leaseGeneration(),
                video1.versionId(), 1, candidateVideoRecord(video1.assetId(), video1.versionId(), 1)
        );
        trackedTrackPackageIds.add(vp1.id());
        TrackPackageRecord ap1 = completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video1.assetId(), lease1.jobId(), lease1.packageId(), "hybrid-w1", lease1.leaseGeneration(),
                1, vp1.id(), sharedAudio.assetId(), sharedAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS,
                candidateAudioRecord(sharedAudio.assetId(), sharedAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, vp1.id()),
                List.of(audioTrackTargetAdapter)
        );
        trackedTrackPackageIds.add(ap1.id());
        completeHybridUseCase.completeVerifiedHybridJob(
                video1.assetId(), lease1.jobId(), lease1.packageId(), "hybrid-w1", lease1.leaseGeneration(), vp1.id()
        );

        // Entry 2 packages V2 -> VP2, then tries to publish sharedAudio targeting VP2 -> BLOCKED FAIL-CLOSED
        enabledHybridContractService.requestHybridPackaging(video2.assetId(), List.of());
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "hybrid-w2", Duration.ofMinutes(5), HLS_PROVIDER, PUBLIC_BUCKET, 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        TrackPackageRecord vp2 = completeHybridUseCase.publishVerifiedVideoOnlyReadyPackage(
                video2.assetId(), lease2.jobId(), lease2.packageId(), "hybrid-w2", lease2.leaseGeneration(),
                video2.versionId(), 1, candidateVideoRecord(video2.assetId(), video2.versionId(), 1)
        );
        trackedTrackPackageIds.add(vp2.id());

        assertThatThrownBy(() -> completeHybridUseCase.publishVerifiedAudioOnlyReadyPackage(
                video2.assetId(), lease2.jobId(), lease2.packageId(), "hybrid-w2", lease2.leaseGeneration(),
                1, vp2.id(), sharedAudio.assetId(), sharedAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS,
                candidateAudioRecord(sharedAudio.assetId(), sharedAudio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, vp2.id()),
                List.of(audioTrackTargetAdapter)
        )).isInstanceOf(HybridAudioPackageTargetConflictException.class);

        // AP1 MUST remain READY targeting VP1
        TrackPackageRecord ap1After = trackPackagePort.findReadyPackage(
                sharedAudio.assetId(), 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS
        ).orElseThrow();
        assertThat(ap1After.id()).isEqualTo(ap1.id());
        assertThat(ap1After.targetVideoPackageId()).isEqualTo(vp1.id());
    }

    @Test
    @Order(8)
    @DisplayName("T8. Legacy packaging lifecycle preserved end-to-end and isolated from Hybrid status")
    void legacyLifecyclePreservedAndIsolatedFromHybridStatus() {
        SeededAsset video = seedAsset(MediaType.VIDEO, MediaVisibility.PUBLIC, "video/mp4");

        MediaVideoPackagingJob legacyJob = createJobUseCase.execute(video.assetId());
        assertThat(legacyJob.getPackagingMode()).isEqualTo(MediaVideoPackagingMode.LEGACY);

        ClaimedVideoPackagingLease lease = claimJobUseCase.claimNext(
                "legacy-w1", Duration.ofMinutes(5), HLS_PROVIDER, LEGACY_BUCKET
        ).orElseThrow();
        assertThat(lease.packagingMode()).isEqualTo(MediaVideoPackagingMode.LEGACY);

        MediaVideoHlsPackage readyLegacyPkg = legacyCompleteUseCase.completeWithVerifiedReceipt(
                video.assetId(), lease.jobId(), lease.packageId(), "legacy-w1", lease.leaseGeneration(),
                new VerifiedHlsPackageReceipt(HASH_MANIFEST, 8192L, 5, "[]", BASE_TIME)
        );
        assertThat(readyLegacyPkg.getStatus()).isEqualTo(MediaVideoHlsPackageStatus.READY);

        // Hybrid status does NOT misreport LEGACY SUCCEEDED as Hybrid completion
        HybridPackagingStatusDTO hybridStatus = enabledHybridContractService.getHybridPackagingStatus(video.assetId(), List.of());
        assertThat(hybridStatus.latestJobStatus()).isEqualTo("NONE");
        assertThat(hybridStatus.videoOnlyReady()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Fixture Helpers
    // -------------------------------------------------------------------------

    private record SeededAsset(UUID assetId, UUID versionId) {}

    private SeededAsset seedAsset(MediaType type, MediaVisibility vis, String mime) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = testClockRef.get();
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            mediaAssetRepository.save(MediaAsset.registerInitial(assetId, type, vis, null, now));
            mediaAssetVersionRepository.save(MediaAssetVersion.create(
                    versionId, assetId, 1,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("test/" + assetId + "/v1")),
                    null, HASH_1, ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of(mime), 4096L, "src.bin", now
            ));
        });
        trackedAssetIds.add(assetId);
        return new SeededAsset(assetId, versionId);
    }

    private UUID advanceAssetVersion(UUID assetId, String mime) {
        UUID versionId = UUID.randomUUID();
        Instant now = testClockRef.get().plusSeconds(1);
        testClockRef.set(now);
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            MediaAsset asset = mediaAssetRepository.findByIdForUpdate(assetId).orElseThrow();
            int nextVer = asset.registerNextVersion(now);
            mediaAssetRepository.save(asset);
            mediaAssetVersionRepository.save(MediaAssetVersion.create(
                    versionId, assetId, nextVer,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("test/" + assetId + "/v" + nextVer)),
                    null, HASH_2, ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of(mime), 8192L, "src-v" + nextVer + ".bin", now
            ));
        });
        return versionId;
    }

    private UUID seedTitle() {
        UUID titleId = UUID.randomUUID();
        Instant now = testClockRef.get();
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> titleRepository.save(ScreenTitle.createDraft(
                titleId, "corr01-" + titleId.toString().substring(0, 8), "Corrective01 Title",
                ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D, now
        )));
        trackedTitleIds.add(titleId);
        return titleId;
    }

    private UUID seedEntry(UUID titleId, UUID videoAssetId) {
        UUID entryId = UUID.randomUUID();
        Instant now = testClockRef.get();
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> entryRepository.save(ScreenEntry.createDraft(
                entryId, titleId, "ep-" + entryId.toString().substring(0, 8),
                ScreenEntryType.FEATURE, null, "Feature", null, videoAssetId, null, 12L, now
        )));
        trackedEntryIds.add(entryId);
        return entryId;
    }

    private UUID seedAudioTrack(UUID entryId, UUID audioAssetId, ScreenTrackAccessMode mode, boolean isDefault) {
        UUID trackId = UUID.randomUUID();
        Instant now = testClockRef.get();
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> audioTrackRepository.save(ScreenEntryAudioTrack.createDraft(
                trackId, entryId, audioAssetId, ScreenTrackKind.ORIGINAL,
                "vi", "Vietnamese", mode, isDefault, 0, now
        )));
        trackedAudioTrackIds.add(trackId);
        return trackId;
    }

    private TrackPackageRecord candidateVideoRecord(UUID videoAssetId, UUID versionId, int versionNumber) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator
                .buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, videoAssetId, versionNumber, pkgUuid).value();
        Instant now = testClockRef.get();
        return new TrackPackageRecord(
                UUID.randomUUID(), videoAssetId, versionId, versionNumber, pkgUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                HLS_PROVIDER.value(), PUBLIC_BUCKET, prefix, prefix + "master.m3u8",
                HASH_MANIFEST.value(), null, 6, 12.0, null, null,
                "[{\"tier\":\"720p\",\"playlist\":\"video/720p/playlist.m3u8\"}]", "{}",
                4096L, 5, "READY", now, now, now
        );
    }

    private TrackPackageRecord candidateAudioRecord(
            UUID audioAssetId, UUID versionId, int versionNumber, HlsStorageDestination dest, UUID targetVideoPkgId
    ) {
        return candidateAudioRecordWithPackageUuid(
                audioAssetId, versionId, versionNumber, dest, targetVideoPkgId, UUID.randomUUID()
        );
    }

    private TrackPackageRecord candidateAudioRecordWithPackageUuid(
            UUID audioAssetId, UUID versionId, int versionNumber, HlsStorageDestination dest,
            UUID targetVideoPkgId, UUID packageUuid
    ) {
        String prefix = HlsPackageKeyValidator
                .buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, audioAssetId, versionNumber, packageUuid).value();
        String bucket = dest == HlsStorageDestination.PUBLIC_HLS ? PUBLIC_BUCKET : PRIVATE_BUCKET;
        Instant now = testClockRef.get();
        return new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, versionId, versionNumber, packageUuid,
                HlsPackageMode.AUDIO_ONLY, dest,
                HLS_PROVIDER.value(), bucket, prefix, prefix + "playlist.m3u8",
                HASH_MANIFEST.value(), targetVideoPkgId, 6, 12.0, 48000, 2,
                "{\"audio\":true}", "{}", 2048L, 4, "READY", now, now, now
        );
    }
}
