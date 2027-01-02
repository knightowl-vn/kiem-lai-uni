package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort.HlsStorageCapabilityProbeResult;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;

/**
 * Cloudflare R2 implementation of {@link HlsPackageArtifactStoragePort} using AWS SDK v2 S3 API (MS-08 HLS-2B2B).
 *
 * <p><strong>Key Architecture & Security Rules:</strong>
 * <ul>
 *   <li>Dormant by default (activated only when {@code media.hls.storage.r2.enabled=true}).</li>
 *   <li>Provider ID strictly {@code r2-hls}.</li>
 *   <li>CREATE-ONLY artifact PUTs enforcing {@code If-None-Match: *}.</li>
 *   <li>Lifecycle-pinned streaming via {@link HlsArtifactStreamSource#openArtifactStream(StorageKey)}.</li>
 *   <li>Zero whole-file byte-array buffering; constant 8KB streaming digest memory with guaranteed stream closure.</li>
 *   <li>Strict three-stage upload order: (1) Inits + media segments, (2) Media playlists, (3) {@code master.m3u8} last.</li>
 *   <li>Worker-queue bounded execution with confirmed physical thread termination before upload scope release.</li>
 *   <li>Mutual exclusion between upload/verification/purge on the same package attempt within the process.</li>
 *   <li>Fail-closed package-scoped prefix purge with batching, partial failure protection, and empty confirmation.</li>
 * </ul>
 *
 * <p><strong>Coordination Boundary Notice:</strong>
 * In-process mutual exclusion guarantees that upload, verification, and purge operations on the same
 * package attempt do not race within this JVM. Cross-process mutual exclusion across multiple instances
 * is enforced by HLS-1 database lease fencing and uniqueness constraints.
 */
public class R2HlsBucketClient implements AutoCloseable {

    private static final int DIGEST_BUFFER_SIZE = 8192;

    private enum PackageOperationType {
        UPLOAD_AND_VERIFY,
        VERIFY_REMOTE
    }

    private record ArtifactEntry(
            String relativePath,
            StorageKey objectKey,
            long sizeBytes,
            ContentHash sha256,
            HlsArtifactType artifactType,
            MimeType contentType
    ) {
        static ArtifactEntry fromTyped(HlsTypedArtifactDescriptor d) {
            return new ArtifactEntry(
                    d.relativePath(), d.objectKey(), d.sizeBytes(), d.sha256(), d.artifactType(), d.contentType()
            );
        }
    }

    private record RawVerificationStats(
            HlsRemoteIntegrityProof integrityProof,
            int manifestAndInitCount,
            ContentHash observedEntryManifestSha,
            long remoteTotalBytes,
            int remoteObjectCount,
            Instant verifiedAt
    ) {
    }

    private final R2HlsBucketConfig properties;
    private final S3Client s3Client;
    private final boolean ownsS3Client;
    private final ExecutorService uploadExecutor;
    private final boolean ownsExecutor;
    private final LongSupplier nanoTimeSupplier;
    private final String defaultUploadCacheControl;
    private final ConcurrentMap<StorageKey, PackageOperationType> activePackageOperations = new ConcurrentHashMap<>();
    private final AtomicBoolean isClosed = new AtomicBoolean(false);
    private final AtomicBoolean s3ClientClosed = new AtomicBoolean(false);
    private final ReentrantReadWriteLock admissionLock = new ReentrantReadWriteLock();

    public R2HlsBucketClient(R2HlsBucketConfig properties) {
        this(
                Objects.requireNonNull(properties, "R2HlsBucketConfig cannot be null."),
                createS3Client(properties),
                true,
                createUploadExecutor(properties),
                true,
                System::nanoTime,
                null
        );
    }

    public R2HlsBucketClient(R2HlsBucketConfig properties, String defaultUploadCacheControl) {
        this(
                Objects.requireNonNull(properties, "R2HlsBucketConfig cannot be null."),
                createS3Client(properties),
                true,
                createUploadExecutor(properties),
                true,
                System::nanoTime,
                defaultUploadCacheControl
        );
    }

    public R2HlsBucketClient(R2HlsBucketConfig properties, S3Client s3Client) {
        this(
                Objects.requireNonNull(properties, "R2HlsBucketConfig cannot be null."),
                Objects.requireNonNull(s3Client, "S3Client cannot be null."),
                false,
                createUploadExecutor(properties),
                true,
                System::nanoTime,
                null
        );
    }

    public R2HlsBucketClient(
            R2HlsBucketConfig properties,
            S3Client s3Client,
            String defaultUploadCacheControl
    ) {
        this(
                Objects.requireNonNull(properties, "R2HlsBucketConfig cannot be null."),
                Objects.requireNonNull(s3Client, "S3Client cannot be null."),
                false,
                createUploadExecutor(properties),
                true,
                System::nanoTime,
                defaultUploadCacheControl
        );
    }

    public R2HlsBucketClient(
            R2HlsBucketConfig properties,
            S3Client s3Client,
            ExecutorService uploadExecutor
    ) {
        this(
                Objects.requireNonNull(properties, "R2HlsBucketConfig cannot be null."),
                Objects.requireNonNull(s3Client, "S3Client cannot be null."),
                false,
                Objects.requireNonNull(uploadExecutor, "uploadExecutor cannot be null."),
                false,
                System::nanoTime,
                null
        );
    }

    R2HlsBucketClient(
            R2HlsBucketConfig properties,
            S3Client s3Client,
            boolean ownsS3Client,
            ExecutorService uploadExecutor,
            boolean ownsExecutor
    ) {
        this(properties, s3Client, ownsS3Client, uploadExecutor, ownsExecutor, System::nanoTime, null);
    }

    R2HlsBucketClient(
            R2HlsBucketConfig properties,
            S3Client s3Client,
            boolean ownsS3Client,
            ExecutorService uploadExecutor,
            boolean ownsExecutor,
            LongSupplier nanoTimeSupplier
    ) {
        this(properties, s3Client, ownsS3Client, uploadExecutor, ownsExecutor, nanoTimeSupplier, null);
    }

    R2HlsBucketClient(
            R2HlsBucketConfig properties,
            S3Client s3Client,
            boolean ownsS3Client,
            ExecutorService uploadExecutor,
            boolean ownsExecutor,
            LongSupplier nanoTimeSupplier,
            String defaultUploadCacheControl
    ) {
        this.properties = properties;
        this.s3Client = s3Client;
        this.ownsS3Client = ownsS3Client;
        this.uploadExecutor = uploadExecutor;
        this.ownsExecutor = ownsExecutor;
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.defaultUploadCacheControl = normalizeOptionalCacheControl(defaultUploadCacheControl);
    }

    private static String normalizeOptionalCacheControl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Cache-Control header must not contain CR/LF characters.");
        }
        return trimmed;
    }

    public StorageProviderId providerId() {
        return HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;
    }

    public String configuredBucket() {
        return properties.bucket();
    }

    public HlsTypedPackageVerification uploadTypedPackage(HlsTypedPackageUploadCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                command.bucketName(),
                properties.bucket()
        );
        HlsTypedPackageManifest manifest = command.expectedManifest();
        HlsTypedPackageIdentity identity = manifest.identity();
        HlsPackageKeyValidator.validateRequiredProvider(identity.providerId());
        HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(identity.packageMode(), identity.basePrefix());

        StorageKey basePrefix = identity.basePrefix();
        HlsPhysicalUploadLifecycleObserver.PhysicalUploadHandle physicalUploadHandle =
                command.physicalUploadObserver().onUploadStarted();
        PackageUploadLifecycleCoordinator coordinator = null;
        boolean basePrefixAdmitted = false;
        try {
            admitPackageOperation(basePrefix, PackageOperationType.UPLOAD_AND_VERIFY);
            basePrefixAdmitted = true;
            HlsArtifactStreamSource.ActiveUploadScope scope = command.artifactSource().openUploadScope();
            coordinator = new PackageUploadLifecycleCoordinator(
                    basePrefix,
                    scope,
                    activePackageOperations,
                    () -> {
                        try {
                            physicalUploadHandle.close();
                        } finally {
                            tryCloseS3ClientIfShutdownAndDrained();
                        }
                    }
            );

            if (coordinator.scope().isCloseRequested()) {
                throw new IllegalStateException("Artifact stream source closure requested before upload start.");
            }

            uploadStage(
                    trustedBucket,
                    manifest.stage1BinaryArtifacts().stream().map(ArtifactEntry::fromTyped).toList(),
                    command.artifactSource(),
                    coordinator
            );
            uploadStage(
                    trustedBucket,
                    manifest.stage2MediaPlaylists().stream().map(ArtifactEntry::fromTyped).toList(),
                    command.artifactSource(),
                    coordinator
            );
            if (manifest.stage3MasterManifest().isPresent()) {
                uploadArtifact(
                        trustedBucket,
                        ArtifactEntry.fromTyped(manifest.stage3MasterManifest().get()),
                        command.artifactSource(),
                        coordinator.scope()
                );
            }

            coordinator.closeScopeOnly();
            boolean requireFullIntegrity = properties.requireFullSegmentIntegrityVerification();
            return verifyTypedRemoteInternal(trustedBucket, manifest, requireFullIntegrity);
        } catch (Throwable t) {
            if (coordinator != null && coordinator.activeWorkerCount() > 0) {
                coordinator.detachOwnership();
            }
            throw t;
        } finally {
            if (coordinator == null) {
                try {
                    if (basePrefixAdmitted) {
                        releasePackageOperation(basePrefix, PackageOperationType.UPLOAD_AND_VERIFY);
                    }
                } finally {
                    physicalUploadHandle.close();
                }
            } else if (!coordinator.isDetached()) {
                coordinator.safeCleanup();
            }
        }
    }

    public HlsTypedPackageVerification verifyTypedRemotePackage(HlsTypedRemoteVerificationCommand command) {
        return verifyTypedRemotePackage(command, () -> false);
    }

    public HlsTypedPackageVerification verifyTypedRemotePackage(
            HlsTypedRemoteVerificationCommand command,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(command, "command cannot be null.");
        BooleanSupplier effectiveAbort = abortCheck != null ? abortCheck : () -> false;
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                command.bucketName(),
                properties.bucket()
        );
        HlsTypedPackageManifest manifest = command.expectedManifest();
        HlsTypedPackageIdentity identity = manifest.identity();
        HlsPackageKeyValidator.validateRequiredProvider(identity.providerId());
        HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(identity.packageMode(), identity.basePrefix());

        StorageKey basePrefix = identity.basePrefix();
        admitPackageOperation(basePrefix, PackageOperationType.VERIFY_REMOTE);
        try {
            return verifyTypedRemoteInternal(trustedBucket, manifest, command.digestAllSegmentsViaGet(), effectiveAbort);
        } finally {
            releasePackageOperation(basePrefix, PackageOperationType.VERIFY_REMOTE);
        }
    }

    public void putImmutableObjectBytes(
            StorageKey objectKey,
            byte[] contentBytes,
            MimeType contentType,
            String cacheControl
    ) {
        Objects.requireNonNull(objectKey, "objectKey cannot be null.");
        Objects.requireNonNull(contentBytes, "contentBytes cannot be null.");
        Objects.requireNonNull(contentType, "contentType cannot be null.");
        if (contentBytes.length == 0 || contentBytes.length > properties.maxArtifactSizeBytes()) {
            throw new StorageException("Public text artifact size out of bounds: " + contentBytes.length);
        }
        ContentHash expectedSha = sha256Bytes(contentBytes);
        ArtifactEntry descriptor = new ArtifactEntry(
                objectKey.value(),
                objectKey,
                contentBytes.length,
                expectedSha,
                HlsArtifactType.MASTER_MANIFEST,
                contentType
        );
        PutObjectRequest.Builder builder = PutObjectRequest.builder()
                .bucket(properties.bucket())
                .key(objectKey.value())
                .ifNoneMatch("*")
                .contentType(contentType.value())
                .contentLength((long) contentBytes.length);
        if (cacheControl != null && !cacheControl.isBlank()) {
            builder.cacheControl(cacheControl.trim());
        }
        try {
            s3Client.putObject(builder.build(), RequestBody.fromBytes(contentBytes));
        } catch (S3Exception e) {
            if (e.statusCode() == 412 || "PreconditionFailed".equalsIgnoreCase(e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null)) {
                reconcilePreexistingObject(properties.bucket(), descriptor);
                return;
            }
            throw translateS3Exception("Failed uploading immutable public artifact " + objectKey.value(), e);
        } catch (SdkClientException e) {
            if (reconcileAmbiguousCompletion(properties.bucket(), descriptor)) {
                return;
            }
            throw new StorageException("Failed uploading immutable public artifact " + objectKey.value() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Uploads one individually verified immutable HLS artifact from a local scratch file using
     * create-only {@code If-None-Match: *} semantics, destination cache control, bounded retries,
     * and 412 / ambiguous-completion SHA-256 reconciliation (CP06-D bounded concurrent spool upload).
     */
    public void putImmutableTypedArtifactFromFile(
            String bucketName,
            HlsTypedArtifactDescriptor descriptor,
            Path localFilePath,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(descriptor, "descriptor cannot be null.");
        Objects.requireNonNull(localFilePath, "localFilePath cannot be null.");
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                bucketName,
                properties.bucket()
        );
        if (isClosed.get()) {
            throw new StorageException("Cannot upload spool artifact: R2 storage adapter is closed.");
        }
        if (Files.isSymbolicLink(localFilePath) || !Files.isRegularFile(localFilePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new StorageException("Spool artifact is missing or unsafe: " + localFilePath.getFileName());
        }
        long actualSize;
        try {
            actualSize = Files.size(localFilePath);
        } catch (IOException e) {
            throw new StorageException("Unable to inspect spool artifact size for " + descriptor.objectKey().value(), e);
        }
        if (actualSize != descriptor.sizeBytes() || actualSize <= 0L || actualSize > properties.maxArtifactSizeBytes()) {
            throw new StorageException(
                    "Spool artifact size mismatch or out of bounds for " + descriptor.objectKey().value()
                            + ": expected=" + descriptor.sizeBytes() + ", actual=" + actualSize
            );
        }
        BooleanSupplier effectiveAbort = abortCheck != null
                ? () -> isClosed.get() || Thread.currentThread().isInterrupted() || abortCheck.getAsBoolean()
                : () -> isClosed.get() || Thread.currentThread().isInterrupted();

        PutObjectRequest.Builder putBuilder = PutObjectRequest.builder()
                .bucket(trustedBucket)
                .key(descriptor.objectKey().value())
                .ifNoneMatch("*")
                .contentType(descriptor.contentType().value())
                .contentLength(descriptor.sizeBytes());
        if (defaultUploadCacheControl != null) {
            putBuilder.cacheControl(defaultUploadCacheControl);
        }
        PutObjectRequest putRequest = putBuilder.build();
        ContentStreamProvider streamProvider = () -> {
            try {
                if (effectiveAbort.getAsBoolean()) {
                    throw new IOException("Upload aborted before opening local spool file: " + descriptor.objectKey().value());
                }
                return Files.newInputStream(localFilePath, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed opening spool artifact stream for " + descriptor.objectKey().value(), e);
            }
        };
        RequestBody requestBody = RequestBody.fromContentProvider(
                streamProvider,
                descriptor.sizeBytes(),
                descriptor.contentType().value()
        );
        executeCreateOnlyPutWithRetry(
                trustedBucket,
                putRequest,
                requestBody,
                ArtifactEntry.fromTyped(descriptor),
                effectiveAbort
        );
    }

    /**
     * Uploads a single immutable video rendition to its canonical rendition prefix
     * ({@code hls/r/<token>/} or {@code objects/hls/renditions/.../}) using create-only
     * {@code If-None-Match: *} semantics (Stage 1 binary init/segments first, Stage 2
     * {@code playlist.m3u8} last), followed by immediate bounded remote verification.
     */
    public HlsRenditionUploadResult uploadImmutableRendition(HlsRenditionUploadCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                command.bucketName(),
                properties.bucket()
        );
        StorageKey prefix = command.renditionPrefix();
        admitPackageOperation(prefix, PackageOperationType.UPLOAD_AND_VERIFY);
        try {
            BooleanSupplier effectiveAbort = () ->
                    isClosed.get() || Thread.currentThread().isInterrupted() || command.abortCheck().getAsBoolean();

            List<RenditionObjectToUpload> binaries = new ArrayList<>();
            RenditionObjectToUpload playlistObj = null;
            for (RenditionObjectToUpload obj : command.objects()) {
                StorageKey canonicalKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, obj.relativePath());
                if (!canonicalKey.equals(obj.objectKey())) {
                    throw new IllegalArgumentException(
                            "Rendition objectKey mismatch: expected='" + canonicalKey.value()
                                    + "', supplied='" + obj.objectKey().value() + "'."
                    );
                }
                if ("playlist.m3u8".equals(obj.relativePath())) {
                    playlistObj = obj;
                } else {
                    binaries.add(obj);
                }
            }
            if (playlistObj == null) {
                throw new IllegalArgumentException("Rendition upload command missing playlist.m3u8.");
            }

            // F-09: Pre-list existing remote objects under this immutable rendition prefix so partial-upload
            // retries skip objects already present with verified size + single-part MD5 ETag (never trusting
            // size alone), and upload remaining binary objects concurrently up to maxConcurrentUploads.
            Map<String, PreexistingRemoteObject> preexistingByRel = preListExistingRenditionObjects(
                    trustedBucket, prefix, effectiveAbort
            );
            AtomicInteger putCount = new AtomicInteger(0);
            int concurrency = Math.max(1, properties.maxConcurrentUploads());

            if (concurrency <= 1 || binaries.size() <= 1) {
                for (RenditionObjectToUpload bin : binaries) {
                    if (effectiveAbort.getAsBoolean()) {
                        throw new IllegalStateException("Rendition upload aborted by cancellation or lease loss.");
                    }
                    if (!canSafelyReusePreexistingRemoteObject(bin, preexistingByRel.get(bin.relativePath()))) {
                        uploadSingleRenditionFileCreateOnly(trustedBucket, bin, effectiveAbort);
                        putCount.incrementAndGet();
                    }
                    command.onObjectUploaded().accept(bin.relativePath(), bin.sizeBytes());
                }
            } else {
                Semaphore inFlightLimit = new Semaphore(concurrency);
                AtomicBoolean batchFailed = new AtomicBoolean(false);
                BooleanSupplier batchAbort = () -> batchFailed.get() || effectiveAbort.getAsBoolean();
                List<Future<?>> futures = new ArrayList<>(binaries.size());
                for (RenditionObjectToUpload bin : binaries) {
                    try {
                        inFlightLimit.acquire();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        batchFailed.set(true);
                        throw new StorageException("Interrupted waiting for upload concurrency slot.", ie);
                    }
                    if (batchAbort.getAsBoolean()) {
                        inFlightLimit.release();
                        break;
                    }
                    futures.add(uploadExecutor.submit(() -> {
                        try {
                            if (batchAbort.getAsBoolean()) {
                                return;
                            }
                            if (!canSafelyReusePreexistingRemoteObject(bin, preexistingByRel.get(bin.relativePath()))) {
                                uploadSingleRenditionFileCreateOnly(trustedBucket, bin, batchAbort);
                                putCount.incrementAndGet();
                            }
                            synchronized (command.onObjectUploaded()) {
                                command.onObjectUploaded().accept(bin.relativePath(), bin.sizeBytes());
                            }
                        } catch (Throwable ex) {
                            batchFailed.set(true);
                            throw ex;
                        } finally {
                            inFlightLimit.release();
                        }
                    }));
                }
                Throwable firstFailure = null;
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (ExecutionException ee) {
                        if (firstFailure == null) {
                            firstFailure = ee.getCause() != null ? ee.getCause() : ee;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        if (firstFailure == null) {
                            firstFailure = new StorageException("Interrupted waiting for concurrent rendition upload.", ie);
                        }
                    }
                }
                if (firstFailure != null) {
                    if (firstFailure instanceof RuntimeException re) {
                        throw re;
                    }
                    if (firstFailure instanceof Error err) {
                        throw err;
                    }
                    throw new StorageException("Concurrent rendition upload failed: " + firstFailure.getMessage(), firstFailure);
                }
                if (effectiveAbort.getAsBoolean()) {
                    throw new IllegalStateException("Rendition upload aborted by cancellation or lease loss.");
                }
            }

            // Stage 2: Always upload playlist.m3u8 STRICTLY LAST after all binary init/media segments succeed.
            if (!canSafelyReusePreexistingRemoteObject(playlistObj, preexistingByRel.get(playlistObj.relativePath()))) {
                uploadSingleRenditionFileCreateOnly(trustedBucket, playlistObj, effectiveAbort);
                putCount.incrementAndGet();
            }
            command.onObjectUploaded().accept(playlistObj.relativePath(), playlistObj.sizeBytes());

            HlsRemoteRenditionInspection inspection = inspectRemoteRenditionInternal(
                    trustedBucket,
                    new HlsRemoteRenditionInspectionCommand(
                            command.destination(),
                            trustedBucket,
                            prefix,
                            command.playlistKey(),
                            command.initSegmentKey(),
                            command.expectedInventory(),
                            properties.requireFullSegmentIntegrityVerification(),
                            (properties.maxVerificationCount() / 100) + 20,
                            properties.maxVerificationCount(),
                            properties.totalAttemptTimeout(),
                            effectiveAbort
                    )
            );
            if (inspection.status() != RemoteInspectionStatus.COMPLETE_MATCH
                    || !inspection.playlistVerifiedPresent()
                    || !inspection.allSegmentsVerifiedPresent()
                    || !inspection.immutableContentIntegrityVerified()) {
                throw new StorageException(
                        "Post-upload immutable rendition remote verification failed for " + prefix.value()
                                + " (status=" + inspection.status() + "): " + inspection.diagnosticDetail()
                );
            }
            return new HlsRenditionUploadResult(
                    prefix,
                    inspection.observedPlaylistSha256(),
                    inspection.observedInitSegmentSha256(),
                    command.expectedInventory().canonicalInventoryDigest(),
                    inspection.observedObjectCount(),
                    inspection.observedTotalBytes(),
                    putCount.get(),
                    inspection.listRequestCount() + (preexistingByRel.isEmpty() ? 1 : 1),
                    inspection.getRequestCount(),
                    inspection.verifiedAt()
            );
        } finally {
            releasePackageOperation(prefix, PackageOperationType.UPLOAD_AND_VERIFY);
        }
    }

    private record PreexistingRemoteObject(long sizeBytes, String unquotedETag) {
    }

    private Map<String, PreexistingRemoteObject> preListExistingRenditionObjects(
            String trustedBucket,
            StorageKey prefix,
            BooleanSupplier abortCheck
    ) {
        Map<String, PreexistingRemoteObject> existing = new HashMap<>();
        String continuationToken = null;
        Set<String> seenTokens = new HashSet<>();
        int maxPages = Math.max(20, (properties.maxVerificationCount() / 100) + 20);
        int pages = 0;
        String prefixStr = prefix.value();
        do {
            if (abortCheck.getAsBoolean()) {
                throw new IllegalStateException("Rendition pre-list aborted by cancellation or lease loss.");
            }
            pages++;
            if (pages > maxPages) {
                return Map.of();
            }
            ListObjectsV2Response resp;
            try {
                resp = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(trustedBucket)
                        .prefix(prefixStr)
                        .continuationToken(continuationToken)
                        .build());
            } catch (S3Exception s3Ex) {
                if (HlsStorageAuthorizationException.isAuthorizationOrConfigError(
                        s3Ex.statusCode(),
                        s3Ex.awsErrorDetails() != null ? s3Ex.awsErrorDetails().errorCode() : null,
                        s3Ex.getMessage())) {
                    throw translateS3ExceptionForKey(
                            "Remote ListObjectsV2 authorization/config failure before rendition upload for " + prefixStr,
                            "ListObjectsV2",
                            prefixStr,
                            s3Ex
                    );
                }
                // Non-auth listing failure falls back cleanly to create-only PUT path.
                return Map.of();
            } catch (Exception ex) {
                return Map.of();
            }
            if (resp != null && resp.contents() != null) {
                for (S3Object obj : resp.contents()) {
                    if (obj == null || obj.key() == null || !obj.key().startsWith(prefixStr)) {
                        continue;
                    }
                    String rel = obj.key().substring(prefixStr.length());
                    long sz = obj.size() != null ? obj.size() : -1L;
                    String etag = normalizeETag(obj.eTag());
                    existing.put(rel, new PreexistingRemoteObject(sz, etag));
                }
            }
            continuationToken = (resp != null && Boolean.TRUE.equals(resp.isTruncated()))
                    ? resp.nextContinuationToken()
                    : null;
            if (continuationToken != null && !seenTokens.add(continuationToken)) {
                break;
            }
        } while (continuationToken != null);
        return existing;
    }

    private static boolean canSafelyReusePreexistingRemoteObject(
            RenditionObjectToUpload localObj,
            PreexistingRemoteObject remote
    ) {
        if (remote == null || remote.sizeBytes() != localObj.sizeBytes()) {
            return false;
        }
        String etag = remote.unquotedETag();
        // Only trust single-part MD5 ETag (exact 32 hex chars, no '-' multipart suffix).
        if (etag == null || etag.length() != 32 || !etag.matches("^[0-9a-f]{32}$")) {
            return false;
        }
        try {
            String localMd5 = computeFileMd5Hex(localObj.localFilePath(), localObj.sizeBytes());
            return etag.equalsIgnoreCase(localMd5);
        } catch (IOException ex) {
            return false;
        }
    }

    private static String normalizeETag(String rawETag) {
        if (rawETag == null || rawETag.isBlank()) {
            return null;
        }
        String trimmed = rawETag.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String computeFileMd5Hex(Path path, long expectedSize) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe local file for MD5 check: " + path);
        }
        if (Files.size(path) != expectedSize) {
            throw new IOException("Local file size changed during MD5 check: " + path);
        }
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    md5.update(buf, 0, read);
                }
            }
            return HexFormat.of().formatHex(md5.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
    }

    private void uploadSingleRenditionFileCreateOnly(
            String trustedBucket,
            RenditionObjectToUpload obj,
            BooleanSupplier abortCheck
    ) {
        Path localPath = obj.localFilePath();
        if (Files.isSymbolicLink(localPath) || !Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new StorageException("Rendition local file missing or unsafe: " + obj.relativePath());
        }
        long actualSize;
        try {
            actualSize = Files.size(localPath);
        } catch (IOException e) {
            throw new StorageException("Failed inspecting rendition file size: " + obj.relativePath(), e);
        }
        if (actualSize != obj.sizeBytes() || actualSize <= 0L || actualSize > properties.maxArtifactSizeBytes()) {
            throw new StorageException(
                    "Rendition file size mismatch for " + obj.relativePath()
                            + ": expected=" + obj.sizeBytes() + ", actual=" + actualSize
            );
        }
        PutObjectRequest.Builder builder = PutObjectRequest.builder()
                .bucket(trustedBucket)
                .key(obj.objectKey().value())
                .ifNoneMatch("*")
                .contentType(obj.contentType().value())
                .contentLength(obj.sizeBytes());
        if (defaultUploadCacheControl != null) {
            builder.cacheControl(defaultUploadCacheControl);
        }
        ContentStreamProvider streamProvider = () -> {
            try {
                if (abortCheck.getAsBoolean()) {
                    throw new IOException("Upload aborted before reading rendition file: " + obj.relativePath());
                }
                return Files.newInputStream(localPath, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed opening rendition stream for " + obj.relativePath(), e);
            }
        };
        executeCreateOnlyPutWithRetry(
                trustedBucket,
                builder.build(),
                RequestBody.fromContentProvider(streamProvider, obj.sizeBytes(), obj.contentType().value()),
                new ArtifactEntry(obj.relativePath(), obj.objectKey(), obj.sizeBytes(), obj.sha256(), obj.artifactType(), obj.contentType()),
                abortCheck
        );
    }

    /**
     * Bounded remote inspection of an immutable rendition prefix for {@code RemoteVerificationReceipt}
     * production. Lists keys with pagination limits, verifies exact 1:1 key and byte-size parity
     * against {@code expectedInventory}, and computes streamed SHA-256 on {@code playlist.m3u8}
     * and {@code init*.mp4} (never trusting S3/R2 ETag as a content hash).
     */
    public HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                command.bucketName(),
                properties.bucket()
        );
        StorageKey prefix = command.renditionPrefix();
        admitPackageOperation(prefix, PackageOperationType.VERIFY_REMOTE);
        try {
            return inspectRemoteRenditionInternal(trustedBucket, command);
        } finally {
            releasePackageOperation(prefix, PackageOperationType.VERIFY_REMOTE);
        }
    }

    private HlsRemoteRenditionInspection inspectRemoteRenditionInternal(
            String trustedBucket,
            HlsRemoteRenditionInspectionCommand command
    ) {
        String prefix = command.renditionPrefix().value();
        HlsRenditionObjectInventory inventory = command.expectedInventory();
        BooleanSupplier abortCheck = () ->
                isClosed.get() || Thread.currentThread().isInterrupted() || command.abortCheck().getAsBoolean();

        Map<String, Long> remoteSizesByRel = new HashMap<>();
        List<String> unexpectedKeys = new ArrayList<>();
        long remoteTotalBytes = 0L;
        String continuationToken = null;
        Set<String> seenTokens = new HashSet<>();
        int listCalls = 0;
        int getCalls = 0;
        long startNanos = nanoTimeSupplier.getAsLong();
        long timeoutNanos = command.timeout().toNanos();

        do {
            if (abortCheck.getAsBoolean()) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote rendition inspection aborted by lease/cancellation check."
                );
            }
            listCalls++;
            if (listCalls > command.maxListPages() || nanoTimeSupplier.getAsLong() - startNanos > timeoutNanos) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote rendition listing exceeded bounded page or timeout limits."
                );
            }
            ListObjectsV2Response listResp;
            try {
                listResp = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(trustedBucket)
                        .prefix(prefix)
                        .continuationToken(continuationToken)
                        .build());
            } catch (S3Exception s3Ex) {
                if (HlsStorageAuthorizationException.isAuthorizationOrConfigError(
                        s3Ex.statusCode(),
                        s3Ex.awsErrorDetails() != null ? s3Ex.awsErrorDetails().errorCode() : null,
                        s3Ex.getMessage())) {
                    throw translateS3ExceptionForKey(
                            "Remote ListObjectsV2 authorization/config failure for " + prefix,
                            "ListObjectsV2",
                            prefix,
                            s3Ex
                    );
                }
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote ListObjectsV2 failed: " + s3Ex.getMessage()
                );
            } catch (Exception ex) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote ListObjectsV2 failed: " + ex.getMessage()
                );
            }
            if (listResp.isTruncated() && listResp.contents().isEmpty()) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "S3 ListObjectsV2 returned truncated empty page."
                );
            }
            for (S3Object obj : listResp.contents()) {
                String key = obj.key();
                if (key == null || !key.startsWith(prefix)) {
                    unexpectedKeys.add(String.valueOf(key));
                    continue;
                }
                String rel = key.substring(prefix.length());
                if (!HlsRenditionObjectInventory.isSafeFlatRenditionFilename(rel)
                        || inventory.sha256ForRelativePath(rel).isEmpty()) {
                    unexpectedKeys.add(key);
                } else {
                    remoteSizesByRel.put(rel, obj.size());
                    remoteTotalBytes = Math.addExact(remoteTotalBytes, obj.size());
                }
                if (remoteSizesByRel.size() + unexpectedKeys.size() > command.maxKeys()) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.UNEXPECTED_EXTRA_OBJECTS,
                            command.renditionPrefix(),
                            remoteSizesByRel.size(),
                            remoteTotalBytes,
                            false,
                            false,
                            false,
                            null,
                            null,
                            List.of(),
                            unexpectedKeys,
                            List.of(),
                            listCalls,
                            getCalls,
                            Instant.now(),
                            "Remote object count exceeded maxKeys bound (" + command.maxKeys() + ")."
                    );
                }
            }
            if (listResp.isTruncated()) {
                continuationToken = listResp.nextContinuationToken();
                if (continuationToken == null || continuationToken.isBlank() || !seenTokens.add(continuationToken)) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                            command.renditionPrefix(),
                            remoteSizesByRel.size(),
                            remoteTotalBytes,
                            false,
                            false,
                            false,
                            null,
                            null,
                            List.of(),
                            unexpectedKeys,
                            List.of(),
                            listCalls,
                            getCalls,
                            Instant.now(),
                            "Non-advancing or blank continuation token in ListObjectsV2."
                    );
                }
            } else {
                continuationToken = null;
            }
        } while (continuationToken != null);

        List<String> missingRels = new ArrayList<>();
        List<String> sizeMismatchedRels = new ArrayList<>();
        boolean playlistPresent = false;
        boolean allSegmentsPresent = true;
        for (HlsRenditionObjectInventory.Entry expected : inventory.entries()) {
            Long observedSize = remoteSizesByRel.get(expected.relativePath());
            if (observedSize == null) {
                missingRels.add(expected.relativePath());
                if (!"playlist.m3u8".equals(expected.relativePath())) {
                    allSegmentsPresent = false;
                }
            } else {
                if ("playlist.m3u8".equals(expected.relativePath())) {
                    playlistPresent = true;
                }
                if (observedSize != expected.sizeBytes()) {
                    sizeMismatchedRels.add(expected.relativePath());
                }
            }
        }

        if (!missingRels.isEmpty()) {
            return new HlsRemoteRenditionInspection(
                    RemoteInspectionStatus.MISSING_OBJECTS,
                    command.renditionPrefix(),
                    remoteSizesByRel.size(),
                    remoteTotalBytes,
                    playlistPresent,
                    allSegmentsPresent,
                    false,
                    null,
                    null,
                    missingRels,
                    unexpectedKeys,
                    sizeMismatchedRels,
                    listCalls,
                    getCalls,
                    Instant.now(),
                    "Missing " + missingRels.size() + " expected rendition object(s) under " + prefix
            );
        }
        if (!unexpectedKeys.isEmpty()) {
            return new HlsRemoteRenditionInspection(
                    RemoteInspectionStatus.UNEXPECTED_EXTRA_OBJECTS,
                    command.renditionPrefix(),
                    remoteSizesByRel.size(),
                    remoteTotalBytes,
                    playlistPresent,
                    allSegmentsPresent,
                    false,
                    null,
                    null,
                    List.of(),
                    unexpectedKeys,
                    sizeMismatchedRels,
                    listCalls,
                    getCalls,
                    Instant.now(),
                    "Found " + unexpectedKeys.size() + " unexpected remote object(s) under " + prefix
            );
        }
        if (!sizeMismatchedRels.isEmpty() || remoteTotalBytes != inventory.totalSizeBytes()) {
            return new HlsRemoteRenditionInspection(
                    RemoteInspectionStatus.SIZE_MISMATCH,
                    command.renditionPrefix(),
                    remoteSizesByRel.size(),
                    remoteTotalBytes,
                    playlistPresent,
                    allSegmentsPresent,
                    false,
                    null,
                    null,
                    List.of(),
                    List.of(),
                    sizeMismatchedRels,
                    listCalls,
                    getCalls,
                    Instant.now(),
                    "Observed remote object size(s) diverge from authoritative rendition inventory."
            );
        }

        // Bounded streamed SHA-256 verification of playlist.m3u8 and init*.mp4 (never trusts ETag)
        String initRel = command.initSegmentKey().value().substring(prefix.length());
        ContentHash observedPlaylistSha = null;
        ContentHash observedInitSha = null;

        for (HlsRenditionObjectInventory.Entry expected : inventory.entries()) {
            boolean isPlaylist = "playlist.m3u8".equals(expected.relativePath());
            boolean isInit = initRel.equals(expected.relativePath());
            if (!isPlaylist && !isInit && !command.verifyAllSegmentsViaGet()) {
                continue;
            }
            if (abortCheck.getAsBoolean() || nanoTimeSupplier.getAsLong() - startNanos > timeoutNanos) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        playlistPresent,
                        allSegmentsPresent,
                        false,
                        observedPlaylistSha,
                        observedInitSha,
                        List.of(),
                        List.of(),
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote GET digest verification aborted or timed out."
                );
            }
            String fullKey = prefix + expected.relativePath();
            getCalls++;
            try (ResponseInputStream<GetObjectResponse> resp = s3Client.getObject(
                    GetObjectRequest.builder().bucket(trustedBucket).key(fullKey).build())) {
                long len = resp.response().contentLength();
                if (len != expected.sizeBytes()) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.SIZE_MISMATCH,
                            command.renditionPrefix(),
                            remoteSizesByRel.size(),
                            remoteTotalBytes,
                            playlistPresent,
                            allSegmentsPresent,
                            false,
                            observedPlaylistSha,
                            observedInitSha,
                            List.of(),
                            List.of(),
                            List.of(expected.relativePath()),
                            listCalls,
                            getCalls,
                            Instant.now(),
                            "Remote GET contentLength mismatch for " + expected.relativePath()
                    );
                }
                ContentHash actualSha = digestStream(resp, len, abortCheck);
                if (isPlaylist) {
                    observedPlaylistSha = actualSha;
                    if (!expected.sha256().equals(actualSha)) {
                        return new HlsRemoteRenditionInspection(
                                RemoteInspectionStatus.PLAYLIST_DIGEST_MISMATCH,
                                command.renditionPrefix(),
                                remoteSizesByRel.size(),
                                remoteTotalBytes,
                                true,
                                allSegmentsPresent,
                                false,
                                observedPlaylistSha,
                                observedInitSha,
                                List.of(),
                                List.of(),
                                List.of(),
                                listCalls,
                                getCalls,
                                Instant.now(),
                                "Remote playlist.m3u8 SHA-256 diverges from authoritative inventory."
                        );
                    }
                } else if (isInit) {
                    observedInitSha = actualSha;
                    if (!expected.sha256().equals(actualSha)) {
                        return new HlsRemoteRenditionInspection(
                                RemoteInspectionStatus.INIT_DIGEST_MISMATCH,
                                command.renditionPrefix(),
                                remoteSizesByRel.size(),
                                remoteTotalBytes,
                                playlistPresent,
                                allSegmentsPresent,
                                false,
                                observedPlaylistSha,
                                observedInitSha,
                                List.of(),
                                List.of(),
                                List.of(),
                                listCalls,
                                getCalls,
                                Instant.now(),
                                "Remote init segment SHA-256 diverges from authoritative inventory."
                        );
                    }
                } else if (!expected.sha256().equals(actualSha)) {
                    return new HlsRemoteRenditionInspection(
                            RemoteInspectionStatus.SEGMENT_DIGEST_MISMATCH,
                            command.renditionPrefix(),
                            remoteSizesByRel.size(),
                            remoteTotalBytes,
                            playlistPresent,
                            allSegmentsPresent,
                            false,
                            observedPlaylistSha,
                            observedInitSha,
                            List.of(),
                            List.of(),
                            List.of(),
                            listCalls,
                            getCalls,
                            Instant.now(),
                            "Remote segment " + expected.relativePath() + " SHA-256 diverges from authoritative inventory."
                    );
                }
            } catch (NoSuchKeyException missingEx) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.MISSING_OBJECTS,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        !isPlaylist && playlistPresent,
                        isPlaylist && allSegmentsPresent,
                        false,
                        observedPlaylistSha,
                        observedInitSha,
                        List.of(expected.relativePath()),
                        List.of(),
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote object disappeared during GET verification: " + expected.relativePath()
                );
            } catch (S3Exception s3Ex) {
                if (HlsStorageAuthorizationException.isAuthorizationOrConfigError(
                        s3Ex.statusCode(),
                        s3Ex.awsErrorDetails() != null ? s3Ex.awsErrorDetails().errorCode() : null,
                        s3Ex.getMessage())) {
                    throw translateS3ExceptionForKey(
                            "Remote ListObjectsV2 authorization/config failure for " + prefix,
                            "ListObjectsV2",
                            prefix,
                            s3Ex
                    );
                }
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        false,
                        false,
                        false,
                        null,
                        null,
                        List.of(),
                        unexpectedKeys,
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote ListObjectsV2 failed: " + s3Ex.getMessage()
                );
            } catch (Exception ex) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.UNREACHABLE_OR_TIMEOUT,
                        command.renditionPrefix(),
                        remoteSizesByRel.size(),
                        remoteTotalBytes,
                        playlistPresent,
                        allSegmentsPresent,
                        false,
                        observedPlaylistSha,
                        observedInitSha,
                        List.of(),
                        List.of(),
                        List.of(),
                        listCalls,
                        getCalls,
                        Instant.now(),
                        "Remote GET failed for " + expected.relativePath() + ": " + ex.getMessage()
                );
            }
        }

        return new HlsRemoteRenditionInspection(
                RemoteInspectionStatus.COMPLETE_MATCH,
                command.renditionPrefix(),
                remoteSizesByRel.size(),
                remoteTotalBytes,
                true,
                true,
                true,
                observedPlaylistSha,
                observedInitSha,
                List.of(),
                List.of(),
                List.of(),
                listCalls,
                getCalls,
                Instant.now(),
                "Exact inventory keys, sizes, playlist SHA-256, and init segment SHA-256 verified."
        );
    }

    public RemoteObjectDigestResult inspectRemoteObjectDigest(
            String bucketName,
            StorageKey objectKey,
            ContentHash expectedSha256
    ) {
        Objects.requireNonNull(objectKey, "objectKey cannot be null.");
        String trustedBucket = HlsPackageKeyValidator.validateTrustedDestination(
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                bucketName,
                properties.bucket()
        );
        try (ResponseInputStream<GetObjectResponse> resp = s3Client.getObject(
                GetObjectRequest.builder().bucket(trustedBucket).key(objectKey.value()).build())) {
            long len = resp.response().contentLength();
            if (len <= 0L || len > properties.maxArtifactSizeBytes()) {
                return new RemoteObjectDigestResult(true, len, null, 1, "Remote object size out of bounds: " + len);
            }
            ContentHash actual = digestStream(resp, len);
            boolean matches = expectedSha256 == null || expectedSha256.equals(actual);
            return new RemoteObjectDigestResult(
                    true,
                    len,
                    actual,
                    1,
                    matches ? "Object present and digest matches." : "Object present but SHA-256 mismatch."
            );
        } catch (NoSuchKeyException e) {
            return new RemoteObjectDigestResult(false, 0L, null, 1, "Remote object not found: " + objectKey.value());
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return new RemoteObjectDigestResult(false, 0L, null, 1, "Remote object not found (404): " + objectKey.value());
            }
            return new RemoteObjectDigestResult(false, 0L, null, 1, "Remote GET failed (HTTP " + e.statusCode() + "): " + e.getMessage());
        } catch (Exception e) {
            return new RemoteObjectDigestResult(false, 0L, null, 1, "Remote GET failed: " + e.getMessage());
        }
    }

    public List<StorageKey> listKeysUnderPrefix(StorageKey prefixKey) {
        Objects.requireNonNull(prefixKey, "prefixKey cannot be null.");
        String prefix = prefixKey.value();
        List<StorageKey> keys = new ArrayList<>();
        String continuationToken = null;
        Set<String> seenTokens = new HashSet<>();
        int pageCount = 0;
        int maxPages = (properties.maxVerificationCount() / 100) + 20;
        long startNanos = nanoTimeSupplier.getAsLong();
        long maxDurationNanos = properties.totalAttemptTimeout().toNanos();
        do {
            pageCount++;
            if (pageCount > maxPages || nanoTimeSupplier.getAsLong() - startNanos > maxDurationNanos) {
                throw new StorageException("Prefix listing exceeded limits for " + prefix);
            }
            ListObjectsV2Response listResp;
            try {
                listResp = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(properties.bucket())
                        .prefix(prefix)
                        .continuationToken(continuationToken)
                        .build());
            } catch (Exception e) {
                throw new StorageException("Failed listing prefix " + prefix + ": " + e.getMessage(), e);
            }
            if (listResp.isTruncated() && listResp.contents().isEmpty()) {
                throw new StorageException("S3 ListObjectsV2 returned truncated empty page under prefix: " + prefix);
            }
            for (S3Object obj : listResp.contents()) {
                String k = obj.key();
                if (k == null || !k.startsWith(prefix)) {
                    throw new StorageException("Remote key violates prefix " + prefix + ": " + k);
                }
                keys.add(StorageKey.of(k));
                if (keys.size() > properties.maxVerificationCount()) {
                    throw new StorageException("Prefix key count exceeds maxVerificationCount: " + properties.maxVerificationCount());
                }
            }
            if (listResp.isTruncated()) {
                continuationToken = listResp.nextContinuationToken();
                if (continuationToken == null || continuationToken.isBlank() || !seenTokens.add(continuationToken)) {
                    throw new StorageException("Invalid or repeating continuation token while listing " + prefix);
                }
            } else {
                continuationToken = null;
            }
        } while (continuationToken != null);
        return keys;
    }

    public void copyObjectFromAdapter(
            R2HlsBucketClient sourceAdapter,
            StorageKey sourceKey,
            StorageKey targetKey
    ) {
        Objects.requireNonNull(sourceAdapter, "sourceAdapter cannot be null.");
        Objects.requireNonNull(sourceKey, "sourceKey cannot be null.");
        Objects.requireNonNull(targetKey, "targetKey cannot be null.");
        final long contentLength;
        final String contentType;
        final ContentHash observedSha;
        try (ResponseInputStream<GetObjectResponse> probeResp = sourceAdapter.s3Client.getObject(
                GetObjectRequest.builder()
                        .bucket(sourceAdapter.properties.bucket())
                        .key(sourceKey.value())
                        .build()
        )) {
            long len = probeResp.response().contentLength();
            if (len <= 0 || len > properties.maxArtifactSizeBytes()) {
                throw new StorageException("Source object size out of bounds for copy: " + len);
            }
            contentLength = len;
            observedSha = digestStream(probeResp, len);
            String rawCt = probeResp.response().contentType();
            contentType = (rawCt == null || rawCt.isBlank()) ? "application/octet-stream" : rawCt;
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            throw new StorageException("Failed reading source object " + sourceKey.value() + " for copy: " + e.getMessage(), e);
        }
        copyArtifactFromAdapterStreaming(
                sourceAdapter,
                sourceKey,
                new ArtifactEntry(
                        targetKey.value(),
                        targetKey,
                        contentLength,
                        observedSha,
                        HlsArtifactType.MEDIA_SEGMENT,
                        MimeType.of(contentType)
                ),
                () -> isClosed.get() || Thread.currentThread().isInterrupted()
        );
    }

    /**
     * Copies one immutable artifact across R2 buckets using bounded chunked streaming,
     * verifying exact byte length and SHA-256 on every stream read and enforcing create-only
     * semantics + bounded retries + 412/ambiguous completion reconciliation without full-object heap buffering.
     */
    public void copyArtifactFromAdapterStreaming(
            R2HlsBucketClient sourceAdapter,
            StorageKey sourceKey,
            HlsTypedArtifactDescriptor targetDescriptor
    ) {
        copyArtifactFromAdapterStreaming(
                sourceAdapter,
                sourceKey,
                targetDescriptor,
                () -> isClosed.get() || Thread.currentThread().isInterrupted()
        );
    }

    public void copyArtifactFromAdapterStreaming(
            R2HlsBucketClient sourceAdapter,
            StorageKey sourceKey,
            HlsTypedArtifactDescriptor targetDescriptor,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(sourceAdapter, "sourceAdapter cannot be null.");
        Objects.requireNonNull(sourceKey, "sourceKey cannot be null.");
        Objects.requireNonNull(targetDescriptor, "targetDescriptor cannot be null.");
        BooleanSupplier combinedAbort = abortCheck != null
                ? () -> isClosed.get() || Thread.currentThread().isInterrupted() || abortCheck.getAsBoolean()
                : () -> isClosed.get() || Thread.currentThread().isInterrupted();
        copyArtifactFromAdapterStreaming(
                sourceAdapter,
                sourceKey,
                ArtifactEntry.fromTyped(targetDescriptor),
                combinedAbort
        );
    }

    private void copyArtifactFromAdapterStreaming(
            R2HlsBucketClient sourceAdapter,
            StorageKey sourceKey,
            ArtifactEntry targetDescriptor,
            BooleanSupplier abortCheck
    ) {
        if (targetDescriptor.sizeBytes() <= 0 || targetDescriptor.sizeBytes() > properties.maxArtifactSizeBytes()) {
            throw new StorageException("Copy artifact size out of bounds: " + targetDescriptor.sizeBytes());
        }
        PutObjectRequest.Builder putRequestBuilder = PutObjectRequest.builder()
                .bucket(properties.bucket())
                .key(targetDescriptor.objectKey().value())
                .ifNoneMatch("*")
                .contentType(targetDescriptor.contentType().value())
                .contentLength(targetDescriptor.sizeBytes());
        if (defaultUploadCacheControl != null) {
            putRequestBuilder.cacheControl(defaultUploadCacheControl);
        }
        PutObjectRequest putRequest = putRequestBuilder.build();

        ContentStreamProvider streamProvider = () -> openVerifiedSourceCopyStream(
                sourceAdapter,
                sourceKey,
                targetDescriptor.sizeBytes(),
                targetDescriptor.sha256(),
                abortCheck
        );

        RequestBody requestBody = RequestBody.fromContentProvider(
                streamProvider,
                targetDescriptor.sizeBytes(),
                targetDescriptor.contentType().value()
        );

        executeCreateOnlyPutWithRetry(properties.bucket(), putRequest, requestBody, targetDescriptor, abortCheck);
    }

    private InputStream openVerifiedSourceCopyStream(
            R2HlsBucketClient sourceAdapter,
            StorageKey sourceKey,
            long expectedSizeBytes,
            ContentHash expectedSha256,
            BooleanSupplier abortCheck
    ) {
        if (abortCheck != null && abortCheck.getAsBoolean()) {
            throw new IllegalStateException("Copy aborted before opening source stream for key: " + sourceKey.value());
        }
        final ResponseInputStream<GetObjectResponse> rawStream;
        try {
            rawStream = sourceAdapter.s3Client.getObject(
                    GetObjectRequest.builder()
                            .bucket(sourceAdapter.properties.bucket())
                            .key(sourceKey.value())
                            .build()
            );
        } catch (Exception e) {
            throw new UncheckedIOException(
                    "Failed opening source copy stream for key: " + sourceKey.value(),
                    new IOException(e.getMessage(), e)
            );
        }
        long headerLen = rawStream.response() != null ? rawStream.response().contentLength() : -1L;
        if (headerLen >= 0 && headerLen != expectedSizeBytes) {
            try {
                rawStream.close();
            } catch (IOException ignored) {
            }
            throw new StorageException(
                    "Source copy Content-Length mismatch for " + sourceKey.value()
                            + ": expected=" + expectedSizeBytes + ", observed=" + headerLen
            );
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            try {
                rawStream.close();
            } catch (IOException ignored) {
            }
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
        return new BoundedDigestVerifyingInputStream(
                rawStream, sourceKey.value(), expectedSizeBytes, expectedSha256, digest, abortCheck
        );
    }

    private static final class BoundedDigestVerifyingInputStream extends FilterInputStream {
        private final String keyLabel;
        private final long expectedSizeBytes;
        private final ContentHash expectedSha256;
        private final MessageDigest digest;
        private final BooleanSupplier abortCheck;
        private long totalRead = 0L;
        private boolean verifiedAtEof = false;

        private BoundedDigestVerifyingInputStream(
                InputStream in,
                String keyLabel,
                long expectedSizeBytes,
                ContentHash expectedSha256,
                MessageDigest digest,
                BooleanSupplier abortCheck
        ) {
            super(in);
            this.keyLabel = keyLabel;
            this.expectedSizeBytes = expectedSizeBytes;
            this.expectedSha256 = expectedSha256;
            this.digest = digest;
            this.abortCheck = abortCheck;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                try {
                    super.close();
                } catch (IOException ignored) {
                }
                throw new IOException("Source copy stream aborted due to transition lease loss or cancellation for " + keyLabel);
            }
            int n = super.read(b, off, len);
            if (n > 0) {
                if (abortCheck != null && abortCheck.getAsBoolean()) {
                    try {
                        super.close();
                    } catch (IOException ignored) {
                    }
                    throw new IOException("Source copy stream aborted after chunk read due to cancellation for " + keyLabel);
                }
                totalRead += n;
                if (totalRead > expectedSizeBytes) {
                    throw new IOException(
                            "Source copy stream exceeded expected size " + expectedSizeBytes + " for " + keyLabel
                    );
                }
                digest.update(b, off, n);
            } else if (n == -1 && !verifiedAtEof) {
                verifiedAtEof = true;
                if (totalRead != expectedSizeBytes) {
                    throw new IOException(
                            "Truncated source copy stream for " + keyLabel + ": expected=" + expectedSizeBytes + ", read=" + totalRead
                    );
                }
                String actualHex = HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT);
                if (!expectedSha256.value().equals(actualHex)) {
                    throw new IOException(
                            "Corrupted source bytes SHA-256 mismatch during copy for " + keyLabel
                                    + ": expected=" + expectedSha256.value() + ", observed=" + actualHex
                    );
                }
            }
            return n;
        }
    }

    private void admitPackageOperation(StorageKey basePrefix, PackageOperationType opType) {
        admissionLock.readLock().lock();
        try {
            if (isClosed.get()) {
                throw new StorageException("R2HlsBucketClient is closed or shutting down.");
            }
            acquirePackageOperation(basePrefix, opType);
        } finally {
            admissionLock.readLock().unlock();
        }
    }

    private void acquirePackageOperation(StorageKey basePrefix, PackageOperationType opType) {
        PackageOperationType existing = activePackageOperations.putIfAbsent(basePrefix, opType);
        if (existing != null) {
            throw new StorageException(
                    "Cannot start " + opType + " for package prefix " + basePrefix.value()
                            + "; conflicting operation in progress: " + existing
            );
        }
    }

    private void releasePackageOperation(StorageKey basePrefix, PackageOperationType opType) {
        activePackageOperations.remove(basePrefix, opType);
        tryCloseS3ClientIfShutdownAndDrained();
    }

    private void tryCloseS3ClientIfShutdownAndDrained() {
        if (isClosed.get() && ownsS3Client && activePackageOperations.isEmpty()) {
            if (s3ClientClosed.compareAndSet(false, true)) {
                try {
                    s3Client.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    boolean isS3ClientClosed() {
        return s3ClientClosed.get();
    }

    boolean isPackageOperationActive(StorageKey basePrefix) {
        return activePackageOperations.containsKey(basePrefix);
    }

    boolean isClosed() {
        return isClosed.get();
    }

    static final class PackageUploadLifecycleCoordinator {
        private final StorageKey basePrefix;
        private final HlsArtifactStreamSource.ActiveUploadScope scope;
        private final ConcurrentMap<StorageKey, PackageOperationType> activePackageOperations;
        private final Runnable onOperationReleased;
        private final AtomicInteger activePhysicalWorkers = new AtomicInteger(0);
        private final Set<Thread> physicalWorkerThreads = ConcurrentHashMap.newKeySet();
        private final Object workerMonitor = new Object();
        private final AtomicBoolean detached = new AtomicBoolean(false);
        private final AtomicBoolean scopeClosed = new AtomicBoolean(false);
        private final AtomicBoolean operationReleased = new AtomicBoolean(false);
        private final AtomicBoolean releaseCallbackInvoked = new AtomicBoolean(false);

        PackageUploadLifecycleCoordinator(
                StorageKey basePrefix,
                HlsArtifactStreamSource.ActiveUploadScope scope,
                ConcurrentMap<StorageKey, PackageOperationType> activePackageOperations,
                Runnable onOperationReleased
        ) {
            this.basePrefix = Objects.requireNonNull(basePrefix, "basePrefix cannot be null");
            this.scope = Objects.requireNonNull(scope, "scope cannot be null");
            this.activePackageOperations = Objects.requireNonNull(activePackageOperations, "activePackageOperations cannot be null");
            this.onOperationReleased = onOperationReleased;
        }

        HlsArtifactStreamSource.ActiveUploadScope scope() {
            return scope;
        }

        void workerStarted(Thread thread) {
            activePhysicalWorkers.incrementAndGet();
            physicalWorkerThreads.add(thread);
        }

        void workerTerminated(Thread thread) {
            physicalWorkerThreads.remove(thread);
            int remaining = activePhysicalWorkers.decrementAndGet();
            synchronized (workerMonitor) {
                workerMonitor.notifyAll();
            }
            if (remaining == 0 && detached.get()) {
                safeCleanup();
            }
        }

        void interruptAllActiveWorkers() {
            for (Thread t : physicalWorkerThreads) {
                try {
                    t.interrupt();
                } catch (SecurityException ignored) {
                }
            }
        }

        boolean awaitZeroPhysicalWorkers(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (workerMonitor) {
                while (activePhysicalWorkers.get() > 0) {
                    long waitTime = deadline - System.currentTimeMillis();
                    if (waitTime <= 0) {
                        return false;
                    }
                    workerMonitor.wait(waitTime);
                }
                return true;
            }
        }

        void detachOwnership() {
            detached.set(true);
            if (activePhysicalWorkers.get() == 0) {
                safeCleanup();
            }
        }

        boolean isDetached() {
            return detached.get();
        }

        int activeWorkerCount() {
            return activePhysicalWorkers.get();
        }

        void closeScopeOnly() {
            if (scopeClosed.compareAndSet(false, true)) {
                scope.close();
            }
        }

        synchronized void safeCleanup() {
            try {
                if (operationReleased.compareAndSet(false, true)) {
                    activePackageOperations.remove(basePrefix, PackageOperationType.UPLOAD_AND_VERIFY);
                }
            } finally {
                try {
                    closeScopeOnly();
                } finally {
                    if (releaseCallbackInvoked.compareAndSet(false, true) && onOperationReleased != null) {
                        try {
                            onOperationReleased.run();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
    }

    private void uploadStage(
            String trustedBucket,
            List<ArtifactEntry> artifacts,
            HlsArtifactStreamSource artifactSource,
            PackageUploadLifecycleCoordinator coordinator
    ) {
        if (artifacts.isEmpty()) {
            return;
        }

        if (coordinator.scope().isCloseRequested()) {
            throw new IllegalStateException("Upload stage cannot start: artifact source closure requested.");
        }

        if (isClosed.get()) {
            throw new StorageException("Upload stage cannot start: adapter is closed or shutting down.");
        }

        int workerCount = Math.min(artifacts.size(), properties.maxConcurrentUploads());
        ConcurrentLinkedQueue<ArtifactEntry> remaining = new ConcurrentLinkedQueue<>(artifacts);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicInteger completedCount = new AtomicInteger();
        AtomicBoolean stageAborted = new AtomicBoolean(false);
        List<Future<?>> workerFutures = new ArrayList<>(workerCount);
        final Object stageMonitor = new Object();

        for (int i = 0; i < workerCount; i++) {
            if (stageAborted.get() || coordinator.scope().isCloseRequested() || isClosed.get()) {
                break;
            }
            try {
                Future<?> f = uploadExecutor.submit(() -> {
                    if (stageAborted.get() || Thread.currentThread().isInterrupted() || coordinator.scope().isCloseRequested()) {
                        return;
                    }
                    Thread current = Thread.currentThread();
                    coordinator.workerStarted(current);
                    try {
                        while (!stageAborted.get() && !current.isInterrupted() && firstError.get() == null && !coordinator.scope().isCloseRequested()) {
                            ArtifactEntry next = remaining.poll();
                            if (next == null) {
                                break;
                            }
                            try {
                                uploadArtifact(trustedBucket, next, artifactSource, coordinator.scope());
                                completedCount.incrementAndGet();
                                synchronized (stageMonitor) {
                                    stageMonitor.notifyAll();
                                }
                            } catch (Throwable t) {
                                firstError.compareAndSet(null, t);
                                stageAborted.set(true);
                                synchronized (stageMonitor) {
                                    stageMonitor.notifyAll();
                                }
                                break;
                            }
                        }
                    } finally {
                        coordinator.workerTerminated(current);
                        synchronized (stageMonitor) {
                            stageMonitor.notifyAll();
                        }
                    }
                });
                workerFutures.add(f);
            } catch (Throwable t) {
                firstError.compareAndSet(null, t);
                stageAborted.set(true);
                break;
            }
        }

        boolean interrupted = false;
        boolean timedOut = false;
        long stageBudgetNanos = properties.uploadStageTimeout().toNanos();
        long stageStartNanos = nanoTimeSupplier.getAsLong();

        synchronized (stageMonitor) {
            while (completedCount.get() < artifacts.size()
                    && firstError.get() == null
                    && !coordinator.scope().isCloseRequested()
                    && !stageAborted.get()) {
                long elapsedNanos = nanoTimeSupplier.getAsLong() - stageStartNanos;
                long remainingNanos = stageBudgetNanos - elapsedNanos;
                if (remainingNanos <= 0L) {
                    timedOut = true;
                    break;
                }
                long waitTimeMillis = Math.min(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)), 200L);
                try {
                    stageMonitor.wait(waitTimeMillis);
                } catch (InterruptedException e) {
                    interrupted = true;
                    Thread.currentThread().interrupt();
                    firstError.compareAndSet(null, e);
                    stageAborted.set(true);
                    break;
                }
            }
        }

        // Cancel pending tasks and signal abort if stage has not cleanly completed
        if (completedCount.get() < artifacts.size() || firstError.get() != null || coordinator.scope().isCloseRequested() || interrupted || timedOut) {
            stageAborted.set(true);
            for (Future<?> f : workerFutures) {
                f.cancel(true);
            }
            coordinator.interruptAllActiveWorkers();
        }

        // Bounded await for physical worker termination
        long gracePeriodMs = Math.max(50L, properties.requestTimeout().toMillis());
        boolean allTerminated = false;
        try {
            allTerminated = coordinator.awaitZeroPhysicalWorkers(gracePeriodMs);
        } catch (InterruptedException e) {
            interrupted = true;
            Thread.currentThread().interrupt();
        }

        if (!allTerminated) {
            throw new StorageException("Upload stage workers failed to physically terminate within timeout bounds");
        }

        if (firstError.get() != null) {
            Throwable t = firstError.get();
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new StorageException("Upload stage failed: " + t.getMessage(), t);
        }

        if (coordinator.scope().isCloseRequested()) {
            throw new IllegalStateException("Upload stage aborted: artifact source closure requested.");
        }

        if (interrupted) {
            throw new StorageException("Upload stage was interrupted");
        }

        if (timedOut) {
            throw new StorageException(
                    "Upload stage exceeded uploadStageTimeout (" + properties.uploadStageTimeout().toSeconds()
                            + "s): expected=" + artifacts.size() + ", completed=" + completedCount.get()
            );
        }

        if (completedCount.get() != artifacts.size()) {
            throw new StorageException(
                    "Upload stage failed to upload all artifacts: expected=" + artifacts.size()
                            + ", completed=" + completedCount.get()
            );
        }
    }

    private void uploadArtifact(
            String trustedBucket,
            ArtifactEntry descriptor,
            HlsArtifactStreamSource artifactSource,
            HlsArtifactStreamSource.ActiveUploadScope scope
    ) {
        if (scope.isCloseRequested()) {
            throw new IllegalStateException("Cannot start artifact upload: package closure requested.");
        }
        if (descriptor.sizeBytes() > properties.maxArtifactSizeBytes()) {
            throw new StorageException(
                    "Artifact size (" + descriptor.sizeBytes() + " bytes) exceeds configured maximum ("
                            + properties.maxArtifactSizeBytes() + " bytes) for key " + descriptor.objectKey().value()
            );
        }

        PutObjectRequest.Builder putRequestBuilder = PutObjectRequest.builder()
                .bucket(trustedBucket)
                .key(descriptor.objectKey().value())
                .ifNoneMatch("*")
                .contentType(descriptor.contentType().value())
                .contentLength(descriptor.sizeBytes());
        if (defaultUploadCacheControl != null) {
            putRequestBuilder.cacheControl(defaultUploadCacheControl);
        }
        PutObjectRequest putRequest = putRequestBuilder.build();

        ContentStreamProvider streamProvider = () -> {
            try {
                return artifactSource.openArtifactStream(descriptor.objectKey());
            } catch (IOException e) {
                throw new UncheckedIOException(
                        "Failed opening artifact stream for key: " + descriptor.objectKey().value(), e
                );
            }
        };

        RequestBody requestBody = RequestBody.fromContentProvider(
                streamProvider,
                descriptor.sizeBytes(),
                descriptor.contentType().value()
        );

        executeCreateOnlyPutWithRetry(
                trustedBucket,
                putRequest,
                requestBody,
                descriptor,
                scope::isCloseRequested
        );
    }

    private void executeCreateOnlyPutWithRetry(
            String trustedBucket,
            PutObjectRequest putRequest,
            RequestBody requestBody,
            ArtifactEntry descriptor,
            BooleanSupplier abortCheck
    ) {
        int attempt = 0;
        long startNanos = nanoTimeSupplier.getAsLong();
        long maxDurationNanos = properties.totalAttemptTimeout().toNanos();

        while (true) {
            attempt++;
            if (abortCheck.getAsBoolean()) {
                throw new IllegalStateException("Upload/copy aborted: cancellation or shutdown requested during retry.");
            }
            if (nanoTimeSupplier.getAsLong() - startNanos > maxDurationNanos) {
                throw new StorageException(
                        "Upload attempt timed out after " + properties.totalAttemptTimeout().toSeconds()
                                + " seconds for key: " + descriptor.objectKey().value()
                );
            }

            try {
                s3Client.putObject(putRequest, requestBody);
                return; // Successfully uploaded!
            } catch (S3Exception e) {
                if (e.statusCode() == 412 || "PreconditionFailed".equalsIgnoreCase(e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null)) {
                    // Pre-existing object encountered; independent content verification required
                    reconcilePreexistingObject(trustedBucket, descriptor);
                    return;
                }

                if (isTransientS3Exception(e) && attempt <= properties.maxRetries()) {
                    if (abortCheck.getAsBoolean()) {
                        throw new IllegalStateException("Upload/copy aborted after transient S3 error: cancellation or lease loss requested.");
                    }
                    if (reconcileAmbiguousCompletion(trustedBucket, descriptor)) {
                        return;
                    }
                    if (abortCheck.getAsBoolean()) {
                        throw new IllegalStateException("Upload/copy aborted before retry backoff: cancellation or lease loss requested.");
                    }
                    sleepBackoff(attempt);
                    continue;
                }

                throw translateS3Exception("Failed uploading HLS artifact " + descriptor.objectKey().value(), e);
            } catch (SdkClientException e) {
                if (abortCheck.getAsBoolean()) {
                    throw new IllegalStateException("Upload/copy aborted after SDK client error: cancellation or lease loss requested.", e);
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new StorageException("Upload interrupted for key: " + descriptor.objectKey().value(), e);
                }

                if (reconcileAmbiguousCompletion(trustedBucket, descriptor)) {
                    return;
                }

                if (attempt <= properties.maxRetries()) {
                    if (abortCheck.getAsBoolean()) {
                        throw new IllegalStateException("Upload/copy aborted before retry backoff: cancellation or lease loss requested.");
                    }
                    sleepBackoff(attempt);
                    continue;
                }

                throw new StorageException(
                        "SDK client exception uploading HLS artifact " + descriptor.objectKey().value() + ": " + e.getMessage(), e
                );
            }
        }
    }

    private void reconcilePreexistingObject(String trustedBucket, ArtifactEntry descriptor) {
        try (ResponseInputStream<GetObjectResponse> getResponse = s3Client.getObject(
                GetObjectRequest.builder()
                        .bucket(trustedBucket)
                        .key(descriptor.objectKey().value())
                        .build()
        )) {
            long remoteSize = getResponse.response().contentLength();
            if (remoteSize != descriptor.sizeBytes()) {
                throw new StorageObjectAlreadyExistsException(descriptor.objectKey());
            }

            ContentHash remoteSha = digestStream(getResponse, remoteSize);
            if (!descriptor.sha256().equals(remoteSha)) {
                throw new StorageObjectAlreadyExistsException(descriptor.objectKey());
            }
        } catch (StorageObjectAlreadyExistsException e) {
            throw e;
        } catch (NoSuchKeyException e) {
            throw new StorageException(
                    "HTTP 412 conflict received but remote object was missing on read: " + descriptor.objectKey().value(), e
            );
        } catch (Exception e) {
            throw new StorageException(
                    "Failed verifying pre-existing remote object at " + descriptor.objectKey().value() + ": " + e.getMessage(), e
            );
        }
    }

    private boolean reconcileAmbiguousCompletion(String trustedBucket, ArtifactEntry descriptor) {
        try (ResponseInputStream<GetObjectResponse> getResponse = s3Client.getObject(
                GetObjectRequest.builder()
                        .bucket(trustedBucket)
                        .key(descriptor.objectKey().value())
                        .build()
        )) {
            long remoteSize = getResponse.response().contentLength();
            if (remoteSize != descriptor.sizeBytes()) {
                throw new StorageException(
                        "Remote object size mismatch during ambiguous completion check at "
                                + descriptor.objectKey().value() + ": expected " + descriptor.sizeBytes()
                                + ", observed " + remoteSize
                );
            }

            ContentHash remoteSha = digestStream(getResponse, remoteSize);
            if (!descriptor.sha256().equals(remoteSha)) {
                throw new StorageException(
                        "Remote object SHA-256 mismatch during ambiguous completion check at "
                                + descriptor.objectKey().value() + ": expected " + descriptor.sha256().value()
                                + ", observed " + remoteSha.value()
                );
            }
            return true; // Exists and matches perfectly
        } catch (NoSuchKeyException e) {
            return false; // Confirmed absent, safe to retry create-only PUT
        } catch (S3Exception e) {
            if (e.statusCode() == 404 || "NoSuchKey".equalsIgnoreCase(e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null)) {
                return false; // Confirmed absent, safe to retry create-only PUT
            }
            // 401/403/5xx/etc are NOT proof of absence! Fail closed.
            throw new StorageException(
                    "Uncertain remote state (HTTP " + e.statusCode() + ") during ambiguous completion check for key "
                            + descriptor.objectKey().value() + ": " + e.getMessage(), e
            );
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            // Network or client exception during probe is NOT proof of absence! Fail closed.
            throw new StorageException(
                    "Uncertain remote state during ambiguous completion check for key "
                            + descriptor.objectKey().value() + ": " + e.getMessage(), e
            );
        }
    }

    private HlsTypedPackageVerification verifyTypedRemoteInternal(
            String trustedBucket,
            HlsTypedPackageManifest expectedManifest,
            boolean digestAllSegmentsViaGet
    ) {
        return verifyTypedRemoteInternal(trustedBucket, expectedManifest, digestAllSegmentsViaGet, () -> false);
    }

    private HlsTypedPackageVerification verifyTypedRemoteInternal(
            String trustedBucket,
            HlsTypedPackageManifest expectedManifest,
            boolean digestAllSegmentsViaGet,
            BooleanSupplier abortCheck
    ) {
        HlsPackageMode mode = expectedManifest.identity().packageMode();
        List<ArtifactEntry> allEntries = expectedManifest.orderedArtifacts().stream().map(ArtifactEntry::fromTyped).toList();
        List<ArtifactEntry> digestCandidates = new ArrayList<>();
        expectedManifest.stage3MasterManifest().ifPresent(d -> digestCandidates.add(ArtifactEntry.fromTyped(d)));
        expectedManifest.stage2MediaPlaylists().forEach(d -> digestCandidates.add(ArtifactEntry.fromTyped(d)));
        expectedManifest.stage1BinaryArtifacts().stream()
                .filter(a -> a.artifactType() == HlsArtifactType.INIT_SEGMENT)
                .map(ArtifactEntry::fromTyped)
                .forEach(digestCandidates::add);
        int manifestAndInitCount = digestCandidates.size();
        if (digestAllSegmentsViaGet) {
            expectedManifest.stage1BinaryArtifacts().stream()
                    .filter(a -> a.artifactType() != HlsArtifactType.INIT_SEGMENT)
                    .map(ArtifactEntry::fromTyped)
                    .forEach(digestCandidates::add);
        }
        HlsArtifactType entryType = mode == HlsPackageMode.AUDIO_ONLY
                ? HlsArtifactType.MEDIA_PLAYLIST
                : HlsArtifactType.MASTER_MANIFEST;
        RawVerificationStats stats = verifyRemoteRaw(
                trustedBucket,
                mode,
                expectedManifest.identity().basePrefix().value(),
                expectedManifest.objectCount(),
                expectedManifest.totalSizeBytes(),
                allEntries,
                digestCandidates,
                manifestAndInitCount,
                digestAllSegmentsViaGet,
                entryType,
                abortCheck != null ? abortCheck : () -> false
        );
        HlsTypedPackageVerification.RemoteVerificationEvidence evidence =
                new HlsTypedPackageVerification.RemoteVerificationEvidence(
                        stats.integrityProof(),
                        true,
                        true,
                        true,
                        stats.manifestAndInitCount(),
                        stats.observedEntryManifestSha() != null ? stats.observedEntryManifestSha() : expectedManifest.entryManifestSha256(),
                        stats.remoteTotalBytes(),
                        stats.remoteObjectCount(),
                        stats.verifiedAt()
                );
        return HlsTypedPackageVerification.fromRemoteVerification(
                trustedBucket,
                expectedManifest,
                evidence
        );
    }

    private RawVerificationStats verifyRemoteRaw(
            String trustedBucket,
            HlsPackageMode mode,
            String prefix,
            int expectedObjectCount,
            long expectedTotalSizeBytes,
            List<ArtifactEntry> expectedArtifacts,
            List<ArtifactEntry> artifactsToDigest,
            int manifestAndInitCount,
            boolean digestAllSegmentsViaGet,
            HlsArtifactType entryArtifactType,
            BooleanSupplier abortCheck
    ) {
        Map<String, Long> remoteKeySizes = new HashMap<>();
        long remoteTotalBytes = 0L;
        String continuationToken = null;
        Set<String> seenTokens = new HashSet<>();
        int pageCount = 0;
        int maxPages = (properties.maxVerificationCount() / 100) + 20;
        long startNanos = nanoTimeSupplier.getAsLong();
        long maxDurationNanos = properties.totalAttemptTimeout().toNanos();

        do {
            if (abortCheck.getAsBoolean()) {
                throw new IllegalStateException("Remote package verification aborted during listing: lease expired or cancelled.");
            }
            pageCount++;
            if (pageCount > maxPages) {
                throw new StorageException("Remote listing exceeded maximum pagination page limit: " + maxPages);
            }
            if (nanoTimeSupplier.getAsLong() - startNanos > maxDurationNanos) {
                throw new StorageException("Remote listing exceeded total timeout budget for prefix: " + prefix);
            }

            ListObjectsV2Request listReq = ListObjectsV2Request.builder()
                    .bucket(trustedBucket)
                    .prefix(prefix)
                    .continuationToken(continuationToken)
                    .build();

            ListObjectsV2Response listResp;
            try {
                listResp = s3Client.listObjectsV2(listReq);
            } catch (Exception e) {
                throw new StorageException(
                        "Failed listing remote HLS package objects under " + prefix + ": " + e.getMessage(), e
                );
            }

            if (listResp.isTruncated() && listResp.contents().isEmpty()) {
                throw new StorageException("S3 ListObjectsV2 returned truncated empty page under prefix: " + prefix);
            }

            for (S3Object obj : listResp.contents()) {
                String key = obj.key();
                if (key == null || !key.startsWith(prefix)) {
                    throw new StorageException("Remote object key '" + key + "' violates prefix '" + prefix + "'.");
                }
                String relPath = key.substring(prefix.length());
                HlsPackageKeyValidator.validateAndClassifyRelativePath(mode, relPath);

                if (remoteKeySizes.put(key, obj.size()) != null) {
                    throw new StorageException("Duplicate remote key returned in object listing: " + key);
                }
                remoteTotalBytes = Math.addExact(remoteTotalBytes, obj.size());

                if (remoteKeySizes.size() > properties.maxVerificationCount()) {
                    throw new StorageException(
                            "Remote object count exceeded maxVerificationCount (" + properties.maxVerificationCount() + ")"
                    );
                }
            }

            if (listResp.isTruncated()) {
                continuationToken = listResp.nextContinuationToken();
                if (continuationToken == null || continuationToken.isBlank()) {
                    throw new StorageException("S3 ListObjectsV2 reported isTruncated=true but nextContinuationToken is null or blank");
                }
                if (!seenTokens.add(continuationToken)) {
                    throw new StorageException("S3 ListObjectsV2 non-advancing or repeated continuation token detected: " + continuationToken);
                }
            } else {
                continuationToken = null;
            }
        } while (continuationToken != null);

        if (remoteKeySizes.size() != expectedObjectCount) {
            throw new StorageException(
                    "Remote object count mismatch: expected=" + expectedObjectCount
                            + ", observed=" + remoteKeySizes.size()
            );
        }
        if (remoteTotalBytes != expectedTotalSizeBytes) {
            throw new StorageException(
                    "Remote total bytes mismatch: expected=" + expectedTotalSizeBytes
                            + ", observed=" + remoteTotalBytes
            );
        }

        for (ArtifactEntry expected : expectedArtifacts) {
            String key = expected.objectKey().value();
            Long observedSize = remoteKeySizes.get(key);
            if (observedSize == null) {
                throw new StorageException("Missing remote HLS artifact: " + key);
            }
            if (observedSize != expected.sizeBytes()) {
                throw new StorageException(
                        "Remote size mismatch for key " + key + ": expected=" + expected.sizeBytes()
                                + ", observed=" + observedSize
                );
            }
        }

        ContentHash observedEntrySha = null;
        for (ArtifactEntry descriptor : artifactsToDigest) {
            if (abortCheck.getAsBoolean()) {
                throw new IllegalStateException(
                        "Remote package verification aborted before digesting " + descriptor.objectKey().value()
                                + ": lease expired or cancelled."
                );
            }
            try (ResponseInputStream<GetObjectResponse> getResp = s3Client.getObject(
                    GetObjectRequest.builder()
                            .bucket(trustedBucket)
                            .key(descriptor.objectKey().value())
                            .build()
            )) {
                long observedSize = getResp.response().contentLength();
                if (observedSize != descriptor.sizeBytes()) {
                    throw new StorageException(
                            "Remote GET content length mismatch for " + descriptor.objectKey().value()
                                    + ": expected=" + descriptor.sizeBytes() + ", observed=" + observedSize
                    );
                }

                ContentHash computedSha = digestStream(getResp, observedSize, abortCheck);
                if (!descriptor.sha256().equals(computedSha)) {
                    throw new StorageException(
                            "Remote GET SHA-256 mismatch for " + descriptor.objectKey().value()
                                    + ": expected=" + descriptor.sha256().value() + ", observed=" + computedSha.value()
                    );
                }

                if (descriptor.artifactType() == entryArtifactType) {
                    observedEntrySha = computedSha;
                }
            } catch (IllegalStateException | StorageException e) {
                throw e;
            } catch (Exception e) {
                throw new StorageException(
                        "Failed streamed GET digest verification for " + descriptor.objectKey().value() + ": " + e.getMessage(), e
                );
            }
        }

        HlsRemoteIntegrityProof proof = digestAllSegmentsViaGet
                ? HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING
                : HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING;

        return new RawVerificationStats(
                proof,
                manifestAndInitCount,
                observedEntrySha,
                remoteTotalBytes,
                remoteKeySizes.size(),
                Instant.now()
        );
    }

    private static ContentHash sha256Bytes(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return ContentHash.of(sb.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest not available", e);
        }
    }

    private static ContentHash digestStream(InputStream in, long expectedSizeBytes) throws IOException {
        return digestStream(in, expectedSizeBytes, () -> false);
    }

    private static ContentHash digestStream(
            InputStream in,
            long expectedSizeBytes,
            BooleanSupplier abortCheck
    ) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest not available", e);
        }

        byte[] buffer = new byte[DIGEST_BUFFER_SIZE];
        long totalRead = 0L;
        int read;
        while (true) {
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                throw new IllegalStateException("Remote GET digest stream aborted: lease expired or cancelled.");
            }
            read = in.read(buffer);
            if (read == -1) {
                break;
            }
            md.update(buffer, 0, read);
            totalRead += read;
        }

        if (totalRead != expectedSizeBytes) {
            throw new IOException(
                    "Stream read bytes (" + totalRead + ") does not match expected size (" + expectedSizeBytes + ")"
            );
        }

        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return ContentHash.of(sb.toString());
    }

    private static boolean isTransientS3Exception(S3Exception e) {
        int status = e.statusCode();
        return status == 500 || status == 502 || status == 503 || status == 504 || status == 429;
    }

    private void sleepBackoff(int attempt) {
        long millis = Math.min(50L * (1L << Math.min(attempt, 6)), 1000L);
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException("Interrupted during upload retry backoff", e);
        }
    }

    public HlsStorageCapabilityProbeResult verifyWriteReadDeleteCapability(
            HlsStorageDestination destination,
            BooleanSupplier abortCheck
    ) {
        if (isClosed.get()) {
            throw new StorageException("Cannot run R2 preflight capability probe: adapter is closed.");
        }
        if (abortCheck != null && abortCheck.getAsBoolean()) {
            throw new IllegalStateException("R2 preflight capability probe aborted before start.");
        }
        String bucket = properties.bucket();
        String datePart = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC).format(Instant.now());
        String probeKey = "diagnostics/hls-preflight/" + datePart + "/" + UUID.randomUUID() + ".probe";
        byte[] payload = ("kiemlai-hls-capability-probe:" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        ContentHash expectedSha = sha256Bytes(payload);

        // 1. Conditional PutObject matching production If-None-Match: * contract
        try {
            PutObjectRequest.Builder putBuilder = PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(probeKey)
                    .ifNoneMatch("*")
                    .contentType("text/plain; charset=utf-8")
                    .contentLength((long) payload.length)
                    .cacheControl("no-store");
            s3Client.putObject(putBuilder.build(), RequestBody.fromBytes(payload));
        } catch (S3Exception e) {
            throw translateS3ExceptionForKey(
                    "R2 preflight PutObject failed for bucket " + bucket + " key " + probeKey,
                    "PREFLIGHT_PUT",
                    probeKey,
                    e
            );
        } catch (SdkClientException e) {
            throw new StorageException(
                    "R2 preflight PutObject failed (network/client error) for bucket " + bucket + ": " + e.getMessage(), e
            );
        }

        boolean readVerified = false;
        boolean deleteVerified = false;
        boolean cleanupSucceeded = false;
        String failureCategory = null;
        String detail = "Preflight write/read/delete capability verified.";
        Throwable readFailure = null;
        try {
            // 2. GetObject + exact length & SHA-256 verification
            try (ResponseInputStream<GetObjectResponse> resp = s3Client.getObject(
                    GetObjectRequest.builder().bucket(bucket).key(probeKey).build()
            )) {
                byte[] downloaded = resp.readAllBytes();
                if (downloaded.length != payload.length || !expectedSha.equals(sha256Bytes(downloaded))) {
                    throw new StorageException(
                            "R2 preflight GetObject content mismatch for bucket " + bucket + " key " + probeKey
                    );
                }
                readVerified = true;
            } catch (S3Exception e) {
                throw translateS3ExceptionForKey(
                        "R2 preflight GetObject failed for bucket " + bucket + " key " + probeKey,
                        "PREFLIGHT_GET",
                        probeKey,
                        e
                );
            } catch (IOException | SdkClientException e) {
                throw new StorageException(
                        "R2 preflight GetObject failed for bucket " + bucket + " key " + probeKey + ": " + e.getMessage(), e
                );
            }
        } catch (RuntimeException ex) {
            readFailure = ex;
            throw ex;
        } finally {
            // 3. Best-effort cleanup DeleteObject with honest reporting
            try {
                s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(probeKey).build());
                deleteVerified = true;
                cleanupSucceeded = true;
            } catch (S3Exception | SdkClientException delEx) {
                deleteVerified = false;
                cleanupSucceeded = false;
                failureCategory = "PROBE_CLEANUP_FAILED";
                detail = "Preflight write/read verified, but diagnostic probe cleanup failed for bucket "
                        + bucket + " key " + probeKey + ": " + delEx.getMessage();
                if (readFailure != null) {
                    readFailure.addSuppressed(delEx);
                }
            }
        }

        if (readVerified && !cleanupSucceeded && failureCategory != null) {
            // Honest reporting: do not claim cleanup succeeded when DeleteObject failed.
            return new HlsStorageCapabilityProbeResult(
                    destination, bucket, true, true, false, false, probeKey, failureCategory, detail
            );
        }
        return new HlsStorageCapabilityProbeResult(
                destination,
                bucket,
                true,
                readVerified,
                deleteVerified,
                cleanupSucceeded,
                probeKey,
                failureCategory,
                detail
        );
    }

    private static StorageException translateS3Exception(String message, S3Exception e) {
        int statusCode = e.statusCode();
        String errorCode = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "UNKNOWN";
        String formatted = message + " (HTTP " + statusCode + ", code: " + errorCode + "): " + e.getMessage();
        if (HlsStorageAuthorizationException.isAuthorizationOrConfigError(statusCode, errorCode, e.getMessage())) {
            return new HlsStorageAuthorizationException(
                    statusCode, errorCode, null, "R2_S3_OPERATION", null, formatted, e
            );
        }
        return new StorageException(formatted, e);
    }

    private StorageException translateS3ExceptionForKey(String message, String operation, String key, S3Exception e) {
        int statusCode = e.statusCode();
        String errorCode = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "UNKNOWN";
        String formatted = message + " (HTTP " + statusCode + ", code: " + errorCode + "): " + e.getMessage();
        if (HlsStorageAuthorizationException.isAuthorizationOrConfigError(statusCode, errorCode, e.getMessage())) {
            return new HlsStorageAuthorizationException(
                    statusCode, errorCode, properties.bucket(), operation, key, formatted, e
            );
        }
        return new StorageException(formatted, e);
    }

    private static S3Client createS3Client(R2HlsBucketConfig properties) {
        S3Configuration serviceConfig = S3Configuration.builder()
                .pathStyleAccessEnabled(true)
                .chunkedEncodingEnabled(false)
                .build();

        ClientOverrideConfiguration overrideConfig = ClientOverrideConfiguration.builder()
                .apiCallTimeout(properties.totalAttemptTimeout())
                .apiCallAttemptTimeout(properties.requestTimeout())
                .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                .build();

        SdkHttpClient httpClient = UrlConnectionHttpClient.builder()
                .socketTimeout(properties.requestTimeout())
                .connectionTimeout(properties.requestTimeout())
                .build();

        return S3Client.builder()
                .endpointOverride(URI.create(properties.endpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())
                ))
                .region(Region.of(properties.region()))
                .serviceConfiguration(serviceConfig)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(overrideConfig)
                .httpClient(httpClient)
                .build();
    }

    private static ExecutorService createUploadExecutor(R2HlsBucketConfig properties) {
        return Executors.newFixedThreadPool(
                properties.maxConcurrentUploads(),
                r -> {
                    Thread t = new Thread(r, "r2-hls-upload-worker");
                    t.setDaemon(true);
                    return t;
                }
        );
    }

    @Override
    public void close() {
        admissionLock.writeLock().lock();
        try {
            if (!isClosed.compareAndSet(false, true)) {
                return;
            }
        } finally {
            admissionLock.writeLock().unlock();
        }

        long shutdownTimeoutSec = Math.max(1L, properties.requestTimeout().toSeconds() + 5L);

        if (ownsExecutor && uploadExecutor != null) {
            uploadExecutor.shutdown();
            boolean terminated = false;
            try {
                terminated = uploadExecutor.awaitTermination(shutdownTimeoutSec, TimeUnit.SECONDS);
                if (!terminated) {
                    uploadExecutor.shutdownNow();
                    terminated = uploadExecutor.awaitTermination(Math.min(shutdownTimeoutSec, 5L), TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                uploadExecutor.shutdownNow();
            }
        }

        tryCloseS3ClientIfShutdownAndDrained();
    }
}

