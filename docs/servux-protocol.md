# Servux `servux:litematics` 直连协议

来源：本机 Servux `servux-fabric-1.21.1-0.3.17` 的行为 + 实测。

## 通道与包体

- 自定义 payload 通道：`servux:litematics`
- 包体第一个字段是 **varint 包类型 id**，之后跟类型相关数据。
- 所有 NBT 均为 **network NBT**（带根 compound，无根名称）。
- 服务端协议版本：`1`。

| id | 方向 | 名称 | 负载 |
|----|------|------|------|
| 1 | S2C | Metadata | NBT：`{version:int, servux:string}` |
| 2 | C2S | MetadataRequest | NBT（服务端不读内容；Litematica 发 `{version:<mod版本>}`） |
| 5 | S2C | 单个方块实体 | NBT |
| 7 | C2S | BulkEntityRequest | `ChunkPos(long)` + NBT：`{Task:"BulkEntityRequest", minY:int, maxY:int}` |
| 11 | S2C | BulkEntityReply（分片） | varint 事务 id + NBT，或原始分片字节 |

## 握手

1. 客户端 `JOIN` 后发送 `C2S 2`（MetadataRequest）。
2. 服务端回 `S2C 1`，客户端读到 `version == 1` 才视为可用。
3. 若 3 秒内没收到，重试；Litematica 可能在之后注册 receiver 覆盖我们，
   因此每次重试前重新确认 receiver 注册（0.1 无 Litematica 依赖，不存在覆盖问题）。
4. 失败（权限不足/通道未开放）由服务端聊天消息或超时判定。

## Bulk 请求与分片

- 每个区块发一个 `C2S 7`，`minY=-64, maxY=320`（本模组固定范围）。
- 服务端把 `{Task:"BulkEntityReply", TileEntities:[...], chunkX:int, chunkZ:int}` 拆成多个
  `S2C 11`；分片首部含事务 id（varint），需要按事务 id 重组后再解析 NBT。
- 解析后每个方块实体 NBT 形如：
  ```
  {id:"minecraft:chest", x:0, y:0, z:0,
   Items:[{Slot:0b, id:"minecraft:shulker_box", count:1,
           components:{"minecraft:container":[{slot:0, item:{id:"minecraft:diamond", count:3}}]}}]}
  ```
- 失败时服务端用聊天消息报错（权限不足 / 区块未加载），聊天监听用于快速标记失败区块。

## 无头验证

`tests/protocol_bot/` 用一个最小 Minecraft 1.21.1 协议客户端（离线模式）复现：
握手 → 登录 → 配置阶段 → Play → 发送 Servux metadata/bulk → 校验返回 NBT。
不启动游戏、不创建窗口。
