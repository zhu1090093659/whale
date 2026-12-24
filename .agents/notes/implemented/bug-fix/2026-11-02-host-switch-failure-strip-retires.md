# Agent Note: 切换宿主的失败横幅随事实收回

Status: implemented

## Problem

真机 2026-11-02 11:31 帧（用户报告）：名册顶部一条失败卡写着「无法连接 local1」并带「重试」，同时右上状态点是绿的、计数行是 `local1 · 2，共 104 个会话`——宿主早已回答，卡片却还在。两个缺陷叠在同一张卡上：

1. **卡片不随事实收回。** 该卡由 [SessionListView.swift:595](../../../../ios/App/SessionListView.swift) 的 `hostSwitchPhase` 从 `failedHostSwitch` 得出，而 `failedHostSwitch` 全仓只有三处写入：发起新切换时清空、卡上 X 的 dismiss、`settle(reached: false)` 时写入。切换目标后来自己回答了（重连策略拨通），没有任何一步把这个值收回，而 `hostSwitchPhase` 只看它是否非空，于是一张「连不上」的卡会站到本次会话结束。
2. **「重试」是空转。** `AppModel.move` 在第 2 步就 `ledger.setActive`，失败判定在其后，所以失败卡的宿主**已经**是账本里的当前宿主；`retryHostSwitch` 转手 `performHostSwitch` 撞上「目标就是当前宿主，不算切换」的守卫直接 return——不重拨、不换卡、没有任何界面变化。真机上按过一次的人只会更确信这张卡坏掉了。

## Decision

三处改动，都在 `SessionListView` 里：

1. **绘制按事实。** [`hostSwitchPhase`:595](../../../../ios/App/SessionListView.swift) 只在 `!model.store.link.isLive` 时给 `.unreachable`。一句「这台 Mac 没回答」只在它还没回答时成立，链路一活它就是假话。
2. **收回按边。** [`onChange(of: model.store.link.isLive)`:495](../../../../ios/App/SessionListView.swift) 在 live 这条边上用 `DS.Motion.stateChange` 清空 `failedHostSwitch`——与 `switchedNotice` 同一条退场动效。只在边上读一次，所以之后一次掉线不会把几分钟前那次切换的旧话重新端上屏。
3. **重试真正重拨。** [`retryHostSwitch`:686](../../../../ios/App/SessionListView.swift) 在目标已是当前宿主时调 `model.store.reconnect()`（`BridgeClient.reconnectNow(reason: "user")` 对已经放弃的重连循环会新起一轮），卡片留在原位直到链路回答：它说的是事实，回答之前它没说错，回答之后由第 2 条收回。

## Alternatives considered

- **只做派生（只在绘制处加 `!isLive`）**：落选。值不清，等下一次掉线，那张没有对应切换动作的旧卡会自己冒出来——把「滞留」换成了「诈尸」。
- **只做边收回（不动绘制）**：落选。边没送到（宿主恰在 `failedHostSwitch` 写入前一帧回答）时横幅永久滞留，正是本次缺陷；两处各管一件事：一处决定画什么，一处决定值何时退役。
- **重试时进「正在切换」进度态**：落选。账本根本没动，说 `Switching to X…` 是假话；这段时间的进度已经由状态点自己的旋转态给出。
- **改掉 10 秒判定（等更久或取消）**：落选。「一张永远不落地的卡比说一句没回答更糟」是原设计，本次不动；回答迟到的情形由第 1、2 条兜住。

## Consequences

- 宿主回答之后，失败卡自动收回；「重试」从空转变成一次真实重拨。
- 失败卡的存在时长现在等于「宿主不回答」这段事实的长度，而不再是一个 `@State` 的寿命。
- 边界：本仓没有能让同一台宿主「先不答、后回答」的夹具（`-WhaleSeedHosts` 种出来的 `fixture-N.invalid` 恒不可达），因此「收回」这条边没有自动化读数，只有代码路径与构建证据；用两个夹具宿主 + 一个定时开合的 TCP 闸门可以补上这条 lane，本次未做。

### 证据

- 构建（Duo 模拟器，`7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`）：`** BUILD SUCCEEDED **`。
- 既有切换用例在改动后通过：`Test Case '-[WhaleUITests.MultiHostUITests testTheChipOpensTheDevicePanelAndOneTapMovesThePhone]' passed (28.891 seconds)`，`** TEST SUCCEEDED **`。
- 真机复现帧：用户 2026-11-02 11:31 截图，绿点与「无法连接 local1」并存。
