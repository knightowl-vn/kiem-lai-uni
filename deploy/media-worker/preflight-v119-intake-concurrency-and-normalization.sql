-- ============================================================================
-- Kiếm Lai Universe — Read-Only Production Preflight Before Applying V119
-- Milestone: MS08-REMOTE-WORKER-LIVE-FINAL01 (ACCEPTANCE-CLOSEOUT)
--
-- SAFETY GUARANTEES:
--   - 100% READ-ONLY (SELECT statements only; ZERO DDL, ZERO INSERT/UPDATE/DELETE).
--   - Bounded output (LIMIT 100) safe to run on live Aiven MySQL before applying V119.
--   - Exact predicate match with V119's stored generated column and unique index:
--       active_target_guard = CASE WHEN status IN (
--           'REQUEST_ACCEPTED', 'WAITING_FOR_TRANSFER', 'RECEIVING_SOURCE',
--           'SOURCE_RECEIVED', 'VALIDATING_SOURCE', 'SOURCE_VERIFIED',
--           'READY_FOR_PACKAGING'
--       ) THEN consumer_target_id ELSE NULL END
--       UNIQUE (active_target_guard)
-- ============================================================================

-- 1. Current Flyway schema version (expect V118 before upgrade, V119 after)
SELECT installed_rank, version, description, installed_on, success
FROM flyway_schema_history
ORDER BY installed_rank DESC
LIMIT 5;

-- 2. V119 Gate Verdict: Duplicate active consumer_target_id intakes
SELECT
    COUNT(*) AS duplicate_active_target_groups,
    CASE
        WHEN COUNT(*) = 0 THEN 'SAFE_TO_APPLY_V119'
        ELSE 'BLOCKED_RESOLVE_DUPLICATE_ACTIVE_INTAKES_FIRST'
    END AS v119_preflight_status
FROM (
    SELECT consumer_target_id
    FROM media_source_intakes
    WHERE consumer_target_id IS NOT NULL
      AND status IN (
          'REQUEST_ACCEPTED',
          'WAITING_FOR_TRANSFER',
          'RECEIVING_SOURCE',
          'SOURCE_RECEIVED',
          'VALIDATING_SOURCE',
          'SOURCE_VERIFIED',
          'READY_FOR_PACKAGING'
      )
    GROUP BY consumer_target_id
    HAVING COUNT(*) > 1
) dup_targets;

-- 3. Detail of any duplicate active consumer_target_id groups (if any)
SELECT
    consumer_target_id,
    COUNT(*) AS active_intake_count,
    GROUP_CONCAT(CONCAT(id, ':', status) ORDER BY created_at ASC SEPARATOR ' | ') AS active_intakes
FROM media_source_intakes
WHERE consumer_target_id IS NOT NULL
  AND status IN (
      'REQUEST_ACCEPTED',
      'WAITING_FOR_TRANSFER',
      'RECEIVING_SOURCE',
      'SOURCE_RECEIVED',
      'VALIDATING_SOURCE',
      'SOURCE_VERIFIED',
      'READY_FOR_PACKAGING'
  )
GROUP BY consumer_target_id
HAVING COUNT(*) > 1
LIMIT 100;

-- 4. Storage-root normalization audit (rows V119 will lowercase/trim)
SELECT 'media_source_intakes' AS table_name,
       COUNT(*) AS non_normalized_rows
FROM media_source_intakes
WHERE target_storage_root_id IS NOT NULL
  AND BINARY target_storage_root_id <> BINARY LOWER(TRIM(target_storage_root_id))
UNION ALL
SELECT 'media_asset_versions' AS table_name,
       COUNT(*) AS non_normalized_rows
FROM media_asset_versions
WHERE source_storage_root_id IS NOT NULL
  AND BINARY source_storage_root_id <> BINARY LOWER(TRIM(source_storage_root_id))
UNION ALL
SELECT 'media_video_packaging_jobs' AS table_name,
       COUNT(*) AS non_normalized_rows
FROM media_video_packaging_jobs
WHERE target_storage_root_id IS NOT NULL
  AND BINARY target_storage_root_id <> BINARY LOWER(TRIM(target_storage_root_id));

-- 5. Intake status & active lease summary
SELECT status, COUNT(*) AS intake_count,
       SUM(CASE WHEN lease_owner IS NOT NULL AND lease_expires_at > UTC_TIMESTAMP(6) THEN 1 ELSE 0 END) AS active_leases
FROM media_source_intakes
GROUP BY status
ORDER BY status ASC;

-- 6. Packaging job status & active lease summary
SELECT status, packaging_mode, target_storage_root_id, COUNT(*) AS job_count,
       SUM(CASE WHEN lease_owner IS NOT NULL AND lease_expires_at > UTC_TIMESTAMP(6) THEN 1 ELSE 0 END) AS active_leases
FROM media_video_packaging_jobs
GROUP BY status, packaging_mode, target_storage_root_id
ORDER BY status ASC, packaging_mode ASC
LIMIT 100;

-- 7. Worker node heartbeat snapshot
SELECT worker_id, runtime_role, storage_root_id, software_version,
       active_source_transfers, active_source_validations, active_packaging_jobs,
       last_heartbeat_at
FROM media_worker_nodes
ORDER BY last_heartbeat_at DESC
LIMIT 20;
