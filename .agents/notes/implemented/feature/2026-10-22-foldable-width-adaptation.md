# Agent Note: 折叠形态按 pt 档位适配，不按设备型号

Status: implemented

## Problem

这台机器上，"展开成平板级宽度之后长什么样"没有渲染证据：模拟器与运行时在 2026-10-19 已被删除，工具链里也查不到任何折叠形态的设备类型。可是不看就改同样不行——402 pt 上按手推数字定下的行宽、卡片宽与固定高，到了七八百 pt 上会自己散开：正文一行六十多个字、卡片拉成一条横带、发送键被推到拇指够不到的地方。

于是要先回答一个方法论问题：适配的坐标系用什么。以及在证据拿不到的情况下，怎么让这套改动能被测试锁住、能单独回退。计划与分期在 [plan-foldable-adaptation.md](../../../../docs/plan-foldable-adaptation.md)，这里只记为什么这么选、放弃了什么。

## Decision

**按 pt 断点分三档（compact < 600、regular 600–899、wide ≥ 900），不按设备型号分支。** 判档是纯函数，输入只有宽度一个数（[AdaptiveLayout.swift](../../../../ios/Sources/RemoteKit/AdaptiveLayout.swift)）。

理由是没有可依赖的设备类型：2026-10-22 实测 `xcrun simctl list devicetypes` 里 `grep -iE 'duo|fold'` 命中 0，`CoreSimulator.framework` 的字符串里同样 0（原文证据在计划第 1 节）。既然写不出"这是哪台折叠机"的判断，就别写；宽度是这台机器上唯一拿得到、且随形态变化的量。断点与 UIKit 尺寸类同源，所以折叠机展开后不管落在 regular 还是 wide，都能吃到同一套令牌。

**宽度令牌放 RemoteKit，App 侧只留转发别名。** `Remote/App` 是 iOS-only 目标，本机跑不了 `swift test`；令牌与判档放在有 macOS 平台声明的 RemoteKit 里，才能被单测逐档锁死（compact/regular/wide 各断言一次），改动走样时先红在测试上。App 的 `DesignSystem.swift` 只做同名转发，视图引用令牌，不就地写数字。

**宽屏看板保留 `List`，做成列、不做成网格。** 卡片的右滑启动与左滑归档由 `swipeActions` 提供，而它只在 `List` 的行上活着。这一屏的手势是主操作，不能为了版式把它换成 `LazyVGrid`——那会静默废掉两条动作，而且失败得毫无声息。所以宽屏是若干列、每列一个 `List`。

**量测点跟着结构走，而不是钉在 `TabView` 上。** 分栏后详情列比整屏窄，按整屏宽判会把那一列报高一档，于是它按宽屏行宽排版、实际却装不下。所以判"要不要分栏"的量测留在 tab 层，列里的屏再由各列自己量一次；窄屏上两者量到同一个数，行为不变（[RootView.swift](../../../../ios/App/RootView.swift)）。

## Alternatives considered

**按设备型号适配（`userInterfaceIdiom`、机型字符串、或"折叠机展开是 744 还是 768"）。** 落选：这台机器的工具链里根本没有折叠形态的设备类型，2026-10-22 的 devicetypes 扫描 0 命中，连"要判断哪一个型号"都写不出来。按型号分支还会把每个新机型都变成一次改动；按 pt 判档对新型号自动成立。

**多列网格（`LazyVGrid`）做宽屏看板。** 落选：`swipeActions` 在多列网格里不生效，右滑启动与左滑归档会静默消失。版式收益抵不过丢掉两条主操作，而且这种失败在截图上看不出来。

**宽屏不做分栏，只把单列内容封上行宽。** 落选：大宽度下最值钱的收益就是"列表 + 详情并置"，只封行宽等于把这条路关掉，用户仍然要点进点出。

**等折叠设备或模拟器到位再动手。** 落选：运行时在这台机器上被主动删过，模拟器政策也不许重建，这个"等"没有到期日。等到之前，402 pt 之外的一切都没有人管，而按 pt 档位写的这套东西现在就能上真机回归、也能被 RemoteKit 单测覆盖。

**把令牌留在 `DesignSystem.swift`（App 里）。** 落选：iOS-only 目标在本机测不了，令牌就只能靠肉眼核对，改错一个数没人会红。

## Post-delivery defect rounds（2026-10-22 晚）

M1–M5 是**没有渲染证据**交付的（只有编译与静态审查），用户在 Duo 上第一眼就撞到三处漏对齐，验证了"无渲染不交付"这条。此后每一处都以 Duo 截图为判据：

- **tab 胶囊**：`SessionDetailView` 原来无条件 `.toolbar(.hidden, for: .tabBar)`——那是 402 pt 单列下"胶囊压 composer"的结论。改成按 `widthClass` 分支：只有 compact 收起，分栏保留（胶囊是根级出口，收起它等于把用户锁进会话）。
- **标题压正文**：会话页导航条是透的，转录滚上来就从两行标题底下穿过。补 `.toolbarBackground(.visible, for: .navigationBar)`，用平台条底材质，不自造浮层。
- **名册计数被削**（展开态侧栏「1035 sessions」显示成「,035 sessions」）：实测排除了过渡动画、隐式动画、上沿内容边距 44/62 pt、关掉上缘材质、ViewThatFits 换固定两行——**触发条件只是"这一行是 List 的首格"**。改用一格零高透明的首格占位绕开，零高使 compact 像素不变。这是绕过平台行为，不是修平台；将来若首格裁切消失，这一格应当删掉。
- **看板列被胶囊压住**：横向滚动视口在胶囊那一侧让出 `tabBarClearance + contentInset`，量得胶囊 x 带内的内容像素 4046 → 0；列内空态句子补回内容轨道、按词折行。

- **「未配对」横幅在已配对时报谎**：根因是 `SessionStore.paired` 一个字段兼任两件事——"链路此刻已认证"与"这台手机有没有凭据"。冷启动第一帧、或任何一次重连之后，`paired` 都是 `false`，于是名册对一台早就配好的手机喊"去配对"。
  - 修法：**三态** `credential: CredentialState`（`.unknown` / `.present` / `.absent`）单独回答"盘上有没有 token"，`paired` 的语义与写入点不动；名册只在 `.absent` 时画那行。
  - 为什么不是布尔：Bool 版先做过并跑了 10 次冷启动，第 6 次仍闪出横幅——第一帧早于 Keychain 读回（token 在 +1.79 s 才到），`false` 初值等于再撒一次谎。`.unknown` 让启动那一小段闭嘴，由"Not connected / Reconnect now"独自说话。
  - 宿主按名字拒绝这枚 token（`requiresRepairing`）时也转 `.absent`：盘上的凭据已作废，继续声称已配对是同一个谎言的反向版本。
  - **一件事只说一次**：名册这一层在 `.absent` 且带 Pair 的那行在显示时，抑制通用的失败横幅（`ChromeBanners` 本身不动，它在会话页/看板页职责照旧）；`originError`（地址填错）是另一件事，单独留。
  - 证据：10 次冷启动 ×5 帧共 50 帧 OCR 无配对行；真未配对态整屏只剩一条带 Pair 的提示（`docs/evidence/duo-r3-unpaired-single-row.png`）；重新配对后名册零提示（`docs/evidence/duo-r3-paired-clean.png`）。

- **看板列不再被视口切开**：320 pt 的固定列宽在实测 789 pt 可用宽里只放得下两列半。改成两条互补的规则：**列数**由目标列宽四舍五入得出（`boardLaneCount`），**列宽**由可用宽整除 `(available − gap×(n−1)) / n`（`boardLaneWidth`），余数不进列；再加 `.scrollTargetLayout()` + `.scrollTargetBehavior(.viewAligned)`，让**松手那一刻**也停在列边界上。只做前者，拖到一半松手仍会停在两列之间——而那是人手一甩最常见的静止帧。令牌 320 → 288（首选值，非绘制值），`AdaptiveLayoutTests` 用 789/666/1288 三个可用宽锁住"整数列乘回去正好等于可用宽"。
  - 无法注入拖拽（Device Hub 只转发 click，cua drag/scroll 与系统级 cliclick 均无位移；反证：同一坐标按胶囊能弹出 tab 菜单），所以第二个停靠点没有截图，改用几何：列距 265.67、内容 1320.35、最大偏移 531.35 = 2×265.67，停靠集合 {0, 265.67, 531.33} 全落在列边界，任一静止状态都正好三整列。
- **分栏下 `-WhaleSession` 不落地是时序，不是结构**：日志证明 push 在 +9.716 s 进 path，而承载它的栈 +9.808 s 才建起来、且建的是窄屏那支，170 ms 后才换成分栏、页跟着被拆。修法是把推入挂进 `heldPush`，等"名册屏已挂载"且"挂载的那一支正是这条 path 将留下的那一支"两条件同帧成立才 append；compact 上两条件同帧成立，行为与从前一致。展开 10/10、tasks 变体 5/5、合盖 3/3。
  - 诚实记录：改前用同一采样口径跑 4 次也 4/4 通过，先前"3 次复现"是采样窗口写死 13 s 造成的假象；这次修的是"窗口存在"，不是"高频必现"。

已知残余（未修，登记在此）：无。

## Consequences

- **宽屏证据已在 2026-10-22 傍晚补上**：用户要求走 Apple 官方 Duo 模拟器（不走 iPad 代理），把 Xcode 升到 27.1、装 iOS 27.1 运行时后 `com.apple.CoreSimulator.SimDeviceType.iPhone-Duo` 出现；`simctl create` 建机、用 27.1 SDK 编出的 Whale 装上即跑通两种姿态：内屏 2853×2007 px（951×669 pt，两列 + 右列占位）、外屏 1398×2034 px（466×678 pt，单列 + 悬浮 tab 胶囊）。证据图见 [plan-foldable-adaptation.md](../../../../docs/plan-foldable-adaptation.md) 第 1 节引用。
- 仍然没有证据的：带卡片的看板分栏（模拟器未配对、板上无卡片）、转录正文 640 行宽上限（同样缺会话内容）、展开/合盖手势动线、Live Activity 在折叠形态上的表现、≥900 pt 的 wide 档（Duo 任意姿态都到不了）。
- **仓库规矩已按用户 2026-10-22 的常设决定改写**（不再是任务级破例）：[AGENTS.md](../../../../AGENTS.md) 改成两条 lane——真机 iPhone 17 管真机独有的东西（Secure Enclave、摄像头、局域网权限弹窗、真实手势），`Duo` 模拟器（`7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`）管折叠形态，因为 Duo 没有物理机。原「模拟器一律不许建」改成「除已建的三台之外不新建，要新运行时或新设备先问用户」。[Remote/README.md](../../../../ios/README.md) 的 Build 段同步加了 Duo lane，并记下一条实测教训：**模拟器包必须签名**（不能用 `CODE_SIGNING_ALLOWED=NO`），否则没有 entitlements、Keychain 读不到配对凭据，App 会显示「saved pairing cannot be read」。
- 配对的可复现做法写进 AGENTS.md：宿主在本机时用 DEBUG 驱动（`-WhaleOrigin` + `-WhaleBootstrapToken`），不再手打 30 秒 token。
- 这一轮的窄屏回归截图也没有跑：2026-10-22 复核 `xcrun devicectl list devices`，iPhone 17 状态为 `unavailable`（未连接）。
- `boardColumnWidth` 的 wide 档与 regular 同值（320），按假设的 744 pt 内屏推出来；它不是量出来的数，属于计划里"必须假设的展开尺寸"，标注待核。
- 卡片列落在 host 闭集之外时，宽屏不显示那张卡。这是闭集的直接后果，两档行为一致，不为不可达的情形补第六列。
- `DesignSystem` 里两个写死的固定高（斜杠面板 340、实时想法窗口 160）已随 M3 删除，只剩按档位取值的转发；下一次再要常量，必须先进令牌表。
