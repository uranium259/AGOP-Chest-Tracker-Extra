# 与 Litematica 投影共存（0.3.0）

> 结论：**0.3.0 起可以与 Litematica 同时安装**。本模组与 Litematica 共用 Servux 的
> `servux:litematics` 通道，双方都能正常收发；不需要改 Litematica 或 Servux 的配置。
> 0.2.0 及更早版本与 Litematica 同装时扫描结果为 0，原因见第 2 节。

## 1. 验证环境与结果

| 组件 | 版本 |
| --- | --- |
| Minecraft | 1.21.1 |
| Fabric Loader | 0.20.1 |
| Fabric API | 0.116.17+1.21.1（networking 4.3.x） |
| Servux（服务端） | 0.3.17 |
| ChestTracker | 2.6.7+1.21.1 |
| Litematica / malilib | 0.19.61 / 0.21.10（1.21 系列） |

`tests/client_selftest/litematica_compat.ps1` 的实测结果（同一服务器、同一位置）：

| 场景 | 结果 |
| --- | --- |
| 不装 Litematica | PASS：容器 17，写入 16 |
| 装 Litematica，`entityDataSync` 关闭（默认） | PASS：容器 17，写入 16 |
| 装 Litematica，`entityDataSync` 开启 | PASS：容器 17，写入 16；Litematica 日志同时收到 `METADATA` 与 `BulkEntityReply` |

## 2. 0.2.0 失败的根因

当时的分析认为是 codec 互相覆盖，实际不是。对照 Fabric networking 源码与 Litematica 字节码：

1. `PayloadTypeRegistry.register` 对同一 id 第二次注册会**直接抛异常**，不会静默覆盖。
2. `ClientPlayNetworking.registerGlobalReceiver` 是 `putIfAbsent`：先注册者生效，后注册者返回 `false`。
3. `unregisterGlobalReceiver(id)` **不检查 handler 归属**，谁调用都会删掉当前 receiver；
   并且进服后会立即向服务端发送 `minecraft:unregister`。服务端随后 `canSend` 为 false，Servux 停止发包。
4. Litematica（`EntitiesDataStorage#onClientTick`、`receiveServuxMetadata`、`tickFailures`）在
   `entityDataSync` 关闭等情况下会调用 malilib 的 `unregisterPlayReceiver()`，从而把本通道唯一的 receiver 删掉。
5. 日志里的 `Unknown custom packet payload: servux:litematics` 出现在**解码成功、但找不到 receiver** 时；
   codec 缺失时原版会直接丢弃，不会打这条日志。

所以问题出在 receiver 层：两个模组抢同一个“只能有一个、谁都能删”的全局 receiver。

## 3. 0.3.0 的做法

代码：`network/ServuxChannel.java`、`mixin/GlobalReceiverRegistryMixin.java`。

- **codec 让给 Litematica**：检测到 Litematica 时本模组不注册 payload 类型，避免它注册失败、
  它的 handler 收到不认识的 payload 类型。收包时用已注册的 codec 把 payload 重新编码为原始字节
  （Litematica 的 S2C 分片编码使用 `buffer.copy()`，不改动原对象）；发包时用同一 codec 把原始字节解码成
  它的 payload 对象再发送。没装 Litematica 时注册自有 `ServuxPayload`；进服后若仍无任何 codec 也会退回自有类型。
- **receiver 由本模组常驻**：Mixin 只拦截 Fabric `GlobalReceiverRegistry`（客户端 PLAY 阶段、
  `servux:litematics`）的注册/注销：
  - 其它模组注册 → 记为下游，不进 Fabric 表；
  - 其它模组注销 → 只摘下下游，分发 receiver 保留，不会向服务端发送 `minecraft:unregister`；
  - 每个包先交给本模组解析，再原样转给下游（Litematica）。
- Mixin 目标是 Fabric API 的类，不涉及 Minecraft 混淆名，也不引用 Litematica 的类。

## 4. 已知影响与限制

- 双方会看到对方请求的回包：本模组只处理自己挂起的区块，其余忽略；Litematica 会把额外的区块数据放进它的缓存，
  与它自己请求的数据格式一致。
- Litematica 同步关闭时注销 receiver，本模组仍保留通道；之后若开启同步，Litematica 重新注册会再次挂为下游。
- 只验证了上表中的 1.21.1 版本组合；Fabric API 内部类（`GlobalReceiverRegistry`、
  `PayloadTypeRegistryImpl`、`ClientNetworkingImpl`）若在未来版本改名，需要同步调整。
- 调试：`/cte debug` 会显示 `Litematica下游=true/false`；日志关键字 `servux:litematics 下游`。
