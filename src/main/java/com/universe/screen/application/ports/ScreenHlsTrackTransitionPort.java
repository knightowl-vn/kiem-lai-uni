package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTrackAccessMode;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Screen-owned port delegating non-destructive HLS track storage visibility transitions
 * across the Media boundary without holding DB transactions during R2 I/O.
 */
public interface ScreenHlsTrackTransitionPort {

    TransitionOutcome transitionTrackStorage(
            UUID trackId,
            UUID entryId,
            UUID audioAssetId,
            int sourceVersionNumber,
            ScreenTrackAccessMode targetAccessMode,
            long newRevocationEpoch,
            Instant requestedAt
    );

    default TransitionOutcome transitionTrackStorage(TransitionCommand command) {
        if (command.leaseKeepAlive() != null && !command.leaseKeepAlive().getAsBoolean()) {
            throw new IllegalStateException("Transition lease lost before storage transition.");
        }
        return transitionTrackStorage(
                command.trackId(),
                command.entryId(),
                command.audioAssetId(),
                command.sourceVersionNumber(),
                command.targetAccessMode(),
                command.newRevocationEpoch(),
                command.requestedAt()
        );
    }

    boolean isVisibilityTransitionsEnabled();

    boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber);

    boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber);

    boolean hasAnyPublicPackageExposure(UUID audioAssetId);

    OptionalPackageSummary findReadyPackage(
            UUID audioAssetId,
            int sourceVersionNumber,
            String storageDestination
    );

    boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt);

    void ensurePrivateTrackRevocationInitialized(
            UUID trackId,
            UUID entryId,
            long revocationEpoch,
            Instant now
    );

    record TransitionCommand(
            UUID trackId,
            UUID entryId,
            UUID audioAssetId,
            int sourceVersionNumber,
            ScreenTrackAccessMode targetAccessMode,
            long newRevocationEpoch,
            Instant requestedAt,
            String idempotencyKey,
            UUID expectedSourcePackageId,
            boolean deferSourceSupersession,
            boolean trackPublishedPublic,
            BooleanSupplier leaseKeepAlive
    ) {
        public TransitionCommand(
                UUID trackId,
                UUID entryId,
                UUID audioAssetId,
                int sourceVersionNumber,
                ScreenTrackAccessMode targetAccessMode,
                long newRevocationEpoch,
                Instant requestedAt,
                String idempotencyKey,
                UUID expectedSourcePackageId,
                boolean deferSourceSupersession,
                boolean trackPublishedPublic
        ) {
            this(
                    trackId, entryId, audioAssetId, sourceVersionNumber, targetAccessMode,
                    newRevocationEpoch, requestedAt, idempotencyKey, expectedSourcePackageId,
                    deferSourceSupersession, trackPublishedPublic, null
            );
        }
    }

    record OptionalPackageSummary(
            UUID packageId,
            UUID packageUuid,
            UUID assetId,
            int sourceVersionNumber,
            String storageDestination,
            String status,
            UUID videoTargetPackageId
    ) {
        public OptionalPackageSummary(
                UUID packageId,
                UUID packageUuid,
                String storageDestination,
                UUID videoTargetPackageId
        ) {
            this(packageId, packageUuid, null, 0, storageDestination, "READY", videoTargetPackageId);
        }
    }

    record TransitionOutcome(
            boolean storageTransitioned,
            String transitionStatus,
            String resolvedDestination,
            UUID activePackageUuid,
            UUID sourcePackageId,
            String activeBasePrefix,
            boolean readyPackageVerified,
            boolean priorPublicUrlsRemainAccessible,
            boolean revocationOutboxEnqueued,
            String errorCode,
            String note
    ) {
        public TransitionOutcome(
                boolean storageTransitioned,
                String resolvedDestination,
                UUID activePackageUuid,
                String activeBasePrefix,
                boolean revocationOutboxEnqueued,
                String note
        ) {
            this(
                    storageTransitioned,
                    storageTransitioned ? "COMPLETED" : "NO_OP",
                    resolvedDestination,
                    activePackageUuid,
                    null,
                    activeBasePrefix,
                    activePackageUuid != null,
                    "PUBLIC_HLS".equals(resolvedDestination),
                    revocationOutboxEnqueued,
                    null,
                    note
            );
        }
    }
}
