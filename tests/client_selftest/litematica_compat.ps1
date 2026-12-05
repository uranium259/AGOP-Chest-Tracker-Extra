# AGOP-Chest-Tracker-Extra - Litematica coexistence self-test (ASCII only).
#
# Launches an isolated 1.21.1 Fabric client (separate game dir under build\), joins a local
# Servux server via quick play, waits for the automatic scan and checks the result in the log.
#
# Usage:
#   pwsh -NoProfile -File .\tests\client_selftest\litematica_compat.ps1 -StartServer
#   pwsh -NoProfile -File .\tests\client_selftest\litematica_compat.ps1 -EntityDataSync
#   pwsh -NoProfile -File .\tests\client_selftest\litematica_compat.ps1 -NoLitematica
#
# Mods copied into the test client: Fabric API, ChestTracker, YACL, this mod, and (unless
# -NoLitematica) Litematica + malilib. The client window is moved off-screen after creation.

param(
    [string]$MinecraftHome = "$env:USERPROFILE\Documents\.minecraft",
    [string]$VersionName = '1.21.1',
    [string]$ModsSource = "$env:USERPROFILE\Documents\.minecraft\versions\1.21.1\mods",
    [string]$ServerDir = 'D:\Project\Clone\servux-test',
    [string]$Java = "$env:USERPROFILE\.jdks\azul-21.0.12.1\bin\java.exe",
    [string]$Username = 'dick',
    [string]$ServerAddress = '127.0.0.1:25570',
    [int]$TimeoutSeconds = 300,
    [switch]$NoLitematica,
    [switch]$EntityDataSync,
    [switch]$StartServer,
    [switch]$KeepClient
)

$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path

function Write-Step([string]$msg) { Write-Host "== $msg" -ForegroundColor Cyan }

function Read-Shared([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return '' }
    $fs = New-Object IO.FileStream($path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
    try {
        $reader = New-Object IO.StreamReader($fs, [Text.Encoding]::UTF8)
        return $reader.ReadToEnd()
    } finally { $fs.Close() }
}

function Test-Port([string]$address) {
    $parts = $address.Split(':')
    $client = New-Object Net.Sockets.TcpClient
    try {
        $task = $client.ConnectAsync($parts[0], [int]$parts[1])
        return $task.Wait(1000) -and $client.Connected
    } catch { return $false } finally { $client.Dispose() }
}

Add-Type -Namespace CteTest -Name Win -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int cx, int cy, uint flags);
'@

$mode = if ($NoLitematica) { 'no-litematica' } elseif ($EntityDataSync) { 'litematica-sync-on' } else { 'litematica-sync-off' }
$gameDir = Join-Path $projectRoot "build\test-client-compat\$mode"
$modsDir = Join-Path $gameDir 'mods'
$configDir = Join-Path $gameDir 'config'
New-Item -ItemType Directory -Force -Path $modsDir, $configDir | Out-Null

# ---------------------------------------------------------------- mods
Write-Step "prepare test client ($mode): $gameDir"
Get-ChildItem -LiteralPath $modsDir -File -Filter '*.jar' | ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
$patterns = @('fabric-api-*.jar', 'chesttracker-*.jar', 'yet_another_config_lib_v3-*.jar')
if (-not $NoLitematica) { $patterns += @('litematica-fabric-*.jar', 'malilib-fabric-*.jar') }
foreach ($pattern in $patterns) {
    $jar = Get-ChildItem -Path (Join-Path $ModsSource $pattern) -File | Select-Object -First 1
    if (-not $jar) { throw "mod not found in ${ModsSource}: $pattern" }
    Copy-Item -LiteralPath $jar.FullName -Destination $modsDir
    Write-Host "  mod: $($jar.Name)"
}
$ownJar = Get-ChildItem -Path (Join-Path $projectRoot 'build\agop-chest-tracker-extra-*.jar') -File |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $ownJar) { throw 'build\agop-chest-tracker-extra-*.jar not found; run build.ps1 first' }
Copy-Item -LiteralPath $ownJar.FullName -Destination $modsDir
Write-Host "  mod: $($ownJar.Name)"

# ---------------------------------------------------------------- config
$optionsFile = Join-Path $gameDir 'options.txt'
if (-not (Test-Path -LiteralPath $optionsFile)) {
    Set-Content -LiteralPath $optionsFile -Encoding ASCII -Value @(
        'onboardAccessibility:false', 'pauseOnLostFocus:false', 'renderDistance:6',
        'simulationDistance:6', 'narrator:0', 'tutorialStep:none', 'soundCategory_master:0.0')
}
if (-not $NoLitematica) {
    $litematicaConfig = Join-Path $configDir 'litematica.json'
    $sourceConfig = Join-Path (Split-Path $ModsSource -Parent) 'config\litematica.json'
    $json = if (Test-Path -LiteralPath $sourceConfig) { Get-Content -LiteralPath $sourceConfig -Raw | ConvertFrom-Json } else { $null }
    if (-not $json -or -not $json.Generic -or -not $json.Generic.entityDataSync) {
        throw "need an existing litematica.json with Generic.entityDataSync to copy: $sourceConfig"
    }
    $json.Generic.entityDataSync.enabled = [bool]$EntityDataSync
    if ($json.Generic.PSObject.Properties.Name -contains 'debugLogging') {
        $json.Generic.debugLogging = [bool]$EntityDataSync
    }
    $json | ConvertTo-Json -Depth 32 | Set-Content -LiteralPath $litematicaConfig -Encoding UTF8
    Write-Host "  litematica entityDataSync = $([bool]$EntityDataSync)"
}

# ---------------------------------------------------------------- server
if (-not (Test-Port $ServerAddress)) {
    if (-not $StartServer) { throw "server $ServerAddress is not reachable (pass -StartServer)" }
    Write-Step "start server: $ServerDir"
    $serverOut = Join-Path $ServerDir 'cte-selftest-server.out'
    Start-Process -FilePath $Java -ArgumentList @('-Xmx2G', '-jar', 'fabric-server.jar', 'nogui') `
        -WorkingDirectory $ServerDir -WindowStyle Hidden -RedirectStandardOutput $serverOut `
        -RedirectStandardError (Join-Path $ServerDir 'cte-selftest-server.err') | Out-Null
    $deadline = (Get-Date).AddSeconds(180)
    while (-not (Test-Port $ServerAddress)) {
        if ((Get-Date) -gt $deadline) { throw 'server did not start within 180s' }
        Start-Sleep -Seconds 2
    }
    Write-Host '  server is up'
}

# ---------------------------------------------------------------- classpath
$versionDir = Join-Path $MinecraftHome "versions\$VersionName"
$versionJson = Get-Content -LiteralPath (Join-Path $versionDir "$VersionName.json") -Raw | ConvertFrom-Json
$libDir = Join-Path $MinecraftHome 'libraries'

function Test-Rules($rules) {
    if (-not $rules) { return $true }
    $allowed = $false
    foreach ($rule in $rules) {
        $hit = $true
        if ($rule.os -and $rule.os.name -and $rule.os.name -ne 'windows') { $hit = $false }
        if ($hit) { $allowed = ($rule.action -eq 'allow') }
    }
    return $allowed
}

$cpEntries = New-Object System.Collections.Generic.List[string]
foreach ($lib in $versionJson.libraries) {
    if (-not (Test-Rules $lib.rules)) { continue }
    $relative = $null
    if ($lib.downloads -and $lib.downloads.artifact -and $lib.downloads.artifact.path) {
        $relative = $lib.downloads.artifact.path
    } else {
        $parts = $lib.name.Split(':')
        $file = "$($parts[1])-$($parts[2])" + $(if ($parts.Count -gt 3) { "-$($parts[3])" } else { '' }) + '.jar'
        $relative = ($parts[0].Replace('.', '/')) + "/$($parts[1])/$($parts[2])/$file"
    }
    $path = Join-Path $libDir $relative
    if ((Test-Path -LiteralPath $path) -and -not $cpEntries.Contains($path)) { $cpEntries.Add($path) }
}
$cpEntries.Add((Join-Path $versionDir "$VersionName.jar"))
$argFile = Join-Path $gameDir 'launch-cp.txt'
Set-Content -LiteralPath $argFile -Encoding ASCII -Value @('-cp', ('"' + (($cpEntries -join ';') -replace '\\', '/') + '"'))

# ---------------------------------------------------------------- launch
$logFile = Join-Path $gameDir 'logs\latest.log'
if (Test-Path -LiteralPath $logFile) { Remove-Item -LiteralPath $logFile -Force }
$assetsDir = Join-Path $MinecraftHome 'assets'
$nativesDir = Join-Path $versionDir 'natives-windows-x86_64'
$clientArgs = @(
    '-Xmx3G', "-Djava.library.path=$nativesDir", "@$argFile", $versionJson.mainClass,
    '--username', $Username, '--version', $VersionName, '--gameDir', $gameDir,
    '--assetsDir', $assetsDir, '--assetIndex', $versionJson.assetIndex.id,
    '--accessToken', '0', '--userType', 'legacy', '--width', '854', '--height', '480',
    '--quickPlayMultiplayer', $ServerAddress)
Write-Step "launch client as $Username -> $ServerAddress"
$quoted = $clientArgs | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }
$proc = Start-Process -FilePath $Java -ArgumentList $quoted -WorkingDirectory $gameDir -WindowStyle Hidden -PassThru

$scanDone = [regex]'\[CTE\] \u626B\u63CF\u5B8C\u6210: (.+)'
$failures = @(
    'Unknown custom packet payload: servux:litematics',
    'ClassCastException',
    'Mixin apply failed',
    'Encountered an unexpected exception')
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$movedWindow = $false
$result = $null
$failure = $null
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 2
    if (-not $movedWindow) {
        $proc.Refresh()
        if ($proc.MainWindowHandle -ne [IntPtr]::Zero) {
            [void][CteTest.Win]::SetWindowPos($proc.MainWindowHandle, [IntPtr]::Zero, -32000, -32000, 854, 480, 0x0010)
            $movedWindow = $true
        }
    }
    if ($proc.HasExited) { $failure = "client exited early (code $($proc.ExitCode))"; break }
    $text = Read-Shared $logFile
    foreach ($pattern in $failures) {
        if ($text.Contains($pattern)) { $failure = "log contains: $pattern"; break }
    }
    if ($failure) { break }
    $match = $scanDone.Match($text)
    if ($match.Success) { $result = $match.Groups[1].Value; Start-Sleep -Seconds 3; break }
}

$text = Read-Shared $logFile
Write-Step 'relevant log lines'
$text -split "`r?`n" | Where-Object { $_ -match '\[CTE\]|servux:litematics|[Ss]ervux[A-Za-z]*Handler|receiveServuxMetadata|ClassCastException' } |
    Select-Object -Last 40 | ForEach-Object { Write-Host "  $_" }

if (-not $KeepClient -and -not $proc.HasExited) { Stop-Process -Id $proc.Id -Force }

if ($failure) { Write-Host "FAIL ($mode): $failure" -ForegroundColor Red; exit 1 }
if (-not $result) { Write-Host "FAIL ($mode): no scan result within ${TimeoutSeconds}s" -ForegroundColor Red; exit 1 }
Write-Host "PASS ($mode): $result" -ForegroundColor Green
exit 0
