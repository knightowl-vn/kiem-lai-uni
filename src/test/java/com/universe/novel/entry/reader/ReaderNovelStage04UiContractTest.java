package com.universe.novel.entry.reader;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UIUX-STAGE04.5 Public Novel Figma-to-Production Contract Tests")
class ReaderNovelStage04UiContractTest {

    @Test
    @DisplayName("1. All 5 full-page Public Novel templates declare data-module='novel' on <html>")
    void allPublicNovelTemplatesDeclareNovelModuleScope() throws Exception {
        List<String> templates = List.of(
                "src/main/resources/templates/novel/index.html",
                "src/main/resources/templates/novel/chapter.html",
                "src/main/resources/templates/novel/not-found.html",
                "src/main/resources/templates/novel/reader/bookmarks.html",
                "src/main/resources/templates/novel/reader/history.html"
        );

        for (String template : templates) {
            String html = read(template);
            assertThat(html)
                    .as("Template %s must scope html[data-module='novel']", template)
                    .contains("data-module=\"novel\"");
        }
    }

    @Test
    @DisplayName("2. Novel Overview (index.html) provides inline /novel/locate search, status badges, and authenticated personal shortcuts")
    void novelOverviewDefinesStage045AContract() throws Exception {
        String index = read("src/main/resources/templates/novel/index.html");

        assertThat(index).contains("th:action=\"@{/novel/locate}\"");
        assertThat(index).contains("class=\"novel-toc-locator-input\"");
        assertThat(index).contains("novel-status-badge--ongoing");
        assertThat(index).contains("th:href=\"@{/novel/history}\"");
        assertThat(index).contains("th:href=\"@{/novel/bookmarks}\"");
        assertThat(index).contains("sec:authorize=\"isAuthenticated()\"");
        assertThat(index).contains("<svg");
        assertThat(index).doesNotContain("▸");
    }

    @Test
    @DisplayName("3. Chapter Reader (chapter.html) provides independent Reader Surface selector, size readout, true-font labels, and mobile sheet handle")
    void chapterReaderDefinesStage045BAndCContract() throws Exception {
        String chapter = read("src/main/resources/templates/novel/chapter.html");

        assertThat(chapter).contains("id=\"novelReadingSettingsCloseBtn\"");
        assertThat(chapter).contains("data-reading-font-size-display");
        assertThat(chapter).contains("data-reader-surface-set=\"default\"");
        assertThat(chapter).contains("data-reader-surface-set=\"paper\"");
        assertThat(chapter).contains("data-reader-surface-set=\"sepia\"");
        assertThat(chapter).contains("data-reader-surface-set=\"night\"");
        assertThat(chapter).contains("Aa Serif");
        assertThat(chapter).contains("Aa Sans");
        assertThat(chapter).contains("class=\"novel-nav-label-short\"");
        assertThat(chapter).contains("aria-label=\"Chương trước\"");
        assertThat(chapter).contains("aria-label=\"Chương sau\"");
        assertThat(chapter).contains("<span data-reading-font-size-display>18px</span>");
        assertThat(chapter).contains("id=\"novelReadingSettingsBackdrop\"");
        assertThat(chapter).contains("class=\"novel-sheet-handle\"");
    }

    @Test
    @DisplayName("4. Personal Collections (bookmarks.html & history.html) match Stage03D.3D clean browsing and edit-mode toggle contract")
    void personalCollectionsDefineStage045DContract() throws Exception {
        String bookmarks = read("src/main/resources/templates/novel/reader/bookmarks.html");
        String history = read("src/main/resources/templates/novel/reader/history.html");

        assertThat(bookmarks).contains("class=\"novel-collection-return-link\"");
        assertThat(bookmarks).contains("class=\"kl-sr-only\"");
        assertThat(bookmarks).contains("id=\"novelBookmarksCount\"");
        assertThat(bookmarks).contains("id=\"novelBookmarksEditToggle\"");
        assertThat(bookmarks).contains("aria-pressed=\"false\"");
        assertThat(bookmarks).contains("id=\"novelBookmarksStatus\"");

        assertThat(history).contains("class=\"novel-collection-return-link\"");
        assertThat(history).contains("class=\"kl-sr-only\"");
        assertThat(history).contains("itemStat.first");
        assertThat(history).contains("novel-history-recent-badge");
        assertThat(history).doesNotContain("novelBookmarksEditToggle");
    }

    @Test
    @DisplayName("5. Novel CSS stylesheets use canonical warm tokens with zero hardcoded blue/slate leaks and AAA dark-mode CTA contrast")
    void novelStylesheetsEliminateHardcodedBluesAndDefineSurfaceModes() throws Exception {
        String readerCss = read("src/main/resources/static/css/novel/reader.css");
        String drawerCss = read("src/main/resources/static/css/novel/reader-block-discussion-drawer.css");
        String commentsCss = read("src/main/resources/static/css/novel/reader-chapter-comments.css");
        String affordanceCss = read("src/main/resources/static/css/novel/reader-comment-affordance.css");
        String wikiLookupCss = read("src/main/resources/static/css/novel/reader-wiki-lookup.css");

        // Independent reader surface modes + AAA dark accent foreground
        assertThat(readerCss).contains("html[data-module=\"novel\"][data-reader-surface=\"paper\"]");
        assertThat(readerCss).contains("html[data-module=\"novel\"][data-reader-surface=\"sepia\"]");
        assertThat(readerCss).contains("html[data-module=\"novel\"][data-reader-surface=\"night\"]");
        assertThat(readerCss).contains("--reader-primary-fg: #181410;");
        assertThat(readerCss).contains("html[data-module=\"novel\"] .novel-reader-chapter-body p");

        // Zero hardcoded blue/slate/amber leaks in discussion & wiki lookup stylesheets
        for (String css : List.of(drawerCss, commentsCss, affordanceCss, wikiLookupCss)) {
            assertThat(css).doesNotContain("#2563eb");
            assertThat(css).doesNotContain("#0284c7");
            assertThat(css).doesNotContain("#1d4ed8");
            assertThat(css).doesNotContain("#38bdf8");
            assertThat(css).doesNotContain("#1e293b");
            assertThat(css).doesNotContain("#b45309");
        }
    }

    private String read(String relativePath) throws Exception {
        return Files.readString(Path.of(relativePath), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
