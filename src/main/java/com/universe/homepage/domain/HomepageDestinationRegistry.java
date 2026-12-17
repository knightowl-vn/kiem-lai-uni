package com.universe.homepage.domain;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * Authoritative allowlisted internal CTA destination registry for administrator-created custom scenes
 * (Shared Contract v1.3).
 *
 * <p>Rejects arbitrary external URLs, executable schemes ({@code javascript:}, {@code data:}),
 * administrator-authored HTML, and unimplemented routes so future modules never produce broken links.
 */
public final class HomepageDestinationRegistry {

    public record DestinationOption(String value, String label) {
    }

    private static final List<DestinationOption> OPTIONS = List.of(
            new DestinationOption("", "Không gắn liên kết (Sắp ra mắt)"),
            new DestinationOption("/novel", "Tiểu thuyết (/novel)"),
            new DestinationOption("/screen", "Phim (/screen)"),
            new DestinationOption("/wiki", "Wiki (/wiki)"),
            new DestinationOption("/community", "Cộng đồng (/community)"),
            new DestinationOption("/search", "Tìm kiếm (/search)"),
            new DestinationOption("/wiki?type=character", "Wiki · Nhân vật"),
            new DestinationOption("/wiki?type=realm", "Wiki · Cảnh giới"),
            new DestinationOption("/wiki?type=faction", "Wiki · Thế lực"),
            new DestinationOption("/wiki?type=location", "Wiki · Địa danh"),
            new DestinationOption("/wiki?type=timeline-event", "Wiki · Niên biểu")
    );

    private static final Map<String, DestinationOption> BY_VALUE = buildIndex();

    private HomepageDestinationRegistry() {
    }

    private static Map<String, DestinationOption> buildIndex() {
        Map<String, DestinationOption> map = new LinkedHashMap<>();
        for (DestinationOption opt : OPTIONS) {
            if (!opt.value().isEmpty()) {
                map.put(opt.value(), opt);
            }
        }
        return Map.copyOf(map);
    }

    public static List<DestinationOption> allowedOptions() {
        return OPTIONS;
    }

    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    public static boolean isAllowed(String raw) {
        String normalized = normalize(raw);
        if (normalized == null) {
            return true;
        }
        return BY_VALUE.containsKey(normalized);
    }

    public static String resolvePublicHref(String raw) {
        String normalized = normalize(raw);
        if (normalized == null || !BY_VALUE.containsKey(normalized)) {
            return null;
        }
        return normalized;
    }

    public static String defaultCoreHref(HomepageSceneKey coreKey) {
        if (coreKey == null) {
            return null;
        }
        return switch (coreKey) {
            case HERO -> "#sceneNovel";
            case NOVEL -> "/novel";
            case SCREEN -> "/screen";
            case WIKI -> "/wiki";
            case COMMUNITY -> "/community";
            case FOOTER -> "#sceneHero";
        };
    }

    public static String defaultCoreNavLabel(HomepageSceneKey coreKey) {
        if (coreKey == null) {
            return "";
        }
        return switch (coreKey) {
            case HERO -> "Mở đầu";
            case NOVEL -> "Tiểu thuyết";
            case SCREEN -> "Phim";
            case WIKI -> "Wiki";
            case COMMUNITY -> "Cộng đồng";
            case FOOTER -> "Thông tin";
        };
    }
}
