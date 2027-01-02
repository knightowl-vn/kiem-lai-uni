package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public cross-module contract for opt-in Local-First Hybrid HLS source management.
 *
 * <p>When {@code media.hls.local-first.enabled=true} on the owner's trusted local workstation,
 * original video and independent audio files remain on the owner's local filesystem under the
 * explicitly approved root directory and are NEVER uploaded to cloud storage or copied into
 * temporary staging duplicates. Only generated HLS artifacts are uploaded to cloud buckets.
 *
 * <p>Read-only {@link #inspectLocalFirstAsset(UUID)} remains available even when local-first
 * ingest is disabled (e.g., on public cloud web servers) so Screen publication and delivery logic
 * can authoritatively identify HLS-only local-first assets without accessing any local filesystem.
 */
public interface MediaHlsLocalFirstContract {

    String LOCAL_FIRST_PROVIDER_ID = "local-source";

    boolean isLocalFirstEnabled();

    /**
     * Checks truthfully (without reading file contents) whether a registered local-first source
     * relative path currently resolves to an accessible regular file under the approved local root
     * (returns {@code false} when local-first is disabled or the external source drive is unplugged, F-13).
     */
    default boolean isLocalSourceFilePhysicallyAccessible(String relativePath) {
        return isLocalFirstEnabled() && relativePath != null && !relativePath.isBlank();
    }

    List<LocalSourceFileCandidateDTO> listLocalSources(LocalSourceMediaFilter filter);

    LocalVideoSourceProbeDTO probeLocalVideoSource(String relativePath);

    LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath);

    /**
     * Probes an authorized local-first audio source and validates it against authoritative
     * {@code AUDIO_ONLY} HLS packaging constraints (codec, container, stream parameters, start-time skew,
     * and optional duration drift against {@code targetVideoDurationSeconds}) strictly outside any DB TX.
     */
    default LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath, Double targetVideoDurationSeconds) {
        return probeLocalAudioSource(relativePath);
    }

    RegisteredLocalSourceDTO registerLocalVideoSource(String relativePath, String clientTag);

    RegisteredLocalSourceDTO registerLocalAudioSource(
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag
    );

    /**
     * Registers a local-first video source and optionally its embedded audio stream from the exact same
     * unchanged local file using a single streaming SHA-256 pass strictly outside any DB transaction,
     * preserving {@code SERVER_COMPUTED} hash provenance without re-reading multi-GB files twice.
     */
    default RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath,
                videoClientTag,
                includeEmbeddedAudio,
                embeddedAudioVisibility,
                embeddedAudioClientTag,
                null
        );
    }

    /**
     * Operation-scoped trusted-snapshot overload of {@link #registerLocalVideoWithOptionalEmbeddedAudio}.
     * When {@code expectedSourceFingerprint} is supplied (originating strictly from a server-side
     * {@link #probeLocalVideoSource(String)} call within the same ingest operation), registration
     * fails closed before hashing or persisting if the underlying physical file identity, size,
     * modification timestamp, or {@code fileKey} changed since probing.
     */
    default RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        RegisteredLocalSourceDTO video = registerLocalVideoSource(relativePath, videoClientTag);
        RegisteredLocalSourceDTO embeddedAudio = includeEmbeddedAudio
                ? registerLocalAudioSource(relativePath, embeddedAudioVisibility, embeddedAudioClientTag)
                : null;
        return new RegisteredLocalVideoAndEmbeddedAudioDTO(video, embeddedAudio, null);
    }

    /**
     * Idempotent caller-supplied-UUID registration of a local-first video source and its
     * embedded audio stream using a single streaming SHA-256 pass outside any DB transaction.
     * Relies on {@code media_assets.id} primary-key uniqueness and fails closed on metadata conflict.
     */
    default RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
            UUID preallocatedVideoAssetId,
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            UUID preallocatedEmbeddedAudioAssetId,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
                preallocatedVideoAssetId,
                relativePath,
                videoClientTag,
                includeEmbeddedAudio,
                preallocatedEmbeddedAudioAssetId,
                embeddedAudioVisibility,
                embeddedAudioClientTag,
                expectedSourceFingerprint,
                null
        );
    }

    /**
     * Scoped preparation-progress overload invoking {@code progressHeartbeat} periodically during
     * probing and single-pass streaming SHA-256 computation strictly outside any DB transaction.
     */
    default RegisteredLocalVideoAndEmbeddedAudioDTO registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
            UUID preallocatedVideoAssetId,
            String relativePath,
            String videoClientTag,
            boolean includeEmbeddedAudio,
            UUID preallocatedEmbeddedAudioAssetId,
            MediaVisibilityDTO embeddedAudioVisibility,
            String embeddedAudioClientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        if (progressHeartbeat != null) {
            progressHeartbeat.run();
        }
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath,
                videoClientTag,
                includeEmbeddedAudio,
                embeddedAudioVisibility,
                embeddedAudioClientTag,
                expectedSourceFingerprint
        );
    }

    /**
     * Idempotent caller-supplied-UUID registration of a standalone local-first audio source
     * strictly outside any DB transaction, verifying an optional server-originated source fingerprint.
     */
    default RegisteredLocalSourceDTO registerLocalAudioSourceIdempotent(
            UUID preallocatedAudioAssetId,
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint
    ) {
        return registerLocalAudioSourceIdempotent(
                preallocatedAudioAssetId,
                relativePath,
                visibility,
                clientTag,
                expectedSourceFingerprint,
                null
        );
    }

    /**
     * Scoped preparation-progress overload invoking {@code progressHeartbeat} periodically during
     * probing and single-pass streaming SHA-256 computation strictly outside any DB transaction.
     */
    default RegisteredLocalSourceDTO registerLocalAudioSourceIdempotent(
            UUID preallocatedAudioAssetId,
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag,
            LocalSourceFileFingerprintDTO expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        if (progressHeartbeat != null) {
            progressHeartbeat.run();
        }
        return registerLocalAudioSource(relativePath, visibility, clientTag);
    }

    Optional<LocalFirstAssetInfoDTO> inspectLocalFirstAsset(UUID mediaAssetId);

    /**
     * Atomically relocates an existing ACTIVE {@code local-source} asset's current version to a new
     * storage root and relative path ONLY when verified SHA-256 and exact byte size match the existing
     * version, preserving {@code assetId}, {@code versionId}, {@code versionNumber}, and all healthy HLS.
     * Also rebinds any unleased {@code PENDING} packaging jobs for that source version.
     */
    default RelocatedLocalSourceDTO relocateLocalSourceVersion(
            UUID mediaAssetId,
            String verifiedSha256,
            long expectedSizeBytes,
            String newStorageRootId,
            String newRelativePath
    ) {
        throw new UnsupportedOperationException("Local-first source relocation is not configured.");
    }

    /**
     * Streams SHA-256 content hash for an authorized local-first source file strictly outside
     * any database transaction so Screen can verify exact source identity during retry reconciliation
     * without creating duplicate MediaAsset rows or reusing a modified file.
     */
    default String computeLocalSourceContentHash(String relativePath) {
        return null;
    }

    enum LocalSourceMediaFilter {
        VIDEO,
        AUDIO,
        ALL
    }

    record LocalSourceFileCandidateDTO(
            String relativePath,
            String filename,
            long sizeBytes,
            String mediaKind,
            Instant lastModifiedAt
    ) {
    }

    record LocalVideoTierPreviewDTO(
            String tierName,
            String displayLabel,
            int width,
            int height,
            int crf,
            int maxrateKbps
    ) {
    }

    /**
     * Server-originated physical file identity fingerprint captured during local-first probing.
     * Never exposes absolute host paths and is never accepted from external HTTP clients.
     */
    record LocalSourceFileFingerprintDTO(
            String normalizedRelativePath,
            long sizeBytes,
            Instant lastModifiedAt,
            String fileKeySignature
    ) {
    }

    record LocalVideoSourceProbeDTO(
            String relativePath,
            String filename,
            long sizeBytes,
            int rawWidth,
            int rawHeight,
            int displayWidth,
            int displayHeight,
            double durationSeconds,
            String videoCodec,
            boolean hasEmbeddedAudio,
            int embeddedAudioStreamCount,
            String embeddedAudioCodec,
            int embeddedAudioChannels,
            int embeddedAudioSampleRateHz,
            String embeddedAudioLanguage,
            List<LocalVideoTierPreviewDTO> eligibleTiers,
            boolean eligibleForThreeRenditionPolicy,
            String policyRejectionReason,
            LocalSourceFileFingerprintDTO sourceFingerprint,
            Double frameRate
    ) {
        public LocalVideoSourceProbeDTO {
            eligibleTiers = eligibleTiers != null ? List.copyOf(eligibleTiers) : List.of();
        }

        public LocalVideoSourceProbeDTO(
                String relativePath,
                String filename,
                long sizeBytes,
                int rawWidth,
                int rawHeight,
                int displayWidth,
                int displayHeight,
                double durationSeconds,
                String videoCodec,
                boolean hasEmbeddedAudio,
                int embeddedAudioStreamCount,
                String embeddedAudioCodec,
                int embeddedAudioChannels,
                int embeddedAudioSampleRateHz,
                String embeddedAudioLanguage,
                List<LocalVideoTierPreviewDTO> eligibleTiers,
                boolean eligibleForThreeRenditionPolicy,
                String policyRejectionReason,
                LocalSourceFileFingerprintDTO sourceFingerprint
        ) {
            this(
                    relativePath, filename, sizeBytes, rawWidth, rawHeight,
                    displayWidth, displayHeight, durationSeconds, videoCodec,
                    hasEmbeddedAudio, embeddedAudioStreamCount, embeddedAudioCodec,
                    embeddedAudioChannels, embeddedAudioSampleRateHz, embeddedAudioLanguage,
                    eligibleTiers, eligibleForThreeRenditionPolicy, policyRejectionReason, sourceFingerprint, null
            );
        }

        public LocalVideoSourceProbeDTO(
                String relativePath,
                String filename,
                long sizeBytes,
                int rawWidth,
                int rawHeight,
                int displayWidth,
                int displayHeight,
                double durationSeconds,
                String videoCodec,
                boolean hasEmbeddedAudio,
                int embeddedAudioStreamCount,
                String embeddedAudioCodec,
                int embeddedAudioChannels,
                int embeddedAudioSampleRateHz,
                String embeddedAudioLanguage,
                List<LocalVideoTierPreviewDTO> eligibleTiers,
                boolean eligibleForThreeRenditionPolicy,
                String policyRejectionReason
        ) {
            this(
                    relativePath, filename, sizeBytes, rawWidth, rawHeight,
                    displayWidth, displayHeight, durationSeconds, videoCodec,
                    hasEmbeddedAudio, embeddedAudioStreamCount, embeddedAudioCodec,
                    embeddedAudioChannels, embeddedAudioSampleRateHz, embeddedAudioLanguage,
                    eligibleTiers, eligibleForThreeRenditionPolicy, policyRejectionReason, null, null
            );
        }
    }

    record LocalAudioSourceProbeDTO(
            String relativePath,
            String filename,
            long sizeBytes,
            String audioCodec,
            int channels,
            int sampleRateHz,
            double durationSeconds,
            String language,
            boolean hasVideoStream,
            LocalSourceFileFingerprintDTO sourceFingerprint
    ) {
        public LocalAudioSourceProbeDTO(
                String relativePath,
                String filename,
                long sizeBytes,
                String audioCodec,
                int channels,
                int sampleRateHz,
                double durationSeconds,
                String language,
                boolean hasVideoStream
        ) {
            this(
                    relativePath,
                    filename,
                    sizeBytes,
                    audioCodec,
                    channels,
                    sampleRateHz,
                    durationSeconds,
                    language,
                    hasVideoStream,
                    null
            );
        }
    }

    record RegisteredLocalSourceDTO(
            UUID assetId,
            int versionNumber,
            MediaTypeDTO mediaType,
            MediaVisibilityDTO visibility,
            String originalFilename,
            String relativePath,
            long sizeBytes,
            String contentHash,
            String mimeType
    ) {
    }

    record RegisteredLocalVideoAndEmbeddedAudioDTO(
            RegisteredLocalSourceDTO video,
            RegisteredLocalSourceDTO embeddedAudio,
            LocalVideoSourceProbeDTO verifiedProbe
    ) {
        public RegisteredLocalVideoAndEmbeddedAudioDTO(
                RegisteredLocalSourceDTO video,
                RegisteredLocalSourceDTO embeddedAudio
        ) {
            this(video, embeddedAudio, null);
        }
    }

    record RelocatedLocalSourceDTO(
            UUID assetId,
            UUID versionId,
            int versionNumber,
            String previousStorageRootId,
            String newStorageRootId,
            String newRelativePath,
            int reboundPendingJobsCount
    ) {
    }

    record LocalFirstAssetInfoDTO(
            UUID assetId,
            MediaTypeDTO mediaType,
            MediaAssetStatusDTO status,
            MediaVisibilityDTO visibility,
            int currentVersionNumber,
            String clientTag,
            String originalFilename,
            String relativePath,
            long sizeBytes,
            String mimeType,
            String contentHash,
            boolean physicallyAccessible,
            String sourceStorageRootId
    ) {
        public LocalFirstAssetInfoDTO(
                UUID assetId,
                MediaTypeDTO mediaType,
                MediaAssetStatusDTO status,
                MediaVisibilityDTO visibility,
                int currentVersionNumber,
                String clientTag,
                String originalFilename,
                String relativePath,
                long sizeBytes,
                String mimeType,
                String contentHash,
                boolean physicallyAccessible
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, contentHash, physicallyAccessible, null);
        }

        public LocalFirstAssetInfoDTO(
                UUID assetId,
                MediaTypeDTO mediaType,
                MediaAssetStatusDTO status,
                MediaVisibilityDTO visibility,
                int currentVersionNumber,
                String clientTag,
                String originalFilename,
                String relativePath,
                long sizeBytes,
                String mimeType,
                String contentHash
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, contentHash, true, null);
        }

        public LocalFirstAssetInfoDTO(
                UUID assetId,
                MediaTypeDTO mediaType,
                MediaAssetStatusDTO status,
                MediaVisibilityDTO visibility,
                int currentVersionNumber,
                String clientTag,
                String originalFilename,
                String relativePath,
                long sizeBytes,
                String mimeType
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, null, true, null);
        }
    }
}
