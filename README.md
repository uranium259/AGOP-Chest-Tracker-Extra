# FK Chest Checker (0.1.0)

Minecraft **1.21.1 / Fabric** 客户端模组：**直连 Servux 协议**扫描附近容器，把结果写入
[ChestTracker](https://github.com/JackFred2/ChestTracker) 的记忆库（MemoryBank）。

> **定位**：ChestTracker 的数据源插件，不重复实现索引/搜索界面/世界高亮。
> 服务器上不需要打开容器，本模组就能把容器内容变成 ChestTracker 可搜索、可高亮的记录。

## 架构红线

- 数据通道**只**用 `servux:litematics` 直连协议；不依赖 Litematica 的
  `EntitiesDataStorage`，不使用 malilib / 投影渲染。
- 搜索、列表、世界描边、潜影盒预览全部由 ChestTracker 提供（LGPL-3.0，运行时依赖）。
- 本仓库只维护：Servux 协议客户端、NBT→ItemStack、扫描会话、ChestTracker 写入桥、命令与无头测试。

## 功能（目标）

- **F7 / `/fk scan`**：按区块请求 Servux 方块实体 NBT（半径默认 32）。
- **解析槽位**：箱子/潜影盒/木桶等容器的 `Items`，保留潜影盒的 `minecraft:container` 组件。
- **写入 ChestTracker**：每个容器生成一条 Memory，`MemoryBank.addMemory(维度, 坐标, memory)`；
  之后在 ChestTracker 里搜索、看高亮、看内容都与手动记录一致。
- **`/fk debug`**：直连握手、区块请求、写入统计。
- 不再提供自研 F9 界面 / 世界描边（0.2 再评估“容器界面内目标格子高亮”）。

## 构建（离线，无 Gradle）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -SkipRemap
```

产物：`build/fk-chest-checker-0.1.0.jar`；需要客户端已安装 ChestTracker ≥ 2.6.0。

## 无头测试

见 [docs/headless-testing.md](docs/headless-testing.md)：

1. `tests/protocol_bot/`：Python 机器人直连本地 Fabric 服务器，完成登录/配置阶段，
   发 Servux 请求并断言返回 NBT（完全无窗口）。
2. `-Dfkchest.selftest=true`：隐藏窗口客户端自测，自动扫描并断言 ChestTracker Memory。

## 文档

- [全套实现路径](docs/implementation-plan.md)（施工图 / 验收口径）
- [架构](docs/architecture.md)
- [Servux 协议](docs/servux-protocol.md)
- [无头测试](docs/headless-testing.md)

## 状态

- `0.1.0`：**本地服务器端到端验证通过**（2026-12-03）：
  - 直连 Servux 握手 `protocolVersion=1`；
  - 25 区块扫描，解析 5 个容器（含含潜影盒的箱子）；
  - 5 条 Memory 写入 ChestTracker，`/fk save` 后记忆库 NBT 中可检出
    `netherite_block` / `smooth_stone` / `shulker_box` / `minecraft:overworld`；
  - 无头协议机器人：13/13 断言 PASS（`tests/protocol_bot/report.json`）；
  - 隐藏窗口客户端自测：PASS（`tests/client_selftest/run.ps1`，窗口移到屏幕外）。
- 待办：容器界面内“目标物品格高亮”（0.2，需读取 ChestTracker 当前搜索目标）、
  更完整的失败路径断言、Modrinth 发布准备。
