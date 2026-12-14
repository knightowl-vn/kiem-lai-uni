package com.universe.media.infrastructure.storage.localfirst;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectNotFoundException;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.DirectLocalSourceFileResolver;
import com.universe.media.application.ports.storage.StoredBinaryObject;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceFileCandidateDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceMediaFilter;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Read-only local-first {@link BinaryStoragePort} and {@link DirectLocalSourceFileResolver}
 * confined strictly to {@code media.hls.local-first.allowed-root-dir}.
 *
 * <p>Security and Owner-Safety Invariants:
 * <ul>
 *   <li>Dormant by default ({@code media.hls.local-first.enabled=false}).</li>
 *   <li>Read-only: {@link #store} is explicitly unsupported and {@link #delete} is a strict
 *       no-op so owner original movie/audio files are NEVER overwritten or auto-deleted.</li>
 *   <li>Strict storage key syntax: {@code ref/<uuid>/<normalized-relative-path>}, preventing
 *       unique-key collisions on {@code (storage_provider_id, storage_key)} when re-registering
 *       or reusing local files across entries.</li>
 *   <li>Rejects null bytes, leading slashes, Windows drive letters, {@code .} and {@code ..}
 *       traversal segments, symbolic links, and Windows NTFS junctions/reparse points at every
 *       path component, verified with {@link Path#toRealPath(LinkOption...)}.</li>
 *   <li>Never exposes absolute filesystem paths in candidate listings or error messages.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.local-first", name = "enabled", havingValue = "true")
public class LocalFirstSourceStorageAdapter implements BinaryStoragePort, DirectLocalSourceFileResolver {

    private static final Logger log = LoggerFactory.getLogger(LocalFirstSourceStorageAdapter.class);

    public static final StorageProviderId PROVIDER_ID = LocalFirstSourceStorageProperties.PROVIDER_ID;
    public static final String KEY_PREFIX = "ref/";

    private static final Set<String> SUPPORTED_VIDEO_EXTENSIONS = Set.of(".mp4");
    private static final Set<String> SUPPORTED_AUDIO_EXTENSIONS = Set.of(
            ".m4a", ".aac", ".mp3", ".wav", ".flac", ".ogg", ".opus", ".mp4"
    );

    private final LocalFirstSourceStorageProperties properties;

    @Autowired
    public LocalFirstSourceStorageAdapter(LocalFirstSourceStorageProperties properties) {
        this.properties = Objects.requireNonNull(properties, "LocalFirstSourceStorageProperties cannot be null.");
    }

    @Override
    public StorageProviderId providerId() {
        return PROVIDER_ID;
    }

    public LocalFirstSourceStorageProperties properties() {
        return properties;
    }

    /**
     * Constructs a unique, immutable storage key binding a registration UUID to a validated
     * normalized relative path inside the approved local-first root.
     */
    public static StorageKey buildRegistrationStorageKey(UUID assetId, String rawRelativePath) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        String normalizedRelative = normalizeAndValidateRelativePath(rawRelativePath);
        String keyValue = KEY_PREFIX + assetId + "/" + normalizedRelative;
        if (keyValue.length() > 500) {
            throw new IllegalArgumentException(
                    "Local-first relative path is too long to fit storage key limit (max 500 chars)."
            );
        }
        return StorageKey.of(keyValue);
    }

    /**
     * Extracts the normalized relative path from a persisted {@code local-source} storage key.
     */
    public static String extractRelativePathFromStorageKey(StorageKey key) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        String raw = key.value();
        if (!raw.startsWith(KEY_PREFIX)) {
            throw new IllegalArgumentException("Invalid local-first storage key format.");
        }
        String remainder = raw.substring(KEY_PREFIX.length());
        int slashIdx = remainder.indexOf('/');
        if (slashIdx <= 0 || slashIdx == remainder.length() - 1) {
            throw new IllegalArgumentException("Invalid local-first storage key format.");
        }
        String uuidPart = remainder.substring(0, slashIdx);
        try {
            UUID.fromString(uuidPart);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid local-first storage key registration UUID.", e);
        }
        return normalizeAndValidateRelativePath(remainder.substring(slashIdx + 1));
    }

    /**
     * Validates and normalizes a caller-supplied relative path into forward-slash canonical form.
     * Rejects absolute paths, Windows drive letters, UNC paths, traversal segments, and null bytes.
     */
    public static String normalizeAndValidateRelativePath(String rawRelativePath) {
        if (rawRelativePath == null || rawRelativePath.isBlank()) {
            throw new IllegalArgumentException("Relative path cannot be blank.");
        }
        String trimmed = rawRelativePath.trim();
        if (trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Relative path contains forbidden null character.");
        }
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            throw new IllegalArgumentException("Absolute paths are forbidden; provide a relative path inside the approved root.");
        }
        if (trimmed.length() >= 2 && Character.isLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':') {
            throw new IllegalArgumentException("Windows drive-letter paths are forbidden; provide a relative path inside the approved root.");
        }
        if (trimmed.contains(":")) {
            throw new IllegalArgumentException("Colons/alternate data streams are forbidden in local-first relative paths.");
        }

        String forwardSlash = trimmed.replace('\\', '/');
        String[] segments = forwardSlash.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("Relative path must not contain empty path segments.");
            }
            if (".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Path traversal segments ('.' or '..') are forbidden.");
            }
        }
        return String.join("/", segments);
    }

    /**
     * Resolves a validated relative path strictly inside {@code allowedRootDir}, rejecting symlinks,
     * NTFS junctions/reparse points, non-regular files, and any real-path escape outside the root.
     */
    public Path resolveConfinedRelativeFile(String rawRelativePath) {
        String normalizedRelative = normalizeAndValidateRelativePath(rawRelativePath);
        return resolveConfinedPathInternal(normalizedRelative, null);
    }

    @Override
    public Path resolveDirectReadableFile(StorageKey key) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        String normalizedRelative = extractRelativePathFromStorageKey(key);
        return resolveConfinedPathInternal(normalizedRelative, key);
    }

    @Override
    public boolean preserveOriginalOnClose() {
        return true;
    }

    @Override
    public StoredBinaryObject store(
            StorageKey key,
            InputStream content,
            long sizeBytes,
            MimeType mimeType
    ) {
        throw new UnsupportedOperationException(
                "Local-first source storage ('local-source') is read-only and never writes or copies original files."
        );
    }

    @Override
    public InputStream open(StorageKey key) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        Path targetPath = resolveDirectReadableFile(key);
        try {
            return Files.newInputStream(targetPath, StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            throw new StorageObjectNotFoundException(key, e);
        } catch (IOException | SecurityException e) {
            throw new StorageException("Failed to open local-first source file: " + e.getMessage(), e);
        }
    }

    @Override
    public InputStream openRange(StorageKey key, long startInclusive, long length) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        if (startInclusive < 0) {
            throw new IllegalArgumentException("startInclusive cannot be negative: " + startInclusive);
        }
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive: " + length);
        }
        Path targetPath = resolveDirectReadableFile(key);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(targetPath, StandardOpenOption.READ);
            channel.position(startInclusive);
            return new BoundedInputStream(Channels.newInputStream(channel), length);
        } catch (NoSuchFileException e) {
            closeQuietly(channel);
            throw new StorageObjectNotFoundException(key, e);
        } catch (IOException | SecurityException e) {
            closeQuietly(channel);
            throw new StorageException("Failed to open local-first source range: " + e.getMessage(), e);
        }
    }

    /**
     * Strict owner-safety guarantee: local-first source files belong exclusively to the owner
     * and are NEVER auto-deleted by Media storage lifecycle cleanup.
     */
    @Override
    public void delete(StorageKey key) {
        Objects.requireNonNull(key, "StorageKey cannot be null.");
        log.info("Skipping physical delete for owner-managed local-first source key [{}]; originals are never auto-deleted.",
                key.value());
    }

    /**
     * Lists eligible local video/audio files under the approved local root up to configured depth
     * and entry count bounds, skipping symbolic links and NTFS junctions/reparse points.
     * Returns relative paths ONLY (never absolute host paths).
     */
    public List<LocalSourceFileCandidateDTO> listCandidates(LocalSourceMediaFilter filter) {
        LocalSourceMediaFilter effectiveFilter = filter != null ? filter : LocalSourceMediaFilter.ALL;
        Path realRoot = resolveVerifiedRealRoot();
        List<LocalSourceFileCandidateDTO> results = new ArrayList<>();
        int maxEntries = properties.maxBrowseEntries();

        try {
            Files.walkFileTree(
                    realRoot,
                    EnumSet.noneOf(FileVisitOption.class),
                    properties.maxBrowseDepth(),
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (results.size() >= maxEntries) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (!dir.equals(realRoot)) {
                                if (Files.isSymbolicLink(dir) || isReparseAlias(dir, attrs)) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                                Path realDir;
                                try {
                                    realDir = dir.toRealPath();
                                } catch (IOException e) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                                if (!realDir.startsWith(realRoot)) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (results.size() >= maxEntries) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (attrs == null || !attrs.isRegularFile() || Files.isSymbolicLink(file) || isReparseAlias(file, attrs)) {
                                return FileVisitResult.CONTINUE;
                            }
                            long size = attrs.size();
                            if (size <= 0L || size > properties.maxSourceBytes()) {
                                return FileVisitResult.CONTINUE;
                            }
                            Path realFile;
                            try {
                                realFile = file.toRealPath();
                            } catch (IOException e) {
                                return FileVisitResult.CONTINUE;
                            }
                            if (!realFile.startsWith(realRoot)) {
                                return FileVisitResult.CONTINUE;
                            }

                            String filename = file.getFileName() != null ? file.getFileName().toString() : "";
                            String ext = extractLowerExtension(filename);
                            boolean isVideo = SUPPORTED_VIDEO_EXTENSIONS.contains(ext);
                            boolean isAudio = SUPPORTED_AUDIO_EXTENSIONS.contains(ext);

                            String matchedKind = switch (effectiveFilter) {
                                case VIDEO -> isVideo ? "VIDEO" : null;
                                case AUDIO -> isAudio ? "AUDIO" : null;
                                case ALL -> isVideo ? "VIDEO" : (isAudio ? "AUDIO" : null);
                            };
                            if (matchedKind == null) {
                                return FileVisitResult.CONTINUE;
                            }

                            String relPath = realRoot.relativize(realFile).toString().replace('\\', '/');
                            results.add(new LocalSourceFileCandidateDTO(
                                    relPath,
                                    filename,
                                    size,
                                    matchedKind,
                                    attrs.lastModifiedTime() != null ? attrs.lastModifiedTime().toInstant() : null
                            ));
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    }
            );
        } catch (IOException e) {
            throw new StorageException("Failed listing local-first source candidates: " + e.getMessage(), e);
        }

        results.sort(Comparator.comparing(LocalSourceFileCandidateDTO::relativePath, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(results);
    }

    public static String resolveAudioMimeTypeForFilename(String filename) {
        String ext = extractLowerExtension(filename);
        return switch (ext) {
            case ".m4a", ".mp4" -> "audio/mp4";
            case ".aac" -> "audio/aac";
            case ".mp3" -> "audio/mpeg";
            case ".wav" -> "audio/wav";
            case ".flac" -> "audio/flac";
            case ".ogg" -> "audio/ogg";
            case ".opus" -> "audio/opus";
            default -> throw new IllegalArgumentException("Unsupported local-first audio file extension: " + filename);
        };
    }

    public static boolean isSupportedVideoFilename(String filename) {
        return SUPPORTED_VIDEO_EXTENSIONS.contains(extractLowerExtension(filename));
    }

    public static boolean isSupportedAudioFilename(String filename) {
        return SUPPORTED_AUDIO_EXTENSIONS.contains(extractLowerExtension(filename));
    }

    private Path resolveConfinedPathInternal(String normalizedRelative, StorageKey keyForNotFound) {
        Path realRoot = resolveVerifiedRealRoot();
        Path resolved = realRoot.resolve(normalizedRelative).normalize();
        if (!resolved.startsWith(realRoot)) {
            throw new IllegalArgumentException("Local-first path escapes approved root directory.");
        }

        // Verify every path segment has zero symlinks and zero NTFS junctions/reparse points
        Path current = realRoot;
        Path relative = realRoot.relativize(resolved);
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (keyForNotFound != null) {
                    throw new StorageObjectNotFoundException(keyForNotFound);
                }
                throw new StorageException("Local-first source file does not exist: " + normalizedRelative);
            }
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException(
                        "Symbolic links are forbidden in local-first source path: " + normalizedRelative
                );
            }
            try {
                BasicFileAttributes attrs = Files.readAttributes(
                        current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                );
                if (isReparseAlias(current, attrs)) {
                    throw new IllegalArgumentException(
                            "Junctions or reparse points are forbidden in local-first source path: " + normalizedRelative
                    );
                }
            } catch (IOException e) {
                throw new StorageException("Unable to inspect local-first source path: " + normalizedRelative, e);
            }
        }

        try {
            BasicFileAttributes targetAttrs = Files.readAttributes(
                    resolved, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (!targetAttrs.isRegularFile() || Files.isSymbolicLink(resolved) || isReparseAlias(resolved, targetAttrs)) {
                if (keyForNotFound != null) {
                    throw new StorageObjectNotFoundException(keyForNotFound);
                }
                throw new StorageException("Local-first source path is not a regular file: " + normalizedRelative);
            }
            Path realFile = resolved.toRealPath();
            if (!realFile.startsWith(realRoot)) {
                throw new IllegalArgumentException("Local-first real path escapes approved root directory.");
            }
            if (!Files.isReadable(realFile)) {
                throw new StorageException("Local-first source file is not readable: " + normalizedRelative);
            }
            return realFile;
        } catch (NoSuchFileException e) {
            if (keyForNotFound != null) {
                throw new StorageObjectNotFoundException(keyForNotFound, e);
            }
            throw new StorageException("Local-first source file does not exist: " + normalizedRelative, e);
        } catch (IOException e) {
            throw new StorageException("Failed verifying local-first source file: " + normalizedRelative, e);
        }
    }

    private Path resolveVerifiedRealRoot() {
        Path configured = properties.allowedRootDir();
        if (!Files.exists(configured, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(configured)) {
            throw new StorageException("Approved local-first source root directory is missing or unsafe.");
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(
                    configured, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
            );
            if (!attrs.isDirectory() || isReparseAlias(configured, attrs)) {
                throw new StorageException("Approved local-first source root directory is not a safe directory.");
            }
            return configured.toRealPath();
        } catch (IOException e) {
            throw new StorageException("Unable to resolve approved local-first source root directory: " + e.getMessage(), e);
        }
    }

    private static boolean isReparseAlias(Path path, BasicFileAttributes attrs) {
        if (attrs != null && attrs.isOther()) {
            try {
                Path real = path.toRealPath();
                if (!real.toString().equalsIgnoreCase(path.toAbsolutePath().normalize().toString())) {
                    return true;
                }
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    private static String extractLowerExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0) {
            return "";
        }
        return filename.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Best effort cleanup
            }
        }
    }

    private static final class BoundedInputStream extends InputStream {

        private final InputStream delegate;
        private long remaining;

        private BoundedInputStream(InputStream delegate, long length) {
            this.delegate = delegate;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int value = delegate.read();
            if (value != -1) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                return -1;
            }
            int boundedLength = (int) Math.min((long) length, remaining);
            int bytesRead = delegate.read(buffer, offset, boundedLength);
            if (bytesRead > 0) {
                remaining -= bytesRead;
            }
            return bytesRead;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
