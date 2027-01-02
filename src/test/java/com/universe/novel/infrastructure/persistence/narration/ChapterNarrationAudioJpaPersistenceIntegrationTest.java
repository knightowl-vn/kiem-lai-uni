package com.universe.novel.infrastructure.persistence.narration;

import com.universe.novel.application.ports.ChapterNarrationAudioRepositoryPort;
import com.universe.novel.domain.narration.ChapterNarrationAudio;
import com.universe.test.TestDatabaseSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ChapterNarrationAudioPersistenceAdapter.class)
@DisplayName("ChapterNarrationAudio JPA Persistence Integration Tests (MySQL)")
class ChapterNarrationAudioJpaPersistenceIntegrationTest {

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    private ChapterNarrationAudioRepositoryPort repositoryPort;

    private static final UUID USER_ID = UUID.fromString("60000000-0000-0000-0000-000000000001");
    private static final UUID VOLUME_ID = UUID.fromString("60000000-0000-0000-0000-000000000010");
    private static final UUID CHAPTER_ID = UUID.fromString("60000000-0000-0000-0000-000000000101");
    private static final UUID SEGMENT_1_ID = UUID.fromString("60000000-0000-0000-0000-000000000201");
    private static final UUID SEGMENT_2_ID = UUID.fromString("60000000-0000-0000-0000-000000000202");
    private static final UUID VOICE_1_ID = UUID.fromString("60000000-0000-0000-0000-000000000301");
    private static final UUID VOICE_2_ID = UUID.fromString("60000000-0000-0000-0000-000000000302");
    private static final UUID MEDIA_ASSET_ID = UUID.fromString("60000000-0000-0000-0000-000000000401");

    @BeforeEach
    void setUp() {
        cleanupDatabase();
        seedData();
    }

    @AfterEach
    void tearDown() {
        cleanupDatabase();
    }

    private void cleanupDatabase() {
        jdbcTemplate.update("DELETE FROM novel_chapter_narration_audio_failures WHERE segment_id IN (?, ?) OR managed_voice_id IN (?, ?) OR segment_id IN (SELECT id FROM novel_chapter_narration_segments WHERE chapter_id = ? OR chapter_id IN (SELECT id FROM novel_chapters WHERE chapter_number = 9961))",
                SEGMENT_1_ID.toString(), SEGMENT_2_ID.toString(), VOICE_1_ID.toString(), VOICE_2_ID.toString(), CHAPTER_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_chapter_narration_audio WHERE segment_id IN (?, ?) OR managed_voice_id IN (?, ?) OR segment_id IN (SELECT id FROM novel_chapter_narration_segments WHERE chapter_id = ? OR chapter_id IN (SELECT id FROM novel_chapters WHERE chapter_number = 9961))",
                SEGMENT_1_ID.toString(), SEGMENT_2_ID.toString(), VOICE_1_ID.toString(), VOICE_2_ID.toString(), CHAPTER_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_chapter_narration_segments WHERE id IN (?, ?) OR chapter_id = ? OR chapter_id IN (SELECT id FROM novel_chapters WHERE chapter_number = 9961)",
                SEGMENT_1_ID.toString(), SEGMENT_2_ID.toString(), CHAPTER_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_managed_voices WHERE id IN (?, ?) OR voice_key IN ('voice-test-01', 'voice-test-02')",
                VOICE_1_ID.toString(), VOICE_2_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_chapters WHERE id = ? OR chapter_number = 9961 OR volume_id = ? OR volume_id IN (SELECT id FROM novel_volumes WHERE sort_order = 9960)",
                CHAPTER_ID.toString(), VOLUME_ID.toString());
        jdbcTemplate.update("DELETE FROM novel_volumes WHERE id = ? OR sort_order = 9960",
                VOLUME_ID.toString());
        jdbcTemplate.update("DELETE FROM identity_users WHERE id = ? OR email = 'audio-admin@universe.local'",
                USER_ID.toString());
    }

    private void seedData() {
        Instant now = Instant.now();

        // 1. User
        jdbcTemplate.update(
                "INSERT INTO identity_users (id, email, password_hash, display_name, public_handle, status, role, aggregate_version, persistence_version, created_at, updated_at) " +
                        "VALUES (?, 'audio-admin@universe.local', '$2a$10$hash', 'Audio Admin', 'audio_admin', 'ACTIVE', 'ADMIN', 1, 0, ?, ?)",
                USER_ID.toString(), Timestamp.from(now), Timestamp.from(now)
        );

        // 2. Volume
        jdbcTemplate.update(
                "INSERT INTO novel_volumes (id, title, slug, description, sort_order, status, created_by, updated_by, published_by, archived_by, created_at, updated_at, published_at, archived_at, aggregate_version, persistence_version) " +
                        "VALUES (?, 'Quyển Audio Test', 'quyen-audio-test', 'Mô tả', 9960, 'PUBLISHED', ?, ?, ?, NULL, ?, ?, ?, NULL, 1, 0)",
                VOLUME_ID.toString(), USER_ID.toString(), USER_ID.toString(), USER_ID.toString(),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );

        // 3. Chapter
        jdbcTemplate.update(
                "INSERT INTO novel_chapters (id, volume_id, chapter_number, title, slug, summary, content, status, " +
                        "created_by, updated_by, published_by, archived_by, created_at, updated_at, published_at, archived_at, aggregate_version, persistence_version, content_version) " +
                        "VALUES (?, ?, 9961, 'Chương Audio 1', 'chuong-9961-audio', 'Tóm tắt', 'Nội dung', 'PUBLISHED', " +
                        "?, ?, ?, NULL, ?, ?, ?, NULL, 1, 0, 1)",
                CHAPTER_ID.toString(), VOLUME_ID.toString(),
                USER_ID.toString(), USER_ID.toString(), USER_ID.toString(),
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)
        );

        // 4. Segments
        String text1 = "Đoạn văn thứ nhất.";
        String hash1 = "a".repeat(64);
        jdbcTemplate.update(
                "INSERT INTO novel_chapter_narration_segments (id, chapter_id, segment_index, text, character_count, content_hash, status, created_at, updated_at) " +
                        "VALUES (?, ?, 0, ?, ?, ?, 'CURRENT', ?, ?)",
                SEGMENT_1_ID.toString(), CHAPTER_ID.toString(), text1, text1.length(), hash1,
                Timestamp.from(now), Timestamp.from(now)
        );

        String text2 = "Đoạn văn thứ hai.";
        String hash2 = "b".repeat(64);
        jdbcTemplate.update(
                "INSERT INTO novel_chapter_narration_segments (id, chapter_id, segment_index, text, character_count, content_hash, status, created_at, updated_at) " +
                        "VALUES (?, ?, 1, ?, ?, ?, 'CURRENT', ?, ?)",
                SEGMENT_2_ID.toString(), CHAPTER_ID.toString(), text2, text2.length(), hash2,
                Timestamp.from(now), Timestamp.from(now)
        );

        // 5. Managed Voices
        jdbcTemplate.update(
                "INSERT INTO novel_managed_voices (id, voice_key, display_name, provider_voice_id, status, display_order, is_default, synthesis_revision, persistence_version, created_at, updated_at) " +
                        "VALUES (?, 'voice-test-01', 'Giọng Thử Nghiệm 1', 'provider-voice-01', 'ACTIVE', 1, FALSE, 1, 0, ?, ?)",
                VOICE_1_ID.toString(), Timestamp.from(now), Timestamp.from(now)
        );

        jdbcTemplate.update(
                "INSERT INTO novel_managed_voices (id, voice_key, display_name, provider_voice_id, status, display_order, is_default, synthesis_revision, persistence_version, created_at, updated_at) " +
                        "VALUES (?, 'voice-test-02', 'Giọng Thử Nghiệm 2', 'provider-voice-02', 'ACTIVE', 2, FALSE, 2, 0, ?, ?)",
                VOICE_2_ID.toString(), Timestamp.from(now), Timestamp.from(now)
        );
    }

    @Test
    @DisplayName("Should save and retrieve audio assignment by segment and managed voice")
    void shouldSaveAndRetrieveAudioAssignment() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId,
                SEGMENT_1_ID,
                VOICE_1_ID,
                MEDIA_ASSET_ID,
                1L,
                now
        );

        repositoryPort.save(audio);

        Optional<ChapterNarrationAudio> loaded = repositoryPort.findBySegmentIdAndManagedVoiceId(SEGMENT_1_ID, VOICE_1_ID);
        assertThat(loaded).isPresent();
        ChapterNarrationAudio a = loaded.get();
        assertThat(a.getId()).isEqualTo(audioId);
        assertThat(a.getSegmentId()).isEqualTo(SEGMENT_1_ID);
        assertThat(a.getManagedVoiceId()).isEqualTo(VOICE_1_ID);
        assertThat(a.getMediaAssetId()).isEqualTo(MEDIA_ASSET_ID);
        assertThat(a.getGeneratedSynthesisRevision()).isEqualTo(1L);
        assertThat(a.getEncodedContributionSamples()).isNull();
        assertThat(a.getEncodedSampleRateHz()).isNull();
        assertThat(a.isCompatibleWith(1L)).isTrue();
        assertThat(a.isCompatibleWith(2L)).isFalse();

        List<ChapterNarrationAudio> batchLoaded = repositoryPort.findBySegmentIdInAndManagedVoiceId(
                List.of(SEGMENT_1_ID, SEGMENT_2_ID),
                VOICE_1_ID
        );
        assertThat(batchLoaded).hasSize(1);
        assertThat(batchLoaded.get(0).getId()).isEqualTo(audioId);

        List<ChapterNarrationAudio> allVoicesBatchLoaded = repositoryPort.findBySegmentIdIn(
                List.of(SEGMENT_1_ID, SEGMENT_2_ID)
        );
        assertThat(allVoicesBatchLoaded).hasSize(1);
        assertThat(allVoicesBatchLoaded.get(0).getId()).isEqualTo(audioId);
    }

    @Test
    @DisplayName("Should find audio assignments across all voices for multiple segment IDs")
    void shouldFindAudioAssignmentsAcrossAllVoices() {
        Instant now = Instant.now();
        UUID audio1 = UUID.randomUUID();
        UUID audio2 = UUID.randomUUID();
        UUID audio3 = UUID.randomUUID();

        // Save audio 1 for segment 1 voice 1
        repositoryPort.save(ChapterNarrationAudio.create(audio1, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now));
        // Save audio 2 for segment 1 voice 2
        repositoryPort.save(ChapterNarrationAudio.create(audio2, SEGMENT_1_ID, VOICE_2_ID, MEDIA_ASSET_ID, 2L, now));
        // Save audio 3 for segment 2 voice 1
        repositoryPort.save(ChapterNarrationAudio.create(audio3, SEGMENT_2_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now));

        List<ChapterNarrationAudio> results = repositoryPort.findBySegmentIdIn(List.of(SEGMENT_1_ID, SEGMENT_2_ID));
        assertThat(results).hasSize(3);

        List<UUID> resultIds = results.stream().map(ChapterNarrationAudio::getId).toList();
        assertThat(resultIds).containsExactlyInAnyOrder(audio1, audio2, audio3);
    }

    @Test
    @DisplayName("Should enforce uniqueness on (segment_id, managed_voice_id)")
    void shouldEnforceUniqueSegmentVoiceConstraint() {
        Instant now = Instant.now();
        UUID audioId1 = UUID.randomUUID();
        UUID audioId2 = UUID.randomUUID();

        ChapterNarrationAudio audio1 = ChapterNarrationAudio.create(
                audioId1, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now
        );
        repositoryPort.save(audio1);

        ChapterNarrationAudio audio2 = ChapterNarrationAudio.create(
                audioId2, SEGMENT_1_ID, VOICE_1_ID, UUID.randomUUID(), 1L, now
        );

        assertThatThrownBy(() -> repositoryPort.save(audio2))
                .isInstanceOf(com.universe.novel.application.exceptions.ChapterNarrationAudioAlreadyExistsException.class);
    }

    @Test
    @DisplayName("Should cascade delete narration audio when parent segment is deleted")
    void shouldCascadeDeleteAudioWhenSegmentDeleted() {
        Instant now = Instant.now();
        UUID audioId = UUID.randomUUID();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now
        );
        repositoryPort.save(audio);

        assertThat(repositoryPort.findById(audioId)).isPresent();

        // Delete parent segment via SQL
        jdbcTemplate.update("DELETE FROM novel_chapter_narration_segments WHERE id = ?", SEGMENT_1_ID.toString());
        entityManager.clear();

        // Verify audio assignment is removed via MySQL ON DELETE CASCADE
        assertThat(repositoryPort.findById(audioId)).isEmpty();
        assertThat(repositoryPort.findBySegmentId(SEGMENT_1_ID)).isEmpty();
    }

    @Test
    @DisplayName("Should propagate initial version on save and increment on update")
    void shouldPropagateVersionOnSaveAndIncrementOnUpdate() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now
        );
        assertThat(audio.getVersion()).isNull();

        ChapterNarrationAudio saved = repositoryPort.save(audio);
        assertThat(saved.getVersion()).isEqualTo(0L);

        entityManager.flush();
        entityManager.clear();

        // Update audio assignment
        saved.replaceSuccessfulAudio(UUID.randomUUID(), 2L, now.plusSeconds(60));
        ChapterNarrationAudio updated = repositoryPort.save(saved);
        assertThat(updated.getVersion()).isEqualTo(1L);

        entityManager.flush();
        entityManager.clear();

        Optional<ChapterNarrationAudio> reloaded = repositoryPort.findById(audioId);
        assertThat(reloaded).isPresent();
        assertThat(reloaded.get().getVersion()).isEqualTo(1L);
        assertThat(reloaded.get().getGeneratedSynthesisRevision()).isEqualTo(2L);
    }

    @Test
    @DisplayName("Should fail with optimistic locking exception when updating stale version")
    void shouldFailWithOptimisticLockingExceptionWhenUpdatingStaleVersion() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now
        );
        ChapterNarrationAudio saved = repositoryPort.save(audio);
        assertThat(saved.getVersion()).isEqualTo(0L);

        entityManager.flush();
        entityManager.clear();

        // Simulate concurrent update: bump version in database directly to 1
        jdbcTemplate.update(
                "UPDATE novel_chapter_narration_audio SET version = 1 WHERE id = ?",
                audioId.toString()
        );

        // Try to save entity holding stale version 0L
        saved.replaceSuccessfulAudio(UUID.randomUUID(), 2L, now.plusSeconds(10));
        assertThatThrownBy(() -> {
            repositoryPort.save(saved);
            entityManager.flush();
        }).isInstanceOf(org.springframework.orm.ObjectOptimisticLockingFailureException.class);
    }

    @Test
    @DisplayName("Persistence 12: populated timing round-trips correctly through database and domain mapping")
    void shouldRoundTripPopulatedEncodedTimingMetadata() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId,
                SEGMENT_1_ID,
                VOICE_1_ID,
                MEDIA_ASSET_ID,
                1L,
                51840L,
                48000,
                now
        );

        repositoryPort.save(audio);
        entityManager.flush();
        entityManager.clear();

        // 1. Verify via repositoryPort mapping
        Optional<ChapterNarrationAudio> loaded = repositoryPort.findById(audioId);
        assertThat(loaded).isPresent();
        ChapterNarrationAudio a = loaded.get();
        assertThat(a.getEncodedContributionSamples()).isEqualTo(51840L);
        assertThat(a.getEncodedSampleRateHz()).isEqualTo(48000);

        // 2. Verify direct MySQL column values
        java.util.Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT encoded_contribution_samples, encoded_sample_rate_hz FROM novel_chapter_narration_audio WHERE id = ?",
                audioId.toString()
        );
        assertThat(((Number) row.get("encoded_contribution_samples")).longValue()).isEqualTo(51840L);
        assertThat(((Number) row.get("encoded_sample_rate_hz")).intValue()).isEqualTo(48000);
    }

    @Test
    @DisplayName("Persistence 13: save/update transitions and preserves timing correctly")
    void shouldPreserveAndTransitionTimingOnSaveAndUpdate() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        // Step 1: Start with legacy (null/null) timing
        ChapterNarrationAudio legacyAudio = ChapterNarrationAudio.create(
                audioId, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, now
        );
        ChapterNarrationAudio saved = repositoryPort.save(legacyAudio);
        entityManager.flush();
        entityManager.clear();

        // Verify initial null timing in DB
        java.util.Map<String, Object> initialRow = jdbcTemplate.queryForMap(
                "SELECT encoded_contribution_samples, encoded_sample_rate_hz FROM novel_chapter_narration_audio WHERE id = ?",
                audioId.toString()
        );
        assertThat(initialRow.get("encoded_contribution_samples")).isNull();
        assertThat(initialRow.get("encoded_sample_rate_hz")).isNull();

        // Step 2: Timed replacement updates timing
        UUID newAssetId = UUID.randomUUID();
        saved.replaceSuccessfulAudio(newAssetId, 2L, 103680L, 48000, now.plusSeconds(30));
        ChapterNarrationAudio updated = repositoryPort.save(saved);
        entityManager.flush();
        entityManager.clear();

        Optional<ChapterNarrationAudio> reloaded = repositoryPort.findById(audioId);
        assertThat(reloaded).isPresent();
        assertThat(reloaded.get().getMediaAssetId()).isEqualTo(newAssetId);
        assertThat(reloaded.get().getGeneratedSynthesisRevision()).isEqualTo(2L);
        assertThat(reloaded.get().getEncodedContributionSamples()).isEqualTo(103680L);
        assertThat(reloaded.get().getEncodedSampleRateHz()).isEqualTo(48000);
        assertThat(reloaded.get().getVersion()).isEqualTo(1L);

        java.util.Map<String, Object> updatedRow = jdbcTemplate.queryForMap(
                "SELECT encoded_contribution_samples, encoded_sample_rate_hz FROM novel_chapter_narration_audio WHERE id = ?",
                audioId.toString()
        );
        assertThat(((Number) updatedRow.get("encoded_contribution_samples")).longValue()).isEqualTo(103680L);
        assertThat(((Number) updatedRow.get("encoded_sample_rate_hz")).intValue()).isEqualTo(48000);
    }

    @Test
    @DisplayName("Persistence 14: optimistic-lock version increments on timed replacement update")
    void shouldIncrementVersionOnTimedReplacementUpdate() {
        UUID audioId = UUID.randomUUID();
        Instant now = Instant.now();

        ChapterNarrationAudio audio = ChapterNarrationAudio.create(
                audioId, SEGMENT_1_ID, VOICE_1_ID, MEDIA_ASSET_ID, 1L, 51840L, 48000, now
        );
        ChapterNarrationAudio saved = repositoryPort.save(audio);
        assertThat(saved.getVersion()).isEqualTo(0L);

        entityManager.flush();
        entityManager.clear();

        saved.replaceSuccessfulAudio(UUID.randomUUID(), 2L, 103680L, 48000, now.plusSeconds(60));
        ChapterNarrationAudio updated = repositoryPort.save(saved);
        assertThat(updated.getVersion()).isEqualTo(1L);

        entityManager.flush();
        entityManager.clear();

        Optional<ChapterNarrationAudio> reloaded = repositoryPort.findById(audioId);
        assertThat(reloaded).isPresent();
        assertThat(reloaded.get().getVersion()).isEqualTo(1L);
        assertThat(reloaded.get().getEncodedContributionSamples()).isEqualTo(103680L);
    }
}
