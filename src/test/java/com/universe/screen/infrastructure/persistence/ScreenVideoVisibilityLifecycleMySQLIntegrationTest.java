package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.contracts.dto.ChangeMediaVisibilityRequestDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetInspectionDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalFirstAssetInfoDTO;
import com.universe.screen.application.exceptions.ScreenVideoProvenanceException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseMembershipRepositoryPort;
import com.universe.screen.application.ports.ScreenFranchiseRepositoryPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingExpectation;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.AudioTrackPackagingStatusView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingRequestOutcomeView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.HybridPackagingStatusView;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.screen.application.ports.ScreenMediaVisibilityPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ArchiveScreenEntryUseCase;
import com.universe.screen.application.usecase.ArchiveScreenTitleUseCase;
import com.universe.screen.application.usecase.AttachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.PublishScreenEntryUseCase;
import com.universe.screen.application.usecase.PublishScreenTitleUseCase;
import com.universe.screen.application.usecase.ReconcileScreenEntryVideoVisibilityUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryVideoUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenFranchise;
import com.universe.screen.domain.ScreenFranchiseMembership;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.infrastructure.media.ScreenMediaValidationAdapter;
import com.universe.screen.infrastructure.media.ScreenMediaVisibilityAdapter;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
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
import org.springframework.context.annotation.Primary;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real Physical MySQL Integration Test Suite for Screen Video Visibility Lifecycle.
 *
 * <p>Executes strictly against local loopback {@code 127.0.0.1:3306/kiemlai_test}.
 * Never runs against shared Aiven or production databases.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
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
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenTitlePersistenceAdapter.class,
        ScreenFranchisePersistenceAdapter.class,
        ScreenFranchiseMembershipPersistenceAdapter.class,
        ScreenMediaValidationAdapter.class,
        ScreenMediaVisibilityAdapter.class,
        PublishScreenTitleUseCase.class,
        ArchiveScreenTitleUseCase.class,
        PublishScreenEntryUseCase.class,
        ArchiveScreenEntryUseCase.class,
        AttachScreenEntryVideoUseCase.class,
        ReplaceScreenEntryVideoUseCase.class,
        ReconcileScreenEntryVideoVisibilityUseCase.class,
        ScreenVideoVisibilityLifecycleMySQLIntegrationTest.TestWiringConfig.class
})
@DisplayName("Screen Video Visibility Lifecycle Real MySQL Integration Tests")
class ScreenVideoVisibilityLifecycleMySQLIntegrationTest {

    private static final String DEFAULT_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String EXPECTED_REPLACE_ARCHIVED_MESSAGE =
            "Không thể thay thế video cho tập phim hoặc tựa phim đã lưu trữ (ARCHIVED).";
    private static final String EXPECTED_ATTACH_ARCHIVED_MESSAGE =
            "Không thể gắn video mới cho tập phim hoặc tựa phim đã lưu trữ (ARCHIVED).";

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ScreenTitleRepositoryPort titleRepository;

    @Autowired
    private ScreenEntryRepositoryPort entryRepository;

    @Autowired
    private ScreenFranchiseRepositoryPort franchiseRepository;

    @Autowired
    private ScreenFranchiseMembershipRepositoryPort franchiseMembershipRepository;

    @Autowired
    private ScreenMediaVisibilityPort mediaVisibilityPort;

    @Autowired
    private PublishScreenTitleUseCase publishTitleUseCase;

    @Autowired
    private ArchiveScreenTitleUseCase archiveTitleUseCase;

    @Autowired
    private PublishScreenEntryUseCase publishEntryUseCase;

    @Autowired
    private ArchiveScreenEntryUseCase archiveEntryUseCase;

    @Autowired
    private AttachScreenEntryVideoUseCase attachEntryVideoUseCase;

    @Autowired
    private ReplaceScreenEntryVideoUseCase replaceEntryVideoUseCase;

    @Autowired
    private ReconcileScreenEntryVideoVisibilityUseCase reconcileUseCase;

    private static final AtomicBoolean simulateVisibilityFailure = new AtomicBoolean(false);
    private static final AtomicReference<Consumer<UUID>> beforeMediaLockHook = new AtomicReference<>();
    private static final AtomicReference<Consumer<ChangeMediaVisibilityRequestDTO>> beforeChangeVisibilityHook = new AtomicReference<>();

    // Strict tracking for foreign-key ordered teardown
    private final List<UUID> trackedAudioTrackIds = Collections.synchronizedList(new ArrayList<>());
    private final Set<UUID> trackedAudioTrackEntryIds = Collections.synchronizedSet(new HashSet<>());
    private final List<UUID> trackedEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedMembershipIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedFranchiseIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedVersionIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        simulateVisibilityFailure.set(false);
        beforeMediaLockHook.set(null);
        beforeChangeVisibilityHook.set(null);

        // Target Database Safety Guard: verify strictly local kiemlai_test
        try (Connection conn = dataSource.getConnection()) {
            String url = conn.getMetaData().getURL();
            String catalog = conn.getCatalog();
            assertThat(url).as("Database URL must be local loopback on port 3306").contains("3306");
            assertThat(url).as("Database URL must point to kiemlai_test").contains("kiemlai_test");
            assertThat(catalog).as("Active catalog must be kiemlai_test").isEqualTo("kiemlai_test");

            // Session lock timeout to fail fast on deadlocks/hangs
            try (var stmt = conn.createStatement()) {
                stmt.execute("SET SESSION innodb_lock_wait_timeout = 3");
            }
        } catch (SQLException e) {
            throw new RuntimeException("Target Database Guard failed", e);
        }

        cleanupAll();
    }

    @AfterEach
    void tearDown() {
        simulateVisibilityFailure.set(false);
        beforeMediaLockHook.set(null);
        beforeChangeVisibilityHook.set(null);
        cleanupAll();
    }

    private void cleanupAll() {
        synchronized (trackedAudioTrackIds) {
            for (UUID id : trackedAudioTrackIds) {
                jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE id = ?", id.toString());
            }
            trackedAudioTrackIds.clear();
        }
        trackedAudioTrackEntryIds.clear();
        synchronized (trackedEntryIds) {
            for (UUID id : trackedEntryIds) {
                jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", id.toString());
            }
            trackedEntryIds.clear();
        }
        synchronized (trackedMembershipIds) {
            for (UUID id : trackedMembershipIds) {
                jdbcTemplate.update("DELETE FROM screen_franchise_memberships WHERE id = ?", id.toString());
            }
            trackedMembershipIds.clear();
        }
        synchronized (trackedFranchiseIds) {
            for (UUID id : trackedFranchiseIds) {
                jdbcTemplate.update("DELETE FROM screen_franchises WHERE id = ?", id.toString());
            }
            trackedFranchiseIds.clear();
        }
        synchronized (trackedTitleIds) {
            for (UUID id : trackedTitleIds) {
                jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", id.toString());
            }
            trackedTitleIds.clear();
        }
        synchronized (trackedVersionIds) {
            for (UUID id : trackedVersionIds) {
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE id = ?", id.toString());
            }
            trackedVersionIds.clear();
        }
        synchronized (trackedAssetIds) {
            for (UUID id : trackedAssetIds) {
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", id.toString());
            }
            trackedAssetIds.clear();
        }
    }

    private UUID seedMediaAsset(String visibility) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Instant now = Instant.now().minusSeconds(5);
        Timestamp tsNow = Timestamp.from(now);
        String storageKey = "videos/" + assetId + "/v1.mp4";

        jdbcTemplate.update("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version)
                VALUES (?, 'VIDEO', ?, 'ACTIVE', 1, ?, ?, 0)
                """, assetId.toString(), visibility, tsNow, tsNow);
        trackedAssetIds.add(assetId);

        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    public_url, content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (
                    ?, ?, 1, 'local-source', ?,
                    NULL, ?, 'video/mp4', 26214400, 'test.mp4', ?
                )
                """, versionId.toString(), assetId.toString(), storageKey,
                DEFAULT_HASH, tsNow);
        trackedVersionIds.add(versionId);

        return assetId;
    }

    private void seedLocalVideoProvenance(UUID assetId, UUID targetEntryId) {
        jdbcTemplate.update(
                "UPDATE media_assets SET client_tag = ? WHERE id = ?",
                "screen.local-video:" + targetEntryId,
                assetId.toString()
        );
        seedReadyPublishedPublicAudioTrack(targetEntryId);
    }

    private void seedReadyPublishedPublicAudioTrack(UUID entryId) {
        if (!trackedAudioTrackEntryIds.add(entryId)) {
            return;
        }
        UUID audioAssetId = UUID.randomUUID();
        UUID audioVersionId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        Instant now = Instant.now().minusSeconds(5);
        Timestamp tsNow = Timestamp.from(now);

        jdbcTemplate.update("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version)
                VALUES (?, 'AUDIO', 'PUBLIC', 'ACTIVE', 1, ?, ?, 0)
                """, audioAssetId.toString(), tsNow, tsNow);
        trackedAssetIds.add(audioAssetId);

        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    public_url, content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (
                    ?, ?, 1, 'local-source', ?,
                    NULL, ?, 'audio/mp4', 1048576, 'test-audio.m4a', ?
                )
                """, audioVersionId.toString(), audioAssetId.toString(), "audio/" + audioAssetId + "/v1.m4a",
                DEFAULT_HASH, tsNow);
        trackedVersionIds.add(audioVersionId);

        jdbcTemplate.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, source_origin,
                    language_code, display_label, access_mode, publication_status,
                    is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version
                ) VALUES (
                    ?, ?, ?, 'ORIGINAL', NULL,
                    'vi', 'Original Audio', 'PUBLIC', 'PUBLISHED',
                    1, 0, 1, ?, ?, 0
                )
                """, trackId.toString(), entryId.toString(), audioAssetId.toString(), tsNow, tsNow);
        trackedAudioTrackIds.add(trackId);
    }

    private ScreenTitle seedTitle(String status) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Timestamp tsNow = Timestamp.from(now);
        String slug = "title-" + id.toString().substring(0, 8);

        jdbcTemplate.update("""
                INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, ?, 'Title Test', 'SERIES', 'ANIMATION_3D', ?, ?, ?, ?)
                """, id.toString(), slug, status, "PUBLISHED".equals(status) ? tsNow : null, tsNow, tsNow);
        trackedTitleIds.add(id);

        return titleRepository.findById(id).orElseThrow();
    }

    private final AtomicInteger episodeNumberSeq = new AtomicInteger(1);

    private ScreenEntry seedEntry(UUID titleId, UUID videoAssetId, String status) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Timestamp tsNow = Timestamp.from(now);
        String slug = "entry-" + id.toString().substring(0, 8);

        jdbcTemplate.update("""
                INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, status, published_at, created_at, updated_at)
                VALUES (?, ?, ?, 'EPISODE', ?, 'Entry Test', ?, ?, ?, ?, ?)
                """, id.toString(), titleId.toString(), slug, episodeNumberSeq.getAndIncrement(),
                videoAssetId != null ? videoAssetId.toString() : null,
                status, "PUBLISHED".equals(status) ? tsNow : null, tsNow, tsNow);
        trackedEntryIds.add(id);

        return entryRepository.findById(id).orElseThrow();
    }

    private String getMediaAssetVisibility(UUID assetId) {
        return jdbcTemplate.queryForObject(
                "SELECT visibility FROM media_assets WHERE id = ?",
                String.class,
                assetId.toString()
        );
    }

    private static void awaitOrFailWithCause(Future<?> future, String failureContext) throws Exception {
        try {
            future.get(15, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            throw new AssertionError(failureContext + ": " + cause, cause);
        }
    }

    private static boolean awaitMutationAllowingArchivedRejection(
            Future<?> future,
            String expectedArchivedMessage
    ) throws Exception {
        try {
            future.get(15, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (isExpectedArchivedRejection(cause, expectedArchivedMessage)) {
                return false;
            }
            throw new AssertionError(
                    "Unexpected failure in concurrent mutation (expected success or exact terminal ARCHIVED rejection): "
                            + cause,
                    cause
            );
        }
    }

    private static void assertRejectedByArchivedInvariant(
            Future<?> future,
            String expectedArchivedMessage
    ) throws Exception {
        try {
            future.get(15, TimeUnit.SECONDS);
            throw new AssertionError(
                    "Expected terminal ARCHIVED rejection <" + expectedArchivedMessage + "> but operation succeeded"
            );
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (!isExpectedArchivedRejection(cause, expectedArchivedMessage)) {
                throw new AssertionError(
                        "Expected exact terminal ARCHIVED IllegalStateException <" + expectedArchivedMessage
                                + ">, but got: " + cause,
                        cause
                );
            }
        }
    }

    private static boolean isExpectedArchivedRejection(Throwable cause, String expectedArchivedMessage) {
        return cause != null
                && cause.getClass() == IllegalStateException.class
                && expectedArchivedMessage.equals(cause.getMessage());
    }

    @Test
    @DisplayName("Scenario 1: Concurrent Publish Title & Publish Entry reconciles canonical local-first video safely to PRIVATE")
    void scenario1_concurrentPublishTitleAndPublishEntry() throws Exception {
        ScreenTitle title = seedTitle("DRAFT");
        UUID videoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), videoId, "DRAFT");
        seedLocalVideoProvenance(videoId, entry.getId());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<?> futureTitle = executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await(5, TimeUnit.SECONDS);
                    publishTitleUseCase.execute(title.getId());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            Future<?> futureEntry = executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await(5, TimeUnit.SECONDS);
                    publishEntryUseCase.execute(title.getId(), entry.getId());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            readyLatch.await(5, TimeUnit.SECONDS);
            startLatch.countDown();

            futureTitle.get(15, TimeUnit.SECONDS);
            futureEntry.get(15, TimeUnit.SECONDS);

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();

            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
            assertThat(updatedEntry.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
            assertThat(getMediaAssetVisibility(videoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 2: Concurrent Archive Title & Replace Video enforces legal serialization and leaves no orphaned PUBLIC video")
    void scenario2_concurrentArchiveTitleAndReplaceVideo() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID oldVideoId = seedMediaAsset("PRIVATE");
        UUID newVideoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), oldVideoId, "PUBLISHED");

        seedLocalVideoProvenance(oldVideoId, entry.getId());
        seedLocalVideoProvenance(newVideoId, entry.getId());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<Void> futureArchive = executor.submit(() -> {
                readyLatch.countDown();
                assertThat(startLatch.await(5, TimeUnit.SECONDS))
                        .as("Concurrent archive thread must receive start signal")
                        .isTrue();
                archiveTitleUseCase.execute(title.getId());
                return null;
            });

            Future<Void> futureReplace = executor.submit(() -> {
                readyLatch.countDown();
                assertThat(startLatch.await(5, TimeUnit.SECONDS))
                        .as("Concurrent replace thread must receive start signal")
                        .isTrue();
                replaceEntryVideoUseCase.execute(title.getId(), entry.getId(), newVideoId, oldVideoId);
                return null;
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS))
                    .as("Both concurrent threads must be ready before release")
                    .isTrue();
            startLatch.countDown();

            awaitOrFailWithCause(futureArchive, "Concurrent archive must succeed");
            boolean replaceSucceeded = awaitMutationAllowingArchivedRejection(
                    futureReplace,
                    EXPECTED_REPLACE_ARCHIVED_MESSAGE
            );

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);

            if (replaceSucceeded) {
                assertThat(updatedEntry.getVideoMediaAssetId())
                        .as("When replacement wins before archive, final entry must retain the newly attached video")
                        .isEqualTo(newVideoId);
            } else {
                assertThat(updatedEntry.getVideoMediaAssetId())
                        .as("When archive wins before replacement, original video attachment must remain unchanged")
                        .isEqualTo(oldVideoId);
            }

            // Neither old nor new video can remain PUBLIC since the title is ARCHIVED
            assertThat(getMediaAssetVisibility(oldVideoId)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(newVideoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 2a (Deterministic): Archive Title wins over concurrent Replace Video -> rejects replace with ARCHIVED invariant and preserves original attachment")
    void scenario2a_concurrentArchiveTitleAndReplaceVideo_archiveWinsRejectsReplace() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID oldVideoId = seedMediaAsset("PRIVATE");
        UUID newVideoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), oldVideoId, "PUBLISHED");

        seedLocalVideoProvenance(oldVideoId, entry.getId());
        seedLocalVideoProvenance(newVideoId, entry.getId());

        CountDownLatch replaceEnteredBeforeLockLatch = new CountDownLatch(1);
        CountDownLatch archiveCommittedLatch = new CountDownLatch(1);
        AtomicInteger replaceLockHookCalls = new AtomicInteger(0);

        // Pause tx-replace after existsById() established its REPEATABLE READ snapshot and BEFORE acquiring any lock.
        beforeMediaLockHook.set(assetId -> {
            if ("tx-replace".equals(Thread.currentThread().getName())
                    && replaceLockHookCalls.incrementAndGet() == 1) {
                replaceEnteredBeforeLockLatch.countDown();
                try {
                    assertThat(archiveCommittedLatch.await(10, TimeUnit.SECONDS))
                            .as("Archive transaction must commit while concurrent replace is paused before lock acquisition")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Void> futureReplace = executor.submit(() -> {
                Thread.currentThread().setName("tx-replace");
                try {
                    replaceEntryVideoUseCase.execute(title.getId(), entry.getId(), newVideoId, oldVideoId);
                    return null;
                } finally {
                    replaceEnteredBeforeLockLatch.countDown();
                }
            });

            Future<Void> futureArchive = executor.submit(() -> {
                Thread.currentThread().setName("tx-archive");
                try {
                    assertThat(replaceEnteredBeforeLockLatch.await(10, TimeUnit.SECONDS))
                            .as("Replace transaction must start before archive runs")
                            .isTrue();
                    archiveTitleUseCase.execute(title.getId());
                    return null;
                } finally {
                    archiveCommittedLatch.countDown();
                }
            });

            awaitOrFailWithCause(futureArchive, "Archive must succeed when it commits before replace");
            assertRejectedByArchivedInvariant(futureReplace, EXPECTED_REPLACE_ARCHIVED_MESSAGE);

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(updatedEntry.getVideoMediaAssetId())
                    .as("Original video attachment must remain unchanged when replacement is rejected by ARCHIVED guard")
                    .isEqualTo(oldVideoId);
            assertThat(getMediaAssetVisibility(oldVideoId)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(newVideoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 2b (Deterministic): Replace Video wins over concurrent Archive Title -> entry retains new video and both assets end PRIVATE")
    void scenario2b_concurrentArchiveTitleAndReplaceVideo_replaceWinsThenArchiveDemotesBoth() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID oldVideoId = seedMediaAsset("PRIVATE");
        UUID newVideoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), oldVideoId, "PUBLISHED");

        seedLocalVideoProvenance(oldVideoId, entry.getId());
        seedLocalVideoProvenance(newVideoId, entry.getId());

        CountDownLatch replaceHoldingLocksLatch = new CountDownLatch(1);
        CountDownLatch archiveReadyToRunLatch = new CountDownLatch(1);
        AtomicBoolean replaceReconciledNewVideo = new AtomicBoolean(false);
        AtomicBoolean archiveDemotedNewVideoPrivate = new AtomicBoolean(false);

        beforeChangeVisibilityHook.set(request -> {
            String threadName = Thread.currentThread().getName();
            if ("tx-replace".equals(threadName)
                    && newVideoId.equals(request.assetId())
                    && request.newVisibility() == MediaVisibilityDTO.PRIVATE) {
                replaceReconciledNewVideo.set(true);
                replaceHoldingLocksLatch.countDown();
                try {
                    assertThat(archiveReadyToRunLatch.await(10, TimeUnit.SECONDS))
                            .as("Archive thread must be released while replace holds title/entry locks")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            } else if ("tx-archive".equals(threadName)
                    && newVideoId.equals(request.assetId())
                    && request.newVisibility() == MediaVisibilityDTO.PRIVATE) {
                archiveDemotedNewVideoPrivate.set(true);
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Void> futureReplace = executor.submit(() -> {
                Thread.currentThread().setName("tx-replace");
                try {
                    replaceEntryVideoUseCase.execute(title.getId(), entry.getId(), newVideoId, oldVideoId);
                    return null;
                } finally {
                    replaceHoldingLocksLatch.countDown();
                }
            });

            Future<Void> futureArchive = executor.submit(() -> {
                Thread.currentThread().setName("tx-archive");
                try {
                    assertThat(replaceHoldingLocksLatch.await(10, TimeUnit.SECONDS))
                            .as("Replace transaction must hold locks and reach visibility reconciliation before archive enters")
                            .isTrue();
                    archiveReadyToRunLatch.countDown();
                    archiveTitleUseCase.execute(title.getId());
                    return null;
                } finally {
                    archiveReadyToRunLatch.countDown();
                }
            });

            awaitOrFailWithCause(futureReplace, "Replace must succeed when it acquires locks before archive");
            awaitOrFailWithCause(futureArchive, "Archive must succeed after replace commits");

            assertThat(replaceReconciledNewVideo.get())
                    .as("Replace must reconcile local-first video visibility before archive runs")
                    .isTrue();
            assertThat(archiveDemotedNewVideoPrivate.get())
                    .as("Archive must ensure the newly attached video remains PRIVATE")
                    .isTrue();

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(updatedEntry.getVideoMediaAssetId())
                    .as("Final entry must retain the newly attached video when replacement won before archive")
                    .isEqualTo(newVideoId);
            assertThat(getMediaAssetVisibility(oldVideoId)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(newVideoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 3: Concurrent Archive Title & Attach Video enforces legal serialization and does not leave video PUBLIC")
    void scenario3_concurrentArchiveTitleAndAttachVideo() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID videoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), null, "PUBLISHED");
        seedLocalVideoProvenance(videoId, entry.getId());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<Void> futureArchive = executor.submit(() -> {
                readyLatch.countDown();
                assertThat(startLatch.await(5, TimeUnit.SECONDS))
                        .as("Concurrent archive thread must receive start signal")
                        .isTrue();
                archiveTitleUseCase.execute(title.getId());
                return null;
            });

            Future<Void> futureAttach = executor.submit(() -> {
                readyLatch.countDown();
                assertThat(startLatch.await(5, TimeUnit.SECONDS))
                        .as("Concurrent attach thread must receive start signal")
                        .isTrue();
                attachEntryVideoUseCase.execute(title.getId(), entry.getId(), videoId);
                return null;
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS))
                    .as("Both concurrent threads must be ready before release")
                    .isTrue();
            startLatch.countDown();

            awaitOrFailWithCause(futureArchive, "Concurrent archive must succeed");
            boolean attachSucceeded = awaitMutationAllowingArchivedRejection(
                    futureAttach,
                    EXPECTED_ATTACH_ARCHIVED_MESSAGE
            );

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);

            if (attachSucceeded) {
                assertThat(updatedEntry.getVideoMediaAssetId())
                        .as("When attach wins before archive, entry must reference the attached video")
                        .isEqualTo(videoId);
            } else {
                assertThat(updatedEntry.getVideoMediaAssetId())
                        .as("When archive wins before attach, entry must remain without a video attachment")
                        .isNull();
            }

            assertThat(getMediaAssetVisibility(videoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 3a (Deterministic): Archive Title wins over concurrent Attach Video -> rejects attach with ARCHIVED invariant and leaves entry unattached")
    void scenario3a_concurrentArchiveTitleAndAttachVideo_archiveWinsRejectsAttach() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID videoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), null, "PUBLISHED");
        seedLocalVideoProvenance(videoId, entry.getId());

        CountDownLatch attachEnteredBeforeLockLatch = new CountDownLatch(1);
        CountDownLatch archiveCommittedLatch = new CountDownLatch(1);
        AtomicInteger attachLockHookCalls = new AtomicInteger(0);

        // Pause tx-attach after existsById() established its REPEATABLE READ snapshot and BEFORE acquiring any lock.
        beforeMediaLockHook.set(assetId -> {
            if ("tx-attach".equals(Thread.currentThread().getName())
                    && attachLockHookCalls.incrementAndGet() == 1) {
                attachEnteredBeforeLockLatch.countDown();
                try {
                    assertThat(archiveCommittedLatch.await(10, TimeUnit.SECONDS))
                            .as("Archive transaction must commit while concurrent attach is paused before lock acquisition")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Void> futureAttach = executor.submit(() -> {
                Thread.currentThread().setName("tx-attach");
                try {
                    attachEntryVideoUseCase.execute(title.getId(), entry.getId(), videoId);
                    return null;
                } finally {
                    attachEnteredBeforeLockLatch.countDown();
                }
            });

            Future<Void> futureArchive = executor.submit(() -> {
                Thread.currentThread().setName("tx-archive");
                try {
                    assertThat(attachEnteredBeforeLockLatch.await(10, TimeUnit.SECONDS))
                            .as("Attach transaction must start before archive runs")
                            .isTrue();
                    archiveTitleUseCase.execute(title.getId());
                    return null;
                } finally {
                    archiveCommittedLatch.countDown();
                }
            });

            awaitOrFailWithCause(futureArchive, "Archive must succeed when it commits before attach");
            assertRejectedByArchivedInvariant(futureAttach, EXPECTED_ATTACH_ARCHIVED_MESSAGE);

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(updatedEntry.getVideoMediaAssetId())
                    .as("Entry must remain without a video attachment when attach is rejected by ARCHIVED guard")
                    .isNull();
            assertThat(getMediaAssetVisibility(videoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 3b (Deterministic): Attach Video wins over concurrent Archive Title -> entry references attached video and video ends PRIVATE")
    void scenario3b_concurrentArchiveTitleAndAttachVideo_attachWinsThenArchiveDemotesVideo() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID videoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), null, "PUBLISHED");
        seedLocalVideoProvenance(videoId, entry.getId());

        CountDownLatch attachHoldingLocksLatch = new CountDownLatch(1);
        CountDownLatch archiveReadyToRunLatch = new CountDownLatch(1);
        AtomicBoolean attachReconciledVideo = new AtomicBoolean(false);
        AtomicBoolean archiveDemotedVideoPrivate = new AtomicBoolean(false);

        beforeChangeVisibilityHook.set(request -> {
            String threadName = Thread.currentThread().getName();
            if ("tx-attach".equals(threadName)
                    && videoId.equals(request.assetId())
                    && request.newVisibility() == MediaVisibilityDTO.PRIVATE) {
                attachReconciledVideo.set(true);
                attachHoldingLocksLatch.countDown();
                try {
                    assertThat(archiveReadyToRunLatch.await(10, TimeUnit.SECONDS))
                            .as("Archive thread must be released while attach holds title/entry locks")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            } else if ("tx-archive".equals(threadName)
                    && videoId.equals(request.assetId())
                    && request.newVisibility() == MediaVisibilityDTO.PRIVATE) {
                archiveDemotedVideoPrivate.set(true);
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Void> futureAttach = executor.submit(() -> {
                Thread.currentThread().setName("tx-attach");
                try {
                    attachEntryVideoUseCase.execute(title.getId(), entry.getId(), videoId);
                    return null;
                } finally {
                    attachHoldingLocksLatch.countDown();
                }
            });

            Future<Void> futureArchive = executor.submit(() -> {
                Thread.currentThread().setName("tx-archive");
                try {
                    assertThat(attachHoldingLocksLatch.await(10, TimeUnit.SECONDS))
                            .as("Attach transaction must hold locks and reach visibility reconciliation before archive enters")
                            .isTrue();
                    archiveReadyToRunLatch.countDown();
                    archiveTitleUseCase.execute(title.getId());
                    return null;
                } finally {
                    archiveReadyToRunLatch.countDown();
                }
            });

            awaitOrFailWithCause(futureAttach, "Attach must succeed when it acquires locks before archive");
            awaitOrFailWithCause(futureArchive, "Archive must succeed after attach commits");

            assertThat(attachReconciledVideo.get())
                    .as("Attach must reconcile video visibility before archive runs")
                    .isTrue();
            assertThat(archiveDemotedVideoPrivate.get())
                    .as("Archive must ensure the newly attached video remains PRIVATE")
                    .isTrue();

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();
            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(updatedEntry.getVideoMediaAssetId())
                    .as("Entry must reference the attached video when attachment won before archive")
                    .isEqualTo(videoId);
            assertThat(getMediaAssetVisibility(videoId)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 4: Shared-reference visibility preservation across published titles in the same franchise")
    void scenario4_sharedReferencePreservationAcrossTitles() {
        ScreenFranchise franchise = franchiseRepository.save(new ScreenFranchise(UUID.randomUUID(), "shared-franchise", "Shared Franchise"));
        trackedFranchiseIds.add(franchise.getId());

        ScreenTitle title1 = seedTitle("PUBLISHED");
        ScreenTitle title2 = seedTitle("PUBLISHED");

        ScreenFranchiseMembership mem1 = franchiseMembershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), title1.getId(), 0));
        trackedMembershipIds.add(mem1.getId());
        ScreenFranchiseMembership mem2 = franchiseMembershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise.getId(), title2.getId(), 1));
        trackedMembershipIds.add(mem2.getId());

        UUID sharedVideoId = seedMediaAsset("PRIVATE");

        ScreenEntry entry1 = seedEntry(title1.getId(), sharedVideoId, "PUBLISHED");
        ScreenEntry entry2 = seedEntry(title2.getId(), sharedVideoId, "PUBLISHED");

        seedLocalVideoProvenance(sharedVideoId, entry1.getId());

        // Archiving Title 1 preserves sharedVideo safely while Title 2's Entry 2 is still PUBLISHED
        archiveTitleUseCase.execute(title1.getId());

        ScreenTitle updatedTitle1 = titleRepository.findById(title1.getId()).orElseThrow();
        assertThat(updatedTitle1.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
        assertThat(getMediaAssetVisibility(sharedVideoId)).isEqualTo("PRIVATE");

        // Archiving Title 2 leaves sharedVideo PRIVATE
        archiveTitleUseCase.execute(title2.getId());

        ScreenTitle updatedTitle2 = titleRepository.findById(title2.getId()).orElseThrow();
        assertThat(updatedTitle2.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
        assertThat(getMediaAssetVisibility(sharedVideoId)).isEqualTo("PRIVATE");
    }

    @Test
    @DisplayName("Scenario 5: Unauthorized provenance rejection even when original Entry A is PUBLISHED under unrelated Title and Franchise")
    void scenario5_unauthorizedProvenanceRejectionAndRollback() {
        ScreenFranchise franchise1 = franchiseRepository.save(new ScreenFranchise(UUID.randomUUID(), "franchise-1", "Franchise 1"));
        trackedFranchiseIds.add(franchise1.getId());
        ScreenFranchise franchise2 = franchiseRepository.save(new ScreenFranchise(UUID.randomUUID(), "franchise-2", "Franchise 2"));
        trackedFranchiseIds.add(franchise2.getId());

        ScreenTitle title1 = seedTitle("PUBLISHED");
        ScreenTitle title2 = seedTitle("PUBLISHED");

        ScreenFranchiseMembership mem1 = franchiseMembershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise1.getId(), title1.getId(), 0));
        trackedMembershipIds.add(mem1.getId());
        ScreenFranchiseMembership mem2 = franchiseMembershipRepository.save(new ScreenFranchiseMembership(UUID.randomUUID(), franchise2.getId(), title2.getId(), 0));
        trackedMembershipIds.add(mem2.getId());

        UUID videoId = seedMediaAsset("PRIVATE");
        // Original Entry 1 is PUBLISHED and references videoId under Title 1 / Franchise 1
        ScreenEntry entry1 = seedEntry(title1.getId(), videoId, "PUBLISHED");
        ScreenEntry entry2 = seedEntry(title2.getId(), null, "DRAFT");

        // Video was registered for Entry 1 under Franchise 1
        seedLocalVideoProvenance(videoId, entry1.getId());

        // Attempting to attach to unrelated Entry 2 under Title 2 / Franchise 2 must fail provenance even though Entry 1 is PUBLISHED
        assertThatThrownBy(() -> attachEntryVideoUseCase.execute(title2.getId(), entry2.getId(), videoId))
                .isInstanceOf(ScreenVideoProvenanceException.class);

        // Verify transaction rolled back completely: Entry 2 has no video attached, Video remains PRIVATE
        ScreenEntry reloadedEntry2 = entryRepository.findById(entry2.getId()).orElseThrow();
        assertThat(reloadedEntry2.getVideoMediaAssetId()).isNull();
        assertThat(getMediaAssetVisibility(videoId)).isEqualTo("PRIVATE");
    }

    @Test
    @DisplayName("Scenario 6: Transaction rollback after visibility downstream failure")
    void scenario6_transactionRollbackAfterVisibilityFailure() {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID videoId = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), videoId, "DRAFT");
        seedLocalVideoProvenance(videoId, entry.getId());

        simulateVisibilityFailure.set(true);

        assertThatThrownBy(() -> publishEntryUseCase.execute(title.getId(), entry.getId()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Simulated downstream media storage visibility change failure");

        // Verify entry remains DRAFT and publishedAt is null in database
        ScreenEntry reloadedEntry = entryRepository.findById(entry.getId()).orElseThrow();
        assertThat(reloadedEntry.getStatus()).isEqualTo(ScreenPublicationStatus.DRAFT);
        assertThat(reloadedEntry.getPublishedAt()).isNull();
    }

    @Test
    @DisplayName("Scenario 7: hasOtherPublishedReference breaks through MySQL REPEATABLE READ snapshot via LOCK IN SHARE MODE")
    void scenario7_hasOtherPublishedReferenceBreaksThroughSnapshot() throws Exception {
        ScreenTitle title1 = seedTitle("PUBLISHED");
        ScreenTitle title2 = seedTitle("PUBLISHED");
        UUID sharedVideoId = seedMediaAsset("PUBLIC");

        ScreenEntry entry1 = seedEntry(title1.getId(), sharedVideoId, "DRAFT");
        ScreenEntry entry2 = seedEntry(title2.getId(), sharedVideoId, "DRAFT");

        TransactionTemplate tx1 = new TransactionTemplate(transactionManager);
        tx1.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        CountDownLatch tx1SnapshotEstablished = new CountDownLatch(1);
        CountDownLatch tx2Committed = new CountDownLatch(1);
        AtomicBoolean tx1ObservedConcurrentCommit = new AtomicBoolean(false);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> futureTx1 = executor.submit(() -> {
                tx1.execute(status -> {
                    // 1. Establish MVCC snapshot read-view in Tx1
                    jdbcTemplate.queryForObject("SELECT COUNT(*) FROM screen_titles", Long.class);
                    tx1SnapshotEstablished.countDown();

                    try {
                        tx2Committed.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }

                    // 2. Call hasOtherPublishedReference which uses LOCK IN SHARE MODE
                    // If MVCC snapshot were used, it would see Entry 2 as DRAFT and return false.
                    // But with LOCK IN SHARE MODE current-read, it must see Entry 2 as PUBLISHED and return true!
                    boolean hasOther = entryRepository.hasOtherPublishedReference(sharedVideoId, entry1.getId());
                    tx1ObservedConcurrentCommit.set(hasOther);
                    return null;
                });
            });

            Future<?> futureTx2 = executor.submit(() -> {
                try {
                    tx1SnapshotEstablished.await(5, TimeUnit.SECONDS);

                    TransactionTemplate tx2 = new TransactionTemplate(transactionManager);
                    tx2.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    tx2.execute(status -> {
                        Instant now = Instant.now();
                        Timestamp tsNow = Timestamp.from(now);
                        jdbcTemplate.update(
                                "UPDATE screen_entries SET status = 'PUBLISHED', published_at = ?, updated_at = ? WHERE id = ?",
                                tsNow,
                                tsNow,
                                entry2.getId().toString()
                        );
                        return null;
                    });
                    tx2Committed.countDown();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            futureTx1.get(15, TimeUnit.SECONDS);
            futureTx2.get(15, TimeUnit.SECONDS);

            assertThat(tx1ObservedConcurrentCommit.get())
                    .as("hasOtherPublishedReference must break through MySQL REPEATABLE READ snapshot to see newly committed published reference")
                    .isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 8 (Finding A Regression): Archive Title forces L1 cache staleness via preliminary scan before concurrent Replace Video commits; detects changed binding and demotes B")
    void scenario8_archiveTitleDetectsChangedBindingDespiteHibernateL1Cache() throws Exception {
        ScreenTitle title = seedTitle("PUBLISHED");
        UUID videoA = seedMediaAsset("PRIVATE");
        UUID videoB = seedMediaAsset("PRIVATE");
        ScreenEntry entry = seedEntry(title.getId(), videoA, "PUBLISHED");

        seedLocalVideoProvenance(videoA, entry.getId());
        seedLocalVideoProvenance(videoB, entry.getId());

        CountDownLatch txAPreliminaryScanCachedEntryLatch = new CountDownLatch(1);
        CountDownLatch txBReplacedAndCommittedLatch = new CountDownLatch(1);
        AtomicInteger archiveLockInspections = new AtomicInteger(0);

        // Hook runs on Transaction A's first attempt right AFTER findByTitleId() cached Entry E (videoA)
        // in Transaction A's Hibernate persistence context, and BEFORE acquiring MediaAsset locks.
        beforeMediaLockHook.set(assetId -> {
            if (Thread.currentThread().getName().contains("txA-archive")
                    && archiveLockInspections.incrementAndGet() == 1) {
                txAPreliminaryScanCachedEntryLatch.countDown();
                try {
                    assertThat(txBReplacedAndCommittedLatch.await(10, TimeUnit.SECONDS))
                            .as("Transaction B must complete video replacement and commit while Transaction A holds Entry E in L1 cache")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> futureTxA = executor.submit(() -> {
                Thread.currentThread().setName("txA-archive");
                archiveTitleUseCase.execute(title.getId());
            });

            Future<?> futureTxB = executor.submit(() -> {
                Thread.currentThread().setName("txB-replace");
                try {
                    assertThat(txAPreliminaryScanCachedEntryLatch.await(10, TimeUnit.SECONDS))
                            .as("Transaction A must finish preliminary scan and cache Entry E before Transaction B starts")
                            .isTrue();
                    replaceEntryVideoUseCase.execute(title.getId(), entry.getId(), videoB, videoA);
                    txBReplacedAndCommittedLatch.countDown();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            futureTxB.get(15, TimeUnit.SECONDS);
            futureTxA.get(15, TimeUnit.SECONDS);

            // Prove exact interleaving occurred: Attempt 1 inspected videoA, detected conflict on post-lock read,
            // rolled back Attempt 1, and Attempt 2 inspected videoB.
            assertThat(archiveLockInspections.get())
                    .as("ArchiveScreenTitleUseCase must detect post-lock binding conflict and retry in a second attempt")
                    .isEqualTo(2);

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry = entryRepository.findById(entry.getId()).orElseThrow();

            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
            assertThat(updatedEntry.getVideoMediaAssetId()).isEqualTo(videoB);
            assertThat(getMediaAssetVisibility(videoA)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(videoB)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Scenario 9 (Finding A Regression): Publish Title forces preliminary scan before concurrent Publish Entry & Replace Video commit; detects changed bindings and promotes all published videos")
    void scenario9_publishTitleDetectsNewlyPublishedEntryAndChangedBindingDespiteHibernateL1Cache() throws Exception {
        ScreenTitle title = seedTitle("DRAFT");
        UUID videoA = seedMediaAsset("PRIVATE");
        UUID videoB = seedMediaAsset("PRIVATE");
        UUID videoC = seedMediaAsset("PRIVATE");

        // Entry 1 is already PUBLISHED with videoA (so preliminary scan caches Entry 1 with videoA in L1)
        ScreenEntry entry1 = seedEntry(title.getId(), videoA, "PUBLISHED");
        // Entry 2 is initially DRAFT with videoC
        ScreenEntry entry2 = seedEntry(title.getId(), videoC, "DRAFT");

        seedLocalVideoProvenance(videoA, entry1.getId());
        seedLocalVideoProvenance(videoB, entry1.getId());
        seedLocalVideoProvenance(videoC, entry2.getId());

        CountDownLatch txAPreliminaryScanCachedLatch = new CountDownLatch(1);
        CountDownLatch txBCommittedLatch = new CountDownLatch(1);
        AtomicInteger publishTitleLockAttempts = new AtomicInteger(0);

        beforeMediaLockHook.set(assetId -> {
            if (Thread.currentThread().getName().contains("txA-publish-title")
                    && publishTitleLockAttempts.incrementAndGet() == 1) {
                txAPreliminaryScanCachedLatch.countDown();
                try {
                    assertThat(txBCommittedLatch.await(10, TimeUnit.SECONDS))
                            .as("Transaction B must commit entry replacement and new entry publication while Transaction A is paused after preliminary scan")
                            .isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> futureTxA = executor.submit(() -> {
                Thread.currentThread().setName("txA-publish-title");
                publishTitleUseCase.execute(title.getId());
            });

            Future<?> futureTxB = executor.submit(() -> {
                Thread.currentThread().setName("txB-concurrent-entry-mutations");
                try {
                    assertThat(txAPreliminaryScanCachedLatch.await(10, TimeUnit.SECONDS))
                            .as("Transaction A must finish preliminary scan before Transaction B mutates entries")
                            .isTrue();
                    // 1. Replace cached Entry 1's video from videoA to videoB
                    replaceEntryVideoUseCase.execute(title.getId(), entry1.getId(), videoB, videoA);
                    // 2. Publish Entry 2 (with videoC) while Title is still DRAFT
                    publishEntryUseCase.execute(title.getId(), entry2.getId());
                    txBCommittedLatch.countDown();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            futureTxB.get(15, TimeUnit.SECONDS);
            futureTxA.get(15, TimeUnit.SECONDS);

            // Attempt 1 locked videoA (1 call); Attempt 2 locked both videoB and videoC (2 calls) -> total >= 3
            assertThat(publishTitleLockAttempts.get())
                    .as("PublishScreenTitleUseCase must detect post-lock binding conflict and retry")
                    .isGreaterThanOrEqualTo(2);

            ScreenTitle updatedTitle = titleRepository.findById(title.getId()).orElseThrow();
            ScreenEntry updatedEntry1 = entryRepository.findById(entry1.getId()).orElseThrow();
            ScreenEntry updatedEntry2 = entryRepository.findById(entry2.getId()).orElseThrow();

            assertThat(updatedTitle.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
            assertThat(updatedEntry1.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
            assertThat(updatedEntry1.getVideoMediaAssetId()).isEqualTo(videoB);
            assertThat(updatedEntry2.getStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
            assertThat(updatedEntry2.getVideoMediaAssetId()).isEqualTo(videoC);

            assertThat(getMediaAssetVisibility(videoA)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(videoB)).isEqualTo("PRIVATE");
            assertThat(getMediaAssetVisibility(videoC)).isEqualTo("PRIVATE");
        } finally {
            executor.shutdownNow();
        }
    }

    @TestConfiguration
    static class TestWiringConfig {

        @Bean
        public ClockPort clockPort() {
            return Instant::now;
        }

        @Bean
        @Primary
        public MediaContract testMediaContract(JdbcTemplate jdbcTemplate) {
            return new TestMediaContract(jdbcTemplate);
        }

        @Bean
        @Primary
        public ScreenHybridPackagingPort testHybridPackagingPort() {
            return new ScreenHybridPackagingPort() {
                @Override
                public HybridPackagingRequestOutcomeView requestHybridPackaging(
                        UUID videoMediaAssetId,
                        List<AudioTrackPackagingExpectation> expectedAudioTracks
                ) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public HybridPackagingStatusView getHybridPackagingStatus(
                        UUID videoMediaAssetId,
                        List<AudioTrackPackagingExpectation> expectedAudioTracks
                ) {
                    List<AudioTrackPackagingStatusView> audioStatuses = expectedAudioTracks == null
                            ? List.of()
                            : expectedAudioTracks.stream()
                                    .map(e -> new AudioTrackPackagingStatusView(
                                            e.audioMediaAssetId(),
                                            e.accessMode().name(),
                                            e.accessMode().name() + "_HLS",
                                            1,
                                            true,
                                            true,
                                            UUID.randomUUID()
                                    ))
                                    .toList();
                    return new HybridPackagingStatusView(
                            videoMediaAssetId,
                            1,
                            true,
                            UUID.randomUUID(),
                            null,
                            "SUCCEEDED",
                            1,
                            3,
                            null,
                            Instant.now(),
                            audioStatuses,
                            true
                    );
                }
            };
        }

        @Bean
        @Primary
        public MediaHlsLocalFirstContract testLocalFirstContract(JdbcTemplate jdbcTemplate) {
            return new MediaHlsLocalFirstContract() {
                @Override public boolean isLocalFirstEnabled() { return true; }
                @Override public List<LocalSourceFileCandidateDTO> listLocalSources(LocalSourceMediaFilter filter) { return List.of(); }
                @Override public LocalVideoSourceProbeDTO probeLocalVideoSource(String relativePath) { throw new UnsupportedOperationException(); }
                @Override public LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath) { throw new UnsupportedOperationException(); }
                @Override public RegisteredLocalSourceDTO registerLocalVideoSource(String relativePath, String clientTag) { throw new UnsupportedOperationException(); }
                @Override public RegisteredLocalSourceDTO registerLocalAudioSource(String relativePath, MediaVisibilityDTO visibility, String clientTag) { throw new UnsupportedOperationException(); }
                @Override
                public Optional<LocalFirstAssetInfoDTO> inspectLocalFirstAsset(UUID mediaAssetId) {
                    List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                            SELECT a.id, a.media_type, a.status, a.visibility, a.current_version_number, a.client_tag,
                                   v.storage_provider_id, v.storage_key, v.original_filename, v.size_bytes, v.mime_type, v.content_hash
                            FROM media_assets a
                            JOIN media_asset_versions v
                              ON v.asset_id = a.id AND v.version_number = a.current_version_number
                            WHERE a.id = ? AND v.storage_provider_id = 'local-source'
                            """, mediaAssetId.toString());
                    if (rows.isEmpty()) {
                        return Optional.empty();
                    }
                    Map<String, Object> r = rows.get(0);
                    return Optional.of(new LocalFirstAssetInfoDTO(
                            mediaAssetId,
                            MediaTypeDTO.valueOf((String) r.get("media_type")),
                            MediaAssetStatusDTO.valueOf((String) r.get("status")),
                            MediaVisibilityDTO.valueOf((String) r.get("visibility")),
                            ((Number) r.get("current_version_number")).intValue(),
                            (String) r.get("client_tag"),
                            (String) r.get("original_filename"),
                            (String) r.get("storage_key"),
                            ((Number) r.get("size_bytes")).longValue(),
                            (String) r.get("mime_type"),
                            (String) r.get("content_hash")
                    ));
                }
            };
        }
    }

    static class TestMediaContract implements MediaContract {
        private final JdbcTemplate jdbcTemplate;

        TestMediaContract(JdbcTemplate jdbcTemplate) {
            this.jdbcTemplate = jdbcTemplate;
        }

        @Override
        public MediaAssetDetailDTO lockAndValidateActiveAsset(UUID id, MediaTypeDTO expectedType) {
            Consumer<UUID> hook = beforeMediaLockHook.get();
            if (hook != null) {
                hook.accept(id);
            }
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT id, media_type, status, visibility, current_version_number, created_at, updated_at FROM media_assets WHERE id = ? FOR UPDATE",
                    id.toString()
            );
            String statusStr = (String) row.get("status");
            if ("DELETED".equals(statusStr)) {
                throw new MediaAssetNotFoundException(id);
            }
            List<Map<String, Object>> versionRows = jdbcTemplate.queryForList(
                    "SELECT id, mime_type, size_bytes, original_filename, created_at FROM media_asset_versions WHERE asset_id = ? AND version_number = ?",
                    id.toString(),
                    row.get("current_version_number")
            );
            MediaVersionDTO versionDTO = null;
            if (!versionRows.isEmpty()) {
                Map<String, Object> vRow = versionRows.get(0);
                versionDTO = new MediaVersionDTO(
                        UUID.fromString((String) vRow.get("id")),
                        id,
                        ((Number) row.get("current_version_number")).intValue(),
                        "https://media.kiemlai.test/video.mp4",
                        (String) vRow.get("mime_type"),
                        ((Number) vRow.get("size_bytes")).longValue(),
                        (String) vRow.get("original_filename"),
                        toInstant(vRow.get("created_at"))
                );
            }
            return new MediaAssetDetailDTO(
                    id,
                    MediaTypeDTO.valueOf((String) row.get("media_type")),
                    MediaVisibilityDTO.valueOf((String) row.get("visibility")),
                    MediaAssetStatusDTO.valueOf(statusStr),
                    ((Number) row.get("current_version_number")).intValue(),
                    toInstant(row.get("created_at")),
                    toInstant(row.get("updated_at")),
                    versionDTO
            );
        }

        @Override
        public MediaAssetInspectionDTO lockAndInspectAsset(UUID id, MediaTypeDTO expectedType) {
            Consumer<UUID> hook = beforeMediaLockHook.get();
            if (hook != null) {
                hook.accept(id);
            }
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT id, media_type, status, visibility, current_version_number FROM media_assets WHERE id = ? FOR UPDATE",
                    id.toString()
            );
            return new MediaAssetInspectionDTO(
                    id,
                    MediaTypeDTO.valueOf((String) row.get("media_type")),
                    MediaVisibilityDTO.valueOf((String) row.get("visibility")),
                    MediaAssetStatusDTO.valueOf((String) row.get("status")),
                    ((Number) row.get("current_version_number")).intValue()
            );
        }

        @Override
        public void changeVisibility(ChangeMediaVisibilityRequestDTO request) {
            Consumer<ChangeMediaVisibilityRequestDTO> hook = beforeChangeVisibilityHook.get();
            if (hook != null) {
                hook.accept(request);
            }
            if (simulateVisibilityFailure.get()) {
                throw new RuntimeException("Simulated downstream media storage visibility change failure");
            }
            jdbcTemplate.update(
                    "UPDATE media_assets SET visibility = ?, updated_at = NOW(6) WHERE id = ?",
                    request.newVisibility().name(),
                    request.assetId().toString()
            );
        }

        @Override
        public Optional<MediaAssetDetailDTO> getAssetDetail(UUID id) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id, media_type, status, visibility, current_version_number, created_at, updated_at FROM media_assets WHERE id = ?",
                    id.toString()
            );
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> row = rows.get(0);
            List<Map<String, Object>> versionRows = jdbcTemplate.queryForList(
                    "SELECT id, mime_type, size_bytes, original_filename, created_at FROM media_asset_versions WHERE asset_id = ? AND version_number = ?",
                    id.toString(),
                    row.get("current_version_number")
            );
            MediaVersionDTO versionDTO = null;
            if (!versionRows.isEmpty()) {
                Map<String, Object> vRow = versionRows.get(0);
                versionDTO = new MediaVersionDTO(
                        UUID.fromString((String) vRow.get("id")),
                        id,
                        ((Number) row.get("current_version_number")).intValue(),
                        "https://media.kiemlai.test/video.mp4",
                        (String) vRow.get("mime_type"),
                        ((Number) vRow.get("size_bytes")).longValue(),
                        (String) vRow.get("original_filename"),
                        toInstant(vRow.get("created_at"))
                );
            }
            return Optional.of(new MediaAssetDetailDTO(
                    id,
                    MediaTypeDTO.valueOf((String) row.get("media_type")),
                    MediaVisibilityDTO.valueOf((String) row.get("visibility")),
                    MediaAssetStatusDTO.valueOf((String) row.get("status")),
                    ((Number) row.get("current_version_number")).intValue(),
                    toInstant(row.get("created_at")),
                    toInstant(row.get("updated_at")),
                    versionDTO
            ));
        }

        private static Instant toInstant(Object val) {
            if (val == null) {
                return Instant.now();
            }
            if (val instanceof Timestamp ts) {
                return ts.toInstant();
            }
            if (val instanceof java.time.LocalDateTime ldt) {
                return ldt.toInstant(java.time.ZoneOffset.UTC);
            }
            if (val instanceof Instant inst) {
                return inst;
            }
            return Instant.now();
        }

        @Override
        public com.universe.media.contracts.dto.UploadMediaAssetResponseDTO uploadAsset(com.universe.media.contracts.dto.UploadMediaAssetRequestDTO request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public com.universe.media.contracts.dto.UploadMediaAssetVersionResponseDTO uploadVersion(com.universe.media.contracts.dto.UploadMediaAssetVersionRequestDTO request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public com.universe.media.contracts.dto.UploadMediaAssetVersionConditionalResponseDTO uploadVersionIfContentChanged(com.universe.media.contracts.dto.UploadMediaAssetVersionRequestDTO request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<com.universe.media.contracts.dto.MediaAssetCurrentMetadataDTO> getAssetCurrentMetadata(UUID id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO> getCurrentVersionSnapshot(UUID id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public com.universe.media.contracts.dto.MediaAssetVersionContentDTO openVersionContent(com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO reference) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void archive(UUID id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void restore(UUID id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(UUID id) {
            jdbcTemplate.update("UPDATE media_assets SET status = 'DELETED', updated_at = NOW(6) WHERE id = ?", id.toString());
        }

        @Override
        public void assignClientTagIfAbsent(UUID id, String clientTag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<com.universe.media.contracts.dto.MediaAssetCandidateDTO> findActiveAssetsByClientTagKeyset(com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void generateImageVariant(com.universe.media.contracts.dto.GenerateImageVariantRequestDTO request) {
            throw new UnsupportedOperationException();
        }
    }
}
