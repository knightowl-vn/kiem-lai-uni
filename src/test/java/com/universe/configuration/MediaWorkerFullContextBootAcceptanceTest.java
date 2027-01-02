package com.universe.configuration;

import com.universe.KiemLaiApplication;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.LocalFirstVideoSourceResolver;
import com.universe.media.infrastructure.hls.MediaWorkerNodeHeartbeatService;
import com.universe.media.infrastructure.hls.WorkerSourceIntakeProcessor;
import com.universe.media.infrastructure.hls.WorkerTusUploadController;
import com.universe.media.infrastructure.hls.WorkerTusUploadStorageService;
import com.universe.screen.infrastructure.media.ScreenSourceIntakeConsumerBindingAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.repository.Repository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Full Spring Boot 4.2.1 context-wiring acceptance test for {@code MEDIA_WORKER} role isolation (DEF-12).
 *
 * <p>Boots {@link KiemLaiApplication} with {@code media-worker} profile and {@code MediaWorkerTypeExcludeInitializer},
 * verifying that:
 * <ul>
 *   <li>Zero missing-bean wiring regressions occur across Media + Screen Worker callbacks;</li>
 *   <li>JPA repository count drops from 76 monolith repositories to strictly the Worker-scoped set (<= 17);</li>
 *   <li>Zero Web/Auth/SMTP/Homepage/Novel/Narration/Wiki/Community/Interaction beans are instantiated.</li>
 * </ul>
 */
@SpringBootTest(
        classes = {KiemLaiApplication.class, MediaWorkerFullContextBootAcceptanceTest.OfflineMysqlDataSourceConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK
)
@ActiveProfiles("media-worker")
@TestPropertySource(properties = {
        "kiemlai.runtime.role=MEDIA_WORKER",
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/kiemlai_test",
        "spring.datasource.username=test_worker",
        "spring.datasource.password=test_worker_pass",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
        "spring.jpa.open-in-view=false",
        "media.worker.id=worker-ctx-test-01",
        "media.worker.storage-root-id=worker-ctx-test-sources",
        "media.worker.heartbeat.enabled=false",
        "media.worker.intake.enabled=false",
        "media.worker.upload.enabled=true",
        "media.worker.upload.signing-secret=KiemLaiWorkerContextBootTestSecretKey0123456789",
        "media.worker.upload.public-base-url=https://media.kiemlaiuni.com",
        "media.worker.upload.incoming-root-dir=${java.io.tmpdir}/kl-worker-ctx-incoming",
        "media.hls.packaging.enabled=true",
        "media.hls.worker.enabled=true",
        "media.hls.worker.schedule.enabled=false",
        "media.hls.packaging.scratch-dir=${java.io.tmpdir}/kl-worker-ctx-scratch",
        "media.hls.local-first.allowed-root-dir=${java.io.tmpdir}",
        "media.storage.r2-hls-public.endpoint=https://r2-pub.test.invalid",
        "media.storage.r2-hls-public.bucket=hls-public-test",
        "media.storage.r2-hls-public.access-key-id=ak-pub-test",
        "media.storage.r2-hls-public.secret-access-key=sk-pub-test",
        "media.storage.r2-hls-public.cdn-base-url=https://cdn.test.invalid",
        "media.storage.r2-hls-private.endpoint=https://r2-priv.test.invalid",
        "media.storage.r2-hls-private.bucket=hls-private-test",
        "media.storage.r2-hls-private.access-key-id=ak-priv-test",
        "media.storage.r2-hls-private.secret-access-key=sk-priv-test"
})
@DisplayName("DEF-12 Full MEDIA_WORKER Spring Boot 4.2.1 Context Isolation & Wiring Acceptance")
class MediaWorkerFullContextBootAcceptanceTest {

    @TestConfiguration
    static class OfflineMysqlDataSourceConfig {
        @Bean
        @Primary
        DataSource dataSource() throws Exception {
            DataSource ds = mock(DataSource.class);
            Connection conn = mock(Connection.class);
            DatabaseMetaData meta = mock(DatabaseMetaData.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(meta);
            when(meta.getDatabaseProductName()).thenReturn("MySQL");
            when(meta.getDatabaseMajorVersion()).thenReturn(8);
            when(meta.getDatabaseMinorVersion()).thenReturn(0);
            when(meta.getURL()).thenReturn("jdbc:mysql://127.0.0.1:3306/kiemlai_test");
            return ds;
        }
    }

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("Boots cleanly with <= 17 JPA repositories and zero Web/Auth/SMTP/Novel/Homepage beans")
    void bootsWithScopedRepositoriesAndZeroWebAuthSmtpNovelBeans() throws Exception {
        // 1. Required Worker beans are all present and wired
        assertThat(context.getBean(WorkerTusUploadController.class)).isNotNull();
        assertThat(context.getBean(WorkerTusUploadStorageService.class)).isNotNull();
        assertThat(context.getBean(ScreenSourceIntakeConsumerBindingAdapter.class)).isNotNull();
        assertThat(context.getBean(MediaWorkerSecurityConfig.class)).isNotNull();
        assertThat(context.getBean(LocalFirstVideoSourceResolver.class)).isNotNull();
        assertThat(context.getBean(FfprobeMediaSourceProbe.class)).isNotNull();
        assertThat(context.getBean(MediaHlsLocalFirstContractService.class)).isNotNull();
        // Verify intake & heartbeat components are NOT excluded by MediaWorkerTypeExcludeFilter
        // (they are merely toggled off via media.worker.{intake,heartbeat}.enabled=false in this offline-DB test)
        MediaWorkerTypeExcludeFilter excludeFilter = context.getBean(MediaWorkerTypeExcludeFilter.class);
        var mrf = new org.springframework.core.type.classreading.CachingMetadataReaderFactory();
        assertThat(excludeFilter.match(mrf.getMetadataReader(WorkerSourceIntakeProcessor.class.getName()), mrf)).isFalse();
        assertThat(excludeFilter.match(mrf.getMetadataReader(MediaWorkerNodeHeartbeatService.class.getName()), mrf)).isFalse();

        // 2. JPA repositories strictly reduced from 76 -> <= 17
        @SuppressWarnings("rawtypes")
        Map<String, Repository> repos = context.getBeansOfType(Repository.class);
        System.out.println("MEDIA_WORKER_JPA_REPOSITORY_COUNT=" + repos.size());
        System.out.println("MEDIA_WORKER_JPA_REPOSITORIES=" + repos.keySet());
        assertThat(repos.size())
                .as("MEDIA_WORKER must discover strictly the scoped Worker JPA repositories, not 76 monolith repos")
                .isBetween(15, 17);

        // 3. Zero forbidden Web / Auth / SMTP / Homepage / Novel / Wiki / Community / Interaction beans
        List<String> forbiddenPrefixes = List.of(
                "com.universe.admin.",
                "com.universe.community.",
                "com.universe.homepage.",
                "com.universe.identity.",
                "com.universe.interaction.",
                "com.universe.notification.",
                "com.universe.novel.",
                "com.universe.search.",
                "com.universe.wiki.",
                "com.universe.screen.entry.",
                "com.universe.media.entry."
        );
        List<String> leakedBeans = java.util.Arrays.stream(context.getBeanDefinitionNames())
                .map(name -> {
                    Class<?> type = context.getType(name);
                    return type != null ? name + " -> " + type.getName() : null;
                })
                .filter(s -> s != null && forbiddenPrefixes.stream().anyMatch(s::contains))
                .toList();

        assertThat(leakedBeans)
                .as("No non-Worker monolith module beans may initialize inside MEDIA_WORKER")
                .isEmpty();

        assertThat(context.containsBean("securityBeanConfig")).isFalse();
        assertThat(context.containsBean("databaseUserDetailsService")).isFalse();
        assertThat(context.containsBean("passwordResetMailHealthGate")).isFalse();
    }
}
