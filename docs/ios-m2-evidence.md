# M2-B 证据：iOS 客户端的真实闭环与挂起恢复

日期：2026-10-16。执行者：子卡 B（iOS 客户端）。
原始日志：`docs/evidence/2026-10-16-relay-closed-loop.log`、`docs/evidence/2026-10-16-suspend-resume.log`（应用自己落的盘，逐条粘自设备容器，未编辑）。

环境：

- 客户机：iPhone 18 Pro 模拟器（`Wordbox Demo`，UDID `F33B4199-BBA4-429C-961F-037FA0BD038D`），Xcode 27.0。
- 目标：`wss://ad5a7f76f55374c0.dsh-market.com`（Cloudflare 中继 → 本机 127.0.0.1:19395 隧道 → `iosprobe` profile 里的 DSH 本体，加载了 `@linxin666/dsh-remote-bridge`）。
- **被测 host 是 dsh-web 的既有提交产物**，未打任何本地补丁：`link:` 到 `/Users/zcl/code/dsh-web/packages/dsh-remote-bridge`，对应提交 `1b60230fa fix(remote-bridge): read the upgraded socket so protocol frames are answered`。
- 被操控的会话：`session-3632a428-eb82-4fd2-9a52-04a448b61edc`，为本次验收专门用 `dsh headless` 新建的一次性会话。**没有**向用户任何既有会话发过消息。

---

## 1. 一次真实闭环（经中继，全新模拟器 + 空白 Keychain）

启动：2026-10-16T04:05:30Z，全新模拟器（`simctl erase`，空白 Keychain）。应用在启动参数里拿到本机 mint 的 bootstrap token，其余动作与用户手点完全一致。

| 步骤 | 墙钟 | 相对 | 往返 | 帧字节 |
|---|---|---|---|---|
| `LINK dial` | 04:05:31.948 | +1.157s | | |
| `hello` 发出 | 04:05:34.623 | +3.832s | 升级 + TLS + 首写 ≈ **2.68s** | 103 |
| `hello` 响应 | 04:05:35.117 | +4.327s | 495ms | 121 |
| `pair.begin` 响应 | 04:05:36.320 | +5.529s | **505ms** | 93 |
| `pair.finish` 响应 | 04:05:36.881 | +6.090s | **558ms** | 128 |
| `session.list` 响应 | 04:05:38.739 | +7.949s | **1856ms** | 92071 |
| `session.snapshot` 响应 | 04:05:40.230 | +9.439s | **1492ms** | 100270 |
| `session.prompt` 响应 | 04:05:41.067 | +10.277s | **835ms** | 50 |
| `session.delta` seq=1 | 04:05:42.407 | +11.617s | 首帧距 prompt 应答 1340ms | 143 |
| `session.delta` seq=5（turn-end） | 04:05:42.408 | +11.618s | | 142 |
| 心跳 `ping`/`pong` | 04:06:05.944 / 06.478 | +35.154s | 534ms | 35 / 35 |

**这次闭环的传输量：发出 `928 B / 8 帧`，收到 `193492 B / 12 帧`，合计 `194420 B`。**

对照已完成实测的中继 TTFB（1.2–1.4s）：升级握手落在 **2.68s**，比 TTFB 多出 TLS 与会话建立，量级合理；此后每次应用层往返 **0.5–0.9s**，与"每次往返一个 RTT"的预期一致。

一次请求往返的成本几乎全在**载荷大小**上，不在 RTT 上：`session.list` 用了 1856ms 是因为它回了 855 个会话、90 KB；`session.snapshot` 用了 1492ms 是因为基线 98 KB。两个大响应合计占本次收到的 99.6%。**这是 M2 暴露出的第一条真实的成本事实，值得在 M3/M4 里处理**（名册分页或字段裁剪）。

### 真实事件帧（原样）

```
2026-10-16T04:05:42.407Z bytes=143
{"t":"ev","seq":1,"m":"session.delta","p":{"sessionId":"session-3632a428-…","kind":"text","text":"m","blockIndex":1}}

2026-10-16T04:05:42.408Z bytes=143
{"t":"ev","seq":2,"m":"session.delta","p":{"sessionId":"session-3632a428-…","kind":"text","text":"2","blockIndex":1}}

2026-10-16T04:05:42.408Z bytes=149
{"t":"ev","seq":3,"m":"session.delta","p":{"sessionId":"session-3632a428-…","kind":"text","text":" closed","blockIndex":1}}

2026-10-16T04:05:42.408Z bytes=147
{"t":"ev","seq":4,"m":"session.delta","p":{"sessionId":"session-3632a428-…","kind":"text","text":" loop","blockIndex":1}}

2026-10-16T04:05:42.408Z bytes=142
{"t":"ev","seq":5,"m":"session.delta","p":{"sessionId":"session-3632a428-…","kind":"turn-end","reason":"completed"}}
```

`seq` 从 1 起、步长 1（日志里标 `seq-open` 后全为 `seq-ok`），与 §5 的语义一致。更早一次同链路运行收到过 **16 条连续 delta**（含 `reasoning` 与 `text` 两种 kind，见汇报正文）。

### 手机端零模型调用、零工具执行

整个闭环里手机**发出过的全部帧**只有 7 条，逐条可数：

`hello`(103B) → `pair.begin`(95B) → `pair.finish`(283B) → `session.list`(44B) → `session.snapshot`(106B) → `session.prompt`(226B) → `ping`(35B) → `ping`(36B)。

没有模型端点、没有工具调用、没有第二次连接。模型跑在 Mac 上：`session.prompt` 只投递了一行文本，`session.delta` 里的 `reasoning`/`text` 是 Mac 侧 DSH 产出的流。应用的日志本身就是这次运行的全部网络记录。

---

## 2. 挂起恢复（≥60 秒）

同一应用、同一中继，先连上并打开会话，再切后台。

| 时刻 | 事件 |
|---|---|
| 04:06:39.107 | `LINK hello ok auth=paired`（设备令牌从 Keychain 读回，未重新配对） |
| 04:06:41.894 | `SYNC snapshot(open) -> 15 rows, lastSeq=72, 12 turns in 938ms` |
| **04:06:53.802** | `LIFE scene went to the background` |
| **04:08:05.099** | `LINK watchdog: no frame for 83.2s, dropping the socket` |
| 04:08:05.135 | `LINK retry #1 in 0.47s (cancelled)` |
| 04:08:05.613 | `LINK dial wss://…/ios/v1 auth=bearer` |
| 04:08:07.662 | `LINK hello ok auth=paired` |
| **04:08:08.587** | `SYNC snapshot(reconnect) -> 15 rows, lastSeq=72, 12 turns in 923ms` |

后台停留 **72 秒**（04:06:53 → 04:08:05）。

要点：

- **连接确实死了，而且是被客户端自己判死的。** 看门狗发现"83.2 秒没有收到任何帧"后主动丢弃 socket，而不是等某个回调。挂起期间进程不执行，所以看门狗只在回前台那一刻才跑起来——这是 iOS 的真实行为，也正是不能用"连接一直活着"做可用性前提的原因。
- **恢复不是重放，是重建 + 重新对齐。** 新 socket → `hello` → `session.snapshot` 拿完整基线（§5：服务端不做增量补发）。从回到前台到基线落地 **≈3.5 秒**（04:08:05.1 → 04:08:08.6）。
- 设备令牌活着，所以恢复路径里**没有**重新配对。

---

## 3. 过程中发现的一个 host 侧缺陷（已被姊妹会话修掉）

**本卡开工时，`dsh-web/packages/dsh-remote-bridge` 已构建的 `lib/index.js` 里，`WebSocketCarrier` 构造函数没有订阅 socket 的 `data` 事件**，因此客户端发来的每一个字节都不会进入帧解析器。症状精确地是：socket 打开、握手 101 成功、origin 日志出现 `connection open`，但客户端**永远收不到任何响应，也永远等不到关闭**。当时用 Node 客户端与 iOS 客户端都复现了同一个症状。

证据（当时的快照）：

```
$ grep -c 'on("data"' packages/dsh-remote-bridge/lib/index.js     # 构建产物 11:32:16
0

$ grep -n "on('data'" packages/dsh-remote-bridge/src/host/websocket.ts   # 工作树 11:38:35
126:    socket.on('data', (chunk: Buffer) => { this.feed(chunk) })
```

`src` 里已有修复（注释描述的正是这个症状），`lib` 是修复**之前**构建的。

**结论（现已解除）**：姊妹会话已提交 `1b60230fa fix(remote-bridge): read the upgraded socket so protocol frames are answered` 并重新构建了 `lib`。本文档 §1、§2 的全部数据都是**对这份既有提交产物**跑出来的，被测 host **未打任何本地补丁**。

全程我**没有**修改 `dsh-web` 的任何文件：`git status --porcelain -- packages/dsh-remote-bridge` 在我工作期间始终为空或只有该会话自己的改动，从未出现我的写入。

## 4. 中继链路的两个坑（供父卡与后续客户端复现）

1. **WebSocket 升级必须走 HTTP/1.1。** 用 `curl https://…/ios/v1` 默认走 h2，libcurl 会剥掉逐跳的 `Connection`/`Upgrade` 头，得到 `HTTP/2 404`——这是假阴性，不是路由坏了。加 `--http1.1` 才是 101。`URLSessionWebSocketTask` 走的是 h1，不受影响。
2. **bootstrap token 无法从外部取得。** `/remote-bridge/pair/token` 有 loopback + `Host` 双重门，经中继一律 403（已实测）。令牌必须在 Mac 上取、再带到手机。

---

## 5. 我没验证到的部分

- **真机未跑。** `xcrun devicectl list devices` 显示本机 iPhone 17（`00008150-001C225C3EBB401C`）状态为 `unavailable`（未连接/未信任），因此真机只做到了**签名构建**（`-sdk iphoneos`，`codesign --verify --deep --strict` 通过，Team `P7595YVTRB`，嵌入的是既有通配 profile `iOS Team Provisioning Profile: *`，未新建 profile，未使用 `-allowProvisioningUpdates`），**没有**装到真机上运行。
- **Secure Enclave 路径未在真机验证。** 模拟器没有 Secure Enclave，日志里是 `secure enclave key unavailable (…认证失败…)` 后回落到软件 P-256。SE 的 ACL（`.userPresence`）、换机/恢复备份失效后的重配对，都只在代码里，未经真机证实。
- **二维码扫描未验证。** `DataScannerViewController` 需要 A12+ 与摄像头，模拟器两者都没有；只验证了"不支持时显示 `ContentUnavailableView`"这条分支。
- **`approval.request` / `approval.resolve` 未跑过真实往返。** 客户端实现了它（含两分钟超时、沉默即拒绝的语义），本次闭环里没有工具请求权限，所以这条路径只有单测与代码，没有线上证据。
- **`session.interrupt` 未跑过真实往返。** 同上：UI 有打断按钮，本轮没有在流式中途按下去。
- **`seq` 跳号的真实触发未复现。** 断流检测的单测覆盖了跳号，但线上只出现过"整条连接死掉"这一种，没有制造出"连接活着但丢帧"的场景。
- **中继侧没有任何测量。** 字节数与耗时全部来自应用自己的日志（`URLSession` 层面），没有抓包，因此不含 TLS/HTTP 开销的分解。上表里的"帧字节"是 **UTF-8 文本帧的载荷长度**，不含 WebSocket 帧头、TLS 记录与 TCP/IP 头，所以真实链路字节数高于 `194420 B`。
- **`session.list` 的 860 个会话是宿主机的既有名册。** 我只对自建的一次性会话发过消息；名册规模对 UI 的影响（渲染与传输）没有专门测过。
- **快照里有 12 种本客户端不渲染的持久事件类型**（`system/message`、`request/header`、`step/start` 等，完整清单在日志的 `SYNC` 行）。它们被**如实计数并记日志**，不是被猜成某种行；因此基线的历史渲染是不完整的，但不会伪造。
