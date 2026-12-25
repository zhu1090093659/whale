# Whale 自适应传输与 P2P 直连契约 v1

状态：**架构与兼容契约（2026-12-25，独立追加）**。

本文定义 Whale 客户端与宿主之间自适应选择直连或中继路径时的候选模型、能力公告、宿主身份、代次与过期、选路与调度边界、单活写入切换、最小安全 Rendezvous 以及旧格式降级规则。本文与 [protocol-v1](./protocol-v1.md) 配套阅读；Protocol v1 的信封、方法集、主题集、冻结路径 `/ios/v1` 与 `proto = 1` 全部保留。本文取代 [protocol-v1 §37.7](./protocol-v1.md#377-客户端多候选路由与故障转移行为) 的**默认候选优先级**：在自适应路由的客户端路由表上，无论使用本地 legacy `url`/`origin` 适配候选还是结构化候选，都默认 LAN/direct 优先、Relay 最后保底；`transport.p2p.v1` 双向能力交集只门控结构化签名候选与带内快照的学习/采纳，不改写其历史正文。

本文中的 **P2P / 直连** 指手机（或平板）与它所配对的那台宿主之间的直接传输路径，不指多节点网状网络。直连候选存在于描述文件里，不等于该地址在公网必然可达；交换候选不等于 NAT 打洞已经实现。

规范用词：**必须 / 不得** 表示一致性硬约束，**应当** 表示无特殊理由不得偏离的推荐，**可以** 表示允许的可选行为。

---

## 1. 范围、分层与不可突破的边界

### 1.1 三种事实必须分开

1. **线路兼容事实**：Remote Protocol v1 的业务信封仍是 `req` / `res` / `ev` / `ping` / `pong`；客户端通过 WebSocket `GET /ios/v1` 接入；设备令牌首选升级请求头 `Authorization: Bearer <deviceToken>`；`seq` 是**每条连接**从 1 开始的计数器，重连或换路后必须用快照重新对齐（见 [protocol-v1 §1–§5](./protocol-v1.md)）。
2. **传输能力事实**：某一端进程此刻真正实现并能提供哪些承载、直连、切换和候选交换能力。能力由显式能力名表达，不能由模型里存在某个枚举值推导出来。
3. **路径健康事实**：某一条具体候选此刻能否完成 TCP/TLS/WebSocket 连接、`hello` 与配对鉴权，并持续通过心跳与业务帧校验。Rendezvous 签名或局域网地址存在都不是路径健康证明。

### 1.2 当前承载矩阵与未实现项

| 路径层级 | 组合 | 当前契约地位 | 选路地位 |
|---|---|---|---|
| LAN（tier 0） | 非中继 `candidateType` + `tcp` + `websocket` + 局域网地址 | 双端 WebSocket 直连垂直切片的基础承载 | 最高优先，先尝试 |
| WAN TCP（tier 1） | 非中继、可公网到达的 TCP 候选 + `websocket`（必须 `wss`） | 仅公告真实存在的直连监听与鉴权能力；端口转发/公网直连地址存在不等于已验证公网可达 | 次于 LAN，先于 UDP 与 Relay |
| WAN UDP（tier 2） | 非中继 `udp` + `quic` | **承载保留、当前未实现**；模型可表示，调度器在缺少实现与能力时不得选用 | 仅在中继之前、TCP 之后；当前实际候选集为空 |
| Relay（tier 3） | `candidateType = relay` 的 WebSocket 中继路径 | 复用既有中继连接与准入规则 | **最后保底**；已在中继上时后台探测不中断现有业务，writer 原子切换后走重连式基线恢复 |

硬边界：

- 不引入 Tailscale、WireGuard 或任何 VPN / `NetworkExtension` 包隧道 / 受限传输框架。直连切片使用平台标准 WebSocket、TCP 与 TLS 能力。
- 不宣称实现 ICE 打洞、TCP 同时打开（simultaneous open）、UDP NAT 打洞、QUIC 数据面或 TURN 分配。`server-reflexive` 枚举值只用于前向兼容建模，不代表打洞能力。
- 不修改 `/ios/v1` 路径常量，不为直连另造业务 RPC 方法或事件主题；候选、代次和传输元数据都放在传输契约对象中。
- 显式调试启动参数 `-WhaleOrigin` / `DSH_REMOTE_ORIGIN` 继续拥有最高指令优先级：指定后只拨指定 origin，不被自适应排序、Relay 升级或后台探测改写。

---

## 2. 身份、代次与过期语义

### 2.1 宿主身份 `hostIdentity`

`hostIdentity` 是宿主长期传输签名公钥的密码学身份，而不是域名、端口、中继前缀或账号字段：

- 宿主传输密钥为 P-256 密钥对；公钥编码为 X.509 `SubjectPublicKeyInfo` DER，再做无填充 base64url，得到 `hostPublicKey`。
- `hostIdentity = base64url_nopad(SHA-256(spkiDerBytes))`，固定为 43 个 base64url 字符。
- `deviceId`（`pair.finish` 返回的客户端设备名册标识）、账号 vault 中的 `hostId`、二维码里的 `hostId` 字符串以及 `WhaleRelayOrigin` 都**不等于** `hostIdentity`，不得互相顶替。

客户端信任锚来源按强度排序：

1. 配对二维码或已认证配对引导包中新追加的 `hostIdentity` / `hostPublicKey`（首次扫码时原子写入配对记录；之后优先核对 `hostIdentity` 与 SPKI 哈希一致）。
2. 已经通过设备令牌和配对流程验证过的宿主台账中保存的 `hostIdentity`（只能来自已验证会话，不能来自匿名网络广播）。
3. 首次只在既有已认证且配对成功的 Relay 会话里学到 `hello.r.transport.hostIdentity` 时，记录为该配对上下文的首次绑定（TOFU）；后续候选包和直连握手必须与它一致。匿名 Rendezvous 响应、HTTP 明文响应或陌生 WebSocket 自报的 `hostIdentity` **永远不能**自行建立信任锚。

候选包签名证明的是“描述文件由持有该身份私钥的宿主签发”，**不单独证明承载 socket 的对端持有同一私钥**：

- `wss://` 直连通过正常 TLS 证书链（及可选 SPKI 固定）验证网络端点，再验证 `hello.r.auth == "paired"`。
- 局域网明文 `ws://` 沿用 Protocol v1 既有的 Bearer 令牌与 `hello` 鉴权模型；传输描述里的 `hostIdentity` 一致性检查能防止拿错宿主/拿错代次，但**不能被宣称为局域网主动中间人防护**。要抵抗局域网主动假冒，端点必须使用 `wss` 或另行实现并验证宿主密钥挑战签名。

### 2.2 四种代次各有命名空间，严禁混比

| 名称 | 作用域与生产者 | 单调性规则 | 能否跨重启比较 |
|---|---|---|---|
| `bootId` | 宿主传输进程实例；每次进程启动生成新的 16 字节随机值（base64url） | 字符串相等表示同一宿主进程实例 | 不比较大小，只判等/不等 |
| 候选 `generation` | 同一 `(hostIdentity, bootId)` 内的候选快照代次；由宿主生成 | 接口、监听地址/端口、候选集合或可发布能力发生实质变化时严格加一；首代 ≥ 1 | 不同 `bootId` 之间**不得**比数值 |
| 目录 epoch（客户端应用的 catalog generation） | 客户端当前采用的候选目录代次；正常等于已接受宿主候选包的 `generation`（旧格式纯本地候选由本地单调分配正整数 epoch） | 应用新候选快照时前进；每次前进触发一轮候选状态转换 | 只与客户端当前已应用目录比较，绝不跨客户端互比 |
| 客户端 `networkGeneration` | 客户端本地网络环境代次；默认路由变化、Wi-Fi/蜂窝切换、本机地址/接口集合变化时加一 | 只在客户端本地单调递增 | 永不上传给宿主当宿主代次，也不与候选 `generation` 比较 |
| 连接 `connectionGeneration`（及切换 `writerGeneration`） | 客户端调度器每次发起新拨号/连接实例与每次业务写者切换时分配的本地代次 | 在单个客户端连接管理器生命周期内严格递增 | 用于隔离旧 socket 回调、旧定时器与迟到帧 |

同一 `(hostIdentity, bootId)` 收到候选包时的判定：

- 新包 `generation` 大于已接受代次：接受为候选来源的最新快照（仍须逐条过滤候选）。
- `generation` 相等且规范化内容哈希相同：幂等重收，不触发重排或重连。
- `generation` 相等但内容不同：判为等价冲突（equivocation），拒绝新包并保留仍有效且未过期的已验证快照；不得让攻击者用同代覆盖把候选指向错误端点。
- `generation` 更小：判为旧快照，忽略其选路效果。
- `bootId` 不同（宿主重启）：不复用旧 `bootId` 的监听端口假设，也不比 `generation` 数字；只有通过签名/身份核对且时间窗有效的新实例包才可替换旧实例包。

### 2.3 过期与活性分离

时间一律为 Unix epoch **毫秒**整数，字段名 `issuedAt` 与 `expiresAt`：

- 合法窗口：`issuedAt <= expiresAt`，`expiresAt - issuedAt <= 120_000`（硬上限 120 s，推荐默认 60 s）。接收方允许最多 30 s 的时钟偏差判断“尚未生效”，但已过 `expiresAt` 的快照只允许最多 30 s 的微小偏差用于已经在途的握手收尾，**不得**拿过期候选发起新的普通拨号。
- 候选可以有可选 `expiresAt`；单候选有效截止时间为 `min(candidate.expiresAt ?? bundle.expiresAt, bundle.expiresAt)`。
- **快照 TTL 过期与目录代次推进分开处理**：`expiresAt` 到期首先禁止用该候选发起新的普通拨号；但若宿主/调度器随后应用了新的目录代次（catalog epoch / `generation`），旧代次的候选验证状态转为 `stale`，业务写者必须受 `NoStaleCandidate` 约束——物理 socket 可以为收尾或切换短暂保留，却**不得**继续在未重新验证的旧代次上发新业务写，除非先在当前代次重新验证为 `ok` 并取得新的写者租约。
- 单候选或候选包过期后，调度器向 Rendezvous 重新拉取或等下一次带内 `hello` 元数据；禁止靠把本机时钟回拨或把旧 `generation` 加一绕过过期检查。

---

## 3. 候选数据模型

### 3.1 字段定义

候选 JSON 对象字段如下（其余未列字段在 v1 接收端忽略，但不得因未知字段放宽必需字段校验）：

| JSON 键 | 类型 | 必需 | 取值与约束 |
|---|---|---|---|
| `candidateId` | string | 是 | 稳定候选标识；非空、≤ 64 字符、仅 `[A-Za-z0-9_-]`；派生规则见 §3.3 |
| `candidateType` | string (`CandidateType`) | 是 | `host` / `server-reflexive` / `relay` |
| `addressFamily` | string (`AddressFamily`) | 是 | `ipv4` / `ipv6` / `any`（`any` 仅允许 DNS 主机名，见 §3.2） |
| `transport` | string (`Transport`) | 是 | `tcp` / `udp` |
| `carrier` | string (`Carrier`) | 是 | `websocket` / `quic` |
| `tcpMode` | string (`TCPMode`) | TCP 必需 | `passive` / `simultaneous-open`；`transport == "udp"` 时必须缺席或为 JSON `null` |
| `tier` | integer | 是 | 只能是 `0` / `1` / `2` / `3`，且必须等于 §3.4 的规范分层函数结果 |
| `origin` | string | 是 | `ws://` 或 `wss://` 的 **origin（scheme + authority）**，不带路径、查询串、fragment 或 userinfo |
| `expiresAt` | integer | 否 | epoch 毫秒；存在时不得超过外层候选包 `expiresAt` |

候选本身**不重复携带** `generation`；它继承外层候选包的 `(hostIdentity, bootId, generation, issuedAt, expiresAt)`。单候选对象不脱离候选包独立签署或独立晋级代次。

### 3.2 枚举语义与 `origin` 校验

#### `AddressFamily`

- `ipv4`：`origin` 主机必须是规范 IPv4 字面量（如 `192.168.31.220`）。
- `ipv6`：`origin` 主机必须是方括号包围的 IPv6 字面量（如 `[2001:db8::10]` 或 `[fd00::10]`）；URL 序列化后保留括号。
- `any`：`origin` 主机是非 IP 字面量的合法 DNS 主机名（例如中继域名 `wss://<id>.dsh-market.com`）。直连 IP 候选不得用 `any` 掩盖地址族。

#### `CandidateType`

- `host`：宿主某个真实网络接口或已显式配置的监听地址（经过端口映射对外发布时仍是 `host` 或经证据确认的可达监听；不得把仅观察到的出站源端口填成 `host`）。通配监听地址 `0.0.0.0` / `[::]` 不得原样发布，宿主必须展开为具体可用接口地址后再生成候选。
- `server-reflexive`：通过外部观测得到的反射地址模型值。除非另有已实现且已公告的可达性保证，否则**不因 Rendezvous 看见 HTTPS/TCP 来源 IP:port 就生成它**：该来源端口通常是 NAT 出站临时端口，不是 `/ios/v1` 监听端口。当前版本不公告能把它作为打洞直连路径使用的能力。
- `relay`：既有 Protocol v1 数据中继入口；`transport` 为 `tcp`、`carrier` 为 `websocket`、`tcpMode` 为 `passive`、`tier` 为 `3`。

#### `Transport`、`Carrier` 与 `TCPMode` 合法组合

| `transport` | `carrier` | `tcpMode` | 当前处理 |
|---|---|---|---|
| `tcp` | `websocket` | `passive` | 唯一当前可执行的非中继直连组合；客户端主动连接宿主的被动监听 socket |
| `tcp` | `websocket` | `simultaneous-open` | 模型保留；当前不可调度（未实现 TCP 同时打开） |
| `udp` | `quic` | 缺席或 `null` | 模型保留；当前不可调度（未实现 QUIC 数据面） |
| `udp` | `websocket` | 任意 | 非法组合，直接拒绝该候选 |
| `tcp` | `quic` | 任意 | 非法组合，直接拒绝该候选 |

#### `origin` 安全规则

1. 只接受 `ws` 或 `wss` scheme；拒绝 `http` / `https`（客户端内部需要把既有 HTTP 基址转换时也必须显式归一化成对应 `ws` / `wss`）、`file`、`ftp`、空主机、userinfo（`user:pass@`）、非根路径、查询串与 fragment。
2. 路径语义固定：客户端连接时把冻结路径 `/ios/v1` 精确拼到 origin 的 authority 之后，得到 `ws(s)://<authority>/ios/v1`；候选 `origin` 若自带 `/ios/v1` 或任意路径，v1 解析器判为非法，不做模糊截断猜测。
3. 端口必须显式存在且为 `1...65535`（拒绝端口 `0`）；IPv6 字面量必须带 `[]`。
4. `tier == 1`（WAN TCP）必须使用 `wss`；普通 WAN 直连不得用明文 `ws` 发送设备令牌。`ws` 直连只允许局域网私有/链路本地地址，或显式本机回环调试切片（`127.0.0.1` / `[::1]`）。回环候选只对同机测试有效，**不得**发布到公网 Rendezvous 充当远端可达地址。
5. 新切片连接凭据只放 `Authorization: Bearer` 请求头，不把 `deviceToken` 放进 `origin` 或查询串。旧版含 `?token=` 的历史 URL 只按 §9 的旧格式规则兼容，不复制进新候选。

### 3.3 稳定 `candidateId` 与去重

同一逻辑端点在多次刷新中必须有同一 `candidateId`，不能按数组下标或刷新时间生成。规范派生方式：

```text
canonicalTuple = JSON.stringify 的紧凑数组，元素依次为：
  [candidateType, addressFamily, transport, carrier, tcpModeOrEmpty, lowercaseSchemeAndAsciiHost(origin), port, tier]
candidateId = base64url_nopad(SHA-256(UTF8(canonicalTuple)))[0..21]   // 16 字节哈希的 22 字符编码
```

实现若不支持截取编码后的前 22 字符，也可直接取完整 SHA-256 的无填充 base64url 43 字符，但同一实现版本内必须固定一种；推荐统一使用上述 22 字符前缀。大小写归一只针对 scheme 与 DNS 主机名，不改变 base64 等大小写敏感值。

候选集合规范化规则：

- 先按完整校验规则过滤非法项，再按 `(canonicalOrigin, transport, carrier, candidateType)` 去重。
- 同一规范键出现两条字段冲突的记录：若只是 `expiresAt` 不同取更早者；若其他字段不同则整组冲突项全部丢弃（fail closed），不让排列顺序决定安全属性。
- 数组输出顺序不是优先级来源；选路顺序只能由 §6 的纯选路函数给出。

### 3.4 规范 `tier` 映射

| `tier` | 名称 | 规范判据（全部为真） | 局域网/范围附加条件 |
|---|---|---|---|
| `0` | LAN | `candidateType == "host"`、`transport == "tcp"`、`carrier == "websocket"`、`tcpMode == "passive"` | 主机为 RFC1918 IPv4（`10/8`、`172.16/12`、`192.168/16`）、IPv4 link-local（`169.254/16`）、IPv6 ULA（`fc00::/7`）或 IPv6 link-local（`fe80::/10`）；回环地址只允许本机调试 |
| `1` | WAN TCP | `candidateType == "host"`、`transport == "tcp"`、`carrier == "websocket"`、`tcpMode == "passive"` 且 `wss`，并且不属于 tier 0 的地址范围；公网直连 IPv6 也归 tier 1 | 公网地址、公网端口转发或显式公网监听地址；不能把私网地址改标 `tier:1` 洗成公网候选 |
| `2` | WAN UDP | 非中继 `transport == "udp"`、`carrier == "quic"` 且为公网/非 LAN 范围 | **当前实现不公告也不调度**；`server-reflexive` + `udp` + `quic` 模型归此层但不可用 |
| `3` | Relay | `candidateType == "relay"`、`transport == "tcp"`、`carrier == "websocket"`、`tcpMode == "passive"`、`wss` | 走既有中继地址准入与凭据规则；LAN 私网地址不得标为 `relay` |

候选里写了 `tier` 是为了线上自描述与跨端审计，但接收端**必须重算**规范 `tier`；二者不一致即丢弃该候选。不能靠把 tier 0 私网地址标成 tier 1、或把中继 URL 标成 tier 0 来改变优先级。

LAN 候选还有一个客户端侧网络可达性门控：客户端处于纯蜂窝或无局域网接口路由时，不能仅因为对端给出 `192.168.x.x` 就假定那是宿主（用户手机拨到的可能是**当前所处另一张网**的私网地址）。客户端只有在本地接口/子网或已知 Wi-Fi 上下文支持该私网目标时才把 tier 0 标为 `eligible`；任何直连连接仍须通过 §7 的 `hello` 与宿主身份一致性检查。

### 3.5 候选包 JSON 示例

```json
{
  "version": 1,
  "hostIdentity": "<43-char base64url sha256 of host SPKI>",
  "hostPublicKey": "<base64url P-256 SPKI DER>",
  "bootId": "<base64url 16-byte random>",
  "generation": 12,
  "issuedAt": 1798185600000,
  "expiresAt": 1798185660000,
  "capabilities": ["transport.p2p.v1"],
  "candidates": [
    {
      "candidateId": "<stable 22-char id>",
      "candidateType": "host",
      "addressFamily": "ipv4",
      "transport": "tcp",
      "carrier": "websocket",
      "tcpMode": "passive",
      "tier": 0,
      "origin": "ws://192.168.31.220:50813"
    },
    {
      "candidateId": "<stable relay candidate id>",
      "candidateType": "relay",
      "addressFamily": "any",
      "transport": "tcp",
      "carrier": "websocket",
      "tcpMode": "passive",
      "tier": 3,
      "origin": "wss://0123456789abcdef.dsh-market.com"
    }
  ],
  "nonce": "<base64url 16-byte random>",
  "sig": "<base64url 64-byte ES256 r||s signature>"
}
```

真实编码时尖括号占位符必须替换为符合长度/字符集约束的值；示例只展示字段形状，不可直接上线使用。

---

## 4. 能力模型与协商

### 4.1 传输能力名与业务能力的边界

传输能力复用 `hello.cap`（客户端声明）与 `hello.r.capabilities`（宿主服务清单，见 [protocol-v1 §13.1](./protocol-v1.md#131-握手与能力清单)）的名字数组，但不借用 `minor` 当功能开关：

| 能力名 | 含义 | 当前公告规则 |
|---|---|---|
| `transport.p2p.v1` | 支持本文候选 v1 模型、规范 tier、代次/过期校验、分层选择、`SingleActiveWriter` 安全升级与未知写不重放 | 仅在该端完整实现这套契约且宿主直连监听/候选发布确实可用时公告；本阶段实际可用承载仅 TCP WebSocket |
| `transport.quic.v1` | 保留名：QUIC 数据面 | **保留但当前严禁公告、严禁据其拨 `quic` 候选** |
| `transport.nat-hole-punch.v1` | 保留名：已实现并经可达性校验的 NAT 打洞协调 | **保留但当前严禁公告、严禁据其声明打洞成功** |

规则：

1. **只公告实际实现项**。模型里有 `quic`、`udp` 或 `simultaneous-open` 枚举不构成公告理由。编译开关关闭、运行配置未启用直连监听、密钥未配置或最小 Rendezvous/带内发布不可用时，宿主不得为了“先协商上”而公告 `transport.p2p.v1`。
2. **双向能力交集只门控结构化候选与带内快照**：采纳结构化签名候选包（Rendezvous 拉取或离线导入）以及带内 `hello.r.transport` 快照并据此管理新代次候选的前提是双向能力交集——客户端在 `hello.cap` 声明了 `transport.p2p.v1`，且宿主在 `hello.r.capabilities` 也返回了它（学习带内快照时还要求本次会话 `hello.r.auth == "paired"`）。只看到 `hello.r.minor` 增长、只有一方声明、或只看到候选数组都不能采纳结构化快照。**本地 legacy `url`/`origin` 适配层（`source = legacy`）不要求该交集**：它把直连/LAN 候选排在前面、Relay 排在最后保底，连接旧桥（宿主未公告 `transport.p2p.v1`）时同样按 LAN/direct 优先、Relay 最后选路，绝不因旧桥缺少该能力而回退成 Relay 优先。
3. **承载子能力按实现判断**：即使双方都公告 `transport.p2p.v1`，对 `transport=udp, carrier=quic` 候选仍须双方额外具备真实可用的 QUIC 实现与对应能力；当前因无实现而恒跳过 tier 2。`tcpMode=simultaneous-open` 同理跳过。
4. **业务能力和压缩能力不跨连接继承**：`frame.deflate.v1`、`session.snapshot.trim.v1` 等既有能力在新的直连 socket 上重新经 `hello` 交集确认。某条 Relay 连接声明了 `frame.deflate.v1` 不代表新直连连接可以立刻收 binary 压缩帧。
5. **`relay.tier.v1` 与中继准入是正交技术约束**：新选路只改变“直连与中继谁先作为默认路径”，不允许绕过既有中继租约/地址准入校验去连接无权使用的中继 origin。
6. **`hello.r.minor` 不单独抬升**：本仓文档不替仓外桥改写合并后的 `minor` 数字；仓外宿主实现合并时可按自己的版本序列顺提，客户端只以能力名是否出现在 `hello.r.capabilities` 为准（与 §19、§22 先例一致）。

### 4.2 `hello.r` 可选 `transport` 对象

支持 `transport.p2p.v1` 且宿主已配置候选来源时，`hello.r` 可以（在 `hello.r.capabilities` 含 `transport.p2p.v1` 且候选发布就绪时应当）附带一个可选键 `transport`：

```json
{
  "proto": 1,
  "minor": 23,
  "server": "dsh-remote-bridge",
  "resume": "snapshot",
  "auth": "paired",
  "capabilities": ["transport.p2p.v1"],
  "transport": {
    "version": 1,
    "hostIdentity": "<host identity>",
    "bootId": "<boot id>",
    "generation": 12,
    "issuedAt": 1798185600000,
    "expiresAt": 1798185660000,
    "candidates": []
  }
}
```

- `hello.r.transport` 内部对象是**带内候选快照视图**：字段 `version` / `hostIdentity` / `bootId` / `generation` / `issuedAt` / `expiresAt` / `candidates` 与 §3、§5 同名同义；`capabilities` 可省略（缺省取 `hello.r.capabilities` 的传输能力子集），也可以省略外层 Rendezvous 专用的 `hostPublicKey`、`nonce` 与 `sig`，因为它已通过当前 TLS/令牌连接与 `hello` 到达。
- 客户端忽略不认识的 `hello.r` 键，因此老客户端收到该键不受影响；新客户端在 `hello.r.capabilities` 没有 `transport.p2p.v1`（或本次 `hello.r.auth != "paired"`）时**忽略** `transport` 键，不从中学习结构化候选或按它切路；但本地 legacy `url`/`origin` 适配候选的直连优先排序不受此门控。
- 带内 `hello.r.transport` 只在新建连接握手时到达。v1 **不新增**“候选变更推送主题”或未知 RPC 方法；在线期间的候选刷新走 Rendezvous 拉取，或者在下一次正常重连握手中获得。
- 直连握手返回的 `transport.hostIdentity` 必须与目标候选所属快照的 `hostIdentity` 相同，且客户端已经用 `hostPublicKey` 核对过哈希或已有可信固定值；自报的陌生 `hostIdentity` 不能覆盖已固定身份。

---

## 5. 最小安全 Rendezvous

### 5.1 职责与非目标

最小安全 Rendezvous 只做两件事：

1. 接收宿主签名的短期候选快照并暂存最新有效一份；
2. 把该快照返回给持有读取权限的客户端，并可附带服务端连接观测信息（观测信息必须与签名候选分离）。

它不是数据中继、不转发 Protocol v1 帧、不保存会话内容、不签发设备长期令牌、不替代配对信任根，也不保证 NAT 两侧能靠它打通。

### 5.2 签名与防重放格式

外层候选包即 §3.5 的对象。签名规则跨 Go / Swift / Kotlin 必须逐字节一致：

1. 构造去掉 `sig` 字段后的 JSON 对象；
2. 按 [RFC 8785](https://www.rfc-editor.org/rfc/rfc8785)（JSON Canonicalization Scheme，JCS）序列化为 UTF-8 字节；
3. 签名输入字节为 ASCII 前缀 `"WhaleTransportBundleV1\n"` 拼接上述 JCS 字节（前缀中的换行是一个 LF 字节 `0x0A`）；
4. 用宿主 P-256 私钥做 ECDSA-SHA256，签名编码为固定 64 字节原始 `r||s`（不是 DER），再做无填充 base64url 写入 `sig`。

接收方（Rendezvous 服务端与采用包验签的客户端）验证顺序不可颠倒：

1. 限制原始请求体 ≤ **32 KiB**；只按 UTF-8 解析；拒绝任意对象层级的 JSON 重复键、尾随非空白 JSON 数据与嵌套深度 > **64** 的输入；所有 base64url 字段使用**严格规范无填充 base64url**（`Strict` 解码且重新编码必须与原文逐字相等，拒绝非规范尾部位）；JCS 整数限 `±(2^53 - 1)` 安全整数。
2. 校验 `version == 1`，`hostIdentity` 为 43 字符规范 base64url 字符串；`hostPublicKey` 解码后是合法 P-256 SPKI DER（X.509 `SubjectPublicKeyInfo`），`SHA-256(spkiDER)` 的无填充 base64url 必须同时等于 `hostIdentity` 与 URL 路径参数 `{hostIdentity}`。
3. 客户端额外与本地信任锚固定的 `hostIdentity` 比对（Rendezvous 路径参数、包内 `hostIdentity`、期望宿主三者必须一致）。
4. 验 `sig`：规范 base64url 解码后恰好 64 字节 `r||s`，对 ASCII `"WhaleTransportBundleV1\n"` 拼接去掉 `sig` 后对象的 JCS 字节做 P-256 ECDSA-SHA256 验签；失败一律回 `403 bad-signature`（服务端在验签通过前不进入时间窗、能力或候选细节错误分类）。
5. 验签通过后才检查其余字段：`bootId` 与 `nonce` 各解码为 16 字节；`generation` 为 `1...9007199254740991` 的安全整数；`issuedAt > 0`、`issuedAt <= expiresAt`、`expiresAt - issuedAt <= 120_000`、`issuedAt <= nowMs + 30_000`；若 `expiresAt <= nowMs` 服务端回 `400 bundle-expired`，其它窗口非法回 `400 invalid-bundle`。
6. 校验 `capabilities` 为 1–16 个不重复非空字符串（单项 ≤ 64 字符），**必须含 `transport.p2p.v1`**，且**不得含** `transport.quic.v1` 或 `transport.nat-hole-punch.v1`（违反回 `400 invalid-capability`）。校验 `candidates` 数组 ≤ **32**（超出回 `400 too-many-candidates`），逐条执行 §3 字段/组合/`origin` 校验与规范 `tier` 重算（失败回 `400 invalid-candidate`）：`candidateId` 匹配 `^[A-Za-z0-9_-]{1,64}$` 且包内不重复；`origin` 长度 ≤ 512，只含 `ws`/`wss` 与显式十进制规范端口 `1...65535`，不含空白、`@`、`?`、`#`、userinfo、路径、查询串或 fragment；IP 字面量必须规范且非通配/回环/组播，IPv4 无前导零，IPv6 非 4-in-6 且带方括号，`any` 必须是合法 DNS 主机名；单候选可选 `expiresAt` 不得超过包 `expiresAt`；冲突同端点元组与重复 `candidateId` 均拒绝。`simultaneous-open` 无规范 `tier` 映射，随 `invalid-candidate` 拒绝；非 LAN `udp/quic` 模型候选（tier 2）允许按模型原样存储，但服务端不据此声称 QUIC 可调度。
7. 本地选路在验签与上述校验之后做**非破坏性本地过滤**（跳过未实现能力组合），验签始终针对**原始未删改的候选数组**。
8. 服务端再执行 §5.3 的租约归属绑定、同 `(hostIdentity, bootId)` 单调 `generation`/等价冲突判定与跨 `bootId` 保留的 `nonce` 防重放检查。

### 5.3 最小 HTTP 接口

最小安全 Rendezvous 已在本仓 `Server/go/internal/relay/rendezvous.go` 实现，挂在 `relayservice` 裸控制面上（不走子域名实例解析，不改 `/ios/v1`、claim/attach 限流桶与租约表结构），默认随进程开启且不需要新增环境变量。路径前缀为 `/rendezvous/v1`；仅支持 `PUT` 与 `GET`，其它方法回 `405 method-not-allowed`，存储未初始化回 `503 unavailable`。

| 操作 | 方法与路径 | 鉴权与请求体 | 成功响应 |
|---|---|---|---|
| 发布/刷新快照 | `PUT /rendezvous/v1/bundles/{hostIdentity}` | 请求头 **`X-Relay-Lease-Id: <leaseId>`**（16 位小写字母数字，匹配 `^[a-z0-9]{16}$`）+ **`Authorization: Bearer <lease secret>`**（43 字符规范格式，匹配 `^[a-zA-Z0-9_-]{43}$`）；body 为 §3.5 完整签名候选包（≤ 32 KiB）；可选请求头 `X-Rendezvous-Read-Token` 用于自带或轮换读取令牌 | `200` 基础字段 `{"ok":true,"hostIdentity":"...","generation":12,"expiresAt":...}`；仅首次签发或轮换时额外含明文 `readToken` 与 `readTokenExpiresAt`（详见下文分支） |
| 拉取最新快照 | `GET /rendezvous/v1/bundles/{hostIdentity}` | 请求头 **`Authorization: Bearer <rendezvousReadToken>`**；**不接受** URL 查询串 `?token=`，也不接受把租约 secret 当读取 token | `200`：`{"bundle":{...完整原签名包...}}`，当存在来源观测时另带 `"observed":{"ip":"...","port":...}` |

路径里的 `{hostIdentity}` 必须与 bundle 内的 `hostIdentity` 完全一致。发布授权与读取授权分离：候选包由宿主私钥签名，但**仅验包签名不足以发布**——服务端还要求 `PUT` 同时证明对一条新鲜 Relay 租约的占有，防止公网匿名者拿自造密钥无限占用存储。

#### PUT 租约鉴权、归属绑定与响应分支

服务端 `PUT` 按以下顺序检查（任一失败即返回稳定短码错误，不回堆栈）：

1. **TLS/来源门控**：请求本身带 TLS，或判定客户端来源为回环地址，或对端 socket 是回环反向代理且携带 `X-Forwarded-Proto: https`，三者满足其一才放行；否则 `403 tls-required`（明文 HTTP 直连公网不接收 lease secret）。客户端不得自动跟随 HTTPS 到 HTTP 的重定向。
2. **来源 IP 限流**：先检查 `pubIP` 桶（120 次/分钟/来源 IP），超限 `429 rate-limited` 并带 `retryAfterMs`。
3. **租约凭据与新鲜度**：`X-Relay-Lease-Id` 或 Bearer 格式不符、租约不存在或 secret 摘要不匹配均回 `403 auth-failed`；租约已 release（`ReleasedAt` 非空）或 `now - claimedAt > 24h`（`ClaimTTL`）回 `403 lease-stale`。
4. **路径与包体验证**：路径参数不是 43 字符 `^[A-Za-z0-9_-]{43}$` 回 `400 invalid-params`；body > 32 KiB 回 `413 body-too-large`；包签名/字段/能力/候选按 §5.2 验证，对应回 `invalid-bundle`、`bad-signature`、`bundle-expired`、`invalid-capability`、`too-many-candidates`、`invalid-candidate`。可选头 `X-Rendezvous-Read-Token` 若存在（非空），必须匹配 `^[A-Za-z0-9_-]{32,86}$` 且严格 base64url 解码后 ≥ 16 字节，否则回 `400 invalid-params`。
5. **租约归属与 host 发布配额**：未过期快照按 `hostIdentity` 绑定**首个发布它的租约 `leaseID`**；其它租约即便自身有效且签名合法，写入已绑定的 `hostIdentity` 也回 `403 lease-mismatch`（条目已过期清除后可由新租约重新绑定）。**只有租约归属检查通过后**才扣除 `pubHost` 桶（30 次/分钟/`hostIdentity`），其它租约不能用垃圾请求挤爆该宿主的发布配额；桶超限回 `429 rate-limited`（带 `retryAfterMs`）。宿主侧经 `POST /v1/relay/release` 成功释放租约时，服务端同步删除该租约发布的全部 Rendezvous 快照，此后该租约再发布回 `403 lease-stale`。
6. **代次与 nonce 判定（在 `st.mu` 锁内原子执行）**：
   - **同 `(bootId, generation)` 且未签名 JCS 内容哈希相同**：判为幂等重发（即使 ECDSA 随机签名不同也算同内容），直接回 `200` 且不覆盖存储。响应只含基础字段，并在当前 `readToken` 尚未过期时附 `readTokenExpiresAt`；**此早退分支不回明文 `readToken`，也不处理本次携带的 `X-Rendezvous-Read-Token` 轮换**。
   - **同 `bootId` 同 `generation` 不同内容**：`409 equivocation`，保留原快照。
   - **同 `bootId` 更小 `generation`**：`409 generation-rollback`（含新 `nonce` 的低价次回退）。
   - **已见 `nonce` 重用**：`409 nonce-replayed`。`nonce` 记录跨 `bootId` 变化保留（新 `bootId` 条目继承旧条目未过期 `nonce` 集合），每条保留至 `bundle.expiresAt + 30s` 时钟偏差；每身份最多记 256 个未过期 `nonce`，超出回 `429 rate-limited`（不附 `retryAfterMs`）。`bootId` 变化视为宿主重启，`generation` 可从 1 重新计。
7. **写入与 `readToken` 分支（写入新快照并回 `200`）**：
   - 本次带合法非空 `X-Rendezvous-Read-Token`：以其为当前读取令牌（**轮换**，旧令牌立即失效），`readTokenExpiresAt = nowMs + 24h`，200 响应含 `readToken`（回显该值）与 `readTokenExpiresAt`。
   - 未带自定义头，但已存在条目且原 `readTokenExpiresAt > nowMs`：保留原摘要与原 `readTokenExpiresAt`（**普通刷新不延长读取令牌寿命**），200 响应只含 `readTokenExpiresAt`，**不含明文 `readToken`**。
   - 首次发布或原读取令牌已过期/不存在：服务端用 CSPRNG 生成 32 字节随机值并做无填充 base64url（43 字符），存其摘要，`readTokenExpiresAt = nowMs + 24h`，200 响应含明文 `readToken` 与 `readTokenExpiresAt`。

#### `rendezvousReadToken` 与 GET 校验

- **生成与存储**：默认由服务端 CSPRNG 生成 32 字节随机值（≥ 256 位熵，编码后 43 字符），或接受发布方经 `X-Rendezvous-Read-Token` 提供的 ≥ 16 字节高熵令牌；**服务端只存其 SHA-256 摘要**，不明文落盘，不写日志，比较使用常数时间比较。
- **独立 24h TTL**：令牌有效期固定为签发/轮换时刻起 24 小时（`86_400_000` ms），独立于快照 `expiresAt`——快照过期不延长令牌，令牌有效也不能读取已过 `expiresAt` 的快照；普通刷新不续令牌期，续令牌期须重新提供 `X-Rendezvous-Read-Token` 轮换（旧 token 同时失效）。
- **GET 校验顺序与错误码**：先过同一 TLS/来源门控（不符 `403 tls-required`）与 GET 来源 IP 桶（300 次/分钟/IP，超限 `429 rate-limited` 带 `retryAfterMs`）；路径参数非 43 字符格式回 `404 bundle-unavailable`；缺少 `Authorization: Bearer` 头（含只传 `?token=` 或拿租约 secret 冒充）回 `401 auth-failed`；快照不存在或已过 `expiresAt` 回 `404 {"error":"bundle-unavailable"}`（同时做一次 dummy 常数时间摘要比对）；`readToken` 的 SHA-256 摘要不匹配或 `readTokenExpiresAt <= nowMs` 回 `401 auth-failed`（不触发每条身份限流扣费）。**只有通过读取令牌校验后**才扣除 `getHost` 桶（120 次/分钟/`hostIdentity`），超限 `429 rate-limited`（带 `retryAfterMs`）。
- **无读取凭据时的客户端降级**：若某次直连/部署环境拿不到有效读取 token（401/404/429），客户端不把它当成配对凭据失效去清空设备令牌，而是回退使用本地 legacy `url`/`origin` 候选、或已认证 `hello.r.transport` 带内快照（若有），不阻塞 Protocol v1 基本业务。

### 5.4 服务端存储、限制与观测边界

- **只留最新有效态、全内存有界**：按 `hostIdentity` 在内存 map 中只保留一份未过期 bundle（默认最多 **1024** 个 `hostIdentity` 各一份，`defaultRendezvousMaxEntries`）及其 `bootId`/`generation` 水位、`nonces` 表与令牌摘要；不保留历史快照链，不记录候选变更时间线。每 1 秒或达到容量上限时惰性清扫过期项；若存储满且无过期项可清扫，新 `hostIdentity` 发布回 `429 rate-limited`（不附 `retryAfterMs`）。状态全部在单进程内存中：进程重启即丢，多副本之间不共享。
- **错误码稳定性**：限流统一为 `429` 与 `{"error":"rate-limited", ...}`；鉴权失败按场景区分 `401 auth-failed`（GET 读令牌）与 `403 auth-failed` / `lease-stale` / `lease-mismatch` / `tls-required`（PUT 发布侧）；业务快照不存在统一 `404 bundle-unavailable`。
- **限流桶相互独立**：Rendezvous 的四个窗口桶（PUT IP 120/min、PUT host 30/min、GET IP 300/min、GET host 120/min）与 `/v1/relay/claim` 的 6 次/分钟 `id` 桶及 attach 限流桶完全独立，互不占额度。转发头 `X-Real-IP` / `X-Forwarded-For` 只在 socket 对端为回环代理时采信（`X-Forwarded-For` 取最后一段）。
- **`observed` 只是网络层提示**：`observed.ip` / `observed.port` 取自本次 TCP 连接的 `RemoteAddr`（`net.SplitHostPort`），代表客户端/发布端来源地址与临时端口，不是宿主的监听端口。响应里允许返回它帮助诊断，但服务端**绝不**把它写进 `rawBundle` 或签名 `candidates`，客户端也**不得**把它自动塞进签名候选或推导成 `host` 候选监听端口。NAT 外部映射是否支持回连只能由真实连接测试证明。
- **当前跨端接线边界（必须如实区分）**：当前 `readToken` **仅通过已认证 `PUT` 的 200 响应交给发布方**（即持有 `lease secret` 的发布侧；现有集成测试也由发布方拿它完成 `GET`）。把 `readToken` 经可信配对引导包、加密配对 vault 或 `accountservice` 会话安全下发给**真实已配对客户端**的安全通道**尚未接线**；`accountservice` 会话 JWT 直读 Rendezvous 的通道同样**未实现**。因此本仓现有测试证明的是“宿主/发布侧认证发布 + 持 `readToken` 读取”的服务端闭环，**尚不是“发布方下发到手机端、手机端凭 `readToken` 跨端拉取”的双端闭环**。该跨端下发与手机端 GET 拉通前，客户端实际选路仍依赖本地 legacy `url`/`origin` 或已配对的带内 `hello.r.transport`。

---

## 6. 选路与调度分离

### 6.1 纯选路（Selection）

Selection 是纯函数，不打开 socket、不启动定时器、不写持久化、不读系统时钟；时间、网络快照和能力交集全部由调用方作为参数传入。

```text
Input:
  nowMs: Int64
  localNetworkGeneration: UInt64
  localCapabilities: Set<String>
  peerCapabilities: Set<String>
  candidates: [CandidateRecord]      // 已验签并绑定 hostIdentity 的候选 + 本地健康/退避元数据
  activeCandidateId: String?         // 当前已 live 的路径（若有）
  preferredSameTierCandidateId: String?
  pinnedOverrideOrigin: String?      // -WhaleOrigin / DSH_REMOTE_ORIGIN

Output:
  orderedEligible: [Candidate]       // 按规范偏好排好序的可尝试候选
  skipped: [(candidateId, Reason)]   // 纯诊断原因码，不是 socket 动作
```

候选在当前目录 epoch 中的验证状态统一用四态表示（与 [PeerRouteSelection.tla](../formal/tla/PeerRouteSelection.tla) 对齐）：`absent`（未公告/不存在）、`idle`（本代已公告，直连尚未探测成功）、`ok`（本代直连探测已成功，或当前目录下的 Relay 基础入口可用）、`stale`（目录代次已前进，旧验证尚未在新代次重做）。目录 `epoch` 每前进一次，此前非 `absent` 候选转为 `stale`，进行中的探测失效；只有重新公告/刷新且直连探测成功的候选才回到 `ok`。`NoStaleCandidate` 不变量要求活跃写者路径必须处于当前代次的 `ok` 状态，写者租约的代次也必须等于当前连接代次。

纯选路按以下顺序过滤与排序：

1. **显式覆盖**：若 `pinnedOverrideOrigin` 存在，普通候选列表退出本次选择，只返回该覆盖目标（调试语义保持原样）。
2. **硬过滤**：丢弃过期、超窗口、代次冲突、身份不符、`tier` 与重算值不符、地址族/端口/origin 非法、读取凭据或连接鉴权明确失败的候选。
3. **能力过滤**：`carrier == "quic"` 或 `transport == "udp"` 或 `tcpMode == "simultaneous-open"` 在当前无实现时一律放入 `skipped`（`UNIMPLEMENTED_TRANSPORT`）；`server-reflexive` 在没有已实现的可达性能力时也放入 `skipped`。**仅对 `source != "legacy"` 的结构化候选**检查 `transport.p2p.v1` 能力交集：本地未声明该能力、或已知对端能力集（`peerCapabilities` 非空）不含该能力时放入 `skipped`（`CAPABILITY_NOT_INTERSECTED`）。`source == "legacy"` 的旧地址适配候选跳过这项能力交集过滤（仅做过期、`tier` 重算、回环与局域网适用性检查），因此不要求 `transport.p2p.v1` 即可按 LAN/direct 优先、Relay 最后参与选路。
4. **本地网络适用性过滤**：tier 0 私网候选须满足 §3.4 的本地局域网上下文条件；候选处于未到期失败退避窗口时标记不可重试（已在运行的 active 连接不因退避表被主动拆断）。
5. **规范排序**：主键严格按 `tier` 升序，即 **LAN(0) < WAN TCP(1) < WAN UDP(2) < Relay(3)**；同 tier 内依次按：(a) 用户/配置显式 priority（若有），(b) 当前已健康路径优先或同层 preferred id，(c) 实测健康 RTT（无样本排最后），(d) `candidateId` 字典序保证确定性。

注意第 5 条的 `activeCandidateId` 优先**只在同 tier 内**生效，不能让活着的 tier 3 Relay 在同层规则之外压过刚出现且健康的 tier 0 LAN 候选。跨层切换是否立即执行由下面的 Scheduler 结合防抖与切换代价决定，但“值得升级的目标层级”只能由 Selection 的 tier 顺序给出。

**与形式化模型的数值编码换算**：线格式 `tier` 越小越优（`0,1,2,3`）；TLA+ 模型内部为了用 `>=` 表达偏好，定义整数优先级 `Pref[LAN]=4, Pref[TCP]=3, Pref[UDP]=2, Pref[Relay]=1`。两者顺序完全同构：`tierA < tierB` 当且仅当 `Pref[A] > Pref[B]`。

### 6.2 有副作用调度（Scheduling）

Scheduler 消费 Selection 的输出和事件流（socket 回调、`hello` 结果、心跳、定时器、网络代次变化、候选包刷新、用户手动 Reconnect），是唯一被允许调用 `dial()`、`cancel()`、`commitHandover()` 的组件。

调度规则：

1. **偏好顺序不是并行乱序抢答**：新发起连接时先启动当前可尝试的最高偏好层（tier 0 优先）。同一层内可以按 Happy Eyeballs 风格做有界错峰（例如 IPv6/IPv4 间隔 250–300 ms），但不得让低层 Relay 与高层 LAN 无约束赛跑后“谁先回包谁永久赢”。
2. **高层短暂宽限窗**：若 tier 0 尚未出结果，可在一个短的层间宽限窗（推荐 1.0–1.5 s，单地址拨号总预算仍受既有 8 s 上限约束）后尝试下一层，但在更高层宽限窗未耗尽前不提交低层切换；已连上的较低层可以保留为预备连接，业务写者仍按 §8 原子提交。
3. **Relay 只在高层耗尽后兜底（同样适用于 legacy 候选）**：从未连接状态冷启动时，只有更高层候选（tier 0/1/可执行的 tier 2）均失败、不可达或在拨号预算内未完成，才拨 tier 3 Relay。该顺序对 legacy `url`/`origin` 适配候选同样成立，不以对端是否公告 `transport.p2p.v1` 为前提。已经 live 在 Relay 上时不适用“先断开再找直连”——保持 Relay 服务，后台按退避预算探测更高层。
4. **目录刷新即作废旧验证与旧写者租约**：客户端应用新目录 epoch 时把所有非 `absent` 候选置为 `stale`、取消旧探测令牌并撤销当前 `WriterLease`（对应模型 `RefreshCatalog` 后由 `Connect` 在新 `connGen` 上重建唯一 writer）。实现可以为减少闪烁而保留底层 TCP/WebSocket 连接做重新探测/基线核对，但在重新达到当前 epoch 的 `ok` 并发放新 `connectionGeneration` 租约前，新业务写一律被写入门拒绝。Relay 若作为当前目录下的基础保底重新验证为 `ok`，也可在新租约上重新接入。
5. **单候选单尝试、退避防风暴**：同一 `(candidateId, 候选 generation, networkGeneration)` 的一轮尝试最多一次；只有地址类失败才进入下一候选/下一层并按有上限的指数退避（带抖动）重试。凭据与配对结果必须按 §7.3 细分：`hello` 返回 `ok:false` 且 `e.code` 为 `unpaired`/`token-invalid`，或 WebSocket Upgrade 收到 HTTP 401/403，属于**凭据失败**，**不得**遍历候选轮询；冷拨中 `hello` 成功但 `auth == "unpaired"` 落 `Live(paired:false)` 仅供配对引导，同样不按地址故障轮询；已配对路由/直连升级中的 `hello.r.auth != "paired"` 拒绝交接目标，也不触发地址故障切换。
6. **网络代次变化取消旧尝试**：`networkGeneration` 变化时，Scheduler 递增本地代次并取消不再适用旧路由的待拨 socket/定时器；旧回调到达时核对 `connectionGeneration` 与 `networkGeneration`，过期回调直接丢弃。
7. **升级冷却**：每次 `Connect` / `SwitchTo` 成功后设置升级冷却计数（模型常量 `CooldownPeriod = 2`，实现中映射为短时冷却定时器），冷却未归零不发起下一次主动切换。直连稳定运行后不因单次 RTT 抖动立即跳回 Relay；直连真实断开属于故障切换而非主动升级，可走正常重连/保底流程且仍遵守未知写不重放。

---

## 7. 双端 WebSocket 直连垂直切片

“双端”指 **宿主 WebSocket 监听端（Server Endpoint）** 与 **客户端 WebSocket 拨号端（Client Endpoint）** 在同一条 Protocol v1 `/ios/v1` 线路上完成握手、鉴权、能力核对与快照对齐。它不表示跨公网 NAT 必通。

### 7.1 宿主监听端契约

- 监听真实 TCP 端口后再发布候选：先成功 `listen`（包括内核分配临时端口时读取实际端口），再把非通配接口 IP 与真实端口写入 `origin`；不得发布 `port=0` 或未监听的理想端口。宿主重启换端口必须产生新 `bootId` 和递增/新的快照代次，旧快照到期失效。
- 精确服务 WebSocket Upgrade `GET /ios/v1`（无额外版本前缀、无查询串业务语义），非该路径返回 404，非 WebSocket 升级按既有桥规则拒绝。
- 执行既有 Bearer 设备令牌校验；`hello` 返回 `auth: "paired"` 或 `"unpaired"`。未配对连接只允许 `hello`、`pair.begin`、`pair.finish`（以及传输层 `ping`/`pong` 帧），其余方法在分派前一律回 `unpaired`（见 [protocol-v1 §1](./protocol-v1.md)），不因来自局域网或直连地址而豁免。
- 只有直连监听、候选快照生成与本文升级契约均已启用时才在 `hello.r.capabilities` 返回 `transport.p2p.v1`，并在会话已配对（`hello.r.auth == "paired"`）时按 §4.2 返回自洽的 `transport` 元数据。
- 每条连接独立维护 §5 所要求的 `seq`（从 1 起）和每连接 10 MiB 帧上限；旧连接关闭不意味着新连接能补发未落盘事件，新连接靠 `session.snapshot` 等既有方法重建基线。

### 7.2 客户端拨号端契约

客户端把候选 origin 转成连接 URL 时必须得到且只得到一个 `/ios/v1`：

```text
origin = "ws://192.168.31.220:50813"  -> URL = "ws://192.168.31.220:50813/ios/v1"
origin = "wss://example.com"           -> URL = "wss://example.com/ios/v1"
```

以下是一次**已配对候选尝试（直连路由或后台升级探测）**的步骤。非升级探测的冷启动首拨以及显式首次/重新配对引导连接，允许在 `hello` 返回 `ok:true` 且 `auth == "unpaired"` 时先落在 `Live(paired:false)` 上（见 §7.3 与凭据失败区分），其白名单规则见本节末尾，不走第 4 步的 `auth == "paired"` 硬门。

1. 核对候选在选路时与发起连接前均未过期，且 `networkGeneration` 未变；
2. 创建 WebSocket Upgrade 请求，带 `Authorization: Bearer <deviceToken>`（新切片禁用 URL token），`wss` 严格做正常 TLS 验证，不关闭证书校验；
3. HTTP 101 后发送 `hello`：`{proto: 1, minor: 0, client: "<name>", cap: [...业务 caps, "transport.p2p.v1"]}`；`minor` 请求值沿用现有客户端兼容策略，服务端版本判断仍按既有规则；
4. 收到 `hello.r` 后核对：
   - `hello.r.proto == 1`；
   - 对结构化候选（`source != "legacy"`）：必须满足 `hello.r.auth == "paired"` 且 `hello.r.capabilities` 含 `transport.p2p.v1`（对应实现 `performHandshake` 对 `source != "legacy"` 强制检查 `transport.p2p.v1`）；
   - 对本地 legacy 直连候选（`source == "legacy"` 且未绑定 `hostIdentity`）：作为普通旧桥直连路径使用时**不要求**对端公告 `transport.p2p.v1`，但若本次尝试属于已配对直连路由/升级，仍须 `hello.r.auth == "paired"`；它遵守与结构化连接完全相同的单活写入与切换恢复规则，不冒充已协商结构化能力；
   - 元数据一致性：若候选携带期望 `hostIdentity`，`hello.r.transport.hostIdentity` 必须与之相等；若客户端已有已学习的 `hostIdentity`，自报身份不同也拒绝；若候选携带 `bootId` 或正代次 `bundleGeneration`（> 0），`hello.r.transport` 对应字段必须一致；`hello.r.transport.expiresAt` 存在时不得已过当前时间。任一不符立即关闭该 socket 并按地址/代次失效处理，绝不带着错代次元数据切入业务；
5. **probe 就绪判据与切换后基线分离**：完成 1–4（探测 socket 连通 + `hello` 返回 `paired` + 元数据/能力匹配）即证明目标直连可承担业务写者角色（进入可交接就绪态）。**切换前不要求在预备连接上先拉取 `session.snapshot`**：预备 socket 在拿到写者租约前只发送 `hello`（能力协商随 `hello.cap` 完成），绝不发送业务写。基线对齐放在 §8.2 原子切换 writer 之后，通过 Gap + 既有 `session.snapshot` / `snapshot.since` 重连恢复完成。新 socket 的 `seq` 从 1 开始独立计数，绝不拿旧连接的 `seq` 与新连接 `seq` 直接比较。

#### 配对引导白名单与 `Live(paired:false)` 的边界（与 Protocol v1 §1 一致）

Protocol v1 规定未配对连接恰好允许 `hello`、`pair.begin`、`pair.finish` 三个方法。客户端链路状态 `LinkState.Live(paired: Boolean)` 在 `hello` 完成（HTTP Upgrade 已通过且 `hello` 返回 `ok:true`）后按 `hello.r.auth == "paired"` 置 `paired` 字段，因此 `Live(paired:false)` 表示**传输与 `hello` 握手已 live、但宿主尚未认已配对**的状态——这正是首次扫码（以及显式重新配对引导）时执行 `pair.begin` / `pair.finish` 的正常工作连接。注意它与“令牌被拒绝”不同：`hello` 明确拒绝（`ok:false` 的 `unpaired`/`token-invalid`）或 Upgrade HTTP 401/403 不会进入 `Live(paired:false)`（见 §7.3）。为避免与“业务须已配对”冲突，统一按以下口径执行：

- **`Live(paired:false)` 放行配对引导白名单**：在此状态上允许客户端显式配对流程发送 `pair.begin`、`pair.finish`（`hello` 已在握手阶段发出，另加协议层 `ping`/`pong` 心跳）。`pair.begin` / `pair.finish` 属于配对引导白名单方法，**不是普通业务写**，不要求先持有已配对业务写者租约，也不受 `auth == "paired"` 候选门控阻断；但它们仍走本连接的串行帧发送锁，使用本连接请求 `id` 命名空间，且只由用户显式发起的配对流程调用。
- **`Live(paired:false)` 不等于普通业务可用**：普通业务（`session.prompt`、`board.apply`、`session.list` 业务名册加载、以及已配对业务的 `session.snapshot` 对齐等）必须以已配对状态为准（`paired == true` / `isLiveAndPaired`，且 `authBroken == false`）。宿主在分派前对未配对白名单以外的方法一律回 `unpaired`；若客户端个别既有只读代码仅用 `isLive()`（`link is Live`）做本地检查，这不会放宽宿主白名单，也不得在文档或 UI 上把 `Live(paired:false)` 宣称为已配对可用。
- **不进入升级池、不换候选轮询**：`Live(paired:false)` 连接不启动直连升级探测（iOS `RouteUpgradePolicy.probeHoldReason` 要求当前活跃连接 `activeAuthenticated == true`；Android `serveSession.publishState` 只在 `currentPaired && tier > 0` 时启动 `upgradeProbeLoop`，且后台升级目标要求探测 `auth == "paired"`），也不按地址故障轮询切换下一候选、不作为已配对写者参与正常业务迁移。`pair.finish` 成功取得 `deviceToken` 后，客户端用新令牌重新握手至 `hello.r.auth == "paired"`（`Live(paired:true)`）后才进入已配对业务与自适应直连选路。

### 7.3 握手失败分类

握手与拨号结果必须区分“Upgrade/`hello` 被明确拒绝”“`hello` 成功但未配对”“后台升级目标未配对拒绝交接”三件事，不能把所有 `unpaired` 字样混为一谈：

1. **路径/地址类故障**：TCP 连接失败/超时、DNS 失败、非 401/403 的 HTTP 非 101 响应（如 404 路由不存在对应 iOS `.routeMissing`、502 connector-offline 或 Upgrade 被拒对应 iOS `.upgradeRejected`）、TLS 握手/证书失败、候选路径主动断开，属于**路径/地址类故障**。记录原因后可尝试下一候选或下一层（含回 Relay），但具体候选集合受平台当前路由实现约束（iOS `OriginFailover`、Android `RouteSelection.select`，见 §8.1 与 §9.2）。
2. **凭据失败（Upgrade HTTP 401/403 或 `hello` 返回 `ok:false` 拒绝）**：
   - **判据**：WebSocket Upgrade 阶段被 HTTP 401/403 拒绝（Android `openSocket` `onFailure` 将 401/403 包装为 `CredentialCandidateException`；iOS `LinkFailure.kind(forHTTPStatus:)` 归为 `.unauthorized`、`isAddressFault == false`），或者 HTTP 101 后 `hello` 返回协议拒绝信封 `{"t":"res","ok":false,"e":{"code":"unpaired"|"token-invalid",...}}`（Android `CREDENTIAL_CODES` 抛 `CredentialCandidateException`；iOS `LinkFailure.isAuthorizationCode` 匹配 `unpaired`/`tokenInvalid` 归为 `.unauthorized`）。**这类结果不会进入 `Live(paired:false)`**。
   - **冷拨行为**：Android `dialBestCandidate` 捕获 `CredentialCandidateException` 后把该 `candidateId` 记入 `credentialFailedIds`（`RouteSelection.select` 以 `CREDENTIAL_FAILED` 跳过它），返回 `DialResult.CredentialFailed`，`connectionLoop` 置 `LinkState.Failed(reason)` 并停止自动重连循环；iOS `recoverFromConnectionFailure` 因 `isAddressFault == false` 走 `FailoverWalk.step` 的 `.held` 分支，**不切换到 `OriginFailover` 的下一候选**（仅按既有退避在原目标上重试，超过重试上限后进入 `LinkState.failed`）。两端都保留错误原因供用户重新配对或检查令牌，**不换着地址把同一坏令牌反复发送**。
3. **`hello` 成功但 `auth == "unpaired"` 的冷拨落 `Live(paired:false)`（仅供配对引导，非凭据拒绝）**：
   - **判据**：Upgrade 已通过（HTTP 101）且 `hello` 返回 **`ok:true`** 的成功响应，只是其中 `r.auth == "unpaired"`。在**非升级探测的冷拨路径**上，两端客户端不会把它当成 `CredentialCandidateException`/`unauthorized` 抛出，而是正常进入 `LinkState.Live(paired: false)`（iOS `dialAndHandshake` 以 `paired = reply.string("auth") == "paired"` 执行 `setState(.live(paired:))`；Android `dialBestCandidate` 返回 `DialResult.Connected(outcome)` 后由 `serveSession` 置 `currentPaired = false`、发布 `LinkState.Live(false)` 且 `writerActive = false`）。显式配对引导流程同样以该状态为预期起点。
   - **处置**：该连接**仅供配对引导**，按 §7.2 白名单规则放行 `hello`、`pair.begin`、`pair.finish` 与 `ping`/`pong`，普通业务写要求 `paired == true`；不按地址故障切换下一候选，不启动后台直连升级，也不参与已配对业务迁移。`pair.finish` 取得新 `deviceToken` 后必须重握手至 `auth == "paired"` 才进入已配对业务。
4. **已配对路由或后台直连升级探测中遇到 `auth != "paired"` / 凭据拒绝**：已配对直连路由与后台升级的第 4 步硬门要求目标 `hello.r.auth == "paired"`。
   - 目标 `hello` 返回 `ok:false` 的 `unpaired`/`token-invalid` 或 Upgrade HTTP 401/403 时，按第 2 条的凭据失败处理：Android 关闭该目标 socket 并在 `upgradeProbeLoop` 捕获 `CredentialCandidateException` 后 `break` 结束本轮剩余目标探测；iOS `probeDirectCandidate` 捕获拒绝后取消探测 `task`，由 `attemptDirectUpgrade` 调用 `upgradePolicy.failProbe` 施加 `probeRetryDelay`（默认 30s）退避。两者均**不提交切换、不影响当前已 live 连接，也不当作地址故障去轮询其它候选**。
   - 后台升级探测 `hello` 成功但 `auth != "paired"`（即 `auth == "unpaired"`）时，当前两端实现**只关闭/取消本次探测 socket 并结束本轮探测**：Android 在 `upgradeProbeLoop` 中调用 `cleanup(outcome.conn)` 并 `break`；iOS 在 `probeDirectCandidate` 中 `task.cancel(with: .goingAway, reason: nil)` 返回 `nil` 并走 `failProbe` 退避。两端都**绝不提交 handover，绝不把当前已配对的活跃链路替换成 `Live(paired:false)`**。
   - **目标级清理留待下轮（当前未实现，禁止写成已落地）**：把 `auth != "paired"` 的升级目标**从候选池或持久配置直连地址集中清除、或记入凭据失败集合以阻止后续探测周期重探**的目标级清理，本轮**尚未实现，明确留待下一轮**。现状仅关闭单次探测 socket：Android 在下一轮 `upgradeRetryDelayMillis` 到期后仍可能重探该目标，iOS 在 `probeRetryDelay` 退避到期后也会重试；后续补齐目标清理时同样不得反向拆断当前承载业务的已配对连接。
5. **协议/能力不匹配**：`proto-unsupported`、或需要 `transport.p2p.v1` 的非豁免候选缺少该能力：关闭该直连尝试并按 §9 兼容降级（结构化候选缺能力被丢弃，legacy 直连按 §7.2 第 4 步豁免规则处理），不把它当成“网络瞬断”无限高频重试，也不与第 2 条的凭据失败混淆。

---

## 8. Relay 保底、安全后升级与 `SingleActiveWriter`

### 8.1 Relay 的地位

对自适应路由的客户端，规范目标中 Relay 是 **tier 3 最后保底路径**，不再是默认首选。它的价值是在直连候选不可达、过期或切换失败时维持可用控制通道。Relay 本身仍是合法且可长期驻留的连接：

- 直连全部失败时客户端稳定留在 Relay 上工作，UI/状态层可以如实显示当前走中继，但不得把“在中继上”伪装成“直连失败崩溃态”；
- 当客户端已经 live 在 Relay 上时，调度器用独立的后台探测预算尝试当前可获得的更高层候选（理想分层为 tier 0/1 以及未来真正实现的 tier 2；**实际可探测集合以该平台当前候选来源为准，见下**），Relay 继续承载业务直到直连 ready 并原子接管；
- 升级尝试不抢占业务 socket、不清空用户输入、不重置本地 `SessionStore` 的草稿；新直连若未通过握手/身份/元数据检查，直接丢弃预备连接，原 Relay 连接不受影响。

**平台当前实现差异（契约偏好 ≠ 两端已具备相同自动发现能力）**：

- **iOS 当前仅经 `OriginFailover` 使用配置的 LAN 直连候选**：冷拨与故障切换只走 `BridgeClient` 的 `basePair: OriginFailover` 与 `FailoverWalk`（`orderedTargets` 把配置的 `lan` 放在最前，其后是 `relay` 与可选 `secondaryRelay`；若没有独立 `lan` 且主 `origin` 本身是本地直连地址，则该主地址以 `.lan` 角色排在最前）。iOS 工程内**没有 `RouteSelection` 类型或 `RouteSelection.select` 调用**，也不从 `hello.r.transport.candidates` 或公网 Rendezvous GET 生成直连候选；后台升级 `attemptDirectUpgrade` 只取 `pair.orderedTargets.first(where: { $0.role == .lan })`（即**配置的 LAN 直连候选**）包装成 `RouteCandidate` 交给 `probeDirectCandidate` 探测，并以 `activeRouteTier()` 保持 `tier 0 < tier 3` 升级判定。因此 iOS 在 Relay 保底后可自动升级的目标**目前只有这条配置的 LAN 直连候选**，**没有独立的 `RouteSelection.select` 选路，也没有 tier 1 WAN TCP 的自动升级发现**。
- **Android 才走 `RouteSelection.select`**：`BridgeClient.orderedCandidates()` 合并 `candidateProvider`（`WhaleApplication` 注入的 `RouteSelection.legacyCandidates(directOrigins, relayOrigin, fallbackOrigin)`）与 `learnedCandidates` 后调用 `RouteSelection.select(...).orderedEligible` 决定冷拨顺序与升级探测列表。在 legacy 适配来源中，**tier 1（WAN TCP）候选仅当某个 direct origin 被配置为非 LAN/非回环且 scheme 为 `wss` 的非中继直连地址时**才由 `RouteCandidate.legacyAuto`/`canonicalTier` 映射产生（LAN/回环为 tier 0，官方中继后缀为 tier 3，非中继非 LAN 的明文 `ws` 无 canonical tier 被丢弃）；`RouteSelection` 不会从中继域名或当前 Relay 地址猜测、派生出 tier 1 WAN TCP 地址。`upgradeProbeLoop` 只在 `orderedCandidates()` 中筛选 `tier < activeTier` 的候选，因此**未配置公网 `wss` direct origin 时，Android 实际的后台直连升级目标也只有配置的 tier 0 LAN 候选**。（经 `transport.p2p.v1` 双向能力门控学习的结构化候选同样须进入 `RouteSelection.select` 过滤，但当前 Rendezvous 跨端拉取未接线、`hello.r.transport` 依赖仓外桥实现，见 §12。）

### 8.2 单活业务写入者不变量

`SingleActiveWriter` 指同一客户端逻辑会话在任意时刻最多只有**一个**被授权发出**业务写请求**的连接实例：

```text
WriterLease = {
  connectionGeneration: UInt64,   // 拥有写权的具体 socket 连接
  writerGeneration: UInt64,       // 单调写者任期，每次切换递增
  candidateId: String,
  role: "lan" | "wanTcp" | "wanUdp" | "relay"
}
```

**业务写请求**指会改变宿主会话、任务、审批、提问或运行状态的 `req`，包括但不限于 `session.prompt`、`session.interrupt`、会话/名册写操作、`board.apply`、`session.command`、`approval.resolve`、问题回答等。

**非业务写的握手/引导操作**：`hello`、`ping`/`pong` 心跳，以及仅在 `Live(paired:false)` 显式配对引导流程中使用的 `pair.begin`/`pair.finish`（白名单见 §7.2）。它们在帧发送上经过本连接串行写锁并使用本连接请求 `id` 命名空间与 `connectionGeneration` 标签；但本切片的预备直连升级探测**只发送 `hello`**，不在预备 socket 上预发 `session.list`/`session.snapshot` 等业务请求。

主动升级（路径仍健康时，从较低偏好层切到较高偏好层）必须同时满足模型 `~UpgradeUnsafe(t)` 的四个前置条件，缺一不可：

1. 目标候选在当前目录 epoch 中状态为 `ok` 且**新鲜**（模型 `target_fresh`：候选属于当前已接受的 `generation`，未过期、未回滚、非 `stale`；直连探测已成功且能力匹配）；
2. 升级冷却已结束（`cooldown == 0`）；
3. **没有在途或未核对的业务写**（`pendingWrite == 0`：所有已发出的写都已收到权威响应，或已被上层明确结算/归档为 `unknown` 且不会重放，写账本不处于悬挂未核对态）；
4. 目标路径**严格高于**当前路径偏好（`tier[target] < tier[active]`，即模型 `Pref[t] > Pref[active]`），平层或降级不得作为主动升级触发。

当前活跃路径已经失联/判定死亡时不属于“主动升级”，走故障重连；但无论哪种路径，进入切换后都必须满足 `SingleActiveWriter` 写者围栏。

本契约的切换明确定义为 **reconnect-style migration（重连式迁移）**：新链路先完成探测与 `hello` 鉴权，随后在写入门内原子切唯一业务写者，再复用 Protocol v1 已有的 Gap + `session.snapshot`（含 `session.snapshot.since.v1`）重连恢复机制对齐基线。**不宣称切换前先拉取基线快照，也不新增传输层 `realigning` 状态锁或第二套快照同步协议。**具体顺序与写者围栏如下：

1. **probe + `hello` paired（后台探测不抢占业务）**：旧链路（如 tier 3 Relay）保持 live 继续承载业务写；调度器在独立探测预算内对更高层候选建立新 `/ios/v1` WebSocket 并完成 §7.2 的 `hello` 检查（`proto == 1`、`auth == "paired"`、身份/`bootId`/代次/过期元数据一致、所需能力匹配）。预备连接在成为 writer 前不发送业务写。
2. **提交前复核与写入门内原子切换（唯一线性化点）**：所有 outbound 业务 `req` 都经过串行写入门（写锁 / actor）检查：仅当请求所属连接是当前 `active`、其 `writerActive` 为真且 `request.writerGeneration == currentWriter.writerGeneration` 时才交给 socket。交接事务在提交前与 Z3 `fixed_handoff` 核对同一不变量，并在写入门锁内**一次性完成租约切换**（锁内顺序对应模型 `close_old` → `new_gen == old_gen + 1` → `open_new`）：复核 `active` 仍为旧连接、目标严格更高层、`cooldown` 已结束、目标未过期且 socket 仍开启、`outcome.paired == true` 且 **`pendingWrite == 0`**（无在途业务写）；随后旧连接 `writerActive = false`（`close_old` 撤销旧租约）、新连接 `writerActive = true` 且 `writerGeneration = old + 1`（`open_new` 发布新租约）、`active` 指针切到新连接，同时设置升级冷却。**租约切换本身不等待新连接上的快照响应，全程不释放写入门锁，因此不存在两个 socket 同时被授权写业务的时刻。**任何拿着旧 `writerGeneration` 晚到的业务写在写入门处即被拒绝为本地未发送（`not_sent`），绝不落到新 socket 或偷偷写回旧 socket。
3. **锁外旧物理 socket 退场与状态发布**：提交完成后才在写入门锁外关闭/取消旧 socket（如 Android `old.socket.close(1000, "route upgraded")`、iOS 取消 `oldSocket` 与旧 reader）并清理旧 watchdog/reader；新连接发布 `_hello`、`_hostCapabilities`、`_route` 与 `LinkState.Live(paired)`，启动新连接看门狗。旧 socket 可能尚未完成 WebSocket close 握手，但它已不再持有 `writerActive` 且不是 `active`，其迟到回调与事件按 `connectionGeneration` 隔离（见 §8.4）。任意时刻被授权的业务 `openWriters` 计数不超过 1。
4. **复用现有 Gap + `snapshot.since` 重连恢复（切换后执行）**：新连接接管 `active` 后，客户端立即复用既有重连/丢帧对齐入口，而不是新造迁移同步流程：
   - 向状态层发出 `Gap` 信号（Android 实现发送 `BridgeSignal.Gap(expected = 1L, received = 0L)` 并附 `route upgraded` Notice；iOS 实现重置 `sequence` 后发出 `.gap(expected: 1, received: 1)`）。新 socket 的事件 `seq` 由它自己的 `SeqTracker` 从 1 起独立跟踪。
   - 既有 `SessionStore` / `TranscriptController` 收到 `Gap` 或重连事件后调用既有 `realign("gap")` / `loadSnapshot`：当宿主公告 `session.snapshot.since.v1`、本地持有可续传基线 `held.seq` 且当前没有重叠的快照加载（`wasAligning == false`）时，用 `session.snapshot` 的 `since` 游标做增量对齐；若无基线、无该能力、存在重叠加载或增量返回不可续传（`reset`/`mode` 非 `since`），按既有规则回退拉取整窗 `session.snapshot` 基线。
   - 基线恢复期间沿用既有重连对齐状态（例如 `TranscriptController` 既有的 `aligning` 加载标记、`socketEpoch` 与快照加载代次核对——已关闭 socket 或过期代次的迟到快照响应直接丢弃），**这不是新增的传输切换锁，也不阻塞写入门对 `not_sent` 的判定**。UI 在新基线落地前继续遵循既有重连期的显示与输入门控语义。
5. **单事务串行提交**：同一时刻最多只有一个交接事务在写入门内提交；提交前的 settle 窗口（实现如 `handoverSettleMillis`）里若旧连接断开、网络代次变化或收到更高层候选，提交复核会失败并清理未提交的预备 socket（`cleanup(target)`），回到正常重选/重连流程，绝不交错提交两个 handover。

### 8.3 未知写绝不重放

连接的写帧成功、收到单次 `res`、以及宿主业务状态最终生效是三件不同的事；反过来，**在响应回来前断线**既可能意味着请求没到达，也可能意味着请求已经生效但响应丢在路上。因此跨连接重发一个结果未知的写天然可能重复执行。

本契约把请求结果明确分成三类（与 [既有动作安全分层记录](../.agents/notes/implemented/architecture/2026-11-06-intent-safety-tiers-and-readback-receipts.md) 的 `not_sent` / `unknown` / `completed` 原则一致）：

| 状态 | 判据 | 换路/重连时的处理 |
|---|---|---|
| `not_sent` | 在串行写入门检查前/切换围栏时已失败（如旧代次租约或 `writerActive == false` 被写入门拒绝）、候选未 ready、未连接本地即拒，或 `socket.send` 明确同步返回未接受且帧从未交给 socket 发送 | 已证明未发给宿主：**只有 `not_sent` 可由上层/重连补发策略补发**（仍是当前用户意图时按既有重连/队列策略作为补发项发出，幂等键沿用该方法既有规则）；传输层切换本身不替用户偷偷生成新业务写 |
| `unknown` | 写帧已交给 socket/传输层（`socket.send` 已接受）、发送超时、或写入门交出所有权后 socket 断开/切换，且在截止前未收到该请求权威 `res` | **已发送未知写绝不自动重放到新直连或 Relay**；标记结果未知（实现计数如 `unknownWriteCount` / `unknownWritesCounter`），必要时只做只读回读（如重拉 `session.list` / 基线）辅助用户判断，把是否再操作的决定留给上层/用户 |
| `completed` / 明确拒绝 | 收到该请求匹配 `id` 的权威 `res`（`ok:true` 或明确业务错误 `ok:false`） | 按响应结算；若只是可重试的明确传输前拒绝且协议方法自身定义了安全语义，按该方法既有规则处理，不因换路机制隐式重放 |

为什么 `requestId` 不能当成传输层盲重放许可证：

- [protocol-v1 §2](./protocol-v1.md#2-方法集) 的 `session.prompt` `requestId` 是在**同一会话**内的幂等键，但传输层仍须先证明第一次请求确实没执行过才能安全自动重放——网络超时证明不了这一点；上层明确发起的新一次用户意图则按业务规则生成/使用相应键。
- [protocol-v1 §12](./protocol-v1.md#12-任务看板扩展) 的 `board.apply` `requestId` 幂等作用域明确是**本连接**：换一条 WebSocket 后，同样的 `requestId` 在新连接上可能被当成新请求再执行一次。
- `session.interrupt`、`approval.resolve`、问题回答等写操作也不因跨 socket 重发而天然无副作用（例如旧回合已结束后误打断用户刚发起的新回合，或重复提交决策产生歧义）。

因此边界非常明确：**已交给 socket 且未收到权威响应的业务写（`unknown`）一律不跨连接自动重放**；传输层主动升级本身也先用 `pendingWrite == 0` 避免带着在途写切链，若故障断链导致写落入 `unknown`，也只能结算为未知、绝不靠切换补发。只有被写入门在交给 socket 之前拦下（`not_sent`）的请求，才允许由上层按既有重连策略补发。只读请求（如 `session.list`、基线快照）在断线/切换后可以在新连接上用新 `id` 重新发出，但重发的是读，不是写。除非将来某个方法单独冻结了跨连接幂等键与作用域契约（当前没有），不得为 `unknown` 写破例。

### 8.4 迟到响应、旧事件与切换后基线恢复

- **pending 请求与连接实例绑定**：每个 pending 请求记录所属 `SocketConnection` 与 `connectionGeneration`（Android `PendingRequest.connection`，iOS 按连接代次与请求集合核对）；`res` 只能结算同一条连接上那个 `id` 的 pending 项。旧连接在关闭过程中若返回迟到 `res`（例如 iOS 提交切换时用 `failAllPending` 先结算旧 pending），绝不在新 socket 上触发自动重发；若未来某实现在宽限窗内收到旧连接迟到 `res`，也只可更新原请求的本地账本，绝不重放到新链路。
- **旧事件隔离**：Android 分发事件时检查 `if (active !== connection) return`，iOS 检查接收循环的 `generation == connectionGeneration` 并在切换时 `sequence.reset()`；切换提交后旧连接到达的 `ev` 一律丢弃，不会混进新链路基线，也不会把旧 `seq` 当成新链路的 Gap。
- **新连接基线恢复即现有重连恢复**：新 socket 的 `SeqTracker` 从初始状态开始（首帧前 `lastSeq = 0`），切换后立即发出的 `Gap` 信号走与断线重连完全相同的 `realign` / `loadSnapshot` 路径；满足 `session.snapshot.since.v1` 条件时用 `since` 游标，不可续传时回退整窗快照。快照加载过程用 `socketEpoch` 与 `snapshotGen` 丢弃旧 socket 或过期代次的迟到响应，基线落地时按现有快照替换/增量合并语义更新 UI，不额外引入“切换前预拉快照 + 双缓冲原子换基线”的未实现承诺。
- **旧 Relay 在提交前断开**：写入门内的提交复核发现 `active !== current` 或旧 socket 已 `closed` 即返回 `committed = false`，清理未提交目标 socket（`cleanup(target)`）并退出本次 handover，由外层 `connectionLoop` 按 `ReconnectPolicy` 重选/重连；未发出的请求按 `not_sent` 处理，已发出未响应的按 `unknown` 处理。
- **旧 Relay 在提交后断开**：租约已原子切到新直连，旧 socket 的关闭/断开事件因 `event.connection !== current`（或 `active !== connection`）被忽略，不再触发整链断线；新连接继续完成 Gap + `snapshot.since` 基线恢复。若新连接自己在恢复完成前也断开，则按普通故障进入正常重连/重选（优先直连，最后回 Relay），已发出的未知写仍按 §8.3 处理。

---

## 9. 旧格式与旧对端兼容降级

### 9.1 四种互操作矩阵

| 客户端 \ 宿主 | 新宿主（公告 `transport.p2p.v1`） | 旧宿主（无该能力 / 无 `capabilities` 键） |
|---|---|---|
| 新客户端且发送 `transport.p2p.v1` | 双向能力交集成立后采纳结构化签名候选与 `hello.r.transport` 快照、启用结构化直连分层选路、Relay 后升级与 `SingleActiveWriter` | **不采纳**结构化签名候选或 `hello.r.transport`，不发送未知传输方法；但本地 legacy `url`/`origin` 适配候选仍按 **LAN/direct 优先、Relay 最后保底**选路（不要求 `transport.p2p.v1`，**不是** Relay 优先回退） |
| 旧客户端（`hello.cap` 不含新名） | 新宿主继续服务既有业务方法；旧客户端即使看到 `hello.r.transport` 也忽略，保持自己的历史连接逻辑 | 逐字保持 Protocol v1 原行为 |

补充规则：

- 新客户端即使走纯结构化 Rendezvous 候选，直接候选握手也仍须完成 `hello`；若该端不返回 `transport.p2p.v1`，非 legacy 结构化候选会被丢弃（`PathCandidateException("transport.p2p.v1 not negotiated")`）。而本地 legacy 直连候选（`source == "legacy"` 且无 `hostIdentity` 绑定）即使连接的是未公告 `transport.p2p.v1` 的旧桥，也可作为普通直连候选使用：只需完成 `hello` 且 `auth == "paired"`（升级探测同样只发 `hello`），并遵守同一时刻只有一个业务 writer、切换后 Gap + 基线恢复与未知写不重放规则。
- 新宿主收到不含 `transport.p2p.v1` 的 `hello.cap` 时，不得强制要求客户端提供候选列表、网络代次或 `hostIdentity` 签名字段。

### 9.2 旧地址格式映射（旧格式降级）

仓库中大量既有数据只有两个字符串：`url`（局域网/配对 origin，持久化为 `WhaleOrigin`）与 `origin`（中继地址，持久化为 `WhaleRelayOrigin`），或单纯的字符串 origin 列表。下面的候选映射规则对应 `RouteCandidate.legacyAuto` / `canonicalTier` 与 Android `RouteSelection.legacyCandidates` 的非线上序列化本地视图；**平台运行时是否消费这套列表并不相同**（iOS 运行时仍走 `OriginFailover`，见第 1、7 条与 §8.1）：

1. 旧 `url`（如 `ws://192.168.31.220:50813`）：在 `RouteCandidate.legacyAuto` 映射下解析为 `ws`/`wss` origin——合法私网/链路本地或回环地址映射为 tier 0 LAN/本地 `host` 候选（`transport=tcp`、`carrier=websocket`、`tcpMode=passive`；回环默认还受 `allowLoopback` 门控）；非 LAN 公网地址仅在 `wss` 时映射为 tier 1 WAN TCP 候选。**在 Android 上**，只有该 origin 出现在配置的 direct origin 列表（`directOrigins`）或回退 `origin` 被当作直连地址时，才经 `legacyCandidates` 进入 `RouteSelection.select`。**在 iOS 上**，该 `url` 当前只作为 `OriginFailover` 的 `lan`（或本地直连主 `origin`）使用，不因为上述 `RouteCandidate` 映射规则而自动生成 tier 1 WAN TCP 升级目标。
2. 旧 `origin`（中继 `wss://...`）：映射为 tier 3 `relay` 候选（`candidateType=relay`、`addressFamily=any`、`transport=tcp`、`carrier=websocket`、`tcpMode=passive`）。
3. 旧二维码 JSON `{token, url, origin?, expiresAt?}`：继续先读取既有 token 与字段完成配对；派生出的本地候选打上内部 `source = "legacy"`（实现 `RouteCandidate.legacyAuto` / `legacyDirect` / `legacyRelay` 统一置 `source = "legacy"`），本地视图使用 `bundleGeneration = 0`（仅作本地标记，不与正代次快照混比）与本地短 TTL（例如与当次启动/当次网络代次绑定，重启进程或换网后重新验证），**绝不**把本地合成代次或裸字符串塞进线上 v1 签名包发给其他端。
   - 若 `origin` 是已知官方中继主机名（`RelaySuffixes`：`.relay.chatwithai.icu` 或 `.dsh-market.com` 后缀且前缀恰为 16 位小写字母数字），`legacyAuto` 判为 tier 3 `relay`；其它非中继地址按地址范围判 tier 0（LAN/回环本地上下文）或 tier 1（非 LAN `wss`）。
4. 旧地址里含 `?token=...` 的历史 URL：仅在精确复现旧连接的兼容分支内部按原样使用；解析候选 `origin` 时必须剥离或拒绝含凭据查询串，禁止把 query token 抄入候选台账、Rendezvous 包或日志。
5. §37.7 旧的中继后缀派生规则（只允许 `relay.chatwithai.icu` / `dsh-market.com` 白名单后缀且 16 位 ID 严格匹配）在**旧模式**下继续只用于派生 tier 3 Relay 候选；新契约绝不根据一个中继域名猜测宿主公网 IP 或伪造直连候选。
6. 若结构化候选包里 `version` 不是 1、缺少必需键、出现无法识别的 `AddressFamily`/`CandidateType`/`Transport`/`Carrier`/`TCPMode` 枚举，或 `tier` 与重算不符：跳过异常候选；若因此没有可用新候选，则平滑回退到已保存的旧 `url` / `origin` 适配候选（仍按下面的直连优先顺序），而不是抛致命异常把遥控器卡死。
7. **legacy 适配层的默认顺序与平台落地边界（核心不变量）**：在纯契约与 **Android 运行时**中，`source == "legacy"` 的候选与结构化候选进入同一个 `RouteSelection.select` 后按 `tier` 升序排列（LAN 0 → WAN TCP 1 → WAN UDP 2 → Relay 3），同层再按 `priority`、当前 active、同层 preferred、RTT 与 `candidateId` 决定；Android 的 `legacyCandidates(directOrigins, relayOrigin, fallbackOrigin)` 按“直连列表 + 回退直连在前、relayOrigin 在后”合并去重后送入 `RouteSelection.select`。**iOS 当前运行时例外（如实边界）**：iOS 的连接循环不经 `RouteSelection.select`（代码库无 `RouteSelection`），而是经 `OriginFailover`/`FailoverWalk` 只使用配置的 LAN 直连候选（`orderedTargets` 中 `lan` 排在 `relay`/`secondaryRelay` 前）与 Relay；`RouteCandidate.legacyDirect` 在 iOS 仅用于给当前活跃直连地址或这一个配置 LAN 升级目标标注 tier/元数据，不构成独立的 `RouteSelection.select` 或 tier 1 自动升级发现。两端的 legacy 候选都**不要求 `transport.p2p.v1`**：Android `RouteSelection` 只对 `source != "legacy"` 检查 `CAPABILITY_NOT_INTERSECTED`，Android `performHandshake` 也只对 `source != "legacy"` 强制要求 `transport.p2p.v1`（升级交接复核 `hasRequiredP2pCapability` 额外豁免 `source == "legacy"` 且 `hostIdentity == null` 的候选；iOS `probeDirectCandidate` 对 legacy 目标只校验 `proto == 1`、`auth == "paired"` 与可选 `hostIdentity` 一致）。**因此旧桥/无能力交集时的路径仍是“已配置直连优先、Relay 最后”，绝不是“Relay 优先”。**
8. **`transport.p2p.v1` 真正门控的对象**：仅门控三类行为——(a) 非 legacy 结构化候选参与新契约选路（Android `RouteSelection.select`）；(b) 学习/采纳带内 `hello.r.transport` 快照（Android `BridgeClient.maybeLearnTransport` 要求 `paired == true` 且 `capabilities` 含 `transport.p2p.v1`，并核对 `hostIdentity` 绑定与 `(bootId, generation)` 严格前进；iOS 当前未实现该学习逻辑）；(c) 非 legacy 结构化候选的直连握手能力确认。legacy `url`/`origin` 候选的本地直连优先选路（iOS 经 `OriginFailover`、Android 经 `RouteSelection.select`）不在此列。

### 9.3 与 §37.7 / §37.8 的关系

- **默认候选优先级取代（覆盖 legacy 适配候选）**：在采用本自适应路由的客户端路由表上，默认顺序为 LAN(0) → WAN TCP(1) → WAN UDP(2，若真实实现) → Relay(3)，取代 §37.7 的“自建中继 → 另一后缀中继 → 局域网”默认顺序。这一取代**既适用于完成 `transport.p2p.v1` 双向能力交集后的结构化候选，也适用于不要求能力交集的本地 legacy `url`/`origin` 适配候选**。未纳入本自适应候选列表的历史旧版客户端/非自适应旧路径仍保持原行为，但**本客户端连接旧桥时不回退到 §37.7 的中继优先**，而是继续已配置直连优先、Relay 最后。其中 iOS 当前属于未接入 `RouteSelection.select` 的路径：保持 `OriginFailover` 的“配置 LAN 直连 → Relay/secondaryRelay”顺序，不做 tier 1 自动升级发现；Android 自适应路径才走 `RouteSelection.select` 的完整 tier 排序。
- **凭据与故障分类保留**：§37.7 的地址类故障才切下一候选、凭据类拒绝不盲目切换、中继后缀准入与公告归属宿主校验等原则继续适用。
- **§37.8 冷启动自造纪元的适用收窄**：只要客户端已按本契约在自适应路由表上工作（无论当前 live 的是结构化中继候选还是 legacy 适配中继候选），当当前 Relay 连接已经 `paired` live 时，不再为了“默认首选自建中继/其它后缀中继”去拆链自造纪元重拨，而是保持当前连接承载业务，按 §8 在后台探测更高层直连并以 reconnect-style migration 切换；§37.8 原文仅继续约束不走本自适应调度的旧客户端路径。
- **显式调试覆盖保留**：`-WhaleOrigin` / `DSH_REMOTE_ORIGIN` 不触发自动路由改写，也不触发后台升级切走。

---

## 10. 安全与隐私核对清单

1. **令牌边界**：`deviceToken`、bootstrap token、中继 Grant、Rendezvous 读取 token 绝不进 `origin`、候选包签名明文业务字段之外的日志、崩溃报告或分析事件。候选包中也不放 `deviceToken`。
2. **TLS 不降级**：WAN 直连强制 `wss`；HTTPS Rendezvous 强制证书验证；禁止为了“打洞成功率高”设置信任所有证书的回调。
3. **密钥与签名**：宿主签名私钥只存宿主侧安全存储/受保护文件，不进仓、不进客户端、不发给 Rendezvous；`sig` 固定 64 字节 `r||s`，验签先查长度再调用密码库。
4. **重放与回滚**：候选包有短期 TTL、`nonce`、单调 `generation` 与 `(hostIdentity, bootId)` 域；旧包即使签名真实也不能无限期复活。
5. **地址与 SSRF 防护**：候选只走白名单 scheme 与固定 `/ios/v1`；拒绝带 userinfo、重定向到不同 authority 的隐式切换、非法端口和 `file` 等 scheme；不根据远端返回的任意 URL 去访问内网管理接口。
6. **隐私最小化**：Rendezvous 响应与存储不收集通讯录、会话标题、消息正文或设备长期令牌；运维日志最多记录 `hostIdentity` 短前缀、代次、候选数量和结果码，不打印完整候选列表与鉴权头。
7. **无受限传输依赖**：客户端构建产物不链接 Tailscale、VPN 客户端库或包隧道框架；直连失败走 Relay 保底，不靠引入受限网络框架换可达性。

---

## 11. 不变量、形式化与测试判据

本契约的可验证性质分为纯规则性质、本地双端集成性质与模型检查性质。验收时必须引用真实命令结果，不得把规格文字写成已通过的测试数字。

### 11.1 核心不变量

- **INV-1（单一业务写者）**：任意可达状态下至多存在一个有效 `WriterLease`；任意业务 `req` 发送时其 `writerGeneration` 等于当前租约代次。
- **INV-2（切换线性化）**：从旧 writer 切换到新 writer 期间，不存在一个时刻让两个 socket 都被授权发出新业务写；切换围栏后旧代次新业务写恒被本地拒绝。
- **INV-3（未知写不重放）**：一条业务写一旦进入 `unknown`，后续任意断线、Relay→LAN 升级、LAN→Relay 回退或 `bootId`/`generation` 变化都不会自动生成一条内容相同的重发写帧。
- **INV-4（过期/旧代不新拨）**：`expiresAt` 过期、`generation` 回退或 `bootId` 已被替换的快照不会成为新拨号来源。
- **INV-5（能力诚实）**：`transport.quic.v1`、`transport.nat-hole-punch.v1` 在未实现时永不出现在 `hello` 或候选包能力数组中；缺少 `transport.p2p.v1` 能力交集不会启用结构化签名候选或带内快照控制面，但不会关闭 legacy 本地适配候选的直连优先、Relay 最后选路。
- **INV-6（层级偏好 / `DirectBeforeRelay` 与 `UDPNotStarved`）**：当任一高质量直连候选已经验证为 `ok` 时禁止选 Relay（`DirectBeforeRelay`）；当 LAN 与 WAN TCP 均未就绪而未来真实实现的 UDP 已验证为 `ok` 时，Relay 不得压过 UDP（`UDPNotStarved`——这是通用策略性质，不声明当前已实现 UDP/QUIC）。冷启动/新拨号在可尝试集合非空时首选集合中的最小 `tier`。
- **INV-7（旧代回调与陈旧候选隔离 / `NoStaleCandidate`）**：活跃写者路径与写者租约必须处于当前目录 epoch 的 `ok` 状态且 `writer.connectionGeneration == currentConnGen`；目录 epoch 前进后旧 `stale` 候选和旧租约不能继续发业务写，携带旧 `networkGeneration` 或旧 `connectionGeneration` 的迟到回调不能改写活跃候选。
- **INV-8（变更不重复派发 / `NoDuplicateMutation` 与 `StableUpgrade`）**：同一个 mutation/业务写意图 ID 最多被实际派发一次（`sentCount[m] <= 1`），绝不靠重放消除不确定性；主动升级只在目标 `ok`、冷却归零、无未核对写且严格更高偏好时发生（`StableUpgrade`）。

### 11.2 验证分层

| 层级 | 应验证内容 | 可证明什么 / 不能证明什么 |
|---|---|---|
| 纯值类型与属性测试 | 候选编解码、规范 `tier` 重算、稳定 `candidateId`、签名 canonical 字节、代次回滚/等价冲突、TTL 边界、旧字符串 URL 映射、能力交集、Selection 排序确定性 | 证明纯函数与模型输入空间性质；不证明真实网络可达 |
| 状态机与形式化模型（[PeerRouteSelection.tla](../formal/tla/PeerRouteSelection.tla) 与 [verify_peer_route_selection.py](../formal/z3/verify_peer_route_selection.py)，入口 `formal/run.sh`） | 并发探测 + Relay 在线 + 目录 epoch 刷新 + 切换交错 + 旧回调迟到 + 断线发生在写入前后的状态机模型（含 `current` 反例模式与 `fixed` 目标模式）；`bash formal/run.sh` 复跑（工具路径按环境变量配置） | 在模型抽象与有界常量内检查安全不变量；不替代真实 NAT/设备实验 |
| 本地双端 WebSocket 切片集成 | 宿主测试监听端与客户端拨号端走真实 WebSocket `/ios/v1`、`Authorization` Bearer、`hello`、鉴权失败、能力有无、过期代次、Relay→Direct reconnect-style 升级（原子 writer 切换 + Gap 触发快照恢复）、`Live(paired:false)` 配对白名单与旧连接迟到响应 | 证明本机真实 socket 与协议状态机垂直闭环；不等于公网 NAT 环境已打通 |
| 最小 Rendezvous 集成 | `X-Relay-Lease-Id` + Bearer lease secret 发布与租约绑定/释放失效、`X-Rendezvous-Read-Token` 自带与轮换、首次/轮换回明文而刷新不回明文、GET 仅认 Bearer read token（查询串拒绝）、令牌过期 401/快照过期 404、超尺寸/超数量、幂等重发/等价冲突/代次回退/nonce 重放、限流桶扣费顺序（非绑定租约/坏 token 不耗 host 桶）与 `observed` 不污染签名候选 | 证明本仓服务端鉴权与有界存储逻辑，以及“发布方持 token 自读”的单端闭环；**不等于 readToken 已下发给真实配对客户端形成跨端闭环，也不等于生产公网部署已验收** |
| 结构门禁 | `bash scripts/check-structure.sh`（或 `make structure`） | 校验 Note 格式与文档相对链接 |

---

## 12. 明确未验收边界

以下事项**不在本仓本次交付的证明范围内**，任何 README、日志、UI 文案或验收总结都不得写成“已支持/已验收”：

1. **QUIC 与 tier 2 实际选路**：当前没有 QUIC 客户端/宿主数据面，`transport=udp, carrier=quic` 只是契约前向兼容形状；tier 2 在实际运行中应为空且不可公告。
2. **真实 NAT 打洞**：TCP 同时打开、UDP NAT 打洞、NAT 行为探测（endpoint-independent mapping/filtering 等）、CGNAT 穿透、对称 NAT 穿透、NAT hairpin 与端口生命周期保活均未实现或未做真实网关验证。交换 `host` / `server-reflexive` 候选不等于打洞。
3. **仓外宿主桥 `dsh-remote-bridge`**：宿主参考实现在 `dsh-web` 仓（`packages/dsh-remote-bridge`，`local1` 上 `/home/zcl/code/dsh-web` 回环 `8099`），不在本仓。本仓交付不意味着该外部桥已经：
   - 在真实监听端口提供并公告 `transport.p2p.v1`；
   - 返回 `hello.r.transport`、持久或轮换宿主签名密钥并生成签名候选包；
   - 支持生产环境的最小 Rendezvous 发布与读取鉴权。
   在上述外部能力真实部署并通过互操作测试前，客户端连接 `local1` 或既有公网桥应按 §9 降级到本地 legacy 适配路径（已配置直连优先、Relay 保底，而非 §37.7 的 Relay 优先）。
4. **真机与真实网络迁移**：物理 iPhone 17 上的 Wi-Fi↔蜂窝切换、锁屏/回前台冷窗口、局域网权限弹窗、真实家庭路由与公网 IPv6 直连、Android 真机端到端迁移，以及真实公网中继与直连并发切换下的丢包/延迟表现，均需独立真机证据；本机回环或模拟 NAT 测试不得替代。
5. **Rendezvous 跨端下发与手机端拉取闭环**：当前 `readToken` 只经已认证 PUT 的 200 响应交给发布方。把 `readToken` 经可信配对引导或加密配对 vault 安全下发给真实已配对客户端、以及真实手机客户端持该 token 对 Rendezvous 做 `GET` 拉取并驱动跨端直连的端到端链路**尚未接线**；`accountservice` 会话 JWT 直读通道、跨进程重启持久化与多副本共享也均未实现。
6. **既有中继权限与准入规则**：本文只规定技术路由优先级与中继作为最后保底的行为；既有服务端权限与租约准入契约仍归 [Remote Protocol v1](./protocol-v1.md) 与账号服务文档，本文不作变更。
7. **平台选路范围与后台升级 `auth != paired` 目标清理缺口**：iOS 当前只经 `OriginFailover` 使用配置的 LAN 直连与 Relay 地址（无 `RouteSelection.select`，也无 tier 1 WAN TCP 自动升级发现），不能把 Android 的 `RouteSelection.select` 行为写成双端运行时已一致；后台升级探测遇到 `hello` `auth != "paired"` 时两端当前只关闭探测 socket 并结束本轮，**将该目标从候选池/持久直连地址中清理或记入凭据失败集合以阻止后续周期重探留待下一轮实现**（见 §7.3）。

---

## 13. 参考与决策记录

- [protocol-v1](./protocol-v1.md)：冻结信封、`/ios/v1`、能力公告与 §41 兼容入口。
- [2026-10-25 中继优先决策记录](../.agents/notes/implemented/architecture/2026-10-25-relay-first-addresses-and-failover.md)：被本次新优先级部分取代的旧默认顺序，以及继续保留的故障分类、8 s 拨号预算与启动参数优先原则。
- [2026-11-06 动作安全分层与未知结果不重放记录](../.agents/notes/implemented/architecture/2026-11-06-intent-safety-tiers-and-readback-receipts.md)。
- [2026-12-25 P2P 传输基础架构决策记录](../.agents/notes/implemented/architecture/2026-12-25-p2p-transport-foundation.md)。
- [PeerRouteSelection.tla](../formal/tla/PeerRouteSelection.tla) 与 [verify_peer_route_selection.py](../formal/z3/verify_peer_route_selection.py)：选路、单活写入交接、代次新鲜度与变更去重的 TLA+/Z3 模型；复跑入口 `formal/run.sh`（见 [formal/](../formal/)）。