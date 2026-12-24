# Agent Note: 会话页右缘的回合刻度条已删除

Status: implemented

## Problem

会话详情页的右缘挂着一条回合刻度条：每回合一枚 Capsule，24 格封顶，贴屏幕右缘。用户 2026-10-26
指着这排刻度要求去掉它。

它是一枚纯指示物：`allowsHitTesting(false)`、`accessibilityHidden(true)`，不接手势、不进无障碍树，
只回答"我在第几个回合"。真正能跳回合的是底部控件行里的「Jump to a turn」：它打开一张回合列表，
一个回合一行 44pt。所以这次删的是指示物，留的是入口——`turnAnchors`、`currentTurn`、
`scrollTurnIndex`、`TurnAnchors.anchors(of:)`、`TurnAnchors.turn(containing:in:of:)` 全部照旧，
`TurnListSheet` 的跳转逻辑照旧。

## Decision

- `SessionDetailView` 删掉 `.overlay(alignment: .trailing) { turnRail(proxy) }` 与整个
  `turnRail(_:)`。右缘不再有这条竖排刻度；转写自身的滚动仍是唯一的连续移动方式。
- 随之删掉 `TurnAnchors.marks(of:keeping:)` 与 `TurnAnchors.maximumMarks`。刻度条删掉之后，
  它们只剩三个调用者：刻度条自己、RemoteKitBench 路径 4 的口径、`TurnAnchorsTests` 里的三条断言。
  没有第二个读者，采样规则只服务一条已经不再绘制的路径。
- 三条只断言采样的测试（`sampling`、`currentSurvivesSampling`、`shortSession`）一并删除；
  其余按 harness 编号分组的测试一条未改。
- 路径 4 的 bench 保留 anchors 全量重算与 `equality-diff-scan`，去掉 `marks` 的调用、
  `timedRegion` 文案里的 `marks(of:keeping:)` 与 notes 里的 `marks=`。
- 注释里已不存在的事实一并改正：`AnchorShape.lastTurn` 的门槛写成按钮实际的
  `!turnAnchors.isEmpty`（原文是 `count > 2`）；`currentTurn` 现在只喂列表里的 "Reading now"；
  `TurnListSheet` 的说明只留仍然成立的那半句；`ComposerUITests` 里那条注释的理由改成 44pt 的列表行。

## Alternatives considered

- **保留刻度条，把它改成可点。** 那就多出第二套滚动模型。3pt 宽的刻度要么点不到，要么加宽到足以压住
  工具卡自己的 chevron；而底部列表已经把"跳到某个回合"做成一整行 44pt，并顺带给出那一回合的内容。
- **保留 `marks(of:keeping:)` 备用。** 没有第二个调用者，留下的采样规则没有东西在维护它，而它的语义
  （保住首、尾与当前回合三格）只在一条竖排轨道上成立。
- **连底部列表一起删。** 用户明确保留。删掉指示物之后，那张列表就是跳回合的唯一入口，删了它等于删掉导航。
- **同步改写 docs 里的两处记述。** `docs/` 是冻结的勘察与计划，原地不动，取代关系由本记录挂住（见下）。

## Consequences

- 会话页右缘空出来了：工具卡与提示卡的右缘不再有一条与它们重叠的竖排刻度。
- 长会话里"我在第几个回合"不再常驻可见，要看就打开列表。这是被接受的代价：常驻的那条回答本来就只是估算，
  且 24 格封顶，长会话里它给的是密度而不是位置。
- 文档现状：[docs/ui-audit-2026-10-19.md](../../../../docs/ui-audit-2026-10-19.md) 的 F9 与
  [docs/plan-foldable-adaptation.md](../../../../docs/plan-foldable-adaptation.md) 的 P1-2 都提到过这条刻度。
  那两份文件是冻结的勘察与计划，原地不动；本记录即其现状。
