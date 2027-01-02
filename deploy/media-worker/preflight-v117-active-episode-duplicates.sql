-- ============================================================================
-- Kiếm Lai Universe — Read-Only Production Preflight Before Applying V117
-- Milestone: MS08-NEXT05-06-CLOSEOUT-FINAL-GUARDS01
--
-- SAFETY GUARANTEES:
--   - 100% READ-ONLY (SELECT statements only; ZERO DDL, ZERO INSERT/UPDATE/DELETE).
--   - Bounded output (LIMIT 100) safe to run on live Aiven MySQL before applying V117.
--   - Exact predicate match with V117's stored generated column and unique index:
--       active_episode_number = CASE WHEN type = 'EPISODE' AND status <> 'ARCHIVED'
--                                    THEN number ELSE NULL END
--       UNIQUE (title_id, active_episode_number)
--
-- DO NOT alter or delete existing business data automatically. If query #1 or #2
-- reports any duplicate active episode group, resolve the business conflict explicitly
-- before enabling V117 migration.
-- ============================================================================

-- 1. High-level gate verdict: SAFE_TO_APPLY_V117 vs BLOCKED_RESOLVE_DUPLICATES_FIRST
SELECT
    COUNT(*) AS duplicate_active_episode_groups,
    CASE
        WHEN COUNT(*) = 0 THEN 'SAFE_TO_APPLY_V117'
        ELSE 'BLOCKED_RESOLVE_DUPLICATES_FIRST'
    END AS v117_preflight_status
FROM (
    SELECT title_id, number
    FROM screen_entries
    WHERE type = 'EPISODE'
      AND status <> 'ARCHIVED'
      AND number IS NOT NULL
    GROUP BY title_id, number
    HAVING COUNT(*) > 1
) dup_groups;

-- 2. Bounded detail list of any conflicting active (title_id, episode_number) groups
SELECT
    e.title_id,
    t.slug AS title_slug,
    t.title AS title_name,
    e.number AS episode_number,
    COUNT(*) AS duplicate_count,
    GROUP_CONCAT(
        CONCAT(e.id, ':', e.status, ':', e.slug)
        ORDER BY e.created_at ASC, e.id ASC
        SEPARATOR ' | '
    ) AS conflicting_entries
FROM screen_entries e
LEFT JOIN screen_titles t ON t.id = e.title_id
WHERE e.type = 'EPISODE'
  AND e.status <> 'ARCHIVED'
  AND e.number IS NOT NULL
GROUP BY e.title_id, t.slug, t.title, e.number
HAVING COUNT(*) > 1
ORDER BY duplicate_count DESC, e.title_id ASC, e.number ASC
LIMIT 100;

-- 3. Informational breakdown confirming non-EPISODE / ARCHIVED / NULL-number rows
--    evaluate to NULL in V117's generated column and remain unconstrained
SELECT
    type,
    status,
    COUNT(*) AS entry_count,
    SUM(CASE WHEN number IS NULL THEN 1 ELSE 0 END) AS null_number_count
FROM screen_entries
GROUP BY type, status
ORDER BY type ASC, status ASC
LIMIT 100;

-- 4. Informational snapshot of existing local-source versions & pending/leased HLS jobs
--    (verifies pre-V117 primary-library records that will inherit NULL -> 'primary-library')
SELECT
    COUNT(*) AS local_source_version_count
FROM media_asset_versions
WHERE storage_provider_id = 'local-source';

SELECT
    status,
    packaging_mode,
    COUNT(*) AS job_count
FROM media_video_packaging_jobs
WHERE status IN ('PENDING', 'LEASED', 'FAILED')
GROUP BY status, packaging_mode
ORDER BY status ASC, packaging_mode ASC
LIMIT 100;
