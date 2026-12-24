# Agent Note: 强制重连不掐在飞的拨号，也不睡自己造成的退避

Status: implemented

## Problem

真机日志（2026-10-23，测量卡（`docs/evidence/2026-10-23-ios-dial-attribution.md`） 的卡片 A）里，从掉线到可用是 3.39 s。这串时间被拆开后有一笔是纯浪费：

```
t=+431.604s LINK watchdog: no frame for 91.0s, dropping the socket
t=+431.637s LINK retry #1 in 0.43s …
t=+432.074s LINK dial …                     ← 重连循环已经在拨号
t=+432.435s LINK forced reconnect (foreground)   ← 回前台又调了一次
t=+432.438s LINK socket died / retry #2 in 0.87s  ← 把它掐了，重新退避
t=+433.331s LINK dial …                     ← 再拨一次
```

`reconnectNow` 的契约是「把这个 socket 弄走、跳过退避」，于是它对**正在拨号的** socket 也照样取消。可回前台的意图是「我要一条能用的链路」——而当重连循环已经在拨号时，那个意图正在被满足。掐掉它等于把已经花掉的一个往返丢掉，再从退避重来。

同一条路径上还有第二笔纯等待，来自同一个「跳过退避」的意图落不了地。用户在 socket 还活着时按重建（驱动里是 `-WhaleReconnectAfter`），真机日志：

```
t=+18.200s LINK forced reconnect (user)
t=+18.208s LINK socket died: 未能完成该操作。Socket未连接 (since=4.0s)
t=+18.209s LINK retry #1 in 0.42s (未能完成该操作。Socket未连接)
t=+18.650s LINK dial …                     ← 450 ms 之后才拨号
```

这一格取消的是一个**活着的** socket，所以根本没有退避可取消：退避在重连循环的 `catch` 里、由这次取消引起的失败**之后**才算出来，而那个 `catch` 只看得到「一次失败」，看不到这次失败是谁造成的。`retrySleep?.cancel()` 取消的是一个还没被创建的对象，那 0.42 s 随后照睡。（同一场景在测量卡 B2 上的口径是 486 ms，差值来自抖动。）

## Decision

`reconnectNow` 按链路状态决定动作，规则抽成纯函数 `BridgeClient.forcedReconnectPlan(state:)`：

| 状态 | 动作 | 理由 |
| --- | --- | --- |
| `live` | `cancelLiveSocket` | 有一个在用的 socket 挡路，取消它 |
| `connecting` / `retrying` | `keepInFlightAttempt` | 重连已经在进行，调用方想要的「现在」已经成立 |
| `idle` / `failed` / `closed` | `skipBackoff` | 没有 socket 也没有尝试，只剩退避可跳 |

退避在**三种情况下都跳过**：`now` 是这次调用的全部意义，剩下的活无论是一次在飞握手还是一段睡眠，都不该再等。日志在保留尝试时写明 `, keeping the attempt already in flight`，真机日志因此能直接看出走了哪条分支。

但三格的落地方式并不相同，这一点原来的实现没写清：`idle/failed/closed` 没有睡眠，`connecting` 没有睡眠，`retrying` 的睡眠当场取消——这三格都在 `reconnectNow` 返回前就生效了。唯一落不了地的是 `live`：它取消的是一个活着的 socket，**它引起的失败要到本函数返回之后**才被循环 `catch` 到。

所以 `live` 这一格武装一个一次性标志 `skipBackoffArmed`，由循环的 `catch` 在算退避之前消费。要不要睡由纯函数 `BridgeClient.retryVerdict(attempt:skipBackoff:policy:randomFraction:)` 决定：`.dialNow` 不写 `retrying` 状态、不写 `retry #N in X s` 行、不睡，直接进下一轮拨号；`.backOff(延迟)` 照 `ReconnectPolicy` 的抖动曲线走，与改动前逐字相同。日志把这条分支写在明面上（`retry #1 now, no backoff: a forced reconnect ended this socket (...)`）。标志在它武装的那一次失败上被消费，`start()` 也会清它——否则一次没等到失败的武装会让之后真实掉线的第一段退避被白白跳掉。

## Alternatives considered

- **在 `SessionStore.foregrounded()` 里判断**：落选。状态属于传输层，`reconnectNow` 还有第二个调用方（用户的「重建」按钮），规则写在一个公共入口上才不会两处漂移；写在 store 里，另一个调用方仍然会掐掉在飞的拨号。
- **把 `reconnectNow` 改成幂等的「确保在拨号」**：落选。它对 `live` 的 socket 必须真的取消——那是用户按重建时的唯一手段，也是前台发现 socket 已死时的唯一手段。
- **让回前台等现有的退避（0.44 s）自己结束**：落选。那笔退避正是「现在」两个字要跳过的部分；测量卡里它和 0.87 s 一起占了 1.30 s。
- **在 store 里加一条「正在进行中就别再问」的短路**：落选。它只挡掉第二次调用，挡不住第一次调用掐掉在飞的拨号——而测量卡里被浪费的正是后者。
- **让 `reconnectNow` 自己拨号，不等循环**：落选。那样拨号者会有两个（循环的 `catch` 与 `reconnectNow`），正是这次要避免的重复拨号。
- **把退避的睡眠对象在取消之前就建好**：落选。退避时长取决于失败发生时才确定的 `attempt` 与随机抖动，提前建只能建一个不知道多长的睡眠；改成「先等后算」等于把 `ReconnectPolicy` 的曲线搬到循环之外，成本比一个一次性标志大。
- **按「上一次失败原因」判断要不要跳过**：落选。原因字符串分不出来：自己被掐掉的 socket 与真的掉线抛的是同一句（`未能完成该操作。Socket未连接`），按它判断会把真实掉线的退避也跳掉。
- **在 `SessionStore` 里记「重建后忽略下一次失败」**：落选。退避与 `attempt` 都在传输层，store 看不到循环手里的 sleep 与计数；写在上面只会多一处会漂移的状态。

## Consequences

- 回前台触发的强制重连：改前 2.559 s（两次拨号 + 两段退避），改后 1.273 s（一次拨号 + 对齐）。省下的 1.286 s 就是一次废弃拨号加两段退避。
- 用户在拨号期间按「重建」不再重启这次尝试；链路进入 live 的时刻因此**更早**，不是更晚——被保留的那次尝试本来就比新起一次早。
- 规则是纯函数，`ForcedReconnectTests` 三个用例钉住三种状态；端到端证据是测量卡里的 `-WhaleWakeRace` 抓取（同一顺序的 `backgrounded()` → `reconnect()` → `foregrounded()`）。
- 用户按重建（或 `-WhaleReconnectAfter` 驱动）的强制重连：改前 450 ms（t=+18.200s 触发 → t=+18.650s 拨号），改后 13 ms（t=+18.385s → t=+18.398s）；两次抓取里重连之后都只有一个 `dial`。省下的 437 ms 就是那段退避的全部。
- 日志口径变了一处：被强制重连打断的那次失败不再打印 `retry #N in X s` 与 `state=Reconnecting…`，换成 `retry #N now, no backoff: …`；真实掉线那一行的形状一字未改。
- `ForcedReconnectTests` 五个用例：三个钉 `forcedReconnectPlan`，两个钉 `retryVerdict`（强制失败不睡；普通失败仍按 500 ms 基数、20% 抖动走，钉到 0.5 s 与 1.6 s）。
- 这条修复**没有**动退避曲线本身：掉线后第一段 0.44 s 的退避仍在，它属于 `ReconnectPolicy`，与本决策无关。
