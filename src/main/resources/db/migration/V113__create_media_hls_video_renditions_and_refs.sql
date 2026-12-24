-- ============================================================================
-- V113__create_media_hls_video_renditions_and_refs.sql
-- ============================================================================
-- MS08-VIDEO-OPTIMIZATION04A (incl. MYSQL-ACCEPTANCE01 Hardening) —
-- Immutable HLS Video Rendition Storage Foundation & Reference-Safe Ownership:
--   1. Creates `media_hls_video_renditions` for immutable per-tier HLS video
--      renditions under disjoint prefixes (`hls/r/<token>/` or
--      `objects/hls/renditions/<asset>/v<ver>/<uuid>/`) with explicit NOT NULL
--      MySQL CHECK constraints for verified bitstream, timeline, and inventory
--      evidence, plus fenced deletion-reservation state.
--   2. Creates `media_hls_package_rendition_refs` for explicit package-to-
--      rendition ownership references with composite foreign keys enforcing
--      same-asset, same-source-version, and same-tier rendition binding,
--      unique package membership & sort ordering, and zero cascade deletion
--      (`ON UPDATE RESTRICT ON DELETE RESTRICT`).
--
-- Hard Safety Invariants:
--   - Strictly additive schema only; V1..V112 remain byte-for-byte untouched.
--   - Zero backfill, zero data rewrite, zero DROP TABLE / DROP COLUMN / TRUNCATE.
--   - Zero cross-module foreign keys (pure Media bounded context).
--   - Note: package-side `(asset_id, source_version_id, source_version_number)`
--     ownership parity against `media_hls_track_packages` is additionally
--     enforced transactionally under Global Lock Order in
--     `HlsRenditionOwnershipService`, because historical V101 cannot be modified.
-- ============================================================================

CREATE TABLE media_hls_video_renditions (
    id CHAR(36) NOT NULL,
    rendition_uuid CHAR(36) NOT NULL,
    asset_id CHAR(36) NOT NULL,
    source_version_id CHAR(36) NOT NULL,
    source_version_number INT NOT NULL,
    source_content_sha256 CHAR(64) NOT NULL,
    quality_tier VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    encoding_profile VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    effective_x264_preset VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    effective_segment_duration_seconds INT NOT NULL,
    visibility_scope VARCHAR(24) NOT NULL,
    storage_provider_id VARCHAR(50) NOT NULL,
    storage_bucket_name VARCHAR(100) NOT NULL,
    rendition_prefix VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    playlist_key VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    init_segment_key VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    init_segment_sha256 CHAR(64) NULL,
    actual_codec_string VARCHAR(64) NULL,
    actual_width INT NULL,
    actual_height INT NULL,
    actual_frame_rate DOUBLE NULL,
    actual_h264_profile VARCHAR(32) NULL,
    actual_h264_level VARCHAR(16) NULL,
    verified_max_ref_frames INT NULL,
    bitstream_provenance VARCHAR(32) NULL,
    color_metadata_json VARCHAR(1000) NULL,
    segment_count INT NULL,
    duration_seconds DOUBLE NULL,
    segment_timeline_digest_sha256 CHAR(64) NULL,
    inventory_digest_sha256 CHAR(64) NULL,
    peak_bitrate_bps BIGINT NULL,
    average_bitrate_bps BIGINT NULL,
    total_size_bytes BIGINT NULL,
    object_count INT NULL,
    objects_manifest_json MEDIUMTEXT NULL,
    status VARCHAR(24) NOT NULL,
    attempt_fence_token VARCHAR(64) NOT NULL,
    deletion_fence_token VARCHAR(64) NULL,
    deletion_reserved_at DATETIME(6) NULL,
    deletion_claim_expires_at DATETIME(6) NULL,
    verified_at DATETIME(6) NULL,
    purged_at DATETIME(6) NULL,
    last_failure_reason VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_media_hls_video_renditions PRIMARY KEY (id),
    CONSTRAINT fk_hls_vid_rend_asset FOREIGN KEY (asset_id)
        REFERENCES media_assets (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_vid_rend_version_triplet FOREIGN KEY (source_version_id, asset_id, source_version_number)
        REFERENCES media_asset_versions (id, asset_id, version_number) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT uq_hls_vid_rend_uuid UNIQUE (rendition_uuid),
    CONSTRAINT uq_hls_vid_rend_prefix UNIQUE (storage_provider_id, storage_bucket_name, rendition_prefix),
    CONSTRAINT uq_hls_vid_rend_ownership_identity UNIQUE (id, asset_id, source_version_id, source_version_number, quality_tier),
    CONSTRAINT chk_hls_vid_rend_tier CHECK (quality_tier IN ('720p', '1080p', '2160p', 'source')),
    CONSTRAINT chk_hls_vid_rend_profile CHECK (encoding_profile IN ('compat-h264-v1', 'efficient-h264-v1')),
    CONSTRAINT chk_hls_vid_rend_preset CHECK (
        effective_x264_preset IN ('ultrafast', 'superfast', 'veryfast', 'faster', 'fast', 'medium', 'slow')
    ),
    CONSTRAINT chk_hls_vid_rend_efficient_preset CHECK (
        encoding_profile <> 'efficient-h264-v1' OR effective_x264_preset = 'slow'
    ),
    CONSTRAINT chk_hls_vid_rend_seg_dur CHECK (effective_segment_duration_seconds BETWEEN 2 AND 10),
    CONSTRAINT chk_hls_vid_rend_visibility CHECK (visibility_scope IN ('PUBLIC_DELIVERY', 'PRIVATE_DELIVERY')),
    CONSTRAINT chk_hls_vid_rend_bucket CHECK (TRIM(storage_bucket_name) <> ''),
    CONSTRAINT chk_hls_vid_rend_attempt_token CHECK (TRIM(attempt_fence_token) <> ''),
    CONSTRAINT chk_hls_vid_rend_source_sha CHECK (CHAR_LENGTH(source_content_sha256) = 64),
    CONSTRAINT chk_hls_vid_rend_provenance CHECK (
        bitstream_provenance IS NULL
        OR bitstream_provenance IN ('SPS_AVCC_VERIFIED', 'FFPROBE_VERIFIED', 'LEGACY_UNVERIFIED')
    ),
    CONSTRAINT chk_hls_vid_rend_status CHECK (
        status IN (
            'STAGING',
            'VERIFIED_AVAILABLE',
            'DELETION_RESERVED',
            'PURGING',
            'PURGED',
            'FAILED_ABANDONED',
            'MISSING_UNVERIFIED'
        )
    ),
    CONSTRAINT chk_hls_vid_rend_verified_evidence CHECK (
        status <> 'VERIFIED_AVAILABLE'
        OR (
            verified_at IS NOT NULL
            AND init_segment_sha256 IS NOT NULL AND CHAR_LENGTH(init_segment_sha256) = 64
            AND actual_codec_string IS NOT NULL AND TRIM(actual_codec_string) <> ''
            AND actual_width IS NOT NULL AND actual_width > 0
            AND actual_height IS NOT NULL AND actual_height > 0
            AND actual_frame_rate IS NOT NULL AND actual_frame_rate > 0
            AND actual_h264_profile IS NOT NULL AND TRIM(actual_h264_profile) <> ''
            AND actual_h264_level IS NOT NULL AND TRIM(actual_h264_level) <> ''
            AND bitstream_provenance IS NOT NULL
            AND segment_count IS NOT NULL AND segment_count >= 1
            AND duration_seconds IS NOT NULL AND duration_seconds > 0
            AND segment_timeline_digest_sha256 IS NOT NULL AND CHAR_LENGTH(segment_timeline_digest_sha256) = 64
            AND inventory_digest_sha256 IS NOT NULL AND CHAR_LENGTH(inventory_digest_sha256) = 64
            AND peak_bitrate_bps IS NOT NULL AND peak_bitrate_bps > 0
            AND average_bitrate_bps IS NOT NULL AND average_bitrate_bps > 0 AND average_bitrate_bps <= peak_bitrate_bps
            AND total_size_bytes IS NOT NULL AND total_size_bytes > 0
            AND object_count IS NOT NULL AND object_count >= 3
            AND deletion_fence_token IS NULL
        )
    ),
    CONSTRAINT chk_hls_vid_rend_efficient_verified CHECK (
        status <> 'VERIFIED_AVAILABLE'
        OR encoding_profile <> 'efficient-h264-v1'
        OR (
            bitstream_provenance = 'SPS_AVCC_VERIFIED'
            AND actual_h264_profile = 'High'
            AND verified_max_ref_frames IS NOT NULL
            AND verified_max_ref_frames BETWEEN 1 AND 4
            AND actual_codec_string LIKE 'avc1.%'
        )
    ),
    CONSTRAINT chk_hls_vid_rend_deletion_fence CHECK (
        status NOT IN ('DELETION_RESERVED', 'PURGING')
        OR (
            deletion_fence_token IS NOT NULL
            AND TRIM(deletion_fence_token) <> ''
            AND deletion_reserved_at IS NOT NULL
            AND deletion_claim_expires_at IS NOT NULL
            AND deletion_claim_expires_at > deletion_reserved_at
        )
    ),
    CONSTRAINT chk_hls_vid_rend_purged_at CHECK (
        status <> 'PURGED' OR purged_at IS NOT NULL
    ),
    CONSTRAINT chk_hls_vid_rend_persistence CHECK (persistence_version >= 0),
    CONSTRAINT chk_hls_vid_rend_timestamps CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_hls_vid_rend_lookup
    ON media_hls_video_renditions (asset_id, source_version_id, quality_tier, status);

CREATE INDEX idx_hls_vid_rend_asset_status
    ON media_hls_video_renditions (asset_id, status);

CREATE INDEX idx_hls_vid_rend_deletion_claim
    ON media_hls_video_renditions (status, deletion_claim_expires_at);

CREATE TABLE media_hls_package_rendition_refs (
    id CHAR(36) NOT NULL,
    package_id CHAR(36) NOT NULL,
    rendition_id CHAR(36) NOT NULL,
    asset_id CHAR(36) NOT NULL,
    source_version_id CHAR(36) NOT NULL,
    source_version_number INT NOT NULL,
    quality_tier VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    sort_order INT NOT NULL,
    ref_role VARCHAR(32) NOT NULL,
    reservation_token VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL,

    CONSTRAINT pk_media_hls_pkg_rend_refs PRIMARY KEY (id),
    CONSTRAINT fk_hls_pkg_rend_ref_pkg FOREIGN KEY (package_id)
        REFERENCES media_hls_track_packages (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_pkg_rend_ref_rend_identity FOREIGN KEY (
        rendition_id, asset_id, source_version_id, source_version_number, quality_tier
    ) REFERENCES media_hls_video_renditions (
        id, asset_id, source_version_id, source_version_number, quality_tier
    ) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_pkg_rend_ref_version_triplet FOREIGN KEY (source_version_id, asset_id, source_version_number)
        REFERENCES media_asset_versions (id, asset_id, version_number) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT uq_hls_pkg_rend_ref_pkg_rend UNIQUE (package_id, rendition_id),
    CONSTRAINT uq_hls_pkg_rend_ref_pkg_tier UNIQUE (package_id, quality_tier),
    CONSTRAINT uq_hls_pkg_rend_ref_pkg_sort UNIQUE (package_id, sort_order),
    CONSTRAINT chk_hls_pkg_rend_ref_tier CHECK (quality_tier IN ('720p', '1080p', '2160p', 'source')),
    CONSTRAINT chk_hls_pkg_rend_ref_sort CHECK (sort_order >= 0),
    CONSTRAINT chk_hls_pkg_rend_ref_role CHECK (
        ref_role IN ('ACTIVE_PACKAGE', 'ROLLBACK_RETAINED', 'IN_PROGRESS_PUBLICATION')
    ),
    CONSTRAINT chk_hls_pkg_rend_ref_in_prog_token CHECK (
        ref_role <> 'IN_PROGRESS_PUBLICATION'
        OR (reservation_token IS NOT NULL AND TRIM(reservation_token) <> '')
    ),
    CONSTRAINT chk_hls_pkg_rend_ref_non_in_prog_token CHECK (
        ref_role = 'IN_PROGRESS_PUBLICATION' OR reservation_token IS NULL
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_hls_pkg_rend_ref_rendition
    ON media_hls_package_rendition_refs (rendition_id, ref_role);

CREATE INDEX idx_hls_pkg_rend_ref_pkg_order
    ON media_hls_package_rendition_refs (package_id, sort_order);

CREATE INDEX idx_hls_pkg_rend_ref_asset
    ON media_hls_package_rendition_refs (asset_id, ref_role);
