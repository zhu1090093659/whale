# Whale 安全会话契约 `secure.session.v1`

状态：**跨端契约冻结（客户端与本仓测试源码、仓外桥源码均已接线；CI、跨仓互操作与真机验收状态分开声明，本文不宣称已端到端验收）**。详细分层与跨栈偏差见 [transport-implementation-status](./transport-implementation-status.md)。

本文定义 Whale 客户端与宿主在既有 WebSocket `/ios/v1` 连接上的安全会话 `secure.session.v1`：每条连接独立的临时 P-256 ECDH、双方已配对静态 P-256 密钥对 transcript 签名、HKDF-SHA256 密钥派生、AES-256-GCM 双向独立密钥与严格防重放，以及在加密会话上运行的加密 RPC `transport.rendezvous.v1`（下发 Rendezvous `readToken` 的唯一通道）。

本文与 [protocol-v1](./protocol-v1.md) 和 [transport-p2p-v1](./transport-p2p-v1.md) 配套阅读。Protocol v1 的 `proto = 1`、冻结路径 `/ios/v1`、五种信封类型 `req`/`res`/`ev`/`ping`/`pong`、`m`/`p` 方法参数形状、`seq` 每连接语义、`hello`/`pair.begin`/`pair.finish` 配对引导与设备名册 `devicePubKey` 模型全部保留。

规范用词：**必须 / 不得** 表示一致性硬约束，**应当** 表示无特殊理由不得偏离的推荐，**可以** 表示允许的可选行为。

---

## 1. 定位、保护范围与非宣称边界

### 1.1 明确不是 Noise，也不是 QUIC / TLS / VPN

- **不是 Noise 协议**：`secure.session.v1` 是 Whale 自定义的应用层“签名临时 ECDH（signed ephemeral ECDH）+ HKDF + AEAD 记录层”协议。它**没有**实现 Noise 协议框架（Noise Protocol Framework）的握手模式（如 `NN`/`NK`/`XX`/`IK`）、Noise 命名规则、Noise 消息 token 序列或 NoisePipe，也不提供 Noise 兼容互操作。任何 README、UI、提交说明或验收报告都**不得**把它称为“Noise 握手”“基于 Noise”或“Noise 兼容”。
- **不是 QUIC，也不是 TLS 1.3 或 WireGuard**：它跑在既有 RFC 6455 WebSocket 之上，不实现 QUIC 传输、不替代 `wss://` 的 TLS 证书链校验、不创建 IP/TUN 包隧道，也不引入任何 VPN / `NetworkExtension` / Tailscale 框架。只使用平台标准 P-256 椭圆曲线运算、HKDF-SHA256（RFC 5869）与 AES-256-GCM（NIST SP 800-38D）。

### 1.2 保护什么、不隐藏什么

- **保护对象**：从安全会话进入 `Active` 开始的全部 Protocol v1 业务与心跳信封（`req`/`res`/`ev`/`ping`/`pong`），提供机密性、完整性、双向对端静态身份绑定（宿主 = 已固定 `hostIdentity` 对应的 `hostPublicKey`；客户端 = 设备名册中该 `deviceId` 对应的 `devicePubKey`）、每条连接独立的临时 ECDH 前向保密，以及基于计数器与 AAD 的防重放/防篡改。
- **跨 Relay 保护**：当这条 WebSocket 本身是中继路径时，业务信封以密文穿过 Relay；中继只能看到 WebSocket 外层帧长度、到达时序、连接元数据与握手前的 `hello`，不能直接读取加密后的 `session.prompt` 或审批内容。
- **不隐藏外层元数据**：HTTP Upgrade 请求头（含 `Authorization: Bearer <deviceToken>`）、IP 地址、端口、外层帧大小与时序仍然可见。LAN 明文 `ws://` 叠加 `secure.session.v1` 后，**Upgrade 阶段的 Bearer 请求头与 `hello`/`pair` 控制帧仍是明文传输**；因此 WAN 直连仍强制 `wss://`（[transport-p2p-v1](./transport-p2p-v1.md) §3.2），本契约不替代 TLS 对传输头和首次握手的保护。

---

## 2. 密钥材料、编码与静态身份绑定

| 密钥/值 | 类型与编码 | 来源与信任锚 | 生命周期 |
|---|---|---|---|
| 宿主静态密钥 `(skHostStatic, PK_HostStatic)` | P-256（secp256r1）签名密钥对；公钥 X.509 `SubjectPublicKeyInfo` DER（`hostPublicKey` 无填充 base64url） | 即 [transport-p2p-v1](./transport-p2p-v1.md) §2.1 的宿主身份公钥：`hostIdentity = base64url_nopad(SHA-256(hostSPKIDER))`（43 字符）。客户端用配对二维码/已验证配对记录/已配对 Relay TOFU 固定的 `hostPublicKey` 或 `hostIdentity` 校验 | 宿主长期持有；私钥只在宿主受保护存储，绝不发送给客户端或 Rendezvous |
| 客户端静态密钥 `(skClientStatic, PK_ClientStatic)` | P-256 签名密钥对；公钥 X.509 SPKI DER，即 Protocol v1 §4 `pair.finish` 的 **`devicePubKey`**（无填充 base64url 编码在 JSON 里） | 首次配对时已由客户端用 `pair.finish` 的 ES256 `signature` 证明私钥占有并写入宿主设备名册，与 `deviceId` 绑定。客户端私钥持久化于 iOS Keychain（Secure Enclave P-256 或软件 P-256，依平台实现）或 Android Keystore 保护的 EC 签名密钥 | 跟随设备配对记录；重新扫码配对生成/轮换时按既有配对规则更新名册。**本契约不改动 `pair.begin`/`pair.finish` 的任何参数或返回字段** |
| 临时 ECDH 密钥 `(eC, E_C)` 与 `(eS, E_S)` | P-256 ECDH 密钥对；公钥在二进制帧中用 **SEC1 未压缩点 65 字节**编码：`0x04 || X(32B 大端) || Y(32B 大端)` | 每次 WebSocket 连接由两端各自用 CSPRNG 新生成 | **严格每连接一次性**：PRK 派生完成后立即丢弃临时私钥引用并尽力清零缓冲区；绝不跨连接复用、绝不落盘或写日志 |
| 方向对称密钥与 IV | AES-256-GCM 256 位密钥（32B）与 96 位基础 IV（12B） | 由 ECDH 共享秘密经 HKDF-SHA256 派生（§5） | 仅存活于当前 socket 的 `Active` 内存状态；连接关闭立即清零 |

硬约束：

1. **静态密钥只签名、不做静态 ECDH**：`PK_HostStatic` 与 `PK_ClientStatic`（`devicePubKey`）仅用于 ECDSA-SHA256 签名与验签。禁止用长期静态私钥直接做 ECDH，以保证每条连接的临时 ECDH 提供前向保密。iOS Secure Enclave P-256 私钥仅支持签名而不支持 ECDH，正好与这一分工一致；临时 ECDH 密钥使用软件运行时生成的 P-256 `KeyAgreement` 密钥对（Android 若硬件 Keystore 不支持 EC `KeyAgreement`，使用普通 JCA/系统 provider 的临时 P-256 密钥对并在握手后释放）。
2. **曲线点与私钥标量校验**：生成临时公钥时导出 65 字节且首字节为 `0x04`；接收对方临时公钥时必须验证：恰好 65 字节、首字节 `0x04`、X 与 Y 坐标均 `< p`（P-256 素数域）、点 `(X, Y)` 满足 P-256 曲线方程且在曲线上（非无穷远点 `0x00` 编码、拒绝压缩点 `0x02/0x03` 混入本格式）。ECDH 计算结果必须是曲线上非无穷远点，取其 X 坐标**左侧补零至固定 32 字节大端**作为 `Z`。
3. **ECDSA `r||s` 编码跨端一致**：协议内所有签名均为固定 **64 字节原始 `r||s`**（`r` 与 `s` 各为 32 字节无符号大端、左侧补零；拒绝 `r = 0`、`s = 0`、`r >= n`、`s >= n`），**绝不**在二进制握手帧里放 ASN.1 DER。iOS CryptoKit 的 `.rawRepresentation` 直接给出 64 字节；Android JCA `Signature.getInstance("SHA256withECDSA")` 默认产出/接收 **DER** 签名，因此 Android 实现**必须**在签名后做 DER → 定长 64B `r||s` 转换、验签前做 64B `r||s` → DER 转换（并拒绝超长整数前导零非规范 DER），不能直接把 DER 字节塞进 64 字节字段。验签器按标准 ECDSA 数学验证即可，不因高低 `S` 差异误拒合法对端。
4. **哈希与 MAC**：哈希统一 SHA-256（32B），HMAC 统一 HMAC-SHA256（32B）；比较 `serverConfirm`/`clientConfirm` 等认证标签时使用常数时间比较，不提前短路返回字节下标。

### 2.1 客户端静态公钥的绑定核对（防自报换钥）

- 宿主侧在 WebSocket Upgrade 时已经通过 `Authorization: Bearer <deviceToken>`（或宿主支持的既有 deviceToken 认证方式）验证设备身份，并从设备名册取得该令牌对应的 `deviceId` 与登记的 `devicePubKey`。安全握手中客户端**不自报**一个任意新公钥让宿主临时相信：宿主只拿名册里这条 `deviceId` 对应的 `devicePubKey` 验 `clientSig`。
- 若某旧设备名册条目只有 `deviceToken` 而没有 `devicePubKey`（例如历史非标准导入）：该配对记录不具备 `secure.session.v1` 前提，宿主不得对该 `deviceId` 的会话公告 `secure.session.v1`；用户按 Protocol v1 重新扫码配对写入标准 `devicePubKey` 后即可使用。
- 客户端本地持久化保存配对得到的 `deviceId` 与自身 `devicePubKey`（及对应私钥引用）。客户端发送 Flight 1 时携带 `deviceId`，宿主核对其等于 Bearer 认证得到的 `deviceId`；不等立即中止握手并关闭连接（`1008`）。

---

## 3. 能力公告与状态机（`hello` / `pair` 兼容）

### 3.1 能力名与公告前提

| 能力名 | 出现位置 | 公告前提与含义 |
|---|---|---|
| `secure.session.v1` | 客户端 `hello.cap`、宿主 `hello.r.capabilities` | 客户端实现完整三 flight 握手、HKDF、AES-GCM 记录层与防重放，且本地持有配对 `deviceId` 对应的静态私钥时声明。宿主仅在具备宿主静态签名私钥、能查询设备名册 `devicePubKey`、实现完整记录层且当前会话设备已绑定 `devicePubKey` 时返回 |
| `transport.rendezvous.v1` | 客户端 `hello.cap`、宿主 `hello.r.capabilities` | 同时是能力名与加密 RPC 方法名（`m` 字段值）。宿主**仅当**同时公告 `secure.session.v1`、且已完成 Rendezvous 发布配置并能提供读取令牌时返回；客户端只在双向 `secure.session.v1` 与 `transport.rendezvous.v1` 交集均成立且 `secure.session.v1` 已 `Active` 时调用它 |

`hello` 与 `hello.r` 中只出现能力**名字符串**，绝不放入公钥私钥、ECDH 临时公钥、`readToken` 或密钥材料。`hello.r.minor` 不因本文单独指定数字（与 `transport.p2p.v1` 规则一致，只看能力名交集，不借 `minor` 当开关）。

### 3.2 明文控制帧阶段与配对引导兼容

1. **Upgrade 与 `hello`**：客户端照旧对 `GET /ios/v1` 发起 WebSocket Upgrade（携带 `Authorization: Bearer <deviceToken>` 或配对前凭据），HTTP 101 后发送 Protocol v1 **文本 JSON 帧** `hello`（`hello.cap` 可含 `secure.session.v1`）；宿主返回文本 JSON 帧 `hello.r`。
2. **`hello.r.auth == "unpaired"`（`Live(paired:false)`）**：**禁止**在此连接上启动 `secure.session.v1` 握手或发送二进制 `WSEC` 帧。连接严格按 Protocol v1 §1 白名单执行：只允许 `hello`、`pair.begin`、`pair.finish` 三个 RPC 方法及 `ping`/`pong` 心跳，全部是 UTF-8 文本 JSON 帧。`pair.begin`/`pair.finish` 的字段、nonce、ES256 签名格式和错误语义逐字保持 Protocol v1 §4 原样。`pair.finish` 成功后客户端取得 `{deviceToken, deviceId}`，持久化 `deviceId` 与自身密钥引用，按 [transport-p2p-v1](./transport-p2p-v1.md) §7.2 关闭该连接并用新 `deviceToken` 重新连接至 `hello.r.auth == "paired"`。
3. **双向能力交集且 `hello.r.auth == "paired"`**：客户端收到 `hello.r` 且确认客户端 `hello.cap` 与宿主 `hello.r.capabilities` 都含 `secure.session.v1` 时，连接进入 `Negotiating` 状态：
   - 客户端立即暂停本连接的 Protocol v1 文本 JSON 心跳定时器，进入纯二进制握手阶段；
   - 从 `hello.r` 接收完毕起，直到握手完成或失败，线上**只允许**：(a) WebSocket 协议层 Ping/Pong 控制帧（opcode `0x9`/`0xA`，负载为空或不含任何凭据的固定填充）；(b) 本文 §4 定义的 `WSEC` 二进制握手帧（`msgType` 为 `0x01`/`0x02`/`0x03`）；
   - 此阶段**严禁**发送任何 Protocol v1 文本 JSON 帧（包括普通业务 `req`/`res`/`ev`、文本 `ping`/`pong`、第二次 `hello`），也严禁发送旧 `frame.deflate.v1` 压缩二进制帧。宿主在 `Negotiating` 阶段收到文本帧或压缩帧一律直接关闭连接（close `1008`）。
4. **握手超时**：`Negotiating` 从客户端发送 Flight 1 起算最长 **5 s**。超时未进入 `Active` 任一端关闭 socket（close `1008`）并释放临时密钥。预备直连升级探测的总握手预算同时受 [transport-p2p-v1](./transport-p2p-v1.md) 单地址 8 s 总上限约束（`hello` + 安全握手合计不得超出）。
5. **进入 `Active` 的条件与时序**（利用 WebSocket over TCP 的严格有序交付，无激活竞态）：
   - 宿主在收到 Flight 1 后计算 `PRK` 并向客户端发出 Flight 2（含 `serverSig` 与 `serverConfirm`）；此时尚未验证客户端静态签名，**不得**发送任何 `EncryptedRecord`（`msgType=0x10`）。
   - 客户端验证 Flight 2 的 `serverSig` 与 `serverConfirm` 通过后，发送 Flight 3（`clientSig` + `clientConfirm`），随后在**同一串行发送队列**紧接着发出的第一条 `EncryptedRecord` 之前确保 Flight 3 已先写入 socket。客户端发出 Flight 3 后即把本连接标记为 `Active`（可收可发加密记录）。
   - 宿主按序在 Flight 2 之后收到 Flight 3，常数时间核验 `clientSig` 与 `clientConfirm` 均通过后立即标记为 `Active`（初始化双向计数器与密钥）。由于 TCP/WebSocket 保序，宿主不可能在收到客户端加密业务记录之前漏看排在它前面的 Flight 3。
   - 任何签名/确认失败、点不合法、设备静态公钥不匹配或超时：任一端立即以 close `1008` 关闭 socket，**绝不在该连接回退发送或接受明文业务帧**；上层只能关闭并新建 WebSocket 重试（带退避，见 §8），或按 §8 规则进入 legacy。
6. **每连接恰好一次**：`Active` 之后不得再次发起 Flight 1–3。需要重新密钥协商（如前台恢复后怀疑密钥陈旧、换网重连或达到 §6 会话寿命上限）时，必须新建 WebSocket 连接并分配新的 `connectionGeneration`，在新连接上重走 `hello` 与全新 ECDH。

---

## 4. 线格式与三 flight 握手

### 4.1 WebSocket 帧类型与公共头

所有 `secure.session.v1` 帧都是 WebSocket **Binary 消息**（opcode `0x2`），**不是** Text 消息，也不是 `frame.deflate.v1` 的压缩负载。所有多字节整数均为无符号**大端（big-endian）**。

每个握手消息前 6 字节公共头：

| 偏移 | 长度 | 固定值/含义 |
|---|---|---|
| `0..4` | 4B | Magic = ASCII `"WSEC"`（十六进制 `57 53 45 43`） |
| `4` | 1B | 版本 `0x01` |
| `5` | 1B | `msgType`：Flight 1 = `0x01`，Flight 2 = `0x02`，Flight 3 = `0x03`，加密业务记录 = `0x10` |

解析器按各消息类型的精确长度校验（WebSocket message 边界即消息总长），**拒绝任何尾随多余字节或截断**；握手消息总大小超过 4 KiB 直接关闭。

### 4.2 Flight 1：`SecureClientHello`（`msgType = 0x01`，客户端 → 宿主）

6 字节公共头之后紧跟（body 共 `2 + len(deviceIdUtf8) + 32 + 65` 字节）：

```text
uint16be(len(deviceIdUtf8)) || deviceIdUtf8 || nonceC(32B) || clientEphPoint(65B SEC1)
```

- `deviceId`：客户端配对时从 `pair.finish` 得到并持久化的设备名册标识；UTF-8 字节长度 `1...128`，不含空白控制符。宿主必须与本次 Upgrade Bearer 设备令牌解析出的 `deviceId` 逐字节相等，否则中止握手。
- `nonceC`：客户端 CSPRNG 生成的 32 字节随机数（每条连接独立，不可复用）。
- `clientEphPoint`：客户端临时 ECDH P-256 公钥的 65 字节 SEC1 未压缩点编码；宿主按 §2 规则做完整曲线点校验。

### 4.3 Transcript 与 `sessionId` 精确构造

Flight 2、Flight 3 的签名、密钥确认与全部对称密钥派生都绑定同一个 `transcriptBytes`。`devicePubKeySPKIDER` 是宿主设备名册里该 `deviceId` 对应的 X.509 SPKI DER **原始字节**（客户端用本地配对的同一 `devicePubKey` DER 字节计算）：

```text
transcriptBytes =
    ASCII("WhaleSecureSessionTranscriptV1\n")     // 固定 ASCII 域分隔符，末尾恰好一个 LF (0x0A)
  || uint8(0x01)                                 // secure.session.v1 版本字节
  || hostIdentityDigest32                        // 32B 原始 SHA-256(hostSPKIDER)，不是 43 字符文本
  || uint16be(len(deviceIdUtf8)) || deviceIdUtf8  // 与 Flight 1 相同的 deviceId
  || nonceC(32B) || nonceS(32B)
  || clientEphPoint(65B) || hostEphPoint(65B)
  || SHA-256(devicePubKeySPKIDER)                // 32B，绑定客户端名册静态公钥本身

transcriptHash = SHA-256(transcriptBytes)         // 32B
sessionId = base64url_nopad(SHA-256(ASCII("WhaleSecureSessionIdV1\n") || transcriptBytes))
          // 32B 哈希的无填充 base64url，固定 43 个字符
```

`sessionId` 绑定了两端临时公钥、双方随机 nonce、宿主身份、客户端设备身份与客户端静态公钥；两端必须在进入 `Active` 后各自独立算出完全相同的 `sessionId` 字符串。客户端应核对新连接的 `sessionId` 不等于上一条安全会话的 `sessionId`（相等说明随机源失效，立即关闭）。

### 4.4 Flight 2：`SecureServerHello`（`msgType = 0x02`，宿主 → 客户端）

6 字节公共头之后紧跟恰好 **193 字节** body（整条 WebSocket 消息总长 **199 字节**）：

```text
nonceS(32B) || hostEphPoint(65B SEC1) || serverSig(64B raw r||s) || serverConfirm(32B)
```

字段与生成顺序：

1. 宿主生成 `nonceS`（32B CSPRNG）与临时 ECDH 对 `(eS, E_S)`，导出 `hostEphPoint`；用 `skHostStatic` 签名。
2. 宿主用 `eS` 与 `clientEphPoint` 计算 `Z`，按 §5 派生 `PRK` 与各确认/流量密钥（随后立即丢弃 `eS` 私钥引用）。
3. `serverSig`：标准 **ECDSA-SHA256** 对**消息字节** `M_S = ASCII("WhaleSecureServerAuthV1\n") || transcriptHash` 做签名（即密码库对 `M_S` 内部执行**一次** SHA-256 后做 ECDSA 签名；不得预先哈希一次再让库哈希两次），输出固定 64B `r||s` 原始字节（不放 base64 文本，不放 DER）。
4. `serverConfirm`：`HMAC-SHA256(key = kConfirmS, data = ASCII("WhaleSecureServerConfirmV1\n") || transcriptHash)`，32 字节。

客户端收到 Flight 2 后的验证顺序：

1. 核对公共头、总长恰为 199 字节；按 §2 校验 `hostEphPoint` 点合法性。
2. 用自己保存的临时私钥 `eC` 与 `hostEphPoint` 计算 `Z`（32B），派生 `PRK` 与全部密钥（随后丢弃 `eC` 私钥引用）。
3. 用本地**已固定信任锚**中的宿主静态公钥 `hostPublicKey`（先核对其 SPKI 的 SHA-256 等于期望值 `hostIdentity` 的原始摘要字节）验证 `serverSig` 对 `M_S` 的签名。**不能**用 Flight 2 里自报的公钥验签（Flight 2 也不携带宿主公钥）。
4. 常数时间比较 `serverConfirm` 与本地用 `kConfirmS` 计算的 HMAC。
5. 任一步失败立即关闭 socket（close `1008`），清零已派生密钥与临时私钥；全部通过后才发 Flight 3。

### 4.5 Flight 3：`SecureClientFinish`（`msgType = 0x03`，客户端 → 宿主）

6 字节公共头之后紧跟恰好 **96 字节** body（整条 WebSocket 消息总长 **102 字节**）：

```text
clientSig(64B raw r||s) || clientConfirm(32B)
```

- `clientSig`：客户端用与名册 `devicePubKey` 对应的静态私钥 `skClientStatic` 对消息字节 `M_C = ASCII("WhaleSecureClientAuthV1\n") || transcriptHash` 做 ECDSA-SHA256 签名（同样只对 `M_C` 哈希一次），编码为 64B `r||s`。
- `clientConfirm`：`HMAC-SHA256(key = kConfirmC, data = ASCII("WhaleSecureClientConfirmV1\n") || transcriptHash)`，32 字节。

宿主在收到 Flight 3 后按精确长度与编码规则核验 `clientSig`（用名册中该 `deviceId` 的 `devicePubKey`，不用任何握手中自报的公钥）并常数时间比对 `clientConfirm`。任一失败立即关闭（close `1008`）且不进入 `Active`；全部通过后双方进入 `Active`，双向计数器初值均从 **1** 开始。

---

## 5. HKDF-SHA256 密钥派生、方向密钥、nonce 与 AAD

### 5.1 密钥派生（RFC 5869 HKDF-SHA256）

ECDH 共享秘密为 32 字节 X 坐标 `Z`。所有 HKDF-Expand 的 `info` 都是固定 ASCII 标签拼接 32 字节 `transcriptHash`，长度均 ≤ 32 字节，因此每个输出都恰好是 RFC 5869 的第一块 `HMAC-SHA256(PRK, info || 0x01)[0..L-1]`（不会存在跨标签歧义）：

```text
salt = SHA-256(ASCII("WhaleSecureHKDFSaltV1\n") || nonceC || nonceS)   // 32B
PRK  = HKDF-Extract-SHA256(salt, Z)                                   // = HMAC-SHA256(salt, Z)，32B

kConfirmC = HKDF-Expand(PRK, ASCII("WhaleSecureConfirmC") || transcriptHash, 32)  // 握手确认 HMAC 密钥
kConfirmS = HKDF-Expand(PRK, ASCII("WhaleSecureConfirmS") || transcriptHash, 32)  // 握手确认 HMAC 密钥
kC2S      = HKDF-Expand(PRK, ASCII("WhaleSecureKeyC2S")   || transcriptHash, 32)  // 客户端→宿主 AES-256 密钥
kS2C      = HKDF-Expand(PRK, ASCII("WhaleSecureKeyS2C")   || transcriptHash, 32)  // 宿主→客户端 AES-256 密钥
ivC2S     = HKDF-Expand(PRK, ASCII("WhaleSecureIVC2S")    || transcriptHash, 12)  // C2S 12B 基础 IV
ivS2C     = HKDF-Expand(PRK, ASCII("WhaleSecureIVS2C")    || transcriptHash, 12)  // S2C 12B 基础 IV
```

- `kC2S` 与 `kS2C` 是**两条完全独立的 AES-256 密钥**，配套独立的 `ivC2S` 与 `ivS2C`：客户端只用 `kC2S` 加密发送、用 `kS2C` 解密接收；宿主只用 `kS2C` 加密发送、用 `kC2S` 解密接收。绝不使用同一密钥加密两个方向（杜绝计数器相同造成的 nonce 重用）。
- 握手完成后立即丢弃 `kConfirmC`、`kConfirmS`（以及不再需要的 `PRK` 中间缓冲）；`kConfirmC`/`kConfirmS` 绝不用于加密业务数据。
- v1 **不定义带内 rekey 消息**；密钥轮换只能通过关闭并新建连接完成。

### 5.2 `EncryptedRecord`（`msgType = 0x10`）外层二进制格式

加密业务记录外层头固定 **19 字节**，整条 WebSocket 二进制消息长度 = `19 + bodyLen`：

| 偏移 | 长度 | 含义 |
|---|---|---|
| `0..4` | 4B | ASCII `"WSEC"` |
| `4` | 1B | 版本 `0x01` |
| `5` | 1B | `msgType = 0x10` |
| `6` | 1B | `direction`：`0x01` = C2S（客户端→宿主），`0x02` = S2C（宿主→客户端）。必须与发送方身份及接收方期望方向一致 |
| `7..15` | 8B | `counter`：uint64 大端，每方向独立从 `1` 起严格递增 1 |
| `15..19` | 4B | `bodyLen`：uint32 大端，等于后续 `ciphertext || tag` 的总字节数 |
| `19..` | `bodyLen` B | AES-256-GCM 输出：`ciphertext` 紧跟 **16 字节认证 tag** |

`ciphertext || tag` 的拼接顺序与 iOS CryptoKit `AES.GCM.SealedBox.combined`（去掉其外层 nonce 表示后的 ciphertext+tag 部分）、Go `cipher.AEAD.Seal` 返回值及 Android JCE `Cipher.getInstance("AES/GCM/NoPadding")` 默认输出完全一致。实现**不要**把 12 字节 nonce 再拼进 `body`（nonce 由 §5.3 从 `ivDir` 与 `counter` 确定性算出，线上不传输）。

被加密的内层明文（plaintext）格式：

```text
plaintext = uint8(0x01) || jsonUtf8Bytes
```

- 第 1 字节 `innerKind` 固定为 `0x01`（表示未压缩的 UTF-8 Protocol v1 JSON 信封）；v1 不支持其他 `innerKind`，收到非 `0x01` 视为解密后协议错误并关闭连接。
- `jsonUtf8Bytes` 是一个完整的 Protocol v1 JSON 对象文本（`{"t":"req","id":...,"m":...,"p":{...}}`、`{"t":"res",...}`、`{"t":"ev",...}`、`{"t":"ping",...}`、`{"t":"pong",...}` 等），UTF-8 编码且序列化长度 `1 <= byteLen(jsonUtf8Bytes) <= 10 * 1024 * 1024`（沿用既有 10 MiB 单帧上限）。接收端解密后按 UTF-8 严格解析单个 JSON 对象，拒绝尾随非空白垃圾。
- 对应 `bodyLen` 合法范围为 `18 <= bodyLen <= 10 * 1024 * 1024 + 17`（即 `plaintextLen + 16`）。外层解析在解密前先检查 `direction`、版本、msgType、`bodyLen` 与 `19 + bodyLen == 实际消息字节数`，不符直接关闭。
- **`frame.deflate.v1` 与 `secure.session.v1` 互斥**：进入 `secure.session.v1` `Active` 的连接上，**不得**再使用 Protocol v1 明文 binary deflate 压缩帧（`frame.deflate.v1` 的 binary 压缩帧形状留给未启用安全会话的连接）；业务 JSON 直接以 `innerKind = 0x01` 明文 JSON 放入 AEAD plaintext 后整体加密。客户端在 `Active` 连接上忽略/拒绝未封装的 binary 压缩帧。

### 5.3 每条记录的 96-bit Nonce 与 AAD 精确字节

为避免随机 nonce 碰撞，v1 使用**确定性计数器 nonce**：

```text
counterBlock12 = 0x00000000 || uint64be(counter)     // 4 个零字节 + 8 字节大端 counter，共 12B
nonce12        = ivDirection XOR counterBlock12      // 逐字节 XOR：前 4 字节等于 ivDirection[0..4]

AAD =
    ASCII("WhaleSecureAADv1\n")                    // 固定域分隔符，末尾一个 LF (0x0A)
  || uint16be(len(sessionIdUtf8))                   // sessionId 为 43 字符，故此处为 0x00 0x2B
  || sessionIdUtf8                                 // sessionId 的 43 个 ASCII 字节
  || uint8(directionByte)                           // 外层偏移 6 的同一个字节（0x01 或 0x02）
  || uint64be(counter)                              // 外层偏移 7..15 的同一个 8 字节计数器

sealed   = AES_256_GCM_Seal(key = kDirection, nonce = nonce12, plaintext = plaintext, aad = AAD)
wireBody = ciphertext || tag16                       // Seal 输出按 ciphertext 后拼接 16B tag
```

- `direction` 与 `counter` 同时被外层头携带并被 AAD 密码学绑定：攻击者改外层头方向字节或 counter 会导致 GCM tag 校验失败（即使它通过外层初检）。
- 因为同一条方向固定使用同一把 `kDirection` 和同一个 `ivDirection`，而 `counter` 从 1 起每次发送严格加 1 且永不回退/复用，所以每条 `(key, nonce12)` 组合严格唯一。发送方在 counter 递增溢出前强制关闭重连（见 §6 上限），从机制上杜绝同密钥 nonce 重用。

---

## 6. 防重放、失序、异常帧与会话寿命

`secure.session.v1` v1 只承载在 **WebSocket over TCP（TLS 可选叠加）** 上，传输层保证同一方向字节与 WebSocket 消息有序、可靠、不重复交付。因此防重放采用**严格顺序计数器**，比滑动窗口更简单且无窗口歧义：

1. **接收计数器状态**：每条连接在 `Active` 时为两个方向各维护：
   - 发送侧：`nextSendCounter`（初值 `1`，每成功加密并提交串行 socket 发送一条 `EncryptedRecord` 后加 1）；
   - 接收侧：`expectedRecvCounter`（初值 `1`，每成功解密并校验通过一条 `EncryptedRecord` 后加 1）。
2. **收到 `EncryptedRecord` 的检查顺序**：
   - 先查外层长度 ≤ 协议上限（`19 + 10 MiB + 17`）且 `bodyLen` 与实际字节数一致、magic/版本/`msgType`/`direction` 合法；任何不符直接关闭 socket（close `1008`）。
   - 再查 `counter == expectedRecvCounter`：
     - `counter < expectedRecvCounter`：重放或重复记录；
     - `counter > expectedRecvCounter`：计数跳号/失序（在有损或无中继保证的 TCP WebSocket 上正常不会发生，出现即说明中间人篡改、实现错误或对端状态错乱）；
     - 两种情况的处置完全相同：记一次防重放/失序失败指标，立即以 close `1008` 关闭 socket，**绝不**“跳过缺失 counter 继续解密后续帧”，也绝不把 `expectedRecvCounter` 更新成攻击者给定的 counter。
3. **AEAD 解密与内层校验**：`counter == expectedRecvCounter` 后，用期望方向的接收密钥、按 §5.3 算出的 `nonce12` 与 `AAD` 解密 `ciphertext||tag`。tag 校验失败、padding/长度异常或解密后 `innerKind != 0x01`、UTF-8/JSON 非法：立即关闭 socket（close `1008`），记 `decrypt_failed` 或对应受控原因指标。对外关闭原因统一用 `1008`（Policy Violation），不向未认证来源回传详细密码学失败原因。
4. **`Active` 后的防降级剥离（fail closed）**：连接进入 `Active` 后，收到以下任一输入都立即以 close `1008` 关闭 socket：
   - 任何 Protocol v1 **Text 文本帧**（明文业务 JSON、明文 `ping`/`pong`、重复 `hello`）；
   - 任何不带合法 `WSEC`/`0x01`/`0x10` 头的 Binary 帧（含旧 `frame.deflate.v1` 压缩帧、旧协议裸二进制帧）；
   - 任何 `msgType` 为 `0x01`/`0x02`/`0x03` 的重复握手帧或其他未知 `msgType`。
   这样主动网络攻击者无法通过向已协商安全的连接注入明文 `req` 来执行“降级到明文”攻击。唯一的例外是 WebSocket 协议自身的 Ping/Pong/Close 控制帧（RFC 6455 帧控制层，不属于 Protocol v1 JSON 信封），它们由 WebSocket 栈处理，不承载业务数据。
5. **会话寿命与计数上界**：为避免 AES-GCM 单密钥数据量界与计数器无限增长，满足任一条件时端点应当在完成当前已对齐写后主动以 close `1000` 正常关闭并重连做全新 ECDH：
   - 单向已发送或已接收记录数达到 `2^32 - 1`；或
   - 安全会话持续存活达到 **24 小时**（移动端正常后台重连通常远早于此）。
   任何实现都必须在 `counter` 达到 uint64 最大值前停止递增发送（实际受上述 `2^32 - 1` 软/硬上限约束），绝不回绕到 `0`。
6. **`seq` 与 AEAD `counter` 完全独立**：Protocol v1 服务端事件的 `seq`（用于 Gap 检测与 `session.snapshot`/`snapshot.since` 恢复）按 Protocol v1 原规则在**解密后的内层信封**上计数与检查；AEAD `counter` 只是安全记录层的收发计数。二者起点不同、语义不同，不得互相赋值、比较或混用。重连后新 socket 有全新的 `sessionId`、密钥、AEAD `counter = 1`，并按既有 `seq` 规则做基线对齐（[transport-p2p-v1](./transport-p2p-v1.md) §8.2、§8.4）。
7. **密钥与明文内存卫生**：`Z`、`PRK`、临时私钥与握手确认密钥用完后尽快清零引用；崩溃报告、异常 message、调试日志绝不打印密钥、`nonce`、密文/明文内容或 `readToken`。

---

## 7. 加密 RPC `transport.rendezvous.v1`（`readToken` 唯一获取通道）

### 7.1 方法定位与强制加密前提

`transport.rendezvous.v1` 是 Protocol v1 的**普通 RPC 方法名**（放在 `req` 信封的 `m` 字段），不是新的信封类型 `t`、不是新的 HTTP 路径，也不改变冻结路径 `/ios/v1` 或候选 bundle 签名格式。它解决的是 [transport-p2p-v1](./transport-p2p-v1.md) §5.5 的跨端缺口：让已配对客户端安全拿到 `rendezvousReadToken`，再去 HTTPS `GET /rendezvous/v1/bundles/{hostIdentity}` 拉取签名候选。

**强制前提（宿主与客户端双向硬约束）**：

- 该方法**只能**作为 `innerKind = 0x01` 的明文 JSON 放入 `EncryptedRecord`，在 `secure.session.v1 == Active` 且 `hello.r.auth == "paired"` 且双向能力交集同时含 `secure.session.v1` 与 `transport.rendezvous.v1` 的连接上发送。这里的“明文 JSON”指加密前的内层负载，**线上字节永远是 AEAD 密文**。
- 宿主分派器对 `m == "transport.rendezvous.v1"` 设置专门的 `requiresSecureSession` 检查：在 `secure.session.v1` 未达 `Active` 时，任何以文本帧或旧 binary deflate 帧到达的 `transport.rendezvous.v1` 请求一律视为协议违规——宿主**不得**返回 `readToken`，直接关闭 WebSocket（close `1008`），且记录安全审计计数（不记录请求参数中的敏感值）。未配对或 `deviceId` 不符同样拒绝。
- 客户端只在能力交集和 `Active` 前提满足时构造并发送该请求；若前提不满足，客户端**根本不发**这个 `m`（连一次明文试探都不行），也绝不接受任何明文响应里附带的 `readToken`。

### 7.2 请求与响应线格式（加密内层 JSON）

请求 `req`：

```json
{"t":"req","id":42,"m":"transport.rendezvous.v1","p":{"version":1,"hostIdentity":"<43-char hostIdentity>","rotate":false}}
```

- `version`：必须为整数 `1`。
- `hostIdentity`：43 字符规范 base64url；宿主必须核对其等于**本机自身**的 `hostIdentity`（防跨宿主混淆），不等则返回 `ok:false`（业务参数错误，不返回 token）。
- `rotate`：可选布尔值，缺省/`false` 表示优先复用宿主当前仍有效的读取令牌；`true` 表示客户端此前持有的 token 被 Rendezvous 拒绝（401），请求宿主轮换。

成功响应 `res`（内层 JSON 的 `r` 对象）：

```json
{"t":"res","id":42,"ok":true,"r":{"version":1,"hostIdentity":"<43-char hostIdentity>","readToken":"<43-char base64url token>","readTokenExpiresAt":1798272000000}}
```

失败响应 `res`：沿用 Protocol v1 `{"t":"res","id":...,"ok":false,"e":{"code":"...","message":"..."}}` 形状。`e.code` 使用稳定受控码：参数或 `hostIdentity` 不匹配用 `"invalid-params"`；Rendezvous 发布租约暂不可用或发布端限流用 `"rate-limited"` 或 `"transport-unavailable"`（实现固定其一并带 `retryAfterMs` 可选字段，客户端按可重试退避处理，**绝不清空 `deviceToken`**）。错误 `message` 只写简短静态说明，不含 `leaseSecret`、`leaseId`、私钥或 `readToken`。

客户端收到 `r` 后必须核对：`version == 1`、`hostIdentity` 等于本地期望的固定 `hostIdentity`、`readToken` 满足 Rendezvous GET 的严格格式（`^[A-Za-z0-9_-]{32,86}$`，规范 base64url 解码后 ≥ 16 字节；推荐 32B 随机值编码出的 43 字符）、`readTokenExpiresAt` 为安全整数且 `nowMs < readTokenExpiresAt <= nowMs + 86_400_000 + 30_000`（与 24h TTL 和 30s 时钟偏差一致）。任一不符丢弃本次响应并按失败退避处理。

### 7.3 宿主/桥接侧 `readToken` 供给与多客户端并发安全

- 宿主或桥接（仓外 `dsh-remote-bridge`）作为发布方持有 `leaseId` 与 `leaseSecret`，**只有它们**能调用已认证 `PUT /rendezvous/v1/bundles/{hostIdentity}`。`leaseSecret` 与 `leaseId` 永远留在宿主侧，**绝不**出现在 `transport.rendezvous.v1` 的响应或任何发给手机端的字段中。
- 正常响应优先返回桥接内存中缓存的、未过期的 `readToken`（`readTokenExpiresAt - nowMs > 5 * 60_000` 即视为可复用）：普通续约（§2.4）不轮换 token，因此同一宿主下多台已配对手机和平板可以共享同一个读取权限而互不挤掉对方。
- 当本地无有效 `readToken`（首次发布尚未拿到、原 token 已过期）或客户端 `rotate == true` 时，桥接使用既有已认证 PUT 机制取得新 token：优先在未过期令牌已失效场景直接走 PUT 服务端签发新 token；若显式轮换（`rotate == true` 或运维强制），用 CSPRNG 生成新的 32B `X-Rendezvous-Read-Token` 随 PUT 轮换。
- **防抖动与轮换风暴保护**：桥接对 `readToken` 生成/轮换做串行化单飞（single-flight）合并并发 RPC；同一宿主在 **30 s** 内最多执行一次因过期触发的重新签发 PUT，因客户端 `rotate:true` 触发的显式轮换冷却至少 **60 s**（冷却期内的 `rotate:true` 直接返回当前最新有效 token，不重复作废旧 token）。这样多台设备同时遇到 401 不会互相把对方刚拿到的新 token 连续作废。

### 7.4 客户端持有、存储与跨端闭环

- 客户端将 `readToken` 与 `readTokenExpiresAt` 按 `hostIdentity` 存入 iOS Keychain 或 Android Keystore 保护的加密存储（或仅内存缓存）；不写明文 `UserDefaults`/`SharedPreferences`、不写二维码、不写系统剪贴板、不写 URL query、不写日志。
- 客户端随后按 [transport-p2p-v1](./transport-p2p-v1.md) §5.5 使用 `Authorization: Bearer <readToken>` 对可信配置的 Rendezvous HTTPS 基址执行 `GET /rendezvous/v1/bundles/{hostIdentity}`：先验 `readToken` 再扣 host 桶的服务端规则不变，客户端侧验签与固定 `hostIdentity` 校验不可省。
- 完整跨端候选闭环的信任链为：配对固定 `hostIdentity`/`hostPublicKey` → 安全握手静态签名与密钥确认绑定同一 `hostPublicKey` 和设备名册 `devicePubKey` → 加密 RPC 只在该认证加密通道上给同一 `deviceId` 下发 `readToken` → HTTPS Bearer `GET` 拿到带宿主 ES256 `sig` 的 bundle → 客户端验 `sig`、固定 `hostIdentity`、时间窗与代次/§2.4 续约规则 → 候选进入分层选路。任一环不满足都失败关闭或回退本地已验证/legacy 直连候选，**不存在“匿名 HTTP 拿 token”或“明文 RPC 拿 token”捷径**。

---

## 8. Legacy 降级、`securePinned` 防降级与互操作矩阵

### 8.1 “只有旧宿主无能力才允许 legacy”

安全会话采用**能力交集 + 已配对固定（`securePinned`）防剥离**规则：

1. **无能力旧宿主才允许 legacy 明文业务**：只有当宿主 `hello.r.capabilities` 不含 `secure.session.v1`（或 `capabilities` 键完全缺失的旧桥）**且**本地配对记录未设 `securePinned` 时，客户端才允许沿用 Protocol v1 原有明文业务帧。此时不执行 Flight 1–3，不发送二进制 `WSEC` 帧，不调用 `transport.rendezvous.v1`。旧客户端（`hello.cap` 不含 `secure.session.v1`）同理只能走 legacy。
2. **协商即不可回退**：一旦双向能力交集包含 `secure.session.v1` 且 `hello.r.auth == "paired"`，本连接的业务阶段**必须**走 `secure.session.v1`。握手超时、签名错误、`devicePubKey` 不匹配、`serverConfirm`/`clientConfirm` 不符、曲线点非法或 AEAD 解密失败，都只能关闭该 socket（close `1008`）并按退避重新连接重试安全握手；**严禁**在握手失败后自动在同一 socket 上发普通明文业务请求，也严禁客户端把“这次握手失败了”当作“对端其实无能力”去持久化关闭安全会话。
3. **`securePinned`（防 `ws://` 首次之后的主动剥离）**：在明文 `ws://` 上，若攻击者能改 `hello`/`hello.r` 文本，理论上可以把双方的 `secure.session.v1` 能力名同时抹掉（capability stripping）。为防这种主动中间人降级：
   - 当某配对设备**首次成功完成一次** `secure.session.v1` `Active` 会话后，客户端在自己的配对记录、宿主在对应的设备名册条目中分别持久化写入 `securePinned = true`（或等价的 `requiresSecureSession` 布尔标志）。
   - 之后对同一 `(hostIdentity, deviceId)` 配对：客户端若收到不含 `secure.session.v1` 的 `hello.r`（或 `hello.r.capabilities` 缺失），**拒绝发送任何业务帧并关闭连接**（走安全握手/能力错误退避，而非 legacy 明文）；宿主若收到同一 `securePinned` 设备的 `hello.cap` 不含 `secure.session.v1`（或在业务前发文本业务 `req`），在 `hello.r` 返回后拒绝处理明文业务并关闭连接（返回 `ok:false` 或 close `1008`；不得返回任何业务数据）。
   - 解除 `securePinned` 的合法路径只有：用户显式重新扫码配对（新的 `pair.begin`/`pair.finish` 建立新配对凭据）、宿主管理侧撤销该设备并重新配对，或明确的受控管理开关；**普通网络失败、超时、换 Wi-Fi/蜂窝或 Rendezvous 拉取失败永远不能清除 `securePinned`**。
   - 首次绑定残余边界如实说明：若首次配对与首次安全握手都发生在明文 `ws://` 且遭遇能实时改包的主动中间人，配对码/Bearer 凭据本身仍可能在首次交换时暴露（这是明文 WS 固有限制，不是 ECDH 能单独挽救的）；WAN 必须 `wss://`，高安全局域网也推荐 `wss://` 或配对二维码带宿主 `hostPublicKey` 指纹并核对。`securePinned` 保护的是**完成首次安全会话之后**不被静默降回明文。

### 8.2 互操作矩阵

| 客户端 \ 宿主 | 新宿主（公告 `secure.session.v1`，设备有 `devicePubKey`） | 新宿主但该设备未绑定 `devicePubKey`（名册未公告能力） | 旧宿主/旧桥（不公告 `secure.session.v1`） |
|---|---|---|---|
| 新客户端（`hello.cap` 含 `secure.session.v1`）且未 `securePinned` | `paired` 后强制握手至 `Active` 再发业务；握手失败关闭重试，不回退明文 | 能力交集不含 → 允许 legacy 明文 Protocol v1；不发明文 `transport.rendezvous.v1` | 能力交集不含 → 允许 legacy 明文 Protocol v1；按 `transport.p2p.v1` 与本地候选规则选路，**不发送** `transport.rendezvous.v1`、不接受任何非加密 RPC 塞来的 `readToken` |
| 新客户端且已 `securePinned` | 正常安全握手；宿主正常支持 | 不会正常出现（绑定存在时宿主页应公告；若因配置关闭导致未公告，客户端拒绝明文业务并提示检查宿主/重新配对） | 客户端拒绝明文业务（防剥离），提示宿主升级或显式重新配对；**绝不**自动降级明文 |
| 旧客户端（`hello.cap` 不含 `secure.session.v1`） | 宿主若该设备未 `securePinned`：继续按 Protocol v1 提供 legacy 明文业务；若该设备已 `securePinned`：拒绝明文业务并关闭 | 同左（无 `devicePubKey` 的设备不会被首次 secure 会话置 `securePinned`） | 逐字保持 Protocol v1 原行为 |

`Live(paired:false)` 行补充：无论上表如何，未配对连接的 `hello`/`pair.begin`/`pair.finish`/`ping`/`pong` 引导白名单永远按 Protocol v1 明文文本帧工作，不受 `securePinned` 阻断（重新配对本身必须先能完成配对引导）。

---

## 9. 与选路、`SingleActiveWriter`、续约及背压的协作

1. **与 `transport.p2p.v1` 正交**：`secure.session.v1` 不要求对端必须支持 `transport.p2p.v1` 结构化候选。legacy 本地直连候选（`source == "legacy"`）只要 `hello.r.auth == "paired"` 且双向具备 `secure.session.v1` 也可启用加密；反之若双方都只公告 `transport.p2p.v1` 而未公告 `secure.session.v1` 且无 `securePinned`，结构化候选仍按 `transport-p2p-v1.md` 原有规则握手，但业务帧保持该连接原本的明文/ TLS 形态。
2. **直连探测与升级交接门**：在 `secure.session.v1` 应启用（双向交集成立或 `securePinned`）的候选上，预备探测只有在 `hello.r.auth == "paired"`、身份/代次元数据匹配且安全会话达到 `Active` 后才算 `ok` 并进入可交接就绪态（对应 [transport-p2p-v1](./transport-p2p-v1.md) §7.2 第 5 步与 §8.2 第 1 步）。成为 writer 之前预备 socket 只发送 `hello` 和 Flight 1–3 二进制握手帧，不发送任何业务 `req` 或 `EncryptedRecord`；随后交接仍严格遵循写入门内原子换租约、`pendingWrite == 0`、锁外关闭旧 socket、Gap + `session.snapshot` 基线恢复和未知写绝不重放。
3. **经 Relay 或经 Direct 获取 `readToken` 均可**：加密 RPC `transport.rendezvous.v1` 对底层路径无感知——只要当前活跃连接已达 `secure.session.v1` `Active` 且 `auth == "paired"`，无论它当前承载在 LAN 直连、`wss` WAN 直连还是 Relay 上都可以调用。它属于读取凭据查询而非会话/看板业务 mutation，不触发 `SingleActiveWriter` 业务写计数，但仍须在连接级串行队列中与其他帧顺序封装。
4. **同代续约不触发安全重协商**：`transport-p2p-v1.md` §2.4 的同代租约续约只改 bundle 的 `issuedAt`/`expiresAt`/`nonce`/`sig`，`generation` 与目录 epoch 不变，因此**不重置** `secure.session.v1` 的 `sessionId`、AEAD 密钥、收发 `counter`，也不断开当前 `Active` 连接。只有新建 socket（新 `connectionGeneration`）或目录/宿主实例真实变更导致的重连才会生成新的 ECDH 与 `sessionId`。
5. **背压与心跳**：`Active` 后 Protocol v1 的 `ping`/`pong` 文本信封也封装进 `EncryptedRecord`（因此心跳内容同样受 AEAD 保护）；WebSocket 协议层 Ping/Pong 帧保留用于底层 NAT/TCP 活性。所有加密记录的排队与发送受 `transport-p2p-v1.md` §8.5 的有界队列、串行写者与慢消费者 `1013` 关闭约束；安全会话握手帧本身属于 §8.5 的优先控制帧。

---

## 10. 跨平台实现要点与验收判据（不预填测试结果）

### 10.1 Swift / Kotlin / Go 实现注意

- **CryptoKit（iOS）**：ECDH 用 `P256.KeyAgreement.PrivateKey()` 与 `SharedSecret`，派生后按 RFC 5869 或直接用 `HKDF<SHA256>` 对齐 §5.1 的 salt/info 字节；AES-GCM 用 `AES.GCM.SealedBox(nonce:ciphertext:tag:)` 时注意 CryptoKit 组合表示可能带 nonce，线上 wire body 必须严格是 §5.2 的 `ciphertext || tag16`（无 12B nonce 前缀）。Secure Enclave 静态私钥签名用其 ECDSA 接口并取 `.rawRepresentation`（64B）。
- **JCA / Android Keystore（Android）**：ECDSA 静态签名密钥若存 Keystore，用 `Signature.getInstance("SHA256withECDSA")` 并对 DER ↔ 64B `r||s` 做严格转换（解析 DER SEQUENCE、两个 INTEGER 去符号前导零、长度必须 ≤ 33 且非零规范、左补零到 32B）。临时 ECDH 用软件 P-256 `KeyPairGenerator` + `KeyAgreement.getInstance("ECDH")`，计算出的 shared secret 为无符号大端字节数组，若不足 32B（前导零被 JCA 截断）必须左侧补零到 32B。AES-GCM 用 `AES/GCM/NoPadding` + `GCMParameterSpec(128, nonce12)`，`doFinal` 输出即 `ciphertext||tag`。
- **Go（Rendezvous / 测试对端）**：`crypto/ecdsa` 的 `Sign`/`Verify` 返回 `(r, s)` 大整数，需序列化为定长 32B 补零拼接（不要直接用 `ecdsa.SignASN1` 当线上格式）；`crypto/ecdh` 的 P-256 ECDH 与 `crypto/hkdf` 或手写 RFC 5869 HMAC 展开与 Swift/Kotlin 对齐。

### 10.2 必过的契约测试判据

1. **跨语言固定测试向量**：使用固定测试夹具（仅限测试代码中的硬编码测试标量，绝不用生产私钥）固定 `skHostStatic`、`skClientStatic`、`eC`、`eS`、`nonceC`、`nonceS`、`deviceId`、`hostSPKIDER` 与 `devicePubKeySPKIDER`，在 Swift、Kotlin 与 Go 测试中核对逐字节相等的：`clientEphPoint`/`hostEphPoint` 65B 编码、`Z`、`transcriptBytes`/`transcriptHash`（SHA-256 hex）、`sessionId`、6 个 HKDF 输出（`kConfirmC`、`kConfirmS`、`kC2S`、`kS2C`、`ivC2S`、`ivS2C`）、`serverConfirm`/`clientConfirm`，以及同一固定 `counter`/`plaintext`/`AAD` 下的 `ciphertext||tag` 精确 hex。
2. **负向与防重放测试**：
   - 改 1 bit `ciphertext`、tag、`direction` 或 `counter` → GCM 验签失败并 close `1008`，不交付内层帧；
   - 重发已接收过的同一条 `EncryptedRecord`（旧 `counter`）或重放 Flight 3 → 拒绝并关闭，不二次交付业务 `req`；
   - 发送跳号 `counter`（如期望 5 收到 6）→ 关闭且 `expectedRecvCounter` 不前进；
   - `Active` 后发送文本 `req`、明文 `ping` 或 `frame.deflate` binary 帧 → 关闭且不分派；
   - 非曲线点、无穷远编码、`0x02` 压缩点塞进 65B 字段、短帧/长帧/尾随字节 → 握手阶段直接拒绝；
   - Android DER 签名直塞 64B 字段的错误实现被测试向量抓出（签名 wire 长度必须恒为 64）。
3. **安全 RPC 与降级测试**：
   - 在未 `Active` 连接上用明文文本 `req` 调 `m:"transport.rendezvous.v1"` → 宿主关闭且不返回 `readToken`；
   - 错误 `devicePubKey`、Bearer token 对应 `deviceId` 与 Flight 1 `deviceId` 不一致、宿主 `hostIdentity` 与客户端固定值不一致 → 握手失败关闭；
   - `ws://` 上先成功完成一次 `secure.session.v1`，随后模拟中间人抹掉 `hello.r.capabilities` 中的 `secure.session.v1` → 已 `securePinned` 客户端拒绝明文业务；
   - 旧宿主不公告 `secure.session.v1` 且未 `securePinned` → legacy 业务正常，`hello`/`pair.begin`/`pair.finish` 与旧客户端完全兼容，且客户端从未发出 `transport.rendezvous.v1`；
   - 日志/指标抓取断言：`readToken`、`deviceToken`、私钥、`Z`、`PRK`、`kC2S`/`kS2C` 均不出现在任何日志、错误或指标标签中。

### 10.3 源码接线现状与明确未因本文而证明的事项

- **源码已接线（仅属静态证据，不等于已跑通验收）**：iOS `SecureSession.swift` 与 Android `security/SecureSession.kt` 已实现三 flight、HKDF/AEAD、计数器防重放与 `close 1008` 判定，且两端 `BridgeClient` 已把 `hello` 能力交集、`securePinned` 持久化防剥离、Active 后业务与心跳封装、探测连接 `secureActive` 门和加密 RPC `transport.rendezvous.v1` 接入连接生命周期。仓外 `dsh-web/packages/dsh-remote-bridge` 源码在 `src/core/secure-session.ts` 与 `src/core/connection.ts` 实现了 `HostSecureHandshake`、Flight 1–3、Active 入站记录校验、`securePinned` 拒绝明文以及仅在 `Active` 加密记录内分派的 `transport.rendezvous.v1`，并在 `src/index.ts` 接入 `secureSession` 选项与 `rendezvous` provider。iOS/Android 与桥侧的 `readToken` 分别默认落 Keychain 与安全凭据存储（测试/注入场景可用内存存储）。
- **测试源码已存在、结果待 CI**：本仓 [p2p-verification.yml](../.github/workflows/p2p-verification.yml) 的 `ios`（`xcrun swift test` + `Whale.xcodeproj` generic `iphoneos` 无签名编译）、`android`（`testDebugUnitTest lintDebug`）与 `go`（`gofmt`、`go vet ./...`、`go test -race ./...`）job 会执行/编译 `SecureSessionTests.swift`、`SecureBridgeTests.swift`、`SecureSessionTest.kt`、`SecureBridgeTest.kt` 与 `secure_session_test.go` 等测试代码。本轮按收口纪律未在本地运行这些测试，**不预填通过结论**。仓外桥的 `tsgo` 类型检查与 Vitest 在 `dsh-web` 仓执行，**不在**本仓 P2P 工作流内。
- **Go Relay 不是 WSEC 终点**：本仓 Go `relayservice` 只在 WebSocket 层转发帧，不终止 `secure.session.v1`；`Server/go/internal/relay/secure_session_test.go` 是测试向量与测试辅助，不代表 Go 中继实现了 WSEC 服务端握手。端到端加密发生在手机与宿主 `dsh-remote-bridge` 之间。
- **iOS P2P 与 WSEC 正交（源码已对齐 §9.1，测试待 CI）**：iOS `BridgeClient.probeDirectCandidateDetailed` 已将 `secureRequired` 改为 `securePinned`（异常路径同步取当前 `secureMaterial.securePinned`），不再并入 `candidate.requiresP2PCapability`（`requiresP2PCapability == !isLegacyHint` 仍只门控 `transport.p2p.v1` 能力匹配）；`commitPreparedDirectConnection` 记录成功证据改为 `probed.secureCodec != nil`。因此未 `securePinned` 的配对对仅支持 `transport.p2p.v1`、不支持 `secure.session.v1` 的结构化候选可走 legacy 明文，`securePinned` 配对仍拒绝明文降级，符合本节 §9 第 1 条“`secure.session.v1` 与 `transport.p2p.v1` 正交”。Android `probeSecureActiveOk` 同样只按 `securePinned` 或双方 `secure.session.v1` 能力交集判定。对应测试源码已补（`SecureBridgeTests.swift`），但**结果待 GitHub CI**，见 [transport-implementation-status](./transport-implementation-status.md) §5。
- **明确未证明事项**：上述源码接线不等于跨仓同一构建产物的端到端互通、生产宿主桥部署开启、`securePinned` 真机首次固定与撤销重配对已完成验收；这些需由 GitHub CI 实际结果、仓外桥检查与物理真机证据分别确认。本文也不证明 `secure.session.v1` 能防住首次明文 `ws://` 配对上的实时主动中间人、不隐藏流量长度/时序元数据，也不证明 NAT 打洞、QUIC 数据面或公网直连天然可达。任何对外说明均不得声称它是 Noise、QUIC 或完整 VPN 隧道。
