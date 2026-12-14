package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real Spring AOP {@code @EnableTransactionManagement} verification for MS08-K3 public Screen
 * character transaction boundaries and Watch-page optional enrichment rollback/commit isolation.
 */
@DisplayName("Public Screen Character Real Spring Transaction & Isolation Tests")
class PublicScreenCharacterTransactionIsolationTest {

    private static final Instant NOW = Instant.parse("2026-12-14T03:00:00Z");

    @Configuration
    @EnableTransactionManagement
    static class TxEnabledConfig {
    }

    record RecordedTx(int txId, boolean readOnly, int isolationLevel, String outcome) {
    }

    static class IsolationTrackingTransactionManager extends AbstractPlatformTransactionManager {

        private final List<RecordedTx> history = new ArrayList<>();
        private int nextTxId = 0;
        private boolean failNextReadOnlyCommit = false;

        static final class FakeTxHandle {
            final int id;
            boolean active;
            boolean rollbackOnly;
            boolean readOnly;
            int isolationLevel;

            FakeTxHandle(int id) {
                this.id = id;
            }
        }

        private final ThreadLocal<FakeTxHandle> currentTx = new ThreadLocal<>();

        @Override
        protected Object doGetTransaction() {
            FakeTxHandle existing = currentTx.get();
            if (existing != null) {
                return existing;
            }
            return new FakeTxHandle(++nextTxId);
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return transaction instanceof FakeTxHandle handle && handle.active;
        }

        @Override
        protected Object doSuspend(Object transaction) {
            FakeTxHandle suspended = currentTx.get();
            currentTx.remove();
            return suspended;
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            if (suspendedResources instanceof FakeTxHandle handle) {
                currentTx.set(handle);
            }
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            FakeTxHandle handle = (FakeTxHandle) transaction;
            handle.active = true;
            handle.readOnly = definition.isReadOnly();
            handle.isolationLevel = definition.getIsolationLevel();
            currentTx.set(handle);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(definition.isReadOnly());
            TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(definition.getIsolationLevel());
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
            FakeTxHandle handle = (FakeTxHandle) status.getTransaction();
            handle.rollbackOnly = true;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            FakeTxHandle handle = (FakeTxHandle) status.getTransaction();
            handle.active = false;
            currentTx.remove();
            if (handle.readOnly && failNextReadOnlyCommit) {
                failNextReadOnlyCommit = false;
                history.add(new RecordedTx(handle.id, handle.readOnly, handle.isolationLevel, "COMMIT_FAILED"));
                throw new TransactionSystemException("Simulated REQUIRES_NEW commit failure");
            }
            history.add(new RecordedTx(handle.id, handle.readOnly, handle.isolationLevel, "COMMIT"));
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            FakeTxHandle handle = (FakeTxHandle) status.getTransaction();
            handle.active = false;
            currentTx.remove();
            history.add(new RecordedTx(handle.id, handle.readOnly, handle.isolationLevel, "ROLLBACK"));
        }

        List<RecordedTx> history() {
            return List.copyOf(history);
        }

        void clearHistory() {
            history.clear();
            failNextReadOnlyCommit = false;
        }

        void failNextReadOnlyCommit() {
            this.failNextReadOnlyCommit = true;
        }
    }

    @Test
    @DisplayName("Proves real Spring AOP proxy closes Screen RO tx before Wiki calls, rejects ambient tx on strict use cases, and isolates Watch optional enrichment failures/rollbacks/commit-errors from outer transactions")
    void shouldEnforceRealSpringTransactionAndWatchFailureIsolation() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryCharacterRepositoryPort charRepo = mock(ScreenEntryCharacterRepositoryPort.class);
        WikiCharacterPublicContract wikiContract = mock(WikiCharacterPublicContract.class);
        IsolationTrackingTransactionManager txManager = new IsolationTrackingTransactionManager();

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiA = UUID.randomUUID();
        UUID assocA = UUID.randomUUID();

        ScreenTitle title = new ScreenTitle(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW, 24
        );
        ScreenEntry entry = new ScreenEntry(
                entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null,
                null, null, 1440L, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW
        );
        ScreenEntryCharacter assoc = ScreenEntryCharacter.create(assocA, entryId, wikiA, 0, NOW);

        when(titleRepo.findPublishedBySlug("kiem-lai-1")).thenReturn(Optional.of(title));
        when(titleRepo.findPublishedById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findPublishedByTitleId(titleId)).thenReturn(List.of(entry));
        when(entryRepo.findPublishedById(entryId)).thenReturn(Optional.of(entry));
        when(charRepo.findByScreenEntryIdIn(List.of(entryId))).thenReturn(List.of(assoc));
        when(charRepo.findByScreenEntryId(entryId)).thenReturn(List.of(assoc));

        AtomicBoolean txActiveDuringWikiCall = new AtomicBoolean(true);
        when(wikiContract.findPublishedCharactersByIds(anyCollection())).thenAnswer(inv -> {
            txActiveDuringWikiCall.set(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of(wikiA, new WikiPublicCharacterSummaryDTO(
                    wikiA, "Trần Bình An", "/wiki/character/tran-binh-an", null, null, null, 50, 50
            ));
        });

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        TxEnabledConfig.class,
                        ScreenWikiCharacterPublicAdapter.class,
                        PublicScreenCharacterSnapshotReader.class,
                        GetPublicScreenTitleCharactersUseCase.class,
                        GetPublicScreenEntryCharactersUseCase.class
                )
                .withBean(PlatformTransactionManager.class, () -> txManager)
                .withBean(ScreenTitleRepositoryPort.class, () -> titleRepo)
                .withBean(ScreenEntryRepositoryPort.class, () -> entryRepo)
                .withBean(ScreenEntryCharacterRepositoryPort.class, () -> charRepo)
                .withBean(WikiCharacterPublicContract.class, () -> wikiContract);

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            GetPublicScreenTitleCharactersUseCase titleUseCase = context.getBean(GetPublicScreenTitleCharactersUseCase.class);
            GetPublicScreenEntryCharactersUseCase entryUseCase = context.getBean(GetPublicScreenEntryCharactersUseCase.class);

            // 1. Title Detail lazy characters closes short RO REPEATABLE_READ tx BEFORE calling Wiki
            txManager.clearHistory();
            txActiveDuringWikiCall.set(true);
            PublicScreenCharacterListDTO titleChars = titleUseCase.execute("kiem-lai-1");
            assertThat(titleChars.items()).hasSize(1);
            assertThat(txActiveDuringWikiCall.get())
                    .as("No Screen DB transaction may remain active during cross-context Wiki summary lookup")
                    .isFalse();
            assertThat(txManager.history()).hasSize(1);
            assertThat(txManager.history().get(0).readOnly()).isTrue();
            assertThat(txManager.history().get(0).isolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");

            // 2. Strict execute() rejects ambient outer transaction via real @Transactional(Propagation.NEVER)
            TransactionTemplate outerTx = new TransactionTemplate(txManager);
            assertThatThrownBy(() -> outerTx.executeWithoutResult(status -> titleUseCase.execute("kiem-lai-1")))
                    .isInstanceOf(IllegalTransactionStateException.class);
            assertThatThrownBy(() -> outerTx.executeWithoutResult(status -> entryUseCase.execute(titleId, entryId)))
                    .isInstanceOf(IllegalTransactionStateException.class);

            // 3. Watch loadForWatchSafely() normal path: closes RO tx BEFORE Wiki lookup
            txManager.clearHistory();
            txActiveDuringWikiCall.set(true);
            PublicScreenCharacterListDTO watchChars = entryUseCase.loadForWatchSafely(titleId, entryId);
            assertThat(watchChars.unavailable()).isFalse();
            assertThat(watchChars.items()).hasSize(1);
            assertThat(txActiveDuringWikiCall.get()).isFalse();
            assertThat(txManager.history()).hasSize(1);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");

            // 4. Real rollback isolation: even if called inside an active outer tx, inner DB RuntimeException
            //    rolls back ONLY the suspended REQUIRES_NEW tx; outer tx stays unpoisoned and COMMITS cleanly!
            txManager.clearHistory();
            doThrow(new RuntimeException("Simulated Screen association read failure"))
                    .when(charRepo).findByScreenEntryId(entryId);
            PublicScreenCharacterListDTO dbFailResult = outerTx.execute(status -> {
                PublicScreenCharacterListDTO res = entryUseCase.loadForWatchSafely(titleId, entryId);
                assertThat(status.isRollbackOnly()).isFalse();
                return res;
            });
            assertThat(dbFailResult).isNotNull();
            assertThat(dbFailResult.unavailable()).isTrue();
            assertThat(txManager.history()).extracting(RecordedTx::outcome)
                    .containsExactly("ROLLBACK", "COMMIT");

            // 5. Real REQUIRES_NEW commit-failure isolation: simulated TransactionSystemException on inner commit
            //    returns unavailable=true while outer tx STILL COMMITS cleanly!
            txManager.clearHistory();
            doReturn(List.of(assoc)).when(charRepo).findByScreenEntryId(entryId);
            txManager.failNextReadOnlyCommit();
            PublicScreenCharacterListDTO commitFailResult = outerTx.execute(status -> {
                PublicScreenCharacterListDTO res = entryUseCase.loadForWatchSafely(titleId, entryId);
                assertThat(status.isRollbackOnly()).isFalse();
                return res;
            });
            assertThat(commitFailResult).isNotNull();
            assertThat(commitFailResult.unavailable()).isTrue();
            assertThat(txManager.history()).extracting(RecordedTx::outcome)
                    .containsExactly("COMMIT_FAILED", "COMMIT");

            // 6. Wiki outage inside outer tx: NOT_SUPPORTED suspends outer tx during Wiki call too,
            //    inner RO tx commits, Wiki fails outside tx, outer tx commits cleanly!
            txManager.clearHistory();
            txActiveDuringWikiCall.set(true);
            when(wikiContract.findPublishedCharactersByIds(anyCollection())).thenAnswer(inv -> {
                txActiveDuringWikiCall.set(TransactionSynchronizationManager.isActualTransactionActive());
                throw new RuntimeException("Simulated Wiki service outage");
            });
            PublicScreenCharacterListDTO wikiFailResult = outerTx.execute(status -> {
                PublicScreenCharacterListDTO res = entryUseCase.loadForWatchSafely(titleId, entryId);
                assertThat(status.isRollbackOnly()).isFalse();
                return res;
            });
            assertThat(wikiFailResult).isNotNull();
            assertThat(wikiFailResult.unavailable()).isTrue();
            assertThat(txActiveDuringWikiCall.get()).isFalse();
            assertThat(txManager.history()).extracting(RecordedTx::outcome)
                    .containsExactly("COMMIT", "COMMIT");
        });
    }
}
