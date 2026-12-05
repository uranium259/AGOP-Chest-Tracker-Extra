# AGOP-Chest-Tracker-Extra release helper (ASCII only).
#
# Thin Windows PowerShell wrapper for tools\gh_release.py.
# Full documentation and examples: docs\RELEASING.md
#
# Usage (run from anywhere):
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -DryRun
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 0.3.1
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 0.3.1 -Verify
#
# This wrapper never creates a tag or release by itself; it only forwards the
# switches below to the Python tool. Use -DryRun first.

[CmdletBinding()]
param(
    [string]$Version = '',
    [switch]$DryRun,
    [switch]$Verify,
    [switch]$Retag,
    [switch]$SkipSourceZip,
    [switch]$AllowDirty,
    [switch]$VerifyDownload,
    [string]$Name = '',
    [string]$TokenFile = '',
    [string]$Python = ''
)

$ErrorActionPreference = 'Stop'

$toolsDir = $PSScriptRoot
$repoRoot = Split-Path -Parent $toolsDir
$scriptPath = Join-Path $toolsDir 'gh_release.py'

if (-not (Test-Path -LiteralPath $scriptPath)) {
    throw "Missing release tool: $scriptPath"
}

function Resolve-PythonCommand([string]$explicit) {
    if ($explicit) {
        $command = Get-Command $explicit -ErrorAction SilentlyContinue
        if (-not $command) { throw "Python interpreter not found: $explicit" }
        return $explicit
    }
    foreach ($candidate in @('python', 'python3', 'py')) {
        $command = Get-Command $candidate -ErrorAction SilentlyContinue
        if ($command) { return $candidate }
    }
    throw 'Python 3 not found in PATH. Install Python 3.9+ or pass -Python <path-to-python.exe>.'
}

$pythonCommand = Resolve-PythonCommand $Python

$arguments = @($scriptPath)
if ($Version) { $arguments += @('--version', $Version) }
if ($DryRun) { $arguments += '--dry-run' }
if ($Verify) { $arguments += '--verify' }
if ($Retag) { $arguments += '--retag' }
if ($SkipSourceZip) { $arguments += '--skip-source-zip' }
if ($AllowDirty) { $arguments += '--allow-dirty' }
if ($VerifyDownload) { $arguments += '--verify-download' }
if ($Name) { $arguments += @('--name', $Name) }
if ($TokenFile) { $arguments += @('--token-file', $TokenFile) }

Push-Location $repoRoot
try {
    & $pythonCommand @arguments
    $exitCode = $LASTEXITCODE
    if ($null -eq $exitCode) { $exitCode = 0 }
}
finally {
    Pop-Location
}

exit $exitCode
