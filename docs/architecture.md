# 架构（0.1）

## 目标

一个**不依赖投影（Litematica）**的客户端容器索引模组：

1. 用 `servux:litematics` 直连协议从服务器取回方块实体 NBT；
2. 本地解析成槽位级容器索引（含潜影盒/收纳袋嵌套内容）；
3. 用 Fabric 原生能力完成查询、世界描边、容器格子高亮、内容预览。

## 分层

```
core/    纯 Java（不 import Minecraft / Fabric）——可被无头测试直接调用
  model/       ContainerEntry、SlotStack、DimensionIndex、IndexStore(JSON)
  nbt/         轻量 NBT 读写（network NBT，1.21.1 组件结构）
  servux/      Servux 包编解码、分片重组、请求/响应状态机
  search/      查询、匹配、聚合

client/  Fabric 客户端（只做 I/O 与渲染，不含业务规则）
  network/     Fabric payload 收发、连接生命周期
  render/      WorldRenderEvents 世界描边、HandledScreen Mixin 格子高亮
  gui/         F9 搜索界面（图标网格 + 容器列表 + 内容预览）
  command/     /ci 命令、Tab 补全
  index/       把 core 索引落到 config 目录、按 tick 驱动扫描
```

**关键点**：业务/协议逻辑全部在 `core`，`client` 只做适配，因此无头测试可以直接测 `core`。

## 数据流

```
F7 / /ci scan
  → client.command / keybind
  → client.index.ScanSession
      → core.servux.BulkRequest(chunk, minY, maxY)
      → client.network 发送 servux:litematics C2S(7)
  ← 服务端 S2C(11) 分片
      → core.servux.SplitReassembler
      → core.nbt 解析 BulkEntityReply
      → core.model.ContainerEntry（slots + nestedSlots + 聚合 items）
      → client.index.IndexStore 持久化 JSON
查询 / 世界高亮 / 格子高亮 / GUI 全部读同一份索引
```

## 渲染

### 世界描边

- 使用 Fabric `WorldRenderEvents`（`fabric-rendering-v1`）。
- 在实体/半透明之后取 `MatrixStack`，按相机位置平移，用 `RenderLayer.getLines()` 的
  `VertexConsumer` 画 12 条边；不引入任何投影/原理图渲染库。
- 颜色、持续时间、最大数量与旧版一致（金色、30 秒、最多 512 个）。

### 容器界面格子高亮

- Mixin：`@Mixin(HandledScreen.class)` 注入 `render(...)` 的 `TAIL`。
  原因：`HandledScreen.render` 先调用 `super.render`（Fabric `ScreenEvents.afterRender`
  在这个位置触发），之后才画容器背景/物品；在 afterRender 画会被盖住。
- 匹配规则（全部基于当前界面的 `ScreenHandler.slots`）：
  - 槽位物品 id == 目标：金色描边；
  - 槽位物品是潜影盒/收纳袋且其组件内（递归 ≤4 层）含目标：紫色描边；
  - 在容器标题上方画一行“目标: 名称（内含）”，仅在命中时出现。

## 索引模型

```json
{
  "version": 1,
  "dimension": "minecraft:overworld",
  "updatedAt": 0,
  "containers": {
    "x,y,z": {
      "dimension": "minecraft:overworld",
      "x": 0, "y": 0, "z": 0,
      "blockId": "minecraft:chest",
      "items": { "minecraft:stone": 64 },
      "slots": [ { "slot": 0, "itemId": "minecraft:stone", "count": 64 } ],
      "nestedSlots": { "5": [ { "slot": 0, "itemId": "minecraft:diamond", "count": 3 } ] },
      "updatedAt": 0
    }
  }
}
```

- `items`：聚合数量（含嵌套），用于搜索与统计；
- `slots`：外层容器真实槽位（GUI 精确预览）；
- `nestedSlots`：外层槽位 → 潜影盒/收纳袋内部槽位（GUI 展开预览、内含命中判断的数据来源）。
