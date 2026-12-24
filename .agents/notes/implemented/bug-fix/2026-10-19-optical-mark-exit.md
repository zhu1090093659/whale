# Agent Note: 图形与文字的光学对齐收成一个出口

Status: implemented

## Problem

用户给了一张真机截图（会话页工具卡抬头 `>_ Code Dispatch three p…-layer subagents >`），指出"这里没对齐"，并要求扫全部组件、没对齐的都对齐。

量测事实（1206px 宽 = 3x 屏）：文字基线 y=88px，「Code」墨迹中心 y≈73.5px，`>_` 墨迹中心 y=60.5px → 图形比文字光学中心高 4.33pt。机制是 SwiftUI 的 `HStack(alignment: .firstTextBaseline)` 对非文本子视图取"底边贴基线"：任何 13–20pt 的图形都会被抬到基线之上，比它旁边那行字高半个 xHeight 上下。全仓 `.firstTextBaseline` 的第一基线行 27 处，其中含图形 12 处。

随后按 L1 家族（A1–A5）全量重扫，另查出三类：状态出现/消失改变邻居几何 3 处（A4）、行号列写死 34pt 在 AX 档装不下两位以上行号（A5）、名册的内容轨道由 `.insetGrouped` 平台默认撑出而仓内零声明（A1/A2）。

## Decision

- **一个出口**：`dsOpticalMark(_ level: DS.TextLevel = .l2)`（`Remote/App/DesignSystem.swift`）。实现是 `alignmentGuide(.firstTextBaseline) { $0.height / 2 + xHeight / 2 }`，xHeight 取 `UIFont.preferredFont(forTextStyle:compatibleWith:)`，按 `@Environment(\.dynamicTypeSize)` 走，因此不写死像素、随动态字号缩放。语义是：图形的几何中心落在该字级的小写字高中心上（基线 − xHeight/2）。
- **迁移无例外**：12 处全部挂上，包括审计判"容差自洽、只差 0.5pt"的 6 处——否则守卫要靠 `文件:行` 白名单放过它们，而该白名单会随源码漂移。
- **守卫进门槛**：`scripts/check-alignment.sh` 接进 `make check`。`firstTextBaseline` 块内出现 `DSGlyph(` / `ProgressView(` / `RunStateDot(` / `DSStatusDot(` / `RoundedRectangle(` 之一却没 `.dsOpticalMark(` 就 exit 1；白名单为空，不为变绿放宽。
- **A4 三条统一成"常驻槽 + 只动墨"**：流式转圈（`SessionDetailView.streamMarker`）、名册 running 徽章、工具卡状态记号。三态/两态下邻居的 x 与行高不变。
- **A5**：行号列改读 `DS.Metric.lineNumberColumn`，并用 `@ScaledMetric(relativeTo: .caption)` 让它随字级增长。
- **返工（同轮内，用户裁定）**：工具卡状态记号最初放在卡头常驻，代价是每张已结束卡片左内衬永久多花 `statusSlot 18 + Space.s 8 = 26pt`，把工具卡的左轨从 reasoning 行那条 28.7pt 推到 56.7pt，弄坏了 A1/A2 的单一内容轨道。改为**尾端常驻槽**（折叠箭头左侧），左轨回到 `屏内衬 16 + 卡内衬 12 = 28pt`，三态零位移由常驻槽吸收。

## Alternatives considered

- **各调用点各写 `.center` 或常数 nudge**。否决：设计系统里 `DS.Metric.opticalNudge` 只有 1pt 一档；动态字号下常数必错；12 处会各自漂移，正是本轮要消灭的形态。
- **状态记号做成卡头左内衬的叠加层**（零布局代价）。否决（用户裁定）：失败态 13pt 字形要压到 ≤10pt，12pt 内衬里偏挤。
- **撤销 A4 的常驻槽，回到"有才占位"**。否决（用户裁定）：状态翻转时整行跳 26pt 这条 fail 会回来。
- **名册轨道声明化**（`.listStyle(.insetGrouped)` 之后加 `.contentMargins(.horizontal, DS.Metric.contentInset)`）。实测为 no-op：装上该行后名册首行标题墨迹仍是 17.0pt，与无该行逐行带同值、零像素位移，故不入库；A1/A2 保留 warn 并写明"结构未声明、无可行最小修法"。
- **把 44pt 折叠箭头的点击框也纳入出口**。未做：会把 44pt 框中心钉到基线附近、改变行高（推算约 19pt，未实测），且它是点击区不是行内图形。
- **把守卫写成单元测试**。否决：判据是源码形态而不是运行时行为，`make structure` 那条通道已经在扫源码与文档，脚本与它同源更简单。

## Consequences

- 图形与文字现在共用小写字高中心这条线。墨迹中心口径下改后仍约有 +1.2pt 残差（x 字高中心不等于墨迹中心），所以判定按"**位移与期望差 ≤0.5pt**"，不按"偏差归零"。实测：工具卡抬头 Δ+5.67 对期望 5.58（差 0.09）、右端箭头 Δ+3.00 对 3.08（差 0.08）。
- 守卫看不见"图形来自计算属性"的写法（`DSBanner` 的 `icon`、`SessionDetailView` 的 `mark()`），这类靠人读。本轮人工清点 12 处无标记的第一基线行，全部是纯文字行或文字胶囊行。
- 名册非 running 行的时间文字要让出约 68–73pt 给常驻徽章槽，这是 A4 的直接代价（体量已实测：槽宽 72.0pt）。
- 未证明：04–07 的迁移点没有像素证据；#8「邻居不变」只有结构论证（无可量的 idTail 行）；44pt 折叠箭头未实测；375pt 窄屏无第二设备。

## 边界

- 协议核心不动：`RemoteKit` 只在前文提到的 `ToolKind` 一处参与（词表），本轮没有新依赖。
- 证据帧在 `docs/evidence/2026-10-19-align-before/` 与 `2026-10-19-align-after/`（该目录被 `.gitignore` 忽略，留本地）；入库的只有工具卡改前/改后两张与两边的量测 `before.md`/`after.md` 的数值表（见 `docs/ui-audit-2026-10-19.md` 第 12 节）。
