package com.universe.media.contracts.interfaces;

import java.util.List;
import java.util.UUID;

/**
 * Consumer callback contract implemented by Screen (in {@code screen.infrastructure.media})
 * so Media's background intake processor can bind a verified MP4 source to its authorized
 * consumer target and enqueue the canonical HLS packaging job without Media depending on Screen.
 */
public interface MediaSourceIntakeConsumerBindingPort {

    record VerifiedSourceBindingRequest(
            UUID intakeId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String sourceRelativePath,
            String originalFilename,
            long sizeBytes,
            String verifiedSha256,
            String targetStorageRootId,
            List<String> requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            UUID preRegisteredVideoAssetId,
            UUID preRegisteredEmbeddedAudioAssetId,
            Long probedDurationSeconds,
            UUID preallocatedPackagingJobId,
            String sourceAction
    ) {
        public VerifiedSourceBindingRequest(
                UUID intakeId,
                String idempotencyKey,
                String actorPrincipal,
                String consumerModule,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String sourceRelativePath,
                String originalFilename,
                long sizeBytes,
                String verifiedSha256,
                String targetStorageRootId,
                List<String> requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement,
                UUID preRegisteredVideoAssetId,
                UUID preRegisteredEmbeddedAudioAssetId,
                Long probedDurationSeconds,
                UUID preallocatedPackagingJobId
        ) {
            this(
                    intakeId, idempotencyKey, actorPrincipal, consumerModule,
                    consumerTitleId, consumerTargetId, sourceRelativePath, originalFilename,
                    sizeBytes, verifiedSha256, targetStorageRootId, requestedRenditions,
                    encodingProfile, confirmStagedReplacement, preRegisteredVideoAssetId,
                    preRegisteredEmbeddedAudioAssetId, probedDurationSeconds, preallocatedPackagingJobId, null
            );
        }

        public VerifiedSourceBindingRequest(
                UUID intakeId,
                String idempotencyKey,
                String actorPrincipal,
                String consumerModule,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String sourceRelativePath,
                String originalFilename,
                long sizeBytes,
                String verifiedSha256,
                String targetStorageRootId,
                List<String> requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement,
                UUID preRegisteredVideoAssetId,
                UUID preRegisteredEmbeddedAudioAssetId,
                Long probedDurationSeconds
        ) {
            this(
                    intakeId, idempotencyKey, actorPrincipal, consumerModule,
                    consumerTitleId, consumerTargetId, sourceRelativePath, originalFilename,
                    sizeBytes, verifiedSha256, targetStorageRootId, requestedRenditions,
                    encodingProfile, confirmStagedReplacement, preRegisteredVideoAssetId,
                    preRegisteredEmbeddedAudioAssetId, probedDurationSeconds, null, null
            );
        }

        public VerifiedSourceBindingRequest(
                UUID intakeId,
                String idempotencyKey,
                String actorPrincipal,
                String consumerModule,
                UUID consumerTitleId,
                UUID consumerTargetId,
                String sourceRelativePath,
                String originalFilename,
                long sizeBytes,
                String verifiedSha256,
                String targetStorageRootId,
                List<String> requestedRenditions,
                String encodingProfile,
                boolean confirmStagedReplacement
        ) {
            this(
                    intakeId, idempotencyKey, actorPrincipal, consumerModule,
                    consumerTitleId, consumerTargetId, sourceRelativePath, originalFilename,
                    sizeBytes, verifiedSha256, targetStorageRootId, requestedRenditions,
                    encodingProfile, confirmStagedReplacement, null, null, null, null, null
            );
        }
    }

    enum PrecheckDecision {
        PROCEED_NEW_ASSET_REGISTRATION,
        RELOCATE_EXISTING_SAME_SOURCE,
        PROCEED_REPLACEMENT_WITHOUT_PREREGISTRATION,
        REJECT_PERMANENT
    }

    record BindingPrecheckResult(
            PrecheckDecision decision,
            UUID existingVideoAssetId,
            UUID existingEmbeddedAudioAssetId,
            String errorCode,
            String message
    ) {
        public static BindingPrecheckResult proceedNewAsset() {
            return new BindingPrecheckResult(PrecheckDecision.PROCEED_NEW_ASSET_REGISTRATION, null, null, null, null);
        }

        public static BindingPrecheckResult relocateSameSource(UUID existingVideoAssetId, UUID existingEmbeddedAudioAssetId) {
            return new BindingPrecheckResult(PrecheckDecision.RELOCATE_EXISTING_SAME_SOURCE, existingVideoAssetId, existingEmbeddedAudioAssetId, null, null);
        }

        public static BindingPrecheckResult proceedReplacement() {
            return new BindingPrecheckResult(PrecheckDecision.PROCEED_REPLACEMENT_WITHOUT_PREREGISTRATION, null, null, null, null);
        }

        public static BindingPrecheckResult rejectPermanent(String errorCode, String message) {
            return new BindingPrecheckResult(PrecheckDecision.REJECT_PERMANENT, null, null, errorCode, message);
        }
    }

    record VerifiedSourceBindingResult(
            UUID mediaAssetId,
            UUID mediaAssetVersionId,
            UUID packagingJobId,
            boolean alreadyQueued
    ) {
    }

    boolean supportsConsumerModule(String consumerModule);

    /**
     * Pre-registration conflict &amp; relocation check executed BEFORE Media creates any new
     * {@code media_assets} rows (DEF-01 / DEF-02: prevents orphan asset creation on rejected binds
     * and skips asset creation entirely for verified same-source relocations).
     */
    default BindingPrecheckResult precheckVerifiedSourceBinding(VerifiedSourceBindingRequest request) {
        return BindingPrecheckResult.proceedNewAsset();
    }

    /**
     * Returns {@code true} when {@link #bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest)}
     * performs strictly DB-only mutations that join an enclosing Media transaction without running
     * FFprobe, full-file hashing, filesystem copying, R2 I/O, or {@code REQUIRES_NEW} commits.
     */
    default boolean supportsAtomicEnclosingTransaction(VerifiedSourceBindingRequest request) {
        return false;
    }

    VerifiedSourceBindingResult bindVerifiedSourceAndEnqueuePackaging(VerifiedSourceBindingRequest request);
}
