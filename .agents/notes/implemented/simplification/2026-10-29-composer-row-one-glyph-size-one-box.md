# Agent Note: 输入框这一行只剩一个字形档和一层框

Status: implemented

## Problem

2026-10-29 用户报：输入框里那几颗 icon 有点大、大小不一致、有无边框不统一，要求一起变小、统一改无边框，只保留最外层输入框那个最大容器有框。

量出来的现状是**三种字形尺寸、两种框**：

- 加号：`DSIconButton` 读 `DS.Metric.iconGlyph` = 17，无底。
- 权限 chip 与发送键：读 `DS.Metric.iconOnlyGlyph` = 19。
- 模型 chip：硬编码 `15`，连 token 都不是。
- 权限 chip 与模型 chip 各套一层 `ChipButton` 的 `dsContentSurface(DS.Radius.chip)`（48×48 实底），草稿字段又套一层 `dsContentSurface(DS.Radius.field)`，而 composer 面板自己已经是 `.dsGlass(.composer)` 的一层形——一摞里三层框。

## Decision

- 字号：新增 `DS.Metric.composerGlyph = 16`，加号、权限、模型、发送共用这一档。`DSIconButton` 因此多一个可选 `glyph` 参数（默认仍是 `iconGlyph`），只有输入框这一行的调用点传 16；模型 chip 那个字面量 15 换成 token。
- 框：`ChipButton` 去掉 `dsContentSurface`，48pt 命中区与 `contentShape` 一字不动；草稿字段去掉自己的 `dsContentSurface(DS.Radius.field)`，文字直接坐在面板的玻璃面上。这一摞剩下的**唯一一层形**是面板的 `.dsGlass(.composer, cornerRadius: DS.Radius.panel)`。
- 发送键当时保留 accent 实心胶囊：它是这一行唯一的主动作，那个底是角色色不是装饰。不可用态是 `surface2` 填充。
同日后半段（用户第二次裁定）：**发送键连底也去掉了**，四颗都是裸字形，`DSActionButton` 因此拿到 `bare`（画字形、不画底，角色靠 `DSColor.accent` 而不是胶囊）与 `slot`（横向槽宽）两个参数；同时横向槽宽 44/48 收到 `DS.Metric.composerSlot = 36`，栏内间距 4 → 2，**可见空隙从 34pt 收到 22pt（约 1/3）**。

代价写在明处：四颗控件的**横向**目标变成 36pt，低于 44pt 那条触摸底线（纵向仍是 44 / 48）。这是"把间距收三分之一"与"每颗 44 宽"之间无法同时满足的地方——字形只有 16pt，空隙全在槽里，收空隙就是收槽。要恢复 44 就得把空隙退回 34pt，二者只能选一个。

## Alternatives considered

- **只统一尺寸、保留 chip 的底**：用户明确要无框；底留着，"统一"只统一了一半。
- **发送键也去底，改成 accent 色裸字形**：最彻底的"只剩一个框"，代价是主操作失去实心目标，停止态也跟着变裸字形（用户否掉）。
- **把全局 `iconOnlyGlyph` 从 19 降到 16**：会一并改掉别处所有 icon-only 控件，超出"输入框这一行"的范围。
- **连面板的 `.dsGlass` 一起去掉**：面板与页面之间就只剩留白，输入条几乎与页面同色——见 [输入条面板不再自绘外框](../bug-fix/2026-10-28-composer-panel-draws-no-frame.md) 里已经量过的那一次。

## Consequences

- 无障碍不变：四颗控件的 `accessibilityLabel` 与 `accessibilityValue` 都没动，命中区仍是 44 / 48pt。
- 本条取代 [输入条面板不再自绘外框](../bug-fix/2026-10-28-composer-panel-draws-no-frame.md) 里"chips 的实体面没有动"那句事实：那一次只收掉面板自己的 hairline，chips 与草稿字段这两层框是这一次收掉的。
- 纵向节奏没变（草稿区仍是最小 44pt 加 8pt 间距），去掉底之后这段空白读起来比之前松；要不要再收一档，这一次没有动。
- 独立验收当场抓到一处漏改：发送 / 停止键走的是 `DSActionButton`，它内部自持 `iconOnlyGlyph`，第一次改动只覆盖了 `DSIconButton` 与两个 chip，于是"四颗一档"那句与代码不符。修法是给 `DSActionButton` 加可选 `glyph` 参数（默认 `iconOnlyGlyph`，别处的按钮不受影响），Send / Stop 两处传 `composerGlyph`。这一条留在记录里，因为"漏掉组件自持的那一档"正是这类收敛最常犯的错。
- 未证明：深色外观、动态字号、对比度都没有量测；会话搜索框、配对页、任务卡里同样的 `dsContentSurface` 一处未动（不在这次范围）。
- 证据：真机 iPhone 17（`00008150-001C225C3EBB401C`）装 Debug 包后 `devicectl device capture screenshot` 出 1206×2622 的图，simulator 与真机两次 `BUILD SUCCEEDED`；commit `e27294b`。
