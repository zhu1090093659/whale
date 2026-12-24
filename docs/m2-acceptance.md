# M2 端到端验收（父卡）

日期：2026-10-16。执行者：父卡 `ff91b01b-701e-4cc3-b1bb-1f38b261e940`。
规格：`docs/protocol-v1.md`（本仓）。被测 host：`dsh-web` `dev` @ `309a4ab01`（`packages/dsh-remote-bridge`，未打任何本地补丁）。被测客户端：本仓 `Remote/` 的 iOS 应用（`dev.dsh.Whale`）。

原始记录：`docs/evidence/2026-10-16-parent-acceptance-node.log`、`docs/evidence/2026-10-16-parent-acceptance-ios.log`、`docs/evidence/2026-10-16-parent-acceptance-snapshot.log`、`docs/evidence/2026-10-16/2026-10-16-parent-acceptance-ios.png`。

## 0. 结论

**「列会话 → 发一句 → 看到流式输出」在真 iOS 客户端 + 公网 CF 中继上跑通**，用时 15.55 s（从进程启动到 `turn-end`），其中协议帧往返 0.44–0.49 s/次。手机端全程只发过 6 个协议请求帧，没有模型调用、没有工具执行。

同时实测到一个规范缺口（`session.snapshot` 可能整体拒绝），已按父卡裁定写进 `docs/protocol-v1.md` §8。

## 1. 环境

| 角色 | 实体 |
|---|---|
| host | 用户正在运行的桌面宿主（`DSH_PROFILE=desktop`，`DSH_HOME=~/.dsh`），已加载 `@linxin666/dsh-remote-bridge`（`link:` 到 `dsh-web` 工作树） |
| 中继 | `wss://8957f5eb13560cdc.dsh-market.com`（Cloudflare worker 反代到本机隧道，隧道指向 `127.0.0.1:19387`） |
| 独立客户端（父卡自写） | `/tmp/iosaccept/client.mjs`：只用 Node 内建 `WebSocket` + WebCrypto，按 `docs/protocol-v1.md` 从零实现信封、配对、seq 判定与字节计数 |
| 真客户端 | 新建模拟器 `M2Accept`（iPhone 18 Pro / iOS 27.0，UDID `195F3BBE-…`），全新安装、空白 Keychain |
| 被操控的会话 | `session-eaf7fd74-9393-4e25-bf93-1977b3c4edd9`，本次验收专门用 `dsh headless` 新建的一次性会话。**没有向用户的任何既有会话发过消息。** |

**为什么 host 用的是用户正在跑的桌面宿主**：本卡先在一套隔离的 `DSH_HOME=/tmp/dshios` 上按 `dsh --from-default-profile web` + `dsh plugin add link:…` 起了一个专用宿主，它成功挂上了 `/ios/v1`，也能发 bootstrap token，但那个 home 里没有任何 LLM 凭据（`MISSING_CREDENTIAL: llm-deepseek`），跑不出真实的模型回合。验收要求"手机端零模型调用"的前提是 **Mac 端真的有模型在跑**，所以全链路改在唯一具备凭据的宿主上进行；隔离宿主只用于验证路由与配对链路。

## 2. 验收 A：独立 node 客户端（loopback，基线）

命令：`BRIDGE_SESSION=session-eaf7fd74-… BRIDGE_TEXT="Reply with exactly: parent-acceptance-pong-2" node client.mjs http://127.0.0.1:19387 loop`

| 步骤 | 往返 | 帧字节 |
|---|---|---|
| `hello`（未配对） | 31 ms | 115 → 121 |
| `pair.begin` | 1 ms | 8 帧合计 out 1073 B |
| `pair.finish`（`nonce` 16 B，签名 64 B 原始 `r\|\|s`） | 8 ms | 同上 |
| 重连（`?token=<deviceToken>`）→ `hello` | 1 ms | auth=paired |
| `session.list` | 195 ms | 92 741 B（861 个会话） |
| `session.snapshot` | 6 ms | 59 332 B（2 轮，lastSeq=20） |
| `session.prompt` | 18 ms | 50 B |
| 首条 `session.delta` | prompt 应答后 **2 274 ms**（模型自身耗时） | 148 B |
| `seq` 1→9 连续，`turn-end reason=completed` | 9 条事件 | 1 302 B |

本次合计：**发出 1 073 B / 8 帧，收到 154 007 B / 17 帧**。`seq` 全部 `seq-ok`（无跳号）。

## 3. 验收 B：真 iOS 客户端，经公网中继（正题）

启动（bootstrap token 由 Mac 本机取，30 s 内用掉，应用侧等价于扫码）：

```
xcrun simctl launch --console-pty $UDID dev.dsh.Whale \
  -WhaleOrigin wss://8957f5eb13560cdc.dsh-market.com \
  -WhaleBootstrapToken <本机 mint 的一次性 token> \
  -WhaleSession session-eaf7fd74-… \
  -WhalePrompt "Reply with exactly: ios-acceptance-pong"
```

| 时刻（应用相对时） | 事件 | 往返 | 帧字节 |
|---|---|---|---|
| +1.696 s | `LINK dial wss://…/ios/v1` | | |
| +5.557 s | `hello` 发出（拨号→首写 **3.86 s**：DNS + TLS + WS 升级） | | 103 |
| +5.997 s | `hello` 响应 `auth=unpaired` | **440 ms** | 121 |
| +10.242 s | `pair.begin` 响应（`nonce` 16 B） | **458 ms** | 93 |
| +10.737 s | `pair.finish` 响应（签名 64 B，`dev_Yflup-DqiwsHbx01`） | **476 ms** | 128 |
| +13.355 s | `session.list` 响应，**850 个会话 / 91 573 B** | **2 612 ms** | 91 573 |
| +13.807 s | `session.snapshot` → **`ok:false snapshot-too-large`** | 450 ms | 159 |
| +14.287 s | `session.prompt` → `accepted:true` | **480 ms** | 50 |
| +15.523 s | 首条 `session.delta`（prompt 应答后 **1 236 ms**） | | 145 |
| +15.550 s | `seq` 1→7 收齐，`turn-end reason=completed` | 27 ms 内 7 帧 | 1 013 |
| +37.199 s | 应用自己发 `ping`（空闲 21 s）→ `pong` | 1 034 ms | 36 / 36 |
| +67.151 s | 服务端发 `ping` → 应用回 `pong` | 3 ms | 31 / 31 |

应用自己的计数（`AUTO sequence complete` 行）：`sent=835 B/6 帧 recv=92 124 B/6 帧`。
含心跳的整段控制台总量：**发出 1 113 B，收到 93 415 B，合计 94 528 B**。

事件帧原样（中继上收到的）：

```
{"t":"ev","seq":1,"m":"session.delta","p":{"sessionId":"session-eaf7fd74-…","kind":"text","text":"ios","blockIndex":1}}
{"t":"ev","seq":6,"m":"session.delta","p":{"sessionId":"session-eaf7fd74-…","kind":"text","text":"ong","blockIndex":1}}
{"t":"ev","seq":7,"m":"session.delta","p":{"sessionId":"session-eaf7fd74-…","kind":"turn-end","reason":"completed"}}
```

界面证据：`docs/evidence/2026-10-16/2026-10-16-parent-acceptance-ios.png`（顶部 `live` + `paired dev_Yflup-DqiwsHbx01`，850 个会话）。

## 4. 手机端零模型调用、零工具执行

整个闭环里应用**发出过的全部帧**逐条可数：`hello`(103 B) → `pair.begin`(95 B) → `pair.finish`(283 B) → `session.list`(44 B) → `session.snapshot`(106 B) → `session.prompt`(204 B) → `ping`(36 B) → `pong`(31 B)。除此之外没有任何字节，只有一条 socket、一个目标主机。

没有模型端点、没有工具调用：`session.prompt` 只投递一行文本，`session.delta` 里的 `text` 是 Mac 侧 DSH 模型产出的流。应用自身的日志就是这次运行的全部网络记录（`RECV`/`SEND` 行逐帧带字节数）。

## 5. 延迟对照已实测的中继 TTFB

| 量 | 值 |
|---|---|
| 中继 TTFB（本次实测，`curl https://<id>.dsh-market.com/` 冷 TLS） | **1.506 s**（此前基线 1.2–1.4 s） |
| 中继上小帧的应用层往返（hello / pair / prompt） | **0.44–0.49 s** |
| 中继上 91.5 KB 名册的往返 | 2.61 s（同一份名册在 loopback 上 0.20 s） |
| WS 拨号→首写（DNS+TLS+升级） | 3.86 s |
| prompt 应答→首条文本增量（模型自身耗时） | 1.24 s |

判断：**合理**。协议帧本身没有引入额外往返——每个请求正好一个 RTT，量级与"中继一跳"一致；升级握手 3.86 s 比 TTFB 多出 TLS 与 WS 升级，量级也一致。真正贵的是**载荷**：91.5 KB 的名册占了本次收到的 98%，这与子卡 B 在 round 1 记录的成本事实一致，应当作为 M3/M4 的待办（名册分页或字段裁剪），而不是协议缺陷。

## 6. 协议偏差清单

| # | 位置 | 偏差 | 处置 |
|---|---|---|---|
| 1 | `session.snapshot` | 文档说"完整基线"；as-built 是 `session/follow` 定窗口（`maxMessages: 200`）的开帧，**既不是全量历史，也可能整体拒绝** `snapshot-too-large`。实测同一会话 13:02:22 成功（59 332 B / 2 轮）、13:04:52 经中继被拒、13:06:33 又成功（2 983 B / 2 轮）；根因是该会话一轮的原始记录 >400 KB（`system/message` 157 798 B、`request/header` 164 665 B） | **改文档**：`docs/protocol-v1.md` 追加 §8.2/§8.3（父卡裁定：可重试 + 无基线降级），并修正 §2 的"完整基线"措辞。信封与方法名未改，`minor` 保持 0 |
| 2 | `session.list` 响应 | 冻结草案写 `[{…}]`（裸数组），as-built 是 `{sessions:[…]}` | 文档已在 §6-1 校准，父卡复核源码（`connection.ts:331`）**接受** |
| 3 | `hello` 响应 | 草案无 `auth` 字段 | 文档 §6-2 校准，源码 `connection.ts:269` **接受**。实测两端都靠它判断"这次升级带没带上令牌" |
| 4 | `pair.begin` / `pair.finish` | 草案分别只写 `{nonce}` / `{deviceToken}` | 文档 §6-3/§6-4 校准为 `{nonce,expiresAt}` / `{deviceToken,deviceId}`，实测吻合，**接受** |
| 5 | `seq` 语义 | "单调递增"容易与 `session.snapshot.lastSeq` 混为一谈 | 文档 §5 已校准为"按连接从 1 起的计数器"；源码 `envelope.ts:159` 与实测（两端都从 1 起、步长 1）**一致** |
| 6 | `session.delta` 字段 | 草案只冻结了 `kind` | 文档 §3 已细化 `blockIndex`/`callId`/`reason` 等；实测帧与之一致，**接受** |
| 7 | 过程项（非协议） | 子卡 A 的验收要求"PR 进 `dev`"，但实测 `dsh-web` `dev` 与本卡的 bridge 提交都已直接推到 `origin/dev`（`gh pr list` 最新为 #1878，bridge 提交 `8446cdf91`@11:24、`309a4ab01`@12:32 无对应 PR） | **记录不改**。这是流程偏差不是协议偏差；我未核实是否有所有者授权直推。协议本身不受影响 |

除第 1 条外没有发现"实现与文档不一致"的地方；第 1 条也已通过追加文档收敛。

## 7. 顺带复核

- `xcrun swift test`（`Remote/`）：**38 tests in 9 suites passed**，与文档 §7 声称的 38 个用例一致。
- 文档 §1–§4 的每一句可验证断言都在 `309a4ab01` 源码里核对过，对照表见 `docs/protocol-v1.md` §8.1。
- 中继的 loopback 门：`curl https://<id>.dsh-market.com/remote-bridge/pair/token` → **403**（与"令牌只能在本机取"一致）。
- 独立客户端的 `?token=`（退路载体）与 iOS 客户端的握手头两条路径本次都实测走通。

## 8. 我没验证到的部分

1. **真机（iPhone）未跑。** 本次全部跑在模拟器 `M2Accept` 上，真机只由 round 1 做到签名构建（无可用真机连接）。
2. **Secure Enclave 路径未在真机验证。** 模拟器没有 SE，应用日志里是 `secure enclave key unavailable (认证失败)` 后回落软件 P-256；`.userPresence`、换机/恢复备份后的重配对仍只是代码。
3. **二维码扫描未验证。** `DataScannerViewController` 需要 A12+ 与摄像头；本次用启动参数注入 bootstrap token，等价于扫码后的那一步，但不等价于扫码本身。
4. **`approval.request` / `approval.resolve` 未跑过真实往返。** 两轮闭环里都没有工具请求权限。
5. **`session.interrupt` 未跑过真实往返。**
6. **`seq` 跳号未复现。** 只实测了"整条连接死掉"，没有制造"连接活着但丢帧"。
7. **没有抓包。** 字节数全部来自客户端自己的日志（应用层帧载荷），不含 WS 帧头、TLS 记录与 TCP/IP 头，也不含中继侧的量。
8. **中继侧只有本机观测。** 没有 Cloudflare 侧的分析数据。
9. **挂起 ≥60 s 的恢复未由我复跑。** 父卡这一轮做的是"新装 + 一次性闭环"；`≥60 s 后台再回前台重建` 只有 round 1 的记录（`docs/ios-m2-evidence.md` §2）。我做的是启动期的一次后台/前台切换（1.3 s，socket 存活）与两次心跳往返。
10. **未复跑 `snapshot-unavailable`、`unpaired`、`nonce-invalid`、`signature-invalid`、`proto-unsupported` 等负路径。** 只在源码里核对了它们的存在与触发条件。
11. **850 个会话是宿主机的既有名册**，我只对自己建的一次性会话发过消息；名册规模对手机端 UI 的影响没有专门测。
12. **隔离宿主（`/tmp/dshios`）没有跑过模型回合**（缺凭据），它只证明了路由挂载与配对链路。

## 9. 复现

```bash
# 1. 在 Mac 上取一次性 token（30 s 有效，仅本机可达）
curl -s http://127.0.0.1:19387/remote-bridge/pair/token

# 2. 起一个可被操控的一次性会话（不要用既有会话）
dsh headless "Reply with exactly: parent-acceptance-pong"

# 3a. 独立客户端：loopback 全闭环
BRIDGE_SESSION=<session-id> node client.mjs http://127.0.0.1:19387 loop

# 3b. 真客户端：经中继（模拟器）
xcrun simctl launch --console-pty <sim-udid> dev.dsh.Whale \
  -WhaleOrigin wss://<relay-id>.dsh-market.com \
  -WhaleBootstrapToken <token> -WhaleSession <session-id> \
  -WhalePrompt "Reply with exactly: ios-acceptance-pong"
```

## 10. 残留（父卡自己造的，已清理/待清理）

已清理：隔离宿主进程与 `/tmp/dshios`、模拟器 `M2Accept`、本轮注册的 3 个设备令牌行（`~/.dsh/remote-bridge/devices.json`）。

未清理、需要写明的残留：

- 两个一次性会话仍在宿主机名册里：`session-eaf7fd74-9393-4e25-bf93-1977b3c4edd9`（本轮验收）、`session-3632a428-eb82-4fd2-9a52-04a448b61edc`（round 1 验收）。它们位于 `~/.dsh/sessions/--private-tmp--/`；删目录即可移除，但删宿主名册属于对用户状态的可逆性操作，留待用户决定。
- 设备行的删除在**下一次宿主启动**才生效（名册每进程只读一次），当前运行的桌面宿主内存里仍持有这三行。
