# 折叠形态（大宽度）适配：审计与分期计划

状态：**已交付**（M1–M5 见 §5 的状态列）。取舍与放弃的备选见决策记录：[折叠形态按 pt 档位适配，不按设备型号](../.agents/notes/implemented/feature/2026-10-22-foldable-width-adaptation.md)。
日期：2026-10-22
范围：`Remote/App`（iOS App 视图层）与 `Remote/Sources/RemoteKit` 里带视图的文件
不在范围：协议、传输、桥接、`docs/protocol-v1.md` 已冻结的契约

## 0 结论

1. 视图层目前**没有任何宽度语义**：`NavigationSplitView` 0 处、`horizontalSizeClass` 0 处、`LazyVGrid`/`GridItem` 0 处，一切靠 SwiftUI 默认自适应；宽度相关的常量是按 402pt 手机屏手推的，写在 `DesignSystem.swift` 里。
2. 展开成平板级宽度后，最先坏掉的是**正文行宽**（无上限）、**名册与详情不能并置**（四个 tab 四套单列 `NavigationStack`）、**输入面板动线**（发送键被推到近千 pt 之外）三处；卡片整宽、参照物脱钩属于第二梯队。
3. 验收层有一个必须先解决的缺口：本机没有模拟器、没有 iOS 运行时，工具链里也查不到折叠形态的设备类型（见第 1 节原文）。**在这台机器上，"展开后的实际渲染"目前拿不到证据**，任何宽屏结论都只能是静态推断。

## 1 证据边界：折叠形态现在拿不到渲染证据

本机实测（2026-10-22，Xcode 27.0 / 27A266a）：

```
$ xcrun simctl list devices        -> == Devices == （空）
$ xcrun simctl list runtimes       -> == Runtimes == （空）
$ ls /Library/Developer/CoreSimulator/Profiles/Runtimes
                                   -> No such file or directory
$ xcrun simctl list devicetypes | grep -iE 'duo|fold'   -> 0 命中
$ xcrun simctl list devicetypes | grep -ci iphone       -> 44
$ xcrun devicectl list devices
  iPhone  00008150-001C225C3EBB401C  unavailable  iPhone 17 (iPhone18,3)  physical
```

**2026-10-22 补测（下完 iOS 27.0 运行时 24A434 之后）**：`xcrun simctl list runtimes` 已有 `iOS 27.0 (24A434)`，但设备类型仍然是同一批——`list devicetypes` 里 `grep -icE 'duo|fold'` 命中 **0**，`grep -ic iphone` 仍是 44，最新到 `iPhone 18 Pro Max` 与 `iPhone Air`。即：**这台机器装好运行时之后依然没有折叠形态的设备类型**。

**2026-10-22 更正与查清（这一段推翻上面那句里「该设备不存在」的暗示，我之前说错了）**：

- iPhone Duo 是真实产品。`https://www.apple.com/iphone-duo/specs/` 实测：内屏 7.6 英寸 OLED 折叠屏、1878×2670 像素 @430 ppi（@3x 即 **626×890 pt**）；外屏 5.4 英寸、1398×2034 像素 @460 ppi（@3x 即 **466×678 pt**）。
- 设备类型目录在 `/Library/Developer/CoreSimulator/Profiles/DeviceTypes/`，共 129 个 `.simdevicetype`，`grep -icE 'duo|fold'` = **0**；当前运行时的 `supportedDeviceTypes` 全量 62 项里也没有 Duo。Xcode 的「新增模拟器」列表就是这份数据，所以这台机器上选不到它。
- 第三方资料（vibeview.io 的 iPhone Duo 模拟器页 FAQ）明确写：在本机跑 Duo 模拟器需要 **Xcode 27.1 + iOS 27.1 SDK**；用旧 SDK 构建的 App 在 Duo 内屏上只会以「手机尺寸的窗口」打开，占不满内屏。本机是 Xcode 27.0（27A266a）、只有 iOS 27.0 SDK 与运行时，所以缺口在工具链版本，不在设备本身。

结论：**要拿到 Duo 的真实渲染证据，先把 Xcode 升到 27.1 并装 iOS 27.1 运行时**。

**2026-10-22 傍晚：Duo 模拟器跑通了，宽屏证据不再是零。**

- Xcode 升到 **27.1 / 27A9275**（App Store 更新；更新说明原文：*"This update adds development support for iPhone Duo. This includes a simulator for the all-new poses and orientations of iPhone Duo"*），随后 `xcodebuild -downloadPlatform iOS` 装了 **iOS 27.1 (24A94425)** 运行时。
- 设备类型出现：`com.apple.CoreSimulator.SimDeviceType.iPhone-Duo`（`xcrun simctl list devicetypes | grep -i duo` 命中 1）。`simctl create` 建成 `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477` 并 `boot`。
- 用 27.1 SDK 编 `-sdk iphonesimulator` 的 Whale，`simctl install` 装上、`launch` 起来，App 在两种姿态下都正常渲染。
- 模拟器暴露的两块屏（`simctl io <udid> enumerate`），与 apple.com 规格对得上：
  - 内屏 `A8AD4075-…`：**2853×2007 px**，@3x 即 **951×669 pt**（展开后是横向）
  - 外屏 `35D5FBF3-…`：**1398×2034 px**，@3x 即 **466×678 pt**（与规格 1398×2034 完全一致）
- 姿态切换在 Device Hub 的 Closed / Partially Open / Open 三个按钮上，切姿态后 App 不重启、不丢状态。
- 配对（2026-10-22 打通，两个坑都记在这）：① 模拟器包**必须签名**，用 `CODE_SIGNING_ALLOWED=NO` 编出来的包没有 entitlements，Keychain 读不到凭据，App 只会说「saved pairing cannot be read」；② 30 秒的 bootstrap token 不可能手打，用 App 自带的 DEBUG 驱动：`xcrun simctl launch <udid> dev.dsh.Whale -WhaleOrigin ws://127.0.0.1:<宿主端口> -WhaleBootstrapToken "$TOKEN"`，token 来自 `curl -H 'Host: 127.0.0.1:<端口>' http://127.0.0.1:<端口>/remote-bridge/pair/token`。配对后名册是真名册（本次 `858 sessions`），可再用 `-WhaleSession first` / `-WhaleTab tasks` 直接落到目标屏。
- 证据图（按 `.gitignore` 的"原始截屏不入库"策略，只留在本机）：`docs/evidence/duo-open-2853x2007.png`（展开：两列 + 右列空态）、`docs/evidence/duo-closed-1398x2034.png`（合盖：单列 + 右侧悬浮 tab 胶囊）。

44 个 iPhone 设备类型里最新的几项是 `iPhone 18 Pro`、`iPhone 18 Pro Max`、`iPhone 17 Pro`、`iPhone 17 Pro Max`、`iPhone 17e`、`iPhone Air`、`iPhone 17`；`CoreSimulator.framework` 二进制里 `strings | grep -iE 'duo|fold'` 同样 0 命中。**这不等于该设备不存在**，只说明这台机器的工具链里没有它的设备类型定义，所以照它做模拟器验证这条路当前是断的。

由此定下的验收纪律：

- 宽度适配**不写死任何设备数字**，一律按 pt 档位表达；展开尺寸现已查实（内屏 626×890 pt、外屏 466×678 pt，见本节），不再按假设处理；代码里仍不写死设备数字。
- 有渲染证据的只有两个通道：真机 iPhone 17（402pt，可证"窄屏不回退"）与 RemoteKit 视图在 macOS 上的 `ImageRenderer` 出图（可证任意宽度下的布局断言，见 `Remote/Package.swift` 的 `platforms: [.iOS("26.0"), .macOS(.v15)]`）。
- App 目标（`Remote/App`）只能在真机 402pt 上渲染，宽屏形态在拿到设备或运行时之前，一律记为**未证明**。

## 2 事实复核

| 事实 | 实测 |
|---|---|
| `Remote/App` 顶层 `.swift` 文件 | 31（含子目录共 38） |
| `NavigationSplitView` | 0 |
| `horizontalSizeClass` / `verticalSizeClass` / `userInterfaceIdiom` | 0（排除 `Remote/build` 下第三方 checkout 后） |
| `UIScreen.main` | 0（唯一相关是 `Remote/UITests/ComposerUITests.swift:281` 的 `XCUIScreen.main`） |
| `GeometryReader` | 1 处：`Remote/Widgets/SessionActivityWidget.swift:403`（widget 扩展） |
| `LazyVGrid` / `LazyHGrid` / `GridItem` | 0 —— 全仓没有网格语义 |
| KFL 代码通道扫描 `Remote/App` | `scanned 0 source file(s)`，findings 0；A1/A2/A4/A5 等 16 个 id 属 `unproven` |

最后一行要按证据规则读：该扫描器不认识 Swift，**零文件即零覆盖**，不能拿它当"检查通过"。对齐类（A 族）与跨视口几何类（A5）本来就只能由渲染通道证。

## 3 审计发现

分级：P0 = 展开后读不了或用不了；P1 = 明显难看或参照断链；P2 = 比例失衡。

### P0

- **P0-1 正文没有行宽上限。** `Remote/App/SessionDetailView.swift:2182-2183` 的系统/助手正文 `prose` 直接吃满内容宽；只有 `:2172` 的人话分支在 `:2179` 被 `bubbleMaxWidth` 封顶。展开后每行 60+ 字，一屏三四行，且与 300pt 气泡的比例失衡。
- **P0-2 名册与详情不能并置。** `Remote/App/RootView.swift:23`、`:32`、`:40`、`:52` 是四个 tab 四套单列 `NavigationStack`，详情一律整屏推入。大宽度下"列表 + 详情"这一最值钱的分栏收益一条都拿不到。
- **P0-3 输入面板动线断。** 输入行 `dsControlTrack()` 只有 16pt 水平内边距（`DesignSystem.swift:551-552`），发送键是固定 32pt 小件（`ComposerControls.swift:833`、`:839`）；宽度翻倍后按键被推到近千 pt 之外，拇指够不到。

### P1

- **P1-1 板上卡片整宽。** `TaskBoardView.swift:42` 是 plain `List`，卡片内容 `maxWidth: .infinity`（`:621`、`:634`、`:715`、`:853`），一张卡展开成上千 pt 的横带。
- **P1-2 参照物与内容脱钩。** 回合刻度贴在极右缘（`SessionDetailView.swift:944` 的 `.overlay(alignment: .trailing)`，内部 `:2017` 的 `.frame(width: 12, height: 14)`）；键值两列的键列恒 96pt（`LogView.swift:136`、`RootView.swift:585`、`:616`、`PairingView.swift:248`、`TaskDetailView.swift:803`），value 列拉到整宽后键与值之间空出一条走廊。
- **P1-3 固定高度按 402pt 行数定死。** `DesignSystem.swift:82` `commandPanelHeight 340`、`:88` `liveThoughtHeight 160`、`:93` `tabBarClearance 62`；`RootView.swift:427` 的 `.presentationDetents([.height(320)])` 在宽屏上变成矮而极宽的横条。
- **P1-4 草稿高度按固定宽量。** `SessionDetailView.swift:434` 的 `draftProbeWidth = 160` 用在 `:1245`，与实际输入宽无关。
- **P1-5 结构化列宽不随屏变。** `DesignSystem.swift:102` `turnColumn 26`、`:105` `lineNumberColumn 34`，用在 `SessionDetailView.swift:2831`、`ToolCardView.swift:289`/`:383`。

### P2

- 人对答气泡恒 300pt（`DesignSystem.swift:121` 的注释直接写着"402 减两侧 contentInset 剩 370"的推导）。
- 头像与图标相对超宽卡片过小：`ComposerControls.swift:963`/`:975` 的 `avatarLarge 88`、`:833`/`:839` 的 32pt 小件。
- 状态槽恒 26pt：`SessionListView.swift:766`、`:776`。
- 2pt 竖标记相对超宽块失去比例：`ToolCardView.swift:481`。

### 已经是自适应的正面例子（改造时按同一套手段扩展）

`SessionListView.swift:1093` 与 `RosterGroups.swift:274` 的 `ViewThatFits(in: .horizontal)`；`ComposerControls.swift:293` 的五档降级；`TaskBoardView.swift:537` 的自定义 `Layout`（`BoardFilterFlow`，`:580` 用 `bounds.width`）；`SessionActivityFaceViews.swift:33` 的 `SessionActivityCardWidth`（把无界 proposal 收敛成理想宽）；`SessionDetailView.swift:801` 与 `QuestionCardView.swift:143` 的 `onGeometryChange` 量测驱动；`SessionDetailView.swift:935-937` 用 `minHeight` 下限而不是固定高。

## 4 适配原则

1. **不写死设备。** 适配按 pt 档位表达，不按"Duo 展开是 744 还是 768"表达。任何必须假设的展开尺寸标注"待核"。
2. **三类宽度上限进令牌表。** 阅读行宽（正文单行上限）、内容列（卡片/表单的最大宽）、控件轨道（键值、输入行）。视图只引用令牌，不就地写数字。
3. **断点按 pt 三档**：compact < 600、regular 600–899、wide ≥ 900。与 UIKit 尺寸类同源，折叠机展开落在 regular/wide 都能吃到。
4. **一个事实只有一个家。** 宽度令牌、档位枚举、断点判定都进 `DesignSystem.swift`；`RemoteKit` 侧的自定义 `Layout` 保持纯函数可测。
5. **可逆。** 先做不改变导航结构的项；分栏这类结构改动单独一轮，能单独回滚。

## 5 分期

| 期 | 内容 | 触及文件 | 风险 | 能拿到的证据 | 状态 |
|---|---|---|---|---|---|
| M1 | 宽度令牌与断点判定（纯数据 + 纯函数） | `DesignSystem.swift` | 低 | `swift test`（断点函数、令牌取值） | 已交付 c55f6df |
| M2 | 正文与长文本的行宽上限 | `SessionDetailView.swift`、`ToolCardView.swift`、`LogView.swift`、`TaskBoardView.swift`、`SquadsView.swift`、`SettingsView.swift`、`TopicThreadView.swift`、`QuestionCardView.swift` | 低 | 真机 402pt 截图（窄屏不回退）+ RemoteKit 侧 `ImageRenderer` | 已交付 76f8a17 |
| M3 | 固定常量表按档位参数化（含固定高、96pt 键列、结构化列宽、`draftProbeWidth`） | `DesignSystem.swift` 及其调用点 | 中：调用点多，逐处要核 | 同上 | 已交付 bbf58b4 |
| M4 | 名册/详情分栏（`NavigationSplitView`，regular 与 wide 启用，compact 行为不变） | `RootView.swift` 与各 tab 的栈 | **高：动导航骨架** | 只能静态审查 + 402pt 真机回归；宽屏未证明 | 已交付 e42bb4f |
| M5 | 板上多列（看板分栏，每列仍是 `List`，见 5.1） | `TaskBoardView.swift` | 中 | 同 M4 | 已交付 bbf58b4 |
| M6 | 证据与验收收口：截图矩阵、未证明清单、决策记录 | `docs/`、`.agents/notes/` | 低 | 见第 6 节 | 本轮收口 |

M1–M3 是"低风险高收益"，M4–M5 才动结构与语义，建议分两轮交付。

### 5.1 实际偏离与取舍

1. **M5 没有引入网格语义，改成看板分栏（每列仍是一个 `List`）。** 卡片的右滑启动与左滑归档由 `swipeActions` 提供，而它只活在 `List` 的行上；`LazyVGrid` 或 `ScrollView`+`VStack` 会让这两条动作静默失效，等于拿行为换版式。分栏要的是并置，不是网格。
2. **量测分成两层：tab 层决定分不分栏，列层供令牌。** 分栏判断必须在列存在之前就拿到宽度（否则不知道要不要分），而列里那张屏要按自己真正占的宽度排版（分栏后它比整屏窄）。所以 `TabLayout` 在自己的宽度上量一次只用来决定单列/两列，两个列再各自量一次供屏内令牌使用；窄屏上两次量到的是同一个数。
3. **`boardColumnWidth` 三档是 compact 不设限、regular 与 wide 都是 320。** 用真实内屏尺寸算：626 pt 减去两侧 16 pt 内边距只剩 594 pt，而两条 320 列加一个 8 pt 间距是 648 pt——**两条列放不满一屏，第二条会露出约四分之三**。露边本身就是「还能往右看」的提示，所以先不为了凑整改小列宽；等拿到 Duo 的真实渲染再定（候选是 292，正好两条整列）。这是有数字支撑的取舍，不是拍脑袋。
4. **卡片列落在 host 闭集之外时，宽屏不显示这张卡。** host 的 `BoardColumn` 本身就是闭集（backlog/todo/running/done/failed），列区按它遍历，闭集外的列没有地方落。这个行为在两档上一致，不为一个不可达的情形加第六列。
5. **整片为空时宽屏仍显示原来那条六因空态，不给五列各空一次。** 空态是在回答"为什么这块板是空的"，一条就够；五个"这列空着"会把那一句挤掉，而且五列各空一次读起来像五条错误。

取舍与放弃的备选见决策记录：[折叠形态按 pt 档位适配，不按设备型号](../.agents/notes/implemented/feature/2026-10-22-foldable-width-adaptation.md)。

## 6 验收矩阵与不可证项

| 视口（pt） | 来源 | 可证什么 | 现状 |
|---|---|---|---|
| 402 × 874 | 真机 iPhone 17 | 窄屏不回退；改动的每一屏截图 | 通道可用，本轮未跑（设备未连接，见下） |
| 内屏（展开，横向）：帧缓冲 2853×2007 px | Duo 模拟器实测 | 展开后两列是否真的分开、右列有没有占位 | **已证**：两列成立、右列显示「No session open」占位（`docs/evidence/duo-open-2853x2007.png`）。注意换算口径：按 @3x 算是 951×669 pt，而 apple.com 规格是 1878×2670 px（626×890 pt），两个比例并不一致——所以这块屏在 App 眼里的**逻辑宽度只能确定「≥600 pt」**（分栏门槛，实测成立），是否进 `wide`（≥900）无法从截图区分，不能拿 951 这个数当结论。详情列宽约 630 pt，故 640 的行宽上限在它上面基本不生效。 |
| 内屏 + 真会话（已配对） | Duo 模拟器 + 本机宿主 | 转录在详情列怎么排、行宽上限有没有生效、composer 落在哪 | **已证**：转录正文停在约 530 pt 的行宽里（详情列约 648 pt），640 的上限没被触发；composer 贴在详情列底部。`docs/evidence/duo-open-session.png` |
| 内屏 + 任务板 | Duo 模拟器 + 本机宿主 | 宽屏看板的过滤条与空态 | **部分证到**：过滤条一行铺开、板上 0 张卡时走的是六因空态；带卡片的看板分栏仍未证（宿主板上就没有卡片，chips 全 0）。`docs/evidence/duo-open-roster.png` 是配对成功后的名册 |
| 466 × 678（外屏） | Duo 模拟器实测 1398×2034 px @3x | 合盖态是否仍落 compact 档、单列有没有回退 | **已证**：仍是单列 + 悬浮 tab 胶囊，与真机 402 pt 同一套排版。见 `evidence/duo-closed-1398x2034.png` |
| 1024 × 768 | iPad 横屏 | regular/wide 档位行为 | 不可证（无运行时，无 iPad） |
| 1366 × 1024 | 上限压力 | wide 档位 | 不可证 |
| 任意宽度 | RemoteKit 视图在 macOS `ImageRenderer` | 纯布局断言（令牌、自定义 `Layout`、行宽上限） | 可证，但只覆盖 `RemoteKit` 内的视图 |

2026-10-22 复核 `xcrun devicectl list devices`，只有一行：iPhone 17（`00008150-001C225C3EBB401C`）状态为 `unavailable`（未连接）。所以 **M6 这一轮的窄屏回归截图没有跑**——上表的"通道可用"说的是真机这条通道存在，不是本轮已经跑过；要补，先把设备连上再按 `Remote/README.md` 的链路走。宽的几项照旧留在下面的未证明清单里。

**未证明清单（交付时必须原样写进报告）：** 带卡片的看板分栏（模拟器已配对，但本机宿主的板上就是 0 张卡，M5 的列体只证到空态与渲染不崩）、640 行宽上限真正生效的样子（详情列只有约 648 pt，上限没被触发）、展开/合盖时的手势动线、Live Activity 在折叠形态上的 Dynamic Island 表现、wide 档（≥900 pt）——Duo 任意姿态都到不了 wide。这些一律不算通过。

## 7 待确认

1. **证据路径（已定）**：用户 2026-10-22 决定走 Apple 官方的 Duo 模拟器，已装 Xcode 27.1 + iOS 27.1 运行时并跑通（见第 1 节末段与第 6 节）。真机 iPhone 17 仍是窄屏回归的通道，当日 `unavailable` 未跑。
2. **M4 分栏是否在本轮范围**：它动导航骨架，收益最大也最容易回退；建议单独一轮。
