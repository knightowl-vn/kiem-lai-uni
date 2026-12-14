package com.universe.media.infrastructure.storage.localfirst;

import com.universe.media.application.asset.VideoUploadValidator;
import com.universe.media.domain.StorageProviderId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Validated configuration for opt-in Local-First Hybrid HLS source ingest.
 *
 * <p>Disabled by default ({@code media.hls.local-first.enabled=false}) so normal cloud/web
 * deployments and CI tests never mount or browse any local media directory.
 * When enabled, {@code allowedRootDir} MUST be explicitly configured, exist as a non-symlink,
 * non-junction directory, and reside strictly outside any repository worktree.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.local-first", name = "enabled", havingValue = "true")
public class LocalFirstSourceStorageProperties {

    public static final StorageProviderId PROVIDER_ID = StorageProviderId.of("local-source");
    public static final int DEFAULT_MAX_BROWSE_ENTRIES = 200;
    public static final int DEFAULT_MAX_BROWSE_DEPTH = 4;
    public static final long DEFAULT_MAX_SOURCE_BYTES = VideoUploadValidator.MAX_MULTIPART_VIDEO_SIZE_BYTES;

    private final boolean enabled;
    private final Path allowedRootDir;
    private final int maxBrowseEntries;
    private final int maxBrowseDepth;
    private final long maxSourceBytes;

    @Autowired
    public LocalFirstSourceStorageProperties(
            @Value("${media.hls.local-first.enabled:false}") boolean enabled,
            @Value("${media.hls.local-first.allowed-root-dir:}") String allowedRootDir,
            @Value("${media.hls.local-first.max-browse-entries:200}") int maxBrowseEntries,
            @Value("${media.hls.local-first.max-browse-depth:4}") int maxBrowseDepth,
            @Value("${media.hls.local-first.max-source-bytes:" + VideoUploadValidator.MAX_MULTIPART_VIDEO_SIZE_BYTES + "}")
            long maxSourceBytes
    ) {
        this(
                enabled,
                parseRequiredAllowedRoot(allowedRootDir),
                maxBrowseEntries,
                maxBrowseDepth,
                maxSourceBytes
        );
    }

    public LocalFirstSourceStorageProperties(
            boolean enabled,
            Path allowedRootDir,
            int maxBrowseEntries,
            int maxBrowseDepth,
            long maxSourceBytes
    ) {
        this.enabled = enabled;
        Objects.requireNonNull(allowedRootDir, "media.hls.local-first.allowed-root-dir cannot be null.");
        Path normalized = allowedRootDir.toAbsolutePath().normalize();
        validateDirectoryOutsideWorktree(normalized, "Local-first allowedRootDir");
        validateAllowedRootNotLinkOrJunction(normalized);
        this.allowedRootDir = normalized;

        if (maxBrowseEntries < 1 || maxBrowseEntries > 2000) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.max-browse-entries must be in 1..2000, got: " + maxBrowseEntries
            );
        }
        this.maxBrowseEntries = maxBrowseEntries;

        if (maxBrowseDepth < 1 || maxBrowseDepth > 10) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.max-browse-depth must be in 1..10, got: " + maxBrowseDepth
            );
        }
        this.maxBrowseDepth = maxBrowseDepth;

        if (maxSourceBytes <= 0L) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.max-source-bytes must be > 0, got: " + maxSourceBytes
            );
        }
        this.maxSourceBytes = maxSourceBytes;
    }

    public static LocalFirstSourceStorageProperties forDirectory(Path allowedRootDir) {
        return new LocalFirstSourceStorageProperties(
                true,
                allowedRootDir,
                DEFAULT_MAX_BROWSE_ENTRIES,
                DEFAULT_MAX_BROWSE_DEPTH,
                DEFAULT_MAX_SOURCE_BYTES
        );
    }

    private static Path parseRequiredAllowedRoot(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.allowed-root-dir must be configured when media.hls.local-first.enabled=true."
            );
        }
        return Path.of(raw.trim());
    }

    private static void validateAllowedRootNotLinkOrJunction(Path normalized) {
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.allowed-root-dir does not exist: " + normalized
            );
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IllegalArgumentException(
                    "media.hls.local-first.allowed-root-dir must not be a symbolic link: " + normalized
            );
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(
                    normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (!attrs.isDirectory()) {
                throw new IllegalArgumentException(
                        "media.hls.local-first.allowed-root-dir must be a directory: " + normalized
                );
            }
            if (attrs.isOther()) {
                Path real = normalized.toRealPath();
                if (!real.toString().equalsIgnoreCase(normalized.toString())) {
                    throw new IllegalArgumentException(
                            "media.hls.local-first.allowed-root-dir must not be a junction/reparse alias."
                    );
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "Unable to inspect media.hls.local-first.allowed-root-dir: " + e.getMessage(),
                    e
            );
        }
    }

    private static void validateDirectoryOutsideWorktree(Path targetDir, String directoryLabel) {
        List<Path> worktreeRoots = detectWorktreeRoots();
        Path normalized = targetDir.toAbsolutePath().normalize();
        rejectIfInsideAnyWorktree(normalized, normalized, worktreeRoots, directoryLabel);

        Path existingAncestor = findNearestExistingPath(normalized);
        if (existingAncestor != null) {
            final Path realAncestor;
            try {
                realAncestor = existingAncestor.toRealPath();
            } catch (IOException e) {
                throw new IllegalArgumentException(
                        "Unable to verify real path of " + directoryLabel + ": " + e.getMessage(),
                        e
                );
            }
            Path effectiveReal = existingAncestor.equals(normalized)
                    ? realAncestor
                    : realAncestor.resolve(existingAncestor.relativize(normalized)).normalize();
            rejectIfInsideAnyWorktree(normalized, effectiveReal, worktreeRoots, directoryLabel);
        }
    }

    private static List<Path> detectWorktreeRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        collectWorktreeRootsFrom(cwd, roots);
        try {
            collectWorktreeRootsFrom(cwd.toRealPath(), roots);
        } catch (IOException ignored) {
            // Best-effort real cwd check alongside lexical cwd
        }
        return List.copyOf(roots);
    }

    private static void collectWorktreeRootsFrom(Path start, Set<Path> roots) {
        Path cursor = start;
        while (cursor != null) {
            if (Files.exists(cursor.resolve(".git"), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(cursor.resolve("pom.xml"), LinkOption.NOFOLLOW_LINKS)) {
                roots.add(cursor.toAbsolutePath().normalize());
                try {
                    roots.add(cursor.toRealPath());
                } catch (IOException ignored) {
                    // Best-effort real path registration
                }
            }
            cursor = cursor.getParent();
        }
    }

    private static Path findNearestExistingPath(Path normalized) {
        Path cursor = normalized;
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    private static void rejectIfInsideAnyWorktree(
            Path configured,
            Path candidate,
            List<Path> worktreeRoots,
            String directoryLabel
    ) {
        Path normalized = candidate.toAbsolutePath().normalize();
        for (Path root : worktreeRoots) {
            if (normalized.startsWith(root)) {
                throw new IllegalArgumentException(
                        directoryLabel + " must reside outside repository worktree "
                                + worktreeRoots + ": configured=" + configured + ", resolved=" + candidate
                );
            }
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public Path allowedRootDir() {
        return allowedRootDir;
    }

    public int maxBrowseEntries() {
        return maxBrowseEntries;
    }

    public int maxBrowseDepth() {
        return maxBrowseDepth;
    }

    public long maxSourceBytes() {
        return maxSourceBytes;
    }
}
