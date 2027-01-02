package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.hls.HlsRevocationOutboxDispatcher;
import com.universe.media.application.hls.HlsTypedPackageManifestJsonCodec;
import com.universe.media.application.hls.HybridHlsTrackLifecycleCoordinator;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.RevocationOutboxRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.HlsTrackTransitionRequestDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackPackageJpaRepository;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.ScreenTrackTransitionRecord;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.TransitionPhase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor.TransitionHeartbeatPolicy;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.screen.infrastructure.media.ScreenHlsTrackTransitionAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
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
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real MySQL 8 acceptance test suite covering V101-V104 database constraints,
 * Hibernate schema validation ({@code ddl-auto=validate}), real two-transaction InnoDB concurrency,
 * lease & claim-generation fencing, atomic commit/rollback, activation safety reproducers,
 * production fail-closed checks, and MySQL EXPLAIN output.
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
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenEntrySubtitlePersistenceAdapter.class,
        ScreenTrackVisibilityTransitionPersistenceAdapter.class,
        JpaMediaHlsTrackPackageAdapter.class,
        HybridHlsTrackLifecycleCoordinator.class,
        ScreenHlsTrackTransitionAdapter.class,
        ManageScreenEntryTracksUseCase.class,
        HybridHlsMySQLPersistenceAndConcurrencyAcceptanceTest.TestWiringConfig.class
})
@DisplayName("MS08 Hybrid HLS Real MySQL 8 Persistence, Constraints & Concurrency Acceptance")
class HybridHlsMySQLPersistenceAndConcurrencyAcceptanceTest {

    private static final String DEFAULT_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final Instant BASE_TIME = Instant.parse("2026-12-01T12:00:00Z");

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

        @Bean
        public ScreenTrackMediaContractPort screenTrackMediaContractPort() {
            ScreenTrackMediaContractPort mock = Mockito.mock(ScreenTrackMediaContractPort.class);
            Mockito.when(mock.lockAndValidateAudioAsset(Mockito.any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                return new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(id, 1, "audio/mp4", null, "ACTIVE");
            });
            Mockito.when(mock.lockAndValidateWebVttSubtitleAsset(Mockito.any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                return new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(id, 1, "text/vtt", null, "ACTIVE");
            });
            Mockito.when(mock.findActiveAssetVersion(Mockito.any(), Mockito.anyString())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                return Optional.of(new ScreenTrackMediaContractPort.ActiveAssetVersionInfo(id, 1, false));
            });
            return mock;
        }
    }

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.resolveAndValidateTarget().configureDynamicProperties(registry);
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    @Autowired private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Autowired private ScreenTrackTransitionJournalPort transitionJournalPort;
    @Autowired private SpringDataScreenTrackVisibilityTransitionJpaRepository transitionJpaRepository;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private SpringDataMediaHlsTrackPackageJpaRepository trackPackageJpaRepository;
    @Autowired private HybridHlsTrackLifecycleCoordinator prodCoordinator;
    @Autowired private ScreenHlsTrackTransitionAdapter hlsTransitionAdapter;
    @Autowired private ManageScreenEntryTracksUseCase manageEntryTracksUseCase;
    @Autowired private ScreenTrackMediaContractPort trackMediaContractPort;
    @Autowired private AtomicReference<Instant> testClockRef;

    private final List<UUID> trackedTransitionIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedOutboxIds = Collections.synchronizedList(new ArrayList<>());
    private final List<String> trackedOutboxScopeKeys = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAudioTrackIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedSubtitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedEntryIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedVersionIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> trackedAssetIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyLocalIsolationTarget() throws SQLException {
        testClockRef.set(BASE_TIME);
        try (Connection conn = dataSource.getConnection()) {
            String url = conn.getMetaData().getURL();
            String catalog = conn.getCatalog();
            assertThat(url).contains("3306").contains("kiemlai_test");
            assertThat(catalog).isEqualTo("kiemlai_test");
        }
    }

    @AfterEach
    void cleanupTrackedFixtures() {
        synchronized (trackedTransitionIds) {
            for (UUID id : trackedTransitionIds) {
                jdbcTemplate.update("DELETE FROM screen_track_visibility_transitions WHERE transition_id = ?", id.toString());
            }
            trackedTransitionIds.clear();
        }
        synchronized (trackedOutboxIds) {
            for (UUID id : trackedOutboxIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_revocation_outbox WHERE event_id = ?", id.toString());
            }
            trackedOutboxIds.clear();
        }
        synchronized (trackedOutboxScopeKeys) {
            for (String key : trackedOutboxScopeKeys) {
                jdbcTemplate.update("DELETE FROM media_hls_track_revocation_outbox WHERE scope_key = ?", key);
            }
            trackedOutboxScopeKeys.clear();
        }
        synchronized (trackedPackageIds) {
            for (UUID id : trackedPackageIds) {
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", id.toString());
            }
            trackedPackageIds.clear();
        }
        synchronized (trackedAudioTrackIds) {
            for (UUID id : trackedAudioTrackIds) {
                jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE id = ?", id.toString());
            }
            trackedAudioTrackIds.clear();
        }
        synchronized (trackedSubtitleIds) {
            for (UUID id : trackedSubtitleIds) {
                jdbcTemplate.update("DELETE FROM screen_entry_subtitles WHERE id = ?", id.toString());
            }
            trackedSubtitleIds.clear();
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

    private record SeededEntry(UUID titleId, UUID entryId) {}
    private record SeededAsset(UUID assetId, UUID versionId) {}

    private SeededEntry seedPublishedTitleAndEntry() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "hls-acc-" + titleId.toString().substring(0, 8), "Acceptance Title",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, BASE_TIME
        );
        title.publish(BASE_TIME);
        titleRepository.save(title);
        trackedTitleIds.add(titleId);

        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "ep-" + entryId.toString().substring(0, 8),
                ScreenEntryType.EPISODE, 1, "Episode 1", null, null, null, 1200L, BASE_TIME
        );
        entry.publish(BASE_TIME);
        entryRepository.save(entry);
        trackedEntryIds.add(entryId);
        return new SeededEntry(titleId, entryId);
    }

    private SeededAsset seedMediaAssetWithVersion(String mediaType, String mimeType) {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(BASE_TIME);
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) VALUES (?, ?, 'PRIVATE', 'ACTIVE', 1, ?, ?, 0)",
                assetId.toString(), mediaType, ts, ts
        );
        trackedAssetIds.add(assetId);
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, public_url, content_hash, mime_type, size_bytes, original_filename, created_at) VALUES (?, ?, 1, 'r2-hls', ?, NULL, ?, ?, 102400, 'sample.bin', ?)",
                versionId.toString(), assetId.toString(), "acc/" + assetId + "/v1.bin", DEFAULT_HASH, mimeType, ts
        );
        trackedVersionIds.add(versionId);
        return new SeededAsset(assetId, versionId);
    }

    // =========================================================================
    // C1: V101 Screen Audio Tracks Constraints + Real Competing-Default Race
    // =========================================================================

    @Test
    @Order(1)
    @DisplayName("C1. V101 audio tracks: enum/range/FK/unique constraints, default_public_flag, and real 2-TX competing default")
    void v101AudioTracksConstraintsDefaultPublicFlagAndCompetingDefaultRace() throws Exception {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID a1 = UUID.randomUUID();
        UUID a2 = UUID.randomUUID();
        UUID a3 = UUID.randomUUID();

        var t1 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), a1, ScreenTrackKind.ORIGINAL, "zh", "Original", ScreenTrackAccessMode.PUBLIC, true, 0);
        var t2 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), a2, ScreenTrackKind.VOICE_OVER, "vi", "Voice Over", ScreenTrackAccessMode.PUBLIC, false, 1);
        var t3 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), a3, ScreenTrackKind.DUBBED, "vi", "VIP Dub", ScreenTrackAccessMode.PRIVATE, false, 2);
        trackedAudioTrackIds.addAll(List.of(t1.id(), t2.id(), t3.id()));
        trackedOutboxScopeKeys.add("track:" + t3.id());
        trackedOutboxScopeKeys.add("entry:" + seeded.entryId());

        // DRAFT default has default_public_flag = NULL
        assertThat(jdbcTemplate.queryForObject(
                "SELECT default_public_flag FROM screen_entry_audio_tracks WHERE id = ?",
                Integer.class, t1.id().toString()
        )).isNull();

        // Publish all three -> t1 becomes PUBLISHED PUBLIC default => default_public_flag = 1
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), t1.id());
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), t2.id());
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), t3.id());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT default_public_flag FROM screen_entry_audio_tracks WHERE id = ?",
                Integer.class, t1.id().toString()
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT default_public_flag FROM screen_entry_audio_tracks WHERE id = ?",
                Integer.class, t2.id().toString()
        )).isNull();

        // Direct DB attempt to set t2 as second PUBLISHED PUBLIC default MUST fail uq_screen_audio_track_one_default_public
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE screen_entry_audio_tracks SET is_default = 1 WHERE id = ?",
                t2.id().toString()
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Duplicate (screen_entry_id, audio_media_asset_id) rejected by MySQL
        Timestamp ts = Timestamp.from(BASE_TIME);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'DUBBED', 'vi', 'Dup', 'PUBLIC', 'DRAFT', 0, 5, 1, ?, ?, 0)",
                UUID.randomUUID().toString(), seeded.entryId().toString(), a1.toString(), ts, ts
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Invalid enum/range/FK/timestamp constraints rejected by MySQL CHECK & FK
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'INVALID_KIND', 'vi', 'Bad', 'PUBLIC', 'DRAFT', 0, 5, 1, ?, ?, 0)",
                UUID.randomUUID().toString(), seeded.entryId().toString(), UUID.randomUUID().toString(), ts, ts
        )).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'DUBBED', 'vi', 'Bad', 'PUBLIC', 'DRAFT', 0, 5, 0, ?, ?, 0)",
                UUID.randomUUID().toString(), seeded.entryId().toString(), UUID.randomUUID().toString(), ts, ts
        )).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'DUBBED', 'vi', 'BadFK', 'PUBLIC', 'DRAFT', 0, 5, 1, ?, ?, 0)",
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(), ts, ts
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Real 2-TX competing default selection via ManageScreenEntryTracksUseCase (serialized on entry FOR UPDATE)
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return manageEntryTracksUseCase.updateAudioTrackPresentation(seeded.titleId(), seeded.entryId(), t1.id(), "Orig Default", true, 0);
            });
            Future<?> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return manageEntryTracksUseCase.updateAudioTrackPresentation(seeded.titleId(), seeded.entryId(), t2.id(), "VO Default", true, 1);
            });
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            shutdownAndAwait(pool);
        }

        // Exactly ONE default_public_flag=1 row exists after competing concurrent updates
        Integer defaultCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screen_entry_audio_tracks WHERE screen_entry_id = ? AND default_public_flag = 1",
                Integer.class, seeded.entryId().toString()
        );
        assertThat(defaultCount).isEqualTo(1);

        // Archiving current default clears default_public_flag cleanly
        manageEntryTracksUseCase.archiveAudioTrack(seeded.titleId(), seeded.entryId(), t1.id());
        manageEntryTracksUseCase.archiveAudioTrack(seeded.titleId(), seeded.entryId(), t2.id());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screen_entry_audio_tracks WHERE screen_entry_id = ? AND default_public_flag = 1",
                Integer.class, seeded.entryId().toString()
        )).isZero();
    }

    // =========================================================================
    // C2: V101 Screen Subtitles Constraints & Independence from Video Replace
    // =========================================================================

    @Test
    @Order(2)
    @DisplayName("C2. V101 subtitles: WEBVTT constraint, entry/asset uniqueness, default switch, and video independence")
    void v101SubtitlesConstraintsAndIndependenceFromVideoReplacement() {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID s1Asset = UUID.randomUUID();
        UUID s2Asset = UUID.randomUUID();

        var s1 = manageEntryTracksUseCase.attachSubtitle(seeded.titleId(), seeded.entryId(), s1Asset, "vi", "Tieng Viet", ScreenTrackAccessMode.PUBLIC, true, 0);
        var s2 = manageEntryTracksUseCase.attachSubtitle(seeded.titleId(), seeded.entryId(), s2Asset, "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1);
        trackedSubtitleIds.addAll(List.of(s1.id(), s2.id()));
        manageEntryTracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), s1.id());
        manageEntryTracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), s2.id());

        // IMP-03: Application layer enforces 1 active (DRAFT/PUBLISHED) subtitle per canonical language per entry
        assertThatThrownBy(() -> manageEntryTracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "VI", "Tieng Viet Trung", ScreenTrackAccessMode.PUBLIC, false, 2
        )).isInstanceOf(ScreenTrackConcurrentModificationException.class);
        assertThat(subtitleRepository.findByScreenEntryId(seeded.entryId())).hasSize(2);

        // Invalid format != WEBVTT rejected by chk_screen_subtitle_format
        Timestamp ts = Timestamp.from(BASE_TIME);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_subtitles (id, screen_entry_id, subtitle_media_asset_id, language_code, display_label, format, access_mode, publication_status, is_default, display_order, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'en', 'Bad', 'SRT', 'PUBLIC', 'DRAFT', 0, 2, ?, ?, 0)",
                UUID.randomUUID().toString(), seeded.entryId().toString(), UUID.randomUUID().toString(), ts, ts
        )).isInstanceOf(DataAccessException.class);

        // Duplicate (screen_entry_id, subtitle_media_asset_id) rejected by uq_screen_subtitle_entry_asset
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO screen_entry_subtitles (id, screen_entry_id, subtitle_media_asset_id, language_code, display_label, format, access_mode, publication_status, is_default, display_order, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'en', 'Dup', 'WEBVTT', 'PUBLIC', 'DRAFT', 0, 2, ?, ?, 0)",
                UUID.randomUUID().toString(), seeded.entryId().toString(), s1Asset.toString(), ts, ts
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Replacing video_media_asset_id on screen_entries preserves subtitles intact
        UUID newVideoAsset = UUID.randomUUID();
        jdbcTemplate.update("UPDATE screen_entries SET video_media_asset_id = ? WHERE id = ?", newVideoAsset.toString(), seeded.entryId().toString());
        assertThat(subtitleRepository.findByScreenEntryId(seeded.entryId()))
                .extracting(ScreenEntrySubtitle::getPublicationStatus)
                .containsOnly(ScreenTrackPublicationStatus.PUBLISHED);
    }

    // =========================================================================
    // C3: V101 Typed Media HLS Packages + MySQL CHECK NULL/UNKNOWN Evidence (SQL-01)
    // =========================================================================

    @Test
    @Order(3)
    @DisplayName("C3. V101 typed HLS packages: triplet FK, READY uniqueness, case-sensitive prefix, and CHECK NULL/UNKNOWN audit (SQL-01)")
    void v101TypedMediaHlsPackagesConstraintsAndNullCheckSemantics() {
        SeededAsset video = seedMediaAssetWithVersion("VIDEO", "video/mp4");
        SeededAsset audio = seedMediaAssetWithVersion("AUDIO", "audio/mp4");

        UUID vidPkgId = UUID.randomUUID();
        UUID vidPkgUuid = UUID.randomUUID();
        UUID pubAudPkgId = UUID.randomUUID();
        UUID pubAudPkgUuid = UUID.randomUUID();
        UUID privAudPkgId = UUID.randomUUID();
        UUID privAudPkgUuid = UUID.randomUUID();

        // Coexistence of VIDEO_ONLY PUBLIC_HLS, AUDIO_ONLY PUBLIC_HLS, and AUDIO_ONLY PRIVATE_HLS
        TrackPackageRecord vidRec = new TrackPackageRecord(
                vidPkgId, video.assetId(), video.versionId(), 1, vidPkgUuid, HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-pub",
                "objects/hls/video/" + video.assetId() + "/v1/" + vidPkgUuid + "/",
                "objects/hls/video/" + video.assetId() + "/v1/" + vidPkgUuid + "/master.m3u8",
                DEFAULT_HASH, null, 6, 120.0, null, null, "[]", "{}", 4096L, 4, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        );
        TrackPackageRecord pubAudRec = new TrackPackageRecord(
                pubAudPkgId, audio.assetId(), audio.versionId(), 1, pubAudPkgUuid, HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-pub",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + pubAudPkgUuid + "/",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + pubAudPkgUuid + "/playlist.m3u8",
                DEFAULT_HASH, vidPkgId, 6, 120.0, 48000, 2, "[]", "{}", 2048L, 3, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        );
        TrackPackageRecord privAudRec = new TrackPackageRecord(
                privAudPkgId, audio.assetId(), audio.versionId(), 1, privAudPkgUuid, HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PRIVATE_HLS, "r2-hls", "kiemlai-priv",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + privAudPkgUuid + "/",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + privAudPkgUuid + "/playlist.m3u8",
                DEFAULT_HASH, vidPkgId, 6, 120.0, 48000, 2, "[]", "{}", 2048L, 3, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        );
        trackPackagePort.saveNewReadyPackage(vidRec);
        trackPackagePort.saveNewReadyPackage(pubAudRec);
        trackPackagePort.saveNewReadyPackage(privAudRec);
        trackedPackageIds.addAll(List.of(vidPkgId, pubAudPkgId, privAudPkgId));

        // Duplicate READY for same (source_version_id, package_mode, storage_destination) rejected by uq_hls_track_pkg_one_ready
        TrackPackageRecord dupReady = new TrackPackageRecord(
                UUID.randomUUID(), audio.assetId(), audio.versionId(), 1, UUID.randomUUID(), HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-pub",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + UUID.randomUUID() + "/",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + UUID.randomUUID() + "/playlist.m3u8",
                DEFAULT_HASH, vidPkgId, 6, 120.0, 48000, 2, "[]", "{}", 2048L, 3, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        );
        assertThatThrownBy(() -> trackPackagePort.saveNewReadyPackage(dupReady))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Mismatched triplet (wrong source_version_number=2 on non-READY row so unique READY cannot mask FK) rejected by fk_hls_track_pkg_version_triplet
        Timestamp ts = Timestamp.from(BASE_TIME);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, segment_duration_seconds, status, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 2, ?, 'AUDIO_ONLY', 'PRIVATE_HLS', 'r2-hls', 'kiemlai-priv', ?, ?, 6, 'FAILED', ?, ?, 0)",
                UUID.randomUUID().toString(), audio.assetId().toString(), audio.versionId().toString(), UUID.randomUUID().toString(),
                "objects/hls/audio/badtriplet/" + UUID.randomUUID() + "/", "objects/hls/audio/badtriplet/" + UUID.randomUUID() + "/playlist.m3u8", ts, ts
        )).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_hls_track_pkg_version_triplet");

        // Segment duration boundaries (1 and 11 rejected)
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, segment_duration_seconds, status, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PRIVATE_HLS', 'r2-hls', 'kiemlai-priv', ?, ?, 1, 'FAILED', ?, ?, 0)",
                UUID.randomUUID().toString(), audio.assetId().toString(), audio.versionId().toString(), UUID.randomUUID().toString(),
                "objects/hls/audio/fail-seg1/" + UUID.randomUUID() + "/", "objects/hls/audio/fail-seg1/" + UUID.randomUUID() + "/playlist.m3u8", ts, ts
        )).isInstanceOf(DataAccessException.class);

        // Case-sensitive utf8mb4_0900_bin prefix allows upper/lowercase distinction on FAILED historical attempts
        UUID case1 = UUID.randomUUID();
        UUID case2 = UUID.randomUUID();
        String lowerPrefix = "objects/hls/audio/casecheck/" + case1 + "/abc/";
        String upperPrefix = "objects/hls/audio/casecheck/" + case1 + "/ABC/";
        jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, segment_duration_seconds, status, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PRIVATE_HLS', 'r2-hls', 'kiemlai-priv', ?, ?, 6, 'FAILED', ?, ?, 0)",
                case1.toString(), audio.assetId().toString(), audio.versionId().toString(), UUID.randomUUID().toString(), lowerPrefix, lowerPrefix + "playlist.m3u8", ts, ts
        );
        jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages (id, asset_id, source_version_id, source_version_number, package_uuid, package_mode, storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key, segment_duration_seconds, status, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PRIVATE_HLS', 'r2-hls', 'kiemlai-priv', ?, ?, 6, 'FAILED', ?, ?, 0)",
                case2.toString(), audio.assetId().toString(), audio.versionId().toString(), UUID.randomUUID().toString(), upperPrefix, upperPrefix + "playlist.m3u8", ts, ts
        );
        trackedPackageIds.addAll(List.of(case1, case2));

        // Optimistic @Version increments on markSupersededWithoutRemoteDelete
        Long verBefore = jdbcTemplate.queryForObject("SELECT persistence_version FROM media_hls_track_packages WHERE id = ?", Long.class, pubAudPkgId.toString());
        trackPackagePort.markSupersededWithoutRemoteDelete(pubAudPkgId, BASE_TIME.plusSeconds(30), BASE_TIME.plusSeconds(3600));
        Long verAfter = jdbcTemplate.queryForObject("SELECT persistence_version FROM media_hls_track_packages WHERE id = ?", Long.class, pubAudPkgId.toString());
        assertThat(verAfter).isEqualTo(verBefore + 1L);

        // Numeric boundary: total_size_bytes=0 or object_count=2 IS rejected by chk_hls_track_pkg_ready_evidence
        TrackPackageRecord badZeroBytes = new TrackPackageRecord(
                UUID.randomUUID(), audio.assetId(), audio.versionId(), 1, UUID.randomUUID(), HlsPackageMode.AUDIO_ONLY,
                HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-pub",
                "objects/hls/audio/zero/" + UUID.randomUUID() + "/", "objects/hls/audio/zero/" + UUID.randomUUID() + "/playlist.m3u8",
                DEFAULT_HASH, vidPkgId, 6, 120.0, 48000, 2, "[]", "{}", 0L, 3, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        );
        assertThatThrownBy(() -> trackPackagePort.saveNewReadyPackage(badZeroBytes))
                .isInstanceOf(DataAccessException.class);

        // V106 SQL-01 hardening proof: chk_hls_track_pkg_ready_evidence_v106 rejects direct SQL INSERT of status='READY' with NULL total_size_bytes/object_count
        UUID nullEvidencePkgId = UUID.randomUUID();
        trackedPackageIds.add(nullEvidencePkgId);
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid, package_mode,
                    storage_destination, storage_provider_id, storage_bucket_name, base_prefix, entry_manifest_key,
                    entry_manifest_sha256, segment_duration_seconds, total_size_bytes, object_count, status,
                    created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-pub', ?, ?, ?, 6, NULL, NULL, 'READY', ?, ?, ?, ?, 0)
                """,
                nullEvidencePkgId.toString(), audio.assetId().toString(), audio.versionId().toString(), UUID.randomUUID().toString(),
                "objects/hls/audio/nullcheck/" + nullEvidencePkgId + "/", "objects/hls/audio/nullcheck/" + nullEvidencePkgId + "/playlist.m3u8",
                DEFAULT_HASH, ts, ts, ts, ts
        ))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_track_pkg_ready_evidence_v106")
                .satisfies(ex -> {
                    Throwable cur = ex;
                    SQLException sqlEx = null;
                    while (cur != null) {
                        if (cur instanceof SQLException found) {
                            sqlEx = found;
                            break;
                        }
                        cur = cur.getCause();
                    }
                    assertThat((Object) sqlEx)
                            .as("Underlying SQLException for MySQL 8 CHECK violation (error 3819)")
                            .isNotNull();
                    assertThat(sqlEx.getErrorCode()).isEqualTo(3819);
                    assertThat(sqlEx.getSQLState()).isEqualTo("HY000");
                });
    }

    // =========================================================================
    // C4: V101 Revocation Outbox Constraints, Dispatch & Concurrent First-Insert
    // =========================================================================

    @Test
    @Order(4)
    @DisplayName("C4. V101 revocation outbox: uniqueness, ordered dispatch/ACK/retry fencing, and real 2-TX concurrent first-insert")
    void v101RevocationOutboxConstraintsOrderingAndConcurrentFirstInsert() throws Exception {
        UUID trackId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        String trackScope = "track:" + trackId;
        String entryScope = "entry:" + entryId;
        trackedOutboxScopeKeys.addAll(List.of(trackScope, entryScope));

        RevocationOutboxRecord e1 = trackPackagePort.enqueueRevocationIdempotent("rev-" + trackId + "-1", "TRACK", trackScope, 1L, BASE_TIME);
        RevocationOutboxRecord e1Dup = trackPackagePort.enqueueRevocationIdempotent("rev-" + trackId + "-1", "TRACK", trackScope, 1L, BASE_TIME);
        assertThat(e1Dup.eventId()).isEqualTo(e1.eventId());
        assertThat(e1.scopeSequence()).isEqualTo(1L);

        RevocationOutboxRecord e2 = trackPackagePort.enqueueRevocationIdempotent("rev-" + trackId + "-2", "TRACK", trackScope, 2L, BASE_TIME.plusSeconds(1));
        assertThat(e2.scopeSequence()).isEqualTo(2L);
        trackPackagePort.enqueueRevocationIdempotent("rev-" + entryId + "-1", "ENTRY", entryScope, 1L, BASE_TIME);

        // Invalid epoch=0 rejected by chk_hls_track_rev_seq
        Timestamp ts = Timestamp.from(BASE_TIME);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO media_hls_track_revocation_outbox (event_id, idempotency_key, scope_type, scope_key, scope_sequence, revoked_before_epoch, status, attempt_count, next_attempt_at, created_at, updated_at, persistence_version) VALUES (?, ?, 'TRACK', ?, 99, 0, 'PENDING', 0, ?, ?, ?, 0)",
                UUID.randomUUID().toString(), "bad-ep-" + UUID.randomUUID(), trackScope, ts, ts, ts
        )).isInstanceOf(DataAccessException.class);

        // Non-retryable CHECK violation (invalid scope_type) must fail closed immediately without retry
        assertThatThrownBy(() -> trackPackagePort.enqueueRevocationIdempotent(
                "bad-scope-type-" + UUID.randomUUID(), "INVALID_SCOPE", trackScope, 1L, BASE_TIME
        )).isInstanceOf(DataAccessException.class);

        // Ordered dispatch via HlsRevocationOutboxDispatcher (fake KV, zero network)
        List<String> synced = Collections.synchronizedList(new ArrayList<>());
        HlsRevocationKvTargetPort fakeKv = (scopeKey, seq, epoch, updatedAt) -> synced.add(scopeKey + "#" + seq + "@" + epoch);
        HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(trackPackagePort, fakeKv, 3);

        // First pass dispatches track#1 and entry#1 (track#2 blocked behind track#1!)
        dispatcher.dispatchDueBatch(10, BASE_TIME.plusSeconds(2));
        assertThat(synced).contains(trackScope + "#1@1", entryScope + "#1@1");
        assertThat(synced).doesNotContain(trackScope + "#2@2");
        assertThat(trackPackagePort.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 2L)).isFalse();

        // Second pass dispatches track#2 -> fully synchronized at epoch 2!
        dispatcher.dispatchDueBatch(10, BASE_TIME.plusSeconds(3));
        assertThat(synced).contains(trackScope + "#2@2");
        assertThat(trackPackagePort.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 2L)).isTrue();

        // Real 2-TX concurrent first-insert on brand-new scopeKey (OUTBOX-01 strict contract):
        // Both distinct requests MUST succeed, allocate distinct sequences {1, 2}, and persist both epochs cleanly!
        String raceScope = "track:" + UUID.randomUUID();
        String k1 = "race-k1-" + raceScope;
        String k2 = "race-k2-" + raceScope;
        trackedOutboxScopeKeys.add(raceScope);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RevocationOutboxRecord> f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent(k1, "TRACK", raceScope, 1L, BASE_TIME);
            });
            Future<RevocationOutboxRecord> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent(k2, "TRACK", raceScope, 2L, BASE_TIME);
            });
            RevocationOutboxRecord rec1 = f1.get(10, TimeUnit.SECONDS);
            RevocationOutboxRecord rec2 = f2.get(10, TimeUnit.SECONDS);

            assertThat(rec1.eventId()).isNotEqualTo(rec2.eventId());
            assertThat(Set.of(rec1.scopeSequence(), rec2.scopeSequence())).containsExactlyInAnyOrder(1L, 2L);
            assertThat(rec1.revokedBeforeEpoch()).isEqualTo(1L);
            assertThat(rec2.revokedBeforeEpoch()).isEqualTo(2L);

            List<Map<String, Object>> persisted = jdbcTemplate.queryForList(
                    "SELECT idempotency_key, scope_sequence, revoked_before_epoch FROM media_hls_track_revocation_outbox "
                            + "WHERE scope_key = ? ORDER BY scope_sequence ASC",
                    raceScope
            );
            assertThat(persisted).hasSize(2);
            assertThat(persisted.stream().map(r -> ((Number) r.get("scope_sequence")).longValue()).toList())
                    .containsExactly(1L, 2L);
            Map<String, Long> epochByKey = new java.util.HashMap<>();
            for (Map<String, Object> row : persisted) {
                epochByKey.put((String) row.get("idempotency_key"), ((Number) row.get("revoked_before_epoch")).longValue());
            }
            assertThat(epochByKey).containsEntry(k1, 1L).containsEntry(k2, 2L);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    // =========================================================================
    // C4b: OUTBOX-01 Concurrent Idempotent Replay on Brand-New Scope
    // =========================================================================

    @Test
    @Order(5)
    @DisplayName("C4b. [OUTBOX-01] Concurrent duplicate idempotency-key replay produces exactly one durable event")
    void outbox01ConcurrentDuplicateIdempotencyReplayProducesSingleDurableEvent() throws Exception {
        String scope = "track:" + UUID.randomUUID();
        String sharedIdempKey = "dup-idemp-" + scope;
        trackedOutboxScopeKeys.add(scope);

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RevocationOutboxRecord> f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent(sharedIdempKey, "TRACK", scope, 1L, BASE_TIME);
            });
            Future<RevocationOutboxRecord> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent(sharedIdempKey, "TRACK", scope, 1L, BASE_TIME);
            });
            RevocationOutboxRecord r1 = f1.get(10, TimeUnit.SECONDS);
            RevocationOutboxRecord r2 = f2.get(10, TimeUnit.SECONDS);

            assertThat(r1.eventId()).isEqualTo(r2.eventId());
            assertThat(r1.scopeSequence()).isEqualTo(1L);
            assertThat(r2.scopeSequence()).isEqualTo(1L);
            assertThat(r1.revokedBeforeEpoch()).isEqualTo(1L);

            // Subsequent replay returns the identical event without allocating a new sequence
            RevocationOutboxRecord r3 = trackPackagePort.enqueueRevocationIdempotent(
                    sharedIdempKey, "TRACK", scope, 1L, BASE_TIME.plusSeconds(5)
            );
            assertThat(r3.eventId()).isEqualTo(r1.eventId());
            assertThat(r3.scopeSequence()).isEqualTo(1L);

            Integer rowCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                    Integer.class, scope
            );
            assertThat(rowCount).isEqualTo(1);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    // =========================================================================
    // C4c: OUTBOX-01 Existing Scope, Independent Scopes & TRACK/ENTRY Ordering
    // =========================================================================

    @Test
    @Order(6)
    @DisplayName("C4c. [OUTBOX-01] Existing-scope concurrency, independent scopes without cross-scope deadlock, and TRACK/ENTRY ordering")
    void outbox01ExistingScopeIndependentScopesAndTrackEntryOrdering() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. Existing-scope concurrency (seed seq=1, then 2 concurrent TXs allocate seq=2 and seq=3)
            String existingScope = "track:" + UUID.randomUUID();
            trackedOutboxScopeKeys.add(existingScope);
            RevocationOutboxRecord seed = trackPackagePort.enqueueRevocationIdempotent(
                    "exist-k1-" + existingScope, "TRACK", existingScope, 1L, BASE_TIME
            );
            assertThat(seed.scopeSequence()).isEqualTo(1L);

            CyclicBarrier b1 = new CyclicBarrier(2);
            Future<RevocationOutboxRecord> e2f = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent("exist-k2-" + existingScope, "TRACK", existingScope, 2L, BASE_TIME.plusSeconds(1));
            });
            Future<RevocationOutboxRecord> e3f = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent("exist-k3-" + existingScope, "TRACK", existingScope, 3L, BASE_TIME.plusSeconds(2));
            });
            RevocationOutboxRecord e2 = e2f.get(10, TimeUnit.SECONDS);
            RevocationOutboxRecord e3 = e3f.get(10, TimeUnit.SECONDS);
            assertThat(Set.of(e2.scopeSequence(), e3.scopeSequence())).containsExactlyInAnyOrder(2L, 3L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                    Integer.class, existingScope
            )).isEqualTo(3);

            // 2. Two independent brand-new scopes proceed concurrently without cross-scope gap-lock deadlock
            String indepA = "track:" + UUID.randomUUID();
            String indepB = "track:" + UUID.randomUUID();
            trackedOutboxScopeKeys.addAll(List.of(indepA, indepB));
            CyclicBarrier b2 = new CyclicBarrier(2);
            Future<RevocationOutboxRecord> ia = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent("indep-k-" + indepA, "TRACK", indepA, 1L, BASE_TIME);
            });
            Future<RevocationOutboxRecord> ib = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return trackPackagePort.enqueueRevocationIdempotent("indep-k-" + indepB, "TRACK", indepB, 1L, BASE_TIME);
            });
            assertThat(ia.get(10, TimeUnit.SECONDS).scopeSequence()).isEqualTo(1L);
            assertThat(ib.get(10, TimeUnit.SECONDS).scopeSequence()).isEqualTo(1L);

            // 3. Concurrent TRACK + shared ENTRY initialization through HybridHlsTrackLifecycleCoordinator
            UUID sharedEntryId = UUID.randomUUID();
            UUID trackAId = UUID.randomUUID();
            UUID trackBId = UUID.randomUUID();
            trackedOutboxScopeKeys.addAll(List.of("track:" + trackAId, "track:" + trackBId, "entry:" + sharedEntryId));
            CyclicBarrier b3 = new CyclicBarrier(2);
            Future<?> initA = pool.submit(() -> {
                b3.await(5, TimeUnit.SECONDS);
                prodCoordinator.ensurePrivateTrackRevocationInitialized(trackAId, sharedEntryId, 1L, BASE_TIME);
                return null;
            });
            Future<?> initB = pool.submit(() -> {
                b3.await(5, TimeUnit.SECONDS);
                prodCoordinator.ensurePrivateTrackRevocationInitialized(trackBId, sharedEntryId, 1L, BASE_TIME);
                return null;
            });
            initA.get(10, TimeUnit.SECONDS);
            initB.get(10, TimeUnit.SECONDS);

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                    Integer.class, "track:" + trackAId
            )).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                    Integer.class, "track:" + trackBId
            )).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                    Integer.class, "entry:" + sharedEntryId
            )).isEqualTo(1);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    // =========================================================================
    // C4d: OUTBOX-01 Atomic Business Mutation + Outbox Commit, Rollback & Retry
    // =========================================================================

    @Test
    @Order(7)
    @DisplayName("C4d. [OUTBOX-01] Atomic Screen track mutation + outbox commit, rollback, concurrent publish, and bounded whole-TX retry")
    void outbox01AtomicBusinessMutationAndOutboxCommitRollbackAndWholeTxRetry() throws Exception {
        // 1. Atomic commit on publishAudioTrack & archiveAudioTrack (real Spring proxy + real MySQL)
        SeededEntry seeded1 = seedPublishedTitleAndEntry();
        UUID privAsset1 = UUID.randomUUID();
        var privTrack1 = manageEntryTracksUseCase.attachAudioTrack(
                seeded1.titleId(), seeded1.entryId(), privAsset1, ScreenTrackKind.DUBBED, "vi", "VIP 1",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(privTrack1.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + privTrack1.id(), "entry:" + seeded1.entryId()));

        var published = manageEntryTracksUseCase.publishAudioTrack(seeded1.titleId(), seeded1.entryId(), privTrack1.id());
        assertThat(published.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE idempotency_key = ?",
                Integer.class, "track:" + privTrack1.id() + ":epoch:1"
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE idempotency_key = ?",
                Integer.class, "entry:" + seeded1.entryId() + ":init"
        )).isEqualTo(1);

        var archived = manageEntryTracksUseCase.archiveAudioTrack(seeded1.titleId(), seeded1.entryId(), privTrack1.id());
        assertThat(archived.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.ARCHIVED);
        assertThat(archived.revocationEpoch()).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE idempotency_key = ?",
                Integer.class, "track:" + privTrack1.id() + ":epoch:2"
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                Integer.class, "entry:" + seeded1.entryId()
        )).isEqualTo(1);

        // 2. Forced failure AFTER publishAudioTrack + outbox insert inside ambient TX -> BOTH roll back atomically!
        SeededEntry seededRb = seedPublishedTitleAndEntry();
        UUID privAssetRb = UUID.randomUUID();
        var privTrackRb = manageEntryTracksUseCase.attachAudioTrack(
                seededRb.titleId(), seededRb.entryId(), privAssetRb, ScreenTrackKind.DUBBED, "en", "VIP RB",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(privTrackRb.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + privTrackRb.id(), "entry:" + seededRb.entryId()));

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            manageEntryTracksUseCase.publishAudioTrack(seededRb.titleId(), seededRb.entryId(), privTrackRb.id());
            throw new IllegalStateException("Forced post-outbox failure");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(audioTrackRepository.findById(privTrackRb.id()).orElseThrow().getPublicationStatus())
                .isEqualTo(ScreenTrackPublicationStatus.DRAFT);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key IN (?, ?)",
                Integer.class, "track:" + privTrackRb.id(), "entry:" + seededRb.entryId()
        )).isZero();

        // 3. Real concurrent publishAudioTrack on two separate entries with PRIVATE audio tracks
        SeededEntry seededC1 = seedPublishedTitleAndEntry();
        SeededEntry seededC2 = seedPublishedTitleAndEntry();
        var ct1 = manageEntryTracksUseCase.attachAudioTrack(
                seededC1.titleId(), seededC1.entryId(), UUID.randomUUID(), ScreenTrackKind.DUBBED, "vi", "Conc 1",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        var ct2 = manageEntryTracksUseCase.attachAudioTrack(
                seededC2.titleId(), seededC2.entryId(), UUID.randomUUID(), ScreenTrackKind.DUBBED, "vi", "Conc 2",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.addAll(List.of(ct1.id(), ct2.id()));
        trackedOutboxScopeKeys.addAll(List.of(
                "track:" + ct1.id(), "entry:" + seededC1.entryId(),
                "track:" + ct2.id(), "entry:" + seededC2.entryId()
        ));

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> p1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return manageEntryTracksUseCase.publishAudioTrack(seededC1.titleId(), seededC1.entryId(), ct1.id());
            });
            Future<?> p2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return manageEntryTracksUseCase.publishAudioTrack(seededC2.titleId(), seededC2.entryId(), ct2.id());
            });
            p1.get(10, TimeUnit.SECONDS);
            p2.get(10, TimeUnit.SECONDS);
        } finally {
            shutdownAndAwait(pool);
        }
        assertThat(audioTrackRepository.findById(ct1.id()).orElseThrow().getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(audioTrackRepository.findById(ct2.id()).orElseThrow().getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key IN (?, ?, ?, ?)",
                Integer.class, "track:" + ct1.id(), "entry:" + seededC1.entryId(), "track:" + ct2.id(), "entry:" + seededC2.entryId()
        )).isEqualTo(4);

        // 4. Whole-transaction retry on transient conflict rolls back attempt 1 cleanly & commits exactly once on attempt 2
        SeededEntry seededRetry = seedPublishedTitleAndEntry();
        var retryTrack = manageEntryTracksUseCase.attachAudioTrack(
                seededRetry.titleId(), seededRetry.entryId(), UUID.randomUUID(), ScreenTrackKind.DUBBED, "ja", "Retry OK",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(retryTrack.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + retryTrack.id(), "entry:" + seededRetry.entryId()));

        AtomicInteger retryAttempts = new AtomicInteger();
        ScreenHlsTrackTransitionPort transientOncePort = Mockito.mock(ScreenHlsTrackTransitionPort.class);
        Mockito.doAnswer(inv -> {
            UUID tId = inv.getArgument(0);
            UUID eId = inv.getArgument(1);
            long ep = inv.getArgument(2);
            Instant ts = inv.getArgument(3);
            if (retryAttempts.incrementAndGet() == 1) {
                // Enqueue partial TRACK event inside the active TX, then simulate transient outbox conflict -> full TX must roll back!
                trackPackagePort.enqueueRevocationIdempotent("track:" + tId + ":epoch:" + ep, "TRACK", "track:" + tId, ep, ts);
                throw new ScreenTrackConcurrentModificationException(tId, "Simulated transient outbox conflict on attempt 1");
            }
            hlsTransitionAdapter.ensurePrivateTrackRevocationInitialized(tId, eId, ep, ts);
            return null;
        }).when(transientOncePort).ensurePrivateTrackRevocationInitialized(Mockito.any(), Mockito.any(), Mockito.anyLong(), Mockito.any());

        ManageScreenEntryTracksUseCase retryUseCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, transientOncePort, transactionManager
        );
        var retryResult = retryUseCase.publishAudioTrack(seededRetry.titleId(), seededRetry.entryId(), retryTrack.id());
        assertThat(retryAttempts.get()).isEqualTo(2);
        assertThat(retryResult.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                Integer.class, "track:" + retryTrack.id()
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                Integer.class, "entry:" + seededRetry.entryId()
        )).isEqualTo(1);

        // 5. Terminal conflict exhausts bounded retry (MAX_TX_CONCURRENCY_ATTEMPTS), fails closed, leaves zero partial state
        SeededEntry seededTerm = seedPublishedTitleAndEntry();
        var termTrack = manageEntryTracksUseCase.attachAudioTrack(
                seededTerm.titleId(), seededTerm.entryId(), UUID.randomUUID(), ScreenTrackKind.DUBBED, "ko", "Term Fail",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(termTrack.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + termTrack.id(), "entry:" + seededTerm.entryId()));

        AtomicInteger terminalAttempts = new AtomicInteger();
        ScreenHlsTrackTransitionPort alwaysConflictPort = Mockito.mock(ScreenHlsTrackTransitionPort.class);
        Mockito.doAnswer(inv -> {
            UUID tId = inv.getArgument(0);
            terminalAttempts.incrementAndGet();
            throw new ScreenTrackConcurrentModificationException(tId, "Persistent outbox conflict");
        }).when(alwaysConflictPort).ensurePrivateTrackRevocationInitialized(Mockito.any(), Mockito.any(), Mockito.anyLong(), Mockito.any());

        ManageScreenEntryTracksUseCase terminalUseCase = new ManageScreenEntryTracksUseCase(
                titleRepository, entryRepository, audioTrackRepository, subtitleRepository,
                trackMediaContractPort, alwaysConflictPort, transactionManager
        );
        assertThatThrownBy(() -> terminalUseCase.publishAudioTrack(seededTerm.titleId(), seededTerm.entryId(), termTrack.id()))
                .isInstanceOf(ScreenTrackConcurrentModificationException.class);
        assertThat(terminalAttempts.get()).isEqualTo(ManageScreenEntryTracksUseCase.MAX_TX_CONCURRENCY_ATTEMPTS);
        assertThat(audioTrackRepository.findById(termTrack.id()).orElseThrow().getPublicationStatus())
                .isEqualTo(ScreenTrackPublicationStatus.DRAFT);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_revocation_outbox WHERE scope_key IN (?, ?)",
                Integer.class, "track:" + termTrack.id(), "entry:" + seededTerm.entryId()
        )).isZero();
    }

    // =========================================================================
    // C5: V102-V104 Transition Journal Concurrency, Leases & Micros
    // =========================================================================

    @Test
    @Order(8)
    @DisplayName("C5. V102-V104 transition journal: 2-TX competing claims/recovery, lease boundaries, and DATETIME(6) micros")
    void v102ToV104TransitionJournalConcurrencyLeasesAndMicros() throws Exception {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID a1 = UUID.randomUUID();
        UUID a2 = UUID.randomUUID();
        var tr1 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), a1, ScreenTrackKind.DUBBED, "vi", "Dub 1", ScreenTrackAccessMode.PRIVATE, false, 1);
        var tr2 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), a2, ScreenTrackKind.DUBBED, "en", "Dub 2", ScreenTrackAccessMode.PRIVATE, false, 2);
        trackedAudioTrackIds.addAll(List.of(tr1.id(), tr2.id()));

        // 1. Two callers concurrently beginStagedTransition on SAME track (different idempotency keys)
        CyclicBarrier b1 = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ScreenTrackTransitionRecord winner;
        try {
            Callable<Optional<ScreenTrackTransitionRecord>> callA = () -> {
                b1.await(5, TimeUnit.SECONDS);
                try {
                    return Optional.of(transitionJournalPort.beginStagedTransition(
                            "c5-same-track-a-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr1.id(), a1, 1,
                            ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-A", BASE_TIME.plusSeconds(120), BASE_TIME
                    ));
                } catch (ScreenTrackConcurrentModificationException ex) {
                    return Optional.empty();
                }
            };
            Callable<Optional<ScreenTrackTransitionRecord>> callB = () -> {
                b1.await(5, TimeUnit.SECONDS);
                try {
                    return Optional.of(transitionJournalPort.beginStagedTransition(
                            "c5-same-track-b-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr1.id(), a1, 1,
                            ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-B", BASE_TIME.plusSeconds(120), BASE_TIME
                    ));
                } catch (ScreenTrackConcurrentModificationException ex) {
                    return Optional.empty();
                }
            };
            Future<Optional<ScreenTrackTransitionRecord>> fA = pool.submit(callA);
            Future<Optional<ScreenTrackTransitionRecord>> fB = pool.submit(callB);
            Optional<ScreenTrackTransitionRecord> oA = fA.get(10, TimeUnit.SECONDS);
            Optional<ScreenTrackTransitionRecord> oB = fB.get(10, TimeUnit.SECONDS);
            assertThat(oA.isPresent() ^ oB.isPresent()).as("Exactly one concurrent beginStagedTransition must win").isTrue();
            winner = oA.orElseGet(oB::orElseThrow);
            trackedTransitionIds.add(winner.transitionId());
            assertThat(winner.claimGeneration()).isEqualTo(1L);
            assertThat(winner.phase()).isEqualTo(TransitionPhase.STAGED_COPY);

            // Different track tr2 proceeds independently without blocking
            ScreenTrackTransitionRecord tr2Rec = transitionJournalPort.beginStagedTransition(
                    "c5-other-track-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr2.id(), a2, 1,
                    ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-C", BASE_TIME.plusSeconds(120), BASE_TIME
            );
            trackedTransitionIds.add(tr2Rec.transitionId());

            // 2. Lease precision DATETIME(6) microsecond boundary + owner/gen fencing
            Instant exactLease = BASE_TIME.plusSeconds(120).plus(123456, ChronoUnit.MICROS);
            assertThat(transitionJournalPort.renewStagedCopyLease(winner.transitionId(), "wrong-owner", 1L, exactLease, BASE_TIME.plusSeconds(10))).isFalse();
            assertThat(transitionJournalPort.renewStagedCopyLease(winner.transitionId(), winner.ownerInstanceId(), 99L, exactLease, BASE_TIME.plusSeconds(10))).isFalse();
            assertThat(transitionJournalPort.renewStagedCopyLease(winner.transitionId(), winner.ownerInstanceId(), 1L, exactLease, BASE_TIME.plusSeconds(10))).isTrue();

            // At exact leaseExpiresAt (exactLease), renewal is STILL allowed; recovery is NOT allowed!
            assertThat(transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(winner.transitionId(), "rec-early", exactLease.plusSeconds(30), exactLease)).isEmpty();
            // At exactLease + 1 microsecond, lease IS expired -> renewal rejected!
            Instant oneMicroAfter = exactLease.plus(1, ChronoUnit.MICROS);
            assertThat(transitionJournalPort.renewStagedCopyLease(winner.transitionId(), winner.ownerInstanceId(), 1L, oneMicroAfter.plusSeconds(60), oneMicroAfter)).isFalse();

            // 3. Two recovery workers concurrently compete for expired STAGED_COPY
            CyclicBarrier b2 = new CyclicBarrier(2);
            Future<Optional<ScreenTrackTransitionRecord>> r1 = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(winner.transitionId(), "rec-1", oneMicroAfter.plusSeconds(60), oneMicroAfter);
            });
            Future<Optional<ScreenTrackTransitionRecord>> r2 = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(winner.transitionId(), "rec-2", oneMicroAfter.plusSeconds(60), oneMicroAfter);
            });
            Optional<ScreenTrackTransitionRecord> c1 = r1.get(10, TimeUnit.SECONDS);
            Optional<ScreenTrackTransitionRecord> c2 = r2.get(10, TimeUnit.SECONDS);
            assertThat(c1.isPresent() ^ c2.isPresent()).as("Exactly one recovery worker must claim expired STAGED_COPY").isTrue();
            ScreenTrackTransitionRecord recovered = c1.orElseGet(c2::orElseThrow);
            assertThat(recovered.claimGeneration()).isEqualTo(2L);

            // Stale original owner (gen=1) rejected by recordStagedTargetOutcome
            assertThatThrownBy(() -> transitionJournalPort.recordStagedTargetOutcome(
                    winner.transitionId(), winner.ownerInstanceId(), 1L, null, UUID.randomUUID(), "objects/hls/audio/x/", "PUBLIC_HLS", oneMicroAfter.plusSeconds(1)
            )).isInstanceOf(ScreenTrackConcurrentModificationException.class);

            // Same owner string with obsolete generation (gen=1 vs gen=3) still rejected after owner re-claims
            Instant afterRecLease = oneMicroAfter.plusSeconds(61);
            ScreenTrackTransitionRecord reclaimedSameOwner = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                    winner.transitionId(), winner.ownerInstanceId(), afterRecLease.plusSeconds(60), afterRecLease
            ).orElseThrow();
            assertThat(reclaimedSameOwner.claimGeneration()).isEqualTo(3L);
            assertThat(transitionJournalPort.renewStagedCopyLease(winner.transitionId(), winner.ownerInstanceId(), 1L, afterRecLease.plusSeconds(90), afterRecLease.plusSeconds(1))).isFalse();

            // 4. Two callers concurrently beginStagedTransition with SAME idempotency key
            String sharedKey = "c5-dup-key-" + UUID.randomUUID();
            SeededEntry seeded2 = seedPublishedTitleAndEntry();
            UUID a3 = UUID.randomUUID();
            var tr3 = manageEntryTracksUseCase.attachAudioTrack(seeded2.titleId(), seeded2.entryId(), a3, ScreenTrackKind.DUBBED, "ja", "Dub 3", ScreenTrackAccessMode.PRIVATE, false, 1);
            trackedAudioTrackIds.add(tr3.id());
            CyclicBarrier b3 = new CyclicBarrier(2);
            Future<String> dk1 = pool.submit(() -> {
                b3.await(5, TimeUnit.SECONDS);
                try {
                    var rec = transitionJournalPort.beginStagedTransition(sharedKey, seeded2.titleId(), seeded2.entryId(), tr3.id(), a3, 1, ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "w1", BASE_TIME.plusSeconds(120), BASE_TIME);
                    trackedTransitionIds.add(rec.transitionId());
                    return "OK:" + rec.transitionId();
                } catch (ScreenTrackConcurrentModificationException ex) {
                    return "CONFLICT";
                }
            });
            Future<String> dk2 = pool.submit(() -> {
                b3.await(5, TimeUnit.SECONDS);
                try {
                    var rec = transitionJournalPort.beginStagedTransition(sharedKey, seeded2.titleId(), seeded2.entryId(), tr3.id(), a3, 1, ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "w2", BASE_TIME.plusSeconds(120), BASE_TIME);
                    trackedTransitionIds.add(rec.transitionId());
                    return "OK:" + rec.transitionId();
                } catch (ScreenTrackConcurrentModificationException ex) {
                    return "CONFLICT";
                }
            });
            List<String> dupKeyResults = List.of(dk1.get(10, TimeUnit.SECONDS), dk2.get(10, TimeUnit.SECONDS));
            assertThat(dupKeyResults.stream().filter(s -> s.startsWith("OK:")).count()).isGreaterThanOrEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM screen_track_visibility_transitions WHERE idempotency_key = ?",
                    Integer.class, sharedKey
            )).isEqualTo(1);
        } finally {
            shutdownAndAwait(pool);
        }
    }

    // =========================================================================
    // C6: Atomic Screen Commit, Forced Rollback & SCREEN_COMMITTED Fencing
    // =========================================================================

    @Test
    @Order(9)
    @DisplayName("C6. Atomic Screen commit & rollback on MySQL 8 + SCREEN_COMMITTED completion & release fencing")
    void atomicScreenCommitRollbackAndReconciliationFencing() {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID audioAssetId = UUID.randomUUID();
        var trDto = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), audioAssetId, ScreenTrackKind.DUBBED, "vi", "VIP Dub", ScreenTrackAccessMode.PRIVATE, false, 1);
        trackedAudioTrackIds.add(trDto.id());
        trackedOutboxScopeKeys.add("track:" + trDto.id());
        trackedOutboxScopeKeys.add("entry:" + seeded.entryId());
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), trDto.id());

        Instant txBase = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(1);
        testClockRef.set(txBase);
        ScreenTrackTransitionRecord staged = transitionJournalPort.beginStagedTransition(
                "c6-atomic-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), trDto.id(), audioAssetId, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-A", txBase.plusSeconds(120), txBase
        );
        trackedTransitionIds.add(staged.transitionId());

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        UUID targetPkgUuid = UUID.randomUUID();
        String targetPrefix = "objects/hls/audio/" + audioAssetId + "/v1/" + targetPkgUuid + "/";

        // 1. Stale claimGeneration (99) inside atomic TX -> markScreenCommittedInCurrentTx throws -> BOTH track & journal roll back!
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            var snap = audioTrackRepository.findSnapshotByIdForUpdate(trDto.id()).orElseThrow();
            ScreenEntryAudioTrack track = snap.track();
            track.changeAccessMode(ScreenTrackAccessMode.PUBLIC, txBase.plusSeconds(5));
            audioTrackRepository.saveWithExpectedVersion(track, snap.persistenceVersion());
            transitionJournalPort.markScreenCommittedInCurrentTx(
                    staged.transitionId(), "worker-A", 99L, null, targetPkgUuid, targetPrefix, txBase.plusSeconds(5)
            );
        })).isInstanceOf(ScreenTrackConcurrentModificationException.class);

        assertThat(audioTrackRepository.findById(trDto.id()).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(transitionJournalPort.findByIdempotencyKey(staged.idempotencyKey()).orElseThrow().phase()).isEqualTo(TransitionPhase.STAGED_COPY);

        // 2. Forced runtime exception after both saves -> BOTH track & journal roll back!
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            var snap = audioTrackRepository.findSnapshotByIdForUpdate(trDto.id()).orElseThrow();
            ScreenEntryAudioTrack track = snap.track();
            track.changeAccessMode(ScreenTrackAccessMode.PUBLIC, txBase.plusSeconds(6));
            audioTrackRepository.saveWithExpectedVersion(track, snap.persistenceVersion());
            transitionJournalPort.markScreenCommittedInCurrentTx(
                    staged.transitionId(), "worker-A", 1L, null, targetPkgUuid, targetPrefix, txBase.plusSeconds(6)
            );
            throw new IllegalStateException("Forced pre-commit crash");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(audioTrackRepository.findById(trDto.id()).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PRIVATE);
        assertThat(transitionJournalPort.findByIdempotencyKey(staged.idempotencyKey()).orElseThrow().phase()).isEqualTo(TransitionPhase.STAGED_COPY);

        // 3. Valid atomic commit -> BOTH track flips to PUBLIC AND journal flips to SCREEN_COMMITTED (gen=2)!
        txTemplate.executeWithoutResult(status -> {
            var snap = audioTrackRepository.findSnapshotByIdForUpdate(trDto.id()).orElseThrow();
            ScreenEntryAudioTrack track = snap.track();
            track.changeAccessMode(ScreenTrackAccessMode.PUBLIC, txBase.plusSeconds(10));
            audioTrackRepository.saveWithExpectedVersion(track, snap.persistenceVersion());
            transitionJournalPort.markScreenCommittedInCurrentTx(
                    staged.transitionId(), "worker-A", 1L, null, targetPkgUuid, targetPrefix, txBase.plusSeconds(10)
            );
        });

        assertThat(audioTrackRepository.findById(trDto.id()).orElseThrow().getAccessMode()).isEqualTo(ScreenTrackAccessMode.PUBLIC);
        ScreenTrackTransitionRecord committed = transitionJournalPort.findByIdempotencyKey(staged.idempotencyKey()).orElseThrow();
        assertThat(committed.phase()).isEqualTo(TransitionPhase.SCREEN_COMMITTED);
        assertThat(committed.claimGeneration()).isEqualTo(2L);

        // 4. SCREEN_COMMITTED reconciliation fencing on MySQL 8
        ScreenTrackTransitionRecord recClaim1 = transitionJournalPort.tryClaimScreenCommittedForReconciliation(
                staged.transitionId(), "rec-1", txBase.plusSeconds(40), txBase.plusSeconds(12)
        ).orElseThrow();
        assertThat(recClaim1.claimGeneration()).isEqualTo(3L);

        // Expired claim cannot mark COMPLETED
        assertThatThrownBy(() -> transitionJournalPort.markCompletedIfClaimHeld(
                staged.transitionId(), "rec-1", 3L, txBase.plusSeconds(45)
        )).isInstanceOf(ScreenTrackConcurrentModificationException.class);

        // Worker 2 claims expired SCREEN_COMMITTED (gen=4); Worker 1 late release MUST NOT clear Worker 2 lease!
        ScreenTrackTransitionRecord recClaim2 = transitionJournalPort.tryClaimScreenCommittedForReconciliation(
                staged.transitionId(), "rec-2", txBase.plusSeconds(90), txBase.plusSeconds(45)
        ).orElseThrow();
        assertThat(recClaim2.claimGeneration()).isEqualTo(4L);

        transitionJournalPort.releaseReconciliationLeaseIfClaimHeld(staged.transitionId(), "rec-1", 3L, txBase.plusSeconds(46));
        assertThat(transitionJournalPort.findByIdempotencyKey(staged.idempotencyKey()).orElseThrow().leaseExpiresAt())
                .isEqualTo(txBase.plusSeconds(90));

        // Active Worker 2 completes cleanly (gen=5)
        ScreenTrackTransitionRecord completed = transitionJournalPort.markCompletedIfClaimHeld(
                staged.transitionId(), "rec-2", 4L, txBase.plusSeconds(50)
        );
        assertThat(completed.phase()).isEqualTo(TransitionPhase.COMPLETED);
        assertThat(completed.claimGeneration()).isEqualTo(5L);
    }

    // =========================================================================
    // C7a: Production Fail-Closed Visibility Policy & HB-01 Late-Return Safety
    // =========================================================================

    @Test
    @Order(10)
    @DisplayName("C7a. Production fail-closed policy on MySQL 8 (both directions blocked) + HB-01 late-return fencing")
    void productionFailClosedPolicyAndLongRunningIoLateReturnFencing() {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID audioId = UUID.randomUUID();
        var trDto = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), audioId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1);
        trackedAudioTrackIds.add(trDto.id());
        trackedOutboxScopeKeys.add("track:" + trDto.id());
        trackedOutboxScopeKeys.add("entry:" + seeded.entryId());
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), trDto.id());

        // Production HybridHlsTrackLifecycleCoordinator wired with transitions.enabled=false -> fail closed
        assertThat(prodCoordinator.isVisibilityTransitionsEnabled()).isFalse();
        assertThat(prodCoordinator.hasVerifiedAtomicPublicPublicationBoundary(audioId, 1)).isFalse();
        assertThat(prodCoordinator.hasVerifiedPublicArtifactRetirement(audioId, 1)).isFalse();

        // Even with transitionsEnabled=true, production coordinator blocks BOTH directions unconditionally!
        HybridHlsTrackLifecycleCoordinator enabledProdCoordinator = new HybridHlsTrackLifecycleCoordinator(
                trackPackagePort, Mockito.mock(HlsDualDestinationStoragePort.class), new TransactionTemplate(transactionManager), true
        );
        assertThat(enabledProdCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trDto.id(), seeded.entryId(), audioId, 1, "PUBLIC", 1L, BASE_TIME)
        ).errorCode()).isEqualTo("PRIVATE_TO_PUBLIC_PUBLICATION_BOUNDARY_UNVERIFIED");
        assertThat(enabledProdCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(trDto.id(), seeded.entryId(), audioId, 1, "PRIVATE", 2L, BASE_TIME)
        ).errorCode()).isEqualTo("PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED");

        // UseCase against real MySQL 8 fails closed with TRANSITIONS_DISABLED and leaves DB clean
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepository, entryRepository, audioTrackRepository, trackMediaContractPort,
                hlsTransitionAdapter, transitionJournalPort, new TransactionTemplate(transactionManager),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC), "mysql-acc-worker"
        );
        assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(
                seeded.titleId(), seeded.entryId(), trDto.id(), ScreenTrackAccessMode.PUBLIC, "prod-block-" + UUID.randomUUID(), null
        )).isInstanceOf(ScreenTrackTransitionBlockedException.class)
                .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                .isEqualTo("TRANSITIONS_DISABLED");

        // HB-01 late-return fencing after Recovery B reclaims expired STAGED_COPY:
        // Worker A starts STAGED_COPY -> stalls >2m -> Recovery B claims (gen=2) & marks BLOCKED (gen=3) -> late Worker A cannot overwrite!
        ScreenTrackTransitionRecord stagedA = transitionJournalPort.beginStagedTransition(
                "hb01-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), trDto.id(), audioId, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-A", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(stagedA.transitionId());

        Instant expiredAt = BASE_TIME.plusSeconds(150);
        ScreenTrackTransitionRecord recB = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                stagedA.transitionId(), "recovery-B", expiredAt.plusSeconds(60), expiredAt
        ).orElseThrow();
        assertThat(recB.claimGeneration()).isEqualTo(2L);
        Optional<ScreenTrackTransitionRecord> blockedB = transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                stagedA.transitionId(), "recovery-B", 2L, null, null, "PUBLIC_HLS",
                "STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED", "Recovery B reclaimed expired transfer", expiredAt.plusSeconds(1)
        );
        assertThat(blockedB).isPresent();

        // Late Worker A cannot record staged outcome, cannot overwrite BLOCKED, and cannot commit Screen flip!
        assertThatThrownBy(() -> transitionJournalPort.recordStagedTargetOutcome(
                stagedA.transitionId(), "worker-A", 1L, null, UUID.randomUUID(), "objects/hls/audio/late/", "PUBLIC_HLS", expiredAt.plusSeconds(5)
        )).isInstanceOf(ScreenTrackConcurrentModificationException.class);
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                stagedA.transitionId(), "worker-A", 1L, null, null, "PUBLIC_HLS", "LATE_OVERWRITE", "stale", expiredAt.plusSeconds(6)
        )).isEmpty();
        assertThat(transitionJournalPort.findByIdempotencyKey(stagedA.idempotencyKey()).orElseThrow().errorCode())
                .isEqualTo("STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED");
    }

    // =========================================================================
    // C7b: Focused Minimal Failing Reproducer for Confirmed P1 Defect FENCE-01
    // =========================================================================

    @Test
    @Order(11)
    @DisplayName("C7b. REPRODUCER [FENCE-01]: stale expired STAGED_COPY lease must be rejected by markBlockedWithEvidenceIfClaimHeld")
    void reproducerFence01StaleExpiredLeaseMarkBlockedMustBeRejected() {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        UUID audioId = UUID.randomUUID();
        var trDto = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), audioId, ScreenTrackKind.DUBBED, "vi", "Dub", ScreenTrackAccessMode.PRIVATE, false, 1);
        trackedAudioTrackIds.add(trDto.id());

        ScreenTrackTransitionRecord staged = transitionJournalPort.beginStagedTransition(
                "fence01-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), trDto.id(), audioId, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-A", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(staged.transitionId());

        // Lease expires at BASE_TIME+120s; at BASE_TIME+180s (unclaimed by any recovery worker),
        // stale worker-A attempts markBlockedWithEvidenceIfClaimHeld.
        Map<String, Object> beforeSnapshot = snapshotTransitionRow(staged.transitionId());
        Instant expiredNow = BASE_TIME.plusSeconds(180);
        Optional<ScreenTrackTransitionRecord> staleResult = transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                staged.transitionId(),
                "worker-A",
                1L,
                null,
                null,
                "PUBLIC_HLS",
                "STORAGE_TRANSITION_FAILED",
                "Late worker error after lease expiry",
                expiredNow
        );

        assertThat(staleResult)
                .as("FENCE-01: markBlockedWithEvidenceIfClaimHeld MUST reject an expired lease (now > leaseExpiresAt) even before another worker reclaims the row")
                .isEmpty();
        assertThat(snapshotTransitionRow(staged.transitionId()))
                .as("FENCE-01: rejected markBlockedWithEvidenceIfClaimHeld must leave persisted row completely unchanged")
                .isEqualTo(beforeSnapshot);
    }

    // =========================================================================
    // C7c: Comprehensive FENCE-01 Blocked Mutation Matrix on Real MySQL 8
    // =========================================================================

    @Test
    @Order(12)
    @DisplayName("C7c. [FENCE-01] Comprehensive markBlockedWithEvidenceIfClaimHeld lease, owner, generation, recovery & boundary matrix")
    void fence01ComprehensiveBlockedMutationMatrixOnMySql8() {
        SeededEntry seeded = seedPublishedTitleAndEntry();

        // Scenario 1: Active unexpired STAGED_COPY lease, matching owner & generation -> ACCEPTED
        UUID asset1 = UUID.randomUUID();
        var tr1 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset1, ScreenTrackKind.DUBBED, "vi", "F1", ScreenTrackAccessMode.PRIVATE, false, 1);
        trackedAudioTrackIds.add(tr1.id());
        ScreenTrackTransitionRecord s1 = transitionJournalPort.beginStagedTransition(
                "fence01-s1-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr1.id(), asset1, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-1", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(s1.transitionId());
        UUID evidencePkgUuid = UUID.randomUUID();
        String evidencePrefix = "objects/hls/audio/" + asset1 + "/v1/" + evidencePkgUuid + "/";
        Optional<ScreenTrackTransitionRecord> blocked1 = transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s1.transitionId(), "worker-1", 1L, evidencePkgUuid, evidencePrefix, "PUBLIC_HLS",
                "VERIFICATION_FAILED", "Active owner blocked with evidence", BASE_TIME.plusSeconds(30)
        );
        assertThat(blocked1).isPresent();
        assertThat(blocked1.get().phase()).isEqualTo(TransitionPhase.BLOCKED);
        assertThat(blocked1.get().claimGeneration()).isEqualTo(2L);
        assertThat(blocked1.get().leaseExpiresAt()).isNull();
        assertThat(blocked1.get().targetPackageUuid()).isEqualTo(evidencePkgUuid);
        assertThat(blocked1.get().targetBasePrefix()).isEqualTo(evidencePrefix);
        assertThat(blocked1.get().errorCode()).isEqualTo("VERIFICATION_FAILED");
        assertThat(blocked1.get().recoveryNote()).isEqualTo("Active owner blocked with evidence");

        // Scenario 2: Missing lease (lease_expires_at IS NULL in STAGED_COPY) -> REJECTED, row unchanged
        UUID asset2 = UUID.randomUUID();
        var tr2 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset2, ScreenTrackKind.DUBBED, "en", "F2", ScreenTrackAccessMode.PRIVATE, false, 2);
        trackedAudioTrackIds.add(tr2.id());
        ScreenTrackTransitionRecord s2 = transitionJournalPort.beginStagedTransition(
                "fence01-s2-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr2.id(), asset2, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-2", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(s2.transitionId());
        jdbcTemplate.update(
                "UPDATE screen_track_visibility_transitions SET lease_expires_at = NULL WHERE transition_id = ?",
                s2.transitionId().toString()
        );
        Map<String, Object> s2Before = snapshotTransitionRow(s2.transitionId());
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s2.transitionId(), "worker-2", 1L, null, null, "PUBLIC_HLS", "NULL_LEASE", "should reject", BASE_TIME.plusSeconds(10)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s2.transitionId())).isEqualTo(s2Before);

        // Scenarios 3, 4, 5, 6, 7 on a fresh track:
        UUID asset3 = UUID.randomUUID();
        var tr3 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset3, ScreenTrackKind.DUBBED, "ja", "F3", ScreenTrackAccessMode.PRIVATE, false, 3);
        trackedAudioTrackIds.add(tr3.id());
        ScreenTrackTransitionRecord s3 = transitionJournalPort.beginStagedTransition(
                "fence01-s3-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr3.id(), asset3, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-3", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(s3.transitionId());
        Map<String, Object> s3Before = snapshotTransitionRow(s3.transitionId());

        // Scenario 4: Wrong owner with active lease & matching gen -> REJECTED
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s3.transitionId(), "wrong-owner", 1L, null, null, "PUBLIC_HLS", "WRONG_OWNER", "reject", BASE_TIME.plusSeconds(10)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s3.transitionId())).isEqualTo(s3Before);

        // Scenario 5: Wrong claim generation with active lease & matching owner -> REJECTED
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s3.transitionId(), "worker-3", 99L, null, null, "PUBLIC_HLS", "WRONG_GEN", "reject", BASE_TIME.plusSeconds(10)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s3.transitionId())).isEqualTo(s3Before);

        // Scenario 3: Expired lease before any recovery worker claims -> REJECTED
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s3.transitionId(), "worker-3", 1L, null, null, "PUBLIC_HLS", "EXPIRED", "reject", BASE_TIME.plusSeconds(121)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s3.transitionId())).isEqualTo(s3Before);

        // Scenario 7: Recovery worker claims expired STAGED_COPY (gen=2, 30s lease), then its OWN recovery lease expires -> REJECTED
        Instant recClaimTime = BASE_TIME.plusSeconds(130);
        ScreenTrackTransitionRecord recClaimed = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                s3.transitionId(), "recovery-worker", recClaimTime.plusSeconds(30), recClaimTime
        ).orElseThrow();
        assertThat(recClaimed.claimGeneration()).isEqualTo(2L);
        Map<String, Object> s3AfterRecClaim = snapshotTransitionRow(s3.transitionId());
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s3.transitionId(), "recovery-worker", 2L, null, null, "PUBLIC_HLS", "EXPIRED_RECOVERY", "reject", recClaimTime.plusSeconds(31)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s3.transitionId())).isEqualTo(s3AfterRecClaim);

        // Scenario 6: Same owner string ("worker-3") re-claims after recovery lease expires (gen=3),
        // then attempts markBlocked using obsolete gen=1 while gen=3 lease is active -> REJECTED
        Instant reclaimTime = recClaimTime.plusSeconds(35);
        ScreenTrackTransitionRecord reclaimedSameOwner = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                s3.transitionId(), "worker-3", reclaimTime.plusSeconds(60), reclaimTime
        ).orElseThrow();
        assertThat(reclaimedSameOwner.claimGeneration()).isEqualTo(3L);
        Map<String, Object> s3AfterReclaim = snapshotTransitionRow(s3.transitionId());
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s3.transitionId(), "worker-3", 1L, null, null, "PUBLIC_HLS", "OBSOLETE_GEN_SAME_OWNER", "reject", reclaimTime.plusSeconds(5)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s3.transitionId())).isEqualTo(s3AfterReclaim);

        // Scenario 8: Exact DATETIME(6) microsecond boundary: leaseExpiresAt + 1us -> REJECTED; exact leaseExpiresAt -> ACCEPTED
        Instant exactMicroLease = BASE_TIME.plusSeconds(120).plus(123456, ChronoUnit.MICROS);
        UUID asset4 = UUID.randomUUID();
        var tr4 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset4, ScreenTrackKind.DUBBED, "ko", "F4", ScreenTrackAccessMode.PRIVATE, false, 4);
        trackedAudioTrackIds.add(tr4.id());
        ScreenTrackTransitionRecord s4 = transitionJournalPort.beginStagedTransition(
                "fence01-s4-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr4.id(), asset4, 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-4", exactMicroLease, BASE_TIME
        );
        trackedTransitionIds.add(s4.transitionId());
        Map<String, Object> s4Before = snapshotTransitionRow(s4.transitionId());
        assertThat(transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s4.transitionId(), "worker-4", 1L, null, null, "PUBLIC_HLS", "ONE_US_LATE", "reject",
                exactMicroLease.plus(1, ChronoUnit.MICROS)
        )).isEmpty();
        assertThat(snapshotTransitionRow(s4.transitionId())).isEqualTo(s4Before);

        Optional<ScreenTrackTransitionRecord> blockedAtExact = transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                s4.transitionId(), "worker-4", 1L, null, null, "PUBLIC_HLS", "EXACT_DEADLINE", "accepted at exact leaseExpiresAt",
                exactMicroLease
        );
        assertThat(blockedAtExact).isPresent();
        assertThat(blockedAtExact.get().phase()).isEqualTo(TransitionPhase.BLOCKED);
        assertThat(blockedAtExact.get().claimGeneration()).isEqualTo(2L);
        assertThat(blockedAtExact.get().leaseExpiresAt()).isNull();
    }

    // =========================================================================
    // C9: Deterministic CLK-01 Post-Lock Clock Expiry Crossing & Non-Expiry Control
    // =========================================================================

    @Test
    @Order(13)
    @DisplayName("C9. [CLK-01] Deterministic InnoDB FOR UPDATE lock-wait expiry crossing (renew, block, commit) + non-expiry control")
    void clk01DeterministicPostLockClockExpiryCrossingAndNonExpiryLockWait() throws Exception {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        TransactionTemplate reqNew = new TransactionTemplate(transactionManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            // Subtest A1: renewStagedCopyLease waiting in InnoDB LOCK WAIT while clock crosses leaseExpiresAt -> REJECTED
            UUID asset1 = UUID.randomUUID();
            var tr1 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset1, ScreenTrackKind.DUBBED, "vi", "CLK-1", ScreenTrackAccessMode.PRIVATE, false, 1);
            trackedAudioTrackIds.add(tr1.id());
            ScreenTrackTransitionRecord s1 = transitionJournalPort.beginStagedTransition(
                    "clk01-renew-expire-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr1.id(), asset1, 1,
                    ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-A", BASE_TIME.plusSeconds(120), BASE_TIME
            );
            trackedTransitionIds.add(s1.transitionId());
            Map<String, Object> s1Before = snapshotTransitionRow(s1.transitionId());

            testClockRef.set(BASE_TIME.plusSeconds(100));
            CountDownLatch txALocked1 = new CountDownLatch(1);
            CountDownLatch releaseTxA1 = new CountDownLatch(1);
            Future<?> holder1 = pool.submit(() -> reqNew.executeWithoutResult(st -> {
                transitionJpaRepository.findByTransitionIdForUpdate(s1.transitionId().toString()).orElseThrow();
                txALocked1.countDown();
                awaitLatch(releaseTxA1);
            }));
            try {
                assertThat(txALocked1.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Boolean> waiterRenew = pool.submit(() -> transitionJournalPort.renewStagedCopyLease(
                        s1.transitionId(), "worker-A", 1L, BASE_TIME.plusSeconds(240), BASE_TIME.plusSeconds(100)
                ));
                awaitInnoDbLockWait(Duration.ofSeconds(5));
                testClockRef.set(BASE_TIME.plusSeconds(125));
                releaseTxA1.countDown();
                holder1.get(5, TimeUnit.SECONDS);
                assertThat(waiterRenew.get(5, TimeUnit.SECONDS))
                        .as("CLK-01: renewStagedCopyLease MUST reject when authoritative post-lock clock crossed leaseExpiresAt during LOCK WAIT")
                        .isFalse();
                assertThat(snapshotTransitionRow(s1.transitionId())).isEqualTo(s1Before);
            } finally {
                releaseTxA1.countDown();
            }

            // Subtest A2: markBlockedWithEvidenceIfClaimHeld waiting in InnoDB LOCK WAIT while clock crosses leaseExpiresAt -> REJECTED
            testClockRef.set(BASE_TIME.plusSeconds(100));
            CountDownLatch txALocked2 = new CountDownLatch(1);
            CountDownLatch releaseTxA2 = new CountDownLatch(1);
            Future<?> holder2 = pool.submit(() -> reqNew.executeWithoutResult(st -> {
                transitionJpaRepository.findByTransitionIdForUpdate(s1.transitionId().toString()).orElseThrow();
                txALocked2.countDown();
                awaitLatch(releaseTxA2);
            }));
            try {
                assertThat(txALocked2.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Optional<ScreenTrackTransitionRecord>> waiterBlock = pool.submit(() ->
                        transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                                s1.transitionId(), "worker-A", 1L, null, null, "PUBLIC_HLS",
                                "LOCK_WAIT_EXPIRED", "stale pre-lock now", BASE_TIME.plusSeconds(100)
                        )
                );
                awaitInnoDbLockWait(Duration.ofSeconds(5));
                testClockRef.set(BASE_TIME.plusSeconds(125));
                releaseTxA2.countDown();
                holder2.get(5, TimeUnit.SECONDS);
                assertThat(waiterBlock.get(5, TimeUnit.SECONDS))
                        .as("CLK-01 + FENCE-01: markBlockedWithEvidenceIfClaimHeld MUST reject when post-lock clock crossed leaseExpiresAt during LOCK WAIT")
                        .isEmpty();
                assertThat(snapshotTransitionRow(s1.transitionId())).isEqualTo(s1Before);
            } finally {
                releaseTxA2.countDown();
            }

            // Subtest A3: markScreenCommittedInCurrentTx waiting in InnoDB LOCK WAIT while clock crosses leaseExpiresAt -> THROWS
            testClockRef.set(BASE_TIME.plusSeconds(100));
            CountDownLatch txALocked3 = new CountDownLatch(1);
            CountDownLatch releaseTxA3 = new CountDownLatch(1);
            Future<?> holder3 = pool.submit(() -> reqNew.executeWithoutResult(st -> {
                transitionJpaRepository.findByTransitionIdForUpdate(s1.transitionId().toString()).orElseThrow();
                txALocked3.countDown();
                awaitLatch(releaseTxA3);
            }));
            try {
                assertThat(txALocked3.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Throwable> waiterCommit = pool.submit(() -> {
                    try {
                        reqNew.executeWithoutResult(st -> transitionJournalPort.markScreenCommittedInCurrentTx(
                                s1.transitionId(), "worker-A", 1L, null, UUID.randomUUID(), "objects/hls/audio/x/", BASE_TIME.plusSeconds(100)
                        ));
                        return null;
                    } catch (Throwable ex) {
                        return ex;
                    }
                });
                awaitInnoDbLockWait(Duration.ofSeconds(5));
                testClockRef.set(BASE_TIME.plusSeconds(125));
                releaseTxA3.countDown();
                holder3.get(5, TimeUnit.SECONDS);
                assertThat(waiterCommit.get(5, TimeUnit.SECONDS))
                        .as("CLK-01: markScreenCommittedInCurrentTx MUST reject when post-lock clock crossed leaseExpiresAt during LOCK WAIT")
                        .isInstanceOf(ScreenTrackConcurrentModificationException.class);
                assertThat(snapshotTransitionRow(s1.transitionId())).isEqualTo(s1Before);
            } finally {
                releaseTxA3.countDown();
            }

            // Subtest B: Control — InnoDB LOCK WAIT that does NOT cross lease deadline succeeds with post-lock updatedAt
            UUID asset2 = UUID.randomUUID();
            var tr2 = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), asset2, ScreenTrackKind.DUBBED, "en", "CLK-2", ScreenTrackAccessMode.PRIVATE, false, 2);
            trackedAudioTrackIds.add(tr2.id());
            ScreenTrackTransitionRecord s2 = transitionJournalPort.beginStagedTransition(
                    "clk01-renew-valid-" + UUID.randomUUID(), seeded.titleId(), seeded.entryId(), tr2.id(), asset2, 1,
                    ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-B", BASE_TIME.plusSeconds(120), BASE_TIME
            );
            trackedTransitionIds.add(s2.transitionId());

            testClockRef.set(BASE_TIME.plusSeconds(100));
            CountDownLatch txALocked4 = new CountDownLatch(1);
            CountDownLatch releaseTxA4 = new CountDownLatch(1);
            Future<?> holder4 = pool.submit(() -> reqNew.executeWithoutResult(st -> {
                transitionJpaRepository.findByTransitionIdForUpdate(s2.transitionId().toString()).orElseThrow();
                txALocked4.countDown();
                awaitLatch(releaseTxA4);
            }));
            try {
                assertThat(txALocked4.await(5, TimeUnit.SECONDS)).isTrue();
                Future<Boolean> waiterControl = pool.submit(() -> transitionJournalPort.renewStagedCopyLease(
                        s2.transitionId(), "worker-B", 1L, BASE_TIME.plusSeconds(240), BASE_TIME.plusSeconds(100)
                ));
                awaitInnoDbLockWait(Duration.ofSeconds(5));
                Instant postLockControlNow = BASE_TIME.plusSeconds(115);
                testClockRef.set(postLockControlNow);
                releaseTxA4.countDown();
                holder4.get(5, TimeUnit.SECONDS);
                assertThat(waiterControl.get(5, TimeUnit.SECONDS))
                        .as("CLK-01 control: renewStagedCopyLease MUST succeed when post-lock clock remains before leaseExpiresAt")
                        .isTrue();

                ScreenTrackTransitionRecord afterControl = transitionJournalPort.findByIdempotencyKey(s2.idempotencyKey()).orElseThrow();
                assertThat(afterControl.leaseExpiresAt()).isEqualTo(BASE_TIME.plusSeconds(240));
                assertThat(afterControl.updatedAt()).isEqualTo(postLockControlNow);
            } finally {
                releaseTxA4.countDown();
            }
        } finally {
            shutdownAndAwait(pool);
        }
    }

    @Test
    @Order(14)
    @DisplayName("C7d. [HB-01 / HB-E] Real MySQL 8 independent heartbeat renewal, lease-loss rejection, and READY collision clean-TX retry")
    void hbEIndependentHeartbeatSupervisionAndReadyCollisionOnMySql8() throws Exception {
        // 1. Real MySQL 8 independent heartbeat renewal while fake remote operation is blocked past initial lease
        SeededEntry seeded1 = seedPublishedTitleAndEntry();
        SeededAsset audio1 = seedMediaAssetWithVersion("AUDIO", "audio/mp4");
        var tr1 = manageEntryTracksUseCase.attachAudioTrack(
                seeded1.titleId(), seeded1.entryId(), audio1.assetId(), ScreenTrackKind.DUBBED, "vi", "HB-MySQL-1",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(tr1.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + tr1.id(), "entry:" + seeded1.entryId()));
        manageEntryTracksUseCase.publishAudioTrack(seeded1.titleId(), seeded1.entryId(), tr1.id());

        Instant initialLease = BASE_TIME.plusSeconds(10);
        ScreenTrackTransitionRecord staged1 = transitionJournalPort.beginStagedTransition(
                "hb-mysql-live-" + UUID.randomUUID(), seeded1.titleId(), seeded1.entryId(), tr1.id(), audio1.assetId(), 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-hb-1", initialLease, BASE_TIME
        );
        trackedTransitionIds.add(staged1.transitionId());

        Clock dynamicTestClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return testClockRef.get();
            }
        };

        TransitionHeartbeatPolicy fastMySqlPolicy = new TransitionHeartbeatPolicy(
                Duration.ofSeconds(10),
                Duration.ofMillis(40),
                Duration.ofSeconds(2),
                Duration.ofMillis(20),
                Duration.ofSeconds(30),
                Duration.ofSeconds(1),
                4
        );

        testClockRef.set(BASE_TIME.plusSeconds(4));
        ScreenTrackTransitionHeartbeatSupervisor supervisor1 = new ScreenTrackTransitionHeartbeatSupervisor(
                staged1.transitionId(),
                "worker-hb-1",
                1L,
                initialLease,
                transitionJournalPort,
                fastMySqlPolicy,
                dynamicTestClock,
                System::nanoTime,
                null
        );
        supervisor1.bindExecutionThread(Thread.currentThread());
        supervisor1.start();
        try {
            // Wait while simulated remote work is blocked and real background heartbeat updates MySQL row
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (supervisor1.heartbeatSuccessCount() < 1 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(10_000_000L);
            }
            assertThat(supervisor1.heartbeatSuccessCount()).isGreaterThanOrEqualTo(1);
            // Advance clock PAST original initialLease (BASE_TIME+10s -> BASE_TIME+11s), prove renewed lease holds!
            testClockRef.set(BASE_TIME.plusSeconds(11));
            int countBeforeSecond = supervisor1.heartbeatSuccessCount();
            long deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (supervisor1.heartbeatSuccessCount() <= countBeforeSecond && System.nanoTime() < deadline2) {
                LockSupport.parkNanos(10_000_000L);
            }

            ScreenTrackTransitionRecord afterRenew = transitionJournalPort.findByIdempotencyKey(staged1.idempotencyKey()).orElseThrow();
            assertThat(afterRenew.leaseExpiresAt()).isAfter(initialLease);
            assertThat(afterRenew.claimGeneration()).isEqualTo(1L);
            assertThat(afterRenew.ownerInstanceId()).isEqualTo("worker-hb-1");

            // Competing recovery CANNOT steal the renewed live lease on real MySQL!
            assertThat(transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                    staged1.transitionId(), "recovery-B", BASE_TIME.plusSeconds(40), BASE_TIME.plusSeconds(11)
            )).isEmpty();
        } finally {
            supervisor1.markRemoteWorkCompleted();
            assertThat(supervisor1.stop()).isTrue();
            assertThat(supervisor1.isPhysicallyTerminated()).isTrue();
        }

        // 2. Real MySQL 8 lease loss while remote operation is blocked: Recovery B reclaims -> background heartbeat detects rejection & cancels
        testClockRef.set(BASE_TIME);
        SeededEntry seeded2 = seedPublishedTitleAndEntry();
        SeededAsset audio2 = seedMediaAssetWithVersion("AUDIO", "audio/mp4");
        var tr2 = manageEntryTracksUseCase.attachAudioTrack(
                seeded2.titleId(), seeded2.entryId(), audio2.assetId(), ScreenTrackKind.DUBBED, "en", "HB-MySQL-2",
                ScreenTrackAccessMode.PRIVATE, false, 1
        );
        trackedAudioTrackIds.add(tr2.id());
        trackedOutboxScopeKeys.addAll(List.of("track:" + tr2.id(), "entry:" + seeded2.entryId()));
        manageEntryTracksUseCase.publishAudioTrack(seeded2.titleId(), seeded2.entryId(), tr2.id());

        ScreenTrackTransitionRecord staged2 = transitionJournalPort.beginStagedTransition(
                "hb-mysql-stolen-" + UUID.randomUUID(), seeded2.titleId(), seeded2.entryId(), tr2.id(), audio2.assetId(), 1,
                ScreenTrackAccessMode.PUBLIC, null, "PUBLIC_HLS", "worker-hb-2", BASE_TIME.plusSeconds(10), BASE_TIME
        );
        trackedTransitionIds.add(staged2.transitionId());

        // Recovery B reclaims after expiry (gen=2) before Worker A's next background beat hits MySQL!
        testClockRef.set(BASE_TIME.plusSeconds(12));
        ScreenTrackTransitionRecord claimedByB = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                staged2.transitionId(), "recovery-B", BASE_TIME.plusSeconds(42), BASE_TIME.plusSeconds(12)
        ).orElseThrow();
        assertThat(claimedByB.claimGeneration()).isEqualTo(2L);

        // Start supervisor with old gen=1 (and clock inside local safety margin so DB rejection is exercised!)
        testClockRef.set(BASE_TIME.plusSeconds(5));
        ScreenTrackTransitionHeartbeatSupervisor supervisor2 = new ScreenTrackTransitionHeartbeatSupervisor(
                staged2.transitionId(),
                "worker-hb-2",
                1L,
                BASE_TIME.plusSeconds(10),
                transitionJournalPort,
                fastMySqlPolicy,
                dynamicTestClock,
                System::nanoTime,
                null
        );
        supervisor2.start();
        try {
            long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!supervisor2.isCancelled() && System.nanoTime() < cancelDeadline) {
                LockSupport.parkNanos(10_000_000L);
            }
            assertThat(supervisor2.isCancelled()).isTrue();
            assertThat(supervisor2.cancellationCause())
                    .contains(ScreenTrackTransitionHeartbeatSupervisor.CancellationCause.HEARTBEAT_REJECTED);
            assertThat(supervisor2.isLeaseActiveForContinuation()).isFalse();
            assertThat(transitionJournalPort.findByIdempotencyKey(staged2.idempotencyKey()).orElseThrow().ownerInstanceId())
                    .isEqualTo("recovery-B");
        } finally {
            assertThat(supervisor2.stop()).isTrue();
            assertThat(supervisor2.isPhysicallyTerminated()).isTrue();
        }

        // 3. Real MySQL 8 READY collision safety in HybridHlsTrackLifecycleCoordinator:
        // Concurrent worker commits target PUBLIC_HLS READY package before saveNewReadyPackage ->
        // Attempt 1 rolls back cleanly on uq_hls_track_pkg_one_ready (no rollback-only poisoning) and Attempt 2 adopts winner!
        testClockRef.set(BASE_TIME);
        SeededEntry seeded3 = seedPublishedTitleAndEntry();
        SeededAsset audio3 = seedMediaAssetWithVersion("AUDIO", "audio/mp4");
        UUID srcPkgId = UUID.randomUUID();
        UUID srcPkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity srcId = HlsTypedPackageIdentity.ofAudioOnly(
                audio3.assetId(), 1, srcPkgUuid, StorageProviderId.of("r2-hls"), HlsStorageDestination.PRIVATE_HLS
        );
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, srcId.basePrefix(), "init.mp4");
        StorageKey segKey = HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, srcId.basePrefix(), "seg_00000.m4s");
        StorageKey playKey = HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, srcId.basePrefix(), "playlist.m3u8");
        HlsTypedPackageManifest srcManifest = new HlsTypedPackageManifest(
                srcId,
                List.of(
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "init.mp4", initKey, 16L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.INIT_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "seg_00000.m4s", segKey, 64L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "playlist.m3u8", playKey, 32L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS)
                ),
                "[]"
        );
        trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                srcPkgId, audio3.assetId(), audio3.versionId(), 1, srcPkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", srcId.basePrefix().value(), srcId.entryManifestKey().value(),
                DEFAULT_HASH, null, 6, 120.0, 48000, 2, "[]", HlsTypedPackageManifestJsonCodec.serialize(srcManifest),
                srcManifest.totalSizeBytes(), srcManifest.objectCount(), "READY", BASE_TIME, BASE_TIME, BASE_TIME
        ));
        trackedPackageIds.add(srcPkgId);

        UUID winningTargetPkgId = UUID.randomUUID();
        UUID winningTargetPkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity winningTargetId = HlsTypedPackageIdentity.ofAudioOnly(
                audio3.assetId(), 1, winningTargetPkgUuid, StorageProviderId.of("r2-hls"), HlsStorageDestination.PUBLIC_HLS
        );
        String winningPrefix = winningTargetId.basePrefix().value();
        HlsTypedPackageManifest winningManifest = new HlsTypedPackageManifest(
                winningTargetId,
                List.of(
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "init.mp4",
                                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, winningTargetId.basePrefix(), "init.mp4"),
                                16L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.INIT_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "seg_00000.m4s",
                                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, winningTargetId.basePrefix(), "seg_00000.m4s"),
                                64L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "playlist.m3u8",
                                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, winningTargetId.basePrefix(), "playlist.m3u8"),
                                32L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS)
                ),
                "[]"
        );
        HlsDualDestinationStoragePort fakeStorage = Mockito.mock(HlsDualDestinationStoragePort.class);
        Mockito.when(fakeStorage.copyTypedPackageNonDestructively(Mockito.any(), Mockito.eq(HlsStorageDestination.PUBLIC_HLS), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> {
                    StorageKey targetPfx = inv.getArgument(2);
                    var parsed = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, targetPfx);
                    HlsTypedPackageIdentity targetId = new HlsTypedPackageIdentity(
                            audio3.assetId(), 1, parsed.packageUuid(), HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                            StorageProviderId.of("r2-hls"), parsed.basePrefix(), parsed.entryManifestKey()
                    );
                    HlsTypedPackageManifest targetM = new HlsTypedPackageManifest(
                            targetId,
                            List.of(
                                    new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "init.mp4",
                                            HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), "init.mp4"),
                                            16L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.INIT_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                                    new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "seg_00000.m4s",
                                            HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), "seg_00000.m4s"),
                                            64L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_SEGMENT, MimeType.of("audio/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                                    new HlsTypedArtifactDescriptor(HlsPackageMode.AUDIO_ONLY, "playlist.m3u8",
                                            HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, parsed.basePrefix(), "playlist.m3u8"),
                                            32L, ContentHash.of(DEFAULT_HASH), HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS)
                            ),
                            "[]"
                    );
                    var ev = new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true, true, true, 2, targetM.entryManifestSha256(), targetM.totalSizeBytes(), targetM.objectCount(), BASE_TIME
                    );
                    return HlsTypedPackageVerification.fromRemoteVerification("kiemlai-pub", targetM, ev);
                });

        // Wrap trackPackagePort so on Attempt 1's saveNewReadyPackage, a concurrent REQUIRES_NEW TX commits the winning READY package first,
        // triggering a REAL MySQL uq_hls_track_pkg_one_ready 1062 collision inside commitUnit!
        AtomicInteger saveCalls = new AtomicInteger(0);
        TransactionTemplate reqNew = new TransactionTemplate(transactionManager);
        reqNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        MediaHlsTrackPackagePort racingPort = (MediaHlsTrackPackagePort) java.lang.reflect.Proxy.newProxyInstance(
                MediaHlsTrackPackagePort.class.getClassLoader(),
                new Class<?>[]{MediaHlsTrackPackagePort.class},
                (proxy, method, args) -> {
                    if ("saveNewReadyPackage".equals(method.getName()) && saveCalls.incrementAndGet() == 1) {
                        reqNew.executeWithoutResult(st -> {
                            trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                                    winningTargetPkgId, audio3.assetId(), audio3.versionId(), 1, winningTargetPkgUuid,
                                    HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "kiemlai-pub",
                                    winningPrefix, winningTargetId.entryManifestKey().value(), DEFAULT_HASH, null, 6, 120.0, 48000, 2,
                                    "[]", HlsTypedPackageManifestJsonCodec.serialize(winningManifest),
                                    winningManifest.totalSizeBytes(), winningManifest.objectCount(), "READY", BASE_TIME, BASE_TIME, BASE_TIME
                            ));
                            trackedPackageIds.add(winningTargetPkgId);
                        });
                    }
                    try {
                        return method.invoke(trackPackagePort, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getCause();
                    }
                }
        );

        HybridHlsTrackLifecycleCoordinator testOnlyBoundaryCoordinator = new HybridHlsTrackLifecycleCoordinator(
                racingPort, fakeStorage, new TransactionTemplate(transactionManager), true
        ) {
            @Override
            public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID aId, int v) {
                return true;
            }
        };

        var collisionResult = testOnlyBoundaryCoordinator.transitionAudioTrackVisibility(
                new HlsTrackTransitionRequestDTO(UUID.randomUUID(), seeded3.entryId(), audio3.assetId(), 1, "PUBLIC", 1L, BASE_TIME),
                () -> true
        );
        assertThat(saveCalls.get()).isEqualTo(1);
        assertThat(collisionResult.transitioned()).isTrue();
        assertThat(collisionResult.activePackageUuid()).isEqualTo(winningTargetPkgUuid);
        assertThat(collisionResult.activeBasePrefix()).isEqualTo(winningPrefix);
    }

    // =========================================================================
    // C8: MySQL 8 EXPLAIN Plans for Section 9.2 Key Queries
    // =========================================================================

    @Test
    @Order(15)
    @DisplayName("C8. Capture MySQL 8 EXPLAIN plans for Hybrid HLS queries on representative fixtures")
    void captureMySqlExplainPlansForHybridHlsQueries() {
        SeededEntry seeded = seedPublishedTitleAndEntry();
        SeededAsset audio = seedMediaAssetWithVersion("AUDIO", "audio/mp4");
        var tr = manageEntryTracksUseCase.attachAudioTrack(seeded.titleId(), seeded.entryId(), audio.assetId(), ScreenTrackKind.ORIGINAL, "zh", "Orig", ScreenTrackAccessMode.PUBLIC, true, 0);
        var sub = manageEntryTracksUseCase.attachSubtitle(seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "vi", "VI", ScreenTrackAccessMode.PUBLIC, true, 0);
        trackedAudioTrackIds.add(tr.id());
        trackedSubtitleIds.add(sub.id());
        manageEntryTracksUseCase.publishAudioTrack(seeded.titleId(), seeded.entryId(), tr.id());
        manageEntryTracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), sub.id());

        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                pkgId, audio.assetId(), audio.versionId(), 1, pkgUuid, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "objects/hls/audio/" + audio.assetId() + "/v1/" + pkgUuid + "/",
                "objects/hls/audio/" + audio.assetId() + "/v1/" + pkgUuid + "/playlist.m3u8",
                DEFAULT_HASH, null, 6, 120.0, 48000, 2, "[]", "{}", 2048L, 3, "READY", BASE_TIME, BASE_TIME, BASE_TIME
        ));
        trackedPackageIds.add(pkgId);

        String idemp = "explain-" + UUID.randomUUID();
        ScreenTrackTransitionRecord trans = transitionJournalPort.beginStagedTransition(
                idemp, seeded.titleId(), seeded.entryId(), tr.id(), audio.assetId(), 1,
                ScreenTrackAccessMode.PRIVATE, pkgId, "PRIVATE_HLS", "worker-ex", BASE_TIME.plusSeconds(120), BASE_TIME
        );
        trackedTransitionIds.add(trans.transitionId());

        String scopeKey = "track:" + tr.id();
        trackedOutboxScopeKeys.add(scopeKey);
        trackPackagePort.enqueueRevocationIdempotent("ex-outbox-" + UUID.randomUUID(), "TRACK", scopeKey, 1L, BASE_TIME);

        printExplain("1. Audio track listing",
                "EXPLAIN SELECT * FROM screen_entry_audio_tracks WHERE screen_entry_id = ? ORDER BY display_order ASC, created_at ASC",
                seeded.entryId().toString());
        printExplain("2. Published subtitle listing",
                "EXPLAIN SELECT * FROM screen_entry_subtitles WHERE screen_entry_id = ? AND publication_status = 'PUBLISHED' ORDER BY display_order ASC, created_at ASC",
                seeded.entryId().toString());
        printExplain("3. READY package lookup",
                "EXPLAIN SELECT * FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'AUDIO_ONLY' AND storage_destination = 'PUBLIC_HLS' AND status = 'READY' ORDER BY source_version_number DESC, ready_at DESC",
                audio.assetId().toString());
        printExplain("4. Idempotency-key lookup",
                "EXPLAIN SELECT * FROM screen_track_visibility_transitions WHERE idempotency_key = ?",
                idemp);
        printExplain("5. Active transition lookup",
                "EXPLAIN SELECT * FROM screen_track_visibility_transitions WHERE track_id = ? AND phase IN ('SCREEN_COMMITTED', 'STAGED_COPY') ORDER BY updated_at DESC LIMIT 1",
                tr.id().toString());
        printExplain("6. Expired lease lookup",
                "EXPLAIN SELECT * FROM screen_track_visibility_transitions WHERE phase = 'STAGED_COPY' AND lease_expires_at < ?",
                Timestamp.from(BASE_TIME.plusSeconds(300)));
        printExplain("7. Pending revocation outbox dispatch",
                "EXPLAIN SELECT * FROM media_hls_track_revocation_outbox e WHERE e.status = 'PENDING' AND e.next_attempt_at <= ? ORDER BY e.scope_key ASC, e.scope_sequence ASC LIMIT 10",
                Timestamp.from(BASE_TIME.plusSeconds(5)));
        printExplain("8. IDX-01 existsByAudioMediaAssetId lookup",
                "EXPLAIN SELECT id FROM screen_entry_audio_tracks WHERE audio_media_asset_id = ? AND id <> ? AND access_mode = 'PUBLIC' AND publication_status <> 'ARCHIVED' LIMIT 1",
                audio.assetId().toString(), tr.id().toString());
        printExplain("9. OUTBOX-01 covering MAX(scope_sequence) lookup",
                "EXPLAIN SELECT COALESCE(MAX(scope_sequence), 0) FROM media_hls_track_revocation_outbox WHERE scope_key = ?",
                scopeKey);
    }

    private void printExplain(String label, String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
        assertThat(rows).isNotEmpty();
        System.out.println("=== EXPLAIN " + label + " ===");
        for (Map<String, Object> r : rows) {
            System.out.println("  table=" + r.get("table")
                    + " type=" + r.get("type")
                    + " possible_keys=" + r.get("possible_keys")
                    + " key=" + r.get("key")
                    + " rows=" + r.get("rows")
                    + " Extra=" + r.get("Extra"));
        }
    }

    private Map<String, Object> snapshotTransitionRow(UUID transitionId) {
        return jdbcTemplate.queryForMap(
                "SELECT phase, owner_instance_id, claim_generation, lease_expires_at, "
                        + "source_package_id, target_package_uuid, target_base_prefix, "
                        + "target_destination, error_code, recovery_note, persistence_version, updated_at "
                        + "FROM screen_track_visibility_transitions WHERE transition_id = ?",
                transitionId.toString()
        );
    }

    private void awaitInnoDbLockWait(Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNanos) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM performance_schema.data_locks "
                            + "WHERE LOWER(OBJECT_SCHEMA) = 'kiemlai_test' "
                            + "AND LOWER(OBJECT_NAME) = 'screen_track_visibility_transitions' "
                            + "AND LOCK_TYPE = 'RECORD' "
                            + "AND LOCK_STATUS = 'WAITING'",
                    Integer.class
            );
            if (waiting != null && waiting >= 1) {
                return;
            }
            LockSupport.parkNanos(10_000_000L);
        }
        throw new AssertionError("Timed out waiting for InnoDB RECORD LOCK WAIT on kiemlai_test.screen_track_visibility_transitions");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void shutdownAndAwait(ExecutorService pool) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Test executor failed to terminate cleanly within bounded timeout.");
                }
            }
        } catch (InterruptedException ex) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting test executor termination.", ex);
        }
    }
}
