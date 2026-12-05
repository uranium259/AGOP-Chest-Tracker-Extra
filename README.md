# AGOP-Chest-Tracker-Extra (0.3.0)

Minecraft **1.21.1 / Fabric** 客户端模组：**直连 Servux 协议**扫描附近容器，把结果写入
[ChestTracker](https://github.com/JackFred2/ChestTracker) 的记忆库（MemoryBank）。

> **定位**：ChestTracker 的数据源插件，不重复实现索引/搜索界面/世界高亮。
> 服务器上不需要打开容器，本模组就能把容器内容变成 ChestTracker 可搜索、可高亮的记录。

## Litematica 共存（0.3.0）

0.3.0 起可以与 Litematica 同时安装：本模组常驻 `servux:litematics` 的 receiver，
把每个包同时交给自己和 Litematica；Litematica 注销 receiver 时不再导致 Servux 停止发包。
0.2.0 及更早版本同装时扫描结果为 0。根因与实现见
**[docs/LITEMATICA-INCOMPATIBILITY.md](docs/LITEMATICA-INCOMPATIBILITY.md)**。

## 架构红线

- 数据通道**只**用 `servux:litematics` 直连协议；不依赖 Litematica 的
  `EntitiesDataStorage`，不使用 malilib / 投影渲染。
- 与 Litematica 共存只通过 Fabric API 层的通道共享实现，不引用 Litematica 的类。
- 搜索、列表、世界描边、潜影盒预览全部由 ChestTracker 提供（LGPL-3.0，运行时依赖）。
- 本仓库只维护：Servux 协议客户端、NBT→ItemStack、扫描会话、ChestTracker 写入桥、命令与无头测试。

## 功能

- **F7 / `/cte scan`**：按区块请求 Servux 方块实体 NBT（半径默认 32）。
- **解析槽位**：箱子/潜影盒/木桶等容器的 `Items`，保留潜影盒的 `minecraft:container` 组件。
- **写入 ChestTracker**：每个容器生成一条 Memory，`MemoryBank.addMemory(维度, 坐标, memory)`；
  之后在 ChestTracker 里搜索、看高亮、看内容都与手动记录一致。
- **双箱合并**：`type=left/right` 且相邻、朝向互补的两个箱子合并为一条 Memory，
  避免同一容器被记录两次。
- **失效清理**：扫描干净回包时，客户端已确认方块不再是同类容器则删除旧 Memory
  （修复 ChestTracker 被挖掉的容器仍能搜到的问题）。
- **自动扫描**：进服且 ChestTracker 记忆库加载后，每个维度自动扫描一次。
- **`/cte debug`**：直连握手、区块请求、写入统计。
- 不提供自研 F9 界面 / 世界描边；容器界面内的目标格高亮留给后续版本。

## 命令

| 命令 | 作用 |
| --- | --- |
| `/cte` | 显示帮助 |
| `/cte scan` | 扫描附近容器并写入 ChestTracker（等同于 F7） |
| `/cte debug` | 握手/扫描/写入诊断 |
| `/cte save` | 保存并卸载 ChestTracker 记忆库（测试用） |

配置：`config/cte-chest-checker.json`（模组 id 未变，保持升级兼容）。

## 构建（离线，无 Gradle）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -SkipRemap
```

首次构建不加 `-SkipRemap` 会花 3–5 分钟把 MC jar 重映射为 intermediary；之后可复用
`build/mc-intermediary`。产物：`build/agop-chest-tracker-extra-0.3.0.jar`。
需要客户端已安装 ChestTracker ≥ 2.6.0、Fabric API。

`build.ps1` 会跑 `tools/VerifyJar`（静态链接校验）和 `tools/ModMetadataCheck`
（用 Fabric Loader 自己的解析器校验 `fabric.mod.json`/依赖，离线）。

## 无头测试

见 [docs/headless-testing.md](docs/headless-testing.md)：

1. `tests/protocol_bot/`：Python 协议机器人直连本地 Fabric + Servux 服务器，
   完成登录/配置阶段，发 Servux 请求并断言返回 NBT（完全无窗口，不启动客户端）。
2. `tests/client_selftest/run.ps1`：隐藏窗口的真实客户端自测。它会把
   `build/agop-chest-tracker-extra-<version>.jar` 装进 `test-client/mods`（旧 jar 移出并校验
   `fabric.mod.json` 版本）、轮转 `client/logs/latest.log` 只接受本次日志、隐藏启动客户端并
   移到屏幕外、RCON 等待进服、PostMessage 发送 `/cte scan`，断言
   `[CTE] Servux 握手成功` 与 `[CTE] 扫描完成：`（容器数 > 0），再 `/cte save` 并校验新生成的
   ChestTracker NBT；失败时打印缺失断言 + 日志尾部，退出码非 0。
   同一客户端目录只允许一个自测并发（`logs/selftest.lock`）；共享机器上其它客户端的窗口/会话会被忽略，
   `-KickExisting` 仅在确认是残留会话时才会踢人（默认不踢）。

```powershell
cd fk-chest-checker
# 静态自检（不启动、不改文件）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1 -DryRun
# 完整自测（需本地测试服务器）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\client_selftest\run.ps1
```

> 不存在 `-Dfkchest.selftest=true` 之类的 JVM 属性：客户端模组没有自测模式，
> 脚本通过 `/cte scan`、`/cte save` 聊天命令驱动真实客户端。固定路径/用户名限制与退出码
> 见上面的文档。

## 文档

- [Litematica 共存说明](docs/LITEMATICA-INCOMPATIBILITY.md)
- [全套实现路径](docs/implementation-plan.md)（历史施工图，命令已改为 `/cte`）
- [架构](docs/architecture.md)
- [Servux 协议](docs/servux-protocol.md)
- [无头测试](docs/headless-testing.md)

## 状态

- `0.3.0`：与 Litematica 共存。隔离客户端实测（不装 / 装且同步关闭 / 装且同步开启）均为
  `容器 17，写入 16`；同步开启时 Litematica 也正常收到 Servux 数据。
- `0.2.0`：在 0.1.1 验证过的扫描/双箱/清理/自动扫描之上，**移除 Litematica 共存代码**，
  改名为 AGOP-Chest-Tracker-Extra，命令统一为 `/cte`。构建、VerifyJar、ModMetadataCheck 通过。
- `0.1.1`（未单独发布）：双箱合并、失效清理、自动扫描已在本地服务器验证：
  - `容器 8（双箱合并 1），写入 7`；
  - 删除方块后 `容器 7，写入 6，清理失效 1`；
  - 进服自动扫描先于手动命令执行。
- `0.1.0`：首个可用版本，直连 Servux 握手 `protocolVersion=1`，25 区块扫描 5 个容器，
  写入 5 条 Memory；协议机器人 13/13 PASS。
- 已知限制：容器界面内目标物品格高亮未实现。
