package com.universe.shared.designsystem;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DesignSystemFoundationContractTest {

    private static final Path STATIC_CSS_DIR = Path.of("src/main/resources/static/css");
    private static final Path STATIC_JS_DIR = Path.of("src/main/resources/static/js");
    private static final Path STATIC_FONTS_DIR = Path.of("src/main/resources/static/fonts");
    private static final Path TEMPLATES_DIR = Path.of("src/main/resources/templates");
    private static final Path TOKENS_CSS = STATIC_CSS_DIR.resolve("kl-ds-tokens.css");
    private static final Path FONTS_CSS = STATIC_CSS_DIR.resolve("kl-ds-fonts.css");
    private static final Path FOUNDATION_CSS = STATIC_CSS_DIR.resolve("kl-ds-foundation.css");
    private static final Path COMPONENTS_CSS = STATIC_CSS_DIR.resolve("kl-ds-components.css");

    private static final Pattern COMMENT_PATTERN = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern RULE_BLOCK_PATTERN = Pattern.compile("([^{}]+)\\{([^{}]*)\\}");
    private static final Pattern DECL_PATTERN = Pattern.compile("([a-zA-Z0-9_-]+)\\s*:\\s*([^;]+);");
    private static final Pattern VAR_REF_PATTERN = Pattern.compile("var\\(\\s*(--kl-[a-zA-Z0-9_-]+)");
    private static final Pattern FONT_FACE_PATTERN = Pattern.compile("@font-face\\s*\\{([^}]*)\\}");
    private static final Pattern URL_PATTERN = Pattern.compile("url\\(['\"]?([^'\")]+)['\"]?\\)");

    @Test
    @DisplayName("kl-ds-tokens.css has balanced syntax, all var(--kl-*) references resolve, and zero circular aliases exist")
    void tokenStylesheetHasValidSyntaxAndNoUnresolvedOrCircularReferences() throws Exception {
        String raw = read(TOKENS_CSS);
        String css = stripComments(raw);

        assertBalancedBraces(css);

        List<CssRule> rules = parseRules(css);
        assertThat(rules).isNotEmpty();

        Set<String> declaredTokens = new HashSet<>();
        Map<String, Set<String>> aliasGraph = new HashMap<>();

        for (CssRule rule : rules) {
            for (Map.Entry<String, String> decl : rule.declarations().entrySet()) {
                String prop = decl.getKey();
                String val = decl.getValue();
                if (prop.startsWith("--kl-")) {
                    declaredTokens.add(prop);
                    Matcher refMatcher = VAR_REF_PATTERN.matcher(val);
                    while (refMatcher.find()) {
                        String target = refMatcher.group(1);
                        aliasGraph.computeIfAbsent(prop, k -> new HashSet<>()).add(target);
                    }
                }
            }
        }

        // Every referenced --kl-* custom property must be defined
        Set<String> unresolved = new HashSet<>();
        for (Set<String> targets : aliasGraph.values()) {
            for (String target : targets) {
                if (!declaredTokens.contains(target)) {
                    unresolved.add(target);
                }
            }
        }
        assertThat(unresolved)
                .as("All var(--kl-*) references in kl-ds-tokens.css must resolve to declared tokens")
                .isEmpty();

        // Cycle detection via 3-color DFS (0=unvisited, 1=visiting, 2=visited)
        Map<String, Integer> state = new HashMap<>();
        List<String> cycles = new ArrayList<>();
        for (String node : declaredTokens) {
            if (state.getOrDefault(node, 0) == 0) {
                detectCycle(node, aliasGraph, state, new ArrayDeque<>(), cycles);
            }
        }
        assertThat(cycles)
                .as("kl-ds-tokens.css must contain zero circular token aliases")
                .isEmpty();
    }

    @Test
    @DisplayName("kl-ds-tokens.css contains pure CSS custom properties only, with zero global resets or color-scheme activation")
    void tokenStylesheetContainsPureCustomPropertiesWithoutGlobalPresentationResets() throws Exception {
        String css = stripComments(read(TOKENS_CSS));

        assertThat(css)
                .doesNotContain("@import")
                .doesNotContain("@media")
                .doesNotContain("color-scheme")
                .doesNotContain(":focus-visible")
                .doesNotContain("::selection")
                .doesNotContain(".sr-only")
                .doesNotContain(".kl-skip-link")
                .doesNotContain("!important");

        List<CssRule> rules = parseRules(css);
        for (CssRule rule : rules) {
            for (String selectorPart : rule.selector().split(",")) {
                String trimmed = selectorPart.trim();
                boolean allowedScope = trimmed.equals(":root")
                        || trimmed.matches("html\\[data-theme=\"(light|dark)\"\\]")
                        || trimmed.matches("html\\[data-module=\"[a-z]+\"\\]")
                        || trimmed.matches("html\\[data-module=\"[a-z]+\"\\]\\[data-theme=\"(light|dark)\"\\]")
                        || trimmed.matches("html\\[data-theme=\"(light|dark)\"\\]\\s+\\[data-module=\"[a-z]+\"\\]")
                        || trimmed.matches("\\[data-module=\"[a-z]+\"\\]");
                assertThat(allowedScope)
                        .as("Unexpected non-scope selector in kl-ds-tokens.css: '%s'", trimmed)
                        .isTrue();
            }

            assertThat(rule.declarations()).isNotEmpty();
            for (String property : rule.declarations().keySet()) {
                assertThat(property)
                        .as("Only --kl-* custom properties are allowed in kl-ds-tokens.css, found '%s' in '%s'", property, rule.selector())
                        .startsWith("--kl-");
            }
        }
    }

    @Test
    @DisplayName("kl-ds-tokens.css defines Light/Dark global semantics, isolated Global Shell, disabled opacity, and typography stacks")
    void tokenStylesheetDefinesRequiredGlobalLightDarkShellAndDisabledTokens() throws Exception {
        String css = stripComments(read(TOKENS_CSS));
        List<CssRule> rules = parseRules(css);

        CssRule rootPrimitives = findRuleByExactSelector(rules, ":root");
        CssRule globalLight = findRuleByExactSelector(rules, ":root, html[data-theme=\"light\"]");
        CssRule globalDark = findRuleByExactSelector(rules, "html[data-theme=\"dark\"]");

        // Typography family stacks
        assertThat(rootPrimitives.declarations().get("--kl-font-ui")).contains("'Be Vietnam Pro'");
        assertThat(rootPrimitives.declarations().get("--kl-font-editorial")).contains("'Source Serif 4'");
        assertThat(rootPrimitives.declarations().get("--kl-font-mono")).isNotBlank();
        assertThat(rootPrimitives.declarations().get("--kl-sidebar-admin-w")).isEqualTo("248px");
        assertThat(rootPrimitives.declarations().get("--kl-sidebar-admin-compact-w")).isEqualTo("72px");

        // Required global semantic + shell + interaction tokens in both Light and Dark
        List<String> requiredGlobal = List.of(
                "--kl-bg-page", "--kl-bg-surface", "--kl-bg-surface-alt", "--kl-bg-elevated",
                "--kl-fg-primary", "--kl-fg-secondary", "--kl-fg-muted",
                "--kl-border", "--kl-border-strong",
                "--kl-accent", "--kl-accent-hover", "--kl-accent-active", "--kl-accent-fg", "--kl-accent-subtle",
                "--kl-focus", "--kl-focus-ring", "--kl-selection-bg", "--kl-selection-fg",
                "--kl-disabled-opacity",
                "--kl-success-fg", "--kl-success-bg", "--kl-success-border",
                "--kl-warning-fg", "--kl-warning-bg", "--kl-warning-border",
                "--kl-danger-fg", "--kl-danger-bg", "--kl-danger-border",
                "--kl-info-fg", "--kl-info-bg", "--kl-info-border",
                "--kl-shell-bg", "--kl-shell-border", "--kl-shell-border-strong",
                "--kl-shell-control-bg", "--kl-shell-text", "--kl-shell-text-muted",
                "--kl-shell-hover-bg", "--kl-shell-brand-bg", "--kl-shell-brand-fg",
                "--kl-interaction-accent", "--kl-interaction-accent-hover", "--kl-interaction-accent-fg",
                "--kl-interaction-accent-subtle", "--kl-interaction-focus-ring", "--kl-interaction-highlight-border"
        );
        for (String token : requiredGlobal) {
            assertThat(globalLight.declarations()).as("Global Light missing %s", token).containsKey(token);
            assertThat(globalDark.declarations()).as("Global Dark missing %s", token).containsKey(token);
        }

        // Canonical disabled opacity tokens
        assertThat(globalLight.declarations().get("--kl-disabled-opacity")).isEqualTo("0.48");
        assertThat(globalDark.declarations().get("--kl-disabled-opacity")).isEqualTo("0.45");
    }

    @Test
    @DisplayName("All 5 module scopes preserve accepted palettes (including Admin Royal Violet), isolate Global Shell, and map Interaction Context")
    void moduleScopesPreserveAcceptedPalettesAndNeverOverrideGlobalShell() throws Exception {
        String css = stripComments(read(TOKENS_CSS));
        List<CssRule> rules = parseRules(css);

        CssRule primitives = findRuleByExactSelector(rules, ":root");

        // Verify canonical identity primitives across all 5 modules
        assertThat(primitives.declarations().get("--kl-color-novel-brown-600")).isEqualToIgnoringCase("#6C584C");
        assertThat(primitives.declarations().get("--kl-color-novel-gold-300")).isEqualToIgnoringCase("#C4A482");
        assertThat(primitives.declarations().get("--kl-color-screen-gold-600")).isEqualToIgnoringCase("#8E6319");
        assertThat(primitives.declarations().get("--kl-color-screen-gold-400")).isEqualToIgnoringCase("#D4A14B");
        assertThat(primitives.declarations().get("--kl-color-screen-obsidian-950")).isEqualToIgnoringCase("#050608");
        assertThat(primitives.declarations().get("--kl-color-wiki-jade-600")).isEqualToIgnoringCase("#456B5B");
        assertThat(primitives.declarations().get("--kl-color-wiki-sage-300")).isEqualToIgnoringCase("#83AB9B");
        assertThat(primitives.declarations().get("--kl-color-ink-850")).isEqualToIgnoringCase("#2A2724");
        assertThat(primitives.declarations().get("--kl-color-gold-300")).isEqualToIgnoringCase("#D6B98C");

        // Admin Direction C — Royal Violet (must NOT revive historical blue #2563EB)
        assertThat(primitives.declarations().get("--kl-color-admin-violet-600")).isEqualToIgnoringCase("#5D4DA8");
        assertThat(primitives.declarations().get("--kl-color-admin-violet-100")).isEqualToIgnoringCase("#EEEAFD");
        assertThat(primitives.declarations().get("--kl-color-admin-violet-300")).isEqualToIgnoringCase("#ABA0F2");
        assertThat(primitives.declarations().get("--kl-color-admin-sidebar-bg-light")).isEqualToIgnoringCase("#17171C");
        assertThat(primitives.declarations().get("--kl-color-admin-sidebar-active-light")).isEqualToIgnoringCase("#302B47");
        assertThat(primitives.declarations().get("--kl-color-admin-sidebar-bg-dark")).isEqualToIgnoringCase("#12131A");
        assertThat(primitives.declarations().get("--kl-color-admin-sidebar-active-dark")).isEqualToIgnoringCase("#2E2849");
        assertThat(css).doesNotContainIgnoringCase("#2563EB");

        // All 5 modules must have Light and Dark rules
        List<String> modules = List.of("novel", "screen", "wiki", "community", "admin");
        for (String mod : modules) {
            CssRule lightRule = findModuleRule(rules, mod, false);
            CssRule darkRule = findModuleRule(rules, mod, true);

            assertThat(lightRule.declarations()).as("Module %s Light must define --kl-accent", mod).containsKey("--kl-accent");
            assertThat(darkRule.declarations()).as("Module %s Dark must define --kl-accent", mod).containsKey("--kl-accent");

            // Shell isolation invariant: ZERO --kl-shell-* declarations in any module scope
            for (String key : lightRule.declarations().keySet()) {
                assertThat(key).as("Module %s Light must never override Global Shell token %s", mod, key)
                        .doesNotStartWith("--kl-shell-");
            }
            for (String key : darkRule.declarations().keySet()) {
                assertThat(key).as("Module %s Dark must never override Global Shell token %s", mod, key)
                        .doesNotStartWith("--kl-shell-");
            }
        }

        // Screen cinema stage & Wiki lore link
        assertThat(findModuleRule(rules, "screen", false).declarations()).containsKey("--kl-screen-cinema-stage");
        assertThat(findModuleRule(rules, "screen", true).declarations()).containsKey("--kl-screen-cinema-stage");
        assertThat(findModuleRule(rules, "wiki", false).declarations()).containsKey("--kl-wiki-link");
        assertThat(findModuleRule(rules, "wiki", true).declarations()).containsKey("--kl-wiki-link");

        // Admin always-dark sidebar tokens
        for (boolean isDark : List.of(false, true)) {
            CssRule adminRule = findModuleRule(rules, "admin", isDark);
            assertThat(adminRule.declarations()).containsKeys(
                    "--kl-admin-sidebar-bg", "--kl-admin-sidebar-border",
                    "--kl-admin-sidebar-text", "--kl-admin-sidebar-text-active",
                    "--kl-admin-sidebar-hover-bg", "--kl-admin-sidebar-active-bg"
            );
        }

        // Public interaction modules must expose --kl-interaction-* tokens in both Light and Dark
        for (String mod : List.of("novel", "screen", "wiki", "community")) {
            for (boolean isDark : List.of(false, true)) {
                CssRule modRule = findModuleRule(rules, mod, isDark);
                assertThat(modRule.declarations()).containsKeys(
                        "--kl-interaction-accent",
                        "--kl-interaction-accent-hover",
                        "--kl-interaction-accent-fg",
                        "--kl-interaction-accent-subtle",
                        "--kl-interaction-focus-ring",
                        "--kl-interaction-highlight-border"
                );
            }
        }
    }

    @Test
    @DisplayName("kl-ds-fonts.css declares valid local unified WOFF2 assets covering all approved weights/styles, swap display, OFL licenses, and zero orphans")
    void fontStylesheetDeclaresValidLocalWoff2AssetsWithVietnameseSubsetsAndNoOrphans() throws Exception {
        String raw = read(FONTS_CSS);
        List<String> fontFaceBodies = extractTopLevelFontFaceBodies(raw);

        String css = stripComments(raw);
        assertThat(css)
                .as("kl-ds-fonts.css must not contain any external font URLs")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .doesNotContain("fonts.googleapis.com")
                .doesNotContain("fonts.gstatic.com");

        List<Map<String, String>> faces = new ArrayList<>();
        Set<Path> referencedFiles = new HashSet<>();
        Set<String> coveredSpecs = new HashSet<>();

        for (String body : fontFaceBodies) {
            Map<String, String> decls = parseDeclarations(body);
            faces.add(decls);

            assertThat(decls.get("font-display")).isEqualTo("swap");
            assertThat(decls.get("src")).contains("format('woff2')");
            assertThat(decls)
                    .as("Unified NFC+NFD WOFF2 faces must not split base vowels and combining marks via unicode-range")
                    .doesNotContainKey("unicode-range");

            Matcher urlMatcher = URL_PATTERN.matcher(decls.get("src"));
            assertThat(urlMatcher.find()).as("Every @font-face must declare a local url(...)").isTrue();
            String relUrl = urlMatcher.group(1);
            assertThat(relUrl).startsWith("../fonts/").endsWith(".woff2");

            Path resolved = STATIC_CSS_DIR.resolve(relUrl).normalize();
            assertThat(Files.exists(resolved))
                    .as("Referenced WOFF2 asset must exist: %s", resolved)
                    .isTrue();

            byte[] bytes = Files.readAllBytes(resolved);
            assertThat(bytes.length).isGreaterThan(1000);
            assertThat(new String(bytes, 0, 4, StandardCharsets.US_ASCII))
                    .as("Asset %s must start with WOFF2 magic bytes 'wOF2'", resolved)
                    .isEqualTo("wOF2");

            assertThat(referencedFiles.add(resolved.toAbsolutePath().normalize()))
                    .as("Duplicate @font-face reference to same WOFF2 asset: %s", resolved)
                    .isTrue();

            String key = decls.get("font-family").replace("'", "") + "|"
                    + decls.get("font-weight") + "|"
                    + decls.get("font-style");
            assertThat(coveredSpecs.add(key))
                    .as("Duplicate @font-face declaration for family/weight/style: %s", key)
                    .isTrue();
        }

        List<String> expectedSpecs = List.of(
                "Be Vietnam Pro|400|normal",
                "Be Vietnam Pro|500|normal",
                "Be Vietnam Pro|600|normal",
                "Be Vietnam Pro|700|normal",
                "Source Serif 4|400|normal",
                "Source Serif 4|400|italic",
                "Source Serif 4|600|normal",
                "Source Serif 4|700|normal"
        );
        assertThat(faces).hasSize(expectedSpecs.size());
        assertThat(coveredSpecs).containsExactlyInAnyOrderElementsOf(expectedSpecs);

        // Zero orphan or superseded .woff2 files in static/fonts
        Set<Path> diskWoff2Files = new HashSet<>();
        try (Stream<Path> walk = Files.walk(STATIC_FONTS_DIR)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".woff2"))
                    .forEach(p -> diskWoff2Files.add(p.toAbsolutePath().normalize()));
        }
        assertThat(diskWoff2Files)
                .as("No orphan or unreferenced .woff2 files may exist under static/fonts/")
                .containsExactlyInAnyOrderElementsOf(referencedFiles);

        // Required SIL OFL-1.1 license files & production asset hygiene (no review-only PROVENANCE.md)
        Path bvpLicense = STATIC_FONTS_DIR.resolve("be-vietnam-pro/OFL.txt");
        Path ss4License = STATIC_FONTS_DIR.resolve("source-serif-4/OFL.txt");
        Path relocatedProvenance = STATIC_FONTS_DIR.resolve("PROVENANCE.md");
        assertThat(read(bvpLicense)).contains("SIL OPEN FONT LICENSE Version 1.1");
        assertThat(read(ss4License)).contains("SIL OPEN FONT LICENSE Version 1.1");
        assertThat(Files.exists(relocatedProvenance))
                .as("Review-only provenance documentation must not reside under static/fonts/")
                .isFalse();
    }

    @Test
    @DisplayName("Font stylesheet parser rejects premature CSS comment termination and stray non-@font-face content")
    void prematureCommentTerminationBeforeFontFaceIsRejected() {
        String malformedCleanup01Css = """
                /**
                 *   - Upstream: Fontsource / Google Fonts (SIL OFL-1.1); see ../fonts/*/OFL.txt.
                 */
                @font-face {
                  font-family: 'Be Vietnam Pro';
                  font-style: normal;
                  font-weight: 400;
                  font-display: swap;
                  src: url('../fonts/be-vietnam-pro/be-vietnam-pro-vietnamese-400-normal.woff2') format('woff2');
                }
                """;

        assertThatThrownBy(() -> extractTopLevelFontFaceBodies(malformedCleanup01Css))
                .isInstanceOf(AssertionError.class);

        String strayQualifiedRuleCss = """
                body { font-family: sans-serif; }
                @font-face {
                  font-family: 'Be Vietnam Pro';
                }
                """;

        assertThatThrownBy(() -> extractTopLevelFontFaceBodies(strayQualifiedRuleCss))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    @DisplayName("Stage04.1C/Stage05 scoped activation: kl-ds-fonts/tokens/foundation load solely via head-theme fragment on 26 integrated templates; Admin/Error stay excluded")
    void controlledTokenIntegrationAndFontInactivityContract() throws Exception {
        Path headThemeFragment = TEMPLATES_DIR.resolve("fragments/head-theme.html");
        String headThemeContent = read(headThemeFragment);

        // Shared pre-paint bootstrap fragment invariants (inspect fragment body excluding xmlns:th)
        int fragStart = headThemeContent.indexOf("<th:block");
        int fragEnd = headThemeContent.indexOf("</th:block>");
        assertThat(fragStart).isGreaterThan(-1);
        assertThat(fragEnd).isGreaterThan(fragStart);
        String fragmentBody = headThemeContent.substring(fragStart, fragEnd);

        assertThat(fragmentBody)
                .contains("th:fragment=\"themeBootstrap\"")
                .contains("kiemlai-theme")
                .contains("dataset.theme")
                .contains("dataset.bsTheme")
                .contains("matchMedia")
                .contains("try{")
                .contains("catch(")
                .contains("@{/css/kl-ds-fonts.css}")
                .contains("@{/css/kl-ds-tokens.css}")
                .contains("@{/css/kl-ds-foundation.css}")
                .contains("@{/css/kl-ds-components.css}")
                .doesNotContain("DOMContentLoaded")
                .doesNotContain("rel=\"preload\"")
                .doesNotContain("http://")
                .doesNotContain("https://");

        // Strict ordering inside shared fragment: inline bootstrap -> fonts -> tokens -> foundation -> components
        int scriptIdx = fragmentBody.indexOf("<script>");
        int fontsIdx = fragmentBody.indexOf("kl-ds-fonts.css");
        int tokensIdx = fragmentBody.indexOf("kl-ds-tokens.css");
        int foundationIdx = fragmentBody.indexOf("kl-ds-foundation.css");
        int componentsIdx = fragmentBody.indexOf("kl-ds-components.css");
        assertThat(scriptIdx).isGreaterThan(-1).isLessThan(fontsIdx);
        assertThat(fontsIdx).isLessThan(tokensIdx);
        assertThat(tokensIdx).isLessThan(foundationIdx);
        assertThat(foundationIdx).isLessThan(componentsIdx);

        Set<String> stage5AuthTemplates = Set.of(
                "identity/login.html",
                "identity/register.html",
                "identity/forgot-password.html",
                "identity/reset-password.html",
                "identity/reset-password-invalid.html"
        );

        Set<String> expectedIntegratedTemplates = Set.of(
                "home.html",
                "identity/profile.html",
                "identity/login.html",
                "identity/register.html",
                "identity/forgot-password.html",
                "identity/reset-password.html",
                "identity/reset-password-invalid.html",
                "interaction/personal/comments.html",
                "search/index.html",
                "community/index.html",
                "community/post.html",
                "community/profile.html",
                "novel/index.html",
                "novel/chapter.html",
                "novel/not-found.html",
                "novel/reader/bookmarks.html",
                "novel/reader/history.html",
                "screen/catalog.html",
                "screen/detail.html",
                "screen/not-found.html",
                "screen/watch.html",
                "wiki/public/index.html",
                "wiki/public/detail.html",
                "wiki/public/contributions.html",
                "wiki/public/saved.html",
                "wiki/public/not-found.html"
        );

        List<Path> templates;
        try (Stream<Path> walk = Files.walk(TEMPLATES_DIR)) {
            templates = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".html"))
                    .toList();
        }
        assertThat(templates).isNotEmpty();

        Set<String> actualIntegrated = new HashSet<>();

        for (Path tpl : templates) {
            String rel = TEMPLATES_DIR.relativize(tpl).toString().replace('\\', '/');
            String content = read(tpl);

            // No template may hardcode WOFF2 font paths directly
            assertThat(content)
                    .as("Template %s must not directly hardcode font binary paths", rel)
                    .doesNotContain("/fonts/be-vietnam-pro")
                    .doesNotContain("/fonts/source-serif-4");

            // Only fragments/head-theme.html may directly link kl-ds-* foundation stylesheets
            if (!rel.equals("fragments/head-theme.html")) {
                assertThat(content)
                        .as("Template %s must not link kl-ds-* outside shared fragments/head-theme.html", rel)
                        .doesNotContain("kl-ds-tokens.css")
                        .doesNotContain("kl-ds-fonts.css")
                        .doesNotContain("kl-ds-foundation.css")
                        .doesNotContain("kl-ds-components.css");
            }

            boolean includesBootstrap = content.contains("fragments/head-theme :: themeBootstrap");
            if (includesBootstrap) {
                actualIntegrated.add(rel);

                int firstIdx = content.indexOf("fragments/head-theme :: themeBootstrap");
                int lastIdx = content.lastIndexOf("fragments/head-theme :: themeBootstrap");
                assertThat(firstIdx)
                        .as("Template %s must include head-theme bootstrap exactly once", rel)
                        .isEqualTo(lastIdx);

                int headStart = content.toLowerCase().indexOf("<head");
                int headEnd = content.toLowerCase().indexOf("</head>");
                assertThat(firstIdx)
                        .as("Template %s must place head-theme bootstrap inside <head>", rel)
                        .isGreaterThan(headStart)
                        .isLessThan(headEnd);

                if (rel.equals("home.html")) {
                    int firstNavbarCss = content.indexOf("css/navbar.css");
                    int firstHomeCinemaCss = content.indexOf("css/home-cinema.css");
                    assertThat(firstIdx)
                            .as("Template %s must place head-theme bootstrap before navbar.css and home-cinema.css", rel)
                            .isLessThan(firstNavbarCss)
                            .isLessThan(firstHomeCinemaCss);
                    assertThat(firstNavbarCss)
                            .as("Template %s must place navbar.css before home-cinema.css", rel)
                            .isLessThan(firstHomeCinemaCss);
                } else if (stage5AuthTemplates.contains(rel)) {
                    int firstAuthCss = content.indexOf("css/identity/auth.css");
                    assertThat(firstIdx)
                            .as("Stage 5 Auth template %s must place head-theme bootstrap before css/identity/auth.css", rel)
                            .isLessThan(firstAuthCss);
                } else {
                    int firstBootstrapCss = content.indexOf("bootstrap@");
                    int firstThemeCss = content.indexOf("css/theme.css");
                    assertThat(firstIdx)
                            .as("Template %s must place head-theme bootstrap before Bootstrap CSS and theme.css", rel)
                            .isLessThan(firstBootstrapCss)
                            .isLessThan(firstThemeCss);
                }
            } else if (rel.startsWith("admin/") || rel.startsWith("error/")) {
                assertThat(content)
                        .as("Excluded template %s must remain outside Stage04.1C/04.2/Stage05 activation", rel)
                        .doesNotContain("fragments/head-theme")
                        .doesNotContain("kl-ds-fonts.css")
                        .doesNotContain("kl-ds-tokens.css")
                        .doesNotContain("kl-ds-foundation.css")
                        .doesNotContain("kl-ds-components.css");
            }
        }

        assertThat(actualIntegrated)
                .as("Exactly the 26 theme-aware public and Stage 5 Auth templates must integrate fragments/head-theme :: themeBootstrap")
                .containsExactlyInAnyOrderElementsOf(expectedIntegratedTemplates);

        List<Path> legacyCssFiles;
        try (Stream<Path> walk = Files.walk(STATIC_CSS_DIR)) {
            legacyCssFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".css"))
                    .filter(p -> !p.getFileName().toString().equals("kl-ds-tokens.css"))
                    .filter(p -> !p.getFileName().toString().equals("kl-ds-fonts.css"))
                    .filter(p -> !p.getFileName().toString().equals("kl-ds-foundation.css"))
                    .filter(p -> !p.getFileName().toString().equals("kl-ds-components.css"))
                    .toList();
        }
        assertThat(legacyCssFiles).isNotEmpty();

        for (Path cssFile : legacyCssFiles) {
            String content = stripComments(read(cssFile));
            assertThat(content)
                    .as("Legacy stylesheet %s must not import kl-ds-* foundation stylesheets", cssFile)
                    .doesNotContain("kl-ds-tokens.css")
                    .doesNotContain("kl-ds-fonts.css")
                    .doesNotContain("kl-ds-foundation.css")
                    .doesNotContain("kl-ds-components.css")
                    .doesNotContain("fonts/be-vietnam-pro")
                    .doesNotContain("fonts/source-serif-4");
        }

        if (Files.exists(STATIC_JS_DIR)) {
            try (Stream<Path> walk = Files.walk(STATIC_JS_DIR)) {
                List<Path> jsFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".js"))
                        .toList();
                for (Path jsFile : jsFiles) {
                    String content = read(jsFile);
                    assertThat(content)
                            .as("JS %s must not dynamically load kl-ds-* stylesheets", jsFile)
                            .doesNotContain("kl-ds-tokens.css")
                            .doesNotContain("kl-ds-fonts.css")
                            .doesNotContain("kl-ds-foundation.css")
                            .doesNotContain("kl-ds-components.css");
                }
            }
        }
    }

    @Test
    @DisplayName("kl-ds-foundation.css activates scoped public typography, color-scheme, accessible focus, safe reduced-motion, and namespaced utilities without breaking specialized fonts")
    void foundationActivationAndAccessibilityContract() throws Exception {
        String css = stripComments(read(FOUNDATION_CSS));

        assertBalancedBraces(css);
        assertThat(css)
                .doesNotContain("!important")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .doesNotContain("--font-mono:")
                .doesNotContain("--reading-scale:")
                .doesNotContain(".visually-hidden")
                .doesNotContain("animation-duration");

        // Scoped public typography activation on html[data-theme]
        assertThat(css)
                .contains("html[data-theme]")
                .contains("--font-ui: var(--kl-font-ui);")
                .contains("--font-reading-serif: var(--kl-font-editorial);")
                .contains("--font-reading-sans: var(--kl-font-ui);")
                .contains("--bs-font-sans-serif: var(--kl-font-ui);")
                .contains("--bs-body-font-family: var(--kl-font-ui);");

        // Scoped color-scheme for light/dark public surfaces
        assertThat(css)
                .contains("html[data-theme=\"light\"]")
                .contains("color-scheme: light;")
                .contains("html[data-theme=\"dark\"]")
                .contains("color-scheme: dark;");

        // Low-specificity :focus-visible, controlled reduced-motion, and namespaced utilities
        assertThat(css)
                .contains(":where(html[data-theme])")
                .contains(":focus-visible")
                .contains("@media (prefers-reduced-motion: reduce)")
                .contains(".kl-sr-only")
                .contains(".kl-skip-link")
                .contains(".kl-skip-link:focus-visible")
                .contains(".kl-focus-ring:focus-visible")
                .contains(".kl-touch-target");

        // Verify isolated Global Shell navbar focus rules preserve high-contrast keyboard focus
        String navbarCss = read(STATIC_CSS_DIR.resolve("navbar.css"));
        assertThat(navbarCss)
                .contains("var(--kl-shell-bg)")
                .contains("var(--kl-shell-border)")
                .contains(".kl-navbar a:focus-visible")
                .contains(".navbar-wiki-search-form:focus-within")
                .contains(".notif-item:focus-visible");

        int searchFocusIdx = navbarCss.indexOf(".navbar-wiki-search-form:focus-within");
        String searchFocusBlock = navbarCss.substring(searchFocusIdx, navbarCss.indexOf('}', searchFocusIdx) + 1);
        assertThat(searchFocusBlock)
                .contains("outline:")
                .contains("var(--kl-focus");

        int notifFocusIdx = navbarCss.indexOf(".notif-item:focus-visible");
        String notifFocusBlock = navbarCss.substring(notifFocusIdx, navbarCss.indexOf('}', notifFocusIdx) + 1);
        assertThat(notifFocusBlock)
                .contains("outline:")
                .contains("var(--kl-focus")
                .contains("outline-offset: -2px")
                .doesNotContain("outline: none")
                .doesNotContain("outline: 0");

        int themeSwitchFocusIdx = navbarCss.indexOf(".theme-switch input:focus-visible + .theme-slider");
        assertThat(themeSwitchFocusIdx).isGreaterThan(-1);
        assertThat(navbarCss.lastIndexOf(".theme-switch input:focus-visible + .theme-slider"))
                .as("theme-switch focus rule must not be duplicated")
                .isEqualTo(themeSwitchFocusIdx);
        String themeSwitchFocusBlock = navbarCss.substring(themeSwitchFocusIdx, navbarCss.indexOf('}', themeSwitchFocusIdx) + 1);
        assertThat(themeSwitchFocusBlock)
                .contains("var(--kl-focus")
                .doesNotContain("rgba(13, 110, 253");
    }

    @Test
    @DisplayName("Stage04.2B kl-ds-components.css defines namespaced shared core component families built strictly on --kl-* tokens without global resets")
    void sharedCoreComponentKitContract() throws Exception {
        String css = stripComments(read(COMPONENTS_CSS));
        assertBalancedBraces(css);
        assertThat(css)
                .doesNotContain("!important")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .contains("var(--kl-accent)")
                .contains("var(--kl-bg-surface)")
                .contains("var(--kl-fg-primary)")
                .contains("var(--kl-border)")
                .contains("var(--kl-focus)")
                .contains("var(--kl-disabled-opacity")
                .contains("@media (prefers-reduced-motion: reduce)");

        // All 15 required shared core component families
        for (String selector : List.of(
                ".kl-btn", ".kl-btn--primary", ".kl-btn--secondary", ".kl-btn--outline", ".kl-btn--ghost", ".kl-btn--danger", ".kl-btn--loading",
                ".kl-icon-btn", ".kl-spinner",
                ".kl-field", ".kl-label", ".kl-helper", ".kl-error-msg", ".kl-input", ".kl-select", ".kl-textarea", ".kl-search-box",
                ".kl-check-row", ".kl-radio-row", ".kl-switch", ".kl-file-zone",
                ".kl-badge", ".kl-badge--success", ".kl-badge--warning", ".kl-badge--danger", ".kl-badge--info", ".kl-chip",
                ".kl-card", ".kl-avatar",
                ".kl-tabs", ".kl-tab", ".kl-segmented",
                ".kl-dropdown", ".kl-menu", ".kl-menu-item", ".kl-popover",
                ".kl-backdrop", ".kl-modal", ".kl-drawer", ".kl-sheet",
                ".kl-alert", ".kl-toast-region", ".kl-toast",
                ".kl-pagination", ".kl-page-btn", ".kl-page-indicator",
                ".kl-skeleton", ".kl-state-box", ".kl-state-box--error",
                ".kl-tooltip-wrap", ".kl-tooltip"
        )) {
            assertThat(css)
                    .as("kl-ds-components.css must define shared primitive selector %s", selector)
                    .contains(selector);
        }

        // Verify all --kl-* variable references inside kl-ds-components.css exist in kl-ds-tokens.css
        String tokensCss = stripComments(read(TOKENS_CSS));
        Set<String> declaredTokens = new HashSet<>();
        for (CssRule rule : parseRules(tokensCss)) {
            for (String prop : rule.declarations().keySet()) {
                if (prop.startsWith("--kl-")) {
                    declaredTokens.add(prop);
                }
            }
        }
        Matcher refMatcher = VAR_REF_PATTERN.matcher(css);
        Set<String> unresolved = new HashSet<>();
        while (refMatcher.find()) {
            String ref = refMatcher.group(1);
            if (!declaredTokens.contains(ref)) {
                unresolved.add(ref);
            }
        }
        assertThat(unresolved)
                .as("Every var(--kl-*) in kl-ds-components.css must resolve against kl-ds-tokens.css")
                .isEmpty();
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String stripComments(String css) {
        return COMMENT_PATTERN.matcher(css).replaceAll("");
    }

    private static List<String> extractTopLevelFontFaceBodies(String rawCss) {
        String css = stripComments(rawCss);
        assertThat(css)
                .as("Font stylesheet must not contain stray or unclosed CSS comment delimiters after stripping comments")
                .doesNotContain("/*")
                .doesNotContain("*/");
        assertBalancedBraces(css);

        List<String> bodies = new ArrayList<>();
        Matcher matcher = FONT_FACE_PATTERN.matcher(css);
        while (matcher.find()) {
            bodies.add(matcher.group(1));
        }

        String remaining = FONT_FACE_PATTERN.matcher(css).replaceAll("").trim();
        assertThat(remaining)
                .as("kl-ds-fonts.css must contain only comments, whitespace, and top-level @font-face blocks")
                .isEmpty();

        return bodies;
    }

    private static void assertBalancedBraces(String css) {
        int depth = 0;
        for (int i = 0; i < css.length(); i++) {
            char c = css.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                assertThat(depth).as("Unexpected closing brace at index %d", i).isGreaterThanOrEqualTo(0);
            }
        }
        assertThat(depth).as("Unclosed brace in stylesheet").isZero();
    }

    private static List<CssRule> parseRules(String css) {
        List<CssRule> rules = new ArrayList<>();
        Matcher matcher = RULE_BLOCK_PATTERN.matcher(css);
        while (matcher.find()) {
            String selector = matcher.group(1).replaceAll("\\s+", " ").trim();
            Map<String, String> decls = parseDeclarations(matcher.group(2));
            rules.add(new CssRule(selector, decls));
        }
        return rules;
    }

    private static Map<String, String> parseDeclarations(String body) {
        Map<String, String> map = new LinkedHashMap<>();
        Matcher matcher = DECL_PATTERN.matcher(body);
        while (matcher.find()) {
            map.put(matcher.group(1).trim(), matcher.group(2).trim());
        }
        return map;
    }

    private static CssRule findRuleByExactSelector(List<CssRule> rules, String expected) {
        return rules.stream()
                .filter(r -> r.selector().equals(expected))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing CSS rule block for selector: " + expected));
    }

    private static CssRule findModuleRule(List<CssRule> rules, String module, boolean dark) {
        String marker = dark
                ? "html[data-module=\"" + module + "\"][data-theme=\"dark\"]"
                : "html[data-module=\"" + module + "\"][data-theme=\"light\"]";
        return rules.stream()
                .filter(r -> r.selector().contains(marker))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing module scope rule containing: " + marker));
    }

    private static void detectCycle(
            String node,
            Map<String, Set<String>> graph,
            Map<String, Integer> state,
            Deque<String> stack,
            List<String> cycles
    ) {
        state.put(node, 1);
        stack.push(node);
        for (String next : graph.getOrDefault(node, Set.of())) {
            int nextState = state.getOrDefault(next, 0);
            if (nextState == 1) {
                cycles.add(node + " -> " + next);
            } else if (nextState == 0) {
                detectCycle(next, graph, state, stack, cycles);
            }
        }
        stack.pop();
        state.put(node, 2);
    }

    private record CssRule(String selector, Map<String, String> declarations) {
    }
}
