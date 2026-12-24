# Agent Note: 横幅不再带左侧标记

Status: implemented

## Problem

[上一轮](2026-10-27-failure-banners-carry-a-dismiss-control.md)把真正的关闭键放在了横幅右侧，但左侧那枚标记还在。用户 2026-10-27 第二轮指出它照样误导：失败条左侧那枚图形是 `DSStatusRole.danger.symbol`，也就是一枚**圆形叉**（`xmarkCircle`），摆在一个控件会摆的位置上，看着就是"关掉我"。加上右侧的新按钮之后，一条失败横幅上出现两枚叉：右边那枚能关，左边那枚不能——上一轮修的是"没有关闭键"，这一轮要修的是"有一枚长得像关闭键的错误图形"。

## Decision

`DSBanner` 去掉左侧标记，两个 kind 一起去掉，横幅的 `body` 从 `HStack` 降为 `VStack`，私有 `icon` 计算属性与它那句光学出口注释一并删除（[DesignSystem.swift](../../../../ios/App/DesignSystem.swift):1118-1150）。

- **不只删 failure 那一枚。** 解剖按 kind 分叉会让屏幕上出现两种横幅：通知条左侧有 `flash`、失败条没有。那等于继续教"左边那枚标记是装饰"，而右边那枚才是控件——一次点击的差事，用户得先分辨两个同形状图形谁是谁。
- **角色色不缺承载。** `kind.field`（`dangerField` / `accentField`）与 `tintBorder(for: kind.role)` 已经把角色色画在整条底与描边上了，左侧那枚图形是同一句话的第三份说法。
- **横幅里只剩一枚图形，就是能按的那枚。** 这是本轮唯一的判据：条内任何非文本图形都必须是控件。
- `DSStatusRole.danger.symbol` 与 `DS.Metric.iconGlyph` 都还有别的读者（`DSStatusDot`、`DSBadge`、附件条、图标按钮），不动；`dsOpticalMark` 仍是别处在用。

## Alternatives considered

- **只删 failure 的标记，通知条保留 `flash`。** 改动更小、字面上更贴用户那句"移除左侧红叉"，代价是同一组件两种解剖，用户要在两条横幅之间重新学一遍"左边那枚是不是按钮"。
- **把 `xmarkCircle` 换成警示三角。** 图形不再像关闭键，但仍然是一枚摆在控制位置的装饰图形，用户点上去还是没反应——只是把"看起来像关闭键"换成"看起来像什么都不是"。用户要的是移走。
- **把那枚标记缩小、降透明度。** 同一处误导，外加新增一个没有名字的档位，违反 §5 只承认命名档位的规矩。
- **给它接上点击当第二个关闭键。** 一条横幅两个关闭键，同一个动作两种命中位置，无障碍朗读也会念两遍"dismiss"。

## Consequences

- 横幅的首字位置变了：现在落在 `DS.Space.m` 的内缩上，与状态条标记、输入框面板边缘同一条竖线（原来首字还要再过一个字形宽度加 `DS.Space.s`）。条高也随之矮了一行。
- `make alignment` 的前提少了一条：`DSBanner` 里不再有 `.firstTextBaseline` 行，也不再需要 `dsOpticalMark`；守卫仍绿，因为它扫的是仍然存在的块。
- 真机证据：`--payload-url 'whale://session/does-not-exist-xyz'` 打开一条指向不存在会话的深链，名册页出现 `notice` 横幅——只有文字与右侧那枚 `×`，左侧没有图形（截图 `docs/evidence/ui-2026-10-27-banner-notice-no-leading-mark.png`，iPhone 17 实机，2026-10-27 10:55；这张图没有入库，只在采集它的机器上可见）。
- 未证明：failure 那条在真机上没有确定性复现路径（要一次宿主拒绝），本轮只证到它与 notice 是同一个组件、同一份 `body`，以及 Duo 模拟器与真机构建均绿。用户下次遇到真实失败时看到的条与本轮截图同形，只是底与描边是 danger 色。
