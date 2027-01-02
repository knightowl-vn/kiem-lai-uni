package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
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
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract.StorageHealthState;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract.WorkerHealthState;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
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
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.JpaMediaHlsVideoRenditionAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase.ScreenMediaOperationsPageView;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.infrastructure.media.ScreenMediaOperationsAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Non-destructive real MySQL 8 acceptance suite for MS08-NEXT01-04 Phase D & Phase E queue contracts
 * (strictly confined to {@code 127.0.0.1:3306/kiemlai_test}).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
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
        ScreenMediaOperationsAdapter.class,
        ManageScreenMediaOperationsUseCase.class,
        ScreenNext0104MySqlAcceptanceTest.TestWiringConfig.class
})
@DisplayName("MS08-NEXT01-04 Real MySQL Acceptance: 5-Episode Queue, Bounded Pagination, Search & Cancellation Isolation")
class ScreenNext0104MySqlAcceptanceTest {

    private static final Instant T0 = Instant.parse("2026-12-27T12:00:00Z");
    private static final AtomicReference<Instant> CLOCK_REF = new AtomicReference<>(T0);

    @DynamicPropertySource
    static void registerValidatedMySqlProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private CreateMediaVideoPackagingJobUseCase createJobUseCase;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private ManageScreenMediaOperationsUseCase mediaOperationsUseCase;
    @Autowired private HlsStorageHealthGate storageHealthGate;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdJobIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setup() throws Exception {
        CLOCK_REF.set(T0);
        storageHealthGate.reset();
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanup() {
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
        createdJobIds.clear();
        createdEntryIds.clear();
        createdTitleIds.clear();
        createdAssetIds.clear();
    }

    @Test
    @DisplayName("Five independent episodes persist independently, paginate with batch metadata resolution, isolate cancellation, and reflect storage health gate")
    void fiveIndependentEpisodesQueuePaginationSearchAndCancellationIsolation() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);
        StorageProviderId isolatedProviderId = StorageProviderId.of("next04-" + runTag);
        UUID titleId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(
                titleId,
                "kiem-lai-next04-" + runTag,
                "Kiếm Lai Batch " + runTag,
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                T0
        );
        titleRepository.save(title);
        createdTitleIds.add(titleId);

        List<UUID> jobIds = new ArrayList<>();
        List<UUID> assetIds = new ArrayList<>();
        for (int ep = 1; ep <= 5; ep++) {
            CLOCK_REF.set(T0.plusSeconds(ep * 10L));
            UUID assetId = UUID.randomUUID();
            UUID verId = UUID.randomUUID();
            String filename = "Kiem_Lai_Phan1_Tap" + ep + "_4K.mp4";

            MediaAsset asset = MediaAsset.registerInitial(
                    assetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "next04." + runTag + ".ep" + ep, CLOCK_REF.get()
            );
            mediaAssetRepository.save(asset);
            createdAssetIds.add(assetId);
            assetIds.add(assetId);

            MediaAssetVersion ver = MediaAssetVersion.create(
                    verId, assetId, 1,
                    new StorageLocation(
                            isolatedProviderId,
                            StorageKey.of("ref/" + assetId + "/" + filename)
                    ),
                    null,
                    ContentHash.of(String.valueOf(ep).repeat(64)),
                    MimeType.of("video/mp4"),
                    1024L * 1024L * ep,
                    filename,
                    CLOCK_REF.get()
            );
            mediaAssetVersionRepository.save(ver);

            UUID entryId = UUID.randomUUID();
            ScreenEntry entry = ScreenEntry.createDraft(
                    entryId, titleId, "tap-" + ep + "-" + runTag,
                    ScreenEntryType.EPISODE, ep, "Tập " + ep, null,
                    assetId, null, 1500L, CLOCK_REF.get()
            );
            entryRepository.save(entry);
            createdEntryIds.add(entryId);

            MediaVideoPackagingJob job = createJobUseCase.execute(
                    assetId, MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
            );
            createdJobIds.add(job.getId());
            jobIds.add(job.getId());
        }

        // Duplicate submission idempotency: re-enqueuing Episode 1 returns the exact same active job ID
        MediaVideoPackagingJob dupEp1 = createJobUseCase.execute(
                assetIds.get(0), MediaVideoPackagingMode.HYBRID, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 3
        );
        assertThat(dupEp1.getId()).isEqualTo(jobIds.get(0));

        // Claim Episode 1 (FIFO order) -> LEASED while Episodes 2..5 stay PENDING
        ClaimedVideoPackagingLease ep1Lease = claimJobUseCase.claimNext(
                "worker-next04",
                Duration.ofMinutes(5),
                StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public",
                6,
                MediaVideoPackagingMode.HYBRID,
                HlsWorkerSourceLocalityFilter.onlyProvider(isolatedProviderId)
        ).orElseThrow();
        assertThat(ep1Lease.jobId()).isEqualTo(jobIds.get(0));

        // Search strictly by unique runTag -> returns all 5 episodes, paginated size=2 -> 3 pages
        ScreenMediaOperationsPageView page0 = mediaOperationsUseCase.getOperationsQueuePage("ALL", runTag, 0, 2);
        assertThat(page0.totalElements()).isEqualTo(5L);
        assertThat(page0.totalPages()).isEqualTo(3);
        assertThat(page0.items()).hasSize(2);
        // Active LEASED episode 1 MUST appear first, followed by earliest PENDING episode 2
        assertThat(page0.items().get(0).jobId()).isEqualTo(jobIds.get(0));
        assertThat(page0.items().get(0).status()).isEqualTo("LEASED");
        assertThat(page0.items().get(0).episodeNumber()).isEqualTo(1);
        assertThat(page0.items().get(0).titleName()).contains(runTag);
        assertThat(page0.items().get(0).sourceFilename()).isEqualTo("Kiem_Lai_Phan1_Tap1_4K.mp4");
        assertThat(page0.items().get(1).jobId()).isEqualTo(jobIds.get(1));
        assertThat(page0.items().get(1).status()).isEqualTo("PENDING");
        assertThat(page0.items().get(1).episodeNumber()).isEqualTo(2);

        // Storage health gate OPEN surfaces truthfully without fabricating healthy state
        storageHealthGate.recordAuthorizationFailure("HTTP 403 AccessDenied");
        ScreenMediaOperationsPageView degradedPage = mediaOperationsUseCase.getOperationsQueuePage("ALL", runTag, 0, 5);
        assertThat(degradedPage.summary().storageHealthState()).isEqualTo(StorageHealthState.DEGRADED_OPEN.name());
        assertThat(degradedPage.summary().storageHealthReason()).contains("403");
        // No scheduler running in test context, active lease has fresh heartbeat -> truthful worker status
        assertThat(degradedPage.summary().workerHealthState()).isIn(
                WorkerHealthState.ONLINE.name(), WorkerHealthState.OFFLINE.name()
        );

        // Cancel ONLY Episode 3 -> verify Episodes 1, 2, 4, 5 are completely unaffected!
        boolean cancelled = mediaOperationsUseCase.cancelJob(jobIds.get(2), "Cancel ep3 only");
        assertThat(cancelled).isTrue();
        assertThat(packagingJobRepository.findById(jobIds.get(2)).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.CANCELLED);
        assertThat(packagingJobRepository.findById(jobIds.get(0)).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        assertThat(packagingJobRepository.findById(jobIds.get(1)).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(packagingJobRepository.findById(jobIds.get(3)).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(packagingJobRepository.findById(jobIds.get(4)).orElseThrow().getStatus())
                .isEqualTo(MediaVideoPackagingJobStatus.PENDING);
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
    }
}
