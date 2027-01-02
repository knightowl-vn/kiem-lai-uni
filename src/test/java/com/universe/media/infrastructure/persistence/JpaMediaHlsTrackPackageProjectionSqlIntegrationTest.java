package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort;
import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort.MediaAssetCurrentPlaybackMetadataSnapshot;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.MediaType;
import com.universe.test.TestDatabaseSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.hibernate.stat.Statistics;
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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageProjectionSqlIntegrationTest$SqlCaptureInspector"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaMediaHlsTrackPackageAdapter.class, MediaAssetCurrentMetadataQueryPersistenceAdapter.class})
class JpaMediaHlsTrackPackageProjectionSqlIntegrationTest {

    public static final class SqlCaptureInspector implements StatementInspector {
        private static final List<String> CAPTURED_SQL = new CopyOnWriteArrayList<>();

        @Override
        public String inspect(String sql) {
            if (sql != null) {
                CAPTURED_SQL.add(sql);
            }
            return sql;
        }

        static void clear() {
            CAPTURED_SQL.clear();
        }

        static List<String> captured() {
            return List.copyOf(CAPTURED_SQL);
        }
    }

    private static final UUID VIDEO_ASSET_ID = UUID.fromString("a2400000-0000-0000-0000-000000000001");
    private static final UUID VIDEO_VERSION_ID = UUID.fromString("a2400000-0000-0000-0000-000000000002");
    private static final UUID PKG_ID = UUID.fromString("a2400000-0000-0000-0000-000000000003");
    private static final UUID PKG_UUID = UUID.fromString("a2400000-0000-0000-0000-000000000004");
    private static final Timestamp NOW = Timestamp.from(Instant.parse("2026-12-08T10:00:00Z"));
    private static final String LARGE_ARTIFACTS_MANIFEST = "{\"segments\":[\"" + "seg-".repeat(8000) + "\"]}";

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        TestDatabaseSupport.configureDynamicProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MediaHlsTrackPackagePort trackPackagePort;

    @Autowired
    private MediaHlsTrackPackageBatchReadPort batchTrackPackagePort;

    @Autowired
    private MediaAssetCurrentMetadataQueryPort metadataQueryPort;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private EntityManager entityManager;

    @BeforeEach
    void seedPackageWithLargeManifest() {
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, 'VIDEO', 'PRIVATE', 'ACTIVE', 1, ?, ?, 0)",
                VIDEO_ASSET_ID.toString(), NOW, NOW
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, public_url, content_hash, mime_type, size_bytes, original_filename, created_at) "
                        + "VALUES (?, ?, 1, 'local-source', 'ref/v1/ep01.mp4', NULL, ?, 'video/mp4', 1048576, 'ep01.mp4', ?)",
                VIDEO_VERSION_ID.toString(), VIDEO_ASSET_ID.toString(), "a".repeat(64), NOW
        );
        jdbcTemplate.update(
                "INSERT INTO media_hls_track_packages ("
                        + "id, asset_id, source_version_id, source_version_number, package_uuid, "
                        + "package_mode, storage_destination, storage_provider_id, storage_bucket_name, "
                        + "base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id, "
                        + "segment_duration_seconds, duration_seconds, sample_rate_hz, channels, "
                        + "renditions_json, artifacts_manifest_json, total_size_bytes, object_count, "
                        + "status, failure_reason, created_at, verified_at, ready_at, superseded_at, purge_after, updated_at, persistence_version"
                        + ") VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'cloudflare-r2', 'public-hls-bucket', "
                        + "'hls/video/pkg', 'hls/video/pkg/master.m3u8', ?, NULL, "
                        + "6, 1200.5, NULL, NULL, '[{\"name\":\"1080p\"}]', ?, 2048000, 210, "
                        + "'READY', NULL, ?, ?, ?, NULL, NULL, ?, 0)",
                PKG_ID.toString(), VIDEO_ASSET_ID.toString(), VIDEO_VERSION_ID.toString(), PKG_UUID.toString(),
                "b".repeat(64), LARGE_ARTIFACTS_MANIFEST, NOW, NOW, NOW, NOW
        );
        entityManager.flush();
        entityManager.clear();
    }

    @Test
    @DisplayName("AUD-16A SQL Proof: findReadyPackage omits artifacts_manifest_json from generated SQL while preserving all metadata; full manifest loader hydrates MEDIUMTEXT")
    void findReadyPackageOmitsArtifactsManifestJsonInActualGeneratedSql() {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        SqlCaptureInspector.clear();

        TrackPackageRecord lightweight = trackPackagePort.findReadyPackage(
                VIDEO_ASSET_ID, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        ).orElseThrow();

        List<String> lightweightSqls = SqlCaptureInspector.captured();
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        assertThat(lightweightSqls).hasSize(1);
        String actualSqlLower = lightweightSqls.get(0).toLowerCase(Locale.ROOT);
        assertThat(actualSqlLower).contains("from media_hls_track_packages");
        assertThat(actualSqlLower).contains("source_version_number");
        assertThat(actualSqlLower).doesNotContain("artifacts_manifest_json");

        // All metadata fields intact; heavy MEDIUMTEXT intentionally excluded
        assertThat(lightweight.id()).isEqualTo(PKG_ID);
        assertThat(lightweight.entryManifestKey()).isEqualTo("hls/video/pkg/master.m3u8");
        assertThat(lightweight.renditionsJson()).isEqualTo("[{\"name\":\"1080p\"}]");
        assertThat(lightweight.totalSizeBytes()).isEqualTo(2048000L);
        assertThat(lightweight.objectCount()).isEqualTo(210);
        assertThat(lightweight.artifactsManifestJson()).isNull();

        // Explicit full-manifest path hydrates artifacts_manifest_json cleanly
        entityManager.clear();
        stats.clear();
        SqlCaptureInspector.clear();

        TrackPackageRecord hydrated = trackPackagePort.findById(PKG_ID).orElseThrow();

        List<String> hydratedSqls = SqlCaptureInspector.captured();
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        assertThat(hydratedSqls).hasSize(1);
        assertThat(hydratedSqls.get(0).toLowerCase(Locale.ROOT)).contains("artifacts_manifest_json");
        assertThat(hydrated.artifactsManifestJson()).isEqualTo(LARGE_ARTIFACTS_MANIFEST);

        // CP03-R3/R4 Batch package metadata lookup executes in 1 SQL query omitting artifacts_manifest_json
        entityManager.clear();
        stats.clear();
        SqlCaptureInspector.clear();

        List<TrackPackageRecord> batched = batchTrackPackagePort.findReadyPackagesByAssetIds(
                List.of(VIDEO_ASSET_ID, UUID.randomUUID()),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        List<String> batchSqls = SqlCaptureInspector.captured();
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        assertThat(batchSqls).hasSize(1);
        assertThat(batchSqls.get(0).toLowerCase(Locale.ROOT)).doesNotContain("artifacts_manifest_json");
        assertThat(batched).hasSize(1);
        assertThat(batched.get(0).id()).isEqualTo(PKG_ID);
        assertThat(batched.get(0).artifactsManifestJson()).isNull();
    }

    @Test
    @DisplayName("AUD-16B/CP03-R3 SQL Proof: findPlaybackMetadataByAssetIds resolves multiple MediaAsset rows in ONE single SQL query")
    void batchCurrentMetadataLookupExecutesExactlyOneSqlQuery() {
        UUID audio1 = UUID.fromString("a2400000-0000-0000-0000-000000000011");
        UUID audio2 = UUID.fromString("a2400000-0000-0000-0000-000000000012");
        UUID sub1 = UUID.fromString("a2400000-0000-0000-0000-000000000013");
        insertAssetAndVersion(audio1, "AUDIO", "audio/mp4", "orig.m4a");
        insertAssetAndVersion(audio2, "AUDIO", "audio/mp4", "dub.m4a");
        insertAssetAndVersion(sub1, "DOCUMENT", "text/vtt", "vi.vtt");
        entityManager.flush();
        entityManager.clear();

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        SqlCaptureInspector.clear();

        Map<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> batch = metadataQueryPort.findPlaybackMetadataByAssetIds(
                List.of(VIDEO_ASSET_ID, audio1, audio2, sub1)
        );

        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        assertThat(SqlCaptureInspector.captured()).hasSize(1);
        assertThat(batch).hasSize(4);
        assertThat(batch.get(VIDEO_ASSET_ID).mediaType()).isEqualTo(MediaType.VIDEO);
        assertThat(batch.get(VIDEO_ASSET_ID).localFirstSource()).isTrue();
        assertThat(batch.get(VIDEO_ASSET_ID).declaredCurrentVersionMimeType()).isEqualTo("video/mp4");
        assertThat(batch.get(audio1).mediaType()).isEqualTo(MediaType.AUDIO);
        assertThat(batch.get(audio1).localFirstSource()).isFalse();
        assertThat(batch.get(sub1).mediaType()).isEqualTo(MediaType.DOCUMENT);
    }

    private void insertAssetAndVersion(UUID assetId, String mediaType, String mimeType, String filename) {
        jdbcTemplate.update(
                "INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version) "
                        + "VALUES (?, ?, 'PUBLIC', 'ACTIVE', 1, ?, ?, 0)",
                assetId.toString(), mediaType, NOW, NOW
        );
        jdbcTemplate.update(
                "INSERT INTO media_asset_versions (id, asset_id, version_number, storage_provider_id, storage_key, public_url, content_hash, mime_type, size_bytes, original_filename, created_at) "
                        + "VALUES (?, ?, 1, 'local', ?, NULL, ?, ?, 512, ?, ?)",
                UUID.randomUUID().toString(), assetId.toString(), "objects/" + assetId, "c".repeat(64), mimeType, filename, NOW
        );
    }
}
