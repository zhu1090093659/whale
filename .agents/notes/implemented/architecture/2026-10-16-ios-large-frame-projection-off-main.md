# Agent Note: iOS 客户端单帧上限提到 10 MiB，投影移出主 actor

Status: implemented

## Problem

大会话在 iOS 端打不开：桥侧按「整帧先缓冲再解析」把单帧限制在 256 KiB（[protocol-v1.md](../../../../docs/protocol-v1.md) §2），
基线塞不进一帧时只能回 `snapshot-too-large`，客户端于是连历史都看不到。需求是把客户端这一侧的上限提到 10 MiB。

但收得下不等于画得出。客户端的行投影 `SnapshotRenderer.render` 此前跑在 `SessionStore` 的主 actor 上：真机日志里同一份
124432 字节的基线出现过两次 `SYNC snapshot(open)`，一次 28 ms、一次 232 ms。如果这份成本随帧大小线性增长，10 MiB 就
意味着主 actor 上数秒级的同步占用——把「打不开」换成「卡住」。

同时 `hello` 的 `cap` 只声明了 `session.stream.v1`。桥侧只能凭客户端的声明决定要不要发一份裁剪过的基线（丢掉客户端
渲染不了的最老记录）；不声明就保持今天的行为。

## Decision

- `ProtocolV1.maxFrameBytes` 取 10 MiB（`10 * 1024 * 1024`）。注释写明它是整帧缓冲的安全边界，不是分页大小、也不决定
  一次发多少。它同时是 `Envelope.decode` 与增量侧的接收判定。
- `hello` 的 `cap` 增加 `session.snapshot.trim.v1`（`ProtocolV1.clientCapabilities`），payload 改由
  `ProtocolV1.helloPayload` 单一构造，测试断言的就是这条帧本身。
- `SessionStore.loadSnapshot` 的投影移到主 actor 之外：`nonisolated static renderOffMainActor` 经
  `nonisolated static offMainActor`（`Task.detached`）执行 `SnapshotRenderer.render`，只把 `Result` 带回主 actor。
  日志里的 `in %.0fms` 只计渲染本身，不含跳线程的等待。
- 写回前用 `sessionID == selectedSessionID` 守卫：`open(sessionID:)` 与 `closeSession()` 都会切会话，晚到的基线现在被
  丢弃并记一行日志，不再写进另一个会话。
- 可观察状态的更新顺序与语义不变（`transcript` / `lastSeq` / `lastSnapshotAt` / `busy` / `errorMessage`，以及
  `unknownTypes` 的日志行）。
- `SnapshotRenderer.render` 保持 `static`、无状态、纯函数——这既是它能离开主 actor 的前提，也是它不许被改回去的理由。

## Alternatives considered

- **只改上限，不动投影**：10 MiB 的投影留在主 actor 上，最坏情况没有上界；而搬移的代价只是一个 `Task.detached` 跳转。
  落选。
- **在 `BridgeClient`（actor）里渲染**：接收循环是这条连接的心跳与所有请求的唯一通路，把渲染串进去会让一次大会话的
  投影压住 ping/pong 与请求超时判定；而且渲染结果要与 `SessionStore` 自己的状态一起原子更新，界线上更别扭。落选。
- **给 `SnapshotRenderer.render` 加 `@MainActor` 或改成 actor**：它是纯函数，加隔离只会把成本挪回主 actor；改成 actor
  要为每次投影付一次跳转与排队，而没有任何共享状态需要保护。落选。
- **用 `Task { }` 而不是 `Task.detached`**：`Task` 继承创建时的 actor 上下文，在主 actor 上调用时闭包仍在主 actor 上跑，
  等于没搬。落选。
- **分页或增量渲染**：属于 host 侧与协议变更，不在客户端这一半的范围内。落选（本轮）。

## Consequences

- 实测（macOS 26，arm64，`swiftc -Onone`，本机）：5 MiB / 1280 条目的合成基线 `render` 0.9 ms；0.6 MiB / 20000 条目
  13.5 ms。主 actor 上真正被搬走的成本是毫秒量级，与「10 MiB 就是数秒卡顿」的线性外推不一致；真机日志里的 28/232 ms
  是从发请求开始计的（含网络往返与 `Envelope.decode`），不是 render 本身。这次搬移按边界保险看待，不算修好了某个
  已被证明的可感知卡顿。
- 仍未解决、需要单独证据的一项：`transcript = items` 之后的观察失效与视图更新仍在主 actor 上，行数极多时（例如十万行）
  的成本本轮没测。上限提高之后，那才是最可能的主 actor 成本。
- 真实 10 MiB 帧的端到端打开未在本轮证明：桥侧的上限属于 host 侧的另一半变更。本轮只证明客户端收得下、声明得到、
  画得出。
- **上限真正生效还差传输一层**（下一轮补上）：`URLSessionWebSocketTask.maximumMessageSize` 默认 1 MiB，超过不是拒绝
  而是断连（`Message too long`）；把上限提到 10 MiB 却不改这一项时，1.87 MB 的基线一到就断。修法与后续的分页记录见
  [2026-10-16-ios-history-paging-and-unreadable-sessions.md](2026-10-16-ios-history-paging-and-unreadable-sessions.md)。
- 晚到的基线被丢弃是新增行为：`closeSession()` 之后再落地的快照不再把行写回一个已经关掉的会话视图。
- [protocol-v1.md](../../../../docs/protocol-v1.md) 正文仍写着 256 KiB：`docs/` 是冻结契约，本轮不动它；这份记录的
  到期更新归 host 侧那一半变更。
