package com.universe.media.infrastructure.hls;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Strictly read-only, bounded discovery scanner for HLS download and packaging scratch roots
 * (MS-08 HLS-2B3C3A1).
 *
 * <p><strong>Fail-Closed Safety Guarantees:</strong>
 * <ul>
 *   <li>Always reports {@code deletionPermitted = false} and never deletes, truncates, or mutates
 *       scratch files, directories, ownership markers, database rows, or remote R2 objects.</li>
 *   <li>Never auto-creates missing roots and never follows symlinks or Windows junctions/reparse points.</li>
 *   <li>Never descends into {@code hls-pkg-*} directories during discovery; inspects only immediate root
 *       children plus validated sidecar lock markers under strict entry, finding, and time budgets.</li>
 *   <li>Explicitly flags released {@code hls-pkg-*} directories as {@code externalProcessNotVerified = true}
 *       because OS {@code FileLock} release only proves the parent JVM FD exited, not that spawned
 *       {@code ffmpeg}/{@code ffprobe} subprocesses exited after an abrupt crash.</li>
 * </ul>
 */
public class HlsScratchOrphanDiagnosticsService {

    public static final int DEFAULT_MAX_ENTRIES_PER_ROOT = 100;
    public static final int DEFAULT_MAX_FINDINGS = 100;
    public static final int MAX_CONFIGURABLE_ENTRIES = 1_000;
    public static final Duration DEFAULT_SCAN_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration MAX_SCAN_TIMEOUT = Duration.ofSeconds(60);

    public enum ScratchScanExecutionMode {
        READ_ONLY_DRY_RUN
    }

    public enum RootScanStatus {
        SCANNED,
        ROOT_MISSING,
        ROOT_UNSAFE_LINK_OR_NON_DIR,
        ROOT_SCAN_ERROR
    }

    public enum OrphanClassification {
        ACTIVE_OWNED_IN_CURRENT_JVM,
        ACTIVE_OWNED_BY_EXTERNAL_PROCESS,
        RELEASED_SOURCE_ORPHAN_CANDIDATE,
        RELEASED_VERIFIED_SOURCE_EXTERNAL_PROCESS_UNVERIFIED,
        RELEASED_PACKAGING_EXTERNAL_PROCESS_UNVERIFIED,
        MARKER_MISSING_LEGACY_OR_UNOWNED,
        MARKER_MALFORMED_OR_MISMATCHED,
        LOCK_PROBE_FAILED_OR_UNSUPPORTED,
        ORPHAN_MARKER_WITHOUT_RESOURCE,
        UNSAFE_SYMLINK_OR_JUNCTION,
        UNCLASSIFIED_FOREIGN_ENTRY
    }

    public enum OrphanDisposition {
        ACTIVE_PROTECTED,
        UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED,
        UNSAFE_FAIL_CLOSED,
        CANDIDATE_FOR_FUTURE_CLEANUP_ONLY,
        STRAY_MARKER_ONLY,
        IGNORED_FOREIGN_ENTRY
    }

    public record HlsScratchOrphanScanQuery(
            int maxEntriesPerRoot,
            int maxFindings,
            Duration scanTimeout
    ) {
        public HlsScratchOrphanScanQuery {
            if (maxEntriesPerRoot < 1 || maxEntriesPerRoot > MAX_CONFIGURABLE_ENTRIES) {
                throw new IllegalArgumentException(
                        "maxEntriesPerRoot must be between 1 and " + MAX_CONFIGURABLE_ENTRIES
                                + ", got: " + maxEntriesPerRoot
                );
            }
            if (maxFindings < 1 || maxFindings > MAX_CONFIGURABLE_ENTRIES) {
                throw new IllegalArgumentException(
                        "maxFindings must be between 1 and " + MAX_CONFIGURABLE_ENTRIES
                                + ", got: " + maxFindings
                );
            }
            if (scanTimeout == null || scanTimeout.isNegative() || scanTimeout.isZero()
                    || scanTimeout.compareTo(MAX_SCAN_TIMEOUT) > 0) {
                throw new IllegalArgumentException(
                        "scanTimeout must be strictly positive and at most " + MAX_SCAN_TIMEOUT
                                + ", got: " + scanTimeout
                );
            }
        }

        public static HlsScratchOrphanScanQuery defaults() {
            return new HlsScratchOrphanScanQuery(
                    DEFAULT_MAX_ENTRIES_PER_ROOT,
                    DEFAULT_MAX_FINDINGS,
                    DEFAULT_SCAN_TIMEOUT
            );
        }
    }

    public record RootScanSummary(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path configuredRoot,
            Path resolvedRealRoot,
            RootScanStatus status,
            boolean rootExists,
            boolean rootSafe,
            int entriesInspected,
            boolean budgetExceeded,
            String diagnosticNote
    ) {
    }

    public record HlsScratchOrphanFinding(
            HlsScratchOwnership.ScratchResourceKind rootKind,
            String entryName,
            String stem,
            Path entryPath,
            Path markerPath,
            OrphanClassification classification,
            OrphanDisposition disposition,
            boolean externalProcessNotVerified,
            boolean markerPresent,
            boolean markerMalformed,
            Long ownerPid,
            UUID ownerInstanceId,
            Instant acquiredAt,
            Instant entryLastModifiedAt,
            String detail
    ) {
    }

    public record HlsScratchOrphanReport(
            ScratchScanExecutionMode executionMode,
            boolean deletionPermitted,
            Instant scannedAt,
            long elapsedMillis,
            HlsScratchOrphanScanQuery query,
            boolean scanBudgetExceeded,
            RootScanSummary sourceRootSummary,
            RootScanSummary packagingRootSummary,
            List<HlsScratchOrphanFinding> findings,
            Map<OrphanClassification, Long> countsByClassification,
            List<String> warnings
    ) {
        public HlsScratchOrphanReport {
            if (executionMode != ScratchScanExecutionMode.READ_ONLY_DRY_RUN) {
                throw new IllegalArgumentException("executionMode must strictly be READ_ONLY_DRY_RUN.");
            }
            if (deletionPermitted) {
                throw new IllegalArgumentException(
                        "deletionPermitted must always be false in MS-08 HLS-2B3C3A1 read-only diagnostics."
                );
            }
            Objects.requireNonNull(scannedAt, "scannedAt cannot be null.");
            Objects.requireNonNull(query, "query cannot be null.");
            Objects.requireNonNull(sourceRootSummary, "sourceRootSummary cannot be null.");
            Objects.requireNonNull(packagingRootSummary, "packagingRootSummary cannot be null.");
            findings = List.copyOf(Objects.requireNonNull(findings, "findings cannot be null."));
            countsByClassification = Map.copyOf(Objects.requireNonNull(
                    countsByClassification, "countsByClassification cannot be null."));
            warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings cannot be null."));
        }
    }

    private final Path sourceTempRoot;
    private final Path packagingScratchRoot;
    private final HlsScratchOwnership scratchOwnership;
    private final Clock clock;
    private final LongSupplier nanoTimeSupplier;
    private final HlsScratchOrphanScanQuery defaultQuery;

    public HlsScratchOrphanDiagnosticsService(
            Path sourceTempRoot,
            Path packagingScratchRoot,
            HlsScratchOwnership scratchOwnership,
            Clock clock,
            HlsScratchOrphanScanQuery defaultQuery
    ) {
        this(sourceTempRoot, packagingScratchRoot, scratchOwnership, clock, System::nanoTime, defaultQuery);
    }

    HlsScratchOrphanDiagnosticsService(
            Path sourceTempRoot,
            Path packagingScratchRoot,
            HlsScratchOwnership scratchOwnership,
            Clock clock,
            LongSupplier nanoTimeSupplier,
            HlsScratchOrphanScanQuery defaultQuery
    ) {
        Objects.requireNonNull(sourceTempRoot, "sourceTempRoot cannot be null.");
        Objects.requireNonNull(packagingScratchRoot, "packagingScratchRoot cannot be null.");
        Path normSource = sourceTempRoot.toAbsolutePath().normalize();
        Path normPackaging = packagingScratchRoot.toAbsolutePath().normalize();
        HlsPackagingProperties.validateDirectoryOutsideWorktree(normSource, "HLS source download tempRootDir");
        HlsPackagingProperties.validateDirectoryOutsideWorktree(normPackaging, "HLS packaging scratchRootDir");
        HlsSourceDownloadProperties.validateDisjointFromPackagingScratch(normSource, normPackaging);

        this.sourceTempRoot = normSource;
        this.packagingScratchRoot = normPackaging;
        this.scratchOwnership = Objects.requireNonNull(scratchOwnership, "scratchOwnership cannot be null.");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.defaultQuery = Objects.requireNonNull(defaultQuery, "defaultQuery cannot be null.");
    }

    public HlsScratchOrphanReport scan() {
        return scan(defaultQuery);
    }

    public HlsScratchOrphanReport scan(HlsScratchOrphanScanQuery query) {
        Objects.requireNonNull(query, "query cannot be null.");
        Instant scannedAt = Instant.now(clock);
        long startNanos = nanoTimeSupplier.getAsLong();
        long deadlineNanos = addNanosCapped(startNanos, query.scanTimeout().toNanos());

        List<HlsScratchOrphanFinding> findings = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        RootScanSummary sourceSummary = scanSingleRoot(
                HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD,
                sourceTempRoot,
                query,
                deadlineNanos,
                findings,
                warnings
        );
        RootScanSummary packagingSummary = scanSingleRoot(
                HlsScratchOwnership.ScratchResourceKind.PACKAGING_ATTEMPT,
                packagingScratchRoot,
                query,
                deadlineNanos,
                findings,
                warnings
        );

        boolean budgetExceeded = sourceSummary.budgetExceeded()
                || packagingSummary.budgetExceeded()
                || nanoTimeSupplier.getAsLong() >= deadlineNanos
                || findings.size() >= query.maxFindings();

        if (budgetExceeded && warnings.stream().noneMatch(w -> w.contains("SCAN_BUDGET_EXCEEDED"))) {
            warnings.add("SCAN_BUDGET_EXCEEDED: scan stopped cleanly at configured limit.");
        }

        findings.sort(Comparator.comparing(HlsScratchOrphanFinding::rootKind)
                .thenComparing(HlsScratchOrphanFinding::entryName));

        Map<OrphanClassification, Long> counts = new EnumMap<>(OrphanClassification.class);
        for (HlsScratchOrphanFinding finding : findings) {
            counts.merge(finding.classification(), 1L, Long::sum);
        }

        long elapsedMillis = Math.max(0L, Duration.ofNanos(Math.max(0L, nanoTimeSupplier.getAsLong() - startNanos)).toMillis());
        return new HlsScratchOrphanReport(
                ScratchScanExecutionMode.READ_ONLY_DRY_RUN,
                false,
                scannedAt,
                elapsedMillis,
                query,
                budgetExceeded,
                sourceSummary,
                packagingSummary,
                findings,
                counts,
                warnings
        );
    }

    private RootScanSummary scanSingleRoot(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path configuredRoot,
            HlsScratchOrphanScanQuery query,
            long deadlineNanos,
            List<HlsScratchOrphanFinding> findings,
            List<String> warnings
    ) {
        if (findings.size() >= query.maxFindings() || nanoTimeSupplier.getAsLong() >= deadlineNanos) {
            return new RootScanSummary(
                    kind, configuredRoot, null, RootScanStatus.SCANNED,
                    Files.exists(configuredRoot, LinkOption.NOFOLLOW_LINKS), true, 0, true,
                    "SCAN_BUDGET_EXCEEDED before scanning root"
            );
        }
        if (!Files.exists(configuredRoot, LinkOption.NOFOLLOW_LINKS)) {
            return new RootScanSummary(
                    kind, configuredRoot, null, RootScanStatus.ROOT_MISSING,
                    false, true, 0, false,
                    "Scratch root does not exist; read-only scanner did not create it"
            );
        }

        final Path realRoot;
        try {
            HlsScratchOwnership.rejectDirectoryLinkOrJunction(configuredRoot, "HLS scan root (" + kind + ")");
            BasicFileAttributes rootAttrs =
                    Files.readAttributes(configuredRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!rootAttrs.isDirectory()) {
                return unsafeRootSummary(kind, configuredRoot,
                        "Scratch root exists but is not a directory", findings, warnings);
            }
            realRoot = configuredRoot.toRealPath();
            HlsPackagingProperties.validateDirectoryOutsideWorktree(realRoot, "HLS scan root (" + kind + ")");
            HlsScratchOwnership.rejectDirectoryLinkOrJunction(realRoot, "HLS scan root (" + kind + ")");
        } catch (HlsScratchOwnership.ScratchOwnershipException | IllegalArgumentException ex) {
            return unsafeRootSummary(kind, configuredRoot, ex.getMessage(), findings, warnings);
        } catch (IOException ioe) {
            warnings.add("SCAN_ROOT_ERROR [" + kind + "]: " + ioe.getMessage());
            return new RootScanSummary(
                    kind, configuredRoot, null, RootScanStatus.ROOT_SCAN_ERROR,
                    true, false, 0, false,
                    "Failed validating scratch root: " + ioe.getMessage()
            );
        }

        List<Path> sampledEntries = new ArrayList<>();
        boolean budgetExceeded = false;
        try (Stream<Path> listing = Files.list(realRoot)) {
            Iterator<Path> it = listing.iterator();
            while (it.hasNext()) {
                if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                    budgetExceeded = true;
                    warnings.add("SCAN_BUDGET_EXCEEDED: timeout reached scanning " + kind);
                    break;
                }
                if (sampledEntries.size() >= query.maxEntriesPerRoot()) {
                    budgetExceeded = true;
                    warnings.add("SCAN_BUDGET_EXCEEDED: maxEntriesPerRoot (" + query.maxEntriesPerRoot()
                            + ") reached scanning " + kind);
                    break;
                }
                sampledEntries.add(it.next());
            }
        } catch (IOException ioe) {
            warnings.add("SCAN_ROOT_ERROR [" + kind + "]: " + ioe.getMessage());
            return new RootScanSummary(
                    kind, configuredRoot, realRoot, RootScanStatus.ROOT_SCAN_ERROR,
                    true, true, sampledEntries.size(), budgetExceeded,
                    "I/O failure listing scratch root: " + ioe.getMessage()
            );
        }

        sampledEntries.sort(Comparator.comparing(p -> p.getFileName().toString()));
        int inspected = 0;
        for (Path entry : sampledEntries) {
            if (findings.size() >= query.maxFindings()) {
                budgetExceeded = true;
                warnings.add("SCAN_BUDGET_EXCEEDED: maxFindings (" + query.maxFindings() + ") reached");
                break;
            }
            if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
                budgetExceeded = true;
                warnings.add("SCAN_BUDGET_EXCEEDED: timeout reached inspecting entries in " + kind);
                break;
            }
            inspected++;
            inspectImmediateEntry(kind, realRoot, entry).ifPresent(findings::add);
        }

        return new RootScanSummary(
                kind,
                configuredRoot,
                realRoot,
                RootScanStatus.SCANNED,
                true,
                true,
                inspected,
                budgetExceeded,
                budgetExceeded ? "Scan stopped cleanly at budget boundary" : "Completed within budget"
        );
    }

    private RootScanSummary unsafeRootSummary(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path configuredRoot,
            String detail,
            List<HlsScratchOrphanFinding> findings,
            List<String> warnings
    ) {
        warnings.add("UNSAFE_SYMLINK_OR_JUNCTION [" + kind + "]: " + detail);
        findings.add(new HlsScratchOrphanFinding(
                kind,
                configuredRoot.getFileName() != null ? configuredRoot.getFileName().toString() : configuredRoot.toString(),
                null,
                configuredRoot,
                null,
                OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                OrphanDisposition.UNSAFE_FAIL_CLOSED,
                kind.subprocessPossible(),
                false,
                false,
                null,
                null,
                null,
                null,
                detail
        ));
        return new RootScanSummary(
                kind, configuredRoot, null, RootScanStatus.ROOT_UNSAFE_LINK_OR_NON_DIR,
                true, false, 0, false, detail
        );
    }

    private Optional<HlsScratchOrphanFinding> inspectImmediateEntry(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path realRoot,
            Path entry
    ) {
        String entryName = entry.getFileName() != null ? entry.getFileName().toString() : "";
        Path normalized = entry.toAbsolutePath().normalize();
        if (!realRoot.equals(normalized.getParent())) {
            return Optional.of(failClosedFinding(
                    kind, entryName, null, normalized, null,
                    OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                    "Entry parent escapes real scratch root: " + normalized,
                    null
            ));
        }

        BasicFileAttributes attrs;
        try {
            if (Files.isSymbolicLink(normalized)) {
                return Optional.of(failClosedFinding(
                        kind, entryName, null, normalized, null,
                        OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                        "Symbolic link rejected without traversal: " + normalized,
                        null
                ));
            }
            attrs = Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (HlsScratchOwnership.isUnsafeLinkOrReparseEntry(normalized, attrs)) {
                return Optional.of(failClosedFinding(
                        kind, entryName, null, normalized, null,
                        OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                        "Junction or reparse alias rejected without traversal: " + normalized,
                        attrs.lastModifiedTime().toInstant()
                ));
            }
        } catch (IOException ioe) {
            return Optional.of(failClosedFinding(
                    kind, entryName, null, normalized, null,
                    OrphanClassification.LOCK_PROBE_FAILED_OR_UNSUPPORTED,
                    "Failed inspecting entry attributes: " + ioe.getMessage(),
                    null
            ));
        }

        Instant lastModified = attrs.lastModifiedTime().toInstant();

        Optional<String> markerStem = HlsScratchOwnership.extractStemFromMarkerFileName(entryName);
        if (markerStem.isPresent()) {
            return inspectStrayMarker(kind, realRoot, entryName, markerStem.get(), normalized, attrs, lastModified);
        }

        if (kind == HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD) {
            Optional<String> stemOpt = HlsScratchOwnership.extractStemFromSourceFileName(entryName);
            if (stemOpt.isPresent()) {
                if (!attrs.isRegularFile()) {
                    return Optional.of(failClosedFinding(
                            kind, entryName, stemOpt.get(), normalized, null,
                            OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED,
                            "Managed source name is not a regular file",
                            lastModified
                    ));
                }
                return Optional.of(classifyManagedResource(
                        kind, realRoot, entryName, stemOpt.get(), normalized, lastModified
                ));
            }
        } else {
            if (entryName.startsWith(HlsScratchOwnership.PACKAGING_STEM_PREFIX)) {
                if (!attrs.isDirectory()) {
                    return Optional.of(failClosedFinding(
                            kind, entryName, null, normalized, null,
                            OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED,
                            "Managed packaging name is not a directory",
                            lastModified
                    ));
                }
                return Optional.of(classifyManagedResource(
                        kind, realRoot, entryName, entryName, normalized, lastModified
                ));
            }
        }

        return Optional.of(new HlsScratchOrphanFinding(
                kind,
                entryName,
                null,
                normalized,
                null,
                OrphanClassification.UNCLASSIFIED_FOREIGN_ENTRY,
                OrphanDisposition.IGNORED_FOREIGN_ENTRY,
                false,
                false,
                false,
                null,
                null,
                null,
                lastModified,
                "Non-managed entry inside root; preserved untouched"
        ));
    }

    private Optional<HlsScratchOrphanFinding> inspectStrayMarker(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path realRoot,
            String entryName,
            String stem,
            Path markerPath,
            BasicFileAttributes attrs,
            Instant lastModified
    ) {
        if (!attrs.isRegularFile()) {
            return Optional.of(failClosedFinding(
                    kind, entryName, stem, markerPath, markerPath,
                    OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                    "Marker path is not a regular file",
                    lastModified
            ));
        }
        if (targetExistsForStem(kind, realRoot, stem)) {
            // Covered via the primary target entry classification so findings remain 1:1 per resource
            return Optional.empty();
        }
        HlsScratchOwnership.LockProbeResult probe = scratchOwnership.probeLockFile(realRoot, markerPath, kind, stem);
        return Optional.of(switch (probe.status()) {
            case ACTIVE_IN_CURRENT_JVM -> activeFinding(
                    kind, entryName, stem, null, markerPath, probe,
                    OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM, lastModified);
            case ACTIVE_EXTERNAL_PROCESS -> activeFinding(
                    kind, entryName, stem, null, markerPath, probe,
                    OrphanClassification.ACTIVE_OWNED_BY_EXTERNAL_PROCESS, lastModified);
            case PROBE_FAILED -> failClosedFinding(
                    kind, entryName, stem, null, markerPath,
                    probe.failureReason() == HlsScratchOwnership.FailureReason.UNSAFE_PATH_OR_LINK
                            ? OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION
                            : OrphanClassification.LOCK_PROBE_FAILED_OR_UNSUPPORTED,
                    probe.diagnosticDetail(),
                    lastModified
            );
            case RELEASED -> {
                HlsScratchOwnership.OwnershipMarker m = probe.parsedMarker();
                yield new HlsScratchOrphanFinding(
                        kind,
                        entryName,
                        stem,
                        null,
                        markerPath,
                        probe.markerMalformed()
                                ? OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED
                                : OrphanClassification.ORPHAN_MARKER_WITHOUT_RESOURCE,
                        probe.markerMalformed()
                                ? OrphanDisposition.UNSAFE_FAIL_CLOSED
                                : OrphanDisposition.STRAY_MARKER_ONLY,
                        false,
                        true,
                        probe.markerMalformed(),
                        m != null ? m.pid() : null,
                        m != null ? m.instanceId() : null,
                        m != null ? m.acquiredAt() : null,
                        lastModified,
                        "Sidecar marker exists without target scratch resource (" + probe.diagnosticDetail() + ")"
                );
            }
        });
    }

    private HlsScratchOrphanFinding classifyManagedResource(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path realRoot,
            String entryName,
            String stem,
            Path entryPath,
            Instant lastModified
    ) {
        final Path expectedMarker;
        try {
            expectedMarker = HlsScratchOwnership.resolveLockFile(realRoot, stem);
        } catch (HlsScratchOwnership.ScratchOwnershipException ex) {
            return failClosedFinding(
                    kind, entryName, stem, entryPath, null,
                    OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION,
                    ex.getMessage(),
                    lastModified
            );
        }

        boolean externalSubprocessRisk = requiresExternalProcessVerification(kind, entryName);

        if (!Files.exists(expectedMarker, LinkOption.NOFOLLOW_LINKS)) {
            return new HlsScratchOrphanFinding(
                    kind,
                    entryName,
                    stem,
                    entryPath,
                    expectedMarker,
                    OrphanClassification.MARKER_MISSING_LEGACY_OR_UNOWNED,
                    externalSubprocessRisk
                            ? OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED
                            : OrphanDisposition.UNSAFE_FAIL_CLOSED,
                    externalSubprocessRisk,
                    false,
                    false,
                    null,
                    null,
                    null,
                    lastModified,
                    externalSubprocessRisk
                            ? "No ownership marker exists; fail-closed and external ffprobe/ffmpeg process liveness "
                                    + "cannot be verified"
                            : "No ownership marker exists; fail-closed (never auto-delete unowned or legacy resource)"
            );
        }

        HlsScratchOwnership.LockProbeResult probe =
                scratchOwnership.probeLockFile(realRoot, expectedMarker, kind, stem);

        return switch (probe.status()) {
            case ACTIVE_IN_CURRENT_JVM -> activeFinding(
                    kind, entryName, stem, entryPath, expectedMarker, probe,
                    OrphanClassification.ACTIVE_OWNED_IN_CURRENT_JVM, lastModified);
            case ACTIVE_EXTERNAL_PROCESS -> activeFinding(
                    kind, entryName, stem, entryPath, expectedMarker, probe,
                    OrphanClassification.ACTIVE_OWNED_BY_EXTERNAL_PROCESS, lastModified);
            case PROBE_FAILED -> failClosedFinding(
                    kind, entryName, stem, entryPath, expectedMarker,
                    probe.failureReason() == HlsScratchOwnership.FailureReason.UNSAFE_PATH_OR_LINK
                            ? OrphanClassification.UNSAFE_SYMLINK_OR_JUNCTION
                            : OrphanClassification.LOCK_PROBE_FAILED_OR_UNSUPPORTED,
                    probe.diagnosticDetail(),
                    lastModified
            );
            case RELEASED -> {
                HlsScratchOwnership.OwnershipMarker marker = probe.parsedMarker();
                if (probe.markerMalformed() || marker == null) {
                    yield new HlsScratchOrphanFinding(
                            kind,
                            entryName,
                            stem,
                            entryPath,
                            expectedMarker,
                            OrphanClassification.MARKER_MALFORMED_OR_MISMATCHED,
                            OrphanDisposition.UNSAFE_FAIL_CLOSED,
                            externalSubprocessRisk,
                            probe.markerPresent(),
                            true,
                            null,
                            null,
                            null,
                            lastModified,
                            probe.diagnosticDetail()
                    );
                }
                if (kind == HlsScratchOwnership.ScratchResourceKind.PACKAGING_ATTEMPT
                        || marker.subprocessPossible()) {
                    yield new HlsScratchOrphanFinding(
                            kind,
                            entryName,
                            stem,
                            entryPath,
                            expectedMarker,
                            OrphanClassification.RELEASED_PACKAGING_EXTERNAL_PROCESS_UNVERIFIED,
                            OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED,
                            true,
                            true,
                            false,
                            marker.pid(),
                            marker.instanceId(),
                            marker.acquiredAt(),
                            lastModified,
                            "Parent JVM lock released, but spawned ffmpeg/ffprobe child process liveness cannot be "
                                    + "verified via OS FileLock alone"
                    );
                }
                if (isVerifiedSourceEntry(kind, entryName)) {
                    yield new HlsScratchOrphanFinding(
                            kind,
                            entryName,
                            stem,
                            entryPath,
                            expectedMarker,
                            OrphanClassification.RELEASED_VERIFIED_SOURCE_EXTERNAL_PROCESS_UNVERIFIED,
                            OrphanDisposition.UNSAFE_EXTERNAL_PROCESS_NOT_VERIFIED,
                            true,
                            true,
                            false,
                            marker.pid(),
                            marker.instanceId(),
                            marker.acquiredAt(),
                            lastModified,
                            "Original JVM exited or released its lock, but verified source MP4 may still be open "
                                    + "in spawned ffprobe/ffmpeg child process; external process liveness is not verified"
                    );
                }
                yield new HlsScratchOrphanFinding(
                        kind,
                        entryName,
                        stem,
                        entryPath,
                        expectedMarker,
                        OrphanClassification.RELEASED_SOURCE_ORPHAN_CANDIDATE,
                        OrphanDisposition.CANDIDATE_FOR_FUTURE_CLEANUP_ONLY,
                        false,
                        true,
                        false,
                        marker.pid(),
                        marker.instanceId(),
                        marker.acquiredAt(),
                        lastModified,
                        "Incomplete .mp4.part source lock released cleanly and marker verified (never passed to "
                                + "FFmpeg); diagnostic candidate only (deletionPermitted=false)"
                );
            }
        };
    }

    private static boolean targetExistsForStem(
            HlsScratchOwnership.ScratchResourceKind kind,
            Path realRoot,
            String stem
    ) {
        if (kind == HlsScratchOwnership.ScratchResourceKind.PACKAGING_ATTEMPT) {
            return Files.exists(realRoot.resolve(stem), LinkOption.NOFOLLOW_LINKS);
        }
        return Files.exists(realRoot.resolve(stem + HlsScratchOwnership.SOURCE_VERIFIED_SUFFIX), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(realRoot.resolve(stem + HlsScratchOwnership.SOURCE_PART_SUFFIX), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(realRoot.resolve(stem + HlsScratchOwnership.AUDIO_VERIFIED_SUFFIX), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(realRoot.resolve(stem + HlsScratchOwnership.AUDIO_PART_SUFFIX), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean requiresExternalProcessVerification(
            HlsScratchOwnership.ScratchResourceKind kind,
            String entryName
    ) {
        return kind.subprocessPossible() || isVerifiedSourceEntry(kind, entryName);
    }

    private static boolean isVerifiedSourceEntry(
            HlsScratchOwnership.ScratchResourceKind kind,
            String entryName
    ) {
        return kind == HlsScratchOwnership.ScratchResourceKind.SOURCE_DOWNLOAD
                && entryName != null
                && (entryName.endsWith(HlsScratchOwnership.SOURCE_VERIFIED_SUFFIX)
                        || entryName.endsWith(HlsScratchOwnership.AUDIO_VERIFIED_SUFFIX));
    }

    private static HlsScratchOrphanFinding activeFinding(
            HlsScratchOwnership.ScratchResourceKind kind,
            String entryName,
            String stem,
            Path entryPath,
            Path markerPath,
            HlsScratchOwnership.LockProbeResult probe,
            OrphanClassification classification,
            Instant lastModified
    ) {
        HlsScratchOwnership.OwnershipMarker m = probe.parsedMarker();
        return new HlsScratchOrphanFinding(
                kind,
                entryName,
                stem,
                entryPath,
                markerPath,
                classification,
                OrphanDisposition.ACTIVE_PROTECTED,
                requiresExternalProcessVerification(kind, entryName),
                probe.markerPresent(),
                probe.markerMalformed(),
                m != null ? m.pid() : null,
                m != null ? m.instanceId() : null,
                m != null ? m.acquiredAt() : null,
                lastModified,
                probe.diagnosticDetail()
        );
    }

    private static HlsScratchOrphanFinding failClosedFinding(
            HlsScratchOwnership.ScratchResourceKind kind,
            String entryName,
            String stem,
            Path entryPath,
            Path markerPath,
            OrphanClassification classification,
            String detail,
            Instant lastModified
    ) {
        return new HlsScratchOrphanFinding(
                kind,
                entryName,
                stem,
                entryPath,
                markerPath,
                classification,
                OrphanDisposition.UNSAFE_FAIL_CLOSED,
                requiresExternalProcessVerification(kind, entryName),
                markerPath != null && Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS),
                false,
                null,
                null,
                null,
                lastModified,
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
}
