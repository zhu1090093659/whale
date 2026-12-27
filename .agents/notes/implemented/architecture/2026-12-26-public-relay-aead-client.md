# Agent Note: 手机客户端公网 AEAD 握手、fragment 配对码与错误原因透传

Status: implemented

## Problem

宿主侧 `dsh-remote-bridge`（`dsh-web` 仓提交 `fa1fe9562`）对不可信公网入口（`tunnel` 与 `relay-bridge`，如 `*.dsh-market.com` 和 `*.trycloudflare.com`）强制了帧级 AEAD：在任何协议 v1 明文之前必须先完成 `aead.hi` / `aead.accept` / `aead.confirm` 密钥确认，`hub.attach` 推迟到 AEAD ready，`Authorization: Bearer` 不再参与身份绑定，URL 带 `token` 查询键在升级处直接回 HTTP 403，公网配对码改为 `wss://<host>/ios/v1#token=<bootstrapToken>`（fragment 不进入 HTTP 请求行）。

而 Whale 的 iOS（`RemoteKit`）与 Android（`core`）客户端仍按旧的「握手头 Bearer + 明文 `hello` + `?token=` 配对链接」实现，且两端都没有协议 AEAD。结果是公网地址在 WebSocket 101 升级成功、客户端刚发出明文 `hello` 时就被宿主回 `{"t":"aead.refused","code":"aead-required"}` 并关闭：Android `Envelope.decode` 把 `aead.refused` 当未知 `t` 抛 `Malformed` 仅记日志，随后关闭触发 `failPending` 把挂起的 `hello` 结算成 `Disconnected("hello")`，界面不断显示「重连尝试第 N 次：hello was cut off by a dropped connection」直至耗尽重试；iOS 同样在 `receiveLoop` 把 `aead.refused` 当不可解码帧忽略后按断开处理。真实原因被吞掉，局域网正常而公网确定性连不上。

## Decision

1. **按实际拨号 host 分流加密入口。** iOS 按 `runOneConnection` 当次 `origin` 的 host、Android 按本次 `normalizeOrigin` 结果的 host 判定：回环、RFC1918 私网、链路本地、`169.254`、`::1`、IPv6 ULA/link-local、`.local` mDNS 属本地/局域网入口，保持原有明文协议 v1 与 `Authorization: Bearer` 不变；其余公网 origin 强制 AEAD，绝不回退明文或 `?token=`。拨号 URL 统一为干净的 `<wss://host>/ios/v1`（无 query、无 fragment），公网请求不带 `Authorization` 头。
2. **客户端 initiator 帧级 AEAD 与宿主逐字节对齐。** 外层控制帧为 `aead.hi`（`v:1`、`rid`、`epk`、`n`）、`aead.accept`、`aead.confirm`（`ci`）、拒绝帧 `aead.refused` 与密封信封 `{"t":"aead","d":...}`。`rid` 为 `HKDF-SHA256(ikm=SHA256(UTF8(secret)), salt=UTF8("dsh-remote-bridge/aead/v1/routing"), info=UTF8("routing-id"), L=16)` 的 base64url；密钥由临时 P-256 ECDH 32 字节 shared secret 派生，salt 为 `SHA256(UTF8(secret))`，transcript 为 `SHA256(label || epkI || epkR || nI || nR || uint32BE(0))`（空 identity 也写 4 字节长度前缀），`c2s`/`s2c`/`confirm-i`/`confirm-r` 的 info 均为 `UTF8(label + suffix) || transcript`。`epk` 用 65 字节未压缩点 X9.63（`0x04||X||Y`），不是 JCA `getEncoded()` 的 SPKI DER。密封负载为 `version(1=0x01) || uint64BE(counter) || ciphertext || tag(16)`，AES-256-GCM nonce 为 `0x00000000 || uint64BE(counter)`，AAD 为 `label || transcript || dirByte(1 或 2) || uint64BE(counter)`；密封帧不做 deflate。
3. **`secret` 以字符串参与哈希，配对与重连区分来源。** 公网 AEAD `secret` 优先级：配对窗口的 `pairingBootstrapToken`（原始 bootstrap token 字符串）> 已配对 `deviceToken` 的 `tokenHash`（即 `SHA256Hex(deviceToken)` 的 64 位小写 hex **字符串**本身，不 hex 解码成 32 字节）。两者皆无时客户端立即以「需要配对 token / device token」明确失败，不空耗超时。接收端维护 1024 槽重放窗口：GCM 校验通过后才推进窗口，重放与滑出窗口的旧帧静默丢弃不断连，GCM tag 失败、版本/长度非法、ready 后明文注入均为致命错误并关闭连接。AEAD ready 后包括 `ping`/`pong` 在内的所有内层协议帧一律密封发送，客户端握手超时上限与服务端一致为 10 秒（10 秒内未 ready 判失败）。10 MiB 的 `MAX_FRAME_BYTES` 只约束 AEAD 封装前/解开后的内层协议帧；密封信封因版本头、GCM 标签与 base64url 编码而增大，客户端接收端不得按外层字节数报 AEAD 协议错误。安卓最初误加该检查导致大看板断线，修复与回归见 [安卓 AEAD 大帧兼容、连接恢复与前后台保活](../bug-fix/2026-12-26-android-aead-sync-and-background-connection.md)。
4. **配对窗口用 bootstrap token 建连，完成后清理并切到 `deviceToken`。** 公网首次配对时，尚未在宿主名册里的设备只有用 bootstrap token 作 `secret` 才能通过宿主 `rid` 查表完成 `aead.hi` 并拿到未配对的 `Live` 连接。Android 由 `runPairingAttempt` 在应用配对路由前统一调用 `setPairingBootstrapToken(parsed.token)`，并在 `onPaired` 后、重连前或任一步失败回滚前清回 null；`ConnectionScreen` 的兜底 hooks 与 `AndroidServices` 的实际 hooks 只委托 bridge，不再各自维护生命周期，详见[安卓配对票据生命周期修复与扫码入口](../bug-fix/2026-12-27-android-pairing-token-and-scanner.md)。iOS 仍由 `AppModel.pairHost` 在等链路 `Live` 前设置票据、在携带新 `deviceToken` 重连前清理。`pair.begin`/`pair.finish` 在 AEAD 内发出后，携带新 `deviceToken` 的重连必须不再使用已被宿主单次消费的 bootstrap token，确保用 `tokenHash(deviceToken)` 绑定设备身份，而不是只把界面状态改成已配对。`SessionStore.pair` 同步该清理与重连语义，并保留原有离线快速失败文案。
5. **`BootstrapToken.parse` 双载体解析配对 token。** 两端在现有 JSON（`token`/`url`/`origin`）、query `?token=`、裸 token 之外，URL 分支同时接受 `#token=<value>` fragment（percent 解码，query 非空优先、fragment 其次），`origin` 仍经 `normalizeOrigin` / `origin(of:)` 只保留 scheme/host/port。公网 fragment 不随升级请求出门；局域网链接继续用 `?token=` 可用。
6. **错误透传真实原因，不把策略拒绝伪装成断连或凭据失效。** `aead.refused` 被传输/信封层显式识别，保留其 `code`（如 `aead-required`、`handshake-failed`）直接结算连接尝试；upgrade 非 101、GCM 校验失败、版本错误、超时等都在 pending `hello` 或首连阶段以具体描述进入 `Retrying.reason`（Android）或 `LinkFailure.detail`/`summary`（iOS），只有没有任何具体原因时才用兜底断开文案。AEAD 握手拒绝在 iOS 归类为 `isAddressFault == false` 的 `.refused`（不触发无意义的地址 failover），两端都不把它归入清除本地 `deviceToken` 的凭据失效路径。

## Alternatives considered

- **公网只保留 TLS 加 `Authorization: Bearer` 并在被拒后回退重试**：被否。宿主 `fa1fe9562` 已对公网明文 fail-closed（`aead-required` 直接断开），且威胁模型把终结 TLS 的中继运营者放在信任边界之外；回退只会制造确定性失败循环。
- **客户端对局域网与回环也一律先发 `aead.hi`**：被否。服务端 `direct`/`lan` 分支用 `aead.required: false` 但也接 `aead.hi`，而 `resolveSecret` 只认当前名册 `tokenHash` 与未过期 bootstrap token；本地存在过期/不匹配凭据时主动发 `aead.hi` 会触发 `handshake-failed` 拆掉本来能正常工作的 LAN 明文连接，还会破坏既有 LAN 单测与旧服务端兼容。保留 LAN 原行为最稳。
- **公网请求继续带 `Authorization: Bearer` 或把 token 放 query 以兼容旧桥**：被否。公网服务端明确忽略 header 身份并拒绝一切 `token` 查询键（403）；保留它们只会把设备令牌交给终结 TLS 的中间层日志。
- **在 Android 引入 BouncyCastle 或第三方加密库实现 HKDF/P-256/AES-GCM**：被否。JCA/JCE 自带的 `Mac`（`HmacSHA256`）、`KeyAgreement`（`EC`）与 `Cipher`（`AES/GCM/NoPadding`）已覆盖全部原语，不增加包体积与供应链面；CryptoKit 在 iOS/macOS 原生提供同等能力。
- **配对成功后只调用 `setToken` / `notePaired` 切换 UI 状态而不重连底层 socket**：被否。公网 `deviceId` 身份在宿主侧由 AEAD `rid` 对应的 `tokenHash` 在握手时绑定，旧连接若用 bootstrap token secret 建立，内层连接仍处于未绑定 `deviceId` 状态，后续 `session.*` 会回 `unpaired`；必须清掉 bootstrap 覆盖后用新 `deviceToken` 重连。

## Consequences

- 公网 `*.dsh-market.com` / `trycloudflare.com` 入口在宿主强制 AEAD 后重新可用，且局域网与回环直连行为逐字节不变。
- 首次公网配对依赖 30 秒有效的一次性 bootstrap token 完成 AEAD 与 `pair.begin`；用户扫码或粘贴过期二维码会收到 `handshake-failed` 或 `token-invalid` 的明确原因，需要重新取码，且不会因此删掉本地其它凭据。
- 密封通道上的内层帧不做 raw deflate：密封帧统一是文本 JSON 信封，客户端发往公网 AEAD 的内层帧一律为未压缩 JSON 文本的密封负载。
- 错误分类层面，AEAD 握手失败与拒绝原因是「该地址握手策略拒绝」而非「地址不可达」，iOS 因此不切去备选 LAN 地址掩盖公网真实失败，用户能在重试原因里直接看到 `aead-required` / `handshake-failed` / HTTP 状态码。
- 测试与验证边界：两端单测共用由宿主 `crypto.ts` 与真实 `AeadSession` 对拍生成的确定性黄金向量（`rid`、密钥、确认标签、双向密封帧与重放/篡改负例）。Android `testDebugUnitTest lintDebug` 由 GitHub Actions（`.github/workflows/android.yml`）执行（`dev` 分支不在其 `push.branches` 内，故用 `workflow_dispatch` 触发 CI，且不触发 `main` 的 release job）；iOS 仓内没有 GitHub Actions workflow，其验证在 Mac 上跑 `swift test`（全量 `RemoteKitTests`）与 `xcodebuild build -destination "generic/platform=iOS" CODE_SIGNING_ALLOWED=NO`，不依赖模拟器，也不等同于真机安装验收。
- 本记录取代 [protocol-v1.md §4 鉴权](../../../../docs/protocol-v1.md) 在不可信公网入口上的 Bearer 首选与 `?token=` 退路约定（该节历史正文不改写，仅互链本记录）；`direct`/`lan` 入口仍以该节为准。与中继地址优先级和错误分类原则见 [中继优先的两条地址、拨号失败分类与一次扫码两条路](2026-10-25-relay-first-addresses-and-failover.md)（本次新增的 AEAD 拒绝沿用其「非地址类不换地址」原则）。
