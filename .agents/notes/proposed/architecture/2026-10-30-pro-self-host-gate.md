# Agent Note: Pro 自建服务器的授权闸门

Status: proposed

## Problem

产品规则已定：Plus 走官方实例，只有最高档 Pro 允许用户自建服务器。仓库现状对这条规则没有任何技术表达——任何人拿到部署包都能起一份服务，档位只在服务条款与定价页上存在。

要设计之前必须先承认四条现状事实，它们决定了「闸门」这个词能指什么：

1. **自建实例是完整对等实现，不是瘦客户端。** [Server/README.md](../../../../Server/README.md) 的「自托管运行」写明同一份 `src/` 在 Linux 上跑，env 与 Worker 逐字段同名，首次启动自动建库并应用 [Server/migrations/](../../../../Server/migrations/) 下的全部迁移。自建实例自己就能建账号、发会话、验 App Store 通知——它不服从官方，它是一份副本。
2. **源码都在仓库里。** 任何写进实例里的检查，第一道防线都是「用户不去改那一行」。技术强度必须按这个前提诚实地写，不能按「客户端不可信所以我们用服务端裁决」那套说法照搬。
3. **官方侧已有「谁是不是 Pro」的唯一真值。** [Server/go/internal/store/store.go](../../../../Server/go/internal/store/store.go) 的 `entitlements(user_id, tier, source, expires_at, trial_consumed_at, updated_at)` 是唯一事实，`recomputeEntitlement` 只把 `status IN ('active','billing_retry','grace_period')` 且未过期的订阅计入，[Server/go/internal/api/appstorenotify.go](../../../../Server/go/internal/api/appstorenotify.go) 把 `REFUND` 映成 `refunded` 后立刻重算；`source='admin'` 的手工授予不回落。
4. **App 侧只显示结论，不自己算权益。** [Remote/Sources/RemoteKit/Account/AccountAPI.swift](../../../../ios/Sources/RemoteKit/Account/AccountAPI.swift) 的 `Entitlement` 只有 `{tier, source, trialEndsAt, expiresAt}` 四个字段；[docs/legal/terms-of-service.md](../../../../docs/legal/terms-of-service.md) §3 中文段落同时承诺「差别由服务端裁决，App 从不自己算权益」。任何把 Pro 判定搬进客户端的方案都会撞上这句已公开的条款。

所以真正要回答的不是「怎么防止盗用」——防不住——而是：把授权放在哪一层，它才**可撤销、可解释、并且不会把自建用户自己的遥控绑在官方实例的存活上**。

### 闸门的两种可能落点

自建实例提供的每一分能力都来自用户自己的机器。官方没有任何「开关」能停掉别人机器上的进程，除了两样东西：

- 许可证本身（授权事实的载体）；
- 未来可能存在的官方托管能力（推送中继、云备份、多席位目录）。

于是闸门只有两种语义，必须先选一个，后面所有结构都由它推出：

- **硬闸**：无许可证的实例拒绝启动，或拒绝服务遥控请求。代价是自建 Pro 用户一次配置失误、一次时钟漂移、一次官方故障就把自己的遥控停了；而绕开它的成本仍然是那一行注释。
- **软闸**：实例照常运行，许可证决定它「被授权到哪一步」——未授权时关掉所有依赖官方的能力，并在管理页显式标红，真值仍归条款与定价页。

本文推荐**软闸**，但把「软还是硬」原样交给人在「开放问题」里定，因为它是产品取舍，不是工程取舍。

## Proposal

推荐方案：**官方用一把签名密钥给 Pro 的每个自建实例签发一份许可证文件（离线可验签），实例内置公钥本地判档；在线复核作为可选加强，不是必需路径。**

### 为什么离线签发而不是在线令牌

- **可用性与产品叙事一致。** 条款 §1 中文把账号描述为「只用于三件事——登录、订阅状态、让第二台设备认出你」。在线校验会把官方实例变成自建实例的运行时单点：官方返回 5xx 或线路被墙，Pro 的遥控就停。离线验签把这层依赖降为「只在签发那一刻需要」。
- **复用现有积木，不引入新依赖。** [Server/go/internal/api/jwtverify.go](../../../../Server/go/internal/api/jwtverify.go) 已有 `verifyJwt` / `jwkToKey` / `verifySignedData`（ES256、RS256）与 `signHs256Jwt`；`ACCOUNT_ASSERTION_KEY_JWK` 就是一个 P-256 私钥 JWK。许可证用 compact JWS 表达，standalone 侧的验签代码与官方侧同源。
- **可以做到实例粒度吊销。** 在线 bearer 令牌是字符串，复制到十台机器上官方看不出来；许可证把 `instance_id` 绑进载荷，官方侧按行吊销，粒度到单台实例。
- **它的弱点必须写清：收回是延迟的，不是即时的。** 退款后官方侧 `licenses.status` 立刻变 `revoked`，离线实例要等到 `exp + 宽限期` 才自己判出未授权。如果产品要求「退款即刻失效」，那就只能选在线校验，代价见下一节 B 的落选理由。

### 实例侧的三态模型

纯本地、确定、不联网也能算：

| 状态 | 条件 | licensed | 管理页文案 |
|---|---|---|---|
| valid | `now <= exp` | true | 授权至 `exp` |
| grace | `exp < now <= exp + G` | true | 许可证已到期，宽限至 `exp + G`，请重新签发 |
| expired | `now > exp + G` | false | 未授权：无 Pro 许可证或已过期 |

`G` 是全案唯一一个「拍脑袋」的数字，草案取 30 天，归入开放问题。选三态而不是二态，是为了让「官方挂了/用户忘了续签」与「这个人根本没买」在管理页上是两件事，运营与用户都看得懂。

在线复核（`GET /v1/license/check`）只做一件事：把 `revoked` 与新的 `exp` 提前带给实例。它失败不改变任何状态——不可达时退化成上表，不降级、不写错误页。

### 数据结构草案

官方侧新表（D1 与 standalone 共用同一份迁移，遵循 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) §4 的既有风格）：

```sql
licenses(license_id       TEXT PRIMARY KEY,   -- uuid，同时是许可证 JWS 的 kid
         user_id          TEXT NOT NULL,      -- 归属账号，对应 entitlements.user_id
         instance_id      TEXT NOT NULL,      -- 实例首次启动生成的 128-bit 随机串
         instance_label   TEXT,               -- 展示名，运营用，用户可改
         tier             TEXT NOT NULL,      -- 签发时的档位快照，恒为 'pro'
         issued_at        INTEGER NOT NULL,
         expires_at       INTEGER NOT NULL,
         status           TEXT NOT NULL,      -- active | revoked
         revoked_at       INTEGER,
         revoked_reason   TEXT,               -- refund | expired | admin | user
         last_checked_at  INTEGER,            -- 仅在线复核时更新，可为空
         UNIQUE(user_id, instance_id));
CREATE INDEX idx_licenses_user ON licenses(user_id);
```

逐条理由：

- **`instance_id` 而不是域名**：域名会换，实例标识不该跟着换。实例首次启动生成随机串写进数据卷（`/data/instance-id`），与许可证绑定；同一台机器重装换 id 就要重新签发，这是有意的。
- **`tier` 快照**：许可证是物化产物，签发当时的档位要留下，事后 entitlements 怎么变都不改写历史行。
- **`expires_at` 是签发时的判定，不是订阅的镜像**：`exp = min(entitlements.expires_at, issued_at + 90 天)`；`source='admin'` 没有 `expires_at` 时取 `issued_at + 90 天`。90 天是草案，归入开放问题。
- **`UNIQUE(user_id, instance_id)`** 让同一台实例重复签发是幂等覆盖，而不是长出一堆行。

许可证文件形状（compact JWS，ES256，与 [Server/go/internal/api/jwtverify.go](../../../../Server/go/internal/api/jwtverify.go) 的 `verifyJwt` 同形）：

```json
{ "alg": "ES256", "typ": "whale-license+jws", "kid": "<签发密钥 kid>" }
{ "iss": "https://account.chatwithai.icu",
  "aud": "whale-standalone",
  "sub": "<user_id>",
  "lic": "<license_id>",
  "iid": "<instance_id>",
  "tier": "pro",
  "iat": 1767225600,
  "exp": 1775088000 }
```

`iid` 明文放在载荷里，不哈希：它是随机串不是秘密，实例要能逐字比对，运营要能在日志里认人。

### 端点契约草案

| 方法与路径 | 鉴权 | 请求 | 成功响应 |
|---|---|---|---|
| `POST /v1/license` | 会话令牌 | `{instanceId, instanceLabel?}` | `200 {licenseId, license, expiresAt}`，`license` 为 compact JWS |
| `GET /v1/license` | 会话令牌 | — | `200 {licenseId, instanceId, instanceLabel, status, expiresAt, issuedAt}` 或 `{license: null}` |
| `POST /v1/license/revoke` | 会话令牌 | `{licenseId}` | `204`（换机时用户自助作废） |
| `GET /v1/license/check?licenseId=` | 实例自带许可证 | — | `200 {status, expiresAt}`，实例按需调用 |

错误码沿用既有信封（见 [Server/go/internal/api/server.go](../../../../Server/go/internal/api/server.go) 与 docs 的 §10.8 口径）：

| 码 | HTTP | 含义 | 实例/客户端该做什么 |
|---|---|---|---|
| `unauthorized` | 401 | 会话无效 | 重新登录 |
| `pro_required` | 403 | `rank(tier) < rank("pro")`，含 Plus | 引导升级，不重试 |
| `license_not_found` | 404 | `licenseId` 不属于该账号 | 重新签发 |
| `too_many_instances` | 409 | 同一账号 active 许可证到上限（上限归开放问题） | 吊销旧实例 |
| `rate_limited` | 429 | 既有 `takeRateLimit` | 退避 |

签发端点必须先读权益再签：`loadEntitlement` 后 `rank(tier) < rank("pro")` 直接 403。**不要只读库里的 `entitlements` 行**——它与订阅的时序不一定新鲜；应与 `GET /v1/me` 走同一条 `needsRefresh` / `syncEntitlementFromAppStore` 路径，否则会给一个刚退款的人签出新许可证（见 Risks）。

实例侧 env 增量，三行同步加到 [Server/go/internal/config/config.go](../../../../Server/go/internal/config/config.go) 与 [Server/go/README.md](../../../../Server/go/README.md) 的 `${VAR:-}` 列表：

| 变量 | 语义 |
|---|---|
| `LICENSE_JWS` | 许可证文件正文；空串 = 未授权，实例照跑但 unlicensed |
| `LICENSE_PUBLIC_KEY_JWK` | 验签公钥；空串时用编译进镜像的内置公钥（便于测试覆盖） |
| `INSTANCE_ID` | 实例标识；空串时读 `/data/instance-id`，没有就生成并落盘 |

### 三种情况下的行为

| 情况 | 官方侧 | 自建实例侧 | 依据 |
|---|---|---|---|
| **官方不可达** | 无从投递 | 完全按本地三态判。在线复核失败不改变状态、不写错误、不重试到打扰用户；连续失败只在管理页记一行 `last_checked_at` 不变 | 上表三态模型不依赖网络 |
| **许可证过期** | 行仍是 `active`，只是 `expires_at` 过去了 | `exp` 后进 `grace`，`exp+G` 后进 `expired`。进 `grace` 起管理页常驻提示「重新签发」，签发只需要 App 联网，不需要实例联网 | `G` 归开放问题 |
| **账号被退款** | `REFUND` → `status='refunded'` → `recomputeEntitlement` → `free`；同一钩子里把该 user 所有 `active` 许可证置 `revoked`/`refund` | 调用了在线复核的实例下一次查询即知 `revoked`；纯离线实例在 `exp+G` 之前一直 licensed。**这就是离线方案的可收回时效上限，必须写进条款，不能承诺即时** | `Server/go/internal/api/appstorenotify.go` 的 `statusFor` 与 `recomputeEntitlement` |

### 与现有 `entitlements` 的关系

`licenses` 是 `entitlements` 的**下游物化**，不是第二个事实源：

- 签发读 `entitlements`，不写它；
- `entitlements` 变 `free` 时 `licenses` 跟着吊销，方向只有一个；
- 管理页手工改档（`source='admin'`）按 `recomputeEntitlement` 既有语义不回落，因此也能签发——这一致性要保住，否则运营给的支持账号签不出许可证。

退款/取消订阅的收回分两段，两段都要实现：

1. **官方侧即时**：App Store 通知 → `recompute` → 吊销该 user 的 `active` 许可证；
2. **实例侧延迟**：靠 `exp + G` 自愈，或靠用户/实例主动复核提前。

只做第 1 段会在文档里变成「退款即失效」的谎言，只做第 2 段会让运营失去吊销手段。

## Alternatives considered

### A. 纯政策：不做任何技术闸门

**做法**：部署包照旧，Pro 只写在条款与定价页。

**技术上最诚实，运营上最省事**：没有任何新表、新端点、新密钥，也没有「官方挂了你的实例怎么办」这个问题。它的全部代价在**定价与社区沟通**：一个能自己跑的服务，收费点必须能解释成「支持」而不是「访问权」，否则第一次有人贴出部署截图就会把定价页变成靶子。

**落选理由**：不是技术不行，是它把「Pro 含自建授权」这句话留成了没有载体的空话，运营没有任何手段区分「买了 Pro 的用户」与「随便下的」。它仍然是最便宜的起点，如果产品决定自建本身免费、Pro 只卖官方托管配额，那就应该回退到这一条而不是本文方案。

### B. 许可令牌：长期令牌 + 定期在线校验

**做法**：`POST /v1/license` 发一枚长期 HMAC 令牌（`RELAY_TOKEN_SECRET` 那一套现成），实例每 N 小时回官方校验一次，失败重试，超过宽限拒绝服务。

**它的唯一优势是收回即时**：退款后下一个校验周期就停，粒度能到秒级。这在「有人拿退款窗口白嫖」成为实际问题时是真价值。

**落选理由有三条，按分量排序**：

1. **它把 Pro 自建用户的可用性绑在官方的在线率上。** 官方实例部署在 `https://account.chatwithai.icu`，自建实例在世界各地；这条链路一断，用户的遥控就停——而遥控恰恰是条款承诺「内容根本到不了我们这里」的那部分。用在线校验去管一件完全发生在用户机器上的事，成本与收益不成比例。
2. **它不比离线方案更难绕过。** 校验逻辑在被用户自己掌握的实例里，删掉一个 `if` 就够；「更难破解」在这个前提下是自我安慰。
3. **它多出一整套运维面**：校验周期、重试退避、官方侧按实例的在线状态表、幂等与去重、以及「官方维护窗口期所有人同时重试」的雪崩。离线方案一行都不需要。

如果第 1 条被产品否掉（即「可用性可以牺牲，收回必须即时」），那就选 B，本文的结构里 `licenses` 表与端点契约可以原样复用，只是把 JWS 换成受服务端状态约束的令牌。

### C. 只发一次性激活码（无序签名，服务端查表）

**做法**：签发一段随机串，实例联网查表。

**落选理由**：它同时继承了 B 的在线依赖与比 B 更弱的表达力（不能离线判、不能携带到期时间、不能绑实例标识），没有任何一维更强。列在这里只为说明「不签名」不是「更简单」，而是「功能更少但代价相同」。

## 开放问题（需要人类决策）

以下每一条都会改实现路径，不在设计里替产品拍板。

1. **闸门是软还是硬。** 未授权实例是「照常跑但 unlicensed（并关掉依赖官方的能力）」，还是「拒绝启动/拒绝服务遥控」？挡住的是：Pro 用户遭遇官方故障时的可用性 vs 「收费点看起来像不像真的」。本文推荐软闸，代价是盗用零阻力。
2. **一个 Pro 账号允许几台自建实例。** 1 台 / 3 台 / 不限？挡住的是 `too_many_instances` 的错误码要不要存在，以及「同一份许可证拷到十台机器上」要不要算违约。
3. **许可证有效期与宽限期 `G`。** `exp` 跟随订阅周期（每月重签）还是固定 90 天窗？`G` 取 0 / 30 / 90？挡住的是「一次订阅周期内用户是否需要每月动手重新签发」这个体验问题，以及退款收回的时效上限。
4. **退款后的收回预期写进条款时怎么写。** 允许写「最迟 `exp+G`」还是必须承诺即时？后者强制选在线校验（备选 B）。
5. **条款与定价页要不要改，改成什么。** 现在 [docs/legal/terms-of-service.md](../../../../docs/legal/terms-of-service.md) §3 的档位表只写 Plus/Pro 的官方能力，完全没提自建；`docs/account-and-subscription.md` §5 的权益最小表里 Pro 是「优先支持 + 多席位」。自建授权是新增的第三项权益，需要产品决定它写在哪、要不要动价。
6. **审核与 App Store 的表述风险。** 如果定价页把「自建」列为 Pro 卖点而技术上不拦（软闸），苹果会不会认为这是「应用外可获取的功能」——本文没有能力判断，需要产品/法务确认后再定第 1 条。
7. **App 侧是否要知道「这台自建实例已授权」。** 要在 `GET /v1/me` 加字段（会动已冻结的响应形状），还是只在实例自己的管理页显示？动 `/v1/me` 就要同步改 `AccountAPI.swift` 与契约文档。
8. **密钥管理与轮换。** 根签名密钥放 Cloudflare secret、KMS 还是离线签？旧 `kid` 的接受窗多长？这条挡住的是「一旦泄露，全部已发许可证可被伪造」的处理路径。
9. **自助吊销要不要做在 App 里。** 换机器时用户能不能自己作废旧许可证，还是只能找支持？
10. **未授权状态对遥控本身有没有任何影响。** 如果一丁点都没有，那第 1 条的「软闸」就退化成纯政策（备选 A），需要产品明确接受这个等价关系。

## Acceptance criteria

1. `licenses` 迁移在两条路径上都幂等应用：D1 的 `cf d1 migrations apply` 与自建实例首次启动的自动建库（[Server/README.md](../../../../Server/README.md) 的「首次启动自动建库」）。
2. `POST /v1/license` 对 Pro 返 200 且产出的 JWS 用内置公钥可验；对 Plus 与 Free 返 403 `pro_required`；对刚退款（`status='refunded'`）的账号同样返 403。
3. 实例侧 valid / grace / expired 三态各有一条可复现的验证记录（改 `LICENSE_JWS` 的 `exp` 与系统时钟即可造）。
4. `REFUND` 通知到达后官方侧 `licenses.status` 变 `revoked`，且文档里写的是「实例侧最迟 `exp+G` 收回」而不是「即时」。
5. 管理页能列出某账号的许可证并一键吊销。
6. 未授权实例的行为与条款文字逐条对齐——这一条要求条款先定（开放问题 5）。
7. `make structure` 通过。

**一句话完成判据**：一名 Pro 用户能在 App 里取到许可证、放进自建实例的 `/data` 后管理页显示 licensed，运营能吊销它，而「未授权实例会做什么」与条款里写的那句话逐字一致。

## Risks

- **软闸门对盗用没有技术阻力，条款是唯一约束面。** 如果定价页暗示「Pro 才可自建」而实例照跑，社区会追问「凭什么收费」。这条风险不能靠工程消除，只能靠开放问题 1 与 5 的答案把它显式接受下来。
- **签发端点可能签出过期的许可证。** `loadEntitlement` 只读不重算；`GET /v1/me` 之所以新鲜是因为它多走了一次 `needsRefresh`。签发端点若照抄「只读库」的写法，会给一个刚退款的账号发一张 `exp` 在未来的许可证。实现时必须复用同一条刷新路径。
- **自建实例的时钟不可信。** 只用 `exp`、不用 `nbf`，并允许正向宽限；否则一台时钟偏快的机器会把合法许可证判成未生效。
- **密钥泄露即全量失效且无法召回。** 已发出的许可证无法作废，只能换 `kid` 并等旧窗过期；轮换策略必须在第一条许可证发出之前定好。
- **`/v1/me` 的响应形状已冻结。** 若第 7 个开放问题选了「App 要能看到授权状态」，那是契约变更，需要按 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) 的流程改文档并同步 [Remote/Sources/RemoteKit/Account/AccountAPI.swift](../../../../ios/Sources/RemoteKit/Account/AccountAPI.swift)。
- **`docker-compose.yml` 的环境变量是逐条枚举的。** 漏加 `LICENSE_JWS` 一行，容器里的许可证会静默变成空串，症状是「配了也不生效」。
