package com.universe.screen.infrastructure.wiki;

import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchItemDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchItemDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Screen infrastructure adapter implementing {@link ScreenWikiCharacterPublicPort}
 * exclusively through Wiki's published {@link WikiCharacterPublicContract}.
 */
@Component
public class ScreenWikiCharacterPublicAdapter implements ScreenWikiCharacterPublicPort {

    private final WikiCharacterPublicContract wikiCharacterPublicContract;

    public ScreenWikiCharacterPublicAdapter(WikiCharacterPublicContract wikiCharacterPublicContract) {
        this.wikiCharacterPublicContract = Objects.requireNonNull(
                wikiCharacterPublicContract,
                "WikiCharacterPublicContract cannot be null."
        );
    }

    @Override
    public ScreenWikiCharacterSearchResultDTO searchPublishedCharacters(String query, int limit) {
        if (query == null || query.isBlank()) {
            return new ScreenWikiCharacterSearchResultDTO("", List.of());
        }

        int normalizedLimit = limit <= 0
                ? DEFAULT_SEARCH_LIMIT
                : Math.min(limit, MAX_SEARCH_LIMIT);

        try {
            WikiCharacterSearchResultDTO result = wikiCharacterPublicContract.searchPublishedCharacters(
                    query,
                    normalizedLimit
            );
            if (result == null) {
                throw new ScreenWikiCharacterLookupException(
                        "Hợp đồng tìm kiếm nhân vật Wiki trả về kết quả rỗng (null)."
                );
            }
            List<ScreenWikiCharacterSearchItemDTO> mappedItems = result.items().stream()
                    .map(ScreenWikiCharacterPublicAdapter::toSearchItem)
                    .toList();
            return new ScreenWikiCharacterSearchResultDTO(result.query(), mappedItems);
        } catch (AccessDeniedException | IllegalArgumentException | ScreenWikiCharacterLookupException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ScreenWikiCharacterLookupException(
                    "Không thể tìm kiếm nhân vật Wiki vào lúc này.",
                    ex
            );
        }
    }

    @Override
    public Map<UUID, ScreenPublicWikiCharacterSummaryDTO> findPublishedCharactersByIds(Collection<UUID> wikiArticleIds) {
        List<List<UUID>> chunks = ScreenWikiCharacterChunkSupport.chunkDistinctNonNullIds(
                wikiArticleIds,
                WikiCharacterPublicContract.MAX_BATCH_IDS
        );
        if (chunks.isEmpty()) {
            return Map.of();
        }

        Map<UUID, ScreenPublicWikiCharacterSummaryDTO> merged = new LinkedHashMap<>();
        try {
            for (List<UUID> chunk : chunks) {
                Map<UUID, WikiPublicCharacterSummaryDTO> batch =
                        wikiCharacterPublicContract.findPublishedCharactersByIds(chunk);
                if (batch == null) {
                    throw new ScreenWikiCharacterLookupException(
                            "Hợp đồng tóm tắt nhân vật Wiki trả về kết quả rỗng (null)."
                    );
                }
                for (UUID requestedId : chunk) {
                    WikiPublicCharacterSummaryDTO summary = batch.get(requestedId);
                    if (summary != null) {
                        merged.put(requestedId, toSummary(summary));
                    }
                }
            }
        } catch (AccessDeniedException | IllegalArgumentException | ScreenWikiCharacterLookupException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ScreenWikiCharacterLookupException(
                    "Không thể tải thông tin tóm tắt nhân vật Wiki vào lúc này.",
                    ex
            );
        }

        return Collections.unmodifiableMap(merged);
    }

    private static ScreenWikiCharacterSearchItemDTO toSearchItem(WikiCharacterSearchItemDTO item) {
        return new ScreenWikiCharacterSearchItemDTO(
                toSummary(item.character()),
                item.matchedAlias()
        );
    }

    private static ScreenPublicWikiCharacterSummaryDTO toSummary(WikiPublicCharacterSummaryDTO dto) {
        return new ScreenPublicWikiCharacterSummaryDTO(
                dto.id(),
                dto.title(),
                dto.canonicalUrl(),
                dto.coverMediaAssetId(),
                dto.displayCoverImageUrl(),
                dto.fallbackCoverImageUrl(),
                dto.coverPositionX(),
                dto.coverPositionY()
        );
    }
}
