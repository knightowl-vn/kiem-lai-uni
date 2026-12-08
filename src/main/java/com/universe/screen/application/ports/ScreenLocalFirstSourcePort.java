package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTrackAccessMode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Screen-owned outbound port for opt-in Local-First Hybrid HLS source discovery, probing,
 * registration, and read-only local-first provenance inspection.
 *
 * <p>Remains 100% decoupled from {@code com.universe.media..} internals to satisfy Screen ArchUnit rules.
 */
public interface ScreenLocalFirstSourcePort {

    boolean isLocalFirstEnabled();

    List<LocalSourceCandidateView> listLocalSources(String mediaKindFilter);

    LocalVideoProbeView probeLocalVideo(String relativePath);

    LocalAudioProbeView probeLocalAudio(String relativePath);

    RegisteredLocalMediaView registerLocalVideo(String relativePath, UUID entryId);

    RegisteredLocalMediaView registerLocalAudio(
            String relativePath,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    );

    Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId);

    default String computeLocalSourceContentHash(String relativePath) {
        return null;
    }

    record LocalSourceCandidateView(
            String relativePath,
            String filename,
            long sizeBytes,
            String mediaKind,
            Instant lastModifiedAt
    ) {
    }

    record LocalVideoTierView(
            String tierName,
            String displayLabel,
            int width,
            int height,
            int crf,
            int maxrateKbps
    ) {
    }

    record LocalVideoProbeView(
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
            List<LocalVideoTierView> eligibleTiers,
            boolean eligibleForThreeRenditionPolicy,
            String policyRejectionReason
    ) {
        public LocalVideoProbeView {
            eligibleTiers = eligibleTiers != null ? List.copyOf(eligibleTiers) : List.of();
        }
    }

    record LocalAudioProbeView(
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

    record RegisteredLocalMediaView(
            UUID assetId,
            int versionNumber,
            String mediaType,
            String visibility,
            String originalFilename,
            String relativePath,
            long sizeBytes,
            String contentHash,
            String mimeType
    ) {
    }

    record LocalFirstAssetSnapshot(
            UUID assetId,
            String mediaType,
            String status,
            String visibility,
            int currentVersionNumber,
            String clientTag,
            String originalFilename,
            String relativePath,
            long sizeBytes,
            String mimeType,
            String contentHash
    ) {
        public LocalFirstAssetSnapshot(
                UUID assetId,
                String mediaType,
                String status,
                String visibility,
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
