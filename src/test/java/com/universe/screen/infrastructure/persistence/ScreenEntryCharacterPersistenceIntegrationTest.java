package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.DuplicateScreenEntryCharacterException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        ScreenTitlePersistenceAdapter.class,
        ScreenEntryPersistenceAdapter.class,
        ScreenEntryCharacterPersistenceAdapter.class
})
@DisplayName("ScreenEntryCharacter Real MySQL Persistence & Concurrency Integration Tests")
class ScreenEntryCharacterPersistenceIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");
    private static final Instant T2 = Instant.parse("2026-12-13T10:10:00Z");

    @DynamicPropertySource
    static void configureDatabaseProperties(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private ScreenTitleRepositoryPort titleRepository;

    @Autowired
    private ScreenEntryRepositoryPort entryRepository;

    @Autowired
    private ScreenEntryCharacterRepositoryPort characterRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private UUID titleId;
    private UUID entry1Id;
    private UUID entry2Id;

    @BeforeEach
    void setUp() {
        titleId = UUID.randomUUID();
        entry1Id = UUID.randomUUID();
        entry2Id = UUID.randomUUID();
        seedTitleAndEntries();
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM screen_entries WHERE title_id = ?", titleId.toString());
        jdbcTemplate.update("DELETE FROM screen_titles WHERE id = ?", titleId.toString());
    }

    private void seedTitleAndEntries() {
        ScreenTitle title = ScreenTitle.createDraft(
                titleId,
                "k1b-title-" + titleId.toString().substring(0, 8),
                "Kiếm Lai K1B",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                T0
        );
        titleRepository.save(title);

        entryRepository.save(ScreenEntry.createDraft(
                entry1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0
        ));
        entryRepository.save(ScreenEntry.createDraft(
                entry2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2", T0
        ));
    }

    @Test
    @DisplayName("V108 schema initializes character_revision = 0 and enforces FK, unique, CHECK constraints, and cascade delete")
    void shouldEnforceSchemaConstraintsAndSameContextCascadeDelete() {
        // Initial revision = 0 for new entries
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(0L);
        assertThat(characterRepository.findCharacterRevision(entry2Id)).contains(0L);

        UUID wikiCharA = UUID.randomUUID(); // No wiki_articles row required!
        ScreenEntryCharacter first = characterRepository.save(
                ScreenEntryCharacter.create(UUID.randomUUID(), entry1Id, wikiCharA, 0, T0)
        );
        assertThat(first.getWikiArticleId()).isEqualTo(wikiCharA);

        // Duplicate (entry1, wikiCharA) rejected by database UNIQUE constraint
        assertThatThrownBy(() -> characterRepository.save(
                ScreenEntryCharacter.create(UUID.randomUUID(), entry1Id, wikiCharA, 1, T0)
        )).isInstanceOf(DuplicateScreenEntryCharacterException.class);

        // Same wikiCharA allowed on a different ScreenEntry
        ScreenEntryCharacter onEntry2 = characterRepository.save(
                ScreenEntryCharacter.create(UUID.randomUUID(), entry2Id, wikiCharA, 0, T0)
        );
        assertThat(onEntry2.getScreenEntryId()).isEqualTo(entry2Id);

        // Invalid owner FK rejected
        assertThatThrownBy(() -> characterRepository.save(
                ScreenEntryCharacter.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 0, T0)
        )).isInstanceOf(DataIntegrityViolationException.class);

        // Negative display_order rejected by DB CHECK constraint (MySQL 8 error 3819)
        assertMysqlCheckConstraintViolation(
                () -> jdbcTemplate.update("""
                        INSERT INTO screen_entry_characters (id, screen_entry_id, wiki_article_id, display_order, created_at, updated_at)
                        VALUES (?, ?, ?, -1, ?, ?)
                        """, UUID.randomUUID().toString(), entry1Id.toString(), UUID.randomUUID().toString(), Timestamp.from(T0), Timestamp.from(T0)),
                "chk_screen_entry_characters_display_order"
        );

        // updated_at < created_at rejected by DB CHECK constraint (MySQL 8 error 3819)
        assertMysqlCheckConstraintViolation(
                () -> jdbcTemplate.update("""
                        INSERT INTO screen_entry_characters (id, screen_entry_id, wiki_article_id, display_order, created_at, updated_at)
                        VALUES (?, ?, ?, 0, ?, ?)
                        """, UUID.randomUUID().toString(), entry1Id.toString(), UUID.randomUUID().toString(), Timestamp.from(T1), Timestamp.from(T0)),
                "chk_screen_entry_characters_timestamps"
        );

        // Same-context hard delete of ScreenEntry cascades cleanly to screen_entry_characters
        jdbcTemplate.update("DELETE FROM screen_entries WHERE id = ?", entry1Id.toString());
        assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();
        assertThat(characterRepository.findByScreenEntryId(entry2Id)).hasSize(1);
    }

    @Test
    @DisplayName("Ordered single-entry reads, bounded multi-entry reads, reorder identity preservation, and EXPLAIN plan")
    void shouldOrderReadsDeterministicallyPreserveIdentityOnReorderAndUseOrderIndex() {
        UUID assocLowId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID assocHighId = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID assocFirstOrder = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID wikiA = UUID.randomUUID();
        UUID wikiB = UUID.randomUUID();
        UUID wikiC = UUID.randomUUID();

        characterRepository.saveAll(List.of(
                ScreenEntryCharacter.create(assocHighId, entry1Id, wikiB, 2, T0),
                ScreenEntryCharacter.create(assocLowId, entry1Id, wikiA, 2, T0),
                ScreenEntryCharacter.create(assocFirstOrder, entry1Id, wikiC, 0, T0)
        ));
        // Entry 2 shares wikiA
        UUID entry2AssocId = UUID.randomUUID();
        characterRepository.save(ScreenEntryCharacter.create(entry2AssocId, entry2Id, wikiA, 0, T0));

        // Deterministic single-entry ordering: display_order ASC, id ASC
        List<ScreenEntryCharacter> ordered = characterRepository.findByScreenEntryId(entry1Id);
        assertThat(ordered).extracting(ScreenEntryCharacter::getId)
                .containsExactly(assocFirstOrder, assocLowId, assocHighId);

        // Multi-entry bounded read preserves same Wiki UUID across both entries
        List<ScreenEntryCharacter> multi = characterRepository.findByScreenEntryIdIn(List.of(entry1Id, entry2Id, entry1Id));
        assertThat(multi).hasSize(4);
        assertThat(multi).filteredOn(c -> c.getWikiArticleId().equals(wikiA)).hasSize(2);

        // Reorder preserves immutable id and createdAt
        ScreenEntryCharacter toReorder = ordered.get(2);
        assertThat(toReorder.reorder(1, T1)).isTrue();
        characterRepository.saveAll(List.of(toReorder));

        ScreenEntryCharacter reloaded = characterRepository.findById(assocHighId).orElseThrow();
        assertThat(reloaded.getDisplayOrder()).isEqualTo(1);
        assertThat(reloaded.getCreatedAt()).isEqualTo(T0);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(T1);

        // Scoped deletion only deletes associations belonging to entry1Id
        int deleted = characterRepository.deleteByScreenEntryIdAndIds(entry1Id, List.of(assocFirstOrder, entry2AssocId));
        assertThat(deleted).isEqualTo(1);
        assertThat(characterRepository.findByScreenEntryId(entry2Id)).hasSize(1);

        // Representative MySQL EXPLAIN check for ordered single-entry query
        List<Map<String, Object>> explainRows = jdbcTemplate.queryForList(
                "EXPLAIN SELECT id, screen_entry_id, wiki_article_id, display_order, created_at, updated_at "
                        + "FROM screen_entry_characters WHERE screen_entry_id = ? ORDER BY display_order ASC, id ASC",
                entry1Id.toString()
        );
        assertThat(explainRows).isNotEmpty();
        for (Map<String, Object> row : explainRows) {
            System.out.println("[EXPLAIN_SCREEN_ENTRY_CHARACTER_ORDER] "
                    + "type=" + row.get("type")
                    + ", possible_keys=" + row.get("possible_keys")
                    + ", key=" + row.get("key")
                    + ", rows=" + row.get("rows")
                    + ", filtered=" + row.get("filtered")
                    + ", Extra=" + row.get("Extra"));
        }
        assertThat(String.valueOf(explainRows.get(0).get("possible_keys")))
                .contains("idx_screen_entry_characters_entry_order");
    }

    @Test
    @DisplayName("Durable character_revision survives ABA, empty lists, unrelated ScreenEntry saves, and atomic rollback")
    void shouldMaintainDurableRevisionAcrossAbaEmptyListParentSavesAndRollback() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        UUID wikiA = UUID.randomUUID();
        UUID wikiB = UUID.randomUUID();

        // 0 -> 1: attach [A]
        UUID assocA1 = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            assertThat(characterRepository.findCharacterRevisionForUpdate(entry1Id)).contains(0L);
            characterRepository.save(ScreenEntryCharacter.create(assocA1, entry1Id, wikiA, 0, T0));
            assertThat(characterRepository.advanceCharacterRevision(entry1Id, 0L)).isTrue();
        });
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(1L);

        // Unrelated ScreenEntry metadata/video/publish update must NOT reset character_revision or delete character links
        ScreenEntry entry1 = entryRepository.findById(entry1Id).orElseThrow();
        entry1.updateDetails("tap-1", ScreenEntryType.EPISODE, 1, "Tập 1 (Sửa tiêu đề)", "Tóm tắt mới", 1500L, UUID.randomUUID(), null, T1);
        entry1.publish(T1);
        entryRepository.save(entry1);
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(1L);
        assertThat(characterRepository.findByScreenEntryId(entry1Id)).hasSize(1);

        // Archiving entry2 retains its character rows and independent revision
        characterRepository.save(ScreenEntryCharacter.create(UUID.randomUUID(), entry2Id, wikiA, 0, T0));
        ScreenEntry entry2 = entryRepository.findById(entry2Id).orElseThrow();
        entry2.archive(T1);
        entryRepository.save(entry2);
        assertThat(characterRepository.findByScreenEntryId(entry2Id)).hasSize(1);
        assertThat(characterRepository.findCharacterRevision(entry2Id)).contains(0L);

        // 1 -> 2: replace [A] with [B]
        UUID assocB = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            characterRepository.deleteByScreenEntryIdAndIds(entry1Id, List.of(assocA1));
            characterRepository.save(ScreenEntryCharacter.create(assocB, entry1Id, wikiB, 0, T1));
            assertThat(characterRepository.advanceCharacterRevision(entry1Id, 1L)).isTrue();
        });

        // 2 -> 3: return to [A] (ABA transition!)
        UUID assocA2 = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            characterRepository.deleteByScreenEntryIdAndIds(entry1Id, List.of(assocB));
            characterRepository.save(ScreenEntryCharacter.create(assocA2, entry1Id, wikiA, 0, T2));
            assertThat(characterRepository.advanceCharacterRevision(entry1Id, 2L)).isTrue();
        });
        // Stale session holding revision 1 (when list was also [A]) is rejected!
        assertThat(characterRepository.advanceCharacterRevision(entry1Id, 1L)).isFalse();
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(3L);

        // 3 -> 4: remove final character -> empty list STILL retains durable revision = 4
        tx.executeWithoutResult(status -> {
            characterRepository.deleteByScreenEntryIdAndIds(entry1Id, List.of(assocA2));
            assertThat(characterRepository.advanceCharacterRevision(entry1Id, 3L)).isTrue();
        });
        assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(4L);
        // Entry 2 revision remains completely independent at 0
        assertThat(characterRepository.findCharacterRevision(entry2Id)).contains(0L);

        // Atomic rollback restores both association rows and revision
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            characterRepository.save(ScreenEntryCharacter.create(UUID.randomUUID(), entry1Id, wikiA, 0, T2));
            assertThat(characterRepository.advanceCharacterRevision(entry1Id, 4L)).isTrue();
            throw new IllegalStateException("Forced rollback");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();
        assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(4L);
    }

    @Test
    @DisplayName("Two-transaction REPEATABLE READ proof: locking current-reads observe committed concurrent changes")
    void shouldBreakThroughRepeatableReadSnapshotUsingLockingCurrentReads() throws Exception {
        TransactionTemplate repeatableReadTx = new TransactionTemplate(transactionManager);
        repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        UUID wikiA = UUID.randomUUID();

        CountDownLatch t1SnapshotReady = new CountDownLatch(1);
        CountDownLatch t2Committed = new CountDownLatch(1);
        AtomicReference<Throwable> t2Error = new AtomicReference<>();

        Thread t2 = new Thread(() -> {
            try {
                assertThat(t1SnapshotReady.await(5, TimeUnit.SECONDS)).isTrue();
                repeatableReadTx.executeWithoutResult(status -> {
                    assertThat(characterRepository.findCharacterRevisionForUpdate(entry1Id)).contains(0L);
                    characterRepository.save(ScreenEntryCharacter.create(UUID.randomUUID(), entry1Id, wikiA, 0, T1));
                    assertThat(characterRepository.advanceCharacterRevision(entry1Id, 0L)).isTrue();
                });
            } catch (Throwable ex) {
                t2Error.set(ex);
            } finally {
                t2Committed.countDown();
            }
        }, "k1b-repeatable-read-t2");
        t2.start();

        try {
            repeatableReadTx.executeWithoutResult(status -> {
                // 1. Establish T1 MVCC snapshot under explicit REPEATABLE READ BEFORE T2 commits
                assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(0L);
                assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();
                t1SnapshotReady.countDown();

                try {
                    assertThat(t2Committed.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }

                // 2. Verify T1's ordinary non-locking reads STILL observe the established old snapshot after T2 commits
                assertThat(characterRepository.findCharacterRevision(entry1Id)).contains(0L);
                assertThat(characterRepository.findByScreenEntryId(entry1Id)).isEmpty();

                // 3. Locking current-reads MUST break through the snapshot to observe T2's committed revision (1) and row [wikiA]
                assertThat(characterRepository.findCharacterRevisionForUpdate(entry1Id)).contains(1L);
                List<ScreenEntryCharacter> currentRows = characterRepository.findByScreenEntryIdForUpdate(entry1Id);
                assertThat(currentRows).hasSize(1);
                assertThat(currentRows.get(0).getWikiArticleId()).isEqualTo(wikiA);

                // 4. Stale CAS using pre-commit expectedRevision 0 MUST fail
                assertThat(characterRepository.advanceCharacterRevision(entry1Id, 0L)).isFalse();
            });
        } finally {
            t1SnapshotReady.countDown();
            t2.join(5000);
        }

        assertThat(t2.isAlive()).as("Background transaction thread T2 must terminate cleanly").isFalse();
        if (t2Error.get() != null) {
            throw new AssertionError("Background transaction thread T2 failed", t2Error.get());
        }
    }

    private static void assertMysqlCheckConstraintViolation(Runnable action, String expectedConstraintName) {
        assertThatThrownBy(action::run)
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> {
                    SQLException sqlEx = findSqlException(ex);
                    assertThat((Object) sqlEx)
                            .as("Underlying SQLException for MySQL 8 CHECK constraint violation (error 3819)")
                            .isNotNull();
                    assertThat(sqlEx.getErrorCode()).isEqualTo(3819);
                    assertThat(sqlEx.getMessage()).contains(expectedConstraintName);
                });
    }

    private static SQLException findSqlException(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SQLException sqlEx) {
                return sqlEx;
            }
            current = current.getCause();
        }
        return null;
    }
}
