package com.universe.media.application.hls;

import com.universe.media.application.asset.VideoUploadValidator;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.exceptions.UploadContentMimeMismatchException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Short read-only metadata use case resolving an immutable, validated {@link MediaAudioSourceSnapshot}
 * for Hybrid HLS {@code AUDIO_ONLY} packaging.
 *
 * <p>Enforces fail-closed destination visibility protection: non-{@link MediaVisibility#PUBLIC}
 * audio assets are rejected for {@link HlsStorageDestination#PUBLIC_HLS} so protected audio is
 * never uploaded to the public bucket.
 */
@Service
public class ResolveMediaAudioSourceSnapshotUseCase {

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final long maxSourceBytes;

    @Autowired
    public ResolveMediaAudioSourceSnapshotUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            @Value("${media.hls.source-download.max-source-bytes:" + VideoUploadValidator.MAX_MULTIPART_VIDEO_SIZE_BYTES + "}")
            long maxSourceBytes
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort,
                "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort,
                "MediaAssetVersionRepositoryPort cannot be null."
        );
        if (maxSourceBytes <= 0L) {
            throw new IllegalArgumentException("maxSourceBytes must be > 0, got: " + maxSourceBytes);
        }
        this.maxSourceBytes = maxSourceBytes;
    }

    public ResolveMediaAudioSourceSnapshotUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                VideoUploadValidator.MAX_MULTIPART_VIDEO_SIZE_BYTES
        );
    }

    @Transactional(readOnly = true)
    public MediaAudioSourceSnapshot resolveCurrentForDestination(
            UUID audioAssetId,
            HlsStorageDestination destination
    ) {
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");

        MediaAsset asset = mediaAssetRepositoryPort.findById(audioAssetId)
                .orElseThrow(() -> new UnsupportedHlsSourceMediaException(
                        "Cannot resolve Hybrid HLS audio source: audio asset not found [" + audioAssetId + "]."
                ));

        if (asset.getStatus() != MediaAssetStatus.ACTIVE) {
            throw new UnsupportedHlsSourceMediaException(
                    "Cannot resolve Hybrid HLS audio source for non-ACTIVE asset [" + audioAssetId
                            + "]: status=" + asset.getStatus()
            );
        }

        if (asset.getMediaType() != MediaType.AUDIO) {
            throw new UnsupportedHlsSourceMediaException(
                    "Hybrid HLS AUDIO_ONLY packaging requires MediaType.AUDIO for asset [" + audioAssetId
                            + "], found: " + asset.getMediaType()
            );
        }

        if (destination == HlsStorageDestination.PUBLIC_HLS && asset.getVisibility() != MediaVisibility.PUBLIC) {
            throw new UnsupportedHlsSourceMediaException(
                    "Protected audio asset [" + audioAssetId + "] with visibility " + asset.getVisibility()
                            + " cannot be packaged to PUBLIC_HLS."
            );
        }

        int currentVersionNumber = asset.getCurrentVersionNumber();
        if (currentVersionNumber < 1) {
            throw new MediaAssetVersionNotFoundException(audioAssetId, currentVersionNumber);
        }

        MediaAssetVersion version = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(audioAssetId, currentVersionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(audioAssetId, currentVersionNumber));

        if (!audioAssetId.equals(version.getAssetId()) || version.getVersionNumber() != currentVersionNumber) {
            throw new IllegalStateException(
                    "Audio source version identity mismatch for asset [" + audioAssetId + "]."
            );
        }

        MimeType mimeType = version.getMimeType();
        if (!isSupportedAudioMimeType(mimeType)) {
            throw new UploadContentMimeMismatchException(
                    "Unsupported source audio MIME type '" + (mimeType != null ? mimeType.value() : "null")
                            + "' for Hybrid HLS packaging on asset [" + audioAssetId + "]."
            );
        }

        long sizeBytes = version.getSizeBytes();
        if (sizeBytes <= 0L || sizeBytes > maxSourceBytes) {
            throw new UnsupportedHlsSourceMediaException(
                    "Source audio size (" + sizeBytes + " bytes) for asset [" + audioAssetId
                            + "] violates allowed bounds (1.." + maxSourceBytes + ")."
            );
        }

        return new MediaAudioSourceSnapshot(
                asset.getId(),
                version.getId(),
                version.getVersionNumber(),
                asset.getVisibility(),
                version.getStorageLocation().providerId(),
                version.getStorageLocation().key(),
                version.getContentHash(),
                version.getContentHashStatus(),
                sizeBytes,
                mimeType
        );
    }

    public static boolean isSupportedAudioMimeType(MimeType mimeType) {
        if (mimeType == null || mimeType.value() == null || mimeType.value().isBlank()) {
            return false;
        }
        String normalized = mimeType.value().trim().toLowerCase(Locale.ROOT);
        int semi = normalized.indexOf(';');
        if (semi >= 0) {
            normalized = normalized.substring(0, semi).trim();
        }
        return normalized.startsWith("audio/");
    }
}
