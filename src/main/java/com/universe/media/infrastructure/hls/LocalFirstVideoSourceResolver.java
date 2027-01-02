package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.MediaAssetVersionContentHashMismatchException;
import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectNotFoundException;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.UnsupportedHlsSourceMediaException;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.DirectLocalSourceFileResolver;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.StorageKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Canonical Local-First video source resolver (MS08-VIDEO-LEGACY-RETIREMENT02 EX-03).
 *
 * <p>Reads original local MP4 master files directly in place (zero copy, zero cloud MP4 download),
 * verifies exact byte length and streaming 8 KiB SHA-256, and returns a non-deleting
 * {@link ReadOnlyDirectLocalSourceScope} with post-encode stability checks. Fails closed on any
 * non-local-first / retired remote video storage provider.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.packaging", name = "enabled", havingValue = "true")
public class LocalFirstVideoSourceResolver implements MediaVideoSourceDownloadPort {

    static final int STREAM_BUFFER_SIZE = 1024 * 1024;
    private static final String REQUIRED_VIDEO_MIME = "video/mp4";
    private static final AtomicLong FULL_HASH_EXECUTIONS = new AtomicLong(0L);
    private static final AtomicLong CACHED_HASH_REUSES = new AtomicLong(0L);
    private static final AtomicLong TOTAL_HASHED_BYTES = new AtomicLong(0L);

    public static long fullHashExecutionCount() { return FULL_HASH_EXECUTIONS.get(); }
    public static long cachedHashReuseCount() { return CACHED_HASH_REUSES.get(); }
    public static long totalHashedBytes() { return TOTAL_HASHED_BYTES.get(); }
    public static void resetTelemetry() {
        FULL_HASH_EXECUTIONS.set(0L);
        CACHED_HASH_REUSES.set(0L);
        TOTAL_HASHED_BYTES.set(0L);
    }

    /**
     * Returns {@code true} strictly for immutable Worker-managed remote upload files promoted
     * under {@code ref/<assetId>/uploads/<filename>.mp4}. Mutable library files return {@code false}
     * and always execute full pre- and post-encode streaming SHA-256 verification.
     */
    static boolean isImmutableManagedUploadStorageKey(StorageKey storageKey) {
        if (storageKey == null || storageKey.value() == null) {
            return false;
        }
        String raw = storageKey.value().trim();
        if (!raw.startsWith("ref/")) {
            return false;
        }
        int secondSlash = raw.indexOf('/', 4);
        if (secondSlash <= 4 || secondSlash + 1 >= raw.length()) {
            return false;
        }
        String relative = raw.substring(secondSlash + 1);
        return relative.startsWith("uploads/") && !relative.contains("..");
    }

    private final StorageProviderResolverPort storageProviderResolverPort;
    private final HlsSourceDownloadProperties properties;
    private final LongSupplier nanoTimeSupplier;

    @Autowired
    public LocalFirstVideoSourceResolver(
            StorageProviderResolverPort storageProviderResolverPort,
            HlsSourceDownloadProperties properties
    ) {
        this(storageProviderResolverPort, properties, System::nanoTime);
    }

    LocalFirstVideoSourceResolver(
            StorageProviderResolverPort storageProviderResolverPort,
            HlsSourceDownloadProperties properties,
            LongSupplier nanoTimeSupplier
    ) {
        this.storageProviderResolverPort = Objects.requireNonNull(
                storageProviderResolverPort, "StorageProviderResolverPort cannot be null."
        );
        this.properties = Objects.requireNonNull(properties, "HlsSourceDownloadProperties cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
    }

    @Override
    public DownloadedSourceScope downloadVerifiedSource(MediaVideoSourceSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "MediaVideoSourceSnapshot cannot be null.");
        validateVideoSnapshot(snapshot);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "LocalFirstVideoSourceResolver must execute strictly outside any active "
                            + "database transaction (asset [" + snapshot.assetId() + "])."
            );
        }

        BinaryStoragePort storagePort = storageProviderResolverPort.resolve(snapshot.storageProviderId());
        if (!(storagePort instanceof DirectLocalSourceFileResolver directResolver)) {
            throw new UnsupportedHlsSourceMediaException(
                    "Canonical Screen video packaging requires a local-first original MP4 source ('local-source'). "
                            + "Remote cloud video provider [" + snapshot.storageProviderId().value()
                            + "] is retired for asset [" + snapshot.assetId()
                            + "]; reattach the original local MP4 via Local-First or Staged Replacement."
            );
        }
        return verifyDirectLocalSourceInPlace(directResolver, snapshot, properties.totalTimeout(), nanoTimeSupplier);
    }

    private void validateVideoSnapshot(MediaVideoSourceSnapshot snapshot) {
        if (snapshot.mimeType() == null
                || !REQUIRED_VIDEO_MIME.equalsIgnoreCase(snapshot.mimeType().value())) {
            throw new UnsupportedHlsSourceMediaException(
                    "Unsupported video MIME type for HLS packaging: "
                            + (snapshot.mimeType() != null ? snapshot.mimeType().value() : "null")
            );
        }
        if (snapshot.expectedSizeBytes() <= 0L || snapshot.expectedSizeBytes() > properties.maxSourceBytes()) {
            throw new UnsupportedHlsSourceMediaException(
                    "Video source byte size " + snapshot.expectedSizeBytes()
                            + " exceeds configured bounds (1.." + properties.maxSourceBytes() + ")."
            );
        }
        if (snapshot.expectedContentHash() == null) {
            throw new IllegalArgumentException("Video source snapshot requires non-null expectedContentHash.");
        }
    }

    static DownloadedSourceScope verifyOrReuseDirectLocalSourceInAttempt(
            DirectLocalSourceFileResolver directResolver,
            MediaVideoSourceSnapshot snapshot,
            DownloadedSourceScope.VerifiedPhysicalFileEvidence priorEvidenceOrNull,
            Duration verificationTimeout,
            LongSupplier nanoTimeSupplier
    ) {
        if (priorEvidenceOrNull != null
                && priorEvidenceOrNull.realPath() != null
                && priorEvidenceOrNull.verifiedSha256() != null
                && snapshot.expectedContentHash() != null
                && priorEvidenceOrNull.verifiedSha256().equals(snapshot.expectedContentHash())
                && priorEvidenceOrNull.verifiedSizeBytes() == snapshot.expectedSizeBytes()) {
            try {
                Path directFile = directResolver.resolveDirectReadableFile(snapshot.storageKey());
                Path currentReal = directFile.toRealPath();
                if (currentReal.equals(priorEvidenceOrNull.realPath()) && !Files.isSymbolicLink(currentReal)) {
                    BasicFileAttributes curAttrs = Files.readAttributes(
                            currentReal, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                    );
                    boolean fileKeyMatches = priorEvidenceOrNull.fileKey() != null
                            && Objects.equals(priorEvidenceOrNull.fileKey(), curAttrs.fileKey());
                    boolean immutableSameStat = priorEvidenceOrNull.immutableManagedUpload()
                            && curAttrs.isRegularFile()
                            && curAttrs.size() == snapshot.expectedSizeBytes()
                            && Objects.equals(priorEvidenceOrNull.lastModifiedTime(), curAttrs.lastModifiedTime());
                    if (curAttrs.isRegularFile()
                            && curAttrs.size() == snapshot.expectedSizeBytes()
                            && Objects.equals(priorEvidenceOrNull.lastModifiedTime(), curAttrs.lastModifiedTime())
                            && (fileKeyMatches || immutableSameStat)) {
                        CACHED_HASH_REUSES.incrementAndGet();
                        boolean immutable = isImmutableManagedUploadStorageKey(snapshot.storageKey())
                                || priorEvidenceOrNull.immutableManagedUpload();
                        return new ReadOnlyDirectLocalSourceScope(
                                directResolver,
                                currentReal,
                                curAttrs.fileKey(),
                                curAttrs.lastModifiedTime(),
                                snapshot,
                                priorEvidenceOrNull.verifiedSha256(),
                                snapshot.expectedSizeBytes(),
                                directResolver.preserveOriginalOnClose(),
                                immutable,
                                verificationTimeout,
                                nanoTimeSupplier
                        );
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Any stat or identity anomaly immediately falls back to full streaming SHA-256 verification.
            }
        }
        return verifyDirectLocalSourceInPlace(directResolver, snapshot, verificationTimeout, nanoTimeSupplier);
    }

    static DownloadedSourceScope verifyDirectLocalSourceInPlace(
            DirectLocalSourceFileResolver directResolver,
            MediaVideoSourceSnapshot snapshot,
            Duration verificationTimeout,
            LongSupplier nanoTimeSupplier
    ) {
        Path directFile = directResolver.resolveDirectReadableFile(snapshot.storageKey());
        long deadlineNanos = addNanosCapped(nanoTimeSupplier.getAsLong(), verificationTimeout.toNanos());
        long expectedTotal = snapshot.expectedSizeBytes();

        try {
            Path initialRealPath = directFile.toRealPath();
            BasicFileAttributes initialAttrs = Files.readAttributes(
                    initialRealPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (!initialAttrs.isRegularFile() || Files.isSymbolicLink(initialRealPath)) {
                throw new StorageException(
                        "Local-first source is not a safe regular file for asset [" + snapshot.assetId() + "]."
                );
            }
            if (initialAttrs.size() != expectedTotal) {
                throw new StorageException(
                        "Local-first source file size mismatch for asset [" + snapshot.assetId()
                                + "]: expected=" + expectedTotal + ", actual=" + initialAttrs.size()
                );
            }

            ContentHash computedSha256 = streamHashDirectLocalFile(
                    initialRealPath, expectedTotal, snapshot, deadlineNanos, nanoTimeSupplier
            );
            if (!snapshot.expectedContentHash().equals(computedSha256)) {
                throw new MediaAssetVersionContentHashMismatchException(
                        snapshot.assetId(), snapshot.sourceVersionNumber()
                );
            }

            BasicFileAttributes postReadAttrs = Files.readAttributes(
                    initialRealPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (!matchesCapturedFileIdentity(initialAttrs, postReadAttrs, expectedTotal)) {
                throw new MediaAssetVersionContentHashMismatchException(
                        snapshot.assetId(), snapshot.sourceVersionNumber()
                );
            }

            return new ReadOnlyDirectLocalSourceScope(
                    directResolver,
                    initialRealPath,
                    initialAttrs.fileKey(),
                    initialAttrs.lastModifiedTime(),
                    snapshot,
                    computedSha256,
                    expectedTotal,
                    directResolver.preserveOriginalOnClose(),
                    isImmutableManagedUploadStorageKey(snapshot.storageKey()),
                    verificationTimeout,
                    nanoTimeSupplier
            );
        } catch (MediaAssetVersionContentHashMismatchException | StorageException e) {
            throw e;
        } catch (IOException e) {
            throw new StorageException(
                    "Local I/O failure verifying local-first source media for asset [" + snapshot.assetId() + "]: "
                            + e.getMessage(),
                    e
            );
        }
    }

    private static ContentHash streamHashDirectLocalFile(
            Path directFile,
            long expectedTotal,
            MediaVideoSourceSnapshot snapshot,
            long deadlineNanos,
            LongSupplier nanoTimeSupplier
    ) throws IOException {
        MessageDigest digest = createSha256Digest();
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long totalRead = 0L;

        try (InputStream in = Files.newInputStream(directFile, StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                checkInterruptedAndDeadline(snapshot, deadlineNanos, nanoTimeSupplier);
                digest.update(buffer, 0, read);
                totalRead += read;
                if (totalRead > expectedTotal) {
                    throw new MediaAssetVersionContentHashMismatchException(
                            snapshot.assetId(), snapshot.sourceVersionNumber()
                    );
                }
            }
        }

        if (totalRead != expectedTotal) {
            throw new MediaAssetVersionContentHashMismatchException(
                    snapshot.assetId(), snapshot.sourceVersionNumber()
            );
        }

        FULL_HASH_EXECUTIONS.incrementAndGet();
        TOTAL_HASHED_BYTES.addAndGet(totalRead);
        return ContentHash.of(HexFormat.of().formatHex(digest.digest()).toLowerCase(Locale.ROOT));
    }

    private static boolean matchesCapturedFileIdentity(
            BasicFileAttributes initialAttrs,
            BasicFileAttributes currentAttrs,
            long expectedSizeBytes
    ) {
        if (currentAttrs == null || !currentAttrs.isRegularFile()) {
            return false;
        }
        if (currentAttrs.size() != expectedSizeBytes) {
            return false;
        }
        if (initialAttrs.fileKey() != null && !Objects.equals(initialAttrs.fileKey(), currentAttrs.fileKey())) {
            return false;
        }
        return Objects.equals(initialAttrs.lastModifiedTime(), currentAttrs.lastModifiedTime());
    }

    static void checkInterruptedAndDeadline(
            MediaVideoSourceSnapshot snapshot,
            long deadlineNanos,
            LongSupplier nanoTimeSupplier
    ) {
        if (Thread.currentThread().isInterrupted()) {
            throw new StorageException("Source verification interrupted for asset [" + snapshot.assetId() + "].");
        }
        if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
            throw new StorageException("Source verification timed out for asset [" + snapshot.assetId() + "].");
        }
    }

    static long addNanosCapped(long startNanos, long deltaNanos) {
        if (deltaNanos <= 0L) {
            return startNanos;
        }
        return startNanos + deltaNanos;
    }

    static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable.", e);
        }
    }

    /**
     * Non-deleting {@link DownloadedSourceScope} pointing directly at an owner-managed local-first
     * source file. Closing marks it closed and NEVER mutates or deletes the original file.
     */
    static final class ReadOnlyDirectLocalSourceScope implements DownloadedSourceScope {

        private final DirectLocalSourceFileResolver directResolver;
        private final Path sourceFile;
        private final Object initialFileKey;
        private final FileTime initialLastModifiedTime;
        private final MediaVideoSourceSnapshot snapshot;
        private final ContentHash verifiedSha256;
        private final long verifiedSizeBytes;
        private final boolean immutableManagedUpload;
        private final Duration verificationTimeout;
        private final LongSupplier nanoTimeSupplier;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        ReadOnlyDirectLocalSourceScope(
                DirectLocalSourceFileResolver directResolver,
                Path sourceFile,
                Object initialFileKey,
                FileTime initialLastModifiedTime,
                MediaVideoSourceSnapshot snapshot,
                ContentHash verifiedSha256,
                long verifiedSizeBytes,
                boolean preserveOriginalOnClose,
                boolean immutableManagedUpload,
                Duration verificationTimeout,
                LongSupplier nanoTimeSupplier
        ) {
            this.directResolver = Objects.requireNonNull(directResolver, "directResolver cannot be null.");
            this.sourceFile = Objects.requireNonNull(sourceFile, "sourceFile cannot be null.");
            this.initialFileKey = initialFileKey;
            this.initialLastModifiedTime = Objects.requireNonNull(
                    initialLastModifiedTime, "initialLastModifiedTime cannot be null."
            );
            this.snapshot = Objects.requireNonNull(snapshot, "snapshot cannot be null.");
            this.verifiedSha256 = Objects.requireNonNull(verifiedSha256, "verifiedSha256 cannot be null.");
            this.verifiedSizeBytes = verifiedSizeBytes;
            if (!preserveOriginalOnClose) {
                throw new IllegalArgumentException(
                        "ReadOnlyDirectLocalSourceScope requires preserveOriginalOnClose=true."
                );
            }
            this.immutableManagedUpload = immutableManagedUpload;
            this.verificationTimeout = Objects.requireNonNull(verificationTimeout, "verificationTimeout cannot be null.");
            this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        }

        @Override
        public Path sourceFile() {
            if (closed.get()) {
                throw new IllegalStateException("DownloadedSourceScope has already been closed.");
            }
            return sourceFile;
        }

        @Override
        public MediaVideoSourceSnapshot snapshot() {
            return snapshot;
        }

        @Override
        public ContentHash verifiedSha256() {
            return verifiedSha256;
        }

        @Override
        public long verifiedSizeBytes() {
            return verifiedSizeBytes;
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public Optional<VerifiedPhysicalFileEvidence> physicalFileEvidence() {
            return Optional.of(new VerifiedPhysicalFileEvidence(
                    sourceFile,
                    initialFileKey,
                    initialLastModifiedTime,
                    verifiedSizeBytes,
                    verifiedSha256,
                    immutableManagedUpload
            ));
        }

        @Override
        public boolean requiresPostEncodeStabilityCheck() {
            return true;
        }

        @Override
        public void verifySourceUnchanged() {
            if (closed.get()) {
                throw new IllegalStateException("DownloadedSourceScope has already been closed.");
            }
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException(
                        "Post-encode local-first source verification must run strictly outside any DB transaction."
                );
            }

            final Path currentFile;
            try {
                currentFile = directResolver.resolveDirectReadableFile(snapshot.storageKey());
            } catch (StorageObjectNotFoundException notFound) {
                throw notFound;
            } catch (IllegalArgumentException unsafePathOrLink) {
                throw new MediaAssetVersionContentHashMismatchException(
                        snapshot.assetId(), snapshot.sourceVersionNumber()
                );
            }

            long deadlineNanos = addNanosCapped(nanoTimeSupplier.getAsLong(), verificationTimeout.toNanos());
            try {
                Path currentReal = currentFile.toRealPath();
                if (!currentReal.equals(sourceFile)) {
                    throw new MediaAssetVersionContentHashMismatchException(
                            snapshot.assetId(), snapshot.sourceVersionNumber()
                    );
                }

                BasicFileAttributes currentAttrs = Files.readAttributes(
                        currentReal, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                );
                if (!currentAttrs.isRegularFile()
                        || Files.isSymbolicLink(currentReal)
                        || currentAttrs.size() != verifiedSizeBytes
                        || (initialFileKey != null && !Objects.equals(initialFileKey, currentAttrs.fileKey()))
                        || !Objects.equals(initialLastModifiedTime, currentAttrs.lastModifiedTime())) {
                    throw new MediaAssetVersionContentHashMismatchException(
                            snapshot.assetId(), snapshot.sourceVersionNumber()
                    );
                }

                // DEF-11: For immutable Worker-managed uploads (sources/uploads/) whose canonical realPath,
                // regular-file type, non-symlink check, OS inode/fileKey (when provided by POSIX FS),
                // exact byte size, and mtime remain identical to the pre-encode cryptographically verified
                // snapshot in the same attempt, skip redundant multi-GB post-encode re-hashing.
                // Mutable/external library files ALWAYS execute full post-encode streaming SHA-256 verification.
                if (immutableManagedUpload) {
                    CACHED_HASH_REUSES.incrementAndGet();
                    return;
                }

                ContentHash rehashed = streamHashDirectLocalFile(
                        currentReal, verifiedSizeBytes, snapshot, deadlineNanos, nanoTimeSupplier
                );
                if (!verifiedSha256.equals(rehashed)) {
                    throw new MediaAssetVersionContentHashMismatchException(
                            snapshot.assetId(), snapshot.sourceVersionNumber()
                    );
                }

                BasicFileAttributes finalAttrs = Files.readAttributes(
                        currentReal, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                );
                if (!finalAttrs.isRegularFile()
                        || finalAttrs.size() != verifiedSizeBytes
                        || (initialFileKey != null && !Objects.equals(initialFileKey, finalAttrs.fileKey()))
                        || !Objects.equals(initialLastModifiedTime, finalAttrs.lastModifiedTime())) {
                    throw new MediaAssetVersionContentHashMismatchException(
                            snapshot.assetId(), snapshot.sourceVersionNumber()
                    );
                }
            } catch (MediaAssetVersionContentHashMismatchException | StorageException e) {
                throw e;
            } catch (IOException e) {
                throw new StorageException(
                        "Local I/O failure re-verifying local-first source media for asset [" + snapshot.assetId()
                                + "]: " + e.getMessage(),
                        e
                );
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
