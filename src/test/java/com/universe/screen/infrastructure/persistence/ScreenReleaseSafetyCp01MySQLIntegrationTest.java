package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.asset.PurgeMediaAssetMetadataService;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaAssetVersionPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaImageVariantPersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryVideoUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Isolated real MySQL 8 integration suite verifying MS08-RELEASE-SAFETY-FIX01 (CP-01)
 * under real InnoDB locks, JPA repositories, and Flyway-validated schema:
 * <ul>
 *   <li>T1 (AUD-03): V101 {@code media_hls_track_packages} purge refusal (direct &amp; targeting audio)
 *       and real archive/delete lifecycle transitions;</li>
 *   <li>T2 (AUD-02): Deterministic {@code CHAR(36)} lock ordering on fresh test-owned boundary UUIDs
 *       ({@code 7...} vs {@code 8...}) with zero InnoDB deadlock and deterministic latch synchronization;</li>
 *   <li>T3 (AUD-08 / CP01-R1): Deterministic InnoDB {@code REPEATABLE READ} stale-snapshot closure
 *       proving that an already-open MVCC snapshot + Hibernate L1 cache cannot bypass the live
 *       public audio protection guard when another transaction commits an archival first;</li>
 *   <li>T4 (AUD-08): Simultaneous dual-thread concurrent audio track archival on a live {@code PUBLISHED}
 *       Local-First entry verifying exactly one succeeds, exactly one fails specifically with the
 *       AUD-08 business invariant, and exactly one compatible READY PUBLISHED PUBLIC track survives.</li>
 * </ul>
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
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
        MediaImageVariantPersistenceAdapter.class,
        MediaVideoHlsPackagePersistenceAdapter.class,
        MediaVideoPackagingJobPersistenceAdapter.class,
        JpaMediaHlsTrackPackageAdapter.class,
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenEntrySubtitlePersistenceAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        PurgeMediaAssetMetadataService.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        MediaHlsHybridPackagingContractService.class,
        ScreenHybridPackagingAdapter.class,
        ScreenReleaseSafetyCp01MySQLIntegrationTest.TestWiringConfig.class
})
@DisplayName("MS08 Release Safety CP-01 Real MySQL 8 Integration Tests")
class ScreenReleaseSafetyCp01MySQLIntegrationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-08T04:00:00Z");
    private static final StorageProviderId SOURCE_PROVIDER = StorageProviderId.of("r2-movie");
    private static final StorageProviderId HLS_PROVIDER = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final ContentHash HASH_1 = ContentHash.of("1".repeat(64));
    private static final ContentHash HASH_MANIFEST = ContentHash.of("b".repeat(64));
    private static final String PUBLIC_BUCKET = "kiemlai-hls-pub";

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
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private PurgeMediaAssetMetadataService purgeMetadataService;
    @Autowired private CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Autowired private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Autowired private ScreenHybridPackagingPort hybridPackagingPort;

    private final List<UUID> trackedAudioTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedVideoTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAudioTrackIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyLocalIsolationTargetAndRepeatableRead() throws SQLException {
        testClockRef.set(BASE_TIME);
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getMetaData().getURL()).contains("3306").contains("kiemlai_test");
            assertThat(conn.getCatalog()).isEqualTo("kiemlai_test");
        }
        String isolation = jdbcTemplate.queryForObject("SELECT @@transaction_isolation", String.class);
        assertThat(isolation).isEqualTo("REPEATABLE-READ");
    }

    @AfterEach
    void cleanupTestOwnedFixturesChildBeforeParent() {
        // 1. AUDIO_ONLY track packages MUST be deleted before referenced VIDEO_ONLY packages (FK target_video_package_id)
        synchronized (trackedAudioTrackPackageIds) {
            for (UUID id : trackedAudioTrackPackageIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", id.toString());
            }
            trackedAudioTrackPackageIds.clear();
        }
        synchronized (trackedVideoTrackPackageIds) {
            for (UUID id : trackedVideoTrackPackageIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", id.toString());
            }
            trackedVideoTrackPackageIds.clear();
        }
        // Fallback cleanup strictly scoped to test-owned asset IDs (AUDIO_ONLY first, then VIDEO_ONLY, then jobs/legacy)
        synchronized (trackedAssetIds) {
            for (UUID assetId : trackedAssetIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'AUDIO_ONLY'", assetId.toString());
            }
            for (UUID assetId : trackedAssetIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", assetId.toString());
                jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", assetId.toString());
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
            }
        }
        // 2. Screen child -> parent cleanup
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
        // 3. Media versions -> MediaAsset root cleanup (strictly test-owned IDs only)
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
    @DisplayName("T1 (AUD-03): Real MySQL V101 track packages enforce archive READY preservation, delete supersession, and metadata purge refusal")
    void realMySqlHybridTrackPackageLifecycleAndPurgeRefusal() {
        SeededAsset video = seedAsset(UUID.randomUUID(), MediaType.VIDEO, MediaVisibility.PRIVATE, "video/mp4");
        SeededAsset audio = seedAsset(UUID.randomUUID(), MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/mp4");

        TrackPackageRecord videoReady = saveReadyTrackPackage(candidateVideoRecord(video.assetId(), video.versionId(), 1));
        TrackPackageRecord audioReady = saveReadyTrackPackage(candidateAudioRecord(
                audio.assetId(), audio.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoReady.id()
        ));

        // Insert a PROCESSING AUDIO_ONLY row directly in MySQL to verify archive abandonment
        UUID audioProcessingId = UUID.randomUUID();
        trackedAudioTrackPackageIds.add(audioProcessingId);
        UUID procPkgUuid = UUID.randomUUID();
        String procPrefix = HlsPackageKeyValidator
                .buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, audio.assetId(), 1, procPkgUuid).value();
        jdbcTemplate.update(
                """
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, target_video_package_id, segment_duration_seconds,
                    status, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PUBLIC_HLS', ?, ?, ?, ?, ?, 6, 'PROCESSING', ?, ?, 0)
                """,
                audioProcessingId.toString(), audio.assetId().toString(), audio.versionId().toString(),
                procPkgUuid.toString(), HLS_PROVIDER.value(), PUBLIC_BUCKET,
                procPrefix, procPrefix + "playlist.m3u8", videoReady.id().toString(),
                Timestamp.from(BASE_TIME), Timestamp.from(BASE_TIME)
        );

        assertThat(trackPackagePort.existsByAssetId(video.assetId())).isTrue();
        assertThat(trackPackagePort.existsByAssetId(audio.assetId())).isTrue();
        assertThat(trackPackagePort.existsAudioPackageTargetingVideoAsset(video.assetId())).isTrue();

        // 1. Archive abandons PROCESSING -> ABANDONED while preserving READY intact
        testClockRef.set(BASE_TIME.plusSeconds(30));
        TransactionTemplate archiveTx = new TransactionTemplate(transactionManager);
        archiveTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        archiveTx.executeWithoutResult(status ->
                cancelOrSupersedeUseCase.cancelActivePackagingForArchiveInCurrentTransaction(audio.assetId(), "archive-test")
        );

        assertThat(trackPackagePort.findById(audioProcessingId).orElseThrow().status()).isEqualTo("ABANDONED");
        assertThat(trackPackagePort.findById(audioReady.id()).orElseThrow().status()).isEqualTo("READY");

        // 2. Delete supersedes READY -> SUPERSEDED without removing rows
        testClockRef.set(BASE_TIME.plusSeconds(60));
        cancelOrSupersedeUseCase.cancelAllForAssetDeletion(audio.assetId(), "delete-test");
        assertThat(trackPackagePort.findById(audioReady.id()).orElseThrow().status()).isEqualTo("SUPERSEDED");

        // 3. Mark both assets DELETED and verify PurgeMediaAssetMetadataService refuses purge while V101 rows exist
        markAssetDeleted(audio.assetId(), BASE_TIME.plusSeconds(90));
        markAssetDeleted(video.assetId(), BASE_TIME.plusSeconds(90));

        assertThatThrownBy(() -> purgeMetadataService.execute(audio.assetId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Hybrid track packages");
        assertThatThrownBy(() -> purgeMetadataService.execute(video.assetId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Hybrid track packages");

        assertThat(mediaAssetRepository.findById(audio.assetId())).isPresent();
        assertThat(mediaAssetRepository.findById(video.assetId())).isPresent();
    }

    @Test
    @Order(2)
    @DisplayName("T2 (AUD-02 / CP01-R3): Real MySQL InnoDB lock-order proof on fresh test-owned boundary UUIDs (7... vs 8...)")
    void realMySqlBoundaryUuidLockOrderingZeroDeadlock() throws Exception {
        // Fresh test-owned random UUIDs straddling the signed-long vs CHAR(36) boundary (never touches pre-existing rows)
        UUID lowChar36HighSigned = randomBoundaryUuidWithLeadingHex('7');
        UUID highChar36LowSigned = randomBoundaryUuidWithLeadingHex('8');
        assertThat(highChar36LowSigned.compareTo(lowChar36HighSigned))
                .as("Signed UUID.compareTo puts 8... before 7...")
                .isNegative();
        assertThat(lowChar36HighSigned.toString().compareTo(highChar36LowSigned.toString()))
                .as("Unsigned CHAR(36) UUID.toString().compareTo puts 7... before 8...")
                .isNegative();

        seedAsset(lowChar36HighSigned, MediaType.VIDEO, MediaVisibility.PRIVATE, "video/mp4");
        seedAsset(highChar36LowSigned, MediaType.VIDEO, MediaVisibility.PRIVATE, "video/mp4");

        UUID titleId = seedTitle(ScreenStructure.SERIES, false);
        UUID entryId = seedEntry(titleId, highChar36LowSigned, false);

        List<UUID> t2RequestedLockOrder = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch t1LockedLow7 = new CountDownLatch(1);
        CountDownLatch t2EnteringFirstAssetLock = new CountDownLatch(1);

        ScreenMediaValidationPort noopValidation = mock(ScreenMediaValidationPort.class);
        ScreenMediaVisibilityPort realLockingVisibilityPort = new ScreenMediaVisibilityPort() {
            @Override public void lockAndValidateActiveVideoAsset(UUID mediaAssetId) {
                mediaAssetRepository.findByIdForUpdate(mediaAssetId).orElseThrow();
            }
            @Override public ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID mediaAssetId) {
                t2RequestedLockOrder.add(mediaAssetId);
                t2EnteringFirstAssetLock.countDown();
                MediaAsset asset = mediaAssetRepository.findByIdForUpdate(mediaAssetId).orElseThrow();
                return new ScreenMediaAssetInspectionDTO(
                        asset.getId(), asset.getMediaType().name(), asset.getStatus().name()
                );
            }
            @Override public void makeVideoPublic(UUID mediaAssetId, UUID entryIdArg) {}
            @Override public void makeVideoPrivate(UUID mediaAssetId, UUID entryIdArg) {}
            @Override public void validateVideoProvenance(UUID mediaAssetId, UUID entryIdArg) {}
        };

        ReplaceScreenEntryVideoUseCase replaceUseCase = new ReplaceScreenEntryVideoUseCase(
                titleRepository, entryRepository, noopValidation, realLockingVisibilityPort, testClockRef::get
        );
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Thread 1 mimics CompleteVerifiedHybridHlsPackagingJobUseCase: locks 7... FIRST, then 8... SECOND
            Future<Void> f1 = pool.submit(() -> {
                txTemplate.executeWithoutResult(status -> {
                    mediaAssetRepository.findByIdForUpdate(lowChar36HighSigned).orElseThrow();
                    t1LockedLow7.countDown();
                    try {
                        // Deterministically wait until Thread 2 has entered its first lock acquisition
                        assertThat(t2EnteringFirstAssetLock.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    // Thread 2's first requested lock MUST already be 7... (so Thread 2 blocks on InnoDB for 7...,
                    // never locking 8... first, allowing Thread 1 to acquire 8... with ZERO deadlock!)
                    assertThat(t2RequestedLockOrder).isNotEmpty();
                    assertThat(t2RequestedLockOrder.get(0)).isEqualTo(lowChar36HighSigned);
                    mediaAssetRepository.findByIdForUpdate(highChar36LowSigned).orElseThrow();
                });
                return null;
            });

            // Thread 2 replaces 8... -> 7... inside a real MySQL tx
            Future<Void> f2 = pool.submit(() -> {
                assertThat(t1LockedLow7.await(5, TimeUnit.SECONDS)).isTrue();
                txTemplate.executeWithoutResult(status ->
                        replaceUseCase.execute(titleId, entryId, lowChar36HighSigned, highChar36LowSigned)
                );
                return null;
            });

            f1.get(15, TimeUnit.SECONDS);
            f2.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(t2RequestedLockOrder).containsExactly(lowChar36HighSigned, highChar36LowSigned);
        ScreenEntry updated = entryRepository.findById(entryId).orElseThrow();
        assertThat(updated.getVideoMediaAssetId()).isEqualTo(lowChar36HighSigned);
    }

    @Test
    @Order(3)
    @DisplayName("T3 (AUD-08 / CP01-R1): Deterministic REPEATABLE READ stale-snapshot test proves committed archival is observed via PRIMARY LOCK IN SHARE MODE current-read")
    void realMySqlDeterministicStaleSnapshotCannotBypassLastPublicAudioGuard() throws Exception {
        SeededAsset video = seedAsset(UUID.randomUUID(), MediaType.VIDEO, MediaVisibility.PRIVATE, "video/mp4");
        SeededAsset audio1 = seedAsset(UUID.randomUUID(), MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/mp4");
        SeededAsset audio2 = seedAsset(UUID.randomUUID(), MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/mp4");

        TrackPackageRecord videoPkg = saveReadyTrackPackage(candidateVideoRecord(video.assetId(), video.versionId(), 1));
        saveReadyTrackPackage(candidateAudioRecord(audio1.assetId(), audio1.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoPkg.id()));
        saveReadyTrackPackage(candidateAudioRecord(audio2.assetId(), audio2.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoPkg.id()));

        UUID titleId = seedTitle(ScreenStructure.SERIES, true);
        UUID entryId = seedEntry(titleId, video.assetId(), true);
        UUID track1Id = seedPublishedPublicAudioTrack(entryId, audio1.assetId(), ScreenTrackKind.ORIGINAL, true, 0);
        UUID track2Id = seedPublishedPublicAudioTrack(entryId, audio2.assetId(), ScreenTrackKind.DUBBED, false, 1);

        ManageScreenEntryTracksUseCase tracksUseCase = createLocalFirstTracksUseCase(video.assetId());
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        CountDownLatch tx2OpenedStaleSnapshot = new CountDownLatch(1);
        CountDownLatch tx1CommittedTrack1Archive = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Tx2 opens a real InnoDB REPEATABLE READ transaction FIRST and executes a non-locking SELECT
            // so its MVCC read-view snapshot (AND Hibernate L1 cache) sees BOTH track1 and track2 as PUBLISHED!
            Future<Throwable> f2 = pool.submit(() -> txTemplate.execute(status -> {
                List<ScreenEntryAudioTrack> staleSnapshotTracks = audioTrackRepository.findByScreenEntryId(entryId);
                assertThat(staleSnapshotTracks).hasSize(2);
                assertThat(staleSnapshotTracks)
                        .allMatch(t -> t.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED);
                tx2OpenedStaleSnapshot.countDown();
                try {
                    assertThat(tx1CommittedTrack1Archive.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                // Confirm that an ordinary non-locking REPEATABLE READ query inside Tx2 STILL sees stale PUBLISHED!
                List<ScreenEntryAudioTrack> stillStaleOrdinaryRead = audioTrackRepository.findByScreenEntryId(entryId);
                assertThat(stillStaleOrdinaryRead)
                        .as("Proves InnoDB REPEATABLE READ ordinary SELECT is genuinely stale before CP01-R1 current-read")
                        .allMatch(t -> t.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED);

                // Now invoke archiveAudioTrack(track2) inside Tx2 — CP01-R1 current-read MUST observe track1=ARCHIVED and reject!
                try {
                    tracksUseCase.archiveAudioTrack(titleId, entryId, track2Id);
                    return null;
                } catch (Throwable ex) {
                    status.setRollbackOnly();
                    return ex;
                }
            }));

            // Tx1 waits until Tx2's stale snapshot is established, then archives track1 and COMMITS
            Future<ScreenEntryAudioTrackDTO> f1 = pool.submit(() -> {
                assertThat(tx2OpenedStaleSnapshot.await(10, TimeUnit.SECONDS)).isTrue();
                ScreenEntryAudioTrackDTO archived = tracksUseCase.archiveAudioTrack(titleId, entryId, track1Id);
                tx1CommittedTrack1Archive.countDown();
                return archived;
            });

            ScreenEntryAudioTrackDTO tx1Result = f1.get(15, TimeUnit.SECONDS);
            Throwable tx2Rejection = f2.get(15, TimeUnit.SECONDS);

            assertThat(tx1Result.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
            assertThat(tx2Rejection)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("luồng âm thanh công khai")
                    .hasMessageContaining("PUBLISHED")
                    .hasMessageContaining("READY");
        } finally {
            pool.shutdownNow();
        }

        // Verify persisted MySQL state: track1=ARCHIVED, track2=PUBLISHED (exactly 1 compatible READY PUBLIC survives)
        assertThat(audioTrackRepository.findById(track1Id).orElseThrow().getPublicationStatus())
                .isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(audioTrackRepository.findById(track2Id).orElseThrow().getPublicationStatus())
                .isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
    }

    @Test
    @Order(4)
    @DisplayName("T4 (AUD-08): Real MySQL simultaneous concurrent archival of two READY PUBLIC audio tracks guarantees exactly one survives")
    void realMySqlConcurrentAudioArchivalPreservesLastReadyPublicAudio() throws Exception {
        SeededAsset video = seedAsset(UUID.randomUUID(), MediaType.VIDEO, MediaVisibility.PRIVATE, "video/mp4");
        SeededAsset audio1 = seedAsset(UUID.randomUUID(), MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/mp4");
        SeededAsset audio2 = seedAsset(UUID.randomUUID(), MediaType.AUDIO, MediaVisibility.PRIVATE, "audio/mp4");

        TrackPackageRecord videoPkg = saveReadyTrackPackage(candidateVideoRecord(video.assetId(), video.versionId(), 1));
        saveReadyTrackPackage(candidateAudioRecord(audio1.assetId(), audio1.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoPkg.id()));
        saveReadyTrackPackage(candidateAudioRecord(audio2.assetId(), audio2.versionId(), 1, HlsStorageDestination.PUBLIC_HLS, videoPkg.id()));

        UUID titleId = seedTitle(ScreenStructure.SERIES, true);
        UUID entryId = seedEntry(titleId, video.assetId(), true);
        UUID track1Id = seedPublishedPublicAudioTrack(entryId, audio1.assetId(), ScreenTrackKind.ORIGINAL, true, 0);
        UUID track2Id = seedPublishedPublicAudioTrack(entryId, audio2.assetId(), ScreenTrackKind.DUBBED, false, 1);

        ManageScreenEntryTracksUseCase tracksUseCase = createLocalFirstTracksUseCase(video.assetId());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    return tracksUseCase.archiveAudioTrack(titleId, entryId, track1Id);
                } catch (Throwable ex) {
                    return ex;
                }
            });
            Future<Object> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    return tracksUseCase.archiveAudioTrack(titleId, entryId, track2Id);
                } catch (Throwable ex) {
                    return ex;
                }
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            Object r1 = f1.get(15, TimeUnit.SECONDS);
            Object r2 = f2.get(15, TimeUnit.SECONDS);

            List<ScreenEntryAudioTrackDTO> successes = new ArrayList<>();
            List<Throwable> failures = new ArrayList<>();
            for (Object r : List.of(r1, r2)) {
                if (r instanceof ScreenEntryAudioTrackDTO dto) {
                    successes.add(dto);
                } else if (r instanceof Throwable t) {
                    failures.add(t);
                }
            }
            assertThat(successes).hasSize(1);
            assertThat(successes.get(0).publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
            assertThat(failures).hasSize(1);
            assertThat(failures.get(0))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("luồng âm thanh công khai")
                    .hasMessageContaining("PUBLISHED")
                    .hasMessageContaining("READY");
        } finally {
            pool.shutdownNow();
        }

        List<ScreenEntryAudioTrack> finalTracks = audioTrackRepository.findByScreenEntryId(entryId);
        long survivingPublished = finalTracks.stream()
                .filter(t -> t.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED)
                .count();
        long archived = finalTracks.stream()
                .filter(t -> t.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED)
                .count();
        assertThat(survivingPublished).isEqualTo(1);
        assertThat(archived).isEqualTo(1);
    }

    private ManageScreenEntryTracksUseCase createLocalFirstTracksUseCase(UUID videoAssetId) {
        ScreenTrackMediaContractPort trackMedia = mock(ScreenTrackMediaContractPort.class);
        ScreenMediaVisibilityPort localFirstVisibility = mock(ScreenMediaVisibilityPort.class);
        when(localFirstVisibility.isLocalFirstHlsOnlyVideo(videoAssetId)).thenReturn(true);
        return new ManageScreenEntryTracksUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                trackMedia,
                mock(ScreenHlsTrackTransitionPort.class),
                transactionManager,
                localFirstVisibility,
                hybridPackagingPort
        );
    }

    private static UUID randomBoundaryUuidWithLeadingHex(char leadingHexNibble) {
        String raw = UUID.randomUUID().toString();
        return UUID.fromString(leadingHexNibble + raw.substring(1));
    }

    private record SeededAsset(UUID assetId, UUID versionId) {}

    private SeededAsset seedAsset(UUID assetId, MediaType type, MediaVisibility visibility, String mime) {
        UUID versionId = UUID.randomUUID();
        Instant now = testClockRef.get();
        // Register ownership BEFORE insert so partial failure still cleans up
        trackedAssetIds.add(assetId);
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            MediaAsset asset = MediaAsset.registerInitial(assetId, type, visibility, now);
            mediaAssetRepository.save(asset);
            MediaAssetVersion v1 = MediaAssetVersion.create(
                    versionId, assetId, 1,
                    StorageLocation.of(SOURCE_PROVIDER, StorageKey.of("cp01/" + assetId + "/v1.bin")),
                    null, HASH_1, MimeType.of(mime), 4096L, "source.bin", now
            );
            mediaAssetVersionRepository.save(v1);
        });
        return new SeededAsset(assetId, versionId);
    }

    private void markAssetDeleted(UUID assetId, Instant deletedAt) {
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            MediaAsset asset = mediaAssetRepository.findByIdForUpdate(assetId).orElseThrow();
            asset.markDeleted(deletedAt);
            mediaAssetRepository.save(asset);
        });
    }

    private UUID seedTitle(ScreenStructure structure, boolean publish) {
        UUID titleId = UUID.randomUUID();
        Instant now = testClockRef.get();
        trackedTitleIds.add(titleId);
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            ScreenTitle title = ScreenTitle.createDraft(
                    titleId, "cp01-" + titleId.toString().substring(0, 8), "CP01 Title",
                    structure, ScreenPresentation.ANIMATION_3D, now
            );
            if (publish) {
                title.publish(now);
            }
            titleRepository.save(title);
        });
        return titleId;
    }

    private UUID seedEntry(UUID titleId, UUID videoAssetId, boolean publish) {
        UUID entryId = UUID.randomUUID();
        Instant now = testClockRef.get();
        trackedEntryIds.add(entryId);
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            ScreenEntry entry = ScreenEntry.createDraft(
                    entryId, titleId, "ep-" + entryId.toString().substring(0, 8),
                    ScreenEntryType.EPISODE, 1, "Ep 1", null, videoAssetId, null, 1200L, now
            );
            if (publish) {
                entry.publish(now);
            }
            entryRepository.save(entry);
        });
        return entryId;
    }

    private UUID seedPublishedPublicAudioTrack(
            UUID entryId, UUID audioAssetId, ScreenTrackKind kind, boolean isDefault, int sortOrder
    ) {
        UUID trackId = UUID.randomUUID();
        Instant now = testClockRef.get();
        trackedAudioTrackIds.add(trackId);
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> {
            ScreenEntryAudioTrack track = ScreenEntryAudioTrack.createDraft(
                    trackId, entryId, audioAssetId, kind, "vi", "Public Audio " + sortOrder,
                    ScreenTrackAccessMode.PUBLIC, isDefault, sortOrder, now
            );
            track.publish(now);
            audioTrackRepository.save(track);
        });
        return trackId;
    }

    private TrackPackageRecord saveReadyTrackPackage(TrackPackageRecord record) {
        if (record.packageMode() == HlsPackageMode.AUDIO_ONLY) {
            trackedAudioTrackPackageIds.add(record.id());
        } else {
            trackedVideoTrackPackageIds.add(record.id());
        }
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tt.execute(status -> trackPackagePort.saveNewReadyPackage(record));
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
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator
                .buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, audioAssetId, versionNumber, pkgUuid).value();
        Instant now = testClockRef.get();
        return new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, versionId, versionNumber, pkgUuid,
                HlsPackageMode.AUDIO_ONLY, dest,
                HLS_PROVIDER.value(), PUBLIC_BUCKET, prefix, prefix + "playlist.m3u8",
                HASH_MANIFEST.value(), targetVideoPkgId, 6, 12.0, 48000, 2,
                "{\"audio\":true}", "{}", 2048L, 4, "READY", now, now, now
        );
    }
}
