# Agent Note: 行上的 seq 只写宿主的水位，不写连接的计数

Status: implemented

## Problem

`TranscriptItem.seq` 的文档写的是「The durable event's own `seq`」，而 live delta 把**这条连接的事件序号**写了进去——每次 socket 从 1 起（[protocol-v1](../../../../docs/protocol-v1.md) §5，`SeqTracker` 逐字写着同一件事）。同一个数字被三处当真：

1. `CachedPrefix.older(than:cached:)` 拿它与宿主的持久水位比大小（[SessionHistory](../../../../ios/Sources/RemoteKit/SessionHistory.swift)），delta 行的小数字被判成「比基线旧」而作为前缀叠在基线之上——`CachedPrefix` 与 `SnapshotMerge.merged` 都不按 id 去重，同一行于是画两遍。
2. `persistCache` 原样落盘，冷启动后参与上面那次比较的就是盘上的连接号。
3. 行菜单把它当 fork 的 `atSeq` 递给宿主（`SessionDetailView` 的 `if let seq = item.seq` → `SessionFork.payload`），问的是一个宿主根本不存在的切点。

`TaskMessage.seqs` 是被同一个参数喂出来的第二个字段，文档说是「The durable `seq` of every line folded into this row」——它决定 `merged()` 里「这一行已经放过」的判据。混进连接号之后，既可能误判（把该画的行当成已放过），也会跟着落盘。

## Decision

一个计数只出现在它属于的地方：**live delta 的行拿不到位置**，而且不是靠传 `nil`，是靠删掉接数字的口子。

- `TranscriptStreaming.applyToolCallDelta`、`appendUserMessage`、`outboundRow`、`takeOutboundWords` 的 `seq` 参数删除；`SessionStore.applyToolCall` 不再接也不再转。
- `SessionStore.applyUserMessage` 的入参改名 `eventSeq`，只喂线程账本（它不落盘、不过 socket）；三处 `transcript.append*` 一个数字都不传。
- `appendTaskMessage(seq:)` 保留（渲染路径要用它记持久号），既有去重语义与单测逐字不动；`merged()` 的判据因此从「混着比」变成「两边都是持久号」。
- 行顺序不受影响：没有任何地方按 `seq` 排序，顺序就是数组顺序。
- 不变量写在字段的文档里（`TranscriptItem.seq`、`TaskMessage.seqs`）：那里是下一次误用的唯一入口。

## Alternatives considered

- **另立一个「只用于会话内排序」的字段**。落选：没有任何消费方要它，顺序本来就是数组顺序；多一个字段等于给下一次误用留一个更近的门。
- **写 0 或 -1 之类的哨兵**。落选：那只是把比较错误换个方向，下一次 `max` 或比较会悄悄吃掉它。
- **行里继续带号，在三个读取处各过滤一次**。落选：同一条规则复制三遍，而落盘那条没有地方过滤——缓存写的就是行本身。
- **保留 `appendTaskMessage` 里「同一帧重放不画第二次」这道守护（要连接号）**。落选：同一 socket 上重放的帧由 `SeqTracker` 记 `duplicate` 并写日志，而纯文本增量从来就没有这道守护——它一直只护住了一种行。跨 socket 更是无从比较：号会重开。

## Consequences

- 全量 `xcrun swift test`：**1805 用例 / 231 套件通过**（本轮之前 1802 / 231）。
- 单测：`SnapshotSinceTests` 新增「a row a live delta painted carries no position, on screen or on disk」——屏上 `seq == nil`、`TaskMessage.seqs == []`、落盘与之一致；同批新增两条跨会话用例（另一个会话不带前一页的游标、绕一圈回来仍是自己的游标）。
- 行为变化：live delta 画的行不再提供「Start a thread from here」。菜单本来就以 `item.seq != nil` 为条件，那里的注释写着「a row without one offers nothing rather than a fork at a guessed cut」——文档与实现此前不一致，现在一致。
- **必须伴随代际抬升**：v5 文件里装的是「带 marker 的行 + `seq` 可能是连接号的行」。只改代码不改文件名，等于让上一个构建写下的行在新语义下被读回来——`CachedPrefix.older` 会把它们当「比基线旧」叠在基线之前（同一行画两遍），`prefix.first?.seq` 会把那个数字交出去当分页游标，非 nil 的 `item.seq` 又让这些行重新长出 fork 入口。所以 `defaultURL()` 抬到 `transcripts-v6.sqlite`：旧文件按本仓约定留在原地、不再被读，投影从宿主重建一次。v4 及更早的文件此前已因缺 `marker` 被 v5 换代丢掉，所以需要挡的正好是 v5 那一个。
- **不给 `load` 加「明显不可能的值」消毒**：结构上已经没有路径能让连接号进入 v6 的文件（`appendUserMessage` 与 `applyToolCallDelta` 连参数都没有），消毒只会守护一个构造不出的状态，并在下一次改语义时变成假的安全感。
- 未修（同类，留作下一轮）：`SubagentThreadRow.seq` 与 `SubagentThreads.catalog/reply/settle` 的 `seq` 仍是连接号，`applyUserMessage` 的 `eventSeq` 就喂给它；它不落盘，但基线线程与实时线程合并且按 `seq` 认身份时，两个计数会撞。它的身份语义要单独一轮决定。
