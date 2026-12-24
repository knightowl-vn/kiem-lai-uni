package com.universe.media.infrastructure.hls;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionReusePolicy.MediaTimelineProof;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Grounded ISO-BMFF &amp; HLS media timeline evidence extractor for single-tier fMP4 video
 * renditions (MS08-VIDEO-OPTIMIZATION04B).
 *
 * <p>Extracts actual media timescale ({@code moov/trak/mdia/mdhd}), per-segment base decode
 * timestamps ({@code moof/traf/tfdt}), sample counts/durations and first-sample IDR sync flags
 * ({@code moof/traf/tfhd} + {@code trun}), {@code #EXT-X-INDEPENDENT-SEGMENTS}, and authoritative
 * SHA-256 object inventory directly from verified local rendition files — never inferring
 * compatibility from filenames, resolution, or nominal segment duration alone.
 */
public final class HlsMediaTimelineEvidenceExtractor {

    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final int STREAM_HASH_BUFFER = 8192;
    private static final int SAMPLE_IS_NON_SYNC_MASK = 0x0001_0000;

    public record ExtractedRenditionMetadata(
            String qualityTier,
            String initFileName,
            ContentHash initSegmentSha256,
            String actualCodecString,
            int actualWidth,
            int actualHeight,
            double actualFrameRate,
            String actualH264Profile,
            String actualH264Level,
            Integer verifiedMaxRefFrames,
            HlsBitstreamProvenance bitstreamProvenance,
            String colorMetadataJson,
            int segmentCount,
            double durationSeconds,
            long mediaTimescale,
            List<Double> extinfDurationsSeconds,
            List<Double> bmffSegmentStartTimesSeconds,
            List<Double> bmffSegmentDurationsSeconds,
            ContentHash segmentTimelineDigestSha256,
            boolean mediaTimelineOriginVerified,
            boolean independentKeyframesVerified,
            boolean ptsDtsCompatibilityVerified,
            long peakBitrateBps,
            long averageBitrateBps,
            HlsRenditionObjectInventory objectInventory,
            List<Path> localFilesInInventoryOrder
    ) {
    }

    private record TfhdDefaults(long defaultSampleDuration, int defaultSampleFlags) {
    }

    private record TrunSummary(int sampleCount, long totalDurationTicks, boolean firstSampleIsSync) {
    }

    private HlsMediaTimelineEvidenceExtractor() {
    }

    public static ExtractedRenditionMetadata extractFromVerifiedTierDirectory(
            Path tierDir,
            HlsLadderPlanner.VideoTierSpec tierSpec,
            HlsLadderPlanner.ProbedVideoSource probedSource,
            HlsEncodingProfile encodingProfile,
            FfprobeMediaSourceProbe probe
    ) throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
        Objects.requireNonNull(tierDir, "tierDir cannot be null.");
        Objects.requireNonNull(tierSpec, "tierSpec cannot be null.");
        Objects.requireNonNull(probedSource, "probedSource cannot be null.");
        Objects.requireNonNull(encodingProfile, "encodingProfile cannot be null.");
        Objects.requireNonNull(probe, "probe cannot be null.");

        Path realTierDir = tierDir.toRealPath();
        Path playlistPath = realTierDir.resolve("playlist.m3u8");
        if (!Files.isRegularFile(playlistPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing tier playlist.m3u8 in " + realTierDir);
        }

        List<String> lines = Files.readAllLines(playlistPath, StandardCharsets.UTF_8);
        boolean hasIndependentSegmentsTag = false;
        String initFileName = null;
        List<Double> extinfDurations = new ArrayList<>();
        List<String> segFileNames = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if ("#EXT-X-INDEPENDENT-SEGMENTS".equals(line)) {
                hasIndependentSegmentsTag = true;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Matcher m = URI_ATTR.matcher(line);
                if (m.find()) {
                    initFileName = m.group(1).trim();
                }
            } else if (line.startsWith("#EXTINF:")) {
                String rawDur = line.substring("#EXTINF:".length()).split(",")[0].trim();
                double dur = Double.parseDouble(rawDur);
                String segUri = null;
                for (int j = i + 1; j < lines.size(); j++) {
                    String candidate = lines.get(j).trim();
                    if (!candidate.isEmpty()) {
                        segUri = candidate;
                        break;
                    }
                }
                if (segUri == null || segUri.startsWith("#")) {
                    throw new IllegalStateException("Missing segment URI after #EXTINF in " + playlistPath);
                }
                extinfDurations.add(dur);
                segFileNames.add(segUri);
            }
        }

        if (initFileName == null || !HlsRenditionObjectInventory.isSafeFlatRenditionFilename(initFileName)) {
            throw new IllegalStateException("Invalid or missing init filename in " + playlistPath + ": " + initFileName);
        }
        if (segFileNames.isEmpty()) {
            throw new IllegalStateException("Tier playlist contains 0 segments: " + playlistPath);
        }

        Path initPath = realTierDir.resolve(initFileName).toRealPath();
        if (!initPath.startsWith(realTierDir)) {
            throw new IllegalStateException("Init segment escapes tier directory: " + initFileName);
        }

        long mediaTimescale = readVideoMdhdTimescale(initPath);
        double expectedFps = probedSource.effectiveFps() > 0.0 ? probedSource.effectiveFps() : 25.0;
        double oneFrameSeconds = 1.0 / expectedFps;
        long oneFrameTicks = Math.max(1L, Math.round(mediaTimescale * oneFrameSeconds));

        List<Double> bmffStartTimes = new ArrayList<>(segFileNames.size());
        List<Double> bmffDurations = new ArrayList<>(segFileNames.size());
        List<HlsRenditionObjectInventory.Entry> inventoryEntries = new ArrayList<>(segFileNames.size() + 2);
        java.util.Map<String, Path> fileByRel = new java.util.HashMap<>();

        long playlistSize = Files.size(playlistPath);
        ContentHash playlistSha = sha256File(playlistPath);
        inventoryEntries.add(new HlsRenditionObjectInventory.Entry("playlist.m3u8", playlistSize, playlistSha));
        fileByRel.put("playlist.m3u8", playlistPath);

        long initSize = Files.size(initPath);
        ContentHash initSha = sha256File(initPath);
        inventoryEntries.add(new HlsRenditionObjectInventory.Entry(initFileName, initSize, initSha));
        fileByRel.put(initFileName, initPath);

        boolean originVerified = mediaTimescale > 0L;
        boolean allSyncFirstSamples = hasIndependentSegmentsTag;
        boolean ptsDtsValid = mediaTimescale > 0L;
        Long previousEndTicks = null;
        long peakBitrateBps = 0L;
        long totalSegmentBytes = 0L;
        double totalExtinfSeconds = 0.0;

        for (int i = 0; i < segFileNames.size(); i++) {
            String segName = segFileNames.get(i);
            if (!HlsRenditionObjectInventory.isSafeFlatRenditionFilename(segName)) {
                throw new IllegalStateException("Unsafe segment filename in playlist: " + segName);
            }
            Path segPath = realTierDir.resolve(segName).toRealPath();
            if (!segPath.startsWith(realTierDir)) {
                throw new IllegalStateException("Segment escapes tier directory: " + segName);
            }
            long segSize = Files.size(segPath);
            ContentHash segSha = sha256File(segPath);
            inventoryEntries.add(new HlsRenditionObjectInventory.Entry(segName, segSize, segSha));
            fileByRel.put(segName, segPath);

            double extinfDur = extinfDurations.get(i);
            totalSegmentBytes += segSize;
            totalExtinfSeconds += extinfDur;
            if (extinfDur > 0.0) {
                long segBps = (long) Math.ceil((segSize * 8.0) / extinfDur);
                if (segBps > peakBitrateBps) {
                    peakBitrateBps = segBps;
                }
            }

            Long tfdt = LocalHlsPackageVerifier.verifyMediaSegmentAndReadTfdt(segPath, segName);
            TrunSummary trun = inspectSegmentTrun(segPath);
            if (tfdt == null || trun == null || trun.sampleCount() < 1 || trun.totalDurationTicks() <= 0L) {
                originVerified = false;
                ptsDtsValid = false;
                allSyncFirstSamples = false;
                bmffStartTimes.add(i == 0 ? 0.0 : bmffStartTimes.get(i - 1) + extinfDurations.get(i - 1));
                bmffDurations.add(extinfDur);
                continue;
            }

            if (i == 0) {
                if (tfdt < 0L || tfdt > oneFrameTicks * 2L) {
                    originVerified = false;
                }
            } else if (previousEndTicks != null) {
                if (tfdt < previousEndTicks - oneFrameTicks || tfdt > previousEndTicks + oneFrameTicks * 2L) {
                    ptsDtsValid = false;
                }
            }
            previousEndTicks = tfdt + trun.totalDurationTicks();

            if (!trun.firstSampleIsSync()) {
                allSyncFirstSamples = false;
            }

            double startSec = mediaTimescale > 0L ? (tfdt / (double) mediaTimescale) : 0.0;
            double bmffDurSec = mediaTimescale > 0L ? (trun.totalDurationTicks() / (double) mediaTimescale) : extinfDur;
            if (Math.abs(bmffDurSec - extinfDur) > Math.max(0.15, oneFrameSeconds * 3.0)) {
                ptsDtsValid = false;
            }
            bmffStartTimes.add(startSec);
            bmffDurations.add(bmffDurSec);
        }

        long avgBitrateBps = totalExtinfSeconds > 0.0
                ? Math.max(1L, (long) Math.ceil((totalSegmentBytes * 8.0) / totalExtinfSeconds))
                : Math.max(1L, peakBitrateBps);
        peakBitrateBps = Math.max(peakBitrateBps, avgBitrateBps);

        FfprobeMediaSourceProbe.HlsPlaylistProbe probed = probe.probeHlsMediaPlaylist(playlistPath);
        HlsH264LevelConformance.AvcSpsInfo spsInfo =
                HlsH264LevelConformance.inspectInitSegmentAvcSps(initPath).orElse(null);

        HlsBitstreamProvenance provenance;
        String actualCodec;
        String actualProfile;
        String actualLevel;
        Integer verifiedRefs;
        double actualFps = (Double.isFinite(probed.frameRate()) && probed.frameRate() > 0.0)
                ? probed.frameRate()
                : expectedFps;

        if (spsInfo != null) {
            provenance = HlsBitstreamProvenance.SPS_AVCC_VERIFIED;
            actualCodec = spsInfo.avc1CodecString();
            actualProfile = spsInfo.profileIdc() == 100 ? "High" : (probed.profile() != null ? probed.profile() : "High");
            actualLevel = HlsH264LevelConformance.formatLevelString(spsInfo.levelIdc());
            verifiedRefs = spsInfo.maxNumRefFrames();
        } else if (!encodingProfile.requiresStrictBitstreamMetadata()) {
            provenance = HlsBitstreamProvenance.FFPROBE_VERIFIED;
            actualProfile = probed.profile() != null && !probed.profile().isBlank() ? probed.profile() : "High";
            int lvl = probed.level() > 0 ? probed.level() : HlsH264LevelConformance.parseLevelIdc(
                    tierSpec.h264Level() != null ? tierSpec.h264Level() : "4.0"
            );
            actualLevel = HlsH264LevelConformance.formatLevelString(lvl);
            actualCodec = HlsH264LevelConformance.formatAvc1CodecString(actualProfile, lvl);
            verifiedRefs = probed.refs() > 0 ? probed.refs() : null;
        } else {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Strict profile '" + encodingProfile.id() + "' requires valid init avcC SPS provenance for tier "
                            + tierSpec.label()
            );
        }

        HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.of(inventoryEntries);
        List<Path> orderedFiles = new ArrayList<>(inventory.objectCount());
        for (HlsRenditionObjectInventory.Entry entry : inventory.entries()) {
            orderedFiles.add(fileByRel.get(entry.relativePath()));
        }

        ContentHash timelineDigest = HlsRenditionReusePolicy.computeSegmentTimelineDigest(extinfDurations);
        String colorJson = buildCanonicalColorMetadataJson(probedSource);
        double durationSeconds = totalExtinfSeconds > 0.0 ? totalExtinfSeconds : probed.durationSeconds();

        return new ExtractedRenditionMetadata(
                tierSpec.label(),
                initFileName,
                initSha,
                actualCodec,
                probed.width(),
                probed.height(),
                actualFps,
                actualProfile,
                actualLevel,
                verifiedRefs,
                provenance,
                colorJson,
                segFileNames.size(),
                durationSeconds,
                mediaTimescale,
                List.copyOf(extinfDurations),
                List.copyOf(bmffStartTimes),
                List.copyOf(bmffDurations),
                timelineDigest,
                originVerified,
                allSyncFirstSamples,
                ptsDtsValid,
                peakBitrateBps,
                avgBitrateBps,
                inventory,
                List.copyOf(orderedFiles)
        );
    }

    /**
     * Builds a grounded {@link MediaTimelineProof} from real extracted media evidence.
     * Uses exact frame-derived boundary tolerance ({@code 1.0 / fps}, capped conservatively
     * by one frame period) rather than an arbitrary universal magic tolerance.
     */
    public static MediaTimelineProof buildGroundedTimelineProof(
            ExtractedRenditionMetadata newlyEncodedMetadata,
            ContentHash existingCandidateTimelineDigest,
            List<Double> existingCandidateStartTimesOrNull,
            boolean audioTimelineAlignmentVerified
    ) {
        Objects.requireNonNull(newlyEncodedMetadata, "newlyEncodedMetadata cannot be null.");
        double fps = newlyEncodedMetadata.actualFrameRate() > 0.0 ? newlyEncodedMetadata.actualFrameRate() : 25.0;
        double frameDerivedMaxSkew = 1.0 / fps;
        Double observedSkew = null;
        if (existingCandidateStartTimesOrNull != null
                && existingCandidateStartTimesOrNull.size() == newlyEncodedMetadata.bmffSegmentStartTimesSeconds().size()) {
            double maxDiff = 0.0;
            for (int i = 0; i < existingCandidateStartTimesOrNull.size(); i++) {
                double diff = Math.abs(
                        existingCandidateStartTimesOrNull.get(i)
                                - newlyEncodedMetadata.bmffSegmentStartTimesSeconds().get(i)
                );
                if (diff > maxDiff) {
                    maxDiff = diff;
                }
            }
            observedSkew = maxDiff;
        } else if (existingCandidateTimelineDigest != null
                && existingCandidateTimelineDigest.equals(newlyEncodedMetadata.segmentTimelineDigestSha256())) {
            observedSkew = 0.0;
        }
        return new MediaTimelineProof(
                newlyEncodedMetadata.mediaTimelineOriginVerified(),
                newlyEncodedMetadata.independentKeyframesVerified(),
                newlyEncodedMetadata.ptsDtsCompatibilityVerified(),
                audioTimelineAlignmentVerified,
                newlyEncodedMetadata.segmentTimelineDigestSha256(),
                observedSkew,
                frameDerivedMaxSkew
        );
    }

    public static String buildCanonicalColorMetadataJson(HlsLadderPlanner.ProbedVideoSource source) {
        String space = normalizeColorField(source.colorSpace());
        String transfer = normalizeColorField(source.colorTransfer());
        String primaries = normalizeColorField(source.colorPrimaries());
        return "{\"space\":\"" + space + "\",\"transfer\":\"" + transfer + "\",\"primaries\":\"" + primaries + "\"}";
    }

    private static String normalizeColorField(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        return raw.trim().toLowerCase(Locale.ROOT).replace("\"", "");
    }

    static long readVideoMdhdTimescale(Path initPath) throws IOException {
        try (SeekableByteChannel ch = Files.newByteChannel(initPath)) {
            long size = ch.size();
            return findMdhdTimescaleInContainer(ch, 0L, size);
        }
    }

    private static long findMdhdTimescaleInContainer(SeekableByteChannel ch, long start, long end) throws IOException {
        long pos = start;
        ByteBuffer header = ByteBuffer.allocate(8);
        while (pos + 8 <= end) {
            header.clear();
            ch.position(pos);
            if (ch.read(header) < 8) {
                return -1L;
            }
            header.flip();
            long boxSize = Integer.toUnsignedLong(header.getInt());
            byte[] typeBytes = new byte[4];
            header.get(typeBytes);
            String type = new String(typeBytes, StandardCharsets.US_ASCII);
            if (boxSize < 8 || pos + boxSize > end) {
                return -1L;
            }
            if ("moov".equals(type) || "trak".equals(type) || "mdia".equals(type)) {
                long nested = findMdhdTimescaleInContainer(ch, pos + 8, pos + boxSize);
                if (nested > 0L) {
                    return nested;
                }
            } else if ("mdhd".equals(type)) {
                long payloadSize = boxSize - 8;
                if (payloadSize < 20) {
                    return -1L;
                }
                ByteBuffer buf = ByteBuffer.allocate((int) Math.min(32, payloadSize));
                ch.position(pos + 8);
                ch.read(buf);
                buf.flip();
                int version = (buf.getInt() >>> 24) & 0xFF;
                if (version == 0) {
                    buf.getInt(); // creation_time
                    buf.getInt(); // modification_time
                    return Integer.toUnsignedLong(buf.getInt());
                } else if (version == 1 && payloadSize >= 28) {
                    buf.getLong(); // creation_time
                    buf.getLong(); // modification_time
                    return Integer.toUnsignedLong(buf.getInt());
                }
                return -1L;
            }
            pos += boxSize;
        }
        return -1L;
    }

    static TrunSummary inspectSegmentTrun(Path segPath) throws IOException {
        try (SeekableByteChannel ch = Files.newByteChannel(segPath)) {
            long size = ch.size();
            long pos = 0L;
            ByteBuffer header = ByteBuffer.allocate(8);
            while (pos + 8 <= size) {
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
                if (boxSize < 8 || pos + boxSize > size) {
                    return null;
                }
                if ("moof".equals(type)) {
                    return inspectTrafForTrun(ch, pos + 8, pos + boxSize);
                }
                pos += boxSize;
            }
        }
        return null;
    }

    private static TrunSummary inspectTrafForTrun(SeekableByteChannel ch, long start, long end) throws IOException {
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
                return null;
            }
            if ("traf".equals(type)) {
                return parseTrafChildren(ch, pos + 8, pos + boxSize);
            }
            pos += boxSize;
        }
        return null;
    }

    private static TrunSummary parseTrafChildren(SeekableByteChannel ch, long start, long end) throws IOException {
        TfhdDefaults tfhd = new TfhdDefaults(0L, 0);
        TrunSummary trun = null;
        long pos = start;
        ByteBuffer header = ByteBuffer.allocate(8);
        while (pos + 8 <= end) {
            header.clear();
            ch.position(pos);
            if (ch.read(header) < 8) {
                break;
            }
            header.flip();
            long boxSize = Integer.toUnsignedLong(header.getInt());
            byte[] typeBytes = new byte[4];
            header.get(typeBytes);
            String type = new String(typeBytes, StandardCharsets.US_ASCII);
            if (boxSize < 8 || pos + boxSize > end) {
                break;
            }
            if ("tfhd".equals(type)) {
                tfhd = parseTfhd(ch, pos + 8, pos + boxSize);
            } else if ("trun".equals(type)) {
                trun = parseTrun(ch, pos + 8, pos + boxSize, tfhd);
            }
            pos += boxSize;
        }
        return trun;
    }

    private static TfhdDefaults parseTfhd(SeekableByteChannel ch, long start, long end) throws IOException {
        long payloadSize = end - start;
        if (payloadSize < 8) {
            return new TfhdDefaults(0L, 0);
        }
        ByteBuffer buf = ByteBuffer.allocate((int) Math.min(64, payloadSize));
        ch.position(start);
        ch.read(buf);
        buf.flip();
        int flags = buf.getInt() & 0x00FF_FFFF;
        buf.getInt(); // track_ID
        if ((flags & 0x000001) != 0 && buf.remaining() >= 8) {
            buf.getLong(); // base_data_offset
        }
        if ((flags & 0x000002) != 0 && buf.remaining() >= 4) {
            buf.getInt(); // sample_description_index
        }
        long defaultDur = 0L;
        if ((flags & 0x000008) != 0 && buf.remaining() >= 4) {
            defaultDur = Integer.toUnsignedLong(buf.getInt());
        }
        if ((flags & 0x000010) != 0 && buf.remaining() >= 4) {
            buf.getInt(); // default_sample_size
        }
        int defaultFlags = 0;
        if ((flags & 0x000020) != 0 && buf.remaining() >= 4) {
            defaultFlags = buf.getInt();
        }
        return new TfhdDefaults(defaultDur, defaultFlags);
    }

    private static TrunSummary parseTrun(SeekableByteChannel ch, long start, long end, TfhdDefaults tfhd) throws IOException {
        long payloadSize = end - start;
        if (payloadSize < 8 || payloadSize > 4L * 1024L * 1024L) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.allocate((int) payloadSize);
        ch.position(start);
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) {
                break;
            }
        }
        buf.flip();
        if (buf.remaining() < 8) {
            return null;
        }
        int flags = buf.getInt() & 0x00FF_FFFF;
        int sampleCount = buf.getInt();
        if (sampleCount <= 0 || sampleCount > 200_000) {
            return null;
        }
        if ((flags & 0x000001) != 0 && buf.remaining() >= 4) {
            buf.getInt(); // data_offset
        }
        boolean hasFirstSampleFlags = (flags & 0x000004) != 0;
        Integer firstSampleFlags = null;
        if (hasFirstSampleFlags && buf.remaining() >= 4) {
            firstSampleFlags = buf.getInt();
        }
        boolean hasDur = (flags & 0x000100) != 0;
        boolean hasSize = (flags & 0x000200) != 0;
        boolean hasFlags = (flags & 0x000400) != 0;
        boolean hasCts = (flags & 0x000800) != 0;

        long totalTicks = 0L;
        Integer observedFirstFlags = firstSampleFlags;
        for (int i = 0; i < sampleCount; i++) {
            long dur = tfhd.defaultSampleDuration();
            if (hasDur) {
                if (buf.remaining() < 4) return null;
                dur = Integer.toUnsignedLong(buf.getInt());
            }
            if (hasSize) {
                if (buf.remaining() < 4) return null;
                buf.getInt();
            }
            if (hasFlags) {
                if (buf.remaining() < 4) return null;
                int sf = buf.getInt();
                if (i == 0 && observedFirstFlags == null) {
                    observedFirstFlags = sf;
                }
            }
            if (hasCts) {
                if (buf.remaining() < 4) return null;
                buf.getInt();
            }
            totalTicks += dur;
        }
        int effectiveFirstFlags = observedFirstFlags != null ? observedFirstFlags : tfhd.defaultSampleFlags();
        boolean firstIsSync = (effectiveFirstFlags & SAMPLE_IS_NON_SYNC_MASK) == 0;
        return new TrunSummary(sampleCount, totalTicks, firstIsSync);
    }

    private static ContentHash sha256File(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[STREAM_HASH_BUFFER];
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                int read;
                while ((read = in.read(buf)) >= 0) {
                    if (read > 0) {
                        md.update(buf, 0, read);
                    }
                }
            }
            return ContentHash.of(HexFormat.of().formatHex(md.digest()).toLowerCase(Locale.ROOT));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
    }
}
