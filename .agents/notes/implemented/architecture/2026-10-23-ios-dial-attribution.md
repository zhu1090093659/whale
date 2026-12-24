# Agent Note: 拨号成本的归属（transport 分段仪表）

Status: implemented

## Problem

真机 `dial` 一直是 2.2–2.6 s，而同一链路下桌面 Node 客户端约 1.14 s；[前一条记录](2026-10-19-connection-reuse-and-dial-cost.md)用一次预热实验否证了「成本在 DNS/TCP/TLS 建立」，把矛头指向 WebSocket 升级本身，但**升级本身仍然是一个不可分的数**：`dial`（`resume()` → `hello` 应答）减 `hello`（写帧 → 应答）只剩一个「hello 之前」，里面 DNS、TCP、TLS、`101` 四笔账混在一起。没有分段，任何改动都只能靠猜——前一条记录的教训正是「先落地、后测量」。

## Decision

1. **让平台自己报这四笔账。** `URLSessionTaskMetrics` 是唯一分开给出它们的接口，而它只通过 `URLSessionTaskDelegate` 的 `didFinishCollecting` 交付。新增 `TransportTiming`（纯算术，输入是一组可手写的 `Phases` 日期）与 `TransportMetricsDelegate`（平台到 `Phases` 的适配器 ＋ 按 task id 记账的拨号起点），由 `BridgeClient` 的 session 持有。日志多一条 `LINK transport task=<id> tx= proto= reuse= pre= dns= tcp= tls= wait= ready=`。
2. **`dial` 行带上 `task=<id>`**：`transport` 行晚到（平台在事务结束时才交付），而跨一次拆除可能有两个 socket 在飞，靠 task id 对齐，不靠时间顺序。
3. **`pre` 单列**：`resume()` → 平台第一次 fetch 的那段是唯一纯客户端的钱（路径评估、会话记账、调度）。它与「网络」分开命名，否则「客户端有没有多余开销」这个问题永远混在 `tcp`/`wait` 里。
4. **DEBUG 驱动加 `-WhaleReconnectAfter <s>`**：一次抓取里要落一次重连，靠人把手机放下来是不可重复的。它调 `SessionStore.reconnect()`，与 App 自己的重建按钮同一条路。

读数见测量卡（`docs/evidence/2026-10-23-ios-dial-attribution.md`），结论是两句话：客户端自己只花 3–5 ms（`pre`），DNS 0 ms、TCP 与 TLS 各一个往返；唯一在动的是等 `101`（同一次运行内 1005 ms → 280 ms），那是中继/宿主那一跳。iOS 与桌面在同一条链路上的传输可用差 79–142 ms，不到一个往返。

## Alternatives considered

- **只在 `dial`/`hello` 上加更多字段**：落选。两个数已经证明「hello 之前」是一整块；再拆分需要平台的时间戳，而平台只在那一个回调里给。
- **用 Duo 模拟器出读数**：落选，且只允许用来判「这笔时间在哪个事务里」。模拟器共用 Mac 的网络栈，拿它的毫秒数当客户端成本会把宿主的网络当成手机的。
- **自建一个探针连接来读 `URLSessionTaskMetrics`**（例如 hello 之后再拨一条一次性的 socket）：落选。它给每次连接加一条真实连接与一份字节，仪表必须零运行期成本；平台实际上在 `101` 到达后约一个往返就交付了这条指标，不必等 socket 拆除。
- **恢复 origin 预热**：落选，已经被前一条记录否证过一次，本轮的 `wait` 读数给出的原因不同（成本在等 `101`，不在建立），重复它不会命中。
- **把 `wait` 也算进「客户端」并据此改客户端**：落选。同一次运行内 `wait` 从 1005 掉到 280，而客户端代码与链路 RTT 都没变——把它当客户端问题，会去优化一段自己不在其中的时间。

## Consequences

- 判据从「首次可用 2.552 s → 1.2 s」改写成「iOS 与桌面在同一链路上的传输可用差 ≤ 1 个往返」。后者可判定、不受中继冷热与手机网络类型影响；前者在旧路径上根本达不到（每往返 620 ms 时，TCP+TLS+101+hello 四个往返就是 2.48 s 的地板）。
- `transport` 行只在 DEBUG 之外也写（它只读平台已经交付的数据），但只有接了 delegate 的 session 会有——测试注入的 session 没有，所以单测覆盖的是纯算术，端到端由真机通道证明。
- 仪表把一条已知的客户端浪费照了出来，且不在 `dial` 里：回前台强制重连会掐掉重连循环里已经在飞的那次拨号，再叠 0.43 s + 0.87 s 两次退避（见测量卡的唤醒片段，掉线到可用 3.39 s）。这一项留给重连那条线去修，不在本记录的范围内。
- 下一个同类假设先跑 `transport`，不要再先落地后测量。
