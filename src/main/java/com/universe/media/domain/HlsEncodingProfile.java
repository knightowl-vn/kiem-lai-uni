package com.universe.media.domain;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Closed, immutable, versioned H.264 HLS encoding profile registry.
 *
 * <p>Preserves {@link #COMPAT_H264_V1} as the backward-compatible default while introducing
 * {@link #EFFICIENT_H264_V1} for owner-approved storage-efficient 4K/1080p/720p H.264 delivery.
 * Unknown identifiers fail closed; {@code null} on legacy persisted records is never backfilled
 * as fabricated provenance and executes with {@link #COMPAT_H264_V1} runtime semantics.
 */
public enum HlsEncodingProfile {

    /**
     * Existing production compatibility profile: preserves legacy CRF/maxrate/bufsize ladder,
     * honors configured {@code media.hls.packaging.x264-preset} (default {@code veryfast}),
     * and honors global {@code media.hls.packaging.segment-duration-seconds} (default {@code 6}).
     */
    COMPAT_H264_V1(
            "compat-h264-v1",
            null,
            null,
            false,
            Map.of(
                    "720p", new TierEncodingSpec(23, 2800, 5600, null, null),
                    "1080p", new TierEncodingSpec(22, 5000, 10000, null, null),
                    "2160p", new TierEncodingSpec(22, 14000, 28000, null, null),
                    "source", new TierEncodingSpec(23, 1500, 3000, null, null)
            )
    ),

    /**
     * Owner-accepted storage-efficient H.264 High profile (MS08-VIDEO-OPTIMIZATION03):
     * immutable {@code slow} preset, explicit {@code ref <= 4} (DPB-clamped), standards-validated
     * H.264 Annex A levels (preferred 5.1 / 4.0 / 3.1), 8-second default segment policy,
     * and AAC-LC 128k stereo 48 kHz shared audio.
     */
    EFFICIENT_H264_V1(
            "efficient-h264-v1",
            "slow",
            8,
            true,
            Map.of(
                    "720p", new TierEncodingSpec(25, 1800, 3600, "3.1", 4),
                    "1080p", new TierEncodingSpec(24, 3500, 7000, "4.0", 4),
                    "2160p", new TierEncodingSpec(25, 8500, 17000, "5.1", 4),
                    "source", new TierEncodingSpec(25, 1500, 3000, "3.1", 4)
            )
    );

    public record TierEncodingSpec(
            int crf,
            int maxrateKbps,
            int bufsizeKbps,
            String preferredH264Level,
            Integer maxRefFrames
    ) {
    }

    public static final int MAX_ID_LENGTH = 40;
    public static final int EFFICIENT_DEFAULT_SEGMENT_DURATION_SECONDS = 8;
    public static final Set<String> ALLOWED_X264_PRESETS = Set.of(
            "ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow"
    );

    private final String id;
    private final String immutableX264Preset;
    private final Integer immutableDefaultSegmentDurationSeconds;
    private final boolean requiresStrictBitstreamMetadata;
    private final Map<String, TierEncodingSpec> tierSpecs;

    HlsEncodingProfile(
            String id,
            String immutableX264Preset,
            Integer immutableDefaultSegmentDurationSeconds,
            boolean requiresStrictBitstreamMetadata,
            Map<String, TierEncodingSpec> tierSpecs
    ) {
        this.id = id;
        this.immutableX264Preset = immutableX264Preset;
        this.immutableDefaultSegmentDurationSeconds = immutableDefaultSegmentDurationSeconds;
        this.requiresStrictBitstreamMetadata = requiresStrictBitstreamMetadata;
        this.tierSpecs = Map.copyOf(tierSpecs);
    }

    public String id() {
        return id;
    }

    public boolean requiresStrictBitstreamMetadata() {
        return requiresStrictBitstreamMetadata;
    }

    /**
     * Resolves the effective x264 preset for this profile. Versioned immutable profiles
     * ({@link #EFFICIENT_H264_V1}) ignore mutable global preset overrides for determinism,
     * while {@link #COMPAT_H264_V1} preserves historical {@code media.hls.packaging.x264-preset} overrides.
     */
    public String resolveX264Preset(String configuredLegacyPreset) {
        if (immutableX264Preset != null) {
            return immutableX264Preset;
        }
        if (configuredLegacyPreset == null || configuredLegacyPreset.isBlank()) {
            return "veryfast";
        }
        return validateX264PresetRequired(configuredLegacyPreset);
    }

    /**
     * Validates a required x264 preset against the closed allowlist (prevents arbitrary FFmpeg
     * argument injection and rejects case-mismatched or unknown presets fail-closed).
     */
    public static String validateX264PresetRequired(String rawPreset) {
        if (rawPreset == null || rawPreset.isBlank()) {
            throw new IllegalArgumentException(
                    "x264 preset cannot be null or blank. Allowed presets: " + ALLOWED_X264_PRESETS
            );
        }
        String trimmed = rawPreset.trim();
        if (!ALLOWED_X264_PRESETS.contains(trimmed)) {
            throw new IllegalArgumentException(
                    "Unsupported x264 preset '" + rawPreset + "'. Allowed presets: " + ALLOWED_X264_PRESETS
            );
        }
        return trimmed;
    }

    /**
     * Validates an optional persisted x264 preset, preserving {@code null} for historical rows
     * and enforcing profile immutability (e.g., {@link #EFFICIENT_H264_V1} permits only {@code slow}).
     */
    public static String validateEffectivePresetForProfile(
            HlsEncodingProfile nullableProfile,
            String nullablePreset
    ) {
        if (nullablePreset == null) {
            return null;
        }
        String validated = validateX264PresetRequired(nullablePreset);
        HlsEncodingProfile effective = effectiveOrLegacyDefault(nullableProfile);
        if (effective.immutableX264Preset != null && !effective.immutableX264Preset.equals(validated)) {
            throw new IllegalArgumentException(
                    "Profile '" + effective.id + "' requires immutable x264 preset '"
                            + effective.immutableX264Preset + "', got '" + validated + "'."
            );
        }
        return validated;
    }

    /**
     * Resolves the effective segment duration in seconds when enqueueing a new job under this profile.
     * {@link #EFFICIENT_H264_V1} uses 8 seconds while preserving the 6-second global default for
     * {@link #COMPAT_H264_V1}.
     */
    public int effectiveSegmentDurationSeconds(int configuredGlobalSegmentDurationSeconds) {
        return immutableDefaultSegmentDurationSeconds != null
                ? immutableDefaultSegmentDurationSeconds
                : configuredGlobalSegmentDurationSeconds;
    }

    public TierEncodingSpec tierSpecFor(String tierLabel) {
        TierEncodingSpec spec = tierSpecs.get(tierLabel);
        if (spec == null) {
            throw new IllegalArgumentException(
                    "No tier encoding specification for label '" + tierLabel + "' in profile '" + id + "'."
            );
        }
        return spec;
    }

    /**
     * Strictly parses a required profile identifier. Fails closed on null, blank, case mismatch,
     * or unknown profile identifiers.
     */
    public static HlsEncodingProfile parseRequired(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            throw new IllegalArgumentException(
                    "HLS encoding profile identifier cannot be null or blank. Supported profiles: " + supportedIds()
            );
        }
        String trimmed = rawId.trim();
        for (HlsEncodingProfile profile : values()) {
            if (profile.id.equals(trimmed)) {
                return profile;
            }
        }
        throw new IllegalArgumentException(
                "Unsupported HLS encoding profile '" + rawId + "'. Supported profiles: " + supportedIds()
        );
    }

    /**
     * Parses an optional persisted profile identifier. Preserves {@code null} (legacy rows without
     * stored provenance) while failing closed on any blank or unrecognized non-null identifier.
     */
    public static HlsEncodingProfile fromIdOrNull(String rawId) {
        if (rawId == null) {
            return null;
        }
        return parseRequired(rawId);
    }

    /**
     * Maps {@code null} (legacy rows) to {@link #COMPAT_H264_V1} for runtime execution without
     * mutating or fabricating stored provenance.
     */
    public static HlsEncodingProfile effectiveOrLegacyDefault(HlsEncodingProfile nullableProfile) {
        return nullableProfile != null ? nullableProfile : COMPAT_H264_V1;
    }

    public static List<String> supportedIds() {
        return List.of(COMPAT_H264_V1.id, EFFICIENT_H264_V1.id);
    }
}
