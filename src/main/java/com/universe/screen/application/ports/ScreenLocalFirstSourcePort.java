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

    /**
     * Checks truthfully whether a registered local-first source file is currently accessible on disk
     * (returns {@code false} when drive E: is disconnected, F-13).
     */
    default boolean isLocalSourceFilePhysicallyAccessible(String relativePath) {
        return isLocalFirstEnabled() && relativePath != null && !relativePath.isBlank();
    }

    List<LocalSourceCandidateView> listLocalSources(String mediaKindFilter);

    LocalVideoProbeView probeLocalVideo(String relativePath);

    LocalAudioProbeView probeLocalAudio(String relativePath);

    default LocalAudioProbeView probeLocalAudio(String relativePath, Double targetVideoDurationSeconds) {
        return probeLocalAudio(relativePath);
    }

    RegisteredLocalMediaView registerLocalVideo(String relativePath, UUID entryId);

    RegisteredLocalMediaView registerLocalAudio(
            String relativePath,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    );

    default RegisteredLocalVideoAndEmbeddedAudioView registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            UUID entryId,
            boolean includeEmbeddedAudio,
            ScreenTrackAccessMode embeddedAudioAccessMode
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath,
                entryId,
                includeEmbeddedAudio,
                embeddedAudioAccessMode,
                null
        );
    }

    default RegisteredLocalVideoAndEmbeddedAudioView registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            UUID entryId,
            boolean includeEmbeddedAudio,
            ScreenTrackAccessMode embeddedAudioAccessMode,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        RegisteredLocalMediaView video = registerLocalVideo(relativePath, entryId);
        RegisteredLocalMediaView embeddedAudio = includeEmbeddedAudio
                ? registerLocalAudio(relativePath, embeddedAudioAccessMode, entryId)
                : null;
        return new RegisteredLocalVideoAndEmbeddedAudioView(video, embeddedAudio, null);
    }

    default RegisteredLocalVideoAndEmbeddedAudioView registerReplacementVideoAndOriginalAudioIdempotent(
            UUID replacementId,
            UUID preallocatedVideoAssetId,
            UUID preallocatedOriginalAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        throw new UnsupportedOperationException("Idempotent replacement registration is not configured.");
    }

    default RegisteredLocalVideoAndEmbeddedAudioView registerReplacementVideoAndOriginalAudioIdempotent(
            UUID replacementId,
            UUID preallocatedVideoAssetId,
            UUID preallocatedOriginalAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        if (progressHeartbeat != null) {
            progressHeartbeat.run();
        }
        return registerReplacementVideoAndOriginalAudioIdempotent(
                replacementId,
                preallocatedVideoAssetId,
                preallocatedOriginalAudioAssetId,
                relativePath,
                expectedSourceFingerprint
        );
    }

    default RegisteredLocalMediaView registerReplacementDubAudioIdempotent(
            UUID replacementId,
            UUID preallocatedDubAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        throw new UnsupportedOperationException("Idempotent replacement dub registration is not configured.");
    }

    default RegisteredLocalMediaView registerReplacementDubAudioIdempotent(
            UUID replacementId,
            UUID preallocatedDubAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        if (progressHeartbeat != null) {
            progressHeartbeat.run();
        }
        return registerReplacementDubAudioIdempotent(
                replacementId,
                preallocatedDubAudioAssetId,
                relativePath,
                expectedSourceFingerprint
        );
    }

    Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId);

    default RelocatedLocalMediaView relocateLocalSourceVersion(
            UUID mediaAssetId,
            String verifiedSha256,
            long expectedSizeBytes,
            String newStorageRootId,
            String newRelativePath
    ) {
        throw new UnsupportedOperationException("Local-first source relocation is not configured.");
    }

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

    record LocalSourceFileFingerprint(
            String normalizedRelativePath,
            long sizeBytes,
            Instant lastModifiedAt,
            String fileKeySignature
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
            String policyRejectionReason,
            LocalSourceFileFingerprint sourceFingerprint,
            Double frameRate
    ) {
        public LocalVideoProbeView {
            eligibleTiers = eligibleTiers != null ? List.copyOf(eligibleTiers) : List.of();
        }

        public LocalVideoProbeView(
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
                String policyRejectionReason,
                LocalSourceFileFingerprint sourceFingerprint
        ) {
            this(
                    relativePath, filename, sizeBytes, rawWidth, rawHeight,
                    displayWidth, displayHeight, durationSeconds, videoCodec,
                    hasEmbeddedAudio, embeddedAudioStreamCount, embeddedAudioCodec,
                    embeddedAudioChannels, embeddedAudioSampleRateHz, embeddedAudioLanguage,
                    eligibleTiers, eligibleForThreeRenditionPolicy, policyRejectionReason, sourceFingerprint, null
            );
        }

        public LocalVideoProbeView(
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
            this(
                    relativePath, filename, sizeBytes, rawWidth, rawHeight,
                    displayWidth, displayHeight, durationSeconds, videoCodec,
                    hasEmbeddedAudio, embeddedAudioStreamCount, embeddedAudioCodec,
                    embeddedAudioChannels, embeddedAudioSampleRateHz, embeddedAudioLanguage,
                    eligibleTiers, eligibleForThreeRenditionPolicy, policyRejectionReason, null, null
            );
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
            boolean hasVideoStream,
            LocalSourceFileFingerprint sourceFingerprint
    ) {
        public LocalAudioProbeView(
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
            this(relativePath, filename, sizeBytes, audioCodec, channels, sampleRateHz, durationSeconds, language, hasVideoStream, null);
        }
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

    record RegisteredLocalVideoAndEmbeddedAudioView(
            RegisteredLocalMediaView video,
            RegisteredLocalMediaView embeddedAudio,
            LocalVideoProbeView verifiedProbe
    ) {
        public RegisteredLocalVideoAndEmbeddedAudioView(
                RegisteredLocalMediaView video,
                RegisteredLocalMediaView embeddedAudio
        ) {
            this(video, embeddedAudio, null);
        }
    }

    record RelocatedLocalMediaView(
            UUID assetId,
            UUID versionId,
            int versionNumber,
            String previousStorageRootId,
            String newStorageRootId,
            String newRelativePath,
            int reboundPendingJobsCount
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
            String contentHash,
            boolean physicallyAccessible,
            String sourceStorageRootId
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
                String mimeType,
                String contentHash,
                boolean physicallyAccessible
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, contentHash, physicallyAccessible, null);
        }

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
                String mimeType,
                String contentHash
        ) {
            this(assetId, mediaType, status, visibility, currentVersionNumber, clientTag,
                    originalFilename, relativePath, sizeBytes, mimeType, contentHash, true, null);
        }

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
                    originalFilename, relativePath, sizeBytes, mimeType, null, true, null);
        }
    }
}
