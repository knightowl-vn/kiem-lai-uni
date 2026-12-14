package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.DuplicateScreenEntryCharacterException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.domain.ScreenEntryCharacter;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ScreenEntryCharacterPersistenceAdapter Unit Tests")
class ScreenEntryCharacterPersistenceAdapterTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");

    @Mock
    private SpringDataScreenEntryCharacterJpaRepository repository;

    @Captor
    private ArgumentCaptor<Collection<String>> stringIdsCaptor;

    private ScreenEntryCharacterPersistenceAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new ScreenEntryCharacterPersistenceAdapter(repository);
    }

    @Test
    @DisplayName("save persists association and translates uq_screen_entry_characters_entry_wiki to DuplicateScreenEntryCharacterException")
    void shouldSaveAndTranslateDuplicateConstraintViolation() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();
        ScreenEntryCharacter domain = ScreenEntryCharacter.create(id, entryId, wikiId, 0, T0);
        ScreenEntryCharacterJpaEntity entity = ScreenEntryCharacterPersistenceMapper.toEntity(domain);

        when(repository.findById(id.toString())).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(ScreenEntryCharacterJpaEntity.class))).thenReturn(entity);

        ScreenEntryCharacter saved = adapter.save(domain);
        assertThat(saved.getId()).isEqualTo(id);
        assertThat(saved.getWikiArticleId()).isEqualTo(wikiId);

        ConstraintViolationException cve = new ConstraintViolationException(
                "Duplicate entry for key 'screen_entry_characters.uq_screen_entry_characters_entry_wiki'",
                null,
                "uq_screen_entry_characters_entry_wiki"
        );
        when(repository.saveAndFlush(any(ScreenEntryCharacterJpaEntity.class)))
                .thenThrow(new DataIntegrityViolationException("dup", cve));

        assertThatThrownBy(() -> adapter.save(domain))
                .isInstanceOf(DuplicateScreenEntryCharacterException.class);
    }

    @Test
    @DisplayName("saveAll uses single batched findAllById and saveAllAndFlush without per-row findById loop")
    void shouldBatchSaveAllWithoutPerRowFindByIdLoop() {
        assertThat(adapter.saveAll(null)).isEmpty();
        assertThat(adapter.saveAll(List.of())).isEmpty();
        verifyNoInteractions(repository);

        UUID entryId = UUID.randomUUID();
        UUID existingId = UUID.randomUUID();
        UUID newId = UUID.randomUUID();
        UUID wikiA = UUID.randomUUID();
        UUID wikiB = UUID.randomUUID();

        ScreenEntryCharacterJpaEntity existingEntity = new ScreenEntryCharacterJpaEntity(
                existingId.toString(), entryId.toString(), wikiA.toString(), 0, T0, T0
        );
        ScreenEntryCharacter updatedDomain = ScreenEntryCharacter.rehydrate(existingId, entryId, wikiA, 1, T0, T1);
        ScreenEntryCharacter newDomain = ScreenEntryCharacter.create(newId, entryId, wikiB, 0, T1);

        when(repository.findAllById(anyCollection())).thenReturn(List.of(existingEntity));
        when(repository.saveAllAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        List<ScreenEntryCharacter> saved = adapter.saveAll(List.of(updatedDomain, newDomain));

        assertThat(saved).hasSize(2);
        assertThat(saved.get(0).getId()).isEqualTo(existingId);
        assertThat(saved.get(0).getDisplayOrder()).isEqualTo(1);
        assertThat(saved.get(0).getCreatedAt()).isEqualTo(T0);
        assertThat(saved.get(1).getId()).isEqualTo(newId);

        verify(repository, never()).findById(any());
        verify(repository, times(1)).findAllById(anyCollection());
        verify(repository, times(1)).saveAllAndFlush(any());
    }

    @Test
    @DisplayName("findByScreenEntryIdIn short-circuits empty input, deduplicates IDs, and enforces MAX_BATCH_ENTRY_IDS = 100 without silent truncation")
    void shouldEnforceBoundedMultiEntryReadContract() {
        assertThat(adapter.findByScreenEntryIdIn(null)).isEmpty();
        assertThat(adapter.findByScreenEntryIdIn(List.of())).isEmpty();
        assertThat(adapter.findByScreenEntryIdIn(Arrays.asList(null, null))).isEmpty();
        verifyNoInteractions(repository);

        UUID entry1 = UUID.randomUUID();
        UUID entry2 = UUID.randomUUID();
        UUID sharedWiki = UUID.randomUUID();
        ScreenEntryCharacterJpaEntity row1 = new ScreenEntryCharacterJpaEntity(
                UUID.randomUUID().toString(), entry1.toString(), sharedWiki.toString(), 0, T0, T0
        );
        ScreenEntryCharacterJpaEntity row2 = new ScreenEntryCharacterJpaEntity(
                UUID.randomUUID().toString(), entry2.toString(), sharedWiki.toString(), 0, T0, T0
        );
        when(repository.findByScreenEntryIdInOrdered(anyCollection())).thenReturn(List.of(row1, row2));

        List<ScreenEntryCharacter> result = adapter.findByScreenEntryIdIn(
                Arrays.asList(entry1, null, entry2, entry1)
        );
        // Same Wiki UUID across different entries is preserved for K3 first-appearance dedup
        assertThat(result).hasSize(2);
        verify(repository, times(1)).findByScreenEntryIdInOrdered(stringIdsCaptor.capture());
        assertThat(stringIdsCaptor.getValue()).containsExactly(entry1.toString(), entry2.toString());

        // Exactly 100 distinct IDs (with duplicates) -> allowed
        List<UUID> hundredDistinct = new ArrayList<>();
        for (int i = 0; i < ScreenEntryCharacterRepositoryPort.MAX_BATCH_ENTRY_IDS; i++) {
            hundredDistinct.add(UUID.randomUUID());
        }
        hundredDistinct.add(hundredDistinct.get(0));
        when(repository.findByScreenEntryIdInOrdered(anyCollection())).thenReturn(List.of());
        assertThat(adapter.findByScreenEntryIdIn(hundredDistinct)).isEmpty();

        // 101 distinct IDs -> rejected before DB query
        List<UUID> overLimit = new ArrayList<>(hundredDistinct);
        overLimit.add(UUID.randomUUID());
        assertThatThrownBy(() -> adapter.findByScreenEntryIdIn(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("100");
        verify(repository, times(2)).findByScreenEntryIdInOrdered(anyCollection());
    }

    @Test
    @DisplayName("deleteByScreenEntryIdAndIds short-circuits empty inputs and delegates scoped deletion")
    void shouldScopeDeletionByScreenEntryId() {
        UUID entryId = UUID.randomUUID();
        assertThat(adapter.deleteByScreenEntryIdAndIds(null, List.of(UUID.randomUUID()))).isZero();
        assertThat(adapter.deleteByScreenEntryIdAndIds(entryId, null)).isZero();
        assertThat(adapter.deleteByScreenEntryIdAndIds(entryId, List.of())).isZero();
        assertThat(adapter.deleteByScreenEntryIdAndIds(entryId, Arrays.asList(null, null))).isZero();
        verifyNoInteractions(repository);

        UUID assoc1 = UUID.randomUUID();
        UUID assoc2 = UUID.randomUUID();
        when(repository.deleteByScreenEntryIdAndIdIn(eq(entryId.toString()), anyCollection())).thenReturn(2);

        int deleted = adapter.deleteByScreenEntryIdAndIds(entryId, Arrays.asList(assoc1, null, assoc2, assoc1));
        assertThat(deleted).isEqualTo(2);
        verify(repository).deleteByScreenEntryIdAndIdIn(eq(entryId.toString()), stringIdsCaptor.capture());
        assertThat(stringIdsCaptor.getValue()).containsExactly(assoc1.toString(), assoc2.toString());
    }

    @Test
    @DisplayName("Durable revision methods read scalar values, validate bounds/overflow, and return CAS match status")
    void shouldHandleCharacterRevisionReadAndAtomicAdvance() {
        UUID entryId = UUID.randomUUID();

        assertThat(adapter.findCharacterRevision(null)).isEmpty();
        when(repository.findCharacterRevision(entryId.toString())).thenReturn(Optional.of(4L));
        assertThat(adapter.findCharacterRevision(entryId)).contains(4L);

        when(repository.findCharacterRevisionForUpdate(entryId.toString())).thenReturn(Optional.of(5L));
        assertThat(adapter.findCharacterRevisionForUpdate(entryId)).contains(5L);

        when(repository.advanceCharacterRevision(entryId.toString(), 5L)).thenReturn(1);
        assertThat(adapter.advanceCharacterRevision(entryId, 5L)).isTrue();

        when(repository.advanceCharacterRevision(entryId.toString(), 4L)).thenReturn(0);
        assertThat(adapter.advanceCharacterRevision(entryId, 4L)).isFalse();

        assertThatThrownBy(() -> adapter.advanceCharacterRevision(null, 0L))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> adapter.advanceCharacterRevision(entryId, -1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter.advanceCharacterRevision(entryId, Long.MAX_VALUE))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Locking current-read methods enforce Propagation.MANDATORY through Spring transaction proxy")
    void shouldEnforceMandatoryTransactionPropagationOnLockingCurrentReads() {
        AbstractPlatformTransactionManager noActiveTxManager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
            }
        };

        ProxyFactory proxyFactory = new ProxyFactory(adapter);
        proxyFactory.addInterface(ScreenEntryCharacterRepositoryPort.class);
        proxyFactory.addAdvice(new TransactionInterceptor(noActiveTxManager, new AnnotationTransactionAttributeSource()));
        ScreenEntryCharacterRepositoryPort proxied = (ScreenEntryCharacterRepositoryPort) proxyFactory.getProxy();

        UUID entryId = UUID.randomUUID();
        assertThatThrownBy(() -> proxied.findByScreenEntryIdForUpdate(entryId))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> proxied.findCharacterRevisionForUpdate(entryId))
                .isInstanceOf(IllegalTransactionStateException.class);
        verifyNoInteractions(repository);
    }
}
