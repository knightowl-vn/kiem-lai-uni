package com.universe.configuration;

import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.model.relational.Sequence;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;

import java.util.Locale;
import java.util.Set;

/**
 * Hibernate {@link SchemaFilterProvider} active strictly for the dedicated {@code MEDIA_WORKER}
 * runtime role so {@code spring.jpa.hibernate.ddl-auto=validate} validates every required Worker
 * table (existence, columns, types) while preserving least-privilege MySQL grants.
 *
 * <p>Under least-privilege MySQL accounts, {@code INFORMATION_SCHEMA} / JDBC metadata hides tables
 * outside the Worker's explicit grants (such as Community, Wiki, Novel, Identity, Homepage, and
 * non-Worker Media/Screen tables). Limiting Hibernate's validation filter to the exact 17 runtime
 * Worker tables keeps schema validation fail-closed for every table the Worker owns or touches
 * without granting unnecessary privileges or disabling validation globally.
 */
public class MediaWorkerSchemaFilterProvider implements SchemaFilterProvider {

    private static final Set<String> REQUIRED_WORKER_TABLES = Set.of(
            // 1. Worker identity & 30s heartbeat telemetry
            "media_worker_nodes",
            // 2. Durable background source intake & resumable tus v1.0.0 upload offsets
            "media_source_intakes",
            // 3. Media assets, versions, storage allocations, HLS packaging & publication
            "media_assets",
            "media_asset_versions",
            "media_storage_key_allocations",
            "media_video_packaging_jobs",
            "media_video_hls_packages",
            "media_hls_track_packages",
            "media_hls_video_renditions",
            "media_hls_package_rendition_refs",
            "media_hls_audio_binding_history",
            "media_hls_track_revocation_outbox",
            // 4. Screen consumer binding & episode readiness updates
            "screen_titles",
            "screen_entries",
            "screen_entry_audio_tracks",
            "screen_entry_subtitles",
            "screen_entry_video_replacements"
    );

    private static final SchemaFilter WORKER_SCHEMA_FILTER = new SchemaFilter() {
        @Override
        public boolean includeNamespace(Namespace namespace) {
            return true;
        }

        @Override
        public boolean includeTable(Table table) {
            if (table == null || table.getName() == null) {
                return false;
            }
            return REQUIRED_WORKER_TABLES.contains(table.getName().trim().toLowerCase(Locale.ROOT));
        }

        @Override
        public boolean includeSequence(Sequence sequence) {
            return false;
        }
    };

    public MediaWorkerSchemaFilterProvider() {
    }

    public static Set<String> requiredWorkerTables() {
        return REQUIRED_WORKER_TABLES;
    }

    @Override
    public SchemaFilter getCreateFilter() {
        return WORKER_SCHEMA_FILTER;
    }

    @Override
    public SchemaFilter getDropFilter() {
        return WORKER_SCHEMA_FILTER;
    }

    @Override
    public SchemaFilter getTruncatorFilter() {
        return WORKER_SCHEMA_FILTER;
    }

    @Override
    public SchemaFilter getMigrateFilter() {
        return WORKER_SCHEMA_FILTER;
    }

    @Override
    public SchemaFilter getValidateFilter() {
        return WORKER_SCHEMA_FILTER;
    }
}
