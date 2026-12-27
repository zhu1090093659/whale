# Agent Note: 安卓配对票据生命周期、扫码入口与 VPN 局域网候选

Status: implemented

## Problem

公网 AEAD 首次配对必须先把一次性 bootstrap token 交给公网拨号，宿主才能用票据派生 routing id、完成加密握手并接受 `pair.begin`。实际 App 走 `AndroidServices.pairingAttemptHooks()`，而票据的设置与清理只写在 `ConnectionScreen` 的兜底 hooks 中，于是 `*.ts.net` 等非局域网地址在发 WebSocket 之前就以 `pairing required` 失败并空等十二秒。即使手工补上设置，如果在 `reconnectAfterPairing` 前不清掉已被 `pair.finish` 消费的票据，新的 `deviceToken` 仍会被旧票据遮蔽，重连继续失败；失败回滚时残留的票据也会污染原连接。

同一入口还有两处缺口。扫码回调只把 `parsed.token` 回填到输入框，丢掉 URL/JSON 中的 origin、candidates 与 relay，且不会自动启动配对；纯蜂窝网络即使已开启能承载 Tailscale/私有路由的 VPN，也被 `lanContextAvailable` 一律视为没有局域网上下文，tier 0 候选被静默跳过。

## Decision

1. **票据生命周期由配对流程独占。** `PairingAttemptHooks` 只暴露 setter，由 `runPairingAttempt` 在应用路由前设置解析后的 token，在配对成功且宿主已记住设备后、调用 `reconnectAfterPairing` 前清除；任何异常与取消都在 `NonCancellable` 回滚中先清除再恢复快照。`AndroidServices` 与 `ConnectionScreen` 的两套 hooks 都只把 setter 委托给 `BridgeClient`，页面 `finally` 不再承担第二条清理路径。
2. **扫码保留原始输入并立即配对。** `QrScanner` 在确认可以解析后把原始文本交给页面；连接页用这份文本同时解析并启动 `runPairingAttempt`，因此二维码里的完整路由信息进入配对，不再只留下裸 token。保险库扫码仍按它原本需要的文本导入。
3. **VPN 视为可能具备私有路由的上下文。** Android 网络分类把 `TRANSPORT_VPN` 与 Wi-Fi、以太网并列计入 `lanContextAvailable`；纯蜂窝且无 VPN 时仍跳过 tier 0 候选，不把不可达的局域网地址加入无谓竞速。该判断不新增任何 VPN/Tailscale 依赖，也不改变公网域名的 tier 1 分档。

## Alternatives considered

- **只在实际 hooks 的三个方法里补 `setPairingBootstrapToken` 调用**：落选。它能让本次路径恢复，但票据时序继续散落在两套 UI/服务实现中，后续新增调用方或改回滚顺序还会重演同一缺口；测试也只能验证某一套实现。
- **扫码后只回填原始文本，仍留给用户点配对**：落选。这能保住 origin，却仍会浪费票据剩余有效期，且与页面承诺的扫码后自动完成不一致。
- **无条件放行所有 tier 0 候选**：落选。没有 Wi-Fi、以太网或 VPN 时，私网地址通常不可达；保留门控可避免把拨号预算耗在必然失败的局域网地址上。

## Consequences

- 首次通过公网或 Tailscale 的公网域名配对时，票据在路由切换触发拨号前已就位；成功与失败路径都不会把已消费票据带到重连。设置与清理的先后顺序由 `PairingAttemptTest` 的伪宿主直接断言。
- 扫码配对使用二维码原文，JSON 中的多个 candidates 与 relay 不再丢失，并自动进入原有的十二秒等待与失败回滚流程。
- 蜂窝网络开启 VPN 时，Tailscale ULA 或经 VPN 可达的私网 tier 0 候选可以参与拨号；未开启 VPN 的蜂窝网络保持原行为。
- 回归验证边界：Android 定向单测覆盖票据设置/清理、失败回滚、LAN 上下文门控与 VPN 分类；本机没有 Android 真机验收，因此物理设备上的扫码相机、Tailscale 路由与首次配对仍需真机复验。
