package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.domain.StorageKey;

import java.util.List;
import java.util.Locale;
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
        return composeMaster(publicCdnBaseUrl, videoBasePrefix, videoVariants, authorizedAudioRenditions, true);
    }

    public String composeAuthorizedDynamicMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> authorizedAudioRenditions,
            boolean independentSegments
    ) {
        return composeMaster(publicCdnBaseUrl, videoBasePrefix, videoVariants, authorizedAudioRenditions, independentSegments);
    }

    /**
     * Composes a package-owned {@code VIDEO_ONLY} master manifest whose variants each reference
     * their own canonical immutable rendition prefix ({@code hls/r/<token>/playlist.m3u8} or
     * {@code objects/hls/renditions/.../playlist.m3u8}) under the approved public CDN origin.
     */
    public String composeSharedVideoOnlyMaster(
            String publicCdnBaseUrl,
            List<VideoVariant> videoVariants,
            boolean independentSegments
    ) {
        String cdnBase = validateHttpsUrlNoTrailingSlash(publicCdnBaseUrl, false);
        if (videoVariants == null || videoVariants.isEmpty()) {
            throw new IllegalArgumentException("At least one video variant is required for shared video master playlist.");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:7\n");
        if (independentSegments) {
            sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        }
        for (VideoVariant variant : videoVariants) {
            if (variant.bandwidth() <= 0) {
                throw new IllegalArgumentException("Video variant bandwidth must be > 0.");
            }
            if (variant.variantBasePrefix() == null || variant.variantBasePrefix().isBlank()) {
                throw new IllegalArgumentException(
                        "Shared video-only master requires canonical variantBasePrefix on every variant."
                );
            }
            String fullVideoUri = resolveVariantPlaylistUri(cdnBase, null, variant);
            appendStreamInf(sb, variant, false);
            sb.append('\n').append(fullVideoUri).append('\n');
        }
        return sb.toString();
    }

    /**
     * Composes a package-owned {@code VIDEO_ONLY} master manifest using canonical RFC 8216 relative
     * URIs from {@code packageBasePrefix} to each variant's immutable rendition prefix (e.g.,
     * {@code ../../r/<token>/playlist.m3u8} for V2 or {@code ../../../../renditions/.../playlist.m3u8}
     * for V1). Useful when CDN origin is not yet configured or for local multi-prefix verification.
     */
    public String composeSharedVideoOnlyMasterRelative(
            String packageBasePrefix,
            List<VideoVariant> videoVariants,
            boolean independentSegments
    ) {
        String cleanPkgPrefix = validateVideoPrefix(packageBasePrefix);
        if (videoVariants == null || videoVariants.isEmpty()) {
            throw new IllegalArgumentException("At least one video variant is required for shared video master playlist.");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:7\n");
        if (independentSegments) {
            sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        }
        for (VideoVariant variant : videoVariants) {
            if (variant.bandwidth() <= 0) {
                throw new IllegalArgumentException("Video variant bandwidth must be > 0.");
            }
            if (variant.variantBasePrefix() == null || variant.variantBasePrefix().isBlank()) {
                throw new IllegalArgumentException(
                        "Shared video-only master requires canonical variantBasePrefix on every variant."
                );
            }
            String rel = validateSafeRelativePlaylist(variant.relativePlaylistPath());
            if (!"playlist.m3u8".equals(rel)) {
                throw new IllegalArgumentException(
                        "Immutable rendition variant must reference canonical flat 'playlist.m3u8', got: " + rel
                );
            }
            var parsedRendition = HlsPackageKeyValidator.parseAndValidateRenditionPrefix(
                    StorageKey.of(variant.variantBasePrefix().trim())
            );
            String relativeUri = relativizeStoragePrefix(cleanPkgPrefix, parsedRendition.renditionPrefix().value() + rel);
            appendStreamInf(sb, variant, false);
            sb.append('\n').append(relativeUri).append('\n');
        }
        return sb.toString();
    }

    private static String relativizeStoragePrefix(String fromDirectoryPrefix, String targetObjectKey) {
        String[] fromParts = fromDirectoryPrefix.substring(0, fromDirectoryPrefix.length() - 1).split("/");
        String[] targetParts = targetObjectKey.split("/");
        int common = 0;
        while (common < fromParts.length && common < targetParts.length - 1
                && fromParts[common].equals(targetParts[common])) {
            common++;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = common; i < fromParts.length; i++) {
            sb.append("../");
        }
        for (int i = common; i < targetParts.length; i++) {
            if (i > common) {
                sb.append('/');
            }
            sb.append(targetParts[i]);
        }
        return sb.toString();
    }

    private String composeMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> audioRenditions
    ) {
        return composeMaster(publicCdnBaseUrl, videoBasePrefix, videoVariants, audioRenditions, true);
    }

    private String composeMaster(
            String publicCdnBaseUrl,
            String videoBasePrefix,
            List<VideoVariant> videoVariants,
            List<AudioRendition> audioRenditions,
            boolean independentSegments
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
        if (independentSegments) {
            sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        }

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
            String fullVideoUri = resolveVariantPlaylistUri(cdnBase, cleanVideoPrefix, variant);
            appendStreamInf(sb, variant, true);
            sb.append('\n').append(fullVideoUri).append('\n');
        }

        return sb.toString();
    }

    private static String resolveVariantPlaylistUri(
            String cdnBase,
            String fallbackPackagePrefix,
            VideoVariant variant
    ) {
        String rel = validateSafeRelativePlaylist(variant.relativePlaylistPath());
        if (variant.variantBasePrefix() != null && !variant.variantBasePrefix().isBlank()) {
            String rawVariantPrefix = variant.variantBasePrefix().trim();
            var parsedRendition = HlsPackageKeyValidator.parseAndValidateRenditionPrefix(StorageKey.of(rawVariantPrefix));
            if (!"playlist.m3u8".equals(rel)) {
                throw new IllegalArgumentException(
                        "Immutable rendition variant must reference canonical flat 'playlist.m3u8', got: " + rel
                );
            }
            return cdnBase + "/" + parsedRendition.renditionPrefix().value() + rel;
        }
        return cdnBase + "/" + fallbackPackagePrefix + rel;
    }

    private static void appendStreamInf(StringBuilder sb, VideoVariant variant, boolean includeAudioGroup) {
        sb.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(variant.bandwidth());
        if (variant.averageBandwidth() != null
                && variant.averageBandwidth() > 0L
                && variant.averageBandwidth() <= variant.bandwidth()) {
            sb.append(",AVERAGE-BANDWIDTH=").append(variant.averageBandwidth());
        }
        if (variant.resolution() != null && !variant.resolution().isBlank()) {
            sb.append(",RESOLUTION=").append(sanitizeUnquoted(variant.resolution()));
        }
        if (variant.frameRate() != null && Double.isFinite(variant.frameRate()) && variant.frameRate() > 0.0) {
            sb.append(",FRAME-RATE=").append(String.format(Locale.ROOT, "%.3f", variant.frameRate()));
        }
        if (variant.codecs() != null && !variant.codecs().isBlank()) {
            sb.append(",CODECS=\"").append(sanitizeAttribute(variant.codecs())).append('"');
        }
        if (includeAudioGroup) {
            sb.append(",AUDIO=\"").append(AUDIO_GROUP_ID).append('"');
        }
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
            Long averageBandwidth,
            String variantBasePrefix,
            Double frameRate
    ) {
        public VideoVariant(
                long bandwidth,
                String resolution,
                String codecs,
                String relativePlaylistPath
        ) {
            this(bandwidth, resolution, codecs, relativePlaylistPath, null, null, null);
        }

        public VideoVariant(
                long bandwidth,
                String resolution,
                String codecs,
                String relativePlaylistPath,
                Long averageBandwidth
        ) {
            this(bandwidth, resolution, codecs, relativePlaylistPath, averageBandwidth, null, null);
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
