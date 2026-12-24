# Agent Note: 流式传输时切轮次被拽回（尝试与撤回）

Status: rejected — 真机白屏：改了尾部 pin 的触发方式后转录整片空白，模拟器无法复现；已回滚，行为未变

## Problem

真机反馈：切换 Turns 轮次非常卡，尤其在流式传输过程中会把 App 卡死。

读代码得到的四处叠加原因：每个 delta 起一次 0.15 s 动画 `scrollTo`；尾部跟随无条件，切到旧轮次会被下一个 delta 拽回；三个 `onScrollGeometryChange` 每帧各写一次 `@State`，每次写都让整份 `body` 重算；`onChange(transcript.count)` 每追加一行跑一次 O(rows) 锚点重建。

## Alternatives considered

- **显式跟随状态 + 把逐 delta 的动画 pin 换成内容高度变化触发的零动画 pin**（实际实施的那一版）。模拟器上通过，真机上转录整片空白：74 行重卡片首次布局时内容高度反复变化，`scrollTo` 打到尚未 realized 的 LazyVStack 行，把视口停到内容之外。真机对照实验确认责任在这处（换回旧 `SessionDetailView` 后行正常）。撤回。
- **改成按最后一行文本变化、120 ms 合并的 pin**。同一条 UI 测试仍失败：非动画 `scrollTo` 在目标行尚未布局时被静默丢弃，跟随失效，早行被滚出视口（测试报 `missing: "stream 2"`）。撤回。
- **恢复原来的动画 pin，只保留跟随门控与少写状态**。模拟器 UI 测试仍红（同样 `missing: "stream 2"`），且未在真机复核。为不把未验证的行为推给用户，整条改动撤回。
- **保留跟随门控、只回滚 pin 触发点**。无法在不引入上述两种 pin 变体的情况下完成，留待下一轮连同真机验证一起做。

## Consequences

- 代码已回滚：`SessionDetailView.swift` 与 `c6ecd29~1` 一致（仅保留提问卡片接线），配套 UI 测试一并撤下。真机上首次发现的白屏因此消失。
- 卡顿本身**没有被修好**，只是没有被更糟的东西替换。下一轮必须以真机对照为前提重做，第一步就要能在真机上判断 pin 是否生效——本轮暴露的真正问题是：模拟器全绿不足以证明滚动行为。
- 可用的真机手段：`devicectl device install app` 装机、`devicectl device copy from --domain-type appDataContainer` 取回 app 日志；`CODE_SIGNING_ALLOWED=NO` 的构建只能证明编译。