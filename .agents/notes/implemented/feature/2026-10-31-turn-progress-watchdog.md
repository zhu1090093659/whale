# Agent Note: 回合有没有进展，由线路上的沉默判定

Status: implemented

## Problem

连接存活看门狗只管一条 socket。它 2 秒 tick、静默 8 秒自发 `ping`、超过 20 秒判死
（[BridgeClient](../../../../ios/Sources/RemoteKit/BridgeClient.swift)，取舍见
[断线判定从几十秒压到二十秒](../bug-fix/2026-10-19-liveness-detection-in-seconds.md)）。
它答得再准，也只回答"这条 socket 还说不说话"。

回合卡住时 socket 往往完全健康：宿主在跑、`turn-end` 没来、屏幕上只剩一个转圈。手机这侧此前
**没有任何东西**能说"已经 N 分钟没有新东西了"——在 `Remote/Sources` 与 `Remote/App` 里搜
`turnStall` / `noOutput` / `turnDeadline` / `lastDeltaAt` / `agentStillRunning` 零命中。

失败形态不是进程崩溃，而是"它好像还在想"：模型陷入无效循环、偏离目标，或宿主卡在一次调用里。
用户手上的证据只有"没有新字"，而协议里没有任何一方替他说这句话。

相邻的两处事实都不回答这个问题：[SessionRun](../../../../ios/Sources/RemoteKit/SessionRun.swift)
回答"这活是不是还在跑"，[§34 的 quiet 判定](../../../../docs/protocol-v1.md) 回答"回合结束通知
要不要压着"。跑着与动着是两件事。

## Decision

**一、判定是一个纯值，输入全是协议事实。** 新增
[TurnWatch](../../../../ios/Sources/RemoteKit/TurnWatch.swift)：`Facts` 收 `linkLive`、
`turnOpen`、`realigning`、`phase`、`silence`、`acknowledged`、`interval`，`verdict(_:)` 是纯函数。
`phase` 只有四个取值，每一个都是一条线路事实：`tool-call` 没有 `tool-result` 收掉（§2）、该会话
有一张待答提问或审批（§3、§24）、有 delta 到过且最新一条是输出、有回合开着但一条 delta 都还没到。
`turnOpen` 也由两条事实之一成立：本连接自己发起且没看到结束的回合（`turnRunning`），或 §9 名册对
该会话自己的 `agentRunning` 回答 `true`——后者是"在通知里点进来，看 Mac 上开着的那个回合"唯一
能成立的方式。

**二、一个数字：720 秒，来自实测而不是手感。** 2026-10-31 在本机 DSH 会话库
（`~/.dsh/sessions/**/session.v4.jsonl.zstd`，699 个会话文件、2,175 个回合，也就是手机对端的同一个宿主）
逐条读 `type` / `time`，按 `turn/start`、`turn/end`、`step/start`、`tool/call`、`tool/result`、
`assistant/message` 配对统计。复跑脚本是 measure-turn-gaps (`scripts/measure-turn-gaps.mjs`, retired)，
定义、口径与百分位取法都写在它的头注释里：

| 量的是什么 | n | p50 | p99 | p999 | max |
|---|---|---|---|---|---|
| A：回合内相邻两条记录之间的空档，且当时没有调用在飞 | 185,493 | 0.00 s | 32.7 s | 95.9 s | 601.6 s |
| B：同一口径，只数六类线路事件 | 120,478 | 0.02 s | 39.8 s | 128.9 s | 713.6 s |
| 回合开始到这个回合第一份输出 | 2,123 | 8.2 s | 90.9 s | 208.5 s | 208.5 s |
| `tool-call` 到它的 `tool-result` | 37,920 | 0.3 s | 190.2 s | 600.0 s | 665.6 s |
| 一个完整回合 | 2,175 | 143.1 s | 3,903.8 s | 6,886.3 s | 6,886.3 s |

A 与 B 是同一次测量的两种读法：A 数回合内每一条带 `time` 的记录，B 只数手机能看见的六类事件，
中间那些记录被抹掉，相邻空档因此合并，B 能比 A 更长。**要迁就的是 B 那一行**：713.6 秒是一个
正在工作的回合在无调用在飞时空过的最长时间——那是模型在一个步骤里思考，不是卡住。

所以阈值是 **720 秒**，越过两个 max 的第一个整分钟。600 秒不行（低于 A 的 max），660 秒也不行
（B 在 660 秒之上还有一条空档，脚本 `--above 660` 会把它打出来）；713.6 秒往上取整到 60 的倍数
就是 12:00。取整之后没有再添任何手感余量：对 A 的 max 留 118.4 秒，对 B 的 713.6 秒留 6.4 秒。
把语料按提交时刻（`%ct`=1793462399，`b05257a`）截断再算，两个 max 仍是 601.6 / 713.6 秒。

阈值若压到 p999（A 95.9 s、B 128.9 s）以下，大约每一千条正常空档就会误报一次。

此前的写法是 300 秒，注释与本文都写着"回合内空档最长 298.4 秒，所以 300 秒是越过全部实测值的
第一个整分钟"。复算是错的：298.4 秒恰好是单个 workspace（`--Users-zcl-remote-local1--`）自己的
max，被当成了全库的 max——脚本 `--by-workspace` 把每个 workspace 的 max 单独列出来，它是那张表
的第二位（601.6 s 之后、219.2 s 之前）。同一处路径还漏了 `~`（写成 `/.dsh/sessions/…`），字面无法复跑。

**三、两种沉默被"排除"，不是给一个更大的数字。** 调用在飞实测最长 665.6 秒（11 分钟），p99 就有
190.2 秒；协议里没有任何"调用进行到哪"的事件，所以任何数都在猜一个线路没有的事实。宿主在等人时
（§3：两分钟无人应答即按 `unavailable` 处理）沉默是那个人造成的。两者都返回
`notApplicable(.runningTool)` / `.waitingOnOperator`，理由写进日志行。

**四、规则顺序是功能本身。** 链路不 live → `.linkDown` 排第一，同一条沉默不在屏幕上说第二遍；
没有回合 → 不是问题；两种被解释的沉默；基线在飞 → 是客户端自己在等；关闭过 → 同一次沉默不再
打扰；最后才是时钟，且严格大于（`silence == 720 s` 仍在近侧，与 `livenessAction(idle:)` 同一约定）。

**五、触发之后只做三件事，客户端从不自己杀回合。** 最后一行之后出现一张卡
（[SessionDetailView](../../../../ios/App/SessionDetailView.swift) 的 `TurnSilenceLine`，位置与
[行停在半路时页面自己说](../bug-fix/2026-10-31-transcript-says-when-it-is-behind.md) 的缺口行同一个
"故事停下的地方"），两个键加一个关闭：`Interrupt` 走既有的 `SessionStore.interrupt()`，`Reconnect`
走既有的 `reconnect()`（§5 不补发，所以重连后那份基线才是"宿主说这个回合还在不在"的唯一答案），
关闭只把这一次沉默作废，下一次 delta 到来时自动失效。

**五之二、卡出现时页面要把它带进视口。** 卡画在最后一行之后，而这一页所有的 pin 都只钉到
"最后一行"：模拟器上第一版因此把卡（连同两个键）压进了输入条下面，正是这张卡要服务的那些长会话。
修法不是新开一条滚动路径，而是复用页面既有的 `revealPageEnd`——先钉最后一行、再钉卡本身，因为惰性栈
还没布出来的卡滚不到——闸门仍旧只有 `ScrollFollow.followsTail` 一条。`DSBanner` 因此多了一个可选的第二个动作
（[DesignSystem](../../../../ios/App/DesignSystem.swift)）：同一行、同一套字号与 44 pt 目标、同一个
构造器，不是一个手搓的新组件；两个动作各自带标识符，因为同一页可以有不止一张卡。卡上的动词是
**`Interrupt`** 而不是输入条那颗停止键的 `Interrupt turn`：那一颗在整个回合里都在屏幕上，两个控件
共用一个被念出来的名字，VoiceOver 分不出它们的目标。

**六、卡片按分钟老化，日志只在抬起那一刻写一行。** 每 12 秒一次 tick 重新读钟，但只有渲染出来的
"m:ss" 变了才改写 `turnStall`——一次沉默不会在 12 秒里把同一行重写十二遍；`WATCH` 日志只在
`nil → 非 nil` 的那一跳跃写，`turn silence ended after …s (reason)` 在结束时写一行。

**七、挂起不是沉默，后台不 tick。** 挂起期间进程不跑计时器，回到前台时量到的"沉默"其实是墙钟——
与 `BridgeClient` 为它自己的 idle 读数写下的同一条理由。`foregrounded()` 用
`TurnActivity.restartClock(at:)` 把锚点挪到唤醒时刻（在飞的调用保留，那是回合的事实而不是时间的
事实），`backgrounded()` 只 disarm，记录留着。

## Alternatives considered

- **保持 300 秒，把误报率如实标注**：落选。诚实标注能救注释，救不了这张卡：本机实测在 300 秒之上还有
  8 条无调用空档（A 口径，其中 2 条越过 600 秒），全部落在"模型在一个没有调用在飞的步骤里思考"这一种
  正常情形上。抬到 720 秒的代价写清楚：提示来得更晚，从五分钟的等待变成十二分钟的等待，而在那段时间里
  操作者手里仍然只有一个转圈。仍然选它，是因为 300 秒的代价不同性质——把这张卡变成背景噪声：一个见过它
  在长思考时误报的人，此后真的卡住时也会照样无视它，而这张卡的全部价值就是那一刻还有人看它。晚到的那次
  提示还有人看，早到的那次不会。
- **用回合时长报警（"这个回合开了十分钟"）**：落选。实测回合 p99 3,903.8 秒、最长 6,886.3 秒，
  长回合是正常工作。报警会落在最不该打扰的那批会话上。
- **给调用在飞一个更长的数字**：落选。实测 665.6 秒、p99 190.2 秒，且线路没有调用内的进度事件：
  慢工具与卡死的工具在这条协议上不可分辨，给它一个数就是用数字掩盖一个没有的事实。
- **把待答提问/审批也当沉默报出来**：落选。那段时间的沉默是等一个人（§3、§24），报成"模型卡住了"
  是把责任指错人。
- **直接杀掉超时的回合**：落选。客户端没有任何证据说这个回合错了；打断是要人按的，卡的职责只是
  把"多久没动"和两个可选动作摆出来。
- **放在页面顶部的横幅**：落选。本页有一条既有规则：解释性文字不钉在屏幕顶部；缺口行已经说明
  这类事实属于"故事停下的地方"。
- **复用连接看门狗的那条 tick**：落选。`StreamTickScheduling` 的 `schedule` 是**替换**语义，一条流式
  flush 与一次判定会互相取消。同一份协议、两个实例（`turnWatchTicker`），是这轮在不动协议的前提下
  唯一正确的做法。
- **用单调钟（`MonotonicClock`）**：落选。它不可注入，本仓唯一能被测试移动的钟是 `SessionStore` 的
  `now`。代价写在下面：墙钟前跳会把一段跳过的墙钟算成沉默。
- **把记录放进 PageState 跟着驻留页走**：落选。被另一页盖住的页面并没有在被看，它那段"沉默"大部分
  是它在后台的时间；切页时把记录清掉、重新从当前回合开始计时，才是诚实的读数。
- **在 `apply` 里直接判**：落选。没有 delta 时就没有调用，也就没有 tick，而"没有 delta"正是要报的
  那件事。

## Consequences

- **误报边界是实测给的，但只有一台机器的样本**：720 秒越过本机 185,493 条回合内空档的最大值
  （A 601.6 s / B 713.6 s），对 B 的余量只有 6.4 秒。下一个更慢的宿主会让这条线变成"偶尔报一次正常的长
  思考"：到那时先重跑 measure-turn-gaps (`scripts/measure-turn-gaps.mjs`, retired)，按同一取整规则再抬
  一格（60 秒），tick 一起推。
- **三处注释里的旧数字已由 77a26ea / 76c7be6 跟上，2026-11-01 复算**：本记录写下时它们还写着旧数字，
  也都在那一轮允许的改动面之外，而且只数出两处——实际是三处：`SessionStore.swift` 的 `turnWatchInterval` 头注释、
  `Automation.swift` 的 `-WhaleTurnWatchSeconds` 注释，以及 `ComposerUITests.swift` 里
  `TurnSilenceUITests` 的头注释。现在三处依次写着 "720 s is the shipped figure"、
  "The shipped figure is twelve minutes"、"The shipped figure is 720 s"，都与 `TurnWatch.silenceInterval`
  一致。数值行为不受影响：判定读的是 `SessionStore` 的 `turnWatchInterval`（`SessionStore.swift:440`，默认值
  来自 `TurnWatch.silenceInterval`），DEBUG 的 `-WhaleTurnWatchSeconds`（`Automation.swift`）经
  `seedTurnWatchIntervalForAutomation`（`SessionStore.swift:6171`）把它换掉；这两次提交改的只是注释里的字。
- **墙钟**：DST/NTP 向前跳会把跳过的墙钟算成沉默；向后跳被 `max(0, …)` 夹住不报。两种都由下一次
  delta 或下一次 tick 自愈。
- **名册的 `agentRunning` 陈旧时**，卡会挂在一场已经结束的会话上：卡可关闭、两个键无害，下一次
  `session.list` 落地（`adoptRoster` 会重跑一次判定）就收掉。
- **一个回合开着时每 12 秒醒一次**，其余时间零成本：没有回合就没有 tick，后台也没有。
- **`-WhaleTurnWatchSeconds` 只存在于 DEBUG**（[Automation](../../../../ios/App/Automation.swift)），
  用来在真机上秒级证明卡与两个键；shipped 的那个数字由单测钉住，不由设备跑证明。
- **测试**：[TurnWatchTests](../../../../ios/Tests/RemoteKitTests/TurnWatchTests.swift) 28 个用例——
  阈值两侧（719.999 s / 720 s / 720.001 s）、tick 恰好是阈值的六十分之一（12 s）、六条排除规则及其顺序、
  `TurnActivity` 的每次迁移、两句文案与 "m:ss"、以及仓库级的抬起/复位/关闭/掉线/关闭卡片。
- **界面用例没有自己的文件**：`Remote/UITests` 的文件是逐条列在 `Whale.xcodeproj` 里的，新文件不进
  目标，而重生成工程要动 `project.yml` / `pbxproj`，这两样本轮明令不准碰。所以那一个用例
  （`TurnSilenceUITests`）落在 ComposerUITests (`Remote/UITests/ComposerUITests.swift`, retired) 末尾——
  它驱动的正是这个文件自己的夹具宿主。
- **证据**：`swift test` 1588 个用例全绿（含 `TurnWatchTests` 的 28 个）。Duo 模拟器上
  `xcodebuild test -only-testing:WhaleUITests/TurnSilenceUITests` 绿过一次（27.15 s），夹具同一时刻
  打出 `INTERRUPT during turn=1` 与 `TURN 1 ends reason=aborted`——说明点下去的是卡上的键、走的是既有的
  `session.interrupt`；App 自己的日志是 `WATCH turn silence on on-stall: silence=14.5s interval=12s
  phase=writing`。加了"把卡带进视口"的修正之后再跑两次，用例都走到了"卡在、两个键在、打断已点下"
  （日志里 `Added attachment named 'turn-silence-card'` 之后紧跟 `Tap "turn-silence-interrupt"`），
  随后 runner 被顶掉（`Restarting after unexpected exit`）：同一工作树上另一个执行代理正在同一台 Duo
  上跑自己的 UI 用例（`/tmp/card3-*.xcresult`），一台模拟器只有一个前台 app。截图在
  `/tmp/whale-turn-silence4.png`（未入库：本轮改动面限额 8 个文件）。
- **真机（iPhone 17）这一条已由 2026-11-01 的真机证据补齐**：
  [device-evidence-2026-11-01.md](../../../../docs/device-evidence-2026-11-01.md) 第 2 节（A · 子卡 4）
  记着一次真机 PASS——`devicectl` 实跑打出
  `WATCH turn silence on on-stall: silence=14.6s interval=12s phase=writing`，同一夹具上的真机 UI 用例
  `TurnSilenceUITests/testALongSilenceRaisesTheCardAndItsInterruptReachesTheHost` 通过（26.941 s），
  点下去之后夹具那侧留下 `INTERRUPT during turn=1` 与 `TURN 1 ends reason=aborted`。当初缺的就是这一节：
  同一段参数在真机上的重放（`-WhaleOrigin ws://<mac>:19400 -WhaleSession session-stall -WhalePrompt
  'hold this turn' -WhaleTurnWatchSeconds 12`）。
