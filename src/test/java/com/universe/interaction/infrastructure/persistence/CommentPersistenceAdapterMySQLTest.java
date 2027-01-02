package com.universe.interaction.infrastructure.persistence;

import com.universe.interaction.application.exceptions.CommentThreadIntegrityException;
import com.universe.interaction.application.ports.CommentSlice;
import com.universe.interaction.application.query.CommentReadItem;
import com.universe.interaction.application.query.CommentTargetMetrics;
import com.universe.interaction.application.query.CommentThreadView;
import com.universe.interaction.application.query.CommentThreadVisibilityResolver;
import com.universe.interaction.application.query.GetCommentThreadsByRootIdsUseCase;
import com.universe.interaction.domain.Comment;
import com.universe.interaction.domain.CommentSortMode;
import com.universe.interaction.domain.CommentStatus;
import com.universe.interaction.domain.CommentTarget;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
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

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        CommentPersistenceAdapter.class,
        CommentPersistenceMapper.class,
        CommentThreadVisibilityResolver.class,
        GetCommentThreadsByRootIdsUseCase.class
})
@DisplayName("CommentPersistenceAdapter Real MySQL Integration Tests")
class CommentPersistenceAdapterMySQLTest {

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.resetTestDatabase("kiemlai_test");
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CommentPersistenceAdapter adapter;

    @Autowired
    private GetCommentThreadsByRootIdsUseCase getCommentThreadsByRootIdsUseCase;

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    @AfterEach
    void cleanData() {
        jdbcTemplate.execute("SET FOREIGN_KEY_CHECKS = 0;");
        jdbcTemplate.execute("DELETE FROM interaction_comments;");
        jdbcTemplate.execute("DELETE FROM interaction_reactions;");
        jdbcTemplate.execute("SET FOREIGN_KEY_CHECKS = 1;");
    }

    // =========================================================================
    // 1. SAVE & FIND BY ID ROUND-TRIP
    // =========================================================================

    @Test
    @DisplayName("Should round-trip save and findById for active root comment")
    void shouldSaveAndFindActiveRootComment() {
        UUID commentId = UUID.randomUUID();
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-09-16T10:00:00Z");

        Comment root = Comment.createRoot(commentId, target, authorId, "Hello chapter discussion", createdAt);
        Comment saved = adapter.save(root);

        assertThat(saved.getId()).isEqualTo(commentId);

        Optional<Comment> found = adapter.findById(commentId);
        assertThat(found).isPresent();
        Comment reloaded = found.get();
        assertThat(reloaded.getId()).isEqualTo(commentId);
        assertThat(reloaded.getTarget()).isEqualTo(target);
        assertThat(reloaded.getAuthorUserId()).isEqualTo(authorId);
        assertThat(reloaded.getParentCommentId()).isNull();
        assertThat(reloaded.getThreadRootCommentId()).isNull();
        assertThat(reloaded.isRoot()).isTrue();
        assertThat(reloaded.getBody()).isEqualTo("Hello chapter discussion");
        assertThat(reloaded.getStatus()).isEqualTo(CommentStatus.ACTIVE);
        assertThat(reloaded.getCreatedAt()).isEqualTo(createdAt);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(createdAt);
        assertThat(reloaded.getDeletedAt()).isNull();
    }

    @Test
    @DisplayName("Should round-trip save and findById for direct and nested replies")
    void shouldSaveAndFindDirectAndNestedReplies() {
        UUID rootId = UUID.randomUUID();
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID author1 = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Comment root = Comment.createRoot(rootId, target, author1, "Root comment", t1);
        adapter.save(root);

        // Direct reply (B -> A)
        UUID reply1Id = UUID.randomUUID();
        UUID author2 = UUID.randomUUID();
        Instant t2 = Instant.parse("2026-09-16T10:05:00Z");
        Comment directReply = Comment.createReply(reply1Id, root, author2, "Direct reply to root", t2);
        adapter.save(directReply);

        Optional<Comment> foundDirect = adapter.findById(reply1Id);
        assertThat(foundDirect).isPresent();
        assertThat(foundDirect.get().getParentCommentId()).isEqualTo(rootId);
        assertThat(foundDirect.get().getThreadRootCommentId()).isEqualTo(rootId);
        assertThat(foundDirect.get().isReply()).isTrue();

        // Nested reply (C -> B)
        UUID reply2Id = UUID.randomUUID();
        UUID author3 = UUID.randomUUID();
        Instant t3 = Instant.parse("2026-09-16T10:10:00Z");
        Comment nestedReply = Comment.createReply(reply2Id, directReply, author3, "Nested reply to direct reply", t3);
        adapter.save(nestedReply);

        Optional<Comment> foundNested = adapter.findById(reply2Id);
        assertThat(foundNested).isPresent();
        assertThat(foundNested.get().getParentCommentId()).isEqualTo(reply1Id);
        assertThat(foundNested.get().getThreadRootCommentId()).isEqualTo(rootId);
        assertThat(foundNested.get().isReply()).isTrue();
    }

    @Test
    @DisplayName("Should update existing comment body and preserve timestamps")
    void shouldUpdateExistingCommentBody() {
        UUID commentId = UUID.randomUUID();
        CommentTarget target = CommentTarget.wikiArticle(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Instant t2 = Instant.parse("2026-09-16T10:30:00Z");

        Comment root = Comment.createRoot(commentId, target, authorId, "Original body", t1);
        adapter.save(root);

        root.edit("Updated body content", t2);
        adapter.save(root);

        Optional<Comment> reloaded = adapter.findById(commentId);
        assertThat(reloaded).isPresent();
        assertThat(reloaded.get().getBody()).isEqualTo("Updated body content");
        assertThat(reloaded.get().getCreatedAt()).isEqualTo(t1);
        assertThat(reloaded.get().getUpdatedAt()).isEqualTo(t2);
    }

    @Test
    @DisplayName("Should save and find soft-deleted tombstone preserving ancestry and nullifying body")
    void shouldSaveAndFindSoftDeletedTombstone() {
        UUID rootId = UUID.randomUUID();
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Comment root = Comment.createRoot(rootId, target, authorId, "Root", t1);
        adapter.save(root);

        UUID replyId = UUID.randomUUID();
        Instant t2 = Instant.parse("2026-09-16T10:05:00Z");
        Comment reply = Comment.createReply(replyId, root, authorId, "Reply to delete", t2);
        adapter.save(reply);

        Instant t3 = Instant.parse("2026-09-16T11:00:00Z");
        reply.delete(t3);
        adapter.save(reply);

        Optional<Comment> reloaded = adapter.findById(replyId);
        assertThat(reloaded).isPresent();
        Comment tombstone = reloaded.get();
        assertThat(tombstone.getStatus()).isEqualTo(CommentStatus.DELETED);
        assertThat(tombstone.isDeleted()).isTrue();
        assertThat(tombstone.getBody()).isNull();
        assertThat(tombstone.getParentCommentId()).isEqualTo(rootId);
        assertThat(tombstone.getThreadRootCommentId()).isEqualTo(rootId);
        assertThat(tombstone.getCreatedAt()).isEqualTo(t2);
        assertThat(tombstone.getUpdatedAt()).isEqualTo(t3);
        assertThat(tombstone.getDeletedAt()).isEqualTo(t3);
    }

    @Test
    @DisplayName("Should return Optional.empty() for non-existent comment ID and throw for null ID")
    void shouldHandleNonExistentAndNullCommentId() {
        assertThat(adapter.findById(UUID.randomUUID())).isEmpty();

        assertThatThrownBy(() -> adapter.findById(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Comment ID cannot be null.");
    }

    // =========================================================================
    // 2. ROOT QUERY FILTERING & DETERMINISTIC ORDERING
    // =========================================================================

    @Test
    @DisplayName("Should filter active roots by target, excluding other targets, replies, and deleted roots")
    void shouldFilterActiveRootsCorrectly() {
        CommentTarget target1 = CommentTarget.novelChapter(UUID.randomUUID());
        CommentTarget sameTypeDiffIdTarget = CommentTarget.novelChapter(UUID.randomUUID());
        CommentTarget target2 = CommentTarget.wikiArticle(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        // 1. Active root for target 1
        UUID root1Id = UUID.randomUUID();
        Comment root1 = Comment.createRoot(root1Id, target1, authorId, "Target 1 active root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(root1);

        // 2. Reply under root 1 (must be excluded from root query)
        UUID reply1Id = UUID.randomUUID();
        Comment reply1 = Comment.createReply(reply1Id, root1, authorId, "Reply under root 1", Instant.parse("2026-09-16T10:01:00Z"));
        adapter.save(reply1);

        // 3. Deleted root for target 1 (must be excluded from active roots)
        UUID deletedRootId = UUID.randomUUID();
        Comment deletedRoot = Comment.createRoot(deletedRootId, target1, authorId, "Deleted root", Instant.parse("2026-09-16T09:00:00Z"));
        deletedRoot.delete(Instant.parse("2026-09-16T09:30:00Z"));
        adapter.save(deletedRoot);

        // 4. Active root with SAME CommentTargetType but DIFFERENT targetId (must be excluded when querying target 1)
        UUID sameTypeDiffIdRootId = UUID.randomUUID();
        Comment sameTypeDiffIdRoot = Comment.createRoot(sameTypeDiffIdRootId, sameTypeDiffIdTarget, authorId, "Same type diff id active root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(sameTypeDiffIdRoot);

        // 5. Active root for target 2 (different CommentTargetType WIKI_ARTICLE) (must be excluded when querying target 1)
        UUID root2Id = UUID.randomUUID();
        Comment root2 = Comment.createRoot(root2Id, target2, authorId, "Target 2 active root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(root2);

        CommentSlice sliceTarget1 = adapter.findActiveRoots(target1, CommentSortMode.FEATURED, 0, 10);
        assertThat(sliceTarget1.items()).hasSize(1);
        assertThat(sliceTarget1.items().get(0).getId()).isEqualTo(root1Id);

        CommentSlice sliceSameTypeDiffId = adapter.findActiveRoots(sameTypeDiffIdTarget, CommentSortMode.FEATURED, 0, 10);
        assertThat(sliceSameTypeDiffId.items()).hasSize(1);
        assertThat(sliceSameTypeDiffId.items().get(0).getId()).isEqualTo(sameTypeDiffIdRootId);

        CommentSlice sliceTarget2 = adapter.findActiveRoots(target2, CommentSortMode.FEATURED, 0, 10);
        assertThat(sliceTarget2.items()).hasSize(1);
        assertThat(sliceTarget2.items().get(0).getId()).isEqualTo(root2Id);
    }

    @Test
    @DisplayName("Should order active roots deterministically by createdAt DESC, id DESC with tie-breaker")
    void shouldOrderActiveRootsDeterministically() {
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Instant t2 = Instant.parse("2026-09-16T11:00:00Z");
        Instant t3 = Instant.parse("2026-09-16T12:00:00Z");

        UUID idOld = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID idNewest = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

        // Two roots with identical timestamp t2, different IDs for tie-breaker
        UUID idTieLow = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID idTieHigh = UUID.fromString("99999999-9999-9999-9999-999999999999");

        adapter.save(Comment.createRoot(idOld, target, authorId, "Oldest", t1));
        adapter.save(Comment.createRoot(idTieLow, target, authorId, "Tie Low", t2));
        adapter.save(Comment.createRoot(idTieHigh, target, authorId, "Tie High", t2));
        adapter.save(Comment.createRoot(idNewest, target, authorId, "Newest", t3));

        CommentSlice slice = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 0, 10);

        // Expected order:
        // 1. idNewest (t3)
        // 2. idTieHigh (t2, idTieHigh > idTieLow)
        // 3. idTieLow  (t2)
        // 4. idOld     (t1)
        List<UUID> orderedIds = slice.items().stream().map(Comment::getId).toList();
        assertThat(orderedIds).containsExactly(idNewest, idTieHigh, idTieLow, idOld);
    }

    // =========================================================================
    // 2.1 FEATURED & NEWEST SORTING WITH REAL ENGAGEMENT
    // =========================================================================

    private void insertReaction(UUID commentId, UUID userId) {
        jdbcTemplate.update(
                "INSERT INTO interaction_reactions (id, user_id, target_type, target_id, reaction_type, created_at, updated_at) " +
                        "VALUES (?, ?, 'COMMENT', ?, 'LIKE', NOW(), NOW())",
                UUID.randomUUID().toString(),
                userId.toString(),
                commentId.toString()
        );
    }

    @Test
    @DisplayName("Should sort roots by FEATURED engagement (reactions + replies) and NEWEST chronologically")
    void shouldSortFeaturedAndNewestRoots() {
        CommentTarget target = CommentTarget.communityPost(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Instant t2 = Instant.parse("2026-09-16T11:00:00Z");
        Instant t3 = Instant.parse("2026-09-16T12:00:00Z");
        Instant t4 = Instant.parse("2026-09-16T13:00:00Z");

        UUID idRootA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID idRootB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID idRootC = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        UUID idRootD = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        UUID idRootE = UUID.fromString("11111111-1111-1111-1111-111111111111");

        Comment rootA = adapter.save(Comment.createRoot(idRootA, target, authorId, "Root A", t1));
        Comment rootB = adapter.save(Comment.createRoot(idRootB, target, authorId, "Root B", t2));
        Comment rootC = adapter.save(Comment.createRoot(idRootC, target, authorId, "Root C", t3));
        Comment rootD = adapter.save(Comment.createRoot(idRootD, target, authorId, "Root D", t4));
        Comment rootE = adapter.save(Comment.createRoot(idRootE, target, authorId, "Root E", t4));

        // Root A: 2 reactions + 2 replies = score 4
        insertReaction(idRootA, UUID.randomUUID());
        insertReaction(idRootA, UUID.randomUUID());
        adapter.save(Comment.createReply(UUID.randomUUID(), rootA, authorId, "Reply A1", t1.plusSeconds(60)));
        adapter.save(Comment.createReply(UUID.randomUUID(), rootA, authorId, "Reply A2", t1.plusSeconds(120)));

        // Root B: 0 reactions + 3 replies = score 3
        adapter.save(Comment.createReply(UUID.randomUUID(), rootB, authorId, "Reply B1", t2.plusSeconds(60)));
        adapter.save(Comment.createReply(UUID.randomUUID(), rootB, authorId, "Reply B2", t2.plusSeconds(120)));
        adapter.save(Comment.createReply(UUID.randomUUID(), rootB, authorId, "Reply B3", t2.plusSeconds(180)));

        // Root C: 1 reaction + 0 replies = score 1
        insertReaction(idRootC, UUID.randomUUID());

        // Roots D and E: score 0, timestamp t4 (D > E in tie-breaker)

        // Test FEATURED sorting
        CommentSlice featuredSlice = adapter.findActiveRoots(target, CommentSortMode.FEATURED, 0, 10);
        List<UUID> featuredIds = featuredSlice.items().stream().map(Comment::getId).toList();
        assertThat(featuredIds).containsExactly(idRootA, idRootB, idRootC, idRootD, idRootE);

        // Test NEWEST sorting
        CommentSlice newestSlice = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 0, 10);
        List<UUID> newestIds = newestSlice.items().stream().map(Comment::getId).toList();
        assertThat(newestIds).containsExactly(idRootD, idRootE, idRootC, idRootB, idRootA);
    }

    @Test
    @DisplayName("FEATURED must exclude tombstone replies and reply reactions from root score")
    void shouldExcludeTombstoneRepliesAndReplyReactionsFromFeaturedScore() {
        CommentTarget target = CommentTarget.wikiArticle(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Instant t2 = Instant.parse("2026-09-16T11:00:00Z");

        UUID idRootA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID idRootB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

        Comment rootA = adapter.save(Comment.createRoot(idRootA, target, authorId, "Root A", t1));
        Comment rootB = adapter.save(Comment.createRoot(idRootB, target, authorId, "Root B", t2));

        // Root A has:
        // - 1 active reaction on Root A
        // - 1 active reply
        // - 2 tombstoned/deleted replies
        // - 3 reactions on the reply (must NOT count towards Root A score)
        insertReaction(idRootA, UUID.randomUUID());
        UUID activeReplyId = UUID.randomUUID();
        Comment activeReply = adapter.save(Comment.createReply(activeReplyId, rootA, authorId, "Active reply", t1.plusSeconds(60)));
        insertReaction(activeReplyId, UUID.randomUUID());
        insertReaction(activeReplyId, UUID.randomUUID());
        insertReaction(activeReplyId, UUID.randomUUID());

        UUID deletedReply1Id = UUID.randomUUID();
        Comment deletedReply1 = adapter.save(Comment.createReply(deletedReply1Id, rootA, authorId, "To delete 1", t1.plusSeconds(70)));
        deletedReply1.delete(t1.plusSeconds(80));
        adapter.save(deletedReply1);

        UUID deletedReply2Id = UUID.randomUUID();
        Comment deletedReply2 = adapter.save(Comment.createReply(deletedReply2Id, rootA, authorId, "To delete 2", t1.plusSeconds(90)));
        deletedReply2.delete(t1.plusSeconds(100));
        adapter.save(deletedReply2);

        // Score of Root A = 1 (reaction) + 1 (active reply) = 2.

        // Root B has:
        // - 3 active reactions on Root B
        // - 0 replies
        // Score of Root B = 3.
        insertReaction(idRootB, UUID.randomUUID());
        insertReaction(idRootB, UUID.randomUUID());
        insertReaction(idRootB, UUID.randomUUID());

        CommentSlice featuredSlice = adapter.findActiveRoots(target, CommentSortMode.FEATURED, 0, 10);
        List<UUID> featuredIds = featuredSlice.items().stream().map(Comment::getId).toList();
        // Root B (score 3) must rank BEFORE Root A (score 2)
        assertThat(featuredIds).containsExactly(idRootB, idRootA);
    }

    @Test
    @DisplayName("FEATURED ranking must occur globally before pagination slicing")
    void shouldProveGlobalRankingBeforePaginationSlicing() {
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        Instant base = Instant.parse("2026-09-16T10:00:00Z");

        // Create 12 roots:
        // Root 1 created at t=0, has 10 reactions (score 10)
        // Root 2 created at t=1, has 9 reactions (score 9)
        // Roots 3..12 created at t=2..11 with 0 reactions
        UUID idRoot1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID idRoot2 = UUID.fromString("00000000-0000-0000-0000-000000000002");

        adapter.save(Comment.createRoot(idRoot1, target, authorId, "Root 1 (Score 10)", base));
        for (int r = 0; r < 10; r++) {
            insertReaction(idRoot1, UUID.randomUUID());
        }

        adapter.save(Comment.createRoot(idRoot2, target, authorId, "Root 2 (Score 9)", base.plusSeconds(60)));
        for (int r = 0; r < 9; r++) {
            insertReaction(idRoot2, UUID.randomUUID());
        }

        for (int i = 3; i <= 12; i++) {
            UUID id = UUID.fromString(String.format("00000000-0000-0000-0000-0000000000%02d", i));
            adapter.save(Comment.createRoot(id, target, authorId, "Root " + i, base.plusSeconds(i * 60)));
        }

        // Query Page 0, size 5:
        // Global ranking must place Root 1 (score 10) and Root 2 (score 9) on Page 0,
        // followed by Root 12, Root 11, Root 10 (score 0, ordered by newest createdAt DESC).
        CommentSlice page0 = adapter.findActiveRoots(target, CommentSortMode.FEATURED, 0, 5);
        assertThat(page0.page()).isEqualTo(0);
        assertThat(page0.size()).isEqualTo(5);
        assertThat(page0.hasNext()).isTrue();

        List<UUID> page0Ids = page0.items().stream().map(Comment::getId).toList();
        UUID idRoot12 = UUID.fromString("00000000-0000-0000-0000-000000000012");
        UUID idRoot11 = UUID.fromString("00000000-0000-0000-0000-000000000011");
        UUID idRoot10 = UUID.fromString("00000000-0000-0000-0000-000000000010");
        assertThat(page0Ids).containsExactly(idRoot1, idRoot2, idRoot12, idRoot11, idRoot10);

        // Query Page 1, size 5:
        // Must contain Roots 9, 8, 7, 6, 5
        CommentSlice page1 = adapter.findActiveRoots(target, CommentSortMode.FEATURED, 1, 5);
        assertThat(page1.page()).isEqualTo(1);
        assertThat(page1.size()).isEqualTo(5);
        assertThat(page1.hasNext()).isTrue();

        List<UUID> page1Ids = page1.items().stream().map(Comment::getId).toList();
        UUID idRoot9 = UUID.fromString("00000000-0000-0000-0000-000000000009");
        UUID idRoot8 = UUID.fromString("00000000-0000-0000-0000-000000000008");
        UUID idRoot7 = UUID.fromString("00000000-0000-0000-0000-000000000007");
        UUID idRoot6 = UUID.fromString("00000000-0000-0000-0000-000000000006");
        UUID idRoot5 = UUID.fromString("00000000-0000-0000-0000-000000000005");
        assertThat(page1Ids).containsExactly(idRoot9, idRoot8, idRoot7, idRoot6, idRoot5);

        // Contrast proof: in NEWEST sort mode, the oldest roots (Root 1 and Root 2) DO NOT appear on page 0:
        CommentSlice newestPage0 = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 0, 5);
        List<UUID> newestPage0Ids = newestPage0.items().stream().map(Comment::getId).toList();
        assertThat(newestPage0Ids).containsExactly(idRoot12, idRoot11, idRoot10, idRoot9, idRoot8);
        assertThat(newestPage0Ids).doesNotContain(idRoot1, idRoot2);
    }

    @Test
    @DisplayName("Should strictly isolate targets under both FEATURED and NEWEST sort modes")
    void shouldStrictlyIsolateTargetsUnderBothSortModes() {
        CommentTarget commTarget = CommentTarget.communityPost(UUID.randomUUID());
        CommentTarget wikiTarget = CommentTarget.wikiArticle(UUID.randomUUID());
        CommentTarget novelTarget = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        UUID commRootId = UUID.randomUUID();
        UUID wikiRootId = UUID.randomUUID();
        UUID novelRootId = UUID.randomUUID();

        adapter.save(Comment.createRoot(commRootId, commTarget, authorId, "Community root", Instant.now()));
        adapter.save(Comment.createRoot(wikiRootId, wikiTarget, authorId, "Wiki root", Instant.now()));
        adapter.save(Comment.createRoot(novelRootId, novelTarget, authorId, "Novel root", Instant.now()));

        insertReaction(commRootId, UUID.randomUUID());
        insertReaction(wikiRootId, UUID.randomUUID());
        insertReaction(novelRootId, UUID.randomUUID());

        for (CommentSortMode mode : List.of(CommentSortMode.FEATURED, CommentSortMode.NEWEST)) {
            CommentSlice commSlice = adapter.findActiveRoots(commTarget, mode, 0, 10);
            assertThat(commSlice.items()).extracting(Comment::getId).containsExactly(commRootId);

            CommentSlice wikiSlice = adapter.findActiveRoots(wikiTarget, mode, 0, 10);
            assertThat(wikiSlice.items()).extracting(Comment::getId).containsExactly(wikiRootId);

            CommentSlice novelSlice = adapter.findActiveRoots(novelTarget, mode, 0, 10);
            assertThat(novelSlice.items()).extracting(Comment::getId).containsExactly(novelRootId);
        }
    }

    // =========================================================================
    // 3. ROOT SLICE PAGINATION
    // =========================================================================

    @Test
    @DisplayName("Should paginate active roots across consecutive slices without duplicates or dropped items")
    void shouldPaginateActiveRootsCorrectly() {
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        // Create 5 active roots with increasing timestamps
        Instant base = Instant.parse("2026-09-16T10:00:00Z");
        for (int i = 1; i <= 5; i++) {
            UUID id = UUID.fromString(String.format("00000000-0000-0000-0000-00000000000%d", i));
            adapter.save(Comment.createRoot(id, target, authorId, "Root " + i, base.plusSeconds(i * 60)));
        }

        // Page 0 (size 2) -> roots 5, 4; hasNext = true
        CommentSlice page0 = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 0, 2);
        assertThat(page0.page()).isEqualTo(0);
        assertThat(page0.size()).isEqualTo(2);
        assertThat(page0.hasNext()).isTrue();
        assertThat(page0.items()).hasSize(2);
        assertThat(page0.items().get(0).getBody()).isEqualTo("Root 5");
        assertThat(page0.items().get(1).getBody()).isEqualTo("Root 4");

        // Page 1 (size 2) -> roots 3, 2; hasNext = true
        CommentSlice page1 = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 1, 2);
        assertThat(page1.page()).isEqualTo(1);
        assertThat(page1.size()).isEqualTo(2);
        assertThat(page1.hasNext()).isTrue();
        assertThat(page1.items()).hasSize(2);
        assertThat(page1.items().get(0).getBody()).isEqualTo("Root 3");
        assertThat(page1.items().get(1).getBody()).isEqualTo("Root 2");

        // Page 2 (size 2) -> root 1; hasNext = false (last page)
        CommentSlice page2 = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 2, 2);
        assertThat(page2.page()).isEqualTo(2);
        assertThat(page2.size()).isEqualTo(2);
        assertThat(page2.hasNext()).isFalse();
        assertThat(page2.items()).hasSize(1);
        assertThat(page2.items().get(0).getBody()).isEqualTo("Root 1");

        // Page 3 (size 2) -> beyond total items -> empty list; hasNext = false
        CommentSlice page3 = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 3, 2);
        assertThat(page3.page()).isEqualTo(3);
        assertThat(page3.size()).isEqualTo(2);
        assertThat(page3.hasNext()).isFalse();
        assertThat(page3.items()).isEmpty();
    }

    @Test
    @DisplayName("Should validate pagination input arguments")
    void shouldValidatePaginationArguments() {
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());

        assertThatThrownBy(() -> adapter.findActiveRoots(null, CommentSortMode.FEATURED, 0, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CommentTarget cannot be null");

        assertThatThrownBy(() -> adapter.findActiveRoots(target, CommentSortMode.FEATURED, -1, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Page index cannot be negative");

        assertThatThrownBy(() -> adapter.findActiveRoots(target, CommentSortMode.FEATURED, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Page size must be greater than zero");

        assertThatThrownBy(() -> adapter.findActiveRoots(target, CommentSortMode.FEATURED, 0, -5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Page size must be greater than zero");
    }

    // =========================================================================
    // 4. FLAT THREAD REPLIES QUERY
    // =========================================================================

    @Test
    @DisplayName("Should return all multi-level replies in a flat list ordered createdAt ASC, id ASC, including tombstones and excluding roots/other threads")
    void shouldReturnFlatThreadRepliesWithCorrectOrderingAndInclusions() {
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();

        // 1. Thread A root
        UUID rootAId = UUID.randomUUID();
        Comment rootA = Comment.createRoot(rootAId, target, authorId, "Thread A Root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(rootA);

        // 2. Reply B -> A (direct reply) at t1
        UUID replyBId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        Instant t1 = Instant.parse("2026-09-16T10:05:00Z");
        Comment replyB = Comment.createReply(replyBId, rootA, authorId, "Reply B to A", t1);
        adapter.save(replyB);

        // 3. Reply C -> B (nested reply) at t2
        UUID replyCId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        Instant t2 = Instant.parse("2026-09-16T10:10:00Z");
        Comment replyC = Comment.createReply(replyCId, replyB, authorId, "Reply C to B", t2);
        adapter.save(replyC);

        // 4. Reply D -> C (nested reply replying to active C) at t3
        UUID replyDId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        Instant t3 = Instant.parse("2026-09-16T10:20:00Z");
        Comment replyD = Comment.createReply(replyDId, replyC, authorId, "Reply D to C", t3);
        adapter.save(replyD);

        // Soft-delete C after D has already replied to it, updating C in DB to tombstone
        replyC.delete(Instant.parse("2026-09-16T10:25:00Z"));
        adapter.save(replyC);

        // 5. Reply E -> A (another direct reply to root A) at t3 (same timestamp as D, different ID for ASC tie-breaker)
        // D ID: "dddd...", E ID: "1111..." -> E is lower than D, so E comes before D under ASC!
        UUID replyEId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        Comment replyE = Comment.createReply(replyEId, rootA, authorId, "Reply E to A", t3);
        adapter.save(replyE);

        // 6. Unrelated Thread X and Reply Y -> X
        UUID rootXId = UUID.randomUUID();
        Comment rootX = Comment.createRoot(rootXId, target, authorId, "Thread X Root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(rootX);

        UUID replyYId = UUID.randomUUID();
        Comment replyY = Comment.createReply(replyYId, rootX, authorId, "Reply Y to X", Instant.parse("2026-09-16T10:02:00Z"));
        adapter.save(replyY);

        // Query flat replies for Thread A
        List<Comment> threadAReplies = adapter.findThreadReplies(rootAId);

        // Assertions:
        // - Root A is NOT in replies list
        // - Reply Y is NOT in replies list
        // - Contains exactly 4 replies: B, C, E, D
        // - Includes DELETED reply C as tombstone
        // - Ordered by createdAt ASC, id ASC:
        //   1. B (t1 = 10:05)
        //   2. C (t2 = 10:10, DELETED)
        //   3. E (t3 = 10:20, id: 1111...)
        //   4. D (t3 = 10:20, id: dddd...)
        assertThat(threadAReplies).hasSize(4);

        List<UUID> replyIds = threadAReplies.stream().map(Comment::getId).toList();
        assertThat(replyIds).containsExactly(replyBId, replyCId, replyEId, replyDId);

        // Verify flat ancestry for every reply:
        // B: parent = A, threadRoot = A
        Comment replyBResult = threadAReplies.get(0);
        assertThat(replyBResult.getId()).isEqualTo(replyBId);
        assertThat(replyBResult.getParentCommentId()).isEqualTo(rootAId);
        assertThat(replyBResult.getThreadRootCommentId()).isEqualTo(rootAId);

        // C: parent = B, threadRoot = A
        Comment replyCResult = threadAReplies.get(1);
        assertThat(replyCResult.getId()).isEqualTo(replyCId);
        assertThat(replyCResult.getParentCommentId()).isEqualTo(replyBId);
        assertThat(replyCResult.getThreadRootCommentId()).isEqualTo(rootAId);

        // E: parent = A, threadRoot = A
        Comment replyEResult = threadAReplies.get(2);
        assertThat(replyEResult.getId()).isEqualTo(replyEId);
        assertThat(replyEResult.getParentCommentId()).isEqualTo(rootAId);
        assertThat(replyEResult.getThreadRootCommentId()).isEqualTo(rootAId);

        // D: parent = C, threadRoot = A
        Comment replyDResult = threadAReplies.get(3);
        assertThat(replyDResult.getId()).isEqualTo(replyDId);
        assertThat(replyDResult.getParentCommentId()).isEqualTo(replyCId);
        assertThat(replyDResult.getThreadRootCommentId()).isEqualTo(rootAId);

        // Verify deleted reply tombstone integrity
        assertThat(replyCResult.getStatus()).isEqualTo(CommentStatus.DELETED);
        assertThat(replyCResult.getBody()).isNull();
    }

    @Test
    @DisplayName("Should return empty list for non-existent thread root ID and throw for null ID")
    void shouldHandleMissingAndNullThreadRootId() {
        assertThat(adapter.findThreadReplies(UUID.randomUUID())).isEmpty();

        assertThatThrownBy(() -> adapter.findThreadReplies(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Thread root comment ID cannot be null.");
    }

    // =========================================================================
    // 5. PESSIMISTIC LOCKING (FIND BY ID FOR UPDATE) & CONCURRENCY
    // =========================================================================

    @Test
    @DisplayName("Should throw IllegalArgumentException when findByIdForUpdate is called with null ID inside an active transaction")
    void shouldThrowWhenFindByIdForUpdateWithNullId() {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> txTemplate.execute(status -> adapter.findByIdForUpdate(null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Comment ID cannot be null.");
    }

    @Test
    @DisplayName("Should fail fast with IllegalTransactionStateException when findByIdForUpdate is called without an active transaction")
    void shouldFailFastWhenFindByIdForUpdateCalledWithoutActiveTransaction() {
        UUID commentId = UUID.randomUUID();

        assertThatThrownBy(() -> adapter.findByIdForUpdate(commentId))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("No existing transaction found for transaction marked with propagation 'mandatory'");
    }

    @Test
    @DisplayName("Should return empty Optional when findByIdForUpdate is called with missing ID")
    void shouldReturnEmptyOptionalWhenFindByIdForUpdateWithMissingId() {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        Optional<Comment> result = txTemplate.execute(status -> adapter.findByIdForUpdate(UUID.randomUUID()));
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should return domain aggregate when findByIdForUpdate is called with existing ID")
    void shouldReturnAggregateWhenFindByIdForUpdateWithExistingId() {
        UUID commentId = UUID.randomUUID();
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-09-16T10:00:00Z");
        Comment root = Comment.createRoot(commentId, target, authorId, "Root for update", createdAt);
        adapter.save(root);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        Optional<Comment> found = txTemplate.execute(status -> adapter.findByIdForUpdate(commentId));
        assertThat(found).isPresent();
        assertThat(found.get().getId()).isEqualTo(commentId);
        assertThat(found.get().getBody()).isEqualTo("Root for update");
        assertThat(found.get().getStatus()).isEqualTo(CommentStatus.ACTIVE);
    }

    @Test
    @DisplayName("Should serialize concurrent mutations and prevent stale resurrection via findByIdForUpdate")
    void shouldSerializeConcurrentMutationsAndPreventStaleResurrectionWithFindByIdForUpdate() throws Exception {
        UUID commentId = UUID.randomUUID();
        CommentTarget target = CommentTarget.novelChapter(UUID.randomUUID());
        UUID authorId = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-09-16T10:00:00Z");
        Comment root = Comment.createRoot(commentId, target, authorId, "Initial content", t1);
        adapter.save(root);

        CountDownLatch thread1LockedRow = new CountDownLatch(1);
        CountDownLatch thread2AttemptingLock = new CountDownLatch(1);
        AtomicBoolean thread2ObservedTombstone = new AtomicBoolean(false);

        TransactionTemplate txTemplate1 = new TransactionTemplate(transactionManager);
        txTemplate1.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate txTemplate2 = new TransactionTemplate(transactionManager);
        txTemplate2.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> future1 = executor.submit(() -> {
                txTemplate1.execute(status -> {
                    Comment comment = adapter.findByIdForUpdate(commentId).orElseThrow();
                    thread1LockedRow.countDown();
                    try {
                        thread2AttemptingLock.await(5, TimeUnit.SECONDS);
                        // Brief pause allowing thread 2 to reach and block on findByIdForUpdate
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    comment.delete(Instant.parse("2026-09-16T10:05:00Z"));
                    adapter.save(comment);
                    return null;
                });
            });

            Future<?> future2 = executor.submit(() -> {
                try {
                    thread1LockedRow.await(5, TimeUnit.SECONDS);
                    thread2AttemptingLock.countDown();
                    txTemplate2.execute(status -> {
                        // Blocks in MySQL InnoDB until txTemplate1 commits
                        Comment comment = adapter.findByIdForUpdate(commentId).orElseThrow();
                        if (comment.isDeleted()) {
                            thread2ObservedTombstone.set(true);
                        } else {
                            comment.edit("Stale overwrite", Instant.parse("2026-09-16T10:06:00Z"));
                            adapter.save(comment);
                        }
                        return null;
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            future1.get(10, TimeUnit.SECONDS);
            future2.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertThat(thread2ObservedTombstone.get()).isTrue();
        Comment finalComment = adapter.findById(commentId).orElseThrow();
        assertThat(finalComment.isDeleted()).isTrue();
        assertThat(finalComment.getStatus()).isEqualTo(CommentStatus.DELETED);
        assertThat(finalComment.getBody()).isNull();
    }

    @Test
    @DisplayName("Should fail fast with IllegalTransactionStateException when lockAllCommentsByTarget is called without an active transaction")
    void shouldFailFastWhenLockAllCommentsByTargetCalledWithoutActiveTransaction() {
        UUID targetId = UUID.randomUUID();

        assertThatThrownBy(() -> adapter.lockAllCommentsByTarget(com.universe.interaction.domain.CommentTargetType.COMMUNITY_POST, targetId))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("No existing transaction found for transaction marked with propagation 'mandatory'");
    }

    @Test
    @DisplayName("Should return all comments for target locked in canonical id ASC order")
    void shouldLockAllCommentsByTargetInAscendingOrder() {
        UUID targetId = UUID.randomUUID();
        CommentTarget target = CommentTarget.communityPost(targetId);
        UUID authorId = UUID.randomUUID();

        // Deliberately create timestamps in reverse order compared to UUID string order
        UUID id1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID id2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID id3 = UUID.fromString("33333333-3333-3333-3333-333333333333");

        Instant t1 = Instant.parse("2026-09-16T10:10:00Z"); // id1 created latest
        Instant t2 = Instant.parse("2026-09-16T10:05:00Z"); // id2 created middle
        Instant t3 = Instant.parse("2026-09-16T10:00:00Z"); // id3 created earliest

        Comment root3 = Comment.createRoot(id3, target, authorId, "Root 3", t3);
        adapter.save(root3);

        Comment root1 = Comment.createRoot(id1, target, authorId, "Root 1", t1);
        adapter.save(root1);

        Comment reply2 = Comment.createReply(id2, root3, authorId, "Reply 2", t2);
        adapter.save(reply2);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        List<Comment> locked = txTemplate.execute(status ->
                adapter.lockAllCommentsByTarget(com.universe.interaction.domain.CommentTargetType.COMMUNITY_POST, targetId)
        );

        assertThat(locked).hasSize(3);
        assertThat(locked.get(0).getId()).isEqualTo(id1);
        assertThat(locked.get(1).getId()).isEqualTo(id2);
        assertThat(locked.get(2).getId()).isEqualTo(id3);
    }

    @Test
    @DisplayName("Should physically acquire locks in ascending ID order during multi-row lockAllCommentsByTarget")
    void shouldPhysicallyAcquireLocksInAscendingIdOrder() throws Exception {
        UUID targetId = UUID.randomUUID();
        CommentTarget target = CommentTarget.communityPost(targetId);
        UUID authorId = UUID.randomUUID();

        UUID lowerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID higherId = UUID.fromString("99999999-9999-9999-9999-999999999999");

        // Seed lowerId with LATER timestamp and higherId with EARLIER timestamp
        // to prove physical acquisition follows canonical id ASC order (not createdAt or insertion order)
        Comment rootHigher = Comment.createRoot(higherId, target, authorId, "Higher ID Root", Instant.parse("2026-09-16T10:00:00Z"));
        adapter.save(rootHigher);

        Comment rootLower = Comment.createRoot(lowerId, target, authorId, "Lower ID Root", Instant.parse("2026-09-16T10:30:00Z"));
        adapter.save(rootLower);

        CountDownLatch holdLockedLowerIdLatch = new CountDownLatch(1);
        CountDownLatch bulkAttemptingLatch = new CountDownLatch(1);
        CountDownLatch probeFinishedLatch = new CountDownLatch(1);
        AtomicBoolean higherIdProbeAcquired = new AtomicBoolean(false);

        TransactionTemplate txHold = new TransactionTemplate(transactionManager);
        txHold.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate txBulk = new TransactionTemplate(transactionManager);
        txBulk.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate txProbe = new TransactionTemplate(transactionManager);
        txProbe.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            // Thread 1: Tx HOLD acquires exclusive lock on lowerId
            Future<?> fHold = executor.submit(() -> {
                txHold.execute(status -> {
                    Comment lockedLower = adapter.findByIdForUpdate(lowerId).orElseThrow();
                    holdLockedLowerIdLatch.countDown();
                    try {
                        probeFinishedLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return lockedLower;
                });
            });

            assertThat(holdLockedLowerIdLatch.await(5, TimeUnit.SECONDS)).isTrue();

            // Thread 2: Tx BULK calls lockAllCommentsByTarget (which scans via idx_interaction_comments_target_id in id ASC)
            // It encounters lowerId first, and BLOCKS on Tx HOLD. It has NOT yet reached or locked higherId!
            Future<?> fBulk = executor.submit(() -> {
                bulkAttemptingLatch.countDown();
                txBulk.execute(status ->
                        adapter.lockAllCommentsByTarget(com.universe.interaction.domain.CommentTargetType.COMMUNITY_POST, targetId)
                );
            });

            assertThat(bulkAttemptingLatch.await(5, TimeUnit.SECONDS)).isTrue();
            // Allow brief pause to ensure Tx BULK is waiting inside InnoDB for lowerId
            Thread.sleep(200);

            // Thread 3: Tx PROBE attempts to acquire findByIdForUpdate on higherId
            // Because Tx BULK is blocked on lowerId and has not yet acquired higherId, Tx PROBE succeeds immediately!
            Future<?> fProbe = executor.submit(() -> {
                txProbe.execute(status -> {
                    Optional<Comment> probedHigher = adapter.findByIdForUpdate(higherId);
                    if (probedHigher.isPresent()) {
                        higherIdProbeAcquired.set(true);
                    }
                    return null;
                });
            });

            fProbe.get(2, TimeUnit.SECONDS);
            assertThat(higherIdProbeAcquired.get()).isTrue();

            // Release Tx HOLD so Tx BULK can complete
            probeFinishedLatch.countDown();

            fHold.get(5, TimeUnit.SECONDS);
            fBulk.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should verify EXPLAIN plan forces idx_interaction_comments_target_id and eliminates filesort")
    void shouldVerifyExplainPlanForcesTargetIdIndexWithoutFilesort() {
        UUID targetId = UUID.randomUUID();
        CommentTarget target = CommentTarget.communityPost(targetId);
        UUID authorId = UUID.randomUUID();

        // Seed rows with inverted timestamps vs ID order
        for (int i = 1; i <= 5; i++) {
            UUID id = UUID.fromString(String.format("%d%d%d%d%d%d%d%d-%d%d%d%d-%d%d%d%d-%d%d%d%d-%d%d%d%d%d%d%d%d%d%d%d%d", i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i, i));
            Instant ts = Instant.parse("2026-09-16T10:00:00Z").minusSeconds(i * 60);
            adapter.save(Comment.createRoot(id, target, authorId, "Root " + i, ts));
        }

        // 1. Without FORCE INDEX (optimizer choice)
        List<java.util.Map<String, Object>> unforcedExplain = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM interaction_comments WHERE target_type = ? AND target_id = ? ORDER BY id ASC FOR UPDATE",
                "COMMUNITY_POST", targetId.toString()
        );
        System.out.println("=== UNFORCED EXPLAIN OUTPUT ===");
        unforcedExplain.forEach(System.out::println);

        // 2. Production query with FORCE INDEX (idx_interaction_comments_target_id)
        List<java.util.Map<String, Object>> forcedExplain = jdbcTemplate.queryForList(
                "EXPLAIN SELECT * FROM interaction_comments FORCE INDEX (idx_interaction_comments_target_id) WHERE target_type = ? AND target_id = ? ORDER BY id ASC FOR UPDATE",
                "COMMUNITY_POST", targetId.toString()
        );
        System.out.println("=== FORCED EXPLAIN OUTPUT ===");
        forcedExplain.forEach(System.out::println);

        assertThat(forcedExplain).isNotEmpty();
        java.util.Map<String, Object> row = forcedExplain.get(0);
        assertThat(row.get("key")).isEqualTo("idx_interaction_comments_target_id");
        String extra = (String) row.get("Extra");
        if (extra != null) {
            assertThat(extra).doesNotContain("Using filesort");
        }
    }

    @Test
    @DisplayName("Audit indexes and EXPLAIN access path for FEATURED query")
    void shouldAuditIndexesAndExplainForFeaturedQuery() {
        System.out.println("=== SHOW INDEX FROM interaction_comments ===");
        jdbcTemplate.queryForList("SHOW INDEX FROM interaction_comments")
                .forEach(row -> System.out.println("comments index: " + row.get("Key_name") + " | col: " + row.get("Column_name") + " | seq: " + row.get("Seq_in_index")));

        System.out.println("=== SHOW INDEX FROM interaction_reactions ===");
        jdbcTemplate.queryForList("SHOW INDEX FROM interaction_reactions")
                .forEach(row -> System.out.println("reactions index: " + row.get("Key_name") + " | col: " + row.get("Column_name") + " | seq: " + row.get("Seq_in_index")));

        System.out.println("=== EXPLAIN FEATURED QUERY ===");
        List<java.util.Map<String, Object>> explainRows = jdbcTemplate.queryForList(
                "EXPLAIN SELECT c.id FROM interaction_comments c " +
                "WHERE c.target_type = 'COMMUNITY_POST' AND c.target_id = '00000000-0000-0000-0000-000000000001' " +
                "  AND c.parent_comment_id IS NULL AND c.status = 'ACTIVE' " +
                "ORDER BY ( " +
                "  (SELECT COUNT(r.id) FROM interaction_reactions r WHERE r.target_type = 'COMMENT' AND r.target_id = c.id) + " +
                "  (SELECT COUNT(rep.id) FROM interaction_comments rep WHERE rep.thread_root_comment_id = c.id AND rep.status = 'ACTIVE') " +
                ") DESC, c.created_at DESC, c.id DESC LIMIT 10"
        );
        explainRows.forEach(System.out::println);
        assertThat(explainRows).isNotEmpty();
    }

    // =========================================================================
    // 6. FIND ACTIVE ROOT COMMENT IDS
    // =========================================================================

    @Test
    @DisplayName("findActiveRootCommentIds: returns only active root IDs for the target, ignoring deleted roots, replies, and other targets")
    void shouldFindOnlyActiveRootCommentIds() {
        UUID chapter1 = UUID.randomUUID();
        UUID chapter2 = UUID.randomUUID();
        CommentTarget target1 = CommentTarget.novelChapter(chapter1);
        CommentTarget target2 = CommentTarget.novelChapter(chapter2);
        UUID authorId = UUID.randomUUID();

        // 1. Active root on target1
        UUID activeRoot1 = UUID.randomUUID();
        Comment savedRoot1 = adapter.save(Comment.createRoot(activeRoot1, target1, authorId, "Active root 1", Instant.parse("2026-09-16T10:00:00Z")));

        // 2. Another active root on target1
        UUID activeRoot2 = UUID.randomUUID();
        adapter.save(Comment.createRoot(activeRoot2, target1, authorId, "Active root 2", Instant.parse("2026-09-16T10:01:00Z")));

        // 3. Deleted root on target1
        UUID deletedRoot = UUID.randomUUID();
        Comment delRoot = Comment.createRoot(deletedRoot, target1, authorId, "Deleted root", Instant.parse("2026-09-16T10:02:00Z"));
        delRoot.delete(Instant.parse("2026-09-16T10:03:00Z"));
        adapter.save(delRoot);

        // 4. Reply under activeRoot1 on target1
        UUID replyId = UUID.randomUUID();
        adapter.save(Comment.createReply(replyId, savedRoot1, authorId, "Reply 1", Instant.parse("2026-09-16T10:04:00Z")));

        // 5. Active root on target2
        UUID activeRootTarget2 = UUID.randomUUID();
        adapter.save(Comment.createRoot(activeRootTarget2, target2, authorId, "Root on target2", Instant.parse("2026-09-16T10:05:00Z")));

        List<UUID> rootIds = adapter.findActiveRootCommentIds(target1);

        assertThat(rootIds).containsExactlyInAnyOrder(activeRoot1, activeRoot2);
        assertThat(rootIds).doesNotContain(deletedRoot, replyId, activeRootTarget2);
    }

    // =========================================================================
    // 7. GET METRICS FOR TARGET (DIRECT PERSISTENCE AGGREGATE)
    // =========================================================================

    @Test
    @DisplayName("A. no comments -> threadCount=0, commentCount=0")
    void shouldReturnZeroMetricsWhenTargetHasNoComments() {
        CommentTarget target = CommentTarget.wikiArticle(UUID.randomUUID());
        CommentTargetMetrics metrics = adapter.getMetricsForTarget(target);

        assertThat(metrics.threadCount()).isZero();
        assertThat(metrics.commentCount()).isZero();
    }

    @Test
    @DisplayName("B. 2 active roots + 4 active replies -> threadCount=2, commentCount=6")
    void shouldReturnAccurateMetricsForActiveRootsAndReplies() {
        UUID articleId = UUID.randomUUID();
        CommentTarget target = CommentTarget.wikiArticle(articleId);
        UUID authorId = UUID.randomUUID();

        // Root 1 with 3 replies
        Comment root1 = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Root 1", Instant.parse("2026-09-19T10:00:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root1, authorId, "Reply 1.1", Instant.parse("2026-09-19T10:01:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root1, authorId, "Reply 1.2", Instant.parse("2026-09-19T10:02:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root1, authorId, "Reply 1.3", Instant.parse("2026-09-19T10:03:00Z")));

        // Root 2 with 1 reply
        Comment root2 = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Root 2", Instant.parse("2026-09-19T10:04:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root2, authorId, "Reply 2.1", Instant.parse("2026-09-19T10:05:00Z")));

        CommentTargetMetrics metrics = adapter.getMetricsForTarget(target);

        assertThat(metrics.threadCount()).isEqualTo(2);
        assertThat(metrics.commentCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("C. deleted root with active descendants -> entire deleted-root thread excluded")
    void shouldExcludeEntireDeletedRootThread() {
        UUID articleId = UUID.randomUUID();
        CommentTarget target = CommentTarget.wikiArticle(articleId);
        UUID authorId = UUID.randomUUID();

        // Active root with 1 reply
        Comment activeRoot = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Active Root", Instant.parse("2026-09-19T10:00:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), activeRoot, authorId, "Active Reply", Instant.parse("2026-09-19T10:01:00Z")));

        // Deleted root with active reply
        Comment deletedRoot = Comment.createRoot(UUID.randomUUID(), target, authorId, "Deleted Root", Instant.parse("2026-09-19T10:02:00Z"));
        deletedRoot = adapter.save(deletedRoot);
        adapter.save(Comment.createReply(UUID.randomUUID(), deletedRoot, authorId, "Orphan Reply", Instant.parse("2026-09-19T10:03:00Z")));

        deletedRoot.delete(Instant.parse("2026-09-19T10:04:00Z"));
        adapter.save(deletedRoot);

        CommentTargetMetrics metrics = adapter.getMetricsForTarget(target);

        assertThat(metrics.threadCount()).isEqualTo(1);
        assertThat(metrics.commentCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("D. deleted intermediate reply with active descendant -> tombstone counts 0, active descendant counts 1")
    void shouldExcludeTombstoneAndCountActiveDescendant() {
        UUID articleId = UUID.randomUUID();
        CommentTarget target = CommentTarget.wikiArticle(articleId);
        UUID authorId = UUID.randomUUID();

        Comment root = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Root", Instant.parse("2026-09-19T10:00:00Z")));
        Comment intermediateReply = adapter.save(Comment.createReply(UUID.randomUUID(), root, authorId, "Intermediate", Instant.parse("2026-09-19T10:01:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), intermediateReply, authorId, "Active Descendant", Instant.parse("2026-09-19T10:02:00Z")));

        // Soft-delete intermediate reply (tombstone)
        intermediateReply.delete(Instant.parse("2026-09-19T10:03:00Z"));
        adapter.save(intermediateReply);

        CommentTargetMetrics metrics = adapter.getMetricsForTarget(target);

        // 1 root + 1 active descendant = 2 active comments (tombstone is 0)
        assertThat(metrics.threadCount()).isEqualTo(1);
        assertThat(metrics.commentCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("E. comments from another CommentTarget are excluded")
    void shouldExcludeCommentsFromAnotherTarget() {
        UUID article1 = UUID.randomUUID();
        UUID article2 = UUID.randomUUID();
        CommentTarget target1 = CommentTarget.wikiArticle(article1);
        CommentTarget target2 = CommentTarget.wikiArticle(article2);
        UUID authorId = UUID.randomUUID();

        Comment root1 = adapter.save(Comment.createRoot(UUID.randomUUID(), target1, authorId, "Root Art 1", Instant.parse("2026-09-19T10:00:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root1, authorId, "Reply Art 1", Instant.parse("2026-09-19T10:01:00Z")));

        Comment root2 = adapter.save(Comment.createRoot(UUID.randomUUID(), target2, authorId, "Root Art 2", Instant.parse("2026-09-19T10:02:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), root2, authorId, "Reply Art 2", Instant.parse("2026-09-19T10:03:00Z")));

        CommentTargetMetrics metricsTarget1 = adapter.getMetricsForTarget(target1);
        assertThat(metricsTarget1.threadCount()).isEqualTo(1);
        assertThat(metricsTarget1.commentCount()).isEqualTo(2);

        CommentTargetMetrics metricsTarget2 = adapter.getMetricsForTarget(target2);
        assertThat(metricsTarget2.threadCount()).isEqualTo(1);
        assertThat(metricsTarget2.commentCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("F. Wiki and Novel target types remain isolated with identical UUID")
    void shouldIsolateWikiAndNovelTargetTypes() {
        UUID sharedId = UUID.randomUUID();
        CommentTarget wikiTarget = CommentTarget.wikiArticle(sharedId);
        CommentTarget novelTarget = CommentTarget.novelChapter(sharedId);
        UUID authorId = UUID.randomUUID();

        Comment wikiRoot = adapter.save(Comment.createRoot(UUID.randomUUID(), wikiTarget, authorId, "Wiki Root", Instant.parse("2026-09-19T10:00:00Z")));
        adapter.save(Comment.createReply(UUID.randomUUID(), wikiRoot, authorId, "Wiki Reply", Instant.parse("2026-09-19T10:01:00Z")));

        CommentTargetMetrics wikiMetrics = adapter.getMetricsForTarget(wikiTarget);
        assertThat(wikiMetrics.threadCount()).isEqualTo(1);
        assertThat(wikiMetrics.commentCount()).isEqualTo(2);

        CommentTargetMetrics novelMetrics = adapter.getMetricsForTarget(novelTarget);
        assertThat(novelMetrics.threadCount()).isZero();
        assertThat(novelMetrics.commentCount()).isZero();
    }

    // =========================================================================
    // ATOMIC SINGLE-STATEMENT ROOT VALIDATION + REPLY HYDRATION (SHARED-OPT1B)
    // =========================================================================

    @Test
    @DisplayName("Atomic UNION ALL maps all fields, keeps 0-reply roots, keeps tombstone ancestry, excludes other targets, and fails closed on corrupt cross-target reply")
    void shouldHydrateActiveThreadCommentsAtomicallyWithFullIntegrityAndMapping() {
        UUID titleId = UUID.randomUUID();
        UUID otherTitleId = UUID.randomUUID();
        CommentTarget screenTarget = CommentTarget.screenTitle(titleId);
        CommentTarget otherTarget = CommentTarget.screenTitle(otherTitleId);
        UUID authorA = UUID.randomUUID();
        UUID authorB = UUID.randomUUID();
        UUID originEntryId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-11-19T10:00:00Z");

        // Zero-reply root with high-hex UUID (> '8') and originScreenEntryId
        UUID zeroReplyRootId = UUID.fromString("f0000000-0000-0000-0000-000000000001");
        Comment zeroReplyRoot = adapter.save(Comment.createRoot(
                zeroReplyRootId, screenTarget, authorA, "Zero-reply root", t0, originEntryId
        ));

        // Nested root with low-hex UUID (< '8') at same timestamp (tie-break test: f... DESC before 1...)
        UUID nestedRootId = UUID.fromString("10000000-0000-0000-0000-000000000001");
        Comment nestedRoot = adapter.save(Comment.createRoot(
                nestedRootId, screenTarget, authorA, "Nested root", t0, null
        ));

        Comment tombstoneParent = adapter.save(Comment.createReply(
                UUID.randomUUID(), nestedRoot, authorB, "Parent deleted later", t0.plusSeconds(1)
        ));
        Comment activeChild = adapter.save(Comment.createReply(
                UUID.randomUUID(), tombstoneParent, authorA, "Active nested child", t0.plusSeconds(2)
        ));
        Comment deletedLeaf = adapter.save(Comment.createReply(
                UUID.randomUUID(), nestedRoot, authorB, "Deleted leaf", t0.plusSeconds(3)
        ));
        tombstoneParent.delete(t0.plusSeconds(10));
        adapter.save(tombstoneParent);
        deletedLeaf.delete(t0.plusSeconds(11));
        adapter.save(deletedLeaf);

        // Deleted root + foreign-target root (must both be excluded)
        Comment deletedRoot = adapter.save(Comment.createRoot(
                UUID.randomUUID(), screenTarget, authorA, "Deleted root", t0.plusSeconds(4)
        ));
        deletedRoot.delete(t0.plusSeconds(12));
        adapter.save(deletedRoot);

        Comment foreignRoot = adapter.save(Comment.createRoot(
                UUID.randomUUID(), otherTarget, authorA, "Foreign root", t0.plusSeconds(5)
        ));
        adapter.save(Comment.createReply(
                UUID.randomUUID(), foreignRoot, authorB, "Foreign reply", t0.plusSeconds(6)
        ));

        List<Comment> rawBatch = adapter.findActiveThreadCommentsByRootIds(
                screenTarget,
                List.of(zeroReplyRootId, nestedRootId, zeroReplyRootId, deletedRoot.getId(), foreignRoot.getId())
        );
        // 2 active roots + 3 replies (tombstoneParent, activeChild, deletedLeaf) = 5 rows
        assertThat(rawBatch).hasSize(5);

        Comment reloadedDeletedLeaf = rawBatch.stream()
                .filter(c -> c.getId().equals(deletedLeaf.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(reloadedDeletedLeaf.isDeleted()).isTrue();
        assertThat(reloadedDeletedLeaf.getDeletedAt()).isEqualTo(t0.plusSeconds(11));
        assertThat(reloadedDeletedLeaf.getBody()).isNull();

        List<CommentThreadView> threads = getCommentThreadsByRootIdsUseCase.execute(
                screenTarget,
                List.of(nestedRootId, zeroReplyRootId, deletedRoot.getId(), foreignRoot.getId())
        );
        assertThat(threads).hasSize(2);
        // Zero-reply root first due to CHAR(36) DESC tie-breaker ('f...' > '1...')
        assertThat(threads.get(0).root().id()).isEqualTo(zeroReplyRoot.getId());
        assertThat(threads.get(0).root().originScreenEntryId()).isEqualTo(originEntryId);
        assertThat(threads.get(0).replies()).isEmpty();

        assertThat(threads.get(1).root().id()).isEqualTo(nestedRoot.getId());
        assertThat(threads.get(1).replies()).hasSize(2);
        assertThat(threads.get(1).replies().get(0).id()).isEqualTo(tombstoneParent.getId());
        assertThat(threads.get(1).replies().get(0).tombstone()).isTrue();
        assertThat(threads.get(1).replies().get(0).replyToAuthorUserId()).isEqualTo(authorA);
        assertThat(threads.get(1).replies().get(1).id()).isEqualTo(activeChild.getId());
        assertThat(threads.get(1).replies().get(1).tombstone()).isFalse();
        assertThat(threads.get(1).replies().get(1).replyToAuthorUserId()).isNull();

        // Corrupt foreign-target reply under active root must still surface and fail closed
        UUID corruptReplyId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO interaction_comments (id, target_type, target_id, author_user_id, parent_comment_id, thread_root_comment_id, body, status, created_at, updated_at, deleted_at, origin_screen_entry_id)
                VALUES (?, 'WIKI_ARTICLE', ?, ?, ?, ?, 'Corrupt cross-target reply', 'ACTIVE', ?, ?, NULL, NULL)
                """,
                corruptReplyId.toString(),
                otherTitleId.toString(),
                authorB.toString(),
                zeroReplyRootId.toString(),
                zeroReplyRootId.toString(),
                java.sql.Timestamp.from(t0.plusSeconds(7)),
                java.sql.Timestamp.from(t0.plusSeconds(7))
        );

        assertThatThrownBy(() -> getCommentThreadsByRootIdsUseCase.execute(screenTarget, List.of(zeroReplyRootId)))
                .isInstanceOf(CommentThreadIntegrityException.class);
    }

    @Test
    @DisplayName("Real multi-TX READ COMMITTED: concurrent delete, moderator root+replies delete, concurrent edit, and same-EntityManager L1 delete safety")
    void shouldMaintainConcurrencySafetyAcrossRealReadCommittedTransactions() {
        UUID titleId = UUID.randomUUID();
        CommentTarget target = CommentTarget.screenTitle(titleId);
        UUID authorId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-11-19T12:00:00Z");

        Comment survivingRoot = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Surviving initial", t0));
        Comment leafRootToDelete = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Leaf root", t0.plusSeconds(1)));
        Comment moderatedRoot = adapter.save(Comment.createRoot(UUID.randomUUID(), target, authorId, "Moderated root", t0.plusSeconds(2)));
        Comment moderatedReply = adapter.save(Comment.createReply(UUID.randomUUID(), moderatedRoot, authorId, "Moderated reply", t0.plusSeconds(3)));

        TransactionTemplate readCommittedTx = new TransactionTemplate(transactionManager);
        readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        readCommittedTx.setReadOnly(true);

        TransactionTemplate writeTx = new TransactionTemplate(transactionManager);
        writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        writeTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        // 1. Concurrent edits + deletes executed in a separate committed TX between slice query and thread query
        List<CommentThreadView> resultAfterSeparateDeletes = readCommittedTx.execute(status -> {
            // Simulate initial slice read in same EntityManager (loads survivingRoot, leafRootToDelete, moderatedRoot into L1!)
            CommentSlice slice = adapter.findActiveRoots(target, CommentSortMode.NEWEST, 0, 20);
            assertThat(slice.items()).hasSize(3);

            // External writer commits concurrently on a separate REQUIRES_NEW DB connection:
            writeTx.executeWithoutResult(wStatus -> {
                // a) Author hard-deletes leafRootToDelete
                jdbcTemplate.update("DELETE FROM interaction_comments WHERE id = ?", leafRootToDelete.getId().toString());
                // b) Moderator atomically deletes moderatedRoot + moderatedReply
                jdbcTemplate.update(
                        "DELETE FROM interaction_comments WHERE id IN (?, ?)",
                        moderatedReply.getId().toString(),
                        moderatedRoot.getId().toString()
                );
                // c) Author adds a new reply to survivingRoot and edits survivingRoot
                jdbcTemplate.update(
                        "UPDATE interaction_comments SET body = 'Surviving edited', updated_at = ? WHERE id = ?",
                        java.sql.Timestamp.from(t0.plusSeconds(20)),
                        survivingRoot.getId().toString()
                );
                jdbcTemplate.update(
                        """
                        INSERT INTO interaction_comments (id, target_type, target_id, author_user_id, parent_comment_id, thread_root_comment_id, body, status, created_at, updated_at, deleted_at, origin_screen_entry_id)
                        VALUES (?, 'SCREEN_TITLE', ?, ?, ?, ?, 'Concurrent new reply', 'ACTIVE', ?, ?, NULL, NULL)
                        """,
                        UUID.randomUUID().toString(),
                        titleId.toString(),
                        authorId.toString(),
                        survivingRoot.getId().toString(),
                        survivingRoot.getId().toString(),
                        java.sql.Timestamp.from(t0.plusSeconds(21)),
                        java.sql.Timestamp.from(t0.plusSeconds(21))
                );
            });

            // Within same EntityManager under READ COMMITTED: deleted roots are NOT in JDBC ResultSet so L1 does NOT resurrect them!
            return getCommentThreadsByRootIdsUseCase.execute(
                    target,
                    List.of(moderatedRoot.getId(), leafRootToDelete.getId(), survivingRoot.getId())
            );
        });

        assertThat(resultAfterSeparateDeletes).hasSize(1);
        assertThat(resultAfterSeparateDeletes.get(0).root().id()).isEqualTo(survivingRoot.getId());
        assertThat(resultAfterSeparateDeletes.get(0).replies())
                .extracting(CommentReadItem::body)
                .containsExactly("Concurrent new reply");

        // Fresh EntityManager in next READ COMMITTED transaction observes edited root body too
        entityManager.clear();
        List<CommentThreadView> freshTxResult = readCommittedTx.execute(status ->
                getCommentThreadsByRootIdsUseCase.execute(target, List.of(survivingRoot.getId()))
        );
        assertThat(freshTxResult).hasSize(1);
        assertThat(freshTxResult.get(0).root().body()).isEqualTo("Surviving edited");
        assertThat(freshTxResult.get(0).replies()).hasSize(1);
    }
}
