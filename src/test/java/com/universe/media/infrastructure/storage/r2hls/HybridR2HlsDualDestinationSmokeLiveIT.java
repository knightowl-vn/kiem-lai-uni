package com.universe.media.infrastructure.storage.r2hls;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicitly opt-in, isolated, non-destructive live Cloudflare R2 dual-destination Hybrid HLS
 * smoke test (MS-08 HLS-HYBRID-R2-SMOKE01).
 *
 * <p><strong>Discovery &amp; Fail-Closed Contract:</strong>
 * <ul>
 *   <li>Named {@code *IT.java} so default {@code mvn test} (Surefire), {@code mvn verify}
 *       (no Failsafe plugin configured in {@code pom.xml}), and GitHub Actions CI never discover
 *       or execute this class.</li>
 *   <li>When explicitly selected via {@code -Dtest=HybridR2HlsDualDestinationSmokeLiveIT}, missing
 *       confirmation flags, unapproved/shared/production buckets, identical public/private buckets,
 *       invalid endpoints, or missing smoke-scoped credentials fail closed in {@link #setUp()} BEFORE
 *       any {@link S3Client}, HTTP client, or FFmpeg subprocess is created.</li>
 *   <li>Performs ZERO {@code DeleteObject}, {@code DeleteObjects}, purge, bucket admin, or MySQL
 *       operations. Emits sanitized residual prefixes/keys on both success and partial failure.</li>
 * </ul>
 */
@Tag("live-r2-hybrid-hls")
class HybridR2HlsDualDestinationSmokeLiveIT {

    private HybridR2HlsSmokeFixture.ValidatedHybridSmokeConfig validatedConfig;
    private HybridR2HlsSmokeFixture.SmokeRequestBudgetInterceptor publicBudgetInterceptor;
    private HybridR2HlsSmokeFixture.SmokeRequestBudgetInterceptor privateBudgetInterceptor;
    private S3Client publicS3Client;
    private S3Client privateS3Client;
    private R2HlsDualDestinationStorageAdapter dualAdapter;

    @BeforeEach
    void setUp() {
        HybridR2HlsSmokeFixture.HybridSmokeActivationInputs inputs =
                HybridR2HlsSmokeFixture.readEnvironmentInputs();
        this.validatedConfig = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(inputs);
        this.publicBudgetInterceptor = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        this.privateBudgetInterceptor = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();

        HybridR2HlsStorageProperties hybridProps = validatedConfig.storageProperties();
        S3Client builtPublic = buildIsolatedS3Client(hybridProps.publicHls(), publicBudgetInterceptor);
        S3Client builtPrivate = null;
        try {
            builtPrivate = buildIsolatedS3Client(hybridProps.privateHls(), privateBudgetInterceptor);
            this.publicS3Client = builtPublic;
            this.privateS3Client = builtPrivate;
            this.dualAdapter = new R2HlsDualDestinationStorageAdapter(hybridProps, builtPublic, builtPrivate);
        } catch (RuntimeException ex) {
            closeQuietly(builtPrivate, ex);
            closeQuietly(builtPublic, ex);
            this.publicS3Client = null;
            this.privateS3Client = null;
            this.dualAdapter = null;
            throw ex;
        }
    }

    @AfterEach
    void tearDown() {
        RuntimeException closeFailure = null;
        if (dualAdapter != null) {
            try {
                dualAdapter.close();
            } catch (RuntimeException ex) {
                closeFailure = ex;
            }
        }
        if (privateS3Client != null) {
            try {
                privateS3Client.close();
            } catch (RuntimeException ex) {
                closeFailure = combineFailure(closeFailure, ex);
            }
        }
        if (publicS3Client != null) {
            try {
                publicS3Client.close();
            } catch (RuntimeException ex) {
                closeFailure = combineFailure(closeFailure, ex);
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    @Test
    @DisplayName("Executes isolated dual-destination Hybrid R2 HLS smoke (FFmpeg VIDEO_ONLY + AUDIO_ONLY + non-destructive copy + immutable subtitle + probes)")
    void shouldExecuteIsolatedDualDestinationHybridR2Smoke() throws Exception {
        HybridR2HlsSmokeFixture.SyntheticHybridPackagePair packages =
                HybridR2HlsSmokeFixture.generateRealFfmpegSyntheticBundles(
                        validatedConfig.videoAssetId(),
                        validatedConfig.videoPackageUuid(),
                        validatedConfig.audioAssetId(),
                        validatedConfig.privateAudioPackageUuid()
                );

        HybridR2HlsSmokeFixture.HttpProbeClient httpProbeClient =
                HybridR2HlsSmokeFixture.newStrictLiveHttpProbeClient();

        HybridR2HlsSmokeFixture.HybridSmokeExecutionSummary summary =
                HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                        validatedConfig,
                        dualAdapter,
                        publicS3Client,
                        privateS3Client,
                        publicBudgetInterceptor,
                        privateBudgetInterceptor,
                        packages,
                        httpProbeClient
                );

        assertThat(summary.generatedByRealFfmpeg()).isTrue();
        assertThat(summary.crossBucketIsolationVerified()).isTrue();
        assertThat(summary.idempotentRetryVerified()).isTrue();
        assertThat(summary.conflictRefusalVerified()).isTrue();
        assertThat(summary.crossBucketCopySourcePreserved()).isTrue();
        assertThat(summary.subtitleMetadataAndIdempotencyVerified()).isTrue();
        assertThat(summary.privateOriginProbeStatus())
                .isEqualTo(HybridR2HlsSmokeFixture.PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED);
        assertThat(summary.totalDeleteOps()).isZero();
        assertThat(summary.totalForbiddenOps()).isZero();

        if (validatedConfig.storageProperties().publicCdnBaseUrl().isPresent()) {
            assertThat(summary.cdnProbeStatus())
                    .isEqualTo(HybridR2HlsSmokeFixture.CdnProbeStatus.VERIFIED_PUBLIC_CDN);
        } else {
            assertThat(summary.cdnProbeStatus())
                    .isEqualTo(HybridR2HlsSmokeFixture.CdnProbeStatus.NOT_EXECUTED);
        }

        System.out.println(summary.formatSummaryLine());
        System.out.println(summary.residualReport().formatSingleLine());
    }

    private static S3Client buildIsolatedS3Client(
            R2HlsBucketConfig props,
            HybridR2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor
    ) {
        return S3Client.builder()
                .endpointOverride(URI.create(props.endpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.accessKeyId(), props.secretAccessKey())
                ))
                .region(Region.of(props.region()))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .chunkedEncodingEnabled(false)
                        .build())
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(props.totalAttemptTimeout())
                        .apiCallAttemptTimeout(props.requestTimeout())
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                        .addExecutionInterceptor(budgetInterceptor)
                        .build())
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .socketTimeout(props.requestTimeout())
                        .connectionTimeout(props.requestTimeout()))
                .build();
    }

    private static void closeQuietly(AutoCloseable resource, RuntimeException primary) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception suppressed) {
            primary.addSuppressed(suppressed);
        }
    }

    private static RuntimeException combineFailure(RuntimeException existing, RuntimeException next) {
        if (existing == null) {
            return next;
        }
        existing.addSuppressed(next);
        return existing;
    }
}
