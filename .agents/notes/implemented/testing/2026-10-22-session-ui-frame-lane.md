# Agent Note: 会话界面的 UI 帧时间车道，以及被帧证据否掉的两条改动

Status: implemented

## Problem

`make bench` 是无头 release 进程，它按设计测不到 SwiftUI 画的一帧 —— 这一点写在
[四条用户路径的无头性能基准](2026-10-17-performance-benchmark-lane.md) 与
[流式增量按帧档位合批](../architecture/2026-10-19-streaming-batch-gate.md) 的已知限制里。
于是有两件事一直挂着：

1. **流式正文该不该在增长期少解析一次。** 合批闸门那条记录把「流式期降级为纯文本、结束后整段转 Markdown」
   明确留作「拿到真机帧时间后的一条独立决策」。没有帧时间，这条分支既不能立也不能否 ——
   它换掉的是用户正看着的那一行的观感。
2. **行身份。** `TranscriptItem.id` 是 `UUID()`，同一 payload 连渲染两次 id 重合 0 条，
   SwiftUI 看到的是整列替换；[快照渲染只为一行建一次卡片](../bug-fix/2026-10-17-single-card-build-in-snapshot-render.md)
   判断修它要横跨三个文件与十余个调用点，并以真机证据为前提留给了单独一轮。

两条都缺同一个前提：**会话详情页这一层到底有没有帧预算问题，问题在哪个环节。**

## Decision

新增 `make bench-ui` 与 `Remote/UITests/SessionPerformanceUITests.swift`：Debug 产物 + 真手势 + 真宿主回合，
用 XCTest 自己的 metric 与四个 `#if DEBUG` 的 `os_signpost` 区间（`transcript-body` / `transcript-prose` /
`stream-flush` / `history-prepend`，subsystem `dev.dsh.whale.session`，category `frame`）一起出数字。
口径、参数、边界写在 [Remote/README.md](../../../../ios/README.md) 的「UI 帧时间通道」一节，
原始样本与测量卡在帧时间取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`）。

**它不进 `make check`**：需要设备与可达宿主，离线门禁不该被设备在场与否左右。

**这一轮的结论是不改，不是改。**

- **不改流式正文。** 真宿主回合的 48 条单次 flush 区间：`<2k` 桶中位 0.265 ms、`2k–10k` 桶中位 0.214 ms、
  全部 max 0.640 ms；同一次 trace 的 `transcript-body` 中位 **0.023 ms**。也就是说单次落盘是零点几毫秒量级，
  **不随行长度放大**，「整段重解析吃掉一帧」在这条负载上没有发生。叠加用户已定的「不接受任何格式跳变」，
  这条分支剩下的杠杆（调节奏、降级渲染）都没有帧证据支撑，因此不做。
- **不改行身份。** 证据没有把成本指到整列替换上：正文 body 求值中位 0.023 ms，开页那几秒也不在这里。
  按「先测后改」的约定留给有证据的那一轮。
- **不设阈值。** 每条指标的噪声底与不设的理由见取证记录；`Lane` 里只留 `openToInteractiveBudget` 一个位置，本轮为 `nil`。

**记录一条已知缺陷，不在本轮修**：长会话在反复重启时 App 崩溃，两个报告都是主线程 UIKit 布局断言
（`NSAssertionHandler → _UIIntervalFromCGRect → layoutSublayersOfLayer`），短会话连跑 6 次不崩。
它挡住的是 open 场景的多轮采样，不影响流式与翻页的结论。

## Alternatives considered

- **用 fixture 泵按档位喂增量。** 能在同机重复、长度可控，但用户明确选了真实宿主回合：泵出来的行没有宿主在背后，
  量到的不是用户会遇到的负载。落选。
- **流式期降级纯文本、结束再转 Markdown。** 这是能砍掉最多解析成本的一条，但结束那一刻整段重排、行高变化、
  正在读的位置会跳。用户明确不接受任何格式跳变；而帧证据又说这点成本只有零点几毫秒 —— 两个理由各自都足以否掉它。落选。
- **把帧时间阈值塞进 `make check`。** 离线门禁里没有设备与宿主，会变成假失败。落选。
- **用 `XCTClockMetric` 给 open 设闸门。** 噪声底 3.5×（长会话）/ 20.8×（短会话），预算得放到 20 s 以上，
  只能抓 2× 回归，还会被一次 65 s 的开页击穿。落选。
- **在用例进程里读 signpost 样本做断言。** `XCTOSSignpostMetric` 没有这个接口：手工调用会撞
  `Bad date range to search archive / _startDate null`（`MXMOSSignpostMetric.m:117`）。所以 `history-prepend`
  即使噪声底只有 1.18× 也做不成闸门 —— 写成常量只会是注释，也做不出「收紧必红」的反证。落选。
- **改用 Release 构型跑这条车道。** 绝对帧时才等于用户路径，但自动化启动参数只在 `#if DEBUG` 里，
  Release 只能纯手势驱动且依赖设备上已有凭据，可复现性下降。落选（代价记在取证记录的「未证明」里）。
- **把 `XCTMemoryMetric` 留在 open 的区间里。** `startMeasuring()` 手动起停时它在 harvest 阶段断言，
  等于拿「启动→可用」的内存数冒充「点开→可用」。落选：宁可这条不记内存。

## Consequences

- **这条车道能说什么、不能说什么**：它能给单次区间分布（从 xctrace 取，因为 XCTest 每迭代只报最慢那一次）、
  能给同机噪声底、能证明「某个具体区间没有随规模放大」。它不能替代 release 端到端时延，也不能把 Debug 的毫秒数
  当用户手上的帧时。
- **`openToInteractive` 的钟表这一轮没有可用结论**：5 个样本 4.802–16.868 s，被长会话的 UIKit 崩溃挡在 5 次以内。
  而 `transcript-body` 中位 0.023 ms 说明**那几秒不在建视图树**上；主因本轮没量到，是后续最该查的一条。
- **翻页的插入本身很便宜**（83 / 98 µs，且每次迭代都真插进了一页：转写行数 220 → 336 → 463 → 566），
  但**真手势没能叫出 top reach**（四次运行、两场会话），插入样本是走 `-WhaleOlderPage 1` 这条 DEBUG 入口量到的 ——
  同一条 store 方法，但少了手势那一环。按未证明记。
- **一条被纠正的错误结论**：上一轮记的「目标会话没有更早的页」是错的。宿主在 `session-3b319edf` 的 1.5 MiB 基线下
  还有 3 页（`before=898 / 557 / 30`）。拿到 `0 older row(s)` 的是 App 侧：转写缓存早已把它走到第一条 entry
  （缓存 `lastSeq=7791`），于是每次 reach 问的都是「比 seq 17 更早的行」。这条提醒后来的读者：
  **reach 的游标由缓存决定，「宿主没有历史」这个结论必须先在宿主侧证，不能从 App 的回答反推。**
- **真机一条无样本**：设备锁屏（`Code=-3 "Unlock iPhone to Continue"`），且手机侧拿不到 bootstrap token
  （中继对配对请求回 403，protocol-v1 §4 的设计），真机只能靠设备上已有凭据。这一条不进结论。
- **负向对照有两条是有效的**：短会话 vs 长会话（2.2×，方向对但两端离群）；静止页上同一条滑动也会产出
  `stream-flush` 样本（0.194 ms），任何流式预算都必须先越过这个基线。第三条（有页 vs 无页）没完成，
  因为目标会话当时没有更早的页。
