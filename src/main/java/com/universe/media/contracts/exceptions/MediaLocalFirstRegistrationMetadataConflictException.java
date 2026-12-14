package com.universe.media.contracts.exceptions;

import java.util.UUID;

/**
 * Thrown fail-closed when an idempotent caller-supplied-UUID Local-First registration encounters
 * an already-existing {@code MediaAsset} whose authoritative metadata does not match the expected
 * media type, visibility, client tag, provider, storage key, size, MIME type, or SHA-256 hash.
 */
public class MediaLocalFirstRegistrationMetadataConflictException extends RuntimeException {

    private final UUID assetId;

    public MediaLocalFirstRegistrationMetadataConflictException(UUID assetId, String message) {
        super(message);
        this.assetId = assetId;
    }

    public UUID getAssetId() {
        return assetId;
    }
}
