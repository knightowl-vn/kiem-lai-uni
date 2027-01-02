-- ============================================================================
-- V119: Concurrency-safe active-target intake uniqueness, explicit source_action
--       (INITIAL_ATTACH | RELOCATE_SAME_SOURCE | REPLACE_DIFFERENT_SOURCE),
--       and normalized lowercase storage root IDs for B-tree index usage.
-- ============================================================================

UPDATE media_source_intakes
SET target_storage_root_id = LOWER(TRIM(target_storage_root_id))
WHERE target_storage_root_id IS NOT NULL
  AND BINARY target_storage_root_id <> BINARY LOWER(TRIM(target_storage_root_id));

UPDATE media_asset_versions
SET source_storage_root_id = LOWER(TRIM(source_storage_root_id))
WHERE source_storage_root_id IS NOT NULL
  AND BINARY source_storage_root_id <> BINARY LOWER(TRIM(source_storage_root_id));

UPDATE media_video_packaging_jobs
SET target_storage_root_id = LOWER(TRIM(target_storage_root_id))
WHERE target_storage_root_id IS NOT NULL
  AND BINARY target_storage_root_id <> BINARY LOWER(TRIM(target_storage_root_id));

ALTER TABLE media_source_intakes
    ADD COLUMN source_action VARCHAR(32) NOT NULL DEFAULT 'INITIAL_ATTACH' AFTER confirm_staged_replacement,
    ADD COLUMN active_target_guard CHAR(36) GENERATED ALWAYS AS (
        CASE
            WHEN status IN (
                'REQUEST_ACCEPTED',
                'WAITING_FOR_TRANSFER',
                'RECEIVING_SOURCE',
                'SOURCE_RECEIVED',
                'VALIDATING_SOURCE',
                'SOURCE_VERIFIED',
                'READY_FOR_PACKAGING'
            ) THEN consumer_target_id
            ELSE NULL
        END
    ) STORED,
    ADD CONSTRAINT chk_media_source_intakes_source_action CHECK (
        source_action IN ('INITIAL_ATTACH', 'RELOCATE_SAME_SOURCE', 'REPLACE_DIFFERENT_SOURCE')
    ),
    ADD CONSTRAINT uq_media_source_intakes_active_target UNIQUE (active_target_guard);
