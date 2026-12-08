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

    List<LocalSourceFileCandidateDTO> listLocalSources(LocalSourceMediaFilter filter);

    LocalVideoSourceProbeDTO probeLocalVideoSource(String relativePath);

    LocalAudioSourceProbeDTO probeLocalAudioSource(String relativePath);

    RegisteredLocalSourceDTO registerLocalVideoSource(String relativePath, String clientTag);

    RegisteredLocalSourceDTO registerLocalAudioSource(
            String relativePath,
            MediaVisibilityDTO visibility,
            String clientTag
    );

    Optional<LocalFirstAssetInfoDTO> inspectLocalFirstAsset(UUID mediaAssetId);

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
            String policyRejectionReason
    ) {
        public LocalVideoSourceProbeDTO {
            eligibleTiers = eligibleTiers != null ? List.copyOf(eligibleTiers) : List.of();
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
            boolean hasVideoStream
    ) {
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
            String contentHash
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
                String mimeType
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, null);
        }
    }
}
