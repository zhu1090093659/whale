# Agent Note: 输入框按高度封顶并滚动，不再裁掉草稿

Status: implemented

## Problem

截图反馈：面板里有附件 chip、草稿超过五行时，草稿第一行被输入框顶边裁掉，且文本没有滚动到光标。

原因在两处。第一，[`TextField(axis: .vertical)`](../../../../ios/App/SessionDetailView.swift) + `lineLimit(1...5)` + `minHeight` 的纵向文本框在被布局压缩时是**裁剪**，不是滚动，而且它会保留上一次的 offset —— 所以 chip 一出现，第一行就停在顶边之外。第二，封顶高度本身算错了：用 `font.lineHeight` 推出的五行是 101 pt，而文本框里一行的行盒是 22.0 pt，五行 110 pt，实测差 9 pt —— 第五行正好被裁掉这 9 pt。

## Decision

[ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 里新增 `ComposerDraftField`（`UITextView` + `UIViewRepresentable`），三条不变量由它自己决定，不再由布局推断：

1. **高度是量出来的。** `sizeThatFits` 用与绘制同一个 TextKit 1 引擎把草稿排一遍，取行盒高度与每行的累计下沿：高度 = 文本高 + 上下 inset，钳在「一行」与「N 行 × 行盒」之间（普通尺寸 N=5，无障碍尺寸 N=3）。封顶是高度，不是截断：超过就到文本框内部滚动。行盒高度用 `layoutManager` 量一个 `"Ag"` 得到，不用 `font.lineHeight` —— 上面那个 9 pt 就是这两者的差。
2. **布局变化不动视口，只有输入动视口。** `layoutSubviews` 只做两件事：装得下就回到顶部（offset 归零），装不下就只把 offset 钳进 `[0, content − bounds]`。光标可见性由 `revealCaret()` 负责，只在文本或选区变化时调用，并且自己算目标 offset（`caretRect(for:)` 在内容坐标系里），**不用 `scrollRangeToVisible`**：它读的 `contentSize` 落后刚键入的一个字符，实测视口停在光标之前一行（off=54，应为 66）。附件 chip 增删因此不会滚动草稿。
3. **占位符是兄弟节点，不是画出来的。** 只在 `draft.isEmpty` 时存在于 ZStack 里，位置由 `ComposerDraftField.textInset` 给出，与文本框首行的 inset 同源。最初把占位符画在 text view 的 `draw` 里，渲染证据显示滚动后那些像素留在文本上（压在第三、四行），所以改成不滚动的一侧。

另外三处小决定：composer 整体加 `.layoutPriority(1)`，页面被键盘压缩时由 transcript 承担；无障碍尺寸封顶 3 整行（一行约 63 pt，五行会吃掉整屏，发送键会被挤出屏幕）；DEBUG 下把视口几何（高、首行、顶行被切多少、光标是否整行可见、行数、offset）写成一条隐藏的 `Text`（`ComposerDraftProbe`），供 UI 测试断言几何 —— 截图读不出「高度停止增长」这类判据。

## Alternatives considered

- **保留 `TextField`，只把 frame 固定成封顶高度。** 最小改动，但文本框被压时不滚、只裁，缺陷原样保留。
- **用 `font.lineHeight` 算封顶。** 差 9 pt，实测第五行被裁；这就是缺陷本身的量。
- **`scrollRangeToVisible` 保光标可见。** 一次实测红：`contentSize` 滞后一个字符，视口停在光标上一行。
- **让顶行永远是整行。** 上下 inset 计入内容高度，内容滚到底时顶行必然被切一半；要顶行整行就得让底部留白或改 inset 结构，代价比收益大。改为断言「未滚动时 cut=0」和「滚动时光标整行可见」，滚动窗口边缘的半行与系统文本框一致。
- **给 UI 测试暴露常规可访问性值。** 会把字段的 `value` 占掉（现有用例断言它就是草稿），故用独立的隐藏探针行。
- **新增一个 UI 测试源文件。** target 在 `project.pbxproj` 里逐文件列举，新增文件要改工程；用例写进现有 `ComposerUITests.swift`。

## Consequences

- 滚动状态下顶行可能是半行（`cut > 0`），这是滚动窗口边缘，不是截断；未滚动状态的断言是 `cut = 0`。
- 本次实测几何：1 行 44.0 pt（正好等于 `DS.Metric.tapTarget`）、4 行 110.0、5 行 132.0、8 行仍 132.0（封顶生效）且 offset 66.0；无障碍 XXXL 下 3 行与 6 行都是 205.7 pt，发送键在屏幕内。
- 「新增附件」方向没有命令行通路（真实 picker 无法驱动）：用 `-WhaleDraftAttachment 1` 预置 chip、打满 7 行草稿、再从 strip 上移除 chip，验证同一处几何变化的反向，前后 `first`/`off`/`cut`/`h` 完全一致。**真实新增附件这个方向未在此次验证**。
- 状态记录：`make check`（319 tests / 41 suites）与 Debug 构建均通过；三条新 UI 用例单跑与整套 `ComposerUITests` 见本次变更的报告。
