# Agent Note: Agents 页删掉宿主状态卡

Status: implemented

## Problem

Agents 页最上方那张卡同时说了三件事：把 `BoardPower.phase` 的原文印出来（截图上就是 `disabled`）、把它读成一句人话（"Board execution is switched off on the host. Planned runs do not open while it stays off."）、再把链接状态与"这块板是宿主刚答的还是盘上的副本"写一遍（"Link live · paired. This board is the host's answer."）。

它撞上一条已经定死的规则：[说明性长句不在屏幕上摊开](2026-10-18-explanatory-prose-never-unfolded.md) —— 屏幕最多一句可见、其余收进折叠，控件已经表达的状态正文不再复述。链接状态本来就由导航栏的状态点与它背后的 `StatusSheet` 说，缓存来源本来就有 Settings 页的 `settings-cache-state`，所以这张卡的两句里有一句是复述、另一句是常驻解释，位置还在通讯录的第一个屏幕上。

用户 2026-10-18 直接指着这张卡说它违背开发规则，要求删掉。

## Decision

- `Remote/App/AgentDirectoryView.swift` 删掉 `hostStatus` 视图、它在 `List` 里的那个 `Section`，以及随之没有调用者的 `HostPhaseReading`（`raw` / `spoken` / `sentence` 三个读法）。页面现在直接从部门分组开始。
- `boardOrigin` 一并删除。缓存来源不再在通讯录里说：Settings 页的 `settings-cache-state` 已经承担这一句，第二处只会让两处判断不一致。
- `AgentDirectory.boardPhase(of:)` 留在 RemoteKit。它是"phase 怎么从快照里取"的唯一一处，有 7 条测试钉着透传语义；删它会连带删掉这层保证，也让下一次要显示 phase 的人重新推导一次。App 里当前没有调用者，这一点写进了它的注释。
- 取代关系写清楚：`docs/plan-ios-agents.md` §9 M1 验收与 §11 完成判据要求"phase 与 skippedReason 在界面上可见"。这次变更后 phase 在手机上没有任何可见位置，`skippedReason` 仍由成员行承载。用户在被问到这一点时明确选择"不再出现在任何界面"，所以那两条判据按本记录改读。
- 证据：模拟器 `Wordbook Demo`（`F33B4199-BBA4-429C-961F-037FA0BD038D`）上以 `-WhaleTab agents -WhaleBoardFixture tasks` 启动，截图 `Remote/build/screenshots/agents-no-host-card.png`：第一屏从 "Ops 1 member" 起，卡片原来的位置没有内容。`xcodebuild ... build` 为 BUILD SUCCEEDED。
- 没有 UI 测试断言过这张卡（`Remote/UITests` 里检索不到 `agents-host` 或 `agents-host-phase`），所以删除没有牵动测试；标识符 `agents-host-phase` 从此不存在。

## Alternatives considered

- **卡片保留，压成一句可见 + 折叠详情**：仍然是一张常驻的宿主卡。规则要的是"控件已经表达的状态不再复述"，而 phase 根本没有控件承载，折叠只是把两句话挪到一次点击之后。
- **删卡片，把 phase 收进状态点 sheet 的一行**（写这条时的推荐）：沿用 `status-resync` 那句先例——一次点击可见、真值不丢、计划书的验收照旧成立。用户选择"不再出现在任何界面"，因此未采用。将来若有人问"宿主为什么没跑"，这是最省的回填点，改动面只有那一行。
- **只删解释句，留 phase 原文一行**：屏幕上仍留着一行不可操作、也没有控件承载的机器词，正是"给写它的人看"的残留。
- **一并删掉 `AgentDirectory.boardPhase(of:)` 与它的 7 条测试**：那会让"快照怎么说就怎么说"这层语义失去唯一的家，且下次要显示时得从头推导；留着是零成本，代价只是一句说明它当前没有调用者。
- **保留 `boardOrigin` 那句话**：同一句话已经在 Settings 页上出现过一次，通讯录再写一遍等于两个判断源。

## Consequences

- 通讯录的第一屏就是成员：少了一张卡的高度，也不再在没有成员时先读一段关于宿主的散文。
- 代价照实写：宿主把看板执行关掉（`disabled`）时，这台手机上没有任何地方解释"计划里的运行不会开"。成员行只在快照已经带 `skippedReason` 的那次跳过后才说一句（`missed`）。要补，唯一省的地方就是状态点 sheet 的一行。
- `BoardPower.phase` 在 App 里暂时没有读者，协议事实仍由 RemoteKit 的 fold 与其测试保住。
- 截图这条链有个未验证的现象，先记下免得下一个人误判成"改动没生效"：`xcrun simctl install` 在 App 正在运行时执行后，第一次截图仍是旧卡（而 `Whale.debug.dylib` 里已经搜不到那句话），改用 terminate → uninstall → install 之后才与新二进制一致。原因没有查实，动手前先确认装进去的是新包。
