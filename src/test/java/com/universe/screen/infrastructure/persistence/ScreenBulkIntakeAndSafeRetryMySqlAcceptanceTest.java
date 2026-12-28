package com.universe.screen.infrastructure.persistence;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeBatchRequest;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeItemInput;
import com.universe.screen.application.usecase.ManageScreenBulkEpisodeIntakeUseCase.BulkIntakeSubmitResult;
import com.universe.screen.application.usecase.ManageScreenMediaOperationsUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOTFIX01 Real MySQL 8.0 + Real JPA + Real Production {@code submitBatch} &amp; Safe Queue Retry
 * Acceptance Suite (strictly confined to local {@code 127.0.0.1:3306/kiemlai_test}, zero Aiven/R2 writes).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Timeout(value = 180, unit = TimeUnit.SECONDS)
@DisplayName("MS08-NEXT01-04-HOTFIX01 Real MySQL Acceptance: Production submitBatch & Safe Queue Retry")
class ScreenBulkIntakeAndSafeRetryMySqlAcceptanceTest {

    private static Path syntheticSourceRoot;
    private static final Instant T0 = Instant.now().minus(Duration.ofMinutes(10));

    @BeforeAll
    static void generateShortSyntheticMp4Fixtures() throws Exception {
        syntheticSourceRoot = Files.createTempDirectory("kiemlai-hotfix01-sources-");
        // Generate 5 short 1-second 1280x720 synthetic MP4 files with distinct colors/hashes (fast, <2s total)
        generateSyntheticMp4(syntheticSourceRoot.resolve("Kiem_Lai_Phan1_Tap1_720p.mp4"), "navy");
        generateSyntheticMp4(syntheticSourceRoot.resolve("Kiem_Lai_Phan1_Tap2_720p.mp4"), "darkgreen");
        generateSyntheticMp4(syntheticSourceRoot.resolve("Kiem_Lai_Phan1_Tap3_720p.mp4"), "maroon");
        generateSyntheticMp4(syntheticSourceRoot.resolve("Kiem_Lai_Phan1_Tap4_720p.mp4"), "purple");
        generateSyntheticMp4(syntheticSourceRoot.resolve("Kiem_Lai_Phan1_Tap5_720p.mp4"), "teal");
    }

    @AfterAll
    static void cleanUpTempFixtures() throws IOException {
        if (syntheticSourceRoot != null && Files.exists(syntheticSourceRoot)) {
            try (var stream = Files.walk(syntheticSourceRoot)) {
                stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    @DynamicPropertySource
    static void registerIsolatedProperties(DynamicPropertyRegistry registry) {
        ScreenTestDatabaseTargetGuard.ValidatedTarget target = ScreenTestDatabaseTargetGuard.resolveAndValidateTarget();
        target.configureDynamicProperties(registry);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("security.remember-me.key", () -> "hotfix01-local-test-remember-me-key-32b");
        registry.add("media.hls.worker.enabled", () -> "false");
        registry.add("media.hls.hybrid.enabled", () -> "true");
        registry.add("media.hls.incremental-renditions.enabled", () -> "true");
        registry.add("media.hls.local-first.enabled", () -> "true");
        registry.add("media.hls.local-first.allowed-root-dir", () -> syntheticSourceRoot.toAbsolutePath().toString());
        registry.add("media.hls.local-first.staged-replacement.enabled", () -> "true");
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ScreenTitleRepositoryPort titleRepository;
    @Autowired private ScreenEntryRepositoryPort entryRepository;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepository;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private MediaHlsVideoRenditionPort renditionPort;
    @Autowired private ManageScreenBulkEpisodeIntakeUseCase bulkIntakeUseCase;
    @Autowired private ManageScreenMediaOperationsUseCase mediaOperationsUseCase;

    private final List<UUID> createdTitleIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdAssetIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdTrackPackageIds = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> createdJobIds = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void verifyTargetDatabase() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            assertThat(conn.getCatalog()).isEqualTo(ScreenTestDatabaseTargetGuard.EXACT_DATABASE_NAME);
        }
    }

    @AfterEach
    void cleanUpTestOwnedRows() {
        Set<UUID> entryIds = new LinkedHashSet<>();
        Set<UUID> assetIds = new LinkedHashSet<>(createdAssetIds);

        for (UUID titleId : new ArrayList<>(createdTitleIds)) {
            List<String> eIds = jdbcTemplate.queryForList(
                    "SELECT id FROM screen_entries WHERE title_id = ?", String.class, titleId.toString()
            );
            for (String eId : eIds) {
                entryIds.add(UUID.fromString(eId));
            }
        }
        for (UUID entryId : entryIds) {
            List<String> vIds = jdbcTemplate.queryForList(
                    "SELECT video_media_asset_id FROM screen_entries WHERE id = ? AND video_media_asset_id IS NOT NULL",
                    String.class, entryId.toString()
            );
            vIds.forEach(id -> assetIds.add(UUID.fromString(id)));
            List<String> aIds = jdbcTemplate.queryForList(
                    "SELECT audio_media_asset_id FROM screen_entry_audio_tracks WHERE screen_entry_id = ? AND audio_media_asset_id IS NOT NULL",
                    String.class, entryId.toString()
            );
            aIds.forEach(id -> assetIds.add(UUID.fromString(id)));
            jdbcTemplate.update("DELETE FROM screen_entry_audio_tracks WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entry_video_replacements WHERE screen_entry_id = ?", entryId.toString());
            jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entryId.toString());
        }
        for (UUID titleId : new ArrayList<>(createdTitleIds)) {
            jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
        }
        for (UUID pkgId : new ArrayList<>(createdTrackPackageIds)) {
            jdbcTemplate.update("DELETE FROM media_hls_package_rendition_refs WHERE package_id = ?", pkgId.toString());
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE target_video_package_id = ?", pkgId.toString());
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE id = ?", pkgId.toString());
        }
        for (UUID jobId : new ArrayList<>(createdJobIds)) {
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE id = ?", jobId.toString());
        }
        for (UUID assetId : assetIds) {
            jdbcTemplate.update("DELETE FROM media_hls_package_rendition_refs WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_hls_video_renditions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ? AND package_mode = 'AUDIO_ONLY'", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", assetId.toString());
            jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", assetId.toString());
        }

        createdTitleIds.clear();
        createdAssetIds.clear();
        createdTrackPackageIds.clear();
        createdJobIds.clear();
    }

    @Test
    @DisplayName("Production submitBatch proves independent mappings, partial success, duplicate/different-source safety, published protection, and ALREADY_SATISFIED queue retry")
    void productionSubmitBatchAndSafeQueueRetryEndToEndOnRealMySql() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        UUID titleId = UUID.randomUUID();
        ScreenTitle title = ScreenTitle.createDraft(
                titleId, "kiem-lai-hf01-" + tag, "Kiếm Lai HF01 " + tag,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0
        );
        title.publish(T0);
        titleRepository.save(title);
        createdTitleIds.add(titleId);

        // Seed Published Episode 1 with active healthy 4K (2160p) + 720p package
        UUID ep1AssetId = UUID.randomUUID();
        UUID ep1VersionId = UUID.randomUUID();
        createdAssetIds.add(ep1AssetId);
        MediaAsset ep1Asset = MediaAsset.registerInitial(
                ep1AssetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "hf01.ep1." + tag, T0
        );
        mediaAssetRepository.save(ep1Asset);
        MediaAssetVersion ep1Ver = MediaAssetVersion.create(
                ep1VersionId, ep1AssetId, 1,
                new StorageLocation(StorageProviderId.of("local-source"), StorageKey.of("ref/" + ep1AssetId + "/ep1_4k.mp4")),
                null, ContentHash.of("a".repeat(64)), MimeType.of("video/mp4"), 5_000_000L, "ep1_4k.mp4", T0
        );
        mediaAssetVersionRepository.save(ep1Ver);

        UUID ep1PkgUuid = UUID.randomUUID();
        String ep1Prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, ep1AssetId, 1, ep1PkgUuid, HlsStorageKeyFormat.V2
        ).value();
        TrackPackageRecord ep1ReadyPkg = new TrackPackageRecord(
                UUID.randomUUID(), ep1AssetId, ep1VersionId, 1, ep1PkgUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", ep1Prefix, ep1Prefix + "master.m3u8", "b".repeat(64),
                null, 6, 1576.84, null, null,
                "[{\"quality\":\"2160p\",\"width\":3840,\"height\":1608},{\"quality\":\"720p\",\"width\":1280,\"height\":720}]",
                "{}", 1_240_000_000L, 263, "READY",
                T0, T0, T0, HlsEncodingProfile.EFFICIENT_H264_V1.id(), "slow",
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 0L
        );
        trackPackagePort.saveNewReadyPackage(ep1ReadyPkg);
        createdTrackPackageIds.add(ep1ReadyPkg.id());
        seedVerifiedRenditionAndRef(ep1AssetId, ep1VersionId, ep1ReadyPkg.id(), "2160p", 0, 1_000_000_000L);
        seedVerifiedRenditionAndRef(ep1AssetId, ep1VersionId, ep1ReadyPkg.id(), "720p", 1, 240_000_000L);

        UUID ep1Id = UUID.randomUUID();
        ScreenEntry ep1Published = ScreenEntry.createDraft(
                ep1Id, titleId, "tap-1-" + tag, ScreenEntryType.EPISODE, 1, "Tập 1", null,
                ep1AssetId, null, 1577L, T0
        );
        ep1Published.publish(T0);
        entryRepository.save(ep1Published);

        // Seed Draft Episode 2 (no video yet)
        UUID ep2Id = UUID.randomUUID();
        ScreenEntry ep2Draft = ScreenEntry.createDraft(
                ep2Id, titleId, "tap-2-" + tag, ScreenEntryType.EPISODE, 2, "Tập 2", null,
                null, null, null, T0
        );
        entryRepository.save(ep2Draft);

        // 1. Execute ACTUAL ManageScreenBulkEpisodeIntakeUseCase.submitBatch
        //    - r1: Published Ep1 without confirm -> MUST be protected (REPLACEMENT_CONFIRMATION_REQUIRED)
        //    - r2: Existing Draft Ep2 -> ACCEPTED + real MySQL MediaAsset + PENDING packaging job
        //    - r3: Invalid per-row profile -> VALIDATION_FAILED isolated to r3 (MUST NOT abort batch!)
        //    - r4: Missing Ep3 via CREATE_EPISODE -> ACCEPTED + new persisted ScreenEntry + real PENDING job
        //    - r5: Cross-mode duplicate CREATE_EPISODE(2) targeting same Ep2 -> VALIDATION_FAILED
        BulkIntakeBatchRequest batchReq = new BulkIntakeBatchRequest(
                "hf01-batch-" + tag,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(),
                List.of("720p"),
                List.of(
                        new BulkIntakeItemInput("r1", "Kiem_Lai_Phan1_Tap1_720p.mp4", "EXISTING_ENTRY", ep1Id, null, null, false, null, null, null),
                        new BulkIntakeItemInput("r2", "Kiem_Lai_Phan1_Tap2_720p.mp4", "EXISTING_ENTRY", ep2Id, null, null, false, null, null, null),
                        new BulkIntakeItemInput("r3", "Kiem_Lai_Phan1_Tap4_720p.mp4", "CREATE_EPISODE", null, 4, "Tập 4", false, null, "not-a-valid-profile", null),
                        new BulkIntakeItemInput("r4", "Kiem_Lai_Phan1_Tap3_720p.mp4", "CREATE_EPISODE", null, 3, "Tập 3", false, null, null, null),
                        new BulkIntakeItemInput("r5", "Kiem_Lai_Phan1_Tap5_720p.mp4", "CREATE_EPISODE", null, 2, "Tập 2", false, null, null, null)
                )
        );

        BulkIntakeSubmitResult firstSubmit = bulkIntakeUseCase.submitBatch(titleId, batchReq, "owner");

        assertThat(firstSubmit.totalSubmitted()).isEqualTo(5);
        assertThat(firstSubmit.acceptedCount()).as("firstSubmit items=%s", firstSubmit.items()).isEqualTo(2);
        assertThat(firstSubmit.failedCount()).isEqualTo(3);
        assertThat(firstSubmit.items().get(0).status()).isEqualTo("REPLACEMENT_CONFIRMATION_REQUIRED");
        assertThat(firstSubmit.items().get(1).status()).isEqualTo("ACCEPTED");
        assertThat(firstSubmit.items().get(2).status()).isEqualTo("VALIDATION_FAILED");
        assertThat(firstSubmit.items().get(3).status()).isEqualTo("ACCEPTED");
        assertThat(firstSubmit.items().get(3).createdNewEntry()).isTrue();
        assertThat(firstSubmit.items().get(4).status()).isEqualTo("VALIDATION_FAILED");

        // Verify persisted DB state for Ep1 (untouched), Ep2, and newly created Ep3
        ScreenEntry ep1Reloaded = entryRepository.findById(ep1Id).orElseThrow();
        assertThat(ep1Reloaded.getVideoMediaAssetId()).isEqualTo(ep1AssetId);

        UUID ep2JobId = firstSubmit.items().get(1).packagingJobId();
        UUID ep3Id = firstSubmit.items().get(3).entryId();
        UUID ep3JobId = firstSubmit.items().get(3).packagingJobId();
        assertThat(ep2JobId).isNotNull();
        assertThat(ep3JobId).isNotNull().isNotEqualTo(ep2JobId);

        ScreenEntry ep2Reloaded = entryRepository.findById(ep2Id).orElseThrow();
        ScreenEntry ep3Reloaded = entryRepository.findById(ep3Id).orElseThrow();
        assertThat(ep2Reloaded.getVideoMediaAssetId()).isEqualTo(firstSubmit.items().get(1).videoMediaAssetId());
        assertThat(ep3Reloaded.getVideoMediaAssetId()).isEqualTo(firstSubmit.items().get(3).videoMediaAssetId());
        assertThat(ep2Reloaded.getVideoMediaAssetId()).isNotEqualTo(ep3Reloaded.getVideoMediaAssetId());
        assertThat(packagingJobRepository.findById(ep2JobId).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(packagingJobRepository.findById(ep3JobId).orElseThrow().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);

        // 2. Duplicate submission safety: re-submitting the EXACT same rows for Ep2 & Ep3 -> ALREADY_QUEUED, same job IDs!
        BulkIntakeBatchRequest retrySameBatch = new BulkIntakeBatchRequest(
                "hf01-batch-" + tag,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(),
                List.of("720p"),
                List.of(
                        new BulkIntakeItemInput("r2", "Kiem_Lai_Phan1_Tap2_720p.mp4", "EXISTING_ENTRY", ep2Id, null, null, false, null, null, null),
                        new BulkIntakeItemInput("r4", "Kiem_Lai_Phan1_Tap3_720p.mp4", "CREATE_EPISODE", null, 3, "Tập 3", false, null, null, null)
                )
        );
        BulkIntakeSubmitResult secondSubmit = bulkIntakeUseCase.submitBatch(titleId, retrySameBatch, "owner");
        assertThat(secondSubmit.alreadyQueuedCount()).isEqualTo(2);
        assertThat(secondSubmit.failedCount()).isZero();
        assertThat(secondSubmit.items().get(0).packagingJobId()).isEqualTo(ep2JobId);
        assertThat(secondSubmit.items().get(1).packagingJobId()).isEqualTo(ep3JobId);

        // 3. Different-source retry safety: submitting Tap4_720p.mp4 to Ep2 (already attached to Tap2) without confirmation FAILS CLOSED!
        BulkIntakeBatchRequest differentSourceRetry = new BulkIntakeBatchRequest(
                "hf01-diff-" + tag,
                HlsEncodingProfile.EFFICIENT_H264_V1.id(),
                List.of("720p"),
                List.of(
                        new BulkIntakeItemInput("r-diff", "Kiem_Lai_Phan1_Tap4_720p.mp4", "EXISTING_ENTRY", ep2Id, null, null, false, null, null, null)
                )
        );
        BulkIntakeSubmitResult diffResult = bulkIntakeUseCase.submitBatch(titleId, differentSourceRetry, "owner");
        assertThat(diffResult.failedCount()).isEqualTo(1);
        assertThat(diffResult.items().get(0).status()).isEqualTo("CONFLICTING_ACTIVE_JOB");
        assertThat(entryRepository.findById(ep2Id).orElseThrow().getVideoMediaAssetId())
                .as("Ep2 original attached video must NEVER be silently overwritten")
                .isEqualTo(ep2Reloaded.getVideoMediaAssetId());

        // 4. Safe Queue Retry when requested quality (720p) is ALREADY available on Ep1's healthy 4K+720p package
        UUID obsoleteFailedJobId = UUID.randomUUID();
        MediaVideoPackagingJob obsoleteIncJob = MediaVideoPackagingJob.rehydrate(
                obsoleteFailedJobId, ep1AssetId, ep1VersionId, 1,
                MediaVideoPackagingMode.HYBRID, "720p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS,
                ep1ReadyPkg.id(), 0L, null, "hf01-obs-" + tag,
                MediaVideoPackagingJobStatus.FAILED,
                1L, null, 1, 1, null, null, null,
                HlsPackagingProgressPhase.FAILED, null, null,
                T0, "Old transient failure before 720p succeeded",
                T0, T0.plusSeconds(10), T0.plusSeconds(10), null
        );
        packagingJobRepository.save(obsoleteIncJob);
        createdJobIds.add(obsoleteFailedJobId);

        Integer jobCountBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_video_packaging_jobs WHERE asset_id = ?",
                Integer.class, ep1AssetId.toString()
        );
        IncrementalJobRequestOutcomeView retryOutcome = mediaOperationsUseCase.retryFailedJob(
                obsoleteFailedJobId, "hf01-retry-" + tag
        );
        Integer jobCountAfter = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_video_packaging_jobs WHERE asset_id = ?",
                Integer.class, ep1AssetId.toString()
        );

        assertThat(retryOutcome.outcome()).isEqualTo("ALREADY_SATISFIED");
        assertThat(retryOutcome.jobId()).isNull();
        assertThat(retryOutcome.encodeOnlyTiers()).isEmpty();
        assertThat(jobCountAfter).as("Safe ALREADY_SATISFIED retry MUST NOT enqueue any recovery or repackaging job").isEqualTo(jobCountBefore);
    }

    private void seedVerifiedRenditionAndRef(
            UUID assetId,
            UUID versionId,
            UUID packageId,
            String tier,
            int sortOrder,
            long sizeBytes
    ) {
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlist = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey init = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        HlsRenditionObjectInventory inv = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("init.mp4", 1024L, ContentHash.of("c".repeat(64))),
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", 512L, ContentHash.of("d".repeat(64))),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", Math.max(1024L, sizeBytes - 1536L), ContentHash.of("e".repeat(64)))
        ));
        boolean is4k = "2160p".equals(tier);
        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, versionId, 1, ContentHash.of("a".repeat(64)),
                tier, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlist, init, "att-" + tier, T0
        );
        r.markVerifiedAvailable("att-" + tier, new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                ContentHash.of("c".repeat(64)),
                is4k ? "avc1.640033" : "avc1.64001f",
                is4k ? 3840 : 1280,
                is4k ? 1608 : 720,
                24.0, "High", is4k ? "5.1" : "3.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                1, 6.0, HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(6.0)),
                inv.canonicalInventoryDigest(),
                is4k ? 8_500_000L : 1_600_000L,
                is4k ? 7_000_000L : 1_200_000L,
                inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(5)
        ), T0.plusSeconds(5));
        MediaHlsVideoRendition saved = renditionPort.save(r);
        renditionPort.saveRef(new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), packageId, saved.getId(), assetId, versionId, 1,
                tier, sortOrder, HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null, T0.plusSeconds(5)
        ));
    }

    private static void generateSyntheticMp4(Path outputPath, String color) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "color=c=" + color + ":s=1280x720:r=24:d=1",
                "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo:d=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-shortest",
                outputPath.toAbsolutePath().toString()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        if (!finished || p.exitValue() != 0) {
            p.destroyForcibly();
            throw new IllegalStateException("Failed to generate synthetic MP4 " + outputPath + ": " + out);
        }
    }
}
