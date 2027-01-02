package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeMode;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Crash-safe, zero-heap-buffering durable tus v1.0.0 partial upload storage engine
 * (MS08-NEXT05-06 Stage E + FINAL01 FIX-02, FIX-03, FIX-05, FIX-07).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Streams chunks with a 64 KiB buffer directly to {@code incoming/<intakeId>.part} via {@link FileChannel}.</li>
 *   <li>Enforces per-request chunk cap, declared chunk length, and total authorized size strictly on
 *       <strong>actual streamed bytes</strong> (never trusting {@code Content-Length} alone, FIX-02).</li>
 *   <li>Calls {@code channel.force(false)} (fsync) strictly BEFORE committing durable {@code uploaded_offset_bytes} to MySQL.</li>
 *   <li>Truncates partial files back to the authoritative durable DB offset on crash, disconnect, or rejected chunk.</li>
 *   <li>Verifies cryptographic {@code 1 MiB} prefix SHA-256 fingerprints on resume so a different same-size file
 *       can never be silently appended to an existing partial upload (FIX-05).</li>
 *   <li>Uses an atomic quota reservation ledger + bounded lock/counter maps so concurrent sessions cannot overcommit disk
 *       or leak heap memory (FIX-07).</li>
 *   <li>Promotes verified files into deterministic collision-safe {@code sources/uploads/<stem>-<fullIntakeUuid>.mp4}
 *       without blind overwrite, supporting crash-safe recovery if the JVM stops before DB commit (FIX-03).</li>
 *   <li>NEVER deletes or modifies accepted originals under {@code sources/}.</li>
 * </ul>
 */
@Service
public class WorkerTusUploadStorageService {

    private static final Logger log = LoggerFactory.getLogger(WorkerTusUploadStorageService.class);
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final Set<String> WINDOWS_RESERVED_STEMS = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    public static final class UploadRejectedException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;

        public UploadRejectedException(int httpStatus, String errorCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }

        public int httpStatus() { return httpStatus; }
        public String errorCode() { return errorCode; }
    }

    public record UploadProgressState(
            UUID intakeId,
            long uploadedOffsetBytes,
            long declaredSizeBytes,
            MediaSourceIntakeStatus status,
            String expectedContentSha256
    ) {
        public UploadProgressState(
                UUID intakeId,
                long uploadedOffsetBytes,
                long declaredSizeBytes,
                MediaSourceIntakeStatus status
        ) {
            this(intakeId, uploadedOffsetBytes, declaredSizeBytes, status, null);
        }
    }

    private final MediaWorkerNodeProperties workerProperties;
    private final LocalFirstSourceStorageProperties localFirstPropertiesOrNull;
    private final MediaSourceIntakeRepositoryPort intakeRepository;
    private final MediaWorkerNodeHeartbeatService heartbeatServiceOrNull;
    private volatile ObjectProvider<WorkerSourceIntakeProcessor> intakeProcessorProvider;

    @Autowired(required = false)
    public void setIntakeProcessor(ObjectProvider<WorkerSourceIntakeProcessor> provider) {
        this.intakeProcessorProvider = provider;
    }
    private final ClockPort clockPort;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    private final long maxPatchChunkBytes;

    private final ConcurrentHashMap<UUID, ReentrantLock> intakeLocks = new ConcurrentHashMap<>();
    private final Semaphore globalTransferSemaphore;
    private final ConcurrentHashMap<String, AtomicInteger> activePerAdmin = new ConcurrentHashMap<>();
    private final Object quotaLock = new Object();
    private final Map<UUID, Long> activeChunkReservations = new ConcurrentHashMap<>();

    @Autowired
    public WorkerTusUploadStorageService(
            MediaWorkerNodeProperties workerProperties,
            ObjectProvider<LocalFirstSourceStorageProperties> localFirstPropertiesProvider,
            MediaSourceIntakeRepositoryPort intakeRepository,
            ObjectProvider<MediaWorkerNodeHeartbeatService> heartbeatServiceProvider,
            ClockPort clockPort,
            PlatformTransactionManager txManager
    ) {
        this(
                workerProperties,
                localFirstPropertiesProvider,
                intakeRepository,
                heartbeatServiceProvider,
                clockPort,
                txManager,
                Math.max(workerProperties.defaultChunkSizeBytes() * 2L, 64L * 1024L * 1024L)
        );
    }

    WorkerTusUploadStorageService(
            MediaWorkerNodeProperties workerProperties,
            ObjectProvider<LocalFirstSourceStorageProperties> localFirstPropertiesProvider,
            MediaSourceIntakeRepositoryPort intakeRepository,
            ObjectProvider<MediaWorkerNodeHeartbeatService> heartbeatServiceProvider,
            ClockPort clockPort,
            PlatformTransactionManager txManager,
            long maxPatchChunkBytes
    ) {
        this.workerProperties = Objects.requireNonNull(workerProperties, "workerProperties cannot be null.");
        this.localFirstPropertiesOrNull = localFirstPropertiesProvider != null ? localFirstPropertiesProvider.getIfAvailable() : null;
        this.intakeRepository = Objects.requireNonNull(intakeRepository, "intakeRepository cannot be null.");
        this.heartbeatServiceOrNull = heartbeatServiceProvider != null ? heartbeatServiceProvider.getIfAvailable() : null;
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.maxPatchChunkBytes = Math.max(1024L, maxPatchChunkBytes);
        TransactionTemplate wt = new TransactionTemplate(txManager);
        wt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.writeTx = wt;
        TransactionTemplate rt = new TransactionTemplate(txManager);
        rt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rt.setReadOnly(true);
        this.readTx = rt;
        this.globalTransferSemaphore = new Semaphore(workerProperties.maxConcurrentTransfers(), true);
    }

    public long maxPatchChunkBytes() {
        return maxPatchChunkBytes;
    }

    int trackedIntakeLockCount() {
        return intakeLocks.size();
    }

    int trackedAdminCounterCount() {
        return activePerAdmin.size();
    }

    public Path resolveIncomingRootDir() {
        if (workerProperties.incomingRootDir() != null) {
            return workerProperties.incomingRootDir();
        }
        if (localFirstPropertiesOrNull != null && localFirstPropertiesOrNull.allowedRootDir() != null) {
            Path parent = localFirstPropertiesOrNull.allowedRootDir().getParent();
            if (parent != null) {
                return parent.resolve("incoming").toAbsolutePath().normalize();
            }
            return localFirstPropertiesOrNull.allowedRootDir().resolve(".incoming").toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "kiemlai-worker-incoming").toAbsolutePath().normalize();
    }

    public Path resolvePartialFilePath(UUID intakeId) {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        Path root = resolveIncomingRootDir();
        Path file = root.resolve(intakeId + ".part").normalize();
        if (!file.startsWith(root)) {
            throw new IllegalStateException("Incoming file path escaped incoming root.");
        }
        return file;
    }

    /**
     * Deterministic, collision-safe managed relative path under {@code sources/uploads/}.
     * Uses the full 36-char {@code intakeId} UUID so two distinct intakes can never collide.
     */
    public static String resolveDeterministicFinalRelativePath(String originalFilename, UUID intakeId) {
        return "uploads/" + buildSafeFinalFilename(originalFilename, intakeId);
    }

    public Path resolveDeterministicFinalFilePath(String originalFilename, UUID intakeId) {
        if (localFirstPropertiesOrNull == null || localFirstPropertiesOrNull.allowedRootDir() == null) {
            throw new IllegalStateException("media.hls.local-first.allowed-root-dir is not configured on this Worker.");
        }
        Path sourcesRoot = localFirstPropertiesOrNull.allowedRootDir().toAbsolutePath().normalize();
        Path uploadsDir = sourcesRoot.resolve("uploads").normalize();
        if (!uploadsDir.startsWith(sourcesRoot)) {
            throw new IllegalStateException("Resolved uploads directory escapes sources root.");
        }
        String safeFilename = buildSafeFinalFilename(originalFilename, intakeId);
        Path targetFile = uploadsDir.resolve(safeFilename).normalize();
        if (!targetFile.startsWith(uploadsDir)) {
            throw new IllegalStateException("Finalized source path escaped uploads directory.");
        }
        return targetFile;
    }

    public UploadProgressState createOrInitializeUpload(
            UUID intakeId,
            long uploadLengthHeader,
            String actorPrincipal,
            String requiredContentSha256
    ) {
        String normalizedContentSha256 = requireValidContentSha256(requiredContentSha256);
        ReentrantLock lock = intakeLocks.computeIfAbsent(intakeId, k -> new ReentrantLock());
        lock.lock();
        try {
            MediaSourceIntake intake = readTx.execute(s -> intakeRepository.findById(intakeId))
                    .orElseThrow(() -> new UploadRejectedException(404, "INTAKE_NOT_FOUND", "Không tìm thấy phiên tải lên."));
            ensureRemoteUploadEditable(intake);
            if (uploadLengthHeader != intake.getDeclaredSizeBytes()) {
                throw new UploadRejectedException(
                        400,
                        "UPLOAD_LENGTH_MISMATCH",
                        "Upload-Length (" + uploadLengthHeader + ") không khớp kích thước đã ủy quyền (" + intake.getDeclaredSizeBytes() + ")."
                );
            }
            verifyContentIdentityMatchesIfRecorded(intake, normalizedContentSha256);

            long remainingToReserve = Math.max(0L, intake.getDeclaredSizeBytes() - intake.getUploadedOffsetBytes());
            reserveIncomingQuotaAtomic(intakeId, remainingToReserve);
            try {
                Path incomingRoot = resolveIncomingRootDir();
                Files.createDirectories(incomingRoot);
                Path partFile = resolvePartialFilePath(intakeId);
                reconcilePartialFileToDurableOffset(partFile, intake.getUploadedOffsetBytes());

                MediaSourceIntake updated = writeTx.execute(s -> {
                    MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intakeId)
                            .orElseThrow(() -> new UploadRejectedException(404, "INTAKE_NOT_FOUND", "Không tìm thấy phiên tải lên."));
                    ensureRemoteUploadEditable(locked);
                    verifyContentIdentityMatchesIfRecorded(locked, normalizedContentSha256);
                    if (locked.getExpectedContentSha256() == null) {
                        locked.recordExpectedContentSha256(normalizedContentSha256, clockPort.now());
                    }
                    locked.markReceivingStarted(clockPort.now());
                    return intakeRepository.save(locked);
                });
                return new UploadProgressState(
                        updated.getId(),
                        updated.getUploadedOffsetBytes(),
                        updated.getDeclaredSizeBytes(),
                        updated.getStatus(),
                        updated.getExpectedContentSha256()
                );
            } finally {
                releaseIncomingQuotaReservation(intakeId);
            }
        } catch (IOException ex) {
            throw new UploadRejectedException(500, "INCOMING_IO_ERROR", "Không thể khởi tạo tệp tạm trên máy xử lý.");
        } finally {
            unlockAndPruneLock(intakeId, lock);
        }
    }

    public UploadProgressState inspectDurableOffset(UUID intakeId, String requiredContentSha256) {
        String normalizedContentSha256 = requireValidContentSha256(requiredContentSha256);
        ReentrantLock lock = intakeLocks.computeIfAbsent(intakeId, k -> new ReentrantLock());
        lock.lock();
        try {
            MediaSourceIntake intake = readTx.execute(s -> intakeRepository.findById(intakeId))
                    .orElseThrow(() -> new UploadRejectedException(404, "INTAKE_NOT_FOUND", "Không tìm thấy phiên tải lên."));
            if (intake.getStatus() == MediaSourceIntakeStatus.CANCELLED) {
                throw new UploadRejectedException(410, "UPLOAD_CANCELLED", "Phiên tải lên đã bị hủy.");
            }
            if (intake.getUploadedOffsetBytes() > 0L) {
                requireRecordedContentIdentityMatches(intake, normalizedContentSha256);
            } else {
                verifyContentIdentityMatchesIfRecorded(intake, normalizedContentSha256);
            }
            if (intake.getSourceMode() == MediaSourceIntakeMode.REMOTE_UPLOAD
                    && !intake.getStatus().isTransferComplete()) {
                Path partFile = resolvePartialFilePath(intakeId);
                if (Files.exists(partFile, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        reconcilePartialFileToDurableOffset(partFile, intake.getUploadedOffsetBytes());
                    } catch (IOException ignored) {
                        // Non-fatal on HEAD; next PATCH reconciles strictly
                    }
                }
            }
            return new UploadProgressState(
                    intake.getId(),
                    intake.getUploadedOffsetBytes(),
                    intake.getDeclaredSizeBytes(),
                    intake.getStatus(),
                    intake.getExpectedContentSha256()
            );
        } finally {
            unlockAndPruneLock(intakeId, lock);
        }
    }

    public UploadProgressState appendChunk(
            UUID intakeId,
            long expectedOffset,
            long declaredChunkLengthOrMinusOne,
            InputStream bodyStream,
            String actorPrincipal,
            String requiredContentSha256
    ) {
        if (expectedOffset < 0L) {
            throw new UploadRejectedException(400, "INVALID_OFFSET", "Upload-Offset không hợp lệ.");
        }
        String normalizedContentSha256 = requireValidContentSha256(requiredContentSha256);
        String adminKey = (actorPrincipal != null && !actorPrincipal.isBlank()) ? actorPrincipal.trim() : "admin";
        if (!globalTransferSemaphore.tryAcquire()) {
            throw new UploadRejectedException(429, "TOO_MANY_CONCURRENT_TRANSFERS", "Máy xử lý đang nhận đủ số luồng tải lên đồng thời — vui lòng thử lại sau.");
        }
        if (!tryAcquireAdminPermit(adminKey)) {
            globalTransferSemaphore.release();
            throw new UploadRejectedException(429, "ADMIN_CONCURRENCY_LIMIT", "Bạn đã đạt giới hạn luồng tải lên đồng thời.");
        }
        if (heartbeatServiceOrNull != null) {
            heartbeatServiceOrNull.incrementActiveTransfers();
        }

        ReentrantLock lock = intakeLocks.computeIfAbsent(intakeId, k -> new ReentrantLock());
        if (!lock.tryLock()) {
            releaseTransferPermits(adminKey);
            throw new UploadRejectedException(409, "CONCURRENT_CHUNK_WRITER", "Đang có một yêu cầu ghi dữ liệu khác cho cùng phiên tải lên.");
        }
        boolean reservedQuota = false;
        Path partFile = null;
        long durableOffset = 0L;
        try {
            MediaSourceIntake intake = readTx.execute(s -> intakeRepository.findById(intakeId))
                    .orElseThrow(() -> new UploadRejectedException(404, "INTAKE_NOT_FOUND", "Không tìm thấy phiên tải lên."));
            ensureRemoteUploadEditable(intake);
            requireRecordedContentIdentityMatches(intake, normalizedContentSha256);

            durableOffset = intake.getUploadedOffsetBytes();
            long declaredTotal = intake.getDeclaredSizeBytes();
            if (expectedOffset != durableOffset) {
                throw new UploadRejectedException(
                        409,
                        "OFFSET_MISMATCH",
                        "Upload-Offset không khớp (client=" + expectedOffset + ", server=" + durableOffset + ")."
                );
            }
            long remainingAllowed = declaredTotal - durableOffset;
            if (declaredChunkLengthOrMinusOne > remainingAllowed) {
                throw new UploadRejectedException(413, "CHUNK_EXCEEDS_DECLARED_SIZE", "Dữ liệu vượt quá kích thước tệp đã khai báo.");
            }
            if (declaredChunkLengthOrMinusOne > maxPatchChunkBytes) {
                throw new UploadRejectedException(413, "CHUNK_TOO_LARGE", "Kích thước phần tải lên vượt giới hạn cho phép (" + maxPatchChunkBytes + " bytes).");
            }

            long reserveBytes = declaredChunkLengthOrMinusOne >= 0
                    ? Math.min(declaredChunkLengthOrMinusOne, remainingAllowed)
                    : Math.min(maxPatchChunkBytes, remainingAllowed);
            reserveIncomingQuotaAtomic(intakeId, reserveBytes);
            reservedQuota = true;

            Path incomingRoot = resolveIncomingRootDir();
            Files.createDirectories(incomingRoot);
            partFile = resolvePartialFilePath(intakeId);
            reconcilePartialFileToDurableOffset(partFile, durableOffset);

            long written = 0L;
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            try (FileChannel channel = FileChannel.open(
                    partFile,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE
            )) {
                channel.position(durableOffset);
                int read;
                while ((read = bodyStream.read(buf)) != -1) {
                    long nextWritten = written + read;
                    if (nextWritten > maxPatchChunkBytes) {
                        truncateAndForceQuietly(channel, durableOffset);
                        throw new UploadRejectedException(
                                413,
                                "CHUNK_TOO_LARGE",
                                "Luồng dữ liệu vượt quá giới hạn kích thước mỗi phần (" + maxPatchChunkBytes + " bytes)."
                        );
                    }
                    if (nextWritten > remainingAllowed) {
                        truncateAndForceQuietly(channel, durableOffset);
                        throw new UploadRejectedException(
                                413,
                                "UPLOAD_SIZE_EXCEEDED",
                                "Tổng dữ liệu vượt quá kích thước tệp đã ủy quyền."
                        );
                    }
                    if (declaredChunkLengthOrMinusOne >= 0L && nextWritten > declaredChunkLengthOrMinusOne) {
                        truncateAndForceQuietly(channel, durableOffset);
                        throw new UploadRejectedException(
                                400,
                                "CHUNK_LENGTH_MISMATCH",
                                "Số byte thực nhận vượt quá Content-Length đã khai báo."
                        );
                    }
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, read);
                    while (bb.hasRemaining()) {
                        channel.write(bb);
                    }
                    written = nextWritten;
                }
                if (declaredChunkLengthOrMinusOne >= 0L && written != declaredChunkLengthOrMinusOne) {
                    truncateAndForceQuietly(channel, durableOffset);
                    throw new UploadRejectedException(
                            400,
                            "INCOMPLETE_CHUNK_BODY",
                            "Luồng tải lên bị ngắt giữa chừng (nhận " + written + "/" + declaredChunkLengthOrMinusOne + " bytes)."
                    );
                }
                // FSYNC strictly BEFORE committing durable offset to DB
                channel.force(false);
            } catch (IOException streamIoEx) {
                reconcilePartialFileQuietly(partFile, durableOffset);
                throw new UploadRejectedException(499, "CLIENT_DISCONNECTED", "Kết nối truyền tệp bị gián đoạn trước khi hoàn tất phần dữ liệu.");
            }

            long newOffset = durableOffset + written;
            final long finalDurableOffset = durableOffset;
            MediaSourceIntake saved = writeTx.execute(s -> {
                MediaSourceIntake locked = intakeRepository.findByIdForUpdate(intakeId)
                        .orElseThrow(() -> new UploadRejectedException(404, "INTAKE_NOT_FOUND", "Không tìm thấy phiên tải lên."));
                ensureRemoteUploadEditable(locked);
                requireRecordedContentIdentityMatches(locked, normalizedContentSha256);
                if (locked.getUploadedOffsetBytes() != finalDurableOffset) {
                    throw new UploadRejectedException(409, "OFFSET_RACE", "Phiên tải lên đã thay đổi offset đồng thời.");
                }
                locked.advanceUploadedOffset(newOffset, clockPort.now());
                return intakeRepository.save(locked);
            });
            if (saved != null && saved.getStatus() == MediaSourceIntakeStatus.SOURCE_RECEIVED) {
                ObjectProvider<WorkerSourceIntakeProcessor> provider = this.intakeProcessorProvider;
                WorkerSourceIntakeProcessor proc = provider != null ? provider.getIfAvailable() : null;
                if (proc != null) {
                    proc.signalIntakeReady();
                }
            }
            return new UploadProgressState(
                    saved.getId(),
                    saved.getUploadedOffsetBytes(),
                    saved.getDeclaredSizeBytes(),
                    saved.getStatus(),
                    saved.getExpectedContentSha256()
            );
        } catch (UploadRejectedException ex) {
            throw ex;
        } catch (IOException ex) {
            if (partFile != null) {
                reconcilePartialFileQuietly(partFile, durableOffset);
            }
            throw new UploadRejectedException(500, "CHUNK_WRITE_FAILED", "Lỗi ghi tệp tạm trên máy xử lý.");
        } finally {
            if (reservedQuota) {
                releaseIncomingQuotaReservation(intakeId);
            }
            unlockAndPruneLock(intakeId, lock);
            releaseTransferPermits(adminKey);
        }
    }

    public void terminateAndDeletePartial(UUID intakeId, String actorPrincipal, String reason) {
        ReentrantLock lock = intakeLocks.computeIfAbsent(intakeId, k -> new ReentrantLock());
        lock.lock();
        try {
            boolean deletedAllowed = Boolean.TRUE.equals(writeTx.execute(s -> {
                MediaSourceIntake intake = intakeRepository.findByIdForUpdate(intakeId).orElse(null);
                if (intake == null) {
                    return false;
                }
                if (!intake.getStatus().isTerminal() && !intake.getStatus().isTransferComplete()) {
                    intake.cancel(reason != null ? reason : ("Đã hủy tải lên bởi " + actorPrincipal), clockPort.now());
                    intakeRepository.save(intake);
                    return true;
                }
                return false;
            }));
            if (deletedAllowed) {
                deletePartialQuietly(intakeId);
            }
        } finally {
            unlockAndPruneLock(intakeId, lock);
        }
    }

    /**
     * Backward-compatible overload computing expected size/hash from the partial file directly.
     */
    public String promoteVerifiedPartialToSources(UUID intakeId, String originalFilename) throws IOException {
        Path partFile = resolvePartialFilePath(intakeId);
        if (Files.isRegularFile(partFile, LinkOption.NOFOLLOW_LINKS)) {
            long size = Files.size(partFile);
            String sha = computeFullFileSha256(partFile);
            return promoteVerifiedPartialToSources(intakeId, originalFilename, sha, size);
        }
        Path targetFile = resolveDeterministicFinalFilePath(originalFilename, intakeId);
        if (Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) {
            return resolveDeterministicFinalRelativePath(originalFilename, intakeId);
        }
        throw new IOException("Verified partial file missing: " + intakeId);
    }

    /**
     * Crash-safe, deterministic, collision-safe promotion from {@code incoming/<intakeId>.part} into
     * {@code <allowedRootDir>/uploads/<sanitized>-<fullIntakeUuid>.mp4} (FIX-03).
     *
     * <p>Guarantees:
     * <ul>
     *   <li>If target already exists (e.g. Worker crashed after move before DB commit), validates size and
     *       exact SHA-256 before idempotent adoption; fails closed on any content mismatch (NEVER blindly overwrites).</li>
     *   <li>Uses {@code ATOMIC_MOVE} on the same volume (zero full-file copy).</li>
     *   <li>If cross-volume ({@link AtomicMoveNotSupportedException}), performs a two-phase staged copy to
     *       {@code uploads/.tmp-<intakeId>.mp4} -> fsync -> same-directory {@code ATOMIC_MOVE} -> size verify -> delete partial.</li>
     * </ul>
     */
    public String promoteVerifiedPartialToSources(
            UUID intakeId,
            String originalFilename,
            String expectedSha256,
            long expectedSizeBytes
    ) throws IOException {
        Objects.requireNonNull(intakeId, "intakeId cannot be null.");
        if (expectedSha256 == null || expectedSha256.length() != 64 || expectedSizeBytes <= 0L) {
            throw new IllegalArgumentException("Valid expectedSha256 and expectedSizeBytes are required for promotion.");
        }

        Path targetFile = resolveDeterministicFinalFilePath(originalFilename, intakeId);
        Path uploadsDir = targetFile.getParent();
        Files.createDirectories(uploadsDir);
        String relativePath = resolveDeterministicFinalRelativePath(originalFilename, intakeId);
        Path partFile = resolvePartialFilePath(intakeId);

        if (Files.exists(targetFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(targetFile)) {
                throw new IOException("TARGET_COLLISION_CONFLICT: Final source target is not a regular file: " + relativePath);
            }
            long existingSize = Files.size(targetFile);
            String existingSha = existingSize == expectedSizeBytes ? computeFullFileSha256(targetFile) : "";
            if (existingSize == expectedSizeBytes && constantTimeEqualsAscii(expectedSha256, existingSha)) {
                deletePartialQuietly(intakeId);
                return relativePath;
            }
            throw new IOException("TARGET_COLLISION_CONFLICT: Existing file at " + relativePath
                    + " does not match verified SHA-256; refusing to overwrite.");
        }

        if (!Files.isRegularFile(partFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(partFile)) {
            throw new IOException("Verified partial file missing: " + intakeId);
        }

        try {
            Files.move(partFile, targetFile, StandardCopyOption.ATOMIC_MOVE);
            return relativePath;
        } catch (AtomicMoveNotSupportedException ex) {
            // Documented crash-safe cross-filesystem fallback: copy to hidden temp inside target directory,
            // fsync, then same-directory ATOMIC_MOVE (never uses REPLACE_EXISTING over unrelated files).
            Path stagedTemp = uploadsDir.resolve(".tmp-" + intakeId + ".mp4").normalize();
            if (!stagedTemp.startsWith(uploadsDir)) {
                throw new IOException("Staged temp path escaped uploads directory.");
            }
            try {
                try (InputStream in = Files.newInputStream(partFile, StandardOpenOption.READ);
                     FileChannel outCh = FileChannel.open(
                             stagedTemp,
                             StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE
                     )) {
                    byte[] buf = new byte[STREAM_BUFFER_BYTES];
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, read);
                        while (bb.hasRemaining()) {
                            outCh.write(bb);
                        }
                    }
                    outCh.force(true);
                }
                if (Files.size(stagedTemp) != expectedSizeBytes) {
                    Files.deleteIfExists(stagedTemp);
                    throw new IOException("Staged cross-volume copy size mismatch for intake " + intakeId);
                }
                Files.move(stagedTemp, targetFile, StandardCopyOption.ATOMIC_MOVE);
                deletePartialQuietly(intakeId);
                return relativePath;
            } catch (IOException copyEx) {
                try { Files.deleteIfExists(stagedTemp); } catch (IOException ignored) {}
                throw copyEx;
            }
        }
    }

    /**
     * Cleans ONLY expired incomplete uploads ({@code WAITING_FOR_TRANSFER} / {@code RECEIVING_SOURCE})
     * that are not actively locked by an in-flight chunk writer (FIX-07).
     * NEVER deletes {@code SOURCE_RECEIVED}, {@code VALIDATING_SOURCE}, {@code SOURCE_VERIFIED},
     * {@code PACKAGING_JOB_CREATED}, or any finalized file under {@code sources/}.
     */
    public int cleanupExpiredPartialUploads() {
        Instant now = clockPort.now();
        var expired = readTx.execute(s -> intakeRepository.findExpiredIncompleteUploads(now, 50));
        if (expired == null || expired.isEmpty()) {
            return 0;
        }
        int cleaned = 0;
        for (MediaSourceIntake item : expired) {
            UUID id = item.getId();
            ReentrantLock lock = intakeLocks.computeIfAbsent(id, k -> new ReentrantLock());
            if (!lock.tryLock()) {
                continue; // Active upload in progress; never delete under writer!
            }
            try {
                boolean cancelled = Boolean.TRUE.equals(writeTx.execute(s -> {
                    MediaSourceIntake locked = intakeRepository.findByIdForUpdate(id).orElse(null);
                    if (locked == null) {
                        return false;
                    }
                    if ((locked.getStatus() == MediaSourceIntakeStatus.WAITING_FOR_TRANSFER
                            || locked.getStatus() == MediaSourceIntakeStatus.RECEIVING_SOURCE)
                            && locked.getUploadExpiresAt() != null
                            && !locked.getUploadExpiresAt().isAfter(clockPort.now())) {
                        locked.cancel("Phiên tải lên tạm hết hạn lưu giữ (quá thời gian cho phép).", clockPort.now());
                        intakeRepository.save(locked);
                        return true;
                    }
                    return false;
                }));
                if (cancelled) {
                    deletePartialQuietly(id);
                    cleaned++;
                }
            } finally {
                unlockAndPruneLock(id, lock);
            }
        }
        cleaned += cleanupOrphanPartialFilesOnDisk(now);
        return cleaned;
    }

    /**
     * Sweeps proven orphan {@code .part} files in {@code incoming/} older than 48 hours whose
     * intake UUID no longer exists in {@code media_source_intakes} and is not actively locked (DEF-17).
     * NEVER touches {@code sources/} or any file with an active/existing intake row.
     */
    int cleanupOrphanPartialFilesOnDisk(Instant now) {
        int cleaned = 0;
        Path incomingRoot = resolveIncomingRootDir();
        if (incomingRoot == null || !Files.isDirectory(incomingRoot, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        Instant cutoff = now.minus(Duration.ofHours(48));
        try (var stream = Files.list(incomingRoot)) {
            for (Path candidate : stream.toList()) {
                if (candidate == null || Files.isSymbolicLink(candidate) || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = candidate.getFileName().toString();
                if (!name.endsWith(".part")) {
                    continue;
                }
                String rawId = name.substring(0, name.length() - ".part".length());
                UUID parsedId;
                try {
                    parsedId = UUID.fromString(rawId);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                Instant lastMod = Files.getLastModifiedTime(candidate, LinkOption.NOFOLLOW_LINKS).toInstant();
                if (lastMod.isAfter(cutoff)) {
                    continue;
                }
                ReentrantLock lock = intakeLocks.computeIfAbsent(parsedId, k -> new ReentrantLock());
                if (!lock.tryLock()) {
                    continue;
                }
                try {
                    boolean hasDbRow = Boolean.TRUE.equals(readTx.execute(s -> intakeRepository.findById(parsedId).isPresent()));
                    if (!hasDbRow && Files.deleteIfExists(candidate)) {
                        cleaned++;
                    }
                } finally {
                    unlockAndPruneLock(parsedId, lock);
                }
            }
        } catch (IOException ex) {
            log.warn("Orphan partial upload scan skipped: {}", ex.getMessage());
        }
        return cleaned;
    }

    public void deletePartialQuietly(UUID intakeId) {
        try {
            Path partFile = resolvePartialFilePath(intakeId);
            if (Files.exists(partFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(partFile)) {
                Files.deleteIfExists(partFile);
            }
        } catch (IOException ex) {
            log.warn("Failed to remove partial upload {}: {}", intakeId, ex.getMessage());
        }
    }

    static String buildSafeFinalFilename(String originalFilename, UUID intakeId) {
        String raw = originalFilename != null ? originalFilename.trim() : "video.mp4";
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String base = slash >= 0 ? raw.substring(slash + 1) : raw;
        int colon = base.indexOf(':');
        if (colon >= 0) {
            base = base.substring(0, colon);
        }
        base = Normalizer.normalize(base, Normalizer.Form.NFC);
        if (base.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            base = base.substring(0, base.length() - 4);
        }
        String sanitized = base.replaceAll("[\\p{Cntrl}:*?\"<>|/\\\\]", "_").trim();
        sanitized = sanitized.replaceAll("^\\.+|\\.+$", "").trim();
        int firstDot = sanitized.indexOf('.');
        String leadingStem = (firstDot >= 0 ? sanitized.substring(0, firstDot) : sanitized).trim();
        if (sanitized.isEmpty()
                || WINDOWS_RESERVED_STEMS.contains(sanitized.toUpperCase(Locale.ROOT))
                || WINDOWS_RESERVED_STEMS.contains(leadingStem.toUpperCase(Locale.ROOT))) {
            sanitized = "source";
        }
        if (sanitized.length() > 110) {
            sanitized = sanitized.substring(0, 110).trim();
        }
        return sanitized + "-" + intakeId.toString() + ".mp4";
    }

    private void ensureRemoteUploadEditable(MediaSourceIntake intake) {
        if (intake.getSourceMode() != MediaSourceIntakeMode.REMOTE_UPLOAD) {
            throw new UploadRejectedException(400, "INVALID_SOURCE_MODE", "Phiên này không phải phiên tải lên từ xa.");
        }
        if (intake.getStatus() == MediaSourceIntakeStatus.CANCELLED) {
            throw new UploadRejectedException(410, "UPLOAD_CANCELLED", "Phiên tải lên đã bị hủy.");
        }
        if (intake.getStatus().isTransferComplete()) {
            throw new UploadRejectedException(409, "UPLOAD_ALREADY_COMPLETED", "Tệp nguồn đã được tiếp nhận đầy đủ.");
        }
        if (intake.getUploadExpiresAt() != null && !intake.getUploadExpiresAt().isAfter(clockPort.now())) {
            throw new UploadRejectedException(410, "UPLOAD_EXPIRED", "Phiên tải lên đã hết hạn.");
        }
    }

    private static String requireValidContentSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new UploadRejectedException(
                    400,
                    "MISSING_CONTENT_IDENTITY",
                    "Thiếu header X-Upload-Content-Sha256 (mã SHA-256 toàn phần của tệp nguồn)."
            );
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.matches("^[0-9a-f]{64}$")) {
            throw new UploadRejectedException(
                    400,
                    "INVALID_CONTENT_IDENTITY",
                    "Header X-Upload-Content-Sha256 phải là chuỗi hex SHA-256 64 ký tự."
            );
        }
        return trimmed;
    }

    private static void verifyContentIdentityMatchesIfRecorded(MediaSourceIntake intake, String providedContentSha256) {
        if (intake.getExpectedContentSha256() == null) {
            return;
        }
        if (!constantTimeEqualsAscii(intake.getExpectedContentSha256(), providedContentSha256)) {
            throw new UploadRejectedException(
                    409,
                    "RESUME_FILE_MISMATCH",
                    "Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đang tải dở — vui lòng chọn đúng tệp MP4 ban đầu để tiếp tục."
            );
        }
    }

    private static void requireRecordedContentIdentityMatches(MediaSourceIntake intake, String providedContentSha256) {
        if (intake.getExpectedContentSha256() == null) {
            throw new UploadRejectedException(
                    409,
                    "MISSING_CONTENT_IDENTITY",
                    "Phiên tải lên chưa có mã xác thực SHA-256 toàn phần — vui lòng khởi tạo lại bằng POST kèm X-Upload-Content-Sha256."
            );
        }
        if (!constantTimeEqualsAscii(intake.getExpectedContentSha256(), providedContentSha256)) {
            throw new UploadRejectedException(
                    409,
                    "RESUME_FILE_MISMATCH",
                    "Tệp vừa chọn không khớp mã SHA-256 toàn phần của tệp gốc đang tải dở — vui lòng chọn đúng tệp MP4 ban đầu để tiếp tục."
            );
        }
    }

    private static boolean constantTimeEqualsAscii(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                b.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII)
        );
    }

    private void reserveIncomingQuotaAtomic(UUID intakeId, long requiredAdditionalBytes) throws IOException {
        long needed = Math.max(0L, requiredAdditionalBytes);
        synchronized (quotaLock) {
            Path incomingRoot = resolveIncomingRootDir();
            Files.createDirectories(incomingRoot);
            FileStore store = Files.getFileStore(incomingRoot);
            long usable = store.getUsableSpace();
            long alreadyReservedByOthers = activeChunkReservations.entrySet().stream()
                    .filter(e -> !e.getKey().equals(intakeId))
                    .mapToLong(Map.Entry::getValue)
                    .sum();
            long minReserve = workerProperties.minFreeSourceBytes();
            if (usable - alreadyReservedByOthers - needed < minReserve) {
                throw new UploadRejectedException(
                        507,
                        "INSUFFICIENT_STORAGE",
                        "Dung lượng đĩa khả dụng trên máy xử lý dưới ngưỡng an toàn — tạm ngưng nhận tệp mới."
                );
            }
            long currentIncomingBytes = computeIncomingTotalBytes(incomingRoot);
            if (currentIncomingBytes + alreadyReservedByOthers + needed > workerProperties.maxIncomingTotalBytes()) {
                throw new UploadRejectedException(
                        507,
                        "INCOMING_QUOTA_EXCEEDED",
                        "Tổng dung lượng vùng đệm nhận tệp đã đạt giới hạn cấu hình."
                );
            }
            activeChunkReservations.put(intakeId, needed);
        }
    }

    private void releaseIncomingQuotaReservation(UUID intakeId) {
        synchronized (quotaLock) {
            activeChunkReservations.remove(intakeId);
        }
    }

    private static long computeIncomingTotalBytes(Path incomingRoot) {
        long total = 0L;
        try (var stream = Files.list(incomingRoot)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    total += Files.size(p);
                }
            }
        } catch (IOException ignored) {
            return total;
        }
        return total;
    }

    private static void reconcilePartialFileToDurableOffset(Path partFile, long durableOffset) throws IOException {
        if (!Files.exists(partFile, LinkOption.NOFOLLOW_LINKS)) {
            if (durableOffset > 0L) {
                throw new UploadRejectedException(410, "PARTIAL_FILE_MISSING", "Tệp tạm trên máy xử lý không còn tồn tại; vui lòng tạo phiên tải lên mới.");
            }
            Files.createFile(partFile);
            return;
        }
        if (Files.isSymbolicLink(partFile) || !Files.isRegularFile(partFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new UploadRejectedException(500, "UNSAFE_PARTIAL_FILE", "Tệp tạm không hợp lệ.");
        }
        long physicalSize = Files.size(partFile);
        if (physicalSize < durableOffset) {
            throw new UploadRejectedException(409, "PARTIAL_FILE_TRUNCATED", "Kích thước tệp tạm nhỏ hơn offset đã ghi nhận.");
        }
        if (physicalSize > durableOffset) {
            try (FileChannel ch = FileChannel.open(partFile, StandardOpenOption.WRITE)) {
                ch.truncate(durableOffset);
                ch.force(false);
            }
        }
    }

    private static void truncateAndForceQuietly(FileChannel channel, long targetOffset) {
        try {
            channel.truncate(targetOffset);
            channel.force(false);
        } catch (IOException ignored) {
            // Best-effort rollback before throwing rejected exception
        }
    }

    private static void reconcilePartialFileQuietly(Path partFile, long durableOffset) {
        try {
            if (Files.isRegularFile(partFile, LinkOption.NOFOLLOW_LINKS) && Files.size(partFile) > durableOffset) {
                try (FileChannel ch = FileChannel.open(partFile, StandardOpenOption.WRITE)) {
                    ch.truncate(durableOffset);
                    ch.force(false);
                }
            }
        } catch (IOException ignored) {
            // Reconciled again strictly on next HEAD or PATCH
        }
    }

    public static String computePrefixSha256(Path file, long prefixBytes) throws IOException {
        MessageDigest md = sha256Digest();
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        long remaining = Math.max(0L, prefixBytes);
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ)) {
            while (remaining > 0L) {
                int toRead = (int) Math.min(buf.length, remaining);
                int read = in.read(buf, 0, toRead);
                if (read == -1) break;
                md.update(buf, 0, read);
                remaining -= read;
            }
        }
        return HexFormat.of().formatHex(md.digest()).toLowerCase(Locale.ROOT);
    }

    static String computeFullFileSha256(Path file) throws IOException {
        MessageDigest md = sha256Digest();
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                md.update(buf, 0, read);
            }
        }
        return HexFormat.of().formatHex(md.digest()).toLowerCase(Locale.ROOT);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable.", ex);
        }
    }

    private boolean tryAcquireAdminPermit(String adminKey) {
        int limit = workerProperties.maxConcurrentTransfersPerAdmin();
        final boolean[] acquired = {false};
        activePerAdmin.compute(adminKey, (k, existing) -> {
            AtomicInteger counter = existing != null ? existing : new AtomicInteger(0);
            if (counter.get() < limit) {
                counter.incrementAndGet();
                acquired[0] = true;
            }
            return counter.get() > 0 ? counter : null;
        });
        return acquired[0];
    }

    private void releaseTransferPermits(String adminKey) {
        if (heartbeatServiceOrNull != null) {
            heartbeatServiceOrNull.decrementActiveTransfers();
        }
        activePerAdmin.computeIfPresent(adminKey, (k, counter) -> {
            int next = counter.decrementAndGet();
            return next > 0 ? counter : null;
        });
        globalTransferSemaphore.release();
    }

    private void unlockAndPruneLock(UUID intakeId, ReentrantLock lock) {
        try {
            if (!lock.hasQueuedThreads()) {
                intakeLocks.remove(intakeId, lock);
            }
        } finally {
            lock.unlock();
        }
    }
}
