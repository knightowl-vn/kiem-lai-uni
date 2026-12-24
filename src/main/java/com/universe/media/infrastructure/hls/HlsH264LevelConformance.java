package com.universe.media.infrastructure.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Standards-based ITU-T H.264 (Rec. H.264 / ISO/IEC 14496-10) Annex A Level &amp; DPB conformance
 * validator for H.264 High Profile HLS encoding.
 *
 * <p>Authoritative reference: ITU-T Rec. H.264 (08/2021), Annex A Table A-1 (Level limits) and
 * Table A-2 / Section A.3.2 (High profile {@code cpbBrVclFactor = 1250}, i.e. 1.25x Main profile
 * MaxBR and MaxCPB). Enforces:
 * <ul>
 *   <li>Coded macroblocks per frame ({@code ceil(w/16) * ceil(h/16) <= MaxFS}).</li>
 *   <li>Per-axis frame dimension limit ({@code mbW <= sqrt(MaxFS * 8)} and {@code mbH <= sqrt(MaxFS * 8)}).</li>
 *   <li>Macroblocks per second using exact rational frame rate when available ({@code frameMbs * fps <= MaxMBPS}).</li>
 *   <li>Decoded Picture Buffer (DPB) reference frame ceiling ({@code ref <= min(requestedMaxRef, floor(MaxDpbMbs / frameMbs))}).</li>
 *   <li>High-profile bitrate ({@code maxrateKbps <= HighMaxBR}) and VBV/CPB ({@code bufsizeKbps <= HighMaxCPB}) bounds.</li>
 * </ul>
 *
 * <p><strong>Scope Notice:</strong> These planning and initialization-segment {@code avcC} SPS
 * header checks enforce practical Annex A parameter bounds (dimensions, MB/s, DPB reference cap,
 * bitrate/CPB, 8-bit 4:2:0 High profile) before and after encoding, and do not constitute a
 * comprehensive formal ITU-T bitstream conformance certification of every slice/macroblock.
 *
 * <p>Fails closed before expensive encoding whenever a source exceeds the maximum supported
 * practical playback policy ceiling (Level 5.2) or supplies invalid dimensions/frame timing.
 */
public final class HlsH264LevelConformance {

    public static final int MAX_SUPPORTED_REF_FRAMES = 4;
    public static final double MAX_SUPPORTED_FPS = 240.0;
    private static final long MAX_INIT_SEGMENT_INSPECT_BYTES = 1_048_576L;

    /**
     * Actual H.264 Sequence Parameter Set (SPS) metadata extracted from an fMP4 {@code init*.mp4}
     * {@code moov/trak/mdia/minf/stbl/stsd/avc1/avcC} box (ISO/IEC 14496-15 &amp; ITU-T H.264 §7.3.2.1.1).
     */
    public record AvcSpsInfo(
            int profileIdc,
            int constraintSetFlags,
            int levelIdc,
            int chromaFormatIdc,
            int bitDepthLuma,
            int bitDepthChroma,
            int maxNumRefFrames
    ) {
        public String avc1CodecString() {
            return String.format(Locale.ROOT, "avc1.%02x%02x%02x", profileIdc, constraintSetFlags, levelIdc);
        }

        public boolean isHighProfile8Bit420() {
            return profileIdc == 100
                    && chromaFormatIdc == 1
                    && bitDepthLuma == 8
                    && bitDepthChroma == 8;
        }
    }

    public record H264LevelSpec(
            String levelString,
            int levelIdc,
            long maxMbps,
            long maxFs,
            long maxDpbMbs,
            int highMaxBrKbps,
            int highMaxCpbKbit
    ) {
        public int maxAxisMacroblocks() {
            return (int) Math.floor(Math.sqrt(maxFs * 8.0));
        }

        public String highProfileCodecString() {
            return String.format(Locale.ROOT, "avc1.6400%02x", levelIdc);
        }
    }

    public record ConformanceResult(
            String levelString,
            int levelIdc,
            int effectiveRefFrames,
            int maxDpbFramesAtLevel,
            long codedMacroblocksPerFrame,
            double macroblocksPerSecond,
            String codecString
    ) {
    }

    /**
     * Approved practical H.264 High Profile playback levels ordered ascending (ITU-T H.264 Table A-1/A-2).
     * High profile applies 1.25x cpbBrVclFactor to Main profile MaxBR and MaxCPB.
     */
    private static final List<H264LevelSpec> APPROVED_LEVELS = List.of(
            new H264LevelSpec("3.0", 30, 40_500L, 1_620L, 8_100L, 12_500, 12_500),
            new H264LevelSpec("3.1", 31, 108_000L, 3_600L, 18_000L, 17_500, 17_500),
            new H264LevelSpec("3.2", 32, 216_000L, 5_120L, 20_480L, 25_000, 25_000),
            new H264LevelSpec("4.0", 40, 245_760L, 8_192L, 32_768L, 25_000, 31_250),
            new H264LevelSpec("4.1", 41, 245_760L, 8_192L, 32_768L, 62_500, 78_125),
            new H264LevelSpec("4.2", 42, 522_240L, 8_704L, 34_816L, 62_500, 78_125),
            new H264LevelSpec("5.0", 50, 589_824L, 22_080L, 110_400L, 168_750, 168_750),
            new H264LevelSpec("5.1", 51, 983_040L, 36_864L, 184_320L, 300_000, 300_000),
            new H264LevelSpec("5.2", 52, 2_073_600L, 36_864L, 184_320L, 300_000, 300_000)
    );

    private HlsH264LevelConformance() {
    }

    /**
     * Validates coded dimensions, exact rational/effective FPS, bitrate/CPB constraints, and DPB
     * reference-frame limits against ITU-T H.264 Annex A, selecting the lowest compliant approved
     * level at or above {@code preferredLevelString} (up to Level 5.2). Fails closed on any
     * nonconforming or invalid source/profile combination.
     */
    public static ConformanceResult validateAndResolve(
            int codedWidth,
            int codedHeight,
            String rationalFpsRaw,
            double effectiveFps,
            int maxrateKbps,
            int bufsizeKbps,
            String preferredLevelString,
            int requestedMaxRefFrames
    ) {
        if (codedWidth < 2 || codedHeight < 2 || (codedWidth % 2) != 0 || (codedHeight % 2) != 0) {
            throw new HlsLadderPlanner.UnsupportedHlsSourceException(
                    "Invalid H.264 coded dimensions (must be even and >= 2): " + codedWidth + "x" + codedHeight
            );
        }
        if (maxrateKbps <= 0 || bufsizeKbps <= 0) {
            throw new HlsLadderPlanner.UnsupportedHlsSourceException(
                    "Invalid H.264 rate-control constraints: maxrate=" + maxrateKbps + "k, bufsize=" + bufsizeKbps + "k."
            );
        }
        if (requestedMaxRefFrames < 1 || requestedMaxRefFrames > MAX_SUPPORTED_REF_FRAMES) {
            throw new IllegalArgumentException(
                    "requestedMaxRefFrames must be in 1.." + MAX_SUPPORTED_REF_FRAMES + ", got: " + requestedMaxRefFrames
            );
        }

        RationalFps fps = resolveRationalFps(rationalFpsRaw, effectiveFps);
        long mbW = (codedWidth + 15L) / 16L;
        long mbH = (codedHeight + 15L) / 16L;
        long frameMbs = mbW * mbH;
        double mbpsDouble = frameMbs * fps.asDouble();

        int minLevelIdc = parseLevelIdcOrDefault(preferredLevelString, 30);

        for (H264LevelSpec candidate : APPROVED_LEVELS) {
            if (candidate.levelIdc() < minLevelIdc) {
                continue;
            }
            if (!satisfiesLevel(candidate, mbW, mbH, frameMbs, fps, maxrateKbps, bufsizeKbps)) {
                continue;
            }
            int maxDpbFrames = (int) Math.min(16L, candidate.maxDpbMbs() / frameMbs);
            if (maxDpbFrames < 1) {
                continue;
            }
            int effectiveRef = Math.min(requestedMaxRefFrames, maxDpbFrames);
            return new ConformanceResult(
                    candidate.levelString(),
                    candidate.levelIdc(),
                    effectiveRef,
                    maxDpbFrames,
                    frameMbs,
                    mbpsDouble,
                    candidate.highProfileCodecString()
            );
        }

        throw new HlsLadderPlanner.UnsupportedHlsSourceException(
                String.format(
                        Locale.ROOT,
                        "Source/profile combination exceeds approved H.264 High Profile Annex A ceiling (Level 5.2): "
                                + "%dx%d (%d MBs/frame) @ %.3f fps (%.0f MBs/s), maxrate=%dk, bufsize=%dk.",
                        codedWidth, codedHeight, frameMbs, fps.asDouble(), mbpsDouble, maxrateKbps, bufsizeKbps
                )
        );
    }

    /**
     * Parses a level string such as {@code "5.1"} into its ITU-T H.264 {@code level_idc} integer ({@code 51}).
     */
    public static int parseLevelIdc(String levelString) {
        if (levelString == null || levelString.isBlank()) {
            throw new IllegalArgumentException("H.264 level string cannot be blank.");
        }
        String trimmed = levelString.trim();
        for (H264LevelSpec spec : APPROVED_LEVELS) {
            if (spec.levelString().equals(trimmed)) {
                return spec.levelIdc();
            }
        }
        throw new IllegalArgumentException("Unsupported H.264 level string: " + levelString);
    }

    /**
     * Formats an RFC 6381 {@code avc1.PPCCLL} codec string from probed H.264 profile and {@code level_idc}.
     * Returns {@code null} if {@code probedLevelIdc} is not positive.
     */
    public static String formatAvc1CodecString(String probedProfile, int probedLevelIdc) {
        if (probedLevelIdc <= 0 || probedLevelIdc > 0xFF) {
            return null;
        }
        String p = probedProfile == null ? "" : probedProfile.trim().toLowerCase(Locale.ROOT);
        int profileIdc;
        int constraintFlags;
        if (p.contains("constrained baseline")) {
            profileIdc = 0x42;
            constraintFlags = 0xE0;
        } else if (p.contains("baseline")) {
            profileIdc = 0x42;
            constraintFlags = 0x00;
        } else if (p.contains("main")) {
            profileIdc = 0x4D;
            constraintFlags = 0x40;
        } else {
            // High profile (default for MS08 libx264 -profile:v high)
            profileIdc = 0x64;
            constraintFlags = 0x00;
        }
        return String.format(Locale.ROOT, "avc1.%02x%02x%02x", profileIdc, constraintFlags, probedLevelIdc);
    }

    /**
     * Formats an ITU-T H.264 {@code level_idc} integer (e.g. {@code 51}) into dotted level notation ({@code "5.1"}).
     */
    public static String formatLevelString(int levelIdc) {
        if (levelIdc <= 0) {
            return null;
        }
        return (levelIdc / 10) + "." + (levelIdc % 10);
    }

    /**
     * Validates an observed H.264 High Profile bitstream against ITU-T H.264 Annex A for its actual
     * observed {@code level_idc}, dimensions, frame rate, reference-frame count (DPB), and tier rate limits.
     * Fails closed with {@link LocalHlsPackageVerifier.HlsPackageVerificationException} on any violation.
     */
    public static void verifyObservedHighProfileAnnexA(
            String contextLabel,
            int codedWidth,
            int codedHeight,
            double observedFps,
            int observedLevelIdc,
            int observedMaxRefFrames,
            int maxAllowedLevelIdc,
            int maxAllowedRefFrames,
            int maxrateKbps,
            int bufsizeKbps
    ) {
        if (codedWidth < 2 || codedHeight < 2 || (codedWidth % 2) != 0 || (codedHeight % 2) != 0) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Video stream " + contextLabel + " has invalid coded dimensions: " + codedWidth + "x" + codedHeight
            );
        }
        if (!Double.isFinite(observedFps) || observedFps <= 0.0 || observedFps > MAX_SUPPORTED_FPS) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Video stream " + contextLabel + " has invalid observed frame rate: " + observedFps
            );
        }
        if (observedLevelIdc <= 0 || observedLevelIdc > maxAllowedLevelIdc) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Video stream " + contextLabel + " observed H.264 level_idc (" + observedLevelIdc
                            + ") is missing or exceeds planned compliant ceiling (level_idc=" + maxAllowedLevelIdc + ")."
            );
        }
        H264LevelSpec spec = findApprovedLevelByIdc(observedLevelIdc);
        if (spec == null) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Video stream " + contextLabel + " observed H.264 level_idc (" + observedLevelIdc
                            + ") is outside the approved High Profile Annex A policy."
            );
        }
        long mbW = (codedWidth + 15L) / 16L;
        long mbH = (codedHeight + 15L) / 16L;
        long frameMbs = mbW * mbH;
        RationalFps fps = new RationalFps(0L, 1L, observedFps, false);
        if (!satisfiesLevel(spec, mbW, mbH, frameMbs, fps, maxrateKbps, bufsizeKbps)) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    String.format(
                            Locale.ROOT,
                            "Video stream %s violates ITU-T H.264 Annex A limits for observed Level %s: "
                                    + "%dx%d (%d MBs/frame) @ %.3f fps, maxrate=%dk, bufsize=%dk.",
                            contextLabel, spec.levelString(), codedWidth, codedHeight, frameMbs,
                            observedFps, maxrateKbps, bufsizeKbps
                    )
            );
        }
        int maxDpbFrames = (int) Math.min(16L, spec.maxDpbMbs() / frameMbs);
        if (observedMaxRefFrames < 1 || observedMaxRefFrames > maxAllowedRefFrames || observedMaxRefFrames > maxDpbFrames) {
            throw new LocalHlsPackageVerifier.HlsPackageVerificationException(
                    "Video stream " + contextLabel + " observed H.264 max_num_ref_frames (" + observedMaxRefFrames
                            + ") violates profile/DPB constraint (1.." + Math.min(maxAllowedRefFrames, maxDpbFrames)
                            + " for Level " + spec.levelString() + ")."
            );
        }
    }

    /**
     * Bounded, zero-subprocess inspection of an fMP4 {@code init*.mp4} segment's {@code avcC} box
     * and embedded H.264 SPS NAL unit (ISO/IEC 14496-15 &amp; ITU-T H.264 §7.3.2.1.1).
     * Returns {@link Optional#empty()} when the init file does not contain an {@code avcC} box
     * (e.g., audio init segments or minimal synthetic stubs).
     */
    public static Optional<AvcSpsInfo> inspectInitSegmentAvcSps(Path initPath) throws IOException {
        if (initPath == null || !Files.isRegularFile(initPath)) {
            return Optional.empty();
        }
        long size = Files.size(initPath);
        if (size < 16L || size > MAX_INIT_SEGMENT_INSPECT_BYTES) {
            return Optional.empty();
        }
        byte[] bytes = Files.readAllBytes(initPath);
        byte[] avcCPayload = findAvcCPayload(bytes, 0, bytes.length);
        if (avcCPayload == null) {
            return Optional.empty();
        }
        return parseAvcCSps(avcCPayload);
    }

    static Optional<AvcSpsInfo> parseAvcCSps(byte[] avcC) {
        if (avcC == null || avcC.length < 8) {
            return Optional.empty();
        }
        int configVersion = avcC[0] & 0xFF;
        if (configVersion != 1) {
            return Optional.empty();
        }
        int avcCProfileIdc = avcC[1] & 0xFF;
        int avcCLevelIdc = avcC[3] & 0xFF;
        int numSps = avcC[5] & 0x1F;
        if (numSps < 1) {
            return Optional.empty();
        }
        int spsLen = ((avcC[6] & 0xFF) << 8) | (avcC[7] & 0xFF);
        if (spsLen < 4 || 8 + spsLen > avcC.length) {
            return Optional.empty();
        }
        int nalType = avcC[8] & 0x1F;
        if (nalType != 7) {
            return Optional.empty();
        }
        byte[] rbsp = stripEmulationPreventionBytes(avcC, 9, 8 + spsLen);
        try {
            SpsBitReader br = new SpsBitReader(rbsp);
            int profileIdc = br.readBits(8);
            int constraintSetFlags = br.readBits(8);
            int levelIdc = br.readBits(8);
            if (profileIdc != avcCProfileIdc || levelIdc != avcCLevelIdc) {
                return Optional.empty();
            }
            br.readUe(); // seq_parameter_set_id

            int chromaFormatIdc = 1;
            int bitDepthLuma = 8;
            int bitDepthChroma = 8;
            if (isHighRangeProfile(profileIdc)) {
                chromaFormatIdc = br.readUe();
                if (chromaFormatIdc == 3) {
                    br.readBits(1); // separate_colour_plane_flag
                }
                bitDepthLuma = 8 + br.readUe();
                bitDepthChroma = 8 + br.readUe();
                br.readBits(1); // qpprime_y_zero_transform_bypass_flag
                int seqScalingMatrixPresent = br.readBits(1);
                if (seqScalingMatrixPresent == 1) {
                    int scalingListCount = (chromaFormatIdc != 3) ? 8 : 12;
                    for (int i = 0; i < scalingListCount; i++) {
                        if (br.readBits(1) == 1) {
                            skipScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
            }
            br.readUe(); // log2_max_frame_num_minus4
            int picOrderCntType = br.readUe();
            if (picOrderCntType == 0) {
                br.readUe(); // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                br.readBits(1); // delta_pic_order_always_zero_flag
                br.readSe(); // offset_for_non_ref_pic
                br.readSe(); // offset_for_top_to_bottom_field
                int cycleLen = br.readUe();
                if (cycleLen < 0 || cycleLen > 256) {
                    return Optional.empty();
                }
                for (int i = 0; i < cycleLen; i++) {
                    br.readSe();
                }
            }
            int maxNumRefFrames = br.readUe();
            return Optional.of(new AvcSpsInfo(
                    profileIdc,
                    constraintSetFlags,
                    levelIdc,
                    chromaFormatIdc,
                    bitDepthLuma,
                    bitDepthChroma,
                    maxNumRefFrames
            ));
        } catch (IllegalStateException malformedSps) {
            return Optional.empty();
        }
    }

    private static H264LevelSpec findApprovedLevelByIdc(int levelIdc) {
        for (H264LevelSpec spec : APPROVED_LEVELS) {
            if (spec.levelIdc() == levelIdc) {
                return spec;
            }
        }
        return null;
    }

    private static byte[] findAvcCPayload(byte[] data, int start, int end) {
        int pos = start;
        while (pos + 8 <= end) {
            long boxSize = readUnsignedInt32(data, pos);
            String type = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            int headerSize = 8;
            if (boxSize == 1L) {
                if (pos + 16 > end) {
                    return null;
                }
                boxSize = readInt64(data, pos + 8);
                headerSize = 16;
            } else if (boxSize == 0L) {
                boxSize = end - pos;
            }
            if (boxSize < headerSize || pos + boxSize > end) {
                return null;
            }
            int payloadStart = pos + headerSize;
            int boxEnd = (int) (pos + boxSize);
            if ("avcC".equals(type)) {
                return Arrays.copyOfRange(data, payloadStart, boxEnd);
            }
            if ("moov".equals(type) || "trak".equals(type) || "mdia".equals(type)
                    || "minf".equals(type) || "stbl".equals(type)) {
                byte[] nested = findAvcCPayload(data, payloadStart, boxEnd);
                if (nested != null) {
                    return nested;
                }
            } else if ("stsd".equals(type) && payloadStart + 8 <= boxEnd) {
                byte[] nested = findAvcCPayload(data, payloadStart + 8, boxEnd);
                if (nested != null) {
                    return nested;
                }
            } else if (("avc1".equals(type) || "avc3".equals(type)) && payloadStart + 78 <= boxEnd) {
                byte[] nested = findAvcCPayload(data, payloadStart + 78, boxEnd);
                if (nested != null) {
                    return nested;
                }
            }
            pos = boxEnd;
        }
        return null;
    }

    private static long readUnsignedInt32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 24)
                | ((long) (data[offset + 1] & 0xFF) << 16)
                | ((long) (data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private static long readInt64(byte[] data, int offset) {
        long high = readUnsignedInt32(data, offset);
        long low = readUnsignedInt32(data, offset + 4);
        return (high << 32) | low;
    }

    private static byte[] stripEmulationPreventionBytes(byte[] src, int start, int end) {
        byte[] out = new byte[Math.max(0, end - start)];
        int outLen = 0;
        int zeroRun = 0;
        for (int i = start; i < end; i++) {
            int b = src[i] & 0xFF;
            if (zeroRun == 2 && b == 0x03) {
                zeroRun = 0;
                continue;
            }
            out[outLen++] = (byte) b;
            zeroRun = (b == 0x00) ? (zeroRun + 1) : 0;
        }
        return Arrays.copyOf(out, outLen);
    }

    private static boolean isHighRangeProfile(int profileIdc) {
        return profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
                || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                || profileIdc == 135;
    }

    private static void skipScalingList(SpsBitReader br, int sizeOfScalingList) {
        int lastScale = 8;
        int nextScale = 8;
        for (int j = 0; j < sizeOfScalingList; j++) {
            if (nextScale != 0) {
                int deltaScale = br.readSe();
                nextScale = (lastScale + deltaScale + 256) % 256;
            }
            lastScale = (nextScale == 0) ? lastScale : nextScale;
        }
    }

    private static final class SpsBitReader {
        private final byte[] bytes;
        private final int totalBits;
        private int bitPos;

        SpsBitReader(byte[] bytes) {
            this.bytes = bytes;
            this.totalBits = bytes.length * 8;
            this.bitPos = 0;
        }

        int readBits(int count) {
            if (count < 0 || count > 31 || bitPos + count > totalBits) {
                throw new IllegalStateException("Unexpected EOF while reading H.264 SPS RBSP.");
            }
            int value = 0;
            for (int i = 0; i < count; i++) {
                int byteIdx = bitPos >>> 3;
                int bitShift = 7 - (bitPos & 7);
                value = (value << 1) | ((bytes[byteIdx] >>> bitShift) & 1);
                bitPos++;
            }
            return value;
        }

        int readUe() {
            int leadingZeros = 0;
            while (leadingZeros < 31 && readBits(1) == 0) {
                leadingZeros++;
            }
            if (leadingZeros >= 31) {
                throw new IllegalStateException("Malformed Exp-Golomb code in H.264 SPS RBSP.");
            }
            if (leadingZeros == 0) {
                return 0;
            }
            int suffix = readBits(leadingZeros);
            return ((1 << leadingZeros) - 1) + suffix;
        }

        int readSe() {
            int codeNum = readUe();
            return ((codeNum & 1) == 1) ? ((codeNum + 1) >>> 1) : -(codeNum >>> 1);
        }
    }

    private static boolean satisfiesLevel(
            H264LevelSpec level,
            long mbW,
            long mbH,
            long frameMbs,
            RationalFps fps,
            int maxrateKbps,
            int bufsizeKbps
    ) {
        if (frameMbs > level.maxFs()) {
            return false;
        }
        int maxAxisMbs = level.maxAxisMacroblocks();
        if (mbW > maxAxisMbs || mbH > maxAxisMbs) {
            return false;
        }
        if (maxrateKbps > level.highMaxBrKbps() || bufsizeKbps > level.highMaxCpbKbit()) {
            return false;
        }
        if (fps.exact()) {
            // Exact integer cross-multiplication avoids floating-point boundary drift (e.g. 1280x720@30 -> 108,000 exact)
            try {
                long lhs = Math.multiplyExact(frameMbs, fps.num());
                long rhs = Math.multiplyExact(level.maxMbps(), fps.den());
                return lhs <= rhs;
            } catch (ArithmeticException overflow) {
                return (frameMbs * fps.asDouble()) <= level.maxMbps();
            }
        }
        return (frameMbs * fps.asDouble()) <= (level.maxMbps() + 1e-6);
    }

    private static int parseLevelIdcOrDefault(String preferredLevelString, int fallback) {
        if (preferredLevelString == null || preferredLevelString.isBlank()) {
            return fallback;
        }
        return parseLevelIdc(preferredLevelString);
    }

    private record RationalFps(long num, long den, double value, boolean exact) {
        double asDouble() {
            return value;
        }
    }

    private static RationalFps resolveRationalFps(String raw, double effectiveFps) {
        if (raw != null && !raw.isBlank()) {
            String trimmed = raw.trim();
            if (trimmed.contains("/")) {
                String[] parts = trimmed.split("/");
                if (parts.length == 2) {
                    try {
                        long num = Long.parseLong(parts[0].trim());
                        long den = Long.parseLong(parts[1].trim());
                        if (num > 0 && den > 0) {
                            double val = (double) num / (double) den;
                            if (Double.isFinite(val) && val > 0.0 && val <= MAX_SUPPORTED_FPS) {
                                return new RationalFps(num, den, val, true);
                            }
                        }
                    } catch (NumberFormatException ignored) {
                        // Fall through to effectiveFps validation
                    }
                }
            }
        }
        if (!Double.isFinite(effectiveFps) || effectiveFps <= 0.0 || effectiveFps > MAX_SUPPORTED_FPS) {
            throw new HlsLadderPlanner.UnsupportedHlsSourceException(
                    "Invalid or unsupported source frame rate for H.264 HLS encoding: raw='"
                            + raw + "', effectiveFps=" + effectiveFps
            );
        }
        return new RationalFps(0L, 1L, effectiveFps, false);
    }
}
