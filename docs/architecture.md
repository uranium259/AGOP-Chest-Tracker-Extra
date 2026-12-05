# 架构（0.1.0）

## 定位

**ChestTracker 的数据源插件**：

> 不打开容器，也能把服务器上的容器内容变成 ChestTracker 的记忆。

本模组不实现搜索界面、容器列表、世界高亮、潜影盒预览——这些由 ChestTracker 提供；
本模组只负责 **直连 Servux 扫描 → 解析 NBT → 写入 MemoryBank**。

## 红线

- 数据通道只使用 `servux:litematics` 直连协议；
- 不依赖 Litematica 的 `EntitiesDataStorage`，不依赖 malilib / 投影渲染；
- 不在本地另建索引文件；ChestTracker 的 MemoryBank 就是唯一存储。

## 模块

```
world.agop.chestchecker
  ChestTrackerExtraMod     客户端入口：F7 键位、tick、/cte 命令注册
  ModConfig             半径/超时配置（config/cte-chest-checker.json）
  mc/McApi              intermediary 包装：MinecraftClient、聊天、玩家坐标、键位、命令
  network/
    ServuxPayload       CustomPayload（servux:litematics，原始字节）
    ServuxChannel       通道共享：借用已注册 codec 收发原始字节、常驻分发 receiver、转发给 Litematica
    ServuxClient        握手、BulkEntityRequest、分片重组、失败区块
  mixin/
    GlobalReceiverRegistryMixin  其它模组对 servux:litematics 的注册/注销 → 挂上/摘下下游
  nbt/ContainerNbt      方块实体 NBT → List<SlotItem> → List<ItemStack>
  chesttracker/
    ChestTrackerBridge  MemoryBank 获取、MemoryBuilder、addMemory
  scan/ScanManager      扫描会话：区块范围、超时、统计、`/cte debug`
  command/CteCommand     /cte scan|debug|save
```

## 数据流

```
F7 / /cte scan
  → ScanManager 计算半径内区块
  → ServuxClient.requestChunkData(chunk, -64, 320)
       payload: varint 7 + long chunkPos + NBT {Task:"BulkEntityRequest",minY,maxY}
  ← S2C 11 分片（首片 varint 总长度；重组后 varint transactionId + NBT）
       {Task:"BulkEntityReply",chunkX,chunkZ,TileEntities:[...]}
  → ContainerNbt：Items[i] 复制、去掉 Slot、ItemStack.fromNbt(world registries)
  → ChestTrackerBridge.write(维度, x,y,z, block, items)
       MemoryBuilder.create(items).inContainer(block).build()
       MemoryBank.addMemory(dimensionId, pos, memory)
  → ChestTracker：搜索、世界高亮、Tooltip/潜影盒预览、WhereIsIt
```

## 关键实现点

1. **payload 注册**：`PayloadTypeRegistry.playS2C/playC2S().register(ID, CODEC)`，
   `ClientPlayNetworking.registerGlobalReceiver`；发送前 `canSend(ID)`。
2. **分片**：S2C 11 的 payload body 直接是分片字节，首片开头是 varint 总长度；
   **不要在分片前读 transactionId**——它在重组后的数据开头。
3. **ItemStack 转换**：`Items` 项含 `{Slot,id,count,components}`，1.21.1 的 ItemStack NBT
   不含 `Slot`，需复制并移除后再 `class_1799.method_57359(registries, nbt)`；
   `registries = client.world.method_30349()`。
4. **写入**：`MemoryBankAccess.INSTANCE.getLoaded()` 必须有 bank；
   未加载时扫描会提示先打开一次 ChestTracker 界面。`addMemory` 对同坐标是覆盖语义。
5. **空容器**：当前仍写入空 Memory（ChestTracker 可能自动清理）；后续按实际行为调整。

## 与 Litematica 的关系

本模组不再引用 Litematica。但 Litematica 也会占用 `servux:litematics` 的 Fabric payload 类型；
两者同装时 payload 类型会被后注册者覆盖。0.1.0 的本地测试客户端同时装有 Litematica，
扫描功能正常，但**尚未做共存检测/转发**，可能影响 Litematica 自身的实体同步预览；
这是 0.1.1 的待办（检测到 Litematica 时提示关闭其实体同步）。

## 存储

- ChestTracker 记忆库：`<gameDir>/chesttracker/<multiplayer|singleplayer>/<server>.nbt`
  （写入后需 `/cte save` 或正常退出以落盘）。
- 本模组配置：`config/cte-chest-checker.json`（半径、超时）。
- 不再有自研容器索引 JSON。
