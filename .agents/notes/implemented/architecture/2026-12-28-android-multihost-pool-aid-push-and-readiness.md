# Agent Note: Android 多宿主前台池、aid 通知结算、推送偏好与就绪度/吊销闭环

Status: implemented

## Problem

Android 已有多主机账本与切换（`HostLedger`），但主 `BridgeClient` 只连活跃宿主，带来四个缺口：跨宿主待办不可见、非活跃宿主审批按钮只能临时拨短连接而触发桥 `pairedClients=0` 撤回、推送只登记当前宿主且无桥侧 `push.prefs`、以及「Unpair/Forget」与远端吊销混称。此外 FCM 深链原先对审批也只路由到通用会话回合视图。详见协议 [§42.6–§42.7](../../../../docs/protocol-v1.md)。

## Decision

- **主连接 + 非活跃副连接池（每宿主单 socket 硬不变量）**：`host/HostRuntimeRegistry.kt` 与 `host/HostAggregationStore.kt` 为非活跃宿主各维持至多一条池连接，排除 `ledger.activeId`；`AndroidServices` 给每条池连接只提供该宿主的 `originProvider`/`tokenProvider`/`credentialProvider`/`candidateProvider`，凭据代次哈希变化时重建副连接，绝不共享全局 NSD 或路由池。池直接经 `OpsTransport` 读 `session.list`/`approval.list`/`question.list`/`jobs.list`/`host.readiness`，不建第二套主 `SessionStore`。退后台 `setForeground(false)` 只停自动刷新定时器，尽力保留副 socket，设置页如实说明不保证后台保活。
- **切机先做退役、再重建（与 iOS 不同，明确接受短暂窗口）**：`AndroidServices.selectHost` 在 `id != activeId` 时先调 `beforeActiveHostSwitch(target)` 退役目标副连接，随后 `hosts.setActive`、更新配对路由并 `rebuildHostStores`，最后 `afterActiveHostSwitch()` 对齐池。**目标宿主旧池 socket 断开至新主 socket 完成 `hello` 且 `auth=="paired"` 之间，桥端 `pairedClients` 为 0 并同步 `abandonAll()` 撤回其认领的未结算审批**；同理旧活跃宿主主 socket 断开至池为其补连副 socket 之间也有窗口。若目标新主拨号失败，窗口持续到重连成功。选择此顺序是为了满足「同一宿主任何时刻最多一条手机 socket」，不用 iOS 的目标 socket 直接移交。
- **`hostId` 深链与唯一 `hostTag` 映射**：内部深链形如 `whale://session/<id>?aid=<aid>&hostId=<localId>`（基于 `DeepLink.sessionUrl` 追加查询项），`HostLedger` 在 `WhaleHostTags` 持久化唯一 `hostTag ↔ localId` 映射（`revision` StateFlow 通知 UI），多义 tag 返回 `null`。`MainActivity`/`AndroidServices.routeExternalDeepLink` 对外部深链先校验宿主并切机，剥离 `hostId`/`hostTag`（保留 `aid`，提问 `key` 转 `whale://answer`）后交给 `SessionStore`；未知/多义归属失败关闭。
- **通知展示与严格 aid 结算分离**：`NotificationController`/`PushPresentationPlanner` 的 `contentIntent` 带 `sessionId`/`aid`/`hostId`，`contentIntent` 的 tag 与 `PendingIntent` requestCode 按 `hostId` 隔离；FCM `type=approval` 或 `st=approval` 走审批通知样式。只有存在确切 `approvalId`/`aid` 且无冲突时才渲染 Allow/Reject 按钮。`NotificationActionReceiver` + `HostNotificationSettlers` 在活跃宿主用主连接、非活跃宿主只用池里**已 live** 的副连接（绝不临时拨短连接）：审批先 `approval.list` 核对 `(id, sessionId)`（旧桥无 `approval.list` 时仍只发精确 id 的 `approval.resolve`），提问先 `question.list` 核对 `key/questionId/option`；超时/断连记 `Uncertain` 绝不盲重试。横幅点击只导航。
- **每宿主推送登记、`push.prefs` 与 FCM 未配置如实降级**：`BridgeClient` 在 `hello.cap` 与路由 `localCapabilities` 中把 `push.prefs.v1` 合并进 `ProtocolV1.clientCapabilities` 并去重（否则桥 `METHOD_CAPABILITY` 会回 `unknown-method`）。`FcmPushRegistrar` 对已 live 的主/池连接按各自能力发 `push.register` 与 `push.prefs`（350 ms 防抖、签名去重）；`PushPreferencePolicy` 对齐桥 `push-prefs.ts` 的 512 条/200 字符/控制字符/IANA 时区约束。无 `google-services.json` 时状态明确为 `UNSUPPORTED / FCM not configured`。桥中继请求与账号服务白名单透传代码均已携带 `approvalId`/`hostTag`/`questionKey`/`category`；若设备实际收到的通知仍缺 `approvalId`（如对端未升级），远端按钮按缺 aid 安全失败。
- **长跑前 readiness 与 Forget/Revoke 分离**：设置「Multi-host inbox」展示跨宿主待办、每宿主 `host.readiness` 与 `devices.list/revoke`；`host.readiness` 只查端点描述符，旧桥无 `host.ops.v1` 时降级放行并提示。「Forget on this phone only」只清本地账本/池/凭据，并删除云端 Vault 密文和记录删除以避免云端恢复复活（不调 `devices.revoke`）；「Revoke this phone on host」只在 live 配对连接上单次发 `devices.revoke`，确认后清本地配对，失败不盲重试。`SettingsOpsEntry.kt` 只追加 `OVERVIEW`/`PUSH` 分支，保留并行 worker 的运维入口。
- 多宿主跨平台共享的账本/配额/云端 Vault 规则仍由 [2026-11-01 多主机记录](../architecture/2026-11-01-multi-host-hosts-and-vault.md) 拥有，本条不修改它们；与 iOS 池实现的差异记录见 [iOS 多宿主记录](../architecture/2026-12-28-multi-host-foreground-pool-and-aid-push.md)。

## Alternatives considered

- **照搬 iOS 把目标池 live socket 直接移交给新主 `SessionStore`**：当前未选。Android `SessionStore` 与 `BridgeClient` 的凭据/路由绑定及缓存重建耦合在 `rebuildHostStores` 中，直接改绑定要在切机瞬间热替换 `SessionStore` 的连接与状态源，改动面与并发风险更大；先退役副连接保持单 socket 不变量，代价是显式接受 `pairedClients=0` 审批撤回窗口。后续若要消除该窗口，应单独设计并做真机验证，不在本轮文档中提前宣称已解决。
- **切机时保留目标池连接与目标新主连接并存一小段时间（双 socket 换零窗口）**：落选。虽然可避免 `pairedClients=0`，但同一手机同一设备凭据开两条已配对 socket 会让桥 `pairedClients` 计数、断连时 `detach` 清理与请求归属复杂化，也违背每宿主单 socket 约束。
- **按钮点击时为非活跃宿主临时拨 `IntentRuntime` 短连接**：落选。拨通与用完即断本身就在制造两次 `pairedClients` 0/1 跃迁，目标宿主只有这一条连接时会直接撤回正要结算的审批。
- **本地 Forget 顺带自动发 `devices.revoke`**：落选。用户换地址或清理本机缓存不应静默破坏宿主侧设备名册凭据；两者必须在命名和确认文案上分开。

## Consequences

- **已验证（本机 Windows）**：`gradlew.bat assembleDebug` 通过；`testDebugUnitTest --rerun` 在测试 JVM 环回 hosts 覆盖（`JAVA_TOOL_OPTIONS=-Djdk.net.hosts.file=<只含 127.0.0.1 localhost/RTX5090 的临时文件> -Djava.net.preferIPv4Stack=true`）下实际全量重跑 BUILD SUCCESSFUL，JUnit XML 汇总 71 个测试套件、477 个测试、0 failures / 0 errors / 0 skipped。不设该覆盖直接 `--rerun` 时 4 个既有路由类（`BridgeClientRoutingTest` 17、`SecureBridgeTest` 11、`ConnectivityBridgeTest` 8、`RendezvousClientTest` 2）共 38 项失败：本机 TUN/代理把 Java `InetAddress.getLocalHost()` 解析为基准网段 `198.18.0.1`，MockWebServer 绑在该 IP 后触发客户端明文 LAN 校验与 rendezvous loopback 校验拒绝或连接超时；未改任何测试/生产代码掩盖它。测试覆盖 `HostDomainAndPushTest`、`HostRuntimeAndLedgerTest`、`NotificationAndPushSettingsTest`（Robolectric 验证 `contentIntent` URI、extras、无 aid 零按钮、`push.prefs` 能力同步与 FCM 未配置降级）及既有 EventLog 脱敏回归测试。
- **未验证的高优先级风险**：切机 `pairedClients=0` 审批撤回窗口仅在源码层确认，未在真实 DSH 宿主与物理 Android 手机上测量窗口时长、撤回提示表现或验证「切机后重读 `approval.list` 仍能找回宿主链审批」的用户体验；若切机后用户立刻点旧通知按钮，可能因桥认领已撤回而收到 `approval-unknown` 或失败关闭。
- 其他未验证项：后台长时间存活副 socket 的实际系统回收行为；真实 FCM 服务账号与手机 `google-services.json` 端到端投递及 token 轮换；公网账号服务是否已部署 `/v1/push/relay` 元数据白名单透传版本及真机经中继的 FCM/APNs 端到端投递（代码与 Go/Vitest 测试已交付，见 [终审修复记录](../bug-fix/2026-12-29-final-review-cross-platform-consistency-fixes.md)）；`devices.revoke` 自我吊销 close code `1008` 在弱网/跨 NAT 下的到达表现（本机清理现严格只在收到 `revoked:true` 后执行，超时/断连不清理本地配对）。
- 后续终审已修复重复吊销边界：`AndroidServices.revokeDeviceOnHost` 与诊断页只在宿主明确返回 `revoked:true` 后清理本地配对，`{ok:true, revoked:false}`、缺字段、超时与断连均不误报成功；详见 [终审修复记录](../bug-fix/2026-12-29-final-review-cross-platform-consistency-fixes.md)。
