# Agent Note: 链路时延与稳定性的可观测埋点

Status: implemented

## Problem

本仓要把「网络稳定性」和「网络传输时延」变成可排序的数字，但两侧都测不出来。

客户端侧：`Remote/Sources/RemoteKit/BridgeClient.swift` 里一次时钟都没读，握手耗时、每请求往返、请求级字节数、首次可用时间、断线发现延迟、重连对齐耗时全部不可观测；只有 `session.list` / `board.snapshot` / `session.prompt` 三处手工夹了毫秒，其余方法没有任何时长。[M2 实测](../../../../docs/ios-m2-evidence.md) 里的「升级握手 2.68 s、往返 0.5–0.9 s」是事后对两行时间戳做差得来的，不是日志里的值。

宿主侧：`dsh-remote-bridge` 只有一个 `console.log` 汇，字节数算出来只为执行帧预算随后丢弃（`connection.ts:848`、`dsh-frames.ts:595`），没有时长也没有字节。

没有这些字段时，「变快了」只能靠人工读时间戳。

## Decision

只**在既有日志行的尾部追加字段**，不新增行、不改任何超时常量、不动协议：

| 事实 | 行 | 新增字段 |
|---|---|---|
| 握手拆两段 | `LINK hello ok …` | `dial=<ms> hello=<ms>` |
| 每请求往返与字节 | `RECV … res id=K ok=B` | `rtt=<ms> req=<B> res=<B>` |
| 首次可用 | `LINK state=live …` | ` +<s.mmm>s` |
| 断线发现 | `LINK watchdog: no frame for <s>s, dropping …` / `LINK socket died: …` | `since=<s.s>s` |
| 重连对齐 | `SYNC aligning start (<reason>)` / `SYNC aligned (<reason>) in <ms>ms` | 新成对边 |
| 基线取数 | `SYNC snapshot(<reason>) … in <ms>ms` | `fetch=<ms>` |

一个 `MonotonicClock`（`DispatchTime` uptime 纳秒）替换了 watchdog 原来的 `Date()` 锚点，这是本轮唯一的非纯追加改动，目的是让「空闲多久」和「距上一帧多久」读同一个钟；阈值语义不变。

证据：`cd Remote && xcrun swift test` → 430 tests / 56 suites 通过；新增 `AlignmentTimingTests` 断言对齐边包住快照取数、且既有前缀 `) -> N rows, lastSeq=K, T turns in ` 不变。

## Alternatives considered

- **新增独立的 `METRIC` 行**：落选。会把现有日志体积统计与既有解析切口打乱，且同一事实出现两个家。
- **只测客户端、不测宿主**：本轮落选，但原因是重启代价而不是价值——没有宿主侧耗时，「服务器慢」与「链路慢」就无法分离，所以它是被推迟而不是被否掉。
- **用 `Date()` 计时**：落选。墙钟跳变会让重连与空闲判定出现负值。

## Consequences

- 日志每行多几个字段，解析契约固定为「行尾追加」，既有解析器只需忽略未知字段。
- Debug 与 Release 输出同一组字段，测量结果不依赖构建配置。
- 宿主侧本轮不动：改它必须重启桌面宿主，而本会话正跑在那个进程里（PID 83462）。宿主侧的时长与字节日志留作后续，届时一次性重启。
