# Agent Note: 子 run 卡与主子通信卡收进标准内容卡

Status: implemented

## Problem

转写里一次 spawn 下面挂着它的子 run（`SubagentThreadView`），旁边还有主 / 子 agent 往来的消息（`TaskMessageRow`）。三者各穿一套表面：
Code 卡是 `surface1` + 1px `separator` + `Radius.card` + `padding(m)`；子 run 是 `surface2` 填充、无边框、左侧 2pt accent 竖条，
调用点再左缩 `Space.m`；通信卡里 relay / sent 是标准卡，notice（"Subagent stopped"）又是 `surface2` 无边框。
同一栏里左右缘对不齐，同一种"卡"有三种底色，读的人要学三套形状。子 run 的 header 也只有状态点，没有说"这是什么"的记号，
而 spawn 那张卡头上画的是 `.group`。

## Decision

- **子 run 卡 = 标准内容卡**：`padding(DS.Space.m)` + `frame(maxWidth: contentColumn)` + `dsContentSurface(Radius.card)`；
  去掉 accent 竖条与内部左右内缩，调用点（`TranscriptRow` 里 spawn 卡下方）的 `.padding(.leading, m)` 一并去掉，于是两张卡同左缘、同右缘。
- **对齐律一个常量算出**：`textInset = DS.Metric.statusSlot + DS.Space.s`（26pt），正好是 Code 卡 mark 槽 + 间距，
  所以子 run 标题与上方 spawn 卡标题同一条 x；notice 行、"Nothing from this agent yet."、relay 行都从 `textInset` 起；
  子会话自己的卡左缩 `childInset = textInset - DS.Space.m`（14pt），它们自身再内缩 `m`，文字仍落在 `textInset`。
- **层级靠缩进与描边，不靠底色**：子 run 与子行同为 `surface1`，嵌套由子行的 14pt 缩进和它自己的 hairline 表达；
  代码块仍是唯一的 `surface2`。描边共两层（子 run、子行），底色共两种，没有第三层。
- **header 两枚记号上下叠放**：第一行 `markSlot(DSGlyph(.group, 13))` + "Subagent run" + 名字，第二行 `markSlot(RunStateDot(.small))` + 模式 + 状态词 + 计数。
  两个槽都是 `statusSlot` 见方，宽度与状态无关，状态变化标题不动；并排会让 361pt 屏的标题再少一个槽宽，叠放不占横向。
  状态点映射与 `isKnownRunning` 原样传入 `RunStateDot`，判定一字未改；"在跑"由第二行的点（转圈）+ 状态词读出。
  两枚记号都 `accessibilityHidden`，读屏仍是原来那句 concept + 名字 + 模式 + 状态 + 计数。名字 `layoutPriority(1)`，AX 字号下先让出的是概念词。
- **通信卡三种方向同一张卡**：notice 改为 `dsContentSurface` + `padding(m)`，与 message 同底色、同边框、同圆角、同内距、同宽；
  方向行统一成 Code 卡的卡头层次：方向图标与概念词 `l4` + `tertiaryLabel`，不再是 accent + semibold，accent 只留给跳转 chevron 这个控件。
  notice 与 message 的区别留在排版：notice 时间在方向行、正文 `secondaryLabel`；message 时间在页脚、正文 `onSurface`。
  `task-row-<kind>`、`contentShape`、点按跳转、`.isButton` 不动。
- **通信卡正文降到 `l3`**：原来 `DSMarkdown` 默认 `l1`（17pt），配 `l4`（11pt）方向行，正文读起来像标题；改为 `l3`（12pt，Code 卡说明同档），
  与方向行差一档。正文 `frame(maxWidth: readableMeasure)`，Duo 展开时不铺满整列；UUID 等文案一字不动。内距、方向行到正文、正文到页脚三处间距
  收进 `TaskMessageRow.Layout`，message 与 notice 共用 `prose(_:tone:)` 与同一套常量。`DSMarkdown` 本身已开 `textSelection`；行距由 Markdown 主题统一，不另设。
- **Code 卡子调用行缩进一档 + 导引线**：`.calls` 块 `padding(.leading, DS.Space.m)`，左缘 `overlay` 一条 `DSColor.separator`、`DS.Metric.hairline` 宽的竖线，
  高度随块伸缩（展开换行时跟着长）。只动左缘，`ToolCallLineView` 量到的可用宽就是缩进后的宽，淡出仍落在卡片右缘；不用 accent，不加中点分隔。

## Alternatives considered

- **保留竖条只换底色**：竖条是 run 范围的记号，但"在跑"已由状态点承担，范围由卡边框承担，竖条在标准卡里成了第二种边框。
- **图标与状态点并排同一槽 / 两槽并排**：一个 `Space.m` 的槽放不下 13pt 图标；两槽并排标题少 26pt，窄屏先坏的是名字。
- **槽宽沿用旧的 `Space.m`**：放不下图标，且与 Code 卡的 `statusSlot` 不同，标题对不上 spawn 卡。
- **notice 换另一种底色以示"收尾"**：用户要求三种方向同底色；"收尾"的区别用时间位置与正文色阶表达。
- **通信卡正文 `l2`（footnote 13pt）**：允许的退路；402pt 真机上 `l3` 已能读，且与 Code 卡说明同档，没有退。`l2` 未在真机上实测对照。
- **导引线放在 header 图标中心下方**：更像树形引线，但需求定的是缩进量左缘；放左缘时它与卡片正文左缘同一条线（L1 共享锚点）。

## Consequences

- 取代 [run 状态点](2026-10-19-run-state-dots.md) 时代子 run 用竖条标范围的画法，以及 [任务消息成行](2026-10-19-task-messages-as-first-class-rows.md) 里 notice 用 `surface2` 无边框的那一条；其余结论不变。
- 子 run 的槽宽由 `Space.m` 变为 `statusSlot`（18pt），对任一状态恒定。
- "子行文本左缘"按子卡内容缘计（子卡边 + `m`）：子 Code 卡的首墨是族图标，其标题再右移一个槽；子 prose 卡的文字就在这条线上。
- `ToolRowUITests` 新增 `testCSubagentRunSharesTheCodeCardEdges`（子 run 卡头与顶层 Code 卡头 minX/maxX 相差不超过 1pt）；
  `testB` 在 AX 字号下先把行滚进视野上部再断言与截图，断言未改。
- 证据：Duo 模拟器 `ToolRowUITests` 三例通过；iPhone 17 真机截图可见三种通信卡同一张卡、正文 `l3`、子调用行缩进与导引线；`make check` 通过。
- 未证明：真机 XCUITest 仍在 runner 引导阶段失败（exit 74），真机上没看到子 run 卡头与展开态；暗色外观、Duo 展开内屏、AX 字号下子 run 卡头均未截图。
