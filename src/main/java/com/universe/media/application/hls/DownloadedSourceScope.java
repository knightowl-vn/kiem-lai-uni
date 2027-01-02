package com.universe.media.application.hls;

import com.universe.media.domain.ContentHash;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Optional;

/**
 * Explicit caller-owned lifecycle scope retaining a locally downloaded and SHA-256-verified
 * source MP4 file until the future packaging caller closes it (MS-08 HLS2B3A1).
 *
 * <p>Implementations must:
 * <ul>
 *   <li>Expose {@link #sourceFile()} only while the scope remains open.</li>
 *   <li>Delete only its isolated temporary source file on {@link #close()}.</li>
 *   <li>Support idempotent repeated {@link #close()} calls without failing.</li>
 * </ul>
 */
public interface DownloadedSourceScope extends AutoCloseable {

    /**
     * Cryptographically verified physical file evidence captured within a single packaging attempt
     * so embedded audio tracks referencing the exact same unchanged local MP4 can avoid re-hashing
     * multi-GB files without trusting filename/size/mtime alone (DEF-11).
     */
    record VerifiedPhysicalFileEvidence(
            Path realPath,
            Object fileKey,
            FileTime lastModifiedTime,
            long verifiedSizeBytes,
            ContentHash verifiedSha256,
            boolean immutableManagedUpload
    ) {
    }

    /**
     * Returns the verified local temporary source MP4 file path while this scope is open.
     *
     * @throws IllegalStateException if this scope has already been closed
     */
    Path sourceFile();

    MediaVideoSourceSnapshot snapshot();

    ContentHash verifiedSha256();

    long verifiedSizeBytes();

    boolean isClosed();

    default Optional<VerifiedPhysicalFileEvidence> physicalFileEvidence() {
        return Optional.empty();
    }

    /**
     * Returns {@code true} when this scope reads directly from an externally hosted local-first
     * file (zero-copy) that requires post-encode identity and SHA-256 stability re-verification
     * before remote artifact upload and fenced READY publication (LF-02).
     */
    default boolean requiresPostEncodeStabilityCheck() {
        return false;
    }

    /**
     * Re-verifies source confinement, file identity, exact size, and SHA-256 content integrity
     * strictly outside any database transaction. No-op for worker-owned isolated temp files.
     */
    default void verifySourceUnchanged() {
    }

    @Override
    void close() throws IOException;
}
