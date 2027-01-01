# Agent Note: WebRTC 数据通道作为 W1 并行辅路

Status: implemented

## Problem

真机反馈集中在「探测打洞不成再切换、切过去仍失败，然后整页断连」：现有手机先用自建 UDP cookie、TCP 同时打开和自动局域网/公网探测抢跑，失败后依赖主 WebSocket 中继。它已经能用同一 AEAD 会话搬 W1 包，但每次失败仍容易表现为一条线路从启用变为整段会话重建。参考 RustDesk 1.5 的并行竞速做法，WebRTC 的 ICE/DTLS/SCTP 可以把发现、连接验证和重传集中在一个成熟的路径里，同时继续把原 Relays/TCP/UDP 留作回退；因此它适合作为额外承载，而不是替换现有传输。

此前的[UDP 活性与恢复记录](../bug-fix/2026-12-31-udp-path-progress-and-recovery.md)明确选择不引入 WebRTC 依赖。本条按本次产品决定取代那个依赖限制：只新增一个默认开启、可关闭的可选辅路，不改变既有路径、配对、AEAD、单写者或冻结路径。

## Decision

- 协议新增 `transport.webrtc.v1` 能力和同名方法，不提升 `hello.r.minor`。宿主只在客户端声明能力、已配对 AEAD、签名目录可用且本地适配器启用时回显能力；只有申请 `transport.bond.v1` 后才返回 `webrtc:true`。仅含 WebRTC 的 bond offer 也允许创建，但旧客户端没有声明时仍回 `unknown-method`。见[协议 §41.11](../../../../docs/protocol-v1.md)。
- 手机创建唯一的 PeerConnection 和标签 `whale-webrtc-v1` 的有序可靠 DataChannel，经已有配对 AEAD 请求发 SDP offer；宿主在加密请求内返回完整 SDP answer，双方使用内嵌候选，不建立新的公网信令字段。手机 ID、SDP 大小、媒体行、标签与可靠性均验证。宿主 `werift@0.29.5` 是纯 TypeScript 实现；Android 用 `io.github.webrtc-sdk:android:137.7151.05`，iOS 用 stasel WebRTC 137.0.0（与 Android 同代）。
- DataChannel 只承载既有 `W1` 密封文本，由 [`WebRtcDirect` Android](../../../../android/app/src/main/java/dev/dsh/whale/core/WebRtcDirect.kt)、[iOS](../../../../ios/Sources/RemoteKit/WebRtcDirect.swift) 和仓外宿主 `src/host/webrtc.ts` 适配。超 60,000 字节的 UTF-8 消息按一字节头分片（1=续片，0=末片/整条），上限 10 MiB，严格重组；非法头、超长、非二进制或非法 UTF-8 只移除本 lane。W1 的 HMAC/序号窗口和内部 AEAD 都原样保留，DTLS 指纹不被当作配对身份。
- DataChannel 只在 open 后加入 `RouteBond`；`W1.p/r` 先做认证往返，业务回执才让选路权重生效。主 WebSocket、区域、UDP、TCP、QUIC 和 writer 都不因 WebRTC 尝试先拆除；主路以允许关闭码失联而 WebRTC lane 已有验证时，同一会话继续。瞬时 `disconnected` 等 5 秒，45 秒无验证的 lane 移除；失败只撤回这一路径，不重发未知结果的写操作。诊断只在确认承载后标为 `webrtc`/WebRTC 直连。
- 宿主 `DSH_REMOTE_WEBRTC` 默认启用，`off`/`0`/`false` 关闭，无法识别的非空值也关闭；`DSH_REMOTE_WEBRTC_ICE_SERVERS` 是至多 12 项且 TURN 必须有完整凭据的 JSON，解析失败不降级成只有 STUN。默认使用与客户端 AutoDirectConfig 共用的 12 个公开 STUN（Cloudflare、Google、小米、哔哩哔哩、Nextcloud、HITV、斗鱼、BlackBerry、hot-chilli、VoIPBuster、SIPNET），原有 UDP 观测与 WebRTC ICE 均自动读取并按 12 个上限去重。客户端仍未接收宿主 TURN 凭据：这是首版的已知边界，不能把宿主配置当作双端 TURN 保证。
- Android 与 iOS 都保留原中继和打洞作为并发与保底；Android 新增 `WebRtcDirect`/`WebRtcFraming` 及分片单测，iOS 加对应 Swift 文件和 Swift Testing 用例；仓外桥新增 `webrtc.ts`、分片/回环 PeerConnection 测试并更新方法数哨兵。

## Alternatives considered

- **用 WebRTC 完全替换中继、TCP/UDP 打洞。** 落选。WebRTC 仍受对称 NAT、UDP 封锁、STUN/TURN 可达性影响；没有它时原 WebSocket 必须能独立保底。RustDesk 也是并行竞速，不是先停旧路再切 WebRTC。
- **继续只调现有 UDP 探测/重传和超时。** 落选。近期的多 STUN、平滑 RTT、同包补送已缓解抖动，但用户仍能在打洞失败后整条断连；再延长超时只会让无响应时等更久，补不上 ICE 与 DTLS/SCTP 的连通性判断和可靠串流。
- **WebRTC 直接发送业务 JSON 或新建第二 writer。** 落选。绕过 W1/HMAC 会放宽同一 AEAD 会话的单写者、序号去重和失败不重发未知写语义；DTLS 只证明这条连接的握手对象，不证明它是已配对设备。
- **把 TURN 凭据随 `hello` 明文普发或用公共 TURN 默认。** 落选。凭据属于用户的成本和安全边界，不能出现在普通能力列表、日志或 URL；首版只让宿主按本机配置使用 ICE 服务器，双端 TURN 下发另设受认证字段与生命周期。

## Consequences

- 网络允许 ICE 时，手机可把中继降为控制/回退，直连候选与原有 UDP/QUIC/TCP/区域路径并行，只有 W1 往返通过后才承载业务；失败不再需要主动拆除主连接来「再试」一次。
- 仓外宿主 `werift` 实际回环测试已覆盖打开前不注册、`whale-webrtc-v1` 有序通道、130 KB/90 KB 双向分片、格式/越界拒绝与配置关闭；验证了宿主库行为，不证明浏览器与原生 WebRTC 互通或真实公网 NAT 行为。
- Android JVM 全量单测与编译（含新分片单测）已在本机执行；iOS 依赖包、原生适配与测试仅源码接入，Windows 无 Xcode/Swift 工具链，未编译未真机；Android/iOS 与宿主真实跨端、物理手机 Wi-Fi/蜂窝切换、运营商 CGNAT、STUN 实测、TURN、吞吐和高负载尚未验收。宿主/Android/iOS 的连接状态仅作为本机证据，不能替代上述验收。
- 公开协议仍要求配对 AEAD 与署名目录；未声明能力的旧客户端逐字节保持旧握手与旧选路。