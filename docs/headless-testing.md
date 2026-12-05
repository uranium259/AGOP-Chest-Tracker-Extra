# 无头测试（0.1.0 实测通过）

两个测试都要求本地 Fabric + Servux 服务器已启动（`agop-container-index/test-server`，
离线模式、RCON 25575/密码 agop）。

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
  - `(0,-60,11)` 箱子：slot0 钻石 ×3、slot5 潜影盒内含 `netherite_block` ×5、slot6 平滑石头 ×64、slot7 空潜影盒；
  - `(2,-60,12)` 潜影盒：下界合金块 ×5 + 钻石 ×7；
  - `(-2,-60,12)` 箱子：下界合金块 ×8。
- 报告写入 `report.json`；失败退出码非 0。

**2026-12-03 实测：13/13 PASS，exit 0。**

## 2. 隐藏窗口客户端自测

`tests/client_selftest/run.ps1`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1
```

流程：

1. 关闭旧的测试客户端进程；
2. 启动 `agop-container-index/build/test-client/launch.bat`；
3. 窗口创建后立即 `SetWindowPos(-3200,0)` 移到屏幕外；
4. 通过 RCON `list` 等待进服；
5. 用 `WM_KEYDOWN/WM_CHAR` 向该窗口发送 `/cte scan`、`/cte save`（不抢焦点、不动真实鼠标）；
6. 读取客户端日志确认 `[CTE]`/`ChestTracker`；
7. 解压最新 `chesttracker/**/*.nbt`，断言包含
   `minecraft:overworld`、`netherite_block`、`smooth_stone`。

**2026-12-03 实测：`SELFTEST PASS`，exit 0，nbt 1764 字节。**

## 3. Litematica 共存测试（0.3.0）

`tests/client_selftest/litematica_compat.ps1`：在 `build/test-client-compat/<mode>` 下启动独立客户端，
以离线 op `dick` 通过 `--quickPlayMultiplayer` 进入 `D:\Project\Clone\servux-test`（端口 25570）。

```powershell
# 无 Litematica
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\litematica_compat.ps1 -NoLitematica
# 有 Litematica，实体数据同步关闭（默认）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\litematica_compat.ps1
# 有 Litematica，实体数据同步开启（同时打开 Litematica debugLogging）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\litematica_compat.ps1 -EntityDataSync
```

可选参数：`-StartServer`（用 Java 21 启动测试服）、`-KeepClient`（结束后不关闭客户端）。

**2026-12-05 实测：三种场景均 PASS，均为「容器 17（空 3，双箱合并 1），写入 16」。**
同步开启场景下 Litematica 日志出现 `received METADATA from Servux` 与 `handleBulkEntityData`，
说明数据包已转发给 Litematica。

## 4. 服务器 fixture

测试容器由 RCON 预先写入（见 `test-server/setup-*.txt`）：

- 箱子 `(0,-60,11)`：钻石 ×3 + 3 个潜影盒（5 下界合金块 / 64 平滑石头 / 空）；
- 潜影盒 `(2,-60,12)`：下界合金块 ×5 + 钻石 ×7；
- 箱子 `(-2,-60,12)`：下界合金块 ×8。

## 5. 已知限制

- 客户端自测依赖本机固定路径与 `uranium_hydrogen` 离线用户名；
- 不校验 ChestTracker GUI 像素（0.1 不做容器格子高亮）；
- 服务器未运行时需先启动（或为 `run.ps1` 传 `-StartServer`）。
