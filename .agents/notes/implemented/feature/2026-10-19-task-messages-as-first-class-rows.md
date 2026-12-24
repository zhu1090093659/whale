# Agent Note: 主 agent 与子 agent 的往来成为正文的一行

Status: implemented

## Problem

会话里两个 agent 之间的对话，手机只能在一张折起来的线程卡里读到，正文看不到：

- 子→父：一条 `user/message` 带 `source.kind` 为 `agent-message`/`subagent-settled` 且有 `senderSessionId` 时，渲染器把它挂到那次 run 的线程卡上并 `break`（[Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift) 改动前的 `user/message` 分支）。理由是防止话多的子代理淹没什么都还没说的父会话。
- 父→子：`send_message` 只是一次工具调用，被画成工具卡——一条消息被渲染成一条命令，正文藏在参数里。

桌面版里这些是会话中的一条条消息。手机缺的不是「发消息的输入框」，是**读**：往来在正文里不是一等公民。

## Decision

**给行加分类：`TranscriptItem.task: TaskMessage?`（[TaskMessage.swift](../../../../ios/Sources/RemoteKit/TaskMessage.swift)）。**

- 三种 kind：`relay`（子代理说话）、`notice`（它停了）、`sent`（本会话说出去的话）；方向由 kind 直接得出，正文仍只有一份，留在 `row.text`。
- 子→父：线程 fold 照旧（一次 run 的日志仍然是 run 的），但**不再 break**，同一条消息同时成为正文一行。两处都要，是因为线程回答「这次 run 说了什么」，正文回答「这个会话里谁跟谁说了什么」。
- 父→子：认两种线路形态。PTC 宿主把父→子发成 `tool/ptc-dispatch(-start)` 且 `name == "send_message"`（实测该会话 87 条 `tool/call` 全是 `run_code`，没有一条 `tool/call` 叫 `send_message`）；非 PTC 宿主才是 `tool/call`。「这是不是一次对外发消息」只在 `TaskMessage.isOutboundTool` 一处判断，view 里不许再写字符串。
- **降噪必须同批**：同一对方、同一方向、双方都是 relay 的**连续**消息合并成一行，`count` 记条数，`seqs` 记它吞过哪些 seq（重放时还认得出来）；notice 永不参与合并；对方未知的消息永不合并（否则等于把两个子代理的话拼成一句）。
- 去重身份：`senderSessionId + seq`，outbound 再加 `callID`。增量重渲染时 `SnapshotMerge` 跳过已经被合并行覆盖的 seq，否则合并行跨过游标就会印出第二行。
- `send_message` 的收据折进同一行并不建卡：一条消息的回执不该画成工具输出。

## Alternatives considered

- **新增 `TranscriptItem.Kind` case**。本轮没做：`SessionDetailView` 有 5 处对 Kind 的穷尽 switch，新增 case 会立刻打断 App 编译，而 App 正在另一会话手里。T1 只到模型层，outbound 行暂时是 `kind == .toolCall` + `card == nil` + `task.direction == .outbound`；等 T2 拥有那个文件再升 case。
- **解析 `run_code` 脚本文本里的 `tools.send_message(...)`**。被否：那是脚本文本，不是协议事件；该会话里 22 处这种字样大多来自提示词与工具声明，解析它等于把别人的代码当协议。
- **把消息从线程卡里拿走，只留在正文**。被否：线程是一次 run 的记录，拿走它等于让「这一次 run 说了什么」无处可查。
- **保留吞消息、只把线程里的回复升级成卡样式**。被否：正文仍然看不到往来，等于没解决。

## Consequences

- App 今天会把 outbound 行画成「工具调用」标签加正文：模型层已可区分（`item.task`），T2 必须先看 `task` 再按 `kind` 分支。
- trim 基线（`session.snapshot.trim.v1` 的白名单）**不含** `tool/ptc-dispatch*`，所以 PTC 宿主上 outbound 行只可能来自未裁剪页或深历史。这条未做端到端证明，是 T2 联调的第一条疑问。
- live 的 `user-message` delta 不带 `form`（§13.2 只带 actor），所以 live 行的 `form` 是 nil，不做反推。
- 合并行穿最新 seq/time，若某 topic thread 的 `atSeq` 落在合并区间中间，它的头会画在该行之后（与折叠 tool 行的既有先例一致）。
- 三条既有断言按「断言的是旧行为」改掉（`SubagentThreadTests` 两条、`TopicThreadTests` 一条），旧断言与新断言的差异写进提交说明。
- 测试 531 → 545，套 75 → 79。
- **T2 落地（App 层）**：`SessionDetailView.TranscriptRow` 先判 `item.task`，命中就交给
  `TaskMessageRow`，那五处对 `TranscriptItem.Kind` 的穷尽 switch 一行没动。**没有**升
  `Kind` 的新 case：`Kind` 属于 `RemoteKit`，本轮边界只给 App 层；而任务卡本来就只需要
  一个判据（`item.task != nil`），升 case 等于把同一个事实记两遍。
- 卡按 `task.kind` 三分：`relay` 读 "From a subagent"、`sent` 读 "To a subagent"、
  `notice` 读 "Subagent stopped"。notice 不穿消息那张卡（`surface2`、无 accent、正文
  `l3`）：它不是一条消息，是一次 run 的结束。合并条数走 `DSBadge`，标识
  `task-row-count`；卡本身的标识 `task-row-<kind>`，可点卡的 `accessibilityValue` 是
  对方会话 id，所以用例能在 tap 之后反问「推上来的那页是不是我要的那个会话」。
- 可点卡复用 `openThreadSessionID` 那条 `.navigationDestination(item:)`，没有第二套会话页。
  子代理 run 折里画的行拿不到这个回包（`onOpenPeer` 默认 nil）：折里那些行是一次 run 的
  记录，不是本页能 push 的页面。
- `sent` 的真机路径被 trim 白名单钉住，上一段的疑问在这里落成事实：`session-817413cb…`
  的 `send_message` 全在 `tool/ptc-dispatch*` 上，trim 基线不带这两种 entry，那一页永远
  不会出现 outbound 卡。真机证据因此改用 `session-76704b5b…`（`tool/call send_message`
  ×19，参数是旧拼写 `target`，故对端为 nil、卡不可点）与 `21abdae7…`（×4，带
  `agent_id`，卡可点）。**PTC 宿主上 outbound 行只来自未裁剪页或深历史。**
- 合并行的真机证据同样不来自父会话：`session-817413cb…` 的 15 条 relay 每条后面都跟着
  同 peer 的 notice，相邻 relay 一条也没有，合并永不触发；`21abdae7…` 的 584/585 是相邻
  同 peer relay，合并成 `count == 2` 的一行（距尾部 75 行，真机要往上够一次）。
- 新用例进了现有 `SubagentReturnUITests.swift` 而不是新文件：工程逐个列源文件，新文件要
  `xcodegen generate` 重写 `Whale.xcodeproj`，那超出本轮边界。文件因此名不副实，
  拆文件是下一次改工程时的机械动作。
