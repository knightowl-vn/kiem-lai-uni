package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.dto.AllocateUploadSessionRequestDTO;
import com.universe.media.contracts.dto.ChangeMediaVisibilityRequestDTO;
import com.universe.media.contracts.dto.ClaimCompletionIntentRequestDTO;
import com.universe.media.contracts.dto.CompleteMultipartUploadRequestDTO;
import com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery;
import com.universe.media.contracts.dto.GenerateImageVariantRequestDTO;
import com.universe.media.contracts.dto.MediaAssetCandidateDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetCurrentMetadataDTO;
import com.universe.media.contracts.dto.MediaAssetInspectionDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetStreamDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaUploadSessionPageDTO;
import com.universe.media.contracts.dto.MediaUploadSessionResponseDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionConditionalResponseDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionResponseDTO;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Public Contract interface of the Media Module.
 *
 * Exposes core digital asset operations to consumer modules (e.g. Novel, Wiki, Identity, Narration)
 * without leaking Media Application internals, persistence, or vendor storage abstractions.
 */
public interface MediaContract extends MediaStreamingContract {

    /**
     * Uploads a new media asset binary and registers its initial metadata.
     *
     * <p><strong>Stream Ownership:</strong> The caller retains ownership of the request
     * {@link java.io.InputStream}. The Media module reads from the stream to store and hash the binary
     * but does not close it. The caller is responsible for closing the stream after execution.
     *
     * @param request upload request
     * @return upload response containing the new asset ID
     */
    UploadMediaAssetResponseDTO uploadAsset(
            UploadMediaAssetRequestDTO request
    );

    /**
     * Uploads a new binary version for an existing media asset.
     *
     * <p><strong>Stream Ownership:</strong> The caller retains ownership of the request
     * {@link java.io.InputStream}. The Media module reads from the stream to store and hash the binary
     * but does not close it. The caller is responsible for closing the stream after execution.
     *
     * @param request upload version request
     * @return upload version response containing the asset ID and newly registered version number
     */
    UploadMediaAssetVersionResponseDTO uploadVersion(
            UploadMediaAssetVersionRequestDTO request
    );

    /**
     * Conditionally uploads a new binary version for an existing media asset only if the uploaded
     * binary's SHA-256 digest differs from the current authoritative version's content hash (MS-05G9).
     *
     * <p>If the uploaded binary is identical to the current authoritative version, no new version
     * is created, no storage write occurs, and {@link com.universe.media.contracts.dto.MediaVersionUploadOutcome#UNCHANGED}
     * is returned. If the binary differs, a new immutable version is stored and persisted, returning
     * {@link com.universe.media.contracts.dto.MediaVersionUploadOutcome#VERSION_CREATED}.
     *
     * <p><strong>Stream Ownership:</strong> The caller retains ownership of the request
     * {@link java.io.InputStream}. The caller is responsible for closing the stream after execution.
     *
     * @param request upload version request
     * @return conditional response containing the asset ID, version number, and outcome
     */
    UploadMediaAssetVersionConditionalResponseDTO uploadVersionIfContentChanged(
            UploadMediaAssetVersionRequestDTO request
    );

    /**
     * Synchronously generates an image variant for the current version of an existing image asset.
     *
     * @param request variant generation request
     */
    void generateImageVariant(
            GenerateImageVariantRequestDTO request
    );

    /**
     * Retrieves the asset summary and its current version metadata.
     *
     * @param assetId ID of the media asset
     * @return Optional containing the asset detail if present, empty otherwise
     */
    Optional<MediaAssetDetailDTO> getAssetDetail(
            UUID assetId
    );

    /**
     * Retrieves lightweight asset metadata after resolving its declared current version.
     *
     * @param assetId ID of the media asset
     * @return Optional containing current metadata if the asset is present, empty otherwise
     */
    Optional<MediaAssetCurrentMetadataDTO> getAssetCurrentMetadata(
            UUID assetId
    );

    /**
     * Consumer-neutral batch playback metadata DTO omitting storage provider IDs, keys, buckets,
     * and public URLs while supporting 1-SQL batch resolution for public read paths (AUD-16B / CP03-R3).
     */
    record MediaAssetCurrentPlaybackMetadataDTO(
            UUID id,
            MediaTypeDTO mediaType,
            MediaAssetStatusDTO status,
            MediaVisibilityDTO visibility,
            int currentVersionNumber,
            String currentVersionMimeType,
            boolean localFirstSource
    ) {
    }

    /**
     * Indicates whether this {@link MediaContract} implementation supports single-query batch
     * current playback metadata lookup via {@link #getAssetsCurrentPlaybackMetadata(Collection)}.
     */
    default boolean supportsBatchCurrentMetadataLookup() {
        return false;
    }

    default Map<UUID, MediaAssetCurrentPlaybackMetadataDTO> getAssetsCurrentPlaybackMetadata(
            Collection<UUID> assetIds
    ) {
        return Collections.emptyMap();
    }

    /**
     * Retrieves immutable provenance for the current binary version of a non-deleted media asset.
     *
     * @param assetId ID of the media asset
     * @return Optional containing the current version snapshot if present, empty otherwise
     */
    Optional<MediaAssetVersionSnapshotDTO> getCurrentVersionSnapshot(
            UUID assetId
    );

    /**
     * Opens the exact immutable binary version identified by asset ID, version number, and content hash.
     *
     * <p><strong>Stream Ownership:</strong> The caller owns and must close the returned
     * {@link java.io.InputStream}.
     *
     * @param reference exact immutable version reference
     * @return content stream and metadata for the referenced version
     */
    MediaAssetVersionContentDTO openVersionContent(
            MediaAssetVersionReferenceDTO reference
    );

    /**
     * Mutates the access visibility level of an asset (PUBLIC, PRIVATE, RESTRICTED).
     *
     * @param request change visibility request
     */
    void changeVisibility(
            ChangeMediaVisibilityRequestDTO request
    );

    /**
     * Transitions an active asset to ARCHIVED state.
     *
     * @param assetId ID of the media asset
     */
    void archive(
            UUID assetId
    );

    /**
     * Restores an archived asset back to ACTIVE state.
     *
     * @param assetId ID of the media asset
     */
    void restore(
            UUID assetId
    );

    /**
     * Transitions an asset to terminal DELETED state.
     *
     * @param assetId ID of the media asset
     */
    void delete(
            UUID assetId
    );

    /**
     * Assigns an opaque client tag to an existing media asset if currently absent (null).
     *
     * <p>If the asset already has the identical tag, the operation is an idempotent noop.
     * If the asset already has a different non-null tag, a {@link com.universe.media.domain.ClientTagConflictException} is thrown.
     *
     * @param assetId ID of the media asset
     * @param clientTag the opaque client tag to assign
     */
    void assignClientTagIfAbsent(
            UUID assetId,
            String clientTag
    );

    /**
     * Discovers active media assets matching an opaque client tag using starvation-safe keyset pagination.
     *
     * @param query keyset query parameters
     * @return bounded list of active asset candidates ordered by (created_at ASC, id ASC)
     */
    List<MediaAssetCandidateDTO> findActiveAssetsByClientTagKeyset(
            FindActiveMediaAssetsKeysetQuery query
    );

    /**
     * Allocates a durable multipart upload session.
     *
     * @param request upload session allocation request
     * @return session response DTO
     */
    default MediaUploadSessionResponseDTO allocateUploadSession(
            AllocateUploadSessionRequestDTO request
    ) {
        throw new UnsupportedOperationException("allocateUploadSession is not supported by this MediaContract implementation.");
    }

    /**
     * Initiates a multipart upload on the storage provider and transitions session to INITIATED.
     *
     * @param sessionId upload session ID
     * @param requestingPrincipalId requesting actor principal ID
     * @return session response DTO
     */
    default MediaUploadSessionResponseDTO initiateUploadSession(
            UUID sessionId,
            String requestingPrincipalId
    ) {
        throw new UnsupportedOperationException("initiateUploadSession is not supported by this MediaContract implementation.");
    }

    /**
     * Generates a short-lived presigned PUT upload URL for an individual part.
     *
     * @param sessionId upload session ID
     * @param partNumber 1-based part number
     * @param requestingPrincipalId requesting actor principal ID
     * @return presigned PUT upload URL
     */
    default String generatePresignedPartUploadUrl(
            UUID sessionId,
            int partNumber,
            String requestingPrincipalId
    ) {
        throw new UnsupportedOperationException("generatePresignedPartUploadUrl is not supported by this MediaContract implementation.");
    }

    /**
     * Atomically validates and claims completion intent for a multipart upload session.
     *
     * @param request claim completion intent request
     * @return session response DTO
     */
    default MediaUploadSessionResponseDTO claimCompletionIntent(
            ClaimCompletionIntentRequestDTO request
    ) {
        throw new UnsupportedOperationException("claimCompletionIntent is not supported by this MediaContract implementation.");
    }

    /**
     * Completes multipart upload on storage provider, registers MediaAsset, and finalizes session.
     *
     * @param request complete multipart upload request
     * @return session response DTO
     */
    default MediaUploadSessionResponseDTO completeMultipartUpload(
            CompleteMultipartUploadRequestDTO request
    ) {
        throw new UnsupportedOperationException("completeMultipartUpload is not supported by this MediaContract implementation.");
    }

    /**
     * Aborts an upload session and tombstones its storage reservation.
     *
     * @param sessionId upload session ID
     * @param requestingPrincipalId requesting actor principal ID
     * @return session response DTO
     */
    default MediaUploadSessionResponseDTO abortUploadSession(
            UUID sessionId,
            String requestingPrincipalId
    ) {
        throw new UnsupportedOperationException("abortUploadSession is not supported by this MediaContract implementation.");
    }

    /**
     * Retrieves current state of an upload session.
     *
     * @param sessionId upload session ID
     * @return Optional containing session response DTO if present
     */
    default Optional<MediaUploadSessionResponseDTO> getUploadSession(
            UUID sessionId
    ) {
        throw new UnsupportedOperationException("getUploadSession is not supported by this MediaContract implementation.");
    }

    /**
     * Finds completed multipart upload sessions for a specific initiator, consumer context, and optional mediaType.
     *
     * @param initiatorPrincipalId authoritative principal ID of the upload initiator
     * @param consumerContext consumer context filter (e.g. "screen")
     * @param targetEntityType target entity type filter (e.g. "SCREEN_ENTRY")
     * @param mediaType optional media type filter (e.g. "VIDEO"), or null for any
     * @param targetEntityId optional target entity UUID filter, or null for actor-wide discovery
     * @param page zero-based page index
     * @param size page size (1..50)
     * @return paginated container of completed upload session DTOs
     */
    default MediaUploadSessionPageDTO findCompletedUploadSessions(
            String initiatorPrincipalId,
            String consumerContext,
            String targetEntityType,
            String mediaType,
            UUID targetEntityId,
            int page,
            int size
    ) {
        throw new UnsupportedOperationException("findCompletedUploadSessions is not supported by this MediaContract implementation.");
    }

    /**
     * Finds completed multipart upload sessions for a specific initiator and consumer context.
     *
     * @param initiatorPrincipalId authoritative principal ID of the upload initiator
     * @param consumerContext consumer context filter (e.g. "screen")
     * @param targetEntityType target entity type filter (e.g. "SCREEN_ENTRY")
     * @param targetEntityId optional target entity UUID filter, or null for actor-wide discovery
     * @param page zero-based page index
     * @param size page size (1..50)
     * @return paginated container of completed upload session DTOs
     */
    default MediaUploadSessionPageDTO findCompletedUploadSessions(
            String initiatorPrincipalId,
            String consumerContext,
            String targetEntityType,
            UUID targetEntityId,
            int page,
            int size
    ) {
        return findCompletedUploadSessions(initiatorPrincipalId, consumerContext, targetEntityType, null, targetEntityId, page, size);
    }

    /**
     * Finds the completed upload session associated with a registered media asset ID to verify provenance.
     *
     * @param assetId registered media asset ID
     * @return Optional containing the completed upload session DTO if present
     */
    default Optional<MediaUploadSessionResponseDTO> findCompletedSessionByAssetId(
            UUID assetId
    ) {
        throw new UnsupportedOperationException("findCompletedSessionByAssetId is not supported by this MediaContract implementation.");
    }

    /**
     * Atomically locks and validates an active media asset for update within an existing transaction.
     *
     * <p>Requires an active transaction (MANDATORY). Acquires an exclusive row lock (FOR UPDATE)
     * on the MediaAsset row, validates that the asset exists, is ACTIVE, and matches the expected
     * media type (if specified). The row lock remains held until the calling transaction completes.
     *
     * @param assetId ID of the media asset to lock and validate
     * @param expectedType expected media type, or null to skip type check
     * @return asset detail DTO
     */
    default MediaAssetDetailDTO lockAndValidateActiveAsset(
            UUID assetId,
            MediaTypeDTO expectedType
    ) {
        throw new UnsupportedOperationException("lockAndValidateActiveAsset is not supported by this MediaContract implementation.");
    }

    /**
     * Atomically locks and inspects a media asset for update within an existing transaction.
     *
     * <p>Requires an active transaction (MANDATORY). Acquires an exclusive row lock (FOR UPDATE)
     * on the MediaAsset row, validates that the asset exists and matches the expected
     * media type (if specified), and returns its authoritative status (ACTIVE, DELETED, ARCHIVED).
     *
     * @param assetId ID of the media asset to lock and inspect
     * @param expectedType expected media type, or null to skip type check
     * @return asset inspection DTO
     */
    default MediaAssetInspectionDTO lockAndInspectAsset(
            UUID assetId,
            MediaTypeDTO expectedType
    ) {
        throw new UnsupportedOperationException("lockAndInspectAsset is not supported by this MediaContract implementation.");
    }

    @Override
    default MediaAssetStreamDTO openStream(UUID assetId) {
        throw new UnsupportedOperationException("openStream is not supported by this MediaContract implementation.");
    }

    @Override
    default MediaAssetStreamDTO openRangeStream(UUID assetId, long startInclusive, long length) {
        throw new UnsupportedOperationException("openRangeStream is not supported by this MediaContract implementation.");
    }

    /**
     * Resolves an approved direct Cloudinary delivery URL for an ACTIVE and PUBLIC image asset or variant,
     * validated against its exact current version and approved Cloudinary domain.
     *
     * @param assetId ID of the media asset
     * @param targetWidth optional target width in pixels (e.g. 600 for w600 variant), or null for source image
     * @return Optional containing the direct public HTTPS URL if eligible, empty otherwise
     */
    default Optional<String> resolvePublicImageDeliveryUrl(UUID assetId, Integer targetWidth) {
        return Optional.empty();
    }

    /**
     * Resolves an approved direct Cloudinary delivery URL for an ACTIVE and PUBLIC image asset or variant,
     * validated against its exact current version and approved Cloudinary domain.
     *
     * @param assetId ID of the media asset
     * @param variantKey optional variant key (e.g. "w600"), or null for source image
     * @return Optional containing the direct public HTTPS URL if eligible, empty otherwise
     */
    default Optional<String> resolvePublicImageDeliveryUrl(UUID assetId, String variantKey) {
        return Optional.empty();
    }

    /**
     * Resolves an approved direct Cloudinary delivery URL for an ACTIVE and PUBLIC image asset or variant,
     * with optional fallback to source image URL if the requested variant is missing.
     *
     * @param assetId ID of the media asset
     * @param targetWidth optional target width in pixels (e.g. 1200 for w1200 variant), or null for source image
     * @param fallbackToSource whether to fall back to current version source URL if target variant is missing
     * @return Optional containing the direct public HTTPS URL if eligible, empty otherwise
     */
    default Optional<String> resolvePublicImageDeliveryUrl(UUID assetId, Integer targetWidth, boolean fallbackToSource) {
        return Optional.empty();
    }

    /**
     * Resolves an approved direct Cloudinary delivery URL for an ACTIVE and PUBLIC image asset or variant,
     * with optional fallback to source image URL if the requested variant is missing.
     *
     * @param assetId ID of the media asset
     * @param variantKey optional variant key (e.g. "w1200"), or null for source image
     * @param fallbackToSource whether to fall back to current version source URL if target variant is missing
     * @return Optional containing the direct public HTTPS URL if eligible, empty otherwise
     */
    default Optional<String> resolvePublicImageDeliveryUrl(UUID assetId, String variantKey, boolean fallbackToSource) {
        return Optional.empty();
    }

    /**
     * Resolves approved direct Cloudinary delivery URLs for a batch of ACTIVE and PUBLIC image assets or variants,
     * validated against their exact current version and approved Cloudinary domain.
     *
     * @param assetIds collection of media asset IDs
     * @param targetWidth optional target width in pixels (e.g. 300 for w300 variant), or null for source image
     * @return map of eligible asset IDs to their direct public HTTPS URLs
     */
    default Map<UUID, String> resolvePublicImageDeliveryUrls(Collection<UUID> assetIds, Integer targetWidth) {
        return resolvePublicImageDeliveryUrls(assetIds, targetWidth, false);
    }

    /**
     * Resolves approved direct Cloudinary delivery URLs for a batch of ACTIVE and PUBLIC image assets or variants,
     * validated against their exact current version and approved Cloudinary domain.
     *
     * @param assetIds collection of media asset IDs
     * @param variantKey optional variant key (e.g. "w300"), or null for source image
     * @return map of eligible asset IDs to their direct public HTTPS URLs
     */
    default Map<UUID, String> resolvePublicImageDeliveryUrls(Collection<UUID> assetIds, String variantKey) {
        return resolvePublicImageDeliveryUrls(assetIds, variantKey, false);
    }

    /**
     * Resolves approved direct Cloudinary delivery URLs for a batch of ACTIVE and PUBLIC image assets or variants,
     * with optional fallback to source image URL if the requested variant is missing.
     *
     * @param assetIds collection of media asset IDs
     * @param targetWidth optional target width in pixels (e.g. 300 for w300 variant), or null for source image
     * @param fallbackToSource whether to fall back to current version source URL if target variant is missing
     * @return map of eligible asset IDs to their direct public HTTPS URLs
     */
    default Map<UUID, String> resolvePublicImageDeliveryUrls(Collection<UUID> assetIds, Integer targetWidth, boolean fallbackToSource) {
        String variantKey = targetWidth != null ? "w" + targetWidth : null;
        return resolvePublicImageDeliveryUrls(assetIds, variantKey, fallbackToSource);
    }

    /**
     * Resolves approved direct Cloudinary delivery URLs for a batch of ACTIVE and PUBLIC image assets or variants,
     * with optional fallback to source image URL if the requested variant is missing.
     *
     * @param assetIds collection of media asset IDs
     * @param variantKey optional variant key (e.g. "w300"), or null for source image
     * @param fallbackToSource whether to fall back to current version source URL if target variant is missing
     * @return map of eligible asset IDs to their direct public HTTPS URLs
     */
    default Map<UUID, String> resolvePublicImageDeliveryUrls(Collection<UUID> assetIds, String variantKey, boolean fallbackToSource) {
        return Collections.emptyMap();
    }

    /**
     * Retrieves an exact immutable version snapshot owned by the specified {@code assetId}.
     * Never substitutes the current version if {@code versionId} does not exist or belongs to another asset.
     */
    default Optional<com.universe.media.contracts.dto.MediaVersionDTO> getAssetVersion(UUID assetId, UUID versionId) {
        return Optional.empty();
    }

    /**
     * Retrieves immutable content-hash provenance for an exact pinned version of an active media asset,
     * enabling {@link #openVersionContent(MediaAssetVersionReferenceDTO)} on historical versions without
     * silently substituting a newer current version (UIUX-HOME06C.2C-CLOSE06).
     */
    default Optional<MediaAssetVersionSnapshotDTO> getVersionSnapshot(UUID assetId, UUID versionId) {
        return Optional.empty();
    }

    /**
     * Resolves an approved direct Cloudinary public delivery URL for an exact pinned immutable version
     * of an {@code ACTIVE} and {@code PUBLIC} image asset.
     */
    default Optional<String> resolvePublicImageVersionDeliveryUrl(
            UUID assetId,
            UUID versionId,
            String variantKey,
            boolean fallbackToSource
    ) {
        return Optional.empty();
    }

    /**
     * Uploads a decorative Homepage MP4 video via the trusted server-controlled {@code homepage-decorative}
     * purpose into the isolated {@code r2-homepage} storage provider (UIUX-HOME06C.2B).
     * Never triggers MS08 HLS auto-enqueue and fails closed when {@code r2-homepage} is disabled.
     */
    default UploadMediaAssetResponseDTO uploadHomepageDecorativeVideo(
            java.io.InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename
    ) {
        throw new UnsupportedOperationException("uploadHomepageDecorativeVideo is not supported by this MediaContract implementation.");
    }

    /**
     * Resolves an approved public Cloudflare R2 Custom Domain delivery URL for an exact pinned immutable version
     * of an {@code ACTIVE}, {@code PUBLIC}, {@code homepage.video} decorative video asset (UIUX-HOME06C.2B V5).
     */
    default Optional<String> resolvePublicDecorativeVideoVersionDeliveryUrl(
            UUID assetId,
            UUID versionId
    ) {
        return Optional.empty();
    }
}
