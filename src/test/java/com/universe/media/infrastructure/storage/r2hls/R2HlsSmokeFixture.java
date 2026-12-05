package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.ports.storage.HlsArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsExpectedArtifactManifest;
import com.universe.media.application.ports.storage.HlsPackageIdentity;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRemotePackageVerificationCommand;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.application.ports.storage.HlsUploadedPackageVerification;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * Deterministic seven-object synthetic HLS storage smoke fixture and strict fail-closed
 * activation gate for isolated Cloudflare R2 smoke verification (MS-08 HLS-2B3D1A).
 *
 * <p><strong>Synthetic Content &amp; Scope Notice:</strong>
 * Bytes in this fixture are tiny synthetic test payloads formatted strictly to exercise
 * {@link HlsPackageArtifactStoragePort} upload ordering, MIME metadata, conditional PUTs,
 * and SHA-256 verification. They are <em>not</em> a decodable fMP4 movie, perform zero
 * FFmpeg calls, require zero MySQL connections, and never invoke object deletion or purge.
 */
final class R2HlsSmokeFixture {

    static final String LIVE_SMOKE_PROPERTY = "media.hls.storage.r2.live-smoke";
    static final String LIVE_CONFIRM_PROPERTY = "media.hls.storage.r2.live-smoke.confirm";
    static final String LIVE_APPROVED_BUCKET_PROPERTY = "media.hls.storage.r2.live-smoke.approved-bucket";
    static final String REQUIRED_CONFIRM_VALUE = "ISOLATED_TEST_BUCKET";

    static final String ENV_BUCKET = "MEDIA_STORAGE_R2_HLS_SMOKE_BUCKET";
    static final String ENV_ENDPOINT = "MEDIA_STORAGE_R2_HLS_SMOKE_ENDPOINT";
    static final String ENV_ACCESS_KEY_ID = "MEDIA_STORAGE_R2_HLS_SMOKE_ACCESS_KEY_ID";
    static final String ENV_SECRET_ACCESS_KEY = "MEDIA_STORAGE_R2_HLS_SMOKE_SECRET_ACCESS_KEY";
    static final String ENV_REGION = "MEDIA_STORAGE_R2_HLS_SMOKE_REGION";

    static final int EXPECTED_OBJECT_COUNT = 7;
    static final int MAX_SMOKE_OBJECTS = 7;
    static final long MAX_SMOKE_TOTAL_BYTES = 64L * 1024L;
    static final int SMOKE_MAX_CONCURRENT_UPLOADS = 2;
    static final int SMOKE_REQUEST_TIMEOUT_SECONDS = 15;
    static final int SMOKE_TOTAL_ATTEMPT_TIMEOUT_SECONDS = 60;
    static final int SMOKE_UPLOAD_STAGE_TIMEOUT_SECONDS = 120;
    static final int SMOKE_MAX_RETRIES = 2;

    // Conservative per-run logical SDK call ceilings evaluated in ExecutionInterceptor.beforeExecution.
    // Note: these bound logical SDK API invocations made by the harness/adapter, not low-level HTTP redirects/sockets.
    static final int MAX_PUT_OPS = 25;
    static final int MAX_GET_OPS = 42;
    static final int MAX_LIST_OPS = 8;
    static final int MAX_TOTAL_LOGICAL_OPS = 72;

    private static final Pattern STRICT_R2_ENDPOINT_HOST_PATTERN =
            Pattern.compile("^[0-9a-f]{32}(?:\\.(?:eu|fedramp|us))?\\.r2\\.cloudflarestorage\\.com$");

    static final List<String> CANONICAL_RELATIVE_PATHS = List.of(
            "video/720p/init.mp4",
            "video/720p/seg_00000.m4s",
            "audio/main/init.mp4",
            "audio/main/seg_00000.m4s",
            "video/720p/playlist.m3u8",
            "audio/main/playlist.m3u8",
            "master.m3u8"
    );

    private static final byte[] SYNTHETIC_VIDEO_INIT =
            "KIEMLAI-SYNTHETIC-FMP4-VIDEO-720P-INIT-V1\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_VIDEO_SEG =
            "KIEMLAI-SYNTHETIC-FMP4-VIDEO-720P-SEG-00000-V1\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_AUDIO_INIT =
            "KIEMLAI-SYNTHETIC-FMP4-AUDIO-MAIN-INIT-V1\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_AUDIO_SEG =
            "KIEMLAI-SYNTHETIC-FMP4-AUDIO-MAIN-SEG-00000-V1\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_VIDEO_PLAYLIST = (
            "#EXTM3U\n"
                    + "#EXT-X-VERSION:7\n"
                    + "#EXT-X-TARGETDURATION:6\n"
                    + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                    + "#EXTINF:6.000,\n"
                    + "seg_00000.m4s\n"
                    + "#EXT-X-ENDLIST\n"
    ).getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_AUDIO_PLAYLIST = (
            "#EXTM3U\n"
                    + "#EXT-X-VERSION:7\n"
                    + "#EXT-X-TARGETDURATION:6\n"
                    + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                    + "#EXTINF:6.000,\n"
                    + "seg_00000.m4s\n"
                    + "#EXT-X-ENDLIST\n"
    ).getBytes(StandardCharsets.UTF_8);
    private static final byte[] SYNTHETIC_MASTER_PLAYLIST = (
            "#EXTM3U\n"
                    + "#EXT-X-VERSION:7\n"
                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"main\",DEFAULT=YES,URI=\"audio/main/playlist.m3u8\"\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720,AUDIO=\"aud\"\n"
                    + "video/720p/playlist.m3u8\n"
    ).getBytes(StandardCharsets.UTF_8);

    private R2HlsSmokeFixture() {
    }

    record SmokeActivationInputs(
            boolean liveSelected,
            String confirmationToken,
            String approvedBucket,
            String envBucket,
            String envEndpoint,
            String envAccessKeyId,
            String envSecretAccessKey,
            String envRegion,
            List<String> prohibitedExistingBuckets
    ) {
        @Override
        public String toString() {
            return "SmokeActivationInputs{"
                    + "liveSelected=" + liveSelected
                    + ", confirmationToken='" + (confirmationToken != null && !confirmationToken.isBlank() ? "[PROVIDED]" : "[MISSING]") + '\''
                    + ", approvedBucket='" + approvedBucket + '\''
                    + ", envBucket='" + envBucket + '\''
                    + ", envEndpoint=" + (envEndpoint != null && !envEndpoint.isBlank() ? "[REDACTED]" : "[MISSING]")
                    + ", envAccessKeyId=" + (envAccessKeyId != null && !envAccessKeyId.isBlank() ? "[REDACTED]" : "[MISSING]")
                    + ", envSecretAccessKey=" + (envSecretAccessKey != null && !envSecretAccessKey.isBlank() ? "[REDACTED]" : "[MISSING]")
                    + ", envRegion='" + envRegion + '\''
                    + ", prohibitedExistingBucketCount=" + (prohibitedExistingBuckets == null ? 0 : prohibitedExistingBuckets.size())
                    + '}';
        }
    }

    record ValidatedSmokeConfig(
            R2HlsStorageProperties storageProperties,
            UUID assetId,
            UUID packageUuid,
            int sourceVersionNumber
    ) {
        @Override
        public String toString() {
            return "ValidatedSmokeConfig{"
                    + "bucket='" + storageProperties.bucket() + '\''
                    + ", region='" + storageProperties.region() + '\''
                    + ", endpoint=[REDACTED]"
                    + ", accessKey=[REDACTED]"
                    + ", secretKey=[REDACTED]"
                    + ", assetId=" + assetId
                    + ", packageUuid=" + packageUuid
                    + ", sourceVersionNumber=" + sourceVersionNumber
                    + '}';
        }
    }

    record SmokeExecutionSummary(
            String sanitizedBucket,
            StorageKey basePrefix,
            int uploadedObjectCount,
            long uploadedTotalBytes,
            boolean overwriteRefusalVerified,
            boolean missingArtifactDetected,
            int putCallCount,
            int getCallCount,
            int listCallCount,
            int totalLogicalCallCount,
            int deleteCallCount,
            int forbiddenOperationCount,
            long elapsedMillis
    ) {
    }

    static SmokeActivationInputs readEnvironmentInputs() {
        List<String> existingNonSmokeBuckets = new ArrayList<>();
        String defaultR2Bucket = System.getenv("MEDIA_STORAGE_R2_BUCKET");
        if (defaultR2Bucket != null && !defaultR2Bucket.isBlank()) {
            existingNonSmokeBuckets.add(defaultR2Bucket.trim());
        }
        String movieR2Bucket = System.getenv("MEDIA_STORAGE_R2_MOVIE_BUCKET");
        if (movieR2Bucket != null && !movieR2Bucket.isBlank()) {
            existingNonSmokeBuckets.add(movieR2Bucket.trim());
        }
        String prodHlsBucket = System.getenv("MEDIA_STORAGE_R2_HLS_BUCKET");
        if (prodHlsBucket != null && !prodHlsBucket.isBlank()) {
            existingNonSmokeBuckets.add(prodHlsBucket.trim());
        }
        return new SmokeActivationInputs(
                "true".equalsIgnoreCase(System.getProperty(LIVE_SMOKE_PROPERTY)),
                System.getProperty(LIVE_CONFIRM_PROPERTY),
                System.getProperty(LIVE_APPROVED_BUCKET_PROPERTY),
                System.getenv(ENV_BUCKET),
                System.getenv(ENV_ENDPOINT),
                System.getenv(ENV_ACCESS_KEY_ID),
                System.getenv(ENV_SECRET_ACCESS_KEY),
                System.getenv(ENV_REGION),
                existingNonSmokeBuckets
        );
    }

    /**
     * Validates all fail-closed activation rules BEFORE creating an {@link R2HlsStorageProperties}
     * instance or any real S3 client. Never emits credentials or full endpoint hosts in errors.
     */
    static ValidatedSmokeConfig validateAndBuildLiveConfig(SmokeActivationInputs inputs) {
        Objects.requireNonNull(inputs, "SmokeActivationInputs cannot be null.");
        if (!inputs.liveSelected()) {
            throw new IllegalStateException(
                    "R2 HLS live smoke is disabled by default; set -D" + LIVE_SMOKE_PROPERTY + "=true explicitly."
            );
        }
        if (!REQUIRED_CONFIRM_VALUE.equals(inputs.confirmationToken())) {
            throw new IllegalStateException(
                    "Missing second confirmation token -D" + LIVE_CONFIRM_PROPERTY + "=" + REQUIRED_CONFIRM_VALUE
            );
        }
        if (inputs.approvedBucket() == null || inputs.approvedBucket().isBlank()) {
            throw new IllegalStateException(
                    "Missing owner-approved isolated bucket property -D" + LIVE_APPROVED_BUCKET_PROPERTY
            );
        }
        if (inputs.envBucket() == null || inputs.envBucket().isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + ENV_BUCKET);
        }

        String bucket = HlsPackageKeyValidator.validateBucketName(inputs.envBucket());
        String approved = HlsPackageKeyValidator.validateBucketName(inputs.approvedBucket());
        if (!bucket.equals(approved)) {
            throw new IllegalStateException(
                    "Configured smoke bucket does not match explicitly approved bucket property."
            );
        }

        String lowerBucket = bucket.toLowerCase(Locale.ROOT);
        if (!bucket.matches("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")) {
            throw new IllegalStateException(
                    "Invalid R2 bucket syntax for isolated smoke target."
            );
        }
        if (lowerBucket.contains("prod") || lowerBucket.contains("production") || lowerBucket.contains("default")) {
            throw new IllegalStateException(
                    "Prohibited production-like bucket target rejected fail-closed for smoke testing."
            );
        }
        if (inputs.prohibitedExistingBuckets() != null) {
            for (String prohibited : inputs.prohibitedExistingBuckets()) {
                if (bucket.equalsIgnoreCase(prohibited)) {
                    throw new IllegalStateException(
                            "Smoke target must use a dedicated bucket separate from shared R2/HLS bucket env vars."
                    );
                }
            }
        }

        if (inputs.envEndpoint() == null || inputs.envEndpoint().isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + ENV_ENDPOINT);
        }
        validateIsolatedR2Endpoint(inputs.envEndpoint().trim());

        if (inputs.envAccessKeyId() == null || inputs.envAccessKeyId().isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + ENV_ACCESS_KEY_ID);
        }
        if (inputs.envSecretAccessKey() == null || inputs.envSecretAccessKey().isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + ENV_SECRET_ACCESS_KEY);
        }
        String region = (inputs.envRegion() == null || inputs.envRegion().isBlank())
                ? "auto"
                : inputs.envRegion().trim();

        final R2HlsStorageProperties props;
        try {
            props = new R2HlsStorageProperties(
                    bucket,
                    inputs.envEndpoint().trim(),
                    inputs.envAccessKeyId().trim(),
                    inputs.envSecretAccessKey().trim(),
                    region,
                    SMOKE_MAX_CONCURRENT_UPLOADS,
                    SMOKE_REQUEST_TIMEOUT_SECONDS,
                    SMOKE_TOTAL_ATTEMPT_TIMEOUT_SECONDS,
                    SMOKE_UPLOAD_STAGE_TIMEOUT_SECONDS,
                    SMOKE_MAX_RETRIES,
                    MAX_SMOKE_TOTAL_BYTES,
                    EXPECTED_OBJECT_COUNT + 5,
                    60,
                    100,
                    100,
                    true
            );
        } catch (IllegalStateException | IllegalArgumentException ex) {
            // Do not chain raw cause to avoid leaking sensitive or untrusted endpoint details.
            throw new IllegalStateException("Invalid R2 HLS smoke configuration (details sanitized).");
        }

        return new ValidatedSmokeConfig(props, UUID.randomUUID(), UUID.randomUUID(), 1);
    }

    private static void validateIsolatedR2Endpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException("Missing required environment variable " + ENV_ENDPOINT);
        }
        if (endpoint.indexOf('%') >= 0 || endpoint.indexOf('\\') >= 0) {
            throw new IllegalStateException("R2 HLS smoke endpoint must not contain percent-encoding or backslashes.");
        }
        for (int i = 0; i < endpoint.length(); i++) {
            char ch = endpoint.charAt(i);
            if (ch <= 0x20 || ch >= 0x7F) {
                throw new IllegalStateException("R2 HLS smoke endpoint contains unsupported whitespace or control characters.");
            }
        }
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid R2 HLS smoke endpoint URI syntax.");
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("R2 HLS smoke endpoint must use HTTPS.");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalStateException("R2 HLS smoke endpoint must not contain credentials.");
        }
        if (uri.getPort() != -1) {
            throw new IllegalStateException("R2 HLS smoke endpoint must not specify an explicit port.");
        }
        String rawPath = uri.getRawPath();
        if ((rawPath != null && !rawPath.isEmpty())
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalStateException("R2 HLS smoke endpoint must be a clean origin without path, query, or fragment.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("R2 HLS smoke endpoint must specify a host.");
        }
        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null || !rawAuthority.equalsIgnoreCase(host)) {
            throw new IllegalStateException("R2 HLS smoke endpoint authority must contain only a valid hostname.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev")) {
            throw new IllegalStateException("Public r2.dev domain is forbidden for private R2 HLS smoke origin.");
        }
        if (!STRICT_R2_ENDPOINT_HOST_PATTERN.matcher(lowerHost).matches()) {
            throw new IllegalStateException(
                    "R2 HLS smoke endpoint must match official Cloudflare R2 account endpoint (<32-hex-account-id>[.<jurisdiction>].r2.cloudflarestorage.com)."
            );
        }
    }

    static SmokePackage buildUniqueCanonicalSevenObjectPackage() {
        return buildCanonicalSevenObjectPackage(UUID.randomUUID(), UUID.randomUUID(), 1);
    }

    static SmokePackage buildCanonicalSevenObjectPackage(UUID assetId, UUID packageUuid, int sourceVersionNumber) {
        StorageKey basePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(assetId, sourceVersionNumber, packageUuid);
        StorageKey masterKey = HlsPackageKeyValidator.buildAndValidateObjectKey(basePrefix, "master.m3u8");
        HlsPackageIdentity identity = new HlsPackageIdentity(
                assetId,
                sourceVersionNumber,
                packageUuid,
                StorageProviderId.of("r2-hls"),
                basePrefix,
                masterKey
        );

        Map<StorageKey, byte[]> payloadsByKey = new LinkedHashMap<>();
        List<HlsArtifactDescriptor> descriptors = new ArrayList<>(EXPECTED_OBJECT_COUNT);

        addDescriptor(descriptors, payloadsByKey, basePrefix, "video/720p/init.mp4",
                HlsArtifactType.INIT_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_INIT,
                HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, SYNTHETIC_VIDEO_INIT);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "video/720p/seg_00000.m4s",
                HlsArtifactType.MEDIA_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_SEGMENT,
                HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, SYNTHETIC_VIDEO_SEG);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "audio/main/init.mp4",
                HlsArtifactType.INIT_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_INIT,
                HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, SYNTHETIC_AUDIO_INIT);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "audio/main/seg_00000.m4s",
                HlsArtifactType.MEDIA_SEGMENT, HlsPackageKeyValidator.MIME_FMP4_SEGMENT,
                HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS, SYNTHETIC_AUDIO_SEG);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "video/720p/playlist.m3u8",
                HlsArtifactType.MEDIA_PLAYLIST, HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, SYNTHETIC_VIDEO_PLAYLIST);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "audio/main/playlist.m3u8",
                HlsArtifactType.MEDIA_PLAYLIST, HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS, SYNTHETIC_AUDIO_PLAYLIST);
        addDescriptor(descriptors, payloadsByKey, basePrefix, "master.m3u8",
                HlsArtifactType.MASTER_MANIFEST, HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                HlsUploadStage.STAGE_3_MASTER_MANIFEST, SYNTHETIC_MASTER_PLAYLIST);

        HlsExpectedArtifactManifest manifest =
                new HlsExpectedArtifactManifest(identity, descriptors, "{\"synthetic\":true,\"renditions\":[\"720p\"]}");
        if (manifest.objectCount() != EXPECTED_OBJECT_COUNT || manifest.objectCount() > MAX_SMOKE_OBJECTS) {
            throw new IllegalStateException("Smoke manifest count invariant violated: " + manifest.objectCount());
        }
        if (manifest.totalSizeBytes() > MAX_SMOKE_TOTAL_BYTES) {
            throw new IllegalStateException("Smoke manifest byte budget exceeded: " + manifest.totalSizeBytes());
        }
        return new SmokePackage(manifest, payloadsByKey);
    }

    static SmokePackage buildConflictingPlaylistVariant(SmokePackage basePackage) {
        HlsPackageIdentity id = basePackage.manifest().identity();
        Map<StorageKey, byte[]> payloadsByKey = new LinkedHashMap<>(basePackage.payloadsByKey());
        List<HlsArtifactDescriptor> descriptors = new ArrayList<>(EXPECTED_OBJECT_COUNT);

        for (HlsArtifactDescriptor d : basePackage.manifest().orderedArtifacts()) {
            if ("video/720p/playlist.m3u8".equals(d.relativePath())) {
                byte[] altered = "#EXTM3U\n#EXT-X-VERSION:7\n# CONFLICTING-OVERWRITE-TEST\n"
                        .getBytes(StandardCharsets.UTF_8);
                payloadsByKey.put(d.objectKey(), altered);
                descriptors.add(new HlsArtifactDescriptor(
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
        HlsExpectedArtifactManifest conflictManifest =
                new HlsExpectedArtifactManifest(id, descriptors, basePackage.manifest().renditionsSummaryJson());
        return new SmokePackage(conflictManifest, payloadsByKey);
    }

    static HlsExpectedArtifactManifest buildExpectedManifestWithExtraMissingSegment(SmokePackage basePackage) {
        HlsPackageIdentity id = basePackage.manifest().identity();
        List<HlsArtifactDescriptor> descriptors = new ArrayList<>(basePackage.manifest().orderedArtifacts());
        byte[] nonExistentBytes = "SYNTHETIC-MISSING-SEGMENT\n".getBytes(StandardCharsets.UTF_8);
        StorageKey extraKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                id.basePrefix(), "video/720p/seg_00001.m4s");
        descriptors.add(new HlsArtifactDescriptor(
                "video/720p/seg_00001.m4s",
                extraKey,
                nonExistentBytes.length,
                sha256(nonExistentBytes),
                HlsArtifactType.MEDIA_SEGMENT,
                HlsPackageKeyValidator.MIME_FMP4_SEGMENT,
                HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
        ));
        return new HlsExpectedArtifactManifest(id, descriptors, basePackage.manifest().renditionsSummaryJson());
    }

    private static void addDescriptor(
            List<HlsArtifactDescriptor> descriptors,
            Map<StorageKey, byte[]> payloadsByKey,
            StorageKey basePrefix,
            String relativePath,
            HlsArtifactType type,
            MimeType mimeType,
            HlsUploadStage stage,
            byte[] payload
    ) {
        StorageKey key = HlsPackageKeyValidator.buildAndValidateObjectKey(basePrefix, relativePath);
        descriptors.add(new HlsArtifactDescriptor(
                relativePath, key, payload.length, sha256(payload), type, mimeType, stage));
        payloadsByKey.put(key, payload);
    }

    static ContentHash sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return ContentHash.of(sb.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Executes the storage-only non-destructive smoke protocol against {@link R2HlsPackageStorageAdapter}:
     * upload+verify -> explicit full-segment remote verify -> idempotent identical retry ->
     * conflicting overwrite refusal -> missing remote artifact detection. Never deletes objects.
     */
    static SmokeRequestBudgetInterceptor newDefaultLiveBudgetInterceptor() {
        return new SmokeRequestBudgetInterceptor(
                MAX_PUT_OPS,
                MAX_GET_OPS,
                MAX_LIST_OPS,
                MAX_TOTAL_LOGICAL_OPS
        );
    }

    /**
     * Allowlists non-destructive S3 SDK calls ({@link PutObjectRequest}, {@link GetObjectRequest},
     * {@link ListObjectsV2Request}) and enforces per-run logical call ceilings before execution.
     */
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
        private final AtomicInteger forbiddenOperations = new AtomicInteger(0);
        private final List<String> putKeysInOrder = new CopyOnWriteArrayList<>();

        SmokeRequestBudgetInterceptor(
                int maxPutOps,
                int maxGetOps,
                int maxListOps,
                int maxTotalLogicalOps
        ) {
            if (maxPutOps < 0 || maxGetOps < 0 || maxListOps < 0 || maxTotalLogicalOps < 0) {
                throw new IllegalArgumentException("Smoke request budgets cannot be negative.");
            }
            this.maxPutOps = maxPutOps;
            this.maxGetOps = maxGetOps;
            this.maxListOps = maxListOps;
            this.maxTotalLogicalOps = maxTotalLogicalOps;
        }

        @Override
        public void beforeExecution(
                Context.BeforeExecution context,
                ExecutionAttributes executionAttributes
        ) {
            SdkRequest request = context.request();
            if (request instanceof DeleteObjectRequest || request instanceof DeleteObjectsRequest) {
                deleteCalls.incrementAndGet();
                forbiddenOperations.incrementAndGet();
                throw new IllegalStateException(
                        "Forbidden delete S3 operation rejected by non-destructive R2 smoke interceptor: "
                                + request.getClass().getSimpleName()
                );
            }
            if (request instanceof PutObjectRequest putRequest) {
                recordAllowlistedCall("PutObject", putCalls, maxPutOps);
                if (putRequest.key() != null) {
                    putKeysInOrder.add(putRequest.key());
                }
                return;
            }
            if (request instanceof GetObjectRequest) {
                recordAllowlistedCall("GetObject", getCalls, maxGetOps);
                return;
            }
            if (request instanceof ListObjectsV2Request) {
                recordAllowlistedCall("ListObjectsV2", listCalls, maxListOps);
                return;
            }
            forbiddenOperations.incrementAndGet();
            throw new IllegalStateException(
                    "Forbidden S3 operation rejected by R2 smoke allowlist interceptor: "
                            + request.getClass().getSimpleName()
            );
        }

        private synchronized void recordAllowlistedCall(
                String opName,
                AtomicInteger opCounter,
                int opCeiling
        ) {
            int nextOpCount = opCounter.get() + 1;
            int nextTotalCount = totalLogicalCalls.get() + 1;
            if (nextOpCount > opCeiling) {
                throw new IllegalStateException(
                        "R2 smoke " + opName + " logical call budget exceeded (" + nextOpCount + " > " + opCeiling + ")."
                );
            }
            if (nextTotalCount > maxTotalLogicalOps) {
                throw new IllegalStateException(
                        "R2 smoke total logical S3 call budget exceeded (" + nextTotalCount + " > " + maxTotalLogicalOps + ")."
                );
            }
            opCounter.set(nextOpCount);
            totalLogicalCalls.set(nextTotalCount);
        }

        int putCallCount() {
            return putCalls.get();
        }

        int getCallCount() {
            return getCalls.get();
        }

        int listCallCount() {
            return listCalls.get();
        }

        int totalLogicalCallCount() {
            return totalLogicalCalls.get();
        }

        int deleteCallCount() {
            return deleteCalls.get();
        }

        int forbiddenOperationCount() {
            return forbiddenOperations.get();
        }

        List<String> putKeysInOrder() {
            return Collections.unmodifiableList(new ArrayList<>(putKeysInOrder));
        }
    }

    static SmokeExecutionSummary executeNonDestructiveSmokeProtocol(
            R2HlsPackageStorageAdapter adapter,
            String bucketName,
            SmokePackage smokePackage,
            SmokeRequestBudgetInterceptor budgetInterceptor
    ) {
        Objects.requireNonNull(adapter, "adapter cannot be null.");
        Objects.requireNonNull(smokePackage, "smokePackage cannot be null.");
        Objects.requireNonNull(budgetInterceptor, "budgetInterceptor cannot be null.");

        long startNanos = System.nanoTime();
        HlsExpectedArtifactManifest expected = smokePackage.manifest();

        // 1. Initial upload and remote verification
        try (TrackedMemoryStreamSource source = smokePackage.newStreamSource()) {
            HlsUploadedPackageVerification uploadResult = adapter.uploadAndVerifyPackage(
                    new HlsPackageUploadCommand(bucketName, expected, source));
            if (uploadResult.verifiedObjectCount() != EXPECTED_OBJECT_COUNT
                    || uploadResult.verifiedTotalBytes() != expected.totalSizeBytes()
                    || !uploadResult.exactPrefixKeySetMatched()) {
                throw new StorageException("Initial upload verification failed structural assertions.");
            }
        }

        // 2. Explicit remote verification hashing all 7 artifacts via streamed GET
        HlsUploadedPackageVerification fullVerify = adapter.verifyRemotePackage(
                new HlsRemotePackageVerificationCommand(bucketName, expected, true));
        if (fullVerify.integrityProof() != HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING) {
            throw new StorageException("Expected full-segment remote integrity proof.");
        }

        // 3. Repeat identical upload reconciles idempotently via HTTP 412 + SHA-256 without overwriting
        try (TrackedMemoryStreamSource repeatSource = smokePackage.newStreamSource()) {
            HlsUploadedPackageVerification repeatResult = adapter.uploadAndVerifyPackage(
                    new HlsPackageUploadCommand(bucketName, expected, repeatSource));
            if (repeatResult.verifiedObjectCount() != EXPECTED_OBJECT_COUNT) {
                throw new StorageException("Repeat idempotent upload object count mismatch.");
            }
        }

        // 4. Altered payload at existing key must be refused with StorageObjectAlreadyExistsException
        SmokePackage conflictPackage = buildConflictingPlaylistVariant(smokePackage);
        boolean overwriteRefused = false;
        try (TrackedMemoryStreamSource conflictSource = conflictPackage.newStreamSource()) {
            adapter.uploadAndVerifyPackage(new HlsPackageUploadCommand(bucketName, conflictPackage.manifest(), conflictSource));
        } catch (StorageObjectAlreadyExistsException expectedRefusal) {
            overwriteRefused = true;
        }
        if (!overwriteRefused) {
            throw new StorageException("Conflicting upload did not throw StorageObjectAlreadyExistsException.");
        }

        // 5. Missing expected artifact must fail verification closed without deleting anything
        HlsExpectedArtifactManifest missingCheckManifest = buildExpectedManifestWithExtraMissingSegment(smokePackage);
        boolean missingDetected = false;
        try {
            adapter.verifyRemotePackage(new HlsRemotePackageVerificationCommand(bucketName, missingCheckManifest, true));
        } catch (StorageException expectedMissing) {
            String message = expectedMissing.getMessage();
            if (message == null || (!message.contains("Remote object count mismatch")
                    && !message.contains("Missing remote HLS artifact"))) {
                throw new StorageException(
                        "Missing-artifact check threw unexpected StorageException instead of missing-artifact failure: "
                                + message,
                        expectedMissing
                );
            }
            missingDetected = true;
        }
        if (!missingDetected) {
            throw new StorageException("Missing remote artifact check did not fail verification as expected.");
        }

        if (budgetInterceptor.deleteCallCount() != 0 || budgetInterceptor.forbiddenOperationCount() != 0) {
            throw new IllegalStateException(
                    "Non-destructive smoke protocol observed forbidden S3 calls (deletes="
                            + budgetInterceptor.deleteCallCount()
                            + ", forbidden="
                            + budgetInterceptor.forbiddenOperationCount()
                            + ")."
            );
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return new SmokeExecutionSummary(
                bucketName,
                expected.identity().basePrefix(),
                expected.objectCount(),
                expected.totalSizeBytes(),
                overwriteRefused,
                missingDetected,
                budgetInterceptor.putCallCount(),
                budgetInterceptor.getCallCount(),
                budgetInterceptor.listCallCount(),
                budgetInterceptor.totalLogicalCallCount(),
                budgetInterceptor.deleteCallCount(),
                budgetInterceptor.forbiddenOperationCount(),
                elapsedMs
        );
    }

    static final class SmokePackage {
        private final HlsExpectedArtifactManifest manifest;
        private final Map<StorageKey, byte[]> payloadsByKey;

        SmokePackage(HlsExpectedArtifactManifest manifest, Map<StorageKey, byte[]> payloadsByKey) {
            this.manifest = manifest;
            this.payloadsByKey = Collections.unmodifiableMap(new LinkedHashMap<>(payloadsByKey));
        }

        HlsExpectedArtifactManifest manifest() {
            return manifest;
        }

        Map<StorageKey, byte[]> payloadsByKey() {
            return payloadsByKey;
        }

        TrackedMemoryStreamSource newStreamSource() {
            return new TrackedMemoryStreamSource(payloadsByKey);
        }
    }

    static final class TrackedMemoryStreamSource implements HlsArtifactStreamSource {
        private final Map<StorageKey, byte[]> payloadsByKey;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger scopeOpenCount = new AtomicInteger(0);
        private final AtomicInteger scopeCloseCount = new AtomicInteger(0);
        private final AtomicInteger openedStreams = new AtomicInteger(0);
        private final AtomicInteger closedStreams = new AtomicInteger(0);

        TrackedMemoryStreamSource(Map<StorageKey, byte[]> payloadsByKey) {
            this.payloadsByKey = payloadsByKey;
        }

        @Override
        public ActiveUploadScope openUploadScope() {
            if (closed.get()) {
                throw new IllegalStateException("Synthetic smoke source already closed.");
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
                throw new IllegalStateException("Cannot stream after smoke source closure: " + objectKey.value());
            }
            byte[] bytes = payloadsByKey.get(objectKey);
            if (bytes == null) {
                throw new IOException("Missing synthetic smoke artifact: " + objectKey.value());
            }
            openedStreams.incrementAndGet();
            return new ByteArrayInputStream(bytes) {
                private boolean streamClosed = false;

                @Override
                public void close() throws IOException {
                    if (!streamClosed) {
                        streamClosed = true;
                        closedStreams.incrementAndGet();
                    }
                    super.close();
                }
            };
        }

        @Override
        public <T> T withArtifactStream(StorageKey objectKey, ArtifactStreamReader<T> reader) throws IOException {
            byte[] bytes = payloadsByKey.get(objectKey);
            if (bytes == null) {
                throw new IOException("Missing synthetic smoke artifact: " + objectKey.value());
            }
            try (InputStream in = openArtifactStream(objectKey)) {
                return reader.read(in, bytes.length);
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }

        boolean isClosed() {
            return closed.get();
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
}
