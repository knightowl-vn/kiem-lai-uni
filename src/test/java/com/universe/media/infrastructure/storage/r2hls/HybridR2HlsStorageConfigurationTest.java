package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.HlsSourceDownloadProperties;
import com.universe.media.infrastructure.hls.HybridHlsConfiguration;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MS-08 HLS-HYBRID-R2-SMOKE01: Hybrid R2 Configuration Binding & Alignment Tests")
class HybridR2HlsStorageConfigurationTest {

    private static final String PUBLIC_BUCKET = "kiemlai-hls-public-test";
    private static final String PRIVATE_BUCKET = "kiemlai-hls-private-test";
    private static final String PUBLIC_ENDPOINT = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com";
    private static final String PRIVATE_ENDPOINT = "https://fedcba9876543210fedcba9876543210.eu.r2.cloudflarestorage.com";
    private static final String PUBLIC_CDN_URL = "https://hls-pub.kiemlai.example";

    private ApplicationContextRunner newRunnerWithApplicationProperties(Map<String, Object> syntheticEnv) {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> {
                    try {
                        ctx.getEnvironment().getPropertySources().addLast(
                                new ResourcePropertySource("application-properties", new ClassPathResource("application.properties"))
                        );
                    } catch (IOException ex) {
                        throw new UncheckedIOException("Failed loading application.properties for binding test.", ex);
                    }
                    ctx.getEnvironment().getPropertySources().addLast(
                            new MapPropertySource("synthetic-env", new LinkedHashMap<>(syntheticEnv))
                    );
                })
                .withUserConfiguration(HybridR2HlsStorageProperties.class, HybridHlsConfiguration.class);
    }

    private Map<String, Object> validSyntheticHybridEnv() {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("MEDIA_HLS_HYBRID_STORAGE_ENABLED", "true");
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET", PUBLIC_BUCKET);
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT", PUBLIC_ENDPOINT);
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID", "pub-ak-synthetic");
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY", "pub-sk-synthetic");
        env.put("MEDIA_STORAGE_R2_HLS_PUBLIC_REGION", "auto");
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET", PRIVATE_BUCKET);
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_ENDPOINT", PRIVATE_ENDPOINT);
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID", "priv-ak-synthetic");
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY", "priv-sk-synthetic");
        env.put("MEDIA_STORAGE_R2_HLS_PRIVATE_REGION", "auto");
        env.put("MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL", PUBLIC_CDN_URL + "/");
        env.put("MEDIA_HLS_HYBRID_PUBLIC_SOURCE_DELIVERY_ENABLED", "false");
        return env;
    }

    @Test
    @DisplayName("1-3: Actual application.properties resolves synthetic env vars to isolated public/private destinations and shared CDN URL")
    void resolvesActualApplicationPropertiesFromSyntheticEnvironment() {
        newRunnerWithApplicationProperties(validSyntheticHybridEnv()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(HybridR2HlsStorageProperties.class);
            assertThat(ctx).hasSingleBean(HybridHlsPlaybackProperties.class);

            HybridR2HlsStorageProperties storage = ctx.getBean(HybridR2HlsStorageProperties.class);
            HybridHlsPlaybackProperties playback = ctx.getBean(HybridHlsPlaybackProperties.class);

            assertThat(storage.enabled()).isTrue();
            assertThat(storage.publicHls().bucket()).isEqualTo(PUBLIC_BUCKET);
            assertThat(storage.publicHls().endpoint()).isEqualTo(PUBLIC_ENDPOINT);
            assertThat(storage.publicHls().accessKeyId()).isEqualTo("pub-ak-synthetic");
            assertThat(storage.publicHls().secretAccessKey()).isEqualTo("pub-sk-synthetic");
            assertThat(storage.publicHls().region()).isEqualTo("auto");

            assertThat(storage.privateHls().bucket()).isEqualTo(PRIVATE_BUCKET);
            assertThat(storage.privateHls().endpoint()).isEqualTo(PRIVATE_ENDPOINT);
            assertThat(storage.privateHls().accessKeyId()).isEqualTo("priv-ak-synthetic");
            assertThat(storage.privateHls().secretAccessKey()).isEqualTo("priv-sk-synthetic");
            assertThat(storage.privateHls().region()).isEqualTo("auto");

            // Shared MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL reaches BOTH storage and playback with trailing slash stripped
            assertThat(storage.publicCdnBaseUrl()).contains(PUBLIC_CDN_URL);
            assertThat(playback.getPublicCdnBaseUrl()).isEqualTo(PUBLIC_CDN_URL);
            assertThat(storage.sourceMp4PublicDeliveryEnabled()).isFalse();
            assertThat(playback.isEnabled()).isFalse();
        });
    }

    @Test
    @DisplayName("4: Dormant by default when disabled or unset in application.properties")
    void remainsDormantByDefaultAndWhenExplicitlyDisabled() {
        newRunnerWithApplicationProperties(Map.of()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HybridR2HlsStorageProperties.class);
            assertThat(ctx).doesNotHaveBean(R2HlsDualDestinationStorageAdapter.class);
            assertThat(ctx.getEnvironment().getProperty("media.hls.hybrid.storage.enabled")).isEqualTo("false");
            assertThat(ctx.getEnvironment().getProperty("media.hls.hybrid.public-source-delivery.enabled")).isEqualTo("false");
            assertThat(ctx.getEnvironment().getProperty("media.hls.hybrid.transitions.enabled")).isEqualTo("false");
            assertThat(ctx.getEnvironment().getProperty("media.storage.r2-hls-public.region")).isEqualTo("auto");
            assertThat(ctx.getEnvironment().getProperty("media.storage.r2-hls-private.region")).isEqualTo("auto");
        });

        Map<String, Object> explicitFalse = validSyntheticHybridEnv();
        explicitFalse.put("MEDIA_HLS_HYBRID_STORAGE_ENABLED", "false");
        newRunnerWithApplicationProperties(explicitFalse).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HybridR2HlsStorageProperties.class);
        });
    }

    @Test
    @DisplayName("5: Missing required public or private values fail closed when enabled")
    void missingRequiredPropertiesFailClosedWhenEnabled() {
        for (String requiredKey : new String[]{
                "MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET",
                "MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT",
                "MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID",
                "MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY",
                "MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET",
                "MEDIA_STORAGE_R2_HLS_PRIVATE_ENDPOINT",
                "MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID",
                "MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY"
        }) {
            Map<String, Object> incomplete = validSyntheticHybridEnv();
            incomplete.remove(requiredKey);
            newRunnerWithApplicationProperties(incomplete).run(ctx -> {
                assertThat(ctx)
                        .as("Context must fail closed when %s is missing", requiredKey)
                        .hasFailed();
                assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
            });
        }
    }

    @Test
    @DisplayName("6: Identical public and private bucket names are rejected case-insensitively")
    void identicalPublicAndPrivateBucketsRejected() {
        Map<String, Object> sameBucket = validSyntheticHybridEnv();
        sameBucket.put("MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET", PUBLIC_BUCKET.toUpperCase());
        newRunnerWithApplicationProperties(sameBucket).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("distinct isolated R2 buckets");
        });
    }

    @Test
    @DisplayName("7: Invalid CDN URLs and r2.dev subdomains are rejected")
    void invalidCdnUrlsAndR2DevRejected() {
        for (String badCdn : new String[]{
                "http://hls-pub.kiemlai.example",
                "https://pub-12345.r2.dev",
                "https://r2.dev",
                "https://user:pass@hls-pub.kiemlai.example",
                "https://hls-pub.kiemlai.example?token=1",
                "https://hls-pub.kiemlai.example#frag",
                "not a valid url"
        }) {
            Map<String, Object> env = validSyntheticHybridEnv();
            env.put("MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL", badCdn);
            newRunnerWithApplicationProperties(env).run(ctx -> {
                assertThat(ctx)
                        .as("Invalid CDN URL [%s] must fail closed", badCdn)
                        .hasFailed();
                assertThat(findCause(ctx.getStartupFailure(), IllegalStateException.class))
                        .as("Invalid CDN URL [%s] must throw IllegalStateException", badCdn)
                        .isNotNull();
            });
        }
    }

    @Test
    @DisplayName("8: Public-source delivery fails closed without valid CDN URL and activates with valid custom domain")
    void publicSourceDeliveryRequiresValidCdnUrl() {
        Map<String, Object> missingCdn = validSyntheticHybridEnv();
        missingCdn.remove("MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL");
        missingCdn.put("MEDIA_HLS_HYBRID_PUBLIC_SOURCE_DELIVERY_ENABLED", "true");
        newRunnerWithApplicationProperties(missingCdn).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("publicCdnBaseUrl");
        });

        Map<String, Object> validSourceDelivery = validSyntheticHybridEnv();
        validSourceDelivery.put("MEDIA_HLS_HYBRID_PUBLIC_SOURCE_DELIVERY_ENABLED", "true");
        newRunnerWithApplicationProperties(validSourceDelivery).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            HybridR2HlsStorageProperties props = ctx.getBean(HybridR2HlsStorageProperties.class);
            assertThat(props.sourceMp4PublicDeliveryEnabled()).isTrue();
            assertThat(props.publicCdnBaseUrl()).contains(PUBLIC_CDN_URL);
        });
    }

    @Test
    @DisplayName("Compatibility alias precedence: legacy media.hls.hybrid.storage.public-cdn-base-url works when canonical is blank, allows identical values, and fails closed on conflicts or r2.dev")
    void legacyStorageCdnAliasPrecedenceAndConflictHandling() {
        // A. Legacy alias works when canonical CDN env var is unset
        Map<String, Object> envWithoutCdn = validSyntheticHybridEnv();
        envWithoutCdn.remove("MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL");
        newRunnerWithApplicationProperties(envWithoutCdn)
                .withPropertyValues("media.hls.hybrid.storage.public-cdn-base-url=https://legacy-cdn.kiemlai.example/")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(HybridR2HlsStorageProperties.class).publicCdnBaseUrl())
                            .contains("https://legacy-cdn.kiemlai.example");
                });

        // B. Identical canonical and legacy alias values reconcile cleanly (host case-insensitive, trailing slash normalized)
        newRunnerWithApplicationProperties(validSyntheticHybridEnv())
                .withPropertyValues("media.hls.hybrid.storage.public-cdn-base-url=https://HLS-PUB.KIEMLAI.EXAMPLE")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(HybridR2HlsStorageProperties.class).publicCdnBaseUrl())
                            .contains(PUBLIC_CDN_URL);
                });

        // C. Conflicting canonical vs legacy alias fails closed
        newRunnerWithApplicationProperties(validSyntheticHybridEnv())
                .withPropertyValues("media.hls.hybrid.storage.public-cdn-base-url=https://other-cdn.kiemlai.example")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Conflicting public HLS CDN base URLs");
                });

        // D. Legacy alias set to r2.dev fails closed even when canonical is valid
        newRunnerWithApplicationProperties(validSyntheticHybridEnv())
                .withPropertyValues("media.hls.hybrid.storage.public-cdn-base-url=https://pub-abc.r2.dev")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("r2.dev");
                });
    }

    @Test
    @DisplayName("CONFIG-POLISH01: Hybrid uploadStageTimeout defaults to 900s, supports 3600s env override for both destinations, preserves constructors and legacy contract, and fails closed on out-of-range values")
    void hybridUploadStageTimeoutBindingBoundsAndCompatibility() {
        // 1. Default from application.properties remains 900s for BOTH PUBLIC_HLS and PRIVATE_HLS
        newRunnerWithApplicationProperties(validSyntheticHybridEnv()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            HybridR2HlsStorageProperties storage = ctx.getBean(HybridR2HlsStorageProperties.class);
            assertThat(storage.publicHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));
            assertThat(storage.privateHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));
            assertThat(storage.publicHls().requestTimeout()).isEqualTo(Duration.ofSeconds(30));
            assertThat(storage.publicHls().totalAttemptTimeout()).isEqualTo(Duration.ofSeconds(120));
            assertThat(storage.privateHls().requestTimeout()).isEqualTo(Duration.ofSeconds(30));
            assertThat(storage.privateHls().totalAttemptTimeout()).isEqualTo(Duration.ofSeconds(120));
            assertThat(storage.publicHls().maxConcurrentUploads()).isEqualTo(4);
            assertThat(storage.publicHls().maxRetries()).isEqualTo(3);
        });

        // 2. Explicit env override MEDIA_HLS_HYBRID_STORAGE_UPLOAD_STAGE_TIMEOUT_SECONDS=3600 reaches BOTH destinations
        //    while leaving legacy media.storage.r2-hls.upload-stage-timeout-seconds untouched at 900
        Map<String, Object> env3600 = validSyntheticHybridEnv();
        env3600.put("MEDIA_HLS_HYBRID_STORAGE_UPLOAD_STAGE_TIMEOUT_SECONDS", "3600");
        newRunnerWithApplicationProperties(env3600).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            HybridR2HlsStorageProperties storage = ctx.getBean(HybridR2HlsStorageProperties.class);
            assertThat(storage.publicHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(3600));
            assertThat(storage.privateHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(3600));
            assertThat(storage.publicHls().requestTimeout()).isEqualTo(Duration.ofSeconds(30));
            assertThat(storage.publicHls().totalAttemptTimeout()).isEqualTo(Duration.ofSeconds(120));
            assertThat(ctx.getEnvironment().getProperty("media.storage.r2-hls.upload-stage-timeout-seconds")).isEqualTo("900");
        });

        // 3. Valid boundary values (120s min == totalAttemptTimeout, 14400s max) succeed
        for (int boundary : new int[]{
                R2HlsStorageProperties.DEFAULT_TOTAL_ATTEMPT_TIMEOUT_SECONDS,
                R2HlsStorageProperties.MAX_UPLOAD_STAGE_TIMEOUT_SECONDS
        }) {
            Map<String, Object> envBoundary = validSyntheticHybridEnv();
            envBoundary.put("MEDIA_HLS_HYBRID_STORAGE_UPLOAD_STAGE_TIMEOUT_SECONDS", String.valueOf(boundary));
            newRunnerWithApplicationProperties(envBoundary).run(ctx -> {
                assertThat(ctx).hasNotFailed();
                HybridR2HlsStorageProperties storage = ctx.getBean(HybridR2HlsStorageProperties.class);
                assertThat(storage.publicHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(boundary));
                assertThat(storage.privateHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(boundary));
            });
        }

        // 4. Out-of-bounds values (< 120s or > 14400s) fail closed when enabled
        for (String invalid : new String[]{"-1", "0", "119", "14401"}) {
            Map<String, Object> envInvalid = validSyntheticHybridEnv();
            envInvalid.put("MEDIA_HLS_HYBRID_STORAGE_UPLOAD_STAGE_TIMEOUT_SECONDS", invalid);
            newRunnerWithApplicationProperties(envInvalid).run(ctx -> {
                assertThat(ctx)
                        .as("Invalid uploadStageTimeoutSeconds=%s must fail closed", invalid)
                        .hasFailed();
                assertThat(findCause(ctx.getStartupFailure(), IllegalStateException.class))
                        .isNotNull()
                        .hasMessageContaining("uploadStageTimeoutSeconds");
            });
        }

        // 5. Dormant when disabled even if override env var is present
        Map<String, Object> disabledWithOverride = validSyntheticHybridEnv();
        disabledWithOverride.put("MEDIA_HLS_HYBRID_STORAGE_ENABLED", "false");
        disabledWithOverride.put("MEDIA_HLS_HYBRID_STORAGE_UPLOAD_STAGE_TIMEOUT_SECONDS", "99999");
        newRunnerWithApplicationProperties(disabledWithOverride).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HybridR2HlsStorageProperties.class);
        });

        // 6. Existing 13-arg and 14-arg constructors remain compatible and preserve 900s default
        HybridR2HlsStorageProperties ctor13 = new HybridR2HlsStorageProperties(
                true, PUBLIC_BUCKET, PUBLIC_ENDPOINT, "pub-ak", "pub-sk", "auto", PUBLIC_CDN_URL,
                PRIVATE_BUCKET, PRIVATE_ENDPOINT, "priv-ak", "priv-sk", "auto", false
        );
        assertThat(ctor13.publicHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));
        assertThat(ctor13.privateHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));

        HybridR2HlsStorageProperties ctor14 = new HybridR2HlsStorageProperties(
                true, PUBLIC_BUCKET, PUBLIC_ENDPOINT, "pub-ak", "pub-sk", "auto", PUBLIC_CDN_URL, null,
                PRIVATE_BUCKET, PRIVATE_ENDPOINT, "priv-ak", "priv-sk", "auto", false
        );
        assertThat(ctor14.publicHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));
        assertThat(ctor14.privateHls().uploadStageTimeout()).isEqualTo(Duration.ofSeconds(900));
    }

    @Test
    @DisplayName("CONFIG-POLISH01: Explicit scratch-root-dir and temp-root-dir env mappings bind via application.properties, preserve blank defaults, allow CLI/property override, and preserve disjointness & worktree checks")
    void explicitDirectoryEnvMappingsBindAndPreserveValidationContracts(@TempDir Path tempDir) {
        Path scratchDir = tempDir.resolve("custom-hls-scratch");
        Path sourceTempDir = tempDir.resolve("custom-hls-sources");
        Path cliScratchOverride = tempDir.resolve("cli-override-scratch");

        // 1. Explicit env vars bind both properties cleanly via application.properties
        Map<String, Object> dirEnv = new LinkedHashMap<>();
        dirEnv.put("MEDIA_HLS_PACKAGING_ENABLED", "true");
        dirEnv.put("MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR", scratchDir.toAbsolutePath().toString());
        dirEnv.put("MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR", sourceTempDir.toAbsolutePath().toString());
        newDirectoryRunnerWithApplicationProperties(dirEnv).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            HlsPackagingProperties pkgProps = ctx.getBean(HlsPackagingProperties.class);
            HlsSourceDownloadProperties dlProps = ctx.getBean(HlsSourceDownloadProperties.class);
            assertThat(pkgProps.scratchRootDir()).isEqualTo(scratchDir.toAbsolutePath().normalize());
            assertThat(dlProps.tempRootDir()).isEqualTo(sourceTempDir.toAbsolutePath().normalize());
        });

        // 2. Higher-precedence property/CLI override wins over env var
        newDirectoryRunnerWithApplicationProperties(dirEnv)
                .withPropertyValues("media.hls.packaging.scratch-root-dir=" + cliScratchOverride.toAbsolutePath())
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(HlsPackagingProperties.class).scratchRootDir())
                            .isEqualTo(cliScratchOverride.toAbsolutePath().normalize());
                });

        // 3. Blank env mappings preserve existing java.io.tmpdir defaults
        Map<String, Object> blankEnv = new LinkedHashMap<>();
        blankEnv.put("MEDIA_HLS_PACKAGING_ENABLED", "true");
        newDirectoryRunnerWithApplicationProperties(blankEnv).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(HlsPackagingProperties.class).scratchRootDir())
                    .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "kiemlai-hls-work").toAbsolutePath().normalize());
            assertThat(ctx.getBean(HlsSourceDownloadProperties.class).tempRootDir())
                    .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "kiemlai-hls-sources").toAbsolutePath().normalize());
        });

        // 4. Overlapping scratch and source-download directories still fail closed
        Map<String, Object> overlappingEnv = new LinkedHashMap<>();
        overlappingEnv.put("MEDIA_HLS_PACKAGING_ENABLED", "true");
        overlappingEnv.put("MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR", scratchDir.toAbsolutePath().toString());
        overlappingEnv.put("MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR", scratchDir.resolve("nested").toAbsolutePath().toString());
        newDirectoryRunnerWithApplicationProperties(overlappingEnv).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(findCause(ctx.getStartupFailure(), IllegalArgumentException.class))
                    .isNotNull()
                    .hasMessageContaining("strictly separate");
        });

        // 5. Worktree directory inside repository still fails closed
        Path worktreeDir = Path.of("").toAbsolutePath().resolve("target").resolve("bad-scratch");
        Map<String, Object> worktreeEnv = new LinkedHashMap<>();
        worktreeEnv.put("MEDIA_HLS_PACKAGING_ENABLED", "true");
        worktreeEnv.put("MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR", worktreeDir.toString());
        worktreeEnv.put("MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR", sourceTempDir.toAbsolutePath().toString());
        newDirectoryRunnerWithApplicationProperties(worktreeEnv).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(findCause(ctx.getStartupFailure(), IllegalArgumentException.class))
                    .isNotNull()
                    .hasMessageContaining("outside repository worktree");
        });
    }

    private ApplicationContextRunner newDirectoryRunnerWithApplicationProperties(Map<String, Object> syntheticEnv) {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> {
                    try {
                        ctx.getEnvironment().getPropertySources().addLast(
                                new ResourcePropertySource("application-properties", new ClassPathResource("application.properties"))
                        );
                    } catch (IOException ex) {
                        throw new UncheckedIOException("Failed loading application.properties for directory binding test.", ex);
                    }
                    ctx.getEnvironment().getPropertySources().addLast(
                            new MapPropertySource("synthetic-env", new LinkedHashMap<>(syntheticEnv))
                    );
                })
                .withUserConfiguration(HlsPackagingProperties.class, HlsSourceDownloadProperties.class);
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable cursor = error;
        while (cursor != null) {
            if (type.isInstance(cursor)) {
                return type.cast(cursor);
            }
            cursor = cursor.getCause();
        }
        return null;
    }
}
