package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.exceptions.MediaHlsLocalFirstDisabledException;
import com.universe.media.contracts.exceptions.MediaLocalFirstRegistrationMetadataConflictException;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalAudioSourceProbeDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalFirstAssetInfoDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceFileCandidateDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceFileFingerprintDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalSourceMediaFilter;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalVideoSourceProbeDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalSourceDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalVideoAndEmbeddedAudioDTO;
import com.universe.screen.application.exceptions.ScreenLocalFirstDisabledException;
import com.universe.screen.application.exceptions.ScreenVideoReplacementConflictException;
import com.universe.screen.application.ports.ScreenLocalFirstSourcePort;
import com.universe.screen.domain.ScreenTrackAccessMode;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Infrastructure adapter bridging {@link ScreenLocalFirstSourcePort} strictly to
 * Media's public {@link MediaHlsLocalFirstContract}.
 */
@Component
public class ScreenLocalFirstSourceAdapter implements ScreenLocalFirstSourcePort {

    public static final String LOCAL_VIDEO_CLIENT_TAG_PREFIX = "screen.local-video:";
    public static final String LOCAL_AUDIO_CLIENT_TAG_PREFIX = "screen.local-audio:";
    public static final String REPL_VIDEO_CLIENT_TAG_PREFIX = "screen.repl-vid:";
    public static final String REPL_AUDIO_CLIENT_TAG_PREFIX = "screen.repl-aud:";
    public static final String REPL_DUB_CLIENT_TAG_PREFIX = "screen.repl-dub:";

    private final MediaHlsLocalFirstContract localFirstContract;

    public ScreenLocalFirstSourceAdapter(MediaHlsLocalFirstContract localFirstContract) {
        this.localFirstContract = Objects.requireNonNull(
                localFirstContract, "MediaHlsLocalFirstContract cannot be null."
        );
    }

    @Override
    public boolean isLocalFirstEnabled() {
        return localFirstContract.isLocalFirstEnabled();
    }

    @Override
    public boolean isLocalSourceFilePhysicallyAccessible(String relativePath) {
        return localFirstContract.isLocalSourceFilePhysicallyAccessible(relativePath);
    }

    @Override
    public List<LocalSourceCandidateView> listLocalSources(String mediaKindFilter) {
        LocalSourceMediaFilter filter = parseFilter(mediaKindFilter);
        try {
            List<LocalSourceFileCandidateDTO> items = localFirstContract.listLocalSources(filter);
            return items.stream()
                    .map(i -> new LocalSourceCandidateView(
                            i.relativePath(),
                            i.filename(),
                            i.sizeBytes(),
                            i.mediaKind(),
                            i.lastModifiedAt()
                    ))
                    .toList();
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public LocalVideoProbeView probeLocalVideo(String relativePath) {
        try {
            LocalVideoSourceProbeDTO dto = localFirstContract.probeLocalVideoSource(relativePath);
            return toVideoProbeView(dto);
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public LocalAudioProbeView probeLocalAudio(String relativePath) {
        return probeLocalAudio(relativePath, null);
    }

    @Override
    public LocalAudioProbeView probeLocalAudio(String relativePath, Double targetVideoDurationSeconds) {
        try {
            LocalAudioSourceProbeDTO dto = localFirstContract.probeLocalAudioSource(relativePath, targetVideoDurationSeconds);
            LocalSourceFileFingerprint fp = dto.sourceFingerprint() != null
                    ? new LocalSourceFileFingerprint(
                            dto.sourceFingerprint().normalizedRelativePath(),
                            dto.sourceFingerprint().sizeBytes(),
                            dto.sourceFingerprint().lastModifiedAt(),
                            dto.sourceFingerprint().fileKeySignature()
                    )
                    : null;
            return new LocalAudioProbeView(
                    dto.relativePath(),
                    dto.filename(),
                    dto.sizeBytes(),
                    dto.audioCodec(),
                    dto.channels(),
                    dto.sampleRateHz(),
                    dto.durationSeconds(),
                    dto.language(),
                    dto.hasVideoStream(),
                    fp
            );
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public RegisteredLocalMediaView registerLocalVideo(String relativePath, UUID entryId) {
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        String clientTag = LOCAL_VIDEO_CLIENT_TAG_PREFIX + entryId;
        try {
            RegisteredLocalSourceDTO dto = localFirstContract.registerLocalVideoSource(relativePath, clientTag);
            return toRegisteredView(dto);
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioView registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            UUID entryId,
            boolean includeEmbeddedAudio,
            ScreenTrackAccessMode embeddedAudioAccessMode
    ) {
        return registerLocalVideoWithOptionalEmbeddedAudio(
                relativePath, entryId, includeEmbeddedAudio, embeddedAudioAccessMode, null
        );
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioView registerLocalVideoWithOptionalEmbeddedAudio(
            String relativePath,
            UUID entryId,
            boolean includeEmbeddedAudio,
            ScreenTrackAccessMode embeddedAudioAccessMode,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        String videoClientTag = LOCAL_VIDEO_CLIENT_TAG_PREFIX + entryId;
        MediaVisibilityDTO audioVisibility = null;
        String audioClientTag = null;
        if (includeEmbeddedAudio) {
            ScreenTrackAccessMode effectiveMode = embeddedAudioAccessMode != null
                    ? embeddedAudioAccessMode
                    : ScreenTrackAccessMode.PUBLIC;
            audioVisibility = effectiveMode == ScreenTrackAccessMode.PUBLIC
                    ? MediaVisibilityDTO.PUBLIC
                    : MediaVisibilityDTO.PRIVATE;
            audioClientTag = LOCAL_AUDIO_CLIENT_TAG_PREFIX + entryId;
        }
        LocalSourceFileFingerprintDTO expectedDto = toFingerprintDto(expectedSourceFingerprint);
        try {
            RegisteredLocalVideoAndEmbeddedAudioDTO dto = expectedDto != null
                    ? localFirstContract.registerLocalVideoWithOptionalEmbeddedAudio(
                            relativePath,
                            videoClientTag,
                            includeEmbeddedAudio,
                            audioVisibility,
                            audioClientTag,
                            expectedDto
                    )
                    : localFirstContract.registerLocalVideoWithOptionalEmbeddedAudio(
                            relativePath,
                            videoClientTag,
                            includeEmbeddedAudio,
                            audioVisibility,
                            audioClientTag
                    );
            return new RegisteredLocalVideoAndEmbeddedAudioView(
                    dto.video() != null ? toRegisteredView(dto.video()) : null,
                    dto.embeddedAudio() != null ? toRegisteredView(dto.embeddedAudio()) : null,
                    dto.verifiedProbe() != null ? toVideoProbeView(dto.verifiedProbe()) : null
            );
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioView registerReplacementVideoAndOriginalAudioIdempotent(
            UUID replacementId,
            UUID preallocatedVideoAssetId,
            UUID preallocatedOriginalAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        return registerReplacementVideoAndOriginalAudioIdempotent(
                replacementId,
                preallocatedVideoAssetId,
                preallocatedOriginalAudioAssetId,
                relativePath,
                expectedSourceFingerprint,
                null
        );
    }

    @Override
    public RegisteredLocalVideoAndEmbeddedAudioView registerReplacementVideoAndOriginalAudioIdempotent(
            UUID replacementId,
            UUID preallocatedVideoAssetId,
            UUID preallocatedOriginalAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        Objects.requireNonNull(replacementId, "replacementId cannot be null.");
        Objects.requireNonNull(preallocatedVideoAssetId, "preallocatedVideoAssetId cannot be null.");
        Objects.requireNonNull(preallocatedOriginalAudioAssetId, "preallocatedOriginalAudioAssetId cannot be null.");
        String videoClientTag = REPL_VIDEO_CLIENT_TAG_PREFIX + replacementId;
        String audioClientTag = REPL_AUDIO_CLIENT_TAG_PREFIX + replacementId;
        LocalSourceFileFingerprintDTO expectedDto = toFingerprintDto(expectedSourceFingerprint);
        try {
            RegisteredLocalVideoAndEmbeddedAudioDTO dto = localFirstContract.registerLocalVideoWithOptionalEmbeddedAudioIdempotent(
                    preallocatedVideoAssetId,
                    relativePath,
                    videoClientTag,
                    true,
                    preallocatedOriginalAudioAssetId,
                    MediaVisibilityDTO.PUBLIC,
                    audioClientTag,
                    expectedDto,
                    progressHeartbeat
            );
            return new RegisteredLocalVideoAndEmbeddedAudioView(
                    dto.video() != null ? toRegisteredView(dto.video()) : null,
                    dto.embeddedAudio() != null ? toRegisteredView(dto.embeddedAudio()) : null,
                    dto.verifiedProbe() != null ? toVideoProbeView(dto.verifiedProbe()) : null
            );
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        } catch (MediaLocalFirstRegistrationMetadataConflictException ex) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_ASSET_METADATA_CONFLICT",
                    ex.getMessage(),
                    ex
            );
        }
    }

    @Override
    public RegisteredLocalMediaView registerReplacementDubAudioIdempotent(
            UUID replacementId,
            UUID preallocatedDubAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint
    ) {
        return registerReplacementDubAudioIdempotent(
                replacementId,
                preallocatedDubAudioAssetId,
                relativePath,
                expectedSourceFingerprint,
                null
        );
    }

    @Override
    public RegisteredLocalMediaView registerReplacementDubAudioIdempotent(
            UUID replacementId,
            UUID preallocatedDubAudioAssetId,
            String relativePath,
            LocalSourceFileFingerprint expectedSourceFingerprint,
            Runnable progressHeartbeat
    ) {
        Objects.requireNonNull(replacementId, "replacementId cannot be null.");
        Objects.requireNonNull(preallocatedDubAudioAssetId, "preallocatedDubAudioAssetId cannot be null.");
        String dubClientTag = REPL_DUB_CLIENT_TAG_PREFIX + replacementId;
        LocalSourceFileFingerprintDTO expectedDto = toFingerprintDto(expectedSourceFingerprint);
        try {
            RegisteredLocalSourceDTO dto = localFirstContract.registerLocalAudioSourceIdempotent(
                    preallocatedDubAudioAssetId,
                    relativePath,
                    MediaVisibilityDTO.PRIVATE,
                    dubClientTag,
                    expectedDto,
                    progressHeartbeat
            );
            return toRegisteredView(dto);
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        } catch (MediaLocalFirstRegistrationMetadataConflictException ex) {
            throw new ScreenVideoReplacementConflictException(
                    "CANDIDATE_ASSET_METADATA_CONFLICT",
                    ex.getMessage(),
                    ex
            );
        }
    }

    @Override
    public RegisteredLocalMediaView registerLocalAudio(
            String relativePath,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        ScreenTrackAccessMode effectiveMode = accessMode != null ? accessMode : ScreenTrackAccessMode.PUBLIC;
        MediaVisibilityDTO visibility = effectiveMode == ScreenTrackAccessMode.PUBLIC
                ? MediaVisibilityDTO.PUBLIC
                : MediaVisibilityDTO.PRIVATE;
        String clientTag = LOCAL_AUDIO_CLIENT_TAG_PREFIX + entryId;
        try {
            RegisteredLocalSourceDTO dto = localFirstContract.registerLocalAudioSource(
                    relativePath, visibility, clientTag
            );
            return toRegisteredView(dto);
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    @Override
    public Optional<LocalFirstAssetSnapshot> inspectLocalFirstAsset(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return Optional.empty();
        }
        return localFirstContract.inspectLocalFirstAsset(mediaAssetId)
                .map(ScreenLocalFirstSourceAdapter::toAssetSnapshot);
    }

    @Override
    public RelocatedLocalMediaView relocateLocalSourceVersion(
            UUID mediaAssetId,
            String verifiedSha256,
            long expectedSizeBytes,
            String newStorageRootId,
            String newRelativePath
    ) {
        MediaHlsLocalFirstContract.RelocatedLocalSourceDTO r = localFirstContract.relocateLocalSourceVersion(
                mediaAssetId, verifiedSha256, expectedSizeBytes, newStorageRootId, newRelativePath
        );
        return new RelocatedLocalMediaView(
                r.assetId(),
                r.versionId(),
                r.versionNumber(),
                r.previousStorageRootId(),
                r.newStorageRootId(),
                r.newRelativePath(),
                r.reboundPendingJobsCount()
        );
    }

    @Override
    public String computeLocalSourceContentHash(String relativePath) {
        try {
            return localFirstContract.computeLocalSourceContentHash(relativePath);
        } catch (MediaHlsLocalFirstDisabledException ex) {
            throw new ScreenLocalFirstDisabledException(ex.getMessage(), ex);
        }
    }

    private static LocalSourceFileFingerprintDTO toFingerprintDto(LocalSourceFileFingerprint fp) {
        if (fp == null) {
            return null;
        }
        return new LocalSourceFileFingerprintDTO(
                fp.normalizedRelativePath(),
                fp.sizeBytes(),
                fp.lastModifiedAt(),
                fp.fileKeySignature()
        );
    }

    private static LocalVideoProbeView toVideoProbeView(LocalVideoSourceProbeDTO dto) {
        List<LocalVideoTierView> tiers = dto.eligibleTiers().stream()
                .map(t -> new LocalVideoTierView(
                        t.tierName(),
                        t.displayLabel(),
                        t.width(),
                        t.height(),
                        t.crf(),
                        t.maxrateKbps()
                ))
                .toList();
        LocalSourceFileFingerprint fingerprint = dto.sourceFingerprint() != null
                ? new LocalSourceFileFingerprint(
                        dto.sourceFingerprint().normalizedRelativePath(),
                        dto.sourceFingerprint().sizeBytes(),
                        dto.sourceFingerprint().lastModifiedAt(),
                        dto.sourceFingerprint().fileKeySignature()
                )
                : null;
        return new LocalVideoProbeView(
                dto.relativePath(),
                dto.filename(),
                dto.sizeBytes(),
                dto.rawWidth(),
                dto.rawHeight(),
                dto.displayWidth(),
                dto.displayHeight(),
                dto.durationSeconds(),
                dto.videoCodec(),
                dto.hasEmbeddedAudio(),
                dto.embeddedAudioStreamCount(),
                dto.embeddedAudioCodec(),
                dto.embeddedAudioChannels(),
                dto.embeddedAudioSampleRateHz(),
                dto.embeddedAudioLanguage(),
                tiers,
                dto.eligibleForThreeRenditionPolicy(),
                dto.policyRejectionReason(),
                fingerprint,
                dto.frameRate()
        );
    }

    private static RegisteredLocalMediaView toRegisteredView(RegisteredLocalSourceDTO dto) {
        return new RegisteredLocalMediaView(
                dto.assetId(),
                dto.versionNumber(),
                dto.mediaType() != null ? dto.mediaType().name() : null,
                dto.visibility() != null ? dto.visibility().name() : null,
                dto.originalFilename(),
                dto.relativePath(),
                dto.sizeBytes(),
                dto.contentHash(),
                dto.mimeType()
        );
    }

    private static LocalFirstAssetSnapshot toAssetSnapshot(LocalFirstAssetInfoDTO dto) {
        return new LocalFirstAssetSnapshot(
                dto.assetId(),
                dto.mediaType() != null ? dto.mediaType().name() : null,
                dto.status() != null ? dto.status().name() : null,
                dto.visibility() != null ? dto.visibility().name() : null,
                dto.currentVersionNumber(),
                dto.clientTag(),
                dto.originalFilename(),
                dto.relativePath(),
                dto.sizeBytes(),
                dto.mimeType(),
                dto.contentHash(),
                dto.physicallyAccessible(),
                dto.sourceStorageRootId()
        );
    }

    private static LocalSourceMediaFilter parseFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return LocalSourceMediaFilter.ALL;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "VIDEO" -> LocalSourceMediaFilter.VIDEO;
            case "AUDIO" -> LocalSourceMediaFilter.AUDIO;
            case "ALL" -> LocalSourceMediaFilter.ALL;
            default -> throw new IllegalArgumentException("Unsupported local-first media filter: " + raw);
        };
    }
}
