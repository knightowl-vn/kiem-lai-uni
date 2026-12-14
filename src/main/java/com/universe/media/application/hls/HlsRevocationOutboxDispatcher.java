package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.RevocationOutboxRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Passive, bounded, order-preserving dispatcher synchronizing revocation outbox floors
 * from durable storage to the edge KV store target using microsecond-canonicalized leases
 * and monotonic claim versions.
 */
@Service
@ConditionalOnProperty(prefix = "media.hls.hybrid.revocation-sync", name = "enabled", havingValue = "true")
public class HlsRevocationOutboxDispatcher {

    public static final int DEFAULT_MAX_BATCH_SIZE = 20;
    public static final int DEFAULT_MAX_ATTEMPTS = 10;
    private static final long BASE_RETRY_BACKOFF_SECONDS = 30L;
    private static final long MAX_RETRY_BACKOFF_SECONDS = 900L;
    private static final Duration DISPATCH_CLAIM_LEASE = Duration.ofSeconds(30);

    private final MediaHlsTrackPackagePort trackPackagePort;
    private final HlsRevocationKvTargetPort kvTargetPort;
    private final int maxAttempts;

    @Autowired
    public HlsRevocationOutboxDispatcher(
            MediaHlsTrackPackagePort trackPackagePort,
            ObjectProvider<HlsRevocationKvTargetPort> kvTargetPortProvider
    ) {
        this(
                trackPackagePort,
                kvTargetPortProvider != null ? kvTargetPortProvider.getIfAvailable() : null,
                DEFAULT_MAX_ATTEMPTS
        );
    }

    public HlsRevocationOutboxDispatcher(
            MediaHlsTrackPackagePort trackPackagePort,
            HlsRevocationKvTargetPort kvTargetPort,
            int maxAttempts
    ) {
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.kvTargetPort = kvTargetPort;
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1.");
        }
        this.maxAttempts = maxAttempts;
    }

    public DispatchBatchResult dispatchDueBatch(int maxBatchSize, Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (kvTargetPort == null) {
            throw new IllegalStateException("Cannot dispatch revocation outbox: HlsRevocationKvTargetPort is not configured.");
        }
        Instant nowMicros = now.truncatedTo(ChronoUnit.MICROS);
        int boundedLimit = Math.max(1, Math.min(maxBatchSize, 100));
        List<RevocationOutboxRecord> dueEvents = trackPackagePort.findDuePendingOutboxEvents(nowMicros, boundedLimit);

        int acknowledged = 0;
        int retried = 0;
        int failedTerminal = 0;
        int skippedOrderingHold = 0;
        Set<String> blockedScopes = new HashSet<>();

        for (RevocationOutboxRecord event : dueEvents) {
            if (blockedScopes.contains(event.scopeKey())
                    || trackPackagePort.hasUnacknowledgedOlderOutboxEvent(event.scopeKey(), event.scopeSequence())) {
                blockedScopes.add(event.scopeKey());
                skippedOrderingHold++;
                continue;
            }
            var claim = trackPackagePort.tryClaimOutboxEventForDispatch(
                    event.eventId(),
                    nowMicros,
                    nowMicros.plus(DISPATCH_CLAIM_LEASE)
            );
            if (claim.status() != MediaHlsTrackPackagePort.DispatchClaimStatus.CLAIMED || claim.claimedRecord() == null) {
                blockedScopes.add(event.scopeKey());
                continue;
            }
            RevocationOutboxRecord activeEvent = claim.claimedRecord();
            Instant claimedLeaseUntil = activeEvent.nextAttemptAt();
            long claimedVersion = activeEvent.claimVersion();
            boolean kvWriteSucceeded = false;
            try {
                kvTargetPort.upsertRevocationFloorIfNewer(
                        activeEvent.scopeKey(),
                        activeEvent.scopeSequence(),
                        activeEvent.revokedBeforeEpoch(),
                        nowMicros
                );
                kvWriteSucceeded = true;
                boolean acked = trackPackagePort.markOutboxAcknowledgedIfClaimHeld(
                        activeEvent.eventId(),
                        claimedLeaseUntil,
                        claimedVersion,
                        nowMicros
                );
                if (acked) {
                    acknowledged++;
                } else {
                    blockedScopes.add(activeEvent.scopeKey());
                }
            } catch (RuntimeException ex) {
                blockedScopes.add(activeEvent.scopeKey());
                int nextAttempts = activeEvent.attemptCount() + 1;
                boolean terminal = nextAttempts >= maxAttempts;
                Duration backoff = computeBackoff(nextAttempts);
                boolean updated = false;
                try {
                    updated = trackPackagePort.markOutboxRetryOrFailedIfClaimHeld(
                            activeEvent.eventId(),
                            claimedLeaseUntil,
                            claimedVersion,
                            nextAttempts,
                            kvWriteSucceeded ? nowMicros.plusSeconds(5) : nowMicros.plus(backoff),
                            terminal,
                            ex.getMessage(),
                            nowMicros
                    );
                } catch (RuntimeException ignored) {
                    // Claim lease or existing backoff leaves event PENDING for idempotent retry
                }
                if (updated || !kvWriteSucceeded) {
                    if (terminal) {
                        failedTerminal++;
                    } else {
                        retried++;
                    }
                } else {
                    retried++;
                }
            }
        }
        return new DispatchBatchResult(dueEvents.size(), acknowledged, retried, failedTerminal, skippedOrderingHold);
    }

    private static Duration computeBackoff(int attemptCount) {
        int shift = Math.max(0, Math.min(attemptCount - 1, 10));
        long secs = Math.min(MAX_RETRY_BACKOFF_SECONDS, BASE_RETRY_BACKOFF_SECONDS << shift);
        return Duration.ofSeconds(secs);
    }

    public record DispatchBatchResult(
            int fetchedCount,
            int acknowledgedCount,
            int scheduledRetryCount,
            int terminalFailedCount,
            int heldForOrderingCount
    ) {
    }
}
