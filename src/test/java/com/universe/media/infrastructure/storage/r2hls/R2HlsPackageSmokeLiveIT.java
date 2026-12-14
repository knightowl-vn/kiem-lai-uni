package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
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
 * Explicitly opt-in, isolated, non-destructive live Cloudflare R2 HLS smoke test (MS-08 HLS-2B3D1A).
 *
 * <p><strong>Discovery &amp; Fail-Closed Contract:</strong>
 * <ul>
 *   <li>Named {@code *IT.java} so default {@code mvn test} (Surefire) and {@code mvn verify}
 *       (no Failsafe configured in {@code pom.xml}) never discover or execute this class.</li>
 *   <li>When explicitly selected via {@code -Dtest=R2HlsPackageSmokeLiveIT}, missing authorization
 *       properties, invalid bucket/endpoint, or missing credentials fail closed in {@link #setUp()}
 *       prior to creating any {@link S3Client} rather than silently skipping.</li>
 * </ul>
 *
 * <p>Performs zero {@code DeleteObject}, {@code DeleteObjects}, {@link HlsPackageArtifactStoragePort#purgePackagePrefix},
 * FFmpeg, or MySQL operations.
 */
@Tag("live-r2-hls")
class R2HlsPackageSmokeLiveIT {

    private R2HlsSmokeFixture.ValidatedSmokeConfig validatedConfig;
    private R2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor;
    private S3Client s3Client;
    private R2HlsPackageStorageAdapter adapter;

    @BeforeEach
    void setUp() {
        R2HlsSmokeFixture.SmokeActivationInputs inputs = R2HlsSmokeFixture.readEnvironmentInputs();
        this.validatedConfig = R2HlsSmokeFixture.validateAndBuildLiveConfig(inputs);
        this.budgetInterceptor = R2HlsSmokeFixture.newDefaultLiveBudgetInterceptor();

        R2HlsStorageProperties props = validatedConfig.storageProperties();
        S3Client builtClient = S3Client.builder()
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

        try {
            this.s3Client = builtClient;
            this.adapter = new R2HlsPackageStorageAdapter(props, builtClient);
        } catch (RuntimeException ex) {
            try {
                builtClient.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    @AfterEach
    void tearDown() {
        RuntimeException closeFailure = null;
        if (adapter != null) {
            try {
                adapter.close();
            } catch (RuntimeException ex) {
                closeFailure = ex;
            }
        }
        if (s3Client != null) {
            try {
                s3Client.close();
            } catch (RuntimeException ex) {
                if (closeFailure == null) {
                    closeFailure = ex;
                } else {
                    closeFailure.addSuppressed(ex);
                }
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    @Test
    @DisplayName("Executes isolated 7-object non-destructive R2 HLS storage smoke")
    void shouldExecuteIsolatedSevenObjectNonDestructiveSmoke() {
        R2HlsSmokeFixture.SmokePackage smokePackage = R2HlsSmokeFixture.buildCanonicalSevenObjectPackage(
                validatedConfig.assetId(),
                validatedConfig.packageUuid(),
                validatedConfig.sourceVersionNumber()
        );

        R2HlsSmokeFixture.SmokeExecutionSummary summary = R2HlsSmokeFixture.executeNonDestructiveSmokeProtocol(
                adapter,
                validatedConfig.storageProperties().bucket(),
                smokePackage,
                budgetInterceptor
        );

        assertThat(summary.uploadedObjectCount()).isEqualTo(R2HlsSmokeFixture.EXPECTED_OBJECT_COUNT);
        assertThat(summary.overwriteRefusalVerified()).isTrue();
        assertThat(summary.missingArtifactDetected()).isTrue();
        assertThat(summary.deleteCallCount()).isZero();
        assertThat(summary.forbiddenOperationCount()).isZero();
        assertThat(budgetInterceptor.putKeysInOrder().get(6)).endsWith("/master.m3u8");

        System.out.printf(
                "R2-HLS-SMOKE prefix=%s objects=%d bytes=%d putOps=%d getOps=%d listOps=%d totalLogicalOps=%d deleteOps=%d elapsedMs=%d%n",
                summary.basePrefix().value(),
                summary.uploadedObjectCount(),
                summary.uploadedTotalBytes(),
                summary.putCallCount(),
                summary.getCallCount(),
                summary.listCallCount(),
                summary.totalLogicalCallCount(),
                summary.deleteCallCount(),
                summary.elapsedMillis()
        );
    }
}
