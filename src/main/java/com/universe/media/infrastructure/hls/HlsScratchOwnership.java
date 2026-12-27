package com.universe.media.infrastructure.hls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Cross-process OS kernel file-lock and metadata sidecar coordinator for KiemLai Media
 * HLS download/packaging scratch resources (MS-08 HLS-2B3C3A1).
 *
 * <p><strong>Why sidecar files outside {@code hls-pkg-*}:</strong>
 * Sibling marker/lock files named {@code .hls-src-<id>.owner.lock} (in {@code tempRootDir})
 * and {@code .hls-pkg-<id>.owner.lock} (in {@code scratchRootDir}) never pollute the inside
 * of an {@code hls-pkg-*} directory verified by {@code LocalHlsPackageVerifier} or inventoried
 * by {@code LocalHlsPackageInventory}, and remain unchanged across {@code .mp4.part -> .mp4}
 * source promotion without any lock-release window.
 *
 * <p><strong>Windows mandatory-lock &amp; POSIX {@code close()} safety:</strong>
 * <ul>
 *   <li>Metadata header is stored in bytes {@code [0, 4096)} and never exceeds 4096 bytes.</li>
 *   <li>Kernel {@link FileChannel#tryLock(long, long, boolean)} is acquired at byte range
 *       {@code [16384, 17408)}, which overlaps whole-file locks {@code [0, Long.MAX_VALUE)}
 *       while allowing non-blocking diagnostic header reads without Windows mandatory-lock
 *       read errors.</li>
 *   <li>An in-JVM registry of canonical lock paths and filesystem {@code fileKey()}s ensures
 *       same-JVM callers fail closed on overlap and never open/close a second {@code FileChannel}
 *       on an active POSIX inode (where POSIX {@code fcntl} would drop all process locks on close).</li>
 * </ul>
 */
public final class HlsScratchOwnership {

    private static final Logger log = LoggerFactory.getLogger(HlsScratchOwnership.class);

    static final String SOURCE_STEM_PREFIX = "hls-src-";
    static final String PACKAGING_STEM_PREFIX = "hls-pkg-";
    static final String SOURCE_PART_SUFFIX = ".mp4.part";
    static final String SOURCE_VERIFIED_SUFFIX = ".mp4";
    static final String AUDIO_PART_SUFFIX = ".audio.part";
    static final String AUDIO_VERIFIED_SUFFIX = ".audio";
    static final String MARKER_PREFIX = ".";
    static final String MARKER_SUFFIX = ".owner.lock";
    static final int MARKER_SCHEMA_VERSION = 1;
    static final int MAX_MARKER_BYTES = 4096;
    static final long LOCK_REGION_OFFSET = 16_384L;
    static final long LOCK_REGION_LENGTH = 1_024L;

    private static final Pattern SAFE_STEM_PATTERN = Pattern.compile("^(hls-src-|hls-pkg-)[A-Za-z0-9._-]{1,160}$");
    private static final Pattern SAFE_HOST_CHARS = Pattern.compile("[^A-Za-z0-9._-]");

    public enum ScratchResourceKind {
        SOURCE_DOWNLOAD(SOURCE_STEM_PREFIX, false),
        PACKAGING_ATTEMPT(PACKAGING_STEM_PREFIX, true);

        private final String requiredPrefix;
        private final boolean subprocessPossible;

        ScratchResourceKind(String requiredPrefix, boolean subprocessPossible) {
            this.requiredPrefix = requiredPrefix;
            this.subprocessPossible = subprocessPossible;
        }

        public String requiredPrefix() {
            return requiredPrefix;
        }

        public boolean subprocessPossible() {
            return subprocessPossible;
        }
    }

    public enum FailureReason {
        LOCK_HELD_BY_OTHER_PROCESS,
        SAME_JVM_LOCK_OVERLAP,
        UNSUPPORTED_FILESYSTEM_LOCK,
        LOCK_IO_FAILURE,
        UNSAFE_PATH_OR_LINK,
        MARKER_ALREADY_EXISTS,
        MARKER_MISSING,
        MARKER_MALFORMED
    }

    public enum LockProbeStatus {
        ACTIVE_IN_CURRENT_JVM,
        ACTIVE_EXTERNAL_PROCESS,
        RELEASED,
        PROBE_FAILED
    }

    public record OwnershipMarker(
            int schemaVersion,
            ScratchResourceKind kind,
            String stem,
            UUID instanceId,
            long pid,
            Instant acquiredAt,
            String hostLabel,
            UUID assetId,
            boolean subprocessPossible
    ) {
    }

    public record LockProbeResult(
            LockProbeStatus status,
            OwnershipMarker parsedMarker,
            boolean markerPresent,
            boolean markerMalformed,
            FailureReason failureReason,
            String diagnosticDetail
    ) {
    }

    public static final class ScratchOwnershipException extends IOException {
        private final FailureReason reason;

        public ScratchOwnershipException(FailureReason reason, String message) {
            super(message);
            this.reason = Objects.requireNonNull(reason, "reason cannot be null.");
        }

        public ScratchOwnershipException(FailureReason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = Objects.requireNonNull(reason, "reason cannot be null.");
        }

        public FailureReason reason() {
            return reason;
        }
    }

    interface LockBackend {
        HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes) throws IOException;

        HeldLockHandle openExistingAndLockExclusive(Path lockFile) throws IOException;

        ProbeChannel openForProbe(Path lockFile) throws IOException;
    }

    interface HeldLockHandle {
        FileLock lock();

        Object fileKey();

        void closeChannel() throws IOException;

        default byte[] readHeaderBytes(int maxBytes) throws IOException {
            throw new UnsupportedOperationException("Header read on held lock handle is not implemented.");
        }

        default void overwriteMarkerUnderLock(byte[] markerBytes) throws IOException {
            throw new UnsupportedOperationException("Marker overwrite on held lock handle is not implemented.");
        }
    }

    interface ActiveLeaseRecord {
        OwnershipMarker marker();
    }

    interface ProbeChannel extends AutoCloseable {
        FileLock trySharedLock() throws IOException;

        byte[] readHeaderBytes(int maxBytes) throws IOException;

        @Override
        void close() throws IOException;
    }

    @FunctionalInterface
    interface MarkerDeleter {
        boolean deleteIfExists(Path lockFile) throws IOException;
    }

    private static final LockBackend DEFAULT_BACKEND = new NioLockBackend();
    private static final ConcurrentHashMap<Path, ActiveLeaseRecord> ACTIVE_LEASES_BY_PATH = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, Path> ACTIVE_PATHS_BY_FILE_KEY = new ConcurrentHashMap<>();

    private final LockBackend lockBackend;
    private final MarkerDeleter markerDeleter;
    private final UUID jvmInstanceId;
    private final Clock clock;
    private final String hostLabel;

    public HlsScratchOwnership() {
        this(DEFAULT_BACKEND, Files::deleteIfExists, UUID.randomUUID(), Clock.systemUTC(), resolveHostLabel());
    }

    HlsScratchOwnership(LockBackend lockBackend, UUID jvmInstanceId, Clock clock, String hostLabel) {
        this(lockBackend, Files::deleteIfExists, jvmInstanceId, clock, hostLabel);
    }

    HlsScratchOwnership(
            LockBackend lockBackend,
            MarkerDeleter markerDeleter,
            UUID jvmInstanceId,
            Clock clock,
            String hostLabel
    ) {
        this.lockBackend = Objects.requireNonNull(lockBackend, "lockBackend cannot be null.");
        this.markerDeleter = Objects.requireNonNull(markerDeleter, "markerDeleter cannot be null.");
        this.jvmInstanceId = Objects.requireNonNull(jvmInstanceId, "jvmInstanceId cannot be null.");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
        this.hostLabel = sanitizeHostLabel(hostLabel);
    }

    public OwnershipLease acquireForSourcePart(Path tempRootDir, Path partFile, UUID assetId)
            throws ScratchOwnershipException {
        Objects.requireNonNull(tempRootDir, "tempRootDir cannot be null.");
        Objects.requireNonNull(partFile, "partFile cannot be null.");
        String partName = partFile.getFileName() != null ? partFile.getFileName().toString() : "";
        final String matchedSuffix;
        if (partName.startsWith(SOURCE_STEM_PREFIX) && partName.endsWith(SOURCE_PART_SUFFIX)) {
            matchedSuffix = SOURCE_PART_SUFFIX;
        } else if (partName.startsWith(SOURCE_STEM_PREFIX) && partName.endsWith(AUDIO_PART_SUFFIX)) {
            matchedSuffix = AUDIO_PART_SUFFIX;
        } else {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Source temp file must match hls-src-*.mp4.part or hls-src-*.audio.part: " + partFile
            );
        }
        String stem = partName.substring(0, partName.length() - matchedSuffix.length());
        return acquireNew(ScratchResourceKind.SOURCE_DOWNLOAD, tempRootDir, stem, assetId);
    }

    public OwnershipLease acquireForPackagingAttempt(Path scratchRootDir, Path attemptDir, UUID assetId)
            throws ScratchOwnershipException {
        Objects.requireNonNull(scratchRootDir, "scratchRootDir cannot be null.");
        Objects.requireNonNull(attemptDir, "attemptDir cannot be null.");
        String dirName = attemptDir.getFileName() != null ? attemptDir.getFileName().toString() : "";
        if (!dirName.startsWith(PACKAGING_STEM_PREFIX)) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Packaging attempt directory must match hls-pkg-*: " + attemptDir
            );
        }
        return acquireNew(ScratchResourceKind.PACKAGING_ATTEMPT, scratchRootDir, dirName, assetId);
    }

    /**
     * Acquires exclusive OS-kernel ownership for an existing local checkpoint attempt directory,
     * safely reclaiming an abandoned {@code .owner.lock} marker left behind by an abruptly terminated
     * JVM (kill -9 / OOM / power failure) ONLY when a non-blocking OS kernel {@link FileLock} proves
     * zero live process holds the lock. Never steals ownership from a live same-JVM or external process.
     */
    public OwnershipLease acquireOrReclaimForPackagingCheckpoint(Path scratchRootDir, Path attemptDir, UUID assetId)
            throws ScratchOwnershipException {
        Objects.requireNonNull(scratchRootDir, "scratchRootDir cannot be null.");
        Objects.requireNonNull(attemptDir, "attemptDir cannot be null.");
        String dirName = attemptDir.getFileName() != null ? attemptDir.getFileName().toString() : "";
        if (!dirName.startsWith(PACKAGING_STEM_PREFIX)) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Packaging checkpoint directory must match hls-pkg-*: " + attemptDir
            );
        }
        String validatedStem = validateStem(ScratchResourceKind.PACKAGING_ATTEMPT, dirName);
        Path realRoot = validateDirectoryOutsideWorktree(scratchRootDir, "HLS scratch root (" + ScratchResourceKind.PACKAGING_ATTEMPT + ")");
        Path lockFile = resolveLockFile(realRoot, validatedStem);
        rejectExistingLockPathLinkOrJunction(lockFile);

        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                return acquireNew(ScratchResourceKind.PACKAGING_ATTEMPT, scratchRootDir, validatedStem, assetId);
            } catch (ScratchOwnershipException ex) {
                if (ex.reason() != FailureReason.MARKER_ALREADY_EXISTS) {
                    throw ex;
                }
                // Raced with marker creation; fall through to OS-locked reclaim check below.
            }
        }

        rejectExistingLockPathLinkOrJunction(lockFile);
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw translateAcquireException(lockFile, e);
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Scratch checkpoint lock marker is not a safe regular file: " + lockFile
            );
        }
        if (ACTIVE_LEASES_BY_PATH.containsKey(lockFile)
                || (attrs.fileKey() != null && ACTIVE_PATHS_BY_FILE_KEY.containsKey(attrs.fileKey()))) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch checkpoint ownership already active in current JVM for marker: " + lockFile
            );
        }

        OwnershipMarker marker = new OwnershipMarker(
                MARKER_SCHEMA_VERSION,
                ScratchResourceKind.PACKAGING_ATTEMPT,
                validatedStem,
                jvmInstanceId,
                currentPid(),
                Instant.now(clock),
                hostLabel,
                assetId,
                ScratchResourceKind.PACKAGING_ATTEMPT.subprocessPossible()
        );
        byte[] markerBytes = serializeMarker(marker);

        OwnershipLease lease = new OwnershipLease(lockFile, marker, this::releaseInternal);
        if (ACTIVE_LEASES_BY_PATH.putIfAbsent(lockFile, lease) != null) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch checkpoint ownership already active in current JVM for marker: " + lockFile
            );
        }

        HeldLockHandle handle = null;
        try {
            // Proves via OS kernel tryLock() that no live external process holds the marker.
            handle = lockBackend.openExistingAndLockExclusive(lockFile);
            Object fileKey = handle.fileKey();
            if (fileKey != null && ACTIVE_PATHS_BY_FILE_KEY.putIfAbsent(fileKey, lockFile) != null) {
                throw new ScratchOwnershipException(
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "Scratch checkpoint fileKey already active in current JVM for marker: " + lockFile
                );
            }
            handle.overwriteMarkerUnderLock(markerBytes);
            lease.attachHandle(handle, fileKey);
            log.info("Reclaimed abandoned HLS checkpoint ownership marker [{}] via OS kernel lock.", lockFile.getFileName());
            return lease;
        } catch (Throwable failure) {
            ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
            if (handle != null) {
                if (handle.fileKey() != null) {
                    ACTIVE_PATHS_BY_FILE_KEY.remove(handle.fileKey(), lockFile);
                }
                try {
                    if (handle.lock() != null && handle.lock().isValid()) {
                        handle.lock().release();
                    }
                } catch (IOException releaseEx) {
                    failure.addSuppressed(releaseEx);
                }
                try {
                    handle.closeChannel();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw translateAcquireException(lockFile, failure);
        }
    }

    OwnershipLease acquireNew(
            ScratchResourceKind kind,
            Path configuredRootDir,
            String stem,
            UUID assetId
    ) throws ScratchOwnershipException {
        Objects.requireNonNull(kind, "kind cannot be null.");
        Objects.requireNonNull(configuredRootDir, "configuredRootDir cannot be null.");
        String validatedStem = validateStem(kind, stem);
        Path realRoot = validateDirectoryOutsideWorktree(configuredRootDir, "HLS scratch root (" + kind + ")");
        Path lockFile = resolveLockFile(realRoot, validatedStem);
        rejectExistingLockPathLinkOrJunction(lockFile);

        OwnershipMarker marker = new OwnershipMarker(
                MARKER_SCHEMA_VERSION,
                kind,
                validatedStem,
                jvmInstanceId,
                currentPid(),
                Instant.now(clock),
                hostLabel,
                assetId,
                kind.subprocessPossible()
        );
        byte[] markerBytes = serializeMarker(marker);

        OwnershipLease lease = new OwnershipLease(lockFile, marker, this::releaseInternal);
        if (ACTIVE_LEASES_BY_PATH.putIfAbsent(lockFile, lease) != null) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch ownership already active in current JVM for marker: " + lockFile
            );
        }

        HeldLockHandle handle = null;
        try {
            handle = lockBackend.openNewAndLockExclusive(lockFile, markerBytes);
            Object fileKey = handle.fileKey();
            if (fileKey != null && ACTIVE_PATHS_BY_FILE_KEY.putIfAbsent(fileKey, lockFile) != null) {
                throw new ScratchOwnershipException(
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "Scratch ownership fileKey already active in current JVM for marker: " + lockFile
                );
            }
            lease.attachHandle(handle, fileKey);
            return lease;
        } catch (Throwable failure) {
            ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
            if (handle != null) {
                try {
                    handle.closeChannel();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
                try {
                    Files.deleteIfExists(lockFile);
                } catch (IOException deleteEx) {
                    failure.addSuppressed(deleteEx);
                }
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw translateAcquireException(lockFile, failure);
        }
    }

    /**
     * Acquires an exclusive cross-process recovery lock on an existing {@code hls-src-*.owner.lock}
     * sidecar marker without creating or truncating it, and validates the marker payload while the
     * exclusive lock is held (MS-08 HLS-2B3C3B1).
     */
    public RecoveryOwnershipLease acquireForSourcePartRecovery(Path configuredRootDir, String stem)
            throws ScratchOwnershipException {
        Objects.requireNonNull(configuredRootDir, "configuredRootDir cannot be null.");
        String validatedStem = validateStem(ScratchResourceKind.SOURCE_DOWNLOAD, stem);
        Path realRoot = validateDirectoryOutsideWorktree(configuredRootDir, "HLS source recovery root");
        Path lockFile = resolveLockFile(realRoot, validatedStem);

        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new ScratchOwnershipException(
                    FailureReason.MARKER_MISSING,
                    "Missing ownership marker for source recovery: " + lockFile
            );
        }
        rejectExistingLockPathLinkOrJunction(lockFile);

        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw translateAcquireException(lockFile, e);
        }
        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Scratch lock marker is not a safe regular file: " + lockFile
            );
        }
        if (ACTIVE_LEASES_BY_PATH.containsKey(lockFile)
                || (attrs.fileKey() != null && ACTIVE_PATHS_BY_FILE_KEY.containsKey(attrs.fileKey()))) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch ownership already active in current JVM for marker: " + lockFile
            );
        }

        RecoveryOwnershipLease lease = new RecoveryOwnershipLease(lockFile, this::releaseRecoveryInternal);
        if (ACTIVE_LEASES_BY_PATH.putIfAbsent(lockFile, lease) != null) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch ownership already active in current JVM for marker: " + lockFile
            );
        }

        HeldLockHandle handle = null;
        try {
            handle = lockBackend.openExistingAndLockExclusive(lockFile);
            Object fileKey = handle.fileKey();
            if (fileKey != null && ACTIVE_PATHS_BY_FILE_KEY.putIfAbsent(fileKey, lockFile) != null) {
                throw new ScratchOwnershipException(
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "Scratch ownership fileKey already active in current JVM for marker: " + lockFile
                );
            }
            byte[] headerBytes = handle.readHeaderBytes(MAX_MARKER_BYTES);
            OwnershipMarker parsed = parseAndValidateMarker(
                    headerBytes,
                    ScratchResourceKind.SOURCE_DOWNLOAD,
                    validatedStem
            ).orElseThrow(() -> new ScratchOwnershipException(
                    FailureReason.MARKER_MALFORMED,
                    "Malformed or mismatched source ownership marker: " + lockFile
            ));
            lease.attachHandle(handle, fileKey, parsed);
            return lease;
        } catch (Throwable failure) {
            ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
            if (handle != null) {
                if (handle.fileKey() != null) {
                    ACTIVE_PATHS_BY_FILE_KEY.remove(handle.fileKey(), lockFile);
                }
                try {
                    if (handle.lock() != null && handle.lock().isValid()) {
                        handle.lock().release();
                    }
                } catch (IOException releaseEx) {
                    failure.addSuppressed(releaseEx);
                }
                try {
                    handle.closeChannel();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw translateAcquireException(lockFile, failure);
        }
    }

    /**
     * Attempts to re-acquire an existing marker file exclusively (intended for cross-process
     * contention and recovery verification). Fails closed if locked by the same JVM, locked by
     * another OS process, symlinked/junctioned, or unsupported by the filesystem.
     */
    OwnershipLease tryAcquireExistingForTest(Path rootDir, String stem) throws ScratchOwnershipException {
        Path realRoot = validateDirectoryOutsideWorktree(rootDir, "HLS scratch root");
        ScratchResourceKind kind = inferKindFromStem(stem)
                .orElseThrow(() -> new ScratchOwnershipException(
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        "Invalid scratch stem: " + stem
                ));
        String validatedStem = validateStem(kind, stem);
        Path lockFile = resolveLockFile(realRoot, validatedStem);
        rejectExistingLockPathLinkOrJunction(lockFile);

        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw translateAcquireException(lockFile, e);
        }
        if (!attrs.isRegularFile()) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Scratch lock marker is not a regular file: " + lockFile
            );
        }
        if (ACTIVE_LEASES_BY_PATH.containsKey(lockFile)
                || (attrs.fileKey() != null && ACTIVE_PATHS_BY_FILE_KEY.containsKey(attrs.fileKey()))) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch ownership already active in current JVM for marker: " + lockFile
            );
        }

        OwnershipMarker placeholderMarker = new OwnershipMarker(
                MARKER_SCHEMA_VERSION,
                kind,
                validatedStem,
                jvmInstanceId,
                currentPid(),
                Instant.now(clock),
                hostLabel,
                null,
                kind.subprocessPossible()
        );
        OwnershipLease lease = new OwnershipLease(lockFile, placeholderMarker, this::releaseInternal);
        if (ACTIVE_LEASES_BY_PATH.putIfAbsent(lockFile, lease) != null) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Scratch ownership already active in current JVM for marker: " + lockFile
            );
        }

        HeldLockHandle handle = null;
        try {
            handle = lockBackend.openExistingAndLockExclusive(lockFile);
            Object fileKey = handle.fileKey();
            if (fileKey != null && ACTIVE_PATHS_BY_FILE_KEY.putIfAbsent(fileKey, lockFile) != null) {
                throw new ScratchOwnershipException(
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "Scratch ownership fileKey already active in current JVM for marker: " + lockFile
                );
            }
            lease.attachHandle(handle, fileKey);
            return lease;
        } catch (Throwable failure) {
            ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
            if (handle != null) {
                try {
                    handle.closeChannel();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw translateAcquireException(lockFile, failure);
        }
    }

    public LockProbeResult probeLockFile(Path realRoot, Path lockFile, ScratchResourceKind expectedKind, String expectedStem) {
        Objects.requireNonNull(realRoot, "realRoot cannot be null.");
        Objects.requireNonNull(lockFile, "lockFile cannot be null.");

        Path normalizedLock = lockFile.toAbsolutePath().normalize();
        if (!realRoot.equals(normalizedLock.getParent())) {
            return new LockProbeResult(
                    LockProbeStatus.PROBE_FAILED,
                    null,
                    false,
                    false,
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Marker escapes root directory: " + normalizedLock
            );
        }

        BasicFileAttributes attrs;
        try {
            if (Files.isSymbolicLink(normalizedLock)) {
                return new LockProbeResult(
                        LockProbeStatus.PROBE_FAILED,
                        null,
                        true,
                        false,
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        "Marker is a symbolic link: " + normalizedLock
                );
            }
            attrs = Files.readAttributes(normalizedLock, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
                return new LockProbeResult(
                        LockProbeStatus.PROBE_FAILED,
                        null,
                        true,
                        false,
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        "Marker is non-regular, symlink, or reparse entry: " + normalizedLock
                );
            }
            Path realLock = normalizedLock.toRealPath();
            if (!realRoot.equals(realLock.getParent())) {
                return new LockProbeResult(
                        LockProbeStatus.PROBE_FAILED,
                        null,
                        true,
                        false,
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        "Resolved marker parent differs from real root: " + realLock
                );
            }
            normalizedLock = realLock;
        } catch (IOException e) {
            return new LockProbeResult(
                    LockProbeStatus.PROBE_FAILED,
                    null,
                    Files.exists(normalizedLock, LinkOption.NOFOLLOW_LINKS),
                    false,
                    FailureReason.LOCK_IO_FAILURE,
                    "Failed inspecting marker attributes: " + e.getMessage()
            );
        }

        // Check current-JVM registry BEFORE opening any FileChannel to preserve POSIX fcntl locks.
        ActiveLeaseRecord inJvmLease = ACTIVE_LEASES_BY_PATH.get(normalizedLock);
        if (inJvmLease == null && attrs.fileKey() != null) {
            Path mappedPath = ACTIVE_PATHS_BY_FILE_KEY.get(attrs.fileKey());
            if (mappedPath != null) {
                inJvmLease = ACTIVE_LEASES_BY_PATH.get(mappedPath);
            }
        }
        if (inJvmLease != null) {
            return new LockProbeResult(
                    LockProbeStatus.ACTIVE_IN_CURRENT_JVM,
                    inJvmLease.marker(),
                    true,
                    false,
                    null,
                    "Held in-memory by active lease in current JVM"
            );
        }

        try (ProbeChannel probeChannel = lockBackend.openForProbe(normalizedLock)) {
            FileLock sharedLock;
            try {
                sharedLock = probeChannel.trySharedLock();
            } catch (OverlappingFileLockException overlap) {
                return new LockProbeResult(
                        LockProbeStatus.PROBE_FAILED,
                        null,
                        true,
                        false,
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "OverlappingFileLockException probing marker in current JVM"
                );
            } catch (UnsupportedOperationException unsupported) {
                return new LockProbeResult(
                        LockProbeStatus.PROBE_FAILED,
                        null,
                        true,
                        false,
                        FailureReason.UNSUPPORTED_FILESYSTEM_LOCK,
                        "Filesystem does not support FileChannel.tryLock: " + unsupported.getMessage()
                );
            }

            if (sharedLock == null) {
                OwnershipMarker marker = bestEffortReadMarker(probeChannel, expectedKind, expectedStem);
                return new LockProbeResult(
                        LockProbeStatus.ACTIVE_EXTERNAL_PROCESS,
                        marker,
                        true,
                        marker == null,
                        null,
                        "Exclusive OS file lock is actively held by another process"
                );
            }

            try (sharedLock) {
                byte[] headerBytes = probeChannel.readHeaderBytes(MAX_MARKER_BYTES);
                Optional<OwnershipMarker> parsed = parseAndValidateMarker(headerBytes, expectedKind, expectedStem);
                if (parsed.isEmpty()) {
                    return new LockProbeResult(
                            LockProbeStatus.RELEASED,
                            null,
                            true,
                            true,
                            null,
                            "Marker payload is malformed or mismatches target"
                    );
                }
                return new LockProbeResult(
                        LockProbeStatus.RELEASED,
                        parsed.get(),
                        true,
                        false,
                        null,
                        "Exclusive OS file lock is released and marker payload is valid"
                );
            }
        } catch (UnsupportedOperationException unsupported) {
            return new LockProbeResult(
                    LockProbeStatus.PROBE_FAILED,
                    null,
                    true,
                    false,
                    FailureReason.UNSUPPORTED_FILESYSTEM_LOCK,
                    "Unsupported file lock operation: " + unsupported.getMessage()
            );
        } catch (SecurityException security) {
            return new LockProbeResult(
                    LockProbeStatus.PROBE_FAILED,
                    null,
                    true,
                    false,
                    FailureReason.LOCK_IO_FAILURE,
                    "Security exception probing marker: " + security.getMessage()
            );
        } catch (IOException ioe) {
            return new LockProbeResult(
                    LockProbeStatus.PROBE_FAILED,
                    null,
                    true,
                    false,
                    FailureReason.LOCK_IO_FAILURE,
                    "I/O failure probing marker: " + ioe.getMessage()
            );
        }
    }

    private OwnershipMarker bestEffortReadMarker(
            ProbeChannel probeChannel,
            ScratchResourceKind expectedKind,
            String expectedStem
    ) {
        try {
            byte[] headerBytes = probeChannel.readHeaderBytes(MAX_MARKER_BYTES);
            return parseAndValidateMarker(headerBytes, expectedKind, expectedStem).orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private void releaseInternal(OwnershipLease lease, boolean deleteMarkerFile) throws IOException {
        Path lockFile = lease.lockFile();
        HeldLockHandle handle = lease.handle();
        Object fileKey = lease.fileKey();
        IOException failure = null;
        boolean handleWasAlreadyClosed = lease.isLockHandleClosed();

        if (!handleWasAlreadyClosed) {
            try {
                if (handle != null) {
                    try {
                        if (handle.lock() != null && handle.lock().isValid()) {
                            handle.lock().release();
                        }
                    } catch (IOException e) {
                        failure = e;
                    } finally {
                        try {
                            handle.closeChannel();
                        } catch (IOException closeEx) {
                            if (failure == null) {
                                failure = closeEx;
                            } else {
                                failure.addSuppressed(closeEx);
                            }
                        }
                    }
                }
            } finally {
                lease.markLockHandleClosed();
                ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
                if (fileKey != null) {
                    ACTIVE_PATHS_BY_FILE_KEY.remove(fileKey, lockFile);
                }
            }
        }

        if (!deleteMarkerFile) {
            lease.markMarkerHandled();
            if (failure != null) {
                throw failure;
            }
            return;
        }

        try {
            if (handleWasAlreadyClosed) {
                if (!verifyMarkerStillOwnedByReleasedLeaseBeforeRetryDelete(lease)) {
                    lease.markMarkerHandled();
                    if (failure != null) {
                        throw failure;
                    }
                    return;
                }
            } else {
                rejectExistingLockPathLinkOrJunction(lockFile);
            }
            markerDeleter.deleteIfExists(lockFile);
            lease.markMarkerHandled();
        } catch (IOException deleteEx) {
            if (failure == null) {
                failure = deleteEx;
            } else {
                failure.addSuppressed(deleteEx);
            }
        }

        if (failure != null) {
            throw failure;
        }
    }

    private void releaseRecoveryInternal(RecoveryOwnershipLease lease) throws IOException {
        Path lockFile = lease.lockFile();
        HeldLockHandle handle = lease.handle();
        Object fileKey = lease.fileKey();
        IOException failure = null;
        try {
            if (handle != null) {
                try {
                    if (handle.lock() != null && handle.lock().isValid()) {
                        handle.lock().release();
                    }
                } catch (IOException e) {
                    failure = e;
                } finally {
                    try {
                        handle.closeChannel();
                    } catch (IOException closeEx) {
                        if (failure == null) {
                            failure = closeEx;
                        } else {
                            failure.addSuppressed(closeEx);
                        }
                    }
                }
            }
        } finally {
            ACTIVE_LEASES_BY_PATH.remove(lockFile, lease);
            if (fileKey != null) {
                ACTIVE_PATHS_BY_FILE_KEY.remove(fileKey, lockFile);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private boolean verifyMarkerStillOwnedByReleasedLeaseBeforeRetryDelete(OwnershipLease lease)
            throws IOException {
        Path lockFile = lease.lockFile();
        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        rejectExistingLockPathLinkOrJunction(lockFile);

        if (ACTIVE_LEASES_BY_PATH.containsKey(lockFile)) {
            throw new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "Refusing marker deletion retry: marker path re-acquired in current JVM: " + lockFile
            );
        }
        BasicFileAttributes attrs =
                Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Object expectedKey = lease.fileKey();
        if (expectedKey != null && attrs.fileKey() != null && !Objects.equals(expectedKey, attrs.fileKey())) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Refusing marker deletion retry: marker fileKey changed (replaced by another entry): " + lockFile
            );
        }

        try (ProbeChannel probeChannel = lockBackend.openForProbe(lockFile)) {
            FileLock sharedLock;
            try {
                sharedLock = probeChannel.trySharedLock();
            } catch (OverlappingFileLockException overlap) {
                throw new ScratchOwnershipException(
                        FailureReason.SAME_JVM_LOCK_OVERLAP,
                        "Refusing marker deletion retry: overlapping lock in current JVM: " + lockFile,
                        overlap
                );
            } catch (UnsupportedOperationException unsupported) {
                throw new ScratchOwnershipException(
                        FailureReason.UNSUPPORTED_FILESYSTEM_LOCK,
                        "Refusing marker deletion retry: filesystem lock unsupported: " + lockFile,
                        unsupported
                );
            }
            if (sharedLock == null) {
                throw new ScratchOwnershipException(
                        FailureReason.LOCK_HELD_BY_OTHER_PROCESS,
                        "Refusing marker deletion retry: marker is now locked by another process: " + lockFile
                );
            }
            try (sharedLock) {
                byte[] headerBytes = probeChannel.readHeaderBytes(MAX_MARKER_BYTES);
                Optional<OwnershipMarker> parsed = parseAndValidateMarker(
                        headerBytes,
                        lease.marker().kind(),
                        lease.marker().stem()
                );
                if (parsed.isEmpty() || !lease.marker().equals(parsed.get())) {
                    throw new ScratchOwnershipException(
                            FailureReason.UNSAFE_PATH_OR_LINK,
                            "Refusing marker deletion retry: marker payload replaced or corrupted: " + lockFile
                    );
                }
            }
        }
        return true;
    }

    static Path validateDirectoryOutsideWorktree(Path configuredDir, String directoryLabel)
            throws ScratchOwnershipException {
        Objects.requireNonNull(configuredDir, directoryLabel + " cannot be null.");
        try {
            Path normalized = configuredDir.toAbsolutePath().normalize();
            HlsPackagingProperties.validateDirectoryOutsideWorktree(normalized, directoryLabel);
            rejectDirectoryLinkOrJunction(normalized, directoryLabel);
            if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new ScratchOwnershipException(
                        FailureReason.LOCK_IO_FAILURE,
                        directoryLabel + " does not exist: " + normalized
                );
            }
            Path realRoot = normalized.toRealPath();
            HlsPackagingProperties.validateDirectoryOutsideWorktree(realRoot, directoryLabel);
            rejectDirectoryLinkOrJunction(realRoot, directoryLabel);
            if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw new ScratchOwnershipException(
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        directoryLabel + " is not a directory: " + realRoot
                );
            }
            return realRoot;
        } catch (ScratchOwnershipException soe) {
            throw soe;
        } catch (IOException | IllegalArgumentException ex) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    directoryLabel + " failed safety validation: " + ex.getMessage(),
                    ex
            );
        }
    }

    static void rejectDirectoryLinkOrJunction(Path path, String directoryLabel) throws ScratchOwnershipException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(path)) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    directoryLabel + " must not be a symbolic link: " + path
            );
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isOther()) {
                Path realPath = path.toRealPath();
                if (!realPath.toString().equalsIgnoreCase(path.toAbsolutePath().normalize().toString())) {
                    throw new ScratchOwnershipException(
                            FailureReason.UNSAFE_PATH_OR_LINK,
                            directoryLabel + " must not be a junction/reparse alias: " + path + " -> " + realPath
                    );
                }
            }
        } catch (ScratchOwnershipException soe) {
            throw soe;
        } catch (IOException ioe) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Unable to inspect attributes for " + directoryLabel + " [" + path + "]: " + ioe.getMessage(),
                    ioe
            );
        }
    }

    static boolean isUnsafeLinkOrReparseEntry(Path entry, BasicFileAttributes attrs) {
        if (attrs.isSymbolicLink() || Files.isSymbolicLink(entry)) {
            return true;
        }
        if (attrs.isOther()) {
            try {
                Path real = entry.toRealPath();
                return !real.toString().equalsIgnoreCase(entry.toAbsolutePath().normalize().toString());
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    static Path resolveLockFile(Path realRoot, String stem) throws ScratchOwnershipException {
        Path lockFile = realRoot.resolve(MARKER_PREFIX + stem + MARKER_SUFFIX).normalize();
        if (!realRoot.equals(lockFile.getParent())) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Resolved lock marker escapes scratch root: " + lockFile
            );
        }
        return lockFile;
    }

    static Optional<ScratchResourceKind> inferKindFromStem(String stem) {
        if (stem == null) {
            return Optional.empty();
        }
        if (stem.startsWith(SOURCE_STEM_PREFIX)) {
            return Optional.of(ScratchResourceKind.SOURCE_DOWNLOAD);
        }
        if (stem.startsWith(PACKAGING_STEM_PREFIX)) {
            return Optional.of(ScratchResourceKind.PACKAGING_ATTEMPT);
        }
        return Optional.empty();
    }

    static Optional<String> extractStemFromMarkerFileName(String fileName) {
        if (fileName == null || !fileName.startsWith(MARKER_PREFIX) || !fileName.endsWith(MARKER_SUFFIX)) {
            return Optional.empty();
        }
        String stem = fileName.substring(MARKER_PREFIX.length(), fileName.length() - MARKER_SUFFIX.length());
        if (!SAFE_STEM_PATTERN.matcher(stem).matches()) {
            return Optional.empty();
        }
        return Optional.of(stem);
    }

    static Optional<String> extractStemFromSourceFileName(String fileName) {
        if (fileName == null || !fileName.startsWith(SOURCE_STEM_PREFIX)) {
            return Optional.empty();
        }
        String stem;
        if (fileName.endsWith(SOURCE_PART_SUFFIX)) {
            stem = fileName.substring(0, fileName.length() - SOURCE_PART_SUFFIX.length());
        } else if (fileName.endsWith(SOURCE_VERIFIED_SUFFIX)) {
            stem = fileName.substring(0, fileName.length() - SOURCE_VERIFIED_SUFFIX.length());
        } else if (fileName.endsWith(AUDIO_PART_SUFFIX)) {
            stem = fileName.substring(0, fileName.length() - AUDIO_PART_SUFFIX.length());
        } else if (fileName.endsWith(AUDIO_VERIFIED_SUFFIX)) {
            stem = fileName.substring(0, fileName.length() - AUDIO_VERIFIED_SUFFIX.length());
        } else {
            return Optional.empty();
        }
        return SAFE_STEM_PATTERN.matcher(stem).matches() ? Optional.of(stem) : Optional.empty();
    }

    static byte[] serializeMarker(OwnershipMarker marker) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("schema=").append(marker.schemaVersion()).append('\n');
        sb.append("kind=").append(marker.kind().name()).append('\n');
        sb.append("stem=").append(marker.stem()).append('\n');
        sb.append("instanceId=").append(marker.instanceId()).append('\n');
        sb.append("pid=").append(marker.pid()).append('\n');
        sb.append("acquiredAt=").append(marker.acquiredAt()).append('\n');
        sb.append("host=").append(marker.hostLabel()).append('\n');
        sb.append("assetId=").append(marker.assetId() != null ? marker.assetId() : "none").append('\n');
        sb.append("subprocessPossible=").append(marker.subprocessPossible()).append('\n');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_MARKER_BYTES) {
            throw new IllegalStateException("Serialized scratch ownership marker exceeds max bytes: " + bytes.length);
        }
        return bytes;
    }

    static Optional<OwnershipMarker> parseAndValidateMarker(
            byte[] headerBytes,
            ScratchResourceKind expectedKind,
            String expectedStem
    ) {
        if (headerBytes == null || headerBytes.length == 0 || headerBytes.length > MAX_MARKER_BYTES) {
            return Optional.empty();
        }
        String text = new String(headerBytes, StandardCharsets.UTF_8);
        Map<String, String> kv = new LinkedHashMap<>();
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0 || eq == line.length() - 1) {
                return Optional.empty();
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if (kv.putIfAbsent(key, value) != null) {
                return Optional.empty();
            }
        }
        try {
            int schema = Integer.parseInt(kv.getOrDefault("schema", ""));
            if (schema != MARKER_SCHEMA_VERSION) {
                return Optional.empty();
            }
            ScratchResourceKind kind = ScratchResourceKind.valueOf(kv.getOrDefault("kind", ""));
            String stem = kv.get("stem");
            UUID instanceId = UUID.fromString(kv.getOrDefault("instanceId", ""));
            long pid = Long.parseLong(kv.getOrDefault("pid", ""));
            Instant acquiredAt = Instant.parse(kv.getOrDefault("acquiredAt", ""));
            String host = kv.get("host");
            String rawAssetId = kv.get("assetId");
            String rawSubprocess = kv.get("subprocessPossible");
            if (stem == null || host == null || rawAssetId == null
                    || (!"true".equals(rawSubprocess) && !"false".equals(rawSubprocess))) {
                return Optional.empty();
            }
            boolean subprocessPossible = Boolean.parseBoolean(rawSubprocess);
            if (pid <= 0L || !SAFE_STEM_PATTERN.matcher(stem).matches()) {
                return Optional.empty();
            }
            if (expectedKind != null && kind != expectedKind) {
                return Optional.empty();
            }
            if (expectedStem != null && !expectedStem.equals(stem)) {
                return Optional.empty();
            }
            if (subprocessPossible != kind.subprocessPossible()) {
                return Optional.empty();
            }
            UUID assetId = "none".equals(rawAssetId) ? null : UUID.fromString(rawAssetId);
            return Optional.of(new OwnershipMarker(
                    schema,
                    kind,
                    stem,
                    instanceId,
                    pid,
                    acquiredAt,
                    host,
                    assetId,
                    subprocessPossible
            ));
        } catch (IllegalArgumentException | DateTimeParseException ex) {
            return Optional.empty();
        }
    }

    private static String validateStem(ScratchResourceKind kind, String stem) throws ScratchOwnershipException {
        if (stem == null
                || !stem.startsWith(kind.requiredPrefix())
                || !SAFE_STEM_PATTERN.matcher(stem).matches()) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Unsafe or malformed scratch resource stem [" + stem + "] for kind " + kind
            );
        }
        return stem;
    }

    private static void rejectExistingLockPathLinkOrJunction(Path lockFile) throws ScratchOwnershipException {
        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(lockFile)) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Refusing symlink scratch lock marker: " + lockFile
            );
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isRegularFile()) {
                throw new ScratchOwnershipException(
                        FailureReason.UNSAFE_PATH_OR_LINK,
                        "Refusing non-regular/reparse scratch lock marker: " + lockFile
                );
            }
        } catch (ScratchOwnershipException soe) {
            throw soe;
        } catch (IOException ioe) {
            throw new ScratchOwnershipException(
                    FailureReason.UNSAFE_PATH_OR_LINK,
                    "Failed validating scratch lock marker [" + lockFile + "]: " + ioe.getMessage(),
                    ioe
            );
        }
    }

    private static ScratchOwnershipException translateAcquireException(Path lockFile, Throwable failure) {
        if (failure instanceof ScratchOwnershipException soe) {
            return soe;
        }
        if (failure instanceof FileAlreadyExistsException existsEx) {
            return new ScratchOwnershipException(
                    FailureReason.MARKER_ALREADY_EXISTS,
                    "Scratch ownership marker already exists: " + lockFile,
                    existsEx
            );
        }
        if (failure instanceof OverlappingFileLockException overlapEx) {
            return new ScratchOwnershipException(
                    FailureReason.SAME_JVM_LOCK_OVERLAP,
                    "OverlappingFileLockException acquiring scratch ownership: " + lockFile,
                    overlapEx
            );
        }
        if (failure instanceof UnsupportedOperationException unsupportedEx) {
            return new ScratchOwnershipException(
                    FailureReason.UNSUPPORTED_FILESYSTEM_LOCK,
                    "Filesystem lock unsupported for scratch ownership: " + lockFile,
                    unsupportedEx
            );
        }
        return new ScratchOwnershipException(
                FailureReason.LOCK_IO_FAILURE,
                "Failed acquiring scratch ownership lock [" + lockFile + "]: " + failure.getMessage(),
                failure
        );
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (UnsupportedOperationException | SecurityException e) {
            return 1L;
        }
    }

    private static String resolveHostLabel() {
        String envHost = System.getenv("HOSTNAME");
        if (envHost == null || envHost.isBlank()) {
            envHost = System.getenv("COMPUTERNAME");
        }
        return sanitizeHostLabel(envHost);
    }

    private static String sanitizeHostLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String sanitized = SAFE_HOST_CHARS.matcher(raw.trim()).replaceAll("_");
        if (sanitized.isEmpty()) {
            return "unknown";
        }
        return sanitized.length() > 64 ? sanitized.substring(0, 64) : sanitized;
    }

    /**
     * Held cross-process recovery lock on an existing source marker, decoupled from target/marker
     * deletion so pinned {@code SecureDirectoryStream} checks control destruction safely.
     */
    public static final class RecoveryOwnershipLease implements ActiveLeaseRecord, AutoCloseable {

        @FunctionalInterface
        interface ReleaseAction {
            void release(RecoveryOwnershipLease lease) throws IOException;
        }

        private final Path lockFile;
        private final ReleaseAction releaseAction;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile HeldLockHandle handle;
        private volatile Object fileKey;
        private volatile OwnershipMarker marker;

        RecoveryOwnershipLease(Path lockFile, ReleaseAction releaseAction) {
            this.lockFile = Objects.requireNonNull(lockFile, "lockFile cannot be null.");
            this.releaseAction = Objects.requireNonNull(releaseAction, "releaseAction cannot be null.");
        }

        void attachHandle(HeldLockHandle handle, Object fileKey, OwnershipMarker marker) {
            this.handle = handle;
            this.fileKey = fileKey;
            this.marker = marker;
        }

        HeldLockHandle handle() {
            return handle;
        }

        public Path lockFile() {
            return lockFile;
        }

        public Object fileKey() {
            return fileKey;
        }

        @Override
        public OwnershipMarker marker() {
            return marker;
        }

        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            releaseAction.release(this);
        }
    }

    /**
     * Held cross-process lease for a single scratch download or packaging attempt.
     */
    public static final class OwnershipLease implements ActiveLeaseRecord {

        @FunctionalInterface
        interface ReleaseAction {
            void release(OwnershipLease lease, boolean deleteMarkerFile) throws IOException;
        }

        private final Path lockFile;
        private final OwnershipMarker marker;
        private final ReleaseAction releaseAction;
        private final Object releaseLock = new Object();
        private volatile HeldLockHandle handle;
        private volatile Object fileKey;
        private volatile boolean lockHandleClosed = false;
        private volatile boolean markerHandled = false;

        OwnershipLease(Path lockFile, OwnershipMarker marker, ReleaseAction releaseAction) {
            this.lockFile = Objects.requireNonNull(lockFile, "lockFile cannot be null.");
            this.marker = Objects.requireNonNull(marker, "marker cannot be null.");
            this.releaseAction = Objects.requireNonNull(releaseAction, "releaseAction cannot be null.");
        }

        void attachHandle(HeldLockHandle handle, Object fileKey) {
            this.handle = handle;
            this.fileKey = fileKey;
        }

        HeldLockHandle handle() {
            return handle;
        }

        Object fileKey() {
            return fileKey;
        }

        void markLockHandleClosed() {
            this.lockHandleClosed = true;
        }

        void markMarkerHandled() {
            this.markerHandled = true;
        }

        public Path lockFile() {
            return lockFile;
        }

        public OwnershipMarker marker() {
            return marker;
        }

        public String stem() {
            return marker.stem();
        }

        public boolean isLockHandleClosed() {
            return lockHandleClosed;
        }

        public boolean isReleased() {
            return lockHandleClosed && markerHandled;
        }

        /**
         * Releases the OS kernel lock and deletes the sidecar marker file. Call ONLY after
         * the protected scratch file/directory has already been deleted from disk.
         *
         * <p>If deleting the sidecar marker fails after the OS handle has already been closed,
         * {@link #isReleased()} stays {@code false} while {@link #isLockHandleClosed()} becomes
         * {@code true}, allowing a safe retry to verify exact marker identity before unlinking
         * without re-acquiring the OS lock.
         */
        public void releaseAndDeleteMarker() throws IOException {
            synchronized (releaseLock) {
                if (lockHandleClosed && markerHandled) {
                    return;
                }
                releaseAction.release(this, true);
            }
        }

        /**
         * Releases the OS kernel lock cleanly without deleting the sidecar marker file. Use
         * when target deletion failed so FDs never leak while forensic ownership metadata stays intact.
         */
        public void releaseKeepMarker() throws IOException {
            synchronized (releaseLock) {
                if (lockHandleClosed && markerHandled) {
                    return;
                }
                releaseAction.release(this, false);
            }
        }

        public void releaseKeepMarkerQuietly() {
            try {
                releaseKeepMarker();
            } catch (IOException ex) {
                log.warn("Failed releasing HLS scratch ownership handle cleanly [{}]: {}",
                        lockFile.getFileName(), ex.getMessage());
            }
        }
    }

    private static final class NioLockBackend implements LockBackend {

        private static final boolean POSIX_SUPPORTED =
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

        @Override
        public HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes) throws IOException {
            Set<OpenOption> options = Set.of(
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            );
            FileChannel channel;
            if (POSIX_SUPPORTED) {
                FileAttribute<Set<PosixFilePermission>> attrs =
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
                channel = FileChannel.open(lockFile, options, attrs);
            } else {
                channel = FileChannel.open(lockFile, options);
            }
            return acquireAndWriteMarker(lockFile, channel, markerBytes, true);
        }

        @Override
        public HeldLockHandle openExistingAndLockExclusive(Path lockFile) throws IOException {
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
            return acquireWithoutOverwritingMarker(lockFile, channel);
        }

        @Override
        public ProbeChannel openForProbe(Path lockFile) throws IOException {
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.READ);
            return new NioProbeChannel(channel);
        }

        private static HeldLockHandle acquireAndWriteMarker(
                Path lockFile,
                FileChannel channel,
                byte[] markerBytes,
                boolean deleteCreatedOnFailure
        ) throws IOException {
            try {
                FileLock lock = channel.tryLock(LOCK_REGION_OFFSET, LOCK_REGION_LENGTH, false);
                if (lock == null) {
                    throw new ScratchOwnershipException(
                            FailureReason.LOCK_HELD_BY_OTHER_PROCESS,
                            "Exclusive scratch lock already held by another process: " + lockFile
                    );
                }
                channel.position(0L);
                ByteBuffer buf = ByteBuffer.wrap(markerBytes);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(false);
                Object fileKey = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .fileKey();
                return new NioHeldLockHandle(channel, lock, fileKey);
            } catch (Throwable failure) {
                try {
                    channel.close();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
                if (deleteCreatedOnFailure) {
                    try {
                        Files.deleteIfExists(lockFile);
                    } catch (IOException deleteEx) {
                        failure.addSuppressed(deleteEx);
                    }
                }
                if (failure instanceof IOException ioe) {
                    throw ioe;
                }
                if (failure instanceof RuntimeException re) {
                    throw re;
                }
                if (failure instanceof Error err) {
                    throw err;
                }
                throw new IOException("Unexpected failure locking scratch marker: " + failure.getMessage(), failure);
            }
        }

        private static HeldLockHandle acquireWithoutOverwritingMarker(Path lockFile, FileChannel channel) throws IOException {
            try {
                FileLock lock = channel.tryLock(LOCK_REGION_OFFSET, LOCK_REGION_LENGTH, false);
                if (lock == null) {
                    throw new ScratchOwnershipException(
                            FailureReason.LOCK_HELD_BY_OTHER_PROCESS,
                            "Exclusive scratch lock already held by another process: " + lockFile
                    );
                }
                Object fileKey = Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .fileKey();
                return new NioHeldLockHandle(channel, lock, fileKey);
            } catch (Throwable failure) {
                try {
                    channel.close();
                } catch (IOException closeEx) {
                    failure.addSuppressed(closeEx);
                }
                if (failure instanceof IOException ioe) {
                    throw ioe;
                }
                if (failure instanceof RuntimeException re) {
                    throw re;
                }
                if (failure instanceof Error err) {
                    throw err;
                }
                throw new IOException("Unexpected failure locking existing marker: " + failure.getMessage(), failure);
            }
        }
    }

    private static byte[] readChannelHeaderBytes(FileChannel channel, int maxBytes) throws IOException {
        long rawSize = Math.min(channel.size(), maxBytes + 1L);
        if (rawSize > maxBytes) {
            // Deliberately signal oversize/corrupt marker payload to parseAndValidateMarker
            return new byte[maxBytes + 1];
        }
        int len = (int) rawSize;
        ByteBuffer buffer = ByteBuffer.allocate(len);
        long pos = 0L;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, pos);
            if (read < 0) {
                break;
            }
            pos += read;
        }
        buffer.flip();
        byte[] out = new byte[buffer.remaining()];
        buffer.get(out);
        return out;
    }

    private record NioHeldLockHandle(
            FileChannel channel,
            FileLock lock,
            Object fileKey
    ) implements HeldLockHandle {
        @Override
        public void closeChannel() throws IOException {
            channel.close();
        }

        @Override
        public byte[] readHeaderBytes(int maxBytes) throws IOException {
            return readChannelHeaderBytes(channel, maxBytes);
        }

        @Override
        public void overwriteMarkerUnderLock(byte[] markerBytes) throws IOException {
            if (markerBytes == null || markerBytes.length > MAX_MARKER_BYTES) {
                throw new IOException("Invalid marker payload size.");
            }
            // Safely rewrite header bytes [0, markerBytes.length) and truncate any trailing bytes
            // strictly below LOCK_REGION_OFFSET while holding the exclusive kernel lock.
            channel.position(0L);
            ByteBuffer buf = ByteBuffer.wrap(markerBytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            long currentSize = channel.size();
            if (currentSize > markerBytes.length && currentSize < LOCK_REGION_OFFSET) {
                channel.truncate(markerBytes.length);
            }
            channel.force(false);
        }
    }

    private record NioProbeChannel(FileChannel channel) implements ProbeChannel {
        @Override
        public FileLock trySharedLock() throws IOException {
            return channel.tryLock(LOCK_REGION_OFFSET, LOCK_REGION_LENGTH, true);
        }

        @Override
        public byte[] readHeaderBytes(int maxBytes) throws IOException {
            return readChannelHeaderBytes(channel, maxBytes);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
