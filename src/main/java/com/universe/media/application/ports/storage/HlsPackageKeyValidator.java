package com.universe.media.application.ports.storage;

import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageKeyAllocation;
import com.universe.media.domain.StorageProviderId;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authoritative validator for dedicated HLS package prefixes, immutable identity bindings,
 * trusted provider/bucket destinations, safe relative artifact paths, and narrow purge scopes.
 */
public final class HlsPackageKeyValidator {

    public static final StorageProviderId REQUIRED_PROVIDER_ID = StorageProviderId.of("r2-hls");
    public static final String PREFIX_ROOT = "objects/hls/";
    public static final String VIDEO_PREFIX_ROOT = "objects/hls/video/";
    public static final String AUDIO_PREFIX_ROOT = "objects/hls/audio/";
    public static final String RENDITION_PREFIX_ROOT = "objects/hls/renditions/";
    public static final String V2_PREFIX_ROOT = "hls/";
    public static final String V2_VIDEO_PREFIX_ROOT = "hls/v/";
    public static final String V2_AUDIO_PREFIX_ROOT = "hls/a/";
    public static final String V2_RENDITION_PREFIX_ROOT = "hls/r/";
    public static final Set<String> APPROVED_VIDEO_TIERS = Set.of("720p", "1080p", "2160p", "source");
    public static final int MAX_STORAGE_KEY_LENGTH = 500;

    public static final MimeType MIME_HLS_PLAYLIST = MimeType.of("application/vnd.apple.mpegurl");
    public static final MimeType MIME_FMP4_INIT = MimeType.of("video/mp4");
    public static final MimeType MIME_FMP4_SEGMENT = MimeType.of("video/iso.segment");
    public static final MimeType MIME_AUDIO_FMP4_INIT = MimeType.of("audio/mp4");
    public static final MimeType MIME_AUDIO_FMP4_SEGMENT = MimeType.of("audio/mp4");

    private static final String CANONICAL_LOWER_UUID_REGEX =
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern CANONICAL_PREFIX_PATTERN = Pattern.compile(
            "^objects/hls/(" + CANONICAL_LOWER_UUID_REGEX + ")/v([1-9][0-9]*)/(" + CANONICAL_LOWER_UUID_REGEX + ")/$"
    );
    private static final Pattern VIDEO_ONLY_PREFIX_PATTERN = Pattern.compile(
            "^objects/hls/video/(" + CANONICAL_LOWER_UUID_REGEX + ")/v([1-9][0-9]*)/(" + CANONICAL_LOWER_UUID_REGEX + ")/$"
    );
    private static final Pattern AUDIO_ONLY_PREFIX_PATTERN = Pattern.compile(
            "^objects/hls/audio/(" + CANONICAL_LOWER_UUID_REGEX + ")/v([1-9][0-9]*)/(" + CANONICAL_LOWER_UUID_REGEX + ")/$"
    );
    private static final Pattern V2_VIDEO_ONLY_PREFIX_PATTERN = Pattern.compile(
            "^hls/v/(" + HlsCompactPackageToken.CANONICAL_TOKEN_REGEX + ")/$"
    );
    private static final Pattern V2_AUDIO_ONLY_PREFIX_PATTERN = Pattern.compile(
            "^hls/a/(" + HlsCompactPackageToken.CANONICAL_TOKEN_REGEX + ")/$"
    );
    private static final Pattern V1_RENDITION_PREFIX_PATTERN = Pattern.compile(
            "^objects/hls/renditions/(" + CANONICAL_LOWER_UUID_REGEX + ")/v([1-9][0-9]*)/(" + CANONICAL_LOWER_UUID_REGEX + ")/$"
    );
    private static final Pattern V2_RENDITION_PREFIX_PATTERN = Pattern.compile(
            "^hls/r/(" + HlsCompactPackageToken.CANONICAL_TOKEN_REGEX + ")/$"
    );
    private static final Pattern SAFE_INIT_NAME_PATTERN = Pattern.compile("^init[a-zA-Z0-9_-]*\\.mp4$");
    private static final Pattern SAFE_SEGMENT_NAME_PATTERN = Pattern.compile("^seg_[0-9]+\\.m4s$");

    public record ParsedCanonicalPrefix(
            UUID assetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageKey basePrefix,
            StorageKey masterManifestKey
    ) {
    }

    public record ParsedTypedPrefix(
            HlsPackageMode packageMode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid,
            StorageKey basePrefix,
            StorageKey entryManifestKey,
            HlsStorageKeyFormat keyFormat
    ) {
    }

    public record ParsedRenditionPrefix(
            UUID assetId,
            int versionNumber,
            UUID renditionUuid,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            HlsStorageKeyFormat keyFormat
    ) {
    }

    public record ValidatedArtifactClassification(
            String relativePath,
            HlsArtifactType artifactType,
            MimeType contentType,
            HlsUploadStage uploadStage
    ) {
    }

    private HlsPackageKeyValidator() {
    }

    public static void validateRequiredProvider(StorageProviderId providerId) {
        Objects.requireNonNull(providerId, "StorageProviderId cannot be null.");
        if (!REQUIRED_PROVIDER_ID.equals(providerId)) {
            throw new IllegalArgumentException(
                    "HLS artifact operations require provider '" + REQUIRED_PROVIDER_ID.value()
                            + "', rejected: '" + providerId.value() + "'."
            );
        }
    }

    public static String validateBucketName(String bucketName) {
        if (bucketName == null || bucketName.isBlank()) {
            throw new IllegalArgumentException("HLS storage bucket name cannot be blank.");
        }
        String trimmed = bucketName.trim();
        if (StorageKeyAllocation.CANONICAL_BUCKETLESS_SENTINEL.equalsIgnoreCase(trimmed)) {
            throw new IllegalArgumentException(
                    "HLS storage bucket name cannot use bucketless sentinel '" + StorageKeyAllocation.CANONICAL_BUCKETLESS_SENTINEL + "'."
            );
        }
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..") || hasControlOrWhitespace(trimmed)) {
            throw new IllegalArgumentException("Invalid HLS storage bucket name: " + trimmed);
        }
        return trimmed;
    }

    public static String validateTrustedDestination(
            StorageProviderId providerId,
            String suppliedBucketName,
            String configuredTrustedBucket
    ) {
        validateRequiredProvider(providerId);
        String trusted = validateBucketName(configuredTrustedBucket);
        String supplied = validateBucketName(suppliedBucketName);
        if (!trusted.equals(supplied)) {
            throw new IllegalArgumentException(
                    "HLS bucket mismatch: supplied='" + supplied + "', expected configured bucket='" + trusted + "'."
            );
        }
        return trusted;
    }

    public static StorageKey buildCanonicalPrefix(UUID assetId, int sourceVersionNumber, UUID packageUuid) {
        return buildCanonicalPrefix(HlsPackageMode.COMBINED_LEGACY, assetId, sourceVersionNumber, packageUuid);
    }

    public static StorageKey buildCanonicalPrefix(
            HlsPackageMode mode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid
    ) {
        return buildCanonicalPrefix(mode, assetId, versionNumber, packageUuid, HlsStorageKeyFormat.V1);
    }

    public static StorageKey buildCanonicalPrefix(
            HlsPackageMode mode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid,
            HlsStorageKeyFormat keyFormat
    ) {
        Objects.requireNonNull(mode, "HlsPackageMode cannot be null.");
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        if (versionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1, got: " + versionNumber);
        }
        Objects.requireNonNull(packageUuid, "packageUuid cannot be null.");
        HlsStorageKeyFormat effectiveFormat = keyFormat != null ? keyFormat : HlsStorageKeyFormat.V1;
        if (effectiveFormat == HlsStorageKeyFormat.V2) {
            String compactToken = HlsCompactPackageToken.encode(packageUuid);
            return switch (mode) {
                case VIDEO_ONLY -> StorageKey.of(V2_VIDEO_PREFIX_ROOT + compactToken + "/");
                case AUDIO_ONLY -> StorageKey.of(V2_AUDIO_PREFIX_ROOT + compactToken + "/");
                case COMBINED_LEGACY -> throw new IllegalArgumentException(
                        "Compact V2 storage keys are supported only for VIDEO_ONLY and AUDIO_ONLY packages, not COMBINED_LEGACY."
                );
            };
        }
        String root = switch (mode) {
            case COMBINED_LEGACY -> PREFIX_ROOT;
            case VIDEO_ONLY -> VIDEO_PREFIX_ROOT;
            case AUDIO_ONLY -> AUDIO_PREFIX_ROOT;
        };
        String canonical = root
                + assetId.toString().toLowerCase(java.util.Locale.ROOT)
                + "/v" + versionNumber
                + "/" + packageUuid.toString().toLowerCase(java.util.Locale.ROOT) + "/";
        return StorageKey.of(canonical);
    }

    public static boolean isAllowedPublicTextArtifactKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank() || hasControlOrWhitespace(rawKey)
                || rawKey.contains("..") || rawKey.contains("\\")) {
            return false;
        }
        if (rawKey.startsWith(PREFIX_ROOT) || rawKey.startsWith("objects/subtitles/")) {
            return true;
        }
        if (rawKey.startsWith(V2_VIDEO_PREFIX_ROOT) || rawKey.startsWith(V2_AUDIO_PREFIX_ROOT)) {
            int rootLen = V2_VIDEO_PREFIX_ROOT.length(); // both "hls/v/" and "hls/a/" are 6 chars
            int slashAfterToken = rawKey.indexOf('/', rootLen);
            if (slashAfterToken <= rootLen || slashAfterToken == rawKey.length() - 1) {
                return false;
            }
            String token = rawKey.substring(rootLen, slashAfterToken);
            return HlsCompactPackageToken.isCanonical(token);
        }
        return false;
    }

    public static ParsedCanonicalPrefix parseAndValidateCanonicalPrefix(StorageKey basePrefix) {
        ParsedTypedPrefix parsed = parseAndValidateCanonicalPrefix(HlsPackageMode.COMBINED_LEGACY, basePrefix);
        return new ParsedCanonicalPrefix(
                parsed.assetId(),
                parsed.versionNumber(),
                parsed.packageUuid(),
                parsed.basePrefix(),
                parsed.entryManifestKey()
        );
    }

    public static ParsedTypedPrefix parseAndValidateCanonicalPrefix(HlsPackageMode mode, StorageKey basePrefix) {
        Objects.requireNonNull(mode, "HlsPackageMode cannot be null.");
        Objects.requireNonNull(basePrefix, "basePrefix cannot be null.");
        String raw = basePrefix.value();
        rejectUnsafeCharacters(raw, "HLS basePrefix");
        if (isSharedRenditionPrefix(raw)) {
            throw new IllegalArgumentException(
                    "Shared immutable rendition prefix cannot be used as an exclusive package prefix (mode "
                            + mode + "): " + raw
            );
        }
        if (raw.startsWith("/") || !raw.endsWith("/")) {
            throw new IllegalArgumentException(
                    "HLS basePrefix must not start with '/' and must end with '/': " + raw
            );
        }
        Pattern v1Pattern = patternForMode(mode);
        Matcher v1Matcher = v1Pattern.matcher(raw);
        if (v1Matcher.matches()) {
            UUID assetId = UUID.fromString(v1Matcher.group(1));
            int version;
            try {
                version = Integer.parseInt(v1Matcher.group(2));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid sourceVersionNumber in HLS basePrefix: " + raw, e);
            }
            if (version < 1) {
                throw new IllegalArgumentException("sourceVersionNumber must be >= 1 in HLS basePrefix: " + raw);
            }
            UUID packageUuid = UUID.fromString(v1Matcher.group(3));
            String entryManifestRel = mode == HlsPackageMode.AUDIO_ONLY ? "playlist.m3u8" : "master.m3u8";
            StorageKey entryManifestKey = buildAndValidateObjectKey(mode, basePrefix, entryManifestRel);
            return new ParsedTypedPrefix(mode, assetId, version, packageUuid, basePrefix, entryManifestKey, HlsStorageKeyFormat.V1);
        }

        Pattern v2Pattern = v2PatternForModeOrNull(mode);
        if (v2Pattern != null) {
            Matcher v2Matcher = v2Pattern.matcher(raw);
            if (v2Matcher.matches()) {
                UUID packageUuid = HlsCompactPackageToken.decodeStrict(v2Matcher.group(1));
                String entryManifestRel = mode == HlsPackageMode.AUDIO_ONLY ? "playlist.m3u8" : "master.m3u8";
                StorageKey entryManifestKey = buildAndValidateObjectKey(mode, basePrefix, entryManifestRel);
                return new ParsedTypedPrefix(mode, null, 0, packageUuid, basePrefix, entryManifestKey, HlsStorageKeyFormat.V2);
            }
        }

        throw new IllegalArgumentException(
                "HLS basePrefix for mode " + mode + " does not match canonical V1 or V2 pattern, got: " + raw
        );
    }

    public static ParsedCanonicalPrefix validatePrefixMatchesIdentity(
            UUID assetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageKey suppliedBasePrefix
    ) {
        ParsedTypedPrefix parsed = validatePrefixMatchesIdentity(
                HlsPackageMode.COMBINED_LEGACY, assetId, sourceVersionNumber, packageUuid, suppliedBasePrefix
        );
        return new ParsedCanonicalPrefix(
                parsed.assetId(),
                parsed.versionNumber(),
                parsed.packageUuid(),
                parsed.basePrefix(),
                parsed.entryManifestKey()
        );
    }

    public static ParsedTypedPrefix validatePrefixMatchesIdentity(
            HlsPackageMode mode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid,
            StorageKey suppliedBasePrefix
    ) {
        ParsedTypedPrefix parsed = parseAndValidateCanonicalPrefix(mode, suppliedBasePrefix);
        StorageKey expected = buildCanonicalPrefix(mode, assetId, versionNumber, packageUuid, parsed.keyFormat());
        if (!expected.equals(parsed.basePrefix())) {
            throw new IllegalArgumentException(
                    "HLS basePrefix does not match package identity: expected='" + expected.value()
                            + "', supplied='" + suppliedBasePrefix.value() + "'."
            );
        }
        return parsed;
    }

    public static ParsedCanonicalPrefix validatePurgeScope(
            StorageProviderId providerId,
            String bucketName,
            StorageKey validatedBasePrefix
    ) {
        validateRequiredProvider(providerId);
        validateBucketName(bucketName);
        return parseAndValidateCanonicalPrefix(validatedBasePrefix);
    }

    public static ParsedCanonicalPrefix validatePurgeScope(
            StorageProviderId providerId,
            String suppliedBucketName,
            String configuredTrustedBucket,
            StorageKey validatedBasePrefix
    ) {
        validateTrustedDestination(providerId, suppliedBucketName, configuredTrustedBucket);
        return parseAndValidateCanonicalPrefix(validatedBasePrefix);
    }

    public static ValidatedArtifactClassification validateAndClassifyRelativePath(String relativePath) {
        return validateAndClassifyRelativePath(HlsPackageMode.COMBINED_LEGACY, relativePath);
    }

    public static ValidatedArtifactClassification validateAndClassifyRelativePath(
            HlsPackageMode mode,
            String relativePath
    ) {
        Objects.requireNonNull(mode, "HlsPackageMode cannot be null.");
        if (relativePath == null || relativePath.isEmpty()) {
            throw new IllegalArgumentException("HLS relative artifact path cannot be null or empty.");
        }
        rejectUnsafeCharacters(relativePath, "HLS relative artifact path");
        if (relativePath.startsWith("/") || relativePath.endsWith("/") || relativePath.contains("//")) {
            throw new IllegalArgumentException("Malformed HLS relative artifact path: " + relativePath);
        }

        String[] parts = relativePath.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part) || part.startsWith(".")) {
                throw new IllegalArgumentException("Unsafe or hidden path segment in HLS artifact path: " + relativePath);
            }
        }

        if (mode == HlsPackageMode.AUDIO_ONLY) {
            if (parts.length != 1) {
                throw new IllegalArgumentException(
                        "AUDIO_ONLY package allows only root rendition files (playlist.m3u8, init*.mp4, seg_*.m4s), got: "
                                + relativePath
                );
            }
            return classifyAudioOnlyFile(relativePath, parts[0]);
        }

        if ("master.m3u8".equals(relativePath)) {
            return new ValidatedArtifactClassification(
                    relativePath,
                    HlsArtifactType.MASTER_MANIFEST,
                    MIME_HLS_PLAYLIST,
                    HlsUploadStage.STAGE_3_MASTER_MANIFEST
            );
        }

        // Compact V2 VIDEO_ONLY layout: <tier>/<file> (e.g., 1080p/playlist.m3u8, 1080p/seg_00001.m4s)
        if (mode == HlsPackageMode.VIDEO_ONLY && parts.length == 2) {
            String renditionDir = parts[0];
            String fileName = parts[1];
            if (!APPROVED_VIDEO_TIERS.contains(renditionDir)) {
                throw new IllegalArgumentException("Unapproved HLS video tier '" + renditionDir + "' in: " + relativePath);
            }
            return classifyMediaRenditionFile(relativePath, fileName, false);
        }

        if (parts.length != 3) {
            throw new IllegalArgumentException("Unsupported HLS artifact path layout: " + relativePath);
        }

        String rootFolder = parts[0];
        String renditionDir = parts[1];
        String fileName = parts[2];

        if ("video".equals(rootFolder)) {
            if (!APPROVED_VIDEO_TIERS.contains(renditionDir)) {
                throw new IllegalArgumentException("Unapproved HLS video tier '" + renditionDir + "' in: " + relativePath);
            }
            return classifyMediaRenditionFile(relativePath, fileName, false);
        }
        if ("audio".equals(rootFolder)) {
            if (mode == HlsPackageMode.VIDEO_ONLY) {
                throw new IllegalArgumentException("VIDEO_ONLY package must not contain audio artifacts: " + relativePath);
            }
            if (!"main".equals(renditionDir)) {
                throw new IllegalArgumentException("Only single shared 'audio/main' rendition is allowed, got: " + relativePath);
            }
            return classifyMediaRenditionFile(relativePath, fileName, false);
        }

        throw new IllegalArgumentException("Unsupported HLS root directory in path: " + relativePath);
    }

    public static StorageKey buildAndValidateObjectKey(StorageKey validatedBasePrefix, String relativePath) {
        return buildAndValidateObjectKey(HlsPackageMode.COMBINED_LEGACY, validatedBasePrefix, relativePath);
    }

    public static StorageKey buildAndValidateObjectKey(
            HlsPackageMode mode,
            StorageKey validatedBasePrefix,
            String relativePath
    ) {
        Objects.requireNonNull(mode, "HlsPackageMode cannot be null.");
        Objects.requireNonNull(validatedBasePrefix, "validatedBasePrefix cannot be null.");
        String prefix = validatedBasePrefix.value();
        rejectUnsafeCharacters(prefix, "HLS basePrefix");
        boolean matchesV1 = patternForMode(mode).matcher(prefix).matches();
        Pattern v2Pattern = v2PatternForModeOrNull(mode);
        boolean matchesV2 = false;
        if (!matchesV1 && v2Pattern != null) {
            Matcher v2Matcher = v2Pattern.matcher(prefix);
            if (v2Matcher.matches() && HlsCompactPackageToken.isCanonical(v2Matcher.group(1))) {
                matchesV2 = true;
            }
        }
        if (!matchesV1 && !matchesV2) {
            throw new IllegalArgumentException("Invalid canonical HLS basePrefix for mode " + mode + ": " + prefix);
        }
        ValidatedArtifactClassification classified = validateAndClassifyRelativePath(mode, relativePath);
        String fullKey = prefix + classified.relativePath();
        if (fullKey.length() > MAX_STORAGE_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Combined HLS StorageKey exceeds max length (" + MAX_STORAGE_KEY_LENGTH + "): " + fullKey.length()
            );
        }
        return StorageKey.of(fullKey);
    }

    /**
     * Recomputes the exact canonical object key from {@code validatedBasePrefix} and {@code relativePath}
     * and enforces exact equality with {@code suppliedObjectKey}, rejecting extra segments or shadow paths.
     */
    public static StorageKey validateExactObjectKey(
            StorageKey validatedBasePrefix,
            String relativePath,
            StorageKey suppliedObjectKey
    ) {
        return validateExactObjectKey(HlsPackageMode.COMBINED_LEGACY, validatedBasePrefix, relativePath, suppliedObjectKey);
    }

    public static StorageKey validateExactObjectKey(
            HlsPackageMode mode,
            StorageKey validatedBasePrefix,
            String relativePath,
            StorageKey suppliedObjectKey
    ) {
        Objects.requireNonNull(suppliedObjectKey, "suppliedObjectKey cannot be null.");
        StorageKey expected = buildAndValidateObjectKey(mode, validatedBasePrefix, relativePath);
        if (!expected.equals(suppliedObjectKey)) {
            throw new IllegalArgumentException(
                    "HLS objectKey does not match canonical prefix + relativePath: expected='"
                            + expected.value() + "', supplied='" + suppliedObjectKey.value() + "'."
            );
        }
        return expected;
    }

    /**
     * Validates a standalone descriptor key against {@code relativePath} by deriving its exact
     * leading package prefix and verifying it matches the strict canonical prefix pattern.
     */
    public static ParsedCanonicalPrefix validateStandaloneObjectKey(StorageKey objectKey, String relativePath) {
        ParsedTypedPrefix parsed = validateStandaloneObjectKey(HlsPackageMode.COMBINED_LEGACY, objectKey, relativePath);
        return new ParsedCanonicalPrefix(
                parsed.assetId(),
                parsed.versionNumber(),
                parsed.packageUuid(),
                parsed.basePrefix(),
                parsed.entryManifestKey()
        );
    }

    public static ParsedTypedPrefix validateStandaloneObjectKey(
            HlsPackageMode mode,
            StorageKey objectKey,
            String relativePath
    ) {
        Objects.requireNonNull(objectKey, "objectKey cannot be null.");
        ValidatedArtifactClassification classified = validateAndClassifyRelativePath(mode, relativePath);
        String rawKey = objectKey.value();
        String expectedTail = "/" + classified.relativePath();
        if (!rawKey.endsWith(expectedTail)) {
            throw new IllegalArgumentException(
                    "HLS objectKey '" + rawKey + "' does not end with '" + expectedTail + "'."
            );
        }
        String candidatePrefix = rawKey.substring(0, rawKey.length() - classified.relativePath().length());
        if (candidatePrefix.isEmpty()) {
            throw new IllegalArgumentException("HLS objectKey missing canonical package prefix: " + rawKey);
        }
        ParsedTypedPrefix parsed = parseAndValidateCanonicalPrefix(mode, StorageKey.of(candidatePrefix));
        validateExactObjectKey(mode, parsed.basePrefix(), classified.relativePath(), objectKey);
        return parsed;
    }

    /**
     * Returns {@code true} if {@code rawKeyOrPrefix} resides under a shared immutable video rendition
     * namespace ({@code hls/r/} or {@code objects/hls/renditions/}).
     */
    public static boolean isSharedRenditionPrefix(String rawKeyOrPrefix) {
        if (rawKeyOrPrefix == null || rawKeyOrPrefix.isBlank()) {
            return false;
        }
        return rawKeyOrPrefix.startsWith(V2_RENDITION_PREFIX_ROOT)
                || rawKeyOrPrefix.startsWith(RENDITION_PREFIX_ROOT);
    }

    /**
     * Builds a canonical immutable video rendition prefix strictly disjoint from all legacy combined,
     * VIDEO_ONLY, and AUDIO_ONLY package prefixes.
     */
    public static StorageKey buildRenditionPrefix(
            UUID assetId,
            int versionNumber,
            UUID renditionUuid,
            HlsStorageKeyFormat keyFormat
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        if (versionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1, got: " + versionNumber);
        }
        Objects.requireNonNull(renditionUuid, "renditionUuid cannot be null.");
        HlsStorageKeyFormat effectiveFormat = keyFormat != null ? keyFormat : HlsStorageKeyFormat.V2;
        if (effectiveFormat == HlsStorageKeyFormat.V2) {
            String compactToken = HlsCompactPackageToken.encode(renditionUuid);
            return StorageKey.of(V2_RENDITION_PREFIX_ROOT + compactToken + "/");
        }
        String canonical = RENDITION_PREFIX_ROOT
                + assetId.toString().toLowerCase(java.util.Locale.ROOT)
                + "/v" + versionNumber
                + "/" + renditionUuid.toString().toLowerCase(java.util.Locale.ROOT) + "/";
        return StorageKey.of(canonical);
    }

    /**
     * Parses and validates an immutable shared video rendition prefix ({@code hls/r/<token>/}
     * or {@code objects/hls/renditions/<assetId>/v<ver>/<renditionUuid>/}).
     */
    public static ParsedRenditionPrefix parseAndValidateRenditionPrefix(StorageKey renditionPrefix) {
        Objects.requireNonNull(renditionPrefix, "renditionPrefix cannot be null.");
        String raw = renditionPrefix.value();
        rejectUnsafeCharacters(raw, "HLS renditionPrefix");
        if (raw.startsWith("/") || !raw.endsWith("/")) {
            throw new IllegalArgumentException(
                    "HLS renditionPrefix must not start with '/' and must end with '/': " + raw
            );
        }
        Matcher v2Matcher = V2_RENDITION_PREFIX_PATTERN.matcher(raw);
        if (v2Matcher.matches()) {
            UUID renditionUuid = HlsCompactPackageToken.decodeStrict(v2Matcher.group(1));
            StorageKey playlistKey = buildAndValidateRenditionObjectKey(renditionPrefix, "playlist.m3u8");
            StorageKey initKey = buildAndValidateRenditionObjectKey(renditionPrefix, "init.mp4");
            return new ParsedRenditionPrefix(
                    null, 0, renditionUuid, renditionPrefix, playlistKey, initKey, HlsStorageKeyFormat.V2
            );
        }
        Matcher v1Matcher = V1_RENDITION_PREFIX_PATTERN.matcher(raw);
        if (v1Matcher.matches()) {
            UUID assetId = UUID.fromString(v1Matcher.group(1));
            int version;
            try {
                version = Integer.parseInt(v1Matcher.group(2));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid sourceVersionNumber in HLS renditionPrefix: " + raw, e);
            }
            if (version < 1) {
                throw new IllegalArgumentException("sourceVersionNumber must be >= 1 in HLS renditionPrefix: " + raw);
            }
            UUID renditionUuid = UUID.fromString(v1Matcher.group(3));
            StorageKey playlistKey = buildAndValidateRenditionObjectKey(renditionPrefix, "playlist.m3u8");
            StorageKey initKey = buildAndValidateRenditionObjectKey(renditionPrefix, "init.mp4");
            return new ParsedRenditionPrefix(
                    assetId, version, renditionUuid, renditionPrefix, playlistKey, initKey, HlsStorageKeyFormat.V1
            );
        }
        throw new IllegalArgumentException(
                "HLS renditionPrefix does not match canonical V1 or V2 rendition namespace, got: " + raw
        );
    }

    public static ParsedRenditionPrefix validateRenditionPrefixMatchesIdentity(
            UUID assetId,
            int versionNumber,
            UUID renditionUuid,
            StorageKey suppliedPrefix
    ) {
        ParsedRenditionPrefix parsed = parseAndValidateRenditionPrefix(suppliedPrefix);
        StorageKey expected = buildRenditionPrefix(assetId, versionNumber, renditionUuid, parsed.keyFormat());
        if (!expected.equals(parsed.renditionPrefix())) {
            throw new IllegalArgumentException(
                    "HLS renditionPrefix does not match rendition identity: expected='" + expected.value()
                            + "', supplied='" + suppliedPrefix.value() + "'."
            );
        }
        return parsed;
    }

    /**
     * Authoritative trust-boundary validator establishing canonical physical ownership of an immutable
     * video rendition: verifies required provider, non-sentinel bucket name, canonical rendition prefix
     * identity match (V1 asset/version/UUID or V2 compact UUID token), canonical playlist key, and
     * canonical flat initialization segment key under the same prefix.
     */
    public static ParsedRenditionPrefix validateRenditionOwnership(
            UUID assetId,
            int versionNumber,
            UUID renditionUuid,
            StorageProviderId providerId,
            String bucketName,
            StorageKey suppliedPrefix,
            StorageKey suppliedPlaylistKey,
            StorageKey suppliedInitSegmentKey
    ) {
        validateRequiredProvider(providerId);
        validateBucketName(bucketName);
        Objects.requireNonNull(suppliedPrefix, "suppliedPrefix cannot be null.");
        Objects.requireNonNull(suppliedPlaylistKey, "suppliedPlaylistKey cannot be null.");
        Objects.requireNonNull(suppliedInitSegmentKey, "suppliedInitSegmentKey cannot be null.");

        if (!isSharedRenditionPrefix(suppliedPrefix.value())) {
            throw new IllegalArgumentException(
                    "Physical rendition ownership requires a dedicated immutable rendition prefix (hls/r/ or objects/hls/renditions/), got: "
                            + suppliedPrefix.value()
            );
        }

        ParsedRenditionPrefix parsed = validateRenditionPrefixMatchesIdentity(
                assetId, versionNumber, renditionUuid, suppliedPrefix
        );

        StorageKey expectedPlaylistKey = buildAndValidateRenditionObjectKey(parsed.renditionPrefix(), "playlist.m3u8");
        if (!expectedPlaylistKey.equals(suppliedPlaylistKey)) {
            throw new IllegalArgumentException(
                    "HLS rendition playlistKey does not match canonical prefix playlist: expected='"
                            + expectedPlaylistKey.value() + "', supplied='" + suppliedPlaylistKey.value() + "'."
            );
        }

        String rawInit = suppliedInitSegmentKey.value();
        String prefixVal = parsed.renditionPrefix().value();
        if (!rawInit.startsWith(prefixVal) || rawInit.length() <= prefixVal.length()) {
            throw new IllegalArgumentException(
                    "HLS rendition initSegmentKey must reside strictly under renditionPrefix: " + rawInit
            );
        }
        String initFileName = rawInit.substring(prefixVal.length());
        StorageKey validatedInit = buildAndValidateRenditionObjectKey(parsed.renditionPrefix(), initFileName);
        if (!SAFE_INIT_NAME_PATTERN.matcher(initFileName).matches() || !validatedInit.equals(suppliedInitSegmentKey)) {
            throw new IllegalArgumentException(
                    "HLS rendition initSegmentKey must be a canonical flat init*.mp4 object under renditionPrefix: " + rawInit
            );
        }
        return parsed;
    }

    /**
     * Validates that every relative object path in a rendition's object inventory stays strictly
     * inside its authorized immutable rendition prefix.
     */
    public static void validateRenditionInventoryRelativePaths(
            StorageKey validatedRenditionPrefix,
            java.util.Collection<String> relativePaths
    ) {
        Objects.requireNonNull(validatedRenditionPrefix, "validatedRenditionPrefix cannot be null.");
        if (relativePaths == null || relativePaths.isEmpty()) {
            throw new IllegalArgumentException("Rendition object inventory cannot be empty.");
        }
        for (String rel : relativePaths) {
            buildAndValidateRenditionObjectKey(validatedRenditionPrefix, rel);
        }
    }

    /**
     * Builds and validates a flat object key strictly within an immutable rendition prefix.
     * Allows only {@code playlist.m3u8}, {@code init*.mp4}, and {@code seg_*.m4s}; rejects subdirectories and traversal.
     */
    public static StorageKey buildAndValidateRenditionObjectKey(
            StorageKey validatedRenditionPrefix,
            String fileName
    ) {
        Objects.requireNonNull(validatedRenditionPrefix, "validatedRenditionPrefix cannot be null.");
        String prefix = validatedRenditionPrefix.value();
        rejectUnsafeCharacters(prefix, "HLS renditionPrefix");
        boolean matchesV2 = false;
        Matcher v2Matcher = V2_RENDITION_PREFIX_PATTERN.matcher(prefix);
        if (v2Matcher.matches() && HlsCompactPackageToken.isCanonical(v2Matcher.group(1))) {
            matchesV2 = true;
        }
        boolean matchesV1 = !matchesV2 && V1_RENDITION_PREFIX_PATTERN.matcher(prefix).matches();
        if (!matchesV2 && !matchesV1) {
            throw new IllegalArgumentException("Invalid canonical HLS renditionPrefix: " + prefix);
        }
        if (fileName == null || fileName.isEmpty()) {
            throw new IllegalArgumentException("HLS rendition filename cannot be null or empty.");
        }
        rejectUnsafeCharacters(fileName, "HLS rendition filename");
        if (fileName.contains("/") || ".".equals(fileName) || "..".equals(fileName) || fileName.startsWith(".")) {
            throw new IllegalArgumentException("HLS rendition filename must be a flat safe filename: " + fileName);
        }
        classifyMediaRenditionFile(fileName, fileName, false);
        String fullKey = prefix + fileName;
        if (fullKey.length() > MAX_STORAGE_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Combined HLS rendition StorageKey exceeds max length (" + MAX_STORAGE_KEY_LENGTH + "): " + fullKey.length()
            );
        }
        return StorageKey.of(fullKey);
    }

    /**
     * Enforces strict prefix disjointness: rejects identical prefixes, parent/child prefix containment,
     * traversal, or missing canonical trailing slashes.
     */
    public static void assertDisjointPrefixes(StorageKey prefixA, StorageKey prefixB) {
        Objects.requireNonNull(prefixA, "prefixA cannot be null.");
        Objects.requireNonNull(prefixB, "prefixB cannot be null.");
        String a = prefixA.value();
        String b = prefixB.value();
        rejectUnsafeCharacters(a, "prefixA");
        rejectUnsafeCharacters(b, "prefixB");
        if (a.startsWith("/") || !a.endsWith("/") || b.startsWith("/") || !b.endsWith("/")) {
            throw new IllegalArgumentException(
                    "Both prefixes must be canonical relative prefixes ending with '/': a='" + a + "', b='" + b + "'."
            );
        }
        if (a.equals(b) || a.startsWith(b) || b.startsWith(a)) {
            throw new IllegalArgumentException(
                    "Storage prefixes must be strictly disjoint (no equality or parent/child overlap): a='"
                            + a + "', b='" + b + "'."
            );
        }
    }

    private static Pattern patternForMode(HlsPackageMode mode) {
        return switch (mode) {
            case COMBINED_LEGACY -> CANONICAL_PREFIX_PATTERN;
            case VIDEO_ONLY -> VIDEO_ONLY_PREFIX_PATTERN;
            case AUDIO_ONLY -> AUDIO_ONLY_PREFIX_PATTERN;
        };
    }

    private static Pattern v2PatternForModeOrNull(HlsPackageMode mode) {
        return switch (mode) {
            case VIDEO_ONLY -> V2_VIDEO_ONLY_PREFIX_PATTERN;
            case AUDIO_ONLY -> V2_AUDIO_ONLY_PREFIX_PATTERN;
            case COMBINED_LEGACY -> null;
        };
    }

    private static ValidatedArtifactClassification classifyAudioOnlyFile(String relativePath, String fileName) {
        return classifyMediaRenditionFile(relativePath, fileName, true);
    }

    private static ValidatedArtifactClassification classifyMediaRenditionFile(
            String relativePath,
            String fileName,
            boolean audioOnly
    ) {
        if ("playlist.m3u8".equals(fileName)) {
            return new ValidatedArtifactClassification(
                    relativePath,
                    HlsArtifactType.MEDIA_PLAYLIST,
                    MIME_HLS_PLAYLIST,
                    HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS
            );
        }
        if (SAFE_INIT_NAME_PATTERN.matcher(fileName).matches()) {
            return new ValidatedArtifactClassification(
                    relativePath,
                    HlsArtifactType.INIT_SEGMENT,
                    audioOnly ? MIME_AUDIO_FMP4_INIT : MIME_FMP4_INIT,
                    HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
            );
        }
        if (SAFE_SEGMENT_NAME_PATTERN.matcher(fileName).matches()) {
            return new ValidatedArtifactClassification(
                    relativePath,
                    HlsArtifactType.MEDIA_SEGMENT,
                    audioOnly ? MIME_AUDIO_FMP4_SEGMENT : MIME_FMP4_SEGMENT,
                    HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
            );
        }
        throw new IllegalArgumentException("Unsupported HLS artifact filename in path: " + relativePath);
    }

    private static void rejectUnsafeCharacters(String value, String label) {
        if (hasControlOrWhitespace(value)) {
            throw new IllegalArgumentException(label + " must not contain control or whitespace characters: " + value);
        }
        if (value.contains("\\")
                || value.contains("..")
                || value.contains("?")
                || value.contains("#")
                || value.contains(":")
                || value.contains("%")) {
            throw new IllegalArgumentException(label + " contains forbidden path/URI characters: " + value);
        }
    }

    private static boolean hasControlOrWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }
}
