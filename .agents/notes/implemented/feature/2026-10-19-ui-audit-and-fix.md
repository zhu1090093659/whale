# Agent Note: UI/UX 审计后的全量修复（26 条发现、四条结构性根因）

Status: implemented
日期：2026-10-19

## Problem

审计（[ui-audit-2026-10-19](../../../../docs/ui-audit-2026-10-19.md)）在 72 帧截图、代码只读扫描与现有 UITest 几何三通道上证出 26 条发现，收敛为四条结构性根因：

1. 导航栏右簇没有容量上限：三枚图标 + 状态点吃掉 164pt（`root bar` print 原文），会话标题被压成 6 字 + 第二行 id。
2. 设计系统组件不是唯一出口：图标按钮 7 份私有实现、徽章缺计数槽、状态标记 3 个尺寸、折叠箭头 6 份实现。
3. 状态色槽位不全：7 处在调用点用 `opacity` 由角色色现算，连 DS 自己的 banner 与 badge 也在其中。
4. 说明性机器文案没有归属：18 段机制解释把 `session.prompt`、`agents.v1`、`unknown-method` 当名词写进正文。

用户在同一轮授权：全量修复 26 条、做四步视觉语言重做、为 fail 项补 XCUITest 断言、允许加 DEBUG 驱动参数。

## Decision

**先修地基，再修屏幕，最后用断言把判据钉住。** 分七个子工作流，文件互不重叠：

- 地基（`DesignSystem.swift`）：新增状态色槽 `tintBorder/badgeFill/disabled/onAccentMuted`；`DSIconButton` 读 `@Environment(\.isEnabled)` 并接 `tint`；`DSBadge.count`；`DSStatusDot.Size`；`DSFoldChevron`、`DSMetaLine`、`DSTargetList`；六个具名字号档；`DS.Motion.softCross`；几何令牌带 file:line 注释。
- 屏幕三层（外壳/名册/看板、会话页/输入条/问题卡、Agents 族/任务详情/设置）各自把发现落到地基 API 上。
- 两条既有测试按新结构改写；新增 `AuditRegressionUITests`，一条发现一条用例，失败时打印实测 frame。
- 两个 DEBUG 参数（`-WhaleOpenLog`/`-WhaleOpenScanner`）把原先"只能点按"的两屏变成可复跑证据。

四条量测契约：右簇 ≤2 且标题可用宽 ≥180pt；内容左右缘 16±1pt；深色 60–200 灰度占比 <15%；单屏 ≤3 档字号、`Text("·")` 与用户可见协议名归零。

## Alternatives considered

- **逐条打补丁而不修地基**：被否。F7/F8/F9/F10 共享同一根因，逐条修会让 7 份图标按钮变成 7 次改样式。
- **把会话 id 从界面删掉**（F19 的极端读法）：被否。id 上屏是记录在案的决策（名称重复，id 用来消歧，见 [ui-liquid-glass-audit](../../../../docs/ui-liquid-glass-audit.md) F3）。做法改为降权：tertiary + 等宽，放在标题第二行。
- **保留玻璃铺在问题卡与审批卡上**：被否。深色下它把整屏 52.9% 的像素抬进 60–200 灰度（浅色同帧 3.0%），大面材质读起来比正文还亮。玻璃只剩 composer 与 sheet。
- **芯片条继续用横滚**：被否。出屏的 `board-filter-archived` 右缘 496pt、XCUITest 连命中点都算不出来；改成换行布局后六枚芯片最右 207pt，全部可点。
- **保留两枚 52pt 浮球**：被否。浅色压在正文上、深色压在待答卡的按钮区上。改成 transcript 与 composer 之间的一行 44pt 控件。
- **为"减少动效"整段去掉过渡**：被否（F15）。两条分支同走 `softCross`。

## Consequences

- 会话页常驻少 44pt（控件行让位），审批卡改为 transcript 顶部 overlay：不再改滚动视口 frame，代价是最旧一行可能被顶端覆盖。
- 待答卡改成"一次一张 + 计数与切换"：两张卡叠加时上面那张卡头滚出视口的场景消失，代价是第二张要一次点按才看到。
- 轨道统一把名册从 32.7pt 拉到 16.0pt：行内容直接坐在分组卡边缘上，第二层 16pt 内缩取消。
- 死代码按 YAGNI 清掉：`SessionBarControl`、`titleWidthFraction`、`floatingControl`、`Radius.floating`、`metaLarge`、`panelTitle`、`scrollPin`、`DSIconButton.isOn/systemImageWhenOn`、`DSStatusDot.Size.inline`。
- **本轮未闭合的证据**：模拟器（`Wordbook Demo`）与它的运行时在本轮中途被删除，仓库改为只用真机验收；因此**修复后的截图矩阵没有重拍**，两处改写过的既有测试（`RootBarUITests` 看板用例、`SessionHeaderUITests` 整套）只做到编译通过、未取得复跑结果。`AuditRegressionUITests` 六条用例在模拟器上全绿（几何原文见审计报告 §9）。
