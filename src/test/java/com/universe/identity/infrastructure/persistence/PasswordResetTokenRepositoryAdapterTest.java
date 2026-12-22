package com.universe.identity.infrastructure.persistence;

import com.universe.identity.application.ports.PasswordResetTokenCleanupBatchResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PasswordResetTokenRepositoryAdapter (AUTH-SEC02)")
class PasswordResetTokenRepositoryAdapterTest {

    private static final Instant NOW = Instant.parse("2026-12-22T04:15:00Z");
    private static final Instant CUTOFF = Instant.parse("2026-12-21T04:15:00Z");

    private final SpringDataPasswordResetTokenJpaRepository jpaRepository =
            mock(SpringDataPasswordResetTokenJpaRepository.class);
    private final PasswordResetTokenPersistenceMapper mapper =
            new PasswordResetTokenPersistenceMapper();
    private final PasswordResetTokenRepositoryAdapter adapter =
            new PasswordResetTokenRepositoryAdapter(jpaRepository, mapper, () -> NOW);

    @Test
    @DisplayName("markUsedIfActive delegates atomic conditional update and returns true only when exactly one row is claimed")
    void markUsedIfActiveDelegatesAtomically() {
        UUID tokenId = UUID.randomUUID();
        when(jpaRepository.markUsedIfActive(tokenId.toString(), NOW)).thenReturn(1);
        assertThat(adapter.markUsedIfActive(tokenId, NOW)).isTrue();

        when(jpaRepository.markUsedIfActive(tokenId.toString(), NOW)).thenReturn(0);
        assertThat(adapter.markUsedIfActive(tokenId, NOW)).isFalse();
    }

    @Test
    @DisplayName("deleteExpiredOrInactiveBatch selects bounded IDs and issues single set-based delete with re-checked cutoff")
    void deleteExpiredOrInactiveBatchSelectsBoundedIdsAndDeletesByIds() {
        List<String> ids = List.of(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        when(jpaRepository.findExpiredOrInactiveTokenIds(CUTOFF, PageRequest.of(0, 100)))
                .thenReturn(ids);
        when(jpaRepository.deleteExpiredOrInactiveByIds(ids, CUTOFF)).thenReturn(2);

        PasswordResetTokenCleanupBatchResult result = adapter.deleteExpiredOrInactiveBatch(CUTOFF, 100);

        assertThat(result.selectedCount()).isEqualTo(2);
        assertThat(result.deletedCount()).isEqualTo(2);
        verify(jpaRepository).findExpiredOrInactiveTokenIds(CUTOFF, PageRequest.of(0, 100));
        verify(jpaRepository).deleteExpiredOrInactiveByIds(ids, CUTOFF);
    }

    @Test
    @DisplayName("deleteExpiredOrInactiveBatch skips DELETE query completely when no eligible IDs exist")
    void deleteExpiredOrInactiveBatchSkipsDeleteWhenEmpty() {
        when(jpaRepository.findExpiredOrInactiveTokenIds(CUTOFF, PageRequest.of(0, 50)))
                .thenReturn(List.of());

        PasswordResetTokenCleanupBatchResult result = adapter.deleteExpiredOrInactiveBatch(CUTOFF, 50);

        assertThat(result.selectedCount()).isZero();
        assertThat(result.deletedCount()).isZero();
        verify(jpaRepository, never()).deleteExpiredOrInactiveByIds(any(), eq(CUTOFF));
    }

    @Test
    @DisplayName("deleteExpiredOrInactiveBatch validates arguments and declares REQUIRES_NEW short transaction boundary")
    void deleteExpiredOrInactiveBatchValidatesArgsAndRequiresNewTransaction() throws Exception {
        assertThatThrownBy(() -> adapter.deleteExpiredOrInactiveBatch(null, 50))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter.deleteExpiredOrInactiveBatch(CUTOFF, 0))
                .isInstanceOf(IllegalArgumentException.class);

        Method method = PasswordResetTokenRepositoryAdapter.class.getMethod(
                "deleteExpiredOrInactiveBatch", Instant.class, int.class
        );
        Transactional tx = method.getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
    }
}
