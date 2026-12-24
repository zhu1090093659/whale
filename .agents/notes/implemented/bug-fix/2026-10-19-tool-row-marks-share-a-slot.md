# Agent Note: 工具行两个标记共用一个槽，按底部对齐

Status: implemented

## Problem

运行中的工具行左边是 spiner、右边是工具族字形。卡头整行用 `.firstTextBaseline` 对齐，而 `ProgressView` 没有自己的基线，于是 spinner 落在字形下方接近半行：一行的开头读成"两个标记、两个高度"（用户截图指出）。

## Decision

- `ToolCardView.markSlot`：两个标记都进 `DS.Metric.statusSlot` 的 18×18 方框，**方框底边落在文字基线上**。同尺寸、同对齐，两者的中心就是同一条线——靠构造相等，而不是靠调一个目测的偏移量。
- `ok` 行仍然不画空槽（`EmptyView` 不套框）：已结算的行左缘与改动前一致，不为了"槽位统一"给每张卡前面加一道空白。
- 失败标记（有基线的字形）沿用 spinner 那个槽：调用失败时它替换 spinner，旁边的字不动。

## Alternatives considered

- **给 spinner 加一个手调的 `offset(y: -3)`**：数值靠目测，换字号、换字重、换动态字体尺寸就会漂；两个标记的几何关系仍然不是同一条规则。
- **整行改成 `.center` 对齐**：标题与摘要的基线会一起被拉平，那是这一行唯一正确的对齐方式，不能为了两个图标牺牲。
- **给 `ok` 行补一个空槽**：所有已结算的卡片会整体右移，改变整条 transcript 的外观，超出这次要修的范围。

## Consequences

- 单测 528 条全过；UI 用例 `ToolRowUITests` / `ReasoningRowUITests` 三条全过（模拟器）。
- 新增 DEBUG 驱动 `-WhaleRunningTool 1`（`SessionStore.seedRunningToolRowForAutomation` 经 `applyToolCallDelta` 种一行没有 result 的调用）：spinner 只在 `tool/call` 与 `tool/result` 之间出现，命令行没有别的办法把这一行停住。
- 渲染实测（Wordbook Demo，3× 截图）：spinner 墨迹中心 y=1802.5 px、字形中心 y=1803.0 px，差 0.5 px；两槽中心间距 78 px = 18 pt 槽 + 8 pt 间距，与设计一致。
- **未做**：真机上的这一行没有重新截图（真机跑 UI 用例属可选证据）；spinner 的墨迹比 17 pt 字形大约 3 pt，这是 SF Symbol 的字形内边距，不是槽位尺寸差。
