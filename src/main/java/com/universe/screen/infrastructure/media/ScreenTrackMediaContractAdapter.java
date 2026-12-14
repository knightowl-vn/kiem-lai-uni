package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.ChangeMediaVisibilityRequestDTO;
import com.universe.media.contracts.dto.MediaAssetCurrentMetadataDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenVideoReplacementStatus;
import com.universe.shared.exceptions.BaseApplicationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Adapter interacting strictly with {@link MediaContract} public contracts
 * to validate AUDIO and WebVTT subtitle assets for Screen tracks.
 */
@Component
public class ScreenTrackMediaContractAdapter implements ScreenTrackMediaContractPort {

    private static final Logger log = LoggerFactory.getLogger(ScreenTrackMediaContractAdapter.class);

    private final MediaContract mediaContract;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;

    public ScreenTrackMediaContractAdapter(MediaContract mediaContract) {
        this(mediaContract, null);
    }

    @Autowired
    public ScreenTrackMediaContractAdapter(
            MediaContract mediaContract,
            @Autowired(required = false) ScreenEntryVideoReplacementRepositoryPort replacementRepository
    ) {
        this.mediaContract = Objects.requireNonNull(mediaContract, "mediaContract cannot be null.");
        this.replacementRepository = replacementRepository;
    }

    @Override
    public ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId) {
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        MediaAssetDetailDTO detail = lockActive(audioMediaAssetId);
        if (detail.mediaType() != MediaTypeDTO.AUDIO) {
            throw new InvalidScreenMediaAssetTypeException(
                    audioMediaAssetId,
                    "AUDIO",
                    String.valueOf(detail.mediaType())
            );
        }
        // B8: Block cancelled/failed/in-flight candidate replacement audio from being attached via alternative APIs
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> replOpt =
                    replacementRepository.findByCandidateAudioMediaAssetId(audioMediaAssetId);
            if (replOpt.isPresent() && replOpt.get().getStatus() != ScreenVideoReplacementStatus.CUTOVER_COMMITTED) {
                throw new IllegalStateException(
                        "Tài sản âm thanh [" + audioMediaAssetId
                                + "] thuộc bản thay thế video chưa hoàn tất hoặc đã hủy/thất bại và không thể gắn trực tiếp."
                );
            }
        }
        MediaVersionDTO version = detail.currentVersion();
        if (version == null) {
            throw new InvalidScreenMediaAssetTypeException(audioMediaAssetId, "AUDIO", "NO_ACTIVE_VERSION");
        }
        return new ScreenTrackAssetSnapshot(
                detail.id(),
                detail.currentVersionNumber(),
                version.mimeType(),
                version.publicUrl(),
                detail.status().name()
        );
    }

    @Override
    public UUID uploadAudioAsset(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        Objects.requireNonNull(content, "Audio content InputStream cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        MediaVisibilityDTO visibility = accessMode == ScreenTrackAccessMode.PUBLIC
                ? MediaVisibilityDTO.PUBLIC
                : MediaVisibilityDTO.PRIVATE;
        String clientTag = "screen.audio:" + entryId;
        UploadMediaAssetResponseDTO created = mediaContract.uploadAsset(new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                mimeType,
                MediaTypeDTO.AUDIO,
                visibility,
                originalFilename,
                clientTag
        ));
        if (created == null || created.assetId() == null) {
            throw new IllegalStateException("Media upload returned an empty audio asset result.");
        }
        return created.assetId();
    }

    @Override
    public UUID uploadWebVttSubtitleAsset(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        return uploadWebVttSubtitleMedia(content, sizeBytes, originalFilename, entryId).assetId();
    }

    @Override
    public UploadedSubtitleAsset uploadWebVttSubtitleAssetWithOwnership(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        UploadMediaAssetResponseDTO created = uploadWebVttSubtitleMedia(content, sizeBytes, originalFilename, entryId);
        // Use the Media upload contract response as the sole authority for allocation ownership.
        // Never infer ownership from asset attributes (PRIVATE/ACTIVE/DOCUMENT/v1) or absent detail lookups;
        // when allocation ownership is reused or unknown, report newlyAllocated=false so rollback preserves the asset.
        boolean newlyAllocated = created.isConfirmedNewlyAllocated();
        if (!newlyAllocated) {
            log.info("Media upload contract did not confirm new allocation ownership for subtitle assetId={} (newlyAllocated={}); preserving asset as recoverable on rollback.",
                    created.assetId(), created.newlyAllocated());
        }
        return new UploadedSubtitleAsset(created.assetId(), newlyAllocated);
    }

    private UploadMediaAssetResponseDTO uploadWebVttSubtitleMedia(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            UUID entryId
    ) {
        Objects.requireNonNull(content, "WebVTT content InputStream cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        // AUD-26 Layer A: Newly uploaded / replacement Screen WebVTT subtitles ALWAYS start as PRIVATE
        // and are promoted to PUBLIC strictly when an eligible PUBLISHED PUBLIC reference exists on a
        // PUBLISHED entry of a PUBLISHED title.
        MediaVisibilityDTO visibility = MediaVisibilityDTO.PRIVATE;
        String clientTag = "screen.subtitle:" + entryId;
        UploadMediaAssetResponseDTO created = mediaContract.uploadAsset(new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                "text/vtt",
                MediaTypeDTO.DOCUMENT,
                visibility,
                originalFilename,
                clientTag
        ));
        if (created == null || created.assetId() == null) {
            throw new IllegalStateException("Media upload returned an empty subtitle asset result.");
        }
        return created;
    }

    @Override
    public boolean tryCompensateUnreferencedSubtitleAsset(UUID subtitleMediaAssetId) {
        if (subtitleMediaAssetId == null) {
            return false;
        }
        try {
            // Defense-in-depth precondition (allocation ownership was already confirmed by the upload contract):
            // require inspectable detail showing the asset is still an ACTIVE, PRIVATE, v1 DOCUMENT before deleting.
            Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(subtitleMediaAssetId);
            if (detailOpt.isEmpty()) {
                log.warn("Refusing subtitle Media asset compensation for assetId={}: asset detail is unavailable; preserving asset as recoverable via Media lifecycle.",
                        subtitleMediaAssetId);
                return false;
            }
            MediaAssetDetailDTO detail = detailOpt.get();
            if (!subtitleMediaAssetId.equals(detail.id())
                    || detail.mediaType() != MediaTypeDTO.DOCUMENT
                    || detail.status() != MediaAssetStatusDTO.ACTIVE
                    || detail.currentVersionNumber() != 1
                    || detail.visibility() != MediaVisibilityDTO.PRIVATE) {
                log.warn("Refusing subtitle Media asset compensation for assetId={}: asset state is not an unreferenced newly allocated PRIVATE v1 DOCUMENT (type={}, status={}, version={}, visibility={}).",
                        subtitleMediaAssetId, detail.mediaType(), detail.status(), detail.currentVersionNumber(), detail.visibility());
                return false;
            }
            // Delegates strictly to Media-owned DeleteMediaAssetUseCase which locks media_assets FOR UPDATE
            // and runs mandatory DOCUMENT MediaAssetReferenceCheckPort (ScreenSubtitleMediaAssetReferenceCheckAdapter).
            mediaContract.delete(subtitleMediaAssetId);
            return true;
        } catch (RuntimeException ex) {
            // Never delete referenced assets and never mask the primary persistence exception.
            log.warn("Best-effort subtitle Media asset compensation did not delete assetId={} ({}): {}",
                    subtitleMediaAssetId, ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    @Override
    public boolean isHistoricalDirectMp4Video(UUID videoMediaAssetId) {
        if (videoMediaAssetId == null) {
            return false;
        }
        if (mediaContract.supportsBatchCurrentMetadataLookup()) {
            Map<UUID, MediaContract.MediaAssetCurrentPlaybackMetadataDTO> batch =
                    mediaContract.getAssetsCurrentPlaybackMetadata(Set.of(videoMediaAssetId));
            MediaContract.MediaAssetCurrentPlaybackMetadataDTO meta = batch != null ? batch.get(videoMediaAssetId) : null;
            return meta != null
                    && videoMediaAssetId.equals(meta.id())
                    && meta.status() == MediaAssetStatusDTO.ACTIVE
                    && meta.mediaType() == MediaTypeDTO.VIDEO
                    && meta.currentVersionNumber() >= 1
                    && !meta.localFirstSource();
        }
        return mediaContract.getAssetDetail(videoMediaAssetId)
                .filter(d -> videoMediaAssetId.equals(d.id())
                        && d.status() == MediaAssetStatusDTO.ACTIVE
                        && d.mediaType() == MediaTypeDTO.VIDEO
                        && d.currentVersion() != null)
                .isPresent();
    }

    @Override
    public void lockSubtitleAssetForVisibilityUpdate(UUID subtitleMediaAssetId) {
        if (subtitleMediaAssetId == null) {
            return;
        }
        try {
            mediaContract.lockAndInspectAsset(subtitleMediaAssetId, MediaTypeDTO.DOCUMENT);
        } catch (RuntimeException ignored) {
            // Asset absent or not inspectable; caller handles fail-closed
        }
    }

    @Override
    public void changeSubtitleAssetVisibility(UUID subtitleMediaAssetId, boolean publicVisible) {
        if (subtitleMediaAssetId == null) {
            return;
        }
        mediaContract.changeVisibility(new ChangeMediaVisibilityRequestDTO(
                subtitleMediaAssetId,
                publicVisible ? MediaVisibilityDTO.PUBLIC : MediaVisibilityDTO.PRIVATE
        ));
    }

    @Override
    public Optional<ActiveAssetVersionInfo> findActiveAssetVersion(UUID mediaAssetId, String expectedMediaType) {
        if (mediaAssetId == null || expectedMediaType == null) {
            return Optional.empty();
        }
        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(mediaAssetId);
        if (detailOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetDetailDTO detail = detailOpt.get();
        if (!mediaAssetId.equals(detail.id())
                || detail.status() != MediaAssetStatusDTO.ACTIVE
                || !expectedMediaType.equalsIgnoreCase(String.valueOf(detail.mediaType()))
                || detail.currentVersionNumber() < 1
                || detail.currentVersion() == null) {
            return Optional.empty();
        }
        return Optional.of(new ActiveAssetVersionInfo(
                detail.id(),
                detail.currentVersionNumber(),
                detail.visibility() == MediaVisibilityDTO.PUBLIC
        ));
    }

    @Override
    public boolean supportsBatchActiveAssetVersionLookup() {
        return mediaContract.supportsBatchCurrentMetadataLookup();
    }

    @Override
    public Map<UUID, ActiveAssetVersionInfo> findActiveAssetVersions(
            Collection<UUID> mediaAssetIds,
            String expectedMediaType
    ) {
        if (mediaAssetIds == null || mediaAssetIds.isEmpty() || expectedMediaType == null) {
            return Map.of();
        }
        Set<UUID> uniqueIds = new LinkedHashSet<>();
        for (UUID id : mediaAssetIds) {
            if (id != null) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Map.of();
        }
        if (!mediaContract.supportsBatchCurrentMetadataLookup()) {
            Map<UUID, ActiveAssetVersionInfo> fallback = new LinkedHashMap<>();
            for (UUID id : uniqueIds) {
                findActiveAssetVersion(id, expectedMediaType).ifPresent(info -> fallback.put(id, info));
            }
            return fallback;
        }
        Map<UUID, MediaContract.MediaAssetCurrentPlaybackMetadataDTO> batch =
                mediaContract.getAssetsCurrentPlaybackMetadata(uniqueIds);
        if (batch == null || batch.isEmpty()) {
            return Map.of();
        }
        Map<UUID, ActiveAssetVersionInfo> results = new LinkedHashMap<>();
        for (UUID id : uniqueIds) {
            MediaContract.MediaAssetCurrentPlaybackMetadataDTO meta = batch.get(id);
            if (meta == null
                    || !id.equals(meta.id())
                    || meta.status() != MediaAssetStatusDTO.ACTIVE
                    || meta.currentVersionNumber() < 1
                    || meta.mediaType() == null
                    || !expectedMediaType.equalsIgnoreCase(meta.mediaType().name())) {
                continue;
            }
            results.put(id, new ActiveAssetVersionInfo(
                    meta.id(),
                    meta.currentVersionNumber(),
                    meta.visibility() == MediaVisibilityDTO.PUBLIC
            ));
        }
        return results;
    }

    @Override
    public Optional<WebVttVersionReference> resolveWebVttSubtitleVersion(UUID subtitleMediaAssetId, long maxBytes) {
        if (subtitleMediaAssetId == null || maxBytes <= 0) {
            return Optional.empty();
        }
        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(subtitleMediaAssetId);
        if (detailOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetDetailDTO detail = detailOpt.get();
        if (!subtitleMediaAssetId.equals(detail.id())
                || detail.status() != MediaAssetStatusDTO.ACTIVE
                || detail.mediaType() != MediaTypeDTO.DOCUMENT
                || detail.currentVersion() == null
                || !isWebVttVersion(detail.currentVersion())) {
            return Optional.empty();
        }
        Optional<MediaAssetVersionSnapshotDTO> snapshotOpt = mediaContract.getCurrentVersionSnapshot(subtitleMediaAssetId);
        if (snapshotOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetVersionSnapshotDTO snapshot = snapshotOpt.get();
        if (!subtitleMediaAssetId.equals(snapshot.assetId())
                || snapshot.versionNumber() != detail.currentVersionNumber()
                || snapshot.contentHash() == null
                || snapshot.contentHash().isBlank()
                || snapshot.sizeBytes() <= 0
                || snapshot.sizeBytes() > maxBytes) {
            return Optional.empty();
        }
        return Optional.of(new WebVttVersionReference(
                snapshot.assetId(),
                snapshot.versionNumber(),
                snapshot.contentHash(),
                snapshot.sizeBytes()
        ));
    }

    @Override
    public Optional<WebVttContentPayload> readWebVttSubtitleContent(WebVttVersionReference versionReference, long maxBytes) {
        if (versionReference == null || versionReference.assetId() == null || maxBytes <= 0
                || versionReference.sizeBytes() <= 0 || versionReference.sizeBytes() > maxBytes
                || versionReference.contentHash() == null || versionReference.contentHash().isBlank()) {
            return Optional.empty();
        }
        MediaAssetVersionContentDTO opened;
        try {
            opened = mediaContract.openVersionContent(new MediaAssetVersionReferenceDTO(
                    versionReference.assetId(),
                    versionReference.versionNumber(),
                    versionReference.contentHash()
            ));
        } catch (BaseApplicationException ex) {
            // Fail closed when asset/version disappeared or changed concurrently before binary read
            String code = ex.getErrorCode();
            if ("MEDIA_ASSET_NOT_FOUND".equals(code)
                    || "MEDIA_ASSET_VERSION_NOT_FOUND".equals(code)
                    || "MEDIA_ASSET_VERSION_CONTENT_HASH_MISMATCH".equals(code)
                    || "STORAGE_OBJECT_NOT_FOUND".equals(code)) {
                return Optional.empty();
            }
            throw ex;
        }
        if (opened == null || opened.content() == null) {
            return Optional.empty();
        }
        try (InputStream in = opened.content()) {
            if (!versionReference.assetId().equals(opened.assetId())
                    || opened.versionNumber() != versionReference.versionNumber()
                    || !versionReference.contentHash().equals(opened.contentHash())
                    || opened.sizeBytes() <= 0
                    || opened.sizeBytes() > maxBytes) {
                return Optional.empty();
            }
            byte[] bytes = readBounded(in, maxBytes);
            if (bytes == null || bytes.length == 0) {
                return Optional.empty();
            }
            return Optional.of(new WebVttContentPayload(
                    versionReference.assetId(),
                    versionReference.versionNumber(),
                    versionReference.contentHash(),
                    bytes
            ));
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read WebVTT subtitle content for Admin preview.", ex);
        }
    }

    @Override
    public Optional<WebVttContentPayload> loadWebVttSubtitleContent(UUID subtitleMediaAssetId, long maxBytes) {
        return resolveWebVttSubtitleVersion(subtitleMediaAssetId, maxBytes)
                .flatMap(ref -> readWebVttSubtitleContent(ref, maxBytes));
    }

    private static byte[] readBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    @Override
    public ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId) {
        Objects.requireNonNull(subtitleMediaAssetId, "subtitleMediaAssetId cannot be null.");
        MediaAssetDetailDTO detail = lockActive(subtitleMediaAssetId);
        if (detail.mediaType() != MediaTypeDTO.DOCUMENT) {
            throw new InvalidScreenMediaAssetTypeException(
                    subtitleMediaAssetId,
                    "DOCUMENT(WEBVTT)",
                    String.valueOf(detail.mediaType())
            );
        }
        MediaVersionDTO version = detail.currentVersion();
        if (version == null || !isWebVttVersion(version)) {
            String actual = version == null ? "NO_ACTIVE_VERSION" : version.mimeType();
            throw new InvalidScreenMediaAssetTypeException(subtitleMediaAssetId, "DOCUMENT(text/vtt)", actual);
        }
        return new ScreenTrackAssetSnapshot(
                detail.id(),
                detail.currentVersionNumber(),
                version.mimeType(),
                version.publicUrl(),
                detail.status().name()
        );
    }

    private MediaAssetDetailDTO lockActive(UUID assetId) {
        MediaAssetDetailDTO detail;
        try {
            detail = mediaContract.lockAndValidateActiveAsset(assetId, null);
        } catch (RuntimeException ex) {
            Optional<MediaAssetDetailDTO> fallback = mediaContract.getAssetDetail(assetId);
            if (fallback.isEmpty() || fallback.get().status() != MediaAssetStatusDTO.ACTIVE) {
                throw new ScreenMediaAssetNotFoundException(assetId);
            }
            throw ex;
        }
        if (detail == null || detail.status() != MediaAssetStatusDTO.ACTIVE) {
            throw new ScreenMediaAssetNotFoundException(assetId);
        }
        return detail;
    }

    private static boolean isWebVttVersion(MediaVersionDTO version) {
        String mime = version.mimeType() != null ? version.mimeType().trim().toLowerCase(Locale.ROOT) : "";
        String filename = version.originalFilename() != null
                ? version.originalFilename().trim().toLowerCase(Locale.ROOT)
                : "";
        if (mime.equals("text/vtt") || mime.startsWith("text/vtt;")) {
            return true;
        }
        return (mime.equals("text/plain") || mime.startsWith("text/plain;")) && filename.endsWith(".vtt");
    }
}
