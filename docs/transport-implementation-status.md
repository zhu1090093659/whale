# Whale 自适应传输与安全会话实现状态

状态：**TCP 主链路已通过 Android、Go 与宿主桥 CI；iOS 仍待有效 runner 证据，真机与生产验收未完成**。

本文把本仓及仓外宿主参考实现的当前源码状态，与已经执行过的检查、待 GitHub CI 检查、待物理真机与生产验证严格分开。规范契约以 [protocol-v1](./protocol-v1.md) §41、[transport-p2p-v1](./transport-p2p-v1.md) 与 [transport-secure-v1](./transport-secure-v1.md) 为准；单次变更取舍见[架构决策记录](../.agents/notes/implemented/architecture/2026-12-25-p2p-transport-foundation.md)与 [CI 验证决策记录](../.agents/notes/implemented/process/2026-12-25-p2p-ci-verification.md)。

## 个人自建中继（配套源码，未公开发行）

[协议 §46](protocol-v1.md)独立于现有订阅与线路。使用见[本机部署手册](standalone-relay.md)。Go 测试覆盖私有准入、重启、双宿主路由隔离、证书与吊销。

- `TestStandaloneHostInterop`：域名导入证书（仅测试进程信任）和 IP 指纹两种场景。真实 Go 服务与配套 Node 宿主管理器、连接器、入口网关、配对服务经回环 WSS 验证暂存与确认、二维码路由、AEAD、P-256 设备签名配对、凭据重连、调度协商和释放。协议夹具模拟手机；7 万字符分片请求重组后只到达测试业务网关一次。
- 另一次本机 JVM 联调：用 Android 调试字节码的 `BootstrapToken`、`BridgeClient` 和 OkHttp，在同一域名证书测试环境完成扫码文本解析、受信 TLS、加密配对与重连、分片上行和设备列表查询。另以 Android 证书校验器核对 Go 实际签出的自签证书，正确 IP 和指纹通过，错误 IP 或指纹均拒绝；不等于通过公网 IP 实拨。签名用临时 JVM 密钥，不是 Android Keystore；没有使用真机或系统相机。
- Android 本机 `testDebugUnitTest` 共 731 项，727 通过、4 项因缺少外部 edge / QUIC 程序跳过。`assembleDebug` 已构建，`lintDebug` 无错误、215 条警告；已查看中英文、深浅色离屏图。上述结果不代表真机。
- iOS 本机仅做静态复查；需要在 macOS 运行 Swift 测试、构建 App，再验证物理 iPhone 17。六个目标的本地构建不等同于六平台运行验证。公网 ACME、双端实机、系统网络环境变化及提速幅度仍需单独验收。

## 扫码后自动加密直连（配套工作区版本）

[协议 §41.9](./protocol-v1.md)与[架构决定](../.agents/notes/implemented/architecture/2026-12-30-automatic-device-direct.md)只取代下方关于必须部署区域节点或同机 QUIC 监听器才能尝试打洞的限制。默认保留中继，支持空的签名地址目录。使用中继公网码完成配对，保持自动选择，打开会话产生业务流量；诊断显示「UDP 直连」才说明相应消息走了这条路径。无需 `lanBind`、域名、端口映射、额外证书或 `whale-edge`。

- 双端按同网段、原生公网 IPv6、STUN 辅助 IPv4 打洞的顺序尝试，原生 QUIC 仍是独立选项。默认会并发查询 12 个公开 STUN（Cloudflare、Google、小米、哔哩哔哩、Nextcloud、HITV、斗鱼等）；这些第三方可看到源 IP、端口、时间和随机事务标识，不接收设备凭据及消息。宿主设置 `DSH_REMOTE_AUTO_DIRECT=lan` 只允许局域网自动 UDP，`off` 禁用本扩展；修改后需重新加载桥。手机临时选「仅中继」也不会发起自动探测。
- Android JVM 与本地 JS 桥通过实际配对链接、设备签名、加密会话和两个独立的端口受限映射验证：无 LAN 提示的公网码、空目录、切断原 WebSocket 后读写、乱序和重复片、超大请求可靠回退、丢确认后单次写入、错误来源与事务拒绝、换网后再探测，以及关闭或限制探测。复跑见下方 `EncryptedRouteInteropTest`，自动用例仅需要 `WHALE_BRIDGE_DIR`，不请求公网。
- [UDP 活性与恢复](../.agents/notes/implemented/bug-fix/2026-12-31-udp-path-progress-and-recovery.md)：Android 与配套桥的回环测试双向各丢一个小包，核验原路补回相同密文；切断 WebSocket 并屏蔽 UDP 探测应答后，持续 32 秒的业务往返仍保持同一写者，写操作只执行一次。另测同一网络下屏蔽旧映射，先转回可靠路径，再交换新映射恢复直连。初次协商仍需可达的已认证引导连接；只有 UDP 时不能承载超过 65536 字节的完整 `W1` 包。
- [极速 UDP 打洞、选路与保活稳定性](../.agents/notes/implemented/architecture/2026-12-31-fast-udp-punching-and-connection-stability.md)：双端与 Go 服务端已同步完成保活防假死、非阻塞慢流隔离、高频渐进打洞突发、多 STUN 并发竞速与自建 STUN 优先配置、300s DNS 缓存与 2400ms 分阶段观测、双样本 NAT 分类与短周期对称 NAT 退避、`lan`/`v6`/`wan` 并行探测、W1 UDP AIMD 拥塞控制与在途字节记账、可靠信令路径解耦、省电模式 20s 稳态保活、脱敏结构化直连诊断（双端「连接与诊断」同步中英文显示）、0ms 建连协商与 Happy Eyeballs 400ms 冷启动兜底。Android 全量单测、Debug 构建、Lint 与结构校验已在本机执行；iOS 与 Go 因 Windows 缺工具链未编译未测，真机与公网实网仍未验收。
- 这不是两层物理 NAT，也不证明实际 STUN 服务、LAN、公网 IPv6、运营商或手机上的可达性。iOS 新增实现和测试在 Windows 仅作语法解析，仍需 Xcode 与物理设备验证。
- 宿主自有隧道入口（[协议 §41.10](./protocol-v1.md)）：仓外桥在 `autoTunnel` 的隧道实际运行后，把每个当前 HTTPS 入口转为 WSS 的 `host` / tier 1 候选写入同一签名目录；快速隧道模式默认启动 2 个独立入口（`DSH_REMOTE_TUNNEL_COPIES` 可设为 1–3），停止或更换 URL 时以新代次撤回或替换。手工配置的 `trycloudflare.com` 与官方服务域名不由此放行。双端已有的签名候选解析、验签和 `RouteRacer` 路径按真实握手与往返时间选择入口；本次由 `dsh-remote-bridge` 的定向 Vitest 覆盖多入口、代次与域名边界，未用真实 Cloudflare 隧道或真机证明吞吐、阻断与切换。这里轮换有效主机名及其证书匹配的 SNI，不是伪装 SNI、固定边缘 IP 或两端 NAT 打洞。
- 自动直连丢回执：双端与仓外宿主已把“某个 W1 包等待超时”的故障范围从整条会话收窄到该直连路径；同一条已封存包改走仍可用的主路径并重新计时，不重新发起 RPC。Android `RouteBondStabilityTest` 与宿主 `bond.spec.ts` 已覆盖该路径；真实 VPN、UDP 限速、丢回执后的界面表现仍待物理设备复验，见[决策记录](../.agents/notes/implemented/bug-fix/2026-12-31-udp-loss-keeps-primary-session.md)。
- **加密前帧分片与压缩（2027-01-01）**：宿主在客户端声明并收到回显后，使用 `frame.packet.v1` 把超过 64 KiB 字符或可压缩的下行 JSON 逐帧压缩/分片；每片仍是独立加密并可单帧重传的普通文本，客户端在解密后重组。宿主定向与全量测试、Android 全量单测与 Lint、宿主类型检查和文档门禁通过；iOS 只改源码并补测试，Windows 未编译，运营商实网未验收。这是单向优化，不改变方法或协议 minor，见[协议 §41.12](protocol-v1.md)与[决策记录](../.agents/notes/implemented/feature/2027-01-01-frame-packets-and-compression.md)。
- **主路回执迟到（2027-01-01）**：现场 Android 日志显示一个约 696 万字符的有序帧与一个业务快照超时后，W1 等待窗到期触发 `bond failed: waiting-timeout`，随后才关闭 WebRTC。双端与宿主现在都不再因单个回执超过等待窗关闭存活的会话；会继续补送同一条已封存包，只有窗口/资源、基础连接活性或策略边界失效才会结束。Android、宿主新增定向回归测试；iOS 只改源码并补测试，Windows 未编译。大帧仍可能让对应业务请求超时，分片/流控未在本项内解决，见[决策记录](../.agents/notes/implemented/bug-fix/2027-01-01-waiting-receipt-keeps-session.md)。

## WebRTC 辅助数据通道（2027-01-01）

[协议 §41.11](./protocol-v1.md)与[决策记录](../.agents/notes/implemented/architecture/2027-01-01-webrtc-auxiliary-data-channel.md)新增 `transport.webrtc.v1`。这是 §41.6 的可选辅助承载：经既有配对 AEAD 交换 SDP，有序可靠 DataChannel 只传输带 HMAC 的 W1 文本，DataChannel open 后还需探测往返确认才参与选路。主 WebSocket、UDP/TCP/QUIC、区域和单 writer 不被先拆除；失败只移除这条 lane。

- **宿主证据**：仓外 `dsh-remote-bridge` 加入 `werift@0.29.5`，`webrtc.spec.ts` 在本机用两个真实 PeerConnection 验证 offer/answer、DataChannel 打开前不注册、130 KB/90 KB 双向分片、文件头/大小/配置边界；定向及全量 Vitest 通过。该回环只用本地候选，不经过公共 STUN、商用运营商或浏览器互通。
- **Android 证据**：`WebRtcDirect.kt` 使用 `io.github.webrtc-sdk:android:137.7151.05`，经已认证 `transport.bond.v1` 后申请 `transport.webrtc.v1`，open 后把 lane 交给 `RouteBond`；新增 `WebRtcFramingTest`，并已执行 Android Debug 单元测试全量。JVM 测试不加载原生 WebRTC，不能证明收发或 ICE。
- **iOS 证据与缺口**：新增 stasel WebRTC 137.0.0 的本地 Swift Package 依赖、`WebRtcDirect.swift`、`WebRtcFraming.swift` 和 Swift Testing 用例；当前 Windows 无 Swift/Xcode 工具链，未编译、未链接、未在物理 iPhone 17 验证。XCFramework 嵌入与原生 API 签名仍待 macOS 构建确认。
- **未验收范围**：Android/iOS ↔ 宿主真实 WebRTC 跨端互通；手机 Wi‑Fi/蜂窝切换；家用路由器和 CGNAT 的对称 NAT；公共 STUN 的可用性、候选类型与选路结果；TURN（客户端尚不下发宿主 TURN 凭据）；丢回执、吞吐、内存与长稳；iOS 扩展工程嵌入。这里只完成源码接入与宿主回环/Android JVM 证据，不把单元测试当作物理网络验收。

## 宿主直连 QUIC 与共享 Rendezvous

[协议 §41.7–41.8](./protocol-v1.md)及[决策记录](../.agents/notes/implemented/architecture/2026-12-30-direct-quic-shared-rendezvous.md)取代下方历史记录中对这两项能力的全局否定。

- [同机监听器](../Server/edge/README.md)支持 `whale-v1` 和 `h3` 两种 QUIC 流。Android 会话与真实宿主在无区域服务器时完成配对、断开引导 WS、继续加密写入和读取。跨仓用例以真实 Go QUIC 客户端替代 JVM 缺少的系统引擎；另测错证书、槽位抢占和撤销。iOS 原生源码尚未在 Xcode 构建，Android APK 已编译，手机系统实际协商与公网直达仍需真机验证。
- [共享存储](../Server/go/README.md)用独立 PostgreSQL 17 测试并发冲突、防重放、授权、令牌轮换、限流、过期与故障。另用编译版中继进程 A 认领、B 发布、停止 B、C 接管发布；A 拒绝回滚，释放后 C 拒绝旧令牌。这不证明生产数据库自身高可用或数据面流量配额跨机共享。

## 当前公开桥的加密选路增量（2026-12-30）

本节取代下文对**本次工作区组合**中可用宿主能力的推断；§2、§5、§6 仍记录历史阶段桥和独立 WSEC / Rendezvous 的边界。实现与取舍见[协议 §41.5](./protocol-v1.md)和[决策记录](../.agents/notes/implemented/architecture/2026-12-30-sealed-route-catalog.md)。

- 本次宿主在设备 AEAD 确认后按能力下发和刷新签名目录，无需向公网文本帧叠加二进制握手。两端验签并按网络代次、单活 writer 和已有回退策略切线。扫码私网提示、Bonjour/NSD 不是信任根。
- `lanBind` 需要宿主明确启用；可选 `transportMdns` 广播只提供身份提示。`DSH_REMOTE_DIRECT_ORIGINS` 接受用户配置的 WSS（含 IPv6）。`transportNat` 是需要用户证书、域名和网关的可选 NAT-PMP 被动 TCP 映射，不是双端打洞。
- 回环复跑：在 Android 目录设置 `WHALE_BRIDGE_DIR` 为配套 `dsh-remote-bridge` 包绝对路径（已安装依赖、Node 24），运行 `./gradlew testDebugUnitTest --tests "*EncryptedRouteInteropTest" --rerun-tasks`。未配置时仅此跨仓测试跳过。夹具从真实桥签发的二维码开始，通过测试拦截器将逻辑线路重定向到回环，不拨实际公网或家庭设备。
- 回环结果不能证明真实 iOS 构建、手机切网、生产 TLS、运营商 IPv6、组播或物理网关支持。

## 本次增量：同一 AEAD 会话的打洞与多区热备

本节和[协议 §41.6](./protocol-v1.md)取代下方历史矩阵中关于现行公开桥不能承载 UDP/TCP 打洞业务和备用区域的结论。实现取舍见[决策记录](../.agents/notes/implemented/architecture/2026-12-30-bonded-device-session.md)。

| 路径 | 实际实现与验证 | 尚不能证明 |
| --- | --- | --- |
| UDP | 双端和桥在已配对会话内通过 Go 观测服务交换地址，保留同一端口；Android JVM ↔ 宿主桥经两条独立端口限制映射传递密文。夹具重复发包并丢确认，`session.interrupt` 到测试网关仅一次。 | 物理手机、运营商公网、端点相关映射、受限 CGNAT 和 IPv6-only |
| TCP 同时打开 | Android 复用 `TcpPunchCoordinator`，iOS 使用原生套接字，宿主主动出站；Go 协调两侧实际端口。Android ↔ 宿主经测试网关验证双方主动连接、原源端口与业务收发。 | 双端操作系统真正交叉 SYN、家用路由器和蜂窝网络适配 |
| QUIC | 可选同机直连与区域 HTTP/3 分离，分别检查 TLS、ALPN 和数据交付。 | 物理手机系统实际协商与公网可用性；非持久化签名候选 tier 2 |
| 在途故障与区域高可用 | 两个本地 Go 实例、真实桥与 JVM 客户端；模拟离开 LAN、封 UDP、断主 WS、停用正在承载数据的区域，保留写者；冷启动只在未升级前切换不可用后端。 | 多地域实网、共享控制面、跨宿主重启、所有线路同时断开或任意时延下无感 |

本节的独立区域部署默认关闭，复跑前先读[边缘服务](../Server/edge/README.md)。iOS 新增测试是源码，Windows 上语法解析不能代替 Xcode 或真机；Android 离屏渲染与 JVM 也不构成物理设备验收。


## 1. 四层证据边界

| 层级 | 本文含义 | 能证明什么 | 不能证明什么 |
|---|---|---|---|
| 静态源码证据 | 逐文件核对到源码、调用点、配置项与测试文件存在 | 模块与运行时入口确实已写进源码树 | 编译通过、测试已运行通过、线上部署或网络可达 |
| 本地静态编译/类型检查（`go vet` / `tsgo`） | Go 包静态检查 `go vet ./...`；仓外桥 TypeScript 原生编译器检查（`dsh-web/packages/dsh-remote-bridge/package.json` 的 `typecheck` 脚本：`tsgo --noEmit` 与 `tsgo -p tsconfig.test.json --pretty false`） | 类型、编译期接口与部分 vet 静态规则 | 单元测试、`-race`、形式化模型、NAT 实测或真机切换 |
| 待 GitHub CI | [.github/workflows/p2p-verification.yml](../.github/workflows/p2p-verification.yml) 的自动检查；其中 `go vet ./...` 已列入 `go` job，仓外桥 `tsgo` 不在本仓工作流内 | 干净 runner 上的编译、单测、race、Lint、形式化与 Linux 命名空间实测（以实际运行结果为准） | 物理手机、真实运营商 NAT、生产密钥/配置与公网拓扑验收 |
| 待物理真机 / 生产 | 物理 iPhone 17、Android 真机、真实家庭网关与运营商网络、部署后的公网 Relay/Rendezvous 与生产宿主桥 | 端到端互操作、切换体验、安全降级与运维可用性 | 本层尚无任何本轮验收结论 |

本轮续验不在本机运行 Gradle、Swift、Go、TLC/Z3 或结构脚本；动态结论均引用 GitHub Actions 运行编号。Maven Central 备用域名只做了目标 JAR 的 HTTP HEAD 可达性检查，不计入构建或测试证据。

## 2. 子系统实现与验证矩阵

| 子系统 | 静态源码证据（已接线程度） | `go vet` / `tsgo` 层级 | GitHub CI / 真机 / 生产状态 |
|---|---|---|---|
| 直连优先、Relay 最后与候选分层 | Android 在 `BridgeClient.orderedCandidates()` 走 `RouteSelection.select`；iOS 无名为 `RouteSelection` 的类型，改由 `BridgeClient.makeRouteCandidatePool()` 合并 legacy、带内学习、新鲜 Rendezvous、Bonjour/外部发现与 `RouteBook` recent-success 候选并按 `tier` 与健康分排序，冷拨主路径走 `RouteRacer`，失败或不可用时回退 `OriginFailover`/`FailoverWalk`。`tier=2` 的 `udp/quic` 候选在双端候选池与拨号层均被排除 | `go vet` 由本仓 CI `go` job 覆盖；Swift/Kotlin 编译由 CI 覆盖 | Android 分层、Relay 最后与升级集成测试已通过；iOS 待有效 runner，旧桥/公网 `wss` 直连真机未验收 |
| `RouteRacer` 并发竞速 | iOS `RouteRacer.swift` 与 Android `RouteRacer.kt` 默认参数均为在途上限 4、错峰 250 ms、层间宽限 1200 ms、单次尝试超时 8000 ms；Android `dialBestCandidate()` 与 `upgradeProbeLoop()` 已调用 `routeRacer.race(...)`，iOS `runColdRouteRaceIfUseful()` 与 `attemptDirectUpgrade()` 已驱动 `RouteRacer`。单活 writer、`pendingWrite == 0` 提交复核、旧 socket 锁外关闭和 Gap + `snapshot.since` 恢复仍在 `BridgeClient` 写入门与现有状态层完成 | 纯 Swift/Kotlin 类型与编译由 CI 验证 | Android 竞速、在途写阻断 handover、单写者与旧连接关闭测试已通过；iOS 待有效 runner。真机并发拨号、弱网与后台限制未验收 |
| `networkGeneration` 本地网络代次 | iOS `NetworkGenerationMonitor.swift`（`NWPathMonitor`、300 ms 默认去抖）与 Android `NetworkGenerationMonitor.kt`（`ConnectivityManager`）均存在并已接入运行时：iOS `BridgeClient.startConnectivityServices()` / `applyNetworkSnapshot(_:)`，Android `WhaleApplication` 将变化通知 `bridge.notifyNetworkGeneration` 并更新 NSD 上下文。`RouteRacer` 检查 `networkGeneration` / flow，旧网络探测结果与挂起拨号被取消；`RouteBook.onNetworkGenerationChanged` 清理旧网络失败退避但保留凭据失败集合。代次只在进程内使用、不上传 | Kotlin/Swift 编译由 CI 覆盖 | Android 代次与取消测试已通过；iOS 待有效 runner。Wi-Fi↔蜂窝切换时序未在真机证明 |
| Bonjour / NSD 与最近成功 | iOS `BonjourDiscovery.swift` 浏览 `_whale-remote._tcp`，[ios/App/Info.plist](../ios/App/Info.plist) 含 `NSBonjourServices` 与 `NSLocalNetworkUsageDescription`；`BridgeClient.applyBonjourCandidates` 按当前 `networkGeneration` / `networkContextKey` 过滤后入池（以 `source = "legacy"` 提示身份参与，不因 TXT 自报身份取得信任根）。Android `NsdDiscovery.kt` 服务类型同为 `_whale-remote._tcp`，在 `WhaleApplication` 中随前台状态启停并把通过固定身份核对的候选传给 `bridge.updateDiscoveredCandidates`。仓外桥 `src/host/mdns.ts` 宣告同一服务类型，但由配置 `transportMdns` 控制且默认 `false` | 平台 API 编译由 iOS/Android CI 覆盖 | 权限弹窗、AP 隔离、`.local` 解析与后台启停未做真机验收；`RouteBook` 的 recent-success 是进程内缓存，重启后需重新验证 |
| 带内 `hello.r.transport` | 外部桥 `src/host/host-transport.ts` 在 `transportDirect` 开启且独立 TCP 监听成功绑定时生成签名 bundle，`transportDirect` 默认 `false`；候选只来自真实绑定的被动 `ws`/`wss`（LAN tier 0、公网 `wss` tier 1），不输出 QUIC、simultaneous-open 或通配/回环地址。iOS `BridgeClient.learnInbandTransport` 与 Android `maybeLearnTransport` 均已在握手成功后按 `paired` + `transport.p2p.v1` 门控学习候选 | 外部桥类型检查由 `dsh-web` `tsgo` 承担（本仓 CI 不执行） | 外部桥生产开启与真实部署未验证。iOS `learnInbandTransport` 已支持同 `(hostIdentity, bootId, generation)` 续约：原始 `candidates` JSONValue 数组（含各候选原始 `expiresAt`）不变、去除 `issuedAt`/`expiresAt`/`nonce`/`sig` 的不可变 JCS 相同且包级 `expiresAt` 严格延长时，刷新 `learnedExpiresAt` 与候选包级有效期而不递增 `catalogEpoch`、不触发重选或取消 writer；同代候选变化、`expiresAt` 未严格延长或更低 `generation` 均拒绝（先解析候选再判定），更高 `generation` 正常更新目录。带内视图按 §4.2 可省略 `sig`，签名验签闭环依赖 Rendezvous `GET` 路径 |
| WSEC / `secure.session.v1` | iOS `SecureSession.swift` 与 Android `security/SecureSession.kt` 实现三 flight、`secure.session.v1` AEAD 记录、计数器/AAD 防重放、`close 1008` 与 Active 后拒绝明文/压缩帧；两端 `BridgeClient` 已接入握手、Active 后业务封装、`securePinned` 持久化与防剥离拒绝，探测连接在 `securePinned` 或能力协商要求时确认 `secureActive` 才算就绪。仓外桥源码已有 `src/core/secure-session.ts` 与 `src/core/connection.ts`（Flight 1–3、`viaSecureRecord` 分派、`securePinned` 与能力公告）。本仓 Go `relayservice` 只转发 WebSocket 帧，**不在中继侧终止 WSEC**；`Server/go/internal/relay/secure_session_test.go` 是测试向量与测试辅助代码 | 外部桥 `tsgo` 属 `dsh-web` 静态检查；本仓 `go vet` 检查测试代码编译期类型但不执行测试 | Go race、Android WSEC/未知写与宿主桥全部 CI 已通过；iOS 待有效 runner。外部桥部署、跨语言真机互通和 `securePinned` 全链路防剥离未验收 |
| Rendezvous 与 `readToken` 跨端链路 | Go `rendezvous.go` 已实现租约 secret 发布鉴权、SHA-256 摘要 `readToken`（24h TTL、普通续约不续令牌期）、`X-Rendezvous-Read-Token` 轮换、GET Bearer 鉴权、独立限流桶与同代租约续约；外部桥 `src/host/rendezvous.ts` 有发布、token 缓存、5 分钟复用余量、单飞合并与 30s/60s 冷却，且 `src/core/connection.ts` 的 `transport.rendezvous.v1` 强制要求 `Active` 加密会话 + `paired` + 客户端声明该能力，只经加密记录返回 token。iOS `BridgeClient` 已用 `KeychainRendezvousReadTokenStore`（失败时另有进程内 `InMemoryRendezvousReadTokenStore` 兜底）保存并调用加密 RPC，随后走 `RendezvousClient` 验签与 `RendezvousBundleTracker` GET/应用；Android `BridgeClient` 经 `secureStore` 与内存缓存保存 token，`rendezvousLoop()` 定期拉取并合并进 `orderedCandidates()` | Go `go vet` 在 CI；外部桥 `tsgo` 在外部仓 | 服务端、客户端、外部桥三段源码均已接线，但**跨仓同一构建产物的端到端闭环尚无 CI/真机证据**。`rendezvous` 外部桥配置默认 `true`（还需可达 HTTPS Rendezvous 地址与 Relay 租约服务），`transportDirect` 默认 `false`。`accountservice` 会话 JWT 直读 Rendezvous 未实现 |
| Rendezvous 快照持久化 | 见 §3：默认内存；可选单写者 JSON 快照文件已由 `cmd/relayservice` 配置入口接入 | Go `go vet` 在 CI | Go race 已覆盖并通过持久化/崩溃锁/租约对账测试；生产磁盘/权限/重启运维未验收；多副本共享未实现 |
| NAT、STUN、端口映射与打洞实验模块 | Go `stun.go` 提供 STUN Binding、XOR-MAPPED-ADDRESS、完整性/属性校验、限流与打洞授权接口，`relayservice` 在设置 `RELAY_STUN_UDP_ADDR` 时监听（默认不启用）。外部桥 `src/host/nat-mapping.ts` / `nat-connectivity.ts` 实现可选 UPnP IGD、NAT-PMP、PCP 端口映射与外部可达性验证，由 `transportNat` 控制且默认 `false`，映射结果作为**被动 TCP WebSocket 公网候选**进入 `host-transport.ts`，不是 NAT 打洞数据面。iOS `UdpPunchClient.swift` 实现 STUN + 同 UDP 通道 cookie 校验，但常量 `advertisesNatHolePunchCapability = false`、`quicImplemented = false`、`advertisedTransportCapabilities = []`，且生产 `BridgeClient` **未调用**该类（仅测试引用）。Android `UdpPunchClient.kt` 与 `TcpPunchCoordinator.kt` 同样是独立模块，未被 `BridgeClient` 主选路/传输调用 | Go `go vet` 在 CI；Swift/Kotlin 编译由 CI 覆盖 | Linux netns、Go、Android 与桥实验测试已通过；iOS 待有效 runner。真实路由器、对称 NAT、CGNAT、hairpin、打洞保活与打洞后 `/ios/v1` 业务迁移均未接线或未验收 |
| 形式化模型扩展 | `formal/tla/PeerRouteSelection.tla`、`_current.cfg`、`_fixed.cfg`、`_fixed_live.cfg`、`formal/z3/verify_peer_route_selection.py` 与 `formal/run.sh` 已加入 `networkGeneration`、多并发 probe、迟到/取消回调隔离、同代续约与 `fixed_live` 活性配置。脚本静态预期为 26 条 current 反例 + 6 个 fixed 穷尽证明 + 1 个 `fixed_live` 活性证明 + 75 条 Z3 检查 | 非 `go vet` / `tsgo` 范畴 | GitHub `formal` job 已在运行 `51884599066` 通过；未用本机复跑替代该证据 |
| 结构门禁与发布汇总门禁 | [scripts/check-structure.sh](../scripts/check-structure.sh) 已改用 Bash 内建 `globstar`/`nullglob` 数组、`[[ =~ ]]` 正则、`mapfile` 与 `$(<file)` 读取，不再为每条 Note 派生外部 `find`/`grep`/`sed`/`head`；显式要求 Bash 4+，路径变化逐行使用 Bash 正则以同时保留行锚并避免 SIGPIPE | 非类型检查 | `structure` 与 Android 所在运行的 `verify` 已通过；完整 iOS 选中运行仍待有效 runner，不能宣称全栈总门禁通过 |

## 3. 快照存储的两种含义不要混淆

### 3.1 服务端 Rendezvous bundle 快照持久化

- **默认行为**：`relay.New` 使用纯内存 `newRendezvousStore`，进程退出即丢，重启后需发布方重新 PUT。
- **可选单文件持久化**：设置绝对路径环境变量 `RELAY_RENDEZVOUS_SNAPSHOT_PATH` 后，`cmd/relayservice/main.go` 调用 `app.ConfigureRendezvousSnapshot(path)`，切换到 `jsonFileRendezvousSnapshotStorage`。
- **完整性、权限与并发写保护**：快照封装带 `schema`（`whale.relay.rendezvous`）、`version = 1`、SHA-256 `checksum` 与严格 JSON 解码（禁未知字段与尾随值）；文件权限收紧到 `0600`，拒绝符号链接/目录，上限 64 MiB。保存流程为同目录临时文件写入 → `fsync` → 原子 `rename` → 目录 `fsync`。
- **单写者锁与 fail-closed**：打开存储时以 `O_EXCL` 创建 `<path>.lock` 独占锁文件。若崩溃后遗留锁文件，下一次启动会拒绝打开而不是抢占，需要运维确认无存活写者后处理锁文件。写盘失败会把 `storageErr` 闩锁，后续事务和限流读取返回 `503 unavailable`，避免内存态与磁盘态静默分叉。
- **重启恢复对账**：恢复时丢弃已过期条目，并与 `LeaseStore` 中未 release 且仍在 24h 新鲜窗口内的租约逐条核对；孤儿或过期租约对应快照不会恢复。
- **边界**：这是**单进程、单写者、本地文件系统**持久化，**不等于多副本存储**。多个 `relayservice` 副本不能共享这份文件做水平扩容，也没有跨副本一致性或共享 `readToken` 存储。

### 3.2 客户端路由、凭据与安全状态存储

- `RouteBook`（iOS `RouteBook.swift`、Android `core/RouteBook.kt`）只在内存中保存 recent-success、RTT EWMA、地址退避、探测时的 `probeNetworkGeneration` 与 `credentialFailedIds`；进程冷启动后重新探测，不把内存健康分当成跨重启的持久信任。
- `securePinned` 与配对静态密钥固定信息持久化在 iOS 信任存储/宿主台账与 Android 凭据存储中；Rendezvous `readToken` 默认进入 iOS Keychain / Android 安全凭据存储（均允许调用方注入内存存储，iOS 另有内存兜底副本）。这些持久化不等于 `RouteBook` 健康状态持久化。

## 4. GitHub CI 实际证据与剩余空档

本仓 [.github/workflows/p2p-verification.yml](../.github/workflows/p2p-verification.yml) 无密钥、`permissions: contents: read`，第三方 action 固定提交 SHA，触发条件为推送 `public-main`、任意 `pull_request` 与手动 `workflow_dispatch`。当前可复核结果：

| 运行 | 通过项 | 未通过或未证明项 |
|---|---|---|
| Whale `51905850264` | `structure`、Android 全部 347 个单测、`lintDebug`、发布脚本测试、`Verification gate` | 该次按路径过滤未选中 Go/iOS/formal/NAT，不把这些子系统记为该运行的通过项 |
| Whale `51899387748` | Go `gofmt`/`go vet`/`go test -race`、形式化、Linux NAT、结构检查 | Android 当时的目录撤销失败已由 `51905850264` 收尾；iOS 在 macOS 队列中取消，没有编译或测试结论 |
| dsh-web `51898885184` | 静态检查、桥 Vitest 全分片、挂载、文档一致性与 `CI checks` 总门禁 | 生产部署、真机互操作与跨仓同一构建的端到端验收 |

工作流覆盖口径如下：

1. `changes`：用 `git diff` 或 `git ls-files` 计算 `go`、`ios`、`formal`、`android`、`network` 五个开关；`transport-p2p-v1.md`、`transport-secure*.md` 与 `protocol-v1.md` 属于共享触发文件。本状态文档单独改名不会命中共享正则，但 `structure` 始终运行，手动 `workflow_dispatch` 会全选。
2. `structure`：Ubuntu 上每次执行 `bash scripts/check-structure.sh`。脚本用 Bash 内建 glob/正则/内建读取替代逐文件外部进程，取舍是避免 Windows Git Bash 在数百个 Note 与链接行上反复创建原生进程导致进程风暴；代价是脚本显式依赖 Bash 4+（不能当 POSIX `sh` 或 macOS 默认 Bash 3.2 跑），且 `content=$(<"$note")` 命令替换仍会 fork Bash 子 shell。`changes` 逐行读取路径后用 `[[ $path =~ $pattern ]]`，避免 `pipefail` 下 `printf | grep -q` 的 SIGPIPE 假失败，同时保留 `^`/`$` 的行锚语义；对多行变量直接做正则曾使运行 `51899174579` 全部子系统漏选，该运行不计验收。本轮不在本地运行它，交由 CI 判定。
3. `go`：`gofmt -l .` 非空即失败、`go vet ./...`、`go test -race ./...`。
4. `ios`：macOS 宿主上 `xcrun swift test`（不依赖模拟器），并对 `Whale.xcodeproj` 执行 generic `iphoneos` Debug 无签名 `xcodebuild build`（`CODE_SIGNING_ALLOWED=NO`），补齐 iOS App target 编译检查。
5. `network-integration`：安装 `iproute2` 与 `iptables`，编译 `./internal/relay` 测试二进制，以 `sudo env WHALE_NAT_TEST=1` 运行 `^TestNATNamespaceIntegration$`。该测试源码创建 Linux network namespace、veth、NAT/iptables 规则与真实 UDP socket，核对 STUN `XOR-MAPPED-ADDRESS`、NAT 映射与观测/连通行为。它比纯 loopback 单测更接近真实 NAT 报文路径，但仍是在 Ubuntu runner 上用 Linux 命名空间模拟的路由器，**不是运营商 CGNAT、对称 NAT 网关或家庭硬件路由器证据**。
6. `formal`：固定 Temurin 21、Python 3.12、`tla2tools` v1.8.0（SHA-256 校验）与 `z3-solver==4.13.0.0`，运行 `bash formal/run.sh`（含 `PeerRouteSelection` 的 `fixed_live`）。
7. `android`：JDK 17 与 Gradle 跑 `testDebugUnitTest lintDebug` 以及 `node --test tools/release-version.test.mjs`，不含签名发布；`--stacktrace` 与 JUnit XML 失败输出保留具体断言和源码帧，Robolectric 运行时仓库固定为 Maven Central 官方备用域名 `repo.maven.apache.org/maven2`，避免 `repo1.maven.org` 429 造成非代码失败。
8. `verify`（名称为 `Verification gate`）：`if: ${{ always() }}` 汇总 `changes`、`structure` 与全部五个子系统 job，只有 `changes`/`structure` 为 `success`、被路径选中的 job 全为 `success`、未选中的 job 全为 `skipped` 才通过，避免“失败”或意外“跳过”被汇总任务掩盖。

CI 覆盖空档：仓外 `dsh-web` 的 `dsh-remote-bridge` **不在本仓工作流内**，其 `tsgo` 类型检查与 Vitest 互操作测试必须由外部仓自己的检查或独立跨仓工作流证明；真实 HTTPS Rendezvous 部署配置、外部桥 `transportDirect`/`transportMdns`/`transportNat` 开启后的端到端联调也不由本仓 CI 自动覆盖。

## 5. 跨栈终审发现的源码/契约偏差与文档漂移

以下四项是上一轮跨栈终审登记的源码/契约偏差。Android 对应集成测试与仓外桥文档/挂载/一致性门禁已通过；iOS 对应测试仍待有效 runner，物理真机未验收：

1. **iOS P2P 与 WSEC 加密门正交（源码已修，测试待 CI）**：`ios/Sources/RemoteKit/BridgeClient.swift` 的 `probeDirectCandidateDetailed` 中 `secureRequired` 改为 `securePinned`（由当前 `secureMaterial.securePinned` 及信任存储 pin 得出），不再并入 `candidate.requiresP2PCapability`；直连探测异常分支（HTTP/网络错误 `failure(...)` 返回处）的 `secureRequired` 同样改取 `currentSecureMaterial(...).securePinned`；`commitPreparedDirectConnection` 记录成功证据改为 `secureRequired: probed.secureCodec != nil, secureActive: probed.secureCodec != nil`，使非 `securePinned` 的 legacy 明文连接可写入已验证成功。候选自身的 `requiresP2PCapability` 仍只门控 `transport.p2p.v1` 能力匹配与竞速池能力过滤，不再充当加密门。Android `probeSecureActiveOk` 保持原有 `securePinned` / 双方 WSEC 能力交集判据。测试源码：`SecureBridgeTests.swift` 的 `InbandRenewalAndOrthogonalityTests`（P2P-only 宿主 legacy 明文连通并记录成功、`securePinned` 拒绝降级）。iOS `makeRaceTargets` 仍向纯状态机 `RouteRaceTarget.requiresSecureSession` 传 `false`，运行时加密要求由详细探测的 `result.secureSessionRequired` 经 `runProbeLaunch` 合并进 `RouteProbeOutcome`。
2. **`auth != "paired"` 升级目标的凭据失败抑制（Android 已通过，iOS 待有效 runner）**：
   - iOS：`RouteRacer.swift` 的 `.unpairedHello` 分支现在同样发出 `.recordCredentialFailure(candidateId:)`，取消在途探测、置 `roundActive = false` 并发出 `.raceHalted(.unpairedHello)`，且不产生 `.recordAddressFailure`；`executeRaceActions` 据此把候选写入 `RouteBook.credentialFailedIds()`，冷竞速重启与 `attemptDirectUpgrade` 的 `excludedCandidateIds` 会排除它，阻止后续周期重探。
   - Android：`BridgeClient.probeRaceCandidate` 在 `!outcome.paired && (!allowUnpairedBootstrap || candidate.source != "legacy")` 时关闭 socket、调用 `routeBook.recordCredentialFailure` 并把 `candidateId` 加入 `credentialFailedIds`，返回 `RouteProbeResult.Failed(RouteProbeFailureKind.CREDENTIAL)`（不记地址失败、不继续本轮轮询）；`RouteRacer.race` 收到 `CREDENTIAL` 即结束本轮返回 `CREDENTIAL_FAILED` 并取消在途任务，`upgradeProbeLoop` 与 `dialBestCandidate` 对 `CREDENTIAL_FAILED` 也补记 `credentialFailedIds` / `routeBook.recordCredentialFailure`；`orderedCandidates()` 经 `RouteSelection.select` 跳过这些目标。冷拨 legacy 来源且 `allowUnpairedBootstrap == true` 的 `auth:"unpaired"` 仍按契约 §7.3 第 3 条落 `Live(paired:false)` 配对引导。两端抑制均为进程内凭据失败集合，**不会物理删除持久配置直连地址**，也绝不拆断当前已配对活跃连接。测试源码：iOS `ConnectivityCoreTests` 的 `.unpairedHello` 断言扩展；Android `BridgeClientRoutingTest` 的升级未配对抑制、旧 P2P-only 明文与结构化冷拨未配对用例。
3. **iOS 带内同代续约（源码已修，测试待 CI）**：`BridgeClient.learnInbandTransport` 先解析候选包，再对同 `(hostIdentity, bootId)` 做代次分支：`generation < learnedBundleGeneration` 拒绝；同代要求保存的原始 `candidates` JSONValue 数组完全相等（覆盖 raw `candidate.expiresAt` 不可变）且 `bundleExpiresAt > learnedExpiresAt` 严格延长，满足时只更新 `learnedExpiresAt` 与 `learnedCandidates`（重算候选包级有效期），不递增 `catalogEpoch`、不清 `nextRendezvousFetchAtMs`、不发 `signalRouteRace()`、不轮换或取消 writer；更高 `generation` 走完整目录更新。测试源码：`InbandRenewalAndOrthogonalityTests.inbandSameGenerationRenewal`。
4. **仓外桥 README 与 i18n 记录（文档已同步，外部仓 CI 已通过）**：`dsh-web/packages/dsh-remote-bridge/README.md` 与 `README.zh.md` 已同步补入 `secure.session.v1` 与 `transport.rendezvous.v1` 条件能力、加密 WSEC 记录内下发 `readToken` 的 RPC 契约与「传输」正文说明，并更正「本包不把 `readToken` 下发给手机端」的旧句；原有 `transportMdns` / `transportNat` 配置行与说明保持不动。`README.i18n.yaml` 的 `blobHash`、两侧结构签名、`node scripts/verify-docs.mjs` 与桥 `tsgo` 已由 dsh-web 运行 `51847216493` 验证；后续 60 秒轮换冷却与目录代次文档修正由运行 `51898885184` 验证。

5. **目录 epoch 绑定 writer、探测与提交（Android 已通过，iOS 待有效 runner）**：iOS 与 Android 都按目录不可变投影区分「初次采纳、同代续约、真正的新目录」。初次采纳和同代合法续约不撤健康 writer；不可变目录变化才递增 `catalogEpoch` 并撤销非 legacy writer。冷拨、升级提交和业务写复核目录代次，Android 还复核当前 `networkGeneration`。Android 配置变化会强制唤醒 Rendezvous 并绕过普通 GET 间隔，撤销哈希只取 tracker 已接受的当前包，不取可能被拒绝的响应包。iOS `commitPreparedDirectConnection` 对过期探测返回 `nil`，调用方不得再执行竞速完成逻辑。测试源码：iOS `SecureBridgeTests.catalogGenerationChangeRevokesStructuredWriter`、Android `ConnectivityBridgeTest` 的 generation 2 空目录撤销用例。
6. **Android 过期带内快照不得压制新鲜签名目录（Android 已通过）**：`orderedCandidates()` 在合并前分别过滤过期 `learnedCandidates` 与 Rendezvous 候选；`RouteSelection.deduplicate` 对同端点按 `structured → inband → legacy`、`bundleGeneration` 与 `expiresAt` 降序选一条，不再用最早到期时间覆盖已验签的新鲜记录。Android 同代续约也要求不可变哈希与原始候选不变、包级到期严格延长。
7. **iOS 冷拨凭据失败不得回退 Relay 重试同一凭据（源码已修，测试待 CI）**：冷竞速的 `.credentialFailure` 独立于普通地址失败透传，终止本轮并进入失败态，不再落入 Relay failover；`ColdRouteCredentialRefusalTests.tokenInvalidDoesNotRedialRelay` 覆盖只拨 LAN、不拨 Relay。
8. **直连提交后的 Relay 控制面信息补齐（源码已修）**：iOS `commitPreparedDirectConnection` 在切换后调用 `adoptRelayAnnouncement` 与 `offerRelayGrant`，避免直连竞速赢家绕过原主连接路径而丢 Relay 公告和 grant。
9. **iOS Relay 冷启动重连不得强断健康直连（源码已修）**：`AppModel.relayRelaunchIfCold` 只有在实际活跃 origin 仍为 `pair.relay` 且没有在途业务写时才允许强制重连；单纯收到 Relay 公告不再撤销已经升级的健康直连。
10. **门禁与运维文案收口**：`changes` 匹配消除 SIGPIPE 假失败，结构脚本显式拒绝 Bash 3.x；新增 Go Relay 报错与运维消息使用中文。桥接双语 README 已更正为「显式轮换受 60 秒冷却约束、目录不变不强制新代次」，并同步 `README.i18n.yaml`。

11. **最新上游 AEAD 合并兼容（源码已整合，合并后 CI 待跑）**：双端保留上游公网文本 AEAD、错误透传与 Android 前后台保活/Host Store 恢复；旧公网入口只走 AEAD，LAN/非 AEAD 新直连才协商二进制 WSEC Flight，避免两套握手错误叠加。统一发送门覆盖业务请求和 ping/pong；上游 AEAD 帮助器在 iOS 泛化为 `BridgeSocket`，Android 接入多候选 `openSocket`。没有删除上游 AEAD 源码、测试或 Note。当前仓外桥与上游公开桥的安全能力仍分属不同基线，跨仓组合与 Relay-only 的 WSEC `readToken` 获取尚未闭环。

## 6. 仍然明确存在的架构与验收缺口

以下缺口不能用“源码已接线”抹掉，也不得在发布说明中写成已支持：

1. **直连 QUIC 的边界**：仅在明确配置且协商的同机路径上生效。历史签名目录 `carrier:quic` 仍不独立拨号，尚无任意 NAT 下的 QUIC 成功率实测。
2. **无缝迁移边界**：多路径会话能保留逻辑连接，但不同 AEAD 会话之间仍走原子 writer 切换和 Gap + 基线恢复。
3. **共享范围**：旧 JSON 快照仍只支持单机。多副本改用 PostgreSQL；数据库自身的 HA、连接迁移、流量配额统一扣减与跨地域延迟未验收。
4. **真机同时打开**：会话内出站协调和同端口业务已接线，签名包内的 `simultaneous-open` 枚举仍不接受；交叉 SYN 和生产 NAT 条件未验收。
5. **真实运营商 / 网络矩阵缺口**：尚无物理 iPhone 17 与 Android 真机在蜂窝 4G/5G（含 CGNAT、IPv6-only/464XLAT）、家庭对称 NAT、端口限制锥形 NAT、NAT hairpin 失效、AP/client isolation、Wi-Fi↔蜂窝来回切换、锁屏/后台挂起与重连、多运营商/多地区公网路径下的成功率、时延、耗电与回退 Relay 矩阵证据。Linux `netns` + `iptables` 集成测试只覆盖受控拓扑。
6. **跨仓安全基线缺口**：当前 Whale 同时兼容旧公网 AEAD 与新 WSEC，但仓外阶段桥只含 WSEC，上游公开桥已含公网 AEAD；两边尚未形成同一构建组合。尤其旧公网 AEAD 只接受文本密封帧，不能承载二进制 WSEC Flight，因此 Relay-only 下经 WSEC 获取 `readToken` 仍不可宣称可用。需要先完成 dsh-web 基线整合与跨仓互操作，再验收 Relay→Rendezvous→直连升级。
7. **生产安全与部署缺口**：外部桥 `transportDirect` 默认关闭，开启后的防火墙/端口暴露/TLS 证书或局域网明文边界、Rendezvous 公网 HTTPS 基址与限流容量、租约 secret 与 `readToken` 的实际生命周期、`securePinned` 跨端首次固定与撤销重配对运维流程，均未在本轮生产验收。`secure.session.v1` 不是 Noise、TLS 或 VPN；首次明文 `ws://` 配对仍可能暴露 Bearer/配对凭据，Active 后外层帧长度与时序元数据仍可见。

## 7. 敏感信息与开源边界核对

- 本文只引用仓库内相对链接与代码符号；仓外 `dsh-web` 路径一律用反引号文本而非 Markdown 链接，避免链接门禁误判或公开文档失效。
- 本文与本轮修改的决策记录不包含私钥、配对 token、`deviceToken`、`lease secret`、`readToken` 实值、`.p8`/`.p12`/`.pem`/`.env` 内容；测试向量只引用源码路径，不复制生产凭据。
- 未新增对 `docs/evidence/` 的 Markdown 链接，未触碰证据目录或任何凭据文件；文档描述只覆盖工程实现与验证证据，不写商业推广口径。
