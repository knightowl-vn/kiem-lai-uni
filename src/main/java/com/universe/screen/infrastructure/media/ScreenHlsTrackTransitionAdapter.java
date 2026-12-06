package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.HlsTrackTransitionRequestDTO;
import com.universe.media.contracts.dto.HlsTrackTransitionResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridTrackContract;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.domain.ScreenTrackAccessMode;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Component
public class ScreenHlsTrackTransitionAdapter implements ScreenHlsTrackTransitionPort {

    private final MediaHlsHybridTrackContract hybridTrackContract;

    public ScreenHlsTrackTransitionAdapter(MediaHlsHybridTrackContract hybridTrackContract) {
        this.hybridTrackContract = Objects.requireNonNull(hybridTrackContract, "hybridTrackContract cannot be null.");
    }

    @Override
    public TransitionOutcome transitionTrackStorage(
            UUID trackId,
            UUID entryId,
            UUID audioAssetId,
            int sourceVersionNumber,
            ScreenTrackAccessMode targetAccessMode,
            long newRevocationEpoch,
            Instant requestedAt
    ) {
        return transitionTrackStorage(new TransitionCommand(
                trackId,
                entryId,
                audioAssetId,
                sourceVersionNumber,
                targetAccessMode,
                newRevocationEpoch,
                requestedAt,
                null,
                null,
                false,
                false,
                null
        ));
    }

    @Override
    public TransitionOutcome transitionTrackStorage(TransitionCommand command) {
        Objects.requireNonNull(command, "command cannot be null.");
        Objects.requireNonNull(command.targetAccessMode(), "targetAccessMode cannot be null.");
        HlsTrackTransitionRequestDTO requestDto = new HlsTrackTransitionRequestDTO(
                command.trackId(),
                command.entryId(),
                command.audioAssetId(),
                command.sourceVersionNumber(),
                command.targetAccessMode().name(),
                command.newRevocationEpoch(),
                command.requestedAt(),
                command.idempotencyKey(),
                command.expectedSourcePackageId(),
                command.deferSourceSupersession(),
                command.trackPublishedPublic()
        );
        HlsTrackTransitionResultDTO result = command.leaseKeepAlive() != null
                ? hybridTrackContract.transitionAudioTrackVisibility(requestDto, command.leaseKeepAlive())
                : hybridTrackContract.transitionAudioTrackVisibility(requestDto);
        return new TransitionOutcome(
                result.transitioned(),
                result.transitionStatus(),
                result.resolvedDestination(),
                result.activePackageUuid(),
                result.sourcePackageId(),
                result.activeBasePrefix(),
                result.readyPackageVerified(),
                result.priorPublicUrlsRemainAccessible(),
                result.revocationOutboxEnqueued(),
                result.errorCode(),
                result.note()
        );
    }

    @Override
    public boolean isVisibilityTransitionsEnabled() {
        return hybridTrackContract.isVisibilityTransitionsEnabled();
    }

    @Override
    public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber) {
        return hybridTrackContract.hasVerifiedAtomicPublicPublicationBoundary(audioAssetId, sourceVersionNumber);
    }

    @Override
    public boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber) {
        return hybridTrackContract.hasVerifiedPublicArtifactRetirement(audioAssetId, sourceVersionNumber);
    }

    @Override
    public boolean hasAnyPublicPackageExposure(UUID audioAssetId) {
        return hybridTrackContract.hasAnyPublicPackageExposure(audioAssetId);
    }

    @Override
    public OptionalPackageSummary findReadyPackage(
            UUID audioAssetId,
            int sourceVersionNumber,
            String storageDestination
    ) {
        return hybridTrackContract.findLatestReadyTrackPackage(
                audioAssetId,
                sourceVersionNumber,
                "AUDIO_ONLY",
                storageDestination
        ).map(dto -> new OptionalPackageSummary(
                dto.packageId(),
                dto.packageUuid(),
                dto.assetId(),
                dto.sourceVersionNumber(),
                dto.storageDestination(),
                dto.status(),
                null
        )).orElse(null);
    }

    @Override
    public boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt) {
        return hybridTrackContract.finalizeSourcePackageSupersession(sourcePackageId, supersededAt);
    }

    @Override
    public void ensurePrivateTrackRevocationInitialized(
            UUID trackId,
            UUID entryId,
            long revocationEpoch,
            Instant now
    ) {
        try {
            hybridTrackContract.ensurePrivateTrackRevocationInitialized(trackId, entryId, revocationEpoch, now);
        } catch (RuntimeException ex) {
            if (isRetryableRevocationOutboxConflict(ex)) {
                throw new ScreenTrackConcurrentModificationException(
                        trackId,
                        "Concurrent revocation outbox conflict while initializing private track revocation.",
                        ex
                );
            }
            throw ex;
        }
    }

    private static boolean isRetryableRevocationOutboxConflict(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof ConcurrencyFailureException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == 1213 || code == 1205) {
                    return true;
                }
                if (code == 1062 && isOutboxUniqueConstraintMessage(sqlEx.getMessage())) {
                    return true;
                }
            }
            if (cursor instanceof DataIntegrityViolationException && isOutboxUniqueConstraintMessage(cursor.getMessage())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isOutboxUniqueConstraintMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("uq_hls_track_rev_scope_seq") || lower.contains("uq_hls_track_rev_idemp");
    }
}
