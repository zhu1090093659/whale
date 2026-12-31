# Agent Note: UDP 丢回执只撤回直连路径而不中断主中继会话

Status: implemented

## Problem

真机在系统 VPN 下使用自动选路时，连接先经 Cloudflare 中继成功建立，直连诊断短暂显示 `UDP 已承载业务`，随后打开新对话获取预设失败并回到「无可信业务承接」。切到「仅中继」后不再复现，说明故障边界在自动直连，而非预设、VPN 或中继本身。

原实现把任意一个已封存 W1 数据包超过等待上限都视为整条多路径会话失败：客户端 `RouteBond` 抛出 `waiting-timeout` 后关闭主 WebSocket，宿主 `createBond` 的超时路径也以 `fail()` 关闭连接。只要一个 UDP 包或其回执丢失，即使承载所有控制与业务的 WebSocket 主路径仍然健康，连接也会被主动断开，只能重连重新走中继。

## Decision

在 [RouteBond.swift](../../../../ios/Sources/RemoteKit/RouteBond.swift)、[RouteBond.kt](../../../../android/app/src/main/java/dev/dsh/whale/core/RouteBond.kt) 与仓外 `dsh-web/packages/dsh-remote-bridge/src/host/bond.ts` 统一收窄故障边界：等待中的 W1 包超时且主路径仍可用时，只把**同一个已封存包**改发到主路径，标记原直连路径暂时避开，并给主路径一份新的确认窗口；包改走其他路径时也重新计时。只有主路径本身也无法发送或在完整等待窗口内仍无确认，或主路径已不存在时，才结束该多路径会话。

不重新生成 RPC，也不重新做 AEAD 封存；相同 W1 序号的重传由两端原有去重/有序窗口处理。AUTO 直连因此变成可撤回的加速路径，Cloudflare 或其他主中继继续承担控制、信令和最终保底。诊断在直连失败后应显示中继继续承载，而不是先断开主连接。

## Alternatives considered

- **把预设请求或所有写操作在重连后重发。** 落选。预设等读请求可安全重试，但未知写可能已执行；本改动只移动同一条已封存 W1 数据包，不改 RPC 幂等边界。
- **检测到 VPN 就永久关闭自动直连。** 落选。它掩盖了自动路径的故障处理缺陷，也会误伤 VPN 下可稳定直连的 LAN 或其他路径；只保留手动「仅中继」作为可验证的规避方式。
- **单纯延长等待超时。** 落选。延长会把用户卡在加载状态更久，且丢包本身不会因此恢复；应尽快保留中继承载，而不是等待直连自己好转。

## Consequences

- 直连丢包、NAT 映射失效或 UDP 被中途限速时，客户端与宿主保留健康的主 WebSocket 和唯一 writer，业务可继续经中继完成；已失效的直连路径进入避开期，后续仍可重新探测。
- 主路径同样无确认或不存在时仍会结束多路径会话，原有「无可靠路径」处理不变；不会用无限重传掩盖真实全断线。
- 新增验证：Android `RouteBondStabilityTest` 覆盖 UDP 丢回执后在原超时之外仍由主路径确认且不触发失败；仓外宿主 `bond.spec.ts` 用独立直连 lane 验证同一封存包改走主路径并重新计时。Android 定向 Gradle 测试执行通过；iOS 因本机无 Xcode 只做源码修改，仓外桥已运行定向 Vitest，均未在物理手机的真实运营商 UDP 限速环境中复验。
