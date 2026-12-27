package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Routing coordinator isolating {@link HlsStorageDestination#PUBLIC_HLS} and
 * {@link HlsStorageDestination#PRIVATE_HLS} buckets over {@link R2HlsPackageStorageAdapter}
 * without duplicating upload/retry/SHA-256 verification logic or performing remote DELETE.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.hybrid.storage", name = "enabled", havingValue = "true")
public class R2HlsDualDestinationStorageAdapter implements HlsDualDestinationStoragePort, AutoCloseable {

    /**
     * Immutable edge/browser cache policy applied strictly to immutable attempt/version-scoped
     * {@code PUBLIC_HLS} artifacts ({@code objects/hls/{assetId}/v{ver}/{packageUuid}/...}).
     */
    public static final String PUBLIC_IMMUTABLE_CACHE_CONTROL = "public, max-age=31536000, immutable";

    /**
     * Fail-closed non-public cache policy applied to {@code PRIVATE_HLS} bucket uploads so private
     * artifacts can never inherit public immutable caching.
     */
    public static final String PRIVATE_NO_STORE_CACHE_CONTROL = "private, no-store";

    private final HybridR2HlsStorageProperties properties;
    private final R2HlsBucketClient publicAdapter;
    private final R2HlsBucketClient privateAdapter;

    @Autowired
    public R2HlsDualDestinationStorageAdapter(HybridR2HlsStorageProperties properties) {
        this.properties = Objects.requireNonNull(properties, "HybridR2HlsStorageProperties cannot be null.");
        this.publicAdapter = new R2HlsBucketClient(properties.publicHls(), PUBLIC_IMMUTABLE_CACHE_CONTROL);
        try {
            this.privateAdapter = new R2HlsBucketClient(properties.privateHls(), PRIVATE_NO_STORE_CACHE_CONTROL);
        } catch (RuntimeException ex) {
            try {
                this.publicAdapter.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    public R2HlsDualDestinationStorageAdapter(
            HybridR2HlsStorageProperties properties,
            S3Client publicS3Client,
            S3Client privateS3Client
    ) {
        this.properties = Objects.requireNonNull(properties, "HybridR2HlsStorageProperties cannot be null.");
        Objects.requireNonNull(publicS3Client, "publicS3Client cannot be null.");
        Objects.requireNonNull(privateS3Client, "privateS3Client cannot be null.");
        this.publicAdapter = new R2HlsBucketClient(properties.publicHls(), publicS3Client, PUBLIC_IMMUTABLE_CACHE_CONTROL);
        try {
            this.privateAdapter = new R2HlsBucketClient(properties.privateHls(), privateS3Client, PRIVATE_NO_STORE_CACHE_CONTROL);
        } catch (RuntimeException ex) {
            try {
                this.publicAdapter.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    @Override
    public String configuredBucketFor(HlsStorageDestination destination) {
        Objects.requireNonNull(destination, "destination cannot be null.");
        return adapterFor(destination).configuredBucket();
    }

    @Override
    public Optional<String> resolvePublicCdnBaseUrl() {
        return properties.publicCdnBaseUrl();
    }

    @Override
    public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        R2HlsBucketClient target = adapterFor(command.destination());
        return target.uploadTypedPackage(command);
    }

    @Override
    public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        R2HlsBucketClient target = adapterFor(command.destination());
        return target.verifyTypedRemotePackage(command);
    }

    @Override
    public void putImmutablePublicTextArtifact(
            StorageKey objectKey,
            byte[] contentBytes,
            MimeType contentType,
            String cacheControl
    ) {
        Objects.requireNonNull(objectKey, "objectKey cannot be null.");
        String raw = objectKey.value();
        if (!HlsPackageKeyValidator.isAllowedPublicTextArtifactKey(raw)) {
            throw new IllegalArgumentException(
                    "Immutable public artifact key must reside under 'objects/hls/', 'hls/v/', 'hls/a/', or 'objects/subtitles/': " + raw
            );
        }
        publicAdapter.putImmutableObjectBytes(objectKey, contentBytes, contentType, cacheControl);
    }

    @Override
    public void putImmutableTypedArtifact(
            HlsStorageDestination destination,
            String bucketName,
            HlsTypedArtifactDescriptor descriptor,
            Path localFilePath,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(destination, "destination cannot be null.");
        Objects.requireNonNull(descriptor, "descriptor cannot be null.");
        Objects.requireNonNull(localFilePath, "localFilePath cannot be null.");
        R2HlsBucketClient target = adapterFor(destination);
        target.putImmutableTypedArtifactFromFile(bucketName, descriptor, localFilePath, abortCheck);
    }

    @Override
    public HlsRenditionUploadResult uploadImmutableRendition(HlsRenditionUploadCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        R2HlsBucketClient target = adapterFor(command.destination());
        return target.uploadImmutableRendition(command);
    }

    @Override
    public HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        R2HlsBucketClient target = adapterFor(command.destination());
        return target.inspectRemoteRendition(command);
    }

    @Override
    public RemoteObjectDigestResult inspectRemoteObjectDigest(
            HlsStorageDestination destination,
            String bucketName,
            StorageKey objectKey,
            ContentHash expectedSha256
    ) {
        Objects.requireNonNull(destination, "destination cannot be null.");
        R2HlsBucketClient target = adapterFor(destination);
        return target.inspectRemoteObjectDigest(bucketName, objectKey, expectedSha256);
    }

    @Override
    public HlsStorageCapabilityProbeResult verifyBucketWriteReadDeleteCapability(
            HlsStorageDestination destination,
            BooleanSupplier abortCheck
    ) {
        Objects.requireNonNull(destination, "destination cannot be null.");
        R2HlsBucketClient target = adapterFor(destination);
        return target.verifyWriteReadDeleteCapability(destination, abortCheck);
    }

    @Override
    public HlsTypedPackageVerification copyTypedPackageNonDestructively(
            HlsTypedPackageManifest expectedSourceManifest,
            HlsStorageDestination targetDestination,
            StorageKey targetPrefix
    ) {
        return copyTypedPackageNonDestructively(expectedSourceManifest, targetDestination, targetPrefix, () -> true);
    }

    @Override
    public HlsTypedPackageVerification copyTypedPackageNonDestructively(
            HlsTypedPackageManifest expectedSourceManifest,
            HlsStorageDestination targetDestination,
            StorageKey targetPrefix,
            BooleanSupplier leaseKeepAlive
    ) {
        Objects.requireNonNull(expectedSourceManifest, "expectedSourceManifest cannot be null.");
        Objects.requireNonNull(targetDestination, "targetDestination cannot be null.");
        Objects.requireNonNull(targetPrefix, "targetPrefix cannot be null.");
        BooleanSupplier keepAlive = leaseKeepAlive != null ? leaseKeepAlive : () -> true;
        BooleanSupplier abortCheck = () -> Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean();
        requireLeaseAlive(keepAlive, "before source package verification");

        HlsTypedPackageIdentity srcIdentity = expectedSourceManifest.identity();
        HlsStorageDestination sourceDestination = srcIdentity.destination();
        StorageKey sourcePrefix = srcIdentity.basePrefix();
        if (sourceDestination == targetDestination && sourcePrefix.equals(targetPrefix)) {
            throw new IllegalArgumentException("Source and target package prefixes cannot be identical.");
        }

        R2HlsBucketClient source = adapterFor(sourceDestination);
        R2HlsBucketClient target = adapterFor(targetDestination);
        String sourceBucket = source.configuredBucket();
        String targetBucket = target.configuredBucket();

        // 1. Verify exact source key set, counts, byte sizes, and SHA-256 digests via GET BEFORE copy
        source.verifyTypedRemotePackage(
                new HlsTypedRemoteVerificationCommand(sourceDestination, sourceBucket, expectedSourceManifest, true),
                abortCheck
        );
        requireLeaseAlive(keepAlive, "after source package verification");

        // 2. Construct validated destination manifest matching expected target prefix & identity
        var parsedTarget = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(
                srcIdentity.packageMode(),
                targetPrefix
        );
        if (parsedTarget.keyFormat() == HlsStorageKeyFormat.V1
                && (!srcIdentity.assetId().equals(parsedTarget.assetId())
                        || parsedTarget.versionNumber() != srcIdentity.versionNumber())) {
            throw new IllegalArgumentException(
                    "Target prefix assetId/versionNumber does not match source package identity."
            );
        }
        HlsTypedPackageIdentity targetIdentity = new HlsTypedPackageIdentity(
                srcIdentity.assetId(),
                srcIdentity.versionNumber(),
                parsedTarget.packageUuid(),
                srcIdentity.packageMode(),
                targetDestination,
                srcIdentity.providerId(),
                parsedTarget.basePrefix(),
                parsedTarget.entryManifestKey()
        );
        List<HlsTypedArtifactDescriptor> targetDescriptors = new ArrayList<>(expectedSourceManifest.orderedArtifacts().size());
        for (HlsTypedArtifactDescriptor srcDesc : expectedSourceManifest.orderedArtifacts()) {
            StorageKey dstKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                    srcIdentity.packageMode(),
                    parsedTarget.basePrefix(),
                    srcDesc.relativePath()
            );
            targetDescriptors.add(new HlsTypedArtifactDescriptor(
                    srcIdentity.packageMode(),
                    srcDesc.relativePath(),
                    dstKey,
                    srcDesc.sizeBytes(),
                    srcDesc.sha256(),
                    srcDesc.artifactType(),
                    srcDesc.contentType(),
                    srcDesc.uploadStage()
            ));
        }
        HlsTypedPackageManifest targetManifest = new HlsTypedPackageManifest(
                targetIdentity,
                targetDescriptors,
                expectedSourceManifest.renditionsSummaryJson()
        );

        // 3. Stream-copy Stage 1 (init + media segments), then Stage 2/3 manifests with lease fencing per artifact and chunk
        for (int i = 0; i < expectedSourceManifest.orderedArtifacts().size(); i++) {
            requireLeaseAlive(keepAlive, "before artifact copy #" + i);
            HlsTypedArtifactDescriptor srcDesc = expectedSourceManifest.orderedArtifacts().get(i);
            HlsTypedArtifactDescriptor dstDesc = targetDescriptors.get(i);
            target.copyArtifactFromAdapterStreaming(source, srcDesc.objectKey(), dstDesc, abortCheck);
        }

        requireLeaseAlive(keepAlive, "before remote destination verification");
        // 4. Independently verify target bucket prefix key set, counts, sizes, and full SHA-256 digests
        HlsTypedPackageVerification verified = target.verifyTypedRemotePackage(
                new HlsTypedRemoteVerificationCommand(targetDestination, targetBucket, targetManifest, true),
                abortCheck
        );
        requireLeaseAlive(keepAlive, "after remote destination verification");
        return verified;
    }

    private static void requireLeaseAlive(BooleanSupplier keepAlive, String stage) {
        if (Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean()) {
            throw new IllegalStateException("Transition copy lease expired or superseded " + stage + ".");
        }
    }

    private R2HlsBucketClient adapterFor(HlsStorageDestination destination) {
        return switch (destination) {
            case PUBLIC_HLS -> publicAdapter;
            case PRIVATE_HLS -> privateAdapter;
        };
    }

    @PreDestroy
    @Override
    public void close() {
        RuntimeException closeFailure = null;
        try {
            publicAdapter.close();
        } catch (RuntimeException ex) {
            closeFailure = ex;
        }
        try {
            privateAdapter.close();
        } catch (RuntimeException ex) {
            if (closeFailure == null) {
                closeFailure = ex;
            } else {
                closeFailure.addSuppressed(ex);
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }
}
