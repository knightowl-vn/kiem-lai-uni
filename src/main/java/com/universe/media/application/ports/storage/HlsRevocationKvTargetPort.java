package com.universe.media.application.ports.storage;

import java.time.Instant;

/**
 * Port abstracting monotonic revocation epoch synchronization to the edge KV store
 * used by the private HLS audio Worker. Offline implementations may use an in-memory store;
 * live Cloudflare KV deployment remains an owner-provisioned runtime integration.
 */
public interface HlsRevocationKvTargetPort {

    /**
     * Publishes an initialized revocation floor for {@code scopeKey} only if it is
     * strictly monotonic (ignoring stale/reordered updates with a lower sequence or epoch).
     */
    void upsertRevocationFloorIfNewer(
            String scopeKey,
            long scopeSequence,
            long revokedBeforeEpoch,
            Instant updatedAt
    );
}
