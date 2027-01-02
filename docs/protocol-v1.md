# 协议 v1（权威规格）

## 0. 状态与归属

状态：**已冻结**（as-built 校准 + 验收期补充）。
归属：父卡 `ff91b01b-701e-4cc3-b1bb-1f38b261e940` 冻结**信封、方法名与主题名**；§1–§7 由子卡 B（iOS 客户端，`d516e798-…`）首次落盘，§8 由父卡在端到端验收后追加。

父卡裁定（2026-10-16，对照 `dsh-web` `dev` @ `309a4ab01` 的源码逐条复核）：

- §1–§5 的信封、方法名、主题名与父卡冻结草案**一致**，没有做任何 wire 变更，`minor` **保持 0**。
- §6 的十条校准**全部接受**：都是对 as-built 行为的如实补充，没有一条改动信封字段名或方法名，因此不构成契约变更。
- §8 是验收期追加的补充与规范缺口，同样是**追加**，不是修改。§8.3 是父卡对客户端的裁定，也不改 wire。
- §9 是**名册元数据扩展**（2026-10-16，独立变更）：只**追加**可选字段与一个只读方法，既有字段语义、方法名与 `minor` 一律不变；老客户端忽略新键即可。
- §12 是**任务看板扩展**（2026-10-17，独立变更）：只**追加**一个能力名、三个方法与一个主题，并把 `hello.r.minor` 由 0 提到 1；不声明 `board.v1` 的客户端行为与之前逐字一致。
- §16 是**名册收窄**（2026-10-18，独立变更）：`session.list` 不再返回已归档会话，并把 `hello.r.minor` 由 4 提到 5。没有新字段、新方法或新主题；不声明新能力的客户端行为与之前逐字一致，只是名册少了它本来也在隐藏的行。
- §21 是**会话 fork 扩展**（2026-10-20，独立变更）：只**追加**一个能力名 `session.fork.v1` 与一个方法 `session.fork`；`hello.r.minor` 单独在位时由 7 提到 8，与 `dev` 既有十二项合并后停在 11（§21.1）。不新增主题与错误码。未公告该能力的客户端**一帧都不发**，线程血缘由客户端记在本机。
- §22 是**子代理线程的基线锚点**（2026-10-20，独立变更）：trim 基线的 entry 白名单加入 `subagent/catalog`，其 `data` 末尾可选带 `callId`（与 §13.3 同名同义）；不新增方法、主题与能力名，`minor` 不动。它取代了 [§13.6](./protocol-v1.md#136-本次未做) 里那句话。
- §40 是 **Android / FCM 推送扩展**（2026-12-24，独立变更）：追加能力名 `push.fcm.v1` 与 `push.register` 的可选 `platform` 键；旧 APNs 请求保持原义，Android 只在宿主公告新能力后登记 FCM。

> 阅读须知：§1–§5 是**按 dsh-web 里已合入的 host 实现逐字校对过的实际线路**，不是设想。§6 逐条列出它与父卡冻结草案的差异。§8 记录验收期实测到的、草案与 §1–§6 都没说清的两件事。

参考实现（唯一权威）：

- `dsh-web/packages/dsh-remote-bridge/src/core/protocol.ts`（方法名、主题名、错误码、路径常量）
- `…/src/core/envelope.ts`（信封、10 MiB 上限、方向校验、按连接的事件序号）
- `…/src/host/websocket.ts`（RFC 6455 握手与帧循环）
- `…/src/core/connection.ts`（方法分派、订阅、心跳）
- `…/src/core/dsh-frames.ts`（DSH 帧 → `session.delta` 的映射）
- `…/README.md`（对客户端可见的说明）

---

## 1. 信封

一条 JSON 文本帧一个对象，单帧 ≤ **10485760 字节（10 MiB）**（2026-10-16 由 256 KiB 提高，见 §9.5），按**收到的 UTF-8 字节数**在解析前判定；超限即拒，不分配解析后的对象图。

> **AEAD 封装修订（2026-12-26）**：这里的 10 MiB 约束的是 AEAD 封装前与解开后的协议 v1 内层 JSON 帧，不是增加版本头、GCM 标签与 base64url 编码后的外层信封。合法内层帧密封后体积必然增大，iOS 与安卓接收端都不得因外层超过 10 MiB 而报 AEAD 协议错误或断线；内层帧仍由协议信封解码器按 10 MiB 判定。缘由与安卓修复见 [安卓 AEAD 大帧兼容、连接恢复与前后台保活](../.agents/notes/implemented/bug-fix/2026-12-26-android-aead-sync-and-background-connection.md)。

| 方向 | 形状 |
|---|---|
| 客户端 → 服务端 | `{"t":"req","id":<uint>,"m":"<method>","p":{…}}` |
| 服务端 → 客户端（成功） | `{"t":"res","id":<uint>,"ok":true,"r":{…}}` |
| 服务端 → 客户端（拒绝） | `{"t":"res","id":<uint>,"ok":false,"e":{"code":"<str>","msg":"<str>"}}` |
| 服务端 → 客户端（事件） | `{"t":"ev","seq":<uint>,"m":"<topic>","p":{…}}` |
| 双向心跳 | `{"t":"ping","ts":<ms>}` / `{"t":"pong","ts":<ms>}` |

约束：

- `id` 是非负安全整数。客户端自选起始值，只需在一条连接内唯一。
- `p`/`r`/`e` 均为 JSON 对象。
- 客户端只允许发 `req`、`ping`、`pong`；发 `res`/`ev` 会被判 `direction-violation`。
- 心跳由服务端在**空闲 20 s** 后发起（`IDLE_PING_MS = 20_000`）；客户端收到 `ping` 必须回 `pong`。客户端也可以自己发 `ping` 来探活。

## 2. 方法集

路径：WebSocket 升级 `GET /ios/v1`（确切路径，无版本前缀、无查询串语义）。

| 方法 | 请求 `p` | 响应 `r` |
|---|---|---|
| `hello` | `{proto:1, minor:0, client:"<name>", cap:["session.stream.v1"]}` | `{proto, minor, server:"dsh-remote-bridge", resume:"snapshot", auth:"paired"\|"unpaired"}` |
| `session.list` | `{}` | `{sessions:[{id, title, updatedAt, agentRunning, cwd?, parentSessionId?, origin?, blank?, archived?}]}`（后五项见 §9） |
| `session.titles` | `{ids:[…]}`（≤100） | `{titles:{"<id>":"<title>"}}`（见 §9） |
| `session.snapshot` | `{sessionId, maxBytes?}` | `{turns:[…], lastSeq:<uint>, hasMore?}`（见 §9.5） |
| `session.history` | `{sessionId, before?, maxBytes?}` | `{turns:[…], nextBefore?, hasMore}`（见 §9.5） |
| `session.prompt` | `{sessionId, text, requestId}` | `{accepted:true}` |
| `session.interrupt` | `{sessionId}` | `{ok:true}` |
| `pair.begin` | `{token}` | `{nonce, expiresAt}` |
| `pair.finish` | `{devicePubKey, signature}` | `{deviceToken, deviceId}` |
| `approval.resolve` | `{id, decision}` | `{ok:true}` |

要点：

- `hello` 是唯一能在**未配对**连接上调用的握手方法，且它的 `auth` 字段是客户端判断"这次升级带没带上有效设备令牌"的**唯一**手段。
- `session.list` 的 `title` 恒为 `""`：harness 的会话名册没有标题字段，标题只在重命名请求里出现。**名字的正规来源是 §9 的 `session.titles`**；`title` 字段为兼容保留（桥若已缓存到该会话的标题，可以顺手填上）。`updatedAt` 是 host 侧毫秒时间戳，`agentRunning` 由 `running` 字段映射。
- `session.snapshot` 是**基线**，不是增量。它顺带**打开并持有**该会话的 follow 订阅，之后该会话的增量就以 `session.delta` 事件继续走这条连接。
  父卡补充（见 §8.2）：这条基线是 `session/follow` 的**开帧窗口**，桥侧固定带 `maxMessages: 200`，所以它**不保证覆盖全部历史**，并且可能整体拒绝 `snapshot-too-large`——草案里"完整基线"四个字读作"可替换本地记录的一份基线"，不是"全部历史"。
- `session.prompt` 的发送模式由宿主当前 `ui-conversation.busyEnter` 决定（`steer` 或 `queue`，缺失或非法时回退 `queue`）；`clientTimeZone` 由服务端用 host 的 IANA 时区填充，客户端无法指定。`requestId` 是**幂等键**：同一会话内同一 `requestId` 只发送一次，重复调用直接回 `{accepted:true}` 而不再发送。持久 `user-message` 增量表示该消息已实际进入对话记录；客户端应在收到它时按当下位置落入时间线，不能因为发送时回合仍在运行就把它推迟到 `turn-end`。
- `session.interrupt` 只取消当前回合，**不**断开订阅。
- `session.snapshot` 会把基线里最老的整轮丢弃，直到能塞进一帧；连一轮都塞不下时以 `snapshot-too-large` 拒绝。

## 3. 事件主题

| 主题 | 载荷 |
|---|---|
| `session.delta` | `{sessionId, kind, …}` |
| `approval.request` | `{sessionId, id, summary, toolName, state?}` |

`session.delta` 的 `kind` 与附加字段：

| kind | 附加字段 | 含义 |
|---|---|---|
| `text` | `{text, blockIndex}` | 助手正文增量 |
| `reasoning` | `{text, blockIndex}` | 思考增量 |
| `tool-call` | `{callId, name, argumentsDelta}` | 工具调用增量；`argumentsDelta` **可以是空串** |
| `tool-result` | `{callId, output, isError}` | 工具结果 |
| `turn-end` | `{reason}` | 回合结束；`reason` 不是 `completed` 即为异常结束 |

- 工具调用的参数是**增量**的，客户端自己拼；一条完整的调用不会被重发。若某次调用先以流式增量出现过，之后那条持久化 `tool/call` 事件不会再被当作第二次增量下发，否则客户端会把参数重复追加。
- `approval.request` 的 `summary` 取自 harness 的展示理由（优先客户端语言，其次英文，最后退回工具名）。payload 可选字段 `state` 取值 `"open"` 或 `"settled"`，字段缺省等于 `"open"`（老客户端忽略未知键，行为退化为今天：卡片留到被答或被拒）。`approval.resolve` 的 `decision` 只能是 `allowed-once` 或 `rejected`，语义不变。**无人应答的请求两分钟后按 `unavailable` 处理，harness 视为拒绝——沉默永远不等于同意**，桥自己的 120 秒倒计时不变。
- **认领即让位，先答者胜（2026-11-07 修订）**：只有在**至少有一个已配对客户端在线**时，bridge 才会认领这个请求（否则直接交给下一个应答者，不占用）；认领成立并发出首次广播后，bridge **立即把同一道审批交给宿主自己的应答链**（浏览器 GUI 的那张卡），不再独占。两端同时持有卡片，先答者胜：
  - **宿主链先答**：宿主审批链给出真实决策时，bridge 广播 `approval.request` 且 `state: "settled"` 并释放认领；客户端收到后立即移除内存卡片并删除本地磁盘行。宿主审批链在没有任何面板接单时会 resolve 成 fail-closed 的 `'unavailable'`，那是「没人接单」而不是「面板作了决定」，因此**不结算认领**；宿主链 `reject` 同理不是判决，认领保留，手机仍可作答。
  - **手机先答**：bridge 把手机的决策返回宿主并释放认领；宿主链之后到达的结算被忽略，不二次结算、不二次广播。取舍见[决策记录](../.agents/notes/implemented/architecture/2026-11-07-claim-yields-first-answer-wins.md)。
- `approval.request` 的**首次送达不受任何能力名限制**：只要连接已配对就广播，客户端声明什么不影响这一次。§19（2026-10-18 追加）的 `approvals.v1` 只影响**第二次**送达——客户端在 `hello` 里声明它之后，bridge 才把仍未结算的 `approval.request` 重放给这个新连接。该能力名刻意不进桥端 `SERVED_CAPABILITIES`，也不伴随 `minor` 升级。

**审批认领的结论已由 §38 复核并维持**：手机不在线时桥仍然不认领审批，两分钟的 `unavailable` 与"沉默永远不等于同意"一个字不动。§38 只把"要不要给审批一个窗口 T"这个独立决策结掉——结论是不给，理由与代价写在 §38.1 与 §38.7。

## 4. 鉴权

> **公网入口修订（2026-12-26）**：本节 `Bearer` 首选与 `?token=` 退路仅适用于回环与局域网直连；不可信公网入口的强制帧级 AEAD、`#token=` 配对码与错误透传见 [公网 AEAD 客户端决策记录](../.agents/notes/implemented/architecture/2026-12-26-public-relay-aead-client.md)（历史正文不改写）。

- 设备令牌通过升级请求头 `Authorization: Bearer <deviceToken>` 携带，这是**首选**载体。
- `?token=<deviceToken>` 是给无法设置握手头的客户端的退路。注意它会把设备令牌暴露给中继、Cloudflare 边缘和 origin 访问日志。
- **不复刻浏览器 cookie。** 浏览器凭据绑定归一化 authority，经中继不可用；native 客户端有自己的令牌。
- 未配对连接只允许三个方法：`hello`、`pair.begin`、`pair.finish`。其余一律在分派前回 `unpaired`，任何会话/审批/名册面都不可达。

### 配对

1. `GET /remote-bridge/pair/token` 取一次性 bootstrap token。此端点有**两重 loopback 门**：socket 地址必须是 loopback，**且** `Host` 头必须指向本机（`127.0.0.1` / `localhost` / `[::1]`，端口忽略）。隧道请求的 `Host` 是公网名，因此**必然 403**。
   → **推论（对客户端是硬约束）**：手机**永远无法自己取到 bootstrap token**。令牌必须从 Mac 上取得并带到手机：二维码，或手工输入。参考实现取到的是
   `{"token":"…","expiresAt":<ms>,"url":"ws://127.0.0.1:3080/ios/v1?token=…"}`。
   token 只存在于内存，**30 秒过期**，被第一次 `pair.begin` 消耗。
2. `pair.begin {token}` → `{nonce, expiresAt}`。nonce 是 16 字节随机数的**无填充 base64url** 文本，60 秒有效，被第一次 `pair.finish` 消耗（**先消耗后验签**，所以错签名也会烧掉 nonce）。
3. 客户端对 **nonce 解码后的原始字节**做 ES256 签名。
   - **签名值必须是原始的 64 字节 `r||s`**（WebCrypto 与 CryptoKit 的默认产出），不是 DER 包装。host 先查长度再验签。
   - `devicePubKey` 是公钥的 **X.509 SubjectPublicKeyInfo, DER 编码**，base64url。host 校验曲线必须是 P-256。
4. `pair.finish` → `{deviceToken, deviceId}`。设备令牌是 32 字节随机数的 base64url，host **只存它的 SHA-256**，所以名册文件本身不是凭据。

客户端持久化：**Keychain**，`AfterFirstUnlock`。Secure Enclave P-256 私钥不可导出、不可迁移，换机/恢复备份/改生物识别都会失效，因此**"重扫二维码"必须是 30 秒内走完的常规流程，不是异常路径**。

## 5. 断流恢复

**服务端不做增量补发。** 客户端发现断流或 `seq` 跳号，就重新调 `session.snapshot` 拿完整基线，用它**整体替换**本地记录。服务端只保证 `seq` 单调。

`seq` 的精确语义（**草案没说清，以本节为准**）：

- `seq` 是**这条连接自己**的事件计数器，从 **1** 开始，只数"这条连接收到了什么"。
- `session.snapshot` 的 `lastSeq` 是 **harness 的流游标**，与 `seq` 是**两个不同的计数器**。
- **两者永远不可比较。** 断流判断只能看同一条连接内 `seq` 是否连续（期望 `prev+1`）；换连接则计数器重置，必须重新拉基线。
- 恢复状态属于客户端，不在服务端。

## 6. 与父卡冻结草案的偏差

逐条：**草案说 / 实测是 / 影响**。信封字段名与方法名均未改动。

| # | 位置 | 草案 | 实测（as-built） | 处置 |
|---|---|---|---|---|
| 1 | `session.list` 响应 | `→ [{id,title,updatedAt,agentRunning}]`（裸数组） | `→ {sessions:[{…}]}` | 校准文档。裸数组会让客户端直接解析失败。 |
| 2 | `hello` 响应 | `→ {proto,minor,server,resume}` | 多一个 `auth:"paired"\|"unpaired"` | 校准文档。这是判断升级是否带上有效令牌的唯一手段，客户端必须读。 |
| 3 | `pair.begin` 响应 | `→ {nonce}` | `→ {nonce, expiresAt}` | 校准文档；`expiresAt` 便于 UI 提示剩余时间。 |
| 4 | `pair.finish` 响应 | `→ {deviceToken}` | `→ {deviceToken, deviceId}` | 校准文档；`deviceId` 是名册里的稳定标识，值得展示与记日志。 |
| 5 | `seq` 语义 | "`seq` 单调递增；客户端据此判断是否断流"，且 `session.snapshot` 的 `lastSeq` 暗示与之同序 | `seq` 是**按连接**从 1 起的计数器；`lastSeq` 是 harness 游标；**二者不可比较** | **按 §5 校准**（本文件为准）。这是对客户端行为影响最大的一条：若把两者当同一计数器，重连后必然误判为"跳号"并陷入反复拉基线。 |
| 6 | `session.delta` 字段 | 只给了 `kind` 的取值 | 另有 `blockIndex`（text/reasoning）、`callId`/`name`/`argumentsDelta`（tool-call）、`callId`/`output`/`isError`（tool-result）、`reason`（turn-end） | 补充细化，不改变语义。 |
| 7 | `session.snapshot` 失败面 | 未提 | 可能以 `snapshot-unavailable` 或 `snapshot-too-large` 拒绝；基线会**丢弃最老的整轮**以求塞进一帧 | 补充。客户端必须把这两种拒绝当正常失败面显示，而不是当作"空会话"。 |
| 8 | 错误码集合 | 未穷举 | bridge 自有码共 14 个（`unpaired`/`unknown-method`/`invalid-args`/`proto-unsupported`/`token-invalid`/`nonce-invalid`/`signature-invalid`/`approval-unknown`/`snapshot-unavailable`/`snapshot-too-large`/`internal`/`frame-too-large`/`malformed`/`direction-violation`），另有 DSH 网关自己的码（如 `service-unavailable`、`arguments-invalid`）**原样穿过** | 补充。客户端的码表必须是开放的，不能穷举后拒绝未知码。 |
| 9 | 帧上限的度量点 | "单帧 ≤ 256KB" | 按**收到的 UTF-8 字节数、在解析前**判定 | 补充实现细节。 |
| 10 | 未配对方法白名单 | 未提 | 恰好三个：`hello`、`pair.begin`、`pair.finish` | 补充。决定了配对的 UI 顺序：必须先连上（未配对）才能 `pair.begin`。 |

**没有任何一条需要改信封或方法名**，所以 `minor` 保持 0。

## 7. 验证

- host 侧的纯逻辑单测在 `dsh-web/packages/dsh-remote-bridge`（含真实的 P-256 签名验证）。
- 客户端的信封编解码、`seq` 连续性、重连退避、配对字节约定、快照渲染在 `Remote/Tests/RemoteKitTests`（38 个用例），并有一组默认跳过的**真机（真 host）集成用例**，用 `BRIDGE_IT_BASE=http://127.0.0.1:19395 xcrun swift test --filter LiveBridge` 运行。
- 2026-10-16 的实际闭环记录见 `docs/ios-m2-evidence.md`。
- 父卡的独立端到端验收（独立 node 客户端 + 真 iOS 客户端经中继）见 `docs/m2-acceptance.md`；`xcrun swift test` 在 2026-10-16 复跑为 **38 tests in 9 suites passed**。

---

## 8. 验收期补充（父卡，2026-10-16）

本节由父卡在端到端验收后追加（原始记录见 `docs/m2-acceptance.md`）。**没有改动信封、方法名、主题名**，`minor` 保持 0。

### 8.1 复核范围

父卡对 `dsh-web` `dev` @ `309a4ab01` 的源码逐条核对了 §1–§4 里每一句可验证的断言，全部成立：

| 断言 | 实现位置 |
|---|---|
| 256 KiB 上限、按收到的 UTF-8 字节数、解析前判定 | `src/core/envelope.ts:24,97`；`src/host/websocket.ts:262` |
| 客户端只能发 `req`/`ping`/`pong` | `src/core/envelope.ts:120` |
| 空闲 20 s 心跳 | `src/core/connection.ts:56` |
| 每连接 `seq` 从 1 起 | `src/core/envelope.ts:159` |
| 未配对只放行三个方法，无 loopback 豁免 | `src/core/connection.ts:245` |
| `session.list` 的 `title` 恒为 `""`、`agentRunning = running` | `src/core/connection.ts:326,328` |
| `session.prompt` 必带 `requestId`；模式取宿主 `busyEnter`（默认 `queue`），并带 host 时区 | `src/core/connection.ts:347-362` |
| `hello` 的 `auth` 是判断是否带令牌的唯一手段 | `src/core/connection.ts:269` |
| bootstrap token 30 s、nonce 60 s | `src/core/pairing.ts:13,15` |
| 审批沉默两分钟按 `unavailable` 处理；`decision ∈ allowed-once\|rejected` | `src/core/approvals.ts:15,20` |

### 8.2 `session.snapshot` 的基线是窗口，而且可能整体拒绝

`session.snapshot` 取的是 `session/follow` 的**开帧**，桥侧固定请求 `{assistantStream:true, maxMessages:200}`（`src/core/connection.ts:415-420,435-463`）。两点后果：

1. **它不是全量历史。** 落在窗口之外的旧轮次不在基线里，客户端不能把它当作"服务端有全部历史"的依据。
2. **它可能整体拒绝。** 桥侧只丢**整轮**（`src/core/connection.ts:515-523`）：当窗口里最新那一轮自己就超过 256 KiB 时无轮可丢，只能回 `snapshot-too-large`。

实测（同一会话 `session-eaf7fd74-…`、同一宿主、同一份 bridge 产物）：

| 时刻 | 调用方 | 结果 |
|---|---|---|
| 13:02:22 | 父卡独立 node 客户端（loopback） | `ok`，2 轮，payload 59 332 B |
| 13:04:52 | **iOS 客户端，经 CF 中继** | `ok:false`，`snapshot-too-large` |
| 13:06:33 | 父卡独立 node 客户端（loopback） | `ok`，2 轮，payload 2 983 B |

根因在会话记录里直接可见：该会话有一轮（`seq` 23–34）的原始记录合计 400 KB 以上，其中 `system/message` 157 798 B、`request/header` 164 665 B。宿主插件越多，一轮的请求头越大——这是常态，不是异常会话。

### 8.3 客户端处置（父卡裁定）

`snapshot-too-large` 是**可重试的临时失败面**，而不是"这个会话坏了"：

- 收到它应**带退避重试**：窗口随会话推进滑动，重试常常直接成功。
- 重试仍失败则进入**无基线降级**：保留实时 `session.delta` 流，并把"这段历史无法对齐"如实显示给用户；不得把失败伪装成"空会话"。
- 服务端在 v1 不做增量补发，也不为此新增方法。M3 若要修，正确做法是把超大的整轮记录**从基线投影里过滤掉**，而不是放宽帧上限。

### 8.4 未改动的部分

信封字段名、方法名、主题名一字未动，`minor` 保持 0；§8.2 用到的拒绝码 `snapshot-too-large` 本就在 §6 的错误码集合里。

---

## 9. 名册元数据扩展（2026-10-16）

本节由**独立变更**追加，动机只有一个：手机名册只显示会话 id，操作者无法分辨谁是谁；而工作区、会话树、空会话、归档这些区分维度全部是 host 侧概念，客户端无从推导。**只追加**，不改任何既有字段的语义、方法名或信封，`minor` 保持 0。

触发这一节的两个事实（源码可核）：

- 官方名册行 `SessionSummary` **没有 title 字段**（`@deepseek-ai/dsh-api-session-controller/lib/types/types.d.ts:159-170`），所以 `session.list` 的 `title` 只能是 `""`。
- 但它**有** `cwd?`、`parentSessionId?`、`origin?: 'subagent'`、`blank`、`running`、`projections?`——桥此前只取了 `id/updatedAt/running`，其余全部丢弃。
- 名字是**逐会话**存在的（`@deepseek-ai/dsh-session-title/lib/types/index.d.ts:123` 的 `SessionTitleService.get(session)`，另有 `SessionRenameRequest/Value` 与 `session/title` 事件），**没有**"名册级列标题"的接口。

### 9.1 `session.list` 追加的可选键

| 键 | 类型 | 来源 / 语义 |
|---|---|---|
| `cwd` | string | `SessionSummary.cwd`。工作区身份的**唯一**依据；键缺失 = 未知（不要当作空串） |
| `parentSessionId` | string | `SessionSummary.parentSessionId`；子代理或分叉的来源会话 |
| `origin` | `"subagent"` | `SessionSummary.origin`；仅该值 |
| `blank` | bool | `SessionSummary.blank`；尚无内容的会话 |
| `archived` | bool | 归档状态。**仅当 host 能从可靠来源确定时才发**；拿不到就省略该键，客户端必须把"键缺失"与 `false` 区分开 |

既有键 `id`/`title`/`updatedAt`/`agentRunning` 一个不改、一个不删。

### 9.2 新方法 `session.titles`（只读）

| 项 | 约定 |
|---|---|
| 请求 | `{"ids":["<sessionId>", …]}`，一批 **≤100**；空数组或超限回 `invalid-args` |
| 响应 | `{"titles":{"<id>":"<title>", …}}`；无标题或未知 id 映射到 `""`（**不要省略键**，客户端按返回集合判断哪些已问过） |
| 鉴权 | 与其它方法一致：未配对的连接回 `unpaired` 拒绝，**没有** loopback 豁免 |
| 成本 | 桥在 host 进程内，必须走 `SessionTitleService.get` 而不是逐会话开 follow 流（后者是 N 条流）；**必须带缓存**，同一 id 不重复取 |

### 9.3 兼容性

- 只追加：老客户端收到多余键会忽略；新客户端在**老 host** 上必须优雅降级（名字退回 id、`cwd` 缺失归入"未标注工作区"、`archived` 缺失即不做该档筛选）。
- 不新增错误码：`invalid-args` 与 `unpaired` 都是既有码（见 §6）。

### 9.4 本次**未**做

- **改名**：`SessionRenameRequest` 是写入路径，验收标准与只读展示不同，本轮不做。
- **归档的可操作**：只做"隐藏已归档"这一档只读筛选，不提供归档/取消归档。
- **手动排序写回 host**：手动顺序先只存在于客户端本地，不新增写入接口。

### 9.5 帧预算与历史分页（2026-10-16，同日第二次追加）

帧上限由 256 KiB 提高为 **10 MiB（10485760 字节）**；§1 的数值已随之更新，§8 的历史记录保持原样。

两个能力都是**公告即生效**（`hello.cap` 里出现才变，不出现则逐字节维持旧行为，含"忽略请求里的 `maxBytes`"）：

| 能力 | 声明后的变化 |
|---|---|
| `session.snapshot.trim.v1` | 开帧基线只发客户端会渲染的 entry（`user/message`、`assistant/message`、`tool/call`、`tool/result`）。顺序固定为**先裁 entry → 再按帧上限丢整轮 → 仍装不下才 `snapshot-too-large`**；回合外壳、保留顺序与 `lastSeq` 不变 |
| `session.snapshot.page.v1` | `session.snapshot` 只回**最新一页**，预算取 `maxBytes`（默认 524288 = 512 KiB）；响应多一个 `hasMore`，**不给 `nextBefore`**——下一页游标就是本页最旧那条 entry 的 `seq`。声明该能力的连接上 `snapshot-too-large` 不再可能出现（单条超预算独占一页） |

`session.history`（只读，与 `session.snapshot` 分开；后者仍是"最新窗口 + 建立 follow 订阅"）：

- 请求 `{sessionId, before?, maxBytes?}`：`before` 是**持久 seq 水位**（取 `seq` 严格小于它的 entry），省略即最新页。
- 响应 `{turns, nextBefore?, hasMore}`；`hasMore=false` 时不给 `nextBefore`。
- **按 entry 切，不按 turn 切**：一轮的 entries 可跨页（回合外壳带自己的 `seq`/`endSeq`/`reason`），单条 entry 超过整页预算时**独占一页，绝不拒绝**。纯读，不改订阅状态，可反复调用。

实测（同一会话；与 §8.2 是同一台宿主的不同时刻）：首屏 **3,559,583 B → 521,036 B**（≈1/6.8，`hasMore=true`），
走完 **7 页 / 312 条 entry / 0 重复 / 最大页 511.2 KiB ≤ 512 KiB**，合计与不分页时一致；打开到首屏可见 **391–446 ms → 63–90 ms**。

**已知边界（本轮明确不修）**：`session.history` 只能回溯到**开帧窗口的最旧 entry**（宿主 `maxMessages: 200`）；
更旧内容需要宿主的 `session/page`（已实测可用），按用户 2026-10-16 的裁定留待下一轮。

### 9.6 本次取代的旧裁定

- §8.3 的"**不要放宽帧上限**"被取代：用户明确要求把上限提到 10 MB（实现为 10 MiB），同时基线分页让"大会话秒开"不再依赖放宽上限。取代的依据与实测见 §9.5 与 `docs/evidence/2026-10-16-subagent-session-history.md`。
- §1 的帧上限数值与 §2 的方法表以本节为准；**§8 是历史记录，逐字保持原样**（它记录的是对 `309a4ab01` 的核对结论）。

---

## 10. 输入框对等扩展（2026-10-17）

动机：手机端输入框只有纯文本，且订阅中的会话看不到**别人在桌面发的提示词**。本节把附件、权限模式、模型与思考档位补进线路，并新增两种增量。**全部是追加**：新增 4 个方法、2 种 delta kind、1 个 `session.prompt` 键；既有字段语义、方法名、信封一律不变，`minor` 保持 0。

### 10.1 `session.delta` 新增两种 kind

| kind | 附加字段 | 来源（DSH 侧） |
|---|---|---|
| `user-message` | `{text, messageId?, attachments?}` | 持久事件 `user/message` |
| `usage` | `{usage, turn?, step?}` | 持久事件 `assistant/message` 的 `usage` |

`user-message`：

- `text` = `content` 里所有 `{type:'text'}` 块的 `text` 按**原顺序**以 `\n` 拼接；没有 text 块时为空串。image / file 块**不进** text。
- `attachments` = 数组，元素 `{attachmentId, mediaType, name?}`，**只为** `{type:'image', attachment:<ImageAttachmentRef>}` 块生成（ref 嵌套在块自己的 `attachment` 键下），顺序与 `content` 一致。键缺失 = 该消息没有附件。
- `messageId` = 该 `UserMessage.id`。
- **幂等**：桥侧 `MessageIndex`（每连接 512 条上限）保证一条持久 `user/message` 只发一次。客户端另按 `messageId` 去重（`UserMessageLedger`），重复到达不得产生第二行；同一套账本也**抑制宿主回显的手机自己那条**，否则每次发送都会多出一行——这是本节实现时补上的规则，此前 `appendUserMessage` 并不认 `messageId`。
- 这条增量让"别人在桌面发的提示词"立刻出现在订阅中的手机上，**无需重拉基线**；它**不替代**基线，基线仍是唯一权威的全量来源。

`usage`：

- `usage` 直取 `TokenUsage`，数值原样不换算：`{inputTokens, outputTokens, totalTokens?, cacheReadTokens?, cacheWriteTokens?, reasoningTokens?}`。
- `turn` / `step` 取自该 `assistant/message` 事件的 data。
- **只有该事件真的带 `usage` 时才发**；缺失即不发这条 delta，客户端不得把缺失推断为 0。

### 10.2 附件

`session.prompt` 请求新增**可选**键 `attachments`：

```
{ sessionId, text, requestId, attachments?: [ { mediaType, data, name? } ] }
```

- `data` 是**无 `data:` 前缀的标准 base64**；`mediaType ∈ image/png | image/jpeg | image/webp | image/gif`。
- 桥把它转成 harness 的 image content part（`{type:'image', mediaType, data, name?}`）与 `text` 一起提交同一条 prompt。
- **上限**：每个附件的 base64 文本 **≤ 6 MiB**（约 4.5 MiB 原始字节），且整条 prompt 帧仍须满足 §1 的 10 MiB。超限回 `invalid-args`，`msg` 里必须带该附件的名字与字节数。
- **失败语义**：任何附件被拒不意味着"部分发送"——**整条 prompt 不提交**，不静默丢弃，客户端必须保留草稿并明确报错。
- **发送前检查**：协议的 10 MiB 内帧预算不变。没有协商上行分片、且承载只允许单条 10 MiB 消息时，客户端还要核对完整请求密封后的实际占用（含可选 W1 前缀）。超出时本地拒绝，保留图片和草稿；不拆成多条提问，也不改变 §1 的接收语义。

新方法 `session.attachment`（只读，供客户端渲染缩略图）：

| 项 | 约定 |
|---|---|
| 请求 | `{sessionId, attachmentId}` |
| 响应 | `{attachment:{attachmentId, mediaType, bytes?, width?, height?, name?}, data:"<base64>"}` |
| 编码 | `data` 是**纯 base64，无前缀**（harness 原样返回） |
| 前置 | 图片必须被该会话的真实图片块引用；桥验证归属，查无匹配时返回 `attachment-not-referenced` |
| 缓存 | 桥可按订阅或会话水位复用已验证的引用元数据，不缓存图片内容；每次从宿主读取字节 |
| 超限 | 附件本身超过桥帧上限时无法回传，桥回 `frame-too-large`；客户端显示占位，不得当作"没有附件" |

- 字段名以 harness 的 `ImageAttachmentRef` 为准：`attachmentId` / `mediaType` / `bytes` / `width` / `height` / `name?`——**是 `bytes`，不是 `byteSize`**。桥原样透传，不重命名任何字段。
- 手机仍然只发 `{sessionId, attachmentId}`。宿主 `session/attachment` 的 `sessionId` 只限定权限范围；桥须从对应会话的原始记录恢复完整的 `attachment: ImageAttachmentRef`，不能使用手机自报的引用、路径或文本中看似引用的内容。回包标识必须与请求一致。
- 客户端将按 ID 和按路径（§39）读取的截图合计限制为每条连接同时两张。等待空位不占用响应时限；切换连接时不把原队列转发给新连接。此限制不作用于发送消息和心跳。
- 这里**没有**独立的上传方法：附件随 `session.prompt` 的同一帧走完，`session.attachment` 只负责把已持久化的图片取回来。客户端所谓"先上传"只能是"先在本地按契约单位校验，再用一帧发出去"。

### 10.3 权限模式

新方法 `session.permissions`（只读）：

```
{ sessionId } -> {
  current: { id, name, sandbox?, approval? },
  options: [ { id, name, description? } ],
  custom: bool
}
```

- 来源：host 进程内 `ctx.permissionPresets.catalog()`（预设表）与 `current(session)`（当前折叠值）。
- `current.id` 是**当前生效的预设名**。当前状态不对应任何预设时 `id = "custom"`、`custom = true`，并把两个旋钮的真实值放进 `sandbox` / `approval`。
- 两旋钮取值：`sandbox ∈ read-only | workspace-write | danger-full-access`；`approval ∈ ask | never`。
- `options` 只含**可设置**的预设；过滤掉的是派生态 `custom`。`auto` 若被 `catalog()` 广播就保留——Auto 集成在线时它确实可设置，强行过滤反而造出"`current=auto` 却不在 `options`"的自相矛盾。
- **冷会话**：`current` 与 `set` 都需要 host 进程内的**活 `Session` 对象**，而 `session.list` 会列出磁盘上已冷却的会话。这类会话没有真实答案，桥**以 harness 码 `session/not-found` 明确拒绝**，不拿默认值冒充，也不返回空选项表。

新方法 `session.setPermission`：

```
{ sessionId, id } -> { ok: true, current: { …同 session.permissions 的 current } }
```

- 语义等价于桌面的 `/permission <id>`：桥在 host 进程内调 `permissionPresets.set(session, id)`，它 append `permission/preset` 与两个旋钮事件。桌面 GUI 读同一投影，因此**自动同步**，不需要额外改桌面。
- `id` 不在 `options` 里 → `invalid-args`。
- **只影响后续回合**，不改变进行中回合已做出的决定；失败不产生任何状态变更。
- 与 `approval.request` **刻意分开**：后者是单次工具审批（`approval.resolve`），本方法改的是会话级持久模式，二者不互相替代。

### 10.4 模型与思考档位

新方法 `session.models`（只读）：

```
{ sessionId } -> {
  current: { provider, model, reasoningEffort? },
  default: { provider, model },
  groups: [ { id, name, models: [ { id, name, description?,
      reasoning?: { efforts: [ { id, name, description? } ], defaultEffort? },
      preferredEffort? } ] } ],
  failures: [ { id, name, message } ]
}
```

- 来源：`session/modelCatalog`（`groups` / `failures` / `default` 原样透传）+ `session/projections` 的 `modelSelection`。
- `current` = `modelSelection.next ?? modelSelection.lastUsed ?? catalog.default`——**必须是折叠值，不得用默认值冒充**。
- 响应**刻意不含** `routableProviders`：客户端的分组列表完全由 `groups` 决定，多一个键只会多一处可能与 `groups` 不一致的真值。
- `groups[].models[].preferredEffort` 是可选字符串：**宿主自己的偏好表**里为这一对 `{provider, model}` 记住的那一档。它与 `reasoning.defaultEffort` **不是一回事**——后者是没人选过档时模型的默认，前者是有人选过、被宿主记住的那一档。**表里没有这一对时不出现这个键**：不是 `null`，不是空串。
- 偏好表**整个宿主一份**，键是 `provider + model`，**跨会话共用**：同一台 Mac 上另一个会话的同一模型读到的是同一档。

新方法 `session.setModel`：

```
{ sessionId, provider, model, effort? } -> { ok: true, current: { …同 session.models 的 current } }
```

- 语义等价于 `session/selectModel`；桥转发后回显 harness 的 `selected`。
- **在下一轮生效**：`selectModel` 只登记下一轮的选择（`modelSelection.pending`）。桥的响应与客户端文案**都不得声称**对进行中的回合生效。
- 未知 provider / model / effort → 原样穿过 harness 的 `session/model-unavailable`。
- **没有 `effort` 时按表回填**：请求里不带 `effort` 时，桥按 `provider + model` 查偏好表，命中就把那一档当 `reasoningEffort` 传给 `session/selectModel`；表里没有这一对就维持旧行为——不传。本方法**只读**这张表，不写：记住一档只能走 `session.setEffort`。
- **回填的档必须还在该模型的 `reasoning.efforts` 里**：harness 换过档位阶梯之后，表里那一档可能已经是这个模型不认的旧名，传上去只会换来一个 `session/model-unavailable`，让**模型**切不过去——而失败的原因与模型无关。所以命中但不在阶梯里的档按未命中处理：不传（客户端与桥两侧同一条，见 `ModelCatalog.rememberedEffort` 与 §10.4 的 `session.setEffort` 校验）。

新方法 `session.setEffort`：

```
{ sessionId, provider, model, effort } -> {
  ok: true,
  saved: { provider, model, effort },
  current: { …同 session.models 的 current }
}
```

- **写表，不切模型**：对「不是当前选择」的模型，桥**绝不调用** `session/selectModel`——那是另一件事，由 `session.setModel` 负责。
- 当 `{provider, model}` **正是**该会话折叠出来的当前选择（`next ?? lastUsed ?? 默认`）时，同一请求里再调一次 `session/selectModel`，同一模型带新的 `reasoningEffort`，把 harness 回的 `selected` 作为 `current` 回显；否则 `current` 回该会话的折叠值。
- 未知 provider / model，或 `effort` 不在该模型 `reasoning.efforts` 里 → `invalid-args`。**不新增桥自有码。**
- 对当前选择写档位等价于 `session.setModel` 的下一轮语义：它落在**下一轮**，不改变进行中回合；对非当前选择则连下一轮都不影响，只是记住。
- **桥的顺序是「先落盘偏好表，再（仅当那一对正是折叠出来的当前选择时）调一次 `session/selectModel`」**。所以当 `selectModel` 那一步失败时，表里**已经是新档**，只有 `current` 没动，桥回一个失败。客户端必须按这个顺序理解失败：一次失败**不等于什么都没写**，不能拿「回滚到点之前」当默认反应，而应再读一次 `session.models`，以宿主答案落库。这条顺序是 §10.4 的一部分，不是客户端实现细节。

### 10.5 兼容性

- 老客户端：忽略未知 delta kind 与未知键，行为逐字节不变。`preferredEffort` 是这类未知键之一：不认它的客户端读到的是它认得的那些键，一个字节都没变；它也永远不会发出 `session.setEffort`。
- 新客户端在老 host 上：`session.permissions` / `session.setPermission` / `session.models` / `session.setModel` / `session.setEffort` 会回 `unknown-method`。此时对应 chip 必须**隐藏或禁用并说明原因**，不得点了没反应。
- `session.setEffort` 的 `unknown-method` **只关掉写档位这一件事**：它是关于 host 的一条事实（这台 host 存着偏好表），客户端把它记成一枚**独立标记**，之后不再发这个请求；`session.models` 与 `session.setModel` 照旧可用，模型选择与模型内的档位选择都不受影响。第一次（也是唯一一次）碰到 `unknown-method` 的那次点击仍要给出原因，因为那是操作者唯一一次能被通知的机会。
- 错误码保持兼容：沿用 `invalid-args` / `frame-too-large` / `unknown-method`；`attachment-not-referenced` 也可由桥在校验会话归属时返回。其余为 harness 原样码（如 `session/model-unavailable`），客户端码表保持开放。


### 10.6 已知限制（实现后回写，2026-10-17）

- **偏好表是宿主上的一个文件，不是进程内内存**：表落在 `$DSH_HOME/remote-bridge/model-efforts.json`，**桥进程重启后仍在**，跨会话共用（键 `provider + model`）。它会丢的场合是宿主数据目录被删或被换掉：换成另一台宿主之后，`preferredEffort` 也随之不再出现，这是「没有记录」，不是「记录被清空成空串」。反过来，**换手机不影响它**：同一台宿主上换一个客户端连过来，表还在，档位也还在。客户端**不**在本地替它记一份：那会造出第二个真值，和宿主的表随时可能不一致。
- **上下文占用只给 token 数，不给百分比**：本协议没有任何「模型上下文窗口大小」字段，`ModelCatalogModel` 只有 `description` 字符串。要出百分比就得编一个分母，所以状态行超宽时只保留 `ctx <tokens>`（提示侧 token 数）。要改这一条，正确做法是等 harness 提供结构化窗口尺寸，而不是客户端猜。
- **没有独立的上传方法**：见 §10.2 末条——附件与 prompt 同一帧走完。
- **冷会话读不到也切不了权限**：见 §10.3 的冷会话条。
- **端到端不在本卡的自测范围内**：宿主侧由 `tests/composer.spec.ts`（真实 `BridgeConnection` + 可控流）与既有回归覆盖；客户端由 `RemoteKit` 用例覆盖，跑法见 `Remote/README.md` 的 Tests 段（`cd Remote && xcrun swift test`）。这里**不写死用例数**：宿主那边的 spec 与本仓的用例都在各自演进，写进协议文档的数字只会一次次过期。桌面 ↔ 手机的真实往返由用户按 `docs/evidence/2026-10-17-composer-parity-acceptance.md` 与 `scripts/composer-parity-e2e.mjs` 自行执行——本卡证据到「帧映射正确 + 两侧单测全绿 + 真机布局截图」为止。

## 11. 用户提问扩展（2026-10-17）

宿主早就有「向用户提问」这件事，协议 v1 此前没有把它接到手机上：`ask_user_question` 只在转录里留一条记录，回答只能回到宿主自己的 UI。§11 补上通道，能力名 `questions.v1`，形状与 §10 一致：**公告即生效**，不声明就逐字节维持旧行为。

### 11.1 新事件 `question.request`

```
{ sessionId, callId, state: "open" | "continued" | "settled",
  questions: [ { id, question, header?, detail?,
                 options?: [ { label, description? } ], multiSelect? } ],
  expiresAt? }
```

- 只在发起方声明了 `questions.v1` 时推送；未声明者收不到任何此类帧。
- 同一 `callId` 会再次公告：先是 `open`；宿主改动它自己的 deadline 时仍是 `open`（只更新 `expiresAt`）；宿主前台等待到期后变成 `continued`；问题在任一端被结算后广播 `state: "settled"`。客户端必须按 `callId` **就地更新**（收到 `settled` 即退掉卡片并删掉本地持久化行），不得叠第二张卡。
- `callId` 对客户端是 **opaque 句柄**，不要从中推断任何东西。带 `wait.callId` 的提问用宿主的真实 ToolCallId；阻塞式提问（工具 schema 不声明 `timeout`）没有它，由 bridge 自己铸造（`bridge:` 前缀）。
- `expiresAt` 可选，单位是 epoch **毫秒**（客户端按 `Date(timeIntervalSince1970: expiresAt / 1000)` 解读）。只有 timed ask 才有：bridge 认领后订阅宿主的 `attachWait`，把首帧 `remainingMs` 换算成绝对时刻，随同一条 `question.request` 发出；宿主之后改动 deadline 时用同一 `callId` 重发，**最多每秒一次**。阻塞式提问没有任何 deadline，永不携带该字段——bridge 不发明超时。
- 上述订阅在**换算出的宿主 deadline 到点**、以及认领结算/撤回时关闭。关掉是语义要求不是清理：宿主在有等待方挂着时会压住自己的截止定时器，桥不放手就永远不会出现 `continued`。

### 11.2 新方法 `question.answer`

```
{ sessionId, callId, answers: [ { id, selected: [String], custom?: String } ] } -> { ok: true }
```

- 每个问题恰有一条回答；跳过的问题按 `{ id, selected: [] }` 送。
- 单选：`custom` **覆盖** `selected`（此时 `selected` 应为空）；多选：`custom` **补充** `selected`。
- 两种提问走两条不同的落地路径，但线路上是同一个方法：
  - **open**：bridge 在进程内认领了宿主的 waterfall，回答就是结算它持有的那个 promise。
  - **continued**：转调宿主的 `answer` RPC。宿主那个方法**只接受 continued 问题**（`continued(agent).find(...)` 找不到即返回 false），所以 open 态不能走它。
- 错误码：`question-unknown`（该 `callId` 不是本 bridge 认领的，或问题已被别处结算）、`invalid-args`；宿主错误原样穿过。
- **认领即让位，先答者胜（2026-11-07 修订）**：bridge 认领宿主的 `user-questions/request` waterfall 之后，**立即把同一道题交给宿主自己的应答链**（浏览器 GUI 的那张卡），不再独占。两端同时持有卡片，先答者胜：
  - **宿主链先答** → bridge 向已声明 `questions.v1` 的连接广播 `question.request` 且 `state: "settled"`，释放认领，`question.list`（§24）与重放立刻不再列出它。
  - **手机先答** → bridge 把自己的答案返回宿主；宿主链之后到达的结算被忽略，不二次结算、不二次广播。
  - **宿主链 `reject` 不是判决**：认领保留，手机仍可作答。
  - 帧形状、能力名、`hello.r.minor` 都不变。取舍见[决策记录](../.agents/notes/implemented/architecture/2026-11-07-claim-yields-first-answer-wins.md)。

### 11.3 兼容性

- 老客户端：不声明 `questions.v1` → 收不到事件，`question.answer` 回 `unknown-method`，其余行为不变。
- 新客户端在老 bridge 上：永远收不到 `question.request`，因此**不该**渲染任何提问卡；这不是错误态，是这个能力不存在。
- 无声明者不保留认领：在线但无人声明 `questions.v1` 时，bridge 立刻撤回认领并把请求 `next()` 让给下一个应答者，不保留空认领；认领成立后即刻让位给宿主自己的应答链，两端同时可答（见 §11.2）。
- 客户端码表保持开放：`question-unknown` 之外的未知码不得被读成「问题已消失」。

### 11.4 已知限制（2026-10-17）

- **阻塞式提问永不超时**：工具 schema 没有 `timeout` 时宿主本来就没有 deadline，bridge 也不伪造一个。在手机与宿主自己的应答链都未作答之前，它就一直是 `open`；只有任一端作答、最后一个已配对客户端掉线且宽限窗口到期（§11.5）或 bridge 卸载才释放。
- **`expiresAt` 已发送（2026-10-17 补齐，原「暂不发送」）**：timed ask 的 `question.request` 现在带宿主自己的绝对 deadline，取值路径、节流与订阅释放见 §11.1；阻塞式提问仍然永不携带（宿主对它本来就没有 deadline）。
- **客户端卡片还没有倒计时文案**：`RemoteKit` 已解析该字段（`Remote/Sources/RemoteKit/Questions.swift` 的 `QuestionRequest.expiresAt`），但 `Remote/App/QuestionCardView.swift` 的头行只按 `state` 显示 `Waiting on you` / `The host moved on`，所以帧里有了值卡片外观也不会变；要显示剩余秒数得改那张卡，不属于桥侧改动。
- **真机帧时间未测**：卡片与门控的验证是模拟器 UI 测试（渲染、选项、作答可用性）与单测（帧形状、解析、失效清理），不是设备端时延数据。
- **端到端未接真宿主**：bridge 侧用替身驱动 waterfall；客户端侧用 fixture 宿主。两半各自绿，但「真宿主 → 真手机」这条往返仍需一次人工确认。
- **手机端的跳题与收起（2026-10-19 追加，客户端行为）**：跳过一道题就是把它按 §11.2 的空作答 `{ id, selected: [] }` 送出，算作该题已完成；它不是第二种线路形状，桥与宿主都不为此改动一个字。跳过非最后一道时界面翻到下一道，跳过最后一道即整批提交（与桌面 `skipQuestion` → `submitDrafts` 同款）。**收起不是取消**：卡片离开屏幕**不发任何帧**，问题仍是 `open`，宿主仍在等，桥的认领也不释放；这份状态只存在于客户端进程内、不落盘，重启客户端后卡片照旧出现——宿主从未被告知过这次收起。重新展开的入口是该会话转录里的 `ask_user_question` 行：阻塞式提问的 `callId` 由桥铸造（`bridge:` 前缀）而转录行记的是宿主的 `toolCallId`，两者永不相等，所以只有带 `timeout` 的提问才可能被某一行精确认领，其余情况按会话展开该会话全部收起的卡。取舍与被否的备选见[决策记录](../.agents/notes/implemented/feature/2026-10-19-question-card-skip-and-dismiss.md)。

### 11.5 认领宽限窗口（2026-10-23 追加）

状态：**追加**。不改 §11.1–§11.3 的帧、能力名与 `question.answer` 的任何形状；取代 §11.4 里"只有客户端全部掉线或 bridge 卸载才释放"这句的时机，释放本身与语义一个字都没变。

动机是手机那一侧的一条硬事实：通知只带 `whale://session/<id>`（§28.4），而手机能画出提问卡、能作答的唯一条件是**桥仍持有这次认领**。iOS 会把后台的 App 挂起、socket 随之断开几十秒（真机 2026-10-23 实测一次 19.9 秒），桥若在这一刻立刻放掉认领，等于替手机把问题判给了宿主自己的答案链：Mac 上出现卡片，而用户随后点通知回来时，手机上任何地方都不该还有它。

- **窗口值 60 秒**（dsh-web `dsh-remote-bridge` 的 `QUESTION_CLAIM_GRACE_MS`）。窗口只由"最后一次配对设备离开"启动，只在确有认领时启动，不会被后来的离开延长，桥卸载（`dispose()`）时立即释放、不留定时器。
- **窗口内**：任一**已配对**连接声明 `questions.v1` 即取消这次释放，并按 §11.1 的重放把桥仍持有的提问交给它，回答照走 §11.2。自 2026-11-07「认领即让位」（§11.2）落地起，宿主自己的应答链在认领成立那一刻就已启动，若窗口内宿主链先答，则按 §11.2 立即广播 `state: "settled"` 并释放认领。
- **窗口到期**：按原来的方式释放——`withdrawAll()` 把每个仍处于 open 的提问交还给在认领时已经启动并记忆化的宿主应答链，日志话术不变。
- **审批不拿窗口**：最后一部手机离开时 `approval.request` 仍然立刻判为放弃（§10 的"电话不答即拒绝"），因为审批背后是 agent 自己的等待。
- **代价消解（2026-11-07 修订）**：由于宿主应答链在认领成立当拍即已启动，60 秒宽限窗口只保留手机重连拿回卡片的资格，**不再推迟桌面浏览器面板出现卡片，也不再让阻塞式提问的 agent 多等**。
- **顺带修正**：重放现在按认领自己的 `state` 发（`continued` 不再被写成 `open`）。此前一条已被宿主越过前台等待期的提问，重连后会被手机读成"还在等"。
- **已知边界**：取消只由"已配对连接 attach"触发；一个未配对的 socket 在窗口内 attach 不会取消这次释放（它本来也收不到重放）。窗口之外仍救不回来——那是"通知可能活得比提问更久"的剩余部分，靠窗口长度调节，客户端规则补不了。

---

## 12. 任务看板扩展（2026-10-17）

状态：**追加**。不改动 §1–§11 的任何信封字段、方法名与主题名；只新增一个能力名、三个方法、一个主题，并把 `hello.r.minor` 由 0 提到 1。

### 12.1 归属

看板语义**不归桥**。桥只发布一个通用扩展缝（cordis 服务 `remoteBridge`：`registerMethods(table)` 与 `broadcast(topic, payload, capability?)`），方法名、主题名与载荷归注册它的插件 `@linxin666/dsh-task-board-remote`（`dsh-web/packages/dsh-task-board-remote`）。该插件未挂载时，三个方法一律 `unknown-method`，主题永不投递——这是**能力不存在**，不是错误态。

### 12.2 能力

`hello` 的 `cap` 数组声明 `board.v1`。未声明：三个方法回 `unknown-method`（与 §11 的 `questions.v1` 同一判据）；连接未配对：回 `unpaired`，与本桥其它方法一致——能力声明不能越权。

### 12.3 方法

| 方法 | 请求 `p` | 响应 `r` |
|---|---|---|
| `board.snapshot` | `{}` | `{snapshot}` |
| `board.options` | `{}` | `{verification:{settings,contract,catalog}, meta:{sessionDefaultPermission?, cardDefaults?, maxSubtaskDepth?, teamRunAvailable?, goalRunEnabled?}}` |
| `board.apply` | `{requestId, action}` | `{snapshot, revision}` |

- `snapshot` 与看板宿主的 `TaskBoardSnapshot` 同形，**逐字转发**：桥与插件都不解释 `tasks` 里的任何字段（`schemaVersion`/`revision`/`tasks`/`scheduler`/`power`/`extensions` …）。任务卡加字段因此不需要改本规格。
- `board.apply` 的 `action` 是看板 `TaskBoardAction` 的 JSON 形态（`create`/`update`/`move`/`archive`/`restore`/`delete`/`settle`/`record-external-outcome`/`reset-verification`/`extension-action`），逐字交宿主 `apply()`。**拒绝语义归宿主**：宿主拒绝即 `{ok:false, e:{code:"board-refused", msg:"<宿主原文>"}}`，客户端按原文提示，不得再造一套判定。
- `requestId` 是**幂等键**，作用域为本连接：同一 `requestId` 重复调用直接回上一次的响应，不再施加一次 action。客户端每次施加必须换新键。
- `board.options.verification.catalog` 是宿主的模型目录，也是手机上模型路由与推理强度 id 的**唯一**来源；出现执行目标控件时以它为准，不允许手打 `provider/model`。
- 错误码：`board-unavailable`（看板插件在但宿主抛错或 `snapshot()` 不可用；全量快照撞 §1 的 10 MiB 上限也算这一类，本版不分页）、`board-refused`、`invalid-args`、`unknown-method`、`unpaired`。宿主自身的错误文本随 `board-refused` 原文穿出，不另立码表。

### 12.4 主题

`board.changed`，载荷 `{revision}`。

- 只投递给**已配对且声明 `board.v1`** 的连接。
- 事件**只带 revision，不带任务表**——与浏览器半区的 SSE 同一策略（宿主 `eventPayload()` 本身也只给 revision/scheduler/power），客户端收到后重取 `board.snapshot`。
- 服务端合并：一波订阅回调合并为一次投递，一批变更最多投一帧。

### 12.5 双向同步的语义边界

- 手机与 PC 读的是**同一份宿主 ledger**，没有第二份权威，也没有 CRDT：写入只有一条路径（`board.apply` → 宿主 `apply()`）。
- `revision` 只用于**落后检测**：客户端本地 revision 小于事件里的 revision 时先重取快照；它**不是乐观锁**，宿主不会因为版本落后拒写。
- 冲突是**最后写入胜**。手机端不需要、也不得编造「他人正在编辑」的互斥状态。

### 12.6 已知限制

- 全量快照没有分页；任务数极大时整帧撞 10 MiB 上限，只能以 `board-unavailable` 拒绝。
- 主题只描述「有变更」，不描述「变了什么」：手机端任何一次刷新都是全量重取，宿主不提供增量。
- `board.options` 的模型目录由宿主按当前 cohort 现算，手机端不得长期缓存，每次进入设置区都要重取。

---

## 13. 子代理线程扩展（2026-10-18）

状态：**追加**。不改动 §1–§12 的任何信封字段、方法名、主题名与既有错误码；只新增一个能力名、一种 delta kind、一个可选对象，并把 `hello.r.minor` 由 1 提到 2（先例是 §12 新增看板 kind 时把 minor 由 0 提到 1）。

动机只有一个：手机要能把一个子代理会话渲染成父会话里的线程。这需要三件 host 侧事实，而它们今天都不在线路上——一条消息**是谁说的**、某次 `tool/call`**派出了一个子代理**、子会话**读不读得到**。

### 13.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.r.capabilities` | 新键，本桥自己服务的能力名数组：`session.snapshot.trim.v1`、`session.snapshot.page.v1`、`questions.v1`、`subagent.thread.v1`。插件注册的能力**不在**其中（桥不是它的作者，客户端照旧从插件文档得知） |
| `hello.r.minor` | `2`（原 `1`） |
| `subagent.thread.v1` | 声明它才会收到 §13.3 的 `subagent` delta。§13.2 的 `actor` **不受**该能力约束：它只是给既有 delta 与快照 entry 加一个可选键 |

`capabilities` 是公告，不是协商：未声明的连接照旧只收到它本来就收到的帧。

### 13.2 `user-message` 的 `actor`（可选对象，不新增 kind）

`session.delta` 的 `user-message` 与快照里 `user/message` entry 都可能多一个 `actor`：

| 键 | 类型 | 语义 |
|---|---|---|
| `kind` | `"human" \| "agent" \| "system"` | 本协议唯一的来源分类 |
| `sourceKind` | string | 宿主 `data.source.kind` **逐字** |
| `sessionId` | string | 仅 agent：宿主 `source.senderSessionId` |
| `label` | string | 仅当宿主自己写了 `source.label` |

派生规则是机械的，不含判断：

| 宿主 `source.kind` | `actor.kind` | 附加字段 |
|---|---|---|
| `user`、`user-approval` | `human` | — |
| `agent-message` | `agent` | `sessionId = source.senderSessionId` |
| `subagent-settled` | `agent` | `sessionId = source.senderSessionId`（存在时才给） |
| 其它任意值 | `system` | 只带 `sourceKind`，逐字 |

两条边界：**从不丢弃**——一个本协议没见过的 `source.kind` 照样成为 `system` + 原文；**从不猜**——事件没有 `source`、或 `source.kind` 不是非空字符串时，整个 `actor` 键省略，而不是补一个 `system`。

实测来源样例（本机真实 durable 日志）：`{"kind":"agent-message","form":"relay","senderSessionId":"1aeb3698-…"}`、`{"kind":"subagent-settled","form":"notice","summary":"…","senderSessionId":"1aeb3698-…"}`、`{"kind":"user","rpcId":"…","clientTimeZone":"Asia/Shanghai"}`。

快照里的位置是 **entry 顶层**（与 `seq`/`time`/`type`/`data` 同级），与 delta 的顶层 `actor` 同形；`data` 仍是宿主原记录，原样转发，不把 `actor` 塞进 `data`。没声明任何能力的客户端看到的只是多一个它不读的键。

### 13.3 新 delta kind `subagent`（能力 `subagent.thread.v1`）

| 键 | 类型 | 语义 |
|---|---|---|
| `kind` | `"subagent"` | 已注册一个新的子代理会话 |
| `childId` | string | 子会话 id；缺失时**不发**这条 delta |
| `label` | string | 宿主给的名字（目录事件的 `label`） |
| `mode` | string | 宿主报的续跑模式，逐字（如 `continuable`） |
| `callId` | string | 派生它的那次 `tool/call`；**不确定就省略** |

来源是持久事件 `subagent/catalog`（实测：`{"version":0,"childId":"1aeb3698-…","childCreatedAt":1792278835470,"mode":"continuable","label":"Thread probe"}`），它是父日志里唯一的 `subagent/*` 事件，只登记、不含子代理内容。

`callId` 关联规则：取**同一个 turn+step 内紧邻其前的那条 `tool/call`**。只有它可判定时才给：

- `turn/start` 或 `step/start` 之后该 turn+step 里**恰好一条** `tool/call` → 用它；
- 该 turn+step 里一条都没有、有两条以上、或同一条 call 已经关联过另一个 child → **省略** `callId`，猜出来的 id 会把线程挂到错的卡片上；
- turn / step 上下文未知 → 省略。

### 13.4 子会话跟随：放宽与校验规则

旧行为：一个子代理会话只能被宿主按委派地址读取，客户端侧把"读不到"渲染成解释而不是失败。本次**放宽跟随**，同时用一条校验规则把它钉住。

规则（`session.snapshot` 与 `session.history` 同一判据）：

1. 本连接**已经授权**的会话可以直接跟随：名册把它作为普通会话列出来（行上不带 `origin:"subagent"`），或本连接已经成功打开过它。
2. 一个子会话（名册行带 `origin:"subagent"` 与 `parentSessionId`）只有当它挂靠的父会话属于第 1 条时才可跟随。
3. 子会话自己的名册行**不**构成授权：否则一次被拒的读取就会教会这个连接在下一次重试里读它。
4. 父不可解析、或解析到一个未被授权的会话 → 仍然拒绝，错误码 `session-not-followable`，并且**不为它打开任何 follow 流**。
5. 名册完全不认识的 id 维持旧路径：由宿主自己对它作答。

安全性：这条放宽不引入任意会话读取通道。可跟随的集合只能顺着**调用方已经走过的路径**往下长一层（打开父 → 读它的子 → 读了子才能读它的孙），且每一步的父子关系都来自宿主名册，不是客户端自报的地址。

### 13.5 兼容性

- 老客户端（不声明 `subagent.thread.v1`）：收不到 `subagent` delta，必须按未知 kind 忽略；`user-message` 与快照 entry 上多出的 `actor` 是不读即忽略的键。
- 新客户端在老 host（`minor=1`、无 `capabilities`）：不显示线程头行、不显示来源标签，其余行为与本扩展之前逐字节一致。
- `minor` 由 1 变 2 只表示"多了一种 kind 与一个可选对象"；`proto` 仍为 1，方法名、主题名、错误码语义不变。

### 13.6 本次**未**做

- 不新增方法、不新增主题：线程复用 `session.delta` 与既有 `sessionId` 订阅（一条连接本来就能同时持有多个会话流）。
- 快照裁剪的 entry 白名单不加入 `subagent/catalog`：线程头行来自 live delta，历史里的线程头行留待下一轮。
- 不为 `subagent-settled` 单独 mint 事件：它本来就是一条 `user/message`，§13.2 已让它带上 `actor`。
- 没有客户端/设备身份：`source` 只到"种类"，因此 `actor.kind === "human"` 仍分不出手机还是桌面。

---

## 14. 后台任务扩展（2026-10-18）

状态：**追加**。不改动 §1–§13 的任何信封字段、方法名、主题名与既有错误码；只新增一个能力名 `jobs.v1`、一个方法 `jobs.list`、一个主题 `jobs.changed`，并把 `hello.r.minor` 由 2 提到 3（先例是 §13 把 minor 由 1 提到 2）。

动机只有一个：手机导航栏要显示「N 个后台任务」并能把它们列出来，而这些任务今天完全不在线路上。

### 14.1 归属：任务归宿主，且按会话归属

后台任务**不归桥**。宿主进程里的 `ctx.jobs`（`@deepseek-ai/dsh-jobs` 的 `JobRegistry`）是唯一权威，`dsh-api-job-controller` 的 `job` Remote 命名空间只是它的一个投影。桥读的是同一个 `ctx.jobs`，所以这里没有第二份状态、没有轮询、也没有桥自己发明的状态枚举。

一条必须先说清的事实：**后台任务归会话所有，宿主没有「全局任务表」。** `JobRegistry.list(caller?: SessionId)` 是按 owner 设防的读——点一个会话，得到「该会话自己的任务 + 所有无主任务」；不点会话，得到「只有无主任务」。这**两个**才是宿主自己给出的 scope，不是一个全局视图。本扩展原样发布这两个 scope，**不伪造**跨会话的全局列表：那要么是多开 N 个设防读再聚合，要么是桥自己造一份状态，两条路都是第二权威。

三句话把语义写死：

- 后台任务归会话所有；宿主没有全局任务表，本扩展不伪造一个。
- `unowned` scope **不是**「全部」，它是**没有任何会话拥有的**那些任务。
- 客户端两个 scope 都要，就**调两次**。

### 14.2 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.r.capabilities` | 数组增一项 `jobs.v1`：`session.snapshot.trim.v1`、`session.snapshot.page.v1`、`questions.v1`、`subagent.thread.v1`、`jobs.v1` |
| `hello.r.minor` | `3`（原 `2`） |
| 声明 `jobs.v1` 才有的 | `jobs.list` 方法与 `jobs.changed` 主题。未声明：方法回 `unknown-method`（与 §11、§13 同一判据），主题永不投递给它 |
| 连接未配对 | 回 `unpaired`，与其它方法一致——能力声明不能越权 |

`capabilities` 是公告，不是协商：未声明的连接收到的帧与本扩展之前逐字节一致。

### 14.3 方法 `jobs.list`

| 请求 `p` | 响应 `r` |
|---|---|
| `{}` 或 `{sessionId}` | `{sessionId?, scope, jobs:[...]}` |

| 键 | 类型 | 语义 |
|---|---|---|
| `sessionId` | string | 仅 `scope:"session"`：回显请求里的那个会话 id；`unowned` 时**整个键省略** |
| `scope` | `"session" \| "unowned"` | 本次列的是宿主哪个 scope |
| `jobs[].id` | string | 宿主 `JobView.id`，逐字 |
| `jobs[].kind` | string | 宿主 `JobView.kind`，逐字。**开放字符串**，不是本协议的枚举 |
| `jobs[].status` | string | 宿主 `JobView.status`，逐字。今天取值是 `running`/`stopping`/`completed`/`killed`/`failed`，但客户端**不得穷举后拒绝未知值** |
| `jobs[].label` | string | 宿主 `JobView.label`，逐字。宿主**没有** `title` 字段，`label` 就是它的一行描述；宿主给空串时省略 |
| `jobs[].ownerSessionId` | string | 宿主 `JobView.owner`，逐字。**省略即「无主」**，不是「未知」 |
| `jobs[].startedAt` | number | 宿主 `JobView.startedAt`，epoch 毫秒 |
| `jobs[].finishedAt` | number | 宿主 `JobView.finishedAt`，epoch 毫秒；任务在跑时省略 |

字段来源是宿主类型声明 `@deepseek-ai/dsh-jobs` `lib/types/view.d.ts` 的 `JobView`（第 54–93 行），经 `@deepseek-ai/dsh-api-job-controller` 的 `job/list` 帧 `{type:'rows', jobs}` 投影。**投影是逐字段显式的**：宿主的 `output`（环偏移与 spill 路径）、`progress`、`detail`、`outputLimitBytes` 都不上线，**没有任何输出字节**。

其它约定：

- 一个载荷最多 `200` 行；超出部分不发布（任务数达到这个量级时，导航栏的计数已经失去意义）。
- 一次调用同时**订阅**这个 scope（见 §14.5）：`jobs.list` 是这条通道唯一的入口。
- 错误码：`invalid-args`（`sessionId` 不是非空字符串）、`jobs-unavailable`（本宿主没有挂载任务插件，即没有 `ctx.jobs`）、`session-not-followable`（该会话是委派子会话，而其父会话不在本连接可读范围，见 §13.4）、`unknown-method`、`unpaired`。

### 14.4 主题 `jobs.changed`

载荷与方法响应**逐字相同的一个盒子**：`{sessionId?, scope, jobs:[...]}`。客户端解析导航栏计数与刷新列表用的是同一个形状，因此不需要两套解析，也不会把两个 scope 的集合混在一起（`scope` 与 `sessionId` 就是它们的身份）。

| 项 | 约定 |
|---|---|
| 何时发布 | 该 scope 的**可见集合**发生变化：任务出现、状态变更、或者结束 |
| 绝不发布 | 任务输出追加。宿主的 `output` 事件只报 id 与新的总偏移，它**不动任何一行**，桥在这一层直接丢弃 |
| 合并窗口 | `100 ms`，与宿主 `dsh-api-job-controller` 的 `observeFlushMs` 默认值相同，所以浏览器半区与手机对同一集合的刷新节奏一致 |
| 去重 | 窗口到期后**整集重读**一次；投影与上一次发给该连接的结果相同则不发帧 |
| 投递对象 | 只投给"问过这个 scope"的连接，见 §14.5 |

### 14.5 订阅规则：只发你问过的 scope

- `jobs.changed` 只对**本连接用 `jobs.list` 问过**的 scope key 投递：某个具体会话 id，或者 `unowned`。
- **声明了 `jobs.v1` 但一次都没调 `jobs.list` 的连接收不到任何任务帧**，并且桥也不会为它订阅或读取任何 scope。
- 连接断开即撤销该连接的全部 scope 订阅；最后一个订阅者离开时，桥连宿主的事件流一起退订，不再占用任何读。
- 理由很直接：否则 N 个打开着的会话就是 N 份任务集同时在往一个什么都没问的手机上推。

### 14.6 兼容性

- 老客户端（不声明 `jobs.v1`）：`jobs.list` 回 `unknown-method`，收不到 `jobs.changed`；它本来就不会调这个方法和读这个主题，因此行为与本扩展之前逐字节一致。
- 新客户端在老 host（`minor=2`、`capabilities` 里没有 `jobs.v1`）：不显示任务计数、不进入任务列表，其余行为不变。**不得**把"没有这个能力"渲染成"零个后台任务"。
- `minor` 由 2 变 3 只表示"多了一个方法、一个主题与一个能力名"；`proto` 仍为 1，任何既有方法名、主题名、错误码语义都不变。

### 14.7 本次**未**做（越界清单）

- **`job.kill` 不做。** 写路径需要自己的审批故事（谁能杀、在哪个界面确认、杀错了怎么交代），那是另一张卡的事；本扩展是**只读**的。
- **`job/follow` 的输出流不做。** 手机只看「有几个任务、分别是什么状态」，不看输出字节；把输出搬上线会同时引入字节游标、`lossy` 与环形缓冲淘汰，那是第三条通道。
- **不改 `session/prompt` 与任何既有方法。** 本扩展不碰输入框、不改 `session.delta`、不新增 delta kind。
- **不做跨会话聚合。** 见 §14.1：宿主的幂等读只有两个 scope，桥不替它编第三个。

### 14.8 已知限制

- `jobs.list` 是**同步读**：宿主 registry 在内存里投影，所以它便宜到可以按需回答，但集合极大时（见 §14.3 的 200 行上限）只能截断，不做分页。
- 合并窗口是**时间**而不是**序号**：客户端拿到的永远是"窗口那一刻的真实集合"，不是逐条事件的重放。想要历史请自己比对前后两个 `jobs` 数组。
- `unowned` scope 与某个会话 scope 会有交集（无主任务同时出现在两者里）；这是宿主自己的设防语义，不是桥的重复投递。

---

## 15. 增量应答（2026-10-18）

状态：**追加**。不改动 §1–§14 的任何信封字段、方法名、主题名与既有错误码；只新增一个能力名 `delta.v1`、两个方法的**可选请求字段** `since` 与两种应答形状，并把 `hello.r.minor` 由 3 提到 4（先例是 §14 把 minor 由 2 提到 3）。

动机只有一个：手机已经握着一份名册或一份看板时，不该为「其中一行变了」重新下载整个身体。**差值由桥算，不由宿主算**——宿主每次照旧回答完整集合，桥按连接记住它上一次发出去的那一份。

三句话把边界写死：

- 宿主仍然回答全量集合。省下的是**桥与手机之间的字节**，不是宿主 API 的变化。
- 状态**按连接**：两条连接互不可见，连接断开即释放。
- 只有**请求/应答**：不新增订阅、不新增主题、不做推送；`jobs.changed` 与一切既有流不受影响。

### 15.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.r.capabilities` | 数组增一项 `delta.v1`：`session.snapshot.trim.v1`、`session.snapshot.page.v1`、`questions.v1`、`subagent.thread.v1`、`jobs.v1`、`delta.v1` |
| `hello.r.minor` | `4`（原 `3`） |
| 声明 `delta.v1` 才有的 | `session.list` 与 `board.snapshot` 的增量应答，以及它们应答里的非空 `token` |
| 未声明 `delta.v1` | 两个方法照旧可调，一律回 `reset`，且 `token` 为 `""`（不保留任何副本，因为没有能接续它的客户端） |
| 连接未配对 | 与既有判据一致：`unpaired`。能力声明不能越权 |

`capabilities` 是公告，不是协商：`board.snapshot` 归注册它的看板插件（§12.1），但它读的是**同一个** `delta.v1`，客户端只声明一次。

### 15.2 两种应答形状

`session.list` 的请求多一个可选字段 `since`（不透明的字符串，来自上一次应答的 `token`）：

| 请求 `p` | 应答 `r` |
|---|---|
| `{}` 或 `{since}` | `{mode:"reset", token, sessions:[...]}` 或 `{mode:"delta", token, changed:[...], removed:[...]}` |

`board.snapshot` 同样多一个可选 `since`，同一族两种形状，并在**两种形状里都带** `revision`：

| 请求 `p` | 应答 `r` |
|---|---|
| `{}` 或 `{since}` | `{mode:"reset", token, snapshot, revision, tasks:[...]}` 或 `{mode:"delta", token, revision, changed:[...], removed:[...]}` |

逐字段：

| 键 | 类型 | 语义 |
|---|---|---|
| `mode` | `"reset" \| "delta"` | 本次是整份还是增量。**没有任何第三种取值** |
| `token` | string | 下一次请求原样回填到 `since` 的不透明令牌；`""` 表示本次没有可接续的副本（见 §15.4） |
| `sessions` / `tasks` | array | 仅 `reset`：与今天逐字相同的行，一个字都没改形状 |
| `changed` | array | 仅 `delta`：新增的、或身体变了的行，**形状与今天的行完全相同** |
| `removed` | string[] | 仅 `delta`：上一次发过、这次宿主不再列出的 id。名册按会话 id，看板按任务 id |
| `snapshot` | object | 仅 `board.snapshot` 的 `reset`：§12.3 的宿主快照**逐字转发**，老客户端读的就是它 |
| `revision` | number | 仅 `board.snapshot`：宿主当前 revision，两种形状都带，语义与 §12.4/§12.5 的 `revision` 相同（落后检测，不是乐观锁） |

两条推论，客户端可以直接依赖：

- `reset` 的 `tasks` 与 `snapshot.tasks` 是同一份数据（前者为统一解析而重复一次）。老客户端只读 `snapshot`，新客户端只读 `tasks`/`changed`。
- `delta` 里**没有** `sessions`/`tasks`/`snapshot`：增量不说话就是没有整份；客户端不得把"某个键不在"读成"集合为空"。

### 15.3 token 规则

`token` 对客户端**完全不透明**：不解析、不比较、不构造，只负责原样回填。

- 格式是 `d1.<boot>.<window>.<revision>`：`boot` 是本桥进程启动时铸的 8 字节随机量的十六进制、`window` 是**这一条连接上这一个集合**自己铸的 8 字节随机量、`revision` 是只增的十进制计数。客户端不得依赖这三个段，它们随时可以换。
- 差值只能对着**这条连接上一次发出去的那一份**算。因此一条连接只接受它自己最近一次发出的令牌：**别的连接的、别的一次启动的、这条连接更早的、以及任何垃圾串，一律回 `reset`**。拿错基底算出的增量比一次 reset 糟糕得多。
- 没有可以接续的副本时（§15.5 的容量越界、未声明能力、看板宿主没有任务表），`token` 是空串。空串不是"可以续"的意思，回填它同样得到 `reset`。
- `since` 存在但不是非空字符串（`null`、数字、`""`）→ 当作没给，回 `reset`。`since` 从不产生 `invalid-args`：一个读不懂的令牌不是一次非法请求，只是一次没有基底的读。

### 15.4 差值怎么算

- **行身份**：名册按会话 id（`id`），看板按任务 id（`id`）。宿主没有行 id 的集合不参与增量（看板宿主报的 `tasks` 不是数组、或某一行没有字符串 `id` → 整份 `reset`，且不保留副本）。**不猜、不丢**：宁可整份，也不发一份客户端无法对齐的增量。
- **变了**的标准是**整行的序列化结果不同**，不是某个时间戳变了。宿主的 `updatedAt` 不是每个字段的变更信号，所以一行的 `agentRunning`、`blank`、`archived`、看板的 `column` 变了而时间戳没变，仍然是 `changed`。
- **`removed` 必须发**：上一次发过的 id、这次宿主不再列出，就进 `removed`。一条被静默丢掉的行比一次 reset 更糟。
- **增量必须明显更小，否则回 `reset`**：`changed` 超过当前行数的 **60%** 就改回整份（目的是字节，不是聪明）。`removed` 不参与这个比例——删一行在线上只是一个 id，不是一行。

### 15.5 何时回 `reset`

| 触发 | 说明 |
|---|---|
| 没有 `since` | 第一次读、或客户端主动要整份 |
| 未声明 `delta.v1` | 老客户端永远是整份（多出的 `mode`/`token` 是可忽略键） |
| `since` 不是这条连接最近一次发出的令牌 | 别的连接、别的启动、更早的一次应答、垃圾串 |
| 集合超过容量上限 | 名册 **5000** 行、看板 **2000** 行（每条连接各自计）。越界即**清空并回整份**，且 `token` 为 `""`：一条连接不得钉住宿主状态的无界副本 |
| `changed` 超过 60% | 见 §15.4 |
| 宿主这次没给出可用的行表 | 见 §15.4 |

容量与 60% 都是**每连接、每集合**的常量，写在桥与看板插件各自的协议模块里，客户端不参与、也不得假设具体数值。

### 15.6 兼容性

- **老客户端（不声明 `delta.v1`）**：行为与 §14 之前逐字节一致，只是应答里多了 `mode`（恒为 `"reset"`）、`token`（恒为 `""`），看板还多了 `revision` 与 `tasks`。这些都是**可忽略的新键**：`session.list` 的 `sessions`、`board.snapshot` 的 `snapshot` 逐字未变。桥也不为这种连接保留任何副本。
- **新客户端在老 host（`minor=3`，`capabilities` 里没有 `delta.v1`）**：应答里没有 `mode`，按整份处理即可；不得把"没有这个能力"读成"集合为空"。
- **看板插件在旧桥上**：扩展缝不带增量座位时，`board.snapshot` 回落成整份（`token:""`），即 §12.3 的形状加上可忽略的键。
- `proto` 仍为 1；`minor` 由 3 变 4 只表示"多了两个可选字段、两种应答形状与一个能力名"。任何既有方法名、主题名、错误码语义都不变。

### 15.7 已知限制（越界清单）

- **不新增订阅、不推送。** `delta.v1` 只改变两个方法的**应答**；`jobs.changed`、`board.changed`、`session.delta` 一概不动，客户端仍然是问一次得一次。
- **不做跨连接的共享基底。** 每条连接自己一份，代价是 N 条连接 N 份副本（各自有上限），换来的是"两条连接互不影响"这条不需要证明的性质。
- **不做字节级的流式增量**（没有范围读、没有压缩、没有二进制帧）。只是同一份 JSON 变小。
- **不复用更早的令牌。** 只保留最后一份，客户端落后一步就得整份重取——这也正是它的恢复路径。
- **`session.titles` 不参与增量。** 它是按 id 的批量读，答案本来就只含被问的那几个 id。

---

## 16. 名册不再携带已归档会话（2026-10-18）

状态：**追加 + 行为收紧**。不改动 §1–§15 的任何信封字段、方法名、主题名、错误码与行形状；只新增一个能力名 `session.list.omit-archived.v1`，并把 `hello.r.minor` 由 4 提到 5。语义上唯一的变化是：`session.list` 的行集合不再包含已归档会话。

动机只有一条：归档行到手机上只有一个归宿——被隐藏。参考名册实测 **935 行里 346 行已归档**，占行体 76,608 / 212,426 字节（36%），一次冷启动的 `reset` 体是 213,447 字节。字节在**建行之前**省掉，而不是发出去再丢掉。

### 16.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.r.capabilities` | 数组增一项 `session.list.omit-archived.v1`，共 7 项：`session.snapshot.trim.v1`、`session.snapshot.page.v1`、`questions.v1`、`subagent.thread.v1`、`jobs.v1`、`delta.v1`、`session.list.omit-archived.v1` |
| `hello.r.minor` | `5`（原 `4`） |
| 是否协商 | 不协商，只公告：无论客户端声明与否，桥都只发未归档的行 |

能力名是给客户端**观察**用的（例如据此关掉自己那份归档过滤），不是开关：声明它不会让名册变短——名册本来就短。

### 16.2 行为

- 跳过发生在**建行之前**：`sessionId` 命中宿主归档集合的条目一行都不发，不是发出来再把 `archived` 标成 `true`。
- 行形状（§9）不变：`archived` 仍是可选键，在 minor ≥ 5 的桥上对**留下来的行**恒为 `false`。
- 归档集合读不到（`workspaceRegistry.archivedSessionIds` 不可用）时，桥不知道谁已归档，因此**一行都不丢**、`archived` 键同样缺失，并记一次失败日志。宁可多发，不可错删。
- 血缘照旧从**剩下的行**学：一个未归档的子会话即使父会话已归档，行里仍带 `parentSessionId`。

### 16.3 与 §15 增量的关系

不特判，直接用 §15.4 的既有规则：

- 两次读之间会话被归档 → 该 id 出现在 `removed`（客户端持有的那一行被显式撤回，不会被静默留下）。
- 被恢复 → 出现在 `changed`，且该行带 `archived:false`。

### 16.4 兼容性

- **老客户端（不声明 `delta.v1` 或任何能力）**：行为与 §15 之前逐字一致，只是名册少了些它本来也在隐藏的行。
- **新客户端在旧桥（minor ≤ 4）**：归档行照发。客户端**必须**自己隐藏归档行，不得把"宿主会替我过滤"当成前提。
- `proto` 仍为 1；`minor` 4→5 表示"行集合收紧了，并且多了一个可观察的能力名"，没有任何新字段、新方法或新主题。

### 16.5 已知限制（越界清单）

- **归档父会话的未归档子会话**仍被列出（带 `parentSessionId`），但**跟随它会被拒**：`session-not-followable`。因为名册是授权的依据，而父已不在名册上。参考名册实测该情形 **0 例**（346 行归档、0 个"活子 + 归档父"），故本次不处理；真要处理，得把授权改成"会话存在即可跟随"，那是另一次变更。
- **看板的归档任务照旧传输**：本次只收窄名册，`board.snapshot` 的 `archivedTasks` 未动。
- **不做"可选包含归档"的开关**：没有 `includeArchived` 请求字段。要看得去宿主那边，协议不提供第二份名册。

## 17. Agent 通道扩展（2026-10-18）

一个 Agent 在宿主里的真身就是**一个会话**：宿主所有接口都以 `agentId` 标识它，而 `agentPresets` 提供"它是从哪个预设实例化的"。手机此前只能借看板执行去造会话，这条路把"雇一个人"绑成了"跑一张卡"。本节补上宿主早已具备、桥却未暴露的两件事。

### 17.1 新方法

| 方法 | 请求 | 响应 |
|---|---|---|
| `presets.list` | `{}` | 宿主 `agentPresets/list` 的回包，逐字：`{presets:[…]}` |
| `session.create` | `{request}` | 宿主 `session/create` 的回包，逐字：`{sessionId, agentPreset?}` |

**两者都是逐字透传。** 桥不解释、不改名、不补默认、不裁键——它对 `AgentPresetRow` 与 `SessionCreateRequest` 都没有真源，一旦在这里表态，宿主换形状那天桥就与宿主分家。

宿主侧的请求形状（取自本机安装包的 typert 描述符，非推测）：`SessionCreateRequest = {workspaceId?, cwd?, sessionId?, agentPreset?}`，全可选；因此一帧完整的最小请求就是 `{"t":"req","id":N,"m":"session.create","p":{"agentPreset":"liangshen"}}`。

**代价（客户端必须知道）**：宿主那侧是 strict codec，多发一个它不认识的键会被网关以 `gateway/arguments-invalid` 拒，而桥不裁键、也不替客户端兜。字段名只能照宿主写。

### 17.2 能力与兼容

- `hello.r.capabilities` 新增 `agents.v1`；`hello.r.minor` 5→6。`proto` 仍为 1。
- **未声明 `agents.v1`**：两个方法回 `unknown-method`，且**不产生任何网关调用**——不是"发了被拒"，是根本没有这一帧。与 §13、§14 同一判据。
- 声明了但一次都不调：同样零网关调用（握手不预取预设）。

### 17.3 错误

不新增桥自有码：宿主失败原样作 `e`（`code` 与文本都透传），无 `code` 的失败才归 `internal`。与 `board.apply` 的 `board-refused` 同一做法。

### 17.4 边界

- 不提供"给已启动的会话换预设"的路径（宿主的 `agentPresets/select` 未接）；建会话时用 `agentPreset` 表达选择。
- 本节只加通道，不改任何既有方法、主题或字段。
- **未在运行中的宿主上验证**：两个方法只有转发实现与单测；`agentPresets/list` 在 web profile 下是否已 composed 仍未确认（§6.2 的 V3 同此判断）。落到 `invocation-unavailable` 还是先走 5×2s 激活重试，取决于该服务当时在不在。

## 18. 深历史分页（2026-10-18）

§9.5 末尾记着一条边界：`session.history` 只能回溯到**开帧窗口的最旧 entry**（宿主 `maxMessages: 200`），更旧内容留待下一轮。本节提供那条路。

问题的量级（同一场会话，2026-10-18 真机实测）：客户端声明 `session.snapshot.trim.v1` + `session.snapshot.page.v1` 时，`session.history` 只走得到约 531 条 entry，Turns 面板因此只列出 5 轮，而宿主记的是 8 轮；去掉两个能力能翻完 1767 条，但 `session.snapshot` 超时、会话根本开不出来。所以缺陷不在"有没有分页"，而在"分页够不够深"。

### 18.1 新方法与新能力

| 方法 | 请求 | 响应 |
|---|---|---|
| `session.history.deep` | `{sessionId, before?, maxBytes?}` | `{turns, nextBefore?, hasMore}` |

- `before` 是**持久 `seq` 水位**：返回 `seq` 严格小于它的 entry；省略即最新一页。与 `session.history` 逐字同义。
- 响应里的 `turns` 与 `session.history` **逐字同形**（回合外壳 `seq/time/endSeq/endTime/reason` + `entries`，每条 entry 带 `seq/time/type/data`，`data.turn` 原样透传），客户端因此共用同一个解析器与同一个渲染器。
- 能力名 `session.deep-history.v1`：出现在 `hello.r.capabilities` 里表示该宿主服务这条方法。本节单独落地时 `hello.r.minor` 由 5 提到 6（先例是 §12/§13/§14/§16 每次追加能力顺提一位）；与 §17 的 Agent 通道**合并进同一协议之后**，两条通道同时在线，`minor` 顺提为 **7**，`capabilities` 共九项（合并当天实测的真实 `hello` 回包为 `minor:7`）。`proto` 仍为 1。

### 18.2 取数来源是宿主的持久存储，不是 follow 基线

`session.history` 切的是 `session/follow` 开帧那批 `records`，所以它的最深一页**受开窗限制**，且这个限制与客户端声明什么能力无关。本节的新方法改为直接调宿主 `session/page`（`beforeSeq` 向后翻页），**完全不碰 follow 订阅**：

- 纯读、无状态、可反复调用：同一个 `before` 必得同一页，不依赖这条连接此前开过什么流。
- **每页两次宿主调用**：先读会话的持久游标（`session/projections` 的 `asOfSeq`，非激活的纯读，`session.models` 用的是同一接口），再用它作 `session/page` 的 `throughSeq`。这是宿主接口的硬约束：`throughSeq` 必填且必须是日志里真实存在的 seq，`-1` 只会得到空页——所以"省略 `before` 即最新一页"无法用一次调用完成。桥不做跨请求缓存，代价是同一个宿主窗口可能被重读。
- 宿主一页可能很大（宿主默认"至少 50 条 user/assistant 消息且跨至少 2 个 turn/start，或 500 条消息"），桥在其上再按 entry 切成客户端页。
- 返回的 entry 是持久存储里的**原样记录，不按 `session.snapshot.trim.v1` 裁剪**：能不能翻到底与客户端声明什么能力无关（§18.5 同一判据）。不认识的事件类型由客户端按既有约定跳过，代价是同样的字节预算下可渲染行比裁剪过的基线更少。
- 委派子会话（subagent child）走与 `session.snapshot` / `session.history` 相同的地址解析路径，不另立一套。

### 18.3 帧预算：按 entry 切，不整页拒绝

- 默认预算 512 KiB（`maxBytes` 可覆盖），沿用 `session.history` 的参数校验与默认值。
- **按 entry 边界切**：一轮的 entries 可跨页；单条 entry 超过整页预算时**独占一页，绝不拒绝**。
- 切页复用 `session.history` 的同一实现（贪心选段 + 按真实编码字节复核的 `measure`），两条方法因此不可能对同一条 entry 的边界给出不同答案。

### 18.4 兼容：一个字节都不改既有方法

- `session.snapshot` 的请求与解析**完全不变**；`session.history` 的语义、页边界、拒绝码**完全不变**。
- 两个基线能力（`session.snapshot.trim.v1`、`session.snapshot.page.v1`）**继续声明**：§9.5 实测去掉它们会让大会话开不出来，那比"少列几轮"严重得多。
- 老客户端不受影响：只发 `hello` + `session.snapshot` + `session.history` 的连接，行为逐字节不变。

### 18.5 与另外几条扩展不同：这条方法不做能力门控

§13、§14、§17 的判据是"未声明即 `unknown-method`，且不产生任何网关调用"。本节**不**这样：桥对所有已配对连接都服务 `session.history.deep`，`session.deep-history.v1` 只是**公告**，供客户端判断"这个宿主能不能翻到底"，不当开关使。

理由：本节只新增一个方法与一个响应形状，不产生事件、不改既有方法；门控会把"能不能翻到底"变成一次握手协商，而客户端无论如何都要处理 `unknown-method`（旧桥本来就是这么答的），两套判据叠加不增加任何安全性，只增加分支。客户端因此按"先问新方法，收到 `unknown-method` 就为这个会话改用 `session.history`"工作。

### 18.6 被本节取代的旧裁定

- §9.5 末的"**已知边界（本轮明确不修）**：`session.history` 只能回溯到开帧窗口的最旧 entry"——由本节取代：更旧内容现在有 `session.history.deep`。
- §9.5 的其余结论保持有效：512 KiB 页预算、按 entry 切、"单条超预算独占一页不拒绝"，以及两个基线能力必须继续声明。

### 18.7 实测（2026-10-18，本机运行中的宿主）

同一场会话（`session-c25c7e46-fe5e-4018-bdb6-474dfe2d1813`）在热加载新桥之后的一次完整走读（`scripts/deep-history-probe.mjs`）：

- **20 页走完 3773 条 entry**，`distinctSeq=3773`、`duplicateSeq=0`：每条 entry 恰好出现一次，末页 `hasMore=false`，停在会话的 `seq 0`（不是撞页数上限）。
- 页序：页内严格升序（3753 对相邻 seq 全过）、跨页严格回退（19 个页边界全过）。
- 每页 8..296 条 entry / 可渲染 0..89 条 / 1..4 个回合；**最大帧 524 128 B**，比 512 KiB 预算低 160 B；单条 entry 独占一页的情况 0 次。
- `data.turn` 覆盖 **1..9 共 9 个**，与宿主记录里的 `turn/start` 9 次一致。
- 首帧请求逐字：`{"t":"req","id":4,"m":"session.history.deep","p":{"sessionId":"session-c25c7e46-fe5e-4018-bdb6-474dfe2d1813","maxBytes":524288}}`；首帧响应 522 196 B。

客户端侧（Wordbook Demo 模拟器与 iPhone 17 真机各跑一次，真宿主、真会话、同一条 UI 用例）：历史翻完后标题读到 **9 turns**（测试日志 `observed 9 turn(s), expected 9`），附件里列表从第 1 轮开始。

同一个用例给出了同类会话的前后对比：**热加载新桥之前**它只读到 **5 turns** 并对 9 失败——那次请求落到 `unknown-method`、退化到 `session.history`，走 5 页 299 行就 `hasMore=false`；**热加载之后**改走 `session.history.deep`，走 18 页 673 行才结束，标题变 9。客户端记的是渲染行数，探针记的是线上 entry 数，两者口径不同（行会合并同一回合里的 entry），不必相等。

回归：同一次会话扫描里 `session.snapshot` 对 11 场会话逐一返回正常（最大 6.49 MB，无 `snapshot-too-large`）。

---

## 19. 审批重放扩展（2026-10-18）

状态：**追加**。不改动 §1–§18 的任何信封字段、方法名、主题名与既有主题的载荷；只新增**一个客户端能力名** `approvals.v1`，`hello.r.minor` 与 `hello.r.capabilities` **都不变**。与 §11 同构：那一节补的是"提问的第二次送达"，本节补的是"审批的第二次送达"，两节都只加一个名字，不加方法与主题，因此不重复抄 §11 的帧形状与错误码表。

### 19.1 能力名与方向

`approvals.v1`，出现在 **`hello` 请求的 `cap` 数组**里（请求形状见 §2）。方向是客户端 → bridge，语义只有一条：

> 连接在 `hello` 里声明它之后，bridge 把**仍未结算**的 `approval.request` 重放给它。

- 刻意**不在**桥端 `SERVED_CAPABILITIES` 里。那一组是"本桥能提供什么"的公告（`hello.r.capabilities`，§13.1 起如此）；而这个名字说的是"这条连接的第二次送达请补一次"，属于客户端请求，不是桥的服务清单。`hello.r` 因此逐字节不变。
- 不伴随 `minor` 升级：`hello.r.minor` 保持 §18 落地时的 7，`hello.r.capabilities` 也不增项。对任何客户端（声明与否）而言 `hello` 的请求与响应形状都不变，变的只是桥在**下一次**连接上多推的那几帧。
- 首次送达本来就不看能力名（§3 那条），本节只补"第二次"（§19.2）。

### 19.2 首次广播不变，只补第二次

- 首次 `approval.request` 的送达规则与 §3 逐字相同：连接已配对就广播，客户端声明与否都不参与判断。
- 所以声明 `approvals.v1` 的收益只在**重连之后**：宿主仍在等的那张卡会被再送一次，而不是在第一次就多收到什么。

### 19.3 客户端必须知道的三件事

（a）**切换会话不会触发任何重放。** 重放只在新连接完成 `hello` 且声明了能力之后发生；协议里没有 `approval.list`，也没有 `question.list`（§11.1 同理）。所以待答卡必须由客户端**自己跨会话保留**——把"离开会话页"当成"这张卡结束"的客户端，会留下一个永远等不到回答的宿主。

（b）**只重放仍可作答的认领。** 已作答的（含宿主审批链先给出真实决策、由桥广播过 `state: "settled"` 并释放的，见 §3）、已超时的（§3 的两分钟）、以及随最后一个手机撤离而释放的请求，一律不会出现在重放里：重放是"仍在等"的那一份，不是审批的历史。

（c）**重放只发帧，不改宿主的 deadline。** 宿主侧审批超时是 120 秒，而 wire 上**没有** `expiresAt` 字段（与 §11.1 的 `question.request` 不同），客户端无从得知一张被重放的卡还剩多少寿命，它可能远短于 120 秒。连接在线期间若宿主审批链先给出真实决策，桥会广播 `approval.request` 且 `state: "settled"`（§3），客户端据此立即退掉卡片并删掉本地持久化行；对离线期间已过期或被释放的卡，作答时则以 `approval-unknown` 作为"这张卡已在别处结算"的拒绝证据——与 §11.3 的码表开放原则一致，其它码（`invalid-args`、未知码、传输失败）不得被读成"审批已消失"。

### 19.4 兼容性

- **老客户端**（不声明）：收不到重放，首次广播、`approval.resolve` 与其余行为逐字不变；这不是错误态，是这个能力不存在。
- **老 bridge**（不认识这个名字）：不受影响。`connection.ts` 的 `capabilitiesOf` 只挑字符串、不查能力注册表，未知名字既不改变握手结果也不进任何表（§13.1 的"公告不是协商"同一判据）；客户端只是得不到重放。
- **与 `questions.v1` 的判据不同**：`questions.v1` 是整条提问通道的开关（不声明就连首次 `question.request` 都收不到，§11.3）；`approvals.v1` 只门控重放，因为审批是 §3 就有的主题，早于能力门控存在。

### 19.5 本次**未**做

- **不提供查询方法**：没有 `approval.list`，也没有"我漏了哪些卡"的同步点。补一次送达靠 `hello` 重放，不靠轮询，与 §11.1 把提问重放放在新连接上的做法一致。
- **不延长 deadline、也不发 `expiresAt`**：宿主的两分钟是宿主的事实，桥不改写、不换算成剩余秒数（§19.3c）。
- **客户端侧落盘**：待答卡由客户端写进自己的本地库，并在 App 重启后恢复。这是**客户端自有记录**，不是协议的一部分——wire 上没有字段承载它，桥不读也不写，第二次送达与否仍只由 §19.2 的重放决定。在线收到 `approval.request` 的 `state: "settled"` 时，客户端同步删掉内存卡片与本地持久化行（§3）；若卡片在客户端离线期间已被宿主释放（§19.3b：认领随最后一个手机撤离即刻释放；§3：审批两分钟无人应答即按拒绝处理），恢复后对它作答会拿到 `question-unknown` / `approval-unknown`，客户端以该拒绝作为「这张卡已结算」的证据（§11.3、§19.3c），不得为它另造状态。

---

## 20. 帧压缩扩展（2026-10-19，独立变更）

状态：**追加**。不改动 §1–§19 的任何信封字段、方法名、主题名与既有载荷；只在**声明了新能力的连接**上，允许服务端把下行帧由 text 改为 binary 承载**同一条 JSON 文本的裸 DEFLATE**。`hello.r.minor` 由 7 提到 **8**，`hello.r.capabilities` 末尾追加一项。

### 20.1 为什么压在应用层

2026-10-19 在中继链路上实测（`make probe-relay`，5 样本中位数）：一个往返约 **410 ms**、吞吐约 **240 KB/s**。于是 `session.list`（153937 B）要 1.1 s、`session.snapshot`（518373 B）要 2.5 s，而同一条载荷走 loopback 只要 101 ms 与 6.8 ms —— **字节数是这条链路的主成本，不是往返次数**。

permessage-deflate 在本仓不可用，两条独立的理由：客户端侧 `URLSessionWebSocketTask` 没有设置 `Sec-WebSocket-Extensions` 的 API，这个扩展头根本发不出去；服务端侧 `ws-frames.ts` 直接拒绝带 RSV 位的帧，101 响应也从不发 `sec-websocket-extensions`。所以压缩必须由协议自己承载。

### 20.2 能力名与方向

- 能力名 `frame.deflate.v1`，出现在 `hello.r.capabilities` 里表示该宿主会发压缩帧。
- **只做服务端 → 客户端方向**：客户端上行一律仍是 text 帧。这样最小化风险：旧宿主一个 binary 帧都不会发，新客户端的上行路径完全没变。
- 未声明该能力的连接：行为与 §19 逐字一致，一帧都不会看到 binary。

### 20.3 帧形状

- 压缩帧是 WebSocket **binary** 帧，载荷 = `deflateRaw(该帧原本的 JSON 文本)`，即 RFC 1951 **裸 DEFLATE**：无 zlib 头、无 adler32 尾，压缩等级 6。对端用 `inflateRaw` 还原；Apple 平台对应 `NSData.CompressionAlgorithm.zlib`（这个枚举值是裸 DEFLATE，名字有误导性）。
- 还原后必须仍是 §1 的一条 JSON 文本；**10 MiB 上限按解压后的 UTF-8 字节数判定**，与 §1 的判定点一致（解析前）。
- 服务端只在 JSON 文本 ≥ **1024 字节**时考虑压缩；压缩后不短于原文时**必须**回退发 text，不得发出更大的 binary 帧。
- 客户端收到无法解压的 binary 帧，按**畸形帧**处理：报错并丢弃该帧，不得崩溃、不得静默忽略（与既有 `malformed` 路径同一出口）。

### 20.4 兼容性

- **老客户端**（不声明）：零 binary 帧，行为逐字不变。
- **新客户端 + 老宿主**（minor ≤ 7）：宿主从不发 binary，客户端只走 text 路径。
- **新客户端 + 新宿主**：`hello.r.minor = 8`，`capabilities` 多一项；除大帧的承载类型外，没有任何字段语义变化。
- 能力名是**公告不是协商**（§13.1 同一判据）：宿主不认识这个名字时既不改变握手也不报错。

### 20.5 本次**未**做

- **上行压缩**（客户端 → 服务端）：prompt 与附件上行仍不压缩，它们的体积比下行小一到两个数量级。
- **字典 / 跨帧共享窗口**：每帧独立 DEFLATE，不为几十字节的帧建上下文。
- **按连接记忆压缩等级**：等级固定 6，不做自适应。


---

## 21. 会话 fork 扩展（2026-10-20，独立变更）

状态：**追加**。不改动 §1–§20 的任何信封字段、方法名、主题名与既有载荷；只新增一个能力名 `session.fork.v1`、一个方法 `session.fork`。`hello.r.minor`：本节单独在位时由 7 提到 **8**，与已进入 `dsh-web` `dev` 的各项能力合并后停在 **11**（§21.1）。本节的语义是**话题线程**：主会话进行中，就某个话题从它叉出一条独立会话继续聊，主会话不被打断；叉出来的会话就是普通会话，本协议不新增主题、不新增会话类型。

### 21.1 能力与 minor

| 项 | 值 |
|---|---|
| 能力名 | `session.fork.v1` |
| `hello.r.capabilities` | 追加一项（合并后是**第十三项**，在既有十二项之后） |
| `hello.r.minor` | 合并后 `11`；本节单独在位时 `8`（基线 `7`） |
| `proto` | 仍为 `1` |

**双向各一次，与 §17 同一判据**：

- **客户端必须声明**：桥只对在**自己的** `hello.cap` 里写了 `session.fork.v1` 的连接服务 `session.fork`；没声明的连接回 `unknown-method`，且**不产生任何网关调用**——不是"发了被拒"，是根本没有这一帧。
- **宿主必须公告**：`hello.r.capabilities` 里有这个名字，才表示那个 Mac 的桥真的服务这条方法。**未公告时客户端一帧都不发**（§21.5），入口画成禁用态并给出真实原因。

**minor 与位次，按合并后的现实写**：`frame.deflate.v1` 等扩展已先后进入 `dsh-web` 的 `dev`，那条基线现在是 `MINOR = 10`、`capabilities` 共十二项（末尾两项是 `session.list.compact.v1`、`session.snapshot.since.v1`）。本变更的 fork 分支是**后合者**，因此两个数字都要说清：

- **本节单独在位时**（基线 7，即 §20 落地那一刻）：`hello.r.minor` 写到 **8**。
- **与 `dev` 现有十二项合并之后**（基线 10）：`hello.r.minor` 停在 **11**，`session.fork.v1` 追加在第十二项之后，成为**第十三项**。

这与 §17 / §18.1 记过的先例同一处理：deep-history 与 Agent 通道各自单独落地时都是 6，合并进同一协议后停在 7。位次的措辞同样只表示"追加在既有名字之后"，不表示"最后一项"——之后的追加仍会往后排。客户端**从不据 `minor` 开界面**，只读 `capabilities` 里的名字，所以这些数字只是握手读数的先后，不是行为开关。

### 21.2 方法 `session.fork`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"session.fork", p:{sessionId, atSeq?}}` |
| 应答 | `{t:"res", id, ok:true, r:{sessionId}}` |

- `p.sessionId`：源会话 id。
- `p.atSeq`（可选）：**精确包含**的源事件 `seq`——子会话包含该 seq 对应的事件。省略表示由宿主取自己的切点（一个已完成的轮），wire 上**不发送**该键，也不发 `null`。
- `r.sessionId`：逐字取自宿主 `session/fork` 的 `SessionForkValue`。**载荷就是请求本身**，桥把 `p` 直接交给宿主的 `session/fork`，宿主严格 codec 会拒掉任何它不认识的键，因此客户端不加字段、不改名、不塞默认值。

### 21.3 错误

- **未声明能力**：`unknown-method`（§21.1 的判据），无网关调用。
- **连接未配对**：`unpaired`，与本桥其它方法一致——能力声明不能越权。
- **宿主拒绝**（例如该会话不可 fork）：宿主自己的错误码与文案**原样透出**，桥不重命名、客户端不另造第二判断。客户端把它当作要显示给操作者的原文，而不是自己的失败类型。

### 21.4 不新增主题，不新增会话类型

- fork 出来的会话就是**普通会话**：后续续聊走既有 `session.prompt`，读历史走既有 `session.snapshot`，没有任何新主题、新 delta kind 或新的会话标记。
- wire 上**没有血缘字段**：`r` 只有子会话 id。谁从谁叉出来、切在哪个 seq，宿主不报告，本协议也不问（§21.5 由客户端自己记）。
- 因此本节的兼容面只有一个方法是新的：老客户端不声明即看不到它，行为与 §20 逐字一致。

### 21.5 客户端规则：血缘记在手机本地

- **记本地**：父会话 id + `atSeq`（可能没有）+ 子会话 id + 本机时间，写在客户端自己的持久化键里（本仓实现是 `WhaleTopicThreads`，单条形状 `{id, parentSessionId, atSeq?, title?, createdAt}`，按创建时间倒序，上限 200 条，超出丢最旧）。
- **只读本地，不做任何网络写**：账本是这台手机的记忆，不落宿主、不跨设备同步、不参与任何协商。界面上每条线程头都如实标注这是**本机记录**，其时间戳是本机时钟，不是宿主的 `childCreatedAt`。
- **结论不自动回传**：子会话聊到的东西不会自己回到主会话；要回传，由人在主会话里说（`session.prompt`）。
- **两个入口**：会话页「…」（Session readouts）菜单第一行 "Start a topic thread"（不带 `atSeq`，走宿主默认切点）；长按某条消息 "Start a thread from here"（带该消息的 `seq`）。两处在宿主未公告时**禁用并给出原因**，与 §17 的 `+` 四态同一写法。
- **线程头锚点三态**（降级而不是静默丢弃）：转写里存在 `seq == atSeq` 的那一行就把线程头画在它下面；没有 `atSeq`（顶部开的）画在转写末尾；`atSeq` 存在但本页没有该行（历史被截断、或换了会话）时，线程头**挪到末尾**并显式写明"锚点不在本页"。
- **落盘顺序**：fork 成功 → 先写账本 → 再打开子会话；fork 失败则把宿主原文显示出来，账本**不留半条**。

### 21.6 兼容性

- **老客户端**（不声明 `session.fork.v1`）：`hello` 与之前逐字一致，宿主也不曾听说这条方法；不会收到任何相关帧。
- **新客户端 + 老宿主**（`capabilities` 里没有 `session.fork.v1`）：客户端**一帧都不发**，入口禁用并说明缺的是哪条能力。
- **新客户端 + 新宿主**：`hello.r.minor = 11`（与 `dev` 现有十二项合并后；本节单独在位时是 8），`capabilities` 多一项（第十三项）；除新方法外没有任何字段语义变化。
- 能力名是**公告不是协商**（§13.1 同一判据）：宿主不认识这个名字时既不改变握手也不报错。

### 21.7 本次**未**做

- **宿主核心的血缘**：不改宿主，不加"我的父会话是谁"这类字段；wire 只有 `r.sessionId`。
- **跨设备同步 / 服务器侧账本**：账本只在本机，换机、重装即没有；这是刻意的取舍，不是缺口。
- **自动回传结论**：没有任何"把子会话末尾带回主会话"的机制，也没有摘要方法。
- **子会话类型标记**：fork 出来的会话在 `session.list` 里与普通会话无异，客户端不从名字或字段去猜它是不是 fork 出来的——它认的是自己的账本。

---

## 22. 子代理线程的基线锚点（2026-10-20，独立变更）

状态：**追加**。不改动 §1–§21 的任何信封字段、方法名、主题名、能力名与错误码，`minor` **不动**（本节不含新的握手读数）。本节只改一件事：声明 `session.snapshot.trim.v1` 的客户端，其**快照基线现在包含 `subagent/catalog` 条目**，且该条目的 `data` 可选带 `callId`。[§13.6](./protocol-v1.md#136-本次未做) 里"快照裁剪的 entry 白名单不加入 `subagent/catalog`"那句因此**被本节取代**；历史章节的正文不改，取代关系记录在这里。

### 22.1 变化面只有两处

| 项 | 之前 | 之后 |
|---|---|---|
| trim 快照的 entry 白名单 | `user/message`、`assistant/message`、`tool/call`、`tool/result` | 追加 `subagent/catalog` |
| `subagent/catalog` 的 `data` | `version`、`childId`、`childCreatedAt`、`mode`、`label` | 末尾追加可选 `callId` |

- **不新增方法、不新增主题、不新增能力名，`minor` 不动**。没声明 `session.snapshot.trim.v1` 的客户端本来就在收全量基线，目录事件一直在它那里；老客户端把这一条按未知 event type 跳过即可，转写只会因此变短，不会变成假的。
- `callId` 与 §13.3 的 `subagent` delta 里的 `callId` **同名同义**：派生它的那次 `tool/call`。区别只在**位置**——delta 在载荷顶层，快照里在 `data` 里（与 `label`/`mode`/`childCreatedAt` 同级），因为 `data` 是宿主原记录本体，派生出来的关联键跟着它走，而不是另开一个 entry 顶层字段。
- 条目其余键**逐字不变**：`version`、`childId`、`childCreatedAt`、`mode`、`label` 的取值与语义与 §13.3 之前完全一致。

### 22.2 `callId` 的两级判定

桥侧按以下顺序判，命中即止：

1. **结果点名（主判据）**：同一会话里某条 `tool/result` 的输出点名了这个 child——PTC 激活句柄 `{"kind":"activation","subagentId":"…"}`，或文本 `started subagent <uuid>`。`list_agents` 的回包**不算**：它列的是此刻所有子代理，不指认是谁派发的。
2. **单调用退路（次判据）**：本 step 里恰好一条 `tool/call`。
3. 两条都不成立就**省略** `callId`。猜一个会把线程头挂到错误的卡片下；省略只是让它落在转写的 unanchored 列表里，那是更小的错。

### 22.3 实时与基线的证据窗口不对称

这一节存在的理由就是这条不对称，它是**规格的一部分**，不是实现的偶然：

- 实时的 `subagent/catalog` 往往**先于**点名它的 `tool/result` 到达。那一刻两级判据都不成立，delta 就没有 `callId`。
- 基线不受这个约束：整条会话已经写完，点名证据就在同一份快照里，所以基线**能给全量锚点**（真会话实测 159/159 条带 `callId`）。
- **刻意不为了实时一致而延迟 delta**：延迟等于把"有一个子代理在跑"这条实时事实换成"等结果回来再说"，而子代理恰恰是长任务——那会把最需要看见的那段时间藏起来。代价是实时线程头可能暂时没有锚，**重开会话（或任何一次基线重载）时由基线补上**，客户端据此就地移动线程头。

### 22.4 客户端规则（本仓实现）

- **基线消费**：基线里的 `subagent/catalog` 读成线程头——`data.childId`、`data.callId`、`data.label`、`data.mode`、`data.childCreatedAt`，锚在 `callId` 指向的那张 `tool/call` 卡片下。今天客户端若把这个类型当未知事件丢弃，线程头就只剩从 agent 发言反推的那一条路，`callId` 恒为空。
- **合并而非替换**：同一 `childId` 既有实时 delta 又有基线条目时只留**一个**线程头；基线到达不得抹掉已经加载的子会话行、已有回复与状态（既有折叠逻辑就是这么要求的）。
- **锚点自愈**：实时 delta 没给 `callId`（头先落在 unanchored）→ 随后基线给出 `callId` → 头**就地移到**那张卡下，不重复、不丢已加载行。这就是"重开会话就恢复"的实现。
- **降级**：宿主尚未服务本节（条目里没有 `callId`）时，线程头照样显示 label（缺省用 childId 末 8 位）、mode、创建时间或已跑时长、状态，只是没有锚，落在转写末尾；不崩、不猜、不隐藏。

### 22.5 兼容性

- **老客户端 + 新桥**：trim 基线里多一条它按未知类型跳过的 entry，转写与线程头行为不变。
- **新客户端 + 老宿主**：没有 `callId`，走 §22.4 的降级；线程头本身仍然来自 §13.3 的实时 delta，行为与 §13 逐字一致。
- **握手不变**：`hello` 与 `hello.r` 都不因本节变化——没有新能力名，`minor` 不动，`proto` 仍为 1。

### 22.6 本次**未**做

- 不加新方法、新主题、新能力名，不改 `session.snapshot` 的请求形状。
- 不把 `callId` 写回宿主的持久记录：它是桥在出站时派生的关联键，durable 日志里没有这个键。
- 不在客户端补算 `callId`：点名证据在 `tool/result` 的正文里，把它当解析对象等于让展示层猜血缘；"最近一张卡"更不是证据。
- 不为实时一致性延迟 delta（§22.3）。

---

## 23. 命令通道扩展（2026-10-20，独立变更）

状态：**追加**。不改动 §1–§22 的任何信封字段、方法名、主题名、能力名与错误码；新增能力名 `commands.v1`、两个方法 `session.commands` 与 `session.command`、一个桥自有错误码 `commands-unavailable`。`hello.r.minor` 由 **11** 提到 **12**（与 `dsh-web` `dev` 上既有十三项合并后）。`session.prompt` 的语义**零改动**：本节的执行入口是新方法，不借道既有方法。

本节回答一件事：手机要像桌面的输入框那样，敲一个 `/` 就能看见**这个会话**能用哪些斜杠指令与技能，并执行其中一条。

### 23.1 能力与 minor

| 项 | 值 |
|---|---|
| 能力名 | `commands.v1` |
| `hello.r.capabilities` | 追加一项（合并后是**第十四项**，在既有十三项之后） |
| `hello.r.minor` | 合并后 `12`（基线 `11`） |
| `proto` | 仍为 `1` |

**双向各一次，与 §17、§21 同一判据**：

- **客户端必须声明**：桥只对在**自己的** `hello.cap` 里写了 `commands.v1` 的连接服务这两个方法；没声明的连接回 `unknown-method`，且**不产生任何网关调用**——不是"发了被拒"，是根本没有这一帧。
- **宿主必须公告**：`hello.r.capabilities` 里有这个名字，才表示那个 Mac 的桥真的服务这条通道。**未公告时客户端一帧都不发**，入口整颗不画（§23.5）。
- 客户端**从不据 `minor` 开界面**，只读 `capabilities` 里的名字；`minor` 只是握手读数。

### 23.2 方法 `session.commands`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"session.commands", p:{sessionId}}` |
| 应答 | `{t:"res", id, ok:true, r:{sessionId, items:[{name, description, kind, line}]}}` |

- `p.sessionId`：要列目录的会话 id。
- `r.items`：**先全部 `kind:"command"`，再全部 `kind:"skill"`**，各自保持宿主自己的顺序。不重排、不去重、不分页——两个目录里同名的两行是两个不同的东西（一行是 registry 条目，一行是提示词手势），不能合成一行。
- `r.items[].name`：宿主自己的名字，**不带前导斜杠**。
- `r.items[].description`：宿主自己的一行说明，逐字。
- `r.items[].line`：补全进草稿的**完整文本**，含分隔空格（例如 `"/compact "`）。
  - 尾随空格是协议语义不是装饰：命令 registry 就是在那个分隔符上把一行切成 name 与 input；技能手势是 `@deepseek-ai/dsh-tool-skill` 的 `/(^|\s)\/([a-z0-9]+(?:-[a-z0-9]+)*)(?=\s|$)/`，**要求名字后跟空白或文本结尾**才认。少一个空格，技能行就变成一段普通文字。
  - 桌面客户端的技能补全（`@deepseek-ai/dsh-client-ui-skill` 的 `onPick`）返回的就是 `/{candidate.name{"}"} `，同一形状。
- 数据源是宿主的两张真实目录：`commands/list {agentId}`（该 Agent 解析出的**有效视图**——Agent 作用域注册的命令遮蔽全局同名项）与 `skills/list`（该会话按 cwd 与 preset 选出的技能目录）。
- **每次调用现拉**：不缓存、不订阅、不发事件。宿主刚注册的命令、刚撤回的技能，下一次调用就反映出来。
- 读不出来（宿主的答案里没有数组形态的目录）→ `internal`，客户端显示为一次失败，而不是"没有指令"。

### 23.3 方法 `session.command`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"session.command", p:{sessionId, line}}` |
| 应答 | `{t:"res", id, ok:true, r:{matched:true|false}}` |

- `p.line`：客户端草稿**去掉首尾空白**后的整行，原样交给宿主的 `commands/execute {agentId, line, submittedAttachments:[]}`。首尾空白不属于这一行，行内的分隔空格照旧保留；去掉尾部空格也不改变语义，因为技能手势的先行断言同样接受文本结尾。桥不预判、不改写、不补默认值：这一行是什么，归宿主的解析器与 registry 判。
- `r.matched` 的判据是宿主自己的语义：宿主的 `commands/execute` 返回 `undefined` 即 `false`。宿主在两种情况下返回 `undefined`——`parseCommand` 解不出斜杠命令（没有前导 `/`、`/` 后面没有名字），以及名字不在该 Agent 的 registry 里。
- **技能行必然 `matched:false`**，这是刻意的：技能**不是** registry 条目（`cmd` 注册点里没有任何"每条技能注册一个命令"的循环），`/技能名 ` 是写进提示词、由宿主在 `agent/pre-step` 按上面的手势注入的文本。所以 `matched:false` 不是失败，它是"这一行不是命令"的准确回答，客户端据此走普通消息路径（§23.5）。
- 不带附件：一条草稿行没有附件，而端点要求这个键，因此照传空数组。
- `invalid-args`：`sessionId` 或 `line` 缺失、不是字符串。

### 23.4 错误

- **未声明能力**：`unknown-method`（§23.1 的判据），无网关调用。
- **连接未配对**：`unpaired`，与本桥其它方法一致——能力声明不能越权。
- **宿主根本没有这个端点**（网关的 `invocation-unavailable` / `definition-unavailable`，两种拼写都认）→ 桥自有码 `commands-unavailable`：这是"这台宿主没有这条通道"，不是"这一条命令被拒"。客户端据此收起入口，不再发帧。
- **宿主拒绝的其它情形**（例如命令执行自身报错）：宿主自己的码与文案**原样透出**，桥不重命名，客户端把它当要显示的原文而不是自己的失败类型。

### 23.5 客户端规则

- **门控**：`capabilities` 里没有 `commands.v1` 时，入口**整颗不画**、一帧不发；若入口所在的那一行因此没有任何别的内容，该行**不占高度**（不留空槽）。
- **目录**：打开面板时拉一次。因为本协议不转发 `commands/change`，面板开着时宿主新增/撤回的条目要重开面板才看见——这是取舍，不是缺口（§23.7）。
- **只补全**：点一行只把 `line` 补进草稿，**不自动发送**、键盘不收起；人仍可在后面接参数（`/plan off` 这种）。
- **发送路由**：草稿去空白后以 `/` 开头、且能力可用 → 先 `session.command`。`matched:true` 表示宿主已经执行（例如 `/compact`），**不再** `session.prompt`；`matched:false` 照既有路径发 `session.prompt`（技能行走的就是这条）。这与桌面客户端同一判据：先问 `commands/execute`，未命中才当普通文本。
- **失败呈现**：`commands-unavailable` 当作"这台宿主没有这条通道"收起入口；其余错误按原码原文显示。
- **未知 `kind`**：宿主若长出第三种 `kind`，客户端按宿主自己的词另起一组显示，不折进指令或技能、也不丢行——一个本 build 不认识的目录比一份悄悄短了的目录诚实。
- **三种「没有行」各说各话**：读取失败、尚未落地、宿主确实一条没列，是三句不同的话，不合并成一句空目录。

### 23.6 兼容性

- **老客户端 + 新桥**：不声明 `commands.v1` 即两个方法都不存在，`hello` 与之前逐字一致，收不到任何新帧，行为与 §22 一致。
- **新客户端 + 老宿主**：`capabilities` 里没有 `commands.v1`，客户端**一帧都不发**，入口不画。
- **新客户端 + 新宿主**：`hello.r.minor = 12`，`capabilities` 多一项（第十四项）；除两个新方法外没有任何字段语义变化。
- 能力名是**公告不是协商**（§13.1、§21.6 同一判据）。

### 23.7 本次**未**做

- **不改 `session.prompt` 的语义**：不在桥内判断前导斜杠。那会让既有客户端的行为跟着改变，也会把"这一行是不是命令"的判断从宿主手里挪到桥上。
- **不发事件**：`commands/change` 不转发，没有新主题、没有广播。
- **不分页**：目录一次给完；真要撞上 §1 的 10 MiB 帧上限，本版就是整帧失败，不做增量。
- **不缓存**：桥不替客户端记目录。
- **不把技能注册成命令**：那要改宿主核心，且会把"技能是文本手势"这个事实藏起来。
- **不传附件**：草稿行没有附件。

---

## 24. 待答提问的重放与对账（2026-10-21，独立变更）

状态：**追加**。不改动 §1–§23 的任何信封字段、方法名、主题名、能力名与错误码；新增能力名 `questions.list.v1`、一个只读方法 `question.list`、一个桥自有错误码 `question-list-unavailable`。`hello.r.minor` 由 **12** 提到 **13**。§11 的 `question.request` 与 `question.answer`、`settled` 的语义、认领（claim）与撤回（withdraw）**全部不动**。

动机是一句事实：§11 的卡片只有一条退休路——宿主发 `state=settled`。而宿主在最后一个配对连接断开时会撤回它持有的全部提问（§11.4 已记），电话端收不到这次撤回；盘上的 `pending_card` 行因此在每次启动时被原样折回活体（`Remote/Sources/RemoteKit/SessionStore.swift` 的 `restorePendingCards`），"早已没人等"的提问就以可作答的姿态重上屏幕，作答只会换回 `question-unknown`。客户端没有任何办法问"你现在还在等什么"，所以这需要一个方法，而不是一条客户端本地的启发式规则：按会话是否在跑、按卡的年龄、按 roster 有没有这一行来判断过期，这些信号都会滞后，错判的代价是把一张真活卡变成只读。

### 24.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 末尾追加 `questions.list.v1`：声明"我会在每条新连接上问一次 `question.list`，并按 §24.3 对账"。 |
| `hello.r.capabilities`（宿主） | 只有真正实现该方法的桥才追加同名一项。**未公告时客户端一帧都不发**，行为与 §23 之前逐字节一致。 |
| `hello.r.minor` | `13`（原 `12`）。 |
| `proto` | 仍为 `1`。 |

双向各一次，与 §17、§23 同一判据：客户端必须声明，宿主必须公告；缺任何一边，`question.list` 都是 `unknown-method`，且不产生任何一次读取。

### 24.2 方法 `question.list`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"question.list", p:{}}` |
| 应答 | `{t:"res", id, ok:true, r:{questions:[…], complete:true}}` |

- **请求没有参数。** 这是一个"你现在还持有哪些"的读，不是按会话的查询：宿主持有的待答提问本来就是一张全局表（§11.1 的通道是全局的，不是每会话一条），加 `sessionId` 只会让客户端为一条会话漏掉别的会话的卡。
- `r.questions[]` 的每一项：

| 键 | 类型 | 语义 |
|---|---|---|
| `key` | string | `"<sessionId>/<callId>"`，与客户端 `QuestionRequest.key` 同一拼法（§11.1）。重复的 `key` 不合法。 |
| `sessionId` | string | 会话 id，逐字。它是 `payload.sessionId` 的同义副本，方便客户端不解析 `payload` 也能分拣。 |
| `state` | string | `open` 或 `continued`。**`settled` 不出现在这个列表里**：列表的定义就是"仍持有"。 |
| `payload` | object | `question.request` 的 `p` **逐字**，形状冻结在 §11.1。不新增字段、不改字段名、不省略 `expiresAt`（timed ask 仍带着它）。 |

- `complete` 回答的是"这次是不是全集"：`true` 表示列表就是宿主此刻持有的全部。今天桥只会回 `true`；将来若要分页，必须回 `false`，而客户端在 `false` 时**不做任何退休**（§24.3）。
- 顺序不承诺；客户端不得按位置推断任何东西。
- 这个方法是**只读的**：不认领、不改 deadline、不触发 `continued`、不写任何宿主状态。
- 错误码：`question-list-unavailable`（宿主没有这条通道，客户端当作"没有这个能力"处理并保持现行为）、`unpaired`（未配对，与其它方法一致）、`unknown-method`（未声明能力）、`invalid-args`（`p` 不是空对象形态）。

### 24.3 客户端对账规则

对账**只在同时满足下面四条时执行**，且**每条新连接只执行一次**（同一个 socket 上的重试不算新连接）：

1. 这条连接上宿主公告了 `questions.list.v1`；
2. `question.list` 应答 `ok:true`；
3. `r.complete == true`；
4. `r.questions` 的**每一行都能解析**——`payload` 能按 §11.1 解出 `sessionId` 与 `callId`，且 `state` 不是 `settled`。

任何一条不满足 → 这一轮**不退休任何卡**，只记一行日志。理由很直接：看不懂不是"宿主不再持有"，把解析失败读成撤销，会让一次畸形应答清掉全部活卡。

满足后，逐条应用：

| 本地状态 | 列表里有该 key | 列表里没有该 key |
|---|---|---|
| `questions` 里持有 | 保持；`continued` 也保持（§11.2 早就规定它仍可答） | 调**既有**的 `retireQuestion(key)`：删卡 + 删盘，不新造退休入口 |
| `questions` 里不持有，但 `hiddenQuestionKeys` 里有 | 保持隐藏 | 同样调 `retireQuestion(key)`，避免盘上残留 |
| 两者都没有 | 无动作 | 无动作 |

- 对账**不碰** `questions` 的过滤（`isQuestionHidden`）、隐藏集合的增删、卡片栈计数与卡片顺序：它只调用一个已经存在的退休函数。
- 对账**不改** `state=settled` 那条路：`settled` 仍然是"这张卡现在结束"的唯一在线通知，本节只补上"你不在线时它已经结束了"这一种情况。
- 一条卡从盘上恢复、又被宿主重放时，`key` 相同 → 列表里当然有它 → 不退休。这正是 `ComposerUITests.testAPendingCardOutlivesTheProcessThatHeldIt` 守护的行为，本节一个字都不改它。

### 24.4 兼容性

- **老客户端 + 新桥**：不声明 `questions.list.v1`，方法回 `unknown-method`，不产生任何读取，`hello` 与之前逐字一致。
- **新客户端 + 老宿主**：`capabilities` 里没有 `questions.list.v1` → 客户端**一帧都不发**，只靠 `settled` 退休，与今天逐字节相同。**不得**把"没有这个能力"渲染成"没有待答提问"。
- **新客户端 + 新宿主**：`hello.r.minor = 13`，`capabilities` 多一项；除这一个只读方法外没有任何字段或语义变化。
- 能力名是**公告不是协商**（§13.1、§21.6、§23.6 同一判据）。

### 24.5 本次**未**做

- **不订阅、不发事件。** 没有 `question.list.changed`：新提问本来就有 §11.1 的 `question.request`，被结算的本来就有 `settled`。这个方法只补"我离线时发生了什么"。
- **不分页。** `complete` 是给将来留的位置，今天桥只回全集。
- **不改 `question.answer`。** 答案的线路形状、认领、`question-unknown` 全部不变。
- **不做客户端启发式。** 不按"会话是否在跑""卡有多旧""roster 有没有这一行"判断过期：这些信号都会滞后，错判的代价是把真活卡变成只读。

### 24.6 客户端采用与落地读（2026-10-23 追加）

状态：**追加**。不改 §24.1–§24.5 的任何帧、字段、能力名与 `hello.r.minor`（仍为 13）：`question.list` 的形状不变，变的只是客户端拿这次读做什么。

动机是一次真机观察。通知只带 `url`，且只有 `whale://session/<id>` 一种形态（§28.4），所以"通知说有个问题在等你"和"手机上有一张能答的卡"之间没有任何线路连接：卡只在**这条 socket 收到过那帧 `question.request`** 时才存在。旧规则把这次读限定成纯对账（只退休，而且手上没卡就不读），于是手机睡着时被认领、或被桥放掉的问题在电话上没有任何表示，点通知只会落到一个空页面——§28.6 第 2 条要求的那次读，恰好在最需要它的时刻没有发生。

- **采用（adopt）。** `r.questions[]` 里每一行能解析的记录，只要本地 `questions` 没有该 `key`、`hiddenQuestionKeys` 也没有，就按 `payload` 折成一张卡并落盘——与在线 `question.request` 走**同一个** fold、同一个盘写，采用来的卡与公告来的卡此后不可区分。采用是**逐行**的，**不要求** `complete == true`、**不要求** `unreadable == 0`：加一张宿主真的持有的卡不可能是错的，而拿走一张必须满足 §24.3 的四条。
- **采用不揭开被收起的卡**（§11.4）。宿主把同一 `key` 再列一次不是新闻，收起是这块屏幕自己的决定。
- **第二个读的时机。** 一个 `whale://` 链接落到某个会话时（`whale://session`、`whale://answer`），客户端读一次 `question.list`。依据是 §28.6 第 1、2 条：通知只做导航，进屏之后按既有方法读事实。这次读不占"每条新连接一次"的额度，也不与之冲突——§28.6 第 3 条已经写明重复读一次事实的代价是零。
- **旧规则原样保留。** §24.3 的四条件与那张表对"列表里没有该 key"那一列一个字都没变；采用只改"列表里有该 key、本地没有"那一格。
- **仍然做不到的。** 桥在最后一部手机离开时会放掉它持有的提问（§11.4），放掉之后 `question.list` 里也没有它，采用无从发生。那一条要在桥侧解决（例如保留认领的宽限窗口），不是客户端规则能补的。

---

## 25. 会话管理扩展（2026-10-21，独立变更）

状态：**追加**。不改 §1–§24 的任何信封字段、既有方法语义与主题载荷；新增**一个只读方法** `workspace.list`、**五个写方法** `session.rename` / `session.pin` / `session.unpin` / `session.archive` / `session.unarchive`，**两个能力名** `workspace.v1` 与 `session.admin.v1`，并把 `hello.r.minor` 由 13 提到 14。

动机只有一个：桌面版对一场会话有五个动作（置顶 / 重命名 / 分叉 / 归档 / 复制 Session ID），手机端长按会话行也要这五项。其中分叉（§21）与复制 id（纯客户端）今天就有，另外三项在宿主侧各有写入端而桥此前一个都没接；同时手机要"选工作区新建会话"，而 `session.list` 只给 `cwd`、没有任何工作区 id 通道。三个写入端与一个读取端在同一批里补，共用一次握手协商与一次重启。

### 25.1 宿主侧的事实（本节全部设计的依据）

- 工作区是宿主注册表里的**同步、可列举**对象：`WorkspaceRegistry.list()` 返回全新数组，实体带 `id / path / title / createdAt / updatedAt`；`archivedSessionIds` 与 `pinnedSessionIds` 是两个**全局会话集合**的同步 getter。桥已经按 `ArchiveSetFace` 读后者之一，本节照同一模式再读一份，不建 follow 流。
- **归档是会话级、不是工作区级**：没有"已归档的工作区"，`list()` 不需要过滤；已归档会话仍保留它在 `sessionIds` 里的槽位，`unarchive` 回到原位置。
- **置顶是全局集合，不是工作区内排序**：新 pin 前插、重复 pin 不写也不重排、已归档拒绝 pin、归档在同一次写里丢掉 pin。可见顺序由客户端推导——桌面端就是这么做的。
- **重命名要求会话在宿主里是活的**（`SessionTitleService.rename`）；网关端点 `session/rename` 会先恢复冷会话，所以客户端不需要一条 resume 路径。标题是 `session/title` 日志事件（`source.kind = 'user'`），写入后**压制**后续自动生成，而不是触发重生成。

### 25.2 `workspace.list`（只读，能力 `workspace.v1`）

| 项 | 约定 |
|---|---|
| 请求 | `{}` |
| 响应 | `{workspaces:[{id, path, title, createdAt?, updatedAt?}], archivedSessionIds:[…], pinnedSessionIds:[…]}` |
| 来源 | 进程内 `ctx.workspaceRegistry`：`list()` 与两个 getter。不读持久化、不订阅、不 `await` |
| 顺序 | 注册表自己的顺序，桥不排序 |
| 不返回 | `workspaces[].sessionIds`：名册已带 `cwd`，客户端自己分组；带上它会让一帧随会话数线性膨胀 |

`archivedSessionIds` / `pinnedSessionIds` 与 §9.1 的"键缺失即未知"不同：这两个键**总是存在**（可能是空数组）；空数组是"一个都没有"，不是"读不到"。

### 25.3 `session.rename`（写，能力 `session.admin.v1`）

| 项 | 约定 |
|---|---|
| 请求 | `{sessionId, title}`（宿主 `SessionRenameRequest` 逐字） |
| 响应 | `{title, seq?}`（宿主 `SessionRenameValue` 逐字） |
| 路由 | 网关 `session/rename`：由宿主 `resolveAgent` 恢复冷会话后落盘 |

失败原样透传（例如 `session/not-found`），桥不加码、不改文案。

### 25.4 `session.pin` / `session.unpin` / `session.archive` / `session.unarchive`（写，能力 `session.admin.v1`）

| 方法 | 请求 | 响应 | 宿主端点 |
|---|---|---|---|
| `session.pin` | `{sessionId}` | `{ok:true}` | `workspace/pinSession` |
| `session.unpin` | `{sessionId}` | `{ok:true}` | `workspace/unpinSession` |
| `session.archive` | `{sessionId, stopActivity?}` | `{ok:true}` | `workspace/archiveSession` |
| `session.unarchive` | `{sessionId}` | `{ok:true}` | `workspace/unarchiveSession` |

四个方法**一对一**映射宿主端点：不发明布尔参数，不在桥里分支，也不改语义。`stopActivity` 只在客户端确认之后才发：不带它而会话正在跑时，宿主回 `workspace/session-active`；带上它会先掐掉在跑的活。

### 25.5 本轮**不**推送事件

`session.rename` 没有 cordis 事件（它只 append 一条 `session/title` 日志，桥的标题缓存因此只有 10 s TTL）；`pin` / `archive` 有 `domain/changed`，但本节不新增主题。

客户端在每次写成功之后自己重读：改名 → 本地写入该会话的名字（并让标题缓存失效），置顶 → 重读 `workspace.list` 拿新的 `pinnedSessionIds`，归档 → 重读 `session.list`（§16 已让它不返回归档行）。代价写在这里：**桌面端的改动要等手机下一次刷新才看得见**。

放弃推送的理由：一个新主题就是一条订阅生命周期，加上要与 `session.list`、`workspace.list` 两份快照对账；收益只是"桌面改了手机立刻看到"，而这一轮的动作全部由手机自己发起。

### 25.6 兼容与否决项

- **老桥 + 新客户端**：`hello` 不公告这两个能力 → 客户端把对应入口**隐藏**（不是禁用），建会话退回 `cwd` 模式，长按菜单只剩分叉与复制 id。
- **新桥 + 老客户端**：逐字节不变。
- **服务缺席**：能力是静态公告的，而 `ctx.workspaceRegistry` 在极端 profile 下可能没有。此时 `workspace.list` 回 `internal` 并点名缺的是哪个服务，**不**回空列表——空列表是"这台宿主没有工作区"，那是另一句话。
- `hello.r.minor` 由 13 提到 14。若集成分支上先落了别的附加项，本节取下一个空号并在此更正。

### 25.7 本次**未**做

- **工作区的写**：改名、删除、排序一概不做。
- **会话换预设**：`agentPresets/select` 未接，与 §17 的边界一致。
- **归档之外的撤销**：归档本身可逆，但没有"撤销"界面。
- **未在运行中的宿主上实测**：本节落地时宿主不重启（它跑着正在进行的会话），线上验证待一次重启后回填；桥侧单元测试覆盖方法与能力门。



---

## 26. 名册行的标题来源（2026-10-21，独立变更）

状态：**追加**。不改信封、方法名、主题名、能力名，**不动 `minor`**：没有新方法、没有新回复体，只是让既有可选字段 `session.list[].title` 从"恒为空串"变成"有名字时填名字"。老客户端本来就在读这个字段，语义不变。

### 26.1 被本节取代的两句话

- §2 的"**`session.list` 的 `title` 恒为 `""`**"（`protocol-v1.md:71`）与 §9.2 里据此推出的"名字的正规来源只能是 `session.titles`"，**从本节起过期**。§2 与 §9 的正文保留为历史，不再作为实现依据。
- 更正它们的依据：宿主 `session/list` 的每一行都带 `projections.values.title`（`SessionSummary.projections`），冷会话由投影缓存同步算出（无日志读、无 follow 流），桌面端的列表行就是这么取的。`SessionSummary` 顶层**仍然没有** `title` 字段——那句原话没错，错的是它推出的结论。

### 26.2 桥怎么填

- `session.list` 的 `title`：**先读该行自带的 `projections.values.title`**（非空字符串才算），取不到再退到桥自己的活会话标题缓存。两者都缺失时，只有 `origin == "subagent"` 且带父链接的行才继续取 `projections.values.subagent.label`，或在该父会话 `projections.values.subagentCatalog` 中按子 ID 取 `label`、`name`。其余无名行仍为 `""`。
- 不新增宿主调用、不逐会话读投影：`session/projections` 是单会话接口，冷会话要折叠整条日志，847 行逐个调不可行——同一份数据已经在 `session.list` 的响应里。
- 代价：全量名册帧约 +16%（实测均值 39.3 B/名），声明 `frame.deflate.v1` 的连接线上字节远小于此。

### 26.3 客户端怎么用

- 名册行的名字优先级：**`session.titles` 的活缓存（可被改名即时刷新）→ 行内 `title` → 工作区短名 → `Untitled session`**。
- **id 不再画在行上**：它是机器字符串，行里已有名字或工作区承担辨识；id 留在 VoiceOver 的朗读标签里，逐字不变。


## 27. 小队通道扩展（2026-10-21，独立变更）

状态：**追加**。不改 §1–§26 的任何信封字段、既有方法与主题载荷；新增**五个方法** `squads.state` / `squads.list` / `squads.runs` / `squads.runMember` / `squads.runSquad` 与**一个能力名** `squads.v1`，并把 `hello.r.minor` 由 14 提到 15。

动机：手机端此前的 agent 是从带 agent 标签的任务看板卡推导出来的，而 `agents.v1` 本身只给预设名册与会话创建。用户已批准改用真实的**小队**模型，那五张 agent 卡已归档，于是手机拿到的是空板。本节补宿主侧那一半，iOS 那一半按本节写。

### 27.1 归属

- **定义与运行都属于 `dsh-agents` 插件**：小队是一组有序的成员定义（`TeamDefinition` + `MemberDefinition`），一次运行（`RunRecord`）是它启动的一个会话——单成员会话，或整队的 Lead 会话。桥不复制这个模型，也**不**复用任务看板卡。
- **不替换 `agents.v1`**：`presets.list` 与 `session.create` 原样留在原能力下，新能力并列公告，老手机照旧工作。

### 27.2 能力与握手

| 项 | 约定 |
|---|---|
| 能力名 | `squads.v1`，出现在 `hello.r.capabilities` 里 |
| 门控 | 未声明该能力的连接，五个方法一律回 `unknown-method`；桥不替任何连接代调 |
| `hello.r.minor` | 14 → 15 |
| 鉴权 | 与既有方法同级：没有设备令牌一律 `unpaired` |
| 新网络面 | **无**。宿主侧只新增**出站** loopback 调用（见 §27.5），`/ios/v1` 仍是唯一入站面 |

### 27.3 五种应答体

| 方法 | 请求 `p` | 响应 `r` |
|---|---|---|
| `squads.state` | `{}` | `{squads:[Squad], runs:[Run], presets?:[string], host:{ownerPid?}}` |
| `squads.list` | `{}` | `{squads:[Squad]}`（同一次读取的定义半区） |
| `squads.runs` | `{}` | `{runs:[Run]}`（同一次读取的运行半区） |
| `squads.runMember` | `{squadId, memberId, firstMessage?}` | `{run:Run}`，其 `kind` 为 `member` |
| `squads.runSquad` | `{squadId, goal?}` | `{run:Run}`，其 `kind` 为 `squad` |

```
Squad  = { id, name, description?, workspaceId?, leadPreset?, order?, members:[Member] }
Member = { id, name, preset?, permission?, model?, reasoningEffort?, brief? }
Run    = { id, squadId, kind:'squad'|'member', memberId?, sessionId, createdAt,
           status:'running'|'settled'|'failed', failure? }
```

- `permission` 是 DSH 权限预设原值：`read-only` / `workspace-write` / `danger-full-access`。
- `Run.kind` 在这条线上**必填**；插件账本里整队运行出现之前记下的运行不带 `kind`，按它本就成立的成员运行读成 `member`。
- **不过线**：定义的 `createdAt`/`updatedAt`、成员的 `teamId` 回指、以及交给 Lead 的 `goal` 都留在宿主侧。行读不懂就拒绝，不修补。
- `presets` 只在宿主给出可用列表时出现，与 `GET /state` 同义：缺席是「这个部署没有可读的预设注册表」，不是空列表。
- `squads.list` 与 `squads.runs` 是同一次读取的两个半区，所以小队名册与运行历史不可能互相矛盾。

#### `squads.state`

```json
{"t":"req","id":7,"m":"squads.state","p":{}}
{"t":"res","id":7,"ok":true,"r":{"squads":[{"id":"squad-release","name":"Release","description":"the release squad","workspaceId":"w-1","leadPreset":"liangshen","order":1,"members":[{"id":"m-lead","name":"Lead","preset":"liangshen","permission":"workspace-write"},{"id":"m-review","name":"Reviewer","model":"deepseek/deepseek-chat","reasoningEffort":"high","brief":"read the diff before the merge"}]}],"runs":[{"id":"run-1","squadId":"squad-release","kind":"member","memberId":"m-lead","sessionId":"session-a","createdAt":1760000001000,"status":"running"}],"presets":["liangshen","coder"],"host":{"ownerPid":4242}}}
```

#### `squads.list`

```json
{"t":"req","id":8,"m":"squads.list","p":{}}
{"t":"res","id":8,"ok":true,"r":{"squads":[{"id":"squad-release","name":"Release","workspaceId":"w-1","members":[{"id":"m-lead","name":"Lead"}]}]}}
```

#### `squads.runs`

```json
{"t":"req","id":9,"m":"squads.runs","p":{}}
{"t":"res","id":9,"ok":true,"r":{"runs":[{"id":"run-1","squadId":"squad-release","kind":"member","memberId":"m-lead","sessionId":"session-a","createdAt":1760000001000,"status":"running"},{"id":"run-2","squadId":"squad-release","kind":"squad","sessionId":"session-c","createdAt":1760000003000,"status":"failed","failure":"session/create refused"}]}}
```

#### `squads.runMember`

```json
{"t":"req","id":10,"m":"squads.runMember","p":{"squadId":"squad-release","memberId":"m-review","firstMessage":"read the diff"}}
{"t":"res","id":10,"ok":true,"r":{"run":{"id":"run-2","squadId":"squad-release","kind":"member","memberId":"m-review","sessionId":"session-b","createdAt":1760000002000,"status":"running"}}}
```

#### `squads.runSquad`

```json
{"t":"req","id":11,"m":"squads.runSquad","p":{"squadId":"squad-release","goal":"ship 0.5.0"}}
{"t":"res","id":11,"ok":true,"r":{"run":{"id":"run-3","squadId":"squad-release","kind":"squad","sessionId":"session-c","createdAt":1760000003000,"status":"running"}}}
```

`goal` 成为 Lead 会话 system prompt 里的 `team:squad` 上下文，**不**走第一条用户消息；`firstMessage` 才是排队给用户的输入，且只有 `squads.runMember` 带它。

### 27.4 错误码

失败一律是既有信封的 `{ok:false, e:{code, msg}}`，从不空成功。

| `code` | 含义 |
|---|---|
| `squads-unavailable` | 本宿主没有桥能到达的小队域：插件 loopback 路由没有**连接**、旁边没有可读账本，或应答体不是可读的域。读不到就报错，绝不回空板 |
| `squads-run-unavailable` | 定义读得到，但两条运行指令服务不了：到达不了任何 loopback 运行路由，只读账本也启动不了会话。回这条码，而不是一个从未启动的运行 |
| `invalid-args` | 缺 `squadId` / `memberId`，或 `firstMessage` / `goal` 不是字符串；此时宿主一次都没被问 |
| 插件自己的码，原样透传 | `team-not-found`（未知小队）、`member-not-found`（未知成员）、`preset-registry-unavailable` / `preset-unknown` / `preset-unavailable`（预设不可用）、`workspace-required` / `workspace-unavailable` / `workspace-unknown`（缺工作区）、`model-pin-invalid`、`session-create-failed`、`session-rename-failed`、`session-pin-failed`、`session-prompt-failed`、`forbidden`（围栏拒绝）、`ledger-corrupt`（账本读不懂）等 |

```json
{"t":"req","id":12,"m":"squads.runMember","p":{"squadId":"squad-404","memberId":"m-lead"}}
{"t":"res","id":12,"ok":false,"e":{"code":"team-not-found","msg":"no team has that id"}}
```

### 27.5 宿主怎么到达小队域

优先级：**插件自己的 loopback 路由 → 只读账本兜底**。

| 顺序 | 目标 | 说明 |
|---|---|---|
| 1 | `GET /dsh-agents/api/state` | 定义、运行、`presets`、`host.ownerPid` 的活源 |
| 1 | `POST /dsh-agents/api/run` | body `{teamId, memberId, firstMessage?}`（`squadId` 映射为插件的 `teamId`） |
| 1 | `POST /dsh-agents/api/squad/run` | body `{teamId, goal?}` |
| 2 | `$DSH_HOME/dsh-agents/ledger.json`（只读） | 仅当 loopback **根本连不上**；按插件同一套规则校验（`schemaVersion`、`revision`、`teams`/`runs` 数组与行字段），`ownerPid` 从旁边的 `ledger.json.lock` 读；**不写、不加锁、不创建** |

- 基址来自宿主自己注入的 web server：`ctx.webServer.getOrigin()`（例如 `http://127.0.0.1:3080`），**每次调用现取**——该行可能在监听端口绑定前挂载，那时 `getOrigin()` 抛错，读成「还没有端口」。
- 请求带 `origin: <该 origin>`，正是插件浏览器围栏读作同源信号的那个头；socket 也必须来自 loopback。不借 cookie、不带别的头。
- **应答即权威**：任何状态码的应答都不触发兜底，插件写的 `code`/`error` 原样过线。路由不存在（404 等）→ `squads-unavailable`；围栏拒绝（`forbidden`）原样过线，**绝不**改读账本来绕过它。
- 兜底里两条运行指令**失败即关**（`squads-run-unavailable`），因为账本只是最后一次提交的写，不会启动任何东西。

### 27.6 兼容与否决项

- **老桥 + 新客户端**：`hello` 不公告 `squads.v1` → 客户端隐藏小队入口，退回它原来的 agent 来源。
- **新桥 + 老客户端**：逐字节不变；未声明能力者五个方法都是 `unknown-method`。
- **没装 `dsh-agents`**：能力仍公告（它是本桥的事实），只有用到的方法回 `squads-unavailable`。
- **宿主绑在非 loopback 地址**：插件围栏拒绝，桥原样回 `forbidden`，不因此改读账本。
- **不引入包依赖**：桥不 import `dsh-agents`；三条路由路径与错误码按冻结契约在本包内各写一份。

### 27.7 本节不推送事件

运行状态与定义变更都没有新主题。客户端在两条运行指令成功后自己重读 `squads.runs`（或一次 `squads.state`）；代价写在这里：桌面上新建的小队或运行，要等手机下一次刷新才看得见。


---

## 28. 推送通道（2026-10-21，独立变更）

状态：**追加**。不改 §1–§27 的任何信封字段、方法名、主题名、能力名与错误码；新增能力名 `push.v1`、一个写方法 `push.register`，并把 `hello.r.minor` 由 **15** 提到 **16**。§3 的审批认领、§11.3 的提问认领、两处的 `unavailable` 判据**一个字都不动**——本节补的是一条与 `/ios/v1` 完全无关的出站通道，手机离线时桥仍然不认领，这条既有事实不因本节改变。

动机是一句事实：手机锁屏、App 退到后台、或链路被系统掐掉之后，桥这边发生的事（一个回合跑完了、一个回合异常结束了、一条新的待答提问或审批出现了）没有任何一条能到达用户。手机端的实时性全部建立在一条**活着的 WebSocket** 上，而这条连接的寿命由 iOS 决定，不由协议决定。推送不补这条连接的洞，它只回答一个问题："有事发生，请来读"。答案仍然要客户端自己走既有的读方法去取。

### 28.1 一条原则：推送只是通知，不是状态

这条原则是本节的地基，其余各条都从它推出来：

- **通知不是状态。** 一条推送到达只意味着"某一刻发生过某件事"，它不携带、也不能被解读为任何会话的当前状态。客户端收到通知后**必须**按既有方法读事实：会话名册走 `session.list`（§9），待答提问走 `question.list`（§24），历史与实时增量走 `session.snapshot` / `session.delta`（§2、§20）。
- **桥不因为推送变成第二份状态。** 本节不新增任何主题、任何帧、任何服务端缓存的状态机。桥发出去的每一条通知都是它当时看到的一个事件（一次 `turn-end` 增量、一次新认领），发完即忘；它不保存"手机看过哪条通知"，也不因为一条通知的送达与否改变任何既有帧的内容、顺序或是否发送。
- **通知可以丢、可以晚、可以重复。** APNs 是尽力而为的，静默、免打扰、系统节流、令牌过期都会让一条通知不到。协议因此不承诺送达，也不要求客户端为丢掉的条目做补偿：补偿的路是重连后读事实，那条路 §20 与 §24 早就铺好了。
- **通知不是许可。** 它不认领、不续命、不改任何 deadline，也不改变 §3 里"沉默不等于同意"的结论。

### 28.2 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 末尾追加 `push.v1`：声明"我会在拿到系统推送令牌后调一次 `push.register`"。 |
| `hello.r.capabilities`（宿主） | 只有真正实现该方法的桥才追加同名一项。**未公告时客户端一帧都不发**，行为与 §27 之前逐字节一致。 |
| `hello.r.minor` | `16`（原 `15`）。 |
| `proto` | 仍为 `1`。 |

双向各一次，与 §17、§23、§24 同一判据：客户端必须声明，宿主必须公告；缺任何一边，`push.register` 都是 `unknown-method`，且不写任何设备表。

能力名是**公告不是协商**：桥公告 `push.v1` 说的是"这个桥能记住你的推送令牌"，不是"这个桥一定会给你发通知"。**未配置 APNs 的桥照样公告、照样应答 `ok:true`**（见 §28.3 末段）——登记是登记，发送是另一件事，把两者混成一个能力会让客户端在一个纯部署问题上得到协议级错误。

### 28.3 方法 `push.register`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"push.register", p:{deviceToken, environment, bundle, liveActivityTokens?, locale?}}` |
| 应答 | `{t:"res", id, ok:true, r:{ok:true}}` |

请求参数：

| 键 | 类型 | 语义 |
|---|---|---|
| `deviceToken` | string | APNs 设备令牌，十六进制字符串（`registerForRemoteNotifications` 回调里那份 `Data` 的 hex）。空串不合法。 |
| `environment` | string | `"sandbox"` 或 `"production"`。开发签名构建是 `sandbox`，TestFlight / App Store 是 `production`。桥按它选 `api.sandbox.push.apple.com` 还是 `api.push.apple.com`。 |
| `bundle` | string | App 的 bundle id，桥原样作为 `apns-topic`。空串不合法。 |
| `liveActivityTokens` | array? | 可选。`[{activityId, token}]`，每项两个非空字符串。本节只定义"收下并存住"这一件事，**不**定义 Live Activity 的推送语义（见 §28.9）。 |
| `locale` | string? | 可选，BCP 47，用于通知文案的本地化选择。桥读不懂就用默认文案，不拒绝。 |

- 这是**写**方法，也是**幂等**的：同一台设备再登记一次就是覆盖旧值。换令牌（重装、恢复备份、令牌轮换）走的就是这个动作，不需要撤销方法，也没有 `push.unregister`——撤销设备仍然走既有的删行路径（§9 的名册是文件，删行即撤销设备，登记随行一起消失）。
- 登记落在**桥自己的设备表**里：与 §9 名册同一条记录、同一份 `devices.json`，作为该设备的一个附加字段。它不是新文件、不是新表、不是第二份设备身份；桥重启后随名册一起读回。
- 应答体只有 `{ok:true}`。没有令牌回显、没有服务端时间戳、没有任何可被误读成"推送已就绪"的字段：桥确实不知道 APNs 会不会接受这条令牌，第一次真实发送才知道。
- **未配置 APNs 的桥：应答仍是 `{ok:true}`。** 这条不是宽容，是边界：是否配置推送是部署事实，不是协议错误。客户端因此**不得**把 `ok:true` 理解为"推送一定到"，也不得为这个区别准备两条代码路径。
- 错误码沿用既有码表，不新增语义：

| `code` | 何时 |
|---|---|
| `unpaired` | 未配对。与其它方法一致，没有设备令牌的连接不写任何设备表。 |
| `invalid-args` | `deviceToken` / `environment` / `bundle` 缺失或不合法，`environment` 不是那两个值之一，或 `liveActivityTokens` 不是每项都带两个非空字符串的数组。此时设备表一个字节都不写。 |
| `unknown-method` | 未声明 `push.v1` 的能力（§28.2），或桥根本不实现这个方法。 |
| `internal` | 设备表写盘失败。**登记失败必须让客户端看见**：它决定要不要重试，而一条没落盘的登记意味着这个设备永远收不到通知。 |

### 28.4 载荷与隐私

载荷只有下面这些键：**表里七个，顶层仍是 `aps` / `w` / `s` / `st` / `url` 五个（`w` 可缺席），没有第八个**。

回合结束、异常结束、提问这三类事件逐字如此：

```json
{"aps":{"alert":{"title":"重构推送通道","body":"回合结束"},"sound":"default"},
 "w":"dsh-web","s":"session-abc","st":"turn-end","url":"whale://session/session-abc"}
```

审批多一个 `aps` 自己的成员 `category`，其余一字不差：

```json
{"aps":{"alert":{"title":"重构推送通道","body":"有待确认的审批"},"sound":"default",
        "category":"dev.dsh.Whale.category.approval"},
 "w":"dsh-web","s":"session-abc","st":"approval","url":"whale://session/session-abc"}
```

| 键 | 含义 |
|---|---|
| `aps.alert.title` | **会话名**（§26 那条标题来源的短名）。取不到就退到固定的中性文案，不塞别的。 |
| `aps.alert.body` | **状态**的固定文案之一：`回合结束` / `回合异常结束` / `有待回答的问题` / `有待确认的审批`。**不带失败原因的自由文本**，也不带工具名。 |
| `aps.category` | **仅 `st=approval` 时**为 `dev.dsh.Whale.category.approval`：客户端静态注册的那条审批分类的标识符，两个按钮（批准 / 拒绝）由它带来。其余事件**不带这个键**——不是空串、不是 `null`，是整个键缺席。 |
| `w` | 工作区短名（会话 `cwd` 的最后一段）。桥拿不到时**整个键缺席**，不填空串。 |
| `s` | 会话 id，逐字。 |
| `st` | 事件名：`turn-end` / `turn-error` / `question` / `approval`。它是"发生过什么"，不是"现在是什么"（§28.1）。 |
| `url` | 深链，逐字 `whale://session/<sessionId>`，只有这一种形态。 |

**`aps.category` 缺席即无按钮，且与今天逐字节相同。** iOS 把它当成通知的 `categoryIdentifier`，只有它命中一条已注册分类时才画按钮；键缺席时横幅就是"只能点开"的那一种，点开照旧走 `url`，客户端不因为缺这个键改变任何既有行为。这是一次**加法**：本节加这个键之前的六键载荷仍然是合法载荷，老客户端收到七键载荷也照旧投递、照旧导航——多出来的成员它不认识，也不必认识。分类的标识符与按钮的文案归客户端所有，桥只逐字转发这一个名字，不解释按钮说什么。

为什么扩这一个键、扩了什么、放弃了什么，见[决策记录](../.agents/notes/implemented/architecture/2026-11-01-approval-banner-names-a-category.md)。

**正文永不进载荷。** 这条是硬约束，不是约定：

- 没有用户消息、没有助手回答、没有思考过程；
- 没有工具入参、工具输出、文件名、路径、命令、代码片段；
- 没有问题正文、选项文案、审批的 `displayReason` 自由文本；
- 没有任何"摘要"字段。会话名与状态文案是仅有的两段人类可读文字，且会话名是**用户自己给的标题**，不是内容推导。

理由是载荷会经过苹果的服务器、会落在锁屏上、会进通知中心的历史，而会话内容是用户与 agent 之间最私密的那部分。通知的价值在"提醒你回来读"，不在"把内容搬出来"——所以能少一个字就少一个字。

### 28.5 什么时候发

只发两类事件，都落在桥这一侧已经看见的东西上：

| 事件 | 触发点 | `st` |
|---|---|---|
| 该会话的回合结束 | `session.delta` 的 `turn-end` 增量（§2.4）到达桥时 | `turn-end`；宿主给的 `reason` 不是正常结束（`error` / `interrupted` 一类）时是 `turn-error` |
| 该会话出现新的待答提问或审批 | 桥认领成功（在线认领已发出第一帧，或提问走 §32 离线认领）**且没有可作答的浏览器客户端在线**（宿主 `typertGateway.hasLiveClient()` 为假） | `question` / `approval` |

**第一行（回合结束）的触发点已由 §34 改写**：`turn-end` 增量到达时先记成待发，等该会话安静后再发。

**第二行（提问与审批）的发送门控（2026-11-07 修订）**：`question` 与 `approval` 的推送只在**「没有可作答的浏览器客户端」**时发送（宿主 `typertGateway.hasLiveClient()` 为假）；有浏览器面板在线时，面板本身就是送达，APNs **一帧都不发**。推送载荷（§28.4）、去重与限流、APNs 410 处理（§32.4）均不变。锁屏实况卡（§29）本次未纳入该门控。

- **去重**：同一 `(sessionId, st)` 在 30 秒窗口内至多发一条。多台手机同时跟着一场会话、或多条连接各收到一次同一个 `turn-end`，都只换一条通知。
- **限流**：同一会话两次通知之间至少 10 秒；整个桥每分钟至多 30 条。超出的**丢弃**，不排队、不补发——理由还是 §28.1：通知迟到不如不迟到，事实在客户端连上后自己会读到。
- **失败即吞**：APNs 的连接失败、401、5xx、超时，一律记一行日志后丢弃。它们**不得**影响任何既有帧的收发：发送在独立的异步路径上，不 await 在 `session.delta` 的广播路径里，也不因一次失败而重试出一串重复通知。
- **发给谁**：只发给设备表里**登记过推送令牌且仍在册**的设备。没有登记的设备一条都不发；设备被删行后立即停止。
- **一枚令牌只投一次**：设备表里两行拿着同一枚 APNs 令牌时按**一次投递**计，不按行数计——那两行是同一台手机两次配对留下的同一个 App 安装，锁屏只有一处。所以同一台手机重配对是**换凭据**而不是**加设备**：桥复用那一行（`deviceId` 不变，`push` 登记覆盖这一行自己的值），旧凭据随即失效。
- **不因通知改变认领**：一个没有任何手机在线的桥仍然不认领审批与提问（§3、§11.3），所以这两类事件在手机离线时**本来就不会发生**——这是 §28.8 的已知限制，不是本节遗漏。

### 28.6 客户端规则

1. 收到通知**只做导航**：点开就走 `url`，落到 `whale://session/<id>` 对应的会话屏。
2. 进屏之后**按既有方法读事实**：`session.snapshot` 拿基线、`question.list` 拿待答提问（落地时即读，见 §24.6）、必要时 `session.list` 刷新名册。**不得**用 `st` 推断会话现在是否在跑、有没有待答问题、上一回合成没成功。
3. 通知到达时 App 可能已经在前台连着，也可能刚重连：两种情况下都**不要求**去重、也**不要求**忽略——重复读一次事实的代价是零，而按通知改本地状态的代价是把一次误读写成持久化的错。
4. `push.register` **每次拿到系统令牌就调一次**（含令牌变化、含 `environment` 变化）。没拿到令牌（用户拒绝通知权限）就不调，也不影响任何既有功能——推送是纯加法。
5. 登记失败（`internal`）可以按退避重试，别把它当成致命错误：没有推送的 App 仍然能用整条 §1–§27 的协议。

### 28.7 兼容性

照 §24.4 的三档写法：

- **老桥 + 新客户端**：`hello.r.capabilities` 里没有 `push.v1` → 客户端**一帧都不发**，不调 `push.register`，不申请远程通知的登记路径依赖；能力缺席时既有行为逐字节相同。**不得**把"没有这个能力"渲染成"这个桥不支持推送"以外的任何东西，更不得据此关掉任何既有功能。
- **新桥 + 老客户端**：不声明 `push.v1`，方法回 `unknown-method`，设备表不写，桥一条通知都不发（通知只发给登记过的设备）。`hello` 与 §27 逐字一致，多出的只是 `capabilities` 里的一项与 `minor` 的 16。
- **新桥 + 新客户端**：`hello.r.minor = 16`，`capabilities` 多一项；除这一个写方法与通知本身之外没有任何字段或语义变化——没有新信封字段、没有新主题、没有既有方法的行为变化。
- **新桥但未配置 APNs**：与"新桥 + 新客户端"在线上**完全一致**，只有通知不会到。客户端无法、也不必区分。

### 28.8 已知限制：L0 不在本节

这是本节最需要写清楚的一条，因为它是刻意留的洞：

- **本节只覆盖 L1 / L2**：一个已经跑起来的回合结束了（正常或异常），以及桥**确实认领到**的提问与审批。前者不需要任何人答应什么，后者只在至少一个已配对客户端在线时才会被认领（§3、§11.3）。
- **L0 仍然是洞**：手机完全不在这条链路上时，桥不认领审批（宿主按 `unavailable` 处理）也不认领提问（交回宿主自己的 deadline）。要让"手机离线也能批"成立，必须改 §3 / §11.3 的认领语义——那是**另一个独立决策**，牵涉到超时、谁有资格答、以及"沉默不等于同意"这条结论是否还成立。本节**不碰**它：推送在这一层能做的只是"事后通知你回去看"，而一件事既然已经被判成 `unavailable`，通知用户也无从补救。
- 顺带记下这条限制的代价：一个只在后台的手机不会因为本节而多答出一道审批题。它的收益只有一条——回合结束不再需要用户自己去翻。

**本节的 L0 结论已由 §38 复核并维持**：提问那一半由 §32 接管，审批这一半由 §38 结案——结论仍然是不做，而且不是"还没轮到"，是三条已经写死的判据（§38.1–§38.3）。洞还在，它不再是"待定"。

### 28.9 本次**未**做

- **不改认领语义。** §3 与 §11.3 一个字都不动，理由见 §28.8。
- **不发事件、不新增主题。** 通知走 APNs，不走 `/ios/v1`；线上的主题集合与 §27 完全一致。
- **不做 Live Activity 的推送语义。** `liveActivityTokens` 只被收下并存住；它的更新载荷（`aps.content-state`、`apns-push-type: liveactivity`）要另一套冻结的键与另一份状态模型，那是下一个独立变更——**已由 §29 接管**（2026-10-21，独立变更）。
- **不做已读、不做通知去重表、不做送达回执。** 桥发完即忘（§28.1），客户端重连读事实即可。
- **不引新依赖。** APNs 的客户端用 `node:http2` 与 `node:crypto` 手写（ES256 JWT），密钥路径与 Team ID / Key ID 只从桥的配置或环境变量读，**绝不入库**。
- **不做"通知里带一个答复按钮"。** 那需要通知扩展、需要一条能脱离主进程的答复路径，也就必然要动 §3 的认领——正是本节不做的事。


---

## 29. 实况卡推送（2026-10-21，独立变更）

状态：**追加**。不改 §1–§27 的任何信封字段、方法名、主题名、能力名与错误码，也不改 §28 的任何一条：不新增方法、不新增能力名，`push.register` 的请求与应答只追加一个可选键（§29.9）。本节只把 §28.3 已经收下的 `liveActivityTokens` 接上它本来就缺的那一半——**推送语义**——并把 `hello.r.minor` 由 **16** 提到 **17**。§28.9 里"不做 Live Activity 的推送语义"那一条由本节接管；§3 的审批认领、§11.3 的提问认领、以及 §28.8 的 L0 结论，一个字都不动。

边界是一句话：**§28 是通知，§29 是实况卡的内容更新。** 通知回答"有事发生，请来读"，它落在通知中心里，点开就导航；实况卡回答"这块已经长在锁屏上的玻璃现在写什么"，它自己就是那块玻璃。两者共用同一份设备登记、同一个 APNs 通道、同一套"失败即吞"的纪律，但它们是两条独立的出站流：键不同、状态模型不同、限流也各自计（§29.4）。

### 29.1 一条原则：实况卡推送也不是状态

沿用 §28.1 的推理，只是换一个面：

- **卡是陈述，不是账本。** 一条 `content-state` 只说明"某一个时刻，桥看见的是这样"，它不是一个可以被查询的当前状态。客户端读事实的路一条都没变：会话名册走 `session.list`（§9），待答提问走 `question.list`（§24），历史与实时增量走 `session.snapshot` / `session.delta`（§2、§20）。卡片上写的东西**不得**被回灌进任何本地存储，也不得被当成"上一回合怎么样了"的答案。
- **推送只改卡面，不写任何本地持久化。** 两边各自不写什么要说清楚：桥侧不落盘，它从已经看见的事实里算出一份 `content-state`，发出去即忘；本节唯一允许它留下的东西是 §29.4 去重用的那份进程内指纹，重启清零，不被任何读方法看见。客户端侧不因为收到一条推送写任何东西——不留"最后一张卡的内容"，不改名册、不改提问列表、不改历史；卡片是系统替它画的一块玻璃，画完就完了。
- **卡可以旧、可以停、可以不刷。** `stale-date` 是机制不是兜底（§29.3、§29.7）：一条没跟上的卡会自己变成 "As of …"，而不是继续声称"正在跑"。这与 §28.1 的"通知可以丢、可以晚、可以重复"是同一个结论的两种表现。
- **卡不是许可。** 它不认领、不续命、不改任何 deadline，也不能被点成一次答复（§29.8）。

### 29.2 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 不变：仍是 `push.v1`，仍只说明"我会在拿到系统令牌后调一次 `push.register`"。 |
| `hello.r.capabilities`（宿主） | 不变：公告 `push.v1` 的桥才应答 `push.register`。 |
| `hello.r.minor` | `17`（原 `16`）。 |
| `proto` | 仍为 `1`。 |

- **不新增能力名。** `push.v1` 说的本来就是"这个桥能记住你的令牌"，实况卡推送是同一份登记的下游。为它再加一个能力名，会让客户端在同一个开关上判两次，还会造出一条不存在的组合（"能登记实况卡令牌，但不会用它"）——那不是能力，那是部署。
- **`liveActivityTokens` 已在 §28.3 定义，本节只给它语义。** 请求与应答的形状、`invalid-args` 的判据、落在设备表哪一格、`unpaired` / `internal` 的条件，逐字沿用 §28.3。本轮**不改既有键的语义**；对 §28.3 的登记项只追加一个**可选**键 `sessionId`（§29.9），既有两项的形状、判据与错误码不变；追加的可选键 `sessionId` 按 §29.9 的三档判。
- **公告不是协商**，与 §28.2 同一条：未配置 APNs 的桥照样公告 `push.v1`、照样应答 `{ok:true}`。`minor` 到 17 说的是"这个桥懂实况卡的语义"，不是"这个桥一定会给你推"。

### 29.3 载荷与发送时机

APNs 头逐字如下，没有第五个：

```
apns-push-type: liveactivity
apns-topic: <app bundle>.push-type.liveactivity
apns-priority: 10
apns-expiration: 0
```

- `apns-topic: <app bundle>.push-type.liveactivity` —— `<app bundle>` 是 §28.3 里那个 `bundle`，本期是 `dev.dsh.Whale`，所以实况卡的主题是 `dev.dsh.Whale.push-type.liveactivity`。它**不是** `dev.dsh.Whale` 本身：通知与实况卡是苹果的两个不同投递面，主题写错会被 APNs 直接拒掉。
- `apns-priority: 10` 是"立刻投递"。实况卡的全部价值就在于跟得上，攒着一次投递等于不发。
- `apns-expiration: 0` —— `update` 与 `end` **都是** 0。过期的事实不许补发：一条十分钟前的"正在跑"比没有卡更糟。

载荷的 `aps` 键只有这些，**没有第七个**：

```json
{"aps":{
  "timestamp":1750000000,
  "event":"update",
  "content-state":{
    "phase":"waitingForAnswer",
    "statusLine":"Waiting for your answer",
    "questionHeader":"重构推送通道",
    "optionLabels":["继续","先停一下"],
    "asOf":771692800.0,
    "runningCount":2
  },
  "stale-date":1750000090,
  "relevance-score":100}}
```

| 键 | 类型 | 语义 |
|---|---|---|
| `timestamp` | number | 发送时刻，Unix epoch 秒（整数）。 |
| `event` | string | `"update"` 或 `"end"`，只有这两个取值。 |
| `content-state` | object | `SessionActivityState` 的 JSON，键见下表。 |
| `stale-date` | number | `timestamp + 90`，Unix epoch 秒。过了这个点，系统会把卡标旧。 |
| `relevance-score` | number | `waitingForAnswer` = **100**、`failed` = **90**、`running` = **60**、`ended` = **10**。 |
| `dismissal-date` | number? | 只在一个 `end` 里出现。会话已经不在名册上（这张卡说的东西不再存在）时 = `timestamp`；正常结束则整个键缺席，把卡片留给系统的默认收走。 |

`content-state` 的键，同样只有这些：

| 键 | 类型 | 语义 |
|---|---|---|
| `phase` | string | `"running"` / `"waitingForAnswer"` / `"failed"` / `"ended"`。 |
| `statusLine` | string | 卡上那一句。 |
| `questionHeader` | string? | 宿主给这条提问的短头行，缺席即没有。 |
| `optionLabels` | string[]? | 最多 **2** 个选项标签；缺席与空数组合义相同。 |
| `asOf` | number | 这些事实是什么时候读到的，**苹果参考日期**（`2001-01-01T00:00:00Z`）起的秒数，double。 |
| `runningCount` | number | 在跑会话总数，`>= 1`。本节新增的键，App 侧宽容解码见 §29.6。 |

**`asOf` 的基准是苹果参考日期，不是 Unix epoch。** 这条不是风格问题，是能不能解开的问题：ActivityKit 用默认 `Codable` 策略解 `content-state`，而 `Foundation` 对 `Date` 的 `.deferredToDate` 策略就是"参考日期起的秒数"。写成 Unix 秒会让整条卡解不出来——不是显示错一个时间，是整张卡消失。上式里的 `771692800.0` 对应 Unix 的 `1750000000`，两者差 `978307200`。

**发送时机只有下面这几条，全部落在桥确实看见的东西上：**

| 时机 | 触发点 | `event` / `phase` |
|---|---|---|
| 回合结束 | `session.delta` 的 `turn-end` 增量到达桥时（§2.4） | `end`；宿主给的 `reason` 不是正常结束时是 `failed`，正常结束是 `ended` |
| 出现待答提问 | 桥认领成功并确实发出第一帧之后（§11.1 的 `question.request`） | `update` + `waitingForAnswer` |
| 出现待确认的审批 | 桥认领成功并确实发出第一帧之后（§3 的 `approval.request`） | `update` + `waitingForAnswer`；`statusLine` 用客户端自己的固定短语，不携带任何工具原因文本 |
| 说法或排序位置变了 | 相位变化使 `relevance-score` 随之改变时 | `update` |

**第二行（回合结束，`noteTurnEnd`）的时机已由 §34 改写**：不再在 `turn-end` 增量到达时立即发 `end`，而是等该会话安静后再用当时登记的 `reason` 定 `ended` / `failed`；其余三条时机不变。

- **桥只发它确实看见的东西。** `turn-end` 增量到了才算回合结束，认领成功且发出第一帧之后才算有提问；桥**不推断**"大概该结束了"，也不为了把卡片填满而替某个会话编一个阶段出来。看不见就不发，卡靠 `stale-date` 自己变旧。
- `relevance-score` 由相位直接算出来，不留可配的旋钮：**卡在锁屏上的排序位置也是它该不该被顶上来的一部分**，一张 `waitingForAnswer` 被压在 `running` 下面是错的。
- **`end` 之后不再有 `update`。** 同一 `activityId` 的 `content-state` 与上一次**完全相同**则不发送：比较的是除 `asOf` 以外的全部键（`asOf` 每次都动，为它花一条推送等于什么都没说；`runningCount` 变了卡面就变了，那也算"说法变了"）。这条判据与客户端 `SessionActivityState.saysTheSame` 是同一条。
- 卡在系统里已被收走、或 App 从未登记过这张卡的令牌，桥都不发：它没有可投递的目标（§29.6）。

### 29.4 去重、限流与失败

口径与 §28.5 共用，数字不同：

- **相同不重发**：同一 `activityId` 的 `content-state` 与上一次相同则丢弃（判据见 §29.3）。
- **同一 `activityId` 两次 `update` 至少间隔 5 秒。** §28.5 的"同一会话两次通知至少 10 秒"**不**适用于实况卡：通知的间隔护的是提醒别刷屏，实况卡的间隔护的是锁屏上那块玻璃别每秒重绘一次。
- **整桥每分钟至多 30 条**，与 §28.5 同一个数、同一个口径（按桥计，不按设备、不按 `activityId`）。超出的**丢弃**，不排队、不补发——理由还是 §28.1：一张迟到的实况卡不如不迟到，卡自己会变旧，事实在用户回到 App 之后自己会读到。
- **两者的计数各自独立**，本轮不合并：
  - 失败面不同。通知的额度护的是 APNs 的鉴权与系统节流；实况卡的额度护的是一张长驻屏幕的卡被反复重绘。并成一份，等于让一场长回合的卡更新把"回合结束了"那条通知挤掉——而后者恰恰是本节之外最常发生、也最有用的一条。
  - 反过来，一个被审批与提问刷满的通知额度，不该让锁屏上那张卡停在十分钟前的说法上。
  - 代价写在明处：极端情况下桥每分钟最多对 APNs 发起 **60** 次请求（30 通知 + 30 实况卡）。接受这个上界，因为它是本地限流，不是 APNs 给的额度。
- **失败即吞**：连接失败、401、410、5xx、超时，一律记一行日志后丢弃。它们**不得**影响任何既有帧的收发——实况卡的发送在独立的异步路径上，不 await 在 `session.delta` 的广播路径里，也不因为一次失败而重试出一串重复的卡更新。一条推不出去的实况卡，代价是锁屏上的卡停在旧说法上；一条被它拖慢的帧，代价是用户手里那个会话卡住。
- **令牌生命周期**：App 侧每次拿到令牌变化（换卡、重建、系统轮换）就重新调一次 `push.register`；`liveActivityTokens` 是"当前活着的卡的完整集合"，**覆盖语义**——不是增量，不是历史。一张卡结束时它就从下一次登记里消失。桥侧收到 **410** 就把该令牌从设备行里删掉：这张卡已经不在系统里了，再发只会继续 410。删令牌不走新方法，也不回报给客户端——登记是客户端的事，清理由下一次登记覆盖。

### 29.5 隐私

完全沿用 §28.4，一个字都不加宽：

- `content-state` 里**没有**用户消息、没有助手回答、没有思考过程、没有工具入参输出、没有文件名或路径、没有命令与代码片段。
- **没有问题正文。** `questionHeader` 是宿主给这条提问自己的短头行（§11 的 `header`），不是题面的截断；`optionLabels` 是选项的标签，最多两个，**不是按钮**，也不是选项的描述文案。
- `statusLine` 是客户端自己那份短语表里的固定词（一张卡是玻璃，屏幕上的字按本仓的语言规矩用英文），不是任何内容的摘要。
- 没有"最后一句"、没有"摘要"字段；也**没有 `url`**——深链走 App 自己的 `widgetURL`，载荷里不带。

理由是 §28.4 那条理由的加强版，不是另一条理由：通知会经过苹果的服务器、落进通知中心的历史；实况卡**还额外长在锁屏上**，而且会一直长到有人收走——泄漏面更大，能少一个字就少一个字。

### 29.6 兼容性

照 §28.7 的三档写法：

- **老桥 + 新客户端**：桥不推实况卡（它没有这套语义），`liveActivityTokens` 仍按 §28.3 被收下并存住，成为一条没人读的记录。App 侧的卡继续只由本地 reducer 更新（§28 的现状），不因为等不到推送而改任何行为：它**无法**区分"这个桥不会推"与"这个桥暂时没发"，所以不得据此降级、关掉或隐藏卡片。
- **新桥 + 老客户端**：老客户端的 `SessionActivityState` 没有 `runningCount` 这个字段，`Codable` 忽略未知键，卡照常解、只是不显示那个数字；卡自己的本地更新路径也照旧。反过来，任何一份**缺 `runningCount`** 的 `content-state`（例如桥侧的旧构建）必须被新客户端宽容解码为 **`1`**：这个数的含义是"在跑会话总数"，缺省就是"至少这一张卡"。
- **新桥但未配置 APNs**：与"新桥 + 新客户端"在线上完全一致，只有卡不会更新。卡靠 `stale-date` 自己变旧，用户看到的是 "As of …"，不是一张永远在跑的死卡。客户端**无法、也不必**区分。
- **`activityId` / token 缺席时，两侧各做什么**：
  - 客户端：没有 `activityId`（卡没起成、系统拒绝、或用户关了实况活动）就**不登记**，`liveActivityTokens` 交空数组或缺席——§28.3 早就允许它缺席。一个没有卡的令牌推给桥，只会换来一串 410。
  - 桥：设备行里没有对应令牌、或整份集合为空，就**不发**实况卡，只发 §28 的通知。它不会为一张不在名册上的卡造一条更新，也不会拿通知的主题去投一张卡（两个主题不同，见 §29.3）。

### 29.7 已知限制：离线仍然是洞

这条要和 §28.8 放在一起读，因为它就是同一个洞：

- **手机完全离线时，桥仍然不认领提问与审批**（§3、§11.3），所以"锁屏上直接回答"仍然做不到。一张 `waitingForAnswer` 的卡只在**至少一个已配对客户端在线**、桥真的认领到那条提问之后才会出现；手机彻底离线时这个阶段本来就不会发生。卡能做的只有"让你回去读"，而一件事既然已经被判成 `unavailable`，把卡推出来也无从补救。
- **卡是玻璃，不是入口。** 这一轮没有任何按钮（§29.8）：点开只回到会话页（`widgetURL`），答复、审批、继续跑，都得在 App 里做。
- **卡会旧，而且应该说它会旧。** 静默 90 秒后 `stale-date` 到点，卡上的一切换成 "As of …"。这是有意的：宁可显得慢，不可显得假。
- **去重与限流是进程内内存表**，桥重启清零。重启之后第一份 `content-state` 一定发得出去（那是对的），也可能把一条刚推过的重复一次（那也是对的：卡上写的是同一句真话）。
- 顺带记下代价：一个只在后台的手机不会因为本节而多答出一道审批题；它的收益只有一条——用户不必打开 App 就知道某个回合是跑完了、在等人答、还是停了。

### 29.8 本次**未**做

- **不做通知扩展。** 那一层要的是一个能被系统在没有主进程时调用的扩展 target，与本节无关。
- **不做锁屏上直接答复。** 那需要一条能脱离主进程的答复路径，也就必然要动 §3 的认领——正是 §29.7 说的那个洞。
- **不改 §3 / §11 的认领语义。** 一个字都不动，理由见 §28.8。
- **不发事件、不新增主题、不新增方法、不新增能力名。** 实况卡走 APNs，不走 `/ios/v1`；线上的主题集合与 §28 完全一致，`push.register` 的帧除 §29.9 那个可选键外与 §28.3 逐字相同。
- **不做送达回执、不做已读、不做卡片状态的服务端缓存。** 桥发完即忘（§29.1）；客户端回到 App 之后读事实即可。
- **不引新依赖。** 与 §28.9 同一条：APNs 的客户端沿用桥侧手写的 `node:http2` + `node:crypto`（ES256 JWT），密钥只从配置或环境变量读，**绝不入库**。

### 29.9 登记项的会话归属（对 §28.3 的追加）

`push.register` 的 `liveActivityTokens` 每一项由 `{activityId, token}` 扩成 `{activityId, token, sessionId?}`：

| 键 | 类型 | 语义 |
|---|---|---|
| `activityId` | string | §28.3 的原文不变：ActivityKit 那张卡的 id。 |
| `token` | string | §28.3 的原文不变：这张卡的推送令牌。 |
| `sessionId` | string? | **本轮追加的可选键**：该卡所属会话的 id，就是 §9 名册里的那个 id。 |

- **`sessionId` 让桥把一张卡和它说的那件事绑起来。** 桥要推一条卡更新，必须知道"这条 `content-state` 说的是哪一场会话"；没有它，桥只能把一份桥级聚合状态发给每一张卡——每张卡收到同一份内容，而其中最多只有一张是对的。
- **缺席时桥不得向该令牌推送任何卡更新。** 不能拿别的会话的状态去填这张卡，也不能推一份桥级聚合冒充这张卡的说法；桥只允许记一行日志然后跳过它。理由是一句话：**锁屏上的卡写着某个会话的状态，把 A 的状态写给 B 的卡，比不更新更糟**——不更新的卡会自己变旧（`stale-date`，§29.3），写错的卡会一直理直气壮地说错话。
- **不新增强制字段，不给既有键改语义。** 错误码判据仍逐字沿用 §28.3：`deviceToken` / `environment` / `bundle` 缺失或不合法，`environment` 不是那两个值之一，或 `liveActivityTokens` 不是"每项都带 `activityId` 与 `token` 两个非空字符串"的数组。追加的 `sessionId` 只按三档决定这张卡怎么处理：
  - **键缺席** → 完全照旧：那张卡不可寻址，桥跳过它并记一行日志，**不是错误**，设备表照常写。
  - **键存在且是合法会话 id**（非空字符串）→ 收下，它就是这张卡的投递地址。
  - **键存在但不是非空字符串** → `invalid-args`，整条 `push.register` 被拒，设备表一个字节都不写。理由：一个自称有地址却读不出地址的令牌，比登记失败更糟——它看起来登记成功了，实际只会被跳过；宁可让客户端当场知道自己的 bug。
  - 三档与"可选键不参与判定"不矛盾：参与判定的是**值是否可用**，不是"有没有带这个键"；键缺席永远是合法的。
- **为什么不做成"桥侧自己查"**：桥看不见 ActivityKit 的 `activityId` 与会话的对应关系——那张卡是 App 自己在系统里起的，`activityId` 由系统生成，桥从头到尾没见过它。客户端是**唯一**同时知道"这张卡"和"它说的是哪个会话"的地方，所以这份映射只能随登记一起送上来。
- **兼容**：老客户端只发两个键，桥据此跳过那些卡，其余行为与 §29.6 的"老桥 + 新客户端"一致——卡继续只由本地 reducer 更新，不因为等不到推送而改任何行为。老桥遇到登记项里多出的键忽略即可，它本来就不发卡更新。方向是单向的：这个键只从客户端流向桥，没有应答、没有回显。

---

## 30. 实况卡一张多行（2026-10-22，独立变更）

状态：**追加**。不改 §1–§29 的任何信封字段、方法名、主题名、能力名与错误码：不新增方法、不新增能力名、不新增主题，只给 [§29.3](./protocol-v1.md#293-载荷与发送时机) 的 `content-state` 追加一个**可选**键 `rows`，并把 `hello.r.minor` 由 **17** 提到 **18**。§29.3 既有六个键的形状与语义、§29.4 的去重与限流、[§29.5](./protocol-v1.md#295-隐私) 的隐私面、§29.6 的兼容三档，一个字都不动。

边界是一句话：**§29 定了一张卡说什么，本节定这一张卡里排几行。** 卡仍然是"陈述，不是账本"（[§29.1](./protocol-v1.md#291-一条原则实况卡推送也不是状态)）；一行也不是一个新的账本项，它只是这一张卡面上的一行字。本节之前，一张卡只说得了一个会话，同时有多个回合在跑时只能靠"多张卡"表达；本节之后，一张卡自己就能排下几个会话。

### 30.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 不变：仍是 `push.v1`，仍只说明"我会在拿到系统令牌后调一次 `push.register`"。 |
| `hello.r.capabilities`（宿主） | 不变：公告 `push.v1` 的桥才应答 `push.register`。 |
| `hello.r.minor` | `18`（原 `17`）。 |
| `proto` | 仍为 `1`。 |

- **不新增能力名。** `rows` 是同一份 `content-state` 里的一个键，不是一条新通道。再加一个名字会让客户端在同一个开关上判两次，也会造出一条不存在的组合（"会推实况卡，但不知道一张卡能排多行"）——那不是能力，那是部署。
- **公告不是协商**，与 §28.2 / §29.2 同一条：`minor` 到 18 说的是"这个桥懂一张卡里排多行"，不是"这个桥一定会送 `rows`"。桥不发 `rows` 永远是合法的，客户端自己合成一行（§30.3 第 2 条）。

### 30.2 `rows` 的形状

[§29.3](./protocol-v1.md#293-载荷与发送时机) 的 `content-state` 键表**只追加一行**：

| 键 | 类型 | 语义 |
|---|---|---|
| `rows` | object[]? | 这一张卡里要排的几个会话；缺席与空数组合义相同。 |

`rows` 的每一项只有三个键，且都是**非空字符串**：

| 键 | 类型 | 语义 |
|---|---|---|
| `name` | string | 该会话的标题，从 §9 名册那一行的 `title`（§25）**规整**而来，规则见下面「名字」。不是 `workspace · name`。 |
| `status` | string | 该会话此刻的状态行，与 `content-state.statusLine` 同一份短语表、同一条语言规矩（屏幕上的字用英文）。 |
| `phase` | string | 类型上取 `"running"` / `"waitingForAnswer"` / `"failed"` / `"ended"` 四值之一，与 `content-state.phase` **逐字相同**，不新增第五个值；但**桥只在行里产生前两个值**（见下面「只放还在等的、还在跑的」）。 |

**名字：与手机侧显示名同源，摘的是路径组而不是一切括号。**

- 桥侧的 `name` 用**与手机侧 `SessionActivityDisplayName` 同一条规则**从标题推导：反复摘掉尾部「内容含 `/` 或反斜杠、或内容为空」的括号组，压缩连续空白，去掉尾边悬挂的标点（`(`、`/`、`·`、`-`、破折号、空白；闭合括号只有在没闭合任何东西时才摘）。一条旁注括号**是名字的一部分**：`Ship (main)` 原样保留——它不是路径，摘它等于替宿主编名字。
- **桥侧上限 48 个 `Character`（字形簇）**，超出按簇截断并补一个 `…`。
- **手机侧渲染时仍会再过一次同一条规则**（对已经规整过的名字是幂等），并按它自己的显示名预算再截（当前 20 个字形簇 + `…`，见 `SessionActivityDisplayName.limit`）。所以「桥 48 字符」不是「卡上一定看得到 48 字符」，也不是两套命名规则——一套规则、两处上限，窄的那一处在屏幕上。

**只放还在等的、还在跑的。**

- `rows` 只承载**仍在 `waitingForAnswer` 或仍在 `running`** 的会话；行上的 `phase` 因此只出现这两个值，**桥不产生终态行**。
- `failed` / `ended` 由​**这张卡自己的** `content-state.phase` 承担（§29.3 原有语义）：同一件事不在两处说，卡已经用一句话讲了"这一回合结束了"，行里再补一条终态就是第二遍。
- 类型仍保留四个值，是为了与 §29.3 的枚举**逐字一致**——客户端解得出终态行（读到就照画，不是错误），但那不是桥该产出的东西。

**状态行只许四个英文词——`statusLine` 与 `rows[].status` 都是。**

`content-state.statusLine` 与每一项的 `rows[].status` **只能**取客户端那张短语表里的四个词之一，一个不多、一个不少：

| `phase` | 唯一允许的那句 |
|---|---|
| `running` | `Running` |
| `waitingForAnswer` | `Waiting for your answer` |
| `failed` | `Stopped` |
| `ended` | `Turn finished` |

- **桥若发中文即违约。** 真机样例里桥曾经送的是 `正在执行` / `有待回答的问题`，那是把宿主侧的中文搬上了玻璃——这张卡是一块 Live Activity，屏幕上的字按本仓的语言规矩用英文（§29.7 已经对 `statusLine` 写过一遍，本节对 `rows[].status` 再说一遍，不是两条规矩，是同一条）。桥侧要发的就是上表那四个字符串，逐字、逐大小写。
- **客户端不照抄表外的值。** 读到一个不在表里的 `status`（老桥、别的桥实现、或者干脆是空串），客户端**丢掉那个词**，按该行的 `phase` 取上表里对应的那一句再画：行本来就带着 `phase`，它总有唯一一句可说。这一条是给客户端的防御，不是给桥的宽限——表外的值仍然是违约，只是它到不了玻璃上。
- 这条表与 §29.5 是同一个方向：卡上不出现任何来自内容或宿主的自由文本，连"状态"这一格也只放这张固定表里的四个词。

**排序写死，不是桥可配的旋钮。**

行的顺序就是卡面上的顺序，且由本节定死：

1. 先 `waitingForAnswer`，按**提问到达顺序**（宿主自己的顺序，§11）；
2. 再 `running`，按 `updatedAt` **倒序**，同值按会话 id **升序**做 tiebreak（与手机侧 `Roster.ordered` 的 `recent` 同一口径）；
3. 取前 **3** 项，**尾部丢弃**。

- 上限 3 项：第 4 项起按顺序丢弃，不换行、不分页、不报错——一张卡面排不下第 4 行，写不下的事实不如不写。
- §29.3 的 `relevance-score` 仍然是**整张卡**在锁屏上的位置，不是行内位置：一张卡是一个整体，它不会半张排在前面。

**键常在、可能是空数组。** 桥**始终带** `rows` 键（可以是 `[]`）；§30.5 的"缺席与空数组合义相同"是给客户端留的容错，不是桥可以不写它的许可。`[]` 有一个确定的成因：**宿主从未给过标题的会话不产生行**——桥不替宿主编名字，客户端按 §30.3 第 2 条合成那一行。

**其余。** 每项只带上述三个键，多出来的键客户端忽略（§30.5 第一档）。`content-state` 的其余六个键**一个都不删**：`phase` / `statusLine` 仍然是"这张卡自己说的那一句"，`asOf`、`runningCount`、`questionHeader`、`optionLabels` 的语义、缺省规则与宽容解码（§29.6）全部照旧。**去重判据含 `rows`**：§29.4 的"相同不重发"比较除 `asOf` 外的全部键，行换了、行里状态换了，都是说法变了。

### 30.3 三条语义

1. **`rows` 是"这一张卡里要排的几个会话"，不是账本。** 沿用 [§29.1](./protocol-v1.md#291-一条原则实况卡推送也不是状态)：它只说明"某一个时刻，桥看见的是这样"。桥发出去即忘，客户端不因为收到它写任何本地存储、不留"上一张卡的 rows"、不拿它改名册或提问列表。卡是玻璃，画完就完了。
2. **`rows` 缺省或为空时，客户端按 §29.3 既有单会话字段合成一行。** 这就是向后兼容的形状：老桥不送 `rows`，新客户端用 `name = 这张卡所属会话的显示名`、`status = content-state.statusLine`、`phase = content-state.phase` 合成**一行**，卡面仍然读得出"一张卡 + 至少那一行"。反过来，`rows` 非空时**以 `rows` 为准**，不把单会话字段再混进去——两套"这一张卡说的是哪几个会话"会打架。
3. **`rows` 只带名字、状态行与 phase。** [§29.5](./protocol-v1.md#295-隐私) **逐字不变**：仍然**不允许**用户消息、助手回答、思考过程、工具入参与输出、文件名或路径、命令与代码片段，也没有问题正文。`name` 是宿主自己给会话的标题，不是任何内容的摘要；`status` 是客户端那份固定短语表里的一句，不是任何内容的截断；`phase` 是四个枚举值之一。一行比一整条 `content-state` 更小，能塞进去的东西只会更少，不会更多。

### 30.4 客户端怎么读（宽容解码）

- **缺 `rows`、`rows` 为空、或 `rows` 根本不是数组** → 合成一行（§30.3 第 2 条），卡照常画。
- **某一行缺键、或 `phase` 是本节没有的值** → 丢**那一行**，不丢整张卡：一张卡为了一行读不出来的字而整张消失，正是 §29.6 不让做的事。
- **超过 3 项** → 只读前 3 项，其余按顺序丢弃。
- **`status` 不在四个英文词里**（含空串） → 不照抄，按该行的 `phase` 换成表里那一句再画（§30.2）：桥违约的代价是客户端替它说出本来也成立的那一句，不是把中文画到锁屏上。
- **行里出现终态 `phase`**（`failed` / `ended`） → 照 §29.3 的枚举解出来、照画；那不是错误，只是桥不该产生它（§30.2）。
- **卡被系统标旧（`stale-date` 已过）** → 行只保留 `name`，状态清空。一张旧卡不许再声称任何事，这一条与 §29.7 的 "As of …" 是同一条纪律：旧卡上剩下的只是"这几个会话存在过"。
- **客户端不从名册自己造行。** `rows` 的权威是桥，客户端只在缺省时合成那一行。否则"这一张卡说的是哪几个会话"会在桥和客户端各有一套，同一条锁屏上的玻璃会说出两套事实。
- **卡上那一份问题块贴在第一条 `waitingForAnswer` 行下面。** `questionHeader` / `optionLabels` 是整卡的键（§29.3），不是行的；渲染时它们跟着**第一条** waiting 行走（行内紧贴、行间才松开），有第二条 waiting 行时就只写它的状态——一个问题只有一份，复制会把一行的事说成两个问题。这是客户端渲染规则，不改任何 wire 字段。

### 30.5 兼容性

照 §29.6 的三档写法：

- **新桥 + 老客户端**：老客户端的 `SessionActivityState` 没有 `rows` 这个字段，`Codable` 忽略未知键，卡照常解、只画它原来那一套。桥可以照发 `rows`（老客户端看不见），也可以不发。
- **老桥 + 新客户端**：没有任何 `rows`，客户端合成一行，卡面读作"一张卡 + 那一行"，与本轮之前逐字一致。这一档不需要客户端做任何判断——它**无法**区分"这座桥是老桥"与"这座桥这次没送 `rows`"，所以不得据此降级、关掉或隐藏卡片。
- **新桥但未配置 APNs**：与"新桥 + 新客户端"在线上一致，只是卡不会更新；`rows` 随整条 `content-state` 一起不出现，客户端走合成行，卡靠 `stale-date` 自己变旧。

### 30.6 本次**未**做

- **不做行级点击、不做行级按钮。** 卡仍然只有整张一个点击面（§29.8），一行不是控件；行里也没有 `url`。
- **不定义行内排序。** 桥给顺序，客户端照排。要有优先级，得先在桥侧有一个可以解释的优先级。
- **不新增 `waitingCount` 一类的聚合键。** 卡面头部那句计数（`3 running · 1 waiting`）由客户端从既有键与 `rows` 的 `phase` 算出来，不新增 wire 事实：一个数字如果能从既有键算出来，就不该再占一个键的兼容预算。
- **不改 §29 的任何一句。** 本节是追加；`content-state` 的六个旧键、`aps` 的七个键、APNs 头、发送时机、去重与限流，全部按 §29 原文执行。

---

## 31. 用量卡片扩展（2026-10-23，独立变更）

状态：**追加**。不改 §1–§30 的任何信封字段、方法名、主题名、错误码与既有能力名：**追加**一个能力名 `usage.v1` 与两个只读方法 `usage.session` / `usage.balance`，不新增主题。客户端自己的 `minor` 仍为 **1**；桥侧回复 `minor` 是否抬升由桥卡决定，本节不改客户端这个数字。不声明 `usage.v1` 的客户端行为与之前逐字一致；不公告它的宿主不会被本客户端多发一帧。

边界是一句话：**本节定的是一张卡片能问到的两件事——这一回合的窗口有多大、这条路由背后的 DeepSeek 余额还有多少——不是第三条状态通道。** 卡片上的多数数字来自客户端已经持有的读数（§10.1 的 `usage` 块），只有窗口大小与余额来自宿主。

### 31.1 能力名与两处声明

| 项 | 约定 |
|---|---|
| 能力名 | `usage.v1` |
| 声明处 | `hello.cap`（客户端）与 `hello.r.capabilities`（宿主），与既有 `CAP_*` 同一处、同一数组 |
| 顺序 | 两端都**追加在既有能力之后**，`protocol.ts` 既有顺序不动：任何既有名字的位置不移动 |
| 客户端 `minor` | 不变，仍为 `1` |
| 新主题 | 无 |

两条事实照旧不是一条：

- **客户端必须声明它。** 桥只对在 `hello.cap` 里写了这个名字的连接开放这两个方法，其余连接回 `unknown-method`。
- **宿主必须公告它。** `hello.r.capabilities` 里没有这个名字时，本客户端**一帧都不发**：卡片照开，只画它自己有读数的两块（§31.4）。

### 31.2 方法 A：`usage.session`

请求 `{ sessionId: string }`——payload 就是请求本身，不套盒（与 §17/§21 的写法同一条）。

应答 `r = { contextWindow?: number, composition?: { system: number, tools: number, messages: number, estimated: true } }`。

| 键 | 来源 |
|---|---|
| `contextWindow` | 该会话**最近一条** `request/context` 事件的 `RequestContext.contextWindow`；宿主没广播过就不出现这个键 |
| `composition` | 桥估算：最近一次 `request/header` 的 tools schema 原文、system 消息文本、消息文本，按 **UTF-8 字符数 ÷ 4** 折算并**各自取整**，必须带 `estimated: true`，永不冒充宿主读数 |

- **会话不存在** → 回既有的 `unknown-session`。
- **会话存在但两项都取不到** → 回 `{}`，**不得编 0**。
- 两个键各自缺席都合法：没有窗口不等于没有组成，反之亦然。

### 31.3 方法 B：`usage.balance`

请求 `{ provider: string }`。应答二选一：

- `{ provider, currency, total, toppedUp, granted, updatedAt }`：金额都是**数字（元）**，`currency` 取 `balance_infos[0].currency`。
- `{ provider, unsupported: "no-credential" | "not-deepseek-route" | "probe-failed", reason?: string }`。

| `unsupported` 码 | 何时 |
|---|---|
| `no-credential` | 宿主沿既有路径解析不到该 provider 的凭据 |
| `not-deepseek-route` | 该路由**按 origin 判定**不指向 `api.deepseek.com` |
| `probe-failed` | 上游 401、超时、或应答形状不符 |

- **凭据解析沿用宿主既有路径**：pi-ai 凭据记录 → profile 的 `apiKeyEnv` → `DEEPSEEK_API_KEY`（参照 dsh-usage 的 `resolveCredential` 与 deepseek adapter）。本节不新增凭据来源。
- **必须按 origin 判定**：只有该路由确实指向 `api.deepseek.com` 才查官方余额，否则回 `not-deepseek-route`。串号事故的代价是一条被错误归属的账单读数。
- **宿主侧缓存**：同 provider + 凭据 60 秒内最多一次上游请求，并发合并；401 / 超时 / 形状不符一律回 `probe-failed`，**不把旧值当新值发**。

### 31.4 客户端怎么画

三块，从上到下：

1. **Context**：大字是已用 tokens（`session.delta` 的 `usage` 折叠出的 `contextTokens`）；**有** `contextWindow` 才画百分比与进度条，**没有**就只画 tokens，省掉百分比与进度条。
2. **This conversation**：Input（累计提示侧）/ Output（累计输出侧）/ Cache hit（`cacheShare`）三列，加一行 `N turns · input includes cache hits`。Output 是客户端侧新加的一次求和：既有客户端只累加提示侧。
3. **DeepSeek balance**：`total` 大字，下面 topped-up 与 granted 分列；右上 `Top up` 打开 DeepSeek 平台充值页；底部一行 `Low balance reminder` 阈值选择，**本机存、默认 ¥5**，低于阈值时余额数字用警示色。

- **provider 取 `session.models` 的当前路由 id**（§10.4），不新增键、不由客户端猜。
- **缺数据一律不画**：`composition` 缺 `estimated: true` 时整块不认（缺这个标志的算术不是桥的读数）；余额回 `unsupported` 或取不到时第三块**整块不画**，不留空壳。
- **老宿主（不公告 `usage.v1`）**：卡片照开，只画第 1 块的 tokens 与第 2 块，第 3 块不出现，也不显示"不支持"一类的噪声。

### 31.5 兼容三档

- **新桥 + 新端**：两端各自声明与公告，卡片三块齐全。
- **老桥 + 新端**：宿主不公告 → 客户端不发这两帧，卡片只画它自己有读数的两块；这一档不出现任何错误或说明文字——能力缺席是关于那台 Mac 的事实，不是一次失败。
- **新桥 + 老端**：老客户端忽略未知能力名（`hello.cap` 里没有它），也不调这两个方法；桥对未声明该能力的连接回 `unknown-method`，与今天逐字一致。

### 31.6 本次**未**做

- **不做余额推送与轮询**：卡片每打开一次读一次，宿主侧 60 秒缓存是唯一的节流；没有 `usage.changed` 一类的主题。
- **不做 `usage.history`**：没有余额或窗口的历史读写。
- **阈值不上 wire**：`Low balance reminder` 是本机设置。
- **不做 tok/s**：线路上的 `usage` 仍不带时间戳，卡片不补手机自己的秒表。
- **币种只画 `CNY` / `USD` 的符号**，其余按 ISO 码原样打印，不发明符号。
- **桥侧实现属另一张卡**：凭据解析、origin 判定与 60 秒缓存由桥卡落地；本轮客户端按本节写死，不做探测式降级。

---

## 32. 离线代认领：认领、通知并立即让位（2026-10-23，2026-11-07 修订）

状态：**追加（2026-11-07 修订退役离线窗口）**。不改 §1–§31 的任何信封字段、方法名、主题名、错误码与能力名：**不新增**方法、主题与能力名，`hello.r.minor` 停在 **18**（§30.1 的值），`proto` 仍为 `1`。本节定义手机不在线时提问通道的认领与通知行为：**没有任何已配对连接在线，但设备名册里有登记过推送令牌的设备时，桥照旧替那台设备认领这次提问，在没有可作答的浏览器客户端在线时发推送，同时立刻把同一道题交给宿主自己的应答链（§11.2「认领即让位，先答者胜」）。离线认领不再设任何窗口、不再有 TTL 常量与环境旋钮、也不再有「窗口到期释放」；认领活到「被答 / 宿主 deadline / 桥卸载」。** §3 的审批认领（手机离线仍不认领，见 §38）、§11.2 的 `question.answer` 形状、§24.2 的 `question.list` 形状、§28.4 的载荷键、§29 的实况卡时机**一个字都不动**。

### 32.1 触发条件与认领寿命

一道提问到达桥的认领点（§11.1 的 `question.request`）时，按顺序判：

| 判定 | 结果 |
|---|---|
| 至少一个**已配对**连接在线，且其中有人声明 `questions.v1` | 照 §11.1 认领，**立即启动宿主自己的应答链**（`claim.startHostChain()`），并向已声明连接投递首帧；投递数为 0 时按 §11.3 立刻撤回；若宿主没有可作答的浏览器客户端在线（`typertGateway.hasLiveClient()` 为假），发一条 `st:"question"` 推送 |
| 至少一个**已配对**连接在线，但无人声明 `questions.v1` | 照 §11.3 立刻撤回并 `next()` |
| **没有任何已配对连接在线**，且设备表里存在"仍在册 + 登记过推送令牌"的设备 | **认领（open claim）**，**立即把同一道题交给宿主自己的应答链**（`claim.startHostChain()`），并在宿主没有可作答的浏览器客户端在线（`typertGateway.hasLiveClient()` 为假）时立刻发一条 `st:"question"` 的推送（§32.2） |
| **没有任何已配对连接在线**，且不存在这样的设备 | 把提问直接交还宿主：`next()` |

- **"最近配对过"就是"仍在册"**：§9 的名册是文件，删行即撤销设备，登记随行一起消失（§28.3）。本节不发明第二种"最近"口径——不按最后一次连接时间排序、不设活跃度阈值、不记"上次在线于"。桥只需要回答一句话：**有没有一台设备既在册、又登记过令牌**；有就够格被代认领，没有就照旧交还宿主。
- **登记过令牌是硬条件**：没有令牌的设备收不到通知，因此"一台登记过令牌的设备都没有"一律走第四行。
- **认领即让位，无独立窗口**：离线认领成立的那一刻，桥立即调用 `claim.startHostChain()` 把同一道题交给宿主自己的应答链（浏览器 GUI 的那张卡）。两端同时持有卡片，先答者胜（§11.2）：
  - **宿主链先答** → 桥向已声明 `questions.v1` 的连接广播 `question.request` 且 `state: "settled"`，释放认领，`question.list` 与重放立刻不再列出它；
  - **手机先答** → 桥把手机的答案返回宿主，宿主链之后到达的结算被忽略，不二次结算、不二次广播；
  - **宿主链 `reject` 不是判决** → 认领保留，手机仍可作答。
- **认领寿命**：离线认领没有独立计时器、没有 TTL 常量、也没有环境旋钮；它活到**被任一端作答、宿主自己的 deadline 到点（或 abort）、或桥卸载（`dispose()`）**。手机随后连上并声明 `questions.v1` 时，通过握手重放（§11.1/§11.5）与 `question.list`（§24）拿到仍在等待的认领。
- 认领在**进程内**：沿用 §11.2 的 open 认领，不落盘、不新增持久状态；桥卸载即释放（与 §11.5 同一口径）。
- **一个提问批次是一次认领**：`questions` 数组里有几道题都在同一个 `callId` 下，不按题拆成多次认领，也不发多条通知。

### 32.2 推送：投递数为 0 也发，受浏览器面板门控

状态：补齐 §28.5 提问那一行（`st:"question"`）在离线认领下的触发条件。

- **允许在投递数为 0 时发**：离线认领没有在线 WebSocket 连接可投递，`delivered === 0` 是这条路径的常态，推送就是它的送达。
- **门控（2026-11-07 修订）**：与在线路径一致，只在**「没有可作答的浏览器客户端」**（宿主 `typertGateway.hasLiveClient()` 为假，§28.5）时发送；有浏览器面板在线时一帧都不发。
- **时机**：认领成立后立即发送，不等任何连接。
- **限流照旧**（§28.5）：同一 `(sessionId, st)` 在 30 秒窗口内至多一条；同一会话两次通知之间至少 10 秒；整个桥每分钟至多 30 条。超出的**丢弃**，不排队、不补发。题目仍在桥手里，用户回来后 `question.list`（§24）照样读得到它——这正是 §28.1 第一条"通知不是状态"在这条路径上兑现的地方。
- **载荷照 §28.4**：只有 `aps.alert`（会话名 + 固定文案"有待回答的问题"）与 `aps.sound:"default"`，加 `w`/`s`/`st`/`url` 四个键。没有问题正文、没有选项文案、没有任何摘要字段。
- **不发静默推送**：不出现 `aps.content-available`，不用 `apns-push-type: background`，不指望 App 在后台被唤醒去连一次。
- **发给谁**：照 §28.5 末段——只发给设备表里登记过令牌且仍在册的设备，一台收到、另一台没有都合法。触发条件（§32.1 第三行）只保证"至少有一台"，不从中挑一台。

### 32.3 阻塞式提问与 timed ask

- **阻塞式提问零额外等待**：阻塞式提问（工具 schema 不声明 `timeout`）没有宿主 `callId`（由桥铸造，§11.1），也不带 `expiresAt`。因为离线认领成立当拍就让位给宿主自己的应答链，桌面浏览器面板从第 0 秒起就持有同一张提问卡；用户在桌面作答会立即通过宿主链结算认领，agent 不会因为手机登记过推送令牌或处于离线状态而多等。
- **timed ask 保持宿主自己的 deadline**：它的 `expiresAt` 是宿主自己的绝对 deadline（§11.1），宿主前台等待到期后照旧转成 `continued`，作答仍走 §11.2，重放按认领自己的 `state` 发（§11.5）。桥**不**伪造、不覆盖、不延长 `expiresAt`；阻塞式提问仍然永不携带这个字段。

### 32.4 失败模式：全令牌被拒即放弃认领

离线认领在「被答 / 宿主 deadline / 桥卸载」之外，只有一条通道级放弃路径，汇到同一个**单一且幂等**的释放入口（`withdraw([callId])` / `withdrawAll()`）：

| 路径 | 触发 | 桥做什么 |
|---|---|---|
| **推送登记全部失效** | APNs 回 `410` / `Unregistered` / `BadDeviceToken` | 清空该设备的推送令牌（等价于"从未登记"；§28.3 的幂等重登记是唯一的重新登记入口）；若此后**没有任何在册设备还持有令牌**，立即放弃（`withdraw`）该条离线认领 |
| **桥卸载** | `dispose()` | 释放全部认领、清全部定时器（§11.5 同一句） |

- **宿主链只被启动一次**：每个认领对象上的 `startNext` 是记忆化的——认领成立时已启动一次，后续因全令牌被拒或桥卸载而调用 `withdraw` 时直接复用同一个宿主链 promise，绝不打开第二张桌面卡、也不二次结算。
- **不再发第二条通知**：放弃认领或由宿主链结算都不产生第二条推送。§28.4 的 `st` 码表仍是 `turn-end` / `turn-error` / `question` / `approval` 四个值；"它已经从手机侧退场"靠在线 `state: "settled"` 帧或重连后读 `question.list`（§24）发现。
- **"失败即吞"的一个例外**：§28.5 说 APNs 的 401/5xx/超时一律记一行日志后丢弃，这条不变——410 既不重试、也不影响任何既有帧的收发。但它同时**是一个事实**（这枚令牌已永久失效），所以它额外触发清令牌；当名册上最后一个已登记令牌也被 APNs 拒绝时，没有任何手机还能得知这道题存在，桥随即放弃认领。
- **不补发**：桥重启后不记得任何旧认领，也不会为它补一条通知。认领是进程内状态，这一点在 §32.1 已经写死。

### 32.5 客户端兼容：不新增能力名，minor 不动

**判断：不新增能力名，`hello.r.minor` 不因本节改变。** 判据只有一条——**客户端是否需要据此改变行为**。

- 客户端要收的帧一个都没变：`question.request` 仍是 §11.1 那一帧，作答仍是 §11.2 那一个方法，读仍是 §24.2 那一个只读方法。
- 客户端要做的动作一个都没变：它本来就在每条新 socket 上读一次 `question.list`（§24.3）、在 `whale://` 落地时再读一次（§24.6），也本来就在 `hello.cap` 里声明 `questions.v1` 收重放（§11.5）。离线认领的收益全部落在这几个**已有的**动作上：桥终于有东西可被读到。
- 能力名存在的理由是"看到这个名字就换一条代码路径"（§13.1、§21.6、§23.6 同一判据）。这里没有第二条路径可换：客户端代码逐行相同。

三档：

| 组合 | 行为 |
|---|---|
| **老客户端 + 新桥** | 线上逐字节不变。声明 `questions.v1` 的老客户端连上时，若认领仍未结算，照样由 §11.5 的重放把卡送到；不声明 `questions.v1` 的老客户端收不到提问帧，而宿主应答链从认领起就已在线可答。 |
| **新客户端 + 老桥** | 逐字节等于老桥既有行为：老桥没有离线认领，`pairedClients === 0` 时直接 `next()`，那条 `st:"question"` 通知不会发出。客户端不需要任何探测式降级——读不到卡就是"没有卡"。 |
| **新客户端 + 新桥** | 不需要任何新帧：认领仍未结算时连上 → §11.1 的重放交付，或 §24.6 在深链落地时读 `question.list` 采用；若在连上之前已被宿主链先答 → `question.list` 里没有它，客户端不显示它。 |

### 32.6 本次**未**做与已知限制

- **不改 §3 的离线审批认领**：手机不在线时桥仍不认领审批（§3、§38）。该独立决策已由 §38 结案：结论是**不做**，两分钟与"沉默不等于同意"不动；判据、被否备选与代价见 §38.1、§38.3、§38.7。
- **不改 §11.2 的 `question.answer`**：应答体、错误码、open 与 continued 两条落地路径一个字不动。
- **不做静默推送与后台保活**：不发 `content-available`，不申请后台任务把 socket 拽回来，不轮询。
- **不改 §29 的实况卡时机**：`noteQuestion` 仍只在"确实把首帧交给连接"之后调用；离线认领只发通知，不点亮锁屏上的 `waitingForAnswer`。
- **不落盘认领**：进程内状态，桥重启后没有"补投一次通知"。
- **真机往返已测（2026-10-26）**：手机锁屏离线 → 桥代认领并立即推送 → 锁屏收到通知 → 点开作答 → 答案回到发起会话，一次成功。
- 早期单边离线认领的取舍见[2026-10-23 决策记录](../.agents/notes/implemented/architecture/2026-10-23-offline-question-claim.md)；2026-11-07 改为「认领即让位、先答者胜」并退役离线窗口的取舍与被否备选见[2026-11-07 决策记录](../.agents/notes/implemented/architecture/2026-11-07-claim-yields-first-answer-wins.md)。

---

## 33. 用量趋势扩展（2026-10-26，独立变更）

状态：**追加**。不改 §1–§32 的任何信封字段、方法名、主题名、错误码与既有能力名：**追加**一个能力名 `usage.stats.v1`、一个只读方法 `usage.stats`，以及 `usage.session` 应答里的一个可选键 `modelContextWindow`。不新增主题。客户端自己的 `minor` 仍为 **1**；桥侧回复 `minor` 是否抬升由桥卡决定，本节不改客户端这个数字。不声明 `usage.stats.v1` 的客户端行为与之前逐字一致；不公告它的宿主不会被本客户端多发一帧。

边界是一句话：**本节定的是"这台 Mac 自己记的账"——今天、本月、每天五个桶，加一条它实际观测到的花费——外加 `usage.session` 的一把兜底尺子（模型声明的窗口）。** 它不是第三条推送通道，也不把余额搬到手机上。

### 33.1 能力名与两处声明

| 项 | 约定 |
|---|---|
| 能力名 | `usage.stats.v1` |
| 与 §31 的关系 | **平级、独立声明**：不复用 `usage.v1`，也不合并两个方法族 |
| 宿主声明处 | `hello.r.capabilities`；拼进 `protocol.ts` 的 `SERVED_CAPABILITIES` 时按既有顺序**追加在 `CAP_USAGE` 之后** |
| 客户端声明处 | `hello.cap` 里同样**追加在 `usage.v1` 之后**；任何既有名字的位置不移动 |
| 客户端 `minor` | 不变，仍为 `1` |
| 新主题 | 无 |

两条事实照旧不是一条：

- **客户端必须声明它。** 桥只对在 `hello.cap` 里写了这个名字的连接开放 `usage.stats`，其余连接回 `unknown-method`。
- **宿主必须公告它。** `hello.r.capabilities` 里没有这个名字时，本客户端**一帧都不发**，第四块不出现（§33.4）。

为什么单开一个名字而不复用 `usage.v1`：两半**独立失败**。一个宿主可以照样广播窗口、照样读到余额，而它根本没挂 `dsh-usage` 插件，于是没有任何台账可给——那正是 `no-usage-plugin` 要回答的事实（§33.2）。把两者塞进一个名字，等于让"没有插件"看起来像"整张卡片坏了"。

### 33.2 方法：`usage.stats`

请求 `{ days?: number }`——payload 就是请求本身，不套盒（与 §17/§21/§31.2 同一条）。

- `days` 省略按 **14**，上限 **60**（超出按 60 收，低于 1 按 1 收）。
- 只读、幂等、与具体会话无关：**它描述的是这台 Mac，不是某个会话**。因此请求里没有 `sessionId`，也没有"这条会话花了多少"这一档。

成功应答 `r = { updatedAt: number, today: Buckets, month: Buckets, days: DayBucket[], observedSpend?: { cny: number, since: number } }`：

| 键 | 约定 |
|---|---|
| `updatedAt` | 宿主聚合出这份台账的时刻（毫秒）。客户端**不画**它（§31.3 同一条：卡片上没有时钟的位置），也不把它当作形状的硬要求 |
| `today` | 宿主本地时区"今天"的五个桶 |
| `month` | 同一时区"本月"的五个桶 |
| `days` | 按日期**升序**的台账，最多 `days` 条；每条形如 `{ day: "YYYY-MM-DD" } & Buckets` |
| `observedSpend` | **只在宿主确有观测花费时出现**；`cny` 是元，`since` 是观测起点（毫秒时间戳，与 §31.3 的 `updatedAt` 同单位；客户端对秒级时间戳也按秒读） |

`Buckets = { input, output, cacheRead, cacheWrite, reasoning }`：

- **五个桶恒在**，未使用的桶是**真实的 0**，不是缺字段。客户端把每个 0 照原样印出来（"本月没有 cache write"和"宿主没说"是两件事）。
- 任一派生数字（天总量、月总量）都由宿主给出或由客户端求和；客户端**不补 0、不猜值**。
- 一条台账里有一行读不出来（缺桶、缺 `day`、负数），客户端**整份不认**，而不是把那天从图里悄悄去掉：图下方那行 `Last N days` 数的是宿主给的条目，少一天就是一张说了谎的图。

不可用应答 `r = { unsupported: 'no-usage-plugin' | 'probe-failed', reason?: string }`：

| `unsupported` 码 | 何时 | 客户端的读法 |
|---|---|---|
| `no-usage-plugin` | 宿主没挂 `dsh-usage`，没有聚合来源 | **不是错误**，是关于那台 Mac 的事实；第四块不画 |
| `probe-failed` | 路由取不到、应答形状不符、或超时，`reason` 带一句短原因 | 第四块不画；原因只进日志 |

- **永不编 0，永不拿旧值冒充新值。** 缓存过期后取不到就回 `probe-failed`，绝不把上一次的台账当这一次发。
- **宿主侧缓存 30 秒**（同一份聚合数据），并发合并成一次：卡片连开两次不会打两次上游。

### 33.3 `usage.session` 的追加键 `modelContextWindow`

`usage.session` 的应答多一个**可选**键（additive，既有键与既有语义一个字不改）：

| 键 | 来源 | 何时出现 |
|---|---|---|
| `modelContextWindow` | 该会话**当前路由**的模型目录：对路由 `baseURL` 取 `GET {baseURL}/models`（OpenAI 兼容），按模型 id 匹配后读 `context_length` / `context_window` / `max_input_tokens` 中**第一个可用值** | **只在宿主没有广播过 `request/context` 窗口时**才出现；缓存 10 分钟；取不到就不出现该键 |

**语义铁律：两个窗口不是一件事，客户端必须能区分。**

- `contextWindow` 恒为宿主**实测**——它是这条会话最近一条 `request/context` 的读数。
- `modelContextWindow` 恒为模型**声明**——它是模型目录里写的窗口上限，跟这条会话实际用了多少无关。
- 两者**不得混用**：客户端不得用声明值去覆盖或补一个实测值（§33.4 的标注就是这条规则的上屏形态）。

### 33.4 客户端怎么画

**第四块 `Usage trend`**，画在 §31.4 的三块之后：

1. `Today` 行与 `Month` 行：五个桶按可读短格式列出（`Input` / `Output` / `Cache read` / `Cache write` / `Reasoning`），**值为 0 的桶照常显示 0**。
2. 按天趋势：`days` 是升序台账，画**每天一根**极简条形（高度按台账里最大的那天归一），**不画坐标轴、不画数值标签**，只在下方一行写 `Last N days`——`N` 是宿主给的条目数，不是客户端请求的天数。
3. `observedSpend` 存在时加一行 `Observed spend ¥x · since <日期>`；**不存在就不画这一行**（"没观测到"不写成 ¥0.00）。
4. 宿主回 `unsupported`（`no-usage-plugin` / `probe-failed`）、没公告能力、或这一读失败时，**整块不画**：不留空壳、不显示"不支持"一类的噪声。

**Context 块的窗口兜底**（§33.3 的上屏形态）：

| 宿主给了 | 客户端画 |
|---|---|
| `contextWindow`（实测） | 照旧：`x% of 128.0k`，带百分比与进度条；有 `modelContextWindow` 也不看它 |
| 只有 `modelContextWindow`（声明） | 照样画百分比与进度条，但标注成 `x% of 1.0M (model)`——一眼看出这是模型声明的窗口 |
| 两个都没有 | 只画 tokens，没有百分比、没有进度条（§31.4 的原样） |

### 33.5 兼容三档

| 组合 | 行为 |
|---|---|
| **新桥 + 新端** | 两端各自声明与公告，第四块与窗口兜底齐全 |
| **老桥 + 新端** | 宿主不公告 `usage.stats.v1` → 客户端不发 `usage.stats`，第四块不出现；`usage.session` 里没有 `modelContextWindow` → Context 块退到 §31.4 的"只画 tokens"或宿主实测那一档。**这一档不出现任何错误或说明文字**——能力缺席是关于那台 Mac 的事实 |
| **新桥 + 老端** | 老客户端忽略未知能力名（`hello.cap` 里没有它），也不调 `usage.stats`；`usage.session` 多一个可选键，老客户端不认识就丢掉——两者都逐字等于今天 |

### 33.6 本次**未**做

- **不做推送与轮询**：卡片每打开一次读一次，宿主侧 30 秒缓存是唯一的节流；没有 `usage.changed` 一类的主题。
- **不做会话级台账**：`usage.stats` 描述这台 Mac，不描述某条会话；"这条会话这周花了多少"是另一个问题，需要另一条线。
- **不做按模型拆分的台账**：只读当前路由声明的窗口，不列模型目录、不记每条路由各自的账。
- **不画坐标轴、数值标签与堆叠分解**：条形只表示当天总量，五桶的分解在 Today/Month 两行里读。
- **不把 `observedSpend` 折算成余额或预算**：那是 §31.3 的余额，两种钱不混——一条是宿主观测到的花费，一条是上游账户里还剩多少。
- **不抬 `minor`、不新增主题、不改 §31 的任何既有键**。
- **桥侧实现属另一张卡**：`dsh-usage` 聚合、30 秒缓存、`/models` 探测与 10 分钟缓存由宿主卡落地；本轮客户端按本节写死，不做探测式降级。

---

## 34. 回合结束通知等会话安静后再发（2026-10-26，独立变更）

状态：**追加**。不改 §1–§33 的任何信封字段、方法名、主题名、错误码与既有能力名：**不新增**方法、主题与能力名，`hello.r.minor` 停在 **18**（§30.1 的值），`proto` 仍为 `1`；客户端一行不改。本节改的是**两处既有判定的触发点**，取代关系写在 §34.1，历史正文一个字不动：§28.5 表里"该会话的回合结束"那一行，与 §29.3 表里"回合结束"那一行的时机。§28.4 的载荷键、§28.6 的客户端规则、§29.3 的 `aps` 键与另外三条时机、§29.5 的隐私、§32 的离线代认领**一个字都不动**。

边界是一句话：**一条"回合结束"通知说的是这个会话从此安静了，不是宿主刚发出一个 `turn-end`。** 本节只改"什么时候发"这一件事，一个字都不加：没有新的通知种类、没有新的状态、没有新的帧。

### 34.1 取代的是哪两行

状态：取代 §28.5 表里"该会话的回合结束"那一行的**触发点**，与 §29.3 表里"回合结束"那一行的**时机**；两处历史正文一个字不动。**其余各条一个字都不改**：§28.5 的提问与审批两行（`st:"question"` / `st:"approval"`）仍即时发；§28.5 的去重与限流三个数字仍是 30 秒 / 10 秒 / 每分钟 30 条（§34.6 只改记账时刻）；§29.3 的另外三条时机不变。

- 动机是一句已经在别处写死的判定：客户端的"这个会话在不在忙"只有一个答案（[SessionRun.swift](../ios/Sources/RemoteKit/SessionRun.swift) 第 13–27 行的四类证据），而"回合结束"只是第一类证据的一半——宿主对该会话**自己的 agent** 报 `agentRunning=false`，不等于这个会话手上没有活：它可能刚起了一个子代理，也可能还攥着几个后台 job。旧触发点恰好落在"自己的回合规整了、下面还有工作在跑"这个缝上。
- 代价写在这里而不是埋在实现里：**通知会晚到，而且没有上限**（§34.4）；"结束之后立刻又开新回合"的那一次**一条都不发**（§34.5）。

### 34.2 待发：先登记，等安静

`turn-end`（或 `turn-error`）增量到达桥时不再立即发通知，先记成**一条待发**：

| 字段 | 内容 |
|---|---|
| 会话 | 这条增量所属的 `sessionId` |
| 事件 | `turn-end` 或 `turn-error`：照 §28.5 原表判，宿主给的 `reason` 是正常结束（`completed`）取前者，其它（`error` / `interrupted` 一类）取后者 |
| 登记时刻 | 记下这条的时刻；§34.4 的报告点从它算起。后来的 `turn-end` 换说法时**不**重置它 |

- **一次登记一条待发：后来的只换说法，不换报告点。** 同一会话在等待期间又到一个 `turn-end` 时，事件与 `reason` 换成新的（§29 的 ended / failed 按最后那一回合判），**首次登记的 `registeredAt` 原样保留**。理由写在实装上：一个不断结束回合的会话不能因此无限推迟自己那行日志——每次覆盖都重算报告点的话，只要它一直在"结束—再开"，这条通知就永远发不出去；报告点从登记时刻起算，不是一个回合续一次的东西。
- **待发不是状态。** 它不改任何既有帧的内容、顺序或是否发送（§28.1 第一条仍是本节的地基）；桥发完即忘，也不为它新增一个主题去通告自己。
- **只在会发的路径上登记。** 桥没有配置 APNs 时根本不登记，见 §34.8。
- **子代理会话的回合结束不登记。** 宿主自己派生的子会话（名册行 `origin` 为 `subagent`）结束回合时，除非这台手机自己用 `session.prompt` 对它发过话，这条 `turn-end` 在第一次应答就被丢掉：没人问过它的回合，也就没人在等它的结果。

### 34.3 "安静"的三条，与它们的事实来源

一个会话"安静"＝下面三条**同时**成立——判据是族而不是一个会话：族根加任意深度后代。三条全部以**宿主答复**为准，不用客户端本地状态、也不猜：

| 判据 | 内容 |
|---|---|
| a 血缘 | **这一族全静**：从族根（沿会话列表的 parent 链爬到顶的那个会话）起，到它**任意深度**的后代（子代理的子代理也算），宿主对每一个会话自己的 agent 都报 `running=false`；任一个还在 running 就不算安静 |
| b 任务 | 没有任何活跃 job 归属**族里任何一个会话**（族根或任意深度后代）；归属看宿主的 `ownerSessionId`，`status` 为 `stopping` 也算活跃，只有真正结束的状态才算结束 |
| c 回合 | 该会话此刻没有新回合在跑，判据见 §34.5 |

- **事实与客户端同源。** a 与 b 就是 [SessionRun.swift](../ios/Sources/RemoteKit/SessionRun.swift) 第 13–27 行四类证据里**宿主可观测的三类**：宿主对会话自己的答复、名册上的子会话血缘、宿主 job 表按 owner 的归属（同一个文件写明：宿主没有给出 owner 的 job 属于无主，不摊到任何会话上）。第四类——"这条连接自己发起、还没看到结束的回合"——是客户端本地事实，桥没有也不许编一个，第三条用桥自己看得见的证据代替它（§34.5）。
- **b 的取反写法。** §14.3 已写明 `jobs[].status` 是宿主逐字给的值，今天取 `running` / `stopping` / `completed` / `killed` / `failed`，客户端不得穷举后拒绝未知值。判据因此取反：**不是** `completed` / `killed` / `failed` 的一律按活跃处理。宿主将来多一个中间态，宁可让它多等一次，也不要在它还在跑的时候说"结束了"。
- **无主 job 不参与判定。** 宿主没把 job 归到任何会话时（§14.3：省略即无主），它不进入这一条——一个真的在跑的公共 job 不该让每条会话都显得忙。
- **不新增线路形状。** 桥用既有的会话列表（`running` 标志与 parent 链）与既有的 job 视图（`owner` / `status`）回答这三个问题，不为此增一条方法、不增一个主题、不增一个能力名。
- **事实来源必须可注入。** 读这两份事实的入口是构造参数（与桥现有的可选依赖同一写法），测试里喂一份固定的会话列表与 job 表，生产里才读宿主。这不是风格要求：安静判定是本节唯一一处"发不发"的分支，不能被一个不可替换的全局挡住。

### 34.4 报告点、重查节奏，与"通知路径永远不阻塞帧"

- **等待没有上限。** 族一直不安静，这条通知就一直不发——一条永远不来的结束通知，比一条说着还在跑的结束通知代价小，这是本节唯一的取舍。环境变量 `DSH_REMOTE_BRIDGE_TURN_END_QUIET_MAX_MS` 的名字不变（部署已经在设它），但它现在移的是**报告点**：默认 600000 ms（10 分钟）从**登记时刻**算起，不因重查、不因客户端连上而延长；取值缺失、读不出或不是正数就回落默认值。报告点只决定那行仍在等待的日志何时写出，既不会让桥提前说安静，也不会把一条本就该发的通知扣下。
- **到点不兜底播报。** 报告点到点只写那行日志，不发送、不放弃判定、不改判据：一条说着还在跑的结束通知是这条通道要避免的错，一条不来的通知才是可接受的代价（§34.11）。
- **重查节奏**：等待期间由桥自己重查那两份宿主事实，**间隔不超过 60 秒**，用有界定时器（一次性、带清理），定时器必须 `unref()`，`dispose()` 时与 §11.5 / §32.2 的定时器一起清干净，不留悬空计时。具体间隔由实现定，本契约只定上界与"必须有界"。
- **任何上游调用都不得放进 delta 的广播路径。** 判定与发送都在独立的异步路径上：`session.delta` 的广播不 await 它、不等它，也不因它失败改变任何一帧（§28.5 末段与 §29.4 的同一条纪律）。这不是性能建议，是帧的纪律——一条被推送拖住的帧，代价是用户手里那个会话卡住。

### 34.5 等待期间又开新回合：丢弃

- **丢弃，不合并、不提前发。** 新回合结束有它自己的一条待发；把旧的那条发出去，等于在一个正在忙的会话上说"它安静了"。
- **证据只有一类：证明这个会话又在干活的增量。** 具体是 `text`、`reasoning`、`tool-call`、`tool-result` 四种（§2.4 的 kind），以及 `actor.kind` 为 `human` 的 `user-message`（§13.2 的来源分类：宿主 `source.kind` 为 `user` / `user-approval`）。桥手上出现其中任一条，这条待发就丢弃。
- **明确不算证据的三种**：`usage`、`subagent`，以及 `actor.kind` 不是 `human` 的 `user-message`。理由不是省事：这三条恰好都落在"该发"的时刻上。子代理落定的那条消息（宿主 `source.kind` 为 `subagent-settled`，按 §13.2 归成 `actor.kind:"agent"`）正好在子代理跑完时进入父会话，而那正是这个会话安静下来、该把待发通告出去的时刻——把它当成"新回合"，等于用最后一条好消息把这条通知掐掉。`usage` 是记账、`subagent` 是血缘，都不是"又开了一回合"。
- **名册上的 running 不作为证据。** 帧发出去之后名册的 `running` 标志可能还没清，按它判会把一条本该发出去的通知丢掉。会话列表只服务 §34.3 的三条判据（现在安不安静），不用来推翻一条已经安静下来的待发。
- **观察不到就不丢。** 桥不推断"大概又开始了"，看不见就不动——这与 §29.3 "桥只发它确实看见的东西"是同一条纪律：一条桥没看见的新回合，代价只是这条通知早了一点；那个回合结束时会有它自己的一条。
- **一帧只做一件事。** `turn-end` 那一帧只登记（或换说法，§34.2），证据帧只丢弃：两条判据不会在同一帧上互相抵消。
- **丢弃时记一行日志**（哪个会话、按哪一类证据丢的）。丢的只是这条待发，不是这个会话的通道：它下一次 `turn-end` 照常登记。

### 34.6 去重与限流：数字不变，记账时刻搬家

- 三个数字一个都不变（§28.5 原话）：同一 `(sessionId, st)` 在 30 秒窗口内至多发一条；同一会话两次通知之间至少 10 秒；整个桥每分钟至多 30 条。超出的**丢弃**，不排队、不补发。
- **占额度的时刻是真正发送的时刻，不是登记的时刻。** 登记发生在 `turn-end` 到达时，发送发生在族安静后；按登记时刻记账，一次长时间的安静就会把额度耗在还没发生的发送上，而十分钟后真正发出去时那条记录早已过期——那等于既没挡住重复，也没挡住刷屏。
- 被限流丢掉的那条不再重排：会话安静这件事，客户端连上后自己会读到（§28.6 第 2 条）。

### 34.7 实况卡走同一口径

§29 的实况卡用同一条判定，`noteTurnEnd` 不再在 `turn-end` 增量到达时立即发 `end`：

- **等安静后再发 `end`**，相位用**当时登记的那条待发的 `reason`** 决定：正常结束是 `ended`，其它是 `failed`（§29.3 原表的判据，一个字不改）。`reason` 随待发一起消失，不写进下一个回合的卡。
- §29.4 的去重与限流照旧（相同不重发、同一 `activityId` 5 秒、整桥每分钟 30 条），占额度的时刻同样移到真正发送时；通知与实况卡两份额度仍然各自独立计数（§29.4 末段的口径不变）。
- §29.3 的另外三条时机（出现待答提问、出现待确认的审批、说法或排序位置变了）**一个字不动**。
- 丢弃对实况卡同样适用：一次"结束又开新回合"的会话不发那张 `end`，卡按 `stale-date` 自己变旧（§29.3 末段）。

### 34.8 没有配置 APNs 时：逐字节不变

桥没有 APNs 凭据（实现里的推送开关为 `false`）时，本节整段不执行：**零定时器、零上游调用、零日志**，不登记任何待发，既有帧与今天逐字节相同。判据要读那份会话列表与 job 表——那也是一次上游调用，没有推送的桥一次都不发起。§28.2 与 §28.7 的"未配置 APNs 的桥照样公告能力、照样应答 `ok:true`"不受影响：公告是公告，发送是另一件事。

### 34.9 兼容：不新增能力名，minor 停在 18

**判断：不新增方法、主题与能力名，`hello.r.minor` 停在 18。** 判据与 §32.6 是同一条——**客户端是否需要据此改变行为**。

- 客户端要收的帧一个都没变：还是 §28.4 那一份载荷，`st` 码表仍是 `turn-end` / `turn-error` / `question` / `approval` 四个值，**不新增第五个**（§32.5 同一句）；实况卡仍是 §29.3 的形状与那几个 `aps` 键。
- 客户端要做的动作一个都没变：收到通知只做导航、进屏按既有方法读事实（§28.6）。它本来就不许用 `st` 推断会话现在在不在跑，所以"通知晚到"对它不是一条新规则，而是把那条既有规则显得更必要。
- 能力名存在的理由是"看到这个名字就换一条代码路径"（§13.1、§21.6、§23.6、§32.6 同一判据）。这里没有第二条路径可换：无论桥是否公告一个 `turn-end.quiet.v1`，客户端代码逐行相同。
- `hello.r.minor` 同理不动：§22、§26 与 §32.6 都记过"没有新的握手读数就不抬 minor"。**停在 18**（§30.1 的值），`proto` 仍为 `1`。

三档：

| 组合 | 行为 |
|---|---|
| **新桥 + 新客户端** | 线上逐字节不变，只是晚到：族安静后才发；没有上限兜底，一直忙的会话这一条就不发 |
| **老桥 + 新客户端** | 逐字节等于今天：老桥在 `turn-end` 增量到达时立即发。客户端不探测、不降级——它对早到与晚到的处理本来就是同一条（读事实） |
| **新桥 + 老客户端** | 同第一行：老客户端收的载荷与今天逐字相同，它本来就不按通知改本地状态（§28.6 第 2 条） |

- **客户端这一侧一个字都不改**：本节没有给客户端新增义务，也没有取走任何一条。它最坏的结果是晚知道十分钟，而"回合结束了没人来看"这个洞在 §28.8 之前就已经存在。

### 34.10 本节**未**做

- **不落盘待发**：待发是进程内状态，桥重启就丢，不补发。跨重启的待发要一份持久登记，换来的只是"重启后可能多一条十分钟前的通知"——那正是 §28.1 第一条要避免的。
- **不新增方法、主题与能力名**，不改 §28 与 §29 的任何既有键（§34.9）。
- **不改 §32 的离线代认领，也不改提问与审批的通知**：`st:"question"` 与 `st:"approval"` 仍即时发。它们与"回合结束"不是同一类事实——前两者要用户现在做一件事，后者只是"这段过完了"。
- **不把"安静"做成可配判据**：三条同时成立就是定义，不开旋钮；可配的只有那条仍在等待的日志的报告点。
- **不做通知里带答复按钮、不做静默推送、不做后台唤醒**（§28.9、§32.7 同一句）。
- **不改客户端，不改 `hello` 的任何一行**（§34.9）。
- **桥侧实现属另一张卡**：判定、定时器、日志与"未配置即不执行"由桥的实现卡落地（桥在本仓之外，`dsh-web` 的 `packages/dsh-remote-bridge`）；本节只定契约，本仓零代码改动。取舍与被否的备选见[决策记录](../.agents/notes/implemented/architecture/2026-10-26-turn-end-notification-waits-for-quiet.md)。

### 34.11 已知限制

- **可能永远不发**：族一直不安静的会话，这一条通知就等于不存在；日志里那行仍在等待是这条代价的唯一痕迹。
- **连续回合一条都不发**：会话只要每次都在安静前又开起来，它就永远不安静。这是刻意的——用户要知道的是"这段过完了"，不是"中间断了一下"。
- **判据读的是快照**：两次重查之间发生的事只能等下一次重查，60 秒的间隔上界就是让这个窗口有界。
- **无主 job 看不见**（§34.3）：一个宿主没有归属的 job 在跑，不会让任何会话显得忙。这与客户端 `SessionRun` 的口径相同。
- **待发随进程消失**：桥卸载或被重启，那条已经登记但还没发的通知就没有了，也不会补。




---

## 35. 可交互回复扩展（2026-10-26，独立变更）

状态：**追加**。不改 §1–§34 的任何信封字段、方法名、主题名、错误码与既有能力名；新增两个能力名（`ui.v1` 与 `ui.list.v1`）、一个主题（`ui.request`）、两个方法（`ui.event`、`ui.list`）。宿主 `hello.r.minor` 由 **20** 提到 **21**（实现值取自 `dsh-web` 的 `packages/dsh-remote-bridge/src/core/protocol.ts` 的 `MINOR`；§30.1 记的 `18` 与实现已有两档差，属既有漂移，本节不改历史段落）。`proto` 仍为 `1`。

动机是一句缺口：宿主能向用户提问（§11）、能推审批（§3）、能实况卡（§29），但没有一条通道让 agent **把一块界面交进会话**——`ask_user_question` 只能给「问题 + 选项」，装不下图表、表单或列表操作，手机端因此只能是纯文本加卡片。§35 把「一块自包含页面」当成一种新的一等载荷，交互则作为**结构化事件**回到发起它的那个工具调用。

方向由宝宝在 2026-10-26 定下：落点为本仓 Whale 原生 iOS 与 `dsh-web` 两端，渲染用受控 WKWebView，通道走协议追加，回写是结构化事件，生命周期是持久会话行，沙箱允许 `https` 外链，桌面端同步渲染。取舍与被否的备选见[方案](../docs/plan-interactive-replies.md)。

### 35.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 末尾追加 `ui.v1`（渲染 `ui.request`、可发 `ui.event`）与 `ui.list.v1`（每条新连接问一次 `ui.list` 对账）。两个名字都追加在数组末尾，既有项位置不动 |
| `hello.r.capabilities`（宿主） | 只有真实现了这一半的桥才追加同名两项；未公告时客户端一帧都不发 |
| `hello.r.minor` | `21`（本节之前实现为 `20`） |
| `proto` | 仍为 `1` |

能力名是**公告不是协商**（§13.1、§24.1 同一判据）：客户端声明、宿主公告，双向缺一即当作这个能力不存在，**不得**把"宿主没这个能力"渲染成"这张卡不存在"或任何错误态。

### 35.2 新事件 `ui.request`

```
{ sessionId, callId, state: "open" | "settled",
  title?, html, height?, expiresAt? }
```

- 只在接收方声明了 `ui.v1` 时推送；未声明者收不到任何此类帧。
- 同一 `callId` 会再次公告：先是 `open`；宿主改动它自己的 deadline 时仍是 `open`（只更新 `expiresAt`）；结算时 `settled`。客户端必须按 `callId` **就地更新**，不得叠第二张卡。
- `callId` 对客户端是 **opaque 句柄**，不要从中推断任何东西。走宿主自己的工具调用时用宿主的 `ToolCallId`；bridge 自己铸造时带 `ui:` 前缀。
- `html` 是**整页自包含文档**（`<!doctype html>` 起），上限 **256 KiB**（UTF-8 字节）。超限的调用在**宿主侧**按 `invalid-args` 拒绝、不下发帧——拒收必须在发起端，客户端拒收等于让 agent 白等。
- `title` 可选，卡头一行；缺省时卡头只显示状态。
- `height` 可选，单位 pt，是宿主建议的初始高度。客户端仍自测内容高度并以自测为准：这个字段只是让首帧少跳一次。
- `expiresAt` 可选，单位是 epoch **毫秒**。只有带 `timeout` 的呈现才有；阻塞式呈现（工具 schema 不声明 `timeout`）永不携带该字段——bridge 不发明超时（§11.1 同一句）。
- **帧里没有 `url`**：不存在"宿主给地址、客户端去取整页"这种形状。内容一律内联。

### 35.3 新方法 `ui.event`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"ui.event", p:{sessionId, callId, event:{type, payload?}}}` |
| 应答 | `{t:"res", id, ok:true, r:{ok:true}}` |

- `event.type` 是**发起方自己定义的闭集**（`submit` / `choose` / `run` / …）。客户端只搬运：不解释、不校验取值范围、不因为不认识而拦截。
- `event.payload` 可选，任意 JSON，上限 **8 KiB**（UTF-8 字节），超限回 `invalid-args`。
- **第一条 `ui.event` 即结算**：bridge 把它作为该工具调用的返回值交给 agent，并推一条 `state=settled`。此后同一 `callId` 再来的事件回 `ui-settled`。
- 错误码：`ui-unknown`（该 `callId` 不是本 bridge 认领的，或已被别处结算）、`ui-settled`（已结算）、`invalid-args`；宿主错误原样穿过。客户端码表保持开放：除 `ui-unknown` 之外的未知码不得被读成「卡已消失」（§11.3 同一句）。

### 35.4 新方法 `ui.list`（对账）

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"ui.list", p:{}}` |
| 应答 | `{t:"res", id, ok:true, r:{cards:[…], complete:true}}` |

- **请求没有参数**，理由与 §24.2 同一条：桥持有的卡本来就是一张全局表，加 `sessionId` 只会让客户端为一门会话漏掉别的会话的卡。
- `r.cards[]` 的每一项：`key`（`"<sessionId>/<callId>"`，与 §24.2 同一拼法）、`sessionId`、`state`（`open` 或 `settled`；**`settled` 不出现在这个列表里**——列表的定义就是"仍持有"）、`payload`（`ui.request` 的 `p` 逐字，形状冻结在 §35.2）。
- `complete` 回答"这次是不是全集"，今天桥只回 `true`；客户端在 `false` 时**不做任何退休**。
- 这个方法是**只读的**：不认领、不改 deadline、不触发 `settled`、不写任何宿主状态。
- 错误码：`ui-list-unavailable`、`unpaired`、`unknown-method`、`invalid-args`（`p` 不是空对象形态）。
- **为什么必须有它**：手机重启后盘上可能留着一张 `open` 的卡，而桥早已撤回；没有这次读，客户端只能靠"卡多旧""会话在不在跑"猜，§24.5 已经明确否掉了这类启发式——猜错的代价是把真活卡变成只读。

### 35.5 重放与宽限窗口

- **重放**：任一**已配对**连接在 `hello` 里声明 `ui.v1` 时，bridge 把它仍持有的每张卡按自己的 `state` 逐条 `ui.request` 重放给这条连接（复用 §11.1 的重放路径）。重放不占用一次新认领，也不改任何 deadline。
- **宽限窗口**：最后一部配对设备离开后，桥**不立刻**撤回卡片，沿用 §11.5 的语义与判据（窗口只由"最后一次配对设备离开"启动、只在确有认领时启动、桥卸载立即释放）。窗口到期才把卡交还给宿主的答案链，宿主侧等同于这次呈现超时。**客户端的价格与 §11.5 相同**：Mac 上的那张卡最晚晚 60 秒出现。
- **对账**：客户端按 §24.3 的四条件执行（宿主公告 `ui.list.v1`、应答 `ok:true`、`r.complete == true`、每一行都能解析），全部满足才退休"列表里没有的"卡；任何一条不满足就这一轮**不退休任何卡**，只记一行日志。

### 35.6 兼容性

| 组合 | 行为 |
|---|---|
| **老客户端 + 新桥** | 不声明 `ui.v1` → 收不到任何 `ui.request`；`ui.event` / `ui.list` 回 `unknown-method`；其余逐字节不变 |
| **新客户端 + 老桥** | `capabilities` 里没有 `ui.v1` → 客户端不渲染任何卡、不发任何帧；这不是错误态，是这个能力不存在 |
| **新客户端 + 新桥** | `hello.r.minor = 21`，`capabilities` 多两项；除本节新增的主题与两个方法外没有任何字段或语义变化 |

- 宿主侧的模型工具是**新增**的：老会话、老 prompt、老回合不受影响，工具名进入宿主工具表之后只有新回合才可能被调用。
- 一个 `ui.present` 调用在**没有任何声明了 `ui.v1` 的已配对连接**时立即回 `{ok:false, reason:"unavailable"}`，不占用宿主的等待——判据与 §11.3 的认领排他同源。

### 35.7 客户端的沙箱规则（规范的一部分）

线路**不携带策略字段**：策略是客户端的事实，不是发起方可选的开关。手机端与桌面端都按这张表实现，任何一端放宽都必须先改这一节。

| 项 | 规则 |
|---|---|
| 顶层导航 | 除客户端自己加载的文档外一律拒绝；`window.open`、`target=_blank`、跨文档跳转全拦 |
| 子资源 | 只许 `https:` 与内联（`data:` / `blob:`）；`http:`、`ws:`、`file:` 一律拒 |
| 站点数据 | 非持久：不共享 cookie、不把 localStorage 落到磁盘、不跨卡复用进程外状态 |
| JS → 原生 | 唯一通道是一条命名消息（手机 `webkit.messageHandlers.dshui`、桌面 `postMessage` + origin 校验），只接受 `{type, payload}`，`payload` ≤ 8 KiB；其它 handler 名不存在 |
| 媒体与权限 | 自动播放关；相机、麦克风、定位、剪贴板读取一律拒绝 |
| 调试 | 可调试开关在 release 构建为关 |
| 上限 | `html` ≤ 256 KiB（与 §35.2 同一口径），单卡的渲染进程只加载一次 |

- **子帧同顶层**：一张卡里的 `<iframe>` 是跨文档跳转，手机端口径**一律拒**（比"子资源允许 https"更紧，2026-10-26 由实现定下）；桌面端的 `sandbox` iframe 没有等价拦截点，这个不一致记在 §35.9。

**已知价格**（写在规格里而不是埋在实现里）：允许 `https` 子资源意味着**发起方写的页面可以把卡里的数据发到外部地址**。这是 2026-10-26 的选择；缓解手段是非持久站点数据、页面内没有可用的用户凭据、以及卡头对用户可见，而不是拦网络。

### 35.8 本节**未**做

- **不做原生组件闭集**：没有"声明一张图表"的 JSON 规格，只有整页 HTML。
- **不做一条卡多条事件**：第一条事件即结算（§35.3）。要让卡继续接受动作，是发起方再发一次呈现。
- **不做帧内策略字段**（§35.7 第一行）。
- **不做分页**：`complete` 是留给将来的位置，今天恒 `true`。
- **不做离线缓存**：断网时外链资源就是不到位，这是 §35.7 同一条价格。
- **不改 §11 与 §24 的任何形状**：提问仍是提问，卡仍是卡，两条通道各自独立认领、各自结算。

### 35.9 已知限制（2026-10-26）

- **端到端未接真宿主**：宿主半区在 `dsh-web` 的 `packages/dsh-remote-bridge`，其 `lib/` 是构建产物、宿主只在启动时读一次，所以这条链路的落地验收必须包含「由用户重启 DSH 服务」这一步，不能用 `pnpm dev:watch` 顶替。
- **沙箱规则只有规范，没有统一实现**：手机端是 WKWebView、桌面端是 iframe，两端各写一遍同一张表；规格给的是同一套判据，不是同一段代码。
- **历史里大量卡片的渲染开销未量**：客户端必须给活体渲染进程设上限（进视口才实例化、离视口释放），本节的验收要求记录一次真机读数，但不设阈值。
- **两端沙箱不完全一致**：子帧（`<iframe>`）手机端一律拒、桌面端没有等价拦截点；剪贴板两端都只拒读取。§35.7 给的是判据，不是同一段代码。
- **`https` 外链的 ATS 行为未验**：手机端 `Info.plist` 只有局部例外（`NSAllowsLocalNetworking` 与两类 loopback），没有 `NSAllowsArbitraryLoads`；一张引 CDN 的卡就是这条的验收样本。


### 35.10 展示载荷 `meta.ui`（2026-10-26 追加）

状态：**追加**。不改 §35.2–§35.9 的任何帧、字段、能力名与错误码。

`ui.present` 的工具结果在 `meta` 里带同一份展示载荷：

```
meta.ui = { key: "<sessionId>/<callId>", title?, html, height?, state: "open" | "settled" }
```

- **用途**：从转录渲染的客户端（桌面 Web GUI）没有 §35 的 socket，只能从工具结果学到这块界面与它的结局。手机端仍以 `ui.request` 为准，`meta.ui` **不是**它的第二条真相。
- `meta` 本来就被协议逐字透传（工具结果的 `meta` 键，客户端侧的读取点见 `Remote/Sources/RemoteKit/Transcript.swift:646`），本节不改任何既有字段。
- `key` 与 `ui.request` 的 `callId` 同一拼法：`"<sessionId>/<callId>"`。
- **何时出现**：阻塞式呈现只在结算之后才返回，所以这个载荷的 `state` 实际只会是 `settled`；`open` 是形状的一部分，留给将来可能出现的非阻塞呈现。**呈现进行中**的卡片要让桌面看得见，只能靠那次工具调用自己的参数（`html` 就在里面）——工具行在 `phase=call` 读参数，在 `phase=result` 读 `meta.ui`。
- 结果正文保持一句人可读的话；`meta.ui` 不上屏成正文。
- 超限（`html` > 256 KiB）时不下发 `ui.request`、也不带 `meta.ui`，直接 `invalid-args`。

### 35.11 桌面端渲染（2026-10-26 追加）

- 落点是官方客户端的 **`tool.call.toolview`** 槽（keyed，key 是线路上那个工具名 `ui.present`）：一次 keyed 注册就能拿到这张卡的正文，**不新增 `ChatNodeKind`、不影子化官方 `tool-call` 渲染器**。依据：```deepseek-ai/dsh-client-ui-tool/lib/types/client/contract/slots.d.ts:9-23` 明写 "Any name is allowed, including tools registered by your package… unclaimed keys use the generic row"。
- 影子化 `tool-call` 被否决的理由记在这里：同 cell 只有最低 priority 的条目渲染（`dsh-client-ui-slots/lib/types/index.d.ts:775-782`），没有"渲染一半再交给下一个"的机制，且影子条目不能声明已被官方声明的 `tool.call.toolview` 子槽（重复声明抛错）——它等于要求复刻整棵官方工具卡。
- 本轮桌面端**只渲染、不作答**——父窗口没有等价手段禁用不透明源里的控件，实际保证是「任何交互都不被作答」：卡头标注「在手机上作答」，页面里的消息只在卡内给一句可见提示，不转发、不落库、不发请求。作答只存在于手机侧，`ui.event` 仍然只走 §35.3 的那条 socket。
- 沙箱同 §35.7：`iframe` + `srcdoc` + `sandbox="allow-scripts"`（不带 `allow-same-origin`），禁顶层导航，子资源只许 `https:` 与内联。


---

## 36. 推送中继（2026-10-30，独立变更）

状态：**追加**。这一节**不改** §28 与 §29 的任何信封字段、方法名、主题名、错误码与能力名（仍声明与公告 `push.v1`，`minor` 仍为 **21**，`proto` 仍为 **1**）；`push.register` 的请求参数仅追加一个可选键 `relayToken`。它改的是**投递面**：一条通知或一张实况卡可以由本机私钥发出，也可以由中心代发。

动机是一句分发约束：§28 与 §29 原来由本机桥直连 APNs，要求每台机器持有 Apple 签发的 `.p8` 私钥。对开发者与自托管这是自然形态，但 App 上架分发给所有用户后，私钥不可能打进 App 下发，普通用户也无从配置 Developer 密钥。为此新增「中心代发」：桥把事件交给 `account.chatwithai.icu` 的 Worker（[docs/account-and-subscription.md §10](account-and-subscription.md#10-推送中继-v12026-10-30)），由服务端持有唯一一把私钥代发 APNs；本机直连保留给开发者与自托管。

### 36.1 投递路径的三种状态与互斥判据

桥的推送通道处于以下三种互斥状态之一，**本机私钥永远优先，同一个事件绝不两条路都走**：

| 状态 | 判据 | 行为 |
|---|---|---|
| `direct`（直连） | 本机配置了 APNs 凭据（`APNS_KEY_ID`、`APNS_TEAM_ID`、`APNS_PRIVATE_KEY_P8`） | 由本机签 ES256 provider token 直连 APNs，行为与 §28、§29 逐字不变。即使名册设备行带有 `relayToken` 也不走中继 |
| `relay`（中继） | 本机未配 APNs 凭据，且名册中**至少有一行**持有有效的 `relayToken` | 桥将事件 POST 至中继端点（缺省 `https://account.chatwithai.icu/v1/push/relay`，可通过环境变量 `DSH_REMOTE_BRIDGE_RELAY_URL` 覆盖），带 `Authorization: Bearer <relayToken>`，由中心代发 |
| `off`（关闭） | 本机未配 APNs 凭据，且名册中没有任一行持有 `relayToken` | 桥处于完全惰性状态：不读目标、不看时钟、不装定时器，与从未配过 APNs 密钥的历史版本完全相同 |

桥在启动挂载时，根据名册与本地凭据输出三行日志之一说明所选路径：
- `push: direct (APNs key <kid> of team <team>)`
- `push: relay (<url>)`
- `push: off (no APNs key on this machine and no paired device holds a relay token)`

### 36.2 中继令牌 `relayToken` 与名册升级

`relayToken` 的生命周期与流转严格遵循以下边界：

1. **令牌来源**：App 登录后调用账户服务的 `POST /v1/push/devices` 登记设备（参见 [docs/account-and-subscription.md §10.2](account-and-subscription.md#102-post-v1pushdevices)），换取一枚 HS256 JWT 令牌。其 claims 为 `{ sub: userId, fp: fingerprint, iat, exp }`，有效期 90 天，作用域严格限定为 `(userId, fingerprint)`（`fingerprint` 即这台手机配对公钥 SPKI 的 sha256 小写十六进制，见 §1.2）。
2. **传递给桥**：App 将取得的 `relayToken` 通过 `push.register` 的可选键 `relayToken` 交给桥：
   ```json
   {
     "t": "req", "id": "...", "m": "push.register",
     "p": {
       "deviceToken": "...",
       "environment": "sandbox" | "production",
       "bundle": "dev.dsh.Whale",
       "relayToken": "<JWT，可选>"
     }
   }
   ```
   桥只存这枚不透明的字符串令牌，**不存、不接触任何 Apple 私钥**。
3. **名册升级（Schema 2 → 3）**：名册文件（`devices.json`）模式版本由 2 升至 3，在每个设备的 `push` 块内纯追加可选的 `relayToken` 字段。升级是纯追加的：v2 版本的旧名册文件原样读回，一个字段不少、一台手机不掉配对，在下一次写盘时自动以 v3 格式写回。
4. **可达性判定**：中继路径下，只有持有 `relayToken` 的配对行才算作可达推送目标（`relayTargets`）。§11.3 的离线提问认领与 §3 的审批认领在直连路径按 `pushTargets` 统计，在中继路径按 `relayTargets` 统计；没有令牌的行被视为本机无从告知的手机，不为其保留认领窗口。

### 36.3 两条投递路径的载荷一致性

投递路径是部署透明的，用户在手机锁屏与通知中心看到的展示必须逐字一致。两条路径的载荷细节对齐如下：

- **通知载荷**：严格由 `aps`、`w`、`s`、`st`、`url` 组成（见 §28.4 与 [docs/account-and-subscription.md §10.6](account-and-subscription.md#106-载荷)）。`st=approval` 时 `aps` 里多一个 `category` 成员，其余事件没有这个成员，取值与位置见 §28.4 的载荷表。工作区短名非空时进 `w` 键，位置固定在 `aps` 之后、`s` 之前；工作区短名缺省或为空串时，`w` 键缺席。正文、工具名、命令等绝不进通知载荷。
- **实况卡载荷**：`aps` 信封由发送端补齐。当会话已经离开名册时（卡片所属会话已结束或删除，见 §29.3），桥在实况卡中继请求中带 `dismiss: true`；中心或直连发送器据此在 `aps` 中补入 `dismissal-date`（值为投递时刻的 Unix epoch 秒，与 `stale-date` 同源），使得实况卡在送达时立刻消失。未携带 `dismiss`（或非立刻消失的卡）该键缺席，卡片按系统的默认时限留存。
- **通知不是状态（重申 §28.1）**：中继路径完全继承 §28.1 与 §28.5 的纪律。广播路径上没有任何一处 await 外部 HTTP 请求；中继服务的限流（事件 30 秒、会话 10 秒、每设备每分钟 30 条）、网络超时或 APNs 拒绝均视为投递未达成，中心返回 200 及 `delivered: 0`，桥记日志并直接丢弃，不重试、不排队、不补发。APNs 报告 410 / BadDeviceToken 等失效时，中心在 `dead` 计数中上报，桥通过既有清理路径收回失效登记。事实永远由客户端重连后通过既有协议方法主动拉取。

### 36.4 匿名与未登录行为

中心代发是登录用户的增强能力，**不改变匿名配对与未登录使用的任何既有行为**：

- **完全不受影响的匿名使用**：用户无需登录即可完整进行本地配对、查看会话、运行任务及响应提问与审批。
- **逐字节相同的既有帧**：未登录的 App 不向中心发起任何设备登记；在向桥发送 `push.register` 请求时，帧内不包含 `relayToken` 键，与本节引入前所发的帧逐字节完全一致。
- **无静默兜底**：在未登录且本机桥未配置 APNs 私钥的常规环境下，推送通道处于 `off` 状态，不发通知。通知纯属提醒，绝不是任何功能的门槛。

---

## 37. 订阅档位中继路由（2026-11-01，独立变更）

状态：**追加**。不改动既有信封字段、既有方法名、主题名与错误码；`proto` 仍为 **1**，`minor` 仍为 **21**。本次追加：一个新的可选应答键、一个条件能力名、一个请求方法、以及名册 schema 升版。

动机：此前远程遥控链路所有实例（免费与付费）均无差别连接市集 Cloudflare Worker 中继（`*.dsh-market.com`），不仅无法对自建高质量 VPS 会合点（`relay.chatwithai.icu`，见 [自建中继会合点服务 whale-relay 落地](../.agents/notes/implemented/architecture/2026-11-01-whale-relay-selfhosted-meeting-point.md)）进行准入控制与用量隔离，也无法根据账号订阅权益实施分流。本节定义基于账号订阅档位的传输路由控制面与数据面契约：free 档位常驻 Cloudflare Worker 中继，plus 与 pro 档位路由至自建会合点，并在保持宿主与中继双向匿名的前提下实现瞬时档位换算与额度分配。

### 37.1 握手与能力名追加（`hello.r.relay` 与 `relay.tier.v1`）

- **`hello` 应答追加可选键 `relay: {origin: string}`**：
  ```json
  {
    "proto": 1,
    "minor": 21,
    "server": "dsh-remote-bridge",
    "resume": "snapshot",
    "auth": "paired",
    "capabilities": ["session.stream.v1", "...", "relay.tier.v1"],
    "relay": {
      "origin": "wss://<id>.relay.chatwithai.icu"
    }
  }
  ```
  - `origin` 形如 `wss://<id><relay后缀>`（例如 `wss://8957f5eb13560cdc.relay.chatwithai.icu`）。
  - **出现条件**：只在宿主此刻持有一份被自建中继承认的有效租约时出现。若宿主未配置第二会合点、或自建租约未就绪、冷却中或已释放，该键缺席。
- **能力名 `relay.tier.v1`**：
  - **条件公告**：只在宿主配置了第二个会合点（`relaySecondaryControlUrl` 与 `relaySecondaryPublicSuffix`）时，出现在 `hello.r.capabilities` 数组中。
  - **未配置宿主零影响**：不配置第二会合点的常规宿主，其 `hello.r.capabilities` 与握手回包**一个字节都不变**。
  - 客户端仅在握手回包的 `capabilities` 中看到 `relay.tier.v1` 时，才允许向宿主发送 `relay.grant` 请求。

### 37.2 新请求 `relay.grant` 与错误信封

客户端登录账号服务后换取一枚 grant 凭据，并在已配对连接上通过 `relay.grant` 方法递交给宿主。

- **方向**：客户端 → 宿主
- **方法名**：`relay.grant`
- **请求载荷**：
  ```json
  {
    "t": "req",
    "id": 1,
    "m": "relay.grant",
    "p": {
      "grant": "<HS256 JWT 凭据字符串>"
    }
  }
  ```
- **成功应答**：
  ```json
  {
    "t": "res",
    "id": 1,
    "ok": true,
    "r": {}
  }
  ```
- **错误信封**（`ok: false, e: {code, msg}`）：
  - `unpaired`：当前连接尚未配对，无权递交准入凭据。
  - `invalid-args`：请求参数中的 `grant` 缺失或不是非空字符串。
  - `unknown-method`：宿主未配置第二会合点时该方法不存在，桥返回 `unknown-method`。

### 37.3 宿主设备名册升级（Schema 3 → 4）

宿主本地持久化的设备名册（`devices.json`）模式版本由 3 升至 4：

- **Schema 变化**：每台已配对设备行纯追加可选的 `relay` 块：
  ```json
  {
    "schema": 4,
    "devices": {
      "<deviceId>": {
        "fingerprint": "<hex>",
        "pairedAt": 1766000000,
        "push": { ... },
        "relay": {
          "grant": "<HS256 JWT>",
          "receivedAt": 1767225600
        }
      }
    }
  }
  ```
  其中 `receivedAt` 为接收到该 grant 时的 Unix epoch 秒。
- **向后兼容**：模式升级为纯追加型。v3 版本的既有名册文件原样读回，一个字段不少、一台设备不掉配对，并在下一次写盘时自动以 v4 模式写回。

### 37.4 宿主↔自建中继控制面协议与状态机

本小节定义宿主与自建中继（`whale-relay`）之间的控制面契约（HTTP REST 接口，非手机与宿主间的 `/ios/v1` 协议）：

- **租约申领端点**：`PUT /v1/relay/claim`
  - 请求体纯追加可选字段 `grant?: string`。宿主在名册中持有有效 grant 时随 claim 请求带上。
- **控制面错误码与非终局冷却状态机**：
  - `403 tier-required`：请求未携带 grant，或账号服务返回档位为 `free`（自建中继不为 free 实例提供额度）。
  - `403 grant-invalid`：携带的 grant 凭据无法通过账号服务验证（格式不合法、签名错误、scope 不匹配或已过期）。
  - **非终局性与 6 小时冷却**：`403 tier-required` 与 `403 grant-invalid` 都**不是终局错误**（与 `403 auth-failed` 不同：`403 auth-failed` 表示密钥冲突或已被他人抢注，属于终局错误）。宿主收到 `tier-required` 或 `grant-invalid` 后：
    1. 立即释放本地持有的自建租约；
    2. 停止在协议握手 `hello` 中公告自建会合点（移除 `relay` 键）；
    3. 进入 **6 小时长退避冷却**（`delayMs: 21600000`）；注意该冷却**不受 `CLAIM_RETRY_MAX_MS`（300 秒）夹取限制**；
    4. 一旦手机通过 `relay.grant` 送来新 grant，宿主立即打破冷却并重试申领。
  - `403 lease-stale`：自建中继在宿主连接器附挂（WebSocket 连接 `/__relay/connector`）时执行租约新鲜度判定。若该租约超过 24 小时未被 claim 刷新（`now - claimed_at > 24h`），说明宿主已停止刷新或长期离线，中继拒绝附挂并返回 `lease-stale`。宿主据此立即重新发起 claim 申领。
  - `429 quota-exceeded`：数据面并发流或当日出口带宽超限。

### 37.5 档位额度划分与超限策略

自建中继根据账号服务换出的当场档位，将资源配额写入租约并在内存中跟踪用量：

| 订阅档位 | 自建中继准入 | 并发流上限 | 附挂连接限流 | 每日出口带宽额度 |
|---|---|---|---|---|
| `free` | 拒绝（`403 tier-required`） | — | — | 0（遥控能力完整保留在 Cloudflare Worker 中继） |
| `plus` | 准入 | 64 条 | 6 次/60s/id，30 次/60s/IP | 每租约每日 2 GiB |
| `pro` | 准入 | 128 条 | 6 次/60s/id，30 次/60s/IP | 每租约每日 8 GiB |

- **超限策略（只拒新流）**：
  - 当并发流达到上限，或当日累计出口字节达到限额时，中继仅对**新发起的流**拒绝并返回 HTTP `429 quota-exceeded`（控制帧 `fail` 或 `ws-fail`）；
  - **绝不打断已经建立的活跃流**，保障长会话转录与正在执行的交互不被截断。
- **每日出口流量重置**：
  - 出口流量按租约 ID 在中继内存账本中维护，按 **UTC 零点自动归零**；不做主动流量整形或动态限速。

### 37.6 账号服务端点与 Grant 凭据规格

- **移动端签发端点**：`POST /v1/relay/grant`
  - 鉴权：需要有效用户会话（`Authorization: Bearer <sessionToken>`）。
  - 成功：200 `{ "grant": "<JWT>", "expiresAt": <epoch秒>, "tier": "plus" | "pro" }`。
  - 档位门控：`free` 会话直接拒绝并返回 403 `{"error":"tier-required"}`。
- **中继内部判定端点**：`POST /internal/relay/grant`
  - 安全门禁：
    1. **仅接受本地回环请求**：严格校验底层 TCP 连接的 `RemoteAddr`（`isLoopbackRemote`），坚决不看易被伪造的 `X-Forwarded-For` 请求头；
    2. **共享密钥保护**：必须携带 `x-relay-internal` 请求头且与服务配置密钥常量时间安全比对；
    3. Nginx 外部网关严格禁止代理 `/internal/` 前缀。
  - 请求体：`{ "grant": "<string>" }`。
  - 成功：200 `{ "tier": "plus" | "pro", "expiresAt": <epoch秒> }`。
  - 校验失败：格式不合规、签名错误、用途错误或凭据过期统一返回 403 `{"error":"grant-invalid"}`，不向调用方泄露具体失败分支。
  - 账号服务自身故障：账号服务数据库异常或内部故障返回 500，中继将其视为服务故障并走退避，**绝不读成凭据无效**。
- **Grant 凭据规格**：
  - 算法：HS256 签名 JWT（签名密钥由账号服务持有）。
  - Header：`{"alg":"HS256","typ":"JWT"}`。
  - Claims：`{ "sub": "<userId>", "scp": "relay.claim", "iat": <epoch秒>, "exp": <epoch秒> }`。
  - TTL：**30 天**。凭据不含任何设备指纹、硬件标识或实例 ID，**不进日志、不落库**。

### 37.7 客户端多候选路由与故障转移行为

- **公告持久化**：客户端收到的宿主公告 `hello.r.relay.origin` 记录在独立的 `WhaleRelayAnnouncement` 键中（与配对码地址 `WhaleRelayOrigin` 严格隔离）。
- **准入跟随门控**：仅在用户已登录且当前档位为 `plus` 或 `pro` 时，客户端才跟随公告地址（`RelayAnnouncement.permits`）；未登录、`free` 档位或档位未知时直接忽略公告。
- **候选地址排序与派生**：
  1. 第一候选：宿主公告的自建中继地址（如 `wss://<id>.relay.chatwithai.icu`）；
  2. 第二候选：同 host ID 在另一已知后缀下的会合点（如 `wss://<id>.dsh-market.com`）；
  3. 第三候选：局域网直连快速路径（若有）。
  - **派生严格约束**：仅当公告地址的主机名以后缀 `.relay.chatwithai.icu` 或 `.dsh-market.com` 结尾，且前段 ID 精确符合 16 位小写字母数字（`^[a-z0-9]{16}$`）时，才派生第二候选；其余情况不推测、不派生第二候选。
- **故障转移判据**：
  - 仅在遇到**地址类故障**（`LinkFailure.Kind.isAddressFault`，如 502 connector-offline、404、TLS 握手失败、TCP 连接超时）时才切换至下一个候选；
  - 凭据类拒绝（`auth-failed`、`unpaired`）不触发候选切换。
- **冷启动首拨与纪元生效**：
  - **App 启动那一刻用户档位未知（需后台请求 `GET /v1/me`），因此冷启动首拨永远走 `WhaleOrigin`／部署缺省（`dsh-market.com`）**；
  - 验证档位后，公告在**下一轮连接纪元**生效；
  - 设置页的 Reconnect 按钮可立即触发新纪元并拨号自建会合点。

### 37.8 冷启动窗口的受控自造纪元（2026-11-01 追加）

状态：**追加**。不改任何信封字段、方法名、主题名与错误码；`proto` 仍 1、`minor` 仍 21。

§37.7 写的规则是"公告在下一轮连接纪元生效"。本轮补一条客户端侧的唯一例外：App 冷启动时，若链接刚建立未超过 8 秒、`GET /v1/me` 已确认档位是 `plus` 或 `pro`、账本里已有公告、且当前首选地址不是公告地址，客户端会自己起一轮新纪元（每次启动最多一次），于是不必再让人手点一次 Reconnect。

四条硬约束：判据是纯值类型 `RelayRelaunchSwitch`（`Remote/Sources/RemoteKit/OriginFailover.swift`），只有 `switchNow` 才动 socket；带 `-WhaleOrigin` 或 `DSH_REMOTE_ORIGIN` 的调试通道永不触发；`free`、未登录、档位未知一律不触发；已发过 `session.prompt` 或已切过一次也一律不触发。九种理由（`cold-window`、`launched-origin`、`already-switched`、`tier`、`no-announcement`、`already-on-it`、`prompt-sent`、`not-live-yet`、`window-closed`）逐个有单测覆盖。

---

## 38. 手机不在线时的审批代认领：不做（2026-11-06，独立变更）

状态：**追加，且不新增任何线路形状**。不改 §1–§37 的任何信封字段、方法名、主题名、错误码与能力名：**不新增**方法、主题与能力名，`hello.r.minor` **不动**（取实现当前值 **21**，§35 与 §37 记的同一个数；本节既不抬它，也不把 §30.1 那个 18 写回正文——§35 已记过那两档漂移），`proto` 仍为 `1`。本节把 §32.7 第一条留下的那句话——"那是另一个独立决策"——**结掉**：结论是**不做**，§3 的审批认领一个字不动。§3、§28.8 与 §32.7 三处的历史正文各自**维持**原判（§32.7 那一条只是由"待定"变成"已定"），标注加在原处，正文一个字都不改。

动机不是"顺手把洞补齐"。§28.8 记着 L0 是刻意留的洞：手机完全不在这条链路上时，桥既不认领审批也不认领提问。§32 已经把**提问**那一半补完，并且真机往返测通了（§32.8 的"真机往返已测（2026-10-26）"那一条）：设备表 + 推送令牌 + 进程内认领 + 单一定时器 + 幂等释放，这套机制在提问侧是活的。于是"审批只差一节"看起来只差一点点对称。本节的任务是把这条对称性关掉，并把判据留在纸上——免得它每隔一个季度被重新提一次。

### 38.1 结论一：沉默仍然是拒绝——所以不给 T

**结论：会。** 引入窗口 T 等于把默认答案从"拒绝"改成"等"，因此**本节不做**，§3 的两分钟、`unavailable` 与"沉默永远不等于同意"原样维持。

这个"会"要拆成两层才说得准，因为"会不会变成等"这个问法混了两件事：

- **语义层：不会。** wire 上审批只有 `allowed-once` 与 `rejected` 两个取值（§3），没有"以后再说"；§19.5 也已经明确拒绝为审批加 `expiresAt`。桥再等多久都不产生第三个取值，`unavailable` 的含义一个字不变。
- **可观察层：会。** 默认答案的定义域是"人在多久之内还能改主意"，值域是"agent 什么时候知道结论"。对一个正在阻塞等待的 agent 来说，"两分钟后拒绝"与"两分钟 + T 后拒绝"的唯一区别就是它多等了 T——它拿不到任何补偿，也看不见 T 这个数字（wire 上没有字段承载它，§19.3c）。按 §32.7 自己写下的判据（"给它一个 T 的窗口等于把默认答案改成'等'"），答案是**会**。行为由可观察层决定。

而这个"会"落在两种世界里都不可接受，且协议没有能力选择自己处在哪一个——宿主在桥持有审批认领期间**是否**压住自己的 120 秒截止，是宿主实现的属性，不是线路上的事实（§11.1 只对提问写明了"宿主在有等待方挂着时会压住自己的截止定时器"，审批侧没有这句话；§19.3c 只说 wire 上没有 `expiresAt`）：

| | 宿主 120 秒在认领期间 | T 的物理含义 | 代价落在谁身上 |
|---|---|---|---|
| **世界 A** | **照走** | T 是那 120 秒里的一个子区间 | 人：桌面可答的窗口被削掉 T |
| **世界 B** | **被压住** | T 是加在 120 秒之后的额外时间 | agent：它多等 T，"拒绝"只在 T 之后才对它生效 |

- **世界 A 的账**：那 120 秒是宿主给"人还赶得上"的预算，不是给机器的——两分钟这个数量级量的本来就是人的反应时间（§3、§19.3c）。桥切走 T 之后，桌面侧从"两分钟内有人答就行"变成"先等手机 T 秒再说"，而拿到这段窗口的资格只是**"这台设备登记过推送令牌"**（§32.1 唯一可用的判据）。这不是资格，是登记：手机在抽屉里、在另一个房间、通知权限被关掉，都照样触发。让每一次审批都为一个可能不在场的设备让路，等于把 §28.8 担心的事（"一个只在后台的手机不会因为本节而多答出一道审批题"）从"没有收益"升级成"有恒定成本"。
- **世界 B 的账**：这才是 §32.7 说的那个"把默认答案改成等"。它不改语义，改的是**生效时刻**；而对阻塞等待的 agent，只改变生效时刻的拒绝和"等"是同一件事。
- 两种世界的结论相同，所以本节的判决**不依赖那个未知量**——这一点是刻意的：一个只在某一种宿主实现下成立的规格不是规格。

一句话：**T 不创造人的注意力。** 它只能把宿主已经给出的 120 秒在桌面上和手机之间重新分配，或者把 agent 的等待拉长。前者拿"登记"当"资格"，后者拿"拒绝"当"稍后"，两条都不该由协议替人决定。

### 38.2 结论二：谁有资格答，以及 T 怎么与 120 秒并存

**资格只有两种，本节不增加第三种**：在宿主给出的 120 秒内由一条**已配对**连接认领并作答（§3，今天的样子），或者宿主自己的答案链（桌面）。T 的提案想造出第三种——"一台登记过令牌、此刻不在线的设备，先替它把认领按住"——而它不是资格，是**代替**：真正作答的仍然是那台设备上的人，桥按住的是**别的应答者**的时间。

照 §32.2 那张提问侧的表，把审批侧的计时器关系写成同一形状：

| | T（本节否决的提案） | 120 秒（§3、§19.3c） |
|---|---|---|
| 起点 | 桥认领成立，手机从未出现 | 审批请求到达宿主那一刻 |
| 回答的问题 | "那台登记过的设备上的人会不会出现" | "会不会有人答" |
| 终点 | 交付那一刻，或 T 到点 | 宿主截止到点，或有人作答 |
| 到点的结果 | 撤回并 `next()`（照 §32.5 的单一幂等释放入口） | `unavailable`，harness 视为拒绝 |
| 计时器归谁 | 桥（自有常量，不出现在任何帧里） | 宿主（wire 上不可见，§19.3c） |
| 到点后还剩什么 | 120 − T 秒，且只留给桌面 | 无 |
| 客户端能不能知道还剩多久 | **不能**（没有 `expiresAt`，也没有别的倒计时来源） | **不能**（同一句话） |

于是"T 到点回落宿主链"这句话在审批侧只有一种正确的写法和一种错误的写法：

- **正确**：T 是 120 秒的**真子集**，且到点比宿主的截止**早**，早到桌面上那张卡还值得看一眼。这样"沉默即拒绝"没有被推迟——判定时刻、判定者、判定结果三样都不变，变的只是这段时间里"谁有资格答"。这是唯一一种 T 与 120 秒能并存而互不伤害的形态。
- **错误**：T 比剩余预算长，或者等于剩余预算。手机侧会显示一张**已经死掉的卡**：用户点开、作答，拿回 `approval-unknown`（§19.3c 说它是"这张卡已在别处结算"的唯一证据）。在审批面上，把人叫起来去做一件已经晚了的事，比不叫更糟。

直接回答那个问法：**T 落在 120 秒之内时，到点回落不等于把"沉默即拒绝"推迟——判定时刻一点没动；T 越过 120 秒时，它就是推迟了 T，而且手机上还会留着一张已经失效的卡。** 两者之间没有一个"视情况"的中间地带。

四条硬约束，任何将来重开这条决策的实现都必须先满足，缺一条就不成立：

1. **数量级**：T 必须是 120 秒的子集，不是 10 分钟那样的量级。提问侧早期历史曾设过的离线窗口（2026-11-07 已随 §32 修订退役）不能复用——它量的是"一个人注意到通知"的尺度，审批要的是"一次审批还能改主意"的尺度。两个数字共用一个常量，等于把两件代价不同的事绑死。
2. **到点必须提前**：见上一条"正确"与"错误"的差别。桥先撤，宿主再判。
3. **桥不得延长宿主的截止**。这条只能由实现证明（本机不得读那份源码，见 §38.6 的入场券），协议这一侧只能写死"不得延长"：§19.5 已经拒绝过延长 deadline，本节不推翻它。
4. **客户端不得据此画倒计时**，也不得把"卡片还在"读成"还来得及"。§19.3b 与 §19.3c 已经把审批卡定义成"可能远短于 120 秒"；若真有 T，这句话会从**偶尔**成立变成**通常**成立——那是让规格更差，不是更好。

### 38.3 结论三：与 §32 的不对称，逐条

先列能复用的，因为它们正是"这件事看起来只差一节"的来源：

| 件 | 在 §32 里的位置 | 审批侧能不能原样用 |
|---|---|---|
| 设备表（在册即够格） | §32.1 第一行、§9 名册 | 能。判据同一份。 |
| 推送令牌与 APNs 通道 | §28.3、§28.5 | 能。载荷、限流、失败即吞都不用改。 |
| 进程内认领（持有宿主 waterfall 的 promise） | §11.2 的 open 认领 | 能。审批认领本来就是同一张认领表。 |
| 单一定时器 + 单一幂等释放入口 | §32.5、§11.5 的 `withdraw` / `withdrawAll` | 能。不需要新造。 |
| 桥卸载即释放、不落盘 | §32.1 末、§11.5 | 能。 |

不能复用的一共五条，每一条单独就足以否掉这次对称：

1. **审批没有 `expiresAt`，提问有。** §11.1 的 timed ask 把宿主的绝对 deadline 换算成 `question.request.expiresAt` 发出去；审批侧 §19.3c 明说 wire 上没有这个字段，§19.5 也拒绝加。所以 T 在手机上**不可见**：客户端既不能倒计时，也不能判断手上这张卡是否还活着，只能靠 `approval-unknown` 事后知道。§32 敢把 T 做成"桥自己的常量、不出现在帧里"（§32.2 写死），正是因为有宿主自己的 `expiresAt` 兜底；审批没有兜底。
2. **审批没有对账方法，提问有 `question.list`。** §24 的 `question.list` 让客户端的**既有动作**（每条新 socket 读一次、深链落地再读一次，§24.3、§24.6）自动兑现离线认领的收益——这正是 §32.6 能说"客户端一行不改也受益"的全部理由。审批侧唯一的路是新连接上声明 `approvals.v1` 时的那**一次**重放（§19.2），没有读、没有重试、没有"我漏了哪些"。**没有对账 = 错过一次就是永久错过**；而 §32 的全部容错（通知被限流丢掉、APNs 410 清令牌、App 被挂起）都建立在"回来读一次事实"上。
3. **代价的付出方不是同一个人。** §32.4 把"宿主 agent 最多白等 T"写死在规格里并被接受，因为提问的代价由**agent 自己的等待**支付（阻塞式提问本来就没有宿主 deadline，它一直在等）。审批的等待**已经**被宿主 120 秒封顶，而"沉默即拒绝"是给它的安全承诺。加 T 是给同一个等待二次定价，且定价的人不是等的那个人。
4. **§11.5 的 60 秒宽限对审批明说不适用。** §11.5 第四条原话写着"审批不拿窗口"：最后一部手机离开时 `approval.request` 仍然立刻判为放弃，"因为审批背后是 agent 自己的等待"。所以审批侧到今天为止连一次最小的让路都没有过；提案要的比那个"最小"大一个数量级。
5. **§32 是单边，审批做不到单边。** §32.7 第三条把提问定义成任何时刻只有一边能看到（T 内手机、T 外宿主）。审批反过来：手机侧从头到尾没见过这张卡（没有对账，见第 2 条），而桌面侧在 T 之内看到的是"没有审批"还是"审批在别处"——协议里没有这个状态可以表达，也不该要求桌面客户端去懂它。

还有一条不属于"不对称"但同向：**提问可以"跳过"，审批只能"批/拒"。** §11.4 记过客户端可以跳过一道题、把整批收起而不发任何帧；审批没有这种退化形态（`allowed-once` / `rejected` 二选一，且不允许不答）。所以 T 在提问上买到的是"多一次机会"，在审批上买到的是"多一次要么批要么拒的机会"，而它的成本是确定的。

### 38.4 零新增：能力名、方法、主题、`minor`

**判断：零新增。** 不新增能力名、方法、主题、错误码与 `st` 取值；`hello.r.minor` 不动，`proto` 仍为 `1`。

判据照 §32.6 那一条，只问一句：**客户端看到这个名字，会不会换一条代码路径？** 本节的答案是"没有那条路径可换"——线上没有新帧、新字段、新时机，桥在 `pairedClients === 0` 时仍然 `next()`，通知仍然只在"认领成功且确实发出第一帧"之后才发（§28.5）。一个名字若换来的是零行代码变更，它就不是能力，是握手噪声（§13.1、§21.6、§32.6 同一判据）。

`hello.r.minor` 同理不动：没有新的握手读数就不抬 minor（§22、§26 的先例）。**零新增就是本次的交付形态**，不是"先把名分留好，以后再填"。

### 38.5 兼容三档

| 组合 | 行为 |
|---|---|
| **老客户端 + 新桥** | 线上逐字节不变。审批仍按 §3：无人认领就 `unavailable`，两分钟内有人认领就广播，声明 `approvals.v1` 就在新连接上补一次重放（§19.2）。 |
| **新客户端 + 老桥** | 逐字节等于今天。`pairedClients === 0` 时老桥仍然 `next()`，那条只在认领投递之后才发的 `st:"approval"` 通知也就不会因为手机离线而出现；客户端不需要任何探测式降级——它读不到卡就是"没有卡"。 |
| **新客户端 + 新桥** | 逐字节等于"老客户端 + 新桥"。本节没有给任何客户端多一条可读事实，三档在审批面上收敛成一档。 |

收敛成一档就是本节的验收面：三行行为相同，不是"看起来一样"，而是**没有任何一个字节因客户端版本而不同**。这顺带说明"零新增"不是偷懒——一个不改任何客户端行为的变化，本来就不该在兼容表里占三行不同的内容。

### 38.6 桥侧实现清单（本卡零改动）

包：`dsh-web/packages/dsh-remote-bridge`（local1 上的 `/home/zcl/code/dsh-web/packages/dsh-remote-bridge`）。**本卡不改它一个字节**，也不读它——它是另一台机器上的另一个包。

| 项 | 结论 |
|---|---|
| 常量 | **零个新增**。提问侧早期的离线窗口常量已于 2026-11-07 随 §32 修订退役；审批侧同样不设任何离线窗口常量。 |
| 判定 | **不改**。审批认领点的 `pairedClients === 0` → `next()` 原样保留（§32 的决策记录把提问认领点指在 `src/core/hub.ts`；审批的认领分支在同一模块，本卡没有读它，所以不写行号）。§11.5 的 60 秒宽限继续只对提问开。 |
| 推送 | **不改**。`st:"approval"` 的触发点仍是"认领成功且确实发出第一帧"（§28.5），`st` 码表仍是四个值。 |
| 方法、主题、错误码 | **零新增**。§2 的方法表与 §3 的主题表一字不动。 |
| 名册 schema | **不动**，仍是 §37.3 的 4。 |

**要补的是负向断言，不是实现。** 下面四条今天就应该绿；它们锁住的是本节的结论，不是新行为。

1. **离线不认领审批**：没有任何已配对连接在线、且设备表里存在"仍在册 + 登记过令牌"的设备时，`approval.request` 仍然走 `next()`，认领表里不留这一项。
2. **离线不发审批推送**：同一条件下不产生 `st:"approval"` 的通知；通知的触发判据仍是"投递数 > 0 之后"，不是"事件到达"。
3. **审批路径上没有定时器**：对 `approval` 的认领登记不得创建任何定时器（`dispose()` 之前对审批侧的定时器计数为 0，或在认领对象上断言没有到期字段）。这一条必须与 §32 的提问认领表**分开断言**，否则将来复用同一张表会悄悄给审批带上 T。
4. **握手字节不变**：`hello.r` 与 `hello.r.capabilities` 与本节之前逐字节相同（已有回归测试，本节把它点名为本结论的哨兵）。

**重开这条决策的入场券**（三条缺一不可）：① 宿主侧审批 deadline 变成可配、且 wire 上能发出绝对时刻（即推翻 §19.5 的两个拒绝）；② 有一个审批侧的对账方法；③ 有一个"人现在在哪台设备前"的判据，且不是"登记过令牌"。三条都不满足时重开，只会得到本节已经否掉的那几个备选。

### 38.7 被否的备选与它们的代价

| 备选 | 它买到什么 | 代价 | 为什么不选 |
|---|---|---|---|
| **A. 照抄 §32，T = 10 分钟** | 手机在人裤兜里、App 被挂起时，通知能叫醒一次作答 | agent 多等最多 10 分钟；且 10 分钟 > 120 秒，手机上那张卡在宿主判定之后仍然显示着，作答只会拿回 `approval-unknown` | 把"沉默即拒绝"变成"沉默即稍后"，而且**必然**撞上已死的卡。否。 |
| **B. T = 90 秒（120 秒的真子集）** | 同一时刻，但压在预算之内，不延长 agent 的等待 | 桌面窗口从 120 秒缩到 30 秒，而且**每一次**审批都如此，无论手机在不在手边 | 拿"登记过令牌"当"人在手机前"。收益只出现在人正握着手机的那一小段，成本恒定地落在每一次桌面回答上。否。 |
| **C. 不认领，只补一条 `st:"approval"` 推送** | 人在 Mac 附近时更快知道有审批 | 点开落到会话页，那里没有审批卡（桥没持有它），用户看到的是一件已经不存在的东西；要让客户端区分"桥持有"与"桥没持有"，就得加 `st` 取值或新能力名 | 要么是假警报，要么为了不说谎而新增线路词汇。两者都比不做差。否。 |
| **D. 把宿主的 120 秒改长** | 真正解决问题——给手机一个它装得下的窗口 | 改的是 harness 的审批预算，不是协议；牵涉每个宿主的每次工具调用，也会改写"agent 卡住多久"的上限 | 这是宿主的决策，不是 `dsh-remote-bridge` 的决策。真要走，先改宿主与 §3 / §19，再回来按 §38.6 入场券 ① 重开本节。否。 |
| **E. 双边可见（桌面与手机同时可答）** | 谁在哪儿就在哪儿答 | §32.7 第三条已经为提问否过一次：没有结算通道——谁先答算数、另一边怎么消失。审批侧更糟，它连对账方法都没有 | 同一个坑，第二次。否。 |
| **F. 通知里带批/拒按钮** | 一步到位，连 App 都不用打开 | §28.9 末条已否：需要通知扩展与一条能脱离主进程的答复路径，也就必然要动 §3 的认领 | 已否，理由不变。否。 |

### 38.8 已知限制

- **手机仍然批不了审批。** 这条洞原样留着：本节只把它从"待定"变成"已定"，并没有缩小它。能批的场景仍然只有两个——人在 Mac 前，或者手机在线且 App 在前台。
- **结论依赖宿主的行为，而宿主不在本仓。** 世界 A / 世界 B 的判定要读 `dsh-web` 的审批认领路径；本卡没有读（另一台机器上的另一个包），所以本节把结论写成对两种世界都成立的形式，代价是它没有留下"宿主实际属于哪一类"的记录。这条留给真正去用 §38.6 入场券 ① 的那张卡。
- **"人不在这里"这个事实仍然不可表达。** §28.8 那个洞的根因不是缺一个窗口，是协议没有"人在哪"的判据。只要这条不变，任何形式的代认领都只能在"登记过令牌"上押注——§38.7 的 B 被否，是这条的推论，不是本节另立的判断。
- **三处历史正文一个字都没改。** 加在 §3、§28.8、§32.7 的三行标注都是"维持"或"结案"。若将来重开，取代关系要新写一节，并在那三行旁边补"由 §NN 取代"；改写它们不在任何一次变更的授权范围内。

本节的取舍与被否的备选见[决策记录](../.agents/notes/implemented/architecture/2026-11-06-approval-offline-claim-declined.md)。
---

## 39. 工具结果按路径取图（2026-11-10，独立变更）

状态：**追加**。不改 §1–§38 的任何信封字段、既有方法名、主题名、既有错误码与既有能力名；不新增主题。本次追加一个能力名 `session.attachment.path.v1`、一个只读方法 `session.attachment.path`（常量 `METHOD_SESSION_ATTACHMENT_PATH`），以及三个按路径取图专用的拒绝码（`path-not-in-session`、`not-found`、`not-an-image`）。`proto` 仍为 `1`，宿主 `hello.r.minor` 由 `21` 抬到 `22`。

动机：§10.2 的 `session.attachment`按 `attachmentId` 取回已登记进附件表的图片，但会话里还有两类只带宿主绝对路径、没有 `attachmentId` 的图片——一是消息体里被 harness offload 出去的图片占位符（[`OffloadedImage.swift`](../ios/Sources/RemoteKit/OffloadedImage.swift) 头注释第 10–16 行），二是持久工具结果里的 `ImageRef.path`（[`ToolCard.swift`](../ios/Sources/RemoteKit/ToolCard.swift) 第 132–146 行，即桥已经画进 `ToolBlock.image` 的那些值）。此前手机端拿不到它们的字节，只能画成一行文件名芯片。本节补齐按路径取回这两类图片字节的只读通道，并以会话自算白名单锁死文件读取边界。取舍与被否的备选见[决策记录](../.agents/notes/implemented/architecture/2026-11-10-image-by-path-method.md)。

### 39.1 能力与 minor

| 项 | 约定 |
|---|---|
| 能力名 | `session.attachment.path.v1` |
| 方法名 | `session.attachment.path`（常量 `METHOD_SESSION_ATTACHMENT_PATH`） |
| 宿主公告处 | `hello.r.capabilities` 末尾追加 `session.attachment.path.v1`，既有项位置不动 |
| 客户端声明处 | **不声明**：本方法不做门控，声明对线上行为没有影响；客户端以宿主公告为唯一判据，`hello` 逐字节不变 |
| `hello.r.minor` | 由 `21` 抬到 `22`（加能力名的既有先例：§12、§16、§21.1） |
| `proto` | 仍为 `1` |
| 新主题 | 无 |

**能力名只做公告，不做桥侧门控**（与 §18 `session.history.deep` 同例，见 §18.5）：

- `session.attachment.path.v1` 只做公告；方法本身对每个已配对连接开放。能力名决定客户端要不要露出取图能力，不决定桥放不放行。
- 客户端在 `hello.r.capabilities` 里看到 `session.attachment.path.v1` 才发起取图；未见公告时**一帧都不发**，保持今天的芯片外观。

### 39.2 方法 `session.attachment.path`

请求 `{sessionId, path}`（信封 `{t:"req", id, m:"session.attachment.path", p:{sessionId, path}}`）：

| 字段 | 类型 | 约束 |
|---|---|---|
| `sessionId` | `string` | 必填，非空；目标会话 id |
| `path` | `string` | 必填；必须是绝对路径，且必须与该会话白名单里的某一项**逐字节相等** |

成功响应 `r = {image:{path, mediaType?, bytes?, width?, height?, name?}, data:"<base64，无 data: 前缀>"}`：

| 字段 | 类型 | 约定 |
|---|---|---|
| `image.path` | `string` | 命中的白名单绝对路径，原样返回 |
| `image.mediaType` | `string?` | 按文件头魔数判定的 MIME（`image/png` / `image/jpeg` / `image/webp` / `image/gif`）或持久记录里的已知值 |
| `image.bytes` | `number?` | 原始文件字节数；字段名以 `ImageRef` 为准：**是 `bytes`，不是 `byteSize`**（与 §10.2 第 337 行一致） |
| `image.width` | `number?` | 像素宽度（已知时给出） |
| `image.height` | `number?` | 像素高度（已知时给出） |
| `image.name` | `string?` | 文件名（可选） |
| `data` | `string` | 标准 base64 编码的图片原始字节，**无 `data:` 前缀**（照 §10.2 第 332 行） |

错误码（拒绝帧 `{t:"res", id, ok:false, e:{code, msg}}`）：

| 错误码 | 分类 | 触发条件 |
|---|---|---|
| `invalid-args` | 既有码 | 缺 `sessionId` 或 `path`，或 `path` 非绝对路径 |
| `unknown-session` | 既有码 | `sessionId` 指向的会话不存在（沿用既有码） |
| `path-not-in-session` | 新码 | `path` 不在该会话的自算白名单中 |
| `not-found` | 新码 | 白名单里有该 `path`，但磁盘上文件已不在 |
| `not-an-image` | 新码 | 文件头魔数不是 png / jpeg / webp / gif 四种之一 |
| `frame-too-large` | 既有码 | 编码后的应答帧超过 `MAX_FRAME_BYTES`（沿用 §10.2 第 335 行既有语义与既有码） |

- **缓存**：桥**不加缓存**，每次直取（照 §10.2 第 334 行）。

### 39.3 路径白名单（规范的一部分）

白名单是本方法安全边界的核心，属于规范的一部分，不是桥的内部实现细节：

- **计算归属与唯一输入**：白名单由桥按会话自己算，输入**只有**该会话自己的持久 transcript，来源恰好两处——
  1. **消息体里的 offload 占位符**：`<path>…</path>` 紧跟 `<type>image</type>`（语法见 [`Remote/Sources/RemoteKit/OffloadedImage.swift`](../ios/Sources/RemoteKit/OffloadedImage.swift) 头注释第 10–16 行）；
  2. **持久工具结果里的 `ImageRef.path`**：也就是桥已经画进 `ToolBlock.image` 的那些值（结构见 [`Remote/Sources/RemoteKit/ToolCard.swift`](../ios/Sources/RemoteKit/ToolCard.swift) 第 132–146 行）。
- **四不原则**：**不接受客户端自选路径，不接受列目录，不跨会话，不读白名单之外的文件。**
  - 为什么不接受客户端任意路径：已配对连接代表手机持有配对凭据，但桥进程以宿主用户身份运行在宿主文件系统上；若允许客户端任意传宿主路径，一条取图方法就会退化成任意宿主文件读取原语（可顺着符号链接或绝对路径读走私钥、配置或跨会话产物）。把白名单收敛到「该会话持久 transcript 里已经出现过的那两类图片路径」，保证手机只能取回这场会话本来就已经向它披露过存在性的那几张图。
- **判定顺序（严格按序执行，前一步不过即停）**：
  1. **逐字节相等**：请求的 `path` 必须与该会话白名单中的某一项逐字节相等（未命中即回 `path-not-in-session`）；
  2. **`realpath()` 解析校验**：对磁盘目标执行 `realpath()`，解析结果仍须逐字节等于该字符串（文件不存在回 `not-found`；解析结果与该字符串不等说明途经符号链接跳出了原路径，回 `path-not-in-session`）；
  3. **常规文件检查**：目标必须是常规文件（`isFile()`，非目录、非设备、非 fifo）；
  4. **文件头魔数检查**：文件头魔数必须是 `png` / `jpeg` / `webp` / `gif` 之一，**扩展名不作数**（不匹配即回 `not-an-image`）。

### 39.4 帧预算与超限

- §10.2 第 323 行的 **6 MiB** 是 `session.prompt` **上传**单个附件的 base64 文本上限，不约束本方法的下行读取；本方法的唯一体积上限是 §1 的整帧上限 `MAX_FRAME_BYTES`（10 MiB，10485760 UTF-8 字节）。
- 编码后的整条应答帧若超过 `MAX_FRAME_BYTES`，桥不拆帧、不压缩图片，直接按 §10.2 第 335 行的既有语义回 `frame-too-large`；客户端保留原芯片/占位展示，不得当作该条目不存在。
- 桥侧**不加缓存**（照 §10.2 第 334 行）：宿主磁盘上的图片文件可能被覆盖或清理，每次请求都重新走 §39.3 的白名单与四步判定并直取磁盘字节。

### 39.5 兼容三档

| 组合 | 行为 |
|---|---|
| **老桥 + 新端** | 旧宿主没有这个方法（`hello.r.capabilities` 不含 `session.attachment.path.v1`）→ 客户端**一帧都不发**，保持今天的芯片外观、不报失败 |
| **新桥 + 老端** | 老客户端不调 `session.attachment.path` → **一帧都不发**；`hello.r.minor` 升为 `22`、`capabilities` 多一项，老客户端按既有规则忽略未知能力名 |
| **新桥 + 新端** | 宿主在 `hello.r.capabilities` 公告 `session.attachment.path.v1`（客户端 `hello` 逐字节不变）；客户端对命中两处来源的宿主绝对路径按需调用 `session.attachment.path` 取回像素并渲染；两边互不知情时线上逐字节不变 |

### 39.6 本次**未**做

- **不改 `session.attachment`（§10.2）**：按 `attachmentId` 取图的既有方法、请求与响应形状、错误码保持原样，两条方法按各自键空间平行存在。
- **不接受目录遍历、通配符或相对路径**：请求里的 `path` 只认绝对路径且必须逐字节命中会话白名单。
- **不做桥侧图片转码、缩放或缓存**：桥原样读出字节并 base64 编码，不改分辨率，不在内存里留副本。
- **不做主动推送**：图片字节不在 `session.snapshot` 或 `session.delta` 里内联下发，始终由客户端按需拉取。

### 39.7 已知限制

- **受 10 MiB 整帧上限约束**：base64 膨胀约 4/3，因此原始文件接近或超过约 7.5 MiB 的大图在编码后会撞上 `MAX_FRAME_BYTES` 并返回 `frame-too-large`，手机端对此类大图仍退回芯片外观。
- **文件生命周期归宿主磁盘**：offload 图片或工具产物常落在临时目录（如 `/tmp`、`/var/tmp`）或工作区目录下，宿主清理或移动文件后，白名单里虽仍有记录，但取图会收到 `not-found`。
- **`realpath()` 要求路径不含符号链接跳变**：宿主是 Linux，`/tmp` 与工作区路径在宿主上通常 `realpath()` 等于自身；真正会被拦下的是「transcript 里记的是符号链接形式、或文件被换成指向他处的符号链接」这一类漂移，此时按 §39.3 判定顺序第 2 步拒绝，回的是路径白名单拒绝码 `path-not-in-session` 而不是 `not-found`。
- **非宿主绝对路径的图片引用不在本方法射程内**：实测 `local1` 的 80 个会话里共有 3709 个 `<path>` 占位符，其中一类是插件命名空间（例如来自 `browser_screenshot` 的 `<path>browser-view:screenshot/FEEC6A33F8ACF74025AA7DF47C831841.png</path>`），在宿主磁盘（`~/.dsh`、`~/.cache`、`/tmp`、`~/code`）上没有同名文件，桥既不能解析也不能读它。对此类引用的三层边界：
  1. 请求侧照 §39.2 先判绝对路径，这类非 `/` 开头的名字直接回 `invalid-args`；
  2. 客户端据此**不发请求**（只有以 `/` 开头的路径才进取图队列，见 [`ToolImage.swift`](../ios/Sources/RemoteKit/ToolImage.swift) 的 `ToolImageBook.isRequestable`），这类行保持今天的芯片外观，不画任何失败句；
  3. 要让这类截图可看，需要拥有该命名空间的插件自己把字节交出来，那是另一条变更，不在本节。

---

## 40. Android / FCM 推送扩展（2026-12-24，独立变更）

状态：**追加**。不改 §1–§39 的信封、方法名、主题名、错误码与 APNs 字段语义；新增能力名 `push.fcm.v1`，`push.register` 追加可选键 `platform`。宿主 `hello.r.minor` 由 **22** 提到 **23**，`proto` 仍为 1。

动机是平台事实：§28 的 `deviceToken` 是 APNs 十六进制令牌，FCM registration token 是另一种不透明字符串。把 FCM token 小写化或 hex 化后塞进旧字段会生成一条看似成功、实际不可投递的登记，因此 Android 必须显式分流。

### 40.1 能力与兼容三档

- Android 客户端在 `hello.cap` 的既有能力末尾追加 `push.fcm.v1`。只有 `hello.r.capabilities` 同时公告该能力，才允许发送 Android 形态的 `push.register`。
- **老桥 + 新 Android**：没有 `push.fcm.v1`，客户端一帧都不发，远程推送显示为未提供；WebSocket、本地通知与其它能力不受影响。
- **新桥 + 老客户端**：未携带 `platform` 的 `push.register` 逐字按 `platform=ios` 解释，APNs 校验、存储与投递不变。
- **新桥 + 新 Android**：登记被接受仍只表示设备行已写入，不表示 Firebase 已配置或某条通知已经送达。

### 40.2 `push.register` 的 Android 形态

```json
{"deviceToken":"<FCM opaque token>","environment":"production",
 "bundle":"dev.dsh.whale","platform":"android",
 "locale":"zh-CN","relayToken":"<可选，沿用 §36>"}
```

| 键 | Android 约定 |
|---|---|
| `platform` | 精确为 `android`；缺席仍是旧 iOS 请求 |
| `deviceToken` | 1–4096 UTF-8 字节，非空且无空白/控制字符；不做 hex、大小写或前缀转换，不进日志 |
| `environment` | 固定 `production`；FCM 没有 APNs sandbox 语义 |
| `bundle` | Android `applicationId`；服务端配置了对应应用 ID 时必须精确匹配 |
| `liveActivityTokens` | 必须缺席；Android 实况通知不是 APNs Live Activity |
| `locale` / `relayToken` | 沿用 §28 / §36 |

校验失败仍回 `invalid-args` 且设备表一个字节都不写；写盘失败仍回 `internal`。同一设备重复登记覆盖旧令牌，令牌轮换仍不需要新方法。

### 40.3 FCM 载荷与隐私

Android 使用 Firebase HTTP v1 的 **data-only** 消息，不使用会由系统直接生成另一张通知的 `notification` 块。`message.data` 的值都是字符串：

| 键 | 含义 |
|---|---|
| `s` | 会话 id，逐字 |
| `st` | `turn-end` / `turn-error` / `question` / `approval` |
| `url` | `whale://session/<sessionId>` |
| `w` | 可选工作区短名 |
| `title` | 会话名；取不到时用固定中性标题 |
| `body` | 与 §28.4 相同的固定状态文案 |

用户消息、助手回答、思考、问题正文与选项、审批自由文本、工具名/参数/结果、路径、命令和代码一律不进 FCM。Android `android.priority=HIGH`、`time_to_live=30s`；去重、限流、丢弃与不补发沿用 §28 与 §36。

远程推送仍然只是提示。由于载荷不含 approval/question 的内部 ID，Android 收到远程推送只导航到会话并读取事实，**不得**从通知直接结算；通知内允许一次/拒绝等操作只消费在线 WebSocket 已收到的完整卡片。

### 40.4 直连与中继分流

- 投递按每台设备的 `platform` 分流：iOS 行走 APNs，Android 行走 FCM；同一设备同一事件绝不双发。
- 直连时宿主分别持有 APNs 或 Firebase 服务账号凭据；中继时仍 POST `/v1/push/relay`，账户服务按设备行选择提供方。§36 的 relayToken 作用域与互斥规则不变。
- FCM HTTP v1 端点为 `/v1/projects/<project>/messages:send`；OAuth access token 仅在发送进程内缓存，服务账号私钥只读环境变量，不入库、不进日志、不下发客户端。
- Android 的 `live-activity` 中继请求回 `{ok:true,delivered:0}`；进行中会话的 Android 展示由本地 ongoing notification / 小组件承担，不伪造 APNs 实况卡。

### 40.5 失败与失效令牌

- FCM 明确返回 `UNREGISTERED` 或 `NOT_FOUND` 时删除该设备登记并计 `dead + 1`。
- 其它 400、401/403、429、5xx、网络错误和超时均计 `delivered: 0`，不删设备、不重试、不排队；异常不得阻塞既有 WebSocket 广播。
- 提供方未配置时登记可保存，实际 relay 请求按部署事实回 `503 NOT_CONFIGURED`；这不改变任何会话或配对功能。

### 40.6 账户服务与实现归属

- `POST /v1/push/devices` 使用同一 `platform=android` 形状；`fingerprint` 仍是配对公钥 SPKI 的 SHA-256 小写 hex。账户服务数据表已有 `platform` 列，本次不需要数据库迁移。
- Whale 本仓交付 Android 客户端与 `Server/go` FCM 中继。宿主侧 `dsh-remote-bridge` 位于 `dsh-web/packages/dsh-remote-bridge`，能力公告、设备名册与直连 FCM 必须在该仓按本节实现；本仓的交付不冒充这条外部链路已经端到端验收。

### 40.7 本次未做

- **不改 APNs / Live Activity 一线字段**，不为 Android 复用 `aps`。
- **不把 Firebase 私钥或 google-services 配置提交到公开仓**。
- **不新增推送主题、状态表、已读回执或离线审批语义**；§38 的结论不动。

---

## 41. 自适应传输架构与多路径契约入口（2026-12-25，独立追加）

状态：**追加 + 明确取代部分默认路由优先级**。不修改 §1–§40 的任何历史正文，不改冻结路径 `/ios/v1`，不改 `proto = 1`、既有信封类型、既有方法名、主题名与错误码语义；客户端从不只凭 `minor` 数字开启新传输行为。

### 41.1 配套规范与传输元数据入口

自适应传输的完整权威契约见配套文档 **[Whale 自适应传输与 P2P 直连契约 v1](./transport-p2p-v1.md)**（取舍记录见 [2026-12-25 架构决策](../.agents/notes/implemented/architecture/2026-12-25-p2p-transport-foundation.md)）。本节只做引用与兼容入口，避免把候选算法细节抄进冻结业务正文。

- **新传输能力名**：`transport.p2p.v1`。客户端在 `hello.cap` 声明、宿主在 `hello.r.capabilities` 返回；双向都出现（且会话已配对）才采纳结构化签名候选包与带内 `hello.r.transport` 快照并启用结构化候选的代次/能力管理。宿主只在完整实现该契约且直连 WebSocket 监听/候选发布可用时才公告。**本地 legacy `url`/`origin` 适配候选的 LAN/direct 优先选路不要求此能力**。
- **可选 `hello.r.transport` 对象**：携带 `version` / `hostIdentity` / `bootId` / `generation` / `issuedAt` / `expiresAt` / `candidates`（字段与线内校验规则见配套文档 §2–§4）。老客户端忽略该未知键；客户端只在客户端已声明、宿主 `capabilities` 同时公告 `transport.p2p.v1` 且 `hello.r.auth == "paired"` 时采用它，否则忽略。
- **代次与过期**：候选快照的 `(hostIdentity, bootId, generation, expiresAt)`、客户端本地 `networkGeneration` 与每条 socket 的 `connectionGeneration` 分属不同命名空间，不可互相比较；候选过期后不得发起新拨号，但已通过 `hello` 且心跳健康的既有连接不因此强制断开。
- **安全会话与同代续约补充契约**：`secure.session.v1` 每连接临时 ECDH + 已配对静态 P-256 transcript 签名、AES-256-GCM 双向加密、防重放、legacy 降级边界与 `readToken` 唯一加密下发 RPC `transport.rendezvous.v1` 见 **[secure.session.v1 安全会话契约](./transport-secure-v1.md)**；同代候选包租约续约（仅 `issuedAt`/`expiresAt`/`nonce`/`sig` 四个键可变、`generation` 与目录 epoch 不变）与 Bonjour/NSD/最近成功候选闭环规则见 [transport-p2p-v1](./transport-p2p-v1.md) §2.4、§5.5、§6.3。所有直连业务流量仍精确连接 `ws(s)://<authority>/ios/v1`。
- **`minor` 与路径**：本仓追加本节不替仓外桥指定合并后的 `hello.r.minor` 数字；外部桥实现合并时可按其序列顺提。所有直连业务流量仍精确连接 `ws(s)://<authority>/ios/v1`。

### 41.2 对 §37.7 与 §37.8 默认路由规则的取代范围

在采用本节自适应路由的客户端路由表上，**本节取代 §37.7 的默认候选排序**（“自建中继 → 另一后缀中继 → 局域网”）——这一默认顺序同时适用于本地 legacy `url`/`origin` 适配候选与结构化候选，**不以 `transport.p2p.v1` 能力交集为前提**。`transport.p2p.v1` 双向能力交集仅门控结构化签名候选与带内快照的采纳；旧桥缺少该能力时只是不采纳结构化候选，**绝不回退成 Relay 优先**：

1. 规范偏好层级为 **LAN（`tier = 0`）> WAN TCP（`tier = 1`）> WAN UDP / QUIC（`tier = 2`）> Relay（`tier = 3`）**。Relay 仅作最后保底；legacy 适配候选同样先拨直连/LAN、高层均失败或预算耗尽后才拨 Relay。已经处于 Relay 时保持业务不断，后台探测更优直连并在直连完成 `hello`、`paired` 鉴权与身份/元数据核对后按 §41.3 安全切换。
2. **能力未接入业务数据面则该层/该能力不可选用**：当前标准 QUIC 数据面未实现，`tier = 2` 不得被选用；`transport.quic.v1` 与 `transport.nat-hole-punch.v1` 只是保留名，**严禁公告**。本轮新增的 Go STUN 监听、客户端 UDP cookie/STUN 实验模块与仓外桥可选 UPnP/NAT-PMP/PCP 端口映射（默认 `transportNat = false`，产出被动 TCP WebSocket 候选）不等于 QUIC 或 NAT 打洞数据面；交换候选、端口映射租约或看到 NAT 来源端口都不等于打洞成功。
3. **§37.8 冷启动自造中继纪元的收窄**：未走本自适应路由的历史旧客户端仍按 §37.8 原文执行；已在本自适应路由表上的连接（含 legacy 适配候选构成的连接）在 Relay 已 live 时不再为了切到默认中继而拆链自造纪元，改用保持 Relay 在线的后台直连探测与 reconnect-style migration。
4. **继续保留的历史规则**：
   - §37.7 的地址类故障才切换候选、凭据类拒绝（指 `ok:false` 的 `unpaired` / `token-invalid` 与 HTTP 401/403，区别于下文 `hello` 成功 `auth:"unpaired"`，见 §41.3）不盲目轮询，以及中继地址准入与后缀派生校验在旧模式/中继候选上不变；
   - [2026-10-25 决策](../.agents/notes/implemented/architecture/2026-10-25-relay-first-addresses-and-failover.md) 中的显式 `-WhaleOrigin` / `DSH_REMOTE_ORIGIN` 最高优先、单次拨号预算和 vault 不擅自改写地址设定不变；
   - 本次只规定技术选路优先级，不改变既有中继权限与租约校验规则，也不引入新的订阅、计费或分发策略。

### 41.3 单活写入、未知写与旧格式兼容

- **reconnect-style migration（重连式迁移）与 `SingleActiveWriter`**：切换定义为 **probe `hello`（`paired`）+ 身份/元数据核对 → 写入门内原子切唯一 writer → 关闭旧 socket → 复用既有 Gap + `snapshot.since` 重连恢复**。预备直连在切换前只发 `hello` 探测，**不要求切换前拉取 `session.snapshot`，也不新增传输层 `realigning` 锁**。交接在串行写入门锁内一次性撤销旧租约（`close_old`）、递增 `writerGeneration`（`old + 1`）并授予新 socket 租约（`open_new`），同时把 `active` 切到新连接；锁外再关闭旧 socket 并发出连接 `Gap` 信号，由既有 `SessionStore`/`TranscriptController` 对齐路径拉取基线（满足 `session.snapshot.since.v1`、本地有基线游标且无重叠加载时用 `since` 游标，不可续传时回退整窗快照）。任意时刻至多一个连接持有有效 `WriterLease`（`connectionGeneration` + 单调 `writerGeneration`），目录 epoch 前进使旧验证转 `stale` 与模型约束见 [PeerRouteSelection.tla](../formal/tla/PeerRouteSelection.tla) 及配套文档 §8。**主动升级**额外要求冷却已结束、无在途业务写（`pendingWrite == 0`）且目标严格高于当前层级（线格式 `tier` 更小）。
- **未知写绝不重放，`not_sent` 才可补发**：业务写一旦交给 socket/传输层而未收到权威 `res`，结果即可能为 `unknown`；切换直连、回退 Relay 或重连后都**不得自动重发**（`session.prompt` 的会话内 `requestId` 与 `board.apply` 的单连接幂等键都不能证明跨 socket 盲重放安全）。只有被写入门在交给 socket 前拒绝（旧租约失效、`writerActive == false` 或 `socket.send` 未接受）而确定未发出的 `not_sent` 请求，才可由上层按既有重连补发策略补发。只读查询和基线快照可在新连接用新 `id` 重建。详见配套文档 §8.3 与 [动作安全决策记录](../.agents/notes/implemented/architecture/2026-11-06-intent-safety-tiers-and-readback-receipts.md)。
- **凭据失败（`hello` `ok:false` 的 `unpaired`/`token-invalid` 或 HTTP 401/403）与 `Live(paired:false)` 严格区分**：
  - **凭据失败（不是 `Live(paired:false)`）**：WebSocket Upgrade 被 HTTP 401/403 拒绝，或 Upgrade 通过（101）后 `hello` 返回协议拒绝信封 `ok:false` 且 `e.code` 为 `unpaired`/`token-invalid`，属于**凭据/配对失败**（iOS `LinkFailure.Kind.unauthorized`，`isAddressFault == false`；Android `CredentialCandidateException`）。冷拨时 Android 把该候选记入 `credentialFailedIds`、返回 `DialResult.CredentialFailed` 并置 `LinkState.Failed` 停止自动连接循环；iOS 走 `FailoverWalk.step` 的 `.held` 分支，不切换到 `OriginFailover` 下一候选（仅在原目标按既有退避重试至上限）。两端都不换着地址轮询发送同一坏令牌，也不会因此进入 `Live(paired:false)`。
  - **`hello` 成功但 `auth:"unpaired"` 的冷拨落 `Live(paired:false)`（仅供配对引导）**：Upgrade 通过且 `hello` 返回 **`ok:true`**、`r.auth == "unpaired"` 时，非升级探测的冷拨连接正常进入 `LinkState.Live(paired: false)`（iOS `dialAndHandshake`、Android `serveSession`）；显式配对引导也以此状态为起点。此时只放行未配对白名单 `hello`、`pair.begin`、`pair.finish`（及 `ping`/`pong`）——`pair.begin`/`pair.finish` 是配对引导方法而非普通业务写；普通业务写与业务基线要求 `paired == true`（Android `isLiveAndPaired`/写门 `writerActive`、iOS `activeSocketPairedAuth`），宿主对未配对白名单外方法在分派前一律回 `unpaired`。`Live(paired:false)` 不进入后台直连升级探测池（iOS 要求 `activeAuthenticated`，Android 只在 `currentPaired` 时启动 `upgradeProbeLoop`），不按地址故障轮询下一候选，`pair.finish` 取得新 `deviceToken` 后须重握手至 `auth == "paired"`（`Live(paired:true)`）才进入已配对业务。
  - **已配对路由与后台升级中的 `auth != "paired"`（规范硬门 + 进程内目标抑制）**：已配对直连路由与升级探测硬门要求 `hello.r.auth == "paired"`；探测得到 `auth == "unpaired"` 或凭据拒绝时绝不提交切换、不替换当前已 live 的已配对连接。`ok:false` 凭据拒绝与 HTTP 401/403 不得轮询其它候选继续发送同一坏令牌，`auth == "unpaired"` 目标结束本轮探测并避免无意义周期重探。源码实现：iOS `RouteRacer` 对 `.credential` 与 `.unpairedHello` 都发出 `.recordCredentialFailure(candidateId:)` 写入 `RouteBook.credentialFailedIds`、取消在途探测并终止本轮（分别为 `.credentialFailure` / `.unpairedHello` halt），不记地址失败；冷竞速重启与后台升级以 `excludedCandidateIds` 排除这些目标。Android `probeRaceCandidate` 对 `!outcome.paired && (!allowUnpairedBootstrap || candidate.source != "legacy")` 调用 `routeBook.recordCredentialFailure`、加入 `credentialFailedIds` 并返回 `Failed(CREDENTIAL)`（不记地址失败），`RouteRacer` 遇 `CREDENTIAL` 结束本轮返回 `CREDENTIAL_FAILED`，`dialBestCandidate` 与 `upgradeProbeLoop` 补记 `credentialFailedIds` 并由 `RouteSelection.select` 跳过。冷拨 legacy 引导的 `auth:"unpaired"` 仍按 §41 与配套契约 §7.3 落 `Live(paired:false)`。该抑制是进程内凭据集合而非物理删除持久地址；Android 对应集成测试已通过，iOS 与真机证据以 [transport-implementation-status](./transport-implementation-status.md) 的当前记录为准。
- **旧格式降级与能力门控范围**：

| 场景 | 必须行为 |
|---|---|
| 新客户端 + 旧桥（`hello.r.capabilities` 缺席或不含 `transport.p2p.v1`） | 忽略 `hello.r.transport`、不采纳结构化签名候选、不发未知传输方法；但本地 legacy `url`/`origin` 适配候选仍按 **LAN/direct 优先、Relay 最后**选路（不要求 `transport.p2p.v1`），legacy 直连候选握手只要求 `proto == 1` 与 `auth == "paired"` 并同样遵守单活 writer 与切换后基线恢复 |
| 旧客户端（`hello.cap` 不含 `transport.p2p.v1`） + 新宿主 | 新宿主照常服务冻结业务方法，不要求旧客户端提供候选/代次，旧客户端忽略 `hello.r.transport` |
| 旧二维码 `url`/`origin`、字符串地址列表或旧 `?token=` URL | 由本地兼容适配器映射成非线上序列化的候选视图（`source = "legacy"`；`url` 按地址范围映射 tier 0/1，官方后缀中继 `origin` 映射 tier 3），本地 `bundleGeneration = 0` 只限本地使用；旧 `?token=` 不得进入新候选或日志 |
| 未知候选枚举、`version` 不支持或 `tier` 校验失败 | 丢弃异常候选；无可用新候选时平滑回退已保存旧地址，不崩溃、不猜测直连地址 |

### 41.4 验收与未验收边界

本仓自动验证入口 [p2p-verification.yml](../.github/workflows/p2p-verification.yml) 已配置：`structure`（Bash 内建 glob/正则结构门禁）、`go`（`gofmt`、`go vet ./...`、`go test -race ./...`）、`ios`（`xcrun swift test` 与 `Whale.xcodeproj` generic `iphoneos` 无签名编译）、`android`（`testDebugUnitTest lintDebug`）、`network-integration`（Linux netns/veth/iptables 命名空间与真实 UDP socket 下 `WHALE_NAT_TEST=1` 跑 `TestNATNamespaceIntegration`）、`formal`（固定 `tla2tools`/`z3-solver` 跑含 `fixed_live` 与 `networkGeneration` 扩展的模型），并由 `verify`（`Verification gate`）统一要求选中 job 全 `success`、未选中 job 为 `skipped`。

源码现状已比早期“未实现”前进：两端 `BridgeClient` 均已接入 `RouteRacer`、`RouteBook`、本地 `networkGeneration`、WSEC/`securePinned`、加密 `transport.rendezvous.v1` 取 `readToken` 与 Bearer `GET` 候选拉取；iOS 已接入 Bonjour、多来源 `makeRouteCandidatePool` 与 `learnInbandTransport` 带内学习（但无名为 `RouteSelection.select` 的符号，冷竞速回退仍走 `OriginFailover`），Android 通过 `WhaleApplication` 接入 NSD 并走 `RouteSelection.select`；仓外 `dsh-web` 桥的 `src/core/connection.ts`、`src/core/secure-session.ts`、`src/host/rendezvous.ts` 与 `src/host/host-transport.ts` 也已有对应服务端实现。Go `relayservice` 本身不终止 WSEC，Rendezvous 可选 `RELAY_RENDEZVOUS_SNAPSHOT_PATH` 提供单写者 JSON 文件跨重启持久化（默认仍内存）。仓外桥 `tsgo` 类型检查在 `dsh-web` 仓而非本工作流；Android、Go、形式化、Linux NAT 与仓外桥已有分项 CI 证据，iOS 仍待有效 runner，跨仓互操作、真机与生产部署仍待物理验收。完整分层与跨栈偏差见 [transport-implementation-status](./transport-implementation-status.md)。

以下事项仍**未实现或未验收**，不得写成“已支持/已验收”：标准 QUIC 数据面与 tier 2 实跑；接入业务数据面的 TCP simultaneous-open 与 UDP NAT 打洞（`TcpPunchCoordinator`、`UdpPunchClient` 独立模块未接入 `BridgeClient` 主数据面，`simultaneous-open` 候选仍被服务端 `invalid-candidate` 拒绝）及真实运营商 CGNAT/对称 NAT/hairpin/IPv6-only 矩阵；零中断无缝 handover（当前是原子 writer 租约切换后走 Gap + `snapshot.since` 的 reconnect-style migration，存在短暂基线恢复窗口）；Rendezvous 多副本共享存储与 `accountservice` 会话 JWT 直读；外部桥 `transportDirect`（默认 `false`）、`transportMdns`/`transportNat`（均默认 `false`）在生产开启后的跨仓加密 RPC + `readToken` + HTTPS `GET` 端到端闭环；以及物理 iPhone 17 与 Android 真机跨网切换验收。此前终审发现的四项静态偏差已完成源码与文档修复，Android 与外部桥对应门禁已通过，iOS 对应证据仍待有效 runner；完整边界见 [配套契约 §12](./transport-p2p-v1.md#12-明确未验收边界) 与 [transport-implementation-status](./transport-implementation-status.md)。

---

### 41.5 已配对 AEAD 线路目录与双地址引导（独立可选扩展）

1. 双方仍使用 `proto=1` 和 `/ios/v1`。同时具备公网 WSS 入口和正在监听的私网 IPv4 转发器时，二维码可用 `wss://<host>/ios/v1#token=<一次性值>&lan=<经 URL 编码的 ws://私网IPv4:端口>`。手机本地解码；只接受规范的非回环私网字面量及 1–65535 端口，不接受用户信息、路径、查询和嵌套 fragment。无效提示忽略，不改变原公网地址。公网入口仍算入原有中继配额。
2. 非回环的现行手机连接在携带配对或设备凭据时优先使用原有文本 AEAD，直连探测也不能将令牌写入 URL 或升级头。公网必须用 WSS；普通私网 WS 可使用帧级 AEAD。旧的独立 WSEC 会话继续按原契约校验，不把两套握手叠加。
3. 客户端同时声明 `transport.p2p.v1` 与 `transport.routes.v1`，宿主仅在设备凭据已完成 AEAD 确认的连接上公告二者并返回 `hello.r.transport`。匿名、明文 Bearer、配对码 AEAD 和未选择该扩展的旧客户端均不获得该目录。`transport.routes.v1` 是同名只读 RPC，参数 `{}`，响应 `{transport}`；未声明或未能提供目录返回 `unknown-method`，未配对受原有 `unpaired` 门控。它不提供 `readToken`，不代替 `secure.session.v1`。
4. 目录使用[既有签名包](./transport-p2p-v1.md)的格式和验签域。首次仅在已确认设备身份的通道上接受经签名和 SPKI 摘要校验的身份；后续核对固定身份、启动 ID、代次与不可变投影。当前宿主签发 90 秒租约，内容相同且剩余超过 60 秒可复用。仅换有效期不撤销健康连接。目录失效或无法刷新时不采纳新地址，原连接仍需独立保活。
5. `自动` 按已有直连优先规则选路。`仅局域网` / `仅直连` / `仅中继` / `锁定当前地址` 约束冷拨、升级与回退，不能越界偷偷换线。仅约束当前客户端，停止或切换宿主后恢复自动；写操作在途时拒绝手动切线。界面分开展示建连耗时和加密目录请求往返耗时，二者均不是宿主内部网关耗时。

### 41.6 已认证会话内的并行路径 `transport.bond.v1`

本扩展仅取代 §41.4 中对本工作区**文本 AEAD 组合**无法承载业务打洞的描述。不改变签名包候选的允许集合、WSEC 的 `readToken` 条件或 `proto=1`。未协商时仍走原路；不公告保留的 `transport.quic.v1` 或 `transport.nat-hole-punch.v1`。

1. **协商**。双方有 §41.5 两个能力，手机校验签名目录和已配对身份，宿主配置可用格式的独立区域并确认设备 AEAD，才能协商第三个能力 `transport.bond.v1`。自动模式在活动 writer 上请求同名方法，`p={standby:boolean}`。已有获准公网回退的直连用 `true`，只预热区域并保留直连优先；已走中继时用 `false`，可同时打洞。固定地址和受限模式不新开这些路径。每连接仅开一次，`r={key,edges:[{origin,slot,phone,match?}]}`，最多三区。`key`、`slot`、`phone`、宿主私有 `host` 票据均独立生成 32 随机字节，无填充 base64url。区域只接收本区槽与配对观测票据，不接收 `key`、设备 token 或应用明文。

2. **会合**。宿主 WSS 以 `whale.edge.v1` 子协议在区域 `/ios/v1` 发送首帧 `{secret,slot,phone,host}`，`ready` 后可转发。可选 `match` 为公网 IPv4 和非特权端口；只接受接入后 30 秒内的两份票据。两侧向同一观测器发送 `WM1.<base64url(SHA256(票据文本))>`。UDP 收到 `WC1.<cookie>` 后在原包追加 `.<cookie>` 再发，cookie 与来址绑定；TCP 以 LF 分行。观测器只认实际源地址，双方就绪才返回 `WA1.<tag>.<对端IPv4:端口>`，tag 为 HMAC-SHA256（密钥为本方票据文本，消息为 `udp.` 或 `tcp.` 加地址）的前 16 字节转 base64url。双方验证后 UDP 沿用同一 socket，TCP 结束观测连接并从同一源端口主动拨出，不开放被动监听。只通过本次会话探活后才选用。

3. **线格式**。以确认的设备 AEAD 会话发出的完整密文文本为 `body`，不再加密第二次。`W1.<type>.<n>.<tag>.<body>`；`d` 为数据、`a` 为单帧收据、`p/r` 为探测/应答，其余三种 body 为空并保留末尾点。tag 为完整 HMAC-SHA256 转 base64url，密钥为 `key` 解码的 32 字节，输入为 UTF-8 `C.<type>.<n>.<body>`（手机）或 `H.<type>.<n>.<body>`（宿主）。探测号与各方向从 1 开始的数据序号分开。主 WebSocket 首个有效封包激活复用；同一密钥仅用于这条逻辑连接。UDP 单包 ≤1200 字节，TCP 每行 ≤65536 字节，边缘和原 WSS 单帧 ≤10 MiB。

4. **区域数据面**。HTTPS `/ios/v1`，`Authorization: Bearer <slot>`，GET 长轮询接收，POST 单个密文包。无重定向。Go 支持标准 TLS 1.3 + HTTP/3（QUIC）；iOS 系统 URLSession 与 Android 14+ HttpEngine 可协商 HTTP/3，也可走兼容 HTTPS，Android 12–13 走后者。这不是手机直接向宿主拨 QUIC，也不是 HTTP/3 WebSocket。仅有探测成功、具备系统 API 或有 `Alt-Svc` 均不算协商证明。

5. **切换**。已验证路径按往返时间、包长、冷却和直连优先策略选取。接收窗口 256，待确认与乱序数据合计限 24 MiB，重复序号只确认不投递；未确认时在同会话内持续补送同一密文；单个回执超过等待窗只触发改走仍可用的已认证路径或继续补送，不得据此关闭仍然存活的会话。只有窗口或资源边界耗尽、基础连接失活、策略关闭或显式吊销才结束并走原恢复。路径异常时可保留一份 writer 和订阅；主站失联且备路尚在预热时宿主最多额外等待 3 秒。跨连接升级仍须避开挂起请求；业务结果未知时不重放。界面线路以最近业务确认的承载为准，不把探测当直连。多区槽不是共享鉴权数据库，全部路径失效、策略关闭、吊销及宿主重启不承诺零中断。部署与复跑见[边缘服务](../Server/edge/README.md)。

### 41.7 手机与宿主同机监听端的直连 QUIC（独立增量）

这一节扩展 §41.6 的 `transport.bond.v1`，取代「必须配置区域」作为开通并行路径的唯一前置条件。它不修改 §41.4 的旧签名候选格式和 WSEC 门；`transport.quic.v1` 不会混用为本扩展的能力名。

1. 使用 §41.5 的设备 AEAD 与签名目录，且双方声明 `transport.bond.v1` 和 `transport.direct-quic.v1`。宿主只有在同机 UDP 监听完成、证书匹配且有注册容量时才可回显后者。客户端在请求里增加 `direct:true`；响应可有 `direct:{origin,slot}`，原 `edges` 可为空。`origin` 是 HTTPS 规范源，端口默认 443，必须使用有效受信 TLS 证书。`slot` 为独立随机 32 字节无填充 base64url 值，仅用于对接本连接，不是配对凭据。不得在 URL、日志或跨宿主缓存中保存。
2. 宿主以私有管道管理本机 Go 子进程，直连流量不经过区域服务。TLS 1.3，禁用 0-RTT。iOS 用系统原生 QUIC 双向流，ALPN `whale-v1`。Android 在系统 S 扩展 ≥7 时走单条 HTTP/3 双向流：`POST /ios/v1`，无 Cookie、Authorization、查询和跨站跳转，需先得到 `200`、`Whale-Direct: whale-v1` 并核实实际协商的 `h3`。区域 HTTPS 长轮询和 TCP 不是直连 QUIC。
3. 客户端核实证书、域名和 ALPN 后发送 UTF-8 `WQ1 /ios/v1 <slot>` 加 LF，服务端核对槽、拒绝重复占用后返回 `WQ1 OK` 加 LF。此后每行一个 §41.6 的 `W1` 认证包。只有通过往返认证的路径可调度，诊断标签按业务收据更新。停止会话撤销槽。证书错误、端口不可达、系统不支持或子进程退出，保留其他可用路径。手机不链接 Go 或第三方传输栈。
4. 这是已配对会话的直接传输，不免除 WSS 引导，不把普通 UDP 打洞的地址当作 QUIC 入口。部署、端口与跨仓复跑见[宿主直连](../Server/edge/README.md)。

### 41.8 Rendezvous 多副本共享存储

保持已签名 PUT、Bearer GET、读取令牌门和响应语义不变。共享模式下租约、已验证目录、读取令牌摘要、代次、nonce 和 Rendezvous 限流在同一 PostgreSQL 写主库；同宿主发布按事务排序，撤销和移除记录同时提交，读取每次查库并重新验证有效记录。无法读取或提交不得改用旧内存或本地文件。单机 SQLite + 可选快照与该模式互斥。不复制存活套接字、账号状态或传输会话。详见[中继部署](../Server/go/README.md)。

### 41.9 扫码后的自动加密直连 `transport.auto-direct.v1`

这是 §41.6 的可选承载，不是 QUIC，不启用保留的签名目录 UDP 候选。与 §41.7 的直连 QUIC、区域服务和网关映射相互独立。它只需要已有的中继入口和两端支持，不要求开启 `lanBind`、安装额外进程、申请证书或预设端口。

1. **引导**。继续使用 §41.5 的公网 WSS 配对码。有无 `&lan=` 均可，只有公网地址的标准 `/ios/v1#token=…` 也是有效引导，自建中继不依靠官方域名来识别。扫码本身不触发探测。手机在已配对设备 AEAD 上验证签名目录（候选可为空），自动选择、非固定地址且活动路径为中继时，才可请求自动直连。双方须声明 `transport.p2p.v1`、`transport.routes.v1`、`transport.bond.v1` 和 `transport.auto-direct.v1`。未协商时按旧协议使用原连接。
2. **策略**。宿主进程 `DSH_REMOTE_AUTO_DIRECT` 未设置或 `all` 时按局域网、原生公网 IPv6、公网 IPv4 顺序尝试；`lan` 仅允许局域网，`off` 或无法识别的非空值禁用此扩展。受限路线不会借自动路径绕过限制。以 `transport.bond.v1` 请求 `{standby:false,auto:true}`，可同时带 §41.7 的 `direct`。返回 §41.6 的 `key`、`edges`（可为空）及 `auto:"lan"|"all"`。先在主连接确认 `W1`，再用同一个方法发送 `{exchange:{kind,ip?,port?}}`；不重复发密钥或建立第二个 writer。
3. **地址交换**。每连接每种 `kind` 的有效申请间隔至少 5 秒，不可用时返回空对象。成功返回随机的 `slot`（16 字节，22 个无填充 base64url 字符）、端口和地址。只允许字面量 IP 与 1024–65535 端口。候选、槽和观测均限本次连接，禁止作为凭据、持久地址或日志字段。
   - `lan` 请求不带地址。宿主临时绑定 UDP4，提供最多 8 个私网 `addresses`。手机仅选择本地同子网的非广播主机；宿主不按请求向任意内网端点拨号，仅接受同网段、含正确槽且通过本会话 `W1.p` 认证的首包。
   - `v6` 双方在选定的公网 IPv6 上绑定临时端口，通过已认证连接交换 `{ip,port}` 后对拨。`wan` 双方各自使用同一个 UDP4 套接字完成 STUN Binding、交换观测的公网 `{ip,port}`、探测和数据收发。只接受来自所选观测地址、匹配 96 位随机事务的成功响应；只取唯一 `XOR-MAPPED-ADDRESS`，如有 `FINGERPRINT` 必须校验。拒绝回环、私网、链路本地、运营商共享地址等不可路由的公网候选。
   - 公网 IPv4 观测地址按 **用户自定义 STUN → 当前自建中继域名解析出的公网 IPv4 3478 → 默认公共 STUN（12 个：Cloudflare、Google `stun.l.google.com`/`stun1.l.google.com`、小米、哔哩哔哩、HITV、斗鱼、Nextcloud、BlackBerry、hot-chilli、VoIPBuster、SIPNET；端口 3478、19302、18000 或 443）** 优先级并发发起匿名 RFC 5389 Binding 探测；解析结果按网络代次隔离缓存 300s（单主机解析上限 1200ms），总观测窗口 2400ms（300ms/900ms 补发，收到首样本后最多再等 200ms 收集第二观测器样本）。双样本用于区分锥形 NAT（直接复用一致端口）、小步长（`±1..4`）线性对称 NAT（按差值预测端口）和随机对称 NAT（仅对当前网络代次执行 `60s → 180s → 300s` 短周期 WAN 抑制，不影响局域网与 IPv6，换网立即重置）。第三方可见源 IP、端口、时间和随机事务标识，不接收配对令牌、设备身份、会话密钥、对端地址或业务内容；两端经加密信令获知彼此候选。客户端诊断状态与日志仅记录脱敏枚举值，不包含 IP、端口、凭据或证书。STUN 不参与鉴权，也不转发业务。设置 `lan` 或 `off` 可以禁止本扩展的外部观测。
4. **传输**。UDP 报文上限 1200 字节，格式 `D1.<slot>.<serial>.<index>.<count>.<part>`。每次发送（含补发）分配正整数 `serial`（最多 15 位），`index` 从 0 开始，`count` 为 1–64，整数用无前导零的十进制。按 1024 字节切分完整 ASCII `W1` 包，末片 1–1024 字节。限指定源、槽和方向，每路径最多保留 8 组，超出 2 秒丢弃；忽略重复片、冲突片及越界索引。重组后仍需校验 §41.6 的方向 MAC、序号窗口与内层 AEAD，不按片确认。超过 65536 字节的 `W1` 只能走有足够容量的可靠路径。
5. **降级**。仅经往返认证的路径可选，按实际业务 ACK 显示「UDP 直连」。中继仍用于信令和回退，不能根据 STUN、发包或探测成功显示直连。探测失败退避重试，切网重新观测，失效端口关闭。丢确认时只在同一会话修复同序号密文，跨连接不重试结果不明的写入。无可用承载时按原有规则恢复连接。

### 41.10 宿主自有隧道入口作为签名 WAN 候选（独立追加）

本节补充 §41.5 的签名目录，不新增信封字段、候选枚举、能力名或请求方法。宿主可以把自己正在运行、由本机配置且只转发到本机入口的一个或多个隧道（例如 Cloudflare 快速隧道或宿主持有的反向代理域名）分别作为 `candidateType: "host"`、`transport: "tcp"`、`carrier: "websocket"`、`tcpMode: "passive"`、`wss`、`tier: 1` 候选写入同一签名目录；这是可执行的 WAN TCP 入口，不是局域网路径，也不声称观察到手机到宿主的两端 NAT 映射。官方共享中继域名和由订阅门控的 `hello.r.relay` 路由不得借此改标为 `host` 候选。

宿主只可发布当前活跃隧道的公网入口；手工配置中出现的 `trycloudflare.com` 不得绕过该限制，只有隧道运行器实际报告的 HTTPS 入口才能转为对应 WSS 候选。多个入口应各有自己的有效主机证书，客户端按既有 `RouteRacer` 的握手健康与往返时间选择；这不是修改 TLS SNI 或绕过证书校验。隧道停止、启动失败或入口 URL 变化时，宿主必须在下一签名目录代次撤回旧候选或替换为新入口。候选仍遵守 §2 的身份、代次、过期和续约规则；客户端仍按 §41.5 在已确认连接上验签，并按既有 `RouteRacer`/`RouteBook` 规则只在握手和真实业务确认后采用，不能把配置地址当成健康证明。

这一入口可以使用宿主自有路径而不受官方中继档位约束，目录发布也不等于授予共享中继额度。Cloudflare 或反向代理仍可见连接元数据；此扩展不修改 TLS SNI、不绕过系统证书校验、不固定或探测 Cloudflare 边缘 IP，也不实现任何 VPN 或包隧道。手机与宿主之间仍优先使用已认证的 LAN、IPv6 或 UDP/QUIC 直连；宿主自有隧道只是比共享中继更贴近宿主的 WSS 入口和保底选项。

### 41.11 WebRTC 数据通道辅路 `transport.webrtc.v1`

本节为 §41.6 增加可选的 ICE/DTLS/SCTP DataChannel 承载，不取代中继、UDP、TCP、QUIC 或区域路径。它不修改 `/ios/v1`、AEAD 信封、`proto = 1`、既有方法或错误码，也不提升 `hello.r.minor`；能力只以追加名字出现。

1. **协商与门控**。客户端在 `hello.cap` 声明 `transport.webrtc.v1`，宿主只有在已配对设备 AEAD、签名目录可用且本地 WebRTC 适配器启用时才回显同名能力。客户端请求 `transport.bond.v1` 后可得到同时带 `webrtc:true` 的 offer；只有即使没有其他备路、仅含该标志的 offer 也允许建立 `W1` 会话。宿主用新方法 `transport.webrtc.v1` 接收 SDP；调用需同时满足配对、AEAD、能力声明和目录门，未声明方仍收到 `unknown-method`。固定地址、仅中继、后台暂停、未配对或无目录时不发起。
2. **宿主开关与 ICE 配置**。宿主 `DSH_REMOTE_WEBRTC` 未设置、空、`on`、`all`、`1` 时启用；`off`、`0`、`false` 或无法识别的非空值禁用。`DSH_REMOTE_WEBRTC_ICE_SERVERS` 是至多 12 项的 JSON 数组，每项 `{urls, username?, credential?}`，`urls` 只接受 `stun:`、`stuns:`、`turn:`、`turns:`，TURN 项必须同时有用户名与凭据；缺省使用与客户端共用的 12 个公开 STUN（Cloudflare、Google、小米、哔哩哔哩、Nextcloud、HITV、斗鱼、BlackBerry、hot-chilli、VoIPBuster、SIPNET）。格式错误或未完整配置 TURN 时禁用该扩展，不静默丢掉用户指定的中继地址。这些是宿主本机配置，凭据不发到 `hello`、日志或 URL；客户端原生实现当前只按既有默认/自定义 STUN 配置生成 ICE 服务，TURN 凭据如需下发应由后续独立字段设计，不能把宿主配置当作端到端 TURN 保证。
3. **信令**。 `transport.bond.v1` 的 `key` 与 `webrtc:true` 到达后，客户端创建唯一的 PeerConnection 和 DataChannel，呼叫 `transport.webrtc.v1`，请求体 `{op:"offer", id, sdp}`：`id` 为 16–64 个 `[A-Za-z0-9_-]`，SDP 不超过 128 KiB，含 `m=application` 媒体行。宿主仅在当前 bond 存在时创建或替换 PeerConnection，等待 ICE 完成或最多 5 秒后返回 `{id, sdp}`；到点返回已收集候选，不事后 trickle，也不回包含未知字段的失败体；无有效回答、忙碌或错误只放弃这条辅路。双方使用 SDP 内嵌候选，不把候选直接发到公网信令或未加密帧。客户端 ID 不匹配、SDP 超限或非法时不提交线路。
4. **DataChannel 与分片**。标签为 `whale-webrtc-v1`，由手机创建，ordered、reliable、无 `maxRetransmits`/寿命限制。宿主拒绝其他标签、非有序、不可靠或第二条通道。只接受二进制消息；单条消息由 1 字节头（`0x01` 非末片，`0x00` 末片或完整消息）加 UTF-8 字节组成，片体最多 60000 字节，完整 `W1` 文本上限 10 MiB。接收方对未完成重组、单帧长度、头值和消息上限严格设界，遇非法输入只关闭该 PeerConnection/移除该 lane，不关闭主会话。发送缓冲阈值 4 MiB；超过上限或通道不再 open 时 `send` 返回 false，由 RouteBond 选择其他路径。
5. **提交与回退**。DataChannel 进入 open 后两端才把 lane 注册到现有 `RouteBond`；只有 `W1.p/r` 认证往返成功且后续业务收据证明可用的 lane 参与选路。主 WebSocket、已建立的其他直连和 writer 均不因 WebRTC 尝试而先拆除。主路按 §41.6 允许的关闭码失联且备用 WebRTC 已确认时，同一会话可继续；PeerConnection 失败、通道关闭或 45 秒未验证的 lane 被移除，若还有主路或其他备路则不加宽断连。瞬时 ICE `disconnected` 有 5 秒恢复窗；失败期间只重送同一条已封存 `W1` 包，不重新发业务 RPC。诊断只在该 lane 承载确认后显示 `webrtc`，Android、iOS 与宿主界面把它标作 WebRTC 直连。
6. **安全边界**。WebRTC 的 DTLS/SCTP 只提供链路能力，不是设备身份或配对信任根；SDP 交换在既有的配对 AEAD 连接内进行，所有 `W1` 仍用 §41.6 的 HMAC 与序号窗口校验，内层再走既有设备 AEAD。所有候选、SDP、通道数据只属于当前连接，不持久化、不写日志、不建立新的 writer。WebRTC 不承载媒体，也不启用新的账号/订阅语义；其引入不等于允许 Tailscale、VPN 或包隧道。WebRTC 未支持、配置关闭、ICE 失败或网络阻断时，旧协议与回退路径逐字节保持。


### 41.12 加密前的有界分片与压缩 `frame.packet.v1`

本节为下行多路径与 AEAD 连接增加可选的帧承载包装，不修改方法、事件、加密算法、`W1` 序号窗口、单 writer 或 `hello.r.minor`。能力只追加名字，且只在双方均声明时启用。

1. **协商**。客户端在 `hello.cap` 声明 `frame.packet.v1`；宿主只向已声明的客户端在 `hello.r.capabilities` 回显同名项。未声明的旧客户端不收到 `pkt` 帧，原有 `frame.deflate.v1` 明文 binary 帧路径保持不变。宿主在写出 hello 应答前和客户端未声明时不得发送 `pkt`；连接重建或切换 socket 后，接收端必须丢弃未完成状态。
2. **封包**。当一条普通 JSON 文本大于 64 KiB 字符，或完整 JSON 的 UTF-8 字节在加密前用裸 DEFLATE 压缩并转 base64url 后能明显变小时，宿主可以把它包装为 `{"t":"pkt","v":1,"e":"raw"|"deflate","id","i","n","d"}` 的连续分片。`d` 是原文的一部分或压缩后 base64url 文本的一部分；`i` 从 0 开始，`n` 为总片数，`id` 只用于本次连接内的重组。每个分片都是独立的普通文本帧，随后分别经过既有 AEAD/W1/直连承载，不能把多个分片放进一条密文记录。
3. **顺序与调度**。发送端必须保持同一逻辑连接的业务帧顺序；大帧剩余分片应以不超过约 64 KiB 的粒度分批交给事件循环，使底层 `W1.a`、`W1.p/r` 和真实心跳能优先写入。接收端允许不同 `id` 交错，但同一 `id` 必须按 `i` 连续到达，未完成或乱序不得交给 Envelope 解析。不同业务帧不能因分片被重排。
4. **边界**。接收端最多同时保留 8 个未完成帧，`n` 不超过 256，累计字符及所有解压输出都受 10 MiB 协议上限约束；解压器必须拒绝超过上限的输出、非法 base64url、非对象/缺字段、重复 `id` 冲突及把 `pkt` 再包一层。错误只能丢弃当前未完成帧并记录脱敏原因，不能让宿主崩溃或把输入当普通 JSON 继续分发。`pkt` 不承载新的方法、订阅或状态。
5. **压缩与恢复**。DEFLATE 每帧独立、无跨帧字典，压缩发生在 AEAD/W1 之前；加密后的字节不尝试压缩。分片的单帧确认与重试仍遵守 §41.6，回执迟到或部分输入不完整时不得结束仍存活的会话。压缩不改变 10 MiB 原始 JSON 预算，也不把图片、文件等已压缩载荷当作必然缩小对象。

---

## 42. 移动 Agent 运维台、双向终端与推送扩展（2026-12-28，独立追加）

状态：**追加 + 局部取代 §40.3 与 §12.3 的过时描述**。不修改 §1–§41 历史正文，不改冻结 WebSocket 路径 `/ios/v1`、`proto = 1`、信封类型、既有方法名、主题名或既有错误码语义。`hello.r.minor` 保持 **23**：§40（Android / FCM 推送）已经把 `minor` 从 22 提到 23，本节运维台、`terminal.v1` 与推送偏好合并进同一个 **minor 23**，不再升为 24。桥内建公告能力集合 `SERVED_CAPABILITIES` 由 24 项扩到 **40 项**。

参考实现（`dsh-web` 仓，不在本仓内）：
`packages/dsh-remote-bridge/src/core/protocol.ts`、`src/core/ops.ts`、`src/core/terminal.ts`、`src/core/push-prefs.ts`、`src/core/push.ts`、`src/core/connection.ts`、`src/core/wire.ts`。
看板部分参考 `packages/dsh-task-board-remote` 与 `packages/dsh-task-board`。桥侧取舍另见仓内包记录 `packages/dsh-remote-bridge/.agents/notes/` 下的两份中文记录（公开仓不包含 `dsh-web` 源码时以本节文字为准）。

### 42.1 能力门控与配对门的顺序

- 下表 **16 个新能力名**全部写入 `hello.r.capabilities`。其中 **15 个门控能力**通过 `METHOD_CAPABILITY` 门控 **38 个新方法**（29 个非终端方法 + 9 个终端方法）；`push.fcm.v1` 是平台/参数形态能力，门控 `push.register` 的 Android 形态而不是整个方法。
- **门控顺序**：`METHOD_CAPABILITY` 检查在 `unpaired` 检查（`connection.ts` 中 `paired` 门）**之前**执行。未在 `hello.cap` 声明对应能力的调用一律回 `unknown-method`（零宿主 RPC、不读取宿主状态）；已声明能力但未配对的连接回 `unpaired`。`push.register` 本身还要求声明 `push.v1`，Android 形态另要求 `push.fcm.v1`。
- 客户端只凭 `hello.r.capabilities` 与运行期 `unknown-method` / 域不可用错误码启用或收起入口，不凭 `minor` 数字单独放行某域。`unknown-method` 与域不可用只让对应域降级，不影响同链路其它能力。
- 写操作（除普通 `session/prompt` 外）一律**单次调用、绝不盲重试**：`jobs.kill`、`session.queue.update`、`session.queue.resume`、`session.fileStage`、`subagents/prompt` 与 `schedule.create/edit/run/deleteInactive` 遇 `service-unavailable` 立即原样返回，由用户核对宿主状态后再决定是否手动重试。普通 `session/prompt` 因宿主按 `requestId` 持久去重（`hasPromptRequest`）保留既有 `service-unavailable` 有界重试，且桥另有按连接的 `#receipts` 缓存。宿主业务错误码（如 `job/not-found`、`schedule_conflict`、`schedule/input-invalid`、`workspace-file/outside-workspace`、`session/queue-item-not-found`）原码透传。

### 42.2 新增能力与主题总表

| 能力名 | 门控对象 | 说明 |
|---|---|---|
| `approvals.query.v1` | `approval.list` | 审批对账读取；`approval.request` 首播仍不要求任何能力 |
| `push.prefs.v1` | `push.prefs` | 按设备读写推送偏好并持久化到桥设备名册 |
| `push.fcm.v1` | `push.register` 的 `platform:"android"` | 同时公告 FCM 投递面可用；§40 已定义 |
| `host.ops.v1` | `host.readiness`、`devices.list`、`devices.revoke` | 宿主就绪度描述符预检与设备名册管理 |
| `jobs.output.v1` | `jobs.output` | Job 输出按字节游标读取 |
| `jobs.kill.v1` | `jobs.kill` | 单次停止 Job |
| `schedule.v1` | 全部 9 个 `schedule.*` 方法及主题 `schedule.changed` | 宿主未挂载 `schedule` 端点时回 `schedule-unavailable`（默认 web profile 常未挂载） |
| `queue.v1` | `session.queue` | 只读会话收件箱队列 |
| `queue.edit.v1` | `session.queue.update`、`session.queue.resume` | 队列编辑/移除/转向/恢复 |
| `search.v1` | `search.global` | 基于宿主 `session/searchStream` 的全局搜索；索引未启用时 `ok:true, available:false` |
| `session.file-references.v1` | `session.fileReferences` | 输入框 `@` 文件路径候选 |
| `prompt.file.v1` | `session.fileStage` 及 `session.prompt` 文件回执参数 | 文件暂存与文件提示词回执 |
| `files.read.v1` | 全部 5 个 `files.*` 方法 | 只读工作区文件浏览/读取/搜索；不新增任何文件写方法 |
| `diagnostics.v1` | `diagnostics.link`、`plugins.list` | 链路诊断与只读插件清单 |
| `terminal.v1` | 全部 9 个 `terminal.*` 方法及主题 `terminal.frame` | 宿主双向终端桥接 |

新增两个内建主题（均只投递给**已配对且声明对应能力**的连接，`terminal.frame` 进一步只投递给**拥有该附件的那一条连接**）：

| 主题 | 载荷 |
|---|---|
| `schedule.changed` | `{changed:true, at:<ms>}`——宿主 Cordis `schedule/changed` 事件经 100 ms 合并后的重读提示；只带提示不带任务表 |
| `terminal.frame` | `{id, sessionId, type, ...}`，`type` 见 §42.5 |

### 42.3 非终端运维方法

所有方法除表内参数外都不接受未知参数形状（桥在关键方法上用 `invalid-args` 严格拒绝非法类型；标「空载荷」的方法只接受 `{}` 或 `p` 缺省）。

| 方法 | 请求 `p` | 响应 `r` / 宿主转发 | 主要边界与错误码 |
|---|---|---|---|
| `approval.list` | `{}` | `{approvals:[{id, sessionId, toolName, summary, callId?, reason?, createdAt?}], complete:true}` | 只回本桥当前仍持有的未决审批；失败回 `approval-list-unavailable` |
| `push.prefs` | `{}`（读）或 `{tier?, mutedSessions?, quietHours?, timeZone?}`（部分补丁；亦兼容外层包一层 `prefs:{…}`） | `{preferences:{tier, mutedSessions, quietHours:{enabled,startMinute,endMinute}, timeZone?}}` | 见 §42.6；非法补丁回 `invalid-args`，未配对回 `unpaired` |
| `host.readiness` | `{}` | `{ready, proto:1, minor:23, hostTag?, domains:{session:{available}, jobs:{available,output,kill}, schedule:{available}, queue:{available,edit}, search:{available}, files:{available}, fileReferences:{available}, fileUpload:{available}, plugins:{available}, push:{available,enabled,mode}}}` | **只查端点描述符（`ctx.typert.local.get`），不发起宿主业务调用**；`ready` 等于 `domains.session.available` |
| `devices.list` | `{}` | `{devices:[…]}` | 绝不返回 `deviceToken`、`tokenHash`、`relayToken`、Live Activity 令牌或 relay `grant`；推送块只带平台/环境等安全摘要 |
| `devices.revoke` | `{deviceId}` | `{ok:true, revoked:<bool>}` | 先删名册行使凭据与新 AEAD 密钥解析立即失效；`removed=true` 时其它在线 socket 立即以 close code `1008`（`device revoked`）关闭，自我吊销在应答帧写出约 25 ms 后关闭自身。`revoked` 是权威判定：**客户端只有收到 `revoked:true` 才判成功**；`revoked:false`、缺失 `revoked`、超时或断连一律未确认，不清理本地配对、不置 `selfRevoked`、不自动重试 |
| `jobs.output` | `{jobId, sessionId?, from?, maxBytes?}` | `{jobId, from, next, chunks, text, bytes, eof, lossy?, job?}` | 基于宿主 `job/follow` 字节游标；`maxBytes` 1–262144（默认 65536）；首帧打开上限 5 s、运行中静默窗口 250 ms 到达即中止并关流，`next` 为最后返回块后的精确字节偏移；宿主无 `job/follow` 回 `jobs-unavailable` |
| `jobs.kill` | `{jobId, sessionId}`（两者必填非空） | 宿主 `job/kill` `JobKillValue`（`requested` / `already-finished` 等） | 单次调用；无 `sessionId` 的 unowned job 客户端不得发 kill；未挂载回 `jobs-unavailable` |
| `schedule.deliveryLimits`、`schedule.catalog`、`schedule.deleteInactive` | `{}`（必须空载荷） | 宿主对应 Remote 返回值 | 未挂载回 `schedule-unavailable` |
| `schedule.list` | `{active?, limit?, offset?}` | 宿主 `schedule/list` `ScheduleListResult` | `limit` 为正整数；支持 `active` 过滤与分页 |
| `schedule.view` | `{id}` | 宿主 `schedule/view`（条目或 `schedule_not_found` 结果） | 读宿主最新版本用于冲突对照 |
| `schedule.history` | `{id, limit?, before?}` | 宿主 `schedule/history` 分页 | `limit` 1–100，默认 50；游标 `before` 非空字符串 |
| `schedule.create` | `{title, prompt, timing, target?}` | 宿主 `schedule/create` `ScheduleCatalogEntry` | `title` 非空且 ≤120 字符；`prompt` 非空且 ≤65536 字符；`timing` 为宿主 snake_case 输入（`after_seconds` / `every_seconds` / `time_zone` / `daily` / `weekly` / `cron` / `rrule` 等 kind），宿主 schema 为最终裁决 |
| `schedule.edit` | `{id, action, patch?, expectedUpdatedAt?}` | 宿主 `schedule/edit` 结果 | `action` 为 `update` 或 `delete`；`update` 必须带 `patch` 对象；`expectedUpdatedAt` 为 string 或 null（CAS）。冲突可能出现在 RPC 错误码或成功响应正文的 `code`（`schedule_conflict`），客户端两处都要识别，冲突后先 `schedule.view` 重读，只有用户显式确认才用新 `updatedAt` 重提交一次 |
| `schedule.run` | `{id}` | 宿主 `schedule/run` 结果 | 立即执行一次；单次不盲重试 |
| `session.queue` | `{sessionId}` | `{sessionId, running, cursor, items:[{itemId, rpcId?, placement, text, content:[{type:"text", text}]}]}` | 映射宿主 `session/state` 的 pending inbox；`placement=context` 是宿主注入的上下文，客户端不计入用户队列，不展示编辑或移除操作；最多投影 500 项；`itemId` 取宿主 `raw.id`，可选 `rpcId` 仅在宿主 `raw.rpcId` 为非空白字符串且 ≤200 字符（`OPS_ID_MAX_CHARS`）时透传，否则省略该键；未挂载回 `queue-unavailable` |
| `session.queue.update` | `{sessionId, itemId, action, text?}`（亦兼容 `id` 别名与 `action:{kind, text|content}` 对象形） | 宿主 `session/updateQueue` `{accepted:true}` | `action` 为 `edit`/`remove`/`steer`；`edit` 要求非空白文本且 UTF-8 ≤64 KiB；单次调用 |
| `session.queue.resume` | `{sessionId}` | 宿主 `session/resumeQueue` `{accepted:true}` | 单次调用；只恢复既有队列，不插入消息 |
| `search.global` | `{query, archived?, expanded?, limit?, cursor?}` | `{items, hasMore, available, complete, nextCursor?}` | `query` 非空白且 ≤512 字符；`archived` 取 `exclude`/`include`/`only`（不是布尔值）；`limit` 1–200（默认 50）；`cursor` 为不透明 base64url（内编码 `seen` `sessionId` 集合与宿主游标）；单帧读取上限 15 s；未挂载回 `search-unavailable` |
| `session.fileReferences` | `{agentId, query}` | `{agentId, items:[{path, kind}]}` | 宿主 `fileReferences/list` 平铺 `{agentId, query}`（`query` ≤512 字符）；返回候选上限 500；未挂载回 `file-references-unavailable` |
| `session.fileStage` | `{sessionId, data, name?}`（亦接受 `agentId`） | `{receiptId, file?:{attachmentId?, name?, bytes?}}` | `data` 为规范 base64，编码后字符串 ≤6 MiB 且解码非空；`name` ≤255 字符、无控制字符；宿主 `fileUploads/upload` 平铺 `{agentId, request}`；未挂载回 `file-stage-unavailable` |
| `files.list`、`files.stat` | `{workspaceFileScopeId, path, hostId?}` | 宿主 `workspaceFiles/list` / `workspaceFiles/stat` | `workspaceFileScopeId` 与 `path` 必填非空；桥不把 `sessionId` 自动填进 `workspaceFileScopeId`（Whale 客户端按当前会话解析 scope id 后显式传入），并对 scope 做会话可见性预检（失败回 `session-not-followable`）；宿主参数为 `{workspaceFileScopeId, location:{path, hostId?}}` |
| `files.read` | `{workspaceFileScopeId, path, offset?, limit?, hostId?}` | 宿主 `workspaceFiles/read` `WorkspaceFileText` | `offset` ≥0；`limit` 1–20000（1-based 行窗口）；宿主参数为 `{workspaceFileScopeId, location, range:{offset?, limit?}}`（`range` 键恒发，空时 `{}`）；分页拼接须核对 `version` 与连续行号，版本变化即停止拼接并要求重载；非文本错误由客户端回退 `files.readBytes` |
| `files.readBytes` | `{workspaceFileScopeId, path, offset?, length?, baseFile?, hostId?}` | `{absolutePath?, version?, offset, eof, bytes, data}`（`data` base64） | `length` 1–1048576（默认 262144）；宿主参数为 `{workspaceFileScopeId, location, options:{range:{offset,length}, baseFile?}}`（`offset` 缺省 0、`length` 缺省 256 KiB）；未挂载统一回 `files-unavailable` |
| `files.search` | `{workspaceFileScopeId, path, query, excludedPaths?, includeHidden?, respectGitignore?}` | 宿主 `workspaceFiles/search` `WorkspaceFileSearchResult` | `query` 非空白；`excludedPaths` 最多 64 项；路径越界由宿主 `workspaceFiles` 裁决 |
| `diagnostics.link` | `{}` | `{server, proto, minor, hostTag?, paired, deviceId?, connectedAt?, uptimeMs?, push, gateway:{ok, latencyMs, errorCode?}, endpoints}` | 测量一次非变更网关往返与端点挂载标志，不含密钥/令牌/正文 |
| `plugins.list` | `{}` | 宿主 `pluginInventory/list` `PluginInventorySnapshot` | 结果超过单帧预算（10 MiB 减余量）回 `snapshot-too-large`；未挂载回 `plugins-unavailable`；只读，手机不启用/停用插件 |

### 42.4 `session.prompt` 与 `session.interrupt` 的补充

- `session.prompt` 在既有 `{sessionId, text, requestId, attachments?}` 上追加可选 `files:[receiptId]`，或在 `attachments` 中携带 `{type:"file", receiptId}`：
  - 文件回执 id 必须为非空白不透明字符串（≤512 字符、无空白与控制字符），单次 prompt 最多 **16 个**，超出回 `invalid-args`。
  - 携带文件回执时客户端必须已在 `hello.cap` 声明 `prompt.file.v1`（且宿主公告该能力）；未声明而传回执回 `invalid-args`。
  - 只有文件回执没有 `text` 时 `text` 可省略：普通会话发 `{type:"file", receiptId}` 部分而不发空 text 块；子代理会话见 §43.2。
  - 在线 `user-message` 增量在图像 `attachments` 旁可带 `files:[{attachmentId, name?, bytes?}]`；快照 `turns` 内原始 entry `data` 的文件块保持宿主原样（客户端需自行恢复纯文件用户行，见 §43.4）。
- `session.interrupt` 对普通会话先调 `session/cancel` 回 `{ok:true}`；已知子代理（血缘表已有父链接）直接路由 `subagents/interruptByUser`（`wireArgs` 平铺 `{childSessionId}`）。尚未在血缘表中的会话遇 `session/agent-busy` 或 `session/not-found` 时，桥用 `#parentOf(sessionId, true)`（roster / `lineageOf` 在线与冷会话头）重新核验血缘，仅在确认父链接存在时回退 `subagents/interruptByUser`；普通会话 `not-found` 原样透传错误、绝不误调 `subagents/interruptByUser`。停止调用不盲重试，取消当前回合不断开 follow 订阅。

### 42.5 双向终端 `terminal.v1` 与 `terminal.frame`

桥**从不自己启动 shell 或导入 `node-pty`**，只通过真实 `terminalController` Remote 与 `gateway.stream` 桥接宿主已有终端；所有网关调用使用桥自己的 `ownerPeer`，客户端载荷不能指定 peer。`WIRE_TABLE` 严格按 DSH `0.4.0-rc.1` `TYPERT.invocations` 平铺：

| 方法 | 请求 `p` | 响应 `r` | 宿主线缆参数（`wireArgs` 平铺）与说明 |
|---|---|---|---|
| `terminal.list` | `{sessionId}`（亦接受 `agentId`） | 宿主 `WebTerminalInfo[]` | `['sessionId']`；读取保留终端不激活 Agent，离线/伪 session id 可正常返回；经 `unfollowable` 范围检查 |
| `terminal.shells` | `{agentId}`（或 `sessionId`） | 宿主 `TerminalShell[]` | `['agentId']` |
| `terminal.create` | `{id, cols, rows, shellPath?, agentId?}`（或 `sessionId`、或嵌套 `request`） | 宿主 `WebTerminalInfo` | `{agentId, request}`（`request:{id, cols, rows, shellPath?}`）；`id` 匹配 `[A-Za-z0-9_-]{1,128}`、`cols` 整数 2..10000、`rows` 1..10000；宿主按 `id` 幂等，桥合并同 `(agentId,id)` 并发创建；单次调用 |
| `terminal.attach` | `{id, agentId?}`（或 `sessionId`） | `{ok:true, attached:true, id, sessionId}` | `['agentId','id']` 经 `gateway.stream`；同连接同 `id` 先 detach 旧附件；附件流在响应前到达的 `snapshot` 客户端必须能接收 |
| `terminal.input` | write：`{id, data, typed?, sequence?, type?:"write"}`；resize：`{id, type:"resize", cols, rows, sequence?}` | `{ok:true, sequence, clientSequence?}` 或 `{ok:true, duplicate:true, sequence}` | 桥为每个附件从 1 连续分配宿主 sequence；校验、限流、分配序号、入队之间**零 `await`** |
| `terminal.detach` | `{id, sessionId?}` | `{ok:true, detached:<bool>}` | 幂等；只中止本连接附件流并关闭 uplink，**绝不调用 `terminal/close`** |
| `terminal.close` | `{id, agentId?}`（或 `sessionId`） | `{ok:true, closed:true, id}` | `['agentId','id']`；**唯一**杀宿主进程范围的终端方法，宿主 close 幂等 |
| `terminal.rename` | `{id, title, agentId?}`（或 `sessionId`） | `{ok:true}` | `['agentId','id','title']`；`title` 非空白且 ≤120 字符 |
| `terminal.handBack` | `{id, confirmed?, agentId?}`（或 `sessionId`） | 宿主 `TerminalHandBackOutcome`（`returned` / `needs-confirmation` / `unavailable`） | `['agentId','id','confirmed']`（`confirmed` 布尔，缺省 false）；前台非 shell 程序的敏感输出提示归宿主 |

`terminal.frame` 载荷与行为规则：

- 公共字段 `{id, sessionId, type}`，`sessionId` 为桥附件归属会话 id；`type` 取：
  - `snapshot`：`screen`（ANSI 串）、`info`、`writable`、`sequence`、可选 `inputWindow`；
  - `output`：`data`、`sequence`；
  - `state`：`info`、`writable`；
  - `ack`：宿主 `sequence` 及桥映射回的 `clientSequence`（若该输入带客户端序号）；
  - `end`：`reason`（`ended` 或 `error`），出错时附 `code`、`msg`。宿主下行流结束或失败时桥补发一次 `end`；客户端本地 detach/主动替换不发伪造的宿主 `end`。
- **背压与限额**：每次 attach 读取只读 `terminal/environment` 限额（未挂载时用缺省 `maxInputBytes=64 KiB`、`maxCols=500`、`maxRows=200`）。桥按 UTF-8 字节数与尺寸上限在入队前校验，拒绝回 `invalid-args` 而**不让宿主流因越界抛错终结**。uplink 队列上限 **256 KiB**（同时以 `uplinkWindow:{maxBytes:262144, frameOverheadBytes:64}` 传给网关，`snapshot.inputWindow` 如实公告预算），队列满回 `terminal-input-overflow` 且序号回滚不留跳号。每连接双令牌桶：命令突发 120 / 每秒 60，字节突发 256 KiB / 每秒 128 KiB（超限回 `rate-limited`）；每连接最多 **16** 个活动附件（`terminal-attachment-limit`）。
- **序号与幂等**：宿主 `BrowserTerminal.consumeInput` 要求附件 sequence 严格从 1 连续。客户端可选 `sequence` 为**正安全整数且按附件单调递增**：桥记录该附件已接受的最大客户端序号，`sequence <= lastClientSequence` 视为重复回 `duplicate:true` 不重发；客户端不要把非单调序号当通用去重集合用。
- **detach / 断连 / 重连 vs close**：`terminal.detach`、socket `dispose`（断线）与同 `id` 重 attach 只 abort 附件流并关闭 uplink，**丢弃未读队列输入、绝不重放、绝不杀 shell**。客户端断链重连后重新 `terminal.attach` 获取宿主新 `snapshot` 恢复屏幕并从 1 重计宿主序列。只有 `terminal.close` 终止进程。伪/离线会话 `terminal.list` 不激活 Agent；`terminal.attach` 失败透传宿主错误码（如 `gateway/lookup-not-found`）并清理全部本地状态；越权/未授权祖先范围预检回 `session-not-followable`。
- **终端错误码汇总**：`terminal-unavailable`（宿主未挂载或端点不可用，桥未拉起任何 shell）、`terminal-not-attached`（本连接未附加或附件已结束）、`terminal-input-overflow`、`terminal-attachment-limit`、`rate-limited`、`invalid-args`、`session-not-followable`、`unknown-method`、`unpaired`，以及原样透传的宿主业务错误码。
- **保密与高容量隔离**：终端输入 `data`、屏幕 `screen`、输出 `data` 绝不写桥或手机日志（日志只记端点名与稳定错误码）。客户端 `terminal.frame` 走独立有界信号订阅（如 Android `SignalPriorityBus`），解析在内存完成，不得挤占审批/提问控制面队列；终端画面、文件正文、Job 输出正文不写入 Android Room 或 iOS 持久缓存（宿主重连快照才是事实源）。

### 42.6 推送载荷、分类、偏好与审批按钮（局部取代 §40.3）

**局部取代声明**：§40.3 中「由于载荷不含 approval/question 的内部 ID，Android 收到远程推送只导航到会话并读取事实，通知内允许一次/拒绝等操作只消费在线 WebSocket 已收到的完整卡片」一句，自本节起被以下更细规则取代；§40.3 的隐私字段清单（不含消息/回答正文、问题正文与选项、工具参数等）**继续全部有效**。

1. **载荷追加键与三条投递面**（桥 `buildPushNotification`、直连 FCM `buildFcmPayload`、中继 `buildRelayNotification` 与账号服务 `pushMetadataFromBody` 已同步交付）：
   - `url` 仍为冻结的 `whale://session/<sessionId>`，**不拼查询串**（兼容 Android 深链校验）。
   - `hostTag?`：取桥配置 `DSH_REMOTE_BRIDGE_HOST_TAG` 或宿主 hostname，非空才携带；`approvalId?`：仅 `st == "approval"` 下发本桥审批 id（与 `approval.list`、`approval.request` 的 `id` 一致），非空才携带；`questionKey?`：提问通知的 `sessionId + "/" + callId`，非空才携带。
   - 分类：`approval` 固定 `dev.dsh.Whale.category.approval`；`question` 在有非空 `questionKey` 时 `aps.category = "dev.dsh.Whale.category.question." + fnv1a64hex(questionKey)`（FNV-1a 64 位：offset basis `0xcbf29ce484222325`、prime `0x100000001b3`、UTF-8 字节输入、无前导零小写 hex，与 iOS `NotificationCategories` 一致）。测试向量：空串 `cbf29ce484222325`、`"a"` → `af63dc4c8601ec8c`、`"s-1/c-1"` → `ee8dcfd4f2014210`；`questionKey` 为空/缺省时同时省略 `questionKey` 与提问 `category`。
   - **桥直连 APNs**：完整 `PushNotification` JSON 顶层带非空 `hostTag`/`approvalId`/`questionKey`，分类在 `aps.category`；`aps.alert` 只有静态标题 `DSH`（桥直连 APNs 无 `body` 字段）。
   - **桥直连 FCM data-only**：`message.data` 含 `s`/`st`/`url`/`title`/`body` 五个基础字符串键，并追加非空字符串 `hostTag`/`approvalId`/`questionKey` 和 `category`（值取自 `aps.category`）；`android` 为 `priority:"HIGH"`、`ttl:"30s"`。
   - **桥经账号服务中继**：`RelaySender` POST `/v1/push/relay`（`Authorization: Bearer <relayToken>`）的 JSON body 精确为 `{event, sessionId, hostTag?, approvalId?, questionKey?, category?}`：`event`/`sessionId` 由 `st`/`s` 映射，`category` 是**顶层键**（值取自 `notification.aps.category`），所有可选元数据为空/缺省时省略。桥的中继请求**不发送** `aps`、`alert.title`、`url`、`w`、`body`、`token`，也不发送会话标题、工作区名、问题/审批正文或消息正文。
2. **审批通知结构**：`approval.request` 首播、重放与 `approval.list` 在 `{sessionId,id,summary,toolName}` 外附带可选 `callId`（≤256 字符）、`reason`（≤1024 字符）、`createdAt`（桥侧创建毫秒）和 `state`（`settled` 时显式给出，`open` 省略）；`summary` 上限 2048 字符。桥仍按 `id` 结算，120 秒超时与「沉默不等于同意」不变。
3. **横幅点击与按钮结算分离**：
   - 横幅点击始终**只导航**：客户端本地构造 `whale://session/<id>?aid=<approvalId>&hostId=<localHostId>`（或带 `hostTag`；`hostId` 是手机账本私有标识，由桥 `hostTag` 映射到本地 `HostLedger`/`WhaleHostTags`，歧义 tag 拒绝盲选）。切到目标宿主、链路 live 且名册确认含该会话后才定位审批，并用 `approval.list` 复核。
   - 审批按钮只有在通知携带**确切 `approvalId`（或 `aid`）**时才允许结算；缺失、与内嵌 aid 矛盾或无法唯一定位目标宿主时**一律失败关闭**，绝不回退 `store.approval` 或「最新审批」。
   - 按钮执行走**已存在的持久连接**（活跃宿主走主 `SessionStore`，非活跃宿主走多宿主池里已 live 的连接；池未就绪时不得临时拨一条用完即拆的短连接去触发 `pairedClients=0`）：先读 `approval.list` 按 `(id, sessionId)` 对账，再单次 `approval.resolve`；提问按钮先 `question.list` 按 `key/questionId/option` 核对再单次作答。超时或断连报「结果待确认」且**绝不自动重发**。
   - 未知 `dev.dsh.Whale.category.question.*` 分类（例如冷启动尚未拉取问题选项而系统直接投递了动态分类名）：默认点击只导航到会话；未知自定义按钮与 dismiss 忽略；所有分支 `completionHandler` 只调用一次。
4. **账号服务白名单与透传契约（代码已交付，线上端到端投递未验）**：`Server/go` 的 `POST /v1/push/relay` 已由 `pushMetadataFromBody` 显式白名单处理并代发：

   - **长度与非法字段丢弃**（长度按 Go `len(s)` 即 UTF-8 字节数）：`hostTag` ≤ **128** 字节、`approvalId` ≤ **200** 字节、`questionKey` ≤ **512** 字节、`category` ≤ **48** 字节（`len("dev.dsh.Whale.category.question.") + 16`）。非字符串、空串、超长或含 Unicode 控制字符（`unicode.IsControl`）的字段**逐个丢弃并省略**，不让整次推送失败；白名单外未知键绝不透传。`category` 读顶层 `category`，为空时回退读字符串 `aps.category`（只读该候选字符串，绝不原样透传 `aps` 对象）。
   - **服务端重建后的 APNs/FCM 形态**：APNs 顶层输出非空 `hostTag`/`approvalId`/`questionKey`（`omitempty`）；`aps.category` 对 `approval` 固定为审批分类，对 `question` 仅接受 `dev.dsh.Whale.category.question.` 后接 **1–16 位小写 hex** 的合法分类（缺合法 `category` 但 `questionKey` 合法时按同一 FNV-1a 64 公式派生），其它事件省略 `category`。FCM `data` 同步写入非空字符串 `hostTag`/`approvalId`/`questionKey` 和 `category`（取校验后的 `aps.category`）。服务端原有可选 `title`/`workspace` 参数规则不变，桥 `RelaySender` 不发送它们。
   - **交付与验证边界**：桥中继请求构造、服务端白名单/分类派生及对应 Go/Vitest 测试代码均已交付，中继元数据透传链路在代码层已闭合；但本轮**未验证公网账号服务已部署该版本，也未在真机验证经账号中继的真实 APNs/FCM 端到端投递与按钮结算**。实际通知若仍缺确切 `approvalId` 或宿主归属有歧义，手机审批按钮按规则失败关闭，横幅只导航。
5. **推送偏好 `push.prefs`**：
   - 结构：`{tier:"all"|"decisions", mutedSessions:string[], quietHours:{enabled:boolean, startMinute:int, endMinute:int}, timeZone?:IANA string}`。默认值：`{tier:"all", mutedSessions:[], quietHours:{enabled:false, startMinute:1320, endMinute:420}}`。
   - 约束：`mutedSessions` 最多 **512** 条，每项 trim 后非空、≤**200** 字符且无控制字符，桥去重排序；`startMinute`/`endMinute` 为 0–1439 整数（`quietHours` 接受别名 `isEnabled` 输入）；`timeZone` 必须是合法 IANA 时区（含 `UTC`，长度 ≤100，传 `null` 或 `""` 清除）。部分补丁未出现的键保留设备原值，持久化到桥设备名册该 `deviceId` 行的 `pushPrefs`。
   - 发送前过滤（在每个目标 `sender.send` 之前执行）：`mutedSessions` 屏蔽该会话**全部**推送事件；`quietHours`（支持跨午夜区间，按 `timeZone` 或桥默认时区求当地分钟）与 `tier:"decisions"` 只屏蔽 `turn-end`/`turn-error`，**绝不屏蔽 `question`/`approval`**。过滤后不计入投递尝试计数；载荷正文与隐私规则不变。
   - 平台分流与隐私：Android 令牌只发 FCM（直连 HTTP v1 data-only：`priority:"HIGH"`、`ttl:"30s"`，或 relay），iOS 令牌只发 APNs 或 relay，同一令牌绝不跨平台双发；FCM 明确 `UNREGISTERED`/`NOT_FOUND` 删除该设备推送登记。FCM 私钥只读环境变量（`DSH_REMOTE_BRIDGE_FCM_PROJECT_ID` / `CLIENT_EMAIL` / `PRIVATE_KEY`），不入库、不进日志。Android 未配置 Firebase 时客户端如实标不可用（只保留前台连接与本地通知），不把「已登记 FCM token」冒充「远程推送已验收」。

### 42.7 多宿主聚合、深链与就绪度/吊销边界（客户端契约）

本节不新增 bridge RPC，而是规定消费 §42.3 方法的客户端结构约束：

- **一台活跃主 Store + 非活跃副连接池**：每台手机对同一宿主最多保持一条稳定主连接语义；非活跃宿主的副连接只做只读拉取（`session.list`、`approval.list`、`question.list`、`jobs.list`、`host.readiness`）与已 live 连接上的推送/偏好登记，不建第二套主 `SessionStore`。副连接必须绑定各自宿主的 origin/凭据/候选路由，不能共享全局路由池误拨到别台宿主。
- **后台与审批撤回的物理约束**：桥在 `pairedClients` 从 1 掉到 0 时会立即 `abandonAll()` 撤回其认领的未结算审批（提问进入既有让位释放流程）。任何「按次轮询短连接、用完即断」都会制造该窗口，因此多端禁用临时短连接做审批按钮或常规轮询；iOS/Android 后台回收或暂停刷新后仍以远程推送 + 回前台对账为准，不承诺后台永久保活。
- **iOS 与 Android 切机顺序不同（重要差异）**：
  - **iOS**：先把旧活跃宿主的池连接拨通（有 6 s 上限预算）再停旧主连接；目标宿主的 live 池连接直接从池中摘下移交给新主 `SessionStore`（`adoptExternalLink`），不 stop、不重连；稳态池绝不持有当前活跃宿主。这把目标宿主的断开窗口降为 0，代价是交接瞬间旧宿主主 socket 与池 socket 最多短暂重叠（≤6 s 预算）。
  - **Android**：为坚持「同宿主任意时刻最多一条 socket」的硬不变量，`selectHost` 在重建主 Store **之前**调用 `beforeActiveHostSwitch(target)` 退役目标宿主的池副连接，随后 `rebuildHostStores` 断旧主连接并新建目标主连接，最后 `afterActiveHostSwitch` 对齐池。**因此在目标宿主的旧池 socket 断开到新主 socket 完成 `hello` 且 `auth=="paired"` 之间，目标宿主存在 `pairedClients=0` 的真实窗口**；同时旧活跃宿主主 socket 断开、池尚未把旧宿主副连接拨通前，旧宿主也存在 `pairedClients=0` 窗口。若目标宿主原只有那一条池连接，桥会立即撤回其未结算审批认领；若切机后新主连接拨号失败或停留在未配对态，该窗口会延长到连接恢复为止。此风险当前只完成源码推导，**未在真实宿主/真机上做切机瞬间审批撤回实测**，UI 已要求用户在审批重连对账前勿凭旧卡片作答。
- **长跑前 readiness 预检**：客户端在长跑 Intent、带首条消息的 create 或分享投递前调用一次 `host.readiness`（不激活 Agent）：链路非 live 或所需业务域（默认 `session`）显式 `available:false` 阻断；push 不可用默认只警告；旧桥无 `host.ops.v1` 或回 `unknown-method` 时降级为「链路 live 即放行并提示」。
- **本地 Forget 与远端 Revoke 分离**：
  - 「Forget on this phone only / Forget locally」只删手机本地凭据、池连接与本地账本/tag 映射（Android 还删除云端 Vault 备份并记录删除以防密文复活），**绝不调用 `devices.revoke`**。
  - 「Revoke this phone on the host / Revoke device」单次发 `devices.revoke`（绝不自动重试），且**只以应答 `revoked:true` 为成功确认**：
    - `revoked:false`、缺 `revoked`（即使同时带 `ok:true`）、超时、断连或其它错误一律视为未确认：不置 `selfRevoked`、不清除手机本地配对/Vault/账本、不自动重发，提示用户刷新 `devices.list` 核对；超时/断连尤其不得推断「本机已被吊销」而先删本地凭据。
    - 确认 `revoked:true` 后：iOS 主设置页 `AppModel.revokeCurrentPhoneOnHost` 与「已配对设备」页 `DevicesStore.revoke` 两条入口统一调用 RemoteKit `DeviceRevokeConfirmation.isConfirmed`（唯一规则 `body.bool("revoked") == true`），只有返回 `true` 才继续——前者随后 `await forgetHost` 清理本地配对，后者从设备列表移除该设备并对当前设备置 `selfRevoked = true`（随后由 `SettingsView` 调 `handleSelfRevokedRemotely` 清理本地配对，宿主随后以 `1008` 关连接、本机凭据失效需重配对）；Android 诊断页当前设备执行 `forgetPairedHost(activeId, deleteCloudVault = true)`（清理 HostLedger 本地配对、Vault 并记录云端 Vault 删除防止复活）并退出诊断子页，非当前设备只更新设备列表（`loadDevices()`）而不清理本机配对。旧桥无 `host.ops.v1` 时禁用远端吊销并说明本地 Forget 仍可用。

---

## 43. 子代理寻址、prompt 路由与重连一致性补充（2026-12-28，独立追加）

状态：**追加**。不修改 §1–§41 的信封、方法名、主题名或冻结字段；本节说明桥在 minor 23 内修正的宿主 RPC 寻址/路由行为与客户端必须遵守的对账约束。对应决策记录见 [三项缺陷根因与修复记录](../.agents/notes/implemented/bug-fix/2026-12-28-subagent-reconnect-and-board-model-fixes.md) 与 [终审跨端一致性修复记录](../.agents/notes/implemented/bug-fix/2026-12-29-final-review-cross-platform-consistency-fixes.md)。

### 43.1 子代理 `SessionAddress` 与冷/归档血缘

- 宿主 `session/follow` 与 `session/events` 对子会话要求结构化 `SessionAddress`：`{kind:"subagent", parentSessionId, childSessionId}`，而普通会话为 `{kind:"session", sessionId}`（宿主内部 `validateAddress` 形状，非新增客户端方法参数；客户端仍只传 `sessionId` 给桥）。若用普通地址打开子会话或嵌套子代理，宿主回 `session/agent-busy` 或 `subagent/unauthorized`；`header.parentSession` 还必须等于 `address.parentSessionId`。
- 桥侧血缘来源（修复「子代理多/归档后打开一直加载」的核心）：
  - `session/list` 返回的全部原始项在**过滤 `archived` 之前**先记录 `origin:"subagent"` 的父链接，归档子会话不再丢血缘；每次成功 `session.list` 立即更新血缘读取代次。
  - 不在列表或列表读取失败时，通过 `lineageOf` 读取真实宿主会话头：优先在线 `ctx.sessions.get(id).header`，再读冷会话 `sessionPersistence.stat(id).header`（带 5 s 超时保护）；只有头部 `origin === 'subagent'` 才提取 `parentSessionId`，防止 rewind/fork 分支被误判成子代理。
- 有界重试与订阅一致性：
  - 以普通 `kind:"session"` 地址被宿主拒为 `session/agent-busy` 时，桥最多改用 `subagent` 地址（父 id 未知时 `mode:"unknown"`）重试一次。
  - 缓存父 id 过期被拒 `subagent/unauthorized` 时，强制重新解析父 id，**仅当新父 id 与旧值不同**才再试一次（绝不盲重试同一错误地址）；每次重试前检查订阅未中止、连接未销毁。
  - `#unfollowable` 沿嵌套子代理祖先链向上走（深度上限 32、防环），任一祖先在 `#authorized` 中或经宿主头确认存在非子代理根会话即放行；孤立未知父链回 `session-not-followable`。
  - `#ensureSubscription` 同时核对目标 `SessionAddress`（`sameSessionAddress`）与存活状态；地址变化立即 `#forget` 并 abort 旧订阅后重建。`#drain` 在每次 `await iterator.next()` 之后先检查「未停止、未 abort、仍是当前订阅」再发出 `session.delta`，防止退役流污染新会话。

### 43.2 子代理 prompt / interrupt 路由

宿主对 `origin:"subagent"` 会话拒绝通用 `session/prompt`（`session/agent-busy` 归属围栏，admission 之前拒绝）。桥行为：

- 已知子代理（血缘表已有父链接）的 `session.prompt` 直接路由到宿主 `subagents/prompt`：平铺请求 `{requestId, childSessionId, delivery, content, clientTimeZone?}`（`delivery` 沿用宿主 `ui-conversation.busyEnter` 设置，缺省 `queue`；`content` 为 text/image part 数组，`hasText=false` 时不带 text part）。返回 `{accepted:true, messageId?}`。
- 未预知子代理身份的会话先走普通 `session/prompt`；若宿主回 `session/agent-busy` 且 `lineageOf` 确认存在父链接，再回退调用一次 `subagents/prompt`（同一 `requestId`，不丢幂等键）。`subagents/prompt` **只接受文本与图像部分**，带文件回执一律回 `invalid-args`；它是写操作，单次调用不盲重试。
- 子代理 `session.setModel` 与 `session.setEffort` 由桥经 `#parentOf` 血缘识别（roster、`lineageOf` 在线/冷会话头，不必先打开子会话），单次直连 `subagents/selectModelByUser`：宿主参数按 `WIRE_TABLE` `wire:"request"` 包装为 `{request:{childSessionId, provider, model, reasoningEffort?}}`；普通会话仍走 `session/selectModel`。子代理路径遇 `gateway/service-unavailable` 或其它 RPC 失败原样返回、绝不盲重试，且必须解析到有效 `selected` 模型回执才算成功。`setModel` 成功回 `{ok:true, current:selected}`；`setEffort` 在子代理与普通会话切换当前模型路径中均改为 **RPC 成功且回执有效后才 `modelEfforts.save`**，失败绝不写入或覆盖既有偏好（普通会话非当前模型的纯偏好保存分支不变）。
- 子代理 `session.interrupt` 路由到 `subagents/interruptByUser`（平铺 `{childSessionId}`），冷/未挂载子代理的 `session/cancel` 回退与血缘复核见 §42.4。宿主把 prompt 的 `requestId` 持久化为 `user-message` 的 `source.rpcId`（桥在 `session.delta` `user-message` 上投影为 `optimisticId`）。

### 43.3 快照与实时增量顺序（修复重连后排布错位）

- 桥原先在 `#openFollow` 一拿到基线就 `void #drain(...)`，导致 `seq > cursor` 的实时 `session.delta` 在快照 `res` 帧写出前先到达 socket。现改为：连接上某会话 `session.snapshot` 请求在途期间，在线 `session.delta`（带 `eventSeq`）按会话进入缓冲（上限 4096 条防爆内存，超限提前释放），在 `handleText` **写出快照响应帧之后**再释放；成功快照释放时丢弃 `eventSeq <= lastSeq` 的持久增量（基线已含），缓冲增量不重复触发已丢弃事件。
- `turnsOfRecords` 对记录**稳定按 `seq` 排序**并用 `seenSeq` 去重；窗口切在回合中间（无 `turn/start`）时，切片回合的 `turn.seq` 取该回合首条真实 entry 的 `seq`（不再硬编码为 `0`）；`pageTurns`/`turnsAbove` 同样按 `seq` 去重。快照 `hasMore` 仍只描述本次投影页（既有测试语义不变）。
- 客户端合并守卫（iOS `SessionStore` 与 Android `SessionStore`/`TranscriptController` 均已落地，双方细节以其测试锁定为准）：
  - 每条 `session.delta` 必须核对顶层 `sessionId == 当前选中/目标 sessionId`；切会话后迟到的旧会话增量直接丢弃。
  - 异步快照落地前复核「当前选中会话 id + 请求代次/水位」：`lastSeq < sinceSeq`、基线锚点已变或本地水位已越过应答 `lastSeq` 时不得硬合并（丢弃迟到 `since` 或回退整窗 `reset`）。合并/去重键用持久 `entry.seq` 或 `message.id`，绝不用数组下标。
  - iOS 非空 `since` 增量合并落地顺序：`SnapshotUserMessageReconcile.mergingBaseline` 产出的合并数组必须先赋给 `transcript`（`transcript = merged`），再执行 `recomputeTranscriptUsage()` / `rebaseTurnCursor()` / `repaintOutboxRows()` / `persistCache`，保证内存转录、`lastSeq`、marker 与磁盘缓存一致，不能只推进游标/缓存而漏改 `transcript`。
  - 冷/归档/子会话基线读取要有超时与说明态，不得让 `openSession` 永久挂在加载态（Android `TranscriptController` 增加打开基线超时 `noteBaselineTimeout` 与非关键控件并发加载）。

### 43.4 `accepted:true` 不等于 `user/message` 已落盘（已发送状态与 Outbox 对账）

宿主在提示进入 agent 收件箱（`agent/inbox/spliced`）时即对 `session.prompt` 回 `accepted:true`，而持久 `user/message` 要等 agent 循环消费收件箱时才追加。客户端只按快照 `turns` 替换本地转录会把「已 accepted 但尚未出队消费」的消息误判为未发送/丢失，随后真回执到达又造成重复。两端统一遵守：

1. **稳定 `requestId` 与精确认领**：Outbox 项跨重试、重连保持同一 `requestId`；`user-message` 回执优先按 `optimisticId == requestId` 认领乐观行并保留 UI 行 id，仅在 `optimisticId` 缺席时回退文本 `expectEcho` 匹配。禁止只靠文本匹配（并发两条同文提示必错配）。
2. **快照保留未回执乐观行 + 队列按 `rpcId` 精确对账**：收到 `accepted` 从 Outbox 出队后，若尚未看到对应 `user-message` 持久回执，重连/`reset` 快照落地时必须保留这些「已 accepted 未回声」挂起行，并去重快照中已含同 `requestId`（`source.rpcId`/`optimisticId`）的行；具备 `queue.v1` 时调用 `session.queue` 与宿主收件箱对账：
   - 桥在 `session.queue.items[]` 提供可选 `rpcId`（见 §42.3）。客户端只在队列项带**非空 `rpcId`** 时，将它与当前会话 Outbox 项的 `requestId`/`requestID` 做**精确字符串相等**匹配；**绝不按 `text` 相等匹配或删除 Outbox**。队列项缺 `rpcId`（旧桥/宿主未提供）或未精确命中的 Outbox 项原样保留，既不误删也不触发自动重发（尤其状态未知写绝不盲重发）。
   - 命中后从内存与持久化 Outbox 移除该 Outbox 项并迁移既有气泡，**不发送 `session.prompt`**：清理 `transcript` 与 `queuedBehindTurn` 中对应气泡的 `delivery`/`deliveryFailure`/`isError`/`_outboxEntryID`（Android `outboxEntryId`）悬挂标记。两端均认领同会话全部精确匹配项（含先前失败或结果未知的 Outbox 项，Android 不按 `failure` 过滤）：iOS 共享 `acceptOutboxEntry` 并登记 `optimisticPrompts`/`expectEcho`（已跟踪不重复登记）等待 `user-message` 回声，`deliverQueued` 完成路径复用同一函数；Android 同时清理 `composerError`/`errorMessage` 并保留 `requestId` 供后续 `optimisticId` 回声认领。断链重连只补发确定 `not_sent` 的项。
3. **文件/纯文件行恢复**：快照投影若省略纯文件块或原始 entry 中的文件块，客户端从原始快照 entry 恢复 `files` 行显示（iOS `ComposerReconcile` 等已有测试锁定），并按 entry `seq`/`messageId` 去重。
4. **父子与多会话隔离**：查看子代理对话时切回父会话，子会话未完成的快照/增量不得覆盖父会话当前页；跨会话草稿按 `(hostId, sessionId)` 隔离持久化（iOS `DraftPersistence`、Android Room/草稿存储）。

---

## 44. 任务看板模型目录、patch 与失败语义补充（2026-12-28，独立追加）

状态：**追加 + 局部澄清 §12.3**。不改 §12 其它历史文字；本节记录 `dsh-web` 侧 `dsh-task-board-remote`、`dsh-task-board` 与 Whale 两端已落地的实际契约。§12.3 规定 `board.options.verification.catalog` 是手机读取模型目录的位置，实际运行中 `dsh-task-board-remote` 曾只返回顶层 `{catalog, meta}`，导致两端 `options.catalog` 读为 `nil/null`；同时暴露模型选择清空档位、显式模型被静默替换和并发写回退覆盖等缺陷（根因见 §43 引用的缺陷记录）。

### 44.1 `board.options` 实际响应形状

`dsh-task-board-remote` 的 `optionsAnswer` 现返回：

```json
{
  "catalog": { "default": { "provider": "…", "model": "…" }, "groups": [ … ] },
  "verification": { "catalog": { "…与顶层 catalog 为同一对象…" } },
  "meta": { "sessionDefaultPermission": "…", "maxSubtaskDepth": 1, "cardDefaults": { "…": "…" } }
}
```

精确语义：

- `catalog`（顶层）与 `verification.catalog` 同时下发且指向**同一个完整宿主模型目录对象**；顶层 `catalog` 供直接读取者兼容，`verification.catalog` 供按 §12.3 实现的 Whale 客户端读取。
- 此 `board.options` 方法返回的 `verification` 当前**只含 `catalog`**（不含 §12.3 示意里完整 settings 文档的 `settings`/`contract` 键）；客户端不得因为 `verification.settings` 缺席就把整个 `verification.catalog` 判为无效。看板设置本身仍从 `board.snapshot` 的 `snapshot` 读取。
- `meta` **只包含宿主快照中实际已定义的键**，键集合为 `sessionDefaultPermission`、`cardDefaults`、`maxSubtaskDepth` 三者子集；未配置 `cardDefaults` 时该键缺席（不是空对象冒充已配置）。模型条目的 `id` 是裸 model id（如 `deepseek-chat`），分组 `id` 是 provider id（如 `deepseek`）；模型分组还携带该模型声明的 `reasoning.efforts` 与 `reasoning.defaultEffort`。
- 模型目录解析失败或宿主目录为空对象时，`board.options` 回 `board-unavailable`（宿主能力不存在仍为 `unknown-method`，由桥扩展缝转发）。
- **Whale 两端解析优先级**：非空的顶层 `catalog`（有 `default` 或非空 `groups`）优先；否则回退 `verification.catalog`；都不可用时 `catalog = nil/null`。两端都把 `catalog == nil`（或空目录）理解为「宿主暂时未能发布目录」而非「空白名单封禁所有模型」——模型与档位最终仍由宿主 `selectModel` 裁决（Android `BoardRules.isCatalogSelection` 明确允许此态）。目录仍不长期离线缓存为权威。

### 44.2 `board.apply` update patch 的保留与清除语义

`board.apply` 的 `update` 动作 `patch` 中，目标四字段 `model`、`reasoningEffort`、`workspaceId`、`mode` 统一遵循：

| 调用方传法 | 宿主语义 |
|---|---|
| **省略该键**（JSON 中不出现） | **保留**卡片已存值不变 |
| 非空字符串 | 更新为该值（`model` 推荐传 `"<group.id>/<model.id>"` 即 `<provider>/<model>`；宿主兼容裸 model id，但跨 provider 同名模型会有歧义，客户端模型菜单必须用分组 id 拼全限定名） |
| `""`（空串）或 `null` | **清除**该字段钉住值（回到默认/未钉住）。其中 `model:""` 或 `model:null` **只清模型钉住，不清已存 `reasoningEffort`**；清 `reasoningEffort` 须显式传 `reasoningEffort:""` 或 `null` |
| 非字符串类型（数字、布尔、对象、数组） | 严格协议校验拒绝 |

- **手机模型选择器硬规则**：用户只改模型时，patch 只带 `{kind:"update", taskId, patch:{model:"<provider>/<model>"}}`，**绝不附带 `reasoningEffort:""`**。只有用户显式选择「默认/清除档位」时才发 `reasoningEffort:""`（或 `null`）。选择档位时也仅提交对应 `reasoningEffort` 值。新建卡片界面可选钉模型/档位（Android/iOS 新建卡片均可选目标；未选模型时不能单独钉 effort）。
- 其它字段（标题、描述、prompt、tags、permission、reuseSession 等）语义与 §12.3 一致；宿主仍是所有门禁的唯一裁决者，同步拒绝回 `board-refused`（`msg` 为宿主原文）或 `invalid-args`。

### 44.3 显式模型被 `selectModel` 拒绝后的失败落账（异步事实）

- `board.apply` 的 `run`/`rerun` 在宿主内是**异步入队启动**：RPC 当次成功响应先回 `running` 状态快照，且会话 `sessionId` 在 `selectModel` 之前就通过 `onSession` 绑定到执行记录上。因此**不能凭当次 `board.apply` 返回 ok 或执行记录已有 `sessionId` 判定模型选择成功**。
- 看板宿主 runner 的新规则（`ModelSelectionError`，`code = "model-selection-failed"`）：
  - 卡片**显式钉住 `task.model`** 时，调用宿主 `session/selectModel` 无论是否带 effort、无论钉的是全限定名还是裸 model id，只要被拒绝或抛错，立即抛 `ModelSelectionError` 终止 launch，**绝不 `console.warn` 后继续用默认模型发 Prompt**。Prompt **零入队**。
  - 仅钉 `reasoningEffort` 而未钉模型、但显式档位被宿主确认拒绝的原路径也失败关闭；**只有未钉模型的卡片**在模型未显式钉住等允许路径下才可回退会话/宿主默认模型。
  - 失败捕获经宿主 `ledger.settle` 单次原子结算：该 execution 记录 `result:"failed"`、所属卡片列为 `failed`、`endedAt` 非空、`error` 为含 `refused the model selection "<provider>/<model>"` 原因的错误句，并写入持久字段 **`errorCode: "model-selection-failed"`**（`snapshot().tasks[].executions[]`、持久化 `ledger-v2.json` 与导出投影均保留该键；`dsh-task-board-remote` 的 slimSnapshot 不剥离 execution 字段）。随后通过 `board.changed` 通知客户端重取 `board.snapshot` 呈现。
- 会话既有 effort 保留：会话上选择模型时，若任务未指定 `reasoningEffort`，runner 读取会话 `modelSelection`（`next ?? lastUsed`）中目标模型声明支持的 `reasoningEffort` 一并传给 `selectModel`（因底层 `AgentModel.select` 省略 effort 会覆盖清除已有档位）；目标模型不支持该档位则不带。任务显式指定了模型+effort override 时直接重断言，不再额外读投影。

### 44.4 Whale 看板客户端并发与乐观回滚加固（无 wire 变更）

- 两端 `BoardSnapshot.projecting` 对 `update` 做字段级乐观投影（只覆盖 patch 中非 nil 的目标字段，`""`/空白目标在本地投影中归一为清除），拒绝/失败时回滚到写前快照；非乐观可表达动作（create/run/schedule 等）不伪造本地结果。
- **iOS**：`BoardStore.apply` 改为 FIFO `writeQueue` 串行排空（每个调用方 await 自己那次写的真实结果），不再在 `applying == true` 时直接丢弃后续滑动/连点写操作；列表与详情按单卡片或 `writingTasks` 集合禁用本地写中卡片而不是全局锁死其它卡片。回滚带 `ifRevisionIs` 水位检查；采纳服务端快照后走 `catchUp()`。
- **Android**：回滚增加**实例同一性检查**（`current.snapshot === expected && revision == projectedRevision`），防止写期间同 revision 的宿主并发读取落地后被旧乐观快照覆盖；写后 `catchUp()` 与 `refresh()` 共用 `refreshMutex` 串行化。同步 token 修正：`board.apply` 应答通常不带 `token`，采纳时保留上一次已采纳读快照的 `adoptedToken`（只有明确 `reset` 读才允许清空缺失 token），避免后续增量请求因 token 意外退化而频繁全量重取。
- 两端单测分别覆盖：顶层/旧目录优先级与 `null` 目录、model-only patch 省略 effort、拒绝回滚、并发写不丢、token 保留与同 revision 并发读不回退（Android `BoardModelHotfixTest`、`BoardModelsTest` 等；iOS `BoardStoreTests` 新增用例——iOS 用例在 Windows 上未运行，见 §44.5）。

### 44.5 本节验证与未验证边界（如实声明）

- 本机（Windows）已实际运行并通过：`dsh-web` 的 `dsh-remote-bridge`（`tsgo` typecheck + Vitest 100 文件 / 1345 passed / 6 skipped）、`dsh-task-board`（typecheck + 129 文件通过 / 1449 passed / 1 skipped）、`dsh-task-board-remote`（typecheck + 5 文件 / 44 passed）；Whale Android `assembleDebug` 与 `testDebugUnitTest --rerun`（测试 JVM 环回 hosts 覆盖下 477/477 通过；本机 TUN 裸跑会把 MockWebServer 绑到 198.18.0.1 使 38 项既有路由测试失败）。
- **未验证**：iOS/macOS 工具链在当前 Windows 环境不存在，所有 iOS `RemoteKitTests`（含 `BoardStoreTests`、`ComposerOpsV23Tests`、`HostMultiHostTests`、`OpsConsoleTests`）只新增/更新了源码而**未在本机编译运行**；未做物理 iPhone 17 与 Android 真机验收；未做真实在线 DSH 宿主上的多子代理并发重连压测、真实 PTY 终端联调、真实 Firebase/APNs 密钥投递（FCM 测试用内存 RSA 密钥与 stub fetch）、真实 Cron/RRULE 定时投递或跨网多宿主切换。账号中继对 `approvalId`/`hostTag` 的透传与 Android 切机 `pairedClients=0` 审批撤回窗口均为未验收风险项。

## 45. 会话过程、文件和改动的只读投影（2026-12-30，独立追加）

- `session.snapshot`（含 `sinceSeq`）、`session.history` 和 `session.history.deep` 请求新增可选布尔字段 `includeWork`。两端对会话阅读请求置 `true`。旧桥忽略该字段，未设置的客户端仍沿用原投影；不改变 v1 路由、游标、帧预算、写权限或 `hello.cap`。
- 新桥在分页前把 `tool/ptc-dispatch-start` / `tool/ptc-dispatch` 中的 `todo_write`、`read`、`read_image`、`edit`、`write`、`apply_patch` 转为既有 `tool/call` / `tool/result`，以 `subCallId` 配对，保留原 `seq` 和时间戳。会话订阅发同形 `tool-call` / `tool-result` 增量。只投影待办的 `content/status` 或 `file_path`；不转发子调用原始输出、命令或脚本。
- 请求开启后，`tool-result.meta?` 可含 `path`、`operation`、`diffs:[{path,oldText,newText}]`。`oldText` 可为 `null`。参数和差异各受 256 KiB 限制；超限不发送截断的差异集。仅确认新建的 `write` 才能把内容当作整份新增。
- 底部计划取当前回合最后成功的整表，空表清空，失败或未结束的请求不覆盖。文件按当前会话已载入记录里的路径或附件 ID 区分；增删为已收到的成功操作片段之和，行号相对片段，不是工作树相对 Git 的净变更。旧桥、历史尚未加载或没有差异的结果不保证完整，不根据脚本源码或工具标题猜测变更。

## 46. 个人自建中继 `standalone-v1`（独立扩展）

本节只适用于管理员和宿主都显式选择的个人实例。默认启动、§37 的 Host 寻址、授权和原有自建入口不变。独立入口不是业务身份；仍按公网执行设备配对、AEAD 和单一写入者约束。

### 46.1 身份、邀请与租约

- `publicOrigin` 为规范 `wss://host[:port]`，最多 300 个 ASCII 字节。小写 DNS（至少两段，国际化域名用 A-label）或规范 IP，IPv6 带方括号，省略 443；禁止 userinfo、路径、查询、fragment、通配、回环、未指定地址、区域标识和官方 `dsh-market.com`、`relay.chatwithai.icu` 及其子域。显式端口限 1–65535。服务按此核对所有 HTTP authority，不信任转发头。
- 本机交互领取一行 JSON（最多 2 KiB）：`{"relay":"standalone-v1","publicOrigin":"wss://relay.example.org:8848","instanceId":"<32位小写hex>","invite":"<43位base64url>","expiresAt":<Unix秒>,"pin":"<可选的43位base64url>"}`。`pin` 没有时省略。实例 ID 为本机随机生成的 P-256 身份公钥 DER SubjectPublicKeyInfo 的 SHA-256 前 16 字节（小写十六进制），不是管理凭据或证书信任锚；邀请、宿主独立生成的租约 `secret` 均为 32 随机字节、无填充 base64url。邀请 600 秒有效，服务器仅保存摘要，一次消费，可本机作废。宿主在发出秘密前核对地址、证书、过期时间及无凭据 HTTPS `GET /healthz` 的 `{ok:true,relay:"standalone-v1",instanceId,publicOrigin}`；所有请求和升级禁止重定向。
- 宿主先将新的 `id`（`[a-z0-9]{16}`）、`secret`、预期实例、入口及信任约束存入当前配置专属的受保护待绑定记录，不保存邀请。HTTPS `PUT /v1/relay/claim` 仅接收 JSON `{instanceId,id,secret,invite?}`；首领必须带邀请，服务在同一事务校验容量、消费邀请、写入租约和路由。响应丢失时用同一身份不带邀请续认，已存在同一租约不得再消费邀请。`grant` 即使为空也拒绝。
- 成功 200：`{mode:"bridge",instanceId,publicOrigin,routeId,expiresAt,bridge:{endpoint:"wss://<同一authority>/__relay/connector",instance:id,credential:"lease-secret"}}`。`routeId` 是 16 随机字节无填充 base64url，语法 `[A-Za-z0-9_-]{22}`。核对全部身份、路由、地址与到期时间（Unix 秒）；有效期 24 小时，建议每 6 小时续租，过期停止转发但保留归属和容量。按原桥协议 `GET /__relay/connector?id=<id>`，仅以 `Authorization: Bearer <secret>` 附挂。
- HTTPS `POST /v1/relay/release` 仅 `{instanceId,id,secret}`，成功 `{ok:true}`。释放或本地吊销永久作废原 id、凭据及路由，关闭该租约的全部连接，不波及其他路由。重启、退出、临时断线都不是释放。错误体 `{error,retryAfterMs?}`：400 `invalid-params` / `route-required` 要求检查格式或升级，403 `auth-failed` / `invite-invalid` / `lease-stale` 核对身份或授权，404 `unknown-id` / `unknown-route` 重新导入或扫码，409 `capacity` / `instance-mismatch` 停止并核对配置，421 `origin-mismatch` 停止发送凭据，429 `rate-limited` 退避，502 `connector-offline` 检查宿主；不可切到官方。

### 46.2 配对、选路和 TLS

- 宿主确认已附挂且用户确认切换后才展示 `wss://relay.example.org:8848/ios/v1#token=<一次性值>&relay=standalone-v1&route=<routeId>`。可追加 `&pin=<指纹>` 和 §41 的 `&lan=<编码后的私网提示>`；均只在本地解析。token 非空，最长 1024 字节。拒绝重复字段、查询参数、未知版本、孤立 route/pin 或缺少路由，不能按老格式重试。手机展示目的入口及路由供确认，密钥、管理邀请不入码。
- 系统信任路径按 TLS 标准校验；IP 要求 IP SAN。仅 IP 专用自签模式允许 `pin`，为实例 P-256 证书公钥 DER SubjectPublicKeyInfo 的 SHA-256 无填充 base64url；管理员本机带外传给宿主，宿主原样随码传手机。只在该 IP、端口的专用连接中，核对证书有效期、IP SAN、指纹并以该证书为受限信任锚；不从未认证响应学习，不全局放宽校验。续签复用原密钥，换钥须重新导入并扫码。不支持时明确拒绝并提示使用系统可信证书。
- 账本与保险库可选字段 `relayProvider:"standalone-v1"`、`publicOrigin`、`routeId`、`relayPin?`。缺省整组按旧逻辑；残缺/未知组不得降级。绑定前以提供方、入口、路由区分，之后核验宿主身份；同入口不同路由不共享凭据。仅向精确绑定的 WSS origin 发 `GET /ios/v1`，移除查询和 fragment，单一 `X-Whale-Route: <routeId>`；禁止重定向，直连及官方不带此头。中继消费该头；无默认路由。只允许本宿主认证直连和该自建入口，禁用付费公告、Grant 和官方备用，所有路径强制 AEAD。

### 46.3 协商式交互调度

仅独立会话双方在 `hello.cap` / `hello.r.capabilities` 同时声明 `frame.packet.v1` 和 `relay.schedule.v1` 后启用。此时 §41.12 的 `pkt` 也可上行（上行只用 `raw`），字段顺序以 `{"t":"pkt","v":1,` 开头，id 为 8–32 个 base64url 字符；保持原重组上限和错误隔离。只允许**无因果依赖**的任务在片间交错：心跳控制、交互、实时输出、历史附件、后台同步，有界轮转防止饥饿。业务写入和同一有序事件序列不得重排。先调度再封包编号，重传只用原密文。未协商走旧路径；关闭扩展不换提供方。Go 按流与字节限额公平写入，不读取业务、不改变商业队列。
