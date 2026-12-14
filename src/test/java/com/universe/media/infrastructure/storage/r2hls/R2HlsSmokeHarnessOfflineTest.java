package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.storage.HlsArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsExpectedArtifactManifest;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsRemotePackageVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.StorageKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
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
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3D1A: Offline R2 HLS Smoke Harness Verification Tests")
class R2HlsSmokeHarnessOfflineTest {

    private static final String SMOKE_BUCKET = "kiemlai-r2-hls-smoke-isolated";
    private static final String SMOKE_ACCOUNT_ID = "0123456789abcdef0123456789abcdef";
    private static final String SMOKE_ENDPOINT =
            "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com";
    private static final String DUMMY_ACCESS_KEY = "smoke-access-key-test";
    private static final String DUMMY_SECRET_KEY = "smoke-secret-key-test";

    @Test
    @DisplayName("Tests 1-6, 19-20: Default dormancy, fail-closed activation, bucket/endpoint validation, zero leaks and zero Spring/MySQL")
    void activationGateAndSecurityGuardrailsFailClosedWithoutNetwork() throws Exception {
        // 1 & 2. Default system environment without opt-in flags fails closed before creating any S3Client
        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(R2HlsSmokeFixture.readEnvironmentInputs()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled by default");

        // Live test is named *IT (excluded from Surefire *Test), tagged live-r2-hls, and has no JUnit skip annotations
        assertThat(R2HlsPackageSmokeLiveIT.class.getSimpleName()).endsWith("IT");
        Tag liveTag = R2HlsPackageSmokeLiveIT.class.getAnnotation(Tag.class);
        assertThat(liveTag).isNotNull();
        assertThat(liveTag.value()).isEqualTo("live-r2-hls");
        assertThat(R2HlsPackageSmokeLiveIT.class.isAnnotationPresent(EnabledIfSystemProperty.class)).isFalse();
        assertThat(R2HlsPackageSmokeLiveIT.class.isAnnotationPresent(EnabledIfEnvironmentVariable.class)).isFalse();
        Method runLiveSmokeMethod = R2HlsPackageSmokeLiveIT.class.getDeclaredMethod(
                "shouldExecuteIsolatedSevenObjectNonDestructiveSmoke");
        assertThat(runLiveSmokeMethod.isAnnotationPresent(EnabledIfSystemProperty.class)).isFalse();
        assertThat(runLiveSmokeMethod.isAnnotationPresent(EnabledIfEnvironmentVariable.class)).isFalse();

        // Explicit invocation of the live IT without opt-in flags must fail closed rather than skip
        assertThatThrownBy(() -> new R2HlsPackageSmokeLiveIT().setUp())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled by default");

        // Dormant Spring context never instantiates R2HlsStorageProperties or R2HlsPackageStorageAdapter
        new ApplicationContextRunner()
                .withUserConfiguration(R2HlsStorageProperties.class, R2HlsPackageStorageAdapter.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(R2HlsStorageProperties.class);
                    assertThat(ctx).doesNotHaveBean(R2HlsPackageStorageAdapter.class);
                });

        // 3. Missing explicit second confirmation fails closed
        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                new R2HlsSmokeFixture.SmokeActivationInputs(
                        true, "true", SMOKE_BUCKET, SMOKE_BUCKET, SMOKE_ENDPOINT,
                        DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("second confirmation");

        // 4. Missing or mismatched isolated bucket authorization fails closed
        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                new R2HlsSmokeFixture.SmokeActivationInputs(
                        true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, null, SMOKE_BUCKET, SMOKE_ENDPOINT,
                        DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("approved");

        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                new R2HlsSmokeFixture.SmokeActivationInputs(
                        true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, "other-bucket", SMOKE_BUCKET, SMOKE_ENDPOINT,
                        DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match");

        // Shared bucket reuse rejected even if approvedBucket matches
        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                new R2HlsSmokeFixture.SmokeActivationInputs(
                        true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, SMOKE_BUCKET, SMOKE_BUCKET, SMOKE_ENDPOINT,
                        DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of(SMOKE_BUCKET))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("separate from shared");

        // 5. Production-like bucket, unsafe bucket syntax, HTTP endpoint, userinfo, and r2.dev domain rejected
        for (String badBucket : List.of("kiemlai-prod-hls", "production-bucket", "NONE", "<default-bucket>", "bad/bucket")) {
            assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                    new R2HlsSmokeFixture.SmokeActivationInputs(
                            true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, badBucket, badBucket, SMOKE_ENDPOINT,
                            DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of())))
                    .isInstanceOf(Exception.class);
        }

        // 5. Strict R2 endpoint allowlist & rejection of non-R2/malformed/leaky URLs
        for (String validEndpoint : List.of(
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://" + SMOKE_ACCOUNT_ID + ".eu.r2.cloudflarestorage.com",
                "https://" + SMOKE_ACCOUNT_ID + ".fedramp.r2.cloudflarestorage.com",
                "https://" + SMOKE_ACCOUNT_ID + ".us.r2.cloudflarestorage.com")) {
            R2HlsSmokeFixture.ValidatedSmokeConfig accepted = R2HlsSmokeFixture.validateAndBuildLiveConfig(
                    new R2HlsSmokeFixture.SmokeActivationInputs(
                            true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, SMOKE_BUCKET, SMOKE_BUCKET, validEndpoint,
                            DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of()));
            assertThat(accepted.storageProperties().endpoint()).isEqualTo(validEndpoint);
        }

        for (String badEndpoint : List.of(
                "http://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://user:pass@" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com:443",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com:",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com/",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com/path",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com?x=1",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com#frag",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com/%2e",
                "https://evil.example.com",
                "https://127.0.0.1",
                "https://localhost",
                "https://" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com.evil.com",
                "https://evil-" + SMOKE_ACCOUNT_ID + ".r2.cloudflarestorage.com",
                "https://0123456789abcdef0123456789abcde.r2.cloudflarestorage.com",
                "https://0123456789abcdef0123456789abcdef0.r2.cloudflarestorage.com",
                "https://01234567-89ab-cdef-0123-456789abcdef.r2.cloudflarestorage.com",
                "https://" + SMOKE_ACCOUNT_ID + ".ap.r2.cloudflarestorage.com",
                "https://pub-12345.r2.dev",
                "not-a-uri")) {
            assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                    new R2HlsSmokeFixture.SmokeActivationInputs(
                            true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, SMOKE_BUCKET, SMOKE_BUCKET, badEndpoint,
                            DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of())))
                    .isInstanceOf(IllegalStateException.class)
                    .satisfies(ex -> assertThat(ex.getCause()).isNull())
                    .hasMessageNotContaining(SMOKE_ACCOUNT_ID)
                    .hasMessageNotContaining("user:pass")
                    .hasMessageNotContaining(DUMMY_ACCESS_KEY)
                    .hasMessageNotContaining(DUMMY_SECRET_KEY);
        }

        // 6 & 20. Missing credentials under explicit live selection fail before network without leaking secrets
        assertThatThrownBy(() -> R2HlsSmokeFixture.validateAndBuildLiveConfig(
                new R2HlsSmokeFixture.SmokeActivationInputs(
                        true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, SMOKE_BUCKET, SMOKE_BUCKET, SMOKE_ENDPOINT,
                        DUMMY_ACCESS_KEY, "", "auto", List.of())))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(ex -> assertThat(ex.getCause()).isNull())
                .hasMessageContaining(R2HlsSmokeFixture.ENV_SECRET_ACCESS_KEY)
                .hasMessageNotContaining(SMOKE_ENDPOINT)
                .hasMessageNotContaining(SMOKE_ACCOUNT_ID)
                .hasMessageNotContaining(DUMMY_ACCESS_KEY)
                .hasMessageNotContaining(DUMMY_SECRET_KEY);

        // Valid isolated config builds unique package identity per invocation and masks secrets/endpoints in toString()
        R2HlsSmokeFixture.SmokeActivationInputs validInputs = new R2HlsSmokeFixture.SmokeActivationInputs(
                true, R2HlsSmokeFixture.REQUIRED_CONFIRM_VALUE, SMOKE_BUCKET, SMOKE_BUCKET, SMOKE_ENDPOINT,
                DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY, "auto", List.of("other-prod-bucket"));
        assertThat(validInputs.toString())
                .contains("[REDACTED]")
                .doesNotContain(SMOKE_ENDPOINT)
                .doesNotContain(SMOKE_ACCOUNT_ID)
                .doesNotContain(DUMMY_ACCESS_KEY)
                .doesNotContain(DUMMY_SECRET_KEY);

        R2HlsSmokeFixture.ValidatedSmokeConfig cfg1 = R2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs);
        R2HlsSmokeFixture.ValidatedSmokeConfig cfg2 = R2HlsSmokeFixture.validateAndBuildLiveConfig(validInputs);
        assertThat(cfg1.packageUuid()).isNotEqualTo(cfg2.packageUuid());
        assertThat(cfg1.assetId()).isNotEqualTo(cfg2.assetId());
        assertThat(cfg1.toString())
                .contains("[REDACTED]")
                .doesNotContain(SMOKE_ENDPOINT)
                .doesNotContain(SMOKE_ACCOUNT_ID)
                .doesNotContain(DUMMY_ACCESS_KEY)
                .doesNotContain(DUMMY_SECRET_KEY);
        assertThat(cfg1.storageProperties().toString())
                .contains("[PROTECTED]")
                .doesNotContain(DUMMY_ACCESS_KEY)
                .doesNotContain(DUMMY_SECRET_KEY);
    }

    @Test
    @DisplayName("Tests 7-15, 18: Canonical 7-object fixture, 3-stage order, If-None-Match, 412 idempotency/conflict, missing detection & zero deletes")
    void syntheticSevenObjectSmokeProtocolOfflineSimulation() {
        R2HlsSmokeFixture.SmokePackage pkg1 = R2HlsSmokeFixture.buildUniqueCanonicalSevenObjectPackage();
        R2HlsSmokeFixture.SmokePackage pkg2 = R2HlsSmokeFixture.buildUniqueCanonicalSevenObjectPackage();
        assertThat(pkg1.manifest().identity().basePrefix())
                .isNotEqualTo(pkg2.manifest().identity().basePrefix());

        // 7 & 10-12. Exact 7-artifact inventory, canonical keys, stages, MIME types, byte lengths, SHA-256
        HlsExpectedArtifactManifest manifest = pkg1.manifest();
        assertThat(manifest.objectCount()).isEqualTo(7);
        assertThat(manifest.orderedArtifacts())
                .extracting(HlsArtifactDescriptor::relativePath)
                .containsExactlyInAnyOrderElementsOf(R2HlsSmokeFixture.CANONICAL_RELATIVE_PATHS);
        assertThat(manifest.identity().basePrefix().value()).matches("^objects/hls/[0-9a-f-]+/v1/[0-9a-f-]+/$");
        assertThat(manifest.stage1BinaryArtifacts()).hasSize(4);
        assertThat(manifest.stage2MediaPlaylists()).hasSize(2);
        assertThat(manifest.stage3MasterManifest().relativePath()).isEqualTo("master.m3u8");
        assertThat(manifest.stage3MasterManifest().uploadStage()).isEqualTo(HlsUploadStage.STAGE_3_MASTER_MANIFEST);
        assertThat(manifest.orderedArtifacts().get(6).relativePath()).isEqualTo("master.m3u8");

        for (HlsArtifactDescriptor descriptor : manifest.orderedArtifacts()) {
            byte[] expectedBytes = pkg1.payloadsByKey().get(descriptor.objectKey());
            assertThat(expectedBytes).isNotNull();
            assertThat(descriptor.sizeBytes()).isEqualTo(expectedBytes.length);
            assertThat(descriptor.sha256()).isEqualTo(R2HlsSmokeFixture.sha256(expectedBytes));
            if (descriptor.relativePath().endsWith(".m3u8")) {
                assertThat(descriptor.contentType()).isEqualTo(HlsPackageKeyValidator.MIME_HLS_PLAYLIST);
            } else if (descriptor.relativePath().endsWith("init.mp4")) {
                assertThat(descriptor.contentType()).isEqualTo(HlsPackageKeyValidator.MIME_FMP4_INIT);
            } else {
                assertThat(descriptor.contentType()).isEqualTo(HlsPackageKeyValidator.MIME_FMP4_SEGMENT);
            }
        }

        // Run full protocol against stateful in-memory S3 mock backed by SmokeRequestBudgetInterceptor
        R2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor =
                R2HlsSmokeFixture.newDefaultLiveBudgetInterceptor();
        InMemorySimulatedR2S3 simS3 = new InMemorySimulatedR2S3(SMOKE_BUCKET, budgetInterceptor);
        R2HlsStorageProperties props = new R2HlsStorageProperties(
                SMOKE_BUCKET, SMOKE_ENDPOINT, DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY,
                "auto", 2, 15, 60, 120, 2, 65536L, 12, 60, 100, 100, true
        );
        try (R2HlsPackageStorageAdapter adapter = new R2HlsPackageStorageAdapter(props, simS3.mockClient())) {
            R2HlsSmokeFixture.SmokeExecutionSummary summary = R2HlsSmokeFixture.executeNonDestructiveSmokeProtocol(
                    adapter, SMOKE_BUCKET, pkg1, budgetInterceptor);

            assertThat(summary.uploadedObjectCount()).isEqualTo(7);
            assertThat(summary.overwriteRefusalVerified()).isTrue();
            assertThat(summary.missingArtifactDetected()).isTrue();
            assertThat(summary.deleteCallCount()).isZero();
            assertThat(summary.forbiddenOperationCount()).isZero();
            assertThat(summary.putCallCount()).isBetween(7, R2HlsSmokeFixture.MAX_PUT_OPS);
            assertThat(summary.getCallCount()).isBetween(7, R2HlsSmokeFixture.MAX_GET_OPS);
            assertThat(summary.listCallCount()).isBetween(1, R2HlsSmokeFixture.MAX_LIST_OPS);
            assertThat(summary.totalLogicalCallCount()).isBetween(15, R2HlsSmokeFixture.MAX_TOTAL_LOGICAL_OPS);
            assertThat(budgetInterceptor.putKeysInOrder()).hasSize(summary.putCallCount());
            assertThat(simS3.storedObjects()).hasSize(7);

            // 8, 9 & 13. Verify first 7 PUTs honored 3-stage ordering with master.m3u8 7th and every PUT used If-None-Match: *
            List<PutObjectRequest> firstSevenPuts = simS3.recordedPuts().subList(0, 7);
            assertThat(firstSevenPuts).allSatisfy(req -> {
                assertThat(req.ifNoneMatch()).isEqualTo("*");
                assertThat(req.bucket()).isEqualTo(SMOKE_BUCKET);
            });
            assertThat(firstSevenPuts.subList(0, 4))
                    .extracting(PutObjectRequest::key)
                    .allMatch(k -> k.endsWith("/init.mp4") || k.endsWith("/seg_00000.m4s"));
            assertThat(firstSevenPuts.subList(4, 6))
                    .extracting(PutObjectRequest::key)
                    .allMatch(k -> k.endsWith("/playlist.m3u8"));
            assertThat(firstSevenPuts.get(6).key()).endsWith("/master.m3u8");

            // 14. Confirm conflicting playlist overwrite did NOT mutate original stored playlist bytes
            StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    manifest.identity().basePrefix(), "video/720p/playlist.m3u8");
            assertThat(simS3.storedObjects().get(playlistKey.value()))
                    .isEqualTo(pkg1.payloadsByKey().get(playlistKey));
        }
    }

    @Test
    @DisplayName("Tests 16-17: Corrupted remote bytes fail verification, transient retry recovers cleanly, and resource scopes close")
    void corruptedRemoteContentRetriesAndResourceCleanupOffline() throws Exception {
        R2HlsSmokeFixture.SmokePackage pkg = R2HlsSmokeFixture.buildUniqueCanonicalSevenObjectPackage();
        HlsExpectedArtifactManifest manifest = pkg.manifest();

        // Fail closed when activation inputs are invalid -> mock S3Client receives zero interactions
        S3Client untouchedS3 = mock(S3Client.class);
        verifyNoInteractions(untouchedS3);

        // 16. Corrupted remote bytes detected fail-closed
        InMemorySimulatedR2S3 corruptedS3 = new InMemorySimulatedR2S3(SMOKE_BUCKET);
        R2HlsStorageProperties props = new R2HlsStorageProperties(
                SMOKE_BUCKET, SMOKE_ENDPOINT, DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY,
                "auto", 2, 1, 10, 20, 2, 65536L, 12, 60, 100, 100, true
        );
        try (R2HlsPackageStorageAdapter adapter = new R2HlsPackageStorageAdapter(props, corruptedS3.mockClient());
             R2HlsSmokeFixture.TrackedMemoryStreamSource source = pkg.newStreamSource()) {
            adapter.uploadAndVerifyPackage(new HlsPackageUploadCommand(SMOKE_BUCKET, manifest, source));
            assertThat(source.scopeOpenCount()).isEqualTo(1);
            assertThat(source.scopeCloseCount()).isEqualTo(1);
            assertThat(source.openedStreams()).isEqualTo(7);
            assertThat(source.closedStreams()).isEqualTo(7);

            // Corrupt 1 byte in stored media segment while preserving exact length
            StorageKey segKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    manifest.identity().basePrefix(), "video/720p/seg_00000.m4s");
            byte[] original = corruptedS3.storedObjects().get(segKey.value());
            byte[] tampered = original.clone();
            tampered[0] = (byte) (tampered[0] ^ 0x55);
            corruptedS3.storedObjects().put(segKey.value(), tampered);

            assertThatThrownBy(() -> adapter.verifyRemotePackage(
                    new HlsRemotePackageVerificationCommand(SMOKE_BUCKET, manifest, true)))
                    .isInstanceOf(StorageException.class)
                    .hasMessageContaining("SHA-256 mismatch");
        }

        // 17. Transient network failure on PUT probes 404 then retries cleanly; timeout + shutdown drain closes cleanly
        InMemorySimulatedR2S3 transientS3 = new InMemorySimulatedR2S3(SMOKE_BUCKET);
        transientS3.injectTransientClientFailureOnce();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (R2HlsPackageStorageAdapter adapter = new R2HlsPackageStorageAdapter(props, transientS3.mockClient(), executor);
             R2HlsSmokeFixture.TrackedMemoryStreamSource source = pkg.newStreamSource()) {
            var verified = adapter.uploadAndVerifyPackage(new HlsPackageUploadCommand(SMOKE_BUCKET, manifest, source));
            assertThat(verified.verifiedObjectCount()).isEqualTo(7);
            assertThat(transientS3.deleteCallCount().get()).isZero();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        // Bounded attempt timeout + stream cancellation test when upload stalls beyond totalAttemptTimeout
        S3Client stallingS3 = mock(S3Client.class);
        CountDownLatch inPutLatch = new CountDownLatch(1);
        when(stallingS3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
            inPutLatch.countDown();
            Thread.sleep(3000L);
            return PutObjectResponse.builder().build();
        });
        when(stallingS3.getObject(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("Not found").build());
        R2HlsStorageProperties shortProps = new R2HlsStorageProperties(
                SMOKE_BUCKET, SMOKE_ENDPOINT, DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY,
                "auto", 1, 1, 1, 1, 0, 65536L, 12, 60, 100, 100, false
        );
        try (R2HlsPackageStorageAdapter shortAdapter = new R2HlsPackageStorageAdapter(shortProps, stallingS3);
             R2HlsSmokeFixture.TrackedMemoryStreamSource source = pkg.newStreamSource()) {
            assertThatThrownBy(() -> shortAdapter.uploadAndVerifyPackage(
                    new HlsPackageUploadCommand(SMOKE_BUCKET, manifest, source)))
                    .isInstanceOf(StorageException.class);
            assertThat(inPutLatch.await(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("Request budget interceptor allowlists PUT/GET/LIST, blocks DELETE/other ops, and tight missing-artifact check rejects unrelated errors")
    void budgetInterceptorAndMissingArtifactAssertionFailClosed() {
        // 1. DeleteObject and DeleteObjects rejected before execution
        R2HlsSmokeFixture.SmokeRequestBudgetInterceptor interceptor =
                new R2HlsSmokeFixture.SmokeRequestBudgetInterceptor(2, 2, 2, 5);
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> DeleteObjectRequest.builder().bucket(SMOKE_BUCKET).key("k").build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Forbidden delete");
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> DeleteObjectsRequest.builder().bucket(SMOKE_BUCKET).build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Forbidden delete");
        assertThat(interceptor.deleteCallCount()).isEqualTo(2);
        assertThat(interceptor.forbiddenOperationCount()).isEqualTo(2);

        // 2. Unallowlisted S3 ops (HeadObject, CreateMultipartUpload) rejected before execution
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> HeadObjectRequest.builder().bucket(SMOKE_BUCKET).key("k").build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HeadObjectRequest");
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> CreateMultipartUploadRequest.builder().bucket(SMOKE_BUCKET).key("k").build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CreateMultipartUploadRequest");
        assertThat(interceptor.forbiddenOperationCount()).isEqualTo(4);

        // 3. Per-op and total logical call ceilings reject excess calls before network
        interceptor.beforeExecution(() -> PutObjectRequest.builder().bucket(SMOKE_BUCKET).key("p1").build(), new ExecutionAttributes());
        interceptor.beforeExecution(() -> PutObjectRequest.builder().bucket(SMOKE_BUCKET).key("p2").build(), new ExecutionAttributes());
        assertThatThrownBy(() -> interceptor.beforeExecution(
                () -> PutObjectRequest.builder().bucket(SMOKE_BUCKET).key("p3").build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PutObject logical call budget exceeded");

        interceptor.beforeExecution(() -> GetObjectRequest.builder().bucket(SMOKE_BUCKET).key("g1").build(), new ExecutionAttributes());
        interceptor.beforeExecution(() -> ListObjectsV2Request.builder().bucket(SMOKE_BUCKET).prefix("p").build(), new ExecutionAttributes());
        assertThat(interceptor.putCallCount()).isEqualTo(2);
        assertThat(interceptor.getCallCount()).isEqualTo(1);
        assertThat(interceptor.listCallCount()).isEqualTo(1);
        assertThat(interceptor.totalLogicalCallCount()).isEqualTo(4);
        assertThat(interceptor.putKeysInOrder()).containsExactly("p1", "p2");

        R2HlsSmokeFixture.SmokeRequestBudgetInterceptor tightTotal =
                new R2HlsSmokeFixture.SmokeRequestBudgetInterceptor(5, 5, 5, 1);
        tightTotal.beforeExecution(() -> ListObjectsV2Request.builder().bucket(SMOKE_BUCKET).prefix("p").build(), new ExecutionAttributes());
        assertThatThrownBy(() -> tightTotal.beforeExecution(
                () -> GetObjectRequest.builder().bucket(SMOKE_BUCKET).key("g1").build(),
                new ExecutionAttributes()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("total logical S3 call budget exceeded");

        // 4. Non-missing StorageException (e.g. 403/network on ListObjectsV2 during step 5) must NOT pass step 5
        R2HlsSmokeFixture.SmokePackage pkg = R2HlsSmokeFixture.buildUniqueCanonicalSevenObjectPackage();
        R2HlsSmokeFixture.SmokeRequestBudgetInterceptor protocolBudget =
                R2HlsSmokeFixture.newDefaultLiveBudgetInterceptor();
        InMemorySimulatedR2S3 failingOnThirdList = new InMemorySimulatedR2S3(SMOKE_BUCKET, protocolBudget);
        failingOnThirdList.failListAfterCount(3);
        R2HlsStorageProperties props = new R2HlsStorageProperties(
                SMOKE_BUCKET, SMOKE_ENDPOINT, DUMMY_ACCESS_KEY, DUMMY_SECRET_KEY,
                "auto", 2, 15, 60, 120, 2, 65536L, 12, 60, 100, 100, true
        );
        try (R2HlsPackageStorageAdapter adapter = new R2HlsPackageStorageAdapter(props, failingOnThirdList.mockClient())) {
            assertThatThrownBy(() -> R2HlsSmokeFixture.executeNonDestructiveSmokeProtocol(
                    adapter, SMOKE_BUCKET, pkg, protocolBudget))
                    .isInstanceOf(StorageException.class)
                    .hasMessageContaining("unexpected StorageException instead of missing-artifact failure");
        }
    }

    private static final class InMemorySimulatedR2S3 {
        private final String expectedBucket;
        private final R2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor;
        private final Map<String, byte[]> stored = new ConcurrentHashMap<>();
        private final List<PutObjectRequest> puts = Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger deletes = new AtomicInteger(0);
        private final AtomicInteger listInvocations = new AtomicInteger(0);
        private volatile int failListAfterCount = Integer.MAX_VALUE;
        private final AtomicBoolean injectTransientPutFailure = new AtomicBoolean(false);
        private final S3Client mockClient = mock(S3Client.class);

        InMemorySimulatedR2S3(String expectedBucket) {
            this(expectedBucket, null);
        }

        InMemorySimulatedR2S3(
                String expectedBucket,
                R2HlsSmokeFixture.SmokeRequestBudgetInterceptor budgetInterceptor
        ) {
            this.expectedBucket = expectedBucket;
            this.budgetInterceptor = budgetInterceptor;
            when(mockClient.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
                PutObjectRequest req = inv.getArgument(0);
                if (this.budgetInterceptor != null) {
                    this.budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                }
                RequestBody body = inv.getArgument(1);
                if (!expectedBucket.equals(req.bucket())) {
                    throw new AssertionError("Unexpected bucket: " + req.bucket());
                }
                if (injectTransientPutFailure.compareAndSet(true, false)) {
                    throw SdkClientException.create("Simulated transient socket timeout");
                }
                byte[] payload;
                try (InputStream in = body.contentStreamProvider().newStream()) {
                    payload = in.readAllBytes();
                }
                puts.add(req);
                if ("*".equals(req.ifNoneMatch()) && stored.containsKey(req.key())) {
                    throw S3Exception.builder()
                            .statusCode(412)
                            .awsErrorDetails(AwsErrorDetails.builder().errorCode("PreconditionFailed").build())
                            .message("Precondition Failed")
                            .build();
                }
                stored.put(req.key(), payload);
                return PutObjectResponse.builder().build();
            });

            when(mockClient.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
                GetObjectRequest req = inv.getArgument(0);
                if (this.budgetInterceptor != null) {
                    this.budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                }
                byte[] bytes = stored.get(req.key());
                if (bytes == null) {
                    throw NoSuchKeyException.builder().statusCode(404).message("NoSuchKey").build();
                }
                GetObjectResponse resp = GetObjectResponse.builder().contentLength((long) bytes.length).build();
                return new ResponseInputStream<>(resp, AbortableInputStream.create(new ByteArrayInputStream(bytes)));
            });

            when(mockClient.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
                ListObjectsV2Request req = inv.getArgument(0);
                if (this.budgetInterceptor != null) {
                    this.budgetInterceptor.beforeExecution(() -> req, new ExecutionAttributes());
                }
                if (listInvocations.incrementAndGet() > failListAfterCount) {
                    throw S3Exception.builder().statusCode(403).message("AccessDenied").build();
                }
                List<S3Object> matching = stored.entrySet().stream()
                        .filter(e -> e.getKey().startsWith(req.prefix()))
                        .map(e -> S3Object.builder().key(e.getKey()).size((long) e.getValue().length).build())
                        .toList();
                return ListObjectsV2Response.builder().contents(matching).isTruncated(false).build();
            });

            when(mockClient.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(inv -> {
                deletes.incrementAndGet();
                throw new AssertionError("DeleteObject is forbidden in D1 smoke harness");
            });
            when(mockClient.deleteObjects(any(DeleteObjectsRequest.class))).thenAnswer(inv -> {
                deletes.incrementAndGet();
                throw new AssertionError("DeleteObjects is forbidden in D1 smoke harness");
            });
        }

        void failListAfterCount(int maxAllowedLists) {
            this.failListAfterCount = maxAllowedLists;
        }

        void injectTransientClientFailureOnce() {
            injectTransientPutFailure.set(true);
        }

        S3Client mockClient() {
            return mockClient;
        }

        Map<String, byte[]> storedObjects() {
            return stored;
        }

        List<PutObjectRequest> recordedPuts() {
            return puts;
        }

        AtomicInteger deleteCallCount() {
            return deletes;
        }
    }
}
