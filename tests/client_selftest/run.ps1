#Requires -Version 5.1
<#
.SYNOPSIS
    Hidden-window client self-test for AGOP-Chest-Tracker-Extra (Minecraft 1.21.1 / Fabric).

.DESCRIPTION
    Proves, with THIS-RUN-ONLY evidence, that a freshly built jar is loaded by the
    real Minecraft client, completes the Servux handshake, scans containers and
    writes ChestTracker memory (NBT).

    Evidence rules enforced by this script (the old version accepted stale logs):
      1. The running test client is stopped; the build jar is copied into
         <test-client>\mods and every old AGOP/FK jar is moved to mods-disabled\.
         The jar's fabric.mod.json version is cross-checked against build.ps1 and
         against the jar file name.
      2. <test-client>\logs\latest.log is moved to logs\selftest-archive\ and the
         run start time is recorded BEFORE the client is launched. Only a log
         file created after that moment is read (last write time is verified).
      3. Required assertions are taken from this run log only:
           a) the client mod list contains "- fkchestchecker <built version>";
           b) a "[CTE] Servux" handshake-success line exists;
           c) a scan-completion chat line exists (full-width colon variant);
           d) the scan result reports a container count greater than zero.
      4. On failure the exact missing assertion is printed together with the
         decoded tail of this run log; the exit code is non-zero.
      5. A fresh ChestTracker *.nbt file written during this run is decompressed
         and checked for the fixture tokens (overworld/netherite_block/smooth_stone).

    The window is started hidden, moved off-screen and never activated; chat
    commands are injected with PostMessage (no real keyboard/mouse focus steal).

    Client log encoding: launch.bat passes -Dfile.encoding=COMPAT, so the log is
    GBK/cp936 on a Chinese Windows. This script decodes strict UTF-8 first and
    falls back to cp936, so both UTF-8 and GBK logs are supported.

    Files are written/diffed as plain ASCII; required Chinese log literals are
    expressed as \uXXXX regex escapes so that Windows PowerShell 5.1 (which reads
    BOM-less files with the ANSI code page) cannot mis-decode this script.

.PARAMETER ClientDir
    Test client directory (contains launch.bat, mods\, logs\). Fixed environment
    path by default; override for another instance.

.PARAMETER ServerDir
    Test server directory (contains rcon.py, start-server.ps1, world\). Fixed
    environment path by default.

.PARAMETER BuildDir
    Directory holding the freshly built jar. Defaults to <project>\build.

.PARAMETER JarPath
    Explicit jar to install/validate. Default: newest (or build.ps1-version
    matching) build\agop-chest-tracker-extra-*.jar.

.PARAMETER PlayerName
    Offline-mode player name the test client joins with (default uranium_hydrogen).

.PARAMETER TimeoutSeconds
    Timeout for window/join phases (default 240 s; 264-mod client start is slow).

.PARAMETER ScanTimeoutSeconds
    Timeout for the scan log assertions after the scan command is sent (default 180 s).

.PARAMETER StartServer
    Start test-server\start-server.ps1 hidden if RCON is not reachable.

.PARAMETER KeepClient
    Leave the hidden test client running after the test (default: stop it).

.PARAMETER DryRun
    Static validation only: checks paths, jar/version consistency, installed mods,
    server/RCON status and prints the assertion contract. No client/server launch,
    no files changed.

.PARAMETER InstallOnly
    Stop a stale test client if needed, install/verify the fresh jar into mods and
    exit. Does not launch the client.

.PARAMETER KickExisting
    The script never disconnects another session by default: if the test player
    name is already online it aborts (exit code 2). Pass this switch only when
    that session is a ghost left behind by an earlier failed run.

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -DryRun

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1

.NOTES
    Exit codes: 0 PASS; 1 static/env/setup error; 2 test server unavailable;
    3 client window not found; 4 client did not join the server; 5 required
    this-run log assertions missing; 6 no fresh ChestTracker NBT written;
    7 NBT content assertion failed.

    Requirements: Windows (PowerShell 5.1+), Python 3.9+ (RCON helper + NBT check),
    Java 22 test client/server, a GUI desktop session. This cannot run in a purely
    headless CI container: see docs/headless-testing.md.
#>
[CmdletBinding()]
param(
    [string]$ClientDir = 'C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\agop-container-index\build\test-client',
    [string]$ServerDir = 'C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\agop-container-index\test-server',
    [string]$BuildDir = '',
    [string]$JarPath = '',
    [string]$PlayerName = 'uranium_hydrogen',
    [int]$TimeoutSeconds = 240,
    [int]$ScanTimeoutSeconds = 180,
    [switch]$StartServer,
    [switch]$KeepClient,
    [switch]$DryRun,
    [switch]$InstallOnly,
    [switch]$KickExisting
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# Global state
# ---------------------------------------------------------------------------
$script:ExitCode = 0
$script:FailureMessage = $null
$script:ProjectRoot = $null
$script:BuildDir = $BuildDir
# NOTE: do not null $script:ClientDir / $script:ServerDir here -- those names are
# the parameter variables themselves; Initialize-Paths resolves them in place.
$script:ModsDir = $null
$script:LogsDir = $null
$script:LogPath = $null
$script:LaunchBat = $null
$script:PythonExe = $null
$script:JarInfo = $null
$script:BuildScriptVersionValue = $null
$script:InstallInfo = $null
$script:RunStartUtc = $null
$script:RunStartLocal = $null
$script:ArchivedLogPath = $null
$script:LaunchProcess = $null
$script:ClientProcess = $null
$script:ClientHwnd = [IntPtr]::Zero
$script:ClientLaunchUtc = $null
$script:ClientLaunchAttempted = $false
$script:LockPath = $null
$script:LockHeld = $false
$script:KeepClientFlag = [bool]$KeepClient

# Required this-run log assertions. The Chinese literals are \uXXXX regex
# escapes on purpose (see .NOTES) -- do NOT replace them with literal text.
$script:ReHandshake = '\[CTE\] Servux \u63E1\u624B\u6210\u529F'
$script:ReScanFullWidth = '\[CTE\] \u626B\u63CF\u5B8C\u6210\uFF1A'
$script:ReScanLogCount = '\[CTE\] \u626B\u63CF\u5B8C\u6210:\s*\u5BB9\u5668\s*(\d+)'
$script:ReScanChatCount = '\u626B\u63CF\u5B8C\u6210\uFF1A(?:\u00A7.)?\s*(\d+)'
$script:ReClientConnecting = '\[.*?\] \[Render thread/INFO\]: Connecting to (?:localhost|127\.0\.0\.1), 25565'
$script:ReFatalHandshake = '\[CTE\] Servux \u76F4\u8FDE\u63E1\u624B\u8D85\u65F6'
$script:ReFatalBank = '\[CTE\] ChestTracker \u8BB0\u5FC6\u5E93\u5C1A\u672A\u52A0\u8F7D'
$script:ReFatalRegister = '\[CTE\] \u6CE8\u518C Servux payload \u7C7B\u578B\u5931\u8D25'
$script:ReLoadedVersion = ''

# ---------------------------------------------------------------------------
# Output helpers
# ---------------------------------------------------------------------------
function Write-Step([string]$Message) {
    Write-Host ''
    Write-Host ('== ' + $Message) -ForegroundColor Cyan
}

function Write-Info([string]$Message) {
    Write-Host ('   ' + $Message)
}

function Write-Ok([string]$Message) {
    Write-Host ('   [ok] ' + $Message) -ForegroundColor Green
}

function Write-Warn([string]$Message) {
    Write-Host ('   [warn] ' + $Message) -ForegroundColor Yellow
}

function Fail([int]$Code, [string]$Message) {
    $script:ExitCode = $Code
    $script:FailureMessage = $Message
    throw $Message
}

# ---------------------------------------------------------------------------
# Generic helpers
# ---------------------------------------------------------------------------
function Get-FileSha256([string]$Path) {
    $hash = Get-FileHash -LiteralPath $Path -Algorithm SHA256
    return $hash.Hash.ToLowerInvariant()
}

function Get-BuildScriptVersion {
    if (-not $script:ProjectRoot) { return $null }
    $path = Join-Path $script:ProjectRoot 'build.ps1'
    if (-not (Test-Path -LiteralPath $path)) { return $null }
    foreach ($line in @(Get-Content -LiteralPath $path -ErrorAction Stop)) {
        $m = [regex]::Match($line, "ModVersion\s*=\s*'([^']+)'")
        if ($m.Success) { return $m.Groups[1].Value }
    }
    return $null
}

function ConvertFrom-LogBytes([byte[]]$Bytes) {
    $utf8 = New-Object System.Text.UTF8Encoding($false, $true)
    try {
        $text = $utf8.GetString($Bytes)
        return [pscustomobject]@{ Text = $text; Encoding = 'utf-8' }
    } catch {
        # Strict UTF-8 failed -> GBK/cp936 (launch.bat sets -Dfile.encoding=COMPAT).
    }
    try {
        [void][System.Text.Encoding]::GetEncoding(936)
    } catch {
        try {
            [System.Text.Encoding]::RegisterProvider([System.Text.CodePagesEncodingProvider]::Instance)
        } catch {
        }
    }
    $gbk = [System.Text.Encoding]::GetEncoding(936)
    return [pscustomobject]@{ Text = $gbk.GetString($Bytes); Encoding = 'gbk/cp936' }
}

function Read-LogSnapshot {
    if (-not (Test-Path -LiteralPath $script:LogPath)) { return $null }
    $bytes = $null
    for ($i = 0; $i -lt 20; $i++) {
        try {
            $fs = New-Object System.IO.FileStream($script:LogPath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
            try {
                $ms = New-Object System.IO.MemoryStream
                $fs.CopyTo($ms)
                $bytes = $ms.ToArray()
            } finally {
                $fs.Close()
            }
            break
        } catch {
            Start-Sleep -Milliseconds 250
        }
    }
    if ($null -eq $bytes) { return $null }
    $decoded = ConvertFrom-LogBytes $bytes
    return [pscustomobject]@{ Text = $decoded.Text; Encoding = $decoded.Encoding; Bytes = $bytes.Length }
}

function Get-TextLines([string]$Text) {
    return @($Text -split "\r?\n")
}

function Show-TextTail([string]$Path, [int]$Lines) {
    if (-not (Test-Path -LiteralPath $Path)) {
        Write-Info ('(no file: ' + $Path + ')')
        return
    }
    try {
        $bytes = [System.IO.File]::ReadAllBytes($Path)
        $decoded = ConvertFrom-LogBytes $bytes
        $allLines = Get-TextLines $decoded.Text
        $start = 0
        if ($allLines.Count -gt $Lines) { $start = $allLines.Count - $Lines }
        for ($i = $start; $i -lt $allLines.Count; $i++) {
            Write-Host ('   | ' + $allLines[$i])
        }
    } catch {
        Write-Info ('(cannot read ' + $Path + ': ' + $_.Exception.Message + ')')
    }
}

function Show-LogTail {
    Write-Host ''
    Write-Host ('--- this-run client log tail (' + $script:LogPath + ') ---') -ForegroundColor Yellow
    if (-not $script:RunStartUtc) {
        Write-Info '(client was not launched in this run, no this-run log)'
        return
    }
    $snap = Read-LogSnapshot
    if ($null -eq $snap) {
        Write-Info '(this-run latest.log is missing or unreadable)'
        return
    }
    Write-Info ('log size=' + $snap.Bytes + ' bytes, decoded as ' + $snap.Encoding)
    $allLines = Get-TextLines $snap.Text
    $start = 0
    if ($allLines.Count -gt 80) { $start = $allLines.Count - 80 }
    for ($i = $start; $i -lt $allLines.Count; $i++) {
        Write-Host ('   | ' + $allLines[$i])
    }
}

function Assert-LogIsThisRun {
    if (-not (Test-Path -LiteralPath $script:LogPath)) {
        Fail 5 ('client did not create this-run log: ' + $script:LogPath)
    }
    $info = Get-Item -LiteralPath $script:LogPath
    if ($info.LastWriteTimeUtc -lt $script:RunStartUtc.AddSeconds(-2)) {
        Fail 5 ('client log is STALE (last write ' + $info.LastWriteTimeUtc.ToString('u') + ' is before run start ' + $script:RunStartUtc.ToString('u') + '); old-log evidence is not accepted')
    }
}

# ---------------------------------------------------------------------------
# Jar helpers
# ---------------------------------------------------------------------------
function Get-JarModInfo([string]$Path) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    $zip = [System.IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $entry = $zip.GetEntry('fabric.mod.json')
        if ($null -eq $entry) { throw ('jar has no fabric.mod.json: ' + $Path) }
        $stream = $entry.Open()
        try {
            $reader = New-Object System.IO.StreamReader($stream)
            try {
                $text = $reader.ReadToEnd()
            } finally {
                $reader.Dispose()
            }
        } finally {
            $stream.Dispose()
        }
    } finally {
        $zip.Dispose()
    }
    $json = $null
    try {
        $json = $text | ConvertFrom-Json
    } catch {
        throw ('invalid fabric.mod.json in ' + $Path + ': ' + $_.Exception.Message)
    }
    if ($null -eq $json.id -or $null -eq $json.version) {
        throw ('fabric.mod.json in ' + $Path + ' has no id/version')
    }
    return [pscustomobject]@{
        Id            = [string]$json.id
        Version       = [string]$json.version
        Name          = [string]$json.name
        SchemaVersion = [string]$json.schemaVersion
    }
}

function Get-InstalledJarInventory {
    $result = @()
    if (-not (Test-Path -LiteralPath $script:ModsDir)) { return $result }
    $files = @(Get-ChildItem -LiteralPath $script:ModsDir -File -Filter '*.jar' -ErrorAction SilentlyContinue)
    foreach ($file in $files) {
        if ($file.Name -notmatch '^(agop-chest-tracker-extra|fk-chest-checker)-.*\.jar$') { continue }
        $version = '?'
        $modId = '?'
        try {
            $info = Get-JarModInfo $file.FullName
            $version = $info.Version
            $modId = $info.Id
        } catch {
            $version = '<unreadable>'
        }
        $result += [pscustomobject]@{ Name = $file.Name; Version = $version; Id = $modId; Path = $file.FullName }
    }
    return $result
}

# ---------------------------------------------------------------------------
# Environment / paths
# ---------------------------------------------------------------------------
function Initialize-Paths {
    if (-not $PSScriptRoot) {
        Fail 1 'run this script with "powershell -File"; $PSScriptRoot is empty'
    }
    $script:ProjectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path

    $script:ClientDir = (Resolve-Path -LiteralPath $ClientDir).Path
    $script:ServerDir = (Resolve-Path -LiteralPath $ServerDir).Path
    $script:ModsDir = Join-Path $script:ClientDir 'mods'
    $script:LogsDir = Join-Path $script:ClientDir 'logs'
    $script:LogPath = Join-Path $script:LogsDir 'latest.log'
    $script:LaunchBat = Join-Path $script:ClientDir 'launch.bat'
    if (-not $script:BuildDir) { $script:BuildDir = Join-Path $script:ProjectRoot 'build' }

    $python = Get-Command python -ErrorAction SilentlyContinue
    if ($null -eq $python) { $python = Get-Command python3 -ErrorAction SilentlyContinue }
    if ($null -ne $python) {
        if ($python.Path) {
            $script:PythonExe = $python.Path
        } elseif ($python.Source) {
            $script:PythonExe = $python.Source
        } else {
            $script:PythonExe = $python.Name
        }
    }
}

function Assert-InstallEnvironment {
    if (-not (Test-Path -LiteralPath $script:ClientDir)) {
        Fail 1 ('test client directory not found: ' + $ClientDir + ' (override with -ClientDir)')
    }
    if (-not (Test-Path -LiteralPath $script:ModsDir)) {
        Fail 1 ('test client mods directory not found: ' + $script:ModsDir)
    }
}

function Assert-RunEnvironment {
    Assert-InstallEnvironment
    if (-not (Test-Path -LiteralPath $script:LaunchBat)) {
        Fail 1 ('test client launcher not found: ' + $script:LaunchBat)
    }
    if (-not (Test-Path -LiteralPath $script:ServerDir)) {
        Fail 1 ('test server directory not found: ' + $ServerDir + ' (override with -ServerDir)')
    }
    $rconPy = Join-Path $script:ServerDir 'rcon.py'
    if (-not (Test-Path -LiteralPath $rconPy)) {
        Fail 1 ('test server RCON helper not found: ' + $rconPy)
    }
    if ($null -eq $script:PythonExe) {
        Fail 1 'Python 3.9+ is required (rcon.py helper + NBT check); python was not found on PATH'
    }
}

# ---------------------------------------------------------------------------
# Build jar resolution + validation
# ---------------------------------------------------------------------------
function Resolve-BuildJar {
    Write-Step 'resolving freshly built jar'
    $script:BuildScriptVersionValue = Get-BuildScriptVersion
    if ($script:BuildScriptVersionValue) {
        Write-Info ('build.ps1 declares ModVersion = ' + $script:BuildScriptVersionValue)
    } else {
        Write-Warn 'build.ps1 version could not be parsed; version cross-check relies on jar name only'
    }

    $jarFile = $null
    if ($JarPath) {
        if (-not (Test-Path -LiteralPath $JarPath)) {
            Fail 1 ('-JarPath not found: ' + $JarPath)
        }
        $jarFile = Get-Item -LiteralPath $JarPath
    } else {
        if (-not (Test-Path -LiteralPath $script:BuildDir)) {
            Fail 1 ('build directory not found: ' + $script:BuildDir + '; run build.ps1 first')
        }
        $candidates = @(Get-ChildItem -LiteralPath $script:BuildDir -File -Filter 'agop-chest-tracker-extra-*.jar' -ErrorAction SilentlyContinue | Sort-Object LastWriteTimeUtc -Descending)
        if ($candidates.Count -eq 0) {
            Fail 1 ('no agop-chest-tracker-extra-*.jar in ' + $script:BuildDir + '; run: powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1')
        }
        $jarFile = $candidates[0]
        if ($script:BuildScriptVersionValue) {
            $expectedName = 'agop-chest-tracker-extra-' + $script:BuildScriptVersionValue + '.jar'
            $versionMatch = $null
            foreach ($candidate in $candidates) {
                if ($candidate.Name -eq $expectedName) { $versionMatch = $candidate; break }
            }
            if ($null -eq $versionMatch) {
                Fail 1 ('build.ps1 declares version ' + $script:BuildScriptVersionValue + ' but ' + $expectedName + ' is missing from ' + $script:BuildDir + '; rebuild with build.ps1')
            }
            $jarFile = $versionMatch
        }
    }

    if ($jarFile.Extension -ne '.jar') {
        Fail 1 ('not a .jar file: ' + $jarFile.FullName)
    }
    $nameMatch = [regex]::Match($jarFile.Name, '^agop-chest-tracker-extra-(.+)\.jar$')
    if (-not $nameMatch.Success) {
        Fail 1 ('unexpected jar file name (expected agop-chest-tracker-extra-<version>.jar): ' + $jarFile.Name)
    }
    $nameVersion = $nameMatch.Groups[1].Value

    $modInfo = $null
    try {
        $modInfo = Get-JarModInfo $jarFile.FullName
    } catch {
        Fail 1 ('cannot read built jar: ' + $_.Exception.Message)
    }
    if ($modInfo.Id -ne 'fkchestchecker') {
        Fail 1 ('built jar mod id is "' + $modInfo.Id + '", expected "fkchestchecker"')
    }
    if ($modInfo.Version -ne $nameVersion) {
        Fail 1 ('fabric.mod.json version (' + $modInfo.Version + ') differs from jar file name version (' + $nameVersion + ')')
    }
    if ($script:BuildScriptVersionValue -and $script:BuildScriptVersionValue -ne $modInfo.Version) {
        Fail 1 ('fabric.mod.json version (' + $modInfo.Version + ') differs from build.ps1 ModVersion (' + $script:BuildScriptVersionValue + '); rebuild with build.ps1')
    }

    $buildScript = Join-Path $script:ProjectRoot 'build.ps1'
    if (Test-Path -LiteralPath $buildScript) {
        $buildScriptItem = Get-Item -LiteralPath $buildScript
        if ($jarFile.LastWriteTimeUtc -lt $buildScriptItem.LastWriteTimeUtc.AddSeconds(-1)) {
            Write-Warn ('jar is older than build.ps1 (jar ' + $jarFile.LastWriteTimeUtc.ToString('u') + ', build.ps1 ' + $buildScriptItem.LastWriteTimeUtc.ToString('u') + '); rebuild before trusting this jar')
        }
    }

    $script:JarInfo = [pscustomobject]@{
        FullPath          = $jarFile.FullName
        Name              = $jarFile.Name
        SizeBytes         = $jarFile.Length
        Sha256            = Get-FileSha256 $jarFile.FullName
        Version           = $modInfo.Version
        ModId             = $modInfo.Id
        LastWriteUtc      = $jarFile.LastWriteTimeUtc
        BuildScriptVersion = $script:BuildScriptVersionValue
    }
    $script:ReLoadedVersion = '(?m)^\s*-\s*fkchestchecker\s+' + [regex]::Escape($script:JarInfo.Version) + '\s*$'
    Write-Ok ('jar: ' + $script:JarInfo.FullPath)
    Write-Info ('version ' + $script:JarInfo.Version + ' (id=fkchestchecker), sha256 ' + $script:JarInfo.Sha256)
    return $script:JarInfo
}

# ---------------------------------------------------------------------------
# Install freshly built jar into the test client's mods
# ---------------------------------------------------------------------------
function Install-TestJar([object]$JarInfo) {
    Write-Step 'installing freshly built jar into the test client mods'
    if (-not (Test-Path -LiteralPath $script:ModsDir)) {
        Fail 1 ('client mods directory missing: ' + $script:ModsDir)
    }
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $quarantineRoot = Join-Path (Join-Path $script:ClientDir 'mods-disabled') ('selftest-' + $stamp)
    $quarantined = New-Object System.Collections.ArrayList
    $alreadyCorrect = $false

    $existing = @(Get-ChildItem -LiteralPath $script:ModsDir -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^(agop-chest-tracker-extra|fk-chest-checker)-.*\.jar$' })
    foreach ($file in $existing) {
        $isExactTarget = $false
        if ($file.Name -eq $JarInfo.Name) {
            $isExactTarget = ((Get-FileSha256 $file.FullName) -eq $JarInfo.Sha256)
        }
        if ($isExactTarget) {
            $alreadyCorrect = $true
            Write-Ok ('already installed with matching sha256: ' + $file.Name)
            continue
        }
        if (-not (Test-Path -LiteralPath $quarantineRoot)) {
            New-Item -ItemType Directory -Path $quarantineRoot -Force | Out-Null
        }
        $dest = Join-Path $quarantineRoot $file.Name
        Move-Item -LiteralPath $file.FullName -Destination $dest -Force
        [void]$quarantined.Add($dest)
        Write-Ok ('moved old jar out of mods: ' + $file.Name + ' -> ' + $dest)
    }

    $target = Join-Path $script:ModsDir $JarInfo.Name
    if (-not $alreadyCorrect) {
        Copy-Item -LiteralPath $JarInfo.FullPath -Destination $target -Force
        Write-Ok ('copied build jar into mods: ' + $JarInfo.Name)
    }

    if (-not (Test-Path -LiteralPath $target)) {
        Fail 1 ('jar missing after install: ' + $target)
    }
    $installedHash = Get-FileSha256 $target
    if ($installedHash -ne $JarInfo.Sha256) {
        Fail 1 ('installed jar checksum mismatch (expected ' + $JarInfo.Sha256 + ', got ' + $installedHash + ')')
    }
    $installedMod = $null
    try {
        $installedMod = Get-JarModInfo $target
    } catch {
        Fail 1 ('cannot read installed jar: ' + $_.Exception.Message)
    }
    if ($installedMod.Id -ne 'fkchestchecker') {
        Fail 1 ('installed mod id unexpected: ' + $installedMod.Id)
    }
    if ($installedMod.Version -ne $JarInfo.Version) {
        Fail 1 ('installed fabric.mod.json version (' + $installedMod.Version + ') differs from build version (' + $JarInfo.Version + ')')
    }

    $remaining = @(Get-ChildItem -LiteralPath $script:ModsDir -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^(agop-chest-tracker-extra|fk-chest-checker)-.*\.jar$' })
    if ($remaining.Count -ne 1 -or $remaining[0].Name -ne $JarInfo.Name) {
        $names = @($remaining | ForEach-Object { $_.Name })
        Fail 1 ('mods directory must contain exactly one AGOP jar; found: ' + ($names -join ', '))
    }
    if ($remaining[0].LastWriteTimeUtc) {
        Write-Info ('installed mtime: ' + $remaining[0].LastWriteTimeUtc.ToString('u'))
    }
    Write-Ok ('mods verified: exactly one AGOP jar, version ' + $installedMod.Version)

    return [pscustomobject]@{
        TargetPath       = $target
        Quarantined      = @($quarantined)
        AlreadyInstalled = $alreadyCorrect
        InstalledVersion = $installedMod.Version
    }
}

# ---------------------------------------------------------------------------
# Existing client detection / stop
# ---------------------------------------------------------------------------
function Get-RunningClientProcesses {
    # launch.bat does not pass --gameDir: the game dir is the working directory.
    # A test-client java process is only identifiable via an absolute path inside
    # its command line, or via the parent cmd.exe that runs launch.bat.
    $result = @()
    try {
        $procs = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction Stop)
        foreach ($p in $procs) {
            if (-not $p.CommandLine) { continue }
            $match = ($p.CommandLine.IndexOf($script:ClientDir, [System.StringComparison]::OrdinalIgnoreCase) -ge 0)
            if (-not $match -and $p.ParentProcessId) {
                try {
                    $parent = Get-CimInstance Win32_Process -Filter ("ProcessId=" + [int]$p.ParentProcessId) -ErrorAction Stop
                    if ($null -ne $parent -and $parent.CommandLine) {
                        if ($parent.CommandLine.IndexOf($script:LaunchBat, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $match = $true }
                        elseif ($parent.CommandLine.IndexOf($script:ClientDir, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $match = $true }
                    }
                } catch { }
            }
            if ($match) {
                $result += [pscustomobject]@{ Id = [int]$p.ProcessId; Source = 'test-client command line' }
            }
        }
    } catch {
        Write-Info ('WARN: cannot enumerate java command lines (' + $_.Exception.Message + ')')
    }
    return $result
}

function Get-MinecraftWindow {
    param(
        [datetime]$StartedAfter = [datetime]::MinValue
    )
    foreach ($p in @(Get-Process -Name java,javaw -ErrorAction SilentlyContinue)) {
        if (-not ($p.MainWindowTitle -like 'Minecraft*')) { continue }
        if ($p.MainWindowTitle -like '*Launcher*') { continue }
        if ($StartedAfter -ne [datetime]::MinValue) {
            # This host is shared: the user or another session may have a Minecraft
            # client open. Only a window whose process started with THIS run may be
            # moved, typed into, or killed.
            try {
                $procStart = $p.StartTime
            } catch {
                Write-Info ('skipping pid ' + $p.Id + ': its start time is not readable, cannot prove it belongs to this run')
                continue
            }
            if ($procStart -lt $StartedAfter.AddSeconds(-5)) {
                Write-Info ('ignoring pre-existing Minecraft window pid ' + $p.Id + ' (started before this run)')
                continue
            }
        }
        return $p
    }
    return $null
}

function Stop-ClientIfRunning {
    Write-Step 'stopping any stale test client instance'
    $targets = @{}
    foreach ($p in @(Get-RunningClientProcesses)) {
        $targets[[int]$p.Id] = $p.Source
    }
    if ($null -ne $script:ClientProcess) {
        $id = [int]$script:ClientProcess.Id
        if (($null -ne (Get-Process -Id $id -ErrorAction SilentlyContinue)) -and -not $targets.ContainsKey($id)) {
            $targets[$id] = 'process launched by this script'
        }
    }
    # Never fall back to matching by window title: on a shared desktop that would
    # stop a client the user or another session launched.
    if ($targets.Count -eq 0) {
        Write-Ok 'no test client was running'
        return $false
    }
    foreach ($id in @($targets.Keys)) {
        Write-Info ('stopping minecraft client pid ' + $id + ' (' + $targets[$id] + ')')
        Stop-Process -Id $id -Force -ErrorAction SilentlyContinue
    }
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $alive = @($targets.Keys | Where-Object { $null -ne (Get-Process -Id $_ -ErrorAction SilentlyContinue) })
        if ($alive.Count -eq 0) { break }
        Start-Sleep -Milliseconds 500
    }
    $stillAlive = @($targets.Keys | Where-Object { $null -ne (Get-Process -Id $_ -ErrorAction SilentlyContinue) })
    if ($stillAlive.Count -gt 0) {
        Fail 1 ('old test client will not exit (pid ' + ($stillAlive -join ',') + ')')
    }
    Write-Ok 'stale test client stopped'
    Start-Sleep -Seconds 2
    return $true
}

# ---------------------------------------------------------------------------
# This-run log rotation
# ---------------------------------------------------------------------------
function Initialize-RunLog {
    Write-Step 'rotating client log (only this run will be accepted)'
    if (-not (Test-Path -LiteralPath $script:LogsDir)) {
        New-Item -ItemType Directory -Path $script:LogsDir -Force | Out-Null
    }
    $archiveDir = Join-Path $script:LogsDir 'selftest-archive'
    if (Test-Path -LiteralPath $script:LogPath) {
        $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
        if (-not (Test-Path -LiteralPath $archiveDir)) {
            New-Item -ItemType Directory -Path $archiveDir -Force | Out-Null
        }
        $dest = Join-Path $archiveDir ($stamp + '-latest.log')
        $baseDest = $dest
        $n = 1
        while (Test-Path -LiteralPath $dest) {
            $dest = $baseDest -replace '\.log$', ('-' + $n + '.log')
            $n++
        }
        $moved = $false
        for ($i = 0; $i -lt 10; $i++) {
            try {
                Move-Item -LiteralPath $script:LogPath -Destination $dest -Force -ErrorAction Stop
                $moved = $true
                break
            } catch {
                Start-Sleep -Milliseconds 500
            }
        }
        if (-not $moved) {
            Fail 1 ('cannot rotate ' + $script:LogPath + ': close any client holding the file and retry')
        }
        $script:ArchivedLogPath = $dest
        Write-Ok ('previous latest.log moved to ' + $dest)
    } else {
        Write-Ok 'no previous latest.log existed'
    }
    if (Test-Path -LiteralPath $script:LogPath) {
        Fail 1 ('latest.log still exists after rotation: ' + $script:LogPath)
    }
    $script:RunStartUtc = (Get-Date).ToUniversalTime()
    $script:RunStartLocal = Get-Date
    Write-Ok ('run start recorded: ' + $script:RunStartLocal.ToString('yyyy-MM-dd HH:mm:ss') + ' local / ' + $script:RunStartUtc.ToString('yyyy-MM-dd HH:mm:ss') + ' UTC')
}

# ---------------------------------------------------------------------------
# Test server / RCON
# ---------------------------------------------------------------------------
function Invoke-Rcon([string]$Command) {
    if ($null -eq $script:PythonExe) { return $null }
    $rconPy = Join-Path $script:ServerDir 'rcon.py'
    if (-not (Test-Path -LiteralPath $rconPy)) { return $null }
    try {
        $output = @(& $script:PythonExe $rconPy $Command 2>&1)
        $code = $LASTEXITCODE
    } catch {
        return $null
    }
    if ($code -ne 0) { return $null }
    $lines = @()
    foreach ($item in $output) { $lines += [string]$item }
    return ($lines -join "`n")
}

function Test-ServerReachable {
    $result = Invoke-Rcon 'list'
    return (($null -ne $result) -and ($result -match 'players online'))
}

function Ensure-TestServer {
    Write-Step 'checking test server (RCON 127.0.0.1:25575)'
    if (Test-ServerReachable) {
        Write-Ok 'test server is up'
        return
    }
    if (-not $StartServer) {
        Fail 2 ('test server is not reachable via RCON. Start it first, or rerun this script with -StartServer.')
    }
    $startScript = Join-Path $script:ServerDir 'start-server.ps1'
    if (-not (Test-Path -LiteralPath $startScript)) {
        Fail 1 ('test server start script not found: ' + $startScript)
    }
    $psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    if (-not (Test-Path -LiteralPath $psExe)) { $psExe = 'powershell.exe' }
    $argLine = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "' + $startScript + '"'
    Write-Info ('starting test server hidden: ' + $startScript)
    Start-Process -FilePath $psExe -ArgumentList $argLine -WorkingDirectory $script:ServerDir -WindowStyle Hidden | Out-Null
    $deadline = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $deadline) {
        if (Test-ServerReachable) {
            Write-Ok 'test server is ready'
            return
        }
        Start-Sleep -Seconds 3
    }
    Write-Host '--- test server log tail ---' -ForegroundColor Yellow
    Show-TextTail (Join-Path $script:ServerDir 'logs\latest.log') 40
    Fail 2 'test server did not become ready within 180 s (see server log tail above)'
}

function Ensure-PlayerSlot {
    Write-Step ('ensuring player slot is free for ' + $PlayerName)
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $result = Invoke-Rcon 'list'
        if ($null -eq $result) { Fail 2 'test server RCON became unreachable while checking players' }
        if ($result -notmatch [regex]::Escape($PlayerName)) {
            Write-Ok 'player slot is free'
            return
        }
        Start-Sleep -Seconds 2
    }
    if (-not $KickExisting) {
        Fail 2 ('player ' + $PlayerName + ' is already online (another client or a stale ghost). Stop that client, or rerun with -KickExisting only if you are sure it is a ghost.')
    }
    Write-Warn ('player ' + $PlayerName + ' is still listed as online and -KickExisting was set; sending kick')
    [void](Invoke-Rcon ('kick ' + $PlayerName))
    Start-Sleep -Seconds 3
    $result = Invoke-Rcon 'list'
    if ($null -eq $result) { Fail 2 'test server RCON became unreachable after kick' }
    if ($result -match [regex]::Escape($PlayerName)) {
        Fail 2 ('cannot free player slot for ' + $PlayerName + '; stop the client that owns it')
    }
    Write-Ok 'player slot is free after kick'
}

function Wait-PlayerJoin {
    Write-Step ('waiting for ' + $PlayerName + ' to join (timeout ' + $TimeoutSeconds + ' s)')
    $started = Get-Date
    $deadline = $started.AddSeconds($TimeoutSeconds)
    $reported = 0
    $seenConnecting = $false
    $warnedForeign = $false
    while ((Get-Date) -lt $deadline) {
        $snapshot = Read-LogSnapshot
        if ($null -ne $snapshot) {
            Assert-LogIsThisRun
            if ($snapshot.Text -match $script:ReClientConnecting) { $seenConnecting = $true }
        }
        $result = Invoke-Rcon 'list'
        if ($null -eq $result) { Fail 2 'test server RCON became unreachable while waiting for join' }
        $listed = ($result -match [regex]::Escape($PlayerName))
        if ($listed -and $seenConnecting) {
            Write-Ok ('player joined: ' + $PlayerName + ' (this-run client log has the Connecting line)')
            return
        }
        if ($listed -and -not $seenConnecting -and -not $warnedForeign) {
            $warnedForeign = $true
            Write-Warn ('the server lists ' + $PlayerName + ' as online, but this-run client log has no "Connecting to localhost, 25565" line yet; assuming another session/client owns that name and waiting for OUR client to connect')
        }
        if ($null -ne $script:ClientProcess) {
            if ($null -eq (Get-Process -Id $script:ClientProcess.Id -ErrorAction SilentlyContinue)) {
                Fail 4 'Minecraft client exited before the player joined the server'
            }
        }
        $elapsed = [int]((Get-Date) - $started).TotalSeconds
        if ($elapsed -ge ($reported + 15)) {
            $reported = $elapsed
            Write-Info ('still waiting for join... ' + $elapsed + ' s')
        }
        Start-Sleep -Seconds 2
    }
    Fail 4 ('player ' + $PlayerName + ' did not join within ' + $TimeoutSeconds + ' s (this-run connecting line seen: ' + $seenConnecting + ')')
}

# ---------------------------------------------------------------------------
# Concurrent-run lock
# ---------------------------------------------------------------------------
function Acquire-SelftestLock {
    Write-Step 'acquiring selftest lock (one run per client dir)'
    if (-not (Test-Path -LiteralPath $script:LogsDir)) {
        New-Item -ItemType Directory -Path $script:LogsDir -Force | Out-Null
    }
    $script:LockPath = Join-Path $script:LogsDir 'selftest.lock'
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        try {
            $stream = [System.IO.File]::Open($script:LockPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
            $text = 'pid=' + $PID + '; started=' + (Get-Date).ToString('u') + '; client=' + $script:ClientDir
            $bytes = [System.Text.Encoding]::UTF8.GetBytes($text)
            $stream.Write($bytes, 0, $bytes.Length)
            $stream.Close()
            $script:LockHeld = $true
            Write-Ok ('lock acquired: ' + $script:LockPath)
            return
        } catch {
            $holder = ''
            try { $holder = [System.IO.File]::ReadAllText($script:LockPath) } catch { }
            $holderPid = 0
            if ($holder -match 'pid=(\d+)') { $holderPid = [int]$Matches[1] }
            if ($holderPid -gt 0 -and $holderPid -ne $PID -and ($null -ne (Get-Process -Id $holderPid -ErrorAction SilentlyContinue))) {
                Fail 1 ('another client selftest is already running for this client dir (pid ' + $holderPid + '; ' + $holder + '). Wait for it to finish, or delete ' + $script:LockPath + ' if that run crashed.')
            }
            Write-Warn ('removing stale selftest lock (' + $holder + ')')
            Remove-Item -LiteralPath $script:LockPath -Force -ErrorAction SilentlyContinue
        }
    }
    Fail 1 ('cannot acquire selftest lock: ' + $script:LockPath)
}

function Release-SelftestLock {
    if (-not $script:LockHeld) { return }
    $script:LockHeld = $false
    if ($script:LockPath -and (Test-Path -LiteralPath $script:LockPath)) {
        Remove-Item -LiteralPath $script:LockPath -Force -ErrorAction SilentlyContinue
    }
}

# ---------------------------------------------------------------------------
# Client window / chat command injection
# ---------------------------------------------------------------------------
function Add-CteWindowType {
    if ('CteWindow' -as [type]) { return }
    # Add-Type compiles through the CodeDom and writes its scratch assembly into
    # Path.GetTempPath(). On hosts where the user TEMP is not writable this throws
    # "Access to the path ... is denied", so compile with TEMP pointed at the test
    # client's own tmp directory and restore the environment afterwards.
    $compileTemp = Join-Path $script:ClientDir 'tmp'
    if (-not (Test-Path -LiteralPath $compileTemp)) {
        [void](New-Item -ItemType Directory -Path $compileTemp -Force)
    }
    $savedTemp = $env:TEMP
    $savedTmp = $env:TMP
    try {
        $env:TEMP = $compileTemp
        $env:TMP = $compileTemp
        Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class CteWindow {
    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    public static extern IntPtr PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);
    [DllImport("user32.dll")]
    public static extern bool IsWindow(IntPtr hWnd);
}
'@
    } finally {
        $env:TEMP = $savedTemp
        $env:TMP = $savedTmp
    }
}

function Resolve-ClientWindowHandle {
    # Process.MainWindowHandle can come back as $null or IntPtr.Zero once the
    # window has been created/moved, so keep the last known-good handle and
    # re-resolve it from a freshly enumerated process when needed.
    if ($null -ne $script:ClientHwnd -and $script:ClientHwnd -ne [IntPtr]::Zero) {
        if ([CteWindow]::IsWindow($script:ClientHwnd)) { return $script:ClientHwnd }
        $script:ClientHwnd = [IntPtr]::Zero
    }
    for ($attempt = 1; $attempt -le 12; $attempt++) {
        $proc = $script:ClientProcess
        if ($null -ne $proc) {
            try {
                $proc.Refresh()
                $hwnd = $proc.MainWindowHandle
                if ($null -ne $hwnd -and $hwnd -ne [IntPtr]::Zero) {
                    $script:ClientHwnd = $hwnd
                    return $hwnd
                }
            } catch {
                Write-Warn ('cannot read the client window handle: ' + $_.Exception.Message)
            }
        }
        if ($null -ne $script:ClientLaunchUtc) {
            $found = Get-MinecraftWindow -StartedAfter $script:ClientLaunchUtc
        } else {
            $found = Get-MinecraftWindow
        }
        if ($null -ne $found) {
            try {
                $found.Refresh()
                $hwnd = $found.MainWindowHandle
                if ($null -ne $hwnd -and $hwnd -ne [IntPtr]::Zero) {
                    $script:ClientProcess = $found
                    $script:ClientHwnd = $hwnd
                    return $hwnd
                }
            } catch {
                Write-Warn ('cannot read the re-resolved client window handle: ' + $_.Exception.Message)
            }
        }
        Start-Sleep -Milliseconds 500
    }
    return [IntPtr]::Zero
}

function Move-ClientWindowOffscreen {
    Add-CteWindowType
    try {
        $hwnd = Resolve-ClientWindowHandle
        if ($hwnd -eq [IntPtr]::Zero) {
            Write-Warn 'window handle is unavailable; chat injection will retry later'
            return
        }
        # SWP_NOACTIVATE (0x0010) | SWP_NOZORDER (0x0004): move without stealing focus.
        [void][CteWindow]::SetWindowPos([IntPtr]$hwnd, [IntPtr]::Zero, -3200, 0, 1280, 720, 0x0014)
        Write-Ok 'client window moved off-screen (no activation)'
    } catch {
        Write-Warn ('cannot move client window off-screen: ' + $_.Exception.Message)
    }
}

function Send-ClientText([string]$Text) {
    Add-CteWindowType
    $hwnd = Resolve-ClientWindowHandle
    if ($hwnd -eq [IntPtr]::Zero) {
        $detail = ''
        if ($null -ne $script:ClientProcess) { $detail = ' (client pid ' + $script:ClientProcess.Id + ')' }
        Fail 3 ('cannot resolve the client window handle for chat injection' + $detail)
    }
    $detail = 'hwnd ' + ([IntPtr]$hwnd).ToString()
    if ($null -ne $script:ClientProcess) { $detail = $detail + ', pid ' + $script:ClientProcess.Id }
    Write-Info ('chat target: ' + $detail)
    # Open chat with 'T', type the command as WM_CHAR, press Enter.
    [void][CteWindow]::PostMessage([IntPtr]$hwnd, 0x0100, [IntPtr]0x54, [IntPtr]0)
    Start-Sleep -Milliseconds 300
    foreach ($ch in $Text.ToCharArray()) {
        [void][CteWindow]::PostMessage([IntPtr]$hwnd, 0x0102, [IntPtr][int]$ch, [IntPtr]0)
        Start-Sleep -Milliseconds 15
    }
    Start-Sleep -Milliseconds 150
    [void][CteWindow]::PostMessage([IntPtr]$hwnd, 0x0100, [IntPtr]13, [IntPtr]0)
    Start-Sleep -Milliseconds 100
    [void][CteWindow]::PostMessage([IntPtr]$hwnd, 0x0101, [IntPtr]13, [IntPtr]0)
    Start-Sleep -Milliseconds 300
    Write-Info ('sent chat command: ' + $Text)
}

function Start-TestClient {
    Write-Step 'launching hidden test client'
    if (-not (Test-Path -LiteralPath $script:LaunchBat)) {
        Fail 1 ('launcher not found: ' + $script:LaunchBat)
    }
    # The sandboxed/agent host may deny writes to the user TEMP directory. Java needs
    # a writable java.io.tmpdir (e.g. the Voxy/RocksDB native loader extracts there on
    # world join), so point TEMP at a directory inside the test client and restore the
    # process environment immediately after the child is started.
    $clientTemp = Join-Path $script:ClientDir 'tmp'
    if (-not (Test-Path -LiteralPath $clientTemp)) {
        [void](New-Item -ItemType Directory -Path $clientTemp -Force)
    }
    $savedTemp = $env:TEMP
    $savedTmp = $env:TMP
    $script:ClientLaunchAttempted = $true
    # Recorded before the launcher starts so Wait-ClientWindow can reject any
    # Minecraft window that already existed (another session / the user's client).
    $script:ClientLaunchUtc = Get-Date
    try {
        $env:TEMP = $clientTemp
        $env:TMP = $clientTemp
        $script:LaunchProcess = Start-Process -FilePath $script:LaunchBat -WorkingDirectory $script:ClientDir -WindowStyle Hidden -PassThru
    } finally {
        $env:TEMP = $savedTemp
        $env:TMP = $savedTmp
    }
    Write-Info ('client TEMP redirected to ' + $clientTemp + ' for the launch')
    Write-Ok ('launched ' + $script:LaunchBat + ' (pid ' + $script:LaunchProcess.Id + ', hidden window)')
}

function Wait-ClientWindow {
    Write-Step ('waiting for the Minecraft window (timeout ' + $TimeoutSeconds + ' s)')
    $started = Get-Date
    $deadline = $started.AddSeconds($TimeoutSeconds)
    $reported = 0
    $launcherExitReported = $false
    while ((Get-Date) -lt $deadline) {
        $proc = Get-MinecraftWindow -StartedAfter $script:ClientLaunchUtc
        if ($null -ne $proc) {
            $script:ClientProcess = $proc
            try {
                $proc.Refresh()
                $hwnd = $proc.MainWindowHandle
                if ($null -ne $hwnd -and $hwnd -ne [IntPtr]::Zero) { $script:ClientHwnd = $hwnd }
            } catch { }
            $startedText = ''
            try { $startedText = ' (started ' + $proc.StartTime.ToString('HH:mm:ss') + ')' } catch { }
            Write-Ok ('window found: pid ' + $proc.Id + ', title "' + $proc.MainWindowTitle + '"' + $startedText)
            return $proc
        }
        if ($null -ne $script:LaunchProcess -and -not $launcherExitReported) {
            try { $script:LaunchProcess.Refresh() } catch { }
            if ($script:LaunchProcess.HasExited) {
                $launcherExitReported = $true
                Write-Info 'the launch.bat wrapper exited; the Java client (if any) may still be starting, waiting for its window'
            }
        }
        $elapsed = [int]((Get-Date) - $started).TotalSeconds
        if ($elapsed -ge ($reported + 15)) {
            $reported = $elapsed
            Write-Info ('still waiting for window... ' + $elapsed + ' s')
        }
        Start-Sleep -Milliseconds 1000
    }
    Fail 3 ('Minecraft window not found within ' + $TimeoutSeconds + ' s; the script only accepts a window whose process started during this run, so a window already open from another session is ignored on purpose')
}

# ---------------------------------------------------------------------------
# This-run log assertions
# ---------------------------------------------------------------------------
function Get-MissingAssertionSummary([object]$State) {
    $missing = New-Object System.Collections.ArrayList
    if (-not $State.StartupSeen) {
        [void]$missing.Add("client startup not recorded in this-run log (no 'Loading N mods' line)")
    }
    if (-not $State.LoadedVersion) {
        [void]$missing.Add('client mod list does not contain "- fkchestchecker ' + $script:JarInfo.Version + '" (fresh jar was not loaded)')
    }
    if (-not $State.Handshake) {
        [void]$missing.Add('missing handshake line: literal [CTE] Servux \u63E1\u624B\u6210\u529F')
    }
    if (-not $State.ScanLine) {
        [void]$missing.Add('missing scan-completion line: literal [CTE] \u626B\u63CF\u5B8C\u6210\uFF1A')
    }
    if ($null -eq $State.ContainerCount) {
        [void]$missing.Add('missing container count: literal [CTE] \u626B\u63CF\u5B8C\u6210: \u5BB9\u5668 <N>')
    } elseif ($State.ContainerCount -le 0) {
        [void]$missing.Add('container count must be > 0 but was ' + $State.ContainerCount)
    }
    return ($missing -join '; ')
}

function Test-FatalLogMarkers([string]$Text) {
    if ($Text -match $script:ReFatalHandshake) {
        Fail 5 'this-run log shows a Servux handshake timeout (server did not answer Servux); scan cannot pass'
    }
    if ($Text -match $script:ReFatalBank) {
        Fail 5 'this-run log shows the ChestTracker memory bank could not be loaded/created'
    }
    if ($Text -match $script:ReFatalRegister) {
        Fail 5 'this-run log shows a Servux payload registration failure'
    }
    if ($Text -match 'Minecraft has crashed') {
        Fail 5 'this-run log shows "Minecraft has crashed"'
    }
}

function Wait-ScanAssertions {
    Write-Step ('waiting for this-run log assertions (timeout ' + $ScanTimeoutSeconds + ' s)')
    $deadline = (Get-Date).AddSeconds($ScanTimeoutSeconds)
    $retryAt = (Get-Date).AddSeconds(30)
    $retried = $false
    $state = [pscustomobject]@{
        StartupSeen    = $false
        Handshake      = $false
        ScanLine       = $false
        ContainerCount = $null
        CountSource    = ''
        LoadedVersion  = $false
        LastSnapshot   = $null
    }
    while ((Get-Date) -lt $deadline) {
        $snap = Read-LogSnapshot
        if ($null -ne $snap) {
            Assert-LogIsThisRun
            $state.LastSnapshot = $snap
            $text = $snap.Text
            if (-not $state.StartupSeen) { $state.StartupSeen = ($text -match 'Loading \d+ mods') }
            if (-not $state.Handshake) { $state.Handshake = ($text -match $script:ReHandshake) }
            if (-not $state.ScanLine) { $state.ScanLine = ($text -match $script:ReScanFullWidth) }
            if (-not $state.LoadedVersion) { $state.LoadedVersion = ($text -match $script:ReLoadedVersion) }
            if ($null -eq $state.ContainerCount) {
                $m = [regex]::Match($text, $script:ReScanLogCount)
                if ($m.Success) {
                    $state.ContainerCount = [int]$m.Groups[1].Value
                    $state.CountSource = 'logInfo'
                } else {
                    $m = [regex]::Match($text, $script:ReScanChatCount)
                    if ($m.Success) {
                        $state.ContainerCount = [int]$m.Groups[1].Value
                        $state.CountSource = 'chat'
                    }
                }
            }
            Test-FatalLogMarkers $text
            if ($state.Handshake -and $state.ScanLine -and $state.LoadedVersion -and ($null -ne $state.ContainerCount) -and ($state.ContainerCount -gt 0)) {
                Write-Ok ('this-run log assertions satisfied: handshake, scan line, container count=' + $state.ContainerCount + ' (' + $state.CountSource + '), mods list version ' + $script:JarInfo.Version)
                return $state
            }
            if (-not $retried -and (Get-Date) -gt $retryAt -and -not $state.ScanLine) {
                $retried = $true
                Write-Warn 'no scan evidence after 30 s; re-sending /cte scan once'
                Send-ClientText '/cte scan'
            }
        }
        if ($null -ne $script:ClientProcess) {
            if ($null -eq (Get-Process -Id $script:ClientProcess.Id -ErrorAction SilentlyContinue)) {
                Fail 5 'Minecraft client exited before the scan assertions appeared in this-run log'
            }
        }
        Start-Sleep -Seconds 2
    }
    Fail 5 ('required this-run log assertions were not satisfied within ' + $ScanTimeoutSeconds + ' s; missing: ' + (Get-MissingAssertionSummary $state))
}

function Get-LogEvidenceLines([object]$Snapshot) {
    $found = @()
    $lines = Get-TextLines $Snapshot.Text
    foreach ($line in $lines) {
        if ($line -match $script:ReHandshake -or $line -match $script:ReScanFullWidth -or $line -match $script:ReScanLogCount) {
            $found += $line.Trim()
            if ($found.Count -ge 6) { break }
        }
    }
    return $found
}

# ---------------------------------------------------------------------------
# ChestTracker NBT assertions
# ---------------------------------------------------------------------------
function Wait-FreshNbt([int]$TimeoutSeconds) {
    Write-Step ('waiting for a fresh ChestTracker NBT file (timeout ' + $TimeoutSeconds + ' s)')
    $nbtRoot = Join-Path $script:ClientDir 'chesttracker'
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $nbtRoot) {
            $files = @(Get-ChildItem -LiteralPath $nbtRoot -Recurse -File -Filter '*.nbt' -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTimeUtc -ge $script:RunStartUtc.AddSeconds(-2) } | Sort-Object LastWriteTimeUtc -Descending)
            if ($files.Count -gt 0) {
                Write-Ok ('fresh NBT written: ' + $files[0].FullName + ' (' + $files[0].Length + ' bytes)')
                return $files[0]
            }
        }
        Start-Sleep -Seconds 2
    }
    Fail 6 ('no ChestTracker NBT written during this run under ' + $nbtRoot + '; the scan did not persist memory')
}

function Assert-NbtContent([object]$NbtFile) {
    Write-Step 'checking ChestTracker NBT content'
    $pyCode = @'
import gzip
import sys

path = sys.argv[1]
try:
    with gzip.open(path, 'rb') as fh:
        data = fh.read()
except Exception as exc:
    print('ERROR ' + repr(exc))
    sys.exit(3)

tokens = [b'minecraft:overworld', b'netherite_block', b'smooth_stone']
missing = [t.decode('ascii') for t in tokens if t not in data]
if missing:
    print('MISSING ' + ','.join(missing))
    sys.exit(2)
print('OK bytes=%d' % len(data))
sys.exit(0)
'@
    # The Python helper must NOT go to $env:TEMP: the user TEMP directory is not
    # writable on hardened/CI hosts (that is why the client is also redirected
    # there). Write it next to the test client instead.
    $pythonTempDir = Join-Path $script:ClientDir 'tmp'
    if (-not (Test-Path -LiteralPath $pythonTempDir)) {
        [void](New-Item -ItemType Directory -Path $pythonTempDir -Force)
    }
    $pyPath = Join-Path $pythonTempDir ('cte_selftest_nbt_' + [guid]::NewGuid().ToString('N') + '.py')
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($pyPath, $pyCode, $utf8)
    $output = @()
    $code = 1
    try {
        $output = @(& $script:PythonExe $pyPath $NbtFile.FullName 2>&1)
        $code = $LASTEXITCODE
    } finally {
        Remove-Item -LiteralPath $pyPath -Force -ErrorAction SilentlyContinue
    }
    $joined = (@($output | ForEach-Object { [string]$_ }) -join ' ')
    if ($code -ne 0) {
        Fail 7 ('NBT content assertion failed for ' + $NbtFile.FullName + ': ' + $joined)
    }
    Write-Ok ('NBT content ok: ' + $joined + ' (file ' + $NbtFile.Length + ' bytes)')
}

# ---------------------------------------------------------------------------
# Report
# ---------------------------------------------------------------------------
function Write-PassReport([object]$State, [object]$NbtFile) {
    $snapshot = $State.LastSnapshot
    Write-Host ''
    Write-Host '============================================================' -ForegroundColor Green
    Write-Host 'SELFTEST PASS' -ForegroundColor Green
    Write-Host '============================================================' -ForegroundColor Green
    Write-Host ('  jar             : ' + $script:JarInfo.FullPath)
    Write-Host ('  jar version     : ' + $script:JarInfo.Version + ' (fabric.mod.json; build.ps1 ModVersion = ' + $script:JarInfo.BuildScriptVersion + ')')
    Write-Host ('  jar sha256      : ' + $script:JarInfo.Sha256)
    Write-Host ('  installed       : ' + $script:InstallInfo.TargetPath)
    if ($script:InstallInfo.Quarantined.Count -gt 0) {
        Write-Host ('  quarantined     : ' + ($script:InstallInfo.Quarantined -join ', '))
    }
    Write-Host ('  client          : ' + $script:ClientDir)
    Write-Host ('  server          : ' + $script:ServerDir + ' (RCON 127.0.0.1:25575)')
    Write-Host ('  player          : ' + $PlayerName)
    Write-Host ('  run start       : ' + $script:RunStartLocal.ToString('yyyy-MM-dd HH:mm:ss') + ' local')
    Write-Host ('  this-run log    : ' + $script:LogPath + ' (' + $snapshot.Bytes + ' bytes, ' + $snapshot.Encoding + ')')
    Write-Host ('  log archived    : ' + $script:ArchivedLogPath)
    Write-Host ('  container count : ' + $State.ContainerCount + ' (source=' + $State.CountSource + ', required > 0)')
    Write-Host ('  nbt             : ' + $NbtFile.FullName + ' (' + $NbtFile.Length + ' bytes)')
    Write-Host '  this-run evidence:'
    foreach ($line in @(Get-LogEvidenceLines $snapshot)) {
        Write-Host ('    | ' + $line)
    }
    Write-Host ''
}

# ---------------------------------------------------------------------------
# Dry-run / install-only modes
# ---------------------------------------------------------------------------
function Invoke-DryRun {
    Write-Step 'DRY RUN: static validation only (no client/server launch, no files changed)'
    Write-Info ('PowerShell ' + $PSVersionTable.PSVersion + ' on ' + [System.Environment]::OSVersion.VersionString)

    $script:BuildScriptVersionValue = Get-BuildScriptVersion
    Write-Ok ('project root: ' + $script:ProjectRoot)
    Write-Ok ('build dir   : ' + $script:BuildDir)
    Write-Ok ('build jar   : ' + $script:JarInfo.FullPath)
    Write-Info ('version ' + $script:JarInfo.Version + ', sha256 ' + $script:JarInfo.Sha256 + ', built ' + $script:JarInfo.LastWriteUtc.ToString('u'))
    $buildScript = Join-Path $script:ProjectRoot 'build.ps1'
    if (Test-Path -LiteralPath $buildScript) {
        $buildItem = Get-Item -LiteralPath $buildScript
        Write-Info ('build.ps1 ModVersion = ' + $script:BuildScriptVersionValue + ', mtime ' + $buildItem.LastWriteTimeUtc.ToString('u'))
        if ($script:JarInfo.Version -ne $script:BuildScriptVersionValue) {
            Write-Warn 'jar version differs from build.ps1 ModVersion (rebuild before a real run)'
        }
    }

    Write-Ok ('client dir  : ' + $script:ClientDir)
    if (-not (Test-Path -LiteralPath $script:LaunchBat)) { Fail 1 ('launcher missing: ' + $script:LaunchBat) }
    if (-not (Test-Path -LiteralPath $script:ModsDir)) { Fail 1 ('mods dir missing: ' + $script:ModsDir) }
    Write-Ok ('launcher    : ' + $script:LaunchBat)
    if (Test-Path -LiteralPath $script:LogsDir) { Write-Ok ('logs dir    : ' + $script:LogsDir) } else { Write-Warn ('logs dir will be created: ' + $script:LogsDir) }
    if (Test-Path -LiteralPath (Join-Path $script:ClientDir 'chesttracker')) { Write-Ok ('chesttracker data: ' + (Join-Path $script:ClientDir 'chesttracker')) } else { Write-Warn 'no chesttracker data dir yet (will be created by the client)' }

    $inventory = @(Get-InstalledJarInventory)
    if ($inventory.Count -eq 0) {
        Write-Info 'mods: no AGOP/FK jar currently installed'
    } else {
        foreach ($item in $inventory) {
            Write-Info ('mods: ' + $item.Name + ' -> fabric.mod.json id=' + $item.Id + ' version=' + $item.Version)
        }
    }
    $exactCount = 0
    foreach ($item in $inventory) {
        if ($item.Name -eq $script:JarInfo.Name) { $exactCount++ }
    }
    if ($exactCount -eq 0) { Write-Info 'a real run would move old AGOP/FK jars to mods-disabled\ and copy the build jar in' }

    Write-Ok ('server dir  : ' + $script:ServerDir)
    if (-not (Test-Path -LiteralPath (Join-Path $script:ServerDir 'rcon.py'))) { Fail 1 'rcon.py missing from server dir' }
    if ($StartServer -and -not (Test-Path -LiteralPath (Join-Path $script:ServerDir 'start-server.ps1'))) {
        Fail 1 'start-server.ps1 missing but -StartServer was requested'
    }
    if ($null -eq $script:PythonExe) {
        Write-Warn 'python not found: real run would fail (rcon.py + NBT check need Python 3.9+)'
    } else {
        Write-Ok ('python      : ' + $script:PythonExe)
    }
    if (Test-ServerReachable) {
        Write-Ok 'server status: up (RCON responds)'
        $players = Invoke-Rcon 'list'
        if ($players) { Write-Info ('player list: ' + (($players -split "`n") -join ' ')) }
    } else {
        Write-Warn 'server status: down (a real run needs it up, or pass -StartServer)'
    }

    $script:RunStartUtc = (Get-Date).ToUniversalTime()
    Write-Step 'planned flow of a real run'
    Write-Info '1. stop stale test client; 2. install/verify fresh jar in mods (old jars quarantined)'
    Write-Info '3. rotate logs/latest.log to logs/selftest-archive and record run start'
    Write-Info '4. ensure test server (optionally start it hidden); free the player slot'
    Write-Info '5. launch launch.bat hidden, move window off-screen without activating it'
    Write-Info '6. wait for the join via RCON plus this-run client "Connecting to localhost, 25565", then send "/cte scan" through PostMessage chat injection'
    Write-Info '7. poll only the this-run log for the assertions below; on failure print missing assertion + log tail'
    Write-Info '8. send "/cte save", require a fresh ChestTracker NBT from this run and verify its tokens'
    Write-Info '9. stop the hidden client unless -KeepClient was passed; logs/selftest.lock blocks concurrent runs in this client dir'
    Write-Step 'required this-run log assertions'
    Write-Info ('A. client mod list contains: - fkchestchecker ' + $script:JarInfo.Version)
    Write-Info 'B. handshake line: [CTE] Servux \u63E1\u624B\u6210\u529F'
    Write-Info 'C. scan line: [CTE] \u626B\u63CF\u5B8C\u6210\uFF1A (full-width colon)'
    Write-Info 'D. container count > 0 parsed from [CTE] \u626B\u63CF\u5B8C\u6210: \u5BB9\u5668 <N>'
    Write-Info 'E. fresh chesttracker/**/*.nbt decompresses and contains minecraft:overworld, netherite_block, smooth_stone'
    Write-Info 'exit codes: 0 pass / 1 setup / 2 server / 3 window / 4 join / 5 log assertions / 6 no nbt / 7 bad nbt'
    Write-Host ''
    Write-Host 'DRY RUN OK (no state changed)' -ForegroundColor Green
}

function Invoke-InstallOnly {
    Assert-InstallEnvironment
    $stopped = Stop-ClientIfRunning
    if ($stopped) { Write-Info 'note: a running test client was stopped so the jar could be replaced' }
    $script:InstallInfo = Install-TestJar $script:JarInfo
    Write-Host ''
    Write-Host 'INSTALL OK' -ForegroundColor Green
    Write-Host ('  jar        : ' + $script:InstallInfo.TargetPath)
    Write-Host ('  version    : ' + $script:InstallInfo.InstalledVersion)
    Write-Host ('  sha256     : ' + $script:JarInfo.Sha256)
    if ($script:InstallInfo.Quarantined.Count -gt 0) {
        Write-Host ('  quarantined: ' + ($script:InstallInfo.Quarantined -join ', '))
    }
}

# ---------------------------------------------------------------------------
# Main self-test flow
# ---------------------------------------------------------------------------
function Invoke-SelfTest {
    Assert-RunEnvironment
    $script:JarInfo = Resolve-BuildJar

    if ($DryRun) {
        Invoke-DryRun
        return
    }
    if ($InstallOnly) {
        Invoke-InstallOnly
        return
    }

    Acquire-SelftestLock
    Write-Step 'preparing test client (stop stale client -> install fresh jar -> rotate log)'
    [void](Stop-ClientIfRunning)
    $script:InstallInfo = Install-TestJar $script:JarInfo
    Initialize-RunLog

    Ensure-TestServer
    Ensure-PlayerSlot
    Start-TestClient
    [void](Wait-ClientWindow)
    Add-CteWindowType
    Move-ClientWindowOffscreen
    Wait-PlayerJoin
    Write-Info 'waiting 5 s for the world to finish loading before sending the scan command'
    Start-Sleep -Seconds 5
    Send-ClientText '/cte scan'
    $state = Wait-ScanAssertions
    Send-ClientText '/cte save'
    $nbtFile = Wait-FreshNbt 30
    Assert-NbtContent $nbtFile
    Write-PassReport $state $nbtFile
}

# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------
try {
    Initialize-Paths
    Invoke-SelfTest
} catch {
    if (-not $script:FailureMessage) {
        $script:FailureMessage = 'unexpected error: ' + $_.Exception.Message
        if ($script:ExitCode -eq 0) { $script:ExitCode = 1 }
        Write-Host ('   at ' + $_.ScriptStackTrace) -ForegroundColor DarkGray
    }
    Write-Host ''
    Write-Host ('FAIL: ' + $script:FailureMessage) -ForegroundColor Red
    if ($script:RunStartUtc) {
        Show-LogTail
    } else {
        Write-Info 'failure happened before the client was launched; no this-run log to show'
    }
    Write-Host ''
    Write-Host ('exit code: ' + $script:ExitCode) -ForegroundColor Red
} finally {
    try {
        if ($script:ClientLaunchAttempted) {
            if ($script:KeepClientFlag) {
                Write-Info '-KeepClient: leaving the hidden test client running'
            } else {
                Write-Step 'cleanup: stopping hidden test client'
                [void](Stop-ClientIfRunning)
                Write-Ok 'hidden test client stopped'
            }
        }
    } catch {
        Write-Warn ('cleanup problem: ' + $_.Exception.Message)
    }
    try {
        Release-SelftestLock
    } catch {
        Write-Warn ('cannot release selftest lock: ' + $_.Exception.Message)
    }
}

exit ([int]$script:ExitCode)
