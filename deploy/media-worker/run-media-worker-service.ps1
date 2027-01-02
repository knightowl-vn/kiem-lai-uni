<#
.SYNOPSIS
    WinSW service launcher for Kiếm Lai Dedicated Media Worker.

.DESCRIPTION
    Explicitly loads key=value settings from an ACL-restricted `media-worker.env` file
    into the process environment (WinSW XML does not natively parse arbitrary `.env` files),
    validates critical Worker invariants (Java 25+, FFmpeg/FFprobe, Flyway disabled,
    signing secret >= 32 chars when upload is enabled), and executes the packaged JAR
    without ever printing secret values to stdout or logs.

.PARAMETER EnvFilePath
    Path to the ACL-restricted media-worker.env file.

.PARAMETER JarPath
    Path to the packaged KiemLai Spring Boot JAR.

.PARAMETER JavaExecutable
    Optional path to java.exe (defaults to $env:JAVA_HOME\bin\java.exe or PATH).

.PARAMETER DryRun
    Validates env loading, Java/FFmpeg/FFprobe resolution, and prints the sanitized
    launch command without starting the JVM.
#>
[CmdletBinding()]
param(
    [string]$EnvFilePath = (Join-Path $PSScriptRoot 'media-worker.env'),
    [string]$JarPath = (Join-Path $PSScriptRoot 'app\kiemlai-media-worker.jar'),
    [string]$JavaExecutable = '',
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

if (-not (Test-Path -LiteralPath $EnvFilePath -PathType Leaf)) {
    Write-Error "[WORKER-SVC] Missing env file: $EnvFilePath"
    exit 1
}

$loadedCount = 0
foreach ($rawLine in [System.IO.File]::ReadAllLines($EnvFilePath, [System.Text.Encoding]::UTF8)) {
    $line = $rawLine.Trim()
    if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith('#')) {
        continue
    }
    if ($line.StartsWith('export ')) {
        $line = $line.Substring(7).Trim()
    }
    $eqIdx = $line.IndexOf('=')
    if ($eqIdx -lt 1) {
        continue
    }
    $key = $line.Substring(0, $eqIdx).Trim()
    $val = $line.Substring($eqIdx + 1).Trim()
    if (($val.StartsWith('"') -and $val.EndsWith('"') -and $val.Length -ge 2) -or
        ($val.StartsWith("'") -and $val.EndsWith("'") -and $val.Length -ge 2)) {
        $val = $val.Substring(1, $val.Length - 2)
    }
    [System.Environment]::SetEnvironmentVariable($key, $val, 'Process')
    $loadedCount++
}

# Enforce mandatory non-negotiable dedicated Worker role invariants
[System.Environment]::SetEnvironmentVariable('KIEMLAI_RUNTIME_ROLE', 'MEDIA_WORKER', 'Process')
[System.Environment]::SetEnvironmentVariable('SPRING_FLYWAY_ENABLED', 'false', 'Process')
[System.Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS', $null, 'Process')

$activeProfiles = [System.Environment]::GetEnvironmentVariable('SPRING_PROFILES_ACTIVE', 'Process')
if ([string]::IsNullOrWhiteSpace($activeProfiles)) {
    [System.Environment]::SetEnvironmentVariable('SPRING_PROFILES_ACTIVE', 'media-worker', 'Process')
} elseif ($activeProfiles -notmatch '(^|,)media-worker(,|$)') {
    [System.Environment]::SetEnvironmentVariable('SPRING_PROFILES_ACTIVE', "$activeProfiles,media-worker", 'Process')
}

$uploadEnabled = [System.Environment]::GetEnvironmentVariable('MEDIA_WORKER_UPLOAD_ENABLED', 'Process')
if ($uploadEnabled -eq 'true') {
    $secret = [System.Environment]::GetEnvironmentVariable('MEDIA_WORKER_UPLOAD_SIGNING_SECRET', 'Process')
    if ([string]::IsNullOrWhiteSpace($secret) -or $secret.Length -lt 32) {
        Write-Error "[WORKER-SVC] MEDIA_WORKER_UPLOAD_SIGNING_SECRET must be set (>= 32 chars) when MEDIA_WORKER_UPLOAD_ENABLED=true."
        exit 1
    }
}

if ([string]::IsNullOrWhiteSpace($JavaExecutable)) {
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $JavaExecutable = $candidate
        }
    }
    if ([string]::IsNullOrWhiteSpace($JavaExecutable) -and (Test-Path -LiteralPath 'C:\KiemLai-Tools\jdk-25\bin\java.exe' -PathType Leaf)) {
        $JavaExecutable = 'C:\KiemLai-Tools\jdk-25\bin\java.exe'
    }
    if ([string]::IsNullOrWhiteSpace($JavaExecutable)) {
        $javaCmd = Get-Command java -ErrorAction SilentlyContinue
        if ($null -eq $javaCmd) {
            Write-Error "[WORKER-SVC] Could not find java.exe in JAVA_HOME, C:\KiemLai-Tools\jdk-25, or PATH."
            exit 1
        }
        $JavaExecutable = $javaCmd.Source
    }
}

$prevPref = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$javaVerOut = (& $JavaExecutable -version 2>&1) -join "`n"
$ErrorActionPreference = $prevPref
if ($javaVerOut -notmatch 'version\s+"(\d+)' -or [int]$matches[1] -lt 25) {
    Write-Error "[WORKER-SVC] Java 25 LTS or newer is required; found: $JavaExecutable"
    exit 1
}

$ffmpegCmd = Get-Command ffmpeg -ErrorAction SilentlyContinue
$ffprobeCmd = Get-Command ffprobe -ErrorAction SilentlyContinue
if ($null -eq $ffmpegCmd -or $null -eq $ffprobeCmd) {
    Write-Error "[WORKER-SVC] Both ffmpeg and ffprobe must be available in PATH for MEDIA_WORKER."
    exit 1
}

$bindAddr = [System.Environment]::GetEnvironmentVariable('WORKER_SERVER_ADDRESS', 'Process')
if ([string]::IsNullOrWhiteSpace($bindAddr)) { $bindAddr = [System.Environment]::GetEnvironmentVariable('SERVER_ADDRESS', 'Process') }
if ([string]::IsNullOrWhiteSpace($bindAddr)) { $bindAddr = '127.0.0.1' }
$bindPort = [System.Environment]::GetEnvironmentVariable('WORKER_SERVER_PORT', 'Process')
if ([string]::IsNullOrWhiteSpace($bindPort)) { $bindPort = [System.Environment]::GetEnvironmentVariable('PORT', 'Process') }
if ([string]::IsNullOrWhiteSpace($bindPort)) { $bindPort = '8091' }

$jvmArgs = @(
    '-Xms256m',
    '-Xmx1024m',
    '-XX:+UseCompactObjectHeaders',
    '-Dfile.encoding=UTF-8',
    '-Dspring.devtools.restart.enabled=false',
    '-Dspring.devtools.livereload.enabled=false',
    '-Dkiemlai.runtime.role=MEDIA_WORKER',
    '-Dspring.flyway.enabled=false',
    "-Dserver.address=$bindAddr",
    "-Dserver.port=$bindPort",
    '-jar',
    $JarPath
)

Write-Host "[WORKER-SVC] Loaded $loadedCount env entries (secrets redacted)."
Write-Host "[WORKER-SVC] Role=MEDIA_WORKER | Profiles=$($env:SPRING_PROFILES_ACTIVE) | Bind=${bindAddr}:${bindPort} | Flyway=false"
Write-Host "[WORKER-SVC] Java=$JavaExecutable | FFmpeg=$($ffmpegCmd.Source) | FFprobe=$($ffprobeCmd.Source)"

if ($DryRun) {
    Write-Host "[WORKER-SVC] DryRun OK. Launch target: $JarPath"
    exit 0
}

if (-not (Test-Path -LiteralPath $JarPath -PathType Leaf)) {
    Write-Error "[WORKER-SVC] Packaged JAR not found at: $JarPath"
    exit 1
}

& $JavaExecutable @jvmArgs
exit $LASTEXITCODE
