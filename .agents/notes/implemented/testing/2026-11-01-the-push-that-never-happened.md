# Agent Note: 那次没有发生的划走

Status: implemented

## Problem

2026-11-01 的真机证据（[device-evidence-2026-11-01](../../../../docs/device-evidence-2026-11-01.md) §8）里留着两条读起来像产品缺陷的时间线。
`WaitingCardSheetUITests` 的两条用例把审批 sheet 往下划，然后等正文里那条 `waiting-strip-open`：

- `testTheApprovalSheetIsPushedAwayAndLeavesTheStrip`：`t=10.26s` 起等，30 秒窗口走完仍不存在（`t=40.33s`），
  用例兜底的一次 `app.tap()` 之后 `t=42.20s` 才出现。
- `testTheStripOpenPutsTheSheetBack`：`t=5.21s` 起等，`t=35.29s` 仍不存在，兜底 tap 后 `t=37.14s` 出现。

两条都是「等满一个窗口 → 一下兜底触摸 → 约两秒后出现」，唯一的读法是：sheet 退场后 strip 不进入视图树，
要额外一次触摸才重绘——产品上就是「把审批卡划走，屏幕上什么都没有，直到他再点一下」。

## Decision

**这不是产品的缺陷：那两次划走根本没有发生。**

真机（iPhone 17，402×874）上用探针把「推送之后、不做任何触摸」这段时间每 0.25 秒拍一遍，量到三件事。
下面三组数与后面那张对比表里的 **217 / 46 / 216** 都是 `a486423` **之前**的几何（`DSSheetScaffold` 的大标题头，
sheet 217.0 pt）；改后那张 sheet 是 232.4 pt、卡画在 695.1…810.3，见
[审批 sheet 只留一行头](../bug-fix/2026-11-01-approval-sheet-heads-one-row.md)。本文是冻结记录，这些数字不随改后几何更新。

1. **划卡片划不走。**`pushTheSheetDown(from: app.staticTexts[…summary])` 落指在卡片正文上（层级里那一行是
   `{{34.9, 816.4}, {281.3, 15.0}}`，中心 y≈824），终点是屏幕底边（`0.995 × 874 = 869.6`），行程只有 **46 pt**；
   审批 sheet 自己只有 **217 pt** 高（`Other, identifier: 'approval-sheet', {{8.0, 649.0}, {386.0, 217.0}}`）。
   46/217 不到五分之一，平台读成「拉一下又弹回去」：探针里 6 秒内 `sheetUp` 全程为真；
   换成快甩（`withVelocity: .fast`）并在落点按住 0.5 秒，同样不关。
2. **真正关掉它的是用例的兜底 tap。**`wait()` 的兜底 `app.tap()` 打在 app 中心（201, 437），远在 sheet 之上，
   落点正是 sheet 的背板 `PopoverDismissRegion`——那是平台自己的「点外部关闭」。
3. **sheet 真走了之后，strip 立刻就在。**同一个探针改成从 sheet 自己的头部（抓手，y≈657，行程 216 pt）
   一划到底、**不动屏幕**：第一次采样 `t=0.09s` 就是 `sheetUp=false strip=true`。

30 秒窗口空着的原因是「sheet 还在」，不是「strip 要等一次事件」：`waitingStrip` 的绘制条件
`waitingSheet == nil` 一直为假，`.sheet(item: $waitingSheet, …)` 的绑定也没有被写回 nil——因为划走没有成功。
[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的退场路径本来就是对的，本轮没有动它一行。

修的是用例，两处（ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired) 末尾的 `WaitingCardSheetUITests`）：

- 推送改成从「sheet 自己头部的 2% 处」起手：`sheet.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.02))`，
  终点照旧是屏幕底边，并按住 0.2 秒让平台确认。两张 sheet 都因此拿到「整整一张 sheet」的行程
  （审批 216 pt；提问半屏更长），落指也不在任何控件上。
- 两处等待都不再借 `wait()` 的兜底 tap：第一条先等 sheet 消失、再等 strip（`waitForExistence(timeout: 5)`），
  第二条直接 `waitForExistence(timeout: 20)`。用例此后只能因为「推送真的把 sheet 推走、strip 真的来了」变绿。

同一条 `test-without-building`、同一份夹具上的前后对比：

| | 改前 | 改后 |
|---|---|---|
| 推送 | `t=8.94s` 拖 46 pt，sheet 不动 | `t=7.32s` 拖 216 pt |
| sheet 消失（用例首次确认） | 从未，直到兜底 tap 之后 | `t=10.08s` |
| 兜底 tap | `t=40.47s`（`Tap Target Application`） | 0 次 |
| strip | `t=42.20s` | `t=11.17s` |
| 用例时长 | 43.556 s | 11.403 s |

三条用例全绿（`11.403 / 11.456 / 5.212` 秒），整轮日志里 `Tap Target Application` 出现 0 次。这三个精确数取自
那次跑的控制台输出，**原件没有归档**，仓库里查不到出处；同一组三条用例在归档的回归日志里是
attempt2（`docs/evidence/2026-11-01-device-verify/approval-sheet-head/regression-attempt2-green.log`）
的 13.828 / 11.353 / 5.274 秒与
attempt3（`docs/evidence/2026-11-01-device-verify/approval-sheet-head/regression-attempt3-green.log`）
的 11.543 / 11.551 / 5.239 秒，量级一致。

## Alternatives considered

- **在产品侧「修」**（在 `onDismiss` 里显式 `waitingSheet = nil`，或把 strip 的绘制条件从 `waitingSheet == nil`
  改成「sheet 不在前台」）：落选，因为没有缺陷可修。sheet 真走了之后 strip 在 0.09 秒内就在，
  `.sheet(item:)` 的绑定按平台语义被写回 nil 这件事已被这段采样证实；给一处不存在的缺陷加状态，
  只会让下一次改动多一个「什么时候清」的坑。
- **只把兜底 tap 从这两条用例里去掉**：落选。手势仍然划不走，两条会稳定变红——那是把一个假绿灯换成真红灯，
  而不是修对。
- **改 `wait()` 本身，去掉全类共用的兜底**：落选。那个兜底是给局域网权限弹窗的（`wait()` 的注释写明
  它存在是为了让系统弹窗被碰一下才解），本轮只动这两条已经拿到 sheet 的用例，不牵动全类。

## Consequences

- 这两条用例从此能失败：手势不成立、或者 strip 不来，都会红。§8 里「日志只给顺序，不给因果」那句判断
  被本轮真机采样推翻；那份证据本身不改（它是冻结的历史）。
- 同一份证据里「提问 sheet 划走后不留 strip」是另一回事：半屏 sheet 的推送行程够长，sheet 真的走了，
  而提问卡被 `hideQuestion` 收起、`waitingQuestions` 空了，strip 按设计就不该出现。
  同名那条被删掉的 `testAnAnswerLinkReopensAQuestionPushedAway` 等的正是这条不该出现的 strip。
- 一个当时未处理的观察，与本次现象无关：审批 sheet 的 `NavigationStack` 用了大标题，
  层级里 `NavigationBar` 占 101.8 pt，卡片那段 `{{8.0, 766.1}, {386.0, 138.3}}` 落在 649…866 的 sheet 里下沿被裁，
  ScrollView 报「3 页」。**2026-11-01 已判**（`a486423`）：那张 sheet 不套 scaffold、头收成一行，detent 改成
  卡 + 头 + 边，101.8 pt 的大标题与「3 页」一并消失——sheet 232.4、卡 695.1…810.3、两个按钮下沿 798.8 都在
  sheet 内。判断与实测原文见 [审批 sheet 只留一行头](../bug-fix/2026-11-01-approval-sheet-heads-one-row.md)。
