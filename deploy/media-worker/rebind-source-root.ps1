<#
.SYNOPSIS
    Verified Source Library Relocation & Rebinding Tool (Offline Verification + Reviewed SQL Emitter).

.DESCRIPTION
    Supports migrating Kiếm Lai original MP4 sources from `E:\KiemLaiSS1` (`primary-library` / NULL)
    to a dedicated Media Worker storage root without re-encoding healthy published HLS packages,
    while keeping existing unleased `PENDING` packaging jobs addressable on the new Worker.

    Workflow:
      1. Stop any active Worker writing/encoding against the old root so no jobs are `LEASED`.
      2. Copy MP4 files from backup drive (e.g. `E:\KiemLaiSS1`) to the dedicated Worker's
         configured sources directory (preserving relative paths).
      3. Export current `(version_id, storage_key, content_hash)` from `media_asset_versions`
         where `storage_provider_id = 'local-source'` into a CSV.
      4. Run this script on the dedicated Worker to cryptographically verify every file's
         SHA-256 against the authoritative DB checksum and emit an exact, reviewed SQL
         rebinding script updating ONLY:
           - `media_asset_versions.source_storage_root_id` (strictly `storage_provider_id = 'local-source'`
             AND matching `content_hash` AND matching expected previous root)
           - unleased `PENDING` `media_video_packaging_jobs.target_storage_root_id` referencing
             those verified `source_version_id`s
           - unleased `REQUEST_ACCEPTED` / `INTAKE_FAILED` `WORKER_LIBRARY` `media_source_intakes`
             referencing those verified relative paths.
      5. Review the emitted SQL, execute in a transaction, verify `verification_status = 'OK_SAFE_TO_COMMIT'`
         and `active_leased_jobs = 0`, then run `COMMIT;` (or `ROLLBACK;` on any mismatch).

    SAFETY:
      - NEVER deletes or modifies original files on E:\ or the destination drive.
      - NEVER connects to Aiven or mutates the database directly.
      - Enforces `VARCHAR(64)` max length on `-NewStorageRootId` (matches V117 schema & Java filter).
      - Rejects symlinks, path traversal, duplicate version IDs, malformed UUIDs/SHA-256, and hash mismatches.
      - By default omits `COMMIT;` so the operator checks `ROW_COUNT()` validation before committing.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$NewSourceRootDir,

    [Parameter(Mandatory = $true)]
    [string]$NewStorageRootId,

    [Parameter(Mandatory = $true)]
    [string]$ExportedVersionsCsvPath,

    [string]$ExpectedOldStorageRootId = 'primary-library',

    [string]$OutputSqlPath = '.\rebind-source-root-verified.sql',

    [switch]$EmitAutoCommit
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $NewSourceRootDir -PathType Container)) {
    throw "NewSourceRootDir does not exist: $NewSourceRootDir"
}
if (-not (Test-Path -LiteralPath $ExportedVersionsCsvPath -PathType Leaf)) {
    throw "ExportedVersionsCsvPath does not exist: $ExportedVersionsCsvPath"
}
if ($NewStorageRootId -notmatch '^[A-Za-z0-9._-]{3,64}$') {
    throw "NewStorageRootId must match ^[A-Za-z0-9._-]{3,64}$ (V117 VARCHAR(64) limit)."
}
if (-not [string]::IsNullOrWhiteSpace($ExpectedOldStorageRootId) -and $ExpectedOldStorageRootId -notmatch '^[A-Za-z0-9._-]{3,64}$') {
    throw "ExpectedOldStorageRootId must match ^[A-Za-z0-9._-]{3,64}$."
}

$resolvedRoot = [System.IO.Path]::GetFullPath($NewSourceRootDir).TrimEnd('\', '/')
$rows = @(Import-Csv -Path $ExportedVersionsCsvPath)
if ($rows.Count -eq 0) {
    throw "ExportedVersionsCsvPath contains 0 data rows: $ExportedVersionsCsvPath"
}

$seenVersionIds = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
$verifiedItems = New-Object System.Collections.Generic.List[object]
$failedCount = 0

foreach ($row in $rows) {
    $versionId = if ($null -ne $row.version_id) { ($row.version_id).Trim() } else { '' }
    $rawStorageKey = if ($null -ne $row.storage_key) { ($row.storage_key).Trim() } else { '' }
    $rawNewRelPath = if ($row.PSObject.Properties['new_relative_path'] -and $row.new_relative_path) { ($row.new_relative_path).Trim() } else { '' }
    $rawSha = if ($row.PSObject.Properties['content_hash'] -and $row.content_hash) { $row.content_hash }
              elseif ($row.PSObject.Properties['content_hash_sha256'] -and $row.content_hash_sha256) { $row.content_hash_sha256 }
              else { '' }
    $expectedSha = $rawSha.Trim().ToLowerInvariant()

    if ($versionId -notmatch '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$') {
        Write-Warning "Invalid UUID version_id: '$versionId'."
        $failedCount++
        continue
    }
    if (-not $seenVersionIds.Add($versionId)) {
        Write-Warning "Duplicate version_id in CSV: '$versionId'."
        $failedCount++
        continue
    }
    if ([string]::IsNullOrWhiteSpace($rawStorageKey) -or $rawStorageKey.Contains('..') -or [System.IO.Path]::IsPathRooted($rawStorageKey)) {
        Write-Warning "Invalid relative storage_key for version '$versionId': '$rawStorageKey'."
        $failedCount++
        continue
    }
    if ($expectedSha -notmatch '^[0-9a-f]{64}$') {
        Write-Warning "Invalid 64-hex SHA-256 content_hash for version '$versionId'."
        $failedCount++
        continue
    }

    # DEF-17: Strip canonical local-source key prefix "ref/<assetId>/" when mapping to physical relative path
    $normalizedKey = $rawStorageKey.Replace('\', '/').TrimStart('/')
    $refAssetPrefix = ''
    $derivedRelPosix = $normalizedKey
    if ($normalizedKey -match '^(ref/[0-9a-fA-F-]{36}/)(.+)$') {
        $refAssetPrefix = $Matches[1]
        $derivedRelPosix = $Matches[2]
    }
    $targetRelPosix = if (-not [string]::IsNullOrWhiteSpace($rawNewRelPath)) {
        if ($rawNewRelPath.Contains('..') -or [System.IO.Path]::IsPathRooted($rawNewRelPath)) {
            Write-Warning "Invalid new_relative_path for version '$versionId': '$rawNewRelPath'."
            $failedCount++
            continue
        }
        $rawNewRelPath.Replace('\', '/').TrimStart('/')
    } else {
        $derivedRelPosix
    }
    $newStorageKey = if ($refAssetPrefix) { $refAssetPrefix + $targetRelPosix } else { $targetRelPosix }

    $relativeOs = $targetRelPosix.Replace('/', '\').TrimStart('\')
    $relativePosix = $targetRelPosix
    $candidate = [System.IO.Path]::GetFullPath((Join-Path $resolvedRoot $relativeOs))
    if (-not $candidate.StartsWith($resolvedRoot + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
        Write-Error "PATH TRAVERSAL REJECTED for version $versionId ($targetRelPosix)"
        $failedCount++
        continue
    }
    if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) {
        Write-Warning "MISSING FILE on destination worker: $targetRelPosix (version $versionId)"
        $failedCount++
        continue
    }
    $itemInfo = Get-Item -LiteralPath $candidate -Force
    if ($itemInfo.Attributes -band [System.IO.FileAttributes]::ReparsePoint) {
        Write-Error "SYMLINK / REPARSE POINT REJECTED for version $versionId ($targetRelPosix)"
        $failedCount++
        continue
    }

    $actualSha = (Get-FileHash -LiteralPath $candidate -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualSha -ne $expectedSha) {
        Write-Error "CHECKSUM MISMATCH for $targetRelPosix (version $versionId): expected=$expectedSha actual=$actualSha"
        $failedCount++
        continue
    }

    $verifiedItems.Add([PSCustomObject]@{
        VersionId     = $versionId.ToLowerInvariant()
        RelativePosix = $relativePosix
        OldRelPosix   = $derivedRelPosix
        NewStorageKey = $newStorageKey
        UpdateKey     = ($newStorageKey -ne $normalizedKey)
        ExpectedSha   = $expectedSha
    })
}

if ($failedCount -gt 0 -or $verifiedItems.Count -eq 0) {
    throw "Verification FAILED for $failedCount row(s) (verified=$($verifiedItems.Count)). No SQL file emitted."
}

$safeNewRoot = $NewStorageRootId.Replace("'", "''")
$oldRootPredicate = if ([string]::IsNullOrWhiteSpace($ExpectedOldStorageRootId) -or $ExpectedOldStorageRootId.Equals('primary-library', [System.StringComparison]::OrdinalIgnoreCase)) {
    "(source_storage_root_id IS NULL OR LOWER(source_storage_root_id) = 'primary-library')"
} else {
    $safeOldRoot = $ExpectedOldStorageRootId.Replace("'", "''").ToLowerInvariant()
    "LOWER(source_storage_root_id) = '$safeOldRoot'"
}
$oldJobRootPredicate = if ([string]::IsNullOrWhiteSpace($ExpectedOldStorageRootId) -or $ExpectedOldStorageRootId.Equals('primary-library', [System.StringComparison]::OrdinalIgnoreCase)) {
    "(target_storage_root_id IS NULL OR LOWER(target_storage_root_id) = 'primary-library')"
} else {
    $safeOldRoot = $ExpectedOldStorageRootId.Replace("'", "''").ToLowerInvariant()
    "LOWER(target_storage_root_id) = '$safeOldRoot'"
}

$versionIdListSql = ($verifiedItems | ForEach-Object { "'" + $_.VersionId.Replace("'", "''") + "'" }) -join ', '
$sqlLines = New-Object System.Collections.Generic.List[string]
$sqlLines.Add("-- Verified Source Root Rebinding SQL generated $(Get-Date -Format o)")
$sqlLines.Add("-- Target source_storage_root_id: $NewStorageRootId (verified files: $($verifiedItems.Count))")
$sqlLines.Add("-- Provider scope: STRICTLY storage_provider_id = 'local-source'")
$sqlLines.Add("")
$sqlLines.Add("START TRANSACTION;")
$sqlLines.Add("")
$sqlLines.Add("-- 1. Preflight check: ensure ZERO active LEASED packaging jobs on target versions before rebinding")
$sqlLines.Add("SELECT COUNT(*) INTO @active_leased_jobs FROM media_video_packaging_jobs WHERE source_version_id IN ($versionIdListSql) AND status = 'LEASED';")
$sqlLines.Add("SET @rebound_versions = 0;")
$sqlLines.Add("SET @rebound_pending_jobs = 0;")
$sqlLines.Add("SET @rebound_intakes = 0;")
$sqlLines.Add("")

foreach ($v in $verifiedItems) {
    $safeVid = $v.VersionId.Replace("'", "''")
    $safeSha = $v.ExpectedSha.Replace("'", "''")
    $safeRel = $v.RelativePosix.Replace("'", "''")
    $safeOldRel = $v.OldRelPosix.Replace("'", "''")
    $safeNewKey = $v.NewStorageKey.Replace("'", "''")

    $sqlLines.Add("-- Version $safeVid ($safeRel)")
    if ($v.UpdateKey) {
        $sqlLines.Add("UPDATE media_asset_versions SET source_storage_root_id = '$safeNewRoot', storage_key = '$safeNewKey' WHERE id = '$safeVid' AND storage_provider_id = 'local-source' AND content_hash = '$safeSha' AND $oldRootPredicate;")
    } else {
        $sqlLines.Add("UPDATE media_asset_versions SET source_storage_root_id = '$safeNewRoot' WHERE id = '$safeVid' AND storage_provider_id = 'local-source' AND content_hash = '$safeSha' AND $oldRootPredicate;")
    }
    $sqlLines.Add("SET @rebound_versions = @rebound_versions + ROW_COUNT();")
    $sqlLines.Add("UPDATE media_video_packaging_jobs SET target_storage_root_id = '$safeNewRoot', updated_at = UTC_TIMESTAMP(6) WHERE source_version_id = '$safeVid' AND status = 'PENDING' AND lease_owner IS NULL AND $oldJobRootPredicate;")
    $sqlLines.Add("SET @rebound_pending_jobs = @rebound_pending_jobs + ROW_COUNT();")
    $sqlLines.Add("UPDATE media_source_intakes SET target_storage_root_id = '$safeNewRoot', updated_at = UTC_TIMESTAMP(6) WHERE source_mode = 'WORKER_LIBRARY' AND source_relative_path = '$safeOldRel' AND status IN ('REQUEST_ACCEPTED', 'INTAKE_FAILED') AND lease_owner IS NULL AND $oldJobRootPredicate;")
    $sqlLines.Add("SET @rebound_intakes = @rebound_intakes + ROW_COUNT();")
    $sqlLines.Add("")
}

$expectedCount = $verifiedItems.Count
$sqlLines.Add("-- 2. Affected-row & active-lease verification gate")
$sqlLines.Add("SELECT")
$sqlLines.Add("    @rebound_versions AS updated_versions,")
$sqlLines.Add("    $expectedCount AS expected_versions,")
$sqlLines.Add("    @rebound_pending_jobs AS updated_pending_jobs,")
$sqlLines.Add("    @rebound_intakes AS updated_library_intakes,")
$sqlLines.Add("    @active_leased_jobs AS active_leased_jobs,")
$sqlLines.Add("    CASE")
$sqlLines.Add("        WHEN @active_leased_jobs > 0 THEN 'BLOCKED_ACTIVE_LEASED_JOB_RUN_ROLLBACK'")
$sqlLines.Add("        WHEN @rebound_versions <> $expectedCount THEN 'BLOCKED_ROW_COUNT_MISMATCH_RUN_ROLLBACK'")
$sqlLines.Add("        ELSE 'OK_SAFE_TO_COMMIT'")
$sqlLines.Add("    END AS verification_status;")
$sqlLines.Add("")

if ($EmitAutoCommit) {
    $sqlLines.Add("COMMIT;")
} else {
    $sqlLines.Add("-- SAFETY DEFAULT: Inspect verification_status above before committing.")
    $sqlLines.Add("-- If verification_status = 'OK_SAFE_TO_COMMIT', execute: COMMIT;")
    $sqlLines.Add("-- Otherwise execute: ROLLBACK;")
}

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($OutputSqlPath, $sqlLines, $utf8NoBom)
Write-Host "[OK] Verified $($verifiedItems.Count) source file(s) by SHA-256. Emitted safe rebinding SQL: $OutputSqlPath" -ForegroundColor Green
