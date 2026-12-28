# Whale 系统架构 · 平面、协议内核与安全边界

<p align="center">
  <strong>从手机到 DeepSeek Harness (DSH) 宿主与可选云服务的整体设计</strong><br>
  <em>控制与会话面 · 账号与推送面 · 团队协作面 · RemoteKit · 端到端加密</em>
</p>

本文说明 Whale 的系统拓扑、通信内核、服务端、加密模型与渲染沙箱，以及为什么客户端只用普通 WebSocket。图和源码路径以 iOS 实现为例，Android 的分域见 [android-architecture.md](android-architecture.md)。

- **会话只在手机与宿主之间：** 控制与会话面直连宿主，账号服务和 Team Hub 都读不到会话内容。
- **云服务都是可选的：** 不登录、不部署服务端，也能配对和使用自己的宿主。
- **传输保持简单：** 两个客户端都不链接 Tailscale、VPN 或其他传输框架，第 6 节说明这个决定的依据。

<div align="center">

[拓扑与数据流](#1-系统拓扑与数据流) · [RemoteKit](#2-remotekit-协议内核) · [安全与加密](#3-安全体系与端到端加密架构) · [服务端](#4-go-账号与中继服务端架构) · [界面与微前端](#5-界面架构与受控微前端系统) · [架构演进](#6-架构演进与-tailscale-测量仪历史溯源) · [索引](#7-文档索引与权威基线) · [移动运维台与多宿主](#8-移动运维台双向终端与多宿主连接架构2026-12-28-追加)

</div>

## 1. 系统拓扑与数据流

### 1.1 总体架构概览与三大核心平面

DSH Remote 系统是一个轻量级、低延迟、面向智能体交互的原生移动端遥控体系。整个架构清晰地解耦为三个独立的逻辑与物理平面：

1. **控制与会话面 (Control & Session Plane)**
   - **交互实体**：Whale iOS 客户端与运行在工作站或服务器上的 DSH 宿主环境。
   - **通信链路**：基于 WebSocket (Protocol v1) 协议长连接，挂载于 DSH 宿主的 Remote Bridge 模块 (`dsh-remote-bridge`)。
   - **业务职责**：会话名册拉取、实时会话流增量传输 (`session.delta`)、智能体工具执行审批与应答、工作区及任务看板状态双向同步、以及交互卡片下发与交互结算。
   - **核心特征**：端到端直连或基于标准反向代理穿透，不在任何第三方中转节点解密或留存会话数据。

2. **账号与推送面 (Account & Push Plane)**
   - **交互实体**：Whale iOS 客户端、自建 Go 账号与中继服务 (`account.chatwithai.icu`)，以及 Apple 推送通知服务 (APNs)。
   - **通信链路**：HTTPS (RESTful / JSON / TLS 1.3) + HTTP/2 双向证书认证 (APNs Gateway)。
   - **业务职责**：多源身份认证 (Sign in with Apple / GitHub OAuth)、StoreKit 2 与 App Store Server API 订阅凭据裁决、端到端加密配对库 (Cloud Pairing Vault) 零知识存储，以及集中式 APNs 推送代发中继 (Push Relay)。
   - **核心特征**：独立部署于公网 VPS，与特定 DSH 宿主解耦；服务本身不触碰用户宿主配对明文凭据，实现零知识存储。

3. **团队协作面 (Team Hub Plane)**
   - **交互实体**：Whale iOS 客户端与团队协作中枢 Team Hub (`hub.chatwithai.icu`)。
   - **通信链路**：HTTPS REST API 与 WebSocket 频道长连接。
   - **业务职责**：团队看板、协同问题流 (Issues)、评论讨论与跨成员任务协同。
   - **核心特征**：无缝打通个人会话与团队任务，通过 Go 账号服务签发的短期非对称 ES256 JWT 断言令牌实现无感知免密联合身份认证。

### 1.2 系统拓扑全景图

```text
+----------------------------------------------------------------------------------------------------+
|                                      Whale (iOS Client / App)                                      |
|                                                                                                    |
|  [ SwiftUI Views & Liquid Glass ] <---> [ AppModel / SessionStore / BoardStore / TeamHubStore ]   |
|                                                      |                                             |
|                     +--------------------------------+-------------------------------+             |
|                     |                                |                               |             |
|          [ RemoteKit Kernel ]               [ PairingVault ]                 [ AccountAPI ]        |
|       (BridgeClient / Envelope)          (AES-GCM / iCloud Key)         (HTTPS / Push / Billing)   |
|                     |                                |                               |             |
+---------------------|--------------------------------|-------------------------------|-------------+
                      |                                |                               |
       Protocol v1    | (WebSocket)                    |                               | HTTPS (TLS 1.3)
      ws:// or wss:// |                                |                               |
                      v                                |                               v
+------------------------------------+                 |              +------------------------------------+
|       DSH Remote Bridge            |                 |              |         Go Account Service         |
|  (dsh-web / @deepseek-ai/dsh)      |                 |              |     (account.chatwithai.icu)       |
|                                    |                 |              |                                    |
|  - Envelope & Seq Enforcement      |                 |              |  - SQLite + schema_migrations      |
|  - Event Fanout & Subscription     |                 |              |  - Apple ID & GitHub OAuth         |
|  - Tool Approvals & Questions      |                 |              |  - StoreKit 2 & Server API Verify  |
|  - UI Surface Card Dispatch        |                 |              |  - Zero-Knowledge Vault Storage    |
|                 ^                  |                 |              |  - APNs Push Relay Proxy           |
|                 | IPC              |                 |              +-----------------+------------------+
|                 v                  |                 |                                |
|         DSH Host Engine            |                 |                                | HTTP/2 (Token Auth)
|  - Local File Sandbox & Tools      |                 |                                v
|  - Agent Presets & Task Board      |                 |              +------------------------------------+
|  - Language Model Orchestration    |                 |              |             Apple APNs             |
+-----------------+------------------+                 |              |   (api.push.apple.com:443)         |
                  |                                    |              +-----------------+------------------+
                  |                                    |                                |
                  | Local / Remote Push Event          | Encrypted Vault                | Push Notifications
                  +------------------------------------+ (POST /v1/pairing/vault)       | & Live Activity Updates
                  |                                    |                                v
                  v                                    +-----------------------> [ Whale Device Lock Screen ]
     +--------------------------+                                                [ & Dynamic Island Area    ]
     |         Team Hub         | <==== ES256 Account Assertion JWT ====
     |  (hub.chatwithai.icu)    |
     +--------------------------+
```

### 1.3 端到端核心业务数据链路

#### 链路 A：会话遥控与实时流交互链路
1. **连接握手**：Whale 发起 WebSocket 连接，发送 `hello` 信封，携带客户端版本 (`ios/0.1`)、协议版本 (`proto: 1, minor: 1`) 与声明能力集（如 `session.stream.v1`, `board.v1`, `questions.v1`, `ui.v1`, `frame.deflate.v1`）。
2. **鉴权校验**：握手帧或后续请求携带长效设备令牌 (`deviceToken`)，Bridge 比对哈希通过后允许后续指令。
3. **基线与增量流**：客户端发送 `session.list` 获取会话名册，发送 `session.snapshot` 获取当前会话窗口。当大模型产生输出或工具产生动作时，Bridge 通过 `session.delta` 事件单向推送到客户端。
4. **决策下发与应答**：当宿主遇到 `ask_user_question` 或执行审批时，下发 `question.request` 事件，Whale 本地唤起浮动审批卡片，用户点选后调用 `question.answer` 方法闭环。

#### 链路 B：跨设备配对与零知识同步链路
1. **首次配对**：用户扫描工作站 Web GUI 呈现的临时 Bootstrap Token 二维码，触发 `pair.begin` 与 `pair.finish`，利用手机安全隔区硬件密钥签名换取长效 `deviceToken` 与 `deviceId`。
2. **密文云端封包**：客户端读取 iCloud Keychain 派生的 32 字节主密钥，对 `origin`、`deviceToken`、`deviceId`、`savedAt` 执行 AES-GCM 本地加密，将密文、随机 Nonce 与 Key ID 上传至 Go 账号服务的 `POST /v1/pairing/vault`。
3. **异机恢复**：用户在登录同 Apple ID 的第二台 iOS 设备时，App 从 Go 账号服务拉取加密 Vault，并从本机 iCloud Keychain 获取对称密钥直接解密，实现跨设备免扫码无缝漫游。

#### 链路 C：APNs 推送中继闭环
1. **设备登记**：Whale 本地获取 APNs Device Token 与实时活动 Push Token，调用 `POST /v1/push/register`，携带手机 SPKI 公钥指纹，服务端签发有约束的 `relayToken` 并存入 `push_devices`。
2. **名册上报**：Whale 在与 DSH 宿主握手时，通过 `push.register` 方法将该 `relayToken` 与账号服务中继地址登记至宿主。
3. **事件代发**：当会话完成执行或需要用户输入时，宿主桥向 Go 账号服务 `POST /v1/push/relay` 发送 `{event, sessionId, hostTag?, approvalId?, questionKey?, category?}`（桥直连 APNs/FCM 亦携带同源元数据），Go 服务完成鉴权、滑动窗口限流与元数据白名单清洗后，重建 APNs 或 FCM 载荷并分别经 HTTP/2 APNs 或 FCM HTTP v1 下发（详见 §4.5 与协议 §42.6）。

---

## 2. RemoteKit 协议内核

RemoteKit 是 Whale 客户端的协议实现内核，以纯 Swift 编写（不引入任何外部网络或数据框架），完全依据 `docs/protocol-v1.md` 冻结契约实现。

### 2.1 信封编解码与边界守卫 (Envelope.swift)

通信协议单帧强制为单一合法 JSON 文本对象（在协商开启压缩时可承载为 Binary 帧），严禁单帧多对象或流式拼接。

1. **单帧 10 MiB 硬上限保护**
   - 规定常数 `ProtocolV1.maxFrameBytes = 10485760` (10 MiB)。
   - **先检后解**：解码器必须在解析任何 JSON 结构前，直接通过收到的底层 UTF-8 字节数进行前置判断。若字节数超限，立即抛出 `EnvelopeError.tooLarge` 并阻断，彻底杜绝大帧攻击导致的内存对象图爆炸。
   - **AEAD 外层不计入**：公网 AEAD 下这项检查针对解密后的内层协议帧；密封信封增加版本头、GCM 标签与 base64url 编码后会更大，不能把外层字节数当作该 10 MiB 判定。
2. **信封格式严格区分**
   - 客户端发往服务端请求帧：`{"t":"req","id":<uint>,"m":"<method>","p":{...}}`。
   - 服务端返回成功响应帧：`{"t":"res","id":<uint>,"ok":true,"r":{...}}`。
   - 服务端返回错误响应帧：`{"t":"res","id":<uint>,"ok":false,"e":{"code":"<str>","msg":"<str>"}}`。
   - 广播事件帧：`{"t":"event","seq":<uint>,"topic":"<topic>","payload":{...}}`。
   - 双向保活探针帧：`{"t":"ping","ts":<double>}` 与 `{"t":"pong","ts":<double>}`。
3. **确定性键排序 (sortedKeys)**
   - 编码器显式启用 `outputFormatting = [.sortedKeys, .withoutEscapingSlashes]`，保证发出的每一帧在字节级稳定可断言，杜绝不同架构序列化差异引起的哈希与排查困难。

### 2.2 连接序号与乱序检测 (SeqTracker.swift)

长连接在移动网络环境（弱网切换、基站跳跃）中极易发生静默丢包或事件乱序。协议 v1 将事件序列与会话游标严格解耦：

1. **连接级序列号 (EventSequence)**
   - 服务端针对**单一 WebSocket 连接**维护独立的事件序列，从 1 开始严格单调连续递增。
   - 必须注意：连接级事件序号 `seq` 与 DSH 会话内部的消息持久化游标 `lastSeq` 互不相等、不可换算。`lastSeq` 是跨连接持久的会话逻辑时钟，而 `seq` 仅服务于本物理连接的传输完整性校验。
2. **四态追踪判定状态机**
   - `SeqTracker` 结构体在连接打开时初始化，期待下一个序号 `expectedNext = 1`。
   - 每收到一帧，通过 `observe(seq: Int) -> Verdict` 进行判定：
     - `.opened`：当前为首帧且 `seq == 1`，判定初始连接建立成功。
     - `.contiguous`：`seq == expectedNext`，数据流严格连续，计数递增。
     - `.gap(expected, received)`：`seq > expectedNext`，明确检测到底层漏帧或存在中间丢包，触发客户端完整状态重同步（如名册或快照拉取）。
     - `.duplicate(received)`：`seq < expectedNext`，检测到重复消费或过期帧，立即丢弃。

### 2.3 重连退避与链路状态机 (ReconnectPolicy.swift)

针对 iOS 操作系统在锁屏或退至后台后回收 TCP 链路的特性，设计了纯函数化的退避计算体系：

```swift
// 参数基线配置
baseDelay: Duration = .milliseconds(500)
maximumDelay: Duration = .seconds(15)
multiplier: Double = 2.0
jitterFraction: Double = 0.2
maximumAttempts: Int = 8
```

1. **确定性曲线与随机抖动解耦**
   - 无抖动延迟：`delay = min(baseDelay * pow(2, attempt - 1), maximumDelay)`。
   - 抖动注入：通过 `jittered(_:randomFraction:)` 引入 `0 ~ 20%` 的缩减因子，防止多客户端在网络恢复时发生惊群效应冲击宿主。
2. **链路状态迁移图**

```text
[ IDLE ] ---> [ CONNECTING ] ---> [ CONNECTED ]
                    |                   |
                    | (Failure)         | (Socket Reclaimed / Heartbeat Timeout)
                    v                   v
            [ RECONNECTING ] <----------+
                    |
                    | (Attempts > 8)
                    v
             [ LINK_FAILED ] (Escalate to User Manual Retry)
```

### 2.4 请求关联与长连接看门狗 (BridgeClient.swift)

`BridgeClient` 以 Swift Actor 实现，封装 `URLSessionWebSocketTask`：

1. **请求响应表关联**
   - 内部维护自增请求 `nextRequestID` 与字典 `inFlight: [Int: CheckedContinuation<JSONValue, Error>]`。
   - 任意出站请求携带唯一 `id`，在挂起后等待匹配该 `id` 的响应帧；网络中断时，所有挂起请求以链路断开错误一次性排空释放。
2. **双重看门狗设计**
   - **空闲心跳检测 (Idle Watchdog)**：每 2 秒唤醒一次。若连续 8 秒无下行数据，客户端主动发送 `ping` 帧探测；若连续 20 秒无任何下行帧，看门狗判定套接字已死，主动掐断并进入重连。
   - **前台极速唤醒探针 (Foreground Probe)**：当应用从锁屏或后台切回前台时，iOS 系统的套接字可能早已失效但未触发操作系统级 EOF 错误。客户端在前台化瞬间立即向套接字派发专用探针帧，并启动 3 秒看门狗。若 3 秒内收不到任何回执，不等待常规的 20 秒空闲窗口，立刻原地重置套接字并建连。

### 2.5 帧压缩架构 (Protocol v1 §20)

在承载完整代码高亮、长上下文推理链和任务看板完整快照时，JSON 文本体积庞大。协议 v1 在应用层引入裸 DEFLATE 压缩能力（能力名 `frame.deflate.v1`）：

1. **规约与规范**
   - 必须为 **RFC 1951 裸 DEFLATE** 流，严禁附带 zlib 的 2 字节头部（0x78 开头）及尾部 4 字节 Adler-32 校验和。
   - 必须通过 WebSocket 的 **Binary Frame** 二进制帧承载，区分于常规 JSON 的 Text Frame。
2. **跨平台原生实现同构性**
   - 宿主端采用 Node.js `zlib.deflateRawSync` 产出。
   - 客户端采用 Apple Foundation 框架的 `NSData.CompressionAlgorithm.zlib`。经底层行为勘测，尽管其名称包含 zlib，但其实际在内存中解压和压缩的正是 RFC 1951 裸 DEFLATE 格式，两者零适配完全对称。
3. **双向协商**
   - 客户端在 `hello.cap` 中宣告 `frame.deflate.v1`。
   - 服务端仅在单帧原始 JSON 文本超过 1024 字节且客户端支持时启用压缩，兼顾解压算力开销与带宽节省。

---

## 3. 安全体系与端到端加密架构

Whale 的安全基石是「即便公网传输中转、即便中心化数据库泄露，攻击者也绝对无法获取用户会话与远程控制权限」。

### 3.1 硬件级设备身份密钥 (DeviceIdentity.swift)

1. **Secure Enclave P-256 硬件私钥**
   - 物理真机环境下，采用 `DeviceSignerKind.secureEnclave`。
   - 密钥由 Apple 专有硬件安全隔区 (Secure Enclave) 生成并持久锁定，私钥不可导出、不跨设备、不进入操作系统内存主干。
   - 模拟器环境下自动安全降级至 CryptoKit 软件级 P-256 (`software`)，保证无缝自动化测试与构建。
2. **公钥指纹与编码规范**
   - 客户端以 X.509 SubjectPublicKeyInfo (SPKI) DER 二进制导出公钥，计算 SHA-256 哈希作为设备全局唯一指纹 (`fingerprint`)。
   - 设备配对签名采用纯 **ES256 (ECDSA P-256 with SHA-256)**，签名输出严格保持为原始 64 字节拼接串 (`r || s`)，严禁包裹 ASN.1/DER 格式，与现代 WebCrypto 标准严格一致。

### 3.2 数据保护安全存储 (SecretStore.swift)

所有本地持有的凭据（宿主长效 Device Token、用户 Session Bearer 等）均通过底层 iOS Keychain Services 持久化：

1. **访问控制档位**
   - 统一声明 `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`。
2. **安全与场景兼顾**
   - 设备重启后只要完成一次用户解锁，后台守护逻辑和 APNs 唤醒流程即可在锁屏状态下受控读取凭据。
   - 显式声明 `ThisDeviceOnly`，物理阻止密钥随 iCloud 备份、iTunes 镜像备份同步到攻击者的新设备上。

### 3.3 端到端加密 Cloud Pairing Vault (PairingVault.swift)

为解决跨设备配对繁琐的问题，系统设计了端到端加密的配对保险库 (Cloud Pairing Vault)：

```text
+-----------------------------------------------------------------------------------------------+
|                                    iOS Client A (Paired)                                      |
|                                                                                               |
|  Pairing Plaintext:                                                                           |
|  { origin, deviceToken, deviceId, savedAt }                                                   |
|                         |                                                                     |
|                         v   [ AES-GCM-256 Seal ]                                              |
|  iCloud Keychain Key: ------+---> Nonce (12B) + Ciphertext + Tag (16B)                         |
|  (32-Byte SymmetricKey)     |                                                                 |
|                             +---> Key ID (4-Byte Hex: first 4 bytes of Key)                   |
+-------------------------------------------------------|---------------------------------------+
                                                        |
                                                        v  POST /v1/pairing/vault
+-----------------------------------------------------------------------------------------------+
|                            Go Account Service (Zero-Knowledge)                                |
|                                                                                               |
|  pairing_vaults row:                                                                          |
|  user_id | ciphertext (base64) | nonce (base64) | key_id (hex) | updated_at                   |
|                                                                                               |
|  * The server has NO access to the iCloud Keychain key. It cannot decrypt the vault!         |
+-------------------------------------------------------|---------------------------------------+
                                                        |
                                                        v  GET /v1/pairing/vault
+-----------------------------------------------------------------------------------------------+
|                                    iOS Client B (New Phone)                                   |
|                                                                                               |
|  1. Fetch encrypted blob from Go server.                                                      |
|  2. Read 32-Byte SymmetricKey from synced iCloud Keychain.                                    |
|  3. Validate Key ID == key.prefix(4).                                                         |
|  4. AES-GCM-256 Open: Authenticate Tag & Decrypt Plaintext.                                   |
|  5. Write deviceToken to local SecretStore. Paired instantly!                                 |
+-----------------------------------------------------------------------------------------------+
```

1. **密钥生成与 iCloud Keychain 同步**
   - 本地由 `SymmetricKey(size: .bits256)` 生成 32 字节高强度密钥。
   - 密钥存储于 Keychain 时显式声明 `kSecAttrSynchronizable = true`，仅通过 Apple 加密通道在用户本人的受信任设备间私密同步，服务端完全不可见。
2. **零知识存储机制**
   - 客户端打包明文：`{"origin": "...", "deviceToken": "...", "deviceId": "...", "savedAt": 1729...}`。
   - 采用 AES-GCM 封装，每次产生全新 12 字节随机 Nonce，将密文及 16 字节认证标签拼接后上传。
   - 服务端仅存储密文、Nonce 和 4 字节 Key ID 索引。若数据库遭到黑客全量拖库，攻击者得到的仅是不可解密的随机噪点，真正实现了零知识隐私保障。

### 3.4 短期 ES256 JWT 断言令牌与 Team Hub 凭证委托

Whale 需要在没有邮箱密码的前提下无缝访问 Team Hub 协作服务。系统设计了基于非对称公私钥对的短期断言机制：

1. **断言获取**：客户端向账号服务调用 `POST /v1/auth/assertion`。账号服务验证客户端 Bearer 成功后，使用内置的 P-256 私钥快速签发一份紧凑 JWS。
2. **安全参数**：
   - 签名算法：ES256。
   - 有效期：`exp = now + 300` (严格限定 5 分钟，过期拒绝，不可复用)。
   - 受众限制：`aud = "dsh-team-hub"`，严格限定使用范围，防范横向重放攻击。
   - 主体标识：`sub = "<user_id>"`。
3. **公钥公布与无状态验签**：账号服务通过公开的 `/.well-known/jwks.json` 与 `/v1/keys` 暴露 JWKS 公钥。Team Hub 收到断言后，无须反查账号服务数据库，直接基于内存缓存的公钥对签名进行非对称密码学核验，迅速签发协作凭证。

---

## 4. Go 账号与中继服务端架构

Go 账号与中继服务部署于独立 VPS (`account.chatwithai.icu`)，负责用户生命周期管理、订阅结算与集中推送中继。

### 4.1 服务架构基线与设计原则

- **纯 Go 极简设计**：采用 Go 标准库 `net/http`，无庞大重量级框架；利用纯 Go 实现的 SQLite 驱动，编译为单一静态无依赖二进制文件。
- **高韧性嵌入式持久化**：采用 SQLite 数据库并开启 WAL (Write-Ahead Logging) 模式，单机兼具毫秒级极高并发读写性能与极简灾备能力。
- **配置与安全边界**：全部敏感密钥（Apple 客户端密钥、APNs 鉴权私钥、Assertion 签名私钥）均由环境变量注入，代码库只保留骨架和公开验证逻辑。

### 4.2 数据库 Schema 与自动迁移机制 (schema_migrations)

服务启动时按序号自动扫描并执行 `Server/migrations/` 下的 SQL 迁移文件，保证环境一致性：

1. **`0001_account_schema.sql`**：定义核心表 `users` (用户基表), `sessions` (活跃会话与哈希索引), `entitlements` (权益级别), `pairing_vaults` (配对保险库)。
2. **`0002_rate_limits.sql`**：滑动窗口限流表。
3. **`0003_push.sql`**：
   - `push_devices`：以 `(user_id, fingerprint)` 为主键，记录各手机的 APNs Token、环境、Live Activity 登记项与 `relayToken` 生命周期。
   - `push_marks`：时间戳滑动窗口，为通知去重和频率限制提供持久化标记。
4. **`0004_identities.sql`**：构建统一多身份联合体系，引入 `identities` 表（主键为 `provider, subject`），将主账号 ID 与具体的 Apple Sub 或 GitHub User ID 解耦，支持无缝绑定双登录源。
5. **`0005_licenses.sql`**：自建 Pro 实例授权物化表，记录根据订阅签发的离线/在线实例 JWS 许可证。

### 4.3 认证与登录体系

1. **Sign in with Apple (JWKS 严格验签)**
   - 客户端提交 `identityToken` 与原始 `nonce` 字符串。
   - 服务端拉取 `https://appleid.apple.com/auth/keys`（内存缓存 1 小时，过期重拉）。
   - 验证签名 (RS256)、校验发行者 (`iss = "https://appleid.apple.com"`)、校验受众标识 (`aud = "dev.dsh.Whale"`)、校验时钟超前及过期时间、比对 `SHA256(nonce)`。
   - 解析不可变 `sub`，在 `identities` 表中完成用户绑定或自动注册。
2. **GitHub OAuth 登录**
   - 遵循 RFC 7636 PKCE 协议规范与标准 Code 交换流程，拉取 GitHub API 用户主体信息并入库 `identities`。

### 4.4 StoreKit 2 与 App Store Server API 防伪校验

订阅级别分为 **Free / Plus ($2.99/mo) / Pro ($9.99/mo)**。权益归属完全由服务端集中判定：

1. **客户端收据即时校验 (`/v1/subscription/apple/verify`)**
   - 接收客户端提交的 StoreKit 2 Transaction JWS。
2. **App Store Server Notifications V2 Webhook (`/v1/subscription/apple/notify`)**
   - **证书链防伪判定**：Apple 发送的通知载荷为标准 JWS。服务端提取其头部 `x5c` 数组中的证书链。
   - **信任锚核验**：调用 `decodeCertificateChain`，使用 `appstore_roots.go` 中硬编码固化的 Apple Root CA 根证书构建证书池，自底向上逐级验签，并核验叶子证书的主题替代名 (SAN) 与 OID 扩展，彻底封死伪造通知伪造会员的漏洞。
   - **状态机流转**：实时响应 `SUBSCRIBED`, `DID_RENEW`, `DID_FAIL_TO_RENEW`, `EXPIRED`, `REVOKE` 等事件，原子更新 `entitlements` 表。

### 4.5 APNs 推送代发代理 (Push Relay)

由于大量用户的 DSH 宿主运行在内网家用电脑，无固定 IP、无 Apple 开发者账号推送证书，无法自行接入 APNs。系统建立集中推送代发体系：

1. **中继鉴权与配额控制**
   - 手机注册后获得账号服务签发的 `relayToken`，宿主请求代发必须出示该 Token。
   - `push_marks` 针对特定会话和设备实施滑动窗口限流：普通通知至少间隔 10 秒，实况活动至少间隔 5 秒，相同通知内容直接在内存与数据库双重哈希去重。
2. **原生 HTTP/2 投递**
   - 服务端常驻基于 Apple .p8 证书的 HTTP/2 客户端，直连 `api.push.apple.com:443`。
   - 针对不同通知类型精准配置 APNs 标头（如 `apns-push-type: alert` 或 `apns-push-type: liveactivity`，以及匹配的 Topic 后缀）。
3. **推送元数据白名单与代发载荷重建**
   - 中继请求只白名单提取字符串 `hostTag`（≤128 UTF-8 字节）、`approvalId`（≤200 字节）、`questionKey`（≤512 字节）与 `category`（≤48 字节，读顶层 `category` 或字符串 `aps.category`）；非字符串、空串、超长或含控制字符的字段逐个丢弃，未知字段不透传也不使整次推送失败。
   - APNs 顶层只输出上述非空三个标识字段，`aps.category` 仅取审批固定分类或合法/由 `questionKey` 派生的提问 FNV-1a 分类；FCM `data` 同步携带非空字符串 `hostTag`/`approvalId`/`questionKey`/`category`。桥直连 APNs/FCM 与桥中继请求、Go 白名单代码均已交付；线上服务部署版本与真机 APNs/FCM 端到端投递尚未在本轮实测。

---

## 5. 界面架构与受控微前端系统

Whale 前端基于 SwiftUI 构建，设计语言全面拥抱现代化控制层体系，并提供自包含的微前端执行容器。

### 5.1 Liquid Glass 控制层设计系统

基于规范 `docs/ui-liquid-glass.md` 与实践演进，Whale 统一采用现代化单代码路径架构：

1. **「控制层覆玻璃，内容层留实底」的核心法则**
   - **控制层 (Control Surfaces)**：顶部状态胶囊 (`DSStatusDot`)、导航栏、底栏、输入条 (`Composer`)、操作菜单与 Sheet 表面全面使用 Liquid Glass 材质。
   - **内容层 (Content Surfaces)**：会话行列表与聊天 Transcript 区域保持纯色实底。在包含 850 个以上长会话或数千条历史消息的高吞吐场景下，实底渲染彻底规避了全屏逐行高斯模糊引发的 GPU 过载，确保在 120Hz ProMotion 屏幕上丝滑流畅无掉帧。
2. **视觉基线与几何规范**
   - 品牌调色板采用 DeepSeek 品牌蓝 (`#6FA5E0`) 与极简纯白。
   - **全局内容边距统一**：左右内边距强制收敛为 `DS.Metric.contentInset = 16`，所有视图以此为绝对对齐基准。
   - **组件几何稳定**：状态徽章与连接指示器采用固定槽位布局，绝不因加载中、重连中等瞬态变化导致前后元素产生视觉挤压或抖动。

### 5.2 受控微前端交互卡片 (ui.v1 / ui.present)

依据协议 v1 §35 规范，宿主智能体可在对话流中下发任意复杂的富交互 HTML 页面：

1. **自包含文档与体积上限**
   - 宿主通过 `ui.present` 下发单一完整的 HTML 文档（必须以 `<!doctype html>` 开头），帧体积严格限制在 256 KiB 以内。
2. **严格隔离的 WebKit 沙箱**
   - 宿主页面在受控的 `WKWebView` 中渲染。
   - **禁止外链跳转**：拦截并封禁所有页面顶层重定向与跨文档跳转。
   - **禁止弹窗**：禁用 `window.open` 及 `target="_blank"`。
   - **协议封锁**：外部子资源仅允许加载 `https:` 与内联 `data:`，严禁加载本地 `file:`、不安全的 `http:` 以及外部 `ws:`。
3. **一次性交互结算模型 (One-Shot Settle)**
   - 页面与原生通过 WebKit 管道通信：移动端调用 `webkit.messageHandlers.dshui.postMessage({type, payload})`。
   - 页面提交首个有效动作后，宿主和客户端立即将卡片状态由 `open` 推进为 `settled`，交互通道瞬间关闭。卡片冻结为历史记录视图，杜绝重复提交。

### 5.3 视口感知 LRU 实例池 (UISurfacePool.swift)

为了防止长会话中成百上千个历史微前端卡片导致 Web 渲染进程挤爆系统内存，设计了专用的视口感知实例池：

1. **容量与淘汰机制**
   - 默认实例池容量上限为 3 (`defaultCapacity = 3`)。
   - 严格绑定屏幕视口生命周期：卡片进入屏幕时通过 `acquire` 实例化，移出视口时标记并按 LRU 顺序回收释放。
2. **绝不回收可见卡片原则**
   - 即使折叠屏展开等超大视口同时显示 4 个卡片，只要处于屏幕可见状态，实例池坚决不予驱逐，确保用户视觉绝不出现白屏突变。
3. **页面签名与高度双缓存**
   - 实例以 `html.hashValue` 与 Key 联合作为签名。相同卡片滑出屏幕再滑回时，直接复用既有 Web 进程，不重新触发 DOM 挂载。
   - 跨行持久化记录上次测量的内容真实高度 (`height`)，避免卡片复现时因为异步加载高度变化引发列表突跳。

### 5.4 ActivityKit 实况活动与灵动岛架构 (SessionActivity.swift)

1. **状态驱动的纯函数设计**
   - `SessionActivityAttributes`：不可变结构体，仅包含会话 ID、会话展示名称、工作目录缩略名与开始时间。
   - `SessionActivityState`：动态可变数据，仅包含会话所处阶段（如 running/idle）、单行简要状态、当前提问标题、至多两个选项标签与并行运行数。
2. **架构级隐私保障 (Privacy by Construction)**
   - 锁屏卡片任何人拿起手机皆可目睹。因此在类型系统层面，模型严格杜绝声明任何用于装载用户输入原文、大模型回复正文、工具原始输出或提问详情的字段。锁屏与灵动岛只能展示脱敏后的阶段性骨架，杜绝隐私泄漏。
3. **灵动岛全场景自适应渲染**
   - **紧凑 Leading 态**：呈现 Whale 品牌水滴标识与运行微动画。
   - **紧凑 Trailing 态**：呈现运行计时器或状态小点。
   - **展开完整态**：左右两侧展示会话名称与耗时，下半区展示当前智能体正在执行的具体动作或待审批决策选项。

---

## 6. 架构演进与 Tailscale 测量仪历史溯源

本节详细阐述 Whale 为什么选择不链接任何 Tailscale 运行时、只承载纯 WebSocket 协议的架构决策成因。

### 6.1 历史溯源与进程内 Tailnet 的设想

在项目立项初期，团队探索过一种极致体验：让 iOS 客户端在进程内直接运行 Tailscale 节点，使手机无需依赖系统级 VPN 配置文件、无需额外安装官方 Tailscale App，即可直接访问局域网 Mac 宿主。

为此，工程尝试引入官方嵌入式库方案（通过 `libtailscale-spm` 引入编译好的 `CTailscale.xcframework`，封装了 Go 编写的 `libtailscale` / `tsnet` 运行时）。

### 6.2 致命阻碍：iOS 锁屏 Socket 假死与状态脱钩

在推进过程中，上游社区的一系列悬而未决的核心 Issue 暴露了严重的平台矛盾（如 tailscale/tailscale#21353, #20060, #19504）：
- **iOS 系统的激进资源回收机制**：当 iPhone 锁屏进入息屏状态约 30 秒后，iOS 内核会强行挂起后台应用并回收所有打开的非系统级 TCP/UDP 套接字。
- **状态脱钩难题**：当用户重新点亮屏幕并解锁进入 App 时，嵌入的 Go 语言用户态网络栈无法感知底层物理链路已被操作系统强制掐断。其控制面接口依然自信地汇报 `Running` 状态，但数据面实际上已经彻底坏死，所有向远端发送的 TCP 包全部陷入无尽黑洞，永不自愈。

### 6.3 专门的测量仪器：TailscaleMeasure.xcodeproj 与 MeasureKit

为了用可复核的数据验证这一现象，项目曾在仓库根目录维护一个测量仪工程。它已于 `79d9334` 退役删除，这里只保留结论：
- **工程划分**：`TailscaleMeasure.xcodeproj`，探测引擎为 `MeasureKit`。
- **绝对判据原则**：**必须以真实的 TCP Dial 成功为唯一可用判据，绝不信任控制面状态。**
- **严密测试协议**：遵循 `docs/measurement-protocol.md`，在真实的 iPhone 17 物理设备上进行周期性 3 秒一轮的双子探测。

**实测得出的客观事实**：
1. **连接确实坏死**：真机锁屏 30 秒后再回前台，数据面 TCP 连接成功率为 0%，数据面与控制面完全脱钩。
2. **恢复阶梯代价惨重**：要让坏死的嵌入式网络栈重新可用，必须在进程内完整销毁并重建 Go 节点，整个恢复周期长达 15 到 45 秒，甚至因底层路由监控锁死导致 UI 线程严重卡顿。
3. **体积严重膨胀**：仅仅为了引入 `CTailscale.xcframework`，App 二进制包体积就直接从 2 MB 级激增至 **23 MB**，其中大部分是冗余的 Go 运行时与网络协议栈。

### 6.4 架构决断与轻量纯 WebSocket 路线确立

基于测量仪的扎实验收数据，团队作出了决定性的架构抉择：

1. **Whale 坚决不链接任何 Tailscale 或复杂传输运行时**
   - Whale 客户端只依赖 Apple 原生系统网络栈 `URLSessionWebSocketTask`，不引入任何第三方网络二进制包。
2. **架构收益**
   - **极致精巧的二进制**：Whale.app 最终产物体积仅为 **2.2 MB**（相对于测量仪的 23 MB 缩减了超过 90%）。
   - **系统级生命周期对齐**：原生套接字完全遵循 iOS 操作系统的生命周期调度，配合 `BridgeClient` 的前台 500ms 唤醒探针与指数退避机制，网络恢复在半秒内即可完成。
   - **网络层与应用层彻底解耦**：若用户需要跨公网访问宿主，推荐在操作系统层面开启系统级 VPN、使用官方 Tailscale 独立 App 的 Network Extension 隧道，或通过带有 SSL 的标准反向代理（如 Nginx/Cloudflare Tunnel）暴露安全 WebSocket 端口。应用层回归纯粹的协议交互本职。

---

## 7. 文档索引与权威基线

下表汇总核心规范、契约、关键源文件与实测证据。完整清单见[文档总目录](README.md)。

### 7.1 核心规范与契约索引

| 规范文档 | 核心定位与章节内容 |
|---|---|
| `docs/protocol-v1.md` | **协议 v1 唯一权威规格**。覆盖信封定义 (§1)、方法集 (§2)、事件主题 (§3)、鉴权与配对 (§4)、断流恢复 (§5)、名册扩展 (§9, §16)、输入框对等 (§10)、提问与审批 (§11, §24)、看板扩展 (§12)、子代理线程 (§13, §22)、后台任务 (§14)、增量应答 (§15)、Agent 通道 (§17)、深历史分页 (§18)、审批重放 (§19)、帧压缩 (§20)、会话 Fork (§21)、命令通道 (§23)、会话管理 (§25)、小队通道 (§27)、推送通道与实况卡 (§28-§30, §36)、Android 推送 (§40)、用量卡片与趋势 (§31, §33)、离线代认领 (§32)、可交互微前端回复 (§35)、移动运维台/双向终端/推送偏好 (§42)、子代理寻址与重连一致性 (§43)、看板模型目录与失败语义 (§44)。 |
| `docs/contract-dsh-api.md` | **DSH 宿主底层 HTTP / 事件流契约勘察**。基于 `@deepseek-ai/dsh@0.2.0-rc.2` 逆向与接口分析，梳理 `POST /api/<endpoint>` RPC 与 `ws://<host>/api/remote.mux` 内部通道。 |
| `docs/account-and-subscription.md` | **账号与订阅体系权威规范**。约定登录墙机制、API 路由、SQLite 表结构、StoreKit 2 产品档位 (Free/Plus/Pro)、配对加密 Vault 格式及 Webhook 签名证书校验机制。 |
| `docs/measurement-protocol.md` | **锁屏后 Tailnet 数据面恢复实测协议**。定义人侧实测步骤、TCP Dial 判定标准与恢复阶梯衡量机制。 |
| `docs/ui-liquid-glass.md` | **UI/UX 与 Liquid Glass 控制层设计契约**。定义单代码路径、控制层玻璃规范、DeepSeek 品牌色板与 16pt 统一内容轨道。 |

### 7.2 关键实现代码路径与架构组件映射

| 架构分层 | 模块 / 源码路径 | 核心符号 / 职责说明 |
|---|---|---|
| **协议内核** | `ios/Sources/RemoteKit/Envelope.swift` | `Envelope`, `ServerFrame`, 10 MiB 上限守卫, 裸 DEFLATE 编解码 |
| **协议内核** | `ios/Sources/RemoteKit/SeqTracker.swift` | `SeqTracker`, `Verdict`, 连接级序号连续性与漏帧判定 |
| **协议内核** | `ios/Sources/RemoteKit/ReconnectPolicy.swift` | `ReconnectPolicy`, 纯函数指数退避曲线与抖动注入 |
| **协议内核** | `ios/Sources/RemoteKit/BridgeClient.swift` | `BridgeClient`, URLSessionWebSocketTask 封装, 请求表关联, 心跳与前台看门狗 |
| **协议内核** | `ios/Sources/RemoteKit/ProtocolV1.swift` | 协议常量集、方法名、事件名与能力名称枚举定义 |
| **安全加密** | `ios/Sources/RemoteKit/DeviceIdentity.swift` | `DeviceSigner`, Secure Enclave P-256 与 CryptoKit 软件回退实现 |
| **安全加密** | `ios/Sources/RemoteKit/SecretStore.swift` | `SecretStore`, 基于 Data Protection Keychain 的本地安全凭据存取 |
| **安全加密** | `ios/Sources/RemoteKit/Pairing/PairingVault.swift` | `PairingVault`, `VaultCipher`, AES-GCM 端到端加密与零知识存储封包 |
| **服务端** | `Server/go/cmd/accountservice/main.go` | 纯 Go 账号服务主入口, 路由挂载与生命周期管理 |
| **服务端** | `Server/go/internal/api/assertion.go` | `POST /v1/auth/assertion` 短期 ES256 JWT 签发与 `/.well-known/jwks.json` |
| **服务端** | `Server/go/internal/api/jwtverify.go` | Apple ID 登录 JWKS 公钥缓存与 RS256 签名校验器 |
| **服务端** | `Server/go/internal/api/appstoreverify.go` | StoreKit 2 交易与 App Store 通知证书链校验 (`x5c` 到内置根证书) |
| **服务端** | `Server/go/internal/api/push.go` | APNs HTTP/2 推送中继代理、滑动窗口去重与限流实现 |
| **微前端** | `ios/Sources/RemoteKit/UISurfaces.swift` | `UISurface`, 可交互卡片状态模型与元数据协议表示 |
| **微前端** | `ios/App/UISurfacePool.swift` | `UISurfacePool`, `WKWebView` 视口感知 LRU 实例池与进程复用管理 |
| **实况活动** | `ios/Sources/RemoteKit/SessionActivity.swift` | `SessionActivity`, ActivityKit 实况活动与灵动岛数据模型及纯函数 Reducer |

### 7.3 关键验收证据与实测基线归档

1. **端到端协议与闭环证据**：
   - `docs/evidence/2026-10-16-parent-acceptance-ios.log`：iOS 客户端与真实 DSH 宿主首轮端到端验收日志，证明 850 个真实会话稳定拉取。
   - `docs/evidence/2026-10-16-relay-closed-loop.log`：中继全链路闭环流转测试报告。
2. **任务看板与推送证据**：
   - `docs/evidence/2026-10-17-board-v1-acceptance.md`：看板双向同步及状态流转测试验收文档。
   - `docs/evidence/2026-10-17/2026-10-17-board-v1-live-push.png`：任务看板实时推送验证截图。
3. **网络故障与自愈证据**：
   - `docs/evidence/2026-10-18-failure-outlives-its-socket.log`：套接字坏死与自动重连自愈日志。
   - `docs/evidence/2026-10-19-frame-compression-ab.md`：应用层裸 DEFLATE 压缩前后网络耗时与流量 A/B 对比证据。
4. **锁屏与网络测量归档**：
   - `docs/evidence/raw/20261019T125158Z-measure-device.log`：真机 iPhone 17 上运行 MeasureKit 探测锁屏 TCP 假死的完整原始数据记录。
---

## 8. 移动运维台、双向终端与多宿主连接架构（2026-12-28 追加）

本节记录协议 v1 §42–§44 对应的客户端与桥接结构取舍。原则是**宿主是唯一事实源、一条控制 WebSocket 承载全部运维域、桥只做翻译与有界转发**。取舍详情见 [三项缺陷根因记录](../.agents/notes/implemented/bug-fix/2026-12-28-subagent-reconnect-and-board-model-fixes.md)、[终审一致性与推送透传修复记录](../.agents/notes/implemented/bug-fix/2026-12-29-final-review-cross-platform-consistency-fixes.md)、[iOS 运维台与中文表记录](../.agents/notes/implemented/feature/2026-12-28-ios-ops-console-composer-and-i18n.md) 与 [Android 多宿主架构记录](../.agents/notes/implemented/architecture/2026-12-28-android-multihost-pool-aid-push-and-readiness.md)。

### 8.1 桥接层：真实 Remote 端点与 `gateway.stream`，不自建执行面

- `dsh-web/packages/dsh-remote-bridge` 在 `MINOR=23` 内公告 16 个新能力名（15 个方法门控能力管 38 个方法，另加 `push.fcm.v1`）。`METHOD_CAPABILITY` 检查早于 `unpaired` 检查：客户端未声明能力回 `unknown-method` 且不读宿主状态；已声明未配对回 `unpaired`。
- 非终端运维集中在 `OpsService`（`src/core/ops.ts`）：参数按 `wire.ts` 的 `WIRE_TABLE` 精确映射到宿主 `job/follow`、`job/kill`、`schedule/*`、`session/state`、`session/updateQueue`、`session/resumeQueue`、`session/searchStream`、`fileReferences/list`、`fileUploads/upload` 与 `workspaceFiles/*`。桥不复制宿主看板/调度/文件权限语义：文件路径边界、调度输入 schema、CAS 与权限确认都归宿主裁决，宿主业务错误码原样透传。
- 写操作除普通 `session/prompt`（宿主 `requestId` 持久去重 + 桥 `#receipts`）外全部单次调用、绝不盲重试。`jobs.output` 从长挂起的 `job/follow` 流按字节偏移与 250 ms 静默窗口主动截断并返回精确 `next`，避免客户端等到流自然结束才拿到数据。`schedule.changed` 只向声明 `schedule.v1` 的连接广播 100 ms 合并后的提示。
- 双向终端（`src/core/terminal.ts`）不引入 `node-pty`、不自行 fork shell，而是对 `terminalController` 的 `terminal/attach` 调 `gateway.stream`，传 256 KiB 有界 `uplink` 队列与 `uplinkWindow`（`maxBytes:262144, frameOverheadBytes:64`）。桥按附件从 1 分配宿主连续输入 sequence 并支持单调客户端 `sequence` 去重和 `ack.clientSequence` 回显；校验与入队全同步，避免并发 `handleText` 乱序。
- 终端作用域隔离是硬约束：`terminal.frame` 只经 owning connection 的 `#emit` 发给持有附件的那条 socket，绝不 `broadcast`。`detach`、断线与重 attach 只 abort 附件流、丢弃未读输入，绝不调 `terminal/close`；只有 `close` 杀进程。重连屏幕恢复完全靠宿主新 `snapshot`，客户端与桥都不重放历史输入。输入、屏幕与输出正文不写日志。

### 8.2 客户端运维 Store 与信号隔离

- **iOS**：运维方法经 `OpsTransport`（`DiagnosticsOps.swift` / 各 Ops 模型）复用 `BridgeClient` 单链路；Job、Schedule、FileBrowser、TerminalOps、ScheduleOps 与诊断模型独立于 `SessionStore` 状态机。`BridgeClient.signals()` 支持多订阅者广播，终端帧、审批与 `session.delta` 各自有界消费；`SessionToolbarSheets.swift` 按会话能力裁剪入口，Settings 提供宿主级运维/诊断/设备页。
- **Android**：`ops/` 包通过 `OpsTransport`（`BridgeClientOpsTransport`）复用主 `BridgeClient.requestElement`（兼容数组/字符串返回值）与能力/信号流。每个 Store 自带 `OpsAvailability` 降级状态；`BridgeClient` 的 `READ_ONLY_METHODS` 补齐只读运维方法，写方法仍受主 writer lease 门控。`SignalPriorityBus` 给每个订阅者独立有界队列，终端帧洪峰只让本订阅者产生 Gap 而不会挤掉审批事件。正文敏感类方法与主题帧在 `EventLog` 整体抑制正文，终端/文件正文不进 Room。
- **两端看板修正**：`BoardOptions` 优先解析顶层非空 `catalog` 再回退 `verification.catalog`，`nil/null` 目录不按空白名单处理；模型选择 patch 省略 `reasoningEffort`。iOS 用 FIFO `writeQueue` 串行 `board.apply`，Android 用实例同一性回滚 + `refreshMutex` 串行 `catchUp` 并保留 apply 应答缺失的 token。

### 8.3 多宿主连接拓扑（iOS 与 Android 有意不同）

桥在 `pairedClients` 降为 0 时立即 `abandonAll()` 撤回未结算审批认领，因此两端都必须避免「为拉一次列表或点一次按钮临时开短连接再关掉」：

| 维度 | iOS（`HostAggregationStore` / `AppModel.move`） | Android（`HostRuntimeRegistry` / `HostAggregationStore` / `AndroidServices.selectHost`） |
|---|---|---|
| 活跃宿主 | 唯一主 `SessionStore`；池绝不持有活跃宿主 | 唯一主 `BridgeClient`/`SessionStore`；池排除 `ledger.activeId` |
| 非活跃宿主 | 每宿主至多一条持久轻量 `BridgeClient`（池），读 `OpsTransport` | 每宿主至多一条池 `HostPoolLink`，用该宿主专属 origin/token/credential/candidate provider |
| 自动刷新节流 | 最小 20 s；事件提示 1.5 s 防抖且 ≥10 s 间隔 | 退后台只暂停自动刷新定时器，尽力保留副 socket，不承诺后台保活 |
| 切机方式 | 先拨通旧活跃池连接（≤6 s）→ 目标池 live socket **直接移交**新主 Store（`adoptExternalLink`）→ 停旧主连接 | 先 `beforeActiveHostSwitch` **退役目标副连接** → `rebuildHostStores` 断旧主并新建目标主连接 → `afterActiveHostSwitch` 对齐池 |
| 审批撤回窗口 | 目标宿主无断开窗口；旧宿主靠预拨池连接覆盖，交接瞬间旧宿主有短暂双 socket 重叠 | **目标与旧活跃宿主均有 `pairedClients=0` 窗口**：新主 socket 未 `paired` 前目标桥可撤回未结算审批，旧主断开至池补连前旧桥同理；拨号失败会拉长窗口。此风险未做真机/真实宿主实测 |

- 两端都用本地查询参数 `whale://session/<id>?aid=...&hostId=...`（或 `hostTag`）定位宿主与会话，桥冻结 `url` 不变；`HostLedger`/`WhaleHostTags` 存唯一 `hostTag` 映射，多义 tag 拒绝盲选。
- 非活跃宿主的 `push.register`/`push.prefs` 只走池里已 live 的连接（iOS/Android 均不为推送额外开 socket）。通知审批按钮对非活跃宿主也只复用已 live 连接并先 `approval.list` 对账，超时/断连记为结果不确定绝不重发。
- **推送元数据链路与外部依赖**：桥直连 APNs（顶层 `hostTag`/`approvalId`/`questionKey` + `aps.category`）、直连 FCM `data`（字符串 `hostTag`/`approvalId`/`questionKey`/`category`）与桥 `/v1/push/relay` 请求（顶层 `event`/`sessionId`/可选 `hostTag`/`approvalId`/`questionKey`/`category`）均已发送元数据；账号服务 `pushMetadataFromBody` 按长度/控制字符白名单清洗后重建 APNs/FCM 载荷。代码与测试断言已交付，未验证的是公网部署是否已升级与真实云端投递闭环。Android 无 `google-services.json` 时 FCM 如实标 `UNSUPPORTED`，只有前台 socket 与本地通知可用。

### 8.4 三项新增缺陷的跨层修复链路与剩余边界

1. **多子代理打开持续加载与端点误路由**：宿主 `validateAddress` 要求 `SessionAddress` 携带父 id，而桥旧血缘只从不含归档项的列表学习且 `#ensureSubscription` 不核对地址。桥在归档过滤前记录原始血缘、回退在线/冷会话头 `origin=="subagent"` 的 `lineageOf`、有界重试与祖先链授权，子代理 prompt 改走 `subagents/prompt`；子代理 `setModel`/`setEffort` 改走单次 `subagents/selectModelByUser`（`{request:{childSessionId, provider, model, reasoningEffort?}}`，RPC 成功后才保存 effort 偏好），冷子代理 interrupt 在 `session/agent-busy`/`session/not-found` 且血缘复核确认后回退 `subagents/interruptByUser`；客户端增加基线超时与非关键加载解耦。
2. **主代理重连后排布、增量落盘与 Outbox 状态错乱**：桥修复「基线前先漏实时增量」「回合未按 seq 排序去重且切片 seq 硬编码 0」；iOS 非空 `since` 合并结果先赋 `transcript = merged` 再更新游标与持久缓存。因 `accepted:true` 仅代表进 agent 收件箱而非已生成 `user/message`，客户端 Outbox 保持同一 `requestId`、按 `optimisticId` 认领、快照保留未回声挂起行，并在 `session.queue` 中**只按非空 `rpcId == requestId` 精确对账**（绝不按文本删除、不补发 `session.prompt`，缺 `rpcId` 原样保留），清理气泡与持久 Outbox 的悬挂投递标记，严格按会话 id 与水位守卫合并。Android 精确认领时只消费对应的一条文本 echo 期待，后续其他来源的同文消息仍追加为新气泡。
3. **看板模型目录缺失与模型/编辑写异常**：`dsh-task-board-remote` 补回 `verification.catalog` 并保留顶层 `catalog`；runner 显式钉模型被拒时抛 `ModelSelectionError("model-selection-failed")`、零 Prompt 落 `failed`+`errorCode`；patch 省略保留/空串或 null 清除语义与客户端乐观/串行写/token 修正见协议 §44。
4. **终审吊销确认与 Android 收尾预览**：两端 `devices.revoke` 只在 `revoked:true` 时确认成功，iOS 主设置页 `AppModel.revokeCurrentPhoneOnHost` 与设备页 `DevicesStore.revoke` 共用 RemoteKit `DeviceRevokeConfirmation.isConfirmed`（仅 `body.bool("revoked") == true`），确认前绝不调用 `forgetHost`，消除主设置页原先 `?? true` / `ok` 回退并无条件 `forgetHost` 的旁路；Android 自吊销确认后才清 Vault/HostLedger 并退出诊断页；`revoked:false`、缺 `revoked`（含仅 `ok:true`）、超时、断连不清理本地配对也不自动重试。Android `SubagentClosingPreview` 对齐 iOS 提取 closing message 正文再做纯文本化与 160 字截断，折叠不再只截模板头，展开仍渲染完整 Markdown。

### 8.5 验证基线与未证明项

- 本机 Windows 可执行并已跑通：`dsh-remote-bridge` `pnpm run typecheck` 与全量 Vitest（100 文件 / 1353 passed / 6 skipped）；Whale Android 在测试 JVM 环回 hosts 覆盖（`jdk.net.hosts.file` 将 `localhost` 与本机名映射到 `127.0.0.1`）下 `testDebugUnitTest` 75 套件 / 497 测试全过与 `assembleDebug`；Whale 结构/相对链接与发版脚本离线检查。lead 使用仓外便携 Go 1.23.12 实跑 `go vet ./...` 及 `go test ./internal/api/ ./internal/store/ ./cmd/... -count=1` 均通过（含 `TestPushMetadataWhitelist`、`TestFCMRelayMetadataWhitelist`）。`go test ./... -count=1` 仍有 `internal/relay` 两个既有 Windows 文件锁并发用例失败（`TestRendezvousSnapshotAtomicSaveLoadAndPermissions`、`TestRendezvousSnapshotConcurrentWrites`），与本次通知 API 修改无依赖关系，未宣称全量 Go 测试通过。
- 本机无 Swift/Xcode 工具链：iOS 新源码、测试文件与 `Localizable.strings` 新增词条**未经过 Swift 编译或真机运行**；iOS 真机 APNs 分类与按钮、Live Activity 联动未验证。
- 两端真机均未做本轮新功能验收：交互终端与真实 shell 控制权交还、跨宿主多连接切换与后台存活、真实 schedule 执行、公网账号服务新版本部署与经中继的真实 APNs/FCM 投递和 token 失效清理、iOS 真机通知按钮/队列对账/吊销确认，全部留待 macOS/真机与部署环境验证。
