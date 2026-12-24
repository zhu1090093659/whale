# Agent Note: 会话栏「Subagent runs」的计数改读在跑的规则

Status: implemented

## Problem

子 agent 正在跑时，会话页顶部那枚 readouts 菜单里「Subagent runs」这一行不带括号计数，而同一菜单的「Topic threads (2)」有数字。

计数当时读的是本机 thread 台账（[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的 `runningThreads`）：`model.store.threads.threads.filter { $0.state == .running }.count`。同一个菜单背后那张表画的转圈却读 [SessionToolbarSheets.swift](../../../../ios/App/SessionToolbarSheets.swift) 的 `model.sessionRun.runningIDs`。两条数据源，于是四种情形都漏：

1. 从基线恢复出来的 run 状态是 `restored`（[SubagentThread.swift](../../../../ios/Sources/RemoteKit/SubagentThread.swift)），名册说它名下还在跑时表里转圈、计数不算；
2. 孙会话没有本页的行，台账里也就没有它；
3. 页面冷开时台账为空，而名册已经说子会话在跑；
4. 只从名册得知在跑的子会话，台账同样没有。

**复核时发现的假阳性（同一任务的第二次派发）**：上一轮的成员口径是「任何自己就在干活的 id」，宿主的话题线程 fork 因此也进了这个数。fork 是带 `parentSession` 的子会话（dsh-api-session-controller/lib/index.js:889），却没有 `origin`；subagent 子会话两个键都写（dsh-subagent/lib/index.js:352/354），桥也只对 subagent 行转发这个键（packages/dsh-remote-bridge/src/core/connection.ts:1211）。于是手机开一条话题线程并给它发指令，父会话页顶就显示 "Subagent runs (1)"，而同一菜单的 "Topic threads (N)" 已经在讲同一件事。

[会话是否在跑收敛成一条共享规则](../architecture/2026-10-23-session-run-one-rule.md) 已经为「这个会话在不在忙」定下唯一答案（[SessionRun.swift](../../../../ios/Sources/RemoteKit/SessionRun.swift) 的四类证据），[会话页头与后台任务](../feature/2026-10-18-ios-session-header-and-background-jobs.md) 定下的是「计数统计 running，不是列表里有几条」。两句话都在，缺的只是计数没读那条规则。

## Decision

`SessionRun` 增加只读访问器 `runningSubagentIDs(of:)`：**这个会话名下正在跑的子 agent 会话 id 集合**，严格后代、任意深度、不含自己。

- **成员是「自己就在干活」的会话**：名册 `agentRunning` 为真、本连接看见起跑且未收尾的子会话、本连接为该会话持有的 live turn、宿主归属于它的 job。只因为下面有活在跑才亮的祖先不是成员——那正是要被计数的行本身。
- **只收「真正的 subagent」这两类证据（第二轮收紧）**：名册侧只收 `origin == subagent` 的行，本连接看见起跑的 `subagentRunningChildIDs` 照旧全收（这份证据按构造只能来自本机派发的 run，行上没有 origin 也一样），live turn 与 job owner 不再归档到任何祖先。判据取 `origin` 而不是 `parentID`：fork 与 subagent 都有父键，`RemoteSession.isSubagent`（`origin == subagent || parentID != nil`）对 fork 也为真，用它做判据就是这个假阳性本身。**origin 缺失一律按「不是 subagent」处理**：桥只对 subagent 行转发这个键，缺失是宿主给的答案而不是字段丢了，按保守方向读。
- **构造期把祖先链算好**：每个这样的 id 沿父链填进 `workingUnder[祖先]`（`Lineage.fileUnderAncestors`），读是一次字典查表，不扫名册。父链规则沿用既有事实：缺父不猜，成环即停。
- **不含自己**：只填严格祖先，因此会话自己的 live turn 与名下 job 不加到这个数上——那是它徽标的事，不是「有子 agent 在跑」的事。
- **[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的菜单行改读它**，并把 `body` 里那次 `SessionRun` 传进去，页面仍是一次构造；括号规则不变（0 不画括号）。
- **用例**：[SessionRunTests.swift](../../../../ios/Tests/RemoteKitTests/SessionRunTests.swift) 新增 `@Suite("subagent runs under a session")` 四条——孙会话计 1 且空闲的直接子会话不计、`.restored` 的 run 在名册说在跑时计 1、全静为 0、自己的 live turn 与 job 不计——并在既有的「一次构造回答所有查询」用例里补一条 152 的规模断言（300 个子会话里 152 个在跑，根自己不在其中）。

## 第二次复核：措辞也收窄到同一判据

**复核发现的同类旧差异**：计数收窄之后，同一界面仍有两句话互相打脸——一条话题线程的 fork 在跑时，父会话页顶的徽标与名册行的朗读仍是 "running a subagent"，而同一菜单的 "Subagent runs" 已经读 0。计数与措辞是同一个问题「谁在替这一行干活」的两个出口，口径不能一个窄一个宽。

**判据只有一处**：[SessionRun.swift](../../../../ios/Sources/RemoteKit/SessionRun.swift) 类型注释里的「Which sessions work under a row」现在也是措辞的契约——**什么算另一个 agent 在干活**只有两类证据：名册里 `agentRunning` 为真且 `origin == subagent` 的行，加上本连接亲眼看见起跑的子会话（`subagentRunningChildIDs`，按构造只可能来自本机派发的 run，行上没有 origin 也算）。`childOnly` 只由这两类点亮：亲眼起跑的 seed 连同它上面的 id，加 subagent-origin 在跑行之上的祖先。原先那条「任何在跑的 seed、任何在跑的名册行都把祖先算进来」的走法（构造里的 `below`）是本轮删掉的东西。

**后果**：fork、本连接的 live turn、宿主归属于该行的 job 照旧点亮行（`isRunning` 不变），只是行读 "running" 而不是 "running a subagent"；subagent 在跑时父行与祖父行照旧读 "running a subagent"。名册行的两个标记随之归位：`subagentRunning = lit && isChildOnly`，于是 fork 撑开的行落在 `connectionRunning`——两个出口（`RosterRow.runningWord` 与 `SessionRun.word(_:)`）对同一会话不可能再给出不同说法。

**用例**：[SessionRunTests.swift](../../../../ios/Tests/RemoteKitTests/SessionRunTests.swift) 新增 `@Suite("what counts as another agent")` 五条——fork 在跑父行不说话、subagent 在跑父行与祖父行照说、fork 与 subagent 各说各的、亲眼起跑没有 origin 照说、自己的 turn 与 job 在任何一层都不说；[RosterRowWordTests.swift](../../../../ios/Tests/RemoteKitTests/RosterRowWordTests.swift) 新增 `theMarkAndTheWordAgree` 一条，把两个出口在同一张名册上逐行对齐。既有用例一条未改、一条未删：收窄拿掉的行为没有任何用例钉过。

**验收事实（第二次复核）**：`cd Remote && xcrun swift test` 1237 tests / 166 suites 全绿（新增 6 条用例与 1 个 suite）；`make check`（structure + test + alignment）exit 0。

**未证明（第二次复核）**：App target 本轮未编译（限额 0 次），徽标与朗读只有 `RosterRow` 的单测为据，真机没有重跑；另外页面顶那枚徽标画的是硬编码的 "running" 字形，措辞变化只在无障碍朗读（`runningWord`）里，眼睛看不见、耳朵听得见。

## 第三次复核：措辞里的「亲眼起跑」与计数同一走法

**复核发现的最后一处自相矛盾**：`SessionRun.init` 的措辞侧把亲眼起跑的 seed 用 `light` 连自己一起点亮（`child` 集合），计数侧走 `fileUnderAncestors` 只填严格祖先。于是「本连接看见起跑、名册还没把该子行答成 running」的那条子会话，自己那行读 "running a subagent"，而 `runningSubagentIDs(of: 自己)` 是 0——同一屏两句话互相打脸。

**判定**：`child` 那一半改用 `lightAbove`，与 `rosterChild`、与计数表同一条走法——只点亮严格祖先，seed 自己不并进 `childOnly`。`extra` 仍用 `light` 收下 seed 与祖先，所以徽标、running-only 过滤、「本连接看见起跑」的点亮一条不动，父会话照旧被点亮并计数。两类证据没变（名册里 `origin == subagent` 的在跑行、本连接亲眼看见起跑的子会话），变的是「点亮哪里」：种子自己不是「名下有人在跑」的那一行，它是那件事本身——这正是计数从不等它的理由。

**用例**（5 处预期，一条未删）：

- `SessionRunTests.aWatchedStartNamesAnAgent`：子会话自己读 "running"、`isChildOnly` 为假、名下计数为空；父会话仍 "running a subagent" 且计 1。
- `SessionRunTests.theWordNamesTheEvidence`：同一条口径，`child` 那行由 "running a subagent" 改 "running"，并补名下计数为空。
- `SessionRunTests.theOverlayLightsWhatTheRosterCannotSee`：叠加证据点亮的那行（`idle`）`subagentRunning` 由真改假——撑着它的是自己这条 run，不是名下某条 run。
- `RosterRowWordTests.childOnlyReadsSubagent`（路线二）：子行 `subagentRunning` 由真改假、仍 `isRunning`、读 "running"；父行不变。
- `RosterRowWordTests.theMarkAndTheWordAgree`：`watched` 在这张名册上没有父行，没有可命名的上层 id，所以自己读 "running"；亲眼起跑落在父行上的说法由 `childOnlyReadsSubagent` 断言。

**同时改掉的注释（D4）**：`extra` 的文档原说「只含名册没点亮的 id」，实现并没有 subtracting——`Roster.sections` 是先把名册半边走完、再把 `extraRunningIDs` 并上去（`running = runningIDs(sessions).union(run?.extraRunningIDs ?? [])`），重合没有代价。注释改成实现真正做的事：三类证据各自点亮 seed 与全部祖先，不与名册半边做差，因为没有人按差集读它，而一个集合也记不住是谁点亮的。

**验收事实（第三次复核）**：`cd Remote && xcrun swift test` 1241 tests / 167 suites 全绿；`make check`（structure + test + alignment）exit 0。

**未证明（第三次复核）**：App target 本轮未编译（限额 0 次），徽标与朗读仍只有 `RosterRow` 单测为据，真机未重跑。

## Alternatives considered

- **继续读 thread 台账，只补 `restored`**：`restored` 只说明这条连接没见过它起跑，既不等于在跑也不等于停了；补上它会把已经结束的 run 一起数进去，而孙会话、冷开、只由名册得知在跑三种情形一条都补不到。
- **在视图里就地合并两套证据**（台账 `.running` 加上名册里在跑的子会话）：同一句话两处去重，会话自己的 live turn 与 job 又会混进来，正是 [2026-10-23](../architecture/2026-10-23-session-run-one-rule.md) 收敛掉的那种写法。
- **只按 `parentID` 收（上一轮的口径）**：fork 是带父键的子会话，手机开一条话题线程就给父会话加一次「子 agent 在跑」，与同一菜单的 "Topic threads" 重复计数，且 fork 跑完前一直不消。
- **反过来只信本连接看见起跑的 run**：页面冷开、从基线恢复、名册先知道在跑这三条路径都会归零，正是上一轮要修的漏。
- **把 live turn 的会话再按 origin 筛一遍也归档**：手机自己起的 turn 属于它自己那一行；该会话若真是 subagent，由名册那一半或 `subagentRunningChildIDs` 收，不靠 turn 这条证据补。
- **把访问器放在 `Roster` 而不是 `SessionRun`**：`Roster` 只拿得到名册半边，本连接的 live turn、看见起跑的子会话与宿主 job 都不在它手上，放那里只能再把证据传一遍。
- **把计数改成「含自己」去凑措辞**：那样一条 run 会同时算进它自己名下（父行与它的上一行各记一次），与「不含自己」的口径和页面表里「这一行就是那条 run」的读法都冲突；措辞侧改一步就够。
- **给 `SessionRun` 加一个计数访问器而不给 id 集合**：按 id 集合给答案才能表达「是谁」，也才能把「不含自己」「空闲的祖先不计」这类边界断言出来；计数留在调用点 `.count`。

## Consequences

- **N 可以大于表里行数**：孙会话没有本页的行，以数字为准，不打算让那张表去凑数。
- **计数与措辞同判据**（原「计数比徽标窄」那条已知差异已在第二次复核里关掉）：`SessionRun.word(_:)`、`isChildOnly` 与 `runningSubagentIDs(of:)` 现在读同一份成员——名册的 subagent-origin 在跑行，加本连接亲眼起跑的 run。徽标回答的仍是「这行下面有没有活」（fork、turn、job 都算），但**说**「另一个 agent 在干活」只在这两类证据上，fork 撑开的行读 "running"。
- **已知边界**：一条 subagent-origin 的会话若只有 live turn 证明在跑（名册说停、`subagentRunningChildIDs` 里也没有），它不再计入祖先——这是「只收两类证据」的直接后果，取的是不虚报。
- **名册没有该行时无从归档**：父链边本身在名册里，行不在就没有边可走，`runningSubagentIDs` 对这样的子会话为空（上一轮的「缺父即停」就是同一条限制，本轮没有新增约束）。
- **构造期开销**：`workingUnder` 的内存是「在跑 id × 它到根的深度」，与既有的祖先点亮同阶；深层长链家族比之前多花一点构造期成本，读仍然是查表。
- **同一类里没有改动的 `.running` 读取点**：`Remote/App/RunSignal.swift` 与 `Remote/App/ActivityDriver.swift` 是把「本连接看见起跑」喂给 `SessionRun` 的证据源本身；`SubagentThread.settleUnattributed` 用「只有一条还在跑」判归属，是台账自己的歧义规则而不是显示；`Remote/App/ToolCardView.swift` 的摘要行只对 `.running` 加「so far」尾巴，`.restored` 而在跑的那条读「12s」，与同一行印着的 `restored` 自洽，本轮不动（YAGNI），留作已知边界。
- **未证明**：菜单标题由视图私有方法拼出，App target 没有单测，`"Subagent runs (N)"` 的形状只有 diff 为证；App target 本轮没有编译（限额里没有 xcodebuild），只由 `swift test`（RemoteKit 半边）与人工通读为据。
- **取代关系**：[2026-10-18-ios-session-header-and-background-jobs.md](../feature/2026-10-18-ios-session-header-and-background-jobs.md) 定的「计数统计 running」这一半被本条改写——统计哪种 running 从此由 `SessionRun` 回答，不再是 thread 台账的 `.running`；那一条其余内容仍然成立。
- **验收事实**：`cd Remote && xcrun swift test` 1229 tests / 165 suites 全绿（新增 4 条用例 + 1 条规模断言）；`make check`（structure + test + alignment）通过。
- **验收事实（第二轮收紧）**：`cd Remote && xcrun swift test` 1231 tests / 165 suites 全绿——新增 `aWorkingSubagentCountsAndAWorkingForkDoesNot` 与 `aWatchedRunNeedsNoOrigin`，把「自己的 turn 与 job」扩到祖先，把从基线恢复那条用例的子行补上 subagent origin，规模断言由 152 改成 `["s3"]`；`make check` 通过。
- **嵌套亲眼起跑是已知边界**（第三次复核）：一条亲眼起跑的子会话若自己名下还有一条亲眼起跑的子会话，中间那行仍读 "running a subagent" 且计 1——两个出口自洽，但它「自己在干活」这件事只由徽标（`isRunning`）表达。单层场景之外没有再细分。
- **`RosterRow.connectionRunning` 的文档枚举少一项**（第三次复核发现，本轮未改）：该字段的文档说它装的是「不是 subagent 在干的活」，而「本连接看见起跑的 run 自己那一行」现在也落在它上面（派生规则仍是 `lit && !isChildOnly`）；`Roster.swift` 在本次边界之外，留作已知文档缺口。
