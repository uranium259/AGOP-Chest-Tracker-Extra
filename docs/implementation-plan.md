# 0.1 全套实现路径（以 ChestTracker 为底座）

> 状态：2026-12-03。因停电中断后重排。本文是后续所有改动的施工图；每一步都对应可独立验证的提交。
>
> 核心决策：**不再自研索引/GUI/世界高亮**，改为 **ChestTracker 的数据源插件**。
> 我们只负责“直连 Servux 扫描 → 生成 Memory → 写入 ChestTracker 的 MemoryBank”，
> 搜索界面、容器列表、世界高亮、图标/计数全部复用 ChestTracker（LGPL-3.0）。

---

## 1. 为什么用 ChestTracker，而不是继续自研

| 自研现状（0.2.x） | 问题 |
|---|---|
| 自己维护 JSON 索引 + F9 GUI + malilib 世界描边 | 重复 ChestTracker 已有能力；malilib 依赖违反“直连/去投影”要求；高亮/排序/搜索体验长期追不上 |
| Servux 直连 | 这部分是真正缺失的能力，ChestTracker 没有（它只在玩家打开容器时记录） |

ChestTracker 提供 **正式插件 API**（`chesttracker` entrypoint）：

- `MemoryBankAccess.INSTANCE.getLoaded()` → 当前 MemoryBank；
- `MemoryBuilder.create(List<ItemStack>)` → `Memory`；
- `MemoryBank.addMemory(ResourceLocation key, BlockPos pos, Memory)` → 写入/更新；
- 写入后 ChestTracker 的搜索、世界高亮、ShulkerBoxTooltip/Jade 预览、WhereIsIt 集成立即生效。

因此本模组的职责收敛为：
**“不打开容器也能把服务器上的容器内容变成 ChestTracker 的 Memory”**。

---

## 2. 目标功能（0.1.0 验收口径）

1. 进服后自动/手动（F7、`/cte scan`）向 Servux 发直连请求，扫描半径内容器；
2. 解析方块实体 NBT（含槽位、潜影盒嵌套组件）；
3. 每个容器生成一条 ChestTracker Memory（物品列表 = 该容器所有非空 ItemStack，含潜能被展开的潜影盒物品本身）；
4. 写入当前服务器对应的 MemoryBank（与 ChestTracker 手动记录使用同一个 bank，不另建一套）；
5. ChestTracker 现有 UI 中能搜到、能高亮、能看内容；
6. 不依赖 Litematica / malilib / 投影；
7. 无头测试：协议机器人 + 隐藏窗口客户端自测，全部在本地服务器跑通；
8. 版本 `0.1.0`，Git 历史完整，推送到 `uranium259/cte-chest-checker`。

非目标（后续版本）：容器界面内“目标物品格紫色/金色高亮”（需要拿到 ChestTracker 当前搜索目标，属于 0.2 再评估）；跨维度索引；半径图形配置。

---

## 3. 目标架构

```
┌──────────────────────────── client (Fabric) ────────────────────────────┐
│  fk-chest-checker                                                       │
│  ┌──────────────┐   ┌──────────────┐   ┌─────────────────────────────┐  │
│  │ KeyBinding   │→  │ ScanSession  │→  │ ServuxClient (直连协议)      │  │
│  │ /cte scan     │   │ 区块遍历/超时 │   │ payload servux:litematics   │  │
│  └──────────────┘   └──────┬───────┘   └──────────────┬──────────────┘  │
│                            │ NBT                      │ 字节流           │
│                     ┌──────▼───────┐                  │                  │
│                     │ NbtContainer │  (槽位/嵌套解析)  │                  │
│                     └──────┬───────┘                  │                  │
│                            │ List<ItemStack>          │                  │
│                     ┌──────▼─────────────┐            │                  │
│                     │ ChestTrackerBridge │←───────────┘                  │
│                     │ MemoryBuilder      │                               │
│                     │ bank.addMemory(...)│                               │
│                     └──────┬─────────────┘                               │
└────────────────────────────┼─────────────────────────────────────────────┘
                             ▼
                ChestTracker (LGPL) MemoryBank / GUI / 高亮 / 预览
```

### 3.1 依赖与构建

- 运行依赖：`chesttracker >=2.6.0`（其自带 whereisit/searchables 嵌套 jar）。
- 编译依赖：本机 `mods/[箱子追踪] chesttracker-2.6.7+1.21.1.jar`。
  该 jar 已被 Loom 重映射到 **intermediary**，类/方法名与我们的源码同一命名空间，
  可直接 `javac -cp chesttracker.jar`。
- 若用户环境没有 ChestTracker：`fabric.mod.json` 用 `depends` 强制依赖，启动时明确报错，
  不静默降级（0.1 是 addon，不是独立模组）。

### 3.2 模块划分（全部在 `world.agop.chestchecker`）

| 包 | 职责 | 关键类 |
|---|---|---|
| `network` | Servux 直连协议 | `ServuxPayload`、`ServuxClient`、`SplitReassembler` |
| `scan` | 扫描会话、区块范围、超时、失败区块 | `ScanSession`、`ScanManager` |
| `nbt` | 方块实体 NBT → 槽位/ItemStack | `ContainerNbt`、`ItemStackFactory` |
| `chesttracker` | 插件入口、bank 获取、Memory 写入 | `ChestTrackerPluginImpl`、`MemoryWriter` |
| `command` | `/cte scan`、`/cte debug` | `CteCommand` |
| `mc` | intermediary 包装（键位、聊天、玩家坐标） | `McApi` |

**删除**：`gui/SearchScreen`、`index/*`（自研索引）、`render/ContainerHighlight`（自研世界描边）、
`mixin/HandledScreenRenderMixin`、`render/ContainerSlotHighlight`（0.2 再以 ChestTracker 目标为输入重做）。
保留 `ContainerNbt` 的槽位/嵌套解析逻辑，改为产出 `ItemStack`。

### 3.3 Servux 协议（沿用已验证格式）

- 通道 `servux:litematics`；body 首 varint 类型。
- C2S 2：MetadataRequest（NBT 占位）。
- C2S 7：BulkEntityRequest：`long chunkPos` + NBT `{Task:"BulkEntityRequest",minY:-64,maxY:320}`。
- S2C 1：`{version:1, servux:"..."}`。
- S2C 11：varint transactionId + 分片；第一片首 varint 为总长度；收满后为 transactionId + NBT `{Task:"BulkEntityReply",chunkX,chunkZ,TileEntities:[...]}`。
- 失败：聊天消息含 `[x, z]` 或权限字样 → 结束对应区块/整体握手。

### 3.4 NBT → ItemStack

Servux 返回的 `TileEntities[i]` 形如：

```
{id:"minecraft:chest", x,y,z,
 Items:[{Slot:0b, id:"minecraft:diamond", count:3, components:{...}}]}
```

转换步骤（1.21.1）：

1. 复制每个 `Items[i]`，去掉 `Slot` 字段（保留 `id/count/components`）；
2. `ItemStack.fromNbt(RegistryWrapper.WrapperLookup, NbtCompound)`（intermediary `class_1799.method_57359`）
   得到 `class_1799`；
3. 过滤 `isEmpty()`；
4. 按 `Slot` 排序后传给 `MemoryBuilder.create(list)`；
5. 不展开潜影盒：把带 `minecraft:container` 组件的潜影盒 ItemStack 原样传入，
   ChestTracker 搜索时可自行展开（其 `getCounts(..., unpackNested=true)`），也保证 Tooltip 预览正确。

`RegistryWrapper.WrapperLookup` 获取：`client.world.method_30349()`（1.21.1 的 `getRegistryManager`），
在 `ScanSession` 回调时世界已加载，安全。

### 3.5 写入 ChestTracker

```java
Optional<MemoryBank> bank = MemoryBankAccess.INSTANCE.getLoaded();
if (bank.isEmpty()) {
    // 见 3.6：优先 loadWithDefaults(Coordinate)，次选跳过并提示
}
Memory memory = MemoryBuilder.create(stacks)
        .inContainer(Blocks.CHEST)      // 用方块 id 查 class_2248
        .build();
bank.get().addMemory(dimensionId, pos, memory);
```

- `dimensionId` = `class_2960`（如 `minecraft:overworld`），ChestTracker 的 MemoryKey 就是维度 id；
- `pos` = `class_2338`；
- 更新语义：同位置重复 `addMemory` 即覆盖；空容器 → 传空列表会删除该 Memory（ChestTracker 约定），
  因此空容器需要调用 `addMemory` 传空 Memory 还是 `removeMemory`，在实现时用其文档/源码确认后固定。

### 3.6 MemoryBank 何时加载（关键难点）

ChestTracker 的 bank 由它自己的 provider 在玩家进入世界时加载（`Coordinate` → `loadWithDefaults`）。
我们的扫描可能早于/独立于它的加载时机。处理顺序：

1. `getLoaded()` 非空 → 直接写；
2. 为空 → 尝试用 **当前服务器坐标** 调用 `MemoryBankAccess.loadWithDefaults(Coordinate)`；
   - `Coordinate` 在 `jackfredlib-gps` 里（ChestTracker → whereisit → 嵌套 jar），需要把嵌套 jar
     取出加入编译 classpath；
   - 若 `Coordinate` 构造依赖 GPS 状态，则改为：
3. 兜底：提示用户“先打开一次 ChestTracker 界面（默认快捷键）再扫描”，并缓存扫描结果，
   在 ChestTracker 加载后（mixinto 其 bank 加载或轮询 tick）自动补写。

实现上先做 1 + 3（简单可靠），2 作为增强；不阻塞主体功能。

### 3.7 Litematica 共存

本模组不再引用 Litematica；但 Litematica 自己也会占用 `servux:litematics` 的 Fabric payload 类型。
若两者同时安装：

- 我们注册 payload 类型会覆盖 Litematica 的编码器，可能导致 Litematica 发送时异常；
- 处理：启动时检测 `fi.dy.masa.litematica.network.ServuxLitematicaPacket` 是否存在，
  存在则 **不注册接收器**，聊天提示“检测到 Litematica：0.1 直连模式与其 Servux 通道冲突，
  请在 Litematica 配置里关闭实体数据同步或移除 Litematica”。
- 这比静默破坏投影好；文档中明确写出。

---

## 4. 无头测试（每次改动必须跑）

### 4.1 协议机器人（无窗口）

`tests/protocol_bot/bot.py`：

- 纯 Python 实现 1.21.1 离线登录/配置阶段/Play；
- 连接本地服务器，发 Servux metadata + bulk，解析并断言测试容器内容；
- 输出 `tests/protocol_bot/report.json`；
- 由 `tests/run_all.ps1` 启动本地服务器（若未运行）→ 机器人 → 退出码。

首版断言：

1. metadata `version == 1`；
2. `(0,-60,11)` 箱子返回 4 个非空 ItemStack，slot 5 为潜影盒且其 `components.minecraft:container` 内为 5 个下界合金块；
3. `(2,-60,12)` 潜影盒返回 2 个槽位。

### 4.2 隐藏窗口客户端自测

`-Dfkchest.selftest=true`：

- 启动参数把窗口移出屏幕（或 mixin 设置 GLFW_VISIBLE=false，二选一，先做 off-screen）；
- 进入测试世界后自动：
  1. 执行 `ScanManager.scanNow()`；
  2. 断言 `MemoryBankAccess.getLoaded()` 中存在 `(0,-60,11)` 的 Memory，item 数与 NBT 一致；
  3. 截图 `build/selftest/chest.png` 并检查 ChestTracker 高亮/搜索界面像素；
  4. 写 `build/selftest-report.json`，退出码 0/1。
- 不抢焦点、不动系统鼠标。

### 4.3 本地服务器 fixture

`tests/fixtures/setup-commands.txt`（RCON 执行）：
空气 → 箱子/潜影盒 → `data merge block` 写入含嵌套组件的数据；
机器人/自测都基于同一份 fixture，保证断言稳定。

---

## 5. 施工顺序（每个编号 = 一次提交 + 一次验证）

| # | 内容 | 验证 |
|---|---|---|
| 1 | 仓库骨架、架构/协议/测试/本文档 | 文档评审 |
| 2 | `ServuxPayload` + `ServuxClient` + `SplitReassembler`（无 GUI） | 协议机器人通过 |
| 3 | `ContainerNbt` → `List<ItemStack>`（单测 + 机器人 NBT） | 机器人断言 |
| 4 | `ChestTrackerBridge` 写入 bank（先 1+3 兜底） | 隐藏窗口自测断言 Memory |
| 5 | `ScanSession`/`/cte scan`/F7/自动扫描 | 自测 + 日志 |
| 6 | 删除自研 GUI/索引/描边，依赖收口 | 构建 + 运行无崩溃 |
| 7 | 文档、README、版本 0.1.0、安装包 | 全量回归 |
| 8 | 0.2 规划：ChestTracker 目标物品 → 容器内格子高亮 | 另立需求 |

每步完成：本地服务器验证 → `gh_publish` 提交 → 报告结果与日志。

---

## 6. 已知风险

1. **ChestTracker LGPL-3.0**：我们只调用其公开 API（动态链接），自身代码可保持独立许可；
   不分发其源码/二进制（依赖用户已安装）。文档写明。
2. **API 稳定性**：锁定 `chesttracker >=2.6.0`，编译 against 2.6.7；升级时回归。
3. **MemoryBank 加载时机**（3.6）：先用“提示 + 补写”兜底，避免依赖 GPS 内部状态。
4. **Litematica 冲突**（3.7）：显式检测 + 提示，不静默破坏。
5. **NBT→ItemStack 兼容**：`Items` 里的 `Slot` 字段可能需要剔除；用本地真实数据验证。
6. **旧索引迁移**：0.1 不迁移旧 JSON；首次扫描重建（可在 `/cte debug` 提示）。

---

## 7. 当前状态（2026-12-03）

- 仓库已建，骨架与三份文档已提交（`1e440a9`）。
- 自研 0.2.x 的直连协议/NBT 解析代码已复制到新工程并完成初步去依赖改造，但 **尚未编译通过**，
  且与本文档“删自研 GUI/索引”方向不一致，下一步按第 5 节重排。
- 无头协议机器人、隐藏窗口自测尚未落地。
