package com.universe.wiki.entry.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PublicWikiStage04UiContractTest — Stage04.6 Strict Figma Visual Fidelity & Defect Regression Contracts")
class PublicWikiStage04UiContractTest {

    @Test
    @DisplayName("All 5 Public Wiki templates declare data-module='wiki' for scoped Scholarly Oriental Editorial tokens")
    void allPublicWikiTemplatesDeclareWikiModuleScope() throws Exception {
        String[] templates = {
                "src/main/resources/templates/wiki/public/index.html",
                "src/main/resources/templates/wiki/public/detail.html",
                "src/main/resources/templates/wiki/public/saved.html",
                "src/main/resources/templates/wiki/public/contributions.html",
                "src/main/resources/templates/wiki/public/not-found.html"
        };
        for (String path : templates) {
            assertThat(read(path))
                    .as("Template %s must declare data-module=\"wiki\"", path)
                    .contains("data-module=\"wiki\"");
        }
    }

    @Test
    @DisplayName("Discovery index.html uses localized Vietnamese ArticleType chips, local search, mobile Khác sheet, and zero <button> tags")
    void discoveryIndexContract() throws Exception {
        String html = read("src/main/resources/templates/wiki/public/index.html");

        assertThat(html).contains("wiki-discovery-search-input");
        assertThat(html).contains("wiki-category-chips-desktop");
        assertThat(html).contains("wiki-category-more-sheet");
        assertThat(html).contains("wiki-discovery.js");
        assertThat(html).contains("Nhân vật", "Cảnh giới", "Con đường tu hành", "Thế lực", "Vật phẩm", "Công pháp", "Địa danh", "Thế giới", "Sự kiện");
        assertThat(html).doesNotContain("<button");
    }

    @Test
    @DisplayName("Detail template provides Aa SVG trigger, live px readout, mobile summary toggle, 2x3 contribution pill grid, and clean metadata footer")
    void detailTemplateStage04Contract() throws Exception {
        String html = read("src/main/resources/templates/wiki/public/detail.html");

        assertThat(html).contains("data-reading-font-size-display");
        assertThat(html).contains("id=\"wikiReadingSettingsCloseBtn\"");
        assertThat(html).contains("id=\"wikiReadingSettingsBackdrop\"");
        assertThat(html).contains("id=\"wikiSummaryToggleBtn\"");
        assertThat(html).contains("id=\"wikiContributionTypeGrid\"");
        assertThat(html).contains("aria-labelledby=\"wikiContributionTypeLabel\"");
        assertThat(html).contains("wiki-contribution-type-pill");
        assertThat(html).contains("id=\"wikiContributionTypeSelect\" class=\"wiki-contribution-select kl-sr-only\" required hidden tabindex=\"-1\" aria-hidden=\"true\"");
        assertThat(html).contains("id=\"wikiContextualLookupContainer\" class=\"wiki-contextual-lookup-container\" role=\"dialog\" aria-label=\"Kết quả tra cứu Wiki\" tabindex=\"-1\" hidden");
        assertThat(html).contains("wiki-article-footer-meta");
        assertThat(html).contains("has-no-sidebar");
        assertThat(html).doesNotContain("style=\"font-size: 13px; color: var(--text-muted");
    }

    @Test
    @DisplayName("Saved & Contributions templates include Personal Collection Header, Edit Mode toggle, loop-safe onerror, and aligned Góp ý copy")
    void personalCollectionsContract() throws Exception {
        String savedHtml = read("src/main/resources/templates/wiki/public/saved.html");
        String contribHtml = read("src/main/resources/templates/wiki/public/contributions.html");
        String savedJs = read("src/main/resources/static/js/wiki/wiki-saved.js");

        assertThat(savedHtml).contains("id=\"wikiSavedEditToggle\"");
        assertThat(savedHtml).contains("id=\"wikiSavedCountLabel\"");
        assertThat(savedHtml).contains("this.getAttribute('src') !== this.getAttribute('data-fallback-src')");
        assertThat(savedJs).contains(".wiki-saved-card");
        assertThat(savedJs).contains("initWikiSavedEditMode");

        assertThat(contribHtml).doesNotContain("id=\"wikiSavedEditToggle\"");
        assertThat(contribHtml).contains("\"Góp ý\"");
        assertThat(contribHtml).doesNotContain("\"Đóng góp nội dung\"");
    }

    @Test
    @DisplayName("Wiki comments controller uses localized 'bình luận' report contextLabel and explicit 409 delete conflict feedback")
    void wikiCommentsDefectFixesContract() throws Exception {
        String commentsJs = read("src/main/resources/static/js/wiki/wiki-comments.js");

        assertThat(commentsJs).contains("contextLabel: 'bình luận'");
        assertThat(commentsJs).doesNotContain("contextLabel: 'wiki'");
        assertThat(commentsJs).contains("res.status === 409");
    }

    @Test
    @DisplayName("wiki.css scopes Stage04.6 Oriental Editorial rules under html[data-module=\"wiki\"] without breaking legacy /search selectors")
    void wikiCssScopedForSearchCompatibility() throws Exception {
        String css = read("src/main/resources/static/css/wiki/wiki.css");

        assertThat(css).contains("html[data-module=\"wiki\"]");
        assertThat(css).contains("--kl-accent: #456b5b;");
        assertThat(css).contains("--kl-accent: #83ab9b;");
        assertThat(css).contains("--kl-wiki-link: #36517a;");
        assertThat(css).contains("--kl-wiki-link: #8cb0e0;");
        assertThat(css).contains(".wiki-table-scroll-container.has-fade-right::after");
        assertThat(css).contains(".wiki-public-reading-sidebar:not(.is-toc-open) .wiki-table-of-contents");
    }

    private String read(String relativePath) throws Exception {
        return Files.readString(Path.of(relativePath), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
