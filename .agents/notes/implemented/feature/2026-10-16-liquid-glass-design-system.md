# Agent Note: 外观走一套设计令牌，一个区域只叠一层玻璃

Status: implemented

## Problem

`Remote/App/` 的六个视图各写各的外观：颜色是页面内联字面量（`Color.orange.opacity(0.12)`、`.green.opacity(0.2)`），
圆角 8 与 10 混用，同一语义角色（链接状态、失败条、图标按钮）在四个文件里各实现一遍。
契约与五张图见 [ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md)，本记录只写取舍。

## Decision

**令牌只有一个家**：`Remote/App/DesignSystem.swift` 的 `DS` / `DSColor` / `DSStatusRole` / `DSGlassRole`
加一组共享组件。视图不再出现裸字面量；玻璃只经 `.dsGlass`，圆角只经 `DS.Radius`，间距只经 `DS.Space`，
命中区只经 `DS.Metric.tapTarget`。

**一个区域只叠一层玻璃。** 顶部状态条整条是 `.chrome` 玻璃，条内的三个图标按钮是**普通按钮**——
它们保留 44×44 命中区与 `accessibilityLabel`，但不加 `.glassEffect`。`DSIconButton` 因此默认不上玻璃；
需要独立玻璃按钮的位置（阶段 2 的输入条）由调用方显式 `.dsGlass(.control, …, interactive: true)` 包一层。

**报错不透明、且进 chrome 流。** `DSBanner` 用不透明的 tint 实底（`dangerField` / `accentField` / `warningField`），
被插进 `safeAreaInset` 的 VStack 里，出现时把内容一起下压，而不是浮在正文之上。玻璃 banner 被否掉。

**颜色按用途分强度。** 当文字用的令牌两种外观都 ≥4.5:1，只当图形用的（状态点、字形、胶囊底）≥3:1。
`ok` / `neutral` 的图形色在浅色下只有 3.17 / 3.06，所以另开 `okText` / `neutralText` 供徽章文字使用。
主按钮填 `accentFill`（两种外观同一个值）＋白字 5.09:1，不用会随外观变浅的 `accent` 直接填充。

**状态条是单行。** 一行：18pt 固定槽位的状态标记 + `live · paired dev_…` + 右侧三个图标按钮。
`aligning` 时槽位里的点换成小 `ProgressView`，槽宽不变，标签不位移——不需要预留任何宽度给 "re-syncing"。

**chrome 挂在每个屏幕的内容上，不挂在 `NavigationStack` 上**（`dshChrome()`，定义在 `RootView.swift`）。
iOS 26 上栈级 `.safeAreaInset(edge: .top)` 的内容**画在导航栏之上、并不把它推下去**，于是导航大标题、
inline 标题、工具栏项与推入屏幕的**返回按钮**全被玻璃面板盖住：14:41 的名册帧里圆形工具栏按钮被压掉一半，
16:04 的详情帧里返回按钮同样半截、标题只在玻璃下透出。改成 `dshChrome()` 后两者都完整可见。
`StatusHeader` 的两个 sheet（Pairing / Log）随修饰器一起走，已用 Device Hub 的 AX 投影点开验证。

**部署目标从 iOS 18.0 提到 26.0，单条代码路径。** 唯一真机是 iPhone 17（`iPhone18,3`，出厂 ≥ iOS 26），
提升不影响任何现有设备；不写 `if #available` 分叉，外观代码只有一份。

## Alternatives considered

- **两行状态条**：面板高度 100pt 起，放不进窗口顶部安全区与大标题之间（实测 iPhone 17 上大标题顶边在 128.3pt，
  安全区底边约 62pt，可用高度只有约 66pt）。单行面板实测 44.0pt 高、底边 113.3pt，留 15.0pt 余量；
  375pt 宽（iPhone SE 3 代）上底边 72.5pt、大标题顶边 92.0pt，留 20.0pt。（这两个数字量自栈级 inset 那版结构，
  结论在逐屏 chrome 版上复核仍成立：面板高 44–45pt。）
- **状态条挂在 `SessionListView()` 上**：`navigationDestination` 推入的是另一个视图，状态条与 banner
  会在会话详情页消失，而顶部注释承诺 "a header that always states the link" 在每个屏幕成立。**否决。**
- **状态条挂在 `NavigationStack` 外层**（曾采用，随后被设备实测推翻）：栈级 inset 在 iOS 26 上画在导航栏
  *之上*，把标题、搜索抽屉与返回按钮一起盖掉（证据见上）。改为把 `dshChrome()` 交给每个屏幕自己应用；
  代价是 push 转场时两张屏幕的玻璃条各自随页面滑动，判定为可接受。
- **为 `re-syncing` 预留 88pt 固定槽位**：为一句 11pt 文字永久占掉 88pt，也把面板顶出了可用高度。改用槽内替换标记。
- **`DS.Type`**：Swift 直接拒绝（`type member must not be named 'Type'`）。改名 `DS.Typography`。
- **`DSEmptyState` 存 `@ViewBuilder` 闭包**：Swift 6 严格并发下报错，改泛型参数 `DSEmptyState<Actions: View>`。

## Consequences

- 阶段 2 的三个写者必须照 `DesignSystem.swift` 的落地签名写；`DS.Type`、两行状态条、玻璃 banner 都不可用。
- `DSGlassRole.banner` 被删除：留着它只会招来第二次违规。
- `Remote/App/PairingView.swift`、`LogView.swift`、`RootView.swift`（`OriginView`）里各有一份等价的
  `sectionLabel`/`field`/`divider` 页面私有实现。判定为 **warn R2**、不阻断：`DesignSystem` 里并无该组件可克隆，
  被复制的是一套由令牌拼出的几何；提升为 `DSField` 会在一轮内跨三个归属者改动，收益是纯维护性的，推迟。
- 未证明（截至本次交付）：Reduce Motion 开时的任何渲染（`xcrun simctl` 无法注入）、搜索框**有文本**与
  "筛选命中/无命中"的真手势渲染（本机没有 Simulator.app，Device Hub 不转发合成键盘事件）、
  配对/连接两个 sheet 在最终树上的渲染（Log sheet 已用 Device Hub 的 AX 投影验证呈现）、
  审批卡与 re-syncing 条的渲染（需要 host 侧事件）、Scanner 相机分支（模拟器 `isSupported == false`）、
  VoiceOver 全流程、真机手势与触感、滚动帧率、动画中间帧。
- 已知缺陷（本次发现，属 `session-list` 的文件）：冷启动时 `.task` 在链路还是 `connecting` 时调
  `refreshSessions()`，该调用因 `!isLive` 直接返回且**再无重试**，于是名册显示 0 行并谎称
  "The host answered, and its session roster is empty"（host 上实有 834 个会话；日志里没有任何
  `m=session.list` 帧）。修法：链路转为 live 时补一次名册刷新。
