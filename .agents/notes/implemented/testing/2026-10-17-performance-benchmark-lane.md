# Agent Note: 四条用户路径的无头性能基准

Status: implemented

## Problem

Remote/ 一侧此前没有可复现的性能测量：`Remote/Tests` 全是功能测试，没有一个计时用例；唯一的历史数字（5 MiB / 1280 条目 render 0.9 ms、0.6 MiB / 20000 条目 13.5 ms）是 `swiftc -Onone` 下的一次性观察，写在 [iOS 单帧上限与投影移出主 actor](../architecture/2026-10-16-ios-large-frame-projection-off-main.md) 里。它既不是 release 产物，也不能重复跑。

那条记录还留下一个未决问题：`transcript = items` 之后的观察失效与视图更新仍在主 actor 上，「行数极多时（例如十万行）的成本本轮没测」，并注明需要单独证据。

没有基线时，「变快了」只能是声明。

## Decision

- 新增 `Remote/Sources/RemoteKitBench/`（可执行 target），`make bench` 一条命令跑完。口径固定在 release 产物（`swift run -c release`），debug 数字不进结论。
- 场景按用户操作分组，两种规模：典型 1,000 条 entry、尾部 20,000 条 entry —— 这是用户确认的真实量级（典型数百至数千，尾部落在一两万），不是十万。
- 每个场景的注释块写明用户操作 / 工作量 / 计时区间 / 排除了什么。fixture 全部由 `Fixtures.swift` 的常量与下标生成，不读磁盘、网络或会话库。
- 只出诊断数字：不设阈值、不做通过判定，`make bench` 不进 `make check`。
- 基准以 `import RemoteKit` 驱动，不加 `@testable`，也不为测量新增任何生产导出。

## Alternatives considered

- **把基准放进 `Remote/Tests`，用 `swift test --filter` 跑**。开工时的判断是 `TranscriptStreaming` 的那组方法是内部实现、外部模块不可见，因此计划走 `@testable` 路线。实测推翻了这个前提：成员是显式 `public`（`appendStreaming` / `appendUserMessage` / `settleStreamingRows` / `applyToolCallDelta` / `applyToolResultDelta`），extension 本身没有访问修饰符不影响成员的可见性，可执行 target 以普通 `import` 就能驱动全部四条路径。落选：可执行 target 不动测试 target 的构建，也没有 XCTest 与 swift-testing 混用的边界问题。
- **设阈值做成门禁**。没有校准过的同机噪声底（同一份代码跨轮次可差 10–20%），而 `make test` 是离线快速门禁；把机器敏感的计时塞进去会让门禁变脆。落选：等有多轮同机样本与 CI runner 证据再定阈值。
- **为测量新增生产导出或加 `@testable`**。为测量而放宽生产 API 是倒置的依赖方向。落选。
- **直接压十万行**。与用户确认的真实规模不符，会把结论引向不存在的用户路径。落选：尾部取 20,000。

## Consequences

- 首次可用基线（release、Apple M5、单进程、每场景 1 次不计数 warm-up + 7 次计时、中位数），量于卡片重复构建修复**之前**：20k entry / 14000 行时 `render` 73.1 ms、缓存编码 66.6 ms、解码 63.5 ms；1k entry / 700 行时分别是 3.59 / 2.54 / 3.05 ms。往回翻页（页拼接 + 头部插入）63.6 / 3.23 ms；流式 500 事件 6.79 / 1.23 ms；锚点重算 0.58 / 0.03 ms。
- `render` 这一项此后已被 [快照渲染只为一行建一次卡片](../bug-fix/2026-10-17-single-card-build-in-snapshot-render.md) 改动，同机现为 33.5 / 1.50 ms。其余口径未变；引用这些数字时要区分「修复前基线」与「现状」，不要混用。
- 这些大数字**都不在主线程**：`persistCache` 走 `Task.detached(priority: .utility)`，快照 render 走 `renderOffMainActor`，缓存读取走 `offMainActor`。因此它们不能直接当作「用户可感知卡顿」的证据；用户能感觉到的部分更可能在 SwiftUI 层，而那一层本 lane 测不到。
- 附带诊断（观察值，不在计时区间内）：同一 payload 连续 render 两次，1k 与 20k 两档的 id 重合都是 0 条 —— SwiftUI 看到的是整列替换，不是增量。
- 同一份代码在不同轮次之间绝对值可差 10–20%（缓存编解码最明显），跨机更不可比。可引用的是同机 before/after 与负向对照，不是跨轮绝对水位。
- 阈值、门禁、真机帧时间都不在本轮范围。
- 「用户能感觉到的部分更可能在 SwiftUI 层，而那一层本 lane 测不到」这条缺口，2026-10-22 由 [会话界面的 UI 帧时间车道](2026-10-22-session-ui-frame-lane.md) 补上了一半：有 Debug 构型下的真手势与真宿主回合、有四个 `os_signpost` 区间、有同机噪声底。仍缺 release 构型与真机样本，两条都写在那条记录的「未证明」里。

## 相关

- 首个用这条 lane 证明并修掉的浪费：[快照渲染只为一行建一次卡片](../bug-fix/2026-10-17-single-card-build-in-snapshot-render.md)。
