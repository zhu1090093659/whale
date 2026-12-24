# Agent Note: 回合运行中可追发，消息落在这一回合之后

Status: implemented

## Problem

回合一开跑，输入条的发送键就不再渲染，原位换成停止键（[SessionDetailView.controlBar](../../../../ios/App/SessionDetailView.swift)）。
宿主正在写答案的那几十秒，正好是操作者最想把下一句先递出去的时候，而这条路上唯一的发送入口整段时间不存在。

协议并不要求这样。[protocol-v1](../../../../docs/protocol-v1.md) §2 把 `session.prompt` 的模式固定为 `queue`：
宿主接下这一帧，把它排在当前回合之后跑。store 的 `send` 里从来没有 `turnRunning` 闸门——Siri 与分享扩展一直在
走同一个方法，它们发得出第二帧；门只装在界面上，而且装错了位置。同一个闸门也压在客户端自己的离线队列上
（`pumpOutbox` 的条件含 `!turnRunning`），于是链路回来时若正好有回合在跑，队列也只能干等。

停止键和发送键共用一格，是这条门禁的另一半代价：它把"想追发"和"想打断"两个相反的动作绑成一个互斥状态，
而这两件事在真实使用里经常同时成立（答案还在写，但下一句话已经想好了）。

## Decision

1. **发送键常驻。** `controlBar` 不再按 `turnRunning` 换掉发送键；`canSend` 一如既往只看"有没有东西可发"和"会话是否打开"。
   回合中键面从飞机换成时钟（`Iconoir.clock`，与待发行同一个记号），键的 `accessibilityValue` 是
   "Queued after this turn"。"这一按下排在这一回合之后"因此写在控件自己的状态里，输入框下不新增任何解释句
   （沿用 [输入框下不留解释句](../simplification/2026-10-21-composer-explanation-line-removed.md)）。
2. **停止键另给一格。** `DSActionButton(role: .destructive, icon: .square)`，36pt 槽位，紧挨发送键左侧，
   `accessibilityLabel` 仍是 `Interrupt turn`（真机证据通道靠这个名字找它）。发送键保持行尾、保持槽位，拇指的目标不移动；
   两个键在同一个底部行上，单手可达。这条取代 [模型选择挪到发送键旁边](2026-10-20-model-chip-beside-send.md) 里
   "运行中发送键换成停止键"那一句。
3. **追发行不进 transcript，进 `queuedBehindTurn`。** 一行 prompt 落在活转写的中间会把答案劈成两半：
   `appendStreaming` 只把增量折进**最后一行**，中间插一行会让上面那块 settle、再开新块。所以行等回合结束再进转写
   （`settleQueuedBehindTurn`），顺序就是按下发送的顺序；行不带 turn 号（`TurnAnchors` 从邻行解析，和宿主的
   `user/message` 一样）。回合结束前，这些行由页面的尾段画在正文之后——正是它们将来落地的位置，而文案是行自己的状态
   行："Queued. It goes after this turn."（`TranscriptRow.waitsForTurn`）。
4. **回合末与打断之后，宿主已接受的追发就是下一回合。** `turn-end` 与 `session.interrupt` 结束时若还有这样的行，
   `turnRunning` 保持为真：那颗 prompt 已经在宿主的队列里，页面不该在"自己刚排上的那一回合"里退回空闲，
   否则那个回合就没有停止键。
5. **离线队列的闸门只剩链路。** 这一条取代 [离线发送进队列](./2026-10-23-offline-outbox-queue.md) 的规则 1 后半句。
   `pumpOutbox` 的条件从 `while link.isLive, !turnRunning, …` 收成
   `while link.isLive, …`：一条在回合中被接受时，它的行走同一条排队（`deliverQueued` → `queuedBehindTurn`），
   被拒绝时行回到转写里、带队列自己的原因与丢弃控件。`link.isLive` 留着是这个条件存在的理由——
   对着死掉的 socket 推队列，等于把每一条都花在一帧永远到不了的帧上。
6. **一条语义，两个入口。** 追发的判定全在 `SessionStore.send` 里，Siri、分享扩展与主界面走的是同一个方法，
   所以没有"界面能发、旁路发不出"或反过来的两条结论。
7. **回显不新开一行。** 宿主对一条还在排队的 prompt 发回的 `user-message` 认领的是 `queuedBehindTurn` 里那行
   （`applyUserMessage` 先查这张表），它的引用写回那行，转写里不多出一行重复的话。

## Alternatives considered

- **长按发送键打断。** 一键两义、且打断藏在隐藏手势里；现有真机证据通道（`SessionPerformanceUITests` 里找
  `Interrupt turn` 的那些断言）得整段重写成"长按"，而"这一下是停还是发"在按下之前仍不可见。放弃。
- **停止键搬到导航栏或页头。** 回合中那颗控件离拇指最远，而"停"恰恰是紧急动作；一屏之内为它多走半屏是错的取舍。放弃。
- **追发直接落进 transcript（今天 `send` 的做法）。** 见 Decision 第 3 条：答案会被劈成两块，而且
  `turnCursor.openedTurn()` 会提前推进回合号，正在写的那个回合被重新编号，后续增量的归属全错。放弃。
- **追发只本地排队、回合末才发帧。** 屏幕上看不出区别，但把"宿主的 queue 语义"换成了我们自己的队列：宿主根本没拿到
  这条 prompt，App 被挂起或回收时它就没了，而且 `accepted` 永远等不到。放弃。
- **用 `session.interrupt` 抢先发。** 那是打断：用户会看到答案被截断，而这正是要避免的"伪装成打断"。放弃。
- **给 `TranscriptItem.Delivery` 加第三个 case 画这句文案。** `delivery` 是离线队列的状态词汇（`queued` / `failed`），
  追发不在那条队列里；这一卡的改动面也只到这四个源文件，`Transcript.swift` 不在其中。改为行的 `waitsForTurn` 参数，
  复用同一个 `queueLine` 画法（同一套记号、同一个字号档）。放弃。
- **把附件一起放进回合中的草稿。** `attachmentsEnabled` 仍在 `turnRunning` 时禁用，这一轮没有改：宿主如何对待一条
  排队 prompt 携带的附件没有证据，这一卡不动它。

## Consequences

- 一条追发从按下到落地之间，只有两处说它"排在后面"：键面（时钟 + 无障碍值）与行自己的状态行。整段话都在控件与行上，
  输入框下面仍然没有句子。
- 重连/基线替换不重画 `queuedBehindTurn`：它是手机自己的投影（和离线队列的行同一个道理），回合末落地。
  如果某次基线恰好落在"宿主已投递、`turn-end` 还没到"的那一格里，宿主那行和这里的行会一起出现一次；下一次基线会把
  多出来的那行收掉。
- **中断与队列的关系按协议读，未在真宿主上验证。** §2 说 `session.interrupt` 只取消当前回合，所以打断之后那颗已接受的
  prompt 仍按 `turnRunning = true` 继续。若某个宿主在打断时把队列也丢了，页面会一直挂着一颗停止键，直到下一次基线。
- **斜杠行不在这次语义里。** `send` 仍先问 `session.command`，回合中它照样直达宿主、没有排队语义——宿主怎么对待一条
  在回合中到达的命令，本轮没有测，也没有改。
- **附件不在回合中可加。** `+` 仍按 `attachmentsEnabled` 在回合中禁用，所以一条追发带的是按下之前就已经在草稿里的图片。
- 真机用例是 ComposerUITests (`Remote/UITests/ComposerUITests.swift`, retired) 里新增的
  `ComposerGestureUITests/testSendTapDuringARunningTurnQueuesTheFollowUp`：真机上的两次点击（发送、追发），
  断言键面、键位与"排在后面"那行。它对着 [scripts/fixtures/follow-up-bridge.mjs](../../../../scripts/fixtures/follow-up-bridge.mjs)
  跑——一个把回合按住不放的协议 v1 夹具宿主（真宿主几秒就答完，反复跑"在回合中打字"是赢不了的竞速）。
  夹具替换的是宿主的节奏，不是 App 的路径：prompt 是真点击、帧是 shipped 的 `session.prompt`、答案来自 §2 的 `queue`。
  **本轮它没有在真机上跑起来**：XCTest runner 三次都在引导阶段退出（`The test runner exited with code 74 before
  establishing connection` / `Failed to retrieve test configuration from IDE`），用例一行都没执行。真机证据因此走实拍：
  iPhone 17 上的三张截图（运行中两键同屏、追发行的状态行、回合末落地）与 App、夹具两侧的原始日志。
