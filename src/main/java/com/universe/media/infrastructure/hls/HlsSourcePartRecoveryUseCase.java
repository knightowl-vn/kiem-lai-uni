package com.universe.media.infrastructure.hls;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded, opt-in local recovery primitive for abandoned {@code hls-src-*.mp4.part} source
 * download files with strict cross-process ownership revalidation and TOCTOU protection
 * (MS-08 HLS-2B3C3B1).
 *
 * <p><strong>Non-Activation &amp; Hard Exclusions:</strong>
 * <ul>
 *   <li>Not registered as a Spring bean or scheduled task; normal startup executes zero scans
 *       and zero deletions.</li>
 *   <li>Never deletes promoted {@code hls-src-*.mp4}, {@code hls-pkg-*} directories, marker-only
 *       orphans, legacy unmarked files, unknown sibling entries, or symlinks/junctions.</li>
 *   <li>Destructive mode fails closed with {@link RecoveryOutcomeStatus#UNSUPPORTED_FILESYSTEM}
 *       whenever the platform does not provide {@link SecureDirectoryStream} pinning,
 *       private POSIX {@code 0700} owner trust, and exact device/inode verification
 *       (including standard Java 17 NIO on Windows NTFS).</li>
 *   <li>Residual POSIX limits: Java 17 lacks an atomic compare-inode-and-unlink primitive
 *       ({@link SecureDirectoryStream#deleteFile} uses pathname-based {@code unlinkat}),
 *       {@code FileLock} is advisory on Linux, and {@code 0700} does not defend against hostile
 *       processes running under the same OS user identity.</li>
 * </ul>
 */
public class HlsSourcePartRecoveryUseCase {

    public enum RecoveryExecutionMode {
        DRY_RUN,
        DELETE_TEST_FIXTURE
    }

    enum RootTrustStatus {
        TRUSTED_PRIVATE_0700,
        UNSAFE_PERMISSIONS_OR_OWNER,
        ROOT_IDENTITY_CHANGED,
        UNSUPPORTED_OR_INCONCLUSIVE
    }

    record RootTrustResult(RootTrustStatus status, String detail) {
    }

    /**
     * Package-private activation token scoping destructive test-fixture deletion exclusively to an
     * explicitly authorized isolated temporary directory.
     *
     * <p><strong>Trust-Boundary Disclosure:</strong> Package-private visibility is an API
     * guardrail preventing accidental production invocation via public constructors and keeping
     * recovery unwired from Spring startup. It is <em>not</em> a security boundary against
     * arbitrary code executing inside the same package or JVM.
     */
    static final class TestFixtureDeletionAuthorization {
        static final TestFixtureDeletionAuthorization DISABLED =
                new TestFixtureDeletionAuthorization(false, null);

        private final boolean permitted;
        private final Path authorizedRoot;

        private TestFixtureDeletionAuthorization(boolean permitted, Path authorizedRoot) {
            this.permitted = permitted;
            this.authorizedRoot = authorizedRoot;
        }

        static TestFixtureDeletionAuthorization forIsolatedTestRoot(Path isolatedRoot) {
            Objects.requireNonNull(isolatedRoot, "isolatedRoot cannot be null.");
            Path normalized = isolatedRoot.toAbsolutePath().normalize();
            HlsPackagingProperties.validateDirectoryOutsideWorktree(
                    normalized, "HLS test-fixture recovery authorized root");
            return new TestFixtureDeletionAuthorization(true, normalized);
        }

        boolean isPermitted() {
            return permitted && authorizedRoot != null;
        }

        boolean isAuthorizedForRealRoot(Path realRoot) {
            if (!isPermitted() || realRoot == null) {
                return false;
            }
            try {
                return Files.exists(authorizedRoot, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(authorizedRoot)
                        && Objects.equals(authorizedRoot.toRealPath(), realRoot);
            } catch (IOException e) {
                return false;
            }
        }
    }

    public enum RecoveryOutcomeStatus {
        DRY_RUN_ELIGIBLE,
        DELETED_TEST_FIXTURE,
        TOO_RECENT,
        ACTIVE_OWNER,
        MARKER_MISSING,
        MARKER_MALFORMED,
        IDENTITY_CHANGED,
        UNSAFE_EXTERNAL_PROCESS,
        UNSAFE_PATH,
        UNSUPPORTED_FILESYSTEM,
        PARTIAL_MARKER_CLEANUP,
        IO_FAILURE,
        BUDGET_EXCEEDED
    }

    public record EntrySnapshot(
            boolean regularFile,
            boolean directory,
            boolean symbolicLink,
            boolean otherReparse,
            Object fileKey,
            Integer linkCount,
            Instant lastModifiedTime,
            long sizeBytes
    ) {
    }

    interface PinnedDirectoryBackend {
        PinnedDirectorySession openPinnedDirectory(Path configuredRoot) throws IOException;
    }

    interface PinnedDirectorySession extends AutoCloseable {
        Path realRoot();

        boolean supportsAtomicDirectoryDeletion();

        Object rootFileKey();

        boolean rootIdentityIntact() throws IOException;

        RootTrustResult verifyRootTrust() throws IOException;

        Optional<EntrySnapshot> statNoFollow(String entryName) throws IOException;

        List<String> listImmediateEntries(int limitPlusOne) throws IOException;

        void deleteFile(String entryName) throws IOException;

        @Override
        void close() throws IOException;
    }

    public record RecoveryCandidateResult(
            String entryName,
            String stem,
            RecoveryOutcomeStatus status,
            boolean targetDeleted,
            boolean markerDeleted,
            UUID ownerInstanceId,
            Long ownerPid,
            Instant markerAcquiredAt,
            Instant targetLastModifiedAt,
            String detail
    ) {
    }

    public record RecoveryBatchReport(
            RecoveryExecutionMode executionMode,
            Path configuredRoot,
            Instant executedAt,
            long elapsedMillis,
            HlsSourcePartCleanupPolicy policy,
            boolean budgetExceeded,
            int candidatesEvaluated,
            int deletionsSucceeded,
            List<RecoveryCandidateResult> results,
            Map<RecoveryOutcomeStatus, Long> countsByStatus
    ) {
        public RecoveryBatchReport {
            Objects.requireNonNull(executionMode, "executionMode cannot be null.");
            Objects.requireNonNull(configuredRoot, "configuredRoot cannot be null.");
            Objects.requireNonNull(executedAt, "executedAt cannot be null.");
            Objects.requireNonNull(policy, "policy cannot be null.");
            results = List.copyOf(Objects.requireNonNull(results, "results cannot be null."));
            countsByStatus = Map.copyOf(Objects.requireNonNull(countsByStatus, "countsByStatus cannot be null."));
        }
    }

    private final HlsScratchOwnership scratchOwnership;
    private final PinnedDirectoryBackend directoryBackend;
    private final Clock clock;
    private final LongSupplier nanoTimeSupplier;
    private final TestFixtureDeletionAuthorization deletionAuthorization;

    public HlsSourcePartRecoveryUseCase() {
        this(Clock.systemUTC());
    }

    HlsSourcePartRecoveryUseCase(Clock clock) {
        this(
                new HlsScratchOwnership(),
                new NioPinnedDirectoryBackend(),
                clock,
                System::nanoTime,
                TestFixtureDeletionAuthorization.DISABLED
        );
    }

    HlsSourcePartRecoveryUseCase(
            HlsScratchOwnership scratchOwnership,
            PinnedDirectoryBackend directoryBackend,
            Clock clock,
            LongSupplier nanoTimeSupplier
    ) {
        this(
                scratchOwnership,
                directoryBackend,
                clock,
                nanoTimeSupplier,
                TestFixtureDeletionAuthorization.DISABLED
        );
    }

    HlsSourcePartRecoveryUseCase(
            HlsScratchOwnership scratchOwnership,
            PinnedDirectoryBackend directoryBackend,
            Clock clock,
            LongSupplier nanoTimeSupplier,
            TestFixtureDeletionAuthorization deletionAuthorization
    ) {
        this.scratchOwnership = Objects.requireNonNull(scratchOwnership, "scratchOwnership cannot be null.");
        this.directoryBackend = Objects.requireNonNull(directoryBackend, "directoryBackend cannot be null.");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.deletionAuthorization = Objects.requireNonNull(
                deletionAuthorization, "deletionAuthorization cannot be null.");
    }

    public RecoveryCandidateResult recoverSingleCandidate(
            Path configuredRoot,
            String entryName,
            RecoveryExecutionMode mode,
            HlsSourcePartCleanupPolicy policy
    ) {
        return recoverSingleCandidate(configuredRoot, entryName, null, mode, policy);
    }

    public RecoveryCandidateResult recoverSingleCandidate(
            Path configuredRoot,
            String entryName,
            Object expectedTargetFileKeyHint,
            RecoveryExecutionMode mode,
            HlsSourcePartCleanupPolicy policy
    ) {
        Objects.requireNonNull(configuredRoot, "configuredRoot cannot be null.");
        Objects.requireNonNull(mode, "mode cannot be null.");
        Objects.requireNonNull(policy, "policy cannot be null.");
        enforceDeletionAuthorizationBoundary(mode);

        Instant now = Instant.now(clock);
        long deadlineNanos = addNanosCapped(nanoTimeSupplier.getAsLong(), policy.maxExecutionDuration().toNanos());

        if (isInvalidDirectEntryName(entryName)) {
            return outcome(entryName, null, RecoveryOutcomeStatus.UNSAFE_PATH,
                    false, false, null, null, null, null,
                    "Candidate entry must be a direct child filename");
        }

        try (PinnedDirectorySession session = directoryBackend.openPinnedDirectory(configuredRoot)) {
            if (mode == RecoveryExecutionMode.DELETE_TEST_FIXTURE
                    && !deletionAuthorization.isAuthorizedForRealRoot(session.realRoot())) {
                return outcome(entryName, extractStemIfAny(entryName), RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, null,
                        "Destructive cleanup rejected: root is not authorized by isolated test-fixture boundary");
            }
            return evaluateAndRecoverSingle(
                    session,
                    entryName,
                    expectedTargetFileKeyHint,
                    mode,
                    policy,
                    now,
                    deadlineNanos,
                    0
            );
        } catch (HlsScratchOwnership.ScratchOwnershipException soe) {
            return outcome(entryName, null, mapOwnershipFailure(soe.reason()),
                    false, false, null, null, null, null, soe.getMessage());
        } catch (IOException ioe) {
            return outcome(entryName, null, RecoveryOutcomeStatus.IO_FAILURE,
                    false, false, null, null, null, null,
                    "Failed opening pinned recovery directory: " + ioe.getMessage());
        }
    }

    public RecoveryBatchReport recoverDirectory(
            Path configuredRoot,
            RecoveryExecutionMode mode,
            HlsSourcePartCleanupPolicy policy
    ) {
        return recoverExplicitCandidates(configuredRoot, null, mode, policy);
    }

    public RecoveryBatchReport recoverExplicitCandidates(
            Path configuredRoot,
            List<String> explicitCandidateNames,
            RecoveryExecutionMode mode,
            HlsSourcePartCleanupPolicy policy
    ) {
        Objects.requireNonNull(configuredRoot, "configuredRoot cannot be null.");
        Objects.requireNonNull(mode, "mode cannot be null.");
        Objects.requireNonNull(policy, "policy cannot be null.");
        enforceDeletionAuthorizationBoundary(mode);

        Instant executedAt = Instant.now(clock);
        long startNanos = nanoTimeSupplier.getAsLong();
        long deadlineNanos = addNanosCapped(startNanos, policy.maxExecutionDuration().toNanos());

        List<RecoveryCandidateResult> results = new ArrayList<>();
        boolean budgetExceeded = false;
        int evaluated = 0;
        int deletions = 0;

        try (PinnedDirectorySession session = directoryBackend.openPinnedDirectory(configuredRoot)) {
            if (mode == RecoveryExecutionMode.DELETE_TEST_FIXTURE
                    && !deletionAuthorization.isAuthorizedForRealRoot(session.realRoot())) {
                results.add(outcome("<root>", null, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, null,
                        "Destructive cleanup rejected: root is not authorized by isolated test-fixture boundary"));
            } else {
                List<String> candidates;
                if (explicitCandidateNames != null) {
                    candidates = explicitCandidateNames;
                } else {
                    List<String> listed = session.listImmediateEntries(policy.maxCandidatesPerRun() + 1);
                    if (listed.size() > policy.maxCandidatesPerRun()) {
                        budgetExceeded = true;
                        candidates = new ArrayList<>(listed.subList(0, policy.maxCandidatesPerRun()));
                    } else {
                        candidates = new ArrayList<>(listed);
                    }
                    candidates.sort(Comparator.naturalOrder());
                }

                for (String candidate : candidates) {
                    if (evaluated >= policy.maxCandidatesPerRun()) {
                        budgetExceeded = true;
                        results.add(outcome(candidate, null, RecoveryOutcomeStatus.BUDGET_EXCEEDED,
                                false, false, null, null, null, null,
                                "maxCandidatesPerRun (" + policy.maxCandidatesPerRun() + ") reached"));
                        break;
                    }
                    if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                        budgetExceeded = true;
                        results.add(outcome(candidate, null, RecoveryOutcomeStatus.BUDGET_EXCEEDED,
                                false, false, null, null, null, null,
                                "maxExecutionDuration reached"));
                        break;
                    }
                    evaluated++;
                    RecoveryCandidateResult item;
                    if (isInvalidDirectEntryName(candidate)) {
                        item = outcome(candidate, null, RecoveryOutcomeStatus.UNSAFE_PATH,
                                false, false, null, null, null, null,
                                "Candidate entry must be a direct child filename");
                    } else {
                        item = evaluateAndRecoverSingle(
                                session, candidate, null, mode, policy, executedAt, deadlineNanos, deletions);
                    }
                    results.add(item);
                    if (item.targetDeleted()) {
                        deletions++;
                    }
                    if (item.status() == RecoveryOutcomeStatus.BUDGET_EXCEEDED) {
                        budgetExceeded = true;
                        break;
                    }
                }
            }
        } catch (HlsScratchOwnership.ScratchOwnershipException soe) {
            results.add(outcome("<root>", null, mapOwnershipFailure(soe.reason()),
                    false, false, null, null, null, null, soe.getMessage()));
        } catch (IOException ioe) {
            results.add(outcome("<root>", null, RecoveryOutcomeStatus.IO_FAILURE,
                    false, false, null, null, null, null,
                    "Failed inspecting recovery root: " + ioe.getMessage()));
        }

        Map<RecoveryOutcomeStatus, Long> counts = new EnumMap<>(RecoveryOutcomeStatus.class);
        for (RecoveryCandidateResult r : results) {
            counts.merge(r.status(), 1L, Long::sum);
        }
        long elapsedMillis = Math.max(
                0L, Duration.ofNanos(Math.max(0L, nanoTimeSupplier.getAsLong() - startNanos)).toMillis());
        return new RecoveryBatchReport(
                mode,
                configuredRoot.toAbsolutePath().normalize(),
                executedAt,
                elapsedMillis,
                policy,
                budgetExceeded,
                evaluated,
                deletions,
                results,
                counts
        );
    }

    private RecoveryCandidateResult evaluateAndRecoverSingle(
            PinnedDirectorySession session,
            String entryName,
            Object expectedTargetFileKeyHint,
            RecoveryExecutionMode mode,
            HlsSourcePartCleanupPolicy policy,
            Instant now,
            long deadlineNanos,
            int deletionsSoFar
    ) {
        if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
            return outcome(entryName, null, RecoveryOutcomeStatus.BUDGET_EXCEEDED,
                    false, false, null, null, null, null,
                    "Execution deadline exceeded before candidate evaluation");
        }
        try {
            Optional<RecoveryCandidateResult> initialRootFailure =
                    checkRootTrust(session, entryName, null, mode, null, null, null, null);
            if (initialRootFailure.isPresent()) {
                return initialRootFailure.get();
            }

            Optional<EntrySnapshot> initialEntryOpt = session.statNoFollow(entryName);
            if (initialEntryOpt.isPresent()) {
                EntrySnapshot snap = initialEntryOpt.get();
                if (snap.symbolicLink() || snap.otherReparse()) {
                    return outcome(entryName, null, RecoveryOutcomeStatus.UNSAFE_PATH,
                            false, false, null, null, null, snap.lastModifiedTime(),
                            "Symbolic link or junction/reparse entry rejected without traversal");
                }
            }

            if (entryName.startsWith(HlsScratchOwnership.PACKAGING_STEM_PREFIX)
                    || isVerifiedSourceName(entryName)) {
                return outcome(entryName, extractStemIfAny(entryName), RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS,
                        false, false, null, null, null,
                        initialEntryOpt.map(EntrySnapshot::lastModifiedTime).orElse(null),
                        "Verified .mp4 and hls-pkg-* directories are unconditionally excluded from recovery deletion");
            }

            if (HlsScratchOwnership.extractStemFromMarkerFileName(entryName).isPresent()) {
                return outcome(entryName, HlsScratchOwnership.extractStemFromMarkerFileName(entryName).get(),
                        RecoveryOutcomeStatus.UNSAFE_PATH, false, false, null, null, null,
                        initialEntryOpt.map(EntrySnapshot::lastModifiedTime).orElse(null),
                        "Sidecar marker-only orphan is never deleted independently");
            }

            if (!isSourcePartName(entryName)) {
                return outcome(entryName, null, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null,
                        initialEntryOpt.map(EntrySnapshot::lastModifiedTime).orElse(null),
                        "Non-managed file excluded from source-part recovery");
            }

            Optional<String> stemOpt = HlsScratchOwnership.extractStemFromSourceFileName(entryName);
            if (stemOpt.isEmpty()) {
                return outcome(entryName, null, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, null,
                        "Invalid managed source-part stem");
            }
            String stem = stemOpt.get();

            if (initialEntryOpt.isEmpty()) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, null,
                        "Target .mp4.part entry does not exist");
            }

            EntrySnapshot initialTarget = initialEntryOpt.get();
            if (!initialTarget.regularFile() || initialTarget.directory()
                    || hasInvalidOrMultipleHardlinks(initialTarget)) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, initialTarget.lastModifiedTime(),
                        "Target .mp4.part must be a verified single-link regular file (linkCount=1)");
            }
            if (expectedTargetFileKeyHint != null
                    && (initialTarget.fileKey() == null
                            || !Objects.equals(expectedTargetFileKeyHint, initialTarget.fileKey()))) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                        false, false, null, null, null, initialTarget.lastModifiedTime(),
                        "Target fileKey no longer matches prior diagnostic/caller expectation");
            }

            String promotedName = stem + HlsScratchOwnership.SOURCE_VERIFIED_SUFFIX;
            if (session.statNoFollow(promotedName).isPresent()) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS,
                        false, false, null, null, null, initialTarget.lastModifiedTime(),
                        "Matching promoted .mp4 exists; refusing cleanup");
            }

            String markerName = HlsScratchOwnership.MARKER_PREFIX + stem + HlsScratchOwnership.MARKER_SUFFIX;
            Optional<EntrySnapshot> initialMarkerOpt = session.statNoFollow(markerName);
            if (initialMarkerOpt.isEmpty()) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.MARKER_MISSING,
                        false, false, null, null, null, initialTarget.lastModifiedTime(),
                        "No ownership marker exists; fail-closed (never delete legacy/unmarked file)");
            }
            EntrySnapshot initialMarker = initialMarkerOpt.get();
            if (initialMarker.symbolicLink() || initialMarker.otherReparse()
                    || !initialMarker.regularFile() || hasInvalidOrMultipleHardlinks(initialMarker)) {
                return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                        false, false, null, null, null, initialTarget.lastModifiedTime(),
                        "Ownership marker is symlink, reparse point, non-regular, or invalid/multiple hardlinks");
            }

            try (HlsScratchOwnership.RecoveryOwnershipLease lease =
                         scratchOwnership.acquireForSourcePartRecovery(session.realRoot(), stem)) {
                Optional<RecoveryCandidateResult> lockedRootFailure = checkRootTrust(
                        session, entryName, stem, mode, lease.marker().instanceId(),
                        lease.marker().pid(), lease.marker().acquiredAt(), initialTarget.lastModifiedTime());
                if (lockedRootFailure.isPresent()) {
                    return lockedRootFailure.get();
                }
                if (session.statNoFollow(promotedName).isPresent()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), initialTarget.lastModifiedTime(),
                            "Promoted .mp4 appeared while acquiring recovery lock");
                }

                Optional<EntrySnapshot> lockedMarkerOpt = session.statNoFollow(markerName);
                if (lockedMarkerOpt.isEmpty()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), initialTarget.lastModifiedTime(),
                            "Marker disappeared under recovery lock");
                }
                EntrySnapshot lockedMarker = lockedMarkerOpt.get();
                if (lockedMarker.symbolicLink() || lockedMarker.otherReparse()
                        || !lockedMarker.regularFile() || hasInvalidOrMultipleHardlinks(lockedMarker)) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), initialTarget.lastModifiedTime(),
                            "Marker became unsafe or invalid link count under recovery lock");
                }
                if (fileKeyChanged(initialMarker.fileKey(), lockedMarker.fileKey())
                        || fileKeyChanged(lease.fileKey(), lockedMarker.fileKey())) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), initialTarget.lastModifiedTime(),
                            "Marker fileKey replaced concurrently");
                }

                Optional<EntrySnapshot> lockedTargetOpt = session.statNoFollow(entryName);
                if (lockedTargetOpt.isEmpty()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), initialTarget.lastModifiedTime(),
                            "Target .mp4.part disappeared before validation completed");
                }
                EntrySnapshot lockedTarget = lockedTargetOpt.get();
                if (lockedTarget.symbolicLink() || lockedTarget.otherReparse()
                        || !lockedTarget.regularFile() || hasInvalidOrMultipleHardlinks(lockedTarget)) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target .mp4.part became unsafe or invalid link count under recovery lock");
                }
                if (fileKeyChanged(initialTarget.fileKey(), lockedTarget.fileKey())
                        || (expectedTargetFileKeyHint != null
                                && !Objects.equals(expectedTargetFileKeyHint, lockedTarget.fileKey()))) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target .mp4.part fileKey replaced concurrently");
                }

                HlsSourcePartCleanupPolicy.TimestampAssessment ageCheck = policy.evaluateTimestamps(
                        now, lease.marker().acquiredAt(), lockedTarget.lastModifiedTime());
                if (ageCheck == HlsSourcePartCleanupPolicy.TimestampAssessment.TOO_RECENT) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.TOO_RECENT,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target or marker age has not reached policy minOrphanAge (" + policy.minOrphanAge() + ")");
                }
                if (ageCheck == HlsSourcePartCleanupPolicy.TimestampAssessment.FUTURE_OR_MISSING_TIMESTAMP) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.MARKER_MALFORMED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Future or missing timestamp rejected fail-closed");
                }
                if (ageCheck == HlsSourcePartCleanupPolicy.TimestampAssessment.INCONSISTENT_TIMESTAMPS) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target modification timestamp predates marker acquisition");
                }

                if (mode == RecoveryExecutionMode.DRY_RUN) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Eligible in DRY_RUN only; deletionPermitted=false");
                }

                Optional<RecoveryCandidateResult> destructiveRootCheck = checkRootTrust(
                        session, entryName, stem, mode, lease.marker().instanceId(),
                        lease.marker().pid(), lease.marker().acquiredAt(), lockedTarget.lastModifiedTime());
                if (destructiveRootCheck.isPresent()) {
                    return destructiveRootCheck.get();
                }

                if (!session.supportsAtomicDirectoryDeletion()
                        || initialTarget.fileKey() == null
                        || initialMarker.fileKey() == null
                        || lockedTarget.fileKey() == null
                        || lockedMarker.fileKey() == null
                        || isLinkCountMissing(initialTarget)
                        || isLinkCountMissing(initialMarker)
                        || isLinkCountMissing(lockedTarget)
                        || isLinkCountMissing(lockedMarker)) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Platform filesystem lacks SecureDirectoryStream pinning, private 0700 root trust, "
                                    + "inode fileKey, or verified linkCount==1; destructive deletion refused fail-closed");
                }

                if (deletionsSoFar >= policy.maxDeletionsPerRun()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.BUDGET_EXCEEDED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "maxDeletionsPerRun (" + policy.maxDeletionsPerRun() + ") reached");
                }
                if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.BUDGET_EXCEEDED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Execution deadline reached prior to deletion");
                }

                // Final pre-unlink checks directly before pinned SecureDirectoryStream.deleteFile
                Optional<RecoveryCandidateResult> preDeleteRootFailure = checkRootTrust(
                        session, entryName, stem, mode, lease.marker().instanceId(),
                        lease.marker().pid(), lease.marker().acquiredAt(), lockedTarget.lastModifiedTime());
                if (preDeleteRootFailure.isPresent()) {
                    return preDeleteRootFailure.get();
                }
                if (session.statNoFollow(promotedName).isPresent()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Promoted .mp4 appeared immediately before deletion");
                }
                Optional<EntrySnapshot> preDeleteTargetOpt = session.statNoFollow(entryName);
                if (preDeleteTargetOpt.isEmpty()
                        || preDeleteTargetOpt.get().symbolicLink()
                        || preDeleteTargetOpt.get().otherReparse()
                        || !preDeleteTargetOpt.get().regularFile()
                        || !Objects.equals(lockedTarget.fileKey(), preDeleteTargetOpt.get().fileKey())) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target entry identity changed immediately prior to pinned unlink");
                }
                if (hasInvalidOrMultipleHardlinks(preDeleteTargetOpt.get())) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target linkCount invalid or > 1 immediately prior to pinned unlink");
                }
                if (isLinkCountMissing(preDeleteTargetOpt.get())) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target linkCount unavailable immediately prior to pinned unlink");
                }

                try {
                    session.deleteFile(entryName);
                } catch (IOException deleteTargetEx) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.IO_FAILURE,
                            false, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Failed deleting target .mp4.part: " + deleteTargetEx.getMessage());
                }

                // Target deleted; reverify root & marker linkCount==1 + fileKey before unlinking marker
                Optional<RecoveryCandidateResult> preDeleteMarkerRootFailure = checkRootTrust(
                        session, entryName, stem, mode, lease.marker().instanceId(),
                        lease.marker().pid(), lease.marker().acquiredAt(), lockedTarget.lastModifiedTime());
                if (preDeleteMarkerRootFailure.isPresent()) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP,
                            true, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target deleted, but root trust failed before marker unlink: "
                                    + preDeleteMarkerRootFailure.get().detail());
                }
                Optional<EntrySnapshot> preDeleteMarkerOpt = session.statNoFollow(markerName);
                if (preDeleteMarkerOpt.isEmpty()
                        || preDeleteMarkerOpt.get().symbolicLink()
                        || preDeleteMarkerOpt.get().otherReparse()
                        || !preDeleteMarkerOpt.get().regularFile()
                        || hasInvalidOrMultipleHardlinks(preDeleteMarkerOpt.get())
                        || isLinkCountMissing(preDeleteMarkerOpt.get())
                        || !Objects.equals(lockedMarker.fileKey(), preDeleteMarkerOpt.get().fileKey())) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP,
                            true, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target deleted, but marker was replaced, altered, or linkCount unverifiable; "
                                    + "marker left untouched");
                }

                try {
                    session.deleteFile(markerName);
                    return outcome(entryName, stem, RecoveryOutcomeStatus.DELETED_TEST_FIXTURE,
                            true, true, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target .mp4.part and verified sidecar marker deleted cleanly under recovery lock");
                } catch (IOException deleteMarkerEx) {
                    return outcome(entryName, stem, RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP,
                            true, false, lease.marker().instanceId(), lease.marker().pid(),
                            lease.marker().acquiredAt(), lockedTarget.lastModifiedTime(),
                            "Target .mp4.part deleted, but marker cleanup failed (stranded marker preserved): "
                                    + deleteMarkerEx.getMessage());
                }
            }
        } catch (HlsScratchOwnership.ScratchOwnershipException soe) {
            return outcome(entryName, extractStemIfAny(entryName), mapOwnershipFailure(soe.reason()),
                    false, false, null, null, null, null, soe.getMessage());
        } catch (IOException ioe) {
            return outcome(entryName, extractStemIfAny(entryName), RecoveryOutcomeStatus.IO_FAILURE,
                    false, false, null, null, null, null,
                    "Recovery I/O failure: " + ioe.getMessage());
        }
    }

    private static RecoveryOutcomeStatus mapOwnershipFailure(HlsScratchOwnership.FailureReason reason) {
        return switch (reason) {
            case MARKER_MISSING -> RecoveryOutcomeStatus.MARKER_MISSING;
            case MARKER_MALFORMED -> RecoveryOutcomeStatus.MARKER_MALFORMED;
            case LOCK_HELD_BY_OTHER_PROCESS, SAME_JVM_LOCK_OVERLAP -> RecoveryOutcomeStatus.ACTIVE_OWNER;
            case UNSUPPORTED_FILESYSTEM_LOCK -> RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM;
            case UNSAFE_PATH_OR_LINK, MARKER_ALREADY_EXISTS -> RecoveryOutcomeStatus.UNSAFE_PATH;
            case LOCK_IO_FAILURE -> RecoveryOutcomeStatus.IO_FAILURE;
        };
    }

    private void enforceDeletionAuthorizationBoundary(RecoveryExecutionMode mode) {
        if (mode == RecoveryExecutionMode.DELETE_TEST_FIXTURE && !deletionAuthorization.isPermitted()) {
            throw new UnsupportedOperationException(
                    "Destructive source-part cleanup is disabled in production APIs; "
                            + "requires explicit isolated TestFixtureDeletionAuthorization"
            );
        }
    }

    private Optional<RecoveryCandidateResult> checkRootTrust(
            PinnedDirectorySession session,
            String entryName,
            String stem,
            RecoveryExecutionMode mode,
            UUID ownerInstanceId,
            Long ownerPid,
            Instant acquiredAt,
            Instant lastModifiedAt
    ) throws IOException {
        if (!session.rootIdentityIntact()) {
            return Optional.of(outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                    false, false, ownerInstanceId, ownerPid, acquiredAt, lastModifiedAt,
                    "Scratch root directory identity changed after pinned open"));
        }
        RootTrustResult trust = session.verifyRootTrust();
        if (trust.status() == RootTrustStatus.ROOT_IDENTITY_CHANGED) {
            return Optional.of(outcome(entryName, stem, RecoveryOutcomeStatus.IDENTITY_CHANGED,
                    false, false, ownerInstanceId, ownerPid, acquiredAt, lastModifiedAt, trust.detail()));
        }
        if (trust.status() == RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER) {
            return Optional.of(outcome(entryName, stem, RecoveryOutcomeStatus.UNSAFE_PATH,
                    false, false, ownerInstanceId, ownerPid, acquiredAt, lastModifiedAt, trust.detail()));
        }
        if (mode == RecoveryExecutionMode.DELETE_TEST_FIXTURE
                && session.supportsAtomicDirectoryDeletion()
                && trust.status() == RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE) {
            return Optional.of(outcome(entryName, stem, RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM,
                    false, false, ownerInstanceId, ownerPid, acquiredAt, lastModifiedAt, trust.detail()));
        }
        return Optional.empty();
    }

    private static boolean hasInvalidOrMultipleHardlinks(EntrySnapshot snapshot) {
        return snapshot.linkCount() != null && snapshot.linkCount() != 1;
    }

    private static boolean isLinkCountMissing(EntrySnapshot snapshot) {
        return snapshot.linkCount() == null;
    }

    private static boolean fileKeyChanged(Object expected, Object actual) {
        return expected != null && !Objects.equals(expected, actual);
    }

    private static boolean isInvalidDirectEntryName(String entryName) {
        return entryName == null
                || entryName.isBlank()
                || ".".equals(entryName)
                || "..".equals(entryName)
                || entryName.contains("/")
                || entryName.contains("\\");
    }

    private static boolean isSourcePartName(String entryName) {
        return entryName.startsWith(HlsScratchOwnership.SOURCE_STEM_PREFIX)
                && entryName.endsWith(HlsScratchOwnership.SOURCE_PART_SUFFIX);
    }

    private static boolean isVerifiedSourceName(String entryName) {
        return entryName.startsWith(HlsScratchOwnership.SOURCE_STEM_PREFIX)
                && entryName.endsWith(HlsScratchOwnership.SOURCE_VERIFIED_SUFFIX);
    }

    private static String extractStemIfAny(String entryName) {
        if (entryName == null) {
            return null;
        }
        Optional<String> fromSource = HlsScratchOwnership.extractStemFromSourceFileName(entryName);
        if (fromSource.isPresent()) {
            return fromSource.get();
        }
        Optional<String> fromMarker = HlsScratchOwnership.extractStemFromMarkerFileName(entryName);
        if (fromMarker.isPresent()) {
            return fromMarker.get();
        }
        if (entryName.startsWith(HlsScratchOwnership.PACKAGING_STEM_PREFIX)) {
            return entryName;
        }
        return null;
    }

    private static RecoveryCandidateResult outcome(
            String entryName,
            String stem,
            RecoveryOutcomeStatus status,
            boolean targetDeleted,
            boolean markerDeleted,
            UUID ownerInstanceId,
            Long ownerPid,
            Instant acquiredAt,
            Instant lastModifiedAt,
            String detail
    ) {
        return new RecoveryCandidateResult(
                entryName,
                stem,
                status,
                targetDeleted,
                markerDeleted,
                ownerInstanceId,
                ownerPid,
                acquiredAt,
                lastModifiedAt,
                detail
        );
    }

    private static long addNanosCapped(long startNanos, long durationNanos) {
        long result = startNanos + durationNanos;
        if (durationNanos > 0 && result < startNanos) {
            return Long.MAX_VALUE;
        }
        return result;
    }

    static PinnedDirectoryBackend getDefaultBackendForTest() {
        return new NioPinnedDirectoryBackend();
    }

    enum UnixIdentityMatch {
        EXACT_MATCH,
        IDENTITY_MISMATCH,
        INCONCLUSIVE_OR_UNSUPPORTED
    }

    record VerifiedUnixFileKey(long deviceId, long inode) {
    }

    private static final Pattern STRICT_UNIX_FILE_KEY_PATTERN =
            Pattern.compile("\\(dev=([0-9a-f]+),ino=([0-9]+)\\)");

    static Optional<VerifiedUnixFileKey> parseStrictUnixFileKey(Object fileKey) {
        if (fileKey == null) {
            return Optional.empty();
        }
        if (fileKey instanceof VerifiedUnixFileKey directKey) {
            return Optional.of(directKey);
        }
        String text = fileKey.toString();
        if (text == null) {
            return Optional.empty();
        }
        Matcher matcher = STRICT_UNIX_FILE_KEY_PATTERN.matcher(text);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String devHex = matcher.group(1);
        String inoDec = matcher.group(2);
        if ((devHex.length() > 1 && devHex.charAt(0) == '0')
                || (inoDec.length() > 1 && inoDec.charAt(0) == '0')) {
            return Optional.empty();
        }
        try {
            long dev = Long.parseUnsignedLong(devHex, 16);
            long ino = Long.parseUnsignedLong(inoDec, 10);
            return Optional.of(new VerifiedUnixFileKey(dev, ino));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    static boolean isExactIntegralNumber(Object value) {
        return value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long;
    }

    static UnixIdentityMatch verifyUnixIdentity(
            Object pinnedFileKeyBefore,
            Object pinnedFileKeyAfter,
            Map<String, Object> unixAttrs
    ) {
        if (pinnedFileKeyBefore == null || pinnedFileKeyAfter == null || unixAttrs == null) {
            return UnixIdentityMatch.INCONCLUSIVE_OR_UNSUPPORTED;
        }
        Optional<VerifiedUnixFileKey> beforeParsed = parseStrictUnixFileKey(pinnedFileKeyBefore);
        Optional<VerifiedUnixFileKey> afterParsed = parseStrictUnixFileKey(pinnedFileKeyAfter);
        if (beforeParsed.isEmpty() || afterParsed.isEmpty()) {
            return UnixIdentityMatch.INCONCLUSIVE_OR_UNSUPPORTED;
        }
        if (!Objects.equals(pinnedFileKeyBefore, pinnedFileKeyAfter)
                || !beforeParsed.get().equals(afterParsed.get())) {
            return UnixIdentityMatch.IDENTITY_MISMATCH;
        }
        Object unixFileKey = unixAttrs.get("fileKey");
        if (unixFileKey == null) {
            return UnixIdentityMatch.INCONCLUSIVE_OR_UNSUPPORTED;
        }
        Optional<VerifiedUnixFileKey> unixFileKeyParsed = parseStrictUnixFileKey(unixFileKey);
        if (unixFileKeyParsed.isEmpty()) {
            return UnixIdentityMatch.INCONCLUSIVE_OR_UNSUPPORTED;
        }
        Object devObj = unixAttrs.get("dev");
        Object inoObj = unixAttrs.get("ino");
        if (!isExactIntegralNumber(devObj) || !isExactIntegralNumber(inoObj)) {
            return UnixIdentityMatch.INCONCLUSIVE_OR_UNSUPPORTED;
        }
        long unixDev = ((Number) devObj).longValue();
        long unixIno = ((Number) inoObj).longValue();
        VerifiedUnixFileKey expected = beforeParsed.get();
        if (!Objects.equals(pinnedFileKeyBefore, unixFileKey)
                || !expected.equals(unixFileKeyParsed.get())
                || unixDev != expected.deviceId()
                || unixIno != expected.inode()) {
            return UnixIdentityMatch.IDENTITY_MISMATCH;
        }
        return UnixIdentityMatch.EXACT_MATCH;
    }

    static Integer extractVerifiedUnixLinkCount(
            Object pinnedFileKeyBefore,
            Object pinnedFileKeyAfter,
            Map<String, Object> unixAttrs
    ) {
        if (verifyUnixIdentity(pinnedFileKeyBefore, pinnedFileKeyAfter, unixAttrs) != UnixIdentityMatch.EXACT_MATCH) {
            return null;
        }
        Object nlinkVal = unixAttrs.get("nlink");
        if (!isExactIntegralNumber(nlinkVal)) {
            return null;
        }
        long nlink = ((Number) nlinkVal).longValue();
        if (nlink <= 0L) {
            return nlink < 0L ? -1 : 0;
        }
        if (nlink > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) nlink;
    }

    static RootTrustResult evaluateStrictUnixRootMode(Object modeVal) {
        if (!isExactIntegralNumber(modeVal)) {
            return new RootTrustResult(
                    RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                    "Scratch root unix:mode attribute is missing or not an exact integral number"
            );
        }
        long rawMode = ((Number) modeVal).longValue();
        if (rawMode < 0L) {
            return new RootTrustResult(
                    RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                    "Scratch root unix:mode attribute is negative"
            );
        }
        long fileTypeBits = rawMode & 0170000L;
        if (fileTypeBits != 0L && fileTypeBits != 0040000L) {
            return new RootTrustResult(
                    RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER,
                    "Scratch root unix:mode does not indicate a directory (type octal: 0"
                            + Long.toOctalString(fileTypeBits) + ")"
            );
        }
        long permAndSpecialBits = rawMode & 07777L;
        if (permAndSpecialBits != 00700L) {
            return new RootTrustResult(
                    RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER,
                    "Scratch root unix:mode must strictly be 0700 with zero setuid/setgid/sticky/group/other bits"
                            + " (got octal: 0" + Long.toOctalString(permAndSpecialBits) + ")"
            );
        }
        return new RootTrustResult(
                RootTrustStatus.TRUSTED_PRIVATE_0700,
                "Verified owner-only 0700 POSIX scratch root mode"
        );
    }

    private static final class NioPinnedDirectoryBackend implements PinnedDirectoryBackend {

        private static final boolean UNIX_VIEW_SUPPORTED =
                FileSystems.getDefault().supportedFileAttributeViews().contains("unix");
        private static final boolean POSIX_VIEW_SUPPORTED =
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
        private static final Set<PosixFilePermission> REQUIRED_PRIVATE_OWNER_PERMS = EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE
        );

        @Override
        public PinnedDirectorySession openPinnedDirectory(Path configuredRoot) throws IOException {
            Path realRoot = HlsScratchOwnership.validateDirectoryOutsideWorktree(
                    configuredRoot, "HLS source recovery root");
            BasicFileAttributes rootAttrs =
                    Files.readAttributes(realRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            DirectoryStream<Path> stream = Files.newDirectoryStream(realRoot);
            if (stream instanceof SecureDirectoryStream<?> && rootAttrs.fileKey() != null) {
                @SuppressWarnings("unchecked")
                SecureDirectoryStream<Path> secureStream = (SecureDirectoryStream<Path>) stream;
                return new SecureDirectorySession(realRoot, secureStream, rootAttrs.fileKey());
            }
            return new UnpinnedReadOnlyDirectorySession(realRoot, stream, rootAttrs.fileKey());
        }

        private static Integer readVerifiedSingleLinkCount(
                Path entryPath,
                BasicFileAttributeView pinnedView,
                Object pinnedFileKeyBefore
        ) {
            if (!UNIX_VIEW_SUPPORTED || pinnedView == null || pinnedFileKeyBefore == null) {
                return null;
            }
            try {
                // Limitation: Java 17 SecureDirectoryStream does not expose a public dirfd-relative unix:nlink
                // view, so we query unix:fileKey,nlink,ino,dev via realRoot.resolve(entryName) with
                // LinkOption.NOFOLLOW_LINKS and cross-check both before and after against the dirfd-pinned
                // BasicFileAttributes.fileKey() using exact device/inode verification (no atomic unlink-by-inode
                // exists in Java 17).
                Map<String, Object> unixAttrs = Files.readAttributes(
                        entryPath, "unix:fileKey,nlink,ino,dev", LinkOption.NOFOLLOW_LINKS);
                BasicFileAttributes attrsAfter = pinnedView.readAttributes();
                if (attrsAfter == null || attrsAfter.isSymbolicLink() || attrsAfter.isOther()
                        || !attrsAfter.isRegularFile()) {
                    return null;
                }
                return extractVerifiedUnixLinkCount(pinnedFileKeyBefore, attrsAfter.fileKey(), unixAttrs);
            } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
                return null;
            }
        }

        private static Optional<String> resolveCurrentProcessUser() {
            try {
                Optional<String> procUser = ProcessHandle.current().info().user();
                if (procUser.isPresent() && !procUser.get().isBlank()) {
                    return Optional.of(procUser.get().trim());
                }
            } catch (UnsupportedOperationException | SecurityException ignored) {
                return Optional.empty();
            }
            return Optional.empty();
        }

        private static final class SecureDirectorySession implements PinnedDirectorySession {

            private final Path realRoot;
            private final SecureDirectoryStream<Path> secureStream;
            private final Object initialRootKey;
            private List<String> preReadEntries = null;

            private SecureDirectorySession(
                    Path realRoot,
                    SecureDirectoryStream<Path> secureStream,
                    Object initialRootKey
            ) {
                this.realRoot = realRoot;
                this.secureStream = secureStream;
                this.initialRootKey = initialRootKey;
            }

            @Override
            public Path realRoot() {
                return realRoot;
            }

            @Override
            public boolean supportsAtomicDirectoryDeletion() {
                return initialRootKey != null;
            }

            @Override
            public Object rootFileKey() {
                return initialRootKey;
            }

            @Override
            public boolean rootIdentityIntact() throws IOException {
                if (!Files.exists(realRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(realRoot)) {
                    return false;
                }
                BasicFileAttributes attrs =
                        Files.readAttributes(realRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return attrs.isDirectory()
                        && !attrs.isSymbolicLink()
                        && !attrs.isOther()
                        && Objects.equals(initialRootKey, attrs.fileKey());
            }

            @Override
            public RootTrustResult verifyRootTrust() throws IOException {
                if (!rootIdentityIntact()) {
                    return new RootTrustResult(
                            RootTrustStatus.ROOT_IDENTITY_CHANGED,
                            "Pinned POSIX root directory identity changed or became symlink/reparse"
                    );
                }
                if (!POSIX_VIEW_SUPPORTED || !UNIX_VIEW_SUPPORTED) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "POSIX and unix file attribute views are required for scratch root trust verification"
                    );
                }
                Optional<String> currentUser = resolveCurrentProcessUser();
                if (currentUser.isEmpty()) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Current OS process user cannot be established reliably"
                    );
                }
                final PosixFileAttributes posixAttrs;
                try {
                    PosixFileAttributeView posixView = secureStream.getFileAttributeView(
                            Path.of("."), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                    if (posixView == null) {
                        return new RootTrustResult(
                                RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                                "SecureDirectoryStream PosixFileAttributeView unavailable for pinned scratch root"
                        );
                    }
                    posixAttrs = posixView.readAttributes();
                } catch (UnsupportedOperationException | IOException | SecurityException ex) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Failed reading POSIX permissions/owner for scratch root: " + ex.getMessage()
                    );
                }
                if (posixAttrs.owner() == null || posixAttrs.owner().getName() == null
                        || posixAttrs.permissions() == null) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Scratch root POSIX owner or permissions missing"
                    );
                }
                if (!posixAttrs.owner().getName().equals(currentUser.get())) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER,
                            "Scratch root owner [" + posixAttrs.owner().getName()
                                    + "] does not match process user [" + currentUser.get() + "]"
                    );
                }
                Set<PosixFilePermission> perms = posixAttrs.permissions();
                if (!perms.equals(REQUIRED_PRIVATE_OWNER_PERMS)) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER,
                            "Scratch root POSIX permissions must strictly be private 0700 (rwx------), got: " + perms
                    );
                }
                // Private 0700 permissions isolate other OS users but cannot defend against hostile processes
                // running under the same OS identity.
                final Map<String, Object> rootUnixAttrs;
                final PosixFileAttributes posixAttrsAfter;
                try {
                    rootUnixAttrs = Files.readAttributes(
                            realRoot, "unix:fileKey,dev,ino,mode", LinkOption.NOFOLLOW_LINKS);
                    PosixFileAttributeView posixViewAfter = secureStream.getFileAttributeView(
                            Path.of("."), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                    posixAttrsAfter = posixViewAfter == null ? null : posixViewAfter.readAttributes();
                } catch (UnsupportedOperationException | IOException | SecurityException ex) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Failed checking unix:mode on scratch root: " + ex.getMessage()
                    );
                }
                if (!rootIdentityIntact()) {
                    return new RootTrustResult(
                            RootTrustStatus.ROOT_IDENTITY_CHANGED,
                            "Pinned POSIX root directory identity changed around unix:mode check"
                    );
                }
                if (posixAttrsAfter == null || posixAttrsAfter.fileKey() == null) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Pinned POSIX root fileKey unavailable after unix:mode check"
                    );
                }
                UnixIdentityMatch rootIdentityMatch = verifyUnixIdentity(
                        initialRootKey, posixAttrsAfter.fileKey(), rootUnixAttrs);
                if (rootIdentityMatch == UnixIdentityMatch.IDENTITY_MISMATCH) {
                    return new RootTrustResult(
                            RootTrustStatus.ROOT_IDENTITY_CHANGED,
                            "Pinned POSIX root device/inode identity changed during root trust check"
                    );
                }
                if (rootIdentityMatch != UnixIdentityMatch.EXACT_MATCH) {
                    return new RootTrustResult(
                            RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                            "Pinned POSIX root device/inode identity could not be verified reliably"
                    );
                }
                RootTrustResult modeResult = evaluateStrictUnixRootMode(
                        rootUnixAttrs == null ? null : rootUnixAttrs.get("mode"));
                if (modeResult.status() != RootTrustStatus.TRUSTED_PRIVATE_0700) {
                    return modeResult;
                }
                return new RootTrustResult(
                        RootTrustStatus.TRUSTED_PRIVATE_0700,
                        "Verified owner-only 0700 POSIX scratch root"
                );
            }

            @Override
            public Optional<EntrySnapshot> statNoFollow(String entryName) throws IOException {
                Path rel = Path.of(entryName);
                BasicFileAttributeView view = secureStream.getFileAttributeView(
                        rel, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (view == null) {
                    return Optional.empty();
                }
                final BasicFileAttributes attrs;
                try {
                    attrs = view.readAttributes();
                } catch (NoSuchFileException missing) {
                    return Optional.empty();
                }
                boolean linkOrReparse = attrs.isSymbolicLink() || attrs.isOther();
                Integer linkCount = null;
                if (attrs.isRegularFile() && !linkOrReparse && attrs.fileKey() != null) {
                    linkCount = readVerifiedSingleLinkCount(realRoot.resolve(entryName), view, attrs.fileKey());
                }
                return Optional.of(new EntrySnapshot(
                        attrs.isRegularFile(),
                        attrs.isDirectory(),
                        attrs.isSymbolicLink(),
                        linkOrReparse && !attrs.isSymbolicLink(),
                        attrs.fileKey(),
                        linkCount,
                        attrs.lastModifiedTime().toInstant(),
                        attrs.size()
                ));
            }

            @Override
            public List<String> listImmediateEntries(int limitPlusOne) {
                if (preReadEntries == null) {
                    List<String> collected = new ArrayList<>();
                    Iterator<Path> it = secureStream.iterator();
                    while (it.hasNext() && collected.size() < limitPlusOne) {
                        collected.add(it.next().getFileName().toString());
                    }
                    preReadEntries = collected;
                }
                return preReadEntries;
            }

            @Override
            public void deleteFile(String entryName) throws IOException {
                secureStream.deleteFile(Path.of(entryName));
            }

            @Override
            public void close() throws IOException {
                secureStream.close();
            }
        }

        private static final class UnpinnedReadOnlyDirectorySession implements PinnedDirectorySession {

            private final Path realRoot;
            private final DirectoryStream<Path> stream;
            private final Object initialRootKey;
            private List<String> preReadEntries = null;

            private UnpinnedReadOnlyDirectorySession(
                    Path realRoot,
                    DirectoryStream<Path> stream,
                    Object initialRootKey
            ) {
                this.realRoot = realRoot;
                this.stream = stream;
                this.initialRootKey = initialRootKey;
            }

            @Override
            public Path realRoot() {
                return realRoot;
            }

            @Override
            public boolean supportsAtomicDirectoryDeletion() {
                return false;
            }

            @Override
            public Object rootFileKey() {
                return initialRootKey;
            }

            @Override
            public boolean rootIdentityIntact() throws IOException {
                if (!Files.exists(realRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(realRoot)) {
                    return false;
                }
                BasicFileAttributes attrs =
                        Files.readAttributes(realRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return attrs.isDirectory()
                        && !attrs.isSymbolicLink()
                        && !HlsScratchOwnership.isUnsafeLinkOrReparseEntry(realRoot, attrs)
                        && (initialRootKey == null || Objects.equals(initialRootKey, attrs.fileKey()));
            }

            @Override
            public RootTrustResult verifyRootTrust() throws IOException {
                if (!rootIdentityIntact()) {
                    return new RootTrustResult(
                            RootTrustStatus.ROOT_IDENTITY_CHANGED,
                            "Scratch root identity changed or became symlink/reparse"
                    );
                }
                return new RootTrustResult(
                        RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                        "Platform filesystem lacks SecureDirectoryStream and POSIX 0700 confinement checks"
                );
            }

            @Override
            public Optional<EntrySnapshot> statNoFollow(String entryName) throws IOException {
                Path child = realRoot.resolve(entryName).normalize();
                if (!realRoot.equals(child.getParent()) || !Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                    return Optional.empty();
                }
                boolean isSymLink = Files.isSymbolicLink(child);
                BasicFileAttributes attrs =
                        Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                boolean unsafeReparse = !isSymLink && HlsScratchOwnership.isUnsafeLinkOrReparseEntry(child, attrs);
                return Optional.of(new EntrySnapshot(
                        attrs.isRegularFile(),
                        attrs.isDirectory(),
                        isSymLink || attrs.isSymbolicLink(),
                        unsafeReparse,
                        attrs.fileKey(),
                        null,
                        attrs.lastModifiedTime().toInstant(),
                        attrs.size()
                ));
            }

            @Override
            public List<String> listImmediateEntries(int limitPlusOne) {
                if (preReadEntries == null) {
                    List<String> collected = new ArrayList<>();
                    Iterator<Path> it = stream.iterator();
                    while (it.hasNext() && collected.size() < limitPlusOne) {
                        collected.add(it.next().getFileName().toString());
                    }
                    preReadEntries = collected;
                }
                return preReadEntries;
            }

            @Override
            public void deleteFile(String entryName) {
                throw new UnsupportedOperationException(
                        "Pinned atomic directory deletion requires SecureDirectoryStream and non-null fileKey"
                );
            }

            @Override
            public void close() throws IOException {
                stream.close();
            }
        }
    }
}
