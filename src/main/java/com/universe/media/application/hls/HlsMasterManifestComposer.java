package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsStorageDestination;

import java.util.List;
import java.util.Objects;

/**
 * Pure RFC 8216 Master Manifest generator separating:
 * <ul>
 *     <li>Static {@code master-public.m3u8}: contains exclusively PUBLIC video + PUBLIC audio renditions;
 *     rejects any PRIVATE track or Worker URI.</li>
 *     <li>Dynamic viewer-authorized master playlist: combines public CDN video & public audio URIs
 *     with short-lived Worker {@code /t/<token>/playlist.m3u8} URIs for entitled private tracks.</li>
 * </ul>
 */
public final class HlsMasterManifestComposer {

    public static final String AUDIO_GROUP_ID = "aud-main";

    public String composeStaticPublicMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> publicAudioRenditions
    ) {
        Objects.requireNonNull(publicAudioRenditions, "publicAudioRenditions cannot be null.");
        for (AudioRendition rendition : publicAudioRenditions) {
            if (rendition.destination() != HlsStorageDestination.PUBLIC_HLS) {
                throw new IllegalArgumentException(
                        "Static public master manifest MUST NOT contain non-PUBLIC audio rendition: " + rendition.languageCode()
                );
            }
            if (rendition.uri().contains("/t/")) {
                throw new IllegalArgumentException(
                        "Static public master manifest MUST NOT contain tokenized Worker URI."
                );
            }
        }
        return composeMaster(publicCdnBaseUrl, videoBasePrefix, videoVariants, publicAudioRenditions);
    }

    public String composeAuthorizedDynamicMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> authorizedAudioRenditions
    ) {
        return composeMaster(publicCdnBaseUrl, videoBasePrefix, videoVariants, authorizedAudioRenditions);
    }

    private String composeMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> audioRenditions
    ) {
        String cdnBase = validateHttpsUrlNoTrailingSlash(publicCdnBaseUrl, false);
        String cleanVideoPrefix = validateVideoPrefix(videoBasePrefix);
        if (videoVariants == null || videoVariants.isEmpty()) {
            throw new IllegalArgumentException("At least one video variant is required for master playlist.");
        }
        if (audioRenditions == null || audioRenditions.isEmpty()) {
            throw new IllegalArgumentException("At least one audio rendition is required for master playlist.");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:7\n");
        sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n");

        boolean defaultEmitted = false;
        for (int i = 0; i < audioRenditions.size(); i++) {
            AudioRendition r = audioRenditions.get(i);
            String cleanUri = validateSafeManifestUri(r.uri());
            String cleanName = sanitizeAttribute(r.displayLabel());
            String cleanLang = sanitizeAttribute(r.languageCode());
            boolean useDefault = r.isDefault() && !defaultEmitted;
            if (useDefault) {
                defaultEmitted = true;
            }
            sb.append("#EXT-X-MEDIA:TYPE=AUDIO")
                    .append(",GROUP-ID=\"").append(AUDIO_GROUP_ID).append('"')
                    .append(",NAME=\"").append(cleanName).append('"')
                    .append(",LANGUAGE=\"").append(cleanLang).append('"')
                    .append(",DEFAULT=").append(useDefault ? "YES" : "NO")
                    .append(",AUTOSELECT=").append((useDefault || r.autoSelect()) ? "YES" : "NO")
                    .append(",URI=\"").append(cleanUri).append("\"\n");
        }

        for (VideoVariant variant : videoVariants) {
            if (variant.bandwidth() <= 0) {
                throw new IllegalArgumentException("Video variant bandwidth must be > 0.");
            }
            String rel = validateSafeRelativePlaylist(variant.relativePlaylistPath());
            String fullVideoUri = cdnBase + "/" + cleanVideoPrefix + rel;
            sb.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(variant.bandwidth());
            if (variant.averageBandwidth() != null
                    && variant.averageBandwidth() > 0L
                    && variant.averageBandwidth() <= variant.bandwidth()) {
                sb.append(",AVERAGE-BANDWIDTH=").append(variant.averageBandwidth());
            }
            if (variant.resolution() != null && !variant.resolution().isBlank()) {
                sb.append(",RESOLUTION=").append(sanitizeUnquoted(variant.resolution()));
            }
            if (variant.codecs() != null && !variant.codecs().isBlank()) {
                sb.append(",CODECS=\"").append(sanitizeAttribute(variant.codecs())).append('"');
            }
            sb.append(",AUDIO=\"").append(AUDIO_GROUP_ID).append("\"\n");
            sb.append(fullVideoUri).append('\n');
        }

        return sb.toString();
    }

    private static String validateHttpsUrlNoTrailingSlash(String raw, boolean allowDevWorker) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("CDN base URL cannot be blank.");
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.startsWith("https://")) {
            throw new IllegalArgumentException("Manifest URL must use https:// scheme.");
        }
        if (!allowDevWorker && trimmed.toLowerCase().contains(".r2.dev")) {
            throw new IllegalArgumentException("Manifest public CDN URL must not use r2.dev.");
        }
        return trimmed;
    }

    private static String validateVideoPrefix(String prefix) {
        if (prefix == null || prefix.isBlank() || prefix.startsWith("/") || !prefix.endsWith("/")) {
            throw new IllegalArgumentException("videoBasePrefix must be canonical relative prefix ending with '/'.");
        }
        if (prefix.contains("..") || prefix.contains("\\") || prefix.contains("\r") || prefix.contains("\n")) {
            throw new IllegalArgumentException("Unsafe characters in videoBasePrefix.");
        }
        return prefix;
    }

    private static String validateSafeManifestUri(String uri) {
        if (uri == null || uri.isBlank()) {
            throw new IllegalArgumentException("Manifest URI cannot be blank.");
        }
        String trimmed = uri.trim();
        if (!trimmed.startsWith("https://") || trimmed.contains("..") || trimmed.contains("\\")
                || trimmed.contains("\r") || trimmed.contains("\n") || trimmed.contains("\"")) {
            throw new IllegalArgumentException("Unsafe manifest rendition URI rejected.");
        }
        return trimmed;
    }

    private static String validateSafeRelativePlaylist(String rel) {
        if (rel == null || rel.isBlank() || rel.startsWith("/") || rel.contains("..")
                || rel.contains("\\") || rel.contains("\r") || rel.contains("\n")) {
            throw new IllegalArgumentException("Unsafe relative variant playlist path.");
        }
        return rel;
    }

    private static String sanitizeAttribute(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Manifest attribute value cannot be blank.");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"' || ch == '\r' || ch == '\n' || ch == '\0') {
                throw new IllegalArgumentException("Unsafe control/quote character in HLS manifest attribute.");
            }
        }
        return value.trim();
    }

    private static String sanitizeUnquoted(String value) {
        String s = sanitizeAttribute(value);
        if (s.contains(",") || s.contains(" ")) {
            throw new IllegalArgumentException("Invalid RESOLUTION format: " + s);
        }
        return s;
    }

    public record VideoVariant(
            long bandwidth,
            String resolution,
            String codecs,
            String relativePlaylistPath,
            Long averageBandwidth
    ) {
        public VideoVariant(
                long bandwidth,
                String resolution,
                String codecs,
                String relativePlaylistPath
        ) {
            this(bandwidth, resolution, codecs, relativePlaylistPath, null);
        }
    }

    public record AudioRendition(
            HlsStorageDestination destination,
            String languageCode,
            String displayLabel,
            boolean isDefault,
            boolean autoSelect,
            String uri
    ) {
    }
}
