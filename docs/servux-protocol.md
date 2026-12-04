# Servux `servux:litematics` 直连协议（0.1.0 实测）

来源：本地 `servux-fabric-1.21.1-0.3.17` + 协议机器人实测（`tests/protocol_bot`）。
本模组不依赖 Litematica；以下结论均由机器人/客户端直接验证。

## 通道与注册

- payload 通道：`servux:litematics`。
- 客户端进服后必须声明该通道（Fabric 服务端 `ServerPlayNetworking.canSend` 才会放行）：
  - 机器人：Play 态发 `minecraft:register`，内容为 NUL 分隔的 ASCII 通道名；
  - 真实客户端：Fabric payload 类型注册后自动完成。
- 包体第一个字段：varint 包类型 id；NBT 为 **network NBT**（1.20.2+ 匿名根）。

| id | 方向 | 名称 | 负载 |
|----|------|------|------|
| 1 | S2C | Metadata | NBT `{version:int, servux:string, id?, name?}` |
| 2 | C2S | MetadataRequest | NBT（服务端只做注册，不读内容） |
| 5 | S2C | 单个方块实体 | NBT |
| 7 | C2S | BulkEntityRequest | `long chunkPos` + NBT `{Task:"BulkEntityRequest",minY:int,maxY:int}` |
| 10 | S2C | 分片开始 | 分片数据（含首片总长度） |
| 11 | S2C | 分片数据 | 分片字节 |

> 10/11 都是服务端大数据包分片；12/13 是 C2S 方向。第一片开头是 varint **总长度**，
> 之后每片直接追加字节。**分片 payload 前面没有 transactionId**；
> 重组完成后的数据开头才是 varint transactionId（实测 `-1`）+ NBT。

## 握手

1. 发 C2S 2（MetadataRequest）。
2. 收 S2C 1，`version == 1` 视为可用；否则禁用。
3. 3 秒未收到则重试；60 次后放弃。
4. 权限不足/通道未开放：服务端聊天报错或超时。

## Bulk 请求

- 每个区块一个 C2S 7；`minY=-64, maxY=320`（服务端会 clamp）。
- `ChunkPos.toLong()`：**x 在低 32 位、z 在高 32 位**
  （写反会导致服务端回复另一个区块）。
- 区块必须已加载；未加载时服务端聊天报错，客户端按 `[x, z]` 标记失败区块。
- 响应 NBT：
  ```
  {Task:"BulkEntityReply", chunkX:int, chunkZ:int,
   TileEntities:[{id:"minecraft:chest", x,y,z,
     Items:[{Slot:0b, id:"minecraft:diamond", count:3,
             components:{"minecraft:container":[...]}}]}]}
  ```

## 实测断言（机器人）

- metadata `version=1`，`servux=servux-fabric-1.21.1-0.3.17`；
- 箱子 `(0,-60,11)`：slot0 钻石 ×3；slot5 潜影盒内含下界合金块 ×5；slot6 平滑石头 ×64；slot7 空潜影盒；
- 潜影盒 `(2,-60,12)`：下界合金块 ×5 + 钻石 ×7；
- 箱子 `(-2,-60,12)`：下界合金块 ×8。

## 客户端实现要点

- `ServuxPayload`：`CustomPayload` + `PacketCodec`（原始字节）。
- 收包：读 varint 类型；1 → NBT；11 → 分片；其它忽略。
- 分片：首片读 varint 总长度，累计到够长后解析 `varint transactionId + NBT`。
- 发送：`ClientPlayNetworking.canSend(ID)` 为 true 才 `send`。
