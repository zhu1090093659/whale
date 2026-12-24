# Agent Note: 审批 sheet 只留一行头

Status: implemented

## Problem

2026-11-01 真机（iPhone 17，402 × 874）上，审批卡的两个决定被两条边各裁掉一截。真机层级与坐标：

```
Other 'approval-sheet'         {{8.0, 649.0}, {386.0, 217.0}}     sheet 只有 217.0 pt
  NavigationBar 'Approval'     {{8.0, 664.4}, {386.0, 101.8}}     大标题吃掉 101.8 pt（47%）
  ScrollView                   {{8.0, 649.0}, {386.0, 217.0}}     竖滚动条报「3页」
    Other（卡）                {{8.0, 766.1}, {386.0, 138.3}}     卡从 766.1 起
      Button 'Allow once'      {{34.9, 839.1}, {95.7, 42.2}}      下沿 881.4
      Button 'Reject'          {{138.3, 839.1}, {68.5, 42.2}}     下沿 881.4
```

sheet 的底边在 866.0、屏幕底边在 874.0：两个按钮的下沿 881.4 被 sheet 边裁 15.4 pt、被屏幕边裁 7.4 pt。

根因是 detent 与它装的东西分别算。`approvalDetents` 那时是
`approvalCardHeight + DS.Space.xxl + DS.Space.l`——第一个数是页面上 `.hidden()` 的副本
（`approvalMeasure`）量到的卡高（169.0），后两个数是「sheet 花在自己身上」的猜测；而 sheet 里那层
`DSSheetScaffold` 搭的是 `NavigationStack` 加大标题，101.8 pt 的 `NavigationBar` 从 sheet 顶上占下来，
卡片实际起点比 sheet 顶低 117.1 pt。217.0 − 117.1 = 99.9 的屋里，要塞 169.0 的卡：差 69.1 pt，就是被裁掉的那一截。

## Decision

**审批 sheet 不套 `DSSheetScaffold`：头收成一行（sheet 的名字加一个关闭），detent 按三项相加——卡、这一行、底下的边。**

卡的名字本来就写在卡里（第一行是工具名，下面是调用），上面再压一个 101.8 pt 的「Approval」是第二个名字。
留下的这一行由 [SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的 `ApprovalSheet` 画：
`DS.Typography.l1Title` 的名字加一枚 `DSIconButton` 关闭，与提问卡那一号的头同尺寸、同位置——一行、一个关闭。
关闭走的是 sheet 自己的 `@Environment(\.dismiss)`，所以「现在不要」这句话仍然什么都没发出去，审批留在账上，
正文那条 strip 是它回来的路。

三项各自是一个已经量过的量或一个 DS 令牌：

| 项 | 值 | 来源 |
|---|---|---|
| 卡 | 页面侧量到的 `approvalCardHeight` | `approvalMeasure`，`.hidden()` 副本 |
| 头 | `DS.Space.m + DS.Metric.tapTarget + DS.Space.s` = 64 | 12 是内容的上内边距，44 是 `DSIconButton` 的槽高（`tapTarget`），8 是与卡的间距；画出来是 61.47——那个控件实际报 42.2 高 |
| 边 | `DS.Space.xl` = 24 | 见下 |

改后真机层级（同一条夹具、同一台机器）：

```
Other 'approval-sheet'         {{8.0, 633.6}, {386.0, 232.4}}     sheet 232.4 pt
  Button 'Close the approval'  {{336.4, 645.2}, {42.2, 42.2}}     头：关闭
  StaticText 'Approval'        {{23.4, 656.5}, {68.2, 19.5}}      头：名字
  ScrollView                   {{23.4, 695.1}, {355.3, 170.9}}    竖滚动条「1页」
    Other（卡）                {{23.4, 695.1}, {355.3, 115.2}}
      Button 'Allow once'      {{34.9, 756.5}, {95.7, 42.2}}      下沿 798.8
      Button 'Reject'          {{138.3, 756.5}, {68.5, 42.2}}     下沿 798.8
```

两个按钮的下沿 798.8（798.786）：距 sheet 底边（866.0）67.2 pt、距屏幕底边（874.0）75.2 pt，两边都没有压到；
「3页」变「1页」，卡不再有任何一截在 sheet 外。

`approvalSheetAir` 从 48 降到 `DS.Space.xl`（24），理由是量出来的：这一项只在底下付一次——sheet 的头行就是
内容的第一件事，关闭控件的框比 sheet 顶边低 11.6 pt（633.6 → 645.2），那 12 pt 上内边距已经数在 `approvalHead`
里，所以上面没有第二处内缩要付。而页面侧的副本比 sheet 画出的卡高 **144.4 → 115.2**（同一台机器、同一次运行：
detent 232.368 减头 64 减边 24 得副本 144.4，层级树里 sheet 画出来的是 115.2），这 29.2 pt 差额也落在卡的下面。
第三项是头自己：常量数 64，画出来 61.47（`DSIconButton` 报 42.2 高，不是 `tapTarget` 的 44），差 2.53。

三项相加正好是量到的 55.7 pt——卡的下沿 810.3、sheet 的下沿 866.0，即 24 + 29.2 + 2.53。后两项都朝 sheet 偏大，
也就是安全的那一侧：那 55.7 pt 是主页指示条那条带子再加一段余量。若那两处差额哪天消失，剩下的 24 pt 仍然避得开
指示条。

这几个数出自 `docs/evidence/2026-11-01-device-verify/approval-sheet-head/after-probe.log`
的 `PROBE sheet=` 行与层级树：`sheet=(8.0, 633.6318407960199, 386.0, 232.3681592039801)`、
`Other {{23.4, 695.1}, {355.3, 115.2}}`；改前那一版是
`docs/evidence/2026-11-01-device-verify/approval-sheet-head/before-probe.log`
（sheet 217.0、卡从 766.1 起、`NavigationBar` 101.8）。

## Alternatives considered

- **只把标题高度算进 detent，scaffold 不动**：量不出来——sheet 的内容拿不到自己的 chrome（标题带、圆角内缩），
  只能数，而「数一个平台量」正是这个缺陷的来处；就算数对了，101.8 pt 的标题带留在一张「一个决定」的 sheet 里
  仍占三成，并且与提问卡的头还是两套。落选。
- **给 `DSSheetScaffold` 加一个小标题档，两张卡都用同一档**：本轮做不到「两张卡都用」——
  [QuestionCardView.swift](../../../../ios/App/QuestionCardView.swift) 在 `2787a26` 里刚被另一会话动过，
  这一轮不动它。只给审批一张卡加一档 DS API，等于把两套头的不一致藏进一个新参数后面。落选；等提问卡解冻后，
  收敛的方向是这张卡的头进 `ApprovalCard` 自己的第一行（那里已经是「字形 + 工具名」一行），把这个 `ApprovalSheet`
  的行删掉，而不是再给设计系统加一档。
- **在 sheet 里量卡片、用它的高度当 detent**：本轮先写了这一版。真机上它写出 120，而 sheet 仍是它被请求时的
  高度（232.4 → 应当缩到 208）——**已呈现的 sheet 不接受换一个新的 detent**。落选，证据就是那两个数：
  量到的 120 没有出现在任何一边。这也解释了为什么「先量后开」是唯一的顺序。
- **`.presentationSizing(.fitted)`，让平台按内容定高**：上一轮已经否过一次（[提问卡停在自己的 sheet 里](2026-11-01-question-card-stays-inside-its-sheet.md)）：
  一段长正文就能把 sheet 顶到满屏，等于把外溢从卡片搬到窗口。这条判断对审批卡同样成立，本轮没有推翻它。
- **整张卡进一个 ScrollView、头跟着滚**（改前的形状）：头的目的是「不用拖也能离开」，让它跟着卡滚走就没了。
  改后只滚卡，头不动。
- **把卡的下沿钉在预留高度上**（`.frame(height: approvalCardHeight)`，让多出来的空间进卡内）：看起来比现在整齐，
  但那等于让卡去适配一个平台量错的数；一旦副本偏小，卡的正文会被居中裁掉。落选。

## Consequences

- **两种等待卡的头仍不是同一个 view**：提问卡的头在卡片内部（带字形与「Question 1 of 3」），审批的是一行名字加关闭，
  在卡片之上。两边同为「一行、一枚 44 pt 关闭、`l1Title`」，但不是一个组件。收敛要动
  [QuestionCardView.swift](../../../../ios/App/QuestionCardView.swift) 与 `ApprovalCard`，都不是本轮的可改范围。
- `approvalSheetAir` 现在是一个**跟着实测走的数**：它假设页面侧副本比 sheet 画出的卡高 29.2 pt，而头常量比画出来
  的行高 2.53 pt。任一处偏差换了（动态字号、窄屏、平台改内缩），这个数要跟着重算，或者改成在 sheet 里量——
  前提是那条路先解决「已呈现的 sheet 不收新 detent」。
- 长正文（超过一行 summary）这一支持只有算术：卡变高 → 副本变高 → detent 变高，方向安全（不会更矮）；
  但没有单独截图。
- **未证明**：375 pt 一类窄屏没有证据（本会话只有 402 pt 的 iPhone 17，Duo 模拟器本轮没跑）；横屏没验；
  Dynamic Type 放大后的这一支没跑。
- 一处**观察到但没有动**的相邻事实：ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired) 里
  `pushTheSheetDown` 的注释那时还写着「审批 sheet 只有 217 pt 高」，而实际是 232.4。那个文件不在那一轮的可改范围，
  数字后来分两次跟上：`b626adc` 把 217 / 216 换成 232.4；2026-11-01 第三轮验收把「卡片正文只剩 46 pt 行程」
  换成今天的几何——卡 695.1…810.3、从 summary 行起手 128 pt。结论（从 sheet 头部起手）从未受影响。
- **第一次回归（attempt1）红的那两条都不是这次改动**：归档的
  `docs/evidence/2026-11-01-device-verify/approval-sheet-head/regression-attempt1-flake.log`
  里，第一条用例的 `press` 起手时 `approval-sheet` 还在（t=7.25 的截图与 Find 都成功，t=7.52 也还找得到），
  随后两次重试就再没见过它（t=8.58 / t=9.65），XCTest 报 `Failed to get matching snapshot: No matches found for
  Elements matching predicate '"approval-sheet" IN identifiers'`——日志把位置写成 `ComposerUITests.swift:2034`，
  即 `pushTheSheetDown` 的 `start.press`。读法：手势把 sheet 划走了（这正是这条用例的目的），而 XCTest 还要在
  一个已经不存在的元素上把事件与快照做完。紧接着 runner 自己起不来，同一秒两行：
  ```
  2026-11-01 11:41:27.364 xcodebuild[53200:7751037]  IDELaunchReport: c05af12decb97180:c05af12decb97300:Launching WhaleUITests Finished with error: The application failed to launch.
  2026-11-01 11:41:27.365 xcodebuild[53200:7751037]  IDELaunchReport: c05af12decb97180:c05af12decb97180: Finished with error: The application failed to launch.
  ```
  原因行是可命名的事实，不是设备噪声：`The requested application dev.dsh.WhaleUITests.xctrunner is not
  installed.`（`CoreDeviceError` 10002 / `NSOSStatusErrorDomain` -10814），整轮在 11:41:27 中止。同一台 iPhone 17、
  同一份夹具、同一个构建产物目录（`/tmp/whale-dd-approval`，只有 `-xctestrun` 的 `reg` / `reg2` / `reg3`
  三个文件名不同）、同一个 `dev.dsh.WhaleUITests.xctrunner`：五分钟后的 attempt2（11:46）与紧接着的 attempt3
  （11:47）用同一条 `test-without-building` 命令重放，两次全绿——
  attempt2（`docs/evidence/2026-11-01-device-verify/approval-sheet-head/regression-attempt2-green.log`）
  13.828 / 11.353 / 5.274 秒，
  attempt3（`docs/evidence/2026-11-01-device-verify/approval-sheet-head/regression-attempt3-green.log`）
  11.543 / 11.551 / 5.239 秒。所以判断是：这一轮红在 XCTest 自己的元素解析与 xctrunner 的安装态，
  不是 sheet 几何，也不是用例写错——下一个撞见 `The application failed to launch` 的人该先看 xctrunner 装没装，
  而不是先怀疑被测量的东西。
- 真机证据（截图、层级原文、夹具与命令）按 [device-evidence-2026-11-01.md](../../../../docs/device-evidence-2026-11-01.md)
  那一套口径留在会话记录里；本文只留数。
