# 无头测试

本仓库有两套测试，互不依赖，可按需运行：

1. `tests/protocol_bot/`：纯 Python 协议机器人，不启动 Minecraft 客户端，直接验证
   Servux 握手与返回的容器 NBT（CI 级回归，无窗口）；
2. `tests/client_selftest/run.ps1`：隐藏窗口的真实客户端自测，验证
   "客户端 → Servux → ChestTracker 写入"整条链路，并把结果保存为 NBT。

两者都要求本地 Fabric + Servux 测试服务器可用（默认
`agop-container-index/test-server`，离线模式，RCON `127.0.0.1:25575`，密码 `agop`）。
脚本不会自动下载任何东西；路径/依赖缺失时直接失败退出并打印期望值。

## 环境要求

- Windows + Windows PowerShell 5.1（`powershell.exe`，不需要 PowerShell 7）；
- JDK 21/22：`launch.bat`、`start-server.ps1` 中写死 `C:\Program Files\Java\jdk-22`，
  换机器需自行修改或改用 `-ClientDir`/`-ServerDir` 指向等价的启动器；
- Python 3.9+ 在 `PATH`（RCON 调用与 NBT/gzip 断言使用）；
- 已构建的模组 jar：`build/agop-chest-tracker-extra-<version>.jar`（由 `build.ps1` 产出）；
- 测试客户端的离线用户名是 `uranium_hydrogen`（`launch.bat --username`），
  脚本用 RCON `list` 等待同名玩家进服。

## 1. 协议机器人（无窗口）

`tests/protocol_bot/`（纯 Python 标准库，不启动 Minecraft）：

```powershell
cd fk-chest-checker\tests\protocol_bot
python bot.py --username fkbottest777
```

- 实现 1.21.1（协议 767）离线登录、配置阶段、Play、压缩帧、network NBT；
- 进服后先发 `minecraft:register` 声明 `servux:litematics`（否则 Fabric 服务端 `canSend` 为 false）；
- 发 C2S 2 metadata → 断言 `version == 1`；
- 对目标区块发 C2S 7 bulk，重组 S2C 11 分片，断言：
  - `(0,-60,11)` 箱子：slot0 钻石 ×3、slot5 潜影盒内含 `netherite_block` ×5、
    slot6 平滑石头 ×64、slot7 空潜影盒；
  - `(2,-60,12)` 潜影盒：下界合金块 ×5 + 钻石 ×7；
  - `(-2,-60,12)` 箱子：下界合金块 ×8。
- 报告写入 `report.json`；失败退出码非 0。

**2026-12-03 实测：13/13 PASS，exit 0**（证据：`tests/protocol_bot/report.json`，
`ok=true`，13 条断言）。该机器人只覆盖协议层，不启动客户端、不写 ChestTracker。

## 2. 隐藏窗口客户端自测

`tests/client_selftest/run.ps1`。**注意：本脚本没有任何特殊 JVM 属性开关**，尤其不存在
`-Dfkchest.selftest=true` 之类的属性——客户端模组本身没有自测模式。脚本用聊天命令
（`/cte scan`、`/cte save`）显式驱动真实客户端；"进服自动扫描"是模组自身的功能，
不是测试钩子。

### 脚本实际做了什么

1. 用 `client\logs\selftest.lock` 加锁：同一客户端目录同一时间只允许一个自测，
   避免并发运行互相抢窗口/抢日志；随后停止仍在运行的测试客户端——`launch.bat` 启动的
   `java` 进程本身没有 `--gameDir` 参数，所以脚本同时检查 `java`/`javaw` 命令行与父
   `cmd.exe` 命令行，只结束命令行指向本次 `-ClientDir` / `launch.bat` 的客户端，
   不会误杀共享机器上其它 Minecraft 实例；
2. 解析构建版本：从 `build.ps1` 读取 `$ModVersion`，找
   `build/agop-chest-tracker-extra-<version>.jar`，并交叉校验
   **文件名版本 = `build.ps1` 版本 = jar 内 `fabric.mod.json` 的 version**，
   modId 必须是 `fkchestchecker`，同时记录 SHA256；
3. 安装新 jar：把 mods 里所有旧 `agop-chest-tracker-extra-*.jar` / `fk-chest-checker-*.jar`
   **移动**到 `mods-disabled\selftest-<时间戳>\`（不删除），复制新 jar 进 mods，
   再校验 SHA256 且 mods 中恰好只有一个 AGOP 模组 jar。已经装好且 SHA 一致时跳过复制；
4. **轮转日志**：把 `client\logs\latest.log` 移到
   `client\logs\selftest-archive\<时间戳>-latest.log`，记录本次运行开始时间；
   此后只看本次运行新生成的日志。日志文件缺失或修改时间早于开始时间（< 开始时间 - 2 s）
   一律判失败，因此旧日志不可能再触发假 PASS；
5. 检查测试服务器：默认只检查 RCON 是否可达；加 `-StartServer` 时用
   `start-server.ps1` 隐藏启动并等待端口就绪；再用 RCON `list` 等到旧会话退出、
   `uranium_hydrogen` 名额可用。默认**不会踢人**：若该名字仍被占用（另一个客户端或
   残留会话），脚本会直接失败并提示只有显式加 `-KickExisting` 才会用 `/kick` 清掉它；
6. 隐藏启动客户端：先记下本次启动时刻，`Start-Process launch.bat -WindowStyle Hidden`
   启动；只接受**本次运行之后才启动**的 `Minecraft*` 窗口（共享机器上其它客户端/同名
   会话的窗口会被忽略，不会被移出屏幕也不会被注入按键），再用
   `SetWindowPos(SWP_NOACTIVATE|SWP_NOZORDER, -3200, 0)` 移到屏幕外，不抢焦点。
   客户端进程与 `Add-Type` 编译的临时目录都重定向到 `test-client\tmp`：本机用户的
   `%TEMP%` 对子进程不可写，否则 Voxy/RocksDB 解压原生库时会直接崩溃；
7. 等待**本次**客户端真正进服：要求 RCON `list` 含该玩家，且本次日志出现
   `Connecting to localhost, 25565`。只看玩家名会被共享机器上的同名会话/旧会话误判，
   脚本在“名字已在线但本次客户端还没连上”时会打印提示并继续等；进服后用
   `WM_KEYDOWN T` / `WM_CHAR` / `Enter` 向该窗口注入 `/cte scan`
   （PostMessage，不发真实鼠标键盘事件）；
8. 只轮询**本次日志**，以下四个断言全部满足才算 PASS：
   - 客户端 mod 列表包含 `- fkchestchecker <构建版本>`（确认加载的是新 jar）；
   - 出现 `[CTE] Servux 握手成功`；
   - 出现 `[CTE] 扫描完成：`（全角冒号；聊天栏回显或日志行均可）；
   - 能从 `[CTE] 扫描完成: 容器 <N>` 解析出 `N` 且 `N > 0`。

   发现 `[CTE] Servux 直连握手超时`、`[CTE] ChestTracker 记忆库尚未加载`、
   `[CTE] 注册 Servux payload 类型失败` 等致命标记会立即失败；若 30 s 内没有扫描行，
   会重发一次 `/cte scan`；
9. 发送 `/cte save`，找本次运行后新写入的 `chesttracker/**/*.nbt`（mtime 必须晚于
   运行开始时间），用 Python 解压 gzip 并断言包含
   `minecraft:overworld`、`netherite_block`、`smooth_stone`；
10. 失败时输出缺失的断言列表 + 本次日志尾部（最近 80 行，自动识别 UTF-8 / GBK 编码），
    并以非 0 退出；默认结束后关闭隐藏客户端（`-KeepClient` 保留用于人工观察）。

### 用法

```powershell
cd fk-chest-checker

# 只做静态校验，不启动客户端/服务器、不改任何文件（建议先跑）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -DryRun

# 只安装/校验 jar 到测试客户端 mods（要求客户端未运行），然后退出
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -InstallOnly

# 完整自测：服务器已启动时直接跑；需要脚本启动服务器时加 -StartServer
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -TimeoutSeconds 300 -ScanTimeoutSeconds 180
```

可选参数：`-ClientDir`、`-ServerDir`、`-BuildDir`、`-JarPath`（覆盖固定路径）、
`-PlayerName`、`-TimeoutSeconds`、`-ScanTimeoutSeconds`、`-KeepClient`、`-StartServer`、
`-KickExisting`（仅在确认是残留会话时）、`-DryRun`、`-InstallOnly`。
路径含中文/空格时用引号包住。

### 退出码

| 退出码 | 含义 |
| --- | --- |
| 0 | 全部断言通过 |
| 1 | 环境/静态校验失败（路径、Python、jar 版本/ID/SHA 不一致、另一个自测正在运行等） |
| 2 | 测试服务器不可用或启动失败 |
| 3 | 客户端窗口未出现，或客户端提前崩溃 |
| 4 | 客户端未进服（超时、会话被占用） |
| 5 | 本次日志断言失败（缺握手、缺扫描行、容器数不为正） |
| 6 | 本次运行没有产生新的 ChestTracker NBT |
| 7 | NBT 解压或内容断言失败 |

### 日志编码

`launch.bat` 使用 `-Dfile.encoding=COMPAT`，本机 `latest.log` 实际是 GBK/CP936。
脚本先尝试严格 UTF-8 解码，失败后回退 GBK，并在输出中注明本次读到的编码。
不要用普通文本编辑器默认编码直接 grep 中文断言，容易误判。

### 实测记录

实测（`run.ps1` 完整模式，2026-12-06 03:22:48 Asia/Shanghai 开始，退出码 0）：

- 构建/安装：`build.ps1` 的 `$ModVersion` = jar 文件名版本 = `fabric.mod.json` 版本 =
  `0.3.1`，SHA256 `912cc8e7e4c01c0eb8f299d4423bf2556e21a7f2f59a5239c732b7e4ba002df8`
  （旧 jar 已移到 `mods-disabled/`，mods 中只剩这一个 AGOP jar）；
- 本次日志（246304 字节，按 GBK/CP936 回退解码）包含：
  `[CTE] Servux 握手成功：protocolVersion=1，服务端=servux-fabric-1.21.1-0.3.17`
  与 `[CTE] 扫描完成: 容器 19（空 5，双箱合并 3），写入 16，失败 0，清理 0，
  无数据区块 23，方块实体 19，保存 成功（11ms），用时 0.251s`（`容器数 19 > 0`）；
- `/cte save` 后新写入 `chesttracker/multiplayer/localhost_25565.nbt`
  （642 字节 gzip / 4431 字节解压），Python 断言包含 `minecraft:overworld`、
  `netherite_block`、`smooth_stone`；
- 失败路径也实测过：Voxy/RocksDB 因用户 `%TEMP%` 不可写崩溃、旧客户端残留、同名会话
  误判、jar 版本/窗口/进服/日志断言缺失等情况，脚本均以非 0 退出并打印**缺失断言 + 本次
  日志尾部**，不会再用旧日志或“只看玩家名”造成假 PASS；
- 复现命令（需先启动 `test-server`）：

```powershell
cd fk-chest-checker
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -TimeoutSeconds 300 -ScanTimeoutSeconds 220
```

## 3. Litematica 共存测试（历史环境，当前机器不可复现）

`tests/client_selftest/litematica_compat.ps1` 保留在仓库中，但它依赖的环境**不在本机**：

- `agop-container-index/build/test-client-compat/<mode>` 下的独立客户端；
- 离线 op 用户名 `dick`、通过 `--quickPlayMultiplayer` 进入
  `D:\Project\Clone\servux-test`（端口 25570）的第二套测试服；
- 该测试服与 fixture。

因此本机无法复现，本文档不把旧的"三种场景 PASS"结果当作当前可验证结论。
要重跑需自备上述环境（或修改脚本里的固定路径），脚本参数保持原样：
`-NoLitematica`、`-EntityDataSync`、`-StartServer`、`-KeepClient`。

## 4. 服务器 fixture

测试容器由 RCON 预先写入（见 `test-server/setup-*.txt`）：

- 箱子 `(0,-60,11)`：钻石 ×3 + 3 个潜影盒（5 下界合金块 / 64 平滑石头 / 空）；
- 潜影盒 `(2,-60,12)`：下界合金块 ×5 + 钻石 ×7；
- 箱子 `(-2,-60,12)`：下界合金块 ×8。

客户端自测的"容器数 > 0"断言依赖这些容器；若 fixture 缺失，容器数可能为 0，
脚本会明确失败而不是弱化为 PASS。

## 5. 已知限制

- 客户端自测依赖固定路径与 `uranium_hydrogen` 离线用户名，换机器需用参数覆盖；
- 需要真实的桌面/GPU 会话：窗口虽隐藏并移出屏幕，但客户端仍要创建 GL 窗口，
  纯 headless 容器里无法运行；
- 需要客户端已安装 ChestTracker（≥ 2.6.0）与 Fabric API，且服务器装了 Servux；
- 不校验 ChestTracker GUI 像素，也不校验世界高亮（留给人工验收）；
- 服务器未运行时必须先用 `-StartServer` 或手动启动，否则退出码 2；
- 共享机器上可能同时有其它 Minecraft 客户端连着同一个测试服。脚本只接受本次启动的
  窗口、并校验本次日志的 `Connecting to localhost, 25565`，但两个客户端用同一玩家名
  仍会互相顶号；跑完整自测前请独占测试服/客户端目录；
- 客户端、`Add-Type`、NBT 校验脚本的临时文件都放在 `test-client\tmp`（用户 `%TEMP%`
  不可写时也能跑）；若该目录不可写同样会失败；
- 协议机器人只覆盖协议层，客户端自测才覆盖 ChestTracker 写入；两者不能互相替代。
