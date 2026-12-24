# Agent Note: 连接复用与拨号成本的归属

Status: implemented

## Problem

真机实测：`LINK hello ok` 报 `dial=2549ms` 与 `dial=2429ms`（真机测量卡（`docs/evidence/2026-10-19-device-link-measurement.md`）），而同一链路下桌面 Node 客户端只花约 1.14 s。首次可用 `+2.552 s` 里，`dial` 是最大的一块。

原因写在代码里：`runOneConnection` 每次尝试都新建 `URLSessionConfiguration.ephemeral` 与 `URLSession`，`teardownSocket` 再把会话作废。于是**重连时把连接池和 TLS 会话缓存一起丢掉**——那正是手机上最贵的两样东西，丢在最不该丢的时刻。

当时另有一个假设：启动时不付任何前置成本，用户按下 App 才开始 DNS/TCP/TLS，所以先付一次同源请求的钱就能让首次升级变快。这条假设先落地为 `OriginWarmUp`，随后被同一台真机否证。

## Decision

1. **一条 session 贯穿生命周期**（保留）。`BridgeClient` 持有一个 `private let session: URLSession`，`teardownSocket` 不再作废它；`waitsForConnectivity = false` 与 `timeoutInterval = 20` 保持不变。它的收益**尚未在真机复测**——它与预热同一次落地，没有单独的前后对照；留下的理由是它不花运行期成本：少建一个对象，不少一个字节，也不多发一个请求。
2. **origin 预热已删除**（否证）。`OriginWarmUp`、`ProtocolV1.httpRootURL(of:)`、`start()` 与 `reconnectNow(_:)` 的两处调用、`stop()` 里的取消，以及那条 `WARM` 日志行一起移除。

### 否证：origin 预热（2026-10-19，真机 iPhone 17，同一次运行）

预热每次都**先完成、后握手**：

```
t=+1.492s  WARM origin root https://8957f5eb13560cdc.dsh-market.com/ in 1286ms
t=+2.833s  LINK hello ok ... dial=2626ms hello=625ms
t=+32.712s WARM origin root ... in 1146ms
t=+34.553s LINK hello ok ... dial=2476ms hello=606ms
```

四个数：预热 1286 ms 与 1146 ms，紧随其后的 `dial` 2626 ms 与 2476 ms。预热确实跑在握手之前并且完成了，`dial` 却和改动前的 2549 / 2429 ms 同一量级——**没有动**。于是「成本在 DNS/TCP/TLS」被否证：预热已经替升级付掉了连接建立，省下的那一段对 `dial` 没有贡献。剩下的约 2 s 坐在 **WebSocket 升级本身**，不在预热能碰到的连接建立里。

一个每次启动、每次回前台都发、实测零收益的请求不再保留。

## Alternatives considered

- **只做预热、不做复用**：落选，而且现在更彻底——预热已被否证，单靠它没有可测收益；复用仍在。
- **只做复用、不做预热**：当初落选的理由是「复用在第一次冷启动时无从复起」；否证之后它就是交付状态。第一次冷启动的 `dial` 成本仍未付，只是它不在 DNS/TCP/TLS——接下来该量的不是连接建立，是升级本身。
- **保留预热当作「反正也不费什么」的启动动作**：落选。代价不是零：每次启动与回前台各一次网络请求、一条日志行、一份要维护的可注入 seam，而实测收益是零。
- **靠 HTTP `Connection: keep-alive` 头**：落选，无效。URLSession 的连接池由会话对象拥有，不是由请求头决定；头存在与否都不改这条路径。

## Consequences

- `WARM` 日志行不存在了；`dial=` 仍是判据，而且现在它指向的地方更明确：升级。
- 复用的池可能把一条中继已经关掉的连接交给升级——在既有重试策略下这就是一次普通的 dial 失败，不是新路径。
- 第一次冷启动的 `dial` 仍是 2.4–2.6 s。要动它必须量升级本身（请求头、中继那条 WebSocket 路径、`hello` 之前的往返），而不是连接预热。
- 教训写在测量卡上：这次是「先落地、后测量」，多付了一个版本的维护成本才拿到否证。下一次同类假设，先测 `dial` 再决定留不留。
