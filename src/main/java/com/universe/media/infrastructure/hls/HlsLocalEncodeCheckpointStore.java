package com.universe.media.infrastructure.hls;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.infrastructure.hls.HlsMediaTimelineEvidenceExtractor.ExtractedRenditionMetadata;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Durable, zero-copy, integrity-verified local HLS encode checkpoint store residing strictly
 * inside the configured {@code scratchRootDir} (e.g. {@code C:\KiemLai-HlsWork\scratch}).
 *
 * <p>Reuses the existing verified {@code hls-pkg-*} directory in-place without duplicating
 * encoded segments, seals metadata atomically under {@code .checkpoints/chk-<key>.json},
 * survives JVM restarts via OS-kernel {@link HlsScratchOwnership} locks, and enforces bounded
 * TTL, count, and total disk budgets. Never touches original MP4 source files.
 */
public final class HlsLocalEncodeCheckpointStore {

    private static final Logger log = LoggerFactory.getLogger(HlsLocalEncodeCheckpointStore.class);

    public static final int SCHEMA_VERSION = 1;
    public static final Duration DEFAULT_CHECKPOINT_TTL = Duration.ofHours(24);
    public static final int DEFAULT_MAX_RETAINED_CHECKPOINTS = 3;
    public static final long DEFAULT_MAX_TOTAL_CHECKPOINT_BYTES = 12L * 1024L * 1024L * 1024L;
    static final String CHECKPOINTS_DIR_NAME = ".checkpoints";
    private static final String CHECKPOINT_FILE_PREFIX = "chk-";
    private static final String CHECKPOINT_FILE_SUFFIX = ".json";
    private static final Pattern SAFE_ATTEMPT_DIR_NAME = Pattern.compile("^hls-pkg-[A-Za-z0-9._-]{1,120}$");
    private static final Pattern SAFE_TIER_SUBDIR = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");
    private static final Pattern SAFE_CHECKPOINT_KEY = Pattern.compile("^[a-f0-9]{64}$");
    private static final int STREAM_BUF = 64 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ConcurrentHashMap<String, ReentrantLock> PROCESS_KEY_LOCKS = new ConcurrentHashMap<>();

    public record CheckpointKeyInput(
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            ContentHash sourceContentSha256,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset,
            int segmentDurationSeconds,
            List<String> requestedTiers,
            HlsStorageKeyFormat storageKeyFormat
    ) {
        public List<String> normalizedSortedTiers() {
            if (requestedTiers == null || requestedTiers.isEmpty()) {
                return List.of();
            }
            return requestedTiers.stream()
                    .filter(Objects::nonNull)
                    .map(t -> t.trim().toLowerCase(Locale.ROOT))
                    .filter(t -> !t.isEmpty())
                    .distinct()
                    .sorted()
                    .toList();
        }
    }

    public record CheckpointRenditionSpec(
            UUID renditionId,
            UUID renditionUuid,
            String tierSubdir,
            ExtractedRenditionMetadata metadata
    ) {
    }

    public record CheckpointRenditionRecord(
            String renditionId,
            String renditionUuid,
            String tierSubdir,
            String qualityTier,
            String initFileName,
            String initSegmentSha256,
            String actualCodecString,
            int actualWidth,
            int actualHeight,
            double actualFrameRate,
            String actualH264Profile,
            String actualH264Level,
            Integer verifiedMaxRefFrames,
            String bitstreamProvenance,
            String colorMetadataJson,
            int segmentCount,
            double durationSeconds,
            long mediaTimescale,
            List<Double> extinfDurationsSeconds,
            List<Double> bmffSegmentStartTimesSeconds,
            List<Double> bmffSegmentDurationsSeconds,
            String segmentTimelineDigestSha256,
            boolean mediaTimelineOriginVerified,
            boolean independentKeyframesVerified,
            boolean ptsDtsCompatibilityVerified,
            long peakBitrateBps,
            long averageBitrateBps,
            String objectInventoryJson
    ) {
    }

    public record LocalEncodeCheckpointManifest(
            int schemaVersion,
            String checkpointKey,
            String assetId,
            String sourceVersionId,
            int sourceVersionNumber,
            String sourceContentSha256,
            String ownerJobId,
            String encodingProfile,
            String effectiveX264Preset,
            int segmentDurationSeconds,
            String storageKeyFormat,
            List<String> requestedTiers,
            double durationSeconds,
            String attemptDirName,
            long totalSizeBytes,
            int totalObjectCount,
            String sealedAtIso,
            String expiresAtIso,
            List<CheckpointRenditionRecord> renditions,
            String manifestSha256
    ) {
    }

    public record CheckpointInventorySummary(
            int checkpointCount,
            long totalBytes
    ) {
    }

    public CheckpointInventorySummary summarizeInventory() {
        Path checkpointsDir = scratchRootDir.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(checkpointsDir)) {
            return new CheckpointInventorySummary(0, 0L);
        }
        int count = 0;
        long totalBytes = 0L;
        try (var stream = Files.list(checkpointsDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName() != null ? p.getFileName().toString() : "";
                if (!name.startsWith(CHECKPOINT_FILE_PREFIX) || !name.endsWith(CHECKPOINT_FILE_SUFFIX)) {
                    continue;
                }
                try {
                    LocalEncodeCheckpointManifest manifest = MAPPER.readValue(p.toFile(), LocalEncodeCheckpointManifest.class);
                    if (manifest != null) {
                        count++;
                        totalBytes += Math.max(0L, manifest.totalSizeBytes());
                    }
                } catch (Exception ignored) {
                    // Ignore unreadable/partial checkpoint manifest during passive telemetry summary
                }
            }
        } catch (IOException ignored) {
            return new CheckpointInventorySummary(0, 0L);
        }
        return new CheckpointInventorySummary(count, totalBytes);
    }

    public record SealedCheckpointHandle(
            String checkpointKey,
            Path attemptDir,
            List<CheckpointRenditionSpec> renditions,
            long totalSizeBytes,
            int totalObjectCount,
            Instant expiresAt,
            boolean persistedDurably
    ) {
        public SealedCheckpointHandle(
                String checkpointKey,
                Path attemptDir,
                List<CheckpointRenditionSpec> renditions,
                long totalSizeBytes,
                int totalObjectCount,
                Instant expiresAt
        ) {
            this(checkpointKey, attemptDir, renditions, totalSizeBytes, totalObjectCount, expiresAt, true);
        }
    }

    public record CheckpointDiskSummary(int checkpointCount, long totalBytes) {
    }

    public final class AdoptedLocalCheckpoint implements AutoCloseable {
        private final String checkpointKey;
        private final Path attemptDir;
        private final Path manifestFile;
        private final UUID ownerJobId;
        private final double durationSeconds;
        private final List<CheckpointRenditionSpec> renditions;
        private final long totalSizeBytes;
        private final int totalObjectCount;
        private final Instant expiresAt;
        private final HlsScratchOwnership.OwnershipLease ownershipLease;
        private boolean closed = false;

        private AdoptedLocalCheckpoint(
                String checkpointKey,
                Path attemptDir,
                Path manifestFile,
                UUID ownerJobId,
                double durationSeconds,
                List<CheckpointRenditionSpec> renditions,
                long totalSizeBytes,
                int totalObjectCount,
                Instant expiresAt,
                HlsScratchOwnership.OwnershipLease ownershipLease
        ) {
            this.checkpointKey = checkpointKey;
            this.attemptDir = attemptDir;
            this.manifestFile = manifestFile;
            this.ownerJobId = ownerJobId;
            this.durationSeconds = durationSeconds;
            this.renditions = List.copyOf(renditions);
            this.totalSizeBytes = totalSizeBytes;
            this.totalObjectCount = totalObjectCount;
            this.expiresAt = expiresAt;
            this.ownershipLease = ownershipLease;
        }

        public String checkpointKey() { return checkpointKey; }
        public Path attemptDir() { return attemptDir; }
        public UUID ownerJobId() { return ownerJobId; }
        public double durationSeconds() { return durationSeconds; }
        public List<CheckpointRenditionSpec> renditions() { return renditions; }
        public long totalSizeBytes() { return totalSizeBytes; }
        public int totalObjectCount() { return totalObjectCount; }
        public Instant expiresAt() { return expiresAt; }

        /**
         * Deletes the local checkpoint directory and manifest safely, then releases the OS lock.
         * Call ONLY after verified atomic publication, permanent non-retryable source error,
         * or explicit cancellation.
         */
        public synchronized void deleteAndClose() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                deleteDirectoryAndManifestSafely(attemptDir, manifestFile, scratchRootDir);
            } finally {
                releaseLeaseQuietly(ownershipLease, true);
            }
        }

        /**
         * Releases the OS lock WITHOUT deleting the verified checkpoint directory so a subsequent
         * retry or restarted process can safely adopt it.
         */
        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            releaseLeaseQuietly(ownershipLease, true);
        }
    }

    private final Path scratchRootDir;
    private final HlsScratchOwnership scratchOwnership;
    private final ClockPort clockPort;
    private final Duration checkpointTtl;
    private final int maxRetainedCheckpoints;
    private final long maxTotalCheckpointBytes;

    public HlsLocalEncodeCheckpointStore(
            Path scratchRootDir,
            HlsScratchOwnership scratchOwnership,
            ClockPort clockPort
    ) {
        this(
                scratchRootDir,
                scratchOwnership,
                clockPort,
                DEFAULT_CHECKPOINT_TTL,
                DEFAULT_MAX_RETAINED_CHECKPOINTS,
                DEFAULT_MAX_TOTAL_CHECKPOINT_BYTES
        );
    }

    public HlsLocalEncodeCheckpointStore(
            Path scratchRootDir,
            HlsScratchOwnership scratchOwnership,
            ClockPort clockPort,
            Duration checkpointTtl,
            int maxRetainedCheckpoints,
            long maxTotalCheckpointBytes
    ) {
        this.scratchRootDir = Objects.requireNonNull(scratchRootDir, "scratchRootDir cannot be null.")
                .toAbsolutePath().normalize();
        this.scratchOwnership = Objects.requireNonNull(scratchOwnership, "scratchOwnership cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        if (checkpointTtl == null || checkpointTtl.isNegative() || checkpointTtl.isZero()) {
            throw new IllegalArgumentException("checkpointTtl must be strictly positive.");
        }
        if (maxRetainedCheckpoints < 1) {
            throw new IllegalArgumentException("maxRetainedCheckpoints must be >= 1.");
        }
        if (maxTotalCheckpointBytes < 1L) {
            throw new IllegalArgumentException("maxTotalCheckpointBytes must be >= 1.");
        }
        this.checkpointTtl = checkpointTtl;
        this.maxRetainedCheckpoints = maxRetainedCheckpoints;
        this.maxTotalCheckpointBytes = maxTotalCheckpointBytes;
    }

    public static String computeCheckpointKey(CheckpointKeyInput input) {
        Objects.requireNonNull(input, "input cannot be null.");
        String canonical = input.assetId()
                + "|" + input.sourceVersionId()
                + "|" + input.sourceVersionNumber()
                + "|" + input.sourceContentSha256().value()
                + "|" + input.encodingProfile().id()
                + "|" + (input.effectiveX264Preset() != null ? input.effectiveX264Preset().trim() : "")
                + "|" + input.segmentDurationSeconds()
                + "|" + String.join(",", input.normalizedSortedTiers())
                + "|" + input.storageKeyFormat().name();
        return sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public SealedCheckpointHandle sealCheckpoint(
            CheckpointKeyInput keyInput,
            UUID ownerJobId,
            double durationSeconds,
            List<ExtractedRenditionMetadata> extractedRenditions,
            LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult localResult
    ) throws IOException {
        Objects.requireNonNull(keyInput, "keyInput cannot be null.");
        Objects.requireNonNull(ownerJobId, "ownerJobId cannot be null.");
        Objects.requireNonNull(extractedRenditions, "extractedRenditions cannot be null.");
        Objects.requireNonNull(localResult, "localResult cannot be null.");
        if (extractedRenditions.isEmpty()) {
            throw new IllegalArgumentException("Cannot seal empty local encode checkpoint.");
        }

        sweepExpiredAndEnforceDiskBudget();

        Path realScratchRoot = ensureRealScratchRoot();
        Path attemptDir = localResult.packageRoot().toRealPath();
        if (attemptDir.getParent() == null || !attemptDir.getParent().equals(realScratchRoot)) {
            throw new IOException("Checkpoint attemptDir must reside directly inside scratchRootDir: " + attemptDir);
        }
        String dirName = attemptDir.getFileName().toString();
        if (!SAFE_ATTEMPT_DIR_NAME.matcher(dirName).matches() || Files.isSymbolicLink(attemptDir)) {
            throw new IOException("Unsafe checkpoint attemptDir name or symlink: " + dirName);
        }

        String checkpointKey = computeCheckpointKey(keyInput);
        List<CheckpointRenditionSpec> specs = new ArrayList<>(extractedRenditions.size());
        List<CheckpointRenditionRecord> records = new ArrayList<>(extractedRenditions.size());
        long totalBytes = 0L;
        int totalObjects = 0;

        for (ExtractedRenditionMetadata ext : extractedRenditions) {
            UUID renditionId = UUID.randomUUID();
            UUID renditionUuid = UUID.randomUUID();
            String tierSubdir = ext.qualityTier().trim();
            if (!SAFE_TIER_SUBDIR.matcher(tierSubdir).matches()) {
                throw new IOException("Unsafe tier subdir in checkpoint: " + tierSubdir);
            }
            HlsRenditionObjectInventory inv = ext.objectInventory();
            totalBytes += inv.totalSizeBytes();
            totalObjects += inv.objectCount();
            specs.add(new CheckpointRenditionSpec(renditionId, renditionUuid, tierSubdir, ext));
            records.add(new CheckpointRenditionRecord(
                    renditionId.toString(),
                    renditionUuid.toString(),
                    tierSubdir,
                    ext.qualityTier(),
                    ext.initFileName(),
                    ext.initSegmentSha256().value(),
                    ext.actualCodecString(),
                    ext.actualWidth(),
                    ext.actualHeight(),
                    ext.actualFrameRate(),
                    ext.actualH264Profile(),
                    ext.actualH264Level(),
                    ext.verifiedMaxRefFrames(),
                    ext.bitstreamProvenance().name(),
                    ext.colorMetadataJson(),
                    ext.segmentCount(),
                    ext.durationSeconds(),
                    ext.mediaTimescale(),
                    ext.extinfDurationsSeconds(),
                    ext.bmffSegmentStartTimesSeconds(),
                    ext.bmffSegmentDurationsSeconds(),
                    ext.segmentTimelineDigestSha256().value(),
                    ext.mediaTimelineOriginVerified(),
                    ext.independentKeyframesVerified(),
                    ext.ptsDtsCompatibilityVerified(),
                    ext.peakBitrateBps(),
                    ext.averageBitrateBps(),
                    inv.toCanonicalJson()
            ));
        }

        if (totalBytes > maxTotalCheckpointBytes) {
            log.warn("Local encode checkpoint ({} bytes) exceeds maxTotalCheckpointBytes ({}); skipping durable retention.",
                    totalBytes, maxTotalCheckpointBytes);
            return new SealedCheckpointHandle(checkpointKey, attemptDir, specs, totalBytes, totalObjects, clockPort.now(), false);
        }

        Instant sealedAt = clockPort.now();
        Instant expiresAt = sealedAt.plus(checkpointTtl);
        LocalEncodeCheckpointManifest unsigned = new LocalEncodeCheckpointManifest(
                SCHEMA_VERSION,
                checkpointKey,
                keyInput.assetId().toString(),
                keyInput.sourceVersionId().toString(),
                keyInput.sourceVersionNumber(),
                keyInput.sourceContentSha256().value(),
                ownerJobId.toString(),
                keyInput.encodingProfile().id(),
                keyInput.effectiveX264Preset(),
                keyInput.segmentDurationSeconds(),
                keyInput.storageKeyFormat().name(),
                keyInput.normalizedSortedTiers(),
                durationSeconds,
                dirName,
                totalBytes,
                totalObjects,
                sealedAt.toString(),
                expiresAt.toString(),
                records,
                ""
        );
        String manifestDigest = computeManifestDigest(unsigned);
        LocalEncodeCheckpointManifest signed = new LocalEncodeCheckpointManifest(
                unsigned.schemaVersion(),
                unsigned.checkpointKey(),
                unsigned.assetId(),
                unsigned.sourceVersionId(),
                unsigned.sourceVersionNumber(),
                unsigned.sourceContentSha256(),
                unsigned.ownerJobId(),
                unsigned.encodingProfile(),
                unsigned.effectiveX264Preset(),
                unsigned.segmentDurationSeconds(),
                unsigned.storageKeyFormat(),
                unsigned.requestedTiers(),
                unsigned.durationSeconds(),
                unsigned.attemptDirName(),
                unsigned.totalSizeBytes(),
                unsigned.totalObjectCount(),
                unsigned.sealedAtIso(),
                unsigned.expiresAtIso(),
                unsigned.renditions(),
                manifestDigest
        );

        Path checkpointsDir = ensureCheckpointsDir(realScratchRoot);
        Path manifestFile = checkpointsDir.resolve(CHECKPOINT_FILE_PREFIX + checkpointKey + CHECKPOINT_FILE_SUFFIX);
        boolean persistedThisAttempt;
        try (CheckpointKeyLock ignoredLock = acquireCheckpointKeyLock(checkpointsDir, checkpointKey)) {
            if (Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
                LocalEncodeCheckpointManifest existing = readManifestOrNull(manifestFile);
                if (existing != null
                        && isManifestIntegrityValid(existing)
                        && matchesContract(existing, keyInput, checkpointKey)
                        && !dirName.equals(existing.attemptDirName())) {
                    Instant existingExp = parseInstantOrNull(existing.expiresAtIso());
                    Path existingDir = SAFE_ATTEMPT_DIR_NAME.matcher(existing.attemptDirName()).matches()
                            ? realScratchRoot.resolve(existing.attemptDirName())
                            : null;
                    if (existingExp != null
                            && existingExp.isAfter(sealedAt)
                            && existingDir != null
                            && !Files.isSymbolicLink(existingDir)
                            && Files.isDirectory(existingDir, LinkOption.NOFOLLOW_LINKS)) {
                        log.info("Preserving existing intact local HLS encode checkpoint key={} dir={} instead of "
                                        + "overwriting from competing attempt dir={}.",
                                checkpointKey.substring(0, 12), existing.attemptDirName(), dirName);
                        persistedThisAttempt = false;
                        return new SealedCheckpointHandle(
                                checkpointKey, attemptDir, specs, totalBytes, totalObjects, existingExp, false
                        );
                    }
                }
            }

            Path tmpFile = checkpointsDir.resolve(CHECKPOINT_FILE_PREFIX + checkpointKey + ".tmp-" + UUID.randomUUID());
            byte[] jsonBytes = MAPPER.writeValueAsBytes(signed);
            Files.write(tmpFile, jsonBytes);
            try {
                Files.move(tmpFile, manifestFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmpFile, manifestFile, StandardCopyOption.REPLACE_EXISTING);
            }
            // Only retain the local directory in-place AFTER the manifest is durably sealed!
            localResult.retainDirectoryOnClose();
            persistedThisAttempt = true;
        }
        // Enforce post-seal count & byte budgets while protecting the newly sealed checkpoint!
        if (persistedThisAttempt) {
            sweepExpiredAndEnforceDiskBudget(checkpointKey);
        }
        log.info("Sealed durable local HLS encode checkpoint key={} dir={} tiers={} bytes={} expiresAt={}",
                checkpointKey.substring(0, 12), dirName, keyInput.normalizedSortedTiers(), totalBytes, expiresAt);
        return new SealedCheckpointHandle(checkpointKey, attemptDir, specs, totalBytes, totalObjects, expiresAt, persistedThisAttempt);
    }

    private static CheckpointKeyLock acquireCheckpointKeyLock(Path checkpointsDir, String checkpointKey) throws IOException {
        String lockMapKey = checkpointsDir.toAbsolutePath().normalize() + "|" + checkpointKey;
        ReentrantLock inProcessLock = PROCESS_KEY_LOCKS.computeIfAbsent(lockMapKey, k -> new ReentrantLock());
        inProcessLock.lock();
        FileChannel channel = null;
        FileLock fileLock = null;
        try {
            Path sealLockPath = checkpointsDir.resolve("." + CHECKPOINT_FILE_PREFIX + checkpointKey + ".seal.lock");
            channel = FileChannel.open(
                    sealLockPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE
            );
            try {
                fileLock = channel.lock();
            } catch (OverlappingFileLockException overlap) {
                // In-process ReentrantLock already guarantees mutual exclusion inside this JVM.
                fileLock = null;
            }
            return new CheckpointKeyLock(inProcessLock, channel, fileLock);
        } catch (IOException | RuntimeException ex) {
            if (fileLock != null) {
                try { fileLock.release(); } catch (IOException ignored) {}
            }
            if (channel != null) {
                try { channel.close(); } catch (IOException ignored) {}
            }
            inProcessLock.unlock();
            throw ex;
        }
    }

    private static final class CheckpointKeyLock implements AutoCloseable {
        private final ReentrantLock inProcessLock;
        private final FileChannel channel;
        private final FileLock fileLock;

        private CheckpointKeyLock(ReentrantLock inProcessLock, FileChannel channel, FileLock fileLock) {
            this.inProcessLock = inProcessLock;
            this.channel = channel;
            this.fileLock = fileLock;
        }

        @Override
        public void close() {
            try {
                if (fileLock != null && fileLock.isValid()) {
                    try {
                        fileLock.release();
                    } catch (IOException ignored) {
                    }
                }
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (IOException ignored) {
                    }
                }
            } finally {
                inProcessLock.unlock();
            }
        }
    }

    public Optional<AdoptedLocalCheckpoint> tryAcquireVerifiedCheckpoint(CheckpointKeyInput keyInput) {
        Objects.requireNonNull(keyInput, "keyInput cannot be null.");
        sweepExpiredAndEnforceDiskBudget();

        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return Optional.empty();
        }
        String checkpointKey = computeCheckpointKey(keyInput);
        Path checkpointsDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(checkpointsDir, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Path manifestFile = checkpointsDir.resolve(CHECKPOINT_FILE_PREFIX + checkpointKey + CHECKPOINT_FILE_SUFFIX);
        LocalEncodeCheckpointManifest manifest;
        Instant expiresAt;
        Path attemptDir;
        HlsScratchOwnership.OwnershipLease lease;
        try (CheckpointKeyLock ignoredLock = acquireCheckpointKeyLock(checkpointsDir, checkpointKey)) {
            if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }

            manifest = readManifestOrNull(manifestFile);
            if (manifest == null || !isManifestIntegrityValid(manifest)) {
                log.warn("Rejecting corrupted local HLS checkpoint manifest: {}", manifestFile.getFileName());
                deleteFileQuietly(manifestFile);
                return Optional.empty();
            }

            Instant now = clockPort.now();
            expiresAt = parseInstantOrNull(manifest.expiresAtIso());
            if (expiresAt == null || !expiresAt.isAfter(now)) {
                log.info("Purging expired local HLS checkpoint key={}", checkpointKey.substring(0, 12));
                deleteManifestAndDirIfUnlocked(realScratchRoot, manifestFile, manifest);
                return Optional.empty();
            }

            if (!matchesContract(manifest, keyInput, checkpointKey)) {
                log.warn("Rejecting incompatible local HLS checkpoint key={} (contract mismatch).",
                        checkpointKey.substring(0, 12));
                return Optional.empty();
            }

            if (!SAFE_ATTEMPT_DIR_NAME.matcher(manifest.attemptDirName()).matches()) {
                log.warn("Rejecting unsafe attemptDirName in checkpoint: {}", manifest.attemptDirName());
                deleteFileQuietly(manifestFile);
                return Optional.empty();
            }

            attemptDir = realScratchRoot.resolve(manifest.attemptDirName());
            if (Files.isSymbolicLink(attemptDir) || !Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
                log.warn("Checkpoint directory missing or unsafe; removing manifest: {}", manifest.attemptDirName());
                deleteFileQuietly(manifestFile);
                return Optional.empty();
            }

            try {
                lease = scratchOwnership.acquireOrReclaimForPackagingCheckpoint(realScratchRoot, attemptDir, keyInput.assetId());
            } catch (HlsScratchOwnership.ScratchOwnershipException ex) {
                log.warn("Could not acquire ownership lock for checkpoint {}: {}", manifest.attemptDirName(), ex.getMessage());
                return Optional.empty();
            }
        } catch (IOException lockEx) {
            log.warn("Could not acquire checkpoint key lock for {}: {}", checkpointKey.substring(0, 12), lockEx.getMessage());
            return Optional.empty();
        }

        boolean adopted = false;
        try {
            Path realAttemptDir = attemptDir.toRealPath();
            List<CheckpointRenditionSpec> verifiedSpecs = new ArrayList<>(manifest.renditions().size());
            for (CheckpointRenditionRecord rec : manifest.renditions()) {
                if (!SAFE_TIER_SUBDIR.matcher(rec.tierSubdir()).matches()) {
                    throw new IOException("Unsafe tierSubdir: " + rec.tierSubdir());
                }
                Path tierDir = realAttemptDir.resolve(rec.tierSubdir());
                if (Files.isSymbolicLink(tierDir) || !Files.isDirectory(tierDir, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Missing tier directory in checkpoint: " + rec.tierSubdir());
                }
                Path realTierDir = tierDir.toRealPath();
                if (!realTierDir.startsWith(realAttemptDir)) {
                    throw new IOException("Tier directory escaped checkpoint root: " + realTierDir);
                }

                HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.parseStrict(rec.objectInventoryJson());
                List<Path> localFiles = new ArrayList<>(inventory.entries().size());
                for (HlsRenditionObjectInventory.Entry entry : inventory.entries()) {
                    Path f = realTierDir.resolve(entry.relativePath()).normalize();
                    if (!f.startsWith(realTierDir) || Files.isSymbolicLink(f)
                            || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Checkpoint file missing or unsafe: " + entry.relativePath());
                    }
                    long actualSize = Files.size(f);
                    if (actualSize != entry.sizeBytes()) {
                        throw new IOException("Checkpoint file size mismatch for " + entry.relativePath()
                                + ": expected=" + entry.sizeBytes() + ", actual=" + actualSize);
                    }
                    ContentHash actualSha = sha256File(f);
                    if (!entry.sha256().equals(actualSha)) {
                        throw new IOException("Checkpoint file SHA-256 mismatch for " + entry.relativePath());
                    }
                    localFiles.add(f);
                }

                ExtractedRenditionMetadata metadata = new ExtractedRenditionMetadata(
                        rec.qualityTier(),
                        rec.initFileName(),
                        ContentHash.of(rec.initSegmentSha256()),
                        rec.actualCodecString(),
                        rec.actualWidth(),
                        rec.actualHeight(),
                        rec.actualFrameRate(),
                        rec.actualH264Profile(),
                        rec.actualH264Level(),
                        rec.verifiedMaxRefFrames(),
                        HlsBitstreamProvenance.valueOf(rec.bitstreamProvenance()),
                        rec.colorMetadataJson(),
                        rec.segmentCount(),
                        rec.durationSeconds(),
                        rec.mediaTimescale(),
                        rec.extinfDurationsSeconds(),
                        rec.bmffSegmentStartTimesSeconds(),
                        rec.bmffSegmentDurationsSeconds(),
                        ContentHash.of(rec.segmentTimelineDigestSha256()),
                        rec.mediaTimelineOriginVerified(),
                        rec.independentKeyframesVerified(),
                        rec.ptsDtsCompatibilityVerified(),
                        rec.peakBitrateBps(),
                        rec.averageBitrateBps(),
                        inventory,
                        localFiles
                );
                verifiedSpecs.add(new CheckpointRenditionSpec(
                        UUID.fromString(rec.renditionId()),
                        UUID.fromString(rec.renditionUuid()),
                        rec.tierSubdir(),
                        metadata
                ));
            }
            adopted = true;
            return Optional.of(new AdoptedLocalCheckpoint(
                    checkpointKey,
                    realAttemptDir,
                    manifestFile,
                    UUID.fromString(manifest.ownerJobId()),
                    manifest.durationSeconds(),
                    verifiedSpecs,
                    manifest.totalSizeBytes(),
                    manifest.totalObjectCount(),
                    expiresAt,
                    lease
            ));
        } catch (IOException | RuntimeException integrityEx) {
            log.warn("Rejecting and purging corrupted/incomplete local HLS checkpoint key={}: {}",
                    checkpointKey.substring(0, 12), integrityEx.getMessage());
            try {
                deleteDirectoryAndManifestSafely(attemptDir, manifestFile, realScratchRoot);
            } finally {
                releaseLeaseQuietly(lease, true);
            }
            return Optional.empty();
        } finally {
            if (!adopted) {
                releaseLeaseQuietly(lease, true);
            }
        }
    }

    public int deleteCheckpointsForKey(CheckpointKeyInput keyInput) {
        if (keyInput == null) {
            return 0;
        }
        String key = computeCheckpointKey(keyInput);
        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return 0;
        }
        Path manifestFile = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME)
                .resolve(CHECKPOINT_FILE_PREFIX + key + CHECKPOINT_FILE_SUFFIX);
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        LocalEncodeCheckpointManifest manifest = readManifestOrNull(manifestFile);
        if (manifest == null) {
            deleteFileQuietly(manifestFile);
            return 1;
        }
        return deleteManifestAndDirIfUnlocked(realScratchRoot, manifestFile, manifest) ? 1 : 0;
    }

    public int deleteCheckpointsForJob(UUID assetId, UUID jobId) {
        if (assetId == null || jobId == null) {
            return 0;
        }
        return deleteMatching(m -> assetId.toString().equals(m.assetId()) && jobId.toString().equals(m.ownerJobId()));
    }

    public int deleteObsoleteSourceVersionCheckpoints(UUID assetId, UUID currentSourceVersionId) {
        if (assetId == null || currentSourceVersionId == null) {
            return 0;
        }
        return deleteMatching(m -> assetId.toString().equals(m.assetId())
                && !currentSourceVersionId.toString().equals(m.sourceVersionId()));
    }

    public int deleteCheckpointsForAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) {
        if (assetId == null || sourceVersionId == null) {
            return 0;
        }
        return deleteMatching(m -> assetId.toString().equals(m.assetId())
                && sourceVersionId.toString().equals(m.sourceVersionId()));
    }

    public CheckpointDiskSummary summarizeDiskUsage() {
        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return new CheckpointDiskSummary(0, 0L);
        }
        Path cpDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(cpDir, LinkOption.NOFOLLOW_LINKS)) {
            return new CheckpointDiskSummary(0, 0L);
        }
        int count = 0;
        long total = 0L;
        for (Path mf : listManifestFiles(cpDir)) {
            LocalEncodeCheckpointManifest m = readManifestOrNull(mf);
            if (m != null) {
                count++;
                total += Math.max(0L, m.totalSizeBytes());
            }
        }
        return new CheckpointDiskSummary(count, total);
    }

    /**
     * Checks cheaply (without re-hashing media segments) whether a valid, unexpired local
     * checkpoint manifest and its directory currently exist on disk for the given asset/version.
     */
    public boolean hasRetainedCheckpointForAssetVersion(UUID assetId, UUID sourceVersionId) {
        if (assetId == null) {
            return false;
        }
        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return false;
        }
        Path cpDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(cpDir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Instant now = clockPort.now();
        String assetStr = assetId.toString();
        String verStr = sourceVersionId != null ? sourceVersionId.toString() : null;
        for (Path mf : listManifestFiles(cpDir)) {
            LocalEncodeCheckpointManifest m = readManifestOrNull(mf);
            if (m == null || !isManifestIntegrityValid(m)) {
                continue;
            }
            if (!assetStr.equals(m.assetId())) {
                continue;
            }
            if (verStr != null && !verStr.equals(m.sourceVersionId())) {
                continue;
            }
            Instant exp = parseInstantOrNull(m.expiresAtIso());
            if (exp == null || !exp.isAfter(now)) {
                continue;
            }
            if (!SAFE_ATTEMPT_DIR_NAME.matcher(m.attemptDirName()).matches()) {
                continue;
            }
            Path attemptDir = realScratchRoot.resolve(m.attemptDirName());
            if (!Files.isSymbolicLink(attemptDir) && Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    public int sweepExpiredAndEnforceDiskBudget() {
        return sweepExpiredAndEnforceDiskBudget(null);
    }

    private int sweepExpiredAndEnforceDiskBudget(String protectedCheckpointKeyOrNull) {
        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return 0;
        }
        Path cpDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(cpDir, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }

        Instant now = clockPort.now();
        int removed = 0;
        List<ManifestEntry> live = new ArrayList<>();
        for (Path mf : listManifestFiles(cpDir)) {
            LocalEncodeCheckpointManifest m = readManifestOrNull(mf);
            if (m == null || !isManifestIntegrityValid(m)) {
                deleteFileQuietly(mf);
                removed++;
                continue;
            }
            Instant exp = parseInstantOrNull(m.expiresAtIso());
            if ((exp == null || !exp.isAfter(now))
                    && (protectedCheckpointKeyOrNull == null || !protectedCheckpointKeyOrNull.equals(m.checkpointKey()))) {
                if (deleteManifestAndDirIfUnlocked(realScratchRoot, mf, m)) {
                    removed++;
                }
                continue;
            }
            Instant sealed = parseInstantOrNull(m.sealedAtIso());
            live.add(new ManifestEntry(mf, m, sealed != null ? sealed : Instant.EPOCH));
        }

        live.sort(Comparator.comparing(ManifestEntry::sealedAt));
        long totalBytes = live.stream().mapToLong(e -> Math.max(0L, e.manifest.totalSizeBytes())).sum();
        int liveRemaining = live.size();
        for (ManifestEntry candidate : live) {
            if (liveRemaining <= maxRetainedCheckpoints && totalBytes <= maxTotalCheckpointBytes) {
                break;
            }
            if (protectedCheckpointKeyOrNull != null
                    && protectedCheckpointKeyOrNull.equals(candidate.manifest.checkpointKey())) {
                continue;
            }
            if (deleteManifestAndDirIfUnlocked(realScratchRoot, candidate.file, candidate.manifest)) {
                totalBytes -= Math.max(0L, candidate.manifest.totalSizeBytes());
                liveRemaining--;
                removed++;
            }
        }
        return removed;
    }

    private record ManifestEntry(Path file, LocalEncodeCheckpointManifest manifest, Instant sealedAt) {
    }

    private int deleteMatching(java.util.function.Predicate<LocalEncodeCheckpointManifest> predicate) {
        Path realScratchRoot = resolveExistingRealScratchRoot().orElse(null);
        if (realScratchRoot == null) {
            return 0;
        }
        Path cpDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        if (!Files.isDirectory(cpDir, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int deleted = 0;
        for (Path mf : listManifestFiles(cpDir)) {
            LocalEncodeCheckpointManifest m = readManifestOrNull(mf);
            if (m != null && predicate.test(m)) {
                if (deleteManifestAndDirIfUnlocked(realScratchRoot, mf, m)) {
                    deleted++;
                }
            }
        }
        return deleted;
    }

    private boolean deleteManifestAndDirIfUnlocked(
            Path realScratchRoot,
            Path manifestFile,
            LocalEncodeCheckpointManifest manifest
    ) {
        if (!SAFE_ATTEMPT_DIR_NAME.matcher(manifest.attemptDirName()).matches()) {
            deleteFileQuietly(manifestFile);
            return true;
        }
        Path attemptDir = realScratchRoot.resolve(manifest.attemptDirName());
        if (!Files.exists(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            deleteFileQuietly(manifestFile);
            return true;
        }
        if (Files.isSymbolicLink(attemptDir) || !Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            deleteFileQuietly(manifestFile);
            return false;
        }
        HlsScratchOwnership.OwnershipLease lease = null;
        try {
            UUID assetId = parseUuidOrNull(manifest.assetId());
            lease = scratchOwnership.acquireOrReclaimForPackagingCheckpoint(realScratchRoot, attemptDir, assetId);
            deleteDirectoryAndManifestSafely(attemptDir, manifestFile, realScratchRoot);
            return true;
        } catch (HlsScratchOwnership.ScratchOwnershipException busy) {
            log.warn("Skipping local HLS checkpoint cleanup for [{}] while ownership lock is busy ({}): {}",
                    manifest.attemptDirName(), busy.reason(), busy.getMessage());
            return false;
        } finally {
            releaseLeaseQuietly(lease, true);
        }
    }

    private static void deleteDirectoryAndManifestSafely(Path attemptDir, Path manifestFile, Path scratchRoot) {
        deleteFileQuietly(manifestFile);
        if (attemptDir == null) {
            return;
        }
        try {
            Path normRoot = scratchRoot.toAbsolutePath().normalize();
            Path normAttempt = attemptDir.toAbsolutePath().normalize();
            if (!normAttempt.startsWith(normRoot) || normAttempt.equals(normRoot)
                    || Files.isSymbolicLink(normAttempt) || !Files.exists(normAttempt, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            Files.walkFileTree(normAttempt, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            log.warn("Failed cleaning local checkpoint directory [{}]: {}", attemptDir.getFileName(), ex.getMessage());
        }
    }

    private static void releaseLeaseQuietly(HlsScratchOwnership.OwnershipLease lease, boolean deleteMarker) {
        if (lease == null) {
            return;
        }
        try {
            if (deleteMarker) {
                lease.releaseAndDeleteMarker();
            } else {
                lease.releaseKeepMarker();
            }
        } catch (IOException | RuntimeException ex) {
            log.warn("Failed releasing checkpoint scratch ownership lock: {}", ex.getMessage());
        }
    }

    private static boolean matchesContract(
            LocalEncodeCheckpointManifest m,
            CheckpointKeyInput keyInput,
            String expectedKey
    ) {
        return expectedKey.equals(m.checkpointKey())
                && m.schemaVersion() == SCHEMA_VERSION
                && keyInput.assetId().toString().equals(m.assetId())
                && keyInput.sourceVersionId().toString().equals(m.sourceVersionId())
                && keyInput.sourceVersionNumber() == m.sourceVersionNumber()
                && keyInput.sourceContentSha256().value().equals(m.sourceContentSha256())
                && keyInput.encodingProfile().id().equals(m.encodingProfile())
                && Objects.equals(keyInput.effectiveX264Preset(), m.effectiveX264Preset())
                && keyInput.segmentDurationSeconds() == m.segmentDurationSeconds()
                && keyInput.storageKeyFormat().name().equals(m.storageKeyFormat())
                && keyInput.normalizedSortedTiers().equals(m.requestedTiers());
    }

    private static boolean isManifestIntegrityValid(LocalEncodeCheckpointManifest m) {
        if (m.schemaVersion() != SCHEMA_VERSION
                || m.checkpointKey() == null
                || !SAFE_CHECKPOINT_KEY.matcher(m.checkpointKey()).matches()
                || m.manifestSha256() == null
                || m.manifestSha256().isBlank()
                || m.renditions() == null
                || m.renditions().isEmpty()) {
            return false;
        }
        String expected = computeManifestDigest(new LocalEncodeCheckpointManifest(
                m.schemaVersion(), m.checkpointKey(), m.assetId(), m.sourceVersionId(), m.sourceVersionNumber(),
                m.sourceContentSha256(), m.ownerJobId(), m.encodingProfile(), m.effectiveX264Preset(),
                m.segmentDurationSeconds(), m.storageKeyFormat(), m.requestedTiers(), m.durationSeconds(),
                m.attemptDirName(), m.totalSizeBytes(), m.totalObjectCount(), m.sealedAtIso(), m.expiresAtIso(),
                m.renditions(), ""
        ));
        return expected.equals(m.manifestSha256());
    }

    private static String computeManifestDigest(LocalEncodeCheckpointManifest unsigned) {
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(unsigned);
            return sha256Hex(bytes);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed computing checkpoint manifest digest.", ex);
        }
    }

    private static LocalEncodeCheckpointManifest readManifestOrNull(Path file) {
        try {
            return MAPPER.readValue(file.toFile(), LocalEncodeCheckpointManifest.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<Path> listManifestFiles(Path cpDir) {
        try (var stream = Files.list(cpDir)) {
            return stream
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(CHECKPOINT_FILE_PREFIX) && n.endsWith(CHECKPOINT_FILE_SUFFIX);
                    })
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .toList();
        } catch (IOException ex) {
            return List.of();
        }
    }

    private Path ensureRealScratchRoot() throws IOException {
        Files.createDirectories(scratchRootDir);
        return scratchRootDir.toRealPath();
    }

    private Optional<Path> resolveExistingRealScratchRoot() {
        try {
            if (!Files.isDirectory(scratchRootDir, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            return Optional.of(scratchRootDir.toRealPath());
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private static Path ensureCheckpointsDir(Path realScratchRoot) throws IOException {
        Path cpDir = realScratchRoot.resolve(CHECKPOINTS_DIR_NAME);
        Files.createDirectories(cpDir);
        return cpDir;
    }

    private static void deleteFileQuietly(Path file) {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
        }
    }

    private static Instant parseInstantOrNull(String raw) {
        try {
            return raw != null && !raw.isBlank() ? Instant.parse(raw) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static UUID parseUuidOrNull(String raw) {
        try {
            return raw != null && !raw.isBlank() ? UUID.fromString(raw) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static ContentHash sha256File(Path path) throws IOException {
        MessageDigest md = sha256();
        byte[] buf = new byte[STREAM_BUF];
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return ContentHash.of(HexFormat.of().formatHex(md.digest()));
    }

    private static String sha256Hex(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable.", ex);
        }
    }
}
