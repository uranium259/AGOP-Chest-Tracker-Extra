# AGOP Container Index - offline build script (ASCII only: Windows PowerShell 5.1 reads .ps1 as ANSI without BOM)
#
# No network / Gradle required. It reuses the files already present in the local Minecraft
# instance:
#   - Minecraft 1.21.1 client jar (official obfuscated names)
#   - tiny-remapper + mappingio embedded in Fabric Loader 0.20.1
#   - Fabric intermediary 1.21.1 mappings
#   - Fabric API / ChestTracker runtime jars
# It remaps the MC jar to the intermediary namespace, then compiles with javac and packages
# the mod jar manually with the JDK jar tool.
#
# Usage (run from the project root):
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -SkipRemap
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -SkipVerify
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -Install
#
# The build automatically runs the static link verifier (tools\VerifyJar.java) when present.
#
# First build takes 3-5 minutes (remaps 8000+ MC classes); incremental builds take seconds.

[CmdletBinding()]
param(
    [string]$MinecraftHome = 'C:\Users\Administrator\Desktop\.minecraft',
    [string]$InstanceDir = 'C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1',
    [string]$JdkDir = 'C:\Program Files\Java\jdk-22',
    [switch]$SkipRemap,
    [switch]$SkipVerify,
    [switch]$Install,
    [switch]$ForceInstall
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location $root

function Find-ChildFile([string]$dir, [string]$pattern, [string]$preferredPattern) {
    if (-not (Test-Path -LiteralPath $dir)) { throw "Directory not found: $dir" }
    # -Recurse so versioned library dirs like libraries\net\fabricmc\intermediary\1.21.1\*.jar are found.
    $preferred = Get-ChildItem -LiteralPath $dir -Recurse -File -Filter $preferredPattern -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($preferred) { return $preferred.FullName }
    $fallback = Get-ChildItem -LiteralPath $dir -Recurse -File -Filter $pattern -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($fallback) { return $fallback.FullName }
    throw "No file matching '$pattern' under $dir"
}

function Write-Step([string]$msg) {
    Write-Host ""
    Write-Host "== $msg ==" -ForegroundColor Cyan
}

function Invoke-Checked([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "Command failed (exit=$LASTEXITCODE): $exe $($arguments -join ' ')" }
}

$ModId = 'fkchestchecker'
$ModVersion = '0.3.0'
$JarName = "agop-chest-tracker-extra-$ModVersion.jar"

$JAVAC = Join-Path $JdkDir 'bin\javac.exe'
$JAVA = Join-Path $JdkDir 'bin\java.exe'
$JAR = Join-Path $JdkDir 'bin\jar.exe'
$LIB_DIR = Join-Path $MinecraftHome 'libraries'
$MODS_DIR = Join-Path $InstanceDir 'mods'
$MC_JAR = Find-ChildFile $InstanceDir '*.jar' '1.21.1.jar'
$INTERMEDIARY_JAR = Find-ChildFile (Join-Path $LIB_DIR 'net\fabricmc\intermediary') '*.jar' 'intermediary-1.21.1.jar'
$LOADER_JAR = Find-ChildFile (Join-Path $LIB_DIR 'net\fabricmc\fabric-loader') '*.jar' 'fabric-loader-*.jar'
$FABRIC_API_JAR = Find-ChildFile $MODS_DIR '*.jar' 'fabric-api-*.jar'
$CHESTTRACKER_JAR = Find-ChildFile $MODS_DIR '*.jar' '*chesttracker-*.jar'

$BUILD = Join-Path $root 'build'
$BUILD_TOOLS = Join-Path $BUILD 'tools'
$MC_INTERMEDIARY = Join-Path $BUILD 'mc-intermediary'
$API_MODULES = Join-Path $BUILD 'fabric-api-modules'
$CLASSES = Join-Path $BUILD 'classes'
$MAPPINGS_TINY = Join-Path $BUILD 'mappings.tiny'
$REMAP_MARKER = Join-Path $BUILD '.remap-done'
$OUT_JAR = Join-Path $BUILD $JarName

# ---------------------------------------------------------------- 0. preflight checks
Write-Step "Environment check"
foreach ($f in @($JAVAC, $JAVA, $JAR, $MC_JAR, $INTERMEDIARY_JAR, $LOADER_JAR, $FABRIC_API_JAR, $CHESTTRACKER_JAR)) {
    if (-not (Test-Path -LiteralPath $f)) { throw "Missing required file: $f" }
}
Write-Host "MC jar           = $MC_JAR"
Write-Host "Intermediary     = $INTERMEDIARY_JAR"
Write-Host "Fabric Loader    = $LOADER_JAR"
Write-Host "Fabric API       = $FABRIC_API_JAR"
Write-Host "ChestTracker     = $CHESTTRACKER_JAR"

New-Item -ItemType Directory -Force -Path $BUILD, $BUILD_TOOLS, $CLASSES | Out-Null

# ---------------------------------------------------------------- 1. extract intermediary mappings
if (-not (Test-Path -LiteralPath $MAPPINGS_TINY)) {
    Write-Step "Extract intermediary mappings"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($INTERMEDIARY_JAR)
    try {
        $entry = $zip.Entries | Where-Object { $_.FullName -eq 'mappings/mappings.tiny' } | Select-Object -First 1
        if (-not $entry) { throw "intermediary jar has no mappings/mappings.tiny" }
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $MAPPINGS_TINY, $true)
    } finally { $zip.Dispose() }
    Write-Host "Extracted: $MAPPINGS_TINY"
}

# ---------------------------------------------------------------- 2. compile the remap tool
$remapToolSource = Join-Path $root 'tools\RemapMinecraft.java'
$remapToolClass = Join-Path $BUILD_TOOLS 'RemapMinecraft.class'
$remapToolNeedsBuild = $true
if (Test-Path -LiteralPath $remapToolClass) {
    $remapToolNeedsBuild = (Get-Item $remapToolSource).LastWriteTimeUtc -gt (Get-Item $remapToolClass).LastWriteTimeUtc
}
if ($remapToolNeedsBuild) {
    Write-Step "Compile MC remap tool"
    $asmJars = Get-ChildItem -LiteralPath (Join-Path $LIB_DIR 'org\ow2\asm') -Recurse -File -Filter '*.jar' | ForEach-Object { $_.FullName }
    $toolCp = (@($LOADER_JAR) + $asmJars) -join ';'
    Invoke-Checked $JAVAC @('-J-Duser.language=en', '-encoding', 'UTF-8', '-cp', $toolCp, '-d', $BUILD_TOOLS, $remapToolSource)
    Write-Host "Remap tool compiled"
}

# ---------------------------------------------------------------- 3. remap MC jar to intermediary
$needRemap = -not (Test-Path -LiteralPath $MC_INTERMEDIARY)
if (-not $needRemap) {
    $classCount = (Get-ChildItem -LiteralPath $MC_INTERMEDIARY -Recurse -File -Filter '*.class' | Measure-Object).Count
    if ($classCount -lt 1000) { $needRemap = $true }
}
if (-not $SkipRemap -and $needRemap) {
    Write-Step "Remap Minecraft 1.21.1 -> intermediary (3-5 min on first run)"
    if (Test-Path -LiteralPath $MC_INTERMEDIARY) { Remove-Item -LiteralPath $MC_INTERMEDIARY -Recurse -Force }
    $asmJars = Get-ChildItem -LiteralPath (Join-Path $LIB_DIR 'org\ow2\asm') -Recurse -File -Filter '*.jar' | ForEach-Object { $_.FullName }
    $toolCp = (@($BUILD_TOOLS, $LOADER_JAR) + $asmJars) -join ';'
    Invoke-Checked $JAVA @('-cp', $toolCp, 'RemapMinecraft', $MAPPINGS_TINY, $MC_JAR, $MC_INTERMEDIARY, $LIB_DIR)
    Set-Content -LiteralPath $REMAP_MARKER -Value (Get-Date).ToString('o')
} elseif ($SkipRemap -and $needRemap) {
    throw "build\mc-intermediary missing or empty, but -SkipRemap was specified"
} else {
    Write-Step "Reusing existing MC intermediary classes (remap skipped)"
}

# ---------------------------------------------------------------- 4. extract Fabric API module jars
$needApi = -not (Test-Path -LiteralPath $API_MODULES) -or ((Get-ChildItem -LiteralPath $API_MODULES -File -Filter '*.jar' -ErrorAction SilentlyContinue | Measure-Object).Count -lt 10)
if ($needApi) {
    Write-Step "Extract Fabric API module jars"
    New-Item -ItemType Directory -Force -Path $API_MODULES | Out-Null
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($FABRIC_API_JAR)
    try {
        $n = 0
        foreach ($e in $zip.Entries) {
            if ($e.FullName -like 'META-INF/jars/*.jar') {
                $target = Join-Path $API_MODULES ([System.IO.Path]::GetFileName($e.FullName))
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $target, $true)
                $n++
            }
        }
        Write-Host "Extracted $n Fabric API modules"
    } finally { $zip.Dispose() }
}

# ---------------------------------------------------------------- 5. compile mod sources
Write-Step "Compile mod sources"
$sources = Get-ChildItem -LiteralPath (Join-Path $root 'src\main\java') -Recurse -File -Filter '*.java' | ForEach-Object { $_.FullName }
if ($sources.Count -eq 0) { throw 'No .java files under src\main\java' }
Write-Host "Java sources: $($sources.Count)"

$libJars = Get-ChildItem -LiteralPath $LIB_DIR -Recurse -File -Filter '*.jar' | ForEach-Object { $_.FullName }
$apiJars = Get-ChildItem -LiteralPath $API_MODULES -File -Filter '*.jar' | ForEach-Object { $_.FullName }
$cpParts = @($MC_INTERMEDIARY, $LOADER_JAR, $CHESTTRACKER_JAR) + $apiJars + $libJars
$cp = ($cpParts | Where-Object { $_ } | Select-Object -Unique) -join ';'

if (Test-Path -LiteralPath $CLASSES) { Remove-Item -LiteralPath $CLASSES -Recurse -Force }
New-Item -ItemType Directory -Force -Path $CLASSES | Out-Null

$srcArgFile = Join-Path $BUILD 'sources.txt'
# ASCII: Windows PowerShell 5.1 -Encoding UTF8 writes a BOM, which javac @argfile does not accept.
Set-Content -LiteralPath $srcArgFile -Value $sources -Encoding ASCII
# The classpath goes into an argfile too: large .minecraft\libraries trees exceed the Windows command-line limit.
$cpArgFile = Join-Path $BUILD 'classpath.txt'
[System.IO.File]::WriteAllText($cpArgFile, ('-cp' + [Environment]::NewLine + '"' + ($cp -replace '\\', '/') + '"'), (New-Object System.Text.UTF8Encoding($false)))
Invoke-Checked $JAVAC @('-J-Duser.language=en', '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '--release', '21', '-proc:none', "@$cpArgFile", '-d', $CLASSES, "@$srcArgFile")

# ---------------------------------------------------------------- 6. copy resources
Write-Step "Copy resources"
$resourceDir = Join-Path $root 'src\main\resources'
if (Test-Path -LiteralPath $resourceDir) {
    Get-ChildItem -LiteralPath $resourceDir -Force | Copy-Item -Destination $CLASSES -Recurse -Force
}
if (-not (Test-Path -LiteralPath (Join-Path $CLASSES 'fabric.mod.json'))) { throw 'fabric.mod.json missing' }

# ---------------------------------------------------------------- 7. package jar
Write-Step "Package jar"
if (Test-Path -LiteralPath $OUT_JAR) { Remove-Item -LiteralPath $OUT_JAR -Force }
Invoke-Checked $JAR @('--create', '--file', $OUT_JAR, '-C', $CLASSES, '.')

# ---------------------------------------------------------------- 8. static checks
Write-Step "Validate jar"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($OUT_JAR)
try {
    $entryNames = $zip.Entries | ForEach-Object { $_.FullName }
    if ($entryNames -notcontains 'fabric.mod.json') { throw 'jar has no fabric.mod.json' }
    $modEntry = $zip.Entries | Where-Object { $_.FullName -eq 'fabric.mod.json' } | Select-Object -First 1
    $reader = New-Object System.IO.StreamReader($modEntry.Open())
    try { $modJson = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Close() }
    if ($modJson.id -ne $ModId) { throw "fabric.mod.json id is not $ModId" }
    if ($modJson.version -ne $ModVersion) { throw "fabric.mod.json version is not $ModVersion" }
    $entrypoint = $modJson.entrypoints.client[0]
    $entrypointPath = ($entrypoint -replace '\.', '/') + '.class'
    if ($entryNames -notcontains $entrypointPath) { throw "entrypoint class missing in jar: $entrypointPath" }
    Write-Host "fabric.mod.json OK (id=$($modJson.id), version=$($modJson.version), entrypoint=$entrypoint)"
    Write-Host "jar entries: $($entryNames.Count)"
} finally { $zip.Dispose() }

$size = [math]::Round((Get-Item -LiteralPath $OUT_JAR).Length / 1KB, 1)
Write-Host ""
Write-Host "Build OK: $OUT_JAR ($size KB)" -ForegroundColor Green

# ---------------------------------------------------------------- 9. static link verification (VerifyJar, optional)
$verifySource = Join-Path $root 'tools\VerifyJar.java'
if (-not $SkipVerify -and (Test-Path -LiteralPath $verifySource)) {
    Write-Step "Static link verification (VerifyJar)"
    $verifyOut = Join-Path $BUILD 'verify-tool'
    $verifyClass = Join-Path $verifyOut 'VerifyJar.class'
    $needVerifyBuild = $true
    if (Test-Path -LiteralPath $verifyClass) {
        $needVerifyBuild = (Get-Item $verifySource).LastWriteTimeUtc -gt (Get-Item $verifyClass).LastWriteTimeUtc
    }
    $asmJars = Get-ChildItem -LiteralPath (Join-Path $LIB_DIR 'org\ow2\asm') -Recurse -File -Filter '*.jar' | ForEach-Object { $_.FullName }
    $gsonJar = Find-ChildFile (Join-Path $LIB_DIR 'com\google\code\gson') '*.jar' 'gson-*.jar'
    if ($needVerifyBuild) {
        New-Item -ItemType Directory -Force -Path $verifyOut | Out-Null
        $verifyCp = (@($asmJars) + @($gsonJar)) -join ';'
        Invoke-Checked $JAVAC @('-J-Duser.language=en', '-encoding', 'UTF-8', '--release', '21', '-proc:none', '-cp', $verifyCp, '-d', $verifyOut, $verifySource)
    }
    $runCp = (@($verifyOut) + $asmJars + @($gsonJar)) -join ';'
    & $JAVA '-Xmx3g' '-cp' $runCp 'VerifyJar' $OUT_JAR '--project-root' $root '--instance-dir' $InstanceDir '--minecraft-home' $MinecraftHome '--report' (Join-Path $BUILD 'verify-report.txt')
    if ($LASTEXITCODE -ne 0) { throw "VerifyJar reported errors (exit=$LASTEXITCODE); see build\verify-report.txt" }
    Write-Host "Static link verification PASS" -ForegroundColor Green
} elseif ($SkipVerify) {
    Write-Step "Static link verification skipped (-SkipVerify)"
}

# ---------------------------------------------------------------- 10. Fabric Loader metadata check (uses loader's own parser)
$metaSource = Join-Path $root 'tools\ModMetadataCheck.java'
if (-not $SkipVerify -and (Test-Path -LiteralPath $metaSource)) {
    Write-Step "Fabric Loader metadata check (ModMetadataCheck)"
    $metaOut = Join-Path $BUILD 'modmeta-check'
    $metaClass = Join-Path $metaOut 'ModMetadataCheck.class'
    $needMetaBuild = $true
    if (Test-Path -LiteralPath $metaClass) {
        $needMetaBuild = (Get-Item $metaSource).LastWriteTimeUtc -gt (Get-Item $metaClass).LastWriteTimeUtc
    }
    $metaCompileCp = (@($LOADER_JAR) + $libJars) -join ';'
    $metaCompileArgFile = Join-Path $BUILD 'modmeta-compile-cp.txt'
    Set-Content -LiteralPath $metaCompileArgFile -Value @('-cp', ('"' + ($metaCompileCp -replace '\\', '/') + '"')) -Encoding ASCII
    if ($needMetaBuild) {
        New-Item -ItemType Directory -Force -Path $metaOut | Out-Null
        Invoke-Checked $JAVAC @('-J-Duser.language=en', '-encoding', 'UTF-8', '--release', '21', '-proc:none', "@$metaCompileArgFile", '-d', $metaOut, $metaSource)
    }
    $metaRunCp = (@($metaOut, $LOADER_JAR) + $libJars) -join ';'
    $metaRunArgFile = Join-Path $BUILD 'modmeta-run-cp.txt'
    Set-Content -LiteralPath $metaRunArgFile -Value @('-cp', ('"' + ($metaRunCp -replace '\\', '/') + '"')) -Encoding ASCII
    & $JAVA '-Dfile.encoding=UTF-8' '-Dstdout.encoding=UTF-8' "@$metaRunArgFile" 'ModMetadataCheck' $root $OUT_JAR '0.20.1' $MODS_DIR $InstanceDir
    if ($LASTEXITCODE -ne 0) { throw "ModMetadataCheck failed (exit=$LASTEXITCODE)" }
    Write-Host "Fabric Loader metadata check PASS" -ForegroundColor Green
}

# ---------------------------------------------------------------- 11. optional install
if ($Install) {
    Write-Step "Install to mods directory"
    # 重要：绝不能在游戏运行时替换 jar。Fabric Loader 会一直持有 jar 的 ZipFile，
    # 覆盖写入会让它读到半写状态（ZipException: invalid LOC header），表现为随机类加载失败。
    # 注意：沙箱/权限受限时 Get-Process 可能看不到游戏 java 进程，所以再用 latest.log 的新鲜度兜底。
    $running = Get-Process -Name 'javaw', 'java' -ErrorAction SilentlyContinue
    $logFile = Join-Path $InstanceDir 'logs\latest.log'
    $logFresh = $false
    $logAgeSeconds = 0
    if (Test-Path -LiteralPath $logFile) {
        $logAgeSeconds = ((Get-Date) - (Get-Item -LiteralPath $logFile).LastWriteTime).TotalSeconds
        $logFresh = $logAgeSeconds -lt 120
    }
    if (-not $ForceInstall -and ($running -or $logFresh)) {
        throw ("Refusing to replace the mod jar: the game looks like it is still running " +
               "(java process found: $([bool]$running); latest.log written $([int]$logAgeSeconds)s ago). " +
               "Close Minecraft completely first, or pass -ForceInstall if you are sure it is closed.")
    }
    $target = Join-Path $MODS_DIR $JarName
    # 清理旧版本 jar，避免同一个 mod id 被加载两次。
    # 用 -Path 的通配符路径（-LiteralPath + -Filter 在部分环境下可能枚举不到文件）。
    @(
        Get-ChildItem -Path (Join-Path $MODS_DIR 'fk-chest-checker-*.jar') -File -ErrorAction SilentlyContinue
        Get-ChildItem -Path (Join-Path $MODS_DIR 'agop-chest-tracker-extra-*.jar') -File -ErrorAction SilentlyContinue
    ) |
        Where-Object { $_.FullName -ne $target } |
        ForEach-Object {
            try {
                Remove-Item -LiteralPath $_.FullName -Force -ErrorAction Stop
                Write-Host "Removed old jar: $($_.Name)" -ForegroundColor Yellow
            } catch {
                throw "Failed to remove old jar $($_.Name): $($_.Exception.Message)"
            }
        }
    Copy-Item -LiteralPath $OUT_JAR -Destination $target -Force
    # 安装后强校验：必须只剩当前版本这一个 agop jar。
    $remaining = @(
        Get-ChildItem -Path (Join-Path $MODS_DIR 'agop-chest-tracker-extra-*.jar') -File -ErrorAction SilentlyContinue
        Get-ChildItem -Path (Join-Path $MODS_DIR 'fk-chest-checker-*.jar') -File -ErrorAction SilentlyContinue
    )
    if ($remaining.Count -ne 1 -or $remaining[0].FullName -ne $target) {
        throw "Install verification failed: expected only $JarName in mods, found: $(($remaining | ForEach-Object { $_.Name }) -join ', ')"
    }
    $srcHash = (Get-FileHash -LiteralPath $OUT_JAR -Algorithm SHA256).Hash
    $dstHash = (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash
    if ($srcHash -ne $dstHash) { throw "Installed jar hash mismatch: $dstHash" }
    Write-Host "Copied to: $target (sha256=$dstHash)" -ForegroundColor Green
}

Write-Host ""
Write-Host "Next: in game press F7 (or /cte scan) to scan containers into ChestTracker."
Write-Host "Log: $InstanceDir\logs\latest.log (search for chest-tracker-extra)"

