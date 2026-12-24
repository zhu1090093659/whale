# Agent Note: 名册在跑数并入筛选行，chrome 回归两行

Status: implemented

## Problem

名册首屏顶部 chrome 区此前呈现为三行结构（设备行 / 筛选行 / 等待带）：
1. 第一行：设备芯片与会话计数；
2. 第二行：仅看运行筛选胶囊 `RunningFilterChip` 与右缘入口带；
3. 第三行：等待带 `attentionBand`，同时承载等待按钮与「N 运行中」在跑数。

每一行都被 44pt 的最小触摸目标（`DS.Metric.tapTarget`）在纵向上撑开。在 iPhone 17 真机（402pt 屏宽）上实测四段可见留白：
- 标题下缘 → 设备行：39.3pt；
- 设备行 → 筛选胶囊：33.0pt；
- 筛选胶囊 → 等待带：30.1pt；
- 等待带 → 列表首张卡片：34.7pt。

其中等待带上的「3 运行中」文字离上缘 30.7pt、离下缘 25.5pt，读起来极度像下方会话分组的节头，而它实际上并不标注那一组。其根本原因在于：当两个 44pt 触摸目标在纵向堆叠时，两行文字之间的物理与排版可见留白最少约为 33pt——在此几何下限下，单纯调小间距 token 永远无法收紧视觉节奏，只有减少物理行数才能收得动。

历史决策与关联：
- [2026-10-17-roster-chrome-rhythm.md](../feature/2026-10-17-roster-chrome-rhythm.md) 曾统一使用 \@ScaledMetric `chromeGap` 收紧间距，但未解决多行 44pt 目标堆叠的行数根因；
- [2026-11-01-roster-waiting-inbox.md](../feature/2026-11-01-roster-waiting-inbox.md) 引入等待带时，为避免会话状态变动破坏胶囊宽度契约，将「在跑数」与「等待会话」一同放入等待带，形成了第三行 chrome；
- [2026-11-02-roster-head-device-name-and-icon-pair.md](2026-11-02-roster-head-device-name-and-icon-pair.md) 移除了 `RosterControls` 的 `ViewThatFits` 死代码，确立了首行设备名与第二行筛选行的基本结构。

## Decision

本决策修改了 [2026-11-01-roster-waiting-inbox.md](../feature/2026-11-01-roster-waiting-inbox.md) 中关于在跑数承载位置的实现，使名册 chrome 从三行回到两行。核心改动如下：

1. **在跑数移入筛选行**：
   - 将在跑数字 `runningCountLabel` 移入筛选行第二段，紧贴在 `RunningFilterChip` 右侧（代码见 [Remote/App/SessionListView.swift:1516-1546, 1603-1621](../../../../ios/App/SessionListView.swift)）；
   - 在跑数画在胶囊外部，`RunningFilterChip` 自身 `fixedSize()` 的宽度契约完全保持不变，开关在激活与关闭两态同宽的保证未被破坏；
   - 筛选行中间的 `Spacer(minLength: DS.Space.s)` 吸收在跑数从 0 到有、以及字宽变化的全部宽度差，右侧紧凑图标带 `iconPair`（搜索与名册菜单）始终稳定贴紧全站 16pt 轨道（F1），位置分毫不动。

2. **等待带纯化为单按钮**：
   - 彻底删除等待带中的 `runningFact` 视图，移除原横向/纵向排布的 `ViewThatFits`（代码见 [Remote/App/SessionListView.swift:896-938](../../../../ios/App/SessionListView.swift)）；
   - 等待带的渲染条件收紧为仅在 `!inbox.isEmpty` 时出现；没有待处理事项时，整行完全不进视图树，版面保持纯粹的两行 chrome；
   - 有等待时，整行仅承载进入等待列表的单一按钮 `waitingFact`，外框撑满行宽并保留 44pt 最小高度（`minHeight: DS.Metric.tapTarget`），带内整行均为可点击命中区域；
   - 既有的无障碍标识 `roster-running-count` 随数字文本一同迁移至筛选行的 `runningCountLabel`，保持测试标识连续。

3. **纵向间距 Token 零改动**：
   - 全局纵向间距 token 一个未改：控制栏内部两段间距保持 `VStack(spacing: DS.Space.xs)`（4pt），chrome 内部节奏保持 `chromeGap = DS.Space.s`（8pt），节间距保持 `.listSectionSpacing(.custom(chromeGap))`（8pt）。留白的收紧完全由减行达成。

4. **无障碍字号下确定性折行**：
   - 当动态字号达到 `dynamicTypeSize.isAccessibilitySize` 且 `runningCount > 0` 时，在跑数整块折到 `RunningFilterChip` 下方形成两层，右侧两枚入口保持在第一层原位；
   - 该布局切换直接由 `dynamicTypeSize.isAccessibilitySize` 环境变量决定，不交给 `ViewThatFits`。因为在 `List` 容器行高未指定宽度的测量机制下，`ViewThatFits` 永远退化绘制最后一支（既有记录 [2026-11-02-roster-head-device-name-and-icon-pair.md](2026-11-02-roster-head-device-name-and-icon-pair.md) 在案），交给它会导致常规字号下错误常态化折行。

## Alternatives considered

- **只调间距不改结构**：保持三行结构不变，仅压缩组件 spacing 或添加负边距。落选：两行具有 44pt 触摸目标的控件在纵向堆叠时，受平台最小点击热区与文字基线约束，两行文字之间的可见空气极限约为 33pt。只要行数不减，间距永远无法在视觉上收拢。
- **把数塞进芯片胶囊**：把运行中数字做进 `RunningFilterChip` 胶囊内部（如「在跑 3」对「全部」）。落选：旧记录 [2026-11-01-roster-waiting-inbox.md](../feature/2026-11-01-roster-waiting-inbox.md) 已明确否决。这会破坏胶囊开/关两态等宽的几何契约，当会话开始或结束时胶囊宽度抖动，会推动其右侧的一切元素发生重排。
- **让等待带只在有在跑数时高度自适应**：保留等待带，但在仅有在跑数时自适应压缩高度。落选：这会导致在跑会话状态一变（例如全部会话结束），等待带高度发生突变，下方所有会话行剧烈跳动，破坏列表滚动与视觉稳定性。
- **交由 `ViewThatFits` 折行**：通过 `ViewThatFits` 自适应并排与折行。落选：SwiftUI `List` 测量机制传入未指定宽度，`ViewThatFits` 在此场景下永远只画最后一支（退化分支），导致默认字号下也始终被折成两行，掩盖正常排布。

## Consequences

- **结构与视觉收紧**：chrome 从三行回到两行，消除了被误当成下方节头的漂移数字。
- **实测与对齐数据**：
  - iPhone 17 真机（402pt 屏宽）：J1 实测 32.3pt（与基线逐字相同）；胶囊与在跑数字文本墨迹垂直中心差仅 0.25pt；内容盒边距 16.0pt 未动；等待带出现时的位置与高度与基线逐像素完全相同（等待带宽度右端由 176.3pt 收敛至 111.0pt）；
  - iPhone 17 真机 402pt 无等待态：J2 31.7pt，|J2−J1| = 0.6pt；
  - iPhone Duo（466pt 宽度，无等待带状态）：实测 J1 33.7pt、J2 31.7pt，两者差值绝对值 |Δ| = 2.0pt，踩在公差上限通过验收；
  - 辅助功能最大字号（AX）：在跑数整块折到芯片下方，文字不截断、不重叠，两枚右缘入口依然稳定贴紧右轨。
- **附带行为变更**：
  - 当筛选行被全局搜索框顶替时，在跑数随之不绘制（在旧行为中因其位于等待带，搜索时依然可见）。这一表现符合搜索时让位全局过滤的交互语义。
- **未证明边界**：
  - 402pt AX 帧：真机无线调试通道下 `devicectl` 拒绝了 `-UIPreferredContentSizeCategoryName` 参数注入，真机动态字号未直接截图；
  - 等待带 44pt 命中高度：UI 自动化用例中未设立显式尺寸断言，仅由代码实现与前后逐像素比对论证。
