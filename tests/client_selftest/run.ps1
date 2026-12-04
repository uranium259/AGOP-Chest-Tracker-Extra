# AGOP-Chest-Tracker-Extra - hidden-window client self-test (0.1.0)
#
# 用法（本地服务器需已启动，或在 -StartServer 下自动启动）：
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\run.ps1
#
# 流程：关闭旧测试客户端 -> 启动隔离客户端 -> 窗口移到屏幕外 -> 等待进服
#       -> 发送 /cte scan -> 发送 /cte save -> 校验 ChestTracker 记忆库 NBT。
# 不抢占前台、不使用真实鼠标键盘；窗口创建后立即移到屏幕外。

param(
    [string]$ClientDir = 'C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\agop-container-index\build\test-client',
    [string]$ServerDir = 'C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\agop-container-index\test-server',
    [int]$TimeoutSeconds = 240,
    [switch]$StartServer
)

$ErrorActionPreference = 'Stop'

function Write-Step($msg) { Write-Host "== $msg" -ForegroundColor Cyan }

function Log-Text([string]$path) {
    if (-not (Test-Path $path)) { return '' }
    $fs = New-Object IO.FileStream($path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
    try {
        $ms = New-Object IO.MemoryStream
        $fs.CopyTo($ms)
        $bytes = $ms.ToArray()
        $ms.Dispose()
        return [Text.Encoding]::UTF8.GetString($bytes)
    } finally { $fs.Close() }
}

function Send-Cmd([IntPtr]$hwnd, [string]$text) {
    [void][Win32.U]::PostMessage($hwnd, 0x0100, [IntPtr]0x54, [IntPtr]::Zero)  # T
    [void][Win32.U]::PostMessage($hwnd, 0x0101, [IntPtr]0x54, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 500
    foreach ($ch in $text.ToCharArray()) {
        [void][Win32.U]::PostMessage($hwnd, 0x0102, [IntPtr][int]$ch, [IntPtr]1)
    }
    Start-Sleep -Milliseconds 200
    [void][Win32.U]::PostMessage($hwnd, 0x0100, [IntPtr]0x0D, [IntPtr]::Zero)
    [void][Win32.U]::PostMessage($hwnd, 0x0101, [IntPtr]0x0D, [IntPtr]::Zero)
}

Add-Type -Namespace Win32 -Name U -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
[DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int cx, int cy, uint flags);
'@

function Get-MinecraftWindow() {
    $p = Get-Process java -ErrorAction SilentlyContinue |
        Where-Object { $_.MainWindowTitle -like 'Minecraft*' } |
        Select-Object -First 1
    if ($p) { return $p }
    return $null
}

# 1. 关闭旧测试客户端
Write-Step 'stop old test client'
$old = Get-MinecraftWindow
if ($old) { Stop-Process -Id $old.Id -Force; Start-Sleep -Seconds 3 }

# 2. 本地服务器
Write-Step 'check local server'
$rconOk = $false
try {
    $out = & python (Join-Path $ServerDir 'rcon.py') 'list' 2>&1 | Out-String
    $rconOk = ($out -match 'players online')
} catch { $rconOk = $false }
if (-not $rconOk) {
    if (-not $StartServer) {
        Write-Host 'server is not running; start it first (or pass -StartServer)' -ForegroundColor Red
        exit 2
    }
    Start-Process powershell -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $ServerDir 'start-server.ps1')) -WorkingDirectory $ServerDir
    Start-Sleep -Seconds 25
}

# 3. 启动客户端并移到屏幕外
Write-Step 'launch test client'
Start-Process -FilePath (Join-Path $ClientDir 'launch.bat') -WorkingDirectory $ClientDir -WindowStyle Hidden
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$hwnd = [IntPtr]::Zero
while ((Get-Date) -lt $deadline -and $hwnd -eq [IntPtr]::Zero) {
    Start-Sleep -Seconds 2
    $p = Get-MinecraftWindow
    if ($p -and $p.MainWindowHandle -ne 0) {
        $hwnd = $p.MainWindowHandle
        [void][Win32.U]::SetWindowPos($hwnd, [IntPtr]::Zero, -3200, 0, 1280, 720, 0x0010 -bor 0x0004)
        Write-Host "client window moved off-screen: $hwnd"
    }
}
if ($hwnd -eq [IntPtr]::Zero) { Write-Host 'client window not found' -ForegroundColor Red; exit 3 }

# 4. 等待进服（看到玩家名）
Write-Step 'wait for join'
$joined = $false
while ((Get-Date) -lt $deadline -and -not $joined) {
    Start-Sleep -Seconds 5
    try {
        $out = & python (Join-Path $ServerDir 'rcon.py') 'list' 2>&1 | Out-String
        if ($out -match 'uranium_hydrogen' -or $out -match 'fkbottest') { $joined = $true }
    } catch { }
}
if (-not $joined) { Write-Host 'client did not join the local server' -ForegroundColor Red; exit 4 }

# 5. 扫描
Write-Step 'send /cte scan'
Send-Cmd $hwnd '/cte scan'
Start-Sleep -Seconds 10
$log = Join-Path $ClientDir 'logs\latest.log'
$text = Log-Text $log
if ($text -notmatch '\[FK\]' -or $text -notmatch 'ChestTracker') {
    Write-Host 'expected [CTE] log lines not found' -ForegroundColor Red
    exit 5
}

# 6. 保存记忆库
Write-Step 'send /cte save'
Send-Cmd $hwnd '/cte save'
Start-Sleep -Seconds 3

# 7. 校验 ChestTracker NBT（物品 id 均为 ASCII，无需解析中文）
Write-Step 'verify ChestTracker memory bank'
$nbt = Get-ChildItem (Join-Path $ClientDir 'chesttracker') -Recurse -File -Filter '*.nbt' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $nbt) { Write-Host 'no ChestTracker .nbt found' -ForegroundColor Red; exit 6 }
$python = @"
import gzip, sys
data = open(r'$($nbt.FullName)', 'rb').read()
try:
    data = gzip.decompress(data)
except Exception:
    pass
need = [b'minecraft:overworld', b'netherite_block', b'smooth_stone']
missing = [n.decode() for n in need if n not in data]
print('nbt bytes', len(data), 'missing', missing)
sys.exit(1 if missing else 0)
"@
$py = Join-Path $env:TEMP 'fk_selftest_check.py'
Set-Content -LiteralPath $py -Value $python -Encoding UTF8
& python $py
if ($LASTEXITCODE -ne 0) { exit 7 }

Write-Host ''
Write-Host 'SELFTEST PASS' -ForegroundColor Green
exit 0
