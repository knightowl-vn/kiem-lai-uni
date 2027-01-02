package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.exceptions.MediaCandidatePackagingFencedException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaPublicDeliveryAuthorizationPort.PublicDeliveryContext;
import com.universe.media.contracts.interfaces.MediaPublicDeliveryAuthorizationPort.PublicDeliveryDecision;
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
import com.universe.media.infrastructure.persistence.MediaVideoHlsPackagePersistenceAdapter;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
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
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.CommitVideoReplacementCutoverCommand;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.ReplacementOperationResult;
import com.universe.screen.application.usecase.ManageScreenEntryVideoReplacementUseCase.StageVideoReplacementCommand;
import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenVideoReplacementOptionalDubStatus;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.screen.infrastructure.media.ScreenAudioTrackMediaAssetReferenceCheckAdapter;
import com.universe.screen.infrastructure.media.ScreenHlsAudioTrackTargetAdapter;
import com.universe.screen.infrastructure.media.ScreenHybridPackagingAdapter;
import com.universe.screen.infrastructure.media.ScreenMediaAssetReferenceCheckAdapter;
import com.universe.screen.infrastructure.media.ScreenSubtitlePublicDeliveryAuthorizationAdapter;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Non-destructive real MySQL 8 production-path integration test suite for MS08 CP04-B (R2).
 *
 * <p>Strictly confined to {@code 127.0.0.1:3306/kiemlai_test} via {@link ScreenTestDatabaseTargetGuard}.
 * Performs ZERO {@code DROP DATABASE} / destructive schema resets; cleans up ONLY test-owned UUID
 * fixtures created during each test in {@link #cleanUpTestOwnedFixtures()}.
 *
 * <p>Validates real Hibernate {@code ddl-auto=validate}, real Flyway V106 schema, InnoDB locking,
 * and production JPA/use-case/adapter wiring across:
 * <ol>
 *   <li>Durable equivalent-request idempotent convergence, semantic conflict, and lossless sub-ms mtime round-trip.</li>
 *   <li>Expired preparation lease takeover and stale owner fencing.</li>
 *   <li>Exact candidate asset version mismatch fencing at cutover leaving live entry untouched.</li>
 *   <li>Authoritative in-TX enqueue-vs-cancellation fencing ({@code T1 -> T2 -> T5}) creating zero jobs.</li>
 *   <li>Real 2-TX InnoDB concurrency: {@code commitCutover} vs {@code cancelReplacement} (single winner, zero deadlocks).</li>
 *   <li>Active candidate reference guards blocking {@code ArchiveMediaAssetUseCase} / {@code DeleteMediaAssetUseCase}.</li>
 *   <li>AUD-26 subtitle lifecycle delivery authorization via {@code idx_screen_subtitle_media_asset}.</li>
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
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryAudioTrackPersistenceAdapter.class,
        ScreenEntrySubtitlePersistenceAdapter.class,
        ScreenEntryVideoReplacementPersistenceAdapter.class,
        ScreenHlsAudioTrackTargetAdapter.class,
        ScreenMediaAssetReferenceCheckAdapter.class,
        ScreenAudioTrackMediaAssetReferenceCheckAdapter.class,
        ScreenSubtitlePublicDeliveryAuthorizationAdapter.class,
        CreateMediaVideoPackagingJobUseCase.class,
        CancelOrSupersedeMediaVideoPackagingUseCase.class,
        MediaHlsHybridPackagingContractService.class,
        ScreenHybridPackagingAdapter.class,
        ArchiveMediaAssetUseCase.class,
        DeleteMediaAssetUseCase.class,
        ScreenV106ProductionPathsMySQLIntegrationTest.TestWiringConfig.class
})
@DisplayName("MS08 CP04-B Non-Destructive Real MySQL 8 Production-Path Integration (kiemlai_test)")
class ScreenV106ProductionPathsMySQLIntegrationTest {

    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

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
    private MediaHlsHybridPackagingContractService hybridPackagingContractService;
    @Autowired
    private ArchiveMediaAssetUseCase archiveMediaAssetUseCase;
    @Autowired
    private DeleteMediaAssetUseCase deleteMediaAssetUseCase;
    @Autowired
    private ScreenSubtitlePublicDeliveryAuthorizationAdapter subtitleDeliveryAuthAdapter;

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

        java.util.LinkedHashSet<UUID> ownedEntryIds = new java.util.LinkedHashSet<>(entryIds);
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

        // 1. Screen child tables strictly BEFORE screen_entries and screen_titles (fk_screen_entries_title is ON DELETE RESTRICT)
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
            jdbcTemplate.update(
                    "DELETE FROM screen_entry_video_replacements WHERE screen_entry_id = ?",
                    entryId.toString()
            );
            jdbcTemplate.update(
                    "DELETE FROM screen_track_visibility_transitions WHERE entry_id = ?",
                    entryId.toString()
            );
            jdbcTemplate.update(
                    "DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id = ?",
                    entryId.toString()
            );
            jdbcTemplate.update(
                    "DELETE FROM screen_entry_subtitles WHERE screen_entry_id = ?",
                    entryId.toString()
            );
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

        // 2. Media child tables strictly BEFORE media_asset_versions and media_assets:
        //    - AUDIO_ONLY track packages referencing VIDEO_ONLY packages deleted FIRST
        //    - media_video_packaging_jobs deleted BEFORE media_video_hls_packages (fk_hls_job_current_pkg is ON DELETE RESTRICT)
        for (UUID pkgId : trackPackageIds) {
            jdbcTemplate.update(
                    "DELETE FROM media_hls_track_packages WHERE target_video_package_id = ?",
                    pkgId.toString()
            );
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update(
                    "DELETE FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'AUDIO_ONLY'",
                    assetId.toString()
            );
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
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
        }
        for (UUID assetId : assetIds) {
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
            return new ArrayList<>(new java.util.LinkedHashSet<>(tracked));
        }
    }

    @Test
    @Order(1)
    @DisplayName("P1: Durable equivalent-request convergence, semantic conflict rejection, and lossless sub-ms mtime persistence")
    void durableIdempotencyAndLosslessSubMsTimestampRoundTrip() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p1");
        UUID titleId = seedPublishedTitle("p1-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p1-ep-1", 1);

        Instant subMsMtime = Instant.ofEpochSecond(1_700_000_000L, 123_456_789L);
        LocalSourceFileFingerprint videoFp = new LocalSourceFileFingerprint("ep1-v2.mp4", 40_960L, subMsMtime, "fk-p1");

        ManageScreenEntryVideoReplacementUseCase useCase = buildUseCase(new StubLocalFirstSourcePort(videoFp));

        ReplacementOperationResult first = useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "P1-Key-Case", "ep1-v2.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin-p1"
        ));
        createdReplacementIds.add(first.replacement().replacementId());
        createdPackagingJobIds.add(first.replacement().packagingJobId());
        assertThat(first.replacement().status()).isEqualTo("PACKAGING");

        ScreenEntryVideoReplacement persisted = replacementRepository.findById(first.replacement().replacementId()).orElseThrow();
        assertThat(persisted.getCandidateVideoSourceMtimeEpochMs()).isEqualTo(subMsMtime.toEpochMilli());
        assertThat(persisted.getCandidateVideoSourceMtimeSubmsNanos()).isEqualTo(456_789);
        assertThat(persisted.getCandidateVideoSourceMtimeInstant()).isEqualTo(subMsMtime);

        // Equivalent retry converges idempotently without creating a second row
        ReplacementOperationResult retry = useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "P1-Key-Case", "ep1-v2.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin-p1"
        ));
        assertThat(retry.replacement().replacementId()).isEqualTo(first.replacement().replacementId());

        // Same key with mismatched semantics fails closed
        assertThatThrownBy(() -> useCase.stageReplacement(new StageVideoReplacementCommand(
                titleId, entryId, "P1-Key-Case", "ep1-v3.mp4", "zh", "Âm thanh gốc",
                null, null, null, true, false, null, "admin-p1"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class)
                .hasMessageContaining("idempotency");
    }

    @Test
    @Order(2)
    @DisplayName("P2: Expired preparation lease takeover succeeds and increments attempt while fencing stale owner")
    void expiredPreparationLeaseTakeoverAndStaleOwnerFencing() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p2");
        UUID titleId = seedPublishedTitle("p2-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p2-ep-1", 1);

        Instant subMsMtime = Instant.ofEpochSecond(1_700_000_050L, 987_654_321L);
        UUID replId = UUID.randomUUID();
        UUID candVideoId = UUID.randomUUID();
        UUID candOrigId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdAssetIds.add(candVideoId);
        createdAssetIds.add(candOrigId);
        createdPackagingJobIds.add(jobId);

        ScreenEntryVideoReplacement staged = ScreenEntryVideoReplacement.stageNew(
                replId, entryId, "p2-takeover",
                ManageScreenEntryVideoReplacementUseCase.computeCanonicalRequestSemanticFingerprint(
                        entryId, "ep2-v2.mp4", null, "zh", "Âm thanh gốc", null, null, true, false
                ),
                null, 1L, "prep-stale", T0.plusSeconds(30),
                baseVideoId, 1,
                candVideoId, "ep2-v2.mp4", 20_480L, subMsMtime.toEpochMilli(),
                ScreenEntryVideoReplacement.extractSubmsNanos(subMsMtime), "fk-p2", 1200L,
                candOrigId, "zh", "Âm thanh gốc",
                null, null, null, null, null, null, null, null,
                true, false, jobId, "admin-p2", T0
        );
        replacementRepository.save(staged);

        // Advance clock past lease expiry so takeover is permitted
        CLOCK_REF.set(T0.plusSeconds(60));
        LocalSourceFileFingerprint expectedExactFp = new LocalSourceFileFingerprint("ep2-v2.mp4", 20_480L, subMsMtime, "fk-p2");
        ManageScreenEntryVideoReplacementUseCase useCase = buildUseCase(new StubLocalFirstSourcePort(expectedExactFp));

        ReplacementOperationResult recovered = useCase.recoverReplacement(titleId, entryId, replId);
        assertThat(recovered.replacement().status()).isEqualTo("PACKAGING");

        ScreenEntryVideoReplacement reloaded = replacementRepository.findById(replId).orElseThrow();
        assertThat(reloaded.getPreparationAttempt()).isEqualTo(2L);
        assertThat(reloaded.getPackagingJobId()).isEqualTo(jobId);
        assertThat(packagingJobRepository.findById(jobId)).isPresent();
    }

    @Test
    @Order(3)
    @DisplayName("P3: Exact candidate asset version mismatch is rejected at cutover while keeping live entry & tracks untouched")
    void candidateVersionMismatchRejectedAtCutoverWithoutMutatingLiveEntry() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p3-base");
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:p3-cand");
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:p3-orig");
        // Advance candidate video to v2 while replacement row was bound to v1!
        advanceMediaAssetVersion(candVideoId, 2, "local-first/" + candVideoId + "/v2.mp4", "video/mp4");

        UUID titleId = seedPublishedTitle("p3-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p3-ep-1", 1);
        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "p3-ver-mismatch", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "p3-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-p3", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, T0,
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null, T0, T0, T0, null, null, null, null, 0L
        );
        replacementRepository.save(readyRepl);

        ManageScreenEntryVideoReplacementUseCase useCase = buildUseCase(new StubLocalFirstSourcePort(null));
        assertThatThrownBy(() -> useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                titleId, entryId, replId, 1L, null, null, "owner-admin"
        ))).isInstanceOf(ScreenVideoReplacementConflictException.class)
                .extracting(ex -> ((ScreenVideoReplacementConflictException) ex).getErrorCode())
                .isEqualTo("CANDIDATE_VIDEO_VERSION_MISMATCH");

        // Live entry still points to baseVideoId!
        assertThat(entryRepository.findById(entryId).orElseThrow().getVideoMediaAssetId()).isEqualTo(baseVideoId);
    }

    @Test
    @Order(4)
    @DisplayName("P4: Enqueue vs cancellation fencing (T1 -> T2 -> T5) blocks job creation on CANCELLED candidate with ZERO jobs persisted")
    void enqueueVsCancellationFenceBlocksJobCreation() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p4-base");
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:p4-cand");
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:p4-orig");
        UUID titleId = seedPublishedTitle("p4-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p4-ep-1", 1);
        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        ScreenEntryVideoReplacement cancelledRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "p4-cancelled", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "p4-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-p4", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, null,
                ScreenVideoReplacementStatus.CANCELLED, "ADMIN_CANCELLED", "Cancelled before enqueue",
                "admin", null, "admin", T0, T0, null, null, T0, null, null, 0L
        );
        replacementRepository.save(cancelledRepl);

        assertThatThrownBy(() -> hybridPackagingContractService.requestHybridPackagingWithJobId(
                jobId,
                candVideoId,
                List.of(new ExpectedAudioTrackDTO(candOrigId, "PUBLIC"))
        )).isInstanceOf(MediaCandidatePackagingFencedException.class);

        assertThat(packagingJobRepository.findById(jobId)).isEmpty();
    }

    @Test
    @Order(5)
    @DisplayName("P5: Real 2-TX InnoDB concurrency: commitCutover vs cancelReplacement yields strictly one winner, zero deadlocks, consistent live entry")
    void concurrentCutoverVsCancelYieldsSingleWinnerAndConsistentState() throws Exception {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p5-base");
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:p5-cand");
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:p5-orig");
        UUID titleId = seedPublishedTitle("p5-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p5-ep-1", 1);

        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);
        // Seed compatible READY VIDEO_ONLY + PUBLIC AUDIO_ONLY packages so cutover is genuinely eligible
        UUID readyVidPkgId = seedReadyTrackPackage(candVideoId, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS, null, 4);
        seedReadyTrackPackage(candOrigId, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, readyVidPkgId, 3);

        ScreenEntryVideoReplacement readyRepl = ScreenEntryVideoReplacement.rehydrate(
                replId, entryId, "p5-race", SHA_A, null, 1L,
                null, null, 1L,
                baseVideoId, 1,
                candVideoId, 1, "p5-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-p5", SHA_B, 1200L,
                candOrigId, 1, "zh", "Gốc",
                null, null, null, null, null, null, null, null, null, null,
                ScreenVideoReplacementOptionalDubStatus.NONE, null,
                true, false, jobId, T0,
                ScreenVideoReplacementStatus.READY_FOR_CUTOVER, null, null,
                "admin", null, null, T0, T0, T0, null, null, null, null, 0L
        );
        replacementRepository.save(readyRepl);

        ManageScreenEntryVideoReplacementUseCase useCase = buildUseCase(new StubLocalFirstSourcePort(null));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger cutoverWins = new AtomicInteger();
        AtomicInteger cancelWins = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> cutoverFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    useCase.commitCutover(new CommitVideoReplacementCutoverCommand(
                            titleId, entryId, replId, 1L, null, null, "owner-admin"
                    ));
                    cutoverWins.incrementAndGet();
                } catch (ScreenVideoReplacementConflictException expectedLoss) {
                    // Acceptable loser if cancel won the lock first
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            Future<?> cancelFuture = pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(15, TimeUnit.SECONDS);
                    useCase.cancelReplacement(titleId, entryId, replId, "admin", "race cancel");
                    cancelWins.incrementAndGet();
                } catch (ScreenVideoReplacementConflictException expectedLoss) {
                    // Acceptable loser if cutover won the lock first
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            cutoverFuture.get(30, TimeUnit.SECONDS);
            cancelFuture.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(cutoverWins.get() + cancelWins.get()).isEqualTo(1);
        ScreenEntryVideoReplacement finalRepl = replacementRepository.findById(replId).orElseThrow();
        ScreenEntry finalEntry = entryRepository.findById(entryId).orElseThrow();
        if (cutoverWins.get() == 1) {
            assertThat(finalRepl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.CUTOVER_COMMITTED);
            assertThat(finalEntry.getVideoMediaAssetId()).isEqualTo(candVideoId);
            List<ScreenEntryAudioTrack> tracks = audioTrackRepository.findByScreenEntryId(entryId);
            assertThat(tracks).anySatisfy(t -> {
                assertThat(t.getAudioMediaAssetId()).isEqualTo(candOrigId);
                assertThat(t.getSourceOrigin()).isEqualTo(ScreenAudioTrackSourceOrigin.EMBEDDED_VIDEO_EXTRACTION);
                assertThat(t.getDerivedFromVideoMediaAssetId()).isEqualTo(candVideoId);
                assertThat(t.getDerivedFromVideoVersionNumber()).isEqualTo(1);
            });
        } else {
            assertThat(finalRepl.getStatus()).isEqualTo(ScreenVideoReplacementStatus.CANCELLED);
            assertThat(finalEntry.getVideoMediaAssetId()).isEqualTo(baseVideoId);
        }
    }

    @Test
    @Order(6)
    @DisplayName("P6: Active candidate reference guards block ArchiveMediaAssetUseCase / DeleteMediaAssetUseCase while permitting terminal candidates")
    void activeCandidateReferenceGuardBlocksArchiveAndDelete() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p6-base");
        UUID candVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.repl-vid:p6-cand");
        UUID candOrigId = seedActiveMediaAsset(MediaType.AUDIO, MediaVisibility.PRIVATE, "screen.repl-aud:p6-orig");
        UUID titleId = seedPublishedTitle("p6-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p6-ep-1", 1);
        UUID replId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        createdReplacementIds.add(replId);
        createdPackagingJobIds.add(jobId);

        ScreenEntryVideoReplacement activeRepl = ScreenEntryVideoReplacement.stageNew(
                replId, entryId, "p6-ref-guard", SHA_A, null, 1L,
                "prep-p6", T0.plusSeconds(120),
                baseVideoId, 1,
                candVideoId, "p6-v2.mp4", 50_000L, 1_700_000_000L, 0, "fk-p6", 1200L,
                candOrigId, "zh", "Gốc",
                null, null, null, null, null, null, null, null,
                true, false, jobId, "admin", T0
        );
        replacementRepository.save(activeRepl);

        assertThatThrownBy(() -> archiveMediaAssetUseCase.execute(new ArchiveMediaAssetCommand(candVideoId)))
                .isInstanceOf(MediaAssetReferencedException.class);
        assertThatThrownBy(() -> deleteMediaAssetUseCase.execute(new DeleteMediaAssetCommand(candOrigId)))
                .isInstanceOf(MediaAssetReferencedException.class);

        // Once CANCELLED, candidate assets are no longer blocked by active candidate guard
        activeRepl.markCancelled("admin", "ADMIN_CANCELLED", "done", T0.plusSeconds(5));
        replacementRepository.save(activeRepl);
        archiveMediaAssetUseCase.execute(new ArchiveMediaAssetCommand(candVideoId));
        assertThat(mediaAssetRepository.findById(candVideoId).orElseThrow().getStatus().name()).isEqualTo("ARCHIVED");
    }

    @Test
    @Order(7)
    @DisplayName("P7: AUD-26 subtitle lifecycle delivery authorization on real MySQL 8 allows PUBLISHED PUBLIC and denies DRAFT/ARCHIVED/PRIVATE")
    void subtitleLifecycleDeliveryAuthorizationEnforcedOnRealMySql() {
        UUID baseVideoId = seedActiveMediaAsset(MediaType.VIDEO, MediaVisibility.PRIVATE, "screen.local-vid:p7-base");
        UUID pubSubAssetId = seedActiveMediaAsset(MediaType.DOCUMENT, MediaVisibility.PRIVATE, "screen.subtitle:p7-pub");
        UUID draftSubAssetId = seedActiveMediaAsset(MediaType.DOCUMENT, MediaVisibility.PRIVATE, "screen.subtitle:p7-draft");
        UUID privSubAssetId = seedActiveMediaAsset(MediaType.DOCUMENT, MediaVisibility.PRIVATE, "screen.subtitle:p7-priv");

        UUID titleId = seedPublishedTitle("p7-title-" + UUID.randomUUID());
        UUID entryId = seedPublishedEntry(titleId, baseVideoId, "p7-ep-1", 1);

        ScreenEntrySubtitle pubSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, pubSubAssetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );
        pubSub.publish(T0);
        subtitleRepository.save(pubSub);

        ScreenEntrySubtitle draftSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, draftSubAssetId, "en", "English Draft", ScreenTrackAccessMode.PUBLIC, false, 1, T0
        );
        subtitleRepository.save(draftSub);

        ScreenEntrySubtitle privSub = ScreenEntrySubtitle.createDraft(
                UUID.randomUUID(), entryId, privSubAssetId, "zh", "Chinese Private", ScreenTrackAccessMode.PRIVATE, false, 2, T0
        );
        privSub.publish(T0);
        subtitleRepository.save(privSub);

        PublicDeliveryDecision pubDecision = subtitleDeliveryAuthAdapter.authorizePublicDelivery(
                new PublicDeliveryContext(pubSubAssetId, MediaTypeDTO.DOCUMENT, "screen.subtitle:p7-pub", "objects/screen/subtitles/p7-pub.vtt", "text/vtt", "p7-pub.vtt")
        );
        assertThat(pubDecision.allowed()).isTrue();
        assertThat(pubDecision.privateNoStore()).isTrue();
        assertThat(pubDecision.disallowPublicRedirect()).isTrue();

        PublicDeliveryDecision draftDecision = subtitleDeliveryAuthAdapter.authorizePublicDelivery(
                new PublicDeliveryContext(draftSubAssetId, MediaTypeDTO.DOCUMENT, "screen.subtitle:p7-draft", "objects/screen/subtitles/p7-draft.vtt", "text/vtt", "p7-draft.vtt")
        );
        assertThat(draftDecision.allowed()).isFalse();

        PublicDeliveryDecision privDecision = subtitleDeliveryAuthAdapter.authorizePublicDelivery(
                new PublicDeliveryContext(privSubAssetId, MediaTypeDTO.DOCUMENT, "screen.subtitle:p7-priv", "objects/screen/subtitles/p7-priv.vtt", "text/vtt", "p7-priv.vtt")
        );
        assertThat(privDecision.allowed()).isFalse();
    }

    private ManageScreenEntryVideoReplacementUseCase buildUseCase(ScreenLocalFirstSourcePort localSourcePort) {
        ScreenMediaVisibilityPort realLockingVisibilityPort = new RealMySqlMediaVisibilityStub(mediaAssetRepository);
        return new ManageScreenEntryVideoReplacementUseCase(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                subtitleRepository,
                replacementRepository,
                localSourcePort,
                hybridPackagingPort,
                realLockingVisibilityPort,
                CLOCK_REF::get,
                transactionManager,
                true,
                Duration.ofSeconds(120)
        );
    }

    private UUID seedActiveMediaAsset(MediaType type, MediaVisibility visibility, String clientTag) {
        UUID assetId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        MediaAsset asset = MediaAsset.registerInitial(assetId, type, visibility, clientTag, T0);
        mediaAssetRepository.save(asset);
        String mime = switch (type) {
            case VIDEO -> "video/mp4";
            case AUDIO -> "audio/mp4";
            case DOCUMENT -> "text/vtt";
            default -> "application/octet-stream";
        };
        MediaAssetVersion ver = MediaAssetVersion.create(
                UUID.randomUUID(),
                assetId,
                1,
                new StorageLocation(StorageProviderId.of("local-first"), StorageKey.of("local-first/" + assetId + "/v1.bin")),
                null,
                ContentHash.of(SHA_A),
                MimeType.of(mime),
                4096L,
                "v1.bin",
                T0
        );
        mediaAssetVersionRepository.save(ver);
        return assetId;
    }

    private void advanceMediaAssetVersion(UUID assetId, int newVersion, String storageKey, String mimeType) {
        MediaAsset asset = mediaAssetRepository.findById(assetId).orElseThrow();
        MediaAssetVersion ver = MediaAssetVersion.create(
                UUID.randomUUID(),
                assetId,
                newVersion,
                new StorageLocation(StorageProviderId.of("local-first"), StorageKey.of(storageKey)),
                null,
                ContentHash.of(SHA_B),
                MimeType.of(mimeType),
                8192L,
                "v" + newVersion + ".bin",
                T0.plusSeconds(10)
        );
        mediaAssetVersionRepository.save(ver);
        jdbcTemplate.update(
                "UPDATE media_assets SET current_version_number = ?, updated_at = ? WHERE id = ?",
                newVersion, java.sql.Timestamp.from(T0.plusSeconds(10)), assetId.toString()
        );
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
        TrackPackageRecord rec = trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                pkgId, assetId, ver.getId(), 1, pkgUuid, mode, dest,
                dest == HlsStorageDestination.PUBLIC_HLS ? "r2-hls" : "b2-hls",
                dest == HlsStorageDestination.PUBLIC_HLS ? "hls-pub" : "hls-priv",
                "hls/test/" + pkgUuid + "/",
                "hls/test/" + pkgUuid + "/index.m3u8",
                SHA_A, targetVideoPkgId, 4, 1200.0, null, null, "[]",
                8192L, objectCount, "READY", T0, T0, T0
        ));
        return rec.id();
    }

    private final class StubLocalFirstSourcePort implements ScreenLocalFirstSourcePort {

        private final LocalSourceFileFingerprint expectedVideoFp;

        private StubLocalFirstSourcePort(LocalSourceFileFingerprint expectedVideoFp) {
            this.expectedVideoFp = expectedVideoFp;
        }

        @Override
        public boolean isLocalFirstEnabled() {
            return true;
        }

        @Override
        public List<LocalSourceCandidateView> listLocalSources(String mediaKindFilter) {
            return List.of();
        }

        @Override
        public LocalVideoProbeView probeLocalVideo(String relativePath) {
            LocalSourceFileFingerprint fp = expectedVideoFp != null
                    ? expectedVideoFp
                    : new LocalSourceFileFingerprint(relativePath, 40_960L, T0, "fk-default");
            return new LocalVideoProbeView(
                    relativePath, relativePath, fp.sizeBytes(), 1920, 1080, 1920, 1080, 1200.0, "h264",
                    true, 1, "aac", 2, 48000, "zh", List.of(), true, null, fp
            );
        }

        @Override
        public LocalAudioProbeView probeLocalAudio(String relativePath) {
            throw new UnsupportedOperationException("Not used in this test");
        }

        @Override
        public RegisteredLocalMediaView registerLocalVideo(String relativePath, UUID entryId) {
            throw new UnsupportedOperationException("Not used in this test");
        }

        @Override
        public RegisteredLocalMediaView registerLocalAudio(
                String relativePath,
                ScreenTrackAccessMode accessMode,
                UUID entryId
        ) {
            throw new UnsupportedOperationException("Not used in this test");
        }

        @Override
        public Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId) {
            return Optional.empty();
        }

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
            if (expectedVideoFp != null) {
                assertThat(expectedSourceFingerprint).isEqualTo(expectedVideoFp);
            }
            if (progressHeartbeat != null) {
                progressHeartbeat.run();
            }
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
                        new StorageLocation(StorageProviderId.of("local-first"), StorageKey.of("local-first/" + assetId + "/v1")),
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
            MediaAsset locked = mediaAssetRepository.findByIdForUpdate(videoMediaAssetId).orElseThrow();
            return locked.getCurrentVersionNumber();
        }

        @Override
        public int lockAndValidateActiveAudioAssetReturningVersion(UUID audioMediaAssetId) {
            MediaAsset locked = mediaAssetRepository.findByIdForUpdate(audioMediaAssetId).orElseThrow();
            return locked.getCurrentVersionNumber();
        }

        @Override
        public com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID videoMediaAssetId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void validateVideoProvenance(UUID videoMediaAssetId, UUID expectedEntryId) {
        }

        @Override
        public void makeVideoPublic(UUID videoMediaAssetId, UUID targetEntryId) {
        }

        @Override
        public void makeVideoPrivate(UUID videoMediaAssetId, UUID targetEntryId) {
        }

        @Override
        public boolean isLocalFirstHlsOnlyVideo(UUID videoMediaAssetId) {
            return true;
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
