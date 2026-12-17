package com.universe.homepage.application;

import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UpdateHomepageMediaRightsUseCase;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.infrastructure.cache.CaffeinePublicHomepageSnapshotCache;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.when;

/**
 * Real Spring AOP {@code @EnableTransactionManagement} verification for INT-F01 & INT-F03:
 * proves that {@code PublishHomepageDraftUseCase.afterCommit()} invokes the separately proxied
 * {@link HomepagePublishedSnapshotLoader#loadPublishedFromDatabase()} in a fresh
 * {@code PROPAGATION_REQUIRES_NEW} read-only transaction AFTER outer commit, and that rolled-back
 * publish or rights-revocation transactions never invalidate or promote the cache.
 */
@SpringJUnitConfig(HomepageAfterCommitSpringAopTransactionTest.Config.class)
class HomepageAfterCommitSpringAopTransactionTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T03:30:00Z");

    record TxEvent(String phase, int propagation, boolean readOnly) {}

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        final List<TxEvent> events = new ArrayList<>();
        private final ThreadLocal<Boolean> activeTx = ThreadLocal.withInitial(() -> Boolean.FALSE);

        RecordingTransactionManager() {
            setTransactionSynchronization(SYNCHRONIZATION_ALWAYS);
        }

        @Override
        protected Object doGetTransaction() {
            return Boolean.TRUE.equals(activeTx.get()) ? "ACTIVE_TX" : "NEW_TX";
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return "ACTIVE_TX".equals(transaction);
        }

        @Override
        protected Object doSuspend(Object transaction) {
            activeTx.set(Boolean.FALSE);
            return transaction;
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            activeTx.set(Boolean.TRUE);
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            activeTx.set(Boolean.TRUE);
            events.add(new TxEvent("BEGIN", definition.getPropagationBehavior(), definition.isReadOnly()));
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add(new TxEvent("COMMIT", TransactionDefinition.PROPAGATION_REQUIRED, status.isReadOnly()));
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add(new TxEvent("ROLLBACK", TransactionDefinition.PROPAGATION_REQUIRED, status.isReadOnly()));
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            activeTx.set(Boolean.FALSE);
        }

        void clear() {
            events.clear();
            activeTx.set(Boolean.FALSE);
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class Config {
        @Bean RecordingTransactionManager transactionManager() {
            return new RecordingTransactionManager();
        }

        @Bean HomepageConfigurationRepositoryPort repository() {
            return Mockito.mock(HomepageConfigurationRepositoryPort.class);
        }

        @Bean HomepageMediaGatewayPort mediaGateway() {
            return Mockito.mock(HomepageMediaGatewayPort.class);
        }

        @Bean HomepageMediaRightsRepositoryPort rightsRepository() {
            return Mockito.mock(HomepageMediaRightsRepositoryPort.class);
        }

        @Bean PublicHomepageSnapshotCachePort cachePort() {
            return new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        }

        @Bean HomepagePublishedSnapshotLoader snapshotLoader(
                HomepageConfigurationRepositoryPort repository,
                HomepageMediaGatewayPort mediaGateway,
                HomepageMediaRightsRepositoryPort rightsRepository
        ) {
            return new HomepagePublishedSnapshotLoader(repository, mediaGateway, rightsRepository);
        }

        @Bean PublishHomepageDraftUseCase publishUseCase(
                HomepageConfigurationRepositoryPort repository,
                HomepageMediaGatewayPort mediaGateway,
                HomepageMediaRightsRepositoryPort rightsRepository,
                PublicHomepageSnapshotCachePort cachePort,
                HomepagePublishedSnapshotLoader snapshotLoader
        ) {
            IdGeneratorPort ids = UUID::randomUUID;
            ClockPort clock = () -> FIXED_NOW;
            return new PublishHomepageDraftUseCase(repository, mediaGateway, rightsRepository, cachePort, snapshotLoader, ids, clock);
        }

        @Bean UpdateHomepageMediaRightsUseCase rightsUseCase(
                HomepageMediaRightsRepositoryPort rightsRepository,
                PublicHomepageSnapshotCachePort cachePort,
                HomepageMediaGatewayPort mediaGateway
        ) {
            return new UpdateHomepageMediaRightsUseCase(rightsRepository, cachePort, mediaGateway, () -> FIXED_NOW);
        }
    }

    @Autowired private RecordingTransactionManager txManager;
    @Autowired private HomepageConfigurationRepositoryPort repository;
    @Autowired private HomepageMediaGatewayPort mediaGateway;
    @Autowired private HomepageMediaRightsRepositoryPort rightsRepository;
    @Autowired private PublicHomepageSnapshotCachePort cachePort;
    @Autowired private PublishHomepageDraftUseCase publishUseCase;
    @Autowired private UpdateHomepageMediaRightsUseCase rightsUseCase;

    private UUID assetId;
    private UUID versionId;
    private UUID draftId;
    private UUID actorId;
    private HomepageRevision draft;
    private HomepageConfigState state;

    @BeforeEach
    void setUp() {
        Mockito.reset(repository, mediaGateway, rightsRepository);
        txManager.clear();
        cachePort.invalidateIncludingLastKnownGood();

        assetId = UUID.randomUUID();
        versionId = UUID.randomUUID();
        draftId = UUID.randomUUID();
        actorId = UUID.randomUUID();

        HomepageConfigurationPayload payload = payloadWithAsset(assetId, versionId);
        draft = new HomepageRevision(draftId, 0, HomepageRevisionStatus.DRAFT, payload, null, null, FIXED_NOW, actorId, null, null);
        state = new HomepageConfigState("DEFAULT", null, draftId, 1L, FIXED_NOW, actorId);

        HomepageMediaAssetInfo info = new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "art.webp", "image/webp", 50_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/art.webp",
                "https://res.cloudinary.com/demo/image/upload/v1/art.webp",
                false
        );

        when(repository.findState()).thenReturn(Optional.of(state));
        when(repository.findStateForUpdate()).thenReturn(Optional.of(state));
        when(repository.findRevisionById(draftId)).thenReturn(Optional.of(draft));
        when(repository.findMaxRevisionNumber()).thenReturn(0);
        when(mediaGateway.lockAndInspectPinnedRefsInOrder(any())).thenReturn(Map.of(HomepageAssetVersionKey.of(assetId, versionId), info));
        when(mediaGateway.lockAndInspectPinnedKeysInOrder(any())).thenReturn(Map.of(HomepageAssetVersionKey.of(assetId, versionId), info));
        when(mediaGateway.inspectPinnedRefs(any())).thenReturn(Map.of(HomepageAssetVersionKey.of(assetId, versionId), info));
        when(rightsRepository.findRightsByAssetVersionKeys(anyCollection())).thenReturn(
                Map.of(HomepageAssetVersionKey.of(assetId, versionId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED)
        );
    }

    @Test
    @DisplayName("INT-F01: Committed publish triggers AFTER_COMMIT REQUIRES_NEW read-only transaction through Spring proxy")
    void committedPublishOpensFreshRequiresNewReadOnlyTransactionAfterCommit() {
        long genBefore = cachePort.currentGeneration();

        publishUseCase.execute(new PublishHomepageDraftCommand(1L, "Commit test", actorId));

        assertThat(cachePort.currentGeneration()).isEqualTo(genBefore + 1);
        assertThat(txManager.events).containsExactly(
                new TxEvent("BEGIN", TransactionDefinition.PROPAGATION_REQUIRED, false),
                new TxEvent("COMMIT", TransactionDefinition.PROPAGATION_REQUIRED, false),
                new TxEvent("BEGIN", TransactionDefinition.PROPAGATION_REQUIRES_NEW, true),
                new TxEvent("COMMIT", TransactionDefinition.PROPAGATION_REQUIRED, true)
        );
    }

    @Test
    @DisplayName("INT-F01 / INT-F03: Rolled-back publish or rights revocation never runs afterCommit or mutates cache")
    void rolledBackPublishAndRightsRevocationNeverMutateCache() {
        long genBefore = cachePort.currentGeneration();
        TransactionTemplate tt = new TransactionTemplate((PlatformTransactionManager) txManager);

        tt.executeWithoutResult(status -> {
            publishUseCase.execute(new PublishHomepageDraftCommand(1L, "Rollback test", actorId));
            status.setRollbackOnly();
        });

        assertThat(cachePort.currentGeneration()).isEqualTo(genBefore);
        assertThat(txManager.events).containsExactly(
                new TxEvent("BEGIN", TransactionDefinition.PROPAGATION_REQUIRED, false),
                new TxEvent("ROLLBACK", TransactionDefinition.PROPAGATION_REQUIRED, false)
        );

        txManager.clear();
        tt.executeWithoutResult(status -> {
            rightsUseCase.execute(new UpdateHomepageMediaRightsCommand(assetId, versionId, HomepageRightsStatus.REVOKED, "Rollback revoke", actorId));
            status.setRollbackOnly();
        });
        assertThat(cachePort.currentGeneration()).isEqualTo(genBefore);

        // Committed revocation DOES advance generation and clear cache + lastKnownGood AFTER commit
        rightsUseCase.execute(new UpdateHomepageMediaRightsCommand(assetId, versionId, HomepageRightsStatus.REVOKED, "Committed revoke", actorId));
        assertThat(cachePort.currentGeneration()).isEqualTo(genBefore + 1);
    }

    private static HomepageConfigurationPayload payloadWithAsset(UUID assetId, UUID versionId) {
        Map<HomepageSceneKey, HomepageSceneConfig> map = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            map.put(key, new HomepageSceneConfig(
                    key, assetId, versionId, assetId, versionId,
                    false, null, null, false, null, null,
                    d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                    d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                    d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                    null, null
            ));
        }
        return new HomepageConfigurationPayload(2, map);
    }
}
