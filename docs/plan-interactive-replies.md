# iOS 遥控器 · 可交互回复（协议 §35 `ui.v1`）方案

状态：草案（2026-10-26）。本文件是「agent 在会话里回复一块可交互界面」这件事的决定载体：方向、线路形状、落点与验收口径都记在这里，取舍不散在对话里。

## 0. 一句话

agent 调一个宿主工具，把一段自包含 HTML 交给会话；手机在会话行里用受控 WKWebView 渲染它，用户点按钮/提交表单时，动作作为一个**结构化事件**成为那个工具调用的返回值；桌面 Web GUI 同步渲染同一块界面。

## 1. 已定的方向（2026-10-26，宝宝确认）

| 轴 | 决定 |
|---|---|
| 落点 | 本仓 Whale 原生 iOS（`Remote/`）＋ `~/code/dsh-web`（宿主 `packages/dsh-remote-bridge` 与桌面渲染） |
| 渲染 | **受控 WKWebView**：agent 写 HTML/JS，不再走原生组件闭集 |
| 通道 | 协议 v1 追加 **§35 `ui.v1`**（能力名 + `ui.request` 事件 + `ui.event` 方法），老客户端逐字节不变 |
| 回写 | **结构化事件**：宿主把用户动作作为该工具调用的结果交回 agent |
| 生命周期 | 持久会话行：重进会话逐行重建，行仍可交互 |
| 沙箱 | 允许 https 外链资源（CDN 库、图片） |
| 桌面端 | Web GUI 同步渲染，不只手机端 |

**由上面六条推出的两条后果**，先写在这里，因为它们会被误读：

1. **卡是「一次交互一个工具调用」**：`ui.present` 阻塞到用户第一次动作即结算（与 §11 的提问同款），结算后卡仍在历史里、页面内的悬停/图例/滚动照旧可用，但**动作不再回宿主**。要让卡继续接受动作，是 agent 再调一次 `ui.present`。
2. **历史里的每一行都要能重建**，所以「活 WebView」必须有上限：进入视口才实例化、离开视口按 LRU 释放。这一条按宝宝选的「逐行重建且仍可交互」实现，只是不在屏幕外维持实例。
3. **手机端的卡挂靠既有的 `tool-call` 行**，不新增转录 kind：`ui.present` 的工具调用本来就会在转录里留一行，HTML 另存 `ui_card` 表按 `callId` 取。这样既不碰 `TranscriptItem.Kind`（它一旦加 case 就会打穿 `SessionDetailView` 五处穷举 switch），也让"行"与"卡"天然同 id。

## 2. 目标与不做什么

**目标**：agent 回复的界面能在会话里被看见、被操作；操作以结构化形状回到 agent；同一块界面在手机与桌面都成立。

**不做**：

- 不做原生组件闭集（那是被否掉的备选，见 §9）。
- 不让 agent 注入原生代码或在 App 进程里跑任意 Swift。
- 不让宿主下发一个 URL 让手机去取整页：内容一律内联进帧。
- 不做手机端离线的第三方内容缓存：断网时外链资源就是不到位（这是宝宝选「允许 https 外链」的价格，写在规格里而不是埋在实现里）。

## 3. 线路规范 §35 `ui.v1`（草案，落地时逐字进 `docs/protocol-v1.md`）

### 35.1 能力与 minor

| 项 | 约定 |
|---|---|
| `hello.cap`（客户端） | 末尾追加 `ui.v1`（渲染 `ui.request`、可发 `ui.event`）与 `ui.list.v1`（每条新连接问一次 `ui.list` 对账） |
| `hello.r.capabilities`（宿主） | 只有真实现了这一半的桥才追加同名两项；未公告时客户端一帧都不发 |
| `hello.r.minor` | `20` → `21` |
| `proto` | 仍为 `1` |

能力名是**公告不是协商**（§13.1、§24.1 同一判据）：客户端声明、宿主公告，双向缺一即当作不存在，绝不回退成"没有卡"。

### 35.2 新事件 `ui.request`

```json
{ "sessionId": "session-…",
  "callId": "ui:…",
  "state": "open" | "settled",
  "title": "可用内存采样",
  "html": "<!doctype html>…",
  "height": 320,
  "expiresAt": 1761300000000 }
```

- 只在接收方声明了 `ui.v1` 时推送。同一 `callId` 会再次公告：先 `open`；宿主改动它自己的 deadline 时仍是 `open`（只更新 `expiresAt`）；结算时 `settled`。客户端按 `callId` **就地更新**，永不叠第二张卡。
- `callId` 对客户端是 **opaque 句柄**：带宿主 `ToolCallId` 的用宿主的，其余的由 bridge 铸造（前缀 `ui:`）。不从它推断任何东西。
- `html` 是**整页自包含文档**（`<!doctype html>` 起）。上限 **256 KiB**（UTF-8 字节）：超限的调用在宿主侧就按 `invalid-args` 拒绝，不下发帧——上限必须在宿主，因为客户端拒收等于让 agent 白等。
- `title` 可选，卡头一行；缺省时卡头只显示状态。
- `height` 可选，单位 pt，是宿主建议的初始高度；客户端仍自测真实内容高度，并以自测为准。
- `expiresAt` 可选，epoch **毫秒**，只有带 `timeout` 的呈现才有；阻塞式呈现（工具 schema 不声明 `timeout`）永不携带——bridge 不发明超时。
- **帧里没有 `url`**：不存在"宿主给地址、手机去取"这种形状。

### 35.3 新方法 `ui.event`

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"ui.event", p:{sessionId, callId, event:{type, payload?}}}` |
| 应答 | `{t:"res", id, ok:true, r:{ok:true}}` |

- `event.type` 是 **agent 自己定义的闭集**（`submit`/`choose`/`run`/…）：客户端只搬运，不解释、不校验取值范围，也不因为不认识而拦截。
- `event.payload` 可选，任意 JSON，**上限 8 KiB**（UTF-8 字节），超限回 `invalid-args`。
- **第一条 `ui.event` 即结算**：bridge 把它作为该工具调用的返回值交给 agent，并推一条 `state=settled`。此后同一 `callId` 再来的事件回 `ui-settled`。
- 错误码：`ui-unknown`（不是本 bridge 认领的 `callId`）、`ui-settled`（已结算）、`invalid-args`；宿主错误原样穿过。客户端码表保持开放：`ui-unknown` 之外的未知码不得被读成"卡已消失"。

### 35.4 新方法 `ui.list`（对账）

| 方向 | 帧 |
|---|---|
| 请求 | `{t:"req", id, m:"ui.list", p:{}}` |
| 应答 | `{t:"res", id, ok:true, r:{cards:[{key, sessionId, state, payload}], complete:true}}` |

与 §24.2 同构、同样**只读**（不认领、不改 deadline、不写宿主状态）：`key = "<sessionId>/<callId>"`，`payload` 是 `ui.request` 的 `p` 逐字，`settled` 不出现在列表里，`complete` 今天恒 `true`。错误码同 §24.2 加 `ui-list-unavailable`。

**为什么必须有它**：手机重启后盘上有一张 `open` 的卡，而桥可能早已撤回；没有这次读，客户端只能靠"卡多旧""会话在不在跑"猜，§24.5 已经明确否掉了这类启发式——猜错的代价是把真活卡变成只读。

### 35.5 重放与对账

- **重放**：任一已配对连接在 `hello` 里声明 `ui.v1` 时，bridge 把它仍持有的每张卡按自己的 `state` 逐条 `ui.request` 重放给这条连接（复用 §11.1 的重放机制，`hub.ts:176 / :234-245` 那条路径）。
- **宽限窗口**：最后一部配对设备离开后，桥**不立刻**撤回卡片，沿用 §11.5 的 `QUESTION_CLAIM_GRACE_MS`（60 秒）语义与判据：窗口只由"最后一次配对设备离开"启动、桥卸载立即释放。窗口到期才把卡交还给宿主的答案链（宿主侧等同超时）。
- **对账**：客户端按 §24.3 的四条件执行（宿主公告 `ui.list.v1`、应答 `ok`、`complete == true`、每行可解析），满足才退休"列表里没有的"卡；任何一条不满足就这一轮不退休任何卡，只记日志。

### 35.6 兼容性

- **老客户端 + 新桥**：不声明 `ui.v1` → 一帧都收不到；`ui.event`/`ui.list` 回 `unknown-method`；其余逐字节不变。
- **新客户端 + 老桥**：`capabilities` 里没有 `ui.v1` → 客户端不渲染任何卡、不发任何帧，且**不得**把"没有这个能力"显示成错误态。
- **新客户端 + 新桥**：`hello.r.minor=21`，`capabilities` 多两项；除本节新增的事件与两个方法外没有任何字段或语义变化。
- 宿主侧的模型工具是**新增**的：老会话、老 prompt 不受影响；工具名进宿主工具表后，只有新回合才可能被调用。

### 35.7 客户端的沙箱规则（规范的一部分，两端各自实现同一套）

线路不携带策略字段：**策略是客户端的事实，不是 agent 的可选项**。手机端与桌面端都按这张表实现，任何一端放宽都要在规格里改这一节。

| 项 | 规则 |
|---|---|
| 顶层导航 | 除 App 自己加载的文档外一律拒绝；`window.open`、`target=_blank`、跨文档跳转全拦 |
| 子资源 | 只许 `https:` 与内联（`data:`/`blob:`）；`http:`、`ws:`、`file:` 一律拒 |
| 站点数据 | 非持久：不共享 cookie、不写 localStorage 到磁盘、不跨卡复用进程外状态 |
| JS → 原生 | 唯一通道是 `webkit.messageHandlers.dshui`，只接受 `{type, payload}`，`payload` ≤ 8 KiB；其它 handler 名不存在 |
| 自动播放 / 媒体 | 自动播放关；相机、麦克风、定位、剪贴板读取一律拒绝 |
| 调试 | `isInspectable` 在 release 构建为 `false` |
| 上限 | `html` ≤ 256 KiB（宿主侧同口径拒绝），单卡 WebView 只加载一次 |

已知价格（写在规格里而不是埋在实现里）：允许 `https` 子资源意味着**agent 写的页面可以把卡片里的数据发到外部地址**。这是宝宝 2026-10-26 的选择；缓解手段是站点数据非持久 + 无凭据可用 + 用户可见的卡头，而不是拦网络。

## 4. 宿主侧（`~/code/dsh-web/packages/dsh-remote-bridge`）

落点已侦察（只读，未改）：

| 改动 | 位置 |
|---|---|
| 能力名 `ui.v1`/`ui.list.v1` | `src/core/protocol.ts:60-399` 的 `CAP_*` 区 + `SERVED_CAPABILITIES:658-680` + `MINOR:636` |
| `ui.request` 主题 | `protocol.ts:48-52` `TOPIC_*`；发送走 `hub.broadcastTo(CAP_UI, …)`（`hub.ts:273-280`，门禁 `:279`） |
| `ui.event`/`ui.list` 方法 | `protocol.ts:34-46` `METHOD_*` + `KNOWN_METHODS:413-453`；分派 `connection.ts:955-977`；每通道门禁 `:854-930` |
| 认领注册表 | 新增 `src/core/ui.ts`，照 `src/core/questions.ts:410-553`（持有 Promise、settle/fail/withdraw、deadline、`withdrawAll`） |
| 模型工具 `ui.present` | 新增 `src/host/ui-tools.ts`：`defineTool`（`@deepseek-ai/dsh-tools`）+ `ctx.tools.register` in `ctx.effect`，样板 `dsh-browser-view/src/host/tools.ts:150-193`；`execute` 里广播并 await 注册表，监听 `exec.signal` |
| 装配 | `src/index.ts:73` `inject` 加 `'tools'`；`hub.ts` 增 publish/replay；`connection.ts` 增 handler |
| 文案与文档 | `README.md` / `README.zh.md` / `README.i18n.yaml` 能力表 |
| 测试 | 新增 `tests/ui.spec.ts`，样板 `tests/questions.spec.ts` |

工具签名（草案）：

```
ui.present { html: string, title?: string, height?: number, timeout?: number }
  -> { ok: true, event: { type: string, payload?: unknown } }
   | { ok: false, reason: "timeout" | "cancelled" | "unavailable" }
```

- 工具的 `description` 是**唯一教模型怎么写 HTML 的地方**：自包含文档、不许顶层跳转、外链只许 https、`dshui` 通道形状、256 KiB 上限。它跟代码同一个变更落地。
- 工具在**旧会话**里不出现；没有声明 `ui.v1` 的手机在线时，工具仍可被调用，但没有接收方 → 立即返回 `{ok:false, reason:"unavailable"}`，不占用宿主的等待（判据与 §11.3 的认领排他一致）。
- **生效条件**：`lib/` 是构建产物且被 gitignore，宿主只在启动时读 `lib/index.js`；`pnpm dev:watch` 不管宿主半区 → 改完必须 `pnpm --filter @linxin666/dsh-remote-bridge build`，**并由宝宝重启 desktop profile**。本轮不自行重启宿主。

## 5. 客户端侧（本仓 `Remote/`）

落点已侦察（只读，未改）：

| 改动 | 位置 |
|---|---|
| 能力名 | `RemoteKit/ProtocolV1.swift:24-277` 加常量、`:332-339` 追加到末尾（顺序不动既有项） |
| 事件主题 / 方法 / 错误码 | `ProtocolV1.swift` 的 `Topic`(:509-522)、`Method`(:371-506)、`Code`(:548-637) |
| 帧解析 | 新文件 `RemoteKit/UISurface.swift`，照 `Questions.swift:133/203/241` 的纯编解码 |
| 分发 | `SessionStore.swift:1207-1226` 的 if 链——**必须放在 `guard topic == sessionDelta` 之前**，否则帧永远进不来 |
| 状态与落盘 | 新表 `ui_card`（key 一行，照 `TranscriptCache.swift:163-172` 的 `pending_card`），**不进 `transcript.items` blob**：卡片 HTML 可能上百 KB，塞进整段 blob 会让每次序列化都搬它 |
| 会话行 | `Transcript.swift:33-40` 的 `Kind` 加 `uiCard`；快照渲染 `:548-706`；行只带 `callId` + `title`，HTML 在 `ui_card` 表里按 key 取 |
| 行渲染 | `SessionDetailView.swift` 的 `TranscriptRow` 加分支；五处穷举 switch（`:2790/:2823/:2835/:2849/:2897`）与 `Transcript.swift:296` 必须补齐 |
| WebView 容器 | 新文件 `App/UISurfaceView.swift`（`UIViewRepresentable` 包 `WKWebView`）+ `App/UISurfacePool.swift`（LRU，默认 3 个活体） |
| 发送动作 | `SessionStore.sendUIEvent(sessionId:callId:event:)`，成功或 `ui-unknown`/`ui-settled` 才退休（照 `answerQuestion:3798-3812`） |

- 卡的生命周期与提问卡同构：`open` 折成卡 → 落盘 → 启动 `restorePendingCards` 恢复 → 声明后重放/对账 → `settled` 或 `ui-unknown`/`ui-settled` 才退休。
- 行与卡的连接：行上只有 `callId`；卡被退休后行仍在，渲染成**只读快照**（同一条 HTML，不挂事件通道），并在卡头标出它的结局。这一条让"持久行"与"退休"不再冲突。

## 6. 桌面端（Web GUI）

侦察结论（只读，2026-10-26）：

- **槽是开放的**：`conversation.chat.node`（keyed，key 是 `ChatNodeKind`）可替换某个节点的渲染器——同 key 不同 priority 共存、最低 priority 生效；追加型槽有 `turnTail`、`assistant-actions`。证据：`@deepseek-ai/dsh-client-ui-chat@0.2.1-rc.3/lib/types/client/contract/slots.d.ts:327-343`、`dsh-client-ui-slots/lib/types/index.d.ts:773-779`；最小注入例 `packages/dsh-message-edit/src/client/index.ts:45-56`。
- **但不能凭空插入一条转录行**：`kind ∈ ChatNodeDataMap`（`chat-nodes.d.ts:18-21`，初始为空、由业务模块 merge），必须宿主真的产生该节点。
- 仓内**没有 iframe 内容渲染管线**（唯一 iframe 是 Turnstile 隐藏帧 `packages/dsh-market/src/client/turnstile.ts:24-36`），GUI 的 CSP 未证。

裁决（侦察 G，2026-10-26）：

- **采用 `tool.call.toolview`**（keyed，key 是线路上那个工具名 `ui.present`）：一次 keyed 注册就拿到这张卡的正文，不新增 `ChatNodeKind`、不影子化官方渲染器。依据 `@deepseek-ai/dsh-client-ui-tool/lib/types/client/contract/slots.d.ts:9-23` 明写 "Any name is allowed, including tools registered by your package… unclaimed keys use the generic row"。
- **不采用影子化 `tool-call`**：同 cell 只有最低 priority 的条目渲染（`dsh-client-ui-slots/lib/types/index.d.ts:775-782`），没有"渲染一半交下一个"的机制，影子条目还不能声明已被官方声明的 `tool.call.toolview` 子槽（重复声明抛错）→ 等于复刻整棵官方工具卡。
- **不采用自建专属 kind**：虽然可行（`ChatNodeDataMap` 是 open interface，节点由客户端 assembler 产出、运行时只校验 `key`/`target` 不校验 `kind`），但它的改动面（type merge + `uiConversation.events.register` + node 渲染）比一次 toolview 注册大一倍，而收益只是"卡不寄生在工具卡里"。
- **桌面端本轮只渲染、不作答**：卡头标注「在手机上作答」，页面里的 `dshui` 通知无人接收时给一句可见提示。作答仍只存在于手机侧的那条 socket。
- **未证明**：认证后的 200 响应头是否带 CSP（401 拦住，未取得凭据）；iframe 内联 HTML 在 GUI 里能否真的渲染（需运行时实测，见验收）。

## 7. 增量顺序与任务书

| # | 交付 | 谁 | 依赖 |
|---|---|---|---|
| A | `docs/protocol-v1.md` §35 逐字落地 | 调度者（本文档作者） | 本方案 |
| B | 宿主：能力/事件/方法/认领表/工具/测试/文档 | 子代理 1 | A |
| C | 客户端：RemoteKit §35 客户端 + 单测 | 子代理 2 | A |
| D | App：WebView 容器 + 行渲染 + 池 + UI 用例 | 子代理 3 | C |
| E | 桌面：Web GUI 渲染 + 客户端用例 | 子代理 4 | A、B |
| F | 端到端验收（真宿主 + 手机 + 桌面） | 调度者 | B、C、D、E |

## 8. 验收证据

| 层 | 证据 |
|---|---|
| 协议形状 | `UISurfaceTests.swift`：帧编解码、能力声明断言（照 `QuestionsTests.swift:190`）、`ui.list` 四条件对账、`ui-settled` 退休 |
| 宿主 | `pnpm --filter @linxin666/dsh-remote-bridge test` 的 `tests/ui.spec.ts`：认领、结算、重放、超时、撤回、无客户端时的 `unavailable` |
| App | 新建 `UISurfaceUITests`：卡出现、动作发出、结算后变只读；Duo 模拟器截图（`xcrun simctl io … screenshot`） |
| 真机 | iPhone 17 安装并截图（`xcrun devicectl device capture screenshot`），至少一张真卡 |
| 桌面 | Web GUI 截图，同一份 HTML 渲染出来 |
| 门禁 | 本仓 `make check`；dsh-web `pnpm typecheck && pnpm test && pnpm lint`（+ 该仓要求的 docs/i18n 检查） |

## 9. 被否掉的备选

- **原生组件闭集（JSON 规格 → SwiftUI 渲染）**：落选因为宝宝要"图表 + 按钮 + 表单 + 列表操作"的通用面，闭集要我们替 agent 决定它画得出来什么，而截图那种交互密度注定要不停扩组件。
- **保留 fenced 块（```dsui）由 App 解析**：落选因为桌面端会看到裸 JSON，且流式半截规格没法解析。
- **复用提问通道（泛化 `question.request`）**：落选因为它绑死"一次一题、选项集合"的形状，装不下 HTML 与任意事件。
- **卡答完即收起、不进历史**：落选因为宝宝要持久会话行。
- **完全离线沙箱**：落选因为宝宝要允许 https 外链（价格已写进 §35.7）。

## 10. 风险与未证明

| 风险 | 现状 |
|---|---|
| WKWebView 首次进工程：`project.yml` 无 `frameworks:` 段，`import WebKit` 靠 autolink 是否够 | **未证明**，第一个构建步骤就验证 |
| iOS 27 上 WKWebView × App Group / Secure Enclave 有无冲突 | 仓内 0 条记录，**未证明**；Duo 模拟器 + 真机各验一次 |
| 远端子资源的 ATS 行为（`Info.plist` 现有局部例外，无 `NSAllowsArbitraryLoads`） | **未证明**；用一张引 CDN 的卡验证 |
| 包体与冷启动增量 | 无现成自动口径（`scripts/` 里只有时延与帧时间通道），本轮只记录不设阈值 |
| 历史大量卡片的滚动与内存 | 靠 §1 的 LRU 池缓解，需要在真机上量一次 |
| 阻塞工具在 PTC 模式下的并发/取消策略 | **未证明**；宿主侦察未覆盖，落地时先写一条用例 |
| 宿主重启才能生效 | 需要宝宝手动重启 desktop profile，属人工步骤 |
