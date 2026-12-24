# Agent Note: 会话是否在跑收敛成一条共享规则

Status: implemented

## Problem

“这个会话现在还在不在跑”在客户端有三套口径，互相对不上：

1. **会话页徽标**读的是本连接自己的 `turnRunning`（Remote/App/SessionDetailView.swift:1580 的 `runningFor`），而这个标志只在本机发出 prompt 时置 true（RemoteKit/SessionStore.swift:2311）、turnEnd 清 false（:2335）。从通知或深链冷进入一个宿主正在跑的会话时它是 false，徽标不出现——用户报的“running 时有时无”就是这一条。同一个属性还要求 `selectedSessionID == sessionID`，于是页面被推入的首帧根本没有徽标。
2. **名册与实况卡**走 `Roster.runningIDs`（RemoteKit/Roster.swift:188）：只认宿主 `agentRunning` 与其父链。宿主的答案是按会话自身 agent 给的，父会话的子 agent 还在跑时它答 false，于是名册亮、页面不亮。
3. **后台任务**（宿主 jobs 表）没有任何一处判定读过它：会话的回合结束、任务还在跑时，三处都说空闲。

另有一处语义错位：`Roster.row()` 的既有公式是 `subagentRunning: !agentRunning && running.contains(id)`，一旦把“本连接回合/后台任务”点亮的 id 并进去，这一行就被标成“有子 agent 在跑”，而 Remote/App/SessionListView.swift:1400 拿这个标记决定无障碍文案，于是把后台任务说成 subagent。

## Decision

新增 `RemoteKit/SessionRun.swift`：一次构造，把四路证据收敛成一个答案。

- **四路**：宿主 `agentRunning` 与其父链；本连接的 live turn（`liveTurnSessionID`）；本连接看到仍在跑的子 agent（`subagentRunningChildIDs`）；宿主按会话归属的 `isActive` 任务（`stopping` 算在跑；`ownerSessionID` 为空的 unowned 工作不点亮任何会话）。
- **父链规则沿用既有事实**：只沿名册里真实存在的 id 向上点亮，缺父不猜；每步插入判重，成环即止。
- **两个集合**：`runningIDs` 是完整答案；`extraRunningIDs` 只含三路连接侧证据（供名册覆盖层，避免同一次渲染走两遍父链）。
- **一次构造、常数查询**：集合在 init 里预计算，`isRunning` / `word` / `isChildOnly` 都是查表——名册每行每帧要答案，这决定了它是值而不是一组 helper。
- **词表由规则给**：`runningPhrase` / `subagentPhrase` 与 `word(_:)` 只在“子 agent 是唯一理由”时说 “running a subagent”，其余一律 “running”；界面不再自己拼字符串。
- **零漂移接入**：`Roster.runningIDs` 保留签名与行为，内部委托 `SessionRun`（空连接证据）；`Roster.sections` 增加 `run: SessionRun? = nil` 尾参，只取 `extraRunningIDs` 作 overlay，名册半边仍原地走一遍（不重复走链、只可能多亮）。
- **行携带理由**：`RosterRow` 新增 `connectionRunning`（默认 false）与派生 `runningWord`，`isRunning` 变成三态或；圆点与朗读文案从此读同一处。
- **实况卡同源**：`SessionActivityFacts` 追加 `liveTurnSessionID` / `subagentRunningChildIDs` / `jobs` 三个空默认字段，卡片读 `facts.run`；该类型不是 Codable（它没有持久化形态，SharedSnapshot 存的是自己那套精简行），兼容契约写进类型注释。

## Alternatives considered

- **在三个消费点各就地补条件**（页面 `|| threads>0 || jobs>0`、名册再补一次）：三处继续各写各的，intents 与快捷指令仍看错；否。
- **把 jobs/threads 塞进 `RemoteSession` 协议行**：等于让名册快照背连接态事实，线路契约要动，老宿主还得造字段；否。
- **直接改 `Roster.runningIDs` 签名吃 job/threads**：8 处调用点（页面、名册 sheet、实况卡、intents、快捷指令）语义一起漂；否。
- **保留 `sections(_:query:extraRunning:)` 重载**：它把一组 id 当“子 agent 证据”，调用方拿着 job 或本连接回合的 id 从这里进来就会画回刚消灭的那句话——一个自带陷阱的入口；删。
- **只给行加一个布尔而不携带短语**：圆点与朗读文案仍各拼一次，正是这次散架的来源；否。

## Consequences and what this does not do

- 页面徽标、名册行、锁屏实况卡的接线同批落地：`Remote/App/RunSignal.swift` 的 `AppModel.sessionRun` 是唯一构造入口，页面与名册分别读 `SessionRun.word` 与 `RosterRow.runningWord`；本条记录的是规则本身，接线见同一提交。
- 空白转录页那条缺陷本轮**未改**：真机六种条件（点行/深链冷启、300 与 1200 行、160 重行、宿主延迟 0.1/2.5/6 秒、声明与未声明 `commands.v1` 两臂）全部落在尾部，缺陷不可复现；因此没有动 2026-10-17 设备实测定下的 pin 触发点。
- 证据：`xcrun swift test` 1079 tests / 144 suites 全绿（其中 +5 条是并发账户会话新增的 Billing 用例，本任务净增 13 条）。敏感度实测两次：把四路规则回退成“只用名册”，6 条断言变红；把行词汇回退成两态，1 条变红（6 issues），其余 1073 条全绿——即旧规则下没有既有用例察觉那句假话。
