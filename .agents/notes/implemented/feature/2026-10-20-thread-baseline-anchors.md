# Agent Note: 子代理线程头的基线锚点

Status: implemented

## Problem

手机上「这条子代理对话挂在哪张卡下」曾经没有答案。真机 + 真宿主诊断（子代理 094203b3）查明它不是子会话读不动——25 次 snapshot 全 ok，两次展开都成功、loaded 28/2 行——而是**线程头没有锚**：

1. 手机恒定声明 `session.snapshot.trim.v1`，而桥的快照渲染白名单只有 `user/message`、`assistant/message`、`tool/call`、`tool/result`，于是基线里的 `subagent/catalog` 恒为 0 条；
2. 即使不声明 trim，那 3 条 catalog 也**不带 `callId`**：spawn→call 的关联只在实时增量里做；
3. 结果客户端只能从 agent 发言反推线程，`callID = nil`，线程头全落在转写末尾的 unanchored 列表，label / mode / 创建时间一起丢。

桥侧先补了两件事（`dsh-web` 分支 `feat/bridge-session-fork`，367 tests 全绿）：`subagent/catalog` 进 `RENDERED_ENTRY_TYPES`，且每条 catalog 的 `data` 末尾带可选 `callId`。客户端这一侧要做的，是把这条 entry 真正读成线程头。线路契约见 [protocol-v1.md §22](../../../../docs/protocol-v1.md)。

## Decision

**锚点必须由基线给，不能靠实时增量补。**

- 实时的 `subagent/catalog` 往往**先于**点名它的 `tool/result` 到达：那一刻两级判据（结果点名 / 本 step 单调用）都不成立，delta 只能省略 `callId`。这不是疏忽，是证据还没到。
- 基线不受这个约束：整条会话已经写完，点名它的那条 `tool/result` 就在同一份快照里，所以基线**能给全量锚点**（真会话实测 159/159 条带 `callId`）。换句话说，「重开会话就恢复」不是客户端的补丁，而是唯一的正确时机。
- **不为了实时一致而延迟 delta**：延迟等于把「有一个子代理在跑」这条实时事实换成「等结果回来再说」，而子代理恰恰是长任务——那会把最需要看见的那段时间藏起来。代价写清了：实时头可能暂时没有锚，下一次基线重载补上。
- 客户端读的键只有一个位置：`data.callId`（与 §13.3 的 delta 键同名同义）。刻意不去认「entry 顶层再放一份」的拼写——协议只写了一个位置，为不存在的形状写代码就是制造第二种真相。

**合并而不是替换，是自愈的实现。**

- [Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift) 的投影把 catalog entry 折成线程头（childId / callId / label / mode / childCreatedAt，状态 `restored`）；[SubagentThread.swift](../../../../ios/Sources/RemoteKit/SubagentThread.swift) 的 `merge` 按 `childId` 合并：基线能补上 `callID`，而已经加载的子会话行 `process`、已有回复、已展开的折叠一律不动。
- 于是「实时头无锚 → 基线给锚」是同一个对象上的一个字段变化，界面按 `callID` 查表绘制头，它自己就从转写末尾移到那张卡下：不新增线程、不重新订阅、不丢已加载行。整体替换做不到这件事——它会把在飞的子会话内容和状态一起抹掉。
- 身份三件套在头上一次说完：label（缺省用 childId 末 8 位）、mode（宿主原词，如 `continuable`）、状态（running / settled / failed / restored），时长或创建时间在摘要行（[ToolCardView.swift](../../../../ios/App/ToolCardView.swift)）。没见过的 mode 词照样逐字显示，不翻译成猜测。
- 夹具只用真实回包形状：[ThreadFixture.swift](../../../../ios/Sources/RemoteKit/ThreadFixture.swift) 的 catalog 条目是本机持久日志原文，`callId` 按桥的位置追加到 `data` 末尾；不带 `callId` 的那份也保留，因为那正是「宿主还不能关联」时客户端必须活下来的形状。

**取代了 §13.6 的哪句话。**

[§13.6](../../../../docs/protocol-v1.md) 原文：「快照裁剪的 entry 白名单不加入 `subagent/catalog`：线程头行来自 live delta，历史里的线程头行留待下一轮。」这句话在本次被 §22 取代：trim 基线现在包含该条目，历史里的线程头行不再留待下一轮。历史章节正文按惯例不改，取代关系只记录在 §22 与这条笔记里；[2026-10-18-ios-subagent-threads.md](2026-10-18-ios-subagent-threads.md) 里那句同义描述也按「当时的记录」保留。

## Alternatives considered

- **只为实时一致而延迟 `subagent/catalog` delta，等 `tool/result` 到了再发。** 落选：子代理是长任务，延迟等于让手机在最该显示「有东西在跑」的那几分钟里什么都不说；而且它把实时通道降级成基线，代价比一个暂时缺锚的头大得多。
- **客户端补算 `callId`：在 `tool/result` 正文里找 `started subagent <uuid>`，或猜「最近一张卡」。** 落选：前者要求展示层把结果正文当解析对象，血缘会跟着正文措辞走；后者干脆是猜，猜错就是把两个 agent 的对话接到同一张卡下。桥已经拥有判定所需的全部上下文，它判不出来才省略。
- **基线替换线程表（跟行一样整体替换）。** 落选：重连时会把已经加载的子会话行、已收到的回复、已展开的折叠一起抹掉，而卡片还在屏上；合并才让「补锚」成为一个字段的更新。
- **让线程头只显示 label，不显示 mode 与创建时间。** 落选：一个名字不回答「还能不能再给它派活」，`continuable` 与否是操作者下一步动作的依据；创建时间则是「跑了多久」的唯一来源。
- **同时认 entry 顶层的 `callId` 拼写。** 落选：协议只写 `data`，多认一种拼写就是在客户端维护第二套契约，而它服务的是一个不存在的发送方。
- **改 §13.6 的历史正文，把那句话删掉。** 落选：本仓的规格章节是冻结契约的 as-built 记录，历史正文不动，取代关系放在新章里。

## Consequences

- 新增三条行为测试加一条降级测试（[SubagentThreadTests.swift](../../../../ios/Tests/RemoteKitTests/SubagentThreadTests.swift) 的 `baseline thread anchors`）：基线消费、合并去重、锚点自愈，以及「宿主不能关联时头不崩」。`swift test` 467 tests / 64 suites 全绿。
- 降级是真的存在的一条路，不是理论：本机宿主跑的是 `dev` 的旧 lib，尚未服务 §22，所以今天在真机/真宿主上只能看到「头有身份、没有锚」。端到端要等桥合入并重启宿主。
- `data.callId` 是出站派生键，durable 日志里没有它；因此任何「从宿主记录直接读锚」的想法都不成立。
- 线程头的身份行多了一个 mode 词，窄屏下会先挤掉摘要行；因此头改成两行：第一行只有概念与名字，第二行是 mode、状态与摘要（「Subagen… Thr…obe continua… settled 2 events…」 那种四词全断的写法被放弃）。
- 降级之外的证据在模拟器上：`-WhaleThread 1` 的 fixture 会话里线程头挂在 `run_code` 卡下，两行分别是 `Subagent run  Thread probe` 与 `continuable settled / 2 events · 6s · ctx 31.1k`（截图 `Remote/build/thread-anchors-shots/thread-head-under-card.png`，`build/` 不入库）。这条证据本身来自基线：fixture 的 catalog 条目带 `data.callId`，没有任何实时 delta 参与。
