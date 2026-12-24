# Agent Note: 实况卡说的是状态，不是内容，也不会假装还活着

Status: implemented

## Problem

agent 跑一个回合可能要几分钟，人不会一直盯着屏幕。Live Activity 与灵动岛正好覆盖这段时间：它在 App 退到后台之后仍然显示在锁屏和顶栏上。

但它有一个别的入口都没有的危险：**它会一直显示在屏幕上，直到有人收起它。** 一个小组件画错了，用户扫一眼就过去了；一张实况卡显示"正在跑"，用户会相信 agent 还在干活——哪怕它二十分钟前就结束了、甚至 App 已经被系统收走。

## Decision

**三件东西决定这张卡：阶段、时间戳、以及不显示正文。**

- 阶段由纯 reducer 决定（[RemoteKit/SessionActivity.swift](../../../../ios/Sources/RemoteKit/SessionActivity.swift)）：名册没有该 id → `ended`；有未 continued 的提问 → `waitingForAnswer`；`Roster.runningIDs` 命中 → `running`；否则 `ended`。**链路断了不翻阶段**（idle/connecting/retrying/failed/closed/unpaired 六态都测过），因为后台被系统掐掉 socket 是常态，那不是"回合结束"。
- **计时交给系统**：`Text(timerInterval:countsDown: false)` 由系统自绘，本进程不 tick。这既省电也避免了"App 死了计时还在走"的假象——计时本来就该由系统给。
- **`staleDate` 是硬要求**：每次更新都设 `now + 90s`。主张没变就不发更新，所以一个长回合静默 90 秒后，系统会把卡标旧；此时卡上的一切换成 "As of …"，不再声称 Running。宁可显得慢，不可显得假。
- **只有状态，没有内容**：会话名、工作区短名、状态词、提问的 header 行、最多两个选项**标签**（不是按钮）。用户消息、助手回答、思考、工具输入输出、问题正文一律不进——有单测把这三类文本塞进题面，断言编码后的 state 里搜不到。
- **刻意没有按钮**：能点的按钮必须是 `LiveActivityIntent`，而 intent 必须对扩展可见。App target 里的 intent 扩展看不见；放进共享模块又会把连接与凭据带进扩展进程——正是本仓明令禁止的第二套传输。**一个点了没用的按钮比没有按钮更糟**，所以这一轮整张卡只做 `widgetURL` 到会话页。

## Alternatives considered

**放一个"停止"按钮，先用 OpenURL 凑。** 落选：点一下只是把 App 拉到前台，用户以为停止成功了而回合还在跑。这类"看起来能用"的假控件比缺功能更坏。

**把 intent 放进共享模块（RemoteKit）以便扩展可见。** 暂不选：那等于把 `SessionStore`、凭据读取和重连策略打进扩展进程，与"扩展无传输"这条硬规矩正面冲突。要做得先把连接的生命周期与凭据访问从 App 里拆出来，是一个独立变更。

**在卡上显示最后一条助手消息。** 落选：实况卡长驻锁屏，内容泄漏面比通知还大；而且内容一旦进卡，就会出现"卡上是旧的、会话里是新的"这种更糟的不一致。

**自己 tick 计时。** 落选：App 被挂起后 tick 就停了，屏幕上会留下一个冻结的数字；`Text(timerInterval:)` 由系统算，App 死不死都一样准。

**不设 `staleDate`。** 落选：那正是"死了二十分钟还在显示正在跑"的成因。

## Consequences

- `failed` 阶段今天**没有上游事实**：`SessionStore` 的 turn-end `reason` 只写日志、不是可观察值，所以 reducer 用 `SessionActivityFacts.turnEnd`（默认 nil）承载它。阶段可达、有单测，但驱动目前传 nil——要让它在真机出现，得先让 store 暴露"某会话最近一次 turn-end reason"。
- 长回合会被标旧：静默 90 秒后卡片显示 "As of …"。这是有意选择（主张没变就不发更新），代价是用户可能以为卡死了。
- 真机一片空白：设备锁屏 + App Group 未注册，"锁屏 90 秒后呈现为旧"这条仍属未证明。
- 灵动岛与锁屏卡共用同一套行；`minimal` 只有一枚字形，其余信息靠点开。
