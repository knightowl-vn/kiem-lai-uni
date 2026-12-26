package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.MediaAudioSourceSnapshot;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.StoredBinaryObject;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("MS-08 HLS-2B3C3A1: Cross-Process Scratch Ownership & Read-Only Orphan Diagnostics Tests")
class HlsScratchOwnershipAndOrphanDiagnosticsTest {

    private static final Instant T0 = Instant.parse("2026-12-04T10:00:00Z");

    @Test
    @DisplayName("C3A1 Tests 1, 2, 3: Ownership persists across .part -> .mp4 promotion and releases only after final scope close/retry")
    void sourceOwnershipPersistsThroughPromotionAndTransientCloseRetry(@TempDir Path tempDir) throws Exception {
        Path sourceRoot = Files.createDirectories(tempDir.resolve("src-root"));
        Path packagingRoot = Files.createDirectories(tempDir.resolve("pkg-root"));
        byte[] data = deterministicBytes(8192);
        UUID assetId = UUID.randomUUID();
        MediaAudioSourceSnapshot snapshot = sourceSnapshot(assetId, data);

        CountDownLatch midDownload = new CountDownLatch(1);
        CountDownLatch allowResume = new CountDownLatch(1);
        AtomicInteger deleteFailures = new AtomicInteger(1);

        MediaAudioSourceResolver downloader = new MediaAudioSourceResolver(
                providerId -> rangeStoragePort(data),
                sourceProps(sourceRoot),
                null,
                dir -> 100_000_000L,
                System::nanoTime,
                ms -> {},
                partFile -> new PausingFirstWriteChannel(partFile, midDownload, allowResume),
                (verifiedFile, expectedSize) -> assertThat(Files.size(verifiedFile)).isEqualTo(expectedSize),
                path -> {
                    if (deleteFailures.getAndDecrement() > 0) {
                        throw new IOException("Transient unlink fault");
                    }
                    return Files.deleteIfExists(path);
                },
                new HlsScratchOwnership()
        );

        HlsScratchOrphanDiagnosticsService diagnostics = diagnosticsService(sourceRoot, packagingRoot);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DownloadedSourceScope> downloadFuture = executor.submit(() -> downloader.downloadVerifiedAudioSource(snapshot));
            assertThat(midDownload.await(5, TimeUnit.SECONDS)).isTrue();

            // Mid-download: .mp4.part is locked via sibling .owner.lock and classified ACTIVE_OWNED_IN_CURRENT_JVM
            List<Path> markersBeforePromote = listEntriesWithSuffix(sourceRoot, ".owner.lock");
            assertThat(markersBeforePromote).hasSize(1);
            Path expectedMarker = markersBeforePromote.get(0);
            String markerName = expectedMarker.getFileName().toString();
            String expectedStem = markerName.substring(1, markerName.length() - ".owner.lock".length());
            assertThat(expectedStem).startsWith("hls-src-");

            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport duringDownload = diagnostics.scan();
            assertThat(duringDownload.deletionPermitted()).isFalse();
            assertThat(duringDownload.findings()).singleElement().satisfies(f -> {
                assertThat(f.stem()).isEqualTo(expectedStem);
                assertThat(f.entryName()).isEqualTo(expectedStem + ".audio.part");
                assertThat(f.classification())
                        .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM);
                assertThat(f.disposition())
                        .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanDisposition.ACTIVE_PROTECTED);
            });

            // Complete download -> atomic promotion to .mp4 preserves exact same marker & ownership
            allowResume.countDown();
            DownloadedSourceScope scope = downloadFuture.get(5, TimeUnit.SECONDS);
            Path promotedFile = scope.sourceFile();
            assertThat(promotedFile.getFileName().toString()).isEqualTo(expectedStem + ".audio");
            assertThat(listEntriesWithSuffix(sourceRoot, ".owner.lock")).containsExactly(expectedMarker);

            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport afterPromote = diagnostics.scan();
            assertThat(afterPromote.findings()).singleElement().satisfies(f -> {
                assertThat(f.stem()).isEqualTo(expectedStem);
                assertThat(f.entryName()).isEqualTo(expectedStem + ".audio");
                assertThat(f.markerPath()).isEqualTo(expectedMarker);
                assertThat(f.classification())
                        .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM);
            });

            // Transient failure on first close() keeps .mp4 AND .owner.lock locked
            assertThatThrownBy(scope::close).isInstanceOf(IOException.class).hasMessageContaining("Transient unlink fault");
            assertThat(Files.exists(promotedFile)).isTrue();
            assertThat(Files.exists(expectedMarker)).isTrue();
            assertThat(diagnostics.scan().findings()).singleElement().satisfies(f ->
                    assertThat(f.classification()).isEqualTo(
                            HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM));

            // Retry close() succeeds -> deletes .mp4 AND deletes .owner.lock cleanly
            scope.close();
            assertThat(countEntries(sourceRoot)).isZero();
            assertThat(diagnostics.scan().findings()).isEmpty();
        } finally {
            allowResume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("C3A1 Tests 4, 5: Packaging keeps marker outside hls-pkg-*, honors ActiveUsagePin & interrupted close, releases cleanly")
    void packagingOwnershipRemainsOutsidePackageDirThroughDetachedPinAndInterruptedClose(@TempDir Path tempDir)
            throws Exception {
        Path sourceRoot = Files.createDirectories(tempDir.resolve("src-root"));
        Path scratchRoot = Files.createDirectories(tempDir.resolve("pkg-root"));
        Path inputDir = Files.createDirectories(tempDir.resolve("input"));
        Path sourceFile = Files.write(inputDir.resolve("episode.mp4"), new byte[]{1, 2, 3, 4});

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2, Duration.ofSeconds(30), Duration.ofSeconds(10),
                scratchRoot, 0L, "veryfast", 6
        );
        HlsFfmpegExecutionGate gate = new HlsFfmpegExecutionGate(props);
        BoundedSubprocessRunner dummyRunner = new BoundedSubprocessRunner((cmd, dir) -> {
            throw new AssertionError("Should not run real OS subprocess");
        });
        FfprobeMediaSourceProbe stubProbe = new FfprobeMediaSourceProbe(props, dummyRunner) {
            @Override
            public HlsLadderPlanner.ProbedVideoSource probeSource(Path src) {
                return sample720pSource();
            }
        };
        FfmpegHlsPackager stubPackager = new FfmpegHlsPackager(props, dummyRunner) {
            @Override
            public PackagingExecution packageToDirectory(Path src, Path outputRoot, HlsLadderPlanner.HlsPackagingPlan plan)
                    throws IOException {
                // Inside attemptDir there must be NO .owner.lock pollution
                assertThat(listEntriesWithSuffix(outputRoot, ".owner.lock")).isEmpty();
                Files.createDirectories(outputRoot.resolve("video/720p"));
                Files.createDirectories(outputRoot.resolve("audio"));
                Files.writeString(outputRoot.resolve("master.m3u8"), "#EXTM3U");
                return new PackagingExecution(outputRoot, plan, List.of("ffmpeg"), 5L, "ok");
            }
        };
        LocalHlsPackageVerifier passVerifier = new LocalHlsPackageVerifier(stubProbe) {
            @Override
            public LocalHlsVerificationReport verify(Path packageRoot, HlsLadderPlanner.HlsPackagingPlan plan) {
                return new LocalHlsVerificationReport(
                        1024L, 4, 2, 1, Map.of("720p", 1), 1, "abc",
                        Map.of("720p", List.of(6.0)), List.of(6.0), "aac", "{}"
                );
            }
        };

        LocalFfmpegHlsPackagingEngine engine =
                new LocalFfmpegHlsPackagingEngine(props, gate, stubProbe, stubPackager, passVerifier);
        HlsScratchOrphanDiagnosticsService diagnostics = diagnosticsService(sourceRoot, scratchRoot);

        LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult result = engine.packageLocalSource(sourceFile);
        Path attemptDir = result.packageRoot();
        String stem = attemptDir.getFileName().toString();
        Path expectedMarker = scratchRoot.resolve("." + stem + ".owner.lock").toRealPath();

        // Marker lives in scratchRoot (sibling), zero marker inside attemptDir
        assertThat(Files.exists(expectedMarker)).isTrue();
        assertThat(listEntriesWithSuffix(attemptDir, ".owner.lock")).isEmpty();
        assertThat(result.ownershipLease()).isPresent();
        assertThat(result.ownershipLease().get().isReleased()).isFalse();

        var pin = result.acquireUsagePin();
        CountDownLatch closerBlocked = new CountDownLatch(1);
        AtomicReference<IOException> interruptedCloseEx = new AtomicReference<>();
        Thread closerThread = new Thread(() -> {
            closerBlocked.countDown();
            try {
                result.close();
            } catch (IOException ex) {
                interruptedCloseEx.set(ex);
            }
        });
        closerThread.start();
        assertThat(closerBlocked.await(5, TimeUnit.SECONDS)).isTrue();
        while (!result.isClosed() || closerThread.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        closerThread.interrupt();
        closerThread.join(5_000);

        // Interrupted close must NOT release ownership lock while ActiveUsagePin remains held
        assertThat(interruptedCloseEx.get()).hasMessageContaining("Interrupted");
        assertThat(Files.isDirectory(attemptDir)).isTrue();
        assertThat(Files.exists(expectedMarker)).isTrue();
        assertThat(result.ownershipLease().get().isReleased()).isFalse();
        assertThat(diagnostics.scan().findings()).singleElement().satisfies(f -> {
            assertThat(f.stem()).isEqualTo(stem);
            assertThat(f.classification())
                    .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM);
        });

        // Releasing final pin triggers deferred cleanup and deletes both dir and marker
        pin.close();
        assertThat(result.isCleanupCompleted()).isTrue();
        assertThat(result.ownershipLease().get().isReleased()).isTrue();
        assertThat(countEntries(scratchRoot)).isZero();

        // Cleanup failure releases FileChannel without FD leak while keeping released forensic marker
        Path failAttempt = Files.createDirectories(scratchRoot.resolve("hls-pkg-failclean"));
        HlsScratchOwnership.OwnershipLease failLease =
                new HlsScratchOwnership().acquireForPackagingAttempt(scratchRoot, failAttempt, UUID.randomUUID());
        LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult failResult =
                LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult.createForCleanupTest(
                        failAttempt,
                        scratchRoot,
                        result.probedSource(),
                        result.plan(),
                        result.verificationReport(),
                        (dir, root) -> {
                            throw new IOException("Simulated EIO");
                        },
                        failLease
                );
        assertThatThrownBy(failResult::close).isInstanceOf(IOException.class).hasMessageContaining("Simulated EIO");
        assertThat(failLease.isReleased()).isTrue();
        assertThat(Files.isDirectory(failAttempt)).isTrue();
        assertThat(Files.exists(failLease.lockFile())).isTrue();
        assertThat(diagnostics.scan().findings()).singleElement().satisfies(f -> {
            assertThat(f.stem()).isEqualTo("hls-pkg-failclean");
            assertThat(f.classification()).isEqualTo(
                    HlsScratchOrphanDiagnosticsService.OrphanClassification.RELEASED_PACKAGING_EXTERNAL_PROCESS_UNVERIFIED);
            assertThat(f.externalProcessNotVerified()).isTrue();
        });
    }

    @Test
    @DisplayName("C3A1 Test 6: Same-JVM overlapping locks fail closed via registry and raw OverlappingFileLockException")
    void sameJvmOverlappingLocksFailClosed(@TempDir Path tempDir) throws Exception {
        Path sourceRoot = Files.createDirectories(tempDir.resolve("src-root"));
        Path pkgRoot = Files.createDirectories(tempDir.resolve("pkg-root"));
        HlsScratchOwnership ownership = new HlsScratchOwnership();
        Path partFile = Files.createFile(sourceRoot.resolve("hls-src-overlap.mp4.part"));

        HlsScratchOwnership.OwnershipLease lease =
                ownership.acquireForSourcePart(sourceRoot, partFile, UUID.randomUUID());
        try {
            assertThatThrownBy(() -> ownership.acquireForSourcePart(sourceRoot, partFile, UUID.randomUUID()))
                    .isInstanceOf(HlsScratchOwnership.ScratchOwnershipException.class)
                    .extracting(ex -> ((HlsScratchOwnership.ScratchOwnershipException) ex).reason())
                    .isEqualTo(HlsScratchOwnership.FailureReason.SAME_JVM_LOCK_OVERLAP);

            assertThatThrownBy(() -> ownership.tryAcquireExistingForTest(sourceRoot, "hls-src-overlap"))
                    .isInstanceOf(HlsScratchOwnership.ScratchOwnershipException.class)
                    .extracting(ex -> ((HlsScratchOwnership.ScratchOwnershipException) ex).reason())
                    .isEqualTo(HlsScratchOwnership.FailureReason.SAME_JVM_LOCK_OVERLAP);
        } finally {
            Files.deleteIfExists(partFile);
            lease.releaseAndDeleteMarker();
        }

        // Raw FileChannel bypassing HlsScratchOwnership triggers native OverlappingFileLockException -> fail closed
        Path rawPkgDir = Files.createDirectories(pkgRoot.resolve("hls-pkg-rawoverlap"));
        Path rawMarker = pkgRoot.resolve(".hls-pkg-rawoverlap.owner.lock");
        Files.writeString(rawMarker, "schema=1\nkind=PACKAGING_ATTEMPT\nstem=hls-pkg-rawoverlap\n");
        try (FileChannel externalRaw = FileChannel.open(rawMarker, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock rawLock = externalRaw.tryLock()) {
            assertThat(rawLock).isNotNull();

            HlsScratchOwnership.LockProbeResult probe = ownership.probeLockFile(
                    pkgRoot.toRealPath(), rawMarker,
                    HlsScratchOwnership.ScratchResourceKind.PACKAGING_ATTEMPT, "hls-pkg-rawoverlap"
            );
            assertThat(probe.status()).isEqualTo(HlsScratchOwnership.LockProbeStatus.PROBE_FAILED);
            assertThat(probe.failureReason()).isEqualTo(HlsScratchOwnership.FailureReason.SAME_JVM_LOCK_OVERLAP);

            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport report =
                    diagnosticsService(sourceRoot, pkgRoot).scan();
            assertThat(report.findings()).singleElement().satisfies(f -> {
                assertThat(f.stem()).isEqualTo("hls-pkg-rawoverlap");
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification.LOCK_PROBE_FAILED_OR_UNSUPPORTED);
                assertThat(f.disposition()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_FAIL_CLOSED);
            });
        } finally {
            Files.deleteIfExists(rawMarker);
            Files.deleteIfExists(rawPkgDir);
        }
    }

    @Test
    @DisplayName("C3A1 Tests 7, 8, 9: Real second JVM contention, crash release, non-deletion, and external FFmpeg caution")
    void crossProcessContentionAndAbruptCrashClassification(@TempDir Path tempDir) throws Exception {
        Path sourceRoot = Files.createDirectories(tempDir.resolve("src-root"));
        Path pkgRoot = Files.createDirectories(tempDir.resolve("pkg-root"));
        String srcStem = "hls-src-xproc";
        String pkgStem = "hls-pkg-xproc";

        HlsScratchOwnership ownership = new HlsScratchOwnership();
        HlsScratchOrphanDiagnosticsService diagnostics = diagnosticsService(sourceRoot, pkgRoot);

        // 1. Live second JVM acquires locks on BOTH source and packaging resources and waits
        Process holder = startLockHolderSubprocess(sourceRoot, srcStem, pkgRoot, pkgStem);
        long holderPid = holder.pid();
        try {
            // Same resource acquisition from this JVM must fail closed with LOCK_HELD_BY_OTHER_PROCESS
            assertThatThrownBy(() -> ownership.tryAcquireExistingForTest(sourceRoot, srcStem))
                    .isInstanceOf(HlsScratchOwnership.ScratchOwnershipException.class)
                    .extracting(ex -> ((HlsScratchOwnership.ScratchOwnershipException) ex).reason())
                    .isEqualTo(HlsScratchOwnership.FailureReason.LOCK_HELD_BY_OTHER_PROCESS);
            assertThatThrownBy(() -> ownership.tryAcquireExistingForTest(pkgRoot, pkgStem))
                    .isInstanceOf(HlsScratchOwnership.ScratchOwnershipException.class)
                    .extracting(ex -> ((HlsScratchOwnership.ScratchOwnershipException) ex).reason())
                    .isEqualTo(HlsScratchOwnership.FailureReason.LOCK_HELD_BY_OTHER_PROCESS);

            // Read-only diagnostics sees ACTIVE_OWNED_BY_EXTERNAL_PROCESS with helper PID on BOTH
            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport liveReport = diagnostics.scan();
            assertThat(liveReport.deletionPermitted()).isFalse();
            assertThat(liveReport.findings()).hasSize(2);
            assertThat(liveReport.findings()).allSatisfy(f -> {
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_BY_EXTERNAL_PROCESS);
                assertThat(f.disposition()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanDisposition.ACTIVE_PROTECTED);
                assertThat(f.ownerPid()).isEqualTo(holderPid);
            });

            // 2. Abruptly kill second JVM (simulating kill -9 / power loss without orderly close)
            holder.destroyForcibly();
            assertThat(holder.waitFor(10, TimeUnit.SECONDS)).isTrue();
            awaitExternalLockReleased(
                    ownership, sourceRoot.toRealPath(), sourceRoot.toRealPath().resolve("." + srcStem + ".owner.lock"),
                    HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD, srcStem);
            awaitExternalLockReleased(
                    ownership, pkgRoot.toRealPath(), pkgRoot.toRealPath().resolve("." + pkgStem + ".owner.lock"),
                    HlsScratchOwnership.ScratchResourceKind.PACKAGING_ATTEMPT, pkgStem);
        } finally {
            if (holder.isAlive()) {
                holder.destroyForcibly();
                holder.waitFor(5, TimeUnit.SECONDS);
            }
        }

        // 3. After crash: kernel released locks; source -> candidate only, packaging -> externalProcessNotVerified=true
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport postCrashReport = diagnostics.scan();
        assertThat(postCrashReport.deletionPermitted()).isFalse();
        assertThat(postCrashReport.findings()).hasSize(2);

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanFinding srcFinding = postCrashReport.findings().stream()
                .filter(f -> srcStem.equals(f.stem()))
                .findFirst()
                .orElseThrow();
        assertThat(srcFinding.classification()).isEqualTo(
                HlsScratchOrphanDiagnosticsService.OrphanClassification.RELEASED_SOURCE_ORPHAN_CANDIDATE);
        assertThat(srcFinding.disposition()).isEqualTo(
                HlsScratchOrphanDiagnosticsService.OrphanDisposition.CANDIDATE_FOR_FUTURE_CLEANUP_ONLY);
        assertThat(srcFinding.externalProcessNotVerified()).isFalse();
        assertThat(srcFinding.ownerPid()).isEqualTo(holderPid);
        assertThat(Files.exists(srcFinding.entryPath())).isTrue();

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanFinding pkgFinding = postCrashReport.findings().stream()
                .filter(f -> pkgStem.equals(f.stem()))
                .findFirst()
                .orElseThrow();
        assertThat(pkgFinding.classification()).isEqualTo(
                HlsScratchOrphanDiagnosticsService.OrphanClassification.RELEASED_PACKAGING_EXTERNAL_PROCESS_UNVERIFIED);
        assertThat(pkgFinding.disposition()).isEqualTo(
                HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED);
        assertThat(pkgFinding.externalProcessNotVerified()).isTrue();
        assertThat(pkgFinding.ownerPid()).isEqualTo(holderPid);
        assertThat(Files.isDirectory(pkgFinding.entryPath())).isTrue();
    }

    @Test
    @DisplayName("C3A1 Tests 10, 11, 13, 15, 16: Missing/corrupt/mismatched/stray markers, budgets, missing roots, and read-only zero mutations")
    void classificationsBudgetsMissingRootsAndReadOnlyInvariants(@TempDir Path tempDir) throws Exception {
        // Missing roots never auto-created
        Path absentSrc = tempDir.resolve("absent-src");
        Path absentPkg = tempDir.resolve("absent-pkg");
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport missingReport =
                diagnosticsService(absentSrc, absentPkg).scan();
        assertThat(missingReport.deletionPermitted()).isFalse();
        assertThat(missingReport.sourceRootSummary().status())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.RootScanStatus.ROOT_MISSING);
        assertThat(missingReport.packagingRootSummary().status())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.RootScanStatus.ROOT_MISSING);
        assertThat(Files.exists(absentSrc)).isFalse();
        assertThat(Files.exists(absentPkg)).isFalse();

        // Populate mixed legacy/corrupt/mismatched/stray/foreign fixtures
        Path srcRoot = Files.createDirectories(tempDir.resolve("mixed-src"));
        Path pkgRoot = Files.createDirectories(tempDir.resolve("mixed-pkg"));

        Files.writeString(srcRoot.resolve("hls-src-legacy.mp4"), "legacy-mp4");
        Files.writeString(srcRoot.resolve("hls-src-corrupt.mp4"), "corrupt-mp4");
        Files.writeString(srcRoot.resolve(".hls-src-corrupt.owner.lock"), "not-valid-marker");
        Files.writeString(srcRoot.resolve("hls-src-mismatch.mp4"), "mismatch-mp4");
        Files.writeString(srcRoot.resolve(".hls-src-mismatch.owner.lock"),
                "schema=1\nkind=SOURCE_DOWNLOAD\nstem=hls-src-different\ninstanceId=" + UUID.randomUUID()
                        + "\npid=123\nacquiredAt=2026-12-04T00:00:00Z\nhost=h\nassetId=none\nsubprocessPossible=false\n");
        Files.writeString(srcRoot.resolve(".hls-src-stray.owner.lock"),
                "schema=1\nkind=SOURCE_DOWNLOAD\nstem=hls-src-stray\ninstanceId=" + UUID.randomUUID()
                        + "\npid=456\nacquiredAt=2026-12-04T00:00:00Z\nhost=h\nassetId=none\nsubprocessPossible=false\n");
        Files.writeString(srcRoot.resolve("unrelated.txt"), "keep-me");
        Files.createDirectories(pkgRoot.resolve("hls-pkg-legacy"));

        HlsScratchOrphanDiagnosticsService service = diagnosticsService(srcRoot, pkgRoot);
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport fullReport = service.scan();
        assertThat(fullReport.deletionPermitted()).isFalse();
        assertThat(fullReport.executionMode())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.ScratchScanExecutionMode.READ_ONLY_DRY_RUN);

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanFinding legacyFinding = findByName(fullReport, "hls-src-legacy.mp4");
        assertThat(legacyFinding.classification())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.MARKER_MISSING_LEGACY_OR_UNOWNED);
        assertThat(legacyFinding.externalProcessNotVerified()).isTrue();
        assertThat(legacyFinding.disposition()).isEqualTo(
                HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED);

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanFinding corruptFinding = findByName(fullReport, "hls-src-corrupt.mp4");
        assertThat(corruptFinding.classification())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED);
        assertThat(corruptFinding.externalProcessNotVerified()).isTrue();
        assertThat(findByName(fullReport, "hls-src-mismatch.mp4").classification())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED);
        assertThat(findByName(fullReport, ".hls-src-stray.owner.lock").classification())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.ORPHAN_MARKER_WITHOUT_RESOURCE);
        assertThat(findByName(fullReport, "unrelated.txt").classification())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.OrphanClassification.UNCLASSIFIED_FOREIGN_ENTRY);
        assertThat(findByName(fullReport, "hls-pkg-legacy"))
                .satisfies(f -> {
                    assertThat(f.classification()).isEqualTo(
                            HlsScratchOrphanDiagnosticsService.OrphanClassification.MARKER_MISSING_LEGACY_OR_UNOWNED);
                    assertThat(f.externalProcessNotVerified()).isTrue();
                    assertThat(f.disposition()).isEqualTo(
                            HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED);
                });

        // All files still completely intact after read-only scan
        assertThat(Files.readString(srcRoot.resolve("hls-src-legacy.mp4"))).isEqualTo("legacy-mp4");
        assertThat(Files.isDirectory(pkgRoot.resolve("hls-pkg-legacy"))).isTrue();

        // Budget caps: maxEntriesPerRoot, maxFindings, and simulated timeout
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport cappedEntries = service.scan(
                new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery(2, 100, Duration.ofSeconds(5)));
        assertThat(cappedEntries.scanBudgetExceeded()).isTrue();
        assertThat(cappedEntries.warnings()).anyMatch(w -> w.contains("SCAN_BUDGET_EXCEEDED"));

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport cappedFindings = service.scan(
                new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery(100, 2, Duration.ofSeconds(5)));
        assertThat(cappedFindings.scanBudgetExceeded()).isTrue();
        assertThat(cappedFindings.findings()).hasSizeLessThanOrEqualTo(2);

        AtomicLong syntheticNanos = new AtomicLong(0L);
        HlsScratchOrphanDiagnosticsService timeoutService = new HlsScratchOrphanDiagnosticsService(
                srcRoot,
                pkgRoot,
                new HlsScratchOwnership(),
                Clock.fixed(T0, ZoneOffset.UTC),
                () -> syntheticNanos.addAndGet(Duration.ofSeconds(10).toNanos()),
                HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery.defaults()
        );
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport timedOut = timeoutService.scan(
                new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery(100, 100, Duration.ofSeconds(1)));
        assertThat(timedOut.scanBudgetExceeded()).isTrue();
        assertThat(timedOut.warnings()).anyMatch(w -> w.contains("SCAN_BUDGET_EXCEEDED"));

        // Report record rejects deletionPermitted=true
        assertThatThrownBy(() -> new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport(
                HlsScratchOrphanDiagnosticsService.ScratchScanExecutionMode.READ_ONLY_DRY_RUN,
                true, T0, 0L, HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery.defaults(),
                false, missingReport.sourceRootSummary(), missingReport.packagingRootSummary(),
                List.of(), Map.of(), List.of()
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("C3A1 Tests 12, 14: Symlink/junction rejection and unsupported FS lock fail-closed")
    void symlinkJunctionAndUnsupportedLockFailClosed(@TempDir Path tempDir) throws Exception {
        // 1. Unsupported lock backend fails closed on downloader, packaging engine, and scanner probe
        HlsScratchOwnership.LockBackend unsupportedBackend = new HlsScratchOwnership.LockBackend() {
            @Override
            public HlsScratchOwnership.HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes) {
                throw new UnsupportedOperationException("Simulated FS without flock");
            }

            @Override
            public HlsScratchOwnership.HeldLockHandle openExistingAndLockExclusive(Path lockFile) {
                throw new UnsupportedOperationException("Simulated FS without flock");
            }

            @Override
            public HlsScratchOwnership.ProbeChannel openForProbe(Path lockFile) {
                return new HlsScratchOwnership.ProbeChannel() {
                    @Override
                    public FileLock trySharedLock() {
                        throw new UnsupportedOperationException("Simulated FS without flock");
                    }

                    @Override
                    public byte[] readHeaderBytes(int maxBytes) {
                        return new byte[0];
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        };
        HlsScratchOwnership unsupportedOwnership =
                new HlsScratchOwnership(unsupportedBackend, UUID.randomUUID(), Clock.systemUTC(), "test");

        Path srcRoot = Files.createDirectories(tempDir.resolve("unsup-src"));
        Path pkgRoot = Files.createDirectories(tempDir.resolve("unsup-pkg"));
        byte[] data = deterministicBytes(512);

        MediaAudioSourceResolver failingDownloader = new MediaAudioSourceResolver(
                providerId -> rangeStoragePort(data),
                sourceProps(srcRoot),
                null,
                dir -> 100_000_000L,
                System::nanoTime,
                ms -> {},
                partFile -> FileChannel.open(partFile, StandardOpenOption.WRITE),
                (verifiedFile, expectedSize) -> {},
                Files::deleteIfExists,
                unsupportedOwnership
        );
        assertThatThrownBy(() -> failingDownloader.downloadVerifiedAudioSource(sourceSnapshot(UUID.randomUUID(), data)))
                .isInstanceOf(StorageException.class);
        assertThat(countEntries(srcRoot)).isZero();

        // Scanner probing existing marker on unsupported backend must fail closed
        Files.writeString(srcRoot.resolve("hls-src-u1.mp4"), "x");
        Files.writeString(srcRoot.resolve(".hls-src-u1.owner.lock"), "schema=1\n");
        HlsScratchOrphanDiagnosticsService unsupportedScanner = new HlsScratchOrphanDiagnosticsService(
                srcRoot, pkgRoot, unsupportedOwnership, Clock.fixed(T0, ZoneOffset.UTC),
                HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery.defaults()
        );
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport unsupReport = unsupportedScanner.scan();
        assertThat(findByName(unsupReport, "hls-src-u1.mp4")).satisfies(f -> {
            assertThat(f.classification()).isEqualTo(
                    HlsScratchOrphanDiagnosticsService.OrphanClassification.LOCK_PROBE_FAILED_OR_UNSUPPORTED);
            assertThat(f.disposition()).isEqualTo(
                    HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_FAIL_CLOSED);
        });

        // 2. Symlink root & symlink child rejection (or Windows junction check where OS permits)
        Path targetOutside = Files.createDirectories(tempDir.resolve("outside-victim"));
        Files.writeString(targetOutside.resolve("secret.txt"), "intact");
        Path linkRoot = tempDir.resolve("symlink-or-junction-root");
        boolean linkCreated = tryCreateSymlinkOrJunction(linkRoot, targetOutside);
        Assumptions.assumeTrue(linkCreated, "OS/user privileges disallow symlinks or junctions in test environment");

        HlsScratchOrphanDiagnosticsService linkScanner =
                diagnosticsService(linkRoot, pkgRoot);
        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport linkReport = linkScanner.scan();
        assertThat(linkReport.sourceRootSummary().status())
                .isEqualTo(HlsScratchOrphanDiagnosticsService.RootScanStatus.ROOT_UNSAFE_LINK_OR_NON_DIR);
        assertThat(linkReport.sourceRootSummary().rootSafe()).isFalse();
        assertThat(linkReport.findings()).singleElement().satisfies(f ->
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION));
        assertThat(Files.readString(targetOutside.resolve("secret.txt"))).isEqualTo("intact");
    }

    @Test
    @DisplayName("C3A1-CORRECTIVE01 Tests 1, 3, 4: Surviving FFmpeg-like child after parent kill keeps verified .mp4 unsafe and unverified")
    void survivingFfmpegChildAfterParentKillKeepsVerifiedSourceMp4Unsafe(@TempDir Path tempDir) throws Exception {
        Path srcRoot = Files.createDirectories(tempDir.resolve("src-root"));
        Path pkgRoot = Files.createDirectories(tempDir.resolve("pkg-root"));
        Path readyFlag = tempDir.resolve("child-ready.flag");
        String srcStem = "hls-src-childalive";

        HlsScratchOrphanDiagnosticsService diagnostics = diagnosticsService(srcRoot, pkgRoot);
        Process parent = null;
        long childPid = -1L;
        try {
            ChildLaunchInfo info = startParentWithSimulatedFfmpegChild(srcRoot, srcStem, readyFlag);
            parent = info.parentProcess();
            final long parentPid = parent.pid();
            childPid = info.childPid();

            // 1. While parent JVM is alive: promoted .mp4 is actively owned by external JVM
            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport liveReport = diagnostics.scan();
            assertThat(liveReport.deletionPermitted()).isFalse();
            assertThat(liveReport.findings()).singleElement().satisfies(f -> {
                assertThat(f.entryName()).isEqualTo(srcStem + ".mp4");
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification.ACTIVE_OWNED_BY_EXTERNAL_PROCESS);
                assertThat(f.disposition()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanDisposition.ACTIVE_PROTECTED);
                assertThat(f.externalProcessNotVerified()).isTrue();
                assertThat(f.ownerPid()).isEqualTo(parentPid);
            });

            // 2. Kill parent JVM abruptly; child process holding .mp4 remains alive
            parent.destroyForcibly();
            assertThat(parent.waitFor(10, TimeUnit.SECONDS)).isTrue();
            awaitExternalLockReleased(
                    new HlsScratchOwnership(), srcRoot.toRealPath(),
                    srcRoot.toRealPath().resolve("." + srcStem + ".owner.lock"),
                    HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD, srcStem);
            assertThat(ProcessHandle.of(childPid)).isPresent();
            assertThat(ProcessHandle.of(childPid).orElseThrow().isAlive()).isTrue();

            // 3. Scanner observes RELEASED kernel lock on promoted .mp4, MUST classify fail-closed
            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport afterParentKill = diagnostics.scan();
            assertThat(afterParentKill.deletionPermitted()).isFalse();
            assertThat(afterParentKill.findings()).singleElement().satisfies(f -> {
                assertThat(f.entryName()).isEqualTo(srcStem + ".mp4");
                assertThat(f.stem()).isEqualTo(srcStem);
                assertThat(f.classification()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanClassification
                                .RELEASED_VERIFIED_SOURCE_EXTERNAL_PROCESS_UNVERIFIED);
                assertThat(f.disposition()).isEqualTo(
                        HlsScratchOrphanDiagnosticsService.OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED);
                assertThat(f.externalProcessNotVerified()).isTrue();
                assertThat(Files.exists(f.entryPath())).isTrue();
                assertThat(Files.exists(f.markerPath())).isTrue();
            });
        } finally {
            if (parent != null && parent.isAlive()) {
                parent.destroyForcibly();
                parent.waitFor(5, TimeUnit.SECONDS);
            }
            if (childPid > 0L) {
                ProcessHandle.of(childPid).ifPresent(handle -> {
                    handle.destroyForcibly();
                    try {
                        handle.onExit().get(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @Test
    @DisplayName("C3A1-CORRECTIVE01 Test 10: Marker delete failure preserves incomplete cleanup state, retries safely without re-locking, and refuses replaced markers")
    void markerDeleteFailureRecoveryAndReplacedMarkerProtection(@TempDir Path tempDir) throws Exception {
        Path srcRoot = Files.createDirectories(tempDir.resolve("retry-src"));
        byte[] data = deterministicBytes(8192);
        UUID assetId = UUID.randomUUID();
        MediaAudioSourceSnapshot snapshot = sourceSnapshot(assetId, data);

        AtomicInteger exclusiveAcquires = new AtomicInteger(0);
        AtomicInteger exclusiveChannelCloses = new AtomicInteger(0);
        AtomicBoolean failMarkerDelete = new AtomicBoolean(true);
        AtomicInteger markerDeleteCalls = new AtomicInteger(0);
        AtomicInteger sourceFileDeleteCalls = new AtomicInteger(0);

        HlsScratchOwnership.LockBackend trackingBackend = new HlsScratchOwnership.LockBackend() {
            @Override
            public HlsScratchOwnership.HeldLockHandle openNewAndLockExclusive(Path lockFile, byte[] markerBytes)
                    throws IOException {
                exclusiveAcquires.incrementAndGet();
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
                Object key = Files.readAttributes(
                        lockFile, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        .fileKey();
                return new HlsScratchOwnership.HeldLockHandle() {
                    @Override public FileLock lock() { return lock; }
                    @Override public Object fileKey() { return key; }
                    @Override public void closeChannel() throws IOException {
                        exclusiveChannelCloses.incrementAndGet();
                        ch.close();
                    }
                };
            }

            @Override
            public HlsScratchOwnership.HeldLockHandle openExistingAndLockExclusive(Path lockFile) {
                throw new UnsupportedOperationException();
            }

            @Override
            public HlsScratchOwnership.ProbeChannel openForProbe(Path lockFile) throws IOException {
                FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.READ);
                return new HlsScratchOwnership.ProbeChannel() {
                    @Override public FileLock trySharedLock() throws IOException {
                        return ch.tryLock(
                                HlsScratchOwnership.LOCK_REGION_OFFSET, HlsScratchOwnership.LOCK_REGION_LENGTH, true);
                    }
                    @Override public byte[] readHeaderBytes(int maxBytes) throws IOException {
                        int len = (int) Math.min(ch.size(), maxBytes);
                        ByteBuffer buf = ByteBuffer.allocate(len);
                        long pos = 0L;
                        while (buf.hasRemaining()) {
                            int r = ch.read(buf, pos);
                            if (r < 0) break;
                            pos += r;
                        }
                        buf.flip();
                        byte[] out = new byte[buf.remaining()];
                        buf.get(out);
                        return out;
                    }
                    @Override public void close() throws IOException { ch.close(); }
                };
            }
        };

        HlsScratchOwnership ownership = new HlsScratchOwnership(
                trackingBackend,
                lockPath -> {
                    markerDeleteCalls.incrementAndGet();
                    if (failMarkerDelete.get()) {
                        throw new IOException("Transient marker unlink fault");
                    }
                    return Files.deleteIfExists(lockPath);
                },
                UUID.randomUUID(),
                Clock.fixed(T0, ZoneOffset.UTC),
                "test-host"
        );

        MediaAudioSourceResolver downloader = new MediaAudioSourceResolver(
                providerId -> rangeStoragePort(data),
                sourceProps(srcRoot),
                null,
                dir -> 100_000_000L,
                System::nanoTime,
                ms -> {},
                partFile -> FileChannel.open(partFile, StandardOpenOption.WRITE),
                (verifiedFile, expectedSize) -> {},
                path -> {
                    sourceFileDeleteCalls.incrementAndGet();
                    return Files.deleteIfExists(path);
                },
                ownership
        );

        MediaAudioSourceResolver.LocalDownloadedSourceScope scope =
                (MediaAudioSourceResolver.LocalDownloadedSourceScope) downloader.downloadVerifiedAudioSource(snapshot);
        Path promotedFile = scope.sourceFile();
        Path markerFile = listEntriesWithSuffix(srcRoot, ".owner.lock").get(0);

        // Attempt 1: source file deleted, OS lock closed, marker delete fails -> cleanupCompleted MUST remain false
        assertThatThrownBy(scope::close)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Transient marker unlink fault");
        assertThat(scope.isClosed()).isTrue();
        assertThat(scope.isCleanupCompleted()).isFalse();
        assertThat(Files.exists(promotedFile)).isFalse();
        assertThat(Files.exists(markerFile)).isTrue();
        assertThat(sourceFileDeleteCalls.get()).isEqualTo(1);
        assertThat(exclusiveAcquires.get()).isEqualTo(1);
        assertThat(exclusiveChannelCloses.get()).isEqualTo(1);
        assertThat(markerDeleteCalls.get()).isEqualTo(1);

        // Attempt 2: fault cleared -> skips sourceFile re-delete, skips OS re-lock, verifies exact marker and deletes it
        failMarkerDelete.set(false);
        scope.close();
        assertThat(scope.isCleanupCompleted()).isTrue();
        assertThat(sourceFileDeleteCalls.get()).isEqualTo(1);
        assertThat(exclusiveAcquires.get()).isEqualTo(1);
        assertThat(exclusiveChannelCloses.get()).isEqualTo(1);
        assertThat(markerDeleteCalls.get()).isEqualTo(2);
        assertThat(countEntries(srcRoot)).isZero();

        // Attempt 3: idempotent no-op after full completion
        scope.close();
        assertThat(markerDeleteCalls.get()).isEqualTo(2);

        // Sub-case B: Replaced/foreign marker between failed delete and retry MUST NEVER be deleted
        failMarkerDelete.set(true);
        MediaAudioSourceResolver.LocalDownloadedSourceScope scope2 =
                (MediaAudioSourceResolver.LocalDownloadedSourceScope) downloader.downloadVerifiedAudioSource(snapshot);
        Path marker2 = listEntriesWithSuffix(srcRoot, ".owner.lock").get(0);
        String stem2 = marker2.getFileName().toString()
                .substring(1, marker2.getFileName().toString().length() - ".owner.lock".length());

        assertThatThrownBy(scope2::close)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Transient marker unlink fault");
        assertThat(scope2.isCleanupCompleted()).isFalse();

        // Simulate external process replacing the marker file with a different instanceId
        Files.writeString(
                marker2,
                "schema=1\nkind=SOURCE_DOWNLOAD\nstem=" + stem2 + "\ninstanceId=" + UUID.randomUUID()
                        + "\npid=99999\nacquiredAt=2026-12-04T11:00:00Z\nhost=other\nassetId=none\nsubprocessPossible=false\n"
        );
        failMarkerDelete.set(false);

        assertThatThrownBy(scope2::close)
                .isInstanceOf(HlsScratchOwnership.ScratchOwnershipException.class)
                .hasMessageContaining("replaced or corrupted");
        assertThat(scope2.isCleanupCompleted()).isFalse();
        assertThat(Files.exists(marker2)).isTrue();
    }

    private record ChildLaunchInfo(Process parentProcess, long childPid) {
    }

    /**
     * Simulates a parent packaging worker JVM holding ownership of a promoted verified {@code .mp4}
     * and spawning an isolated FFmpeg-like child process that keeps reading that source MP4 even if
     * the parent JVM dies abruptly.
     */
    public static final class ParentWithSimulatedFfmpegChildMain {
        public static void main(String[] args) throws Exception {
            Path srcRoot = Path.of(args[0]);
            String srcStem = args[1];
            Path readyFlag = Path.of(args[2]);

            Path partFile = Files.createFile(srcRoot.resolve(srcStem + ".mp4.part"));
            Files.write(partFile, new byte[]{10, 20, 30, 40});

            HlsScratchOwnership ownership = new HlsScratchOwnership();
            HlsScratchOwnership.OwnershipLease lease =
                    ownership.acquireForSourcePart(srcRoot, partFile, UUID.randomUUID());

            Path verifiedMp4 = srcRoot.resolve(srcStem + ".mp4");
            Files.move(partFile, verifiedMp4);

            Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
            String classpath = System.getProperty("java.class.path");
            Process child = new ProcessBuilder(
                    javaExe.toString(),
                    "-Xms16m",
                    "-Xmx64m",
                    "-cp",
                    classpath,
                    SimulatedFfmpegChildMain.class.getName(),
                    verifiedMp4.toAbsolutePath().toString(),
                    readyFlag.toAbsolutePath().toString()
            )
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(readyFlag)) {
                if (!child.isAlive() || System.nanoTime() > deadline) {
                    child.destroyForcibly();
                    throw new IllegalStateException("Simulated FFmpeg child did not become ready");
                }
                Thread.sleep(25L);
            }

            System.out.println("CHILD_PID:" + child.pid());
            System.out.flush();

            Thread.sleep(30_000L);
            lease.releaseKeepMarker();
        }
    }

    /**
     * Isolated child process holding open a promoted {@code .mp4} file, capped at 30 seconds lifetime.
     */
    public static final class SimulatedFfmpegChildMain {
        public static void main(String[] args) throws Exception {
            Path verifiedMp4 = Path.of(args[0]);
            Path readyFlag = Path.of(args[1]);
            try (FileChannel readChannel = FileChannel.open(verifiedMp4, StandardOpenOption.READ)) {
                ByteBuffer buf = ByteBuffer.allocate(4);
                readChannel.read(buf);
                Files.writeString(readyFlag, Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(30_000L);
            }
        }
    }

    private static void awaitExternalLockReleased(
            HlsScratchOwnership ownership,
            Path realRoot,
            Path markerFile,
            HlsScratchOwnership.ScratchResourceKind kind,
            String stem
    ) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            HlsScratchOwnership.LockProbeResult res = ownership.probeLockFile(realRoot, markerFile, kind, stem);
            if (res.status() == HlsScratchOwnership.LockProbeStatus.RELEASED) {
                return;
            }
            Thread.sleep(25L);
        }
    }

    private static ChildLaunchInfo startParentWithSimulatedFfmpegChild(Path srcRoot, String srcStem, Path readyFlag)
            throws IOException {
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaExe.toString(),
                "-Xms32m",
                "-Xmx128m",
                "-cp",
                classpath,
                ParentWithSimulatedFfmpegChildMain.class.getName(),
                srcRoot.toAbsolutePath().toString(),
                srcStem,
                readyFlag.toAbsolutePath().toString()
        );
        pb.redirectErrorStream(true);
        Process parent = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(parent.getInputStream(), StandardCharsets.UTF_8));
        String line;
        List<String> lines = new ArrayList<>();
        while ((line = reader.readLine()) != null) {
            lines.add(line);
            if (line.startsWith("CHILD_PID:")) {
                long childPid = Long.parseLong(line.substring("CHILD_PID:".length()).trim());
                return new ChildLaunchInfo(parent, childPid);
            }
        }
        parent.destroyForcibly();
        throw new AssertionError("Parent JVM exited without signaling CHILD_PID. Output: " + lines);
    }

    /**
     * Spawned child JVM entrypoint used to test genuine cross-process {@link FileLock} contention
     * and abrupt parent-kill kernel release behavior.
     */
    public static final class ScratchLockHolderMain {
        public static void main(String[] args) throws Exception {
            Path srcRoot = Path.of(args[0]);
            String srcStem = args[1];
            Path pkgRoot = Path.of(args[2]);
            String pkgStem = args[3];

            Path partFile = Files.createFile(srcRoot.resolve(srcStem + ".mp4.part"));
            Files.write(partFile, new byte[]{1, 2, 3});
            Path pkgDir = Files.createDirectories(pkgRoot.resolve(pkgStem));
            Files.writeString(pkgDir.resolve("partial.m3u8"), "#EXTM3U");

            HlsScratchOwnership ownership = new HlsScratchOwnership();
            HlsScratchOwnership.OwnershipLease srcLease =
                    ownership.acquireForSourcePart(srcRoot, partFile, UUID.randomUUID());
            HlsScratchOwnership.OwnershipLease pkgLease =
                    ownership.acquireForPackagingAttempt(pkgRoot, pkgDir, UUID.randomUUID());

            System.out.println("LOCKED:" + ProcessHandle.current().pid());
            System.out.flush();

            // Wait until killed or stdin closed
            while (System.in.read() != -1) {
                // wait
            }
            pkgLease.releaseKeepMarker();
            srcLease.releaseKeepMarker();
        }
    }

    private static Process startLockHolderSubprocess(Path srcRoot, String srcStem, Path pkgRoot, String pkgStem)
            throws IOException {
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaExe.toString(),
                "-Xms32m",
                "-Xmx128m",
                "-cp",
                classpath,
                ScratchLockHolderMain.class.getName(),
                srcRoot.toAbsolutePath().toString(),
                srcStem,
                pkgRoot.toAbsolutePath().toString(),
                pkgStem
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String line;
        List<String> lines = new ArrayList<>();
        while ((line = reader.readLine()) != null) {
            lines.add(line);
            if (line.startsWith("LOCKED:")) {
                return p;
            }
        }
        p.destroyForcibly();
        throw new AssertionError("Helper JVM exited without signaling LOCKED. Output: " + lines);
    }

    private static boolean tryCreateSymlinkOrJunction(Path linkPath, Path targetDir) {
        try {
            Files.createSymbolicLink(linkPath, targetDir);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Fall through to Windows directory junction without requiring SeCreateSymbolicLinkPrivilege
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
            if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
                    && Files.exists(linkPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static HlsScratchOrphanDiagnosticsService diagnosticsService(Path sourceRoot, Path packagingRoot) {
        return new HlsScratchOrphanDiagnosticsService(
                sourceRoot,
                packagingRoot,
                new HlsScratchOwnership(),
                Clock.fixed(T0, ZoneOffset.UTC),
                HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery.defaults()
        );
    }

    private static HlsScratchOrphanDiagnosticsService.HlsScratchOrphanFinding findByName(
            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport report,
            String entryName
    ) {
        return report.findings().stream()
                .filter(f -> entryName.equals(f.entryName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing finding for " + entryName));
    }

    private static HlsSourceDownloadProperties sourceProps(Path sourceRoot) {
        return new HlsSourceDownloadProperties(
                sourceRoot, 4096L, 1024L * 1024L, 1, 0L, Duration.ofSeconds(10), 0L
        );
    }

    private static BinaryStoragePort rangeStoragePort(byte[] data) {
        StorageProviderId providerId = StorageProviderId.of("r2");
        return new BinaryStoragePort() {
            @Override
            public StorageProviderId providerId() {
                return providerId;
            }

            @Override
            public StoredBinaryObject store(StorageKey key, InputStream content, long sizeBytes, MimeType mimeType) {
                throw new UnsupportedOperationException();
            }

            @Override
            public InputStream open(StorageKey key) {
                return new ByteArrayInputStream(data);
            }

            @Override
            public InputStream openRange(StorageKey key, long startInclusive, long length) {
                int off = (int) startInclusive;
                int len = (int) Math.min(length, Math.max(0, data.length - off));
                return new ByteArrayInputStream(data, off, len);
            }

            @Override
            public void delete(StorageKey key) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static MediaAudioSourceSnapshot sourceSnapshot(UUID assetId, byte[] data) {
        return new MediaAudioSourceSnapshot(
                assetId,
                UUID.randomUUID(),
                1,
                MediaVisibility.PRIVATE,
                StorageProviderId.of("r2"),
                StorageKey.of("audio/source.m4a"),
                ContentHash.of(sha256Hex(data)),
                ContentHashStatus.SERVER_COMPUTED,
                data.length,
                MimeType.of("audio/mp4")
        );
    }

    private static HlsLadderPlanner.ProbedVideoSource sample720pSource() {
        return new HlsLadderPlanner.ProbedVideoSource(
                1280, 720, 0, "1:1", "16:9", 1280, 720,
                "24/1", "24/1", 24.0, 12.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48_000, "und"
        );
    }

    private static byte[] deterministicBytes(int len) {
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            bytes[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        return bytes;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Path> listEntriesWithSuffix(Path dir, String suffix) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(suffix)).sorted().toList();
        }
    }

    private static long countEntries(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.count();
        }
    }

    private static final class PausingFirstWriteChannel extends FileChannel {
        private final FileChannel delegate;
        private final CountDownLatch midDownload;
        private final CountDownLatch allowResume;
        private final AtomicBoolean pausedOnce = new AtomicBoolean(false);

        private PausingFirstWriteChannel(Path partFile, CountDownLatch midDownload, CountDownLatch allowResume)
                throws IOException {
            this.delegate = FileChannel.open(partFile, StandardOpenOption.WRITE);
            this.midDownload = midDownload;
            this.allowResume = allowResume;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            int written = delegate.write(src);
            if (pausedOnce.compareAndSet(false, true)) {
                midDownload.countDown();
                try {
                    if (!allowResume.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting to resume download");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting to resume download", e);
                }
            }
            return written;
        }

        @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws IOException { delegate.truncate(size); return this; }
        @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
        @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
        @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }
        @Override protected void implCloseChannel() throws IOException { delegate.close(); }
    }
}
