# Agent Note: 会话历史里的思考块与工具行

Status: implemented

## Problem

打开一个已经有历史的会话，Agent 的思考块一条都不显示；同一个工具调用，实时行的行头是 `read call_1807430`，重新拉一次基线之后变成 `tool result result`。

原因是客户端只认它自己解析的那几个字段（`Remote/Sources/RemoteKit/Transcript.swift`）：

- DSH 没有 `assistant/reasoning` 这类持久事件，思考文本装在 `assistant/message` 的 `data.message.content` 里，与 `text` 块并列（官方 `AssistantBlock` 的 `kind:'reasoning'`）。旧渲染只 join `type == "text"` 的块，于是历史里**看不到任何思考**。实测本机 `session-891f90f4-…`（team-site 工作区里那个会话）的投影出 125 条 assistant 行、46 条 reasoning 行。
- `tool/result` 的 `data` 里没有工具名——名字在配对的 `tool/call` 上（实测 115 个 `tool-call` 块与 115 个 `tool/call` 事件一一对应），旧渲染把 `data["name"]` 的兜底值当行头，于是印出 "result"。同一处把 `isError` 读在 `data.isError` 上，而真实载荷写在 `message.isError`，失败的工具结果从来没有被标出来。

## Decision

- 按块序读 `assistant/message` 的 `message.content`：`reasoning` 块出 `.reasoning` 行，`text` 块出 `.assistant` 行；`tool-call` 块**跳过**，它由同一回合的 `tool/call` 持久事件承担，两边都渲染会让每个调用出现两次。
- 工具行的行头统一为 `name callId`，实时与历史共用 `TranscriptItem.toolHeader(name:callID:)`。`TranscriptItem` 用 `callID` + `toolName` 取代原先拼好的 `detail` 字符串：流式增量按 `callId` 归并（名字迟到就补写），历史 `tool/result` 用本次遍历见过的 `tool/call` 回填名字。
- `isError` 先读 `message.isError`，再退回 `data.isError`。
- 思考块可折叠：已结束的默认收起（一行行头加一个 chevron），仍在流式生成的那一块保持展开；用户点过之后以用户的动作为准（`TranscriptRow.expandedByHand`）。
- 同一次变更里把名册的间距收了一档：状态条与控制行并进同一个 `Section`，列表再统一 `.listSectionSpacing(.custom(DS.Space.xl))`（对齐冻结契约 A3 的"组间一律 `DS.Space.xl`"）。模拟器同机同态实测：状态条→控制行 88.0pt → 53.0pt，控制行→第一张卡片 95.0pt → 84.0pt。

## Alternatives considered

- **等宿主新增一个 `assistant/reasoning` 持久事件再渲染**：DSH 的事件表里没有这种事件，思考本来就设计成 message 内容的一部分；在宿主侧另造一个，等于改协议去迁就一处读取错误。落选。
- **把 `assistant/message` 里的 `tool-call` 块也渲染成行**：与 `tool/call` 事件重复（实测一一对应），每个调用会印两遍。落选。
- **保留 `detail` 字符串，同时当行头与归并键**：增量里名字可能比 id 晚到一条，按行头相认会为同一个调用开出第二行；而且"没有名字时印什么"这个问题本身就是 `result result` 的来源。落选。
- **思考块始终展开**：手机上长篇思考会把正文挤出屏幕，而官方把思考做成可折叠块，收起更接近它的观感。落选。
- **只改客户端的基线渲染，不碰实时路径**：那样同一个事件在实时与重新对齐后仍然长得不一样，正是本次要修的东西。落选。

## Consequences

- 同一个 `tool/call` / `tool/result` 事件，无论从流里来还是从基线来，行头一致；历史里也能看到 Agent 的思考。
- `TranscriptItem.detail` 这个公共字段被移除（消费者只有本 App 与 RemoteKit 测试），改用计算属性 `header`；RemoteKit 用例新增 2 条（思考块、名字回填、缺失调用三种情形），`swift test` 实测 116 条全过。
- 折叠状态是视图局部状态、不持久化：重开一个会话，已结束的思考回到收起。
- 基线渲染仍是一次线性遍历：行数变了，复杂度没变，解码与投影仍在主 actor 之外（沿用 [2026-10-16 的大帧投影记录](../architecture/2026-10-16-ios-large-frame-projection-off-main.md)）。
- 上面那两个间距量测取自模拟器上的未配对态（页面上有一条错误横幅），配对态下同一处的绝对数会不同，被删掉的是同一个 section 断点。
