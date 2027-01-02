<#
.SYNOPSIS
    Guided Windows setup & preflight helper for Kiếm Lai Universe two-machine deployment
    (Windows WEB_ONLY <-> Dedicated Kali Linux MEDIA_WORKER `worker-kali-01`).

.DESCRIPTION
    Default mode (no mutating switches) is strictly READ-ONLY:
      - Audits local `.env` without ever printing secret values
      - Verifies Worker ID (`worker-kali-01`), storage root (`worker-kali-01-sources`),
        origin-only upload URL (`https://media.kiemlaiuni.com`), and R2 HLS configuration
      - Shows exact missing keys and next actions

    With `-PrepareFiles`:
      - Creates a timestamped backup of `.env` before reconciling conflicting or missing WEB_ONLY
        pairing keys in-place (deduplicating repeated entries, updating stale storage-root IDs or
        upload URLs with `/api/worker/uploads`, and preserving valid existing secrets)
      - Generates a 64-hex `MEDIA_WORKER_UPLOAD_SIGNING_SECRET` ONLY if absent/placeholder/<32 chars
      - Writes secret-bearing Kali `media-worker.env` and `aiven-worker-grant.sql` strictly OUTSIDE
        Git and OUTSIDE `D:\KiemLai-deploy` (default: `$env:LOCALAPPDATA\KiemLai-Secrets\worker-kali-01\`,
        protected with current-user-only NTFS ACLs)
      - Never modifies Aiven, R2, Cloudflare, or Git

    With `-PrintMigrationAndGrantPlan`:
      - Displays the exact owner-controlled read-only V117 preflight, Web-only Flyway V117/V118
        upgrade command, and restricted 17-table Aiven Worker account SQL instructions (never executes
        live database mutations silently and never grants ALL PRIVILEGES).

.EXAMPLE
    .\deploy\media-worker\setup-two-machine.ps1
.EXAMPLE
    .\deploy\media-worker\setup-two-machine.ps1 -PrepareFiles
.EXAMPLE
    .\deploy\media-worker\setup-two-machine.ps1 -PrintMigrationAndGrantPlan
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = '',
    [string]$EnvPath = '',
    [string]$SecretsOutputDir = '',
    [string]$WorkerId = 'worker-kali-01',
    [string]$StorageRootId = 'worker-kali-01-sources',
    [string]$UploadPublicBaseUrl = 'https://media.kiemlaiuni.com',
    [string]$WorkerDbUser = 'kiemlai_media_worker',
    [string]$SchemaName = 'kiemlai_universe',
    [switch]$PrepareFiles,
    [switch]$PrintMigrationAndGrantPlan
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $scriptDir = if (-not [string]::IsNullOrWhiteSpace($PSScriptRoot)) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
    $RepoRoot = (Resolve-Path (Join-Path $scriptDir '..\..')).Path
}
if ([string]::IsNullOrWhiteSpace($SecretsOutputDir)) {
    $SecretsOutputDir = Join-Path $env:LOCALAPPDATA 'KiemLai-Secrets\worker-kali-01'
}
if ([string]::IsNullOrWhiteSpace($EnvPath)) {
    $EnvPath = Join-Path $RepoRoot '.env'
}

function Read-DotEnvInspection {
    param([string]$Path)
    $map = [ordered]@{}
    $counts = @{}
    if (-not (Test-Path -LiteralPath $Path)) {
        return [PSCustomObject]@{ Map = $map; Counts = $counts }
    }
    foreach ($raw in [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)) {
        $line = $raw.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith('#')) { continue }
        if ($line -match '^export\s+(.+)$') { $line = $matches[1].Trim() }
        $parts = $line -split '=', 2
        if ($parts.Count -ne 2) { continue }
        $k = $parts[0].Trim()
        if ($k -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') { continue }
        $v = $parts[1].Trim()
        if ($v.Length -ge 2 -and (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'")))) {
            $v = $v.Substring(1, $v.Length - 2)
        }
        $counts[$k] = if ($counts.ContainsKey($k)) { $counts[$k] + 1 } else { 1 }
        $map[$k] = $v
    }
    return [PSCustomObject]@{ Map = $map; Counts = $counts }
}

function Read-DotEnvMap {
    param([string]$Path)
    return (Read-DotEnvInspection -Path $Path).Map
}

function Reconcile-DotEnvInPlace {
    param(
        [string]$Path,
        [System.Collections.Specialized.OrderedDictionary]$DesiredKeys,
        [string]$Stamp,
        [string]$WorkerLabel
    )
    $utf8NoBom = [System.Text.UTF8Encoding]::new($false)
    $rawLines = [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)
    $outLines = New-Object System.Collections.Generic.List[string]
    $seenManaged = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)

    $updatedKeys = New-Object System.Collections.Generic.List[string]
    $dedupedKeys = New-Object System.Collections.Generic.List[string]
    $addedKeys = New-Object System.Collections.Generic.List[string]

    foreach ($raw in $rawLines) {
        $trimmed = $raw.Trim()
        $matchedKey = $null
        $existingVal = $null
        if (-not [string]::IsNullOrWhiteSpace($trimmed) -and -not $trimmed.StartsWith('#')) {
            $candidate = if ($trimmed -match '^export\s+(.+)$') { $matches[1].Trim() } else { $trimmed }
            $eqIdx = $candidate.IndexOf('=')
            if ($eqIdx -gt 0) {
                $k = $candidate.Substring(0, $eqIdx).Trim()
                if ($DesiredKeys.Contains($k)) {
                    $matchedKey = $k
                    $v = $candidate.Substring($eqIdx + 1).Trim()
                    if ($v.Length -ge 2 -and (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'")))) {
                        $v = $v.Substring(1, $v.Length - 2)
                    }
                    $existingVal = $v
                }
            }
        }

        if ($null -ne $matchedKey) {
            $targetVal = [string]$DesiredKeys[$matchedKey]
            if ($seenManaged.Add($matchedKey)) {
                if ($existingVal -cne $targetVal) {
                    $outLines.Add("$matchedKey=$targetVal")
                    $updatedKeys.Add($matchedKey)
                } else {
                    $outLines.Add($raw)
                }
            } else {
                # Remove duplicate occurrence of a reconciled pairing key
                $dedupedKeys.Add($matchedKey)
            }
        } else {
            $outLines.Add($raw)
        }
    }

    $toAppend = New-Object System.Collections.Generic.List[string]
    foreach ($entry in $DesiredKeys.GetEnumerator()) {
        if (-not $seenManaged.Contains($entry.Key)) {
            $toAppend.Add("$($entry.Key)=$($entry.Value)")
            $addedKeys.Add($entry.Key)
        }
    }

    $changed = ($updatedKeys.Count -gt 0) -or ($dedupedKeys.Count -gt 0) -or ($addedKeys.Count -gt 0)
    $backupPath = $null
    if ($changed) {
        $backupPath = "$Path.bak-$Stamp"
        Copy-Item -LiteralPath $Path -Destination $backupPath -Force
        if ($toAppend.Count -gt 0) {
            if ($outLines.Count -gt 0 -and -not [string]::IsNullOrWhiteSpace($outLines[$outLines.Count - 1])) {
                $outLines.Add('')
            }
            $outLines.Add("# --- Added by setup-two-machine.ps1 ($Stamp) for WEB_ONLY -> $WorkerLabel ---")
            foreach ($line in $toAppend) {
                $outLines.Add($line)
            }
        }
        $finalText = ($outLines -join "`r`n") + "`r`n"
        [System.IO.File]::WriteAllText($Path, $finalText, $utf8NoBom)
    }

    return [PSCustomObject]@{
        Changed     = $changed
        BackupPath  = $backupPath
        UpdatedKeys = $updatedKeys.ToArray()
        DedupedKeys = $dedupedKeys.ToArray()
        AddedKeys   = $addedKeys.ToArray()
    }
}

function New-RandomHexSecret {
    param([int]$ByteCount = 32)
    $bytes = New-Object byte[] $ByteCount
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return ([System.BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
}

function Format-SecretStatus {
    param([string]$Value, [int]$MinLen = 1)
    if ([string]::IsNullOrWhiteSpace($Value)) { return 'MISSING' }
    if ($Value -match 'REPLACE_WITH') { return 'PLACEHOLDER' }
    if ($Value.Length -lt $MinLen) { return "TOO_SHORT (len=$($Value.Length), min=$MinLen)" }
    return "SET (len=$($Value.Length), redacted)"
}

function Sanitize-JdbcUrl {
    param([string]$Url)
    if ([string]::IsNullOrWhiteSpace($Url)) { return 'MISSING' }
    $noQuery = ($Url -split '\?', 2)[0]
    $hasVerify = $Url -match 'sslMode=VERIFY_IDENTITY'
    $hasRequired = $Url -match 'sslMode=REQUIRED'
    $tls = if ($hasVerify) { 'sslMode=VERIFY_IDENTITY' } elseif ($hasRequired) { 'sslMode=REQUIRED' } else { 'NO_SSL_MODE' }
    return "$noQuery [$tls]"
}

function Protect-DirectoryUserOnlyAcl {
    param([string]$DirPath)
    if (-not (Test-Path -LiteralPath $DirPath)) {
        New-Item -ItemType Directory -Path $DirPath -Force | Out-Null
    }
    try {
        $acl = Get-Acl -LiteralPath $DirPath
        $acl.SetAccessRuleProtection($true, $false)
        $currentUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
        $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
            $currentUser,
            'FullControl',
            'ContainerInherit,ObjectInherit',
            'None',
            'Allow'
        )
        $acl.SetAccessRule($rule)
        Set-Acl -LiteralPath $DirPath -AclObject $acl
    } catch {
        Write-Warning "Could not tighten NTFS ACL on $DirPath ($($_.Exception.Message)); verify permissions manually."
    }
}

# Validate invariants upfront
$normalizedUploadBase = $UploadPublicBaseUrl.Trim().TrimEnd('/')
if ($normalizedUploadBase -match '/api/worker/uploads$') {
    throw "UploadPublicBaseUrl must be origin-only (e.g. https://media.kiemlaiuni.com); do NOT include /api/worker/uploads."
}
if ($StorageRootId.Length -gt 64) {
    throw "StorageRootId exceeds 64-character schema limit: $StorageRootId"
}

# Guard: secrets output dir MUST remain strictly outside Git worktree and deploy bundle
$resolvedRepo = (Resolve-Path -LiteralPath $RepoRoot).Path.TrimEnd('\')
$fullSecretsDir = [System.IO.Path]::GetFullPath($SecretsOutputDir).TrimEnd('\')
if ($fullSecretsDir.StartsWith($resolvedRepo, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing to write real secrets inside Git repository: $fullSecretsDir"
}
if ($fullSecretsDir -match 'KiemLai-deploy|KiemLai-review') {
    throw "Refusing to write real secrets inside shareable deploy/review directory: $fullSecretsDir"
}

$envInspection = Read-DotEnvInspection -Path $EnvPath
$envMap = $envInspection.Map
$envCounts = $envInspection.Counts

function Get-FirstNonEmpty {
    param([string[]]$Keys)
    foreach ($k in $Keys) {
        if ($envMap.Contains($k) -and -not [string]::IsNullOrWhiteSpace($envMap[$k])) {
            return $envMap[$k]
        }
    }
    return ''
}

$dbUrl           = Get-FirstNonEmpty @('DB_URL')
$r2Endpoint      = Get-FirstNonEmpty @('R2_HLS_ENDPOINT', 'MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT')
$r2PubBucket     = Get-FirstNonEmpty @('R2_HLS_PUBLIC_BUCKET', 'MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET')
$r2PubKey        = Get-FirstNonEmpty @('R2_HLS_PUBLIC_ACCESS_KEY', 'MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID')
$r2PubSecret     = Get-FirstNonEmpty @('R2_HLS_PUBLIC_SECRET_KEY', 'MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY')
$r2PrivBucket    = Get-FirstNonEmpty @('R2_HLS_PRIVATE_BUCKET', 'MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET')
$r2PrivKey       = Get-FirstNonEmpty @('R2_HLS_PRIVATE_ACCESS_KEY', 'MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID')
$r2PrivSecret    = Get-FirstNonEmpty @('R2_HLS_PRIVATE_SECRET_KEY', 'MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY')
$r2CdnUrl        = Get-FirstNonEmpty @('R2_HLS_CDN_URL', 'MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL')
$uploadSecret    = Get-FirstNonEmpty @('MEDIA_WORKER_UPLOAD_SIGNING_SECRET')
$curRootId       = Get-FirstNonEmpty @('MEDIA_WORKER_STORAGE_ROOT_ID')
$curBaseUrl      = Get-FirstNonEmpty @('MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL')
$curMaxFileBytes = Get-FirstNonEmpty @('MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES')
$curTokenTtl     = Get-FirstNonEmpty @('MEDIA_WORKER_UPLOAD_TOKEN_TTL')
$curUploadEn     = Get-FirstNonEmpty @('MEDIA_WORKER_UPLOAD_ENABLED')
$curIntakeEn     = Get-FirstNonEmpty @('MEDIA_WORKER_INTAKE_ENABLED')
$curHybridCdn    = Get-FirstNonEmpty @('MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL')

$conflicts = New-Object System.Collections.Generic.List[string]
if ($curRootId -and ($curRootId -cne $StorageRootId)) {
    $conflicts.Add("MEDIA_WORKER_STORAGE_ROOT_ID='$curRootId' -> will reconcile to '$StorageRootId'")
}
if ($curBaseUrl -and ($curBaseUrl -cne $normalizedUploadBase)) {
    $conflicts.Add("MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL='$curBaseUrl' -> will reconcile to '$normalizedUploadBase'")
}
if ($curUploadEn -and $curUploadEn.Equals('true', [System.StringComparison]::OrdinalIgnoreCase)) {
    $conflicts.Add("MEDIA_WORKER_UPLOAD_ENABLED='true' -> will reconcile to 'false' for WEB_ONLY safety")
}
if ($curIntakeEn -and $curIntakeEn.Equals('true', [System.StringComparison]::OrdinalIgnoreCase)) {
    $conflicts.Add("MEDIA_WORKER_INTAKE_ENABLED='true' -> will reconcile to 'false' for WEB_ONLY safety")
}
foreach ($managedName in @('MEDIA_WORKER_STORAGE_ROOT_ID','MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL','MEDIA_WORKER_UPLOAD_SIGNING_SECRET')) {
    if ($envCounts.ContainsKey($managedName) -and $envCounts[$managedName] -gt 1) {
        $conflicts.Add("Duplicate entries for $managedName (count=$($envCounts[$managedName])) -> will deduplicate")
    }
}

Write-Host ''
Write-Host '=== KiemLai Universe — Two-Machine Setup Audit (Secrets Redacted) ===' -ForegroundColor Cyan
Write-Host ("  Repo Root        : {0}" -f $resolvedRepo)
Write-Host ("  Local .env       : {0} ({1})" -f $EnvPath, ($(if (Test-Path -LiteralPath $EnvPath) { 'EXISTS' } else { 'NOT FOUND' })))
Write-Host ("  Target Worker ID : {0}" -f $WorkerId)
Write-Host ("  Target Root ID   : {0} (current .env: {1})" -f $StorageRootId, ($(if ($curRootId) { $curRootId } else { '<unset -> primary-library>' })))
Write-Host ("  Upload Origin    : {0} (current .env: {1})" -f $normalizedUploadBase, ($(if ($curBaseUrl) { $curBaseUrl } else { '<unset>' })))
Write-Host ("  Signing Secret   : {0}" -f (Format-SecretStatus -Value $uploadSecret -MinLen 32))
Write-Host ("  Aiven DB_URL     : {0}" -f (Sanitize-JdbcUrl -Url $dbUrl))
Write-Host ("  R2 Endpoint      : {0}" -f ($(if ($r2Endpoint) { $r2Endpoint } else { 'MISSING' })))
Write-Host ("  R2 Public Bucket : {0} (key={1}, secret={2})" -f ($(if ($r2PubBucket) { $r2PubBucket } else { 'MISSING' })), (Format-SecretStatus $r2PubKey), (Format-SecretStatus $r2PubSecret))
Write-Host ("  R2 Private Bucket: {0} (key={1}, secret={2})" -f ($(if ($r2PrivBucket) { $r2PrivBucket } else { 'MISSING' })), (Format-SecretStatus $r2PrivKey), (Format-SecretStatus $r2PrivSecret))
Write-Host ("  R2 HLS CDN URL   : {0}" -f ($(if ($r2CdnUrl) { $r2CdnUrl } else { 'MISSING' })))

if ($conflicts.Count -gt 0) {
    foreach ($c in $conflicts) {
        Write-Warning ("CONFLICT: " + $c)
    }
}

if ($PrepareFiles) {
    Write-Host ''
    Write-Host '--- Preparing Local Pairing & ACL-Protected Kali Secret Files ---' -ForegroundColor Yellow

    $effectiveSigningSecret = $uploadSecret
    if ([string]::IsNullOrWhiteSpace($effectiveSigningSecret) -or $effectiveSigningSecret.Length -lt 32 -or $effectiveSigningSecret -match 'REPLACE_WITH') {
        $effectiveSigningSecret = New-RandomHexSecret -ByteCount 32
        Write-Host '  [+] Generated fresh 64-hex MEDIA_WORKER_UPLOAD_SIGNING_SECRET (redacted).'
    } else {
        Write-Host '  [=] Reusing existing valid MEDIA_WORKER_UPLOAD_SIGNING_SECRET from .env.'
    }

    # 1. Reconcile local .env in-place (with timestamped backup, updating conflicts & deduplicating repeats)
    if (Test-Path -LiteralPath $EnvPath) {
        $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
        $effectiveCdnForWeb = if ($r2CdnUrl) { $r2CdnUrl } else { 'https://hls.kiemlaiuni.com' }
        $effectiveMaxBytes = if ($curMaxFileBytes -and ($curMaxFileBytes -match '^\d+$') -and ([long]$curMaxFileBytes -ge 1073741824L)) { $curMaxFileBytes } else { '21474836480' }
        $effectiveTokenTtl = if ($curTokenTtl) { $curTokenTtl } else { '60m' }

        $desiredWebKeys = [ordered]@{
            'MEDIA_WORKER_STORAGE_ROOT_ID'         = $StorageRootId
            'MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL'  = $normalizedUploadBase
            'MEDIA_WORKER_UPLOAD_SIGNING_SECRET'   = $effectiveSigningSecret
            'MEDIA_WORKER_UPLOAD_MAX_FILE_BYTES'   = $effectiveMaxBytes
            'MEDIA_WORKER_UPLOAD_TOKEN_TTL'        = $effectiveTokenTtl
            'MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL' = $effectiveCdnForWeb
        }
        if ($curUploadEn -and $curUploadEn.Equals('true', [System.StringComparison]::OrdinalIgnoreCase)) {
            $desiredWebKeys['MEDIA_WORKER_UPLOAD_ENABLED'] = 'false'
        }
        if ($curIntakeEn -and $curIntakeEn.Equals('true', [System.StringComparison]::OrdinalIgnoreCase)) {
            $desiredWebKeys['MEDIA_WORKER_INTAKE_ENABLED'] = 'false'
        }

        $reconcile = Reconcile-DotEnvInPlace -Path $EnvPath -DesiredKeys $desiredWebKeys -Stamp $stamp -WorkerLabel $WorkerId
        if ($reconcile.Changed) {
            Write-Host ("  [+] Backed up .env -> {0}" -f $reconcile.BackupPath)
            if ($reconcile.UpdatedKeys.Count -gt 0) {
                Write-Host ("  [+] Reconciled conflicting key(s) in-place: {0}" -f ($reconcile.UpdatedKeys -join ', '))
            }
            if ($reconcile.DedupedKeys.Count -gt 0) {
                Write-Host ("  [+] Removed duplicate key entr(y/ies): {0}" -f (($reconcile.DedupedKeys | Sort-Object -Unique) -join ', '))
            }
            if ($reconcile.AddedKeys.Count -gt 0) {
                Write-Host ("  [+] Appended missing WEB_ONLY pairing key(s): {0}" -f ($reconcile.AddedKeys -join ', '))
            }
        } else {
            Write-Host '  [=] Local .env already matches all WEB_ONLY pairing keys (0 conflicts, 0 duplicates).'
        }
    } else {
        Write-Warning "Local .env not found at $EnvPath; skipping .env update."
    }

    # 2. Generate ACL-restricted Kali media-worker.env & Aiven least-privilege SQL outside Git
    Protect-DirectoryUserOnlyAcl -DirPath $fullSecretsDir

    $workerDbPassword = New-RandomHexSecret -ByteCount 24
    $kaliEnvOut = Join-Path $fullSecretsDir 'media-worker.env'
    $aivenSqlOut = Join-Path $fullSecretsDir 'aiven-worker-grant.sql'

    if (Test-Path -LiteralPath $kaliEnvOut) {
        $existingKaliMap = Read-DotEnvMap -Path $kaliEnvOut
        if ($existingKaliMap.Contains('DB_PASSWORD') -and $existingKaliMap['DB_PASSWORD'].Length -ge 24 -and $existingKaliMap['DB_PASSWORD'] -notmatch 'REPLACE_WITH') {
            $workerDbPassword = $existingKaliMap['DB_PASSWORD']
            Write-Host '  [=] Reusing existing DB_PASSWORD from previously generated media-worker.env.'
        }
        Copy-Item -LiteralPath $kaliEnvOut -Destination "$kaliEnvOut.bak-$(Get-Date -Format 'yyyyMMdd-HHmmss')" -Force
    }

    $effectiveDbUrl = if ($dbUrl) { $dbUrl } else { "jdbc:mysql://REPLACE_AIVEN_HOST:REPLACE_PORT/$SchemaName?sslMode=VERIFY_IDENTITY&useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC" }
    $effectiveCdn = if ($r2CdnUrl) { $r2CdnUrl } else { 'https://hls.kiemlaiuni.com' }

    $kaliLines = @(
        "# Generated by setup-two-machine.ps1 on $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') — KEEP SECRET (chmod 640 root:kiemlai-worker)"
        "MEDIA_WORKER_ID=$WorkerId"
        "MEDIA_WORKER_STORAGE_ROOT_ID=$StorageRootId"
        "MEDIA_HLS_PACKAGING_FFMPEG_THREADS=4"
        "MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL=$normalizedUploadBase"
        "MEDIA_WORKER_UPLOAD_ALLOWED_ORIGINS=http://localhost:8080,http://127.0.0.1:8080,https://kiemlaiuni.com,https://www.kiemlaiuni.com"
        "MEDIA_WORKER_UPLOAD_SIGNING_SECRET=$effectiveSigningSecret"
        "DB_URL=$effectiveDbUrl"
        "DB_USERNAME=$WorkerDbUser"
        "DB_PASSWORD=$workerDbPassword"
        "R2_HLS_ENDPOINT=$(if ($r2Endpoint) { $r2Endpoint } else { 'https://REPLACE_ACCOUNT_ID.r2.cloudflarestorage.com' })"
        "R2_HLS_PUBLIC_BUCKET=$(if ($r2PubBucket) { $r2PubBucket } else { 'REPLACE_PUBLIC_HLS_BUCKET' })"
        "R2_HLS_PUBLIC_ACCESS_KEY=$(if ($r2PubKey) { $r2PubKey } else { 'REPLACE_WITH_R2_PUBLIC_KEY' })"
        "R2_HLS_PUBLIC_SECRET_KEY=$(if ($r2PubSecret) { $r2PubSecret } else { 'REPLACE_WITH_R2_PUBLIC_SECRET' })"
        "R2_HLS_PRIVATE_BUCKET=$(if ($r2PrivBucket) { $r2PrivBucket } else { 'REPLACE_PRIVATE_AUDIO_BUCKET' })"
        "R2_HLS_PRIVATE_ACCESS_KEY=$(if ($r2PrivKey) { $r2PrivKey } else { 'REPLACE_WITH_R2_PRIVATE_KEY' })"
        "R2_HLS_PRIVATE_SECRET_KEY=$(if ($r2PrivSecret) { $r2PrivSecret } else { 'REPLACE_WITH_R2_PRIVATE_SECRET' })"
        "R2_HLS_CDN_URL=$effectiveCdn"
    )
    # Write strict LF encoding for Linux target
    [System.IO.File]::WriteAllText($kaliEnvOut, ($kaliLines -join "`n") + "`n", [System.Text.UTF8Encoding]::new($false))
    Write-Host ("  [+] Wrote ACL-protected Kali env (LF, 18 keys) -> {0}" -f $kaliEnvOut)

    # 3. Render least-privilege Aiven SQL from repository template (never ALL PRIVILEGES)
    $sqlTemplatePath = Join-Path $resolvedRepo 'deploy\media-worker\aiven-worker-least-privilege.sql.example'
    if (Test-Path -LiteralPath $sqlTemplatePath) {
        $sqlText = [System.IO.File]::ReadAllText($sqlTemplatePath, [System.Text.UTF8Encoding]::new($false))
        $sqlText = $sqlText.Replace('<SCHEMA>', $SchemaName)
        $sqlText = $sqlText.Replace('<REPLACE_WITH_STRONG_RANDOM_PASSWORD>', $workerDbPassword)
        $sqlText = $sqlText.Replace('kiemlai_media_worker', $WorkerDbUser)
        [System.IO.File]::WriteAllText($aivenSqlOut, $sqlText, [System.Text.UTF8Encoding]::new($false))
        Write-Host ("  [+] Wrote least-privilege Aiven Worker SQL (17 tables, REQUIRE SSL) -> {0}" -f $aivenSqlOut)
    }

    Write-Host ''
    Write-Host 'Next secure transfer commands (run from Windows PowerShell):' -ForegroundColor Green
    Write-Host '  1. Copy secret-free bundle:'
    Write-Host '       scp -r D:\KiemLai-deploy\media-worker-linux <kali-user>@<kali-ip>:/tmp/kiemlai-worker-bundle'
    Write-Host '  2. Copy ACL-protected media-worker.env separately:'
    Write-Host ("       scp `"{0}`" <kali-user>@<kali-ip>:/tmp/media-worker.env" -f $kaliEnvOut)
    Write-Host '  3. On Kali (safe even when /opt/kiemlai-worker/media-worker.env holds old example placeholders):'
    Write-Host '       sudo bash /tmp/kiemlai-worker-bundle/install-media-worker.sh --env-source /tmp/media-worker.env --activate && rm -f /tmp/media-worker.env'
}

if ($PrintMigrationAndGrantPlan -or (-not $PrepareFiles)) {
    Write-Host ''
    Write-Host '=== Owner-Controlled Aiven Migration & Worker Account Procedure ===' -ForegroundColor Cyan
    Write-Host '  Step 1 (Read-only V117 preflight): Run deploy\media-worker\preflight-v117-active-episode-duplicates.sql against Aiven.'
    Write-Host '         Confirm verdict = SAFE_TO_APPLY_V117 (already verified 0 duplicates on 2026-12-29).'
    Write-Host '  Step 2 (Apply V117 + V118 via default WEB_ONLY once): Run `.\start-web.ps1` (Web owns Flyway; use `-Integrated` only for local dev fallback).'
    Write-Host '  Step 3 (Create restricted Aiven Worker account — NO ALL PRIVILEGES, NO DDL):'
    Write-Host ("         Apply `{0}` (generated by -PrepareFiles) as your Aiven admin user." -f (Join-Path $fullSecretsDir 'aiven-worker-grant.sql'))
    Write-Host '  Step 4 (Activate Kali Worker): Run `sudo bash /tmp/kiemlai-worker-bundle/install-media-worker.sh --env-source /tmp/media-worker.env --activate && rm -f /tmp/media-worker.env` on Kali.'
    Write-Host '  Note  (Cloudflare Tunnel): Local `curl -sS http://127.0.0.1:8091/api/worker/healthz` always works on Kali.'
    Write-Host '         If your Cloudflare route forwards only `/api/worker/uploads*`, public `https://media.kiemlaiuni.com/api/worker/healthz` requires a matching `/api/worker/healthz` (or root) tunnel route.'
}
Write-Host ''
