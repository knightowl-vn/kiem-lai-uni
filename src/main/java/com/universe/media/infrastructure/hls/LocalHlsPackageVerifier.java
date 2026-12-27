package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Local verifier for generated fMP4 HLS VOD packages.
 *
 * <p>Validates manifest structure, VOD termination, single-shared-audio invariants,
 * strict package-root path containment, symlink escape rejection, ISO-BMFF fMP4 framing,
 * {@code ffprobe} codec/dimension checks, and per-variant segment boundary alignment.
 *
 * <p><strong>Boundary:</strong> Produces a {@link LocalHlsVerificationReport} only.
 * Never constructs a {@code VerifiedHlsPackageReceipt} or marks persisted packages READY.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.packaging", name = "enabled", havingValue = "true")
public class LocalHlsPackageVerifier {

    public static final class HlsPackageVerificationException extends RuntimeException {
        public HlsPackageVerificationException(String message) {
            super(message);
        }

        public HlsPackageVerificationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record VerifiedBitstreamEvidence(
            String profile,
            int levelIdc,
            String pixelFormat,
            double frameRate,
            int maxRefFrames,
            String codecString
    ) {
    }

    private record VerifiedMediaPlaylistSummary(
            String playlistUri,
            int segmentCount,
            List<Double> extinfDurations,
            double probedDurationSeconds,
            String initUri,
            long peakSegmentBitrateBps,
            long avgSegmentBitrateBps,
            VerifiedBitstreamEvidence bitstreamEvidence
    ) {
        double extinfTotalDurationSeconds() {
            double sum = 0.0;
            for (Double d : extinfDurations) {
                if (d != null && Double.isFinite(d) && d > 0.0) {
                    sum += d;
                }
            }
            return sum;
        }
    }

    private record VerifiedTierRenditionMetadata(
            long bandwidthBps,
            long avgBandwidthBps,
            String codecs,
            String level,
            double fps,
            String initUri
    ) {
    }

    public record LocalHlsVerificationReport(
            long totalSizeBytes,
            int objectCount,
            int playlistCount,
            int initFileCount,
            Map<String, Integer> videoSegmentCountsByTier,
            int audioSegmentCount,
            String masterManifestSha256,
            Map<String, List<Double>> videoExtinfDurationsByTier,
            List<Double> audioExtinfDurations,
            String audioSummary,
            String renditionsSummaryJson
    ) {
    }

    public record LocalAudioVerificationReport(
            long totalSizeBytes,
            int objectCount,
            int segmentCount,
            String playlistSha256,
            List<Double> extinfDurations,
            double extinfTotalDurationSeconds,
            double probedDurationSeconds,
            double probedStartTimeSeconds,
            String codecName,
            String profile,
            int sampleRateHz,
            int channels,
            boolean bmffTfdtVerified,
            String renditionsSummaryJson
    ) {
    }

    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern GROUP_ID_ATTR_PATTERN = Pattern.compile("GROUP-ID=\"([^\"]+)\"");
    private static final Pattern AUDIO_ATTR_PATTERN = Pattern.compile("AUDIO=\"([^\"]+)\"");
    private static final Pattern RESOLUTION_ATTR_PATTERN = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern BANDWIDTH_ATTR_PATTERN = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern CODECS_ATTR_PATTERN = Pattern.compile("CODECS=\"([^\"]+)\"");
    private static final Pattern AUDIO_SEGMENT_SEQ_PATTERN = Pattern.compile("^seg_([0-9]+)\\.m4s$");
    private static final double MAX_SEGMENT_DURATION_SKEW_SECONDS = 0.25;

    private final FfprobeMediaSourceProbe probe;

    @Autowired
    public LocalHlsPackageVerifier(FfprobeMediaSourceProbe probe) {
        this.probe = Objects.requireNonNull(probe, "FfprobeMediaSourceProbe cannot be null.");
    }

    public LocalHlsVerificationReport verify(Path packageRoot, HlsLadderPlanner.HlsPackagingPlan plan)
            throws IOException, InterruptedException, TimeoutException {
        Double expectedSourceDur = (plan != null && Double.isFinite(plan.sourceDurationSeconds()) && plan.sourceDurationSeconds() > 0.0)
                ? plan.sourceDurationSeconds()
                : null;
        return verify(packageRoot, plan, expectedSourceDur);
    }

    /**
     * Verifies a generated local HLS VOD package, optionally checking each video tier's total
     * duration (both EXTINF sum and ffprobe duration) against {@code expectedSourceDurationSeconds}
     * to reject truncated or incomplete single-tier (e.g. 4K-only) or multi-tier output (F-12).
     */
    public LocalHlsVerificationReport verify(
            Path packageRoot,
            HlsLadderPlanner.HlsPackagingPlan plan,
            Double expectedSourceDurationSeconds
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");

        Path normalizedRoot = packageRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalizedRoot)) {
            throw new HlsPackageVerificationException("Invalid or symbolic-link package root directory: " + normalizedRoot);
        }
        Path realRoot = normalizedRoot.toRealPath();

        Path masterPath = safeResolveWithinRoot(realRoot, realRoot, "master.m3u8");
        if (!Files.isRegularFile(masterPath, LinkOption.NOFOLLOW_LINKS) || Files.size(masterPath) == 0) {
            throw new HlsPackageVerificationException("Missing or empty master.m3u8 at: " + masterPath);
        }

        byte[] masterBytes = Files.readAllBytes(masterPath);
        String masterSha256 = sha256Hex(masterBytes);
        List<String> masterLines = Files.readAllLines(masterPath, StandardCharsets.UTF_8);
        if (masterLines.isEmpty() || !"#EXTM3U".equals(masterLines.get(0).trim())) {
            throw new HlsPackageVerificationException("master.m3u8 does not start with #EXTM3U.");
        }

        int masterVersion = extractHlsVersion(masterLines);
        if (masterVersion < 7) {
            throw new HlsPackageVerificationException("master.m3u8 #EXT-X-VERSION must be >= 7 for fMP4, found: " + masterVersion);
        }

        Set<Path> verifiedObjects = new HashSet<>();
        verifiedObjects.add(masterPath.toRealPath());

        List<String> audioMediaLines = new ArrayList<>();
        List<String> streamInfLines = new ArrayList<>();
        List<String> streamUriLines = new ArrayList<>();

        for (int i = 0; i < masterLines.size(); i++) {
            String line = masterLines.get(i).trim();
            rejectUnsafeManifestDirective(line, "master.m3u8");
            if (line.startsWith("#EXT-X-MEDIA:")) {
                if (!line.contains("TYPE=AUDIO")) {
                    throw new HlsPackageVerificationException("Unexpected non-AUDIO #EXT-X-MEDIA in master.m3u8: " + line);
                }
                audioMediaLines.add(line);
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                String uriLine = findNextNonEmptyLine(masterLines, i + 1);
                if (uriLine == null || uriLine.startsWith("#")) {
                    throw new HlsPackageVerificationException("Missing variant URI after #EXT-X-STREAM-INF: " + line);
                }
                streamInfLines.add(line);
                streamUriLines.add(uriLine);
            }
        }

        if (streamInfLines.size() != plan.videoTiers().size()) {
            throw new HlsPackageVerificationException(
                    "Master variant count mismatch: expected " + plan.videoTiers().size() + ", found " + streamInfLines.size()
            );
        }

        String expectedGroupId = null;
        String audioPlaylistUri = null;
        if (plan.includeAudio()) {
            if (audioMediaLines.size() != 1) {
                throw new HlsPackageVerificationException(
                        "Expected exact 1 shared audio #EXT-X-MEDIA entry, found: " + audioMediaLines.size()
                );
            }
            String audioLine = audioMediaLines.get(0);
            expectedGroupId = requireAttr(GROUP_ID_ATTR_PATTERN, audioLine, "GROUP-ID");
            audioPlaylistUri = requireAttr(URI_ATTR_PATTERN, audioLine, "URI");
            Path audioPlaylistPath = safeResolveWithinRoot(realRoot, realRoot, audioPlaylistUri);
            if (!Files.isRegularFile(audioPlaylistPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new HlsPackageVerificationException("Referenced audio playlist missing: " + audioPlaylistUri);
            }
            verifiedObjects.add(audioPlaylistPath);
        } else if (!audioMediaLines.isEmpty()) {
            throw new HlsPackageVerificationException("No-audio input must produce 0 audio #EXT-X-MEDIA entries.");
        }

        Map<String, HlsLadderPlanner.VideoTierSpec> tierByRes = new HashMap<>();
        for (HlsLadderPlanner.VideoTierSpec tier : plan.videoTiers()) {
            tierByRes.put(tier.width() + "x" + tier.height(), tier);
        }

        Map<String, Integer> videoSegCounts = new LinkedHashMap<>();
        Map<String, List<Double>> videoExtinfByTier = new LinkedHashMap<>();
        Map<String, VerifiedTierRenditionMetadata> verifiedTierMetadata = new LinkedHashMap<>();
        Set<Path> seenInitFiles = new HashSet<>();
        Set<Path> seenMediaPlaylists = new HashSet<>();

        int expectedSegmentCount = -1;
        List<Double> referenceDurations = null;
        boolean strictOptimizedProfile = plan.encodingProfile().requiresStrictBitstreamMetadata();

        for (int i = 0; i < streamInfLines.size(); i++) {
            String infLine = streamInfLines.get(i);
            String uri = streamUriLines.get(i);

            Matcher resMatcher = RESOLUTION_ATTR_PATTERN.matcher(infLine);
            if (!resMatcher.find()) {
                throw new HlsPackageVerificationException("Missing RESOLUTION on #EXT-X-STREAM-INF: " + infLine);
            }
            String resKey = resMatcher.group(1) + "x" + resMatcher.group(2);
            HlsLadderPlanner.VideoTierSpec tier = tierByRes.remove(resKey);
            if (tier == null) {
                throw new HlsPackageVerificationException("Unexpected or duplicate variant resolution in master.m3u8: " + resKey);
            }

            Matcher bwMatcher = BANDWIDTH_ATTR_PATTERN.matcher(infLine);
            if (!bwMatcher.find()) {
                throw new HlsPackageVerificationException("Invalid or missing BANDWIDTH on variant " + resKey);
            }
            long masterBandwidthBps = Long.parseLong(bwMatcher.group(1));
            if (masterBandwidthBps <= 0L) {
                throw new HlsPackageVerificationException("Invalid or missing BANDWIDTH on variant " + resKey);
            }

            String codecs = requireAttr(CODECS_ATTR_PATTERN, infLine, "CODECS");
            if (!codecs.contains("avc1.")) {
                throw new HlsPackageVerificationException("Expected H.264 avc1 codec on variant " + resKey + ": " + codecs);
            }

            if (plan.includeAudio()) {
                String audioAttr = requireAttr(AUDIO_ATTR_PATTERN, infLine, "AUDIO");
                if (!expectedGroupId.equals(audioAttr)) {
                    throw new HlsPackageVerificationException(
                            "Variant " + resKey + " references audio group '" + audioAttr
                                    + "' instead of single shared group '" + expectedGroupId + "'"
                    );
                }
            } else if (AUDIO_ATTR_PATTERN.matcher(infLine).find() || codecs.contains("mp4a.")) {
                throw new HlsPackageVerificationException("Video-only variant must not declare audio group/codec: " + infLine);
            }

            Path playlistPath = safeResolveWithinRoot(realRoot, realRoot, uri);
            if (!seenMediaPlaylists.add(playlistPath)) {
                throw new HlsPackageVerificationException("Duplicate media playlist reference: " + uri);
            }
            verifiedObjects.add(playlistPath);

            VerifiedMediaPlaylistSummary summary = verifyMediaPlaylistAndFiles(
                    realRoot,
                    playlistPath,
                    uri,
                    true,
                    tier,
                    plan.effectiveFps(),
                    strictOptimizedProfile,
                    0,
                    0,
                    verifiedObjects,
                    seenInitFiles
            );

            if (strictOptimizedProfile) {
                verifyMasterManifestCodecMatchesBitstream(
                        "variant " + tier.label(),
                        codecs,
                        summary.bitstreamEvidence()
                );
            }

            if (expectedSourceDurationSeconds != null
                    && Double.isFinite(expectedSourceDurationSeconds)
                    && expectedSourceDurationSeconds > 0.0) {
                verifyOutputDurationMatchesSource(
                        tier.label(),
                        summary.extinfTotalDurationSeconds(),
                        summary.probedDurationSeconds(),
                        expectedSourceDurationSeconds,
                        plan.segmentDurationSeconds()
                );
            }

            videoSegCounts.put(tier.label(), summary.segmentCount());
            videoExtinfByTier.put(tier.label(), summary.extinfDurations());
            verifiedTierMetadata.put(
                    tier.label(),
                    buildVerifiedTierMetadata(
                            tier,
                            masterBandwidthBps,
                            summary.peakSegmentBitrateBps(),
                            summary.avgSegmentBitrateBps(),
                            codecs,
                            summary.bitstreamEvidence(),
                            plan.effectiveFps(),
                            strictOptimizedProfile,
                            summary.initUri()
                    )
            );

            if (expectedSegmentCount < 0) {
                expectedSegmentCount = summary.segmentCount();
                referenceDurations = summary.extinfDurations();
            } else {
                if (summary.segmentCount() != expectedSegmentCount) {
                    throw new HlsPackageVerificationException(
                            "Segment count mismatch across video renditions: " + tier.label()
                                    + " has " + summary.segmentCount() + " segments vs " + expectedSegmentCount
                    );
                }
                for (int s = 0; s < summary.extinfDurations().size(); s++) {
                    double diff = Math.abs(summary.extinfDurations().get(s) - referenceDurations.get(s));
                    if (diff > MAX_SEGMENT_DURATION_SKEW_SECONDS) {
                        throw new HlsPackageVerificationException(
                                "Unaligned segment boundary at index " + s + " for " + tier.label()
                                        + ": diff=" + diff + "s > " + MAX_SEGMENT_DURATION_SKEW_SECONDS + "s"
                        );
                    }
                }
            }
        }

        if (!tierByRes.isEmpty()) {
            throw new HlsPackageVerificationException("Missing planned video variants from master.m3u8: " + tierByRes.keySet());
        }

        int audioSegmentCount = 0;
        List<Double> audioDurations = List.of();
        String audioSummary = "NONE";
        if (plan.includeAudio()) {
            Path audioPlaylistPath = safeResolveWithinRoot(realRoot, realRoot, audioPlaylistUri);
            seenMediaPlaylists.add(audioPlaylistPath);
            VerifiedMediaPlaylistSummary audioSummaryRes = verifyMediaPlaylistAndFiles(
                    realRoot,
                    audioPlaylistPath,
                    audioPlaylistUri,
                    false,
                    null,
                    0.0,
                    false,
                    plan.audioSampleRateHz(),
                    plan.audioChannels(),
                    verifiedObjects,
                    seenInitFiles
            );
            audioSegmentCount = audioSummaryRes.segmentCount();
            audioDurations = audioSummaryRes.extinfDurations();
            audioSummary = "aac-lc/" + plan.audioSampleRateHz() + "Hz/" + plan.audioChannels() + "ch/segs=" + audioSegmentCount;
        }

        long totalBytes = 0L;
        int actualFileCount = 0;
        try (Stream<Path> walk = Files.walk(realRoot)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p)) {
                    throw new HlsPackageVerificationException("Symbolic link forbidden inside HLS package root: " + realRoot.relativize(p));
                }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Path realEntry = p.toRealPath();
                    if (!realEntry.startsWith(realRoot)) {
                        throw new HlsPackageVerificationException("Entry resolves outside package root: " + p);
                    }
                    if (!verifiedObjects.contains(realEntry)) {
                        throw new HlsPackageVerificationException("Unreferenced stray file in HLS package directory: " + realRoot.relativize(realEntry));
                    }
                    totalBytes += Files.size(realEntry);
                    actualFileCount++;
                }
            }
        }

        String renditionsJson = buildCompactRenditionsJson(plan, videoSegCounts, verifiedTierMetadata, audioSegmentCount);
        return new LocalHlsVerificationReport(
                totalBytes,
                actualFileCount,
                seenMediaPlaylists.size() + 1,
                seenInitFiles.size(),
                videoSegCounts,
                audioSegmentCount,
                masterSha256,
                videoExtinfByTier,
                audioDurations,
                audioSummary,
                renditionsJson
        );
    }

    public LocalAudioVerificationReport verifyAudioOnly(
            Path packageRoot,
            HlsLadderPlanner.AudioPackagingPlan plan
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");

        Path normalizedRoot = packageRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalizedRoot)) {
            throw new HlsPackageVerificationException("Invalid or symbolic-link audio package root directory: " + normalizedRoot);
        }
        Path realRoot = normalizedRoot.toRealPath();

        Path forbiddenMaster = safeResolveWithinRoot(realRoot, realRoot, "master.m3u8");
        if (Files.exists(forbiddenMaster, LinkOption.NOFOLLOW_LINKS)) {
            throw new HlsPackageVerificationException("AUDIO_ONLY package must not contain master.m3u8.");
        }

        Path playlistPath = safeResolveWithinRoot(realRoot, realRoot, "playlist.m3u8");
        if (!Files.isRegularFile(playlistPath, LinkOption.NOFOLLOW_LINKS) || Files.size(playlistPath) == 0) {
            throw new HlsPackageVerificationException("Missing or empty audio playlist.m3u8 at: " + playlistPath);
        }

        String playlistSha256 = sha256Hex(Files.readAllBytes(playlistPath));
        List<String> lines = Files.readAllLines(playlistPath, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !"#EXTM3U".equals(lines.get(0).trim())) {
            throw new HlsPackageVerificationException("Audio playlist missing #EXTM3U.");
        }
        if (extractHlsVersion(lines) < 7) {
            throw new HlsPackageVerificationException("Audio playlist #EXT-X-VERSION must be >= 7 for fMP4.");
        }
        if (!lines.stream().map(String::trim).anyMatch("#EXT-X-PLAYLIST-TYPE:VOD"::equals)) {
            throw new HlsPackageVerificationException("Audio playlist missing #EXT-X-PLAYLIST-TYPE:VOD.");
        }

        int targetDuration = -1;
        int mediaSequence = 0;
        boolean seenMediaSequence = false;
        String initUri = null;
        boolean seenEndlist = false;
        List<Double> extinfDurations = new ArrayList<>();
        List<Path> segmentPaths = new ArrayList<>();
        Set<Path> verifiedObjects = new HashSet<>();
        verifiedObjects.add(playlistPath.toRealPath());

        Path initPath = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            if (seenEndlist) {
                throw new HlsPackageVerificationException("Unexpected trailing content after #EXT-X-ENDLIST in audio playlist.");
            }
            rejectUnsafeManifestDirective(line, "playlist.m3u8");

            if ("#EXT-X-ENDLIST".equals(line)) {
                seenEndlist = true;
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                try {
                    targetDuration = Integer.parseInt(line.substring("#EXT-X-TARGETDURATION:".length()).trim());
                } catch (NumberFormatException e) {
                    throw new HlsPackageVerificationException("Malformed #EXT-X-TARGETDURATION: " + line, e);
                }
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    mediaSequence = Integer.parseInt(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                    seenMediaSequence = true;
                } catch (NumberFormatException e) {
                    throw new HlsPackageVerificationException("Malformed #EXT-X-MEDIA-SEQUENCE: " + line, e);
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                if (initUri != null) {
                    throw new HlsPackageVerificationException("Multiple #EXT-X-MAP directives unexpected in audio playlist.");
                }
                initUri = requireAttr(URI_ATTR_PATTERN, line, "URI");
                if (initUri.contains("/")) {
                    throw new HlsPackageVerificationException("AUDIO_ONLY #EXT-X-MAP must reference root init file, got: " + initUri);
                }
                initPath = safeResolveWithinRoot(realRoot, realRoot, initUri);
                verifyInitSegmentFile(initPath, initUri);
                verifiedObjects.add(initPath);
            } else if (line.startsWith("#EXTINF:")) {
                String rawDur = line.substring("#EXTINF:".length()).split(",")[0].trim();
                double dur;
                try {
                    dur = Double.parseDouble(rawDur);
                } catch (NumberFormatException e) {
                    throw new HlsPackageVerificationException("Invalid #EXTINF duration in audio playlist: " + line, e);
                }
                if (!Double.isFinite(dur) || dur <= 0.0) {
                    throw new HlsPackageVerificationException("Non-positive #EXTINF duration in audio playlist: " + dur);
                }
                String segUri = findNextNonEmptyLine(lines, i + 1);
                if (segUri == null || segUri.startsWith("#")) {
                    throw new HlsPackageVerificationException("Missing segment URI after #EXTINF in audio playlist.");
                }
                if (segUri.contains("/")) {
                    throw new HlsPackageVerificationException("AUDIO_ONLY segment URI must be root file, got: " + segUri);
                }
                Matcher seqMatcher = AUDIO_SEGMENT_SEQ_PATTERN.matcher(segUri);
                if (!seqMatcher.matches()) {
                    throw new HlsPackageVerificationException("Invalid audio segment filename: " + segUri);
                }
                int seqNum = Integer.parseInt(seqMatcher.group(1));
                int expectedSeq = mediaSequence + segmentPaths.size();
                if (seqNum != expectedSeq) {
                    throw new HlsPackageVerificationException(
                            "Non-contiguous audio segment sequence: expected " + expectedSeq + ", got " + seqNum + " (" + segUri + ")"
                    );
                }
                Path segPath = safeResolveWithinRoot(realRoot, realRoot, segUri);
                verifyMediaSegmentFile(segPath, segUri);
                if (!verifiedObjects.add(segPath)) {
                    throw new HlsPackageVerificationException("Duplicate/colliding audio segment path: " + segUri);
                }
                extinfDurations.add(dur);
                segmentPaths.add(segPath);
            }
        }

        if (!seenEndlist) {
            throw new HlsPackageVerificationException("Audio playlist missing #EXT-X-ENDLIST.");
        }
        if (seenMediaSequence && mediaSequence != 0) {
            throw new HlsPackageVerificationException("VOD audio playlist #EXT-X-MEDIA-SEQUENCE must be 0, found: " + mediaSequence);
        }
        if (targetDuration <= 0 || targetDuration > plan.segmentDurationSeconds() + 2) {
            throw new HlsPackageVerificationException(
                    "Audio playlist #EXT-X-TARGETDURATION (" + targetDuration
                            + "s) invalid for configured segmentDuration=" + plan.segmentDurationSeconds() + "s."
            );
        }
        if (initPath == null) {
            throw new HlsPackageVerificationException("Audio playlist missing #EXT-X-MAP fMP4 init segment.");
        }
        if (segmentPaths.isEmpty()) {
            throw new HlsPackageVerificationException("Audio playlist contains 0 segments.");
        }

        boolean bmffTfdtVerified = verifyAudioBmffTimeline(segmentPaths);

        FfprobeMediaSourceProbe.HlsAudioPlaylistProbe probed = probe.probeHlsAudioPlaylist(playlistPath);
        if (probed.streamCount() != 1) {
            throw new HlsPackageVerificationException(
                    "Audio playlist must contain exactly 1 stream, found " + probed.streamCount()
            );
        }
        if (!"audio".equals(probed.codecType()) || !"aac".equals(probed.codecName())) {
            throw new HlsPackageVerificationException(
                    "Audio playlist probed unexpected stream: " + probed.codecType() + "/" + probed.codecName()
            );
        }
        String lowerProfile = probed.profile() == null ? "" : probed.profile().trim().toLowerCase(Locale.ROOT);
        if (!lowerProfile.isEmpty() && !lowerProfile.contains("lc") && !"aac_low".equals(lowerProfile)) {
            throw new HlsPackageVerificationException(
                    "Audio playlist expected AAC-LC profile, got: '" + probed.profile() + "'."
            );
        }
        if (probed.sampleRateHz() != plan.targetSampleRateHz() || probed.channels() != plan.targetChannels()) {
            throw new HlsPackageVerificationException(
                    "Audio playlist metadata mismatch: expected " + plan.targetSampleRateHz()
                            + "Hz/" + plan.targetChannels() + "ch, got "
                            + probed.sampleRateHz() + "Hz/" + probed.channels() + "ch"
            );
        }
        if (probed.packetCount() <= 0 || !Double.isFinite(probed.durationSeconds()) || probed.durationSeconds() <= 0.0) {
            throw new HlsPackageVerificationException("Audio playlist failed packet/duration ffprobe check.");
        }
        int minExpectedAacPackets = Math.max(
                1,
                (int) Math.floor(probed.durationSeconds() * (probed.sampleRateHz() / 1024.0) * 0.5)
        );
        if (probed.packetCount() < minExpectedAacPackets) {
            throw new HlsPackageVerificationException(
                    "Audio playlist looks sparse or truncated: packetCount=" + probed.packetCount()
                            + " < minExpected=" + minExpectedAacPackets
                            + " for duration=" + probed.durationSeconds() + "s."
            );
        }
        if (!Double.isFinite(probed.startTimeSeconds())
                || probed.startTimeSeconds() < -0.05
                || probed.startTimeSeconds() > HlsLadderPlanner.MAX_ALLOWED_START_TIME_SKEW_SECONDS) {
            throw new HlsPackageVerificationException(
                    "Audio playlist start_time (" + probed.startTimeSeconds() + "s) outside safe alignment window."
            );
        }

        double extinfTotal = extinfDurations.stream().mapToDouble(Double::doubleValue).sum();
        if (Math.abs(extinfTotal - probed.durationSeconds()) > plan.maxDurationDriftSeconds()) {
            throw new HlsPackageVerificationException(
                    "Audio #EXTINF duration sum (" + extinfTotal + "s) diverges from probed duration ("
                            + probed.durationSeconds() + "s)."
            );
        }
        if (plan.targetVideoDurationSeconds() != null) {
            double videoDrift = Math.abs(probed.durationSeconds() - plan.targetVideoDurationSeconds());
            if (videoDrift > plan.maxDurationDriftSeconds()) {
                throw new HlsPackageVerificationException(
                        "Packaged audio duration (" + probed.durationSeconds() + "s) diverges from target video duration ("
                                + plan.targetVideoDurationSeconds() + "s) by " + videoDrift
                                + "s (> max tolerance " + plan.maxDurationDriftSeconds() + "s)."
                );
            }
        }

        long totalBytes = 0L;
        int actualFileCount = 0;
        try (Stream<Path> walk = Files.walk(realRoot)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p)) {
                    throw new HlsPackageVerificationException("Symbolic link forbidden inside audio HLS package root: " + realRoot.relativize(p));
                }
                if (!p.equals(realRoot) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    throw new HlsPackageVerificationException("Unexpected subdirectory in AUDIO_ONLY package: " + realRoot.relativize(p));
                }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Path realEntry = p.toRealPath();
                    if (!realEntry.startsWith(realRoot)) {
                        throw new HlsPackageVerificationException("Entry resolves outside audio package root: " + p);
                    }
                    if (!verifiedObjects.contains(realEntry)) {
                        throw new HlsPackageVerificationException("Unreferenced stray file in audio HLS package: " + realRoot.relativize(realEntry));
                    }
                    totalBytes += Files.size(realEntry);
                    actualFileCount++;
                }
            }
        }

        long peakAudioSegmentBitrateBps = 0L;
        long totalAudioSegmentBytes = 0L;
        for (int idx = 0; idx < segmentPaths.size(); idx++) {
            double segDur = extinfDurations.get(idx);
            long segBytes = Files.size(segmentPaths.get(idx));
            if (segDur > 0.0 && segBytes > 0L) {
                totalAudioSegmentBytes += segBytes;
                long segBps = (long) Math.ceil((segBytes * 8.0) / segDur);
                if (segBps > peakAudioSegmentBitrateBps) {
                    peakAudioSegmentBitrateBps = segBps;
                }
            }
        }
        long avgAudioBitrateBps = (extinfTotal > 0.0 && totalAudioSegmentBytes > 0L)
                ? (long) Math.ceil((totalAudioSegmentBytes * 8.0) / extinfTotal)
                : 0L;

        StringBuilder summaryJsonBuilder = new StringBuilder(160);
        summaryJsonBuilder.append("{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":")
                .append(plan.bitrateKbps());
        if (peakAudioSegmentBitrateBps > 0L) {
            summaryJsonBuilder.append(",\"peakBps\":").append(peakAudioSegmentBitrateBps);
        }
        if (avgAudioBitrateBps > 0L) {
            summaryJsonBuilder.append(",\"avgBps\":").append(avgAudioBitrateBps);
        }
        summaryJsonBuilder.append(",\"ch\":").append(plan.targetChannels())
                .append(",\"hz\":").append(plan.targetSampleRateHz())
                .append(",\"segs\":").append(segmentPaths.size())
                .append("}}");
        String summaryJson = summaryJsonBuilder.toString();
        return new LocalAudioVerificationReport(
                totalBytes,
                actualFileCount,
                segmentPaths.size(),
                playlistSha256,
                List.copyOf(extinfDurations),
                extinfTotal,
                probed.durationSeconds(),
                probed.startTimeSeconds(),
                probed.codecName(),
                probed.profile(),
                probed.sampleRateHz(),
                probed.channels(),
                bmffTfdtVerified,
                summaryJson
        );
    }

    private VerifiedMediaPlaylistSummary verifyMediaPlaylistAndFiles(
            Path realRoot,
            Path playlistPath,
            String playlistUri,
            boolean isVideo,
            HlsLadderPlanner.VideoTierSpec expectedTier,
            double expectedEffectiveFps,
            boolean strictOptimizedProfile,
            int expectedSampleRate,
            int expectedChannels,
            Set<Path> verifiedObjects,
            Set<Path> seenInitFiles
    ) throws IOException, InterruptedException, TimeoutException {
        if (!Files.isRegularFile(playlistPath, LinkOption.NOFOLLOW_LINKS) || Files.size(playlistPath) == 0) {
            throw new HlsPackageVerificationException("Missing or empty media playlist: " + playlistUri);
        }

        List<String> lines = Files.readAllLines(playlistPath, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !"#EXTM3U".equals(lines.get(0).trim())) {
            throw new HlsPackageVerificationException("Media playlist missing #EXTM3U: " + playlistUri);
        }
        int version = extractHlsVersion(lines);
        if (version < 7) {
            throw new HlsPackageVerificationException("Media playlist #EXT-X-VERSION < 7 in " + playlistUri);
        }
        boolean isVod = lines.stream().map(String::trim).anyMatch("#EXT-X-PLAYLIST-TYPE:VOD"::equals);
        if (!isVod) {
            throw new HlsPackageVerificationException("Media playlist missing #EXT-X-PLAYLIST-TYPE:VOD: " + playlistUri);
        }

        Path playlistDir = playlistPath.getParent();
        String initUri = null;
        Path initPath = null;
        boolean seenEndlist = false;
        List<Double> extinfDurations = new ArrayList<>();
        List<Path> segmentPaths = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            if (seenEndlist) {
                throw new HlsPackageVerificationException("Unexpected trailing content after #EXT-X-ENDLIST in " + playlistUri);
            }
            rejectUnsafeManifestDirective(line, playlistUri);

            if ("#EXT-X-ENDLIST".equals(line)) {
                seenEndlist = true;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                if (initUri != null) {
                    throw new HlsPackageVerificationException("Multiple #EXT-X-MAP directives unexpected in playlist: " + playlistUri);
                }
                initUri = requireAttr(URI_ATTR_PATTERN, line, "URI");
                initPath = safeResolveWithinRoot(realRoot, playlistDir, initUri);
                verifyInitSegmentFile(initPath, initUri);
                if (!seenInitFiles.add(initPath)) {
                    throw new HlsPackageVerificationException("Shared/colliding init file across playlists: " + initUri);
                }
                verifiedObjects.add(initPath);
            } else if (line.startsWith("#EXTINF:")) {
                String rawDur = line.substring("#EXTINF:".length()).split(",")[0].trim();
                double dur;
                try {
                    dur = Double.parseDouble(rawDur);
                } catch (NumberFormatException e) {
                    throw new HlsPackageVerificationException("Invalid #EXTINF duration in " + playlistUri + ": " + line, e);
                }
                if (dur <= 0.0) {
                    throw new HlsPackageVerificationException("Non-positive #EXTINF duration in " + playlistUri + ": " + dur);
                }
                String segUri = findNextNonEmptyLine(lines, i + 1);
                if (segUri == null || segUri.startsWith("#")) {
                    throw new HlsPackageVerificationException("Missing segment URI after #EXTINF in " + playlistUri);
                }
                Path segPath = safeResolveWithinRoot(realRoot, playlistDir, segUri);
                verifyMediaSegmentFile(segPath, segUri);
                if (!verifiedObjects.add(segPath)) {
                    throw new HlsPackageVerificationException("Duplicate/colliding segment path referenced: " + segUri);
                }
                extinfDurations.add(dur);
                segmentPaths.add(segPath);
            }
        }

        if (!seenEndlist) {
            throw new HlsPackageVerificationException("Media playlist missing #EXT-X-ENDLIST: " + playlistUri);
        }
        if (initUri == null || initPath == null) {
            throw new HlsPackageVerificationException("Media playlist missing #EXT-X-MAP fMP4 init segment: " + playlistUri);
        }
        if (segmentPaths.isEmpty()) {
            throw new HlsPackageVerificationException("Media playlist has 0 segments: " + playlistUri);
        }

        FfprobeMediaSourceProbe.HlsPlaylistProbe probed = probe.probeHlsMediaPlaylist(playlistPath);
        if (probed.streamCount() != 1) {
            throw new HlsPackageVerificationException(
                    "Playlist " + playlistUri + " must contain exactly 1 stream, found " + probed.streamCount()
            );
        }
        if (probed.packetCount() <= 0 || probed.durationSeconds() <= 0.0) {
            throw new HlsPackageVerificationException("Playlist " + playlistUri + " failed packet/duration ffprobe check.");
        }
        VerifiedBitstreamEvidence bitstreamEvidence = null;
        if (isVideo) {
            if (!"video".equals(probed.codecType()) || !"h264".equals(probed.codecName())) {
                throw new HlsPackageVerificationException(
                        "Video playlist " + playlistUri + " probed unexpected stream: "
                                + probed.codecType() + "/" + probed.codecName()
                );
            }
            if (probed.width() != expectedTier.width() || probed.height() != expectedTier.height()) {
                throw new HlsPackageVerificationException(
                        "Video playlist " + playlistUri + " dimension mismatch: expected "
                                + expectedTier.width() + "x" + expectedTier.height()
                                + ", got " + probed.width() + "x" + probed.height()
                );
            }
            HlsH264LevelConformance.AvcSpsInfo spsInfo =
                    HlsH264LevelConformance.inspectInitSegmentAvcSps(initPath).orElse(null);
            bitstreamEvidence = verifyProbedH264BitstreamConformance(
                    playlistUri,
                    probed,
                    spsInfo,
                    expectedTier,
                    expectedEffectiveFps,
                    strictOptimizedProfile
            );
        } else {
            if (!"audio".equals(probed.codecType()) || !"aac".equals(probed.codecName())) {
                throw new HlsPackageVerificationException(
                        "Audio playlist " + playlistUri + " probed unexpected stream: "
                                + probed.codecType() + "/" + probed.codecName()
                );
            }
            if (probed.sampleRateHz() != expectedSampleRate || probed.channels() != expectedChannels) {
                throw new HlsPackageVerificationException(
                        "Audio playlist " + playlistUri + " metadata mismatch: "
                                + probed.sampleRateHz() + "Hz/" + probed.channels() + "ch"
                );
            }
        }

        long peakSegmentBitrateBps = 0L;
        long totalSegmentBytes = 0L;
        double totalSegmentDuration = 0.0;
        for (int idx = 0; idx < segmentPaths.size(); idx++) {
            double segDur = extinfDurations.get(idx);
            long segBytes = Files.size(segmentPaths.get(idx));
            if (segDur > 0.0 && segBytes > 0L) {
                totalSegmentBytes += segBytes;
                totalSegmentDuration += segDur;
                long segBps = (long) Math.ceil((segBytes * 8.0) / segDur);
                if (segBps > peakSegmentBitrateBps) {
                    peakSegmentBitrateBps = segBps;
                }
            }
        }
        long avgSegmentBitrateBps = (totalSegmentDuration > 0.0 && totalSegmentBytes > 0L)
                ? (long) Math.ceil((totalSegmentBytes * 8.0) / totalSegmentDuration)
                : 0L;

        return new VerifiedMediaPlaylistSummary(
                playlistUri,
                segmentPaths.size(),
                List.copyOf(extinfDurations),
                probed.durationSeconds(),
                initUri,
                peakSegmentBitrateBps,
                avgSegmentBitrateBps,
                bitstreamEvidence
        );
    }

    static double computeMaxSourceDurationDriftToleranceSeconds(
            double expectedSourceDurationSeconds,
            int segmentDurationSeconds
    ) {
        // Allow up to max(2.0s, min(1.5 * segmentDuration, 2% of source duration)) for GOP/container rounding,
        // while strictly rejecting truncated outputs (e.g. 18m out of 25m or 2s out of 6s).
        double cappedByPct = expectedSourceDurationSeconds * 0.02;
        double cappedBySeg = Math.max(2.0, segmentDurationSeconds * 1.5);
        return Math.max(2.0, Math.min(cappedBySeg, cappedByPct));
    }

    private static void verifyOutputDurationMatchesSource(
            String tierLabel,
            double extinfTotalSeconds,
            double probedDurationSeconds,
            double expectedSourceDurationSeconds,
            int segmentDurationSeconds
    ) {
        double maxDrift = computeMaxSourceDurationDriftToleranceSeconds(
                expectedSourceDurationSeconds, segmentDurationSeconds
        );
        double extinfDrift = Math.abs(extinfTotalSeconds - expectedSourceDurationSeconds);
        if (extinfDrift > maxDrift) {
            throw new HlsPackageVerificationException(
                    "Truncated or mismatched video output duration for " + tierLabel
                            + ": extinfTotal=" + String.format(Locale.ROOT, "%.3f", extinfTotalSeconds)
                            + "s vs source=" + String.format(Locale.ROOT, "%.3f", expectedSourceDurationSeconds)
                            + "s (drift=" + String.format(Locale.ROOT, "%.3f", extinfDrift)
                            + "s > tolerance=" + String.format(Locale.ROOT, "%.3f", maxDrift) + "s)."
            );
        }
        double probedDrift = Math.abs(probedDurationSeconds - expectedSourceDurationSeconds);
        if (probedDrift > maxDrift) {
            throw new HlsPackageVerificationException(
                    "Truncated or mismatched ffprobe video duration for " + tierLabel
                            + ": probed=" + String.format(Locale.ROOT, "%.3f", probedDurationSeconds)
                            + "s vs source=" + String.format(Locale.ROOT, "%.3f", expectedSourceDurationSeconds)
                            + "s (drift=" + String.format(Locale.ROOT, "%.3f", probedDrift)
                            + "s > tolerance=" + String.format(Locale.ROOT, "%.3f", maxDrift) + "s)."
            );
        }
    }

    private static VerifiedBitstreamEvidence verifyProbedH264BitstreamConformance(
            String contextLabel,
            FfprobeMediaSourceProbe.HlsPlaylistProbe probed,
            HlsH264LevelConformance.AvcSpsInfo spsInfo,
            HlsLadderPlanner.VideoTierSpec tier,
            double expectedEffectiveFps,
            boolean strictOptimizedProfile
    ) {
        String expectedH264Level = tier.h264Level();
        Integer expectedMaxRefFrames = tier.maxRefFrames();

        if (!strictOptimizedProfile) {
            if (expectedH264Level != null && !expectedH264Level.isBlank()) {
                if (probed.profile() != null && !probed.profile().isBlank()
                        && !probed.profile().toLowerCase(Locale.ROOT).contains("high")) {
                    throw new HlsPackageVerificationException(
                            "Video stream " + contextLabel + " expected H.264 High profile, got '" + probed.profile() + "'."
                    );
                }
                if (probed.level() > 0) {
                    int maxAllowedLevelIdc = HlsH264LevelConformance.parseLevelIdc(expectedH264Level);
                    if (probed.level() > maxAllowedLevelIdc) {
                        throw new HlsPackageVerificationException(
                                "Video stream " + contextLabel + " H.264 level_idc (" + probed.level()
                                        + ") exceeds planned compliant level " + expectedH264Level
                                        + " (level_idc=" + maxAllowedLevelIdc + ")."
                        );
                    }
                }
            }
            if (expectedMaxRefFrames != null && expectedMaxRefFrames > 0) {
                if (probed.refs() > expectedMaxRefFrames) {
                    throw new HlsPackageVerificationException(
                            "Video stream " + contextLabel + " H.264 reference frame count (refs=" + probed.refs()
                                    + ") exceeds profile limit (ref<=" + expectedMaxRefFrames + ")."
                    );
                }
                if (spsInfo != null && spsInfo.maxNumRefFrames() > expectedMaxRefFrames) {
                    throw new HlsPackageVerificationException(
                            "Video stream " + contextLabel + " SPS max_num_ref_frames (" + spsInfo.maxNumRefFrames()
                                    + ") exceeds profile limit (ref<=" + expectedMaxRefFrames + ")."
                    );
                }
            }
            int observedLevel = spsInfo != null ? spsInfo.levelIdc() : probed.level();
            int observedRefs = spsInfo != null ? spsInfo.maxNumRefFrames() : probed.refs();
            String observedCodec = spsInfo != null
                    ? spsInfo.avc1CodecString()
                    : HlsH264LevelConformance.formatAvc1CodecString(probed.profile(), probed.level());
            return new VerifiedBitstreamEvidence(
                    probed.profile(),
                    observedLevel,
                    probed.pixelFormat(),
                    probed.frameRate(),
                    observedRefs,
                    observedCodec
            );
        }

        // Strict verification for efficient-h264-v1: fail closed on missing/invalid/nonconforming evidence.
        if (expectedH264Level == null || expectedH264Level.isBlank()) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " requires an explicit planned H.264 level for strict verification."
            );
        }
        if (expectedMaxRefFrames == null || expectedMaxRefFrames < 1) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " requires an explicit planned H.264 reference-frame cap."
            );
        }
        String probedProfile = probed.profile() == null ? "" : probed.profile().trim();
        if (probedProfile.isEmpty() || !"high".equalsIgnoreCase(probedProfile)) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " requires exact H.264 High profile, got '" + probedProfile + "'."
            );
        }
        String probedPixFmt = probed.pixelFormat() == null ? "" : probed.pixelFormat().trim().toLowerCase(Locale.ROOT);
        if (!"yuv420p".equals(probedPixFmt)) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " requires 8-bit yuv420p pixel format, got '" + probed.pixelFormat() + "'."
            );
        }
        if (probed.level() <= 0) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " missing required actual H.264 level_idc from ffprobe (level=" + probed.level() + ")."
            );
        }
        int maxAllowedLevelIdc = HlsH264LevelConformance.parseLevelIdc(expectedH264Level);
        if (probed.level() > maxAllowedLevelIdc) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " actual H.264 level_idc (" + probed.level()
                            + ") exceeds planned compliant level " + expectedH264Level
                            + " (level_idc=" + maxAllowedLevelIdc + ")."
            );
        }
        if (!Double.isFinite(probed.frameRate()) || probed.frameRate() <= 0.0) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " missing valid observed frame rate (fps=" + probed.frameRate() + ")."
            );
        }
        if (Double.isFinite(expectedEffectiveFps) && expectedEffectiveFps > 0.0) {
            double maxFpsSkew = Math.max(0.5, expectedEffectiveFps * 0.02);
            if (Math.abs(probed.frameRate() - expectedEffectiveFps) > maxFpsSkew) {
                throw new HlsPackageVerificationException(
                        String.format(
                                Locale.ROOT,
                                "Video stream %s observed frame rate (%.3f fps) diverges from planned source frame timing (%.3f fps).",
                                contextLabel, probed.frameRate(), expectedEffectiveFps
                        )
                );
            }
        }

        if (spsInfo == null) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " lacks required fMP4 initialization-segment avcC SPS provenance "
                            + "(ffprobe-only fallback is forbidden for strict optimized profiles)."
            );
        }
        if (!spsInfo.isHighProfile8Bit420()) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " init avcC SPS is not 8-bit 4:2:0 H.264 High profile "
                            + "(profile_idc=" + spsInfo.profileIdc()
                            + ", chroma=" + spsInfo.chromaFormatIdc()
                            + ", lumaDepth=" + spsInfo.bitDepthLuma()
                            + ", chromaDepth=" + spsInfo.bitDepthChroma() + ")."
            );
        }
        if (spsInfo.levelIdc() != probed.level()) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " init avcC SPS level_idc (" + spsInfo.levelIdc()
                            + ") disagrees with ffprobe level (" + probed.level() + ")."
            );
        }
        if (probed.refs() > 0 && probed.refs() > expectedMaxRefFrames) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " ffprobe reference frame count (refs=" + probed.refs()
                            + ") exceeds profile limit (ref<=" + expectedMaxRefFrames + ")."
            );
        }
        if (probed.refs() > 0 && probed.refs() > spsInfo.maxNumRefFrames()) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " ffprobe refs (" + probed.refs()
                            + ") exceeds init avcC SPS max_num_ref_frames (" + spsInfo.maxNumRefFrames() + ")."
            );
        }
        int observedMaxRefFrames = spsInfo.maxNumRefFrames();
        String verifiedCodec = spsInfo.avc1CodecString();

        HlsH264LevelConformance.verifyObservedHighProfileAnnexA(
                contextLabel,
                probed.width(),
                probed.height(),
                probed.frameRate(),
                probed.level(),
                observedMaxRefFrames,
                maxAllowedLevelIdc,
                expectedMaxRefFrames,
                tier.maxrateKbps(),
                tier.bufsizeKbps()
        );

        if (verifiedCodec == null || !verifiedCodec.toLowerCase(Locale.ROOT).startsWith("avc1.64")) {
            throw new HlsPackageVerificationException(
                    "Video stream " + contextLabel + " resolved unexpected verified codec string: " + verifiedCodec
            );
        }

        return new VerifiedBitstreamEvidence(
                probedProfile,
                probed.level(),
                probedPixFmt,
                probed.frameRate(),
                observedMaxRefFrames,
                verifiedCodec
        );
    }

    private static void verifyMasterManifestCodecMatchesBitstream(
            String contextLabel,
            String masterCodecsAttr,
            VerifiedBitstreamEvidence evidence
    ) {
        if (evidence == null || evidence.codecString() == null || evidence.codecString().isBlank()) {
            throw new HlsPackageVerificationException(
                    "Missing verified H.264 bitstream codec provenance for " + contextLabel + "."
            );
        }
        String masterAvc1 = extractPrimaryAvc1Codec(masterCodecsAttr);
        if (masterAvc1 == null || !masterAvc1.equalsIgnoreCase(evidence.codecString())) {
            throw new HlsPackageVerificationException(
                    "Master manifest CODECS mismatch for " + contextLabel + ": manifest declared '" + masterAvc1
                            + "' vs actual verified H.264 bitstream '" + evidence.codecString() + "'."
            );
        }
    }

    static Path safeResolveWithinRoot(Path realPackageRoot, Path baseDir, String rawUri) throws IOException {
        if (rawUri == null || rawUri.isBlank()) {
            throw new HlsPackageVerificationException("Blank URI reference rejected.");
        }
        String trimmed = rawUri.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                throw new HlsPackageVerificationException("Control character in URI rejected: " + trimmed);
            }
        }
        if (trimmed.contains("\\")
                || trimmed.startsWith("/")
                || trimmed.contains("://")
                || trimmed.contains(":")
                || trimmed.contains("?")
                || trimmed.contains("#")
                || trimmed.contains("..")) {
            throw new HlsPackageVerificationException("Unsafe/absolute/traversal URI escaping package root rejected: " + trimmed);
        }

        Path resolved = baseDir.resolve(trimmed).normalize();
        if (!resolved.startsWith(realPackageRoot)) {
            throw new HlsPackageVerificationException("Path traversal escaping package root rejected: " + trimmed);
        }

        // Verify no symbolic link occurs along any path component under package root
        Path rel = realPackageRoot.relativize(resolved);
        Path cursor = realPackageRoot;
        for (Path part : rel) {
            cursor = cursor.resolve(part);
            if (Files.isSymbolicLink(cursor)) {
                throw new HlsPackageVerificationException("Symbolic link path segment rejected: " + trimmed);
            }
        }

        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            Path realResolved = resolved.toRealPath();
            if (!realResolved.startsWith(realPackageRoot)) {
                throw new HlsPackageVerificationException("Resolved real path escapes package root: " + trimmed);
            }
            return realResolved;
        }
        return resolved;
    }

    private static void rejectUnsafeManifestDirective(String line, String playlistUri) {
        if (line.startsWith("#EXT-X-KEY:")
                || line.startsWith("#EXT-X-SESSION-KEY:")
                || line.startsWith("#EXT-X-BYTERANGE:")
                || line.startsWith("#EXT-X-PART:")
                || line.startsWith("#EXT-X-PRELOAD-HINT:")) {
            throw new HlsPackageVerificationException(
                    "Unsupported/untrusted HLS directive in local VOD package (" + playlistUri + "): " + line
            );
        }
    }

    public static void verifyInitSegmentFile(Path initPath, String uri) throws IOException {
        if (!Files.isRegularFile(initPath, LinkOption.NOFOLLOW_LINKS) || Files.size(initPath) < 16) {
            throw new HlsPackageVerificationException("Missing or truncated fMP4 init segment: " + uri);
        }
        List<String> topBoxes = readTopLevelBmffBoxes(initPath);
        if (!topBoxes.contains("ftyp") || !topBoxes.contains("moov")) {
            throw new HlsPackageVerificationException("Init segment " + uri + " missing required ftyp/moov fMP4 boxes: " + topBoxes);
        }
    }

    public static void verifyMediaSegmentFile(Path segPath, String uri) throws IOException {
        if (!Files.isRegularFile(segPath, LinkOption.NOFOLLOW_LINKS) || Files.size(segPath) < 16) {
            throw new HlsPackageVerificationException("Missing or truncated fMP4 media segment: " + uri);
        }
        List<String> topBoxes = readTopLevelBmffBoxes(segPath);
        if (!topBoxes.contains("moof") || !topBoxes.contains("mdat")) {
            throw new HlsPackageVerificationException("Media segment " + uri + " missing required moof/mdat fMP4 boxes: " + topBoxes);
        }
    }

    /**
     * Immutable evidence for a Stage 1 binary artifact ({@code init*.mp4} or {@code seg_*.m4s})
     * verified locally prior to upload/eviction and cryptographically bound to the exact physical
     * package identity, attempt token, rendition, initialization artifact, ISO-BMFF {@code tfdt}
     * timestamp, and bounded-window {@code ffprobe} verification result (Final Gate01 R3).
     */
    public record VerifiedSpoolBinary(
            String relativePath,
            long sizeBytes,
            String sha256Hex,
            boolean initSegment,
            Long bmffTfdtDecodeTime,
            java.util.UUID packageUuid,
            String attemptToken,
            String tierLabel,
            String initRelativePath,
            String initSha256Hex,
            boolean ffprobeVerified,
            int verificationWindowIndex,
            int windowPacketCount,
            double windowDurationSeconds,
            String verifiedProfile,
            int verifiedLevelIdc,
            String verifiedPixelFormat,
            double verifiedFrameRate,
            int verifiedMaxRefFrames,
            String verifiedCodecString
    ) {
        public VerifiedSpoolBinary(
                String relativePath,
                long sizeBytes,
                String sha256Hex,
                boolean initSegment,
                Long bmffTfdtDecodeTime,
                java.util.UUID packageUuid,
                String attemptToken,
                String tierLabel,
                String initRelativePath,
                String initSha256Hex,
                boolean ffprobeVerified,
                int verificationWindowIndex,
                int windowPacketCount,
                double windowDurationSeconds
        ) {
            this(
                    relativePath,
                    sizeBytes,
                    sha256Hex,
                    initSegment,
                    bmffTfdtDecodeTime,
                    packageUuid,
                    attemptToken,
                    tierLabel,
                    initRelativePath,
                    initSha256Hex,
                    ffprobeVerified,
                    verificationWindowIndex,
                    windowPacketCount,
                    windowDurationSeconds,
                    null,
                    0,
                    null,
                    0.0,
                    0,
                    null
            );
        }
    }

    /**
     * Immutable probe receipt produced by {@link #verifySpoolSegmentWindowWithFfprobe} for a
     * bounded consecutive window of finalized fMP4 segments anchored to the tier's {@code init*.mp4}.
     */
    public record SpoolWindowProbeEvidence(
            int windowIndex,
            int segmentCount,
            int packetCount,
            double durationSeconds,
            long elapsedMillis,
            String verifiedProfile,
            int verifiedLevelIdc,
            String verifiedPixelFormat,
            double verifiedFrameRate,
            int verifiedMaxRefFrames,
            String verifiedCodecString
    ) {
        public SpoolWindowProbeEvidence(
                int windowIndex,
                int segmentCount,
                int packetCount,
                double durationSeconds,
                long elapsedMillis
        ) {
            this(windowIndex, segmentCount, packetCount, durationSeconds, elapsedMillis, null, 0, null, 0.0, 0, null);
        }
    }

    /**
     * Verifies a single media segment's ISO-BMFF {@code moof/mdat} framing and extracts its
     * {@code moof/traf/tfdt} {@code baseMediaDecodeTime} when present (Corrective01 R3).
     */
    public static Long verifyMediaSegmentAndReadTfdt(Path segPath, String uri) throws IOException {
        verifyMediaSegmentFile(segPath, uri);
        Long tfdt = readMoofTfdtDecodeTime(segPath);
        if (tfdt != null && tfdt < 0L) {
            throw new HlsPackageVerificationException(
                    "Negative ISO-BMFF tfdt baseMediaDecodeTime in media segment: " + uri
            );
        }
        return tfdt;
    }

    /**
     * Runs real {@code ffprobe} media verification on a bounded consecutive window of finalized
     * {@code seg_*.m4s} segments anchored to the tier's original {@code init*.mp4} BEFORE those
     * segments are queued for upload or evicted from scratch (Final Gate01 R3).
     *
     * <p>Enforces exact equivalence with batch {@link #verify} across EVERY segment in EVERY
     * rendition: single stream, {@code video/h264} codec, exact planned {@code width x height}
     * dimensions, {@code packetCount >= segmentCount}, and {@code durationSeconds > 0}. Uses a
     * tiny ephemeral verification playlist deleted immediately in {@code finally}.
     */
    public SpoolWindowProbeEvidence verifySpoolSegmentWindowWithFfprobe(
            Path tierDir,
            String initFileName,
            List<String> segmentFileNamesInOrder,
            int nominalSegmentDurationSeconds,
            HlsLadderPlanner.VideoTierSpec expectedTier,
            int windowIndex
    ) throws IOException, InterruptedException, TimeoutException {
        return verifySpoolSegmentWindowWithFfprobe(
                tierDir,
                initFileName,
                segmentFileNamesInOrder,
                nominalSegmentDurationSeconds,
                expectedTier,
                windowIndex,
                com.universe.media.domain.HlsEncodingProfile.COMPAT_H264_V1,
                0.0
        );
    }

    public SpoolWindowProbeEvidence verifySpoolSegmentWindowWithFfprobe(
            Path tierDir,
            String initFileName,
            List<String> segmentFileNamesInOrder,
            int nominalSegmentDurationSeconds,
            HlsLadderPlanner.VideoTierSpec expectedTier,
            int windowIndex,
            com.universe.media.domain.HlsEncodingProfile encodingProfile,
            double expectedEffectiveFps
    ) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(tierDir, "tierDir cannot be null.");
        Objects.requireNonNull(expectedTier, "expectedTier cannot be null.");
        com.universe.media.domain.HlsEncodingProfile effectiveProfile =
                com.universe.media.domain.HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
        if (initFileName == null || initFileName.isBlank() || initFileName.contains("/") || initFileName.contains("\\")) {
            throw new HlsPackageVerificationException("Invalid spool init filename for ffprobe: " + initFileName);
        }
        if (segmentFileNamesInOrder == null || segmentFileNamesInOrder.isEmpty()) {
            throw new HlsPackageVerificationException("Spool ffprobe verification window cannot be empty.");
        }
        for (String segName : segmentFileNamesInOrder) {
            if (segName == null || segName.isBlank() || segName.contains("/") || segName.contains("\\")) {
                throw new HlsPackageVerificationException("Invalid spool segment filename for ffprobe: " + segName);
            }
        }
        Path realTierDir = tierDir.toRealPath();
        Path initPath = safeResolveWithinRoot(realTierDir, realTierDir, initFileName);
        HlsH264LevelConformance.AvcSpsInfo spsInfo =
                HlsH264LevelConformance.inspectInitSegmentAvcSps(initPath).orElse(null);
        int segDur = Math.max(1, nominalSegmentDurationSeconds);
        int targetDur = segDur + 2;
        StringBuilder sb = new StringBuilder(256);
        sb.append("#EXTM3U\n")
                .append("#EXT-X-VERSION:7\n")
                .append("#EXT-X-TARGETDURATION:").append(targetDur).append('\n')
                .append("#EXT-X-MEDIA-SEQUENCE:0\n")
                .append("#EXT-X-PLAYLIST-TYPE:VOD\n")
                .append("#EXT-X-MAP:URI=\"").append(initFileName).append("\"\n");
        for (String segName : segmentFileNamesInOrder) {
            sb.append("#EXTINF:").append(segDur).append(".000,\n")
                    .append(segName).append('\n');
        }
        sb.append("#EXT-X-ENDLIST\n");

        Path probePlaylist = realTierDir.resolve(".spool_probe_w" + windowIndex + ".m3u8");
        Files.writeString(probePlaylist, sb.toString(), StandardCharsets.UTF_8);
        long startNanos = System.nanoTime();
        try {
            FfprobeMediaSourceProbe.HlsPlaylistProbe probed = probe.probeHlsMediaPlaylist(probePlaylist);
            if (probed.streamCount() != 1) {
                throw new HlsPackageVerificationException(
                        "Spool tier " + expectedTier.label() + " window#" + windowIndex
                                + " must contain exactly 1 stream, found " + probed.streamCount()
                );
            }
            if (probed.packetCount() < segmentFileNamesInOrder.size()
                    || !Double.isFinite(probed.durationSeconds())
                    || probed.durationSeconds() <= 0.0) {
                throw new HlsPackageVerificationException(
                        "Spool tier " + expectedTier.label() + " window#" + windowIndex
                                + " failed packet/duration ffprobe check (packets=" + probed.packetCount()
                                + ", segments=" + segmentFileNamesInOrder.size()
                                + ", duration=" + probed.durationSeconds() + "s)."
                );
            }
            if (!"video".equals(probed.codecType()) || !"h264".equals(probed.codecName())) {
                throw new HlsPackageVerificationException(
                        "Spool tier " + expectedTier.label() + " window#" + windowIndex
                                + " probed unexpected stream: " + probed.codecType() + "/" + probed.codecName()
                );
            }
            if (probed.width() != expectedTier.width() || probed.height() != expectedTier.height()) {
                throw new HlsPackageVerificationException(
                        "Spool tier " + expectedTier.label() + " window#" + windowIndex
                                + " dimension mismatch: expected " + expectedTier.width() + "x" + expectedTier.height()
                                + ", got " + probed.width() + "x" + probed.height()
                );
            }
            VerifiedBitstreamEvidence evidence = verifyProbedH264BitstreamConformance(
                    "spool tier " + expectedTier.label() + " window#" + windowIndex,
                    probed,
                    spsInfo,
                    expectedTier,
                    expectedEffectiveFps,
                    effectiveProfile.requiresStrictBitstreamMetadata()
            );
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new SpoolWindowProbeEvidence(
                    windowIndex,
                    segmentFileNamesInOrder.size(),
                    probed.packetCount(),
                    probed.durationSeconds(),
                    elapsedMs,
                    evidence.profile(),
                    evidence.levelIdc(),
                    evidence.pixelFormat(),
                    evidence.frameRate(),
                    evidence.maxRefFrames(),
                    evidence.codecString()
            );
        } finally {
            Files.deleteIfExists(probePlaylist);
        }
    }

    /**
     * Verifies finalized {@code master.m3u8} and every tier {@code playlist.m3u8} after FFmpeg
     * completes in streaming-spool mode (Final Gate01 R3).
     *
     * <p>Enforces per-segment (NOT tier-level-only) verification equivalence:
     * <ul>
     *   <li>EVERY media segment referenced by every tier playlist MUST carry {@code ffprobeVerified == true},
     *       positive packet/duration window evidence, and exact cryptographic binding to the current
     *       {@code expectedPackageUuid}, {@code expectedAttemptToken}, {@code tier.label()}, and the
     *       exact {@code #EXT-X-MAP} init segment relative path and SHA-256 digest.</li>
     *   <li>Media segments MUST have strictly monotonic ISO-BMFF {@code tfdt} timestamps when present.</li>
     *   <li>Uploaded binary inventory MUST match playlist references 1:1 with zero missing or stray files.</li>
     *   <li>Cross-tier segment counts and {@code #EXTINF} durations MUST align within {@code 0.25s}.</li>
     * </ul>
     */
    public LocalHlsVerificationReport verifySpoolFinalizedVideoManifests(
            Path packageRoot,
            HlsLadderPlanner.HlsPackagingPlan plan,
            java.util.Map<String, VerifiedSpoolBinary> uploadedBinaries,
            java.util.UUID expectedPackageUuid,
            String expectedAttemptToken
    ) throws IOException {
        Objects.requireNonNull(packageRoot, "packageRoot cannot be null.");
        Objects.requireNonNull(plan, "plan cannot be null.");
        Objects.requireNonNull(uploadedBinaries, "uploadedBinaries cannot be null.");
        Objects.requireNonNull(expectedPackageUuid, "expectedPackageUuid cannot be null.");
        if (expectedAttemptToken == null || expectedAttemptToken.isBlank()) {
            throw new IllegalArgumentException("expectedAttemptToken cannot be blank.");
        }
        if (plan.includeAudio()) {
            throw new IllegalArgumentException("verifySpoolFinalizedVideoManifests is strictly for VIDEO_ONLY plans.");
        }
        if (!Files.isDirectory(packageRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(packageRoot)) {
            throw new HlsPackageVerificationException("Package root missing or symbolic link: " + packageRoot);
        }
        Path realRoot = packageRoot.toRealPath();
        Path masterPath = safeResolveWithinRoot(realRoot, realRoot, "master.m3u8");
        if (!Files.isRegularFile(masterPath, LinkOption.NOFOLLOW_LINKS) || Files.size(masterPath) == 0L) {
            throw new HlsPackageVerificationException("Missing or empty master.m3u8 after spool encode.");
        }

        byte[] masterBytes = Files.readAllBytes(masterPath);
        String masterSha256 = sha256Hex(masterBytes);
        List<String> masterLines = List.of(new String(masterBytes, StandardCharsets.UTF_8).split("\\r?\\n"));
        if (masterLines.isEmpty() || !"#EXTM3U".equals(masterLines.get(0).trim())) {
            throw new HlsPackageVerificationException("master.m3u8 missing #EXTM3U header.");
        }
        if (extractHlsVersion(masterLines) < 7) {
            throw new HlsPackageVerificationException("master.m3u8 #EXT-X-VERSION must be >= 7.");
        }

        List<String> streamInfLines = new ArrayList<>();
        List<String> streamUriLines = new ArrayList<>();
        for (int i = 0; i < masterLines.size(); i++) {
            String line = masterLines.get(i).trim();
            if (line.isEmpty()) {
                continue;
            }
            rejectUnsafeManifestDirective(line, "master.m3u8");
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) {
                throw new HlsPackageVerificationException("VIDEO_ONLY spool master.m3u8 must not declare audio media.");
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                String uri = findNextNonEmptyLine(masterLines, i + 1);
                if (uri == null || uri.startsWith("#")) {
                    throw new HlsPackageVerificationException("Missing variant URI after #EXT-X-STREAM-INF.");
                }
                streamInfLines.add(line);
                streamUriLines.add(uri);
            }
        }
        if (streamInfLines.size() != plan.videoTiers().size()) {
            throw new HlsPackageVerificationException(
                    "Spool master.m3u8 variant count mismatch: expected=" + plan.videoTiers().size()
                            + ", actual=" + streamInfLines.size()
            );
        }

        java.util.Map<String, HlsLadderPlanner.VideoTierSpec> tierByRes = new java.util.LinkedHashMap<>();
        for (HlsLadderPlanner.VideoTierSpec t : plan.videoTiers()) {
            tierByRes.put(t.width() + "x" + t.height(), t);
        }

        java.util.Set<Path> verifiedLocalManifests = new java.util.HashSet<>();
        verifiedLocalManifests.add(masterPath.toRealPath());
        java.util.Set<String> referencedBinaries = new java.util.HashSet<>();
        java.util.Set<String> seenInitRelPaths = new java.util.HashSet<>();
        java.util.Map<String, Integer> videoSegCounts = new java.util.LinkedHashMap<>();
        java.util.Map<String, List<Double>> videoExtinfByTier = new java.util.LinkedHashMap<>();
        java.util.Map<String, VerifiedTierRenditionMetadata> verifiedTierMetadata = new java.util.LinkedHashMap<>();

        int expectedSegmentCount = -1;
        List<Double> referenceDurations = null;
        long totalBytes = masterBytes.length;

        for (int i = 0; i < streamInfLines.size(); i++) {
            String infLine = streamInfLines.get(i);
            String uri = streamUriLines.get(i);

            Matcher resMatcher = RESOLUTION_ATTR_PATTERN.matcher(infLine);
            if (!resMatcher.find()) {
                throw new HlsPackageVerificationException("Missing RESOLUTION on #EXT-X-STREAM-INF: " + infLine);
            }
            String resKey = resMatcher.group(1) + "x" + resMatcher.group(2);
            HlsLadderPlanner.VideoTierSpec tier = tierByRes.remove(resKey);
            if (tier == null) {
                throw new HlsPackageVerificationException("Unexpected or duplicate variant resolution in spool master.m3u8: " + resKey);
            }
            Matcher bwMatcher = BANDWIDTH_ATTR_PATTERN.matcher(infLine);
            if (!bwMatcher.find()) {
                throw new HlsPackageVerificationException("Invalid or missing BANDWIDTH on variant " + resKey);
            }
            long masterBandwidthBps = Long.parseLong(bwMatcher.group(1));
            if (masterBandwidthBps <= 0L) {
                throw new HlsPackageVerificationException("Invalid or missing BANDWIDTH on variant " + resKey);
            }
            String codecs = requireAttr(CODECS_ATTR_PATTERN, infLine, "CODECS");
            if (!codecs.contains("avc1.") || codecs.contains("mp4a.") || AUDIO_ATTR_PATTERN.matcher(infLine).find()) {
                throw new HlsPackageVerificationException("Invalid VIDEO_ONLY codecs/audio attrs on variant " + resKey + ": " + infLine);
            }

            Path playlistPath = safeResolveWithinRoot(realRoot, realRoot, uri);
            if (!Files.isRegularFile(playlistPath, LinkOption.NOFOLLOW_LINKS) || Files.size(playlistPath) == 0L) {
                throw new HlsPackageVerificationException("Missing or empty spool media playlist: " + uri);
            }
            Path realPlaylistPath = playlistPath.toRealPath();
            if (!verifiedLocalManifests.add(realPlaylistPath)) {
                throw new HlsPackageVerificationException("Duplicate media playlist reference: " + uri);
            }
            totalBytes += Files.size(realPlaylistPath);

            List<String> lines = Files.readAllLines(realPlaylistPath, StandardCharsets.UTF_8);
            if (lines.isEmpty() || !"#EXTM3U".equals(lines.get(0).trim())) {
                throw new HlsPackageVerificationException("Media playlist missing #EXTM3U: " + uri);
            }
            if (extractHlsVersion(lines) < 7) {
                throw new HlsPackageVerificationException("Media playlist #EXT-X-VERSION < 7: " + uri);
            }
            if (lines.stream().map(String::trim).noneMatch("#EXT-X-PLAYLIST-TYPE:VOD"::equals)) {
                throw new HlsPackageVerificationException("Media playlist missing #EXT-X-PLAYLIST-TYPE:VOD: " + uri);
            }

            String tierPrefix = tier.relativeDir() + "/";
            String initUri = null;
            String expectedInitRel = null;
            String expectedInitSha256 = null;
            boolean seenEndlist = false;
            List<Double> extinfDurations = new ArrayList<>();
            long previousTfdt = -1L;
            long peakSegmentBitrateBps = 0L;
            long tierSegmentBytes = 0L;
            double tierSegmentDuration = 0.0;
            boolean strictOptimizedProfile = plan.encodingProfile().requiresStrictBitstreamMetadata();
            VerifiedBitstreamEvidence tierSpoolEvidence = null;

            for (int l = 0; l < lines.size(); l++) {
                String line = lines.get(l).trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (seenEndlist) {
                    throw new HlsPackageVerificationException("Trailing content after #EXT-X-ENDLIST in " + uri);
                }
                rejectUnsafeManifestDirective(line, uri);
                if ("#EXT-X-ENDLIST".equals(line)) {
                    seenEndlist = true;
                } else if (line.startsWith("#EXT-X-MAP:")) {
                    if (initUri != null) {
                        throw new HlsPackageVerificationException("Duplicate #EXT-X-MAP in " + uri);
                    }
                    initUri = requireAttr(URI_ATTR_PATTERN, line, "URI");
                    String initRel = tierPrefix + initUri;
                    VerifiedSpoolBinary bin = uploadedBinaries.get(initRel);
                    if (bin == null || !bin.initSegment()) {
                        throw new HlsPackageVerificationException("Spool init segment missing from verified uploads: " + initRel);
                    }
                    if (!expectedPackageUuid.equals(bin.packageUuid()) || !expectedAttemptToken.equals(bin.attemptToken())) {
                        throw new HlsPackageVerificationException(
                                "Spool init segment attempt/package ownership mismatch for " + initRel
                        );
                    }
                    if (!tier.label().equals(bin.tierLabel())) {
                        throw new HlsPackageVerificationException(
                                "Spool init segment rendition mismatch for " + initRel + ": expected=" + tier.label()
                                        + ", actual=" + bin.tierLabel()
                        );
                    }
                    if (!seenInitRelPaths.add(initRel) || !referencedBinaries.add(initRel)) {
                        throw new HlsPackageVerificationException("Duplicate/colliding spool init segment: " + initRel);
                    }
                    expectedInitRel = initRel;
                    expectedInitSha256 = bin.sha256Hex();
                    totalBytes += bin.sizeBytes();
                } else if (line.startsWith("#EXTINF:")) {
                    double dur = Double.parseDouble(line.substring("#EXTINF:".length()).split(",")[0].trim());
                    if (dur <= 0.0) {
                        throw new HlsPackageVerificationException("Non-positive #EXTINF duration in " + uri + ": " + dur);
                    }
                    String segUri = findNextNonEmptyLine(lines, l + 1);
                    if (segUri == null || segUri.startsWith("#")) {
                        throw new HlsPackageVerificationException("Missing segment URI after #EXTINF in " + uri);
                    }
                    String segRel = tierPrefix + segUri;
                    VerifiedSpoolBinary bin = uploadedBinaries.get(segRel);
                    if (bin == null || bin.initSegment()) {
                        throw new HlsPackageVerificationException("Spool media segment missing from verified uploads: " + segRel);
                    }
                    if (!bin.ffprobeVerified()) {
                        throw new HlsPackageVerificationException(
                                "Spool media segment lacks mandatory bounded-window ffprobe verification: " + segRel
                        );
                    }
                    if (!expectedPackageUuid.equals(bin.packageUuid()) || !expectedAttemptToken.equals(bin.attemptToken())) {
                        throw new HlsPackageVerificationException(
                                "Spool media segment attempt/package ownership mismatch for " + segRel
                        );
                    }
                    if (!tier.label().equals(bin.tierLabel())) {
                        throw new HlsPackageVerificationException(
                                "Spool media segment rendition mismatch for " + segRel + ": expected=" + tier.label()
                                        + ", actual=" + bin.tierLabel()
                        );
                    }
                    if (expectedInitRel == null
                            || !expectedInitRel.equals(bin.initRelativePath())
                            || expectedInitSha256 == null
                            || !expectedInitSha256.equals(bin.initSha256Hex())) {
                        throw new HlsPackageVerificationException(
                                "Spool media segment init association mismatch for " + segRel
                                        + ": expected init=" + expectedInitRel + ", actual=" + bin.initRelativePath()
                        );
                    }
                    if (bin.windowPacketCount() <= 0 || !Double.isFinite(bin.windowDurationSeconds()) || bin.windowDurationSeconds() <= 0.0) {
                        throw new HlsPackageVerificationException(
                                "Spool media segment lacks valid packet/duration ffprobe evidence: " + segRel
                        );
                    }
                    VerifiedBitstreamEvidence segEvidence = extractAndValidateSpoolSegmentEvidence(
                            segRel,
                            bin,
                            tier,
                            plan.effectiveFps(),
                            strictOptimizedProfile
                    );
                    if (segEvidence != null) {
                        if (tierSpoolEvidence == null) {
                            tierSpoolEvidence = segEvidence;
                        } else if (strictOptimizedProfile) {
                            verifyConsistentSpoolTierEvidence(segRel, tierSpoolEvidence, segEvidence);
                        }
                    }
                    if (!referencedBinaries.add(segRel)) {
                        throw new HlsPackageVerificationException("Duplicate spool media segment reference: " + segRel);
                    }
                    if (bin.bmffTfdtDecodeTime() != null) {
                        long tfdt = bin.bmffTfdtDecodeTime();
                        if (tfdt < 0L) {
                            throw new HlsPackageVerificationException("Negative spool segment tfdt in " + segRel + ": " + tfdt);
                        }
                        if (previousTfdt >= 0L && tfdt <= previousTfdt) {
                            throw new HlsPackageVerificationException(
                                    "Non-monotonic spool segment tfdt (" + tfdt + " <= " + previousTfdt + ") at " + segRel
                            );
                        }
                        previousTfdt = tfdt;
                    }
                    totalBytes += bin.sizeBytes();
                    if (dur > 0.0 && bin.sizeBytes() > 0L) {
                        tierSegmentBytes += bin.sizeBytes();
                        tierSegmentDuration += dur;
                        long segBps = (long) Math.ceil((bin.sizeBytes() * 8.0) / dur);
                        if (segBps > peakSegmentBitrateBps) {
                            peakSegmentBitrateBps = segBps;
                        }
                    }
                    extinfDurations.add(dur);
                }
            }
            if (!seenEndlist || initUri == null || extinfDurations.isEmpty()) {
                throw new HlsPackageVerificationException("Incomplete spool media playlist: " + uri);
            }
            if (strictOptimizedProfile) {
                if (tierSpoolEvidence == null) {
                    throw new HlsPackageVerificationException(
                            "Spool tier " + tier.label() + " lacks required verified H.264 bitstream provenance."
                    );
                }
                verifyMasterManifestCodecMatchesBitstream(
                        "spool variant " + tier.label(),
                        codecs,
                        tierSpoolEvidence
                );
            }
            long avgSegmentBitrateBps = (tierSegmentDuration > 0.0 && tierSegmentBytes > 0L)
                    ? (long) Math.ceil((tierSegmentBytes * 8.0) / tierSegmentDuration)
                    : 0L;

            videoSegCounts.put(tier.label(), extinfDurations.size());
            videoExtinfByTier.put(tier.label(), List.copyOf(extinfDurations));
            verifiedTierMetadata.put(
                    tier.label(),
                    buildVerifiedTierMetadata(
                            tier,
                            masterBandwidthBps,
                            peakSegmentBitrateBps,
                            avgSegmentBitrateBps,
                            codecs,
                            tierSpoolEvidence,
                            plan.effectiveFps(),
                            strictOptimizedProfile,
                            initUri
                    )
            );
            if (expectedSegmentCount < 0) {
                expectedSegmentCount = extinfDurations.size();
                referenceDurations = extinfDurations;
            } else {
                if (extinfDurations.size() != expectedSegmentCount) {
                    throw new HlsPackageVerificationException(
                            "Spool segment count mismatch across tiers: " + tier.label()
                                    + " has " + extinfDurations.size() + " vs " + expectedSegmentCount
                    );
                }
                for (int s = 0; s < extinfDurations.size(); s++) {
                    double diff = Math.abs(extinfDurations.get(s) - referenceDurations.get(s));
                    if (diff > MAX_SEGMENT_DURATION_SKEW_SECONDS) {
                        throw new HlsPackageVerificationException(
                                "Spool segment boundary drift at index " + s + " for " + tier.label() + ": diff=" + diff + "s"
                        );
                    }
                }
            }
        }

        if (!tierByRes.isEmpty()) {
            throw new HlsPackageVerificationException("Missing planned video variants from spool master.m3u8: " + tierByRes.keySet());
        }
        if (referencedBinaries.size() != uploadedBinaries.size()) {
            throw new HlsPackageVerificationException(
                    "Uploaded spool binaries (" + uploadedBinaries.size()
                            + ") mismatch playlist references (" + referencedBinaries.size() + ")."
            );
        }

        // Verify zero stray regular files remain on disk outside the expected manifests
        try (Stream<Path> walk = Files.walk(realRoot)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p)) {
                    throw new HlsPackageVerificationException("Symbolic link forbidden inside spool root: " + realRoot.relativize(p));
                }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    Path realEntry = p.toRealPath();
                    if (!verifiedLocalManifests.contains(realEntry)) {
                        throw new HlsPackageVerificationException(
                                "Unexpected unreferenced or un-evicted file in spool root: " + realRoot.relativize(realEntry)
                        );
                    }
                }
            }
        }

        String renditionsJson = buildCompactRenditionsJson(plan, videoSegCounts, verifiedTierMetadata, 0);
        int totalObjects = verifiedLocalManifests.size() + uploadedBinaries.size();
        return new LocalHlsVerificationReport(
                totalBytes,
                totalObjects,
                verifiedLocalManifests.size(),
                seenInitRelPaths.size(),
                videoSegCounts,
                0,
                masterSha256,
                videoExtinfByTier,
                List.of(),
                "NONE",
                renditionsJson
        );
    }

    private static List<String> readTopLevelBmffBoxes(Path file) throws IOException {
        List<String> boxes = new ArrayList<>();
        ByteBuffer header = ByteBuffer.allocate(8);
        try (SeekableByteChannel ch = Files.newByteChannel(file)) {
            long fileSize = ch.size();
            long pos = 0L;
            while (pos + 8 <= fileSize) {
                header.clear();
                ch.position(pos);
                int read = ch.read(header);
                if (read < 8) {
                    throw new HlsPackageVerificationException("Truncated BMFF box header in: " + file.getFileName());
                }
                header.flip();
                long boxSize = Integer.toUnsignedLong(header.getInt());
                byte[] typeBytes = new byte[4];
                header.get(typeBytes);
                String type = new String(typeBytes, StandardCharsets.US_ASCII);
                if (boxSize < 8 || pos + boxSize > fileSize) {
                    throw new HlsPackageVerificationException(
                            "Corrupt or truncated BMFF box '" + type + "' (declared=" + boxSize
                                    + ", remaining=" + (fileSize - pos) + ") in: " + file.getFileName()
                    );
                }
                boxes.add(type);
                pos += boxSize;
            }
            if (pos != fileSize) {
                throw new HlsPackageVerificationException("Trailing unframed bytes in fMP4 file: " + file.getFileName());
            }
        }
        return boxes;
    }

    /**
     * When segments contain real {@code moof/traf/tfdt} sub-boxes, verifies that every {@code tfdt}
     * {@code baseMediaDecodeTime} is non-negative and strictly increasing across segment order.
     */
    private static boolean verifyAudioBmffTimeline(List<Path> segmentPaths) throws IOException {
        boolean inspectedAnyTfdt = false;
        long previousTfdt = -1L;
        for (Path segPath : segmentPaths) {
            Long tfdt = readMoofTfdtDecodeTime(segPath);
            if (tfdt != null) {
                inspectedAnyTfdt = true;
                if (tfdt < 0L) {
                    throw new HlsPackageVerificationException(
                            "Negative ISO-BMFF tfdt baseMediaDecodeTime in audio segment: " + segPath.getFileName()
                    );
                }
                if (previousTfdt >= 0L && tfdt <= previousTfdt) {
                    throw new HlsPackageVerificationException(
                            "Non-monotonic audio segment tfdt timestamp (" + tfdt + " <= " + previousTfdt
                                    + ") at " + segPath.getFileName()
                    );
                }
                previousTfdt = tfdt;
            }
        }
        return inspectedAnyTfdt;
    }

    private static Long readMoofTfdtDecodeTime(Path segPath) throws IOException {
        try (SeekableByteChannel ch = Files.newByteChannel(segPath)) {
            long fileSize = ch.size();
            long pos = 0L;
            ByteBuffer header = ByteBuffer.allocate(8);
            while (pos + 8 <= fileSize) {
                header.clear();
                ch.position(pos);
                if (ch.read(header) < 8) {
                    return null;
                }
                header.flip();
                long boxSize = Integer.toUnsignedLong(header.getInt());
                byte[] typeBytes = new byte[4];
                header.get(typeBytes);
                String type = new String(typeBytes, StandardCharsets.US_ASCII);
                if (boxSize < 8 || pos + boxSize > fileSize) {
                    throw new HlsPackageVerificationException("Malformed BMFF box while inspecting tfdt in: " + segPath.getFileName());
                }
                if ("moof".equals(type) && boxSize > 8) {
                    return findTfdtInContainer(ch, pos + 8, pos + boxSize, segPath);
                }
                pos += boxSize;
            }
        }
        return null;
    }

    private static Long findTfdtInContainer(SeekableByteChannel ch, long start, long end, Path segPath) throws IOException {
        long pos = start;
        ByteBuffer header = ByteBuffer.allocate(8);
        while (pos + 8 <= end) {
            header.clear();
            ch.position(pos);
            if (ch.read(header) < 8) {
                return null;
            }
            header.flip();
            long boxSize = Integer.toUnsignedLong(header.getInt());
            byte[] typeBytes = new byte[4];
            header.get(typeBytes);
            String type = new String(typeBytes, StandardCharsets.US_ASCII);
            if (boxSize < 8 || pos + boxSize > end) {
                throw new HlsPackageVerificationException("Malformed child BMFF box in: " + segPath.getFileName());
            }
            if ("traf".equals(type) && boxSize > 8) {
                Long nested = findTfdtInContainer(ch, pos + 8, pos + boxSize, segPath);
                if (nested != null) {
                    return nested;
                }
            } else if ("tfdt".equals(type)) {
                long payloadSize = boxSize - 8;
                if (payloadSize < 8) {
                    throw new HlsPackageVerificationException("Truncated tfdt box in: " + segPath.getFileName());
                }
                ByteBuffer payload = ByteBuffer.allocate((int) Math.min(16, payloadSize));
                ch.position(pos + 8);
                ch.read(payload);
                payload.flip();
                int versionAndFlags = payload.getInt();
                int version = (versionAndFlags >>> 24) & 0xFF;
                if (version == 0) {
                    return Integer.toUnsignedLong(payload.getInt());
                }
                if (version == 1) {
                    if (payloadSize < 12) {
                        throw new HlsPackageVerificationException("Truncated v1 tfdt box in: " + segPath.getFileName());
                    }
                    long val = payload.getLong();
                    if (val < 0L) {
                        throw new HlsPackageVerificationException("Overflow/negative v1 tfdt box in: " + segPath.getFileName());
                    }
                    return val;
                }
                throw new HlsPackageVerificationException("Unsupported tfdt version " + version + " in: " + segPath.getFileName());
            }
            pos += boxSize;
        }
        return null;
    }

    private static int extractHlsVersion(List<String> lines) {
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-VERSION:")) {
                try {
                    return Integer.parseInt(line.substring("#EXT-X-VERSION:".length()).trim());
                } catch (NumberFormatException e) {
                    throw new HlsPackageVerificationException("Malformed #EXT-X-VERSION: " + line, e);
                }
            }
        }
        return 0;
    }

    private static String findNextNonEmptyLine(List<String> lines, int startIdx) {
        for (int i = startIdx; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return null;
    }

    private static String requireAttr(Pattern pattern, String line, String attrName) {
        Matcher m = pattern.matcher(line);
        if (!m.find() || m.group(1).isBlank()) {
            throw new HlsPackageVerificationException("Missing required attribute '" + attrName + "' in line: " + line);
        }
        return m.group(1);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes)).toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
    }

    private static VerifiedBitstreamEvidence extractAndValidateSpoolSegmentEvidence(
            String segRel,
            VerifiedSpoolBinary bin,
            HlsLadderPlanner.VideoTierSpec tier,
            double expectedEffectiveFps,
            boolean strictOptimizedProfile
    ) {
        boolean hasAnyEvidence = (bin.verifiedProfile() != null && !bin.verifiedProfile().isBlank())
                || bin.verifiedLevelIdc() > 0
                || (bin.verifiedPixelFormat() != null && !bin.verifiedPixelFormat().isBlank())
                || bin.verifiedFrameRate() > 0.0
                || bin.verifiedMaxRefFrames() > 0
                || (bin.verifiedCodecString() != null && !bin.verifiedCodecString().isBlank());
        if (!strictOptimizedProfile) {
            if (!hasAnyEvidence) {
                return null;
            }
            return new VerifiedBitstreamEvidence(
                    bin.verifiedProfile(),
                    bin.verifiedLevelIdc(),
                    bin.verifiedPixelFormat(),
                    bin.verifiedFrameRate(),
                    bin.verifiedMaxRefFrames(),
                    bin.verifiedCodecString()
            );
        }

        if (bin.verifiedProfile() == null || !"high".equalsIgnoreCase(bin.verifiedProfile().trim())) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing or invalid verified H.264 High profile provenance: '"
                            + bin.verifiedProfile() + "'."
            );
        }
        if (bin.verifiedPixelFormat() == null || !"yuv420p".equalsIgnoreCase(bin.verifiedPixelFormat().trim())) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing or invalid verified yuv420p pixel format provenance: '"
                            + bin.verifiedPixelFormat() + "'."
            );
        }
        if (bin.verifiedLevelIdc() <= 0) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing required verified H.264 level_idc provenance."
            );
        }
        if (!Double.isFinite(bin.verifiedFrameRate()) || bin.verifiedFrameRate() <= 0.0) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing required verified frame-rate provenance."
            );
        }
        if (Double.isFinite(expectedEffectiveFps) && expectedEffectiveFps > 0.0) {
            double maxFpsSkew = Math.max(0.5, expectedEffectiveFps * 0.02);
            if (Math.abs(bin.verifiedFrameRate() - expectedEffectiveFps) > maxFpsSkew) {
                throw new HlsPackageVerificationException(
                        String.format(
                                Locale.ROOT,
                                "Spool segment %s verified frame rate (%.3f fps) diverges from planned source frame timing (%.3f fps).",
                                segRel, bin.verifiedFrameRate(), expectedEffectiveFps
                        )
                );
            }
        }
        if (bin.verifiedMaxRefFrames() < 1) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing required verified H.264 reference-frame provenance."
            );
        }
        if (bin.verifiedCodecString() == null || !bin.verifiedCodecString().toLowerCase(Locale.ROOT).startsWith("avc1.64")) {
            throw new HlsPackageVerificationException(
                    "Spool segment " + segRel + " missing or invalid verified H.264 codec string provenance: '"
                            + bin.verifiedCodecString() + "'."
            );
        }
        if (tier.h264Level() == null || tier.h264Level().isBlank() || tier.maxRefFrames() == null || tier.maxRefFrames() < 1) {
            throw new HlsPackageVerificationException(
                    "Spool tier " + tier.label() + " missing planned H.264 conformance bounds."
            );
        }
        int maxAllowedLevelIdc = HlsH264LevelConformance.parseLevelIdc(tier.h264Level());
        HlsH264LevelConformance.verifyObservedHighProfileAnnexA(
                "spool segment " + segRel,
                tier.width(),
                tier.height(),
                bin.verifiedFrameRate(),
                bin.verifiedLevelIdc(),
                bin.verifiedMaxRefFrames(),
                maxAllowedLevelIdc,
                tier.maxRefFrames(),
                tier.maxrateKbps(),
                tier.bufsizeKbps()
        );
        return new VerifiedBitstreamEvidence(
                bin.verifiedProfile().trim(),
                bin.verifiedLevelIdc(),
                bin.verifiedPixelFormat().trim().toLowerCase(Locale.ROOT),
                bin.verifiedFrameRate(),
                bin.verifiedMaxRefFrames(),
                bin.verifiedCodecString().trim().toLowerCase(Locale.ROOT)
        );
    }

    private static void verifyConsistentSpoolTierEvidence(
            String segRel,
            VerifiedBitstreamEvidence baseline,
            VerifiedBitstreamEvidence current
    ) {
        if (!baseline.profile().equalsIgnoreCase(current.profile())
                || baseline.levelIdc() != current.levelIdc()
                || !baseline.pixelFormat().equalsIgnoreCase(current.pixelFormat())
                || baseline.maxRefFrames() != current.maxRefFrames()
                || !baseline.codecString().equalsIgnoreCase(current.codecString())) {
            throw new HlsPackageVerificationException(
                    "Inconsistent spool window bitstream provenance at " + segRel
                            + ": expected (" + baseline.profile() + "/L" + baseline.levelIdc()
                            + "/" + baseline.pixelFormat() + "/ref=" + baseline.maxRefFrames()
                            + "/" + baseline.codecString() + ") vs actual ("
                            + current.profile() + "/L" + current.levelIdc()
                            + "/" + current.pixelFormat() + "/ref=" + current.maxRefFrames()
                            + "/" + current.codecString() + ")."
            );
        }
        double maxFpsSkew = Math.max(0.5, baseline.frameRate() * 0.02);
        if (Math.abs(baseline.frameRate() - current.frameRate()) > maxFpsSkew) {
            throw new HlsPackageVerificationException(
                    String.format(
                            Locale.ROOT,
                            "Inconsistent spool window frame rate at %s: %.3f fps vs %.3f fps.",
                            segRel, current.frameRate(), baseline.frameRate()
                    )
            );
        }
    }

    private static VerifiedTierRenditionMetadata buildVerifiedTierMetadata(
            HlsLadderPlanner.VideoTierSpec tier,
            long masterBandwidthBps,
            long peakSegmentBitrateBps,
            long avgSegmentBitrateBps,
            String masterCodecs,
            VerifiedBitstreamEvidence evidence,
            double planEffectiveFps,
            boolean strictOptimizedProfile,
            String initUri
    ) {
        long resolvedBandwidthBps = Math.max(masterBandwidthBps, peakSegmentBitrateBps);
        long resolvedAvgBandwidthBps = (avgSegmentBitrateBps > 0L)
                ? Math.min(resolvedBandwidthBps, avgSegmentBitrateBps)
                : 0L;

        if (strictOptimizedProfile) {
            if (evidence == null
                    || evidence.levelIdc() <= 0
                    || evidence.codecString() == null
                    || evidence.codecString().isBlank()
                    || !Double.isFinite(evidence.frameRate())
                    || evidence.frameRate() <= 0.0) {
                throw new HlsPackageVerificationException(
                        "Refusing to substitute planned metadata for strict optimized tier '"
                                + tier.label() + "': missing actual verified bitstream provenance."
                );
            }
            return new VerifiedTierRenditionMetadata(
                    resolvedBandwidthBps,
                    resolvedAvgBandwidthBps,
                    evidence.codecString(),
                    HlsH264LevelConformance.formatLevelString(evidence.levelIdc()),
                    evidence.frameRate(),
                    initUri
            );
        }

        String resolvedVideoCodec = (evidence != null && evidence.codecString() != null && !evidence.codecString().isBlank())
                ? evidence.codecString()
                : extractPrimaryAvc1Codec(masterCodecs);
        if (resolvedVideoCodec == null) {
            resolvedVideoCodec = tier.expectedCodecString();
        }
        String resolvedLevel = (evidence != null && evidence.levelIdc() > 0)
                ? HlsH264LevelConformance.formatLevelString(evidence.levelIdc())
                : tier.h264Level();
        double resolvedFps = (evidence != null && Double.isFinite(evidence.frameRate()) && evidence.frameRate() > 0.0)
                ? evidence.frameRate()
                : planEffectiveFps;
        return new VerifiedTierRenditionMetadata(
                resolvedBandwidthBps,
                resolvedAvgBandwidthBps,
                resolvedVideoCodec,
                resolvedLevel,
                resolvedFps,
                initUri
        );
    }

    private static String extractPrimaryAvc1Codec(String codecsAttr) {
        if (codecsAttr == null || codecsAttr.isBlank()) {
            return null;
        }
        for (String token : codecsAttr.split(",")) {
            String trimmed = token.trim();
            if (trimmed.startsWith("avc1.")) {
                return trimmed;
            }
        }
        return null;
    }

    private static String buildCompactRenditionsJson(
            HlsLadderPlanner.HlsPackagingPlan plan,
            Map<String, Integer> videoSegCounts,
            Map<String, VerifiedTierRenditionMetadata> verifiedTierMetadata,
            int audioSegmentCount
    ) {
        StringBuilder sb = new StringBuilder("{\"profile\":\"")
                .append(plan.encodingProfile().id())
                .append("\",\"segDur\":")
                .append(plan.segmentDurationSeconds());
        String effectivePreset = plan.effectiveX264Preset() != null
                ? plan.effectiveX264Preset()
                : (plan.encodingProfile() == com.universe.media.domain.HlsEncodingProfile.EFFICIENT_H264_V1
                        ? plan.encodingProfile().resolveX264Preset(null)
                        : null);
        if (effectivePreset != null && !effectivePreset.isBlank()) {
            sb.append(",\"preset\":\"").append(effectivePreset).append("\"");
        }
        sb.append(",\"video\":[");
        List<HlsLadderPlanner.VideoTierSpec> tiers = plan.videoTiers();
        for (int i = 0; i < tiers.size(); i++) {
            HlsLadderPlanner.VideoTierSpec t = tiers.get(i);
            VerifiedTierRenditionMetadata meta = verifiedTierMetadata != null ? verifiedTierMetadata.get(t.label()) : null;
            if (i > 0) {
                sb.append(",");
            }
            sb.append("{\"label\":\"").append(t.label())
                    .append("\",\"w\":").append(t.width())
                    .append(",\"h\":").append(t.height())
                    .append(",\"segs\":").append(videoSegCounts.getOrDefault(t.label(), 0));
            if (meta != null) {
                if (meta.bandwidthBps() > 0L) {
                    sb.append(",\"bandwidth\":").append(meta.bandwidthBps());
                }
                if (meta.avgBandwidthBps() > 0L) {
                    sb.append(",\"avgBandwidth\":").append(meta.avgBandwidthBps());
                }
                if (meta.codecs() != null && !meta.codecs().isBlank()) {
                    sb.append(",\"codecs\":\"").append(meta.codecs()).append("\"");
                }
                if (meta.level() != null && !meta.level().isBlank()) {
                    sb.append(",\"level\":\"").append(meta.level()).append("\"");
                }
                if (Double.isFinite(meta.fps()) && meta.fps() > 0.0) {
                    double roundedFps = Math.round(meta.fps() * 1000.0) / 1000.0;
                    sb.append(",\"fps\":").append(roundedFps);
                }
                if (meta.initUri() != null && !meta.initUri().isBlank()) {
                    sb.append(",\"init\":\"").append(meta.initUri()).append("\"");
                }
            }
            if (!t.relativeDir().startsWith("video/")) {
                sb.append(",\"playlist\":\"").append(t.playlistRelativeUri()).append("\"");
            }
            sb.append("}");
        }
        sb.append("],\"audio\":");
        if (plan.includeAudio()) {
            sb.append("{\"codec\":\"aac-lc\",\"kbps\":").append(plan.audioBitrateKbps())
                    .append(",\"ch\":").append(plan.audioChannels())
                    .append(",\"hz\":").append(plan.audioSampleRateHz())
                    .append(",\"segs\":").append(audioSegmentCount)
                    .append("}");
        } else {
            sb.append("null");
        }
        sb.append("}");
        return sb.toString();
    }
}
