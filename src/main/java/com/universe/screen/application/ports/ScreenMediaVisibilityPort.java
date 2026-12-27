package com.universe.screen.application.ports;

import com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO;

import java.util.UUID;

/**
 * Screen-owned outbound port for managing Media asset visibility lifecycle.
 *
 * <p>Enforces bounded-context separation between Screen business publication logic
 * and Media digital asset storage/delivery contracts.
 */
public interface ScreenMediaVisibilityPort {

    /**
     * Atomically locks and validates an active video media asset for update.
     *
     * <p>Acquires an exclusive row lock (FOR UPDATE) within the active ambient transaction.
     * Enforces that the asset exists, is ACTIVE, is type VIDEO, and has canonical video/mp4 MIME.
     *
     * @param videoMediaAssetId UUID of the video media asset
     */
    void lockAndValidateActiveVideoAsset(UUID videoMediaAssetId);

    /**
     * Atomically locks an active VIDEO asset (T1 FOR UPDATE) and returns its authoritative
     * current version number.
     */
    default int lockAndValidateActiveVideoAssetReturningVersion(UUID videoMediaAssetId) {
        lockAndValidateActiveVideoAsset(videoMediaAssetId);
        return 1;
    }

    /**
     * Atomically locks an active AUDIO asset (T1 FOR UPDATE) and returns its authoritative
     * current version number.
     */
    default int lockAndValidateActiveAudioAssetReturningVersion(UUID audioMediaAssetId) {
        return 1;
    }

    /**
     * Atomically locks a DOCUMENT subtitle asset (T1 FOR UPDATE) for AUD-26 visibility sync.
     */
    default void lockSubtitleMediaAsset(UUID subtitleMediaAssetId) {
        // default no-op for legacy stubs
    }

    /**
     * Reconciles a Screen WebVTT subtitle MediaAsset visibility directly (AUD-26).
     */
    default void changeSubtitleMediaVisibility(UUID subtitleMediaAssetId, boolean publicVisible) {
        // default no-op for legacy stubs
    }

    /**
     * Atomically locks and inspects a video media asset for update.
     *
     * <p>Acquires an exclusive row lock (FOR UPDATE) within the active ambient transaction.
     * Returns the authoritative lifecycle status (ACTIVE, DELETED, ARCHIVED).
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @return inspection result containing authoritative lifecycle status
     */
    ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID videoMediaAssetId);

    /**
     * Authoritatively verifies that the video media asset originates from a completed Screen upload session
     * with valid consumer context ("screen") and target entity type ("SCREEN_ENTRY").
     *
     * <p>Fails closed if the asset has foreign provenance (e.g. uploaded by novel or identity),
     * has no completed upload session, or has an invalid target binding.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @param expectedEntryId optional expected ScreenEntry UUID target binding
     */
    void validateVideoProvenance(UUID videoMediaAssetId, UUID expectedEntryId);

    /**
     * Pre-locks active packaging jobs (T2) for {@code videoMediaAssetId} strictly AFTER T1 MediaAsset
     * lock and BEFORE T3/T4 Screen locks to preserve Global Lock Order.
     */
    default void preLockPackagingJobsForVideoAsset(UUID videoMediaAssetId) {
        // default no-op for legacy stubs
    }

    /**
     * Cancels active PENDING/LEASED packaging jobs and abandons in-flight PROCESSING packages for
     * {@code videoMediaAssetId} inside the active transaction without disturbing healthy READY packages
     * or unrelated episodes.
     */
    default void cancelActivePackagingJobsForVideoAsset(UUID videoMediaAssetId, String reason) {
        // default no-op for legacy stubs
    }

    /**
     * Reconciles the access visibility level of an active video media asset to PUBLIC,
     * validating target-bound provenance and authorized reuse for the given ScreenEntry target.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @param targetEntryId UUID of the target ScreenEntry receiving public playback
     */
    void makeVideoPublic(UUID videoMediaAssetId, UUID targetEntryId);

    /**
     * Reconciles the access visibility level of an active video media asset to PUBLIC.
     *
     * @param videoMediaAssetId UUID of the video media asset
     */
    default void makeVideoPublic(UUID videoMediaAssetId) {
        makeVideoPublic(videoMediaAssetId, null);
    }

    /**
     * Reconciles the access visibility level of an active video media asset to PRIVATE,
     * validating target-bound provenance if targetEntryId is provided.
     *
     * @param videoMediaAssetId UUID of the video media asset
     * @param targetEntryId optional UUID of the ScreenEntry target being unattached or archived
     */
    void makeVideoPrivate(UUID videoMediaAssetId, UUID targetEntryId);

    /**
     * Returns {@code true} when the given video media asset is a Local-First (HLS-only) source
     * residing solely on the owner's workstation ({@code storage_provider_id = local-source})
     * that must NEVER be exposed publicly via cloud MP4 URLs.
     */
    default boolean isLocalFirstHlsOnlyVideo(UUID videoMediaAssetId) {
        return false;
    }

    /**
     * Reconciles the access visibility level of an active video media asset to PRIVATE.
     *
     * @param videoMediaAssetId UUID of the video media asset
     */
    default void makeVideoPrivate(UUID videoMediaAssetId) {
        makeVideoPrivate(videoMediaAssetId, null);
    }
}
