# Agent Note: 链路失败要说原因，旧错误要自己退场

Status: implemented

## Problem

2026-10-17 11:02 的一次真机事故：Pair 面板上挂着红色横幅
"pairing failed: pairing needs a live connection first (currently retrying#6 in 14.4s)"，
而同一地址在 16 秒后的 11:02:58 自己连上了（`hello ok auth=paired state=live`）。
两件事叠在一起才让人以为"配对坏了"：

- **横幅说谎**：它是那一刻的事实，却没有过期机制；链路变活以后它照旧显示，读起来像当前状态。
- **原因被吞掉**：日志里每次都写着 `retry #N (hello was cut off by a dropped connection)`，
  而 `LinkState.retrying` 只带 `attempt` 与 `delaySeconds`，界面因此只能显示"还要等 14.4 秒"，
  这恰恰是唯一不可操作的那一半信息。
- 另外：手机其实一直存着有效设备令牌（`PAIR stored device token loaded`、`auth=paired`），
  根本不需要重新配对，但屏幕上没有任何一句话说明这一点。

## Decision

- `LinkState.retrying` 带上 `reason: String`（来源是 `BridgeClient.describe(error)` 已经在日志里用的那句话），
  并新增 `retryReason`：`retrying` 与 `failed` 共用同一个出口。`label` 保持不变，仍是"retrying#N in Xs"。
- Pair 面板：`onChange(of: link.isLive)` 时清掉旧横幅（仅当仍未配对）；失败横幅与"未连接"提示都追加
  `— link: <原因>`；已配对且链路活时，提示改为"已配对为 <device>，链路正常"。
- 不自动关闭面板：人在输令牌的中途，链路变活就弹走会丢草稿。

## Alternatives considered

- **只保留 label**：等待时长不是人能处理的信息，落选。
- **把 reason 放进 SessionStore 的另一个字段**：与 `LinkState` 形成两个可能互相矛盾的真相来源，落选。
- **链路变活就自动 dismiss 面板**：会吞掉正在输入的令牌，落选。
- **在服务端/宿主侧改文案**：这段文案由客户端拼装（宿主只回 hello），宿主改不了，落选。

## Consequences

- `LinkState` 是公开枚举，多了一个关联值：所有穷尽 switch 都要处理（当前只有 `RootView` 的 `case .retrying:`，无需改）。
- 原因字符串来自底层错误的描述（未本地化），英文；界面其余文案本来也是英文。
- 横幅只在"链路变活且仍未配对"时清除；已配对后它本来就会换成 unpair 分组。
- 用例：`LinkTests.retryCarriesReason`（label 短、原因在、`live` 无原因、`failed` 复用同一出口），全套 143 条通过。
