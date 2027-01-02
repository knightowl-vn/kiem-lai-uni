package com.universe.screen.application.usecase;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic filename parser & natural numeric comparator for local bulk episode intake (Phase E3).
 *
 * <p>Produces non-authoritative mapping <em>suggestions</em> only — the Admin MUST always review
 * and confirm episode mappings before submission.
 *
 * <p>Handles Vietnamese Unicode filenames ({@code Tập 1}, {@code Phần 1 Tập 10}), ASCII/underscore
 * variants ({@code Kiem_Lai_Phan1_Tap2_4K.mp4}, {@code S01E05}), special episodes ({@code SP01},
 * {@code OVA1}, {@code Đặc biệt}), and strips quality/codec/frame-rate tokens ({@code 4K},
 * {@code 2160p}, {@code 1080p}, {@code 720p}, {@code x264}, {@code h265}, {@code 60fps}) so they
 * are never confused with episode numbers.
 */
public final class ScreenBulkEpisodeFilenameParser {

    public enum MatchConfidence {
        HIGH,
        LOW,
        AMBIGUOUS,
        UNMATCHED
    }

    public record FilenameSuggestion(
            Integer seasonNumber,
            Integer episodeNumber,
            boolean specialEpisode,
            MatchConfidence confidence,
            String diagnosticNote
    ) {
    }

    private static final Pattern EXTENSION_PATTERN = Pattern.compile("\\.[A-Za-z0-9]{2,5}$");
    private static final Pattern NOISE_TOKENS = Pattern.compile(
            "(?i)(?:^|[\\s._\\-\\(\\)\\[\\]])(?:4k|8k|2k|2160p|1440p|1080p|720p|480p|360p|uhd|fhd|hd|sd|hdr10\\+?|hdr|sdr|10bit|8bit|x264|h\\.?264|avc|x265|h\\.?265|hevc|av1|aac|flac|dts|ac3|web-?dl|webrip|web|bluray|bdrip|remux|remaster(?:ed)?|gb|big5|chs|cht|baha|b-global|\\d{2,3}fps)(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern SPECIAL_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s._\\-\\(\\)\\[\\]])(?:special|dac[\\s._-]*biet|ngoai[\\s._-]*truyen|ova|oad|sp\\s*\\d*)(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern SXX_EXX_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s._\\-\\(\\)\\[\\]])s(\\d{1,2})[\\s._\\-]*e(\\d{1,4})(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern SEASON_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s._\\-\\(\\)\\[\\]])(?:phan|season|ss|s)[\\s._\\-]*(\\d{1,2})(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern EPISODE_EXPLICIT_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s._\\-\\(\\)\\[\\]])(?:tap|episode|ep|e)[\\s._\\-]*(\\d{1,4})(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern EPISODE_CJK_PATTERN = Pattern.compile(
            "第\\s*(\\d{1,4})\\s*[集话話]"
    );
    private static final Pattern STANDALONE_NUMBER_PATTERN = Pattern.compile(
            "(?:^|[\\s._\\-\\(\\)\\[\\]])(\\d{1,4})(?=$|[\\s._\\-\\(\\)\\[\\]])"
    );
    private static final Pattern NATURAL_CHUNK_PATTERN = Pattern.compile("(\\d+|\\D+)");

    public static final Comparator<String> NATURAL_COMPARATOR = ScreenBulkEpisodeFilenameParser::compareNatural;

    private ScreenBulkEpisodeFilenameParser() {
    }

    /**
     * Natural numeric string comparator so {@code Tap1}, {@code Tap2}, {@code Tap10} sort in
     * human numeric order instead of lexicographical {@code Tap1, Tap10, Tap2}.
     */
    public static int compareNatural(String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        String na = foldVietnameseAscii(a).toLowerCase(Locale.ROOT);
        String nb = foldVietnameseAscii(b).toLowerCase(Locale.ROOT);

        List<String> chunksA = splitNaturalChunks(na);
        List<String> chunksB = splitNaturalChunks(nb);
        int min = Math.min(chunksA.size(), chunksB.size());
        for (int i = 0; i < min; i++) {
            String ca = chunksA.get(i);
            String cb = chunksB.get(i);
            boolean digA = Character.isDigit(ca.charAt(0));
            boolean digB = Character.isDigit(cb.charAt(0));
            if (digA && digB) {
                int cmp = compareNumericTokens(ca, cb);
                if (cmp != 0) return cmp;
            } else {
                int cmp = ca.compareTo(cb);
                if (cmp != 0) return cmp;
            }
        }
        int lenCmp = Integer.compare(chunksA.size(), chunksB.size());
        return lenCmp != 0 ? lenCmp : a.compareToIgnoreCase(b);
    }

    public static FilenameSuggestion suggestFromFilename(String relativePathOrFilename) {
        if (relativePathOrFilename == null || relativePathOrFilename.isBlank()) {
            return new FilenameSuggestion(null, null, false, MatchConfidence.UNMATCHED, "Tên tệp trống.");
        }
        String baseName = extractBaseName(relativePathOrFilename);
        String withoutExt = EXTENSION_PATTERN.matcher(baseName).replaceFirst("");
        String folded = foldVietnameseAscii(withoutExt);

        // Strip quality / resolution / codec tokens so 1080p / 4K / x264 never pollute episode detection
        String cleaned = NOISE_TOKENS.matcher(folded).replaceAll(" ");
        // Run twice for adjacent tokens like "1080p_x264"
        cleaned = NOISE_TOKENS.matcher(cleaned).replaceAll(" ").trim();

        boolean isSpecial = SPECIAL_PATTERN.matcher(cleaned).find();

        // 1. Check explicit S01E02 pattern first
        Matcher sxxExx = SXX_EXX_PATTERN.matcher(cleaned);
        List<int[]> sxxMatches = new ArrayList<>();
        while (sxxExx.find()) {
            Integer s = parsePositiveInt(sxxExx.group(1));
            Integer e = parsePositiveInt(sxxExx.group(2));
            if (e != null) {
                sxxMatches.add(new int[]{s != null ? s : -1, e});
            }
        }
        if (sxxMatches.size() == 1) {
            int s = sxxMatches.get(0)[0];
            int e = sxxMatches.get(0)[1];
            return new FilenameSuggestion(
                    s > 0 ? s : null,
                    e,
                    isSpecial,
                    MatchConfidence.HIGH,
                    isSpecial ? "Gợi ý tập đặc biệt từ mẫu S/E — cần xác nhận." : "Gợi ý theo mẫu phần/tập (S/E)."
            );
        }
        if (sxxMatches.size() > 1) {
            return new FilenameSuggestion(
                    null, null, isSpecial, MatchConfidence.AMBIGUOUS,
                    "Tên tệp chứa nhiều mẫu S/E khác nhau — vui lòng chọn tập thủ công."
            );
        }

        // 2. Extract season number if present ("Phan1", "Phần 2", "Season 1", "SS1")
        Integer seasonNumber = null;
        Matcher seasonMatcher = SEASON_PATTERN.matcher(cleaned);
        String withoutSeason = cleaned;
        if (seasonMatcher.find()) {
            seasonNumber = parsePositiveInt(seasonMatcher.group(1));
            withoutSeason = seasonMatcher.replaceAll(" ");
        }

        // 3. Extract explicit episode tokens ("Tap1", "Tập 10", "EP02", "Episode 5", "第13集")
        Matcher epMatcher = EPISODE_EXPLICIT_PATTERN.matcher(withoutSeason);
        Set<Integer> explicitEpisodes = new LinkedHashSet<>();
        while (epMatcher.find()) {
            Integer ep = parsePositiveInt(epMatcher.group(1));
            if (ep != null) {
                explicitEpisodes.add(ep);
            }
        }
        Matcher cjkMatcher = EPISODE_CJK_PATTERN.matcher(withoutExt);
        while (cjkMatcher.find()) {
            Integer ep = parsePositiveInt(cjkMatcher.group(1));
            if (ep != null) {
                explicitEpisodes.add(ep);
            }
        }
        if (explicitEpisodes.size() == 1) {
            Integer ep = explicitEpisodes.iterator().next();
            return new FilenameSuggestion(
                    seasonNumber,
                    ep,
                    isSpecial,
                    isSpecial ? MatchConfidence.LOW : MatchConfidence.HIGH,
                    isSpecial
                            ? "Phát hiện từ khóa tập đặc biệt kèm số tập — vui lòng kiểm tra lại."
                            : (seasonNumber != null ? ("Gợi ý Phần " + seasonNumber + " • Tập " + ep + ".") : ("Gợi ý Tập " + ep + "."))
            );
        }
        if (explicitEpisodes.size() > 1) {
            return new FilenameSuggestion(
                    seasonNumber,
                    null,
                    isSpecial,
                    MatchConfidence.AMBIGUOUS,
                    "Tên tệp chứa nhiều số tập (" + explicitEpisodes + ") — vui lòng chọn tập thủ công."
            );
        }

        // 4. Fallback: standalone numeric token (excluding years 1900..2099 and season token)
        Matcher numMatcher = STANDALONE_NUMBER_PATTERN.matcher(withoutSeason);
        Set<Integer> candidateNums = new LinkedHashSet<>();
        while (numMatcher.find()) {
            Integer val = parsePositiveInt(numMatcher.group(1));
            if (val != null && (val < 1900 || val > 2099)) {
                candidateNums.add(val);
            }
        }
        if (candidateNums.size() == 1) {
            Integer ep = candidateNums.iterator().next();
            return new FilenameSuggestion(
                    seasonNumber,
                    ep,
                    isSpecial,
                    MatchConfidence.LOW,
                    "Gợi ý yếu từ chữ số đơn lẻ (" + ep + ") — cần quản trị viên xác nhận."
            );
        }
        if (candidateNums.size() > 1) {
            return new FilenameSuggestion(
                    seasonNumber,
                    null,
                    isSpecial,
                    MatchConfidence.AMBIGUOUS,
                    "Tên tệp có nhiều số (" + candidateNums + ") nên không thể đoán chắc số tập."
            );
        }

        return new FilenameSuggestion(
                seasonNumber,
                null,
                isSpecial,
                MatchConfidence.UNMATCHED,
                isSpecial ? "Phát hiện tập đặc biệt không đánh số — vui lòng chọn tập đích." : "Không nhận diện được số tập từ tên tệp."
        );
    }

    static String foldVietnameseAscii(String input) {
        if (input == null) return "";
        String normalized = Normalizer.normalize(input, Normalizer.Form.NFD);
        String stripped = normalized.replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return stripped.replace('đ', 'd').replace('Đ', 'D');
    }

    private static String extractBaseName(String raw) {
        String norm = raw.replace('\\', '/').trim();
        int idx = norm.lastIndexOf('/');
        return idx >= 0 && idx < norm.length() - 1 ? norm.substring(idx + 1) : norm;
    }

    private static Integer parsePositiveInt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            int v = Integer.parseInt(raw.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static List<String> splitNaturalChunks(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = NATURAL_CHUNK_PATTERN.matcher(s);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static int compareNumericTokens(String a, String b) {
        String ta = a.replaceFirst("^0+(?!$)", "");
        String tb = b.replaceFirst("^0+(?!$)", "");
        int lenCmp = Integer.compare(ta.length(), tb.length());
        if (lenCmp != 0) return lenCmp;
        int valCmp = ta.compareTo(tb);
        if (valCmp != 0) return valCmp;
        return Integer.compare(a.length(), b.length());
    }
}
