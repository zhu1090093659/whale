# Agent Note: 回前台立即探测一次，而不是等 watchdog 的墙钟读数

Status: implemented

## Problem

真机日志里有一条读起来很吓人的行：

```
t=+1638.606s LINK watchdog: no frame for 1404.6s, dropping the socket since=1404.6s
```

1404.6 秒不是"链路静默了 1404.6 秒"，是**进程没在跑**：挂起期间定时器不走，醒来后 watchdog 读到的是墙钟差值。读数量纲本身没问题（它读的就是"最后一次收到帧到现在"），问题在**触发时机**。

`SessionStore.foregrounded()` 已经在离开超过 `suspensionThreshold`（10 s）时强制换 socket，所以长挂起这条路是盖住的。剩下的缝只有一格：**离开不足阈值、而 socket 其实已经死了**。这一格原来要等 watchdog 的下一次读数（每 2 s 一次，20 s 才丢），也就是人对着一条死链最多看 20 秒。日志里 `t=+1735.960s scene active after 0.9s away; keeping the socket` 正是这一格（那一次是重连循环已经在退避重试，所以没被它拖住，但缝是真的）。

## Decision

保留 socket 的那一支里，回前台立刻用**协议自己的 `ping`**（v1 §1，客户端可发、宿主立刻回 `pong`）探测一次，给 3 秒期限；期限到而这一条 `ping` 之后**任何**帧都没进来，就按死链路处理——动作与 watchdog 的 `.drop` 完全相同（`socket = nil` + `cancel(.goingAway)`），让重连循环重建。

三处细节是刻意的：

- **锚点取在写之前**：写的过程中到达的帧也算答（一条此刻正在说话的 socket 是活的），晚取时间戳会把这件事丢掉。
- **任何帧都算数，不只 `pong`**：判定是时间戳，一条在推事件的 socket 就是活的；watchdog 的空闲读数也是这么刷新的。
- **期限是纯函数**（`BridgeClient.foregroundProbeVerdict(sentAt:now:lastReceived:)`）：三格 `tooEarly` / `healthy` / `dead`，测试不需要 socket，也不需要真的睡 3 秒。

不动 watchdog 的三个阈值（2 s / 8 s / 20 s），不动线路格式，不新增帧类型。

## Alternatives considered

- **回前台一律强制换 socket**。落选：那就把连接复用与 TLS 会话缓存每次解锁都扔掉一次（`2026-10-19` 那条决策量过 dial 的成本），而且一次 1 秒的控制中心误触也会付一次 1.5–3 s 的重连。
- **把 watchdog 的 drop interval 调小**。落选：那是把兜底变成常态——空闲但健康的链路也会被误杀，代价分摊到每一次静默。
- **"修正"那条 1404.6 s 的读数**（比如挂起时暂停计时）。落选：读数没有错，它报的就是墙钟；错的是"回前台之后还要再等一个完整空闲阈值"这件事，而那不是靠改读数能解决的。
- **在 App 层再加一套时限**。落选：第二份状态，而且 App 层不知道 socket 的最后一帧时刻。

## Consequences

- 短时离开回家时 socket 已死：最多 3 秒被发现，而不是 20 秒。
- **明确不做**：宿主在 3 秒之后、20 秒之前才回帧的那一段（进程刚恢复、radio 慢恢复、宿主排队）这次探测已经过去、不会补第二次——之后"静默多久算死"只有 watchdog 的连续读数能回答，再建第二套时限就是把兜底复制成常态。
- 每次短时回前台多发一条 `ping`（§1 之内的一帧，字节数与 watchdog 的探针相同）。
- 端到端没有自动化测试：仓库里没有进程内 WebSocket 假宿主，`LiveBridgeTests` 要外部 `BRIDGE_IT_BASE`。被覆盖的是纯函数判定与"链路不活就一帧都不发"的守卫；"探测真的掉线并重连"只有真机日志能证，本次未取到。
