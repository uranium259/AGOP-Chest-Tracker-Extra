# 与 Litematica 投影不兼容：现象、排查与待解决问题（0.2.0）

> 本文写给帮忙排查的朋友，也作为 0.2.0 的正式限制说明。
> 结论先行：**0.2.0 不与 Litematica 共存**。装 Litematica 时请先移除它，否则本模组收不到
> Servux 的容器数据（日志会刷 `Unknown custom packet payload: servux:litematics`）。
> 不装 Litematica 时，0.2.0 的扫描/双箱合并/失效清理/自动扫描全部正常。

## 1. 涉及版本与环境

| 组件 | 版本 |
| --- | --- |
| Minecraft | 1.21.1 |
| Fabric Loader | 0.20.1 |
| Fabric API | 0.116.18+1.21.1 |
| Servux（服务端） | 0.3.17 |
| ChestTracker | 2.6.7+1.21.1 |
| Litematica | 1.21.1 对应版本（masa 系） |
| 本模组 | 0.2.0（0.1.1 的共存尝试已删除；文中相关日志来自 0.1.1 调试构建） |

服务端只装 Fabric + Fabric API + Servux；客户端装 Fabric API + ChestTracker + Servux 客户端
（可选）+ 本模组。Litematica 只影响**客户端**。

## 2. 协议背景

Servux 的容器批量查询复用 Litematica 的通道名：

- 通道：`servux:litematics`
- 包体第一个 varint 是包类型：`1` = metadata，`11` = bulk 数据分片
- C2S：`2` = metadata 请求，`7` = `BulkEntityRequest`（`long chunkPos` + NBT `{Task,minY,maxY}`）
- S2C 11 的 body 是**分片字节**：第一片开头是 varint 总长度；重组后的数据开头才是
  `transactionId` + NBT `BulkEntityReply`
- Litematica 侧对应的类为 `fi.dy.masa.litematica.network.ServuxLitematicaPacket`
  （`Payload` / `MetadataRequest` / `BulkNbtRequest` / `ResponseS2CData`），
  服务端处理在 `ServuxLitematicaHandler`。

也就是说，这个通道的 wire format 是 Litematica 定义的；Servux 为了让投影也能用，
直接复用了它。**第三方模组想接进来，必须和 Litematica 抢同一个 payload 类型**，这是问题的根源。

## 3. 现象（可复现）

### 3.1 正常情况（不装 Litematica）

1. 客户端只装 Fabric API + ChestTracker + 本模组，进服；
2. 日志出现 `[CTE] Servux 握手成功：protocolVersion=1，服务端=servux-fabric-1.21.1-0.3.17`；
3. F7 或 `/cte scan`：25 个区块返回数据，容器被写入 ChestTracker；
4. 双箱合并、失效清理、自动扫描都正常。

### 3.2 失败情况（同时装 Litematica）

1. 同样的客户端，加装 Litematica（以及它依赖的 malilib）；
2. 进服后本模组能打印“已用 Litematica 的 codec 注册 `servux:litematics`”，
   注册返回的 s2c/c2s 都非 null；
3. 但服务端每次发包，客户端日志刷：

   ```
   Unknown custom packet payload: servux:litematics
   ```

4. 本模组收不到任何区块数据：扫描结束 `容器 0`、`noData=25`；
5. 把 Litematica 移除后，同一客户端、同一服务器立刻恢复正常。

### 3.3 关键对照

在 0.1.1 的调试构建里加 `-Dfkchest.forceOwnPayload=true`（强制注册本模组自己的
`ServuxPayload`，不进入共存分支），**即使客户端装着 Litematica，扫描也能正常工作**。
这说明：

- 服务端、协议、Servux 权限、ChestTracker 写入都没有问题；
- 问题在客户端 **payload 类型注册/解码** 这一层，而不是网络或数据格式。

## 4. 已经尝试过的方案（均失败）

0.1.1 的目标是“检测到 Litematica 时复用它已注册的类型，不重复注册”，尝试过：

1. **直接注册自有 payload**：`PayloadTypeRegistry.playS2C()/playC2S().register(ServuxPayload.ID, CODEC)`，
   再 `ClientPlayNetworking.registerGlobalReceiver`。装 Litematica 时收到 unknown payload。
2. **复用 Litematica 的 `Payload.ID` + `CODEC` 注册**，通过反射构造
   `MetadataRequest` / `BulkNbtRequest` / `Payload` 发送；接收侧接管 receiver，
   把包转发给 `ServuxLitematicaHandler.getInstance().receivePlayPayload(payload, ctx)`。
   注册日志显示 s2c/c2s 都成功，但仍然 unknown payload。
3. **Hybrid**：S2C 用本模组 `ServuxPayload.CODEC`，C2S 用 Litematica codec；receiver 收到
   raw 字节后 `handleCompatRaw`，再 `forwardRaw` 给 Litematica。仍然 unknown payload。
4. **receiver 重接管**：Litematica 可能在客户端初始化后期覆盖 receiver，因此在握手重试期间
   每 3 次重新 `unregisterReceiver` + `registerGlobalReceiver`。没有改善。
5. 检查过 `PayloadTypeRegistry` 的 s2c/c2s 注册结果、`ClientPlayNetworking.canSend`、
   `getGlobalReceivers().contains(id)`，均显示“已注册/可发送”，但服务端包到达时仍解码失败。

失败时的关键日志（0.1.1 调试版，前缀当时还是 `[CTE]`）：

```
[CTE] 已用 Litematica 的 codec 注册 servux:litematics ... s2c=... c2s=...
Unknown custom packet payload: servux:litematics
```

## 5. 目前的分析（部分是假设，需要 Fabric/Litematica 侧确认）

1. **Fabric 的 payload 类型注册是进程级、按 `CustomPayload.Id` 唯一的。**
   两个 mod 注册同一个 id 时，后注册者会覆盖先注册者的 codec；`PayloadTypeRegistry`
   没有“链式/多 codec”机制。若 Litematica 在某个时机再次注册，就会把我们注册的覆盖掉。
2. **`Unknown custom packet payload` 出现在 codec 查找阶段**，在 receiver 分发之前。
   因此即使我们成功接管了 receiver，只要 codec 表里没有该 id（或被换成不兼容的 codec），
   包仍然会被丢弃。这解释了为什么“receiver 已注册/可发送”与“收不到包”同时成立。
3. **`ClientPlayNetworking.canSend` 只说明 C2S 方向可以编码**，不代表 S2C 能解码；
   我们的日志里两者都 true，但 S2C 仍然失败，说明注册表状态与实际解码路径不一致。
4. **Litematica 的 `Payload` 类可能不是为“第三方复用”设计的**：它的 codec 期望的
   wrapper 结构、注册时机、以及 `ServuxLitematicaHandler` 对 session 的假设，
   都可能让“只复用 codec”这条路径不成立。
5. **时序**：Litematica 的 client init 与本模组的 init 顺序不保证；Fabric API 的
   `PayloadTypeRegistry` 在 mod 初始化阶段冻结注册，进服后再注册可能只影响本地发送，
   不影响已冻结的解码表。

## 6. 需要朋友帮忙确认的问题

1. Fabric API 0.116.18 中，两个 mod 用同一个 `CustomPayload.Id` 注册 S2C codec 时，
   实际行为是什么？是抛异常、静默覆盖，还是保留第一个？有没有官方推荐的“共享通道”做法？
2. `Unknown custom packet payload` 的判定发生在哪一层？是否有办法在**不注册 codec** 的情况下
   拿到原始 `byte[]`（例如更底层的 `ClientPlayNetworking` API、Mixin 到
   `ClientPlayNetworkAddon`/`PayloadTypeRegistry`、或 `ClientPlayConnectionEvents`）？
3. Litematica 注册 `servux:litematics` 的确切位置（静态初始化/ClientModInitializer/进服时）？
   它是否会在进服后重新注册或注销？能否安全地让第三方“借用”它的 `Payload` 类？
4. 是否存在受支持的 receiver 链（多个 handler 监听同一个 payload），
   而不是 `registerGlobalReceiver` 的覆盖语义？
5. 如果共享 payload 类型不可行，是否值得改走 Servux 的 `servux:entity_data` 单方块通道？
   该通道没有 bulk 请求，但可以按方块逐个查询；需要确认服务端权限与性能。
6. 对 `servux:litematics` 做 Mixin（在 Litematica 的 `Payload` 解码前截获 raw bytes）
   是否比注册 codec 更可靠？有没有已知的先例/坑（混淆名、版本兼容）？

## 7. 0.2.0 的取舍

- 删除 `LitematicaCompat` 与所有共存分支，只注册本模组自己的 `ServuxPayload`；
- 启动日志与 README 明确提示：**装 Litematica 的客户端不支持**；
- 保留 `-Dfkchest.forceOwnPayload=true` 作为调试开关的历史说明（0.2.0 已无共存分支，
  该开关不再需要）；
- 等上述问题有结论后，再决定做“共享 codec / raw 截获 / 单方块通道 / 放弃并存”中的哪条路。

## 8. 最小复现步骤

1. 服务端：Fabric 1.21.1 + Fabric API + Servux 0.3.17，开启 Servux 的 NBT 查询权限；
2. 客户端 A：Fabric API + ChestTracker + 本模组 0.2.0，进服，F7 扫描 → 正常；
3. 客户端 B：在 A 的基础上加 Litematica（+ malilib），进服，F7 扫描 →
   `Unknown custom packet payload: servux:litematics`，0 容器；
4. 客户端 C：在 B 的基础上加 `-Dfkchest.forceOwnPayload=true`（0.1.1 调试构建）→ 正常。
