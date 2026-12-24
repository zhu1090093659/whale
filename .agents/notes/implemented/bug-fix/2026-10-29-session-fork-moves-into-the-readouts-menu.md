# Agent Note: 会话页的 fork 收进读出口菜单，导航条不再有第二个加号

Status: implemented

## Problem

会话页导航条右上角原先有一枚 `+`（`TopicThreadNewControl`，`session-new-thread`），一按即发
`session.fork`：没有确认，也没有撤回的路——本机账本 `TopicThreadLedger` 没有删除 API，fork 出来的
子会话进了名册就再也删不掉。它与「会话列表页」右上角那枚 `+`（`New session`）占同一个槽位
（`BarCluster` 第一槽）、同一个 `DS.Metric.barGlyphSlot = 32`，却是两个意思。用户的心智模型是
「列表页的 + = 新建会话」，于是在会话页看到同一枚加号时，它被读成同一个动作。

真机日志（iPhone 17）是这一次误按，原文两行：

```
2026-10-28T23:49:04.811Z  SEND m=session.fork {"sessionId":"session-78f19384-…"}
2026-10-28T23:49:04.811Z  ACTION session.fork 8b281fbb atSeq=host-chooses -> session-e8a9b2f4-…; recorded on this phone
```

19 秒后（`2026-10-28T23:49:23Z`）用户接着敲的第二条消息被上面那个 `session-e8a9b2f4-…` 接走：
`session.prompt` 的 `sessionId` 是子会话的 id，原始会话里因此少了这条话。

这个缺陷的代价不对称：按错的成本是**一条不可撤销的会话记录 + 一条跑到别处去的话**，而按对一次
省下的只是零次点击。

## Decision

1. 会话页的 trailing `BarCluster` 只剩一枚 `Menu`（`session-readouts`）与链接记号；
   `TopicThreadNewControl` 整个删除（无使用点即删，不留死代码）。
2. fork 成为该菜单的**第一行** `Start a topic thread`（`session-start-topic-thread`，字形
   `.gitFork`，与 "Topic threads" 行同一字形），执行 `startTopicThread(atSeq: nil, summary: nil,
   entry: .sessionMenu)`。宿主未公告 `session.fork.v1` 或链接不活时该行 `.disabled(…)`，原因由页面上
   既有的 `TopicThreadBlockedLine` 说明（一个事实只画一次），并作为该行的 accessibility hint。
3. `SessionStore.startTopicThread` / `forkSession` 新增**必填**的 `entry: SessionForkEntry`
   （`.sessionMenu` / `.messageRow` / `.rosterRow` / `.automation`，无默认值），发帧前写
   `ACTION session.fork requested entry=… atSeq=…`；成功那条既有日志行原样保留。
4. [protocol-v1 §21.5](../../../../docs/protocol-v1.md) 的「两个入口」一句改成新形态。
5. 取代检查（[notes/README.md](../../README.md) 的要求）：
   [2026-10-20-topic-threads.md](../feature/2026-10-20-topic-threads.md) 把不带 `atSeq` 的 fork 指成
   「顶部 "New thread"」，而那个入口就是本次删掉的那一枚，不带 `atSeq` 的入口现在是会话页菜单第一行；
   [2026-10-28-session-bar-title-room-not-fraction.md](../testing/2026-10-28-session-bar-title-room-not-fraction.md)
   把 44pt 下限从菜单挪到 `session-new-thread`，那枚按钮已不存在，下限改为量同簇的 `link-mark`。两条
   旧记录的正文按历史原样保留，与这里不一致的地方以本条为准。

## Alternatives considered

- **保留一键 + 确认框**：仍然多一枚加号，用户照旧把它读成「新建」，只是多一步；而账本没有删除 API，
  确认框按下去仍然不可逆，等于用一次点击换一次犹豫，缺陷的根（同一槽位两个意思）没动。
- **保留一键但不顶掉当前页**（fork 后留在原页，只在名册里多一行）：误按的代价从「页面被换掉」变成
  「名册里多出一条永远删不掉的会话」，而且用户当时不会知道自己按了什么，反而更难发现。
- **从导航条彻底移除 fork，只留长按消息那个入口**：不带 `atSeq`、由宿主自选切点的入口就没有地方可去，
  §21.5 的两个入口少一个；要保留它就得另造一个位置，那是比这次更大的改动。
- **`entry` 给默认值**：默认值会让新入口沉默地沿用别人的名字，日志就再也指认不出是哪一次按的——那正是
  这个参数存在的理由。

## Consequences

- §21.5 的两个入口现在是：会话页「…」菜单第一行 "Start a topic thread"（不带 `atSeq`）+ 长按某条消息
  "Start a thread from here"（带 `seq`）。
- 写会话从此要点两次（开菜单、按行）。这是本次刻意付的代价：误按从一次点击变成两次点击，而按对一次
  只是多一次点击。
- 菜单多一行，其余三行（Subagent runs / Topic threads / Jobs）的顺序与行为不变。
- `SessionForkEntry` 必填，此后任何新入口都必须表态；DEBUG 夹具那条路标 `.automation`，因为夹具不是
  操作者按的任何一枚控件，标成别的会让日志说谎。
- `TopicThreadBlockedLine` 的文案从 "New thread is off here." 改成 "Starting a topic thread is off
  here."，因为被它解释的那枚控件已经不存在。
- 账本里 `atSeq` 的注释原先把"不带 `atSeq` 的 fork"指成"顶部那枚 New thread 入口"；入口搬进菜单后，
  收尾时把那一句改成了按形态描述（会话页菜单那一行不指切点，长按消息那一行带 `seq`）。
- UITests 三处随入口一起改：栏那条用例删掉 `session-new-thread` 元素与它的 44pt 断言，改为在菜单打开
  时断言 fork 行在 `Subagent runs` 之上；活主机那条用例改成先开 `session-readouts` 再按行；新增
  `startTopicThreadRow`（先按 identifier，取不到退回本文件既定的 label 前缀查询）。44pt 下限没有消失，
  它挪到了同一簇的链接记号（`link-mark`，`RootView` 里 `height: DS.Metric.tapTarget`），并在 Duo
  模拟器上实跑 `testTheBarGivesTheTitleItsRoomAndCarriesBothControls` 通过（量到 32×44）。
- 日志里带入口的路径：`session.fork requested entry=…`（帧真的要发，成功或失败）、
  `session.fork withheld entry=…`（宿主没公告或链接不活）。**不带**入口的只有一条：没有选中会话时的
  早退（`No session is open`）——那时没有入口可指，也没有帧可发。

## Evidence

- `cd Remote && xcrun swift test`：`Test run with 1241 tests in 167 suites passed after 0.565 seconds.`
  任务书给的改动前基线是 1225 tests / 164 suites；本次**没有新增或删除用例**，两个测试文件里只是给既有
  调用补上 `entry:` 参数，统计行高于基线来自此前已落地的其它提交。
- `xcodebuild test … -only-testing:WhaleUITests/SessionHeaderUITests/testTheBarGivesTheTitleItsRoomAndCarriesBothControls`
  （Duo 模拟器 `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`）：`Test Case … passed (33.177 seconds)`、
  `** TEST SUCCEEDED **`。同一次运行打出的簇几何是
  `link mark (419.0, 239.0, 32.0, 44.0)`——44pt 下限是量出来的，不是只写在断言里的构造。
- 帧不变：`Remote/Tests/RemoteKitTests/TopicThreadTests.swift` 的 `passesAtSeqAndRecords` 仍断言载荷带
  `{"sessionId": …, "atSeq": 464}`，`omitsAtSeq` 仍断言没有 `atSeq` 键——本次只改了入口的名字，
  没有动 `SessionFork.payload`。
- 提交：`fix(remote): 会话页的 fork 入口收进读出口菜单，导航条不再有第二个加号`，父提交 `5f41aad`。
  哈希由交付报告给出：记录本身随那一次提交落地，哈希无法先于它写进这里。
