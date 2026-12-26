package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-HYBRID-R2-SMOKE01: Offline Dual-Destination Hybrid Smoke Harness Safety & Simulation Tests")
class HybridR2HlsSmokeHarnessOfflineTest {

    private static final String PUBLIC_BUCKET = "kiemlai-hls-public-smoke";
    private static final String PRIVATE_BUCKET = "kiemlai-hls-private-smoke";
    private static final String ACCOUNT_ID = "0123456789abcdef0123456789abcdef";
    private static final String ENDPOINT = "https://" + ACCOUNT_ID + ".r2.cloudflarestorage.com";
    private static final String PUBLIC_CDN = "https://hls-pub-smoke.kiemlai.example";
    private static final String PUB_AK = "synthetic-pub-ak-001";
    private static final String PUB_SK = "synthetic-pub-sk-001";
    private static final String PRIV_AK = "synthetic-priv-ak-002";
    private static final String PRIV_SK = "synthetic-priv-sk-002";

    static boolean isFfmpegAndFfprobeAvailable() {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        try {
            var ff = runner.execute(List.of("ffmpeg", "-version"), cwd, Duration.ofSeconds(5), 4096);
            var fp = runner.execute(List.of("ffprobe", "-version"), cwd, Duration.ofSeconds(5), 4096);
            return ff.exitCode() == 0 && fp.exitCode() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private static HybridR2HlsSmokeFixture.HybridSmokeActivationInputs validInputs(String approvedCdn, String envCdn) {
        return new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                true,
                HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE,
                PUBLIC_BUCKET,
                PRIVATE_BUCKET,
                approvedCdn,
                PUBLIC_BUCKET,
                ENDPOINT,
                PUB_AK,
                PUB_SK,
                "auto",
                PRIVATE_BUCKET,
                ENDPOINT,
                PRIV_AK,
                PRIV_SK,
                "auto",
                envCdn,
                List.of("kiemlai-shared-r2", "kiemlai-shared-movie")
        );
    }

    @Test
    @DisplayName("Activation guards, Maven IT discovery exclusion, isolation checks, and secret redaction fail closed before client creation")
    void activationGuardsDiscoveryExclusionAndRedactionFailClosed() throws Exception {
        // 1. Default environment fails closed before creating any S3Client
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                HybridR2HlsSmokeFixture.readEnvironmentInputs()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled by default");

        // 2. Live IT naming, tag, absence of skip annotations, and Maven pom.xml discovery exclusion
        assertThat(HybridR2HlsDualDestinationSmokeLiveIT.class.getSimpleName()).endsWith("IT");
        Tag liveTag = HybridR2HlsDualDestinationSmokeLiveIT.class.getAnnotation(Tag.class);
        assertThat(liveTag).isNotNull();
        assertThat(liveTag.value()).isEqualTo("live-r2-hybrid-hls");
        assertThat(HybridR2HlsDualDestinationSmokeLiveIT.class.isAnnotationPresent(EnabledIfSystemProperty.class)).isFalse();
        assertThat(HybridR2HlsDualDestinationSmokeLiveIT.class.isAnnotationPresent(EnabledIfEnvironmentVariable.class)).isFalse();
        Method liveMethod = HybridR2HlsDualDestinationSmokeLiveIT.class.getDeclaredMethod(
                "shouldExecuteIsolatedDualDestinationHybridR2Smoke");
        assertThat(liveMethod.isAnnotationPresent(EnabledIfSystemProperty.class)).isFalse();
        assertThat(liveMethod.isAnnotationPresent(EnabledIfEnvironmentVariable.class)).isFalse();

        // Confirm pom.xml has no maven-failsafe-plugin so *IT.java never executes in default mvn test / verify / CI
        String pomXml = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        assertThat(pomXml).doesNotContain("maven-failsafe-plugin");

        // Direct setUp() invocation without opt-in fails closed (never skips)
        assertThatThrownBy(() -> new HybridR2HlsDualDestinationSmokeLiveIT().setUp())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled by default");

        // 3. Wrong confirmation token fails closed
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, "ISOLATED_TEST_BUCKET", PUBLIC_BUCKET, PRIVATE_BUCKET, null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE);

        // 4. Missing or mismatched public/private approved buckets fail closed
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, null, PRIVATE_BUCKET, null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("approved-public-bucket");

        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, PUBLIC_BUCKET, "other-private", null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");

        // 5. Same bucket for PUBLIC_HLS and PRIVATE_HLS rejected (case-insensitive)
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, PUBLIC_BUCKET, PUBLIC_BUCKET, null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PUBLIC_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct isolated R2 buckets");

        // 6. Prohibited prod/default/shared buckets rejected
        for (String badBucket : List.of("kiemlai-prod-hls", "my-production-bucket", "default-hls", "bad/bucket", "NONE")) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                    new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                            true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, badBucket, PRIVATE_BUCKET, null,
                            badBucket, ENDPOINT, PUB_AK, PUB_SK, "auto",
                            PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, PUBLIC_BUCKET, PRIVATE_BUCKET, null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of(PRIVATE_BUCKET))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("separate from shared");

        // 7. Prohibited endpoints rejected with sanitized error messages (never leaking account ID or credentials)
        for (String badEndpoint : List.of(
                "http://" + ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://user:pass@" + ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://" + ACCOUNT_ID + ".r2.cloudflarestorage.com:443",
                "https://" + ACCOUNT_ID + ".r2.cloudflarestorage.com/path",
                "https://" + ACCOUNT_ID + ".r2.cloudflarestorage.com?x=1",
                "https://" + ACCOUNT_ID + ".r2.cloudflarestorage.com#frag",
                "https://pub-12345.r2.dev",
                "https://evil.example.com",
                "https://127.0.0.1",
                "https://short.r2.cloudflarestorage.com"
        )) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                    new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                            true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, PUBLIC_BUCKET, PRIVATE_BUCKET, null,
                            PUBLIC_BUCKET, badEndpoint, PUB_AK, PUB_SK, "auto",
                            PRIVATE_BUCKET, ENDPOINT, PRIV_AK, PRIV_SK, "auto", null, List.of())))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining(ACCOUNT_ID)
                    .hasMessageNotContaining("user:pass")
                    .hasMessageNotContaining(PUB_AK)
                    .hasMessageNotContaining(PUB_SK);
        }

        // 8. Missing credentials rejected cleanly without leaks
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(
                new HybridR2HlsSmokeFixture.HybridSmokeActivationInputs(
                        true, HybridR2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, PUBLIC_BUCKET, PRIVATE_BUCKET, null,
                        PUBLIC_BUCKET, ENDPOINT, PUB_AK, PUB_SK, "auto",
                        PRIVATE_BUCKET, ENDPOINT, PRIV_AK, "", "auto", null, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(HybridR2HlsSmokeFixture.ENV_PRIVATE_SECRET_ACCESS_KEY)
                .hasMessageNotContaining(ACCOUNT_ID)
                .hasMessageNotContaining(PUB_SK);

        // 9. Optional public CDN URL: requires two-sided matching approval; rejects r2.dev, raw R2 endpoint, HTTP, localhost, IP
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(PUBLIC_CDN, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires BOTH");
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(PUBLIC_CDN, "https://other.kiemlai.example")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");
        for (String badCdn : List.of(
                "https://pub-123.r2.dev",
                ENDPOINT,
                "http://hls-pub-smoke.kiemlai.example",
                "https://localhost",
                "https://127.0.0.1",
                "https://hls-pub-smoke.kiemlai.example:8443",
                "https://hls-pub-smoke.kiemlai.example/subpath",
                "https://hls-pub-smoke.kiemlai.example?q=1"
        )) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(badCdn, badCdn)))
                    .isInstanceOf(IllegalStateException.class);
        }

        // 10. Valid config without CDN and with CDN builds fresh UUIDs and redacts all secrets/endpoints
        var inputsNoCdn = validInputs(null, null);
        assertThat(inputsNoCdn.toString())
                .contains("[REDACTED]")
                .doesNotContain(ACCOUNT_ID)
                .doesNotContain(PUB_AK)
                .doesNotContain(PUB_SK)
                .doesNotContain(PRIV_AK)
                .doesNotContain(PRIV_SK);

        var cfg1 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(inputsNoCdn);
        var cfg2 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(PUBLIC_CDN + "/", PUBLIC_CDN));
        assertThat(cfg1.runId()).isNotEqualTo(cfg2.runId());
        assertThat(cfg1.videoPackageUuid()).isNotEqualTo(cfg2.videoPackageUuid());
        assertThat(cfg1.storageProperties().publicCdnBaseUrl()).isEmpty();
        assertThat(cfg2.storageProperties().publicCdnBaseUrl()).contains(PUBLIC_CDN);
        assertThat(cfg2.toString())
                .contains("[REDACTED]")
                .doesNotContain(ACCOUNT_ID)
                .doesNotContain(PUB_AK)
                .doesNotContain(PRIV_SK);
    }

    @Test
    @DisplayName("Full offline dual-destination protocol simulation: routing, 412 idempotency/conflict, cross-bucket copy, immutable VTT, optional CDN NOT_EXECUTED vs VERIFIED, private 403 probe, and exact budgets")
    void fullDualDestinationSmokeProtocolOfflineSimulation() {
        // Case 1: Without public CDN -> CDN probe explicitly reported NOT_EXECUTED
        var cfgNoCdn = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var pubBudget1 = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudget1 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 pubS3 = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudget1);
        SimulatedDualBucketS3 privS3 = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget1);
        pubS3.failPutTransientOnce.set(true);

        var offlinePair = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfgNoCdn.videoAssetId(),
                cfgNoCdn.videoPackageUuid(),
                cfgNoCdn.audioAssetId(),
                cfgNoCdn.privateAudioPackageUuid()
        );

        HybridR2HlsSmokeFixture.HttpProbeClient privOnlyProbe = (uri, allowedHost) -> {
            assertThat(uri.getHost()).isEqualTo(allowedHost);
            return new HybridR2HlsSmokeFixture.HttpProbeResponse(403, "application/xml", "<Error/>".getBytes(StandardCharsets.UTF_8));
        };

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfgNoCdn.storageProperties(), pubS3.client, privS3.client)) {
            var summary = HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfgNoCdn, adapter, pubS3.client, privS3.client, pubBudget1, privBudget1, offlinePair, privOnlyProbe
            );

            assertThat(summary.generatedByRealFfmpeg()).isFalse();
            assertThat(summary.crossBucketIsolationVerified()).isTrue();
            assertThat(summary.idempotentRetryVerified()).isTrue();
            assertThat(summary.conflictRefusalVerified()).isTrue();
            assertThat(summary.crossBucketCopySourcePreserved()).isTrue();
            assertThat(summary.subtitleMetadataAndIdempotencyVerified()).isTrue();
            assertThat(summary.cdnProbeStatus()).isEqualTo(HybridR2HlsSmokeFixture.CdnProbeStatus.NOT_EXECUTED);
            assertThat(summary.privateOriginProbeStatus()).isEqualTo(HybridR2HlsSmokeFixture.PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED);
            assertThat(summary.privateOriginHttpStatus()).isEqualTo(403);
            assertThat(summary.httpProbeCount()).isEqualTo(1);
            assertThat(summary.totalDeleteOps()).isZero();
            assertThat(summary.totalForbiddenOps()).isZero();

            // Verify exact bucket contents: PUBLIC has 4 video + 3 copied audio + 1 VTT = 8; PRIVATE has 3 audio
            assertThat(pubS3.stored).hasSize(8);
            assertThat(privS3.stored).hasSize(3);
            assertThat(pubS3.stored.keySet()).noneMatch(k -> k.startsWith(summary.privateAudioPrefix().value()));
            assertThat(privS3.stored.keySet()).noneMatch(k -> k.startsWith(summary.publicVideoPrefix().value()));

            // Verify every PUT used If-None-Match: * and master.m3u8 was uploaded 4th among initial video PUTs
            assertThat(pubS3.recordedPuts).allSatisfy(req -> assertThat(req.ifNoneMatch()).isEqualTo("*"));
            assertThat(privS3.recordedPuts).allSatisfy(req -> assertThat(req.ifNoneMatch()).isEqualTo("*"));
            assertThat(pubS3.recordedPuts.get(3).key()).endsWith("/master.m3u8");

            // Verify operation counts are strictly bounded within derived ceilings
            assertThat(summary.publicPutOps()).isBetween(10, HybridR2HlsSmokeFixture.MAX_PUBLIC_PUT_OPS);
            assertThat(summary.publicGetOps()).isBetween(12, HybridR2HlsSmokeFixture.MAX_PUBLIC_GET_OPS);
            assertThat(summary.publicListOps()).isBetween(4, HybridR2HlsSmokeFixture.MAX_PUBLIC_LIST_OPS);
            assertThat(summary.privatePutOps()).isBetween(9, HybridR2HlsSmokeFixture.MAX_PRIVATE_PUT_OPS);
            assertThat(summary.privateGetOps()).isBetween(18, HybridR2HlsSmokeFixture.MAX_PRIVATE_GET_OPS);
            assertThat(summary.privateListOps()).isBetween(6, HybridR2HlsSmokeFixture.MAX_PRIVATE_LIST_OPS);

            // Verify sanitized residual report tracks exact prefixes, counts, AND exact attempted object keys (R2-SMOKE-02)
            assertThat(summary.residualReport().publicPrefixes()).hasSize(3);
            assertThat(summary.residualReport().privatePrefixes()).hasSize(1);
            assertThat(summary.residualReport().publicObjectKeys()).hasSize(8);
            assertThat(summary.residualReport().privateObjectKeys()).hasSize(3);
            String formattedResiduals = summary.residualReport().formatSingleLine();
            assertThat(formattedResiduals)
                    .contains("scope=ATTEMPTED_NOT_REMOTELY_CONFIRMED")
                    .contains("attemptedPublicKeyCount=8")
                    .contains("attemptedPrivateKeyCount=3")
                    .contains("deletes=0")
                    .contains(summary.publicVideoPrefix().value() + "master.m3u8")
                    .contains(summary.privateAudioPrefix().value() + "playlist.m3u8")
                    .contains(summary.copiedPublicAudioPrefix().value() + "playlist.m3u8")
                    .contains(summary.publicSubtitleKey().value())
                    .doesNotContain(ACCOUNT_ID)
                    .doesNotContain(PUB_AK)
                    .doesNotContain(PUB_SK)
                    .doesNotContain(PRIV_AK)
                    .doesNotContain(PRIV_SK);
            for (String expectedPubKey : summary.residualReport().publicObjectKeys()) {
                assertThat(formattedResiduals).contains(expectedPubKey);
            }
            for (String expectedPrivKey : summary.residualReport().privateObjectKeys()) {
                assertThat(formattedResiduals).contains(expectedPrivKey);
            }
        }

        // Case 2: With approved public CDN -> verifies 2 CDN GETs + 1 private 403 GET (3 bounded HTTP probes)
        var cfgWithCdn = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(PUBLIC_CDN, PUBLIC_CDN));
        var pubBudget2 = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudget2 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 pubS3WithCdn = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudget2);
        SimulatedDualBucketS3 privS3WithCdn = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget2);
        var pair2 = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfgWithCdn.videoAssetId(),
                cfgWithCdn.videoPackageUuid(),
                cfgWithCdn.audioAssetId(),
                cfgWithCdn.privateAudioPackageUuid()
        );

        HybridR2HlsSmokeFixture.HttpProbeClient cdnAndPrivateProbe = (uri, allowedHost) -> {
            assertThat(uri.getHost()).isEqualTo(allowedHost);
            if (allowedHost.equals("hls-pub-smoke.kiemlai.example")) {
                String key = uri.getRawPath().startsWith("/") ? uri.getRawPath().substring(1) : uri.getRawPath();
                StoredObj stored = pubS3WithCdn.stored.get(key);
                assertThat(stored).isNotNull();
                return new HybridR2HlsSmokeFixture.HttpProbeResponse(200, stored.contentType, stored.bytes);
            }
            return new HybridR2HlsSmokeFixture.HttpProbeResponse(401, "application/xml", new byte[0]);
        };

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfgWithCdn.storageProperties(), pubS3WithCdn.client, privS3WithCdn.client)) {
            var summary = HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfgWithCdn, adapter, pubS3WithCdn.client, privS3WithCdn.client,
                    pubBudget2, privBudget2, pair2, cdnAndPrivateProbe
            );
            assertThat(summary.cdnProbeStatus()).isEqualTo(HybridR2HlsSmokeFixture.CdnProbeStatus.VERIFIED_PUBLIC_CDN);
            assertThat(summary.privateOriginProbeStatus()).isEqualTo(HybridR2HlsSmokeFixture.PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED);
            assertThat(summary.privateOriginHttpStatus()).isEqualTo(401);
            assertThat(summary.httpProbeCount()).isEqualTo(3);
            assertThat(summary.totalDeleteOps()).isZero();
        }
    }

    @Test
    @DisplayName("Failure propagation, digest mismatch, private-origin security stop, forbidden operations, budget exhaustion, residual reporting, and safe temp cleanup")
    void failurePropagationSecurityStopsBudgetsResidualsAndSafeCleanup() throws Exception {
        // 1. Forbidden S3 operations (DeleteObject, DeleteObjects, CreateBucket) blocked before network; HeadObject metered in GET/HEAD budget
        var interceptor = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> DeleteObjectRequest.builder().bucket(PUBLIC_BUCKET).key("k").build(), new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("forbids destructive S3 delete");
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> DeleteObjectsRequest.builder().bucket(PUBLIC_BUCKET).build(), new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("forbids destructive S3 delete");
        interceptor.beforeExecution(
                () -> HeadObjectRequest.builder().bucket(PUBLIC_BUCKET).key("k").build(), new ExecutionAttributes());
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> CreateBucketRequest.builder().bucket(PUBLIC_BUCKET).build(), new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CreateBucketRequest");
        assertThat(interceptor.deleteCallCount()).isEqualTo(2);
        assertThat(interceptor.getCallCount()).isEqualTo(1);
        assertThat(interceptor.forbiddenOperationCount()).isEqualTo(3);

        // 2. Digest mismatch on remote PUBLIC_HLS aborts with HybridSmokeExecutionException carrying sanitized residuals and 0 DELETEs
        var cfg1 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var pubBudget1 = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudget1 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 corruptPubS3 = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudget1);
        SimulatedDualBucketS3 cleanPrivS3 = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget1);
        corruptPubS3.corruptStoredKeyOnGet.set("seg_00000.m4s");
        var pair1 = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfg1.videoAssetId(), cfg1.videoPackageUuid(), cfg1.audioAssetId(), cfg1.privateAudioPackageUuid());

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfg1.storageProperties(), corruptPubS3.client, cleanPrivS3.client)) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfg1, adapter, corruptPubS3.client, cleanPrivS3.client, pubBudget1, privBudget1, pair1, null))
                    .isInstanceOf(HybridR2HlsSmokeFixture.HybridSmokeExecutionException.class)
                    .satisfies(ex -> {
                        var smokeEx = (HybridR2HlsSmokeFixture.HybridSmokeExecutionException) ex;
                        assertThat(smokeEx.getMessage()).contains("SHA-256 mismatch");
                        assertThat(smokeEx.residualReport().publicPrefixes()).containsExactly(
                                pair1.videoOnlyPublic().manifest().identity().basePrefix().value());
                        assertThat(smokeEx.residualReport().privatePrefixes()).isEmpty();
                        assertThat(smokeEx.residualReport().publicDeleteOps()).isZero();
                        assertThat(smokeEx.residualReport().privateDeleteOps()).isZero();
                        assertThat(smokeEx.getMessage())
                                .contains("scope=ATTEMPTED_NOT_REMOTELY_CONFIRMED")
                                .contains("attemptedPublicKeyCount=4")
                                .contains("attemptedPublicKeys=")
                                .contains(pair1.videoOnlyPublic().manifest().identity().basePrefix().value() + "master.m3u8")
                                .contains(pair1.videoOnlyPublic().manifest().identity().basePrefix().value() + "video/720p/seg_00000.m4s")
                                .contains("attemptedPrivateKeyCount=0")
                                .contains("deletes=0")
                                .doesNotContain(ACCOUNT_ID)
                                .doesNotContain(PUB_SK)
                                .doesNotContain(PRIV_SK);
                    });
        }

        // 3. Budget exhaustion aborts fail-closed with partial-failure residual report and 0 DELETEs
        var cfg2 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var tightPubBudget = new HybridR2HlsSmokeFixture.SmokeRequestBudgetInterceptor(3, 10, 10, 10);
        var privBudget2 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 budgetPubS3 = new SimulatedDualBucketS3(PUBLIC_BUCKET, tightPubBudget);
        SimulatedDualBucketS3 budgetPrivS3 = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget2);
        var pair2 = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfg2.videoAssetId(), cfg2.videoPackageUuid(), cfg2.audioAssetId(), cfg2.privateAudioPackageUuid());

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfg2.storageProperties(), budgetPubS3.client, budgetPrivS3.client)) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfg2, adapter, budgetPubS3.client, budgetPrivS3.client, tightPubBudget, privBudget2, pair2, null))
                    .isInstanceOf(HybridR2HlsSmokeFixture.HybridSmokeExecutionException.class)
                    .hasMessageContaining("PutObject logical call budget exceeded")
                    .satisfies(ex -> {
                        var smokeEx = (HybridR2HlsSmokeFixture.HybridSmokeExecutionException) ex;
                        assertThat(smokeEx.residualReport().lastStageReached()).isEqualTo("STEP_A_PUBLIC_VIDEO_UPLOAD");
                        assertThat(smokeEx.residualReport().publicDeleteOps()).isZero();
                    });
        }

        // 4. Accidental HTTP 200 on unauthenticated private-origin probe triggers immediate SECURITY STOP
        var cfg3 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var pubBudget3 = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudget3 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 pubS3Leak = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudget3);
        SimulatedDualBucketS3 privS3Leak = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget3);
        var pair3 = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfg3.videoAssetId(), cfg3.videoPackageUuid(), cfg3.audioAssetId(), cfg3.privateAudioPackageUuid());

        HybridR2HlsSmokeFixture.HttpProbeClient leakyPrivateProbe = (uri, host) ->
                new HybridR2HlsSmokeFixture.HttpProbeResponse(200, "application/vnd.apple.mpegurl", "#EXTM3U\n".getBytes(StandardCharsets.UTF_8));

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfg3.storageProperties(), pubS3Leak.client, privS3Leak.client)) {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfg3, adapter, pubS3Leak.client, privS3Leak.client, pubBudget3, privBudget3, pair3, leakyPrivateProbe))
                    .isInstanceOf(HybridR2HlsSmokeFixture.HybridSmokeExecutionException.class)
                    .hasMessageContaining("SECURITY STOP");
        }

        // 5. Safe owned temp directory cleanup deletes owned prefix and refuses unowned directory
        Path ownedTemp = Files.createTempDirectory("kiemlai-hybrid-r2-smoke-");
        Files.writeString(ownedTemp.resolve("probe.txt"), "ok");
        HybridR2HlsSmokeFixture.deleteOwnedTempDirectorySafely(ownedTemp);
        assertThat(Files.exists(ownedTemp)).isFalse();

        Path unownedTemp = Files.createTempDirectory("other-unrelated-dir-");
        try {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.deleteOwnedTempDirectorySafely(unownedTemp))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("unowned directory");
            assertThat(Files.exists(unownedTemp)).isTrue();
        } finally {
            Files.deleteIfExists(unownedTemp);
        }
    }

    @Test
    @DisplayName("R2-SMOKE-01: Bounded HTTP probe enforces end-to-end deadline on stalled body & DNS, byte ceiling, redirect rejection, interrupt handling, strict HTTPS/host checks, and daemon cleanup")
    void boundedHttpProbeTransportEnforcesEndToEndDeadlineByteCeilingRedirectsAndCleanResourceRelease() throws Exception {
        HttpClient probeHttpClient = HybridR2HlsSmokeFixture.newBoundedDaemonHttpClient(Duration.ofSeconds(2));

        // 1. Live executeBoundedHttpGet retains strict HTTPS, allowed-host, URI-hygiene, private-IP, and bounded DNS deadline checks
        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                probeHttpClient, URI.create("http://hls-pub-smoke.kiemlai.example/master.m3u8"),
                "hls-pub-smoke.kiemlai.example", Duration.ofMillis(300), 1024,
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("only permits HTTPS");

        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                probeHttpClient, URI.create("https://other.kiemlai.example/master.m3u8"),
                "hls-pub-smoke.kiemlai.example", Duration.ofMillis(300), 1024,
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-allowlisted target host");

        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                probeHttpClient, URI.create("https://hls-pub-smoke.kiemlai.example/master.m3u8?token=leak"),
                "hls-pub-smoke.kiemlai.example", Duration.ofMillis(300), 1024,
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("userinfo, query, or fragment");

        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                probeHttpClient, URI.create("https://hls-pub-smoke.kiemlai.example/master.m3u8"),
                "hls-pub-smoke.kiemlai.example", Duration.ofMillis(300), 1024,
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("private/loopback DNS");

        assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                probeHttpClient, URI.create("https://hls-pub-smoke.kiemlai.example/master.m3u8"),
                "hls-pub-smoke.kiemlai.example", Duration.ofMillis(300), 1024,
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{10, 0, 0, 5})}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("private/loopback DNS");

        // Stalled DNS resolution terminates strictly within short end-to-end deadline on a daemon thread
        CountDownLatch releaseStalledDns = new CountDownLatch(1);
        long dnsStartNanos = System.nanoTime();
        try {
            assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeBoundedHttpGet(
                    probeHttpClient, URI.create("https://hls-pub-smoke.kiemlai.example/master.m3u8"),
                    "hls-pub-smoke.kiemlai.example", Duration.ofMillis(150), 1024,
                    host -> {
                        try {
                            releaseStalledDns.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})};
                    }))
                    .isInstanceOf(StorageException.class)
                    .hasMessageContaining("timed out during DNS resolution");
            long dnsElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dnsStartNanos);
            assertThat(dnsElapsedMs).isLessThan(1_500L);
        } finally {
            releaseStalledDns.countDown();
        }

        // 2. Real JDK 17 HttpClient transport tests against an isolated local loopback ServerSocket (127.0.0.1:0)
        //    Tests the exact sendAndAwaitBoundedResponse + BoundedByteArrayBodySubscriber without weakening live HTTPS checks.
        ExecutorService serverPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "local-loopback-http-test-server");
            t.setDaemon(true);
            return t;
        });

        try {
            // 2a. Normal bounded response succeeds with exact body and Content-Type
            byte[] normalBody = "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nOK\n".getBytes(StandardCharsets.UTF_8);
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                serverPool.submit(() -> serveSingleRawHttpResponse(server,
                        "HTTP/1.1 200 OK\r\nContent-Type: text/vtt; charset=utf-8\r\nContent-Length: "
                                + normalBody.length + "\r\nConnection: close\r\n\r\n",
                        normalBody, null));
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/ok.vtt"))
                        .GET().timeout(Duration.ofSeconds(2)).build();
                Duration deadline = Duration.ofSeconds(2);
                var resp = HybridR2HlsSmokeFixture.sendAndAwaitBoundedResponse(
                        probeHttpClient, req, 1024, System.nanoTime() + deadline.toNanos(), deadline);
                assertThat(resp.statusCode()).isEqualTo(200);
                assertThat(resp.contentType()).contains("text/vtt");
                assertThat(resp.body()).isEqualTo(normalBody);
            }

            // 2b. Headers received (HTTP 200), then stalled response body -> aborts strictly within 300ms deadline
            CountDownLatch releaseStalledBody = new CountDownLatch(1);
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                byte[] partialChunk = "#EXTM3U\n".getBytes(StandardCharsets.UTF_8);
                serverPool.submit(() -> serveSingleRawHttpResponse(server,
                        "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: 4096\r\n\r\n",
                        partialChunk, releaseStalledBody));
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/stalled.m3u8"))
                        .GET().timeout(Duration.ofSeconds(5)).build();
                Duration shortDeadline = Duration.ofMillis(300);
                long stallStartNanos = System.nanoTime();
                assertThatThrownBy(() -> HybridR2HlsSmokeFixture.sendAndAwaitBoundedResponse(
                        probeHttpClient, req, 4096, System.nanoTime() + shortDeadline.toNanos(), shortDeadline))
                        .isInstanceOf(StorageException.class)
                        .hasMessageContaining("exceeded end-to-end deadline");
                long stallElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stallStartNanos);
                assertThat(stallElapsedMs).isLessThan(2_000L);
            } finally {
                releaseStalledBody.countDown();
            }

            // 2c. Response exceeding maxBodyBytes ceiling rejected fail-closed
            byte[] oversized = new byte[8192];
            java.util.Arrays.fill(oversized, (byte) 'A');
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                serverPool.submit(() -> serveSingleRawHttpResponse(server,
                        "HTTP/1.1 200 OK\r\nContent-Type: text/vtt\r\nContent-Length: "
                                + oversized.length + "\r\nConnection: close\r\n\r\n",
                        oversized, null));
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/big.vtt"))
                        .GET().timeout(Duration.ofSeconds(2)).build();
                Duration deadline = Duration.ofSeconds(2);
                assertThatThrownBy(() -> HybridR2HlsSmokeFixture.sendAndAwaitBoundedResponse(
                        probeHttpClient, req, 1024, System.nanoTime() + deadline.toNanos(), deadline))
                        .isInstanceOf(StorageException.class)
                        .hasMessageContaining("exceeded max bytes (1024)");
            }

            // 2d. Redirect response (302) rejected fail-closed without following Location
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                serverPool.submit(() -> serveSingleRawHttpResponse(server,
                        "HTTP/1.1 302 Found\r\nLocation: https://evil.example/redirected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        new byte[0], null));
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/redir"))
                        .GET().timeout(Duration.ofSeconds(2)).build();
                Duration deadline = Duration.ofSeconds(2);
                assertThatThrownBy(() -> HybridR2HlsSmokeFixture.sendAndAwaitBoundedResponse(
                        probeHttpClient, req, 1024, System.nanoTime() + deadline.toNanos(), deadline))
                        .isInstanceOf(StorageException.class)
                        .hasMessageContaining("rejected unexpected HTTP redirect (302)");
            }

            // 2e. Interrupted caller thread during stalled body cancels probe and preserves interrupt status
            CountDownLatch releaseInterruptedBody = new CountDownLatch(1);
            CountDownLatch headersSent = new CountDownLatch(1);
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                serverPool.submit(() -> {
                    try (Socket s = server.accept()) {
                        drainHttpRequestHeaders(s.getInputStream());
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4096\r\n\r\npartial")
                                .getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        headersSent.countDown();
                        releaseInterruptedBody.await(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // Expected on client disconnect/cancel
                    }
                });
                AtomicReference<Throwable> thrown = new AtomicReference<>();
                AtomicBoolean interruptPreserved = new AtomicBoolean(false);
                Thread caller = new Thread(() -> {
                    try {
                        HttpRequest req = HttpRequest.newBuilder(
                                        URI.create("http://127.0.0.1:" + server.getLocalPort() + "/interrupt"))
                                .GET().timeout(Duration.ofSeconds(5)).build();
                        Duration deadline = Duration.ofSeconds(5);
                        HybridR2HlsSmokeFixture.sendAndAwaitBoundedResponse(
                                probeHttpClient, req, 4096, System.nanoTime() + deadline.toNanos(), deadline);
                    } catch (Throwable t) {
                        thrown.set(t);
                        interruptPreserved.set(Thread.currentThread().isInterrupted());
                    }
                }, "probe-interrupt-caller");
                caller.setDaemon(true);
                caller.start();
                assertThat(headersSent.await(2, TimeUnit.SECONDS)).isTrue();
                caller.interrupt();
                caller.join(2_000L);
                assertThat(caller.isAlive()).isFalse();
                assertThat(thrown.get())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("interrupted");
                assertThat(interruptPreserved.get()).isTrue();
            } finally {
                releaseInterruptedBody.countDown();
            }

            // 3. Verify zero non-daemon probe helper threads remain that could prevent JVM/Maven exit
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t.getName().startsWith("hybrid-r2-smoke-")) {
                    assertThat(t.isDaemon())
                            .as("Smoke helper thread [%s] must be daemon so it cannot block Maven shutdown", t.getName())
                            .isTrue();
                }
            }
        } finally {
            serverPool.shutdownNow();
        }
    }

    @Test
    @DisplayName("R2-LIVE-CORRECTIVE01: Private-origin probe accepts 401, 403, or exact R2 400 InvalidArgument/Authorization XML and fails closed on all other responses and XXE/DTD payloads")
    void privateOriginProbeAccepts401Or403OrExactR2MissingAuthorizationXmlAndFailsClosedOtherwise() {
        String exactR2Xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Error><Code>InvalidArgument</Code><Message>Authorization</Message></Error>";
        byte[] exactR2XmlBytes = exactR2Xml.getBytes(StandardCharsets.UTF_8);
        assertThat(exactR2XmlBytes).hasSize(113);

        // 1 & 2. HTTP 401 and HTTP 403 are accepted
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(401, "application/xml", new byte[0]))).isTrue();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(403, "application/xml", "<Error/>".getBytes(StandardCharsets.UTF_8)))).isTrue();

        // 3. HTTP 400 with application/xml (with or without charset) or text/xml and exact R2 InvalidArgument/Authorization XML is accepted
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", exactR2XmlBytes))).isTrue();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml; charset=utf-8", exactR2XmlBytes))).isTrue();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "text/xml; charset=UTF-8", exactR2XmlBytes))).isTrue();

        // End-to-end protocol execution with exact live R2 HTTP 400 XML response succeeds and preserves http=400 in summary
        var cfgR2400 = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var pubBudgetR2400 = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudgetR2400 = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 pubS3R2400 = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudgetR2400);
        SimulatedDualBucketS3 privS3R2400 = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudgetR2400);
        var pairR2400 = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                cfgR2400.videoAssetId(), cfgR2400.videoPackageUuid(), cfgR2400.audioAssetId(), cfgR2400.privateAudioPackageUuid());
        HybridR2HlsSmokeFixture.HttpProbeClient exactR2400Probe = (uri, allowedHost) -> {
            assertThat(uri.getHost()).isEqualTo(allowedHost);
            return new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", exactR2XmlBytes);
        };
        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfgR2400.storageProperties(), pubS3R2400.client, privS3R2400.client)) {
            var summary = HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfgR2400, adapter, pubS3R2400.client, privS3R2400.client,
                    pubBudgetR2400, privBudgetR2400, pairR2400, exactR2400Probe
            );
            assertThat(summary.privateOriginProbeStatus())
                    .isEqualTo(HybridR2HlsSmokeFixture.PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED);
            assertThat(summary.privateOriginHttpStatus()).isEqualTo(400);
            assertThat(summary.httpProbeCount()).isEqualTo(1);
            assertThat(summary.totalDeleteOps()).isZero();
            assertThat(summary.totalForbiddenOps()).isZero();
            assertThat(summary.formatSummaryLine())
                    .contains("privOriginProbe=REJECTED_UNAUTHENTICATED(http=400)")
                    .doesNotContain(ACCOUNT_ID)
                    .doesNotContain(PUB_SK)
                    .doesNotContain(PRIV_SK);
        }

        // 4. HTTP 400 with InvalidArgument + different Message is rejected
        for (String badMessageXml : List.of(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message>Invalid bucket name</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message>Authorization header malformed</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message>authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message></Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code></Error>"
        )) {
            assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                    new HybridR2HlsSmokeFixture.HttpProbeResponse(
                            400, "application/xml", badMessageXml.getBytes(StandardCharsets.UTF_8))))
                    .as("Must reject HTTP 400 XML with unexpected Message: %s", badMessageXml)
                    .isFalse();
        }

        // 5. HTTP 400 with different Code + Authorization Message is rejected
        for (String badCodeXml : List.of(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>MalformedXML</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>BadRequest</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>MissingSecurityHeader</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>invalidargument</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Message>Authorization</Message></Error>"
        )) {
            assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                    new HybridR2HlsSmokeFixture.HttpProbeResponse(
                            400, "application/xml", badCodeXml.getBytes(StandardCharsets.UTF_8))))
                    .as("Must reject HTTP 400 XML with unexpected Code: %s", badCodeXml)
                    .isFalse();
        }

        // 6. HTTP 400 with malformed XML, non-XML content type, empty/null/oversized body, or wrong root element is rejected
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(null)).isFalse();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", "<Error><Code>InvalidArgument".getBytes(StandardCharsets.UTF_8)))).isFalse();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", new byte[0]))).isFalse();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", null))).isFalse();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, "application/xml", new byte[HybridR2HlsSmokeFixture.MAX_HTTP_PROBE_BODY_BYTES + 1]))).isFalse();
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(
                        400, "application/xml",
                        "<Response><Code>InvalidArgument</Code><Message>Authorization</Message></Response>".getBytes(StandardCharsets.UTF_8)))).isFalse();
        for (String nonXmlContentType : List.of("text/plain", "application/json", "text/html", "application/octet-stream", "")) {
            assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                    new HybridR2HlsSmokeFixture.HttpProbeResponse(400, nonXmlContentType, exactR2XmlBytes)))
                    .as("Must reject HTTP 400 with non-XML Content-Type [%s]", nonXmlContentType)
                    .isFalse();
        }
        assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(400, null, exactR2XmlBytes))).isFalse();

        // 7. HTTP 400 XML with DOCTYPE/XXE, parameter entities, duplicate Code/Message, or nested child elements is rejected fail-closed
        for (String hostileOrAmbiguousXml : List.of(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE Error [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><Error><Code>InvalidArgument</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE Error [<!ENTITY auth \"Authorization\">]><Error><Code>InvalidArgument</Code><Message>&auth;</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE Error SYSTEM \"http://127.0.0.1:9/forbidden.dtd\"><Error><Code>InvalidArgument</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Code>Other</Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message>Authorization</Message><Message>Other</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code><span>InvalidArgument</span></Code><Message>Authorization</Message></Error>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>InvalidArgument</Code><Message><span>Authorization</span></Message></Error>"
        )) {
            assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                    new HybridR2HlsSmokeFixture.HttpProbeResponse(
                            400, "application/xml", hostileOrAmbiguousXml.getBytes(StandardCharsets.UTF_8))))
                    .as("Must reject hostile or ambiguous XML fail-closed: %s", hostileOrAmbiguousXml)
                    .isFalse();
        }

        // 8 & 9. HTTP 200, 206, 3xx, 404, 429, 5xx are ALWAYS rejected even if body contains the exact R2 XML
        for (int disallowedStatus : List.of(200, 206, 301, 302, 307, 404, 429, 500, 503)) {
            assertThat(HybridR2HlsSmokeFixture.isAcceptedUnauthenticatedPrivateOriginRejection(
                    new HybridR2HlsSmokeFixture.HttpProbeResponse(disallowedStatus, "application/xml", exactR2XmlBytes)))
                    .as("Must reject HTTP %d even with matching XML body", disallowedStatus)
                    .isFalse();
        }

        // End-to-end fail-closed check: arbitrary HTTP 400 and HTTP 206 trigger SECURITY STOP without printing raw response body
        for (HybridR2HlsSmokeFixture.HttpProbeResponse rejectedResp : List.of(
                new HybridR2HlsSmokeFixture.HttpProbeResponse(
                        400,
                        "application/xml",
                        "<Error><Code>InvalidArgument</Code><Message>RAW_SENSITIVE_BODY_MARKER_400</Message></Error>".getBytes(StandardCharsets.UTF_8)),
                new HybridR2HlsSmokeFixture.HttpProbeResponse(
                        206,
                        "application/vnd.apple.mpegurl",
                        "#EXTM3U\nRAW_SENSITIVE_BODY_MARKER_206\n".getBytes(StandardCharsets.UTF_8))
        )) {
            var cfgFail = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
            var pubBudgetFail = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
            var privBudgetFail = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
            SimulatedDualBucketS3 pubS3Fail = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudgetFail);
            SimulatedDualBucketS3 privS3Fail = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudgetFail);
            var pairFail = HybridR2HlsSmokeFixture.buildDeterministicOfflineBundles(
                    cfgFail.videoAssetId(), cfgFail.videoPackageUuid(), cfgFail.audioAssetId(), cfgFail.privateAudioPackageUuid());
            try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                    cfgFail.storageProperties(), pubS3Fail.client, privS3Fail.client)) {
                assertThatThrownBy(() -> HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                        cfgFail, adapter, pubS3Fail.client, privS3Fail.client,
                        pubBudgetFail, privBudgetFail, pairFail, (uri, host) -> rejectedResp))
                        .isInstanceOf(HybridR2HlsSmokeFixture.HybridSmokeExecutionException.class)
                        .hasMessageContaining("STEP_G_NEGATIVE_PRIVATE_ORIGIN_PROBE")
                        .hasMessageContaining("SECURITY STOP")
                        .hasMessageContaining("HTTP " + rejectedResp.statusCode())
                        .hasMessageNotContaining("RAW_SENSITIVE_BODY_MARKER_400")
                        .hasMessageNotContaining("RAW_SENSITIVE_BODY_MARKER_206")
                        .hasMessageNotContaining(ACCOUNT_ID)
                        .hasMessageNotContaining(PUB_SK)
                        .hasMessageNotContaining(PRIV_SK);
            }
        }
    }

    private static void serveSingleRawHttpResponse(
            ServerSocket server,
            String rawHeaders,
            byte[] bodyBytes,
            CountDownLatch stallAfterBodyLatch
    ) {
        try (Socket socket = server.accept()) {
            drainHttpRequestHeaders(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            out.write(rawHeaders.getBytes(StandardCharsets.US_ASCII));
            if (bodyBytes != null && bodyBytes.length > 0) {
                out.write(bodyBytes);
            }
            out.flush();
            if (stallAfterBodyLatch != null) {
                stallAfterBodyLatch.await(5, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
            // Expected when client aborts/cancels connection on timeout or byte ceiling
        }
    }

    private static void drainHttpRequestHeaders(InputStream in) throws IOException {
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    return;
                }
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
    }

    @Test
    @Tag("local-ffmpeg")
    @EnabledIf("isFfmpegAndFfprobeAvailable")
    @DisplayName("Real local FFmpeg 6s 720p synthetic fixture generates genuine fMP4 VIDEO_ONLY + AUDIO_ONLY bundles and passes full offline dual-bucket smoke protocol")
    void realLocalFfmpegSyntheticFixturePassesFullOfflineHybridProtocol() throws Exception {
        var cfg = HybridR2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs(null, null));
        var realFfmpegPair = HybridR2HlsSmokeFixture.generateRealFfmpegSyntheticBundles(
                cfg.videoAssetId(),
                cfg.videoPackageUuid(),
                cfg.audioAssetId(),
                cfg.privateAudioPackageUuid()
        );

        var videoManifest = realFfmpegPair.videoOnlyPublic().manifest();
        var audioManifest = realFfmpegPair.audioOnlyPrivate().manifest();
        assertThat(realFfmpegPair.videoOnlyPublic().generatedByRealFfmpeg()).isTrue();
        assertThat(realFfmpegPair.audioOnlyPrivate().generatedByRealFfmpeg()).isTrue();
        assertThat(videoManifest.identity().destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
        assertThat(videoManifest.identity().basePrefix().value()).startsWith(HlsPackageKeyValidator.V2_VIDEO_PREFIX_ROOT);
        assertThat(audioManifest.identity().destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
        assertThat(audioManifest.identity().basePrefix().value()).startsWith(HlsPackageKeyValidator.V2_AUDIO_PREFIX_ROOT);
        assertThat(videoManifest.objectCount()).isBetween(4, HybridR2HlsSmokeFixture.SMOKE_MAX_OBJECTS_PER_PACKAGE);
        assertThat(audioManifest.objectCount()).isBetween(3, HybridR2HlsSmokeFixture.SMOKE_MAX_OBJECTS_PER_PACKAGE);
        assertThat(videoManifest.totalSizeBytes() + audioManifest.totalSizeBytes())
                .isLessThanOrEqualTo(HybridR2HlsSmokeFixture.SMOKE_MAX_TOTAL_PACKAGE_BYTES);

        var pubBudget = HybridR2HlsSmokeFixture.newDefaultPublicBudgetInterceptor();
        var privBudget = HybridR2HlsSmokeFixture.newDefaultPrivateBudgetInterceptor();
        SimulatedDualBucketS3 pubS3 = new SimulatedDualBucketS3(PUBLIC_BUCKET, pubBudget);
        SimulatedDualBucketS3 privS3 = new SimulatedDualBucketS3(PRIVATE_BUCKET, privBudget);
        HybridR2HlsSmokeFixture.HttpProbeClient priv403Probe = (uri, host) ->
                new HybridR2HlsSmokeFixture.HttpProbeResponse(403, "application/xml", new byte[0]);

        try (R2HlsDualDestinationStorageAdapter adapter = new R2HlsDualDestinationStorageAdapter(
                cfg.storageProperties(), pubS3.client, privS3.client)) {
            var summary = HybridR2HlsSmokeFixture.executeHybridSmokeProtocol(
                    cfg, adapter, pubS3.client, privS3.client, pubBudget, privBudget, realFfmpegPair, priv403Probe
            );

            assertThat(summary.generatedByRealFfmpeg()).isTrue();
            assertThat(summary.totalDeleteOps()).isZero();
            assertThat(summary.totalForbiddenOps()).isZero();
            assertThat(summary.cdnProbeStatus()).isEqualTo(HybridR2HlsSmokeFixture.CdnProbeStatus.NOT_EXECUTED);
            assertThat(summary.privateOriginProbeStatus())
                    .isEqualTo(HybridR2HlsSmokeFixture.PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED);

            System.out.printf(
                    "REAL-FFMPEG-HYBRID-OFFLINE-METRICS srcMp4Bytes=%d srcWavBytes=%d videoObjs=%d videoBytes=%d audioObjs=%d audioBytes=%d "
                            + "copiedAudioObjs=%d subtitleBytes=%d pubOps(put=%d,get=%d,list=%d,total=%d) privOps(put=%d,get=%d,list=%d,total=%d) totalS3Ops=%d%n",
                    realFfmpegPair.syntheticSourceMp4Bytes(),
                    realFfmpegPair.syntheticSourceAudioBytes(),
                    summary.publicVideoObjectCount(),
                    summary.publicVideoTotalBytes(),
                    summary.privateAudioObjectCount(),
                    summary.privateAudioTotalBytes(),
                    summary.copiedPublicAudioObjectCount(),
                    summary.publicSubtitleBytes(),
                    summary.publicPutOps(),
                    summary.publicGetOps(),
                    summary.publicListOps(),
                    summary.publicTotalOps(),
                    summary.privatePutOps(),
                    summary.privateGetOps(),
                    summary.privateListOps(),
                    summary.privateTotalOps(),
                    summary.totalLogicalS3Ops()
            );
        }
    }

    private record StoredObj(byte[] bytes, String contentType, String cacheControl) {
    }

    private static final class SimulatedDualBucketS3 {
        private final Map<String, StoredObj> stored = new ConcurrentHashMap<>();
        private final List<PutObjectRequest> recordedPuts = Collections.synchronizedList(new ArrayList<>());
        private final AtomicBoolean failPutTransientOnce = new AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicReference<String> corruptStoredKeyOnGet =
                new java.util.concurrent.atomic.AtomicReference<>();
        private final S3Client client = mock(S3Client.class);

        private SimulatedDualBucketS3(
                String expectedBucket,
                HybridR2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor
        ) {
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket PUT rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                if (failPutTransientOnce.compareAndSet(true, false)) {
                    throw SdkClientException.create("Simulated transient socket timeout");
                }
                RequestBody body = inv.getArgument(1);
                byte[] payload;
                try (InputStream in = body.contentStreamProvider().newStream()) {
                    payload = in.readAllBytes();
                } catch (IOException ex) {
                    throw SdkClientException.create("Failed reading RequestBody", ex);
                }
                recordedPuts.add(req);
                if ("*".equals(req.ifNoneMatch()) && stored.containsKey(req.key())) {
                    throw S3Exception.builder()
                            .statusCode(412)
                            .awsErrorDetails(AwsErrorDetails.builder().errorCode("PreconditionFailed").build())
                            .message("Precondition Failed")
                            .build();
                }
                stored.put(req.key(), new StoredObj(payload, req.contentType(), req.cacheControl()));
                return PutObjectResponse.builder().build();
            });

            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket GET rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                StoredObj obj = stored.get(req.key());
                if (obj == null) {
                    throw NoSuchKeyException.builder().statusCode(404).message("NoSuchKey").build();
                }
                byte[] bytes = obj.bytes;
                String corruptSuffix = corruptStoredKeyOnGet.get();
                if (corruptSuffix != null && req.key().endsWith(corruptSuffix)) {
                    bytes = obj.bytes.clone();
                    bytes[0] = (byte) (bytes[0] ^ 0x5A);
                }
                GetObjectResponse resp = GetObjectResponse.builder()
                        .contentLength((long) bytes.length)
                        .contentType(obj.contentType)
                        .cacheControl(obj.cacheControl)
                        .build();
                return new ResponseInputStream<>(resp, AbortableInputStream.create(new ByteArrayInputStream(bytes)));
            });

            when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Cross-bucket LIST rejected: expected " + expectedBucket + ", got " + req.bucket());
                }
                List<S3Object> matching = stored.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(req.prefix()))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().bytes.length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(matching).isTruncated(false).build();
            });

            when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(inv -> {
                DeleteObjectRequest req = inv.getArgument(0);
                budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                throw new AssertionError("DeleteObject is forbidden in Hybrid smoke harness");
            });
            when(client.deleteObjects(any(DeleteObjectsRequest.class))).thenAnswer(inv -> {
                DeleteObjectsRequest req = inv.getArgument(0);
                budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                throw new AssertionError("DeleteObjects is forbidden in Hybrid smoke harness");
            });
        }
    }
}
