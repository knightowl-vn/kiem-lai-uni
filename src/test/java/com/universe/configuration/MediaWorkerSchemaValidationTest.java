package com.universe.configuration;

import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.GetActivePublishedHomepageSnapshotUseCase;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import org.hibernate.cfg.SchemaToolingSettings;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * LIVE-WORKER-BOOT-FIX01 focused contract tests verifying that dedicated MEDIA_WORKER
 * keeps Hibernate schema validation enabled while scoping validation strictly to the
 * 17 least-privilege Worker tables.
 */
class MediaWorkerSchemaValidationTest {

    @Test
    void workerSchemaFilterMatchesExact17RuntimeTablesInLeastPrivilegeSqlTemplate() throws Exception {
        Path sqlTemplate = Path.of("deploy", "media-worker", "aiven-worker-least-privilege.sql.example");
        String sql = Files.readString(sqlTemplate, StandardCharsets.UTF_8);

        Set<String> grantedRuntimeTables = new LinkedHashSet<>();
        Matcher m = Pattern.compile("ON\\s+`<SCHEMA>`\\.`([a-z0-9_]+)`", Pattern.CASE_INSENSITIVE).matcher(sql);
        while (m.find()) {
            String tbl = m.group(1).toLowerCase();
            if (!"flyway_schema_history".equals(tbl)) {
                grantedRuntimeTables.add(tbl);
            }
        }

        assertThat(grantedRuntimeTables).hasSize(17);
        assertThat(MediaWorkerSchemaFilterProvider.requiredWorkerTables())
                .containsExactlyInAnyOrderElementsOf(grantedRuntimeTables);
    }

    @Test
    void workerSchemaFilterIncludesRequiredWorkerTablesAndExcludesNonWorkerTables() {
        SchemaFilter validateFilter = new MediaWorkerSchemaFilterProvider().getValidateFilter();
        assertThat(validateFilter.includeNamespace(null)).isTrue();
        assertThat(validateFilter.includeSequence(null)).isFalse();

        for (String workerTable : MediaWorkerSchemaFilterProvider.requiredWorkerTables()) {
            Table t = new Table("orm", workerTable);
            assertThat(validateFilter.includeTable(t))
                    .as("Worker table %s must be validated", workerTable)
                    .isTrue();
        }

        for (String nonWorkerTable : Set.of(
                "community_post_creation_events",
                "community_posts",
                "identity_users",
                "homepage_config_state",
                "wiki_articles",
                "novel_chapters",
                "media_image_variants",
                "screen_franchises",
                "screen_entry_characters"
        )) {
            Table t = new Table("orm", nonWorkerTable);
            assertThat(validateFilter.includeTable(t))
                    .as("Non-Worker table %s must not block least-privilege Worker startup", nonWorkerTable)
                    .isFalse();
        }
    }

    @Test
    void roleConditionAndPropertiesKeepFullValidationForWebAndScopedValidationForWorker() throws Exception {
        MediaWorkerRoleCondition cond = new MediaWorkerRoleCondition();
        AnnotatedTypeMetadata meta = mock(AnnotatedTypeMetadata.class);

        ConditionContext workerCtx = mock(ConditionContext.class);
        when(workerCtx.getEnvironment()).thenReturn(new MockEnvironment().withProperty("kiemlai.runtime.role", "MEDIA_WORKER"));
        assertThat(cond.matches(workerCtx, meta)).isTrue();

        ConditionContext webOnlyCtx = mock(ConditionContext.class);
        when(webOnlyCtx.getEnvironment()).thenReturn(new MockEnvironment().withProperty("kiemlai.runtime.role", "WEB_ONLY"));
        assertThat(cond.matches(webOnlyCtx, meta)).isFalse();

        ConditionContext integratedCtx = mock(ConditionContext.class);
        when(integratedCtx.getEnvironment()).thenReturn(new MockEnvironment().withProperty("kiemlai.runtime.role", "LOCAL_DEV_INTEGRATED"));
        assertThat(cond.matches(integratedCtx, meta)).isFalse();

        Map<String, Object> hibProps = new HashMap<>();
        new MediaWorkerSchemaValidationConfig().mediaWorkerSchemaFilterPropertiesCustomizer().customize(hibProps);
        assertThat(hibProps.get(SchemaToolingSettings.HBM2DDL_FILTER_PROVIDER))
                .isEqualTo(MediaWorkerSchemaFilterProvider.class.getName());

        Properties workerProfile = new Properties();
        try (var in = new ClassPathResource("application-media-worker.properties").getInputStream()) {
            workerProfile.load(in);
        }
        assertThat(workerProfile.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(workerProfile.getProperty("spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider"))
                .isEqualTo(MediaWorkerSchemaFilterProvider.class.getName());
        assertThat(workerProfile.getProperty("homepage.cache.startup-hydration.enabled")).isEqualTo("false");

        Properties webOnlyProfile = new Properties();
        try (var in = new ClassPathResource("application-web-only.properties").getInputStream()) {
            webOnlyProfile.load(in);
        }
        assertThat(webOnlyProfile.getProperty("spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider")).isNull();
    }

    @Test
    void homepageStartupHydrationSkipsDatabaseReadWhenDisabledForWorker() {
        PublicHomepageSnapshotCachePort cachePort = mock(PublicHomepageSnapshotCachePort.class);
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        GetActivePublishedHomepageSnapshotUseCase uc =
                new GetActivePublishedHomepageSnapshotUseCase(cachePort, loader, false);

        uc.hydrateOnStartup();
        verifyNoInteractions(cachePort, loader);
    }
}
