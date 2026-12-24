# Agent Note: 协议测量通道（不含手机）

Status: implemented

## Problem

[真机测量通道](2026-10-19-device-measurement-lane.md) 有两个缺口：设备锁屏时跑不了；而且它测的是「协议 + 手机应用栈」的合数，**分不出「链路慢」与「手机解码/渲染慢」**。

已有的 [协议探针](../../../../scripts/ios-probe.mjs) 能把协议面跑通，但它把每一帧原文都打出来，既没有计时也没有字节统计，回答不了任何时延问题。

## Decision

新增 `make probe-relay`（`scripts/probe-relay.mjs`）：对可配置 origin 采样 `hello`、`session.list`、`session.titles`（前 20 个 id）与最近 3 场会话的 `session.snapshot`，每个方法都给全部原始样本、中位数与 p90（nearest-rank，与 `measure-card.py` 同一规则），并统计整轮字节与帧数。指标名与真机卡片对齐：`dial / hello / rtt / req / res / fetch / turns`。

两条实测得到的实现事实：

- **配对令牌必须从 loopback 取。** 中继对 `GET /remote-bridge/pair/token` 回 403（`{ok,error,reason}`），不会把这个路由交给宿主；脚本先问被测 origin，被拒再退回 `PROBE_TOKEN_ORIGIN`，卡片写明这次令牌由谁提供。任何「让中继 origin 自己发令牌」的设计都跑不通。
- **WS 握手只能走 HTTP/1.1。** 中继在 ALPN 上会选 h2，而升级握手在 h2 上无法完成；平台 WebSocket 成功连上这件事本身就是「本次没走 h2」的证明，脚本不强制也不降级协议。

## Alternatives considered

- **只保留真机通道**：落选。锁屏即不可跑，且合数无法归因；本轮正是靠这一条把「字节 × 传输」与「协议/宿主序列化」分开的。
- **扩展 `ios-probe.mjs`**：落选。它的用途是把每帧原文摊开给人看，加计时会把两种用途挤进一个出口；新脚本复用了它的配对代码但保留各自的口径。
- **在宿主侧埋点来分离**：落选（本轮）。宿主侧改动要重启桌面宿主，而本会话正跑在那个进程里；协议通道已经能在不改宿主的前提下给出同类证据。

## Consequences

- `dial` 是 DNS/TCP/TLS/Upgrade 的合成数，卡片里不拆分；要拆得用 `curl` 分级计时另行取证。
- 活会话的 snapshot 字节在两次运行之间会变（同一轮内 5 个样本一致），所以快照体积只能按「当轮」比较，不能跨轮当常量。
- 每跑一次会 mint 一枚一次性令牌并留下一条配对设备记录；宿主没有撤销路由，这些记录只留在宿主进程里，不进仓库。
