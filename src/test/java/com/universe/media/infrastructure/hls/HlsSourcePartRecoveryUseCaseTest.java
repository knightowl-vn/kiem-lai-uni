package com.universe.media.infrastructure.hls;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("MS-08 HLS-2B3C3B1: Bounded Source-Part Recovery Policy, Ownership & TOCTOU Tests")
class HlsSourcePartRecoveryUseCaseTest {

    private static final Instant NOW = Instant.parse("2026-12-04T15:00:00Z");
    private static final Instant OLD_ENOUGH = NOW.minus(Duration.ofHours(25));
    private static final Instant TOO_RECENT = NOW.minus(Duration.ofHours(1));

    @Test
    @DisplayName("C3B1 Tests 1-11, 20, 29, 30: Policy validation, real-FS DRY_RUN, exclusions, and Windows fail-closed UNSUPPORTED_FILESYSTEM")
    void policyRealFsDryRunExclusionsAndPlatformFailClosed(@TempDir Path tempDir) throws Exception {
        // Policy bounds validation
        HlsSourcePartCleanupPolicy policy = HlsSourcePartCleanupPolicy.defaults();
        assertThat(policy.minOrphanAge()).isEqualTo(Duration.ofHours(24));
        assertThat(policy.maxCandidatesPerRun()).isEqualTo(100);
        assertThat(policy.maxDeletionsPerRun()).isEqualTo(25);
        assertThatThrownBy(() -> new HlsSourcePartCleanupPolicy(Duration.ZERO, 10, 5, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsSourcePartCleanupPolicy(Duration.ofHours(24), 10, 11, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);

        Path root = createPrivateTestRoot(tempDir.resolve("src-root"));
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside"));
        Path outsideTarget = Files.writeString(outsideDir.resolve("hls-src-outside.mp4.part"), "preserve");
        Path unrelated = Files.writeString(root.resolve("keep-unrelated.txt"), "keep");
        Path subDir = Files.createDirectories(root.resolve("nested-dir"));
        Files.writeString(subDir.resolve("child.txt"), "nested-keep");

        // 1. Old released .mp4.part with valid marker
        Path oldPart = createAgedFixture(root, "hls-src-old", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        // 2. Too-recent .mp4.part
        Path recentPart = createAgedFixture(root, "hls-src-recent", ".mp4.part", TOO_RECENT, TOO_RECENT);
        // 3. Active same-JVM owner
        Path activeJvmPart = Files.writeString(root.resolve("hls-src-samejvm.mp4.part"), "active");
        HlsScratchOwnership agedOwnership = createOwnershipWithClock(OLD_ENOUGH);
        HlsScratchOwnership.OwnershipLease sameJvmLease =
                agedOwnership.acquireForSourcePart(root, activeJvmPart, UUID.randomUUID());

        // 5 & 11. Unmarked legacy .mp4.part
        Path legacyPart = Files.writeString(root.resolve("hls-src-legacy.mp4.part"), "legacy");
        Files.setLastModifiedTime(legacyPart, FileTime.from(OLD_ENOUGH));
        // 6. Malformed marker
        Path corruptPart = Files.writeString(root.resolve("hls-src-corrupt.mp4.part"), "corrupt");
        Files.writeString(root.resolve(".hls-src-corrupt.owner.lock"), "corrupt-bytes");
        Files.setLastModifiedTime(corruptPart, FileTime.from(OLD_ENOUGH));
        // 8. Promoted verified .mp4 (never deleted)
        Path verifiedMp4 = createAgedFixture(root, "hls-src-verified", ".mp4", OLD_ENOUGH, OLD_ENOUGH);
        // 9. Packaging dir hls-pkg-* (never deleted)
        Path pkgDir = Files.createDirectories(root.resolve("hls-pkg-neverdelete"));
        Files.writeString(pkgDir.resolve("master.m3u8"), "#EXTM3U");
        // 10. Marker-only orphan
        Path strayMarker = Files.writeString(root.resolve(".hls-src-stray.owner.lock"),
                validMarkerText("hls-src-stray", OLD_ENOUGH));

        // Public & clock-only constructors MUST fail closed on DELETE_TEST_FIXTURE while allowing DRY_RUN
        HlsSourcePartRecoveryUseCase publicUseCase = new HlsSourcePartRecoveryUseCase();
        HlsSourcePartRecoveryUseCase dryRunOnlyUseCase = new HlsSourcePartRecoveryUseCase(Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(dryRunOnlyUseCase.recoverSingleCandidate(root, "hls-src-old.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE);
        Path publicDryRoot = createPrivateTestRoot(tempDir.resolve("public-dry-root"));
        Instant realAged = Instant.now().minus(Duration.ofHours(48));
        createAgedFixture(publicDryRoot, "hls-src-pubdry", ".mp4.part", realAged, realAged);
        assertThat(publicUseCase.recoverSingleCandidate(publicDryRoot, "hls-src-pubdry.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE);
        assertThatThrownBy(() -> publicUseCase.recoverSingleCandidate(root, "hls-src-old.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> dryRunOnlyUseCase.recoverDirectory(root,
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy))
                .isInstanceOf(UnsupportedOperationException.class);

        // Wrong isolated root authorization MUST fail closed with UNSAFE_PATH
        HlsSourcePartRecoveryUseCase wrongRootUseCase = createRealUseCase(NOW, tempDir.resolve("wrong-root"));
        assertThat(wrongRootUseCase.recoverSingleCandidate(root, "hls-src-old.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);

        HlsSourcePartRecoveryUseCase realUseCase = createRealUseCase(NOW, root);
        try {
            // 4 & 20. Real second JVM active owner
            Process externalHolder = startPartLockHolderSubprocess(root, "hls-src-extjvm");
            try {
                Files.setLastModifiedTime(root.resolve("hls-src-extjvm.mp4.part"), FileTime.from(OLD_ENOUGH));

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-old.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-recent.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.TOO_RECENT);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-samejvm.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.ACTIVE_OWNER);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-extjvm.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.ACTIVE_OWNER);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-legacy.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.MARKER_MISSING);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-corrupt.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.MARKER_MALFORMED);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-src-verified.mp4",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS);

                assertThat(realUseCase.recoverSingleCandidate(root, "hls-pkg-neverdelete",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS);

                assertThat(realUseCase.recoverSingleCandidate(root, ".hls-src-stray.owner.lock",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);

                // Path escape outside root & recursive subdir rejected
                assertThat(realUseCase.recoverSingleCandidate(root, "../outside/hls-src-outside.mp4.part",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
                assertThat(realUseCase.recoverSingleCandidate(root, "nested-dir",
                                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);

                // Check real-platform atomic support vs Windows NTFS fail-closed
                boolean realPosixSecure = isRealPosixSecureDirectorySupported(root);
                var deleteAttempt = realUseCase.recoverSingleCandidate(root, "hls-src-old.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
                if (realPosixSecure) {
                    assertThat(deleteAttempt.status())
                            .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DELETED_TEST_FIXTURE);
                    assertThat(Files.exists(oldPart)).isFalse();
                    assertThat(Files.exists(root.resolve(".hls-src-old.owner.lock"))).isFalse();

                    // Deliberately unsafe POSIX 0755 root must fail closed with UNSAFE_PATH (zero deletion)
                    Path unsafePosixRoot = createPosixDirWithMode(tempDir.resolve("unsafe-posix-0755"), "rwxr-xr-x");
                    Path unsafePart = createAgedFixture(
                            unsafePosixRoot, "hls-src-unsafe755", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
                    HlsSourcePartRecoveryUseCase unsafeRootUseCase = createRealUseCase(NOW, unsafePosixRoot);
                    assertThat(unsafeRootUseCase.recoverSingleCandidate(unsafePosixRoot, "hls-src-unsafe755.mp4.part",
                                    HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                            .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
                    assertThat(Files.exists(unsafePart)).isTrue();
                    assertThat(Files.exists(unsafePosixRoot.resolve(".hls-src-unsafe755.owner.lock"))).isTrue();
                } else {
                    // On Windows NTFS (no SecureDirectoryStream / null fileKey), must fail closed!
                    assertThat(deleteAttempt.status())
                            .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
                    assertThat(Files.exists(oldPart)).isTrue();
                }
            } finally {
                externalHolder.destroyForcibly();
                externalHolder.waitFor(5, TimeUnit.SECONDS);
            }

            // Confirm excluded files, siblings, nested dir, and outside dir stay 100% intact
            assertThat(Files.exists(recentPart)).isTrue();
            assertThat(Files.exists(legacyPart)).isTrue();
            assertThat(Files.exists(corruptPart)).isTrue();
            assertThat(Files.exists(verifiedMp4)).isTrue();
            assertThat(Files.isDirectory(pkgDir)).isTrue();
            assertThat(Files.exists(strayMarker)).isTrue();
            assertThat(Files.exists(unrelated)).isTrue();
            assertThat(Files.exists(subDir.resolve("child.txt"))).isTrue();
            assertThat(Files.exists(outsideTarget)).isTrue();
        } finally {
            Files.deleteIfExists(activeJvmPart);
            sameJvmLease.releaseAndDeleteMarker();
        }
    }

    @Test
    @DisplayName("C3B1 Tests 7, 12-19, 21-28: TOCTOU identity races, pinned deletion under lock, partial cleanup, budgets, and idempotency")
    void deterministicToctouRacesPinnedDeletionPartialCleanupAndBudgets(@TempDir Path tempDir) throws Exception {
        Path root = createPrivateTestRoot(tempDir.resolve("sim-posix-root"));
        Path part1 = createAgedFixture(root, "hls-src-d1", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker1 = root.resolve(".hls-src-d1.owner.lock");

        SimulatedPinnedBackend simBackend = new SimulatedPinnedBackend(root);
        HlsSourcePartRecoveryUseCase useCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(),
                simBackend,
                Clock.fixed(NOW, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(root)
        );
        HlsSourcePartCleanupPolicy policy = HlsSourcePartCleanupPolicy.defaults();

        // 7. Stale C3A1 diagnostic finding followed by changed fileKey / ownership
        HlsScratchOrphanDiagnosticsService diag = new HlsScratchOrphanDiagnosticsService(
                root, tempDir.resolve("unused-pkg"), new HlsScratchOwnership(),
                Clock.fixed(NOW, ZoneOffset.UTC), HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery.defaults()
        );
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport diagReport = diag.scan();
        assertThat(diagReport.findings()).singleElement().satisfies(f ->
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification.RELEASED_SOURCE_ORPHAN_CANDIDATE));

        // Simulate stale fileKey hint mismatch (target replaced after scan)
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part", "stale-inode-1",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        assertThat(Files.exists(part1)).isTrue();

        // 12. Two concurrent recovery attempts on same resource fail closed with ACTIVE_OWNER
        try (var concurrentRecovery = new HlsScratchOwnership().acquireForSourcePartRecovery(root, "hls-src-d1")) {
            assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                            HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                    .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.ACTIVE_OWNER);
        }

        // 14 & 18. Target fileKey swaps between pre-lock inspection and locked revalidation
        simBackend.swapFileKeyOnCall("hls-src-d1.mp4.part", 2, "swapped-inode");
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        assertThat(Files.exists(part1)).isTrue();
        simBackend.clearOverrides();

        // 13. Marker fileKey swaps under lock -> IDENTITY_CHANGED
        simBackend.swapFileKeyOnCall(".hls-src-d1.owner.lock", 2, "swapped-marker-inode");
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        assertThat(Files.exists(part1)).isTrue();
        assertThat(Files.exists(marker1)).isTrue();
        simBackend.clearOverrides();

        // 16. Root identity swap -> IDENTITY_CHANGED
        simBackend.setRootIntact(false);
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        simBackend.setRootIntact(true);

        // 18b. Hardlink (nlink = 2) -> UNSAFE_PATH
        simBackend.setLinkCountOverride("hls-src-d1.mp4.part", 2);
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        simBackend.clearOverrides();

        // 19. In-JVM raw FileLock overlap -> ACTIVE_OWNER
        try (FileChannel raw = FileChannel.open(marker1, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock rawLock = raw.tryLock()) {
            assertThat(rawLock).isNotNull();
            assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                            HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                    .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.ACTIVE_OWNER);
        }

        // 26. Inconsistent mtime (older than marker acquiredAt by > 5s) -> IDENTITY_CHANGED
        Files.setLastModifiedTime(part1, FileTime.from(OLD_ENOUGH.minusSeconds(60)));
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        Files.setLastModifiedTime(part1, FileTime.from(OLD_ENOUGH));

        // 22. Target delete IO failure preserves evidence
        simBackend.failDeleteOn("hls-src-d1.mp4.part", new IOException("Simulated EIO on unlink"));
        var targetFail = useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(targetFail.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IO_FAILURE);
        assertThat(targetFail.targetDeleted()).isFalse();
        assertThat(targetFail.markerDeleted()).isFalse();
        assertThat(Files.exists(part1)).isTrue();
        assertThat(Files.exists(marker1)).isTrue();
        simBackend.clearOverrides();

        // 21. Successful cleanup under pinned lock (verify recovery lock held during BOTH deletions)
        HlsSourcePartRecoveryUseCase.RecoveryCandidateResult deleted = useCase.recoverSingleCandidate(
                root, "hls-src-d1.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(deleted.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DELETED_TEST_FIXTURE);
        assertThat(deleted.targetDeleted()).isTrue();
        assertThat(deleted.markerDeleted()).isTrue();
        assertThat(Files.exists(part1)).isFalse();
        assertThat(Files.exists(marker1)).isFalse();
        assertThat(simBackend.deletedWithActiveLock).containsExactly("hls-src-d1.mp4.part", ".hls-src-d1.owner.lock");

        // 25. Idempotent repeated invocation
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-d1.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);

        // 23 & 24. Partial cleanup: target deletes cleanly, marker delete fails -> PARTIAL_MARKER_CLEANUP
        Path part2 = createAgedFixture(root, "hls-src-partial", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker2 = root.resolve(".hls-src-partial.owner.lock");
        simBackend.failDeleteOn(".hls-src-partial.owner.lock", new IOException("Transient marker unlink EBUSY"));
        var partial = useCase.recoverSingleCandidate(root, "hls-src-partial.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(partial.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP);
        assertThat(partial.targetDeleted()).isTrue();
        assertThat(partial.markerDeleted()).isFalse();
        assertThat(Files.exists(part2)).isFalse();
        assertThat(Files.exists(marker2)).isTrue();
        simBackend.clearOverrides();

        // Retry directory scan does NOT implicitly delete stranded marker-only orphan
        var retryReport = useCase.recoverDirectory(root,
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(retryReport.deletionsSucceeded()).isZero();
        assertThat(Files.exists(marker2)).isTrue();
        Files.deleteIfExists(marker2);

        // 27 & 28. Bounded batch: maxCandidatesPerRun, maxDeletionsPerRun, and execution timeout
        createAgedFixture(root, "hls-src-b1", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        createAgedFixture(root, "hls-src-b2", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        createAgedFixture(root, "hls-src-b3", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        HlsSourcePartCleanupPolicy oneDeletePolicy =
                new HlsSourcePartCleanupPolicy(Duration.ofHours(24), 10, 1, Duration.ofSeconds(10));
        var delCapped = useCase.recoverDirectory(root,
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, oneDeletePolicy);
        assertThat(delCapped.deletionsSucceeded()).isEqualTo(1);
        assertThat(delCapped.budgetExceeded()).isTrue();

        AtomicLong jumpNanos = new AtomicLong(0L);
        HlsSourcePartRecoveryUseCase timeoutUseCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(), simBackend, Clock.fixed(NOW, ZoneOffset.UTC),
                () -> jumpNanos.addAndGet(Duration.ofSeconds(20).toNanos())
        );
        var timedOut = timeoutUseCase.recoverDirectory(root,
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy);
        assertThat(timedOut.budgetExceeded()).isTrue();
        assertThat(timedOut.deletionsSucceeded()).isZero();
    }

    @Test
    @DisplayName("C3B1 Tests 15, 17, Default-Off: Symlink/junction rejection, unsupported lock fail-closed, and zero Spring startup activation")
    void symlinkJunctionUnsupportedLockAndDefaultOffSpringCheck(@TempDir Path tempDir) throws Exception {
        // 17. Unsupported lock backend returns UNSUPPORTED_FILESYSTEM without deleting anything
        HlsScratchOwnership.LockBackend unsupportedLocks = new HlsScratchOwnership.LockBackend() {
            @Override
            public HlsScratchOwnership.HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes) {
                throw new UnsupportedOperationException("No OS flock");
            }
            @Override
            public HlsScratchOwnership.HeldLockHandle openExistingAndLockExclusive(Path lockFile) {
                throw new UnsupportedOperationException("No OS flock");
            }
            @Override
            public HlsScratchOwnership.ProbeChannel openForProbe(Path lockFile) {
                throw new UnsupportedOperationException("No OS flock");
            }
        };
        Path root = createPrivateTestRoot(tempDir.resolve("unsup-root"));
        Path part = createAgedFixture(root, "hls-src-u", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        HlsSourcePartRecoveryUseCase unsupUseCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(unsupportedLocks, UUID.randomUUID(), Clock.fixed(NOW, ZoneOffset.UTC), "h"),
                new SimulatedPinnedBackend(root),
                Clock.fixed(NOW, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(root)
        );
        assertThat(unsupUseCase.recoverSingleCandidate(root, "hls-src-u.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE,
                        HlsSourcePartCleanupPolicy.defaults()).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();

        // Default-off Spring context never registers HlsSourcePartRecoveryUseCase
        new ApplicationContextRunner()
                .withUserConfiguration(HlsScratchOrphanDiagnosticsProperties.class, HlsScratchOrphanDiagnosticsConfiguration.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(HlsSourcePartRecoveryUseCase.class);
                });

        // 15. Symlink/junction child & root rejection
        Path victimDir = Files.createDirectories(tempDir.resolve("victim"));
        Path victimFile = Files.writeString(victimDir.resolve("victim.txt"), "safe");
        Path junction = tempDir.resolve("junction-root");
        Assumptions.assumeTrue(tryCreateSymlinkOrJunction(junction, victimDir),
                "OS privileges disallow symlinks or junctions");
        HlsSourcePartRecoveryUseCase realUseCase = createRealUseCase(NOW, victimDir);
        assertThat(realUseCase.recoverDirectory(junction,
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE,
                        HlsSourcePartCleanupPolicy.defaults()).results())
                .singleElement()
                .satisfies(r -> assertThat(r.status())
                        .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH));
        assertThat(Files.readString(victimFile)).isEqualTo("safe");
    }

    @Test
    @DisplayName("MS08-HLS2B3C3B1-CORRECTIVE01: Fail-closed linkCount==1, POSIX 0700 root trust, and test-fixture boundary")
    void hardlinkVerificationPosixRootTrustAndDeletionAuthorizationBoundary(@TempDir Path tempDir) throws Exception {
        Path root = createPrivateTestRoot(tempDir.resolve("posix-sim-root"));
        Path otherRoot = createPrivateTestRoot(tempDir.resolve("other-root"));
        HlsSourcePartCleanupPolicy policy = HlsSourcePartCleanupPolicy.defaults();
        SimulatedPinnedBackend simBackend = new SimulatedPinnedBackend(root);

        HlsSourcePartRecoveryUseCase authorizedUseCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(),
                simBackend,
                Clock.fixed(NOW, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(root)
        );
        HlsSourcePartRecoveryUseCase disabledUseCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(), simBackend, Clock.fixed(NOW, ZoneOffset.UTC), System::nanoTime
        );
        HlsSourcePartRecoveryUseCase wrongRootUseCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(),
                simBackend,
                Clock.fixed(NOW, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(otherRoot)
        );

        Path part = createAgedFixture(root, "hls-src-c01", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker = root.resolve(".hls-src-c01.owner.lock");

        // 1 & 2. Activation boundary: default-disabled vs DRY_RUN vs wrong root
        assertThat(disabledUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE);
        assertThatThrownBy(() -> disabledUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> disabledUseCase.recoverExplicitCandidates(root, List.of("hls-src-c01.mp4.part"),
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(wrongRootUseCase.recoverDirectory(root,
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).results())
                .singleElement()
                .satisfies(r -> assertThat(r.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH));
        assertThat(Files.exists(part)).isTrue();
        assertThat(Files.exists(marker)).isTrue();

        // 3. Target linkCount == null -> UNSUPPORTED_FILESYSTEM (no deletion)
        simBackend.setNullLinkCount("hls-src-c01.mp4.part");
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        simBackend.clearOverrides();

        // 4 & 5. Target linkCount == 0 or -1 -> UNSAFE_PATH (no deletion)
        simBackend.setLinkCountOverride("hls-src-c01.mp4.part", 0);
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        simBackend.setLinkCountOverride("hls-src-c01.mp4.part", -1);
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        assertThat(Files.exists(part)).isTrue();
        simBackend.clearOverrides();

        // 6 & 7. Marker linkCount > 1 -> UNSAFE_PATH; Marker linkCount == null -> UNSUPPORTED_FILESYSTEM
        simBackend.setLinkCountOverride(".hls-src-c01.owner.lock", 2);
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        simBackend.setNullLinkCount(".hls-src-c01.owner.lock");
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        assertThat(Files.exists(marker)).isTrue();
        simBackend.clearOverrides();

        // 8. Pre-delete TOCTOU: target linkCount turns null at call 3 -> UNSUPPORTED_FILESYSTEM (nothing deleted)
        simBackend.setLinkCountAtCall("hls-src-c01.mp4.part", 3, null);
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        assertThat(Files.exists(marker)).isTrue();
        simBackend.clearOverrides();

        // 9. Root trust fail-closed: unsafe permissions/owner -> UNSAFE_PATH; inconclusive -> UNSUPPORTED_FILESYSTEM; root identity -> IDENTITY_CHANGED
        simBackend.setRootTrustOverride(HlsSourcePartRecoveryUseCase.RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER,
                "mode 0755 allows group/other access");
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        simBackend.setRootTrustOverride(HlsSourcePartRecoveryUseCase.RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE,
                "posix/unix attribute view unavailable");
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        simBackend.setRootTrustOverride(HlsSourcePartRecoveryUseCase.RootTrustStatus.ROOT_IDENTITY_CHANGED,
                "root directory fd fileKey mismatch");
        assertThat(authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.IDENTITY_CHANGED);
        assertThat(Files.exists(part)).isTrue();
        assertThat(Files.exists(marker)).isTrue();
        simBackend.clearOverrides();

        // 10. Pre-delete marker linkCount == null after target deletion -> PARTIAL_MARKER_CLEANUP (marker preserved)
        simBackend.setLinkCountAtCall(".hls-src-c01.owner.lock", 3, null);
        var partialNullMarker = authorizedUseCase.recoverSingleCandidate(root, "hls-src-c01.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(partialNullMarker.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP);
        assertThat(partialNullMarker.targetDeleted()).isTrue();
        assertThat(partialNullMarker.markerDeleted()).isFalse();
        assertThat(Files.exists(part)).isFalse();
        assertThat(Files.exists(marker)).isTrue();
        Files.deleteIfExists(marker);
        simBackend.clearOverrides();

        // 11. Pre-delete marker linkCount == 2 after target deletion -> PARTIAL_MARKER_CLEANUP (marker preserved)
        Path part2 = createAgedFixture(root, "hls-src-c02", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker2 = root.resolve(".hls-src-c02.owner.lock");
        simBackend.setLinkCountAtCall(".hls-src-c02.owner.lock", 3, 2);
        var partialHardlinkMarker = authorizedUseCase.recoverSingleCandidate(root, "hls-src-c02.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(partialHardlinkMarker.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.PARTIAL_MARKER_CLEANUP);
        assertThat(partialHardlinkMarker.targetDeleted()).isTrue();
        assertThat(partialHardlinkMarker.markerDeleted()).isFalse();
        assertThat(Files.exists(part2)).isFalse();
        assertThat(Files.exists(marker2)).isTrue();
        Files.deleteIfExists(marker2);
        simBackend.clearOverrides();

        // 12. Valid linkCount == 1 + TRUSTED_PRIVATE_0700 deletes both target and marker cleanly
        Path part3 = createAgedFixture(root, "hls-src-c03", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker3 = root.resolve(".hls-src-c03.owner.lock");
        var clean = authorizedUseCase.recoverSingleCandidate(root, "hls-src-c03.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(clean.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DELETED_TEST_FIXTURE);
        assertThat(clean.targetDeleted()).isTrue();
        assertThat(clean.markerDeleted()).isTrue();
        assertThat(Files.exists(part3)).isFalse();
        assertThat(Files.exists(marker3)).isFalse();
    }

    @Test
    @DisplayName("MS08-HLS2B3C3B1-CORRECTIVE02: Exact POSIX device/inode verification and strict unix:mode 0700 checks")
    void exactUnixInodeDeviceIdentityAndStrictRootModeValidation(@TempDir Path tempDir) throws Exception {
        // 1. Exact matching device + inode identity accepted
        String exactKey = "(dev=801,ino=123)";
        Map<String, Object> exactAttrs = Map.of(
                "fileKey", exactKey,
                "dev", 0x801L,
                "ino", 123L,
                "nlink", 1
        );
        assertThat(HlsSourcePartRecoveryUseCase.verifyUnixIdentity(exactKey, exactKey, exactAttrs))
                .isEqualTo(HlsSourcePartRecoveryUseCase.UnixIdentityMatch.EXACT_MATCH);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, exactAttrs))
                .isEqualTo(1);

        // 2. Substring counterexamples: 123 MUST NOT match 12345 (nor dev digits match ino digits)
        String key12345 = "(dev=801,ino=12345)";
        Map<String, Object> attrs123 = Map.of("fileKey", exactKey, "dev", 0x801L, "ino", 123L, "nlink", 1);
        assertThat(HlsSourcePartRecoveryUseCase.verifyUnixIdentity(key12345, key12345, attrs123))
                .isEqualTo(HlsSourcePartRecoveryUseCase.UnixIdentityMatch.IDENTITY_MISMATCH);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(key12345, key12345, attrs123)).isNull();

        Map<String, Object> attrs12345 = Map.of("fileKey", key12345, "dev", 0x801L, "ino", 12345L, "nlink", 1);
        assertThat(HlsSourcePartRecoveryUseCase.verifyUnixIdentity(exactKey, exactKey, attrs12345))
                .isEqualTo(HlsSourcePartRecoveryUseCase.UnixIdentityMatch.IDENTITY_MISMATCH);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, attrs12345)).isNull();

        // Device hex 123 must not cross-match inode 123 on a different inode
        String dev123Key = "(dev=123,ino=999)";
        Map<String, Object> crossAttrs = Map.of("fileKey", dev123Key, "dev", 0x123L, "ino", 123L, "nlink", 1);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(dev123Key, dev123Key, crossAttrs)).isNull();

        // 3. Matching inode number but different device ID rejected
        String otherDevKey = "(dev=802,ino=123)";
        Map<String, Object> otherDevAttrs = Map.of("fileKey", otherDevKey, "dev", 0x802L, "ino", 123L, "nlink", 1);
        assertThat(HlsSourcePartRecoveryUseCase.verifyUnixIdentity(exactKey, exactKey, otherDevAttrs))
                .isEqualTo(HlsSourcePartRecoveryUseCase.UnixIdentityMatch.IDENTITY_MISMATCH);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, otherDevAttrs)).isNull();

        // 4. Malformed / unknown provider fileKey formats rejected fail closed
        for (String badKey : List.of(
                "(inode=123)",
                "123",
                "sim-inode:hls-src-x.mp4.part",
                "(dev=0801,ino=123)",
                "(dev=801,ino=0123)",
                "(dev=xyz,ino=123)",
                "sun.nio.fs.UnixFileKey@1a2b",
                "(dev=801,ino=123,extra=1)")) {
            assertThat(HlsSourcePartRecoveryUseCase.parseStrictUnixFileKey(badKey)).isEmpty();
            Map<String, Object> badKeyAttrs = Map.of("fileKey", badKey, "dev", 0x801L, "ino", 123L, "nlink", 1);
            assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(badKey, badKey, badKeyAttrs)).isNull();
        }

        // 5. Missing, null, or non-integral identity attributes fail closed
        Map<String, Object> missingFileKeyAttrs = Map.of("dev", 0x801L, "ino", 123L, "nlink", 1);
        Map<String, Object> missingDevAttrs = Map.of("fileKey", exactKey, "ino", 123L, "nlink", 1);
        Map<String, Object> floatInoAttrs = Map.of("fileKey", exactKey, "dev", 0x801L, "ino", 123.0d, "nlink", 1);
        Map<String, Object> stringNlinkAttrs = Map.of("fileKey", exactKey, "dev", 0x801L, "ino", 123L, "nlink", "1");
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, missingFileKeyAttrs)).isNull();
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, missingDevAttrs)).isNull();
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, floatInoAttrs)).isNull();
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, exactKey, stringNlinkAttrs)).isNull();
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(null, exactKey, exactAttrs)).isNull();
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, null, exactAttrs)).isNull();

        // 6. Mid-inspection fileKey change (before != after) fails closed
        assertThat(HlsSourcePartRecoveryUseCase.verifyUnixIdentity(exactKey, key12345, exactAttrs))
                .isEqualTo(HlsSourcePartRecoveryUseCase.UnixIdentityMatch.IDENTITY_MISMATCH);
        assertThat(HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(exactKey, key12345, exactAttrs)).isNull();

        // 7-10. Strict POSIX root mode verification (direct helper assertions)
        assertThat(HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(0040700).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RootTrustStatus.TRUSTED_PRIVATE_0700);
        assertThat(HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(0000700).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RootTrustStatus.TRUSTED_PRIVATE_0700);
        for (int unsafeMode : new int[]{0044700, 0042700, 0041700, 0040710, 0040701, 0040755, 0040777, 0040600, 0120700}) {
            assertThat(HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(unsafeMode).status())
                    .as("mode octal 0%s must be rejected as unsafe", Integer.toOctalString(unsafeMode))
                    .isEqualTo(HlsSourcePartRecoveryUseCase.RootTrustStatus.UNSAFE_PERMISSIONS_OR_OWNER);
        }
        for (Object badMode : new Object[]{"0700", Boolean.TRUE, 448.5d, -1L, (int) -1}) {
            assertThat(HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(badMode).status())
                    .isEqualTo(HlsSourcePartRecoveryUseCase.RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE);
        }
        assertThat(HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(null).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RootTrustStatus.UNSUPPORTED_OR_INCONCLUSIVE);

        // End-to-end recovery checks using SimulatedPinnedBackend wired to the real static verifiers
        Path root = createPrivateTestRoot(tempDir.resolve("strict-unix-root"));
        HlsSourcePartCleanupPolicy policy = HlsSourcePartCleanupPolicy.defaults();
        SimulatedPinnedBackend simBackend = new SimulatedPinnedBackend(root);
        HlsSourcePartRecoveryUseCase useCase = new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(),
                simBackend,
                Clock.fixed(NOW, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(root)
        );

        Path part = createAgedFixture(root, "hls-src-c02a", ".mp4.part", OLD_ENOUGH, OLD_ENOUGH);
        Path marker = root.resolve(".hls-src-c02a.owner.lock");
        Path promotedMp4 = createAgedFixture(root, "hls-src-keepmp4", ".mp4", OLD_ENOUGH, OLD_ENOUGH);
        Path pkgDir = Files.createDirectories(root.resolve("hls-pkg-keep"));

        // Substring counterexample in live pipeline -> UNSUPPORTED_FILESYSTEM, zero deletion
        simBackend.setUnixLinkInspection("hls-src-c02a.mp4.part", key12345, key12345, attrs123);
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        assertThat(Files.exists(marker)).isTrue();
        simBackend.clearOverrides();

        // Different device ID in live pipeline -> UNSUPPORTED_FILESYSTEM, zero deletion
        simBackend.setUnixLinkInspection("hls-src-c02a.mp4.part", exactKey, exactKey, otherDevAttrs);
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        simBackend.clearOverrides();

        // Setuid / setgid / sticky / group bits on root unix:mode -> UNSAFE_PATH, zero deletion
        for (int badRootMode : new int[]{0044700, 0042700, 0041700, 0040750, 0040705}) {
            simBackend.setRootUnixModeOverride(badRootMode);
            assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                            HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                    .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_PATH);
        }
        assertThat(Files.exists(part)).isTrue();
        simBackend.clearOverrides();

        // Missing or non-numeric unix:mode -> UNSUPPORTED_FILESYSTEM, zero deletion
        simBackend.setRootUnixModeOverride("0700");
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        simBackend.setNullRootUnixMode();
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSUPPORTED_FILESYSTEM);
        assertThat(Files.exists(part)).isTrue();
        simBackend.clearOverrides();

        // DRY_RUN works cleanly without deleting even when strict mode check passed
        simBackend.setRootUnixModeOverride(0040700);
        simBackend.setUnixLinkInspection("hls-src-c02a.mp4.part", exactKey, exactKey, exactAttrs);
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DRY_RUN, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DRY_RUN_ELIGIBLE);
        assertThat(Files.exists(part)).isTrue();

        // Promoted .mp4 and hls-pkg-* remain unconditionally excluded
        assertThat(useCase.recoverSingleCandidate(root, "hls-src-keepmp4.mp4",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS);
        assertThat(useCase.recoverSingleCandidate(root, "hls-pkg-keep",
                        HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy).status())
                .isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.UNSAFE_EXTERNAL_PROCESS);
        assertThat(Files.exists(promotedMp4)).isTrue();
        assertThat(Files.isDirectory(pkgDir)).isTrue();

        // Valid 040700 mode + exact (dev,ino,nlink=1) succeeds cleanly
        var deleted = useCase.recoverSingleCandidate(root, "hls-src-c02a.mp4.part",
                HlsSourcePartRecoveryUseCase.RecoveryExecutionMode.DELETE_TEST_FIXTURE, policy);
        assertThat(deleted.status()).isEqualTo(HlsSourcePartRecoveryUseCase.RecoveryOutcomeStatus.DELETED_TEST_FIXTURE);
        assertThat(Files.exists(part)).isFalse();
        assertThat(Files.exists(marker)).isFalse();
    }

    /**
     * Cross-process helper holding an active lock on an existing or newly created {@code .mp4.part} stem.
     */
    public static final class PartLockHolderMain {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String stem = args[1];
            Path partFile = Files.createFile(root.resolve(stem + ".mp4.part"));
            Files.write(partFile, new byte[]{1, 2, 3});
            HlsScratchOwnership ownership = new HlsScratchOwnership();
            HlsScratchOwnership.OwnershipLease lease =
                    ownership.acquireForSourcePart(root, partFile, UUID.randomUUID());
            System.out.println("LOCKED:" + ProcessHandle.current().pid());
            System.out.flush();
            while (System.in.read() != -1) {
                // wait
            }
            lease.releaseKeepMarker();
        }
    }

    private static Process startPartLockHolderSubprocess(Path root, String stem) throws IOException {
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaExe.toString(), "-Xms32m", "-Xmx128m", "-cp", classpath,
                PartLockHolderMain.class.getName(), root.toAbsolutePath().toString(), stem
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("LOCKED:")) {
                return p;
            }
        }
        p.destroyForcibly();
        throw new AssertionError("Child lock holder failed to start cleanly");
    }

    private static HlsScratchOwnership createOwnershipWithClock(Instant clockInstant) {
        return new HlsScratchOwnership(
                new HlsScratchOwnership.LockBackend() {
                    private final HlsScratchOwnership.LockBackend real = defaultNioLockBackend();
                    @Override public HlsScratchOwnership.HeldLockHandle openNewAndLockExclusive(Path f, byte[] b) throws IOException {
                        return real.openNewAndLockExclusive(f, b);
                    }
                    @Override public HlsScratchOwnership.HeldLockHandle openExistingAndLockExclusive(Path f) throws IOException {
                        return real.openExistingAndLockExclusive(f);
                    }
                    @Override public HlsScratchOwnership.ProbeChannel openForProbe(Path f) throws IOException {
                        return real.openForProbe(f);
                    }
                },
                UUID.randomUUID(),
                Clock.fixed(clockInstant, ZoneOffset.UTC),
                "test-host"
        );
    }

    private static HlsScratchOwnership.LockBackend defaultNioLockBackend() {
        return new HlsScratchOwnership.LockBackend() {
            @Override
            public HlsScratchOwnership.HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes)
                    throws IOException {
                FileChannel ch = FileChannel.open(
                        lockFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
                FileLock lock = ch.tryLock(
                        HlsScratchOwnership.LOCK_REGION_OFFSET, HlsScratchOwnership.LOCK_REGION_LENGTH, false);
                ch.position(0L);
                ByteBuffer buf = ByteBuffer.wrap(markerBytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(false);
                return new HlsScratchOwnership.HeldLockHandle() {
                    @Override public FileLock lock() { return lock; }
                    @Override public Object fileKey() { return null; }
                    @Override public void closeChannel() throws IOException { ch.close(); }
                };
            }
            @Override public HlsScratchOwnership.HeldLockHandle openExistingAndLockExclusive(Path f) {
                throw new UnsupportedOperationException();
            }
            @Override public HlsScratchOwnership.ProbeChannel openForProbe(Path f) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static HlsSourcePartRecoveryUseCase createRealUseCase(Instant now, Path isolatedTestRoot) {
        return new HlsSourcePartRecoveryUseCase(
                new HlsScratchOwnership(),
                HlsSourcePartRecoveryUseCase.getDefaultBackendForTest(),
                Clock.fixed(now, ZoneOffset.UTC),
                System::nanoTime,
                HlsSourcePartRecoveryUseCase.TestFixtureDeletionAuthorization.forIsolatedTestRoot(isolatedTestRoot)
        );
    }

    private static Path createAgedFixture(Path root, String stem, String suffix, Instant acquiredAt, Instant mtime)
            throws IOException {
        Path file = Files.writeString(root.resolve(stem + suffix), "fixture-bytes");
        Path marker = Files.writeString(root.resolve("." + stem + ".owner.lock"), validMarkerText(stem, acquiredAt));
        Files.setLastModifiedTime(file, FileTime.from(mtime));
        Files.setLastModifiedTime(marker, FileTime.from(acquiredAt));
        return file;
    }

    private static String validMarkerText(String stem, Instant acquiredAt) {
        return "schema=1\nkind=SOURCE_DOWNLOAD\nstem=" + stem + "\ninstanceId=" + UUID.randomUUID()
                + "\npid=12345\nacquiredAt=" + acquiredAt + "\nhost=test-host\nassetId=" + UUID.randomUUID()
                + "\nsubprocessPossible=false\n";
    }

    private static boolean isRealPosixSecureDirectorySupported(Path dir) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            return (ds instanceof SecureDirectoryStream<?>) && attrs.fileKey() != null;
        }
    }

    private static Path createPrivateTestRoot(Path dir) throws IOException {
        return createPosixDirWithMode(dir, "rwx------");
    }

    private static Path createPosixDirWithMode(Path dir, String posixPerms) throws IOException {
        Files.createDirectories(dir);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(posixPerms));
        }
        return dir;
    }

    private static boolean tryCreateSymlinkOrJunction(Path linkPath, Path targetDir) {
        try {
            Files.createSymbolicLink(linkPath, targetDir);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Fall through to Windows directory junction
        }
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return false;
        }
        try {
            Process p = new ProcessBuilder(
                    "cmd", "/c", "mklink", "/J",
                    linkPath.toAbsolutePath().toString(),
                    targetDir.toAbsolutePath().toString()
            ).redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
                    && Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Deterministic simulated pinned-directory harness used ONLY to test TOCTOU branches, inode keys,
     * hardlinks, and POSIX-style atomic unlink behavior in unit tests. Does not substitute for OS kernel guarantees.
     */
    private static final class SimulatedPinnedBackend implements HlsSourcePartRecoveryUseCase.PinnedDirectoryBackend {
        private final Path expectedRoot;
        private final Map<String, AtomicInteger> statCounts = new ConcurrentHashMap<>();
        private final Map<String, String> swapAtCall = new ConcurrentHashMap<>();
        private final Map<String, Integer> swapCallThreshold = new ConcurrentHashMap<>();
        private final Map<String, Optional<Integer>> linkOverrides = new ConcurrentHashMap<>();
        private final Map<String, Integer> linkOverrideCallThreshold = new ConcurrentHashMap<>();
        private final Map<String, UnixInspectionSpec> unixInspectionSpecs = new ConcurrentHashMap<>();
        private final Map<String, IOException> deleteFailures = new ConcurrentHashMap<>();
        private final AtomicBoolean rootIntact = new AtomicBoolean(true);
        private volatile boolean rootModeOverrideActive = false;
        private volatile Object rootModeOverrideValue = null;
        private volatile HlsSourcePartRecoveryUseCase.RootTrustResult rootTrustOverride =
                new HlsSourcePartRecoveryUseCase.RootTrustResult(
                        HlsSourcePartRecoveryUseCase.RootTrustStatus.TRUSTED_PRIVATE_0700,
                        "simulated private 0700 matching owner");
        final List<String> deletedWithActiveLock = new ArrayList<>();

        private record UnixInspectionSpec(Object pinnedBefore, Object pinnedAfter, Map<String, Object> unixAttrs) {
        }

        private SimulatedPinnedBackend(Path expectedRoot) {
            this.expectedRoot = expectedRoot.toAbsolutePath().normalize();
        }

        void swapFileKeyOnCall(String name, int callNumber, String swappedKey) {
            statCounts.put(name, new AtomicInteger(0));
            swapCallThreshold.put(name, callNumber);
            swapAtCall.put(name, swappedKey);
        }

        void setLinkCountOverride(String name, int linkCount) {
            linkOverrideCallThreshold.remove(name);
            linkOverrides.put(name, Optional.of(linkCount));
        }

        void setNullLinkCount(String name) {
            linkOverrideCallThreshold.remove(name);
            linkOverrides.put(name, Optional.empty());
        }

        void setLinkCountAtCall(String name, int callNumber, Integer linkCount) {
            statCounts.put(name, new AtomicInteger(0));
            linkOverrideCallThreshold.put(name, callNumber);
            linkOverrides.put(name, Optional.ofNullable(linkCount));
        }

        void setRootTrustOverride(HlsSourcePartRecoveryUseCase.RootTrustStatus status, String detail) {
            this.rootModeOverrideActive = false;
            this.rootTrustOverride = new HlsSourcePartRecoveryUseCase.RootTrustResult(status, detail);
        }

        void setRootUnixModeOverride(Object modeVal) {
            this.rootModeOverrideValue = modeVal;
            this.rootModeOverrideActive = true;
        }

        void setNullRootUnixMode() {
            this.rootModeOverrideValue = null;
            this.rootModeOverrideActive = true;
        }

        void setUnixLinkInspection(
                String entryName,
                Object pinnedBefore,
                Object pinnedAfter,
                Map<String, Object> unixAttrs
        ) {
            unixInspectionSpecs.put(entryName, new UnixInspectionSpec(pinnedBefore, pinnedAfter, new HashMap<>(unixAttrs)));
        }

        void failDeleteOn(String name, IOException ex) {
            deleteFailures.put(name, ex);
        }

        void setRootIntact(boolean intact) {
            rootIntact.set(intact);
        }

        void clearOverrides() {
            statCounts.clear();
            swapAtCall.clear();
            swapCallThreshold.clear();
            linkOverrides.clear();
            linkOverrideCallThreshold.clear();
            unixInspectionSpecs.clear();
            deleteFailures.clear();
            rootIntact.set(true);
            rootModeOverrideActive = false;
            rootModeOverrideValue = null;
            rootTrustOverride = new HlsSourcePartRecoveryUseCase.RootTrustResult(
                    HlsSourcePartRecoveryUseCase.RootTrustStatus.TRUSTED_PRIVATE_0700,
                    "simulated private 0700 matching owner");
        }

        @Override
        public HlsSourcePartRecoveryUseCase.PinnedDirectorySession openPinnedDirectory(Path configuredRoot)
                throws IOException {
            Path realRoot = HlsScratchOwnership.validateDirectoryOutsideWorktree(configuredRoot, "sim root");
            List<Path> deferredUnlinksAfterLeaseClose = new ArrayList<>();
            return new HlsSourcePartRecoveryUseCase.PinnedDirectorySession() {
                @Override public Path realRoot() { return realRoot; }
                @Override public boolean supportsAtomicDirectoryDeletion() { return true; }
                @Override public Object rootFileKey() { return "root-key:" + expectedRoot; }
                @Override public boolean rootIdentityIntact() { return rootIntact.get(); }
                @Override public HlsSourcePartRecoveryUseCase.RootTrustResult verifyRootTrust() {
                    if (!rootIntact.get()) {
                        return new HlsSourcePartRecoveryUseCase.RootTrustResult(
                                HlsSourcePartRecoveryUseCase.RootTrustStatus.ROOT_IDENTITY_CHANGED,
                                "simulated root identity mismatch");
                    }
                    if (rootModeOverrideActive) {
                        return HlsSourcePartRecoveryUseCase.evaluateStrictUnixRootMode(rootModeOverrideValue);
                    }
                    return rootTrustOverride;
                }

                @Override
                public Optional<HlsSourcePartRecoveryUseCase.EntrySnapshot> statNoFollow(String entryName)
                        throws IOException {
                    Path child = realRoot.resolve(entryName).normalize();
                    if (!Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                        return Optional.empty();
                    }
                    BasicFileAttributes attrs =
                            Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    int count = statCounts.computeIfAbsent(entryName, k -> new AtomicInteger()).incrementAndGet();
                    Object realFileKey = attrs.fileKey();
                    Object key = realFileKey != null ? realFileKey : ("sim-inode:" + entryName);
                    Integer threshold = swapCallThreshold.get(entryName);
                    if (threshold != null && count >= threshold) {
                        key = swapAtCall.get(entryName);
                    }
                    UnixInspectionSpec unixSpec = unixInspectionSpecs.get(entryName);
                    Integer linkCount;
                    if (unixSpec != null) {
                        key = unixSpec.pinnedBefore();
                        linkCount = HlsSourcePartRecoveryUseCase.extractVerifiedUnixLinkCount(
                                unixSpec.pinnedBefore(), unixSpec.pinnedAfter(), unixSpec.unixAttrs());
                    } else {
                        Integer linkThreshold = linkOverrideCallThreshold.get(entryName);
                        linkCount = 1;
                        if (linkOverrides.containsKey(entryName)
                                && (linkThreshold == null || count >= linkThreshold)) {
                            linkCount = linkOverrides.get(entryName).orElse(null);
                        }
                    }
                    return Optional.of(new HlsSourcePartRecoveryUseCase.EntrySnapshot(
                            attrs.isRegularFile(),
                            attrs.isDirectory(),
                            attrs.isSymbolicLink(),
                            attrs.isOther(),
                            key,
                            linkCount,
                            attrs.lastModifiedTime().toInstant(),
                            attrs.size()
                    ));
                }

                @Override
                public List<String> listImmediateEntries(int limitPlusOne) throws IOException {
                    try (var s = Files.list(realRoot)) {
                        return s.limit(limitPlusOne).map(p -> p.getFileName().toString()).toList();
                    }
                }

                @Override
                public void deleteFile(String entryName) throws IOException {
                    IOException fail = deleteFailures.get(entryName);
                    if (fail != null) {
                        throw fail;
                    }
                    // On Windows NTFS, an active FileLock held in-JVM on .owner.lock would prevent unlinking the open
                    // marker file directly; verify the recovery lease lock IS held in-JVM before removing the test file!
                    String stem = entryName.startsWith(".")
                            ? HlsScratchOwnership.extractStemFromMarkerFileName(entryName).orElse(entryName)
                            : HlsScratchOwnership.extractStemFromSourceFileName(entryName).orElse(entryName);
                    Path markerPath = realRoot.resolve("." + stem + ".owner.lock");
                    var probe = new HlsScratchOwnership().probeLockFile(
                            realRoot, markerPath, HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD, stem);
                    assertThat(probe.status()).isEqualTo(HlsScratchOwnership.LockProbeStatus.ACTIVE_IN_CURRENT_JVM);
                    deletedWithActiveLock.add(entryName);
                    if (entryName.startsWith(".")) {
                        deferredUnlinksAfterLeaseClose.add(realRoot.resolve(entryName));
                        return;
                    }
                    Files.deleteIfExists(realRoot.resolve(entryName));
                }

                @Override
                public void close() throws IOException {
                    for (Path deferred : deferredUnlinksAfterLeaseClose) {
                        Files.deleteIfExists(deferred);
                    }
                }
            };
        }
    }
}
