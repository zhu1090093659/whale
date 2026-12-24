# Agent Note: 历史分页、空态与"读不到"的会话，以及 1 MiB 的传输上限

Status: implemented

## Problem

三件互相关联的事，都有实测：

1. **大会话打不开**。`session.snapshot` 是进会话时的最新窗口，一个大会话的基线可能大得送不出去。host 侧为此新增只读方法 `session.history`（每页 512 KiB，从最新往回，按 entry 切不按 turn 切），客户端这一半要负责上滚分页。
2. **自相矛盾的页面**。点开一条子代理会话时同时看到红条 `session.snapshot: snapshot-unavailable — produced no opening frame` 和 `No history in this session yet`：前者说没读到，后者说没有历史。名册里 835 条中 457 条带 `origin:"subagent"`。
3. **上一轮的上限是装饰**。把 `maxFrameBytes` 提到 10 MiB 之后，实测 1.87 MB 的基线一到就断连，日志写 `LINK retry #1 (… Message too long)`：`URLSessionWebSocketTask.maximumMessageSize` 的默认值是 1 MiB，超过不是被拒绝，而是把连接丢掉。189 KB 的 `session.list` 一直没问题，所以这条只有在真的大帧出现时才暴露。

## Decision

- `SessionHistory`：请求 `{sessionId, before?, maxBytes:524288}`，响应 `{turns, nextBefore?, hasMore}`。游标是**不透明的 `JSONValue`**，客户端只回显、从不解释；`hasMore:true` 却没有游标时按"到此为止"处理，不重问。
- 首个游标：快照响应里若带 `nextBefore`/`oldestBefore` 就原样用它，否则取快照最旧 entry 的 `seq`；两者都没有就不分页（不猜边界）。
- `HistoryPager` 是**纯逻辑**：一页在飞时不发、同一游标只问一次、游标不前进就停、失败保留游标可重试、收到 `unknown-method` 就永久关闭（老 host 一切照旧，只是不能往回翻）。
- `SessionStore.loadOlderHistory()`：历史页与基线共用 `SnapshotRenderer`，渲染同样在主 actor 之外完成；prepend 到 `transcript` 头部，写回前用 `sessionID == selectedSessionID && historySessionID == sessionID` 守卫；`historyPrepend`（只增）与 `historyAnchor`（插入前第一行的 id）供页面保持视觉位置。
- `historyStatus` 三态（`loading`/`ready`/`unavailable`）把"真的没有历史"和"没拿到历史"分开：**空态只在 `.ready` 时出现**，于是红条与"No history yet" 不可能再同屏。
- 失败分类：`snapshot-unavailable` 仍是**可重试的失败**（红条照旧）；`session-not-followable`（host 最终名待定，编码容忍缺失）渲染成**解释**而不是失败；名册行是子代理时，解释里带上父会话 id。`empty:true` 之类的可选字段被容忍，缺失时退回"暂时为空"的说法。
- 子代理会话在**成功**时也加一行 `Subagent session · derived from <父 id>`，让用户知道自己在看什么。
- 详情页只在"内容可滚 且 已经钉过一次尾部 且 到顶 120pt 以内"时请求更旧一页；prepend 后按 anchor 复位（不重钉尾部，也不播动画），避免"翻上去又被甩到底部"。
- `BridgeClient` 把 `socket.maximumMessageSize = ProtocolV1.maxFrameBytes`：传输的上限与信封的上限必须是同一个数，否则信封的上限管不到"连接还在不在"。
- `hello.cap` 增加 `session.snapshot.page.v1`：声明后 `session.snapshot` 只回最新一页并附带 `hasMore`，下一页游标仍是本页最旧 entry 的 `seq`。快照请求带 `maxBytes: 524288`（宿主默认值，合法的同值；不识别的宿主忽略这个键）。
- `hasMore` 按**三态**读：`true` 继续走、`false` 停、**缺失即"未知"**（从未听过该能力的宿主不发这个键，读成"没有更旧"会把只加载了一部分的会话当成读完了）。
- `Automation` 加 `-WhaleOlderPage <n>`（DEBUG）：滚动手势没法从命令行发出，它调用页面调用的同一个方法，所以被测的请求路径就是发布路径。
- 页面触发的闸门用**观测到的偏移**而不是"我们调用过钉尾部"：`scrollTo` 在目标行还没布局时是静默的，实测 306 行的 transcript 上钉尾部的调用发出后偏移仍是 -6；旧写法会把新基线的 offset 0 读成"操作者滚到了顶"，打开会话就多发一次请求。现在只有"见过的最大偏移 > 到顶阈值 + 200pt"才允许触发。
- 空页不算 prepend：一页 0 行时不动 transcript、不 bump `historyPrepend`、不让页面做锚点复位（实测那次 `offset=-6` 的锚点操作就是这么来的）。

## Alternatives considered

- **历史页也用基线语义整替代 `transcript`**：那会把操作者正在读的位置丢掉，也会把已经流式到达的新行抹掉。prepend 加锚点是这两件事的反面。落选。
- **在主 actor 上渲染历史页**：一页 512 KiB 的 entry 走一遍投影没有任何理由占主 actor，基线已经证明这条路径可以搬走。落选。
- **按行内容去重**：`TranscriptItem` 没有稳定身份（`id` 是每次渲染新生成的 UUID），按文本/种类去重会误删合法的重复行。改为游标级去重加串行化，并把"宿主重复给同一游标"当作终止条件。落选。
- **把 `snapshot-unavailable` 也渲染成解释**：它同时是超时、订阅坏了、以及真失败的脸，把它当"这类会话读不到"会掩盖可重试的失败。按 host 的最终码分开处理，缺码时退回失败加解释。落选。
- **只有 host 显式给了快照游标才分页**：契约里快照响应没有游标字段，那会让功能在集成完成前永远不生效；改成快照最旧 entry 的 `seq` 兜底，并在没有位置可指时诚实地关闭分页。落选。
- **不设 `maximumMessageSize`，靠降低上限绕过**：把上限压回 1 MiB 以下会让大会话永远打不开，页大小也就失去意义。落选。

## Consequences

- **同一子会话的两个结果，原因是宿主代码版本而不是会话状态**：`9b1a17ef-…`（`origin:"subagent"`）在 13:23（UTC）被
  `snapshot-unavailable` 拒绝，13:33 返回 76 行并正常渲染。中间 13:31 宿主侧把子代理地址修复集成进 `dev`、重建 `lib/`、
  刷新 `.pinned` 并重启了 19399 探针宿主——两次跑的是不同版本的宿主。根因在 harness 的 `validateAddress`：子代理会话必须
  用带 `parentSessionId` 的委派地址，否则立即抛 `session/agent-busy`。客户端把"读不到"渲染成解释而不是失败，这一点与
  版本无关，仍然成立。
- **游标推导已由宿主证实**：宿主实测 `SEND m=session.history {"before":8,…}`（8 来自快照最旧 entry 的 `seq`）→
  `history -> 0 older row(s), 264 total, hasMore=no`，且该会话内容正好从 seq 8 起，0 条更旧是对的。宿主的语义是
  "取 seq 严格小于 `before` 的 entry"，快照响应不带游标字段，所以 `oldestCursor(inSnapshot:)` 保持从 entry 取。
- **未证明项**：
  1. ~~`session.history` 的真实分页端到端~~ 已由宿主侧证实（见上一条）；客户端这一侧仍未在真机/模拟器上看到过一份
     非空的历史页被 prepend（下面第 4 条的复查记录给了结论）。
  2. 滚动手势的正方向触发：模拟器上没有可驱动的窗口（Simulator.app 未运行，`Device Hub` 里只有别的会话的设备），所以
     "到顶就发一页"只有代码与单测；反向证据是有的——加"先钉尾部"的闸门之前，打开大会话会立刻多发一次
     `session.history`，加了之后不再发。
  3. 512 KiB 的页与传输上限的关系：只证明了 189 KB 通、1.87 MB（改前）断、2.6 MB（改后）通；1 MiB 附近的确切边界没二分。
  4. ~~9 张截图里有 3 张 transcript 区域空白~~：**已排除 prepend/锚点路径**。空白只出现在"没有任何一页被接受"的运行里
     （老 host 的 `unknown-method`、或请求还在飞），而 store 从未被清空（`closeSession` 已加日志，0 次）；本轮在修复后的
     构建上对真有更旧历史的会话跑了 4+6+6+3 张截图，全部有内容且 prepend 前后静止帧同哈希。空白本身仍未复现，也不再指向
     锚点复位。
- **首屏分页的端到端（客户端侧实测）**：声明能力后同一会话 `snapshot(open) -> 77 rows, lastSeq=1119, 1 turns`（未声明时
  是 600 行 / 10 轮），单帧 523,908 B ≤ 512 KiB；两次 prepend `history -> 79 older row(s), 156 total, hasMore=yes`、
  `history -> 64 older row(s), 220 total, hasMore=yes`；锚点算术正确——插入 79 行时偏移 `153489 -> 128283`，插入 64 行时
  `203897 -> 166336`，正好等于插入内容的高度，也就是可见行没动。
- 分页失败的提示是页面里的一条 notice 条，不是红条，也不清空已有内容；`unknown-method` 只提示一次并停止再问。
- probe 宿主上多出两个设备行：`dev_Niebxhty_pX-2vyJ`（模拟器取证）、`dev_W8lMG55ic8RTD1i0`（live-bridge 集成测试自带的一次配对）。
- **[protocol-v1.md](../../../../docs/protocol-v1.md) 当时仍写着 256 KiB 且没有 `session.history`**：这是本记录写下时的契约版本，`docs/` 冻结，更新归 host 侧那一半。**2026-10-26 复算：那一半已经补齐，本行保留当时的事实，另附今天的事实。**
  - 当时（本记录写下时）：§1 是 256 KiB，且全文没有 `session.history`。
  - 今天：`docs/protocol-v1.md:34` 是「单帧 ≤ **10485760 字节（10 MiB）**（2026-10-16 由 256 KiB 提高，见 §9.5）」；`session.history` 已进方法表（:61）并由 §9.5 拥有（:264），§18 另追加了 `session.history.deep`。
  - 谁补的：数值与分页单位那一半归 [帧预算与历史分页的规模裁定](2026-10-16-frame-budget-and-history-paging.md)（规格侧落点 §9.5/§9.6），深历史那一半归 [深历史分页](../feature/2026-10-18-deep-history-pagination.md)（规格侧落点 §18）。
