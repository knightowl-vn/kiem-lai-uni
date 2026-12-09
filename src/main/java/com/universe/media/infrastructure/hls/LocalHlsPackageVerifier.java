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

    private record VerifiedMediaPlaylistSummary(
            String playlistUri,
            int segmentCount,
            List<Double> extinfDurations,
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
        Set<Path> seenInitFiles = new HashSet<>();
        Set<Path> seenMediaPlaylists = new HashSet<>();

        int expectedSegmentCount = -1;
        List<Double> referenceDurations = null;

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
            if (!bwMatcher.find() || Long.parseLong(bwMatcher.group(1)) <= 0L) {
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
                    tier.width(),
                    tier.height(),
                    0,
                    0,
                    verifiedObjects,
                    seenInitFiles
            );

            videoSegCounts.put(tier.label(), summary.segmentCount());
            videoExtinfByTier.put(tier.label(), summary.extinfDurations());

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
                    0,
                    0,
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

        String renditionsJson = buildCompactRenditionsJson(plan, videoSegCounts, audioSegmentCount);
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

        String summaryJson = "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":"
                + plan.bitrateKbps()
                + ",\"ch\":" + plan.targetChannels()
                + ",\"hz\":" + plan.targetSampleRateHz()
                + ",\"segs\":" + segmentPaths.size()
                + "}}";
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
            int expectedWidth,
            int expectedHeight,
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
                Path initPath = safeResolveWithinRoot(realRoot, playlistDir, initUri);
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
        if (initUri == null) {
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
        if (isVideo) {
            if (!"video".equals(probed.codecType()) || !"h264".equals(probed.codecName())) {
                throw new HlsPackageVerificationException(
                        "Video playlist " + playlistUri + " probed unexpected stream: "
                                + probed.codecType() + "/" + probed.codecName()
                );
            }
            if (probed.width() != expectedWidth || probed.height() != expectedHeight) {
                throw new HlsPackageVerificationException(
                        "Video playlist " + playlistUri + " dimension mismatch: expected "
                                + expectedWidth + "x" + expectedHeight + ", got " + probed.width() + "x" + probed.height()
                );
            }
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

        return new VerifiedMediaPlaylistSummary(
                playlistUri,
                segmentPaths.size(),
                List.copyOf(extinfDurations),
                initUri
        );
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
            double windowDurationSeconds
    ) {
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
            long elapsedMillis
    ) {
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
        Objects.requireNonNull(tierDir, "tierDir cannot be null.");
        Objects.requireNonNull(expectedTier, "expectedTier cannot be null.");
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
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new SpoolWindowProbeEvidence(
                    windowIndex,
                    segmentFileNamesInOrder.size(),
                    probed.packetCount(),
                    probed.durationSeconds(),
                    elapsedMs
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
            if (!bwMatcher.find() || Long.parseLong(bwMatcher.group(1)) <= 0L) {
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
                    extinfDurations.add(dur);
                }
            }
            if (!seenEndlist || initUri == null || extinfDurations.isEmpty()) {
                throw new HlsPackageVerificationException("Incomplete spool media playlist: " + uri);
            }

            videoSegCounts.put(tier.label(), extinfDurations.size());
            videoExtinfByTier.put(tier.label(), List.copyOf(extinfDurations));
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

        String renditionsJson = buildCompactRenditionsJson(plan, videoSegCounts, 0);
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

    private static String buildCompactRenditionsJson(
            HlsLadderPlanner.HlsPackagingPlan plan,
            Map<String, Integer> videoSegCounts,
            int audioSegmentCount
    ) {
        StringBuilder sb = new StringBuilder("{\"video\":[");
        List<HlsLadderPlanner.VideoTierSpec> tiers = plan.videoTiers();
        for (int i = 0; i < tiers.size(); i++) {
            HlsLadderPlanner.VideoTierSpec t = tiers.get(i);
            if (i > 0) {
                sb.append(",");
            }
            sb.append("{\"label\":\"").append(t.label())
                    .append("\",\"w\":").append(t.width())
                    .append(",\"h\":").append(t.height())
                    .append(",\"segs\":").append(videoSegCounts.getOrDefault(t.label(), 0));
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
