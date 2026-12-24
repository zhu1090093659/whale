# Agent Note: 名册给出在跑数与等人数，等待的卡一步可达

Status: implemented

## Problem

「现在有多少会话在跑」「谁正在等我答问题或批权限」，这两个问题名册一个也答不出来：

- **卡片只有会话页有。** 问题卡与审批卡都在会话页里按本会话 id 过滤后呈现（`SessionDetailView.waitingQuestions`、`approvalOnThisPage`），离开那一页就没有全局视图，要找一个还在等的会话只能逐个打开。
- **名册只数总行数。** 头行的计数是 `RosterControls.countText`（"5 of 40 sessions"），`runningOnly` 芯片只能事后把在跑行筛出来，看不到"在跑几个"这个数。
- **等我的会话与空闲会话同形。** 行的状态只有"在跑 / 空闲"两档（`RosterRow.isRunning`），有待答问题的行和没事干的行长得一样。

另有一条不能破的边界：会话是否在跑已经收敛成 `SessionRun` 的一条规则（见 [会话是否在跑收敛成一条共享规则](../architecture/2026-10-23-session-run-one-rule.md)）。任何新数字若不是从它推出来，就是第二套口径——而第二套口径会与行上的徽标在第一次喂进不同行时分岔。

## Decision

**新增 `RemoteKit/PendingInbox.swift`：一个值，两个数、两张表。** 它是名册"整份宿主"的唯一读数：

- `runningCount` 是**画了在跑徽标的行数**，判定只走 `SessionRun.isRunning`，不在这里重读 `RemoteSession.agentRunning`——run 构造时已经把宿主自己的答案折进去了，再读一次正是 `SessionRun` 存在的理由要挡掉的东西。归档行跳过：名册不画它，数字就不该把它算成在跑。
- `waitingCount` 数的是**会话**而不是卡：一个会话里两张问题卡是一个要去的地方，读"3 waiting on you"的人数的是自己要打开几页。两张表则是"要回答几张卡"的那个问题，所以两个数允许不同，且各自在词上说明自己数的是什么。
- 两个数的范围是**整份名册**，早于搜索、过滤与分组：在跑几个是关于宿主的事实，不该因为有人敲了几个字而改变。
- **不按打开的会话过滤。** store 已经持有每个会话的问题与每一条已宣告的审批，`SessionStore.approval` 那份"只给当前页"的读法是本类型的补集，不是它的重复。

**`SessionStore.pendingApprovalPrompts`（派生层）。** 跨会话、按到达顺序列出仍然可答的审批；`approval` 改为经它读，于是同一个两分钟过期谓词只有一处，页面停止画的那张卡不会继续在别处被数着。

**`Roster.sections(_:query:run:pending:)` 与 `RosterRow.waitingOnYou`。** `pending` 与 `run` 同一个形状（`nil` = 调用方不持有这类事实），行标记由同一个 `PendingInbox` 决定。等待不是"在跑"的第四种理由：`isRunning` 不含它，一个开着问题卡的会话照样可以画成空闲——这正是要区分的两件事。

**界面（`SessionListView`）。**

- 名册 chrome 区多一行"等待带"：`[问号记号] N waiting on you ›` 加 `N running`。只在这一带**有话说**时出现（两个数都为 0 时整行不存在，那句话由版面自己说），`ViewThatFits` 在辅助字号下改竖排而不是裁切。
- 收件箱表 `PendingInboxSheet`（`DSSheetScaffold` + `List` + `DSListRow`）：问题与审批各一节；空的一节留一行"没有在等的问题 / 没有工具在等审批"，不留空白区块。
- 点一条：问题把 `QuestionRequest.key` 写进 `model.pendingAnswerKey`（与 `whale://answer` 同一条路，页面自己把那张卡翻到最前），再走名册自己的 `openSession` 推页；审批不需要 key——页面画的就是本会话最新那张。推入发生在 sheet 的 `onDismiss`，与新建表单同一条规矩。
- 行标记放在第二行（年龄那一行）而不是行尾：行尾那一列是"在跑"的槽，而两个状态可以同时成立——一个回合里问出来的问题既在跑又在等我。

**`screens(_:)`。** 四个 sheet 从 `List` 的修饰链搬进一个函数：那条链已经长到类型检查器走不动（它报在"手里正拿着的那一行"上，而那一行本身没有任何错）。

## Alternatives considered

- **只给 `runningOnly` 芯片加一个数字。** 芯片是开关，而它当初的宽度稳定是刻意的（"标与字形两态相同，所以它旁边的一切在切换时不动"）；把在跑数放进去，每有一个会话开始或结束，芯片宽度一变就推动计数行——否。
- **把两个数并进计数行文本（"5 of 40 sessions · 1 running · 2 waiting"）。** 402 pt 屏上 13 pt 字号放不下，会截成"5 of 40 sess…"，而这一行是名册唯一的范围读数——否。
- **审批也按 id 每张一行。** 会话页只画最新那一张审批卡，同一会话的第二行于是是一枚点到同一张卡的按钮，"点了没反应"的样子——本表每会话一行，并取最新的摘要。
- **在收件箱里过滤掉已关闭的卡。** 关闭卡不发帧也不拒绝，宿主仍在等；过滤等于因为"看过了"就让名册静音，而这正是要修的那个坑——不过滤，并在类型注释里写明。
- **把等待事实塞进 `RemoteSession`。** 那等于让名册快照背上卡片事实，线路契约要动，老宿主还得造字段——否。
- **用 `-WhaleRosterFixture` + `-WhaleQuestion` 造验收形状。** `-WhaleQuestion` 只给当前选中的会话种卡，而 `SessionRun` 由 `store.sessions` 构造、fixture 行不在其中，于是"在跑数"会与行上的徽标打架——验收改用 fixture 宿主，走真实的 `session.list` / `question.request` / `approval.request`，解析全是被测代码。

## Consequences

- 名册行多一处标记，行高不变；等待带只在有话说时占一行。没有新增网络请求，也没有新增协议方法：两个数都从既有的 store 派生。
- 已知边界：审批同一会话里有多张时，本表只列一张（页面只画最新一张）；`waitingCount` 是会话数而不是卡数，词上写的是"N waiting on you"。
- 证据：`xcrun swift test` 1605 tests / 206 suites 全绿（净增 17 条、2 个 suite），其中一条把"runningCount 等于画徽标的行数"钉成性质而不是描述；Duo 模拟器上两条 UI 用例（`RosterGroupingUITests` 的两条新用例）跑通并留下五张截图。宿主是一个 fixture bridge：四行名册（`session-running` 在跑 / `session-waiting` 两张问题卡 / `session-approval` 一张审批 / `session-idle` 空闲），它服务的每一帧都由被测代码解析。这个夹具没有进仓（本任务的边界不许在 `Remote/Sources/RemoteKit` 与 `Remote/Tests/RemoteKitTests` 之外新建文件），它必须服务什么写在用例文件头里，照那个重建即可。
- **未证明**：真机（iPhone 17 锁屏，`devicectl` 拒绝启动，SBMainWorkspace 报 Locked），折叠形态（Duo 外屏/内屏两种端口）本轮未测；`kfl` 的 `scan`/`audit` 通道对 SwiftUI 源码不适用，本轮只按设计系统（`DS*`）与截图核对。
