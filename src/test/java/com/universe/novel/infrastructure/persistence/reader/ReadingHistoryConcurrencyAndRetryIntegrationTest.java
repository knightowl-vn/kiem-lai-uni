package com.universe.novel.infrastructure.persistence.reader;

import com.universe.test.TestDatabaseSupport;
import com.universe.novel.application.ports.ReadingHistoryRepositoryPort;
import com.universe.novel.application.reader.RecordReadingHistoryAttemptExecutor;
import com.universe.novel.application.reader.RecordReadingHistoryCommand;
import com.universe.novel.application.reader.RecordReadingHistoryUseCase;
import com.universe.novel.domain.reader.UserChapterReadingHistory;
import com.universe.novel.infrastructure.persistence.chapter.ChapterPersistenceAdapter;
import com.universe.novel.infrastructure.persistence.volume.VolumePersistenceAdapter;
import com.universe.shared.id.UuidGeneratorAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({
        VolumePersistenceAdapter.class,
        ChapterPersistenceAdapter.class,
        ReadingHistoryPersistenceAdapter.class,
        ReaderChapterAccessQueryPersistenceAdapter.class,
        RecordReadingHistoryAttemptExecutor.class,
        RecordReadingHistoryUseCase.class,
        UuidGeneratorAdapter.class,
        ReadingHistoryConcurrencyAndRetryIntegrationTest.TestConfig.class
})
class ReadingHistoryConcurrencyAndRetryIntegrationTest {

    private static final UUID USER_ID =
            UUID.fromString("aaaa9999-1111-2222-3333-444444444444");

    private static final UUID USER_2_ID =
            UUID.fromString("aaaa9999-2222-2222-3333-444444444444");

    private static final UUID VOLUME_ID =
            UUID.fromString("bbbb9999-1111-2222-3333-444444444444");

    private static final UUID CHAPTER_ID =
            UUID.fromString("cccc9999-1111-2222-3333-444444444444");

    private static final int VOLUME_SORT_ORDER = 8_000_001;
    private static final int CHAPTER_NUM = 8_000_001;

    private static final AtomicLong TIME_INCREMENTER = new AtomicLong(1787654321000L);

    @TestConfiguration
    static class TestConfig {
        @Bean
        public ClockPort clockPort() {
            // Mỗi lần gọi now() trả về thời điểm cách nhau 1000ms để phân biệt chính xác firstReadAt và lastReadAt
            return () -> Instant.ofEpochMilli(TIME_INCREMENTER.addAndGet(1000L));
        }
    }

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SpringDataReadingHistoryJpaRepository springDataReadingHistoryJpaRepository;

    @Autowired
    private ReadingHistoryRepositoryPort readingHistoryRepositoryPort;

    @Autowired
    private RecordReadingHistoryUseCase recordReadingHistoryUseCase;

    @BeforeEach
    void setUp() {
        cleanupDatabase();
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        cleanupDatabase();
    }

    private void cleanupDatabase() {
        jdbcTemplate.update("DELETE FROM novel_reading_history WHERE user_id IN (?, ?)",
                USER_ID.toString(), USER_2_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_chapters WHERE volume_id = ?", VOLUME_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_volumes WHERE id = ? OR sort_order = ?", VOLUME_ID.toString(), VOLUME_SORT_ORDER);
        jdbcTemplate.update("DELETE FROM identity_users WHERE id IN (?, ?)", USER_ID.toString(), USER_2_ID.toString());
    }

    private void seedBaseData() {
        Instant now = Instant.now();

        // 1. Users
        jdbcTemplate.update(
                "INSERT INTO identity_users (id, email, password_hash, display_name, public_handle, status, role, aggregate_version, persistence_version, created_at, updated_at) " +
                        "VALUES (?, 'history-concurrent@universe.local', '$2a$10$hash', 'History Concurrency User', 'hist_concurrent_1', 'ACTIVE', 'USER', 1, 0, ?, ?)",
                USER_ID.toString(), Timestamp.from(now), Timestamp.from(now)
        );
        jdbcTemplate.update(
                "INSERT INTO identity_users (id, email, password_hash, display_name, public_handle, status, role, aggregate_version, persistence_version, created_at, updated_at) " +
                        "VALUES (?, 'history-concurrent-user2@universe.local', '$2a$10$hash', 'History Concurrency User 2', 'hist_concurrent_2', 'ACTIVE', 'USER', 1, 0, ?, ?)",
                USER_2_ID.toString(), Timestamp.from(now), Timestamp.from(now)
        );

        // 2. Volume (PUBLISHED)
        jdbcTemplate.update(
                "INSERT INTO novel_volumes (id, title, slug, description, sort_order, status, created_by, updated_by, published_by, archived_by, created_at, updated_at, published_at, archived_at, aggregate_version, persistence_version) " +
                        "VALUES (?, 'Quyển Concurrency History', 'quyen-concurrency-history', 'Mô tả', ?, 'PUBLISHED', ?, ?, ?, NULL, ?, ?, ?, NULL, 1, 0)",
                VOLUME_ID.toString(), VOLUME_SORT_ORDER, USER_ID.toString(), USER_ID.toString(), USER_ID.toString(),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );

        // 3. Chapter (PUBLISHED)
        jdbcTemplate.update(
                "INSERT INTO novel_chapters (id, volume_id, chapter_number, title, slug, summary, content, status, " +
                        "created_by, updated_by, published_by, archived_by, created_at, updated_at, published_at, archived_at, aggregate_version, persistence_version, content_version) " +
                        "VALUES (?, ?, ?, 'Chương Concurrency History', 'chuong-concurrency-history', 'Tóm tắt', 'Nội dung', 'PUBLISHED', " +
                        "?, ?, ?, NULL, ?, ?, ?, NULL, 1, 0, 1)",
                CHAPTER_ID.toString(), VOLUME_ID.toString(), CHAPTER_NUM,
                USER_ID.toString(), USER_ID.toString(), USER_ID.toString(),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );
    }

    private void seedChapter(UUID chapterId, int chapterNumber, String title, String slug) {
        Instant now = Instant.now();
        jdbcTemplate.update(
                "INSERT INTO novel_chapters (id, volume_id, chapter_number, title, slug, summary, content, status, " +
                        "created_by, updated_by, published_by, archived_by, created_at, updated_at, published_at, archived_at, aggregate_version, persistence_version, content_version) " +
                        "VALUES (?, ?, ?, ?, ?, 'Tóm tắt', 'Nội dung', 'PUBLISHED', " +
                        "?, ?, ?, NULL, ?, ?, ?, NULL, 1, 0, 1)",
                chapterId.toString(), VOLUME_ID.toString(), chapterNumber, title, slug,
                USER_ID.toString(), USER_ID.toString(), USER_ID.toString(),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );
    }

    @Test
    @DisplayName("1. Đua ghi nhận lịch sử đọc lần đầu (first-read race): không tạo bản ghi trùng, hoàn thành thành công, duy trì đúng 1 dòng với firstReadAt ban đầu và lastReadAt mới nhất")
    void shouldHandleConcurrentFirstReadAttemptsWithoutDuplicatesOrUnexpectedRollback() throws Exception {
        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        Future<?> future1 = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                recordReadingHistoryUseCase.execute(new RecordReadingHistoryCommand(USER_ID, CHAPTER_ID));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        Future<?> future2 = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                recordReadingHistoryUseCase.execute(new RecordReadingHistoryCommand(USER_ID, CHAPTER_ID));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        readyLatch.await(5, TimeUnit.SECONDS);
        startLatch.countDown();

        // Cả 2 future phải hoàn thành bình thường mà không ném UnexpectedRollbackException hay duplicate key error
        future1.get(10, TimeUnit.SECONDS);
        future2.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        // Xác thực trong cơ sở dữ liệu MySQL thực tế
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM novel_reading_history WHERE user_id = ? AND chapter_id = ?",
                Integer.class,
                USER_ID.toString(), CHAPTER_ID.toString()
        );
        assertThat(count).isEqualTo(1);

        UserChapterReadingHistory history = readingHistoryRepositoryPort
                .findByUserIdAndChapterId(USER_ID, CHAPTER_ID)
                .orElseThrow();

        assertThat(history.getFirstReadAt()).isNotNull();
        assertThat(history.getLastReadAt()).isNotNull();
        // lastReadAt phải lớn hơn hoặc bằng firstReadAt (do request sau đã cập nhật lastReadAt)
        assertThat(history.getLastReadAt()).isAfterOrEqualTo(history.getFirstReadAt());
    }

    @RepeatedTest(5)
    @DisplayName("2. Đua ghi nhận 2 chương khác nhau khi chạm ngưỡng 50 (lặp 5 lần kiểm tra flakiness): cả 2 hoàn thành thành công, prune bản ghi cũ nhất, tổng bản ghi <= 50 và không ảnh hưởng user khác")
    void shouldHandleConcurrentDistinctChapterInsertsWithRetentionPruning() throws Exception {
        cleanupDatabase();
        seedBaseData();

        Instant baseTime = Instant.parse("2026-08-25T00:00:00Z");

        // Seed 49 existing chapters and reading history for USER_ID
        UUID oldestChapterId = null;
        for (int i = 1; i <= 49; i++) {
            UUID chId = UUID.randomUUID();
            seedChapter(chId, 8_000_100 + i, "Chương Lịch Sử " + i, "chuong-ls-" + i);
            Instant readTime = baseTime.plusSeconds(i * 60);

            if (i == 1) {
                oldestChapterId = chId; // The oldest chapter
            }

            jdbcTemplate.update(
                    "INSERT INTO novel_reading_history (id, user_id, chapter_id, first_read_at, last_read_at) VALUES (?, ?, ?, ?, ?)",
                    UUID.randomUUID().toString(), USER_ID.toString(), chId.toString(), Timestamp.from(readTime), Timestamp.from(readTime)
            );
        }

        // Seed 1 entry for USER_2_ID
        UUID user2EntryId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO novel_reading_history (id, user_id, chapter_id, first_read_at, last_read_at) VALUES (?, ?, ?, ?, ?)",
                user2EntryId.toString(), USER_2_ID.toString(), CHAPTER_ID.toString(), Timestamp.from(baseTime), Timestamp.from(baseTime)
        );

        // Seed 2 distinct new chapters
        UUID chapterNewA = UUID.randomUUID();
        seedChapter(chapterNewA, 8_000_201, "Chương Mới A", "chuong-moi-a");

        UUID chapterNewB = UUID.randomUUID();
        seedChapter(chapterNewB, 8_000_202, "Chương Mới B", "chuong-moi-b");

        // Concurrently record reading history for chapterNewA and chapterNewB
        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);

        Future<?> futureA = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                recordReadingHistoryUseCase.execute(new RecordReadingHistoryCommand(USER_ID, chapterNewA));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        Future<?> futureB = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                recordReadingHistoryUseCase.execute(new RecordReadingHistoryCommand(USER_ID, chapterNewB));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        readyLatch.await(5, TimeUnit.SECONDS);
        startLatch.countDown();

        // Both operations must complete without deadlock or unexpected rollback
        futureA.get(10, TimeUnit.SECONDS);
        futureB.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        // 1. Final stored history count for USER_ID must be <= 50 (specifically 50: 49 + 2 - 1 = 50)
        Integer finalUser1Count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM novel_reading_history WHERE user_id = ?",
                Integer.class,
                USER_ID.toString()
        );
        assertThat(finalUser1Count).isEqualTo(50);

        // 2. Both newest entries (chapterNewA and chapterNewB) must be present
        assertThat(readingHistoryRepositoryPort.findByUserIdAndChapterId(USER_ID, chapterNewA)).isPresent();
        assertThat(readingHistoryRepositoryPort.findByUserIdAndChapterId(USER_ID, chapterNewB)).isPresent();

        // 3. The oldest entry was pruned
        assertThat(readingHistoryRepositoryPort.findByUserIdAndChapterId(USER_ID, oldestChapterId)).isEmpty();

        // 4. USER_2_ID's history is untouched
        Integer finalUser2Count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM novel_reading_history WHERE user_id = ?",
                Integer.class,
                USER_2_ID.toString()
        );
        assertThat(finalUser2Count).isEqualTo(1);
    }

    @Test
    @DisplayName("3. Đọc lại chương: Atomic monotonic update ngăn chặn cập nhật lùi lastReadAt kể cả khi entity bị stale")
    void shouldNeverRegressLastReadAtWhenUpdatingExistingHistoryRow() {
        Instant t1 = Instant.parse("2026-08-25T10:00:00Z");
        Instant t2 = Instant.parse("2026-08-25T10:30:00Z");
        Instant t3 = Instant.parse("2026-08-25T11:00:00Z");

        UUID historyId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO novel_reading_history (id, user_id, chapter_id, first_read_at, last_read_at) VALUES (?, ?, ?, ?, ?)",
                historyId.toString(), USER_ID.toString(), CHAPTER_ID.toString(), Timestamp.from(t1), Timestamp.from(t3)
        );

        // Stale entity tries to persist t2 (< t3)
        UserChapterReadingHistory staleHistory = UserChapterReadingHistory.rehydrate(
                historyId, USER_ID, CHAPTER_ID, t1, t2
        );

        readingHistoryRepositoryPort.save(staleHistory);

        // Verify DB still holds t3
        Timestamp persistedLastRead = jdbcTemplate.queryForObject(
                "SELECT last_read_at FROM novel_reading_history WHERE id = ?",
                Timestamp.class,
                historyId.toString()
        );
        assertThat(persistedLastRead.toInstant()).isEqualTo(t3);
    }

    @Test
    @DisplayName("4. Deterministic ordering: ORDER BY last_read_at DESC, id DESC giải quyết đồng hạng chính xác và nhất quán")
    void shouldOrderReadingHistoryDeterministicallyWhenTimestampsAreTied() {
        Instant tiedTime = Instant.parse("2026-08-25T12:00:00Z");

        UUID chapterA = UUID.randomUUID();
        seedChapter(chapterA, 8_000_301, "Chương A", "chuong-a-tie");
        UUID chapterB = UUID.randomUUID();
        seedChapter(chapterB, 8_000_302, "Chương B", "chuong-b-tie");

        UUID idLow = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID idHigh = UUID.fromString("99999999-9999-9999-9999-999999999999");

        jdbcTemplate.update(
                "INSERT INTO novel_reading_history (id, user_id, chapter_id, first_read_at, last_read_at) VALUES (?, ?, ?, ?, ?)",
                idLow.toString(), USER_ID.toString(), chapterA.toString(), Timestamp.from(tiedTime), Timestamp.from(tiedTime)
        );
        jdbcTemplate.update(
                "INSERT INTO novel_reading_history (id, user_id, chapter_id, first_read_at, last_read_at) VALUES (?, ?, ?, ?, ?)",
                idHigh.toString(), USER_ID.toString(), chapterB.toString(), Timestamp.from(tiedTime), Timestamp.from(tiedTime)
        );

        var list = springDataReadingHistoryJpaRepository.findPublishedReadingHistoryByUserId(USER_ID.toString());
        assertThat(list).hasSize(2);
        // idHigh must be first because of id DESC tie-breaker
        assertThat(list.get(0).getChapterId()).isEqualTo(chapterB.toString());
        assertThat(list.get(1).getChapterId()).isEqualTo(chapterA.toString());

        // Also test retention pruning with tied timestamps:
        // Pruning to 1 should retain chapterB (higher id) and drop chapterA (lower id)
        readingHistoryRepositoryPort.pruneOldestEntriesExceedingLimit(USER_ID, 1);

        assertThat(springDataReadingHistoryJpaRepository.findByUserIdAndChapterId(USER_ID.toString(), chapterB.toString())).isPresent();
        assertThat(springDataReadingHistoryJpaRepository.findByUserIdAndChapterId(USER_ID.toString(), chapterA.toString())).isEmpty();
    }
}
