package com.universe.media.infrastructure.persistence;

import com.universe.KiemLaiApplication;
import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingOutcomeStatus;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaHlsIncrementalRenditionContractService;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.SupervisedHlsPackagingLeaseGuard;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort.HlsStorageCapabilityProbeResult;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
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
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsPackagingProgressTracker;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-SCREEN-MEDIA-COMPREHENSIVE-FIX02-FINAL01 Real MySQL 8.0 + Real JPA + Real FFmpeg
 * Checkpoint Recovery Acceptance Suite.
 *
 * <p>Covers:
 * <ol>
 *   <li><strong>True 4K 3840x2160 / 2160p-only / {@code efficient-h264-v1} across a REAL isolated
 *       2-JVM process restart</strong>: Child JVM #1 encodes real 3840x2160 synthetic MP4 with the
 *       production {@code efficient-h264-v1} FFmpeg command, seals a durable local checkpoint,
 *       encounters a controlled R2 403 upload failure, persists {@code FAILED} + retained
 *       checkpoint metadata in real MySQL {@code localhost:3306/kiemlai_test}, and exits completely.
 *       Child JVM #2 boots a brand-new Spring/Hibernate/MySQL context, retries via the actual
 *       application contract, adopts the local checkpoint, rotates {@code attempt_fence_token} via
 *       real JPA/MySQL ({@code F-01}), executes <strong>0</strong> video encoder launches, uploads
 *       and verifies remote objects against the isolated filesystem storage fake, commits atomic
 *       publication in real MySQL, and deletes the local checkpoint post-commit.</li>
 *   <li>Fast in-process 720p {@code compat-h264-v1} real-MySQL checkpoint recovery smoke test
 *       (explicitly labeled as same-JVM 720p compat coverage).</li>
 * </ol>
 *
 * <p>Strictly guarded by {@code MS08_OPT04B_MYSQL_ENABLED=true} + {@code MS08_OPT04A_MYSQL_ENABLED=true}
 * + explicit {@code TEST_MYSQL_PASS} against {@code localhost:3306/kiemlai_test}, holding the
 * dual-layer {@link HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease}. Never touches Aiven or live R2.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT04B_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 360, unit = TimeUnit.SECONDS)
@DisplayName("MS08-FIX02-FINAL01 Real MySQL 8.0 + Real JPA + Real 4K Efficient FFmpeg + Real 2-JVM Restart Acceptance")
class HlsFix02RealMySqlCheckpointRecoveryAcceptanceTest {

    private static volatile HlsVideoRenditionMySqlGuard.ValidatedTarget validatedTarget;
    private static volatile HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease heldLease;

    private final List<UUID> createdAssetIds = new CopyOnWriteArrayList<>();
    private final List<Path> tempDirsToClean = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class IsolatedNoR2TestConfig {
        @Bean
        @Primary
        HlsDualDestinationStoragePort isolatedNoOpStoragePort() {
            return new FilesystemControlledStoragePort(null, new AtomicBoolean(false));
        }
    }

    @DynamicPropertySource
    static void configureRealLocalMySql(DynamicPropertyRegistry registry) {
        HlsVideoRenditionMySqlGuard.ValidatedTarget target = HlsVideoRenditionMySqlGuard.validateAndResolve();
        validatedTarget = target;
        heldLease = HlsVideoRenditionMySqlGuard.acquireExclusiveFixtureLease(target);
        applySafeLocalMySqlProperties(registry, target, true);
    }

    static void applySafeLocalMySqlProperties(
            DynamicPropertyRegistry registry,
            HlsVideoRenditionMySqlGuard.ValidatedTarget target,
            boolean enableFlyway
    ) {
        registry.add("spring.datasource.url", target::jdbcUrl);
        registry.add("spring.datasource.username", target::user);
        registry.add("spring.datasource.password", target::password);
        registry.add("spring.flyway.enabled", () -> enableFlyway);
        registry.add("spring.flyway.baseline-on-migrate", () -> false);
        registry.add("spring.flyway.validate-on-migrate", () -> true);
        registry.add("spring.flyway.clean-disabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.open-in-view", () -> false);
        registry.add("media.hls.incremental-renditions.enabled", () -> true);
        registry.add("media.hls.packaging.enabled", () -> false);
        registry.add("media.hls.worker.enabled", () -> false);
        registry.add("media.hls.hybrid.storage.enabled", () -> false);
        registry.add("media.hls.storage.r2.enabled", () -> false);
        registry.add("media.hls.hybrid.playback.enabled", () -> true);
        registry.add("media.hls.hybrid.playback.active-key-id", () -> "k-fix02-mysql");
        registry.add("media.hls.hybrid.playback.signing-keys.k-fix02-mysql",
                () -> "synthetic-fix02-mysql-signing-secret-only-32bytes");
        registry.add("media.hls.hybrid.playback.public-cdn-base-url", () -> "https://cdn.kiemlai.test");
        registry.add("media.hls.hybrid.playback.private-worker-base-url", () -> "https://hls-worker.kiemlai.test");
        registry.add("identity.password-reset.token-cleanup.schedule.enabled", () -> false);
        registry.add("app.base-url", () -> "https://kiemlai.test.local");
        registry.add("security.remember-me.key", () -> "fix02-synthetic-remember-me-key-only-000111");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> "fix02-synthetic-client-id");
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "fix02-synthetic-client-secret");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> 2525);
        registry.add("spring.mail.username", () -> "fix02-disabled@example.test");
        registry.add("spring.mail.password", () -> "fix02-synthetic-mail-disabled");
    }

    @Autowired private MediaAssetRepositoryPort assetRepository;
    @Autowired private MediaAssetVersionRepositoryPort versionRepository;
    @Autowired private MediaVideoPackagingJobRepositoryPort jobRepository;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private MediaHlsVideoRenditionPort renditionPort;
    @Autowired private ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    @Autowired private CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
    @Autowired private FailMediaVideoPackagingJobUseCase failJobUseCase;
    @Autowired private HlsPackagingRetentionPolicy retentionPolicy;
    @Autowired private MediaHlsIncrementalRenditionContractService incrementalContractService;
    @Autowired private ClockPort clockPort;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterAll
    void cleanupSyntheticFixturesAndReleaseLease() {
        try {
            cleanupAssetsFromMySql(jdbcTemplate, createdAssetIds);
        } finally {
            for (Path dir : tempDirsToClean) {
                deleteDirectoryQuietly(dir);
            }
            if (heldLease != null) {
                heldLease.close();
                heldLease = null;
            }
        }
    }

    // =========================================================================
    // Mandatory Section 1 Acceptance: 3840x2160 + 2160p-only + EFFICIENT_H264_V1 + REAL 2-JVM Restart
    // =========================================================================
    @Test
    @DisplayName("Section 1 (Real 4K Efficient + Real 2-JVM Restart): 3840x2160 2160p-only efficient-h264-v1 -> 403 upload -> JVM #1 exits -> JVM #2 adopts checkpoint via real JPA/MySQL with 0 re-encodes -> atomic commit -> cleanup")
    void real4kEfficientProfileCheckpointRecoveryAcrossRealJvmRestart() throws Exception {
        Assumptions.assumeTrue(isFfmpegAvailable(), "ffmpeg must be available on PATH for real 4K efficient acceptance");

        Path tempRoot = Files.createTempDirectory("kiemlai-fix02-4k-2jvm-accept-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path fakeR2Root = Files.createDirectories(tempRoot.resolve("fake-r2"));
        Path synthetic4kMp4 = tempRoot.resolve("synthetic-3840x2160-2s.mp4");
        generateSyntheticMp4(synthetic4kMp4, 3840, 2160, 2, "0x1a2b3c");

        byte[] mp4Bytes = Files.readAllBytes(synthetic4kMp4);
        ContentHash mp4Sha = sha256(mp4Bytes);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        Instant now = clockPort.now();

        // Persist real MediaAsset + MediaAssetVersion in localhost:3306/kiemlai_test
        assetRepository.save(MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "fix02-4k-2jvm", now, now
        ));
        versionRepository.save(MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-3840x2160-2s.mp4")),
                null, mp4Sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), mp4Bytes.length,
                "synthetic-3840x2160-2s.mp4", now
        ));

        // ---------------------------------------------------------------------
        // Child JVM #1: Enqueue 2160p-only efficient-h264-v1 -> Real FFmpeg -> Seal Checkpoint -> 403 Upload Failure -> Exit JVM
        // ---------------------------------------------------------------------
        Path resultFile1 = tempRoot.resolve("phase1-result.properties");
        SubprocessOutcome p1 = runIsolatedRecoveryChildJvm(
                "PHASE1_ENCODE_AND_FAIL_403",
                assetId, versionId, synthetic4kMp4, mp4Sha.value(), mp4Bytes.length,
                scratchRoot, fakeR2Root, resultFile1
        );
        assertThat(p1.exitCode())
                .as("Child JVM #1 must succeed and exit cleanly. Output:\n%s", p1.output())
                .isEqualTo(0);
        assertThat(resultFile1)
                .as("Child JVM #1 must write result file. Output:\n%s", p1.output())
                .exists();

        Properties r1 = loadProperties(resultFile1);
        UUID job1Id = UUID.fromString(r1.getProperty("jobId"));
        assertThat(r1.getProperty("outcomeStatus")).isEqualTo("PERMANENT_FAILURE");
        assertThat(Integer.parseInt(r1.getProperty("videoEncodeCount"))).isEqualTo(1);
        assertThat(r1.getProperty("ffmpegCommand")).contains(
                "-preset slow", "-crf:v:0 25", "-maxrate:v:0 8500k", "-bufsize:v:0 17000k",
                "-threads:v:0 4", "ref=4:threads=4:lookahead_threads=1", "-hls_time 8",
                "-avoid_negative_ts make_zero", "name:2160p"
        );
        assertThat(r1.getProperty("checkpointPresentOnDisk")).isEqualTo("true");
        String initialAttemptFenceToken = r1.getProperty("stagingAttemptFenceToken");
        assertThat(initialAttemptFenceToken).isNotBlank();

        // Directly inspect real MySQL from parent JVM after Child JVM #1 completely terminated
        MediaVideoPackagingJob failedDbJob = jobRepository.findById(job1Id).orElseThrow();
        assertThat(failedDbJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.FAILED);
        assertThat(failedDbJob.getEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(failedDbJob.getRequestedRenditions()).isEqualTo("2160p");
        HlsPackagingProgressSnapshot failedSnap = HlsPackagingProgressSnapshot.fromJsonOrNull(failedDbJob.getProgressJson());
        assertThat(failedSnap).isNotNull();
        assertThat(failedSnap.checkpointRetained()).isTrue();
        assertThat(failedSnap.detailStage()).isEqualTo("UPLOAD_FAILED_CHECKPOINT_RETAINED");
        assertThat(failedSnap.failedPhase()).isEqualTo("UPLOADING_VIDEO");

        // ---------------------------------------------------------------------
        // Child JVM #2 (Brand-new OS JVM Process): Retry via Contract -> Adopt Checkpoint -> Rotate STAGING Fence via Real JPA/MySQL -> 0 FFmpeg -> Atomic Commit -> Cleanup
        // ---------------------------------------------------------------------
        Path resultFile2 = tempRoot.resolve("phase2-result.properties");
        SubprocessOutcome p2 = runIsolatedRecoveryChildJvm(
                "PHASE2_RETRY_ADOPT_AND_PUBLISH",
                assetId, versionId, synthetic4kMp4, mp4Sha.value(), mp4Bytes.length,
                scratchRoot, fakeR2Root, resultFile2
        );
        assertThat(p2.exitCode())
                .as("Child JVM #2 must adopt checkpoint and publish cleanly. Output:\n%s", p2.output())
                .isEqualTo(0);
        assertThat(resultFile2)
                .as("Child JVM #2 must write result file. Output:\n%s", p2.output())
                .exists();

        Properties r2 = loadProperties(resultFile2);
        UUID job2Id = UUID.fromString(r2.getProperty("jobId"));
        assertThat(job2Id).isNotEqualTo(job1Id);
        assertThat(r2.getProperty("outcomeStatus")).isEqualTo("SUCCESS");
        assertThat(Integer.parseInt(r2.getProperty("videoEncodeCount")))
                .as("Child JVM #2 MUST launch ZERO video encoders after real JVM restart")
                .isEqualTo(0);
        assertThat(r2.getProperty("checkpointPresentAfterCommit")).isEqualTo("false");

        // Directly verify committed state in real MySQL from parent JVM
        MediaVideoPackagingJob succeededJob = jobRepository.findById(job2Id).orElseThrow();
        assertThat(succeededJob.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        var readyPkgOpt = trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS);
        assertThat(readyPkgOpt).isPresent();
        assertThat(readyPkgOpt.get().encodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1.id());

        List<MediaHlsVideoRendition> verifiedRenditions = renditionPort.findVerifiedByAssetAndSourceVersion(assetId, versionId);
        assertThat(verifiedRenditions).hasSize(1);
        MediaHlsVideoRendition r4k = verifiedRenditions.get(0);
        assertThat(r4k.getStatus()).isEqualTo(HlsVideoRenditionStatus.VERIFIED_AVAILABLE);
        assertThat(r4k.getQualityTier()).isEqualTo("2160p");
        assertThat(r4k.getEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(r4k.getActualWidth()).isEqualTo(3840);
        assertThat(r4k.getActualHeight()).isEqualTo(2160);
        assertThat(r4k.getAttemptFenceToken())
                .as("F-01: Real JPA/MySQL must have rotated STAGING attempt_fence_token from JVM #1 to JVM #2")
                .isNotEqualTo(initialAttemptFenceToken);

        IncrementalRenditionStatusDTO finalStatus = incrementalContractService.getIncrementalRenditionStatus(assetId, false);
        assertThat(finalStatus.activeVideoPackageId()).isEqualTo(readyPkgOpt.get().id());
        assertThat(finalStatus.currentAvailableTiers()).containsExactly("2160p");

        // Verify uploaded HLS objects exist in isolated fake-r2 root and local checkpoint is cleaned up
        try (var stream = Files.walk(fakeR2Root)) {
            List<Path> uploadedFiles = stream.filter(Files::isRegularFile).toList();
            assertThat(uploadedFiles).anySatisfy(p -> assertThat(p.getFileName().toString()).isEqualTo("master.m3u8"));
            assertThat(uploadedFiles).anySatisfy(p -> assertThat(p.getFileName().toString()).isEqualTo("playlist.m3u8"));
            assertThat(uploadedFiles).anySatisfy(p -> assertThat(p.getFileName().toString()).endsWith(".m4s"));
        }
        System.out.printf("FIX02_FINAL01_4K_2JVM_ACCEPT_OK: job1=%s job2=%s pkg=%s res=%dx%d profile=%s jvm1Encodes=%s jvm2Encodes=%s fenceRotated=%s->%s%n",
                job1Id, job2Id, readyPkgOpt.get().id(), r4k.getActualWidth(), r4k.getActualHeight(),
                r4k.getEncodingProfile().id(), r1.getProperty("videoEncodeCount"), r2.getProperty("videoEncodeCount"),
                initialAttemptFenceToken, r4k.getAttemptFenceToken());
    }

    // =========================================================================
    // Preserved Fast Same-JVM 720p COMPAT_H264_V1 Real-MySQL Smoke Coverage
    // =========================================================================
    @Test
    @DisplayName("Preserved Same-JVM Smoke: 1280x720 compat-h264-v1 real JPA/MySQL checkpoint recovery")
    void compat720pSameProcessCheckpointRecovery() throws Exception {
        Assumptions.assumeTrue(isFfmpegAvailable(), "ffmpeg must be available on PATH");

        Path tempRoot = Files.createTempDirectory("kiemlai-fix02-720p-samejvm-");
        tempDirsToClean.add(tempRoot);
        Path scratchRoot = Files.createDirectories(tempRoot.resolve("scratch"));
        Path fakeR2Root = Files.createDirectories(tempRoot.resolve("fake-r2"));
        Path synthetic720Mp4 = tempRoot.resolve("synthetic-1280x720-2s.mp4");
        generateSyntheticMp4(synthetic720Mp4, 1280, 720, 2, "0x223344");
        byte[] mp4Bytes = Files.readAllBytes(synthetic720Mp4);
        ContentHash mp4Sha = sha256(mp4Bytes);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        createdAssetIds.add(assetId);
        Instant now = clockPort.now();

        assetRepository.save(MediaAsset.rehydrate(
                assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "fix02-720p-samejvm", now, now
        ));
        versionRepository.save(MediaAssetVersion.rehydrate(
                versionId, assetId, 1,
                StorageLocation.of(StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-1280x720-2s.mp4")),
                null, mp4Sha, ContentHashStatus.SERVER_COMPUTED, MimeType.of("video/mp4"), mp4Bytes.length,
                "synthetic-1280x720-2s.mp4", now
        ));

        var req1 = incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetId, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "fix02-720-run-1")
        );
        AtomicBoolean fail403 = new AtomicBoolean(true);
        HlsDualDestinationStoragePort controlledStorage = new FilesystemControlledStoragePort(fakeR2Root, fail403);
        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, "5m", "30s",
                scratchRoot.toString(), 64L * 1024 * 1024, "ultrafast", 2,
                HlsEncodingProfile.COMPAT_H264_V1.id(), "300m", "360m", "420m"
        );
        CountingFfmpegPackagingEngine engine1 = createCountingEngine(pkgProps);
        HlsLocalEncodeCheckpointStore cpStore1 = new HlsLocalEncodeCheckpointStore(scratchRoot, engine1.scratchOwnership(), clockPort);
        HlsStorageHealthGate healthGate = new HlsStorageHealthGate(clockPort);

        ProcessClaimedHybridHlsPackagingLeaseUseCase processor1 = buildProcessor(
                assetId, versionId, synthetic720Mp4, mp4Sha, mp4Bytes.length, engine1, controlledStorage, cpStore1, healthGate,
                trackPackagePort, renditionPort, publicationUseCase, retentionPolicy, failJobUseCase, clockPort
        );
        ClaimedVideoPackagingLease lease1 = claimJobUseCase.claimNext(
                "worker-720-1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease1.jobId()).isEqualTo(req1.jobId());

        var out1 = processor1.process(lease1, "worker-720-1", new SupervisedHlsPackagingLeaseGuard(
                lease1.jobId(), "worker-720-1", lease1.leaseGeneration(), lease1.leaseExpiresAt(), Duration.ofSeconds(15), clockPort
        ));
        assertThat(out1.status()).isEqualTo(HlsPackagingOutcomeStatus.PERMANENT_FAILURE);
        assertThat(engine1.videoEncodeCount()).isEqualTo(1);

        fail403.set(false);
        healthGate.reset();
        CountingFfmpegPackagingEngine engine2 = createCountingEngine(pkgProps);
        HlsLocalEncodeCheckpointStore cpStore2 = new HlsLocalEncodeCheckpointStore(scratchRoot, engine2.scratchOwnership(), clockPort);
        ProcessClaimedHybridHlsPackagingLeaseUseCase processor2 = buildProcessor(
                assetId, versionId, synthetic720Mp4, mp4Sha, mp4Bytes.length, engine2, controlledStorage, cpStore2, healthGate,
                trackPackagePort, renditionPort, publicationUseCase, retentionPolicy, failJobUseCase, clockPort
        );
        var req2 = incrementalContractService.requestInitialImmutablePublication(
                new InitialImmutablePublicationRequest(assetId, List.of("720p"), HlsEncodingProfile.COMPAT_H264_V1.id(), "fix02-720-run-2")
        );
        ClaimedVideoPackagingLease lease2 = claimJobUseCase.claimNext(
                "worker-720-2", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public", 2, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.jobId()).isEqualTo(req2.jobId());

        var out2 = processor2.process(lease2, "worker-720-2", new SupervisedHlsPackagingLeaseGuard(
                lease2.jobId(), "worker-720-2", lease2.leaseGeneration(), lease2.leaseExpiresAt(), Duration.ofSeconds(15), clockPort
        ));
        assertThat(out2.status()).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(engine2.videoEncodeCount()).isEqualTo(0);
        assertThat(trackPackagePort.findReadyPackage(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isPresent();
        assertThat(cpStore2.hasRetainedCheckpointForAssetVersion(assetId, versionId)).isFalse();
    }

    // =========================================================================
    // Isolated Child JVM Entry Point for True Process-Restart Acceptance
    // =========================================================================
    public static final class RealJvmCheckpointRecoveryRunnerMain {

        public static void main(String[] args) throws Exception {
            String phase = args[0];
            String jdbcUrl = args[1];
            String dbUser = args[2];
            UUID assetId = UUID.fromString(args[3]);
            UUID versionId = UUID.fromString(args[4]);
            Path mp4Path = Path.of(args[5]);
            ContentHash mp4Sha = ContentHash.of(args[6]);
            long mp4Size = Long.parseLong(args[7]);
            Path scratchRoot = Path.of(args[8]);
            Path fakeR2Root = Path.of(args[9]);
            Path resultFile = Path.of(args[10]);

            String dbPass = System.getenv("TEST_MYSQL_PASS");
            if (dbPass == null || dbPass.isBlank()) {
                throw new IllegalStateException("TEST_MYSQL_PASS env var required for isolated child JVM runner.");
            }

            Map<String, String> props = Map.ofEntries(
                    Map.entry("DB_URL", jdbcUrl),
                    Map.entry("DB_USERNAME", dbUser),
                    Map.entry("DB_PASSWORD", dbPass),
                    Map.entry("spring.datasource.url", jdbcUrl),
                    Map.entry("spring.datasource.username", dbUser),
                    Map.entry("spring.datasource.password", dbPass),
                    Map.entry("spring.flyway.enabled", "false"),
                    Map.entry("spring.devtools.restart.enabled", "false"),
                    Map.entry("spring.devtools.livereload.enabled", "false"),
                    Map.entry("spring.jpa.hibernate.ddl-auto", "validate"),
                    Map.entry("spring.jpa.open-in-view", "false"),
                    Map.entry("media.hls.incremental-renditions.enabled", "true"),
                    Map.entry("media.hls.packaging.enabled", "false"),
                    Map.entry("media.hls.worker.enabled", "false"),
                    Map.entry("media.hls.hybrid.storage.enabled", "false"),
                    Map.entry("media.hls.storage.r2.enabled", "false"),
                    Map.entry("media.hls.hybrid.playback.enabled", "true"),
                    Map.entry("media.hls.hybrid.playback.active-key-id", "k-fix02-mysql"),
                    Map.entry("media.hls.hybrid.playback.signing-keys.k-fix02-mysql", "synthetic-fix02-mysql-signing-secret-only-32bytes"),
                    Map.entry("media.hls.hybrid.playback.public-cdn-base-url", "https://cdn.kiemlai.test"),
                    Map.entry("media.hls.hybrid.playback.private-worker-base-url", "https://hls-worker.kiemlai.test"),
                    Map.entry("identity.password-reset.token-cleanup.schedule.enabled", "false"),
                    Map.entry("app.base-url", "https://kiemlai.test.local"),
                    Map.entry("security.remember-me.key", "fix02-synthetic-remember-me-key-only-000111"),
                    Map.entry("spring.security.oauth2.client.registration.google.client-id", "fix02-synthetic-client-id"),
                    Map.entry("spring.security.oauth2.client.registration.google.client-secret", "fix02-synthetic-client-secret"),
                    Map.entry("spring.mail.host", "127.0.0.1"),
                    Map.entry("spring.mail.port", "2525"),
                    Map.entry("spring.mail.username", "fix02-disabled@example.test"),
                    Map.entry("spring.mail.password", "fix02-synthetic-mail-disabled")
            );
            props.forEach(System::setProperty);

            try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(KiemLaiApplication.class, IsolatedNoR2TestConfig.class)
                    .web(WebApplicationType.NONE)
                    .run()) {

                MediaHlsIncrementalRenditionContractService contractService = ctx.getBean(MediaHlsIncrementalRenditionContractService.class);
                ClaimMediaVideoPackagingJobUseCase claimUseCase = ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class);
                CompleteVerifiedIncrementalHlsPublicationUseCase pubUseCase = ctx.getBean(CompleteVerifiedIncrementalHlsPublicationUseCase.class);
                FailMediaVideoPackagingJobUseCase failUseCase = ctx.getBean(FailMediaVideoPackagingJobUseCase.class);
                HlsPackagingRetentionPolicy retPolicy = ctx.getBean(HlsPackagingRetentionPolicy.class);
                MediaHlsTrackPackagePort trackPort = ctx.getBean(MediaHlsTrackPackagePort.class);
                MediaHlsVideoRenditionPort rndPort = ctx.getBean(MediaHlsVideoRenditionPort.class);
                ClockPort clock = ctx.getBean(ClockPort.class);

                HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                        true, "ffmpeg", "ffprobe", 1, 4, "60m", "30s",
                        scratchRoot.toString(), 64L * 1024 * 1024, "slow", 8,
                        HlsEncodingProfile.EFFICIENT_H264_V1.id(), "300m", "360m", "420m"
                );
                CountingFfmpegPackagingEngine countingEngine = createCountingEngine(pkgProps);
                HlsLocalEncodeCheckpointStore cpStore = new HlsLocalEncodeCheckpointStore(scratchRoot, countingEngine.scratchOwnership(), clock);
                HlsStorageHealthGate healthGate = new HlsStorageHealthGate(clock);

                boolean inject403 = "PHASE1_ENCODE_AND_FAIL_403".equals(phase);
                FilesystemControlledStoragePort controlledStorage =
                        new FilesystemControlledStoragePort(fakeR2Root, new AtomicBoolean(inject403));

                ProcessClaimedHybridHlsPackagingLeaseUseCase processor = buildProcessor(
                        assetId, versionId, mp4Path, mp4Sha, mp4Size, countingEngine, controlledStorage, cpStore, healthGate,
                        trackPort, rndPort, pubUseCase, retPolicy, failUseCase, clock
                );

                String idempotencyKey = inject403 ? "fix02-4k-2jvm-p1-" + assetId : "fix02-4k-2jvm-p2-" + assetId;
                String workerId = inject403 ? "worker-4k-jvm1" : "worker-4k-jvm2";

                var req = contractService.requestInitialImmutablePublication(
                        new InitialImmutablePublicationRequest(
                                assetId, List.of("2160p"), HlsEncodingProfile.EFFICIENT_H264_V1.id(), idempotencyKey
                        )
                );
                ClaimedVideoPackagingLease lease = claimUseCase.claimNext(
                        workerId, Duration.ofMinutes(10), StorageProviderId.of("r2-hls"),
                        "kiemlai-hls-public", 8, MediaVideoPackagingMode.HYBRID
                ).orElseThrow(() -> new IllegalStateException("Expected claimable job for " + phase));
                if (!lease.jobId().equals(req.jobId())) {
                    throw new IllegalStateException("Claimed unexpected job " + lease.jobId() + " != " + req.jobId());
                }

                var outcome = processor.process(lease, workerId, new SupervisedHlsPackagingLeaseGuard(
                        lease.jobId(), workerId, lease.leaseGeneration(), lease.leaseExpiresAt(), Duration.ofSeconds(15), clock
                ));

                Properties out = new Properties();
                out.setProperty("phase", phase);
                out.setProperty("jobId", lease.jobId().toString());
                out.setProperty("outcomeStatus", outcome.status().name());
                out.setProperty("videoEncodeCount", String.valueOf(countingEngine.videoEncodeCount()));
                out.setProperty("ffmpegCommand", countingEngine.lastCommandJoined());
                if (inject403) {
                    boolean cpPresent = cpStore.hasRetainedCheckpointForAssetVersion(assetId, versionId);
                    out.setProperty("checkpointPresentOnDisk", String.valueOf(cpPresent));
                    JdbcTemplate childJdbc = ctx.getBean(JdbcTemplate.class);
                    List<String> fences = childJdbc.queryForList(
                            "SELECT attempt_fence_token FROM media_hls_video_renditions WHERE asset_id = ? AND source_version_id = ? AND status = 'STAGING'",
                            String.class,
                            assetId.toString(),
                            versionId.toString()
                    );
                    out.setProperty("stagingAttemptFenceToken", fences.isEmpty() ? "" : fences.get(0));
                } else {
                    boolean cpAfter = cpStore.hasRetainedCheckpointForAssetVersion(assetId, versionId);
                    out.setProperty("checkpointPresentAfterCommit", String.valueOf(cpAfter));
                }
                try (var w = Files.newBufferedWriter(resultFile, StandardCharsets.UTF_8)) {
                    out.store(w, "MS08-FIX02-FINAL01 Isolated Child JVM Result");
                }
            }
        }
    }

    // =========================================================================
    // Counting LocalFfmpegHlsPackagingEngine & Filesystem-backed Controlled R2 Storage
    // =========================================================================
    static final class CountingFfmpegPackagingEngine extends LocalFfmpegHlsPackagingEngine {
        private final AtomicInteger videoEncodeInvocations = new AtomicInteger(0);
        private final AtomicReference<List<String>> lastCommand = new AtomicReference<>(List.of());

        CountingFfmpegPackagingEngine(
                HlsPackagingProperties properties,
                HlsFfmpegExecutionGate gate,
                FfprobeMediaSourceProbe probe,
                FfmpegHlsPackager packager,
                LocalHlsPackageVerifier verifier
        ) {
            super(properties, gate, probe, packager, verifier);
        }

        @Override
        public LocalHlsPackagingResult packageVideoOnlySource(
                Path sourceFile,
                int segmentDurationSeconds,
                HlsLadderPlanner.Below720Policy below720Policy,
                HlsLadderPlanner.HdrPolicy hdrPolicy,
                HlsRequestedRenditions requestedRenditions,
                HlsStorageKeyFormat keyFormat,
                HlsPackagingProgressTracker progressTracker,
                BooleanSupplier cancelRequested,
                HlsEncodingProfile encodingProfile,
                String effectiveX264Preset
        ) throws IOException, InterruptedException, TimeoutException {
            videoEncodeInvocations.incrementAndGet();
            LocalHlsPackagingResult res = super.packageVideoOnlySource(
                    sourceFile, segmentDurationSeconds, below720Policy, hdrPolicy, requestedRenditions,
                    keyFormat, progressTracker, cancelRequested, encodingProfile, effectiveX264Preset
            );
            if (res != null && res.ffmpegCommand() != null) {
                lastCommand.set(res.ffmpegCommand());
            }
            return res;
        }

        int videoEncodeCount() {
            return videoEncodeInvocations.get();
        }

        String lastCommandJoined() {
            return String.join(" ", lastCommand.get());
        }
    }

    static class FilesystemControlledStoragePort implements HlsDualDestinationStoragePort {
        private final Path rootDirOrNull;
        private final AtomicBoolean failUpload403;

        FilesystemControlledStoragePort(Path rootDirOrNull, AtomicBoolean failUpload403) {
            this.rootDirOrNull = rootDirOrNull;
            this.failUpload403 = failUpload403;
        }

        @Override
        public String configuredBucketFor(HlsStorageDestination destination) {
            return destination == HlsStorageDestination.PRIVATE_HLS ? "kiemlai-hls-private" : "kiemlai-hls-public";
        }

        @Override
        public Optional<String> resolvePublicCdnBaseUrl() {
            return Optional.of("https://cdn.kiemlai.test");
        }

        @Override
        public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
            throw new UnsupportedOperationException("Not used in immutable rendition acceptance.");
        }

        @Override
        public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command) {
            throw new UnsupportedOperationException("Not used in immutable rendition acceptance.");
        }

        @Override
        public HlsStorageCapabilityProbeResult verifyBucketWriteReadDeleteCapability(
                HlsStorageDestination destination,
                BooleanSupplier abortCheck
        ) {
            return new HlsStorageCapabilityProbeResult(
                    destination, configuredBucketFor(destination),
                    true, true, true, true, "_preflight/ok", null, "Controlled fake preflight OK"
            );
        }

        @Override
        public HlsRenditionUploadResult uploadImmutableRendition(HlsRenditionUploadCommand cmd) {
            if (failUpload403.get()) {
                throw new HlsStorageAuthorizationException(
                        403, "AccessDenied", configuredBucketFor(cmd.destination()),
                        "PutObject", cmd.renditionPrefix().value(), "Controlled simulated R2 403 upload failure"
                );
            }
            long total = 0L;
            ContentHash plSha = null;
            ContentHash initSha = null;
            try {
                for (RenditionObjectToUpload obj : cmd.objects()) {
                    byte[] bytes = Files.readAllBytes(obj.localFilePath());
                    writeObject(obj.objectKey().value(), bytes);
                    total += bytes.length;
                    if ("playlist.m3u8".equals(obj.relativePath())) plSha = obj.sha256();
                    if (obj.relativePath().startsWith("init")) initSha = obj.sha256();
                }
            } catch (IOException ex) {
                throw new IllegalStateException("Controlled fake storage write failed", ex);
            }
            return new HlsRenditionUploadResult(
                    cmd.renditionPrefix(), plSha, initSha, cmd.expectedInventory().canonicalInventoryDigest(),
                    cmd.objects().size(), total, cmd.objects().size(), 1, 2, Instant.now()
            );
        }

        @Override
        public void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl) {
            try {
                writeObject(objectKey.value(), contentBytes);
            } catch (IOException ex) {
                throw new IllegalStateException("Controlled fake text write failed", ex);
            }
        }

        @Override
        public RemoteObjectDigestResult inspectRemoteObjectDigest(
                HlsStorageDestination destination,
                String bucketName,
                StorageKey objectKey,
                ContentHash expectedSha256
        ) {
            byte[] bytes = readObjectOrNull(objectKey.value());
            if (bytes == null) {
                return new RemoteObjectDigestResult(false, 0L, null, 1, "missing");
            }
            return new RemoteObjectDigestResult(true, bytes.length, sha256Unchecked(bytes), 1, "ok");
        }

        @Override
        public HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand cmd) {
            HlsRenditionObjectInventory inv = cmd.expectedInventory();
            List<String> missing = new ArrayList<>();
            long total = 0L;
            ContentHash plSha = null;
            ContentHash initSha = null;
            for (HlsRenditionObjectInventory.Entry e : inv.entries()) {
                byte[] b = readObjectOrNull(cmd.renditionPrefix().value() + e.relativePath());
                if (b == null) {
                    missing.add(e.relativePath());
                } else {
                    total += b.length;
                    if ("playlist.m3u8".equals(e.relativePath())) plSha = sha256Unchecked(b);
                    if (e.relativePath().startsWith("init")) initSha = sha256Unchecked(b);
                }
            }
            return new HlsRemoteRenditionInspection(
                    missing.isEmpty() ? RemoteInspectionStatus.COMPLETE_MATCH : RemoteInspectionStatus.MISSING_OBJECTS,
                    cmd.renditionPrefix(), inv.objectCount() - missing.size(), total,
                    missing.isEmpty(), missing.isEmpty(), missing.isEmpty(),
                    plSha, initSha, missing, List.of(), List.of(), 1, 2, Instant.now(), "ok"
            );
        }

        private void writeObject(String key, byte[] bytes) throws IOException {
            if (rootDirOrNull == null) {
                return;
            }
            Path dest = rootDirOrNull.resolve(key).normalize();
            Files.createDirectories(dest.getParent());
            Files.write(dest, bytes);
        }

        private byte[] readObjectOrNull(String key) {
            if (rootDirOrNull == null) {
                return null;
            }
            Path dest = rootDirOrNull.resolve(key).normalize();
            if (!Files.isRegularFile(dest)) {
                return null;
            }
            try {
                return Files.readAllBytes(dest);
            } catch (IOException ex) {
                return null;
            }
        }
    }

    // =========================================================================
    // Shared Helpers
    // =========================================================================
    static CountingFfmpegPackagingEngine createCountingEngine(HlsPackagingProperties props) {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        return new CountingFfmpegPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, new FfmpegHlsPackager(props, runner), new LocalHlsPackageVerifier(probe)
        );
    }

    static ProcessClaimedHybridHlsPackagingLeaseUseCase buildProcessor(
            UUID assetId,
            UUID versionId,
            Path mp4File,
            ContentHash mp4Sha,
            long mp4Size,
            LocalFfmpegHlsPackagingEngine engine,
            HlsDualDestinationStoragePort storagePort,
            HlsLocalEncodeCheckpointStore cpStore,
            HlsStorageHealthGate healthGate,
            MediaHlsTrackPackagePort trackPort,
            MediaHlsVideoRenditionPort rndPort,
            CompleteVerifiedIncrementalHlsPublicationUseCase pubUseCase,
            HlsPackagingRetentionPolicy retPolicy,
            FailMediaVideoPackagingJobUseCase failUseCase,
            ClockPort clock
    ) {
        HlsRenditionRemoteVerificationService remoteVerifier = new HlsRenditionRemoteVerificationService(storagePort, clock);
        IncrementalHlsRenditionCoordinator coordinator = new IncrementalHlsRenditionCoordinator(
                engine, storagePort, trackPort, rndPort, remoteVerifier, pubUseCase,
                clock, HlsStorageKeyFormat.V2, cpStore
        );
        HybridHlsAudioPackagingCoordinator audioCoord = new HybridHlsAudioPackagingCoordinator(
                engine, storagePort, trackPort, clock
        );
        ResolveMediaVideoSourceSnapshotUseCase resolveVideo = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
        when(resolveVideo.resolve(any())).thenReturn(new MediaVideoSourceSnapshot(
                assetId, versionId, 1, StorageProviderId.of("local-source"), StorageKey.of("local/" + mp4File.getFileName()),
                mp4Sha, ContentHashStatus.SERVER_COMPUTED, mp4Size, MimeType.of("video/mp4")
        ));
        MediaVideoSourceDownloadPort videoDl = mock(MediaVideoSourceDownloadPort.class);
        when(videoDl.downloadVerifiedSource(any())).thenAnswer(inv -> {
            MediaVideoSourceSnapshot snap = inv.getArgument(0);
            return new DownloadedSourceScope() {
                private boolean closed = false;
                @Override public Path sourceFile() { return mp4File; }
                @Override public MediaVideoSourceSnapshot snapshot() { return snap; }
                @Override public ContentHash verifiedSha256() { return mp4Sha; }
                @Override public long verifiedSizeBytes() { return mp4Size; }
                @Override public boolean isClosed() { return closed; }
                @Override public void close() { closed = true; }
            };
        });
        return new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                resolveVideo, mock(ResolveMediaAudioSourceSnapshotUseCase.class),
                videoDl, mock(MediaAudioSourceDownloadPort.class),
                audioCoord, trackPort, List.of(), retPolicy, failUseCase,
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                new HlsPackagingArtifactLimits(500, 50_000_000L, Duration.ofSeconds(5), Duration.ofSeconds(30)),
                coordinator, healthGate
        );
    }

    private record SubprocessOutcome(int exitCode, String output) {}

    private SubprocessOutcome runIsolatedRecoveryChildJvm(
            String phase,
            UUID assetId,
            UUID versionId,
            Path mp4Path,
            String mp4ShaHex,
            long mp4Size,
            Path scratchRoot,
            Path fakeR2Root,
            Path resultFile
    ) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaBin, "-Xms128m", "-Xmx512m",
                "-Dspring.devtools.restart.enabled=false",
                "-Dspring.devtools.livereload.enabled=false",
                "-cp", classpath,
                RealJvmCheckpointRecoveryRunnerMain.class.getName(),
                phase,
                validatedTarget.jdbcUrl(),
                validatedTarget.user(),
                assetId.toString(),
                versionId.toString(),
                mp4Path.toAbsolutePath().toString(),
                mp4ShaHex,
                String.valueOf(mp4Size),
                scratchRoot.toAbsolutePath().toString(),
                fakeR2Root.toAbsolutePath().toString(),
                resultFile.toAbsolutePath().toString()
        );
        // Pass password strictly via child environment variable (never CLI args, never printed/persisted)
        pb.environment().put("TEST_MYSQL_PASS", validatedTarget.password());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        byte[] rawOut = proc.getInputStream().readAllBytes();
        boolean finished = proc.waitFor(180, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            throw new IllegalStateException("Child JVM timed out in phase " + phase);
        }
        return new SubprocessOutcome(proc.exitValue(), new String(rawOut, StandardCharsets.UTF_8));
    }

    static Properties loadProperties(Path file) throws IOException {
        Properties p = new Properties();
        try (var r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return p;
    }

    static void cleanupAssetsFromMySql(JdbcTemplate jdbc, List<UUID> assetIds) {
        if (jdbc == null || assetIds == null || assetIds.isEmpty()) {
            return;
        }
        for (UUID aid : assetIds) {
            String s = aid.toString();
            jdbc.update("DELETE FROM media_hls_audio_binding_history WHERE audio_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?) OR from_video_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?) OR to_video_package_id IN (SELECT id FROM media_hls_track_packages WHERE asset_id = ?)", s, s, s);
            jdbc.update("DELETE FROM media_hls_package_rendition_refs WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_hls_video_renditions WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_video_packaging_jobs WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_asset_versions WHERE asset_id = ?", s);
            jdbc.update("DELETE FROM media_assets WHERE id = ?", s);
        }
    }

    static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    static boolean isFfmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    static void generateSyntheticMp4(Path output, int width, int height, int durationSec, String hexColor) throws Exception {
        Process p = new ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "color=c=" + hexColor + ":s=" + width + "x" + height + ":d=" + durationSec + ":r=24",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", output.toString()
        ).redirectErrorStream(true).start();
        byte[] err = p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("Failed generating synthetic MP4 " + width + "x" + height + ": " + new String(err, StandardCharsets.UTF_8));
        }
    }

    static ContentHash sha256(byte[] data) throws Exception {
        return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
    }

    static ContentHash sha256Unchecked(byte[] data) {
        try {
            return sha256(data);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
