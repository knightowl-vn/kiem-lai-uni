package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageInventory;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Isolated dual-destination Hybrid Cloudflare R2 HLS smoke fixture, strict fail-closed
 * activation gate, bounded FFmpeg synthetic package generator, S3/HTTP call budgeter,
 * and sanitized residual tracker (MS-08 HLS-HYBRID-R2-SMOKE01).
 *
 * <p>Exercises real {@link R2HlsDualDestinationStorageAdapter}, {@link LocalFfmpegHlsPackagingEngine},
 * {@link LocalHlsPackageInventory}, and {@link HlsTypedPackageManifest} contracts without touching
 * legacy D1A ({@link R2HlsPackageSmokeLiveIT}) or executing any remote {@code DeleteObject}/purge calls.
 */
final class HybridR2HlsSmokeFixture {

    static final String LIVE_SMOKE_PROPERTY = "media.hls.hybrid.storage.r2.live-smoke";
    static final String LIVE_CONFIRM_PROPERTY = "media.hls.hybrid.storage.r2.live-smoke.confirm";
    static final String REQUIRED_CONFIRM_VALUE = "ISOLATED_HYBRID_TEST_BUCKETS";
    static final String LIVE_APPROVED_PUBLIC_BUCKET_PROPERTY =
            "media.hls.hybrid.storage.r2.live-smoke.approved-public-bucket";
    static final String LIVE_APPROVED_PRIVATE_BUCKET_PROPERTY =
            "media.hls.hybrid.storage.r2.live-smoke.approved-private-bucket";
    static final String LIVE_APPROVED_PUBLIC_CDN_BASE_URL_PROPERTY =
            "media.hls.hybrid.storage.r2.live-smoke.approved-public-cdn-base-url";

    static final String ENV_PUBLIC_BUCKET = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_BUCKET";
    static final String ENV_PUBLIC_ENDPOINT = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_ENDPOINT";
    static final String ENV_PUBLIC_ACCESS_KEY_ID = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_ACCESS_KEY_ID";
    static final String ENV_PUBLIC_SECRET_ACCESS_KEY = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_SECRET_ACCESS_KEY";
    static final String ENV_PUBLIC_REGION = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_REGION";

    static final String ENV_PRIVATE_BUCKET = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PRIVATE_BUCKET";
    static final String ENV_PRIVATE_ENDPOINT = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PRIVATE_ENDPOINT";
    static final String ENV_PRIVATE_ACCESS_KEY_ID = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PRIVATE_ACCESS_KEY_ID";
    static final String ENV_PRIVATE_SECRET_ACCESS_KEY = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PRIVATE_SECRET_ACCESS_KEY";
    static final String ENV_PRIVATE_REGION = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PRIVATE_REGION";

    static final String ENV_PUBLIC_CDN_BASE_URL = "MEDIA_STORAGE_R2_HLS_HYBRID_SMOKE_PUBLIC_CDN_BASE_URL";

    static final StorageProviderId PROVIDER_R2_HLS = StorageProviderId.of("r2-hls");
    static final String IMMUTABLE_PUBLIC_CACHE_CONTROL = "public, max-age=31536000, immutable";
    static final MimeType MIME_TEXT_VTT = MimeType.of("text/vtt");

    static final int SMOKE_MAX_CONCURRENT_UPLOADS = 2;
    static final int SMOKE_REQUEST_TIMEOUT_SECONDS = 15;
    static final int SMOKE_TOTAL_ATTEMPT_TIMEOUT_SECONDS = 60;
    static final int SMOKE_UPLOAD_STAGE_TIMEOUT_SECONDS = 180;
    static final int SMOKE_MAX_RETRIES = 2;
    static final long SMOKE_MAX_ARTIFACT_SIZE_BYTES = 4L * 1024L * 1024L; // 4 MiB per artifact ceiling (empirically bounded for 6s 720p fMP4)
    static final long SMOKE_MAX_TOTAL_PACKAGE_BYTES = 6L * 1024L * 1024L; // 6 MiB combined smoke ceiling
    static final int SMOKE_MAX_OBJECTS_PER_PACKAGE = 16;

    // Per-client S3 logical call ceilings derived directly from R2HlsDualDestinationStorageAdapter call paths
    // for bounded 6s VIDEO_ONLY (4..6 objects) + AUDIO_ONLY (3..4 objects) + cross-bucket copy + subtitle PUT,
    // including retry headroom while strictly forbidding DELETE and non-allowlisted operations.
    static final int MAX_PUBLIC_PUT_OPS = 24;
    static final int MAX_PUBLIC_GET_OPS = 32;
    static final int MAX_PUBLIC_LIST_OPS = 10;
    static final int MAX_PUBLIC_TOTAL_LOGICAL_OPS = 60;

    static final int MAX_PRIVATE_PUT_OPS = 24;
    static final int MAX_PRIVATE_GET_OPS = 48;
    static final int MAX_PRIVATE_LIST_OPS = 12;
    static final int MAX_PRIVATE_TOTAL_LOGICAL_OPS = 78;

    static final int MAX_HTTP_PROBES = 3;
    static final int MAX_HTTP_PROBE_BODY_BYTES = 64 * 1024;
    static final Duration HTTP_PROBE_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration HTTP_PROBE_REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private static final Pattern STRICT_R2_ENDPOINT_HOST_PATTERN =
            Pattern.compile("^[0-9a-f]{32}(?:\\.(?:eu|fedramp|us))?\\.r2\\.cloudflarestorage\\.com$");
    private static final Pattern SAFE_BUCKET_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$");
    private static final Pattern IPV4_LITERAL_PATTERN =
            Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");

    private static final byte[] SYNTHETIC_VTT_BYTES = (
            "WEBVTT\n\n"
                    + "00:00:00.000 --> 00:00:02.000\n"
                    + "KiemLai Hybrid R2 Isolated Smoke Subtitle V1\n"
    ).getBytes(StandardCharsets.UTF_8);

    private static final byte[] SYNTHETIC_CONFLICTING_VTT_BYTES = (
            "WEBVTT\n\n"
                    + "00:00:00.000 --> 00:00:02.000\n"
                    + "CONFLICTING OVERWRITE PAYLOAD MUST BE REFUSED\n"
    ).getBytes(StandardCharsets.UTF_8);

    private HybridR2HlsSmokeFixture() {
    }

    enum CdnProbeStatus {
        NOT_EXECUTED,
        VERIFIED_PUBLIC_CDN
    }

    enum PrivateOriginProbeStatus {
        NOT_EXECUTED,
        REJECTED_UNAUTHENTICATED
    }

    record HybridSmokeActivationInputs(
            boolean liveSelected,
            String confirmationToken,
            String approvedPublicBucket,
            String approvedPrivateBucket,
            String approvedPublicCdnBaseUrl,
            String envPublicBucket,
            String envPublicEndpoint,
            String envPublicAccessKeyId,
            String envPublicSecretAccessKey,
            String envPublicRegion,
            String envPrivateBucket,
            String envPrivateEndpoint,
            String envPrivateAccessKeyId,
            String envPrivateSecretAccessKey,
            String envPrivateRegion,
            String envPublicCdnBaseUrl,
            List<String> prohibitedExistingBuckets
    ) {
        @Override
        public String toString() {
            return "HybridSmokeActivationInputs{"
                    + "liveSelected=" + liveSelected
                    + ", confirmationToken=" + (isNonBlank(confirmationToken) ? "[PROVIDED]" : "[MISSING]")
                    + ", approvedPublicBucket='" + approvedPublicBucket + '\''
                    + ", approvedPrivateBucket='" + approvedPrivateBucket + '\''
                    + ", approvedPublicCdnBaseUrl=" + (isNonBlank(approvedPublicCdnBaseUrl) ? "[PROVIDED]" : "[NONE]")
                    + ", envPublicBucket='" + envPublicBucket + '\''
                    + ", envPublicEndpoint=" + (isNonBlank(envPublicEndpoint) ? "[REDACTED]" : "[MISSING]")
                    + ", envPublicAccessKeyId=" + (isNonBlank(envPublicAccessKeyId) ? "[REDACTED]" : "[MISSING]")
                    + ", envPublicSecretAccessKey=" + (isNonBlank(envPublicSecretAccessKey) ? "[REDACTED]" : "[MISSING]")
                    + ", envPublicRegion='" + envPublicRegion + '\''
                    + ", envPrivateBucket='" + envPrivateBucket + '\''
                    + ", envPrivateEndpoint=" + (isNonBlank(envPrivateEndpoint) ? "[REDACTED]" : "[MISSING]")
                    + ", envPrivateAccessKeyId=" + (isNonBlank(envPrivateAccessKeyId) ? "[REDACTED]" : "[MISSING]")
                    + ", envPrivateSecretAccessKey=" + (isNonBlank(envPrivateSecretAccessKey) ? "[REDACTED]" : "[MISSING]")
                    + ", envPrivateRegion='" + envPrivateRegion + '\''
                    + ", envPublicCdnBaseUrl=" + (isNonBlank(envPublicCdnBaseUrl) ? "[PROVIDED]" : "[NONE]")
                    + ", prohibitedExistingBucketCount=" + (prohibitedExistingBuckets == null ? 0 : prohibitedExistingBuckets.size())
                    + '}';
        }
    }

    record ValidatedHybridSmokeConfig(
            HybridR2HlsStorageProperties storageProperties,
            UUID runId,
            UUID videoAssetId,
            UUID videoPackageUuid,
            UUID audioAssetId,
            UUID privateAudioPackageUuid,
            UUID copiedPublicAudioPackageUuid
    ) {
        @Override
        public String toString() {
            return "ValidatedHybridSmokeConfig{"
                    + "publicBucket='" + storageProperties.publicHls().bucket() + '\''
                    + ", privateBucket='" + storageProperties.privateHls().bucket() + '\''
                    + ", publicRegion='" + storageProperties.publicHls().region() + '\''
                    + ", privateRegion='" + storageProperties.privateHls().region() + '\''
                    + ", publicCdnConfigured=" + storageProperties.publicCdnBaseUrl().isPresent()
                    + ", publicEndpoint=[REDACTED]"
                    + ", privateEndpoint=[REDACTED]"
                    + ", credentials=[REDACTED]"
                    + ", runId=" + runId
                    + '}';
        }
    }

    record TypedPackageBundle(
            HlsTypedPackageManifest manifest,
            Map<StorageKey, byte[]> payloadsByKey,
            boolean generatedByRealFfmpeg,
            double probedDurationSeconds
    ) {
        TypedPackageBundle {
            Objects.requireNonNull(manifest, "manifest cannot be null.");
            Objects.requireNonNull(payloadsByKey, "payloadsByKey cannot be null.");
            payloadsByKey = Collections.unmodifiableMap(new LinkedHashMap<>(payloadsByKey));
        }

        TrackedHybridMemoryStreamSource newStreamSource() {
            return new TrackedHybridMemoryStreamSource(payloadsByKey);
        }
    }

    record SyntheticHybridPackagePair(
            TypedPackageBundle videoOnlyPublic,
            TypedPackageBundle audioOnlyPrivate,
            long syntheticSourceMp4Bytes,
            long syntheticSourceAudioBytes
    ) {
    }

    record SanitizedResidualReport(
            UUID runId,
            String publicBucket,
            String privateBucket,
            List<String> publicPrefixes,
            List<String> privatePrefixes,
            List<String> publicObjectKeys,
            List<String> privateObjectKeys,
            String lastStageReached,
            int publicDeleteOps,
            int privateDeleteOps
    ) {
        String formatSingleLine() {
            return String.format(
                    Locale.ROOT,
                    "HYBRID-R2-RESIDUALS runId=%s lastStage=%s scope=ATTEMPTED_NOT_REMOTELY_CONFIRMED "
                            + "publicBucket=%s publicPrefixes=%s attemptedPublicKeyCount=%d attemptedPublicKeys=%s "
                            + "privateBucket=%s privatePrefixes=%s attemptedPrivateKeyCount=%d attemptedPrivateKeys=%s "
                            + "deletes=%d",
                    runId,
                    lastStageReached,
                    publicBucket,
                    publicPrefixes,
                    publicObjectKeys.size(),
                    publicObjectKeys,
                    privateBucket,
                    privatePrefixes,
                    privateObjectKeys.size(),
                    privateObjectKeys,
                    publicDeleteOps + privateDeleteOps
            );
        }
    }

    static final class HybridSmokeExecutionException extends RuntimeException {
        private final SanitizedResidualReport residualReport;

        HybridSmokeExecutionException(String message, Throwable cause, SanitizedResidualReport residualReport) {
            super(message + " | " + residualReport.formatSingleLine(), cause);
            this.residualReport = Objects.requireNonNull(residualReport, "residualReport cannot be null.");
        }

        SanitizedResidualReport residualReport() {
            return residualReport;
        }
    }

    record HttpProbeResponse(int statusCode, String contentType, byte[] body) {
    }

    @FunctionalInterface
    interface HttpProbeClient {
        HttpProbeResponse getNoRedirects(URI targetUri, String allowedHost);
    }

    @FunctionalInterface
    interface HostAddressResolver {
        InetAddress[] resolveAll(String host) throws IOException;
    }

    record HybridSmokeExecutionSummary(
            UUID runId,
            String publicBucket,
            String privateBucket,
            StorageKey publicVideoPrefix,
            int publicVideoObjectCount,
            long publicVideoTotalBytes,
            StorageKey privateAudioPrefix,
            int privateAudioObjectCount,
            long privateAudioTotalBytes,
            StorageKey copiedPublicAudioPrefix,
            int copiedPublicAudioObjectCount,
            long copiedPublicAudioTotalBytes,
            StorageKey publicSubtitleKey,
            long publicSubtitleBytes,
            boolean generatedByRealFfmpeg,
            boolean crossBucketIsolationVerified,
            boolean idempotentRetryVerified,
            boolean conflictRefusalVerified,
            boolean crossBucketCopySourcePreserved,
            boolean subtitleMetadataAndIdempotencyVerified,
            CdnProbeStatus cdnProbeStatus,
            PrivateOriginProbeStatus privateOriginProbeStatus,
            int privateOriginHttpStatus,
            int publicPutOps,
            int publicGetOps,
            int publicListOps,
            int publicTotalOps,
            int privatePutOps,
            int privateGetOps,
            int privateListOps,
            int privateTotalOps,
            int httpProbeCount,
            int totalDeleteOps,
            int totalForbiddenOps,
            long elapsedMillis,
            SanitizedResidualReport residualReport
    ) {
        int totalPutOps() {
            return publicPutOps + privatePutOps;
        }

        int totalGetOps() {
            return publicGetOps + privateGetOps;
        }

        int totalListOps() {
            return publicListOps + privateListOps;
        }

        int totalLogicalS3Ops() {
            return publicTotalOps + privateTotalOps;
        }

        String formatSummaryLine() {
            return String.format(
                    Locale.ROOT,
                    "HYBRID-R2-HLS-SMOKE runId=%s ffmpeg=%s videoPrefix=%s videoObjs=%d videoBytes=%d "
                            + "privAudioPrefix=%s privAudioObjs=%d privAudioBytes=%d "
                            + "copiedAudioPrefix=%s subtitleKey=%s "
                            + "pubOps(put=%d,get=%d,list=%d,total=%d) privOps(put=%d,get=%d,list=%d,total=%d) "
                            + "httpProbes=%d cdnProbe=%s privOriginProbe=%s(http=%d) deleteOps=%d forbiddenOps=%d elapsedMs=%d",
                    runId,
                    generatedByRealFfmpeg,
                    publicVideoPrefix.value(),
                    publicVideoObjectCount,
                    publicVideoTotalBytes,
                    privateAudioPrefix.value(),
                    privateAudioObjectCount,
                    privateAudioTotalBytes,
                    copiedPublicAudioPrefix.value(),
                    publicSubtitleKey.value(),
                    publicPutOps,
                    publicGetOps,
                    publicListOps,
                    publicTotalOps,
                    privatePutOps,
                    privateGetOps,
                    privateListOps,
                    privateTotalOps,
                    httpProbeCount,
                    cdnProbeStatus,
                    privateOriginProbeStatus,
                    privateOriginHttpStatus,
                    totalDeleteOps,
                    totalForbiddenOps,
                    elapsedMillis
            );
        }
    }

    static HybridSmokeActivationInputs readEnvironmentInputs() {
        List<String> prohibited = new ArrayList<>();
        for (String existingEnvVar : List.of(
                "MEDIA_STORAGE_R2_BUCKET",
                "MEDIA_STORAGE_R2_MOVIE_BUCKET",
                "MEDIA_STORAGE_R2_HLS_BUCKET",
                "MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET",
                "MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET",
                "MEDIA_STORAGE_B2_BUCKET"
        )) {
            String value = System.getenv(existingEnvVar);
            if (isNonBlank(value)) {
                prohibited.add(value.trim());
            }
        }
        return new HybridSmokeActivationInputs(
                "true".equalsIgnoreCase(System.getProperty(LIVE_SMOKE_PROPERTY)),
                System.getProperty(LIVE_CONFIRM_PROPERTY),
                System.getProperty(LIVE_APPROVED_PUBLIC_BUCKET_PROPERTY),
                System.getProperty(LIVE_APPROVED_PRIVATE_BUCKET_PROPERTY),
                System.getProperty(LIVE_APPROVED_PUBLIC_CDN_BASE_URL_PROPERTY),
                System.getenv(ENV_PUBLIC_BUCKET),
                System.getenv(ENV_PUBLIC_ENDPOINT),
                System.getenv(ENV_PUBLIC_ACCESS_KEY_ID),
                System.getenv(ENV_PUBLIC_SECRET_ACCESS_KEY),
                System.getenv(ENV_PUBLIC_REGION),
                System.getenv(ENV_PRIVATE_BUCKET),
                System.getenv(ENV_PRIVATE_ENDPOINT),
                System.getenv(ENV_PRIVATE_ACCESS_KEY_ID),
                System.getenv(ENV_PRIVATE_SECRET_ACCESS_KEY),
                System.getenv(ENV_PRIVATE_REGION),
                System.getenv(ENV_PUBLIC_CDN_BASE_URL),
                prohibited
        );
    }

    /**
     * Enforces every fail-closed activation and isolation check BEFORE creating any S3Client,
     * HTTP client, FFmpeg subprocess, or local scratch directory. Never leaks credentials or
     * full R2 account endpoints in exception messages.
     */
    static ValidatedHybridSmokeConfig validateAndBuildLiveConfig(HybridSmokeActivationInputs inputs) {
        Objects.requireNonNull(inputs, "HybridSmokeActivationInputs cannot be null.");
        if (!inputs.liveSelected()) {
            throw new IllegalStateException(
                    "Hybrid R2 HLS live smoke is disabled by default; set -D" + LIVE_SMOKE_PROPERTY + "=true explicitly."
            );
        }
        if (!REQUIRED_CONFIRM_VALUE.equals(inputs.confirmationToken())) {
            throw new IllegalStateException(
                    "Missing exact Hybrid live smoke confirmation -D"
                            + LIVE_CONFIRM_PROPERTY + "=" + REQUIRED_CONFIRM_VALUE
            );
        }

        String publicBucket = validateApprovedIsolatedBucket(
                inputs.approvedPublicBucket(),
                inputs.envPublicBucket(),
                LIVE_APPROVED_PUBLIC_BUCKET_PROPERTY,
                ENV_PUBLIC_BUCKET,
                inputs.prohibitedExistingBuckets()
        );
        String privateBucket = validateApprovedIsolatedBucket(
                inputs.approvedPrivateBucket(),
                inputs.envPrivateBucket(),
                LIVE_APPROVED_PRIVATE_BUCKET_PROPERTY,
                ENV_PRIVATE_BUCKET,
                inputs.prohibitedExistingBuckets()
        );
        if (publicBucket.equalsIgnoreCase(privateBucket)) {
            throw new IllegalStateException(
                    "Hybrid smoke PUBLIC_HLS and PRIVATE_HLS must use distinct isolated R2 buckets."
            );
        }

        String publicEndpoint = validateIsolatedR2Endpoint(inputs.envPublicEndpoint(), ENV_PUBLIC_ENDPOINT);
        String privateEndpoint = validateIsolatedR2Endpoint(inputs.envPrivateEndpoint(), ENV_PRIVATE_ENDPOINT);

        String publicAk = requireEnvCredential(inputs.envPublicAccessKeyId(), ENV_PUBLIC_ACCESS_KEY_ID);
        String publicSk = requireEnvCredential(inputs.envPublicSecretAccessKey(), ENV_PUBLIC_SECRET_ACCESS_KEY);
        String privateAk = requireEnvCredential(inputs.envPrivateAccessKeyId(), ENV_PRIVATE_ACCESS_KEY_ID);
        String privateSk = requireEnvCredential(inputs.envPrivateSecretAccessKey(), ENV_PRIVATE_SECRET_ACCESS_KEY);

        String publicRegion = isNonBlank(inputs.envPublicRegion()) ? inputs.envPublicRegion().trim() : "auto";
        String privateRegion = isNonBlank(inputs.envPrivateRegion()) ? inputs.envPrivateRegion().trim() : "auto";

        String validatedPublicCdn = validateOptionalApprovedPublicCdnBaseUrl(
                inputs.approvedPublicCdnBaseUrl(),
                inputs.envPublicCdnBaseUrl()
        );

        final HybridR2HlsStorageProperties hybridProps;
        try {
            R2HlsBucketConfig pubProps = buildBoundedSmokeDestinationProperties(
                    publicBucket, publicEndpoint, publicAk, publicSk, publicRegion
            );
            R2HlsBucketConfig privProps = buildBoundedSmokeDestinationProperties(
                    privateBucket, privateEndpoint, privateAk, privateSk, privateRegion
            );
            hybridProps = new HybridR2HlsStorageProperties(true, pubProps, privProps, validatedPublicCdn);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Hybrid R2 HLS smoke configuration (details sanitized).");
        }

        return new ValidatedHybridSmokeConfig(
                hybridProps,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID()
        );
    }

    static R2HlsBucketConfig buildBoundedSmokeDestinationProperties(
            String bucket,
            String endpoint,
            String accessKeyId,
            String secretAccessKey,
            String region
    ) {
        return new R2HlsBucketConfig(
                bucket,
                endpoint,
                accessKeyId,
                secretAccessKey,
                region,
                SMOKE_MAX_CONCURRENT_UPLOADS,
                SMOKE_REQUEST_TIMEOUT_SECONDS,
                SMOKE_TOTAL_ATTEMPT_TIMEOUT_SECONDS,
                SMOKE_UPLOAD_STAGE_TIMEOUT_SECONDS,
                SMOKE_MAX_RETRIES,
                SMOKE_MAX_ARTIFACT_SIZE_BYTES,
                SMOKE_MAX_OBJECTS_PER_PACKAGE + 8,
                false
        );
    }

    private static String validateApprovedIsolatedBucket(
            String approvedProperty,
            String envBucket,
            String approvedPropertyName,
            String envVarName,
            List<String> prohibitedExistingBuckets
    ) {
        if (!isNonBlank(approvedProperty)) {
            throw new IllegalStateException(
                    "Missing owner-approved isolated bucket property -D" + approvedPropertyName
            );
        }
        if (!isNonBlank(envBucket)) {
            throw new IllegalStateException("Missing required environment variable " + envVarName);
        }
        String approved;
        String bucket;
        try {
            approved = HlsPackageKeyValidator.validateBucketName(approvedProperty);
            bucket = HlsPackageKeyValidator.validateBucketName(envBucket);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid R2 bucket syntax for isolated Hybrid smoke target.");
        }
        if (!bucket.equals(approved)) {
            throw new IllegalStateException(
                    "Configured bucket for " + envVarName + " does not match -D" + approvedPropertyName + "."
            );
        }
        if (!SAFE_BUCKET_PATTERN.matcher(bucket).matches()) {
            throw new IllegalStateException("Invalid R2 bucket syntax for isolated Hybrid smoke target.");
        }
        String lower = bucket.toLowerCase(Locale.ROOT);
        if (lower.contains("prod") || lower.contains("production") || lower.contains("default")) {
            throw new IllegalStateException(
                    "Prohibited production-like bucket target rejected fail-closed for Hybrid smoke testing."
            );
        }
        if (prohibitedExistingBuckets != null) {
            for (String prohibited : prohibitedExistingBuckets) {
                if (prohibited != null && bucket.equalsIgnoreCase(prohibited.trim())) {
                    throw new IllegalStateException(
                            "Hybrid smoke target must use a dedicated bucket separate from shared R2/B2/HLS env vars."
                    );
                }
            }
        }
        return bucket;
    }

    private static String validateIsolatedR2Endpoint(String rawEndpoint, String envVarName) {
        if (!isNonBlank(rawEndpoint)) {
            throw new IllegalStateException("Missing required environment variable " + envVarName);
        }
        String endpoint = rawEndpoint.trim();
        if (endpoint.indexOf('%') >= 0 || endpoint.indexOf('\\') >= 0) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must not contain percent-encoding or backslashes.");
        }
        for (int i = 0; i < endpoint.length(); i++) {
            char ch = endpoint.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F) {
                throw new IllegalStateException("Hybrid R2 smoke endpoint contains unsupported whitespace or control characters.");
            }
        }
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Hybrid R2 smoke endpoint URI syntax.");
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must use HTTPS.");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must not contain credentials.");
        }
        if (uri.getPort() != -1) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must not specify an explicit port.");
        }
        String rawPath = uri.getRawPath();
        if ((rawPath != null && !rawPath.isEmpty())
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must be a clean origin without path, query, or fragment.");
        }
        String host = uri.getHost();
        if (!isNonBlank(host)) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint must specify a host.");
        }
        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null || !rawAuthority.equalsIgnoreCase(host)) {
            throw new IllegalStateException("Hybrid R2 smoke endpoint authority must contain only a valid hostname.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev")) {
            throw new IllegalStateException("Public r2.dev domain is forbidden for Hybrid R2 smoke endpoint.");
        }
        if (!STRICT_R2_ENDPOINT_HOST_PATTERN.matcher(lowerHost).matches()) {
            throw new IllegalStateException(
                    "Hybrid R2 smoke endpoint must match official Cloudflare R2 account endpoint "
                            + "(<32-hex-account-id>[.<jurisdiction>].r2.cloudflarestorage.com)."
            );
        }
        return endpoint;
    }

    private static String validateOptionalApprovedPublicCdnBaseUrl(String approvedRaw, String envRaw) {
        boolean hasApproved = isNonBlank(approvedRaw);
        boolean hasEnv = isNonBlank(envRaw);
        if (!hasApproved && !hasEnv) {
            return null;
        }
        if (!hasApproved || !hasEnv) {
            throw new IllegalStateException(
                    "Optional public CDN probe requires BOTH -D" + LIVE_APPROVED_PUBLIC_CDN_BASE_URL_PROPERTY
                            + " and " + ENV_PUBLIC_CDN_BASE_URL + " to be configured and matching."
            );
        }
        String approved = normalizeAndValidatePublicCdnOrigin(approvedRaw.trim());
        String configured = normalizeAndValidatePublicCdnOrigin(envRaw.trim());
        if (!approved.equalsIgnoreCase(configured)) {
            throw new IllegalStateException(
                    "Configured " + ENV_PUBLIC_CDN_BASE_URL + " does not match -D"
                            + LIVE_APPROVED_PUBLIC_CDN_BASE_URL_PROPERTY + "."
            );
        }
        return configured;
    }

    static String normalizeAndValidatePublicCdnOrigin(String raw) {
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.indexOf('%') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IllegalStateException("Approved public CDN base URL contains unsupported characters.");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid approved public CDN base URL syntax.");
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Approved public CDN base URL must use HTTPS.");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalStateException("Approved public CDN base URL must not contain credentials.");
        }
        if (uri.getPort() != -1) {
            throw new IllegalStateException("Approved public CDN base URL must not specify a custom port.");
        }
        String rawPath = uri.getRawPath();
        if ((rawPath != null && !rawPath.isEmpty())
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalStateException("Approved public CDN base URL must be an origin without path, query, or fragment.");
        }
        String host = uri.getHost();
        if (!isNonBlank(host)) {
            throw new IllegalStateException("Approved public CDN base URL must include a valid host.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev")) {
            throw new IllegalStateException("Public r2.dev subdomain is forbidden for Hybrid CDN delivery.");
        }
        if (lowerHost.endsWith(".r2.cloudflarestorage.com") || "r2.cloudflarestorage.com".equals(lowerHost)) {
            throw new IllegalStateException("Raw R2 S3 API endpoint cannot be used as a public CDN domain.");
        }
        if ("localhost".equals(lowerHost)
                || lowerHost.endsWith(".localhost")
                || lowerHost.endsWith(".local")
                || IPV4_LITERAL_PATTERN.matcher(lowerHost).matches()
                || lowerHost.contains(":")) {
            throw new IllegalStateException("Localhost and IP literals are forbidden as approved public CDN origins.");
        }
        if (!lowerHost.contains(".")) {
            throw new IllegalStateException("Approved public CDN host must be a fully qualified domain name.");
        }
        return trimmed;
    }

    private static String requireEnvCredential(String value, String envVarName) {
        if (!isNonBlank(value)) {
            throw new IllegalStateException("Missing required environment variable " + envVarName);
        }
        return value.trim();
    }

    static SmokeRequestBudgetInterceptor newDefaultPublicBudgetInterceptor() {
        return new SmokeRequestBudgetInterceptor(
                MAX_PUBLIC_PUT_OPS,
                MAX_PUBLIC_GET_OPS,
                MAX_PUBLIC_LIST_OPS,
                MAX_PUBLIC_TOTAL_LOGICAL_OPS
        );
    }

    static SmokeRequestBudgetInterceptor newDefaultPrivateBudgetInterceptor() {
        return new SmokeRequestBudgetInterceptor(
                MAX_PRIVATE_PUT_OPS,
                MAX_PRIVATE_GET_OPS,
                MAX_PRIVATE_LIST_OPS,
                MAX_PRIVATE_TOTAL_LOGICAL_OPS
        );
    }

    static HttpProbeClient newStrictLiveHttpProbeClient() {
        HttpClient httpClient = newBoundedDaemonHttpClient(HTTP_PROBE_CONNECT_TIMEOUT);
        return (targetUri, allowedHost) -> executeBoundedHttpGet(
                httpClient,
                targetUri,
                allowedHost,
                HTTP_PROBE_REQUEST_TIMEOUT,
                MAX_HTTP_PROBE_BODY_BYTES,
                InetAddress::getAllByName
        );
    }

    static HttpClient newBoundedDaemonHttpClient(Duration connectTimeout) {
        Objects.requireNonNull(connectTimeout, "connectTimeout cannot be null.");
        ExecutorService daemonHttpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "hybrid-r2-smoke-http-probe");
            t.setDaemon(true);
            return t;
        });
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .executor(daemonHttpExecutor)
                .build();
    }

    static HttpProbeResponse executeBoundedHttpGet(HttpClient httpClient, URI targetUri, String allowedHost) {
        return executeBoundedHttpGet(
                httpClient,
                targetUri,
                allowedHost,
                HTTP_PROBE_REQUEST_TIMEOUT,
                MAX_HTTP_PROBE_BODY_BYTES,
                InetAddress::getAllByName
        );
    }

    /**
     * Executes a strictly bounded HTTPS GET probe enforcing a single end-to-end wall-clock
     * deadline spanning DNS resolution, TCP/TLS connection, response headers, and bounded
     * response body consumption.
     *
     * <p><strong>DNS Cancellation Limitation:</strong> OS-level {@link InetAddress#getAllByName(String)}
     * cannot be forcibly unblocked on all platforms once entered; executing it on a dedicated
     * daemon thread guarantees this method returns within {@code totalDeadline} and that any
     * residual resolver call cannot prevent JVM/Maven shutdown.
     */
    static HttpProbeResponse executeBoundedHttpGet(
            HttpClient httpClient,
            URI targetUri,
            String allowedHost,
            Duration totalDeadline,
            int maxBodyBytes,
            HostAddressResolver addressResolver
    ) {
        Objects.requireNonNull(httpClient, "httpClient cannot be null.");
        Objects.requireNonNull(targetUri, "targetUri cannot be null.");
        Objects.requireNonNull(allowedHost, "allowedHost cannot be null.");
        Objects.requireNonNull(totalDeadline, "totalDeadline cannot be null.");
        Objects.requireNonNull(addressResolver, "addressResolver cannot be null.");
        if (totalDeadline.isZero() || totalDeadline.isNegative()) {
            throw new IllegalArgumentException("totalDeadline must be strictly positive.");
        }
        if (maxBodyBytes < 1) {
            throw new IllegalArgumentException("maxBodyBytes must be >= 1.");
        }
        if (!"https".equalsIgnoreCase(targetUri.getScheme())) {
            throw new IllegalStateException("Bounded HTTP probe only permits HTTPS requests.");
        }
        if (targetUri.getHost() == null || !targetUri.getHost().equalsIgnoreCase(allowedHost)) {
            throw new IllegalStateException("Bounded HTTP probe rejected non-allowlisted target host.");
        }
        if (targetUri.getRawUserInfo() != null || targetUri.getRawQuery() != null || targetUri.getRawFragment() != null) {
            throw new IllegalStateException("Bounded HTTP probe rejected URI with userinfo, query, or fragment.");
        }

        long deadlineNanos = System.nanoTime() + totalDeadline.toNanos();

        // Reject private/loopback resolution for public CDN hostnames (non-r2-endpoint probes) within totalDeadline
        if (!allowedHost.toLowerCase(Locale.ROOT).endsWith(".r2.cloudflarestorage.com")) {
            resolveAndValidatePublicHostWithinDeadline(allowedHost, addressResolver, deadlineNanos, totalDeadline);
        }

        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new StorageException(
                    "Bounded HTTP probe exceeded end-to-end deadline (" + totalDeadline.toMillis() + " ms) before request send."
            );
        }

        HttpRequest request = HttpRequest.newBuilder(targetUri)
                .GET()
                .timeout(Duration.ofNanos(Math.max(1_000_000L, remainingNanos)))
                .header("Accept", "*/*")
                .build();

        return sendAndAwaitBoundedResponse(httpClient, request, maxBodyBytes, deadlineNanos, totalDeadline);
    }

    private static void resolveAndValidatePublicHostWithinDeadline(
            String allowedHost,
            HostAddressResolver addressResolver,
            long deadlineNanos,
            Duration totalDeadline
    ) {
        ExecutorService dnsExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hybrid-r2-smoke-dns-probe");
            t.setDaemon(true);
            return t;
        });
        Future<InetAddress[]> future = dnsExecutor.submit(() -> addressResolver.resolveAll(allowedHost));
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                future.cancel(true);
                throw new StorageException(
                        "Bounded HTTP probe timed out before DNS resolution (" + totalDeadline.toMillis() + " ms)."
                );
            }
            InetAddress[] addresses = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            if (addresses == null || addresses.length == 0) {
                throw new StorageException("DNS resolution returned no addresses for approved public CDN host.");
            }
            for (InetAddress addr : addresses) {
                if (addr.isAnyLocalAddress()
                        || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()) {
                    throw new IllegalStateException("Bounded HTTP probe rejected private/loopback DNS resolution.");
                }
            }
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new StorageException(
                    "Bounded HTTP probe timed out during DNS resolution (" + totalDeadline.toMillis() + " ms).",
                    ex
            );
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bounded HTTP probe interrupted during DNS resolution.", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IllegalStateException ise) {
                throw ise;
            }
            if (cause instanceof StorageException se) {
                throw se;
            }
            throw new StorageException("Failed DNS resolution for approved public CDN host.", cause);
        } finally {
            dnsExecutor.shutdownNow();
        }
    }

    /**
     * Executes an already-validated {@link HttpRequest} asynchronously using a byte-bounded,
     * cancellable {@link HttpResponse.BodySubscriber} so a stalled response body after headers
     * still terminates strictly within {@code deadlineNanos} and releases underlying stream resources.
     */
    static HttpProbeResponse sendAndAwaitBoundedResponse(
            HttpClient httpClient,
            HttpRequest request,
            int maxBodyBytes,
            long deadlineNanos,
            Duration totalDeadline
    ) {
        AtomicReference<BoundedByteArrayBodySubscriber> activeSubscriberRef = new AtomicReference<>();
        HttpResponse.BodyHandler<byte[]> bodyHandler = responseInfo -> {
            int status = responseInfo.statusCode();
            if (status >= 300 && status < 400) {
                BoundedByteArrayBodySubscriber redirectRejecting =
                        BoundedByteArrayBodySubscriber.rejectImmediately(
                                new StorageException("Bounded HTTP probe rejected unexpected HTTP redirect (" + status + ").")
                        );
                activeSubscriberRef.set(redirectRejecting);
                return redirectRejecting;
            }
            BoundedByteArrayBodySubscriber bounded =
                    new BoundedByteArrayBodySubscriber(maxBodyBytes, deadlineNanos, totalDeadline);
            activeSubscriberRef.set(bounded);
            return bounded;
        };

        CompletableFuture<HttpResponse<byte[]>> responseFuture = httpClient.sendAsync(request, bodyHandler);
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                cancelActiveProbe(responseFuture, activeSubscriberRef.get());
                throw new StorageException(
                        "Bounded HTTP probe exceeded end-to-end deadline (" + totalDeadline.toMillis() + " ms)."
                );
            }
            HttpResponse<byte[]> response = responseFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                throw new StorageException("Bounded HTTP probe rejected unexpected HTTP redirect (" + status + ").");
            }
            byte[] bodyBytes = response.body() != null ? response.body() : new byte[0];
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            return new HttpProbeResponse(status, contentType, bodyBytes);
        } catch (TimeoutException ex) {
            cancelActiveProbe(responseFuture, activeSubscriberRef.get());
            throw new StorageException(
                    "Bounded HTTP probe exceeded end-to-end deadline (" + totalDeadline.toMillis() + " ms) awaiting response body.",
                    ex
            );
        } catch (InterruptedException ex) {
            cancelActiveProbe(responseFuture, activeSubscriberRef.get());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bounded HTTP probe interrupted.", ex);
        } catch (ExecutionException ex) {
            cancelActiveProbe(responseFuture, activeSubscriberRef.get());
            Throwable cause = ex.getCause();
            if (cause instanceof StorageException se) {
                throw se;
            }
            if (cause instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new StorageException(
                    "Bounded HTTP probe transport error: " + (cause != null ? cause.getMessage() : ex.getMessage()),
                    cause != null ? cause : ex
            );
        } finally {
            if (!responseFuture.isDone()) {
                cancelActiveProbe(responseFuture, activeSubscriberRef.get());
            }
        }
    }

    private static void cancelActiveProbe(
            CompletableFuture<HttpResponse<byte[]>> responseFuture,
            BoundedByteArrayBodySubscriber subscriber
    ) {
        if (subscriber != null) {
            subscriber.cancelNow();
        }
        if (responseFuture != null) {
            responseFuture.cancel(true);
        }
    }

    /**
     * Backpressure-driven, byte-bounded, cancellable {@link HttpResponse.BodySubscriber}
     * requesting one buffer batch at a time and cancelling the underlying HTTP stream immediately
     * when the byte limit, end-to-end deadline, redirect rejection, or caller cancellation fires.
     */
    static final class BoundedByteArrayBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBodyBytes;
        private final long deadlineNanos;
        private final Duration totalDeadline;
        private final Throwable immediateFailure;
        private final CompletableFuture<byte[]> resultFuture = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicReference<Flow.Subscription> subscriptionRef = new AtomicReference<>();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private int totalBytesRead = 0;

        BoundedByteArrayBodySubscriber(int maxBodyBytes, long deadlineNanos, Duration totalDeadline) {
            this.maxBodyBytes = maxBodyBytes;
            this.deadlineNanos = deadlineNanos;
            this.totalDeadline = totalDeadline;
            this.immediateFailure = null;
        }

        private BoundedByteArrayBodySubscriber(Throwable immediateFailure) {
            this.maxBodyBytes = 0;
            this.deadlineNanos = 0L;
            this.totalDeadline = Duration.ZERO;
            this.immediateFailure = Objects.requireNonNull(immediateFailure, "immediateFailure cannot be null.");
        }

        static BoundedByteArrayBodySubscriber rejectImmediately(Throwable failure) {
            return new BoundedByteArrayBodySubscriber(failure);
        }

        void cancelNow() {
            cancelled.set(true);
            Flow.Subscription sub = subscriptionRef.getAndSet(null);
            if (sub != null) {
                sub.cancel();
            }
            resultFuture.cancel(true);
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return resultFuture;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (subscription == null) {
                resultFuture.completeExceptionally(new NullPointerException("subscription cannot be null."));
                return;
            }
            if (immediateFailure != null) {
                cancelled.set(true);
                subscription.cancel();
                resultFuture.completeExceptionally(immediateFailure);
                return;
            }
            if (cancelled.get() || !subscriptionRef.compareAndSet(null, subscription)) {
                subscription.cancel();
                return;
            }
            if (System.nanoTime() >= deadlineNanos) {
                failAndCancel(new StorageException(
                        "Bounded HTTP probe exceeded end-to-end deadline (" + totalDeadline.toMillis() + " ms) on body subscribe."
                ));
                return;
            }
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (cancelled.get() || resultFuture.isDone()) {
                cancelNow();
                return;
            }
            if (System.nanoTime() >= deadlineNanos) {
                failAndCancel(new StorageException(
                        "Bounded HTTP probe exceeded end-to-end deadline (" + totalDeadline.toMillis() + " ms) during body read."
                ));
                return;
            }
            if (items != null) {
                for (ByteBuffer bb : items) {
                    if (bb == null) {
                        continue;
                    }
                    int len = bb.remaining();
                    if (len <= 0) {
                        continue;
                    }
                    if (totalBytesRead + len > maxBodyBytes) {
                        failAndCancel(new StorageException(
                                "Bounded HTTP probe response exceeded max bytes (" + maxBodyBytes + ")."
                        ));
                        return;
                    }
                    byte[] chunk = new byte[len];
                    bb.get(chunk);
                    buffer.write(chunk, 0, len);
                    totalBytesRead += len;
                }
            }
            Flow.Subscription sub = subscriptionRef.get();
            if (sub != null && !cancelled.get()) {
                sub.request(1);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            subscriptionRef.set(null);
            resultFuture.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            subscriptionRef.set(null);
            if (!cancelled.get()) {
                resultFuture.complete(buffer.toByteArray());
            }
        }

        private void failAndCancel(Throwable failure) {
            cancelled.set(true);
            Flow.Subscription sub = subscriptionRef.getAndSet(null);
            if (sub != null) {
                sub.cancel();
            }
            resultFuture.completeExceptionally(failure);
        }
    }

    /**
     * Generates real locally packaged 6-second 720p H.264 {@code VIDEO_ONLY} and 48kHz AAC-LC
     * {@code AUDIO_ONLY} fMP4 HLS bundles using existing production {@link LocalFfmpegHlsPackagingEngine}
     * and {@link LocalHlsPackageInventory}. Owns and deletes only its freshly created run-scoped
     * temporary directory outside the repository worktree.
     */
    static SyntheticHybridPackagePair generateRealFfmpegSyntheticBundles(
            UUID videoAssetId,
            UUID videoPackageUuid,
            UUID audioAssetId,
            UUID privateAudioPackageUuid
    ) throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
        Path runTempRoot = Files.createTempDirectory("kiemlai-hybrid-r2-smoke-").toAbsolutePath().normalize();
        assertOutsideRepositoryWorktree(runTempRoot);
        try {
            Path mediaDir = Files.createDirectories(runTempRoot.resolve("media"));
            Path scratchDir = Files.createDirectories(runTempRoot.resolve("scratch"));

            BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
            Duration genTimeout = Duration.ofSeconds(30);

            Path syntheticMp4 = mediaDir.resolve("smoke-6s-720p.mp4");
            Path syntheticDubWav = mediaDir.resolve("smoke-6s-dub.wav");

            runFfmpegChecked(runner, mediaDir, genTimeout, List.of(
                    "ffmpeg", "-y", "-hide_banner", "-v", "error",
                    "-f", "lavfi", "-i", "smptebars=size=1280x720:rate=24:duration=6",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-ac", "2", "-ar", "48000", "-shortest",
                    syntheticMp4.toString()
            ));
            runFfmpegChecked(runner, mediaDir, genTimeout, List.of(
                    "ffmpeg", "-y", "-hide_banner", "-v", "error",
                    "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100:duration=6",
                    "-ac", "2",
                    syntheticDubWav.toString()
            ));

            long mp4Bytes = Files.size(syntheticMp4);
            long wavBytes = Files.size(syntheticDubWav);

            HlsPackagingProperties packagingProps = new HlsPackagingProperties(
                    true,
                    "ffmpeg",
                    "ffprobe",
                    1,
                    2,
                    Duration.ofSeconds(60),
                    Duration.ofSeconds(15),
                    scratchDir,
                    64L * 1024L * 1024L,
                    "veryfast",
                    6
            );
            FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(packagingProps, runner);
            FfmpegHlsPackager packager = new FfmpegHlsPackager(packagingProps, runner);
            LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
            LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                    packagingProps, new HlsFfmpegExecutionGate(packagingProps), probe, packager, verifier
            );

            TypedPackageBundle videoBundle;
            double videoDuration;
            try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult videoResult =
                         engine.packageVideoOnlySource(syntheticMp4)) {
                videoDuration = videoResult.probedSource().durationSeconds();
                LocalHlsPackageInventory.LocalHlsTypedPackageInventory videoInv =
                        LocalHlsPackageInventory.fromVerifiedVideoResult(
                                videoResult,
                                videoAssetId,
                                1,
                                videoPackageUuid,
                                PROVIDER_R2_HLS,
                                HlsStorageDestination.PUBLIC_HLS,
                                SMOKE_MAX_OBJECTS_PER_PACKAGE,
                                SMOKE_MAX_ARTIFACT_SIZE_BYTES
                        );
                videoBundle = materializeBoundedBundle(videoInv, true, videoDuration);
            }

            TypedPackageBundle audioBundle;
            try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult audioResult =
                         engine.packageAudioOnlySource(syntheticDubWav, 6, 0, videoDuration, 2.0)) {
                double audioDuration = audioResult.verificationReport().probedDurationSeconds();
                LocalHlsPackageInventory.LocalHlsTypedPackageInventory audioInv =
                        LocalHlsPackageInventory.fromVerifiedAudioResult(
                                audioResult,
                                audioAssetId,
                                1,
                                privateAudioPackageUuid,
                                PROVIDER_R2_HLS,
                                HlsStorageDestination.PRIVATE_HLS,
                                SMOKE_MAX_OBJECTS_PER_PACKAGE,
                                SMOKE_MAX_ARTIFACT_SIZE_BYTES
                        );
                audioBundle = materializeBoundedBundle(audioInv, true, audioDuration);
            }

            long combinedBytes = Math.addExact(
                    videoBundle.manifest().totalSizeBytes(),
                    audioBundle.manifest().totalSizeBytes()
            );
            if (combinedBytes > SMOKE_MAX_TOTAL_PACKAGE_BYTES) {
                throw new IllegalStateException(
                        "Generated synthetic Hybrid HLS packages exceed bounded ceiling ("
                                + combinedBytes + " > " + SMOKE_MAX_TOTAL_PACKAGE_BYTES + " bytes)."
                );
            }

            return new SyntheticHybridPackagePair(videoBundle, audioBundle, mp4Bytes, wavBytes);
        } finally {
            deleteOwnedTempDirectorySafely(runTempRoot);
        }
    }

    private static TypedPackageBundle materializeBoundedBundle(
            LocalHlsPackageInventory.LocalHlsTypedPackageInventory inventory,
            boolean generatedByRealFfmpeg,
            double probedDurationSeconds
    ) throws IOException {
        HlsTypedPackageManifest manifest = inventory.expectedManifest();
        if (manifest.objectCount() > SMOKE_MAX_OBJECTS_PER_PACKAGE) {
            throw new IllegalStateException("Smoke package object count exceeds ceiling: " + manifest.objectCount());
        }
        Map<StorageKey, byte[]> payloads = new LinkedHashMap<>(manifest.objectCount());
        HlsArtifactStreamSource source = inventory.openArtifactStreamSource();
        try (HlsArtifactStreamSource.ActiveUploadScope ignoredPin = source.openUploadScope()) {
            for (HlsTypedArtifactDescriptor descriptor : manifest.orderedArtifacts()) {
                try (InputStream in = source.openArtifactStream(descriptor.objectKey())) {
                    byte[] bytes = in.readAllBytes();
                    if (bytes.length != descriptor.sizeBytes()) {
                        throw new IllegalStateException("Materialized artifact length mismatch for " + descriptor.relativePath());
                    }
                    if (!sha256(bytes).equals(descriptor.sha256())) {
                        throw new IllegalStateException("Materialized artifact SHA-256 mismatch for " + descriptor.relativePath());
                    }
                    payloads.put(descriptor.objectKey(), bytes);
                }
            }
        }
        return new TypedPackageBundle(manifest, payloads, generatedByRealFfmpeg, probedDurationSeconds);
    }

    static void deleteOwnedTempDirectorySafely(Path ownedTempDir) throws IOException {
        if (ownedTempDir == null || !Files.exists(ownedTempDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path normalized = ownedTempDir.toAbsolutePath().normalize();
        String fileName = normalized.getFileName() != null ? normalized.getFileName().toString() : "";
        if (!fileName.startsWith("kiemlai-hybrid-r2-smoke-")) {
            throw new IllegalStateException("Refusing to delete unowned directory outside smoke prefix: " + normalized);
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IllegalStateException("Refusing to traverse symbolic link smoke directory: " + normalized);
        }
        Path realRoot = normalized.toRealPath();
        assertOutsideRepositoryWorktree(realRoot);
        Files.walkFileTree(
                realRoot,
                EnumSet.noneOf(FileVisitOption.class),
                12,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Path realFile = file.toAbsolutePath().normalize();
                        if (!realFile.startsWith(realRoot)) {
                            throw new IllegalStateException("Refusing cleanup outside owned smoke root: " + realFile);
                        }
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                        if (exc != null) {
                            throw exc;
                        }
                        Path realDir = dir.toAbsolutePath().normalize();
                        if (!realDir.startsWith(realRoot)) {
                            throw new IllegalStateException("Refusing cleanup outside owned smoke root: " + realDir);
                        }
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                }
        );
    }

    private static void runFfmpegChecked(
            BoundedSubprocessRunner runner,
            Path workDir,
            Duration timeout,
            List<String> command
    ) throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
        var result = runner.execute(command, workDir, timeout, 16_384);
        if (result.exitCode() != 0) {
            throw new IllegalStateException(
                    "FFmpeg synthetic media generation failed (exit=" + result.exitCode() + "): "
                            + result.output()
            );
        }
    }

    private static void assertOutsideRepositoryWorktree(Path candidate) throws IOException {
        Path normCandidate = candidate.toAbsolutePath().normalize();
        Path realCandidate = Files.exists(normCandidate, LinkOption.NOFOLLOW_LINKS)
                ? normCandidate.toRealPath()
                : normCandidate;
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path realCwd = cwd.toRealPath();
        if (normCandidate.startsWith(cwd) || realCandidate.startsWith(realCwd)) {
            throw new IllegalStateException("Smoke temp directory must reside outside repository worktree: " + candidate);
        }
    }

    /**
     * Builds deterministic lightweight in-memory typed bundles for fast offline simulation tests
     * when FFmpeg execution is not being tested directly.
     */
    static SyntheticHybridPackagePair buildDeterministicOfflineBundles(
            UUID videoAssetId,
            UUID videoPackageUuid,
            UUID audioAssetId,
            UUID privateAudioPackageUuid
    ) {
        HlsTypedPackageIdentity videoId = HlsTypedPackageIdentity.ofVideoOnly(
                videoAssetId, 1, videoPackageUuid, PROVIDER_R2_HLS, HlsStorageDestination.PUBLIC_HLS
        );
        Map<StorageKey, byte[]> videoPayloads = new LinkedHashMap<>();
        List<HlsTypedArtifactDescriptor> videoDescriptors = List.of(
                typedDescriptor(videoId, "video/720p/init.mp4", HlsArtifactType.INIT_SEGMENT,
                        HlsPackageKeyValidator.MIME_FMP4_INIT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS,
                        "KIEMLAI-HYBRID-OFFLINE-VIDEO-720P-INIT-V1\n".getBytes(StandardCharsets.UTF_8), videoPayloads),
                typedDescriptor(videoId, "video/720p/seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT,
                        HlsPackageKeyValidator.MIME_FMP4_SEGMENT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS,
                        "KIEMLAI-HYBRID-OFFLINE-VIDEO-720P-SEG0-V1\n".getBytes(StandardCharsets.UTF_8), videoPayloads),
                typedDescriptor(videoId, "video/720p/playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST,
                        HlsPackageKeyValidator.MIME_HLS_PLAYLIST, HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS,
                        ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"init.mp4\"\n"
                                + "#EXTINF:6.000,\nseg_00000.m4s\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8), videoPayloads),
                typedDescriptor(videoId, "master.m3u8", HlsArtifactType.MASTER_MANIFEST,
                        HlsPackageKeyValidator.MIME_HLS_PLAYLIST, HlsUploadStage.STAGE_3_MASTER_MANIFEST,
                        ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720\n"
                                + "video/720p/playlist.m3u8\n").getBytes(StandardCharsets.UTF_8), videoPayloads)
        );
        TypedPackageBundle videoBundle = new TypedPackageBundle(
                new HlsTypedPackageManifest(videoId, videoDescriptors, "{\"video\":[{\"label\":\"720p\"}],\"audio\":null}"),
                videoPayloads,
                false,
                6.0
        );

        HlsTypedPackageIdentity audioId = HlsTypedPackageIdentity.ofAudioOnly(
                audioAssetId, 1, privateAudioPackageUuid, PROVIDER_R2_HLS, HlsStorageDestination.PRIVATE_HLS
        );
        Map<StorageKey, byte[]> audioPayloads = new LinkedHashMap<>();
        List<HlsTypedArtifactDescriptor> audioDescriptors = List.of(
                typedDescriptor(audioId, "init.mp4", HlsArtifactType.INIT_SEGMENT,
                        HlsPackageKeyValidator.MIME_AUDIO_FMP4_INIT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS,
                        "KIEMLAI-HYBRID-OFFLINE-AUDIO-INIT-V1\n".getBytes(StandardCharsets.UTF_8), audioPayloads),
                typedDescriptor(audioId, "seg_00000.m4s", HlsArtifactType.MEDIA_SEGMENT,
                        HlsPackageKeyValidator.MIME_AUDIO_FMP4_SEGMENT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS,
                        "KIEMLAI-HYBRID-OFFLINE-AUDIO-SEG0-V1\n".getBytes(StandardCharsets.UTF_8), audioPayloads),
                typedDescriptor(audioId, "playlist.m3u8", HlsArtifactType.MEDIA_PLAYLIST,
                        HlsPackageKeyValidator.MIME_HLS_PLAYLIST, HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS,
                        ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"init.mp4\"\n"
                                + "#EXTINF:6.000,\nseg_00000.m4s\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8), audioPayloads)
        );
        TypedPackageBundle audioBundle = new TypedPackageBundle(
                new HlsTypedPackageManifest(audioId, audioDescriptors, "{\"mode\":\"AUDIO_ONLY\",\"codec\":\"aac\"}"),
                audioPayloads,
                false,
                6.0
        );

        return new SyntheticHybridPackagePair(videoBundle, audioBundle, 0L, 0L);
    }

    static TypedPackageBundle buildConflictingAudioPlaylistVariant(TypedPackageBundle baseAudioBundle) {
        HlsTypedPackageIdentity id = baseAudioBundle.manifest().identity();
        Map<StorageKey, byte[]> payloads = new LinkedHashMap<>(baseAudioBundle.payloadsByKey());
        List<HlsTypedArtifactDescriptor> descriptors = new ArrayList<>(baseAudioBundle.manifest().objectCount());
        for (HlsTypedArtifactDescriptor d : baseAudioBundle.manifest().orderedArtifacts()) {
            if ("playlist.m3u8".equals(d.relativePath())) {
                byte[] altered = "#EXTM3U\n#EXT-X-VERSION:7\n# CONFLICTING-HYBRID-OVERWRITE-TEST\n"
                        .getBytes(StandardCharsets.UTF_8);
                payloads.put(d.objectKey(), altered);
                descriptors.add(new HlsTypedArtifactDescriptor(
                        id.packageMode(),
                        d.relativePath(),
                        d.objectKey(),
                        altered.length,
                        sha256(altered),
                        d.artifactType(),
                        d.contentType(),
                        d.uploadStage()
                ));
            } else {
                descriptors.add(d);
            }
        }
        return new TypedPackageBundle(
                new HlsTypedPackageManifest(id, descriptors, baseAudioBundle.manifest().renditionsSummaryJson()),
                payloads,
                baseAudioBundle.generatedByRealFfmpeg(),
                baseAudioBundle.probedDurationSeconds()
        );
    }

    private static HlsTypedArtifactDescriptor typedDescriptor(
            HlsTypedPackageIdentity id,
            String relativePath,
            HlsArtifactType artifactType,
            MimeType contentType,
            HlsUploadStage stage,
            byte[] payload,
            Map<StorageKey, byte[]> payloads
    ) {
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(id.packageMode(), id.basePrefix(), relativePath);
        payloads.put(key, payload);
        return new HlsTypedArtifactDescriptor(
                id.packageMode(),
                relativePath,
                key,
                payload.length,
                sha256(payload),
                artifactType,
                contentType,
                stage
        );
    }

    /**
     * Executes the complete non-destructive Hybrid dual-destination smoke protocol (Steps A through G)
     * against the real production {@link R2HlsDualDestinationStorageAdapter}, tracking exact run-scoped
     * residual prefixes/keys on both success and partial failure.
     */
    static HybridSmokeExecutionSummary executeHybridSmokeProtocol(
            ValidatedHybridSmokeConfig config,
            R2HlsDualDestinationStorageAdapter adapter,
            S3Client publicS3Client,
            S3Client privateS3Client,
            SmokeRequestBudgetInterceptor publicBudget,
            SmokeRequestBudgetInterceptor privateBudget,
            SyntheticHybridPackagePair packages,
            HttpProbeClient httpProbeClient
    ) {
        Objects.requireNonNull(config, "config cannot be null.");
        Objects.requireNonNull(adapter, "adapter cannot be null.");
        Objects.requireNonNull(publicS3Client, "publicS3Client cannot be null.");
        Objects.requireNonNull(privateS3Client, "privateS3Client cannot be null.");
        Objects.requireNonNull(publicBudget, "publicBudget cannot be null.");
        Objects.requireNonNull(privateBudget, "privateBudget cannot be null.");
        Objects.requireNonNull(packages, "packages cannot be null.");

        long startNanos = System.nanoTime();
        String publicBucket = config.storageProperties().publicHls().bucket();
        String privateBucket = config.storageProperties().privateHls().bucket();
        HlsTypedPackageManifest videoManifest = packages.videoOnlyPublic().manifest();
        HlsTypedPackageManifest audioManifest = packages.audioOnlyPrivate().manifest();

        StorageKey copiedPublicAudioPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY,
                audioManifest.identity().assetId(),
                audioManifest.identity().versionNumber(),
                config.copiedPublicAudioPackageUuid()
        );
        StorageKey subtitleKey = StorageKey.of("objects/subtitles/smoke/" + config.runId() + "/vi.vtt");

        ResidualTracker residuals = new ResidualTracker(config.runId(), publicBucket, privateBucket);
        AtomicInteger httpProbeCounter = new AtomicInteger(0);
        String stage = "INIT";

        try {
            // STEP A: Upload & full-GET SHA-256 verify VIDEO_ONLY package to PUBLIC_HLS
            stage = "STEP_A_PUBLIC_VIDEO_UPLOAD";
            residuals.recordPublicPackage(videoManifest);
            try (TrackedHybridMemoryStreamSource videoSource = packages.videoOnlyPublic().newStreamSource()) {
                HlsTypedPackageVerification videoUploadReceipt = adapter.uploadAndVerifyTypedPackage(
                        new HlsTypedPackageUploadCommand(
                                HlsStorageDestination.PUBLIC_HLS,
                                publicBucket,
                                videoManifest,
                                videoSource
                        )
                );
                assertVerificationMatchesManifest(videoUploadReceipt, videoManifest, HlsStorageDestination.PUBLIC_HLS, publicBucket);
            }
            stage = "STEP_A_PUBLIC_VIDEO_FULL_VERIFY";
            HlsTypedPackageVerification videoFullVerify = adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(
                            HlsStorageDestination.PUBLIC_HLS,
                            publicBucket,
                            videoManifest,
                            true
                    )
            );
            assertVerificationMatchesManifest(videoFullVerify, videoManifest, HlsStorageDestination.PUBLIC_HLS, publicBucket);
            if (videoFullVerify.integrityProof() != HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING) {
                throw new StorageException("Step A expected STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING proof.");
            }

            // STEP B: Upload & full-GET SHA-256 verify AUDIO_ONLY package to PRIVATE_HLS + verify bucket isolation
            stage = "STEP_B_PRIVATE_AUDIO_UPLOAD";
            residuals.recordPrivatePackage(audioManifest);
            try (TrackedHybridMemoryStreamSource audioSource = packages.audioOnlyPrivate().newStreamSource()) {
                HlsTypedPackageVerification audioUploadReceipt = adapter.uploadAndVerifyTypedPackage(
                        new HlsTypedPackageUploadCommand(
                                HlsStorageDestination.PRIVATE_HLS,
                                privateBucket,
                                audioManifest,
                                audioSource
                        )
                );
                assertVerificationMatchesManifest(audioUploadReceipt, audioManifest, HlsStorageDestination.PRIVATE_HLS, privateBucket);
            }
            stage = "STEP_B_PRIVATE_AUDIO_FULL_VERIFY";
            HlsTypedPackageVerification audioFullVerify = adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(
                            HlsStorageDestination.PRIVATE_HLS,
                            privateBucket,
                            audioManifest,
                            true
                    )
            );
            assertVerificationMatchesManifest(audioFullVerify, audioManifest, HlsStorageDestination.PRIVATE_HLS, privateBucket);
            if (audioFullVerify.integrityProof() != HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING) {
                throw new StorageException("Step B expected STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING proof.");
            }

            stage = "STEP_B_ISOLATION_LIST_CHECK";
            assertPrefixAbsent(publicS3Client, publicBucket, audioManifest.identity().basePrefix().value(), "PUBLIC_HLS must not contain PRIVATE_HLS audio prefix");
            assertPrefixAbsent(privateS3Client, privateBucket, videoManifest.identity().basePrefix().value(), "PRIVATE_HLS must not contain PUBLIC_HLS video prefix");

            // STEP C: Idempotent identical upload reconciliation + conflicting overwrite refusal on PRIVATE_HLS
            stage = "STEP_C_IDEMPOTENT_REPEAT_UPLOAD";
            try (TrackedHybridMemoryStreamSource repeatSource = packages.audioOnlyPrivate().newStreamSource()) {
                HlsTypedPackageVerification repeatReceipt = adapter.uploadAndVerifyTypedPackage(
                        new HlsTypedPackageUploadCommand(
                                HlsStorageDestination.PRIVATE_HLS,
                                privateBucket,
                                audioManifest,
                                repeatSource
                        )
                );
                assertVerificationMatchesManifest(repeatReceipt, audioManifest, HlsStorageDestination.PRIVATE_HLS, privateBucket);
            }

            stage = "STEP_C_CONFLICTING_OVERWRITE_REFUSAL";
            TypedPackageBundle conflictingAudio = buildConflictingAudioPlaylistVariant(packages.audioOnlyPrivate());
            boolean conflictRefused = false;
            try (TrackedHybridMemoryStreamSource conflictSource = conflictingAudio.newStreamSource()) {
                adapter.uploadAndVerifyTypedPackage(
                        new HlsTypedPackageUploadCommand(
                                HlsStorageDestination.PRIVATE_HLS,
                                privateBucket,
                                conflictingAudio.manifest(),
                                conflictSource
                        )
                );
            } catch (StorageObjectAlreadyExistsException expectedConflict) {
                conflictRefused = true;
            }
            if (!conflictRefused) {
                throw new StorageException("Conflicting overwrite upload did not throw StorageObjectAlreadyExistsException.");
            }
            // Re-verify original remote PRIVATE_HLS package remains intact after refused overwrite
            adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(
                            HlsStorageDestination.PRIVATE_HLS,
                            privateBucket,
                            audioManifest,
                            true
                    )
            );

            // STEP D: Non-destructive cross-bucket copy (PRIVATE_HLS -> PUBLIC_HLS) with fresh package UUID
            stage = "STEP_D_CROSS_BUCKET_NON_DESTRUCTIVE_COPY";
            residuals.recordPublicPrefixAndDerivedKeys(copiedPublicAudioPrefix, audioManifest);
            HlsTypedPackageVerification copiedReceipt = adapter.copyTypedPackageNonDestructively(
                    audioManifest,
                    HlsStorageDestination.PUBLIC_HLS,
                    copiedPublicAudioPrefix
            );
            if (copiedReceipt.destination() != HlsStorageDestination.PUBLIC_HLS
                    || copiedReceipt.packageMode() != HlsPackageMode.AUDIO_ONLY
                    || !copiedReceipt.storageBucketName().equals(publicBucket)
                    || !copiedReceipt.basePrefix().equals(copiedPublicAudioPrefix)
                    || copiedReceipt.verifiedObjectCount() != audioManifest.objectCount()
                    || copiedReceipt.verifiedTotalBytes() != audioManifest.totalSizeBytes()
                    || !copiedReceipt.entryManifestSha256().equals(audioManifest.entryManifestSha256())
                    || copiedReceipt.integrityProof() != HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING) {
                throw new StorageException("Cross-bucket non-destructive copy verification failed structural/digest assertions.");
            }
            stage = "STEP_D_VERIFY_SOURCE_PRESERVED";
            HlsTypedPackageVerification postCopySourceVerify = adapter.verifyRemoteTypedPackage(
                    new HlsTypedRemoteVerificationCommand(
                            HlsStorageDestination.PRIVATE_HLS,
                            privateBucket,
                            audioManifest,
                            true
                    )
            );
            assertVerificationMatchesManifest(postCopySourceVerify, audioManifest, HlsStorageDestination.PRIVATE_HLS, privateBucket);

            // STEP E: Immutable public text artifact (tiny synthetic WebVTT) + idempotency + conflict refusal + header check
            stage = "STEP_E_IMMUTABLE_PUBLIC_TEXT_ARTIFACT";
            residuals.recordPublicObjectKey("objects/subtitles/smoke/" + config.runId() + "/", subtitleKey.value());
            adapter.putImmutablePublicTextArtifact(subtitleKey, SYNTHETIC_VTT_BYTES, MIME_TEXT_VTT, IMMUTABLE_PUBLIC_CACHE_CONTROL);
            // Idempotent identical repeat
            adapter.putImmutablePublicTextArtifact(subtitleKey, SYNTHETIC_VTT_BYTES, MIME_TEXT_VTT, IMMUTABLE_PUBLIC_CACHE_CONTROL);
            // Conflicting payload refused
            boolean vttConflictRefused = false;
            try {
                adapter.putImmutablePublicTextArtifact(subtitleKey, SYNTHETIC_CONFLICTING_VTT_BYTES, MIME_TEXT_VTT, IMMUTABLE_PUBLIC_CACHE_CONTROL);
            } catch (StorageObjectAlreadyExistsException expectedVttConflict) {
                vttConflictRefused = true;
            }
            if (!vttConflictRefused) {
                throw new StorageException("Conflicting putImmutablePublicTextArtifact did not throw StorageObjectAlreadyExistsException.");
            }
            verifyStoredPublicSubtitleViaGet(publicS3Client, publicBucket, subtitleKey);

            // STEP F: Optional bounded public CDN HTTPS verification (ONLY when explicitly configured & approved)
            stage = "STEP_F_OPTIONAL_PUBLIC_CDN_PROBE";
            CdnProbeStatus cdnStatus = CdnProbeStatus.NOT_EXECUTED;
            Optional<String> approvedCdnOpt = config.storageProperties().publicCdnBaseUrl();
            if (approvedCdnOpt.isPresent()) {
                Objects.requireNonNull(httpProbeClient, "httpProbeClient required when approved public CDN is configured.");
                String cdnBase = approvedCdnOpt.get();
                String allowedCdnHost = URI.create(cdnBase).getHost();

                byte[] expectedMasterBytes = packages.videoOnlyPublic().payloadsByKey()
                        .get(videoManifest.identity().entryManifestKey());
                probeAndAssertPublicCdnObject(
                        httpProbeClient,
                        httpProbeCounter,
                        URI.create(cdnBase + "/" + videoManifest.identity().entryManifestKey().value()),
                        allowedCdnHost,
                        expectedMasterBytes,
                        "mpegurl"
                );
                probeAndAssertPublicCdnObject(
                        httpProbeClient,
                        httpProbeCounter,
                        URI.create(cdnBase + "/" + subtitleKey.value()),
                        allowedCdnHost,
                        SYNTHETIC_VTT_BYTES,
                        "text/vtt"
                );
                cdnStatus = CdnProbeStatus.VERIFIED_PUBLIC_CDN;
            }

            // STEP G: Bounded negative unauthenticated private-origin probe (when httpProbeClient is provided)
            stage = "STEP_G_NEGATIVE_PRIVATE_ORIGIN_PROBE";
            PrivateOriginProbeStatus privateProbeStatus = PrivateOriginProbeStatus.NOT_EXECUTED;
            int privateProbeHttpStatus = 0;
            if (httpProbeClient != null) {
                String privateEndpoint = config.storageProperties().privateHls().endpoint();
                String privateHost = URI.create(privateEndpoint).getHost();
                URI rawPrivateOriginUri = URI.create(
                        privateEndpoint + "/" + privateBucket + "/" + audioManifest.identity().entryManifestKey().value()
                );
                int probeNo = httpProbeCounter.incrementAndGet();
                if (probeNo > MAX_HTTP_PROBES) {
                    throw new IllegalStateException("Bounded HTTP probe budget exceeded (" + probeNo + " > " + MAX_HTTP_PROBES + ").");
                }
                HttpProbeResponse privResp = httpProbeClient.getNoRedirects(rawPrivateOriginUri, privateHost);
                privateProbeHttpStatus = privResp.statusCode();
                if (!isAcceptedUnauthenticatedPrivateOriginRejection(privResp)) {
                    throw new IllegalStateException(
                            "SECURITY STOP: Unauthenticated private R2 origin probe returned unexpected HTTP "
                                    + privateProbeHttpStatus
                                    + " (expected 401, 403, or exact R2 400 InvalidArgument/Authorization XML)."
                    );
                }
                privateProbeStatus = PrivateOriginProbeStatus.REJECTED_UNAUTHENTICATED;
            }

            stage = "FINAL_INVARIANT_CHECK";
            int totalDeletes = publicBudget.deleteCallCount() + privateBudget.deleteCallCount();
            int totalForbidden = publicBudget.forbiddenOperationCount() + privateBudget.forbiddenOperationCount();
            if (totalDeletes != 0 || totalForbidden != 0) {
                throw new IllegalStateException(
                        "Non-destructive Hybrid smoke protocol observed forbidden S3 calls (deletes="
                                + totalDeletes + ", forbidden=" + totalForbidden + ")."
                );
            }

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            SanitizedResidualReport residualReport = residuals.snapshot("COMPLETED", publicBudget, privateBudget);
            return new HybridSmokeExecutionSummary(
                    config.runId(),
                    publicBucket,
                    privateBucket,
                    videoManifest.identity().basePrefix(),
                    videoManifest.objectCount(),
                    videoManifest.totalSizeBytes(),
                    audioManifest.identity().basePrefix(),
                    audioManifest.objectCount(),
                    audioManifest.totalSizeBytes(),
                    copiedPublicAudioPrefix,
                    copiedReceipt.verifiedObjectCount(),
                    copiedReceipt.verifiedTotalBytes(),
                    subtitleKey,
                    SYNTHETIC_VTT_BYTES.length,
                    packages.videoOnlyPublic().generatedByRealFfmpeg() && packages.audioOnlyPrivate().generatedByRealFfmpeg(),
                    true,
                    true,
                    true,
                    true,
                    true,
                    cdnStatus,
                    privateProbeStatus,
                    privateProbeHttpStatus,
                    publicBudget.putCallCount(),
                    publicBudget.getCallCount(),
                    publicBudget.listCallCount(),
                    publicBudget.totalLogicalCallCount(),
                    privateBudget.putCallCount(),
                    privateBudget.getCallCount(),
                    privateBudget.listCallCount(),
                    privateBudget.totalLogicalCallCount(),
                    httpProbeCounter.get(),
                    totalDeletes,
                    totalForbidden,
                    elapsedMs,
                    residualReport
            );
        } catch (RuntimeException ex) {
            SanitizedResidualReport failureResiduals = residuals.snapshot(stage, publicBudget, privateBudget);
            throw new HybridSmokeExecutionException(
                    "Hybrid R2 smoke protocol aborted at " + stage + " (zero remote DELETEs executed): " + ex.getMessage(),
                    ex,
                    failureResiduals
            );
        }
    }

    /**
     * Evaluates whether an unauthenticated HTTPS GET response from the private Cloudflare R2 S3
     * origin proves unauthenticated request rejection.
     *
     * <p>Accepts strictly:
     * <ul>
     *   <li>HTTP {@code 401} or {@code 403}, OR</li>
     *   <li>HTTP {@code 400} ONLY when the response carries an XML content type
     *       ({@code application/xml} or {@code text/xml}) and parses via a hardened DTD/XXE-disabled
     *       XML DOM parser as an {@code <Error>} document with exactly one leaf {@code <Code>}
     *       strictly equal to {@code InvalidArgument} and exactly one leaf {@code <Message>}
     *       strictly equal to {@code Authorization} (matching observed live Cloudflare R2 S3 API
     *       rejection of unauthenticated requests).</li>
     * </ul>
     *
     * <p>Note: rejecting an unauthenticated S3-origin request does NOT prove the absence of
     * alternative public exposure paths (e.g., an attached custom domain or {@code r2.dev});
     * owner Cloudflare Dashboard verification of the private bucket remains mandatory.
     */
    static boolean isAcceptedUnauthenticatedPrivateOriginRejection(HttpProbeResponse response) {
        if (response == null) {
            return false;
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            return true;
        }
        if (status != 400) {
            return false;
        }
        if (!isXmlContentType(response.contentType())) {
            return false;
        }
        byte[] body = response.body();
        if (body == null || body.length == 0 || body.length > MAX_HTTP_PROBE_BODY_BYTES) {
            return false;
        }
        return matchesExactR2MissingAuthorizationErrorXml(body);
    }

    private static boolean isXmlContentType(String rawContentType) {
        if (rawContentType == null || rawContentType.isBlank()) {
            return false;
        }
        String mediaType = rawContentType.trim();
        int semicolon = mediaType.indexOf(';');
        if (semicolon >= 0) {
            mediaType = mediaType.substring(0, semicolon).trim();
        }
        String lower = mediaType.toLowerCase(Locale.ROOT);
        return "application/xml".equals(lower) || "text/xml".equals(lower);
    }

    private static boolean matchesExactR2MissingAuthorizationErrorXml(byte[] xmlBytes) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External XML entity resolution is forbidden.");
            });
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });

            Document doc = builder.parse(new ByteArrayInputStream(xmlBytes));
            Element root = doc.getDocumentElement();
            if (root == null || !"Error".equals(root.getTagName())) {
                return false;
            }

            String observedCode = null;
            int codeCount = 0;
            String observedMessage = null;
            int messageCount = 0;

            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node child = children.item(i);
                if (child.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }
                Element elem = (Element) child;
                String tag = elem.getTagName();
                if ("Code".equals(tag)) {
                    codeCount++;
                    if (codeCount > 1 || hasNestedElementChild(elem)) {
                        return false;
                    }
                    observedCode = elem.getTextContent() != null ? elem.getTextContent().trim() : null;
                } else if ("Message".equals(tag)) {
                    messageCount++;
                    if (messageCount > 1 || hasNestedElementChild(elem)) {
                        return false;
                    }
                    observedMessage = elem.getTextContent() != null ? elem.getTextContent().trim() : null;
                }
            }

            return codeCount == 1
                    && messageCount == 1
                    && "InvalidArgument".equals(observedCode)
                    && "Authorization".equals(observedMessage);
        } catch (ParserConfigurationException | SAXException | IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean hasNestedElementChild(Element element) {
        NodeList nodes = element.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i).getNodeType() == Node.ELEMENT_NODE) {
                return true;
            }
        }
        return false;
    }

    private static void probeAndAssertPublicCdnObject(
            HttpProbeClient client,
            AtomicInteger probeCounter,
            URI uri,
            String allowedHost,
            byte[] expectedBytes,
            String expectedContentTypeSubstring
    ) {
        int probeNo = probeCounter.incrementAndGet();
        if (probeNo > MAX_HTTP_PROBES) {
            throw new IllegalStateException("Bounded HTTP probe budget exceeded (" + probeNo + " > " + MAX_HTTP_PROBES + ").");
        }
        HttpProbeResponse resp = client.getNoRedirects(uri, allowedHost);
        if (resp.statusCode() != 200) {
            throw new StorageException("Public CDN probe failed with HTTP " + resp.statusCode() + " for path " + uri.getRawPath());
        }
        String ct = resp.contentType() != null ? resp.contentType().toLowerCase(Locale.ROOT) : "";
        if (!ct.contains(expectedContentTypeSubstring)) {
            throw new StorageException("Public CDN probe Content-Type mismatch: got '" + resp.contentType() + "'");
        }
        if (!sha256(resp.body()).equals(sha256(expectedBytes))) {
            throw new StorageException("Public CDN probe SHA-256 mismatch for path " + uri.getRawPath());
        }
    }

    private static void verifyStoredPublicSubtitleViaGet(S3Client publicS3, String publicBucket, StorageKey subtitleKey) {
        try (ResponseInputStream<GetObjectResponse> stream = publicS3.getObject(
                GetObjectRequest.builder().bucket(publicBucket).key(subtitleKey.value()).build())) {
            GetObjectResponse meta = stream.response();
            byte[] remoteBytes = stream.readAllBytes();
            if (!sha256(remoteBytes).equals(sha256(SYNTHETIC_VTT_BYTES))) {
                throw new StorageException("Stored public subtitle SHA-256 mismatch.");
            }
            if (meta.contentType() == null || !meta.contentType().toLowerCase(Locale.ROOT).startsWith("text/vtt")) {
                throw new StorageException("Stored public subtitle Content-Type mismatch: " + meta.contentType());
            }
            if (!IMMUTABLE_PUBLIC_CACHE_CONTROL.equals(meta.cacheControl())) {
                throw new StorageException("Stored public subtitle Cache-Control mismatch: " + meta.cacheControl());
            }
        } catch (IOException ex) {
            throw new StorageException("Failed reading back stored public subtitle artifact.", ex);
        }
    }

    private static void assertPrefixAbsent(S3Client s3Client, String bucket, String prefix, String failureMessage) {
        ListObjectsV2Response list = s3Client.listObjectsV2(
                ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).maxKeys(5).build()
        );
        if (list != null && list.contents() != null && !list.contents().isEmpty()) {
            throw new StorageException(failureMessage + " (found " + list.contents().size() + " unexpected objects).");
        }
    }

    private static void assertVerificationMatchesManifest(
            HlsTypedPackageVerification verification,
            HlsTypedPackageManifest expected,
            HlsStorageDestination expectedDestination,
            String expectedBucket
    ) {
        if (verification.destination() != expectedDestination
                || verification.packageMode() != expected.identity().packageMode()
                || !verification.storageBucketName().equals(expectedBucket)
                || !verification.basePrefix().equals(expected.identity().basePrefix())
                || verification.verifiedObjectCount() != expected.objectCount()
                || verification.verifiedTotalBytes() != expected.totalSizeBytes()
                || !verification.entryManifestSha256().equals(expected.entryManifestSha256())) {
            throw new StorageException(
                    "Remote typed verification receipt mismatch for " + expectedDestination + " / " + expected.identity().packageMode()
            );
        }
    }

    private static final class ResidualTracker {
        private final UUID runId;
        private final String publicBucket;
        private final String privateBucket;
        private final Set<String> publicPrefixes = new LinkedHashSet<>();
        private final Set<String> privatePrefixes = new LinkedHashSet<>();
        private final Set<String> publicObjectKeys = new LinkedHashSet<>();
        private final Set<String> privateObjectKeys = new LinkedHashSet<>();

        private ResidualTracker(UUID runId, String publicBucket, String privateBucket) {
            this.runId = runId;
            this.publicBucket = publicBucket;
            this.privateBucket = privateBucket;
        }

        void recordPublicPackage(HlsTypedPackageManifest manifest) {
            publicPrefixes.add(manifest.identity().basePrefix().value());
            for (HlsTypedArtifactDescriptor d : manifest.orderedArtifacts()) {
                publicObjectKeys.add(d.objectKey().value());
            }
        }

        void recordPrivatePackage(HlsTypedPackageManifest manifest) {
            privatePrefixes.add(manifest.identity().basePrefix().value());
            for (HlsTypedArtifactDescriptor d : manifest.orderedArtifacts()) {
                privateObjectKeys.add(d.objectKey().value());
            }
        }

        void recordPublicPrefixAndDerivedKeys(StorageKey targetPrefix, HlsTypedPackageManifest sourceManifest) {
            publicPrefixes.add(targetPrefix.value());
            for (HlsTypedArtifactDescriptor d : sourceManifest.orderedArtifacts()) {
                StorageKey dstKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                        sourceManifest.identity().packageMode(), targetPrefix, d.relativePath()
                );
                publicObjectKeys.add(dstKey.value());
            }
        }

        void recordPublicObjectKey(String prefix, String key) {
            publicPrefixes.add(prefix);
            publicObjectKeys.add(key);
        }

        SanitizedResidualReport snapshot(
                String lastStage,
                SmokeRequestBudgetInterceptor publicBudget,
                SmokeRequestBudgetInterceptor privateBudget
        ) {
            return new SanitizedResidualReport(
                    runId,
                    publicBucket,
                    privateBucket,
                    List.copyOf(publicPrefixes),
                    List.copyOf(privatePrefixes),
                    List.copyOf(publicObjectKeys),
                    List.copyOf(privateObjectKeys),
                    lastStage,
                    publicBudget.deleteCallCount(),
                    privateBudget.deleteCallCount()
            );
        }
    }

    static ContentHash sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return ContentHash.of(HexFormat.of().formatHex(md.digest(data)).toLowerCase(Locale.ROOT));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    static final class TrackedHybridMemoryStreamSource implements HlsArtifactStreamSource {
        private final Map<StorageKey, byte[]> payloadsByKey;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger scopeOpenCount = new AtomicInteger(0);
        private final AtomicInteger scopeCloseCount = new AtomicInteger(0);
        private final AtomicInteger openedStreams = new AtomicInteger(0);
        private final AtomicInteger closedStreams = new AtomicInteger(0);

        TrackedHybridMemoryStreamSource(Map<StorageKey, byte[]> payloadsByKey) {
            this.payloadsByKey = payloadsByKey;
        }

        @Override
        public ActiveUploadScope openUploadScope() {
            if (closed.get()) {
                throw new IllegalStateException("Hybrid smoke stream source already closed.");
            }
            scopeOpenCount.incrementAndGet();
            return new ActiveUploadScope() {
                @Override
                public boolean isCloseRequested() {
                    return closed.get();
                }

                @Override
                public void close() {
                    scopeCloseCount.incrementAndGet();
                }
            };
        }

        @Override
        public InputStream openArtifactStream(StorageKey objectKey) throws IOException {
            if (closed.get()) {
                throw new IllegalStateException("Cannot stream after Hybrid smoke source closure: " + objectKey.value());
            }
            byte[] payload = payloadsByKey.get(objectKey);
            if (payload == null) {
                throw new IOException("Missing synthetic Hybrid smoke payload for key: " + objectKey.value());
            }
            openedStreams.incrementAndGet();
            AtomicBoolean streamClosed = new AtomicBoolean(false);
            return new ByteArrayInputStream(payload) {
                @Override
                public void close() throws IOException {
                    if (streamClosed.compareAndSet(false, true)) {
                        closedStreams.incrementAndGet();
                    }
                    super.close();
                }
            };
        }

        @Override
        public <T> T withArtifactStream(StorageKey objectKey, ArtifactStreamReader<T> reader) throws IOException {
            byte[] payload = payloadsByKey.get(objectKey);
            if (payload == null) {
                throw new IOException("Missing synthetic Hybrid smoke payload for key: " + objectKey.value());
            }
            try (InputStream in = openArtifactStream(objectKey)) {
                return reader.read(in, payload.length);
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }

        int scopeOpenCount() {
            return scopeOpenCount.get();
        }

        int scopeCloseCount() {
            return scopeCloseCount.get();
        }

        int openedStreams() {
            return openedStreams.get();
        }

        int closedStreams() {
            return closedStreams.get();
        }
    }

    static final class SmokeRequestBudgetInterceptor implements ExecutionInterceptor {
        private final int maxPutOps;
        private final int maxGetOps;
        private final int maxListOps;
        private final int maxTotalLogicalOps;
        private final AtomicInteger putCalls = new AtomicInteger(0);
        private final AtomicInteger getCalls = new AtomicInteger(0);
        private final AtomicInteger listCalls = new AtomicInteger(0);
        private final AtomicInteger totalLogicalCalls = new AtomicInteger(0);
        private final AtomicInteger deleteCalls = new AtomicInteger(0);
        private final AtomicInteger forbiddenCalls = new AtomicInteger(0);

        SmokeRequestBudgetInterceptor(int maxPutOps, int maxGetOps, int maxListOps, int maxTotalLogicalOps) {
            this.maxPutOps = maxPutOps;
            this.maxGetOps = maxGetOps;
            this.maxListOps = maxListOps;
            this.maxTotalLogicalOps = maxTotalLogicalOps;
        }

        @Override
        public void beforeExecution(Context.BeforeExecution context, ExecutionAttributes executionAttributes) {
            SdkRequest req = context.request();
            if (req instanceof DeleteObjectRequest || req instanceof DeleteObjectsRequest) {
                deleteCalls.incrementAndGet();
                forbiddenCalls.incrementAndGet();
                throw new IllegalStateException("Smoke test strictly forbids destructive S3 delete operations.");
            }
            int total = totalLogicalCalls.incrementAndGet();
            if (total > maxTotalLogicalOps) {
                throw new IllegalStateException("Smoke request budget exceeded: total=" + total + " > " + maxTotalLogicalOps);
            }
            if (req instanceof PutObjectRequest || req instanceof CopyObjectRequest) {
                int puts = putCalls.incrementAndGet();
                if (puts > maxPutOps) {
                    throw new IllegalStateException("PutObject logical call budget exceeded: " + puts + " > " + maxPutOps);
                }
            } else if (req instanceof GetObjectRequest || req instanceof HeadObjectRequest) {
                int gets = getCalls.incrementAndGet();
                if (gets > maxGetOps) {
                    throw new IllegalStateException("Smoke GET/HEAD budget exceeded: " + gets + " > " + maxGetOps);
                }
            } else if (req instanceof ListObjectsV2Request) {
                int lists = listCalls.incrementAndGet();
                if (lists > maxListOps) {
                    throw new IllegalStateException("Smoke LIST budget exceeded: " + lists + " > " + maxListOps);
                }
            } else {
                forbiddenCalls.incrementAndGet();
                throw new IllegalStateException("Forbidden non-allowlisted S3 operation in smoke test: " + req.getClass().getSimpleName());
            }
        }

        int putCallCount() { return putCalls.get(); }
        int getCallCount() { return getCalls.get(); }
        int listCallCount() { return listCalls.get(); }
        int totalLogicalCallCount() { return totalLogicalCalls.get(); }
        int deleteCallCount() { return deleteCalls.get(); }
        int forbiddenOperationCount() { return forbiddenCalls.get(); }
    }
}
