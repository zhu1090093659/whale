# Agent Note: 尾部跟随只由手指关闭，轮次列表开在当前轮

Status: implemented

## Problem

真机反馈：轮次切换与下滑到最底部仍然有问题。用模拟器加 `Remote/build/fixture_bridge.py` 复现，得到三件可复查的事实：

1. **流式回答完全不再跟随。** 对 19397（`--stream-seconds 900 --stream-interval 0.2`）在 t≈10 s、16 s、36 s 截三张图，三张逐像素相同：视口停在快照最后两行，而宿主在同一时段仍在写 delta（app 日志里 chunk 221 落在 t=+48.9 s）。屏幕右下角同时挂着 "Jump to the latest"，即 `followsTail` 已被关上。
2. **键盘抬起后发送，自己刚发的那行不在屏内。** 1200 行会话里 `session.prompt` 之后 `sent.exists = false`、`jump = true`：键盘缩短转录被当成"操作者离开尾部"，门一关，追加的行没有任何东西把它带进视野。
3. **轮次列表总从 Turn 1 打开。** 150 轮的会话里，正在读的那一轮在九屏之外；"Reading now" 既不在屏内，也不在无障碍树里（行的 `accessibilityLabel` 把子文本盖住了）。

三件事同一个根：`followsTail` 由"视口离尾部多远"推断，而距离分不清手指和布局。内容长高、键盘把视口变矮、卡片插在转录下面都会让距离变大，它们都不是操作者的意图；一次这样的事件就把门永久关上，因为再没有任何东西开门。上一轮记录（[流式传输中切换轮次不再被拽回](2026-10-17-streaming-turn-switch-holds-its-ground.md)）里的 `reachedTail` 收敛规则也只是在赌"下一次 append 会再问一次"，静态转录没有下一次。

## Decision

`followsTail` 只由一件事关闭：操作者自己把视口挪离尾部。`onScrollPhaseChange` 判定谁在动 —— tracking、interacting、decelerating 是操作者，pin 自己的动画（animating）不是，内容或视口尺寸变化根本没有相位。到达尾部仍然无条件开门（谁到都算），所以 jump 控件与轮次跳转照旧恢复跟随。

配套三处：

- 视口高度变化时，若仍在跟随就重新 pin。键盘把转录变矮后，最新几行原本留在 composer 底下，而门按设计不再被这件事关掉，只有这次重 pin 能把它们带回来。
- "Jump to the latest" 在 120 ms 后补一次同样的 `scrollTo`：长转录上第一次请求可能打在尚未布局的行上被丢弃，而按钮同时消失，操作者就停在原地。
- 轮次列表用 `ScrollViewReader` 打开在"正在读的那一轮"（居中，两次请求），并把当前轮写成该行的 `accessibilityValue`（"Reading now"）。列表此前总是从第一轮开始，等于把"切换轮次"变成"先找到自己"。

## Alternatives considered

- **保留距离门，再加一条自愈规则**（例如"跟随中落后就再 pin 一次，超过 N 次才关门"）。距离仍然无法区分手指与布局，任何自愈阈值都要靠猜；上一轮已经用一条 0.6 s 时间窗证明过猜法是错的（[尝试与撤回](../../rejected/bug-fix/2026-10-17-hold-the-chosen-turn-while-streaming.md)）。
- **只在发送时重新开门。** 流式冻结不是发送触发的：没人碰屏幕，门自己关上了。
- **把尾部 pin 换成内容高度触发的零动画 pin。** 2026-10-17 真机白屏的直接原因，已回滚（[尝试与撤回](../../rejected/bug-fix/2026-10-17-hold-the-chosen-turn-while-streaming.md)），不再考虑。
- **轮次列表按最新在上排序。** 序号会倒着读，与 rail 的语义相反；只修列表的打开位置就够，不必改它的顺序。

## Consequences

- 流式跟随不再自己停下：新用例 `testFollowingSurvivesAStreamingTurn` 在 20 s 的流里每 0.5 s 断言一次"回到底部"控件没有出现。
- 键盘抬起后发送仍然落在最新一行：新用例 `testSendingOnALongTranscriptShowsTheSentRow` 断言刚发送的行在屏内、且没有出现"回到底部"。
- 轮次列表开在当前轮，跳转仍落在该轮的开头行：新用例 `testPickingATurnLandsOnItAndTheWayBackReachesTheTail` 断言列表里带 "Reading now" 的行在屏内、所选轮的开头提示词离导航栏不到 120 pt、回到底部控件能把最新的行带回屏内。
- 判别器：把 `Remote/App/SessionDetailView.swift` 换回上一版（`git stash` 只藏这一个文件）后，三条新用例全红，失败原文分别是 `the stream closed following after 0 rounds without a gesture`、`the row that was just sent is not on screen: absent`、`the list did not open on the turn being read, or did not say which one it is`。
- 状态机少了一个 `@State`：`reachedTail` 删除，它的职责（别把一次失败的 pin 读成操作者离开）改由相位承担。
- 已知残余：点状态栏"滚到顶部"是程序化滚动，相位是 animating，因此不会关门 —— 下一次增量会把视口拉回底部。要修需要区分"我们的 pin"与"别人的程序化滚动"，而 SwiftUI 的相位不给这个信息；先记录，等有真机证据再动。
- 另一个旧结论不变：跟随状态下快速流式里视口仍可能落后最新内容几行（[上一轮记录的待观察项](2026-10-17-streaming-turn-switch-holds-its-ground.md)）。本轮的断言只说"没有停止跟随"，没有声称"零延迟"。
- 验收证据（模拟器 `Wordbook Demo`，iPhone 18 Pro / iOS 27.0）：`ComposerUITests` + `TranscriptUnderStreamUITests` 一轮全量 = 19 条里 17 条首轮通过，两条（`testAChipKeepsTheDraftsFirstLineAtTheTop`、`testAtAccessibilitySizeWholeLinesAndAReachableSend`）报 `kAXErrorServerNotFound` 与探针缺失，单跑各自通过（128.5 s / 44.3 s）；提交后再跑 4 条流式与轮次用例 = 3 条通过，`testPickingAnOldTurnWhileStreamingHoldsItOnScreen` 同因失败，单跑通过（50.2 s）。`make check` = 348 tests / 44 suites 通过，结构校验 37 条记录与 113 条相对链接全过。
- 真机证据（`iPhone`，iPhone 17 / iOS 27.0，就是用户自己那台）：三条新用例逐条通过 —— 流式跟随 28.4 s、轮次列表与跳转 18.7 s、键盘/发送 19.4 s（`MEASURE after-send: exists=true onScreen=true jump=false keyboards=0`；该机连着硬件键盘，软键盘不会出现，所以用例把键盘当成被测事实而不是前提）。
- 测试基础设施的限制（不是本轮改动）：流式会话的用例偶发 `kAXErrorServerNotFound`，单跑必过。原因与上一轮记录的巨型文本节点同源 —— fixture 把整段流写进同一个文本节点，一次无障碍快照要把它整个读一遍。
- 后续：这条决策的**规则**未变，但它被问的**时机**改掉了（相位与几何两条通路各自判定），见 [2026-10-19 的记录](2026-10-19-live-rows-wear-their-turn-and-follow-is-judged-twice.md)。
- 真机上跑 UI 用例的做法：`TEST_RUNNER_` 前缀的环境变量到不了 UI test runner（上一轮记录的结论仍然成立），但 `.xctestrun` 里的 `EnvironmentVariables` 会 —— 把四个 `WhaleUITestOrigin*` 指到 Mac 上 `--host 0.0.0.0` 的 fixture 端口，再 `xcodebuild test-without-building -xctestrun … -destination 'platform=iOS,id=…'` 就能在真机上跑同一批用例。这台设备没有截图服务（`idevicescreenshot` 报 screenshotr 不可用），真机截图只能靠用例附件。
