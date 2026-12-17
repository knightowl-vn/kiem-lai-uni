package com.universe.shared.home;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class HomeTemplateContractTest {

    private static final Pattern SCENE_ID_PATTERN = Pattern.compile("data-scene-id=\"([^\"]+)\"");

    @Test
    @DisplayName("home.html tái sử dụng Stage04 theme bootstrap, navbar chung, skip-link và đúng một <main id=\"mainContent\" tabindex=\"-1\">")
    void homeTemplateReusesStage04ShellAndAccessibleLandmarks() throws Exception {
        String home = read("src/main/resources/templates/home.html");

        // 1. Reuses Stage04 theme bootstrap, shared navbar, and authoritative theme.js
        assertThat(home).contains("th:replace=\"~{fragments/head-theme :: themeBootstrap}\"");
        assertThat(home).contains("th:replace=\"~{fragments/navbar :: navbar(activeNav='home')}\"");
        assertThat(home).contains("th:href=\"@{/css/navbar.css}\"");
        assertThat(home).contains("th:href=\"@{/css/home-cinema.css}\"");
        assertThat(home).contains("th:src=\"@{/js/theme.js}\"");

        // 2. Clean decoupling from legacy Bootstrap CDN, theme.css, and external/duplicate fonts
        assertThat(home).doesNotContain("bootstrap@5.3.2");
        assertThat(home).doesNotContain("css/theme.css");
        assertThat(home).doesNotContain("typography.css");
        assertThat(home).doesNotContain("fonts.googleapis.com");
        assertThat(home).doesNotContain("kl_home02c_theme");

        // 3. Accessible skip link and single semantic main landmark
        assertThat(home).contains("class=\"kl-skip-link\" href=\"#mainContent\"");
        assertThat(home).contains("<main class=\"kl-flow\" id=\"mainContent\" tabindex=\"-1\"");
        assertThat(countOccurrences(home, "<main")).isEqualTo(1);
    }

    @Test
    @DisplayName("home.html định nghĩa đúng 6 phân cảnh ngữ nghĩa HOME04 cùng nhận diện Kiếm Lai Universe và nút Khám phá tách biệt")
    void homeTemplateDefinesExactlySixSemanticScenesAndHeroIdentity() throws Exception {
        String home = read("src/main/resources/templates/home.html");

        Matcher matcher = SCENE_ID_PATTERN.matcher(home);
        List<String> sceneIds = matcher.results()
                .map(r -> r.group(1))
                .toList();

        assertThat(sceneIds).containsExactly(
                "sceneHero",
                "sceneNovel",
                "sceneScreen",
                "sceneWiki",
                "sceneCommunity",
                "sceneFooter"
        );

        assertThat(home)
                .contains("id=\"sceneHero\"")
                .contains("id=\"sceneNovel\"")
                .contains("id=\"sceneScreen\"")
                .contains("id=\"sceneWiki\"")
                .contains("id=\"sceneCommunity\"")
                .contains("id=\"sceneFooter\"");

        // Locked Hero identity & detached scroll cue
        assertThat(home)
                .contains("data-content-group=\"hero\"")
                .contains("Kiếm Lai")
                .contains("Universe")
                .contains("Nhất kiếm, khai thiên.")
                .contains("data-scroll-cue=\"hero\"")
                .contains("href=\"#sceneNovel\"")
                .contains("Khám phá");

        // Accessible non-gesture Mobile Scene Navigator (separate from #klMobileMediaDock, no duplicate data-scene-id)
        assertThat(home)
                .contains("id=\"klTouchSceneDock\"")
                .contains("id=\"klTouchScenePrev\"")
                .contains("id=\"klTouchSceneTrigger\"")
                .contains("id=\"klTouchSceneLabel\"")
                .contains("id=\"klTouchSceneNext\"")
                .contains("id=\"klTouchSceneMenu\"")
                .contains("data-scene-nav-target=");

        // Legacy two-card homepage structure removed
        assertThat(home)
                .doesNotContain("class=\"home-hero\"")
                .doesNotContain("class=\"home-explore-section\"")
                .doesNotContain("class=\"home-explore-grid\"")
                .doesNotContain("class=\"home-feature-card");
    }

    @Test
    @DisplayName("home.html sử dụng đúng các tuyến đường canonical, liên kết lọc Wiki hợp lệ, footer theo trạng thái đăng nhập và không có liên kết prototype")
    void homeTemplateUsesCanonicalRoutesAndNoPrototypeOrAdminDependencies() throws Exception {
        String home = read("src/main/resources/templates/home.html");

        // Primary canonical product gateways
        assertThat(home)
                .contains("th:href=\"@{/novel}\"")
                .contains("th:href=\"@{/screen}\"")
                .contains("th:href=\"@{/wiki}\"")
                .contains("th:href=\"@{/community}\"")
                .contains("th:href=\"@{/search}\"");

        // Verified Wiki filter deep links (ArticleTypePathMapper slugs)
        assertThat(home)
                .contains("th:href=\"@{/wiki(type='character')}\"")
                .contains("th:href=\"@{/wiki(type='realm')}\"")
                .contains("th:href=\"@{/wiki(type='faction')}\"")
                .contains("th:href=\"@{/wiki(type='location')}\"")
                .contains("th:href=\"@{/wiki(type='timeline-event')}\"");

        // Auth-aware footer links
        assertThat(home)
                .contains("sec:authorize=\"isAnonymous()\"")
                .contains("th:href=\"@{/login}\"")
                .contains("th:href=\"@{/register}\"")
                .contains("sec:authorize=\"isAuthenticated()\"")
                .contains("th:href=\"@{/profile}\"");

        // Zero obsolete Wiki EVENT slug, zero unimplemented routes, zero prototype artifacts
        assertThat(home)
                .doesNotContain("type=EVENT")
                .doesNotContain("type='EVENT'")
                .doesNotContain("type=TIMELINE_EVENT")
                .doesNotContain("?preview=")
                .doesNotContain("data-proto-route")
                .doesNotContain("/credits")
                .doesNotContain("/guidelines")
                .doesNotContain("/forum")
                .doesNotContain("/multimedia");

        // Zero pending-rights static binaries, prototype hooks, or unescaped Thymeleaf injection
        assertThat(home)
                .doesNotContain("assets/images/")
                .doesNotContain("assets/video/")
                .doesNotContain("kl-js-enhanced")
                .doesNotContain("com.universe.homepage")
                .doesNotContain("th:utext")
                .contains("homepage.hero()")
                .contains("homepage.novel()")
                .contains("homepage.screen()")
                .contains("homepage.wiki()")
                .contains("homepage.community()")
                .contains("homepage.footer()")
                .contains("isAdminPreview");

        // HOME06B.2 modular script contracts: bootstrap scripts deferred, heavy engines loaded conditionally via data-script-*
        assertThat(home)
                .contains("data-script-desktop=@{/js/home/home-desktop-fullpage.js}")
                .contains("data-script-mobile=@{/js/home/home-mobile-cinema.js}")
                .contains("data-script-webgl=@{/js/home/home-webgl-ink-seam.js}")
                .contains("th:src=\"@{/js/home/home-media-policy.js}\" defer")
                .contains("th:src=\"@{/js/home/home-content-position.js}\" defer")
                .contains("th:src=\"@{/js/home/home-responsive-coordinator.js}\" defer")
                .doesNotContain("th:src=\"@{/js/home/home-desktop-fullpage.js}\"")
                .doesNotContain("th:src=\"@{/js/home/home-mobile-cinema.js}\"")
                .doesNotContain("th:src=\"@{/js/home/home-webgl-ink-seam.js}\"");
    }

    @Test
    @DisplayName("Các module JavaScript trang chủ (HOME06B.2 + P3) tồn tại đầy đủ và tuân thủ tách biệt theme/navbar")
    void homeJsModulesExistAndRespectStage04Authorities() throws Exception {
        List<String> modules = List.of(
                "src/main/resources/static/js/home/home-media-policy.js",
                "src/main/resources/static/js/home/home-content-position.js",
                "src/main/resources/static/js/home/home-text-motion.js",
                "src/main/resources/static/js/home/home-responsive-coordinator.js",
                "src/main/resources/static/js/home/home-desktop-fullpage.js",
                "src/main/resources/static/js/home/home-mobile-cinema.js",
                "src/main/resources/static/js/home/home-webgl-ink-seam.js"
        );

        for (String mod : modules) {
            String js = read(mod);
            assertThat(js)
                    .as("Module %s must not duplicate prototype theme storage or ?forceMode/?scroll debug hijacks", mod)
                    .doesNotContain("kl_home02c_theme")
                    .doesNotContain("forceMode")
                    .doesNotContain("soft-snap");
        }
    }

    @Test
    @DisplayName("home-cinema.css định nghĩa phong cách giới hạn phạm vi trang chủ, tiện ích navbar thay thế, focal framing và progressive enhancement an toàn")
    void homeCinemaCssDefinesScopedHomepageCompositionAndHooks() throws Exception {
        String css = read("src/main/resources/static/css/home-cinema.css");

        // Homepage scoping & narrow Bootstrap utility replacements for navbar
        assertThat(css)
                .contains("html.kl-home-page")
                .contains("body.kl-home-body")
                .contains("body.kl-home-body .visually-hidden")
                .contains("body.kl-home-body .kl-navbar form.m-0");

        // Six scenes, independent artwork framing, and future content positioning hooks
        assertThat(css)
                .contains(".kl-scene--hero")
                .contains(".kl-scene--novel")
                .contains(".kl-scene--screen")
                .contains(".kl-scene--wiki")
                .contains(".kl-scene--community")
                .contains(".kl-scene--footer")
                .contains("--kl-focal-desktop")
                .contains("--kl-focal-mobile")
                .contains(".kl-hero-cue-wrap")
                .contains(".kl-scene--custom-pos-desktop")
                .contains(".kl-scene--custom-pos-mobile")
                .contains("@media (min-width: 900px)")
                .contains("@media (max-width: 359.98px)")
                .contains("@media (prefers-reduced-motion: reduce)");

        // No external URLs or duplicate font declarations
        assertThat(css)
                .doesNotContain("@font-face")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .doesNotContain("--kl-shell-");
    }

    private String read(String relativePath) throws Exception {
        return Files.readString(Path.of(relativePath), StandardCharsets.UTF_8);
    }

    private int countOccurrences(String text, String target) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(target, idx)) != -1) {
            count++;
            idx += target.length();
        }
        return count;
    }
}
