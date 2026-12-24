# Agent Note: 流式传输中切换轮次不再被拽回

Status: implemented

## Problem

真机反馈：流式传输进行中切换 Turns 轮次非常卡，重则把 App 卡死。

四处机制叠加（都在 `Remote/App/SessionDetailView.swift`）：三个 `onScrollGeometryChange` 每帧各写一次 `@State`，每次写都让整份 `body` 重算；尾部跟随无条件，切到旧轮次后下一个 delta 会起一次 0.15 s 动画 `scrollTo` 把画面拽回底部；`onChange(transcript.count)` 每追加一行跑一次 O(rows) 的锚点重建；`TurnListSheet` 每行调两次 O(rows) 的摘要扫描，而 sheet 内容随每个 delta 重建。

上一轮的尝试与撤回见 [流式传输时切轮次被拽回](../../rejected/bug-fix/2026-10-17-hold-the-chosen-turn-while-streaming.md)：三条候选（内容高度触发的零动画 pin、逐行文本 + 120 ms 合并的 pin、恢复原动画 pin 只加门控）分别在真机白屏或模拟器用例上失败，整条改动被撤回。本记录取代那一轮的结论。

## Decision

跟随由单一布尔 `followsTail` 门控，`scrollToTail` 在入口处 `guard`：append、delta、re-sync、审批卡四条触发路径都走同一道门。pin 的触发点与动画形式一字未改 —— 那是上一轮唯一在真机上被证明可用的跟随方式。

门控本身有两条不肯让步的规则，两条都是实测逼出来的，不是设计偏好：

1. **未收敛前不关门。** `atTail` 为真才开门；`atTail` 为假时，只有「曾经到达过尾部」（`reachedTail`）才允许关门。原因是收敛依赖重复请求：大转录打开时首次 animated pin 常常打在尚未 realized 的行上被静默丢弃，旧实现靠「下一次 append 再 ask 一次」收敛。纯距离门控在第一次失败后就把门关上，视口永远停在顶部。
2. **选中轮次必须作废在飞行的 pin。** 只置标志不够：已经起飞的动画会继续跑，与非动画的 `scrollTo(anchor: .top)` 打架，最后停在两者中间。因此 pick 之后在下一轮 runloop 与 250 ms 后各重申同一个 anchor，让最后一次滚动请求属于这次 pick。

另外三处「每帧写状态」改成只在派生结果真正变化时写：`scrollProgress: Double` → 整型轮次索引；`distanceFromBottom: CGFloat` → 布尔「是否离开尾部」（阈值仍是 240 pt，与 Jump to the latest 的出现条件同源）；`maxSeenOffset: CGFloat` → 一次性布尔「曾经位于顶部之下」。

锚点按转录**形状**重建（count 变小、first id 变化、或新追加的行里含 `user` 行），流式追加 assistant/reasoning/tool 行不再触发；每轮的列表摘要改成一次倒序单趟预计算，`TurnListSheet` 只读结果。

验收计数用 DEBUG-only 的 `SessionDetailPerf`（`#if DEBUG`，一次整数加法，每 100 次 body 求值落一行，release 不编译）。

## Alternatives considered

- **只在门控上做「距离 <= 240」一条规则。** 最省事，也是最先写下的版本。实测：流式切轮次用例绿，大转录用例红 —— 1200 行打开时视口停在最顶部（可见 Row 1..13）。落选原因就是上面第 1 条规则。
- **距离门控 + `reachedTail`，但 pick 只置标志。** 大转录绿，流式切轮次红：一条 in-flight 的动画 pin 把落点拖到整份转录 63% 处（content 6251 pt、视口 −3913），既非顶部也非底部。落选原因就是第 2 条规则。
- **「pin 飞行 0.6 s 内不因距离关门」。** 想用时间窗代替 `reachedTail`：流式绿，大转录红 —— 0.6 s 后没有新的请求续命，仍停在顶部。时间窗是猜的，`reachedTail` 是事实。
- **把尾部 pin 改成内容高度变化触发、零动画。** 上一轮真机白屏的直接原因：74 行重卡片首次布局时内容高度反复变化，`scrollTo` 打到尚未 realized 的 LazyVStack 行，视口停到内容之外。不再考虑。
- **把行列表隔离成子视图，让 composer 不随 delta 重算。** 保留了选项，但没有做：本轮先按测量决定，而真机行为证据（流式 30 秒内视口不动、composer 点击仍弹出附件页）没有要求它。若将来出现「整份 body 每 delta 重算」的测量证据，这是下一步。

## Consequences

- 切到旧轮次后，流式中不再有任何东西把视口拽走；回到尾部（或点 Jump to the latest）才恢复跟随。
- 大转录打开仍然能自行收敛到尾部 —— 这条不是白拿的，它依赖 `reachedTail` 这条规则存在。
- 真机验证方法记在这里，因为它是代价最高、最容易被跳过的一步：devicectl 装包并用 `-- -WhaleOrigin ws://<Mac LAN IP>:<port>` 传入 origin（launch argument 走 NSArgumentDomain，`TEST_RUNNER_` 前缀的环境变量不会传到 UI test runner）；fixture 用 `Remote/build/fixture_bridge.py --stream-seconds/--stream-interval/--rows/--turns` 制造流式与大转录；真机点选与观察走 PUA，日志用 `devicectl device copy from --domain-type appDataContainer` 拉回。
- 待观察项，不是本轮的结论：跟随状态下的快速流式里，视口会落后最新内容几行（真机 400 行 + 0.3 s 间隔时停在 96–98%，模拟器 25 s 时最新写出的 chunk 为 39、可见为 9）。**旧实现没有做过同口径对照**，所以这不被定性为回归，也不构成「跟随仍然正常」的反证；要定性需要一次旧实现的同条件测量。
- 曾经写过第三条守卫 `testTheTailKeepsFollowingWhileStreaming`（防「把跟随一刀切掉也能过判别器」），**已删除**。它三次红都不是判据问题，但也没有一次干净通过，根因是它的探针设计：beat marker 被写进一条不断增长的单行，读这个巨型文本节点的无障碍快照会超时（同一现象在我的真机取树上一模一样地超时），所以 marker 从不出现在树里。不为了让它变绿去放宽判别器，也不留一条红测试在仓库里；「跟随没死」由真机行为证据承担（流式中可见行随追加前进），代价是这条属性没有自动回归护栏。
- 验收输出（我自己单跑，无并发）：`make check` = 220 tests / 32 suites passed；新类 = `Executed 2 tests, with 0 failures`，`** TEST SUCCEEDED **`（large 7.992 s、判别器 30.601 s）；全套 = `Executed 12 tests, with 0 failures`。旧实现（HEAD f785de4，同一份测试文件）上判别器 `FAILED (38.557 s)`，失败原文 `missing: "Turn 1"` —— 流式中转轮次列表来不及给出可用行；另一次独立运行红在同一条用例的另一处断言（「所选轮次从未到屏内」）。大转录用例在旧实现上 `passed (9.059 s)`，它在两种实现上都绿，是白屏守卫而非判别器。
- 已知限制：DEBUG PERF 打点在真机上没有产出任何行（250 个 delta 的窗口内为 0，而同一构建的 `AUTO` 行在写、dylib 含全部 PERF 字面量），原因未定，因此验收不以计数为依据，而以真机行为与 UI 用例为依据。这条限制没有被解决，只被记录。
- `Remote/build/fixture_bridge.py` 是被 gitignore 的本地复现资产，流式与大转录开关不在版本控制内；UI 用例依赖它存在。
