package com.universe.media.application.ports.storage;

import com.universe.media.domain.StorageKey;

import java.nio.file.Path;

/**
 * Capability interface implemented by read-only local-first source storage providers so
 * {@code MediaVideoSourceDownloader} can verify exact size and SHA-256 directly against the
 * owner's confined local file without copying multi-GB media into temporary staging directories
 * and without ever deleting the owner's original file on scope close.
 */
public interface DirectLocalSourceFileResolver {

    /**
     * Resolves and verifies that the target storage key maps to an existing, readable,
     * non-symlinked, non-junction regular file confined inside the approved local-first root.
     */
    Path resolveDirectReadableFile(StorageKey key);

    /**
     * Returns {@code true} when the resolved file is owned by the workstation operator and must
     * NEVER be mutated or deleted when packaging scopes close.
     */
    boolean preserveOriginalOnClose();
}
