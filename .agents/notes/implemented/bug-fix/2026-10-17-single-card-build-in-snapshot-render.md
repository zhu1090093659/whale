# Agent Note: 快照渲染只为一行建一次卡片

Status: implemented

## Problem

`SnapshotRenderer.render` 处理 `tool/call` 时无条件构建一次 `ToolCard`。当同一条 call 的 `tool/result` 也落在这一页时，折叠走 `attaching`，会用「call + result」把这张卡片整体重建一次，第一张立即被丢弃。

真实会话里 82% 的记录是工具调用（同一目录的缓存记录里统计过 1195 次工具调用），所以这项浪费随工具调用数线性增长，且工具调用越密会话越大。

实测（release、同机 before/after、中位数 7 样本、每场景 1 次不计数 warm-up）：

| 规模 | before | after | 撤回改动后 |
|---|---|---|---|
| 20k entry / 14000 行 / 4000 次折叠 | 58.28 ms | **33.75 ms** | 60.00 ms |
| 1k entry / 700 行 / 200 次折叠 | 2.766 ms | **1.734 ms** | 2.679 ms |

## Decision

- 带 `callId` 的 call 行不再就地建卡：它可能被同页 result 折叠，而折叠必然整行重建卡片。行本身已经带着建卡所需的一切 —— `text` 是参数 JSON、`toolName` 是工具名，正是 `attaching` 读的那一对字段。
- 不带 `callId` 的 call 行仍然就地建卡：result 靠 id 合并，这种形状永远不可能被折叠。
- 循环结束后只给 `card == nil` 的行补建卡片；已被折叠的行跳过，不重建。
- 实时流式路径不动：`TranscriptStreaming` 仍然「参数一到就显示卡片」，那是用户当下正在看的东西。

## Alternatives considered

- **给 `attaching` 传入已有卡片做增量更新**。`ToolCard` 是整体派生的：结果块、状态、头部摘要都依赖 call + result 的完整输入。增量更新要么复制一遍构建逻辑（第二个真相源），要么让 `ToolCard` 变成有状态的可变对象（把纯函数渲染弄脏）。落选。
- **先预扫描本页哪些 callId 有 result，再决定是否就地建卡**。多一趟扫描得到同样的结果，而收尾补建已经能区分两者，不需要预扫描。落选。
- **连无 id 的 call 也延迟**。无 id 的 call 不进 `callRows`，收尾时无从判断它是否被折叠；要延迟就得加额外的形状判断，而它的折叠次数恒为零。落选。

## Consequences

- 每次折叠的净成本（`render` 减 `render-unfolded` 再除以折叠数）从 6.98 µs 降到 1.34 µs；20k 档的 A/B 差值从 27.92 ms 降到 5.35 ms，与实测下降的 24.5 ms 相符（1k 档 6.1 µs → 1.9 µs，与实测下降的 1.03 ms 相符）。
- 本来就没有多余建卡的路径在噪声带内不动：20k 的 `render-unfolded` 前后落在 27.5–32.6 ms 区间内互有高低，判为中性。
- 行为逐字段不变。新增 suite `SnapshotRenderer deferred cards` 用 public API 把旧顺序（先 `ToolPresenters.card` 再 `attaching`）重建出来逐字段比对，覆盖：同页作答的 call、无人作答的 call、无 id 的 call、孤立 result（call 不在本页）、重复 callId、60 个 call 交错作答的长页。另做了一次性跨版本 dump：400 条混合 entry 渲染后按排序键序列化，两份 152002 字节完全一致。
- 打开大会话的首帧更快，但 `render` 仍不在主 actor 上，所以省下的是「首帧到达时间」，不是帧内卡顿。
- **没有据此改身份策略**。同一 payload 两次 render 的 id 重合率仍是 0%，「切回大会话」的整列替换依然存在。它的成本是 SwiftUI 重建行的时间，本 lane 给不出数字；修法要横跨 `Transcript.swift` / `TranscriptStreaming.swift` / `SessionStore.swift` 与十余个调用点，并涉及缓存过渡。留给单独一轮，以真机证据为前提。**那一轮（2026-10-22）只做到「先测」**：UI 帧时间车道量到正文 body 求值中位 0.023 ms、单次落盘 0.2–0.3 ms，没有把成本指到整列替换上；真机样本因设备锁屏缺失。行身份因此仍未改，见 [会话界面的 UI 帧时间车道](../testing/2026-10-22-session-ui-frame-lane.md)。
- **没有改流式里每条 tool-call 的两次 JSON 解码**。现有证据自相矛盾：400 次 × 0.0045 ms = 1.8 ms 已超过整个 500 事件 burst 的 1.23 ms；那个单价是从 96 B 块外推的，而流式时传入的是极小分片、不完整时还要退成 `{}`。先有代表性单价再谈，不在矛盾的证据上改代码。
