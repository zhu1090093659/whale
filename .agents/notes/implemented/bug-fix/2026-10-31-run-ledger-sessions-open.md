# Agent Note: 账本行上的会话 id 就是进会话页的门

Status: implemented

## Problem

两处已经"念出 id"的地方点不进去：[squad 页的 run 历史](../../../../ios/App/SquadDetailView.swift) 把 `SquadRun.sessionID` 当可选中的等宽文字打印，[看板卡的执行历史](../../../../ios/App/TaskDetailView.swift) 的 `session <id>` 同样只是文字。人看到"这次执行开了哪条会话"，下一步没有——id 只能手抄到名册里再找。

两处的 id 都是真的：`SquadRun.sessionID` 来自宿主写下的 run 记录（dsh-agents 的 ledger），`BoardExecution.sessionID` 来自执行记录（external 记录永远没有）。缺的不是数据，是门。

第三个缺口藏在顺序里：run 记下的会话是宿主刚开的，而本机手里的名册是上一次读到的。先推页再读名册，页面会先按 id 的尾巴命名、工作区那一行空着，身后那份列表也还没有这一行。

## Decision

- **门是整行，不是那行字。** 两处都把这一行做成 `Button`：命中面积是整行（列表行本来 ≥44pt），行尾一枚 `DSListAccessory(kind: .disclosure)` 说明它通向下一层。按钮的标签必须自己带 `.contentShape(Rectangle())`——少了它按钮只吃"画了东西"的那几块，点在行右半边的空白处什么也不会发生（2026-10-31 首次模拟器运行就是这样：行存在、朗读标签也对、点击落空）。列表行自己（`DSListRow`）一直是这么做的，这次只是把同一条规则用在同一形状的行上。
- **一条路由。** 两处都只写 `AppModel.pendingSessionPush`——`whale://session`/`whale://answer`、Team 卡页的 "Open the run's session"、DEBUG driver 用的是同一条。squad 那一屏不往 `squadPath` 上推会话页；看板那张模态表也不在自己的 `NavigationStack` 里另开一页。两处都是"落到名册那一屏，进那一条会话"。
- **推之前名册先认路。** [RootView.holdPush](../../../../ios/App/RootView.swift) 是新增的一道闸：id 不在名册里就先 `refreshSessions()` 一次，再挂起这条推入等名册那一屏挂稳。读不到也照样推——一次没读到的名册不是"这条会话不存在"，而点了没反应比页面先说读不到更糟。深链那条落地（`AppModel.landOnSession`）早就是"先读一次再判"，这道闸让 debug driver 与这两处账本行拿的是同一条规则。
- **模态表先收，再落地。** `TaskDetailView` 记下要落的会话、`dismiss()`，等表离开（`onDisappear`）才写那条路由。同一帧里"切 tab + 收表"会让收表卡在半路：2026-10-31 首次运行时表 30 秒后还盖在页上。仓库里同形状的先例是会话页那两个 sheet，推入挂在 `onDismiss` 上。
- **这条路的日志要能对账。** 一次成功的点击在 app 自己的日志里是五行：`execution row tapped …` → `card sheet gone; landing on …` → `roster read before pushing …: holds|no` → `NAV push … branch=compact path=1 roster=…` → `compact page appeared …`。"点了没反应"这种投诉只能靠这条链定位。

## Alternatives considered

**把会话页推到 Agents 那一栈上（`SquadRoute` 加一个会话分支 + 一个 `SessionDetailView` 目的地）。** 落选：那会造出第二种会话页——同一屏在两条栈上各一份、返回键有两个去处，而 `SessionStore` 一次只开一条会话；也落选"两处同一套路由"，因为看板那张表在 Tasks tab 里是模态的，只能在表收起来之后落到名册那一屏，一处推栈、一处切 tab 就是两种走法。

**只把 id 那一行文字做成按钮，保留 `textSelection`。** 落选：可选中文本的选中层与按钮抢同一次手势，而 17pt 高的文字行不是命中面积。行变按钮之后 id 仍留在朗读标签里，名册那一屏的 "Copy session ID" 菜单动作也还在。

**不做名册读取，直接推；或在两张屏各自写一遍"先刷新再推"。** 落选：前者让页面先按 id 的尾巴命名、工作区一行空着，而这正是需求点名的顺序；后者是同一条规则的第二份实现，两处迟早分叉。放进 `RootView` 之后深链、DEBUG driver 与这两处账本行拿的是同一道闸。

**给 squad 那一半也造一个 DEBUG fixture。** 落选：squad 的 run 是宿主 ledger 里的记录，组装点在 `AppModel`，为一条 UI 用例改那条装配线不划算；真宿主那一跑已经把两件事都证了（点得进去、名册先认路）。

## Consequences

- squad 页点一行会离开 Agents tab、落到 Sessions tab 的那条会话（返回键回名册；Agents 那一栈还留着 squad 页，切回去就在）。
- 一次从名册外的推入最多多一次 `session.list`；id 已在名册里时一次也不多（深链落地前 `landOnSession` 已经把名册读过一遍）。
- 两处的会话行不再能长按选中文本；复制仍在名册那屏。
- [会话栈一次只装一屏](2026-10-27-session-stack-holds-one-page.md) 那条"一个入口、一层"的规则不变，只多了一道前置闸；那条记录已同步一句指向这里。
- 用例里的启动多了一次自己的判据：`XCUIApplication` 的启动参数在 Duo 上观测到会落空（进程停在登录墙），所以"参数有没有生效"是一个断言，没生效就重来一次启动（最多三次）。这是测试基础设施的补丁，不是产品的第二条路。
- 证据（全部来自 Duo 模拟器，2026-10-31）：
  - 看板（fixture 卡，无宿主依赖）：`execution row tapped … → card sheet gone … → roster read before pushing …: no → NAV push … roster=no → compact page appeared …`，用例通过。
  - 看板（真宿主上的真卡 `61319723-…`）：同一条链，`roster=holds`，落地的页随即发出 `session.snapshot {"sessionId":"session-4754c793-…"}`，截图上是那条会话自己的转录（工作区 DNA、5 turns）。
  - squad（真宿主 `ws://127.0.0.1:63500`，队 `四季如歌科研小队`）：点击落到那条 run 的会话页；另一次运行记到 `roster read before pushing …: holds`，与上面 `: no` 一起把"先读再推"的两支都走到。
- **未证明**：真机（iPhone 17）上没有跑成——`xcodebuild test` 在真机上的 runner 启动失败（`Early unexpected exit … code 74 before establishing connection`），一条真机证据也没有拿到；因此"402pt 上点一行进会话页"的手感与命中面积未测，本轮全部 UI 证据出自 Duo 模拟器。
