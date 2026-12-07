package com.universe.screen.contracts.interfaces;

import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;

/**
 * Public contract exposing read-only navigational search over PUBLISHED Screen catalog titles.
 */
public interface ScreenPublicSearchContract {

    int DEFAULT_LIMIT = 20;
    int MAX_LIMIT = 20;

    ScreenTitleSearchResultDTO searchPublishedTitles(String query, int limit);
}
