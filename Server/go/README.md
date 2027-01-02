# Whale 账号与中继服务（Go） · 端点与配置参考

<p align="center">
  <img src="https://img.shields.io/badge/Go-1.23%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Go 1.23+">
  &nbsp;
  <img src="https://img.shields.io/badge/storage-SQLite-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="SQLite">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>accountservice 与 relayservice 的实现参考</strong><br>
  <em>标准库 net/http · 无 CGO · 真实 HTTP 集成测试 · 凭据只读环境变量</em>
</p>

`Server/go/` 是 Whale 账号服务与自建中继的实现。HTTP 层只用标准库 `net/http`，存储用纯 Go 的 SQLite 驱动，可构建为不依赖 CGO 的单个二进制。部署位置、管理页与安全模型见 [`../README.md`](../README.md)。

- **契约优先：** 路径、请求体、响应与错误码对齐 [`docs/account-and-subscription.md`](../../docs/account-and-subscription.md)。
- **启动时检查：** 必需变量缺失就拒绝启动；可选能力缺失只关闭对应端点，并在启动报告里按组列出。
- **测试走真实链路：** 单测用真实 HTTP 监听和临时 SQLite，外部服务换成进程内的本地服务。

## 快速开始

**仅需个人自建转发？** 参见[独立中继手册](../../docs/standalone-relay.md)。在任何旧配置读取之前用 `whale-relay --standalone` 显式选择；本机领取邀请，不配置账号服务。以下环境变量、Host 路由、Grant、Rendezvous 和观测入口只描述原启动形态，不适用于独立模式。

```sh
cd Server/go
PORT=18787 DATABASE_PATH=/tmp/account.db APPLE_BUNDLE_ID=<bundle id> go run ./cmd/accountservice
curl -s http://127.0.0.1:18787/healthz
```

构建两个二进制：

```sh
CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice
CGO_ENABLED=0 go build -trimpath -o relay-service ./cmd/relayservice
```

## 端点与源码对应表

| 方法 | 路径 | 实现 |
|---|---|---|
| GET | `/healthz` | `internal/api/server.go`（不碰库，返回 `{"ok":true,"rev":<BUILD_REV 或 null>}`） |
| GET | `/readyz` | `internal/api/server.go` + `store.Ping` |
| GET | `/v1/keys` 与 `/.well-known/jwks.json` | `internal/api/assertion.go`，`cache-control: public, max-age=300` |
| GET | `/legal/privacy`、`/legal/terms` | `internal/api/legal.go`（渲染 `docs/legal/*.md`，填充 `{{CONTACT_EMAIL}}`） |
| GET/POST | `/admin`、`/admin/*` | `internal/api/admin.go`（列表搜索、改档、停用恢复，303 + Location） |
| POST | `/v1/admin/users/lookup` | `internal/api/adminlookup.go`（ADMIN_TOKEN 与 `/admin` 同源，按邮箱查账号：200 `{"user_id","email"}`、400 `invalid_request`、401 `unauthorized`、404 `user_not_found`；每次查询留一行审计，邮箱掩码成 `a***@example.com`） |
| POST | `/v1/auth/apple` | `internal/api/auth.go` + `jwtverify.go`（每 IP 每分钟 20 次） |
| POST | `/v1/auth/github` | `internal/api/auth.go` + `github.go`（每 IP 每分钟 20 次） |
| GET | `/v1/auth/providers` | `internal/api/server.go` `handleAuthProviders`（公开、不鉴权：本实例真正可用的登录方式 `{"apple":bool,"github":bool}`，Apple 看 `APPLE_BUNDLE_ID`、GitHub 看两项凭据是否齐备；缺项照常 200，不含任何敏感配置） |
| POST | `/v1/auth/link` | `internal/api/auth.go` `linkIdentity` |
| DELETE | `/v1/auth/link/:provider` | `internal/api/auth.go` `unlinkIdentity` |
| POST | `/v1/auth/signout` | `internal/api/server.go` + `store.RevokeSession` |
| GET | `/v1/me` | `internal/api/server.go` `handleMe` + `appstoreapi.go` 的一次自愈 |
| DELETE | `/v1/account` | `internal/api/server.go` + `store.DeleteAccount` |
| POST | `/v1/auth/assertion` | `internal/api/assertion.go` |
| POST/GET | `/v1/pairing/vault` | `internal/api/pairing.go` + `store/pairing.go`（旧单条槽位） |
| POST/GET | `/v1/pairing/vaults` | `internal/api/pairing.go` + `store/pairing.go`（多主机集合端点） |
| DELETE | `/v1/pairing/vaults/{hostId}` | `internal/api/pairing.go` + `store/pairing.go`（按主机删除） |
| POST | `/v1/push/devices` | `internal/api/push.go` `registerPushDevice` |
| DELETE | `/v1/push/devices/:token` | `internal/api/push.go` `unregisterPushDevice` |
| POST | `/v1/push/relay` | `internal/api/push.go` `relayPush` + `apns.go` / `fcm.go` |
| GET | `/v1/push/status` | `internal/api/push.go` `pushStatus` |
| POST | `/v1/billing/appstore/notification` | `internal/api/appstorenotify.go` + `appstoreverify.go` |
| POST | `/v1/billing/appstore/sync` | `internal/api/appstorenotify.go` 客户端交易 JWS 同步 |
| POST | `/v1/billing/googleplay/notification` | `internal/api/googleplaynotify.go` Pub/Sub OIDC + subscriptionsv2 回读 |
| POST | `/v1/billing/googleplay/sync` | `internal/api/googleplaynotify.go` 已登录 purchaseToken 校验与权益同步 |
| POST | `/v1/relay/grant` | `internal/api/relaygrant.go`（会话鉴权；plus/pro 200 `{"grant","expiresAt","tier"}`，free 403 `tier-required`，未配密钥 503 `not_configured`） |
| POST | `/internal/relay/grant` | `internal/api/relaygrant.go`（只认回环来源 + `x-relay-internal` 共享密钥；200 `{"tier","expiresAt"}`，任何失败 403 `grant-invalid`）。nginx 不代理 `/internal/`，这条端点在公网上没有入口 |

已鉴权端点按令牌限流：每枚会话令牌每分钟 120 次，超限 `429` `{"error":"rate_limited"}`。

## 环境变量

| 变量 | 必需 | 缺省 | 说明 |
|---|---|---|---|
| `DATABASE_PATH` | 条件必需 | 无 | 账号服务与单机中继使用 SQLite；共享中继不能设置此项 |
| `RELAY_RENDEZVOUS_POSTGRES_URL` | 否 | 无 | 中继专用。启用后租约与 Rendezvous 使用同一 PostgreSQL，不能混用本机快照 |
| `APPLE_BUNDLE_ID` | 是 | 无 | Apple identityToken 的 `aud`，同时决定两个产品 ID 的后缀 |
| `PORT` | 否 | `8787` | 0 表示临时端口 |
| `HOST` | 否 | `127.0.0.1` | 监听地址 |
| `BUILD_REV` | 否 | 空 | 只进 `/healthz` 的 `rev` 字段 |
| `ACCOUNT_SERVICE_ORIGIN` | 否 | 未配置 | 断言的 `iss`；未配置时退回请求 origin |
| `ACCOUNT_ASSERTION_KEY_JWK` | 否 | 空 | P-256 私钥 JWK；缺了公钥路由与断言端点一起 503 |
| `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET` | 否 | 空 | 两项齐备才启用 GitHub 登录 |
| `ADMIN_TOKEN` | 否 | 空 | 管理页令牌（`x-admin-token` 头或 `?token=`）；缺了 `/admin` 恒回 403 |
| `RELAY_TOKEN_SECRET` | 否 | 空 | relayToken 的 HMAC 密钥；缺了推送面登记与投递都 503 `NOT_CONFIGURED` |
| `RELAY_GRANT_SECRET` | 否 | 空 | relay grant 的 HS256 密钥，签发与校验同一把；缺了 `POST /v1/relay/grant` 回 503 `not_configured`、内部端点恒 403 |
| `RELAY_INTERNAL_SECRET` | 否 | 空 | 内部换判定端点的共享密钥。**账号服务与自建中继读的是同一个变量名**：中继侧没配它就不判档位（见下一节） |
| `RELAY_RENDEZVOUS_SNAPSHOT_PATH` | 否 | 空（纯内存） | 仅 `relayservice` 读取的 Rendezvous JSON 快照文件路径；非空时必须为绝对路径（相对路径拒绝启动），显式开启单进程单写者快照持久化；留空保持原内存模式、重启即丢。详见下文 Rendezvous 节 |
| `APNS_KEY_ID` / `APNS_TEAM_ID` / `APNS_BUNDLE_ID` / `APNS_PRIVATE_KEY_P8` | 否 | 空 | 四项齐备才向 APNs 发请求；缺了投递 503 `NOT_CONFIGURED` |
| `FCM_PROJECT_ID` / `FCM_CLIENT_EMAIL` / `FCM_PRIVATE_KEY` / `FCM_ANDROID_APPLICATION_ID` | 否 | 空 | 四项齐备才向 FCM HTTP v1 发请求；Android 投递缺省时 503 `NOT_CONFIGURED` |
| `FCM_API_BASE` / `FCM_TOKEN_URL` | 否 | Google 官方端点 | FCM 与 OAuth 端点覆盖，主要供本地测试 |
| `APPSTORE_IAP_KEY_ID` / `APPSTORE_ISSUER_ID` / `APPSTORE_PRIVATE_KEY` | 否 | 空 | 三项齐备才查 App Store Server API；缺了自愈整条降级 |
| `GOOGLE_PLAY_PACKAGE_NAME` / `GOOGLE_PLAY_CLIENT_EMAIL` / `GOOGLE_PLAY_PRIVATE_KEY` | 否 | 空 | 三项齐备才启用 Play subscriptionsv2 校验 |
| `GOOGLE_PLAY_NOTIFICATION_AUDIENCE` / `GOOGLE_PLAY_PUBSUB_SERVICE_ACCOUNT` | 否 | 空 | Pub/Sub OIDC audience 与推送服务账号；缺省时通知 503 |
| `GOOGLE_PLAY_PLUS_PRODUCT_ID` / `GOOGLE_PLAY_PRO_PRODUCT_ID` / `GOOGLE_PLAY_TRIAL_OFFER_IDS` / `GOOGLE_PLAY_ALLOW_TEST` | 否 | 按 package 派生 / 空 / 关闭 | Play 商品、trial 白名单与测试购买门控 |
| `CONTACT_EMAIL` | 否 | 空 | 填充法律页里的 `{{CONTACT_EMAIL}}`；未配置时占位符原样显示 |
| `LEGAL_DIR` | 否 | 自动探测 | `docs/legal` 的位置；找不到时法律页 500，其余端点照常 |
| `MIGRATIONS_DIR` | 否 | 自动探测 | `Server/migrations/*.sql` 的位置 |

凭据只从环境变量进进程：不入库、不进日志、不进错误响应。

## 推送与计费面

- relayToken 是 HS256 JWT，`sub` 是用户、`fp` 是设备指纹、有效期 90 天；行的 `relay_issued_at`/`relay_expires_at` 必须与令牌逐字相同，否则旧令牌一律不认。
- 中心侧三档去重：同一事件 30 秒、同一会话 10 秒、同一设备每分钟 30 条；被挡下的请求回 `{"ok":true,"delivered":0,"dead":0}`，不落标记、不排队、不补发。
- APNs 的 410 / `BadDeviceToken` / `Unregistered` 清令牌：通知删整行，实况卡只摘那一张卡。
- FCM 只有明确 `UNREGISTERED` / `NOT_FOUND` 才删整行；其它错误不删、不重试。Android 通知为 data-only，服务账号私钥与 OAuth token 不入库、不进日志。
- 通知元数据白名单（minor 23）：`/v1/push/relay` 只按显式结构提取 `hostTag`（≤128 字节）、`approvalId`（≤200 字节）、`questionKey`（≤512 字节）字符串与 `category`（≤48 字节，读顶层 `category`，为空时回退读字符串 `aps.category`）。非字符串、空串、超长或含 Unicode 控制字符的字段一律**单个丢弃并省略**，不让整次推送失败；`title`/`workspace` 之外的未知字段（如 `body`、`text`、`content`、`tool`、`token`）与原始 `aps` 对象绝不透传（只把字符串 `aps.category` 作为候选分类读取校验）。APNs 在顶层输出 `hostTag`/`approvalId`/`questionKey`（空则 `omitempty`）；`aps.category` 仅 `approval` 固定为 `dev.dsh.Whale.category.approval`、`question` 接受 `dev.dsh.Whale.category.question.` 加 1–16 位小写 hex（桥与 iOS 的 FNV-1a 64 无前导零 hex，满 16 位为常见形式），若未给合法 `category` 但 `questionKey` 合法则由中继按同一 FNV-1a 64 公式派生；其它事件省略 `category`。FCM data 同步字符串 `hostTag`/`approvalId`/`questionKey` 及非空 `category`。
- 通知入账的幂等键是 `notificationUUID`，没有时退回整段载荷的 sha256；x5c 三级链必须收敛到两张固定的 Apple 根，任一环不合就是 401 `bad_signature`。
- `GET /v1/me` 只在权益空或已过期、且同一行 60 秒内没查过时打一次 App Store Server API；查不到、查失败都只打一行 warn，本次响应照旧 200。

## 自建中继与档位准入

自建中继（`cmd/relayservice`，`internal/relay`）与账号服务是两个进程、两个库，靠三段边界分工：

- **账号服务只签发与判定**：`POST /v1/relay/grant` 给 plus/pro 会话签一枚 30 天的 HS256 JWT（claims 是 `sub` / `scp=relay.claim` / `iat` / `exp`），free 会话 403 `tier-required`；`POST /internal/relay/grant` 只认回环来源加 `x-relay-internal` 共享密钥，把一枚 grant 换成当场档位（`{"tier","expiresAt"}`），任何失败一律 403 `grant-invalid`。
- **中继只问不判**：宿主的 claim 正文带可选键 `grant`，中继把它原样送到上面那条内部端点。没有 grant、或判定得到 free 都是 403 `tier-required`；凭据换不动是 403 `grant-invalid`；账号服务自身出事回 500 `internal`——那一次不是对凭据的判定，宿主该按退避重试。前两条在宿主那边同一档待遇（释放第二租约、停止公告、6 小时冷却、新 grant 一到立刻重试），所以 `grant-invalid` 不是终局。接了账号服务时，claim 的窗口额度在档位闸**之前**就花掉：被 grant 拒掉的那一次同样计费，于是“握着合法 id+secret、grant 却是坏的宿主”没法把账号服务那条回环端点当放大器用。
- **额度落在租约行上**：plus 64 并发流 / 每日 2 GiB 出口，pro 128 / 8 GiB；超限只拒新流（429 `quota-exceeded`），已经建立的流继续跑，日计数按 UTC 零点归零且只在内存里。租约表只多两列数值（`stream_limit`、`daily_bytes`），**没有任何一列指向账号**：grant 的 `sub` 只在中继的内存里用来问一次档位，问完即弃。
- **附挂要求租约新鲜**：宿主每 6 小时 claim 一次，所以 `claimed_at` 超过 24 小时的行在连接器入口回 403 `lease-stale`——停掉 claim 的机器不能永久占着会合点，它重新 claim 一次就恢复。已经建立的连接不打断：这道门只在附挂那一刻判。

两侧的环境变量是同一份契约，名字逐字相同：`RELAY_INTERNAL_SECRET`（账号服务校验、中继发送）与中继侧的 `RELAY_GRANT_URL`（缺省 `http://127.0.0.1:18787/internal/relay/grant`，只许回环：grant 是 30 天的凭据）。中继侧没配 `RELAY_INTERNAL_SECRET` 时它不判档位。

协议层不动：`proto` 仍 1、`minor` 仍 21。`hello.r` 的能力名 `relay.tier.v1`、`hello.r.relay`、`relay.grant` 帧与名册 schema 4 都在宿主与手机那一侧；Go 中继只是透传管道，它读的只有 claim 正文里那一个 `grant` 键。

## 可选多区边缘服务

原有中继不需升级 Go 版本。另见独立的[边缘服务](../edge/README.md)（Go 1.26+），提供已配对会话内的 UDP/TCP 观测、HTTP/3 转发与多个独立区域的热备，另可在升级前选择同一宿主的可用自建 WSS 后端。它不复用此处的鉴权密钥和快照，也不新增读取 `readToken` 的渠道。

## 候选 Rendezvous 控制面（`internal/relay/rendezvous.go`）

最小候选会合挂在 `relayservice` 裸控制面上（不走子域名实例解析，也不改 `/ios/v1`、claim/attach 限流桶与租约表结构），路径与 wire 字段对齐 `docs/transport-p2p-v1.md`：`PUT` / `GET /rendezvous/v1/bundles/{hostIdentity}`。默认随进程开启；未显式设置 `RELAY_RENDEZVOUS_SNAPSHOT_PATH` 时全部状态在内存（最多 1024 个 `hostIdentity` 各留一份未过期快照，进程重启即丢，不共享多副本），不需要新环境变量或账号凭据。显式配置 `RELAY_RENDEZVOUS_SNAPSHOT_PATH` 可开启单进程单写者的 JSON 快照持久化（见下文「快照持久化与单进程文件锁」）。

- **PUT 发布/刷新**：除包内 ES256 签名外，还要求请求头 `X-Relay-Lease-Id`（须匹配 `^[a-z0-9]{16}$`）指向一条未 release 且 `claimed_at` 距今 ≤ 24h 的租约，并以 `Authorization: Bearer <lease secret>`（须匹配 `^[a-zA-Z0-9_-]{43}$`）校验该租约 secret（与连接器同一 freshness 判据；格式或 secret 不符回 403 `auth-failed`，已释放/超 24h 回 403 `lease-stale`）。传输上非 loopback 明文 HTTP 一律 403 `tls-required`：判据为请求自带 TLS、或 `clientIP` 为回环地址、或对端 socket 是回环反向代理且带 `X-Forwarded-Proto: https`。未过期快照的某个 `hostIdentity` 绑定首个发布它的租约，其它租约写入回 403 `lease-mismatch`（快照过期清除后可重新绑定）；`POST /v1/relay/release` 成功后会同步删除该租约的全部 Rendezvous 快照，并阻止其继续发布（403 `lease-stale`）。路径 `{hostIdentity}` 非 43 位规范 base64url 字符回 400 `invalid-params`，非 `PUT`/`GET` 方法回 405 `method-not-allowed`。
- **签名与候选校验**：`hostPublicKey` 为严格规范无填充 base64url（`Strict` 解码 + 重新编码逐字相等）编码的 P-256 SPKI DER，`SHA-256(spkiDER)` 的 base64url 必须同时等于路径参数与包内 `hostIdentity`。验签输入为 ASCII `"WhaleTransportBundleV1\n"` 拼接去掉 `sig` 后的 JCS（RFC 8785，整数限 `±(2^53-1)` 安全整数），签名为 64 字节 `r||s` 的无填充 base64url；**先验签再查时间窗/能力/候选**。JSON 在任意对象层级的重复键、非 UTF-8、尾随数据、超深嵌套（>64）和非规范 base64url 一律拒绝（400 `invalid-bundle`）。验签后时间窗判据：`expiresAt <= now` 回 400 `bundle-expired`；`issuedAt <= 0`、`issuedAt > expiresAt`、`expiresAt - issuedAt` > 120s 或 `issuedAt` > 当前时钟 +30s 回 400 `invalid-bundle`。`bootId`/`nonce` 各 16 字节（非规范回 `invalid-bundle`）；`capabilities` 为 1–16 个不重复非空串（≤64 字符）且必须含 `transport.p2p.v1`、拒绝 `transport.quic.v1` 与 `transport.nat-hole-punch.v1`（400 `invalid-capability`）；候选 ≤32 条（超出 400 `too-many-candidates`），逐条校验 `candidateId`（1–64 位 `[A-Za-z0-9_-]` 且不重复）、组合与重算 `tier` 一致、`origin`（≤512 字符、只能是显式十进制规范端口 `1...65535` 的 `ws(s)://authority`，无路径/查询/fragment/userinfo/空白/`@`）、`addressFamily` 匹配、非回环/通配/未指定/组播 IP、非冲突 tuple 与单候选 `expiresAt <= bundle.expiresAt`（违反回 400 `invalid-candidate`）。`simultaneous-open` 因无规范 tier 映射按 `invalid-candidate` 回 400；`server-reflexive` + `tcp/websocket` 同样回 `invalid-candidate`；非 LAN `udp/quic` 模型候选（tier 2）允许原样存储但服务端不据此声称 QUIC 已可调度。单请求体上限 32 KiB（超限 413 `body-too-large`），签名/长度问题回 403 `bad-signature`。
- **代次与防重放**：同一 `(hostIdentity, bootId)` 下，相同 `generation` 且未签名 JCS 摘要相同（内容一致但 ECDSA 随机签名可不同）的幂等重发在锁内早退回 200 且不覆盖存储——**该早退分支不执行 `X-Rendezvous-Read-Token` 轮换、不回明文 `readToken`**，只在原令牌未过期时附 `readTokenExpiresAt`。同代不同内容回 409 `equivocation`，同 `bootId` 代次回退（含新 nonce 的旧代）回 409 `generation-rollback`。已见 `nonce` 重用回 409 `nonce-replayed`：`nonce` 跨 `bootId` 变化继承保留、每条保留至 `bundle.expiresAt + 30s`，每身份最多记 256 个未过期 `nonce`（超出回 429 `rate-limited` 且不附 `retryAfterMs`）。`bootId` 变化视为重启，`generation` 可从 1 重新计。
- **读取凭据（与发布凭据分离）**：读取只认 `Authorization: Bearer <rendezvousReadToken>`，查询串 `?token=` 与租约 secret 均不作数。GET 也先过 `tls-required` 检查与 IP 桶；路径参数非 43 位格式先回 404 `bundle-unavailable`；无 Bearer 头回 401 `auth-failed`；快照不存在或已过 `expiresAt` 回 404 `{"error":"bundle-unavailable"}`（含 dummy 常数时间比对）；token 摘要错（常数时间比对）或已过期回 401 `auth-failed`。首次发布或旧 token 已过期时缺省由服务端生成 32 字节随机 `readToken`（无填充 base64url 43 字符），只在首次/自带自定义头/轮换时于 200 响应里返回明文 `readToken` 与 `readTokenExpiresAt`；后续普通刷新保留原摘要与原 `readTokenExpiresAt`（**不延长令牌寿命**），只回 `readTokenExpiresAt`，不回明文。发布方也可通过请求头 `X-Rendezvous-Read-Token` 自带或轮换令牌（`^[A-Za-z0-9_-]{32,86}$` 且严格 base64url 解码 ≥16 字节，非法回 400 `invalid-params`），一经普通新写入提交旧令牌立即失效且 `readTokenExpiresAt` 重置为 `now + 24h`。服务端只存令牌的 SHA-256 摘要；令牌有效期为 24h（独立过期，快照过期仍不可读）。返回体为 `{"bundle":<完整原签名包>}`，可另带 `"observed":{"ip":...,"port":...}`（取自 `RemoteAddr` 的连接来源观测，绝不写回签名包或候选）。
- **限流与资源上限**：Rendezvous 使用独立窗口桶，不碰 claim 的 6 次/分钟 `id` 桶与 attach 桶：PUT 按来源 IP 120 次/分钟 + 按 `hostIdentity` 30 次/分钟，且 host 桶只在租约归属检查通过后扣费（其它租约无法用垃圾请求挤爆某宿主的发布配额）；GET 按来源 IP 300 次/分钟 + 按 `hostIdentity` 120 次/分钟，且 host 桶只在读取令牌校验通过后扣费。桶超限回 429 `rate-limited`（带 `retryAfterMs`）；存储满（默认 1024 个 `hostIdentity`，每 1s 或满容量时清扫）且无可清扫过期项、或 nonce 表满 256 个时回 429 `rate-limited`（不附 `retryAfterMs`）。转发头只在 socket 对端为回环时采信（`X-Real-IP` 优先，其次 `X-Forwarded-For` 最后一段）。

### 多副本共享目录（PostgreSQL，显式启用）

在所有 `relayservice` 副本的安全进程环境中设置同一 `RELAY_RENDEZVOUS_POSTGRES_URL`。例如 `postgresql://whale@pg.example.org:5432/whale_relay?sslmode=verify-full&sslrootcert=/run/secrets/ca.crt`。用户名、口令和证书通过部署系统提供，不要提交真实 URL。远程只接受 `verify-full`；只有显式回环 IP 可用 `sslmode=disable`。此模式下**不要同时设置** `DATABASE_PATH` 或 `RELAY_RENDEZVOUS_SNAPSHOT_PATH`。单机 SQLite 和可选 JSON 快照的原行为不变。账号服务仍独立使用自己的 SQLite。

- 共享数据库须可写，建议使用独立数据库与受限账号，并为建表和索引授予必要权限。启动时在 PostgreSQL 事务锁下建表。各副本要连接同一个逻辑写主库，不能把权限判断和令牌读取分到有延迟的只读库。启用数据库 TLS、备份和故障切换由操作者负责。
- `relay_leases` 存租约与配额配置；`whale_rv_entries` 按宿主存签名目录、令牌 SHA-256 摘要、代次、nonce 窗口、过期时间、观测和完整性摘要；`whale_rv_rates` 用数据库时钟与原子 UPSERT 共享 Rendezvous 的 IP 及宿主读写预算。读取复验签名与元数据，不持久化明文读取令牌或租约口令。
- 写事务内复查租约并持有行锁；同宿主发布、续期和令牌轮换由事务级锁排序，新宿主插入时另校验全局容量。释放租约和删除目录在同一事务提交，旧凭据不能因重新 claim 而恢复。断库或损坏时拒绝相关读取和发布，不从内存回退或返回未提交的令牌。
- 仅共享控制面，不共享活跃 socket、单机的流量计数、账号登录状态或设备 AEAD 会话。已存在的长连接、claim/attach 限流和跨区入口仍需按原有部署做路由；数据库 HA 与异地网络切换需另行演练。
- 从本地模式迁移时，先备份并暂停原发布者，保证只有一个权威存储。不会自动导入旧 SQLite 或 JSON；空库上线前必须在隔离入口让可信宿主重新 claim、重新发布并通过原安全通道刷新读令牌。不要在对外开放的空库中抢注已有宿主 ID。
- 复跑：独立测试库设置 `WHALE_TEST_POSTGRES_URL`，在本目录执行 `go test -race -count=1 ./...`。测试会创建表并写随机测试租约，**不要指向生产库**。未设置时会跳过数据库集成用例。验证包括并发冲突、nonce 重放、轮换、释放、过期、断库、新副本接管和损坏拒绝。

### 快照持久化与单进程文件锁（`RELAY_RENDEZVOUS_SNAPSHOT_PATH`）

Rendezvous 缺省仍是纯内存模式；只有显式设置 `RELAY_RENDEZVOUS_SNAPSHOT_PATH` 才启用 JSON 文件快照持久化（实现见 `internal/relay/rendezvous_store.go`，由 `cmd/relayservice` 在启动 HTTP 监听前调用 `ConfigureRendezvousSnapshot` 接线，并在退出时调用 `app.Close()`）。该能力仅用于**单进程、单写者**的自建中继，**不支持多副本，也不是多副本协调机制**。

- **显式快照路径**：未启用 PostgreSQL 且快照环境变量未设置或全为空白时保持内存模式（不写盘、不需要快照目录）；非空时必须为绝对路径（相对路径在配置加载与存储打开两层都会被拒绝，`relayservice` 以退出码 1 失败关闭）。父目录不存在时以 `0700` 自动创建（已存在目录不强制改权限）；快照目标不能是符号链接或目录，单文件上限 64 MiB。
- **`0600` 权限**：快照文件与锁文件权限均强制为 `0600`（新建临时文件、原子重命名落盘后以及打开已存在快照时都会执行 `Chmod(0600)`）。`0600` 权限位在非 Windows 文件系统上精确生效；Windows 下仍需依靠受控用户目录与 NTFS ACL 做隔离。快照只保存 `readToken` 的 SHA-256 摘要（`readTokenSha256`），**明文 `readToken` 与租约 secret 绝不写入快照文件**。
- **原子保存与写失败 fail-closed**：每次保存先写同目录临时文件 `.<文件名>.tmp-*`，设 `0600` 后 `fsync` 并关闭，再原子 `rename` 替换目标文件（非 Windows 下再 `fsync` 目录，Windows 忽略目录 `fsync` 不支持的错误），并发读者不会读到写了一半的文件。快照外层信封带 `schema=whale.relay.rendezvous`、`version=1`、SHA-256 `checksum` 与 `state`，解码使用 `DisallowUnknownFields` 且拒绝尾随 JSON 值。条目与限流桶变更及落盘在同一把 `rendezvousStore.mu` 下串行提交；运行期只要有一次保存失败就会锁存 `storageErr`，此后 PUT/GET（含进入处理前的 IP 限流扣费路径）一律回 503 `unavailable`，即使磁盘随后恢复也不再继续写或放行请求（须重启进程并从最后一次成功落盘的快照恢复）。
- **单进程文件锁不是多副本锁**：打开存储时以 `O_CREATE|O_EXCL` 创建排他锁文件 `<path>.lock`（权限 `0600`，内容记录当前 pid）。若 `.lock` 已存在——无论是同机另一个写者正在使用，还是上次进程崩溃遗留的陈旧锁——本次打开直接报错拒绝启动（fail closed），**不会抢锁，也不会删除别人或陈旧的 `.lock`**；若打开成功但恢复/对账失败，本次创建的新锁会在 `Close()` 时清理，且不会覆盖原快照文件。正常退出（`app.Close()`）删除 `.lock`；进程崩溃后重启前，必须由运维确认原进程确已退出再手动删除陈旧的 `<path>.lock`。**该锁只是本机文件系统上的占位文件，不是跨主机租约、不是分布式锁，也不提供 NFS 等共享文件系统上的可靠互斥；严禁多个 `relayservice` 副本并发指向同一快照路径或共享目录。**
- **重启恢复内容与租约对账**：快照恢复未过期 `entries`（原签名包、`contentHash`/`catalogHash`、`bootId`、代次 `generation`、`issuedAt`/`expiresAt`、来源观测 IP/端口）、绑定的 `leaseId`、`readTokenSha256` 摘要与 `readTokenExpiresAt`、未过期防重放 `nonces`（含跨代次继承保留的 nonce）以及当前窗口内的独立限流桶。恢复时对每条未过期条目重新验签并核对哈希、代次、时间字段与当前包 nonce 保护，再用 `DATABASE_PATH` 指向的 SQLite 租约表做启动对账：已 `release` 或 `claimed_at` 距今超过 24h（`ClaimTTL`）的租约对应条目会被剔除并立即落盘。进程在线时 `POST /v1/relay/release` 成功后也会同步删除该租约全部 Rendezvous 快照并持久化。
- **损坏 fail closed**：JSON 截断/语法错误、尾随 JSON 值、信封或状态含未知字段、schema 或 version 不符、`checksum` 编码非法或与 `state` 摘要不符、条目元数据与签名包不一致、缺失当前有效 nonce、nonce/哈希/限流桶字段非法、或恢复条目数超过上限，都会使打开失败、`relayservice` 以退出码 1 退出；失败时保持原内存存储不变，**不会用空状态静默覆盖损坏文件**。修复方式是由运维从可信备份还原快照，或在确认数据可丢弃后显式移除损坏快照与陈旧锁文件再重启。

契约文档 [docs/transport-p2p-v1.md](../../docs/transport-p2p-v1.md) §5.3–§5.4 与上文同步描述上述已落地接口（签名包之外绑定 `X-Relay-Lease-Id` + 租约 secret Bearer 做写授权与 host 绑定，首次/轮换 PUT 响应回 `readToken` / `readTokenExpiresAt` 等规则以本文与契约 §5.3 共同为准）。**当前跨端接线边界**：`readToken` 目前**只通过已认证 PUT 的 200 响应交给发布方**（持有租约 secret 的发布侧），`rendezvous_test.go` 的读取闭环也是由发布方拿该 `readToken` 执行 GET。**把 `readToken` 经可信配对引导或账号通道安全下发给真实已配对客户端、以及真实客户端持该 token 对 Rendezvous 做双端 GET 拉取的跨端链路尚未接线**；`accountservice` 会话 JWT 直读通道、多副本共享与生产公网部署均未实现/未验收；跨重启恢复仅在显式配置上述单写者快照路径时对本机单进程生效（默认内存模式重启即丢，多副本间也不共享），不得据此宣称多副本高可用或手机端到宿主的 Rendezvous 拉取已闭环。注意分层口径：本节 Rendezvous 的 401/403（`auth-failed` 等）是**候选源读取/发布授权**结果，与 `/ios/v1` WebSocket Upgrade 的 HTTP 401/403 或 `hello` 的 `ok:false` `unpaired`/`token-invalid`（客户端链路凭据失败）以及 `hello` 成功 `auth:"unpaired"` 冷拨落的 `Live(paired:false)` 配对引导分属不同层面，判据与客户端处置以 [docs/transport-p2p-v1.md](../../docs/transport-p2p-v1.md) §7.3 为准。

## 目录结构

```text
Server/go/
  go.mod  go.sum                  module dsh/accountservice，Go 1.23；直接依赖 modernc.org/sqlite 与 gorilla/websocket
  cmd/accountservice/main.go      入口：配置、开库、迁移、法律页目录、限流清理定时器、监听、SIGTERM 收尾
  internal/config/config.go       环境变量白名单与逐条问题清单
  internal/obs/log.go             每行一个 JSON 的日志
  internal/store/store.go         开库（WAL/busy_timeout）、迁移执行器、迁移目录探测
  internal/store/users.go         users / identities / entitlements / pairing_vaults / 删号审计
  internal/store/sessions.go      会话：签发、按 sha256 查、撤销、滑动续期
  internal/store/billing.go       订阅流水、权益重算、试用时刻、audit_log
  internal/store/appstore.go      appstore_events 的幂等写入
  internal/store/push.go          push_devices 与 push_marks
  internal/store/pairing.go       配对 vault 的读写
  internal/store/ratelimit.go     rate_limits 的固定窗口计数与过期清理
  internal/store/admin.go         管理面的列表、改档、停用恢复
  internal/api/server.go          路由、健康检查、鉴权后的分发、/v1/me 的权益自愈入口
  internal/api/json.go            错误信封、JSON 编解码、256 KiB 读体上限
  internal/api/ratelimit.go       两条限流的桶、429、客户端 IP
  internal/api/auth.go            Apple/GitHub 登录、身份绑定与解绑、会话鉴权、/v1/me
  internal/api/github.go          GitHub OAuth 三次调用（兑换、资料、验证邮箱）
  internal/api/jwtverify.go       RS256 验签与 JWKS 缓存（Apple identityToken）
  internal/api/assertion.go       ES256 断言签发与 JWKS 公布
  internal/api/pairing.go         配对 vault 端点（旧单条两条 + 多主机集合三条）
  internal/api/relaytoken.go      relayToken 的 HS256 签发与校验
  internal/api/relaygrant.go      relay grant 的签发（会话鉴权）与内部换判定端点（回环 + 共享密钥）
  internal/api/apns.go            APNs 载荷、provider token 缓存、HTTP/2 投递
  internal/api/fcm.go             FCM data-only 载荷、RS256 OAuth 缓存、HTTP v1 投递
  internal/api/googleplay.go      Play subscriptionsv2、OAuth、状态与商品映射
  internal/api/googleplaynotify.go Play 同步与 Pub/Sub OIDC 通知入账
  internal/api/push.go            推送四条端点的分派与三档去重限流
  internal/api/appstore_roots.go  固定的 Apple 根证书（Apple Root CA - G3 / G2）
  internal/api/appstoreverify.go  JWS 与 x5c 三级链验签
  internal/api/appstorenotify.go  通知入账、幂等、未知产品与未映射账号
  internal/api/appstoreapi.go     App Store Server API 查询与 GET /v1/me 的自愈
  internal/api/admin.go           管理页：ADMIN_TOKEN、列表搜索、改档、停用恢复、303
  internal/api/adminlookup.go     按邮箱查账号：ADMIN_TOKEN 同源、只回 user_id 与邮箱、审计留掩码
  internal/api/legal.go           法律页渲染与 docs/legal 的定位
  internal/api/secretpath.go      短串公钥路由常量（由脚本从两份参考实现抽取，值相同）
  internal/api/*_test.go          真实 HTTP + 临时 SQLite 的集成测试
  internal/relay/config.go        自建中继（cmd/relayservice）的配置、公开后缀与主机名判据
  internal/relay/control.go       claim/release、错误词表与档位准入闸
  internal/relay/grant.go         relay grant 的换判定客户端与档位 → 额度映射
  internal/relay/quota.go         按实例记的并发上限与当日出口字节账本
  internal/relay/store.go         租约库（relay_leases）与数值额度列
  internal/relay/bridge.go        连接器会合点、流表与顶替语义
  internal/relay/stream.go        HTTP/WebSocket 流的搬运与出口字节记账
  internal/relay/server.go        路由、连接器与下游两条入口、两条限流窗口
  internal/relay/jcs.go           Rendezvous 验签用 RFC 8785 JCS（限安全整数）
  internal/relay/rendezvous.go         候选 Rendezvous（/rendezvous/v1/bundles/，有界存储、代次与 nonce 防重放规则）
  internal/relay/rendezvous_store.go   Rendezvous 可选 JSON 快照持久化（原子写、0600、单进程 .lock、租约对账、fail-closed）
  cmd/relayservice/main.go             入口：配置、开租约库、24 小时 GC、可选 Rendezvous 快照/STUN/观测配置、监听
```

## 测试与验收

```sh
cd Server/go
CGO_ENABLED=0 go vet ./...
CGO_ENABLED=0 go test ./... -count=1
CGO_ENABLED=0 go build -trimpath -o /tmp/accountservice ./cmd/accountservice
```

测试用临时 SQLite 文件加真实 HTTP 监听；Apple 的 JWKS、GitHub 的两次 REST、APNs 与 App Store Server API 的出口都换成进程内的本地服务，签名与验签都是真算法，没有对被测代码打桩。覆盖：Apple/GitHub 建号与身份复用、identityToken 的 nonce/aud/exp/iss/算法失败、绑定与解绑的四种拒绝码、会话过期/撤销/停用/滑动续期、注销账号、断言可被 JWKS 验签、两条健康检查、迁移幂等、配对 vault 的往返与覆盖与越权与体积、推送登记复用与撤销与载荷与 provider token 与失效令牌清理与三档限流、通知入账与幂等与链验失败与未知产品与未映射账号与 EXPIRED 回落、权益自愈的四条分支、管理页的三条访问控制与改档与停用恢复的 303、法律页的标题渲染与占位符填充、按邮箱查账号的四种响应与掩码审计、两条 429、relay grant 的签发与内部换判定与两道门与回环判据与 grant 不进日志、中继的档位准入四态（无 grant / free / 坏凭据 / 账号服务出事）与错误顺序、额度两档的并发上限（64 / 128）与日出口字节与跨 UTC 零点归零、以及“额度进列、grant 与身份不落库”。

手工验收：`DATABASE_PATH=/tmp/account.db APPLE_BUNDLE_ID=<bundle> PORT=0 ./accountservice`，随后 `curl` 两条健康检查；`PORT=0` 时真实端口打在 `listening` 那行日志里。`go build` 的产物不进仓库。

## 与参考实现的差异

参考实现是已退役的 Worker 版与 selfhost 版（见 git 历史）。下面每一条都是有意的差异。

1. **客户端 IP 来源**：参考实现读 `X-Forwarded-For` 的第一段，其次 `X-Real-IP`，都缺时退到套接字对端地址。nginx 用 `$proxy_add_x_forwarded_for` 把客户端自己写的那一段留在最前面、把自己看到的那一段追加在最后，于是首段可以逐请求换一个、换一个新的限流桶。这里只在对端是回环地址时才采信转发头（`/internal/relay/grant` 那条内部端点仍是只看套接字对端，不放宽），采信时先 `X-Real-IP`（nginx 直接写的 `$remote_addr`）、再 `X-Forwarded-For` 的**最后**一段，都没有才退回对端地址；对端不是回环地址时这些头一概不看。账号服务的登录窗口与中继的 claim、附挂两条窗口用的是同一套判据。
2. **限流过期清理**：参考实现挂在 10 分钟定时器上，这里同样是 10 分钟定时器，清理 SQL 相同（`rate_limits` 与 `push_marks`）。
3. **`/admin` 只有 ADMIN_TOKEN 一路**：Worker 还有 Cloudflare Access 的断言；自托管部署前面是 nginx，没有 Access 这一层。令牌比较前先 sha256 再常时比较。
4. **产品 ID 从配置推出**：由 `APPLE_BUNDLE_ID` 加 `.plus.monthly` / `.pro.monthly` 后缀算出，不写死。
5. **证书链验签换底座**：Worker 自解 ASN.1，这里用 `crypto/x509` 的 `CheckSignatureFrom`；判据相同：每环验签、有效期带 300 秒偏差、链顶必须是固定根或被它签发。信任锚数据逐字同源。
6. **法律页正文首次请求时读文件**：Worker 在构建期把 `docs/legal/*.md` 打进产物；这里首次请求读仓库里的同一份文件并缓存，因此部署产物要带上 `docs/legal/`（迁移目录本来就有同样的依赖）。
7. **签名实现**：断言、provider token、StoreKit bearer 都用 `crypto/ecdsa` 直接拼 `r||s`，与 JWS 要求的 IEEE P1363 定长编码一致，没有依赖第三方库。
8. **APNs 走 HTTP/2**：Apple 只接受 h2，独立连接池上开了 `ForceAttemptHTTP2`；测试把基地址指向本地服务，因此断言的是请求形状而不是协议版本。
9. **信任锚在测试里可换**：线上固定 Apple 根；用例造一条一次性 EC 三级链，把它的根作为信任锚传进去（与 selfhost 同一手法）。
10. **多语句写用 SQLite 事务**：注销账号、登记设备、落推送标记都是一个事务，语义与 Worker 的 `DB.batch` 相同。
11. **JSON 体为 `null` 时**：按字段缺失处理（400 `invalid_request`），不抛 500。
12. **错误日志落地**：stdout/stderr 每行一个 JSON 对象，由部署侧的采集接手。
13. **配置缺省的判定**：`DATABASE_PATH` 与 `APPLE_BUNDLE_ID` 缺了拒绝启动；其余能力开关缺了由端点回 503 或 403。
14. **`/v1/me` 没有 `license` 键**：与 selfhost 一致，许可证端点已随另一会话的回滚从参考实现消失。
15. **私钥 JWK 的 `x`/`y` 与 `d` 对不上时按「没配置」处理**（503），不是 500。
16. **迁移器跳过点号开头的隐藏文件**：macOS 打包会往迁移目录塞 `._*.sql`，参考实现把它当迁移执行，账本会多出垃圾记录。
17. **SQLite 连接池上限固定为 1**：单写者的 SQLite 用一条连接最省心，也不会撞上 `SQLITE_BUSY`。
18. **出站 HTTP 客户端带超时**；Apple/GitHub/APNs/StoreKit 的基地址在配置结构里可改（测试用），不额外读环境变量。
19. **中继的档位闸是配置出来的能力**：部署里没给中继配 `RELAY_INTERNAL_SECRET` 时，claim 不判档位、额度列写零——那种部署不是这条链路的一环，硬要求 grant 只会让它整体不可用。

## 已知限制

- 没有许可证签发，也没有 `/v1/license` 端点。
- SQLite 连接池固定为 1，服务按单机单写者设计。

## 许可证

Apache License 2.0，见 [`LICENSE`](../../LICENSE)。
