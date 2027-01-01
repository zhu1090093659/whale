# Agent Note: 远程连接防断连、极速 UDP 打洞与多路径选路优化

Status: implemented

## Problem

生产排查发现现有远程链路存在两类突出问题：

1. **连接后持续断开**：多路径 `W1.` 帧经过 `RouteBond` 处理后未统一刷新主连接 `lastReceivedAt`，导致业务实际在线却触发看门狗假死断线；iOS 看门狗 20 秒断连门槛与宿主 20 秒空闲心跳临界点重合且超过 8 秒后会每 2 秒狂发一次 ping；iOS `.inactive` 状态误停自动直连探测；Android/iOS `RouteBond` 使用有界队列静默丢弃事件，突发消息会丢失收据并触发 12 秒超时强断；Go 中继与边缘服务缺少 WebSocket Ping/Pong 保活，且 `wsStream.push` 在 16 帧队列满时会阻塞整台宿主连接器；宿主直连 QUIC 缺少 `KeepAlivePeriod`，NAT 空闲回收导致断线。
2. **打洞命中率低且切路慢**：`AutomaticDirect` 串行执行 `lan` → `v6` → `wan` 且只依赖单一 `stun.cloudflare.com:3478`（国内网络易慢/丢包）；初始打洞探测间隔 400ms 且仅保留 4 个在途探测；自建/非官方公网中继被按普通 `tier = 1` 视为已直连导致不声明也不请求 `transport.auto-direct.v1`；建连后需等探测循环且被首屏读取阻挡才启动 `RouteBond`；冷启动未配置 `relayFallbackAfterMs` 时会长时间死等不可达 LAN；`RouteBond` 选路权重差值过小且单次丢包即禁用 10 秒。

## Decision

在严守不引入 Tailscale/WireGuard/VPN、不改冻结路径 `/ios/v1` 与 `W1.`/`D1.` 线格式的前提下，对齐双端原生实现与 Go 服务端：

- **防断连与保活**：
  - `RouteBond` 在 HMAC-SHA256 验签通过后刷新活跃时间，避免直连有流量时主连接看门狗误砍；控制队列改为无界（载荷内存仍受 `waiting < 256` 与 24 MiB 约束），tick 缩短到 50ms，单包总超时放宽到 15s。
  - iOS 看门狗 `livenessDropInterval` 提到 30s、`foregroundProbeDeadline` 提到 5s 并对 ping 发送按 8s 节流；`.inactive` 不再暂停自动直连探测。
  - Android `OkHttpClient` 开启 20s RFC 6455 Ping 保活；非凭据故障耗尽重试后同样支持新网络/回前台/新直连唤醒；短时稳定 10s 后重置失败计数；最近 15s 有已认证直连活跃时回前台优先探活而非强拆。
  - Go 中继（`connectorSocket` 与下游连接）及边缘（`attach`、`front`）统一增加 20s Ping / 60s Pong 超时保活并加写锁保护；下游 `wsStream` 队列扩到 256 帧且满队列或超 16 MiB 时仅断开该慢流（`downstream-slow`），绝不阻塞宿主连接器；直连 QUIC 启用 15s `KeepAlivePeriod` 并增大收发流控窗口。
- **极速打洞与智能选路**：
  - `BondTiming` 初始握手阶段（`last == 0`）采用 `[0, 40, 60, 100, 150, 250, 400, 600]` ms（首包立即发送，第 8 包后退避至 800ms）渐进高频突发，追踪窗口扩至 8；稳态（`last != 0`）保持既有 8s/3 次/`repairAfter` 契约不变。
  - `AutomaticDirect` 在允许外部观测时并发查询多组公共 STUN（12 个内置公开 STUN（Cloudflare、Google、小米、哔哩哔哩、Nextcloud、HITV、斗鱼、BlackBerry、hot-chilli、VoIPBuster、SIPNET；端口 3478、19302、18000、443） 及可选自建中继公网 IPv4 3478），并基于双样本识别锥形 NAT 与小步长（`±1..4`）线性对称 NAT 端口预测；`mode == "all"` 时并发启动 `lan`/`v6`/`wan` 预热与打洞（`mode == "lan"` 严格不发外部请求）；改用非 `connect()` 的 `sendto`/`recvfrom`（校验源地址和端口）与 256 KiB 收发缓冲、异步分片微 pacing；退避缩短为 `3s → 6s → 12s → 24s → 45s → 60s`。
  - 修复自建公网中继不触发 `transport.auto-direct.v1` 的问题：只有 `tier == 0` 或非 legacy `tier == 1` 才视为已确认直连；建连完成即刻异步启动 `tryBond`/`activateBondIfNeeded`；`bondFailureCooldown` 由 60s 降到 15s 并在换网清零。
  - `RouteBond` 选路改为直连强优先（LAN UDP `-25`、WAN UDP/QUIC `-15`、TCP `-10`、region `+30`、primary `+45`），大于 12 KiB 且存在健康可靠路径时自动分流至可靠路径、仅剩 UDP 时仍无缝承载至 65536B；健康 UDP 单次原路快重传放宽到 8 KiB（每 tick 16 KiB / 4 包上限）；跨路避让改为 `1.5s → 3s → 6s → 10s` 阶梯并在收到新鲜确认后立即清零；LAN 自动 UDP 确认后自动退休冗余 WAN 自动 UDP。
  - **结构化诊断、自建 STUN 优先与拥塞/信令/省电加固（P0+P1 增量）**：
    - 新增双端共享脱敏诊断枚举（`DirectStatusCode`、`NatMappingBehavior`、`DirectDiagnostic.logLine` 严格不含 IP、端口、凭据与证书），并在「连接与诊断」中英文界面同步展示直连状态与 NAT 类型。
    - STUN 观测支持用户可配置的自定义服务器列表（持久化且在「连接与诊断」可编辑），按 **自定义 STUN → 自建中继公网 3478 → 默认公共 STUN** 优先级查询；按网络代次隔离 300s DNS 缓存；解析限时 1200ms、总观测窗 2400ms（300ms/900ms 补发 + 200ms 双样本窗口）。
    - 双样本分类为 `cone`、`linear-symmetric`、`random-symmetric`：检出随机对称 NAT 或连续 3 轮 WAN 探测失败时仅对当前网络代次执行 `60s → 180s → 300s` 短周期 WAN 抑制（不影响 `lan`/`v6`，换网立即清零）。
    - `RouteBond` 增加 UDP 在途字节记账与 AIMD 拥塞窗口（初始 24 KiB，范围 8–128 KiB，慢启动阈值 64 KiB），有健康可靠路径时超限自动分流并上报拥塞，仅剩 UDP 时绝不阻断发送；丢包补发与跨路避让时 `cwnd` 减半。
    - 控制信令解耦：主 WebSocket 断开后，只要仍有任意健康非 UDP 可靠路径（如 `region`/`quic`），仍允许继续交换新映射与淘汰过期自动 UDP；仅剩 UDP 时保护唯一活路。
    - 省电模式自适应：稳态 UDP 保活在普通模式保持 8s，系统省电/低电量模式放宽到 20s，且不主动发起新的公网打洞。
  - 生产客户端启用 Happy Eyeballs 风格并发竞速（`staggerMs = 100`、`tierGraceMs = 400`、`dialBudgetMs = 5000`、`relayFallbackAfterMs = 400`），并保留 `RouteRacer` 既有默认常量供单测使用。

## Alternatives considered

**引入 Tailscale / WireGuard / libdatachannel 等第三方传输栈。** 违反仓库硬约束（不得链接 VPN 或第三方传输框架），且会显著增加包体积与跨平台维护复杂度。

**放宽 `W1.`/`D1.` 来源校验或允许新源地址直接热切换 NAT 映射。** 会削弱固定来源防伪造边界，因此继续保留严格来源 IP:端口校验与 HMAC-SHA256 认证，通过加密信令重新交换映射来应对 NAT 换端口。

**提高单次固定超时或取消慢流队列限制。** 无法解决看门狗误杀和慢流阻塞整台宿主的根因，甚至会造成内存无限增长；采用精确活性刷新、无界控制队列搭配载荷字节上限及慢流单独淘汰更安全。

## Consequences

- 明显降低因心跳临界碰撞、假死判定、突发丢帧及慢流导致的断连频率，加快直连打洞与跨网恢复速度，同时保持对既有协议 v1 和未升级宿主/客户端的向后兼容。
- 线性对称 NAT 端口预测仍无法覆盖随机跳端口 NAT 或严格防火墙/运营商 CGNAT 阻断；`lan`/`off` 策略依旧严格禁止外部 STUN 观测。
- 各端实际编译与测试状态（尤其是 Windows 环境下缺乏 Xcode/Swift 及 Go 工具链时的未执行项）如实记录于 [transport-implementation-status](../../../../docs/transport-implementation-status.md)。
