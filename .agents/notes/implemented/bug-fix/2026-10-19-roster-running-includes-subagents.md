# Agent Note: 名册的 running 算上还在跑的子代理

Status: implemented

## Problem

名册行上的 `running` 徽章与 running only 过滤直接读宿主的 `running`（线上叫 `agentRunning`，映射在 [protocol-v1](../../../../docs/protocol-v1.md) §9.1）。宿主这个字段只回答一个问题：**这个会话自己的 agent 在不在跑**（`SessionSummary.running` = `ctx.agents.get(session.id)?.status === "running"`）。后台子代理是另一个会话，父会话的回合一结束，宿主对它就报 `false`，而它派出去的工作还在跑。于是名册把一条正在工作的会话画成静止，running only 也把它过滤掉；会话详情页头同样没有任何 running 标记。

2026-10-19 的线上证据（loopback 配对后调 `session.list`，637 行）：

- 411 行带 `parentSessionId`，409 行带 `origin: "subagent"`——子会话是名册里的行，且各自带自己的 `agentRunning`。
- 当时恰好有一对：父 `session-735c4fbf…` `agentRunning: false`，它名下的子 `5f52d5e0-…`（`origin: subagent`）`agentRunning: true`。父行在名册上没有任何标记。

## Decision

**名册把"在跑"读成一棵子树：一个会话在跑，它自己的行和它所有祖先的行都读 running。**

- [Roster.runningIDs](../../../../ios/Sources/RemoteKit/Roster.swift) 从每个 `agentRunning` 的会话出发沿 `parentID` 向上点亮祖先，任意深度；只点亮宿主真送过的 id（名册里没有的祖先不是一行），线路成环时在第一个走过的 id 处停下。
- 同一份集合同时供徽章与 running only 使用，所以"看得见在跑"和"筛得出在跑"不可能给出两个答案。`RosterRow.agentRunning` 仍逐字保留宿主对自己的回答，新增的 `subagentRunning` 表示"自己没在跑、但名下还有工作在跑"，`isRunning` 是两者的并集。
- 徽章文案两种状态都是 `running`：这一行回答的是"这行之下还有没有活在跑"，不是"是谁在跑"。差别只在 VoiceOver 的句子——`running` / `running a subagent`。
- 会话详情页头（principal 第二行）在自身回合或它的任一条子代理 run 还在跑时显示同一枚徽章。判断以页面自己的 `sessionID` 为门：push 会先读到 store 里上一页的选中会话，不加这道门，新推出来的页会戴着上一页的 running。
- **线上一字未改**：`agentRunning` 仍是宿主 `running` 的逐字映射，聚合只发生在手机上。[protocol-v1](../../../../docs/protocol-v1.md) 不需要修订。

## Alternatives considered

- **让桥把父会话的 `agentRunning` 改成"子树在跑"**。被否：那会把一个字段的语义从"这个会话"改成"这棵子树"，所有客户端都被迫改读法，而这件事只是手机上的显示问题；显示归拥有显示的一侧。
- **在协议里加一个"子树在跑"的新键**。被否：v1 已冻结、`minor` 保持 0，为一个纯显示结论扩字段不划算。
- **只点亮直接子级**。被否：子代理还会再派子代理，中间那一级 settle 之后灯就灭了，而"还有活在跑"仍然成立。
- **把派生结果写进 `RemoteSession` 模型**。被否：名册目前是唯一读者，派生值住在已有的纯函数里既能被 `swift test` 直接断言，也不用每个会话对象都多背一个"我是否被后代点亮"的字段。

## Consequences

- 每次渲染多一次 O(行数 × 深度) 的祖先行走；637 行时是常量级开销，且它和 `Roster.sections` 一样是纯函数，不触碰网络。
- 名册行与详情页头从此对"在跑"说同一句话，粒度差异只在行上（自己 vs 子代理）。这与 [2026-10-18-ios-session-header-and-background-jobs.md](../feature/2026-10-18-ios-session-header-and-background-jobs.md) 定下的"计数统计 running"是同一条读法：那里数的是子代理 run 的条数，这里问的是"这行之下还有没有活在跑"。
- running only 配合"隐藏子代理会话"时，父行仍然留在筛选结果里——这正是它要证明的事，见 [2026-10-18-roster-group-folds.md](../feature/2026-10-18-roster-group-folds.md) 对同一开关强制展开组的处理。
- 覆盖：`InheritedRunningTests` 8 条（单级、多级、已 settle、自身在跑、running only、隐藏子代理、成环、宿主没送的祖先）。
- 未证明：本轮没有真机截图证据（模拟器已不存在，真机 UI 用例是可选项）；`session.list.compact.v1` 的 delta 合并路径没有单独的用例，派生重算由 `Roster.sections` 的纯函数性质保证。
