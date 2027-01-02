package com.universe.interaction.infrastructure.persistence;

import com.universe.community.contracts.port.CommunityPostInteractionMutationPort;
import com.universe.interaction.application.exceptions.CommentMutationForbiddenException;
import com.universe.interaction.application.exceptions.CommentNotReportableException;
import com.universe.interaction.application.mutation.ReplyCommentCommand;
import com.universe.interaction.application.mutation.ReplyCommentUseCase;
import com.universe.interaction.application.mutation.SubmitInteractionReportCommand;
import com.universe.interaction.application.mutation.SubmitInteractionReportUseCase;
import com.universe.interaction.application.ports.CommentRepositoryPort;
import com.universe.interaction.application.ports.CommentTargetEligibilityPort;
import com.universe.interaction.application.ports.InteractionReportRepositoryPort;
import com.universe.interaction.domain.Comment;
import com.universe.interaction.domain.CommentTarget;
import com.universe.interaction.domain.report.ReportReason;
import com.universe.interaction.domain.report.ReportTargetType;
import com.universe.notification.contracts.port.NotificationDispatchPort;
import com.universe.shared.id.UuidGeneratorAdapter;
import com.universe.shared.time.SystemClockAdapter;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/**
 * Real MySQL 8.0 REPEATABLE READ + Hibernate 7.4 concurrency tests for DEF-P1-02:
 * proves {@link CommentPersistenceAdapter#findByIdForUpdate(UUID)} never serves a stale
 * L1-cached ACTIVE snapshot after a prior {@code findById} when another transaction
 * concurrently soft-deletes the comment.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@EntityScan(basePackages = {
        "com.universe.interaction.infrastructure.persistence"
})
@EnableJpaRepositories(basePackages = {
        "com.universe.interaction.infrastructure.persistence"
})
@Import({
        CommentPersistenceAdapter.class,
        CommentPersistenceMapper.class,
        InteractionReportPersistenceAdapter.class,
        InteractionReportPersistenceMapper.class,
        UuidGeneratorAdapter.class,
        SystemClockAdapter.class,
        CommentForUpdateStaleSnapshotMySQLIntegrationTest.TestConfig.class
})
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@DisplayName("DEF-P1-02 Real MySQL Concurrency: CommentPersistenceAdapter.findByIdForUpdate L1 Current-Read")
class CommentForUpdateStaleSnapshotMySQLIntegrationTest {

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.resetTestDatabase("kiemlai_test");
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        CommentTargetEligibilityPort eligibilityPort() {
            CommentTargetEligibilityPort mock = Mockito.mock(CommentTargetEligibilityPort.class);
            Mockito.when(mock.isEligible(any(CommentTarget.class))).thenReturn(true);
            return mock;
        }

        @Bean
        NotificationDispatchPort notificationDispatchPort() {
            return Mockito.mock(NotificationDispatchPort.class);
        }

        @Bean
        CommunityPostInteractionMutationPort communityPostInteractionMutationPort() {
            return Mockito.mock(CommunityPostInteractionMutationPort.class);
        }
    }

    @Autowired
    private CommentPersistenceAdapter commentPersistenceAdapter;

    @Autowired
    private InteractionReportRepositoryPort reportRepositoryPort;

    @Autowired
    private CommentTargetEligibilityPort eligibilityPort;

    @Autowired
    private NotificationDispatchPort notificationDispatchPort;

    @Autowired
    private CommunityPostInteractionMutationPort communityPostMutationPort;

    @Autowired
    private UuidGeneratorAdapter idGenerator;

    @Autowired
    private SystemClockAdapter clockPort;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private TransactionTemplate requiresNewTx;

    @BeforeEach
    void setUp() {
        requiresNewTx = new TransactionTemplate(txManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.execute("DELETE FROM interaction_reports");
        jdbcTemplate.execute("DELETE FROM interaction_comments");
    }

    @Test
    @DisplayName("ReplyCommentUseCase rejects reply when concurrent TX soft-deletes parent between findById and findByIdForUpdate")
    void replyCommentRejectsWhenConcurrentlyDeletedAfterInitialFindById() throws Exception {
        UUID targetId = UUID.randomUUID();
        UUID authorId = UUID.randomUUID();
        UUID replierId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        Comment root = Comment.createRoot(
                rootId,
                CommentTarget.wikiArticle(targetId),
                authorId,
                "Root comment before concurrent delete",
                Instant.now().minusSeconds(30)
        );
        commentPersistenceAdapter.save(root);

        CountDownLatch txAReadCachedL1 = new CountDownLatch(1);
        CountDownLatch txBCommittedDelete = new CountDownLatch(1);
        AtomicBoolean injectedPauseOnce = new AtomicBoolean(false);

        CommentRepositoryPort pausedPort = new DelegatingCommentRepositoryPort(commentPersistenceAdapter) {
            @Override
            public Optional<Comment> findById(UUID commentId) {
                Optional<Comment> found = super.findById(commentId);
                if (rootId.equals(commentId) && injectedPauseOnce.compareAndSet(false, true)) {
                    txAReadCachedL1.countDown();
                    try {
                        assertThat(txBCommittedDelete.await(15, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ie);
                    }
                }
                return found;
            }
        };

        ReplyCommentUseCase useCase = new ReplyCommentUseCase(
                pausedPort, eligibilityPort, idGenerator, clockPort, notificationDispatchPort
        );

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> deleter = pool.submit(() -> {
                try {
                    assertThat(txAReadCachedL1.await(15, TimeUnit.SECONDS)).isTrue();
                    requiresNewTx.executeWithoutResult(status -> {
                        Comment locked = commentPersistenceAdapter.findByIdForUpdate(rootId).orElseThrow();
                        locked.delete(Instant.now());
                        commentPersistenceAdapter.save(locked);
                    });
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                } finally {
                    txBCommittedDelete.countDown();
                }
            });

            assertThatThrownBy(() -> requiresNewTx.execute(status ->
                    useCase.execute(new ReplyCommentCommand(replierId, rootId, "Stale reply attempt", null))
            )).isInstanceOf(CommentMutationForbiddenException.class);

            deleter.get(15, TimeUnit.SECONDS);

            Integer replyCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM interaction_comments WHERE parent_comment_id = ?",
                    Integer.class, rootId.toString()
            );
            assertThat(replyCount).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("SubmitInteractionReportUseCase rejects report when concurrent TX soft-deletes comment between findById and findByIdForUpdate")
    void submitReportRejectsWhenConcurrentlyDeletedAfterInitialFindById() throws Exception {
        UUID targetId = UUID.randomUUID();
        UUID authorId = UUID.randomUUID();
        UUID reporterId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        Comment root = Comment.createRoot(
                rootId,
                CommentTarget.wikiArticle(targetId),
                authorId,
                "Reportable comment before concurrent delete",
                Instant.now().minusSeconds(30)
        );
        commentPersistenceAdapter.save(root);

        CountDownLatch txAReadCachedL1 = new CountDownLatch(1);
        CountDownLatch txBCommittedDelete = new CountDownLatch(1);
        AtomicBoolean injectedPauseOnce = new AtomicBoolean(false);

        CommentRepositoryPort pausedPort = new DelegatingCommentRepositoryPort(commentPersistenceAdapter) {
            @Override
            public Optional<Comment> findById(UUID commentId) {
                Optional<Comment> found = super.findById(commentId);
                if (rootId.equals(commentId) && injectedPauseOnce.compareAndSet(false, true)) {
                    txAReadCachedL1.countDown();
                    try {
                        assertThat(txBCommittedDelete.await(15, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ie);
                    }
                }
                return found;
            }
        };

        SubmitInteractionReportUseCase useCase = new SubmitInteractionReportUseCase(
                pausedPort,
                communityPostMutationPort,
                reportRepositoryPort,
                eligibilityPort,
                idGenerator,
                clockPort
        );

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> deleter = pool.submit(() -> {
                try {
                    assertThat(txAReadCachedL1.await(15, TimeUnit.SECONDS)).isTrue();
                    requiresNewTx.executeWithoutResult(status -> {
                        Comment locked = commentPersistenceAdapter.findByIdForUpdate(rootId).orElseThrow();
                        locked.delete(Instant.now());
                        commentPersistenceAdapter.save(locked);
                    });
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                } finally {
                    txBCommittedDelete.countDown();
                }
            });

            assertThatThrownBy(() -> requiresNewTx.execute(status ->
                    useCase.execute(new SubmitInteractionReportCommand(
                            ReportTargetType.COMMENT,
                            rootId,
                            reporterId,
                            ReportReason.SPAM,
                            "Report racing with soft delete"
                    ))
            )).isInstanceOf(CommentNotReportableException.class);

            deleter.get(15, TimeUnit.SECONDS);

            Integer reportCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM interaction_reports WHERE target_id = ?",
                    Integer.class, rootId.toString()
            );
            assertThat(reportCount).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("findByIdForUpdate flushes and preserves pending dirty changes in same TX without clearing persistence context")
    void findByIdForUpdatePreservesPendingSameTxWrites() {
        UUID targetId = UUID.randomUUID();
        UUID authorId = UUID.randomUUID();
        UUID commentAId = UUID.randomUUID();
        UUID commentBId = UUID.randomUUID();
        Instant baseTime = Instant.now().minusSeconds(60);

        commentPersistenceAdapter.save(Comment.createRoot(commentAId, CommentTarget.wikiArticle(targetId), authorId, "Original A", baseTime));
        commentPersistenceAdapter.save(Comment.createRoot(commentBId, CommentTarget.wikiArticle(targetId), authorId, "Original B", baseTime));

        requiresNewTx.executeWithoutResult(status -> {
            Comment a = commentPersistenceAdapter.findById(commentAId).orElseThrow();
            a.edit("Edited A before locking B", Instant.now());
            commentPersistenceAdapter.save(a);

            Comment b = commentPersistenceAdapter.findByIdForUpdate(commentBId).orElseThrow();
            assertThat(b.getBody()).isEqualTo("Original B");
        });

        Comment reloadedA = commentPersistenceAdapter.findById(commentAId).orElseThrow();
        assertThat(reloadedA.getBody()).isEqualTo("Edited A before locking B");
    }

    private static abstract class DelegatingCommentRepositoryPort implements CommentRepositoryPort {
        private final CommentRepositoryPort delegate;

        DelegatingCommentRepositoryPort(CommentRepositoryPort delegate) {
            this.delegate = delegate;
        }

        @Override public Comment save(Comment comment) { return delegate.save(comment); }
        @Override public Optional<Comment> findById(UUID commentId) { return delegate.findById(commentId); }
        @Override public Optional<Comment> findByIdForUpdate(UUID commentId) { return delegate.findByIdForUpdate(commentId); }
        @Override public com.universe.interaction.application.ports.CommentSlice findActiveRoots(CommentTarget target, com.universe.interaction.domain.CommentSortMode sortMode, int page, int size) { return delegate.findActiveRoots(target, sortMode, page, size); }
        @Override public java.util.List<Comment> findThreadReplies(UUID threadRootCommentId) { return delegate.findThreadReplies(threadRootCommentId); }
        @Override public java.util.List<UUID> findActiveRootCommentIds(CommentTarget target) { return delegate.findActiveRootCommentIds(target); }
        @Override public java.util.List<Comment> findActiveRootsByIds(CommentTarget target, java.util.Collection<UUID> rootCommentIds) { return delegate.findActiveRootsByIds(target, rootCommentIds); }
        @Override public java.util.List<Comment> findThreadRepliesByRootIds(java.util.Collection<UUID> threadRootCommentIds) { return delegate.findThreadRepliesByRootIds(threadRootCommentIds); }
        @Override public java.util.List<Comment> findActiveThreadCommentsByRootIds(CommentTarget target, java.util.Collection<UUID> rootCommentIds) { return delegate.findActiveThreadCommentsByRootIds(target, rootCommentIds); }
        @Override public java.util.Map<UUID, Long> countActiveRepliesByThreadRootIds(java.util.Collection<UUID> threadRootCommentIds) { return delegate.countActiveRepliesByThreadRootIds(threadRootCommentIds); }
        @Override public com.universe.interaction.application.query.CommentTargetMetrics getMetricsForTarget(CommentTarget target) { return delegate.getMetricsForTarget(target); }
        @Override public boolean hasDescendants(UUID commentId) { return delegate.hasDescendants(commentId); }
        @Override public void deleteById(UUID commentId) { delegate.deleteById(commentId); }
        @Override public void deleteAllByIds(java.util.Collection<UUID> commentIds) { delegate.deleteAllByIds(commentIds); }
        @Override public java.util.List<UUID> findAllCommentIdsByTarget(com.universe.interaction.domain.CommentTargetType targetType, UUID targetId) { return delegate.findAllCommentIdsByTarget(targetType, targetId); }
        @Override public java.util.Map<UUID, Long> countActiveCommentsByTargetIds(com.universe.interaction.domain.CommentTargetType targetType, java.util.Collection<UUID> targetIds) { return delegate.countActiveCommentsByTargetIds(targetType, targetIds); }
        @Override public java.util.List<Comment> lockAllCommentsByTarget(com.universe.interaction.domain.CommentTargetType targetType, UUID targetId) { return delegate.lockAllCommentsByTarget(targetType, targetId); }
    }
}
