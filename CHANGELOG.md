# Changelog

## 0.1.0 — 2026-12-03

首个可用版本：以 ChestTracker 为底座的 Servux 数据源插件。

### Added

- 直连 `servux:litematics` 协议：metadata 握手、`BulkEntityRequest`、S2C 11 分片重组；
- 方块实体 NBT 解析：`Items` 槽位、潜影盒 `minecraft:container` 嵌套组件；
- `NBT → ItemStack`：去掉 `Slot` 后用 `ItemStack.fromNbt(world registries)` 解码；
- 写入 ChestTracker：`MemoryBuilder.create(...).inContainer(...).build()` +
  `MemoryBank.addMemory(维度, 坐标, memory)`；
- 命令 `F7` / `/fk scan`、`/fk debug`、`/fk save`（保存并卸载记忆库，便于测试）；
- 半径/超时配置 `config/fk-chest-checker.json`。

### Removed

- Litematica / malilib 依赖与运行路径；
- 自研容器索引 JSON、F9 搜索界面、世界描边、容器格子高亮（搜索/高亮/预览改由 ChestTracker 提供）。

### Verified

- 本地 Fabric 1.21.1 + Servux 0.3.17：握手 `version=1`，25 区块扫描解析 5 个容器，
  写入 5 条 Memory，`/fk save` 后 NBT 含 `netherite_block`/`smooth_stone`/`shulker_box`；
- `tests/protocol_bot`：13/13 断言 PASS；
- `tests/client_selftest/run.ps1`：隐藏窗口客户端自测 PASS。

### Known issues

- 与 Litematica 同装时共享 `servux:litematics` payload 类型，尚未做共存检测/转发（计划 0.1.1）；
- 容器界面内目标物品格高亮未实现（计划 0.2.0，需接入 ChestTracker 当前搜索目标）。
