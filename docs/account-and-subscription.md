# 账号与订阅 v1 规格

Status: 生效中（2026-10-23 收口）。本文件是**契约**：账号 API、SQLite 表结构、StoreKit 产品与权益规则、配对 vault 格式、iOS 侧接缝类型。
一次变更的取舍理由归 `.agents/notes/`，这里只写双方要对齐的东西。

> 平台范围（2026-12-29）：登录墙、StoreKit 和订阅档位限额适用于 iOS。当前 Android 无需登录即可配对，不接入付费订阅，按构建配置及设备条件可选用 FCM；仅在本地对官方中继限制 2 台，自建中继和纯局域网宿主不限数量，见 [Android 架构 §5](android-architecture.md#5-宿主限额与本地通知)。本地宿主数与云端保险库密文容量、服务端中继授权和流量限制相互独立。§10 的 FCM 用于可选后台推送；§11 的 Play 购买接口只保留服务端兼容契约。

## 1. 范围与硬约束

- **登录墙**：全 App 强制。未登录进不了 `TabView`，只有一个入口 `SignInView`，以 Sign in with Apple 为主，GitHub 由实例能力决定（服务端公开端点 `GET /v1/auth/providers` 下发，拿不到则按仅 Apple 处理 / fail closed），无游客路径、无邮箱密码。**自救扩展（2026-11-02）**：这是对「只有一个入口」的非静默扩展（仍在墙内，且只在失败后出现）。当存储层失败横幅在场时（`account.failure != nil`，由 `SignInServerRow.isOffered` 判定），登录墙在重试键下方、条款上方提供一条次级自救入口（`signin-server`，链接墨色 + 当前账号服务主机名），点开自救表单（`Remote/App/Account/ServerSheet.swift`），支持修改两个服务地址或一键恢复默认地址（`ServiceAddresses.deployment`）并就地清除失败态；无失败时登录墙保持与原规格逐字一致。决策背景与取舍见决策记录 [服务器地址探测与登录墙自救入口](../.agents/notes/implemented/feature/2026-11-02-server-address-probe-and-wall-escape.md)。
- **档位**：Free（免费）/ Plus（$2.99 每月，含 7 天免费试用）/ Pro（$9.99 每月）。权益**由服务端裁决**，客户端只显示结论。
- **云端**：Go 静态二进制 + SQLite。数据（用户、会话、订阅、配对 vault、审计）一律落 VPS 上的 SQLite 文件。
- **不改的东西**：协议 v1 的信封字段、方法名、主题与错误码不改。推送的投递面改由本服务代发（§10），桥只改这一处。宿主对设备的鉴权仍是纯 bearer 令牌（`devices.ts:218` 只比对令牌哈希），所以配对令牌可以搬到另一台设备。
- **配对跨设备**：服务端只存**密文**，密钥（vault key）走 iCloud Keychain，服务端在密码学上解不开。

## 2. 主机名与部署

| 用途 | 位置 |
|---|---|
| API | `https://account.chatwithai.icu`（nginx server_name + certbot 证书，反代至 `127.0.0.1:18787`） |
| 管理页 | `https://account.chatwithai.icu/admin`，ADMIN_TOKEN 鉴权（`x-admin-token` 请求头或 `?token=` 查询参数） |
| 隐私政策 | `https://account.chatwithai.icu/legal/privacy` |
| 服务条款 | `https://account.chatwithai.icu/legal/terms` |
| 健康检查 | `GET /healthz` → `{"ok":true,"rev":"<build>"}` |

账号服务在自建 VPS 上，主机名 `account.chatwithai.icu` 指向该 VPS 的 IP，由 nginx 终止 TLS；账号服务与自建会合点同机（loopback），档位决定传输路径；Cloudflare 中继仍挂在 `*.dsh-market.com`，是 free 的常驻路径与付费档的回落路径。

**App 侧的两个默认值只有一处**：`Remote/Sources/RemoteKit/Account/ServiceAddress.swift` 的 `ServiceEndpoints`（账号服务 `https://account.chatwithai.icu`、团队 hub `https://hub.chatwithai.icu`）。设置页的 Server 组（以及登录墙上的自救表单 `ServerSheet`）可以把两者改成自建实例的地址，规则是 https 裸 origin；改账号服务地址等于换身份源（§7）。

**保存账号服务地址前的探测与审计（2026-11-02 规则）**：
- **触发条件**：仅在账号服务地址**确实变化**时探测（`ServiceSaveGate(before:candidate:).probes` 为真，即 `candidate.accountService != before.accountService`）。地址未变或仅修改团队 hub 时不探测，避免正在使用的可用服务器因瞬时网络抖动被误拒。
- **探测链路与预算**：走既有 `AccountHTTPTransport` 接缝（`ServiceProbe`），超时单次 15s，内部重试上限 1 次（最多发起 2 次请求）。探测完全依赖客户端调用既有公开路由，服务端不提供专用探测接口。
- **判定依据**：以 `GET /v1/auth/providers` 为唯一判据（`ServiceProbeVerdict`）。必须满足：HTTP 状态码为 200，body 为合法 JSON 对象，且 `apple` 或 `github` 字段至少有一个为布尔值（通过 `JSONValue` 严格解码，不把数字 `1` 宽松解析为布尔）；其余情况（非 200、非 JSON、缺少布尔 provider、网络未达）一律判定为非账号服务。
- **健康检查定位**：`GET /healthz` 仅作为失败说明的补充证据（若其返回 200，在错误文案中补充说明主机在线但运行着其他服务），**绝不参与**是否放行的判定。
- **拒绝与强制痕迹**：
  - 探测未通过则返回 `ServiceProbeRefusal`（携带可读失败说明及 `canForce = true`），阻断保存并在 `ACCOUNT` 通道写入日志：`account service refused at <host>: <reason>`。
  - 界面提供一次「仍然使用（Use this address anyway?）」的二次确认（`serviceProbeRefusalAlert` ViewModifier，设置页与登录墙共用）。
  - 用户确认强制保存时，必须在 `ACCOUNT` 通道写入日志：`forced: account service set to <host>, which the probe refused`。
  - 地址写入生效后，在 `APP` 通道写入日志：`account service moved to <origin>; the session it minted was dropped`（若此前未登录则无分号后半句）。
- 决策背景与被否决备选见决策记录 [服务器地址探测与登录墙自救入口](../.agents/notes/implemented/feature/2026-11-02-server-address-probe-and-wall-escape.md)。

## 3. 身份与令牌

`POST /v1/auth/apple`

```json
{ "identityToken": "<Apple identityToken JWT>", "nonce": "<客户端生成的原始 nonce 字符串>" }
```

服务端必须：取 `https://appleid.apple.com/auth/keys` 验 RS256；校验 `iss=https://appleid.apple.com`、`aud=dev.dsh.Whale`、`exp` 未过期、`nonce` 与客户端送来的一致；用 `sub` 认用户。

成功 200：

```json
{
  "sessionToken": "<32 字节随机 bearer，base64url>",
  "expiresAt": 1767225600,
  "user": { "id": "<uuid>", "appAccountToken": "<uuid>", "email": "…@privaterelay.appleid.com", "emailIsPrivate": true, "displayName": "…", "createdAt": 1766000000 },
  "entitlement": { "tier": "plus", "source": "appstore", "trialEndsAt": 1766611200, "expiresAt": 1767225600 },
  "pairingVault": { "updatedAt": 1766000123 },
  "identities": [ { "provider": "apple", "createdAt": 1761897600 } ]
}
```

- **pairingVault 的两种合法形状**：账号已有 vault → 一个只带 updatedAt（epoch 秒数字）的对象；还没有 → 整个字段是 null。**绝不允许**带 updatedAt: null 的对象——客户端的 PairingVaultStamp.updatedAt 是非可选 Date，一个带 null 字段的对象会让整包解码失败（2026-10-23 真机首登就是这么挂的）。同理，任何非可选字段都不得以 null 出现。
- 会话令牌是**不透明 bearer**：SQLite 只存 `sha256(token)`，30 天滑动过期。所有需要登录的路由读 `Authorization: Bearer <token>`。
- 未登录/过期：401 `{"error":"unauthorized"}`；被停用：403 `{"error":"suspended"}`。
- **`user` 对象故意无头像字段**：Apple 凭据（`ASAuthorizationAppleIDCredential`）未开放头像数据，服务端 `users` 表与会话信封也故意不设 `avatar` 字段；客户端直接基于显示名或邮箱渲染首字母圆盘，不读取设备通讯录，服务端零改动。前期调研与 2026-11-18 移除通讯录匹配的决策见 [Apple 登录取头像不可行与通讯录照片默认头像](../.agents/notes/implemented/feature/2026-10-24-apple-signin-self-portrait-avatar.md) 与 [移除通讯录本地头像匹配](../.agents/notes/implemented/simplification/2026-11-18-remove-contacts-avatar-lookup.md)。

### 3.1 GitHub 换取会话

系统账号以 users 表为主体，identities 表作为外部身份依据。GitHub 是登录方式之一，而不是独立身份源；用户通过 GitHub 登录依然认回统一账号实体，会话信封与 Apple 登录相同。

`POST /v1/auth/github`

```json
{ "code": "<GitHub OAuth 授权码>", "redirectUri": "<客户端发起授权时的重定向 URI>",
  "code_verifier": "<可选，RFC 7636 PKCE verifier>" }
```

规则与服务端行为：
- client secret 只保存在服务端环境文件（`GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET`），未配置时直接返回 503 `{"error":"not_configured"}`，不影响 Apple 登录；此 503 判断在限流检查与任何 SQLite 写入之前。
- 限流：独立 bucket（`ip:github:<hash>`），每 IP 每分钟 20 次，与 Apple 登录限流完全隔离。
- 授权码在 GitHub 侧单次有效，服务端向 GitHub 单次兑换，失败不重试；`redirectUri` 原样提交给 GitHub，必须与客户端发起授权时逐字一致。客户端使用 PKCE 时发送 43–128 位 unreserved `code_verifier`，服务端校验后原样转发；未发送时保持旧请求形状。
- 换取 token 后取 `GET /user` 与 `GET /user/emails`。`subject` 取 GitHub 用户数值 id 的十进制字符串；邮箱只认 `/user/emails` 中 `primary` 且 `verified` 的地址，`/user` 的 `email` 与未验证地址不参与任何判重。
- 合并规则（顺序不可换）：(1) `(github, subject)` 命中 identities 已有身份 → 认回该用户登录，更新 `last_seen_at`（账号无邮箱且本次拿到有效邮箱时补齐）；(2) 没命中、但 GitHub 验证主邮箱与既有账号相同（大小写不敏感）→ 不自动合并（改 GitHub 邮箱即可接管含订阅与配对 vault 的账号），返回 409 `{"error":"link_required"}`；(3) 都没命中 → 创建新 user 并在 identities 写入一条 `(github, subject)` 身份行。

成功 200：与 `POST /v1/auth/apple` 同一个会话信封（`sessionToken`、`expiresAt`、`user`、`entitlement`、`pairingVault`、`identities`）：

```json
{
  "sessionToken": "<32 字节随机 bearer，base64url>",
  "expiresAt": 1767225600,
  "user": { "id": "<uuid>", "appAccountToken": "<uuid>", "email": "octocat@example.com", "emailIsPrivate": false, "displayName": "Mona", "createdAt": 1766000000 },
  "entitlement": { "tier": "free", "source": "none", "trialEndsAt": null, "expiresAt": null },
  "pairingVault": null,
  "identities": [ { "provider": "github", "createdAt": 1761897600 } ]
}
```

- 若账号此前已绑定 Apple 并通过 GitHub 登录认回，`identities` 依 `createdAt` 升序同时包含两项（先建立的 `apple` 在前）。

错误码：
- 400 `{"error":"invalid_request"}`：缺 `code` 或 `redirectUri`、字段非字符串或为空，或 `code_verifier` 不符合 RFC 7636；
- 401 `{"error":"unauthorized"}`：GitHub 授权码兑换被拒（含已失效、已被用过、redirectUri 不一致），或用户信息获取失败；
- 403 `{"error":"suspended"}`：目标账号被停用；
- 409 `{"error":"link_required"}`：GitHub 验证主邮箱与已有账号相同，拒绝自动合并，需已有账号在登录后主动绑定；
- 429 `{"error":"rate_limited"}`：超过限流（每 IP 每分钟 20 次）；
- 503 `{"error":"not_configured"}`：服务端环境文件未配置 GitHub client id 或 client secret（`GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET`）。

App 侧接线（2026-10-30）：

- 授权 URL 与上送服务端的 `redirectUri` 是**同一个常量** `whale://auth/github`（`GitHubOAuth.redirectURI`），该 scheme 由 App 的 URL Types 注册；服务端不构造地址、不补默认值，客户端两侧都读这一个值。
- 成功后与 `POST /v1/auth/apple` 走同一条会话建立路径（同一个 keychain 记录、同一个 `entitlement` 入口、同一个计费交接）。
- 三种失败分开写：用户关闭浏览器（不报错）、GitHub 拒绝（`access_denied` 或兑换被拒）、503 未配置——后者的文案说明**该服务器未开启 GitHub 登录**，因为这不是手机上能修的事。
- App 侧 client id 是编译期常量（`GitHubOAuth.clientID`），服务端 env 只用于换 token；实例能力由 `GET /v1/auth/providers` 下发，某个 build 是否开启入口由 `SignInMethods` 结合服务端能力与 build 的 OAuth App 共同判断。

### 3.2 绑定登录方式

已登录用户在当前会话中主动为当前账号绑定新的登录方式（`apple` 或 `github`）。只写 `identities` 身份行，不改 `users` 表的 `email` 与 `display_name`（邮箱是登录时的合并判据，一次绑定不该悄悄改掉它）。绑定或解绑之后，客户端重新取 `/v1/me` 就能看到更新后的 `identities`。

`POST /v1/auth/link`，需登录会话（`Authorization: Bearer <token>`）。

请求体（按 provider 二选一）：
绑定 GitHub：
```json
{ "provider": "github", "code": "<GitHub OAuth 授权码>", "redirectUri": "<重定向 URI>" }
```
绑定 Apple：
```json
{ "provider": "apple", "identityToken": "<Apple identityToken JWT>", "nonce": "<原始 nonce 字符串>" }
```

成功 200：返回 `/v1/me` 会话信封（包含 `user`、`entitlement`、`pairingVault`，不含 `sessionToken`）：

```json
{
  "user": { "id": "<uuid>", "appAccountToken": "<uuid>", "email": "…", "emailIsPrivate": false, "displayName": "…", "createdAt": 1766000000 },
  "entitlement": { "tier": "plus", "source": "appstore", "trialEndsAt": 1766611200, "expiresAt": 1767225600 },
  "pairingVault": { "updatedAt": 1766000123 },
  "identities": [ { "provider": "apple", "createdAt": 1761897600 } ]
}
```

错误码：
- 400 `{"error":"invalid_request"}`：缺参数、格式非法或未知的 provider；
- 401 `{"error":"unauthorized"}`：未提供有效会话，或第三方凭证校验被拒；
- 409 `{"error":"identity_taken"}`：该外部身份已经属于其他账号；
- 409 `{"error":"provider_already_linked"}`：当前账号已绑定该 provider 的另一个身份；
- 503 `{"error":"not_configured"}`：绑定 GitHub 时服务端未配置 GitHub client id 或 secret。

### 3.3 解绑登录方式

从当前账号解绑指定的登录方式。解绑只命中会话本人名下的身份行；拒绝解绑至零种登录方式（保证账号始终可通过至少一种方式登录进门，避免账号因会话过期成为死号）。

`DELETE /v1/auth/link/:provider`（`:provider` 取 `apple` 或 `github`），需登录会话（`Authorization: Bearer <token>`）。

成功 200：返回 `/v1/me` 会话信封（包含 `user`、`entitlement`、`pairingVault`）：

```json
{
  "user": { "id": "<uuid>", "appAccountToken": "<uuid>", "email": "…", "emailIsPrivate": false, "displayName": "…", "createdAt": 1766000000 },
  "entitlement": { "tier": "plus", "source": "appstore", "trialEndsAt": 1766611200, "expiresAt": 1767225600 },
  "pairingVault": { "updatedAt": 1766000123 }
}
```

错误码：
- 400 `{"error":"invalid_request"}`：未知的 provider；
- 401 `{"error":"unauthorized"}`：未提供有效会话；
- 404 `{"error":"not_found"}`：当前账号未绑定该 provider；
- 409 `{"error":"last_identity"}`：该登录方式为当前账号唯一的身份记录，拒绝解绑最后一种登录方式。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/v1/auth/apple` | 换取会话（上面的契约） |
| POST | `/v1/auth/github` | GitHub 换取会话（返回完整会话信封） |
| POST | `/v1/auth/link` | 绑定新的登录方式，返回 200 与 `/v1/me` 信封 |
| DELETE | `/v1/auth/link/:provider` | 解绑指定的登录方式，返回 200 与 `/v1/me` 信封 |
| POST | `/v1/auth/signout` | 撤销当前会话令牌，204 |
| GET | `/v1/me` | `{ user, entitlement, pairingVault, identities }` |
| DELETE | `/v1/account` | 硬删：identities、push_devices、users 行、会话、vault；订阅流水保留但 `user_id` 置 NULL 并写审计。204 |
| POST | `/v1/pairing/vault` | 旧单条槽位上传密文 `{ ciphertext, nonce, keyId }`，204（等价于 hostId 为空串，占 16 条上限之一） |
| GET | `/v1/pairing/vault` | 旧单条槽位读取 `{ ciphertext, nonce, keyId, updatedAt }`；无空 hostId 行则 404 |
| POST | `/v1/pairing/vaults` | 多主机集合上传 `{ hostId, ciphertext, nonce, keyId }`，按 (账号, hostId) upsert，204；达 16 条上限回 409 `vault_limit` |
| GET | `/v1/pairing/vaults` | 多主机集合列表 `{"vaults": [...]}`，按 updated_at 倒序、同秒按 host_id 升序；空账号回 200 与 `{"vaults": []}` |
| DELETE | `/v1/pairing/vaults/:hostId` | 幂等删除指定 hostId 的密文行，204（不存在亦回 204） |
| POST | `/v1/billing/appstore/notification` | App Store Server Notifications V2，验 JWS 后入账，200 |
| POST | `/v1/billing/appstore/sync` | 已登录客户端提交 StoreKit 2 验签交易 JWS（`{ signedTransactionInfo }`），即时校验归属与证书链并回传 `{ entitlement }`，200 |

限流：`/v1/auth/apple` 每 IP 每分钟 20 次；`/v1/auth/github` 独立 bucket 每 IP 每分钟 20 次；其余需要登录的路由每令牌每分钟 120 次。

## 4. SQLite 表结构

```sql
users(id TEXT PRIMARY KEY, app_account_token TEXT NOT NULL UNIQUE,
      email TEXT, email_is_private INTEGER NOT NULL DEFAULT 0, display_name TEXT,
      created_at INTEGER NOT NULL, last_seen_at INTEGER NOT NULL,
      suspended INTEGER NOT NULL DEFAULT 0, deleted_at INTEGER);
identities(provider TEXT NOT NULL, subject TEXT NOT NULL, user_id TEXT NOT NULL,
           created_at INTEGER NOT NULL, PRIMARY KEY (provider, subject));
sessions(token_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL, created_at INTEGER NOT NULL,
         last_seen_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, revoked_at INTEGER);
entitlements(user_id TEXT PRIMARY KEY, tier TEXT NOT NULL, source TEXT NOT NULL,
             expires_at INTEGER, trial_consumed_at INTEGER, updated_at INTEGER NOT NULL);
pairing_vaults(user_id TEXT NOT NULL, host_id TEXT NOT NULL,
               ciphertext TEXT NOT NULL, nonce TEXT NOT NULL,
               key_id TEXT NOT NULL, updated_at INTEGER NOT NULL,
               PRIMARY KEY (user_id, host_id));
subscriptions(original_transaction_id TEXT PRIMARY KEY, user_id TEXT, product_id TEXT NOT NULL,
              tier TEXT NOT NULL, status TEXT NOT NULL, environment TEXT NOT NULL,
              expires_at INTEGER, auto_renew INTEGER, updated_at INTEGER NOT NULL);
appstore_events(event_id TEXT PRIMARY KEY, type TEXT NOT NULL, received_at INTEGER NOT NULL,
                payload_hash TEXT NOT NULL);
audit_log(id TEXT PRIMARY KEY, actor TEXT NOT NULL, action TEXT NOT NULL, subject TEXT,
          at INTEGER NOT NULL, detail TEXT);
```

- **pairing_vaults 表联合主键与整表重建**：主键从 `user_id` 重建为 `(user_id, host_id)` 复合主键，`host_id` 为 `TEXT NOT NULL` 且无默认值，实现每账号每主机独立一行。SQLite 不支持直接修改主键约束，按官方最佳实践新建 `pairing_vaults_next`、整表数据搬迁并重建表（`Server/migrations/0006_multi_host_vault.sql`）。旧行一律回填至空串 `host_id = ''`（`store.LegacyHostID`），老客户端继续通过旧接口无感读写该槽位。
- **16 条容量上限**：单个账号最多允许保存 16 台宿主的 vault 密文（防恶意写放大，16 行也远超常规多机需求）。上限由 `store.SavePairingVault` 在事务内执行先统计后插入，新增第 17 台返回 409 `vault_limit`；对已有主机的覆盖更新不占新额度。该规则在业务代码层把关，不在 SQLite 表上添加 CHECK 约束，避免后续调整上限时需要再次重建表。
- **identities 表与索引**：`identities` 表是外部身份与登录认人的唯一依据，一行一个外部身份，`(provider, subject)` 联合主键保证全局唯一；`provider` 目前取 `apple` 与 `github`，`subject` 是提供方不可变主体标识（Apple identityToken 的 sub、GitHub 数值 id 的十进制串）；另建有 `idx_identities_user(user_id)` 索引加速按账号查找身份行。
- **users 表重建与回填顺序**：`users` 表不再保留单一来源身份列，避免同一种身份事实在系统内有两个写入点。迁移严格按顺序执行：先从既有 `users` 表将历史 Apple 身份回填至 `identities` 表（作为 provider='apple' 身份记录）；由于 SQLite 无法通过 `ALTER TABLE` 直接删除单列上的 UNIQUE 约束，随后按官方做法整表重建 `users`（新建 `users_next`、搬运数据、`DROP TABLE users` 并将 `users_next` 重命名为 `users`），最后创建 `idx_users_email` 索引。账号下其他业务数据无外键硬引用，迁移全程平滑。
- `app_account_token` 是每用户一个 UUID：客户端购买时作为 `Product.PurchaseOption.appAccountToken` 送出，服务端才能在通知里把交易认回用户。这是订阅入账的唯一桥。
- **两边必须同值**：服务端建用户时把 `app_account_token` 写成该行 `users.id` 的同一个 UUID 值，并在 `/v1/auth/apple`、`/v1/auth/github` 与 `/v1/me` 的 `user` 里回传 `appAccountToken`。客户端优先用回传值，缺失时退回 `user.id`——两者恒等，所以任何一侧都不会认不回人。服务端不得另生成一个与 `users.id` 不同的 token。

## 5. StoreKit 与权益

| 档位 | 产品 ID | 价格 | 试用 |
|---|---|---|---|
| Plus | `dev.dsh.Whale.plus.monthly` | $2.99/月 | 7 天免费试用（introductory offer，每 Apple ID 一次） |
| Pro | `dev.dsh.Whale.pro.monthly` | $9.99/月 | 无 |

订阅组：`Dev DSH Whale Tiers`。

已在 App Store Connect 建出（2026-10-23，账号内 App 记录名 `Whale DSH`，App id `6826096982`）：订阅组 id `22506145`；Plus 订阅 id `6826102933`（组内层级 2）；Pro 订阅 id `6826097320`（组内层级 1，组内 1 为最高档）。

**元数据当天已在 ASC 网页补齐**（App Store Connect API 密钥的角色写不了这些子资源，返回 403；逐项复核结果如下）：

| 项 | Plus | Pro |
|---|---|---|
| 订阅周期 | 1 个月 | 1 个月 |
| 基础价格（美国 USD，自动算 175 个地区） | $2.99 | $9.99 |
| 本地化 | en-US + zh-Hans | en-US + zh-Hans |
| 首期优惠 | 第 1 周免费，2026-10-23 至 2027-10-23，175 个地区 | 无（按契约） |
| 销售范围 | 全部 175 个国家或地区 | 全部 175 个国家或地区 |

订阅组本地化：en-US `Whale DSH Subscriptions`、zh-Hans `Whale DSH 订阅`，App 名称显示沿用 App 名。

仍待办：两条订阅的**审核截屏**（需要真机订阅段截图）、把订阅**添加以供审核**并随 App 版本提交、App 用户访问权限改成限定用户组、接受更新后的开发者协议、填写交易商状态（若分发欧盟）。逐项见 docs/asc-manual-checklist.md。

- **免费试用不是客户端计时器**：它是 ASC 里的 introductory offer，判定与计时都归 StoreKit 与 App Store Server API。
- 权益阶梯：`free < plus < pro`。服务端取该用户当前有效订阅里最高档；无有效订阅为 `free`。
- 权益差异（最小可行表，用户可在评审时改）：
  - `free`：传输路径走 dsh-market 的 Cloudflare 中继；遥控全部功能 + 本地单主机配对（客户端 `HostQuota` 限制本地保持 1 台已配对主机，超出提示订阅；free 仍然是遥控全部功能：它只是留在更早的那条路径上）。
  - `plus`：传输路径走自建 `relay.chatwithai.icu`（64 并发流 / 每租约每日 2 GiB 出口额度，超限只拒新流，日计数按 UTC 零点归零）；多主机配对（客户端本地不限主机数量）与云端同步（vault 多条目）、历史与设置的云备份、推送。
  - `pro`：传输路径走自建 `relay.chatwithai.icu`（128 并发流 / 每租约每日 8 GiB 出口额度，超限只拒新流，日计数按 UTC 零点归零）；Plus 全部 + 优先支持 + 多席位（同一账号下的成员）。
- **多主机配额与服务端的两条核心决定**：
  - **服务端不设档位闸门（free 账号也能存到 16 条）**：服务端在 `pairing_vaults` 接口上不校验订阅档位，任何已登录用户（含 free 账号）均可保存至多 16 条主机密文。**决策理由**：多主机能力的本地那一半（本地记住多台机器并切换）在客户端可被绕过，服务端只能挡住跨机同步这一项云端价值；为半个门给所有 free 用户的写入加一条可能误伤的 403 判定并不划算。
  - **旧槽位也占 16 条上限里的一格**：老客户端使用的空串旧槽位（`hostId = ""`）同样占用 16 条上限中的一格。老客户端在账号已满 16 条后发起配对会拿到 409 `vault_limit`，这是刻意的防写放大设计，不做特殊豁免。
  - **降级语义**：档位降至 free 之后，最迟 6 小时（下一次 claim 刷新或宿主重启）失去自建租约，手机在下一次连接纪元回落到 dsh-market，回落代价是一次失败拨号；**但本地已配对的多台主机绝不因降档而丢失**（`HostQuota` 只在发起新配对时把关，不进入本地持久化账本 `HostLedger`），本地主机列表依然完整可用。
- **恢复购买**：`AppStore.sync()` 后重新拉 `GET /v1/me`。
- **通知**：ASC 里配 App Store Server Notifications V2 URL 指向 `/v1/billing/appstore/notification`；本地开发用本地启动服务与固定样本 JWS。

## 6. 配对 vault（端到端加密）

- **vault key**：32 字节随机对称密钥（AES-256，`SymmetricKey`），存 Keychain，`kSecAttrSynchronizable = true`，account `pairing-vault-key`，service `dev.dsh.Whale`。一把 vault key 管全部主机条目。iCloud Keychain 开启时随账号同步到其它设备；未开启时只有本机持有。设备无 key 时在首次保存时隐式生成。
- **明文格式（`VaultPayload`）**：UTF-8 JSON，字段逐项对应：
  ```json
  {
    "hostId": "h-1a2b3c4d",
    "origin": "wss://host.example:8099",
    "relayOrigin": "wss://relay.example.com",
    "alias": "Studio Mac",
    "deviceToken": "<bearer>",
    "deviceId": "<uuid>",
    "savedAt": 1766000000
  }
  ```
  - 明文增加 `hostId`（宿主在账号维度的稳定标识）、`relayOrigin`（可选中继会合点地址）、`alias`（可选主机别名）三个可选字段。
  - **旧明文兼容**：解码时若缺失 `hostId`，自动按空串 `""` 解码，不报格式错误；旧版写入的单条记录也是合法的配对。
- **密文格式**：AES-GCM 256 认证加密，随机 `nonce` 12 字节 base64，`keyId` 是 vault key 前 4 字节的 8 位十六进制小写 hex（轮换识别用）。密文末尾携带 16 字节 GCM 认证标签并经 base64 编码。服务端对密文字符串实施严格上限 64 KiB（超出回 413 `payload_too_large`）。服务端对密文内容零知识，仅存储密文、nonce、keyId 与更新时间戳。
- **端点契约与行为**：
  - `POST /v1/pairing/vaults`：请求体 `{ hostId, ciphertext, nonce, keyId }`。`hostId` 严格匹配 `^[A-Za-z0-9_-]{1,40}$`（空串非法，回 400 `invalid_request`）。按 `(user_id, host_id)` 写入。同一主机覆盖不占新额度；未满 16 条新增成功回 204；已达 16 条新增回 409 `vault_limit`。
  - `GET /v1/pairing/vaults`：返回 `{"vaults": [ {"hostId": "...", "ciphertext": "...", "nonce": "...", "keyId": "...", "updatedAt": 1766000123}, ... ]}`。结果按 `updated_at` 倒序、同秒并列按 `host_id` 升序排列。空账号返回 200 与 `{"vaults": []}`（非 404）。
  - `DELETE /v1/pairing/vaults/{hostId}`：幂等删除指定 `hostId` 的密文行，成功或不存在均回 204；非法 hostId 回 400，带斜杠的非法路径回 404。
  - `POST /v1/pairing/vault` 与 `GET /v1/pairing/vault`：旧客户端专用入口，一字未改。语义等价于 `host_id = ""`（`store.LegacyHostID`）。写旧槽位同样占用 16 条上限之一。
- **客户端逐条 keyId 校验与容错恢复（`restoreAll()`）**：
  - 一把 vault key 管全部主机，但在解密时逐条核对记录的 `keyId`。若某条记录的 `keyId` 与本地 key 不符（如其他设备重新配对轮换了 key），抛出 `.keyMismatch`。
  - `restoreAll()` 与 `restoreReport()` 具备逐条容错机制：跳过解密失败的主机行（在 report 的 `failures` 中记录原因），正常返回所有成功解密的条目（`entries`）。单台机器的记录损坏或密钥不匹配绝不会拖垮整个账号的恢复流程。
  - 客户端 `save(_:)` 与 `delete(hostID:)` 显式拒绝空 `hostID`（抛出 `.invalidHostID`），因为空串是旧端点独占的槽位，集合路由只服务具名主机。
- **新设备登录与异机采纳（`VaultAdoption.missing`）**：
  - 登录后调用 `restoreAll()` 拉取云端全部主机，通过 `VaultAdoption.missing(entries, local: ledger.hosts)` 比对。
  - 采纳规则：以 `vaultHostID` 为唯一键，**本地已有的主机绝不被云端记录覆盖**（本地新配对的凭据更新），仅将本地缺失的主机作为新记录写入 `HostLedger` 与 Keychain（`device-token.<id>`、`device-id.<id>`）。
  - 恢复完成后保持本地当前活跃主机不变；仅当本地原先完全没有任何主机时，才自动将恢复出的第一台设为活跃主机。
- **安全与审计**：服务端不得记录明文令牌；审计日志不得出现令牌或密文内容。

## 7. iOS 接缝（并行实施的边界）

新增类型（名字固定，两个实施任务按它对接）：

- `Remote/Sources/RemoteKit/Account/AccountStore.swift`：`@Observable @MainActor final class AccountStore`，暴露 `state`（`.signedOut` / `.signedIn(AccountSession)`）、`entitlement`、`signIn(…) async throws`、`signOut()`、`deleteAccount() async throws`、`refresh() async throws`、`appAccountToken: UUID`。
- `Remote/Sources/RemoteKit/Billing/BillingStore.swift`：`@Observable @MainActor final class BillingStore`，暴露 `products`、`purchase(tier:) async throws`、`restore() async throws`、`syncEntitlement() async`。
- `Remote/Sources/RemoteKit/Account/AccountAPI.swift`：`struct AccountAPI`（`baseURL`、`signInWithApple(identityToken:nonce:)`、`me()`、`signOut()`、`deleteAccount()`、`uploadVault(…)`、`fetchVault()`、多主机集合端点 `uploadVault(hostID:ciphertext:nonce:keyID:)`、`fetchVaults()`、`deleteVault(hostID:)`）。
- `Remote/Sources/RemoteKit/Pairing/PairingVault.swift`：`actor PairingVault`，暴露 `keyState() -> VaultKeyState`（`.ready` / `.missing`）、`save(origin:token:deviceID:) async throws`、`restore() async throws -> PairingSnapshot?`、多主机 `save(_ entry: PairingEntry) async throws`、`restoreAll() async throws -> [PairingEntry]`、`restoreReport() async throws -> VaultRestoreReport`、`delete(hostID: String) async throws`。
- `Remote/Sources/RemoteKit/Hosts/`：多主机本地底座与凭据隔离。`PairedHost`（9 字段本地记录）、`HostLedger`（10 个动作，无状态直读直写，维护 `WhalePairedHosts` 与 `WhaleActiveHostID`）、`HostCredentialVault`（按主机隔离 Keychain `device-token.<id>` / `device-id.<id>`）、`HostQuota`（档位配额判断：free 1 台，plus/pro 不限）、`VaultAdoption`（异机恢复采纳规则：本地已有绝不覆盖）。
- `Remote/Sources/RemoteKit/Account/ServiceAddress.swift`：`ServiceEndpoints`（两个默认 origin）、`ServiceOrigin`（https 裸 origin 的唯一校验，含可读原因）、`ServiceProbeVerdict` / `ServiceProbe` / `ServiceProbeRefusal` / `ServiceSaveGate` / `ServiceSaveOutcome`（保存前探测与门禁）、`SignInServerRow`（自救入口判定）、`ServiceAddressStore`（`save(accountService:teamHub:)`、`setTeamHub(_:)`）与 `KeychainServiceAddressVault`（Keychain 一条记录，account `service-addresses`）。
- `Remote/Sources/RemoteKit/Account/GitHubSignIn.swift`：`GitHubOAuth`（`redirectURI`、`authorizeURL(state:clientID:)`、`code(from:expectedState:)`、`failure(for:)`）与 `GitHubSignInFailure`（取消 / GitHub 拒绝 / 503 未配置 / 本 build 无 OAuth App 各自一句话）。

视图：

- `Remote/App/Account/SignInView.swift`：登录墙唯一入口，登录方式按服务端能力下发（读 `GET /v1/auth/providers`，默认仅 Apple，GitHub 由实例能力与 build 共同决定；失败横幅在场时提供自救入口）。
- `Remote/App/Account/ServerSheet.swift`：登录墙自救表单（两个地址字段、一键恢复默认、保存与二次确认弹窗）。
- `Remote/App/Account/ServiceAddressSection.swift`：设置页的 Server 组（账号服务与团队 hub 两个地址、保存与拒绝原因）。
- `Remote/App/WebAuthenticator.swift`：`ASWebAuthenticationSession` 的浏览器半段，用于账号服务的 GitHub 登录（团队面板不再有 GitHub 入口，身份源统一为 Whale 账号走断言登录；hub 的 GitHub 登录为过渡期入口且线上未启用）。
- `Remote/App/Account/AccountSection.swift`：个人中心顶部账号段。
- `Remote/App/Account/SubscriptionSection.swift`：档位、试用剩余、管理订阅、恢复购买。

文件归属（不许越界，避免并行改同一文件）：

| 任务 | 拥有 |
|---|---|
| 服务端 | `Server/**` |
| 发布材料 | `docs/legal/**`、`Remote/App/Whale.entitlements`、`Remote/project.yml`、`docs/app-review-notes.md` |
| iOS 账号 | `Remote/App/Account/{SignInView,AccountSection}.swift`、`Remote/Sources/RemoteKit/Account/**`、`Remote/App/WhaleApp.swift`、`Remote/App/RootView.swift`、`Remote/App/SettingsView.swift`、`Remote/App/AppModel.swift` |
| iOS 订阅与 vault | `Remote/App/Account/SubscriptionSection.swift`、`Remote/Sources/RemoteKit/Billing/**`、`Remote/Sources/RemoteKit/Pairing/PairingVault.swift`、`Remote/Remote.storekit` |

## 8. 完成标准（可提交审核）

1. `Sign in with Apple` capability 在 `project.yml` 与 entitlements 里都声明，真机构建能签名并运行。
2. 未登录只能看到 `SignInView`；登录后进入 `RootView`；登出回到登录墙。
3. 个人中心显示账号、档位、试用剩余天数，能管理订阅、恢复购买、注销账号；注销后服务端数据被硬删。
4. 沙盒（或本地 `.storekit`）能买通 Plus 与 Pro，权益在 `GET /v1/me` 上可见。
5. 配对 vault：设备 A 上传，设备 B 登录后取回并直接连上宿主（同一 Apple 账号、iCloud Keychain 开启）。
6. 管理页能在浏览器里列用户、看档位、改档、停用。
7. 隐私政策与条款 URL 可公开访问，App 内可点开。
8. `make check` 通过；真机 iPhone 17 上安装运行，截图与日志作为证据。

## 8.5 测试接缝

- 登录墙让 UI 用例默认停在 `SignInView`。允许一个 DEBUG-only 启动参数 `-WhaleSignedIn 1`（形状同既有的 `-WhaleOpenLog`/`-WhaleStatus`），Release 构建里没有这条路。
- 但必须留一个**不带该参数**的用例，断言未登录启动时能看到 `signin-*` 标识的登录墙——否则「强制登录」这条就没有任何自动化证据。

## 9. 未证明项（不得当成已证明）

2026-10-27 收口轮按实测重写这一节：已证明的移出去，没证到的写清卡在哪一步。

**已证明，不再是未证明项：**

- Sign in with Apple 的真机端到端（2026-10-23，账号持有人亲手点系统面板；生产数据库 `users: 1` / `sessions: 4` /
  `entitlements: 1`）。仍然没证明的是「无人值守自动化」这条路——系统面板不可自动点。
- 通知端点本身在场：`GET` 回 405 `method_not_allowed`、`POST` 明显无效载荷回 400 `malformed_jws`、
  结构合法但签名无效的 JWS 回 401 `bad_signature`。三条错误分支都在线，返回的是契约里的错误码。
- GitHub 绑定的真实往返（2026-10-30 14:11，用户在真机 App 里通过浏览器完成真实 GitHub 授权，服务端用真实 Client ID 与 Client Secret 向 GitHub 兑换授权码；路径为绑定而非登录；证据形态为生产数据库 `identities` 表新增一行 github 身份：`provider=github`、`subject=<GitHub 数值 user id>`、`user_id` 与既有 Apple 账号同一 UUID、`created_at=1793340673`；线上公开端点 `GET /v1/auth/providers` 返回 `{"apple":true,"github":true}`）。

**仍未证明，且写清阻塞点：**

- **GitHub 登录路径**：尚未在线上验证以 GitHub 为入口的登录。该路径覆盖三条分支：(1) 按 `(github, subject)` 认回已有账号；(2) 没命中但邮箱相同时返回 409 `link_required`；(3) 都不命中则创建新账号。验证该路径需要一次以 GitHub 为入口的登录。
- **App Store Server Notifications 的真实投递**：等一次真实交易产生事件源；ASC 里的通知地址仍是网页动作。
  生产 `appstore_events` 至今一行都没读到（本机 `cf` 未登录），所以「0 条通知」没有被证到。
- **App Store Server API 的真实查询**：阻塞点是**缺团队级 Issuer ID**，不是 p8。本机 `~/.config/dsh/asc`
  里的 `SubscriptionKey_36X8P7SJW5.p8` 是 257 字节有效 PKCS#8 P-256，能现签出 322 字符的 ES256 JWT；但
  用伪造的 `iss` 打同一端点同样得 `401 Unauthenticated`，Apple 这一次样本里没有任何字段区分 kid 错、
  iss 错还是签名错。因此「密钥不通」与「App 记录未生效」目前无法区分，`appStoreServerApiConfigured: true`
  只说明三个 secret 都非空。复测命令与 404/200/401 判读表见 2026-10-27 的探测记录。
- **真机 StoreKit 产品下发**：iPhone 17 上订阅段两档都读作 `Not available in this store`、两个 Subscribe
  均置灰，StoreKit 返回 0 个产品。上游不是客户端——ASC 两条订阅仍是 `MISSING_METADATA`（无周期、无价格、
  无本地化），产品不会下发，购买确认页根本起不来。
- **iCloud Keychain 跨设备同步**：阻塞点是设备数——本机只有 1 台物理设备（iPhone 17），其余全是模拟器，
  没有第二台能把同步过去。`kSecAttrSynchronizable` 的实际后果至今未观测过一次。
- **真机 UI 用例 lane**：`WhaleUITests-Runner` 在 iPhone 17 上 `Early unexpected exit … the test runner
  exited with code 74 before establishing connection.` 已于 2026-10-27 复现（原始输出在案）。成因仍未定性：
  设备可达、App 签名可装、无设备版 `.xctestrun` 这三条已排除，剩下的岔口是设备侧 DTX 通道与 runner
  引导/签名。UI 证据目前仍全部来自 Duo 模拟器。

## 10. 推送中继 v1（2026-10-30）

App 要上架分发给所有用户，APNs 的 `.p8` 与 Firebase 服务账号私钥都不能落到用户机器上。推送因此支持「桥把要发的东西交给本服务，由本服务持有提供方私钥代发」。本节是两边逐字实现的契约（Server 在 `Server/go/`，服务地址 `https://account.chatwithai.icu`）；Android / FCM 的协议侧追加见 [协议 v1 §40](protocol-v1.md#40-android--fcm-推送扩展2026-12-24独立变更)。

**私钥只在服务端环境变量里**：不入库、不进日志、不进错误响应、不进测试夹具的真实值。

### 10.1 两个调用面

| 调用方 | 端点 | 鉴权 |
|---|---|---|
| App | `POST /v1/push/devices`、`DELETE /v1/push/devices/:token` | 用户会话 bearer（同 `/v1/me`），每令牌每分钟 120 次 |
| 桥 | `POST /v1/push/relay`、`GET /v1/push/status` | `Authorization: Bearer <relayToken>` |

`relayToken` 是一枚 HS256 JWT，claims `{ sub: userId, fp: fingerprint, iat, exp }`，有效期 90 天，作用域是 `(userId, fingerprint)`——一台手机一行。同一 `(userId, fingerprint)` 重复登记复用同一枚；行过期后再登记才换一枚，旧枚随即作废。服务端只存 `relay_issued_at` / `relay_expires_at`，令牌本身不入库（同密钥可重算）。行被删掉或被重新登记过（`iat` 变了），`/v1/push/relay` 一律 401；状态查询按未登记回 `devices: 0`。

### 10.2 `POST /v1/push/devices`

```json
{
  "deviceToken": "<APNs 令牌 hex，偶数位小写>",
  "environment": "sandbox" | "production",
  "bundle": "dev.dsh.Whale",
  "platform": "ios",
  "fingerprint": "<该手机配对公钥 SPKI 的 sha256 小写 hex>",
  "liveActivities": [ { "activityId": "...", "token": "...", "sessionId": "..." } ]
}
```

200：

```json
{ "ok": true, "relayToken": "<JWT>", "expiresAt": 1801100776000 }
```

- `expiresAt` 是**毫秒**时间戳；`relayToken` 有效期 90 天，未过期就复用，不换。
- iOS 请求保持上面的形状；Android 请求使用同一端点，但 `deviceToken` 是 1–4096 字节、无空白/控制字符且保持原始大小写的 FCM opaque token，`environment` 固定 `production`，`bundle` 是 Android applicationId，`platform` 是 `android`，`liveActivities` 缺省或为 `[]`。
- iOS 的 `liveActivities` 可缺省；一旦出现就是该设备的**完整集合**，不是增量——缺席时保留上一次的集合，出现时整体覆盖（含空数组），至多 64 项。
- 共有校验：`fingerprint` 是小写十六进制、偶数位、非空（大写按小写收，长度上限 128）；`platform` 必须是 `ios` 或 `android`。iOS 的 `deviceToken` 按既有 hex 规则，`environment` 是 `sandbox` / `production`，`bundle` 等于配置的 `APNS_BUNDLE_ID`；Android 的 `bundle` 等于配置的 `FCM_ANDROID_APPLICATION_ID`。任一不符即 `400 invalid_request`。
- iOS `liveActivities` 每项：`activityId`、`token` 必须是非空字符串；`sessionId` 按协议 §29.9 三档——缺席合法（这张卡永不推送）、非空字符串合法（它是这张卡的投递地址）、其它值整条登记被拒。
- 一台手机只留一行：同一 `(userId, fingerprint)` 覆盖本行，`created_at` 与已登记的卡片集合都不因重复登记丢失。同一枚 `deviceToken` 落在别的账号名下时，那行会被删掉——换了账号的手机不该继续收到上一个账号的通知。

### 10.3 `DELETE /v1/push/devices/:token`

200：`{ "ok": true }`（幂等：删不到也是 200）。

- `:token` 是这台设备的 APNs 或 FCM 注册令牌，删掉整行；登出清理也接受登记时拿到的那枚 `relayToken`，两者指向同一行。
- 删除后那枚 `relayToken` 立即失效（行不在了，`/v1/push/relay` 与状态查询都按未登记处理）。
- 注销账号（`DELETE /v1/account`）同样删掉该用户的推送行。

### 10.4 `POST /v1/push/relay`

通知请求体：

```json
{ "event": "question" | "approval" | "turn-end" | "turn-error",
  "sessionId": "...", "title": "可选，会话名", "workspace": "可选，工作区短名" }
```

实况卡请求体：

```json
{ "event": "live-activity", "sessionId": "...", "activityId": "...",
  "activityEvent": "update" | "end", "contentState": { },
  "dismiss": "可选，boolean，缺省 false" }
```

200：`{ "ok": true, "delivered": <n>, "dead": <n> }`

- APNs / FCM 的投递失败都**不**变成错误响应：一律 200，`delivered` 记实际成功的条数，`dead` 记被判死并清理掉的令牌数。提供方未配置仍是 `503 NOT_CONFIGURED`。
- 投递目标：通知发给这行的 `deviceToken`（至多 1 条）；实况卡只发给 `activityId` 与 `sessionId` **都对得上**的那张卡（协议 §29.9），对不上就 `delivered: 0`。
- `workspace` 非空时进载荷的 `w` 键（见 10.6）；空串或非字符串按缺省处理，载荷里就没有 `w`。
- `dismiss` 只在实况卡请求体里：为 `true` 时这张卡投递即消失（见 10.6），缺省即 `false`。

### 10.5 中心侧去重与限流

按 `(userId, fingerprint, sessionId, event)` 计，三档同时生效：

| 档 | 判据 | 超出时 |
|---|---|---|
| 事件去重 | 同一 `(userId, fingerprint, sessionId, event)` 30 秒内至多一条 | 丢弃 |
| 会话间隔 | 同一 `(userId, fingerprint, sessionId)` 两次通知至少间隔 10 秒 | 丢弃 |
| 每分钟额度 | 同一 `(userId, fingerprint)` 每分钟至多 30 条 | 丢弃 |

- 丢弃就是丢弃：不排队、不补发，响应仍是 200 + `delivered: 0`（协议 §28.1、§28.5）。
- 被丢弃的请求**不占用**别的标记：先判后写，一条被 10 秒间隔挡下的通知不会顺手点掉 30 秒去重标记。
- 通知与实况卡共用这三档（协议 §29.4 在桥侧要求两者各自计数；本服务只保留一套，代价是同一会话的一条通知与一张卡更新会互相挤占，接受）。

### 10.6 载荷

**通知**（`apns-push-type: alert`，`apns-topic: <bundle>`，`apns-priority: 10`）：

```json
{"aps":{"alert":{"title":"<title 或固定文案>","body":"<固定文案>"},"sound":"default"},
 "w":"<工作区短名，可缺省>",
 "s":"<sessionId>","st":"<event>","url":"whale://session/<sessionId>"}
```

固定文案：`turn-end`「回合结束」、`turn-error`「回合异常结束」、`question`「有待回答的问题」、`approval`「有待确认的审批」。标题取不到（缺省或空串）时退到同一句固定文案。

载荷的顶层只有 `aps` / `w` / `s` / `st` / `url` 五个键，`w` 仅在工作区短名非空时出现，位置在 `aps` 之后、`s` 之前，与桥的直连载荷逐字一致；正文、工具名、路径一律不进载荷（协议 §28.4）。

`st=approval` 时 `aps` 多一个成员 `category`，取值 `dev.dsh.Whale.category.approval`（客户端 `Remote/Sources/RemoteKit/NotificationDecisions.swift` 里静态注册的那条），位置在 `aps.sound` 之后。**中继与直连在审批这一项上多一个键，其余逐字一致**：其余三个事件里这个键整个缺席，不是空串也不是 `null`。它由服务端按请求体里已有的 `event` 自己补上——桥发给中继的请求体因此不需要多传任何字段。为什么这么拼、否掉了哪些备选，见[决策记录](../.agents/notes/implemented/architecture/2026-11-01-relay-approval-payload-names-its-category.md)。

**Android / FCM 通知**：服务端按设备行的 `platform=android` 走 Firebase HTTP v1，发送 data-only 消息。`data` 含 `s` / `st` / `url` / `title` / `body`，可选 `w`；固定状态文案与隐私边界和 APNs 相同，不发送 `aps`、问题正文、工具数据或内部卡片 ID。Android 配置为 `priority=HIGH`、`time_to_live=30s`。Android 的 `live-activity` 请求回 `delivered: 0`，不伪造 Live Activity。

**实况卡**（`apns-push-type: liveactivity`，`apns-topic: <bundle>.push-type.liveactivity`，`apns-priority: 10`，`apns-expiration: 0`）：

```json
{"aps":{"timestamp":1750000000,"event":"update",
        "content-state":{ "phase":"waitingForAnswer", "statusLine":"Waiting for your answer",
                          "questionHeader":"...", "optionLabels":["...","..."],
                          "asOf":771692800.0, "runningCount":2 },
        "stale-date":1750000090,"relevance-score":100}}
```

- `content-state` 由桥算好原样带上；`asOf` 缺席时服务端补「此刻」的苹果参考日期秒数（Unix 秒减 `978307200`）。
- `stale-date` = `timestamp + 90`；`relevance-score` 由 `phase` 决定：`waitingForAnswer` 100、`failed` 90、`running` 60、`ended` 10。
- `dismiss` 为 `true` 时 aps 多一个 `"dismissal-date"`，值等于 `timestamp`（投递时刻的 Unix 秒，与 `stale-date` 同源）——桥要求这张卡投递后立刻消失（协议 §29.3）；缺省或 `false` 时不出现该键。

### 10.7 APNs / FCM 凭据与失效令牌

- provider token：ES256，header `{alg:"ES256", kid: APNS_KEY_ID}`，claims `{iss: APNS_TEAM_ID, iat}`，进程内缓存 45 分钟。
- 域名按登记的 `environment`：`production` → `api.push.apple.com`，`sandbox` → `api.sandbox.push.apple.com`。
- APNs 失效令牌：回 410，或 reason 是 `BadDeviceToken` / `Unregistered` 时判死——通知删掉整行（下一次登记重新建立），实况卡只删那一张卡的令牌、设备行保留。
- FCM 使用 `FCM_PROJECT_ID` / `FCM_CLIENT_EMAIL` / `FCM_PRIVATE_KEY` / `FCM_ANDROID_APPLICATION_ID`。服务端用 RS256 服务账号 assertion 换 OAuth access token，token 只在进程内缓存；私钥不进数据库与日志。只有 FCM 明确返回 `UNREGISTERED` / `NOT_FOUND` 才删设备；其它错误不删、不重试。
- 对应提供方未配置（或 `RELAY_TOKEN_SECRET` 缺失）时，推送 relay 端点回 `503 { "ok": false, "code": "NOT_CONFIGURED" }`，不抛不崩。这不是投递失败：投递失败按 §10.4 吞成 200。

### 10.8 错误信封与 SQLite 内部表

这四个端点一律用 `{ "ok": false, "code": "<码>" }`（成功响应也带 `ok`），码名沿用既有码表：`unauthorized` / `invalid_request` / `rate_limited` / `method_not_allowed` / `not_found`，另加推送面独有的 `NOT_CONFIGURED`。`relayToken` 无效或过期：`401 { "ok": false, "code": "unauthorized" }`。

两张实现内部表（不属于 §4 的账号数据契约，但形状固定）：

```sql
push_devices(user_id TEXT NOT NULL, fingerprint TEXT NOT NULL, device_token TEXT NOT NULL,
             environment TEXT NOT NULL, bundle TEXT NOT NULL, platform TEXT NOT NULL,
             relay_issued_at INTEGER NOT NULL, relay_expires_at INTEGER NOT NULL,
             live_activities TEXT NOT NULL DEFAULT '[]', created_at INTEGER NOT NULL,
             updated_at INTEGER NOT NULL, PRIMARY KEY (user_id, fingerprint));
push_marks(bucket TEXT PRIMARY KEY, at INTEGER NOT NULL);
```

服务端环境变量（值不入库，也不进文档）：`APNS_KEY_ID` / `APNS_TEAM_ID` / `APNS_BUNDLE_ID` / `APNS_PRIVATE_KEY_P8`（与 team-hub 同名）、`FCM_PROJECT_ID` / `FCM_CLIENT_EMAIL` / `FCM_PRIVATE_KEY` / `FCM_ANDROID_APPLICATION_ID`、`RELAY_TOKEN_SECRET`（中继令牌的 HS256 密钥，32 字节随机）。

## 11. Google Play 订阅（2026-12-24）

旧版 Android 的 Play Billing 兼容接口仍保留，但**权益只由服务端确认**。purchaseToken 不当作登录凭据，不直接映射本地付费状态；App Store 与 Play 的订阅统一进入 `subscriptions`，再由现有 `RecomputeEntitlement` 产出 `appstore` / `googleplay` / `admin` / `none` 来源。

### 11.1 已登录同步 `POST /v1/billing/googleplay/sync`

请求 `{productId, purchaseToken}`。服务端用 Android Publisher `subscriptionsv2` 读取 Google 当前状态，校验 package、产品、账号归属与 testPurchase 门控后，原子更新订阅、重算权益并返回 `{entitlement}`。

- 产品缺省为 `<GOOGLE_PLAY_PACKAGE_NAME>.plus.monthly` / `.pro.monthly`，可由 `GOOGLE_PLAY_PLUS_PRODUCT_ID` / `GOOGLE_PLAY_PRO_PRODUCT_ID` 覆盖。
- `externalAccountIdentifiers.obfuscatedExternalAccountId` 若存在，必须等于当前用户的 `appAccountToken`；若缺席，未登记的 token 才允许绑定当前用户。任何已绑定 token 都不能改绑另一账号。
- `ACTIVE`、未到期 `CANCELED` 记 active；`IN_GRACE_PERIOD` 记 grace_period；`ON_HOLD` 记 billing_retry；暂停、待付款、过期、取消和撤销不授权益。expiry/autoRenew 取对应 lineItem。
- `testPurchase` 仅在 `GOOGLE_PLAY_ALLOW_TEST=true` 时接受。trial 只在 `offerDetails.offerId` 命中 `GOOGLE_PLAY_TRIAL_OFFER_IDS` 白名单时记 trial consumed。
- 错误：`unknown_product` / `product_mismatch` / `app_account_token_mismatch` / `sandbox_not_allowed` / `googleplay_auth_failed` / `googleplay_unavailable` / `not_configured`；上游错误不携带 purchaseToken、私钥或响应正文。

### 11.2 Pub/Sub 通知 `POST /v1/billing/googleplay/notification`

这是公开路由，但不是裸 Webhook。Pub/Sub push 必须配置 OIDC；服务端从 Google JWKS 验 RS256，issuer 仅 `accounts.google.com` / `https://accounts.google.com`，audience 必须等于 `GOOGLE_PLAY_NOTIFICATION_AUDIENCE`，email 必须等于 `GOOGLE_PLAY_PUBSUB_SERVICE_ACCOUNT` 且 `email_verified=true`，并校验 exp/iat/nbf。

通过鉴权后解码 `message.data`，校验 packageName、messageId、eventTimeMillis 与 subscriptionNotification。服务端**重新向 Google 读取 subscriptionsv2 当前状态**，不信任通知自称的权益；无 obfuscated account id 时只沿用该 token 已绑定 owner，未映射只审计不改权益。

- `googleplay_events.messageId` 去重；`subscription_watermarks` 拒绝更旧 eventTimeMillis；去重、水位、订阅更新、trial、权益重算和 audit 在同一 SQLite 事务。
- 200 返回 `{ok,eventId,duplicate,stale,ignored,userId?}`。未知产品、未映射、重复和旧事件均不改权益。
- Play Console testNotification 等非 `subscriptionNotification` 消息当前回 `invalid_request`，不伪造订阅事件。

### 11.3 配置与实现边界

API 三件套：`GOOGLE_PLAY_PACKAGE_NAME` / `GOOGLE_PLAY_CLIENT_EMAIL` / `GOOGLE_PLAY_PRIVATE_KEY`。OAuth scope 为 `https://www.googleapis.com/auth/androidpublisher`，access token 只在进程内单 flight 缓存。测试覆盖用 `GOOGLE_PLAY_API_BASE` / `GOOGLE_PLAY_TOKEN_URL` / `GOOGLE_PLAY_JWKS_URL` 覆盖官方端点。

原始 purchaseToken 不写日志或 audit；数据库只用 `play:` 前缀作为订阅归属键。`0007_googleplay.sql` 新增 `googleplay_events`，不改既有 App Store 表。Play Console、服务账号、Pub/Sub OIDC 与实际商品配置是部署事实；本仓测试只证明本地 stub 闭环，不冒充真实 Google 联调。
