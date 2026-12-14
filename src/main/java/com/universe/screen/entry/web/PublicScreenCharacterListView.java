package com.universe.screen.entry.web;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.domain.ScreenEntryType;

import java.util.List;

/**
 * Presentation view model for bounded SSR character enrichment on the public Screen Watch page.
 */
public record PublicScreenCharacterListView(
        List<PublicScreenCharacterView> items,
        boolean unavailable
) {

    public PublicScreenCharacterListView {
        items = items != null ? List.copyOf(items) : List.of();
    }

    public static PublicScreenCharacterListView fromDTO(PublicScreenCharacterListDTO dto) {
        if (dto == null) {
            return new PublicScreenCharacterListView(List.of(), false);
        }
        List<PublicScreenCharacterView> mapped = dto.items().stream()
                .map(PublicScreenCharacterView::fromDTO)
                .toList();
        return new PublicScreenCharacterListView(mapped, dto.unavailable());
    }

    public static PublicScreenCharacterListView empty() {
        return new PublicScreenCharacterListView(List.of(), false);
    }

    public static PublicScreenCharacterListView unavailableView() {
        return new PublicScreenCharacterListView(List.of(), true);
    }

    public boolean hasCharacters() {
        return !unavailable && !items.isEmpty();
    }

    public boolean isEmptyAvailable() {
        return !unavailable && items.isEmpty();
    }

    public String watchSectionHeading(ScreenEntryType entryType) {
        if (entryType == null) {
            return "Nhân vật xuất hiện";
        }
        return switch (entryType) {
            case EPISODE -> "Nhân vật trong tập này";
            case FEATURE -> "Nhân vật trong phim này";
            case SPECIAL -> "Nhân vật trong tập đặc biệt này";
            case TRAILER -> "Nhân vật trong trailer này";
        };
    }

    public String watchEmptyMessage(ScreenEntryType entryType) {
        if (entryType == null) {
            return "Chưa có nhân vật nào được liên kết cho nội dung này.";
        }
        return switch (entryType) {
            case EPISODE -> "Chưa có nhân vật nào được liên kết cho tập phim này.";
            case FEATURE -> "Chưa có nhân vật nào được liên kết cho phim này.";
            case SPECIAL -> "Chưa có nhân vật nào được liên kết cho tập đặc biệt này.";
            case TRAILER -> "Chưa có nhân vật nào được liên kết cho trailer này.";
        };
    }
}
