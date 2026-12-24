# Agent Note: 推送两条投递路径的载荷一致性

Status: implemented

## Problem

推送新增中心中继（`account.dsh-market.com`）后，系统存在两条互斥的投递路径：本机有 APNs 私钥走直连（direct），没有私钥但持有 relayToken 走中继（relay）。

最初实现中继时（commit `bf09cd2`、`a579da6`），重点集中在 Worker 鉴权、JWT 重算、三档去重限流和基础信封补齐上，但在载荷细节上遗留了两处与直连路径的不一致：
1. **通知载荷遗漏 `w`（工作区短名）**：当时误认为通知只需保留最少键集，在文档中写下了「载荷只有四个键（`aps` / `s` / `st` / `url`），工作区短名收下就丢」的旧断言，未将 `w` 编入载荷；
2. **实况卡载荷遗漏 `dismissal-date`**：协议 §29.3 规定，当会话不再在名册上（会话结束且被移除）时，卡片必须在送达时立刻消失（通过 `aps` 的 `dismissal-date` = 投递时刻 Unix 秒实现）。桥此前发给中继的请求体未传递此信号，服务端也未在载荷中补齐 `dismissal-date`，导致走中继的卡片在该立刻消失时仍然驻留在锁屏直到 90 秒后的 `stale-date`。

**为什么必须两条路一致？**
投递路径是部署透明的基础设施选择，用户在锁屏和通知中心看到的内容和生命周期必须完全同一：
- 通知如果没有 `w`，同一项目在走直连的自托管 Mac 上能看见工作区短名标识，走中继的托管 Mac 上却看不见，破坏多项目识别体验；
- 实况卡如果缺少 `dismissal-date`，已关闭的会话卡片在直连下立刻消失，在中继下却变成悬挂 90 秒的僵尸卡，破坏 ActivityKit 交互预期。

## Decision

两仓协同补齐载荷差异（服务端 commit `c0c2eb2`，桥侧 commit `51c8eb53e`，契约冻结在 [docs/account-and-subscription.md §10.4 与 §10.6](../../../../docs/account-and-subscription.md#104-post-v1pushrelay) 以及 [协议 §36](../../../../docs/protocol-v1.md#36-推送中继2026-10-30独立变更)）：

1. **通知载荷补齐 `w` 键**：
   - 服务端 `alertPayload` 接收可选的 `workspace` 参数。请求体收下的 `workspace` 若为非空字符串，在 `aps` 之后、`s` 之前写入 `w: space`；空串或非字符串时该键缺席。
   - 载荷严格为 `aps` / `w` / `s` / `st` / `url` 五个键，键名、位置和取值与桥直连载荷逐字一致；正文、工具名、路径依然绝不进载荷（协议 §28.4）。
2. **实况卡请求体与载荷补齐 `dismiss` / `dismissal-date`**：
   - 桥侧（`dsh-web/packages/dsh-remote-bridge/src/host/relay.ts`）：在 `RelayLiveActivityRequest` 中追加可选字段 `dismiss?: boolean`。桥读取直连载荷已做出的判定（`notification.aps['dismissal-date'] !== undefined`），仅在为真时向中继请求携带 `dismiss: true`（缺省不传 false，避免旧服务兼容负担）。
   - 服务端（`Server/go/internal/api/push.go` & `apns.ts`）：解析请求体中的 `dismiss`；在 `liveActivityPayload` 中，当 `dismiss === true` 时，在 `aps` 中补入 `dismissal-date: timestamp`（取值与 `stale-date` 同源，均为中心投递此刻的 Unix 秒，与直连逐字一致）。
3. **补齐后如何断言**：
   - **桥端测试**（`packages/dsh-remote-bridge/tests/relay.spec.ts`）：
     - 断言只有当直连载荷包含 `dismissal-date` 时中继体才带 `dismiss: true`，且 `update` 事件永不携带 `dismiss`；
     - 通过会话离册桩测试，断言会话离开名册后的最后一个 `end` 事件所发出的中继请求体带 `dismiss: true`。
   - **服务端测试**（`Server/go/internal/api/push_test.go`）：
     - 通知载荷：断言有 `workspace` 时载荷键顺序与集合严格为 `["aps", "w", "s", "st", "url"]`；测试缺省、空串和非字符串时载荷无 `w` 键，键集为 `["aps", "s", "st", "url"]`；
     - 实况卡载荷：断言 `end + dismiss=true` 时 `aps` 包含 `dismissal-date` 且等于 `timestamp`；断言 `dismiss` 缺省或 `false` 时 `aps` 绝无 `dismissal-date`。
   - **契约冻结**：修正 `docs/account-and-subscription.md` §10.4 与 §10.6，将「四个键」旧说法彻底纠正为五键，明确 `w` 与 `dismiss` 契约。

## Alternatives considered

- **由服务端根据会话名册自主判断是否撤销卡片**：否决。服务端是无状态 Worker（只持有 `push_devices` 登记表），根本看不见桥侧的本地活跃会话名册。会话是否已经离开名册只有桥知道，判定必须在桥侧做出，中心只忠实翻译控制语义。
- **桥侧直接把直连计算好的 `dismissal-date` 毫秒/秒数传给中继**：否决。两台机器的时钟有漂移，且 `dismissal-date` 与 `timestamp` / `stale-date` 在 APNs 规则中必须同源（基于投递此刻时间戳）。让桥传递意图（`dismiss: true`），由实际发 APNs 请求的服务端打上自己的时间戳，避免双时钟漂移导致卡片过早或过晚过期。
- **通知载荷不做 `w` 键，让客户端通过 `url` 或重连查事实**：否决。通知的价值在于在锁屏一眼看出是哪个项目在发问或结束，特别是在用户同时遥控多个工作区时。工作区短名不含敏感代码与会话正文，直连已经证明了其价值，中继没有任何理由劣化这一体验。

## Consequences

- 无论用户的 Mac 是配了私钥直连 APNs，还是走中心 Worker 代发，手机端收到的通知和实况卡在视觉呈现、字段分布与生命周期（即刻撤卡）上完全一致。
- 之前文档和记录中「载荷只有四个键」的旧说法被彻底推翻，统一规范为以 `aps` / `w` / `s` / `st` / `url` 为准的标准通知信封。
- 桥侧与服务端在中继接口上新增了 `dismiss` 契约，两仓测试与契约已完全闭环并冻结。
