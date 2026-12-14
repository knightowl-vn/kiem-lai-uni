package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.infrastructure.security.SpringSecurityScreenAdminAuthorizationAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterAdminAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("ScreenEntryCharacter Spring Transaction Proxy & Bean Wiring Tests")
class ScreenEntryCharacterTransactionBoundaryAndWiringTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");

    @Configuration
    @EnableTransactionManagement
    static class TxEnabledConfig {
    }

    record RecordedTx(boolean readOnly, int isolationLevel, int propagationBehavior, String outcome) {
    }

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final List<RecordedTx> history = new ArrayList<>();
        private int activeDepth = 0;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return activeDepth > 0;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            activeDepth++;
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(definition.isReadOnly());
            TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(definition.getIsolationLevel());
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            activeDepth = Math.max(0, activeDepth - 1);
            history.add(new RecordedTx(
                    TransactionSynchronizationManager.isCurrentTransactionReadOnly(),
                    TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() != null
                            ? TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()
                            : TransactionDefinition.ISOLATION_DEFAULT,
                    0,
                    "COMMIT"
            ));
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            activeDepth = Math.max(0, activeDepth - 1);
            history.add(new RecordedTx(
                    TransactionSynchronizationManager.isCurrentTransactionReadOnly(),
                    TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() != null
                            ? TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()
                            : TransactionDefinition.ISOLATION_DEFAULT,
                    0,
                    "ROLLBACK"
            ));
        }

        List<RecordedTx> history() {
            return List.copyOf(history);
        }

        void clearHistory() {
            history.clear();
        }
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Wires all K1C Spring beans, proves zero active tx during cross-context Wiki calls, rejects ambient tx, and rolls back Phase B on conflict")
    @SuppressWarnings("unchecked")
    void shouldEnforceRealSpringProxyBoundariesAndBeanWiring() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryCharacterRepositoryPort charRepo = mock(ScreenEntryCharacterRepositoryPort.class);
        WikiCharacterPublicContract wikiPublicContract = mock(WikiCharacterPublicContract.class);
        WikiCharacterAdminContract wikiAdminContract = mock(WikiCharacterAdminContract.class);
        IdGeneratorPort idGen = mock(IdGeneratorPort.class);
        ClockPort clock = mock(ClockPort.class);
        RecordingTransactionManager txManager = new RecordingTransactionManager();

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiA = UUID.randomUUID();
        UUID assocA = UUID.randomUUID();
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);

        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(charRepo.findCharacterRevision(entryId)).thenReturn(Optional.of(0L));
        when(charRepo.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(0L));
        when(charRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(charRepo.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of());
        when(idGen.generate()).thenReturn(assocA);
        when(clock.now()).thenReturn(T1);
        when(charRepo.saveAll(any())).thenAnswer(inv -> new ArrayList<>((Collection<ScreenEntryCharacter>) inv.getArgument(0)));
        when(charRepo.advanceCharacterRevision(entryId, 0L)).thenReturn(true);

        AtomicBoolean txActiveDuringWikiAdminValidation = new AtomicBoolean(true);
        when(wikiAdminContract.findEligibleCharacterIds(List.of(wikiA))).thenAnswer(inv -> {
            txActiveDuringWikiAdminValidation.set(TransactionSynchronizationManager.isActualTransactionActive());
            return Set.of(wikiA);
        });

        AtomicBoolean txActiveDuringWikiDiagnostics = new AtomicBoolean(true);
        AtomicBoolean txActiveDuringWikiPublicSummary = new AtomicBoolean(true);
        when(wikiAdminContract.findCharacterDiagnosticsByIds(List.of(wikiA))).thenAnswer(inv -> {
            txActiveDuringWikiDiagnostics.set(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of(wikiA, new WikiCharacterAdminDiagnosticDTO(
                    wikiA, WikiCharacterDiagnosticState.ELIGIBLE, "Trần Bình An", "CHARACTER", "PUBLISHED"
            ));
        });
        when(wikiPublicContract.findPublishedCharactersByIds(List.of(wikiA))).thenAnswer(inv -> {
            txActiveDuringWikiPublicSummary.set(TransactionSynchronizationManager.isActualTransactionActive());
            return Map.of(wikiA, new WikiPublicCharacterSummaryDTO(
                    wikiA, "Trần Bình An", "/wiki/character/tran-binh-an", null, null, null, 50, 50
            ));
        });

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        TxEnabledConfig.class,
                        SpringSecurityScreenAdminAuthorizationAdapter.class,
                        ScreenWikiCharacterPublicAdapter.class,
                        ScreenWikiCharacterAdminAdapter.class,
                        ScreenEntryCharacterSnapshotReader.class,
                        ScreenEntryCharacterReplacementTxExecutor.class,
                        SearchScreenAdminWikiCharactersUseCase.class,
                        GetAdminScreenEntryCharactersUseCase.class,
                        ReplaceScreenEntryCharactersUseCase.class
                )
                .withBean(PlatformTransactionManager.class, () -> txManager)
                .withBean(ScreenTitleRepositoryPort.class, () -> titleRepo)
                .withBean(ScreenEntryRepositoryPort.class, () -> entryRepo)
                .withBean(ScreenEntryCharacterRepositoryPort.class, () -> charRepo)
                .withBean(WikiCharacterPublicContract.class, () -> wikiPublicContract)
                .withBean(WikiCharacterAdminContract.class, () -> wikiAdminContract)
                .withBean(IdGeneratorPort.class, () -> idGen)
                .withBean(ClockPort.class, () -> clock);

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ReplaceScreenEntryCharactersUseCase replaceUseCase = context.getBean(ReplaceScreenEntryCharactersUseCase.class);
            GetAdminScreenEntryCharactersUseCase getUseCase = context.getBean(GetAdminScreenEntryCharactersUseCase.class);
            SearchScreenAdminWikiCharactersUseCase searchUseCase = context.getBean(SearchScreenAdminWikiCharactersUseCase.class);

            // 1. Fail-closed auth on all 3 wired use cases when unauthenticated
            SecurityContextHolder.clearContext();
            String token0 = ScreenEntryCharacterStateToken.encode(entryId, 0L);
            assertThatThrownBy(() -> searchUseCase.execute("Trần")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> getUseCase.execute(titleId, entryId)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> replaceUseCase.execute(
                    new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(wikiA))
            )).isInstanceOf(AccessDeniedException.class);

            // Authenticate as ROLE_ADMIN
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_ADMIN"))
            );

            // 2. Ambient transaction rejected by real Spring @Transactional(Propagation.NEVER) proxy!
            txManager.clearHistory();
            TransactionTemplate outerTx = new TransactionTemplate(txManager);
            assertThatThrownBy(() -> outerTx.executeWithoutResult(status -> replaceUseCase.execute(
                    new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(wikiA))
            ))).isInstanceOf(IllegalTransactionStateException.class);

            // 3. Normal two-phase replace: Phase A (RO REPEATABLE_READ commit) -> Wiki (NO active tx!) -> Phase B (RW REPEATABLE_READ commit)
            txManager.clearHistory();
            ReplaceScreenEntryCharactersResultDTO replaced = replaceUseCase.execute(
                    new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(wikiA))
            );
            assertThat(replaced.mutated()).isTrue();
            assertThat(replaced.characterRevision()).isEqualTo(1L);
            assertThat(txActiveDuringWikiAdminValidation.get())
                    .as("No Screen DB transaction may be active during cross-context Wiki eligibility validation")
                    .isFalse();
            assertThat(txManager.history()).hasSize(2);
            assertThat(txManager.history().get(0).readOnly()).isTrue();
            assertThat(txManager.history().get(0).isolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");
            assertThat(txManager.history().get(1).readOnly()).isFalse();
            assertThat(txManager.history().get(1).isolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(txManager.history().get(1).outcome()).isEqualTo("COMMIT");

            // 4. Phase B conflict rolls back Phase B cleanly while Phase A already closed
            txManager.clearHistory();
            when(charRepo.advanceCharacterRevision(entryId, 0L)).thenReturn(false);
            assertThatThrownBy(() -> replaceUseCase.execute(
                    new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(wikiA))
            )).isInstanceOf(ScreenEntryCharacterConflictException.class);
            assertThat(txManager.history()).hasSize(2);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");
            assertThat(txManager.history().get(1).outcome()).isEqualTo("ROLLBACK");

            // 5. GetAdminScreenEntryCharactersUseCase rejects ambient READ_COMMITTED and REPEATABLE_READ transactions
            txManager.clearHistory();
            clearInvocations(wikiAdminContract, wikiPublicContract);
            TransactionTemplate ambientReadCommitted = new TransactionTemplate(txManager);
            ambientReadCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            assertThatThrownBy(() -> ambientReadCommitted.executeWithoutResult(status -> getUseCase.execute(titleId, entryId)))
                    .isInstanceOf(IllegalTransactionStateException.class);

            TransactionTemplate ambientRepeatableRead = new TransactionTemplate(txManager);
            ambientRepeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThatThrownBy(() -> ambientRepeatableRead.executeWithoutResult(status -> getUseCase.execute(titleId, entryId)))
                    .isInstanceOf(IllegalTransactionStateException.class);
            verifyNoInteractions(wikiAdminContract, wikiPublicContract);

            // 6. GetAdminScreenEntryCharactersUseCase empty list opens 1 RO REPEATABLE_READ snapshot tx and makes ZERO Wiki calls
            txManager.clearHistory();
            when(charRepo.findByScreenEntryId(entryId)).thenReturn(List.of());
            AdminScreenEntryCharacterListDTO emptyList = getUseCase.execute(titleId, entryId);
            assertThat(emptyList.items()).isEmpty();
            assertThat(emptyList.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entryId, 0L));
            assertThat(txManager.history()).hasSize(1);
            assertThat(txManager.history().get(0).readOnly()).isTrue();
            assertThat(txManager.history().get(0).isolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");
            verifyNoInteractions(wikiAdminContract, wikiPublicContract);

            // 7. GetAdminScreenEntryCharactersUseCase populated list closes RO REPEATABLE_READ tx BEFORE calling BOTH Wiki ports
            txManager.clearHistory();
            when(charRepo.findByScreenEntryId(entryId)).thenReturn(List.of(
                    ScreenEntryCharacter.create(assocA, entryId, wikiA, 0, T1)
            ));
            AdminScreenEntryCharacterListDTO list = getUseCase.execute(titleId, entryId);
            assertThat(list.items()).hasSize(1);
            assertThat(txActiveDuringWikiDiagnostics.get()).isFalse();
            assertThat(txActiveDuringWikiPublicSummary.get()).isFalse();
            assertThat(txManager.history()).hasSize(1);
            assertThat(txManager.history().get(0).readOnly()).isTrue();
            assertThat(txManager.history().get(0).isolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(txManager.history().get(0).outcome()).isEqualTo("COMMIT");

            // 8. ROLE_USER fails closed on Admin query with ZERO Screen DB transactions opened
            txManager.clearHistory();
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("reader@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_USER"))
            );
            assertThatThrownBy(() -> getUseCase.execute(titleId, entryId))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(txManager.history()).isEmpty();
        });
    }
}
