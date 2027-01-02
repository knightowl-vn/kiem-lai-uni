package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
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
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Non-destructive real MySQL 8 InnoDB concurrency and persistence integration tests for Screen subtitles
 * (MS08-HI-CLOSURE-AND-WEBVTT-FORMATTER01 + CORRECTIVE01 — IMP-02..05, R2, R3).
 *
 * <p><strong>Scope boundary:</strong> Exercises real MySQL 8 InnoDB persistence, Flyway V107 schema,
 * real Spring {@link PlatformTransactionManager} commit/rollback synchronization, and real JPA locking
 * reads ({@code screen_titles}, {@code screen_entries}, {@code screen_entry_subtitles}). Media binary
 * upload and deletion are represented by a recording {@link ScreenTrackMediaContractPort} test stub so
 * zero live R2/B2 storage mutations occur; real Media reference-check enforcement is separately verified
 * in unit tests against {@code ScreenTrackMediaContractAdapter} and {@code DeleteMediaAssetUseCase}.
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
 * Cleans up ONLY test-owned UUID fixtures in strict FK-safe order.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@EntityScan(basePackages = {
        "com.universe.screen.infrastructure.persistence"
})
@EnableJpaRepositories(basePackages = {
        "com.universe.screen.infrastructure.persistence"
})
@Import({
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenEntrySubtitlePersistenceAdapter.class,
        ScreenSubtitleMySQLConcurrencyIntegrationTest.TestConfig.class
})
@DisplayName("MS08 Subtitle Real MySQL 8 InnoDB Concurrency & Lifecycle Integration (kiemlai_test)")
class ScreenSubtitleMySQLConcurrencyIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-10T04:00:00Z");
    private static final byte[] VALID_VTT = """
            WEBVTT

            00:00:01.000 --> 00:00:04.000
            Trần Bình An bước vào Ly Châu.
            """.getBytes(StandardCharsets.UTF_8);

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
    private ScreenTitleRepositoryPort titleRepository;

    @Autowired
    private ScreenEntryRepositoryPort entryRepository;

    @Autowired
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;

    @Autowired
    private ManageScreenEntryTracksUseCase tracksUseCase;

    @Autowired
    private RecordingStubTrackMediaPort stubTrackMediaPort;

    private final Set<UUID> ownedTitleIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<UUID> ownedEntryIds = Collections.synchronizedSet(new LinkedHashSet<>());

    @BeforeEach
    void verifyAuthorizedTarget() throws Exception {
        stubTrackMediaPort.reset();
        try (java.sql.Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanUpTestOwnedFixtures() {
        stubTrackMediaPort.reset();
        List<UUID> entries = new ArrayList<>(ownedEntryIds);
        for (UUID entryId : entries) {
            jdbcTemplate.update("DELETE FROM screen_entry_subtitles WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entryId.toString());
        }
        List<UUID> titles = new ArrayList<>(ownedTitleIds);
        for (UUID titleId : titles) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }
        ownedEntryIds.clear();
        ownedTitleIds.clear();
    }

    private SeededEntry seedPublishedEntry() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        ownedTitleIds.add(titleId);
        ownedEntryIds.add(entryId);

        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "sub-test-" + titleId.toString().substring(0, 8), "Kiếm Lai Sub Test",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        title.publish(T0);
        titleRepository.save(title);

        ScreenEntry entry = ScreenEntry.createDraft(
                entryId, titleId, "tap-1-" + entryId.toString().substring(0, 8),
                ScreenEntryType.EPISODE, 1, "Tập 1", null, videoId, null, 1500L, T0
        );
        entry.publish(T0);
        entryRepository.save(entry);
        return new SeededEntry(titleId, entryId, entry.getPublishedAt());
    }

    @Test
    @Order(1)
    @DisplayName("S1. 2-TX InnoDB concurrency: competing same-language attachments yield strictly 1 active track, and archiving allows re-attach")
    void twoTxConcurrentSameLanguageAttachmentEnforcesSingleActiveTrack() throws Exception {
        SeededEntry seeded = seedPublishedEntry();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String lang = (i == 0) ? "vi" : "VI";
                final String label = "Tiếng Việt " + (i + 1);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(10, TimeUnit.SECONDS);
                        tracksUseCase.attachSubtitle(
                                seeded.titleId(), seeded.entryId(), UUID.randomUUID(),
                                lang, label, ScreenTrackAccessMode.PUBLIC, false, 0
                        );
                        successes.incrementAndGet();
                    } catch (ScreenTrackConcurrentModificationException ex) {
                        conflicts.incrementAndGet();
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpected).isEmpty();
        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);

        List<ScreenEntrySubtitle> subs = subtitleRepository.findByScreenEntryId(seeded.entryId());
        assertThat(subs).hasSize(1);
        assertThat(subs.get(0).getLanguageCode()).isEqualTo("vi");

        // Archiving the active "vi" subtitle allows attaching a new "vi" subtitle cleanly
        tracksUseCase.archiveSubtitle(seeded.titleId(), seeded.entryId(), subs.get(0).getId());
        ScreenEntrySubtitleDTO reattached = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(),
                "vi", "Tiếng Việt Mới", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        assertThat(reattached.languageCode()).isEqualTo("vi");
        assertThat(reattached.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.DRAFT);
    }

    @Test
    @Order(2)
    @DisplayName("S2. 2-TX InnoDB concurrency: competing default switches end with strictly 1 default subtitle and zero deadlocks")
    void twoTxConcurrentDefaultSwitchLeavesExactlyOneDefault() throws Exception {
        SeededEntry seeded = seedPublishedEntry();

        ScreenEntrySubtitleDTO vi = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        ScreenEntrySubtitleDTO en = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "en", "English", ScreenTrackAccessMode.PUBLIC, false, 1
        );
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), vi.id());
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), en.id());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        try {
            Future<?> f1 = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(10, TimeUnit.SECONDS);
                    tracksUseCase.updateSubtitlePresentation(seeded.titleId(), seeded.entryId(), vi.id(), "Tiếng Việt", true, 0);
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            Future<?> f2 = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(10, TimeUnit.SECONDS);
                    tracksUseCase.updateSubtitlePresentation(seeded.titleId(), seeded.entryId(), en.id(), "English", true, 1);
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors).isEmpty();
        Integer defaultCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM screen_entry_subtitles WHERE screen_entry_id = ? AND is_default = 1",
                Integer.class,
                seeded.entryId().toString()
        );
        assertThat(defaultCount).isEqualTo(1);
    }

    @Test
    @Order(3)
    @DisplayName("S3. 2-TX stale replaceSubtitleFile race: strictly 1 succeeds, 1 rejects with 409 conflict (IMP-02)")
    void twoTxConcurrentStaleReplaceRejectsLoserWithConflict() throws Exception {
        SeededEntry seeded = seedPublishedEntry();
        UUID initialAssetId = UUID.randomUUID();
        ScreenEntrySubtitleDTO sub = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), initialAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), sub.id());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String fname = "vi-edit-" + i + ".vtt";
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(10, TimeUnit.SECONDS);
                        tracksUseCase.replaceSubtitleFile(
                                seeded.titleId(), seeded.entryId(), sub.id(),
                                new ByteArrayInputStream(VALID_VTT), VALID_VTT.length,
                                "text/vtt", fname, initialAssetId
                        );
                        wins.incrementAndGet();
                    } catch (ScreenTrackConcurrentModificationException ex) {
                        conflicts.incrementAndGet();
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpected).isEmpty();
        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);

        ScreenEntrySubtitle reloaded = subtitleRepository.findById(sub.id()).orElseThrow();
        assertThat(reloaded.getSubtitleMediaAssetId()).isNotEqualTo(initialAssetId);
        assertThat(reloaded.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
    }

    @Test
    @Order(4)
    @DisplayName("S4. Deterministic subtitle ordering and preservation of screen_entries.published_at across subtitle lifecycle")
    void deterministicOrderingAndEntryPublishedAtPreservation() {
        SeededEntry seeded = seedPublishedEntry();

        ScreenEntrySubtitleDTO zh = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "zh", "中文", ScreenTrackAccessMode.PUBLIC, false, 20
        );
        ScreenEntrySubtitleDTO vi = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 5
        );
        ScreenEntrySubtitleDTO en = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), UUID.randomUUID(), "en", "English", ScreenTrackAccessMode.PUBLIC, false, 10
        );

        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), vi.id());
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), en.id());
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), zh.id());

        List<ScreenEntrySubtitle> ordered = subtitleRepository.findByScreenEntryId(seeded.entryId());
        assertThat(ordered).extracting(ScreenEntrySubtitle::getLanguageCode)
                .containsExactly("vi", "en", "zh");

        // Entry publishedAt must remain completely unchanged by subtitle mutations
        ScreenEntry reloadedEntry = entryRepository.findById(seeded.entryId()).orElseThrow();
        assertThat(reloadedEntry.getPublishedAt()).isEqualTo(seeded.publishedAt());
    }

    @Test
    @Order(5)
    @DisplayName("S5 (R2/R3). Deterministic 2-TX competing replacements WITHOUT explicit expectedCurrentMediaAssetId: strictly 1 wins, 1 stale conflict, 1 loser compensated, winner/video/publishedAt untouched")
    void twoTxConcurrentReplacementsWithoutClientExpectationFenceStalePreliminaryAsset() throws Exception {
        SeededEntry seeded = seedPublishedEntry();
        UUID originalVideoAssetId = entryRepository.findById(seeded.entryId()).orElseThrow().getVideoMediaAssetId();
        UUID initialAssetId = UUID.randomUUID();
        ScreenEntrySubtitleDTO sub = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), initialAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), sub.id());
        stubTrackMediaPort.reset();

        // Bounded test-only barrier in the upload stub guarantees both callers capture the SAME
        // preliminary initialAssetId BEFORE either caller enters swapSubtitleAssetInTx().
        stubTrackMediaPort.armUploadBarrier(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String fname = "no-expect-" + i + ".vtt";
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                        // Deliberately omit expectedCurrentMediaAssetId (7-arg overload)
                        tracksUseCase.replaceSubtitleFile(
                                seeded.titleId(), seeded.entryId(), sub.id(),
                                new ByteArrayInputStream(VALID_VTT), VALID_VTT.length,
                                "text/vtt", fname
                        );
                        wins.incrementAndGet();
                    } catch (ScreenTrackConcurrentModificationException ex) {
                        conflicts.incrementAndGet();
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            stubTrackMediaPort.clearUploadBarrier();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(unexpected).isEmpty();
        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);

        List<UUID> uploadedAssetIds = stubTrackMediaPort.uploadedAssetIds();
        assertThat(uploadedAssetIds).hasSize(2);

        ScreenEntrySubtitle reloadedSub = subtitleRepository.findById(sub.id()).orElseThrow();
        UUID winningAssetId = reloadedSub.getSubtitleMediaAssetId();
        assertThat(winningAssetId).isIn(uploadedAssetIds);
        assertThat(winningAssetId).isNotEqualTo(initialAssetId);
        assertThat(reloadedSub.getPublicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);

        UUID losingAssetId = uploadedAssetIds.stream()
                .filter(id -> !id.equals(winningAssetId))
                .findFirst()
                .orElseThrow();
        // Exactly one compensation strictly for the failed newly allocated asset; winning asset never compensated
        assertThat(stubTrackMediaPort.compensatedAssetIds()).containsExactly(losingAssetId);
        assertThat(stubTrackMediaPort.compensatedAssetIds()).doesNotContain(winningAssetId);

        ScreenEntry reloadedEntry = entryRepository.findById(seeded.entryId()).orElseThrow();
        assertThat(reloadedEntry.getVideoMediaAssetId()).isEqualTo(originalVideoAssetId);
        assertThat(reloadedEntry.getPublishedAt()).isEqualTo(seeded.publishedAt());
    }

    @Test
    @Order(6)
    @DisplayName("S6. Sequential replacements WITHOUT explicit expectedCurrentMediaAssetId both succeed cleanly with zero compensations")
    void sequentialReplacementsWithoutClientExpectationBothSucceedWithZeroCompensations() {
        SeededEntry seeded = seedPublishedEntry();
        UUID originalVideoAssetId = entryRepository.findById(seeded.entryId()).orElseThrow().getVideoMediaAssetId();
        UUID initialAssetId = UUID.randomUUID();
        ScreenEntrySubtitleDTO sub = tracksUseCase.attachSubtitle(
                seeded.titleId(), seeded.entryId(), initialAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0
        );
        tracksUseCase.publishSubtitle(seeded.titleId(), seeded.entryId(), sub.id());
        stubTrackMediaPort.reset();

        ScreenEntrySubtitleDTO first = tracksUseCase.replaceSubtitleFile(
                seeded.titleId(), seeded.entryId(), sub.id(),
                new ByteArrayInputStream(VALID_VTT), VALID_VTT.length,
                "text/vtt", "seq-1.vtt"
        );
        ScreenEntrySubtitleDTO second = tracksUseCase.replaceSubtitleFile(
                seeded.titleId(), seeded.entryId(), sub.id(),
                new ByteArrayInputStream(VALID_VTT), VALID_VTT.length,
                "text/vtt", "seq-2.vtt"
        );

        assertThat(first.subtitleMediaAssetId()).isNotEqualTo(initialAssetId);
        assertThat(second.subtitleMediaAssetId()).isNotEqualTo(first.subtitleMediaAssetId());
        assertThat(second.publicationStatus()).isEqualTo(ScreenTrackPublicationStatus.PUBLISHED);
        assertThat(stubTrackMediaPort.compensatedAssetIds()).isEmpty();

        ScreenEntrySubtitle reloadedSub = subtitleRepository.findById(sub.id()).orElseThrow();
        assertThat(reloadedSub.getSubtitleMediaAssetId()).isEqualTo(second.subtitleMediaAssetId());
        ScreenEntry reloadedEntry = entryRepository.findById(seeded.entryId()).orElseThrow();
        assertThat(reloadedEntry.getVideoMediaAssetId()).isEqualTo(originalVideoAssetId);
        assertThat(reloadedEntry.getPublishedAt()).isEqualTo(seeded.publishedAt());
    }

    private record SeededEntry(UUID titleId, UUID entryId, Instant publishedAt) {
    }

    static class RecordingStubTrackMediaPort implements ScreenTrackMediaContractPort {
        private static final long BARRIER_TIMEOUT_SECONDS = 10L;

        private final List<UUID> uploaded = Collections.synchronizedList(new ArrayList<>());
        private final List<UUID> compensated = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<CyclicBarrier> uploadBarrier = new AtomicReference<>();

        void armUploadBarrier(int parties) {
            uploadBarrier.set(new CyclicBarrier(parties));
        }

        void clearUploadBarrier() {
            CyclicBarrier previous = uploadBarrier.getAndSet(null);
            if (previous != null) {
                previous.reset();
            }
        }

        void reset() {
            clearUploadBarrier();
            uploaded.clear();
            compensated.clear();
        }

        List<UUID> uploadedAssetIds() {
            return List.copyOf(uploaded);
        }

        List<UUID> compensatedAssetIds() {
            return List.copyOf(compensated);
        }

        @Override
        public ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId) {
            return new ScreenTrackAssetSnapshot(audioMediaAssetId, 1, "audio/mp4", null, "ACTIVE");
        }

        @Override
        public ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId) {
            return new ScreenTrackAssetSnapshot(subtitleMediaAssetId, 1, "text/vtt", null, "ACTIVE");
        }

        @Override
        public UUID uploadWebVttSubtitleAsset(
                InputStream content, long sizeBytes, String originalFilename, ScreenTrackAccessMode accessMode, UUID entryId
        ) {
            UUID assetId = UUID.randomUUID();
            uploaded.add(assetId);
            return assetId;
        }

        @Override
        public UploadedSubtitleAsset uploadWebVttSubtitleAssetWithOwnership(
                InputStream content, long sizeBytes, String originalFilename, ScreenTrackAccessMode accessMode, UUID entryId
        ) {
            UUID assetId = uploadWebVttSubtitleAsset(content, sizeBytes, originalFilename, accessMode, entryId);
            CyclicBarrier barrier = uploadBarrier.get();
            if (barrier != null) {
                try {
                    barrier.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while synchronizing competing subtitle uploads.", ex);
                } catch (BrokenBarrierException | TimeoutException ex) {
                    throw new IllegalStateException("Timed out waiting for competing subtitle upload rendezvous.", ex);
                }
            }
            return UploadedSubtitleAsset.newlyAllocated(assetId);
        }

        @Override
        public boolean tryCompensateUnreferencedSubtitleAsset(UUID subtitleMediaAssetId) {
            compensated.add(subtitleMediaAssetId);
            return true;
        }
    }

    @TestConfiguration
    static class TestConfig {

        @Bean
        RecordingStubTrackMediaPort stubTrackMediaPort() {
            return new RecordingStubTrackMediaPort();
        }

        @Bean
        ScreenHlsTrackTransitionPort stubTransitionPort() {
            return org.mockito.Mockito.mock(ScreenHlsTrackTransitionPort.class);
        }

        @Bean
        ManageScreenEntryTracksUseCase manageScreenEntryTracksUseCase(
                ScreenTitleRepositoryPort titleRepository,
                ScreenEntryRepositoryPort entryRepository,
                ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
                ScreenEntrySubtitleRepositoryPort subtitleRepository,
                ScreenTrackMediaContractPort trackMediaContractPort,
                ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
                PlatformTransactionManager transactionManager
        ) {
            return new ManageScreenEntryTracksUseCase(
                    titleRepository,
                    entryRepository,
                    audioTrackRepository,
                    subtitleRepository,
                    trackMediaContractPort,
                    hlsTrackTransitionPort,
                    transactionManager
            );
        }
    }
}
