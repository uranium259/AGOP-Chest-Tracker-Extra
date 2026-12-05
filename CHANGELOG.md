# Changelog

## 0.3.1 — 2026-12-06

### Fixed

- 扫描完成后主动把 ChestTracker 记忆库落盘一次，避免扫完立即崩溃/退出时丢失整轮结果；
- 双箱只解析到一半时跳过写入并报告“半箱缺失”，不再把半箱当成完整容器写入；
- 客户端自测脚本清空日志、安装刚构建的 jar，并改用 `[CTE]` 标记，避免旧日志/旧 jar 假 PASS。

### Verified

- 构建/`VerifyJar`（16 类 / 1,639 引用，ERROR=0）/`ModMetadataCheck`（13 项）通过；
- 本地最小客户端 + Servux 0.3.17：`容器 19（空 5，双箱合并 3），写入 16，保存成功（8–17ms）`，落盘 NBT 在杀客户端后仍存在；
- 性能基线（19 容器）：`finish≈12–14ms`（write 2ms、save 11–12ms），最坏单 tick **30.9ms**；尚未做全量/按需对比测试。

## 0.3.0 — 2026-12-05

与 Litematica 投影共存。

### Added

- `network/ServuxChannel`：`servux:litematics` 通道共享层。装 Litematica 时借用它注册的 codec
  收发原始字节；本模组常驻分发 receiver，每个包同时交给本模组和 Litematica；
- `mixin/GlobalReceiverRegistryMixin`：把其它模组对该通道的注册/注销改为挂上/摘下下游，
  避免 Litematica 注销 receiver 时删掉本模组的 receiver 并让服务端停止发包；
- `/cte debug` 显示 `Litematica下游`；
- `tests/client_selftest/litematica_compat.ps1`：隔离客户端共存自测。

### Fixed

- 同装 Litematica 时 `Unknown custom packet payload: servux:litematics`、扫描 0 容器。
  根因见 `docs/LITEMATICA-INCOMPATIBILITY.md`。
- `build.ps1`：classpath 改用 argfile，避免 libraries 较多时超出 Windows 命令行长度。

## 0.2.0 — 2026-12-04

项目正式更名为 **AGOP-Chest-Tracker-Extra**，并明确放弃与 Litematica 共存。

### Changed

- 模组显示名改为 `AGOP-Chest-Tracker-Extra`；类 id 仍为 `fkchestchecker`，配置路径不变；
- 命令从 `/fk` 改为 `/cte`（`/cte scan|debug|save`），移除旧 `/fk`；
- 入口类 `ContainerIndexMod` → `ChestTrackerExtraMod`，命令类 `FkCommand` → `CteCommand`；
- 日志前缀统一为 `[CTE]`，日志名 `chest-tracker-extra`；
- jar 名改为 `agop-chest-tracker-extra-0.2.0.jar`；
- 元数据请求的版本/名称改为 `agop-chest-tracker-extra/0.2.0` / `AGOP-Chest-Tracker-Extra`。

### Removed

- `LitematicaCompat` 及所有 Litematica 共存分支（反射构造 payload、receiver 接管/转发、
  hybrid codec、`forceOwnPayload` 开关相关逻辑）；
- 对 Litematica / malilib 的任何引用：0.2.0 只注册本模组自己的 `ServuxPayload`。

### Added

- `docs/LITEMATICA-INCOMPATIBILITY.md`：现象、复现、已尝试方案、根因假设与待排查问题，
  供外部分析。

### Verified

- `build.ps1 -SkipRemap`：编译通过；
- `VerifyJar`：14 个类、1430 个引用，ERROR=0 / WARNING=0；
- 最小客户端（Fabric API + ChestTracker + YACL + Kotlin + 0.2.0）实机：进服自动扫描 25 区块，
  `容器 7（双箱合并 1），写入 6，失败 0，清理 23`；双箱合并/失效清理/自动扫描通过；
- `ModMetadataCheck`：PASS=13，FAIL=0（id/version/环境/入口点/依赖全部满足）。

### Known issues

- **不兼容 Litematica**：同装时客户端报 `Unknown custom packet payload: servux:litematics`，
  扫描 0 容器。原因与排查记录见 `docs/LITEMATICA-INCOMPATIBILITY.md`。
- 容器界面内目标物品格高亮未实现（延后）。

## 0.1.1 — 未单独发布

- 双箱合并：`type=left/right`、相邻、朝向互补的两个箱子合并为一条 Memory；
- 失效清理：干净回包、半径内、客户端已加载且方块类型已变的 Memory 删除；
- 自动扫描：进服、记忆库加载后每维度扫描一次；
- 本地服务器验证：`容器 8（双箱合并 1），写入 7`；
  删除方块后 `容器 7，写入 6，清理失效 1`；自动扫描先于手动命令。
- Litematica 共存尝试失败，未提交发布（详见 0.2.0 文档）。

## 0.1.0 — 2026-12-03

首个可用版本：以 ChestTracker 为底座的 Servux 数据源插件。

### Added

- 直连 `servux:litematics` 协议：metadata 握手、`BulkEntityRequest`、S2C 11 分片重组；
- 方块实体 NBT 解析：`Items` 槽位、潜影盒 `minecraft:container` 嵌套组件；
- `NBT → ItemStack`：去掉 `Slot` 后用 `ItemStack.fromNbt(world registries)` 解码；
- 写入 ChestTracker：`MemoryBuilder.create(...).inContainer(...).build()` +
  `MemoryBank.addMemory(维度, 坐标, memory)`；
- 命令 `F7` / `/cte scan`、`/cte debug`、`/cte save`（0.2.0 改为 `/cte`）；
- 半径/超时配置 `config/cte-chest-checker.json`。

### Removed

- Litematica / malilib 依赖与运行路径；
- 自研容器索引 JSON、F9 搜索界面、世界描边、容器格子高亮（搜索/高亮/预览改由 ChestTracker 提供）。

### Verified

- 本地 Fabric 1.21.1 + Servux 0.3.17：握手 `version=1`，25 区块扫描解析 5 个容器，
  写入 5 条 Memory，`/cte save` 后 NBT 含 `netherite_block`/`smooth_stone`/`shulker_box`；
- `tests/protocol_bot`：13/13 断言 PASS；
- `tests/client_selftest/run.ps1`：隐藏窗口客户端自测 PASS。
