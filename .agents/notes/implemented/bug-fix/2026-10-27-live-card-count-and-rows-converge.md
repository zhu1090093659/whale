# Agent Note: 锁屏实况卡的计数与行改用会话列表的口径

Status: implemented

## Problem

2026-10-27 的报障：手机上实际有 5 个会话在跑，锁屏实况卡只显示一个会话在跑，过一会儿又突然显示三个；
卡角标的数字与 App 列表对不上。真机取证（iPhone 17，容器与日志当次拉取）把两处缺陷钉在本地写卡路径上：

1. **计数取错了集合。** [SessionActivity.state(for:from:asOf:)](../../../../ios/Sources/RemoteKit/SessionActivity.swift)
   当时是 `max(1, run.runningIDs.count)`。`SessionRun` 会把 `origin=subagent` 的子会话一起点亮，
   而名册页存着 `WhaleRosterScope = {"hideSubagent":true,...}`（设备 Preferences 实测），列表因此只画
   顶层行。当晚同一时刻：名册 1368 行、`agentRunning` 7 行、lineage 点亮 9 行（含 4 个 subagent 子会话），
   App 日志 `LIVE reconcile … running=10`，宿主编排 §29 推来的那一份写 4/5。
2. **本地写卡从不填 `rows`。** 驱动只调 `state(for:from:asOf:)`，该函数不传 `rows`，
   `cardRows` 于是永远走 `plainRows` 合成一行。扩展探针 `live-probe.txt`：6829 次渲染里
   `rows=0` 有 1418 次，`rows=1..3` 只有 350 次 —— 那 350 次全是宿主 §30 推送来的。
   同一个会话的卡因此在"1 行（本地写）"与"3 行（推送来）"之间来回跳。

## Decision

**卡的计数与行只认一个集合：名册默认作用域会画出来的在跑行。** 具体是
[SessionActivity.cardSessionIDs](../../../../ios/Sources/RemoteKit/SessionActivity.swift) 的一个模块内
纯函数：只在 `facts.sessions` 里取、排除 `archived` 与 `isSubagent`、且被 `facts.run` 点亮；
在等答的按提问到达序在前，其余走 `Roster.ordered(.recent)`，同一会话只出现一次。
`runningCount` 与 `rows` 都由它派生，因此卡上的数与列表上的行不可能再是两个答案。
行名走 `Roster.label(for:names:)`（`facts` 因此新增 `names`，App 传 `store.titles`），
显示名的清洗仍只在 `plainRows` 里做一次。

三条边界条件，都是取证推出来的，不是口味：

- **3 行装不下时留一行给在跑的。** 原先"等在答优先"在满载时会让 3 行全被在等答的占满，
  在跑的会话一行也看不到 —— 正是报障的画面。
- **卡自己的会话是唯一例外**（`keeping:`）。`selection` 不排除 subagent，子会话提问时会排在最前，
  卡就为它打开；若它也按同一过滤被剔掉，锁卡上既没有自己的名字（锁卡只画 brand 行与 rows，
  从不画 `attributes.displayName`），§29.3 的问题头与选项也会整块丢掉。例外只绕过 `archived`
  与 `isSubagent` 两道过滤，名次不变，`cut` 之后仍在。
- **推送来的 `content-state` 一个字节都没拦。** 客户端本地自己算，宿主 §29/§30 的载荷照旧解码渲染。

顺带补的同一类缺口：[ActivityDriver.connectionFacts](../../../../ios/App/ActivityDriver.swift) 原先硬编
`jobs: []`（文件里就写着"这是限制不是答案"），现在由 `start(store:log:jobs:)` 的默认参数接住，
AppModel 传 `{ jobs.jobs }`，因此靠后台 job 撑着的会话不再出现"列表说在跑、卡说 Turn finished"。
排查用的一行也改了：`LIVE reconcile` 追加 `oncard=`（卡自己印的数），`running=` 保留 `SessionRun` 全集
—— 两者之差本身就是信号；这一行原先只印全集，本次排障正是被它带偏去查宿主推送。

验证：`cd Remote && xcrun swift test` → 1216 tests / 163 suites 全绿（新增
`SessionActivityCardRowsTests` 12 条）；`swift build`、`make check`、真机目标构建均通过；
真机已安装本轮构建（`build/dd-foundation`）。

## Consequences

- **锁屏外观已复核。** 装机当时手机锁着，`Activity.request` 先报了 `visibility`；解锁后再启动，
  卡起来了，探针记下 `lock-body … running=5 rows=3`，owner 的同一时刻锁屏截图是"5 running"加三行
  全 `Running`（2026-10-27）。本轮之前那张卡写的是 10 running 加一行。
- **jobs 变化不会单独触发 reconcile。** `ActivityDriver.armWatch` 观察的是 `sessions/questions/link/
  selectedSessionID/turnRunning`，没有 jobs 的可观察句柄；只跑 job 不动其它事实时，卡要等下一个 pass
  （任一被观察事实变化）才带上这条证据。这是既有架构的边界，不是本轮引入。
- **同一进程持两张卡时 `oncard` 只报第一张**（`slots.keys.sorted().first`）。capacity 为 1，
  只有 adopted 集可能出现多卡，故取确定性首个，注释里写明。
- **推送侧口径未在本仓改动。** §29.3 规定 `runningCount` 是桥的数；本轮只让本地写卡与列表一致，
  桥推来的数仍原样渲染。若宿主将来按"含子会话"计数，卡在推送到达时仍会短暂变回那个口径。
- `Remote/README.md` 的测试计数（758 tests / 104 suites）在本轮之前就已过期，本轮未动（按边界）。

## Alternatives considered

- **让卡继续只等宿主推送。** 否决：探针证明本地写卡才是绝大多数渲染（1418 : 350），
  不改本地路径等于保留报障画面。
- **计数保留 `SessionRun.runningIDs` 全集、只改行的顺序。** 否决：列表按 `hideSubagent` 隐藏子会话，
  全集里必然有画不出来的行；那不叫"顺序不同"，叫一个问题的两个答案。
- **把"卡自己的会话"从 `selection` 里剔除（不为子会话开卡）。** 否决：子会话提问正是这张卡存在的
  场景之一，剔掉会丢掉 §29.3 的作答入口。
- **为 `LIVE reconcile` 加一个 public 计数访问器。** 否决：驱动在 App target，取卡的数可以用
  已有的 `state(for:)`，不必为一行日志扩公共面。
