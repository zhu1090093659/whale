# DSHRemote · UI/UX 与 Liquid Glass 改造计划

状态：已与用户确认（2026-10-16），本文件是这次改造的决策载体、冻结契约与验收基线。
判据全部落在**可复核证据**上：编译器输出、模拟器渲染截图、KFL 扫描/审计结论。

## 1. 目标与范围

把 `Remote/App/` 的 6 个视图从"系统默认外观"改造成**以 DeepSeek 蓝白为品牌基调、把 iOS 26 Liquid Glass 用在控制层**的原生观感，并修掉纯展示层的 UX 硬伤。

**在范围内**：`Remote/App/*.swift`、`Remote/project.yml`（部署目标 + 重新生成工程）。
**不在范围内**：`Remote/Sources/RemoteKit/**`（协议核心，一行不动）、host 适配包、协议、`App/Info.plist` 语义、任何新依赖、任何第三方 UI 库。

## 2. 已敲定决策（不可变量）

| # | 决策 | 为什么 | 推翻条件 |
|---|---|---|---|
| U1 | 部署目标 `iOS 18.0 → 26.0`，**单条代码路径**，不写 `if #available` 外观分叉 | 唯一真机是 iPhone 17（`iPhone18,3`，出厂 ≥ iOS 26），提升目标不损失任何现有设备；分叉会让外观代码翻倍 | 出现必须支持的 iOS 18–25 设备 |
| U2 | **玻璃只铺控制层**：导航/工具栏、顶部状态条、输入条、审批卡、sheet 表面；会话行与 transcript **保持实底** | Apple 对 Liquid Glass 的定位就是"浮在内容之上的控制层"；850 行长列表逐行玻璃会同时输掉可读性与滚动性能 | 用户明确要求满屏玻璃 |
| U3 | 配色锚定**仓内已有的 DeepSeek 蓝白**，不新造调色板 | `~/code/dsh-web/satellites/dsh-skins/src/core/custom-theme.ts:23-34` 就是本项目自己的权威来源 | palette 源文件本身变更 |
| U4 | 含纯展示层 UX 修正（搜索 / running 筛选 / 相对时间 / 不再截掉 id 尾部 / 对齐 / 命中区 / 无障碍标签） | 850 个会话不可检索、id 被截成 `session-eaf7fd74-9` 是这个 App 当前最大的可用性缺陷；KFL 的 L1/L4 本就把它们算作验收项 | 用户要求行为零改动 |
> U3 的配色锚点（DeepSeek 蓝白）已被 [2026-10-18 浅蓝/白重录](../.agents/notes/implemented/feature/2026-10-18-whale-light-blue-reskin.md) 取代，其取值表又由 [2026-10-18 品牌蓝重录](../.agents/notes/implemented/feature/2026-10-18-brand-blue-reskin.md)（`#6FA5E0` + 纯白）取代；本文件其余各项仍是冻结基线。

> **取代（2026-10-26）**：§4.1 与 §5 的对应几行已按现状改写——全局内容轨道改用 `DS.Metric.contentInset` 这一个拼写（原先两个拼写并存的转写已删），`Radius`、`Motion`、`DSBanner.Kind` 与 `DSGlassRole` 各删掉了从未被选中过的一档；`DSGlassRole` 只留 `.control`（§4.2 与 §5 有名分）与 `.composer`（全仓唯一的 `.dsGlass` 调用点）。被删名字的完整清单、改前改后的逐行对照、代价与被否掉的备选，全部在[设计系统里没人选中的档位](../.agents/notes/implemented/simplification/2026-10-23-design-system-tiers-nobody-picks.md)。§2 的 U1–U4 一个字没动：玻璃仍只铺控制层——删掉的是"这里可以放玻璃"的空占位，不是已经铺上去的面。

## 3. 事实基线（2026-10-16，实测）

- 构建链：Xcode 27.0（27A266a），本机唯一模拟器运行时 iOS 27.0，`xcodegen` 2.45.3 已装且 `Remote/project.yml` 声明为工程事实来源。
- `DSHRemote.xcodeproj/project.pbxproj` **逐文件列举**源文件（非 synchronized group）→ 新增 `.swift` 必须 `xcodegen generate` 重新生成。
- host 桥活着：`http://127.0.0.1:19387/remote-bridge/pair/token` 返回 200，`docs/evidence/2026-10-16/2026-10-16-parent-acceptance-ios.png` 证明模拟器上能看到 **850 个真实会话**。
- 改造前 0 处 Liquid Glass API；颜色全是页面内联字面量（`Color.orange.opacity(0.12)`、`.green.opacity(0.2)`、`.blue/.purple/.teal`）。
- SDK 事实（`iPhoneOS27.0.sdk` 的 `SwiftUICore.swiftinterface`），全部 `@available(iOS 26.0, *)`：
  `glassEffect(_:in:)`、`GlassEffectContainer(spacing:content:)`、`Glass.regular/.clear/.identity`、`Glass.tint(_:)/.interactive(_:)`、
  `glassEffectID(_:in:)`、`glassEffectUnion(id:namespace:)`、`glassEffectTransition(_:)`（`.matchedGeometry/.materialize/.identity`）、
  `.buttonStyle(.glass)`、`.buttonStyle(.glassProminent)`、`.backgroundExtensionEffect()`、`.scrollEdgeEffectStyle(_:for:)`。

## 4. 五张图

### 4.1 对齐图（L1）

一条全局内容轨道：**左右内边距统一 `DS.Metric.contentInset = 16`**，所有屏幕的所有元素以此为唯一锚点。

| 位置 | 轨道 | 现状缺陷 |
|---|---|---|
| 顶部状态条第一行 | 状态点占**固定 18pt 槽位**（x=16），其后标签起始 x=34 | 现在点 x=44、标签 x=76、第二行文字 x=39 → **三条互不对齐的左边缘** |
| 顶部状态条第二行 | 文字起始 x=34，与第一行标签同一轨道 | 与第一行差 5pt |
| 图标按钮组 | 尾缘对齐 x=width-16，每个命中区 44×44，字形居中于同一中心线 | 现在两个按钮 30 级字形、无稳定命中区 |
| 会话行 | 标题与元信息同一起始 x=16 | 已经对齐，保留 |
| transcript 行 | 作者标签与正文同一起始 x=16，行内 padding 统一 `DS.Space.m` | 已对齐，保留 |
| 输入条 | 字段起始 x=16，发送按钮尾缘 x=width-16 | 已对齐，保留 |
| 面板/卡片 | 圆角来自 `DS.Radius`，不出现页面私有圆角值 | 现在 8 / 10 混用 |

**稳定占位**：`running` 徽章、`re-syncing` 指示、错误 banner 出现/消失不得改变相邻元素的几何（用固定槽位或 overlay，不用条件插入挤压）。

### 4.2 组件图（L2）

| 语义角色 | 唯一负责组件 | 现状 |
|---|---|---|
| 链接状态点 + 标签 | `DSStatusDot` | `Circle().fill(indicator)` 内联在 `StatusHeader` |
| 状态徽章（running 等） | `DSBadge` | 内联 `Text("running").background(Capsule())` |
| 失败/通知/重同步条 | `DSBanner(kind:)` | `FailureBanner`、`AlignmentBanner` 两个各写一遍 |
| 图标按钮 | `DSIconButton` | 3 处裸 `Button { Image(systemName:) }` |
| 控制层玻璃表面 | `.dsGlass(_:cornerRadius:interactive:)` | 不存在；现在是 `.background(.bar)` |
| 内容层实底表面 | `.dsContentSurface(_:)` | 现在是 `Color.gray.opacity(0.12)` 等 6 种内联 |
| 空态 | `DSEmptyState` | `EmptyStateView` 一处 |
| 主/次/破坏性按钮 | `DSActionButton(role:)` | `.borderedProminent` / `.bordered` 混用、`controlSize` 各异 |
| sheet 根骨架 | `DSSheetScaffold` | 4 个 sheet 各写一遍 `NavigationStack` + Close 工具栏 |

复用不完整的判定：同一个角色出现两种高度、间距、hover/焦点、动画或状态反馈，且没有命名变体解释差异 → 违规。

### 4.3 动效图（L3）

| 触发 | 起点 | 进入 | 退出 |
|---|---|---|---|
| 错误 banner 出现/清除 | 顶部状态条下沿 | 从该上沿下移 + 淡入，`DS.Motion.enter` | 反向回到同一上沿 + 淡出，动画结束才卸载 |
| 审批卡出现/决策完成 | 其自身顶边（`transformOrigin: .top`） | 淡入 + `scale(0.98→1)` | 反向，动画结束才卸载 |
| sheet 呈现/关闭 | 底部 | 系统 sheet | 系统（已是对称的） |
| 玻璃元素合并/分离 | 参与元素 | `GlassEffectContainer` + `glassEffectID` + `.matchedGeometry` | 同一对（`.matchedGeometry` 负责回程） |
| 链接状态变化 | 原地 | `DSStatusDot` 内字形 `contentTransition` + 颜色 `DS.Motion.stateChange` | 状态变化无"退出"，只做原地交叉 |
| running 徽章开/关 | 原地 | 淡入 + `scale 0.9→1` | 反向 |
| 搜索/筛选切换 | 原地 | 仅透明度（不位移，避免列表跳动） | 反向 |
| 列表插入行 | 原地 | 透明度（交给 List 自身） | 同 |
| transcript 追加 | 底部 | 透明度 + `y: 8→0` | 同（重置基线时反向） |

**Reduce Motion 开**：去掉全部位移与缩放，只保留极短透明度过渡；布局与焦点连续性不变。

### 4.4 层次图（L4）

| 级别 | 内容 | 字号角色 | 字重 | 颜色角色 | 间距 |
|---|---|---|---|---|---|
| L1 主任务 | 会话名、message 正文 | `.body` / `.headline` | regular / semibold | `onSurface` | 与其 L2 间距 `DS.Space.xs` |
| L2 次 | 链接状态标签、行内元信息（相对时间、running）、transcript 作者 | `.footnote` / `.caption` | medium | `secondaryLabel` / `accent`(你) | 与 L1 紧邻 4–6pt，与下一组 ≥ `DS.Space.l` |
| L3 支撑 | 会话计数、origin、token 说明、日志行 | `.caption` | regular | `tertiaryLabel` | 组间 `DS.Space.xl` |
| L4 上下文 | 帮助文案、"发送已禁用"的原因说明 | `.caption2` | regular | `tertiaryLabel` | 依附被解释对象 |

现状缺陷：导航大标题 `Sessions` 与顶部状态条两个"页首"元素互相争夺第一视线；会话 id 用等宽 body 与正文同级；时间戳与标题同为 L2 却字重相同。

### 4.5 颜色角色图（L5）

来源：`dsh-skins/src/core/custom-theme.ts`（light `#4d6bfe / #f7f8fa / #262626`，dark `#7c91ff / #171719 / #f3f3f3`）。

| 角色 | light | dark | 用途 |
|---|---|---|---|
| accent（品牌/主操作） | `#4d6bfe` | `#7c91ff` | Send / Pair / Allow once、选中态、焦点环、"你"的作者标签 |
| accentSoft | accent @ 10–12% | 同 | 玻璃 tint、选中行底 |
| heat1–heat4 | accent 的四级坡度（2026-10-29） | 同 | 用量热力图的格子；0 级用 surface2 的底槽 |
| supporting（次强调） | `#5b6478` | `#9aa6bf` | 工具调用/工具结果；推理复用同色系但换字形区分 |
| background base | `#f7f8fa` | `#171719` | 应用画布 |
| surface1 / surface2 | `#ffffff / #f1f3f7` | `#1f1f22 / #26262a` | 内容层实底（transcript 气泡、列表行浮底） |
| separator | `#e3e6ec` | `#33333a` | 分隔线 / 玻璃描边 |
| onSurface | `#262626` | `#f3f3f3` | 正文 |
| secondary / tertiary label | 55% / 35% onSurface | 同 | L2 / L3 |
| ok（running/已连接） | `#12a150` | `#3ecf8e` | 仅用于有界徽章与状态点 |
| warning | `#b7791f` | `#e0a83a` | 重同步、审批 |
| danger | `#d92d20` | `#f97066` | 错误、Reject、断链 |
| neutral | `#8a8f98` | `#7c828c` | idle/closed |

规则：大面积一律低饱和；高饱和只出现在有界徽章、主按钮、状态点。**不允许不同色相之间的强渐变**；画布微渐变只在 accent 同色系内、饱和度受限，且必须保证正文对比度 ≥ WCAG **AA（4.5:1）**。状态**不得只靠颜色**：每个语义状态同时带字形或文字。

## 5. 冻结契约：`Remote/App/DesignSystem.swift`（新建，唯一外观事实来源）

命名与语义在此冻结；**具体签名以阶段 1 落地的实现为准**，阶段 2 的任务书逐字引用实际签名。

```swift
enum DS {                      // 令牌
  enum Space  { xxs=2, xs=4, s=8, m=12, l=16, xl=24, xxl=32 }
  enum Radius { chip=10, card=14, panel=20 }
  enum Metric { contentInset=16, tapTarget=44, statusSlot=18, iconGlyph=17,
                rowMinHeight=56, hairline=1 }
  enum Motion { enter, stateChange }   // 见 4.3；内部按 reduceMotion 分支
  enum Type   { l1, l1Title, l2, l3, l4 }     // 见 4.4 的字号角色
}

enum DSColor { /* 上表每一行一个 static let，light/dark 自适应 */ }
enum DSStatusRole { ok, running, warning, danger, neutral, accent }   // 每个角色带 color + symbol

extension View {
  func dsGlass(_ role: DSGlassRole, cornerRadius: CGFloat, interactive: Bool = false) -> some View
  func dsContentSurface(_ radius: CGFloat = DS.Radius.card) -> some View
  func dsCanvas() -> some View        // 画布底色（含受控微渐变）
}

struct DSStatusDot  { init(role: DSStatusRole, label: String, showsLabel: Bool = true) }
struct DSBadge      { init(text: String, role: DSStatusRole, systemImage: String? = nil) }
struct DSBanner     { enum Kind { failure, notice }; init(kind: Kind, text: String) }
struct DSIconButton { init(systemImage: String, accessibilityLabel: String, action: () -> Void) }
struct DSEmptyState { init(systemImage: String, title: String, detail: String, @ViewBuilder actions: () -> some View) }
struct DSActionButton { enum Role { primary, secondary, destructive }
                        init(title: String, role: Role, systemImage: String? = nil,
                             isLoading: Bool = false, action: @escaping () -> Void) }
struct DSSheetScaffold<Content: View> { init(title: String, @ViewBuilder content: () -> Content) }
```

约束：
- 玻璃只经 `.dsGlass`，圆角只经 `DS.Radius`，间距只经 `DS.Space`，命中区只经 `DS.Metric.tapTarget`。
- 图标只用 SF Symbols（`Image(systemName:)`），同一个语义动作全 App 同一个符号。
- `DSEmptyState` 的 `actions` 用 `@ViewBuilder` 而非闭包，避免转义闭包在 `Sendable` 下报错（Swift 6 严格并发）。
- 组件不得依赖 `RemoteKit` 类型（`LinkState` 等由调用方映射到 `DSStatusRole`），以保持设计系统可复用。
- 玻璃容器：同一屏内多个玻璃元素共用一个 `GlassEffectContainer` + 一个 `@Namespace`；需要合并/形变的元素挂 `glassEffectID`。

## 6. 文件归属与阶段

同一份工作树里并行写入，**每个文件只有一个写者**。

**阶段 1（串行，单写者 `glass-foundation`）**
- 新建 `Remote/App/DesignSystem.swift`
- 改 `Remote/App/RootView.swift`（应用外壳、`StatusHeader`、`OriginView`）
- 改 `Remote/project.yml`（26.0）并 `cd Remote && xcodegen generate` 重新生成已提交的工程
- 产出：可编译 + 一次模拟器构建通过 + 落地后的真实 API 签名清单

**阶段 2（并行，三个写者，文件互不重叠）**
- `session-list` → `Remote/App/SessionListView.swift`
- `session-detail` → `Remote/App/SessionDetailView.swift`
- `pairing-sheets` → `Remote/App/PairingView.swift` + `LogView.swift` + `ScannerView.swift`

**阶段 3（调度者）**：构建、装载、逐状态截图取证、KFL 判定、按证据回派修复。

纪律：任何 teammate **不得执行 git 命令**（同一索引会争用），提交由调度者按文件显式暂存完成。构建一律用各自的 `-derivedDataPath build/dd-<name>`，不安装到模拟器。

## 7. 验收矩阵与证据

矩阵（iPhone-only 工程，故按 iPhone 形态覆盖；web 视口矩阵不适用）：

| 维度 | 取值 |
|---|---|
| 设备 | iPhone SE 第 3 代（375×667，最小可用宽度）、iPhone 17（常规） |
| 外观 | 浅色 / 深色 |
| 字号 | 默认 / accessibility XXXL（等效 200% 放大） |
| 动效 | Reduce Motion 关 / 开 |
| 屏幕 × 状态 | SessionList：已连接+850 会话 / 已连接+空 roster / 未连接 / 搜索命中 / 搜索无结果 / running 筛选开 / 筛选关<br>SessionDetail：空 transcript / 流式输出中 / 工具调用+结果 / 审批卡在场 / re-syncing / 未连接（发送禁用）/ 超长单行不截断<br>Pairing：未配对 / 已配对 / token 为空 / 有 result<br>Origin：正常 / 非法输入报错<br>Log：有内容 / 无内容<br>Scanner：本机不支持时的 ContentUnavailable 路径 |

证据要求：
1. `xcodebuild` 成功；`cd Remote && xcrun swift test` 全绿；无新增警告（逐条列出警告对比）。
2. 每个矩阵单元一张 `xcrun simctl io <udid> screenshot`，存 `docs/evidence/`，命名 `ui-<日期>-<屏幕>-<状态>[-dark|-axxxl|-reducemotion].png`。
3. KFL 判定：`node scripts/kfl.mjs scan Remote/App`（代码级线索）+ 人工核对渲染截图；每条结论给 规则 id / 文件:行 / 观测 / 期望 / 最小修法。
4. 明写 **未证明** 的条目（例如滚动帧率、真机手势与触感、VoiceOver 全流程朗读），不算作通过。

## 8. 收尾

- 提交：按文件显式暂存（`DesignSystem.swift`/各视图/`project.yml`/pbxproj/`docs/**` 分开提交），不 `git add -A`，不推送。
- 清理：本次创建的多余模拟器、临时 DerivedData 目录、临时脚本与截图中间物在交付前删除并复核残留计数；只保留 `docs/evidence/` 下被交付文档引用的截图。
