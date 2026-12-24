# 2026-11-01 真机证据：八张子卡里被锁屏挡下的几条

日期 2026-11-01。设备 iPhone 17 `00008150-001C225C3EBB401C`（真机，402pt），构建 HEAD `4ff538a`，Debug，
derivedData `/tmp/whale-dd-device`；一次性重装后全程同一个构建，未做任何代码改动。

这一轮七条子卡的验证全部跑在**真机**上，模拟器一条没跑：折叠形态那条 lane（iPhone Duo `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`）
本轮空着，所以本文件里没有折叠或大宽度的证据，别把它当覆盖表读。

原始材料在 `docs/evidence/2026-11-01-device-verify/`，那个目录被 [.gitignore](../.gitignore) 忽略（日志里是整段帧体，
带着会话内容，不入库）。入库的是这份压缩记录：每条给「证的是什么 / 命令 / 关键原始输出 / 截图文件名与产出方式」，
图片本身不入库，文件名与生成方式照抄在下面，谁要重拍就按那一行命令重跑。

| 项 | 子卡 | 结论 | 拿到它的通道 |
|---|---|---|---|
| A | 4 · 回合沉默看门狗 | PASS | 真机 devicectl 实跑（看卡片）+ 真机 UI 用例（真点一次 Interrupt） |
| B | 1 · 回合运行中追发 | PASS（第二次） | 真机 UI 用例 |
| C | 7 · 看板与 squad 两处跳转 | 两条都 PASS | 真机 UI 用例（看板走 DEBUG fixture，squad 真宿主） |
| D | 2 · 待答收件箱 | PASS | 真机 UI 用例 + 本地协议夹具 |
| E | 3 · 通知横幅 | 部分 | 真机 devicectl 实跑；横幅上的按钮未证 |
| F | 6 · 按会话静音 | PASS（静音这一半） | 真机 devicectl 实跑（合成到达 + 真实 `willPresent`） |
| G | 8 · 底部决策卡的两条手势与缺口行 | PASS | 真机 UI 用例（本地协议夹具，三条一起跑） |

## 1. 真机 UI 用例怎么跑（本轮实测可用）

```sh
cd Remote
xcodebuild build-for-testing -project Whale.xcodeproj -scheme Whale -sdk iphoneos \
  -destination 'platform:iOS,id=00008150-001C225C3EBB401C' -configuration Debug \
  -derivedDataPath /tmp/whale-dd-device DEVELOPMENT_TEAM=P7595YVTRB \
  CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates
```

`TEST_RUNNER_*` 在这台机器上送不进 runner，绕法是：把 `WhaleUITestOrigin` 一类的名字写进
`/tmp/whale-dd-device/Build/Products/Whale_iphoneos*.xctestrun` 里 `WhaleUITests` 的 `EnvironmentVariables`，另存一份，
再 `test-without-building`（`-xctestrun` 不能与 `-project`/`-scheme` 同用）。做法与坑的完整版在
[ui-audit-2026-10-19.md](ui-audit-2026-10-19.md) 第 7 节。

```sh
xcodebuild test-without-building -xctestrun <注入后的.xctestrun> \
  -destination 'platform:iOS,id=00008150-001C225C3EBB401C' \
  -only-testing:<target>/<case> -resultBundlePath <bundle>
```

本轮 `code 74`（runner 引导失败）一次没复现；每一条的 `-only-testing` 与结果见下面各节。

## 2. A · 子卡 4：回合沉默看门狗 —— PASS

**证的是什么**：一个回合停在 `writing` 阶段、超过阈值没有新字节时，页面自己拿出「The answer stopped / Interrupt ·
Reconnect」，并且**什么都不替你取消**；真的点一次 Interrupt，取消确实到了宿主。

**命令**

```sh
# 宿主：回合被按住 15 分钟，只流两行 —— 静默是造出来的，不是等出来的
PORT=19400 SESSION=session-stall STREAM_LINES=2 HOLD_MS=900000 node scripts/fixtures/follow-up-bridge.mjs

# 实跑（看卡片）
xcrun devicectl device process launch --console --device 00008150-001C225C3EBB401C dev.dsh.Whale -- \
  -WhaleOrigin ws://192.168.31.185:19400 -WhaleSession session-stall -WhalePrompt 'hold this turn' \
  -WhaleTurnWatchSeconds 12 -WhaleSignedIn 1

# 真点一次 Interrupt（同一夹具）
# -only-testing:WhaleUITests/TurnSilenceUITests/testALongSilenceRaisesTheCardAndItsInterruptReachesTheHost
```

**关键原始输出**

```
# A-card4-app-console.log:123
[2026-10-31T23:50:27.778Z] t=+21.187s WATCH turn silence on on-stall: silence=14.6s interval=12s phase=writing; the page offers interrupt or reconnect, nothing is cancelled here

# A-card4-fixture.log（同一份 stdout 记了两次连接：先 devicectl，后 UI 用例）
PROMPT #1 "hold this turn" turn=none -> accepted
TURN 1 starts; holding it open for 900000 ms
INTERRUPT during turn=1
TURN 1 ends reason=aborted

# A-card4-uitest-xcodebuild.log:100 / :120
Test Case '-[WhaleUITests.TurnSilenceUITests testALongSilenceRaisesTheCardAndItsInterruptReachesTheHost]' passed (26.941 seconds).
** TEST EXECUTE SUCCEEDED **

# A-card4-uitest-manifest.json（附件导出清单，两条）
"testIdentifier" : "TurnSilenceUITests/testALongSilenceRaisesTheCardAndItsInterruptReachesTheHost()"
"suggestedHumanReadableName" : "turn-silence-card_0_2F88A8FD-1BDC-49F6-BC64-EF3FB4049057.png"
"suggestedHumanReadableName" : "turn-silence-after-interrupt_0_F7506379-A2EA-42CC-AA54-A5D0403051D0.png"
```

**截图**

| 文件 | 拍到什么 | 怎么产出 |
|---|---|---|
| `A-card4-turn-silence-card.png` | The answer stopped / Nothing has arrived for 0:19 / Interrupt · Reconnect / 关闭 × | `xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C --destination A-card4-turn-silence-card.png` |
| `A-card4-uitest-card.png` | 用例自己拍的那张卡片 | UI 用例里的 `shot()`，从 `-resultBundlePath` 导出附件后按本目录命名（清单见 `A-card4-uitest-manifest.json`） |
| `A-card4-uitest-after-interrupt.png` | 点完之后：顶部 running 芯片与停止键同时消失 | 同上 |

## 3. B · 子卡 1：回合运行中追发 —— PASS（第二次）

**证的是什么**：回合还在跑的时候键入并发送，第二条 prompt 被宿主接受、排在回合后面，不是把回合打断；发送键与停止键
同一帧共存，等待行出现在屏幕上。

**命令**

```sh
PORT=19400 SESSION=session-follow-up HOLD_MS=900000 node scripts/fixtures/follow-up-bridge.mjs
# -only-testing:WhaleUITests/ComposerGestureUITests/testSendTapDuringARunningTurnQueuesTheFollowUp
```

**关键原始输出**

```
# 第一次：失败。B-card1-uitest-attempt1-failed.log:51 / :53
/Users/zcl/code/iphone_remote_use_dsh/Remote/UITests/ComposerUITests.swift:1567: error: -[WhaleUITests.ComposerGestureUITests testSendTapDuringARunningTurnQueuesTheFollowUp] : XCTAssertTrue failed - the send key was disabled with a draft in the field
Test Case '-[WhaleUITests.ComposerGestureUITests testSendTapDuringARunningTurnQueuesTheFollowUp]' failed (8.507 seconds).

# 第二次：通过。B-card1-uitest-xcodebuild.log:79 / :96 / :98
MEASURE follow-up: send=(338.0, 788.6666666666666, 36.0, 48.0) stop=(300.0, 788.6666666666666, 36.0, 48.0) window=(0.0, 0.0, 402.0, 874.0)
MEASURE follow-up: waiting row on screen, stop still present=true
Test Case '-[WhaleUITests.ComposerGestureUITests testSendTapDuringARunningTurnQueuesTheFollowUp]' passed (18.395 seconds).

# 宿主侧：第二条 prompt 到的时候，回合还在跑。B-card1-fixture.log
PROMPT #1 "hold the turn open" turn=none -> accepted
TURN 1 starts; holding it open for 900000 ms
PROMPT #2 "and one more thing" turn=running(1) -> accepted
```

第一次失败时 App 日志 `B-card1-app-log-attempt1.txt` 里**没有** `session.prompt`；两次的差别是发送键的可用性，不是宿主。

**截图**：`B-card1-01-turn-running.png`、`B-card1-02-draft-mid-turn.png`、`B-card1-03-queued-behind-turn.png`，
都是用例里 `shot("ComposerGestureUITests-follow-up-0N-…")` 的附件，从 result bundle 导出后按本目录命名。

## 4. C · 子卡 7：两处跳转 —— 两条都 PASS（分两轮）

**证的是什么**：看板上一条执行记录点开落到它那个会话；squad 列表里一条运行记录点开落到 Lead 那一页。

**命令与关键原始输出**

```
# 看板：DEBUG fixture 供卡与执行记录，不需要宿主（用例自己加 -WhaleBoardFixture tasks）
Test Case '-[WhaleUITests.LedgerSessionLinkUITests testTheBoardExecutionRowOpensItsSession]' passed (24.979 seconds).
** TEST EXECUTE SUCCEEDED **

# squad：真宿主 wss://8957f5eb13560cdc.dsh-market.com，WhaleUITestSquad=四季如歌
Test Case '-[WhaleUITests.LedgerSessionLinkUITests testTheSquadRunRowOpensItsSession]' passed (17.318 seconds).
** TEST EXECUTE SUCCEEDED **

# 第一轮没给 WhaleUITestSquad 时的原文（C-card7-uitest-xcodebuild.log:97）
.../Remote/UITests/LedgerSessionLinkUITests.swift:126: -[WhaleUITests.LedgerSessionLinkUITests testTheSquadRunRowOpensItsSession] : Test skipped - WhaleUITestSquad is not set: pass a word from the squad's name so this case can find its row. Nothing about the squad half was proven by this run.
```

第一轮的 skip 是这一轮唯一一次「用例通过但什么也没证」的记录，所以两半分开跑、分开算。

**截图**：`C-card7-01-board-row.png`、`C-card7-02-board-after-tap.png`、`C-card7-03-board-session.png`、
`C-card7-04-squad-row.png`、`C-card7-05-squad-session.png`（用例里 `shot("LedgerSession-0N-…")` 的附件，导出后命名）。

## 5. D · 子卡 2：待答收件箱 —— PASS

**证的是什么**：名册顶部那条 band 把「几条在等你、几条在跑」数对，点它落到它点名的那个会话；一条审批请求真的落到
发问的那张卡上，卡上写的还是宿主自己的话。

**命令**

```sh
# 跑前先卸载再装新构建，清掉账本里的 pending_card
xcrun devicectl device uninstall app --device 00008150-001C225C3EBB401C dev.dsh.Whale

# 夹具：本轮临时那份只在 listen 上动过手（127.0.0.1 -> 0.0.0.0），仓库版就是现在的
# scripts/fixtures/roster-inbox-bridge.mjs
PORT=19425 node scripts/fixtures/roster-inbox-bridge.mjs

# -only-testing:WhaleUITests/RosterGroupingUITests/testTheWaitingBandCountsAndLandsOnTheCardItNames
# -only-testing:WhaleUITests/RosterGroupingUITests/testAnApprovalRowLandsOnTheCardThatAsks
```

**关键原始输出**

```
# D-card2-fixture.log（夹具自己的账）
roster-inbox-fixture listening on 127.0.0.1:19425 token=<fixture token>
SOCKET open /ios/v1
REQ hello
REQ session.list
EVENT question.request session-waiting bridge:inbox-1
EVENT question.request session-waiting bridge:inbox-2
EVENT approval.request session-approval approval-1

# D-card2-app-log-waiting-band.txt:127 / :134 / :150
[2026-11-01T00:01:24.268Z] t=+62.761s LINK hello ok server=roster-inbox-fixture minor=0 auth=paired resume=snapshot capabilities=approvals.v1,jobs.v1,questions.v1,session.fork.v1,session.stream.v1 dial=125ms hello=9ms
[2026-11-01T00:01:24.333Z] t=+62.826s RECV bytes=233 ev seq=1 m=question.request [seq-open] frame={"t":"ev","seq":1,"m":"question.request","p":{"sessionId":"session-waiting","callId":"bridge:inbox-1","state":"open",...
[2026-11-01T00:01:24.396Z] t=+62.889s EVENT approval.request id=approval-1 tool=bash 1 waiting across every session

# D-card2-uitest-xcodebuild.log:235 / :302 / :322
Test Case '-[WhaleUITests.RosterGroupingUITests testAnApprovalRowLandsOnTheCardThatAsks]' passed (70.904 seconds).
Test Case '-[WhaleUITests.RosterGroupingUITests testTheWaitingBandCountsAndLandsOnTheCardItNames]' passed (10.975 seconds).
** TEST EXECUTE SUCCEEDED **
```

那份临时夹具的启动行把地址写死成 `127.0.0.1`（实际 listen 在 `0.0.0.0`），所以上面这行与本轮真实监听地址不一致；
仓库版改成打印真的 `HOST`，见 [roster-inbox-bridge.mjs](../scripts/fixtures/roster-inbox-bridge.mjs)。

**截图**：5 个文件名，**4 张不同画面**——`D-card2-02-list.png` 与 `D-card2-04-approvals.png` 是同一张
（md5 都是 `9f198bcaa89efdd078e65defc08594de`，各 177229 字节）。四张是：

| 文件 | 画面 |
|---|---|
| `D-card2-01-band.png` | 名册顶部那条 band：2 waiting on you / 1 running |
| `D-card2-02-list.png` = `D-card2-04-approvals.png` | 「Waiting on you」**整张**：Questions 两行 + Approvals 一行 |
| `D-card2-03-question-card.png` | 问题卡（Waiting on you 2 of 2） |
| `D-card2-05-approval-card.png` | 审批卡（Allow once） |

`04-approvals` 这个名字名不副实：它没把 approvals 单独裁出来，拍的是整张收件箱，与 `02-list` 逐字节相同——同一刻
连着存了两个名字，不是两张证据。全部是用例里 `shot("RosterInbox-0N-…")` 的附件，导出后命名。

## 6. E · 子卡 3：通知横幅 —— 横幅拿到，按钮要手指

**证的是什么**（只证到这一半）：审批分类挂上了（注册 1 个分类），合成推送按 3 秒定时发出，App 在前台时横幅落在页面顶部。
**没证**：横幅上的决定按钮没被按过——`approval.resolve` / `question.answer` 这一轮一次也没发出去（证据目录里 grep
不到这两种帧），所以通知里做决定这条路径仍然是空的。

**命令**

```sh
xcrun devicectl device process launch --terminate-existing --console --device 00008150-001C225C3EBB401C dev.dsh.Whale -- \
  -WhaleOrigin ws://192.168.31.185:19425 -WhaleSyntheticPush approval -WhaleSyntheticSession session-approval \
  -WhaleSyntheticCategory dev.dsh.Whale.category.approval -WhaleSignedIn 1
```

`--terminate-existing` 是必须的：App 已经在跑时新参数不生效，这一坑本轮踩过一次（`E-card3-app-log.txt` 之前
08:02:34 那个进程就是没带参数起来的）。分类 id 在 `Remote/Sources/RemoteKit/NotificationDecisions.swift:193`。

**关键原始输出**

```
# E-card3-app-log.txt:6 / :7
[2026-11-01T00:06:00.789Z] t=+0.090s PUSH notification categories registered: 1 (0 question card(s) with option buttons)
[2026-11-01T00:06:00.796Z] t=+0.096s PUSH synthetic push scheduled in 3s: st=approval, s=session-approval

# E-card3-console.log:3
[2026-11-01T00:06:00.708Z] t=+0.008s APP Whale up, setting=ws://192.168.31.185:19425 relay=ws://192.168.31.185:19425, no lan address, last live on wss://8957f5eb13560cdc.dsh-market.com
```

日志里**没有** "synthetic push has no category" 那行——分类确实挂上了；横幅的按钮要下拉/长按展开才出现，命令行做不到。

这一轮 E 连的是 19425 上的 roster 夹具（`hello ok server=roster-inbox-fixture`），不是 `decision-bridge.mjs`；
后者是为「按钮按下之后」准备的那一半宿主，见下一节。

**截图**：`E-card3-01-banner.png`（横幅 "Synthetic push / st=approval"）、`E-card3-02-banner-next.png`，
产出方式 `xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C --destination <名>.png`。

## 7. F · 子卡 6：按会话静音 —— PASS（静音这一半）

**证的是什么**：同一条合成到达（`st=turn-end`）落屏那一刻前台是**别的 App**，未静音那一遍被 `willPresent` 按策略判成
呈现、横幅真的落在屏幕上；同一分钟、同一套参数、把会话换成已静音，判定给出 `mutedSession`，横幅在**落地前**就被挡下。
静音自己写在 app group 的偏好记录里，所以种下的那条在重启之后仍然成立：这一遍没有种子命令，只有到达。

**没证**：分级（`Only questions and approvals`）与免打扰窗口这一轮没有真机证据，只有离线用例；APNs 的真实投递依旧没证
（本仓没有 `.p8`，与 E 同一条限制）。

**命令**

```sh
# 未静音：3 秒后到达一条合成推送
xcrun devicectl device process launch --terminate-existing --console --device 00008150-001C225C3EBB401C dev.dsh.Whale -- \
  -WhaleOrigin ws://192.168.31.185:19425 -WhaleSyntheticPush turn-end -WhaleSyntheticSession card6-unmuted

# 已静音：同一条到达，同一个 id 既是到达的会话，也是种下的那条静音
xcrun devicectl device process launch --terminate-existing --console --device 00008150-001C225C3EBB401C dev.dsh.Whale -- \
  -WhaleOrigin ws://192.168.31.185:19425 -WhaleSyntheticPush turn-end -WhaleSyntheticSession card6-demo \
  -WhaleMuteSession card6-demo

# 重启之后：只发到达，不发种子——静音从磁盘读回来
xcrun devicectl device process launch --terminate-existing --console --device 00008150-001C225C3EBB401C dev.dsh.Whale -- \
  -WhaleOrigin ws://192.168.31.185:19425 -WhaleSyntheticPush turn-end -WhaleSyntheticSession card6-demo

# 第 4 秒取图：到达在 +3s，+4s 是它在屏上或不在屏上的那一刻
xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C --destination /tmp/card6-runA2-4s.png
xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C --destination /tmp/card6-runC-4s.png
```

三个钩子都只在 DEBUG 里、且要命令行点名才生效，走的仍是同一条真实路径（本地通知与远程通知在 `willPresent` 上是同一个
回调）：`-WhaleSyntheticPush <st>` / `-WhaleSyntheticSession <id>` 与 `-WhaleMuteSession <id>`，见
[PushRegistrar.swift](../ios/App/PushRegistrar.swift) 679–691 与 749–771。`--terminate-existing` 与 E 一样是必须的：
App 已经在跑时新参数不生效。

**关键原始输出**

```
# 未静音（card6-runA2）：种下，然后真的呈现
t=+0.057s PUSH synthetic push scheduled in 3s: st=turn-end, s=card6-unmuted
t=+3.091s PUSH notification presented (s=card6-unmuted, st=turn-end); no state read out of it
# 已静音（card6-runC）：先种静音，再到达
t=+0.051s PUSH synthetic mute seeded for card6-demo; 1 session(s) muted
t=+3.103s PUSH notification held back before it landed (s=card6-demo, st=turn-end): mutedSession
# 重启之后再到达一次：这一遍没有任何种子命令，静音来自磁盘
t=+3.206s PUSH notification held back before it landed (s=card6-demo, st=turn-end): mutedSession
```

`presented` 与 `held back … : mutedSession` 这两句措辞就是 `PushRegistrar` 里那三个 `note(...)` 的原文：
`willPresent` 里算完 `NotificationPolicy.verdict` 才落一行。所以"挡在落地前"不是叙述，是日志里长出来的。

**截图**（两张都**不在仓库里**）

| 文件 | md5 | 画面 |
|---|---|---|
| `/tmp/card6-runA2-4s.png` | `8ea282697855a14c836a170e78138bf8` | 未静音：前台是抖音，顶部横幅 "Synthetic push / st=turn-end" 在屏，时间 23:23 |
| `/tmp/card6-runC-4s.png` | `d602e1f01718b2c8e49573d1915dcc86` | 已静音：同一分钟 23:23、同一套参数、同一屏，没有横幅 |

两张原文件写在 `/tmp`，md5 是成文时从本机那两份算的；**不入库**——`docs/evidence/` 被 [.gitignore](../.gitignore) 第 2 行
整目录忽略（日志与整帧截图带着会话内容，见本文件开头），所以这一节只留文件名、md5 与上面那四条重拍命令。`/tmp` 一清理
就得按那几条命令重拍，仓库里不会有副本。

## 8. G · 子卡 8：底部决策卡的两条手势与缺口行 —— PASS

**证的是什么**：审批卡改成底边 sheet 之后的两条手势，各一次真机运行。第一次把 sheet 往下划走，正文底边出现那条 strip
（"An approval is waiting" + "Open"），卡片本身没有收起——审批不能收起（「沉默不是同意」），划走记下的只是它已经有过那一次自动弹出。
第二次点 strip 上的 Open，**同一张卡**带着同一句 summary 与两个决定重新升起，strip 同时消失：行是控件这件事，只有落指那一刻才算证。
第三条是子卡 8 的另一半：宿主答完一行就断线、之后拒绝重读，正文末尾的缺口行（"The rest of this session did not arrive" /
"The rows stop where the last answer landed. Ask again to see what came after them." / "Try again"）在真机上被拍到。

**没证**：提问卡的同两条。用例头注释里记着那次失败运行：提问 sheet 划走后不留 strip（层级里 sheet 没了、也没有 strip），
`whale://answer` 点名重开这一轮也没跑——两条都要等页面被重新看过，不是等一条更巧的手势。窄屏（375pt 一类）照旧没有证据，真机是 402pt。

**命令**

```sh
# 先 build-for-testing 一次（在 Remote/ 下）：用例是新加的，必须重编，derivedData 也换了
/Applications/Xcode.app/Contents/Developer/usr/bin/xcodebuild build-for-testing -project Whale.xcodeproj -scheme Whale -sdk iphoneos -destination platform=iOS,id=00008150-001C225C3EBB401C -configuration Debug -derivedDataPath /tmp/whale-dd-sheets DEVELOPMENT_TEAM=P7595YVTRB CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates

# 夹具：三个页面按会话名分（session-sheet-approval / session-sheet-question / session-gap），监听 0.0.0.0:19450
PORT=19450 node scripts/fixtures/waiting-sheet-bridge.mjs

# 真机跑三条。下面这行是 run-final.log 里那次调用的原文（行首四个空格是日志的缩进，这里去掉；日志里它也没有续行）
/Applications/Xcode.app/Contents/Developer/usr/bin/xcodebuild test-without-building -xctestrun /tmp/whale-dd-sheets/Build/Products/whale-ui-19450.xctestrun -destination platform=iOS,id=00008150-001C225C3EBB401C "-only-testing:WhaleUITests/WaitingCardSheetUITests" -resultBundlePath /tmp/whale-sheets/final.xcresult
```

`-only-testing` 点在类上，三条一起跑，定义在 [ComposerUITests.swift]（`Remote/UITests/ComposerUITests.swift`，已退役） 末尾的
`WaitingCardSheetUITests`。`whale-ui-19450.xctestrun` 是同一份 `Whale_iphoneos27.1-arm64.xctestrun` 的副本，只往
`WhaleUITests` 的 `EnvironmentVariables` 里塞了一项 `"WhaleUITestOrigin": "ws://192.168.31.185:19450"`（§1 那条绕法）。
夹具那头的启动行是 `waiting-sheet-fixture listening on 0.0.0.0:19450 … announce=3000ms drop=true`（token 值省略）。
这一轮起的是 `/tmp/whale-sheets/fixture.mjs`——那时它还没进仓；仓里现在这份（`afed480`）就是它整理后的样子：三个页面的名字、
帧与「断线后拒重读」那一对没变，差别在注释、模板字符串、一个没人读的 `label` 字段，与改成可配置的 `HOST`（默认仍是 `0.0.0.0`，
与上面那行监听地址一致）。重拍用仓里这份。

**关键原始输出**（`/tmp/whale-sheets/run-final.log`，逐字）

```
Test Case '-[WhaleUITests.WaitingCardSheetUITests testTheApprovalSheetIsPushedAwayAndLeavesTheStrip]' passed (43.556 seconds).
Test Case '-[WhaleUITests.WaitingCardSheetUITests testTheStripOpenPutsTheSheetBack]' passed (41.602 seconds).
Test Case '-[WhaleUITests.WaitingCardSheetUITests testTheTranscriptSaysWhereTheRowsStopped]' passed (5.131 seconds).
```

```
Test Suite 'WaitingCardSheetUITests' passed at 2026-11-01 10:11:40.347.
	 Executed 3 tests, with 0 failures (0 unexpected) in 90.289 (90.290) seconds
** TEST EXECUTE SUCCEEDED **
```

**读数**：前两条的时长里各有一整个 30 秒窗口是空的。`waiting-strip-open` 两次都在 `Waiting 30.0s for "waiting-strip-open" Button
to exist`（起于 `t = 10.26s` 与 `t = 5.21s`）走完之后仍不存在，随后是 `Collecting debug information to assist test failure triage`
与一次 `Tap Target Application`——那是这套用例 `wait()` 的兜底 `app.tap()`——再一个 5 秒窗口里它才出现（`t = 42.20s` / `t = 37.14s`）。
所以这一节能说的是：划走之后 strip 会来，且它一出现就点名还在等的那张卡；不能说的是那一下兜底与它无关。日志只给顺序，不给因果。

**截图**（五张都**不在仓库里**）

| 文件 | md5 | 画面与它证的事 |
|---|---|---|
| `waiting-sheet-01-approval-sheet.png` | `4ee0215622cc195a89a83a3f323d7fb3` | 10:10，Storefront 那页的底边 sheet 升起（背景压暗）：Approval / `bash` / "Run the migration against the staging database" / Allow once · Reject；正文里一条 strip 都没有——sheet 开着时不画它 |
| `waiting-sheet-02-strip-after-the-push.png` | `68879378456ab919f90f67d012d27b3d` | 10:10，同一页：sheet 已不在，正文最后一行下面是一行 "An approval is waiting" + "Open"，再下面才是输入条 |
| `waiting-sheet-03-strip-before-the-tap.png` | `dffc2851d9ff7d591e14ac0b786599ab` | 10:11，第二条用例落指之前：画面与上一张一样（状态栏那一分钟是它属于另一次运行的证据） |
| `waiting-sheet-04-sheet-after-the-tap.png` | `d12fc1e3af5859dc3c127413b4a15ee5` | 10:11，点完之后：同一张卡重新升起，同一句 summary、Allow once 与 Reject 都在，strip 消失 |
| `waiting-sheet-07-transcript-gap.png` | `980ca0c306caa378c796763e8a6913a8` | 10:11，Release train 那页：正文四行之后是缺口行 "The rest of this session did not arrive" / "The rows stop where the last answer landed. Ask again to see what came after them." / "Try again"；顶上还有一条 "This session's history isn't available"——同一次拒绝重读的另一面 |

五个文件名就是用例里 `shot()` 的名字：01/02 出自第一条，03/04 出自第二条，07 出自第三条。这一轮没有 `04a`/`04b`——那两个只在
「strip 赖着不走」与「strip 走了 sheet 没回来」两条失败分支上才拍；也没有 05/06，用例里本来就没有这两个号。

缺口行的来路在夹具那份 stdout 里（`/tmp/whale-sheets/fixture.log` 的最后一条连接是 `session-gap`，与三条用例的先后一致）：

```
SNAPSHOT #1 session-gap
SNAPSHOT #2 session-gap
REQ session.snapshot -> snapshot-unavailable
DROP the socket: the page has rows to keep
```

答一行、读第二次被拒，是这条行的成因；最后那行 `DROP` 按 `DROP_AFTER_MS`（默认 25000）在用例收尾之后才落，所以它在文件末尾而不在用例期间。

**这条证据原产于 `/tmp`，仓库里此前没有**。原件都在 `/tmp/whale-sheets/`：`run-final.log`（xcodebuild 的 stdout）、
`final.xcresult`（result bundle）、`evidence-final/`（五个附件导出后按用例的名字命名），加 `fixture.log`（夹具那份 stdout）。
`a1a0cfe` 只带了 `Remote/UITests/ComposerUITests.swift` 一个文件（`git show --stat a1a0cfe`），本仓 `docs/` 下此前既没有
这一轮的 result bundle，也没有它的日志（`docs/evidence/` 里没有一份提到 `waiting-sheet`）。这一节是**补录**：把三条 `passed` 行、那一条 `** TEST EXECUTE SUCCEEDED **`、命令与截图清单从 `/tmp`
搬进库里；原件的字节没有搬，见下。

**截图与日志本体不入库**：`docs/evidence/` 被 [.gitignore](../.gitignore) 第 2 行整目录忽略，新放进去的文件不会被 `git add` 收录
（忽略只作用于未跟踪的文件——`git ls-files docs/evidence` 现在仍列着 116 条已跟踪的旧文件）。所以这一节留的是文件名、md5 与重拍办法。

**重拍**：同一条 `test-without-building`（把 `-resultBundlePath` 换个位置）会把五个附件重新塞进 result bundle，导出：

```sh
xcrun xcresulttool export attachments --path <result bundle> --output-path <目录>
```

导出目录里另有一份 `manifest.json`，每条附件的 `suggestedHumanReadableName` 就是用例里 `shot()` 的名字
（这一轮导出到 `/tmp/whale-sheets/att-final`，形如 `waiting-sheet-01-approval-sheet_0_….png`），按上表对号改名即可。

## 9. 四份夹具：谁服务哪条用例

| 文件 | 服务哪条用例 | 起法 | 答应的方法 |
|---|---|---|---|
| [follow-up-bridge.mjs](../scripts/fixtures/follow-up-bridge.mjs) | 子卡 1（追发）、子卡 4（沉默看门狗） | `PORT=19400 ... node scripts/fixtures/follow-up-bridge.mjs` | `hello` `pair.begin` `pair.finish` `session.list` `session.titles` `session.snapshot` `session.history` `session.prompt` `session.interrupt` |
| [roster-inbox-bridge.mjs](../scripts/fixtures/roster-inbox-bridge.mjs) | `RosterGroupingUITests` 两条（band 计数、审批落到卡上） | `PORT=19425 ... node scripts/fixtures/roster-inbox-bridge.mjs` | `hello` `pair.begin` `pair.finish` `session.list` `session.titles` `session.snapshot` `session.history` `jobs.list`，并在 `session.list` 之后发两帧 `question.request` 与一帧 `approval.request` |
| [decision-bridge.mjs](../scripts/fixtures/decision-bridge.mjs) | 子卡 3 的决定路径（`approval.resolve` / `question.answer` 落宿主日志） | `PORT=19410 ... node scripts/fixtures/decision-bridge.mjs` | `hello` `pair.begin` `pair.finish` `session.list` `session.titles` `session.snapshot` `session.history` `question.list` `approval.resolve` `question.answer` `session.interrupt`，并在 `hello` 之后重放一帧 `question.request` 与一帧 `approval.request` |
| [waiting-sheet-bridge.mjs](../scripts/fixtures/waiting-sheet-bridge.mjs) | 子卡 8 的两条手势与缺口行（`WaitingCardSheetUITests` 三条） | `PORT=19450 ... node scripts/fixtures/waiting-sheet-bridge.mjs` | `hello` `pair.begin` `pair.finish` `session.list` `session.titles` `session.snapshot` `session.history` `jobs.list`，并在 `session.list` 之后发两帧 `question.request` 与一帧 `approval.request`；`session-gap` 的第二次 `session.snapshot` 回 `snapshot-unavailable` |

四份都是同一种东西：手写的 RFC 6455 服务端，零依赖，`node >= 22`；不服务的方法一律回协议自己的 `unsupported`，
所以页面画出来的是「老宿主的芯片」，不会假装自己会什么。监听地址取 `HOST`（默认 `0.0.0.0`），端口取 `PORT`（各有默认值），
真机用局域网地址拨，模拟器用本机地址拨——文件里没有写死的回环地址。

`roster-inbox-bridge.mjs` 服务的是这三条形状 + 两帧到达事件：

```
session-running   agentRunning: true          -> "1 running"
session-waiting   question.request × 2        -> 收件箱两行，同一个会话
session-approval  approval.request × 1        -> approvals 分类一行
session-idle      什么都不发                   -> 普通一行
```

## 10. 没做到的

- **E 的横幅按钮**：需要一根手指下拉展开（或锁屏/通知中心里展开）。`approval.resolve` / `question.answer` 因此没有真机证据，
  只有 `decision-bridge.mjs` 这个等着的宿主。
- **A 的两次运行**：WATCH 行来自 devicectl 实跑，Interrupt 来自 UI 用例实点；点按那一次 App 容器里的日志随 08:00 的
  uninstall 一起没了，留下的是 xcodebuild 日志与夹具 stdout。
- **模拟器 / 折叠形态**：本轮零证据。真机是 402pt，做不出 375pt 一类窄屏证据（见 [AGENTS.md](../AGENTS.md) 的调试 lane 段），
  折叠宽度得另开 Duo 那一轮。
- **C 的第一轮**：只证了 skip 的原文，没证 squad 跳转；squad 那半是第二次带 `WhaleUITestSquad` 才通过的。

## 11. 复跑一份证据要准备什么

1. 夹具：`node scripts/fixtures/<fixture>.mjs`，端口与 `SESSION` 按上表给；宿主起完，日志直接重定向到文件——
   那份 stdout 就是「宿主看到了什么」的原始证据。
2. 构建：`build-for-testing` 一次，之后只用 `test-without-building` + 注入过的 xctestrun（§1）。
3. 截图：UI 用例里 `shot()` 的附件从 result bundle 导出；devicectl 实跑用 `device capture screenshot`。
4. 归档：命名照本文件的 `<子卡>-<序号>-<内容>.png` 与 `<子卡>-<内容>.log`，落在 `docs/evidence/<日期>-device-verify/`。

## 12. 这份记录自己的门禁

2026-11-01 在本工作区跑的三条门禁，原文照贴（单测与记录条数会随同一棵树里其他会话的提交变动，这里是我这一次运行的行）：

```
$ make structure
ok    Agent Notes：已扫描 212 条记录（逐条判定见上方 FAIL 行）
ok    手写文档相对链接 950 条，全部指向真实路径
结构校验通过

$ make alignment
bash scripts/check-alignment.sh
ok    对齐守卫：没有缺光学出口的第一基线块

$ cd Remote && xcrun swift test --scratch-path /tmp/whale-scratch-doc
✔ Test run with 1645 tests in 210 suites passed after 0.738 seconds.
```

- 上面那组数字是那次运行的原文。补进 F 节这一轮之后重跑，`make structure` 报的是 215 条记录、961 条相对链接，
  同样通过；单测仍是 1645 条（`--scratch-path /tmp/whale-scratch-card6`）。
- 两份夹具 `node --check` 都通过；另外各起过一次（`PORT=19499` / `PORT=19498`）：启动行打印
  `roster-inbox-fixture listening on 0.0.0.0:19499` / `decision-fixture listening on 0.0.0.0:19498`，
  `lsof -nP -iTCP:19499 -iTCP:19498 -sTCP:LISTEN` 看到 `TCP *:19499 (LISTEN)` 与 `TCP *:19498 (LISTEN)`。
- `make structure` 第一次**没有**通过：`docs/protocol-v1.md` 指向的
  `.agents/notes/implemented/architecture/2026-11-01-approval-banner-names-a-category.md` 当时还没落盘（同一棵树里另一个会话
  的在改文件）。那条记录落盘后重跑通过；本文件没有改过 `docs/protocol-v1.md`，也没有碰任何 Swift 代码。
- 补进 G 节这一轮之后重跑（2026-11-01 10:44）：`make structure` 报 216 条记录、973 条相对链接，通过——比上一条多出的三条
  链接是 G 节指向的 `ComposerUITests.swift`、`waiting-sheet-bridge.mjs` 与 `.gitignore`。这一轮只改本文件，Swift 代码、
  夹具与 `docs/evidence/` 一个字节没动。
