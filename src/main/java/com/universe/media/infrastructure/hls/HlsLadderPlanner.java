package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionTier;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Pure framework-independent HLS packaging ladder planner.
 * Enforces:
 * <ul>
 *     <li>Named tiers only: 720p (1280x720), 1080p (1920x1080), 2160p (3840x2160) — no 480p by default.</li>
 *     <li>Zero upscaling with display aspect ratio and orientation preservation.</li>
 *     <li>At most ONE shared AAC-LC audio rendition when source audio exists (video-only otherwise).</li>
 *     <li>Explicit below-720p and HDR/10-bit policies.</li>
 * </ul>
 */
public final class HlsLadderPlanner {

    public enum Below720Policy {
        SOURCE_FALLBACK_NO_UPSCALE,
        REJECT_BELOW_720P
    }

    public enum HdrPolicy {
        REJECT_EXPLICIT
    }

    public static final class UnsupportedHlsSourceException extends IllegalArgumentException {
        public UnsupportedHlsSourceException(String message) {
            super(message);
        }
    }

    public record ProbedVideoSource(
            int rawWidth,
            int rawHeight,
            int displayRotationDegrees,
            String sampleAspectRatio,
            String displayAspectRatio,
            int displayWidth,
            int displayHeight,
            String avgFrameRateRaw,
            String rFrameRateRaw,
            double effectiveFps,
            double durationSeconds,
            String videoCodec,
            String pixelFormat,
            int bitsPerRawSample,
            String colorSpace,
            String colorTransfer,
            String colorPrimaries,
            boolean hasAudio,
            int audioStreamCount,
            String audioCodec,
            int audioChannels,
            int audioSampleRateHz,
            String audioLanguage
    ) {
        public boolean isTrueHdr() {
            String transfer = colorTransfer == null ? "" : colorTransfer.toLowerCase(Locale.ROOT);
            String primaries = colorPrimaries == null ? "" : colorPrimaries.toLowerCase(Locale.ROOT);
            String space = colorSpace == null ? "" : colorSpace.toLowerCase(Locale.ROOT);
            return transfer.contains("smpte2084")
                    || transfer.contains("arib-std-b67")
                    || primaries.contains("bt2020")
                    || space.contains("bt2020");
        }

        public boolean isTenBitSdr() {
            if (isTrueHdr()) {
                return false;
            }
            if (bitsPerRawSample >= 10) {
                return true;
            }
            String pix = pixelFormat == null ? "" : pixelFormat.toLowerCase(Locale.ROOT);
            return pix.contains("10") || pix.contains("12") || pix.contains("p010") || pix.contains("p016");
        }

        public boolean isHdrOr10Bit() {
            return isTrueHdr() || isTenBitSdr();
        }
    }

    public record VideoTierSpec(
            String label,
            String relativeDir,
            int width,
            int height,
            int crf,
            int maxrateKbps,
            int bufsizeKbps,
            String h264Level,
            Integer maxRefFrames,
            String expectedCodecString
    ) {
        public VideoTierSpec(
                String label,
                String relativeDir,
                int width,
                int height,
                int crf,
                int maxrateKbps,
                int bufsizeKbps
        ) {
            this(label, relativeDir, width, height, crf, maxrateKbps, bufsizeKbps, null, null, null);
        }

        public String playlistRelativeUri() {
            return relativeDir + "/playlist.m3u8";
        }
    }

    public static final int DEFAULT_AUDIO_BITRATE_KBPS = 128;
    public static final int DEFAULT_AUDIO_SAMPLE_RATE_HZ = 48_000;
    public static final double DEFAULT_MAX_DURATION_DRIFT_SECONDS = 2.0;
    public static final double MAX_ALLOWED_DURATION_DRIFT_SECONDS = 5.0;
    public static final double MAX_ALLOWED_START_TIME_SKEW_SECONDS = 0.25;
    private static final double MAX_ALLOWED_NEGATIVE_START_SECONDS = 0.05;

    private static final Set<String> SUPPORTED_AUDIO_CODEC_PREFIXES = Set.of(
            "aac", "mp3", "flac", "alac", "opus", "vorbis", "eac3", "ac3", "mp2"
    );
    private static final Set<String> SUPPORTED_AUDIO_CONTAINER_TOKENS = Set.of(
            "mp3", "wav", "aac", "mov", "mp4", "m4a", "3gp", "mj2", "flac", "ogg", "matroska", "webm"
    );

    public record HlsPackagingPlan(
            List<VideoTierSpec> videoTiers,
            boolean includeAudio,
            String audioRelativeDir,
            String audioGroupId,
            int audioBitrateKbps,
            int audioChannels,
            int audioSampleRateHz,
            int segmentDurationSeconds,
            int gopSizeFrames,
            boolean below720FallbackApplied,
            HlsPackageMode packageMode,
            HlsEncodingProfile encodingProfile,
            double effectiveFps,
            String effectiveX264Preset,
            double sourceDurationSeconds
    ) {
        public HlsPackagingPlan {
            Objects.requireNonNull(packageMode, "packageMode cannot be null.");
            encodingProfile = HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
            effectiveX264Preset = HlsEncodingProfile.validateEffectivePresetForProfile(encodingProfile, effectiveX264Preset);
            if (packageMode == HlsPackageMode.AUDIO_ONLY) {
                throw new IllegalArgumentException("AUDIO_ONLY must use AudioPackagingPlan, not HlsPackagingPlan.");
            }
            if (packageMode == HlsPackageMode.VIDEO_ONLY
                    && (includeAudio || audioRelativeDir != null || audioGroupId != null)) {
                throw new IllegalArgumentException("VIDEO_ONLY plan must not include any audio rendition.");
            }
            if (!Double.isFinite(sourceDurationSeconds) || sourceDurationSeconds < 0.0) {
                sourceDurationSeconds = 0.0;
            }
        }

        public HlsPackagingPlan(
                List<VideoTierSpec> videoTiers,
                boolean includeAudio,
                String audioRelativeDir,
                String audioGroupId,
                int audioBitrateKbps,
                int audioChannels,
                int audioSampleRateHz,
                int segmentDurationSeconds,
                int gopSizeFrames,
                boolean below720FallbackApplied,
                HlsPackageMode packageMode,
                HlsEncodingProfile encodingProfile,
                double effectiveFps,
                String effectiveX264Preset
        ) {
            this(
                    videoTiers,
                    includeAudio,
                    audioRelativeDir,
                    audioGroupId,
                    audioBitrateKbps,
                    audioChannels,
                    audioSampleRateHz,
                    segmentDurationSeconds,
                    gopSizeFrames,
                    below720FallbackApplied,
                    packageMode,
                    encodingProfile,
                    effectiveFps,
                    effectiveX264Preset,
                    0.0
            );
        }

        public String resolveEffectiveX264Preset(String configuredWorkerDefaultPreset) {
            if (encodingProfile == HlsEncodingProfile.EFFICIENT_H264_V1) {
                return encodingProfile.resolveX264Preset(configuredWorkerDefaultPreset);
            }
            if (effectiveX264Preset != null) {
                return effectiveX264Preset;
            }
            return encodingProfile.resolveX264Preset(configuredWorkerDefaultPreset);
        }

        public HlsPackagingPlan(
                List<VideoTierSpec> videoTiers,
                boolean includeAudio,
                String audioRelativeDir,
                String audioGroupId,
                int audioBitrateKbps,
                int audioChannels,
                int audioSampleRateHz,
                int segmentDurationSeconds,
                int gopSizeFrames,
                boolean below720FallbackApplied,
                HlsPackageMode packageMode,
                HlsEncodingProfile encodingProfile,
                double effectiveFps
        ) {
            this(
                    videoTiers,
                    includeAudio,
                    audioRelativeDir,
                    audioGroupId,
                    audioBitrateKbps,
                    audioChannels,
                    audioSampleRateHz,
                    segmentDurationSeconds,
                    gopSizeFrames,
                    below720FallbackApplied,
                    packageMode,
                    encodingProfile,
                    effectiveFps,
                    null
            );
        }

        public HlsPackagingPlan(
                List<VideoTierSpec> videoTiers,
                boolean includeAudio,
                String audioRelativeDir,
                String audioGroupId,
                int audioBitrateKbps,
                int audioChannels,
                int audioSampleRateHz,
                int segmentDurationSeconds,
                int gopSizeFrames,
                boolean below720FallbackApplied,
                HlsPackageMode packageMode
        ) {
            this(
                    videoTiers,
                    includeAudio,
                    audioRelativeDir,
                    audioGroupId,
                    audioBitrateKbps,
                    audioChannels,
                    audioSampleRateHz,
                    segmentDurationSeconds,
                    gopSizeFrames,
                    below720FallbackApplied,
                    packageMode,
                    HlsEncodingProfile.COMPAT_H264_V1,
                    0.0,
                    null
            );
        }
    }

    public record AudioPackagingPlan(
            int bitrateKbps,
            int targetChannels,
            int targetSampleRateHz,
            int segmentDurationSeconds,
            int selectedAudioStreamIndex,
            String sourceLanguage,
            Double targetVideoDurationSeconds,
            double maxDurationDriftSeconds
    ) {
        public AudioPackagingPlan {
            if (bitrateKbps < 64 || bitrateKbps > 320) {
                throw new IllegalArgumentException("bitrateKbps must be 64..320, got: " + bitrateKbps);
            }
            if (targetChannels < 1 || targetChannels > 2) {
                throw new IllegalArgumentException("targetChannels must be 1 or 2, got: " + targetChannels);
            }
            if (targetSampleRateHz != DEFAULT_AUDIO_SAMPLE_RATE_HZ) {
                throw new IllegalArgumentException(
                        "Audio HLS output sample rate must be 48000 Hz, got: " + targetSampleRateHz
                );
            }
            if (segmentDurationSeconds < 2 || segmentDurationSeconds > 10) {
                throw new IllegalArgumentException(
                        "segmentDurationSeconds must align with V100 domain bounds (2..10s): " + segmentDurationSeconds
                );
            }
            if (selectedAudioStreamIndex < 0) {
                throw new IllegalArgumentException("selectedAudioStreamIndex must be >= 0.");
            }
            if (targetVideoDurationSeconds != null
                    && (!Double.isFinite(targetVideoDurationSeconds) || targetVideoDurationSeconds <= 0.0)) {
                throw new IllegalArgumentException(
                        "targetVideoDurationSeconds must be finite and > 0: " + targetVideoDurationSeconds
                );
            }
            if (!Double.isFinite(maxDurationDriftSeconds)
                    || maxDurationDriftSeconds <= 0.0
                    || maxDurationDriftSeconds > MAX_ALLOWED_DURATION_DRIFT_SECONDS) {
                throw new IllegalArgumentException(
                        "maxDurationDriftSeconds must be in (0, " + MAX_ALLOWED_DURATION_DRIFT_SECONDS
                                + "], got: " + maxDurationDriftSeconds
                );
            }
        }
    }

    private record NamedTierTemplate(
            String label,
            String relativeDir,
            int boxLongSide,
            int boxShortSide,
            int crf,
            int maxrateKbps,
            int bufsizeKbps
    ) {
    }

    private static final List<NamedTierTemplate> APPROVED_TIERS = List.of(
            new NamedTierTemplate("720p", "video/720p", 1280, 720, 23, 2800, 5600),
            new NamedTierTemplate("1080p", "video/1080p", 1920, 1080, 22, 5000, 10000),
            new NamedTierTemplate("2160p", "video/2160p", 3840, 2160, 22, 14000, 28000)
    );

    public HlsPackagingPlan plan(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.COMBINED_LEGACY, null, false, HlsEncodingProfile.COMPAT_H264_V1, null
        );
    }

    public HlsPackagingPlan plan(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsEncodingProfile encodingProfile
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.COMBINED_LEGACY, null, false, encodingProfile, null
        );
    }

    public HlsPackagingPlan plan(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.COMBINED_LEGACY, null, false, encodingProfile, effectiveX264Preset
        );
    }

    public HlsPackagingPlan planVideoOnly(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.VIDEO_ONLY, null, false, HlsEncodingProfile.COMPAT_H264_V1, null
        );
    }

    public HlsPackagingPlan planVideoOnly(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.VIDEO_ONLY, requestedRenditions, false, HlsEncodingProfile.COMPAT_H264_V1, null
        );
    }

    public HlsPackagingPlan planVideoOnly(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            boolean compactTierPaths
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.VIDEO_ONLY, requestedRenditions, compactTierPaths, HlsEncodingProfile.COMPAT_H264_V1, null
        );
    }

    public HlsPackagingPlan planVideoOnly(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            boolean compactTierPaths,
            HlsEncodingProfile encodingProfile
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.VIDEO_ONLY, requestedRenditions, compactTierPaths, encodingProfile, null
        );
    }

    public HlsPackagingPlan planVideoOnly(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsRequestedRenditions requestedRenditions,
            boolean compactTierPaths,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) {
        return planVideoWithMode(
                source, segmentDurationSeconds, below720Policy, hdrPolicy, HlsPackageMode.VIDEO_ONLY, requestedRenditions, compactTierPaths, encodingProfile, effectiveX264Preset
        );
    }

    public AudioPackagingPlan planAudioOnly(
            FfprobeMediaSourceProbe.ProbedAudioSource source,
            int segmentDurationSeconds,
            Double targetVideoDurationSeconds,
            double maxDurationDriftSeconds
    ) {
        Objects.requireNonNull(source, "source cannot be null.");
        if (segmentDurationSeconds < 2 || segmentDurationSeconds > 10) {
            throw new IllegalArgumentException(
                    "segmentDurationSeconds must align with V100 domain bounds (2..10s): " + segmentDurationSeconds
            );
        }
        if (source.audioStreamCount() < 1 || source.channels() < 1 || source.sampleRateHz() < 8000) {
            throw new UnsupportedHlsSourceException(
                    "Audio source missing valid audio stream parameters (streams=" + source.audioStreamCount()
                            + ", ch=" + source.channels() + ", sr=" + source.sampleRateHz() + ")."
            );
        }
        validateSupportedAudioFormatAndCodec(source);
        if (!Double.isFinite(source.durationSeconds()) || source.durationSeconds() <= 0.0) {
            throw new UnsupportedHlsSourceException(
                    "Audio source duration must be finite and strictly positive, got: " + source.durationSeconds()
            );
        }
        if (!Double.isFinite(source.startTimeSeconds())
                || source.startTimeSeconds() < -MAX_ALLOWED_NEGATIVE_START_SECONDS
                || source.startTimeSeconds() > MAX_ALLOWED_START_TIME_SKEW_SECONDS) {
            throw new UnsupportedHlsSourceException(
                    "Audio source start timestamp (" + source.startTimeSeconds()
                            + "s) exceeds allowed alignment window [-" + MAX_ALLOWED_NEGATIVE_START_SECONDS
                            + "s, +" + MAX_ALLOWED_START_TIME_SKEW_SECONDS + "s]; refuses silent re-timing."
            );
        }
        if (!Double.isFinite(maxDurationDriftSeconds)
                || maxDurationDriftSeconds <= 0.0
                || maxDurationDriftSeconds > MAX_ALLOWED_DURATION_DRIFT_SECONDS) {
            throw new IllegalArgumentException(
                    "maxDurationDriftSeconds must be in (0, " + MAX_ALLOWED_DURATION_DRIFT_SECONDS
                            + "], got: " + maxDurationDriftSeconds
            );
        }
        if (targetVideoDurationSeconds != null) {
            if (!Double.isFinite(targetVideoDurationSeconds) || targetVideoDurationSeconds <= 0.0) {
                throw new IllegalArgumentException(
                        "targetVideoDurationSeconds must be positive and finite: " + targetVideoDurationSeconds
                );
            }
            double drift = Math.abs(source.durationSeconds() - targetVideoDurationSeconds);
            if (drift > maxDurationDriftSeconds) {
                throw new UnsupportedHlsSourceException(
                        "Audio duration (" + source.durationSeconds() + "s) diverges from target video duration ("
                                + targetVideoDurationSeconds + "s) by " + drift + "s (> max tolerance "
                                + maxDurationDriftSeconds + "s)."
                );
            }
        }
        int targetChannels = Math.min(2, Math.max(1, source.channels()));
        String lang = (source.language() == null || source.language().isBlank()) ? "und" : source.language().trim();
        return new AudioPackagingPlan(
                DEFAULT_AUDIO_BITRATE_KBPS,
                targetChannels,
                DEFAULT_AUDIO_SAMPLE_RATE_HZ,
                segmentDurationSeconds,
                source.selectedAudioStreamIndex(),
                lang,
                targetVideoDurationSeconds,
                maxDurationDriftSeconds
        );
    }

    private HlsPackagingPlan planVideoWithMode(
            ProbedVideoSource source,
            int segmentDurationSeconds,
            Below720Policy below720Policy,
            HdrPolicy hdrPolicy,
            HlsPackageMode mode,
            HlsRequestedRenditions requestedRenditions,
            boolean compactTierPaths,
            HlsEncodingProfile encodingProfile,
            String effectiveX264Preset
    ) {
        Objects.requireNonNull(source, "source cannot be null.");
        Objects.requireNonNull(below720Policy, "below720Policy cannot be null.");
        Objects.requireNonNull(hdrPolicy, "hdrPolicy cannot be null.");
        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
        String validatedPreset = HlsEncodingProfile.validateEffectivePresetForProfile(effectiveProfile, effectiveX264Preset);
        if (segmentDurationSeconds < 2 || segmentDurationSeconds > 10) {
            throw new IllegalArgumentException(
                    "segmentDurationSeconds must align with V100 domain bounds (2..10s): " + segmentDurationSeconds
            );
        }

        if (source.isTrueHdr()) {
            throw new UnsupportedHlsSourceException(
                    "Source uses true 10-bit/HDR signaling (pix_fmt=" + source.pixelFormat()
                            + ", space=" + source.colorSpace()
                            + ", transfer=" + source.colorTransfer()
                            + ", primaries=" + source.colorPrimaries()
                            + "); explicit HDR/tone-mapping policy is required rather than silent SDR conversion."
            );
        }

        int srcW = source.displayWidth();
        int srcH = source.displayHeight();
        if (srcW < 2 || srcH < 2) {
            throw new UnsupportedHlsSourceException("Invalid source display dimensions: " + srcW + "x" + srcH);
        }
        double effectiveFps = source.effectiveFps();
        if (!Double.isFinite(effectiveFps) || effectiveFps <= 0.0 || effectiveFps > HlsH264LevelConformance.MAX_SUPPORTED_FPS) {
            throw new UnsupportedHlsSourceException("Invalid or unsupported source frame rate: " + effectiveFps);
        }
        String preferredRationalFps = (source.avgFrameRateRaw() != null && !source.avgFrameRateRaw().isBlank() && !"0/0".equals(source.avgFrameRateRaw().trim()))
                ? source.avgFrameRateRaw()
                : source.rFrameRateRaw();

        boolean portrait = srcH > srcW;
        int srcLong = Math.max(srcW, srcH);
        int srcShort = Math.min(srcW, srcH);

        List<VideoTierSpec> selectedTiers = new ArrayList<>();
        for (NamedTierTemplate tier : APPROVED_TIERS) {
            boolean eligible = srcLong >= tier.boxLongSide() || srcShort >= tier.boxShortSide();
            if (!eligible) {
                continue;
            }
            int maxW = portrait ? tier.boxShortSide() : tier.boxLongSide();
            int maxH = portrait ? tier.boxLongSide() : tier.boxShortSide();
            int[] scaled = scaleToBoxWithoutUpscale(srcW, srcH, maxW, maxH);
            selectedTiers.add(buildTierSpec(
                    tier.label(),
                    compactTierPaths ? tier.label() : tier.relativeDir(),
                    scaled[0],
                    scaled[1],
                    effectiveProfile,
                    preferredRationalFps,
                    effectiveFps
            ));
        }

        if (requestedRenditions != null) {
            List<String> eligibleLabels = selectedTiers.stream().map(VideoTierSpec::label).toList();
            List<String> unsupported = new ArrayList<>();
            for (HlsVideoRenditionTier reqTier : requestedRenditions.tiers()) {
                if (!eligibleLabels.contains(reqTier.id())) {
                    unsupported.add(reqTier.id());
                }
            }
            if (!unsupported.isEmpty()) {
                String supportedDesc = eligibleLabels.isEmpty() ? "none (below 720p)" : String.join(", ", eligibleLabels);
                throw new UnsupportedHlsSourceException(
                        "Requested video rendition(s) [" + String.join(", ", unsupported)
                                + "] are not supported for source resolution " + srcW + "x" + srcH
                                + " (no upscaling). Supported tiers: [" + supportedDesc + "]."
                );
            }
            selectedTiers = new ArrayList<>(selectedTiers.stream()
                    .filter(spec -> requestedRenditions.toCanonicalIds().contains(spec.label()))
                    .toList());
        }

        boolean below720FallbackApplied = false;
        if (selectedTiers.isEmpty()) {
            if (below720Policy == Below720Policy.REJECT_BELOW_720P) {
                throw new UnsupportedHlsSourceException(
                        "Source resolution " + srcW + "x" + srcH + " is below minimum 720p tier and policy prohibits upscaling."
                );
            }
            int evenW = ensureEvenBounded(srcW, srcW);
            int evenH = ensureEvenBounded(srcH, srcH);
            selectedTiers.add(buildTierSpec(
                    "source",
                    "video/source",
                    evenW,
                    evenH,
                    effectiveProfile,
                    preferredRationalFps,
                    effectiveFps
            ));
            below720FallbackApplied = true;
        }

        boolean includeAudio = mode == HlsPackageMode.COMBINED_LEGACY
                && source.hasAudio()
                && source.audioChannels() > 0;
        int targetChannels = includeAudio ? Math.min(2, Math.max(1, source.audioChannels())) : 0;
        int gopFrames = Math.max(12, (int) Math.round(effectiveFps * segmentDurationSeconds));

        return new HlsPackagingPlan(
                List.copyOf(selectedTiers),
                includeAudio,
                includeAudio ? "audio/main" : null,
                includeAudio ? "aud" : null,
                includeAudio ? DEFAULT_AUDIO_BITRATE_KBPS : 0,
                targetChannels,
                includeAudio ? DEFAULT_AUDIO_SAMPLE_RATE_HZ : 0,
                segmentDurationSeconds,
                gopFrames,
                below720FallbackApplied,
                mode,
                effectiveProfile,
                effectiveFps,
                validatedPreset,
                Double.isFinite(source.durationSeconds()) && source.durationSeconds() > 0.0 ? source.durationSeconds() : 0.0
        );
    }

    private static VideoTierSpec buildTierSpec(
            String label,
            String relativeDir,
            int width,
            int height,
            HlsEncodingProfile profile,
            String rationalFpsRaw,
            double effectiveFps
    ) {
        HlsEncodingProfile.TierEncodingSpec spec = profile.tierSpecFor(label);
        if (spec.preferredH264Level() != null || spec.maxRefFrames() != null) {
            int maxRef = spec.maxRefFrames() != null
                    ? spec.maxRefFrames()
                    : HlsH264LevelConformance.MAX_SUPPORTED_REF_FRAMES;
            HlsH264LevelConformance.ConformanceResult conformance = HlsH264LevelConformance.validateAndResolve(
                    width,
                    height,
                    rationalFpsRaw,
                    effectiveFps,
                    spec.maxrateKbps(),
                    spec.bufsizeKbps(),
                    spec.preferredH264Level(),
                    maxRef
            );
            return new VideoTierSpec(
                    label,
                    relativeDir,
                    width,
                    height,
                    spec.crf(),
                    spec.maxrateKbps(),
                    spec.bufsizeKbps(),
                    conformance.levelString(),
                    conformance.effectiveRefFrames(),
                    conformance.codecString()
            );
        }
        return new VideoTierSpec(
                label,
                relativeDir,
                width,
                height,
                spec.crf(),
                spec.maxrateKbps(),
                spec.bufsizeKbps(),
                null,
                null,
                null
        );
    }

    private static void validateSupportedAudioFormatAndCodec(FfprobeMediaSourceProbe.ProbedAudioSource source) {
        String codec = source.audioCodec() == null ? "" : source.audioCodec().trim().toLowerCase(Locale.ROOT);
        boolean codecSupported = codec.startsWith("pcm_") || SUPPORTED_AUDIO_CODEC_PREFIXES.contains(codec);
        if (!codecSupported) {
            throw new UnsupportedHlsSourceException("Unsupported source audio codec for HLS audio packaging: '" + codec + "'");
        }
        String formatName = source.formatName() == null ? "" : source.formatName().trim().toLowerCase(Locale.ROOT);
        if (formatName.isEmpty()) {
            throw new UnsupportedHlsSourceException("Missing source container format_name from ffprobe.");
        }
        String[] tokens = formatName.split(",");
        boolean formatSupported = false;
        for (String token : tokens) {
            if (SUPPORTED_AUDIO_CONTAINER_TOKENS.contains(token.trim())) {
                formatSupported = true;
                break;
            }
        }
        if (!formatSupported) {
            throw new UnsupportedHlsSourceException(
                    "Unsupported source container format for audio HLS packaging: '" + formatName + "'"
            );
        }
    }

    private static int[] scaleToBoxWithoutUpscale(int srcW, int srcH, int maxW, int maxH) {
        double scale = Math.min(1.0, Math.min((double) maxW / srcW, (double) maxH / srcH));
        int rawOutW = (int) Math.round(srcW * scale);
        int rawOutH = (int) Math.round(srcH * scale);
        return new int[]{
                ensureEvenBounded(rawOutW, srcW),
                ensureEvenBounded(rawOutH, srcH)
        };
    }

    private static int ensureEvenBounded(int value, int upperBound) {
        int even = value - (value % 2);
        int evenMax = upperBound - (upperBound % 2);
        int clamped = Math.min(even, evenMax);
        return Math.max(2, clamped);
    }
}
