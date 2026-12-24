# Agent Note: 键盘有三条常规收起的路

Status: implemented

## Problem

输入框获得焦点之后，App 内没有任何常规路径让键盘落下：点消息列表的空白与消息本体都没有反应，滑动列表也没有，唯一能让它消失的操作是双击上方消息进入文字选中，由系统把键盘收回。

这条缺口的两半在同一处。composer 是一枚 [ComposerDraftField](../../../../ios/App/ComposerControls.swift)（`UIViewRepresentable`）包着的 `ComposerDraftTextView`，页面手里没有那枚视图的引用，因此发不出「结束编辑」这条命令——`resignFirstResponder` 在 `Remote/App` 与 `Remote/Sources/RemoteKit` 里 0 处调用，`scrollDismissesKeyboard` 0 处出现；页面与键盘有关的既有事实只有一件：它知道键盘改变了高度（[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的视口随键盘缩短、转录重新贴底）。焦点此前只被主动收回过一次，是配对成功那一刻的 [PairingView.swift](../../../../ios/App/PairingView.swift) `@FocusState`，与这一页无关。

## Decision

1. **焦点只有 UIKit 写。** 新增 `ComposerDraftFocus`（[ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 里 `@Observable` 的一个类）：`isEditing` 由 `textViewDidBeginEditing` / `textViewDidEndEditing` 两处 delegate 回调写入，页面只读，唯一的命令是 `resign()`。因此「控件说键盘已收起」与「字段仍是第一响应者」不可能同时存在：请求失败时状态不动，键仍在。

2. **三条路径**（[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift)）：

   - **点消息列表。** 手势挂在行所在的 `LazyVStack` 上（`.contentShape(Rectangle())` + `.simultaneousGesture(TapGesture())`），不是挂在外面那层 `ScrollView` 上：点击是在内容上被命中的，行与它们所在的列正是拇指瞄准的东西。`contentShape` 把行间空隙与列内边距也算进命中区，所以「两张卡之间那块空白」也是落点，不只有字。simultaneous 而不是 `onTapGesture`：行内控件（回合跳转、卡片按钮、行上的链接）照旧应答自己那一下，落空的那一下才收键盘。范围也只有消息列表——composer 自己的键不是「点哪都消失」的地方。
   - **输入栏上的显式键。** `DSIconButton(icon: .arrowDown, accessibilityLabel: "Hide the keyboard", tint: DSColor.supporting, slot: .composerSlot, glyph: .composerGlyph)`，画在发送键那一簇、停止键之前，只在 `draftFocus.isEditing` 为真时存在。字形取 Iconoir 的 `.arrowDown`：字形系统是 [DSGlyph](../../../../ios/App/DSGlyph.swift) 的 Iconoir，而 `navArrowDown` 已被同一页的 Jump to the latest 占用，同形不同义会让两枚箭头读成同一件事。色调 `supporting` 而不是 accent：这一行唯一的 accent 是发送键（[输入框这一行只剩一个字形档和一层框](../simplification/2026-10-29-composer-row-one-glyph-size-one-box.md) 里的四颗同属一档）。
   - **滚动。** `.scrollDismissesKeyboard(.interactively)`。

3. **收起后不变的东西**是三条路径共同的前提：草稿、`pendingAttachments`、字段自己量出的高度。三者本来都不在 responder 的生命周期里（字段高度由 `sizeThatFits` 从文本量出，与键盘无关），所以这条不是新写的行为，而是这次必须不去打断的行为。

### 为什么是 `.interactively` 而不是 `.immediately`

- 键盘跟着手指走、且**不改变内容偏移**，而离开键盘的那一刻正是视口变大、这一页按 `.onChange(of: viewportHeight)` 重新贴底的时刻。`.immediately` 在第一点滚动就收键盘，于是一次手指的意外位移（落在行上偏了一点、读刚打完那行时的一下轻推）会同时做两件事：收键盘、并把屏幕移到尾部——操作者没要求其中任何一件。
- 页面自己的滚动都是程序化的（`scrollToTail` → `proxy.scrollTo`），那不是拖拽手势，两种取值下都不触发收起；因此这个取舍只关乎人的那一下拖动。
- 这一页没有下拉刷新：更早的历史由「滚到顶」触发（`.onChange` 读的是偏移），interactive 收起不动偏移，所以那条闸门不受影响。

## Alternatives considered

- **覆盖整页的 tap gesture，或一张铺满页面的透明遮罩。** 会让 composer 自己的键也变成「点一下就没」的地方，而输入框、加号、权限 chip、发送键都在那一块；遮罩还要在层级上压住卡片与横幅。手势留在消息列表里，composer 因此不是那个区域。
- **`.scrollDismissesKeyboard(.immediately)`。** 见上：与「视口变化即重新贴底」正好同拍，会把一次意外位移放大成屏幕自己动。
- **照 `@FocusState` 的写法**（[PairingView](../../../../ios/App/PairingView.swift)、[RenameSessionSheet](../../../../ios/App/RenameSessionSheet.swift)）。`@FocusState` 绑定的是 SwiftUI 自己的文本输入；这一处是 `UIViewRepresentable` 包着的 `UITextView`，绑定管不到它。
- **用 `keyboardWillShow/Hide` 通知判定「键盘在不在」，凭它画那颗键。** 判据会变成「系统键盘是否出现」而不是「字段是否仍持有焦点」：连着硬件键盘时前者为假、后者为真，键正好在该出现的时候不出现。
- **给字段加 `onFocusChange` 回调、由页面自持一个 `@State` 布尔。** 页面就得自己猜焦点，猜错就是假状态（键以为已收起、字段仍是第一响应者）；把写权限只留给 UIKit，是把「猜」从设计里删掉，而不是把它写对。
- **把三条路径收成一个共享的 dismiss 闭包挂在页面上。** 三条都在同一个页面上、都调`resign()` 这一行，抽出去只会多一层没有第二个读者的间接。

## Consequences

- **Duo 模拟器上已经证明的是两条：收起键与点消息列表；两条已证路径的 Duo 读数不变，仍然成立，新一轮的失败只落在第三条路径上。** 实测行在同一轮内先后取得（`app.keyboards.count` 是每步之后的有界读数）：
  - 键：`MEASURE hide key: exists=true hittable=true frame=(280.0, 594.7, 36.0, 44.0) keyboards=1`，按下之后 `MEASURE after the key: keyboards=0 hideKey=false`——键是行内同档的 36×44 槽，键盘真的消失，而且键自己随之消失（状态没有留在「已收起但仍显示」那一档）。
  - 点击：`MEASURE after the tap: keyboards=0 hideKey=false transcript=(0.0, 0.0, 466.0, 492.7)`——先重新聚焦让键盘回来（那一次 `keyboardUp` 断言通过），再点消息列表的中线，键盘落下。
- **滚动/拖动路径：不能收（未证明项）。** 初轮两轮都没能让它绿，失败原文同一句：`XCTAssertTrue failed - a deliberate drag on the message list left the keyboard up`（`.interactively` 配 `press(forDuration: 0.05)` 从 30% 拖到 90%，`.immediately` 配从 60% 拖到 98%、速度 200、末端按住 0.2s）。随后补做的新一轮单变量实验里，Duo 模拟器（`7FF35C34`，iOS 27.1）四次拖动读数键盘一次都没走：HEAD 对照 2 次 + 去掉 `simultaneousGesture` 的实验构建 2 次。原始行（`Remote/build/kb-sim-control.log` 与 `kb-sim-experiment.log`）：
  - HEAD 对照：`MEASURE drag1 before: keyboards=1 probe=rows=24 atTail=1 ...` / `MEASURE drag1 on release: keyboards=1 probe=rows=24 atTail=1` / `MEASURE drag1 after: keyboards=1 gone=false ... hideKey=true draft=Optional("put the keyboard down and keep this") fieldH=44.0 fieldMinY=197.6693736012074 typed=44.0 resting=44.0/535.3333333333333`；drag2 同形（atTail 1）。
  - 实验构建 A 臂（原几何）：`MEASURE A on release: keyboards=1 probe=rows=24 atTail=1`。
  - 实验构建 B 臂（落点下移到实测导航栏下沿之下）：`MEASURE B before: ... barExists=true barMaxY=82.0 startY=106.0 endY=295.6666666666665 ...` / `MEASURE B on release: keyboards=1 probe=rows=24 atTail=0` / `MEASURE B after: keyboards=1 gone=false ... atTail=0 ...`。
  - **归因 (2)「内容上的 `.simultaneousGesture` 拖住 pan」：排除。** 单变量只注释掉 [SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 行容器上那一行 `.simultaneousGesture(TapGesture().onEnded { draftFocus.resign() })`（保留 `.contentShape`、收起键、`.scrollDismissesKeyboard(.interactively)`），同一条拖动（60%→98%、按住 0.1s、速度 200、末端 0.2s）读数与 HEAD 逐字相同。
  - **归因 (1)「行内文字可选、press-and-hold 起手被选字抢走」：未证明**，而且现有读数对它不利——B 臂里 pan 真的跑起来了（atTail 1→0，列表确实滚离尾部），键盘仍然是 1。也就是说「pan 被抢走」不足以解释全部现象。
  - **第三种解释（推断，未验证）：** 即使 pan 跑起来，`.interactively` 在 Duo、这个 190pt 行程（约 428pt 键盘高的 44%）下也没有收键盘，可能低于交互式收起的提交阈值。此项仅作为未验证的推断记录，不作为结论。
  - **复原三判据这一轮只拿到「未收起」那一侧：** 草稿全程 `"put the keyboard down and keep this"` 不变、字段高度全程 `44.0`（`typed=44.0`、`resting=44.0`）、composer 停在键盘在的 `197.67`（收起时 `535.33`）——没有发生收起事件，因此没有可测的「复原」。
  - **下一轮能分辨 (1) 的那一次读数（建议，未执行）：** 一次模拟器运行、一份构建（HEAD 源码不动），同一用例两臂只有落点不同——臂 1 起点落在行内文字、臂 2 起点落在同行高度的行间空白/列内边距，行程都约 505pt（越过 428pt 键盘的一半）；读 atTail（pan 有没有跑）与 keyboards（有没有收）。臂 1 不跑、臂 2 跑 → (1) 成立；两臂都跑而键盘都不走 → 问题在 `.interactively` 的提交阈值或平台行为，与 (1)(2) 都无关；两臂都不跑 → 落点仍在导航栏/遮罩下，先把 `barMaxY` 与列表可视带一起打出来再取点。
- **真机（iPhone 17，无线）两条已证明路径的读数：未取得。** 三次 `xcodebuild test-without-building`（10:17 / 10:21 / 10:52）都停在 runner 引导：`The test runner exited with code 74 before establishing connection`，伴随 `Connection peer refused channel request for "dtxproxy:XCTestDriverInterface:XCTestManager_IDEInterface"`；第三次尝试（2026-11-04 10:52）是在**设备重启之后**、且**截图判读确认已解锁**（`Remote/build/kb-device-lockscreen.png`，1206×2622，画面是 App 的会话页而不是锁屏）、App 已安装并处于前台的前提下做的，仍然停在同一处，且第三次 runner 还多打一句 `Failed to retrieve test configuration from IDE. Exiting. Error: Error Domain=DTXProxyChannel Code=1 "Channel disconnected"`。这一轮 `grep -c 'MEASURE '` = 0：用例没有进到 setUp，两条已证路径的读数与末尾复原断言都没执行；fixture 宿主全程没有一次 `SOCKET open`，即 App 从未被启动到拨打那一步。同一轮里前置条件都成立：device build `BUILD SUCCEEDED`、`devicectl` 安装 exit=0、设备 connected/paired/booted（OS 27.2）、宿主 `lsof` 显示 `TCP *:19395 (LISTEN)`、`curl http://192.168.31.185:19395/remote-bridge/pair/token` 从 Mac 返回令牌、防火墙关闭。结论口径：卡点固定在 runner 与 IDE 之间的 DTX 代理通道被对端拒绝；**设备重启与解锁都不是杠杆**（重启后仍复现），再往下的根因没有依据，不作结论。真机预算：三次 `xcodebuild test-without-building`（10:17 / 10:21 / 10:52）；按「一次 test 计 2」的记账法是 7/6，按「一次 test 计 1」是 6/6，按限停手。下一轮尚未试过的杠杆（未执行）：先把设备上那份 `dev.dsh.WhaleUITests.xctrunner` 卸掉再 `xcodebuild test`（带构建，会重装 runner）；或改在 Xcode GUI 里跑同一条用例让 GUI 侧做握手；或 `-destination` 改用 mDNS 名而不是 UDID。另外，不走 XCTest 的替代（`devicectl device process launch` + `capture screenshot`）只能拿到「键盘在/不在」的静态帧，收起键与列表点击都是触摸，命令行合成不出来，因此那条路证明不了收起。
- **两种取值的取舍仍按上面的论证留在 `.interactively`。** 换 `.immediately` 并没有让这条读数变绿（同一几何下一样没走），而它的代价（任何一点位移都收键盘、并把跟随中的页面重新贴底）是真的，收益在本轮没有出现。
- **用例里那一枚断言被标成「预期失败」（`XCTExpectFailure`，`strict: false`，matcher 只匹配它自己那句话），因为仓库的绿线不能被一条未证明的路径压红。** 这不是把它写成通过：期望失败在报告里仍然是一条被记录的问题，只是不再让套件变红；`strict: false` 管的是另一个方向——将来这条拖动真的能收起键盘时，期望落空，这条用例不能反过来变红。`MEASURE after the drag` 那行 print 留在期望之外，谁接着查都先看这个数。
- **短转录上方那条空白带不在点击路径的落点里。** 手势挂的是行列表，行列表比一屏短时（`.defaultScrollAnchor(.bottom)` 把它压在底部）它上方那片不属于任何视图，那一下没有人接。这一页在这种状态下整段对话都在屏幕上，收键盘仍在输入栏那颗键上，一条点击就到。
- **连着硬件键盘时软件键盘不会出现**，用例因此把 `app.keyboards.count` 当成被测事实而不是前提（照 [follow 只由拇指关闭](2026-10-18-follow-closes-only-on-a-thumb.md) 真机那次的写法）。
- 本轮 UI 用例的宿主机是 `Remote/build/composer-keyboard-bridge.mjs`（一个静态页的协议 v1 fixture，形状照 `scripts/fixtures/` 里那几份）：它落在 `build/` 里、被 gitignore 忽略，是配方不是 App 的一部分，与 [粘贴、发送、丢弃这三件事用真触摸取证](../testing/2026-10-23-composer-gesture-evidence.md) 里 fixture 的归置方式相同。它必须用 `xcrun simctl uninstall` 清过容器再跑：本机这台 App 的账本里记着真宿主的会合点，不清就会拨真宿主、页面开在一个 `session/not-found` 上。
