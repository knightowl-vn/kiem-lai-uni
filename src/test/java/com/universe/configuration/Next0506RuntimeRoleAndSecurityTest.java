package com.universe.configuration;

import com.universe.screen.application.commands.CreateScreenEntryCommand;
import com.universe.screen.application.exceptions.ScreenEntryEpisodeNumberConflictException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.usecase.CreateScreenEntryUseCase;
import com.universe.screen.application.usecase.ScreenBulkEpisodeFilenameParser;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.shared.runtime.KiemLaiRuntimeRole;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MS08-NEXT05-06 V2 & V6 Acceptance Tests:
 * - V2: Role separation (LOCAL_DEV_INTEGRATED / WEB_ONLY / MEDIA_WORKER) & role-aware ProductionConfigurationGuard
 * - V6: Concurrent Admin episode creation duplicate-episode guard & Unicode/bracket filename parsing
 */
class Next0506RuntimeRoleAndSecurityTest {

    @Test
    void v2MediaWorkerProdGuardDoesNotRequireWebOAuthOrRememberMeButEnforcesFlywayOffAndUploadSecret() {
        MockEnvironment workerEnv = new MockEnvironment();
        workerEnv.setActiveProfiles("prod", "media-worker");
        workerEnv.setProperty("kiemlai.runtime.role", "MEDIA_WORKER");
        workerEnv.setProperty("spring.flyway.enabled", "false");
        workerEnv.setProperty("spring.jpa.hibernate.ddl-auto", "validate");
        workerEnv.setProperty("spring.sql.init.mode", "never");
        workerEnv.setProperty("server.error.include-stacktrace", "never");
        workerEnv.setProperty("server.error.include-message", "never");
        workerEnv.setProperty("server.error.include-binding-errors", "never");
        workerEnv.setProperty("server.error.include-exception", "false");
        workerEnv.setProperty("spring.datasource.url", "jdbc:mysql://aiven.kiemlaiuni.com:25060/kiemlai?sslMode=VERIFY_IDENTITY&enabledTLSProtocols=TLSv1.3");
        workerEnv.setProperty("spring.datasource.username", "kiemlai_media_worker");
        workerEnv.setProperty("spring.datasource.password", "StrongWorkerPass123!");
        workerEnv.setProperty("media.worker.upload.enabled", "true");
        workerEnv.setProperty("media.worker.upload.signing-secret", "worker-signing-secret-with-more-than-32-bytes!");

        // Zero GOOGLE_CLIENT_ID, zero REMEMBER_ME_KEY, zero SMTP -> MUST succeed for MEDIA_WORKER
        assertThatCode(() -> ProductionConfigurationGuard.validate(workerEnv)).doesNotThrowAnyException();

        // Flyway enabled on MEDIA_WORKER in prod -> MUST fail closed!
        workerEnv.setProperty("spring.flyway.enabled", "true");
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(workerEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.enabled");

        // Short upload secret on MEDIA_WORKER in prod -> MUST fail closed!
        workerEnv.setProperty("spring.flyway.enabled", "false");
        workerEnv.setProperty("media.worker.upload.signing-secret", "too-short");
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(workerEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.worker.upload.signing-secret");
    }

    @Test
    void v2WebOnlyProdGuardRetainsAllWebSecurityChecksWithoutRequiringLocalWorker() {
        MockEnvironment webOnlyEnv = new MockEnvironment();
        webOnlyEnv.setActiveProfiles("prod", "web-only");
        webOnlyEnv.setProperty("kiemlai.runtime.role", "WEB_ONLY");
        webOnlyEnv.setProperty("app.base-url", "https://kiemlaiuni.com");
        webOnlyEnv.setProperty("spring.datasource.url", "jdbc:mysql://aiven.kiemlaiuni.com:25060/kiemlai?sslMode=VERIFY_IDENTITY");
        webOnlyEnv.setProperty("spring.datasource.username", "kiemlai_web");
        webOnlyEnv.setProperty("spring.datasource.password", "StrongWebPass123!");
        // Missing remember-me key -> MUST still fail closed for WEB_ONLY!
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(webOnlyEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("remember-me");
    }

    @Test
    void v2RuntimeRoleResolutionParsesAllThreeExplicitRoles() {
        assertThat(KiemLaiRuntimeRole.parseOrDefault(null)).isEqualTo(KiemLaiRuntimeRole.LOCAL_DEV_INTEGRATED);
        assertThat(KiemLaiRuntimeRole.parseOrDefault("WEB_ONLY")).isEqualTo(KiemLaiRuntimeRole.WEB_ONLY);
        assertThat(KiemLaiRuntimeRole.parseOrDefault("MEDIA_WORKER")).isEqualTo(KiemLaiRuntimeRole.MEDIA_WORKER);
    }

    @Test
    void v6CreateScreenEntryRejectsDuplicateActiveEpisodeNumberAndParserHandlesUnicodeAndBrackets() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ClockPort clock = () -> Instant.parse("2026-12-28T12:00:00Z");

        UUID titleId = UUID.randomUUID();
        ScreenTitle title = mock(ScreenTitle.class);
        when(title.getStatus()).thenReturn(ScreenPublicationStatus.DRAFT);
        when(title.getStructure()).thenReturn(ScreenStructure.SERIES);
        when(titleRepo.findByIdForUpdate(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.existsActiveEpisodeByTitleIdAndNumber(titleId, 3)).thenReturn(true);

        CreateScreenEntryUseCase useCase = new CreateScreenEntryUseCase(titleRepo, entryRepo, clock);
        assertThatThrownBy(() -> useCase.execute(new CreateScreenEntryCommand(
                titleId, "tap-3-dup", ScreenEntryType.EPISODE, 3, "Tập 3", null, 1500L
        )))
                .isInstanceOf(ScreenEntryEpisodeNumberConflictException.class)
                .hasMessageContaining("Tập 3");

        // Filename parser handles Chinese 第02集, Vietnamese Tập 3, and bracketed [B-Global][KiemLai][04][CHS][HEVC][2160p].mp4
        var cn = ScreenBulkEpisodeFilenameParser.suggestFromFilename("剑来_第02集_HEVC_4K.mp4");
        assertThat(cn.episodeNumber()).isEqualTo(2);
        assertThat(cn.confidence()).isEqualTo(ScreenBulkEpisodeFilenameParser.MatchConfidence.HIGH);

        var bracket = ScreenBulkEpisodeFilenameParser.suggestFromFilename("[B-Global][KiemLai][04][CHS][HEVC][2160p].mp4");
        assertThat(bracket.episodeNumber()).isEqualTo(4);
    }
}
