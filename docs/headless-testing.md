# 无头测试

要求：每次改动都必须在**本地 Fabric 服务器**上完成验证，且测试过程不弹出/不操作用户桌面。

## 1. 协议机器人（完全无窗口）

`tests/protocol_bot/bot.py`：

- 纯 Python 实现 Minecraft 1.21.1 **离线模式**客户端最小协议栈：
  - Handshake → Login Start → Login Success → Login Acknowledged
  - Configuration 阶段：Client Information、Known Packs、Registry Data、Finish Configuration
  - Play 阶段：保持 keep-alive，发送/接收 plugin message
- 连接 `127.0.0.1:25565`，发送：
  - `servux:litematics` C2S 2（MetadataRequest）
  - 对目标区块发送 C2S 7（BulkEntityRequest）
- 解析 S2C 1/11/5，重组分片并输出 JSON 报告：
  - metadata 的 `version`/`servux`
  - 指定坐标的方块实体 NBT、`Items` 槽位数量、嵌套 `minecraft:container` 内容
- 退出码：0 = 全部断言通过，非 0 = 失败（打印差异）。

**断言示例**（测试世界预置）：

- 箱子 `(0,-60,11)` 包含 3 颗钻石 + 3 个潜影盒，其中 slot 5 的潜影盒含 5 个下界合金块；
- 潜影盒方块 `(2,-60,12)` 含 5 个下界合金块 + 7 颗钻石。

## 2. 隐藏窗口客户端自测

`-Dfkchest.selftest=true`（或环境变量）：

- 启动时把 GLFW 窗口设为不可见（Mixin 到 `Window` 创建处设置 `GLFW_VISIBLE=false`），
  或由启动脚本把窗口移到屏幕外。
- 玩家进入世界后自动执行脚本：
  1. `/ci scan` 等价调用；等待扫描完成；
  2. 校验索引 JSON 的容器数与槽位/嵌套内容；
  3. 传送到测试箱子前并 `interactBlock` 打开容器界面；
  4. 截取当前帧到 `build/selftest/*.png`，按像素检查目标槽位边框颜色
     （金色 `0xFFFFD700` / 紫色 `0xFFB45CFF`）；
  5. 输出 `build/selftest-report.json`，退出码 0/非 0。
- 整个过程不移动系统鼠标、不抢占前台窗口。

## 3. 本地测试服务器

`test-server/`（不提交仓库）：

- Fabric 1.21.1 dedicated server + Servux 0.3.17 + Fabric API
- 离线模式、创造模式、平坦世界、RCON 25575
- 预置测试容器（见 `tests/fixtures/setup-commands.txt`）
