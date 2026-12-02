# FK Chest Checker (AGOP Container Index) 0.1

Minecraft **1.21.1 / Fabric** 客户端模组：**直连 Servux 协议**扫描附近容器，建立独立容器索引，
支持查询、世界内描边高亮、容器界面格子高亮与容器内容预览。

> **架构红线（0.1 起）**
> - 数据通道**只**使用 `servux:litematics` 直连协议，不再依赖 Litematica 的
>   `EntitiesDataStorage` / Servux handler，也不依赖 malilib。
> - 世界高亮使用 **Fabric 原生渲染事件**（`WorldRenderEvents`），不再使用 Litematica 的
>   投影渲染/`RenderEventHandler`。
> - 容器界面格子高亮使用 Mixin 注入 `HandledScreen.render` 的 `TAIL`，保证画在容器背景和物品之上。
> - 依赖仅：`fabricloader`、`minecraft`、`java`、`fabric-api`。

## 功能

- **F7 / `/ci scan`**：向附近区块发送 Servux `BulkEntityRequest`，取回方块实体 NBT（含槽位与嵌套组件）。
- **独立索引**：按服务器 + 维度持久化到 `config/fk-chest-checker/<server>/<dimension>.json`，
  记录每个容器的槽位内容（`slots`）和槽位内潜影盒/收纳袋内容（`nestedSlots`）。
- **`/ci find <物品>`**：按 id / 英文名 / 中文名片段查询，高亮所在容器并设置格子高亮目标。
- **F9 界面**：ChestTracker 风格图标网格；右侧容器列表 + 底部 9 列容器内容预览，
  悬停潜影盒格子可展开其内部槽位。
- **容器格子高亮**：打开任意容器界面时，目标物品格金色描边；内含目标物品的潜影盒格紫色描边。
- **`/ci slots`**：诊断当前打开容器界面的槽位/嵌套内容。

## 构建（离线，无 Gradle）

本仓库按当前机器环境使用离线构建脚本（复用本机 Minecraft/Fabric 库）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -SkipRemap
```

产物：`build/fk-chest-checker-0.1.0.jar`。安装到客户端 `mods/` 后重启游戏。

## 无头测试

见 [docs/headless-testing.md](docs/headless-testing.md)：

1. `tests/protocol_bot/`：Python 协议机器人，直连本地 Fabric 服务器，完成登录/配置阶段，
   发送 Servux metadata + bulk 请求并校验返回 NBT（完全无窗口）。
2. `-Dfkchest.selftest=true`：真实客户端自测模式（窗口不可见/在屏幕外），自动执行扫描、
   索引校验、打开容器并校验格子高亮像素，输出 `build/selftest-report.json`。

## 目录

```
src/main/java/world/agop/chestindex/
  core/       纯 Java：索引模型、NBT 解析、Servux 协议编解码
  client/     Fabric 客户端集成：网络、渲染、命令、GUI
tests/        无头测试（协议机器人 + 自测脚本）
docs/         架构、协议、测试说明
```

## 版本

- `0.1.0`：直连 Servux 全功能重写（进行中）。
