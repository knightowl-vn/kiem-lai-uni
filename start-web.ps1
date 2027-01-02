<#
.SYNOPSIS
    Khoi dong KiemLai Web (Admin + Public Reader) o che do WEB_ONLY mac dinh (ket hop Dedicated Media Worker tren Kali).

.DESCRIPTION
    Tai cau hinh tu .env vao pham vi tien trinh (khong sua .env, khong in bi mat),
    loai bo cac co cu da ngung su dung va JAVA_TOOL_OPTIONS, kiem tra dieu kien tien quyet,
    ngan chan chay trung lap, va khoi dong Spring Boot Web voi bo nho gioi han (-Xms256m -Xmx1024m).

    Mac dinh (WEB_ONLY):
    - Tat Screen/Media HLS Worker cuc bo (ma hoa HLS chay tren Dedicated Worker Kali).
    - Giu nguyen day du tinh nang tai MP4 nhieu Admin tu xa, tao phien tiep nhan ben vung,
      cap token tai len tus truc tiep toi Worker, quan ly hang doi va thu lai an toan.
    - Giu nguyen FFmpeg phia Web cho Narration (thuyet minh truyen).

    Dung tham so -Integrated neu can che do phat trien tich hop (Web + HLS Worker trong cung 1 JVM).

.PARAMETER PreflightOnly
    Chi kiem tra cau hinh va dieu kien tien quyet, khong bien dich, khong tao thu muc,
    khong ket noi CSDL/R2, khong khoi dong server.

.PARAMETER ForceCompile
    Bat buoc bien dich lai bang Maven wrapper (khong chay mvn clean).

.PARAMETER Integrated
    Bat lai HLS Worker tich hop trong cung JVM Web (che do phat trien cuc bo).

.PARAMETER WebOnly
    Tuong thich nguoc (hien da la che do mac dinh khi khong truyen -Integrated).

.PARAMETER AllowedRootDir
    Thu muc goc chua nguon MP4 Local-First (chi dung khi truyen -Integrated). Mac dinh: E:\KiemLaiSS1.

.PARAMETER ScratchRootDir
    Thu muc scratch tam thoi cho FFmpeg HLS encoding (chi dung khi truyen -Integrated). Mac dinh: C:\KiemLai-HlsWork\scratch.

.PARAMETER SourceTempRootDir
    Thu muc tam cho source download/audio (chi dung khi truyen -Integrated). Mac dinh: C:\KiemLai-HlsWork\source-tmp.

.PARAMETER MinFreeScratchGb
    Dung luong trong toi thieu (GB) tren o dia chua ScratchRootDir (chi dung khi truyen -Integrated). Mac dinh: 10.

.PARAMETER Port
    Cong TCP loopback cho Web server. Mac dinh: 8080.
#>
[CmdletBinding()]
param(
    [switch]$PreflightOnly,
    [switch]$ForceCompile,
    [switch]$Integrated,
    [switch]$WebOnly,
    [switch]$AllowMissingSourceDrive,
    [string]$AllowedRootDir = 'E:\KiemLaiSS1',
    [string]$ScratchRootDir = 'C:\KiemLai-HlsWork\scratch',
    [string]$SourceTempRootDir = 'C:\KiemLai-HlsWork\source-tmp',
    [int]$MinFreeScratchGb = 10,
    [int]$Port = 8080
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$RepoRoot = $PSScriptRoot
$EnvFilePath = Join-Path $RepoRoot '.env'
$MvnwCmd = Join-Path $RepoRoot 'mvnw.cmd'
$TargetDir = Join-Path $RepoRoot 'target'
$ClassesDir = Join-Path $TargetDir 'classes'
$MainClassFile = Join-Path $ClassesDir 'com\universe\KiemLaiApplication.class'
$CompileStampFile = Join-Path $TargetDir 'kiemlai-compile.stamp'
$ClasspathFile = Join-Path $TargetDir 'kiemlai-runtime-classpath.txt'
$ArgFile = Join-Path $TargetDir 'kiemlai-web.argfile'
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

if ($Integrated -and $WebOnly) {
    Write-Host "[LOI] Khong the truyen dong thoi -Integrated va -WebOnly." -ForegroundColor Red
    exit 1
}

$EmbeddedWorkerEnabled = [bool]$Integrated
$ProcessRole = if ($EmbeddedWorkerEnabled) { 'web-integrated' } else { 'web-only' }

$IgnoredOrRetiredKeys = @(
    'JAVA_TOOL_OPTIONS',
    'MEDIA_HLS_LOCAL_FIRST_ALLOWED_ROOT',
    'MEDIA_HLS_PACKAGING_STREAMING_SPOOL_ENABLED',
    'MEDIA_HLS_HYBRID_PUBLIC_SOURCE_DELIVERY_ENABLED',
    'MEDIA_HLS_HYBRID_REQUEST_ENABLED',
    'MEDIA_HLS_INCREMENTAL_RENDITIONS_ENABLED',
    'MEDIA_STORAGE_ROUTING_MOVIE_R2_ENABLED',
    'MEDIA_HLS_STORAGE_R2_ENABLED',
    'MEDIA_HLS_LEGACY_ENABLED'
)

function Write-Info {
    param([string]$Message)
    Write-Host "[WEB] $Message" -ForegroundColor Cyan
}

function Fail-Startup {
    param([string]$Message)
    Write-Host "[LOI] $Message" -ForegroundColor Red
    exit 1
}

function Get-SanitizedJdbcDisplay {
    param([string]$RawUrl)
    if ([string]::IsNullOrWhiteSpace($RawUrl)) {
        return '<chua cau hinh>'
    }
    $withoutPrefix = $RawUrl -replace '^jdbc:mysql://', ''
    $beforeQuery = ($withoutPrefix -split '\?', 2)[0]
    if ($beforeQuery -match '@(.+)$') {
        return $matches[1]
    }
    return $beforeQuery
}

function Get-EnvAny {
    param([string[]]$Names)
    foreach ($name in $Names) {
        $val = [System.Environment]::GetEnvironmentVariable($name, 'Process')
        if (-not [string]::IsNullOrWhiteSpace($val)) {
            return $val
        }
    }
    return ''
}

function Normalize-DirectoryPath {
    param([string]$Path)
    $full = [System.IO.Path]::GetFullPath($Path)
    $root = [System.IO.Path]::GetPathRoot($full)
    if ($full.Length -gt $root.Length) {
        return $full.TrimEnd('\', '/')
    }
    return $full
}

function Test-PathsOverlap {
    param(
        [string]$PathA,
        [string]$PathB
    )
    $normA = Normalize-DirectoryPath -Path $PathA
    $normB = Normalize-DirectoryPath -Path $PathB
    if ([string]::Equals($normA, $normB, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $true
    }
    $prefixA = $normA.TrimEnd('\') + '\'
    $prefixB = $normB.TrimEnd('\') + '\'
    if ($normB.StartsWith($prefixA, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $true
    }
    if ($normA.StartsWith($prefixB, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $true
    }
    return $false
}

function Clear-RetiredEnvVars {
    param([string[]]$Keys)
    $cleared = New-Object System.Collections.Generic.List[string]
    foreach ($k in $Keys) {
        $existing = [System.Environment]::GetEnvironmentVariable($k, 'Process')
        if ($null -ne $existing) {
            $cleared.Add($k)
        }
        [System.Environment]::SetEnvironmentVariable($k, $null, 'Process')
    }
    return ,$cleared.ToArray()
}

function Import-DotEnvSecurely {
    param(
        [string]$Path,
        [string[]]$SkipKeys
    )
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        Fail-Startup "Khong tim thay tep .env tai: $Path"
    }
    $skipSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    foreach ($sk in $SkipKeys) {
        [void]$skipSet.Add($sk)
    }

    $loadedCount = 0
    $skippedKeys = New-Object System.Collections.Generic.List[string]
    $lines = [System.IO.File]::ReadAllLines($Path, [System.Text.Encoding]::UTF8)
    foreach ($rawLine in $lines) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrEmpty($line) -or $line.StartsWith('#')) {
            continue
        }
        if ($line -match '^export\s+(.+)$') {
            $line = $matches[1].Trim()
        }
        $eqIdx = $line.IndexOf('=')
        if ($eqIdx -lt 1) {
            continue
        }
        $key = $line.Substring(0, $eqIdx).Trim()
        if ($key -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
            continue
        }
        if ($skipSet.Contains($key)) {
            $skippedKeys.Add($key)
            continue
        }
        $val = $line.Substring($eqIdx + 1).Trim()
        if ($val.Length -ge 2) {
            if (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'"))) {
                $val = $val.Substring(1, $val.Length - 2)
            }
        }
        [System.Environment]::SetEnvironmentVariable($key, $val, 'Process')
        $loadedCount++
    }
    return [PSCustomObject]@{
        LoadedCount = $loadedCount
        SkippedKeys = $skippedKeys.ToArray()
    }
}

function Test-Java25OrNewer {
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $fromHome = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path -LiteralPath $fromHome -PathType Leaf) { $candidates.Add($fromHome) }
    }
    $isolatedJdk25 = 'C:\KiemLai-Tools\jdk-25\bin\java.exe'
    if (Test-Path -LiteralPath $isolatedJdk25 -PathType Leaf) { $candidates.Add($isolatedJdk25) }
    $javaCmd = Get-Command java -ErrorAction SilentlyContinue
    if ($null -ne $javaCmd) { $candidates.Add($javaCmd.Source) }
    if ($candidates.Count -eq 0) {
        Fail-Startup "Khong tim thay 'java' trong JAVA_HOME, C:\KiemLai-Tools\jdk-25 hoac PATH. Yeu cau JDK 25 LTS."
    }
    $lastMajor = $null
    $lastExe = $null
    foreach ($exe in ($candidates | Select-Object -Unique)) {
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        $verOutput = (& $exe -version 2>&1) -join "`n"
        $ErrorActionPreference = $prevPref
        if ($verOutput -match 'version\s+"(\d+)(?:\.(\d+))?') {
            $major = [int]$matches[1]
            if ($major -eq 1 -and $matches[2]) { $major = [int]$matches[2] }
            $lastMajor = $major
            $lastExe = $exe
            if ($major -ge 25) {
                $jdkRoot = Split-Path -Parent (Split-Path -Parent $exe)
                [System.Environment]::SetEnvironmentVariable('JAVA_HOME', $jdkRoot, 'Process')
                return [PSCustomObject]@{
                    Executable = $exe
                    Major      = $major
                }
            }
        }
    }
    if ($null -ne $lastMajor) {
        Fail-Startup "Phien ban Java tim thay la $lastMajor ($lastExe). Yeu cau JDK 25 LTS (dat JAVA_HOME toi JDK 25)."
    }
    Fail-Startup "Khong xac dinh duoc phien ban Java."
}

function Test-BuildFreshness {
    $classesFresh = $false
    $classpathFresh = $false
    $reasons = New-Object System.Collections.Generic.List[string]

    if (-not (Test-Path -LiteralPath $MainClassFile -PathType Leaf)) {
        $reasons.Add('Chua co target/classes/com/universe/KiemLaiApplication.class')
    }
    elseif (-not (Test-Path -LiteralPath $CompileStampFile -PathType Leaf)) {
        $reasons.Add('Chua co moc bien dich target/kiemlai-compile.stamp')
    }
    else {
        $stampTime = (Get-Item -LiteralPath $CompileStampFile).LastWriteTimeUtc
        $classTime = (Get-Item -LiteralPath $MainClassFile).LastWriteTimeUtc
        $refTime = if ($stampTime -lt $classTime) { $stampTime } else { $classTime }
        $pomTime = (Get-Item -LiteralPath (Join-Path $RepoRoot 'pom.xml')).LastWriteTimeUtc
        if ($pomTime -gt $refTime) {
            $reasons.Add('pom.xml moi hon target/classes')
        }
        else {
            $srcMainDir = Join-Path $RepoRoot 'src\main'
            $newerSrc = Get-ChildItem -LiteralPath $srcMainDir -Recurse -File -ErrorAction SilentlyContinue |
                Where-Object { $_.LastWriteTimeUtc -gt $refTime } |
                Select-Object -First 1
            if ($null -ne $newerSrc) {
                $reasons.Add("Nguon src/main moi hon target/classes ($($newerSrc.Name))")
            }
            else {
                $classesFresh = $true
            }
        }
    }

    if (-not (Test-Path -LiteralPath $ClasspathFile -PathType Leaf)) {
        $reasons.Add('Chua co tep classpath cache target/kiemlai-runtime-classpath.txt')
    }
    else {
        $cpTime = (Get-Item -LiteralPath $ClasspathFile).LastWriteTimeUtc
        $pomTime = (Get-Item -LiteralPath (Join-Path $RepoRoot 'pom.xml')).LastWriteTimeUtc
        if ($pomTime -gt $cpTime) {
            $reasons.Add('pom.xml moi hon classpath cache')
        }
        else {
            $classpathFresh = $true
        }
    }

    if (Test-Path -LiteralPath $ArgFile -PathType Leaf) {
        $argBytes = [System.IO.File]::ReadAllBytes($ArgFile)
        if ($argBytes.Length -ge 3 -and $argBytes[0] -eq 0xEF -and $argBytes[1] -eq 0xBB -and $argBytes[2] -eq 0xBF) {
            $reasons.Add('Tep argfile cu co UTF-8 BOM (se tu dong tao lai khong BOM khi khoi dong)')
        }
    }

    return [PSCustomObject]@{
        ClassesFresh   = $classesFresh
        ClasspathFresh = $classpathFresh
        NeedsCompile   = (-not $classesFresh)
        NeedsClasspath = (-not $classpathFresh)
        Reasons        = $reasons.ToArray()
    }
}

function Write-JavaClasspathArgFile {
    param(
        [string]$ArgFilePath,
        [string]$ClassesPath,
        [string]$ClasspathCachePath
    )
    $rawDepClasspath = [System.IO.File]::ReadAllText($ClasspathCachePath, [System.Text.Encoding]::UTF8)
    $depClasspath = ($rawDepClasspath.TrimStart([char]0xFEFF) -replace '[\r\n]+', '').Trim()
    $normClasses = $ClassesPath.Replace('\', '/').Replace('"', '\"')
    $normDeps = $depClasspath.Replace('\', '/').Replace('"', '\"')
    $fullClasspath = if ([string]::IsNullOrEmpty($normDeps)) { $normClasses } else { $normClasses + ';' + $normDeps }
    $argFileContent = "-cp `"$fullClasspath`"`r`n"
    [System.IO.File]::WriteAllText($ArgFilePath, $argFileContent, $Utf8NoBom)

    $writtenBytes = [System.IO.File]::ReadAllBytes($ArgFilePath)
    if ($writtenBytes.Length -lt 4) {
        Fail-Startup "Tep Java argfile khong hop le (qua ngan): $ArgFilePath"
    }
    if ($writtenBytes[0] -eq 0xEF -and $writtenBytes[1] -eq 0xBB -and $writtenBytes[2] -eq 0xBF) {
        Fail-Startup "Tep Java argfile van chua UTF-8 BOM sau khi ghi lai: $ArgFilePath"
    }
    if ($writtenBytes[0] -ne 0x2D -or $writtenBytes[1] -ne 0x63 -or $writtenBytes[2] -ne 0x70 -or $writtenBytes[3] -ne 0x20) {
        Fail-Startup "Tep Java argfile khong bat dau bang '-cp ': $ArgFilePath"
    }
}

function Ensure-NoDuplicateProcess {
    param(
        [int]$TargetPort,
        [bool]$CheckWorker
    )
    $existingListeners = @(Get-NetTCPConnection -LocalPort $TargetPort -State Listen -ErrorAction SilentlyContinue)
    if ($existingListeners.Count -gt 0) {
        $pids = ($existingListeners | Select-Object -ExpandProperty OwningProcess -Unique) -join ', '
        Fail-Startup "Cong $TargetPort dang co tien trinh lang nghe (PID: $pids). Vui long dung Web server cu truoc khi khoi dong lai."
    }

    $allJavaProcs = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" -ErrorAction SilentlyContinue)
    $existingWebJvms = @($allJavaProcs | Where-Object {
        $_.CommandLine -and (
            $_.CommandLine -like '*-Dkiemlai.process.role=web-integrated*' -or
            $_.CommandLine -like '*-Dkiemlai.process.role=web-only*' -or
            $_.CommandLine -like '*-Dkiemlai.process.role=web*'
        )
    })
    if ($existingWebJvms.Count -gt 0) {
        $pids = ($existingWebJvms | Select-Object -ExpandProperty ProcessId) -join ', '
        Fail-Startup "Da phat hien tien trinh KiemLai Web dang chay (PID: $pids). Khong khoi dong trung lap."
    }

    if ($CheckWorker) {
        $existingWorkers = @($allJavaProcs | Where-Object {
            $_.CommandLine -and (
                $_.CommandLine -like '*-Dkiemlai.process.role=media-worker*' -or
                ($_.CommandLine -like '*spring.main.web-application-type=none*' -and $_.CommandLine -like '*KiemLaiApplication*')
            )
        })
        if ($existingWorkers.Count -gt 0) {
            $pids = ($existingWorkers | Select-Object -ExpandProperty ProcessId) -join ', '
            Fail-Startup "Da phat hien HLS Worker doc lap dang chay (PID: $pids). Dung worker cu hoac khoi dong Web mac dinh (WEB_ONLY, khong truyen -Integrated) de tranh chay trung lap hai Worker."
        }
    }
}

Write-Info "Thu muc du an: $RepoRoot"
if ($Port -lt 1 -or $Port -gt 65535) {
    Fail-Startup "Gia tri -Port khong hop le: $Port (phai trong khoang 1..65535)."
}

# 1. Xoa bien moi truong cu / JAVA_TOOL_OPTIONS khoi pham vi tien trinh truoc khi nap .env
$clearedInherited = Clear-RetiredEnvVars -Keys $IgnoredOrRetiredKeys

# 2. Nap .env an toan vao pham vi tien trinh (khong sua .env, khong in gia tri)
$envLoadResult = Import-DotEnvSecurely -Path $EnvFilePath -SkipKeys $IgnoredOrRetiredKeys

# 3. Kiem tra tien quyet cong cu (WEB_ONLY khong yeu cau ffmpeg/ffprobe cho Screen, nhung giu nguyen Narration FFmpeg)
$javaInfo = Test-Java25OrNewer
if (-not (Test-Path -LiteralPath $MvnwCmd -PathType Leaf)) {
    Fail-Startup "Khong tim thay Maven wrapper tai: $MvnwCmd"
}
$ffprobeCmd = $null
$ffmpegCmd = $null
$narrationFfmpegDisplay = '<chua phat hien trong PATH>'
$configuredNarrationFfmpeg = [System.Environment]::GetEnvironmentVariable('NOVEL_NARRATION_AUDIO_ENCODER_FFMPEG_PATH', 'Process')
if (-not [string]::IsNullOrWhiteSpace($configuredNarrationFfmpeg)) {
    $narrationFfmpegDisplay = "$configuredNarrationFfmpeg (tu .env)"
} else {
    $detectedFfmpeg = Get-Command ffmpeg -ErrorAction SilentlyContinue
    if ($null -ne $detectedFfmpeg) {
        $narrationFfmpegDisplay = "$($detectedFfmpeg.Source) (giu nguyen cho Narration)"
    }
}
if ($EmbeddedWorkerEnabled) {
    $ffprobeCmd = Get-Command ffprobe -ErrorAction SilentlyContinue
    if ($null -eq $ffprobeCmd) {
        Fail-Startup "Khong tim thay 'ffprobe' trong PATH. Can ffprobe cho che do -Integrated (hoac chay mac dinh WEB_ONLY)."
    }
    $ffmpegCmd = Get-Command ffmpeg -ErrorAction SilentlyContinue
    if ($null -eq $ffmpegCmd) {
        Fail-Startup "Khong tim thay 'ffmpeg' trong PATH. Can ffmpeg de ma hoa HLS trong che do -Integrated (hoac chay mac dinh WEB_ONLY)."
    }
}

# 4. Kiem tra cac khoa cau hinh bat buoc trong .env (khong in gia tri bi mat)
$missingKeys = New-Object System.Collections.Generic.List[string]
foreach ($req in @('DB_URL', 'DB_USERNAME', 'DB_PASSWORD', 'REMEMBER_ME_KEY', 'GOOGLE_CLIENT_ID', 'GOOGLE_CLIENT_SECRET')) {
    if ([string]::IsNullOrWhiteSpace([System.Environment]::GetEnvironmentVariable($req, 'Process'))) {
        $missingKeys.Add($req)
    }
}
$r2Pairs = @(
    @{ Label = 'R2_HLS_ENDPOINT / MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT'; Keys = @('MEDIA_STORAGE_R2_HLS_PUBLIC_ENDPOINT', 'R2_HLS_ENDPOINT') },
    @{ Label = 'R2_HLS_PUBLIC_BUCKET / MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET'; Keys = @('MEDIA_STORAGE_R2_HLS_PUBLIC_BUCKET', 'R2_HLS_PUBLIC_BUCKET') },
    @{ Label = 'R2_HLS_PUBLIC_ACCESS_KEY / MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID'; Keys = @('MEDIA_STORAGE_R2_HLS_PUBLIC_ACCESS_KEY_ID', 'R2_HLS_PUBLIC_ACCESS_KEY') },
    @{ Label = 'R2_HLS_PUBLIC_SECRET_KEY / MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY'; Keys = @('MEDIA_STORAGE_R2_HLS_PUBLIC_SECRET_ACCESS_KEY', 'R2_HLS_PUBLIC_SECRET_KEY') },
    @{ Label = 'R2_HLS_PRIVATE_BUCKET / MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET'; Keys = @('MEDIA_STORAGE_R2_HLS_PRIVATE_BUCKET', 'R2_HLS_PRIVATE_BUCKET') },
    @{ Label = 'R2_HLS_PRIVATE_ACCESS_KEY / MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID'; Keys = @('MEDIA_STORAGE_R2_HLS_PRIVATE_ACCESS_KEY_ID', 'R2_HLS_PRIVATE_ACCESS_KEY') },
    @{ Label = 'R2_HLS_PRIVATE_SECRET_KEY / MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY'; Keys = @('MEDIA_STORAGE_R2_HLS_PRIVATE_SECRET_ACCESS_KEY', 'R2_HLS_PRIVATE_SECRET_KEY') },
    @{ Label = 'R2_HLS_CDN_URL / MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL'; Keys = @('MEDIA_HLS_HYBRID_PUBLIC_CDN_BASE_URL', 'R2_HLS_CDN_URL') }
)
foreach ($pair in $r2Pairs) {
    if ([string]::IsNullOrWhiteSpace((Get-EnvAny -Names $pair.Keys))) {
        $missingKeys.Add($pair.Label)
    }
}
if ($missingKeys.Count -gt 0) {
    Fail-Startup ("Thieu cau hinh bat buoc trong .env: " + ($missingKeys -join '; '))
}

# 5. Kiem tra thu muc nguon Local-First E: (chi ap dung khi truyen -Integrated; WEB_ONLY khong can o E:)
$resolvedAllowedRoot = Normalize-DirectoryPath -Path $AllowedRootDir
if ($EmbeddedWorkerEnabled) {
    $rootDrive = [System.IO.Path]::GetPathRoot($resolvedAllowedRoot)
    $sourceDriveAvailable = (Test-Path -LiteralPath $rootDrive) -and (Test-Path -LiteralPath $resolvedAllowedRoot -PathType Container)
    if (-not $sourceDriveAvailable) {
        if ($AllowMissingSourceDrive) {
            Write-Warning "Che do -Integrated -AllowMissingSourceDrive: Thu muc nguon MP4 '$resolvedAllowedRoot' chua ket noi. Chi co the thu tai lai tu checkpoint cuc bo tren C:."
        } else {
            if (-not (Test-Path -LiteralPath $rootDrive)) {
                Fail-Startup "O dia nguon MP4 '$rootDrive' hien khong ton tai hoac da bi ngat ket noi (cho duong dan '$resolvedAllowedRoot'). Vui long ket noi o dia nguon, bo -Integrated (chay WEB_ONLY mac dinh), hoac dung -AllowMissingSourceDrive."
            }
            Fail-Startup "Khong tim thay thu muc nguon MP4 Local-First: '$resolvedAllowedRoot'. Vui long kiem tra tham so -AllowedRootDir, bo -Integrated (chay WEB_ONLY mac dinh), hoac dung -AllowMissingSourceDrive."
        }
    }
}

$remoteUploadOrigin = Get-EnvAny -Names @('MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL')
$remoteUploadSecret = Get-EnvAny -Names @('MEDIA_WORKER_UPLOAD_SIGNING_SECRET')
$remoteStorageRoot = Get-EnvAny -Names @('MEDIA_WORKER_STORAGE_ROOT_ID')
if (-not $EmbeddedWorkerEnabled) {
    if (-not [string]::IsNullOrWhiteSpace($remoteUploadOrigin) -and ($remoteUploadOrigin.TrimEnd('/') -match '/api/worker/uploads$')) {
        Write-Warning "MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL trong .env dang co duoi '/api/worker/uploads'. Chay '.\deploy\media-worker\setup-two-machine.ps1 -PrepareFiles' de chuan hoa ve origin goc."
    }
    if ([string]::IsNullOrWhiteSpace($remoteUploadOrigin) -or [string]::IsNullOrWhiteSpace($remoteUploadSecret) -or $remoteUploadSecret.Length -lt 32) {
        Write-Warning "Che do WEB_ONLY chua cau hinh du khoa ghep noi Worker tu xa (MEDIA_WORKER_UPLOAD_PUBLIC_BASE_URL / MEDIA_WORKER_UPLOAD_SIGNING_SECRET). Chay '.\deploy\media-worker\setup-two-machine.ps1 -PrepareFiles' de bat tai MP4 truc tiep toi Kali."
    }
}

# 6. Neu bat HLS Worker tich hop: kiem tra scratch/source-tmp tach biet va dung luong trong
$resolvedScratch = $null
$resolvedSourceTemp = $null
$scratchDriveRoot = $null
$scratchFreeGb = $null
if ($EmbeddedWorkerEnabled) {
    $resolvedScratch = Normalize-DirectoryPath -Path $ScratchRootDir
    $resolvedSourceTemp = Normalize-DirectoryPath -Path $SourceTempRootDir
    if (Test-PathsOverlap -PathA $resolvedScratch -PathB $resolvedSourceTemp) {
        Fail-Startup "Thu muc ScratchRootDir ('$resolvedScratch') va SourceTempRootDir ('$resolvedSourceTemp') phai tach biet hoan toan (khong duoc trung nhau hoac la thu muc con cua nhau)."
    }
    if (Test-PathsOverlap -PathA $resolvedScratch -PathB $resolvedAllowedRoot) {
        Fail-Startup "Thu muc ScratchRootDir ('$resolvedScratch') khong duoc nam chung hoac ben trong thu muc nguon MP4 ('$resolvedAllowedRoot')."
    }
    if (Test-PathsOverlap -PathA $resolvedSourceTemp -PathB $resolvedAllowedRoot) {
        Fail-Startup "Thu muc SourceTempRootDir ('$resolvedSourceTemp') khong duoc nam chung hoac ben trong thu muc nguon MP4 ('$resolvedAllowedRoot')."
    }

    $scratchDriveRoot = [System.IO.Path]::GetPathRoot($resolvedScratch)
    if (-not (Test-Path -LiteralPath $scratchDriveRoot)) {
        Fail-Startup "O dia chua thu muc scratch '$scratchDriveRoot' khong ton tai hoac da bi ngat ket noi."
    }
    $scratchDriveInfo = [System.IO.DriveInfo]::new($scratchDriveRoot)
    $scratchFreeGb = [math]::Round($scratchDriveInfo.AvailableFreeSpace / 1GB, 2)
    if ($scratchFreeGb -lt $MinFreeScratchGb) {
        Fail-Startup "Dung luong trong tren o '$scratchDriveRoot' khong du: con $scratchFreeGb GB, yeu cau toi thieu $MinFreeScratchGb GB de chay ma hoa HLS."
    }

    $sourceTempDriveRoot = [System.IO.Path]::GetPathRoot($resolvedSourceTemp)
    if (-not (Test-Path -LiteralPath $sourceTempDriveRoot)) {
        Fail-Startup "O dia chua thu muc source-tmp '$sourceTempDriveRoot' khong ton tai hoac da bi ngat ket noi."
    }
}

$LogRootDir = Join-Path (Split-Path -Parent $ScratchRootDir) 'logs'
$LogFilePath = Join-Path $LogRootDir 'kiemlai-web.log'

# 7. Ap dung cau hinh vai tro WEB (mac dinh WEB_ONLY; -Integrated -> LOCAL_DEV_INTEGRATED)
$runtimeRole = if ($EmbeddedWorkerEnabled) { 'LOCAL_DEV_INTEGRATED' } else { 'WEB_ONLY' }
$roleProfile = if ($EmbeddedWorkerEnabled) { 'local-dev-integrated' } else { 'web-only' }
$existingProfiles = [System.Environment]::GetEnvironmentVariable('SPRING_PROFILES_ACTIVE', 'Process')
$mergedProfiles = if ([string]::IsNullOrWhiteSpace($existingProfiles)) { $roleProfile } else { "$existingProfiles,$roleProfile" }

$webRoleOverrides = [ordered]@{
    'KIEMLAI_RUNTIME_ROLE'                             = $runtimeRole
    'SPRING_PROFILES_ACTIVE'                           = $mergedProfiles
    'SERVER_ADDRESS'                                   = '127.0.0.1'
    'PORT'                                             = "$Port"
    'SPRING_MAIN_WEB_APPLICATION_TYPE'                 = 'servlet'
    'SPRING_MAIN_KEEP_ALIVE'                           = 'false'
    'SPRING_FLYWAY_ENABLED'                            = 'true'
    'SPRING_DEVTOOLS_RESTART_ENABLED'                  = 'false'
    'SPRING_DEVTOOLS_LIVERELOAD_ENABLED'               = 'false'
    'LOGGING_FILE_NAME'                                = $LogFilePath
    'MEDIA_HLS_LOCAL_FIRST_ENABLED'                    = $(if ($EmbeddedWorkerEnabled) { 'true' } else { 'false' })
    'MEDIA_HLS_LOCAL_FIRST_ALLOWED_ROOT_DIR'           = $(if ($EmbeddedWorkerEnabled) { $resolvedAllowedRoot } else { '' })
    'MEDIA_HLS_LOCAL_FIRST_STAGED_REPLACEMENT_ENABLED' = 'true'
    'MEDIA_HLS_HYBRID_PLAYBACK_ENABLED'                = 'true'
    'MEDIA_HLS_HYBRID_STORAGE_ENABLED'                 = 'true'
    'MEDIA_WORKER_INTAKE_SUBMISSION_ENABLED'           = 'true'
    'MEDIA_WORKER_INTAKE_ENABLED'                      = $(if ($EmbeddedWorkerEnabled) { 'true' } else { 'false' })
}

if ($EmbeddedWorkerEnabled) {
    $webRoleOverrides['MEDIA_WORKER_STORAGE_ROOT_ID'] = 'primary-library'
    $webRoleOverrides['MEDIA_HLS_WORKER_ENABLED'] = 'true'
    $webRoleOverrides['MEDIA_HLS_WORKER_SCHEDULE_ENABLED'] = 'true'
    $webRoleOverrides['MEDIA_HLS_WORKER_MAX_CONCURRENT_JOBS'] = '1'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_ENABLED'] = 'true'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_MAX_CONCURRENT_ENCODES'] = '1'
    $webRoleOverrides['MEDIA_HLS_WORKER_SOURCE_LOCALITY_MODE'] = 'LOCAL_FIRST_ONLY'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_SCRATCH_ROOT_DIR'] = $resolvedScratch
    $webRoleOverrides['MEDIA_HLS_SOURCE_DOWNLOAD_TEMP_ROOT_DIR'] = $resolvedSourceTemp
    $webRoleOverrides['MEDIA_HLS_PACKAGING_FFMPEG_THREADS'] = '4'
    $webRoleOverrides['MEDIA_HLS_WORKER_MAX_ATTEMPT_DURATION'] = '120m'
    $webRoleOverrides['MEDIA_HLS_WORKER_EFFICIENT_MAX_ATTEMPT_DURATION'] = '480m'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_ENCODE_TIMEOUT'] = '60m'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_1_TIER'] = '300m'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_2_TIER'] = '360m'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_EFFICIENT_ENCODE_TIMEOUT_3_TIER'] = '420m'
}
else {
    $webRoleOverrides['MEDIA_WORKER_UPLOAD_ENABLED'] = 'false'
    $webRoleOverrides['MEDIA_HLS_WORKER_ENABLED'] = 'false'
    $webRoleOverrides['MEDIA_HLS_WORKER_SCHEDULE_ENABLED'] = 'false'
    $webRoleOverrides['MEDIA_HLS_PACKAGING_ENABLED'] = 'false'
}

foreach ($kv in $webRoleOverrides.GetEnumerator()) {
    [System.Environment]::SetEnvironmentVariable($kv.Key, $kv.Value, 'Process')
}

# 8. Kiem tra tien trinh trung lap va do moi cua build
Ensure-NoDuplicateProcess -TargetPort $Port -CheckWorker $EmbeddedWorkerEnabled
$freshness = Test-BuildFreshness

Write-Host ""
$roleLabel = if ($EmbeddedWorkerEnabled) { 'WEB + HLS WORKER TICH HOP (-Integrated, 1 JVM)' } else { 'WEB ONLY (mac dinh — Dedicated Kali Worker)' }
Write-Host "=== TOM TAT CAU HINH KHOI DONG $roleLabel (DA AN BI MAT) ===" -ForegroundColor Green
Write-Host "  Che do             : $(if ($PreflightOnly) { 'PREFLIGHT ONLY (khong khoi dong server)' } else { 'CHAY THUC TE' })"
Write-Host "  Process Role       : $ProcessRole"
Write-Host "  Java               : JDK $($javaInfo.Major) ($($javaInfo.Executable))"
if ($EmbeddedWorkerEnabled) {
    Write-Host "  FFprobe            : $($ffprobeCmd.Source)"
    Write-Host "  FFmpeg             : $($ffmpegCmd.Source)"
    Write-Host "  Dung luong trong   : $scratchDriveRoot con $scratchFreeGb GB (nguong toi thieu: $MinFreeScratchGb GB)"
} else {
    $uploadStatusText = if (-not [string]::IsNullOrWhiteSpace($remoteUploadOrigin) -and -not [string]::IsNullOrWhiteSpace($remoteUploadSecret) -and $remoteUploadSecret.Length -ge 32) {
        "SAN SANG (origin=$remoteUploadOrigin, root=$(if ($remoteStorageRoot) { $remoteStorageRoot } else { 'primary-library' }))"
    } else {
        "CHUA GHEP NOI (chay .\deploy\media-worker\setup-two-machine.ps1 -PrepareFiles)"
    }
    Write-Host "  Screen HLS Worker  : TAT tren Web (ma hoa chay tren Dedicated Worker; dung -Integrated neu can chay cuc bo)"
    Write-Host "  Remote MP4 Upload  : $uploadStatusText"
    Write-Host "  Narration FFmpeg   : $narrationFfmpegDisplay"
}
Write-Host "  Log file (xoay vong): $LogFilePath (20MB x 7, toi da 150MB)"
Write-Host "  JVM bo nho         : -Xms256m -Xmx1024m -XX:+UseCompactObjectHeaders (chi ap dung cho Spring Boot, da go JAVA_TOOL_OPTIONS)"
Write-Host "  CSDL (rut gon)     : $(Get-SanitizedJdbcDisplay -RawUrl $env:DB_URL)"
Write-Host "  .env da nap        : $($envLoadResult.LoadedCount) khoa hop le | bo qua $($envLoadResult.SkippedKeys.Count) khoa cu/xung dot"
if ($clearedInherited.Count -gt 0 -or $envLoadResult.SkippedKeys.Count -gt 0) {
    $allNeutralized = @($clearedInherited + $envLoadResult.SkippedKeys | Sort-Object -Unique)
    Write-Host "  Co cu da vo hieu   : $($allNeutralized -join ', ')"
}
else {
    Write-Host "  Co cu da vo hieu   : khong phat hien"
}
foreach ($kv in $webRoleOverrides.GetEnumerator()) {
    Write-Host ("  {0,-54} = {1}" -f $kv.Key, $kv.Value)
}
Write-Host "  Trang thai build   : Classes=$(if ($freshness.ClassesFresh) { 'MOI' } else { 'CAN BIEN DICH' }) | Classpath=$(if ($freshness.ClasspathFresh) { 'MOI' } else { 'CAN CAP NHAT' })"
if ($freshness.Reasons.Count -gt 0) {
    Write-Host "  Ly do cap nhat     : $($freshness.Reasons -join '; ')"
}
Write-Host "==================================================================================" -ForegroundColor Green

if ($PreflightOnly) {
    Write-Info "PREFLIGHT WEB ($roleLabel) DAT YEU CAU. Khong bien dich, khong tao thu muc, khong ket noi dich vu tu xa, khong khoi dong Spring Boot."
    exit 0
}

# 9. Tao thu muc log & scratch/source-tmp chi khi khoi dong thuc te
New-Item -ItemType Directory -Path $LogRootDir -Force | Out-Null
if ($EmbeddedWorkerEnabled) {
    New-Item -ItemType Directory -Path $resolvedScratch -Force | Out-Null
    New-Item -ItemType Directory -Path $resolvedSourceTemp -Force | Out-Null
}

# 10. Bien dich/cap nhat classpath chi khi can (khong bao gio chay mvn clean)
if (-not (Test-Path -LiteralPath $TargetDir -PathType Container)) {
    New-Item -ItemType Directory -Path $TargetDir -Force | Out-Null
}
if ($ForceCompile -or $freshness.NeedsCompile) {
    Write-Info "Dang bien dich ma nguon (Maven wrapper, -DskipTests compile, khong clean)..."
    $env:MAVEN_OPTS = '-Xms128m -Xmx512m'
    & $MvnwCmd -DskipTests compile
    if ($LASTEXITCODE -ne 0) {
        Fail-Startup "Bien dich Maven that bai (ma thoat: $LASTEXITCODE)."
    }
    [System.IO.File]::WriteAllText($CompileStampFile, [DateTime]::UtcNow.ToString('o'), $Utf8NoBom)
}
else {
    Write-Info "Su dung target/classes da cap nhat (bo qua bien dich lai)."
}

if ($ForceCompile -or $freshness.NeedsClasspath) {
    Write-Info "Dang tao cache classpath runtime..."
    $env:MAVEN_OPTS = '-Xms128m -Xmx512m'
    & $MvnwCmd -q dependency:build-classpath "-Dmdep.outputFile=$ClasspathFile" -DincludeScope=runtime
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $ClasspathFile -PathType Leaf)) {
        Fail-Startup "Khong tao duoc classpath runtime (ma thoat: $LASTEXITCODE)."
    }
}

# 11. Tao Java @argfile bang UTF-8 khong BOM (tuong thich PS 5.1 & PS 7, ho tro khoang trang)
Write-JavaClasspathArgFile -ArgFilePath $ArgFile -ClassesPath $ClassesDir -ClasspathCachePath $ClasspathFile

if ($EmbeddedWorkerEnabled) {
    Write-Info "Dang khoi dong KiemLai Web + HLS Worker tich hop (-Integrated) tai http://127.0.0.1:$Port (LOCAL_FIRST_ONLY, threads=4)..."
}
else {
    Write-Info "Dang khoi dong KiemLai Web (WEB_ONLY mac dinh, Narration FFmpeg giu nguyen) tai http://127.0.0.1:$Port ..."
}
& $javaInfo.Executable `
    '-Xms256m' `
    '-Xmx1024m' `
    '-XX:+UseCompactObjectHeaders' `
    '-Dfile.encoding=UTF-8' `
    '-Dspring.devtools.restart.enabled=false' `
    '-Dspring.devtools.livereload.enabled=false' `
    "-Dkiemlai.process.role=$ProcessRole" `
    "@$ArgFile" `
    'com.universe.KiemLaiApplication'
exit $LASTEXITCODE
