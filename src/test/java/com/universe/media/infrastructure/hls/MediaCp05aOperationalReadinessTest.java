package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsDualDestinationStorageAdapter;
import com.universe.media.infrastructure.storage.r2hls.R2HlsPackageStorageAdapter;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MS08 CP05-A: Operational Readiness, Worker Source-Locality, Capacity & R2 Caching Tests")
class MediaCp05aOperationalReadinessTest {

    private static final Instant T0 = Instant.parse("2026-12-09T02:00:00Z");
    private static final StorageProviderId LOCAL_SOURCE = LocalFirstSourceStorageProperties.PROVIDER_ID;
    private static final StorageProviderId CLOUD_R2_MOVIE = StorageProviderId.of("r2-movie");
    private static final StorageProviderId CLOUD_B2 = StorageProviderId.of("b2");
    private static final StorageProviderId R2_HLS = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    private static final String PUBLIC_BUCKET = "kiemlai-hls-public-test";
    private static final String PRIVATE_BUCKET = "kiemlai-hls-private-test";
    private static final String ENDPOINT = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";

    // =========================================================================
    // A1 — Flyway, HikariCP & Cloud HTTPS / Proxy Properties (AUD-11 / AUD-18)
    // =========================================================================

    @Test
    @DisplayName("A1: application.properties preserves safe defaults and honors env overrides for Flyway, HikariCP, and Cloud HTTPS headers")
    void applicationPropertiesSupportsSafeDefaultsAndRoleOverrides() {
        newApplicationPropertiesRunner(Map.of()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var env = ctx.getEnvironment();
            assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("true");
            assertThat(env.getProperty("spring.flyway.baseline-on-migrate")).isEqualTo("true");

            int maxPool = env.getRequiredProperty("spring.datasource.hikari.maximum-pool-size", Integer.class);
            int minIdle = env.getRequiredProperty("spring.datasource.hikari.minimum-idle", Integer.class);
            long connTimeout = env.getRequiredProperty("spring.datasource.hikari.connection-timeout", Long.class);
            long idleTimeout = env.getRequiredProperty("spring.datasource.hikari.idle-timeout", Long.class);
            long keepalive = env.getRequiredProperty("spring.datasource.hikari.keepalive-time", Long.class);
            long maxLifetime = env.getRequiredProperty("spring.datasource.hikari.max-lifetime", Long.class);

            assertThat(maxPool).isEqualTo(10);
            assertThat(minIdle).isEqualTo(2).isLessThanOrEqualTo(maxPool);
            assertThat(connTimeout).isEqualTo(30000L);
            assertThat(idleTimeout).isEqualTo(300000L).isLessThan(maxLifetime);
            assertThat(keepalive).isEqualTo(120000L).isGreaterThanOrEqualTo(30000L).isLessThan(maxLifetime);
            assertThat(maxLifetime).isEqualTo(1200000L);

            assertThat(env.getProperty("server.servlet.session.cookie.secure")).isEqualTo("false");
            assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("none");
            assertThat(env.getProperty("media.hls.worker.source-locality-mode")).isEqualTo("AUTO");
            assertThat(env.getProperty("media.hls.hybrid.storage.max-verification-count")).isEqualTo("5000");
        });

        Map<String, Object> roleCOverrides = new LinkedHashMap<>();
        roleCOverrides.put("SPRING_FLYWAY_ENABLED", "false");
        roleCOverrides.put("SPRING_FLYWAY_BASELINE_ON_MIGRATE", "false");
        roleCOverrides.put("DB_POOL_MAX_SIZE", "6");
        roleCOverrides.put("DB_POOL_MIN_IDLE", "1");
        roleCOverrides.put("DB_POOL_CONNECTION_TIMEOUT_MS", "15000");
        roleCOverrides.put("DB_POOL_IDLE_TIMEOUT_MS", "240000");
        roleCOverrides.put("DB_POOL_KEEPALIVE_TIME_MS", "90000");
        roleCOverrides.put("DB_POOL_MAX_LIFETIME_MS", "900000");
        roleCOverrides.put("SERVER_SERVLET_SESSION_COOKIE_SECURE", "true");
        roleCOverrides.put("SERVER_FORWARD_HEADERS_STRATEGY", "framework");
        roleCOverrides.put("REMEMBER_ME_SECURE_COOKIE", "true");
        roleCOverrides.put("MEDIA_HLS_WORKER_SOURCE_LOCALITY_MODE", "LOCAL_FIRST_ONLY");
        roleCOverrides.put("MEDIA_HLS_HYBRID_STORAGE_MAX_VERIFICATION_COUNT", "20000");

        newApplicationPropertiesRunner(roleCOverrides).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var env = ctx.getEnvironment();
            assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("false");
            assertThat(env.getProperty("spring.flyway.baseline-on-migrate")).isEqualTo("false");
            assertThat(env.getProperty("spring.datasource.hikari.maximum-pool-size")).isEqualTo("6");
            assertThat(env.getProperty("spring.datasource.hikari.minimum-idle")).isEqualTo("1");
            assertThat(env.getProperty("spring.datasource.hikari.connection-timeout")).isEqualTo("15000");
            assertThat(env.getProperty("spring.datasource.hikari.idle-timeout")).isEqualTo("240000");
            assertThat(env.getProperty("spring.datasource.hikari.keepalive-time")).isEqualTo("90000");
            assertThat(env.getProperty("spring.datasource.hikari.max-lifetime")).isEqualTo("900000");
            assertThat(env.getProperty("server.servlet.session.cookie.secure")).isEqualTo("true");
            assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("framework");
            assertThat(env.getProperty("security.remember-me.secure-cookie")).isEqualTo("true");
            assertThat(env.getProperty("media.hls.worker.source-locality-mode")).isEqualTo("LOCAL_FIRST_ONLY");
            assertThat(env.getProperty("media.hls.hybrid.storage.max-verification-count")).isEqualTo("20000");
        });

        // Prove test-local isolation when a conflicting ambient CI-style systemEnvironment override is present
        // (without mutating global JVM system properties or OS process environment).
        Map<String, Object> conflictingAmbientEnv = Map.of(
                "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE", "3",
                "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE", "0"
        );
        new ApplicationContextRunner()
                .withInitializer(ctx -> {
                    MutablePropertySources sources = ctx.getEnvironment().getPropertySources();
                    sources.replace(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(
                                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                    new LinkedHashMap<>(conflictingAmbientEnv)
                            )
                    );
                    isolateApplicationPropertiesEnvironment(sources, Map.of());
                })
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    var env = ctx.getEnvironment();
                    assertThat(env.getRequiredProperty("spring.datasource.hikari.maximum-pool-size", Integer.class))
                            .isEqualTo(10);
                    assertThat(env.getRequiredProperty("spring.datasource.hikari.minimum-idle", Integer.class))
                            .isEqualTo(2);
                });
    }

    // =========================================================================
    // A2 — Worker Source-Locality Isolation (AUD-12)
    // =========================================================================

    @Test
    @DisplayName("A2: HlsWorkerSourceLocalityMode resolves fail-closed filters and rejects local-source capability mismatch")
    void sourceLocalityModeResolvesAndFailsClosedCorrectly() {
        HlsWorkerSourceLocalityFilter autoCloud = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(false);
        assertThat(autoCloud.matchMode()).isEqualTo(HlsWorkerSourceLocalityFilter.MatchMode.EXCLUDE);
        assertThat(autoCloud.matches(LOCAL_SOURCE)).isFalse();
        assertThat(autoCloud.matches(CLOUD_R2_MOVIE)).isTrue();
        assertThat(autoCloud.matches(CLOUD_B2)).isTrue();

        HlsWorkerSourceLocalityFilter autoLocal = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(true);
        assertThat(autoLocal.matchMode()).isEqualTo(HlsWorkerSourceLocalityFilter.MatchMode.INCLUDE_ONLY);
        assertThat(autoLocal.matches(LOCAL_SOURCE)).isTrue();
        assertThat(autoLocal.matches(CLOUD_R2_MOVIE)).isFalse();

        assertThatThrownBy(() -> HlsWorkerSourceLocalityMode.LOCAL_FIRST_ONLY.resolveFilter(false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.hls.local-first.enabled=true");

        assertThatThrownBy(() -> HlsWorkerSourceLocalityMode.ALL.resolveFilter(false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.hls.local-first.enabled=true");

        assertThat(HlsWorkerSourceLocalityMode.ALL.resolveFilter(true).isRestricted()).isFalse();
        assertThat(HlsWorkerSourceLocalityMode.CLOUD_ONLY.resolveFilter(true).matches(LOCAL_SOURCE)).isFalse();
        assertThat(HlsWorkerSourceLocalityMode.parse("local-first-only")).isEqualTo(HlsWorkerSourceLocalityMode.LOCAL_FIRST_ONLY);
        assertThatThrownBy(() -> HlsWorkerSourceLocalityMode.parse("UNKNOWN_MODE"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A2: Worker without local-first capability never claims, leases, increments attempts, or fails local-source jobs and does not starve eligible cloud jobs")
    void cloudWorkerIsolatesLocalSourceJobsWithoutStarvingCloudJobs() {
        InMemoryClaimFixture fixture = new InMemoryClaimFixture();

        // Older local-source job (also test expired lease on final attempt — must NOT be mutated by cloud worker!)
        SeededJob localPending = fixture.seedJob(LOCAL_SOURCE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(120));
        SeededJob localExpiredFinalAttempt = fixture.seedExpiredFinalAttemptJob(LOCAL_SOURCE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(60));
        // Younger eligible cloud job sitting behind local-source jobs
        SeededJob cloudJob = fixture.seedJob(CLOUD_R2_MOVIE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(10));

        HlsWorkerSourceLocalityFilter cloudOnly = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(false);
        Optional<ClaimedVideoPackagingLease> claimed = fixture.claimUseCase.claimNext(
                "cloud-worker-1",
                Duration.ofMinutes(5),
                R2_HLS,
                PUBLIC_BUCKET,
                6,
                MediaVideoPackagingMode.HYBRID,
                cloudOnly
        );

        assertThat(claimed).isPresent();
        assertThat(claimed.get().jobId()).isEqualTo(cloudJob.job.getId());

        // Verify local-source jobs were NOT touched (attemptCount, status, leaseOwner, lastError untouched)
        MediaVideoPackagingJob untouchedLocal = fixture.jobs.get(localPending.job.getId());
        assertThat(untouchedLocal.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(untouchedLocal.getAttemptCount()).isZero();
        assertThat(untouchedLocal.getLeaseOwner()).isNull();
        assertThat(untouchedLocal.getLastError()).isNull();

        MediaVideoPackagingJob untouchedExpired = fixture.jobs.get(localExpiredFinalAttempt.job.getId());
        assertThat(untouchedExpired.getStatus()).isEqualTo(MediaVideoPackagingJobStatus.LEASED);
        assertThat(untouchedExpired.getAttemptCount()).isEqualTo(3);
        assertThat(untouchedExpired.getLeaseOwner()).isEqualTo("prev-local-worker");
        assertThat(untouchedExpired.getLastError()).isNull();
    }

    @Test
    @DisplayName("A2: Local-first-only worker claims only local-source jobs without claiming cloud MP4 jobs or starving behind older cloud jobs")
    void localFirstWorkerClaimsOnlyLocalSourceJobsWithoutStarvation() {
        InMemoryClaimFixture fixture = new InMemoryClaimFixture();

        SeededJob olderCloudB2 = fixture.seedJob(CLOUD_B2, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(300));
        SeededJob olderCloudR2 = fixture.seedJob(CLOUD_R2_MOVIE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(200));
        SeededJob legacyLocal = fixture.seedJob(LOCAL_SOURCE, MediaVideoPackagingMode.LEGACY, T0.minusSeconds(150));
        SeededJob eligibleLocalHybrid = fixture.seedJob(LOCAL_SOURCE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(30));

        HlsWorkerSourceLocalityFilter localOnly = HlsWorkerSourceLocalityMode.AUTO.resolveFilter(true);
        Optional<ClaimedVideoPackagingLease> firstClaim = fixture.claimUseCase.claimNext(
                "workstation-worker-1",
                Duration.ofMinutes(5),
                R2_HLS,
                PUBLIC_BUCKET,
                6,
                MediaVideoPackagingMode.HYBRID,
                localOnly
        );

        assertThat(firstClaim).isPresent();
        assertThat(firstClaim.get().jobId()).isEqualTo(eligibleLocalHybrid.job.getId());
        assertThat(firstClaim.get().packagingMode()).isEqualTo(MediaVideoPackagingMode.HYBRID);

        // Next claim returns empty — cloud jobs and LEGACY job remain untouched
        Optional<ClaimedVideoPackagingLease> secondClaim = fixture.claimUseCase.claimNext(
                "workstation-worker-1",
                Duration.ofMinutes(5),
                R2_HLS,
                PUBLIC_BUCKET,
                6,
                MediaVideoPackagingMode.HYBRID,
                localOnly
        );
        assertThat(secondClaim).isEmpty();
        assertThat(fixture.jobs.get(olderCloudB2.job.getId()).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(fixture.jobs.get(olderCloudB2.job.getId()).getAttemptCount()).isZero();
        assertThat(fixture.jobs.get(olderCloudR2.job.getId()).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(fixture.jobs.get(legacyLocal.job.getId()).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
    }

    @Test
    @DisplayName("A2: In-transaction lock re-verification prevents check-then-act divergence and evaluates exact sourceVersionId")
    void inTransactionVerificationPreventsCheckThenActAndEvaluatesExactSourceVersionId() {
        InMemoryClaimFixture fixture = new InMemoryClaimFixture();
        // Force candidate scan to bypass pre-filter (simulating stale read / race)
        fixture.bypassScanFilter = true;

        // Multi-version asset: v1 is cloud r2-movie, v2 is local-source; job targets v2 (local-source)
        SeededJob multiVersionLocalJob = fixture.seedMultiVersionJob(
                CLOUD_R2_MOVIE, LOCAL_SOURCE, MediaVideoPackagingMode.HYBRID, T0.minusSeconds(10)
        );

        // Cloud worker sees stale candidate from scan, locks T1->T2, re-verifies exact sourceVersionId (v2 = local-source), skips cleanly!
        HlsWorkerSourceLocalityFilter cloudOnly = HlsWorkerSourceLocalityFilter.excludingProvider(LOCAL_SOURCE);
        Optional<ClaimedVideoPackagingLease> cloudAttempt = fixture.claimUseCase.claimNext(
                "cloud-worker-race",
                Duration.ofMinutes(5),
                R2_HLS,
                PUBLIC_BUCKET,
                6,
                MediaVideoPackagingMode.HYBRID,
                cloudOnly
        );
        assertThat(cloudAttempt).isEmpty();
        assertThat(fixture.jobs.get(multiVersionLocalJob.job.getId()).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.PENDING);
        assertThat(fixture.jobs.get(multiVersionLocalJob.job.getId()).getAttemptCount()).isZero();

        // Fail-closed when version repository is absent on a restricted filter
        ClaimMediaVideoPackagingJobUseCase noVersionRepoClaim = new ClaimMediaVideoPackagingJobUseCase(
                fixture.assetRepo,
                null,
                fixture.jobRepo,
                fixture.pkgRepo,
                fixture.clock,
                fixture.txManager,
                List.of()
        );
        assertThat(noVersionRepoClaim.claimNext(
                "restricted-no-version-repo",
                Duration.ofMinutes(5),
                R2_HLS,
                PUBLIC_BUCKET,
                6,
                MediaVideoPackagingMode.HYBRID,
                HlsWorkerSourceLocalityFilter.onlyProvider(LOCAL_SOURCE)
        )).isEmpty();
    }

    @Test
    @DisplayName("A2: Disabled worker configuration registers zero worker/scheduler beans and preflight validator enforces locality")
    void disabledWorkerRegistersNoSchedulerOrRunnerAndPreflightValidatesLocality() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        HlsWorkerRuntimeProperties.class,
                        HlsPackagingWorkerRuntimeConfiguration.class,
                        HlsPackagingWorkerSchedulingConfiguration.class,
                        HlsWorkerStartupPreflightValidator.class
                )
                .withPropertyValues(
                        "media.hls.worker.enabled=false",
                        "media.hls.hybrid.worker.enabled=false",
                        "media.hls.worker.schedule.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(HlsWorkerRuntimeProperties.class);
                    assertThat(ctx).doesNotHaveBean(HlsWorkerRuntimePolicy.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx).doesNotHaveBean(HlsWorkerStartupPreflightValidator.class);
                });

        // Startup preflight fails closed if LOCAL_FIRST_ONLY is requested without local-first enabled
        HlsWorkerStartupPreflightValidator invalidValidator = new HlsWorkerStartupPreflightValidator(
                true, true, false, true, true, false,
                "jdbc:mysql://aiven.example:12345/defaultdb?sslMode=REQUIRED", "", "none",
                false, "LOCAL_FIRST_ONLY"
        );
        assertThatThrownBy(invalidValidator::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.hls.local-first.enabled=true");

        // Startup preflight passes and reports sanitized AUTO(LOCAL_FIRST_ONLY) when local-first is enabled
        HlsWorkerStartupPreflightValidator validLocalWorker = new HlsWorkerStartupPreflightValidator(
                true, true, false, true, true, false,
                "jdbc:mysql://aiven.example:12345/defaultdb?sslMode=REQUIRED", "", "none",
                true, "AUTO"
        );
        var report = validLocalWorker.validate();
        assertThat(report.mode()).isEqualTo("HYBRID");
        assertThat(report.effectiveSourceLocality()).isEqualTo("AUTO(LOCAL_FIRST_ONLY)");
        assertThat(report.sanitizedDbTarget()).isEqualTo("aiven.example:12345/defaultdb");
    }

    // =========================================================================
    // A3 — Bounded HLS Verification Object-Count Ceiling (AUD-17)
    // =========================================================================

    @Test
    @DisplayName("A3: HybridR2HlsStorageProperties honors bounded max-verification-count up to 20,000, rejects out-of-range, and InventoryLimits aligns without clipping")
    void hybridMaxVerificationCountSupportsBoundedOverrideAndAlignsLocalInventory() {
        Map<String, Object> env = validHybridStorageEnv();
        env.put("MEDIA_HLS_HYBRID_STORAGE_MAX_VERIFICATION_COUNT", "20000");

        newApplicationPropertiesRunner(env)
                .withUserConfiguration(HybridR2HlsStorageProperties.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    HybridR2HlsStorageProperties props = ctx.getBean(HybridR2HlsStorageProperties.class);
                    assertThat(props.publicHls().maxVerificationCount()).isEqualTo(20_000);
                    assertThat(props.privateHls().maxVerificationCount()).isEqualTo(20_000);

                    LocalHlsPackageInventory.InventoryLimits limits =
                            LocalHlsPackageInventory.InventoryLimits.boundedByRemote(
                                    props.publicHls().maxVerificationCount(),
                                    props.publicHls().maxArtifactSizeBytes()
                            );
                    assertThat(limits.maxObjectCount()).isEqualTo(20_000);
                });

        for (String invalidValue : new String[]{"0", "-5", "3", "20001", "50000"}) {
            Map<String, Object> badEnv = validHybridStorageEnv();
            badEnv.put("MEDIA_HLS_HYBRID_STORAGE_MAX_VERIFICATION_COUNT", invalidValue);
            newApplicationPropertiesRunner(badEnv)
                    .withUserConfiguration(HybridR2HlsStorageProperties.class)
                    .run(ctx -> {
                        assertThat(ctx).as("max-verification-count=%s must fail closed", invalidValue).hasFailed();
                        assertThat(ctx.getStartupFailure())
                                .rootCause()
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("max-verification-count");
                    });
        }
    }

    // =========================================================================
    // A4 — R2 Public Immutable Cache-Control vs Private No-Store (AUD-18)
    // =========================================================================

    @Test
    @DisplayName("A4: R2HlsDualDestinationStorageAdapter sets immutable Cache-Control ONLY on PUBLIC_HLS and private, no-store on PRIVATE_HLS")
    void r2DualDestinationAppliesImmutableCacheControlStrictlyToPublicHlsOnly() {
        HybridR2HlsStorageProperties hybridProps = new HybridR2HlsStorageProperties(
                true,
                r2Props(PUBLIC_BUCKET, 20_000),
                r2Props(PRIVATE_BUCKET, 20_000),
                "https://cdn-hls.kiemlai.example",
                false
        );
        RecordingS3Store publicS3 = new RecordingS3Store(PUBLIC_BUCKET);
        RecordingS3Store privateS3 = new RecordingS3Store(PRIVATE_BUCKET);

        try (R2HlsDualDestinationStorageAdapter adapter =
                     new R2HlsDualDestinationStorageAdapter(hybridProps, publicS3.client, privateS3.client)) {

            // 1. PUBLIC_HLS VIDEO_ONLY -> every PUT gets public, max-age=31536000, immutable
            TypedFixture videoFixture = createVideoOnlyFixture(HlsStorageDestination.PUBLIC_HLS);
            HlsTypedPackageVerification videoReceipt = adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, videoFixture.manifest, videoFixture.source)
            );
            assertThat(videoReceipt.verifiedObjectCount()).isEqualTo(4);
            assertThat(publicS3.recordedPuts).hasSize(4);
            assertThat(publicS3.recordedPuts)
                    .allSatisfy(req -> assertThat(req.cacheControl())
                            .isEqualTo(R2HlsDualDestinationStorageAdapter.PUBLIC_IMMUTABLE_CACHE_CONTROL));

            // 2. PUBLIC_HLS AUDIO_ONLY -> every PUT gets public, max-age=31536000, immutable
            publicS3.recordedPuts.clear();
            TypedFixture publicAudioFixture = createAudioOnlyFixture(HlsStorageDestination.PUBLIC_HLS);
            adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, publicAudioFixture.manifest, publicAudioFixture.source)
            );
            assertThat(publicS3.recordedPuts).hasSize(3);
            assertThat(publicS3.recordedPuts)
                    .allSatisfy(req -> assertThat(req.cacheControl())
                            .isEqualTo(R2HlsDualDestinationStorageAdapter.PUBLIC_IMMUTABLE_CACHE_CONTROL));

            // 3. PRIVATE_HLS AUDIO_ONLY -> NEVER public or immutable; strictly private, no-store
            TypedFixture privateAudioFixture = createAudioOnlyFixture(HlsStorageDestination.PRIVATE_HLS);
            adapter.uploadAndVerifyTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, PRIVATE_BUCKET, privateAudioFixture.manifest, privateAudioFixture.source)
            );
            assertThat(privateS3.recordedPuts).hasSize(3);
            assertThat(privateS3.recordedPuts)
                    .allSatisfy(req -> {
                        assertThat(req.cacheControl())
                                .isEqualTo(R2HlsDualDestinationStorageAdapter.PRIVATE_NO_STORE_CACHE_CONTROL);
                        assertThat(req.cacheControl()).doesNotContain("public").doesNotContain("immutable");
                    });
        }

        // 4. Legacy standalone R2HlsPackageStorageAdapter leaves Cache-Control unset unless explicitly configured
        RecordingS3Store legacyS3 = new RecordingS3Store("legacy-bucket-test");
        try (R2HlsPackageStorageAdapter legacyAdapter =
                     new R2HlsPackageStorageAdapter(r2Props("legacy-bucket-test", 5000), legacyS3.client)) {
            TypedFixture fixture = createAudioOnlyFixture(HlsStorageDestination.PRIVATE_HLS);
            legacyAdapter.uploadTypedPackage(
                    new HlsTypedPackageUploadCommand(HlsStorageDestination.PRIVATE_HLS, "legacy-bucket-test", fixture.manifest, fixture.source)
            );
            assertThat(legacyS3.recordedPuts).hasSize(3);
            assertThat(legacyS3.recordedPuts).allSatisfy(req -> assertThat(req.cacheControl()).isNull());
        }
    }

    @Test
    @DisplayName("A3: R2 remote verification fails closed without silent truncation when object count exceeds configured maxVerificationCount")
    void r2RemoteVerificationFailsClosedWhenRemoteObjectsExceedMaxVerificationCount() {
        RecordingS3Store smallLimitStore = new RecordingS3Store(PUBLIC_BUCKET);
        // Configure strict maxVerificationCount=4 while injecting an extra unexpected 5th object under the prefix
        try (R2HlsPackageStorageAdapter adapter =
                     new R2HlsPackageStorageAdapter(r2Props(PUBLIC_BUCKET, 4), smallLimitStore.client)) {
            TypedFixture videoFixture = createVideoOnlyFixture(HlsStorageDestination.PUBLIC_HLS);
            String prefix = videoFixture.manifest.identity().basePrefix().value();
            // Pre-populate 5 valid keys under prefix so listing exceeds maxVerificationCount=4
            smallLimitStore.stored.put(prefix + "video/720p/init.mp4", "I".getBytes(StandardCharsets.UTF_8));
            smallLimitStore.stored.put(prefix + "video/720p/seg_00001.m4s", "S1".getBytes(StandardCharsets.UTF_8));
            smallLimitStore.stored.put(prefix + "video/720p/seg_00002.m4s", "S2".getBytes(StandardCharsets.UTF_8));
            smallLimitStore.stored.put(prefix + "video/720p/playlist.m3u8", "#EXTM3U\n".getBytes(StandardCharsets.UTF_8));
            smallLimitStore.stored.put(prefix + "master.m3u8", "#EXTM3U\n".getBytes(StandardCharsets.UTF_8));

            assertThatThrownBy(() -> adapter.verifyTypedRemotePackage(
                    new com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand(
                            HlsStorageDestination.PUBLIC_HLS, PUBLIC_BUCKET, videoFixture.manifest, false
                    )
            )).isInstanceOf(com.universe.media.application.exceptions.StorageException.class)
                    .hasMessageContaining("maxVerificationCount");
        }
    }

    // =========================================================================
    // Helpers & In-Memory Fixtures
    // =========================================================================

    private ApplicationContextRunner newApplicationPropertiesRunner(Map<String, Object> syntheticEnv) {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> isolateApplicationPropertiesEnvironment(
                        ctx.getEnvironment().getPropertySources(),
                        syntheticEnv
                ));
    }

    private void isolateApplicationPropertiesEnvironment(
            MutablePropertySources propertySources,
            Map<String, Object> syntheticEnv
    ) {
        // Isolate declared application.properties defaults and explicit synthetic overrides from
        // ambient JVM system properties and OS/CI environment variables (e.g. CI's
        // SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=3) without mutating global process state.
        propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        try {
            propertySources.addLast(
                    new ResourcePropertySource("application-properties", new ClassPathResource("application.properties"))
            );
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        propertySources.addLast(
                new MapPropertySource("synthetic-env", new LinkedHashMap<>(syntheticEnv))
        );
    }

    private Map<String, Object> validHybridStorageEnv() {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("MEDIA_HLS_HYBRID_STORAGE_ENABLED", "true");
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET", PUBLIC_BUCKET);
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT", ENDPOINT);
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID", "pub-ak-test");
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY", "pub-sk-test");
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET", PRIVATE_BUCKET);
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_ENDPOINT", ENDPOINT);
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID", "priv-ak-test");
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY", "priv-sk-test");
        env.put("MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL", "https://cdn-hls.kiemlai.example");
        return env;
    }

    private R2HlsStorageProperties r2Props(String bucket, int maxVerificationCount) {
        return new R2HlsStorageProperties(
                bucket, ENDPOINT, "ak-test", "sk-test", "auto",
                2, 30, 120, 900, 1, 64L * 1024L * 1024L,
                maxVerificationCount, 60, 1000, 5000, false
        );
    }

    private record SeededJob(MediaAsset asset, MediaAssetVersion version, MediaVideoPackagingJob job) {}

    private static final class InMemoryClaimFixture {
        final Map<UUID, MediaAsset> assets = new LinkedHashMap<>();
        final Map<UUID, MediaAssetVersion> versionsById = new LinkedHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new LinkedHashMap<>();
        final Map<UUID, MediaVideoHlsPackage> packages = new LinkedHashMap<>();
        final ClockPort clock = () -> T0;
        boolean bypassScanFilter = false;

        final PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {}

            @Override
            public void rollback(TransactionStatus status) {}
        };

        final MediaAssetRepositoryPort assetRepo = new MediaAssetRepositoryPort() {
            @Override public MediaAsset save(MediaAsset asset) { assets.put(asset.getId(), asset); return asset; }
            @Override public Optional<MediaAsset> findById(UUID id) { return Optional.ofNullable(assets.get(id)); }
            @Override public Optional<MediaAsset> findByIdForUpdate(UUID id) { return Optional.ofNullable(assets.get(id)); }
            @Override public void deleteById(UUID id) { assets.remove(id); }
            @Override public List<MediaAsset> findExpiredDeleted(Instant cutoff, int limit) { return List.of(); }
            @Override public List<com.universe.media.application.ports.MediaAssetCandidate> findActiveByClientTagKeyset(
                    String clientTag, Instant upperBound, Instant lastCreatedAt, UUID lastAssetId, int limit
            ) { return List.of(); }
        };

        final MediaAssetVersionRepositoryPort versionRepo = new MediaAssetVersionRepositoryPort() {
            @Override public MediaAssetVersion save(MediaAssetVersion v) { versionsById.put(v.getId(), v); return v; }
            @Override public Optional<MediaAssetVersion> findById(UUID id) { return Optional.ofNullable(versionsById.get(id)); }
            @Override public Optional<MediaAssetVersion> findByAssetIdAndVersionNumber(UUID assetId, int versionNumber) {
                return versionsById.values().stream()
                        .filter(v -> v.getAssetId().equals(assetId) && v.getVersionNumber() == versionNumber)
                        .findFirst();
            }
            @Override public boolean existsByStorageLocation(StorageLocation storageLocation) { return false; }
            @Override public List<MediaAssetVersion> findByContentHash(ContentHash contentHash) { return List.of(); }
            @Override public List<MediaAssetVersion> findAllByAssetId(UUID assetId) { return List.of(); }
            @Override public void deleteByAssetId(UUID assetId) {}
        };

        final MediaVideoHlsPackageRepositoryPort pkgRepo = new MediaVideoHlsPackageRepositoryPort() {
            @Override public MediaVideoHlsPackage save(MediaVideoHlsPackage pkg) { packages.put(pkg.getId(), pkg); return pkg; }
            @Override public Optional<MediaVideoHlsPackage> findById(UUID id) { return Optional.ofNullable(packages.get(id)); }
            @Override public Optional<MediaVideoHlsPackage> findByIdForUpdate(UUID id) { return Optional.ofNullable(packages.get(id)); }
            @Override public Optional<MediaVideoHlsPackage> findReadyBySourceVersionId(UUID sv) { return Optional.empty(); }
            @Override public Optional<MediaVideoHlsPackage> findCurrentReadyByAssetId(UUID a) { return Optional.empty(); }
            @Override public List<MediaVideoHlsPackage> findBySourceVersionIdForUpdateOrderByIdAsc(UUID sv) { return List.of(); }
            @Override public List<MediaVideoHlsPackage> findByAssetIdForUpdateOrderByIdAsc(UUID a) { return List.of(); }
            @Override public List<MediaVideoHlsPackage> findByAssetId(UUID a) { return List.of(); }
            @Override public List<com.universe.media.application.ports.MediaVideoHlsPackagePurgeCandidate> findPurgeEligibleCandidates(Instant now, int limit) { return List.of(); }
            @Override public boolean existsByAssetId(UUID assetId) { return false; }
        };

        final MediaVideoPackagingJobRepositoryPort jobRepo = new MediaVideoPackagingJobRepositoryPort() {
            @Override public MediaVideoPackagingJob save(MediaVideoPackagingJob job) { jobs.put(job.getId(), job); return job; }
            @Override public Optional<MediaVideoPackagingJob> findById(UUID id) { return Optional.ofNullable(jobs.get(id)); }
            @Override public Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id) { return Optional.ofNullable(jobs.get(id)); }
            @Override public Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID sv) { return Optional.empty(); }
            @Override public Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID sv) { return Optional.empty(); }
            @Override public List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID a) { return List.of(); }
            @Override public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit) {
                return findClaimableCandidates(MediaVideoPackagingMode.LEGACY, HlsWorkerSourceLocalityFilter.any(), now, limit);
            }
            @Override public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
                    MediaVideoPackagingMode mode,
                    HlsWorkerSourceLocalityFilter filter,
                    Instant now,
                    int limit
            ) {
                return jobs.values().stream()
                        .filter(j -> j.getPackagingMode() == mode)
                        .filter(j -> j.isClaimableAt(now))
                        .filter(j -> {
                            if (bypassScanFilter || !filter.isRestricted()) {
                                return true;
                            }
                            MediaAssetVersion v = versionsById.get(j.getSourceVersionId());
                            return v != null && filter.matches(v.getStorageLocation().providerId());
                        })
                        .sorted(Comparator.comparing(MediaVideoPackagingJob::getNextAttemptAt)
                                .thenComparing(MediaVideoPackagingJob::getCreatedAt)
                                .thenComparing(j -> j.getId().toString()))
                        .limit(limit)
                        .map(j -> new MediaVideoPackagingJobCandidate(j.getId(), j.getAssetId()))
                        .toList();
            }
            @Override public int updateHeartbeatIfLeaseMatches(UUID j, String o, long g, Instant n, Instant h, Instant e, Instant u) { return 0; }
            @Override public boolean existsByAssetId(UUID assetId) { return false; }
        };

        final ClaimMediaVideoPackagingJobUseCase claimUseCase = new ClaimMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clock, txManager, List.of()
        );

        SeededJob seedJob(StorageProviderId provider, MediaVideoPackagingMode mode, Instant createdAt) {
            UUID assetId = UUID.randomUUID();
            UUID versionId = UUID.randomUUID();
            MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "tag-" + assetId, createdAt);
            MediaAssetVersion version = MediaAssetVersion.create(
                    versionId, assetId, 1,
                    StorageLocation.of(provider.value(), "objects/video/" + assetId + "/v1.mp4"),
                    null, ContentHash.of("a".repeat(64)), ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of("video/mp4"), 1024L, "ep.mp4", createdAt
            );
            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                    UUID.randomUUID(), assetId, versionId, 1, mode, 3, createdAt
            );
            assetRepo.save(asset);
            versionRepo.save(version);
            jobRepo.save(job);
            return new SeededJob(asset, version, job);
        }

        SeededJob seedExpiredFinalAttemptJob(StorageProviderId provider, MediaVideoPackagingMode mode, Instant createdAt) {
            SeededJob seeded = seedJob(provider, mode, createdAt);
            MediaVideoPackagingJob expired = MediaVideoPackagingJob.rehydrate(
                    seeded.job.getId(),
                    seeded.asset.getId(),
                    seeded.version.getId(),
                    1,
                    mode,
                    MediaVideoPackagingJobStatus.LEASED,
                    3L,
                    null,
                    3,
                    3,
                    "prev-local-worker",
                    createdAt.plusSeconds(10),
                    createdAt.plusSeconds(5),
                    createdAt,
                    null,
                    createdAt,
                    createdAt.plusSeconds(5),
                    null,
                    3L
            );
            jobRepo.save(expired);
            return new SeededJob(seeded.asset, seeded.version, expired);
        }

        SeededJob seedMultiVersionJob(
                StorageProviderId v1Provider,
                StorageProviderId v2Provider,
                MediaVideoPackagingMode mode,
                Instant createdAt
        ) {
            UUID assetId = UUID.randomUUID();
            UUID v1Id = UUID.randomUUID();
            UUID v2Id = UUID.randomUUID();
            MediaAsset asset = MediaAsset.registerInitial(assetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "tag-" + assetId, createdAt);
            asset.registerNextVersion(createdAt.plusSeconds(1));
            MediaAssetVersion v1 = MediaAssetVersion.create(
                    v1Id, assetId, 1,
                    StorageLocation.of(v1Provider.value(), "objects/video/" + assetId + "/v1.mp4"),
                    null, ContentHash.of("a".repeat(64)), ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of("video/mp4"), 1024L, "v1.mp4", createdAt
            );
            MediaAssetVersion v2 = MediaAssetVersion.create(
                    v2Id, assetId, 2,
                    StorageLocation.of(v2Provider.value(), "objects/video/" + assetId + "/v2.mp4"),
                    null, ContentHash.of("b".repeat(64)), ContentHashStatus.SERVER_COMPUTED,
                    MimeType.of("video/mp4"), 2048L, "v2.mp4", createdAt.plusSeconds(1)
            );
            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                    UUID.randomUUID(), assetId, v2Id, 2, mode, 3, createdAt.plusSeconds(2)
            );
            assetRepo.save(asset);
            versionRepo.save(v1);
            versionRepo.save(v2);
            jobRepo.save(job);
            return new SeededJob(asset, v2, job);
        }
    }

    private record TypedFixture(HlsTypedPackageManifest manifest, HlsArtifactStreamSource source) {}

    private TypedFixture createVideoOnlyFixture(HlsStorageDestination destination) {
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(assetId, 1, pkgUuid, R2_HLS, destination);
        Map<StorageKey, byte[]> blobs = new LinkedHashMap<>();
        List<HlsTypedArtifactDescriptor> descriptors = new ArrayList<>();
        addArtifact(blobs, descriptors, identity, HlsPackageMode.VIDEO_ONLY, "video/720p/init.mp4", "INIT-V", HlsArtifactType.INIT_SEGMENT, "video/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);
        addArtifact(blobs, descriptors, identity, HlsPackageMode.VIDEO_ONLY, "video/720p/seg_00001.m4s", "SEG-V1", HlsArtifactType.MEDIA_SEGMENT, "video/iso.segment", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);
        addArtifact(blobs, descriptors, identity, HlsPackageMode.VIDEO_ONLY, "video/720p/playlist.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n", HlsArtifactType.MEDIA_PLAYLIST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS);
        addArtifact(blobs, descriptors, identity, HlsPackageMode.VIDEO_ONLY, "master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nvideo/720p/playlist.m3u8\n", HlsArtifactType.MASTER_MANIFEST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_3_MASTER_MANIFEST);
        return new TypedFixture(new HlsTypedPackageManifest(identity, descriptors, "[]"), inMemorySource(blobs));
    }

    private TypedFixture createAudioOnlyFixture(HlsStorageDestination destination) {
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofAudioOnly(assetId, 1, pkgUuid, R2_HLS, destination);
        Map<StorageKey, byte[]> blobs = new LinkedHashMap<>();
        List<HlsTypedArtifactDescriptor> descriptors = new ArrayList<>();
        addArtifact(blobs, descriptors, identity, HlsPackageMode.AUDIO_ONLY, "init.mp4", "INIT-A", HlsArtifactType.INIT_SEGMENT, "audio/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);
        addArtifact(blobs, descriptors, identity, HlsPackageMode.AUDIO_ONLY, "seg_00001.m4s", "SEG-A1", HlsArtifactType.MEDIA_SEGMENT, "audio/mp4", HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);
        addArtifact(blobs, descriptors, identity, HlsPackageMode.AUDIO_ONLY, "playlist.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n", HlsArtifactType.MEDIA_PLAYLIST, "application/vnd.apple.mpegurl", HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS);
        return new TypedFixture(new HlsTypedPackageManifest(identity, descriptors, "[]"), inMemorySource(blobs));
    }

    private void addArtifact(
            Map<StorageKey, byte[]> blobs,
            List<HlsTypedArtifactDescriptor> descriptors,
            HlsTypedPackageIdentity identity,
            HlsPackageMode mode,
            String relPath,
            String content,
            HlsArtifactType type,
            String mime,
            HlsUploadStage stage
    ) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(mode, identity.basePrefix(), relPath);
        blobs.put(key, bytes);
        descriptors.add(new HlsTypedArtifactDescriptor(
                mode, relPath, key, bytes.length, sha256(bytes), type, MimeType.of(mime), stage
        ));
    }

    private HlsArtifactStreamSource inMemorySource(Map<StorageKey, byte[]> blobs) {
        return new HlsArtifactStreamSource() {
            @Override
            public ActiveUploadScope openUploadScope() {
                return new ActiveUploadScope() {
                    @Override public boolean isCloseRequested() { return false; }
                    @Override public void close() {}
                };
            }
            @Override
            public InputStream openArtifactStream(StorageKey objectKey) {
                return new ByteArrayInputStream(blobs.get(objectKey));
            }
            @Override
            public <T> T withArtifactStream(StorageKey objectKey, ArtifactStreamReader<T> reader) throws IOException {
                byte[] bytes = blobs.get(objectKey);
                try (InputStream is = new ByteArrayInputStream(bytes)) {
                    return reader.read(is, bytes.length);
                }
            }
            @Override
            public void close() {}
        };
    }

    private ContentHash sha256(byte[] bytes) {
        try {
            return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class RecordingS3Store {
        final String bucket;
        final Map<String, byte[]> stored = new ConcurrentHashMap<>();
        final List<PutObjectRequest> recordedPuts = java.util.Collections.synchronizedList(new ArrayList<>());
        final S3Client client = mock(S3Client.class);

        RecordingS3Store(String bucket) {
            this.bucket = bucket;
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                RequestBody body = inv.getArgument(1);
                byte[] bytes;
                try (InputStream is = body.contentStreamProvider().newStream()) {
                    bytes = is.readAllBytes();
                }
                stored.put(req.key(), bytes);
                recordedPuts.add(req);
                return PutObjectResponse.builder().build();
            });
            when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                String prefix = req.prefix() != null ? req.prefix() : "";
                List<S3Object> objs = stored.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(prefix))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(objs).isTruncated(false).build();
            });
            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                byte[] bytes = stored.get(req.key());
                GetObjectResponse resp = GetObjectResponse.builder()
                        .contentLength((long) bytes.length)
                        .contentType("application/octet-stream")
                        .build();
                return new ResponseInputStream<>(resp, AbortableInputStream.create(new ByteArrayInputStream(bytes)));
            });
        }
    }
}
