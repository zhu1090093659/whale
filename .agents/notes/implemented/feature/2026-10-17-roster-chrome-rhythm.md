# Agent Note: 首页 chrome 的间距改为一个缩放间距 + 从卡片推导的缩进

Status: implemented

## Problem

首页顶部那一块（状态面板 / 筛选行 / 会话列表）之间有三段留白：实测面板底到筛选行文字 44pt、
筛选行到第一张卡 58pt，而这三段是**三个互不相干的绝对值**加出来的——面板下的 12pt、
List 行默认的上下内缩、`.listSectionSpacing(.custom(24))`。换一台屏宽不同的手机或换一档字号，
这套数字就得重调一遍；而且绿点画在玻璃边缘那一格（17pt），与卡片正文线（35pt）不在一条线上。

## Decision

- **纵向只留一个间距**：`@ScaledMetric(relativeTo: .body) chromeGap = DS.Space.s`。面板自身的上下
  padding、`.listSectionSpacing(.custom(chromeGap))`、筛选行都读它，所以三段是**同一个节奏**，
  且随字号缩放。
- **行高由内容决定**：筛选行去掉默认行内缩（垂直 0），并给列表设 `.environment(\.defaultMinListRowHeight, 0)`。
  平台的最小行高（44pt）会把 32pt 的控件行撑成一条带上下余量的带状区域，这份余量不属于任何 token。
- **水平缩进从卡片推导**：面板与卡片共享同一个外缩，因此面板的内缩量取卡片正文的同一内缩
  `DS.Metric.contentInset`，绿点就自动落在卡片正文那条线上——任何宽度都成立，不需要"调到看起来对"。

## Alternatives considered

- **继续调绝对值**（把 12/2 之类的值改来改去）：换机型或换字号即失效，正是这次被指出的问题。落选。
- **把整块 chrome 包进一个 VStack 自己排**：会把搜索框也卷进滚动体内，改变列表的滚动与吸顶行为，代价远大于收益。落选。
- **`.listSectionSpacing(.compact)`**：系统值不可见，也与本仓的 `DS.Space` 体系无关，无法解释为什么是这个数。落选。

## Consequences

- 间距随字号变化：辅助功能字号下整块 chrome 更松，这是刻意的（文字变大时压缩间距等于制造拥挤）。
- `defaultMinListRowHeight = 0` 对整个列表生效，因此每一行都必须自带高度；会话行与空态本来就是内容驱动，
  已在 AX 字号下核对（`ViewThatFits` 把计数与筛选控件换成两行，没有重叠或截断）。
- 证据（同一台模拟器、同一份真实数据）：面板底→筛选行 44→25pt，筛选行→首卡 58→27pt，绿点 17→35pt（= 卡片正文线）。
- `chromeGap` 成为这一块唯一的调音点；要更紧凑，改它一处即可，不必再找三个数字。
