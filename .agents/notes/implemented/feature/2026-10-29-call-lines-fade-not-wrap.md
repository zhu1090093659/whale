# Agent Note: 代码卡片的子调用行折叠时单行淡出，展开时给全文

Status: implemented

## Problem

`run_code` 卡片（标题 "Code"）卡头下面每个子调用画一行：图标、族词、说明。说明多半是模型写的 `description`，常常很长；
[代码行摊出内层调用的种类](2026-10-27-code-calls-carry-their-kind.md) 当时定的是说明最多两行、尾部省略号。
三个子调用一折行就成了一段话，摘要不再像摘要；省略号又把句子改写成了一个不存在的字符串。
而这几行在折叠态也常驻，展开只放出其余块，所以原结构下用户点开卡片也读不到被截掉的后半句。

## Decision

- **折叠态一行**：`ToolCallLineView` 的说明 `lineLimit(1)` + `fixedSize(horizontal: true)`，按自身宽度排版，再由 `frame(minWidth: 0, maxWidth: .infinity)` 收到行留给它的宽度并 `clipped()`；文字本身从不被截断改写，所以没有 "…"。
- **溢出才淡出**：两个 `onGeometryChange` 分别量说明的自然宽与可用宽，自然宽大于可用宽时才在右缘挂一段渐变遮罩；放得下的短说明遮罩是整块不透明矩形，像素与布局同改动前一致。
- **淡出宽度是一个常量**：`ToolCallLineView.fadeWidth = DS.Space.xl`（24pt），不按卡宽比例算——卡宽从手机的一栏到展开的 Duo 差近一倍，比例淡出在大宽下会糊掉半句话。真机 3x 截图量到淡出段正好 72px。
- **用 mask，不用表面色 overlay**：遮罩淡的是墨本身，卡片落在哪种实色表面上（会话页、`UISurfaceCard`）都一样，不必知道底色；只读 alpha，颜色取 `DSColor.onSurface` 不引入新字面量。
- **展开态全文**：`ToolCardView` 把 `isExpanded` 传给 `ToolBlockView`，只有 `.calls` 读它；展开时同一行说明不限行数、`fixedSize(vertical: true)` 换行给全文、不加遮罩。切换不加动画，沿用卡头按钮原有的无动画切换。
- **读屏不变**：整行仍是 `accessibilityElement(children: .combine)`，字符串没被缩短，读到的是完整说明。
- `ToolRowUITests` 新增 `testBCallLineStaysOneLineFoldedAndOpensInFull`：以 AX 字号重启，断言长说明行与 `Thread probe` 短行同高、展开后变高、两态 label 都含完整说明；原用例的"正文未画出"探针改为只有代码体才有的 `ls -1dt`，因为说明本身折叠态也在屏上。

## Alternatives considered

- **表面色渐变 overlay**（同 `QuestionCardView.bottomFade` 的写法）：要写死底色，卡片换到别的实色表面或底色随外观变化时会露出色带；mask 不依赖底色。若长会话里 mask 的离屏合成在 `make bench-ui` 帧时间上可见，再退回 overlay。
- **保留省略号只改成一行**：用户明确不要 "…"，且省略号改写了文本。
- **按卡宽比例淡出**：理由见上，大宽度下淡出区过宽。
- **折叠态横向滚动**：一行里多一个可滚动区会和时间线的纵向滚动、卡头的点按抢手势，且摘要行不该需要操作才能读。
- **展开时在折叠正文里再画一遍完整调用**：同一组调用会打印两遍，违背旧记录"展开后不重复"的约定。

## Consequences

- 本记录取代旧记录里"说明最多两行"的那一句，其余（数据来源、族表、左边界）仍以旧记录为准。
- 证据：iPhone 17 真机折叠态截图可见单行与右缘淡出、无省略号，短行无痕迹；`make check` 通过。
- 未证明：真机 XCUITest 三次都在 runner 引导阶段失败（`Connection peer refused channel request for XCTestManager_IDEInterface`，exit 74），新用例与展开态的真机截图没有拿到；AX 字号、Duo 大宽度、暗色外观的渲染也没有看过。
